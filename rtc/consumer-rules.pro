# WebRTC's native code looks up Java classes and methods by name, its own and those of its JNI helper.
# Nothing in the Java code refers to some of them, so without these rules a release build crashes on start.
-keep class org.webrtc.** { *; }
-keep class org.jni_zero.** { *; }
-dontwarn org.webrtc.**
-dontwarn org.jni_zero.**
