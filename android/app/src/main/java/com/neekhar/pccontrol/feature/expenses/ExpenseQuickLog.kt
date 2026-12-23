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

/** What the notification says after a one-tap log. [cashewUrl] is null when nothing is left to add to Cashew. */
data class ExpenseLoggedNotice(val title: String, val body: String, val cashewUrl: String?)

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

    /**
     * Cashew has no server API: the entry only exists once its App Link is opened, so the notice never claims
     * that the expense is already in Cashew.
     */
    fun notice(res: ConfirmExpenseResponse, fallbackLabel: String): ExpenseLoggedNotice {
        val amount = res.ayushSharePaise?.takeIf { it > 0L }?.let { ExpenseSplitMath.formatRupees(it) }
        val label = res.merchant?.takeIf { it.isNotBlank() }
            ?.let { m -> if (amount == null) m else "$m $amount" }
            ?: fallbackLabel
        val category = categoryLabel(res.category, res.subcategory)
            ?.let { if (res.categoryGuessed) "$it (guess)" else it }
        val url = res.cashewUrl?.takeIf { isCashewUrl(it) }
        val next = when {
            url == null -> "Nothing to add to Cashew"
            res.alreadyConfirmed -> "Was already confirmed. Tap to add to Cashew if it isn't there yet"
            else -> "Tap to add to Cashew"
        }
        return ExpenseLoggedNotice(
            title = if (url == null) "Logged $label" else "Confirmed $label",
            body = listOfNotNull(category, next).joinToString(" · "),
            cashewUrl = url,
        )
    }
}
