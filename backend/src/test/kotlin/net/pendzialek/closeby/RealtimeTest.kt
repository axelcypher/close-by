package net.pendzialek.closeby

import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.statement.HttpResponse
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import kotlinx.coroutines.withTimeout
import net.pendzialek.closeby.api.CallJoin
import net.pendzialek.closeby.api.DeviceKind
import net.pendzialek.closeby.api.DeviceUpdate
import net.pendzialek.closeby.api.Event
import net.pendzialek.closeby.api.EventTypes
import net.pendzialek.closeby.api.FrameCommandRequest
import net.pendzialek.closeby.api.FrameCommands
import net.pendzialek.closeby.api.FrameContactEntry
import net.pendzialek.closeby.api.FrameRef
import net.pendzialek.closeby.api.PersonUpdate
import net.pendzialek.closeby.api.StartCallRequest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.seconds

/** The websocket: who gets in, who is thrown out, who hears what. */
class RealtimeTest {
    private val revoked = CloseReason(CloseReason.Codes.VIOLATED_POLICY, "revoked")

    @Test
    fun `phones and PCs hear about their frames and rights`() = backend {
        val alice = admin()
        val bob = contact(alice, "Bob")
        val frame = pair(alice)
        connected(bob.token) {
            suspend fun hears(what: String, action: suspend () -> HttpResponse) {
                assertEquals(HttpStatusCode.NoContent, action().status, what)
                services.hub.send(bob.deviceId, Event("marker"))
                assertEquals(1, before("marker").first.count { it.type == EventTypes.CONFIG_CHANGED }, what)
            }
            hears("gets the frame") { setContacts(alice, frame, FrameContactEntry(alice.personId!!), FrameContactEntry(bob.personId!!)) }
            hears("its name or album") { setAlbum(alice, frame, "holidays") }
            hears("loses the frame") { setContacts(alice, frame, FrameContactEntry(alice.personId!!)) }
            hears("becomes admin") { send("PUT /api/admin/persons/${bob.personId}", alice.token, json(PersonUpdate(isAdmin = true))) }
            // nothing changed for Bob
            setAlbum(alice, frame, "private")
            services.hub.send(bob.deviceId, Event("marker"))
            assertTrue(before("marker").first.none { it.type == EventTypes.CONFIG_CHANGED })
        }
    }

    @Test
    fun `only a valid token in the first message opens the channel`() = backend {
        val alice = admin()
        val bob = contact(alice, "Bob")
        send("DELETE /api/me", bob.token)
        val first = listOf(
            Frame.Text(json(Event(EventTypes.AUTH, token = "guess"))),
            Frame.Text(json(Event(EventTypes.AUTH, token = bob.token))),
            Frame.Text(json(Event(EventTypes.AUTH))),
            Frame.Text(json(Event("call.incoming", token = alice.token))),
            Frame.Text(alice.token),
            Frame.Text("{"),
            Frame.Binary(true, json(Event(EventTypes.AUTH, token = alice.token)).toByteArray()),
        )
        for (message in first) {
            client.webSocket("/api/ws") {
                send(message)
                // the apps sign out on this code and nothing else
                assertEquals(CloseReason.Codes.VIOLATED_POLICY, withTimeout(20.seconds) { closeReason.await() }?.knownReason)
            }
        }
        assertEquals(false, services.hub.isOnline(bob.deviceId))
    }

    @Test
    fun `a sign-in stuck in a dead spot is not taken for a revoked device`() = backend {
        client.webSocket("/api/ws") {
            // nothing arrives; every code but this one makes the apps try again
            assertNotEquals(CloseReason.Codes.VIOLATED_POLICY, withTimeout(60.seconds) { closeReason.await() }?.knownReason)
        }
    }

    @Test
    fun `a revoked device is disconnected at once`() = backend {
        val alice = admin()
        val frame = pair(alice)
        val bob = contact(alice, "Bob")
        val carol = contact(alice, "Carol")
        for ((device, request, by) in listOf(
            Triple(frame, "DELETE /api/admin/devices/${frame.deviceId}", alice),
            Triple(bob, "DELETE /api/admin/persons/${bob.personId}", alice),
            Triple(carol, "DELETE /api/me", carol),
        )) {
            connected(device.token) {
                assertEquals(HttpStatusCode.NoContent, send(request, by.token).status)
                assertEquals(revoked, withTimeout(20.seconds) { closeReason.await() }, request)
            }
            assertEquals(false, services.hub.isOnline(device.deviceId))
        }
    }

    @Test
    fun `removing somebody ends the call they are in`() = backend {
        val alice = admin()
        val frame = pair(alice)
        val bob = contact(alice, "Bob")
        val call: CallJoin = send("POST /api/calls", bob.token, json(StartCallRequest(frameId = frame.deviceId))).read()
        send("POST /api/calls/${call.callId}/accept", frame.token)
        connected(frame.token) {
            assertEquals(HttpStatusCode.NoContent, send("DELETE /api/admin/persons/${bob.personId}", alice.token).status)
            assertEquals(call.callId, next(EventTypes.CALL_ENDED).callId)
        }
        assertEquals(listOf(call.callId), rooms.closed.toList())
    }

    @Test
    fun `a changed contact list reaches the frame right away, and only this frame`() = backend {
        val alice = admin()
        val kitchen = pair(alice, name = "Kitchen")
        val bedroom = pair(alice, name = "Bedroom")
        connected(bedroom.token) {
            connected(kitchen.token) {
                setContacts(alice, kitchen, FrameContactEntry(alice.personId!!, autoAnswer = true))
                next(EventTypes.CONFIG_CHANGED)
            }
            services.hub.send(bedroom.deviceId, Event("marker"))
            assertTrue(before("marker").first.none { it.type == EventTypes.CONFIG_CHANGED })
        }
    }

    @Test
    fun `a frame learns at once who came, changed, shared a photo, merged or left`() = backend(FakeAlbums("album" to emptyList())) {
        val alice = admin()
        val frame = pair(alice)
        setAlbum(alice, frame, "album")
        connected(frame.token) {
            suspend fun <T> reloads(action: suspend () -> T): T = action().also {
                services.hub.send(frame.deviceId, Event("marker"))
                assertTrue(before("marker").first.any { it.type == EventTypes.CONFIG_CHANGED }, "the frame shows the old state")
            }
            suspend fun HttpResponse.isDone() = assertEquals(HttpStatusCode.NoContent, status, bodyAsText())

            val bob = reloads { contact(alice, "Bob") }
            reloads { send("PATCH /api/me", bob.token, """{"name":"Bobby"}""").isDone() }
            reloads { send("PUT /api/me/avatar", bob.token, byteArrayOf(1), ContentType.Image.PNG).isDone() }
            reloads { send("POST /api/frames/${frame.deviceId}/photos", bob.token, byteArrayOf(1), ContentType.Image.JPEG).isDone() }
            val twin = reloads { contact(alice, "Twin") }
            reloads { send("PUT /api/admin/devices/${twin.deviceId}", alice.token, json(DeviceUpdate(bob.personId!!))).isDone() }
            reloads { send("DELETE /api/admin/persons/${bob.personId}", alice.token).isDone() }
        }
    }

    @Test
    fun `an admin command goes to its frame only`() = backend {
        val alice = admin()
        val kitchen = pair(alice, name = "Kitchen")
        val bedroom = pair(alice, name = "Bedroom")
        connected(bedroom.token) {
            connected(kitchen.token) {
                for (command in FrameCommands.all) {
                    val answer = send("POST /api/admin/frames/${kitchen.deviceId}/command", alice.token, json(FrameCommandRequest(command)))
                    assertEquals(HttpStatusCode.NoContent, answer.status)
                    assertEquals(command, next(EventTypes.FRAME_COMMAND).command)
                }
            }
            services.hub.send(bedroom.deviceId, Event("marker"))
            assertTrue(before("marker").first.none { it.type == EventTypes.FRAME_COMMAND })
        }
    }

    @Test
    fun `a device with two open tabs is offline only when both are closed`() = backend {
        val alice = admin()
        val pc = pair(alice, DeviceKind.DESKTOP, "PC")
        connected(alice.token) {
            val atAlice = this
            suspend fun presence() = atAlice.next(EventTypes.PRESENCE_CHANGED).let { it.deviceId to it.online }
            connected(pc.token) {
                connected(pc.token) { }
                assertTrue(services.hub.isOnline(pc.deviceId))
            }
            // the second tab came and went without a word
            assertEquals(pc.deviceId to true, presence())
            assertEquals(pc.deviceId to false, presence())
            connected(pc.token) { }
            assertEquals(pc.deviceId to true, presence())
        }
    }

    @Test
    fun `a frame that comes back while somebody is calling rings`() = backend {
        val alice = admin()
        val frame = pair(alice)
        val call: CallJoin = send("POST /api/calls", alice.token, json(StartCallRequest(frameId = frame.deviceId))).read()
        client.webSocket("/api/ws") {
            send(Frame.Text(json(Event(EventTypes.AUTH, token = frame.token))))
            assertEquals(call.callId, next(EventTypes.CALL_INCOMING).callId)
        }
    }

    @Test
    fun `a frame that lost the end of a call hears about it when it comes back`() = backend {
        val alice = admin()
        val frame = pair(alice)
        suspend fun ring(): String = send("POST /api/calls", alice.token, json(StartCallRequest(frameId = frame.deviceId))).read<CallJoin>().callId
        val first = ring()
        send("POST /api/calls/$first/end", alice.token)
        val second = ring()
        connected(frame.token) {
            val (before, incoming) = before(EventTypes.CALL_INCOMING)
            assertEquals(listOf(first), before.filter { it.type == EventTypes.CALL_ENDED }.map { it.callId })
            assertEquals(second, incoming.callId)
        }
    }

    @Test
    fun `however many calls it missed, the one that rings is not lost among them`() = backend {
        val alice = admin()
        val frame = pair(alice)
        suspend fun ring(): String = send("POST /api/calls", alice.token, json(StartCallRequest(frameId = frame.deviceId))).read<CallJoin>().callId
        repeat(30) { send("POST /api/calls/${ring()}/end", alice.token) }
        val now = ring()
        connected(frame.token) {
            val (before, incoming) = before(EventTypes.CALL_INCOMING)
            assertEquals(now, incoming.callId)
            // the app buffers 16
            assertTrue(before.size < 15, "${before.size} events")
        }
    }

    @Test
    fun `a lost connection does not disturb a running call`() = backend {
        val alice = admin()
        val frame = pair(alice)
        val call: CallJoin = send("POST /api/calls", alice.token, json(StartCallRequest(frameId = frame.deviceId))).read()
        send("POST /api/calls/${call.callId}/accept", frame.token)
        for (device in listOf(frame, alice)) {
            connected(device.token) {
                services.hub.send(device.deviceId, Event("marker"))
                assertTrue(before("marker").first.none { it.type.startsWith("call.") })
            }
        }
        assertTrue(rooms.closed.isEmpty())
    }

    @Test
    fun `a PC that comes back after somebody answered on the phone stops ringing`() = backend {
        val alice = admin()
        val frame = pair(alice)
        val pc = pair(alice, DeviceKind.DESKTOP, "PC")
        val call: CallJoin = send("POST /api/calls", frame.token, json(StartCallRequest(personId = alice.personId))).read()
        send("POST /api/calls/${call.callId}/accept", alice.token)
        connected(pc.token) { assertEquals(call.callId, next(EventTypes.CALL_TAKEN).callId) }
    }

    @Test
    fun `removing one ringing device leaves the call to the others`() = backend {
        val alice = admin()
        val frame = pair(alice)
        val pc = pair(alice, DeviceKind.DESKTOP, "PC")
        val call: CallJoin = send("POST /api/calls", frame.token, json(StartCallRequest(personId = alice.personId))).read()
        assertEquals(HttpStatusCode.NoContent, send("DELETE /api/admin/devices/${pc.deviceId}", alice.token).status)
        assertTrue(rooms.closed.isEmpty())
        assertEquals(HttpStatusCode.OK, send("POST /api/calls/${call.callId}/accept", alice.token).status)
        // it is the frame's turn now
        assertEquals(HttpStatusCode.NoContent, send("DELETE /api/admin/devices/${frame.deviceId}", alice.token).status)
        assertEquals(listOf(call.callId), rooms.closed.toList())
    }

    @Test
    fun `relatives see whether a frame is online`() = backend {
        val alice = admin()
        val frame = pair(alice)
        assertEquals(false, send("GET /api/frames", alice.token).read<List<FrameRef>>().single().online)
        connected(frame.token) {
            assertEquals(true, send("GET /api/frames", alice.token).read<List<FrameRef>>().single().online)
        }
    }
}
