# JNA (pulled in by the iroh AAR) resolves natives reflectively.
-keep class com.sun.jna.** { *; }
-keepclassmembers class * extends com.sun.jna.** { *; }
-dontwarn java.awt.**

# uniffi callback interfaces are invoked from Rust through JNA.
-keep class computer.iroh.** { *; }

# WebRTC is called from JNI in both directions.
-keep class org.webrtc.** { *; }
-dontwarn org.webrtc.**
