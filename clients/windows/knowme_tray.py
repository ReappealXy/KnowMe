#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""KnowMe Windows Lightweight Background Screen-Focus Collector & Local Persistence Engine.

- Uses Win32 ctypes (GetForegroundWindow, QueryFullProcessImageNameW, GetLastInputInfo, OpenInputDesktop).
- Cuts off active focus after 5 minutes of keyboard/mouse idle or Windows Lock Screen.
- Supports user-configurable Privacy Blacklist (excluded executables & title keywords) + Privacy Time Eraser.
- Persists events to %LOCALAPPDATA%\\KnowMe\\pc_queue.db (outside Git repo) and batch-uploads to KnowMe write gateway.
- Periodically updates local handwritten-safe daily Markdown journal if configured.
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
from contextlib import closing
import sys
import time
import urllib.error
import urllib.request
import winreg
import journal_store
from datetime import datetime
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

BOOTSTRAP_DIR = Path(os.environ.get("LOCALAPPDATA", str(Path.home()))) / "KnowMe"
BOOTSTRAP_FILE = BOOTSTRAP_DIR / "bootstrap.json"
KNOWME_REG_KEY = r"Software\KnowMe"


def resolve_data_dir() -> Path:
    """Resolve user-customizable local data & cache directory (env -> bootstrap.json -> HKCU registry -> default)."""
    env_p = os.environ.get("KNOWME_DATA_DIR", "").strip()
    if env_p:
        return Path(env_p)
    if BOOTSTRAP_FILE.is_file():
        try:
            b = json.loads(BOOTSTRAP_FILE.read_text(encoding="utf-8-sig"))
            dp = str(b.get("data_dir") or "").strip()
            if dp:
                return Path(dp)
        except Exception:
            pass
    if os.name == "nt":
        try:
            with winreg.OpenKey(winreg.HKEY_CURRENT_USER, KNOWME_REG_KEY, 0, winreg.KEY_READ) as k:
                val, _ = winreg.QueryValueEx(k, "DataDir")
                if val and str(val).strip():
                    return Path(str(val).strip())
        except Exception:
            pass
    return BOOTSTRAP_DIR


def save_custom_data_dir_pointer(new_dir: Path) -> None:
    BOOTSTRAP_DIR.mkdir(parents=True, exist_ok=True)
    resolved = str(new_dir.resolve())
    BOOTSTRAP_FILE.write_text(json.dumps({"data_dir": resolved}, ensure_ascii=False, indent=2), encoding="utf-8")
    if os.name == "nt":
        try:
            with winreg.CreateKey(winreg.HKEY_CURRENT_USER, KNOWME_REG_KEY) as k:
                winreg.SetValueEx(k, "DataDir", 0, winreg.REG_SZ, resolved)
        except Exception:
            pass


APP_DIR = resolve_data_dir()
CFG_PATH = APP_DIR / "desktop_config.json"
QUEUE_DB = APP_DIR / "pc_queue.db"
LOG_PATH = APP_DIR / "collector.log"
ICON_CACHE_DIR = APP_DIR / "icon_cache"
IPC_CMD_PATH = BOOTSTRAP_DIR / "ipc_command.json"

IDLE_CUTOFF_S = 300.0
POLL_INTERVAL_S = 2.0
CHECKPOINT_MAX_S = 120.0
FLUSH_INTERVAL_S = 20.0
JOURNAL_SYNC_INTERVAL_S = 900.0

LOCK_EXES = {"lockapp.exe", "logonui.exe", "scrnsave.scr"}
IGNORE_EXES = {"searchhost.exe", "shellexperiencehost.exe", "startmenuexperiencehost.exe"}
DEFAULT_PRIVACY_KEYWORDS = ("1password", "bitwarden", "keepass", "无痕", "incognito", "inprivate", "密码管理器")

FRIENDLY_APP_NAMES = {
    "antigravity.exe": "Antigravity",
    "code.exe": "VS Code",
    "cursor.exe": "Cursor",
    "chrome.exe": "Google Chrome",
    "msedge.exe": "Microsoft Edge",
    "firefox.exe": "Firefox",
    "wechat.exe": "微信",
    "weixin.exe": "微信",
    "telegram.exe": "Telegram",
    "qq.exe": "QQ",
    "feishu.exe": "飞书",
    "dingtalk.exe": "钉钉",
    "windowsterminal.exe": "Windows Terminal",
    "powershell.exe": "PowerShell",
    "pwsh.exe": "PowerShell",
    "cmd.exe": "命令提示符",
    "explorer.exe": "资源管理器",
    "obsidian.exe": "Obsidian",
    "notion.exe": "Notion",
    "wps.exe": "WPS Office",
    "winword.exe": "Word",
    "excel.exe": "Excel",
    "powerpnt.exe": "PowerPoint",
    "potplayer64.exe": "PotPlayer",
    "potplayermini64.exe": "PotPlayer",
    "cloudmusic.exe": "网易云音乐",
    "qqmusic.exe": "QQ音乐",
    "knowme.exe": "KnowMe",
}


class LASTINPUTINFO(ctypes.Structure):
    _fields_ = [("cbSize", wt.UINT), ("dwTime", wt.DWORD)]


_TRAY_U32 = ctypes.WinDLL("user32", use_last_error=True) if os.name == "nt" else None
_TRAY_K32 = ctypes.WinDLL("kernel32", use_last_error=True) if os.name == "nt" else None


def _configure_tray_win32_types() -> None:
    if os.name != "nt":
        return
    u32 = _TRAY_U32
    k32 = _TRAY_K32
    u32.OpenInputDesktop.argtypes = [wt.DWORD, wt.BOOL, wt.DWORD]
    u32.OpenInputDesktop.restype = wt.HANDLE
    u32.CloseDesktop.argtypes = [wt.HANDLE]
    u32.CloseDesktop.restype = wt.BOOL
    u32.GetForegroundWindow.argtypes = []
    u32.GetForegroundWindow.restype = wt.HWND
    u32.GetWindowThreadProcessId.argtypes = [wt.HWND, ctypes.POINTER(wt.DWORD)]
    u32.GetWindowThreadProcessId.restype = wt.DWORD
    u32.GetWindowTextLengthW.argtypes = [wt.HWND]
    u32.GetWindowTextLengthW.restype = ctypes.c_int
    u32.GetWindowTextW.argtypes = [wt.HWND, wt.LPWSTR, ctypes.c_int]
    u32.GetWindowTextW.restype = ctypes.c_int
    k32.OpenProcess.argtypes = [wt.DWORD, wt.BOOL, wt.DWORD]
    k32.OpenProcess.restype = wt.HANDLE
    k32.QueryFullProcessImageNameW.argtypes = [wt.HANDLE, wt.DWORD, wt.LPWSTR, ctypes.POINTER(wt.DWORD)]
    k32.QueryFullProcessImageNameW.restype = wt.BOOL
    k32.CloseHandle.argtypes = [wt.HANDLE]
    k32.CloseHandle.restype = wt.BOOL


_configure_tray_win32_types()


def _setup_logging() -> logging.Logger:
    APP_DIR.mkdir(parents=True, exist_ok=True)
    log = logging.getLogger("knowme.win")
    log.setLevel(logging.INFO)
    if not log.handlers:
        fh = logging.FileHandler(LOG_PATH, encoding="utf-8")
        fh.setFormatter(logging.Formatter("%(asctime)s [%(levelname)s] %(message)s"))
        log.addHandler(fh)
    return log


def acquire_single_instance_mutex() -> Optional[int]:
    if os.name != "nt":
        return 1
    k32 = ctypes.windll.kernel32
    handle = k32.CreateMutexW(None, False, "Local\\KnowMeWindowsCollectorSingleton")
    last_err = k32.GetLastError()
    if last_err == 183:  # ERROR_ALREADY_EXISTS
        return None
    return handle


def is_workstation_locked() -> bool:
    u32 = _TRAY_U32
    hdesk = u32.OpenInputDesktop(0, False, 0x0100)
    if not hdesk:
        return True
    u32.CloseDesktop(hdesk)
    return False


def get_idle_seconds() -> float:
    u32 = _TRAY_U32
    k32 = _TRAY_K32
    lii = LASTINPUTINFO()
    lii.cbSize = ctypes.sizeof(LASTINPUTINFO)
    if not u32.GetLastInputInfo(ctypes.byref(lii)):
        return 0.0
    tick_now = k32.GetTickCount()
    elapsed_ms = (tick_now - lii.dwTime) & 0xFFFFFFFF
    return elapsed_ms / 1000.0


def get_foreground_app_detail(
    blacklist_exes: Optional[Set[str]] = None,
    extra_privacy_keywords: Optional[List[str]] = None,
) -> Optional[Tuple[str, str, str, str]]:
    """Return (exe_basename, friendly_name, scrubbed_title, full_exe_path) or None."""
    u32 = _TRAY_U32
    k32 = _TRAY_K32

    hwnd = u32.GetForegroundWindow()
    if not hwnd:
        return None

    pid = wt.DWORD(0)
    u32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
    if not pid.value:
        return None

    hproc = k32.OpenProcess(0x1000, False, pid.value)
    exe_name = ""
    full_path = ""
    if hproc:
        try:
            buf = ctypes.create_unicode_buffer(1024)
            size = wt.DWORD(1024)
            if k32.QueryFullProcessImageNameW(hproc, 0, buf, ctypes.byref(size)):
                full_path = buf.value
                exe_name = os.path.basename(full_path)
        finally:
            k32.CloseHandle(hproc)

    if not exe_name:
        return None

    low_exe = exe_name.lower()
    if low_exe in LOCK_EXES or low_exe in IGNORE_EXES:
        return None
    if blacklist_exes and low_exe in blacklist_exes:
        return None

    tlen = u32.GetWindowTextLengthW(hwnd)
    title = ""
    if tlen > 0:
        tbuf = ctypes.create_unicode_buffer(min(tlen + 2, 512))
        u32.GetWindowTextW(hwnd, tbuf, len(tbuf))
        title = tbuf.value.strip()

    # Ignore internal KnowMe tray popover flash
    if low_exe in ("knowme.exe", "python.exe", "pythonw.exe") and title == "KnowMe Quick HUD":
        return None

    priv_kws = list(DEFAULT_PRIVACY_KEYWORDS)
    if extra_privacy_keywords:
        priv_kws.extend(k.lower().strip() for k in extra_privacy_keywords if k and k.strip())

    if title and any(kw in title.lower() for kw in priv_kws):
        title = "[隐私窗口已脱敏]"
    elif len(title) > 140:
        title = title[:140]

    friendly = FRIENDLY_APP_NAMES.get(low_exe)
    if not friendly:
        stem = exe_name[:-4] if low_exe.endswith(".exe") else exe_name
        friendly = stem[:1].upper() + stem[1:] if stem else exe_name
    return exe_name, friendly, title, full_path


def foreground_id():
    return str(_TRAY_U32.GetForegroundWindow() or 0)


def get_foreground_app() -> Optional[Tuple[str, str, str]]:
    """Backward-compatible 3-tuple wrapper."""
    det = get_foreground_app_detail()
    if not det:
        return None
    return det[0], det[1], det[2]


class LocalEventQueue:
    def __init__(self, db_path: Path):
        self.db_path = db_path
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        conn = sqlite3.connect(str(self.db_path))
        try:
            conn.execute("PRAGMA journal_mode=WAL;")
            conn.execute(
                """CREATE TABLE IF NOT EXISTS queue(
                    event_id TEXT PRIMARY KEY,
                    kind TEXT NOT NULL,
                    occurred_ms INTEGER NOT NULL,
                    payload_json TEXT NOT NULL
                )"""
            )
            conn.execute("""CREATE TABLE IF NOT EXISTS erase_requests(
                start_ms INTEGER, end_ms INTEGER, binding TEXT, PRIMARY KEY(start_ms,end_ms))""")
            conn.commit()
        finally:
            conn.close()

    def enqueue(self, event_id: str, kind: str, occurred_ms: int, payload: Dict[str, Any]) -> None:
        conn = sqlite3.connect(str(self.db_path))
        try:
            conn.execute(
                "INSERT OR REPLACE INTO queue(event_id, kind, occurred_ms, payload_json) VALUES (?,?,?,?)",
                (event_id, kind, occurred_ms, json.dumps(payload, ensure_ascii=False)),
            )
            conn.commit()
        finally:
            conn.close()

    def peek_batch(self, limit: int = 80, through_ms: int = 2**62) -> List[Dict[str, Any]]:
        conn = sqlite3.connect(str(self.db_path))
        try:
            rows = conn.execute(
                """SELECT event_id, kind, occurred_ms, payload_json FROM queue
                   WHERE kind != 'pc.focus' OR json_extract(payload_json,'$.end_ms') <= ?
                   ORDER BY occurred_ms ASC LIMIT ?""", (through_ms, limit),
            ).fetchall()
            return [
                {
                    "event_id": r[0],
                    "kind": r[1],
                    "occurred_ms": r[2],
                    "tz": "Asia/Shanghai",
                    "payload": json.loads(r[3]),
                }
                for r in rows
            ]
        finally:
            conn.close()

    def delete_ids(self, ids: List[str]) -> None:
        if not ids:
            return
        conn = sqlite3.connect(str(self.db_path))
        try:
            q = ",".join("?" for _ in ids)
            conn.execute(f"DELETE FROM queue WHERE event_id IN ({q})", ids)
            conn.commit()
        finally:
            conn.close()

    @staticmethod
    def trim(conn, cutoff_ms):
        removed = conn.execute("DELETE FROM queue WHERE kind='pc.focus' AND occurred_ms>=?", (cutoff_ms,)).rowcount
        trimmed = conn.execute("""UPDATE queue SET payload_json=json_set(payload_json,'$.end_ms',?)
            WHERE kind='pc.focus' AND occurred_ms<? AND json_extract(payload_json,'$.end_ms')>?""",
            (cutoff_ms, cutoff_ms, cutoff_ms)).rowcount
        return removed + trimmed

    def pending_erases(self):
        with closing(sqlite3.connect(self.db_path)) as conn, conn:
            return conn.execute("SELECT start_ms,end_ms,binding FROM erase_requests ORDER BY end_ms").fetchall()

    def complete_erase(self, start, end):
        with closing(sqlite3.connect(self.db_path)) as conn, conn:
            conn.execute("DELETE FROM erase_requests WHERE start_ms=? AND end_ms=?", (start, end))

    def count(self) -> int:
        conn = sqlite3.connect(str(self.db_path))
        try:
            return int(conn.execute("SELECT COUNT(*) FROM queue").fetchone()[0])
        finally:
            conn.close()


def flush_once(queue: LocalEventQueue, cfg: Dict[str, Any], log: logging.Logger,
               through_ms: int = 2**62) -> bool:
    events = queue.peek_batch(80, through_ms)
    if not events:
        return True

    token = cfg.get("device_token", "").strip()
    endpoints = [
        u.strip().rstrip("/")
        for u in (cfg.get("write_url", ""), cfg.get("fallback_write_url", ""))
        if u and u.strip()
    ]
    if not token or not endpoints:
        return False

    sig = hashlib.sha256(json.dumps(events, sort_keys=True).encode()).hexdigest()[:24]
    batch_id = f"win-{sig}"
    ids = [event["event_id"] for event in events]
    body = json.dumps(
        {
            "schema_version": 1,
            "batch_id": batch_id,
            "sent_at_ms": int(time.time() * 1000),
            "events": events,
        },
        ensure_ascii=False,
    ).encode("utf-8")

    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    for base in endpoints:
        url = f"{base}/api/v1/ingest/batch"
        req = urllib.request.Request(
            url,
            data=body,
            method="POST",
            headers={
                "Authorization": f"Bearer {token}",
                "Content-Type": "application/json",
            },
        )
        try:
            with opener.open(req, timeout=8) as resp:
                if 200 <= resp.status < 300:
                    # A proxy may reply with an HTML login page or a generic
                    # HTTP 200. Only the exact server receipt releases a batch.
                    receipt = json.loads(resp.read())
                    if (not isinstance(receipt, dict) or receipt.get("ok") is not True
                            or receipt.get("batch_id") != batch_id
                            or set(receipt.get("accepted_ids", [])) != set(ids)):
                        log.warning("Unconfirmed PC upload, keeping the batch for retry")
                        continue
                    queue.delete_ids(ids)
                    return True
        except Exception as exc:
            log.warning("Upload to %s failed: %s", url, exc)
    return False


def erase_binding(cfg):
    base = cfg.get("private_url", "").strip().rstrip("/")
    device = cfg.get("device_token", "").strip()
    return hashlib.sha256((base + "\n" + device).encode()).hexdigest() if base and device else ""


def send_erase(cfg, start, end, binding):
    if not binding or binding != erase_binding(cfg):
        return False
    base = cfg["private_url"].strip().rstrip("/")
    req = urllib.request.Request(
        base + "/api/v1/pc/erase",
        data=json.dumps(dict(start_ms=start, end_ms=end, device_token=cfg["device_token"].strip())).encode(),
        headers={"X-Token": cfg["private_token"], "Content-Type": "application/json"})
    with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req, timeout=10) as resp:
        result = json.loads(resp.read().decode("utf-8"))
        return result.get("ok") is True and not result.get("journal_refresh_errors")


def fetch_journal(cfg, day):
    day = datetime.strptime(day, "%Y-%m-%d").date().isoformat()
    base = cfg["private_url"].strip().rstrip("/")
    req = urllib.request.Request(f"{base}/api/v1/journal/{day}?fmt=json",
                                 headers={"X-Token": cfg["private_token"]})
    with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req, timeout=10) as resp:
        return json.loads(resp.read().decode("utf-8"))


def sync_local_journal_if_configured(cfg, log, day=None):
    jdir = cfg.get("journal_dir", "").strip()
    if not (jdir and cfg.get("private_url") and cfg.get("private_token")):
        return None
    day = day or datetime.now().strftime("%Y-%m-%d")
    try:
        return journal_store.refresh(jdir, day, fetch_journal(cfg, day))
    except Exception as exc:
        log.warning("Local journal sync skipped: %s", exc)
        return None


def install_startup_vbs() -> Path:
    startup_dir = Path(os.environ["APPDATA"]) / "Microsoft" / "Windows" / "Start Menu" / "Programs" / "Startup"
    startup_dir.mkdir(parents=True, exist_ok=True)
    py_exe = Path(sys.executable)
    pyw = py_exe.with_name("pythonw.exe")
    runner = pyw if pyw.is_file() else py_exe
    script = Path(__file__).resolve()
    vbs_path = startup_dir / "KnowMeCollector.vbs"
    vbs_content = (
        'Set WshShell = CreateObject("WScript.Shell")\r\n'
        f'WshShell.Run """{runner}"" ""{script}""", 0, False\r\n'
    )
    vbs_path.write_text(vbs_content, encoding="mbcs")
    return vbs_path


def run_collector_loop(log: logging.Logger) -> None:
    if not CFG_PATH.is_file():
        log.error("Missing config at %s. Run with --init-config first.", CFG_PATH)
        sys.exit(1)

    cfg = json.loads(CFG_PATH.read_text(encoding="utf-8-sig"))
    queue = LocalEventQueue(QUEUE_DB)

    cur_app: Optional[Tuple[str, str, str, str]] = None
    cur_start_ms: int = 0
    last_flush = 0.0
    last_hb = 0.0
    last_journal = 0.0

    def _close_session(now_ms: int) -> None:
        nonlocal cur_app, cur_start_ms
        if cur_app is not None and now_ms - cur_start_ms >= 1500:
            exe_name, friendly, title, _full = cur_app
            ev_id = f"pc-{cur_start_ms}"
            queue.enqueue(
                ev_id,
                "pc.focus",
                cur_start_ms,
                {
                    "exe": exe_name,
                    "app_name": friendly,
                    "win_title": title,
                    "window_title": title,
                    "start_ms": cur_start_ms,
                    "end_ms": now_ms,
                },
            )
        cur_app = None
        cur_start_ms = 0

    log.info("KnowMe Windows Collector started (PID=%s)", os.getpid())
    while True:
        now_s = time.time()
        now_ms = int(now_s * 1000)
        try:
            locked = is_workstation_locked()
            idle_s = get_idle_seconds()
            bl_exes = {str(x).lower().strip() for x in cfg.get("blacklist_exes", []) if x}
            bl_kws = [str(x) for x in cfg.get("blacklist_keywords", []) if x]
            active_app = (
                None
                if (locked or idle_s >= IDLE_CUTOFF_S)
                else get_foreground_app_detail(bl_exes, bl_kws)
            )

            if active_app is None:
                _close_session(now_ms)
            else:
                if cur_app is None:
                    cur_app = active_app
                    cur_start_ms = now_ms
                elif (cur_app[0], cur_app[1]) != (active_app[0], active_app[1]):
                    _close_session(now_ms)
                    cur_app = active_app
                    cur_start_ms = now_ms
                else:
                    if active_app[2]:
                        cur_app = active_app
                    if (now_ms - cur_start_ms) >= int(CHECKPOINT_MAX_S * 1000):
                        _close_session(now_ms)
                        cur_app = active_app
                        cur_start_ms = now_ms

            if now_s - last_hb >= 300.0:
                state = "locked_or_idle" if active_app is None else "active_focus"
                queue.enqueue(
                    f"win-hb-{now_ms}",
                    "collector.status",
                    now_ms,
                    {"state": state, "queue_depth": queue.count(), "idle_s": round(idle_s, 1)},
                )
                last_hb = now_s

            if now_s - last_flush >= FLUSH_INTERVAL_S:
                flush_once(queue, cfg, log)
                last_flush = now_s

            if now_s - last_journal >= JOURNAL_SYNC_INTERVAL_S:
                sync_local_journal_if_configured(cfg, log)
                last_journal = now_s

        except Exception as exc:
            log.exception("Collector loop error: %s", exc)

        time.sleep(POLL_INTERVAL_S)


def main() -> None:
    ap = argparse.ArgumentParser(description="KnowMe Windows Single Background Collector")
    ap.add_argument("--init-config", action="store_true", help="Write local %LOCALAPPDATA%\\KnowMe\\desktop_config.json")
    ap.add_argument("--write-url", default="https://your-knowme-host.ts.net")
    ap.add_argument("--fallback-write-url", default="")
    ap.add_argument("--token", default="", help="Device write token")
    ap.add_argument("--private-url", default="http://127.0.0.1:8091")
    ap.add_argument("--private-token", default="")
    ap.add_argument("--journal-dir", default="")
    ap.add_argument("--install-startup", action="store_true", help="Install silent Windows Startup VBS shortcut")
    args = ap.parse_args()

    log = _setup_logging()
    if args.init_config:
        APP_DIR.mkdir(parents=True, exist_ok=True)
        cfg = {
            "write_url": args.write_url,
            "fallback_write_url": args.fallback_write_url,
            "device_token": args.token,
            "private_url": args.private_url,
            "private_token": args.private_token,
            "journal_dir": args.journal_dir,
        }
        CFG_PATH.write_text(json.dumps(cfg, ensure_ascii=False, indent=2), encoding="utf-8")
        print(f"Saved config to {CFG_PATH}")
        if args.install_startup:
            vbs = install_startup_vbs()
            print(f"Installed startup launcher: {vbs}")
        return

    if args.install_startup:
        vbs = install_startup_vbs()
        print(f"Installed startup launcher: {vbs}")
        return

    mutex = acquire_single_instance_mutex()
    if mutex is None:
        print("KnowMe Windows Collector is already running.")
        return
    run_collector_loop(log)


if __name__ == "__main__":
    main()
