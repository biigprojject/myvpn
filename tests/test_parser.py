# -*- coding: utf-8 -*-
"""Offline tests for the share-link parser (no network needed)."""
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "windows"))

from app.parser import parse_link, parse_subscription


class ParserTests(unittest.TestCase):
    def test_vless_reality(self):
        c = parse_link(
            "vless://d65cc14c-f53f-4fe2-b262-97856601319c@1.2.3.4:443"
            "?security=reality&type=tcp&sni=yahoo.com&fp=chrome"
            "&flow=xtls-rprx-vision&pbk=PUBKEY&sid=abc123#Test"
        )
        self.assertIsNotNone(c)
        ob = c.outbound
        self.assertEqual(ob["type"], "vless")
        self.assertEqual(ob["uuid"], "d65cc14c-f53f-4fe2-b262-97856601319c")
        self.assertEqual(ob["flow"], "xtls-rprx-vision")
        self.assertTrue(ob["tls"]["reality"]["enabled"])
        self.assertEqual(ob["tls"]["reality"]["public_key"], "PUBKEY")
        self.assertEqual(c.name, "Test")

    def test_double_encoded_ws_path(self):
        c = parse_link(
            "vless://11111111-2222-3333-4444-555555555555@example.com:443"
            "?type=ws&security=tls&path=%252Fproxyip%253D1.2.3.4&host=cdn.example.com"
        )
        self.assertIsNotNone(c)
        self.assertEqual(c.outbound["transport"]["path"], "/proxyip=1.2.3.4")
        self.assertEqual(c.outbound["transport"]["headers"]["Host"], "cdn.example.com")

    def test_unsafe_fingerprint_dropped(self):
        c = parse_link(
            "vless://11111111-2222-3333-4444-555555555555@example.com:443"
            "?type=tcp&security=tls&fp=unsafe&sni=example.com"
        )
        self.assertNotIn("utls", c.outbound["tls"])

    def test_unsafe_on_reality_falls_back_to_chrome(self):
        c = parse_link(
            "vless://11111111-2222-3333-4444-555555555555@example.com:443"
            "?type=tcp&security=reality&fp=unsafe&pbk=K&sid=S&sni=x.com"
        )
        self.assertEqual(c.outbound["tls"]["utls"]["fingerprint"], "chrome")

    def test_shadowsocks_sip002(self):
        # ss://base64(aes-256-gcm:pass)@1.2.3.4:8388
        c = parse_link("ss://YWVzLTI1Ni1nY206cGFzcw==@1.2.3.4:8388#SS")
        self.assertIsNotNone(c)
        self.assertEqual(c.outbound["method"], "aes-256-gcm")
        self.assertEqual(c.outbound["password"], "pass")

    def test_trojan(self):
        c = parse_link("trojan://secret@t.example.com:443?security=tls&sni=t.example.com#T")
        self.assertEqual(c.outbound["type"], "trojan")
        self.assertEqual(c.outbound["password"], "secret")

    def test_subscription_plain_and_base64(self):
        plain = "ss://YWVzLTI1Ni1nY206cGFzcw==@1.2.3.4:8388#A\n"
        self.assertEqual(len(parse_subscription(plain)), 1)
        import base64
        blob = base64.b64encode(plain.encode()).decode()
        self.assertEqual(len(parse_subscription(blob)), 1)

    def test_network_field_is_a_list(self):
        c = parse_link("vless://11111111-2222-3333-4444-555555555555@example.com:443?type=tcp")
        self.assertEqual(c.outbound["network"], ["tcp", "udp"])


if __name__ == "__main__":
    unittest.main(verbosity=2)
