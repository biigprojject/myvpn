"""Experimental WireGuard endpoint builder for externally supplied accounts.

Registration is not implemented. This module is not wired into the application;
a generated configuration passing syntax validation does not prove connectivity.
"""
import json
from pathlib import Path

# WireGuard endpoints to rotate through. The first is the anycast default.
WARP_ENDPOINTS = [
    ("162.159.193.10", 2408),
    ("162.159.193.1", 2408),
    ("162.159.192.1", 2408),
    ("188.114.96.1", 2408),
    ("162.159.193.10", 500),
    ("162.159.193.10", 1701),
    ("162.159.193.10", 4500),
    ("188.114.96.1", 500),
]
WARP_SERVER, WARP_PORT = WARP_ENDPOINTS[0]
WARP_PEER_PUBKEY = "bmXOC+F1FxEMF9dyiK2H5/1SUtzH0JuVo51h2wPfgyo="

# MASQUE over HTTP/2 (TCP 443) — used by the official WARP client when UDP dies
WARP_MASQUE_ENDPOINTS = [
    "162.159.198.160", "162.159.198.2", "162.159.198.3",
    "162.159.198.4", "162.159.198.5",
]


def enrol(timeout=20):
    """Registration is intentionally disabled until the provider flow is verified.

    The supplied implementation posted no public key and assumed the API would
    return a private key. That cannot be relied on as an enrolment protocol.
    """
    raise RuntimeError("WARP registration is not verified; use the official client")


def save_account(account, path):
    Path(path).write_text(json.dumps(account, indent=2), encoding="utf-8")


def load_account(path):
    return json.loads(Path(path).read_text(encoding="utf-8"))


def build_endpoint(account, tag="warp", endpoint=None, mtu=1280):
    """sing-box WireGuard *endpoint* for a WARP account dict.

    endpoint: optional (ip, port) to override WARP_ENDPOINTS[0] — the key
    never changes, only which Cloudflare IP:port we dial.
    """
    cfg = account.get("config") or {}
    client = cfg.get("client") or {}
    reserved = client.get("reserved") or [0, 0, 0]
    private_key = account.get("private_key") or ""
    if not private_key:
        raise ValueError("WARP account has no private_key — enrol first")
    ip, port = WARP_ENDPOINTS[0]
    if endpoint:
        ip, port = endpoint[0], int(endpoint[1])
    return {
        "type": "wireguard",
        "tag": tag,
        "address": ["172.16.0.2/32"],
        "private_key": private_key,
        "peers": [{
            "address": ip,
            "port": port,
            "public_key": WARP_PEER_PUBKEY,
            "allowed_ips": ["0.0.0.0/0", "::/0"],
            "reserved": list(reserved),
        }],
        "mtu": mtu,
    }


def candidate_endpoints():
    """Deduped WARP_ENDPOINTS copy — each one is tried in turn by the ladder."""
    seen, out = set(), []
    for ip, port in WARP_ENDPOINTS:
        if (ip, port) not in seen:
            seen.add((ip, port))
            out.append((ip, port))
    return out


def build_outbound(account, tag="warp", endpoint=None):
    """Backwards-compatible alias -> build_endpoint()."""
    return build_endpoint(account, tag=tag, endpoint=endpoint)
