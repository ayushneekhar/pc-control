package com.neekhar.pccontrol.feature.watch.voice

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.util.Log
import androidx.core.app.NotificationCompat
import androidx.core.app.NotificationManagerCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import com.neekhar.pccontrol.feature.watch.WatchHostApplication
import com.neekhar.pccontrol.feature.watch.WatchNotificationDestination
import com.neekhar.pccontrol.feature.watch.syncplay.SyncPlayHelpers
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * `microphone` foreground service keeping WebRTC voice chat alive when the phone screen is
 * locked or the user switches apps, with ongoing notification Mute/Unmute and Leave actions.
 */
class VoiceChatService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var stateCollectJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = (application as? WatchHostApplication)?.voiceChatManager
        if (manager == null) {
            stopSelf(startId)
            return START_NOT_STICKY
        }

        when (intent?.action) {
            ACTION_TOGGLE_MUTE -> {
                manager.toggleMute()
                if (manager.state.value.isActive) {
                    updateNotificationNow(manager.state.value)
                } else {
                    stopForegroundCleanly()
                }
                return START_NOT_STICKY
            }
            ACTION_LEAVE -> {
                manager.leaveRoom()
                stopForegroundCleanly()
                return START_NOT_STICKY
            }
            ACTION_STOP -> {
                stopForegroundCleanly()
                return START_NOT_STICKY
            }
        }

        val current = manager.state.value
        if (!current.isActive) {
            stopForegroundCleanly()
            return START_NOT_STICKY
        }

        val initialNotif = buildNotification(current)
        try {
            ServiceCompat.startForeground(
                this,
                ID_VOICE_CHAT,
                initialNotif,
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
                } else {
                    0
                },
            )
        } catch (e: Exception) {
            Log.w(TAG, "startForeground failed: ${e.javaClass.simpleName}: ${e.message}")
            stopSelf(startId)
            return START_NOT_STICKY
        }

        if (stateCollectJob?.isActive != true) {
            stateCollectJob = serviceScope.launch {
                manager.state.collectLatest { st ->
                    if (!st.isActive) {
                        stopForegroundCleanly()
                    } else {
                        updateNotificationNow(st)
                    }
                }
            }
        }

        return START_NOT_STICKY
    }

    override fun onDestroy() {
        stateCollectJob?.cancel()
        stateCollectJob = null
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun updateNotificationNow(state: VoiceCallUiState) {
        try {
            NotificationManagerCompat.from(this).notify(ID_VOICE_CHAT, buildNotification(state))
        } catch (_: SecurityException) {
        }
    }

    private fun stopForegroundCleanly() {
        stateCollectJob?.cancel()
        stateCollectJob = null
        runCatching {
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
        }
        stopSelf()
    }

    private fun buildNotification(state: VoiceCallUiState): Notification {
        val roomLabel = state.roomName?.takeIf { it.isNotBlank() } ?: "SyncPlay voice"
        val title = "Voice · $roomLabel"

        val peerSummary = when {
            state.peers.isEmpty() -> "Waiting for others"
            state.peers.size == 1 -> {
                val p = state.peers.first()
                SyncPlayHelpers.formatDisplayName(p.userName.ifBlank { p.deviceName })
            }
            else -> "${state.peers.size} in voice"
        }

        val statusPrefix = when (state.connectionState) {
            VoiceConnectionState.CONNECTING -> "Connecting…"
            VoiceConnectionState.RECONNECTING -> "Reconnecting…"
            VoiceConnectionState.CONNECTED -> if (state.isMuted) "Muted" else state.activeRoute.label
            else -> "Voice"
        }

        val body = if (state.connectionState == VoiceConnectionState.CONNECTED) {
            "$statusPrefix · $peerSummary"
        } else {
            statusPrefix
        }

        val tapIntent = (application as? WatchHostApplication)
            ?.createWatchLaunchIntent(WatchNotificationDestination.WATCH_HOME)
            ?: (packageManager.getLaunchIntentForPackage(packageName) ?: Intent(Intent.ACTION_MAIN).setPackage(packageName))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val contentPi = PendingIntent.getActivity(
            this,
            REQ_CONTENT,
            tapIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val muteIntent = Intent(this, VoiceChatService::class.java).apply {
            action = ACTION_TOGGLE_MUTE
        }
        val mutePi = PendingIntent.getService(
            this,
            REQ_MUTE,
            muteIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val leaveIntent = Intent(this, VoiceChatService::class.java).apply {
            action = ACTION_LEAVE
        }
        val leavePi = PendingIntent.getService(
            this,
            REQ_LEAVE,
            leaveIntent,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )

        val muteLabel = if (state.isMuted) "Unmute" else "Mute"

        val smallIconRes = (application as? WatchHostApplication)?.watchNotificationSmallIconRes
            ?: android.R.drawable.stat_sys_speakerphone

        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(smallIconRes)
            .setContentTitle(title)
            .setContentText(body)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSilent(true)
            .setCategory(NotificationCompat.CATEGORY_CALL)
            .setVisibility(NotificationCompat.VISIBILITY_PUBLIC)
            .setPriority(NotificationCompat.PRIORITY_LOW)
            .setContentIntent(contentPi)
            .addAction(0, muteLabel, mutePi)
            .addAction(0, "Leave", leavePi)
            .build()
    }

    companion object {
        private const val TAG = "VoiceChatService"
        const val CHANNEL_ID = "syncplay_voice_chat"
        private const val ID_VOICE_CHAT = 61

        private const val ACTION_START = "com.neekhar.pccontrol.voice.START"
        private const val ACTION_STOP = "com.neekhar.pccontrol.voice.STOP"
        private const val ACTION_TOGGLE_MUTE = "com.neekhar.pccontrol.voice.TOGGLE_MUTE"
        private const val ACTION_LEAVE = "com.neekhar.pccontrol.voice.LEAVE"

        private const val REQ_CONTENT = 6101
        private const val REQ_MUTE = 6102
        private const val REQ_LEAVE = 6103

        fun ensureChannel(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            val channel = NotificationChannel(
                CHANNEL_ID,
                "SyncPlay voice chat",
                NotificationManager.IMPORTANCE_LOW,
            ).apply {
                description = "Ongoing voice chat notification while talking in a SyncPlay room"
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
            nm.createNotificationChannel(channel)
        }

        fun start(ctx: Context) {
            ensureChannel(ctx)
            val intent = Intent(ctx, VoiceChatService::class.java).apply {
                action = ACTION_START
            }
            runCatching {
                ContextCompat.startForegroundService(ctx, intent)
            }.onFailure {
                Log.w(TAG, "Failed to start VoiceChatService", it)
            }
        }

        fun stop(ctx: Context) {
            runCatching {
                ctx.stopService(Intent(ctx, VoiceChatService::class.java))
            }
        }
    }
}
