"""Test configs by running sing-box per config and doing real HTTP/TLS checks.

Two phases:
  1. liveness  — a temporary core per config, then a generate_204 request
  2. depth     — for the survivors, real TLS probes to YouTube / AI Studio and
                 (for the best few) a 1 MB throughput measurement
"""
import json
import os
import socket
import subprocess
import tempfile
import time
from concurrent.futures import ThreadPoolExecutor, as_completed

from .netutil import http_get_via_proxy
from .probes import check_sites, essential_ok, measure_speed

QUICK_TARGETS = ("youtube", "aistudio")


def _free_port():
    s = socket.socket()
    s.bind(("127.0.0.1", 0))
    p = s.getsockname()[1]
    s.close()
    return p


def _tcp_alive(host, port, timeout=2):
    """Fast pre-filter: skip configs whose server doesn't even accept TCP."""
    try:
        with socket.create_connection((host, port), timeout=timeout):
            return True
    except OSError:
        return False


def _wait_port(port, proc, timeout=4):
    t0 = time.time()
    while time.time() - t0 < timeout:
        if proc.poll() is not None:
            return False
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=0.5):
                return True
        except OSError:
            time.sleep(0.1)
    return False


def _with_core(cfg, singbox_bin, timeout, body):
    """Starts a throwaway core for `cfg` and runs body(port). False on failure."""
    if not _tcp_alive(cfg.server, cfg.port):
        return False
    port = _free_port()
    config = {
        "log": {"level": "error"},
        "inbounds": [{"type": "mixed", "tag": "in", "listen": "127.0.0.1", "listen_port": port}],
        "outbounds": [cfg.outbound, {"type": "direct", "tag": "direct"}],
    }
    with tempfile.NamedTemporaryFile("w", suffix=".json", delete=False, encoding="utf-8") as f:
        json.dump(config, f)
        path = f.name
    proc = None
    try:
        proc = subprocess.Popen(
            [str(singbox_bin), "run", "-c", path],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        if not _wait_port(port, proc):
            return False
        return body(port)
    except Exception:
        return False
    finally:
        if proc:
            proc.terminate()
            try:
                proc.wait(timeout=3)
            except Exception:
                proc.kill()
        try:
            os.unlink(path)
        except OSError:
            pass


def test_one(cfg, singbox_bin, timeout=8, deep=False, speed=False):
    """Liveness + (optionally) deep site probes + (optionally) throughput."""
    def body(port):
        t0 = time.time()
        data = http_get_via_proxy(port, "www.gstatic.com", "/generate_204", timeout=timeout)
        if not data:
            return False
        cfg.latency_ms = int((time.time() - t0) * 1000)
        cfg.alive = True

        try:
            ipdata = http_get_via_proxy(port, "api.ipify.org", "/", timeout=8)
            body_txt = ipdata.split(b"\r\n\r\n", 1)[-1].decode("utf-8", "ignore").strip()
            ip = body_txt.split()[0] if body_txt else ""
            if ip and all(ch in "0123456789abcdefABCDEF:." for ch in ip):
                cfg.exit_ip = ip
        except Exception:
            pass

        # does the heavy stuff actually open?
        cfg.sites = check_sites(port)
        cfg.essential = essential_ok(cfg.sites)

        if speed:
            cfg.speed_mbps = measure_speed(port)
        return True

    return _with_core(cfg, singbox_bin, timeout, body)


def _run(configs, singbox_bin, workers, on_progress, **kw):
    if not configs:
        return
    with ThreadPoolExecutor(max_workers=workers) as ex:
        futs = [ex.submit(test_one, c, singbox_bin, **kw) for c in configs]
        done = 0
        for _ in as_completed(futs):
            done += 1
            if on_progress:
                on_progress(done, len(configs))


def rank(configs, prefer=None):
    alive = [c for c in configs if c.alive]
    alive.sort(key=lambda c: c.score, reverse=True)
    if prefer is not None and prefer.alive:
        alive = [prefer] + [c for c in alive if c is not prefer]
    return alive


def test_all(configs, singbox_bin, workers=10, on_progress=None, prefer=None,
             deep_limit=24):
    """Full pipeline: liveness + site probes for all, then throughput for the
    best `deep_limit` survivors (the ones that actually reach heavy sites)."""
    _run(configs, singbox_bin, workers, on_progress)
    ranked = rank(configs, prefer)

    # throughput measurement only where it matters
    candidates = [c for c in ranked if c.tier in ("A", "B")][:deep_limit]
    if not candidates:
        candidates = ranked[:min(8, len(ranked))]
    if candidates:
        _run(candidates, singbox_bin, min(4, workers), None, speed=True)
    return rank(configs, prefer)
