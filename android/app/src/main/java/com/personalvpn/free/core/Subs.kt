package com.personalvpn.free.core

import android.content.Context
import com.personalvpn.free.R
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * Configs the user bought from another seller — a proper import pipeline,
 * not just a paste box:
 *
 *   • paste a subscription URL      → fetched, decoded (base64 or plain), parsed
 *   • paste raw share links         → one per line, or a base64 blob
 *   • deep-linked/QR imports        → same parsing rules, via MainActivity
 *
 * Imported configs are ALWAYS merged ahead of the free list — a paid server
 * is the user's own, trusted, usually-fast choice. They live in subs.json,
 * never in candidates.json, so list refreshes and app updates never wipe them.
 */
object Subs {

    const val KIND_SUB = "sub"
    const val KIND_LINKS = "links"

    data class Sub(
        val id: String,
        val name: String,
        val url: String,
        val kind: String,
        val links: List<String>,
        val addedAt: Long
    )

    private const val FILE = "subs.json"

    private fun file(ctx: Context) = File(ctx.filesDir, FILE)

    private fun arr(a: JSONArray?): List<String> =
        if (a == null) emptyList() else (0 until a.length()).map { a.getString(it) }.filter { it.isNotBlank() }

    fun load(ctx: Context): List<Sub> {
        val f = file(ctx)
        if (!f.exists()) return emptyList()
        return try {
            val arr = JSONArray(f.readText())
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                Sub(
                    id = o.getString("id"),
                    name = o.optString("name").ifBlank { "Subscription ${i + 1}" },
                    url = o.optString("url"),
                    kind = o.optString("kind").ifBlank { KIND_SUB },
                    links = arr(o.optJSONArray("links")),
                    addedAt = o.optLong("addedAt")
                )
            }
        } catch (e: Exception) {
            emptyList()
        }
    }

    private fun save(ctx: Context, subs: List<Sub>) {
        val arr = JSONArray()
        for (s in subs) {
            arr.put(
                JSONObject()
                    .put("id", s.id)
                    .put("name", s.name)
                    .put("url", s.url)
                    .put("kind", s.kind)
                    .put("links", JSONArray(s.links))
                    .put("addedAt", s.addedAt)
            )
        }
        file(ctx).writeText(arr.toString())
    }

    /** All imported links — deduplicated, order preserved. */
    fun links(ctx: Context): List<String> {
        val seen = HashSet<String>()
        val out = mutableListOf<String>()
        for (s in load(ctx)) for (l in s.links) if (seen.add(l)) out.add(l)
        return out
    }

    fun total(ctx: Context): Int = links(ctx).size

    fun count(ctx: Context): Int = load(ctx).size

    /**
     * Add from a pasted blob. http(s) → treated as a subscription URL;
     * anything else → raw links (one per line) or a base64 blob.
     * Returns the stored entry, or null when nothing importable was found.
     */
    fun add(ctx: Context, raw: String, log: (String) -> Unit): Sub? {
        val input = raw.trim()
        if (input.isEmpty()) return null
        val id = System.currentTimeMillis().toString(36) + "-" + (input.hashCode() and 0xffff).toString(16)
        val now = System.currentTimeMillis()

        if (input.startsWith("https://") || input.startsWith("http://")) {
            val links = try {
                Sources.fetchSubscription(input, log)
            } catch (e: Exception) {
                log("fetch failed: ${e.javaClass.simpleName} ${e.message ?: ""}")
                return null
            }
            if (links.isEmpty()) {
                log("subscription returned nothing usable")
                return null
            }
            log("subscription imported: ${links.size} configs")
            val s = Sub(id, nameFor(input), input, KIND_SUB, links, now)
            save(ctx, load(ctx) + s)
            return s
        }

        val links = Sources.parseLinks(Sources.decodeMaybeBase64(input), log)
        if (links.isEmpty()) {
            log("nothing importable in that text — paste share links or a subscription URL")
            return null
        }
        val s = Sub(id, "${ctx.getString(R.string.subs_imported_name)} ${load(ctx).size + 1}",
            input, KIND_LINKS, links, now)
        save(ctx, load(ctx) + s)
        log("imported ${links.size} configs")
        return s
    }

    /** Re-pull a URL subscription. Pasted-link sets stay exactly as they were. */
    fun refresh(ctx: Context, id: String, log: (String) -> Unit): Boolean {
        val subs = load(ctx).toMutableList()
        val i = subs.indexOfFirst { it.id == id }
        if (i < 0) return false
        val s = subs[i]
        if (s.kind != KIND_SUB) {
            log("pasted links stay as you entered them")
            return true
        }
        return try {
            val links = Sources.fetchSubscription(s.url, log)
            if (links.isEmpty()) {
                log("refresh of ${s.name}: nothing usable — keeping the previous list")
                false
            } else {
                subs[i] = s.copy(links = links)
                save(ctx, subs)
                log("refreshed ${s.name}: ${links.size} configs")
                true
            }
        } catch (e: Exception) {
            log("refresh of ${s.name} failed: ${e.javaClass.simpleName}")
            false
        }
    }

    fun remove(ctx: Context, id: String, log: (String) -> Unit): Boolean {
        val before = load(ctx)
        val after = before.filterNot { it.id == id }
        if (after.size == before.size) return false
        save(ctx, after)
        log("removed a subscription (${before.size - after.size})")
        return true
    }

    private fun nameFor(url: String): String {
        val host = url.substringAfter("://").substringBefore('/').removePrefix("www.")
        return host.ifBlank { "Subscription" }.take(48)
    }
}
