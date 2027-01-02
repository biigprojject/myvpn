# R2vpn comparison and independent work

The repository <https://github.com/mwhammadrez/r2vpn> contains a README,
assets and released APKs, not its app source. Its `LICENSE` is proprietary
and prohibits copying, modification, redistribution, and reverse engineering
without permission. None of its binaries, code, branding, servers or private
configuration are included here. Its README describes a multi-engine client;
those claims cannot independently establish its internal implementation.

Jungle VPN already embeds sing-box. As an independent, incremental improvement
based on [sing-box Hysteria2 documentation](https://sing-box.sagernet.org/configuration/outbound/hysteria2/)
and [TUIC documentation](https://sing-box.sagernet.org/configuration/outbound/tuic/),
Android can parse Hysteria2 (`hysteria2://`, `hy2://`) and TUIC (`tuic://`)
share links into native sing-box outbounds, alongside existing protocols.
They are UDP-based; networks that block UDP can still prevent them connecting.
Configs explicitly requesting disabled certificate verification are rejected,
not silently weakened. No new server, account, Xray core, WARP enrollment,
DNS tunnel or R2vpn backend is provided by this change. R2vpn compatibility,
automatic multi-engine failover and mobile operator availability are not proven.
A usable compatible server or subscription still has to be supplied or fetched.

Automated tests generate the actual Kotlin configuration and use a controlled
sing-box relay on Linux to check HTTP/SOCKS traffic. This is not a Samsung,
Android VpnService, Iranian carrier, or external-server test. Do not release
as device-verified without separately testing those conditions.
