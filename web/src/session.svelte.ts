import { Room, RoomEvent, Track, type RemoteTrack } from "livekit-client";
import { ApiError, api, storedToken, storeToken, type CallParty, type Me, type ServerEvent } from "./api";
import { ringer } from "./ringer";

type CallPhase =
  | { phase: "idle" }
  | { phase: "outgoing"; callId?: string; peer: string }
  | { phase: "incoming"; callId: string; peer: CallParty }
  | { phase: "active"; callId: string; peer: string }
  | { phase: "ended"; peer: string; message: string };

export const session = $state({
  me: null as Me | null,
  connected: false,
  /** Bumped on config.changed and after admin edits, so views reload. */
  revision: 0,
});

export const call = $state<{ state: CallPhase; remoteVideo: RemoteTrack | null; micOn: boolean; camOn: boolean }>({
  state: { phase: "idle" },
  remoteVideo: null,
  micOn: true,
  camOn: true,
});

/** The server gives up after 45 s; its message may have been lost on the way. */
const RING_TIMEOUT_MS = 60_000;

let room: Room | null = null;
let socket: WebSocket | null = null;
let retryMs = 1000;
let endedTimer: ReturnType<typeof setTimeout> | undefined;
let peerTimer: ReturnType<typeof setTimeout> | undefined;
let ringTimer: ReturnType<typeof setTimeout> | undefined;
/** Counts the calls started here: until the server answers, a call has no id to tell it from the next one. */
let attempts = 0;

// ---- session ----

export async function loadMe() {
  session.me = await api.me();
}

/** Signs this device out on the server too, so the token is gone for good. */
export async function signOut() {
  await api.signOut().catch((e: Error) => {
    // the server keeps the last admin; offline, signing out here is better than nothing
    if (e.message === "last admin") throw e;
  });
  logout();
}

export function logout() {
  // the server ends the calls of a removed device; picture and sound must not go on here either
  if (call.state.phase !== "idle" && call.state.phase !== "ended") finish(peerName(call.state), "Gespräch beendet");
  storeToken(null);
  socket?.close();
  socket = null;
  session.me = null;
}

// ---- realtime ----

export function connectRealtime() {
  if (socket || !storedToken()) return;
  const ws = new WebSocket(`${location.protocol === "https:" ? "wss" : "ws"}://${location.host}/api/ws`);
  socket = ws;
  ws.onopen = () => ws.send(JSON.stringify({ type: "auth", token: storedToken() }));
  ws.onmessage = (message) => {
    const event = JSON.parse(message.data) as ServerEvent;
    if (event.type === "ready") {
      session.connected = true;
      retryMs = 1000;
    } else {
      handleEvent(event);
    }
  };
  ws.onclose = (close) => {
    socket = null;
    session.connected = false;
    if (close.code === 1008) {
      // the token was revoked
      logout();
      return;
    }
    setTimeout(connectRealtime, retryMs);
    retryMs = Math.min(retryMs * 2, 15_000);
  };
}

function handleEvent(event: ServerEvent) {
  const state = call.state;
  switch (event.type) {
    case "config.changed":
      // an admin may have moved this device to another person
      loadMe().catch(() => {});
      session.revision++;
      break;
    case "presence.changed":
      session.revision++;
      break;
    case "call.incoming":
      if (state.phase !== "idle" && state.phase !== "ended") return; // busy; the server ends it after the timeout
      call.state = { phase: "incoming", callId: event.callId!, peer: event.from! };
      ringer.start();
      clearTimeout(ringTimer);
      ringTimer = setTimeout(() => {
        if (call.state.phase === "incoming" && call.state.callId === event.callId) finish(event.from!.name, "nicht erreicht");
      }, RING_TIMEOUT_MS);
      notifyIncoming(event.from!.name);
      break;
    case "call.accepted":
      if (state.phase === "outgoing" && state.callId === event.callId) {
        call.state = { phase: "active", callId: event.callId!, peer: state.peer };
      }
      break;
    case "call.taken":
      if (state.phase === "incoming" && state.callId === event.callId) {
        ringer.stop();
        call.state = { phase: "idle" };
      }
      break;
    case "call.declined":
      if (state.phase === "outgoing" && state.callId === event.callId) finish(state.peer, "hat abgelehnt");
      break;
    case "call.ended": {
      if (!("callId" in state) || state.callId !== event.callId) return;
      const message = { missed: "nicht erreicht", declined: "abgelehnt", cancelled: "aufgelegt" }[event.reason ?? ""] ?? "Gespräch beendet";
      finish(peerName(state), message);
      break;
    }
  }
}

interface TauriWindow {
  show(): Promise<void>;
  unminimize(): Promise<void>;
  setFocus(): Promise<void>;
  requestUserAttention(type: number | null): Promise<void>;
}

/** The Windows app (Tauri) exposes its window API; in a browser this is null. */
export function tauriWindow(): TauriWindow | null {
  const tauri = (window as unknown as { __TAURI__?: { window?: { getCurrentWindow?: () => TauriWindow } } }).__TAURI__;
  return tauri?.window?.getCurrentWindow?.() ?? null;
}

function notifyIncoming(name: string) {
  const desktop = tauriWindow();
  if (desktop) {
    // the window may sit hidden in the tray: bring it up and flash the taskbar (1 = critical)
    desktop.show().then(() => desktop.unminimize()).then(() => desktop.setFocus()).catch(() => {});
    desktop.requestUserAttention(1).catch(() => {});
    return;
  }
  if (!document.hidden || !("Notification" in window) || Notification.permission !== "granted") return;
  const notification = new Notification("CloseBy", { body: `${name} ruft an`, requireInteraction: true });
  notification.onclick = () => {
    window.focus();
    notification.close();
  };
}

// ---- calls ----

export async function startCall(frameId: string, frameName: string) {
  const attempt = ++attempts;
  const waiting = () => attempt === attempts && call.state.phase === "outgoing";
  call.state = { phase: "outgoing", peer: frameName };
  let callId: string | undefined;
  try {
    const join = await api.startCall(frameId);
    if (!waiting()) {
      // hung up while the request was running
      await api.endCall(join.callId).catch(() => {});
      return;
    }
    callId = join.callId;
    call.state = { phase: "outgoing", callId, peer: frameName };
    await joinRoom(join.livekitUrl, join.token);
  } catch (e) {
    if (callId ? !isCurrent(callId) : !waiting()) return; // over already, perhaps the next call is running
    const busy = e instanceof Error && /busy|unreachable/.test(e.message);
    finish(frameName, busy ? "ist gerade nicht erreichbar" : "Anruf fehlgeschlagen");
    // or the frame rings on, and whoever answers sits there alone
    if (callId) await api.endCall(callId).catch(() => {});
  }
}

export async function acceptCall() {
  const state = call.state;
  if (state.phase !== "incoming") return;
  ringer.stop();
  // right away, so that a double click does not accept twice
  call.state = { phase: "active", callId: state.callId, peer: state.peer.name };
  try {
    const join = await api.acceptCall(state.callId);
    if (!isCurrent(state.callId)) {
      // hung up while the request was running; the server may have seen that first and refused it
      await api.endCall(state.callId).catch(() => {});
      return;
    }
    await joinRoom(join.livekitUrl, join.token);
  } catch (e) {
    if (!isCurrent(state.callId)) return;
    finish(state.peer.name, "Anruf fehlgeschlagen");
    // refused: the call is over or somebody else has it, perhaps another window of this device
    const refused = e instanceof ApiError && e.status < 500;
    if (!refused) await api.endCall(state.callId).catch(() => {});
  }
}

export async function declineCall() {
  const state = call.state;
  if (state.phase !== "incoming") return;
  ringer.stop();
  call.state = { phase: "idle" };
  await api.declineCall(state.callId).catch(() => {});
}

export async function hangUp() {
  const state = call.state;
  const callId = "callId" in state ? state.callId : undefined;
  finish(peerName(state), "Gespräch beendet");
  if (callId) await api.endCall(callId).catch(() => {});
}

export async function toggleMic() {
  call.micOn = !call.micOn;
  await room?.localParticipant.setMicrophoneEnabled(call.micOn);
}

export async function toggleCam() {
  call.camOn = !call.camOn;
  await room?.localParticipant.setCameraEnabled(call.camOn);
}

export function localVideoTrack() {
  return room?.localParticipant.getTrackPublication(Track.Source.Camera)?.videoTrack ?? null;
}

async function joinRoom(url: string, token: string) {
  const current = new Room({ adaptiveStream: true, dynacast: true });
  room = current;
  current.on(RoomEvent.TrackSubscribed, (track) => {
    if (track.kind === Track.Kind.Video) call.remoteVideo = track;
    if (track.kind === Track.Kind.Audio) track.attach(); // plays via a detached <audio>
  });
  current.on(RoomEvent.TrackUnsubscribed, (track) => {
    track.detach();
    if (call.remoteVideo === track) call.remoteVideo = null;
  });
  current.on(RoomEvent.ParticipantDisconnected, () => {
    // the other side is gone without a proper hang-up (crash, network);
    // give it a moment to come back before giving up
    clearTimeout(peerTimer);
    peerTimer = setTimeout(() => {
      if (room === current && current.remoteParticipants.size === 0 && call.state.phase === "active") hangUp();
    }, 15_000);
  });
  current.on(RoomEvent.ParticipantConnected, () => clearTimeout(peerTimer));
  await current.connect(url, token);
  call.micOn = true;
  call.camOn = true;
  await current.localParticipant.enableCameraAndMicrophone();
  session.revision++; // local preview changed
}

function peerName(state: CallPhase) {
  return state.phase === "incoming" ? state.peer.name : "peer" in state ? state.peer : "";
}

/** Still in this call? While a request runs it may end, and the next one may begin. */
function isCurrent(callId: string) {
  return "callId" in call.state && call.state.callId === callId;
}

function finish(peer: string, message: string) {
  ringer.stop();
  clearTimeout(ringTimer);
  clearTimeout(peerTimer);
  room?.disconnect();
  room = null;
  call.remoteVideo = null;
  call.state = { phase: "ended", peer, message };
  clearTimeout(endedTimer);
  endedTimer = setTimeout(() => {
    if (call.state.phase === "ended") call.state = { phase: "idle" };
  }, 3000);
}
