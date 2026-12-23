package com.neekhar.pccontrol.feature.expenses

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** Mirrors `GET /pc/api/expenses/pending` (server/expenses/service.py `expense_payload`). */
@Serializable
data class ExpenseItem(
    val id: Long = 0L,
    val name: String = "",
    val quantity: Int = 1,
    @SerialName("unit_label") val unitLabel: String = "",
    @SerialName("amount_paise") val amountPaise: Long = 0L,
    @SerialName("mrp_paise") val mrpPaise: Long? = null,
    val members: List<String> = emptyList(),
    val rule: String = "shared_3",
    val learned: Boolean = false,
)

@Serializable
data class ExpenseFee(
    val label: String = "",
    @SerialName("amount_paise") val amountPaise: Long = 0L,
)

@Serializable
data class PendingExpense(
    val id: Long = 0L,
    val kind: String = "simple",
    val source: String = "",
    @SerialName("source_label") val sourceLabel: String = "",
    val merchant: String = "",
    @SerialName("order_ref") val orderRef: String? = null,
    val title: String = "",
    @SerialName("occurred_at") val occurredAt: Long = 0L,
    @SerialName("total_paise") val totalPaise: Long = 0L,
    @SerialName("cashback_paise") val cashbackPaise: Long = 0L,
    @SerialName("refund_paise") val refundPaise: Long = 0L,
    @SerialName("net_paise") val netPaise: Long = 0L,
    val fees: List<ExpenseFee> = emptyList(),
    @SerialName("card_last4") val cardLast4: String? = null,
    @SerialName("payment_label") val paymentLabel: String? = null,
    @SerialName("merchant_raw") val merchantRaw: String? = null,
    val category: String? = null,
    val subcategory: String? = null,
    /** "memory", or "keyword" / "fallback" when the server guessed the category. */
    @SerialName("category_source") val categorySource: String? = null,
    val wallet: String = "Bank",
    val items: List<ExpenseItem> = emptyList(),
) {
    val isItemized: Boolean get() = kind == "itemized" && items.isNotEmpty()
    val creditsPaise: Long get() = cashbackPaise + refundPaise
    val categoryGuessed: Boolean get() = categorySource == "keyword" || categorySource == "fallback"
}

@Serializable
data class CollectorHealth(
    val source: String = "",
    val label: String = "",
    val status: String = "unknown",
    @SerialName("last_error") val lastError: String? = null,
    @SerialName("last_ok_at") val lastOkAt: Long? = null,
    val message: String = "",
    val actionable: Boolean = false,
)

@Serializable
data class ExpenseSyncState(
    val running: Boolean = false,
    @SerialName("started_at") val startedAt: Long? = null,
    @SerialName("finished_at") val finishedAt: Long? = null,
)

@Serializable
data class PendingExpensesResponse(
    val expenses: List<PendingExpense> = emptyList(),
    val health: List<CollectorHealth> = emptyList(),
    val sync: ExpenseSyncState = ExpenseSyncState(),
    val ts: Long = 0L,
)

@Serializable
data class ExpenseCategory(
    val name: String = "",
    val income: Boolean = false,
    val subcategories: List<String> = emptyList(),
)

@Serializable
data class ExpenseMember(
    val key: String = "",
    val name: String = "",
    @SerialName("splitwise_id") val splitwiseId: Long? = null,
)

@Serializable
data class SplitwiseMeta(
    val configured: Boolean = false,
    val mode: String = "none",
    @SerialName("group_id") val groupId: Long = 0L,
    @SerialName("group_name") val groupName: String = "Luxtay New",
    val status: String = "unknown",
    val error: String? = null,
)

@Serializable
data class ExpensesMetaResponse(
    val categories: List<ExpenseCategory> = emptyList(),
    val wallets: List<String> = emptyList(),
    val members: List<ExpenseMember> = emptyList(),
    @SerialName("self_member") val selfMember: String = "ayush",
    val splitwise: SplitwiseMeta = SplitwiseMeta(),
)

@Serializable
data class ConfirmItemAssignment(
    val id: Long,
    val members: List<String>,
)

@Serializable
data class ConfirmExpenseRequest(
    val items: List<ConfirmItemAssignment> = emptyList(),
    val members: List<String> = emptyList(),
    /** Null lets the server use merchant memory or its guess; a null [wallet] keeps the suggested account. */
    val category: String? = null,
    val subcategory: String? = null,
    val wallet: String? = null,
    val title: String? = null,
    @SerialName("post_to_splitwise") val postToSplitwise: Boolean = false,
)

@Serializable
data class SplitwiseResult(
    val posted: Boolean = false,
    @SerialName("expense_id") val expenseId: String? = null,
)

@Serializable
data class ConfirmExpenseResponse(
    val ok: Boolean = false,
    val id: Long = 0L,
    @SerialName("already_confirmed") val alreadyConfirmed: Boolean = false,
    val merchant: String? = null,
    val category: String? = null,
    val subcategory: String? = null,
    @SerialName("category_guessed") val categoryGuessed: Boolean = false,
    @SerialName("ayush_share_paise") val ayushSharePaise: Long? = null,
    @SerialName("cashew_url") val cashewUrl: String? = null,
    @SerialName("cashew_edit_url") val cashewEditUrl: String? = null,
    val splitwise: SplitwiseResult = SplitwiseResult(),
    val error: String? = null,
)

@Serializable
data class ExpenseSyncRequest(
    val sources: List<String>? = null,
)

@Serializable
data class ExpenseActionResponse(
    val ok: Boolean = false,
    val error: String? = null,
)
