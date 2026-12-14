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
from contextlib import closing
import subprocess
import sys
import threading
import time
import urllib.error
import urllib.parse
import urllib.request
import webbrowser
import winreg
import journal_store
from activity_rules import BrowserReports, is_playing, is_reading
from media_probe import MediaProbe
from knowme_tray import DEFAULT_PRIVACY_KEYWORDS, foreground_id
from datetime import datetime, timedelta
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path
from typing import Any, Callable, Dict, List, Optional, Set, Tuple

from PIL import Image, ImageDraw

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
    flush_once, fetch_journal, erase_binding, send_erase,
    get_foreground_app_detail,
    get_idle_seconds,
    is_workstation_locked,
    resolve_data_dir,
    save_custom_data_dir_pointer,
    sync_local_journal_if_configured,
)
from win_icons import get_app_icon_png, register_exe_path

APP_VERSION = "2.1.4"
MAIN_MIN_SIZE = (760, 520)  # Logical pixels. Native drag coordinates use physical pixels.
MAIN_WIN_TITLE = "KnowMe"
HUD_WIN_TITLE = "KnowMe Quick HUD"
LOCAL_BRIDGE_PORT = 18910

BROWSER_EXES = {
    "chrome.exe",
    "msedge.exe",
    "firefox.exe",
    "brave.exe",
    "arc.exe",
    "vivaldi.exe",
    "opera.exe",
    "360chrome.exe",
    "qqbrowser.exe",
    "quark.exe",
}

TITLE_SITE_FALLBACKS: Tuple[Tuple[Tuple[str, ...], str], ...] = (
    (("github",), "github.com"),
    (("哔哩哔哩", "bilibili"), "bilibili.com"),
    (("youtube",), "youtube.com"),
    (("chatgpt",), "chatgpt.com"),
    (("claude",), "claude.ai"),
    (("知乎",), "zhihu.com"),
    (("掘金",), "juejin.cn"),
    (("v2ex",), "v2ex.com"),
    (("stack overflow", "stackoverflow"), "stackoverflow.com"),
    (("csdn",), "csdn.net"),
    (("小红书",), "xiaohongshu.com"),
    (("微博",), "weibo.com"),
    (("抖音",), "douyin.com"),
    (("淘宝",), "taobao.com"),
    (("京东",), "jd.com"),
    (("飞书", "feishu"), "feishu.cn"),
    (("notion",), "notion.so"),
    (("figma",), "figma.com"),
    (("vercel",), "vercel.com"),
    (("google 搜索", " - google "), "google.com"),
    (("百度一下", "百度搜索"), "baidu.com"),
    (("必应", " - bing"), "bing.com"),
)


def infer_domain_from_title(win_title: str) -> str:
    if not win_title:
        return ""
    low = win_title.lower()
    if any(k in low for k in ("new tab", "新标签页", "新建标签页", "空白页")):
        return ""
    cleaned = win_title
    for suffix in (" - Google Chrome", " - Microsoft", " — Mozilla Firefox", " - Brave", " - Opera"):
        cleaned = cleaned.split(suffix, 1)[0]
    tail = cleaned.lower().replace(" | ", " - ").replace(" — ", " - ").rsplit(" - ", 1)[-1].strip()
    for keywords, dom in TITLE_SITE_FALLBACKS:
        if tail in keywords:
            return dom
    parts = [p.strip() for p in cleaned.replace("—", "-").replace("|", "-").split("-") if p.strip()]
    if len(parts) >= 2:
        tail = parts[-1]
        if "." in tail and " " not in tail and 3 <= len(tail) <= 40:
            return tail.lower()
    return ""


def is_domain_blacklisted(domain: str, bl_domains: Set[str]) -> bool:
    if not domain or not bl_domains:
        return False
    d = domain.lower().strip().lstrip(".")
    for b in bl_domains:
        b_clean = b.lower().strip().lstrip(".")
        if not b_clean:
            continue
        if d == b_clean or d.endswith("." + b_clean):
            return True
    return False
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
        self.annotations = None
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
            if "url_domain" not in cols:
                conn.execute("ALTER TABLE local_pc_sessions ADD COLUMN url_domain TEXT DEFAULT ''")
            if "page_url" not in cols:
                conn.execute("ALTER TABLE local_pc_sessions ADD COLUMN page_url TEXT DEFAULT ''")
            if "fav_icon" not in cols:
                conn.execute("ALTER TABLE local_pc_sessions ADD COLUMN fav_icon TEXT DEFAULT ''")
            for field in ("window_id", "visit_id"):
                if field not in cols:
                    conn.execute(f"ALTER TABLE local_pc_sessions ADD COLUMN {field} TEXT DEFAULT ''")
            conn.execute("CREATE INDEX IF NOT EXISTS idx_lps_end ON local_pc_sessions(end_ms)")
            conn.execute("CREATE INDEX IF NOT EXISTS idx_lps_date ON local_pc_sessions(local_date)")
            conn.commit()
        finally:
            conn.close()

    def record_session(self, session_id, exe, app_name, win_title, start_ms, end_ms,
                       url_domain="", page_url="", fav_icon="", window_id="", visit_id=""):
        if end_ms <= start_ms:
            return
        local_date = datetime.fromtimestamp(start_ms / 1000).strftime("%Y-%m-%d")
        payload = dict(exe=exe, app_name=app_name, win_title=win_title, window_title=win_title,
                       url_domain=url_domain, start_ms=start_ms, end_ms=end_ms)
        with closing(sqlite3.connect(self.db_path)) as conn, conn:
            conn.execute("""INSERT OR REPLACE INTO local_pc_sessions(
                session_id,local_date,exe,app_name,start_ms,end_ms,duration_ms,win_title,
                url_domain,page_url,fav_icon,window_id,visit_id) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                (session_id, local_date, exe, app_name, start_ms, end_ms, end_ms-start_ms,
                 win_title, url_domain, page_url, fav_icon, window_id, visit_id))
            conn.execute("INSERT OR REPLACE INTO queue VALUES (?,?,?,?)",
                         (session_id, "pc.focus", start_ms, json.dumps(payload, ensure_ascii=False)))

    def erase_since_ms(self, cutoff_ms, remote_end=0, binding=""):
        with closing(sqlite3.connect(self.db_path)) as conn, conn:
            n = LocalEventQueue.trim(conn, cutoff_ms)
            deleted = conn.execute("DELETE FROM local_pc_sessions WHERE start_ms>=?", (cutoff_ms,)).rowcount
            shortened = conn.execute("""UPDATE local_pc_sessions SET end_ms=?,duration_ms=?-start_ms
                WHERE start_ms<? AND end_ms>?""", (cutoff_ms,cutoff_ms,cutoff_ms,cutoff_ms)).rowcount
            if self.annotations is not None:
                self.annotations.trim(conn, cutoff_ms)
            if remote_end and binding:
                conn.execute("INSERT OR IGNORE INTO erase_requests VALUES (?,?,?)", (cutoff_ms,remote_end,binding))
        return dict(erased_queue=n, erased_local_sessions=deleted+shortened)

    def get_day_deep_dive(
        self,
        local_date: str,
        live_app: Optional[Tuple[Any, ...]] = None,
        live_start_ms: int = 0,
        now_ms: int = 0, window_id="", visit_id="",
    ) -> Dict[str, Any]:
        day = datetime.strptime(local_date, "%Y-%m-%d")
        lo = int(day.timestamp()*1000)
        hi = int((day + timedelta(days=1)).timestamp()*1000)
        with closing(sqlite3.connect(self.db_path)) as conn, conn:
            all_rows = conn.execute("""SELECT exe,app_name,win_title,start_ms,end_ms,url_domain,
                page_url,fav_icon,session_id,window_id,visit_id FROM local_pc_sessions
                WHERE start_ms<? AND end_ms>? ORDER BY start_ms, rowid""", (hi,lo)).fetchall()
        if live_app and 0 < live_start_ms < min(now_ms, hi) and now_ms > lo:
            all_rows.append((*live_app[:3],live_start_ms,now_ms,*live_app[4:7],
                             f"pc-{live_start_ms}",window_id,visit_id))
            if len(all_rows) > 1 and live_start_ms < all_rows[-2][3]:
                all_rows.sort(key=lambda row: row[3])
        switches = 0
        prev_window = prev_visit = None
        previous_end = lo
        hourly_ms = [0] * 24
        web_hourly_ms = [0] * 24
        by_exe: Dict[str, Dict[str, Any]] = {}
        by_domain: Dict[str, Dict[str, Any]] = {}
        timeline: List[Dict[str, Any]] = []

        for exe, app_name, win_title, s_ms, e_ms, url_domain, page_url, fav_icon, sid, wid, vid in all_rows:
            # One PC has one foreground window. Keep only the uncovered part of
            # each interval, before updating window switches and browser visits.
            s_ms, e_ms = max(s_ms, previous_end), min(e_ms, hi)
            if e_ms <= s_ms:
                continue
            dur_ms = e_ms - s_ms
            window = (exe.lower(), wid)
            visit = (window, vid or page_url or win_title, url_domain)
            contiguous = s_ms - previous_end < 2000
            new_window = not contiguous or prev_window != window
            new_visit = not contiguous or visit != prev_visit
            switches += int(prev_window is not None and window != prev_window)
            prev_window, prev_visit, previous_end = window, visit, e_ms
            low = exe.lower()
            eff_domain = url_domain.strip().lower()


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
            ent["sessions_count"] += int(new_window)
            t_label = win_title.strip() if win_title and win_title.strip() else f"{app_name} 主窗口"
            if eff_domain and eff_domain not in t_label.lower():
                t_label = f"[{eff_domain}] {t_label}"
            ent["titles_map"][t_label] = ent["titles_map"].get(t_label, 0) + dur_ms

            dom_ent = None
            if eff_domain:
                dom_ent = by_domain.get(eff_domain)
                if dom_ent is None:
                    dom_ent = {
                        "domain": eff_domain,
                        "fav_icon": fav_icon or "",
                        "duration_ms": 0,
                        "visits_count": 0,
                        "browsers": set(),
                        "pages_map": {},
                        "hourly_ms": [0] * 24,
                    }
                    by_domain[eff_domain] = dom_ent
                if fav_icon and not dom_ent["fav_icon"]:
                    dom_ent["fav_icon"] = fav_icon
                dom_ent["duration_ms"] += dur_ms
                dom_ent["visits_count"] += int(new_visit)
                dom_ent["browsers"].add(app_name)
                page_key = (win_title.strip() or page_url or eff_domain, page_url or "")
                dom_ent["pages_map"][page_key] = dom_ent["pages_map"].get(page_key, 0) + dur_ms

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
                    if dom_ent is not None:
                        web_hourly_ms[hr] += chunk_dur
                        dom_ent["hourly_ms"][hr] += chunk_dur
                cur = chunk_end if chunk_end > cur else e_ms

            timeline.append(
                {
                    "event_id": sid,
                    "app_id": exe,
                    "exe": exe,
                    "app_name": app_name,
                    "win_title": win_title,
                    "url_domain": eff_domain,
                    "page_url": page_url,
                    "start_ms": s_ms,
                    "end_ms": e_ms,
                    "duration_ms": dur_ms,
                }
            )

        apps_out: List[Dict[str, Any]] = []
        for ent in sorted(by_exe.values(), key=lambda x: x["duration_ms"], reverse=True):
            titles_sorted = sorted(ent["titles_map"].items(), key=lambda kv: kv[1], reverse=True)[:12]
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

        websites_out: List[Dict[str, Any]] = []
        for dent in sorted(by_domain.values(), key=lambda x: x["duration_ms"], reverse=True):
            pages_sorted = sorted(dent["pages_map"].items(), key=lambda kv: kv[1], reverse=True)[:15]
            websites_out.append(
                {
                    "domain": dent["domain"],
                    "fav_icon": dent["fav_icon"],
                    "duration_ms": dent["duration_ms"],
                    "visits_count": dent["visits_count"],
                    "browsers": sorted(dent["browsers"]),
                    "pages": [
                        {"title": k[0], "url": k[1], "duration_ms": v} for k, v in pages_sorted
                    ],
                    "hourly_mins": [round(ms / 60000.0, 1) for ms in dent["hourly_ms"]],
                }
            )

        total_ms = sum(a["duration_ms"] for a in apps_out)
        web_total_ms = sum(w["duration_ms"] for w in websites_out)
        return {
            "date": local_date,
            "total_ms": total_ms,
            "web_total_ms": web_total_ms,
            "switches": switches,
            "hourly_mins": [round(ms / 60000.0, 1) for ms in hourly_ms],
            "web_hourly_mins": [round(ms / 60000.0, 1) for ms in web_hourly_ms],
            "apps": apps_out,
            "websites": websites_out,
            "timeline": timeline,
        }

    def get_recent_trends(
        self,
        days: int = 7,
        live_app: Optional[Tuple[str, str, str, str]] = None,
        live_start_ms: int = 0,
        now_ms: int = 0,
    ) -> List[Dict[str, Any]]:
        today = datetime.now()
        result = []
        # Day views and trends must agree even for older, unsplit midnight sessions.
        for i in range(days - 1, -1, -1):
            d = (today - timedelta(days=i)).strftime("%Y-%m-%d")
            dd = self.get_day_deep_dive(d, live_app, live_start_ms, now_ms)
            top = dd["apps"][0] if dd["apps"] else {}
            result.append(dict(date=d, total_ms=dd["total_ms"], switches=dd["switches"],
                               top_app=top.get("app_name", ""), top_ms=top.get("duration_ms", 0)))
        return result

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
WM_MOUSEMOVE = 0x0200
WM_LBUTTONUP = 0x0202
WM_LBUTTONDBLCLK = 0x0203
WM_RBUTTONUP = 0x0205
WM_CONTEXTMENU = 0x007B
WM_NCLBUTTONDOWN = 0x00A1

NIM_ADD = 0x00000000
NIM_MODIFY = 0x00000001
NIM_DELETE = 0x00000002
NIM_SETVERSION = 0x00000004
NOTIFYICON_VERSION_4 = 4
NIF_MESSAGE = 0x00000001
NIF_ICON = 0x00000002
WS_EX_NOACTIVATE = 0x08000000
SWP_NOACTIVATE = 0x0010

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
        ("guidItem", wt.DWORD * 4),
        ("hBalloonIcon", wt.HICON),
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
_GUI_G32 = ctypes.WinDLL("gdi32", use_last_error=True) if os.name == "nt" else None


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
    u32.RegisterClassW.argtypes = [ctypes.POINTER(WNDCLASSW)]
    u32.RegisterClassW.restype = wt.ATOM
    u32.UnregisterClassW.argtypes = [wt.LPCWSTR, wt.HINSTANCE]
    u32.UnregisterClassW.restype = wt.BOOL
    u32.DestroyWindow.argtypes = [wt.HWND]
    u32.DestroyWindow.restype = wt.BOOL
    u32.SetLayeredWindowAttributes.argtypes = [wt.HWND, wt.COLORREF, wt.BYTE, wt.DWORD]
    u32.SetLayeredWindowAttributes.restype = wt.BOOL
    u32.DefWindowProcW.argtypes = [wt.HWND, wt.UINT, wt.WPARAM, wt.LPARAM]
    u32.DefWindowProcW.restype = ctypes.c_ssize_t

    k32 = _GUI_K32
    k32.GetModuleHandleW.argtypes = [wt.LPCWSTR]
    k32.GetModuleHandleW.restype = wt.HMODULE

    g32 = _GUI_G32
    g32.CreateSolidBrush.argtypes = [wt.COLORREF]
    g32.CreateSolidBrush.restype = wt.HBRUSH
    g32.DeleteObject.argtypes = [wt.HGDIOBJ]
    g32.DeleteObject.restype = wt.BOOL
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


def _apply_frame_theme(hwnd: int, theme: str) -> None:
    try:
        dark = ctypes.c_int(theme != "light")
        ctypes.windll.dwmapi.DwmSetWindowAttribute(wt.HWND(hwnd), 20, ctypes.byref(dark), ctypes.sizeof(dark))
    except (AttributeError, OSError):
        pass


def apply_win11_frameless_chrome(title: str, is_tool_window: bool = False, theme: str = "light") -> Optional[int]:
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
        dwm.DwmSetWindowAttribute(wt.HWND(hwnd), 33, ctypes.byref(corner_pref), ctypes.sizeof(corner_pref))
    except Exception:
        pass

    _apply_frame_theme(hwnd, theme)
    if is_tool_window:
        GWL_EXSTYLE = -20
        WS_EX_TOOLWINDOW = 0x00000080
        WS_EX_APPWINDOW = 0x00040000
        ex = u32.GetWindowLongW(hwnd, GWL_EXSTYLE)
        u32.SetWindowLongW(hwnd, GWL_EXSTYLE, (ex | WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE) & ~WS_EX_APPWINDOW)
    return int(hwnd)


class Win32TrayController:
    """Native Win32 System Tray: Hover -> Mini Popover HUD, Single-Click -> No-op, Double-Click -> Main Cockpit."""

    def __init__(
        self,
        ico_normal_path: Path,
        ico_paused_path: Path,
        on_hover: Callable[[int, int], None],
        on_double_click: Callable[[], None],
        on_sync: Callable[[], None],
        on_toggle_pause: Callable[[], None],
        on_erase_15m: Callable[[], None],
        on_quit: Callable[[], None],
        on_suspend: Callable[[], None],
        is_paused_fn: Callable[[], bool],
    ):
        self.ico_normal_path = ico_normal_path
        self.ico_paused_path = ico_paused_path
        self.on_hover = on_hover
        self.on_double_click = on_double_click
        self.on_sync = on_sync
        self.on_toggle_pause = on_toggle_pause
        self.on_erase_15m = on_erase_15m
        self.on_quit = on_quit
        self.on_suspend = on_suspend
        self.is_paused_fn = is_paused_fn

        self.hwnd: Optional[int] = None
        self._hicon_normal: int = 0
        self._hicon_paused: int = 0
        self._wndproc_ref: Optional[Any] = None
        self._tray_v4 = False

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

    def refresh_state(self, _tip: str = "") -> None:
        if not self.hwnd or os.name != "nt":
            return
        nid = NOTIFYICONDATAW()
        nid.cbSize = ctypes.sizeof(NOTIFYICONDATAW)
        nid.hWnd = self.hwnd
        nid.uID = 1
        nid.uFlags = NIF_ICON
        nid.hIcon = self._hicon_paused if self.is_paused_fn() else self._hicon_normal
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
            self.on_hover(pt.x, pt.y)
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
                if ev == WM_MOUSEMOVE:
                    pt = wt.POINT()
                    if u32.GetCursorPos(ctypes.byref(pt)):
                        self.on_hover(int(pt.x), int(pt.y))
                    return 0
                elif ev == WM_LBUTTONUP:
                    # Single-click intentionally performs NO operation per user preference
                    return 0
                elif ev == WM_LBUTTONDBLCLK:
                    self.on_double_click()
                    return 0
                elif ev == (WM_CONTEXTMENU if self._tray_v4 else WM_RBUTTONUP):
                    self._show_context_menu()
                    return 0
            elif msg == 0x0218 and wparam == 0x0004:  # WM_POWERBROADCAST / PBT_APMSUSPEND
                self.on_suspend()
                return 1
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
        nid.uFlags = NIF_MESSAGE | NIF_ICON
        nid.uCallbackMessage = WM_TRAYICON
        nid.hIcon = self._hicon_paused if self.is_paused_fn() else self._hicon_normal
        # Version 4 suppresses the system tooltip unless NIF_SHOWTIP is requested.
        if sh32.Shell_NotifyIconW(NIM_ADD, ctypes.byref(nid)):
            nid.uTimeoutOrVersion = NOTIFYICON_VERSION_4
            self._tray_v4 = bool(sh32.Shell_NotifyIconW(NIM_SETVERSION, ctypes.byref(nid)))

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
        self._init_collection(resolve_data_dir())
        register_url_protocol()
        self._init_desktop(start_minimized, initial_uri)

    def _init_collection(self, data_dir: Path) -> None:
        """Shared by the v2 desktop and the headless v3 companion."""
        self._init_data_paths(data_dir)
        self.res_dir = get_resource_dir()
        self.ui_dir = self.res_dir / "desktop_ui"
        self.cfg = self._load_cfg()
        self.queue = LocalEventQueue(self.queue_db_path)
        self.stats_db = LocalStatsDB(self.queue_db_path)

        self._capture_lock = threading.RLock()
        self._upload_lock = threading.Lock()
        self._sync_event = threading.Event()
        self._journal_event = threading.Event()
        self._pending_erases = len(self.queue.pending_erases())
        self._last_sample = 0
        self._last_confirmed = int(time.time()*1000)
        self._session_since = 0
        self._window_id = self._visit_id = ""
        self.media_active = False
        self.idle_cutoff_s = IDLE_CUTOFF_S
        self.running = True
        self.paused_until_s = float(self.cfg.get("paused_until_s") or 0)
        self.cur_app: Optional[Tuple[str, str, str, str, str, str, str]] = None
        self.cur_start_ms: int = 0
        self.idle_s: float = 0.0
        self.is_locked: bool = False
        self.last_sync_ok_str: str = "等待同步"
        self.state_code: str = "active"
        self.state_label: str = "正在监听前台焦点"

        # Live Browser Extension State (pushed from Chrome/Edge MV3 service worker)
        self._browser_lock = threading.Lock()
        self._browser_ext = BrowserReports()
        self._browser_fg = ""
        self._candidate = None
        self.probe = MediaProbe()

        # Zero-lag in-memory snapshot updated on background worker thread
        self._ram_today_date: str = ""
        self._ram_today_base_ms: int = 0
        self._ram_today_switches: int = 0
        self._ram_top_apps: List[Dict[str, Any]] = []
        self._ram_queue_depth: int = 0
        self._refresh_ram_snapshot()

    def _init_desktop(self, start_minimized: bool, initial_uri: str) -> None:
        self.start_minimized = start_minimized
        self._nav_lock = threading.Lock()
        self._pending_nav: Optional[Dict[str, Any]] = None
        if initial_uri:
            self._parse_and_queue_uri(initial_uri)

        self.main_win: Optional[webview.Window] = None
        self.hud_win: Optional[webview.Window] = None
        self.main_hwnd: Optional[int] = None
        self.hud_hwnd: Optional[int] = None
        self._is_maximized = False
        self._snap_state = ""
        self._normal_rect: Optional[Tuple[int, int, int, int]] = None
        self._drag_busy = False
        self._centered_once = False
        self._hud_visible = False
        self._hud_generation = 0
        self._hud_lock = threading.RLock()
        self._hud_rect_phys: Tuple[int, int, int, int] = (0, 0, 0, 0)
        self._tray_hover_xy: Tuple[int, int] = (0, 0)
        self._last_tray_hover_s: float = 0.0
        self._hover_dwell_pending = False

        self._ico_normal = self.data_dir / "tray_normal.ico"
        self._ico_paused = self.data_dir / "tray_paused.ico"
        self._prepare_tray_icos()

        self.http_port = self._start_local_http_bridge()
        self.tray = Win32TrayController(
            ico_normal_path=self._ico_normal,
            ico_paused_path=self._ico_paused,
            on_hover=self.on_tray_mouse_hover,
            on_double_click=self.show_main_window,
            on_sync=self.manual_sync_now,
            on_toggle_pause=lambda: self.set_pause_minutes(0 if self.is_paused() else 30),
            on_erase_15m=lambda: self.erase_recent_minutes(15),
            on_quit=self.quit_app,
            on_suspend=self._suspend,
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
        if (not getattr(self, "offline", False) and not os.environ.get("KNOWME_DATA_DIR")
                and self.data_dir.resolve() != BOOTSTRAP_DIR.resolve()):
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
            "theme": "light",
            "theme_default_version": 1,
            "daily_goal_hours": 6.0,
            "media_limit_min": 120,
            "blacklist_exes": [],
            "blacklist_keywords": [],
            "blacklist_domains": [],
            "selected_icon": "01-xiaohei-timekeeper",
        }
        if self.cfg_path.is_file():
            try:
                loaded = json.loads(self.cfg_path.read_text(encoding="utf-8-sig"))
                # The old default was dark. Switch once, then honor manual theme changes.
                if not loaded.get("theme_default_version") or loaded.get("theme") not in ("light", "dark"):
                    loaded["theme"] = "light"
                defaults.update(loaded)
                return defaults
            except (ValueError, OSError, AttributeError):
                # Never replace an unreadable file (including existing sync credentials).
                self.log.error("Failed to read desktop_config.json")
                raise
        self.cfg_path.write_text(json.dumps(defaults, ensure_ascii=False, indent=2), encoding="utf-8")
        return defaults

    def _save_cfg(self) -> None:
        with journal_store.LOCK:
            journal_store.atomic_text(self.cfg_path, json.dumps(self.cfg, ensure_ascii=False, indent=2))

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
        self._save_cfg()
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
                import webview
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

    def set_pause_minutes(self, minutes):
        with self._capture_lock:
            now = time.time()
            if minutes > 0:
                self._close_session(int(now * 1000))
            self.paused_until_s = now + minutes * 60 if minutes > 0 else 0
            self.cfg["paused_until_s"] = self.paused_until_s
            self._save_cfg()
            if self.tray is not None:
                self.tray.refresh_state()

    def erase_recent_minutes(self, minutes, remote=False):
        binding = erase_binding(self.cfg) if remote else ""
        if remote and (not binding or not self.cfg.get("private_token")):
            return dict(ok=False, error="请先配置服务器和本机同步信息")
        # Wait for the in-flight batch before applying an erasure. Never block sampling on HTTP.
        with self._upload_lock, self._capture_lock:
            now = int(time.time() * 1000)
            cutoff = now - max(1, minutes)*60_000
            self._close_session(cutoff)
            self._last_confirmed = now
            result = self.stats_db.erase_since_ms(cutoff, now if remote else 0, binding)
            self._pending_erases = len(self.queue.pending_erases())
            self._refresh_ram_snapshot()
        self._sync_event.set()
        return dict(ok=True, pending_remote_erases=self._pending_erases, **result)

    def manual_sync_now(self):
        self._sync_event.set()
        self._journal_event.set()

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
            self.main_hwnd = apply_win11_frameless_chrome(MAIN_WIN_TITLE, theme=self.cfg.get("theme", "light"))
            if self.main_hwnd and not self._centered_once:
                self._centered_once = True
                self._center_and_clamp_main_window()
        if not self.hud_hwnd:
            self.hud_hwnd = apply_win11_frameless_chrome(HUD_WIN_TITLE, is_tool_window=True, theme=self.cfg.get("theme", "light"))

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
        self._normal_rect = (new_x, new_y, new_w, new_h)

    def _get_monitor_work_area(self, px: int, py: int) -> Tuple[int, int, int, int]:
        u32 = _GUI_U32
        pt = wt.POINT(px, py)
        hmon = u32.MonitorFromPoint(pt, 2)  # MONITOR_DEFAULTTONEAREST
        mi = MONITORINFO()
        mi.cbSize = ctypes.sizeof(MONITORINFO)
        if hmon and u32.GetMonitorInfoW(hmon, ctypes.byref(mi)):
            return (int(mi.rcWork.left), int(mi.rcWork.top), int(mi.rcWork.right), int(mi.rcWork.bottom))
        wa = wt.RECT()
        if u32.SystemParametersInfoW(0x0030, 0, ctypes.byref(wa), 0):
            return (int(wa.left), int(wa.top), int(wa.right), int(wa.bottom))
        return (0, 0, 1920, 1040)

    def _set_dwm_corners(self, hwnd_int: int, rounded: bool) -> None:
        if os.name != "nt" or not hwnd_int:
            return
        try:
            dwm = ctypes.windll.dwmapi
            # DWMWCP_ROUND = 2, DWMWCP_DONOTROUND = 1 (flush when maximized/snapped)
            pref = ctypes.c_int(2 if rounded else 1)
            dwm.DwmSetWindowAttribute(wt.HWND(hwnd_int), 33, ctypes.byref(pref), ctypes.sizeof(pref))
        except Exception:
            pass

    def _detect_aero_snap_zone(
        self, px: int, py: int, wa: Tuple[int, int, int, int]
    ) -> Tuple[str, Optional[Tuple[int, int, int, int]]]:
        wx1, wy1, wx2, wy2 = wa
        ww = max(400, wx2 - wx1)
        wh = max(300, wy2 - wy1)
        half_w = ww // 2
        half_h = wh // 2
        CORNER = 32
        EDGE_X = 14
        TOP_Y = 12

        if px <= wx1 + CORNER and py <= wy1 + CORNER:
            return ("tl", (wx1, wy1, half_w, half_h))
        if px >= wx2 - CORNER and py <= wy1 + CORNER:
            return ("tr", (wx1 + half_w, wy1, ww - half_w, half_h))
        if px <= wx1 + CORNER and py >= wy2 - CORNER:
            return ("bl", (wx1, wy1 + half_h, half_w, wh - half_h))
        if px >= wx2 - CORNER and py >= wy2 - CORNER:
            return ("br", (wx1 + half_w, wy1 + half_h, ww - half_w, wh - half_h))
        if py <= wy1 + TOP_Y:
            return ("max", (wx1, wy1, ww, wh))
        if px <= wx1 + EDGE_X:
            return ("left", (wx1, wy1, half_w, wh))
        if px >= wx2 - EDGE_X:
            return ("right", (wx1 + half_w, wy1, ww - half_w, wh))
        return ("", None)

    def _apply_snap_geometry(self, zone: str, rect_xywh: Tuple[int, int, int, int]) -> None:
        if os.name != "nt" or not self.main_hwnd:
            return
        u32 = _GUI_U32
        hwnd = wt.HWND(self.main_hwnd)
        if u32.IsZoomed(hwnd):
            u32.ShowWindow(hwnd, 9)  # Ensure clean WS_POPUP client size before SetWindowPos
        zx, zy, zw, zh = rect_xywh
        self._snap_state = zone
        self._is_maximized = zone == "max"
        self._set_dwm_corners(self.main_hwnd, rounded=False)
        u32.SetWindowPos(hwnd, wt.HWND(0), zx, zy, zw, zh, 0x0004 | 0x0020)  # SWP_NOZORDER | SWP_FRAMECHANGED

    def start_hardware_drag(self) -> None:
        """240Hz native Win32 drag loop with Windows 11 Aero Snap translucent glass preview & top-edge maximize."""
        if os.name != "nt" or self._drag_busy:
            return
        self._ensure_hwnds()
        if not self.main_hwnd:
            return

        def _drag_worker() -> None:
            self._drag_busy = True
            u32 = _GUI_U32
            k32 = _GUI_K32
            g32 = _GUI_G32
            prev_hwnd = wt.HWND(0)
            prev_brush = wt.HBRUSH(0)
            cls_name = f"KnowMeSnapPreview_{threading.get_ident()}_{int(time.time() * 1000) & 0xFFFF}"
            hinst = k32.GetModuleHandleW(None)
            wndproc_ref = WNDPROC(lambda h, m, w, l: u32.DefWindowProcW(h, m, w, l))

            def _ensure_preview_hwnd() -> wt.HWND:
                nonlocal prev_hwnd, prev_brush
                if prev_hwnd:
                    return prev_hwnd
                # Deep emerald-slate tint (BGR: R=16, G=78, B=58 -> 0x003A4E10)
                prev_brush = g32.CreateSolidBrush(0x003A4E10)
                wc = WNDCLASSW()
                wc.lpfnWndProc = wndproc_ref
                wc.hInstance = hinst
                wc.hbrBackground = prev_brush
                wc.lpszClassName = cls_name
                u32.RegisterClassW(ctypes.byref(wc))
                # WS_EX_LAYERED | WS_EX_TRANSPARENT | WS_EX_TOPMOST | WS_EX_TOOLWINDOW | WS_EX_NOACTIVATE
                ex_style = 0x00080000 | 0x00000020 | 0x00000008 | 0x00000080 | 0x08000000
                WS_POPUP = 0x80000000
                prev_hwnd = u32.CreateWindowExW(
                    ex_style, cls_name, "", WS_POPUP, 0, 0, 10, 10, wt.HWND(0), wt.HMENU(0), hinst, None
                )
                if prev_hwnd:
                    u32.SetLayeredWindowAttributes(prev_hwnd, 0, 78, 0x00000002)  # LWA_ALPHA (~30% glass)
                    try:
                        dwm = ctypes.windll.dwmapi
                        rnd = ctypes.c_int(2)
                        dwm.DwmSetWindowAttribute(prev_hwnd, 33, ctypes.byref(rnd), 4)
                        # DWMWA_BORDER_COLOR = 34 (#10B981 -> BGR 0x0081B910)
                        bcol = ctypes.c_uint(0x0081B910)
                        dwm.DwmSetWindowAttribute(prev_hwnd, 34, ctypes.byref(bcol), 4)
                    except Exception:
                        pass
                return prev_hwnd

            try:
                hwnd = wt.HWND(self.main_hwnd)
                pt0 = wt.POINT()
                rc0 = wt.RECT()
                if not u32.GetCursorPos(ctypes.byref(pt0)) or not u32.GetWindowRect(hwnd, ctypes.byref(rc0)):
                    return
                cx0, cy0 = int(pt0.x), int(pt0.y)
                wx0, wy0 = int(rc0.left), int(rc0.top)
                cur_w, cur_h = int(rc0.right - rc0.left), int(rc0.bottom - rc0.top)
                snapped = bool(self._snap_state) or bool(u32.IsZoomed(hwnd)) or self._is_maximized
                if not snapped:
                    self._normal_rect = (wx0, wy0, cur_w, cur_h)

                SWP_MOVE = 0x0001 | 0x0004 | 0x0010  # SWP_NOSIZE | SWP_NOZORDER | SWP_NOACTIVATE
                last_x, last_y = wx0, wy0
                active_zone = ""
                active_snap_rect: Optional[Tuple[int, int, int, int]] = None
                anim_box: Optional[List[float]] = None
                preview_shown = False

                while self.running and (u32.GetAsyncKeyState(0x01) & 0x8000):
                    pt = wt.POINT()
                    if u32.GetCursorPos(ctypes.byref(pt)):
                        px, py = int(pt.x), int(pt.y)
                        if snapped:
                            if abs(px - cx0) > 7 or abs(py - cy0) > 7:
                                wa = self._get_monitor_work_area(px, py)
                                if u32.IsZoomed(hwnd):
                                    u32.ShowWindow(hwnd, 9)
                                if self._normal_rect:
                                    rw, rh = self._normal_rect[2], self._normal_rect[3]
                                else:
                                    rw = int((wa[2] - wa[0]) * 0.76)
                                    rh = int((wa[3] - wa[1]) * 0.80)
                                ratio = max(0.12, min(0.88, (px - int(rc0.left)) / max(1, cur_w)))
                                wx0 = px - int(rw * ratio)
                                wy0 = max(wa[1], py - 22)
                                cx0, cy0 = px, py
                                cur_w, cur_h = rw, rh
                                self._snap_state = ""
                                self._is_maximized = False
                                snapped = False
                                self._set_dwm_corners(self.main_hwnd, rounded=True)
                                u32.SetWindowPos(hwnd, wt.HWND(0), wx0, wy0, rw, rh, 0x0004 | 0x0010)
                                last_x, last_y = wx0, wy0
                        else:
                            nx = wx0 + (px - cx0)
                            ny = wy0 + (py - cy0)
                            if nx != last_x or ny != last_y:
                                u32.SetWindowPos(hwnd, wt.HWND(0), nx, ny, 0, 0, SWP_MOVE)
                                last_x, last_y = nx, ny

                            wa = self._get_monitor_work_area(px, py)
                            zone, zrect = self._detect_aero_snap_zone(px, py, wa)
                            if zone and zrect:
                                ph = _ensure_preview_hwnd()
                                pad = 8
                                tx, ty, tw, th = zrect[0] + pad, zrect[1] + pad, zrect[2] - pad * 2, zrect[3] - pad * 2
                                if zone != active_zone or anim_box is None:
                                    # Seed preview animation from current dragged window rectangle
                                    anim_box = [float(last_x), float(last_y), float(cur_w), float(cur_h)]
                                active_zone = zone
                                active_snap_rect = zrect
                                # Smooth 240Hz exponential expansion into snap target
                                k_lerp = 0.22
                                anim_box[0] += (tx - anim_box[0]) * k_lerp
                                anim_box[1] += (ty - anim_box[1]) * k_lerp
                                anim_box[2] += (tw - anim_box[2]) * k_lerp
                                anim_box[3] += (th - anim_box[3]) * k_lerp
                                if ph:
                                    # Place preview directly behind KnowMe or topmost glass frame
                                    HWND_TOPMOST = wt.HWND(-1)
                                    flags = 0x0010 | (0x0040 if not preview_shown else 0)  # SWP_NOACTIVATE | SWP_SHOWWINDOW
                                    u32.SetWindowPos(
                                        ph,
                                        HWND_TOPMOST,
                                        int(round(anim_box[0])),
                                        int(round(anim_box[1])),
                                        max(40, int(round(anim_box[2]))),
                                        max(40, int(round(anim_box[3]))),
                                        flags,
                                    )
                                    preview_shown = True
                            else:
                                active_zone = ""
                                active_snap_rect = None
                                anim_box = None
                                if preview_shown and prev_hwnd:
                                    u32.ShowWindow(prev_hwnd, 0)  # SW_HIDE
                                    preview_shown = False
                    time.sleep(0.004)

                # Mouse button released! If cursor released inside an Aero Snap zone, snap immediately!
                if active_zone and active_snap_rect:
                    self._apply_snap_geometry(active_zone, active_snap_rect)
                elif not snapped:
                    self._normal_rect = (last_x, last_y, cur_w, cur_h)
            finally:
                if prev_hwnd:
                    u32.DestroyWindow(prev_hwnd)
                if prev_brush:
                    g32.DeleteObject(prev_brush)
                u32.UnregisterClassW(cls_name, hinst)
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
            self._snap_state = ""
            self._is_maximized = False
            self._set_dwm_corners(self.main_hwnd, rounded=True)
            pt0 = wt.POINT()
            rc0 = wt.RECT()
            if not u32.GetCursorPos(ctypes.byref(pt0)) or not u32.GetWindowRect(hwnd, ctypes.byref(rc0)):
                return
            cx0, cy0 = int(pt0.x), int(pt0.y)
            x0, y0 = int(rc0.left), int(rc0.top)
            w0, h0 = int(rc0.right - rc0.left), int(rc0.bottom - rc0.top)
            try:
                scale = (u32.GetDpiForWindow(hwnd) or 96) / 96.0
            except AttributeError:
                scale = 1.0
            wx1, wy1, wx2, wy2 = self._get_monitor_work_area(cx0, cy0)
            # Do not force a snapped, narrow window to grow when the drag starts.
            min_w = min(round(MAIN_MIN_SIZE[0] * scale), wx2 - wx1, w0)
            min_h = min(round(MAIN_MIN_SIZE[1] * scale), wy2 - wy1, h0)
            SWP_FLAGS = 0x0004 | 0x0010  # SWP_NOZORDER | SWP_NOACTIVATE
            ed = edge.lower()
            nx, ny, nw, nh = x0, y0, w0, h0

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
                        nw = max(min_w, w0 - dx)
                        nx = x0 + w0 - nw
                    if "top" in ed:
                        nh = max(min_h, h0 - dy)
                        ny = y0 + h0 - nh
                    u32.SetWindowPos(hwnd, wt.HWND(0), nx, ny, nw, nh, SWP_FLAGS)
                time.sleep(0.005)
            self._normal_rect = (nx, ny, nw, nh)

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
            u32 = _GUI_U32
            hwnd = wt.HWND(self.main_hwnd)
            rc = wt.RECT()
            u32.GetWindowRect(hwnd, ctypes.byref(rc))
            cx = int((rc.left + rc.right) // 2)
            cy = int((rc.top + rc.bottom) // 2)
            wa = self._get_monitor_work_area(cx, cy)

            if self._snap_state == "max" or self._is_maximized or bool(u32.IsZoomed(hwnd)):
                if u32.IsZoomed(hwnd):
                    u32.ShowWindow(hwnd, 9)
                if self._normal_rect:
                    nx, ny, nw, nh = self._normal_rect
                else:
                    ww, wh = wa[2] - wa[0], wa[3] - wa[1]
                    nw, nh = int(ww * 0.76), int(wh * 0.80)
                    nx, ny = wa[0] + (ww - nw) // 2, wa[1] + (wh - nh) // 2
                self._snap_state = ""
                self._is_maximized = False
                self._set_dwm_corners(self.main_hwnd, rounded=True)
                u32.SetWindowPos(hwnd, wt.HWND(0), nx, ny, nw, nh, 0x0004 | 0x0020)
            else:
                if not self._snap_state:
                    self._normal_rect = (int(rc.left), int(rc.top), int(rc.right - rc.left), int(rc.bottom - rc.top))
                self._apply_snap_geometry("max", (wa[0], wa[1], wa[2] - wa[0], wa[3] - wa[1]))
            return self._is_maximized
        return False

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
        # Restore the managed Form too after a hidden launch or close-to-tray.
        if self.main_win:
            self.main_win.show()
        if os.name == "nt" and self.main_hwnd:
            u32 = _GUI_U32
            hwnd = wt.HWND(self.main_hwnd)
            if not u32.IsZoomed(hwnd):
                u32.ShowWindow(hwnd, 9)  # SW_RESTORE
            u32.SetForegroundWindow(hwnd)
        elif self.main_win:
            self.main_win.restore()

    def _set_hud_visibility(self, visible: bool, generation: int) -> None:
        """Show/hide the WinForms parent on its owner thread, including its child control."""
        form = self.hud_win.native

        def apply() -> None:
            with self._hud_lock:
                if generation != self._hud_generation or not self.running:
                    return
                try:
                    if not visible:
                        form.Hide()
                        return
                    x, y, right, bottom = self._hud_rect_phys
                    # Position before showing. SWP_SHOWWINDOW alone leaves Form.Visible
                    # false, while pywebview's show() calls Activate() unconditionally.
                    if not _GUI_U32.SetWindowPos(wt.HWND(self.hud_hwnd), wt.HWND(-1),
                                                 x, y, right-x, bottom-y, SWP_NOACTIVATE):
                        raise ctypes.WinError(ctypes.get_last_error())
                    form.Show()
                    form.PerformLayout()
                    form.Invalidate(True)
                    self._start_hud_hover_watcher()
                except Exception:
                    self._hud_visible = False
                    self.log.exception("Tray content visibility failed")

        try:
            if form.InvokeRequired:
                # Never synchronously wait for the UI thread while holding _hud_lock.
                from System import Action
                form.BeginInvoke(Action(apply))
            else:
                apply()
        except Exception:
            self._hud_visible = False
            self.log.exception("Could not schedule tray content visibility")

    def hide_hud(self) -> None:
        with self._hud_lock:
            self._hud_generation += 1
            self._hover_dwell_pending = False
            self._hud_visible = False
            if self.hud_hwnd and self.hud_win:
                self._set_hud_visibility(False, self._hud_generation)

    def on_tray_mouse_hover(self, cursor_x: int, cursor_y: int) -> None:
        with self._hud_lock:
            self._tray_hover_xy = (cursor_x, cursor_y)
            self._last_tray_hover_s = time.monotonic()
            if self._hud_visible or self._hover_dwell_pending:
                return
            self._hover_dwell_pending = True
            generation = self._hud_generation

        def _dwell_check() -> None:
            time.sleep(0.16)
            ready = self.hud_win and self.hud_win.events.loaded.wait(3)
            with self._hud_lock:
                if self._hud_generation != generation:
                    return
                self._hover_dwell_pending = False
                if not ready or not self.running or self._hud_visible:
                    return
                if any(_GUI_U32.GetAsyncKeyState(k) & 0x8000 for k in (0x01, 0x02)):
                    return
                pt = wt.POINT()
                if _GUI_U32.GetCursorPos(ctypes.byref(pt)):
                    tx, ty = self._tray_hover_xy
                    if abs(int(pt.x) - tx) <= 32 and abs(int(pt.y) - ty) <= 32:
                        self.show_hud_at(int(pt.x), int(pt.y))

        threading.Thread(target=_dwell_check, daemon=True).start()

    def show_hud_at(self, cursor_x: int, cursor_y: int) -> None:
        if not self.hud_win or self._hud_visible:
            return
        self._ensure_hwnds()
        if not self.hud_hwnd:
            return
        hud_w, hud_h = 356, 468
        pw, ph = hud_w, hud_h
        target_x, target_y = cursor_x - pw // 2, cursor_y - ph - 14

        if os.name == "nt":
            u32 = _GUI_U32
            pt = wt.POINT(cursor_x, cursor_y)
            hmon = u32.MonitorFromPoint(pt, 2)  # MONITOR_DEFAULTTONEAREST
            mi = MONITORINFO()
            mi.cbSize = ctypes.sizeof(MONITORINFO)
            if hmon and u32.GetMonitorInfoW(hmon, ctypes.byref(mi)):
                wx1, wy1, wx2, wy2 = mi.rcWork.left, mi.rcWork.top, mi.rcWork.right, mi.rcWork.bottom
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
                margin = int(10 * scale)
                target_x = max(wx1 + margin, min(cursor_x - pw // 2, wx2 - pw - margin))
                target_y = max(wy1 + margin, min(wy2 - ph - margin, cursor_y - ph - margin))

        self._hud_rect_phys = (target_x, target_y, target_x + pw, target_y + ph)
        self._hud_visible = True
        self._set_hud_visibility(True, self._hud_generation)

    def _start_hud_hover_watcher(self) -> None:
        if os.name != "nt":
            return

        generation = self._hud_generation

        def _watch() -> None:
            u32 = _GUI_U32
            outside_since = 0.0
            while self.running and self._hud_visible:
                time.sleep(0.09)
                if not self._hud_visible or generation != self._hud_generation:
                    break
                pt = wt.POINT()
                if not u32.GetCursorPos(ctypes.byref(pt)):
                    continue
                px, py = int(pt.x), int(pt.y)
                hx1, hy1, hx2, hy2 = self._hud_rect_phys
                tx, ty = self._tray_hover_xy

                pad = 20
                in_hud = (hx1 - pad) <= px <= (hx2 + pad) and (hy1 - pad) <= py <= (hy2 + pad)
                in_tray = abs(px - tx) <= 42 and abs(py - ty) <= 42
                # Safe corridor between tray icon and bottom of Mini HUD so moving mouse up into HUD never closes it
                in_bridge = (min(hx1, tx - 36) <= px <= max(hx2, tx + 36)) and (hy2 - 12 <= py <= max(hy2 + 64, ty + 24))

                now = time.monotonic()
                if in_hud or in_tray or in_bridge or (now - self._last_tray_hover_s) < 0.22:
                    outside_since = 0.0
                else:
                    if outside_since == 0.0:
                        outside_since = now
                    elif now - outside_since >= 0.30:
                        with self._hud_lock:
                            if generation != self._hud_generation:
                                break
                            if now - self._last_tray_hover_s >= 0.22:
                                self.hide_hud()
                                break
                            outside_since = 0.0

        threading.Thread(target=_watch, daemon=True).start()

    def quit_app(self) -> None:
        if not self.running:
            return
        self.running = False
        with self._capture_lock:
            self._close_session(int(time.time()*1000))
        self.probe.stop()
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

    def get_browser_extension_dir(self) -> Path:
        if getattr(sys, "frozen", False):
            cand = Path(sys.executable).resolve().parent / "browser_extension"
            if cand.is_dir():
                return cand
        for p in (self.res_dir / "browser_extension", Path(__file__).resolve().parent / "browser_extension"):
            if p.is_dir():
                return p
        return Path(__file__).resolve().parent / "browser_extension"

    def update_browser_event(self, payload):
        with self._browser_lock:
            self._browser_ext.add(payload, int(time.time()*1000))

    def get_browser_ext_snapshot(self):
        with self._browser_lock:
            snap = self._browser_ext.read(int(time.time()*1000), self._browser_fg, False)
        return {k: snap.get(k) for k in ("connected", "browser", "audible")} | {
            "ext_dir": str(self.get_browser_extension_dir())}

    def _describe_window(self, raw, now, foreground):
        exe, friendly, title, path = raw
        low = exe.lower()
        if low in {s.lower().strip() for s in self.cfg.get("blacklist_exes", [])}:
            return None
        ext = {}
        domain = page = icon = visit = ""
        if low in BROWSER_EXES:
            with self._browser_lock:
                ext = self._browser_ext.read(now, low, foreground)
            if ext.get("tab_id") == -1:
                return None
            if ext.get("connected"):
                domain = ext["domain"]
                title = ext["title"] or title
                page, icon = ext["url"], ext["fav_icon"]
                visit = str(ext.get("tab_id")) + ":" + (ext["navigation_id"] or page)
            else:
                domain = infer_domain_from_title(title)
                visit = title
            if is_domain_blacklisted(domain, set(self.cfg.get("blacklist_domains", []))):
                return None
        keywords = (*DEFAULT_PRIVACY_KEYWORDS, *self.cfg.get("blacklist_keywords", []))
        if raw[2] == "[隐私窗口已脱敏]" or any(k and k.lower() in (raw[2] + "\n" + title).lower() for k in keywords):
            title, domain, page, icon, visit = "[隐私窗口已脱敏]", "", "", "", ""
        return (exe, friendly, title[:140], path, domain, page, icon), visit, ext

    def _close_session(self, now_ms):
        if self.cur_app and now_ms > self.cur_start_ms:
            exe, friendly, title, path, domain, page, icon = self.cur_app
            if path:
                register_exe_path(exe, path)
            start = self.cur_start_ms
            while start < now_ms:
                day = datetime.fromtimestamp(start/1000)
                midnight = (day + timedelta(days=1)).replace(hour=0, minute=0, second=0, microsecond=0)
                end = min(now_ms, int(midnight.timestamp()*1000))
                self.stats_db.record_session(f"pc-{start}", exe, friendly, title, start, end,
                                             domain, page, icon, self._window_id, self._visit_id)
                start = end
            self._refresh_ram_snapshot()
        self.cur_app = None
        self.cur_start_ms = self._session_since = 0

    def _checkpoint_current_session(self, now_ms):
        if self.cur_app and now_ms > self.cur_start_ms:
            active, since = self.cur_app, self._session_since
            self._close_session(now_ms)
            self.cur_app, self._session_since = active, since
            self.cur_start_ms = now_ms

    def _stop_activity(self, now, code, label):
        self._close_session(now)
        self.state_code, self.state_label = code, label
        self.media_active = False
        self._candidate = None

    def _rollback_idle(self, now):
        cutoff = self._last_confirmed
        if (self.cur_app and self.cur_start_ms > cutoff) or (
            not self.cur_app and now - cutoff >= self.idle_cutoff_s * 1000
        ):
            self.stats_db.erase_since_ms(cutoff)
            self._refresh_ram_snapshot()
        self._close_session(cutoff)
        self._last_confirmed = now

    def _sample(self, now):
        if self._last_sample and (now < self._last_sample or now - self._last_sample > 8000):
            # Suspend, clock jump or a stalled collector: never bill the gap.
            self._stop_activity(self._last_sample, "idle", "等待恢复")
            self._last_confirmed = now
        self._last_sample = now
        if self.is_paused():
            self._stop_activity(now, "paused", "已暂停专注记录")
            self._last_confirmed = now
            return
        if self.paused_until_s:
            self.set_pause_minutes(0)
        self.is_locked = is_workstation_locked()
        if self.is_locked:
            self._stop_activity(now, "locked", "工作站已锁屏")
            self._last_confirmed = now
            return
        media = self.probe.snapshot()
        self.idle_s = min(get_idle_seconds(), max(0, now - media["gamepad_ms"])/1000)
        last_input = now - round(self.idle_s*1000)
        self._last_confirmed = max(self._last_confirmed, last_input)
        raw = get_foreground_app_detail()
        self._browser_fg = raw[0].lower() if raw and raw[0].lower() in BROWSER_EXES else ""
        described = self._describe_window(raw, now, True) if raw else None
        if not described:
            if raw:
                self._last_confirmed = now
            elif self.idle_s >= self.idle_cutoff_s:
                self._rollback_idle(now)
            self._stop_activity(now, "excluded" if raw else "idle",
                                "已排除记录" if raw else "当前无可记录窗口")
            return
        app, visit, ext = described
        exe = app[0].lower()
        wid = foreground_id()
        self.idle_cutoff_s = 900 if is_reading(exe, app[2]) else IDLE_CUTOFF_S
        limit = int(self.cfg.get("media_limit_min", 120)) * 60
        self.media_active = False
        if self.idle_s >= limit:
            self._stop_activity(now, "idle", "已达到无操作计时上限")
            return
        playing = is_playing(exe, app[4], ext, media, exe in BROWSER_EXES)
        # The companion has a separate activity track, independent of which
        # window owns the foreground (including a second visible player).
        labels = self.stats_db.annotations
        if labels is not None:
            if is_reading(exe, app[2]):
                labels.observe("reading", app)
            if media["gamepad_ms"] and 0 <= now - media["gamepad_ms"] < 2000:
                labels.observe("gamepad", app)
            if playing:
                labels.observe("media", app)
        if playing:
            self._last_confirmed = now
            self._candidate = None
            self.media_active = self.idle_s >= IDLE_CUTOFF_S
        else:
            candidates = []
            for other, window in media["visible"].items():
                if other == exe:
                    continue
                alt = self._describe_window(window, now, False)
                if alt and is_playing(other, alt[0][4], alt[2], media, other in BROWSER_EXES):
                    candidates.append((other, alt))
            if len(candidates) == 1:
                other, alt = candidates[0]
                key = (other, alt[1])
                if not self._candidate or self._candidate[0] != key:
                    self._candidate = (key, now)
                if labels is not None:
                    labels.observe("media", alt[0])
                    self._last_confirmed = now
                    self.media_active = self.idle_s >= IDLE_CUTOFF_S
                elif self.idle_s >= IDLE_CUTOFF_S:
                    if not self.cur_app or self._window_id != "video:" + other:
                        start = max(self._candidate[1], self._last_confirmed)
                        self._rollback_idle(now)
                        self.cur_start_ms = self._session_since = start
                    app, visit, ext = alt
                    wid = "video:" + other
                    self._last_confirmed = now
                    self.media_active = True
            else:
                self._candidate = None
            if not self.media_active and self.idle_s >= self.idle_cutoff_s:
                self._rollback_idle(now)
                self._stop_activity(now, "idle", "键鼠闲置，已停止计时")
                return
        if self.cur_app and (app != self.cur_app or visit != self._visit_id or wid != self._window_id):
            since = self._session_since if wid == self._window_id and visit == self._visit_id else now
            self._close_session(now)
            self._session_since = since
        if not self.cur_app:
            self.cur_start_ms = self.cur_start_ms or now
            self._session_since = self._session_since or now
        self.cur_app, self._window_id, self._visit_id = app, wid, visit
        self.state_code = "active"
        self.state_label = ("影音保活中 · " if self.media_active else "") + (app[4] or app[1])
        if now - self.cur_start_ms >= 15000:
            self._checkpoint_current_session(now)

    def _suspend(self):
        with self._capture_lock:
            now = int(time.time()*1000)
            self._stop_activity(now, "idle", "已休眠")
            self._last_confirmed = now

    def _upload_once(self):
        with self._upload_lock:
            cfg = self.cfg.copy()
            for start, end, binding in self.queue.pending_erases():
                try:
                    acknowledged = send_erase(cfg, start, end, binding)
                except (OSError, ValueError) as exc:
                    self.log.warning("Remote erase pending: %s", exc)
                    break
                if acknowledged:
                    self.queue.complete_erase(start, end)
                    self._pending_erases = len(self.queue.pending_erases())
                    self._journal_event.set()
            # A late reader/idle decision may still retract the most recent intervals.
            through = min(self._last_confirmed, int(time.time()*1000) - 300000)
            for _ in range(5):
                if not self.queue.peek_batch(1, through):
                    break
                if not flush_once(self.queue, cfg, self.log, through):
                    break
                self.last_sync_ok_str = datetime.now().strftime("%H:%M:%S")

    def _start_collector_worker(self):
        def worker(job, signal, interval):
            while self.running:
                try:
                    job()
                except Exception as exc:
                    self.log.warning("Background sync: %s", exc)
                signal.wait(interval)
                signal.clear()

        def journal():
            sync_local_journal_if_configured(self.cfg.copy(), self.log)

        def sample():
            last_hb = last_refresh = 0
            while self.running:
                try:
                    with self._capture_lock:
                        if not self.running:
                            break
                        now = int(time.time()*1000)
                        self._sample(now)
                        if now - last_hb >= 300000:
                            self.queue.enqueue(f"win-hb-{now}", "collector.status", now, {
                                "state": self.state_code, "queue_depth": self.queue.count(),
                                "idle_s": round(self.idle_s, 1)})
                            last_hb = now
                        if now - last_refresh >= 5000:
                            self._refresh_ram_snapshot()
                            last_refresh = now
                except Exception:
                    self.log.exception("Activity sampler failed")
                time.sleep(0.5)

        self.probe.start()
        threading.Thread(target=sample, daemon=True).start()
        threading.Thread(target=worker, args=(self._upload_once, self._sync_event, FLUSH_INTERVAL_S), daemon=True).start()
        threading.Thread(target=worker, args=(journal, self._journal_event, JOURNAL_SYNC_INTERVAL_S), daemon=True).start()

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

    def state_snapshot(self, hud=False):
        with self._capture_lock:
            now_ms = int(time.time() * 1000)
            today = datetime.now().strftime("%Y-%m-%d")
            if self._ram_today_date != today:
                self._refresh_ram_snapshot()
            midnight = int(datetime.now().replace(hour=0, minute=0, second=0, microsecond=0).timestamp()*1000)
            cur_dur = max(0, now_ms - max(midnight, self.cur_start_ms)) if (self.cur_app and self.cur_start_ms > 0) else 0
            rem_pause = max(0, int(self.paused_until_s - time.time())) if self.is_paused() else 0
            top_apps = [dict(a) for a in self._ram_top_apps]
            if self.cur_app and cur_dur > 0:
                cur_exe_low = self.cur_app[0].lower()
                matched = False
                for a in top_apps:
                    if a["exe"].lower() == cur_exe_low:
                        a["duration_ms"] = int(a["duration_ms"]) + cur_dur
                        matched = True
                        break
                if not matched:
                    top_apps.append({
                        "exe": self.cur_app[0],
                        "app_id": self.cur_app[0],
                        "app_name": self.cur_app[1],
                        "duration_ms": cur_dur,
                    })
                top_apps.sort(key=lambda x: x["duration_ms"], reverse=True)
            snapshot = {
                "ok": True,
                "version": APP_VERSION,
                "state_code": self.state_code,
                "state_label": self.state_label,
                "paused": self.is_paused(),
                "paused_rem_s": rem_pause,
                "idle_s": round(self.idle_s, 1),
                "idle_cutoff_s": self.idle_cutoff_s,
                "cur_app": {
                    "exe": self.cur_app[0],
                    "app_name": self.cur_app[1],
                    "win_title": self.cur_app[2],
                    "url_domain": self.cur_app[4],
                    "fav_icon": self.cur_app[6],
                    "cur_dur_ms": max(0, now_ms - self._session_since) if self._session_since else 0,
                }
                if self.cur_app
                else None,
                "browser_ext": self.get_browser_ext_snapshot(),
                "queue_depth": self._ram_queue_depth,
                "last_sync_ok": self.last_sync_ok_str,
                "today_total_ms": self._ram_today_base_ms + cur_dur,
                "switches_today": self._ram_today_switches,
                "top_apps_short": top_apps[:4],
                "is_maximized": self._is_maximized,
                "theme": self.cfg.get("theme", "light"),
                "daily_goal_hours": float(self.cfg.get("daily_goal_hours", 6.0)),
                "selected_icon": self.cfg.get("selected_icon", "01-xiaohei-timekeeper"),
                "server_configured": bool(self.cfg.get("private_url") and self.cfg.get("private_token")),
                "pending_nav": None if hud else self.pop_ui_nav(),
                "pending_remote_erases": self._pending_erases,
                "media_active": self.media_active,
            }
            return snapshot

    def _start_local_http_bridge(self) -> int:
        app_ref = self

        class BridgeHandler(BaseHTTPRequestHandler):
            def log_message(self, format: str, *args: Any) -> None:
                return  # Silent local bridge

            def _send_json(self, data: Any, status: int = 200, cors: bool = False) -> None:
                raw = json.dumps(data, ensure_ascii=False).encode("utf-8")
                self.send_response(status)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(raw)))
                self.send_header("Cache-Control", "no-store")
                if cors:
                    self.send_header("Access-Control-Allow-Origin", "*")
                    self.send_header("Access-Control-Allow-Methods", "POST, OPTIONS")
                    self.send_header("Access-Control-Allow-Headers", "Content-Type")
                self.end_headers()
                self.wfile.write(raw)

            def do_OPTIONS(self) -> None:
                parsed = urllib.parse.urlparse(self.path)
                if parsed.path == "/api/local/browser_event":
                    self.send_response(204)
                    self.send_header("Access-Control-Allow-Origin", "*")
                    self.send_header("Access-Control-Allow-Methods", "POST, OPTIONS")
                    self.send_header("Access-Control-Allow-Headers", "Content-Type")
                    self.end_headers()
                    return
                self.send_response(404)
                self.end_headers()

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
                    snapshot = app_ref.state_snapshot(hud=bool(qs.get("hud")))
                    self._send_json(snapshot)
                    return

                if path == "/api/local/pc_day":
                    d_str = (qs.get("date") or [datetime.now().strftime("%Y-%m-%d")])[0]
                    now_ms = int(time.time() * 1000)
                    dd = app_ref.stats_db.get_day_deep_dive(d_str, app_ref.cur_app, app_ref.cur_start_ms, now_ms,
                                                        app_ref._window_id, app_ref._visit_id)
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
                    jdir = jdir or str(app_ref.data_dir / "journals")
                    remote = {}
                    cfg = app_ref.cfg
                    if cfg.get("private_url") and cfg.get("private_token"):
                        try:
                            remote = fetch_journal(cfg, d_str)
                        except Exception:
                            app_ref.log.info("Journal offline: %s", d_str)
                    try:
                        self._send_json(journal_store.inspect_file(jdir, d_str, remote))
                    except (ValueError, OSError) as exc:
                        self._send_json({"ok": False, "error": str(exc)})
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

                if path == "/api/local/browser_event":
                    app_ref.update_browser_event(body)
                    self._send_json({"ok": True}, cors=True)
                    return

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
                    res = app_ref.erase_recent_minutes(mins, remote=body.get("remote") is True)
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
                        "media_limit_min",
                        "blacklist_exes",
                        "blacklist_keywords",
                        "blacklist_domains",
                    ):
                        if k in body:
                            app_ref.cfg[k] = body[k]
                    app_ref._save_cfg()
                    if body.get("theme") in ("light", "dark"):
                        for frame in (app_ref.main_hwnd, app_ref.hud_hwnd):
                            if frame:
                                _apply_frame_theme(frame, body["theme"])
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
                        with app_ref._upload_lock, app_ref._capture_lock:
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

                if path == "/api/local/blacklist_domain_add":
                    dom = str(body.get("domain", "")).lower().strip()
                    if dom:
                        cur_list = [str(x).lower().strip() for x in app_ref.cfg.get("blacklist_domains", []) if x]
                        if dom not in cur_list:
                            cur_list.append(dom)
                        app_ref.cfg["blacklist_domains"] = cur_list
                        app_ref._save_cfg()
                    self._send_json({"ok": True, "blacklist_domains": app_ref.cfg.get("blacklist_domains", [])})
                    return

                if path == "/api/local/select_icon":
                    slug = str(body.get("slug", "")).strip()
                    ok = app_ref.apply_candidate_icon(slug)
                    self._send_json({"ok": ok, "selected": app_ref.cfg.get("selected_icon")})
                    return

                if path == "/api/local/journal":
                    d_str = str(body.get("date") or datetime.now().strftime("%Y-%m-%d"))
                    jdir = (app_ref.cfg.get("journal_dir") or "").strip()
                    try:
                        res = journal_store.save(
                            jdir or str(app_ref.data_dir / "journals"), d_str,
                            str(body.get("handwritten") or ""), body.get("expected_revision", body.get("revision")),
                            body.get("auto_block", "")
                        )
                        if res["ok"] and not jdir:
                            app_ref.cfg["journal_dir"] = res["journal_dir"]
                            app_ref._save_cfg()
                    except (ValueError, OSError) as exc:
                        res = {"ok": False, "error": str(exc)}
                    self._send_json(res)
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
                    elif target == "browser_ext_dir":
                        edir = app_ref.get_browser_extension_dir()
                        if edir.is_dir():
                            try:
                                subprocess.run(["clip.exe"], input=str(edir).encode("utf-16le"), check=False)
                            except Exception:
                                pass
                            os.startfile(str(edir))
                        self._send_json({"ok": True, "ext_dir": str(edir)})
                        return
                    self._send_json({"ok": True})
                    return

                self._send_json({"error": "Unknown endpoint"}, 404)

        srv: Optional[ThreadingHTTPServer] = None
        for cand_port in (LOCAL_BRIDGE_PORT, LOCAL_BRIDGE_PORT + 1, 0):
            try:
                srv = ThreadingHTTPServer(("127.0.0.1", cand_port), BridgeHandler)
                break
            except OSError:
                continue
        if srv is None:
            srv = ThreadingHTTPServer(("127.0.0.1", 0), BridgeHandler)
        port = int(srv.server_address[1])
        self._bridge_server = srv
        threading.Thread(target=srv.serve_forever, daemon=True).start()
        return port

    # ── Lifecycle Entry ────────────────────────────────────────────────────────

    def run(self) -> None:
        import webview
        bridge = WindowJsBridge(self)
        base_url = f"http://127.0.0.1:{self.http_port}"

        self.main_win = webview.create_window(
            MAIN_WIN_TITLE,
            url=f"{base_url}/index.html",
            js_api=bridge,
            width=1260,
            height=820,
            min_size=MAIN_MIN_SIZE,
            frameless=True,
            easy_drag=False,
            hidden=self.start_minimized,
            background_color="#F6F7F9" if self.cfg.get("theme", "light") == "light" else "#090D16",
        )
        self.main_win.events.closing += self._on_main_closing

        self.hud_win = webview.create_window(
            HUD_WIN_TITLE,
            url=f"{base_url}/index.html?mode=hud",
            js_api=bridge,
            width=356,
            height=468,
            focus=False,
            resizable=False,
            frameless=True,
            easy_drag=False,
            on_top=True,
            hidden=True,
            background_color="#FFFFFF" if self.cfg.get("theme", "light") == "light" else "#0B101C",
        )

        def _on_started() -> None:
            time.sleep(0.15)
            self._ensure_hwnds()
            self.tray.start()
            self._start_collector_worker()
            self._start_wake_listener()

        profile = self.data_dir / "desktop_profile"
        profile.mkdir(parents=True, exist_ok=True)
        webview.start(_on_started, gui="edgechromium", debug=False,
                      private_mode=False, storage_path=str(profile))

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
        if ctypes.get_last_error() == 183:  # Already running -> pass URI & pop up window!
            _send_ipc_and_wake({"action": "wake", "uri": args.uri})
            return
        _keep_mutex_alive = mutex  # noqa: F841

    app = KnowMeDesktopApp(start_minimized=args.minimized, initial_uri=args.uri)
    app.run()


if __name__ == "__main__":
    main()
