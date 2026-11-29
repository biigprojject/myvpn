"""Minimal SOCKS5 client + HTTP-over-proxy helper (stdlib only)."""
import socket
import ssl
import struct


def socks5_connect(proxy_host, proxy_port, target_host, target_port, timeout=10):
    """Connect through a SOCKS5 proxy, return a connected socket."""
    s = socket.create_connection((proxy_host, proxy_port), timeout=timeout)
    s.settimeout(timeout)
    # greeting: version 5, one method (no auth)
    s.sendall(b"\x05\x01\x00")
    resp = s.recv(2)
    if resp != b"\x05\x00":
        s.close()
        raise ConnectionError("SOCKS5 proxy refused (no-auth not accepted)")
    # CONNECT request with domain name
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
