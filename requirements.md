# Requirements

What VideoMirror promises, and how each promise is checked. Version 2 keeps everything that version 1
asked for (marked **v1**) and adds what was missing.

"Core tests" are `./gradlew :core:test`. "Streaming tests" and "screen test" run on Android emulators
on GitHub, with the real apps, camera and network (see [android.yml](.github/workflows/android.yml)).

## What it does

| # | Requirement | Checked by |
|---|---|---|
| 1 | **v1** Two apps from one project: a Fire TV app and an Android phone app. They only need the same Wi-Fi: no computer, server or account. | Screen test |
| 2 | **v1** The TV shows a four-letter code when it opens. The screen is never blank: whenever there's no picture, it says why and what to do. | Screen test |
| 3 | **v1** The phone finds the TV by itself. If that fails, people can scan a QR code or type the address, and the TV shows both. | Core tests, screen test |
| 4 | **v1** Tapping **Start** shows the phone's camera on the TV with sound, live. | Streaming tests, screen test |
| 5 | **v1** Tapping **Stop** ends the picture at once. When the phone leaves, the TV goes back to its code. | Streaming tests, screen test |
| 6 | **v1** Both apps can be installed from a file, on Android 7 (Fire OS 6) and later. | `scripts/check_release.py` |
| 7 | Front and back camera, switched with one tap or a double tap while the picture keeps going. The front camera is mirrored on the TV, like a mirror, and that can be turned off. | Streaming tests, screen test |
| 8 | Sound can be turned off on the phone at any time. | Screen test |
| 9 | Pinch to zoom. | Streaming tests |
| 10 | A phone that has paired before connects with one tap, without a code. The TV can forget all phones. | Core tests, screen test |
| 11 | When someone else's phone is on the TV, a second person is told who it is and can take over. | Core tests, screen test |
| 12 | The TV remote switches between the whole picture and a full screen. Back asks before it disconnects a phone. | Screen test |

## How well it does it

| # | Requirement | Checked by |
|---|---|---|
| 13 | Up to 1080p at 30 frames a second. The picture gets simpler by itself when the Wi-Fi or a device can't keep up, and motion stays smooth. | Not yet checked on real devices |
| 14 | Upright on the TV however the phone is held. | Screen test |
| 15 | Picture and sound stay together. | WebRTC does this; not yet checked on real devices |
| 16 | If the Wi-Fi drops, both apps say so and get back together by themselves for up to two minutes. The TV keeps the place for 30 seconds, and a phone that never returns doesn't block it. | Core tests, screen test |
| 17 | Neither screen switches off while a camera is on. | Code review |
| 18 | Every button works with a TV remote or a screen reader, and every state is spelled out in words. | Lint, code review |

## Privacy

| # | Requirement | Checked by |
|---|---|---|
| 19 | Nothing leaves the phone until **Start** is tapped, and the phone says so. | Streaming tests |
| 20 | Only the TV that shows the code gets the picture. Other devices on the Wi-Fi can't watch, pretend to be the TV, or listen in on the pairing. | Core tests |
| 21 | Codes can't be guessed: after five wrong ones the code changes and everyone has to wait, longer each time. | Core tests |
| 22 | Picture, sound and control messages are encrypted. Nothing is recorded, and nothing goes to the internet. | Core tests, code review |
| 23 | The TV app never asks for a camera or microphone. | `scripts/check_release.py` |

## For the stores, later

| # | Requirement | Checked by |
|---|---|---|
| 24 | Targets Android 16 (API 36), which Google Play has asked for since August 2026, and works on phones with 16 KB memory pages. | `scripts/check_release.py` |
| 25 | No permissions beyond the network, and the camera and microphone on the phone. | `scripts/check_release.py` |
| 26 | The TV app has a banner, works without a touchscreen, and accepts a network cable. | `scripts/check_release.py`, lint |

## Not included

- **Newer Fire TV sticks with Vega OS** (Stick 4K Select, and the 2026 Stick HD and Stick 4K). They
  can't run Android apps, so they'd need a separate app.
- **iPhones** as the camera.
- **Filming while the phone's screen is off.** The app pauses when it's not on the screen.
