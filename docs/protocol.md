# How the phone and the TV talk

Everything stays on the home network. There are three parts.

| Part | Transport | Code |
|---|---|---|
| Finding | UDP 8772, broadcast | [Finder.kt](../core/src/main/kotlin/com/videomirror/core/Finder.kt) |
| Pairing and control | TCP 8772, or another port if that's taken | [Handshake.kt](../core/src/main/kotlin/com/videomirror/core/Handshake.kt), [TvServer.kt](../core/src/main/kotlin/com/videomirror/core/TvServer.kt), [PhoneClient.kt](../core/src/main/kotlin/com/videomirror/core/PhoneClient.kt) |
| Picture and sound | WebRTC, directly between the two devices | [CameraSender.kt](../rtc/src/main/kotlin/com/videomirror/rtc/CameraSender.kt), [MirrorReceiver.kt](../rtc/src/main/kotlin/com/videomirror/rtc/MirrorReceiver.kt) |

## Finding

The phone broadcasts `{"t":"find","v":2}`. A TV answers with its id, name and TCP port, never with the
room code. The phone uses the address that the answer came from, not one that it claims.

The QR code holds `VIDEOMIRROR://192.168.1.20/BCDF`. The phone only accepts private addresses, because
any website can open such a link.

## Pairing

Each message is a four-byte length and then JSON.

```
phone → tv    hello   version, id, name, nonce
tv → phone    hi      version, id, name, nonce, whether it knows this phone
```

Then one of two proofs:

- **With the code**, for a phone that's new. SRP-6a (RFC 5054, 3072-bit group, SHA-256) lets each side
  prove that it knows the four letters without sending them, or anything they could be worked out from.
  The TV then gives the phone a random 256-bit token for next time.
- **With the token**, for a phone that has paired before. Both sides send an HMAC over the exchange.

The TV proves itself too. A device that copies a TV's name gets one guess at the code and never sees a
picture.

After that, everything is sealed with AES-256-GCM. The keys depend on the proof and on every field that
was exchanged, so changing even a name on the way breaks the connection.

After five wrong codes the TV shows a new one and refuses codes for 10 seconds, then 20, 40 and so on
up to five minutes. There are 160,000 codes. Codes have no vowels, so they never spell a word.

## Control

| Message | From | Meaning |
|---|---|---|
| `welcome` | TV | You're on the screen. |
| `busy` | TV | Someone else is, and this is their name. |
| `takeover` | Phone | Replace them. |
| `replaced` | TV | Someone replaced you. |
| `offer`, `answer`, `ice` | Both | Setting up WebRTC. `g` counts attempts, so late messages of an old one are ignored. |
| `cam` | Phone | Whether the camera and microphone are on, and whether to mirror the picture. |
| `plain-video` | TV | Video arrives but can't be shown, so use VP8. |
| `ping` | Both | Every two seconds. After seven seconds of silence a link counts as dead. |
| `bye` | Both | Leaving on purpose. |

## Picture and sound

WebRTC encrypts picture and sound with keys that are agreed through fingerprints in the sealed `offer`
and `answer`, so someone on the Wi-Fi can't swap them. There are no STUN or TURN servers, and mobile
data, VPN and loopback addresses are never used.

H.264 is used when the phone's video chip can encode it, and VP8 otherwise.
