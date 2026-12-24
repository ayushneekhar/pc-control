package com.neekhar.pccontrol.feature.expenses

import java.net.URI

/** Metadata pc-api attaches to a single-expense push (`_notify_new` in server/expenses/service.py). */
data class ExpensePushMeta(
    val expenseId: Long,
    val merchant: String,
    val amount: String,
    val itemized: Boolean,
) {
    /** "Blinkit ₹845", or "expense" when the push had no details. */
    val label: String get() = listOf(merchant, amount).filter { it.isNotBlank() }.joinToString(" ").ifEmpty { "expense" }

    /** A grocery order is normally split; say that the one-tap log is not. */
    val actionLabel: String get() = if (itemized) "Log (no split)" else "Log"

    companion object {
        fun fromFcmData(data: Map<String, String>): ExpensePushMeta? {
            if (data["cat"] != "expenses") return null
            val id = data["expense_id"]?.toLongOrNull()?.takeIf { it > 0L } ?: return null
            return ExpensePushMeta(
                expenseId = id,
                merchant = data["merchant"].orEmpty(),
                amount = data["amount"].orEmpty(),
                itemized = data["expense_kind"] == "itemized",
            )
        }
    }
}

object ExpenseQuickLog {
    private const val CASHEW_HOST = "cashewapp.web.app"

    /** Self-only, no Splitwise. Category and account are left to the server (memory, else its guess). */
    fun request(): ConfirmExpenseRequest = ConfirmExpenseRequest(members = listOf(ExpenseSplitMath.SELF))

    fun categoryLabel(category: String?, subcategory: String?): String? =
        category?.takeIf { it.isNotBlank() }?.let { c -> if (subcategory.isNullOrBlank()) c else "$c · $subcategory" }

    fun isCashewUrl(url: String?): Boolean {
        val uri = runCatching { URI(url.orEmpty()) }.getOrNull() ?: return false
        return uri.scheme == "https" && uri.host == CASHEW_HOST
    }
}
