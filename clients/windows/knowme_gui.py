#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""KnowMe Windows Native Desktop App v2.0 — Frameless Dark Obsidian Cockpit + Mini Tray HUD.

Architecture:
- Microsoft Edge WebView2 (via pywebview) frameless main cockpit + frameless bottom-right Tray Mini HUD.
- Windows 11 DWM native rounded corners (DWMWA_WINDOW_CORNER_PREFERENCE) + native HTCAPTION drag & 8-edge resize.
- Pure Win32 Shell_NotifyIconW system tray:
    * Single Left-Click -> Toggles sleek bottom-right Mini Popover HUD above taskbar.
    * Double Left-Click -> Opens / restores full Main Lifelog Cockpit.
    * Right-Click       -> Native Windows quick-action context menu.
- Embedded 127.0.0.1 ThreadingHTTPServer bridge:
    * Serves local UI, native Win32 extracted .exe icons, live 1s focus stats, window-title drill-down,
      hourly heatmaps, privacy eraser, local Markdown journal read/write, and proxies KnowMe Private Core (:8091)
      plus AMap JS API 2.0 /_AMapService security host seamlessly without CORS or token prompts.
- Custom URL Protocol `knowme://` (`knowme://open`, `knowme://day/YYYY-MM-DD`, `knowme://tab/<name>`, `knowme://sync`)
  and `--quit` flag for zero-friction Inno Setup upgrades/uninstalls.
"""
from __future__ import annotations

import argparse
import ctypes
import ctypes.wintypes as wt
import io
import json
import logging
import mimetypes
import os
import shutil
import socket
import sqlite3
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import webbrowser
import winreg
from datetime import datetime, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Set, Tuple

from PIL import Image, ImageDraw
import webview

from knowme_tray import (
    BOOTSTRAP_DIR,
    CHECKPOINT_MAX_S,
    FLUSH_INTERVAL_S,
    IDLE_CUTOFF_S,
    IPC_CMD_PATH,
    JOURNAL_SYNC_INTERVAL_S,
    POLL_INTERVAL_S,
    LocalEventQueue,
    _setup_logging,
    flush_once,
    get_foreground_app_detail,
    get_idle_seconds,
    is_workstation_locked,
    resolve_data_dir,
    save_custom_data_dir_pointer,
    sync_local_journal_if_configured,
)
from win_icons import get_app_icon_png, register_exe_path

APP_VERSION = "2.1.0"
MAIN_WIN_TITLE = "KnowMe 知我 · 数字生命舱"
HUD_WIN_TITLE = "KnowMe Quick HUD"
WAKE_EVENT_NAME = "Local\\KnowMeDesktopWakeEvent"
MUTEX_NAME = "Local\\KnowMeWindowsCollectorSingleton"
RUN_REG_KEY = r"Software\Microsoft\Windows\CurrentVersion\Run"
RUN_REG_VAL = "KnowMeDesktop"
PROTOCOL_KEY = r"Software\Classes\knowme"


def get_resource_dir() -> Path:
    if getattr(sys, "frozen", False):
        meipass = getattr(sys, "_MEIPASS", None)
        if meipass:
            return Path(meipass)
        return Path(sys.executable).resolve().parent
    return Path(__file__).resolve().parent


def enable_high_dpi() -> None:
    if os.name != "nt":
        return
    try:
        ctypes.windll.shcore.SetProcessDpiAwareness(2)
    except Exception:
        try:
            ctypes.windll.user32.SetProcessDPIAware()
        except Exception:
            pass


def create_knowme_icon_image(size: int = 64, paused: bool = False) -> Image.Image:
    """Load bundled app_icon.png (with amber pause dot overlay if paused), or draw crisp fallback."""
    res_dir = get_resource_dir()
    png_path = res_dir / "assets" / "app_icon.png"
    if png_path.is_file():
        try:
            base = Image.open(png_path).convert("RGBA").resize((size, size), Image.Resampling.LANCZOS)
            mask = Image.new("L", (size, size), 0)
            ImageDraw.Draw(mask).rounded_rectangle((1, 1, size - 2, size - 2), radius=max(4, size // 5), fill=255)
            img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
            img.paste(base, (0, 0), mask)
            if paused:
                d = ImageDraw.Draw(img)
                r = max(6, size // 3)
                d.ellipse((size - r - 2, size - r - 2, size - 2, size - 2), fill=(245, 158, 11, 255), outline=(15, 23, 42, 255), width=max(1, size // 24))
            return img
        except Exception:
            pass

    img = Image.new("RGBA", (size, size), (0, 0, 0, 0))
    d = ImageDraw.Draw(img)
    d.rounded_rectangle((2, 2, size - 3, size - 3), radius=max(6, size // 4), fill=(11, 17, 32, 255))
    dot_color = (245, 158, 11, 255) if paused else (16, 185, 129, 255)
    ring_color = (245, 158, 11, 80) if paused else (16, 185, 129, 85)
    pad1 = max(6, size // 5)
    pad2 = max(10, size * 3 // 10)
    d.ellipse((pad1, pad1, size - pad1, size - pad1), fill=ring_color)
    d.ellipse((pad2, pad2, size - pad2, size - pad2), fill=dot_color)
    return img


class LocalStatsDB:
    """Stores local PC usage history with window titles & hourly drill-down inside %LOCALAPPDATA%\\KnowMe\\pc_queue.db."""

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
                    duration_ms INTEGER NOT NULL,
                    win_title TEXT DEFAULT ''
                )"""
            )
            cols = {r[1] for r in conn.execute("PRAGMA table_info(local_pc_sessions)").fetchall()}
            if "win_title" not in cols:
                conn.execute("ALTER TABLE local_pc_sessions ADD COLUMN win_title TEXT DEFAULT ''")
            conn.execute("CREATE INDEX IF NOT EXISTS idx_lps_date ON local_pc_sessions(local_date)")
            conn.commit()
        finally:
            conn.close()

    def record_session(
        self,
        session_id: str,
        exe: str,
        app_name: str,
        win_title: str,
        start_ms: int,
        end_ms: int,
    ) -> None:
        if end_ms <= start_ms:
            return
        local_date = datetime.fromtimestamp(start_ms / 1000.0).strftime("%Y-%m-%d")
        conn = sqlite3.connect(str(self.db_path))
        try:
            conn.execute(
                """INSERT OR REPLACE INTO local_pc_sessions(
                    session_id, local_date, exe, app_name, start_ms, end_ms, duration_ms, win_title
                ) VALUES (?,?,?,?,?,?,?,?)""",
                (session_id, local_date, exe, app_name, start_ms, end_ms, end_ms - start_ms, win_title or ""),
            )
            conn.commit()
        finally:
            conn.close()

    def erase_since_ms(self, cutoff_ms: int) -> int:
        conn = sqlite3.connect(str(self.db_path))
        try:
            # Delete sessions starting after cutoff, and trim any overlapping session
            cur1 = conn.execute("DELETE FROM local_pc_sessions WHERE start_ms >= ?", (cutoff_ms,))
            removed = int(cur1.rowcount or 0)
            overlapping = conn.execute(
                "SELECT session_id, start_ms FROM local_pc_sessions WHERE start_ms < ? AND end_ms > ?",
                (cutoff_ms, cutoff_ms),
            ).fetchall()
            for sid, s_ms in overlapping:
                new_dur = cutoff_ms - int(s_ms)
                if new_dur < 1500:
                    conn.execute("DELETE FROM local_pc_sessions WHERE session_id=?", (sid,))
                else:
                    conn.execute(
                        "UPDATE local_pc_sessions SET end_ms=?, duration_ms=? WHERE session_id=?",
                        (cutoff_ms, new_dur, sid),
                    )
                removed += 1
            conn.commit()
            return removed
        finally:
            conn.close()

    def get_day_deep_dive(
        self,
        local_date: str,
        live_app: Optional[Tuple[str, str, str, str]] = None,
        live_start_ms: int = 0,
        now_ms: int = 0,
    ) -> Dict[str, Any]:
        conn = sqlite3.connect(str(self.db_path))
        try:
            rows = conn.execute(
                """SELECT exe, app_name, win_title, start_ms, end_ms, duration_ms
                   FROM local_pc_sessions
                   WHERE local_date=?
                   ORDER BY start_ms ASC""",
                (local_date,),
            ).fetchall()
        finally:
            conn.close()

        all_rows: List[Tuple[str, str, str, int, int, int]] = [
            (r[0], r[1], r[2] or "", int(r[3]), int(r[4]), int(r[5])) for r in rows
        ]
        today_str = datetime.now().strftime("%Y-%m-%d")
        if local_date == today_str and live_app and live_start_ms > 0 and now_ms > live_start_ms:
            all_rows.append(
                (live_app[0], live_app[1], live_app[2] or "", live_start_ms, now_ms, now_ms - live_start_ms)
            )

        hourly_ms = [0] * 24
        by_exe: Dict[str, Dict[str, Any]] = {}
        timeline: List[Dict[str, Any]] = []

        for exe, app_name, win_title, s_ms, e_ms, dur_ms in all_rows:
            if dur_ms <= 0:
                continue
            low = exe.lower()
            ent = by_exe.get(low)
            if ent is None:
                ent = {
                    "exe": exe,
                    "app_name": app_name,
                    "duration_ms": 0,
                    "sessions_count": 0,
                    "titles_map": {},
                    "hourly_ms": [0] * 24,
                }
                by_exe[low] = ent
            ent["duration_ms"] += dur_ms
            ent["sessions_count"] += 1
            t_label = win_title.strip() if win_title and win_title.strip() else f"{app_name} 主窗口"
            ent["titles_map"][t_label] = ent["titles_map"].get(t_label, 0) + dur_ms

            # Bucket into local hours accurately
            cur = s_ms
            while cur < e_ms:
                dt = datetime.fromtimestamp(cur / 1000.0)
                hr = dt.hour
                next_hr_dt = dt.replace(minute=0, second=0, microsecond=0)
                next_hr_ms = int(next_hr_dt.timestamp() * 1000) + 3600_000
                chunk_end = min(e_ms, next_hr_ms)
                chunk_dur = max(0, chunk_end - cur)
                if 0 <= hr < 24:
                    hourly_ms[hr] += chunk_dur
                    ent["hourly_ms"][hr] += chunk_dur
                cur = chunk_end if chunk_end > cur else e_ms

            if dur_ms >= 3000:
                timeline.append(
                    {
                        "app_id": exe,
                        "exe": exe,
                        "app_name": app_name,
                        "win_title": win_title,
                        "start_ms": s_ms,
                        "end_ms": e_ms,
                        "duration_ms": dur_ms,
                    }
                )

        apps_out: List[Dict[str, Any]] = []
        for ent in sorted(by_exe.values(), key=lambda x: x["duration_ms"], reverse=True):
            titles_sorted = sorted(ent["titles_map"].items(), key=lambda kv: kv[1], reverse=True)[:10]
            apps_out.append(
                {
                    "exe": ent["exe"],
                    "app_id": ent["exe"],
                    "app_name": ent["app_name"],
                    "duration_ms": ent["duration_ms"],
                    "sessions_count": ent["sessions_count"],
                    "titles": [{"title": k, "duration_ms": v} for k, v in titles_sorted],
                    "hourly_mins": [round(ms / 60000.0, 1) for ms in ent["hourly_ms"]],
                }
            )

        total_ms = sum(a["duration_ms"] for a in apps_out)
        return {
            "date": local_date,
            "total_ms": total_ms,
            "switches": len(all_rows),
            "hourly_mins": [round(ms / 60000.0, 1) for ms in hourly_ms],
            "apps": apps_out,
            "timeline": timeline,
        }

    def get_recent_trends(
        self,
        days: int = 7,
        live_app: Optional[Tuple[str, str, str, str]] = None,
        live_start_ms: int = 0,
        now_ms: int = 0,
    ) -> List[Dict[str, Any]]:
        today_dt = datetime.now()
        dates = [(today_dt - timedelta(days=i)).strftime("%Y-%m-%d") for i in range(days - 1, -1, -1)]
        conn = sqlite3.connect(str(self.db_path))
        try:
            q = ",".join("?" for _ in dates)
            rows = conn.execute(
                f"""SELECT local_date, app_name, SUM(duration_ms), COUNT(*)
                    FROM local_pc_sessions
                    WHERE local_date IN ({q})
                    GROUP BY local_date, app_name""",
                dates,
            ).fetchall()
        finally:
            conn.close()

        by_day: Dict[str, Dict[str, Any]] = {
            d: {"date": d, "total_ms": 0, "switches": 0, "top_app": "", "top_ms": 0} for d in dates
        }
        for d_str, app_name, dur_sum, cnt in rows:
            ent = by_day[d_str]
            d_ms = int(dur_sum or 0)
            ent["total_ms"] += d_ms
            ent["switches"] += int(cnt or 0)
            if d_ms > ent["top_ms"]:
                ent["top_ms"] = d_ms
                ent["top_app"] = app_name or ""

        today_str = today_dt.strftime("%Y-%m-%d")
        if today_str in by_day and live_app and live_start_ms > 0 and now_ms > live_start_ms:
            live_dur = now_ms - live_start_ms
            by_day[today_str]["total_ms"] += live_dur
            by_day[today_str]["switches"] += 1
            if not by_day[today_str]["top_app"]:
                by_day[today_str]["top_app"] = live_app[1]

        return [by_day[d] for d in dates]

    def vacuum(self) -> None:
        conn = sqlite3.connect(str(self.db_path))
        try:
            conn.execute("VACUUM;")
        finally:
            conn.close()


def get_exe_launch_cmd(minimized: bool = True) -> str:
    if getattr(sys, "frozen", False):
        exe_path = Path(sys.executable).resolve()
        return f'"{exe_path}" --minimized' if minimized else f'"{exe_path}"'
    pyw = Path(sys.executable).with_name("pythonw.exe")
    runner = pyw if pyw.is_file() else Path(sys.executable)
    script = Path(__file__).resolve()
    return f'"{runner}" "{script}" --minimized' if minimized else f'"{runner}" "{script}"'


def is_autostart_enabled() -> bool:
    if os.name != "nt":
        return False
    try:
        with winreg.OpenKey(winreg.HKEY_CURRENT_USER, RUN_REG_KEY, 0, winreg.KEY_READ) as k:
            val, _ = winreg.QueryValueEx(k, RUN_REG_VAL)
            return bool(val)
    except Exception:
        return False


def set_autostart(enabled: bool) -> None:
    if os.name != "nt":
        return
    old_vbs = (
        Path(os.environ.get("APPDATA", ""))
        / "Microsoft"
        / "Windows"
        / "Start Menu"
        / "Programs"
        / "Startup"
        / "KnowMeCollector.vbs"
    )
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


def register_url_protocol() -> None:
    """Ensure HKCU\\Software\\Classes\\knowme URL protocol points to current executable."""
    if os.name != "nt":
        return
    try:
        cmd = f'{get_exe_launch_cmd(minimized=False)} "%1"'
        with winreg.CreateKey(winreg.HKEY_CURRENT_USER, PROTOCOL_KEY) as k:
            winreg.SetValueEx(k, "", 0, winreg.REG_SZ, "URL:KnowMe Lifelog Protocol")
            winreg.SetValueEx(k, "URL Protocol", 0, winreg.REG_SZ, "")
        with winreg.CreateKey(winreg.HKEY_CURRENT_USER, PROTOCOL_KEY + r"\DefaultIcon") as k:
            exe_p = Path(sys.executable).resolve() if getattr(sys, "frozen", False) else (get_resource_dir() / "assets" / "app_icon.ico")
            winreg.SetValueEx(k, "", 0, winreg.REG_SZ, f'"{exe_p}",0')
        with winreg.CreateKey(winreg.HKEY_CURRENT_USER, PROTOCOL_KEY + r"\shell\open\command") as k:
            winreg.SetValueEx(k, "", 0, winreg.REG_SZ, cmd)
    except Exception:
        pass


# ── Win32 Native DWM & System Tray Helpers ─────────────────────────────────────

WM_USER = 0x0400
WM_TRAYICON = WM_USER + 20
WM_COMMAND = 0x0111
WM_DESTROY = 0x0002
WM_LBUTTONUP = 0x0202
WM_LBUTTONDBLCLK = 0x0203
WM_RBUTTONUP = 0x0205
WM_NCLBUTTONDOWN = 0x00A1

NIM_ADD = 0x00000000
NIM_MODIFY = 0x00000001
NIM_DELETE = 0x00000002
NIF_MESSAGE = 0x00000001
NIF_ICON = 0x00000002
NIF_TIP = 0x00000004

TPM_LEFTALIGN = 0x0000
TPM_BOTTOMALIGN = 0x0020
TPM_RETURNCMD = 0x0100
TPM_RIGHTBUTTON = 0x0002
MF_STRING = 0x00000000
MF_SEPARATOR = 0x00000800
MF_CHECKED = 0x00000008

HTCAPTION = 2
HT_EDGE_MAP = {
    "left": 10,
    "right": 11,
    "top": 12,
    "topleft": 13,
    "topright": 14,
    "bottom": 15,
    "bottomleft": 16,
    "bottomright": 17,
}

WNDPROC = ctypes.WINFUNCTYPE(ctypes.c_ssize_t, wt.HWND, wt.UINT, wt.WPARAM, wt.LPARAM)


class WNDCLASSW(ctypes.Structure):
    _fields_ = [
        ("style", wt.UINT),
        ("lpfnWndProc", WNDPROC),
        ("cbClsExtra", ctypes.c_int),
        ("cbWndExtra", ctypes.c_int),
        ("hInstance", wt.HINSTANCE),
        ("hIcon", wt.HICON),
        ("hCursor", wt.HANDLE),
        ("hbrBackground", wt.HBRUSH),
        ("lpszMenuName", wt.LPCWSTR),
        ("lpszClassName", wt.LPCWSTR),
    ]


class NOTIFYICONDATAW(ctypes.Structure):
    _fields_ = [
        ("cbSize", wt.DWORD),
        ("hWnd", wt.HWND),
        ("uID", wt.UINT),
        ("uFlags", wt.UINT),
        ("uCallbackMessage", wt.UINT),
        ("hIcon", wt.HICON),
        ("szTip", wt.WCHAR * 128),
        ("dwState", wt.DWORD),
        ("dwStateMask", wt.DWORD),
        ("szInfo", wt.WCHAR * 256),
        ("uTimeoutOrVersion", wt.UINT),
        ("szInfoTitle", wt.WCHAR * 64),
        ("dwInfoFlags", wt.DWORD),
    ]


class MONITORINFO(ctypes.Structure):
    _fields_ = [
        ("cbSize", wt.DWORD),
        ("rcMonitor", wt.RECT),
        ("rcWork", wt.RECT),
        ("dwFlags", wt.DWORD),
    ]


_GUI_U32 = ctypes.WinDLL("user32", use_last_error=True) if os.name == "nt" else None
_GUI_K32 = ctypes.WinDLL("kernel32", use_last_error=True) if os.name == "nt" else None


def _configure_gui_win32_types() -> None:
    if os.name != "nt":
        return
    u32 = _GUI_U32
    u32.FindWindowW.argtypes = [wt.LPCWSTR, wt.LPCWSTR]
    u32.FindWindowW.restype = wt.HWND
    u32.GetWindowLongW.argtypes = [wt.HWND, ctypes.c_int]
    u32.GetWindowLongW.restype = wt.LONG
    u32.SetWindowLongW.argtypes = [wt.HWND, ctypes.c_int, wt.LONG]
    u32.SetWindowLongW.restype = wt.LONG
    u32.LoadImageW.argtypes = [wt.HINSTANCE, wt.LPCWSTR, wt.UINT, ctypes.c_int, ctypes.c_int, wt.UINT]
    u32.LoadImageW.restype = wt.HANDLE
    u32.LoadIconW.argtypes = [wt.HINSTANCE, wt.LPCWSTR]
    u32.LoadIconW.restype = wt.HICON
    u32.CreatePopupMenu.argtypes = []
    u32.CreatePopupMenu.restype = wt.HMENU
    u32.AppendMenuW.argtypes = [wt.HMENU, wt.UINT, ctypes.c_size_t, wt.LPCWSTR]
    u32.AppendMenuW.restype = wt.BOOL
    u32.TrackPopupMenu.argtypes = [wt.HMENU, wt.UINT, ctypes.c_int, ctypes.c_int, ctypes.c_int, wt.HWND, ctypes.c_void_p]
    u32.TrackPopupMenu.restype = wt.BOOL
    u32.DestroyMenu.argtypes = [wt.HMENU]
    u32.DestroyMenu.restype = wt.BOOL
    u32.SetForegroundWindow.argtypes = [wt.HWND]
    u32.SetForegroundWindow.restype = wt.BOOL
    u32.GetForegroundWindow.argtypes = []
    u32.GetForegroundWindow.restype = wt.HWND
    u32.ShowWindow.argtypes = [wt.HWND, ctypes.c_int]
    u32.ShowWindow.restype = wt.BOOL
    u32.PostMessageW.argtypes = [wt.HWND, wt.UINT, wt.WPARAM, wt.LPARAM]
    u32.PostMessageW.restype = wt.BOOL
    u32.SendMessageW.argtypes = [wt.HWND, wt.UINT, wt.WPARAM, wt.LPARAM]
    u32.SendMessageW.restype = ctypes.c_ssize_t
    u32.CreateWindowExW.argtypes = [
        wt.DWORD, wt.LPCWSTR, wt.LPCWSTR, wt.DWORD,
        ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int,
        wt.HWND, wt.HMENU, wt.HINSTANCE, wt.LPVOID,
    ]
    u32.CreateWindowExW.restype = wt.HWND
    u32.MonitorFromPoint.argtypes = [wt.POINT, wt.DWORD]
    u32.MonitorFromPoint.restype = wt.HMONITOR
    u32.GetMonitorInfoW.argtypes = [wt.HMONITOR, ctypes.POINTER(MONITORINFO)]
    u32.GetMonitorInfoW.restype = wt.BOOL
    u32.SetWindowPos.argtypes = [wt.HWND, wt.HWND, ctypes.c_int, ctypes.c_int, ctypes.c_int, ctypes.c_int, wt.UINT]
    u32.SetWindowPos.restype = wt.BOOL
    u32.GetWindowRect.argtypes = [wt.HWND, ctypes.POINTER(wt.RECT)]
    u32.GetWindowRect.restype = wt.BOOL
    u32.GetCursorPos.argtypes = [ctypes.POINTER(wt.POINT)]
    u32.GetCursorPos.restype = wt.BOOL
    u32.GetAsyncKeyState.argtypes = [ctypes.c_int]
    u32.GetAsyncKeyState.restype = ctypes.c_short
    u32.IsZoomed.argtypes = [wt.HWND]
    u32.IsZoomed.restype = wt.BOOL
    u32.SystemParametersInfoW.argtypes = [wt.UINT, wt.UINT, ctypes.c_void_p, wt.UINT]
    u32.SystemParametersInfoW.restype = wt.BOOL

    k32 = _GUI_K32
    k32.CreateMutexW.argtypes = [ctypes.c_void_p, wt.BOOL, wt.LPCWSTR]
    k32.CreateMutexW.restype = wt.HANDLE
    k32.CreateEventW.argtypes = [ctypes.c_void_p, wt.BOOL, wt.BOOL, wt.LPCWSTR]
    k32.CreateEventW.restype = wt.HANDLE
    k32.OpenEventW.argtypes = [wt.DWORD, wt.BOOL, wt.LPCWSTR]
    k32.OpenEventW.restype = wt.HANDLE
    k32.SetEvent.argtypes = [wt.HANDLE]
    k32.SetEvent.restype = wt.BOOL
    k32.WaitForSingleObject.argtypes = [wt.HANDLE, wt.DWORD]
    k32.WaitForSingleObject.restype = wt.DWORD
    k32.CloseHandle.argtypes = [wt.HANDLE]
    k32.CloseHandle.restype = wt.BOOL


_configure_gui_win32_types()


def apply_win11_frameless_chrome(title: str, is_tool_window: bool = False) -> Optional[int]:
    if os.name != "nt":
        return None
    u32 = _GUI_U32
    hwnd = u32.FindWindowW(None, title)
    if not hwnd:
        return None
    try:
        dwm = ctypes.windll.dwmapi
        # DWMWCP_ROUND = 2 (Windows 11 hardware rounded corners + shadow)
        corner_pref = ctypes.c_int(2)
        dwm.DwmSetWindowAttribute(hwnd, 33, ctypes.byref(corner_pref), ctypes.sizeof(corner_pref))
        dark_mode = ctypes.c_int(1)
        dwm.DwmSetWindowAttribute(hwnd, 20, ctypes.byref(dark_mode), ctypes.sizeof(dark_mode))
    except Exception:
        pass

    if is_tool_window:
        GWL_EXSTYLE = -20
        WS_EX_TOOLWINDOW = 0x00000080
        WS_EX_APPWINDOW = 0x00040000
        ex = u32.GetWindowLongW(hwnd, GWL_EXSTYLE)
        u32.SetWindowLongW(hwnd, GWL_EXSTYLE, (ex | WS_EX_TOOLWINDOW) & ~WS_EX_APPWINDOW)
    return int(hwnd)


class Win32TrayController:
    """Native Win32 System Tray supporting distinct Single-Click (Mini HUD), Double-Click (Main), and Right-Click."""

    def __init__(
        self,
        ico_normal_path: Path,
        ico_paused_path: Path,
        on_single_click: Callable[[int, int], None],
        on_double_click: Callable[[], None],
        on_sync: Callable[[], None],
        on_toggle_pause: Callable[[], None],
        on_erase_15m: Callable[[], None],
        on_quit: Callable[[], None],
        is_paused_fn: Callable[[], bool],
    ):
        self.ico_normal_path = ico_normal_path
        self.ico_paused_path = ico_paused_path
        self.on_single_click = on_single_click
        self.on_double_click = on_double_click
        self.on_sync = on_sync
        self.on_toggle_pause = on_toggle_pause
        self.on_erase_15m = on_erase_15m
        self.on_quit = on_quit
        self.is_paused_fn = is_paused_fn

        self.hwnd: Optional[int] = None
        self._hicon_normal: int = 0
        self._hicon_paused: int = 0
        self._single_timer: Optional[threading.Timer] = None
        self._wndproc_ref: Optional[Any] = None

    def _load_hicon(self, path: Path) -> int:
        u32 = _GUI_U32
        LR_LOADFROMFILE = 0x0010
        IMAGE_ICON = 1
        h = u32.LoadImageW(None, str(path), IMAGE_ICON, 32, 32, LR_LOADFROMFILE)
        if not h:
            h = u32.LoadIconW(None, ctypes.cast(32512, wt.LPCWSTR))
        return int(h)

    def start(self) -> None:
        if os.name != "nt":
            return
        threading.Thread(target=self._run_loop, daemon=True).start()

    def refresh_state(self, tip: str = "KnowMe 知我 · 数字生命舱") -> None:
        if not self.hwnd or os.name != "nt":
            return
        nid = NOTIFYICONDATAW()
        nid.cbSize = ctypes.sizeof(NOTIFYICONDATAW)
        nid.hWnd = self.hwnd
        nid.uID = 1
        nid.uFlags = NIF_ICON | NIF_TIP
        nid.hIcon = self._hicon_paused if self.is_paused_fn() else self._hicon_normal
        nid.szTip = tip[:120]
        ctypes.windll.shell32.Shell_NotifyIconW(NIM_MODIFY, ctypes.byref(nid))

    def stop(self) -> None:
        if self.hwnd and os.name == "nt":
            nid = NOTIFYICONDATAW()
            nid.cbSize = ctypes.sizeof(NOTIFYICONDATAW)
            nid.hWnd = self.hwnd
            nid.uID = 1
            ctypes.windll.shell32.Shell_NotifyIconW(NIM_DELETE, ctypes.byref(nid))
            _GUI_U32.PostMessageW(self.hwnd, WM_DESTROY, 0, 0)
            self.hwnd = None

    def _show_context_menu(self) -> None:
        u32 = _GUI_U32
        menu = u32.CreatePopupMenu()
        paused = self.is_paused_fn()
        auto_on = is_autostart_enabled()

        u32.AppendMenuW(menu, MF_STRING, 1001, "打开 KnowMe 数字生命舱")
        u32.AppendMenuW(menu, MF_STRING, 1002, "弹出右下角迷你悬浮卡")
        u32.AppendMenuW(menu, MF_SEPARATOR, 0, None)
        u32.AppendMenuW(menu, MF_STRING, 1003, "立即同步数据与日志")
        u32.AppendMenuW(menu, MF_STRING, 1004, "▶ 立即恢复专注记录" if paused else "⏸ 暂停记录 30 分钟")
        u32.AppendMenuW(menu, MF_STRING, 1005, "抹除最近 15 分钟本机记录")
        u32.AppendMenuW(menu, MF_SEPARATOR, 0, None)
        u32.AppendMenuW(menu, MF_STRING | (MF_CHECKED if auto_on else 0), 1006, "开机自动静默驻留托盘")
        u32.AppendMenuW(menu, MF_SEPARATOR, 0, None)
        u32.AppendMenuW(menu, MF_STRING, 1009, "彻底退出 KnowMe")

        pt = wt.POINT()
        u32.GetCursorPos(ctypes.byref(pt))
        u32.SetForegroundWindow(self.hwnd)
        cmd = u32.TrackPopupMenu(
            menu,
            TPM_LEFTALIGN | TPM_BOTTOMALIGN | TPM_RETURNCMD | TPM_RIGHTBUTTON,
            pt.x,
            pt.y,
            0,
            self.hwnd,
            None,
        )
        u32.DestroyMenu(menu)

        if cmd == 1001:
            self.on_double_click()
        elif cmd == 1002:
            self.on_single_click(pt.x, pt.y)
        elif cmd == 1003:
            self.on_sync()
        elif cmd == 1004:
            self.on_toggle_pause()
        elif cmd == 1005:
            self.on_erase_15m()
        elif cmd == 1006:
            try:
                set_autostart(not auto_on)
            except Exception:
                pass
        elif cmd == 1009:
            self.on_quit()

    def _run_loop(self) -> None:
        u32 = _GUI_U32
        k32 = _GUI_K32
        sh32 = ctypes.windll.shell32

        u32.DefWindowProcW.argtypes = [wt.HWND, wt.UINT, wt.WPARAM, wt.LPARAM]
        u32.DefWindowProcW.restype = ctypes.c_ssize_t

        def _wndproc(hwnd: int, msg: int, wparam: int, lparam: int) -> int:
            if msg == WM_TRAYICON:
                ev = lparam & 0xFFFF
                if ev == WM_LBUTTONUP:
                    pt = wt.POINT()
                    u32.GetCursorPos(ctypes.byref(pt))
                    cx, cy = int(pt.x), int(pt.y)
                    if self._single_timer:
                        self._single_timer.cancel()
                    self._single_timer = threading.Timer(0.20, lambda: self.on_single_click(cx, cy))
                    self._single_timer.daemon = True
                    self._single_timer.start()
                    return 0
                elif ev == WM_LBUTTONDBLCLK:
                    if self._single_timer:
                        self._single_timer.cancel()
                        self._single_timer = None
                    self.on_double_click()
                    return 0
                elif ev == WM_RBUTTONUP:
                    self._show_context_menu()
                    return 0
            elif msg == WM_DESTROY:
                u32.PostQuitMessage(0)
                return 0
            return u32.DefWindowProcW(hwnd, msg, wparam, lparam)

        self._wndproc_ref = WNDPROC(_wndproc)
        hinst = k32.GetModuleHandleW(None)
        cls_name = f"KnowMeTrayWnd_{os.getpid()}"

        wc = WNDCLASSW()
        wc.lpfnWndProc = self._wndproc_ref
        wc.hInstance = hinst
        wc.lpszClassName = cls_name
        u32.RegisterClassW(ctypes.byref(wc))

        hwnd = u32.CreateWindowExW(0, cls_name, "KnowMeTrayHost", 0, 0, 0, 0, 0, 0, 0, hinst, None)
        self.hwnd = int(hwnd)

        self._hicon_normal = self._load_hicon(self.ico_normal_path)
        self._hicon_paused = self._load_hicon(self.ico_paused_path)

        nid = NOTIFYICONDATAW()
        nid.cbSize = ctypes.sizeof(NOTIFYICONDATAW)
        nid.hWnd = hwnd
        nid.uID = 1
        nid.uFlags = NIF_MESSAGE | NIF_ICON | NIF_TIP
        nid.uCallbackMessage = WM_TRAYICON
        nid.hIcon = self._hicon_normal
        nid.szTip = "KnowMe 知我 · 单击查看状态卡 / 双击打开主舱"
        sh32.Shell_NotifyIconW(NIM_ADD, ctypes.byref(nid))

        msg = wt.MSG()
        while u32.GetMessageW(ctypes.byref(msg), 0, 0, 0) != 0:
            u32.TranslateMessage(ctypes.byref(msg))
            u32.DispatchMessageW(ctypes.byref(msg))


# ── JS <-> Python Window Control Bridge ────────────────────────────────────────


class WindowJsBridge:
    def __init__(self, app: "KnowMeDesktopApp"):
        self._app = app

    def win_begin_drag(self) -> None:
        self._app.start_hardware_drag()

    def win_begin_resize(self, edge: str) -> None:
        self._app.start_hardware_resize(str(edge or ""))

    def win_minimize(self) -> None:
        self._app.minimize_main()

    def win_toggle_maximize(self) -> bool:
        return self._app.toggle_maximize_main()

    def win_hide_to_tray(self) -> None:
        self._app.hide_main_to_tray()

    def pick_folder(self, initial_dir: str = "") -> str:
        return self._app.pick_folder_dialog(initial_dir)

    def hud_close(self) -> None:
        self._app.hide_hud()

    def hud_open_main(self, tab: str = "overview") -> None:
        self._app.hide_hud()
        if tab:
            self._app.enqueue_ui_nav({"tab": tab})
        self._app.show_main_window()


# ── Main Desktop Application Orchestrator ──────────────────────────────────────


class KnowMeDesktopApp:
    def __init__(self, start_minimized: bool = False, initial_uri: str = ""):
        self.log = _setup_logging()
        BOOTSTRAP_DIR.mkdir(parents=True, exist_ok=True)
        self.data_dir = resolve_data_dir()
        self.data_dir.mkdir(parents=True, exist_ok=True)
        self._init_data_paths(self.data_dir)
        register_url_protocol()

        self.res_dir = get_resource_dir()
        self.ui_dir = self.res_dir / "desktop_ui"
        self.cfg = self._load_cfg()
        self.queue = LocalEventQueue(self.queue_db_path)
        self.stats_db = LocalStatsDB(self.queue_db_path)

        self.running = True
        self.start_minimized = start_minimized
        self.paused_until_s = 0.0
        self.cur_app: Optional[Tuple[str, str, str, str]] = None
        self.cur_start_ms: int = 0
        self.idle_s: float = 0.0
        self.is_locked: bool = False
        self.last_sync_ok_str: str = "等待同步"
        self.state_code: str = "active"
        self.state_label: str = "正在监听前台焦点"

        # Zero-lag in-memory snapshot updated on background worker thread
        self._ram_today_date: str = ""
        self._ram_today_base_ms: int = 0
        self._ram_today_switches: int = 0
        self._ram_top_apps: List[Dict[str, Any]] = []
        self._ram_queue_depth: int = 0
        self._refresh_ram_snapshot()

        self._nav_lock = threading.Lock()
        self._pending_nav: Optional[Dict[str, Any]] = None
        if initial_uri:
            self._parse_and_queue_uri(initial_uri)

        self.main_win: Optional[webview.Window] = None
        self.hud_win: Optional[webview.Window] = None
        self.main_hwnd: Optional[int] = None
        self.hud_hwnd: Optional[int] = None
        self._is_maximized = False
        self._drag_busy = False
        self._centered_once = False
        self._hud_visible = False
        self._hud_opened_at = 0.0

        self._ico_normal = self.data_dir / "tray_normal.ico"
        self._ico_paused = self.data_dir / "tray_paused.ico"
        self._prepare_tray_icos()

        self.http_port = self._start_local_http_bridge()
        self.tray = Win32TrayController(
            ico_normal_path=self._ico_normal,
            ico_paused_path=self._ico_paused,
            on_single_click=self.toggle_hud_at,
            on_double_click=self.show_main_window,
            on_sync=self.manual_sync_now,
            on_toggle_pause=lambda: self.set_pause_minutes(0 if self.is_paused() else 30),
            on_erase_15m=lambda: self.erase_recent_minutes(15),
            on_quit=self.quit_app,
            is_paused_fn=self.is_paused,
        )

    def _init_data_paths(self, target_dir: Path) -> None:
        self.data_dir = target_dir
        self.data_dir.mkdir(parents=True, exist_ok=True)
        self.cfg_path = self.data_dir / "desktop_config.json"
        self.queue_db_path = self.data_dir / "pc_queue.db"
        self.icon_cache_dir = self.data_dir / "icon_cache"
        self.icon_cache_dir.mkdir(parents=True, exist_ok=True)
        # Seamless auto-inherit if installer set a new DataDir while old config existed in BOOTSTRAP_DIR
        if self.data_dir.resolve() != BOOTSTRAP_DIR.resolve():
            old_cfg = BOOTSTRAP_DIR / "desktop_config.json"
            old_db = BOOTSTRAP_DIR / "pc_queue.db"
            if not self.cfg_path.is_file() and old_cfg.is_file():
                try:
                    shutil.copy2(old_cfg, self.cfg_path)
                except Exception:
                    pass
            if not self.queue_db_path.is_file() and old_db.is_file():
                try:
                    src_c = sqlite3.connect(str(old_db))
                    dst_c = sqlite3.connect(str(self.queue_db_path))
                    src_c.backup(dst_c)
                    dst_c.close()
                    src_c.close()
                except Exception:
                    pass

    def _refresh_ram_snapshot(self) -> None:
        try:
            today = datetime.now().strftime("%Y-%m-%d")
            dd = self.stats_db.get_day_deep_dive(today, None, 0, 0)
            self._ram_today_date = today
            self._ram_today_base_ms = int(dd["total_ms"])
            self._ram_today_switches = int(dd["switches"])
            self._ram_top_apps = dd["apps"][:5]
            self._ram_queue_depth = self.queue.count()
        except Exception:
            pass

    def _prepare_tray_icos(self) -> None:
        src_ico = self.res_dir / "assets" / "app_icon.ico"
        if src_ico.is_file():
            try:
                shutil.copy2(src_ico, self._ico_normal)
            except Exception:
                create_knowme_icon_image(64, False).save(self._ico_normal, format="ICO", sizes=[(16, 16), (32, 32), (64, 64)])
        else:
            create_knowme_icon_image(64, False).save(self._ico_normal, format="ICO", sizes=[(16, 16), (32, 32), (64, 64)])
        create_knowme_icon_image(64, True).save(self._ico_paused, format="ICO", sizes=[(16, 16), (32, 32), (64, 64)])

    def _load_cfg(self) -> Dict[str, Any]:
        defaults = {
            "write_url": "https://your-knowme-host.ts.net",
            "fallback_write_url": "",
            "device_token": "",
            "private_url": "http://127.0.0.1:8091",
            "private_token": "",
            "journal_dir": "",
            "theme": "dark",
            "daily_goal_hours": 6.0,
            "blacklist_exes": [],
            "blacklist_keywords": [],
            "selected_icon": "01-xiaohei-timekeeper",
        }
        if self.cfg_path.is_file():
            try:
                loaded = json.loads(self.cfg_path.read_text(encoding="utf-8"))
                defaults.update(loaded)
                return defaults
            except Exception:
                pass
        self.cfg_path.write_text(json.dumps(defaults, ensure_ascii=False, indent=2), encoding="utf-8")
        return defaults

    def _save_cfg(self) -> None:
        self.cfg_path.write_text(json.dumps(self.cfg, ensure_ascii=False, indent=2), encoding="utf-8")

    def get_storage_info(self) -> Dict[str, Any]:
        db_bytes = 0
        for suffix in ("", "-wal", "-shm"):
            f = Path(str(self.queue_db_path) + suffix)
            if f.is_file():
                db_bytes += f.stat().st_size
        icon_bytes = 0
        icon_count = 0
        if self.icon_cache_dir.is_dir():
            for p in self.icon_cache_dir.glob("*"):
                if p.is_file():
                    icon_bytes += p.stat().st_size
                    icon_count += 1
        log_bytes = 0
        for lp in self.data_dir.glob("*.log"):
            if lp.is_file():
                log_bytes += lp.stat().st_size
        free_gb = 0.0
        try:
            usage = shutil.disk_usage(str(self.data_dir))
            free_gb = round(usage.free / (1024 ** 3), 2)
        except Exception:
            pass
        return {
            "ok": True,
            "data_dir": str(self.data_dir),
            "default_dir": str(BOOTSTRAP_DIR),
            "db_bytes": db_bytes,
            "icon_cache_bytes": icon_bytes,
            "icon_count": icon_count,
            "log_bytes": log_bytes,
            "total_bytes": db_bytes + icon_bytes + log_bytes,
            "disk_free_gb": free_gb,
        }

    def clean_local_cache(self) -> Dict[str, Any]:
        before = self.get_storage_info()["total_bytes"]
        if self.icon_cache_dir.is_dir():
            for p in self.icon_cache_dir.glob("*.png"):
                try:
                    p.unlink()
                except Exception:
                    pass
        for lp in self.data_dir.glob("*.log"):
            try:
                lp.write_text("", encoding="utf-8")
            except Exception:
                pass
        try:
            self.stats_db.vacuum()
        except Exception:
            pass
        after = self.get_storage_info()["total_bytes"]
        return {"ok": True, "freed_bytes": max(0, before - after), **self.get_storage_info()}

    def migrate_storage_dir(self, new_dir_str: str) -> Dict[str, Any]:
        target = Path(new_dir_str.strip()).resolve()
        old_dir = self.data_dir.resolve()
        if target == old_dir:
            return {"ok": True, "data_dir": str(target), "unchanged": True}
        target.mkdir(parents=True, exist_ok=True)
        now_ms = int(time.time() * 1000)
        self._checkpoint_current_session(now_ms)

        # Online SQLite backup to target directory
        new_db = target / "pc_queue.db"
        if self.queue_db_path.is_file():
            src_c = sqlite3.connect(str(self.queue_db_path))
            dst_c = sqlite3.connect(str(new_db))
            try:
                src_c.backup(dst_c)
            finally:
                dst_c.close()
                src_c.close()

        new_cfg = target / "desktop_config.json"
        self.cfg_path.write_text(json.dumps(self.cfg, ensure_ascii=False, indent=2), encoding="utf-8")
        shutil.copy2(self.cfg_path, new_cfg)

        old_journals = old_dir / "journals"
        if old_journals.is_dir():
            dst_journals = target / "journals"
            dst_journals.mkdir(parents=True, exist_ok=True)
            for md in old_journals.glob("*.md"):
                if not (dst_journals / md.name).exists():
                    shutil.copy2(md, dst_journals / md.name)

        save_custom_data_dir_pointer(target)
        self._init_data_paths(target)
        self.queue = LocalEventQueue(self.queue_db_path)
        self.stats_db = LocalStatsDB(self.queue_db_path)
        self._ico_normal = self.data_dir / "tray_normal.ico"
        self._ico_paused = self.data_dir / "tray_paused.ico"
        self._prepare_tray_icos()
        self._refresh_ram_snapshot()
        return {"ok": True, "data_dir": str(target)}

    def pick_folder_dialog(self, initial_dir: str = "") -> str:
        start_dir = initial_dir.strip() if (initial_dir and os.path.isdir(initial_dir.strip())) else str(self.data_dir)
        if os.name == "nt":
            try:
                BFFCALLBACK = ctypes.WINFUNCTYPE(ctypes.c_int, wt.HWND, wt.UINT, wt.LPARAM, wt.LPARAM)

                class BROWSEINFOW(ctypes.Structure):
                    _fields_ = [
                        ("hwndOwner", wt.HWND),
                        ("pidlRoot", ctypes.c_void_p),
                        ("pszDisplayName", wt.LPWSTR),
                        ("lpszTitle", wt.LPCWSTR),
                        ("ulFlags", wt.UINT),
                        ("lpfn", BFFCALLBACK),
                        ("lParam", wt.LPARAM),
                        ("iImage", ctypes.c_int),
                    ]

                ole32 = ctypes.WinDLL("ole32")
                ole32.CoInitializeEx.argtypes = [ctypes.c_void_p, wt.DWORD]
                ole32.CoInitializeEx.restype = ctypes.c_long
                ole32.CoTaskMemFree.argtypes = [ctypes.c_void_p]
                ole32.CoTaskMemFree.restype = None

                sh32 = ctypes.WinDLL("shell32")
                sh32.SHBrowseForFolderW.argtypes = [ctypes.POINTER(BROWSEINFOW)]
                sh32.SHBrowseForFolderW.restype = ctypes.c_void_p
                sh32.SHGetPathFromIDListW.argtypes = [ctypes.c_void_p, wt.LPWSTR]
                sh32.SHGetPathFromIDListW.restype = wt.BOOL

                ole32.CoInitializeEx(None, 0x2)  # COINIT_APARTMENTTHREADED
                init_buf = ctypes.create_unicode_buffer(start_dir)

                def _bff_cb(hwnd: int, umsg: int, _lp: int, _data: int) -> int:
                    if umsg == 1:  # BFFM_INITIALIZED
                        _GUI_U32.SendMessageW(wt.HWND(hwnd), 0x0400 + 103, 1, ctypes.addressof(init_buf))
                    return 0

                cb_ref = BFFCALLBACK(_bff_cb)
                disp_buf = ctypes.create_unicode_buffer(260)
                self._ensure_hwnds()
                bi = BROWSEINFOW()
                bi.hwndOwner = wt.HWND(self.main_hwnd or 0)
                bi.pidlRoot = None
                bi.pszDisplayName = ctypes.cast(disp_buf, wt.LPWSTR)
                bi.lpszTitle = "选择 KnowMe 本地缓存与数据存储文件夹"
                bi.ulFlags = 0x0001 | 0x0040  # BIF_RETURNONLYFSDIRS | BIF_NEWDIALOGSTYLE
                bi.lpfn = cb_ref
                bi.lParam = 0
                bi.iImage = 0

                pidl = sh32.SHBrowseForFolderW(ctypes.byref(bi))
                if pidl:
                    out_buf = ctypes.create_unicode_buffer(520)
                    ok = sh32.SHGetPathFromIDListW(pidl, ctypes.cast(out_buf, wt.LPWSTR))
                    ole32.CoTaskMemFree(pidl)
                    if ok and out_buf.value:
                        return str(out_buf.value)
                return ""
            except Exception:
                pass

        if self.main_win:
            try:
                res = self.main_win.create_file_dialog(webview.FOLDER_DIALOG, directory=start_dir)
                if res and len(res) > 0:
                    return str(res[0])
            except Exception:
                pass
        return ""

    def enqueue_ui_nav(self, nav: Dict[str, Any]) -> None:
        with self._nav_lock:
            self._pending_nav = nav

    def pop_ui_nav(self) -> Optional[Dict[str, Any]]:
        with self._nav_lock:
            nav = self._pending_nav
            self._pending_nav = None
            return nav

    def _parse_and_queue_uri(self, uri: str) -> None:
        raw = uri.strip().strip('"')
        if not raw.lower().startswith("knowme://"):
            return
        body = raw[len("knowme://") :].strip("/")
        parts = [urllib.parse.unquote(p) for p in body.split("/") if p]
        if not parts or parts[0] == "open":
            self.enqueue_ui_nav({"tab": "overview"})
        elif parts[0] == "day" and len(parts) >= 2:
            self.enqueue_ui_nav({"tab": "overview", "date": parts[1]})
        elif parts[0] == "tab" and len(parts) >= 2:
            self.enqueue_ui_nav({"tab": parts[1]})
        elif parts[0] == "sync":
            self.manual_sync_now()
            self.enqueue_ui_nav({"tab": "overview", "toast": "已触发全端立即同步"})

    def is_paused(self) -> bool:
        return time.time() < self.paused_until_s

    def set_pause_minutes(self, minutes: int) -> None:
        now_ms = int(time.time() * 1000)
        if minutes <= 0:
            self.paused_until_s = 0.0
        else:
            self._close_session(now_ms)
            self.paused_until_s = time.time() + minutes * 60.0
        self.tray.refresh_state(
            "KnowMe 知我 · 已暂停记录" if self.is_paused() else "KnowMe 知我 · 正在记录电脑专注"
        )

    def erase_recent_minutes(self, minutes: int) -> Dict[str, int]:
        now_ms = int(time.time() * 1000)
        cutoff_ms = now_ms - max(1, minutes) * 60_000
        if self.cur_app is not None:
            if self.cur_start_ms >= cutoff_ms:
                self.cur_app = None
                self.cur_start_ms = 0
            else:
                # Close part before cutoff and drop after cutoff
                exe_n, fr_n, title_n, _fp = self.cur_app
                if cutoff_ms - self.cur_start_ms >= 1500:
                    ev_id = f"pc-{self.cur_start_ms}"
                    self.queue.enqueue(
                        ev_id,
                        "pc.focus",
                        self.cur_start_ms,
                        {
                            "exe": exe_n,
                            "app_name": fr_n,
                            "win_title": title_n,
                            "window_title": title_n,
                            "start_ms": self.cur_start_ms,
                            "end_ms": cutoff_ms,
                        },
                    )
                    self.stats_db.record_session(ev_id, exe_n, fr_n, title_n, self.cur_start_ms, cutoff_ms)
                self.cur_app = None
                self.cur_start_ms = 0
        q_del = self.queue.erase_since_ms(cutoff_ms)
        s_del = self.stats_db.erase_since_ms(cutoff_ms)
        self._refresh_ram_snapshot()
        return {"erased_queue": q_del, "erased_local_sessions": s_del}

    def manual_sync_now(self) -> None:
        def _job() -> None:
            now_ms = int(time.time() * 1000)
            self._checkpoint_current_session(now_ms)
            ok = flush_once(self.queue, self.cfg, self.log)
            if ok:
                self.last_sync_ok_str = datetime.now().strftime("%H:%M:%S")
            self._refresh_ram_snapshot()
            sync_local_journal_if_configured(self.cfg, self.log)

        threading.Thread(target=_job, daemon=True).start()

    def apply_candidate_icon(self, slug: str) -> bool:
        """Hot-swap the active app & tray icon among the 5 generated candidate icons."""
        cand_dirs = [
            self.res_dir / "icon_candidates",
            Path(__file__).resolve().parent / "icon_candidates",
        ]
        for cdir in cand_dirs:
            png = cdir / f"{slug}.png"
            ico = cdir / f"{slug}.ico"
            if png.is_file() and ico.is_file():
                assets_dir = self.res_dir / "assets"
                assets_dir.mkdir(parents=True, exist_ok=True)
                try:
                    shutil.copy2(ico, assets_dir / "app_icon.ico")
                    Image.open(png).convert("RGBA").resize((256, 256), Image.Resampling.LANCZOS).save(
                        assets_dir / "app_icon.png", format="PNG"
                    )
                except Exception:
                    pass
                self.cfg["selected_icon"] = slug
                self._save_cfg()
                self._prepare_tray_icos()
                self.tray._hicon_normal = self.tray._load_hicon(self._ico_normal)
                self.tray._hicon_paused = self.tray._load_hicon(self._ico_paused)
                self.tray.refresh_state()
                return True
        return False

    # ── Native Window Management ───────────────────────────────────────────────

    def _ensure_hwnds(self) -> None:
        if not self.main_hwnd:
            self.main_hwnd = apply_win11_frameless_chrome(MAIN_WIN_TITLE, is_tool_window=False)
            if self.main_hwnd and not self._centered_once:
                self._centered_once = True
                self._center_and_clamp_main_window()
        if not self.hud_hwnd:
            self.hud_hwnd = apply_win11_frameless_chrome(HUD_WIN_TITLE, is_tool_window=True)

    def _center_and_clamp_main_window(self) -> None:
        """Center main cockpit cleanly inside monitor work area above taskbar so bottom is never clipped."""
        if os.name != "nt" or not self.main_hwnd:
            return
        u32 = _GUI_U32
        hwnd = wt.HWND(self.main_hwnd)
        wa = wt.RECT()
        rc = wt.RECT()
        if not u32.SystemParametersInfoW(0x0030, 0, ctypes.byref(wa), 0):  # SPI_GETWORKAREA
            return
        if not u32.GetWindowRect(hwnd, ctypes.byref(rc)):
            return
        wa_w = max(800, int(wa.right - wa.left))
        wa_h = max(600, int(wa.bottom - wa.top))
        cur_w = int(rc.right - rc.left)
        cur_h = int(rc.bottom - rc.top)
        margin = 28
        new_w = min(cur_w, wa_w - margin * 2)
        new_h = min(cur_h, wa_h - margin * 2)
        new_x = int(wa.left) + (wa_w - new_w) // 2
        new_y = int(wa.top) + (wa_h - new_h) // 2
        u32.SetWindowPos(hwnd, wt.HWND(0), new_x, new_y, new_w, new_h, 0x0004 | 0x0010)

    def start_hardware_drag(self) -> None:
        """240Hz native Win32 hardware cursor drag loop — immune to WebView2 pointer capture, PyInstaller, & DPI."""
        if os.name != "nt" or self._drag_busy:
            return
        self._ensure_hwnds()
        if not self.main_hwnd:
            return

        def _drag_worker() -> None:
            self._drag_busy = True
            try:
                u32 = _GUI_U32
                hwnd = wt.HWND(self.main_hwnd)
                pt0 = wt.POINT()
                rc0 = wt.RECT()
                if not u32.GetCursorPos(ctypes.byref(pt0)) or not u32.GetWindowRect(hwnd, ctypes.byref(rc0)):
                    return
                cx0, cy0 = int(pt0.x), int(pt0.y)
                wx0, wy0 = int(rc0.left), int(rc0.top)
                zoomed = bool(u32.IsZoomed(hwnd)) or self._is_maximized
                SWP_FLAGS = 0x0001 | 0x0004 | 0x0010  # SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE
                last_x, last_y = wx0, wy0

                while self.running and (u32.GetAsyncKeyState(0x01) & 0x8000):
                    pt = wt.POINT()
                    if u32.GetCursorPos(ctypes.byref(pt)):
                        px, py = int(pt.x), int(pt.y)
                        if zoomed:
                            if abs(px - cx0) > 7 or abs(py - cy0) > 7:
                                max_w = max(1, int(rc0.right - rc0.left))
                                ratio = max(0.1, min(0.9, (px - int(rc0.left)) / max_w))
                                u32.ShowWindow(hwnd, 9)  # SW_RESTORE
                                self._is_maximized = False
                                zoomed = False
                                rc_rest = wt.RECT()
                                u32.GetWindowRect(hwnd, ctypes.byref(rc_rest))
                                rw = int(rc_rest.right - rc_rest.left)
                                wx0 = px - int(rw * ratio)
                                wy0 = max(0, py - 24)
                                cx0, cy0 = px, py
                                u32.SetWindowPos(hwnd, wt.HWND(0), wx0, wy0, 0, 0, SWP_FLAGS)
                                last_x, last_y = wx0, wy0
                        else:
                            nx = wx0 + (px - cx0)
                            ny = wy0 + (py - cy0)
                            if nx != last_x or ny != last_y:
                                u32.SetWindowPos(hwnd, wt.HWND(0), nx, ny, 0, 0, SWP_FLAGS)
                                last_x, last_y = nx, ny
                    time.sleep(0.004)
            finally:
                self._drag_busy = False

        threading.Thread(target=_drag_worker, daemon=True).start()

    def start_hardware_resize(self, edge: str) -> None:
        """240Hz native Win32 8-edge window resize loop."""
        if os.name != "nt" or self._is_maximized or not edge:
            return
        self._ensure_hwnds()
        if not self.main_hwnd:
            return

        def _resize_worker() -> None:
            u32 = _GUI_U32
            hwnd = wt.HWND(self.main_hwnd)
            pt0 = wt.POINT()
            rc0 = wt.RECT()
            if not u32.GetCursorPos(ctypes.byref(pt0)) or not u32.GetWindowRect(hwnd, ctypes.byref(rc0)):
                return
            cx0, cy0 = int(pt0.x), int(pt0.y)
            x0, y0 = int(rc0.left), int(rc0.top)
            w0, h0 = int(rc0.right - rc0.left), int(rc0.bottom - rc0.top)
            min_w, min_h = 980, 650
            SWP_FLAGS = 0x0004 | 0x0010  # SWP_NOZORDER | SWP_NOACTIVATE
            ed = edge.lower()

            while self.running and (u32.GetAsyncKeyState(0x01) & 0x8000):
                pt = wt.POINT()
                if u32.GetCursorPos(ctypes.byref(pt)):
                    dx = int(pt.x) - cx0
                    dy = int(pt.y) - cy0
                    nx, ny, nw, nh = x0, y0, w0, h0
                    if "right" in ed:
                        nw = max(min_w, w0 + dx)
                    if "bottom" in ed:
                        nh = max(min_h, h0 + dy)
                    if "left" in ed:
                        cand_w = w0 - dx
                        if cand_w >= min_w:
                            nw = cand_w
                            nx = x0 + dx
                    if "top" in ed:
                        cand_h = h0 - dy
                        if cand_h >= min_h:
                            nh = cand_h
                            ny = y0 + dy
                    u32.SetWindowPos(hwnd, wt.HWND(0), nx, ny, nw, nh, SWP_FLAGS)
                time.sleep(0.005)

        threading.Thread(target=_resize_worker, daemon=True).start()

    def minimize_main(self) -> None:
        self._ensure_hwnds()
        if os.name == "nt" and self.main_hwnd:
            _GUI_U32.ShowWindow(wt.HWND(self.main_hwnd), 6)  # SW_MINIMIZE
        elif self.main_win:
            self.main_win.minimize()

    def toggle_maximize_main(self) -> bool:
        self._ensure_hwnds()
        if os.name == "nt" and self.main_hwnd:
            hwnd = wt.HWND(self.main_hwnd)
            zoomed = bool(_GUI_U32.IsZoomed(hwnd))
            if zoomed:
                _GUI_U32.ShowWindow(hwnd, 9)  # SW_RESTORE
                self._is_maximized = False
            else:
                _GUI_U32.ShowWindow(hwnd, 3)  # SW_MAXIMIZE
                self._is_maximized = True
            return self._is_maximized
        if not self.main_win:
            return False
        if self._is_maximized:
            self.main_win.restore()
            self._is_maximized = False
        else:
            self.main_win.maximize()
            self._is_maximized = True
        return self._is_maximized

    def hide_main_to_tray(self) -> None:
        self._ensure_hwnds()
        if os.name == "nt" and self.main_hwnd:
            _GUI_U32.ShowWindow(wt.HWND(self.main_hwnd), 0)  # SW_HIDE
        if self.main_win:
            try:
                self.main_win.hide()
            except Exception:
                pass

    def show_main_window(self) -> None:
        self.hide_hud()
        self._ensure_hwnds()
        if os.name == "nt" and self.main_hwnd:
            u32 = _GUI_U32
            hwnd = wt.HWND(self.main_hwnd)
            u32.ShowWindow(hwnd, 5)  # SW_SHOW
            if not u32.IsZoomed(hwnd):
                u32.ShowWindow(hwnd, 9)  # SW_RESTORE
            u32.SetForegroundWindow(hwnd)
        elif self.main_win:
            self.main_win.show()
            self.main_win.restore()

    def hide_hud(self) -> None:
        if self.hud_win and self._hud_visible:
            self._hud_visible = False
            self.hud_win.hide()

    def toggle_hud_at(self, cursor_x: int, cursor_y: int) -> None:
        if not self.hud_win:
            return
        if self._hud_visible:
            self.hide_hud()
            return

        self._ensure_hwnds()
        hud_w, hud_h = 356, 468
        target_x, target_y = cursor_x - hud_w // 2, cursor_y - hud_h - 14

        if os.name == "nt":
            u32 = _GUI_U32
            pt = wt.POINT(cursor_x, cursor_y)
            hmon = u32.MonitorFromPoint(pt, 2)  # MONITOR_DEFAULTTONEAREST
            mi = MONITORINFO()
            mi.cbSize = ctypes.sizeof(MONITORINFO)
            if hmon and u32.GetMonitorInfoW(hmon, ctypes.byref(mi)):
                wx1, wy1, wx2, wy2 = mi.rcWork.left, mi.rcWork.top, mi.rcWork.right, mi.rcWork.bottom
                # Account for Win32 physical pixels vs pywebview positioning via SetWindowPos directly!
                dpi = 96
                try:
                    dpi_x = wt.UINT(96)
                    dpi_y = wt.UINT(96)
                    ctypes.windll.shcore.GetDpiForMonitor(hmon, 0, ctypes.byref(dpi_x), ctypes.byref(dpi_y))
                    dpi = int(dpi_x.value) or 96
                except Exception:
                    pass
                scale = dpi / 96.0
                pw = int(hud_w * scale)
                ph = int(hud_h * scale)
                margin = int(12 * scale)
                target_x = max(wx1 + margin, min(cursor_x - pw // 2, wx2 - pw - margin))
                target_y = max(wy1 + margin, min(wy2 - ph - margin, cursor_y - ph - margin))

                self.hud_win.show()
                self._ensure_hwnds()
                if self.hud_hwnd:
                    HWND_TOPMOST = wt.HWND(-1)
                    SWP_SHOWWINDOW = 0x0040
                    u32.SetWindowPos(wt.HWND(self.hud_hwnd), HWND_TOPMOST, target_x, target_y, pw, ph, SWP_SHOWWINDOW)
                    u32.SetForegroundWindow(wt.HWND(self.hud_hwnd))
                self._hud_visible = True
                self._hud_opened_at = time.time()
                return

        self.hud_win.move(max(20, target_x), max(20, target_y))
        self.hud_win.show()
        self._hud_visible = True
        self._hud_opened_at = time.time()

    def quit_app(self) -> None:
        if not self.running:
            return
        self.running = False
        now_ms = int(time.time() * 1000)
        self._close_session(now_ms)
        try:
            flush_once(self.queue, self.cfg, self.log)
        except Exception:
            pass
        self.tray.stop()
        try:
            if self.hud_win:
                self.hud_win.destroy()
        except Exception:
            pass
        try:
            if self.main_win:
                self.main_win.destroy()
        except Exception:
            pass
        os._exit(0)

    # ── Collector Background Worker & IPC Wake Listener ────────────────────────

    def _close_session(self, now_ms: int) -> None:
        if self.cur_app is not None and now_ms - self.cur_start_ms >= 1500:
            exe_name, friendly, title, full_path = self.cur_app
            if full_path:
                register_exe_path(exe_name, full_path)
            ev_id = f"pc-{self.cur_start_ms}"
            self.queue.enqueue(
                ev_id,
                "pc.focus",
                self.cur_start_ms,
                {
                    "exe": exe_name,
                    "app_name": friendly,
                    "win_title": title,
                    "window_title": title,
                    "start_ms": self.cur_start_ms,
                    "end_ms": now_ms,
                },
            )
            self.stats_db.record_session(ev_id, exe_name, friendly, title, self.cur_start_ms, now_ms)
            self._refresh_ram_snapshot()
        self.cur_app = None
        self.cur_start_ms = 0

    def _checkpoint_current_session(self, now_ms: int) -> None:
        if self.cur_app is not None and now_ms - self.cur_start_ms >= 2000:
            active = self.cur_app
            self._close_session(now_ms)
            self.cur_app = active
            self.cur_start_ms = now_ms

    def _start_collector_worker(self) -> None:
        def _loop() -> None:
            last_flush = 0.0
            last_hb = 0.0
            last_journal = 0.0
            last_ram_refresh = 0.0
            while self.running:
                now_s = time.time()
                now_ms = int(now_s * 1000)
                try:
                    if now_s - last_ram_refresh >= 3.0:
                        self._refresh_ram_snapshot()
                        last_ram_refresh = now_s
                    # Auto-dismiss Mini HUD when user clicks away to any other window
                    if self._hud_visible and self.hud_hwnd and (now_s - self._hud_opened_at) > 0.45 and os.name == "nt":
                        fg = _GUI_U32.GetForegroundWindow()
                        if fg and int(fg) != int(self.hud_hwnd):
                            self.hide_hud()

                    if self.is_paused():
                        self._close_session(now_ms)
                        self.state_code = "paused"
                        self.state_label = "已暂停专注记录"
                    else:
                        locked = is_workstation_locked()
                        idle_s = get_idle_seconds()
                        self.is_locked = locked
                        self.idle_s = idle_s
                        bl_exes = {str(x).lower().strip() for x in self.cfg.get("blacklist_exes", []) if x}
                        bl_kws = [str(x) for x in self.cfg.get("blacklist_keywords", []) if x]
                        active_app = (
                            None
                            if (locked or idle_s >= IDLE_CUTOFF_S)
                            else get_foreground_app_detail(bl_exes, bl_kws)
                        )

                        if active_app is None:
                            self._close_session(now_ms)
                            self.state_code = "locked" if locked else "idle"
                            self.state_label = "工作站已锁屏" if locked else "键鼠静置满 5 分钟 (已自动截断)"
                        else:
                            if active_app[3]:
                                register_exe_path(active_app[0], active_app[3])
                            self.state_code = "active"
                            self.state_label = active_app[1]
                            if self.cur_app is None:
                                self.cur_app = active_app
                                self.cur_start_ms = now_ms
                            elif (self.cur_app[0], self.cur_app[1]) != (active_app[0], active_app[1]):
                                self._close_session(now_ms)
                                self.cur_app = active_app
                                self.cur_start_ms = now_ms
                            else:
                                # If window title changed inside same app, checkpoint so per-title breakdown stays accurate!
                                if active_app[2] and active_app[2] != self.cur_app[2] and (now_ms - self.cur_start_ms) >= 4000:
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
                            {"state": st_code, "queue_depth": self.queue.count(), "idle_s": round(self.idle_s, 1)},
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
                    self.log.exception("Desktop v2 collector loop error: %s", exc)
                time.sleep(1.0)

        threading.Thread(target=_loop, daemon=True).start()

    def _start_wake_listener(self) -> None:
        if os.name != "nt":
            return
        k32 = _GUI_K32
        hev = k32.CreateEventW(None, False, False, WAKE_EVENT_NAME)
        if not hev:
            return

        def _waiter() -> None:
            while self.running:
                res = k32.WaitForSingleObject(hev, 1000)
                if res == 0:
                    if IPC_CMD_PATH.is_file():
                        try:
                            cmd = json.loads(IPC_CMD_PATH.read_text(encoding="utf-8"))
                            IPC_CMD_PATH.unlink(missing_ok=True)
                            act = cmd.get("action")
                            if act == "quit":
                                self.quit_app()
                                return
                            if cmd.get("uri"):
                                self._parse_and_queue_uri(str(cmd["uri"]))
                        except Exception:
                            pass
                    self.show_main_window()

        threading.Thread(target=_waiter, daemon=True).start()

    # ── Embedded Local HTTP Bridge & Private Server Proxy ─────────────────────

    def _start_local_http_bridge(self) -> int:
        app_ref = self

        class BridgeHandler(BaseHTTPRequestHandler):
            def log_message(self, format: str, *args: Any) -> None:
                return  # Silent local bridge

            def _send_json(self, data: Any, status: int = 200) -> None:
                raw = json.dumps(data, ensure_ascii=False).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(raw)))
                self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(raw)

            def _send_bytes(self, raw: bytes, content_type: str, status: int = 200, cache_s: int = 0) -> None:
                self.send_response(status)
                self.send_header("Content-Type", content_type)
                self.send_header("Content-Length", str(len(raw)))
                if cache_s > 0:
                    self.send_header("Cache-Control", f"public, max-age={cache_s}")
                else:
                    self.send_header("Cache-Control", "no-store")
                self.end_headers()
                self.wfile.write(raw)

            def _read_body(self) -> bytes:
                length = int(self.headers.get("Content-Length") or 0)
                return self.rfile.read(length) if length > 0 else b""

            def _proxy_private(self, upstream_path: str, method: str) -> None:
                priv_base = (app_ref.cfg.get("private_url") or "").strip().rstrip("/")
                priv_tok = (app_ref.cfg.get("private_token") or "").strip()
                if not priv_base:
                    self._send_json({"ok": False, "offline": True, "error": "尚未配置私网服务器地址 (:8091)"}, 503)
                    return

                target_url = f"{priv_base}{upstream_path}"
                body = self._read_body() if method == "POST" else None
                headers: Dict[str, str] = {}
                if priv_tok:
                    headers["X-Token"] = priv_tok
                ct = self.headers.get("Content-Type")
                if ct:
                    headers["Content-Type"] = ct

                opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
                req = urllib.request.Request(target_url, data=body, method=method, headers=headers)
                try:
                    with opener.open(req, timeout=4.5) as resp:
                        out = resp.read()
                        out_ct = resp.headers.get("Content-Type", "application/json; charset=utf-8")
                        self.send_response(resp.status)
                        self.send_header("Content-Type", out_ct)
                        cd = resp.headers.get("Content-Disposition")
                        if cd:
                            self.send_header("Content-Disposition", cd)
                        self.send_header("Content-Length", str(len(out)))
                        self.end_headers()
                        self.wfile.write(out)
                except urllib.error.HTTPError as he:
                    err_b = he.read()
                    self._send_bytes(err_b or b'{"ok":false}', he.headers.get("Content-Type", "application/json"), he.code)
                except Exception as exc:
                    self._send_json({"ok": False, "offline": True, "error": f"私网中枢暂不可达: {exc}"}, 502)

            def do_GET(self) -> None:
                parsed = urllib.parse.urlparse(self.path)
                path = parsed.path
                qs = urllib.parse.parse_qs(parsed.query)

                if path == "/api/local/state":
                    now_ms = int(time.time() * 1000)
                    today = datetime.now().strftime("%Y-%m-%d")
                    if app_ref._ram_today_date != today:
                        app_ref._refresh_ram_snapshot()
                    cur_dur = (now_ms - app_ref.cur_start_ms) if (app_ref.cur_app and app_ref.cur_start_ms > 0) else 0
                    rem_pause = max(0, int(app_ref.paused_until_s - time.time())) if app_ref.is_paused() else 0

                    # Pure RAM merge (< 0.1ms, zero SQLite queries!)
                    top_apps = [dict(a) for a in app_ref._ram_top_apps]
                    if app_ref.cur_app and cur_dur > 0:
                        cur_exe_low = app_ref.cur_app[0].lower()
                        matched = False
                        for a in top_apps:
                            if a["exe"].lower() == cur_exe_low:
                                a["duration_ms"] = int(a["duration_ms"]) + cur_dur
                                matched = True
                                break
                        if not matched:
                            top_apps.append({
                                "exe": app_ref.cur_app[0],
                                "app_id": app_ref.cur_app[0],
                                "app_name": app_ref.cur_app[1],
                                "duration_ms": cur_dur,
                            })
                        top_apps.sort(key=lambda x: x["duration_ms"], reverse=True)

                    self._send_json(
                        {
                            "ok": True,
                            "version": APP_VERSION,
                            "state_code": app_ref.state_code,
                            "state_label": app_ref.state_label,
                            "paused": app_ref.is_paused(),
                            "paused_rem_s": rem_pause,
                            "idle_s": round(app_ref.idle_s, 1),
                            "idle_cutoff_s": IDLE_CUTOFF_S,
                            "cur_app": {
                                "exe": app_ref.cur_app[0],
                                "app_name": app_ref.cur_app[1],
                                "win_title": app_ref.cur_app[2],
                                "cur_dur_ms": cur_dur,
                            }
                            if app_ref.cur_app
                            else None,
                            "queue_depth": app_ref._ram_queue_depth,
                            "last_sync_ok": app_ref.last_sync_ok_str,
                            "today_total_ms": app_ref._ram_today_base_ms + cur_dur,
                            "switches_today": app_ref._ram_today_switches + (1 if cur_dur > 0 else 0),
                            "top_apps_short": top_apps[:4],
                            "is_maximized": app_ref._is_maximized,
                            "theme": app_ref.cfg.get("theme", "dark"),
                            "daily_goal_hours": float(app_ref.cfg.get("daily_goal_hours", 6.0)),
                            "selected_icon": app_ref.cfg.get("selected_icon", "01-xiaohei-timekeeper"),
                            "server_configured": bool(app_ref.cfg.get("private_url") and app_ref.cfg.get("private_token")),
                            "pending_nav": app_ref.pop_ui_nav(),
                        }
                    )
                    return

                if path == "/api/local/pc_day":
                    d_str = (qs.get("date") or [datetime.now().strftime("%Y-%m-%d")])[0]
                    now_ms = int(time.time() * 1000)
                    dd = app_ref.stats_db.get_day_deep_dive(d_str, app_ref.cur_app, app_ref.cur_start_ms, now_ms)
                    self._send_json({"ok": True, **dd})
                    return

                if path == "/api/local/pc_trends":
                    days = max(3, min(30, int((qs.get("days") or ["7"])[0])))
                    now_ms = int(time.time() * 1000)
                    tr = app_ref.stats_db.get_recent_trends(days, app_ref.cur_app, app_ref.cur_start_ms, now_ms)
                    self._send_json({"ok": True, "days": tr})
                    return

                if path == "/api/local/storage_info":
                    self._send_json(app_ref.get_storage_info())
                    return

                if path == "/api/local/icon":
                    exe = (qs.get("exe") or [""])[0]
                    name = (qs.get("name") or [exe])[0]
                    png = get_app_icon_png(exe, name, app_ref.icon_cache_dir)
                    self._send_bytes(png, "image/png", cache_s=86400)
                    return

                if path == "/api/local/config":
                    safe_cfg = dict(app_ref.cfg)
                    safe_cfg["autostart"] = is_autostart_enabled()
                    safe_cfg["app_dir"] = str(app_ref.data_dir)
                    self._send_json({"ok": True, "config": safe_cfg})
                    return

                if path == "/api/local/journal":
                    d_str = (qs.get("date") or [datetime.now().strftime("%Y-%m-%d")])[0]
                    jdir = (app_ref.cfg.get("journal_dir") or "").strip()
                    local_md = ""
                    local_file_path = ""
                    if jdir:
                        jf = Path(jdir) / f"{d_str}.md"
                        local_file_path = str(jf)
                        if jf.is_file():
                            local_md = jf.read_text(encoding="utf-8")

                    auto_block = ""
                    remote_md = ""
                    priv_base = (app_ref.cfg.get("private_url") or "").strip().rstrip("/")
                    priv_tok = (app_ref.cfg.get("private_token") or "").strip()
                    if priv_base and priv_tok:
                        try:
                            opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
                            req = urllib.request.Request(
                                f"{priv_base}/api/v1/journal/{d_str}?fmt=json",
                                headers={"X-Token": priv_tok},
                            )
                            with opener.open(req, timeout=10) as r:
                                jd = json.loads(r.read().decode("utf-8"))
                                auto_block = jd.get("auto_block", "")
                                remote_md = jd.get("markdown", "")
                        except Exception:
                            pass

                    # Split handwritten note vs KNOWME:AUTO block cleanly
                    src_md = local_md or remote_md
                    handwritten = ""
                    s_tag, e_tag = "<!-- KNOWME:AUTO:START -->", "<!-- KNOWME:AUTO:END -->"
                    if src_md:
                        i1, i2 = src_md.find(s_tag), src_md.find(e_tag)
                        if 0 <= i1 < i2:
                            if not auto_block:
                                auto_block = src_md[i1 : i2 + len(e_tag)]
                            after = src_md[i2 + len(e_tag) :].strip()
                            handwritten = after
                        else:
                            handwritten = src_md

                    self._send_json(
                        {
                            "ok": True,
                            "date": d_str,
                            "journal_dir": jdir,
                            "file_path": local_file_path,
                            "has_local_file": bool(local_md),
                            "auto_block": auto_block,
                            "handwritten": handwritten,
                        }
                    )
                    return

                if path == "/api/local/icons_gallery":
                    cands = [
                        {"slug": "01-xiaohei-timekeeper", "title": "小黑 · 时间轨迹搬运工", "tag": "当前默认 · 小黑手绘"},
                        {"slug": "02-xiaohei-observer", "title": "小黑 · 窗口暗中观察员", "tag": "Ian 小黑手绘"},
                        {"slug": "03-obsidian-emerald-prism", "title": "暗曜翡翠 · 生命光谱棱镜", "tag": "暗曜流光"},
                        {"slug": "04-cyber-chrono-orb", "title": "赛博星轨 · 多维记忆陀螺", "tag": "3D 科技工业"},
                        {"slug": "05-jade-sundial-compass", "title": "东方墨玉 · 知我日晷罗盘", "tag": "新中式极简"},
                    ]
                    self._send_json({"ok": True, "selected": app_ref.cfg.get("selected_icon", "01-xiaohei-timekeeper"), "items": cands})
                    return

                if path.startswith("/api/remote/"):
                    sub = "/api/v1/" + path[len("/api/remote/") :]
                    if parsed.query:
                        sub += "?" + parsed.query
                    self._proxy_private(sub, "GET")
                    return

                if path.startswith("/_AMapService/"):
                    sub = path + ("?" + parsed.query if parsed.query else "")
                    self._proxy_private(sub, "GET")
                    return

                # Serve static assets
                if path in ("/", "/index.html"):
                    f = app_ref.ui_dir / "index.html"
                elif path.startswith("/assets/"):
                    f = app_ref.res_dir / "assets" / path[len("/assets/") :]
                elif path.startswith("/icon_candidates/"):
                    name = os.path.basename(path)
                    f = app_ref.res_dir / "icon_candidates" / name
                    if not f.is_file():
                        f = Path(__file__).resolve().parent / "icon_candidates" / name
                else:
                    f = (app_ref.ui_dir / path.lstrip("/")).resolve()
                    if not str(f).startswith(str(app_ref.ui_dir.resolve())):
                        self._send_json({"error": "Forbidden"}, 403)
                        return

                if f.is_file():
                    ctype, _ = mimetypes.guess_type(str(f))
                    self._send_bytes(f.read_bytes(), ctype or "application/octet-stream")
                else:
                    self._send_json({"error": "Not found"}, 404)

            def do_POST(self) -> None:
                parsed = urllib.parse.urlparse(self.path)
                path = parsed.path

                if path.startswith("/api/remote/"):
                    sub = "/api/v1/" + path[len("/api/remote/") :]
                    if parsed.query:
                        sub += "?" + parsed.query
                    self._proxy_private(sub, "POST")
                    return

                if path.startswith("/_AMapService/"):
                    sub = path + ("?" + parsed.query if parsed.query else "")
                    self._proxy_private(sub, "POST")
                    return

                raw = self._read_body()
                body = json.loads(raw.decode("utf-8")) if raw else {}

                if path == "/api/local/win_ctl":
                    act = str(body.get("action") or "").strip()
                    if act == "drag":
                        app_ref.start_hardware_drag()
                        self._send_json({"ok": True})
                    elif act == "resize":
                        app_ref.start_hardware_resize(str(body.get("edge") or ""))
                        self._send_json({"ok": True})
                    elif act == "minimize":
                        app_ref.minimize_main()
                        self._send_json({"ok": True})
                    elif act == "toggle_maximize":
                        mx = app_ref.toggle_maximize_main()
                        self._send_json({"ok": True, "maximized": mx})
                    elif act == "hide_to_tray":
                        app_ref.hide_main_to_tray()
                        self._send_json({"ok": True})
                    elif act == "hud_open_main":
                        tab = str(body.get("tab") or "overview")
                        app_ref.hide_hud()
                        if tab:
                            app_ref.enqueue_ui_nav({"tab": tab})
                        app_ref.show_main_window()
                        self._send_json({"ok": True})
                    elif act == "hud_close":
                        app_ref.hide_hud()
                        self._send_json({"ok": True})
                    elif act == "pick_folder":
                        folder = app_ref.pick_folder_dialog(str(body.get("initial_dir") or ""))
                        self._send_json({"ok": True, "folder": folder})
                    else:
                        self._send_json({"ok": False, "error": f"Unknown win_ctl action: {act}"}, 400)
                    return

                if path == "/api/local/pause":
                    mins = int(body.get("minutes", 30))
                    app_ref.set_pause_minutes(mins)
                    self._send_json({"ok": True, "paused": app_ref.is_paused()})
                    return

                if path == "/api/local/erase":
                    mins = int(body.get("minutes", 15))
                    res = app_ref.erase_recent_minutes(mins)
                    self._send_json({"ok": True, **res})
                    return

                if path == "/api/local/sync":
                    app_ref.manual_sync_now()
                    self._send_json({"ok": True})
                    return

                if path == "/api/local/config":
                    for k in (
                        "write_url",
                        "fallback_write_url",
                        "device_token",
                        "private_url",
                        "private_token",
                        "journal_dir",
                        "theme",
                        "daily_goal_hours",
                        "blacklist_exes",
                        "blacklist_keywords",
                    ):
                        if k in body:
                            app_ref.cfg[k] = body[k]
                    app_ref._save_cfg()
                    if "autostart" in body:
                        try:
                            set_autostart(bool(body["autostart"]))
                        except Exception as exc:
                            self._send_json({"ok": False, "error": str(exc)}, 500)
                            return
                    app_ref.manual_sync_now()
                    self._send_json({"ok": True})
                    return

                if path == "/api/local/migrate_storage":
                    new_dir = str(body.get("new_dir") or "").strip()
                    if not new_dir:
                        self._send_json({"ok": False, "error": "请选择有效的目标目录"}, 400)
                        return
                    try:
                        res = app_ref.migrate_storage_dir(new_dir)
                        self._send_json(res)
                    except Exception as exc:
                        self._send_json({"ok": False, "error": str(exc)}, 500)
                    return

                if path == "/api/local/clean_cache":
                    self._send_json(app_ref.clean_local_cache())
                    return

                if path == "/api/local/blacklist_add":
                    exe = str(body.get("exe", "")).lower().strip()
                    if exe:
                        cur_list = [str(x).lower().strip() for x in app_ref.cfg.get("blacklist_exes", []) if x]
                        if exe not in cur_list:
                            cur_list.append(exe)
                        app_ref.cfg["blacklist_exes"] = cur_list
                        app_ref._save_cfg()
                    self._send_json({"ok": True, "blacklist_exes": app_ref.cfg.get("blacklist_exes", [])})
                    return

                if path == "/api/local/select_icon":
                    slug = str(body.get("slug", "")).strip()
                    ok = app_ref.apply_candidate_icon(slug)
                    self._send_json({"ok": ok, "selected": app_ref.cfg.get("selected_icon")})
                    return

                if path == "/api/local/journal":
                    d_str = str(body.get("date") or datetime.now().strftime("%Y-%m-%d"))
                    notes = str(body.get("handwritten") or "").strip()
                    auto_block = str(body.get("auto_block") or "").strip()
                    jdir = (app_ref.cfg.get("journal_dir") or "").strip()
                    if not jdir:
                        default_jdir = app_ref.data_dir / "journals"
                        default_jdir.mkdir(parents=True, exist_ok=True)
                        jdir = str(default_jdir)
                        app_ref.cfg["journal_dir"] = jdir
                        app_ref._save_cfg()
                    target_dir = Path(jdir)
                    target_dir.mkdir(parents=True, exist_ok=True)
                    jf = target_dir / f"{d_str}.md"
                    header = f"# {d_str} 个人记忆日志"
                    parts = [header]
                    if auto_block:
                        parts.append(auto_block)
                    if notes:
                        parts.append(notes)
                    jf.write_text("\n\n".join(parts) + "\n", encoding="utf-8")
                    self._send_json({"ok": True, "file_path": str(jf), "journal_dir": jdir})
                    return

                if path == "/api/local/open_path":
                    target = str(body.get("target", ""))
                    if target == "web_dashboard":
                        priv = (app_ref.cfg.get("private_url") or "http://127.0.0.1:8091").rstrip("/")
                        tok = (app_ref.cfg.get("private_token") or "").strip()
                        webbrowser.open(f"{priv}/?token={tok}" if tok else f"{priv}/")
                    elif target == "app_dir":
                        os.startfile(str(app_ref.data_dir))
                    elif target == "journal_dir":
                        jdir = (app_ref.cfg.get("journal_dir") or str(app_ref.data_dir / "journals")).strip()
                        Path(jdir).mkdir(parents=True, exist_ok=True)
                        os.startfile(jdir)
                    elif target == "icon_dir":
                        for cdir in (app_ref.res_dir / "icon_candidates", Path(__file__).resolve().parent / "icon_candidates"):
                            if cdir.is_dir():
                                os.startfile(str(cdir))
                                break
                    self._send_json({"ok": True})
                    return

                self._send_json({"error": "Unknown endpoint"}, 404)

        sock = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        sock.bind(("127.0.0.1", 0))
        _, port = sock.getsockname()
        sock.close()

        srv = ThreadingHTTPServer(("127.0.0.1", port), BridgeHandler)
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        return int(port)

    # ── Lifecycle Entry ────────────────────────────────────────────────────────

    def run(self) -> None:
        bridge = WindowJsBridge(self)
        base_url = f"http://127.0.0.1:{self.http_port}"

        self.main_win = webview.create_window(
            MAIN_WIN_TITLE,
            url=f"{base_url}/index.html",
            js_api=bridge,
            width=1260,
            height=820,
            min_size=(960, 640),
            frameless=True,
            easy_drag=False,
            hidden=self.start_minimized,
            background_color="#090D16",
        )
        self.main_win.events.closing += self._on_main_closing

        self.hud_win = webview.create_window(
            HUD_WIN_TITLE,
            url=f"{base_url}/index.html?mode=hud",
            js_api=bridge,
            width=356,
            height=468,
            resizable=False,
            frameless=True,
            easy_drag=False,
            on_top=True,
            hidden=True,
            background_color="#0B101C",
        )

        def _on_started() -> None:
            time.sleep(0.15)
            self._ensure_hwnds()
            self.tray.start()
            self._start_collector_worker()
            self._start_wake_listener()

        webview.start(_on_started, gui="edgechromium", debug=False)

    def _on_main_closing(self) -> bool:
        if self.running:
            threading.Thread(target=self.hide_main_to_tray, daemon=True).start()
            return False
        return True


def _send_ipc_and_wake(payload: Dict[str, Any]) -> bool:
    if os.name != "nt":
        return False
    BOOTSTRAP_DIR.mkdir(parents=True, exist_ok=True)
    try:
        IPC_CMD_PATH.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
    except Exception:
        pass
    k32 = _GUI_K32
    hev = k32.OpenEventW(0x0002, False, WAKE_EVENT_NAME)
    if hev:
        k32.SetEvent(hev)
        k32.CloseHandle(hev)
        return True
    return False


def main() -> None:
    if sys.stdout is None:
        sys.stdout = io.StringIO()
    if sys.stderr is None:
        sys.stderr = io.StringIO()

    ap = argparse.ArgumentParser(description="KnowMe Windows Desktop Cockpit v2.1")
    ap.add_argument("--minimized", action="store_true", help="Start minimized in Windows System Tray")
    ap.add_argument("--quit", action="store_true", help="Gracefully stop running KnowMe desktop instance")
    ap.add_argument("uri", nargs="?", default="", help="Optional knowme:// protocol URI")
    args, _unknown = ap.parse_known_args()

    enable_high_dpi()

    if args.quit:
        _send_ipc_and_wake({"action": "quit"})
        return

    if os.name == "nt":
        k32 = _GUI_K32
        mutex = k32.CreateMutexW(None, False, MUTEX_NAME)
        if k32.GetLastError() == 183:  # Already running -> pass URI & pop up window!
            _send_ipc_and_wake({"action": "wake", "uri": args.uri})
            return
        _keep_mutex_alive = mutex  # noqa: F841

    app = KnowMeDesktopApp(start_minimized=args.minimized, initial_uri=args.uri)
    app.run()


if __name__ == "__main__":
    main()
