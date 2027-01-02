package com.personalvpn.free.core

import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.system.Os
import android.system.OsConstants
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

@RunWith(AndroidJUnit4::class)
class DnsProtectServerTest {
    @Test fun nativeClientStartsOnAndroidAndProtectorRejectsFailedProtection() {
        val ctx = InstrumentationRegistry.getInstrumentation().targetContext
        val exe = File(ctx.applicationInfo.nativeLibraryDir, "libmasterdns.so")
        assertTrue("DNS engine executable missing", exe.isFile && exe.canExecute())
        val child = ProcessBuilder(exe.absolutePath, "-version").redirectErrorStream(true).start()
        child.outputStream.close()
        val version = child.inputStream.bufferedReader().use { it.readText() }
        assertEquals("DNS engine cannot run on Android: $version", 0, child.waitFor())
        assertTrue(version.contains("MasterDnsVPN"))

        val file = File(ctx.filesDir, "protect-test.sock")
        val grant = AtomicBoolean(true)
        val server = DnsProtectServer(file) { fd -> Os.fstat(fd); grant.get() }
        server.start()
        try {
            fun request(expected: Int) {
                val fd = Os.socket(OsConstants.AF_INET, OsConstants.SOCK_DGRAM, 0)
                try {
                    LocalSocket().use { peer ->
                        peer.connect(LocalSocketAddress(file.path, LocalSocketAddress.Namespace.FILESYSTEM))
                        peer.soTimeout = 5000
                        peer.setFileDescriptorsForSend(arrayOf(fd))
                        peer.outputStream.write(1)
                        assertEquals(expected, peer.inputStream.read())
                        Os.fstat(fd) // receiver closed only its duplicate
                    }
                } finally { Os.close(fd) }
            }
            request(1)
            grant.set(false)
            request(0)
        } finally { server.close() }
        assertFalse(file.exists())
    }
}
