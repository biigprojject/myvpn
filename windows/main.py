# -*- coding: utf-8 -*-
"""
Jungle VPN — Windows

چهرهٔ Horizon، دقیقاً مثل اپ اندروید (RTL فارسی):
  خانه         — وضعیت، موج EKG، انتخابگر مسیر، دکمهٔ پاور، زمان/دانلود/آپلود
  ☰             — حالت اتصال (سریع/امن/اضطراری)، به‌روزرسانی و تست لیست،
                  سرور شخصی، آدرس به‌روزرسانی، TUN، گزارش فعالیت

اجرا:  python main.py          (رابط کاربری)
       python main.py --cli    (خط فرمان)
"""
import argparse
import json
import os
import queue
import sys
import threading
import time
from pathlib import Path

BASE = Path(__file__).resolve().parent      # bundled code (read-only when frozen)
if getattr(sys, "frozen", False):
    _exe_dir = Path(sys.executable).resolve().parent
    try:
        _probe = _exe_dir / ".jungleman-write-test"
        _probe.write_text("x", encoding="utf-8")
        _probe.unlink()
        WRDIR = _exe_dir                                # next to the real .exe
    except Exception:
        WRDIR = Path(os.environ.get("LOCALAPPDATA") or
                     str(Path.home())) / "JungleMan"    # installed read-only
        try:
            WRDIR.mkdir(parents=True, exist_ok=True)
        except Exception:
            WRDIR = Path.home() / "JungleMan"
            WRDIR.mkdir(parents=True, exist_ok=True)
else:
    WRDIR = BASE
sys.path.insert(0, str(BASE))

from app.core_manager import ensure_core
from app.sources import fetch_all, DEFAULT_SOURCES
from app.tester import test_all, test_one
from app.connector import Connector, PROXY_PORT, kill_stale_core
from app.parser import parse_link
from app.updater import fetch_best, DEFAULT_UPDATE_URL

SETTINGS_FILE = WRDIR / "settings.json"
OWN_NAME = "★ سرور من"


def load_settings():
    d = {"own_link": "", "update_url": DEFAULT_UPDATE_URL, "tun": False,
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

    st = load_settings()
    log_q = queue.Queue()
    ui_q = queue.Queue()
    S = {
        "singbox": None, "all": [], "ranked": [], "own": None,
        "conn": None, "mode": None, "current": None, "running": False,
        "exit_ip": "", "started": 0.0, "ip_checks": 0,
        "stop": False, "generation": 0,
        "pending_mode": "fast", "pinned": None, "pinned_name": "",
        "auto_connect": False, "traffic": None, "traffic_t": 0.0,
    }

    root = tk.Tk()
    root.title("Jungle VPN")
    root.configure(bg="#090B0D")
    try:
        root.iconphoto(True, tk.PhotoImage(
            file=str(Path(getattr(sys, "_MEIPASS", BASE)) / "assets" /
                     "jungle_logo_horizon.png")))
    except Exception:
        pass
    W, H = 460, 800
    root.geometry(f"{W}x{H}")
    root.resizable(False, False)

    ASSETS = Path(getattr(sys, "_MEIPASS", BASE)) / "assets"
    bg_img = tk.PhotoImage(file=str(ASSETS / "bg_460.png"))
    logo_img = tk.PhotoImage(file=str(ASSETS / "logo_56.png"))
    wave_img = tk.PhotoImage(file=str(ASSETS / "wave.png"))
    power_off_img = tk.PhotoImage(file=str(ASSETS / "power_off.png"))
    power_on_img = tk.PhotoImage(file=str(ASSETS / "power_on.png"))

    IVORY, DIM, WAVE = "#E9DFBD", "#7F8378", "#9BD66E"
    LIMEBTN, AMBER = "#8FD14F", "#E2B95B"
    CHIP_BOX = "#161A16"                # sampled bg colour — invisible hit rect
    HEAD_BOX = "#121415"                # sampled bg colour — invisible hit rect

    def track(t):                     # thin-space tracking, latin text only
        return "\u2009".join(t)

    def log(m):
        log_q.put(str(m))

    def ui(fn):
        ui_q.put(fn)

    def fmt_bytes(n):
        try:
            n = float(n)
        except (TypeError, ValueError):
            return "—"
        for unit in ("B", "KB", "MB", "GB", "TB"):
            if n < 1024 or unit == "TB":
                return f"{n:.0f} {unit}" if unit == "B" else f"{n:.1f} {unit}"
            n /= 1024

    def fmt_rate(n):
        if n is None:
            return "—"
        if n < 1024:
            return f"{n:.0f} B/s"
        if n < 1024 * 1024:
            return f"{n / 1024:.0f} KB/s"
        return f"{n / 1024 / 1024:.1f} MB/s"

    def poll_traffic():
        """Read sing-box's localhost clash API; store cumulative bytes."""
        import json as _json
        import urllib.request
        try:
            with urllib.request.urlopen(
                    "http://127.0.0.1:9097/connections", timeout=1.5) as r:
                data = _json.loads(r.read().decode("utf-8", "ignore"))
            dl = int(data.get("downloadTotal", data.get("DownloadTotal", 0)) or 0)
            ul = int(data.get("uploadTotal", data.get("UploadTotal", 0)) or 0)
            now = time.time()
            prev = S.get("_traffic_prev")
            if prev:
                p_dl, p_ul, p_t = prev
                dt = max(now - p_t, 0.1)
                S["rates"] = (max(0, (dl - p_dl) / dt), max(0, (ul - p_ul) / dt))
                S["sess_down"] = S.get("sess_down", 0) + max(0, dl - p_dl)
                S["sess_up"] = S.get("sess_up", 0) + max(0, ul - p_ul)
            S["_traffic_prev"] = (dl, ul, now)
            S["traffic"] = (dl, ul)
        except Exception:
            pass

    # ------------------------------------------------- home, one canvas
    cv = tk.Canvas(root, width=W, height=H, highlightthickness=0,
                   borderwidth=0, bg="#090B0D")
    cv.place(x=0, y=0, width=W, height=H)
    cv.create_image(0, 0, anchor="nw", image=bg_img, tags=("bg",))

    # ---- RTL header: brand at the start (right), hamburger at the end (left)
    cv.create_image(W - 28 - 46, 16, anchor="nw", image=logo_img)
    cv.create_text(W - 84, 40, anchor="e", text=track("JUNGLE VPN"),
                   fill=IVORY, font=("Segoe UI Semibold", 15))
    cv.create_rectangle(16, 28, 64, 66, fill=HEAD_BOX, outline="",
                        tags=("ham",))
    cv.create_line(26, 40, 54, 40, fill=IVORY, width=2, tags=("ham",))
    cv.create_line(26, 47, 48, 47, fill=IVORY, width=2, tags=("ham",))
    cv.create_line(26, 54, 51, 54, fill=IVORY, width=2, tags=("ham",))

    # ---- status text (sits on the horizon, like the phone)
    status_id = cv.create_text(W // 2, 150, text="قطع است", fill=IVORY,
                               font=("Segoe UI Semibold", 27))

    # ---- EKG wave
    cv.create_image(W // 2, 208, anchor="n", image=wave_img)

    # ---- region chip: mk3_route_line — text + chevron, hairline below
    cv.create_rectangle(125, 322, 335, 370, fill=CHIP_BOX, outline="",
                        tags=("chip",))
    chip_id = cv.create_text(W // 2 + 10, 345, text="خودکار", fill=IVORY,
                             font=("Segoe UI Semibold", 17), tags=("chip",))
    chev_ids = []

    def reflow_chip():
        for cid in chev_ids:
            cv.delete(cid)
        chev_ids.clear()
        try:
            x0, y0, x1, y1 = cv.bbox(chip_id)
        except TypeError:
            x0 = W // 2 - 30
        cy = 341
        x = x0 - 24
        chev_ids.append(cv.create_line(x, cy, x + 7, cy + 7, x + 14, cy,
                                       fill=IVORY, width=2,
                                       capstyle="round", joinstyle="round",
                                       tags=("chip",)))
    cv.create_line(125, 369, 335, 369, fill="#A7A389", width=1)   # ivory @ 70% over near-black
    reflow_chip()

    # ---- power row — RTL: circle at the start (right), label to its left
    pow_ids = []

    def layout_power(text, on):
        for pid in pow_ids:
            cv.delete(pid)
        pow_ids.clear()
        t = cv.create_text(0, 0, text=text, fill=(LIMEBTN if on else IVORY),
                           font=("Segoe UI Semibold", 17))
        x0, y0, x1, y1 = cv.bbox(t)
        tw = x1 - x0
        cv.delete(t)
        total = tw + 14 + 58
        start = (W - total) // 2
        txt = cv.create_text(start, 472, anchor="w", text=text,
                             fill=(LIMEBTN if on else IVORY),
                             font=("Segoe UI Semibold", 17), tags=("power",))
        img = cv.create_image(start + tw + 14, 444, anchor="nw",
                              image=(power_on_img if on else power_off_img),
                              tags=("power",))
        pow_ids.extend([txt, img])

    # ---- footer — time / download / upload, dots go lime when connected
    cv.create_text(W // 2, 704, text="زمان اتصال", fill=DIM,
                   font=("Segoe UI Semibold", 9))
    dur_id = cv.create_text(420, 736, anchor="e", text="00:00", fill=IVORY,
                            font=("Segoe UI Semibold", 12))
    dot_dn = cv.create_oval(344, 729, 352, 737, fill="#777777", outline="")
    cv.create_text(336, 735, anchor="e", text="دانلود", fill=DIM,
                   font=("Segoe UI Semibold", 9))
    down_id = cv.create_text(258, 735, anchor="e", text="—", fill=IVORY,
                             font=("Segoe UI Semibold", 10))
    dot_up = cv.create_oval(158, 729, 166, 737, fill="#777777", outline="")
    cv.create_text(150, 735, anchor="e", text="آپلود", fill=DIM,
                   font=("Segoe UI Semibold", 9))
    up_id = cv.create_text(80, 735, anchor="e", text="—", fill=IVORY,
                           font=("Segoe UI Semibold", 10))

    # ---- HUD: divider + three live stats + latency sparkline + exit IP
    cv.create_line(56, 516, W - 56, 516, fill="#1D2A1E", width=1)
    cv.create_text(W - 24, 528, text="پینگ", fill=DIM, anchor="e",
                   font=("Segoe UI Semibold", 8))
    ping_id = cv.create_text(W - 24, 550, text="—", fill=IVORY, anchor="e",
                             font=("Consolas", 14))
    cv.create_text(W // 2, 528, text="سرعت دانلود", fill=DIM, anchor="center",
                   font=("Segoe UI Semibold", 8))
    down_rate_id = cv.create_text(W // 2, 550, text="—", fill=IVORY,
                                  anchor="center", font=("Consolas", 13))
    cv.create_text(24, 528, text="سرعت آپلود", fill=DIM, anchor="w",
                   font=("Segoe UI Semibold", 8))
    up_rate_id = cv.create_text(24, 550, text="—", fill=IVORY, anchor="w",
                                font=("Consolas", 13))

    SPARK_X0, SPARK_X1, SPARK_Y0, SPARK_Y1 = 36, W - 36, 572, 622
    spark_ids = []

    def redraw_spark():
        for sid in spark_ids:
            cv.delete(sid)
        spark_ids.clear()
        hist = S.get("ping_hist", [])
        cv.create_line(SPARK_X0, SPARK_Y1, SPARK_X1, SPARK_Y1,
                       fill="#1D2A1E", width=1)
        if len(hist) < 2:
            return
        hi = max(max(hist), 150)
        step = (SPARK_X1 - SPARK_X0) / (len(hist) - 1)
        pts = []
        for i, v in enumerate(hist):
            x = SPARK_X0 + i * step
            y = SPARK_Y1 - min(v / hi, 1.0) * (SPARK_Y1 - SPARK_Y0)
            pts += [x, y]
        area = [SPARK_X0, SPARK_Y1] + pts + [pts[-2], SPARK_Y1]
        spark_ids.append(cv.create_polygon(area, fill="#101F10", outline=""))
        spark_ids.append(cv.create_line(pts, fill=WAVE, width=2,
                                        capstyle="round", joinstyle="round"))

    ip_id = cv.create_text(W // 2, 648, text="", fill=DIM,
                           font=("Consolas", 10))

    def paint_dots(on):
        col = "#8FD14F" if on else "#777777"
        cv.itemconfigure(dot_dn, fill=col)
        cv.itemconfigure(dot_up, fill=col)

    # dropdown (hidden until the chip is tapped) — mk3_menu colours
    dd_wrap = tk.Frame(root, bg="#172017", highlightbackground="#3A4931",
                       highlightthickness=1)
    dd_list = tk.Listbox(dd_wrap, bg="#172017", fg=IVORY,
                         selectbackground="#22301F", selectforeground=IVORY,
                         borderwidth=0, highlightthickness=0,
                         font=("Segoe UI", 10), activestyle="none")
    dd_scroll = tk.Scrollbar(dd_wrap, orient="vertical", command=dd_list.yview)
    dd_list.configure(yscrollcommand=dd_scroll.set)
    dd_scroll.pack(side="right", fill="y")
    dd_list.pack(side="left", fill="both", expand=True, padx=(6, 2), pady=6)
    dd_open = [False]

    def toggle_dropdown():
        if dd_open[0]:
            dd_wrap.place_forget()
            dd_open[0] = False
            return
        dd_list.delete(0, "end")
        dd_list.insert("end", "خودکار — بهترین سرور")
        for c in S["ranked"][:20]:
            ping = f"{c.latency_ms}ms" if c.latency_ms and c.latency_ms > 0 else "—"
            dd_list.insert("end", f"{c.name[:34]}  ·  {ping}")
        dd_wrap.place(x=115, y=374, width=230, height=280)
        dd_wrap.lift()
        dd_open[0] = True

    def on_pick(evt):
        sel = dd_list.curselection()
        if not sel:
            return
        i = sel[0]
        toggle_dropdown()
        if i == 0:
            S["pending_mode"], S["pinned"], S["pinned_name"] = "fast", None, ""
            cv.itemconfigure(chip_id, text="خودکار")
            reflow_chip()
            log("حالت خودکار انتخاب شد.")
            return
        i -= 1
        if i >= len(S["ranked"]):
            return
        c = S["ranked"][i]
        S["ranked"].insert(0, S["ranked"].pop(i))
        S["pending_mode"] = "stable"
        S["pinned"] = ("s0", c.outbound)
        S["pinned_name"] = c.name
        cv.itemconfigure(chip_id, text=c.name[:18])
        reflow_chip()
        set_mode("stable")
        log(f"قفل روی: {c.name[:40]}")

    dd_list.bind("<ButtonRelease-1>", on_pick)
    cv.tag_bind("chip", "<Button-1>", lambda e: toggle_dropdown())

    # ---------------------------------------------------------------- drawer
    drawer = tk.Frame(root, bg="#0A0F0B")
    drawer.place(x=0, y=0, width=W, height=H)
    drawer.place_forget()

    d_head = tk.Frame(drawer, bg="#0A0F0B")
    d_head.pack(fill="x", pady=(12, 2), padx=18)
    tk.Label(d_head, text=track("JUNGLE VPN"), fg=IVORY, bg="#0A0F0B",
             font=("Segoe UI Semibold", 12)).pack(side="right")
    close = tk.Label(d_head, text="✕", fg=IVORY, bg="#0A0F0B",
                     font=("Segoe UI", 14), cursor="hand2")
    close.pack(side="left")
    close.bind("<Button-1>", lambda e: toggle_drawer())

    def section(title):
        tk.Label(drawer, text=title, fg="#4D554A", bg="#0A0F0B",
                 font=("Segoe UI Semibold", 8)).pack(anchor="e", padx=20,
                                                     pady=(9, 4))

    def dark_btn(text, cmd, primary=False):
        b = tk.Button(drawer, text=text, command=cmd,
                      bg="#16241A" if primary else "#131A12",
                      fg=LIMEBTN if primary else IVORY,
                      activebackground="#1D3320", activeforeground=LIMEBTN,
                      relief="flat", highlightthickness=1,
                      highlightbackground="#22301F",
                      font=("Segoe UI Semibold", 10), cursor="hand2")
        b.pack(fill="x", padx=20, pady=3, ipady=5)
        return b

    section("حالت اتصال")
    mode_row = tk.Frame(drawer, bg="#0A0F0B")
    mode_row.pack(fill="x", padx=17)
    mode_btns = {}

    def set_mode(m):
        S["pending_mode"] = m
        for k, b in mode_btns.items():
            on = (k == m)
            b.configure(bg="#1D3320" if on else "#131A12",
                        fg=LIMEBTN if on else IVORY,
                        highlightbackground="#3F5540" if on else "#22301F")

    for key, fa in (("fast", "سریع"), ("stable", "امن"), ("emergency", "اضطراری")):
        b = tk.Button(mode_row, text=fa, bg="#131A12", fg=IVORY,
                      activebackground="#1D3320", activeforeground=LIMEBTN,
                      relief="flat", highlightthickness=1,
                      highlightbackground="#22301F",
                      font=("Segoe UI Semibold", 10), cursor="hand2",
                      command=lambda k=key: set_mode(k))
        b.pack(side="left", expand=True, fill="x", padx=3, ipady=6)
        mode_btns[key] = b

    section("سرورهای گلچین")
    dark_btn("به‌روزرسانی لیست", lambda: (save_cfg(), task_update()), primary=True)
    dark_btn("تست کامل (کندتر، دقیق‌تر)",
             lambda: threading.Thread(target=task_test_worker,
                                      kwargs={"limit": None},
                                      daemon=True).start())

    def entry_row(label, value):
        sec = tk.Frame(drawer, bg="#0A0F0B")
        sec.pack(fill="x", padx=20, pady=2)
        tk.Label(sec, text=label, fg=IVORY, bg="#0A0F0B",
                 font=("Segoe UI", 9)).pack(anchor="e")
        e = tk.Entry(sec, bg="#141A13", fg=IVORY, insertbackground=IVORY,
                     relief="flat", highlightthickness=1,
                     highlightbackground="#22301F", highlightcolor="#3F5540",
                     font=("Consolas", 9), justify="left")
        e.pack(fill="x", pady=(3, 0), ipady=3)
        e.insert(0, value)
        return e

    section("سرور شخصی (اختیاری)")
    own_entry = entry_row("لینک vless/trojan/ss://", st.get("own_link", ""))
    section("آدرس به‌روزرسانی")
    upd_entry = entry_row("پیشفرض: سرور جنگل‌من", st.get("update_url", ""))

    agg_var = tk.BooleanVar(value=bool(st.get("aggressive", False)))
    tun_var = tk.BooleanVar(value=bool(st.get("tun", False)))
    chk_row = tk.Frame(drawer, bg="#0A0F0B")
    chk_row.pack(fill="x", padx=18, pady=(6, 0))
    for var, fa in ((tun_var, "حالت TUN (کل سیستم — نیاز به ادمین)"),
                    (agg_var, "اضطراری: فرگمنت تهاجمی")):
        tk.Checkbutton(chk_row, text=fa, variable=var, fg=IVORY, bg="#0A0F0B",
                       selectcolor="#16241A", activebackground="#0A0F0B",
                       activeforeground=LIMEBTN,
                       font=("Segoe UI", 9)).pack(anchor="e")

    def save_cfg():
        st["own_link"] = own_entry.get().strip()
        st["update_url"] = upd_entry.get().strip()
        st["tun"] = tun_var.get()
        st["aggressive"] = agg_var.get()
        save_settings(st)
        S["own"] = own_config(st)
        log("تنظیمات ذخیره شد.")

    dark_btn("ذخیره تنظیمات", save_cfg, primary=True)

    section("ابزارهای حرفه‌ای")

    autostart_var = tk.BooleanVar(value=bool(st.get("autostart", False)))

    def set_autostart(enable):
        if sys.platform != "win32":
            log("اجرای خودکار فقط در ویندوز کار می‌کند.")
            return
        import winreg
        KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"
        try:
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, KEY, 0,
                                winreg.KEY_SET_VALUE) as k:
                if enable:
                    if getattr(sys, "frozen", False):
                        cmd = f'"{sys.executable}"'
                    else:
                        cmd = f'"{sys.executable}" "{BASE / "main.py"}"'
                    winreg.SetValueEx(k, "JungleMan", 0, winreg.REG_SZ, cmd)
                else:
                    try:
                        winreg.DeleteValue(k, "JungleMan")
                    except FileNotFoundError:
                        pass
            st["autostart"] = bool(enable)
            save_settings(st)
            log("اجرای خودکار با ویندوز: " + ("روشن" if enable else "خاموش"))
        except Exception as e:
            log(f"اجرای خودکار تنظیم نشد: {e}")

    def speed_test():
        if not S["running"]:
            log("سرعت‌سنج: اول وصل شو.")
            return
        log("در حال اندازه‌گیری سرعت واقعی اتصال…")
        try:
            from app.probes import measure_speed
            mbps = measure_speed(PROXY_PORT, timeout=15)
        except Exception as e:
            mbps = 0.0
            log(f"سرعت‌سنج خطا: {e}")
        if mbps > 0:
            log(f"⚡ سرعت واقعی این اتصال: {mbps:.2f} مگابیت بر ثانیه")
        else:
            log("سرعت‌سنج: نتیجه‌ای نگرفت — سرور احتمالاً خیلی کند است.")

    dark_btn("نمای کامل سرورها (جدول)", lambda: open_servers_window())
    dark_btn("⚡ سرعت‌سنج (نیاز به اتصال)",
             lambda: threading.Thread(target=speed_test, daemon=True).start())
    tk.Checkbutton(drawer, text="اجرای خودکار با روشن‌شدن ویندوز",
                   variable=autostart_var, fg=IVORY, bg="#0A0F0B",
                   selectcolor="#16241A", activebackground="#0A0F0B",
                   activeforeground=LIMEBTN, font=("Segoe UI", 9),
                   command=lambda: set_autostart(autostart_var.get())).pack(anchor="e", padx=18, pady=(2, 0))

    def refresh_total_label():
        total = int(st.get("total_down", 0)) + int(st.get("total_up", 0))
        total_lbl.configure(text=(
            f"مجموع انتقال این سیستم: {fmt_bytes(total)}"
            if total else "JungleMan برای ویندوز — رایگان برای همه"))

    section("فعالیت")
    logf = tk.Frame(drawer, bg="#0A0F0B")
    logf.pack(fill="both", expand=True, padx=20, pady=(0, 4))
    log_box = tk.Text(logf, state="disabled", wrap="word", height=6,
                      bg="#0C120D", fg="#B9CDB0", insertbackground=IVORY,
                      borderwidth=0, highlightthickness=1,
                      highlightbackground="#1D2A1E",
                      font=("Consolas", 9))
    log_box.pack(fill="both", expand=True)

    total_lbl = tk.Label(drawer, text="JungleMan برای ویندوز — رایگان برای همه",
                         fg="#4D554A", bg="#0A0F0B", font=("Segoe UI", 8))
    total_lbl.pack(pady=(0, 10))
    refresh_total_label()

    def toggle_drawer():
        if drawer.winfo_ismapped():
            drawer.place_forget()
        else:
            drawer.place(x=0, y=0, width=W, height=H)
            drawer.lift()

    def flash_error(msg):
        """Show the failure on the home screen for a few seconds."""
        token = S.get("_flash", 0) + 1
        S["_flash"] = token
        cv.itemconfigure(status_id, text=msg, fill=AMBER)

        def revert():
            if S.get("_flash") == token and not S["running"]:
                cv.itemconfigure(status_id, text="قطع است", fill=IVORY)

        root.after(4500, revert)

    cv.tag_bind("ham", "<Button-1>", lambda e: toggle_drawer())

    set_mode("fast")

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
    def ensure_core_bg():
        if not S["singbox"]:
            log("آماده‌سازی هسته…")
            S["singbox"] = ensure_core(BASE / "bin", on_log=log)
        return S["singbox"]

    def rows_map():
        return {f"s{i}": c.name for i, c in enumerate(S["ranked"])}

    def publish_ranked(rows):
        S["ranked"] = rows
        if rows:
            best = rows[0]
            log(f"{len(rows)} سرور آماده — بهترین: {best.name[:40]}")
            if S["auto_connect"]:
                S["auto_connect"] = False
                log("اتصال خودکار…")
                ui(lambda: start_mode(S["pending_mode"], S["ranked"],
                                      pinned=S["pinned"]))

    def set_state(text_fa, kind):
        col = {"off": IVORY, "on": WAVE, "busy": AMBER}[kind]
        on = kind == "on"
        cv.itemconfigure(status_id, text=text_fa, fill=col)
        layout_power("قطع اتصال" if on else "اتصال", on)
        paint_dots(on)

    def task_update():
        def run():
            try:
                url = st.get("update_url", "").strip()
                rows = []
                if url:
                    ui(lambda: set_state("در حال دریافت لیست…", "busy"))
                    rows, _ = fetch_best(url, on_log=log)
                    if not rows:
                        log("لیست سرور جنگل‌من دریافت نشد (احتمالاً Worker ریدیپلوی نشده)؛ "
                            "از لیست عمومی استفاده می‌کنم…")
                else:
                    log("آدرس به‌روزرسانی خالی است؛ از منابع عمومی استفاده می‌شود.")
                if not rows:
                    # never leave the button dead: public sources + deep test
                    task_test_worker()
                    return
                own = own_config(st)
                S["own"] = own
                allrows = ([own] if own else []) + rows
                S["all"] = allrows
                publish_ranked(allrows)
                ui(lambda: set_state("قطع است", "off"))
                log("لیست آماده است — دکمهٔ پاور را بزن.")
            except Exception as e:
                log(f"خطا: {e}")
                ui(lambda: flash_error("اتصال نشد! جزئیات در منوی ☰"))

        threading.Thread(target=run, daemon=True).start()

    def task_test_worker(limit=None):
        singbox = ensure_core_bg()
        ui(lambda: set_state("در حال دریافت لیست…", "busy"))
        configs = fetch_all(st.get("sources") or DEFAULT_SOURCES, on_log=log)
        own = own_config(st)
        S["own"] = own
        if own:
            configs = [own] + configs
        total = len(configs) if limit is None else min(limit, len(configs))
        configs = configs[:total]
        log(f"تست عمیق روی {total} کانفیگ شروع شد…")

        def on_progress(done, _total):
            if done % 4 == 0 or done == total:
                txt = f"در حال تست… {done}/{total}"
                ui(lambda t=txt: cv.itemconfigure(status_id, text=t, fill=AMBER))

        rows = test_all(configs, singbox, on_progress=on_progress, prefer=own)
        S["all"] = rows
        publish_ranked(rows)
        ui(lambda: set_state("قطع است", "off"))
        if not rows:
            ui(lambda: flash_error("هیچ سرور زنده‌ای نبود"))
        log(f"تست تمام شد: {len(rows)} سرور سالم از {total} کانفیگ.")

    def start_mode(mode, rows, pinned=None):
        singbox = ensure_core_bg()
        S["generation"] += 1
        gen = S["generation"]
        S["stop"] = True
        time.sleep(0.05)

        ui(lambda: set_state("در حال اتصال…", "busy"))

        def attempt(use_tun):
            if kill_stale_core():
                log("یک هسته‌ی قدیمی از اجرای قبلی بسته شد.")
            conn = S["conn"] or Connector(singbox, WRDIR)
            S["conn"] = conn
            own = S["own"]
            own_pair = ("own", own.outbound) if own else None
            if mode == "stable":
                conn.connect("stable", pinned=pinned, tun=use_tun,
                             set_system_proxy=True)
            elif mode == "emergency":
                conn.connect("emergency", own=own_pair,
                             candidates=candidates_from(rows[:8]),
                             tun=use_tun, aggressive=agg_var.get(),
                             set_system_proxy=True)
            else:
                conn.connect("fast", own=own_pair,
                             candidates=candidates_from(rows[:40]),
                             tun=use_tun, set_system_proxy=True)

        def run():
            try:
                use_tun = st.get("tun", False)
                try:
                    attempt(use_tun)
                except Exception as e:
                    if not use_tun:
                        raise
                    # TUN needs admin — fall back to the system proxy, loudly
                    log(f"حالت TUN نشد: {e}")
                    log("دوباره با پروکسی سیستم وصل می‌شوم…")
                    attempt(False)
                S["mode"], S["running"], S["started"] = mode, True, time.time()
                S["sess_down"] = S["sess_up"] = 0
                S["_traffic_prev"] = None
                S["ping_hist"] = []
                S["current"] = pinned[0] if pinned else ""
                name = dict(rows_map()).get(S["current"],
                                            rows[0].name if rows else "?")
                log(f"متصل ({mode}) → {name}")
                ip = S["conn"].exit_ip()
                S["exit_ip"] = ip
                if ip:
                    ui(lambda: cv.itemconfigure(ip_id, text=f"آی‌پی خروجی: {ip}"))
                log(f"آی‌پی خروجی: {ip}   |   پروکسی محلی: 127.0.0.1:{PROXY_PORT}")
                ui(lambda: set_state("وصل شد", "on"))
                S["stop"] = False
                threading.Thread(target=watchdog, args=(gen,),
                                 daemon=True).start()
            except Exception as e:
                log(f"خطای اتصال: {e}")
                S["running"] = False
                if mode == "fast" and not S.get("_deep_used"):
                    S["_deep_used"] = True
                    log("سرورهای لیست فعلی زنده نیستند؛ دارم لیست عمومی را "
                        "عمیق تست می‌کنم (چند دقیقه)…")
                    ui(lambda: flash_error("لیست مرده بود؛ تست عمیق شروع شد…"))
                    S["auto_connect"] = True
                    task_test_worker(limit=140)
                else:
                    ui(lambda: flash_error("اتصال نشد! جزئیات در منوی ☰"))

        threading.Thread(target=run, daemon=True).start()

    def persist_totals():
        st["total_down"] = int(st.get("total_down", 0)) + S.get("sess_down", 0)
        st["total_up"] = int(st.get("total_up", 0)) + S.get("sess_up", 0)
        S["sess_down"] = S["sess_up"] = 0
        S["_traffic_prev"] = None
        try:
            save_settings(st)
        except Exception:
            pass
        refresh_total_label()

    def do_disconnect():
        S["stop"] = True
        S["running"] = False
        S["traffic"] = None
        S["rates"] = None
        S["last_ping_ms"] = None
        S["ping_hist"] = []
        persist_totals()
        if S["conn"]:
            S["conn"].disconnect()
        cv.itemconfigure(down_id, text="—")
        cv.itemconfigure(up_id, text="—")
        cv.itemconfigure(ping_id, text="—")
        cv.itemconfigure(down_rate_id, text="—")
        cv.itemconfigure(up_rate_id, text="—")
        cv.itemconfigure(ip_id, text="")
        redraw_spark()
        log("قطع شد.")
        ui(lambda: set_state("قطع است", "off"))

    def watchdog(gen):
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
                t0 = time.time()
                if conn.probe():
                    ping_ms = int((time.time() - t0) * 1000)
                    S["last_ping_ms"] = ping_ms
                    hist = S.setdefault("ping_hist", [])
                    hist.append(ping_ms)
                    if len(hist) > 48:
                        hist.pop(0)
                    fails = 0
                    S["ip_checks"] += 1
                    if S["ip_checks"] % 8 == 0:
                        ip = conn.exit_ip()
                        if ip:
                            S["exit_ip"] = ip
                            ui(lambda: cv.itemconfigure(
                                ip_id, text=f"آی‌پی خروجی: {ip}"))
                    continue
                fails += 1
            if fails < 2:
                continue
            fails = 0
            if S["mode"] == "fast":
                if S["ranked"] and len(S["ranked"]) > 1:
                    S["ranked"].append(S["ranked"].pop(0))
                    log(f"سوییچ خودکار → {S['ranked'][0].name[:32]}")
                    S["generation"] += 1
                    start_mode("fast", list(S["ranked"]))
                    return
            elif S["mode"] == "stable":
                log("سرور ثابت جواب نداد؛ دوباره همان وصل می‌شوم…")
                S["generation"] += 1
                start_mode("stable", S["ranked"], pinned=S["pinned"])
                return
            else:
                rotated += 1
                log(f"چرخش مسیر اضطراری (#{rotated})…")
                S["generation"] += 1
                start_mode("emergency", S["ranked"])
                return

    def open_servers_window():
        """نمای کامل و جدولی سرورها — برای کار جدی روی کامپیوتر."""
        import tkinter.ttk as ttk
        win = tk.Toplevel(root)
        win.title("سرورها — Jungle VPN")
        win.configure(bg="#0A0F0B")
        win.geometry("760x540")
        try:
            win.iconphoto(True, logo_img)
        except Exception:
            pass

        tk.Label(win, text="سرورهای گلچین — دبل‌کلیک روی ردیف: قفل + اتصال",
                 fg="#7F8378", bg="#0A0F0B",
                 font=("Segoe UI", 9)).pack(anchor="e", padx=16, pady=(12, 6))

        style = ttk.Style(win)
        try:
            style.theme_use("default")
        except Exception:
            pass
        style.configure("Jungle.Treeview", background="#10160F",
                        fieldbackground="#10160F", foreground="#E9DFBD",
                        rowheight=28, borderwidth=0, font=("Segoe UI", 9))
        style.configure("Jungle.Treeview.Heading", background="#131A12",
                        foreground="#8FD14F", relief="flat",
                        font=("Segoe UI Semibold", 9))
        style.map("Jungle.Treeview",
                  background=[("selected", "#1D3320")],
                  foreground=[("selected", "#C6FF9A")])

        frame = tk.Frame(win, bg="#0A0F0B")
        frame.pack(fill="both", expand=True, padx=16)
        cols = ("i", "name", "proto", "ping", "speed", "tier")
        tv = ttk.Treeview(frame, columns=cols, show="headings",
                          style="Jungle.Treeview", selectmode="browse")
        tv.heading("i", text="#", anchor="center")
        tv.column("i", width=36, stretch=False, anchor="center")
        tv.heading("name", text="سرور", anchor="w")
        tv.column("name", width=290, anchor="w")
        tv.heading("proto", text="پروتکل", anchor="center")
        tv.column("proto", width=64, anchor="center")
        tv.heading("ping", text="پینگ", anchor="center")
        tv.column("ping", width=74, anchor="center")
        tv.heading("speed", text="سرعت", anchor="center")
        tv.column("speed", width=92, anchor="center")
        tv.heading("tier", text="رده", anchor="center")
        tv.column("tier", width=46, anchor="center")
        vsb = ttk.Scrollbar(frame, orient="vertical", command=tv.yview)
        tv.configure(yscrollcommand=vsb.set)
        tv.pack(side="left", fill="both", expand=True)
        vsb.pack(side="right", fill="y")

        bar = tk.Frame(win, bg="#0A0F0B")
        bar.pack(fill="x", padx=16, pady=10)

        def fill():
            tv.delete(*tv.get_children())
            source = S["ranked"] or S["all"]
            if not source:
                tv.insert("", "end", values=("—", "لیست خالیه — اول «به‌روزرسانی لیست» را بزن", "", "", "", ""))
                return
            for i, c in enumerate(source):
                ping = f"{c.latency_ms} ms" if c.latency_ms and c.latency_ms > 0 else "؟"
                speed = f"{c.speed_mbps:.1f} Mbps" if c.speed_mbps else "—"
                tier = getattr(c, "tier", "") or "—"
                tv.insert("", "end", iid=str(i),
                          values=(i + 1, c.name[:46], c.protocol.upper(),
                                  ping, speed, tier))

        def connect_selected():
            sel = tv.selection()
            if not sel:
                return
            try:
                i = int(sel[0])
            except ValueError:
                return
            source = S["ranked"] or S["all"]
            if i >= len(source):
                return
            c = source[i]
            S["ranked"] = [c] + [x for x in source if x is not c]
            S["pending_mode"] = "stable"
            S["pinned"] = ("s0", c.outbound)
            S["pinned_name"] = c.name
            cv.itemconfigure(chip_id, text=c.name[:18])
            reflow_chip()
            set_mode("stable")
            log(f"قفل روی: {c.name[:40]}")
            win.destroy()
            if not S["running"]:
                on_power()

        def retest():
            win.destroy()
            threading.Thread(target=task_test_worker, daemon=True).start()

        tk.Button(bar, text="تست مجدد لیست (کندتر)", command=retest,
                  bg="#131A12", fg=IVORY, activebackground="#1D3320",
                  activeforeground=LIMEBTN, relief="flat", highlightthickness=1,
                  highlightbackground="#22301F",
                  font=("Segoe UI Semibold", 10), cursor="hand2").pack(side="right", ipady=5, ipadx=10)
        tk.Button(bar, text="بستن", command=win.destroy,
                  bg="#131A12", fg=IVORY, activebackground="#1D3320",
                  relief="flat", highlightthickness=1,
                  highlightbackground="#22301F",
                  font=("Segoe UI Semibold", 10), cursor="hand2").pack(side="right", padx=8, ipady=5, ipadx=10)
        tv.bind("<Double-1>", lambda e: connect_selected())
        fill()

    def on_power():
        if S["running"]:
            do_disconnect()
            return
        if not S["ranked"]:
            S["auto_connect"] = True
            log("لیست خالی است؛ در حال دریافت…")
            save_cfg()
            task_update()
            return
        save_cfg()
        start_mode(S["pending_mode"], S["ranked"], pinned=S["pinned"])

    cv.tag_bind("power", "<Button-1>", lambda e: on_power())

    def tick():
        now = time.time()
        if S["running"] and S["started"]:
            el = int(now - S["started"])
            h, rem = divmod(el, 3600)
            m, sec = divmod(rem, 60)
            cv.itemconfigure(dur_id,
                             text=f"{h:d}:{m:02d}:{sec:02d}" if h
                             else f"{m:02d}:{sec:02d}")
            if now - S["traffic_t"] > 2.0:
                S["traffic_t"] = now
                threading.Thread(target=poll_traffic, daemon=True).start()
            t = S["traffic"]
            if t:
                cv.itemconfigure(down_id, text=fmt_bytes(t[0]))
                cv.itemconfigure(up_id, text=fmt_bytes(t[1]))
            rates = S.get("rates")
            if rates:
                cv.itemconfigure(down_rate_id, text=fmt_rate(rates[0]))
                cv.itemconfigure(up_rate_id, text=fmt_rate(rates[1]))
            ping = S.get("last_ping_ms")
            if ping:
                cv.itemconfigure(ping_id, text=f"{ping} ms")
            redraw_spark()
        else:
            cv.itemconfigure(dur_id, text="00:00")
        root.after(1000, tick)

    def on_close():
        S["stop"] = True
        persist_totals()
        if S["conn"]:
            S["conn"].disconnect()
        root.destroy()

    root.protocol("WM_DELETE_WINDOW", on_close)
    layout_power("اتصال", False)
    set_state("قطع است", "off")
    root.after(150, drain)
    root.after(500, tick)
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
