package com.personalvpn.free.core

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.URL
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

/**
 * Network helpers.
 *
 * The important rule here: a probe must never depend on the phone's own name
 * resolution.  When the VPN is up the system resolver is often hijacked into a
 * tunnel that is not answering yet, and then every *working* server would look
 * dead.  So the probes below either use an IP literal or ask the proxy itself
 * to resolve the name (InetSocketAddress.createUnresolved).
 *
 *  relayProbe()      can a TCP connection reach the far side at all?
 *  tlsProbe()        ... and can a real TLS handshake complete there?
 *  tunnelDnsProbe()  can the far side resolve a name for us?  (tunnel DNS)
 *  resolverOk()      can this phone resolve names without the tunnel?
 */
object Net {

    private const val TRACE_IP = "1.1.1.1"
    private const val NAME_HOST = "example.com"

    // Where the "does this server really work" tests point.  Both names are
    // resolved by the proxy, so no phone DNS is involved, and both are ordinary
    // HTTPS sites, so a server that blocks Cloudflare still passes.
    private val TLS_HOSTS = listOf("cp.cloudflare.com", "www.gstatic.com")
    private const val NO_CONTENT = "http://cp.cloudflare.com/generate_204"

    fun localProxy(): Proxy =
        Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", ConfigBuilder.MIXED_PORT))

    /**
     * The same port, spoken as SOCKS5.  java.net.Socket can only tunnel through
     * a SOCKS proxy: handing it an HTTP proxy throws IllegalArgumentException
     * instantly, which made every server look dead (fixed in 2.1).
     * The sing-box "mixed" inbound answers SOCKS5 and HTTP on one port.
     */
    private fun socksProxy(): Proxy =
        Proxy(Proxy.Type.SOCKS, InetSocketAddress("127.0.0.1", ConfigBuilder.MIXED_PORT))

    /** Last probe failure, shown in the log so a screenshot explains everything. */
    @Volatile var lastError: String = ""
        private set

    /** Is sing-box accepting connections?  A closed port is not a dead server. */
    fun proxyReady(timeoutMs: Int = 300): Boolean = try {
        Socket().use {
            it.connect(InetSocketAddress("127.0.0.1", ConfigBuilder.MIXED_PORT), timeoutMs)
            true
        }
    } catch (e: Exception) {
        false
    }

    // ---------------------------------------------------------------- sockets
    private fun connectViaProxy(host: String, port: Int, resolveLocally: Boolean, timeoutMs: Int): Socket {
        val socket = Socket(socksProxy())
        socket.soTimeout = timeoutMs
        socket.tcpNoDelay = true
        val target = if (resolveLocally) InetSocketAddress(host, port)
        else InetSocketAddress.createUnresolved(host, port)
        try {
            socket.connect(target, timeoutMs)
            return socket
        } catch (e: Exception) {
            runCatching { socket.close() }
            throw e
        }
    }

    /** A plain TCP connection through the tunnel.  IP first, then by name. */
    fun relayProbe(timeoutMs: Int = 5_000): Boolean {
        if (runCatching { connectViaProxy(TRACE_IP, 443, true, timeoutMs).close() }.isSuccess) return true
        return runCatching { connectViaProxy(TLS_HOSTS[0], 443, false, timeoutMs).close() }.isSuccess
    }

    /**
     * Test a real, certificate-validated TLS handshake through the proxy to an
     * IP literal. This avoids relying on the resolver we are diagnosing.
     */
    fun tlsProbe(timeoutMs: Int = 5_000, startIndex: Int = 0, maxTargets: Int = Int.MAX_VALUE): Boolean {
        val targets = listOf("1.1.1.1" to "cloudflare-dns.com", "8.8.8.8" to "dns.google")
        for ((ip, hostname) in orderedTargets(targets, startIndex, maxTargets)) {
            try {
                connectViaProxy(ip, 443, true, timeoutMs).use { raw ->
                    val factory = SSLSocketFactory.getDefault() as SSLSocketFactory
                    (factory.createSocket(raw, hostname, 443, true) as SSLSocket).use { tls ->
                        tls.soTimeout = timeoutMs
                        tls.sslParameters = tls.sslParameters.apply { endpointIdentificationAlgorithm = "HTTPS" }
                        tls.startHandshake()
                    }
                }
                lastError = ""
                return true
            } catch (e: Exception) {
                lastError = e.javaClass.simpleName
            }
        }
        return false
    }

    /** HTTPS 204 through the local proxy, including DNS and certificate checks. */
    fun tunnelDnsProbe(timeoutMs: Int = 6_000, startIndex: Int = 0, maxTargets: Int = Int.MAX_VALUE): Boolean {
        val targets = listOf(
            "https://cp.cloudflare.com/generate_204" to setOf(204),
            "https://www.gstatic.com/generate_204" to setOf(204),
            "https://www.microsoft.com/" to setOf(200, 301, 302)
        )
        for ((url, accepted) in orderedTargets(targets, startIndex, maxTargets)) {
            var conn: HttpURLConnection? = null
            try {
                conn = open(url, timeoutMs, true)
                conn.instanceFollowRedirects = false
                if (conn.responseCode in accepted) return true
            } catch (_: Exception) {
                // Try another endpoint; a failed probe alone does not prove a server is dead.
            } finally {
                conn?.disconnect()
            }
        }
        return false
    }

    internal fun <T> orderedTargets(targets: List<T>, startIndex: Int, maxTargets: Int): List<T> {
        if (targets.isEmpty() || maxTargets <= 0) return emptyList()
        val start = Math.floorMod(startIndex, targets.size)
        return (targets.drop(start) + targets.take(start)).take(maxTargets)
    }

    /** The phone's own resolver, with no tunnel involved. */
    fun resolverOk(): Boolean = try {
        InetAddress.getAllByName(NAME_HOST).isNotEmpty()
    } catch (e: Exception) {
        false
    }

    // ---------------------------------------------------------------- http
    private fun open(url: String, timeoutMs: Int, viaProxy: Boolean): HttpURLConnection {
        val conn = if (viaProxy) URL(url).openConnection(localProxy()) as HttpURLConnection
        else URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        // a Worker on a custom domain usually answers with a 301 first
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "Jungle VPN/4.0")
        return conn
    }

    /** "HTTP 204 140ms" or "ERR UnknownHostException 12ms" — never throws. */
    fun fetch(url: String, viaProxy: Boolean, timeoutMs: Int = 6_000): String {
        val t0 = System.currentTimeMillis()
        return try {
            val conn = open(url, timeoutMs, viaProxy)
            val code = conn.responseCode
            conn.disconnect()
            "HTTP $code ${System.currentTimeMillis() - t0}ms"
        } catch (e: Exception) {
            "ERR ${e.javaClass.simpleName} ${System.currentTimeMillis() - t0}ms"
        }
    }

    /** Kept for the health checks: tunnel + DNS, the way an app would feel it. */
    fun probe(timeoutMs: Int = 6_000): Boolean = tlsProbe(timeoutMs) && tunnelDnsProbe(timeoutMs)

    /** Exit IP as the outside world sees it.  The proxy resolves the name. */
    fun exitIp(timeoutMs: Int = 8_000): String? = try {
        val s = connectViaProxy("api.ipify.org", 80, false, timeoutMs)
        s.getOutputStream().write(
            "GET / HTTP/1.1\r\nHost: api.ipify.org\r\nConnection: close\r\nUser-Agent: JungleVPN\r\n\r\n"
                .toByteArray()
        )
        val text = s.getInputStream().readBytes().toString(Charsets.UTF_8)
        s.close()
        Regex("\\r\\n\\r\\n([0-9a-fA-F.:]+)").find(text)?.groupValues?.get(1)
    } catch (e: Exception) {
        null
    }

    /** Plain GET, no proxy — used to fetch the subscription before connecting. */
    fun getText(url: String, timeoutMs: Int = 20000): String {
        val conn = open(url, timeoutMs, false)
        return try {
            val stream: InputStream = if (conn.responseCode in 200..299) conn.inputStream
            else throw IllegalStateException("HTTP ${conn.responseCode}")
            stream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    /** Diagnostic probes are destination-specific; absence of a running proxy
     * is not evidence that DNS servers or relays are broken. */
    fun selfTest(): List<String> {
        val lines = mutableListOf<String>()
        lines += "1 phone HTTPS (Cloudflare) " + fetch("https://cp.cloudflare.com/generate_204", false)
        lines += "2 phone DNS (example.com) " + if (resolverOk()) "ok" else "FAILED"
        if (!proxyReady()) {
            lines += "3-6 tunnel checks NOT RUN — connect first (local proxy not running)"
            return lines
        }
        lines += "3 relay       " + if (relayProbe()) "ok" else "FAILED"
        lines += "4 TLS         " + if (tlsProbe()) "ok" else "FAILED"
        lines += "5 tunnel DNS  " + if (tunnelDnsProbe()) "ok" else "FAILED"
        lines += "6 exit IP     " + (exitIp() ?: "none")
        return lines
    }
}
