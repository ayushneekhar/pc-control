package com.neekhar.watch.platform

import android.content.Context
import android.content.Intent
import android.provider.Settings
import android.util.Log
import androidx.core.app.NotificationManagerCompat
import com.google.android.gms.tasks.Tasks
import com.google.firebase.FirebaseApp
import com.google.firebase.messaging.FirebaseMessaging
import com.neekhar.pccontrol.core.platform.PlatformException
import com.neekhar.pccontrol.core.platform.PlatformHttp
import com.neekhar.pccontrol.core.platform.PlatformPrefs
import com.neekhar.watch.WatchAppConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.util.concurrent.TimeUnit

data class WatchPushStatus(
    val available: Boolean,
    val token: String?,
    val error: String?,
    val notificationsEnabled: Boolean,
)

sealed interface WatchPushRegisterResult {
    data class Success(val token: String) : WatchPushRegisterResult
    data class Failure(val error: String) : WatchPushRegisterResult
}

@Serializable
private data class WatchPushRegisterBody(
    val token: String,
    val name: String,
    val app: String = WatchAppConfig.PUSH_APP_ID,
)

/**
 * FCM token registration and diagnostics for the standalone Watch app.
 *
 * All Firebase runtime calls are guarded with `FirebaseApp.getApps(context).isNotEmpty()` so builds
 * without a `com.neekhar.watch` `google-services.json` run cleanly with zero crashes.
 * Registers device tokens via `POST /pc/api/push/register` with `app = "watch"`.
 */
object WatchPushManager {
    private const val TAG = "WatchPush"
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    @Volatile
    var onTokenRefreshed: ((token: String) -> Unit)? = null

    fun isFirebaseAvailable(ctx: Context): Boolean = try {
        FirebaseApp.getApps(ctx).isNotEmpty()
    } catch (_: Throwable) {
        false
    }

    fun areNotificationsEnabled(ctx: Context): Boolean =
        NotificationManagerCompat.from(ctx).areNotificationsEnabled()

    fun openNotificationSettings(ctx: Context) {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, ctx.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        ctx.startActivity(intent)
    }

    fun status(ctx: Context): WatchPushStatus = WatchPushStatus(
        available = isFirebaseAvailable(ctx),
        token = PlatformPrefs.pushToken(ctx),
        error = PlatformPrefs.pushError(ctx),
        notificationsEnabled = areNotificationsEnabled(ctx),
    )

    fun fetchTokenBlocking(ctx: Context): String {
        if (!isFirebaseAvailable(ctx)) {
            throw PlatformException("E_NO_FIREBASE", "Firebase is not configured for this Watch build.")
        }
        return try {
            Tasks.await(FirebaseMessaging.getInstance().token, 30, TimeUnit.SECONDS)
        } catch (e: Exception) {
            val msg = e.message ?: "Could not fetch an FCM token"
            PlatformPrefs.setPush(ctx, PlatformPrefs.pushToken(ctx), msg)
            throw PlatformException("E_FCM_TOKEN", msg, e)
        }
    }

    /**
     * Blocking `POST /pc/api/push/register` with `app = "watch"`.
     * Safe to invoke from [WatchFirebaseMessagingService.onNewToken].
     */
    fun registerTokenBlocking(
        ctx: Context,
        token: String,
        client: OkHttpClient = PlatformHttp.defaultClient,
    ): Boolean {
        val payload = PlatformHttp.json.encodeToString(
            WatchPushRegisterBody.serializer(),
            WatchPushRegisterBody(
                token = token,
                name = PlatformPrefs.deviceName(),
                app = WatchAppConfig.PUSH_APP_ID,
            ),
        )
        var lastError: String? = null
        for (attempt in 0..1) {
            var retryable = false
            try {
                val req = PlatformHttp.apiRequestBuilder(ctx, "/pc/api/push/register")
                    .post(payload.toRequestBody(JSON_MEDIA))
                    .header("Accept", "application/json")
                    .build()
                client.newCall(req).execute().use { resp ->
                    if (resp.isSuccessful) {
                        PlatformPrefs.setPush(ctx, token, null)
                        return true
                    }
                    lastError = "HTTP ${resp.code}"
                    retryable = resp.code == 502 || resp.code == 503 || resp.code == 504
                }
            } catch (e: IOException) {
                lastError = e.message ?: e.javaClass.simpleName
                retryable = true
            } catch (e: Exception) {
                lastError = e.message ?: e.javaClass.simpleName
                retryable = false
            }
            if (!retryable || attempt == 1) break
            try {
                Thread.sleep(400L)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        val msg = lastError ?: "Registration failed"
        Log.i(TAG, "Watch push register failed: $msg")
        PlatformPrefs.setPush(ctx, PlatformPrefs.pushToken(ctx), msg)
        return false
    }

    suspend fun register(
        ctx: Context,
        client: OkHttpClient = PlatformHttp.defaultClient,
    ): WatchPushRegisterResult = withContext(Dispatchers.IO) {
        if (!isFirebaseAvailable(ctx)) {
            return@withContext WatchPushRegisterResult.Failure(
                "Firebase is not configured for this Watch build.",
            )
        }
        val token = try {
            fetchTokenBlocking(ctx)
        } catch (e: Exception) {
            return@withContext WatchPushRegisterResult.Failure(
                e.message ?: "Could not fetch FCM token.",
            )
        }
        val ok = registerTokenBlocking(ctx, token, client)
        if (ok) {
            WatchPushRegisterResult.Success(token)
        } else {
            WatchPushRegisterResult.Failure(
                PlatformPrefs.pushError(ctx) ?: "Server did not accept the push token.",
            )
        }
    }
}
