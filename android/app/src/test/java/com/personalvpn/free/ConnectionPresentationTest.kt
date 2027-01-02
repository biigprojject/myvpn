package com.personalvpn.free

import org.junit.Assert.assertEquals
import org.junit.Test

class ConnectionPresentationTest {
    @Test fun checkingRemainsConnectingWhileServiceScans() {
        assertEquals(ConnectionPresentation.CONNECTING,
            connectionPresentation(true, false, "Checking connection…"))
    }

    @Test fun verifiedOnlineAndActualFailureAreDistinguished() {
        assertEquals(ConnectionPresentation.CONNECTED,
            connectionPresentation(true, false, "Online — emergency mode"))
        assertEquals(ConnectionPresentation.LIMITED,
            connectionPresentation(true, false, "No usable update — retrying cached servers"))
        assertEquals(ConnectionPresentation.DISCONNECTED,
            connectionPresentation(false, false, "Disconnected"))
        assertEquals(ConnectionPresentation.CONNECTING,
            connectionPresentation(false, true, "Connecting…"))
    }
}
