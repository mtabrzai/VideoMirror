# VideoMirror

Your phone's camera on your Fire TV, live and with sound, over your own Wi-Fi. Show everyone the cat,
the cake or the kids' play, or stand in front of the TV and use it as a giant mirror.

![The TV shows a four-letter code and a QR code](docs/images/tv-lobby.png)

There are two apps: **VideoMirror** for the TV and **VM Camera** for the phone. They need nothing but
the same Wi-Fi: no computer, no account and no internet.

## Install

**Which TVs work?** On the TV, look at **Settings → My Fire TV → About**. It has to say **Fire OS 6** or
higher.

| | |
|---|---|
| Supported | Stick 4K (2018 and 2023), 4K Max and 4K Plus, Stick and Stick Lite from 2020, Stick HD from 2024, the Cube, and TVs with Fire TV built in. Android TV and Google TV should work too. |
| Too old | [First and second generation sticks](https://developer.amazon.com/docs/fire-tv/device-specifications-fire-tv-stick.html), sold until about 2019. They run Fire OS 5. |
| Can't run Android apps | The newest sticks, because they [run Vega OS](https://www.aftvnews.com/these-are-the-fire-tvs-that-dont-support-sideloading-or-downloader-due-to-vega-os-replacing-fire-os/): Stick 4K Select, and the 2026 Stick HD and Stick 4K. |

**Which phones work?** Android 7 or later.

> **Version 2.0 is a complete rewrite.** It has passed its tests on simulated phones and TVs with
> Android 7, 9, 12 and 14, but it hasn't been tried on a real Fire TV yet.

> **Had version 1?** Uninstall it from the TV and the phone first. Android refuses version 2 otherwise,
> because it's signed with a new key.

### On the phone

Open [videomirror-phone.apk](apk/videomirror-phone.apk) on the phone, tap the download button and open
the file. Android asks once whether your browser may install apps.

### On the Fire TV

1. Install **Downloader** from the Amazon Appstore.
2. Go to **Settings → My Fire TV → About** and press OK on the TV's name seven times.
3. Go back one step to **Developer options → Install unknown apps** and turn on Downloader.
4. Open Downloader and enter this address:

   ```
   github.com/mtabrzai/VideoMirror/raw/HEAD/apk/videomirror-tv.apk
   ```

   That's a lot to type with a remote. On a phone or computer, [aftv.news](https://aftv.news) turns it
   into a short number that you can enter in Downloader instead.
5. Choose **Install**.

## Use

1. Open **VideoMirror** on the TV.
2. Open **VM Camera** on the phone and tap your TV.
3. Type the four letters from the TV, or scan its QR code. Next time you won't need them.
4. Tap **Start**. Until then, only you can see the picture. The first time, the phone asks whether to
   send the sound too. In the same room as the TV, choose **Picture only**, or you'll hear an echo.

<p>
<img src="docs/images/phone-home.png" width="200" alt="VM Camera lists the TVs on the Wi-Fi">
<img src="docs/images/phone-code.png" width="200" alt="Four boxes for the code on the TV">
<img src="docs/images/phone-ready.png" width="200" alt="The camera before Start: only you can see this">
<img src="docs/images/phone-live.png" width="200" alt="The camera while it's on the TV">
</p>

*These pictures come from a test device, which draws a house in place of a real camera picture.*

| On the phone | |
|---|---|
| Switch between front and back camera | Tap the camera button, or double-tap the picture |
| Zoom | Pinch. Tap the number to see the whole picture again. |
| Turn the sound on or off | Tap the microphone |
| Fill the whole TV | Turn the phone sideways |
| Mirroring and picture quality | Tap the sliders at the top right |

| On the TV remote | |
|---|---|
| Fill the screen, or show the whole picture | OK |
| Disconnect the phone | Back, twice |

If someone else's phone is already on the TV, VM Camera tells you whose it is and offers to switch to
yours.

## If something doesn't work

| Problem | What helps |
|---|---|
| The phone doesn't find the TV | Open VideoMirror on the TV first. Check that both use the same Wi-Fi, and not a guest network. Otherwise scan the QR code or type the address at the bottom of the TV screen. |
| "This Wi-Fi keeps your devices apart" | The router blocks devices from talking to each other. Guest networks often do. Use your main Wi-Fi, or turn off "AP isolation" or "client isolation" in the router. |
| You hear an echo | The phone hears the TV. Turn the sound off on the phone, or turn the TV down. |
| The picture stutters | Move closer to the router, or choose **Light** in the picture settings. |
| The app doesn't install | Uninstall version 1 first. On a TV, check that it's in the [list above](#install). |

## Privacy

- The picture and sound go straight from the phone to the TV. There is no server, no account, no
  advertising and no tracking.
- Nothing is recorded.
- Nothing leaves the phone until you tap Start. When you leave the app, the camera stops. The microphone
  is only on while you send sound.
- Everything is encrypted, and phone and TV prove to each other that they know the code. Other devices
  on your Wi-Fi can't watch or pretend to be your TV. [How that works](docs/protocol.md)
- The TV app never asks for a camera or microphone.

## For developers

```bash
# Pairing, connection and QR code tests. No device needed.
./gradlew :core:test :phone:testDebugUnitTest

# Both apps on connected devices
./gradlew :tv:installDebug :phone:installDebug

# Real camera, video and network on one connected device
./gradlew :rtc:connectedDebugAndroidTest
```

You need JDK 17 and the Android SDK. Android Studio brings both.

| Folder | What's in it |
|---|---|
| [core](core) | Finding, pairing, control messages. Plain Kotlin without Android. |
| [rtc](rtc) | Picture and sound, with [WebRTC](https://github.com/webrtc-sdk/android) |
| [shared](shared) | What both apps have in common: device name, Wi-Fi, colors, icon |
| [tv](tv) | The TV app |
| [phone](phone) | The phone app |
| [scripts](scripts) | A test that uses the real apps like a person would, and checks of the release builds |

GitHub runs all tests on every push: on phones with Android 7, 9 and 14, and on Android TV with
nothing but the remote.

- [Requirements, and how each one is checked](requirements.md)
- [How the phone and the TV talk](docs/protocol.md)
- [Releasing a new version](docs/releasing.md)
