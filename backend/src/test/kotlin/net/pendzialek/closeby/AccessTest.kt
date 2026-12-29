package net.pendzialek.closeby

import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.routing.HttpMethodRouteSelector
import io.ktor.server.routing.getAllRoutes
import io.ktor.server.routing.path
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import kotlinx.coroutines.withTimeout
import net.pendzialek.closeby.AccessTest.Who.ADMIN
import net.pendzialek.closeby.AccessTest.Who.ANYONE
import net.pendzialek.closeby.AccessTest.Who.DEVICE
import net.pendzialek.closeby.AccessTest.Who.FRAME
import net.pendzialek.closeby.AccessTest.Who.PERSON
import net.pendzialek.closeby.api.AuthResponse
import net.pendzialek.closeby.api.CallJoin
import net.pendzialek.closeby.api.DeviceKind
import net.pendzialek.closeby.api.DeviceUpdate
import net.pendzialek.closeby.api.FrameCommandRequest
import net.pendzialek.closeby.api.FrameCommands
import net.pendzialek.closeby.api.FrameConfig
import net.pendzialek.closeby.api.FrameContactEntry
import net.pendzialek.closeby.api.FrameRef
import net.pendzialek.closeby.api.FrameSettings
import net.pendzialek.closeby.api.FrameUpdate
import net.pendzialek.closeby.api.PersonUpdate
import net.pendzialek.closeby.api.PushTokenRequest
import net.pendzialek.closeby.api.Slideshow
import net.pendzialek.closeby.api.StartCallRequest
import net.pendzialek.closeby.api.StatusReport
import net.pendzialek.closeby.api.UpdateMeRequest
import java.nio.file.Files
import java.time.Instant
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** The backend is reachable from the internet: who may do what, route by route. */
class AccessTest {
    private val immich = FakeAlbums("holidays" to listOf(PHOTO), "private" to listOf(PRIVATE_PHOTO))

    /** PERSON: a phone or PC of a relative or an admin. DEVICE: anything that holds a token. */
    private enum class Who { ANYONE, DEVICE, PERSON, FRAME, ADMIN }

    /** Every route of the backend. A new one fails the first test until it is decided here who may use it. */
    private val routes = mapOf(
        "GET /health" to ANYONE,
        "POST /api/register" to ANYONE,
        "POST /api/pairing/start" to ANYONE,
        "GET /api/pairing/{id}" to ANYONE,
        "GET /api/app/android" to ANYONE,
        "GET /api/app/android/closeby.apk" to ANYONE,
        "GET /download" to ANYONE,
        "GET /download/windows" to ANYONE,
        "GET /.well-known/assetlinks.json" to ANYONE,
        "GET /invite/{code}" to ANYONE,
        // checks the token in its first message, see RealtimeTest
        "GET /api/ws" to ANYONE,

        "GET /api/me" to DEVICE,
        "DELETE /api/me" to DEVICE,
        "PUT /api/me/push" to DEVICE,
        "POST /api/me/status" to DEVICE,
        "GET /api/persons/{id}/avatar" to DEVICE,
        "GET /api/frames/{id}/avatar" to DEVICE,
        "POST /api/calls" to DEVICE,
        "POST /api/calls/{id}/accept" to DEVICE,
        "POST /api/calls/{id}/decline" to DEVICE,
        "POST /api/calls/{id}/end" to DEVICE,

        "PATCH /api/me" to PERSON,
        "PUT /api/me/avatar" to PERSON,
        "POST /api/pairing/claim" to PERSON,
        "GET /api/frames" to PERSON,
        "POST /api/frames/{id}/photos" to PERSON,

        "GET /api/frame/config" to FRAME,
        "GET /api/frame/slideshow" to FRAME,
        "GET /api/photos/{assetId}" to FRAME,

        "GET /api/admin/frames" to ADMIN,
        "PUT /api/admin/frames/{id}" to ADMIN,
        "PUT /api/admin/frames/{id}/contacts" to ADMIN,
        "PUT /api/admin/frames/{id}/avatar" to ADMIN,
        "POST /api/admin/frames/{id}/command" to ADMIN,
        "GET /api/admin/persons" to ADMIN,
        "PUT /api/admin/persons/{id}" to ADMIN,
        "DELETE /api/admin/persons/{id}" to ADMIN,
        "PUT /api/admin/persons/{id}/avatar" to ADMIN,
        "DELETE /api/admin/devices/{id}" to ADMIN,
        "PUT /api/admin/devices/{id}" to ADMIN,
        "POST /api/admin/invites" to ADMIN,
        "GET /api/admin/immich/albums" to ADMIN,
    )

    private class House(val alice: AuthResponse, val bob: AuthResponse, val frame: AuthResponse, val pairingCode: String, val callId: String)

    /** An admin, a relative and a frame that is just calling the relative. */
    private suspend fun TestBackend.house(): House {
        val alice = admin()
        val frame = pair(alice)
        val bob = contact(alice, "Bob")
        assertEquals(HttpStatusCode.NoContent, setAlbum(alice, frame, "holidays").status)
        val ringing = send("POST /api/calls", frame.token, json(StartCallRequest(personId = bob.personId))).read<CallJoin>()
        return House(alice, bob, frame, startPairing().code, ringing.callId)
    }

    /** Requests that would succeed for the right device: real ids and valid bodies, only the permission is missing. */
    private suspend fun TestBackend.attempt(route: String, house: House, token: String?) = with(house) {
        val id = when {
            "/calls/" in route -> callId
            "/frames/" in route -> frame.deviceId
            "/persons/" in route -> bob.personId
            "/devices/" in route -> bob.deviceId
            else -> ""
        }
        val request = route.replace("{id}", id!!).replace("{assetId}", PHOTO)
        when {
            route.endsWith("/avatar") || route.endsWith("/photos") ->
                send(request, token, byteArrayOf(1, 2, 3).takeUnless { route.startsWith("GET") }, ContentType.Image.JPEG)
            else -> send(
                request, token,
                when (route) {
                    "PATCH /api/me" -> json(UpdateMeRequest("Mallory"))
                    "PUT /api/me/push" -> json(PushTokenRequest("fcm-mallory"))
                    "POST /api/me/status" -> json(StatusReport(99))
                    "POST /api/pairing/claim" -> """{"code":"$pairingCode"}"""
                    "POST /api/calls" -> json(StartCallRequest(frameId = frame.deviceId, personId = alice.personId))
                    "PUT /api/admin/frames/{id}" -> json(FrameUpdate("Mallory", "private", FrameSettings()))
                    "PUT /api/admin/frames/{id}/contacts" -> "[]"
                    "POST /api/admin/frames/{id}/command" -> json(FrameCommandRequest(FrameCommands.RELEASE))
                    "PUT /api/admin/persons/{id}" -> json(PersonUpdate("Mallory", isAdmin = true))
                    "PUT /api/admin/devices/{id}" -> json(DeviceUpdate(alice.personId!!))
                    else -> null
                },
            )
        }
    }

    /** Everything a refused request could have changed. */
    private suspend fun TestBackend.everything() = listOf(
        store.persons(),
        store.devices().map { it.copy(lastSeen = null) },
        store.frames(),
        store.frames().map { store.frameContacts(it.deviceId) },
        rooms.closed.toList(),
        push.sent.toList(),
    )

    @Test
    fun `every route is on the list of who may use it`() = testApplication {
        val dir = Files.createTempDirectory("closeby-test").toFile()
        val services = Services.create(Config(databasePath = dir.resolve("test.db").path, cacheDir = dir.path, webDir = dir.resolve("none").path))
        var found = emptySet<String>()
        application {
            closeby(services)
            found = routing { }.getAllRoutes().map { route ->
                val method = generateSequence(route) { it.parent }.firstNotNullOf { it.selector as? HttpMethodRouteSelector }.method.value
                "$method ${route.path}"
            }.toSet()
        }
        startApplication()
        assertEquals(routes.keys.sorted(), found.sorted())
        dir.deleteRecursively()
    }

    @Test
    fun `nothing but the public routes answers without a valid token`() = backend {
        val house = house()
        val revoked = contact(house.alice, "Carol")
        send("DELETE /api/admin/devices/${revoked.deviceId}", house.alice.token)
        val before = everything()

        for (route in routes.filterValues { it != ANYONE }.keys) {
            for (token in listOf(null, "guess", house.alice.token.dropLast(1), house.alice.deviceId, revoked.token)) {
                assertEquals(HttpStatusCode.Unauthorized, attempt(route, house, token).status, "$route with token $token")
            }
        }
        // a token in the address would end up in logs, so it does not count there
        assertEquals(HttpStatusCode.Unauthorized, send("GET /api/me?token=${house.alice.token}&access_token=${house.alice.token}").status)
        assertEquals(before, everything())
    }

    @Test
    fun `a token opens only the routes of its kind of device`() = backend(immich) {
        val house = house()
        val before = everything()

        for ((route, who) in routes) {
            val wrong = when (who) {
                ANYONE, DEVICE -> emptyMap()
                PERSON -> mapOf("frame" to house.frame)
                FRAME -> mapOf("admin" to house.alice, "relative" to house.bob)
                ADMIN -> mapOf("relative" to house.bob, "frame" to house.frame)
            }
            for ((name, auth) in wrong) assertEquals(HttpStatusCode.Forbidden, attempt(route, house, auth.token).status, "$route as $name")
        }
        assertEquals(before, everything())
    }

    @Test
    fun `taking admin rights away works at once`() = backend {
        val alice = admin()
        val bob = contact(alice, "Bob")
        val makeAdmin: suspend (Boolean) -> Unit = {
            assertEquals(HttpStatusCode.NoContent, send("PUT /api/admin/persons/${bob.personId}", alice.token, json(PersonUpdate(isAdmin = it))).status)
        }
        makeAdmin(true)
        assertEquals(HttpStatusCode.OK, send("GET /api/admin/persons", bob.token).status)
        makeAdmin(false)
        assertEquals(HttpStatusCode.Forbidden, send("GET /api/admin/persons", bob.token).status)
        assertEquals(HttpStatusCode.Forbidden, send("POST /api/admin/invites", bob.token).status)
    }

    @Test
    fun `signing out revokes this device and no other`() = backend {
        val alice = admin()
        val pc = pair(alice, DeviceKind.DESKTOP, "PC")
        assertEquals(HttpStatusCode.NoContent, send("DELETE /api/me", pc.token).status)
        assertEquals(HttpStatusCode.Unauthorized, send("GET /api/me", pc.token).status)
        assertEquals(HttpStatusCode.OK, send("GET /api/me", alice.token).status)
    }

    @Test
    fun `a relative reaches only the frames that show them`() = backend(immich) {
        val alice = admin()
        val shown = pair(alice, name = "Kitchen")
        val hidden = pair(alice, name = "Bedroom")
        val bob = contact(alice, "Bob")
        for (frame in listOf(shown, hidden)) setAlbum(alice, frame, "album of ${frame.deviceId}")
        setContacts(alice, hidden, FrameContactEntry(alice.personId!!))

        assertEquals(listOf(shown.deviceId), send("GET /api/frames", bob.token).read<List<FrameRef>>().map { it.id })
        assertEquals(HttpStatusCode.NotFound, send("POST /api/calls", bob.token, json(StartCallRequest(frameId = hidden.deviceId))).status)
        assertEquals(HttpStatusCode.NotFound, send("POST /api/frames/${hidden.deviceId}/photos", bob.token, byteArrayOf(1), ContentType.Image.JPEG).status)
        assertTrue(immich.added.isEmpty())
    }

    @Test
    fun `the last admin with a device keeps it`() = backend {
        val alice = admin()
        val bob = admin("Bob")
        // both are admins, so one of them may go
        assertEquals(HttpStatusCode.NoContent, send("DELETE /api/me", bob.token).status)
        // Bob is still listed as admin but has nothing left to administer with
        val refused = send("DELETE /api/me", alice.token)
        assertEquals(HttpStatusCode.BadRequest, refused.status)
        assertTrue("last admin" in refused.bodyAsText())
        assertEquals(HttpStatusCode.BadRequest, send("DELETE /api/admin/devices/${alice.deviceId}", alice.token).status)
        assertEquals(HttpStatusCode.BadRequest, send("PUT /api/admin/persons/${alice.personId}", alice.token, json(PersonUpdate(isAdmin = false))).status)
        // Bob without a device can go, and so can one of two devices
        assertEquals(HttpStatusCode.NoContent, send("DELETE /api/admin/persons/${bob.personId}", alice.token).status)
        val pc = pair(alice, DeviceKind.DESKTOP, "PC")
        assertEquals(HttpStatusCode.NoContent, send("DELETE /api/me", alice.token).status)
        assertEquals(HttpStatusCode.OK, send("GET /api/admin/persons", pc.token).status)
    }

    @Test
    fun `a shared photo keeps the date it was taken, if that can be`() = backend(immich) {
        val alice = admin()
        val frame = pair(alice)
        setAlbum(alice, frame, "holidays")
        val now = Instant.ofEpochMilli(store.now())
        for (header in listOf("2019-08-03T10:15:30Z", null, "yesterday", "2099-01-01T00:00:00Z")) {
            val headers = if (header == null) emptyMap() else mapOf("X-Taken-At" to header)
            assertEquals(HttpStatusCode.NoContent, send("POST /api/frames/${frame.deviceId}/photos", alice.token, byteArrayOf(1), ContentType.Image.JPEG, headers).status)
        }
        assertEquals(listOf(Instant.parse("2019-08-03T10:15:30Z"), now, now, now), immich.taken.toList())
    }

    @Test
    fun `a frame sees and calls only its own contacts`() = backend {
        val alice = admin()
        val kitchen = pair(alice, name = "Kitchen")
        val bedroom = pair(alice, name = "Bedroom")
        val bob = contact(alice, "Bob")
        setContacts(alice, kitchen, FrameContactEntry(bob.personId!!, autoAnswer = true))
        setContacts(alice, bedroom, FrameContactEntry(alice.personId!!))

        val config: FrameConfig = send("GET /api/frame/config", bedroom.token).read()
        assertEquals(bedroom.deviceId, config.frameId)
        assertEquals(listOf(alice.personId), config.contacts.map { it.personId })
        assertEquals(HttpStatusCode.NotFound, send("POST /api/calls", bedroom.token, json(StartCallRequest(personId = bob.personId))).status)
        // a frame does not call other frames either
        assertEquals(HttpStatusCode.BadRequest, send("POST /api/calls", bedroom.token, json(StartCallRequest(frameId = kitchen.deviceId))).status)
        assertTrue(push.sent.isEmpty())
    }

    @Test
    fun `a frame gets photos of its own album only, also when another frame already loaded them`() = backend(immich) {
        val alice = admin()
        val kitchen = pair(alice, name = "Kitchen")
        val bedroom = pair(alice, name = "Bedroom")
        setAlbum(alice, kitchen, "holidays")
        setAlbum(alice, bedroom, "private")
        assertEquals("preview of $PRIVATE_PHOTO", send("GET /api/photos/$PRIVATE_PHOTO", bedroom.token).bodyAsText())

        assertEquals(listOf(PHOTO), send("GET /api/frame/slideshow", kitchen.token).read<Slideshow>().photos.map { it.id })
        assertEquals(HttpStatusCode.NotFound, send("GET /api/photos/$PRIVATE_PHOTO", kitchen.token).status)

        // without an album there is nothing to see at all
        setAlbum(alice, bedroom, " ")
        assertTrue(send("GET /api/frame/slideshow", bedroom.token).read<Slideshow>().photos.isEmpty())
        assertEquals(HttpStatusCode.NotFound, send("GET /api/photos/$PRIVATE_PHOTO", bedroom.token).status)
    }

    @Test
    fun `answers about an outage name no internals`() = backend(immich) {
        val alice = admin()
        val frame = pair(alice)
        setAlbum(alice, frame, "holidays")
        immich.down = true
        for (answer in listOf(send("GET /api/frame/slideshow", frame.token), send("GET /api/admin/immich/albums", alice.token))) {
            assertEquals(HttpStatusCode.BadGateway, answer.status)
            assertFalse("example.test" in answer.bodyAsText())
        }
        immich.down = false
        assertEquals(1, send("GET /api/frame/slideshow", frame.token).read<Slideshow>().photos.size)
    }

    private companion object {
        const val PHOTO = "11111111-1111-1111-1111-111111111111"
        const val PRIVATE_PHOTO = "22222222-2222-2222-2222-222222222222"
    }

    @Test
    fun `strangers can't fill the memory`() = backend {
        val large = " ".repeat(1024 * 1024)
        for (route in listOf("POST /api/register", "POST /api/pairing/start")) {
            assertEquals(HttpStatusCode.PayloadTooLarge, send(route, body = "$large{}").status, route)
        }
        client.webSocket("/api/ws") {
            send(Frame.Text(large))
            assertEquals(CloseReason.Codes.TOO_BIG, withTimeout(20.seconds) { closeReason.await() }?.knownReason)
        }
    }

    @Test
    fun `pictures are only read up to their limit`() = backend {
        val admin = admin().token
        val limit = 2 * 1024 * 1024
        assertEquals(HttpStatusCode.NoContent, send("PUT /api/me/avatar", admin, ByteArray(limit), ContentType.Image.PNG).status)
        assertEquals(HttpStatusCode.BadRequest, send("PUT /api/me/avatar", admin, ByteArray(limit + 1), ContentType.Image.PNG).status)
        assertEquals(HttpStatusCode.BadRequest, send("PUT /api/me/avatar", admin, ByteArray(0), ContentType.Image.PNG).status)
    }

    @Test
    fun `wrong admin codes are limited`() = backend {
        val invite = invite(admin())
        repeat(10) { assertEquals(HttpStatusCode.Forbidden, register("Mallory", adminCode = "guess$it").status) }
        assertEquals(HttpStatusCode.TooManyRequests, register("Alice", adminCode = TestBackend.ADMIN_CODE).status)
        assertEquals(HttpStatusCode.OK, register("Bob", code = invite).status, "invites still work")
        pass(15.minutes)
        assertEquals(HttpStatusCode.OK, register("Alice", adminCode = TestBackend.ADMIN_CODE).status)
    }

    @Test
    fun `open pairings are limited`() = backend {
        suspend fun start() = send("POST /api/pairing/start", body = """{"kind":"frame","name":"Oma"}""").status
        repeat(100) { assertEquals(HttpStatusCode.OK, start()) }
        assertEquals(HttpStatusCode.TooManyRequests, start())
        pass(10.minutes)
        assertEquals(HttpStatusCode.OK, start())
    }
}
