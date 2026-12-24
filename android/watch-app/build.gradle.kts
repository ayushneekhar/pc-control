import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import java.io.File

plugins {
    alias(libs.plugins.android.application)
    alias(libs.plugins.kotlin.android)
    alias(libs.plugins.kotlin.compose)
    alias(libs.plugins.kotlin.serialization)
}

fun parseKeystoreEnvFile(file: File): Map<String, String> {
    if (!file.isFile) return emptyMap()
    val result = mutableMapOf<String, String>()
    file.readLines().forEach { rawLine ->
        val line = rawLine.trim().removePrefix("export ").trim()
        if (line.isEmpty() || line.startsWith("#")) return@forEach
        val eq = line.indexOf('=')
        if (eq <= 0) return@forEach
        val key = line.substring(0, eq).trim()
        var value = line.substring(eq + 1).trim()
        value = when {
            value.length >= 2 && value.startsWith("'") && value.endsWith("'") ->
                value.substring(1, value.length - 1)
            value.length >= 2 && value.startsWith("\"") && value.endsWith("\"") ->
                value.substring(1, value.length - 1)
                    .replace("\\\"", "\"")
                    .replace("\\\\", "\\")
            else ->
                // Unescape shell printf '%q' backslashes
                value.replace(Regex("\\\\(.)"), "$1")
        }
        if (key.isNotEmpty()) {
            result[key] = value
        }
    }
    return result
}

val keystoreEnvFile = File(System.getProperty("user.home"), ".config/pc-control/keystore.env")
val fileSigningEnv = parseKeystoreEnvFile(keystoreEnvFile)

fun signingVar(name: String): String? =
    System.getenv(name)?.takeIf { it.isNotBlank() } ?: fileSigningEnv[name]?.takeIf { it.isNotBlank() }

val releaseKeystorePath = signingVar("PCC_KEYSTORE")
val releaseKeyAlias = signingVar("PCC_KEY_ALIAS")
val releaseStorePassword = signingVar("PCC_STORE_PASSWORD")
val releaseKeyPassword = signingVar("PCC_KEY_PASSWORD")
val hasReleaseSigning = !releaseKeystorePath.isNullOrBlank() &&
    File(releaseKeystorePath).isFile &&
    !releaseKeyAlias.isNullOrBlank() &&
    !releaseStorePassword.isNullOrBlank() &&
    !releaseKeyPassword.isNullOrBlank()

// R8 is opt-in (-Ppcc.minify=true) for milestone releases; everyday release builds skip it.
// Both variants are non-debuggable and signed with the same key, so they upgrade each other.
val minifyRelease = (findProperty("pcc.minify") as? String)?.toBooleanStrict() ?: false

android {
    namespace = "com.neekhar.watch"
    compileSdk = 35

    defaultConfig {
        applicationId = "com.neekhar.watch"
        minSdk = 30
        targetSdk = 35
        versionCode = (findProperty("watch.versionCode") as? String)?.toIntOrNull() ?: 4
        versionName = (findProperty("watch.versionName") as? String)?.takeIf { it.isNotBlank() } ?: "1.2.0"

        testInstrumentationRunner = "androidx.test.runner.AndroidJUnitRunner"
        vectorDrawables {
            useSupportLibrary = true
        }
        ndk {
            abiFilters += listOf("arm64-v8a")
        }
    }

    signingConfigs {
        if (hasReleaseSigning) {
            create("release") {
                storeFile = File(releaseKeystorePath!!)
                storePassword = releaseStorePassword
                keyAlias = releaseKeyAlias
                keyPassword = releaseKeyPassword
            }
        }
    }

    buildTypes {
        debug {
            isMinifyEnabled = false
        }
        release {
            isDebuggable = false
            isMinifyEnabled = minifyRelease
            isShrinkResources = minifyRelease
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro",
            )
            signingConfig = if (hasReleaseSigning) {
                signingConfigs.getByName("release")
            } else {
                signingConfigs.getByName("debug")
            }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }

    buildFeatures {
        compose = true
        buildConfig = true
    }

    packaging {
        // Store un-minified dex compressed to keep OTA downloads small.
        dex {
            useLegacyPackaging = !minifyRelease
        }
        resources {
            excludes += "/META-INF/{AL2.0,LGPL2.1}"
        }
    }
}

kotlin {
    compilerOptions {
        jvmTarget.set(JvmTarget.JVM_17)
    }
}

dependencies {
    implementation(project(":core"))
    implementation(project(":feature-watch"))
    implementation(project(":icons"))

    implementation(libs.androidx.core.ktx)
    implementation(libs.androidx.appcompat)
    implementation(libs.androidx.activity.compose)
    implementation(libs.androidx.browser)

    implementation(libs.androidx.lifecycle.runtime.ktx)
    implementation(libs.androidx.lifecycle.runtime.compose)
    implementation(libs.androidx.lifecycle.viewmodel.compose)
    implementation(libs.androidx.navigation.compose)

    implementation(platform(libs.androidx.compose.bom))
    implementation(libs.androidx.compose.ui)
    implementation(libs.androidx.compose.ui.graphics)
    implementation(libs.androidx.compose.ui.tooling.preview)
    implementation(libs.androidx.compose.foundation)
    implementation(libs.androidx.compose.material3)
    implementation(libs.androidx.compose.material3.adaptive)
    debugImplementation(libs.androidx.compose.ui.tooling)

    implementation(libs.kotlinx.coroutines.android)
    implementation(libs.kotlinx.serialization.json)

    implementation(libs.okhttp)
    implementation(libs.okhttp.sse)

    implementation(libs.coil.compose)
    implementation(libs.coil.network.okhttp)

    implementation(libs.androidx.datastore.preferences)
    implementation(libs.androidx.profileinstaller)

    implementation(platform(libs.firebase.bom))
    implementation(libs.firebase.messaging)

    implementation(libs.media3.exoplayer)
    implementation(libs.media3.exoplayer.hls)
    implementation(libs.media3.datasource.okhttp)
    implementation(libs.media3.ui)
    implementation(libs.jellyfin.media3.ffmpeg.decoder)

    implementation(libs.webrtc)

    testImplementation(libs.junit)
    testImplementation(libs.kotlinx.coroutines.test)
}

// Apply Google Services ONLY when watch-app/google-services.json exists AND contains com.neekhar.watch
// so CI builds pass cleanly before the second Firebase Android app entry is configured.
val googleServicesFile = file("google-services.json")
if (googleServicesFile.isFile && googleServicesFile.readText().contains("com.neekhar.watch")) {
    apply(plugin = "com.google.gms.google-services")
}
