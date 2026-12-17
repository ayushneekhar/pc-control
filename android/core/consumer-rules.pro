# kotlinx.serialization models in :core
-keep,includedescriptorclasses class com.neekhar.pccontrol.**$$serializer { *; }
-keepclassmembers class com.neekhar.pccontrol.** {
    *** Companion;
}
-keepclasseswithmembers class com.neekhar.pccontrol.** {
    kotlinx.serialization.KSerializer serializer(...);
}
-keep @kotlinx.serialization.Serializable class ** { *; }

# OkHttp & Okio
-dontwarn okhttp3.**
-dontwarn okio.**
-dontwarn javax.annotation.**
-dontwarn org.conscrypt.**
-dontwarn org.bouncycastle.**
-dontwarn org.openjsse.**
-keepnames class okhttp3.internal.publicsuffix.PublicSuffixDatabase
