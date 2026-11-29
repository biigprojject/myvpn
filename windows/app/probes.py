"""Deep probes: do heavy/blocked sites actually open through a config?

The cheap `generate_204` check only proves the tunnel carries *some* traffic.
Iranian DPI and "IP-blocked-by-Google" cases look healthy until you open
YouTube or Google AI Studio. So each surviving config is checked against the
sites people actually care about, over real TLS, through the proxy.
"""
import time

from .netutil import socks5_connect

# name -> (host, port, path, accepted-status-prefixes)
PROBES = {
    "youtube": ("www.youtube.com", 443, "/", ("2", "3")),
    "aistudio": ("ai.google.dev", 443, "/", ("2", "3")),
    "instagram": ("www.instagram.com", 443, "/", ("2", "3")),
    "chatgpt": ("chatgpt.com", 443, "/", ("2", "3", "403")),
    "x": ("x.com", 443, "/", ("2", "3")),
}

# a config must reach these to be considered "everything opens"
ESSENTIAL = ("youtube", "aistudio")

SPEED_HOST = "speed.cloudflare.com"
SPEED_PATH = "/__down?bytes=1000000"


def _http_status_via(port, host, path, timeout=8):
    """Returns the HTTP status int, or None. Real TLS, through the proxy."""
    s = None
    try:
        s = socks5_connect("127.0.0.1", port, host, 443, timeout)
        import ssl
        ctx = ssl.create_default_context()
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        s = ctx.wrap_socket(s, server_hostname=host)
        req = (f"GET {path} HTTP/1.1\r\nHost: {host}\r\n"
               f"User-Agent: Mozilla/5.0 (Windows NT 10.0; Win64; x64)\r\n"
               f"Accept: */*\r\nConnection: close\r\n\r\n")
        s.sendall(req.encode())
        head = b""
        while b"\r\n" not in head and len(head) < 1024:
            chunk = s.recv(256)
            if not chunk:
                break
            head += chunk
        line = head.split(b"\r\n", 1)[0].decode("latin-1", "ignore")
        parts = line.split()
        if len(parts) >= 2 and parts[0].startswith("HTTP/"):
            return int(parts[1])
        return None
    except Exception:
        return None
    finally:
        if s is not None:
            try:
                s.close()
            except Exception:
                pass


def check_sites(port, names=None, timeout=8):
    """Returns {name: bool} for the sites that open through this proxy."""
    out = {}
    for name in (names or PROBES):
        host, hport, path, ok_prefix = PROBES[name]
        status = _http_status_via(port, host, path, timeout)
        out[name] = status is not None and any(str(status).startswith(p) for p in ok_prefix)
    return out


def essential_ok(sites):
    return all(sites.get(n, False) for n in ESSENTIAL)


def measure_speed(port, timeout=20):
    """Downloads 1 MB through the proxy; returns Mbps (float) or 0.0."""
    s = None
    try:
        s = socks5_connect("127.0.0.1", port, SPEED_HOST, 443, timeout)
        import ssl
        ctx = ssl.create_default_context()
        ctx.check_hostname = False
        ctx.verify_mode = ssl.CERT_NONE
        s = ctx.wrap_socket(s, server_hostname=SPEED_HOST)
        req = (f"GET {SPEED_PATH} HTTP/1.1\r\nHost: {SPEED_HOST}\r\n"
               f"User-Agent: Mozilla/5.0\r\nAccept: */*\r\nConnection: close\r\n\r\n")
        t0 = time.time()
        s.sendall(req.encode())
        total = 0
        started = False
        while True:
            chunk = s.recv(65536)
            if not chunk:
                break
            if not started:
                # skip headers
                idx = chunk.find(b"\r\n\r\n")
                if idx >= 0:
                    chunk = chunk[idx + 4:]
                    started = True
            total += len(chunk)
            if time.time() - t0 > timeout:
                break
        elapsed = max(time.time() - t0, 0.001)
        if total <= 0:
            return 0.0
        return round((total * 8) / elapsed / 1_000_000, 2)
    except Exception:
        return 0.0
    finally:
        if s is not None:
            try:
                s.close()
            except Exception:
                pass
