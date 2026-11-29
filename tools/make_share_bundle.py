#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""Splits the tested bundle into one private bundle per person.

Why: the configs come from public sources, but the *curated, working* list is
what keeps things fast. If 500 strangers use the same 30 nodes they die. So
each of your 20–30 people gets their own small bundle behind an unguessable
URL: revoking one person is deleting one gist, and nobody can see the others.

Usage:
  python tools/make_share_bundle.py --best data/best.txt --people 25 --out share
  python tools/make_share_bundle.py ... --gh      # also upload secret gists

Without --gh the files are written locally and you upload them wherever you
like (secret gist, a private server, an unlisted URL...).
"""
import argparse
import json
import shutil
import subprocess
import sys
from pathlib import Path


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--best", default="data/best.txt")
    ap.add_argument("--people", type=int, default=25)
    ap.add_argument("--per-person", type=int, default=0,
                    help="links per person (0 = split evenly)")
    ap.add_argument("--out", default="share")
    # every bundle repeats the top few links so everyone has the best servers
    ap.add_argument("--shared-top", type=int, default=3)
    ap.add_argument("--gh", action="store_true", help="create secret gists with the gh CLI")
    args = ap.parse_args()

    best = Path(args.best)
    if not best.exists():
        print(f"{best} not found — run tools/collect.py first (or let the Action do it).")
        return 1

    links = [l.strip() for l in best.read_text(encoding="utf-8").splitlines()
             if l.strip() and "://" in l]
    if not links:
        print(f"{best} is empty")
        return 1

    out = Path(args.out)
    if out.exists():
        shutil.rmtree(out)
    out.mkdir(parents=True)

    top = links[:args.shared_top]
    rest = links[args.shared_top:]
    per = args.per_person or max(5, -(-len(rest) // args.people))
    n_people = args.people if not args.per_person else min(args.people,
                                                          -(-len(rest) // per) or 1)

    manifest = []
    for i in range(n_people):
        chunk = rest[i * per:(i + 1) * per]
        if not chunk:
            chunk = rest[:per]           # small lists: everyone shares all
        name = f"person-{i + 1:02d}"
        path = out / f"{name}.txt"
        path.write_text("\n".join(top + chunk) + "\n", encoding="utf-8")
        manifest.append({"person": name, "file": str(path), "links": len(top) + len(chunk)})

    (out / "manifest.json").write_text(json.dumps(manifest, ensure_ascii=False, indent=1),
                                       encoding="utf-8")

    print(f"{len(links)} configs -> {n_people} bundles "
          f"({len(top)} shared + ~{per} personal each)\n")
    print("Give each person ONE line below, they paste it into:")
    print("   اپ → تنظیمات → «آدرس به‌روزرسانی خودکار»  → ذخیره → به‌روزرسانی\n")

    if args.gh:
        if shutil.which("gh") is None:
            print("gh CLI not found: https://cli.github.com — upload the files manually.")
            args.gh = False

    for m in manifest:
        url = ""
        if args.gh:
            try:
                r = subprocess.run(
                    ["gh", "gist", "create", "--secret", "--desc",
                     f"vpn bundle {m['person']}", m["file"]],
                    capture_output=True, text=True, check=True)
                gist = r.stdout.strip()
                # raw URL for the file inside the gist
                url = gist.rstrip("/") + "/raw"
            except Exception as e:
                print(f"  ! gist failed for {m['person']}: {e}")
        print(f"  {m['person']:10s} {m['links']:3d} cfg   {url or '(file: ' + m['file'] + ')'}")

    print("\nHow to revoke somebody: delete their gist/file. Nobody else is affected.")
    return 0


if __name__ == "__main__":
    sys.exit(main())
