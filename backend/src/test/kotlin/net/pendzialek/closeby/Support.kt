package net.pendzialek.closeby

import com.sun.net.httpserver.HttpServer
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.DefaultClientWebSocketSession
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.bearerAuth
import io.ktor.client.request.header
import io.ktor.client.request.request
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withTimeout
import net.pendzialek.closeby.api.AuthResponse
import net.pendzialek.closeby.api.DeviceKind
import net.pendzialek.closeby.api.Event
import net.pendzialek.closeby.api.EventTypes
import net.pendzialek.closeby.api.FrameContactEntry
import net.pendzialek.closeby.api.FrameSettings
import net.pendzialek.closeby.api.FrameUpdate
import net.pendzialek.closeby.api.ImmichAlbum
import net.pendzialek.closeby.api.InviteResponse
import net.pendzialek.closeby.api.NewDevice
import net.pendzialek.closeby.api.NewPerson
import net.pendzialek.closeby.api.PairingClaimRequest
import net.pendzialek.closeby.api.PairingStartRequest
import net.pendzialek.closeby.api.PairingStartResponse
import net.pendzialek.closeby.api.PairingStatus
import net.pendzialek.closeby.api.RegisterRequest
import net.pendzialek.closeby.api.SlideshowPhoto
import java.io.File
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

// Fakes and shortcuts for the test classes next to this file. Nothing here leaves the machine.

/** LiveKit goes over the network, so like the real [LiveKitRooms] a cancelled caller gets nothing through. */
class RecordingRooms : Rooms {
    val closed = CopyOnWriteArrayList<String>()

    /** What LiveKit reports for every room; null while it can't be asked. */
    @Volatile
    var participants: Int? = 2

    override fun joinToken(room: String, identity: String, name: String) = "$room/$identity/$name"

    override suspend fun participantCount(room: String) = participants

    override suspend fun close(room: String) {
        if (currentCoroutineContext().isActive) closed += room
    }
}

/** Never throws and sends nothing for a cancelled caller, like [FcmPush]. */
class RecordingPush : Push {
    val sent = CopyOnWriteArrayList<Pair<String, Map<String, String>>>()

    @Volatile
    var result = PushResult.SENT

    override suspend fun send(fcmToken: String, data: Map<String, String>): PushResult {
        if (!currentCoroutineContext().isActive) return PushResult.FAILED
        sent += fcmToken to data
        return result
    }

    /** What reached the phone with this token, oldest first: `type` or `type:reason`. */
    fun to(fcmToken: String) = sent.filter { it.first == fcmToken }.map { (_, data) -> listOfNotNull(data["type"], data["reason"]).joinToString(":") }
}

/** An Immich with these albums (album id to asset ids). */
class FakeAlbums(vararg albums: Pair<String, List<String>>) : PhotoSource {
    val albums = ConcurrentHashMap(mapOf(*albums))
    val added = CopyOnWriteArrayList<Pair<String, Int>>()
    val previews = CopyOnWriteArrayList<String>()
    val taken = CopyOnWriteArrayList<Instant>()

    @Volatile
    var down = false

    private fun <T> answer(value: () -> T): T = if (down) throw PhotoSourceException("Immich http://photos.example.test 500") else value()

    override suspend fun albums() = answer { albums.map { (id, assets) -> ImmichAlbum(id, "Album $id", assets.size) } }

    override suspend fun albumPhotos(albumId: String) = answer { albums[albumId].orEmpty().map { SlideshowPhoto(it) } }

    override suspend fun preview(assetId: String) = answer {
        previews += assetId
        "preview of $assetId".toByteArray()
    }

    override suspend fun addToAlbum(albumId: String, image: ByteArray, contentType: String, fileName: String, takenAt: Instant) = answer {
        added += albumId to image.size
        taken += takenAt
    }
}

/** A running backend. [pass] moves the clock behind everything that expires. */
class TestBackend(
    val client: HttpClient,
    val services: Services,
    val rooms: RecordingRooms,
    val push: RecordingPush,
    val dir: File,
    private val clock: AtomicLong,
) {
    val store get() = services.store

    fun pass(duration: Duration) {
        clock.addAndGet(duration.inWholeMilliseconds)
    }

    /** [request] is `METHOD /path`. */
    suspend fun send(request: String, token: String? = null, body: String? = null): HttpResponse =
        send(request, token, body?.toByteArray(), ContentType.Application.Json)

    suspend fun send(request: String, token: String?, body: ByteArray?, type: ContentType, headers: Map<String, String> = emptyMap()): HttpResponse {
        val (method, path) = request.split(" ", limit = 2)
        return client.request(path) {
            this.method = HttpMethod.parse(method)
            headers.forEach { (name, value) -> header(name, value) }
            if (token != null) bearerAuth(token)
            if (body != null) {
                contentType(type)
                setBody(body)
            }
        }
    }

    suspend fun register(name: String, code: String? = null, adminCode: String? = null, kind: DeviceKind = DeviceKind.PHONE): HttpResponse =
        send("POST /api/register", body = json(RegisterRequest(code, adminCode, NewDevice(kind, "$name device"), NewPerson(name))))

    suspend fun admin(name: String = "Alice"): AuthResponse = register(name, adminCode = ADMIN_CODE).read()

    suspend fun invite(admin: AuthResponse): String = send("POST /api/admin/invites", admin.token).read<InviteResponse>().code

    /** A relative who came through an invite, not an admin. */
    suspend fun contact(admin: AuthResponse, name: String, kind: DeviceKind = DeviceKind.PHONE): AuthResponse =
        register(name, code = invite(admin), kind = kind).read()

    suspend fun startPairing(kind: DeviceKind = DeviceKind.FRAME, name: String = "Living room"): PairingStartResponse =
        send("POST /api/pairing/start", body = json(PairingStartRequest(kind, name))).read()

    suspend fun claim(code: String, by: AuthResponse): HttpResponse = send("POST /api/pairing/claim", by.token, json(PairingClaimRequest(code)))

    suspend fun poll(pairingId: String, secret: String?): HttpResponse =
        send("GET /api/pairing/$pairingId", null, null, ContentType.Any, if (secret == null) emptyMap() else mapOf("X-Poll-Secret" to secret))

    /** The whole pairing; returns the credentials of the new device. */
    suspend fun pair(by: AuthResponse, kind: DeviceKind = DeviceKind.FRAME, name: String = "Living room"): AuthResponse {
        val start = startPairing(kind, name)
        assertEquals(HttpStatusCode.OK, claim(start.code, by).status)
        val status: PairingStatus = poll(start.pairingId, start.pollSecret).read()
        return AuthResponse(status.token!!, status.deviceId!!, status.personId)
    }

    suspend fun setContacts(admin: AuthResponse, frame: AuthResponse, vararg contacts: FrameContactEntry): HttpResponse =
        send("PUT /api/admin/frames/${frame.deviceId}/contacts", admin.token, json(contacts.toList()))

    suspend fun setAlbum(admin: AuthResponse, frame: AuthResponse, albumId: String?): HttpResponse =
        send("PUT /api/admin/frames/${frame.deviceId}", admin.token, json(FrameUpdate("Living room", albumId, FrameSettings())))

    /** Runs [block] while the device with this token holds an open websocket. */
    suspend fun connected(token: String, block: suspend DefaultClientWebSocketSession.() -> Unit) = client.webSocket("/api/ws") {
        send(Frame.Text(json(Event(EventTypes.AUTH, token = token))))
        next(EventTypes.READY)
        block()
    }

    companion object {
        const val ADMIN_CODE = "admin-secret"
    }
}

fun backend(
    photos: PhotoSource = FakeAlbums(),
    config: Config.() -> Config = { this },
    block: suspend TestBackend.() -> Unit,
) = testApplication {
    val dir = Files.createTempDirectory("closeby-test").toFile()
    val rooms = RecordingRooms()
    val push = RecordingPush()
    val clock = AtomicLong(Instant.parse("2026-03-27T12:00:00Z").toEpochMilli())
    val settings = Config(
        databasePath = dir.resolve("test.db").path,
        publicUrl = "https://closeby.example.test",
        adminCode = TestBackend.ADMIN_CODE,
        cacheDir = dir.resolve("cache").path,
        apkDir = dir.resolve("apk").path,
        webDir = dir.resolve("web").path,
        desktopDir = dir.resolve("desktop").path,
        staleCallGraceMs = 0,
    ).config()
    val services = Services.create(settings, push, rooms, photos, clock::get)
    application { closeby(services) }
    try {
        TestBackend(createClient { install(WebSockets) }, services, rooms, push, dir, clock).block()
    } finally {
        // best effort: the database stays open, which Windows minds
        dir.deleteRecursively()
    }
}

inline fun <reified T> json(value: T): String = apiJson.encodeToString(value)

/** The body of an answer that has to be a success. */
suspend inline fun <reified T> HttpResponse.read(): T {
    val text = bodyAsText()
    assertEquals(HttpStatusCode.OK, status, text)
    return apiJson.decodeFromString(text)
}

/** Waits for the next event of this type and skips the others. */
suspend fun DefaultClientWebSocketSession.next(type: String): Event = before(type).second

/** The next event of this type, after everything that arrived before it. */
suspend fun DefaultClientWebSocketSession.before(type: String): Pair<List<Event>, Event> = withTimeout(20.seconds) {
    val earlier = mutableListOf<Event>()
    while (true) {
        val event = apiJson.decodeFromString<Event>((incoming.receive() as Frame.Text).readText())
        if (event.type == type) return@withTimeout earlier to event
        earlier += event
    }
    @Suppress("UNREACHABLE_CODE")
    error("unreachable")
}

/** A counterpart on 127.0.0.1 that answers with what [answer] returns for (request, body): status and text. */
class LocalServer(port: Int = 0, private val answer: (request: String, body: String) -> Pair<Int, String>) : AutoCloseable {
    /** `METHOD /path?query` with headers (lower case) and body, oldest first. */
    val requests = CopyOnWriteArrayList<Received>()

    class Received(val request: String, val headers: Map<String, String>, val body: String)

    private val server = HttpServer.create(InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 0).apply {
        createContext("/") { exchange ->
            val request = "${exchange.requestMethod} ${exchange.requestURI}"
            val body = exchange.requestBody.readBytes().toString(Charsets.ISO_8859_1)
            requests += Received(request, exchange.requestHeaders.map { (name, values) -> name.lowercase() to values.joinToString() }.toMap(), body)
            val (status, text) = answer(request, body)
            val bytes = text.toByteArray()
            exchange.sendResponseHeaders(status, if (bytes.isEmpty()) -1 else bytes.size.toLong())
            exchange.responseBody.use { it.write(bytes) }
        }
        start()
    }

    val port: Int get() = server.address.port
    val url: String get() = "http://127.0.0.1:$port"

    override fun close() = server.stop(0)
}
