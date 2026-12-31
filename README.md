# VideoMirror

Shows your phone's camera on your Fire TV, live, over your own Wi-Fi.

Version 2 is being built on this branch. It replaces the picture, sound and pairing of version 1.
This page will be completed when the new apps have passed their tests.

```bash
./gradlew :core:test                                  # pairing and connection tests, no device needed
./gradlew :tv:assembleDebug :phone:assembleDebug      # both apps
```
