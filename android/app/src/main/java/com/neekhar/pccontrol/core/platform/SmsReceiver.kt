package com.neekhar.pccontrol.core.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.provider.Telephony
import com.neekhar.pccontrol.PcControlApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch

/**
 * Real-time `SMS_RECEIVED` receiver for privacy-first financial SMS sync & temporary live OTPs.
 *
 * - Immediately no-ops if `smsSyncEnabled` is false or `RECEIVE_SMS` is not granted.
 * - Concatenates multipart SMS segments per sender before running [SmsFilter.evaluate].
 * - Never forwards personal phone numbers; only forwards OTPs when `now < tempOtpUntilMs`.
 * - Uploads via [SmsSyncRepository.uploadLiveMessages] using [goAsync] so cold wakeups work.
 */
class SmsReceiver : BroadcastReceiver() {

    companion object {
        private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    }

    private data class GroupedSms(
        val sender: String,
        val body: StringBuilder,
        var receivedAtMs: Long,
    )

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != Telephony.Sms.Intents.SMS_RECEIVED_ACTION) return
        val appCtx = context.applicationContext

        if (!PlatformPrefs.smsSyncEnabled(appCtx)) return
        if (!SmsSyncRepository.hasReceivePermission(appCtx)) return

        val parts = runCatching { Telephony.Sms.Intents.getMessagesFromIntent(intent) }
            .getOrNull()
            ?.takeIf { it.isNotEmpty() }
            ?: return

        val nowMs = System.currentTimeMillis()
        var tempOtpUntilMs = PlatformPrefs.smsTempOtpUntilMs(appCtx)
        if (tempOtpUntilMs > 0L && nowMs >= tempOtpUntilMs) {
            tempOtpUntilMs = 0L
            PlatformPrefs.setSmsTempOtpUntilMs(appCtx, 0L)
            receiverScope.launch {
                runCatching {
                    (appCtx as? PcControlApp)?.container?.prefs?.setSmsTempOtpUntilMs(0L)
                }
            }
        }

        // Group multipart PDU segments by originating address so long bank messages stay intact
        val grouped = LinkedHashMap<String, GroupedSms>()
        for (part in parts) {
            val sender = part.displayOriginatingAddress?.trim().orEmpty()
            val bodyPart = part.displayMessageBody.orEmpty()
            val tsMs = part.timestampMillis.takeIf { it > 0L } ?: nowMs
            if (sender.isEmpty() && bodyPart.isEmpty()) continue

            val existing = grouped[sender]
            if (existing == null) {
                grouped[sender] = GroupedSms(
                    sender = sender,
                    body = StringBuilder(bodyPart),
                    receivedAtMs = tsMs,
                )
            } else {
                existing.body.append(bodyPart)
                if (tsMs < existing.receivedAtMs) {
                    existing.receivedAtMs = tsMs
                }
            }
        }

        val allowed = mutableListOf<SmsIngestItem>()
        for (msg in grouped.values) {
            val fullBody = msg.body.toString().trim()
            val decision = SmsFilter.evaluate(
                sender = msg.sender,
                body = fullBody,
                isLiveIncoming = true,
                tempOtpUntilMs = tempOtpUntilMs,
                nowMs = nowMs,
            )
            if (decision.allowed) {
                allowed.add(
                    SmsIngestItem(
                        sender = msg.sender,
                        body = fullBody,
                        receivedAtMs = msg.receivedAtMs,
                        isOtp = decision.isOtp,
                    ),
                )
            }
        }

        if (allowed.isEmpty()) return

        val pending = goAsync()
        receiverScope.launch {
            try {
                SmsSyncRepository.uploadLiveMessages(appCtx, allowed)
            } finally {
                pending.finish()
            }
        }
    }
}
