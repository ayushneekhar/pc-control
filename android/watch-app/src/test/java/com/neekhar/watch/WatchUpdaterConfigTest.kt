package com.neekhar.watch

import com.neekhar.pccontrol.core.platform.ApkUpdateLogic
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WatchUpdaterConfigTest {

    @Test
    fun updaterConstantsStrictlyTargetWatchArtifacts() {
        assertEquals("ayushneekhar/pc-control", WatchAppConfig.GITHUB_REPO)
        assertEquals("watch-v", WatchAppConfig.TAG_PREFIX)
        assertEquals("neekhar-watch.apk", WatchAppConfig.APK_ASSET_NAME)
        assertEquals("watch-version.json", WatchAppConfig.VERSION_ASSET_NAME)
        assertEquals("watch", WatchAppConfig.PUSH_APP_ID)
        assertEquals("neekharwatch", WatchAppConfig.DEEP_LINK_SCHEME)
    }

    @Test
    fun releaseListFilterSelectsOnlyWatchTagsAndIgnoresPcControlReleases() {
        val body = """
            [
              {
                "tag_name": "v2.99.0",
                "draft": false,
                "assets": [
                  {
                    "name": "pc-control.apk",
                    "browser_download_url": "https://github.com/ayushneekhar/pc-control/releases/download/v2.99.0/pc-control.apk",
                    "size": 50000000
                  }
                ]
              },
              {
                "tag_name": "watch-v1.1.0",
                "draft": false,
                "body": "Watch 1.1.0 release notes",
                "assets": [
                  {
                    "name": "neekhar-watch.apk",
                    "browser_download_url": "https://github.com/ayushneekhar/pc-control/releases/download/watch-v1.1.0/neekhar-watch.apk",
                    "size": 32000000,
                    "digest": "sha256:0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
                  },
                  {
                    "name": "watch-version.json",
                    "browser_download_url": "https://github.com/ayushneekhar/pc-control/releases/download/watch-v1.1.0/watch-version.json"
                  }
                ]
              }
            ]
        """.trimIndent()

        val result = ApkUpdateLogic.parseGithubReleaseListApiJson(
            status = 200,
            body = body,
            tagPrefix = WatchAppConfig.TAG_PREFIX,
            apkAssetName = WatchAppConfig.APK_ASSET_NAME,
            versionAssetName = WatchAppConfig.VERSION_ASSET_NAME,
        )
        assertTrue(result.isSuccess)
        val matched = result.getOrThrow()
        assertEquals("1.1.0", matched.release.versionName)
        assertEquals(
            "https://github.com/ayushneekhar/pc-control/releases/download/watch-v1.1.0/neekhar-watch.apk",
            matched.release.downloadUrl,
        )
        assertEquals(
            "https://github.com/ayushneekhar/pc-control/releases/download/watch-v1.1.0/watch-version.json",
            matched.versionAssetUrl,
        )
        assertTrue(
            ApkUpdateLogic.isNewerRelease(
                currentVersionName = "1.0.0",
                currentVersionCode = 1L,
                remote = matched.release,
            ),
        )
    }

    @Test
    fun watchInfoDtoMapsValidWatchReleaseAndRejectsPcControlTag() {
        val validDto = WatchLatestReleaseDto(
            version = "1.2.0",
            versionCode = 3,
            tag = "watch-v1.2.0",
            apkUrl = "https://github.com/ayushneekhar/pc-control/releases/download/watch-v1.2.0/neekhar-watch.apk",
            sha256 = "abcdef",
            size = 42_000_000L,
            notes = "Initial Watch release",
        )
        val mapped = validDto.toApkRelease()
        assertNotNull(mapped)
        assertEquals("1.2.0", mapped!!.versionName)
        assertEquals(3, mapped.versionCode)
        assertEquals(42_000_000L, mapped.size)

        val pcControlDto = WatchLatestReleaseDto(
            version = "2.28.0",
            versionCode = 97,
            tag = "v2.28.0",
            apkUrl = "https://github.com/ayushneekhar/pc-control/releases/download/v2.28.0/pc-control.apk",
        )
        assertNull(pcControlDto.toApkRelease())

        assertFalse(
            ApkUpdateLogic.isNewerRelease(
                currentVersionName = "1.2.0",
                currentVersionCode = 3L,
                remote = mapped,
            ),
        )
    }
}
