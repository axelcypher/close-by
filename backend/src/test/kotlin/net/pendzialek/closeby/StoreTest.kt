package net.pendzialek.closeby

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import net.pendzialek.closeby.api.DeviceKind
import net.pendzialek.closeby.api.DeviceStatus
import net.pendzialek.closeby.api.FrameContactEntry
import net.pendzialek.closeby.api.FrameSettings
import org.junit.jupiter.api.AfterEach
import java.io.File
import java.nio.file.Files
import java.sql.DriverManager
import java.sql.SQLException
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/** What is on disk: updates, restarts, writes that fail, many at once. */
class StoreTest {
    private val dir = Files.createTempDirectory("closeby-store").toFile()
    private val file = dir.resolve("closeby.db")
    private val open = mutableListOf<Db>()

    private fun open(file: File = this.file) = Store(Db(file.path).also(open::add)) { 1000 }

    private fun closeAll() {
        open.forEach(Db::close)
        open.clear()
    }

    @AfterEach
    fun cleanUp() {
        closeAll()
        dir.deleteRecursively()
    }

    /** Looks at the file itself, past the backend. */
    private fun rows(query: String, file: File = this.file): List<List<Any?>> = DriverManager.getConnection("jdbc:sqlite:${file.path}").use { connection ->
        connection.createStatement().executeQuery(query).let { rs ->
            buildList { while (rs.next()) add((1..rs.metaData.columnCount).map(rs::getObject)) }
        }
    }

    private fun script(sql: String) = DriverManager.getConnection("jdbc:sqlite:${file.path}").use { it.createStatement().executeUpdate(sql) }

    private suspend fun Store.newPerson(name: String, tokenHash: String = Secrets.newId(), inviteCode: String? = null) =
        registerPerson(name, false, DeviceKind.PHONE, "$name device", tokenHash, inviteCode)

    private suspend fun Store.pairFrame(owner: String): String {
        createPairing("pairing", "CODE", "", DeviceKind.FRAME, "Living room", Long.MAX_VALUE)
        return completePairing(pairing("pairing")!!, null, Secrets.newToken(), owner)!!
    }

    // ---- updates ----

    @Test
    fun `a database of the first version keeps everything and gets what is new`() = runBlocking<Unit> {
        script(javaClass.getResource("/closeby-v1.sql")!!.readText())
        repeat(2) { start ->
            val store = open()
            assertEquals(
                listOf(Person("alice", "Alice", "Daughter", true, 7), Person("bob", "Bob", null, false, null)),
                store.persons(),
            )
            assertEquals(listOf<Byte>(1, 2), store.avatar("alice")?.bytes?.toList())
            assertEquals(
                Device("phone", DeviceKind.PHONE, "Phone", "alice", "fcm-alice", 12, DeviceStatus(battery = 80), 5),
                store.deviceByTokenHash("hash-phone"),
            )
            assertEquals(listOf("phone", "pc", "frame"), store.devices().map { it.id })
            assertEquals(
                PhotoFrame("frame", "Living room", "album", FrameSettings(slideshowIntervalSeconds = 30), avatarVersion = if (start == 0) null else 1000),
                store.frame("frame"),
            )
            assertEquals(listOf("bob" to false, "alice" to true), store.frameContacts("frame").map { it.person.id to it.autoAnswer })
            // came with the second version
            store.setFrameAvatar("frame", Avatar(byteArrayOf(3), "image/webp"))
            assertEquals(listOf<Byte>(3), store.frameAvatar("frame")?.bytes?.toList())
            closeAll()
        }
        assertNotNull(open().newPerson("Carol", inviteCode = "ABCDEFGHJK"))
    }

    @Test
    fun `an updated database has the same columns as a new one`() {
        script(javaClass.getResource("/closeby-v1.sql")!!.readText())
        open()
        val fresh = dir.resolve("fresh.db").also(::open)
        val columns = """
            SELECT t.name, c.name, c.type, c."notnull", c.dflt_value, c.pk FROM sqlite_master t JOIN pragma_table_info(t.name) c
            WHERE t.type = 'table' ORDER BY t.name, c.name
        """
        assertEquals(rows(columns, fresh), rows(columns))
        assertEquals(rows("PRAGMA user_version", fresh), rows("PRAGMA user_version"))
    }

    @Test
    fun `an older backend does not spoil the database for the newer one`() {
        open()
        closeAll()
        val newer = (rows("PRAGMA user_version").single().single() as Int) + 1
        script("PRAGMA user_version = $newer")
        // it starts and works, or a rollback would leave everybody without calls
        runBlocking { assertNotNull(open().newPerson("Alice")) }
        assertEquals(newer, rows("PRAGMA user_version").single().single())
    }

    // ---- files ----

    @Test
    fun `everything is still there after a restart, also below a folder with spaces`() = runBlocking<Unit> {
        val file = dir.resolve("living room (old)/close by.db").apply { parentFile.mkdirs() }
        val (alice, phone) = open(file).newPerson("Alice", tokenHash = "hash")!!
        val frame = open.last().let { Store(it) }.pairFrame(alice)
        closeAll()

        val store = open(file)
        assertEquals(phone, store.deviceByTokenHash("hash")?.id)
        assertEquals(listOf(alice), store.frameContacts(frame).map { it.person.id })
        assertEquals(listOf(file.name), dir.walk().filter { it.isFile && it.extension == "db" }.map { it.name }.toList())
    }

    @Test
    fun `a damaged database stops the start and stays as it is`() {
        val rest = "not a database any more, but perhaps there is something to rescue\n".repeat(100)
        file.writeText(rest)
        assertFailsWith<SQLException> { open() }
        assertEquals(rest, file.readText())
    }

    // ---- writes ----

    @Test
    fun `a write that fails halfway changes nothing and does not block the next one`() = runBlocking<Unit> {
        val store = open()
        val alice = store.newPerson("Alice", tokenHash = "taken")!!.first
        val frame = store.pairFrame(alice)
        store.setFrameContacts(frame, listOf(FrameContactEntry(alice, autoAnswer = true)))
        assertFailsWith<SQLException> { store.setFrameContacts(frame, listOf(FrameContactEntry(alice), FrameContactEntry("nobody"))) }
        assertEquals(listOf(alice to true), store.frameContacts(frame).map { it.person.id to it.autoAnswer })

        // the invite is used up first, so it has to come back
        store.createInvite(alice, "INVITE", 2000)
        assertFailsWith<SQLException> { store.newPerson("Bob", tokenHash = "taken", inviteCode = "INVITE") }
        assertEquals(listOf("Alice"), store.persons().map { it.name })
        assertNotNull(store.newPerson("Bob", inviteCode = "INVITE"))
        assertNull(store.newPerson("Carol", inviteCode = "INVITE"))
    }

    @Test
    fun `many registrations at once all arrive, each with its own place on the frame`() = runBlocking<Unit> {
        val store = open()
        val alice = store.newPerson("Alice")!!.first
        val frame = store.pairFrame(alice)
        val others = (1..40).map { async(Dispatchers.Default) { store.newPerson("Person $it")!!.first } }.awaitAll()
        assertEquals(others.toSet() + alice, store.frameContacts(frame).map { it.person.id }.toSet())
        assertEquals((0..40).toList(), rows("SELECT position FROM frame_contacts ORDER BY position").map { it.single() })
    }

    @Test
    fun `a push token belongs to the device that reported it last`() = runBlocking<Unit> {
        val store = open()
        val (old, new) = listOf("Alice", "Bob").map { store.newPerson(it)!!.second }
        store.setFcmToken(old, "fcm")
        store.setFcmToken(new, "fcm")
        // two devices with it would ring the same phone for both persons
        assertEquals(listOf(null, "fcm"), listOf(old, new).map { store.device(it)?.fcmToken })
        store.setFcmToken(old, null)
        assertEquals("fcm", store.device(new)?.fcmToken)
    }

    @Test
    fun `a report without a version keeps the known one`() = runBlocking<Unit> {
        val store = open()
        val phone = store.newPerson("Alice")!!.second
        store.setStatus(phone, 12, DeviceStatus(battery = 50, charging = true))
        store.setStatus(phone, null, DeviceStatus(battery = 40))
        assertEquals(12 to DeviceStatus(battery = 40), store.device(phone)?.let { it.appVersion to it.status })
    }
}
