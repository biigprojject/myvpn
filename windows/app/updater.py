"""Pulls the pre-tested, curated free list from the JungleMan Worker.

The Worker serves the exact list the collector deep-tested and the Android
app uses (plain-text links, refreshed every 15 minutes). Fetching from the
public sources still works as a fallback when the Worker is unreachable.
"""
import json
import urllib.request

from .parser import parse_subscription, parse_link

DEFAULT_UPDATE_URL = "https://jungleman-bot.feri63616.workers.dev/free"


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
