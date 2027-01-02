"""Experimental ladder director; not connected to the application GUI.

It needs lifecycle, integration and device/network testing before production.
The external-client rungs are intentionally unavailable.
"""
import json
import os
import socket
import subprocess
import tempfile
import time
from pathlib import Path

from .. import modes, tester
from ..core_manager import ensure_core
from ..netutil import any_tls_204
from ..probes import check_sites
from . import ladder as L
from .store import WarStore

PROXY_PORT = modes.MIXED_PORT
STATUS_IDLE = "idle"
STATUS_TRYING = "trying"
STATUS_OK = "ok"
STATUS_DEAD = "dead"


class WarDirector:
    def __init__(self, store=None, singbox_bin=None, tun=False,
                 on_event=None, probe_timeout=25):
        self.store = store or WarStore()
        self.singbox_bin = Path(singbox_bin) if singbox_bin else None
        self.tun = tun
        self.on_event = on_event or (lambda **kw: None)
        self.probe_timeout = probe_timeout
        self.layer = None
        self.status = STATUS_IDLE
        self.locked = None
        self.log = []
        self._proc = None            # running sing-box
        self._slipnet = None         # SlipNetRunner
        self._cfg_file = None
        self._fail_streak = 0

    # ------------------------------------------------------------------- events
    def emit(self, **kw):
        self.log.append(kw)
        try:
            self.on_event(**kw)
        except Exception:
            pass

    def _set_status(self, status, layer=None, **extra):
        self.status = status
        if layer is not None:
            self.layer = layer
        self.emit(status=status, layer=layer, **extra)

    # -------------------------------------------------------- availability check
    def available(self, layer_name):
        has_cli = self._warp_cli() is not None if layer_name == "warp_masque" else None
        return L.available(layer_name, store=self.store, has_warp_cli=has_cli)

    @staticmethod
    def _warp_cli():
        for name in ("warp-cli.exe", "warp-cli"):
            try:
                out = subprocess.run([name, "--version"], capture_output=True,
                                     timeout=6)
                if out.returncode == 0:
                    return name
            except Exception:
                continue
        return None

    # ---------------------------------------------------------------- sing-box
    def _bin(self):
        if self.singbox_bin and Path(self.singbox_bin).exists():
            return Path(self.singbox_bin)
        # main.py keeps the core next to the app; fall back to that location
        guess = Path(__file__).resolve().parents[1] / "bin" / "sing-box.exe"
        if guess.exists():
            self.singbox_bin = guess
            return guess
        self.singbox_bin = ensure_core(Path(__file__).resolve().parents[1] / "bin",
                                       on_log=lambda m: self.emit(log=m))
        return self.singbox_bin

    def sing_box_check(self, cfg):
        """Validate a config before running it. Returns True/False."""
        try:
            exe = self._bin()
        except Exception as e:
            self.emit(log=f"هسته sing-box پیدا نشد: {e}")
            return False
        fd, tmp_name = tempfile.mkstemp(suffix=".json", prefix="war-")
        os.close(fd)
        tmp = Path(tmp_name)
        tmp.write_text(json.dumps(cfg, ensure_ascii=False), encoding="utf-8")
        try:
            r = subprocess.run([str(exe), "check", "-c", str(tmp)],
                               capture_output=True, timeout=25)
            ok = r.returncode == 0
            if not ok:
                self.emit(log="sing-box check رد شد: "
                              + (r.stderr.decode("utf-8", "ignore")[:200]))
            return ok
        except Exception as e:
            self.emit(log=f"sing-box check خطا: {e}")
            return False
        finally:
            try:
                tmp.unlink()
            except Exception:
                pass

    # ------------------------------------------------------------- start/stop
    def _start_sing_box(self, cfg):
        exe = self._bin()
        fd, tmp_name = tempfile.mkstemp(suffix=".json", prefix="war-run-")
        os.close(fd)
        self._cfg_file = Path(tmp_name)
        self._cfg_file.write_text(json.dumps(cfg, ensure_ascii=False),
                                  encoding="utf-8")
        self._proc = subprocess.Popen(
            [str(exe), "run", "-c", str(self._cfg_file)],
            stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        deadline = time.time() + 8
        while time.time() < deadline:
            if self._proc.poll() is not None:
                raise RuntimeError("sing-box بلافاصله بسته شد")
            try:
                with socket.create_connection(("127.0.0.1", PROXY_PORT),
                                              timeout=0.4):
                    return True
            except OSError:
                time.sleep(0.25)
        raise RuntimeError(f"پورت پروکسی {PROXY_PORT} باز نشد")

    def _stop_sing_box(self):
        if self._proc and self._proc.poll() is None:
            self._proc.terminate()
            try:
                self._proc.wait(timeout=4)
            except Exception:
                self._proc.kill()
        self._proc = None
        if self._cfg_file:
            try:
                self._cfg_file.unlink()
            except Exception:
                pass
        self._cfg_file = None

    def cleanup_layer(self):
        """Kill anything this ladder started. Safe to call any time."""
        try:
            if self._slipnet is not None:
                self._slipnet.stop()
        except Exception:
            pass
        self._slipnet = None
        try:
            self._stop_sing_box()
        except Exception:
            pass

    # --------------------------------------------------------------- config per rung
    def build_config(self, layer_name, own=None, candidates=None):
        """Return a sing-box config dict for one rung, or None if impossible."""
        candidates = candidates or []
        if layer_name in ("reality", "frag_chain") and not own and not candidates:
            return None
        if layer_name == "reality":
            return modes.build("fast", own=own, candidates=candidates, tun=self.tun)
        if layer_name == "frag_chain":
            return modes.build("emergency", own=own, candidates=candidates,
                               tun=self.tun, aggressive=True)
        if layer_name == "warp_wg":
            account = self.store.load_warp_account()
            if not account:
                return None
            from .. import warp as _warp
            last = self.store.load_state().get("warp_endpoint")
            endpoints = _warp.candidate_endpoints()
            try:
                index = (endpoints.index(tuple(last)) + 1) % len(endpoints) if last else 0
            except ValueError:
                index = 0
            selected = endpoints[index]
            self.store.save_state({**self.store.load_state(), "warp_endpoint": list(selected)})
            return modes.build_warp(account, tun=self.tun, endpoint=selected)
        if layer_name == "dns_tunnel":
            return modes.build_dns_tunnel(tun=self.tun)

        return None

    # ------------------------------------------------------------------- boot per rung
    def boot_layer(self, layer_name, own=None, candidates=None):
        """Prepare external engines for a rung. Returns config dict or None."""
        if layer_name == "dns_tunnel":
            links = self.store.load_links()
            if not links:
                self.emit(log=L.missing_hint("dns_tunnel"))
                return None
            from .. import slipnet as _slip
            work = self.store.root / "slipnet"
            last = self.store.load_state().get("slipnet_link")
            ordered = [l for l in links if l != last] + ([last] if last else [])
            for link in ordered:
                try:
                    info = _slip.parse_link(link)
                except Exception as e:
                    self.emit(log=f"لینک SlipNet خراب بود: {e}")
                    continue
                info["raw_link"] = link
                runner = _slip.SlipNetRunner(info, work,
                                             on_log=lambda m: self.emit(log=m))
                try:
                    runner.start(timeout=25)
                    self._slipnet = runner
                    self.store.save_state({**self.store.load_state(),
                                           "slipnet_link": link})
                    return modes.build_dns_tunnel(tun=self.tun)
                except Exception as e:
                    self.emit(log=f"SlipNet بالا نیامد ({info.get('tunnel_type')}): {e}")
                    try:
                        runner.stop()
                    except Exception:
                        pass
            return None
        return self.build_config(layer_name, own=own, candidates=candidates)

    # ---------------------------------------------------------------------- probe
    def probe(self, timeout=None):
        """Real traffic check through the local mixed port."""
        timeout = timeout or self.probe_timeout
        ok, detail = any_tls_204(PROXY_PORT, timeout=timeout)
        if not ok:
            return False, detail
        # deeper sanity: one lightweight site through the tunnel
        try:
            sites = check_sites(PROXY_PORT, names=["youtube"], timeout=8)
            if sites and not any(v for v in sites.values()):
                # tunnel carries TLS to an anycast IP but nothing else —
                # still a pass for DNS-tunnel rungs; just record it
                return True, "only-anycast"
        except Exception:
            pass
        return True, ""

    # ----------------------------------------------------------------------- run
    def run(self, own=None, candidates=None, layers=None):
        """Walk the ladder. Returns the locked layer name, or None."""
        names = list(layers or L.ORDER)
        for name in names:
            if not self.available(name):
                self.emit(log=L.missing_hint(name))
                continue
            self._set_status(STATUS_TRYING, name)
            t0 = time.time()
            try:
                cfg = self.boot_layer(name, own=own, candidates=candidates)
                if not cfg:
                    raise RuntimeError("کانفیگ ساخته نشد")
                if not self.sing_box_check(cfg):
                    raise RuntimeError("کانفیگ با sing-box check قبول نشد")
                self._start_sing_box(cfg)
                layer = next((l for l in L.default_ladder() if l.name == name), None)
                ok, detail = self.probe(timeout=layer.probe_timeout if layer else 25)
                if not ok:
                    raise RuntimeError(f"پروب رد شد: {detail}")
                self.locked = name
                self._fail_streak = 0
                self._set_status(STATUS_OK, name,
                                 took=round(time.time() - t0, 1))
                self.store.save_state({**self.store.load_state(),
                                       "layer": name,
                                       "checked_at": int(time.time())})
                return name
            except Exception as e:
                self.emit(log=f"لایه {name} جواب نداد: {e}")
                self.cleanup_layer()
                continue

        self.locked = None
        self._set_status(STATUS_DEAD, None,
                         hint="هیچ لایه‌ای جواب نداد — راهنمای روز صفر را ببین.")
        return None

    # ----------------------------------------------------------------- re-check
    def recheck(self, own=None, candidates=None):
        """Called every 5 minutes by the app while locked.

        Returns the (possibly new) locked layer. Three failed probes in a row
        send us back to the top of the ladder.
        """
        if not self.locked:
            return self.run(own=own, candidates=candidates)
        ok, detail = self.probe(timeout=20)
        if ok:
            self._fail_streak = 0
            return self.locked
        self._fail_streak += 1
        self.emit(log=f"پروب لایه {self.locked} رد شد ({self._fail_streak}) {detail}")
        if self._fail_streak >= 3:
            self.cleanup_layer()
            self.locked = None
            return self.run(own=own, candidates=candidates)
        return self.locked
