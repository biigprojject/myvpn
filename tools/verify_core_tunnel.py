#!/usr/bin/env python3
"""Test actual generated Android config against a controlled local sing-box relay.

The Android TUN inbound is omitted because this runs on Linux without Android's
VpnService. A loopback HTTP fixture stands in for an internet endpoint; no
public proxy, credentials, device, or carrier are used.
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
client = json.loads(generated.read_text())
client["inbounds"] = [i for i in client["inbounds"] if i["type"] != "tun"]
assert client["route"]["final"] == "main"
assert any(x.get("type") == "vless" and x.get("server") == "127.0.0.1" for x in client["outbounds"])
server = {
    "log": {"level": "info"},
    "inbounds": [{"type": "vless", "tag": "test-in", "listen": "127.0.0.1", "listen_port": 19081,
                  "users": [{"uuid": "11111111-2222-3333-4444-555555555555"}]}],
    "outbounds": [{"type": "direct", "tag": "direct"}],
    "route": {"final": "direct"},
}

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


fixture = http.server.ThreadingHTTPServer(("127.0.0.1", 19080), Fixture)
threading.Thread(target=fixture.serve_forever, daemon=True).start()
processes = []
with tempfile.TemporaryDirectory() as tmp:
    tmp = Path(tmp)
    (tmp / "server.json").write_text(json.dumps(server))
    (tmp / "client.json").write_text(json.dumps(client))
    with (tmp / "server.log").open("w+") as server_log, (tmp / "client.log").open("w+") as client_log:
        try:
            processes.append(subprocess.Popen([str(core.resolve()), "run", "-c", str(tmp / "server.json")], stdout=server_log, stderr=subprocess.STDOUT))
            wait_port(19081, processes[-1])
            processes.append(subprocess.Popen([str(core.resolve()), "run", "-c", str(tmp / "client.json")], stdout=client_log, stderr=subprocess.STDOUT))
            wait_port(2080, processes[-1])
            for proxy in ("--proxy", "--socks5-hostname"):
                result = subprocess.run(["curl", "-fsS", "--max-time", "15", "--noproxy", "", proxy,
                                         "127.0.0.1:2080", "http://127.0.0.1:19080/health"],
                                        check=True, capture_output=True, text=True)
                assert result.stdout == "JUNGLE_CORE_RELAY_OK", (proxy, result.stdout)
                print(f"{proxy}: actual request traversed VLESS relay")
        except Exception:
            for label, log in (("relay", server_log), ("client", client_log)):
                log.flush()
                log.seek(0)
                print(f"{label} log:\n{log.read()}", file=sys.stderr)
            raise
        finally:
            for process in reversed(processes):
                process.terminate()
            for process in reversed(processes):
                try:
                    process.wait(timeout=5)
                except subprocess.TimeoutExpired:
                    process.kill()
                    process.wait()
            fixture.shutdown()
            fixture.server_close()
