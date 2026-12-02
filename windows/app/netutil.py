"""Minimal SOCKS5 client + HTTP-over-proxy helper (stdlib only)."""
import ipaddress
import socket
import ssl
import struct


def socks5_connect(proxy_host, proxy_port, target_host, target_port, timeout=10):
    """Connect through a SOCKS5 proxy, return a connected socket."""
    s = socket.create_connection((proxy_host, proxy_port), timeout=timeout)
    s.settimeout(timeout)
    try:
        ip = ipaddress.ip_address(target_host)
    except ValueError:
        ip = None
    # greeting: version 5, one method (no auth)
    s.sendall(b"\x05\x01\x00")
    resp = s.recv(2)
    if resp != b"\x05\x00":
        s.close()
        raise ConnectionError("SOCKS5 proxy refused (no-auth not accepted)")
    # CONNECT request — IP literals go out as IP ATYP so no resolver is
    # involved anywhere on the path; anything else as domain
    if ip is not None:
        atyp = b"\x01" if ip.version == 4 else b"\x04"
        req = b"\x05\x01\x00" + atyp + ip.packed
        req += struct.pack("!H", target_port)
    else:
        host_b = target_host.encode()
        req = b"\x05\x01\x00\x03" + bytes([len(host_b)]) + host_b + struct.pack("!H", target_port)
    s.sendall(req)
    resp = s.recv(4)
    if len(resp) < 4 or resp[1] != 0x00:
        s.close()
        raise ConnectionError("SOCKS5 CONNECT failed")
    atyp = resp[3]
    if atyp == 0x01:        # IPv4
        s.recv(6)
    elif atyp == 0x03:      # domain
        ln = s.recv(1)[0]
        s.recv(ln + 2)
    elif atyp == 0x04:      # IPv6
        s.recv(18)
    return s


def http_get_via_proxy(proxy_port, host, path="/", timeout=10, use_tls=False):
    """HTTP GET through a local SOCKS/mixed proxy on 127.0.0.1:proxy_port."""
    s = socks5_connect("127.0.0.1", proxy_port, host, 443 if use_tls else 80, timeout)
    if use_tls:
        ctx = ssl.create_default_context()
        s = ctx.wrap_socket(s, server_hostname=host)
    req = (f"GET {path} HTTP/1.1\r\nHost: {host}\r\n"
           f"User-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n")
    s.sendall(req.encode())
    data = b""
    while True:
        chunk = s.recv(4096)
        if not chunk:
            break
        data += chunk
        if len(data) > 65536:
            break
    s.close()
    return data


_ANYCAST = (("1.1.1.1", "cp.cloudflare.com", "/generate_204"),
            ("8.8.8.8", "dns.google", "/resolve?name=one.one.one.one&type=A"))


def any_tls_204(proxy_port, timeout=6):
    """TLS GET against a literal anycast IP through the local mixed proxy.

    No DNS anywhere: the SOCKS5 target is an IP literal (ATYP IPv4) and TLS
    uses SNI. Iranian DPI resets plain HTTP/80, and poisoned resolvers make
    even correct-looking domain checks useless — so this proves liveness.
    Returns (ok, detail).
    """
    for host, sni, path in _ANYCAST:
        try:
            s = socks5_connect("127.0.0.1", proxy_port, host, 443, timeout)
            ctx = ssl.create_default_context()
            s = ctx.wrap_socket(s, server_hostname=sni)
            req = (f"GET {path} HTTP/1.1\r\nHost: {sni}\r\n"
                   f"User-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n")
            s.sendall(req.encode())
            data = s.recv(512)
            s.close()
            if data:
                return True, ""
            return False, f"{host}: TLS ok but empty reply"
        except Exception as e:
            last = f"{host}: {type(e).__name__}: {e}"
    return False, last
