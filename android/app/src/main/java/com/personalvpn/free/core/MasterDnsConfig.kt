package com.personalvpn.free.core

/** Configuration for the independent MasterDnsVPN engine, not sing-box DNS. */
internal object MasterDnsConfig {
    const val SOCKS_PORT = 18000

    /** Only accepts validated inputs; the returned text contains a shared secret. */
    fun create(profile: DnsTunnelProfile, resolverText: String, protectSocketPath: String): Pair<String, String> {
        require(profile.engine == "masterdns" && profile.encryptionMethod == 5)
        require(profile.domain.length in 1..253 && profile.domain.split('.').all {
            it.matches(Regex("[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?"))
        })
        require(profile.key.matches(Regex("[a-fA-F0-9]{64}")))
        // No plain/weak mode; protection of upstream sockets must fail closed.
        require(protectSocketPath.startsWith('/') && protectSocketPath.length <= 100)
        require(protectSocketPath.none { it == '\n' || it == '\r' || it == '"' || it == '\\' || it == '\u0000' })
        val candidates = (DnsTunnelProfileParser.parseResolverList(resolverText) + profile.resolvers).distinct()
        require(candidates.isNotEmpty() && candidates.size <= 256 && candidates.all(DnsTunnelProfileParser::isIpv4))
        val config = """
            DOMAINS = ["${profile.domain}"]
            DATA_ENCRYPTION_METHOD = 5
            ENCRYPTION_KEY = "${profile.key}"
            PROTOCOL_TYPE = "SOCKS5"
            LISTEN_IP = "127.0.0.1"
            LISTEN_PORT = $SOCKS_PORT
            SOCKS5_AUTH = false
            LOCAL_DNS_ENABLED = false
            FD_CONTROL_UNIX_SOCKET = "$protectSocketPath"
            AUTO_SAVE_RANKED_RESOLVERS = false
        """.trimIndent() + "\n"
        return config to (candidates.joinToString("\n") + "\n")
    }
}
