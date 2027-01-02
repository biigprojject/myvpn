package com.personalvpn.free.core

import android.net.Uri
import android.util.Base64
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder

/**
 * Turns supported Android proxy share links into sing-box outbound JSON.
 */
object LinkParser {

    private val B64 = Base64.NO_WRAP or Base64.URL_SAFE or Base64.NO_PADDING

    private fun b64(s: String): String {
        val clean = s.trim().replace('-', '+').replace('_', '/').replace("\n", "").replace("\r", "")
        val padded = clean + "=".repeat((4 - clean.length % 4) % 4)
        return try {
            String(Base64.decode(padded, Base64.DEFAULT), Charsets.UTF_8)
        } catch (e: Exception) {
            ""
        }
    }

    /** Some generators double-encode ws paths (%252F -> %2F -> /). */
    private fun fixPath(p: String): String {
        var out = p
        val low = out.lowercase()
        if (low.contains("%2f") || low.contains("%3d") || low.contains("%25")) {
            repeat(3) {
                val next = try { URLDecoder.decode(out, "UTF-8") } catch (e: Exception) { out }
                if (next == out) return out
                out = next
            }
        }
        return out
    }

    /**
     * sing-box only knows a fixed set of uTLS fingerprints; a config that asks
     * for anything else makes the whole config unloadable (the app would show
     * one big error for all 27 servers).  Unknown values become chrome.
     */
    private val KNOWN_FP = setOf(
        "chrome", "firefox", "edge", "safari", "360", "qq", "ios", "android", "random", "randomized"
    )

    private fun safeFp(value: String?): String? {
        val fp = (value ?: "").lowercase().ifBlank { "chrome" }
        if (fp == "unsafe") return null
        return if (fp in KNOWN_FP) fp else "chrome"
    }

    private fun tlsBlock(uri: Uri, defaultSni: String): JSONObject? {
        val security = (uri.getQueryParameter("security") ?: "none").lowercase()
        if (security != "tls" && security != "reality") return null
        val sni = uri.getQueryParameter("sni") ?: uri.getQueryParameter("host") ?: defaultSni
        val tls = JSONObject()
        tls.put("enabled", true)
        tls.put("server_name", sni)
        // Xray's "unsafe" means no uTLS; Reality still needs one, so fall back to chrome.
        val fp = safeFp(uri.getQueryParameter("fp"))
        if (fp != null) {
            tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", fp))
        } else if (security == "reality") {
            tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", "chrome"))
        }
        val alpn = uri.getQueryParameter("alpn")
        if (!alpn.isNullOrBlank()) {
            val arr = JSONArray()
            alpn.split(",").forEach { if (it.isNotBlank()) arr.put(it.trim()) }
            if (arr.length() > 0) tls.put("alpn", arr)
        }
        if (security == "reality") {
            tls.put(
                "reality", JSONObject()
                    .put("enabled", true)
                    .put("public_key", uri.getQueryParameter("pbk") ?: "")
                    .put("short_id", uri.getQueryParameter("sid") ?: "")
            )
        }
        return tls
    }

    private fun transportBlock(uri: Uri): JSONObject? {
        val type = (uri.getQueryParameter("type") ?: "tcp").lowercase()
        val path = uri.getQueryParameter("path")
        val host = uri.getQueryParameter("host")
        return when (type) {
            "ws" -> JSONObject().put("type", "ws").also { tr ->
                if (!path.isNullOrEmpty()) tr.put("path", fixPath(path))
                if (!host.isNullOrEmpty()) tr.put("headers", JSONObject().put("Host", host))
            }
            "grpc" -> JSONObject().put("type", "grpc").also { tr ->
                val svc = uri.getQueryParameter("serviceName")
                if (!svc.isNullOrEmpty()) tr.put("service_name", svc)
            }
            "xhttp", "splithttp" -> JSONObject().put("type", "xhttp").also { tr ->
                if (!path.isNullOrEmpty()) tr.put("path", fixPath(path))
                if (!host.isNullOrEmpty()) tr.put("headers", JSONObject().put("Host", host))
            }
            "httpupgrade" -> JSONObject().put("type", "httpupgrade").also { tr ->
                if (!path.isNullOrEmpty()) tr.put("path", fixPath(path))
                if (!host.isNullOrEmpty()) tr.put("host", host)
            }
            "http", "h2" -> JSONObject().put("type", "http").also { tr ->
                if (!path.isNullOrEmpty()) tr.put("path", fixPath(path))
                if (!host.isNullOrEmpty()) tr.put("host", JSONArray().put(host))
            }
            else -> null
        }
    }

    fun parseVless(link: String, tag: String): JSONObject? = try {
        val u = Uri.parse(link)
        val host = u.host
        val uuid = u.userInfo
        if (host.isNullOrEmpty() || uuid.isNullOrEmpty()) null else {
            val port = if (u.port > 0) u.port else 443
            val out = JSONObject()
                .put("type", "vless").put("tag", tag)
                .put("server", host).put("server_port", port)
                .put("uuid", uuid)
            u.getQueryParameter("flow")?.let { if (it.isNotBlank()) out.put("flow", it) }
            tlsBlock(u, host)?.let { out.put("tls", it) }
            transportBlock(u)?.let { out.put("transport", it) }
            out
        }
    } catch (e: Exception) { null }

    fun parseTrojan(link: String, tag: String): JSONObject? = try {
        val u = Uri.parse(link)
        val host = u.host
        val pw = u.userInfo
        if (host.isNullOrEmpty() || pw.isNullOrEmpty()) null else {
            val port = if (u.port > 0) u.port else 443
            val out = JSONObject()
                .put("type", "trojan").put("tag", tag)
                .put("server", host).put("server_port", port)
                .put("password", pw)
            tlsBlock(u, host)?.let { out.put("tls", it) }
            transportBlock(u)?.let { out.put("transport", it) }
            out
        }
    } catch (e: Exception) { null }

    fun parseVmess(link: String, tag: String): JSONObject? = try {
        val body = b64(link.substring("vmess://".length))
        if (body.isEmpty()) null else {
            val d = JSONObject(body)
            val add = d.optString("add")
            val network = d.optString("net", "tcp").lowercase().ifBlank { "tcp" }
            if (add.isEmpty() || network !in supportedTransports) null else {
                val port = d.optString("port", "443").toIntOrNull() ?: 443
                val out = JSONObject()
                    .put("type", "vmess").put("tag", tag)
                    .put("server", add).put("server_port", port)
                    .put("uuid", d.optString("id", ""))
                    .put("alter_id", d.optString("aid", "0").toIntOrNull() ?: 0)
                    .put("security", d.optString("scy", "auto").ifEmpty { "auto" })
                val net = network
                val hostHdr = d.optString("host", "")
                val path = d.optString("path", "")
                if (d.optString("tls", "").equals("tls", true)) {
                    val sni = d.optString("sni").ifEmpty { hostHdr }.ifEmpty { add }
                    val tls = JSONObject().put("enabled", true).put("server_name", sni)
                    safeFp(d.optString("fp"))?.let {
                        tls.put("utls", JSONObject().put("enabled", true).put("fingerprint", it))
                    }
                    out.put("tls", tls)
                }
                val tr: JSONObject? = when (net) {
                    "ws" -> JSONObject().put("type", "ws").also {
                        if (path.isNotEmpty()) it.put("path", fixPath(path))
                        if (hostHdr.isNotEmpty()) it.put("headers", JSONObject().put("Host", hostHdr))
                    }
                    "grpc" -> JSONObject().put("type", "grpc").also {
                        if (path.isNotEmpty()) it.put("service_name", path)
                    }
                    "h2", "http" -> JSONObject().put("type", "http").also {
                        if (path.isNotEmpty()) it.put("path", fixPath(path))
                        if (hostHdr.isNotEmpty()) it.put("host", JSONArray().put(hostHdr))
                    }
                    "httpupgrade" -> JSONObject().put("type", "httpupgrade").also {
                        if (path.isNotEmpty()) it.put("path", fixPath(path))
                        if (hostHdr.isNotEmpty()) it.put("host", hostHdr)
                    }
                    else -> null
                }
                tr?.let { out.put("transport", it) }
                out
            }
        }
    } catch (e: Exception) { null }

    private val SS_RE = Regex("^ss://([^@]+)@([^:/?#\\s]+)(?::(\\d+))?")
    private val SS_PLAIN_RE = Regex("^ss://([A-Za-z0-9+/=_\\-]+)$")

    fun parseSs(link: String, tag: String): JSONObject? {
        return try {
        var host = ""
        var port = 8388
        var userInfo = ""
        val m = SS_RE.find(link)
        if (m != null) {
            userInfo = m.groupValues[1]
            host = m.groupValues[2]
            port = m.groupValues[3].toIntOrNull() ?: 8388
        } else {
            // legacy form: ss://base64(method:password@host:port)
            val m2 = SS_PLAIN_RE.find(link)
            val dec = if (m2 != null) b64(m2.groupValues[1]) else ""
            val at = dec.lastIndexOf('@')
            if (at <= 0) return null
            userInfo = dec.substring(0, at)
            val hostPort = dec.substring(at + 1)
            val colon = hostPort.lastIndexOf(':')
            if (colon <= 0) return null
            host = hostPort.substring(0, colon)
            port = hostPort.substring(colon + 1).toIntOrNull() ?: 8388
        }
        if (Uri.parse(link).getQueryParameter("plugin") != null) return null
        var method: String? = null
        var password: String? = null
        val decoded = b64(userInfo)
        if (decoded.contains(":")) {
            method = decoded.substringBefore(":")
            password = decoded.substringAfter(":")
        } else if (userInfo.contains(":")) {
            method = userInfo.substringBefore(":")
            password = userInfo.substringAfter(":")
        }
        if (method.isNullOrEmpty() || host.isEmpty()) null else {
            JSONObject()
                .put("type", "shadowsocks").put("tag", tag)
                .put("server", host).put("server_port", port)
                .put("method", method).put("password", password ?: "")
        }
        } catch (e: Exception) { null }
    }

    /** QUIC protocols always use TLS. Never silently disable certificate checks. */
    private fun quicTls(uri: Uri, host: String): JSONObject? {
        for (key in listOf("insecure", "allowInsecure", "allow_insecure", "skip-cert-verify")) {
            val v = uri.getQueryParameter(key)?.lowercase()
            if (v != null && v !in setOf("", "0", "false")) return null
        }
        val name = uri.getQueryParameter("sni")?.takeIf { it.isNotBlank() }
            ?: uri.getQueryParameter("peer")?.takeIf { it.isNotBlank() } ?: host
        val tls = JSONObject().put("enabled", true).put("server_name", name)
        val alpn = uri.getQueryParameter("alpn")
        if (!alpn.isNullOrBlank()) {
            val values = alpn.split(',').map { it.trim() }.filter { it.isNotEmpty() }
            if (values.isNotEmpty()) tls.put("alpn", JSONArray(values))
        }
        return tls
    }

    fun parseHysteria2(link: String, tag: String): JSONObject? {
        return try {
            val u = Uri.parse(link)
            val host = u.host?.takeIf { it.isNotBlank() } ?: return null
            val password = u.userInfo?.takeIf { it.isNotBlank() } ?: return null
            val port = if (u.port == -1) 443 else u.port
            if (port !in 1..65535 || u.getQueryParameter("mport") != null) return null
            val tls = quicTls(u, host) ?: return null
            val out = JSONObject().put("type", "hysteria2").put("tag", tag)
                .put("server", host).put("server_port", port).put("password", password).put("tls", tls)
            val obfs = u.getQueryParameter("obfs").orEmpty()
            if (obfs.isNotBlank()) {
                if (obfs != "salamander") return null
                val secret = u.getQueryParameter("obfs-password")?.takeIf { it.isNotEmpty() } ?: return null
                out.put("obfs", JSONObject().put("type", "salamander").put("password", secret))
            }
            out
        } catch (_: Exception) { null }
    }

    fun parseTuic(link: String, tag: String): JSONObject? {
        return try {
            val u = Uri.parse(link)
            val host = u.host?.takeIf { it.isNotBlank() } ?: return null
            val credentials = u.userInfo?.split(':', limit = 2) ?: return null
            if (credentials.size != 2 || credentials[1].isBlank()) return null
            val uuid = java.util.UUID.fromString(credentials[0]).toString()
            val port = if (u.port == -1) 443 else u.port
            if (port !in 1..65535) return null
            val tls = quicTls(u, host) ?: return null
            val congestion = (u.getQueryParameter("congestion_control")
                ?: u.getQueryParameter("congestion-controller") ?: "cubic").lowercase()
            if (congestion !in setOf("cubic", "new_reno", "bbr")) return null
            val relay = (u.getQueryParameter("udp_relay_mode") ?: "native").lowercase()
            if (relay !in setOf("native", "quic")) return null
            JSONObject().put("type", "tuic").put("tag", tag)
                .put("server", host).put("server_port", port).put("uuid", uuid)
                .put("password", credentials[1]).put("tls", tls)
                .put("congestion_control", congestion).put("udp_relay_mode", relay)
        } catch (_: Exception) { null }
    }

    // The shipped sing-box core supports only these V2Ray transports. Do not
    // silently convert an unsupported transport to raw TCP or emit invalid JSON.
    private val supportedTransports = setOf("tcp", "ws", "grpc", "httpupgrade", "http", "h2")

    private fun supportedUri(link: String): Boolean = try {
        val uri = Uri.parse(link)
        val transport = uri.getQueryParameter("type")?.lowercase().orEmpty().ifBlank { "tcp" }
        val security = uri.getQueryParameter("security")?.lowercase().orEmpty().ifBlank { "none" }
        val encryption = uri.getQueryParameter("encryption")?.lowercase().orEmpty().ifBlank { "none" }
        transport in supportedTransports && security in setOf("none", "tls", "reality") && encryption == "none"
    } catch (_: Exception) { false }

    fun toOutbound(link: String, tag: String): JSONObject? {
        val l = link.trim()
        return when {
            l.startsWith("vless://") -> if (supportedUri(l)) parseVless(l, tag) else null
            l.startsWith("vmess://") -> parseVmess(l, tag)
            l.startsWith("trojan://") -> if (supportedUri(l)) parseTrojan(l, tag) else null
            l.startsWith("ss://") -> parseSs(l, tag)
            l.startsWith("hysteria2://") || l.startsWith("hy2://") -> parseHysteria2(l, tag)
            l.startsWith("tuic://") -> parseTuic(l, tag)
            else -> null
        }
    }

    fun protocolOf(link: String): String = when {
        link.startsWith("vless://") -> "vless"
        link.startsWith("vmess://") -> "vmess"
        link.startsWith("trojan://") -> "trojan"
        link.startsWith("ss://") -> "ss"
        link.startsWith("hysteria2://") || link.startsWith("hy2://") -> "hysteria2"
        link.startsWith("tuic://") -> "tuic"
        else -> "?"
    }

    fun nameOf(link: String): String {
        val frag = try { Uri.parse(link).fragment } catch (e: Exception) { null }
        if (!frag.isNullOrBlank()) return frag
        val ob = toOutbound(link, "x") ?: return protocolOf(link)
        return ob.optString("server", "?") + ":" + ob.optInt("server_port", 0)
    }
}
