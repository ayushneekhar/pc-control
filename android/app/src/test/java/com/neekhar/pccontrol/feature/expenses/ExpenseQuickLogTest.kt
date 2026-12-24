package com.neekhar.pccontrol.feature.expenses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ExpenseQuickLogTest {
    private val cashew = "https://cashewapp.web.app/addTransaction?amount=-80.00"

    @Test
    fun pushMetaNeedsAnExpenseId() {
        val data = mapOf("cat" to "expenses", "expense_id" to "27", "merchant" to "Chai Point", "amount" to "₹80")
        val meta = ExpensePushMeta.fromFcmData(data)
        assertEquals(ExpensePushMeta(27L, "Chai Point", "₹80", itemized = false), meta)
        assertEquals("Chai Point ₹80", meta?.label)
        assertEquals("Log", meta?.actionLabel)
        assertEquals("Log (no split)", ExpensePushMeta.fromFcmData(data + ("expense_kind" to "itemized"))?.actionLabel)
        assertNull(ExpensePushMeta.fromFcmData(data - "expense_id"))
        assertNull(ExpensePushMeta.fromFcmData(data + ("expense_id" to "abc")))
        assertNull(ExpensePushMeta.fromFcmData(data + ("cat" to "chat")))
    }

    @Test
    fun quickLogLeavesCategoryAndWalletToServer() {
        assertEquals(ConfirmExpenseRequest(members = listOf(ExpenseSplitMath.SELF)), ExpenseQuickLog.request())
    }

    @Test
    fun onlyCashewHttpsLinksCanOpen() {
        assertTrue(ExpenseQuickLog.isCashewUrl(cashew))
        assertFalse(ExpenseQuickLog.isCashewUrl("https://cashewapp.web.app.evil.example/x"))
        assertFalse(ExpenseQuickLog.isCashewUrl("https://cashewapp.web.app@evil.example/x"))
        assertFalse(ExpenseQuickLog.isCashewUrl(null))
        assertFalse(ExpenseQuickLog.isCashewUrl("http://cashewapp.web.app/addTransaction"))
    }

    @Test
    fun untouchedDraftFollowsServerSuggestion() {
        val e = PendingExpense(id = 1L, category = "Dining", subcategory = "Lunch", categorySource = "keyword")
        assertTrue(e.categoryGuessed)
        val stale = ExpenseDraft(category = null, wallet = "CC")
        val fresh = ExpensesViewModel.refreshDraft(stale, e, null)
        assertEquals("Dining" to "Lunch", fresh.category to fresh.subcategory)
        assertEquals("CC", fresh.wallet)
        val edited = ExpenseDraft(category = "Cat", categoryEdited = true)
        assertEquals(edited, ExpensesViewModel.refreshDraft(edited, e, null))
        assertEquals("Dining", ExpensesViewModel.refreshDraft(null, e, null).category)
    }
}
