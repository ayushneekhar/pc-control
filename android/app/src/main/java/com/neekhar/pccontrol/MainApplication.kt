package com.neekhar.pccontrol

import android.app.Application
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.os.Build
import java.io.File
import org.json.JSONObject
import com.margelo.nitro.nitroota.utils.CrashHandler
import com.margelo.nitro.nitroota.utils.PreferencesUtils
import expo.modules.pcnative.OtaVerifier
import android.content.res.Configuration

import com.facebook.react.PackageList
import com.facebook.react.ReactApplication
import com.facebook.react.ReactNativeApplicationEntryPoint.loadReactNative
import com.facebook.react.ReactPackage
import com.facebook.react.ReactHost
import com.facebook.react.common.ReleaseLevel
import com.facebook.react.defaults.DefaultNewArchitectureEntryPoint

import expo.modules.ApplicationLifecycleDispatcher
import expo.modules.ExpoReactHostFactory

class MainApplication : Application(), ReactApplication {

  private val nitroOtaPreferencesSuiteName = "NitroOtaPrefs"
  private val nitroOtaBinaryFingerprintKey = "pccontrol_nitro_ota_last_seen_binary_fingerprint"

  override val reactHost: ReactHost by lazy {
    ExpoReactHostFactory.getDefaultReactHost(
      context = applicationContext,
      packageList =
        PackageList(this).packages.apply {
          // Packages that cannot be autolinked yet can be added manually here, for example:
          // add(MyReactNativePackage())
        },
      jsBundleFilePath = getSafeNitroOtaBundlePath()
    )
  }

  override fun onCreate() {
    super.onCreate()
    DefaultNewArchitectureEntryPoint.releaseLevel = try {
      ReleaseLevel.valueOf(BuildConfig.REACT_NATIVE_RELEASE_LEVEL.uppercase())
    } catch (e: IllegalArgumentException) {
      ReleaseLevel.STABLE
    }
    loadReactNative(this)
    ApplicationLifecycleDispatcher.onApplicationCreate(this)
  }

  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    ApplicationLifecycleDispatcher.onConfigurationChanged(this, newConfig)
  }

  private fun getSafeNitroOtaBundlePath(): String? {
    CrashHandler.install(this)
    val sharedPreferences = getSharedPreferences(nitroOtaPreferencesSuiteName, MODE_PRIVATE)
    resetNitroOtaForBinaryChangeIfNeeded(sharedPreferences)
    val preferences = PreferencesUtils.create(this)
    val storedPath = preferences.getOtaUnzippedPath()
    if (storedPath.isNullOrEmpty()) return null
    if (!File(storedPath).isFile) {
      rejectNitroOtaBundle(preferences, storedPath, "missing_bundle_file",
        "A downloaded update could not be loaded, so the app went back to the version built into the APK.")
      return null
    }
    val problem = OtaVerifier.check(this, storedPath)
    if (problem != null) {
      rejectNitroOtaBundle(preferences, storedPath, "rejected_bundle",
        "A downloaded update was refused ($problem), so the app went back to the version built into the APK.")
      return null
    }
    return storedPath
  }

  private fun resetNitroOtaForBinaryChangeIfNeeded(sharedPreferences: SharedPreferences) {
    val current = try {
      val pi = packageManager.getPackageInfo(packageName, 0)
      val code = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) pi.longVersionCode else {
        @Suppress("DEPRECATION") pi.versionCode.toLong()
      }
      "${pi.versionName}|$code|${pi.lastUpdateTime}"
    } catch (_: PackageManager.NameNotFoundException) { "unknown" }
    if (sharedPreferences.getString(nitroOtaBinaryFingerprintKey, null) == current) return
    clearNitroOtaPreferenceKeys(sharedPreferences)
    deleteNitroOtaDirs()
    sharedPreferences.edit().putString(nitroOtaBinaryFingerprintKey, current).apply()
  }

  private fun clearNitroOtaPreferenceKeys(sharedPreferences: SharedPreferences) {
    val prefixes = listOf("ota_unzipped_path_", "ota_version_", "ota_update_download_url_",
      "ota_update_version_check_url_", "ota_bundle_name_", "ota_previous_unzipped_path_", "ota_previous_version_",
      "ota_rollback_count_", "ota_blacklisted_versions_", "ota_rollback_history_", "ota_pending_validation_",
      "ota_notified_rollback_count_")
    val editor = sharedPreferences.edit()
    sharedPreferences.all.keys.filter { k -> prefixes.any(k::startsWith) }.forEach(editor::remove)
    editor.apply()
  }

  private fun deleteNitroOtaDirs() {
    try {
      (filesDir.listFiles { f -> f.isDirectory && f.name.startsWith("ota_unzipped_") } ?: emptyArray())
        .forEach { runCatching { it.deleteRecursively() } }
    } catch (_: Exception) {}
  }

  private fun rejectNitroOtaBundle(preferences: PreferencesUtils, path: String, reason: String, message: String) {
    try {
      OtaVerifier.recoveryFile(this).writeText(JSONObject()
        .put("reason", reason)
        .put("message", message)
        .put("otaVersion", preferences.getOtaVersion() ?: JSONObject.NULL)
        .put("previousOtaVersion", preferences.getPreviousVersion() ?: JSONObject.NULL)
        .put("bundleName", File(path).name)
        .put("detectedAtMs", System.currentTimeMillis()).toString())
    } catch (_: Exception) {}
    try { preferences.clearOtaData() } catch (_: Exception) {}
    deleteNitroOtaDirs()
  }
}
