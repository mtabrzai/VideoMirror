# VERIFY.md — ship checklist for VideoMirror

Run the automated audit (static source checks, APK signature/badging/dex/assets,
server smoke + UDP discovery + jsdom page E2E, download-link checks):

```bash
scripts/build-apks.sh                                  # once: toolchain + signed APKs into apk/
scripts/verify-apks.sh . mtabrzai/VideoMirror vibe/video-mirror-fa892a
```

## Checklist (what the script checks)

### A. Source / technology
- `android/app/build.gradle`: two product flavors (`tv` = `com.videomirror.tv`,
  `remote` = `com.videomirror.remote`), `compileSdk 34`, `minSdk 24`, `targetSdk 34`,
  JVM target 17; `copyWebAssets` bundles `public/` into the tv flavor's `assets/web/`.
- tv manifest: `LEANBACK_LAUNCHER` + required `android.software.leanback` + banner;
  remote manifest: `tools:replace` orientation, **no** leanback requirement;
  shared manifest: `INTERNET`, `usesCleartextTraffic=true`, touchscreen `required=false`,
  activity `exported=true`.
- TV app hosts the server in-process (`MiniServer`, pure Java, JVM-testable);
  phone app has UDP `Discovery` + `WsClient`.
- Web CSS has `[hidden] { display: none !important; }`; no `inset`/`100dvh`/`clamp()`/flex `gap`.
- `.gitignore` covers `android/local.properties` and build outputs.

### B. Binaries (each `apk/*.apk`)
- `apksigner verify` passes (signed; unsigned release APKs are not installable).
- `aapt2 dump badging`: tv → `leanback-launchable-activity` + leanback feature;
  remote → plain `launchable-activity`, **no** leanback.
- `classes.dex` header `dex\n037\0` (minSdk 24; Fire OS 6 = API 25 OK).
- tv APK contains `assets/web/*`; remote APK dex contains the discovery protocol.

### C. Server + pages
- `node test/smoke.js` all green against the Node server.
- Same suite via `node test/smoke.js --java <classes>` against the JVM `MiniServer`.
- `node test/udp-probe.js 8772` against a live `MiniServer` → `VIDEOMIRROR 1 <ip> <port> <name>`.
- `node test/page-e2e.js` (jsdom): display lobby renders the room code, peer join shows
  the HUD, video frames draw to the canvas, no JS errors; remote page loads clean.

### D. Downloadable APKs
- Signed APKs committed under `apk/` on the delivery branch; for each, the git blob
  sha on the branch matches the committed file and the API `download_url` returns
  HTTP 200 with the exact byte size (the script checks both). Bare
  `raw.githubusercontent.com` links only work when the repo is **public** — for a
  private repo use the authenticated paths in README ("Download the APKs").
- README/PR document the download path; a **new signing key requires uninstalling the old APK first**.

## Red flags (fail the audit)
remote flavor requiring leanback; tv missing banner/LEANBACK_LAUNCHER; dex > 037 with
minSdk 24; unsigned APKs; APKs missing from the branch or links 404; blank pages
(missing `[hidden]` rule); camera via `getUserMedia` on plain-http LAN origins
(dead in WebView — must be native Camera2/AudioRecord like here).
