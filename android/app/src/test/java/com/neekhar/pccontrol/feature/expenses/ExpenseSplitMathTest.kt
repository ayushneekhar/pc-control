package com.neekhar.pccontrol.feature.expenses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.random.Random

/** Same vectors as server/tests/test_expenses.py so the live summary matches the server split. */
class ExpenseSplitMathTest {
    private val all = ExpenseSplitMath.MEMBERS

    @Test
    fun sharedAndSelf() {
        assertEquals(mapOf("ayush" to 10000L, "shivam" to 10000L, "vansh" to 10000L),
            ExpenseSplitMath.computeShares(listOf(30000L to all), 30000L))
        assertEquals(mapOf("ayush" to 30000L, "shivam" to 0L, "vansh" to 0L),
            ExpenseSplitMath.computeShares(listOf(30000L to listOf("ayush")), 30000L))
    }

    @Test
    fun roundingGoesToEarliestMemberOnTies() {
        assertEquals(mapOf("ayush" to 3334L, "shivam" to 3333L, "vansh" to 3333L),
            ExpenseSplitMath.computeShares(listOf(10000L to all), 10000L))
        assertEquals(mapOf("ayush" to 1L, "shivam" to 1L, "vansh" to 0L),
            ExpenseSplitMath.computeShares(listOf(1L to all), 2L))
    }

    @Test
    fun feesAndRefundsProRata() {
        val items = listOf(30000L to all, 10000L to listOf("ayush"))
        assertEquals(mapOf("ayush" to 19650L, "shivam" to 9825L, "vansh" to 9825L),
            ExpenseSplitMath.computeShares(items, 39300L))
        val withRefund = ExpenseSplitMath.computeShares(items, 29300L)
        assertEquals(29300L, withRefund.values.sum())
        assertEquals(7325L, withRefund["shivam"])
        assertEquals(7325L, withRefund["vansh"])
    }

    @Test
    fun zeroSubtotalAndValidation() {
        val r = ExpenseSplitMath.computeShares(listOf(0L to all, 0L to listOf("ayush")), 600L)
        assertEquals(600L, r.values.sum())
        assertEquals(400L, r["ayush"])
        assertThrows(IllegalArgumentException::class.java) { ExpenseSplitMath.computeShares(emptyList(), 100L) }
        assertThrows(IllegalArgumentException::class.java) {
            ExpenseSplitMath.computeShares(listOf(100L to emptyList()), 100L)
        }
    }

    @Test
    fun randomBillsAlwaysReconcile() {
        val rnd = Random(42)
        val subsets = listOf(all, listOf("ayush"), listOf("ayush", "shivam"), listOf("shivam", "vansh"), listOf("vansh"))
        repeat(500) {
            val items = (1..rnd.nextInt(1, 12)).map { rnd.nextLong(0, 50000) to subsets[rnd.nextInt(subsets.size)] }
            val target = rnd.nextLong(1, 600000)
            val r = ExpenseSplitMath.computeShares(items, target)
            assertEquals(target, r.values.sum())
            assertTrue(r.values.all { it >= 0 })
        }
    }

    @Test
    fun rulesAndFormatting() {
        assertEquals("shared_3", ExpenseSplitMath.ruleFor(listOf("vansh", "ayush", "shivam")))
        assertEquals("self", ExpenseSplitMath.ruleFor(listOf("ayush")))
        assertEquals("custom", ExpenseSplitMath.ruleFor(listOf("shivam", "ayush")))
        assertEquals("₹945", ExpenseSplitMath.formatRupees(94500L))
        assertEquals("₹414.85", ExpenseSplitMath.formatRupees(41485L))
        assertEquals("₹12,34,567.89", ExpenseSplitMath.formatRupees(123456789L))
        assertEquals("-₹0.05", ExpenseSplitMath.formatRupees(-5L))
    }

    @Test
    fun sharesForExpenseKeepsCashbackAndDeductsOnlyRefunds() {
        val e = PendingExpense(
            id = 1, kind = "itemized", totalPaise = 94500, cashbackPaise = 10000,
            items = listOf(ExpenseItem(id = 10, amountPaise = 50000, members = all), ExpenseItem(id = 11, amountPaise = 44500, members = all)),
        )
        val shares = ExpenseSplitMath.sharesFor(e, mapOf(11L to listOf("ayush")), emptyList())
        assertEquals(94500L, shares.values.sum())
        assertEquals(ExpenseSplitMath.computeShares(listOf(50000L to all, 44500L to listOf("ayush")), 94500L), shares)
        val refunded = e.copy(refundPaise = 1234)
        assertEquals(93266L, ExpenseSplitMath.sharesFor(refunded, emptyMap(), emptyList()).values.sum())
        val simple = PendingExpense(id = 2, kind = "simple", totalPaise = 8000)
        assertEquals(8000L, ExpenseSplitMath.sharesFor(simple, emptyMap(), listOf("ayush"))["ayush"])
    }
}
