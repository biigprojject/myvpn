package com.personalvpn.free.core

import java.io.InputStream
import java.net.HttpURLConnection
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.URL

/** Network helpers: probes through the core's local mixed port, plus exit IP. */
object Net {

    fun localProxy(): Proxy =
        Proxy(Proxy.Type.HTTP, InetSocketAddress("127.0.0.1", ConfigBuilder.MIXED_PORT))

    private fun open(url: String, timeoutMs: Int, viaProxy: Boolean): HttpURLConnection {
        val conn = if (viaProxy) URL(url).openConnection(localProxy()) as HttpURLConnection
        else URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "PersonalVPN/1.0")
        return conn
    }

    /** True when a request actually gets through the tunnel. */
    fun probe(timeoutMs: Int = 6000): Boolean = try {
        val conn = open("http://cp.cloudflare.com/generate_204", timeoutMs, true)
        val code = conn.responseCode
        conn.disconnect()
        code in 200..399
    } catch (e: Exception) {
        false
    }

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
}
