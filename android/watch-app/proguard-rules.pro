# Keep line numbers and source file names for crash stack traces
-keepattributes SourceFile,LineNumberTable,*Annotation*,Signature,InnerClasses,EnclosingMethod

# ------------------------------------------------------------------
# kotlinx.serialization (covers Navigation Compose @Serializable routes too)
# ------------------------------------------------------------------
-keep,includedescriptorclasses class com.neekhar.watch.**$$serializer { *; }
-keepclassmembers class com.neekhar.watch.** {
    *** Companion;
}
-keepclasseswithmembers class com.neekhar.watch.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep,includedescriptorclasses class com.neekhar.pccontrol.**$$serializer { *; }
-keepclassmembers class com.neekhar.pccontrol.** {
    *** Companion;
}
-keepclasseswithmembers class com.neekhar.pccontrol.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep @kotlinx.serialization.Serializable class ** { *; }
-keepclassmembers class kotlinx.serialization.json.** {
    *** Companion;
}
-keepclasseswithmembers class kotlinx.serialization.json.** {
    kotlinx.serialization.KSerializer serializer(...);
}

# ------------------------------------------------------------------
# OkHttp & Okio
# ------------------------------------------------------------------
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase

# ------------------------------------------------------------------
# Firebase Messaging (AAR bundles its own consumer rules)
# ------------------------------------------------------------------
-dontwarn com.google.firebase.**

# ------------------------------------------------------------------
# WebRTC (JNI native methods + @CalledByNative callbacks + class names for FindClass)
# ------------------------------------------------------------------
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

# ------------------------------------------------------------------
# Media3 / ExoPlayer & Coil 3 (each AAR bundles its own consumer ProGuard rules)
# ------------------------------------------------------------------
-dontwarn androidx.media3.**
-dontwarn coil3.**
