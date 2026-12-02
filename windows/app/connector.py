"""Connect/disconnect via sing-box — three modes, one local proxy port.

The mixed inbound on 127.0.0.1:10808 is always up, in every mode, so Proxifier
or any other program can be pointed at it (SOCKS5 + HTTP on the same port).
"""
import ctypes
import json
import platform
import socket
import subprocess
import time
from pathlib import Path

from . import modes as M

PROXY_PORT = M.MIXED_PORT

# a --windowed (no-console) parent on Windows gives every child its own
# console window unless told not to — that was the "terminal keeps flashing"
if platform.system() == "Windows":
    _NO_WINDOW = subprocess.CREATE_NO_WINDOW | subprocess.CREATE_NEW_PROCESS_GROUP
else:
    _NO_WINDOW = 0


def kill_stale_core():
    """A previous run may have left an orphan sing-box holding the proxy port.

    Only acts when 127.0.0.1:10808 is actually occupied, and only on Windows.
    Returns True if something was killed.
    """
    if platform.system() != "Windows":
        return False
    try:
        with socket.create_connection(("127.0.0.1", PROXY_PORT), timeout=0.6):
            pass
    except OSError:
        return False          # port is free — nothing stale
    try:
        subprocess.run(["taskkill", "/F", "/IM", "sing-box.exe"],
                       capture_output=True, creationflags=_NO_WINDOW)
        time.sleep(0.6)
        return True
    except Exception:
        return False


class Connector:
    def __init__(self, singbox_bin: Path, work_dir: Path):
        self.bin = str(singbox_bin)
        self.work_dir = Path(work_dir)
        self.work_dir.mkdir(parents=True, exist_ok=True)
        self.proc = None
        self.mode = None
        self.tun = False
        self._prev_proxy = None
        self.current_tag = ""

    # ------------------------------------------------------------------ config
    def build_config(self, mode="fast", own=None, candidates=None, pinned=None,
                     tun=False, aggressive=False):
        return M.build(mode, own=own, candidates=candidates, pinned=pinned,
                       tun=tun, aggressive=aggressive)

    # ----------------------------------------------------------------- connect
    def connect(self, mode="fast", own=None, candidates=None, pinned=None,
                tun=False, aggressive=False, set_system_proxy=False):
        self.disconnect()
        config = self.build_config(mode, own, candidates, pinned, tun, aggressive)
        cfg_path = self.work_dir / "active.json"
        cfg_path.write_text(json.dumps(config, indent=2), encoding="utf-8")
        logf = open(self.work_dir / "sing-box.log", "ab")
        self.proc = subprocess.Popen(
            [self.bin, "run", "-c", str(cfg_path)],
            stdout=logf, stderr=logf,
            creationflags=_NO_WINDOW,
        )
        self.mode = mode
        self.tun = tun

        deadline = time.time() + 15
        ready = False
        while time.time() < deadline:
            if self.proc.poll() is not None:
                if tun:
                    raise RuntimeError(
                        "حالت TUN اجرا نشد — نیاز به Run as administrator دارد. "
                        "روی JungleMan راست‌کلیک کن ← Run as administrator، "
                        "یا تیک حالت TUN را از منوی ☰ بردار.")
                raise RuntimeError("هسته اجرا نشد — sing-box.log را ببین.")
            try:
                with socket.create_connection(("127.0.0.1", PROXY_PORT), timeout=0.5):
                    ready = True
                    break
            except OSError:
                time.sleep(0.2)
        if not ready:
            self.disconnect()
            raise RuntimeError("هسته بالا نیامد؛ sing-box.log را ببین.")
        # only claim connected when traffic actually flows through the tunnel
        # (the urltest group may still be picking its first outbound — one retry)
        ok = self.probe(timeout=6)
        for _ in range(2):
            if ok:
                break
            time.sleep(2)
            ok = self.probe(timeout=6)
        if not ok:
            self.disconnect()
            raise RuntimeError(
                f"وصل شد ولی ترافیک رد نشد — این کانفیگ مرده است. "
                f"(probe: {self.probe_error or 'no reply'})")

        if set_system_proxy and not tun:
            self._set_system_proxy(f"127.0.0.1:{PROXY_PORT}", True)
        return True

    def disconnect(self):
        if self._prev_proxy is not None:
            try:
                self._set_system_proxy("", False)
            except Exception:
                pass
            self._prev_proxy = None
        if self.proc and self.proc.poll() is None:
            self.proc.terminate()
            try:
                self.proc.wait(timeout=4)
            except Exception:
                self.proc.kill()
        self.proc = None
        self.mode = None
        self.current_tag = ""

    # ------------------------------------------------------------------ health
    def is_running(self):
        return self.proc is not None and self.proc.poll() is None

    def probe(self, timeout=6):
        """Is traffic actually flowing right now?

        Uses literal anycast IPs with TLS SNI so no DNS lookup is on the
        probe path (Iranian resolvers poison Google/Cloudflare names).
        The reason for the last failure is kept in self.probe_error so the
        log can show it instead of a bare 'dead config'.
        """
        self.probe_error = ""
        try:
            with socket.create_connection(("127.0.0.1", PROXY_PORT), timeout=2):
                pass
        except OSError as e:
            self.probe_error = f"proxy port closed ({e})"
            return False
        import ssl
        from .netutil import socks5_connect
        for host, sni, path in (("1.1.1.1", "cp.cloudflare.com", "/generate_204"),
                                ("8.8.8.8", "dns.google",
                                 "/resolve?name=one.one.one.one&type=A")):
            try:
                s = socks5_connect("127.0.0.1", PROXY_PORT, host, 443, timeout)
                ctx = ssl.create_default_context()
                s = ctx.wrap_socket(s, server_hostname=sni)
                req = (f"GET {path} HTTP/1.1\r\nHost: {sni}\r\n"
                       f"User-Agent: Mozilla/5.0\r\nConnection: close\r\n\r\n")
                s.sendall(req.encode())
                data = s.recv(1024)
                s.close()
                if data:
                    return True
                self.probe_error = f"{host}: TLS OK but empty reply"
            except Exception as e:
                self.probe_error = f"{host}: {type(e).__name__}: {e}"
        return False

    def exit_ip(self, timeout=8):
        from .netutil import http_get_via_proxy
        try:
            data = http_get_via_proxy(PROXY_PORT, "api.ipify.org", "/",
                                      timeout=timeout, use_tls=True)
            body = data.split(b"\r\n\r\n", 1)[-1].decode("utf-8", "ignore").strip()
            ip = body.split()[0] if body else ""
            if ip and all(ch in "0123456789abcdefABCDEF:." for ch in ip):
                return ip
        except Exception:
            pass
        return ""

    # ------------------------------------------------- Windows system proxy
    def _set_system_proxy(self, server, enable):
        if platform.system() != "Windows":
            return
        import winreg
        KEY = r"Software\Microsoft\Windows\CurrentVersion\Internet Settings"
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, KEY, 0, winreg.KEY_SET_VALUE) as k:
            if enable:
                try:
                    self._prev_proxy = (winreg.QueryValueEx(k, "ProxyEnable")[0],
                                        winreg.QueryValueEx(k, "ProxyServer")[0])
                except FileNotFoundError:
                    self._prev_proxy = (0, "")
                winreg.SetValueEx(k, "ProxyEnable", 0, winreg.REG_DWORD, 1)
                winreg.SetValueEx(k, "ProxyServer", 0, winreg.REG_SZ, server)
                winreg.SetValueEx(k, "ProxyOverride", 0, winreg.REG_SZ,
                                  "localhost;127.*;10.*;172.16.*;192.168.*;<local>")
            else:
                prev_en, prev_srv = self._prev_proxy or (0, "")
                winreg.SetValueEx(k, "ProxyEnable", 0, winreg.REG_DWORD, prev_en)
                if prev_srv:
                    winreg.SetValueEx(k, "ProxyServer", 0, winreg.REG_SZ, prev_srv)
        wininet = ctypes.windll.wininet
        wininet.InternetSetOptionW(0, 39, None, 0)
        wininet.InternetSetOptionW(0, 42, None, 0)
