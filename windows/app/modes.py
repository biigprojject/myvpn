"""Builds the sing-box config for the three modes.

  fast       many servers in one urltest group -> sing-box always uses the
             fastest healthy one, and re-measures every minute
  stable     exactly one server, pinned. no groups, no switching, IP stays put
  emergency  survivability: TLS fragmentation (beats SNI filtering), DNS forced
             through the tunnel, and double-hop chains where one server is used
             as the transport to reach the next — this is what keeps working
             when direct connections to servers get blocked
"""
import copy

MIXED_PORT = 10808
TEST_URL = "https://cp.cloudflare.com/generate_204"


# --------------------------------------------------------------------- helpers
def _tagged(tag, outbound):
    """Outbounds parsed from share links all carry tag "proxy"; give each a
    unique one so groups and detours can address them."""
    ob = copy.deepcopy(outbound)
    ob["tag"] = tag
    return ob


def _frag(outbound, record_fragment=True, segment=False, delay="300ms"):
    """Turn on sing-box's ClientHello fragmentation for one outbound."""
    ob = copy.deepcopy(outbound)
    tls = ob.get("tls")
    if not isinstance(tls, dict) or not tls.get("enabled"):
        return ob
    if record_fragment:
        tls["record_fragment"] = True
    if segment:
        # splits the ClientHello into TCP segments (Windows: needs admin)
        tls["fragment"] = True
        tls["fragment_fallback_delay"] = delay
    return ob


def _with_detour(outbound, detour_tag, new_tag):
    """Chain: reach this server *through* another outbound."""
    ob = copy.deepcopy(outbound)
    ob["detour"] = detour_tag
    ob["tag"] = new_tag
    return ob


def _dns_block(final_tag):
    return {
        "servers": [
            {"type": "local", "tag": "dns-local"},
            {"type": "https", "tag": "dns-remote", "server": "1.1.1.1",
             "path": "/dns-query", "detour": final_tag},
        ],
        "final": "dns-remote",
    }


def _inbounds(tun, port):
    inbounds = [{"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1",
                 "listen_port": port}]
    if tun:
        inbounds.insert(0, {
            "type": "tun",
            "tag": "tun-in",
            "interface_name": "MyVPN",
            "address": ["172.19.0.1/30", "fdfe:dcba:9876::1/126"],
            "mtu": 9000,
            "auto_route": True,
            "strict_route": True,
            "stack": "mixed",
        })
    return inbounds


def _base(tun, port, outbounds, final_tag, dns_final=None, endpoints=None):
    dns_final = dns_final or final_tag
    cfg = {
        "log": {"level": "warn", "timestamp": True},
        # localhost-only clash API so the GUI can show live DOWN/UP traffic
        "experimental": {"clash_api": {"external_controller": "127.0.0.1:9097"}},
        "dns": _dns_block(dns_final),
        "inbounds": _inbounds(tun, port),
        "outbounds": outbounds + [{"type": "direct", "tag": "direct"}],
        "route": {
            "default_domain_resolver": "dns-local",
            "auto_detect_interface": not tun,
            "rules": [
                {"action": "sniff"},
                # every DNS query goes through the tunnel: no poisoned answers
                {"protocol": "dns", "action": "hijack-dns"},
                {"action": "resolve"},
            ],
            "final": final_tag,
        },
    }
    if endpoints:
        # sing-box >= 1.10: wireguard lives in "endpoints", not "outbounds"
        cfg["endpoints"] = endpoints
    return cfg


# ----------------------------------------------------------------------- modes
def build_fast(own, candidates, tun=False, port=MIXED_PORT):
    """candidates: list of (tag, outbound). own: (tag, outbound) or None."""
    outbounds = []
    members = []
    if own:
        outbounds.append(_tagged(own[0], own[1]))
        members.append(own[0])
    for tag, ob in candidates:
        outbounds.append(_tagged(tag, ob))
        members.append(tag)

    outbounds.append({
        "type": "urltest", "tag": "auto", "outbounds": members,
        "url": TEST_URL, "interval": "1m", "tolerance": 25,
        "interrupt_exist_connections": True,
    })
    default = own[0] if own else "auto"
    sel_members = ([own[0]] if own else []) + ["auto"]
    outbounds.append({
        "type": "selector", "tag": "main", "outbounds": sel_members,
        "default": default, "interrupt_exist_connections": True,
    })
    return _base(tun, port, outbounds, "main")


def build_stable(pinned, tun=False, port=MIXED_PORT):
    """One server, locked. Nothing can swap it out behind the user's back."""
    return _base(tun, port, [_tagged(pinned[0], pinned[1])], pinned[0])


def build_emergency(own, candidates, tun=False, port=MIXED_PORT, aggressive=False):
    """Fragmented variants + double-hop chains. Slower, but it survives."""
    outbounds = []
    members = []

    frag_all = [(tag, _frag(_tagged(tag, ob), record_fragment=True, segment=aggressive))
                for tag, ob in candidates]

    if own:
        outbounds.append(_frag(_tagged(own[0], own[1]), record_fragment=True, segment=aggressive))
        members.append(own[0])

    for tag, ob in frag_all:
        outbounds.append(ob)
        members.append(tag)

    # double hop: use a working server as transport to the next one
    top = frag_all[:4]
    for i, (tag_a, ob_a) in enumerate(top):
        transport = frag_all[-(i + 1)][0] if len(frag_all) > 1 else None
        if not transport or transport == tag_a:
            continue
        chain_tag = f"chain{i}"
        detour_tag = transport
        if own and i == 0:
            detour_tag = own[0]
        outbounds.append(_with_detour(ob_a, detour_tag, chain_tag))
        members.append(chain_tag)

    outbounds.append({
        "type": "urltest", "tag": "auto", "outbounds": members,
        "url": TEST_URL, "interval": "1m", "tolerance": 100,
        "interrupt_exist_connections": True,
    })
    default = own[0] if own else "auto"
    sel = ([own[0]] if own else []) + ["auto"]
    outbounds.append({
        "type": "selector", "tag": "main", "outbounds": sel,
        "default": default, "interrupt_exist_connections": True,
    })
    cfg = _base(tun, port, outbounds, "main")
    cfg["log"]["level"] = "warn"
    return cfg


def build(mode, own=None, candidates=None, pinned=None, tun=False,
          port=MIXED_PORT, aggressive=False, warp_account=None, socks_port=10809):
    candidates = candidates or []
    if mode == "warp":
        if not warp_account:
            raise ValueError("حالت WARP به اکانت ثبت‌شده نیاز دارد (اول warp.enrol)")
        return build_warp(warp_account, tun=tun, port=port)
    if mode == "dnstunnel":
        return build_dns_tunnel(tun=tun, port=port, socks_port=socks_port)
    if mode == "stable":
        if not pinned:
            raise ValueError("حالت امن به یک سرور ثابت نیاز دارد")
        return build_stable(pinned, tun=tun, port=port)
    if mode == "emergency":
        return build_emergency(own, candidates, tun=tun, port=port, aggressive=aggressive)
    return build_fast(own, candidates, tun=tun, port=port)


# ------------------------------------------------------------ war-ready modes
def build_warp(warp_account, tun=False, port=MIXED_PORT, endpoint=None):
    """Cloudflare WARP (WireGuard) — no config needed, key enrolled beforehand.

    warp_account: dict from warp.enrol() / warp.load_account().
    endpoint:     optional (ip, port) — key stays put, only which Cloudflare
                  address we dial rotates (see warp.WARP_ENDPOINTS).
    Works offline once enrolled.
    """
    from . import warp as _warp
    ep = _warp.build_endpoint(warp_account, tag="warp", endpoint=endpoint)
    return _base(tun, port, [], "warp", endpoints=[ep])


def build_dns_tunnel(tun=False, port=MIXED_PORT, socks_port=10809):
    """DNS tunnel (SlipNet DNSTT/NoizDNS/VayDNS) via a local SOCKS proxy.

    The SlipNet CLI must already be running and listening on socks_port
    (see app/slipnet.py SlipNetRunner). sing-box just routes through it.
    Last-resort mode: slow (~20-50 KB/s) but DNS is the last thing to die.
    """
    from . import slipnet as _slipnet
    outbound = _slipnet.build_outbound(tag="dnstunnel", port=socks_port)
    return _base(tun, port, [outbound], "dnstunnel")
