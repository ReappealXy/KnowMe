from __future__ import annotations

import base64
import concurrent.futures
import contextlib
import json
import logging
import os
import sqlite3
import sys
import threading
import time
import uuid
from datetime import datetime, timedelta, timezone
from pathlib import Path
from typing import Any, Callable, Dict, Iterator, List, Optional, Set

from .db import KnowMeDB
from .schemas import ms_to_local_date

logger = logging.getLogger("knowme.mihealth")

MIHEALTH_DIR = Path(os.environ.get("MIHEALTH_REPO_DIR", "/home/rexy/lifelog/mihealth"))
MIHEALTH_CFG = MIHEALTH_DIR / "config.json"
CHROME_BIN = "/opt/google/chrome/chrome"
PROXY_ENV_KEYS = ("HTTP_PROXY", "HTTPS_PROXY", "ALL_PROXY", "http_proxy", "https_proxy", "all_proxy")


@contextlib.contextmanager
def _no_proxy_env() -> Iterator[None]:
    saved = {k: os.environ.pop(k) for k in PROXY_ENV_KEYS if k in os.environ}
    try:
        yield
    finally:
        os.environ.update(saved)


def _pick_cookie(cookies: List[Dict[str, Any]], name: str, domain_hint: str = "") -> str:
    for c in cookies:
        val = str(c.get("value") or "").strip()
        if c.get("name") == name and val and val != '""':
            if not domain_hint or domain_hint in str(c.get("domain") or ""):
                return val
    return ""


def _sync_error(result: Dict[str, Any], stage: str) -> str:
    # Upstream exception text may include account details or request URLs.
    reason = str(result.get("reason") or result.get("error") or "").lower()
    if reason == "mihealth_not_logged_in":
        return "尚未绑定小米运动健康，请先到设置中绑定。"
    if any(word in reason for word in ("401", "unauthorized", "token expired", "登录失效", "登录过期")):
        return "小米运动健康登录已失效，请到设置中重新绑定。"
    if "timeout" in reason or "timed out" in reason or "超时" in reason:
        return "请求小米健康超时，请稍后重试。"
    if "database is locked" in reason:
        return "健康数据库正忙，请稍后重试。"
    if stage == "importing" or reason == "raw_cache_db_missing":
        return "健康数据导入失败，请检查服务器上的健康数据缓存。"
    return "服务器未能从小米健康获取数据，请检查小米连接或稍后重试。"


class MiHealthSync:
    """One in-flight import per private server, shared by login, timer and manual sync."""

    def __init__(self, db: KnowMeDB, cache: Path):
        self.db, self.cache = db, cache
        self._lock = threading.Lock()
        self._jobs: Dict[str, Dict[str, Any]] = {}
        self._active: Optional[concurrent.futures.Future] = None

    def status(self, job_id: Optional[str] = None) -> Dict[str, Any]:
        with self._lock:
            key = job_id or next(reversed(self._jobs), None)
            return dict(self._jobs.get(key, {"id": None, "state": "idle", "stage": None}))

    def start(self, days: int, *, wait: bool = False) -> Dict[str, Any]:
        with self._lock:
            if self._active is None or self._active.done():
                key = uuid.uuid4().hex
                self._jobs[key] = {"id": key, "state": "running", "stage": "fetching"}
                if len(self._jobs) > 16:
                    del self._jobs[next(iter(self._jobs))]
                self._active = concurrent.futures.Future()
                threading.Thread(target=self._run, args=(key, days, self._active),
                                 name="knowme-mi-sync", daemon=True).start()
            pending = self._active
            snapshot = dict(self._jobs[next(reversed(self._jobs))])
        # Web and older clients still expect the final counts in the POST response.
        return pending.result() if wait else {"ok": True, "sync": snapshot}

    def _run(self, key: str, days: int, pending: concurrent.futures.Future) -> None:
        def importing() -> None:
            with self._lock:
                self._jobs[key]["stage"] = "importing"

        try:
            result = sync_mihealth_to_knowme(self.db, self.cache, days, on_import=importing)
        except SystemExit as exc:
            # mihealth-api uses SystemExit for unrecoverable auth failures.
            # Letting it escape a daemon thread leaves the Future unresolved,
            # so every client keeps reporting "fetching" forever.
            result = {"ok": False, "error": f"MiHealth HTTP 401, sync process exited ({exc.code})"}
        except Exception as exc:
            result = {"ok": False, "error": str(exc)}
        error = None if result.get("ok") else _sync_error(result, self.status(key)["stage"])
        try:
            self.db.save_health_sync_result(error)
        except sqlite3.Error:
            logger.warning("Could not persist health sync status")
        with self._lock:
            job = self._jobs[key]
            if not error:
                job.update(state="succeeded", stage=None)
            else:
                job.update(state="failed", stage=None, error=error)
                result = {"ok": False, "error": error}
            pending.set_result(result)


class MiHealthBrowserAuth:
    """Interactive real-Chrome login controller for Xiaomi Passport.

    All Playwright sync_api calls execute on a dedicated single-thread executor
    to preserve greenlet thread affinity across FastAPI threadpool requests.
    """

    IDLE_TIMEOUT_S = 600.0

    def __init__(self, db: KnowMeDB, sync: MiHealthSync):
        self.db = db
        self.sync = sync
        self._executor = concurrent.futures.ThreadPoolExecutor(
            max_workers=1, thread_name_prefix="knowme-mi-chrome"
        )
        self._op_lock = threading.Lock()
        self._pw = None
        self._browser = None
        self._context = None
        self._page = None
        self._last_active = 0.0

    def is_configured(self) -> Dict[str, Any]:
        if not MIHEALTH_CFG.is_file():
            return {"configured": False}
        try:
            cfg = json.loads(MIHEALTH_CFG.read_text(encoding="utf-8"))
            has_token = bool(cfg.get("service_token") and cfg.get("ssecurity"))
            return {
                "configured": has_token,
                "user_id": cfg.get("user_id"),
                "has_pass_token": bool(cfg.get("pass_token")),
                "session_at": cfg.get("session_at"),
            }
        except Exception:
            return {"configured": False}

    def _run_on_chrome_thread(self, fn, *args, timeout: float = 35.0) -> Any:
        with self._op_lock:
            fut = self._executor.submit(fn, *args)
            return fut.result(timeout=timeout)

    def start_browser(self, phone: str = "", mode: str = "qrcode") -> Dict[str, Any]:
        return self._run_on_chrome_thread(self._start_browser_worker, phone, mode, timeout=45.0)

    def _start_browser_worker(self, phone: str, mode: str = "qrcode") -> Dict[str, Any]:
        self._close_locked()
        from playwright.sync_api import sync_playwright

        self._pw = sync_playwright().start()
        self._browser = self._pw.chromium.launch(
            executable_path=CHROME_BIN,
            headless=True,
            args=[
                "--no-sandbox",
                "--disable-gpu",
                "--no-proxy-server",
                "--disable-dev-shm-usage",
                "--disable-blink-features=AutomationControlled",
            ],
        )
        self._context = self._browser.new_context(
            viewport={"width": 520, "height": 720},
            locale="zh-CN",
            user_agent=(
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) "
                "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Safari/537.36"
            ),
        )
        self._page = self._context.new_page()
        # MUST enter via /pass/serviceLogin first so Xiaomi issues valid _sign & STS callback!
        self._page.goto(
            "https://account.xiaomi.com/pass/serviceLogin?sid=miothealth&_locale=zh_CN",
            wait_until="domcontentloaded",
            timeout=22000,
        )
        self._page.wait_for_timeout(1200)

        signed_url = self._page.url
        if "/fe/service/login/" in signed_url:
            if mode == "qrcode":
                target = signed_url.replace("/fe/service/login/password", "/fe/service/login/qrcode")
                # Never use networkidle on qrcode page because longPolling stays open intentionally
                self._page.goto(target, wait_until="domcontentloaded", timeout=20000)
                self._page.wait_for_timeout(2400)
            elif mode == "sms":
                target = signed_url.replace("/fe/service/login/password", "/fe/service/login/sms")
                self._page.goto(target, wait_until="domcontentloaded", timeout=20000)
                self._page.wait_for_timeout(1500)

        # Dismiss bottom cookie banner if present so viewport stays clean
        try:
            cookie_btn = self._page.locator("button:has-text('同意并关闭提示')").first
            if cookie_btn.is_visible(timeout=400):
                cookie_btn.click(force=True)
                self._page.wait_for_timeout(300)
        except Exception:
            pass

        if mode == "sms" and phone:
            try:
                inp = self._page.locator("input[name='account'], input[type='tel'], input[type='text']").first
                inp.fill(phone)
                cb = self._page.locator("input[type='checkbox']").first
                if not cb.is_checked():
                    cb.click(force=True)
            except Exception:
                pass
        self._last_active = time.time()
        return self._snapshot_or_harvest_locked()

    def click(self, x: float, y: float) -> Dict[str, Any]:
        return self._run_on_chrome_thread(self._click_worker, x, y)

    def _click_worker(self, x: float, y: float) -> Dict[str, Any]:
        if not self._page:
            return {"ok": False, "active": False, "error": "浏览器会话未启动，请先点击「① 打开小米官方短信登录框」"}
        self._page.mouse.click(float(x), float(y))
        self._page.wait_for_timeout(1000)
        self._last_active = time.time()
        return self._snapshot_or_harvest_locked()

    def type_text(self, text: str, press_enter: bool = False) -> Dict[str, Any]:
        return self._run_on_chrome_thread(self._type_worker, text, press_enter)

    def _type_worker(self, text: str, press_enter: bool) -> Dict[str, Any]:
        if not self._page:
            return {"ok": False, "active": False, "error": "浏览器会话未启动"}
        filled = False
        if text.isdigit() and len(text) in (4, 6):
            try:
                code_inp = self._page.locator(
                    "input[name='ticket'], input[name='code'], input[placeholder*='验证码']"
                ).first
                if code_inp.is_visible(timeout=600):
                    code_inp.fill(text)
                    filled = True
            except Exception:
                pass
        if not filled:
            self._page.keyboard.type(text)
        if press_enter:
            self._page.keyboard.press("Enter")
        self._page.wait_for_timeout(1200)
        self._last_active = time.time()
        return self._snapshot_or_harvest_locked()

    def refresh_view(self) -> Dict[str, Any]:
        return self._run_on_chrome_thread(self._refresh_worker)

    def _refresh_worker(self) -> Dict[str, Any]:
        if not self._page:
            return {"ok": False, "active": False, "auth": self.is_configured()}
        if self._last_active and (time.time() - self._last_active) > self.IDLE_TIMEOUT_S:
            self._close_locked()
            return {"ok": False, "active": False, "error": "登录窗口闲置超时已自动关闭，请重新打开"}
        self._page.wait_for_timeout(250)
        return self._snapshot_or_harvest_locked()

    def close(self) -> None:
        try:
            self._run_on_chrome_thread(self._close_locked, timeout=10.0)
        except Exception:
            pass

    def _snapshot_or_harvest_locked(self) -> Dict[str, Any]:
        cookies = self._context.cookies()
        pass_token = _pick_cookie(cookies, "passToken")
        user_id = _pick_cookie(cookies, "userId")
        cuser_id = _pick_cookie(cookies, "cUserId")
        sts_token = _pick_cookie(cookies, "serviceToken", "hlth")

        if pass_token and (user_id or cuser_id):
            try:
                if str(MIHEALTH_DIR) not in sys.path:
                    sys.path.insert(0, str(MIHEALTH_DIR))
                import login

                with _no_proxy_env():
                    ex = login.exchange_pass_token(
                        pass_token,
                        cuser_id,
                        user_id,
                        sid="miothealth",
                        proxies={"http": "", "https": ""},
                    )
                ex["pass_token"] = pass_token
                if sts_token and not ex.get("service_token"):
                    ex["service_token"] = sts_token
                MIHEALTH_CFG.parent.mkdir(parents=True, exist_ok=True)
                login.save_session(str(MIHEALTH_CFG), ex)
                self._close_locked()
                self.sync.start(30)
                return {
                    "ok": True,
                    "logged_in": True,
                    "active": False,
                    "user_id": ex.get("user_id"),
                    "message": "小米运动健康绑定成功！已在后台启动近 30 天手环运动与睡眠同步！",
                }
            except Exception as exc:
                logger.warning("Cookie harvest exchange_pass_token pending: %s", exc)

        png_bytes = self._page.screenshot(type="png")
        b64 = base64.b64encode(png_bytes).decode("ascii")
        return {
            "ok": True,
            "logged_in": False,
            "active": True,
            "url": self._page.url,
            "screenshot": f"data:image/png;base64,{b64}",
        }

    def _close_locked(self) -> None:
        for obj, method in (
            (self._page, "close"),
            (self._context, "close"),
            (self._browser, "close"),
            (self._pw, "stop"),
        ):
            if obj is not None:
                try:
                    getattr(obj, method)()
                except Exception:
                    pass
        self._page = None
        self._context = None
        self._browser = None
        self._pw = None


SPORT_TYPE_CN = {
    "outdoor_running": "户外跑",
    "indoor_running": "室内跑",
    "walking": "健走",
    "outdoor_riding": "户外骑行",
    "indoor_riding": "动感单车",
    "freestyle": "自由训练",
    "rope_skipping": "跳绳",
    "pool_swimming": "泳池游泳",
    "badminton": "羽毛球",
    "basketball": "篮球",
    "hiking": "徒步",
    "climbing": "登山",
    "elliptical": "椭圆机",
    "yoga": "瑜伽",
}


def sync_mihealth_to_knowme(
    knowme_db: KnowMeDB,
    raw_cache_db: Path,
    lookback_days: int = 14,
    on_import: Optional[Callable[[], None]] = None,
) -> Dict[str, Any]:
    """Pull from Xiaomi Health Cloud via mihealth-api (direct, auto-refreshing passToken) into knowme.db."""
    if not MIHEALTH_CFG.is_file():
        return {"ok": False, "reason": "mihealth_not_logged_in"}

    if str(MIHEALTH_DIR) not in sys.path:
        sys.path.insert(0, str(MIHEALTH_DIR))

    with _no_proxy_env():
        try:
            import login
            import sync as mih_sync

            def _auto_refresh(client) -> bool:
                cfg = json.loads(MIHEALTH_CFG.read_text(encoding="utf-8"))
                s = login.refresh_session(
                    cfg, str(MIHEALTH_CFG), proxies={"http": "", "https": ""}
                )
                client.ssecurity = s["ssecurity"]
                client.service_token = s["service_token"]
                client.cuser_id = s["cuser_id"]
                return True

            raw_cache_db.parent.mkdir(parents=True, exist_ok=True)
            syncer = mih_sync.Syncer(
                str(raw_cache_db),
                workers=2,
                min_interval=0.35,
                refresh=_auto_refresh,
                config_path=str(MIHEALTH_CFG),
            )
            core_keys = [
                "steps", "calories", "sleep", "heart_rate", "stress", "spo2",
                "intensity", "valid_stand", "weight", "headset", "pai",
            ]
            if not raw_cache_db.is_file() or raw_cache_db.stat().st_size < 16384:
                syncer.backfill(keys=core_keys, families=("fitness", "sport"), days=max(7, lookback_days))
            else:
                syncer.incremental(hours=72, families=("fitness", "sport"))

            if on_import:
                on_import()
            return _import_mihealth_sqlite(knowme_db, raw_cache_db)
        except Exception as exc:
            logger.warning("MiHealth sync error: %s", type(exc).__name__)
            return {"ok": False, "error": str(exc)}


def _import_mihealth_sqlite(knowme_db: KnowMeDB, raw_cache_db: Path) -> Dict[str, Any]:
    if not raw_cache_db.is_file():
        return {"ok": False, "reason": "raw_cache_db_missing"}

    src = sqlite3.connect(f"file:{raw_cache_db.as_posix()}?mode=ro", uri=True)
    src.row_factory = sqlite3.Row
    now_ms = int(time.time() * 1000)
    workouts_n = 0
    sleep_n = 0
    ts_n = 0
    dirty_dates: Set[str] = set()

    try:
        # 1) Workouts (family='sport')
        sport_rows = src.execute(
            "SELECT key, sid, ts, value FROM dedup WHERE family='sport' ORDER BY ts DESC LIMIT 500"
        ).fetchall()
        # 2) Sleep (family='fitness', key='sleep')
        sleep_rows = src.execute(
            "SELECT sid, ts, value FROM dedup WHERE family='fitness' AND key='sleep' ORDER BY ts DESC LIMIT 200"
        ).fetchall()
        # 3) Minute-level & daily Xiaomi Fitness metrics (recent 30 days)
        cutoff_s = int(time.time()) - 30 * 86400
        metric_rows = src.execute(
            """SELECT key, ts, sid, num, value FROM dedup
               WHERE family='fitness'
               AND key IN (
                   'steps','calories','heart_rate','stress','spo2',
                   'intensity','valid_stand','weight','vitality','resting_heart_rate','headset'
               )
               AND ts >= ?""",
            (cutoff_s,),
        ).fetchall()

        with knowme_db._write_lock:
            conn = knowme_db.connect()
            try:
                conn.execute("BEGIN IMMEDIATE;")

                for sr in sport_rows:
                    val = json.loads(sr["value"] or "{}")
                    ts_s = int(sr["ts"])
                    if ts_s > 10_000_000_000:
                        ts_s //= 1000
                    dur_s = int(val.get("duration") or val.get("time") or 0)
                    start_ms = ts_s * 1000
                    end_ms = int(val.get("end_time", ts_s + dur_s)) * 1000
                    if end_ms <= start_ms:
                        end_ms = start_ms + max(60, dur_s) * 1000
                    stype = str(sr["key"] or val.get("category") or "workout")
                    sname = SPORT_TYPE_CN.get(stype, stype)
                    sport_id = f"mi-{stype}-{ts_s}"
                    dist_m = val.get("distance")
                    kcal = val.get("calories")
                    avg_hr = val.get("avg_hrm") or val.get("avg_hr")
                    max_hr = val.get("max_hrm") or val.get("max_hr")
                    pace = val.get("avg_pace")
                    if not pace and dist_m and float(dist_m) > 50 and dur_s > 0:
                        pace = int(round(dur_s / (float(dist_m) / 1000.0)))

                    conn.execute(
                        """INSERT OR REPLACE INTO workouts(
                            sport_id, source, sport_type, sport_name, start_ms, end_ms,
                            duration_s, distance_m, calories_kcal, steps, avg_hr, max_hr,
                            avg_pace_s, metrics_json, updated_ms
                        ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)""",
                        (
                            sport_id,
                            "mihealth",
                            stype,
                            sname,
                            start_ms,
                            end_ms,
                            max(1, dur_s),
                            float(dist_m) if dist_m is not None else None,
                            float(kcal) if kcal is not None else None,
                            val.get("steps"),
                            int(avg_hr) if avg_hr else None,
                            int(max_hr) if max_hr else None,
                            int(pace) if pace else None,
                            sr["value"],
                            now_ms,
                        ),
                    )
                    workouts_n += 1
                    dirty_dates.add(ms_to_local_date(start_ms, knowme_db.report_tz))

                for sl in sleep_rows:
                    val = json.loads(sl["value"] or "{}")
                    bed_s = int(val.get("bedtime") or sl["ts"])
                    if bed_s > 10_000_000_000:
                        bed_s //= 1000
                    wake_s = int(val.get("wake_up_time") or (bed_s + int(val.get("duration") or 0)))
                    if wake_s > 10_000_000_000:
                        wake_s //= 1000
                    total_min = int(val.get("total_duration") or max(1, (wake_s - bed_s) // 60))
                    deep_min = int(val.get("sleep_deep_duration") or 0)
                    light_min = int(val.get("sleep_light_duration") or 0)
                    rem_min = int(val.get("sleep_rem_duration") or 0)
                    awake_min = int(val.get("sleep_awake_duration") or 0)

                    stages = []
                    for item in val.get("items") or []:
                        st_code = item.get("state")
                        st_name = {2: "deep", 3: "light", 4: "rem", 1: "awake", 5: "awake"}.get(st_code, "light")
                        s0 = int(item.get("start_time") or bed_s)
                        e0 = int(item.get("end_time") or s0)
                        if s0 > 10_000_000_000:
                            s0 //= 1000
                        if e0 > 10_000_000_000:
                            e0 //= 1000
                        if e0 > s0:
                            stages.append({"start_ms": s0 * 1000, "end_ms": e0 * 1000, "stage": st_name})

                    wake_ms = wake_s * 1000
                    local_d = ms_to_local_date(wake_ms, knowme_db.report_tz)
                    is_nap = 1 if total_min < 150 else 0
                    conn.execute(
                        """INSERT OR REPLACE INTO sleep_records(
                            sleep_id, local_date, is_nap, bed_ms, wake_ms, total_min,
                            deep_min, light_min, rem_min, awake_min, stages_json, updated_ms
                        ) VALUES (?,?,?,?,?,?,?,?,?,?,?,?)""",
                        (
                            f"mi-sleep-{bed_s}",
                            local_d,
                            is_nap,
                            bed_s * 1000,
                            wake_ms,
                            total_min,
                            deep_min,
                            light_min,
                            rem_min,
                            awake_min,
                            json.dumps(stages, ensure_ascii=False),
                            now_ms,
                        ),
                    )
                    sleep_n += 1
                    dirty_dates.add(local_d)

                mname_map = {
                    "steps": "steps_min",
                    "calories": "calories_min",
                    "heart_rate": "heart_rate",
                    "stress": "stress",
                    "spo2": "spo2",
                }
                for mr in metric_rows:
                    ts_s = int(mr["ts"])
                    if ts_s > 10_000_000_000:
                        ts_s //= 1000
                    rk = mr["key"]
                    val_num: Optional[float] = float(mr["num"]) if mr["num"] is not None else None
                    mkey = mname_map.get(rk, rk)

                    if rk == "intensity":
                        # Each row represents 1 minute of moderate-to-vigorous intensity
                        val_num = val_num if (val_num and val_num > 0) else 1.0
                        mkey = "intensity_min"
                    elif rk == "valid_stand":
                        val_num = 1.0
                        mkey = "valid_stand_hr"
                    elif rk == "weight":
                        if val_num is None:
                            vj = json.loads(mr["value"] or "{}")
                            if vj.get("weight"):
                                val_num = float(vj["weight"])
                        mkey = "weight_kg"
                    elif rk == "vitality":
                        vj = json.loads(mr["value"] or "{}")
                        if vj.get("latest_accumulated_vitality") is not None:
                            val_num = float(vj["latest_accumulated_vitality"])
                        mkey = "vitality_7d"
                    elif rk == "resting_heart_rate":
                        vj = json.loads(mr["value"] or "{}")
                        if vj.get("bpm"):
                            val_num = float(vj["bpm"])
                        mkey = "resting_hr"
                    elif rk == "headset":
                        vj = json.loads(mr["value"] or "{}")
                        s0 = int(vj.get("start_time") or ts_s)
                        e0 = int(vj.get("end_time") or ts_s)
                        if s0 > 10_000_000_000:
                            s0 //= 1000
                        if e0 > 10_000_000_000:
                            e0 //= 1000
                        dur_m = max(0.0, (e0 - s0) / 60.0)
                        val_num = dur_m if dur_m > 0 else 1.0
                        mkey = "headset_min"

                    if val_num is None:
                        continue
                    conn.execute(
                        """INSERT OR REPLACE INTO health_timeseries(metric, ts_ms, val, source_sid)
                           VALUES (?, ?, ?, ?)""",
                        (mkey, ts_s * 1000, float(val_num), mr["sid"] or "dedup"),
                    )
                    ts_n += 1

                conn.execute(
                    """INSERT INTO sync_cursors(stream_key, cursor_val, updated_ms)
                       VALUES ('mihealth_last_sync', ?, ?)
                       ON CONFLICT(stream_key) DO UPDATE SET
                       cursor_val=excluded.cursor_val, updated_ms=excluded.updated_ms""",
                    (f"workouts={workouts_n},sleep={sleep_n},metrics={ts_n}", now_ms),
                )
                conn.execute("COMMIT;")
            finally:
                conn.close()

        return {
            "ok": True,
            "workouts_imported": workouts_n,
            "sleep_imported": sleep_n,
            "timeseries_points": ts_n,
        }
    finally:
        src.close()
