package com.neekhar.pccontrol.navigation

import com.neekhar.pccontrol.feature.auth.AuthCapabilities
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemberNavigationTest {

    @Test
    fun memberTabsAreHomeChatJobsSettings() {
        assertEquals(
            listOf(PcBottomTab.Home, PcBottomTab.Chat, PcBottomTab.Jobs, PcBottomTab.Settings),
            PcBottomTab.MEMBER_TABS,
        )
        assertEquals(
            listOf(PcBottomTab.Home, PcBottomTab.System, PcBottomTab.Chat, PcBottomTab.Root, PcBottomTab.Settings),
            PcBottomTab.ADMIN_TABS,
        )
        assertTrue(AuthCapabilities.MEMBER_DEFAULT.chat)
    }

    @Test
    fun coerceMemberRoute_allowsChatAndStillBlocksAdminScreens() {
        assertEquals(PcRoute.Chat, coerceMemberRoute(PcRoute.Chat, "amrita"))
        assertEquals(PcRoute.Home, coerceMemberRoute(PcRoute.AgentSettings, "amrita"))
        assertEquals(PcRoute.Home, coerceMemberRoute(PcRoute.System(initialTab = "vitals"), "amrita"))
    }
}
