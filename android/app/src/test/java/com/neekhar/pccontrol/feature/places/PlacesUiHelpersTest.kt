package com.neekhar.pccontrol.feature.places

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PlacesUiHelpersTest {
    private fun photo(id: Long, itemId: Long?) = PlacePhoto(id, 1, "amrita", "Amrita", itemId = itemId, isCover = false,
        position = id.toInt(), url = "/photo/$id", thumbUrl = "/thumb/$id", createdAt = 1)

    @Test
    fun receiptKeepsEachDishsFirstPhotoAndSkipsUntagged() {
        val byItem = firstPhotoByItem(listOf(photo(1, null), photo(2, 91), photo(3, 92), photo(4, 91)))
        assertEquals(setOf(91L, 92L), byItem.keys)
        assertEquals(2L, byItem.getValue(91).id)
        assertEquals(3L, byItem.getValue(92).id)
        assertTrue(firstPhotoByItem(emptyList()).isEmpty())
    }

    @Test
    fun ticketNumbersArePaddedToFourDigits() {
        assertEquals("No. 0007", ticketNumber(7))
        assertEquals("No. 12345", ticketNumber(12345))
    }
}
