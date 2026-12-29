// The session and call logic of the web client. The server, its websocket, LiveKit and the
// loudspeaker are stand-ins, nothing leaves the machine. Run with `npm test`.
import assert from "node:assert/strict";
import { after, afterEach, before, beforeEach, mock, test } from "node:test";
import { fileURLToPath } from "node:url";
import { createServer } from "vite";

const root = fileURLToPath(new URL("..", import.meta.url));

/** A LiveKit room; what happens in it is triggered with [emit]. */
class FakeRoom {
  static all = [];
  static failure = null;
  handlers = {};
  remoteParticipants = new Map();
  left = false;
  localParticipant = {
    enableCameraAndMicrophone: async () => {
      if (FakeRoom.failure === "camera") throw new Error("Requested device not found");
    },
    setMicrophoneEnabled: async (on) => { this.mic = on; },
    setCameraEnabled: async (on) => { this.cam = on; },
    getTrackPublication: () => undefined,
  };
  constructor() { FakeRoom.all.push(this); }
  on(event, handler) { this.handlers[event] = handler; return this; }
  async connect(url, token) {
    if (FakeRoom.failure === "connect") throw new Error("could not establish signal connection");
    this.joined = `${url} ${token}`;
  }
  async disconnect() { this.left = true; }
  emit(event, ...args) {
    if (event === "in") this.remoteParticipants.set("peer", {});
    if (event === "out") this.remoteParticipants.clear();
    this.handlers[event]?.(...args);
  }
}

/** The server's end of the websocket: [event] sends, [drop] cuts the line. */
class FakeSocket {
  static all = [];
  sent = [];
  constructor(url) { this.url = url; FakeSocket.all.push(this); }
  send(text) { this.sent.push(JSON.parse(text)); }
  close() { this.closed = true; }
  event(type, fields = {}) { this.onmessage({ data: JSON.stringify({ type, ...fields }) }); }
  drop(code = 1006) { this.onclose({ code }); }
}

const storage = new Map();
let rings = 0;
class FakeAudio {
  state = "running";
  currentTime = 0;
  createGain() { return { gain: { setValueAtTime() {}, exponentialRampToValueAtTime() {} }, connect: (next) => next }; }
  createOscillator() {
    rings++;
    return { frequency: {}, connect: (next) => next, start() {}, stop() {} };
  }
}

Object.assign(globalThis, {
  WebSocket: FakeSocket,
  AudioContext: FakeAudio,
  localStorage: {
    getItem: (key) => storage.get(key) ?? null,
    setItem: (key, value) => storage.set(key, value),
    removeItem: (key) => storage.delete(key),
  },
  location: { protocol: "https:", host: "closeby.example.test" },
  document: { hidden: false },
  window: globalThis,
  fakeLivekit: {
    Room: FakeRoom,
    RoomEvent: { TrackSubscribed: "track", TrackUnsubscribed: "untrack", ParticipantDisconnected: "out", ParticipantConnected: "in" },
    Track: { Kind: { Video: "video", Audio: "audio" }, Source: { Camera: "camera" } },
  },
});

/** `METHOD /path`, oldest first; [answers] holds what the server says instead of 204. */
let requests;
let answers;
globalThis.fetch = async (path, { method, headers }) => {
  const request = `${method} ${path}`;
  if (headers.Authorization !== `Bearer ${storage.get("closeby.token")}`) return refused(401, "unauthorized")();
  requests.push(request);
  const answer = await answers[request]?.();
  if (answer === undefined) return new Response(null, { status: 204 });
  if (answer instanceof Response) return answer;
  return Response.json(answer);
};
const refused = (status, error) => () => Response.json({ error }, { status });

let vite;
let app;
const join = (callId) => ({ callId, livekitUrl: "wss://closeby.example.test", token: `token for ${callId}` });
const frame = { kind: "frame", id: "f1", name: "Living room" };

before(async () => {
  vite = await createServer({
    root,
    logLevel: "error",
    appType: "custom",
    server: { middlewareMode: true, hmr: false, ws: false, watch: null },
    // otherwise Node loads the real one before the plugin is asked
    ssr: { noExternal: ["livekit-client"] },
    plugins: [{
      name: "fake-livekit",
      enforce: "pre",
      resolveId: (id) => (id === "livekit-client" ? "\0livekit" : null),
      load: (id) => (id === "\0livekit" ? "export const { Room, RoomEvent, Track } = globalThis.fakeLivekit;" : null),
    }],
  });
});
after(() => vite.close());

beforeEach(async () => {
  storage.clear();
  storage.set("closeby.token", "secret");
  requests = [];
  answers = {
    "GET /api/me": () => ({ device: { id: "pc" } }),
    "POST /api/calls": () => join("c1"),
    "POST /api/calls/c1/accept": () => join("c1"),
  };
  FakeRoom.all = [];
  FakeRoom.failure = null;
  FakeSocket.all = [];
  // a fresh copy of the page for every test
  vite.environments.ssr.moduleGraph.invalidateAll();
  app = await vite.ssrLoadModule("/src/session.svelte.ts");
  (await vite.ssrLoadModule("/src/ringer.ts")).ringer.unlock();
  rings = 0;
  mock.timers.enable({ apis: ["setTimeout", "setInterval"] });
});
afterEach(() => mock.timers.reset());

const settle = async () => { for (let i = 0; i < 5; i++) await new Promise((done) => setImmediate(done)); };
const pass = async (seconds) => {
  // second by second: a timer may start the next one
  for (let i = 0; i < seconds; i++) {
    mock.timers.tick(1000);
    await settle();
  }
};
/** Does it ring now? */
const ringing = async () => {
  rings = 0;
  await pass(4);
  return rings > 0;
};
const phase = () => app.call.state.phase;

/** An open, signed-in connection. */
async function online() {
  await app.loadMe();
  app.connectRealtime();
  const socket = FakeSocket.all.at(-1);
  socket.onopen();
  socket.event("ready");
  requests = [];
  return socket;
}

test("the token goes out as the first message, never in the address", async () => {
  const socket = await online();
  assert.equal(socket.url, "wss://closeby.example.test/api/ws");
  assert.deepEqual(socket.sent, [{ type: "auth", token: "secret" }]);
  assert.equal(app.session.connected, true);
});

test("a revoked device forgets its token and stays away", async () => {
  const socket = await online();
  socket.drop(1008);
  await pass(60);
  assert.equal(storage.has("closeby.token"), false);
  assert.equal(app.session.me, null);
  assert.equal(app.session.connected, false);
  assert.equal(FakeSocket.all.length, 1);
});

test("the last admin stays signed in and hears why", async () => {
  await online();
  answers["DELETE /api/me"] = refused(400, "last admin");
  await assert.rejects(app.signOut(), /last admin/);
  assert.equal(storage.get("closeby.token"), "secret");
  assert.equal(app.session.connected, true);
});

test("a lost connection is not a sign-out: it comes back, with pauses of up to 15 seconds", async () => {
  await online();
  for (const pause of [1, 2, 4, 8, 15, 15]) {
    const lost = FakeSocket.all.length;
    FakeSocket.all.at(-1).drop();
    assert.equal(app.session.connected, false);
    await pass(pause - 1);
    assert.equal(FakeSocket.all.length, lost, `tried again before ${pause} s`);
    await pass(1);
    assert.equal(FakeSocket.all.length, lost + 1, `did not try again after ${pause} s`);
  }
  const back = FakeSocket.all.at(-1);
  back.onopen();
  back.event("ready");
  assert.deepEqual(back.sent, [{ type: "auth", token: "secret" }]);
  assert.equal(app.session.connected, true);
  // once it worked, the next pause is short again
  back.drop();
  await pass(1);
  assert.notEqual(FakeSocket.all.at(-1), back);
});

test("signing out removes the device on the server and the token here, also without a connection", async () => {
  for (const reachable of [true, false]) {
    storage.set("closeby.token", "secret");
    const socket = await online();
    if (!reachable) answers["DELETE /api/me"] = () => Promise.reject(new TypeError("Failed to fetch"));
    await app.signOut();
    assert.deepEqual(requests, ["DELETE /api/me"]);
    assert.equal(storage.has("closeby.token"), false);
    assert.equal(app.session.me, null);
    assert.equal(socket.closed, true);
    const before = FakeSocket.all.length;
    socket.drop(1005);
    await pass(60);
    assert.equal(FakeSocket.all.length, before);
  }
});

test("a device that was moved to another person learns about it", async () => {
  const socket = await online();
  answers["GET /api/me"] = () => ({ device: { id: "pc" }, person: { name: "Bob" } });
  socket.event("config.changed");
  await settle();
  assert.equal(app.session.me.person.name, "Bob");
});

test("a refusal arrives with its reason, also when it does not come from the app", async () => {
  const { api } = await vite.ssrLoadModule("/src/api.ts");
  answers["GET /api/frames"] = refused(403, "forbidden");
  await assert.rejects(api.frames(), { status: 403, message: "forbidden" });
  answers["GET /api/frames"] = () => new Response("Bad Gateway", { status: 502 });
  await assert.rejects(api.frames(), { status: 502, message: "Bad Gateway" });
});

// ---- calling ----

test("a call goes from ringing over talking to its end", async () => {
  const socket = await online();
  await app.startCall("f1", "Living room");
  assert.equal(phase(), "outgoing");
  assert.equal(FakeRoom.all[0].joined, "wss://closeby.example.test token for c1");

  socket.event("call.accepted", { callId: "c1" });
  assert.deepEqual({ ...app.call.state }, { phase: "active", callId: "c1", peer: "Living room" });
  const track = { kind: "video" };
  FakeRoom.all[0].emit("track", track);
  assert.equal(app.call.remoteVideo, track);

  socket.event("call.ended", { callId: "c1", reason: "hangup" });
  assert.deepEqual({ ...app.call.state }, { phase: "ended", peer: "Living room", message: "Gespräch beendet" });
  assert.equal(FakeRoom.all[0].left, true);
  assert.equal(app.call.remoteVideo, null);
  await pass(3);
  assert.equal(phase(), "idle");
  // the server ended it, there is nothing to report
  assert.deepEqual(requests, ["POST /api/calls"]);
});

test("the caller reads why nobody is there", async () => {
  const socket = await online();
  const reading = async (end) => {
    await app.startCall("f1", "Living room");
    end?.();
    const { message } = app.call.state;
    await pass(3);
    return message;
  };
  assert.equal(await reading(() => socket.event("call.ended", { callId: "c1", reason: "missed" })), "nicht erreicht");
  assert.equal(await reading(() => socket.event("call.declined", { callId: "c1" })), "hat abgelehnt");
  for (const [error, message] of [["busy", "ist gerade nicht erreichbar"], ["unreachable", "ist gerade nicht erreichbar"], ["boom", "Anruf fehlgeschlagen"]]) {
    answers["POST /api/calls"] = refused(409, error);
    assert.equal(await reading(), message);
  }
  assert.equal(phase(), "idle");
});

test("giving up while the call is still being set up ends it on the server", async () => {
  await online();
  let answer;
  answers["POST /api/calls"] = () => new Promise((done) => { answer = done; });
  const starting = app.startCall("f1", "Living room");
  await settle();
  await app.hangUp();
  assert.deepEqual(requests, ["POST /api/calls"]);
  answer(join("c1"));
  await starting;
  assert.deepEqual(requests, ["POST /api/calls", "POST /api/calls/c1/end"]);
  assert.equal(FakeRoom.all.length, 0);
  assert.equal(phase(), "ended");
});

test("hanging up leaves the room and tells the server", async () => {
  const socket = await online();
  await app.startCall("f1", "Living room");
  socket.event("call.accepted", { callId: "c1" });
  await app.hangUp();
  assert.equal(FakeRoom.all[0].left, true);
  assert.deepEqual(requests, ["POST /api/calls", "POST /api/calls/c1/end"]);
});

test("microphone and camera really go off, and are on again in the next call", async () => {
  await online();
  await app.startCall("f1", "Living room");
  await app.toggleMic();
  await app.toggleCam();
  assert.deepEqual([FakeRoom.all[0].mic, FakeRoom.all[0].cam], [false, false]);
  assert.deepEqual([app.call.micOn, app.call.camOn], [false, false]);
  await app.hangUp();
  await pass(3);
  await app.startCall("f1", "Living room");
  assert.deepEqual([app.call.micOn, app.call.camOn], [true, true]);
});

test("who drops out has 15 seconds to come back", async () => {
  const socket = await online();
  await app.startCall("f1", "Living room");
  const room = FakeRoom.all[0];
  room.emit("in");
  socket.event("call.accepted", { callId: "c1" });

  room.emit("out");
  await pass(14);
  room.emit("in");
  await pass(30);
  assert.equal(phase(), "active");

  room.emit("out");
  await pass(14);
  assert.equal(phase(), "active");
  await pass(1);
  assert.equal(phase(), "ended");
  assert.deepEqual(requests, ["POST /api/calls", "POST /api/calls/c1/end"]);
});

// ---- being called ----

test("an incoming call rings until it is accepted", async () => {
  const socket = await online();
  socket.event("call.incoming", { callId: "c1", from: frame });
  assert.equal(await ringing(), true);
  await app.acceptCall();
  assert.equal(await ringing(), false);
  assert.deepEqual({ ...app.call.state }, { phase: "active", callId: "c1", peer: "Living room" });
  assert.equal(FakeRoom.all[0].joined, "wss://closeby.example.test token for c1");
  assert.deepEqual(requests, ["POST /api/calls/c1/accept"]);
});

test("the ringing stops when the call is declined, answered elsewhere or over", async () => {
  const socket = await online();
  for (const stop of [
    () => app.declineCall(),
    () => socket.event("call.taken", { callId: "c1" }),
    () => socket.event("call.ended", { callId: "c1", reason: "cancelled" }),
    () => socket.event("call.ended", { callId: "c1", reason: "missed" }),
  ]) {
    socket.event("call.incoming", { callId: "c1", from: frame });
    // somebody else's call does not matter
    for (const other of ["call.taken", "call.ended"]) socket.event(other, { callId: "c2" });
    assert.equal(await ringing(), true);
    await stop();
    assert.equal(await ringing(), false);
    assert.equal(phase(), "idle");
  }
  assert.deepEqual(requests, ["POST /api/calls/c1/decline"]);
  assert.equal(FakeRoom.all.length, 0);
});

test("a second call does not disturb the running one", async () => {
  const socket = await online();
  await app.startCall("f1", "Living room");
  for (const during of ["outgoing", "active"]) {
    if (during === "active") socket.event("call.accepted", { callId: "c1" });
    socket.event("call.incoming", { callId: "c2", from: frame });
    socket.event("call.ended", { callId: "c2", reason: "missed" });
    assert.equal(phase(), during);
    assert.equal(await ringing(), false);
  }
  assert.equal(FakeRoom.all[0].left, false);
});

// ---- when something goes wrong ----

test("a call that can't be set up is over for the other side too", async () => {
  const socket = await online();
  for (const failure of ["connect", "camera"]) {
    FakeRoom.failure = failure;
    for (const [side, set] of Object.entries({
      calling: () => app.startCall("f1", "Living room"),
      called: () => {
        socket.event("call.incoming", { callId: "c1", from: frame });
        return app.acceptCall();
      },
    })) {
      requests = [];
      await set();
      assert.equal(phase(), "ended");
      assert.ok(requests.includes("POST /api/calls/c1/end"), `${side}, no ${failure}: ${requests}`);
      await pass(3);
    }
  }
});

test("a double click on accept does not end the call", async () => {
  const socket = await online();
  socket.event("call.incoming", { callId: "c1", from: frame });
  let open = true;
  answers["POST /api/calls/c1/accept"] = () => {
    if (!open) return refused(409, "already answered")();
    open = false;
    return join("c1");
  };
  await Promise.all([app.acceptCall(), app.acceptCall()]);
  await settle();
  assert.equal(phase(), "active");
  assert.equal(FakeRoom.all[0].left, false);
});

test("a revoked device leaves the call it is in", async () => {
  const socket = await online();
  await app.startCall("f1", "Living room");
  socket.event("call.accepted", { callId: "c1" });
  socket.drop(1008);
  await settle();
  assert.equal(FakeRoom.all[0].left, true);
});

test("a call that ended while the connection was gone stops ringing", async () => {
  const socket = await online();
  socket.event("call.incoming", { callId: "c1", from: frame });
  socket.drop();
  await pass(1);
  FakeSocket.all.at(-1).onopen();
  FakeSocket.all.at(-1).event("ready");
  await pass(600);
  assert.equal(await ringing(), false);
});

test("a running call outlives the ring time and a lost connection", async () => {
  const socket = await online();
  socket.event("call.incoming", { callId: "c1", from: frame });
  await app.acceptCall();
  await pass(30);
  socket.drop();
  await pass(1);
  FakeSocket.all.at(-1).onopen();
  FakeSocket.all.at(-1).event("ready");
  await pass(120);
  assert.equal(phase(), "active");
  assert.equal(FakeRoom.all[0].left, false);
});

test("hanging up while accepting ends the call on the server, whatever arrives there first", async () => {
  const socket = await online();
  let answer;
  answers["POST /api/calls/c1/accept"] = () => new Promise((done) => { answer = done; });
  socket.event("call.incoming", { callId: "c1", from: frame });
  const accepting = app.acceptCall();
  await settle();
  await app.hangUp();
  requests = [];
  answer(join("c1"));
  await accepting;
  assert.deepEqual(requests, ["POST /api/calls/c1/end"]);
  assert.equal(FakeRoom.all.length, 0);
});

test("a refused accept does not end the call another window of this device has", async () => {
  const socket = await online();
  answers["POST /api/calls/c1/accept"] = refused(409, "already answered");
  socket.event("call.incoming", { callId: "c1", from: frame });
  await app.acceptCall();
  assert.equal(phase(), "ended");
  assert.deepEqual(requests, ["POST /api/calls/c1/accept"]);
});

for (const late of ["error", "answer"]) {
  test(`a late ${late} of a cancelled call leaves the next call alone`, async () => {
    await online();
    const replies = [];
    answers["POST /api/calls"] = () => new Promise((done) => replies.push(done));
    const first = app.startCall("f1", "Omas Rahmen");
    await settle();
    await app.hangUp();
    await pass(4);
    const second = app.startCall("f2", "Küche");
    await settle();
    replies[0](late === "error" ? refused(409, "busy")() : join("c1"));
    await first;
    assert.deepEqual([phase(), app.call.state.peer], ["outgoing", "Küche"]);
    assert.equal(FakeRoom.all.length, 0);
    replies[1](join("c2"));
    await second;
    assert.deepEqual([phase(), app.call.state.callId], ["outgoing", "c2"]);
    assert.equal(requests.includes("POST /api/calls/c1/end"), late === "answer");
    assert.equal(requests.includes("POST /api/calls/c2/end"), false);
  });
}
