"""Experimental SlipNet link parsing and SOCKS config builder.

Automatic download and execution are intentionally disabled until a pinned,
verified client and its documented invocation can be tested.
"""
import base64
import json
import socket
import subprocess
import time
from pathlib import Path

SOCKS_PORT = 10809


def parse_link(link):
    """Decode a slipnet:// link (plain base64 JSON). Returns info dict.

    slipnet-enc:// (locked) cannot be decoded here — it needs the SlipNet
    app's baked-in key. Import those in the SlipNet app instead.
    """
    link = (link or "").strip()
    if link.startswith("slipnet-enc://"):
        raise ValueError("slipnet-enc:// (locked) needs the SlipNet app — "
                         "import it there, not here.")
    if not link.startswith("slipnet://"):
        raise ValueError("not a slipnet:// link")
    body = link[len("slipnet://"):]
    body += "=" * (-len(body) % 4)
    try:
        data = json.loads(base64.b64decode(body).decode("utf-8", "ignore"))
    except Exception as e:
        raise ValueError(f"cannot decode slipnet:// link: {e}")
    return {
        "name": data.get("name") or data.get("profileName") or "slipnet",
        "tunnel_type": data.get("tunnelType") or data.get("type") or "dnstt",
        "domain": data.get("domain") or "",
        "public_key": data.get("publicKey") or data.get("pubkey") or "",
        "raw": data,
    }


def build_outbound(tag="dnstunnel", port=SOCKS_PORT):
    """sing-box SOCKS outbound pointing at the SlipNet CLI's local proxy."""
    return {
        "type": "socks",
        "tag": tag,
        "server": "127.0.0.1",
        "server_port": port,
        "version": "5",
    }


def ensure_cli(work_dir, on_log=None):
    """Fail closed: the supplied bundle did not pin or verify the CLI binary.

    A trustworthy integration requires a pinned release, signature/hash and
    a documented CLI interface. Never download or run an unverified program.
    """
    raise RuntimeError("SlipNet CLI integration is not verified; automatic execution is disabled")


class SlipNetRunner:
    """Runs the SlipNet CLI subprocess and waits for its SOCKS port."""

    def __init__(self, info, work_dir, port=SOCKS_PORT, on_log=None):
        self.info = info
        self.work_dir = Path(work_dir)
        self.port = port
        self.on_log = on_log
        self.proc = None

    def start(self, timeout=25):
        exe = ensure_cli(self.work_dir, self.on_log)
        link = self.info.get("raw_link") or self._rebuild_link()
        self.proc = subprocess.Popen(
            [str(exe), "--port", str(self.port), link],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        )
        deadline = time.time() + timeout
        while time.time() < deadline:
            if self.proc.poll() is not None:
                raise RuntimeError("SlipNet CLI exited immediately — "
                                   "check the config link.")
            try:
                with socket.create_connection(("127.0.0.1", self.port), timeout=0.5):
                    return True
            except OSError:
                time.sleep(0.3)
        self.stop()
        raise RuntimeError(f"SlipNet CLI did not open SOCKS port {self.port} "
                           f"in {timeout}s — resolver/server unreachable?")

    def _rebuild_link(self):
        body = base64.b64encode(
            json.dumps(self.info["raw"]).encode()).decode()
        return "slipnet://" + body

    def stop(self):
        if self.proc and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=4)
            except Exception:
                self.proc.kill()
        self.proc = None
