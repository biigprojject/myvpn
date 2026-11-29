#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Collects, deep-tests and ranks free configs, then writes a small bundle.

Run by .github/workflows/collect.yml every 15 minutes (public repo = free).
You can also run it locally:  python tools/collect.py --limit 150 --out data
"""
import argparse
import json
import sys
import time
from datetime import datetime, timezone
from pathlib import Path

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "windows"))

from app.core_manager import ensure_core          # noqa: E402
from app.sources import fetch_all, DEFAULT_SOURCES  # noqa: E402
from app.tester import test_all                    # noqa: E402
from app.parser import parse_link                  # noqa: E402


def load_keys(path):
    """users.json -> [{k, exp, active, name}].  Missing file = no enforcement."""
    try:
        raw = json.loads(Path(path).read_text(encoding="utf-8"))
    except Exception:
        return [], False
    enforced = bool(raw.get("keys_enforced", True))
    out = []
    for item in raw.get("keys", []):
        # "h" is the SHA-256 of the code: the public repo never contains a code
        h = str(item.get("h") or "").strip().lower()
        k = str(item.get("k") or item.get("code") or "").strip().upper()
        if not h and not k:
            continue
        out.append({
            "h": h,
            "k": k,                      # legacy plain codes still work
            "exp": str(item.get("exp") or "").strip(),
            "active": bool(item.get("active", True)),
            "name": str(item.get("name") or "")[:24],
        })
    return out, enforced



def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--limit", type=int, default=200, help="max links to publish")
    ap.add_argument("--out", default=str(ROOT / "data"))
    ap.add_argument("--workers", type=int, default=16)
    ap.add_argument("--deep", type=int, default=30, help="how many get a speed test")
    ap.add_argument("--max-candidates", type=int, default=320,
                    help="cap on how many configs get tested (keeps CI bounded)")
    ap.add_argument("--own-link", default="", help="optional: pin your own server first")
    args = ap.parse_args()

    out = Path(args.out)
    out.mkdir(parents=True, exist_ok=True)

    t0 = time.time()
    print("[1/4] core")
    singbox = ensure_core(ROOT / "bin", on_log=print)

    print("[2/4] fetch")
    configs = fetch_all(DEFAULT_SOURCES, on_log=print)
    if len(configs) > args.max_candidates:
        import random
        random.shuffle(configs)
        configs = configs[:args.max_candidates]
    print(f"      {len(configs)} unique candidates")

    own = None
    if args.own_link:
        own = parse_link(args.own_link)
        if own:
            own.name = "★ own server"
            configs = [own] + configs

    print("[3/4] live test + deep probes (youtube / ai studio / instagram / ...)")
    last = [0]

    def progress(done, total):
        if done - last[0] >= 25 or done == total:
            last[0] = done
            print(f"      {done}/{total}", flush=True)

    alive = test_all(configs, singbox, workers=args.workers,
                     on_progress=progress, prefer=own, deep_limit=args.deep)

    if own and own.alive:
        alive = [own] + [c for c in alive if c is not own]

    print(f"      {len(alive)} alive")

    print("[4/4] write bundle")
    published = alive[:args.limit]
    links = [c.raw for c in published if c.raw]
    (out / "best.txt").write_text("\n".join(links) + ("\n" if links else ""), encoding="utf-8")

    rows = []
    for c in published:
        rows.append({
            "name": c.name,
            "protocol": c.protocol,
            "server": c.server,
            "port": c.port,
            "tier": c.tier,
            "latency_ms": c.latency_ms,
            "speed_mbps": c.speed_mbps,
            "sites": c.sites,
            "exit_ip": c.exit_ip,
            "link": c.raw,
        })
    (out / "best.json").write_text(json.dumps(rows, ensure_ascii=False, indent=1), encoding="utf-8")

    tiers = {}
    for c in published:
        tiers[c.tier] = tiers.get(c.tier, 0) + 1
    # ---- subscriptions: copy the seller's users.json into the published stats
    # so the app can check a code in one request (allowed / expired / revoked).
    keys, enforced = load_keys(ROOT / "users.json")
    stats = {
        "keys_enforced": enforced,
        "keys": keys,
        "generated_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "candidates": len(configs),
        "alive": len(alive),
        "published": len(published),
        "tiers": tiers,
        "best_speed_mbps": max((c.speed_mbps for c in published), default=0),
        "seconds": round(time.time() - t0, 1),
    }
    (out / "stats.json").write_text(json.dumps(stats, ensure_ascii=False, indent=1), encoding="utf-8")
    print(json.dumps(stats, ensure_ascii=False))


if __name__ == "__main__":
    main()
