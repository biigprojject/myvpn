"""Fetch free config subscriptions from public sources."""
import random
import urllib.request

from .parser import parse_subscription

# Public sources, updated hourly by their maintainers.
# The app merges them all, dedups, samples each list (some are huge dumps of
# 100k+ configs), tests the sample live and keeps the alive ones.
DEFAULT_SOURCES = [
    # pre-tested & latency-sorted lists (small, high quality)
    "https://raw.githubusercontent.com/mehrtat/vless-collector/main/sub.txt",
    "https://raw.githubusercontent.com/mehrtat/vless-collector/main/vless.txt",
    "https://raw.githubusercontent.com/VPNLK-online/VPNLK.online/main/configs/vmess-sub.txt",
    # big unfiltered dumps (sampled)
    "https://raw.githubusercontent.com/sevcator/5ubscrpt10n/main/protocols/vl.txt",
    "https://raw.githubusercontent.com/sevcator/5ubscrpt10n/main/protocols/vm.txt",
    "https://raw.githubusercontent.com/sevcator/5ubscrpt10n/main/protocols/tr.txt",
    "https://raw.githubusercontent.com/sevcator/5ubscrpt10n/main/protocols/ss.txt",
    "https://raw.githubusercontent.com/barry-far/V2ray-config/main/Splitted-By-Protocol/vless.txt",
    "https://raw.githubusercontent.com/barry-far/V2ray-config/main/Splitted-By-Protocol/vmess.txt",
    # big public aggregators (base64 subscriptions, verified reachable)
    "https://raw.githubusercontent.com/ALIILAPRO/v2rayNG-Config/main/server.txt",
    "https://raw.githubusercontent.com/ripaojiedian/freenode/main/sub",
    "https://raw.githubusercontent.com/mahdibland/ShadowsocksAggregator/master/Eternity",
    "https://raw.githubusercontent.com/freefq/free/master/v2",
]


def fetch_url(url, timeout=25):
    req = urllib.request.Request(url, headers={"User-Agent": "Mozilla/5.0 (personal-vpn)"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        return r.read().decode("utf-8", "ignore")


def fetch_all(sources=None, timeout=25, on_log=None, per_source_cap=300, total_cap=1000):
    sources = sources or DEFAULT_SOURCES
    merged = []
    for url in sources:
        try:
            text = fetch_url(url, timeout)
            cfgs = parse_subscription(text)
            for c in cfgs:
                c.source = url
            # Huge dumps (100k+ lines) can't be tested fully: shuffle + sample.
            # Small curated lists stay untouched (and keep their order).
            if len(cfgs) > per_source_cap:
                random.shuffle(cfgs)
                cfgs = cfgs[:per_source_cap]
            if on_log:
                on_log(f"{url} -> {len(cfgs)} configs")
            merged.extend(cfgs)
        except Exception as e:
            if on_log:
                on_log(f"خطا در دریافت {url}: {e}")
    # global dedup
    seen = set()
    out = []
    for c in merged:
        key = (c.protocol, c.server, c.port, c.raw)
        if key in seen:
            continue
        seen.add(key)
        out.append(c)
    if len(out) > total_cap:
        random.shuffle(out)
        out = out[:total_cap]
    return out
