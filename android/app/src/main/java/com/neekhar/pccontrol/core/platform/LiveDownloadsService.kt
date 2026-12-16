package com.neekhar.pccontrol.core.platform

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
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.neekhar.pccontrol.PcControlApp
import com.neekhar.pccontrol.core.network.SseMessage
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.OkHttpClient
import java.util.Locale
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.math.roundToLong

enum class TransferKind { DOWNLOAD, DRIVE_OFFLOAD, DRIVE_RESTORE }

data class ActiveDownload(
  val id: String,
  val name: String,
  val state: String,
  val progress: Double,
  val speed: Long,
  val eta: Long?,
  val kind: TransferKind = TransferKind.DOWNLOAD,
)

data class LiveDownloadsStatus(
  val sdk: Int,
  val supported: Boolean,
  val canPromote: Boolean,
  val channelEnabled: Boolean,
  val running: Boolean,
)

enum class LiveStartOutcome {
  STARTED,
  RUNNING,
  NONE,
  OFF,
  REFUSED,
  UNREACHABLE,
}

@Serializable
private data class DownloadsApiResponse(
  val enabled: Boolean = true,
  val downloads: List<DownloadApiItem> = emptyList(),
  val total: DownloadsApiTotal? = null,
)

@Serializable
private data class DownloadApiItem(
  val id: String = "",
  val name: String = "Download",
  val state: String = "",
  val progress: Double = 0.0,
  val speed: Long = 0L,
  val eta: Long? = null,
)

@Serializable
private data class DownloadsApiTotal(
  val progress: Double? = null,
)

@Serializable
private data class DownloadsStreamPayload(
  val enabled: Boolean = true,
  val torrents: List<DownloadsStreamTorrent> = emptyList(),
  val total: DownloadsApiTotal? = null,
)

@Serializable
private data class DownloadsStreamTorrent(
  val id: String = "",
  val hash: String = "",
  val name: String = "Download",
  val state: String = "",
  val progress: Double = 0.0,
  val speed: Double = 0.0,
  val eta: Long? = null,
)

data class LiveDownloadsFcmEvent(
  val event: String,
  val count: Int? = null,
  val pct: Int? = null,
  val progress: Double? = null,
  val doneNames: List<String> = emptyList(),
)

@Serializable
private data class DriveJobsApiResponse(
  val jobs: List<DriveJobApiItem> = emptyList(),
)

@Serializable
internal data class DriveJobApiItem(
  val id: String = "",
  val op: String = "offload",
  val title: String = "Drive transfer",
  val status: String = "",
  @SerialName("bytes_done") val bytesDone: Long = 0L,
  @SerialName("bytes_total") val bytesTotal: Long = 0L,
  @SerialName("size_bytes") val sizeBytes: Long = 0L,
  val pct: Double = 0.0,
  @SerialName("speed_bps") val speedBps: Long = 0L,
  @SerialName("eta_s") val etaSeconds: Long? = null,
)

/**
 * Controller for live download & Drive transfer progress notifications
 * (Android 16 promoted "Live Updates" / Samsung Now Bar when supported, ongoing progress
 * notification on Android 11–15).
 */
object LiveDownloadsController {
  const val CHANNEL = "live_downloads"
  internal const val ID_LIVE = 40
  internal const val ID_DONE = 41
  internal const val ACTION_START = "com.neekhar.pccontrol.live.START"
  internal const val ACTION_STOP = "com.neekhar.pccontrol.live.STOP"
  internal const val ACTION_DISMISSED = "com.neekhar.pccontrol.live.DISMISSED"
  private const val TAG = "PcLive"
  private const val ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS =
    "android.settings.APP_NOTIFICATION_PROMOTION_SETTINGS"

  private val _isRunning = MutableStateFlow(false)
  val isRunningFlow: StateFlow<Boolean> = _isRunning.asStateFlow()

  private val _fcmEvents = MutableSharedFlow<LiveDownloadsFcmEvent>(extraBufferCapacity = 16)
  internal val fcmEvents: SharedFlow<LiveDownloadsFcmEvent> = _fcmEvents.asSharedFlow()

  @Volatile
  var running: Boolean = false
    internal set(value) {
      field = value
      _isRunning.value = value
    }

  fun ensureChannel(ctx: Context) {
    val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
    nm.createNotificationChannel(
      NotificationChannel(CHANNEL, "Live download progress", NotificationManager.IMPORTANCE_LOW).apply {
        description = "Progress of downloads and Drive transfers on the laptop"
        setShowBadge(false)
      },
    )
  }

  /** Android 16+: checks whether the user enabled promoted Live Updates for this app. */
  fun canPromote(ctx: Context): Boolean {
    if (Build.VERSION.SDK_INT < 36) return false
    return try {
      val compat = NotificationManagerCompat.from(ctx)
      val method = compat.javaClass.getMethod("canPostPromotedNotifications")
      (method.invoke(compat) as? Boolean) == true
    } catch (_: Exception) {
      false
    }
  }

  fun channelEnabled(ctx: Context): Boolean {
    ensureChannel(ctx)
    val ch = ctx.getSystemService(NotificationManager::class.java)?.getNotificationChannel(CHANNEL)
    return ch == null || ch.importance != NotificationManager.IMPORTANCE_NONE
  }

  fun status(ctx: Context): LiveDownloadsStatus = LiveDownloadsStatus(
    sdk = Build.VERSION.SDK_INT,
    supported = Build.VERSION.SDK_INT >= 36,
    canPromote = canPromote(ctx),
    channelEnabled = channelEnabled(ctx),
    running = running,
  )

  /**
   * Starts (or pokes) [LiveDownloadsService].
   * When [fromPush] is true, earlier user dismissals are cleared because a new transfer started.
   */
  fun start(ctx: Context, fromPush: Boolean, activeIds: List<String> = emptyList()): Boolean {
    if (!NotificationManagerCompat.from(ctx).areNotificationsEnabled() || !channelEnabled(ctx)) {
      return false
    }
    if (fromPush) {
      PlatformPrefs.setLiveDismissed(ctx, emptySet())
    } else if (activeIds.isNotEmpty() && PlatformPrefs.liveDismissed(ctx).containsAll(activeIds)) {
      return false
    }
    return try {
      ContextCompat.startForegroundService(
        ctx,
        Intent(ctx, LiveDownloadsService::class.java).setAction(ACTION_START),
      )
      true
    } catch (e: Exception) {
      Log.i(TAG, "start refused: ${e.javaClass.simpleName}: ${e.message}")
      false
    }
  }

  fun stop(ctx: Context) {
    if (running) {
      ctx.startService(Intent(ctx, LiveDownloadsService::class.java).setAction(ACTION_STOP))
    }
  }

  /**
   * Handles incoming FCM `kind="downloads"` pushes:
   * - No `event` (download-started kick): starts [LiveDownloadsService].
   * - `event="milestone" | "complete" | "idle"`: updates or finishes a screen-off foreground
   *   notification without polling, or posts a completion notification directly if not running.
   */
  fun onFcmEvent(ctx: Context, data: Map<String, String>) {
    val event = data["event"]?.trim()?.lowercase().orEmpty()
    if (event.isEmpty()) {
      start(ctx, fromPush = true)
      return
    }
    val doneNames = data["done_names"]
      ?.split(",")
      ?.map { it.trim() }
      ?.filter { it.isNotEmpty() }
      .orEmpty()
    val parsed = LiveDownloadsFcmEvent(
      event = event,
      count = data["count"]?.toIntOrNull(),
      pct = data["pct"]?.toIntOrNull(),
      progress = data["progress"]?.toDoubleOrNull(),
      doneNames = doneNames,
    )
    if (running) {
      _fcmEvents.tryEmit(parsed)
      return
    }
    when (event) {
      "complete" -> if (doneNames.isNotEmpty()) {
        postCompletionNotification(ctx, doneNames)
      }
      "milestone" -> {
        val interactive = ctx.getSystemService(PowerManager::class.java)?.isInteractive ?: false
        if (interactive && (parsed.count ?: 0) > 0) {
          start(ctx, fromPush = false)
        }
      }
    }
  }

  internal fun postCompletionNotification(ctx: Context, doneNames: List<String>) {
    if (doneNames.isEmpty()) return
    ensureChannel(ctx)
    val title = if (doneNames.size == 1) "Transfer finished" else "${doneNames.size} transfers finished"
    val text = if (doneNames.size == 1) doneNames[0] else doneNames.joinToString(", ")
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("pccontrol://routes"))
      .setPackage(ctx.packageName)
      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    val contentIntent = PendingIntent.getActivity(
      ctx,
      40,
      intent,
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
    try {
      NotificationManagerCompat.from(ctx).notify(
        ID_DONE,
        NotificationCompat.Builder(ctx, CHANNEL)
          .setSmallIcon(resolveNotificationIcon(ctx))
          .setContentTitle(title)
          .setContentText(text)
          .setStyle(NotificationCompat.BigTextStyle().bigText(text))
          .setAutoCancel(true)
          .setTimeoutAfter(15 * 60_000L)
          .setContentIntent(contentIntent)
          .build(),
      )
    } catch (_: SecurityException) {
    }
  }

  /** Opens Android 16's per-app Live notifications settings, falling back to app notification settings. */
  fun openLiveSettings(ctx: Context): Boolean {
    val intents = buildList {
      if (Build.VERSION.SDK_INT >= 36) add(Intent(ACTION_APP_NOTIFICATION_PROMOTION_SETTINGS))
      add(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS))
    }
    for (intent in intents) {
      try {
        ctx.startActivity(
          intent
            .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        )
        return true
      } catch (_: Exception) {
      }
    }
    return false
  }

  /** Checks the laptop for active downloads/Drive transfers and starts the foreground service if needed. */
  suspend fun startIfDownloading(
    ctx: Context,
    client: OkHttpClient = PlatformHttp.defaultClient,
  ): LiveStartOutcome {
    if (running) return LiveStartOutcome.RUNNING
    val pollClient = client.newBuilder()
      .connectTimeout(8, TimeUnit.SECONDS)
      .readTimeout(8, TimeUnit.SECONDS)
      .build()
    val snapshot = withContext(Dispatchers.IO) {
      fetchActiveTransfers(ctx, pollClient)
    } ?: return LiveStartOutcome.UNREACHABLE

    if (!snapshot.enabled) return LiveStartOutcome.OFF
    if (snapshot.items.isEmpty()) return LiveStartOutcome.NONE
    return if (start(ctx, fromPush = false, activeIds = snapshot.items.map { it.id })) {
      LiveStartOutcome.STARTED
    } else {
      LiveStartOutcome.REFUSED
    }
  }

  internal data class TransferPollSnapshot(
    val enabled: Boolean,
    val items: List<ActiveDownload>,
    val totalProgress: Double?,
  )

  internal fun fetchActiveTransfers(
    ctx: Context,
    client: OkHttpClient,
  ): TransferPollSnapshot? {
    val dlReq = PlatformHttp.apiRequestBuilder(ctx, "/pc/api/downloads")
      .get()
      .header("Accept", "application/json")
      .build()

    val dlResp = try {
      client.newCall(dlReq).execute().use { resp ->
        if (!resp.isSuccessful) return null
        val body = resp.body?.string().orEmpty()
        PlatformHttp.json.decodeFromString(DownloadsApiResponse.serializer(), body)
      }
    } catch (_: Exception) {
      return null
    }

    val downloads = dlResp.downloads.map { d ->
      ActiveDownload(
        id = d.id,
        name = d.name.ifBlank { "Download" },
        state = d.state,
        progress = d.progress.coerceIn(0.0, 1.0),
        speed = d.speed.coerceAtLeast(0L),
        eta = d.eta,
        kind = TransferKind.DOWNLOAD,
      )
    }

    val isMember = (ctx.applicationContext as? PcControlApp)?.prefs?.current?.value?.isMemberSession == true
    val driveTransfers = if (isMember) emptyList() else fetchDriveTransfersBestEffort(ctx, client)
    val combined = downloads + driveTransfers
    val totalProgress = when {
      driveTransfers.isEmpty() -> dlResp.total?.progress
      combined.isEmpty() -> null
      else -> combined.map { it.progress }.average()
    }

    return TransferPollSnapshot(
      enabled = dlResp.enabled,
      items = combined,
      totalProgress = totalProgress,
    )
  }

  internal fun mapDriveJobs(jobs: List<DriveJobApiItem>): List<ActiveDownload> {
    val activeStatuses = setOf("queued", "copying", "verifying", "cleaning")
    return jobs
      .filter { it.status in activeStatuses }
      .map { job ->
        val total = if (job.bytesTotal > 0L) job.bytesTotal else job.sizeBytes
        val progress = when {
          job.status == "verifying" || job.status == "cleaning" -> 1.0
          total > 0L -> (job.bytesDone.toDouble() / total.toDouble()).coerceIn(0.0, 1.0)
          else -> (job.pct / 100.0).coerceIn(0.0, 1.0)
        }
        val kind = if (job.op == "restore") TransferKind.DRIVE_RESTORE else TransferKind.DRIVE_OFFLOAD
        val mappedState = when (job.status) {
          "copying" -> if (kind == TransferKind.DRIVE_RESTORE) "restoring" else "uploading"
          else -> job.status
        }
        ActiveDownload(
          id = "drive:${job.id}",
          name = job.title.ifBlank { "Drive transfer" },
          state = mappedState,
          progress = progress,
          speed = job.speedBps.coerceAtLeast(0L),
          eta = job.etaSeconds,
          kind = kind,
        )
      }
  }

  private fun fetchDriveTransfersBestEffort(
    ctx: Context,
    client: OkHttpClient,
  ): List<ActiveDownload> {
    val req = PlatformHttp.apiRequestBuilder(ctx, "/pc/api/space/jobs")
      .get()
      .header("Accept", "application/json")
      .build()
    return try {
      client.newCall(req).execute().use { resp ->
        if (!resp.isSuccessful) return emptyList()
        val body = resp.body?.string().orEmpty()
        val parsed = PlatformHttp.json.decodeFromString(DriveJobsApiResponse.serializer(), body)
        mapDriveJobs(parsed.jobs)
      }
    } catch (_: Exception) {
      emptyList()
    }
  }
}

/**
 * Short-lived `dataSync` foreground service backed by `/pc/api/stream?topics=downloads,space_jobs`
 * while the screen is interactive, and discrete server-pushed FCM milestone/completion updates while
 * the screen is off (zero periodic HTTP polling).
 */
class LiveDownloadsService : Service() {
  private companion object {
    const val TAG = "PcLive"
    const val GRACE_MS = 60_000L
    const val UNREACHABLE_MS = 120_000L
    const val STALLED_MS = 15 * 60_000L
    const val SCREEN_OFF_RETRY_MS = 6_000L
    val ACTIVE_DOWNLOAD_STATES = setOf("downloading", "stalled", "metadata", "checking", "moving", "queued")
  }

  private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
  private val pollClient: OkHttpClient by lazy {
    PlatformHttp.defaultClient.newBuilder()
      .connectTimeout(8, TimeUnit.SECONDS)
      .readTimeout(8, TimeUnit.SECONDS)
      .build()
  }

  private var startedAt = 0L
  private var lastOk = 0L
  private var lastMoving = 0L

  @Volatile
  private var lastIds: List<String> = emptyList()

  @Volatile
  private var lastStartId = 0

  private val seen = linkedMapOf<String, ActiveDownload>()
  private var latestDownloads: List<ActiveDownload> = emptyList()
  private var latestTotalProgress: Double? = null
  private var latestDriveJobs: List<ActiveDownload> = emptyList()
  private var downloadsEnabled: Boolean = true
  private var receivedDownloadsSnapshot: Boolean = false
  private var current: Notification? = null
  private var screenInteractive: Boolean = true

  private var sseJob: Job? = null
  private var fcmJob: Job? = null
  private var initialCheckJob: Job? = null
  private var graceTimeoutJob: Job? = null

  @Volatile
  private var finished = false

  private val screenReceiver = object : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
      if (finished) return
      when (intent.action) {
        Intent.ACTION_SCREEN_ON -> {
          screenInteractive = true
          initialCheckJob?.cancel()
          initialCheckJob = null
          startSseStream()
        }
        Intent.ACTION_SCREEN_OFF -> {
          screenInteractive = false
          stopSseStream()
        }
      }
    }
  }

  override fun onBind(intent: Intent?): IBinder? = null

  override fun onCreate() {
    super.onCreate()
    LiveDownloadsController.ensureChannel(this)
    screenInteractive = getSystemService(PowerManager::class.java)?.isInteractive ?: true
    val filter = IntentFilter().apply {
      addAction(Intent.ACTION_SCREEN_ON)
      addAction(Intent.ACTION_SCREEN_OFF)
    }
    ContextCompat.registerReceiver(
      this,
      screenReceiver,
      filter,
      ContextCompat.RECEIVER_NOT_EXPORTED,
    )
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    lastStartId = startId
    when (intent?.action) {
      LiveDownloadsController.ACTION_STOP,
      LiveDownloadsController.ACTION_DISMISSED,
      -> {
        PlatformPrefs.setLiveDismissed(this, lastIds.toSet())
        finish(null)
        return START_NOT_STICKY
      }
    }

    val notification = current ?: buildNotification(emptyList(), null, waiting = true)
    try {
      ServiceCompat.startForeground(
        this,
        LiveDownloadsController.ID_LIVE,
        notification,
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
          ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        } else {
          0
        },
      )
    } catch (e: Exception) {
      Log.w(TAG, "startForeground failed: ${e.javaClass.simpleName}: ${e.message}")
      stopSelf(startId)
      return START_NOT_STICKY
    }

    val now = SystemClock.elapsedRealtime()
    if (!LiveDownloadsController.running) {
      LiveDownloadsController.running = true
      finished = false
      startedAt = now
      lastOk = now
      lastMoving = now
      seen.clear()
      latestDownloads = emptyList()
      latestTotalProgress = null
      latestDriveJobs = emptyList()
      downloadsEnabled = true
      receivedDownloadsSnapshot = false
      current = notification
    } else {
      startedAt = now
    }

    screenInteractive = getSystemService(PowerManager::class.java)?.isInteractive ?: true
    ensureFcmCollector()
    scheduleGraceTimeout()

    if (screenInteractive) {
      startSseStream()
    } else {
      stopSseStream()
      runOneShotBackgroundSync()
    }
    return START_NOT_STICKY
  }

  override fun onTimeout(startId: Int, fgsType: Int) {
    Log.i(TAG, "dataSync time limit reached")
    finish(null)
  }

  override fun onTimeout(startId: Int) {
    finish(null)
  }

  override fun onDestroy() {
    LiveDownloadsController.running = false
    try {
      unregisterReceiver(screenReceiver)
    } catch (_: Exception) {
    }
    sseJob?.cancel()
    fcmJob?.cancel()
    initialCheckJob?.cancel()
    graceTimeoutJob?.cancel()
    serviceScope.cancel()
    super.onDestroy()
  }

  // ---- Event-driven SSE (screen ON) & FCM milestones (screen OFF) ----

  private fun ensureFcmCollector() {
    if (fcmJob?.isActive == true) return
    fcmJob = serviceScope.launch {
      LiveDownloadsController.fcmEvents.collect { ev ->
        if (finished) return@collect
        lastOk = SystemClock.elapsedRealtime()
        when (ev.event) {
          "complete" -> {
            val done = ev.doneNames.ifEmpty {
              seen.values.filter { it.progress >= 0.9 }.map { it.name }
            }
            finish(done)
          }
          "idle" -> {
            val done = seen.values.filter { it.progress >= 0.9 }.map { it.name }
            finish(done)
          }
          "milestone" -> {
            if (!screenInteractive) {
              applyMilestoneOffline(ev)
            }
          }
        }
      }
    }
  }

  private fun applyMilestoneOffline(ev: LiveDownloadsFcmEvent) {
    val prog = ev.progress?.coerceIn(0.0, 1.0)
      ?: ev.pct?.let { (it / 100.0).coerceIn(0.0, 1.0) }
    val items = latestDownloads + latestDriveJobs
    if (items.size == 1 && prog != null) {
      val updated = items[0].copy(progress = prog)
      seen[updated.id] = updated
      latestDownloads = if (updated.kind == TransferKind.DOWNLOAD) listOf(updated) else latestDownloads
      updateNotification(buildNotification(listOf(updated), prog))
    } else if (items.isNotEmpty() && prog != null) {
      latestTotalProgress = prog
      updateNotification(buildNotification(items, prog))
    } else if (prog != null) {
      val count = (ev.count ?: 1).coerceAtLeast(1)
      val synthetic = ActiveDownload(
        id = "fcm-milestone",
        name = if (count == 1) "Downloading…" else "$count downloads",
        state = "downloading",
        progress = prog,
        speed = 0L,
        eta = null,
        kind = TransferKind.DOWNLOAD,
      )
      updateNotification(buildNotification(listOf(synthetic), prog))
    }
  }

  private fun startSseStream() {
    if (finished || sseJob?.isActive == true) return
    val app = application as? PcControlApp
    val api = app?.container?.apiClient
    if (api == null) {
      runOneShotBackgroundSync()
      return
    }
    val streamUrl = if (app.prefs.current.value.isMemberSession) {
      "/pc/api/stream?topics=downloads"
    } else {
      "/pc/api/stream?topics=downloads,space_jobs"
    }
    sseJob = serviceScope.launch {
      api.sseStatusFlow(
        url = streamUrl,
        initialRetryMs = 1_500L,
        maxRetryMs = 20_000L,
      ).catch { e ->
        Log.i(TAG, "downloads SSE error: ${e.message}")
      }.collect { msg ->
        if (finished) return@collect
        val now = SystemClock.elapsedRealtime()
        when (msg) {
          is SseMessage.Connected -> {
            lastOk = now
          }
          is SseMessage.Reconnecting -> {
            if (now - lastOk > UNREACHABLE_MS) {
              finish(null)
            }
          }
          is SseMessage.Event -> {
            lastOk = now
            when (msg.event.event) {
              "downloads" -> {
                val parsed = runCatching {
                  PlatformHttp.json.decodeFromString(DownloadsStreamPayload.serializer(), msg.event.data)
                }.getOrNull() ?: return@collect
                downloadsEnabled = parsed.enabled
                latestDownloads = parsed.torrents
                  .filter { it.state in ACTIVE_DOWNLOAD_STATES }
                  .map { t ->
                    ActiveDownload(
                      id = t.id.ifBlank { t.hash },
                      name = t.name.ifBlank { "Download" },
                      state = t.state,
                      progress = t.progress.coerceIn(0.0, 1.0),
                      speed = t.speed.roundToLong().coerceAtLeast(0L),
                      eta = t.eta,
                      kind = TransferKind.DOWNLOAD,
                    )
                  }
                latestTotalProgress = parsed.total?.progress
                receivedDownloadsSnapshot = true
                recomputeAndRender(now)
              }
              "space_jobs" -> {
                val parsed = runCatching {
                  PlatformHttp.json.decodeFromString(DriveJobsApiResponse.serializer(), msg.event.data)
                }.getOrNull() ?: return@collect
                latestDriveJobs = LiveDownloadsController.mapDriveJobs(parsed.jobs)
                recomputeAndRender(now)
              }
            }
          }
        }
      }
    }
  }

  private fun stopSseStream() {
    sseJob?.cancel()
    sseJob = null
  }

  /**
   * One-shot sync used only when the service starts while the screen is already off (e.g. from an
   * FCM grab kick) so the notification displays real transfer metadata immediately and then waits
   * passively for FCM milestones/completion or `ACTION_SCREEN_ON`.
   */
  private fun runOneShotBackgroundSync() {
    initialCheckJob?.cancel()
    initialCheckJob = serviceScope.launch {
      repeat(2) { attempt ->
        if (finished || screenInteractive) return@launch
        val now = SystemClock.elapsedRealtime()
        val snapshot = withContext(Dispatchers.IO) {
          runCatching { LiveDownloadsController.fetchActiveTransfers(this@LiveDownloadsService, pollClient) }.getOrNull()
        }
        if (finished || screenInteractive) return@launch
        if (snapshot != null) {
          lastOk = now
          downloadsEnabled = snapshot.enabled
          latestDownloads = snapshot.items.filter { it.kind == TransferKind.DOWNLOAD }
          latestDriveJobs = snapshot.items.filter { it.kind != TransferKind.DOWNLOAD }
          latestTotalProgress = snapshot.totalProgress
          receivedDownloadsSnapshot = true
          recomputeAndRender(now)
          if (snapshot.items.isNotEmpty() || finished) return@launch
        }
        if (attempt == 0) {
          delay(SCREEN_OFF_RETRY_MS)
        }
      }
    }
  }

  private fun scheduleGraceTimeout() {
    graceTimeoutJob?.cancel()
    graceTimeoutJob = serviceScope.launch {
      delay(GRACE_MS)
      if (!finished && seen.isEmpty() && latestDownloads.isEmpty() && latestDriveJobs.isEmpty()) {
        finish(null)
      }
    }
  }

  private fun recomputeAndRender(now: Long) {
    if (finished) return
    if (!downloadsEnabled) {
      finish(null)
      return
    }
    val items = latestDownloads + latestDriveJobs
    if (items.isEmpty()) {
      if (!receivedDownloadsSnapshot || (now - startedAt < GRACE_MS && seen.isEmpty())) {
        updateNotification(buildNotification(items, null, waiting = true))
        return
      }
      val doneNames = seen.values.filter { it.progress >= 0.9 }.map { it.name }
      finish(doneNames)
      return
    }

    val anyMoving = items.any {
      it.state == "downloading" ||
        it.state == "uploading" ||
        it.state == "restoring" ||
        it.state == "verifying" ||
        it.state == "cleaning"
    }
    if (anyMoving) {
      lastMoving = now
    } else if (now - lastMoving > STALLED_MS) {
      finish(null)
      return
    }

    val totalProgress = when {
      latestDriveJobs.isEmpty() -> latestTotalProgress
      items.isEmpty() -> null
      else -> items.map { it.progress }.average()
    }
    items.forEach { seen[it.id] = it }
    lastIds = items.map { it.id }
    updateNotification(buildNotification(items, totalProgress))
  }

  private fun finish(doneNames: List<String>?) {
    if (finished) return
    finished = true
    stopSseStream()
    fcmJob?.cancel()
    fcmJob = null
    initialCheckJob?.cancel()
    initialCheckJob = null
    graceTimeoutJob?.cancel()
    graceTimeoutJob = null
    ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
    NotificationManagerCompat.from(this).cancel(LiveDownloadsController.ID_LIVE)

    if (!doneNames.isNullOrEmpty()) {
      LiveDownloadsController.postCompletionNotification(this, doneNames)
    }

    LiveDownloadsController.running = false
    stopSelf(lastStartId)
  }

  // ---- Notification building ----

  private fun updateNotification(notification: Notification) {
    current = notification
    if (!finished) postNotification(LiveDownloadsController.ID_LIVE, notification)
  }

  private fun postNotification(id: Int, notification: Notification) {
    try {
      NotificationManagerCompat.from(this).notify(id, notification)
    } catch (_: SecurityException) {
    }
  }

  private fun openAppIntent(): PendingIntent {
    val intent = Intent(Intent.ACTION_VIEW, Uri.parse("pccontrol://routes"))
      .setPackage(packageName)
      .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    return PendingIntent.getActivity(
      this,
      40,
      intent,
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )
  }

  private fun selfIntent(action: String, requestCode: Int): PendingIntent =
    PendingIntent.getService(
      this,
      requestCode,
      Intent(this, LiveDownloadsService::class.java).setAction(action),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

  private fun buildNotification(
    items: List<ActiveDownload>,
    totalProgress: Double?,
    waiting: Boolean = false,
  ): Notification {
    val title: String
    val text: String
    val chip: String?
    val pct: Int? // 0..1000, null = indeterminate

    if (waiting || items.isEmpty()) {
      title = "Checking transfers…"
      text = "Waiting for the laptop"
      chip = null
      pct = null
    } else if (items.size == 1) {
      val d = items[0]
      title = d.name
      pct = if (d.state == "metadata" || (d.kind != TransferKind.DOWNLOAD && d.state == "queued")) {
        null
      } else {
        (d.progress * 1000.0).roundToInt().coerceIn(0, 1000)
      }
      val speedPrefix = when (d.kind) {
        TransferKind.DRIVE_OFFLOAD -> "↑ "
        TransferKind.DRIVE_RESTORE -> "↓ "
        TransferKind.DOWNLOAD -> ""
      }
      text = listOfNotNull(
        stateLabel(d.state),
        pct?.let { "${it / 10}%" },
        if (d.speed > 0L) "$speedPrefix${formatSpeed(d.speed)}" else null,
        d.eta?.let { formatEta(it) },
      ).joinToString(" · ")
      chip = pct?.let { "${it / 10}%" }
    } else {
      pct = totalProgress?.let { (it * 1000.0).roundToInt().coerceIn(0, 1000) }
      val allDownloads = items.all { it.kind == TransferKind.DOWNLOAD }
      val noun = if (allDownloads) "downloads" else "transfers"
      title = "${items.size} $noun" + (pct?.let { " · ${it / 10}%" } ?: "")
      val totalSpeed = items.sumOf { it.speed }
      val maxEta = items.mapNotNull { it.eta }.maxOrNull()
      text = listOfNotNull(
        "${items[0].name} +${items.size - 1}",
        if (totalSpeed > 0L) formatSpeed(totalSpeed) else null,
        maxEta?.let { formatEta(it) },
      ).joinToString(" · ")
      chip = pct?.let { "${it / 10}%" }
    }

    val builder = NotificationCompat.Builder(this, LiveDownloadsController.CHANNEL)
      .setSmallIcon(resolveNotificationIcon(this))
      .setContentTitle(title)
      .setContentText(text)
      .setOngoing(true)
      .setOnlyAlertOnce(true)
      .setSilent(true)
      .setShowWhen(false)
      .setCategory(NotificationCompat.CATEGORY_PROGRESS)
      .setPriority(NotificationCompat.PRIORITY_LOW)
      .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
      .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
      .setContentIntent(openAppIntent())
      .setDeleteIntent(selfIntent(LiveDownloadsController.ACTION_DISMISSED, 42))
      .addAction(0, "Stop", selfIntent(LiveDownloadsController.ACTION_STOP, 43))

    applyProgressAndPromotion(builder, pct, chip)
    return builder.build()
  }

  /**
   * Uses Android 16's promoted Live Update APIs (`setRequestPromotedOngoing`,
   * `setShortCriticalText`, `NotificationCompat.ProgressStyle`) via reflection when available at
   * runtime on API 36+, while remaining 100% compatible with older AndroidX Core and Android 11–15.
   */
  private fun applyProgressAndPromotion(
    builder: NotificationCompat.Builder,
    pct: Int?,
    chip: String?,
  ) {
    try {
      builder.javaClass.getMethod("setRequestPromotedOngoing", Boolean::class.javaPrimitiveType)
        .invoke(builder, true)
    } catch (_: Exception) {
    }
    if (chip != null) {
      try {
        builder.javaClass.getMethod("setShortCriticalText", String::class.java)
          .invoke(builder, chip)
      } catch (_: Exception) {
      }
    }

    if (Build.VERSION.SDK_INT >= 36 && tryApplyProgressStyle(builder, pct)) {
      return
    }
    builder.setProgress(1000, pct ?: 0, pct == null)
  }

  private fun tryApplyProgressStyle(builder: NotificationCompat.Builder, pct: Int?): Boolean = try {
    val styleClass = Class.forName("androidx.core.app.NotificationCompat\$ProgressStyle")
    val segmentClass = Class.forName("androidx.core.app.NotificationCompat\$ProgressStyle\$Segment")
    val style = styleClass.getConstructor().newInstance()
    val segment = segmentClass.getConstructor(Int::class.javaPrimitiveType).newInstance(1000)
    styleClass.getMethod("setProgressSegments", List::class.java).invoke(style, listOf(segment))
    styleClass.getMethod("setProgress", Int::class.javaPrimitiveType).invoke(style, pct ?: 0)
    styleClass.getMethod("setProgressIndeterminate", Boolean::class.javaPrimitiveType)
      .invoke(style, pct == null)
    styleClass.getMethod("setStyledByProgress", Boolean::class.javaPrimitiveType).invoke(style, true)
    builder.setStyle(style as NotificationCompat.Style)
    true
  } catch (_: Exception) {
    false
  }

  private fun stateLabel(state: String): String? = when (state) {
    "stalled" -> "Stalled"
    "queued" -> "Queued"
    "metadata" -> "Fetching metadata"
    "checking" -> "Checking"
    "moving" -> "Moving"
    "uploading" -> "Uploading"
    "restoring" -> "Restoring"
    "verifying" -> "Verifying"
    "cleaning" -> "Finishing"
    else -> null
  }

  private fun formatSpeed(bps: Long): String = when {
    bps >= 1_048_576L -> String.format(Locale.US, "%.1f MB/s", bps / 1_048_576.0)
    bps >= 1024L -> "${bps / 1024L} KB/s"
    else -> "$bps B/s"
  }

  private fun formatEta(seconds: Long): String = when {
    seconds < 60L -> "<1 min left"
    seconds < 3600L -> "${seconds / 60L} min left"
    seconds < 86_400L -> "${seconds / 3600L} h ${(seconds % 3600L) / 60L} min left"
    else -> "${seconds / 86_400L} d left"
  }
}
