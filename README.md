# VideoMirror

Mirror your phone's **camera + microphone live to a Fire TV** over the same Wi-Fi.

- **Fire TV app** (`com.videomirror.tv`) — hosts the mirror server inside the TV app
  itself (HTTP + WebSocket + UDP discovery), shows a 4-letter **room code**, and
  renders the incoming camera video (JPEG frames on a canvas) with the incoming
  voice (PCM via WebAudio) instantly.
- **Phone app** (`com.videomirror.remote`, "VM Camera") — tap **FIND TV** to discover
  the TV on the Wi-Fi (UDP broadcast), enter the room code, press **START CAMERA**.
  Camera (Camera2 → JPEG) and mic (AudioRecord → 16 kHz PCM) stream as binary
  WebSocket frames to the TV. A local preview is shown on the phone.

No laptop or router config needed — both devices just have to be on the same Wi-Fi.

## Download the APKs

The repo is **private**, so bare `raw.githubusercontent.com` links 404 — download while
signed in to GitHub, either from the browser
([apk/ folder on the branch](https://github.com/mtabrzai/VideoMirror/tree/vibe/video-mirror-fa892a/apk) → file → Download)
or with the CLI:

```bash
# option A: API download_url (short-lived token)
gh api repos/mtabrzai/VideoMirror/contents/apk/videomirror-tv.apk?ref=vibe/video-mirror-fa892a --jq .download_url | xargs curl -L -o videomirror-tv.apk
gh api repos/mtabrzai/VideoMirror/contents/apk/videomirror-remote.apk?ref=vibe/video-mirror-fa892a --jq .download_url | xargs curl -L -o videomirror-remote.apk

# option B: git blob API (no expiring token)
for f in videomirror-tv videomirror-remote; do
  sha=$(gh api repos/mtabrzai/VideoMirror/contents/apk/$f.apk?ref=vibe/video-mirror-fa892a --jq .sha)
  gh api -H 'Accept: application/vnd.github.raw' repos/mtabrzai/VideoMirror/git/blobs/$sha > $f.apk
done
sha256sum videomirror-*.apk   # expect: tv df5296d67826f32c3f25843ec08d58a3a414e7486d4c6d98f111ebbc4aaffbf0, remote 16766a5fc747bee7309c4eb830cb33b36aa9a7d771d3af989c46b6b58898abc4
```

If the repo is ever made public, the plain raw links also work:
`https://raw.githubusercontent.com/mtabrzai/VideoMirror/vibe/video-mirror-fa892a/apk/videomirror-tv.apk`

## How to use

1. Sideload `videomirror-tv.apk` on the Fire TV and `videomirror-remote.apk`
   on the phone (first install; if you re-sign later you must uninstall first).
2. Open **VideoMirror** on the TV — it shows a 4-letter room code immediately.
3. Open **VM Camera** on the phone → **FIND TV** (or type the TV's `IP:8080`) →
   enter the room code → **CONNECT** → **START CAMERA** (allow camera + mic).
4. The phone's camera view and voice appear on the TV live. STOP ends the stream;
   leaving the app unpairs the room.

## Build the APKs (bare sandbox / CI)

```bash
scripts/build-apks.sh     # downloads JDK17 + Android SDK + Gradle 8.7, builds + signs
# outputs: apk/videomirror-tv.apk, apk/videomirror-remote.apk
```

Signing key is generated once under `scripts/.keystore/` (gitignored, chmod 600 —
never commit it).

## Develop / test in a browser

```bash
npm start        # node server.js  -> http://localhost:8080 (display) /remote (browser remote)
npm test         # smoke suite against the Node server
node test/smoke.js --java <classesDir>   # same suite against the in-APK Java MiniServer
```

The browser remote (`/remote`) works from `http://localhost` for development;
over a plain-http LAN address browsers block camera/mic (insecure origin), which is
why the Android app captures natively.

## Architecture

One Gradle project (`android/`), two product flavors:

- `tv` flavor — leanback launcher app. `MainActivity` starts the pure-Java
  `MiniServer` in-process and loads `http://127.0.0.1:<port>/` in a WebView.
  `public/` is bundled into the APK's `assets/web/` by a Gradle Copy task.
- `remote` flavor — plain launcher app. `MainActivity` is a native connect screen
  (UDP discovery via `Discovery`, address field, room code). `StreamActivity` +
  `CameraStreamer` pair over a hand-rolled WebSocket client (`WsClient`) and stream
  media natively.

`server.js` + `lib/wsmini.js` mirror the Java server exactly so the same web app
runs in a browser for development, and the same smoke suite runs against both.

## Protocol (JSON control + binary media over one WebSocket)

Client → server (text):
- `{t:'hello', role:'display'}` — TV's own page; gets the room code
- `{t:'hello', role:'remote', room:'XXXX'}` — phone; wrong code → `{t:'err'}` + close
- `{t:'meta', w, h, fps, ar}` / `{t:'cam', on}` / `{t:'bye'}` — remote → relayed to display

Client → server (binary, remote only): `[1|2][8-byte big-endian ts ms][payload]`
- `1` = JPEG video frame, `2` = PCM s16le mono audio @ `ar` Hz — relayed verbatim to the display

Server → client (text): `{t:'welcome', role, room}`, `{t:'err', msg}`,
`{t:'peer', n:0|1}`, plus relayed `meta`/`cam`.

UDP discovery: phone broadcasts `VIDEOMIRROR_DISCOVER 1` to UDP 8772
(255.255.255.255 + subnet broadcast); the TV replies
`VIDEOMIRROR 1 <ip> <httpPort> <name>`. The room code is never broadcast.

## Layout

```
public/            web app (TV display + browser remote), bundled into the tv APK
server.js          zero-dep Node dev server (mirror of MiniServer)
lib/wsmini.js      zero-dep RFC 6455 server-side WebSocket
test/smoke.js      protocol smoke suite (Node server or JVM MiniServer)
android/           one Gradle project, tv + remote flavors
  app/src/main/            shared: MiniServer, Discovery, WsClient, MainActivity
  app/src/tv/              leanback manifest override
  app/src/remote/          phone manifest + StreamActivity + CameraStreamer
scripts/build-apks.sh   sandbox build: JDK17 + SDK + Gradle + sign + verify
apk/               signed APKs (committed for sideload)
```
