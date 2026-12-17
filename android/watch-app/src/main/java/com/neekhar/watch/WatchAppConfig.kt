package com.neekhar.watch

import com.neekhar.pccontrol.core.platform.ApkRelease
import com.neekhar.pccontrol.core.platform.ApkUpdateLogic
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Shared configuration constants and pure-Kotlin release DTO mapping for the standalone Watch app.
 */
object WatchAppConfig {
    const val GITHUB_REPO = "ayushneekhar/pc-control"
    const val TAG_PREFIX = "watch-v"
    const val APK_ASSET_NAME = "neekhar-watch.apk"
    const val VERSION_ASSET_NAME = "watch-version.json"
    const val PUSH_APP_ID = "watch"
    const val DEEP_LINK_SCHEME = "neekharwatch"
    const val WATCH_INFO_PATH = "/pc/api/watch/info"
    const val WATCH_APK_PATH = "/pc/api/watch/apk"
}

@Serializable
data class WatchLatestReleaseDto(
    val version: String = "",
    @SerialName("version_code") val versionCode: Int? = null,
    val tag: String = "",
    @SerialName("apk_url") val apkUrl: String = "",
    val sha256: String? = null,
    val size: Long = 0L,
    val notes: String? = null,
    @SerialName("published_at") val publishedAt: String? = null,
) {
    /**
     * Converts the server's `GET /pc/api/watch/info` release object into [ApkRelease].
     * Strictly verifies that the release belongs to the `watch-v*` namespace when a tag is supplied
     * so a PC Control release can never cross-contaminate Watch updates.
     */
    fun toApkRelease(): ApkRelease? {
        val cleanTag = tag.trim()
        val parsedTagVer = if (cleanTag.isNotEmpty()) {
            ApkUpdateLogic.parseTagVersion(cleanTag, WatchAppConfig.TAG_PREFIX) ?: return null
        } else {
            null
        }
        val cleanVersion = version.trim().removePrefix("v").ifBlank {
            parsedTagVer?.let { v ->
                buildString {
                    append("${v.major}.${v.minor}.${v.patch}")
                    if (!v.preRelease.isNullOrBlank()) append("-${v.preRelease}")
                }
            }.orEmpty()
        }
        if (cleanVersion.isEmpty() || ApkUpdateLogic.parseSemanticVersion(cleanVersion) == null) {
            return null
        }
        val cleanUrl = apkUrl.trim().takeIf {
            it.startsWith("https://") || it.startsWith("http://")
        }
        return ApkRelease(
            versionName = cleanVersion,
            versionCode = (versionCode ?: 0).coerceAtLeast(0),
            sha256 = sha256?.trim().orEmpty(),
            size = size.coerceAtLeast(0L),
            downloadUrl = cleanUrl,
            releaseNotes = notes?.trim()?.takeIf { it.isNotEmpty() },
        )
    }
}

@Serializable
data class WatchInfoResponse(
    val app: String = "watch",
    val host: String = "",
    @SerialName("server_version") val serverVersion: String = "",
    val repo: String = WatchAppConfig.GITHUB_REPO,
    val latest: WatchLatestReleaseDto? = null,
)

@Serializable
data class WatchPublicConfigResponse(
    @SerialName("api_url") val apiUrl: String = "",
    @SerialName("api_token") val apiToken: String = "",
    @SerialName("cf_access_client_id") val cfAccessClientId: String = "",
    @SerialName("cf_access_client_secret") val cfAccessClientSecret: String = "",
)

@Serializable
data class WatchPushStatusResponse(
    val configured: Boolean = false,
    val registered: Boolean = false,
)
