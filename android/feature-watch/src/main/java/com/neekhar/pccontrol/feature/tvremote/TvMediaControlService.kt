package com.neekhar.pccontrol.feature.tvremote

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ServiceInfo
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import android.media.MediaMetadata
import android.media.session.MediaSession
import android.media.session.PlaybackState
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import coil3.SingletonImageLoader
import coil3.request.ImageRequest
import coil3.request.SuccessResult
import coil3.request.allowHardware
import coil3.toBitmap
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.feature.watch.WatchHostApplication
import com.neekhar.pccontrol.feature.watch.WatchNotificationDestination
import com.neekhar.pccontrol.feature.watch.player.WatchPlayerHelpers
import com.neekhar.pccontrol.watchlib.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicLong

internal data class TvMediaViewModelPush(
    val seq: Long,
    val session: TvSessionResponse,
    val selectedSessionId: String?,
    val selectedDeviceName: String?,
    val elapsedRealtimeMs: Long,
)

data class TvSessionFcmTransition(
    val state: String,
    val sessionId: String? = null,
    val deviceName: String? = null,
    val itemId: String? = null,
    val title: String? = null,
    val subtitle: String? = null,
    val seriesName: String? = null,
    val positionMs: Long? = null,
    val durationMs: Long? = null,
    val playbackRate: Float? = null,
    val tsMs: Long? = null,
) {
    companion object {
        fun fromFcmData(data: Map<String, String>): TvSessionFcmTransition? {
            val state = data["state"]?.trim()?.lowercase()?.takeIf { it.isNotEmpty() } ?: return null
            return TvSessionFcmTransition(
                state = state,
                sessionId = data["session_id"]?.trim()?.takeIf { it.isNotEmpty() },
                deviceName = data["device_name"]?.trim()?.takeIf { it.isNotEmpty() },
                itemId = data["item_id"]?.trim()?.takeIf { it.isNotEmpty() },
                title = data["title"]?.trim()?.takeIf { it.isNotEmpty() },
                subtitle = data["subtitle"]?.trim()?.takeIf { it.isNotEmpty() },
                seriesName = data["series_name"]?.trim()?.takeIf { it.isNotEmpty() },
                positionMs = data["position_ms"]?.toLongOrNull(),
                durationMs = data["duration_ms"]?.toLongOrNull(),
                playbackRate = data["playback_rate"]?.toFloatOrNull(),
                tsMs = data["ts_ms"]?.toLongOrNull(),
            )
        }
    }
}

/**
 * Coordinates [TvMediaControlService] lifecycle and bidirectional session sync between
 * [TvRemoteViewModel], local [WatchPlayerScreen] ExoPlayer playback, and the Android
 * lock screen / notification shade `MediaSession`.
 */
object TvMediaControlController {
    const val CHANNEL_ID = "tv_media_controls"
    internal const val ID_TV_MEDIA = 60

    internal const val ACTION_START = "com.neekhar.pccontrol.tvmedia.START"
    internal const val ACTION_STOP_SERVICE = "com.neekhar.pccontrol.tvmedia.STOP_SERVICE"
    internal const val ACTION_DISMISSED = "com.neekhar.pccontrol.tvmedia.DISMISSED"
    internal const val ACTION_PLAY_PAUSE = "com.neekhar.pccontrol.tvmedia.PLAY_PAUSE"
    internal const val ACTION_REWIND_10 = "com.neekhar.pccontrol.tvmedia.REWIND_10"
    internal const val ACTION_FORWARD_10 = "com.neekhar.pccontrol.tvmedia.FORWARD_10"
    internal const val ACTION_SKIP_SEGMENT = "com.neekhar.pccontrol.tvmedia.SKIP_SEGMENT"
    internal const val ACTION_STOP_PLAYBACK = "com.neekhar.pccontrol.tvmedia.STOP_PLAYBACK"

    internal const val EXTRA_AWAITING_START = "awaiting_start"
    internal const val EXTRA_SESSION_ID = "session_id"
    internal const val EXTRA_DEVICE_NAME = "device_name"

    private const val TAG = "TvMediaCtrl"

    private val pushSeq = AtomicLong(0L)

    private val _isRunning = MutableStateFlow(false)
    val isRunningFlow: StateFlow<Boolean> = _isRunning.asStateFlow()

    @Volatile
    var running: Boolean = false
        internal set(value) {
            field = value
            _isRunning.value = value
        }

    @Volatile
    var localWatchActive: Boolean = false
        private set

    private val _viewModelStreamActive = MutableStateFlow(false)
    internal val viewModelStreamActiveFlow: StateFlow<Boolean> = _viewModelStreamActive.asStateFlow()

    @Volatile
    internal var viewModelStreamActive: Boolean = false
        private set

    @Volatile
    internal var lastViewModelPushElapsedMs: Long = 0L
        private set

    @Volatile
    internal var targetSessionId: String? = null
        private set

    @Volatile
    internal var targetDeviceName: String? = null
        private set

    @Volatile
    private var dismissedItemKey: String? = null

    private val _viewModelPushes = MutableStateFlow<TvMediaViewModelPush?>(null)
    internal val viewModelPushes: StateFlow<TvMediaViewModelPush?> = _viewModelPushes.asStateFlow()

    private val _fcmTransitions = MutableSharedFlow<TvSessionFcmTransition>(extraBufferCapacity = 8)
    internal val fcmTransitions: SharedFlow<TvSessionFcmTransition> = _fcmTransitions.asSharedFlow()

    private val _serviceSessionUpdates = MutableSharedFlow<TvSessionResponse>(extraBufferCapacity = 8)
    val serviceSessionUpdates: SharedFlow<TvSessionResponse> = _serviceSessionUpdates.asSharedFlow()

    fun ensureChannel(ctx: Context) {
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        val channel = NotificationChannel(
            CHANNEL_ID,
            "TV playback controls",
            NotificationManager.IMPORTANCE_LOW,
        ).apply {
            description = "Lock screen and notification controls while playing on TV or projector"
            setShowBadge(false)
            setSound(null, null)
            enableVibration(false)
            lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        }
        nm.createNotificationChannel(channel)
    }

    fun canPostMediaNotification(ctx: Context): Boolean {
        if (!NotificationManagerCompat.from(ctx).areNotificationsEnabled()) return false
        ensureChannel(ctx)
        val ch = ctx.getSystemService(NotificationManager::class.java)?.getNotificationChannel(CHANNEL_ID)
        return ch == null || ch.importance != NotificationManager.IMPORTANCE_NONE
    }

    /**
     * Suppresses TV lock screen media controls while local phone ExoPlayer playback is active
     * in [WatchPlayerScreen] so media sessions never conflict.
     */
    fun setLocalWatchActive(ctx: Context, active: Boolean) {
        localWatchActive = active
        if (active && running) {
            stopServiceOnly(ctx)
        }
    }

    fun setViewModelStreamActive(active: Boolean) {
        viewModelStreamActive = active
        _viewModelStreamActive.value = active
    }

    /**
     * Handles a discrete server-pushed FCM `kind="tv_session"` transition (play/pause/item/stop)
     * so [TvMediaControlService] updates or tears down its `MediaSession` while the screen is off
     * without running any periodic polling or acquiring periodic WakeLocks.
     */
    fun onFcmTransition(ctx: Context, data: Map<String, String>) {
        val transition = TvSessionFcmTransition.fromFcmData(data) ?: return
        if (localWatchActive) {
            if (running) stopServiceOnly(ctx)
            return
        }
        transition.sessionId?.let { targetSessionId = it }
        transition.deviceName?.let { targetDeviceName = it }

        if (transition.state == "stopped") {
            clearDismissed()
            if (running) {
                _fcmTransitions.tryEmit(transition)
                stopServiceOnly(ctx)
            }
            return
        }

        if (transition.state == "playing" || transition.state == "paused") {
            val itemKey = transition.itemId ?: transition.title
            val dismissed = dismissedItemKey
            if (dismissed != null && itemKey != null && dismissed == itemKey) {
                return
            }
            if (dismissed != null && itemKey != null && dismissed != itemKey) {
                dismissedItemKey = null
            }
            _fcmTransitions.tryEmit(transition)
            if (!running) {
                startServiceInternal(
                    ctx = ctx,
                    awaitingStart = false,
                    sessionId = transition.sessionId ?: targetSessionId,
                    deviceName = transition.deviceName ?: targetDeviceName,
                )
            }
        }
    }

    /**
     * Called immediately when "Play on TV" or phone-to-TV handoff succeeds while the app is
     * still in the foreground, starting [TvMediaControlService] with a brief startup grace
     * window so lock screen controls appear even if the user locks their phone immediately.
     */
    fun onPlaybackStarted(
        ctx: Context,
        sessionId: String? = null,
        deviceName: String? = null,
    ) {
        dismissedItemKey = null
        // Clear any stale idle snapshot from an earlier finished session before starting service
        if (!TvMediaControlHelpers.isActivePlaybackSession(_viewModelPushes.value?.session)) {
            _viewModelPushes.value = null
        }
        if (localWatchActive) return
        val cleanSid = sessionId?.trim()?.takeIf { it.isNotEmpty() }
        val cleanName = deviceName?.trim()?.takeIf { it.isNotEmpty() }
        if (cleanSid != null) targetSessionId = cleanSid
        if (cleanName != null) targetDeviceName = cleanName
        startServiceInternal(
            ctx = ctx,
            awaitingStart = true,
            sessionId = targetSessionId,
            deviceName = targetDeviceName,
        )
    }

    /**
     * Called by [TvRemoteViewModel] whenever a fresh TV session snapshot arrives via SSE/REST
     * or after an optimistic in-app transport action (play/pause/seek/stop).
     */
    fun syncFromViewModel(
        ctx: Context,
        session: TvSessionResponse,
        selectedSessionId: String?,
        selectedDeviceName: String?,
    ) {
        val nowElapsed = SystemClock.elapsedRealtime()
        lastViewModelPushElapsedMs = nowElapsed

        val effSid = session.sessionId?.trim()?.takeIf { it.isNotEmpty() }
            ?: selectedSessionId?.trim()?.takeIf { it.isNotEmpty() }
        val effName = session.deviceName.trim().takeIf { it.isNotEmpty() }
            ?: selectedDeviceName?.trim()?.takeIf { it.isNotEmpty() }
        if (effSid != null) targetSessionId = effSid
        if (effName != null) targetDeviceName = effName

        if (localWatchActive) {
            if (running) stopServiceOnly(ctx)
            return
        }

        val active = TvMediaControlHelpers.isActivePlaybackSession(session)
        if (active) {
            val key = TvMediaControlHelpers.sessionDismissalKey(session)
            val dismissed = dismissedItemKey
            if (dismissed != null && dismissed == key) {
                return
            }
            if (dismissed != null && key != null && dismissed != key) {
                dismissedItemKey = null
            }
            _viewModelPushes.value = TvMediaViewModelPush(
                seq = pushSeq.incrementAndGet(),
                session = session,
                selectedSessionId = effSid,
                selectedDeviceName = effName,
                elapsedRealtimeMs = nowElapsed,
            )
            if (!running) {
                startServiceInternal(
                    ctx = ctx,
                    awaitingStart = false,
                    sessionId = effSid,
                    deviceName = effName,
                )
            }
        } else {
            dismissedItemKey = null
            _viewModelPushes.value = TvMediaViewModelPush(
                seq = pushSeq.incrementAndGet(),
                session = session,
                selectedSessionId = effSid,
                selectedDeviceName = effName,
                elapsedRealtimeMs = nowElapsed,
            )
        }
    }

    fun stopServiceOnly(ctx: Context) {
        if (!running) return
        runCatching {
            ctx.startService(
                Intent(ctx.applicationContext, TvMediaControlService::class.java)
                    .setAction(ACTION_STOP_SERVICE),
            )
        }
    }

    internal fun markDismissed(session: TvSessionResponse?) {
        dismissedItemKey = TvMediaControlHelpers.sessionDismissalKey(session)
    }

    internal fun clearDismissed() {
        dismissedItemKey = null
    }

    internal fun emitServiceSession(session: TvSessionResponse) {
        _serviceSessionUpdates.tryEmit(session)
    }

    internal fun isViewModelStreamFresh(nowElapsedMs: Long): Boolean {
        return viewModelStreamActive &&
            (nowElapsedMs - lastViewModelPushElapsedMs) < TvMediaControlHelpers.VIEWMODEL_SSE_FRESH_MS
    }

    private fun startServiceInternal(
        ctx: Context,
        awaitingStart: Boolean,
        sessionId: String?,
        deviceName: String?,
    ): Boolean {
        val appCtx = ctx.applicationContext
        if (!canPostMediaNotification(appCtx)) return false
        val intent = Intent(appCtx, TvMediaControlService::class.java).apply {
            action = ACTION_START
            putExtra(EXTRA_AWAITING_START, awaitingStart)
            if (!sessionId.isNullOrBlank()) putExtra(EXTRA_SESSION_ID, sessionId)
            if (!deviceName.isNullOrBlank()) putExtra(EXTRA_DEVICE_NAME, deviceName)
        }
        return try {
            ContextCompat.startForegroundService(appCtx, intent)
            true
        } catch (e: Exception) {
            Log.i(TAG, "startForegroundService refused: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }
}

/**
 * Native Android `mediaPlayback` foreground service backing a framework [MediaSession] and
 * [Notification.MediaStyle] card so Ayush gets Spotify / Cast-style lock screen and notification
 * shade controls (artwork, live scrubber, play/pause, ±10s seek, dynamic Skip Intro, stop)
 * whenever playback is active on the TV / Lumio Arc 7 projector.
 */
class TvMediaControlService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private var mediaSession: MediaSession? = null
    private var currentSession: TvSessionResponse? = null
    private var positionBaseMs: Long = 0L
    private var positionBaseElapsedMs: Long = 0L
    private var seekLockUntilMs: Long = 0L
    private var awaitingStartUntilMs: Long = 0L
    private var lastOkElapsedMs: Long = 0L
    private var consecutiveErrors: Int = 0
    private var targetSessionId: String? = null
    private var targetDeviceName: String? = null

    private var cachedArtKey: String? = null
    private var cachedArtBitmap: Bitmap? = null
    private var lastPostedNotificationKey: String? = null
    private var lastBuiltNotification: Notification? = null
    private var lastScreenOffElapsedMs: Long = 0L
    private var screenReceiverRegistered: Boolean = false
    private var isForegrounded: Boolean = false
    private var stopped: Boolean = false
    private var lastStartId: Int = 0
    private var pollInFlight: Boolean = false
    private var pollPending: Boolean = false
    private var pollPendingWakeLock: Boolean = false

    private var vmCollectJob: Job? = null
    private var fcmCollectJob: Job? = null
    private var streamCoordinatorJob: Job? = null
    private var sseStreamJob: Job? = null
    private var awaitingTimeoutJob: Job? = null
    private var resyncJob: Job? = null
    private var artLoadJob: Job? = null
    private var segmentRefreshJob: Job? = null
    private var commandChannel: Channel<PendingMediaCommand>? = null
    private var commandWorkerJob: Job? = null
    private val screenInteractive = MutableStateFlow(true)
    private var sseConnected: Boolean = false

    private data class OptimisticRollbackSnapshot(
        val session: TvSessionResponse,
        val positionBaseMs: Long,
        val positionBaseElapsedMs: Long,
        val seekLockUntilMs: Long,
    )

    private data class PendingMediaCommand(
        val request: TvCommandRequest,
        val resyncDelayMs: Long,
        val rollbackSnapshot: OptimisticRollbackSnapshot?,
        val onSuccess: ((TvCommandResponse) -> Unit)? = null,
    )

    private val repository: TvRemoteRepository?
        get() = (application as? WatchHostApplication)?.tvRemoteRepository

    private val screenReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            if (stopped) return
            when (intent.action) {
                Intent.ACTION_SCREEN_OFF -> {
                    lastScreenOffElapsedMs = SystemClock.elapsedRealtime()
                    screenInteractive.value = false
                    // Stop SSE and scheduled segment wakeups while screen is off;
                    // Android MediaSession interpolates progress locally and server pushes
                    // discrete FCM tv_session transitions for play/pause/item/stop changes.
                    sseStreamJob?.cancel()
                    sseStreamJob = null
                    sseConnected = false
                    segmentRefreshJob?.cancel()
                    segmentRefreshJob = null
                    resyncJob?.cancel()
                    resyncJob = null
                }
                Intent.ACTION_SCREEN_ON -> {
                    val nowElapsed = SystemClock.elapsedRealtime()
                    if (TvMediaControlHelpers.shouldEvictIdleConnectionsOnScreenOn(
                            lastScreenOffElapsedMs = lastScreenOffElapsedMs,
                            nowElapsedMs = nowElapsed,
                        )
                    ) {
                        repository?.evictIdleConnections()
                    }
                    lastScreenOffElapsedMs = 0L
                    screenInteractive.value = true
                    if (currentSession != null) {
                        scheduleNextSegmentBoundaryRefresh()
                    }
                }
            }
        }
    }

    private val mediaSessionCallback = object : MediaSession.Callback() {
        override fun onPlay() {
            dispatchPlayPause(wantPaused = false)
        }

        override fun onPause() {
            dispatchPlayPause(wantPaused = true)
        }

        override fun onSeekTo(pos: Long) {
            dispatchSeekTo(pos)
        }

        override fun onRewind() {
            dispatchSeekRelative(
                deltaSeconds = TvMediaControlHelpers.REWIND_STEP_SECONDS,
                deltaMs = TvMediaControlHelpers.REWIND_STEP_MS,
            )
        }

        override fun onFastForward() {
            dispatchSeekRelative(
                deltaSeconds = TvMediaControlHelpers.FORWARD_STEP_SECONDS,
                deltaMs = TvMediaControlHelpers.FORWARD_STEP_MS,
            )
        }

        override fun onStop() {
            dispatchStopPlayback()
        }

        override fun onCustomAction(action: String, extras: Bundle?) {
            when (action) {
                CUSTOM_ACTION_REWIND_10 -> dispatchSeekRelative(
                    deltaSeconds = TvMediaControlHelpers.REWIND_STEP_SECONDS,
                    deltaMs = TvMediaControlHelpers.REWIND_STEP_MS,
                )
                CUSTOM_ACTION_FORWARD_10 -> dispatchSeekRelative(
                    deltaSeconds = TvMediaControlHelpers.FORWARD_STEP_SECONDS,
                    deltaMs = TvMediaControlHelpers.FORWARD_STEP_MS,
                )
                CUSTOM_ACTION_SKIP_SEGMENT -> dispatchSkipActiveSegment()
                CUSTOM_ACTION_STOP -> dispatchStopPlayback()
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        TvMediaControlController.ensureChannel(this)
        lastOkElapsedMs = SystemClock.elapsedRealtime()
        targetSessionId = TvMediaControlController.targetSessionId
        targetDeviceName = TvMediaControlController.targetDeviceName
        screenInteractive.value = getSystemService(PowerManager::class.java)?.isInteractive ?: true

        ensureMediaSession()

        runCatching {
            val screenFilter = IntentFilter().apply {
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
            }
            ContextCompat.registerReceiver(
                this,
                screenReceiver,
                screenFilter,
                ContextCompat.RECEIVER_NOT_EXPORTED,
            )
            screenReceiverRegistered = true
        }
    }

    private fun ensureMediaSession() {
        if (mediaSession != null) return
        mediaSession = MediaSession(this, MEDIA_SESSION_TAG).apply {
            setSessionActivity(openTvRemoteIntent())
            setCallback(mediaSessionCallback, Handler(Looper.getMainLooper()))
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        lastStartId = startId

        val action = intent?.action
        when (action) {
            TvMediaControlController.ACTION_STOP_SERVICE -> {
                tearDownAndStop()
                return START_NOT_STICKY
            }
            TvMediaControlController.ACTION_DISMISSED -> {
                TvMediaControlController.markDismissed(currentSession)
                tearDownAndStop()
                return START_NOT_STICKY
            }
            TvMediaControlController.ACTION_PLAY_PAUSE,
            TvMediaControlController.ACTION_REWIND_10,
            TvMediaControlController.ACTION_FORWARD_10,
            TvMediaControlController.ACTION_SKIP_SEGMENT,
            TvMediaControlController.ACTION_STOP_PLAYBACK,
            -> {
                stopped = false
                ensureMediaSession()
                // PendingIntent.getForegroundService requires ensuring foreground state on every start.
                val fgNotification = lastBuiltNotification ?: syncSessionAndBuildInitialNotification()
                if (!promoteToForeground(fgNotification)) {
                    if (action == TvMediaControlController.ACTION_STOP_PLAYBACK) {
                        dispatchStopPlayback()
                    } else {
                        tearDownAndStop()
                    }
                    return START_NOT_STICKY
                }
                TvMediaControlController.running = true
                if (vmCollectJob?.isActive != true) {
                    startCollectingViewModelPushes(
                        initialSkipSeq = TvMediaControlController.viewModelPushes.value?.seq ?: -1L,
                    )
                }
                if (fcmCollectJob?.isActive != true) {
                    startCollectingFcmTransitions()
                }
                ensureStreamCoordinatorRunning()

                when (action) {
                    TvMediaControlController.ACTION_PLAY_PAUSE -> {
                        val wantPaused = currentSession?.let { !it.isPaused }
                        dispatchPlayPause(wantPaused = wantPaused)
                    }
                    TvMediaControlController.ACTION_REWIND_10 -> {
                        dispatchSeekRelative(
                            deltaSeconds = TvMediaControlHelpers.REWIND_STEP_SECONDS,
                            deltaMs = TvMediaControlHelpers.REWIND_STEP_MS,
                        )
                    }
                    TvMediaControlController.ACTION_FORWARD_10 -> {
                        dispatchSeekRelative(
                            deltaSeconds = TvMediaControlHelpers.FORWARD_STEP_SECONDS,
                            deltaMs = TvMediaControlHelpers.FORWARD_STEP_MS,
                        )
                    }
                    TvMediaControlController.ACTION_SKIP_SEGMENT -> {
                        dispatchSkipActiveSegment()
                    }
                    TvMediaControlController.ACTION_STOP_PLAYBACK -> {
                        dispatchStopPlayback()
                    }
                }
                return START_NOT_STICKY
            }
        }

        // Handle rapid stop-then-restart before onDestroy() runs
        stopped = false
        ensureMediaSession()

        val nowElapsed = SystemClock.elapsedRealtime()
        intent?.getStringExtra(TvMediaControlController.EXTRA_SESSION_ID)
            ?.takeIf { it.isNotBlank() }
            ?.let { targetSessionId = it }
        intent?.getStringExtra(TvMediaControlController.EXTRA_DEVICE_NAME)
            ?.takeIf { it.isNotBlank() }
            ?.let { targetDeviceName = it }

        val awaitingStart = intent?.getBooleanExtra(TvMediaControlController.EXTRA_AWAITING_START, false) == true
        if (awaitingStart) {
            awaitingStartUntilMs = nowElapsed + TvMediaControlHelpers.AWAITING_START_GRACE_MS
        }

        // Seed immediately from latest ViewModel snapshot if already available
        val seed = TvMediaControlController.viewModelPushes.value
        val seededSeq = if (seed != null && TvMediaControlHelpers.isActivePlaybackSession(seed.session)) {
            if (currentSession == null) {
                applySessionInternal(seed.session, snapshotElapsedMs = seed.elapsedRealtimeMs)
            }
            seed.seq
        } else {
            // Skip any stale pre-start idle push so onPlaybackStarted grace window isn't aborted
            seed?.seq ?: -1L
        }

        // Publish initial PlaybackState & MediaMetadata BEFORE promoting to foreground (Android 13–15 UMO rule)
        val initialNotification = syncSessionAndBuildInitialNotification()
        if (!promoteToForeground(initialNotification)) {
            tearDownAndStop()
            return START_NOT_STICKY
        }

        TvMediaControlController.running = true
        lastOkElapsedMs = nowElapsed

        if (TvMediaControlController.localWatchActive) {
            tearDownAndStop()
            return START_NOT_STICKY
        }

        if (vmCollectJob?.isActive != true) {
            startCollectingViewModelPushes(initialSkipSeq = seededSeq)
        }
        if (fcmCollectJob?.isActive != true) {
            startCollectingFcmTransitions()
        }

        // Coordinate event-driven SSE stream (only while screen is on and ViewModel SSE isn't active)
        ensureStreamCoordinatorRunning()
        if (awaitingStart) {
            scheduleAwaitingStartTimeout()
        }
        if ((awaitingStart || currentSession == null) && !screenInteractive.value) {
            // One-shot initial fetch only when started with screen already off and no snapshot yet.
            triggerImmediatePoll(acquireWakeLock = false)
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stopped = true
        TvMediaControlController.running = false
        if (screenReceiverRegistered) {
            runCatching { unregisterReceiver(screenReceiver) }
            screenReceiverRegistered = false
        }
        vmCollectJob?.cancel()
        fcmCollectJob?.cancel()
        streamCoordinatorJob?.cancel()
        sseStreamJob?.cancel()
        awaitingTimeoutJob?.cancel()
        resyncJob?.cancel()
        artLoadJob?.cancel()
        segmentRefreshJob?.cancel()
        commandWorkerJob?.cancel()
        commandChannel?.close()
        commandChannel = null
        commandWorkerJob = null
        serviceScope.cancel()
        releaseMediaSession()
        cachedArtBitmap = null
        cachedArtKey = null
        lastBuiltNotification = null
        super.onDestroy()
    }

    private fun promoteToForeground(notification: Notification): Boolean {
        return try {
            ServiceCompat.startForeground(
                this,
                TvMediaControlController.ID_TV_MEDIA,
                notification,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PLAYBACK
                } else {
                    0
                },
            )
            isForegrounded = true
            true
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed: ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    private fun startCollectingViewModelPushes(initialSkipSeq: Long = -1L) {
        vmCollectJob?.cancel()
        var lastSeq = initialSkipSeq
        vmCollectJob = serviceScope.launch {
            TvMediaControlController.viewModelPushes.collect { push ->
                if (stopped || push == null || push.seq == lastSeq) return@collect
                lastSeq = push.seq
                if (TvMediaControlController.localWatchActive) {
                    tearDownAndStop()
                    return@collect
                }
                if (!push.selectedSessionId.isNullOrBlank()) targetSessionId = push.selectedSessionId
                if (!push.selectedDeviceName.isNullOrBlank()) targetDeviceName = push.selectedDeviceName

                val nowElapsed = SystemClock.elapsedRealtime()
                lastOkElapsedMs = nowElapsed
                consecutiveErrors = 0

                if (TvMediaControlHelpers.isActivePlaybackSession(push.session)) {
                    awaitingStartUntilMs = 0L
                    applySessionInternal(
                        session = push.session,
                        snapshotElapsedMs = push.elapsedRealtimeMs,
                    )
                } else if (nowElapsed >= awaitingStartUntilMs) {
                    tearDownAndStop()
                }
            }
        }
    }

    private fun startCollectingFcmTransitions() {
        fcmCollectJob?.cancel()
        fcmCollectJob = serviceScope.launch {
            TvMediaControlController.fcmTransitions.collect { tx ->
                if (stopped) return@collect
                if (TvMediaControlController.localWatchActive) {
                    tearDownAndStop()
                    return@collect
                }
                applyFcmTransition(tx)
            }
        }
    }

    private fun applyFcmTransition(tx: TvSessionFcmTransition) {
        val nowElapsed = SystemClock.elapsedRealtime()
        lastOkElapsedMs = nowElapsed
        consecutiveErrors = 0

        if (tx.state == "stopped") {
            TvMediaControlController.clearDismissed()
            tearDownAndStop()
            return
        }

        val isPaused = tx.state == "paused"
        val cur = currentSession
        val sameItem = cur != null && (tx.itemId == null || cur.nowPlaying?.itemId == tx.itemId)
        val posMs = tx.positionMs?.coerceAtLeast(0L)
        val durMs = tx.durationMs?.coerceAtLeast(0L)

        val updated: TvSessionResponse = if (sameItem && cur != null) {
            val effPosMs = posMs ?: currentInterpolatedPositionMs(nowElapsed)
            val effDurSec = if (durMs != null && durMs > 0L) durMs / 1_000.0 else cur.durationSeconds
            val effRunTicks = if (durMs != null && durMs > 0L) WatchPlayerHelpers.msToTicks(durMs) else cur.runTimeTicks
            cur.copy(
                connected = true,
                sessionId = tx.sessionId ?: cur.sessionId,
                deviceName = tx.deviceName ?: cur.deviceName,
                isPlaying = true,
                isPaused = isPaused,
                playbackRate = tx.playbackRate ?: cur.playbackRate,
                positionSeconds = effPosMs / 1_000.0,
                positionTicks = WatchPlayerHelpers.msToTicks(effPosMs),
                durationSeconds = effDurSec,
                runTimeTicks = effRunTicks,
            )
        } else {
            val effPosMs = posMs ?: 0L
            val effDurMs = durMs ?: 0L
            val itemId = tx.itemId.orEmpty()
            val isEpisode = !tx.seriesName.isNullOrBlank()
            val nowPlaying = TvNowPlaying(
                itemId = itemId,
                name = tx.title ?: "Now playing",
                type = if (isEpisode) "Episode" else "Movie",
                seriesName = tx.seriesName,
                posterUrl = if (itemId.isNotBlank()) "/pc/api/jellyfin/image/$itemId/Primary" else null,
                backdropUrl = if (itemId.isNotBlank()) "/pc/api/jellyfin/image/$itemId/Backdrop" else null,
            )
            TvSessionResponse(
                connected = true,
                sessionId = tx.sessionId ?: targetSessionId,
                deviceName = tx.deviceName ?: targetDeviceName ?: "TV",
                isPlaying = true,
                isPaused = isPaused,
                canSeek = effDurMs > 0L,
                playbackRate = tx.playbackRate ?: 1.0f,
                positionSeconds = effPosMs / 1_000.0,
                positionTicks = WatchPlayerHelpers.msToTicks(effPosMs),
                durationSeconds = effDurMs / 1_000.0,
                runTimeTicks = if (effDurMs > 0L) WatchPlayerHelpers.msToTicks(effDurMs) else 0L,
                nowPlaying = nowPlaying,
            )
        }

        awaitingStartUntilMs = 0L
        TvMediaControlController.emitServiceSession(updated)
        applySessionInternal(session = updated, snapshotElapsedMs = nowElapsed)
    }

    private fun scheduleAwaitingStartTimeout() {
        awaitingTimeoutJob?.cancel()
        val delayMs = (awaitingStartUntilMs - SystemClock.elapsedRealtime()).coerceAtLeast(1_000L)
        awaitingTimeoutJob = serviceScope.launch {
            delay(delayMs)
            if (!stopped && !TvMediaControlHelpers.isActivePlaybackSession(currentSession)) {
                TvMediaControlController.clearDismissed()
                tearDownAndStop()
            }
        }
    }

    private fun ensureStreamCoordinatorRunning() {
        if (streamCoordinatorJob?.isActive == true) return
        streamCoordinatorJob = serviceScope.launch {
            combine(
                screenInteractive,
                TvMediaControlController.viewModelStreamActiveFlow,
            ) { interactive, vmActive ->
                interactive && !vmActive
            }.distinctUntilChanged().collect { shouldRunServiceSse ->
                if (stopped) return@collect
                if (shouldRunServiceSse) {
                    startServiceSseStream()
                } else {
                    sseStreamJob?.cancel()
                    sseStreamJob = null
                    sseConnected = false
                }
            }
        }
    }

    private fun startServiceSseStream() {
        if (stopped || sseStreamJob?.isActive == true) return
        val repo = repository ?: return
        sseStreamJob = serviceScope.launch {
            repo.streamSession(
                sessionId = targetSessionId?.takeIf { it.isNotBlank() },
                deviceName = targetDeviceName?.takeIf { it.isNotBlank() },
            ).catch {
                sseConnected = false
            }.collect { msg ->
                if (stopped) return@collect
                if (TvMediaControlController.localWatchActive) {
                    tearDownAndStop()
                    return@collect
                }
                val nowElapsed = SystemClock.elapsedRealtime()
                when (msg) {
                    is TvStreamMessage.Connected -> {
                        sseConnected = true
                        consecutiveErrors = 0
                        lastOkElapsedMs = nowElapsed
                    }
                    is TvStreamMessage.SessionUpdate -> {
                        sseConnected = true
                        consecutiveErrors = 0
                        lastOkElapsedMs = nowElapsed
                        val session = msg.event.session
                        TvMediaControlController.emitServiceSession(session)
                        if (TvMediaControlHelpers.isActivePlaybackSession(session)) {
                            awaitingStartUntilMs = 0L
                            awaitingTimeoutJob?.cancel()
                            awaitingTimeoutJob = null
                            applySessionInternal(session = session, snapshotElapsedMs = nowElapsed)
                        } else if (nowElapsed >= awaitingStartUntilMs) {
                            TvMediaControlController.clearDismissed()
                            tearDownAndStop()
                        }
                    }
                    is TvStreamMessage.ProjectorRemoteUpdate -> Unit
                    is TvStreamMessage.ServerError,
                    is TvStreamMessage.Reconnecting,
                    -> {
                        sseConnected = false
                        consecutiveErrors++
                        if (nowElapsed - lastOkElapsedMs > TvMediaControlHelpers.UNREACHABLE_TIMEOUT_MS) {
                            tearDownAndStop()
                        }
                    }
                }
            }
        }
    }

    private fun triggerImmediatePoll(acquireWakeLock: Boolean = false) {
        if (stopped) return
        resyncJob?.cancel()
        resyncJob = null
        requestPoll(acquireWakeLock = acquireWakeLock)
    }

    private fun schedulePostCommandResync(delayMs: Long = TvMediaControlHelpers.POST_COMMAND_RESYNC_MS) {
        if (stopped) return
        resyncJob?.cancel()
        resyncJob = serviceScope.launch {
            delay(delayMs)
            if (!stopped) {
                requestPoll(acquireWakeLock = true)
            }
        }
    }

    private fun requestPoll(acquireWakeLock: Boolean) {
        if (stopped) return
        if (pollInFlight) {
            pollPending = true
            if (acquireWakeLock) pollPendingWakeLock = true
            return
        }
        serviceScope.launch {
            runPollDrain(initialWakeLock = acquireWakeLock)
        }
    }

    private suspend fun runPollDrain(initialWakeLock: Boolean) {
        if (pollInFlight || stopped) return
        pollInFlight = true
        var useWakeLock = initialWakeLock
        try {
            while (!stopped) {
                pollPending = false
                pollPendingWakeLock = false
                pollSessionOnce(acquireWakeLock = useWakeLock)
                if (!pollPending || stopped) break
                useWakeLock = pollPendingWakeLock
            }
        } finally {
            pollInFlight = false
        }
    }

    private suspend fun pollSessionOnce(acquireWakeLock: Boolean = false): Boolean {
        if (stopped) return false
        if (TvMediaControlController.localWatchActive) {
            tearDownAndStop()
            return false
        }
        val repo = repository ?: return false
        val sid = targetSessionId?.takeIf { it.isNotBlank() }
        val dev = targetDeviceName?.takeIf { it.isNotBlank() }

        val result = if (acquireWakeLock) {
            withPartialWakeLock(applicationContext, "Sync") {
                withContext(Dispatchers.IO) {
                    repo.getSession(
                        sessionId = sid,
                        deviceName = dev,
                        fastTailscaleFailover = true,
                        timeoutMs = TvMediaControlHelpers.BACKGROUND_POLL_TIMEOUT_MS,
                    )
                }
            }
        } else {
            withContext(Dispatchers.IO) {
                repo.getSession(
                    sessionId = sid,
                    deviceName = dev,
                    fastTailscaleFailover = true,
                    timeoutMs = TvMediaControlHelpers.BACKGROUND_POLL_TIMEOUT_MS,
                )
            }
        }
        if (stopped) return false

        val nowElapsed = SystemClock.elapsedRealtime()
        return when (result) {
            is ApiResult.Success -> {
                consecutiveErrors = 0
                lastOkElapsedMs = nowElapsed
                val session = result.data
                TvMediaControlController.emitServiceSession(session)

                if (TvMediaControlHelpers.isActivePlaybackSession(session)) {
                    awaitingStartUntilMs = 0L
                    applySessionInternal(session = session, snapshotElapsedMs = nowElapsed)
                } else if (nowElapsed >= awaitingStartUntilMs) {
                    TvMediaControlController.clearDismissed()
                    tearDownAndStop()
                }
                true
            }
            is ApiResult.Error -> {
                consecutiveErrors++
                if (nowElapsed - lastOkElapsedMs > TvMediaControlHelpers.UNREACHABLE_TIMEOUT_MS) {
                    tearDownAndStop()
                }
                false
            }
        }
    }

    private fun applySessionInternal(
        session: TvSessionResponse,
        snapshotElapsedMs: Long,
    ) {
        val prevItemId = currentSession?.nowPlaying?.itemId
        val nextItemId = session.nowPlaying?.itemId
        val itemChanged = prevItemId != nextItemId
        val nowElapsed = SystemClock.elapsedRealtime()

        if (!session.sessionId.isNullOrBlank()) targetSessionId = session.sessionId
        if (session.deviceName.isNotBlank()) targetDeviceName = session.deviceName

        val durationMs = TvMediaControlHelpers.resolveDurationMs(session)
        val keepLockedPos = !itemChanged && nowElapsed < seekLockUntilMs
        val effectivePosMs = if (keepLockedPos) {
            currentInterpolatedPositionMs(nowElapsed)
        } else {
            TvMediaControlHelpers.resolvePositionMs(session, durationMs)
        }

        currentSession = session
        positionBaseMs = effectivePosMs
        positionBaseElapsedMs = if (keepLockedPos) nowElapsed else snapshotElapsedMs

        if (itemChanged) {
            cachedArtKey = null
            cachedArtBitmap = null
            artLoadJob?.cancel()
            artLoadJob = null
        }

        val display = TvMediaControlHelpers.buildMetadataDisplay(session, positionOverrideMs = effectivePosMs)
        maybeLoadArtwork(display)

        if (isForegrounded) {
            refreshMediaSessionAndNotification()
        }
        scheduleNextSegmentBoundaryRefresh()
    }

    private fun currentInterpolatedPositionMs(nowElapsedMs: Long = SystemClock.elapsedRealtime()): Long {
        val session = currentSession ?: return 0L
        return TvMediaControlHelpers.computeInterpolatedPositionMs(
            basePositionMs = positionBaseMs,
            baseElapsedRealtimeMs = positionBaseElapsedMs,
            nowElapsedRealtimeMs = nowElapsedMs,
            isPaused = session.isPaused,
            playbackSpeed = TvMediaControlHelpers.resolvePlaybackSpeed(session),
            durationMs = TvMediaControlHelpers.resolveDurationMs(session),
        )
    }

    private fun dispatchPlayPause(wantPaused: Boolean?) {
        val cur = currentSession
        if (!TvMediaControlHelpers.canDispatchCommand(cur, targetSessionId, targetDeviceName)) return

        val command = TvMediaControlHelpers.resolvePlayPauseCommand(cur, wantPaused)
        val rollback = cur?.let {
            OptimisticRollbackSnapshot(
                session = it,
                positionBaseMs = positionBaseMs,
                positionBaseElapsedMs = positionBaseElapsedMs,
                seekLockUntilMs = seekLockUntilMs,
            )
        }

        if (cur != null) {
            val nextPaused = when (command) {
                "Pause" -> true
                "Unpause" -> false
                else -> !cur.isPaused
            }
            val nowElapsed = SystemClock.elapsedRealtime()
            val currentPosMs = currentInterpolatedPositionMs(nowElapsed)
            val optimistic = cur.copy(
                isPaused = nextPaused,
                positionSeconds = currentPosMs / 1_000.0,
                positionTicks = WatchPlayerHelpers.msToTicks(currentPosMs),
            )
            currentSession = optimistic
            positionBaseMs = currentPosMs
            positionBaseElapsedMs = nowElapsed
            refreshMediaSessionAndNotification()
            scheduleNextSegmentBoundaryRefresh()
            TvMediaControlController.emitServiceSession(optimistic)
        }

        sendRemoteCommand(
            request = TvCommandRequest(
                sessionId = cur?.sessionId ?: targetSessionId,
                deviceName = cur?.deviceName?.takeIf { it.isNotBlank() } ?: targetDeviceName,
                command = command,
            ),
            resyncDelayMs = TvMediaControlHelpers.POST_COMMAND_RESYNC_MS,
            rollbackSnapshot = rollback,
        )
    }

    private fun dispatchSeekTo(targetPositionMs: Long) {
        val cur = currentSession
        if (!TvMediaControlHelpers.canDispatchCommand(cur, targetSessionId, targetDeviceName)) return

        val durationMs = cur?.let { TvMediaControlHelpers.resolveDurationMs(it) } ?: -1L
        val clampedMs = TvMediaControlHelpers.clampSeekTargetMs(targetPositionMs, durationMs)
        val targetSec = clampedMs / 1_000.0
        val rollback = cur?.let {
            OptimisticRollbackSnapshot(
                session = it,
                positionBaseMs = positionBaseMs,
                positionBaseElapsedMs = positionBaseElapsedMs,
                seekLockUntilMs = seekLockUntilMs,
            )
        }

        if (cur != null) {
            val nowElapsed = SystemClock.elapsedRealtime()
            seekLockUntilMs = nowElapsed + TvMediaControlHelpers.SEEK_LOCK_MS
            val optimistic = cur.copy(
                positionSeconds = targetSec,
                positionTicks = WatchPlayerHelpers.msToTicks(clampedMs),
            )
            currentSession = optimistic
            positionBaseMs = clampedMs
            positionBaseElapsedMs = nowElapsed
            refreshMediaSessionAndNotification()
            scheduleNextSegmentBoundaryRefresh()
            TvMediaControlController.emitServiceSession(optimistic)
        }

        sendRemoteCommand(
            request = TvCommandRequest(
                sessionId = cur?.sessionId ?: targetSessionId,
                deviceName = cur?.deviceName?.takeIf { it.isNotBlank() } ?: targetDeviceName,
                command = "Seek",
                positionSeconds = targetSec,
            ),
            resyncDelayMs = 600L,
            rollbackSnapshot = rollback,
        )
    }

    private fun dispatchSeekRelative(deltaSeconds: Double, deltaMs: Long) {
        val cur = currentSession
        if (!TvMediaControlHelpers.canDispatchCommand(cur, targetSessionId, targetDeviceName)) return

        val rollback = cur?.let {
            OptimisticRollbackSnapshot(
                session = it,
                positionBaseMs = positionBaseMs,
                positionBaseElapsedMs = positionBaseElapsedMs,
                seekLockUntilMs = seekLockUntilMs,
            )
        }

        if (cur != null) {
            val nowElapsed = SystemClock.elapsedRealtime()
            val currentPosMs = currentInterpolatedPositionMs(nowElapsed)
            val durationMs = TvMediaControlHelpers.resolveDurationMs(cur)
            val targetMs = TvMediaControlHelpers.computeRelativeSeekTargetMs(
                currentPositionMs = currentPosMs,
                deltaMs = deltaMs,
                durationMs = durationMs,
            )

            seekLockUntilMs = nowElapsed + TvMediaControlHelpers.SEEK_LOCK_MS
            val optimistic = cur.copy(
                positionSeconds = targetMs / 1_000.0,
                positionTicks = WatchPlayerHelpers.msToTicks(targetMs),
            )
            currentSession = optimistic
            positionBaseMs = targetMs
            positionBaseElapsedMs = nowElapsed
            refreshMediaSessionAndNotification()
            scheduleNextSegmentBoundaryRefresh()
            TvMediaControlController.emitServiceSession(optimistic)
        }

        sendRemoteCommand(
            request = TvCommandRequest(
                sessionId = cur?.sessionId ?: targetSessionId,
                deviceName = cur?.deviceName?.takeIf { it.isNotBlank() } ?: targetDeviceName,
                command = "SeekRelative",
                deltaSeconds = deltaSeconds,
            ),
            resyncDelayMs = 600L,
            rollbackSnapshot = rollback,
            onSuccess = { resp ->
                val serverSec = resp.positionSeconds ?: return@sendRemoteCommand
                val active = currentSession ?: cur ?: return@sendRemoteCommand
                val serverMs = TvMediaControlHelpers.clampSeekTargetMs(
                    (serverSec * 1_000.0).toLong(),
                    TvMediaControlHelpers.resolveDurationMs(active),
                )
                val updatedElapsed = SystemClock.elapsedRealtime()
                positionBaseMs = serverMs
                positionBaseElapsedMs = updatedElapsed
                currentSession = active.copy(
                    positionSeconds = serverSec,
                    positionTicks = WatchPlayerHelpers.msToTicks(serverMs),
                )
                refreshMediaSessionAndNotification()
                currentSession?.let { TvMediaControlController.emitServiceSession(it) }
            },
        )
    }

    private fun dispatchSkipActiveSegment() {
        val cur = currentSession
        if (cur == null) {
            if (TvMediaControlHelpers.canDispatchCommand(null, targetSessionId, targetDeviceName)) {
                triggerImmediatePoll(acquireWakeLock = true)
            }
            return
        }
        val activeSeg = TvMediaControlHelpers.resolveActiveSegment(cur, currentInterpolatedPositionMs()) ?: return
        dispatchSeekTo(activeSeg.endMs)
    }

    private fun dispatchStopPlayback() {
        val cur = currentSession
        val sid = cur?.sessionId ?: targetSessionId
        val dev = cur?.deviceName?.takeIf { it.isNotBlank() } ?: targetDeviceName
        val repo = repository
        val appCtx = applicationContext
        val appScope = (application as? WatchHostApplication)?.appScope

        if (cur != null) {
            TvMediaControlController.emitServiceSession(
                cur.copy(
                    isPlaying = false,
                    isPaused = false,
                    positionTicks = 0L,
                    positionSeconds = 0.0,
                    nowPlaying = null,
                ),
            )
        }
        TvMediaControlController.clearDismissed()

        // Send Stop on application scope with a short partial wake lock and evict+retry
        // so tearing down this service or screen-off Doze never aborts the HTTP call.
        if (repo != null && appScope != null && TvMediaControlHelpers.canDispatchCommand(cur, sid, dev)) {
            val stopReq = TvCommandRequest(
                sessionId = sid,
                deviceName = dev,
                command = "Stop",
            )
            appScope.launch(Dispatchers.IO) {
                withPartialWakeLock(appCtx, "Stop") {
                    TvMediaControlHelpers.executeCommandWithRetry(
                        evictConnections = { repo.evictIdleConnections() },
                    ) { attemptIdx ->
                        repo.sendCommand(
                            request = stopReq,
                            fastTailscaleFailover = attemptIdx == 0,
                            retryOnTransportError = false,
                            timeoutMs = TvMediaControlHelpers.BACKGROUND_COMMAND_TIMEOUT_MS,
                        )
                    }
                }
            }
        }
        tearDownAndStop()
    }

    private fun ensureCommandWorkerRunning(): Channel<PendingMediaCommand> {
        val existing = commandChannel
        if (existing != null && commandWorkerJob?.isActive == true) {
            return existing
        }
        val ch = Channel<PendingMediaCommand>(Channel.UNLIMITED)
        commandChannel = ch
        commandWorkerJob = serviceScope.launch {
            for (cmd in ch) {
                if (stopped) break
                executePendingCommand(cmd)
            }
        }
        return ch
    }

    private fun sendRemoteCommand(
        request: TvCommandRequest,
        resyncDelayMs: Long,
        rollbackSnapshot: OptimisticRollbackSnapshot? = null,
        onSuccess: ((TvCommandResponse) -> Unit)? = null,
    ) {
        if (stopped || repository == null) return
        // Enqueue sequentially instead of cancelling any in-flight command so OkHttp/Tailscale
        // never sees mid-flight `context canceled` / BrokenPipeError races.
        ensureCommandWorkerRunning().trySend(
            PendingMediaCommand(
                request = request,
                resyncDelayMs = resyncDelayMs,
                rollbackSnapshot = rollbackSnapshot,
                onSuccess = onSuccess,
            ),
        )
    }

    private suspend fun executePendingCommand(cmd: PendingMediaCommand) {
        val repo = repository ?: return
        val res = withPartialWakeLock(applicationContext, "Cmd") {
            withContext(Dispatchers.IO) {
                TvMediaControlHelpers.executeCommandWithRetry(
                    evictConnections = { repo.evictIdleConnections() },
                ) { attemptIdx ->
                    repo.sendCommand(
                        request = cmd.request,
                        fastTailscaleFailover = attemptIdx == 0,
                        retryOnTransportError = false,
                        timeoutMs = TvMediaControlHelpers.BACKGROUND_COMMAND_TIMEOUT_MS,
                    )
                }
            }
        }
        if (stopped) return

        when (res) {
            is ApiResult.Success -> {
                consecutiveErrors = 0
                lastOkElapsedMs = SystemClock.elapsedRealtime()
                cmd.onSuccess?.invoke(res.data)
                // Only schedule a one-shot REST resync if the screen is on and no SSE stream is connected.
                if (screenInteractive.value && !sseConnected && !TvMediaControlController.viewModelStreamActive) {
                    schedulePostCommandResync(cmd.resyncDelayMs)
                }
            }
            is ApiResult.Error -> {
                Log.w(TAG, "Command ${cmd.request.command} failed (${res.statusCode}): ${res.message}")
                // Clear seek lock and re-poll immediately so optimistic UI state reconciles cleanly.
                seekLockUntilMs = 0L
                val synced = if (!pollInFlight) {
                    pollInFlight = true
                    try {
                        pollSessionOnce(acquireWakeLock = true)
                    } finally {
                        pollInFlight = false
                        if (pollPending && !stopped) {
                            val pendingWl = pollPendingWakeLock
                            pollPending = false
                            pollPendingWakeLock = false
                            requestPoll(acquireWakeLock = pendingWl)
                        }
                    }
                } else {
                    pollPending = true
                    pollPendingWakeLock = true
                    false
                }
                if (!synced && !stopped && cmd.rollbackSnapshot != null) {
                    val snap = cmd.rollbackSnapshot
                    currentSession = snap.session
                    positionBaseMs = snap.positionBaseMs
                    positionBaseElapsedMs = snap.positionBaseElapsedMs
                    seekLockUntilMs = snap.seekLockUntilMs
                    refreshMediaSessionAndNotification()
                    scheduleNextSegmentBoundaryRefresh()
                    TvMediaControlController.emitServiceSession(snap.session)
                }
            }
        }
    }

    private fun maybeLoadArtwork(display: TvMediaMetadataDisplay) {
        val repo = repository ?: return
        val resolvedUrls = display.artworkCandidates.mapNotNull { repo.resolveImageUrl(it) }.distinct()
        val artKey = resolvedUrls.joinToString("|").takeIf { it.isNotEmpty() }
        if (artKey == null || artKey == cachedArtKey) return

        cachedArtKey = artKey
        artLoadJob?.cancel()
        artLoadJob = serviceScope.launch {
            val loaded = withContext(Dispatchers.IO) {
                fetchArtworkBitmap(resolvedUrls)
            }
            if (stopped || cachedArtKey != artKey) return@launch
            if (loaded != null && !loaded.isRecycled) {
                cachedArtBitmap = loaded
                lastPostedNotificationKey = null
                refreshMediaSessionAndNotification()
            }
        }
    }

    private suspend fun fetchArtworkBitmap(urls: List<String>): Bitmap? {
        val loader = SingletonImageLoader.get(applicationContext)
        for (url in urls) {
            val bitmap = runCatching {
                val request = ImageRequest.Builder(applicationContext)
                    .data(url)
                    .size(ARTWORK_MAX_PX, ARTWORK_MAX_PX)
                    .allowHardware(false)
                    .build()
                val result = loader.execute(request)
                if (result is SuccessResult) {
                    result.image.toBitmap().takeIf { !it.isRecycled && it.width > 0 && it.height > 0 }
                } else {
                    null
                }
            }.getOrNull()
            if (bitmap != null) return bitmap
        }
        return null
    }

    private fun scheduleNextSegmentBoundaryRefresh() {
        segmentRefreshJob?.cancel()
        segmentRefreshJob = null
        if (!screenInteractive.value) return
        val session = currentSession ?: return
        val delayMs = TvMediaControlHelpers.nextSegmentBoundaryDelayMs(
            session = session,
            positionMs = currentInterpolatedPositionMs(),
            playbackSpeed = TvMediaControlHelpers.resolvePlaybackSpeed(session),
        ) ?: return

        segmentRefreshJob = serviceScope.launch {
            delay(delayMs)
            if (!stopped && isForegrounded) {
                refreshMediaSessionAndNotification()
                scheduleNextSegmentBoundaryRefresh()
            }
        }
    }

    private fun refreshMediaSessionAndNotification() {
        if (stopped) return
        val notification = syncSessionAndBuildNotification(forceNotificationBuild = false)
        if (notification != null) {
            try {
                NotificationManagerCompat.from(this)
                    .notify(TvMediaControlController.ID_TV_MEDIA, notification)
            } catch (_: SecurityException) {
            }
        }
    }

    private fun syncSessionAndBuildInitialNotification(): Notification {
        return syncSessionAndBuildNotification(forceNotificationBuild = true)
            ?: buildMediaNotification(
                display = TvMediaMetadataDisplay(
                    mediaId = "starting",
                    title = "Starting playback…",
                    subtitle = targetDeviceName?.takeIf { it.isNotBlank() } ?: "TV",
                    deviceName = targetDeviceName?.takeIf { it.isNotBlank() } ?: "TV",
                    durationMs = -1L,
                    positionMs = 0L,
                    playbackSpeed = 0.0f,
                    isPaused = false,
                    canSeek = false,
                    artworkCandidates = emptyList(),
                ),
                activeSegmentLabel = null,
                artwork = null,
            )
    }

    /**
     * Updates the framework [MediaSession]'s [MediaMetadata] and [PlaybackState], and builds a
     * fresh [Notification] when visual metadata/state changed (or when [forceNotificationBuild]
     * is true for initial `startForeground`).
     */
    private fun syncSessionAndBuildNotification(forceNotificationBuild: Boolean): Notification? {
        val ms = mediaSession
        val nowElapsed = SystemClock.elapsedRealtime()
        val session = currentSession
        val display = if (session != null) {
            TvMediaControlHelpers.buildMetadataDisplay(
                session = session,
                positionOverrideMs = currentInterpolatedPositionMs(nowElapsed),
            )
        } else {
            TvMediaMetadataDisplay(
                mediaId = "starting",
                title = "Starting playback…",
                subtitle = targetDeviceName?.takeIf { it.isNotBlank() } ?: "TV",
                deviceName = targetDeviceName?.takeIf { it.isNotBlank() } ?: "TV",
                durationMs = -1L,
                positionMs = 0L,
                playbackSpeed = 0.0f,
                isPaused = false,
                canSeek = false,
                artworkCandidates = emptyList(),
            )
        }

        val activeSegment = TvMediaControlHelpers.resolveActiveSegment(session, display.positionMs)
        val activeSegmentLabel = activeSegment?.let { WatchPlayerHelpers.segmentButtonLabel(it.type) }
        val art = cachedArtBitmap?.takeIf { !it.isRecycled }

        if (ms != null) {
            val metaBuilder = MediaMetadata.Builder()
                .putString(MediaMetadata.METADATA_KEY_MEDIA_ID, display.mediaId)
                .putString(MediaMetadata.METADATA_KEY_TITLE, display.title)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_TITLE, display.title)
                .putString(MediaMetadata.METADATA_KEY_ARTIST, display.subtitle)
                .putString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE, display.subtitle)
                .putString(MediaMetadata.METADATA_KEY_ALBUM, display.deviceName)
                .putLong(MediaMetadata.METADATA_KEY_DURATION, display.durationMs)
            if (art != null) {
                metaBuilder.putBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART, art)
                metaBuilder.putBitmap(MediaMetadata.METADATA_KEY_ART, art)
            }
            ms.setMetadata(metaBuilder.build())

            val playbackStateCode = when {
                session == null -> PlaybackState.STATE_BUFFERING
                display.isPaused -> PlaybackState.STATE_PAUSED
                else -> PlaybackState.STATE_PLAYING
            }

            var actions = PlaybackState.ACTION_PLAY or
                PlaybackState.ACTION_PAUSE or
                PlaybackState.ACTION_PLAY_PAUSE or
                PlaybackState.ACTION_STOP
            if (display.canSeek) {
                actions = actions or
                    PlaybackState.ACTION_SEEK_TO or
                    PlaybackState.ACTION_REWIND or
                    PlaybackState.ACTION_FAST_FORWARD
            }

            // Android 13–15 SystemUI derives up to 5 lockscreen/shade buttons directly from
            // PlaybackState: Slot 1 = Play/Pause; Slots 2..5 = CustomActions (since we omit
            // SKIP_TO_PREVIOUS / SKIP_TO_NEXT so Rewind/Forward sit right beside the seekbar).
            val stateBuilder = PlaybackState.Builder()
                .setState(playbackStateCode, display.positionMs, display.playbackSpeed, nowElapsed)
                .setActions(actions)

            if (display.canSeek) {
                stateBuilder.addCustomAction(
                    PlaybackState.CustomAction.Builder(
                        CUSTOM_ACTION_REWIND_10,
                        "Rewind 10s",
                        R.drawable.ic_media_replay_10,
                    ).build(),
                )
                stateBuilder.addCustomAction(
                    PlaybackState.CustomAction.Builder(
                        CUSTOM_ACTION_FORWARD_10,
                        "Forward 10s",
                        R.drawable.ic_media_forward_10,
                    ).build(),
                )
                if (activeSegmentLabel != null) {
                    stateBuilder.addCustomAction(
                        PlaybackState.CustomAction.Builder(
                            CUSTOM_ACTION_SKIP_SEGMENT,
                            activeSegmentLabel,
                            R.drawable.ic_media_skip_segment,
                        ).build(),
                    )
                }
            }
            stateBuilder.addCustomAction(
                PlaybackState.CustomAction.Builder(
                    CUSTOM_ACTION_STOP,
                    "Stop",
                    R.drawable.ic_media_stop,
                ).build(),
            )

            ms.setPlaybackState(stateBuilder.build())
            if (!ms.isActive) {
                ms.isActive = true
            }
        }

        val notifKey = "${display.notificationContentKey}|${activeSegmentLabel.orEmpty()}|${art?.generationId ?: 0}"
        if (!forceNotificationBuild && notifKey == lastPostedNotificationKey) {
            return null
        }
        lastPostedNotificationKey = notifKey
        return buildMediaNotification(display, activeSegmentLabel, art)
    }

    private fun buildMediaNotification(
        display: TvMediaMetadataDisplay,
        activeSegmentLabel: String?,
        artwork: Bitmap?,
    ): Notification {
        val smallIconRes = (application as? WatchHostApplication)?.watchNotificationSmallIconRes
            ?: R.drawable.ic_media_play
        val builder = Notification.Builder(this, TvMediaControlController.CHANNEL_ID)
            .setSmallIcon(smallIconRes)
            .setContentTitle(display.title)
            .setContentText(display.subtitle)
            .setSubText(display.deviceName)
            .setContentIntent(openTvRemoteIntent())
            .setDeleteIntent(selfIntent(TvMediaControlController.ACTION_DISMISSED, REQ_DISMISSED, foreground = false))
            .setOngoing(!display.isPaused)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_TRANSPORT)
            .setVisibility(Notification.VISIBILITY_PUBLIC)

        if (artwork != null && !artwork.isRecycled) {
            builder.setLargeIcon(artwork)
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }

        // Legacy Notification.Actions for Android 11–12 (API 30–32); Android 13–15 derives
        // buttons from MediaSession PlaybackState above.
        val playPauseIcon = if (display.isPaused) R.drawable.ic_media_play else R.drawable.ic_media_pause
        val playPauseLabel = if (display.isPaused) "Play" else "Pause"
        val compactIndices: IntArray

        if (display.canSeek) {
            builder.addAction(
                buildAction(
                    iconRes = R.drawable.ic_media_replay_10,
                    title = "Rewind 10s",
                    action = TvMediaControlController.ACTION_REWIND_10,
                    requestCode = REQ_REWIND_10,
                ),
            )
            builder.addAction(
                buildAction(
                    iconRes = playPauseIcon,
                    title = playPauseLabel,
                    action = TvMediaControlController.ACTION_PLAY_PAUSE,
                    requestCode = REQ_PLAY_PAUSE,
                ),
            )
            builder.addAction(
                buildAction(
                    iconRes = R.drawable.ic_media_forward_10,
                    title = "Forward 10s",
                    action = TvMediaControlController.ACTION_FORWARD_10,
                    requestCode = REQ_FORWARD_10,
                ),
            )
            if (activeSegmentLabel != null) {
                builder.addAction(
                    buildAction(
                        iconRes = R.drawable.ic_media_skip_segment,
                        title = activeSegmentLabel,
                        action = TvMediaControlController.ACTION_SKIP_SEGMENT,
                        requestCode = REQ_SKIP_SEGMENT,
                    ),
                )
            }
            builder.addAction(
                buildAction(
                    iconRes = R.drawable.ic_media_stop,
                    title = "Stop",
                    action = TvMediaControlController.ACTION_STOP_PLAYBACK,
                    requestCode = REQ_STOP_PLAYBACK,
                ),
            )
            compactIndices = intArrayOf(0, 1, 2)
        } else {
            builder.addAction(
                buildAction(
                    iconRes = playPauseIcon,
                    title = playPauseLabel,
                    action = TvMediaControlController.ACTION_PLAY_PAUSE,
                    requestCode = REQ_PLAY_PAUSE,
                ),
            )
            builder.addAction(
                buildAction(
                    iconRes = R.drawable.ic_media_stop,
                    title = "Stop",
                    action = TvMediaControlController.ACTION_STOP_PLAYBACK,
                    requestCode = REQ_STOP_PLAYBACK,
                ),
            )
            compactIndices = intArrayOf(0, 1)
        }

        val mediaStyle = Notification.MediaStyle()
            .setShowActionsInCompactView(*compactIndices)
        mediaSession?.sessionToken?.let { token ->
            mediaStyle.setMediaSession(token)
        }
        builder.setStyle(mediaStyle)
        return builder.build().also { lastBuiltNotification = it }
    }

    private fun buildAction(
        iconRes: Int,
        title: String,
        action: String,
        requestCode: Int,
    ): Notification.Action {
        return Notification.Action.Builder(
            Icon.createWithResource(this, iconRes),
            title,
            selfIntent(action, requestCode, foreground = true),
        ).build()
    }

    private fun openTvRemoteIntent(): PendingIntent {
        val intent = (application as? WatchHostApplication)
            ?.createWatchLaunchIntent(WatchNotificationDestination.TV_REMOTE)
            ?: (packageManager.getLaunchIntentForPackage(packageName) ?: Intent(Intent.ACTION_MAIN).setPackage(packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        return PendingIntent.getActivity(
            this,
            REQ_OPEN_REMOTE,
            intent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
    }

    private fun selfIntent(
        action: String,
        requestCode: Int,
        foreground: Boolean = true,
    ): PendingIntent {
        val intent = Intent(this, TvMediaControlService::class.java).setAction(action)
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        return if (foreground && Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            PendingIntent.getForegroundService(this, requestCode, intent, flags)
        } else {
            PendingIntent.getService(this, requestCode, intent, flags)
        }
    }

    private fun tearDownAndStop() {
        if (stopped) return
        stopped = true
        pollInFlight = false
        pollPending = false
        pollPendingWakeLock = false
        vmCollectJob?.cancel()
        fcmCollectJob?.cancel()
        streamCoordinatorJob?.cancel()
        sseStreamJob?.cancel()
        awaitingTimeoutJob?.cancel()
        sseConnected = false
        resyncJob?.cancel()
        artLoadJob?.cancel()
        segmentRefreshJob?.cancel()
        commandWorkerJob?.cancel()
        commandChannel?.close()
        commandChannel = null
        commandWorkerJob = null

        releaseMediaSession()
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            NotificationManagerCompat.from(this).cancel(TvMediaControlController.ID_TV_MEDIA)
        }
        isForegrounded = false
        lastBuiltNotification = null
        TvMediaControlController.running = false
        stopSelf(lastStartId)
    }

    private fun releaseMediaSession() {
        val ms = mediaSession ?: return
        mediaSession = null
        runCatching {
            val stoppedState = PlaybackState.Builder()
                .setState(PlaybackState.STATE_STOPPED, 0L, 0.0f, SystemClock.elapsedRealtime())
                .setActions(0L)
                .build()
            ms.setPlaybackState(stoppedState)
            ms.isActive = false
            ms.release()
        }
    }

    companion object {
        private const val TAG = "TvMediaSvc"
        private const val MEDIA_SESSION_TAG = "PcControlTvMedia"
        private const val ARTWORK_MAX_PX = 512

        internal const val CUSTOM_ACTION_REWIND_10 = "com.neekhar.pccontrol.tvmedia.CUSTOM_REWIND_10"
        internal const val CUSTOM_ACTION_FORWARD_10 = "com.neekhar.pccontrol.tvmedia.CUSTOM_FORWARD_10"
        internal const val CUSTOM_ACTION_SKIP_SEGMENT = "com.neekhar.pccontrol.tvmedia.CUSTOM_SKIP_SEGMENT"
        internal const val CUSTOM_ACTION_STOP = "com.neekhar.pccontrol.tvmedia.CUSTOM_STOP"

        private const val REQ_OPEN_REMOTE = 60
        private const val REQ_REWIND_10 = 61
        private const val REQ_PLAY_PAUSE = 62
        private const val REQ_FORWARD_10 = 63
        private const val REQ_STOP_PLAYBACK = 64
        private const val REQ_SKIP_SEGMENT = 65
        private const val REQ_DISMISSED = 66

        private suspend fun <T> withPartialWakeLock(
            context: Context,
            tagSuffix: String,
            timeoutMs: Long = TvMediaControlHelpers.WAKELOCK_TIMEOUT_MS,
            block: suspend () -> T,
        ): T {
            val wl = runCatching {
                context.getSystemService(PowerManager::class.java)
                    ?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PcControl:TvMedia_$tagSuffix")
                    ?.apply {
                        setReferenceCounted(false)
                        acquire(timeoutMs)
                    }
            }.getOrNull()
            return try {
                block()
            } finally {
                if (wl != null) {
                    runCatching {
                        if (wl.isHeld) wl.release()
                    }
                }
            }
        }
    }
}
