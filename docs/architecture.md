# CloseBy architecture

## Components

| Component | Tech | Role |
| --- | --- | --- |
| `backend/` | Kotlin, Ktor, SQLite | Devices, persons, frames, pairing, call signaling, Immich proxy, FCM, APK delivery |
| `shared/` | Kotlin (JVM) | API models shared by backend and Android app |
| `android/` | Kotlin, Compose | One app, two modes: **frame** (the tablet) and **contact** (a relative's phone; admins also get the admin pages of the web client) |
| `web/` | TypeScript | Contact/admin client for the PC, served by the backend |
| `desktop/` | Tauri | Thin Windows shell around the hosted web client (tray, autostart) |
| LiveKit | SFU | Media for the calls; the backend only issues room tokens |

Deployment: `axelcypher/gitops-homelab`, `apps/docker/closeby`. Public hostname
`closeby.pendzialek.net`; `/rtc` goes to LiveKit, everything else to the backend.

## Model

- **Person**: someone the frame can call. Name and avatar are set on the
  person's own device during setup; an admin can override the name shown on
  the frame (`displayName`) and replace the picture
  (`PUT /api/admin/persons/{id}/avatar`). Admins are persons with `isAdmin`.
- **Device**: anything holding a token. `kind` is `frame`, `phone` or
  `desktop`. Phones and desktops belong to a person; frames don't. An admin
  can hand a device to another person (`PUT /api/admin/devices/{id}`); a
  person left without devices is merged into the target (frame contacts,
  admin rights, picture) and deleted.
- **Frame**: settings of a frame device (Immich album, slideshow timing, night
  mode, ...) and its ordered contact list (persons, each with `autoAnswer`).
  An admin can give the frame its own contact picture
  (`PUT /api/admin/frames/{id}/avatar`, read via `GET /api/frames/{id}/avatar`);
  its persons see it in their list of frames and when it calls.
- **Call**: one LiveKit room. A frame calls a person, or a person's device calls
  a frame. Calling a person rings all of their devices; the first to accept
  takes the call, the others stop ringing.

## Pairing

Every device gets its own random bearer token; the backend stores only its
SHA-256. Revoking a device deletes its access immediately.

| Flow | Started on | Confirmed by |
| --- | --- | --- |
| First admin | phone/PC: `POST /api/register` with `adminCode` (Vault `CLOSEBY_ADMIN_CODE`) | - |
| New contact | admin: `POST /api/admin/invites` -> link/QR | relative's phone: `POST /api/register` with the invite code |
| Frame | tablet: `POST /api/pairing/start` -> shows QR | admin scans: `POST /api/pairing/claim` |
| Extra device of a person (PC) | PC: `POST /api/pairing/start` -> shows QR | the person's phone scans: `POST /api/pairing/claim` |

The device that started a pairing polls `GET /api/pairing/{id}` with its poll
secret until it receives its token. Ten wrong admin codes within 15 minutes or 100
open pairings (they last 10 minutes) make the backend answer 429. The answer with
the token stays available until the device uses the token for the first time (or
the code expires), so a lost answer does not leave a device behind that nobody
holds.

The last admin with a device can neither sign out nor lose that device
(`400 last admin`).

## Calls

```
caller                      backend                         callee device(s)
  POST /api/calls  -------->  create call + room
  <-- token, livekitUrl       ws "call.incoming" ---------->  frame / desktop
  join room                   FCM data "call.incoming" ---->  phones
                                                  <-------  POST /api/calls/{id}/accept
  <-- ws "call.accepted"      ws "call.taken" ------------>  the other devices
                                                  -------->  token, join room
  POST /api/calls/{id}/end    ws "call.ended" ------------>  everyone involved
```

Unanswered calls end as `missed` after `CALL_RING_TIMEOUT_SECONDS`.
`POST /api/calls/{id}/decline` ends the call for all callee devices.

Removing a person or device ends the calls it is in. A client that cannot join
the room after starting or accepting a call ends it on the backend, and stops
ringing by itself after 60 seconds.

## Realtime channel

`GET /api/ws` (WebSocket). The first client message must be
`{"type":"auth","token":"..."}` (browsers can't set headers on WebSockets, and
tokens must not end up in access logs as query strings). Close code 1008 means
the token is not valid (any more) and the client signs out; without a sign-in
within ten seconds the backend closes with 1013 and the client tries again.
After `ready` the backend repeats what the device may have missed: the end of
its last calls and a call that rings right now. Messages to the backend are
limited to 64 KB, like the requests that need no sign-in. Server events:
`call.incoming`, `call.accepted`, `call.declined`, `call.ended`, `call.taken`,
`config.changed` (a frame's settings or contacts, or the frames and rights of a
person changed: load them again).

Further events: `presence.changed` (a device came online or went offline,
broadcast to every connected device) and `frame.command` (admin command for a
frame: `maintenance` lifts the kiosk for ten minutes, `update` looks for a new
APK right away).

## Frames on a tablet

The frame works on any Android device, but a dedicated tablet should run
CloseBy as **device owner** (set once via adb on a device without accounts):

```bash
adb shell dpm set-device-owner net.pendzialek.closeby/.device.AdminReceiver
```

Then CloseBy is the home screen and runs in lock task mode (kiosk), camera,
microphone and notifications are granted without prompts, the keyguard and
status bar are off, the screen stays on while plugged in, and updates install
silently (checked every 6 hours and on `frame.command update`). A foreground
service keeps the websocket alive; an incoming call while the UI is hidden
shows a full-screen notification. If the power button turns the screen off
while the frame is charging (and it is not night), the app wakes it again. Without device owner the frame still works,
but asks for permissions and update confirmations.

## Photos

The backend reads the frame's Immich album with its own API key, caches the
asset list for a few minutes and the preview images on disk. Frames only ever
talk to the backend: `GET /api/frame/slideshow`, `GET /api/photos/{assetId}`. Once a day the backend
deletes the previews of photos that are in no frame's album any more.

Phones shrink a photo before they share it (`POST /api/frames/{id}/photos`),
which drops its EXIF data. The header `X-Taken-At` carries the date it was
taken; without it the photo counts as taken when it was uploaded.

## App updates

CI builds the signed APK and bakes it into the backend image
(`/app/apk/closeby.apk` + `version.json`). `GET /api/app/android` returns the
latest version; frames running as device owner install it silently. On
Android 12+ a self-update needs no confirmation either once CloseBy may install
apps (`UPDATE_PACKAGES_WITHOUT_USER_ACTION`): phones check every six hours on
Wi-Fi while the app is closed (`UpdateJob`), and the contact screen offers a
newer version with a button, which also leads through that permission. The APK
is also downloadable without login under `/download`.

## Secrets as files

`CLOSEBY_ADMIN_CODE`, `FIREBASE_SERVICE_ACCOUNT_B64`, `IMMICH_API_KEY`, `LIVEKIT_API_KEY` and `LIVEKIT_API_SECRET` can also come from a file via `<NAME>_FILE` (e.g. `LIVEKIT_API_SECRET_FILE=/run/secrets/livekit_api_secret`), see `backend/.../SecretFiles.kt`. A non-blank `<NAME>` wins, an empty file counts as unset, an unreadable file stops the start.
