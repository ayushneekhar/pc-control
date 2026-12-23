package com.neekhar.pccontrol.core.platform

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.neekhar.pccontrol.feature.expenses.ConfirmExpenseRequest
import com.neekhar.pccontrol.feature.expenses.ConfirmExpenseResponse
import com.neekhar.pccontrol.feature.expenses.ExpensePushMeta
import com.neekhar.pccontrol.feature.expenses.ExpenseQuickLog
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

/**
 * Handles the "Log" action on expense notifications: confirms the pending expense on pc-api (self only, category
 * from merchant memory or the server's guess) without opening the app.
 *
 * Cashew can only be filled through its App Link, and Android 12+ blocks a receiver from starting an activity, so
 * the notification is replaced with one whose tap opens that link.
 */
class ExpenseLogReceiver : BroadcastReceiver() {
  companion object {
    const val ACTION_LOG_EXPENSE = "com.neekhar.pccontrol.ACTION_LOG_EXPENSE"
    const val EXTRA_NOTIF_TAG = "notif_tag"
    const val EXTRA_EXPENSE_ID = "expense_id"
    const val EXTRA_MERCHANT = "merchant"
    const val EXTRA_AMOUNT = "amount"
    const val EXTRA_ITEMIZED = "itemized"

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
    private val receiverScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
  }

  override fun onReceive(context: Context, intent: Intent) {
    if (intent.action != ACTION_LOG_EXPENSE) return
    val expenseId = intent.getLongExtra(EXTRA_EXPENSE_ID, 0L)
    val tag = intent.getStringExtra(EXTRA_NOTIF_TAG)
    if (expenseId <= 0L || tag.isNullOrEmpty()) return
    val expense = ExpensePushMeta(
      expenseId = expenseId,
      merchant = intent.getStringExtra(EXTRA_MERCHANT).orEmpty(),
      amount = intent.getStringExtra(EXTRA_AMOUNT).orEmpty(),
      itemized = intent.getBooleanExtra(EXTRA_ITEMIZED, false),
    )
    val appCtx = context.applicationContext
    val pending = goAsync()

    receiverScope.launch {
      try {
        PcNotifier.showExpenseLogging(appCtx, tag, expense)
        val payload = PlatformHttp.json.encodeToString(ConfirmExpenseRequest.serializer(), ExpenseQuickLog.request())
        val client = PlatformHttp.defaultClient.newBuilder()
          .connectTimeout(8, TimeUnit.SECONDS)
          .callTimeout(20, TimeUnit.SECONDS)
          .build()
        val request = PlatformHttp.apiRequestBuilder(appCtx, "/pc/api/expenses/$expenseId/confirm")
          .post(payload.toRequestBody(JSON_MEDIA))
          .header("Accept", "application/json")
          .build()

        client.newCall(request).execute().use { resp ->
          val raw = resp.body?.string().orEmpty()
          if (resp.isSuccessful) {
            val res = PlatformHttp.json.decodeFromString(ConfirmExpenseResponse.serializer(), raw)
            PcNotifier.showExpenseLogged(appCtx, tag, expense, ExpenseQuickLog.notice(res, expense.label))
          } else {
            // 404 / 409: gone, ignored or merged into another expense, so trying again cannot help.
            PcNotifier.showExpenseLogError(
              ctx = appCtx,
              tag = tag,
              expense = expense,
              errorText = serverMessage(raw) ?: "HTTP ${resp.code}",
              canRetry = resp.code != 404 && resp.code != 409,
            )
          }
        }
      } catch (e: Exception) {
        val msg = e.message?.take(120)?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
        PcNotifier.showExpenseLogError(appCtx, tag, expense, msg, canRetry = true)
      } finally {
        pending.finish()
      }
    }
  }

  private fun serverMessage(raw: String): String? = runCatching {
    val obj = PlatformHttp.json.parseToJsonElement(raw).jsonObject
    (obj["message"] ?: obj["error"])?.jsonPrimitive?.content?.take(160)?.takeIf { it.isNotBlank() }
  }.getOrNull()
}
