#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Guards the sing-box config that the Android app generates.

The app builds its config in MainActivity/PvVpnService via ConfigBuilder.kt.
That file is not compiled here, so this script keeps a faithful *mirror* of the
shapes ConfigBuilder produces — for every mode and every DNS stage — and asks a
real sing-box binary to validate them:

    python tools/config_selftest.py --core ./sing-box

Why bother: sing-box rejects the whole config over one wrong field name (it
happened with "detour to an empty direct outbound" and with an invented
tcp_fast_open), and then every server looks dead on the phone.  This runs in CI
so a shape never ships unchecked.
"""
import argparse
import json
import subprocess
import sys
import tempfile
from pathlib import Path

MIXED_PORT = 2080
TEST_URL = "http://cp.cloudflare.com/generate_204"
TAG_MAIN, TAG_AUTO, TAG_OWN = "main", "auto", "own"
DNS_LOCAL, DNS_REMOTE = "dns-local", "dns-remote"
MODES = ("fast", "stable", "emergency")
DNS_STAGES = 3

# one outbound per protocol family, shaped the way LinkParser builds them
SAMPLES = [
    {   # vless + reality (the shape that survives Iranian DPI best)
        "type": "vless", "tag": "s0", "server": "198.51.100.10", "server_port": 443,
        "uuid": "11111111-2222-3333-4444-555555555555", "flow": "xtls-rprx-vision",
        "tls": {"enabled": True, "server_name": "www.microsoft.com",
                "utls": {"enabled": True, "fingerprint": "chrome"},
                "reality": {"enabled": True, "public_key": "jNXHt1yRo0vDuchQlIP6Z0ZvjT3KtzVI-T4E7RoLJS0",
                            "short_id": "0123456789abcdef"},
                "record_fragment": True},
    },
    {   # vmess + ws + tls
        "type": "vmess", "tag": "s1", "server": "cdn.example.com", "server_port": 443,
        "uuid": "11111111-2222-3333-4444-555555555555", "security": "auto", "alter_id": 0,
        "tls": {"enabled": True, "server_name": "cdn.example.com",
                "utls": {"enabled": True, "fingerprint": "chrome"}, "record_fragment": True},
        "transport": {"type": "ws", "path": "/ray", "headers": {"Host": "cdn.example.com"}},
    },
    {   # trojan
        "type": "trojan", "tag": "s2", "server": "203.0.113.7", "server_port": 8443,
        "password": "secret",
        "tls": {"enabled": True, "server_name": "203.0.113.7", "record_fragment": True},
    },
]


def dns(stage, final_tag):
    servers = [{"type": "local", "tag": DNS_LOCAL}]
    if stage <= 1:
        remote = {"type": "https", "tag": DNS_REMOTE, "server": "1.1.1.1", "path": "/dns-query"}
        if stage == 0:
            remote["detour"] = final_tag
        servers.append(remote)
    return {"servers": servers, "final": DNS_REMOTE if stage <= 1 else DNS_LOCAL}


def inbound_tun():
    return {
        "type": "tun", "tag": "tun-in",
        "address": ["172.19.0.1/30", "fdfe:dcba:9876::1/126"],
        "mtu": 9000, "auto_route": True, "strict_route": False, "stack": "gvisor",
        "endpoint_independent_nat": True, "udp_timeout": "5m",
    }


def outbound_mixed():
    return {"type": "mixed", "tag": "mixed-in", "listen": "127.0.0.1", "listen_port": MIXED_PORT}


def wrap(outbounds, final_tag, stage):
    return {
        "log": {"level": "info", "timestamp": True},
        "dns": dns(stage, final_tag),
        "inbounds": [inbound_tun(), outbound_mixed()],
        "outbounds": outbounds,
        "route": {
            "default_domain_resolver": DNS_LOCAL,
            "auto_detect_interface": True,
            "rules": [
                {"action": "sniff"},
                {"protocol": "dns", "action": "hijack-dns"},
                # exactly like ConfigBuilder.wrap: no "server" here — at DNS
                # stage 2 the remote server does not exist, and naming it made
                # sing-box reject every stage-2 config ("dns server not found")
                {"action": "resolve"},
            ],
            "final": final_tag,
        },
    }


def build(mode, stage, with_own=False):
    servers = [dict(s) for s in SAMPLES]
    tags = [s["tag"] for s in servers]
    outbounds = list(servers)

    if with_own:
        own = {"type": "vless", "tag": TAG_OWN, "server": "192.0.2.5", "server_port": 443,
               "uuid": "11111111-2222-3333-4444-555555555555",
               "tls": {"enabled": True, "server_name": "example.org", "record_fragment": True}}
        outbounds = [own] + outbounds
        tags = [TAG_OWN] + tags

    if mode == "stable":
        # one pinned server, final is that server (or the own server)
        final = TAG_OWN if with_own else "s0"
        outbounds.append({"type": "direct", "tag": "direct"})
        return wrap(outbounds, final, stage)

    members = list(tags)
    if mode == "emergency":
        for i, base in enumerate(servers[:2]):
            chain = json.loads(json.dumps(base))
            chain["tag"] = f"chain{i}"
            chain["detour"] = "s2"
            outbounds.append(chain)
            members.append(chain["tag"])

    outbounds.append({"type": "urltest", "tag": TAG_AUTO, "outbounds": members,
                      "url": TEST_URL, "interval": "1m", "tolerance": 25,
                      "interrupt_exist_connections": True})
    # the selector lists every server AND the urltest group: without the
    # individual members the app cannot pin a server by hand
    selector_members = list(members) + [TAG_AUTO]
    outbounds.append({"type": "selector", "tag": TAG_MAIN, "outbounds": selector_members,
                      "default": TAG_AUTO, "interrupt_exist_connections": True})
    outbounds.append({"type": "direct", "tag": "direct"})
    return wrap(outbounds, TAG_MAIN, stage)


def check(core, cfg, label):
    with tempfile.NamedTemporaryFile("w", suffix=".json", delete=False) as fh:
        json.dump(cfg, fh, ensure_ascii=False, indent=1)
        path = fh.name
    res = subprocess.run([str(core), "check", "-c", path], capture_output=True,
                         text=True, errors="replace")
    if res.returncode != 0:
        out = (res.stderr or res.stdout).strip()
        tail = out.splitlines()[-1] if out else "?"
        print(f"  ✗ {label}: {tail}")
        # surface the rejection as a GitHub annotation so it is readable even
        # when the raw CI log cannot be fetched
        print(f"::error::{label}: {tail}")
        return False
    print(f"  ✓ {label}")
    Path(path).unlink(missing_ok=True)
    return True


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--core", default="sing-box", help="path to the sing-box binary")
    args = ap.parse_args()

    # resolve to an absolute path: Path("./sing-box") normalises to "sing-box",
    # and subprocess would then search PATH instead of the current directory
    core = Path(args.core).resolve()
    if not core.exists():
        print(f"no sing-box binary at {core} (download it in CI before running this)")
        return 2

    ok = True
    for mode in MODES:
        for stage in range(DNS_STAGES):
            for own in (False, True):
                label = f"{mode:9s} dns-stage {stage} own={'yes' if own else 'no '}"
                ok &= check(core, build(mode, stage, own), label)

    # ---- experimental Windows-only config shapes.
    # WireGuard in sing-box >= 1.10 is an *endpoint* (not an outbound): if this
    # shape drifts, the experimental prototype must not ship as working.
    for label, cfg in war_configs():
        ok &= check(core, cfg, label)

    print("\nall configs valid" if ok else "\nCONFIG REGRESSION — see above")
    return 0 if ok else 1


def war_configs():
    """Validate the actual experimental Windows builders, not a copy."""
    sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "windows"))
    from app import modes
    account = {"private_key": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=",
               "config": {"client": {"reserved": [0, 0, 0]}}}
    return [("experimental Windows WARP endpoint", modes.build_warp(account)),
            ("experimental Windows SOCKS outbound", modes.build_dns_tunnel())]



if __name__ == "__main__":
    sys.exit(main())
