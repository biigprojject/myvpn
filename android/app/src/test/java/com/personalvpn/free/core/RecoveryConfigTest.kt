package com.personalvpn.free.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class RecoveryConfigTest {
    private val link = "vless://11111111-2222-3333-4444-555555555555@203.0.113.7:443?security=tls&type=tcp#test"

    @Test fun everyAutoDnsChoiceStaysInsideTheTunnel() {
        for (mode in listOf(ConfigBuilder.MODE_FAST, ConfigBuilder.MODE_STABLE, ConfigBuilder.MODE_EMERGENCY)) {
            for (provider in listOf("cf", "google", "quad9")) {
                val root = JSONObject(ConfigBuilder.build(mode, null, listOf(link), dnsStage = 0, dnsServer = provider))
                val finalTag = root.getJSONObject("route").getString("final")
                assertNotEquals("direct", finalTag)
                val dns = root.getJSONObject("dns")
                assertEquals(ConfigBuilder.TAG_DNS_REMOTE, dns.getString("final"))
                val remote = dns.getJSONArray("servers").getJSONObject(1)
                assertEquals("https", remote.getString("type"))
                assertEquals(finalTag, remote.getString("detour"))
                assertEquals(mapOf("cf" to "1.1.1.1", "google" to "8.8.8.8", "quad9" to "9.9.9.9")[provider], remote.getString("server"))
            }
        }
    }

    @Test fun fastModeDoesNotUnconditionallyChangeTlsTransport() {
        fun tls(mode: String, aggressive: Boolean = false): JSONObject {
            val root = JSONObject(ConfigBuilder.build(mode, null, listOf(link), aggressive = aggressive))
            val out = root.getJSONArray("outbounds")
            val server = (0 until out.length()).map { out.getJSONObject(it) }.first { it.optString("tag") == "s0" }
            return server.getJSONObject("tls")
        }
        assertFalse(tls(ConfigBuilder.MODE_FAST).optBoolean("record_fragment"))
        assertTrue(tls(ConfigBuilder.MODE_FAST, true).optBoolean("record_fragment"))
        assertTrue(tls(ConfigBuilder.MODE_EMERGENCY).optBoolean("record_fragment"))
    }

    @Test fun emitRealConfigForCoreIntegration() {
        val dest = System.getenv("CORE_INTEGRATION_CONFIG") ?: return
        val loopback = "vless://11111111-2222-3333-4444-555555555555@127.0.0.1:19081?security=none&type=tcp"
        val json = ConfigBuilder.build(ConfigBuilder.MODE_FAST, null, listOf(loopback), dnsStage = 0)
        val file = java.io.File(dest)
        file.parentFile?.mkdirs()
        file.writeText(json)
        assertEquals("main", JSONObject(json).getJSONObject("route").getString("final"))
    }

    @Test fun localResolverOnlyWhenExplicitlySelected() {
        val root = JSONObject(ConfigBuilder.build(ConfigBuilder.MODE_FAST, null, listOf(link), dnsServer = "local"))
        assertEquals(ConfigBuilder.TAG_DNS_LOCAL, root.getJSONObject("dns").getString("final"))
    }
}
