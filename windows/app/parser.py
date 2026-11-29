"""Parse proxy share links (vless/vmess/trojan/ss) into sing-box outbounds."""
import base64
import json
import re
from urllib.parse import urlsplit, parse_qs, unquote

from .models import ProxyConfig


def _b64_decode(s: str) -> str:
    s = s.strip()
    s += "=" * (-len(s) % 4)
    return base64.b64decode(s).decode("utf-8", "ignore")


def _fix_path(p: str) -> str:
    # Some generators double-encode the path (%252F -> %2F -> /).
    # %2F / %3D in a ws path is the tell-tale sign; decode fully then.
    low = p.lower()
    if "%2f" in low or "%3d" in low:
        for _ in range(3):
            new = unquote(p)
            if new == p:
                break
            p = new
    return p


def _tls_block(q: dict, default_sni: str):
    security = (q.get("security") or "none").lower()
    if security not in ("tls", "reality"):
        return None
    sni = q.get("sni") or q.get("host") or default_sni
    tls = {"enabled": True, "server_name": sni}
    fp = (q.get("fp") or "chrome").lower()
    if fp == "unsafe":
        # Xray's "unsafe" = no fingerprinting; sing-box equivalent is no uTLS.
        # Reality requires a fingerprint, so fall back to chrome there.
        if security == "reality":
            tls["utls"] = {"enabled": True, "fingerprint": "chrome"}
    else:
        tls["utls"] = {"enabled": True, "fingerprint": fp}
    if security == "reality":
        tls["reality"] = {
            "enabled": True,
            "public_key": q.get("pbk", ""),
            "short_id": q.get("sid", ""),
        }
    return tls


def _transport_block(q: dict):
    """Returns (network, transport-dict-or-None)."""
    ntype = (q.get("type") or "tcp").lower()
    if ntype == "ws":
        tr = {"type": "ws"}
        if q.get("path"):
            tr["path"] = _fix_path(q["path"])
        if q.get("host"):
            tr["headers"] = {"Host": q["host"]}
        return ["tcp", "udp"], tr
    if ntype == "grpc":
        tr = {"type": "grpc"}
        if q.get("serviceName"):
            tr["service_name"] = q["serviceName"]
        return ["tcp", "udp"], tr
    if ntype in ("xhttp", "splithttp"):
        tr = {"type": "xhttp"}
        if q.get("path"):
            tr["path"] = _fix_path(q["path"])
        if q.get("host"):
            tr["headers"] = {"Host": q["host"]}
        return ["tcp", "udp"], tr
    if ntype == "httpupgrade":
        tr = {"type": "httpupgrade"}
        if q.get("path"):
            tr["path"] = _fix_path(q["path"])
        if q.get("host"):
            tr["host"] = q["host"]
        return ["tcp", "udp"], tr
    return ["tcp", "udp"], None


def parse_vless(link: str):
    try:
        u = urlsplit(link)
        if not u.hostname or not u.username:
            return None
        q = {k: v[0] for k, v in parse_qs(u.query).items()}
        port = u.port or 443
        out = {
            "type": "vless",
            "tag": "proxy",
            "server": u.hostname,
            "server_port": port,
            "uuid": unquote(u.username),
        }
        if q.get("flow"):
            out["flow"] = q["flow"]
        tls = _tls_block(q, u.hostname)
        if tls:
            out["tls"] = tls
        network, tr = _transport_block(q)
        out["network"] = network
        if tr:
            out["transport"] = tr
        name = unquote(u.fragment or "") or f"{u.hostname}:{port}"
        return ProxyConfig(raw=link, protocol="vless", name=name,
                           server=u.hostname, port=port, outbound=out)
    except Exception:
        return None


def parse_trojan(link: str):
    try:
        u = urlsplit(link)
        if not u.hostname or not u.username:
            return None
        q = {k: v[0] for k, v in parse_qs(u.query).items()}
        port = u.port or 443
        out = {
            "type": "trojan",
            "tag": "proxy",
            "server": u.hostname,
            "server_port": port,
            "password": unquote(u.username),
        }
        tls = _tls_block(q, u.hostname)
        if tls:
            out["tls"] = tls
        network, tr = _transport_block(q)
        out["network"] = network
        if tr:
            out["transport"] = tr
        name = unquote(u.fragment or "") or f"{u.hostname}:{port}"
        return ProxyConfig(raw=link, protocol="trojan", name=name,
                           server=u.hostname, port=port, outbound=out)
    except Exception:
        return None


def parse_vmess(link: str):
    try:
        data = json.loads(_b64_decode(link[len("vmess://"):]))
        add = data.get("add")
        if not add:
            return None
        port = int(data.get("port") or 443)
        out = {
            "type": "vmess",
            "tag": "proxy",
            "server": add,
            "server_port": port,
            "uuid": data.get("id", ""),
            "alter_id": int(data.get("aid") or 0),
            "security": data.get("scy") or "auto",
        }
        net = (data.get("net") or "tcp").lower()
        out["network"] = ["tcp", "udp"]
        if (data.get("tls") or "").lower() == "tls":
            sni = data.get("sni") or data.get("host") or add
            out["tls"] = {
                "enabled": True,
                "server_name": sni,
                "utls": {"enabled": True, "fingerprint": data.get("fp") or "chrome"},
            }
        host_hdr = data.get("host") or ""
        path = data.get("path") or ""
        if net == "ws":
            tr = {"type": "ws"}
            if path:
                tr["path"] = path
            if host_hdr:
                tr["headers"] = {"Host": host_hdr}
            out["transport"] = tr
        elif net == "grpc":
            tr = {"type": "grpc"}
            if path:
                tr["service_name"] = path
            out["transport"] = tr
        elif net in ("h2", "http"):
            tr = {"type": "http"}
            if path:
                tr["path"] = path
            if host_hdr:
                tr["host"] = [host_hdr]
            out["transport"] = tr
        elif net == "httpupgrade":
            tr = {"type": "httpupgrade"}
            if path:
                tr["path"] = path
            if host_hdr:
                tr["host"] = host_hdr
            out["transport"] = tr
        name = data.get("ps") or f"{add}:{port}"
        return ProxyConfig(raw=link, protocol="vmess", name=name,
                           server=add, port=port, outbound=out)
    except Exception:
        return None


def parse_ss(link: str):
    try:
        m = re.match(r"^ss://([^@]+)@([^:/?#\s]+)(?::(\d+))?", link)
        if not m:
            return None
        userinfo, host, port_s = m.group(1), m.group(2), m.group(3)
        port = int(port_s or 8388)
        rest = link[m.end():]
        name = ""
        if "#" in rest:
            name = unquote(rest.split("#", 1)[1])
        query = ""
        if "?" in rest:
            query = rest.split("?", 1)[1].split("#")[0]
        q = {k: v[0] for k, v in parse_qs(query).items()}
        if q.get("plugin"):
            return None  # plugin-based (obfs etc.) not supported
        ui = unquote(userinfo)
        method = password = None
        try:
            dec = _b64_decode(ui)
            if ":" in dec:
                method, password = dec.split(":", 1)
        except Exception:
            pass
        if method is None:
            if ":" in ui:
                method, password = ui.split(":", 1)
            else:
                return None
        out = {
            "type": "shadowsocks",
            "tag": "proxy",
            "server": host,
            "server_port": port,
            "method": method,
            "password": password,
        }
        return ProxyConfig(raw=link, protocol="ss", name=name or f"{host}:{port}",
                           server=host, port=port, outbound=out)
    except Exception:
        return None


def parse_link(link: str):
    link = link.strip()
    if link.startswith("vless://"):
        return parse_vless(link)
    if link.startswith("vmess://"):
        return parse_vmess(link)
    if link.startswith("trojan://"):
        return parse_trojan(link)
    if link.startswith("ss://"):
        return parse_ss(link)
    return None


def parse_subscription(text: str):
    """Parse a subscription body: plain list of links or one base64 blob."""
    text = (text or "").strip()
    if not text:
        return []
    first = text.splitlines()[0].strip()
    if "://" not in first:
        try:
            decoded = _b64_decode(text)
            if "://" in decoded:
                text = decoded
        except Exception:
            pass
    configs = []
    seen = set()
    for line in text.splitlines():
        line = line.strip()
        if not line or "://" not in line:
            continue
        cfg = parse_link(line)
        if cfg is None:
            continue
        key = (cfg.protocol, cfg.server, cfg.port, json.dumps(cfg.outbound, sort_keys=True))
        if key in seen:
            continue
        seen.add(key)
        configs.append(cfg)
    return configs
