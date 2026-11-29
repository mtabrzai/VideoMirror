# Requirements

## Functional
1. Two apps built from one project: a **Fire TV app** and an **Android phone app**,
   both connected over the same Wi-Fi — no laptop, no extra server.
2. The Fire TV app shows a **4-letter room code** on launch (never a blank screen).
3. The phone app **discovers the TV automatically** (UDP broadcast on the LAN) and
   also accepts a manual `IP:port`; pairing uses the room code shown on the TV.
4. On the phone, pressing **START CAMERA** opens the camera (with mic); the camera
   view **and voice are mirrored to the TV instantly** (low-latency LAN streaming).
5. STOP ends the stream; disconnecting the phone returns the TV to its lobby.
6. Sideloadable APKs: `apk/videomirror-tv.apk` (leanback launcher) and
   `apk/videomirror-remote.apk` (phone launcher), both signed, minSdk 24.

## Technical
- TV app hosts the server in-process: HTTP static (bundled `assets/web/`), WebSocket
  protocol, UDP discovery responder on port 8772. WebView loads `http://127.0.0.1:<port>/`.
- Phone captures **natively** (Camera2 → JPEG frames, AudioRecord → 16 kHz PCM) and
  sends binary WebSocket frames — WebView `getUserMedia` is blocked on plain-http
  LAN origins, so the browser remote page is for localhost development only.
- Protocol: JSON control (`hello`/`welcome`/`err`/`peer`/`meta`/`cam`/`bye`) plus
  binary media `[1|2][ts BE64][JPEG|PCM]` relayed verbatim remote → display.
- `server.js` (zero-dep Node) mirrors the Java server so the same web app runs in a
  browser; `test/smoke.js` runs the same protocol suite against Node and the JVM
  `MiniServer`.
- Old Fire OS WebView compatibility: no `?.`/`??`, no CSS `inset`/`clamp`/`gap`;
  `[hidden]{display:none!important}`; audio autoplay via
  `mediaPlaybackRequiresUserGesture=false`.
