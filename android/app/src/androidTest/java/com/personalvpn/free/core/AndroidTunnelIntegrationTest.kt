package com.personalvpn.free.core

import android.content.Context
import android.net.VpnService
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.net.InetSocketAddress
import java.net.Socket

/** A real Android VPN service, sing-box core and controlled local relay.
 * The relay is on the emulator host; this is not a mobile-operator test. */
@RunWith(AndroidJUnit4::class)
class AndroidTunnelIntegrationTest {
    @Test fun vpnStartsAndForwardsTrafficViaRelay() {
        val ctx: Context = InstrumentationRegistry.getInstrumentation().targetContext
        assertNull("VPN permission must be granted by CI before the test", VpnService.prepare(ctx))
        Prefs.setFreeMode(ctx, true)
        Prefs.setMode(ctx, ConfigBuilder.MODE_FAST)
        Prefs.setDnsServer(ctx, "cf")
        Prefs.setOwnLink(ctx, "")
        Prefs.setMux(ctx, false)
        val link = "vless://11111111-2222-3333-4444-555555555555@10.0.2.2:19081?security=none&type=tcp#ci-relay"
        Sources.save(ctx.filesDir, listOf(link))
        PvVpnService.start(ctx)
        try {
            val deadline = System.nanoTime() + 45_000_000_000L
            while (System.nanoTime() < deadline && (!Core.state.value.running || !Net.proxyReady())) {
                Thread.sleep(250)
            }
            assertTrue("VPN core not ready: ${Core.state.value.logs.joinToString(" | ")}", Core.state.value.running)
            assertTrue("TUN was not created", Core.state.value.logs.any { it.contains("tun ready") })
            val result = Socket().use { socket ->
                socket.connect(InetSocketAddress("127.0.0.1", ConfigBuilder.MIXED_PORT), 10_000)
                socket.soTimeout = 15_000
                socket.getOutputStream().write(
                    "GET http://10.0.2.2:19080/health HTTP/1.1\r\nHost: 10.0.2.2:19080\r\nConnection: close\r\n\r\n".toByteArray()
                )
                socket.getInputStream().bufferedReader().use { it.readText() }
            }
            assertTrue("Request did not cross the relay: $result", result.contains("ANDROID_RELAY_OK"))
        } finally {
            PvVpnService.stop(ctx)
        }
    }
}
