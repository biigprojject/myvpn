package com.personalvpn.free.core

import android.content.Context

/** Small SharedPreferences wrapper for everything that must survive restarts. */
object Prefs {
    private const val NAME = "personal_vpn"

    private fun sp(ctx: Context) = ctx.applicationContext.getSharedPreferences(NAME, Context.MODE_PRIVATE)

    // ---- own server
    fun ownLink(ctx: Context): String = sp(ctx).getString("own_link", "").orEmpty()
    fun setOwnLink(ctx: Context, link: String) = sp(ctx).edit().putString("own_link", link.trim()).apply()

    // ---- update bundle published by the GitHub Action
    fun updateUrl(ctx: Context): String = sp(ctx).getString("update_url", "").orEmpty()
    fun setUpdateUrl(ctx: Context, url: String) = sp(ctx).edit().putString("update_url", url.trim()).apply()

    // ---- mode
    fun mode(ctx: Context): String = sp(ctx).getString("mode", ConfigBuilder.MODE_FAST) ?: ConfigBuilder.MODE_FAST
    fun setMode(ctx: Context, mode: String) = sp(ctx).edit().putString("mode", mode).apply()

    // ---- stable mode: which candidate is pinned
    fun pinnedIndex(ctx: Context): Int = sp(ctx).getInt("pinned_index", 0)
    fun setPinnedIndex(ctx: Context, i: Int) = sp(ctx).edit().putInt("pinned_index", i).apply()

    // ---- emergency: harder fragmentation
    fun aggressive(ctx: Context): Boolean = sp(ctx).getBoolean("aggressive", false)
    fun setAggressive(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("aggressive", v).apply()

    // ---- per-customer plan, taken from the link the seller sends (#k=..&e=..)
    fun subKey(ctx: Context): String = sp(ctx).getString("sub_key", "").orEmpty()
    fun subExp(ctx: Context): String = sp(ctx).getString("sub_exp", "").orEmpty()
    fun setSub(ctx: Context, key: String, exp: String) =
        sp(ctx).edit().putString("sub_key", key).putString("sub_exp", exp).apply()

    // ---- last answer from the seller's allow-list: ok / revoked / expired
    fun planState(ctx: Context): String = sp(ctx).getString("plan_state", "").orEmpty()
    fun setPlanState(ctx: Context, v: String) =
        sp(ctx).edit().putString("plan_state", v).putLong("plan_checked", System.currentTimeMillis()).apply()
    fun planChecked(ctx: Context): Long = sp(ctx).getLong("plan_checked", 0L)

    // ---- stick to the server that works instead of hopping every minute
    fun sticky(ctx: Context): Boolean = sp(ctx).getBoolean("sticky", false)
    fun setSticky(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("sticky", v).apply()

    /** the server that was carrying traffic last time, tried first on reconnect */
    fun lastTag(ctx: Context): String = sp(ctx).getString("last_tag", "").orEmpty()
    fun setLastTag(ctx: Context, t: String) = sp(ctx).edit().putString("last_tag", t).apply()

    // ---- which DNS ladder step last worked (0 = DoH through the tunnel)
    fun dnsStage(ctx: Context): Int = sp(ctx).getInt("dns_stage", 0)
    fun setDnsStage(ctx: Context, v: Int) = sp(ctx).edit().putInt("dns_stage", v).apply()

    // ---- servers that already carried traffic for this exact list
    fun goodTags(ctx: Context): String = sp(ctx).getString("good_tags", "").orEmpty()
    fun goodHash(ctx: Context): Int = sp(ctx).getInt("good_hash", 0)
    fun setGood(ctx: Context, tags: String, hash: Int) =
        sp(ctx).edit().putString("good_tags", tags).putInt("good_hash", hash).apply()

    // ---- app language: "en" or "fa" (empty = follow the phone)
    fun language(ctx: Context): String = sp(ctx).getString("lang", "").orEmpty()
    fun setLanguage(ctx: Context, tag: String) = sp(ctx).edit().putString("lang", tag).apply()

    // ---- the seller's bot, learned from the Worker (/info)
    fun botHandle(ctx: Context): String = sp(ctx).getString("bot_handle", "").orEmpty()
    fun botHandleAt(ctx: Context): Long = sp(ctx).getLong("bot_handle_at", 0L)
    fun setBotHandle(ctx: Context, h: String) =
        sp(ctx).edit()
            .putString("bot_handle", h.trim().removePrefix("@"))
            .putLong("bot_handle_at", System.currentTimeMillis())
            .apply()

    // ---- the hard layer: a code is only trusted after the server confirmed it
    // verified_at = when /check last said "ok" for THIS code (0 = never online)
    fun verifiedAt(ctx: Context): Long = sp(ctx).getLong("verified_at", 0L)
    fun setVerifiedAt(ctx: Context, v: Long) = sp(ctx).edit().putLong("verified_at", v).apply()

    // list_code = which code the configs on this phone belong to
    fun listCode(ctx: Context): String = sp(ctx).getString("list_code", "").orEmpty()
    fun setListCode(ctx: Context, code: String) = sp(ctx).edit().putString("list_code", code.trim()).apply()

    // ---- which app version already ran here (an update wipes the old list)
    fun seenVersion(ctx: Context): Int = sp(ctx).getInt("seen_version", 0)
    fun setSeenVersion(ctx: Context, v: Int) = sp(ctx).edit().putInt("seen_version", v).apply()

    // ---- bookkeeping
    fun lastRefresh(ctx: Context): Long = sp(ctx).getLong("last_refresh", 0L)
    fun setLastRefresh(ctx: Context, v: Long) = sp(ctx).edit().putLong("last_refresh", v).apply()

    /** how many servers in the last update were not in the list before it */
    fun updAdded(ctx: Context): Int = sp(ctx).getInt("upd_added", 0)
    fun setUpdAdded(ctx: Context, v: Int) = sp(ctx).edit().putInt("upd_added", v).apply()

    // ---- 3 Pro: routing ("all" | "bypasslan" | "bypassiran")
    fun routing(ctx: Context): String = sp(ctx).getString("routing", "all") ?: "all"
    fun setRouting(ctx: Context, v: String) = sp(ctx).edit().putString("routing", v).apply()

    // ---- 3 Pro: per-app proxy ("off" | "allow" | "deny") + the package list
    fun appsMode(ctx: Context): String = sp(ctx).getString("apps_mode", "off") ?: "off"
    fun setAppsMode(ctx: Context, v: String) = sp(ctx).edit().putString("apps_mode", v).apply()
    fun apps(ctx: Context): List<String> =
        sp(ctx).getString("apps", "").orEmpty().split(',').filter { it.isNotBlank() }
    fun setApps(ctx: Context, list: List<String>) =
        sp(ctx).edit().putString("apps", list.joinToString(",")).apply()

    // ---- 3 Pro: pure-black (AMOLED) background
    fun amoled(ctx: Context): Boolean = sp(ctx).getBoolean("amoled", false)
    fun setAmoled(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("amoled", v).apply()

    // ---- 3 Pro: theme ("dark" | "amoled" | "light")
    fun theme(ctx: Context): String = sp(ctx).getString("theme", "dark") ?: "dark"
    fun setTheme(ctx: Context, v: String) = sp(ctx).edit().putString("theme", v).apply()

    // ---- 3 Pro: DNS server choice ("cf" | "google" | "quad9" | "local")
    fun dnsServer(ctx: Context): String = sp(ctx).getString("dns_server", "cf") ?: "cf"
    fun setDnsServer(ctx: Context, v: String) = sp(ctx).edit().putString("dns_server", v).apply()

    // ---- free era: no code required, everyone connects
    fun freeMode(ctx: Context): Boolean = sp(ctx).getBoolean("free_mode", true)
    fun setFreeMode(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("free_mode", v).apply()

    // ---- 3 Pro: multiplexing (mux) on the outbounds
    fun mux(ctx: Context): Boolean = sp(ctx).getBoolean("mux", false)
    fun setMux(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("mux", v).apply()
}
