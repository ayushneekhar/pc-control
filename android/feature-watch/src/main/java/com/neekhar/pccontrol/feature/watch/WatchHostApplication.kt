package com.neekhar.pccontrol.feature.watch

import android.content.Intent
import androidx.annotation.DrawableRes
import com.neekhar.pccontrol.feature.tvremote.TvRemoteRepository
import com.neekhar.pccontrol.feature.watch.downloads.WatchDownloadManager
import com.neekhar.pccontrol.feature.watch.voice.VoiceChatManager
import kotlinx.coroutines.CoroutineScope

/**
 * Target destination opened when tapping a notification posted by a `:feature-watch`
 * foreground service.
 */
enum class WatchNotificationDestination {
    WATCH_HOME,
    OFFLINE_DOWNLOADS,
    TV_REMOTE,
}

/**
 * Contract implemented by the host [android.app.Application] (`PcControlApp` in `:app`, or the
 * standalone Watch `Application` in `:watch-app`) so `:feature-watch` foreground services can
 * obtain shared managers, notification branding, and launch intents without hardcoding any
 * concrete app or activity class.
 */
interface WatchHostApplication {
    val watchDownloadManager: WatchDownloadManager
    val voiceChatManager: VoiceChatManager
    val tvRemoteRepository: TvRemoteRepository
    val appScope: CoroutineScope

    @get:DrawableRes
    val watchNotificationSmallIconRes: Int

    fun createWatchLaunchIntent(destination: WatchNotificationDestination): Intent
}
