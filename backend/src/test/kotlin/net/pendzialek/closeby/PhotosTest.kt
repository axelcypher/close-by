package net.pendzialek.closeby

import io.ktor.client.HttpClient
import io.ktor.client.engine.ProxyBuilder
import io.ktor.client.engine.cio.CIO
import io.ktor.client.engine.http
import io.ktor.client.plugins.HttpTimeout
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.yield
import net.pendzialek.closeby.api.ImmichAlbum
import net.pendzialek.closeby.api.SlideshowPhoto
import org.junit.jupiter.api.AfterEach
import java.net.InetAddress
import java.net.ServerSocket
import java.nio.file.Files
import java.time.Instant
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Photos on their way from Immich to a frame and back. */
class PhotosTest {
    private val dir = Files.createTempDirectory("closeby-photos").toFile()
    private val previews = dir.resolve("previews")
    private val immich = FakeAlbums("holidays" to listOf(PHOTO))
    private var now = 0L

    /** What a (re)started backend has. */
    private fun service(source: PhotoSource = immich) = PhotoService(source, dir.path) { now }

    private suspend fun PhotoService.previewText(assetId: String) = preview("holidays", assetId)?.decodeToString()

    @AfterEach
    fun cleanUp() {
        dir.deleteRecursively()
    }

    // ---- cache ----

    @Test
    fun `a preview is loaded once and is still there after a restart`() = runBlocking<Unit> {
        val service = service()
        repeat(2) { assertEquals("preview of $PHOTO", service.previewText(PHOTO)) }
        assertEquals("preview of $PHOTO", service().previewText(PHOTO))
        assertEquals(listOf(PHOTO), immich.previews.toList())
    }

    @Test
    fun `only asset ids reach Immich and the disk, whatever the album lists`() = runBlocking<Unit> {
        dir.resolve("secret.jpg").writeText("secret")
        val strange = listOf("../secret", "..\\secret", "../../../../../../../../../../../etc/", "", "$PHOTO/../../secret", "$PHOTO?size=original")
        immich.albums["holidays"] = strange
        val service = service()
        for (id in strange) assertNull(service.previewText(id), id)
        assertTrue(immich.previews.isEmpty())
        assertTrue(previews.list()!!.isEmpty())
    }

    @Test
    fun `cleaning up deletes the previews no album shows any more`() = runBlocking<Unit> {
        immich.albums["holidays"] = listOf(PHOTO, OTHER)
        val service = service()
        service.previewText(PHOTO)
        service.previewText(OTHER)
        immich.albums["holidays"] = listOf(OTHER)
        assertEquals(0, service.cleanUp(setOf("holidays"))) // the list is still cached
        now += 6.minutes.inWholeMilliseconds
        assertEquals(1, service.cleanUp(setOf("holidays")))
        assertEquals(listOf("$OTHER.jpg"), previews.list()!!.toList())
    }

    @Test
    fun `cleaning up deletes nothing while Immich is down`() = runBlocking<Unit> {
        service().previewText(PHOTO)
        immich.down = true
        assertFailsWith<PhotoSourceException> { service().cleanUp(setOf("holidays")) }
        assertEquals(listOf("$PHOTO.jpg"), previews.list()!!.toList())
    }

    @Test
    fun `a photo taken out of the album is gone after five minutes, though it is on the disk`() = runBlocking<Unit> {
        val service = service()
        service.previewText(PHOTO)
        immich.albums["holidays"] = listOf(OTHER)
        now += 5.minutes.inWholeMilliseconds - 1
        assertEquals("preview of $PHOTO", service.previewText(PHOTO))
        assertNull(service.previewText(OTHER))
        now += 1
        assertNull(service.previewText(PHOTO))
        assertEquals("preview of $OTHER", service.previewText(OTHER))
    }

    @Test
    fun `a photo shared by a relative shows on the next load`() = runBlocking<Unit> {
        val service = service()
        service.slideshow("holidays")
        immich.albums["holidays"] = listOf(PHOTO, OTHER)
        service.add("holidays", byteArrayOf(1), "image/jpeg", "a.jpg", TAKEN)
        assertEquals(listOf(PHOTO, OTHER), service.slideshow("holidays").map { it.id })
    }

    @Test
    fun `the rest of an aborted download is never shown`() = runBlocking<Unit> {
        previews.mkdirs()
        previews.resolve("$PHOTO.part").writeText("prev")
        assertEquals("preview of $PHOTO", service().previewText(PHOTO))
        assertEquals("preview of $PHOTO", service().previewText(PHOTO))
        assertEquals(mapOf("$PHOTO.jpg" to "preview of $PHOTO"), previews.listFiles()!!.associate { it.name to it.readText() })
    }

    @Test
    fun `an outage is passed on, leaves nothing on the disk and is over with the next try`() = runBlocking<Unit> {
        val service = service()
        service.slideshow("holidays")
        immich.down = true
        assertFailsWith<PhotoSourceException> { service.previewText(PHOTO) }
        assertTrue(previews.list()!!.isEmpty())
        now += 5.minutes.inWholeMilliseconds
        assertFailsWith<PhotoSourceException> { service.slideshow("holidays") }
        immich.down = false
        assertEquals("preview of $PHOTO", service.previewText(PHOTO))
    }

    @Test
    fun `several frames loading the same photo at once leave it complete for everybody after them`() = runBlocking<Unit> {
        val service = service()
        (1..20).map { async(Dispatchers.Default) { assertNotNull(service.previewText(PHOTO)) } }.awaitAll()
        assertEquals("preview of $PHOTO", service.previewText(PHOTO))
        assertEquals(listOf("$PHOTO.jpg"), previews.list()!!.toList())
    }

    @Test
    fun `a photo that is still being written is not shown`() = runBlocking<Unit> {
        val photo = ByteArray(32 * 1024 * 1024) { 1 }
        val requests = AtomicInteger()
        val service = service(object : PhotoSource by immich {
            override suspend fun preview(assetId: String): ByteArray {
                // Immich answers the second frame while the photo of the first one is on its way to the disk
                if (requests.getAndIncrement() > 0) withTimeoutOrNull(5.seconds) { while (previews.listFiles()!!.none { it.length() > photo.size * 3 / 4 }) yield() }
                return photo
            }
        })
        val first = List(2) { async(Dispatchers.Default) { service.preview("holidays", PHOTO) } }
        withTimeout(20.seconds) { while (!previews.resolve("$PHOTO.jpg").exists()) yield() }
        val third = service.preview("holidays", PHOTO)!!
        assertEquals(photo.size, third.count { it == 1.toByte() })
        first.awaitAll()
    }

    // ---- Immich ----

    private fun source(server: LocalServer) = ImmichPhotoSource(server.url, API_KEY) { HttpClient(CIO) }

    @Test
    fun `albums and their images come from Immich, videos stay out`() = runBlocking<Unit> {
        val answers = mapOf(
            "GET /api/albums" to """[{"id":"a","albumName":"Holidays","assetCount":2,"shared":true}]""",
            "GET /api/albums/a?withoutAssets=false" to """
                {"id":"a","albumName":"Holidays","assetCount":2,"assets":[
                    {"id":"$PHOTO","type":"IMAGE","fileCreatedAt":"2026-03-27T12:00:00Z"},{"id":"$OTHER","type":"VIDEO"}]}
            """,
            "GET /api/assets/$PHOTO/thumbnail?size=preview" to "jpeg",
        )
        LocalServer { request, _ -> answers[request]?.let { 200 to it } ?: (404 to "") }.use { server ->
            val source = source(server)
            assertEquals(listOf(ImmichAlbum("a", "Holidays", 2)), source.albums())
            assertEquals(listOf(SlideshowPhoto(PHOTO, "2026-03-27T12:00:00Z")), source.albumPhotos("a"))
            assertEquals("jpeg", source.preview(PHOTO).decodeToString())
            assertEquals(setOf<String?>(API_KEY), server.requests.map { it.headers["x-api-key"] }.toSet())
        }
    }

    @Test
    fun `an album whose images Immich leaves out is searched page by page`() = runBlocking<Unit> {
        LocalServer { request, body ->
            200 to when {
                request.startsWith("GET") -> """{"id":"a","albumName":"Holidays","assetCount":2}"""
                """"page":1""" in body -> """{"assets":{"items":[{"id":"$PHOTO"}],"nextPage":"2"}}"""
                else -> """{"assets":{"items":[{"id":"$OTHER"}],"nextPage":null}}"""
            }
        }.use { server ->
            assertEquals(listOf(PHOTO, OTHER), source(server).albumPhotos("a").map { it.id })
            assertEquals(3, server.requests.size)
            assertTrue(server.requests.drop(1).all { """"albumIds":["a"]""" in it.body })
        }
    }

    @Test
    fun `whatever goes wrong at Immich is a photo error without the api key`() = runBlocking<Unit> {
        val answers = listOf(401 to """{"message":"Invalid API key"}""", 500 to "", 200 to "<html>", 200 to "[{}]", 200 to "")
        for (answer in answers) LocalServer { _, _ -> answer }.use { server ->
            val source = source(server)
            val preview: suspend () -> Unit = { source.preview(PHOTO) }
            val calls = listOfNotNull<suspend () -> Unit>(
                { source.albums() },
                { source.albumPhotos("a") },
                { source.addToAlbum("a", byteArrayOf(1), "image/jpeg", "a.jpg", TAKEN) },
                // any body is a picture as long as Immich says it is fine
                preview.takeIf { answer.first != 200 },
            )
            for (call in calls) assertFalse(API_KEY in assertFailsWith<PhotoSourceException>("$answer") { call() }.message!!)
        }
    }

    @Test
    fun `an Immich that is down or hangs is a photo error too`() = runBlocking<Unit> {
        ServerSocket(0, 1, InetAddress.getByName("127.0.0.1")).use { silent ->
            val impatient = ImmichPhotoSource("http://127.0.0.1:${silent.localPort}", API_KEY) {
                HttpClient(CIO) { install(HttpTimeout) { requestTimeoutMillis = 200 } }
            }
            assertFailsWith<PhotoSourceException> { impatient.albums() }
            silent.close()
            assertFailsWith<PhotoSourceException> { impatient.albums() }
        }
    }

    @Test
    fun `a connection that got stuck while Immich was down does not stay`() = runBlocking<Unit> {
        val nobody = LocalServer { _, _ -> 200 to "" }.also { it.close() }.url
        val clients = ArrayDeque(listOf(HttpClient(CIO) { engine { proxy = ProxyBuilder.http(nobody) } }, HttpClient(CIO)))
        LocalServer { _, _ -> 200 to "[]" }.use { server ->
            val source = ImmichPhotoSource(server.url, API_KEY) { clients.removeFirst() }
            assertFailsWith<PhotoSourceException> { source.albums() }
            assertTrue(source.albums().isEmpty())
        }
    }

    @Test
    fun `a shared photo is uploaded and put into the album, the same one twice under the same id`() = runBlocking<Unit> {
        LocalServer { request, _ -> if (request == "POST /api/assets") 201 to """{"id":"$PHOTO","status":"created"}""" else 200 to "[]" }.use { server ->
            val source = source(server)
            for (image in listOf("one", "one", "two")) source.addToAlbum("a", image.toByteArray(), "image/png", "closeby-1.png", TAKEN)
            val (uploads, additions) = server.requests.partition { it.request == "POST /api/assets" }
            assertTrue(uploads.all { API_KEY == it.headers["x-api-key"] && "filename=\"closeby-1.png\"" in it.body && "image/png" in it.body })
            // created and modified: Immich sorts by this, the shrunk image itself carries no date
            assertTrue(uploads.all { it.body.split(TAKEN.toString()).size == 3 })
            val ids = uploads.map { Regex("closeby-[0-9a-f]{32}").find(it.body)!!.value }
            assertEquals(ids[0], ids[1])
            assertTrue(ids[1] != ids[2])
            assertEquals(setOf("PUT /api/albums/a/assets" to """{"ids":["$PHOTO"]}"""), additions.map { it.request to it.body }.toSet())
        }
    }

    @Test
    fun `a photo that is uploaded but not in the album counts as failed`() = runBlocking<Unit> {
        LocalServer { request, _ -> if (request == "POST /api/assets") 201 to """{"id":"$PHOTO"}""" else 403 to "no permission" }.use { server ->
            assertFailsWith<PhotoSourceException> { source(server).addToAlbum("a", byteArrayOf(1), "image/jpeg", "a.jpg", TAKEN) }
        }
    }

    private companion object {
        val TAKEN: Instant = Instant.parse("2019-08-03T10:15:30Z")
        const val PHOTO = "11111111-1111-1111-1111-111111111111"
        const val OTHER = "22222222-2222-2222-2222-222222222222"
        const val API_KEY = "immich-key"
    }
}
