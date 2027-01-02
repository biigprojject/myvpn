package com.personalvpn.free.core

import android.util.Base64
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SourcesRecoveryTest {
    private val first = "vless://11111111-2222-3333-4444-555555555555@203.0.113.7:443?security=tls&type=ws&path=%2Fa#first"
    private val second = "vless://11111111-2222-3333-4444-555555555555@203.0.113.7:443?security=tls&type=ws&path=%2Fb#second"

    @Test fun multilineBase64SubscriptionIsDecoded() {
        val text = "$first\n$second\n"
        val encoded = Base64.encodeToString(text.toByteArray(), Base64.DEFAULT)
        assertTrue(encoded.contains('\n'))
        assertEquals(text, Sources.decodeMaybeBase64(encoded))
        assertEquals(2, Sources.parseLinks(Sources.decodeMaybeBase64(encoded)) {}.size)
    }

    @Test fun sameHostButDifferentTransportsAreNotDiscarded() {
        val parsed = Sources.parseLinks("$first\n$second\n$first") {}
        assertEquals(2, parsed.size)
    }

    @Test fun fallbackSkipsFailuresDecodesAndStopsAtFirstUsableSource() {
        val calls = mutableListOf<String>()
        val encoded = Base64.encodeToString("$first\n$second".toByteArray(), Base64.DEFAULT)
        val result = Sources.firstUsableSource(listOf("one", "two", "three"), {}) { url ->
            calls += url
            when (url) {
                "one" -> throw java.io.IOException("offline")
                "two" -> encoded
                else -> error("must stop once usable configs are found")
            }
        }
        assertEquals(listOf("one", "two"), calls)
        assertEquals(listOf(first, second), result)
    }

    @Test fun plainAndInvalidTextRemainUnchanged() {
        assertEquals(first, Sources.decodeMaybeBase64(first))
        assertEquals("not base64!", Sources.decodeMaybeBase64("not base64!"))
    }
}
