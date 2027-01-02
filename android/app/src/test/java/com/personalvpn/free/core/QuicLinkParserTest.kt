package com.personalvpn.free.core

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class QuicLinkParserTest {
    private val hy2 = "hysteria2://test-password@127.0.0.1:19082?sni=localhost#test"
    private val tuic = "tuic://11111111-2222-3333-4444-555555555555:test-password@127.0.0.1:19083?sni=localhost&congestion_control=bbr#test"

    @Test fun parsesAndLabelsSupportedLinks() {
        val h = LinkParser.toOutbound(hy2, "s0")!!
        assertEquals("hysteria2", h.getString("type"))
        assertEquals("test-password", h.getString("password"))
        assertEquals("localhost", h.getJSONObject("tls").getString("server_name"))
        assertEquals("hysteria2", LinkParser.protocolOf(hy2.replace("hysteria2://", "hy2://")))
        val t = LinkParser.toOutbound(tuic, "s1")!!
        assertEquals("tuic", t.getString("type"))
        assertEquals("bbr", t.getString("congestion_control"))
        assertEquals("test-password", t.getString("password"))
        assertEquals(2, Sources.parseLinks("$hy2\n$tuic") {}.size)
    }

    @Test fun rejectsInvalidOrInsecureParameters() {
        assertNull(LinkParser.toOutbound("$hy2&insecure=1".replace("#test", ""), "s0"))
        assertNull(LinkParser.toOutbound(tuic.replace("bbr", "invalid"), "s0"))
        assertNull(LinkParser.toOutbound(hy2.replace("?sni", "?obfs=unknown&sni"), "s0"))
        assertNull(LinkParser.toOutbound(tuic.replace("11111111-2222-3333-4444-555555555555", "bad"), "s0"))
    }

    @Test fun emergencyAndMuxDoNotAddStreamOptionsToQuic() {
        val cfg = JSONObject(ConfigBuilder.build(ConfigBuilder.MODE_EMERGENCY, null, listOf(hy2, tuic), aggressive = true, mux = true))
        val outs = cfg.getJSONArray("outbounds")
        for (i in 0 until outs.length()) {
            val out = outs.getJSONObject(i)
            if (out.optString("type") !in setOf("hysteria2", "tuic")) continue
            assertFalse(out.has("multiplex"))
            assertFalse(out.getJSONObject("tls").has("fragment"))
            assertFalse(out.getJSONObject("tls").has("record_fragment"))
        }
    }

    @Test fun emitIntegrationFixtures() {
        val dest = System.getenv("CORE_INTEGRATION_CONFIG") ?: return
        val dir = java.io.File(dest).parentFile
        dir.mkdirs()
        for ((name, link) in listOf("hysteria2" to hy2, "tuic" to tuic)) {
            java.io.File(dir, "core-$name.json").writeText(ConfigBuilder.build(ConfigBuilder.MODE_FAST, null, listOf(link)))
        }
    }
}
