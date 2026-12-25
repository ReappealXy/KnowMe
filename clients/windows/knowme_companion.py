"""KnowMe 3 desktop companion.

Only the browser extension uses loopback HTTP. The Tauri host owns the child
and exchanges newline-delimited UTF-8 JSON over its inherited pipes. Closing
stdin finalizes open intervals. No browser, tray or desktop window is created.
"""
from __future__ import annotations

import ctypes
from datetime import datetime
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import logging
import os
from pathlib import Path
import re
import sys
import tempfile
import threading
import time
import urllib.error
from urllib.parse import parse_qs, urlsplit
import urllib.request
import webbrowser

# knowme_tray resolves its storage paths at import time. Self-test mode must
# never discover the installed database, custom directory or live credentials.
SELF_TEST = __name__ == "__main__" and "--self-test" in sys.argv
if SELF_TEST:
    _test_dir = tempfile.TemporaryDirectory(prefix="knowme-companion-")
    os.environ["KNOWME_DATA_DIR"] = _test_dir.name
    os.environ["LOCALAPPDATA"] = _test_dir.name

from activity_annotations import ActivityAnnotations
from map_layer import MapLayer
import journal_store
import knowme_gui as gui
from knowme_tray import _setup_logging, resolve_data_dir

CONFIG_TEXT = {"write_url", "fallback_write_url", "private_url", "device_token", "private_token", "journal_dir"}
CONFIG_LISTS = {"blacklist_exes", "blacklist_domains", "blacklist_keywords"}
DAY = r"[0-9]{4}-[0-9]{2}-[0-9]{2}"
READ_REMOTE = re.compile(
    rf"(?:day/{DAY}|track/{DAY}|journal/{DAY}|mobile-journal/{DAY}|map/background|places|trends|ui_config|status"
    rf"|llm/config|mihealth/status|mihealth/dates|mihealth/browser/view)"
)
WRITE_REMOTE = re.compile(
    rf"(?:recompute/{DAY}|journal/{DAY}|mobile-journal/{DAY}|places|overrides|llm/config|llm/test"
    rf"|mihealth/sync|mihealth/browser/start|mihealth/browser/click)"
)


def fail(error, **extra):
    return dict(ok=False, error=error, **extra)


def start_extension_listener(app, port=gui.LOCAL_BRIDGE_PORT):
    """Accept only browser reports. Never expose the config or journals here."""
    class ExtensionHandler(BaseHTTPRequestHandler):
        def log_message(self, *args):
            pass

        def _valid_path(self):
            origin = self.headers.get("Origin")
            if self.path != "/api/local/browser_event":
                self.send_error(404)
                return False
            if origin and urlsplit(origin).scheme not in ("chrome-extension", "moz-extension"):
                self.send_error(403)
                return False
            return True

        def _reply(self):
            self.send_response(200)
            if origin := self.headers.get("Origin"):
                self.send_header("Access-Control-Allow-Origin", origin)
                self.send_header("Access-Control-Allow-Methods", "POST,OPTIONS")
                self.send_header("Access-Control-Allow-Headers", "Content-Type")
            self.send_header("Content-Type", "application/json")
            self.end_headers()
            self.wfile.write(b'{"ok":true}')

        def do_OPTIONS(self):
            if self._valid_path():
                self._reply()

        def do_POST(self):
            if not self._valid_path():
                return
            try:
                length = int(self.headers.get("Content-Length", "0"))
                if not 0 < length <= 65536 or self.headers.get_content_type() != "application/json":
                    self.send_error(400)
                    return
                report = json.loads(self.rfile.read(length).decode("utf-8"))
                if not isinstance(report, dict):
                    raise ValueError()
                app.update_browser_event(report)
            except (ValueError, TypeError, OverflowError):
                self.send_error(400)
                return
            self._reply()

    server = ThreadingHTTPServer(("127.0.0.1", port), ExtensionHandler)
    threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.1}, daemon=True).start()
    return server


class Companion(gui.KnowMeDesktopApp):
    def __init__(self, data_dir, *, offline=False):
        self.offline = offline
        self._map_layer = None
        self.log = logging.getLogger("knowme.test") if offline else _setup_logging()
        self.tray = self.main_win = self.main_hwnd = self._bridge_server = None
        self._is_maximized = False
        self._init_collection(data_dir)
        self.stats_db.annotations = ActivityAnnotations(self.queue_db_path)

    def start(self):
        if self.offline:
            return
        try:
            self._bridge_server = start_extension_listener(self)
        except OSError:
            self.log.warning("Browser extension listener unavailable on port %d", gui.LOCAL_BRIDGE_PORT)
        self._start_collector_worker()

    def close(self):
        self._close_map()
        self.running = False
        self._sync_event.set()
        self._journal_event.set()
        with self._capture_lock:
            now = int(time.time() * 1000)
            if self._last_sample and not 0 <= now - self._last_sample <= 8000:
                now = self._last_sample
            self._close_session(now)
            self.stats_db.annotations.tick(now, stop=True)
        self.probe.stop()
        if self._bridge_server:
            self._bridge_server.shutdown()
            self._bridge_server.server_close()

    def _ensure_hwnds(self):
        # The native folder picker may run without an owning v2 window.
        pass

    def _prepare_tray_icos(self):
        # Tauri owns the tray icon.
        pass

    def get_browser_extension_dir(self):
        if getattr(sys, "frozen", False):
            bundled = Path(sys.executable).resolve().parent.parent / "browser_extension"
            if bundled.is_dir():
                return bundled
        return super().get_browser_extension_dir()

    def _sample(self, now):
        annotations = self.stats_db.annotations
        if self._last_sample and not 0 <= now - self._last_sample <= 8000:
            annotations.tick(self._last_sample, stop=True)
        annotations.pending.clear()
        super()._sample(now)
        annotations.tick(now, stop=self.cur_app is None)

    def set_pause_minutes(self, minutes):
        with self._capture_lock:
            super().set_pause_minutes(minutes)
            self.stats_db.annotations.tick(int(time.time() * 1000), stop=True)

    def _journal(self, day, body):
        folder = self.cfg.get("journal_dir") or self.data_dir / "journals"
        if body is None:
            remote = {}
            if not self.offline and self.cfg.get("private_url") and self.cfg.get("private_token"):
                try:
                    remote = gui.fetch_journal(self.cfg, day)
                except (ValueError, OSError):
                    self.log.info("Reading offline journal for %s", day)
            return journal_store.inspect_file(folder, day, remote)
        result = journal_store.save(
            folder, body.get("date") or day, str(body.get("handwritten") or ""),
            body.get("expected_revision", body.get("revision")), body.get("auto_block", ""))
        if result["ok"] and not self.cfg.get("journal_dir"):
            self.cfg["journal_dir"] = result["journal_dir"]
            self._save_cfg()
        return result

    def _config(self, body):
        if body is None:
            config = dict(self.cfg, app_dir=str(self.data_dir))
            config.setdefault("hud_enabled", True)
            for key in ("device_token", "private_token"):
                config[key + "_set"] = bool(config.pop(key, ""))
            return dict(ok=True, config=config)
        patch = {}
        for key in body.keys() & CONFIG_TEXT:
            value = str(body[key] or "").strip()
            if key.endswith("_url") and value:
                address = urlsplit(value)
                if address.scheme not in ("http", "https") or not address.hostname or address.username:
                    return fail("请填写有效的 HTTP 或 HTTPS 服务器地址")
            patch[key] = value
        for key in body.keys() & CONFIG_LISTS:
            if not isinstance(body[key], list):
                return fail("排除规则必须是列表")
            patch[key] = list(dict.fromkeys(str(i).strip() for i in body[key] if i and str(i).strip()))
        if "media_limit_min" in body:
            minutes = int(body["media_limit_min"])
            if minutes not in (60, 90, 120, 180):
                return fail("影音时长上限应为 60、90、120 或 180 分钟")
            patch["media_limit_min"] = minutes
        if "daily_goal_hours" in body:
            patch["daily_goal_hours"] = min(24, max(0.5, float(body["daily_goal_hours"])))
        if "hud_enabled" in body:
            patch["hud_enabled"] = body["hud_enabled"] is True
        if self.offline and patch.get("journal_dir"):
            return fail("离线测试仅使用临时日志目录")
        with self._capture_lock:
            self.cfg.update(patch)
            self._save_cfg()
        self.manual_sync_now()
        return dict(ok=True, hud_enabled=self.cfg.get("hud_enabled", True))

    def _close_map(self):
        if self._map_layer:
            self._map_layer.close()
            self._map_layer = None

    def _remote(self, parsed, body):
        route = parsed.path.removeprefix("/api/remote/")
        allowed = READ_REMOTE if body is None else WRITE_REMOTE
        if not allowed.fullmatch(route):
            return fail("未知的服务器接口")
        base = self.cfg.get("private_url", "").strip().rstrip("/")
        token = self.cfg.get("private_token", "").strip()
        if self.offline or not base or not token:
            return fail("请先在设置中连接 KnowMe 私网服务器", offline=True)
        url = base + "/api/v1/" + route + ("?" + parsed.query if parsed.query else "")
        data = json.dumps(body, ensure_ascii=False).encode() if body is not None else None
        req = urllib.request.Request(url, data=data, headers={"Content-Type": "application/json", "X-Token": token})
        try:
            with urllib.request.build_opener(urllib.request.ProxyHandler({})).open(req, timeout=12) as response:
                return json.loads(response.read())
        except urllib.error.HTTPError as exc:
            if route.startswith("mobile-journal/") and exc.code == 409:
                return fail("服务器日记已变更，请核对最新版本", status=409, conflict=True)
            return fail(f"服务器请求未成功（{exc.code}）", status=exc.code)
        except ValueError:
            return fail("服务器返回的数据格式异常", invalid_response=True)
        except OSError as exc:
            if isinstance(getattr(exc, "reason", exc), TimeoutError):
                return fail("等待服务器响应超时", timeout=True)
            return fail("私网服务器暂不可达，请检查连接", offline=True)

    def _open(self, target):
        if self.offline:
            return fail("离线测试中不可打开文件夹")
        if target == "web_dashboard":
            url = self.cfg.get("private_url", "").rstrip("/")
            if urlsplit(url).scheme not in ("http", "https"):
                return fail("尚未设置服务器地址")
            return dict(ok=webbrowser.open(url + "/"))
        folders = {
            "app_dir": self.data_dir,
            "journal_dir": Path(self.cfg.get("journal_dir") or self.data_dir / "journals"),
            "browser_ext_dir": self.get_browser_extension_dir(),
            "icon_dir": self.res_dir / "icon_candidates",
        }
        folder = folders.get(target)
        if folder is None:
            return fail("未知目录")
        if target == "journal_dir" and not folder.exists():
            folder.mkdir(parents=True, exist_ok=True)
        if not folder.is_dir():
            return fail("目录不存在")
        os.startfile(str(folder))
        return dict(ok=True, ext_dir=str(folder))

    def _migrate(self, new_dir):
        if self.offline or not new_dir.strip():
            return fail("请选择有效的目标目录")
        target = Path(new_dir).resolve()
        with self._upload_lock, self._capture_lock, journal_store.LOCK:
            if target == self.data_dir.resolve():
                return dict(ok=True, unchanged=True, data_dir=str(target))
            if any((target / filename).exists() for filename in ("pc_queue.db", "desktop_config.json")):
                return fail("目标目录已有 KnowMe 数据，请选择其他目录以避免覆盖")
            old_journals = self.data_dir / "journals"
            if any((target / "journals" / entry.name).exists() for entry in old_journals.glob("*.md")):
                return fail("目标目录有同名日记，请选择其他目录以保留两份内容")
            self.stats_db.annotations.tick(int(time.time() * 1000), stop=True)
            result = self.migrate_storage_dir(str(target))
            self.stats_db.annotations = ActivityAnnotations(self.queue_db_path)
            if self.cfg.get("journal_dir") == str(old_journals):
                self.cfg["journal_dir"] = str(target / "journals")
                self._save_cfg()
            return result

    def dispatch(self, path, body=None):
        if not isinstance(path, str) or (body is not None and not isinstance(body, dict)):
            return fail("请求格式不正确")
        parsed = urlsplit(path)
        if parsed.scheme or parsed.netloc or parsed.fragment:
            return fail("只支持本地接口路径")
        if parsed.path.startswith("/api/remote/"):
            return self._remote(parsed, body)
        if not parsed.path.startswith("/api/local/"):
            return fail("未知接口")
        route = parsed.path.removeprefix("/api/local/")
        params = parse_qs(parsed.query)
        day = params.get("date", [datetime.now().date().isoformat()])[0]
        if route == "config":
            if body is not None and ("private_url" in body or "private_token" in body):
                self._close_map()
            return self._config(body)
        if route == "map_layer":
            if not body or body.get("enabled") is not True:
                self._close_map()
                return dict(ok=True)
            if not self._map_layer:
                info = self._remote(urlsplit("/api/remote/ui_config"), None)
                if not info.get("has_amap_js"):
                    return fail("高德交互地图未配置")
                self._map_layer = MapLayer(self.cfg, info["amap_js_key"])
            return dict(ok=True, url=self._map_layer.url)
        if route == "journal":
            return self._journal(day, body)
        if body is None:
            if route == "state":
                with self._capture_lock:
                    state = self.state_snapshot(hud=True)
                    state.update(version="3.0.3", annotations=self.stats_db.annotations.live(),
                                 hud_enabled=self.cfg.get("hud_enabled", True),
                                 paused_until_s=self.paused_until_s,
                                 extension_listening=bool(self._bridge_server))
                    return state
            if route == "storage_info":
                return self.get_storage_info()
            if route in ("pc_day", "pc_trends"):
                with self._capture_lock:
                    now = int(time.time() * 1000)
                    live = self.cur_app, self.cur_start_ms, now
                    if route == "pc_day":
                        result = self.stats_db.get_day_deep_dive(day, *live, self._window_id, self._visit_id)
                        return dict(ok=True, **result, annotations=self.stats_db.annotations.day(day, now))
                    days = max(3, min(30, int(params.get("days", ["7"])[0])))
                    return dict(ok=True, days=self.stats_db.get_recent_trends(days, *live))
            return fail("未知查询")
        if route == "sync":
            self.manual_sync_now()
            return dict(ok=True)
        if route == "pause":
            self.set_pause_minutes(max(0, min(1440, int(body.get("minutes", 30)))))
            return dict(ok=True, paused=self.is_paused(), paused_until_s=self.paused_until_s)
        if route == "erase":
            minutes = int(body.get("minutes", 15))
            if not 1 <= minutes <= 1440:
                return fail("请选择 1 到 1440 分钟")
            return self.erase_recent_minutes(minutes, remote=body.get("remote") is True)
        if route in ("blacklist_add", "blacklist_domain_add"):
            field = "exe" if route == "blacklist_add" else "domain"
            key = "blacklist_" + field + "s"
            entry = str(body.get(field) or "").strip().lower()
            result = self._config({key: [*self.cfg.get(key, []), entry]})
            return {**result, key: self.cfg[key]}
        if route == "open_path":
            return self._open(body.get("target"))
        if route == "win_ctl" and body.get("action") == "pick_folder" and not self.offline:
            return dict(ok=True, folder=self.pick_folder_dialog(body.get("initial_dir", "")))
        if route == "migrate_storage":
            return self._migrate(body.get("new_dir", ""))
        if route == "clean_cache":
            with self._upload_lock, self._capture_lock:
                return self.clean_local_cache()
        return fail("未知操作")


def serve(app, stdin, stdout, error=""):
    for line in stdin:
        try:
            request = json.loads(line)
            reply = fail(error) if error else app.dispatch(request["path"], request.get("body"))
            payload = json.dumps(reply, ensure_ascii=False, allow_nan=False)
        except Exception as exc:
            payload = json.dumps(fail(f"无法处理本次请求（{type(exc).__name__}）"), ensure_ascii=False)
        stdout.write(payload.encode("utf-8") + b"\n")
        stdout.flush()


def main():
    if sys.stdin is None or sys.stdin.isatty():
        return
    out = sys.stdout.buffer
    sys.stdout = sys.stderr
    if SELF_TEST and getattr(sys, "frozen", False):
        # Exercise frozen imports without requesting devices or user input.
        import psutil
        import win32gui
        import win32process
        from pycaw import pycaw
        from winrt.runtime import ApartmentType, init_apartment, uninit_apartment
        from winrt.windows.media.control import (
            GlobalSystemMediaTransportControlsSessionManager,
            GlobalSystemMediaTransportControlsSessionPlaybackStatus,
        )
        if not all((psutil.Process, win32gui.EnumWindows, win32process.GetWindowThreadProcessId,
                    pycaw.AudioUtilities, pycaw.IAudioSessionManager2, pycaw.IAudioMeterInformation,
                    ApartmentType, init_apartment, uninit_apartment,
                    GlobalSystemMediaTransportControlsSessionManager,
                    GlobalSystemMediaTransportControlsSessionPlaybackStatus)):
            raise RuntimeError("Missing desktop capture dependency")
    if not SELF_TEST:
        # Same mutex as the v2 EXE. Never allow two collectors to write into
        # the same history database or both own the extension endpoint.
        handle = gui._GUI_K32.CreateMutexW(None, False, gui.MUTEX_NAME)
        if not handle or ctypes.get_last_error() == 183:
            serve(None, sys.stdin.buffer, out, "请先退出旧版 KnowMe，然后重新启动新版以继续生活记录")
            return
    try:
        app = Companion(resolve_data_dir(), offline=SELF_TEST)
        app.start()
    except Exception as exc:
        serve(None, sys.stdin.buffer, out, f"生活记录启动失败（{type(exc).__name__}）")
        return
    try:
        serve(app, sys.stdin.buffer, out)
    finally:
        app.close()


if __name__ == "__main__":
    main()
