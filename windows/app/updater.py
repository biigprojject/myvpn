"""Pulls the pre-tested, ranked config bundle that the GitHub Action publishes.

That file (best.txt) already went through the deep test, so the app can connect
within seconds instead of minutes — which is what makes sharing it with 30
people practical. Fetching from the sources directly still works as a fallback.
"""
import json
import urllib.request

from .parser import parse_subscription, parse_link

DEFAULT_UPDATE_URL = ""   # e.g. https://raw.githubusercontent.com/you/repo/data/best.txt


def _http_text(url, timeout=20):
    req = urllib.request.Request(url, headers={"User-Agent": "personal-vpn/2.0"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read().decode("utf-8", "ignore")


def fetch_best(url, on_log=None):
    """Returns (configs, meta_by_link). Empty list on any problem."""
    if not url:
        return [], {}
    try:
        text = _http_text(url)
    except Exception as e:
        if on_log:
            on_log(f"دریافت لیست آماده ناموفق: {e}")
        return [], {}

    meta = {}
    # best.json normally sits next to best.txt
    try:
        jurl = url.rsplit("/", 1)[0] + "/best.json"
        for row in json.loads(_http_text(jurl)):
            if row.get("link"):
                meta[row["link"]] = row
    except Exception:
        pass

    configs = []
    for c in parse_subscription(text):
        m = meta.get(c.raw)
        if m:
            c.name = m.get("name") or c.name
            c.latency_ms = int(m.get("latency_ms") or -1)
            c.speed_mbps = float(m.get("speed_mbps") or 0)
            c.sites = m.get("sites") or {}
            c.exit_ip = m.get("exit_ip") or ""
            c.essential = bool(c.sites.get("youtube") and c.sites.get("aistudio"))
            c.alive = True
        configs.append(c)
    if on_log:
        on_log(f"{len(configs)} کانفیگ آماده از سرور به‌روزرسانی دریافت شد")
    return configs, meta
