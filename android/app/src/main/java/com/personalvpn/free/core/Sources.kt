package com.personalvpn.free.core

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

    /** Pulls the locked list. Nothing else can produce configs. */
    fun fetchLocked(url: String, log: (String) -> Unit): List<String> {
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
            log("${links.size} configs from the server (${unique.size} unique)")
            unique
        } catch (e: Exception) {
            log("server list failed: ${e.javaClass.simpleName} ${e.message ?: ""}")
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
