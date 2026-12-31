# WebRTC's native code looks up its Java classes and methods by name.
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**
