package com.personalvpn.free.core

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.net.VpnService
import android.os.ParcelFileDescriptor
import android.system.Os
import android.system.OsConstants
import java.io.Closeable
import java.io.File
import java.io.FileDescriptor
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/** A private, fail-closed FD protection endpoint for the upstream DNS client. */
internal class DnsProtectServer(
    private val path: File,
    private val protect: (FileDescriptor) -> Boolean
) : Closeable {
    private val active = AtomicBoolean(false)
    private var local: LocalSocket? = null
    private var server: LocalServerSocket? = null
    private var worker: Thread? = null

    fun start() {
        check(!active.get())
        check(path.isAbsolute && path.path.length <= 100)
        if (path.exists()) check(path.delete())
        val socket = LocalSocket(LocalSocket.SOCKET_STREAM)
        try {
            socket.bind(LocalSocketAddress(path.path, LocalSocketAddress.Namespace.FILESYSTEM))
            Os.chmod(path.path, 384) // 0600, the containing directory is private too.
            val listener = LocalServerSocket(socket.fileDescriptor)
            local = socket
            server = listener
            active.set(true)
            worker = thread(name = "dns-socket-protector", isDaemon = true) {
                while (active.get()) {
                    val peer = try { listener.accept() } catch (_: Exception) { break }
                    try {
                        peer.soTimeout = 5_000
                        val signal = peer.inputStream.read()
                        val fds = peer.ancillaryFileDescriptors ?: emptyArray()
                        var ok = false
                        try {
                            if (signal == 1 && fds.size == 1) ok = runCatching { protect(fds[0]) }.getOrDefault(false)
                        } finally {
                            fds.forEach { fd -> runCatching { Os.close(fd) } }
                        }
                        peer.outputStream.write(if (ok) 1 else 0)
                        peer.outputStream.flush()
                    } catch (_: Exception) {
                        // An invalid request receives no success response.
                    } finally {
                        runCatching { peer.close() }
                    }
                }
            }
        } catch (e: Exception) {
            runCatching { socket.close() }
            runCatching { path.delete() }
            throw e
        }
    }

    override fun close() {
        active.set(false)
        // LocalServerSocket(FileDescriptor) does not own the passed FD.
        local?.fileDescriptor?.let { runCatching { Os.shutdown(it, OsConstants.SHUT_RDWR) } }
        runCatching { local?.close() }
        runCatching { server?.close() }
        runCatching { worker?.join(1000) }
        local = null
        server = null
        worker = null
        runCatching { path.delete() }
    }
}

/** Owns the separate, pinned MasterDnsVPN client process and private files. */
internal class MasterDnsRuntime(private val vpn: VpnService) : Closeable {
    private val dir = File(vpn.filesDir, "dns-tunnel")
    private var process: Process? = null
    private var protector: DnsProtectServer? = null

    @Synchronized fun start(profile: DnsTunnelProfile, candidates: String) {
        check(process == null && protector == null)
        val exe = File(vpn.applicationInfo.nativeLibraryDir, "libmasterdns.so")
        check(exe.isFile && exe.canExecute()) { "DNS engine is not installed" }
        check(dir.isDirectory || dir.mkdirs())
        Os.chmod(dir.path, 448) // 0700
        val sock = File(dir, "protect.sock")
        val config = File(dir, "client.toml")
        val resolvers = File(dir, "resolvers.txt")
        val (configText, resolverText) = MasterDnsConfig.create(profile, candidates, sock.absolutePath)
        try {
            config.writeText(configText)
            Os.chmod(config.path, 384)
            resolvers.writeText(resolverText)
            Os.chmod(resolvers.path, 384)
            val fdProtector = DnsProtectServer(sock) { fd ->
                // protect(int) applies to the shared socket, not only this FD.
                ParcelFileDescriptor.dup(fd).use { vpn.protect(it.fd) }
            }
            protector = fdProtector
            fdProtector.start()
            process = ProcessBuilder(exe.absolutePath, "-config", config.absolutePath, "-resolvers", resolvers.absolutePath)
                .directory(dir)
                .redirectErrorStream(true)
                .redirectOutput(File("/dev/null"))
                .start().also { it.outputStream.close() }
            // The shared key is no longer needed by the Java process, but keep
            // the private file until the child has completed bootstrap.
        } catch (e: Exception) {
            close()
            throw e
        }
    }

    @Synchronized fun alive(): Boolean = process?.let { runCatching { it.exitValue(); false }.getOrDefault(true) } ?: false

    @Synchronized override fun close() {
        process?.let { child ->
            runCatching { child.destroy() }
            runCatching { if (!child.waitFor(2, TimeUnit.SECONDS)) child.destroyForcibly() }
        }
        process = null
        protector?.close()
        protector = null
        // Keys never enter logs, arguments, Git, or backup; remove runtime copies.
        runCatching { File(dir, "client.toml").delete() }
        runCatching { File(dir, "resolvers.txt").delete() }
    }
}
