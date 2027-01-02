package com.personalvpn.free.core

import android.util.Base64
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class DnsTunnelProfileTest {
    private fun link(engine: String, server: String, resolvers: String = "[\"192.0.2.1\"]"): String {
        val json = """{"schema":"whitedns.profile","version":1,"profile":{"engine":"$engine","resolvers":$resolvers,"server":$server}}"""
        return "$engine://" + Base64.encodeToString(json.toByteArray(), Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)
    }

    @Test fun masterProfileParsesWithoutExposingKey() {
        val key = "ab".repeat(32)
        val server = """{"domain":"unit.example.test","encryption_key":"$key","encryption_method":5}"""
        val p = DnsTunnelProfileParser.parse(link("masterdns", server))!!
        assertEquals("masterdns", p.engine)
        assertEquals("unit.example.test", p.domain)
        assertEquals(key, p.key)
        assertEquals(listOf("192.0.2.1"), p.resolvers)
        assertFalse(p.toString().contains(key))
        assertFalse(p.toString().contains(p.domain))
    }

    @Test fun soarAndCottenAreIdentifiedButUnsupportedKeysRejected() {
        val publicKey = Base64.encodeToString(ByteArray(32) { 1 }, Base64.NO_WRAP)
        val soar = """{"domain":"unit.example.test","public_key":"$publicKey"}"""
        assertEquals("soar", DnsTunnelProfileParser.parse(link("soar", soar))!!.engine)
        val cotten = """{"domain":"unit.example.test","encryption_key":"${"01".repeat(32)}","encryption_method":5}"""
        assertEquals("cottendns", DnsTunnelProfileParser.parse(link("cottendns", cotten))!!.engine)
        assertNull(DnsTunnelProfileParser.parse(link("masterdns", cotten.replace(":5", ":1"))))
        assertNull(DnsTunnelProfileParser.parse(link("soar", soar.replace("unit.example.test", "bad_domain"))))
        assertNull(DnsTunnelProfileParser.parse("masterdns://bad!!!"))
    }

    @Test fun resolverListIsBoundedValidatedAndDeduplicatedWithoutProbing() {
        assertEquals(listOf("192.0.2.1", "198.51.100.2"),
            DnsTunnelProfileParser.parseResolverList("192.0.2.1\ninvalid\n192.0.2.1\n198.51.100.2\n1.2.3.999\n"))
        assertTrue(DnsTunnelProfileParser.parseResolverList("1".repeat(65537)).isEmpty())
        assertNull(DnsTunnelProfileParser.parse(link("masterdns", """{"domain":"unit.example.test","encryption_key":"${"01".repeat(32)}","encryption_method":5}""", "[\"999.0.0.1\"]")))
    }
}
