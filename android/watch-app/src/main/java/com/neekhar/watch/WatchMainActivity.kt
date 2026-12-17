package com.neekhar.watch

import android.Manifest
import android.app.PendingIntent
import android.app.PictureInPictureParams
import android.app.RemoteAction
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.graphics.Rect
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.neekhar.pccontrol.core.platform.PipHostActivity
import com.neekhar.pccontrol.core.theme.PcControlTheme
import com.neekhar.pccontrol.core.theme.PcTheme
import com.neekhar.pccontrol.core.theme.ThemeMode
import com.neekhar.watch.navigation.WatchAppShell
import com.neekhar.watch.navigation.WatchDeepLinkParser
import com.neekhar.watch.navigation.WatchDeepLinkTarget
import kotlinx.coroutines.flow.MutableStateFlow

/**
 * Single-activity Compose host for the standalone Watch application.
 *
 * Implements [PipHostActivity] for Auto-PiP + remote Play/Pause actions while streaming,
 * true-black edge-to-edge system bars, Samsung DeX adaptive layout via `LocalPcWindowInfo`,
 * voice-call foreground lifecycle tracking, and `neekharwatch://` deep-link handling.
 */
class WatchMainActivity : FragmentActivity(), PipHostActivity {

    private val pendingDeepLink = MutableStateFlow<WatchDeepLinkTarget?>(null)
    private val inPipMode = MutableStateFlow(false)

    @Volatile
    private var autoPipEnabled: Boolean = false

    @Volatile
    private var pipAspectRatio: Rational = Rational(16, 9)

    @Volatile
    private var pipSourceRectHint: Rect? = null

    @Volatile
    private var pipIsPlaying: Boolean? = null

    @Volatile
    private var pipPlayPauseCallback: (() -> Unit)? = null

    private var pipReceiverRegistered: Boolean = false

    private val pipActionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == ACTION_PIP_TOGGLE_PLAY_PAUSE) {
                pipPlayPauseCallback?.invoke()
            }
        }
    }

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            (application as? WatchApplication)?.container?.startBackgroundTasks()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        consumeIntent(intent)
        maybeRequestNotificationPermission()

        val app = application as WatchApplication
        val container = app.container

        runCatching {
            ContextCompat.registerReceiver(
                this,
                pipActionReceiver,
                IntentFilter(ACTION_PIP_TOGGLE_PLAY_PAUSE),
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            pipReceiverRegistered = true
        }

        setContent {
            val themeMode by container.prefs.themeMode.collectAsStateWithLifecycle(initialValue = ThemeMode.Dark)
            val deepLink by pendingDeepLink.collectAsStateWithLifecycle()
            val isPip by inPipMode.collectAsStateWithLifecycle()

            PcControlTheme(themeMode = themeMode) {
                val isDark = PcTheme.colors.isDark
                SideEffect {
                    val barStyle = if (isDark) {
                        SystemBarStyle.dark(AndroidColor.TRANSPARENT)
                    } else {
                        SystemBarStyle.light(AndroidColor.TRANSPARENT, AndroidColor.TRANSPARENT)
                    }
                    enableEdgeToEdge(
                        statusBarStyle = barStyle,
                        navigationBarStyle = barStyle,
                    )
                }

                WatchAppShell(
                    container = container,
                    activityProvider = { if (!isFinishing && !isDestroyed) this@WatchMainActivity else null },
                    pendingDeepLink = deepLink,
                    onDeepLinkConsumed = { pendingDeepLink.value = null },
                    isInPictureInPictureMode = isPip,
                    onOpenExternalUrl = ::openExternalUrl,
                )
            }
        }
    }

    override fun onStart() {
        super.onStart()
        (application as? WatchApplication)?.container?.setVoiceForeground(true)
    }

    override fun onStop() {
        (application as? WatchApplication)?.container?.setVoiceForeground(false)
        super.onStop()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeIntent(intent)
    }

    override fun onDestroy() {
        if (pipReceiverRegistered) {
            runCatching { unregisterReceiver(pipActionReceiver) }
            pipReceiverRegistered = false
        }
        pipPlayPauseCallback = null
        super.onDestroy()
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPipMode.value = isInPictureInPictureMode
    }

    override fun updateAutoPip(
        enabled: Boolean,
        aspectWidth: Int,
        aspectHeight: Int,
        isPlaying: Boolean?,
        sourceRectHint: Rect?,
        onTogglePlayPause: (() -> Unit)?,
    ) {
        autoPipEnabled = enabled
        val w = aspectWidth.coerceAtLeast(1)
        val h = aspectHeight.coerceAtLeast(1)
        val ratio = w.toFloat() / h.toFloat()
        val safeRational = when {
            ratio > 2.35f -> Rational(235, 100)
            ratio < 0.42f -> Rational(42, 100)
            else -> Rational(w, h)
        }
        pipAspectRatio = safeRational
        pipIsPlaying = isPlaying
        pipSourceRectHint = sourceRectHint?.takeIf { !it.isEmpty }
        pipPlayPauseCallback = if (isPlaying != null) onTogglePlayPause else null

        if (packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            runCatching {
                setPictureInPictureParams(buildPipParams(autoEnter = enabled))
            }
        }
    }

    override fun enterPipNow(): Boolean {
        if (!packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            return false
        }
        return runCatching {
            enterPictureInPictureMode(buildPipParams(autoEnter = autoPipEnabled))
        }.getOrDefault(false)
    }

    private fun buildPipParams(autoEnter: Boolean): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(pipAspectRatio)

        pipSourceRectHint?.let { rect ->
            if (!rect.isEmpty) {
                builder.setSourceRectHint(rect)
            }
        }

        val playing = pipIsPlaying
        if (playing != null) {
            val iconRes = if (playing) android.R.drawable.ic_media_pause else android.R.drawable.ic_media_play
            val title = if (playing) "Pause" else "Play"
            val intent = Intent(ACTION_PIP_TOGGLE_PLAY_PAUSE).setPackage(packageName)
            val pendingIntent = PendingIntent.getBroadcast(
                this,
                PIP_PLAY_PAUSE_REQ_CODE,
                intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.setActions(
                listOf(
                    RemoteAction(
                        Icon.createWithResource(this, iconRes),
                        title,
                        title,
                        pendingIntent,
                    ),
                ),
            )
        } else {
            builder.setActions(emptyList())
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setAutoEnterEnabled(autoEnter)
            builder.setSeamlessResizeEnabled(true)
        }
        return builder.build()
    }

    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        if (autoPipEnabled &&
            Build.VERSION.SDK_INT < Build.VERSION_CODES.S &&
            !isInPictureInPictureMode &&
            packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)
        ) {
            runCatching {
                enterPictureInPictureMode(buildPipParams(autoEnter = false))
            }
        }
    }

    private fun consumeIntent(intent: Intent?) {
        if (intent == null) return
        if (intent.action == Intent.ACTION_VIEW) {
            val raw = intent.dataString ?: return
            WatchDeepLinkParser.parseUri(raw)?.let { target ->
                pendingDeepLink.value = target
            }
        }
    }

    private fun maybeRequestNotificationPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return
        val status = ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS)
        if (status != PackageManager.PERMISSION_GRANTED) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }

    private fun openExternalUrl(url: String) {
        val uri = runCatching { Uri.parse(url) }.getOrNull() ?: return
        val launchedCustomTab = runCatching {
            CustomTabsIntent.Builder()
                .setShowTitle(true)
                .build()
                .launchUrl(this, uri)
            true
        }.getOrDefault(false)

        if (!launchedCustomTab) {
            runCatching {
                startActivity(Intent(Intent.ACTION_VIEW, uri))
            }
        }
    }

    companion object {
        private const val ACTION_PIP_TOGGLE_PLAY_PAUSE = "com.neekhar.watch.ACTION_PIP_TOGGLE_PLAY_PAUSE"
        private const val PIP_PLAY_PAUSE_REQ_CODE = 4301
    }
}
