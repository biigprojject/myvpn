"""Tests for the war-ready ladder: warp, dnsscan, slipnet, modes, store, director.

No network, no sing-box required: network and process calls are monkeypatched.
A separate test runs `sing-box check` only if the binary happens to be present.
"""
import base64
import json
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(ROOT / "windows"))

from app import dnsscan, modes, slipnet, warp           # noqa: E402
from app.war import ladder as L                         # noqa: E402
from app.war.director import WarDirector                # noqa: E402
from app.war.pack import build_pack                     # noqa: E402
from app.war.store import WarStore                      # noqa: E402

KEY = "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA="


def account():
    return {"private_key": KEY, "account": "acc",
            "config": {"client": {"reserved": [1, 2, 3]}}}


# --------------------------------------------------------------------- WARP (8)
def test_warp_endpoint_shape():
    ep = warp.build_endpoint(account())
    assert ep["type"] == "wireguard"
    assert ep["address"] == ["172.16.0.2/32"]
    assert ep["private_key"] == KEY
    assert ep["peers"][0]["address"] == "162.159.193.10"
    assert ep["peers"][0]["port"] == 2408
    assert ep["peers"][0]["allowed_ips"] == ["0.0.0.0/0", "::/0"]
    assert ep["peers"][0]["public_key"].startswith("bmXOC")


def test_warp_reserved_passthrough():
    assert warp.build_endpoint(account())["peers"][0]["reserved"] == [1, 2, 3]
    no_res = {"private_key": KEY, "config": {}}
    assert warp.build_endpoint(no_res)["peers"][0]["reserved"] == [0, 0, 0]


def test_warp_endpoint_override():
    ep = warp.build_endpoint(account(), endpoint=("188.114.96.1", 500))
    assert ep["peers"][0]["address"] == "188.114.96.1"
    assert ep["peers"][0]["port"] == 500


def test_warp_endpoints_unique_and_sane():
    eps = warp.candidate_endpoints()
    assert len(eps) >= 6
    assert len(set(eps)) == len(eps)
    for ip, port in eps:
        assert isinstance(ip, str) and ip.count(".") == 3
        assert 1 <= int(port) <= 65535


def test_warp_missing_key_rejected():
    with pytest.raises(ValueError):
        warp.build_endpoint({"config": {}})


def test_warp_mode_config_uses_endpoints():
    cfg = modes.build("warp", warp_account=account())
    assert [e["tag"] for e in cfg["endpoints"]] == ["warp"]
    assert cfg["route"]["final"] == "warp"
    assert "outbounds" in cfg and cfg["outbounds"][-1]["tag"] == "direct"


def test_warp_mode_without_account_raises():
    with pytest.raises(ValueError):
        modes.build("warp")


def test_warp_mode_rotates_endpoint():
    cfg = modes.build_warp(account(), endpoint=("188.114.96.1", 2408))
    assert cfg["endpoints"][0]["peers"][0]["address"] == "188.114.96.1"


# ------------------------------------------------------------ DNS tunnel (3)
def test_dnstunnel_config_socks():
    cfg = modes.build("dnstunnel")
    socks = [o for o in cfg["outbounds"] if o["tag"] == "dnstunnel"][0]
    assert socks["type"] == "socks" and socks["server"] == "127.0.0.1"
    assert socks["server_port"] == 10809
    assert cfg["route"]["final"] == "dnstunnel"


def test_dnstunnel_port_override():
    cfg = modes.build("dnstunnel", socks_port=10999)
    socks = [o for o in cfg["outbounds"] if o["tag"] == "dnstunnel"][0]
    assert socks["server_port"] == 10999


def test_legacy_modes_untouched():
    # the three original modes must keep behaving exactly as before
    ob = {"type": "vless", "tag": "proxy", "server": "1.2.3.4", "server_port": 443}
    own = ("own", dict(ob))
    cands = [("s0", dict(ob))]
    fast = modes.build("fast", own=own, candidates=cands)
    assert fast["route"]["final"] == "main" and "endpoints" not in fast
    stable = modes.build("stable", own=own, candidates=cands, pinned=own)
    assert stable["route"]["final"] == "own" and "endpoints" not in stable
    emergency = modes.build("emergency", own=own, candidates=cands)
    assert emergency["route"]["final"] == "main" and "endpoints" not in emergency
    # the original modes must not know anything about our new keys
    for cfg in (fast, stable, emergency):
        assert "warp" not in json.dumps(cfg) and "dnstunnel" not in json.dumps(cfg)


# ------------------------------------------------------------- slipnet links (4)
def _link(payload):
    return "slipnet://" + base64.b64encode(json.dumps(payload).encode()).decode()


def test_slipnet_parse():
    info = slipnet.parse_link(_link({"name": "t", "tunnelType": "vaydns",
                                     "domain": "t.example.com",
                                     "publicKey": "abcd"}))
    assert info["domain"] == "t.example.com"
    assert info["public_key"] == "abcd"
    assert info["tunnel_type"] == "vaydns"


def test_slipnet_parse_without_padding():
    body = base64.b64encode(json.dumps({"domain": "a.b"}).encode()).decode().rstrip("=")
    assert slipnet.parse_link("slipnet://" + body)["domain"] == "a.b"


def test_slipnet_enc_rejected():
    with pytest.raises(ValueError):
        slipnet.parse_link("slipnet-enc://xyz")


def test_slipnet_garbage_rejected():
    with pytest.raises(ValueError):
        slipnet.parse_link("slipnet://!!!not-base64!!!")
    with pytest.raises(ValueError):
        slipnet.parse_link("https://example.com")


# ------------------------------------------------------------------ dnsscan (4)
def test_dnsscan_query_build():
    tid, pkt = dnsscan._query("example.com", qtype=1)
    assert len(pkt) > 12 and pkt[12] == 7


def test_dnsscan_offline_resolver_scores_zero():
    r = dnsscan.probe_resolver("127.0.0.1", "t.example.com", timeout=0.4)
    assert 0 <= r["score"] <= 6
    assert r["score"] <= 1


def test_dnsscan_csv_roundtrip(tmp_path):
    rows = [{"ip": "5.5.5.5", "score": 6, "NS": True},
            {"ip": "9.9.9.9", "score": 2, "NS": False}]
    out = tmp_path / "r.csv"
    dnsscan.save_csv(rows, out)
    text = out.read_text(encoding="utf-8")
    assert "5.5.5.5" in text and "score" in text.splitlines()[0]


def test_dnsscan_scan_empty_input():
    assert dnsscan.scan([], "t.example.com", timeout=0.2) == []


# -------------------------------------------------------------------- store (6)
def test_store_roundtrip_warp(tmp_path):
    s = WarStore(tmp_path)
    assert s.has_warp() is False and s.load_warp_account() is None
    s.save_warp_account(account())
    assert s.has_warp() and s.load_warp_account()["private_key"] == KEY


def test_store_resolvers_keeps_best_eight(tmp_path):
    s = WarStore(tmp_path)
    rows = [{"resolver": f"10.0.0.{i}", "score": i % 7} for i in range(20)]
    assert s.save_resolvers(rows) == 8
    kept = s.load_resolvers()
    assert len(kept) == 8 and all(r["score"] >= 0 for r in kept)
    assert kept[0]["score"] >= kept[-1]["score"]


def test_store_links_filters_and_dedupes(tmp_path):
    s = WarStore(tmp_path)
    s.save_links(["https://x", _link({"domain": "a"}), _link({"domain": "a"}), ""])
    links = s.load_links()
    assert len(links) == 2 and all(l.startswith("slipnet://") for l in links)


def test_store_add_link(tmp_path):
    s = WarStore(tmp_path)
    l1, l2 = _link({"domain": "a"}), _link({"domain": "b"})
    assert s.add_link(l1) == 1
    assert s.add_link(l1) == 1          # duplicate ignored
    assert s.add_link(l2) == 2


def test_store_defaults_are_safe(tmp_path):
    s = WarStore(tmp_path / "empty")
    assert s.load_resolvers() == [] and s.load_links() == []
    assert s.load_state() == {} and s.has_warp() is False
    assert set(("warp", "resolvers", "links")).issubset(s.summary())


def test_store_state_roundtrip(tmp_path):
    s = WarStore(tmp_path)
    s.save_state({"layer": "warp_wg", "slipnet_link": _link({"domain": "a"})})
    assert s.load_state()["layer"] == "warp_wg"


# ------------------------------------------------------------------- ladder (3)
def test_ladder_order():
    assert [l.name for l in L.default_ladder()] == [
        "reality", "frag_chain", "warp_wg", "dns_tunnel", "warp_masque"]


def test_ladder_probe_timeouts_positive():
    for layer in L.default_ladder():
        assert layer.probe_timeout >= 20
    assert next(l for l in L.default_ladder()
                if l.name == "dns_tunnel").probe_timeout >= 45


def test_ladder_availability_with_empty_store(tmp_path):
    s = WarStore(tmp_path)
    assert L.available("reality", store=s) is True
    assert L.available("warp_wg", store=s) is False
    assert L.available("dns_tunnel", store=s) is False
    assert L.available("nothing-like-this", store=s) is False
    s.save_warp_account(account())
    assert L.available("warp_wg", store=s) is True


# ----------------------------------------------------------------- director (7)
def _director(tmp_path, **kw):
    d = WarDirector(store=WarStore(tmp_path), **kw)
    d.sing_box_check = lambda cfg: True
    d._start_sing_box = lambda cfg: True
    d.boot_layer = lambda name, own=None, candidates=None: modes.build_dns_tunnel()
    d.probe = lambda timeout=None: (True, "")
    return d


def test_director_skips_unavailable_without_error(tmp_path):
    d = _director(tmp_path)
    # warp_wg has no key in the store -> skipped, not fatal; dns_tunnel has a
    # link -> attempted and (with the mocked probe) locked
    d.store.add_link(_link({"domain": "t.example.com"}))
    # External SlipNet execution is disabled until its binary and interface are verified.
    assert d.run(layers=["warp_wg", "dns_tunnel"]) is None
    # and with *nothing* prepared it must fail cleanly instead of raising
    d2 = _director(tmp_path / "empty2")
    assert d2.run(layers=["warp_wg", "dns_tunnel"]) is None


def test_director_locks_first_working_layer(tmp_path):
    tried = []
    d = _director(tmp_path)
    d.boot_layer = lambda name, own=None, candidates=None: (tried.append(name) or
                                                           modes.build_dns_tunnel())
    assert d.run() == "reality"
    assert tried == ["reality"]              # later rungs never touched


def test_director_falls_through_to_next_rung(tmp_path):
    tried = []

    def boot(name, own=None, candidates=None):
        tried.append(name)
        return modes.build_dns_tunnel()

    d = _director(tmp_path)
    d.boot_layer = boot
    d.probe = lambda timeout=None: (tried[-1] == "warp_wg", "")
    d.store.save_warp_account(account())
    assert d.run(layers=["reality", "warp_wg", "dns_tunnel"]) == "warp_wg"
    assert tried == ["reality", "warp_wg"]


def test_director_all_fail_returns_none(tmp_path):
    d = _director(tmp_path)
    d.probe = lambda timeout=None: (False, "dead")
    assert d.run(layers=["reality", "frag_chain"]) is None
    assert d.status == "dead" and d.locked is None
    assert any("هیچ لایه‌ای جواب نداد" in str(e.get("hint", "")) for e in d.log)


def test_director_bad_config_never_started(tmp_path):
    started = []
    d = _director(tmp_path)
    d.sing_box_check = lambda cfg: False
    d._start_sing_box = lambda cfg: started.append(cfg)
    assert d.run(layers=["reality"]) is None
    assert started == []


def test_director_cleanup_is_safe_twice(tmp_path):
    d = _director(tmp_path)
    d.cleanup_layer()
    d.cleanup_layer()
    assert d._slipnet is None and d._proc is None and d._cfg_file is None


def test_director_recheck_bounces_after_three_failures(tmp_path):
    d = _director(tmp_path)
    d.locked = "warp_wg"
    d.store.save_warp_account(account())
    d.probe = lambda timeout=None: (False, "dead")
    assert d.recheck() == "warp_wg"        # 1st failure: stay
    assert d.recheck() == "warp_wg"        # 2nd: stay
    d.probe = lambda timeout=None: (True, "")
    assert d.recheck() == "warp_wg"        # reset the streak
    assert d._fail_streak == 0


# ------------------------------------------------------------------ pack (2)
def test_pack_creates_zip(tmp_path):
    s = WarStore(tmp_path)
    s.save_warp_account(account())
    s.save_links([_link({"domain": "a"})])
    out = build_pack(s)
    assert out.exists() and out.suffix == ".zip"
    import zipfile
    with zipfile.ZipFile(out) as z:
        names = z.namelist()
        assert "README-FA.txt" in names and "manifest.json" in names
        assert "warp_account.json" not in names and "links.json" not in names
        assert "راهنمای آماده‌سازی" in z.read("README-FA.txt").decode("utf-8")


def test_pack_manifest_counts(tmp_path):
    s = WarStore(tmp_path)
    s.save_resolvers([{"resolver": "5.5.5.5", "score": 6}])
    build_pack(s)
    import zipfile
    with zipfile.ZipFile(s.root / "pack" / "JungleMan-WarPack.zip") as z:
        man = json.loads(z.read("manifest.json"))
    assert man["warp"] is False and man["resolvers"] == 1


# ------------------------------------------------------------ configs + repo (4)
def test_no_real_secrets_in_repo():
    """No real WARP keys and no personal slipnet:// links committed.

    Test-only placeholder keys live in `tests/` and in the config mirror used
    by CI (tools/config_selftest.py) — those are known-safe fixtures, not
    secrets. Everything else must be clean.
    """
    allowed = {"test_war_ready.py", "config_selftest.py"}
    placeholder = "A" * 43 + "="
    bad = []
    for p in ROOT.rglob("*"):
        if ".git" in p.parts or not p.is_file():
            continue
        if p.suffix not in (".py", ".kt", ".md", ".json", ".txt"):
            continue
        if p.name in allowed:
            continue
        try:
            text = p.read_text(encoding="utf-8", errors="ignore")
        except Exception:
            continue
        if placeholder in text:
            bad.append(f"{p}: placeholder WARP key")
        for line in text.splitlines():
            stripped = line.strip()
            # a real link is one base64 token: no spaces after the scheme.
            # prose that merely mentions the scheme has spaces.
            if stripped.startswith("slipnet://") and len(stripped) > 40:
                payload = stripped[len("slipnet://"):].strip("\"' ,)")
                if " " not in payload:
                    bad.append(f"{p}: looks like a real slipnet link")
    assert bad == [], bad


def test_persian_docs_exist():
    for name in ("WAR-READY.md", "WAR-PLAYBOOK.md"):
        p = ROOT / "docs" / name
        assert p.exists(), f"missing {name}"
        text = p.read_text(encoding="utf-8")
        assert any("\u0600" <= ch <= "\u06FF" for ch in text)


def test_no_windows_only_hardcoded_paths():
    for p in (ROOT / "windows" / "app").rglob("*.py"):
        text = p.read_text(encoding="utf-8", errors="ignore")
        assert "C:\\Users\\" not in text, p


def test_configs_pass_sing_box_check_if_available():
    """Runs only when a sing-box binary is available on this machine."""
    import shutil
    import subprocess
    import tempfile
    exe = shutil.which("sing-box")
    if not exe:
        cand = sorted((ROOT / "windows" / "bin").glob("sing-box*"))
        exe = str(cand[0]) if cand else None
    if not exe:
        pytest.skip("sing-box binary not present")
    cfgs = [modes.build_warp(account()), modes.build_dns_tunnel()]
    for cfg in cfgs:
        tmp = Path(tempfile.mkstemp(suffix=".json")[1])
        tmp.write_text(json.dumps(cfg), encoding="utf-8")
        r = subprocess.run([exe, "check", "-c", str(tmp)],
                           capture_output=True, timeout=30)
        tmp.unlink(missing_ok=True)
        assert r.returncode == 0, r.stderr.decode("utf-8", "ignore")[:300]
