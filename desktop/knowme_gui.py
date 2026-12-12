#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""KnowMe Windows Native Desktop App (.exe) — Beayy-style GUI + System Tray + Background Collector.

Features:
- Modern DPI-aware Windows Desktop GUI (Tkinter + ttk custom cards) + System Tray Icon (pystray + Pillow).
- Close [X] minimizes quietly to Windows System Tray; double-click/menu restores main window.
- Single-instance mutex + wakeup signal: launching KnowMe.exe again pops up the existing running window!
- Live today's PC software usage ranking with progress bars, total active focus time, current active window,
  sync status, 30-min pause button, autostart toggle (Registry HKCU\\...\\Run pointing to KnowMe.exe --minimized),
  one-click open full Web Dashboard, and connection settings dialog.
"""
from __future__ import annotations

import argparse
import ctypes
import ctypes.wintypes as wt
import hashlib
import json
import logging
import os
import sqlite3
import sys
import threading
import time
import tkinter as tk
from tkinter import messagebox, ttk
import urllib.request
import webbrowser
import winreg
from datetime import datetime
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

from PIL import Image, ImageDraw
import pystray

from desktop.knowme_tray import (
    APP_DIR,
    CFG_PATH,
    CHECKPOINT_MAX_S,
    FLUSH_INTERVAL_S,
    IDLE_CUTOFF_S,
    JOURNAL_SYNC_INTERVAL_S,
    POLL_INTERVAL_S,
    QUEUE_DB,
    LocalEventQueue,
    _setup_logging,
    flush_once,
    get_foreground_app,
    get_idle_seconds,
    is_workstation_locked,
    sync_local_journal_if_configured,
)

WAKE_EVENT_NAME = "Local\\KnowMeDesktopWakeEvent"
MUTEX_NAME = "Local\\KnowMeWindowsCollectorSingleton"
RUN_REG_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"
RUN_REG_VAL = "KnowMeDesktop"


def enable_high_dpi() -> None:
    try:
        ctypes.windll.shcore.SetProcessDpiAwareness(2)
    except Exception:
        try:
            ctypes.windll.user32.SetProcessDPIAware()
        except Exception:
            pass


def create_knowme_icon_image(size: int = 64, paused: bool = False) -> Image.Image:
    """Draw a crisp rounded dark-slate badge with KnowMe emerald/amber core dot."""
    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.rounded_rectangle((2, 2, size - 3, size - 3), radius=15, fill=(15, 23, 42, 255))
    dot_color = (245, 158, 11, 255) if paused else (16, 185, 129, 255)
    # Outer glow ring
    ring_color = (245, 158, 11, 75) if paused else (16, 185, 129, 80)
    d.ellipse((12, 12, size - 12, size - 12), fill=ring_color)
    d.ellipse((19, 19, size - 19, size - 19), fill=dot_color)
    return img


def fmt_dur_ms(ms: int) -> str:
    if ms <= 0:
        return "0m"
    sec = ms // 1000
    if sec < 60:
        return f"{sec}s"
    mins = sec // 60
    h, m = divmod(mins, 60)
    return f"{h}h {m}m" if h > 0 else f"{m}m"


class LocalStatsDB:
    """Stores local PC usage history for instant offline/live UI display inside KnowMe.exe."""

    def __init__(self, db_path: Path):
        self.db_path = db_path
        conn = sqlite3.connect(str(self.db_path))
        try:
            conn.execute(
                """CREATE TABLE IF NOT EXISTS local_pc_sessions(
                    session_id TEXT PRIMARY KEY,
                    local_date TEXT NOT NULL,
                    exe TEXT NOT NULL,
                    app_name TEXT NOT NULL,
                    start_ms INTEGER NOT NULL,
                    end_ms INTEGER NOT NULL,
                    duration_ms INTEGER NOT NULL
                )"""
            )
            conn.execute(
                "CREATE INDEX IF NOT EXISTS idx_lps_date ON local_pc_sessions(local_date)"
            )
            conn.commit()
        finally:
            conn.close()

    def record_session(self, session_id: str, exe: str, app_name: str, start_ms: int, end_ms: int) -> None:
        if end_ms <= start_ms:
            return
        local_date = datetime.fromtimestamp(start_ms / 1000.0).strftime("%Y-%m-%d")
        conn = sqlite3.connect(str(self.db_path))
        try:
            conn.execute(
                """INSERT OR REPLACE INTO local_pc_sessions(
                    session_id, local_date, exe, app_name, start_ms, end_ms, duration_ms
                ) VALUES (?,?,?,?,?,?,?)""",
                (session_id, local_date, exe, app_name, start_ms, end_ms, end_ms - start_ms),
            )
            conn.commit()
        finally:
            conn.close()

    def get_today_ranking(self, live_app: Optional[Tuple[str, str, str]], live_dur_ms: int) -> Tuple[int, List[Dict[str, Any]]]:
        today = datetime.now().strftime("%Y-%m-%d")
        conn = sqlite3.connect(str(self.db_path))
        try:
            rows = conn.execute(
                """SELECT exe, app_name, SUM(duration_ms)
                   FROM local_pc_sessions WHERE local_date=?
                   GROUP BY exe, app_name""",
                (today,),
            ).fetchall()
        finally:
            conn.close()

        by_exe: Dict[str, Dict[str, Any]] = {}
        for exe, app_name, dur in rows:
            by_exe[exe] = {"exe": exe, "app_name": app_name, "duration_ms": int(dur or 0)}

        if live_app and live_dur_ms > 0:
            lexe, lname, _ = live_app
            ent = by_exe.setdefault(lexe, {"exe": lexe, "app_name": lname, "duration_ms": 0})
            ent["duration_ms"] += live_dur_ms

        items = sorted(by_exe.values(), key=lambda x: x["duration_ms"], reverse=True)
        total_ms = sum(x["duration_ms"] for x in items)
        return total_ms, items


def get_exe_launch_cmd(minimized: bool = True) -> str:
    if getattr(sys, "frozen", False):
        exe_path = Path(sys.executable).resolve()
        return f'"{exe_path}" --minimized' if minimized else f'"{exe_path}"'
    pyw = Path(sys.executable).with_name("pythonw.exe")
    runner = pyw if pyw.is_file() else Path(sys.executable)
    script = Path(__file__).resolve()
    return f'"{runner}" "{script}" --minimized'


def is_autostart_enabled() -> bool:
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_REG_KEY, 0, winreg.KEY_READ) as k:
            val, _ = winreg.QueryValueEx(k, RUN_REG_VAL)
            return bool(val)
    except FileNotFoundError:
        return False
    except Exception:
        return False


def set_autostart(enabled: bool) -> None:
    # Clean up old VBS startup file if present so only KnowMe.exe autostart exists
    old_vbs = Path(os.environ.get("APPDATA", "")) / "Microsoft" / "Windows" / "Start Menu" / "Programs" / "Startup" / "KnowMeCollector.vbs"
    if old_vbs.is_file():
        try:
            old_vbs.unlink()
        except Exception:
            pass
    with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_REG_KEY, 0, winreg.KEY_SET_VALUE) as k:
        if enabled:
            winreg.SetValueEx(k, RUN_REG_VAL, 0, winreg.REG_SZ, get_exe_launch_cmd(minimized=True))
        else:
            try:
                winreg.DeleteValue(k, RUN_REG_VAL)
            except FileNotFoundError:
                pass


class KnowMeDesktopApp:
    def __init__(self, start_minimized: bool = False):
        self.log = _setup_logging()
        APP_DIR.mkdir(parents=True, exist_ok=True)
        self.cfg = self._load_cfg()
        self.queue = LocalEventQueue(QUEUE_DB)
        self.stats_db = LocalStatsDB(QUEUE_DB)

        self.running = True
        self.paused_until_s = 0.0
        self.cur_app: Optional[Tuple[str, str, str]] = None
        self.cur_start_ms: int = 0
        self.last_sync_ok_str: str = "等待首次同步"
        self.state_label: str = "正在监听前台窗口"

        self.root = tk.Tk()
        self.root.title("KnowMe 知我 · Windows 桌面端")
        self.root.geometry("560x650")
        self.root.minsize(520, 560)
        self.root.configure(bg="#F1F5F9")

        # Window icon
        self._tk_icon = self._make_photo_icon()
        self.root.iconphoto(True, self._tk_icon)
        self.root.protocol("WM_DELETE_WINDOW", self.hide_to_tray)

        self._build_ui()
        self.tray_icon: Optional[pystray.Icon] = None
        self._start_tray()
        self._start_worker_thread()
        self._start_wake_listener()

        if start_minimized:
            self.root.withdraw()
        self._ui_tick()

    def _make_photo_icon(self) -> tk.PhotoImage:
        import io

        im = create_knowme_icon_image(64, paused=False)
        buf = io.BytesIO()
        im.save(buf, format="PNG")
        return tk.PhotoImage(data=buf.getvalue())

    def _load_cfg(self) -> Dict[str, Any]:
        if CFG_PATH.is_file():
            try:
                return json.loads(CFG_PATH.read_text(encoding="utf-8"))
            except Exception:
                pass
        default_cfg = {
            "write_url": "https://rexy-ser.tail290f9e.ts.net",
            "fallback_write_url": "",
            "device_token": "",
            "private_url": "http://172.16.2.13:8091",
            "private_token": "",
            "journal_dir": "",
        }
        CFG_PATH.write_text(json.dumps(default_cfg, ensure_ascii=False, indent=2), encoding="utf-8")
        return default_cfg

    def _save_cfg(self) -> None:
        CFG_PATH.write_text(json.dumps(self.cfg, ensure_ascii=False, indent=2), encoding="utf-8")

    def _build_ui(self) -> None:
        # Top Header Bar
        hdr = tk.Frame(self.root, bg="#0F172A", padx=20, pady=14)
        hdr.pack(fill=tk.X)

        title_row = tk.Frame(hdr, bg="#0F172A")
        title_row.pack(fill=tk.X)
        tk.Label(
            title_row,
            text="● KnowMe 知我",
            font=("Microsoft YaHei UI", 15, "bold"),
            fg="#10B981",
            bg="#0F172A",
        ).pack(side=tk.LEFT)
        tk.Label(
            title_row,
            text="Windows 屏幕专注与日志同步客户端",
            font=("Microsoft YaHei UI", 9),
            fg="#94A3B8",
            bg="#0F172A",
            padx=10,
        ).pack(side=tk.LEFT, pady=(4, 0))

        tk.Button(
            title_row,
            text="🌐 打开全景看板",
            font=("Microsoft YaHei UI", 9, "bold"),
            bg="#0284C7",
            fg="white",
            activebackground="#0369A1",
            activeforeground="white",
            relief=tk.FLAT,
            padx=10,
            pady=4,
            cursor="hand2",
            command=self.open_web_dashboard,
        ).pack(side=tk.RIGHT)

        # Main Body
        body = tk.Frame(self.root, bg="#F1F5F9", padx=16, pady=12)
        body.pack(fill=tk.BOTH, expand=True)

        # Card 1: Live Focus & Sync Status
        card1 = tk.Frame(body, bg="white", highlightbackground="#E2E8F0", highlightthickness=1, padx=16, pady=12)
        card1.pack(fill=tk.X, pady=(0, 10))

        top_stat = tk.Frame(card1, bg="white")
        top_stat.pack(fill=tk.X)
        self.lbl_status = tk.Label(
            top_stat,
            text="🟢 正在记录电脑活跃使用",
            font=("Microsoft YaHei UI", 11, "bold"),
            fg="#059669",
            bg="white",
        )
        self.lbl_status.pack(side=tk.LEFT)

        self.lbl_today_total = tk.Label(
            top_stat,
            text="今日累计 0m",
            font=("Microsoft YaHei UI", 12, "bold"),
            fg="#0F172A",
            bg="white",
        )
        self.lbl_today_total.pack(side=tk.RIGHT)

        self.lbl_active_win = tk.Label(
            card1,
            text="当前焦点：检测中…",
            font=("Microsoft YaHei UI", 9),
            fg="#334155",
            bg="white",
            anchor="w",
        )
        self.lbl_active_win.pack(fill=tk.X, pady=(6, 2))

        self.lbl_sync = tk.Label(
            card1,
            text="待传队列：0 条  |  最近同步：等待首次同步",
            font=("Microsoft YaHei UI", 8),
            fg="#64748B",
            bg="white",
            anchor="w",
        )
        self.lbl_sync.pack(fill=tk.X)

        btn_bar = tk.Frame(card1, bg="white", pady=6)
        btn_bar.pack(fill=tk.X)

        tk.Button(
            btn_bar,
            text="🔄 立即同步 & 更新日志",
            font=("Microsoft YaHei UI", 9),
            bg="#0F172A",
            fg="white",
            relief=tk.FLAT,
            padx=10,
            pady=4,
            cursor="hand2",
            command=self.manual_sync_now,
        ).pack(side=tk.LEFT, padx=(0, 8))

        self.btn_pause = tk.Button(
            btn_bar,
            text="⏸ 暂停 30 分钟",
            font=("Microsoft YaHei UI", 9),
            bg="#F59E0B",
            fg="white",
            relief=tk.FLAT,
            padx=10,
            pady=4,
            cursor="hand2",
            command=self.toggle_pause,
        )
        self.btn_pause.pack(side=tk.LEFT, padx=(0, 8))

        tk.Button(
            btn_bar,
            text="⚙ 连接设置",
            font=("Microsoft YaHei UI", 9),
            bg="#E2E8F0",
            fg="#1E293B",
            relief=tk.FLAT,
            padx=10,
            pady=4,
            cursor="hand2",
            command=self.open_settings_dialog,
        ).pack(side=tk.LEFT)

        self.var_autostart = tk.BooleanVar(value=is_autostart_enabled())
        tk.Checkbutton(
            btn_bar,
            text="开机自动驻留托盘",
            variable=self.var_autostart,
            font=("Microsoft YaHei UI", 9),
            bg="white",
            fg="#334155",
            activebackground="white",
            command=self._on_toggle_autostart,
        ).pack(side=tk.RIGHT)

        # Card 2: Today's PC App Ranking (Beayy-style visual bars)
        card2 = tk.Frame(body, bg="white", highlightbackground="#E2E8F0", highlightthickness=1, padx=16, pady=12)
        card2.pack(fill=tk.BOTH, expand=True)

        c2_hdr = tk.Frame(card2, bg="white")
        c2_hdr.pack(fill=tk.X, pady=(0, 8))
        tk.Label(
            c2_hdr,
            text="💻 今日电脑软件使用时长排行",
            font=("Microsoft YaHei UI", 10, "bold"),
            fg="#0F172A",
            bg="white",
        ).pack(side=tk.LEFT)
        tk.Label(
            c2_hdr,
            text="关闭窗口自动最小化到右下角托盘常驻",
            font=("Microsoft YaHei UI", 8),
            fg="#94A3B8",
            bg="white",
        ).pack(side=tk.RIGHT)

        self.canvas = tk.Canvas(card2, bg="white", highlightthickness=0)
        sb = ttk.Scrollbar(card2, orient="vertical", command=self.canvas.yview)
        self.list_frame = tk.Frame(self.canvas, bg="white")
        self.list_frame.bind(
            "<Configure>", lambda _e: self.canvas.configure(scrollregion=self.canvas.bbox("all"))
        )
        self._canvas_win = self.canvas.create_window((0, 0), window=self.list_frame, anchor="nw")
        self.canvas.bind(
            "<Configure>", lambda e: self.canvas.itemconfig(self._canvas_win, width=e.width)
        )
        self.canvas.configure(yscrollcommand=sb.set)
        self.canvas.pack(side=tk.LEFT, fill=tk.BOTH, expand=True)
        sb.pack(side=tk.RIGHT, fill=tk.Y)

    def _on_toggle_autostart(self) -> None:
        try:
            set_autostart(self.var_autostart.get())
        except Exception as exc:
            messagebox.showerror("开机自启设置失败", str(exc))

    def is_paused(self) -> bool:
        return time.time() < self.paused_until_s

    def toggle_pause(self) -> None:
        if self.is_paused():
            self.paused_until_s = 0.0
        else:
            self.paused_until_s = time.time() + 1800.0
        self._refresh_tray_icon()

    def _refresh_tray_icon(self) -> None:
        if self.tray_icon:
            self.tray_icon.icon = create_knowme_icon_image(64, paused=self.is_paused())

    def open_web_dashboard(self) -> None:
        priv = (self.cfg.get("private_url") or "http://172.16.2.13:8091").rstrip("/")
        tok = (self.cfg.get("private_token") or "").strip()
        url = f"{priv}/?token={tok}" if tok else f"{priv}/"
        webbrowser.open(url)

    def open_settings_dialog(self) -> None:
        dlg = tk.Toplevel(self.root)
        dlg.title("KnowMe 服务器与日志设置")
        dlg.geometry("460x360")
        dlg.configure(bg="white", padx=18, pady=14)
        dlg.transient(self.root)
        dlg.grab_set()

        fields = [
            ("只写网关 URL (HTTPS):", "write_url"),
            ("本机写入 Token (win-mainpc):", "device_token"),
            ("私网看板 URL (:8091):", "private_url"),
            ("私网读取 Token:", "private_token"),
            ("本地个人日志目录 (可选):", "journal_dir"),
        ]
        entries: Dict[str, tk.Entry] = {}
        for label_txt, key in fields:
            tk.Label(dlg, text=label_txt, font=("Microsoft YaHei UI", 9), bg="white", fg="#334155").pack(anchor="w", pady=(6, 2))
            ent = tk.Entry(dlg, font=("Consolas", 9), relief=tk.SOLID, bd=1)
            ent.insert(0, str(self.cfg.get(key) or ""))
            ent.pack(fill=tk.X, ipady=3)
            entries[key] = ent

        def _save() -> None:
            for k, ent in entries.items():
                self.cfg[k] = ent.get().strip()
            self._save_cfg()
            dlg.destroy()
            self.manual_sync_now()

        tk.Button(
            dlg,
            text="保存并立即测试同步",
            font=("Microsoft YaHei UI", 9, "bold"),
            bg="#059669",
            fg="white",
            relief=tk.FLAT,
            padx=14,
            pady=6,
            command=_save,
        ).pack(pady=14)

    def manual_sync_now(self) -> None:
        def _job() -> None:
            now_ms = int(time.time() * 1000)
            self._checkpoint_current_session(now_ms)
            ok = flush_once(self.queue, self.cfg, self.log)
            if ok:
                self.last_sync_ok_str = datetime.now().strftime("%H:%M:%S")
            sync_local_journal_if_configured(self.cfg, self.log)

        threading.Thread(target=_job, daemon=True).start()

    def hide_to_tray(self) -> None:
        self.root.withdraw()

    def show_window(self) -> None:
        self.root.after(0, self._restore_on_main_thread)

    def _restore_on_main_thread(self) -> None:
        self.root.deiconify()
        self.root.state("normal")
        self.root.lift()
        self.root.focus_force()

    def quit_app(self) -> None:
        self.running = False
        now_ms = int(time.time() * 1000)
        self._close_session(now_ms)
        flush_once(self.queue, self.cfg, self.log)
        if self.tray_icon:
            try:
                self.tray_icon.stop()
            except Exception:
                pass
        self.root.after(0, self.root.destroy)

    def _start_tray(self) -> None:
        menu = pystray.Menu(
            pystray.MenuItem("打开 KnowMe 主界面", lambda _i, _m: self.show_window(), default=True),
            pystray.MenuItem("打开全维度网页看板", lambda _i, _m: self.open_web_dashboard()),
            pystray.MenuItem("立即同步数据与日志", lambda _i, _m: self.manual_sync_now()),
            pystray.MenuItem(
                lambda _item: "恢复记录" if self.is_paused() else "暂停记录 30 分钟",
                lambda _i, _m: self.toggle_pause(),
            ),
            pystray.Menu.SEPARATOR,
            pystray.MenuItem("彻底退出 KnowMe", lambda _i, _m: self.quit_app()),
        )
        self.tray_icon = pystray.Icon(
            "KnowMe",
            create_knowme_icon_image(64, paused=False),
            "KnowMe 知我 · 正在记录电脑屏幕时长",
            menu,
        )
        threading.Thread(target=self.tray_icon.run, daemon=True).start()

    def _close_session(self, now_ms: int) -> None:
        if self.cur_app is not None and now_ms - self.cur_start_ms >= 1500:
            exe_name, friendly, title = self.cur_app
            ev_id = f"pc-{self.cur_start_ms}"
            self.queue.enqueue(
                ev_id,
                "pc.focus",
                self.cur_start_ms,
                {
                    "exe": exe_name,
                    "app_name": friendly,
                    "window_title": title,
                    "start_ms": self.cur_start_ms,
                    "end_ms": now_ms,
                },
            )
            self.stats_db.record_session(ev_id, exe_name, friendly, self.cur_start_ms, now_ms)
        self.cur_app = None
        self.cur_start_ms = 0

    def _checkpoint_current_session(self, now_ms: int) -> None:
        if self.cur_app is not None and now_ms - self.cur_start_ms >= 2000:
            active = self.cur_app
            self._close_session(now_ms)
            self.cur_app = active
            self.cur_start_ms = now_ms

    def _start_worker_thread(self) -> None:
        def _loop() -> None:
            last_flush = 0.0
            last_hb = 0.0
            last_journal = 0.0
            while self.running:
                now_s = time.time()
                now_ms = int(now_s * 1000)
                try:
                    if self.is_paused():
                        self._close_session(now_ms)
                        self.state_label = "已暂停记录"
                    else:
                        locked = is_workstation_locked()
                        idle_s = get_idle_seconds()
                        active_app = None if (locked or idle_s >= IDLE_CUTOFF_S) else get_foreground_app()
                        if active_app is None:
                            self._close_session(now_ms)
                            self.state_label = "锁屏或闲置满5分钟 (已停止计时)"
                        else:
                            self.state_label = f"{active_app[1]}  ({active_app[0]})"
                            if self.cur_app is None:
                                self.cur_app = active_app
                                self.cur_start_ms = now_ms
                            elif (self.cur_app[0], self.cur_app[1]) != (active_app[0], active_app[1]):
                                self._close_session(now_ms)
                                self.cur_app = active_app
                                self.cur_start_ms = now_ms
                            else:
                                if active_app[2]:
                                    self.cur_app = active_app
                                if (now_ms - self.cur_start_ms) >= int(CHECKPOINT_MAX_S * 1000):
                                    self._checkpoint_current_session(now_ms)

                    if now_s - last_hb >= 300.0:
                        st_code = "paused" if self.is_paused() else ("active_focus" if self.cur_app else "locked_or_idle")
                        self.queue.enqueue(
                            f"win-hb-{now_ms}",
                            "collector.status",
                            now_ms,
                            {"state": st_code, "queue_depth": self.queue.count()},
                        )
                        last_hb = now_s

                    if now_s - last_flush >= FLUSH_INTERVAL_S:
                        if flush_once(self.queue, self.cfg, self.log):
                            self.last_sync_ok_str = datetime.now().strftime("%H:%M:%S")
                        last_flush = now_s

                    if now_s - last_journal >= JOURNAL_SYNC_INTERVAL_S:
                        sync_local_journal_if_configured(self.cfg, self.log)
                        last_journal = now_s
                except Exception as exc:
                    self.log.exception("Desktop collector loop error: %s", exc)
                time.sleep(POLL_INTERVAL_S)

        threading.Thread(target=_loop, daemon=True).start()

    def _start_wake_listener(self) -> None:
        """Listen on Win32 named event so double-clicking KnowMe.exe again pops up this window."""
        if os.name != "nt":
            return
        k32 = ctypes.windll.kernel32
        hev = k32.CreateEventW(None, False, False, WAKE_EVENT_NAME)
        if not hev:
            return

        def _waiter() -> None:
            while self.running:
                res = k32.WaitForSingleObject(hev, 1000)
                if res == 0:  # WAIT_OBJECT_0
                    self.show_window()

        threading.Thread(target=_waiter, daemon=True).start()

    def _ui_tick(self) -> None:
        if not self.running:
            return
        try:
            if self.root.state() != "withdrawn":
                now_ms = int(time.time() * 1000)
                live_ms = (now_ms - self.cur_start_ms) if (self.cur_app and self.cur_start_ms > 0) else 0
                total_ms, items = self.stats_db.get_today_ranking(self.cur_app, live_ms)

                if self.is_paused():
                    rem = max(1, int((self.paused_until_s - time.time()) / 60))
                    self.lbl_status.config(text=f"⏸ 已暂停记录 (剩余 {rem} 分钟自动恢复)", fg="#D97706")
                    self.btn_pause.config(text="▶ 立即恢复记录", bg="#059669")
                else:
                    self.lbl_status.config(text="🟢 正在记录电脑活跃使用", fg="#059669")
                    self.btn_pause.config(text="⏸ 暂停 30 分钟", bg="#F59E0B")

                self.lbl_today_total.config(text=f"今日电脑专注：{fmt_dur_ms(total_ms)}")
                title_snip = f" — {self.cur_app[2][:38]}" if (self.cur_app and self.cur_app[2]) else ""
                self.lbl_active_win.config(text=f"当前焦点：{self.state_label}{title_snip}")
                self.lbl_sync.config(
                    text=f"待传队列：{self.queue.count()} 条  |  最近同步：{self.last_sync_ok_str}  |  服务器：{self.cfg.get('write_url', '')}"
                )

                for w in self.list_frame.winfo_children():
                    w.destroy()

                if not items:
                    tk.Label(
                        self.list_frame,
                        text="正在统计今日电脑软件使用时长，切换或专注几秒后即可看到排行…",
                        font=("Microsoft YaHei UI", 9),
                        fg="#94A3B8",
                        bg="white",
                        pady=20,
                    ).pack()
                else:
                    max_ms = max(1, items[0]["duration_ms"])
                    for idx, it in enumerate(items[:15], 1):
                        row = tk.Frame(self.list_frame, bg="white", pady=4)
                        row.pack(fill=tk.X)
                        meta = tk.Frame(row, bg="white")
                        meta.pack(fill=tk.X)
                        tk.Label(
                            meta,
                            text=f"{idx}. {it['app_name']}",
                            font=("Microsoft YaHei UI", 9, "bold"),
                            fg="#1E293B",
                            bg="white",
                        ).pack(side=tk.LEFT)
                        tk.Label(
                            meta,
                            text=fmt_dur_ms(it["duration_ms"]),
                            font=("Consolas", 9, "bold"),
                            fg="#475569",
                            bg="white",
                        ).pack(side=tk.RIGHT)

                        bar_bg = tk.Frame(row, bg="#F1F5F9", height=7)
                        bar_bg.pack(fill=tk.X, pady=(2, 2))
                        bar_bg.pack_propagate(False)
                        pct = max(0.02, min(1.0, it["duration_ms"] / max_ms))
                        fill = tk.Frame(bar_bg, bg="#0284C7" if idx == 1 else "#10B981")
                        fill.place(relx=0, rely=0, relheight=1.0, relwidth=pct)
        except Exception:
            pass
        self.root.after(2000, self._ui_tick)

    def run(self) -> None:
        self.root.mainloop()


def main() -> None:
    ap = argparse.ArgumentParser(description="KnowMe Windows Desktop Client")
    ap.add_argument("--minimized", action="store_true", help="Start minimized in system tray")
    args = ap.parse_args()

    enable_high_dpi()
    if os.name == "nt":
        k32 = ctypes.windll.kernel32
        mutex = k32.CreateMutexW(None, False, MUTEX_NAME)
        if k32.GetLastError() == 183:  # Already running -> signal existing window to pop up!
            hev = k32.OpenEventW(0x0002, False, WAKE_EVENT_NAME)  # EVENT_MODIFY_STATE
            if hev:
                k32.SetEvent(hev)
                k32.CloseHandle(hev)
            return
        _keep_mutex_alive = mutex  # noqa: F841

    app = KnowMeDesktopApp(start_minimized=args.minimized)
    app.run()


if __name__ == "__main__":
    main()
