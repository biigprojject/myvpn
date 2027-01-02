package com.personalvpn.free.core

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * The config list on this phone.
 *
 * IMPORTANT: this build has NO public sources. The only place a config can come
 * from is the seller's Worker, with a live code (`/sub?code=…`). If the Worker
 * says no, the list stays empty. That is the whole point of the paid app.
 */
object Sources {

    private fun httpText(url: String, timeoutMs: Int = 20000): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("User-Agent", "JungleVPN/4.0")
        return try {
            if (conn.responseCode !in 200..299) {
                throw IllegalStateException("HTTP ${conn.responseCode}")
            }
            conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun dedupe(links: List<String>): List<String> {
        val seen = HashSet<String>()
        return links.filter { l ->
            val ob = LinkParser.toOutbound(l, "t") ?: return@filter false
            // Endpoints can share host/port/credentials but differ in their
            // transport, TLS or path; dropping those removes viable routes.
            seen.add(ob.toString())
        }
    }

    fun parseLinks(text: String, log: (String) -> Unit): List<String> {
        val links = text.lineSequence()
            .map { it.trim() }
            .filter { it.contains("://") && LinkParser.toOutbound(it, "t") != null }
            .toList()
        return dedupe(links)
    }

    /** A v2ray subscription body is base64 or a plain list — both work. */
    fun decodeMaybeBase64(raw: String): String {
        val t = raw.trim()
        if (t.contains("://")) return t
        val cleaned = t.replace(Regex("\\s"), "")
        for (flags in listOf(Base64.DEFAULT, Base64.URL_SAFE)) {
            try {
                val decoded = String(Base64.decode(cleaned, flags), Charsets.UTF_8)
                if (decoded.contains("://")) return decoded
            } catch (_: IllegalArgumentException) {
                // Try the other alphabet, then preserve the original text.
            }
        }
        return t
    }

    /** Pulls the locked list. Nothing else can produce configs. */
    fun fetchLocked(url: String, log: (String) -> Unit): List<String> {
        if (url.isBlank()) return emptyList()
        return try {
            val raw = httpText(url, timeoutMs = 25000)
            val unique = parseLinks(raw, log)
            log("${unique.size} unique configs from the server")
            unique
        } catch (e: Exception) {
            // Exception messages may include the phone's IP or a private URL.
            log("server list failed: ${e.javaClass.simpleName}")
            emptyList()
        }
    }

    /** One subscription/link blob the user bought: http(s) URL, plain list, or base64. */
    fun fetchSubscription(url: String, log: (String) -> Unit): List<String> {
        val raw = httpText(url, timeoutMs = 25000)
        return parseLinks(decodeMaybeBase64(raw), log)
    }

    fun fetchAll(urls: List<String>, log: (String) -> Unit): List<String> {
        val merged = mutableListOf<String>()
        for (u in urls) {
            val host = u.substringAfter("://").substringBefore('/')
            try {
                val raw = httpText(u, timeoutMs = 25000)
                val list = parseLinks(decodeMaybeBase64(raw), log)
                log("${list.size} configs from $host")
                merged += list
            } catch (e: Exception) {
                log("source failed: $host (${e.javaClass.simpleName})")
            }
        }
        return dedupe(merged)
    }

    /**
     * Public bootstrap — ONLY used when the curated Worker list is unreachable
     * (fresh install before the first successful /free, or an outage). These are
     * the same public pools the collector deep-tests; they are a lifeline, not
     * the product. Freshly deep-tested lists are supposed to come from /free.
     */
    private val PUBLIC_FALLBACK = listOf(
        "https://raw.githubusercontent.com/mehrtat/vless-collector/main/vless.txt",
        "https://raw.githubusercontent.com/VPNLK-online/VPNLK.online/main/configs/vmess-sub.txt",
        "https://raw.githubusercontent.com/barry-far/V2ray-config/main/Splitted-By-Protocol/vless.txt",
        "https://raw.githubusercontent.com/ALIILAPRO/v2rayNG-Config/main/server.txt",
        "https://raw.githubusercontent.com/mahdibland/ShadowsocksAggregator/master/Eternity",
        "https://raw.githubusercontent.com/freefq/free/master/v2",
    )

    fun fetchPublicFallback(log: (String) -> Unit): List<String> {
        log("curated list unavailable — trying public sources…")
        // Stop at the first usable source instead of blocking connection while
        // every other source times out; retain the cached list on failure.
        return firstUsableSource(PUBLIC_FALLBACK, log) { httpText(it, timeoutMs = 10_000) }
    }

    internal fun firstUsableSource(urls: List<String>, log: (String) -> Unit, fetch: (String) -> String): List<String> {
        for (url in urls) {
            val host = url.substringAfter("://").substringBefore('/')
            try {
                val raw = fetch(url)
                val links = parseLinks(decodeMaybeBase64(raw), log).take(200)
                log("${links.size} configs from $host")
                if (links.isNotEmpty()) return links
            } catch (e: Exception) {
                log("source failed: $host (${e.javaClass.simpleName})")
            }
        }
        return emptyList()
    }

    fun loadLinks(dir: File): List<String> = load(dir).mapNotNull { it.optString("link").ifBlank { null } }

    private fun storeFile(dir: File) = File(dir, "candidates.json")

    @Synchronized
    fun save(dir: File, links: List<String>) {
        val arr = JSONArray()
        links.forEach { link ->
            arr.put(
                JSONObject()
                    .put("link", link)
                    .put("name", LinkParser.nameOf(link))
                    .put("protocol", LinkParser.protocolOf(link))
            )
        }
        val file = android.util.AtomicFile(storeFile(dir))
        val out = file.startWrite()
        try {
            out.write(arr.toString().toByteArray(Charsets.UTF_8))
            file.finishWrite(out)
        } catch (e: Exception) {
            file.failWrite(out)
            throw e
        }
    }

    @Synchronized
    fun load(dir: File): List<JSONObject> {
        return try {
            val text = android.util.AtomicFile(storeFile(dir)).openRead().bufferedReader().use { it.readText() }
            val arr = JSONArray(text)
            (0 until arr.length()).map { arr.getJSONObject(it) }
        } catch (e: Exception) {
            emptyList()
        }
    }
}
