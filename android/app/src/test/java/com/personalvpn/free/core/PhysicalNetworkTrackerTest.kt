package com.personalvpn.free.core

import org.junit.Assert.*
import org.junit.Test

class PhysicalNetworkTrackerTest {
    @Test fun vpnIsNeverSelectedAndStaleLossDoesNotRemoveNewNetwork() {
        val state = PhysicalNetworkTracker<String>()
        assertTrue(state.available("wifi", false))
        assertFalse(state.available("vpn", true))
        assertTrue(state.isCurrent("wifi"))
        assertTrue(state.available("mobile", false))
        assertFalse(state.lost("wifi"))
        assertTrue(state.isCurrent("mobile"))
        assertTrue(state.lost("mobile"))
        assertFalse(state.isCurrent("mobile"))
    }
}
