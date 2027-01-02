#!/usr/bin/env python3
"""Verify generated Android configs through controlled local sing-box relays.

Android's TUN inbound is omitted for this Linux-only fixture. No public server,
real user credentials, Android device, or carrier are involved.
"""
import http.server
import json
import socket
import subprocess
import sys
import tempfile
import threading
import time
from pathlib import Path

core, generated = map(Path, sys.argv[1:3])
core = core.resolve()

class Fixture(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path != "/health":
            self.send_error(404)
            return
        data = b"JUNGLE_CORE_RELAY_OK"
        self.send_response(200)
        self.send_header("Content-Length", str(len(data)))
        self.end_headers()
        self.wfile.write(data)

    def log_message(self, *_):
        pass


def wait_port(port, process):
    deadline = time.monotonic() + 15
    while time.monotonic() < deadline:
        if process.poll() is not None:
            raise RuntimeError(f"core exited while waiting for port {port}")
        try:
            with socket.create_connection(("127.0.0.1", port), timeout=0.5):
                return
        except OSError:
            time.sleep(0.1)
    raise RuntimeError(f"core did not listen on {port}")


def stop(process):
    process.terminate()
    try:
        process.wait(timeout=5)
    except subprocess.TimeoutExpired:
        process.kill()
        process.wait()


fixture = http.server.ThreadingHTTPServer(("127.0.0.1", 19080), Fixture)
threading.Thread(target=fixture.serve_forever, daemon=True).start()
with tempfile.TemporaryDirectory() as temp:
    tmp = Path(temp)
    cert, key = tmp / "certificate.pem", tmp / "key.pem"
    subprocess.run(["openssl", "req", "-x509", "-newkey", "rsa:2048", "-nodes", "-days", "1",
                    "-keyout", str(key), "-out", str(cert), "-subj", "/CN=localhost",
                    "-addext", "subjectAltName=DNS:localhost"], check=True, capture_output=True)
    tls = {"enabled": True, "certificate_path": str(cert), "key_path": str(key)}
    server = {
        "log": {"level": "info"},
        "inbounds": [
            {"type": "vless", "tag": "vless-test", "listen": "127.0.0.1", "listen_port": 19081,
             "users": [{"uuid": "11111111-2222-3333-4444-555555555555"}]},
            {"type": "hysteria2", "tag": "hy2-test", "listen": "127.0.0.1", "listen_port": 19082,
             "users": [{"password": "test-password"}], "tls": tls},
            {"type": "tuic", "tag": "tuic-test", "listen": "127.0.0.1", "listen_port": 19083,
             "users": [{"uuid": "11111111-2222-3333-4444-555555555555", "password": "test-password"}],
             "tls": tls},
        ],
        "outbounds": [{"type": "direct", "tag": "direct"}],
        "route": {"final": "direct"},
    }
    (tmp / "server.json").write_text(json.dumps(server))
    with (tmp / "server.log").open("w+") as server_log, (tmp / "client.log").open("w+") as client_log:
        relay = subprocess.Popen([str(core), "run", "-c", str(tmp / "server.json")], stdout=server_log, stderr=subprocess.STDOUT)
        current = None
        try:
            wait_port(19081, relay)
            for protocol, path in (("vless", generated), ("hysteria2", generated.parent / "core-hysteria2.json"),
                                   ("tuic", generated.parent / "core-tuic.json")):
                client = json.loads(path.read_text())
                client["inbounds"] = [i for i in client["inbounds"] if i["type"] != "tun"]
                assert client["route"]["final"] == "main"
                candidates = [x for x in client["outbounds"] if x.get("type") == protocol]
                assert len(candidates) == 1 and candidates[0]["server"] == "127.0.0.1"
                if protocol != "vless":
                    # Trust only our fixture certificate; keep hostname verification enabled.
                    candidates[0]["tls"]["certificate_path"] = str(cert)
                (tmp / "client.json").write_text(json.dumps(client))
                current = subprocess.Popen([str(core), "run", "-c", str(tmp / "client.json")], stdout=client_log, stderr=subprocess.STDOUT)
                wait_port(2080, current)
                for proxy in ("--proxy", "--socks5-hostname"):
                    result = subprocess.run(["curl", "-fsS", "--max-time", "15", "--noproxy", "", proxy,
                                             "127.0.0.1:2080", "http://127.0.0.1:19080/health"],
                                            check=True, capture_output=True, text=True)
                    assert result.stdout == "JUNGLE_CORE_RELAY_OK", (protocol, proxy, result.stdout)
                    print(f"{protocol} {proxy}: request traversed actual relay")
                stop(current)
                current = None
        except Exception:
            for label, log in (("relay", server_log), ("client", client_log)):
                log.flush()
                log.seek(0)
                print(f"{label} log:\n{log.read()}", file=sys.stderr)
            raise
        finally:
            if current:
                stop(current)
            stop(relay)
            fixture.shutdown()
            fixture.server_close()
