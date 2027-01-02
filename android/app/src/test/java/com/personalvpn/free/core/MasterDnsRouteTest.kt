package com.personalvpn.free.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class MasterDnsRouteTest {
    @Test fun routesTrafficAndEncryptedDnsThroughLocalSocks() {
        val root = JSONObject(ConfigBuilder.buildMasterDns("all", "off", emptyList(), "cf"))
        assertEquals("main", root.getJSONObject("route").getString("final"))
        val outbounds = root.getJSONArray("outbounds")
        val socks = (0 until outbounds.length()).map { outbounds.getJSONObject(it) }
            .single { it.optString("tag") == "dns-path" }
        assertEquals("socks", socks.getString("type"))
        assertEquals("127.0.0.1", socks.getString("server"))
        assertEquals(MasterDnsConfig.SOCKS_PORT, socks.getInt("server_port"))
        assertFalse(socks.has("multiplex"))
        val dns = root.getJSONObject("dns")
        val servers = dns.getJSONArray("servers")
        val remote = (0 until servers.length()).map { servers.getJSONObject(it) }
            .single { it.optString("tag") == ConfigBuilder.TAG_DNS_REMOTE }
        assertEquals("main", remote.getString("detour"))
    }
    @Test fun writeSyntheticRouteForControlledIntegration() {
        val target = System.getenv("MASTER_DNS_ROUTE") ?: return
        java.io.File(target).apply {
            parentFile.mkdirs()
            writeText(ConfigBuilder.buildMasterDns("all", "off", emptyList(), "cf"))
        }
    }
}
