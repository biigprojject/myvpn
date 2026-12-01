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
import urllib.error
import urllib.request
import urllib.parse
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
    return _normalise_keys(raw)



def fetch_keys_via_worker(base: str, secret: str, timeout: int = 40):
    """Asks the seller's Worker for users.json directly (it serves it on the
    /usersjson route, gated by the same secret the collector uses for ingest).
    This removes the need for a GitHub PAT in the bot. Returns (keys, enforced)
    or (None, False) if the Worker could not serve it."""
    try:
        url = base.strip().rstrip("/") + "/usersjson"
        req = urllib.request.Request(
            url, headers={
                "x-ingest-secret": secret.strip(),
                "user-agent": "jungleman-collector",
            })
        with urllib.request.urlopen(req, timeout=timeout) as r:
            raw = json.loads(r.read().decode("utf-8", "replace"))
        return _normalise_keys(raw)
    except Exception as e:
        print("usersjson remote load failed, falling back to repo file:", e)
        return None, False


def _normalise_keys(raw):
    enforced = bool(raw.get("keys_enforced", True))
    out = []
    for item in raw.get("keys", []):
        h = str(item.get("h") or "").strip().lower()
        k = str(item.get("k") or item.get("code") or "").strip().upper()
        if not h and not k:
            continue
        out.append({
            "h": h,
            "k": k,
            "exp": str(item.get("exp") or "").strip(),
            "active": bool(item.get("active", True)),
            "name": str(item.get("name") or "")[:24],
        })
    return out, enforced


def geo_countries(ips, timeout=30):
    """Resolve exit IPs -> country codes with ip-api.com (batch, up to 100 per
    call, no key needed). Returns dict ip->countryCode, or None when the lookup
    cannot be done at all (network/DNS/API error)."""
    out = {}
    try:
        for chunk_start in range(0, len(ips), 100):
            chunk = ips[chunk_start:chunk_start + 100]
            payload = json.dumps([{"query": ip} for ip in chunk]).encode("utf-8")
            req = urllib.request.Request(
                "http://ip-api.com/batch?fields=status,countryCode,query",
                data=payload,
                headers={"content-type": "application/json", "user-agent": "jungleman-collector"},
            )
            try:
                with urllib.request.urlopen(req, timeout=timeout) as r:
                    rows = json.loads(r.read().decode("utf-8", "replace"))
            except Exception as e:
                print("geo lookup failed for a batch:", e)
                if chunk_start == 0:
                    return None
                continue
            for row in rows:
                if row.get("status") == "success":
                    out[str(row.get("query", ""))] = str(row.get("countryCode", "")).upper()
        return out
    except Exception as e:
        print("geo lookup error:", e)
        return None


def push_list(base: str, secret: str, text: str, timeout: int = 40) -> str:
    """Hands the tested list to the seller's Worker (Cloudflare KV).

    Nothing plaintext is published on GitHub any more: the Worker is the only
    place a client can get the list, and only with a live subscription code.
    """
    # a stray space/newline pasted into a secret must not turn into a 403
    url = base.strip().rstrip("/") + "/ingest"
    secret = secret.strip()
    if not secret:
        return "FAILED push secret is empty"
    req = urllib.request.Request(
        url,
        data=text.encode("utf-8"),
        method="POST",
        headers={
            "content-type": "text/plain; charset=utf-8",
            "x-ingest-secret": secret,
            "user-agent": "jungleman-collector",
        },
    )
    try:
        with urllib.request.urlopen(req, timeout=timeout) as r:
            return r.read().decode("utf-8", "replace")[:300]
    except urllib.error.HTTPError as e:
        # the Worker's own answer ("bad ingest secret", "too big", ...) is the
        # useful part — keep it in stats.json instead of a bare status line
        body = ""
        try:
            body = e.read().decode("utf-8", "replace")[:200]
        except Exception:                       # noqa: BLE001
            pass
        return f"FAILED HTTP {e.code}: {body or e.reason}"
    except Exception as e:                      # noqa: BLE001 - report, never crash the run
        return f"FAILED {type(e).__name__}: {e}"


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--limit", type=int, default=200, help="max links to publish")
    ap.add_argument("--out", default=str(ROOT / "data"))
    ap.add_argument("--workers", type=int, default=16)
    ap.add_argument("--deep", type=int, default=30, help="how many get a speed test")
    ap.add_argument("--push-url", default="", help="Worker base URL: list is POSTed to <url>/ingest")
    ap.add_argument("--push-secret", default="", help="value of the Worker's INGEST_SECRET")
    ap.add_argument("--countries", default="US,KR,AE,DE,FI,NL,FR,TR,AT,GB,CA,SG,JP,SE,PL",
                    help="only keep configs whose exit IP is in these countries (comma-separated). empty = no geo filter")
    ap.add_argument("--top-per-country", type=int, default=1,
                    help="publish only N best configs per country")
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

    # ---- geo filter: only the countries the seller asked for (exit IP)
    allowed = {x.strip().upper() for x in str(getattr(args, "countries", "") or "").split(",") if x.strip()}
    geo_note = {"allowed": sorted(allowed), "status": "disabled"}
    if allowed:
        ips = [c.exit_ip for c in alive if c.exit_ip]
        geos = geo_countries(ips) if ips else None
        if geos is None and ips:
            # lookup itself failed: keep the tested list rather than going dark
            geo_note = {"allowed": sorted(allowed), "status": "geo unavailable, kept unfiltered"}
        elif geos is not None:
            before = len(alive)
            geos_by_cfg = {}
            for c in alive:
                cc = geos.get(c.exit_ip or "", "")
                if cc in allowed:
                    c.country = cc
                    geos_by_cfg[id(c)] = cc
            kept = [c for c in alive if geos_by_cfg.get(id(c))]
            # one strongest config per country, in the order the seller listed
            order = [x.strip().upper() for x in str(getattr(args, "countries", "") or "").split(",") if x.strip()]
            picked = []
            for cc in order:
                picked.extend([c for c in kept if geos_by_cfg[id(c)] == cc][: max(1, args.top_per_country)])
            if own and own.alive and own not in picked:
                picked = [own] + picked
            alive = picked
            counts = {}
            for c in alive:
                cc = getattr(c, "country", "own" if c is own else "?")
                counts[cc] = counts.get(cc, 0) + 1
            geo_note = {"allowed": order, "status": "ok",
                        "before": before, "after": len(alive), "resolved": len(geos),
                        "per_country": counts}
            print(f"      geo filter {order}: {before} -> {len(alive)}  {counts}")

    print(f"      {len(alive)} alive")

    def with_country_tag(raw, cc, spd):
        name = cc if not spd else f"{cc} · {spd:.0f}Mbps"
        base = raw.split("#", 1)[0]
        return base + "#" + urllib.parse.quote(name, safe="")

    # the seller curated exactly one per country; flag it for the app UI
    alive = [c for c in alive]
    for c in alive:
        cc = getattr(c, "country", "")
        if cc:
            c.raw = with_country_tag(c.raw, cc, c.speed_mbps)

    print("[4/4] write bundle")
    published = alive[:args.limit]
    links = [c.raw for c in published if c.raw]
    bundle = "\n".join(links) + ("\n" if links else "")
    (out / "best.txt").write_text(bundle, encoding="utf-8")

    # ---- hard layer: the list goes to the Worker, not to a public branch
    push_state = "skipped (no --push-url / --push-secret)"
    if args.push_url and args.push_secret and links:
        push_state = push_list(args.push_url, args.push_secret, bundle)
        print(f"      push {args.push_url.rstrip('/')}/ingest -> {push_state}")
    elif links:
        print("      WARNING: list not pushed — set WORKER_URL / WORKER_SECRET secrets")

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
    # ---- subscriptions: the seller's Worker serves users.json directly;
    # fall back to the repo file for backward compatibility.
    keys, enforced = (None, False)
    if getattr(args, "push_url", "") and getattr(args, "push_secret", ""):
        keys, enforced = fetch_keys_via_worker(args.push_url, args.push_secret)
    if keys is None:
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
        "push": push_state,
        "geo": geo_note,
    }
    (out / "stats.json").write_text(json.dumps(stats, ensure_ascii=False, indent=1), encoding="utf-8")
    print(json.dumps(stats, ensure_ascii=False))


if __name__ == "__main__":
    main()
