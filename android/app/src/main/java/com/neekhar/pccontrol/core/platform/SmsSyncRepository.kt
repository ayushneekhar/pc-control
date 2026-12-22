package com.neekhar.pccontrol.core.platform

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.provider.Telephony
import android.util.Log
import androidx.core.content.ContextCompat
import com.neekhar.pccontrol.PcControlApp
import com.neekhar.pccontrol.core.network.ApiResult
import com.neekhar.pccontrol.core.network.PcApiClient
import com.neekhar.pccontrol.core.storage.AppPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

@Serializable
data class SmsIngestItem(
    val sender: String,
    val body: String,
    @SerialName("received_at_ms") val receivedAtMs: Long,
    @SerialName("is_otp") val isOtp: Boolean = false,
)

@Serializable
data class SmsIngestRequest(
    val messages: List<SmsIngestItem>,
)

@Serializable
data class SmsIngestResponse(
    val ok: Boolean = false,
    val inserted: Int = 0,
    val duplicates: Int = 0,
)

@Serializable
data class SmsServerStatus(
    val ok: Boolean = false,
    @SerialName("total_count") val totalCount: Int = 0,
    @SerialName("latest_received_at_ms") val latestReceivedAtMs: Long? = null,
    @SerialName("active_otp_count") val activeOtpCount: Int = 0,
)

data class SmsBackfillResult(
    val scanned: Int,
    val matched: Int,
    val inserted: Int,
    val duplicates: Int,
    val syncedAtMs: Long,
)

/**
 * Handles SMS permission checks, 30-day non-OTP financial inbox backfill, and cold-start live
 * SMS uploads to `POST /pc/api/sms/ingest`.
 */
object SmsSyncRepository {

    private const val TAG = "SmsSyncRepository"
    private const val DAY_MS = 86_400_000L
    private const val DEFAULT_CHUNK_SIZE = 100
    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()

    fun hasPermissions(context: Context): Boolean {
        val readGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.READ_SMS,
        ) == PackageManager.PERMISSION_GRANTED
        val receiveGranted = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECEIVE_SMS,
        ) == PackageManager.PERMISSION_GRANTED
        return readGranted && receiveGranted
    }

    fun hasReceivePermission(context: Context): Boolean =
        ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.RECEIVE_SMS,
        ) == PackageManager.PERMISSION_GRANTED

    /**
     * Opens Android App Info for this package so the user can tap `⋮ → Allow restricted settings`
     * on Android 13+ for sideloaded APKs.
     */
    fun openAppDetailsSettings(context: Context) {
        val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
            data = Uri.fromParts("package", context.packageName, null)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        runCatching { context.startActivity(intent) }
    }

    /**
     * Scans `Telephony.Sms.Inbox` for the last [days] days, applies [SmsFilter] strictly in
     * non-OTP backfill mode (`isLiveIncoming = false`, `tempOtpUntilMs = 0L`), chunks matched
     * messages, and uploads them to `POST /pc/api/sms/ingest`.
     */
    suspend fun backfillLastDays(
        context: Context,
        api: PcApiClient,
        prefs: AppPrefs,
        days: Int = 30,
        chunkSize: Int = DEFAULT_CHUNK_SIZE,
    ): Result<SmsBackfillResult> = withContext(Dispatchers.IO) {
        if (!hasPermissions(context)) {
            return@withContext Result.failure(SecurityException("SMS permissions not granted"))
        }

        val nowMs = System.currentTimeMillis()
        val cutoffMs = nowMs - days.coerceAtLeast(1) * DAY_MS
        val matched = mutableListOf<SmsIngestItem>()
        var scanned = 0

        try {
            val projection = arrayOf(
                Telephony.Sms.ADDRESS,
                Telephony.Sms.BODY,
                Telephony.Sms.DATE,
            )
            val selection = "${Telephony.Sms.DATE} >= ?"
            val selectionArgs = arrayOf(cutoffMs.toString())
            val sortOrder = "${Telephony.Sms.DATE} DESC"

            context.contentResolver.query(
                Telephony.Sms.Inbox.CONTENT_URI,
                projection,
                selection,
                selectionArgs,
                sortOrder,
            )?.use { cursor ->
                val addrIdx = cursor.getColumnIndex(Telephony.Sms.ADDRESS)
                val bodyIdx = cursor.getColumnIndex(Telephony.Sms.BODY)
                val dateIdx = cursor.getColumnIndex(Telephony.Sms.DATE)
                while (cursor.moveToNext()) {
                    scanned += 1
                    val sender = if (addrIdx >= 0) cursor.getString(addrIdx).orEmpty().trim() else ""
                    val body = if (bodyIdx >= 0) cursor.getString(bodyIdx).orEmpty().trim() else ""
                    val dateMs = if (dateIdx >= 0) cursor.getLong(dateIdx) else 0L
                    if (dateMs <= 0L) continue

                    // Historical backfill NEVER forwards OTPs even if Temp OTP Access is active.
                    val decision = SmsFilter.evaluate(
                        sender = sender,
                        body = body,
                        isLiveIncoming = false,
                        tempOtpUntilMs = 0L,
                        nowMs = nowMs,
                    )
                    if (decision.allowed && !decision.isOtp) {
                        matched.add(
                            SmsIngestItem(
                                sender = sender,
                                body = body,
                                receivedAtMs = dateMs,
                                isOtp = false,
                            ),
                        )
                    }
                }
            }
        } catch (se: SecurityException) {
            return@withContext Result.failure(se)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to read SMS inbox", e)
            return@withContext Result.failure(e)
        }

        var totalInserted = 0
        var totalDuplicates = 0
        val effectiveChunk = chunkSize.coerceIn(1, 250)

        for (batch in matched.chunked(effectiveChunk)) {
            when (
                val res = api.postJson<SmsIngestRequest, SmsIngestResponse>(
                    pathOrUrl = "/pc/api/sms/ingest",
                    body = SmsIngestRequest(messages = batch),
                    timeoutMs = 20_000L,
                )
            ) {
                is ApiResult.Success -> {
                    totalInserted += res.data.inserted
                    totalDuplicates += res.data.duplicates
                }
                is ApiResult.Error -> {
                    return@withContext Result.failure(
                        IllegalStateException(res.message.ifBlank { "Upload failed (HTTP ${res.statusCode})" }),
                    )
                }
            }
        }

        val syncedAtMs = System.currentTimeMillis()
        val persistedCount = matched.size
        prefs.recordSmsSyncResult(syncedAtMs = syncedAtMs, count = persistedCount)
        PlatformPrefs.setSmsSyncResult(context.applicationContext, syncedAtMs, persistedCount)

        Result.success(
            SmsBackfillResult(
                scanned = scanned,
                matched = matched.size,
                inserted = totalInserted,
                duplicates = totalDuplicates,
                syncedAtMs = syncedAtMs,
            ),
        )
    }

    /**
     * Uploads one or more live incoming SMS items from [SmsReceiver], working reliably on both
     * warm app state and cold background wakeups.
     */
    suspend fun uploadLiveMessages(
        context: Context,
        items: List<SmsIngestItem>,
    ): Boolean = withContext(Dispatchers.IO) {
        if (items.isEmpty()) return@withContext true
        val appCtx = context.applicationContext
        val payload = PlatformHttp.json.encodeToString(
            SmsIngestRequest.serializer(),
            SmsIngestRequest(messages = items),
        )
        val client = PlatformHttp.defaultClient.newBuilder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(15, TimeUnit.SECONDS)
            .writeTimeout(15, TimeUnit.SECONDS)
            .build()

        val req = PlatformHttp.apiRequestBuilder(appCtx, "/pc/api/sms/ingest")
            .post(payload.toRequestBody(JSON_MEDIA))
            .header("Accept", "application/json")
            .build()

        try {
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) {
                    Log.w(TAG, "Live SMS upload rejected: HTTP ${resp.code}")
                    return@withContext false
                }
                val rawBody = runCatching { resp.body?.string() }.getOrNull()
                val inserted = rawBody?.takeIf { it.isNotBlank() }?.let { raw ->
                    runCatching {
                        PlatformHttp.json.decodeFromString(SmsIngestResponse.serializer(), raw).inserted
                    }.getOrNull()
                } ?: items.size

                val nowMs = System.currentTimeMillis()
                val prevCount = PlatformPrefs.smsLastSyncedCount(appCtx)
                val nextCount = prevCount + inserted.coerceAtLeast(0)
                PlatformPrefs.setSmsSyncResult(appCtx, nowMs, nextCount)
                runCatching {
                    (appCtx as? PcControlApp)?.container?.prefs?.recordSmsSyncResult(nowMs, nextCount)
                }
                true
            }
        } catch (e: Exception) {
            Log.w(TAG, "Live SMS upload failed: ${e.javaClass.simpleName}")
            false
        }
    }
}
