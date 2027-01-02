"""Offline state for the war ladder — everything the app needs when the
internet is gone, saved while it still works.

Location (Windows): %APPDATA%/JungleMan/war/  (never inside the repo)
  warp_account.json   WARP enrolment (private key, reserved bytes)
  resolvers.csv       DNS resolvers found by dnsscan (scored)
  links.json          slipnet:// configs
  state.json          which layer was locked last time
"""
import json
import os
from pathlib import Path

WAR_FILES = ("warp_account.json", "resolvers.csv", "links.json", "state.json")


def default_dir():
    base = os.environ.get("APPDATA") or str(Path.home() / ".config")
    return Path(base) / "JungleMan" / "war"


class WarStore:
    def __init__(self, root=None):
        self.root = Path(root) if root else default_dir()
        self.root.mkdir(parents=True, exist_ok=True, mode=0o700)

    # ------------------------------------------------------------- raw helpers
    def _p(self, name):
        return self.root / name

    def _read_json(self, name, default):
        try:
            return json.loads(self._p(name).read_text(encoding="utf-8"))
        except Exception:
            return default

    def _write_json(self, name, data):
        tmp = self._p(name + ".tmp")
        tmp.write_text(json.dumps(data, ensure_ascii=False, indent=2),
                       encoding="utf-8")
        if os.name != "nt":
            os.chmod(tmp, 0o600)
        tmp.replace(self._p(name))

    # ------------------------------------------------------------- warp account
    def save_warp_account(self, account):
        self._write_json("warp_account.json", account or {})

    def load_warp_account(self):
        data = self._read_json("warp_account.json", None)
        if not isinstance(data, dict) or not data.get("private_key"):
            return None
        return data

    def has_warp(self):
        return self.load_warp_account() is not None

    # ------------------------------------------------------------------ resolvers
    def save_resolvers(self, rows):
        """rows: list of dicts (from dnsscan) — best scores first, max 8."""
        rows = sorted(rows or [], key=lambda r: -int(r.get("score", 0)))[:8]
        out = ["resolver,score,ip,ts"]
        for r in rows:
            ip = r.get("resolver") or r.get("ip") or ""
            score = int(r.get("score", 0))
            out.append(f"{ip},{score},{ip},{r.get('ts', '')}")
        self._p("resolvers.csv").write_text("\n".join(out) + "\n",
                                            encoding="utf-8")
        return len(rows)

    def load_resolvers(self):
        p = self._p("resolvers.csv")
        if not p.exists():
            return []
        rows = []
        for line in p.read_text(encoding="utf-8").splitlines()[1:]:
            parts = line.split(",")
            if not parts or not parts[0]:
                continue
            try:
                score = int(parts[1]) if len(parts) > 1 else 0
            except ValueError:
                score = 0
            rows.append({"resolver": parts[0], "score": score})
        return rows

    # ---------------------------------------------------------------- slipnet
    def save_links(self, links):
        clean = [str(x).strip() for x in (links or [])
                 if str(x).strip().startswith("slipnet://")]
        self._write_json("links.json", clean)
        return len(clean)

    def load_links(self):
        data = self._read_json("links.json", [])
        if not isinstance(data, list):
            return []
        return [x for x in data if isinstance(x, str)
                and x.startswith("slipnet://")]

    def add_link(self, link):
        links = self.load_links()
        link = (link or "").strip()
        if link and link not in links:
            links.append(link)
        return self.save_links(links)

    # ------------------------------------------------------------------- state
    def save_state(self, state):
        self._write_json("state.json", state or {})

    def load_state(self):
        data = self._read_json("state.json", {})
        return data if isinstance(data, dict) else {}

    # ------------------------------------------------------------------ summary
    def summary(self):
        return {
            "dir": str(self.root),
            "warp": self.has_warp(),
            "resolvers": len(self.load_resolvers()),
            "links": len(self.load_links()),
            "last_layer": self.load_state().get("layer", ""),
        }
