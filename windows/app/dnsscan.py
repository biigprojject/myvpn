"""Experimental DNS probes, not end-to-end tunnel tests.

The scores are preliminary diagnostics only and do not establish that a DNS
resolver can carry a tunnel or that its answers are trustworthy.
"""
import csv
import random
import socket
import struct
import threading
from concurrent.futures import ThreadPoolExecutor

# ---------------------------------------------------------------- DNS wire


def _encode_name(name):
    out = b""
    for part in name.rstrip(".").split("."):
        label = part.encode("idna")
        if not 0 < len(label) <= 63:
            raise ValueError("invalid DNS label")
        out += bytes([len(label)]) + label
    return out + b"\x00"


def _query(name, qtype=1, edns_size=0, rd=True):
    """Build a DNS query packet. qtype: 1=A 2=NS 16=TXT 28=AAAA 255=ANY"""
    tid = random.randint(0, 65535)
    flags = 0x0100 if rd else 0
    ar = 1 if edns_size else 0
    hdr = struct.pack(">HHHHHH", tid, flags, 1, 0, 0, ar)
    q = _encode_name(name) + struct.pack(">HH", qtype, 1)
    if edns_size:
        # OPT pseudo-RR: root name, type 41, class=udp size, ttl 0, rdlen 0
        q += b"\x00" + struct.pack(">HHIH", 41, edns_size, 0, 0)
    return tid, hdr + q


def _skip_name(data, pos):
    """Skip a possibly compressed DNS name without following pointers."""
    while True:
        if pos >= len(data):
            raise ValueError("truncated name")
        size = data[pos]
        if size & 0xC0 == 0xC0:
            if pos + 1 >= len(data):
                raise ValueError("truncated pointer")
            return pos + 2
        if size & 0xC0 or size > 63:
            raise ValueError("invalid label")
        pos += 1
        if not size:
            return pos
        pos += size
        if pos > len(data):
            raise ValueError("truncated label")


def _parse(resp):
    """Return (rcode, answer_count, EDNS size) for a complete DNS reply."""
    if len(resp) < 12:
        return None
    try:
        _tid, flags, qd, an, ns, ar = struct.unpack(">HHHHHH", resp[:12])
        if not flags & 0x8000 or flags & 0x0200:  # response, not truncated
            return None
        pos = 12
        for _ in range(qd):
            pos = _skip_name(resp, pos)
            if pos + 4 > len(resp):
                return None
            pos += 4
        edns = 0
        for _ in range(an + ns + ar):
            pos = _skip_name(resp, pos)
            if pos + 10 > len(resp):
                return None
            rtype, rclass, _ttl, rdlen = struct.unpack(">HHIH", resp[pos:pos + 10])
            pos += 10
            if pos + rdlen > len(resp):
                return None
            if rtype == 41:
                edns = rclass
            pos += rdlen
        return flags & 0xF, an, edns
    except (ValueError, struct.error):
        return None



def _ask(ip, name, qtype=1, edns_size=0, timeout=2.0, tcp=False):
    """Ask one resolver. Returns (rcode, answers, edns) or None."""
    tid, pkt = _query(name, qtype, edns_size)
    try:
        if tcp:
            with socket.create_connection((ip, 53), timeout=timeout) as s:
                s.sendall(struct.pack(">H", len(pkt)) + pkt)
                hdr = b""
                while len(hdr) < 2:
                    chunk = s.recv(2 - len(hdr))
                    if not chunk:
                        return None
                    hdr += chunk
                ln = struct.unpack(">H", hdr)[0]
                data = b""
                while len(data) < ln:
                    chunk = s.recv(ln - len(data))
                    if not chunk:
                        break
                    data += chunk
        else:
            with socket.socket(socket.AF_INET, socket.SOCK_DGRAM) as s:
                s.settimeout(timeout)
                s.connect((ip, 53))
                s.send(pkt)
                data = s.recv(4096)
        if len(data) < 12 or struct.unpack(">H", data[:2])[0] != tid:
            return None
        return _parse(data)
    except OSError:
        return None


# ---------------------------------------------------------------- probes


def probe_resolver(ip, domain, timeout=2.0, tcp=False):
    """Score one resolver 0-6. Returns dict with score + per-probe badges."""
    r = {"ip": ip, "score": 0, "NS": False, "TXT": False, "RND": False,
         "DPI": False, "EDNS": False, "NXD": False, "edns_size": 0}
    base = domain.rstrip(".")
    parent = ".".join(base.split(".")[1:]) if "." in base else base

    # NS: resolver follows delegation for the parent zone
    res = _ask(ip, parent, qtype=2, timeout=timeout, tcp=tcp)
    if res and res[0] == 0 and res[1] > 0:
        r["NS"] = True
        r["score"] += 1

    # TXT: returns TXT records (tunnel downstream rides on TXT)
    res = _ask(ip, base, qtype=16, timeout=timeout, tcp=tcp)
    if res and res[0] == 0 and res[1] > 0:
        r["TXT"] = True
        r["score"] += 1

    # RND: queries upstream for a never-seen random subdomain
    rnd = f"{random.randint(10**8, 10**9-1)}.{base}"
    res = _ask(ip, rnd, qtype=1, timeout=timeout, tcp=tcp)
    if res is not None and res[0] in (0, 3):  # NOERROR or NXDOMAIN both prove upstream
        r["RND"] = True
        r["score"] += 1

    # DPI: long base32-style TXT query gets through (tunnel-shaped traffic)
    long_q = ".".join(("a" * 40, "b" * 40, "c" * 40, base))
    res = _ask(ip, long_q, qtype=16, timeout=timeout, tcp=tcp)
    if res is not None and res[0] in (0, 3):
        r["DPI"] = True
        r["score"] += 1

    # EDNS: supports large responses (>512). 1232 is the target.
    res = _ask(ip, base, qtype=16, edns_size=1232, timeout=timeout, tcp=tcp)
    if res and res[2] >= 512:
        r["EDNS"] = True
        r["edns_size"] = res[2]
        r["score"] += 1

    # NXD: proper NXDOMAIN for a non-existent name (not hijacked)
    nx = f"no-such-host-{random.randint(10**6, 10**7-1)}.{base}"
    res = _ask(ip, nx, qtype=1, timeout=timeout, tcp=tcp)
    if res and res[0] == 3:  # NXDOMAIN
        r["NXD"] = True
        r["score"] += 1

    return r


def scan(ips, domain, timeout=2.0, workers=20, tcp_fallback=True):
    """Scan many resolvers in parallel. Returns list of result dicts."""
    results = []
    lock = threading.Lock()

    def work(ip):
        r = probe_resolver(ip, domain, timeout=timeout)
        if r["score"] < 3 and tcp_fallback:
            r2 = probe_resolver(ip, domain, timeout=timeout, tcp=True)
            if r2["score"] > r["score"]:
                r = r2
        with lock:
            results.append(r)

    with ThreadPoolExecutor(max_workers=workers) as ex:
        list(ex.map(work, ips))
    results.sort(key=lambda x: -x["score"])
    return results


def save_csv(results, path):
    fields = ["ip", "score", "NS", "TXT", "RND", "DPI", "EDNS", "edns_size", "NXD"]
    with open(path, "w", newline="", encoding="utf-8") as f:
        w = csv.DictWriter(f, fieldnames=fields, extrasaction="ignore")
        w.writeheader()
        for r in results:
            w.writerow(r)
