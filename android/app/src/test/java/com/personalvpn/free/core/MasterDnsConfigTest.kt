package com.personalvpn.free.core

import org.junit.Assert.*
import org.junit.Test

class MasterDnsConfigTest {
    private fun profile() = DnsTunnelProfile("masterdns", "test.example.invalid", "01".repeat(32), 5, listOf("192.0.2.2"))

    @Test fun generatesLocalProxyConfigWithProtectedSocketsAndResolverList() {
        val (config, resolvers) = MasterDnsConfig.create(profile(), "192.0.2.1\n192.0.2.1\nnot-ip", "/data/user/0/pkg/files/protect.sock")
        assertTrue(config.contains("FD_CONTROL_UNIX_SOCKET = \"/data/user/0/pkg/files/protect.sock\""))
        assertTrue(config.contains("DATA_ENCRYPTION_METHOD = 5"))
        assertTrue(config.contains("LISTEN_IP = \"127.0.0.1\""))
        assertEquals("192.0.2.1\n192.0.2.2\n", resolvers)
    }

    @Test fun rejectsMissingOrUnsafeProtectionAndUnsupportedProfiles() {
        for (socket in listOf("", "relative.sock", "/bad\"path", "/bad\npath")) {
            assertThrows(IllegalArgumentException::class.java) { MasterDnsConfig.create(profile(), "192.0.2.1", socket) }
        }
        val other = DnsTunnelProfile("cottendns", "test.example.invalid", "01".repeat(32), 5, emptyList())
        assertThrows(IllegalArgumentException::class.java) { MasterDnsConfig.create(other, "192.0.2.1", "/tmp/p.sock") }
    }
    @Test fun writeSyntheticConfigurationForControlledIntegration() {
        val target = System.getenv("MASTER_DNS_CONFIG") ?: return
        val fixture = DnsTunnelProfile("masterdns", "fixture.example.invalid", "01".repeat(32), 5, emptyList())
        val (config, resolvers) = MasterDnsConfig.create(fixture, "127.0.0.1", "/tmp/jungle-dns-protect.sock")
        java.io.File(target).apply { parentFile.mkdirs(); writeText(config) }
        java.io.File(target + ".resolvers").writeText(resolvers)
    }
}
