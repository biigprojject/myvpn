"""Regression checks for prototype safety and DNS response handling."""
import struct
import sys
import zipfile
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "windows"))
from app import dnsscan, slipnet, warp
from app.war import ladder
from app.war.director import WarDirector
from app.war.pack import build_pack
from app.war.store import WarStore


def test_dns_parser_rejects_malformed_and_non_response():
    _, query = dnsscan._query("example.com")
    assert dnsscan._parse(query) is None
    assert dnsscan._parse(b"short") is None
    response = bytearray(query)
    response[2] |= 0x80
    assert dnsscan._parse(response) == (0, 0, 0)
    assert dnsscan._parse(response[:-1]) is None
    response[2] |= 0x02  # TC: answer is incomplete
    assert dnsscan._parse(response) is None


def test_dns_response_count_and_edns_are_parsed():
    tid, q = dnsscan._query("example.com", qtype=1)
    header = struct.pack(">HHHHHH", tid, 0x8180, 1, 1, 0, 1)
    answer = b"\xc0\x0c" + struct.pack(">HHIH", 1, 1, 60, 4) + b"\x01\x02\x03\x04"
    opt = b"\0" + struct.pack(">HHIH", 41, 1232, 0, 0)
    assert dnsscan._parse(header + q[12:] + answer + opt) == (0, 1, 1232)
    assert dnsscan._parse(header + q[12:] + answer[:-1]) is None


def test_probe_uses_valid_dns_labels_and_tcp_retry(monkeypatch):
    queries = []
    def fake(ip, name, qtype=1, edns_size=0, timeout=2, tcp=False):
        dnsscan._query(name, qtype, edns_size)
        queries.append((name, tcp))
        return None
    monkeypatch.setattr(dnsscan, "_ask", fake)
    assert dnsscan.scan(["127.0.0.1"], "example.com", timeout=0.01)[0]["score"] == 0
    assert any(tcp for _, tcp in queries)


def test_unverified_external_tools_are_disabled(tmp_path):
    with pytest.raises(RuntimeError, match="not verified"):
        slipnet.ensure_cli(tmp_path)
    with pytest.raises(RuntimeError, match="not verified"):
        warp.enrol()
    assert not ladder.available("dns_tunnel", WarStore(tmp_path))
    assert not ladder.available("warp_masque", WarStore(tmp_path), has_warp_cli=True)


def test_secret_export_requires_opt_in(tmp_path):
    store = WarStore(tmp_path)
    store.save_warp_account({"private_key": "example"})
    store.save_links(["slipnet://example"])
    pack = build_pack(store)
    with zipfile.ZipFile(pack) as z:
        assert "warp_account.json" not in z.namelist()
        assert "links.json" not in z.namelist()
    pack = build_pack(store, include_secrets=True)
    with zipfile.ZipFile(pack) as z:
        assert {"warp_account.json", "links.json"}.issubset(z.namelist())


def test_experimental_normal_modes_require_servers(tmp_path):
    d = WarDirector(store=WarStore(tmp_path))
    assert d.build_config("reality") is None
    assert d.build_config("frag_chain") is None


def test_warp_rotates_prototype_endpoint(tmp_path):
    store = WarStore(tmp_path)
    store.save_warp_account({"private_key": "example"})
    d = WarDirector(store=store)
    a = d.build_config("warp_wg")["endpoints"][0]["peers"][0]
    b = d.build_config("warp_wg")["endpoints"][0]["peers"][0]
    assert (a["address"], a["port"]) != (b["address"], b["port"])
