package com.personalvpn.free.core

import android.content.Context

/**
 * The ONE address the app knows.
 *
 * It is not written in Kotlin on purpose: it lives in `assets/endpoint.txt`,
 * a single line like
 *
 *     https://jungleman-bot.you.workers.dev
 *
 * so the seller can change it by uploading one small file — no code editing.
 * Everything the app needs comes through this Worker and only with a live code:
 *
 *     GET  <base>/check?code=…   -> {"state":"ok"|"revoked"|"expired"|"unknown","exp":"…"}
 *     GET  <base>/sub?code=…     -> the config list (plain text) or 403
 *
 * There is no public file to scrape: without a valid code the app gets nothing.
 */
object Endpoint {

    private const val ASSET = "endpoint.txt"
    private var base: String = ""

    fun load(ctx: Context): String {
        if (base.isNotBlank()) return base
        base = try {
            ctx.assets.open(ASSET).bufferedReader().use { r -> r.readText() }
                .lineSequence().map { it.trim() }
                .firstOrNull { it.startsWith("http") && !it.contains("PASTE-YOUR") } ?: ""
        } catch (e: Exception) {
            ""
        }.trimEnd('/')
        return base
    }

    val configured: Boolean get() = base.isNotBlank()

    fun check(code: String): String = "$base/check?code=$code"

    fun sub(code: String): String = "$base/sub?code=$code"

    /** Public info: which bot sells this app. Used by SUPPORT / RENEW. */
    fun info(): String = "$base/info"
}
