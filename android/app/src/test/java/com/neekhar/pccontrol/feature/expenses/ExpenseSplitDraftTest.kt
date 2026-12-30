package com.neekhar.pccontrol.feature.expenses

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Flexible splits (any Splitwise friend, ÷N, custom ₹); vectors match server/tests/test_expenses.py. */
class ExpenseSplitDraftTest {
    private val district = PendingExpense(id = 7L, kind = "simple", merchant = "Districtdiningcybs", totalPaise = 160000L)
    private val configured = ExpensesMetaResponse(splitwise = SplitwiseMeta(configured = true, groupName = "Luxtay New"))

    @Test
    fun participantOrderPutsAyushFirstAndValidates() {
        assertEquals(
            listOf("ayush", "vansh", "sw:101", "sw:102"),
            ExpenseSplitMath.participantOrder(listOf("vansh", "sw:101"), listOf("SW:102", "ayush")),
        )
        listOf("bob", "sw:0", "sw:abc", "guest:0").forEach { bad ->
            assertThrows(IllegalArgumentException::class.java) { ExpenseSplitMath.participantOrder(listOf(bad)) }
        }
        assertTrue(ExpenseSplitMath.isGuest("guest:3"))
        assertFalse(ExpenseSplitMath.isGuest("sw:3"))
    }

    @Test
    fun equalSplitWithFriendsAndGuests() {
        val four = listOf("ayush", "sw:101", "sw:102", "sw:103")
        assertEquals(
            mapOf("ayush" to 40001L, "sw:101" to 40000L, "sw:102" to 40000L, "sw:103" to 40000L),
            ExpenseSplitMath.computeShares(listOf(160001L to four), 160001L, four),
        )
        val quick = ExpenseDraft(splitMode = SplitMode.Equal, splitCount = 4)
        assertEquals(listOf("ayush", "guest:1", "guest:2", "guest:3"), ExpenseSplitMath.equalMembers(quick))
        assertEquals(40000L, ExpenseSplitMath.sharesForDraft(district, quick)["ayush"])
        val withOmkar = quick.copy(participants = listOf("ayush", "sw:101"))
        assertEquals(listOf("ayush", "sw:101", "guest:1", "guest:2"), ExpenseSplitMath.equalMembers(withOmkar))
        // nobody picked and N below 2 still means two ways
        assertEquals(2, ExpenseSplitMath.equalMembers(quick.copy(splitCount = 1)).size)
    }

    @Test
    fun customSharesWithFriendsOrJustMyShare() {
        val friends = ExpenseDraft(
            participants = listOf("ayush", "sw:101", "sw:102"),
            splitMode = SplitMode.Custom,
            customShares = mapOf("sw:101" to "1,000", "sw:102" to "200.50"),
        )
        assertEquals(
            mapOf("ayush" to 39950L, "sw:101" to 100000L, "sw:102" to 20050L),
            ExpenseSplitMath.customShares(160000L, friends),
        )
        assertNull(ExpenseSplitMath.customShares(160000L, friends.copy(customShares = mapOf("sw:101" to "1700"))))
        val mine = ExpenseDraft(splitMode = SplitMode.Custom, customShares = mapOf("ayush" to "400"))
        assertTrue(ExpenseSplitMath.customEntersOwnShare(mine))
        assertEquals(mapOf("ayush" to 40000L, "guest:1" to 120000L), ExpenseSplitMath.customShares(160000L, mine))
        assertNull(ExpenseSplitMath.customShares(160000L, mine.copy(customShares = mapOf("ayush" to "1600.01"))))
        assertNull(ExpenseSplitMath.customShares(160000L, mine.copy(customShares = emptyMap())))
        val zeros = ExpenseSplitMath.sharesForDraft(district, mine.copy(customShares = mapOf("ayush" to "abc")))
        assertTrue(zeros.values.all { it == 0L })
    }

    @Test
    fun parseRupees() {
        assertEquals(40000L, ExpenseSplitMath.parseRupees("400"))
        assertEquals(40050L, ExpenseSplitMath.parseRupees("400.5"))
        assertEquals(120025L, ExpenseSplitMath.parseRupees("₹1,200.25"))
        assertEquals(40000L, ExpenseSplitMath.parseRupees(" 400. "))
        listOf("", "-5", "1.234", "abc", "1e3").forEach { assertNull(it, ExpenseSplitMath.parseRupees(it)) }
        assertEquals("400", ExpenseSplitMath.rupeesInput(40000L))
        assertEquals("400.05", ExpenseSplitMath.rupeesInput(40005L))
    }

    @Test
    fun requestForSimpleSplits() {
        val justMe = ExpensesViewModel.requestFor(district, ExpenseDraft(postToSplitwise = true), configured)
        assertEquals(listOf("ayush"), justMe.members)
        assertNull(justMe.participants)
        assertFalse(justMe.postToSplitwise)

        val friends = ExpenseDraft(
            participants = listOf("ayush", "sw:101", "sw:102", "sw:103"),
            names = mapOf("sw:101" to "Omkar", "sw:102" to "Kartik", "sw:103" to "Deva", "sw:999" to "Gone"),
            splitMode = SplitMode.Equal,
            splitCount = 4,
            postToSplitwise = true,
        )
        val equal = ExpensesViewModel.requestFor(district, friends, configured)
        assertEquals(friends.participants, equal.members)
        assertEquals(friends.participants, equal.participants)
        assertTrue(equal.postToSplitwise)
        assertNull(equal.shares)
        assertEquals(mapOf("sw:101" to "Omkar", "sw:102" to "Kartik", "sw:103" to "Deva"), equal.names)
        assertEquals("friends, no group", ExpensesViewModel.splitwiseGroupLabel(friends, ExpenseSplitMath.sharesForDraft(district, friends), configured))

        val guests = ExpensesViewModel.requestFor(district, ExpenseDraft(splitMode = SplitMode.Equal, splitCount = 4, postToSplitwise = true), configured)
        assertEquals(4, guests.members.size)
        assertFalse(guests.postToSplitwise) // guests are never posted

        val custom = ExpensesViewModel.requestFor(
            district,
            ExpenseDraft(participants = listOf("ayush", "shivam"), splitMode = SplitMode.Custom, customShares = mapOf("shivam" to "1200"), postToSplitwise = true),
            configured,
        )
        assertEquals(mapOf("ayush" to 40000L, "shivam" to 120000L), custom.shares)
        assertEquals(emptyList<String>(), custom.members)
        assertTrue(custom.postToSplitwise)
        assertNull(custom.names)
    }

    @Test
    fun itemizedParticipantsFollowTheSplit() {
        val e = PendingExpense(
            id = 1L, kind = "itemized", totalPaise = 30000L,
            items = listOf(
                ExpenseItem(id = 10L, amountPaise = 20000L, members = ExpenseSplitMath.MEMBERS),
                ExpenseItem(id = 11L, amountPaise = 10000L, members = listOf("ayush", "shivam")),
            ),
        )
        val d = ExpensesViewModel.draftFor(e, configured)
        assertEquals(ExpenseSplitMath.MEMBERS, d.participants)
        val withOmkar = ExpensesViewModel.withParticipants(d, d.participants + "sw:101", mapOf("sw:101" to "Omkar"))
        // the shared item is now ÷4; the custom one keeps its people
        assertEquals(listOf("ayush", "shivam", "vansh", "sw:101"), withOmkar.assignments[10L])
        assertEquals(listOf("ayush", "shivam"), withOmkar.assignments[11L])
        val shares = ExpenseSplitMath.sharesForDraft(e, withOmkar)
        assertEquals(30000L, shares.values.sum())
        assertEquals(5000L, shares["sw:101"])
        val req = ExpensesViewModel.requestFor(e, withOmkar.copy(groupId = 555001L, groupName = "Goa Trip"), configured)
        assertEquals(listOf("ayush", "shivam", "vansh", "sw:101"), req.participants)
        assertEquals(555001L, req.groupId)
        assertEquals(mapOf("sw:101" to "Omkar"), req.names)
        // back to the flat drops Omkar from every item
        val flat = ExpensesViewModel.withParticipants(withOmkar, ExpenseSplitMath.MEMBERS, withOmkar.names)
        assertEquals(ExpenseSplitMath.MEMBERS, flat.assignments[10L])
        assertEquals("Luxtay New", ExpensesViewModel.splitwiseGroupLabel(flat, ExpenseSplitMath.sharesForDraft(e, flat), configured))
    }
}
