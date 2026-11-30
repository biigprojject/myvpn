package com.personalvpn.free.core

import android.content.Context

/**
 * The ONE place the app talks to. `assets/endpoint.txt` may hold
 * one address per line — the app tries them in order, so the seller can add a
 * backup domain in 10 seconds without a new APK:
 *
 *     https://my-bot.workers.dev
 *     https://backup.example.com
 *
 * Everything comes through here and only with a live code:
 *     GET <base>/check?code=…  -> {"state":"ok"|"revoked"|"expired"|"unknown","exp":…}
 *     GET <base>/sub?code=…    -> the config list, 403 without a live code
 *     GET <base>/info          -> {"bot":"…"} which bot sells this app
 */
object Endpoint {

    private const val ASSET = "endpoint.txt"
    private var bases: List<String> = emptyList()

    fun load(ctx: Context): List<String> {
        if (bases.isNotEmpty()) return bases
        bases = try {
            ctx.assets.open(ASSET).bufferedReader().use { r -> r.readText() }
                .lineSequence()
                .map { it.trim().trimEnd('/') }
                .filter { it.startsWith("https://") && !it.contains("PASTE-YOUR") }
                .filter { it.length > 12 }
                .distinct()
                .toList()
        } catch (e: Exception) {
            emptyList()
        }
        return bases
    }

    val configured: Boolean get() = bases.isNotEmpty()

    fun first(ctx: Context): String = load(ctx).firstOrNull().orEmpty()

    fun check(base: String, code: String) = "$base/check?code=$code"

    fun sub(base: String, code: String) = "$base/sub?code=$code"

    /** free era: the curated 5-server list, no code needed */
    fun free(base: String) = "$base/free"

    fun info(base: String) = "$base/info"
}
