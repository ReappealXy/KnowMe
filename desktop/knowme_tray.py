#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""KnowMe Windows Lightweight Background Screen-Focus Collector (Zero Third-Party Dependencies).

- Uses Win32 ctypes (GetForegroundWindow, QueryFullProcessImageNameW, GetLastInputInfo, OpenInputDesktop).
- Cuts off active focus after 5 minutes of keyboard/mouse idle or Windows Lock Screen.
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
import sys
import time
import urllib.error
import urllib.request
import uuid
from datetime import datetime
from pathlib import Path
from typing import Any, Dict, List, Optional, Tuple

APP_DIR = Path(os.environ.get("LOCALAPPDATA", str(Path.home()))) / "KnowMe"
CFG_PATH = APP_DIR / "desktop_config.json"
QUEUE_DB = APP_DIR / "pc_queue.db"
LOG_PATH = APP_DIR / "collector.log"

IDLE_CUTOFF_S = 300.0
POLL_INTERVAL_S = 2.0
CHECKPOINT_MAX_S = 120.0
FLUSH_INTERVAL_S = 20.0
JOURNAL_SYNC_INTERVAL_S = 900.0

LOCK_EXES = {"lockapp.exe", "logonui.exe", "scrnsave.scr"}
IGNORE_EXES = {"searchhost.exe", "shellexperiencehost.exe", "startmenuexperiencehost.exe"}
PRIVACY_TITLE_KEYWORDS = ("1password", "bitwarden", "keepass", "无痕", "incognito", "inprivate", "密码管理器")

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
}


class LASTINPUTINFO(ctypes.Structure):
    _fields_ = [("cbSize", wt.UINT), ("dwTime", wt.DWORD)]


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
    u32 = ctypes.windll.user32
    # DESKTOP_SWITCHDESKTOP = 0x0100
    hdesk = u32.OpenInputDesktop(0, False, 0x0100)
    if not hdesk:
        return True
    u32.CloseDesktop(hdesk)
    return False


def get_idle_seconds() -> float:
    u32 = ctypes.windll.user32
    k32 = ctypes.windll.kernel32
    lii = LASTINPUTINFO()
    lii.cbSize = ctypes.sizeof(LASTINPUTINFO)
    if not u32.GetLastInputInfo(ctypes.byref(lii)):
        return 0.0
    tick_now = k32.GetTickCount()
    elapsed_ms = (tick_now - lii.dwTime) & 0xFFFFFFFF
    return elapsed_ms / 1000.0


def get_foreground_app() -> Optional[Tuple[str, str, str]]:
    """Return (exe_basename, friendly_name, scrubbed_title) or None."""
    u32 = ctypes.windll.user32
    k32 = ctypes.windll.kernel32

    hwnd = u32.GetForegroundWindow()
    if not hwnd:
        return None

    pid = wt.DWORD(0)
    u32.GetWindowThreadProcessId(hwnd, ctypes.byref(pid))
    if not pid.value:
        return None

    # PROCESS_QUERY_LIMITED_INFORMATION = 0x1000
    hproc = k32.OpenProcess(0x1000, False, pid.value)
    exe_name = ""
    if hproc:
        try:
            buf = ctypes.create_unicode_buffer(1024)
            size = wt.DWORD(1024)
            if k32.QueryFullProcessImageNameW(hproc, 0, buf, ctypes.byref(size)):
                exe_name = os.path.basename(buf.value)
        finally:
            k32.CloseHandle(hproc)

    if not exe_name:
        return None

    low_exe = exe_name.lower()
    if low_exe in LOCK_EXES or low_exe in IGNORE_EXES:
        return None

    tlen = u32.GetWindowTextLengthW(hwnd)
    title = ""
    if tlen > 0:
        tbuf = ctypes.create_unicode_buffer(min(tlen + 2, 512))
        u32.GetWindowTextW(hwnd, tbuf, len(tbuf))
        title = tbuf.value.strip()

    if any(kw in title.lower() for kw in PRIVACY_TITLE_KEYWORDS):
        title = "[隐私窗口已脱敏]"
    elif len(title) > 120:
        title = title[:120]

    friendly = FRIENDLY_APP_NAMES.get(low_exe)
    if not friendly:
        stem = exe_name[:-4] if low_exe.endswith(".exe") else exe_name
        friendly = stem[:1].upper() + stem[1:] if stem else exe_name
    return exe_name, friendly, title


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

    def peek_batch(self, limit: int = 80) -> List[Dict[str, Any]]:
        conn = sqlite3.connect(str(self.db_path))
        try:
            rows = conn.execute(
                "SELECT event_id, kind, occurred_ms, payload_json FROM queue ORDER BY occurred_ms ASC LIMIT ?",
                (limit,),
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

    def count(self) -> int:
        conn = sqlite3.connect(str(self.db_path))
        try:
            return int(conn.execute("SELECT COUNT(*) FROM queue").fetchone()[0])
        finally:
            conn.close()


def flush_once(queue: LocalEventQueue, cfg: Dict[str, Any], log: logging.Logger) -> bool:
    events = queue.peek_batch(80)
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

    sig = hashlib.sha1(",".join(e["event_id"] for e in events).encode("utf-8")).hexdigest()[:20]
    body = json.dumps(
        {
            "schema_version": 1,
            "batch_id": f"win-{sig}",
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
                    queue.delete_ids([e["event_id"] for e in events])
                    return True
        except Exception as exc:
            log.warning("Upload to %s failed: %s", url, exc)
    return False


def sync_local_journal_if_configured(cfg: Dict[str, Any], log: logging.Logger) -> None:
    jdir = cfg.get("journal_dir", "").strip()
    priv_url = cfg.get("private_url", "").strip().rstrip("/")
    priv_tok = cfg.get("private_token", "").strip()
    if not (jdir and priv_url and priv_tok):
        return

    today = datetime.now().strftime("%Y-%m-%d")
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    req = urllib.request.Request(
        f"{priv_url}/api/v1/journal/{today}?fmt=json",
        headers={"X-Token": priv_tok},
    )
    try:
        with opener.open(req, timeout=15) as resp:
            data = json.loads(resp.read().decode("utf-8"))
        auto_block = data.get("auto_block", "")
        if not auto_block:
            return

        target_dir = Path(jdir)
        if not target_dir.is_dir():
            return
        target_file = target_dir / f"{today}.md"
        auto_start = "<!-- KNOWME:AUTO:START -->"
        auto_end = "<!-- KNOWME:AUTO:END -->"

        if target_file.is_file():
            existing = target_file.read_text(encoding="utf-8")
            i1, i2 = existing.find(auto_start), existing.find(auto_end)
            if 0 <= i1 < i2:
                merged = existing[:i1].rstrip("\n") + "\n\n" + auto_block + "\n\n" + existing[i2 + len(auto_end) :].lstrip("\n")
            else:
                lines = existing.splitlines()
                if lines and lines[0].startswith("# "):
                    merged = lines[0] + "\n\n" + auto_block + "\n\n" + "\n".join(lines[1:]).lstrip("\n")
                else:
                    merged = auto_block + "\n\n" + existing
            target_file.write_text(merged, encoding="utf-8")
        else:
            target_file.write_text(data.get("markdown", ""), encoding="utf-8")
    except Exception as exc:
        log.warning("Local journal sync skipped: %s", exc)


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

    cfg = json.loads(CFG_PATH.read_text(encoding="utf-8"))
    queue = LocalEventQueue(QUEUE_DB)

    cur_app: Optional[Tuple[str, str, str]] = None
    cur_start_ms: int = 0
    last_flush = 0.0
    last_hb = 0.0
    last_journal = 0.0

    def _close_session(now_ms: int) -> None:
        nonlocal cur_app, cur_start_ms
        if cur_app is not None and now_ms - cur_start_ms >= 1500:
            exe_name, friendly, title = cur_app
            ev_id = f"pc-{cur_start_ms}"
            queue.enqueue(
                ev_id,
                "pc.focus",
                cur_start_ms,
                {
                    "exe": exe_name,
                    "app_name": friendly,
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
            active_app = None if (locked or idle_s >= IDLE_CUTOFF_S) else get_foreground_app()

            if active_app is None:
                _close_session(now_ms)
            else:
                # Match by (exe, friendly_name) so minor tab title changes within same app don't fragment,
                # or update latest title while keeping session clean; checkpoint every 120s for live dashboard!
                if cur_app is None:
                    cur_app = active_app
                    cur_start_ms = now_ms
                elif (cur_app[0], cur_app[1]) != (active_app[0], active_app[1]):
                    _close_session(now_ms)
                    cur_app = active_app
                    cur_start_ms = now_ms
                else:
                    # Same app still focused: keep freshest non-empty title & checkpoint every 120s
                    if active_app[2]:
                        cur_app = active_app
                    if (now_ms - cur_start_ms) >= int(CHECKPOINT_MAX_S * 1000):
                        # Upsert growing session with same event_id (pc-{cur_start_ms}) or roll segment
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
    ap.add_argument("--write-url", default="https://rexy-ser.tail290f9e.ts.net")
    ap.add_argument("--fallback-write-url", default="")
    ap.add_argument("--token", default="", help="Device token for win-mainpc")
    ap.add_argument("--private-url", default="http://172.16.2.13:8091")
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
