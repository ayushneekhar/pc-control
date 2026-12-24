package com.neekhar.pccontrol.core.platform

import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.lifecycle.lifecycleScope
import com.neekhar.pccontrol.feature.expenses.ConfirmExpenseRequest
import com.neekhar.pccontrol.feature.expenses.ConfirmExpenseResponse
import com.neekhar.pccontrol.feature.expenses.ExpensePushMeta
import com.neekhar.pccontrol.feature.expenses.ExpenseQuickLog
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import java.util.concurrent.TimeUnit

class ExpenseLogActivity : ComponentActivity() {
  companion object {
    const val ACTION_LOG_EXPENSE = "com.neekhar.pccontrol.ACTION_LOG_EXPENSE"
    const val EXTRA_NOTIF_TAG = "notif_tag"
    const val EXTRA_EXPENSE_ID = "expense_id"
    const val EXTRA_MERCHANT = "merchant"
    const val EXTRA_AMOUNT = "amount"
    const val EXTRA_ITEMIZED = "itemized"

    private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val expenseId = intent.getLongExtra(EXTRA_EXPENSE_ID, 0L)
    val tag = intent.getStringExtra(EXTRA_NOTIF_TAG)
    if (intent.action != ACTION_LOG_EXPENSE || expenseId <= 0L || tag.isNullOrEmpty()) return finish()
    val expense = ExpensePushMeta(
      expenseId = expenseId,
      merchant = intent.getStringExtra(EXTRA_MERCHANT).orEmpty(),
      amount = intent.getStringExtra(EXTRA_AMOUNT).orEmpty(),
      itemized = intent.getBooleanExtra(EXTRA_ITEMIZED, false),
    )
    lifecycleScope.launch {
      try {
        val result = try {
          withContext(Dispatchers.IO) { confirm(expenseId) }
        } catch (e: CancellationException) {
          throw e
        } catch (e: Exception) {
          val msg = e.message?.take(120)?.takeIf { it.isNotBlank() } ?: e.javaClass.simpleName
          PcNotifier.showExpenseLogError(applicationContext, tag, expense, msg, canRetry = true)
          return@launch
        }
        if (!result.ok) {
          PcNotifier.showExpenseLogError(
            applicationContext, tag, expense, result.error ?: "Confirmation failed", result.canRetry,
          )
          return@launch
        }
        PcNotifier.cancelExpense(applicationContext, tag)
        openCashew(result.url)
      } finally {
        finish()
      }
    }
  }

  private fun openCashew(url: String?) {
    if (url.isNullOrBlank()) {
      Toast.makeText(this, "Logged", Toast.LENGTH_SHORT).show()
      return
    }
    if (ExpenseQuickLog.isCashewUrl(url)) {
      // Avoid sending expense details to a browser if Cashew isn't installed.
      val view = Intent(Intent.ACTION_VIEW, Uri.parse(url))
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_REQUIRE_NON_BROWSER)
      try {
        startActivity(view)
        return
      } catch (_: RuntimeException) {
        // The expense is still confirmed even if the app link failed.
      }
    }
    Toast.makeText(this, "Confirmed, but couldn't open Cashew", Toast.LENGTH_LONG).show()
  }

  private data class Confirmation(
    val ok: Boolean,
    val url: String? = null,
    val error: String? = null,
    val canRetry: Boolean = true,
  )

  private fun confirm(expenseId: Long): Confirmation {
    val payload = PlatformHttp.json.encodeToString(ConfirmExpenseRequest.serializer(), ExpenseQuickLog.request())
    val client = PlatformHttp.defaultClient.newBuilder()
      .connectTimeout(8, TimeUnit.SECONDS)
      .callTimeout(20, TimeUnit.SECONDS)
      .build()
    val request = PlatformHttp.apiRequestBuilder(applicationContext, "/pc/api/expenses/$expenseId/confirm")
      .post(payload.toRequestBody(JSON_MEDIA))
      .header("Accept", "application/json")
      .build()

    return client.newCall(request).execute().use { resp ->
      val raw = resp.body?.string().orEmpty()
      if (resp.isSuccessful) {
        val res = PlatformHttp.json.decodeFromString(ConfirmExpenseResponse.serializer(), raw)
        Confirmation(res.ok, res.cashewUrl, res.error)
      } else {
        Confirmation(
          ok = false,
          error = serverMessage(raw) ?: "HTTP ${resp.code}",
          canRetry = resp.code != 404 && resp.code != 409,
        )
      }
    }
  }

  private fun serverMessage(raw: String): String? = runCatching {
    val obj = PlatformHttp.json.parseToJsonElement(raw).jsonObject
    (obj["message"] ?: obj["error"])?.jsonPrimitive?.content?.take(160)?.takeIf { it.isNotBlank() }
  }.getOrNull()
}
