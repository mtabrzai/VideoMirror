# Requirements

What VideoMirror promises, and how each promise is checked. Version 2 keeps everything that version 1
asked for (marked **v1**) and adds what was missing.

"Core tests" are `./gradlew :core:test`, and "QR code tests" are `./gradlew :phone:testDebugUnitTest`.
"Streaming tests" and "screen test" run on Android emulators on GitHub, with the real apps, camera and
network (see [android.yml](.github/workflows/android.yml)).

## What it does

| # | Requirement | Checked by |
|---|---|---|
| 1 | **v1** Two apps from one project: a Fire TV app and an Android phone app. They only need the same Wi-Fi: no computer, server or account. | Screen test |
| 2 | **v1** The TV shows a four-letter code when it opens. The screen is never blank: whenever there's no picture, it says why and what to do. | Screen test |
| 3 | **v1** The phone finds the TV by itself. If that fails, people can scan a QR code or type the address, and the TV shows both. | Core tests, QR code tests, screen test |
| 4 | **v1** Tapping **Start** shows the phone's camera on the TV, live and with sound. Before the first time, the phone asks whether to send the sound, because it makes an echo in the same room as the TV. | Streaming tests, screen test |
| 5 | **v1** Tapping **Stop** ends the picture at once. When the phone leaves, the TV goes back to its code. | Streaming tests, screen test |
| 6 | **v1** Both apps can be installed from a file, on Android 7 (Fire OS 6) and later. | `scripts/check_release.py`, screen test on Android 7.1 |
| 7 | Front and back camera, switched with one tap or a double tap while the picture keeps going. The front camera is mirrored on the TV, like a mirror, and that can be turned off. | Streaming tests, screen test |
| 8 | Sound can be turned on and off on the phone at any time. | Streaming tests, screen test |
| 9 | Pinch to zoom, and one tap to see the whole picture again. | Streaming tests, screen test |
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
| 17 | If the Wi-Fi lets the phone find the TV but blocks the picture, as guest networks do, the phone says so within half a minute. | Screen test |
| 18 | Neither screen switches off while a camera is on. | Screen test |
| 19 | Everything on the TV works with nothing but its remote. | Screen test |
| 20 | Every button on the phone has a name for screen readers, every state is spelled out in words, and large text fits. | Lint, screen test |

## Privacy

| # | Requirement | Checked by |
|---|---|---|
| 21 | Nothing leaves the phone until **Start** is tapped, and the phone says so. While the sound is off, the microphone is off too, not just muted. | Streaming tests, screen test |
| 22 | Only the TV that shows the code gets the picture. Other devices on the Wi-Fi can't watch, pretend to be the TV, or listen in on the pairing. | Core tests |
| 23 | Codes can't be guessed: after five wrong ones the code changes and everyone has to wait, longer each time. | Core tests |
| 24 | Picture, sound and control messages are encrypted. Nothing is recorded, and nothing goes to the internet. | Core tests, code review |
| 25 | The TV app never asks for a camera or microphone. | `scripts/check_release.py` |

## For the stores, later

| # | Requirement | Checked by |
|---|---|---|
| 26 | Targets Android 16 (API 36), which Google Play has asked for since August 2026, and works on phones with 16 KB memory pages. | `scripts/check_release.py` |
| 27 | No permissions beyond the network, and the camera and microphone on the phone. | `scripts/check_release.py` |
| 28 | The TV app has a banner, works without a touchscreen, and accepts a network cable. | `scripts/check_release.py`, lint |

## Not included

- **Newer Fire TV sticks with Vega OS** (Stick 4K Select, and the 2026 Stick HD and Stick 4K). They
  can't run Android apps, so they'd need a separate app.
- **iPhones** as the camera.
- **Filming while the phone's screen is off.** The app pauses when it's not on the screen.
