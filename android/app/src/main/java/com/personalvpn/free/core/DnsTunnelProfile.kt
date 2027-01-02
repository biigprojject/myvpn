package com.personalvpn.free.core

import android.util.Base64
import org.json.JSONObject
import java.util.Locale

/** A parsed profile is not a working connection. Never put its contents in logs. */
internal class DnsTunnelProfile(
    val engine: String,
    val domain: String,
    val key: String,
    val encryptionMethod: Int?,
    val resolvers: List<String>
) {
    override fun toString(): String = "DnsTunnelProfile(engine=$engine, redacted)"
}

/** Bounded validation only: importing a profile does not start a tunnel. */
internal object DnsTunnelProfileParser {
    private const val MAX_LINK_LENGTH = 8192
    private val label = Regex("[a-zA-Z0-9](?:[a-zA-Z0-9-]{0,61}[a-zA-Z0-9])?")
    private val hexKey = Regex("[a-fA-F0-9]{64}")

    fun parse(input: String): DnsTunnelProfile? {
        val link = input.trim()
        if (link.length !in 1..MAX_LINK_LENGTH) return null
        val sep = link.indexOf("://")
        if (sep < 0) return null
        val engine = link.substring(0, sep).lowercase(Locale.ROOT)
        if (engine !in setOf("masterdns", "cottendns", "soar")) return null
        val payload = link.substring(sep + 3)
        if (!payload.matches(Regex("[A-Za-z0-9_+/=-]+"))) return null
        return try {
            val normal = payload.replace('-', '+').replace('_', '/')
            val bytes = Base64.decode(normal + "=".repeat((4 - normal.length % 4) % 4), Base64.DEFAULT)
            val root = JSONObject(String(bytes, Charsets.UTF_8))
            if (root.optString("schema") != "whitedns.profile" || root.optInt("version", -1) != 1) return null
            val profile = root.getJSONObject("profile")
            val declared = profile.optString("engine")
            if (declared.isNotBlank() && declared != engine) return null
            val server = profile.getJSONObject("server")
            val domain = server.optString("domain").trimEnd('.')
            if (!validDomain(domain)) return null
            val key = if (engine == "soar") server.optString("public_key") else server.optString("encryption_key")
            val method: Int? = if (engine == "soar") null else server.optInt("encryption_method", -1)
            if (engine == "soar") {
                if (Base64.decode(key, Base64.DEFAULT).size != 32) return null
            } else if (method != 5 || !hexKey.matches(key)) {
                // Only the explicit AES-256 profile type is accepted here;
                // do not silently downgrade or reinterpret an unknown method.
                return null
            }
            val resolverArray = profile.optJSONArray("resolvers")
            if (resolverArray != null && resolverArray.length() > 256) return null
            val resolvers = mutableListOf<String>()
            if (resolverArray != null) for (i in 0 until resolverArray.length()) {
                val value = resolverArray.optString(i, "")
                if (!isIpv4(value)) return null
                if (value !in resolvers) resolvers.add(value)
            }
            DnsTunnelProfile(engine, domain, key, method, resolvers)
        } catch (_: Exception) {
            null
        }
    }

    private fun validDomain(domain: String): Boolean =
        domain.length in 1..253 && domain.split('.').let { parts ->
            parts.size >= 2 && parts.all { label.matches(it) }
        }

    internal fun isIpv4(value: String): Boolean {
        val parts = value.split('.')
        return parts.size == 4 && parts.all {
            it.isNotEmpty() && it.length <= 3 && it.all { c -> c in '0'..'9' } &&
                (it.length == 1 || it[0] != '0') && (it.toIntOrNull() ?: 256) <= 255
        }
    }

    /** Public resolver lists are untrusted; no packets are sent by this parser. */
    fun parseResolverList(input: String): List<String> {
        if (input.length > 64 * 1024) return emptyList()
        val result = LinkedHashSet<String>()
        for (line in input.lineSequence()) {
            val value = line.trim()
            if (isIpv4(value)) result.add(value)
            if (result.size >= 256) break
        }
        return result.toList()
    }
}
