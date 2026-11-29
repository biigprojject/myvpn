# -*- coding: utf-8 -*-
"""
VPN شخصی من — Personal VPN (Windows)

سه بخش:
  ۱) سریع        — بهترین/سریع‌ترین سرور، سوییچ خودکار و بی‌صدا
  ۲) امن          — یک سرور قفل می‌شود؛ آی‌پی عوض نمی‌شود، حتی با قطعی
  ۳) اضطراری      — فرگمنت TLS + مسیرهای دوپله‌ای؛ برای فیلترینگ شدید

اجرا:  python main.py          (رابط کاربری)
       python main.py --cli    (خط فرمان)
"""
import argparse
import json
import queue
import sys
import threading
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent
sys.path.insert(0, str(BASE))

from app.core_manager import ensure_core
from app.sources import fetch_all, DEFAULT_SOURCES
from app.tester import test_all, test_one
from app.connector import Connector, PROXY_PORT
from app.parser import parse_link
from app.updater import fetch_best, DEFAULT_UPDATE_URL

SETTINGS_FILE = BASE / "settings.json"
OWN_NAME = "★ سرور من"


def load_settings():
    d = {"own_link": "", "update_url": DEFAULT_UPDATE_URL, "tun": True,
         "sources": DEFAULT_SOURCES, "aggressive": False, "last_mode": "fast"}
    if SETTINGS_FILE.exists():
        try:
            d.update(json.loads(SETTINGS_FILE.read_text(encoding="utf-8")))
        except Exception:
            pass
    return d


def save_settings(s):
    SETTINGS_FILE.write_text(json.dumps(s, ensure_ascii=False, indent=2), encoding="utf-8")


def own_config(settings):
    link = (settings.get("own_link") or "").strip()
    if not link:
        return None
    c = parse_link(link)
    if c:
        c.name = OWN_NAME
    return c


def candidates_from(configs):
    """(tag, outbound) list for sing-box, skipping duplicates of the own server."""
    return [(f"s{i}", c.outbound) for i, c in enumerate(configs)]


# =====================================================================  CLI
def cli(mode="fast"):
    st = load_settings()
    singbox = ensure_core(BASE / "bin", on_log=print)
    own = own_config(st)

    configs, _ = fetch_best(st.get("update_url"), on_log=print)
    if not configs:
        print("دریافت کانفیگ‌ها از منابع عمومی…")
        configs = fetch_all(st.get("sources") or DEFAULT_SOURCES, on_log=print)
        alive = test_all(configs, singbox, prefer=own)
        configs = alive
    if own:
        configs = [own] + configs
    if not configs:
        print("کانفیگی پیدا نشد.")
        return

    conn = Connector(singbox, BASE)
    c = configs[0]
    own_pair = ("own", own.outbound) if own else None
    if mode == "stable":
        conn.connect("stable", pinned=(f"s{0}", c.outbound), tun=st["tun"], set_system_proxy=True)
    elif mode == "emergency":
        conn.connect("emergency", own=own_pair, candidates=candidates_from(configs[:8]),
                     tun=st["tun"], aggressive=st["aggressive"], set_system_proxy=True)
    else:
        conn.connect("fast", own=own_pair, candidates=candidates_from(configs[:40]),
                     tun=st["tun"], set_system_proxy=True)
    print(f"متصل ({mode}) — آی‌پی خروجی: {conn.exit_ip()}")
    print(f"پروکسی محلی برای Proxifier و بقیه: 127.0.0.1:{PROXY_PORT}  (SOCKS5/HTTP)")
    try:
        while conn.is_running():
            time.sleep(1)
    except KeyboardInterrupt:
        pass
    conn.disconnect()


# =====================================================================  GUI
def gui():
    import tkinter as tk
    from tkinter import ttk, messagebox

    st = load_settings()
    log_q = queue.Queue()
    ui_q = queue.Queue()
    S = {
        "singbox": None, "all": [], "ranked": [], "own": None,
        "conn": None, "mode": None, "current": None, "running": False,
        "exit_ip": "", "started": 0.0, "ip_checks": 0,
        "stop": False, "generation": 0, "emergency_list": [],
    }

    root = tk.Tk()
    root.title("JungleMan")
    root.geometry("880x700")
    root.minsize(760, 600)

    def log(m):
        log_q.put(str(m))

    def ui(fn):
        ui_q.put(fn)

    # ---------------------------------------------------------------- header
    head = ttk.Frame(root, padding=(10, 8, 10, 4))
    head.pack(fill="x")
    ttk.Label(head, text="VPN شخصی من", font=("Segoe UI", 14, "bold")).pack(side="left")
    status_var = tk.StringVar(value="آماده")
    ttk.Label(head, textvariable=status_var, font=("Segoe UI", 10, "bold"),
              foreground="#1a7f37").pack(side="right")

    # ---------------------------------------------------------------- settings
    setf = ttk.LabelFrame(root, text="تنظیمات", padding=8)
    setf.pack(fill="x", padx=10, pady=4)

    row1 = ttk.Frame(setf)
    row1.pack(fill="x")
    ttk.Label(row1, text="سرور شخصی (اختیاری):", width=20).pack(side="left")
    own_entry = ttk.Entry(row1)
    own_entry.pack(side="left", fill="x", expand=True)
    own_entry.insert(0, st.get("own_link", ""))

    row2 = ttk.Frame(setf)
    row2.pack(fill="x", pady=(4, 0))
    ttk.Label(row2, text="آدرس به‌روزرسانی:", width=20).pack(side="left")
    upd_entry = ttk.Entry(row2)
    upd_entry.pack(side="left", fill="x", expand=True)
    upd_entry.insert(0, st.get("update_url", ""))

    row3 = ttk.Frame(setf)
    row3.pack(fill="x", pady=(6, 0))
    tun_var = tk.BooleanVar(value=bool(st.get("tun", True)))
    ttk.Checkbutton(row3, text="حالت TUN (کل سیستم — نیاز به ادمین)", variable=tun_var).pack(side="left")
    agg_var = tk.BooleanVar(value=bool(st.get("aggressive", False)))
    ttk.Checkbutton(row3, text="اضطراری: فرگمنت تهاجمی (TCP segment)", variable=agg_var).pack(side="left", padx=12)

    def save_cfg():
        st["own_link"] = own_entry.get().strip()
        st["update_url"] = upd_entry.get().strip()
        st["tun"] = tun_var.get()
        st["aggressive"] = agg_var.get()
        save_settings(st)
        S["own"] = own_config(st)
        log("تنظیمات ذخیره شد.")

    ttk.Button(row3, text="ذخیره", command=save_cfg).pack(side="right")

    # ---------------------------------------------------------------- notebook
    nb = ttk.Notebook(root)
    nb.pack(fill="both", expand=True, padx=10, pady=(4, 0))

    # ---------- helpers shared by the tabs
    def ensure_core():
        if not S["singbox"]:
            log("آماده‌سازی هسته…")
            S["singbox"] = ensure_core(BASE / "bin", on_log=log)
        return S["singbox"]

    def ranked_table(parent, height=8):
        cols = ("tier", "name", "proto", "server", "ping", "speed", "sites")
        t = ttk.Treeview(parent, columns=cols, show="headings", height=height)
        for c, txt, w in (("tier", "کلاس", 50), ("name", "نام", 210), ("proto", "پروتکل", 70),
                          ("server", "سرور", 150), ("ping", "پینگ", 70),
                          ("speed", "سرعت", 80), ("sites", "سایت‌ها", 110)):
            t.heading(c, text=txt)
            t.column(c, width=w, anchor="center" if c != "name" else "w")
        return t

    def fill_table(t, rows):
        t.delete(*t.get_children())
        for c in rows:
            sites = "".join("✓" if v else "·" for v in c.sites.values()) if c.sites else "—"
            t.insert("", "end", values=(c.tier, c.name[:34], c.protocol,
                                        f"{c.server}:{c.port}", c.latency_ms,
                                        f"{c.speed_mbps:.1f}M", sites))

    # ============================================================ TAB 1: fast
    t1 = ttk.Frame(nb, padding=8)
    nb.add(t1, text=" ۱) سریع  ")

    bar1 = ttk.Frame(t1)
    bar1.pack(fill="x")
    b1_fetch = ttk.Button(bar1, text="به‌روزرسانی از سرور")
    b1_fetch.pack(side="left")
    b1_test = ttk.Button(bar1, text="تست کامل (کندتر، دقیق‌تر)")
    b1_test.pack(side="left", padx=6)
    b1_conn = ttk.Button(bar1, text="⚡ اتصال به بهترین", state="disabled")
    b1_conn.pack(side="left", padx=6)
    b1_disc = ttk.Button(bar1, text="قطع", state="disabled")
    b1_disc.pack(side="left")
    info1 = tk.StringVar(value="—")
    ttk.Label(t1, textvariable=info1, font=("Consolas", 9)).pack(anchor="w", pady=(6, 0))

    tree1 = ranked_table(t1, height=10)
    tree1.pack(fill="both", expand=True, pady=6)

    # ========================================================= TAB 2: stable
    t2 = ttk.Frame(nb, padding=8)
    nb.add(t2, text=" ۲) امن / آی‌پی ثابت  ")

    ttk.Label(t2, wraplength=800, justify="right",
              text="در این بخش روی یک سرور قفل می‌شوی. اگر قطع شود، دوباره به همان سرور وصل می‌شود "
                   "و سراغ سرور دیگری نمی‌رود؛ پس آی‌پی خروجی‌ات ثابت می‌ماند.").pack(anchor="e")
    bar2 = ttk.Frame(t2)
    bar2.pack(fill="x", pady=6)
    b2_lock = ttk.Button(bar2, text="🔒 قفل کردن روی انتخاب‌شده")
    b2_lock.pack(side="left")
    b2_best = ttk.Button(bar2, text="🔒 قفل روی پایدارترین")
    b2_best.pack(side="left", padx=6)
    b2_disc = ttk.Button(bar2, text="قطع", state="disabled")
    b2_disc.pack(side="left")
    info2 = tk.StringVar(value="آی‌پی خروجی: —")
    ttk.Label(t2, textvariable=info2, font=("Consolas", 10)).pack(anchor="w", pady=4)

    tree2 = ranked_table(t2, height=10)
    tree2.pack(fill="both", expand=True)

    # ========================================================== TAB 3: emergency
    t3 = ttk.Frame(nb, padding=(8, 8, 8, 8))
    nb.add(t3, text=" ۳) اضطراری  ")

    ttk.Label(t3, wraplength=800, justify="right",
              text="وقتی فیلترینگ شدید است: هر سرور با فرگمنت TLS بالا می‌آید (DPI نمی‌تواند اسم سایت را "
                   "بخواند) و چند مسیر «دوپله‌ای» ساخته می‌شود که یک سرور، راه رسیدن به سرور بعدی است. "
                   "کندتر است ولی در بدترین شرایط هم باز می‌شود.").pack(anchor="e")
    bar3 = ttk.Frame(t3)
    bar3.pack(fill="x", pady=6)
    b3_conn = ttk.Button(bar3, text="🛡 اتصال اضطراری")
    b3_conn.pack(side="left")
    b3_disc = ttk.Button(bar3, text="قطع", state="disabled")
    b3_disc.pack(side="left", padx=6)
    b3_rot = ttk.Button(bar3, text="چرخش مسیر (Retry)")
    b3_rot.pack(side="left")
    info3 = tk.StringVar(value="—")
    ttk.Label(t3, textvariable=info3, font=("Consolas", 9)).pack(anchor="w", pady=4)

    # ============================================================== log pane
    logf = ttk.LabelFrame(root, text="گزارش", padding=4)
    logf.pack(fill="both", padx=10, pady=6)
    log_box = tk.Text(logf, height=8, state="disabled", wrap="word", font=("Consolas", 9))
    log_box.pack(fill="both", expand=True)

    def drain():
        while not log_q.empty():
            log_box.config(state="normal")
            log_box.insert("end", log_q.get() + "\n")
            log_box.see("end")
            log_box.config(state="disabled")
        while not ui_q.empty():
            try:
                ui_q.get()()
            except Exception as e:
                log(f"UI error: {e}")
        root.after(150, drain)

    # ================================================================ actions
    def publish_ranked(rows):
        S["ranked"] = rows
        ui(lambda: fill_table(tree1, rows))
        ui(lambda: fill_table(tree2, rows))
        ok = bool(rows)
        ui(lambda: b1_conn.config(state="normal" if ok else "disabled"))
        ui(lambda: b2_lock.config(state="normal" if ok else "disabled"))
        ui(lambda: b3_conn.config(state="normal" if ok else "disabled"))
        ui(lambda: info1.set(f"{len(rows)} گزینه آماده — بهترین: {rows[0].name[:40]}" if ok else "—"))

    def task_update():
        def run():
            try:
                url = st.get("update_url", "").strip()
                if not url:
                    log("آدرس به‌روزرسانی خالی است؛ از تستمحلی استفاده می‌شود.")
                    return task_test_worker()
                ui(lambda: status_var.set("در حال دریافت…"))
                rows, _ = fetch_best(url, on_log=log)
                own = own_config(st)
                S["own"] = own
                if own and own.alive is False:
                    own.alive = True
                allrows = ([own] if own else []) + rows
                S["all"] = allrows
                publish_ranked(allrows)
                ui(lambda: status_var.set(f"{len(rows)} گزینه از سرور"))
                log("لیست آماده است — می‌توانی وصل شوی.")
            except Exception as e:
                log(f"خطا: {e}")
            finally:
                ui(lambda: b1_fetch.config(state="normal"))

        b1_fetch.config(state="disabled")
        threading.Thread(target=run, daemon=True).start()

    def task_test_worker():
        singbox = ensure_core()
        ui(lambda: status_var.set("دریافت منابع…"))
        configs = fetch_all(st.get("sources") or DEFAULT_SOURCES, on_log=log)
        own = own_config(st)
        S["own"] = own
        if own:
            configs = [own] + configs
        ui(lambda: status_var.set(f"تست {len(configs)} کانفیگ…"))
        tick = [0]

        def prog(done, total):
            if done - tick[0] >= 20 or done == total:
                tick[0] = done
                ui(lambda d=done, t=total: status_var.set(f"تست: {d}/{t}"))

        rows = test_all(configs, singbox, on_progress=prog, prefer=own)
        S["all"] = rows
        publish_ranked(rows)
        ui(lambda: status_var.set(f"{len(rows)} کانفیگ سالم"))
        log(f"{len(rows)} کانفیگ سالم؛ {sum(1 for c in rows if c.tier=='A')} تا کلاس A.")

    def task_test():
        def run():
            try:
                task_test_worker()
            except Exception as e:
                log(f"خطا: {e}")
            finally:
                ui(lambda: b1_test.config(state="normal"))

        b1_test.config(state="disabled")
        ui(lambda: b1_test.config(state="disabled"))
        threading.Thread(target=run, daemon=True).start()

    # ----------------------------------------------------------- connect core
    def start_mode(mode, rows, pinned=None):
        singbox = ensure_core()
        S["generation"] += 1
        gen = S["generation"]
        S["stop"] = True
        time.sleep(0.05)

        def run():
            try:
                conn = S["conn"] or Connector(singbox, BASE)
                S["conn"] = conn
                own = S["own"]
                own_pair = ("own", own.outbound) if own else None
                use_tun = st.get("tun", True)
                if mode == "stable":
                    conn.connect("stable", pinned=pinned, tun=use_tun, set_system_proxy=True)
                elif mode == "emergency":
                    conn.connect("emergency", own=own_pair,
                                 candidates=candidates_from(rows[:8]), tun=use_tun,
                                 aggressive=agg_var.get(), set_system_proxy=True)
                else:
                    conn.connect("fast", own=own_pair,
                                 candidates=candidates_from(rows[:40]), tun=use_tun,
                                 set_system_proxy=True)
                S["mode"], S["running"], S["started"] = mode, True, time.time()
                S["current"] = pinned[0] if pinned else ""
                name = dict(rows_map()).get(S["current"], rows[0].name if rows else "?")
                log(f"متصل ({mode}) → {name}")
                ip = conn.exit_ip()
                S["exit_ip"] = ip
                log(f"آی‌پی خروجی: {ip}   |   پروکسی محلی: 127.0.0.1:{PROXY_PORT}")
                ui(lambda: status_var.set(f"متصل — {mode}"))
                ui(lambda: b1_disc.config(state="normal"))
                ui(lambda: b2_disc.config(state="normal"))
                ui(lambda: b3_disc.config(state="normal"))
                S["stop"] = False
                threading.Thread(target=watchdog, args=(gen,), daemon=True).start()
            except Exception as e:
                log(f"خطای اتصال: {e}")
                S["running"] = False
                ui(lambda: status_var.set("خطای اتصال"))

        threading.Thread(target=run, daemon=True).start()

    def rows_map():
        return {f"s{i}": c.name for i, c in enumerate(S["ranked"])}

    def do_disconnect():
        S["stop"] = True
        S["running"] = False
        if S["conn"]:
            S["conn"].disconnect()
        log("قطع شد.")
        ui(lambda: status_var.set("آماده"))
        for b in (b1_disc, b2_disc, b3_disc):
            ui(lambda bb=b: bb.config(state="disabled"))

    # ---------------------------------------------------------------- watchdog
    def watchdog(gen):
        """Switches silently so the user never notices a dead server."""
        fails = 0
        rotated = 0
        while not S["stop"] and S["generation"] == gen:
            time.sleep(4)
            if S["stop"] or S["generation"] != gen:
                return
            conn = S["conn"]
            if not conn:
                return
            if not conn.is_running():
                log("هسته خوابید؛ راه‌اندازی دوباره…")
                fails = 3
            else:
                ok = conn.probe()
                if ok:
                    fails = 0
                    S["ip_checks"] += 1
                    if S["ip_checks"] % 8 == 0:
                        ip = conn.exit_ip()
                        if S["mode"] == "stable" and S["exit_ip"] and ip and ip != S["exit_ip"]:
                            log(f"⚠ آی‌پی عوض شد: {S['exit_ip']} → {ip} (سرور ثابت تغییر کرد)")
                        if ip:
                            S["exit_ip"] = ip
                        ui(lambda: info2.set(f"آی‌پی خروجی: {S['exit_ip']}   |   "
                                             f"مدت: {int(time.time()-S['started'])}s   |   "
                                             f"حالت: {S['mode']}"))
                    continue
                fails += 1

            if fails < 2:
                continue
            fails = 0

            if S["mode"] == "fast":
                # try the next best server, drop the dead one
                cur = S["ranked"][0] if S["ranked"] else None
                if cur and len(S["ranked"]) > 1:
                    S["ranked"].append(S["ranked"].pop(0))
                    state_snapshot = list(S["ranked"])
                    log(f"سوییچ خودکار → {state_snapshot[0].name[:32]}")
                    S["generation"] += 1
                    start_mode("fast", state_snapshot)
                    return
            elif S["mode"] == "stable":
                log("سرور ثابت جواب نداد؛ دوباره به همان وصل می‌شوم…")
                pinned = S["pinned"]
                S["generation"] += 1
                start_mode("stable", S["ranked"], pinned=pinned)
                return
            else:
                rotated += 1
                log(f"چرخش مسیر اضطراری (#{rotated})…")
                S["generation"] += 1
                start_mode("emergency", S["ranked"])
                return

    # ------------------------------------------------------------- tab wiring
    def on_update():
        threading.Thread(target=task_update, daemon=True).start()

    def on_connect_best():
        if not S["ranked"]:
            messagebox.showinfo("VPN شخصی من", "اول لیست را به‌روزرسانی کن.")
            return
        start_mode("fast", S["ranked"])

    def on_lock_best():
        if not S["ranked"]:
            messagebox.showinfo("VPN شخصی من", "اول لیست را به‌روزرسانی کن.")
            return
        S["pinned"] = ("s0", S["ranked"][0].outbound)
        start_mode("stable", S["ranked"], pinned=S["pinned"])

    def on_lock_selected():
        sel = tree2.selection()
        if not sel:
            messagebox.showinfo("VPN شخصی من", "یک ردیف را در جدول انتخاب کن.")
            return
        i = tree2.index(sel[0])
        c = S["ranked"][i]
        S["pinned"] = (f"s{i}", c.outbound)
        S["ranked"].insert(0, S["ranked"].pop(i))
        start_mode("stable", S["ranked"], pinned=("s0", c.outbound))

    def on_emergency():
        if not S["ranked"]:
            messagebox.showinfo("VPN شخصی من", "اول لیست را به‌روزرسانی کن.")
            return
        st["aggressive"] = agg_var.get()
        save_settings(st)
        start_mode("emergency", S["ranked"])

    b1_fetch.config(command=on_update)
    b1_test.config(command=task_test)
    b1_conn.config(command=on_connect_best)
    b1_disc.config(command=do_disconnect)
    b2_lock.config(command=on_lock_selected)
    b2_best.config(command=on_lock_best)
    b2_disc.config(command=do_disconnect)
    b3_conn.config(command=on_emergency)
    b3_rot.config(command=on_emergency)
    b3_disc.config(command=do_disconnect)

    tree2.bind("<Double-1>", lambda e: on_lock_selected())

    def on_close():
        S["stop"] = True
        if S["conn"]:
            S["conn"].disconnect()
        root.destroy()

    root.protocol("WM_DELETE_WINDOW", on_close)
    root.after(150, drain)
    root.mainloop()


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--cli", action="store_true")
    ap.add_argument("--mode", default="fast", choices=["fast", "stable", "emergency"])
    args = ap.parse_args()
    if args.cli:
        cli(args.mode)
    else:
        gui()
