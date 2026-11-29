package com.personalvpn.free.core

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

/**
 * Network helpers.
 *
 * There are two different health questions and they must not be mixed up:
 *  - probeTcp()  can a packet travel through the tunnel? (talks to an IP, no DNS)
 *  - probe()     does the tunnel plus name resolution work? (needs DNS)
 * Mixing them made a broken resolver look like a dead server.
 */
object Net {

    private const val TRACE = "http://1.1.1.1/cdn-cgi/trace"
    private const val NO_CONTENT = "http://cp.cloudflare.com/generate_204"

    fun localProxy(): Proxy =
        Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", ConfigBuilder.MIXED_PORT))

    private fun open(url: String, timeoutMs: Int, viaProxy: Boolean): HttpURLConnection {
        val conn = if (viaProxy) URL(url).openConnection(localProxy()) as HttpURLConnection
        else URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "JungleMan/1.5")
        return conn
    }

    /** "HTTP 200 140ms" or "ERR UnknownHostException …" — never throws. */
    fun fetch(url: String, viaProxy: Boolean, timeoutMs: Int = 6000): String {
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

    private fun ok(text: String): Boolean {
        val code = text.removePrefix("HTTP ").takeWhile { it.isDigit() }.toIntOrNull() ?: return false
        return code in 200..399
    }

    /**
     * Tunnel liveness, IP only — no DNS involved.  Any HTTP status counts:
     * the point here is that a request reached the far side and came back.
     */
    fun probeTcp(timeoutMs: Int = 6000): Boolean =
        fetch(TRACE, true, timeoutMs).startsWith("HTTP ")

    /** Tunnel + name resolution. */
    fun probe(timeoutMs: Int = 6000): Boolean = ok(fetch(NO_CONTENT, true, timeoutMs))

    /** Exit IP as the outside world sees it (through the tunnel). */
    fun exitIp(timeoutMs: Int = 8000): String? = try {
        val conn = open("http://api.ipify.org", timeoutMs, true)
        val text = conn.inputStream.bufferedReader().use { it.readText() }.trim()
        conn.disconnect()
        if (text.matches(Regex("[0-9a-fA-F.:]+"))) text else null
    } catch (e: Exception) {
        null
    }

    /** Plain GET, no proxy — for fetching subscriptions before the tunnel is up. */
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

    private fun resolver(): String {
        val t0 = System.currentTimeMillis()
        return try {
            val list = InetAddress.getAllByName("example.com")
            "${list.size} online ${System.currentTimeMillis() - t0}ms"
        } catch (e: Exception) {
            "ERR ${e.javaClass.simpleName}"
        }
    }

    /**
     * Six short lines that say exactly where the chain breaks. The app writes
     * them into the LOG panel, so a screenshot is enough to diagnose it.
     */
    fun selfTest(): List<String> = listOf(
        "1 phone internet  " + fetch(TRACE, false),
        "2 phone DNS       " + fetch(NO_CONTENT, false),
        "3 tunnel IP       " + fetch(TRACE, true),
        "4 tunnel DNS      " + fetch(NO_CONTENT, true),
        "5 resolver        " + resolver(),
        "6 exit IP         " + (exitIp() ?: "none")
    )
}
