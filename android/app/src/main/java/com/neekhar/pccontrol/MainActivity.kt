package com.neekhar.pccontrol

import android.Manifest
import android.app.PictureInPictureParams
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Rational
import androidx.activity.SystemBarStyle
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.browser.customtabs.CustomTabsIntent
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.core.content.ContextCompat
import androidx.fragment.app.FragmentActivity
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import com.neekhar.pccontrol.core.platform.PcNotifier
import com.neekhar.pccontrol.core.platform.ShareFiles
import com.neekhar.pccontrol.core.platform.ShareIntentParser
import com.neekhar.pccontrol.core.platform.SharePayload
import com.neekhar.pccontrol.core.platform.ShareStager
import com.neekhar.pccontrol.core.theme.PcControlTheme
import com.neekhar.pccontrol.core.theme.PcTheme
import com.neekhar.pccontrol.core.theme.ThemeMode
import com.neekhar.pccontrol.feature.chat.MAX_ATTACHMENT_BYTES
import com.neekhar.pccontrol.navigation.DeepLinkParser
import com.neekhar.pccontrol.navigation.DeepLinkTarget
import com.neekhar.pccontrol.navigation.PcAppShell
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * Single-activity Compose host extending [FragmentActivity] so AndroidX BiometricPrompt
 * works directly from any feature screen. Supports PiP for Cat Cams, deep links
 * (`pccontrol://...`, `https://app.t3.codes/threads/...`), and `ACTION_SEND` /
 * `ACTION_SEND_MULTIPLE` share intents.
 */
class MainActivity : FragmentActivity() {

    private val pendingDeepLink = MutableStateFlow<DeepLinkTarget?>(null)
    private val pendingShare = MutableStateFlow<SharePayload?>(null)
    private val inPipMode = MutableStateFlow(false)

    /** Fingerprint of the last share intent imported, persisted so restores don't re-import it. */
    private var lastShareFingerprint: String? = null

    @Volatile
    private var autoPipEnabled: Boolean = false

    @Volatile
    private var pipAspectRatio: Rational = Rational(16, 9)

    private val notificationPermissionLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) {
            (application as? PcControlApp)?.container?.startBackgroundTasks()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        lastShareFingerprint = savedInstanceState?.getString(STATE_LAST_SHARE_FP)
        consumeIntent(intent, isRestoring = savedInstanceState != null)
        maybeRequestNotificationPermission()

        val app = application as PcControlApp
        val container = app.container

        setContent {
            val themeMode by container.prefs.themeMode.collectAsStateWithLifecycle(initialValue = ThemeMode.System)
            val deepLink by pendingDeepLink.collectAsStateWithLifecycle()
            val share by pendingShare.collectAsStateWithLifecycle()
            val isPip by inPipMode.collectAsStateWithLifecycle()

            PcControlTheme(themeMode = themeMode) {
                val isDark = PcTheme.colors.isDark
                LaunchedEffect(isDark) {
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

                PcAppShell(
                    container = container,
                    activityProvider = { if (!isFinishing && !isDestroyed) this@MainActivity else null },
                    pendingDeepLink = deepLink,
                    onDeepLinkConsumed = { pendingDeepLink.value = null },
                    pendingShare = share,
                    onShareConsumed = { pendingShare.value = null },
                    isInPictureInPictureMode = isPip,
                    onOpenExternalUrl = ::openExternalUrl,
                )
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        consumeIntent(intent, isRestoring = false)
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        lastShareFingerprint?.let { outState.putString(STATE_LAST_SHARE_FP, it) }
    }

    override fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        newConfig: Configuration,
    ) {
        super.onPictureInPictureModeChanged(isInPictureInPictureMode, newConfig)
        inPipMode.value = isInPictureInPictureMode
    }

    /**
     * Configures automatic Picture-in-Picture when leaving the app while a Live/Replay camera
     * stream is active. Uses `setAutoEnterEnabled` on Android 12+ (API 31+) and falls back to
     * [onUserLeaveHint] on Android 11 (API 30).
     */
    fun updateAutoPip(
        enabled: Boolean,
        aspectWidth: Int = 16,
        aspectHeight: Int = 9,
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

        if (packageManager.hasSystemFeature(PackageManager.FEATURE_PICTURE_IN_PICTURE)) {
            runCatching {
                setPictureInPictureParams(buildPipParams(autoEnter = enabled))
            }
        }
    }

    private fun buildPipParams(autoEnter: Boolean): PictureInPictureParams {
        val builder = PictureInPictureParams.Builder()
            .setAspectRatio(pipAspectRatio)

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

    private fun consumeIntent(intent: Intent?, isRestoring: Boolean) {
        if (intent == null) return
        if (PcNotifier.isChatDeepLink(intent)) {
            PcNotifier.clearAllChatNotifications(applicationContext)
        }
        when (intent.action) {
            Intent.ACTION_VIEW -> {
                val raw = intent.dataString ?: return
                DeepLinkParser.parseUri(raw)?.let { target ->
                    pendingDeepLink.value = target
                }
            }
            Intent.ACTION_SEND, Intent.ACTION_SEND_MULTIPLE -> {
                val fingerprint = ShareIntentParser.fingerprint(intent) ?: return
                val fromHistory = (intent.flags and Intent.FLAG_ACTIVITY_LAUNCHED_FROM_HISTORY) != 0
                if (!ShareFiles.shouldImport(fingerprint, lastShareFingerprint, isRestoring, fromHistory)) {
                    ShareIntentParser.parseIntent(intent, context = null, consume = true)
                    return
                }
                lastShareFingerprint = fingerprint
                val payload = ShareIntentParser.parseIntent(intent, context = this, consume = true) ?: return
                val placesAlias = intent.component?.className == SAVE_TO_PLACES_ALIAS
                stageShare(if (placesAlias) payload.copy(saveToPlaces = true) else payload)
            }
        }
    }

    /**
     * Copies shared URIs into app cache before publishing the payload: the sender's read grant is
     * tied to this activity and can be gone by the time the user signs in or Chat finishes loading.
     */
    private fun stageShare(payload: SharePayload) {
        if (payload.attachments.isEmpty()) {
            pendingShare.value = payload
            return
        }
        val appContext = applicationContext
        lifecycleScope.launch {
            val staged = withContext(Dispatchers.IO) {
                runCatching { ShareStager.stage(appContext, payload, MAX_ATTACHMENT_BYTES.toLong()) }.getOrNull()
            }
            pendingShare.value = staged?.payload
                ?: payload.copy(attachments = emptyList(), notice = "Couldn't read the shared files.")
        }
    }

    private companion object {
        const val SAVE_TO_PLACES_ALIAS = "com.neekhar.pccontrol.SaveToPlaces"
        const val STATE_LAST_SHARE_FP = "pcc.lastShareFingerprint"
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
}
