#!/usr/bin/env python3
"""Run a controlled HTTP endpoint and sing-box relay for Android emulator CI."""
import http.server
import json
import signal
import subprocess
import sys
import tempfile
import threading
from pathlib import Path

core = Path(sys.argv[1]).resolve()
server = {
    "log": {"level": "info"},
    "inbounds": [{"type": "vless", "tag": "test-in", "listen": "127.0.0.1", "listen_port": 19081,
                  "users": [{"uuid": "11111111-2222-3333-4444-555555555555"}]}],
    "outbounds": [{"type": "direct", "tag": "direct"}],
    "route": {"final": "direct"},
}

class Handler(http.server.BaseHTTPRequestHandler):
    def do_GET(self):
        if self.path != "/health":
            self.send_error(404)
            return
        body = b"ANDROID_RELAY_OK"
        self.send_response(200)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *_):
        pass

stop = threading.Event()
signal.signal(signal.SIGTERM, lambda *_: stop.set())
with tempfile.TemporaryDirectory() as tmp:
    config = Path(tmp) / "relay.json"
    config.write_text(json.dumps(server))
    fixture = http.server.ThreadingHTTPServer(("127.0.0.1", 19080), Handler)
    thread = threading.Thread(target=fixture.serve_forever, daemon=True)
    thread.start()
    process = subprocess.Popen([str(core), "run", "-c", str(config)])
    try:
        print("Android emulator relay fixture started", flush=True)
        while not stop.wait(0.5):
            if process.poll() is not None:
                raise RuntimeError("relay stopped unexpectedly")
    finally:
        process.terminate()
        process.wait(timeout=5)
        fixture.shutdown()
        fixture.server_close()
