package com.personalvpn.free.core

import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Fetches free public configs. Huge dumps (100k+ links) are sampled, small
 * curated lists are kept whole — same policy as the Windows app.
 */
object Sources {

    val DEFAULT = listOf(
        // pre-tested, latency-sorted lists (small, high quality)
        "https://raw.githubusercontent.com/mehrtat/vless-collector/main/sub.txt",
        "https://raw.githubusercontent.com/mehrtat/vless-collector/main/vless.txt",
        "https://raw.githubusercontent.com/VPNLK-online/VPNLK.online/main/configs/vmess-sub.txt",
        // big unfiltered dumps (sampled)
        "https://raw.githubusercontent.com/sevcator/5ubscrpt10n/main/protocols/vl.txt",
        "https://raw.githubusercontent.com/sevcator/5ubscrpt10n/main/protocols/vm.txt",
        "https://raw.githubusercontent.com/sevcator/5ubscrpt10n/main/protocols/tr.txt",
        "https://raw.githubusercontent.com/sevcator/5ubscrpt10n/main/protocols/ss.txt",
        "https://raw.githubusercontent.com/barry-far/V2ray-config/main/Splitted-By-Protocol/vless.txt",
        "https://raw.githubusercontent.com/barry-far/V2ray-config/main/Splitted-By-Protocol/vmess.txt"
    )

    private const val PER_SOURCE_CAP = 120
    private const val TOTAL_CAP = 300

    private fun httpText(url: String, timeoutMs: Int = 20000): String {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = timeoutMs
        conn.readTimeout = timeoutMs
        conn.setRequestProperty("User-Agent", "PersonalVPN/1.0")
        conn.instanceFollowRedirects = true
        return try {
            if (conn.responseCode !in 200..299) "" else conn.inputStream.bufferedReader().use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }

    private fun maybeBase64(text: String): String {
        val firstLine = text.lineSequence().firstOrNull()?.trim().orEmpty()
        if (firstLine.contains("://")) return text
        return try {
            val cleaned = text.trim().replace("\n", "").replace("\r", "")
            val padded = cleaned + "=".repeat((4 - cleaned.length % 4) % 4)
            val dec = String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
            if (dec.contains("://")) dec else text
        } catch (e: Exception) {
            text
        }
    }

    /** Downloads every source, dedups and samples. Returns share links. */
    fun fetchAll(log: (String) -> Unit): List<String> {
        val merged = mutableListOf<String>()
        for (url in DEFAULT) {
            try {
                val raw = httpText(url)
                if (raw.isEmpty()) {
                    log("empty source: ${url.substringAfterLast('/')}")
                    continue
                }
                val text = maybeBase64(raw)
                var links = pickBest(text)
                val found = links.size
                log("${url.substringAfterLast('/')}: $found configs")
                merged += links
            } catch (e: Exception) {
                log("Error: ${url.substringAfterLast('/')} (${e.javaClass.simpleName})")
            }
        }
        val seen = HashSet<String>()
        val deduped = ArrayList<String>()
        for (l in merged) {
            val ob = LinkParser.toOutbound(l, "t") ?: continue
            val key = ob.optString("type") + "|" + ob.optString("server") + "|" +
                ob.optInt("server_port") + "|" + ob.optString("uuid").ifEmpty { ob.optString("password") }
            if (!seen.add(key)) continue
            deduped += l
            if (deduped.size >= TOTAL_CAP * 3) break
        }
        val list = deduped
        return if (list.size > TOTAL_CAP) list.shuffled().take(TOTAL_CAP) else list
    }

    /**
     * A big dump holds 400k links and most of them are plain vmess over tcp,
     * which the mobile networks here cut within seconds.  Parsing all of them
     * costs seconds and memory, so keep the two families that actually survive
     * (Reality first, then TLS), and only fall back to a random sample when a
     * source has nothing better to offer.
     */
    private fun pickBest(text: String): List<String> {
        val lines = text.lineSequence().map { it.trim() }.filter { it.contains("://") }.toList()
        if (lines.isEmpty()) return emptyList()
        val reality = ArrayList<String>(PER_SOURCE_CAP)
        val tls = ArrayList<String>(PER_SOURCE_CAP)
        for (l in lines) {
            val low = l.lowercase()
            if (low.contains("reality")) {
                if (reality.size < PER_SOURCE_CAP) reality += l
            } else if (low.contains("security=tls") || low.contains("\"tls\":\"tls\"")) {
                if (tls.size < PER_SOURCE_CAP) tls += l
            }
            if (reality.size >= PER_SOURCE_CAP && tls.size >= PER_SOURCE_CAP) break
        }
        val chosen = if (reality.isEmpty() && tls.isEmpty()) {
            if (lines.size > 3000) lines.shuffled().take(3000) else lines
        } else {
            (reality + tls).shuffled()
        }
        return chosen.filter { LinkParser.toOutbound(it, "t") != null }.take(PER_SOURCE_CAP)
    }

    /**
     * Pulls the bundle the GitHub Action publishes (best.txt): already deep
     * tested and ranked, so the app can connect in seconds.
     */
    fun fetchBest(url: String, log: (String) -> Unit): List<String> {
        if (url.isBlank()) return emptyList()
        return try {
            val raw = httpText(url, timeoutMs = 25000)
            val links = raw.lineSequence()
                .map { it.trim() }
                .filter { it.contains("://") && LinkParser.toOutbound(it, "t") != null }
                .toList()
            val seen = HashSet<String>()
            val unique = links.filter { l ->
                val ob = LinkParser.toOutbound(l, "t") ?: return@filter false
                seen.add(
                    ob.optString("type") + "|" + ob.optString("server") + "|" +
                        ob.optInt("server_port") + "|" +
                        ob.optString("uuid").ifEmpty { ob.optString("password") }
                )
            }
            log("${links.size} configs fetched (${unique.size} unique)")
            unique
        } catch (e: Exception) {
            log("fetch failed: ${e.javaClass.simpleName}")
            emptyList()
        }
    }

    fun loadLinks(dir: File): List<String> = load(dir).mapNotNull { it.optString("link").ifBlank { null } }

    private fun storeFile(dir: File) = File(dir, "candidates.json")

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
        storeFile(dir).writeText(arr.toString())
    }

    fun load(dir: File): List<JSONObject> {
        val f = storeFile(dir)
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).map { arr.getJSONObject(it) }
        } catch (e: Exception) {
            emptyList()
        }
    }
}
