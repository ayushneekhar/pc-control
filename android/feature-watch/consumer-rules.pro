# WebRTC (JNI native methods + @CalledByNative callbacks + class names for FindClass)
-keepnames class org.webrtc.**
-keepclasseswithmembernames,includedescriptorclasses class * {
    native <methods>;
}
-keep @org.webrtc.CalledByNative class * { *; }
-keepclassmembers class * {
    @org.webrtc.CalledByNative <methods>;
    @org.webrtc.CalledByNative <fields>;
}
-dontwarn org.webrtc.**
-dontwarn io.getstream.**

# Media3 / ExoPlayer & Coil 3
-dontwarn androidx.media3.**
-dontwarn coil3.**
