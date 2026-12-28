package net.pendzialek.closeby

import io.ktor.http.HttpStatusCode
import io.ktor.websocket.Frame
import io.ktor.websocket.WebSocketExtension
import io.ktor.websocket.WebSocketSession
import io.ktor.websocket.readText
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import net.pendzialek.closeby.api.DeviceKind
import net.pendzialek.closeby.api.Event
import net.pendzialek.closeby.api.EventTypes
import net.pendzialek.closeby.api.FrameContactEntry
import net.pendzialek.closeby.api.PartyKind
import net.pendzialek.closeby.api.StartCallRequest
import org.junit.jupiter.api.AfterEach
import java.nio.file.Files
import kotlin.coroutines.EmptyCoroutineContext
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

/** Call signaling on a virtual clock: [pass] runs ring timeouts and the check for dead calls without waiting. */
@OptIn(ExperimentalCoroutinesApi::class)
class CallsTest {
    private val dir = Files.createTempDirectory("closeby-calls").toFile()
    private val db = Db(dir.resolve("test.db").path)
    private val store = Store(db)
    private val hub = Hub()
    private val push = RecordingPush()
    private val rooms = RecordingRooms()
    private val time = StandardTestDispatcher()
    private var calls = calls(graceMs = 0)

    private fun calls(graceMs: Long) =
        Calls(Config(ringTimeoutSeconds = 45, staleCallGraceMs = graceMs), store, hub, push, rooms, CoroutineScope(SupervisorJob() + time))

    @AfterEach
    fun cleanUp() {
        db.close()
        dir.deleteRecursively()
    }

    private fun pass(duration: Duration) {
        time.scheduler.advanceTimeBy(duration)
        time.scheduler.runCurrent()
    }

    /** An open websocket that keeps what it is sent. */
    private class Listener : WebSocketSession {
        private val sent = Channel<Frame>(Channel.UNLIMITED)
        override val coroutineContext = EmptyCoroutineContext
        override val incoming = Channel<Frame>()
        override val outgoing = sent
        override val extensions = emptyList<WebSocketExtension<*>>()
        override var masking = false
        override var maxFrameSize = Long.MAX_VALUE
        override suspend fun flush() = Unit
        @Suppress("OVERRIDE_DEPRECATION")
        override fun terminate() = Unit

        /** Events since the last look. */
        fun events(): List<Event> = generateSequence { sent.tryReceive().getOrNull() }.map { apiJson.decodeFromString<Event>((it as Frame.Text).readText()) }.toList()

        /** The same, shortened to `type` or `type:reason`. */
        fun heard() = events().map { listOfNotNull(it.type, it.reason).joinToString(":") }
    }

    private suspend fun listen(device: Device) = Listener().also { hub.add(device.id, it) }

    /** A person with one device; [push] is the FCM token of a phone. */
    private suspend fun person(name: String, kind: DeviceKind = DeviceKind.PHONE, push: String? = null): Device {
        val (_, deviceId) = store.registerPerson(name, false, kind, "$name device", Secrets.newId(), null)!!
        if (push != null) store.setFcmToken(deviceId, push)
        return store.device(deviceId)!!
    }

    private suspend fun pair(by: Device, kind: DeviceKind, name: String): Device {
        val id = Secrets.newId()
        store.createPairing(id, id, "", kind, name, Long.MAX_VALUE)
        return store.device(store.completePairing(store.pairing(id)!!, by.personId.takeIf { kind != DeviceKind.FRAME }, Secrets.newToken(), by.personId!!)!!)!!
    }

    private suspend fun frame(vararg contacts: Pair<Device, Boolean>): Device = pair(contacts.first().first, DeviceKind.FRAME, "Living room").also { frame ->
        store.setFrameContacts(frame.id, contacts.map { (device, autoAnswer) -> FrameContactEntry(device.personId!!, autoAnswer) })
    }

    private suspend fun ring(from: Device, to: Device): String = calls.start(
        from, if (from.kind == DeviceKind.FRAME) StartCallRequest(personId = to.personId) else StartCallRequest(frameId = to.id),
    ).callId

    private suspend fun assertRefused(status: HttpStatusCode, action: suspend () -> Unit) {
        assertEquals(status, assertFailsWith<ApiException> { action() }.status)
    }

    // ---- ringing ----

    @Test
    fun `an unanswered call ends as missed when the ring time is over`() = runBlocking<Unit> {
        val pc = person("Bob", DeviceKind.DESKTOP)
        val frame = frame(pc to false)
        val (atFrame, atPc) = listOf(listen(frame), listen(pc))
        val call = ring(frame, pc)
        assertEquals(listOf("call.incoming"), atPc.heard())

        pass(45.seconds - 1.milliseconds)
        assertTrue(atFrame.heard().isEmpty() && atPc.heard().isEmpty())
        pass(1.milliseconds)
        assertEquals(listOf("call.ended:missed"), atFrame.heard())
        assertEquals(listOf("call.ended:missed"), atPc.heard())

        // too late to pick up, and both are free for the next call
        assertRefused(HttpStatusCode.NotFound) { calls.accept(pc, call) }
        assertRefused(HttpStatusCode.NotFound) { calls.decline(pc, call) }
        assertRefused(HttpStatusCode.NotFound) { calls.end(frame, call) }
        ring(pc, frame)
    }

    @Test
    fun `phones learn that an unanswered call is over, and its room is closed`() = runBlocking<Unit> {
        val phone = person("Bob", push = "fcm-bob")
        val frame = frame(phone to false)
        val call = ring(frame, phone)
        pass(45.seconds)
        assertEquals(listOf("call.incoming", "call.ended:missed"), push.to("fcm-bob"))
        assertEquals(listOf(call), rooms.closed.toList())
    }

    @Test
    fun `an answered call outlives the ring time`() = runBlocking<Unit> {
        val pc = person("Bob", DeviceKind.DESKTOP)
        val frame = frame(pc to false)
        val atFrame = listen(frame)
        val call = ring(frame, pc)
        pass(44.seconds)
        calls.accept(pc, call)
        pass(10.minutes)
        assertEquals(listOf("call.accepted"), atFrame.heard())
        assertTrue(rooms.closed.isEmpty())
        calls.end(frame, call)
        assertEquals(listOf(call), rooms.closed.toList())
    }

    @Test
    fun `the first device to accept takes the call, the others stop ringing`() = runBlocking<Unit> {
        val phone = person("Bob", push = "fcm-bob")
        val pc = pair(phone, DeviceKind.DESKTOP, "PC")
        val frame = frame(phone to false)
        val (atFrame, atPc) = listOf(listen(frame), listen(pc))
        val call = ring(frame, phone)

        val join = calls.accept(pc, call)
        assertEquals("$call/${pc.id}/Bob", join.token)
        assertEquals(listOf("call.accepted"), atFrame.heard())
        assertEquals(listOf("call.incoming", "call.taken"), push.to("fcm-bob"))
        assertTrue(atPc.heard().none { it.startsWith("call.ended") })

        // the phone was too late: it can neither join nor end what the PC took
        assertRefused(HttpStatusCode.Conflict) { calls.accept(phone, call) }
        assertRefused(HttpStatusCode.Conflict) { calls.decline(phone, call) }
        assertRefused(HttpStatusCode.NotFound) { calls.end(phone, call) }
        assertTrue(rooms.closed.isEmpty())

        calls.end(pc, call)
        assertEquals(listOf("call.ended:hangup"), atFrame.heard())
        assertEquals(listOf(call), rooms.closed.toList())
    }

    @Test
    fun `declining ends the call on every device`() = runBlocking<Unit> {
        val phone = person("Bob", push = "fcm-bob")
        val pc = pair(phone, DeviceKind.DESKTOP, "PC")
        val frame = frame(phone to false)
        val atFrame = listen(frame)
        val call = ring(frame, phone)
        calls.decline(pc, call)
        assertEquals(listOf("call.declined"), atFrame.heard())
        assertEquals(listOf("call.incoming", "call.ended:declined"), push.to("fcm-bob"))
        assertEquals(listOf(call), rooms.closed.toList())
        assertRefused(HttpStatusCode.NotFound) { calls.accept(phone, call) }
    }

    @Test
    fun `a caller who gives up stops the ringing`() = runBlocking<Unit> {
        val phone = person("Bob", push = "fcm-bob")
        val frame = frame(phone to false)
        val call = ring(frame, phone)
        calls.end(frame, call)
        assertEquals(listOf("call.incoming", "call.ended:cancelled"), push.to("fcm-bob"))
        assertRefused(HttpStatusCode.NotFound) { calls.accept(phone, call) }
        // the ring time of the old call must not touch a new one
        pass(40.seconds)
        val second = ring(frame, phone)
        pass(10.seconds)
        calls.accept(phone, second)
    }

    @Test
    fun `a second tab of the same device stops ringing too`() = runBlocking<Unit> {
        val pc = person("Bob", DeviceKind.DESKTOP)
        val frame = frame(pc to false)
        val tab = listen(pc)
        calls.decline(pc, ring(frame, pc))
        assertEquals(listOf("call.incoming", "call.ended:declined"), tab.heard())
        calls.accept(pc, ring(frame, pc))
        assertEquals(listOf("call.incoming", "call.taken"), tab.heard())
    }

    // ---- who may do what ----

    @Test
    fun `a frame answers by itself only for contacts who are allowed to`() = runBlocking<Unit> {
        val alice = person("Alice")
        val bob = person("Bob")
        val frame = frame(alice to true, bob to false)
        val atFrame = listen(frame)
        for ((caller, allowed) in listOf(alice to true, bob to false)) {
            val call = ring(caller, frame)
            val incoming = atFrame.events().single()
            assertEquals(EventTypes.CALL_INCOMING, incoming.type)
            assertEquals(call, incoming.callId)
            assertEquals(caller.personId, incoming.from?.id)
            assertEquals(PartyKind.PERSON, incoming.from?.kind)
            assertEquals(allowed, incoming.autoAnswer)
            calls.end(caller, call)
            atFrame.events()
        }
        // the permission is about the frame, a relative's phone always asks
        val atPhone = listen(alice)
        ring(frame, alice)
        assertEquals(false, atPhone.events().single().autoAnswer)
    }

    @Test
    fun `only the devices of a call can touch it`() = runBlocking<Unit> {
        val bob = person("Bob")
        val carol = person("Carol")
        val frame = frame(bob to true, carol to true)
        val call = ring(bob, frame)
        for (action in listOf<suspend (Device) -> Unit>({ calls.accept(it, call) }, { calls.decline(it, call) }, { calls.end(it, call) })) {
            assertRefused(HttpStatusCode.NotFound) { action(carol) }
        }
        // the caller can hang up, but not answer for the frame
        assertRefused(HttpStatusCode.NotFound) { calls.accept(bob, call) }
        assertRefused(HttpStatusCode.NotFound) { calls.decline(bob, call) }
        // ringing is declined, not ended
        assertRefused(HttpStatusCode.NotFound) { calls.end(frame, call) }
        calls.accept(frame, call)
    }

    @Test
    fun `whoever is in a call is busy for everybody else`() = runBlocking<Unit> {
        val bob = person("Bob")
        val carol = person("Carol")
        val kitchen = frame(bob to false, carol to false)
        val bedroom = frame(bob to false, carol to false)
        val atKitchen = listen(kitchen)
        val call = ring(bob, kitchen)
        atKitchen.events()
        suspend fun othersAreRefused() {
            assertRefused(HttpStatusCode.Conflict) { ring(carol, kitchen) }
            assertRefused(HttpStatusCode.Conflict) { ring(bedroom, bob) }
            assertRefused(HttpStatusCode.Conflict) { ring(kitchen, carol) }
        }
        othersAreRefused()
        calls.accept(kitchen, call)
        othersAreRefused()
        assertTrue(atKitchen.events().none { it.type == EventTypes.CALL_INCOMING }, "a refused call does not ring")
        ring(bedroom, carol)
    }

    @Test
    fun `when both sides call at the same moment only one call rings`() = runBlocking<Unit> {
        val phone = person("Bob")
        val frame = frame(phone to false)
        repeat(20) {
            val attempts = listOf(phone to frame, frame to phone).map { (from, to) -> async(Dispatchers.Default) { from to runCatching { ring(from, to) } } }.awaitAll()
            val (caller, call) = attempts.single { (_, result) -> result.isSuccess }
            val refused = attempts.single { (_, result) -> result.isFailure }.second.exceptionOrNull() as ApiException
            assertEquals(HttpStatusCode.Conflict to "busy", refused.status to refused.message)
            calls.end(caller, call.getOrThrow())
        }
    }

    @Test
    fun `a person without any device is unreachable`() = runBlocking<Unit> {
        val bob = person("Bob")
        val frame = frame(bob to false)
        store.deleteDevice(bob.id)
        val refused = assertFailsWith<ApiException> { ring(frame, bob) }
        assertEquals(HttpStatusCode.Conflict to "unreachable", refused.status to refused.message)
    }

    // ---- calls whose clients vanished ----

    @Test
    fun `an answered call ends by itself once its room is empty`() = runBlocking<Unit> {
        val pc = person("Bob", DeviceKind.DESKTOP)
        val frame = frame(pc to false)
        val (atFrame, atPc) = listOf(listen(frame), listen(pc))
        val call = ring(frame, pc)
        calls.accept(pc, call)
        rooms.participants = 1
        pass(1.minutes)
        assertEquals(listOf("call.accepted"), atFrame.heard())

        rooms.participants = 0
        pass(30.seconds)
        assertEquals(listOf("call.ended:hangup"), atFrame.heard())
        assertEquals("call.ended:hangup", atPc.heard().last())
        assertEquals(listOf(call), rooms.closed.toList())
        pass(1.minutes)
        assertEquals(1, rooms.closed.size, "only once")
    }

    @Test
    fun `nobody is cut off because LiveKit does not answer or the call has just begun`() = runBlocking<Unit> {
        val pc = person("Bob", DeviceKind.DESKTOP)
        val carol = person("Carol")
        val frame = frame(pc to false, carol to false)
        rooms.participants = null
        val call = ring(frame, pc)
        calls.accept(pc, call)
        pass(10.minutes)
        assertRefused(HttpStatusCode.Conflict) { ring(carol, frame) }
        calls.end(pc, call)

        // answered a moment ago (real clock), both sides are still joining the empty room
        calls = calls(graceMs = 60 * 60 * 1000)
        rooms.closed.clear()
        rooms.participants = 0
        val fresh = ring(frame, pc)
        calls.accept(pc, fresh)
        pass(1.minutes)
        assertRefused(HttpStatusCode.Conflict) { ring(carol, frame) }
        assertTrue(rooms.closed.isEmpty())
    }

    // ---- push ----

    @Test
    fun `a push carries what the phone shows, and only phones get one`() = runBlocking<Unit> {
        val phone = person("Bob", push = "fcm-bob")
        val pc = pair(phone, DeviceKind.DESKTOP, "PC").let { store.setFcmToken(it.id, "fcm-pc"); store.device(it.id)!! }
        val frame = frame(phone to false)
        val call = ring(frame, phone)
        assertEquals(
            listOf(
                "fcm-bob" to mapOf(
                    "type" to "call.incoming", "callId" to call, "fromKind" to "frame", "fromId" to frame.id, "fromName" to "Living room", "autoAnswer" to "false",
                ),
            ),
            push.sent.toList(),
        )
        calls.accept(pc, call)
    }

    @Test
    fun `an uninstalled app loses its push token, a failed push does not, and the call goes on`() = runBlocking<Unit> {
        val phone = person("Bob", push = "fcm-bob")
        val frame = frame(phone to false)
        push.result = PushResult.FAILED
        calls.end(frame, ring(frame, phone))
        assertEquals("fcm-bob", store.device(phone.id)?.fcmToken)

        push.result = PushResult.UNREGISTERED
        val call = ring(frame, phone)
        assertNull(store.device(phone.id)?.fcmToken)
        calls.accept(phone, call)
    }
}
