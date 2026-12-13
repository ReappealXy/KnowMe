from __future__ import annotations

import json
import sqlite3
from datetime import datetime, timedelta, timezone
from pathlib import Path

from fastapi.testclient import TestClient

from server.app.config import Settings
from server.app.db import KnowMeDB
from server.app.legacy_import import sync_legacy_lifelog_once
from server.app.main_private import create_private_app
from server.app.main_write import create_write_app
from server.app.schemas import PlaceLabelCreate
from server.app.spatial import compute_day_spatial_segments

TZ8 = timezone(timedelta(hours=8))


def _make_settings(tmp_path: Path, legacy_db: Path | None = None) -> Settings:
    return Settings(
        data_dir=tmp_path / "data",
        db_path=tmp_path / "data" / "knowme.db",
        backup_dir=tmp_path / "backups",
        legacy_lifelog_db=legacy_db,
        token_to_source={
            "tok-phone-123": "android-mi17",
            "tok-pc-456": "win-mainpc",
        },
        private_token="priv-secret-789",
        amap_enable_grasproad=False,
        amap_enable_regeo=False,
    )


def test_t01_legacy_incremental_migration_and_late_points(tmp_path: Path) -> None:
    """Verify out-of-order late arrival (id=8 with earlier ts) & same-second distinct points."""
    legacy_path = tmp_path / "lifelog.db"
    conn = sqlite3.connect(str(legacy_path))
    conn.execute(
        """CREATE TABLE points(
            id INTEGER PRIMARY KEY AUTOINCREMENT,
            device TEXT, ts INTEGER, lat REAL, lon REAL,
            acc REAL, alt REAL, vel REAL, batt REAL, bear REAL,
            raw TEXT, recv INTEGER,
            UNIQUE(device, ts, lat, lon))"""
    )
    t_midnight = int(datetime(2026, 12, 12, 0, 0, 0, tzinfo=TZ8).timestamp())
    # Snapshot 1: IDs 2, 4, 5 (two distinct points at same second t_midnight + 10)
    rows1 = [
        (2, "phone", t_midnight - 30, 31.2300, 121.4700, 8.0, 15.0, 0.0, 90.0, None, json.dumps({"bs": 2}), t_midnight - 29),
        (4, "phone", t_midnight + 10, 31.2301, 121.4701, 8.0, 15.0, 1.2, 89.0, 90.0, json.dumps({"bs": 1}), t_midnight + 11),
        (5, "phone", t_midnight + 10, 31.2305, 121.4705, 9.0, 15.0, 1.4, 89.0, 92.0, json.dumps({"bs": 1}), t_midnight + 11),
    ]
    conn.executemany("INSERT INTO points VALUES(?,?,?,?,?,?,?,?,?,?,?,?)", rows1)
    conn.commit()

    cfg = _make_settings(tmp_path, legacy_path)
    db = KnowMeDB(cfg.db_path)

    res1 = sync_legacy_lifelog_once(db, legacy_path)
    assert res1["ok"] is True
    assert res1["imported"] == 3
    assert res1["last_id"] == 5

    # Re-running without new rows imports 0
    res_dup = sync_legacy_lifelog_once(db, legacy_path)
    assert res_dup["imported"] == 0

    # Late arrival: ID=8 occurred on Dec 11 at 23:59:50 (earlier than ID=4 & 5!)
    conn.execute(
        "INSERT INTO points VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
        (8, "phone", t_midnight - 10, 31.23005, 121.47005, 7.0, 15.0, 0.5, 90.0, None, json.dumps({"bs": 2}), t_midnight + 120),
    )
    conn.commit()
    conn.close()

    res2 = sync_legacy_lifelog_once(db, legacy_path)
    assert res2["imported"] == 1
    assert res2["last_id"] == 8
    assert db.get_status_summary()["total_location_points"] == 4


def test_t02_write_only_isolation_and_batch_idempotency(tmp_path: Path) -> None:
    """Verify public write app physically hides read routes, enforces token, replays receipts, and 409s on conflict."""
    cfg = _make_settings(tmp_path)
    db = KnowMeDB(cfg.db_path)
    write_client = TestClient(create_write_app(cfg, db))
    priv_client = TestClient(create_private_app(cfg, db, start_worker=False))

    # Write-only app has NO docs and NO day query routes
    assert write_client.get("/docs").status_code == 404
    assert write_client.get("/api/v1/day/2026-12-12").status_code == 404
    assert write_client.get("/api/v1/status").status_code == 404
    assert write_client.get("/ingest/ping").status_code == 200

    payload = {
        "schema_version": 1,
        "batch_id": "b-001",
        "sent_at_ms": 1797050000000,
        "events": [
            {
                "event_id": "e-1",
                "kind": "location.fix",
                "occurred_ms": 1797050000000,
                "tz": "Asia/Shanghai",
                "payload": {"lat": 31.2304, "lon": 121.4737, "coord_sys": "gcj02", "acc_m": 6.0},
            },
            {
                "event_id": "e-2",
                "kind": "collector.status",
                "occurred_ms": 1797050005000,
                "tz": "Asia/Shanghai",
                "payload": {"state": "stationary_sleep", "queue_depth": 0},
            },
        ],
    }

    # Unauthorized rejected
    assert write_client.post("/api/v1/ingest/batch", json=payload).status_code == 401

    # Valid token accepted & bound to android-mi17
    r1 = write_client.post(
        "/api/v1/ingest/batch",
        json=payload,
        headers={"Authorization": "Bearer tok-phone-123"},
    )
    assert r1.status_code == 200
    body1 = r1.json()
    assert body1["source_id"] == "android-mi17"
    assert body1["inserted"] == 2
    assert body1["duplicates"] == 0

    # Exact replay of same batch_id returns cached receipt without double-inserting
    r_replay = write_client.post(
        "/api/v1/ingest/batch",
        json=payload,
        headers={"Authorization": "Bearer tok-phone-123"},
    )
    assert r_replay.status_code == 200
    assert r_replay.json() == body1
    assert db.get_status_summary()["total_events"] == 2

    # Mutated payload with same batch_id -> 409 Conflict
    mutated = json.loads(json.dumps(payload))
    mutated["events"][0]["payload"]["lat"] = 31.9999
    r_conflict = write_client.post(
        "/api/v1/ingest/batch",
        json=mutated,
        headers={"Authorization": "Bearer tok-phone-123"},
    )
    assert r_conflict.status_code == 409

    # Private API requires private token
    assert priv_client.get("/api/v1/status").status_code == 401
    r_priv = priv_client.get("/api/v1/status", headers={"X-Token": "priv-secret-789"})
    assert r_priv.status_code == 200
    assert r_priv.json()["sources"][0]["latest_status"]["state"] == "stationary_sleep"


def test_t03_cross_midnight_split_and_screen_union(tmp_path: Path) -> None:
    """Verify cross-midnight millisecond split (29,750ms + 15,750ms) and phone+PC union duration (60m)."""
    cfg = _make_settings(tmp_path)
    db = KnowMeDB(cfg.db_path)
    write_client = TestClient(create_write_app(cfg, db))
    priv_client = TestClient(create_private_app(cfg, db, start_worker=False))

    # 2026-12-11 23:59:30.250 to 2026-12-12 00:00:15.750 (+08:00)
    t_mid_ms = int(datetime(2026, 12, 12, 0, 0, 0, tzinfo=TZ8).timestamp() * 1000)
    s_ms = t_mid_ms - 29_750
    e_ms = t_mid_ms + 15_750

    r = write_client.post(
        "/api/v1/ingest/batch",
        headers={"Authorization": "Bearer tok-phone-123"},
        json={
            "schema_version": 1,
            "batch_id": "b-cross",
            "sent_at_ms": e_ms + 5000,
            "events": [
                {
                    "event_id": "u-1",
                    "kind": "phone.usage",
                    "occurred_ms": s_ms,
                    "payload": {"package": "com.tencent.mm", "app_name": "微信", "action": "resume"},
                },
                {
                    "event_id": "u-2",
                    "kind": "phone.usage",
                    "occurred_ms": e_ms,
                    "payload": {"package": "com.tencent.mm", "app_name": "微信", "action": "pause"},
                },
            ],
        },
    )
    assert r.status_code == 200

    d11 = priv_client.get("/api/v1/day/2026-12-11", headers={"X-Token": "priv-secret-789"}).json()
    d12 = priv_client.get("/api/v1/day/2026-12-12", headers={"X-Token": "priv-secret-789"}).json()
    assert d11["totals"]["phone_active_ms"] == 29_750
    assert d12["totals"]["phone_active_ms"] == 15_750

    # Overlap test on 2026-12-13: Phone 20:00-20:30 (30m), PC 20:10-21:00 (50m) -> Union = 60m
    t_20 = int(datetime(2026, 12, 13, 20, 0, 0, tzinfo=TZ8).timestamp() * 1000)
    write_client.post(
        "/api/v1/ingest/batch",
        headers={"Authorization": "Bearer tok-phone-123"},
        json={
            "schema_version": 1,
            "batch_id": "b-ov-phone",
            "sent_at_ms": t_20 + 3600_000,
            "events": [
                {
                    "event_id": "p-ov-1",
                    "kind": "phone.usage",
                    "occurred_ms": t_20,
                    "payload": {
                        "package": "tv.danmaku.bili",
                        "start_ms": t_20,
                        "end_ms": t_20 + 30 * 60_000,
                    },
                },
                {
                    "event_id": "p-system-ui",
                    "kind": "phone.usage",
                    "occurred_ms": t_20 - 60_000,
                    "payload": {
                        "package": "com.android.systemui",
                        "start_ms": t_20 - 60_000,
                        "end_ms": t_20,
                    },
                },
            ],
        },
    )
    write_client.post(
        "/api/v1/ingest/batch",
        headers={"Authorization": "Bearer tok-pc-456"},
        json={
            "schema_version": 1,
            "batch_id": "b-ov-pc",
            "sent_at_ms": t_20 + 3600_000,
            "events": [
                {
                    "event_id": "pc-ov-1",
                    "kind": "pc.focus",
                    "occurred_ms": t_20 + 10 * 60_000,
                    "payload": {
                        "exe": "Code.exe",
                        "app_name": "VS Code",
                        "start_ms": t_20 + 10 * 60_000,
                        "end_ms": t_20 + 60 * 60_000,
                    },
                }
            ],
        },
    )
    d13 = priv_client.get("/api/v1/day/2026-12-13", headers={"X-Token": "priv-secret-789"}).json()
    assert d13["totals"]["phone_active_ms"] == 30 * 60_000
    assert d13["totals"]["pc_active_ms"] == 50 * 60_000
    assert d13["totals"]["combined_screen_union_ms"] == 60 * 60_000
    assert [r["app_id"] for r in d13["screen_usage"]["phone_timeline"]] == ["tv.danmaku.bili"]


def test_t04_spatial_spike_filter_wifi_poi_and_saved_labels(tmp_path: Path) -> None:
    """Verify cell-tower snapback spike removal, zero stay drift distance, Wi-Fi POI voting & saved place labels."""
    cfg = _make_settings(tmp_path)
    db = KnowMeDB(cfg.db_path)
    write_client = TestClient(create_write_app(cfg, db))

    # Add saved Home label
    db.add_place_label(
        PlaceLabelCreate(label="家", category="home", lat=31.2300, lon=121.4700, coord_sys="gcj02", radius_m=80.0)
    )

    t0 = int(datetime(2026, 12, 12, 12, 0, 0, tzinfo=TZ8).timestamp() * 1000)
    events = []
    # 1) Stay at Home for 20 min (12:00 - 12:20) with minor 10m drift
    for m in range(0, 21, 5):
        events.append(
            {
                "event_id": f"home-{m}",
                "kind": "location.fix",
                "occurred_ms": t0 + m * 60_000,
                "payload": {"lat": 31.2300 + (m % 2) * 0.00005, "lon": 121.4700, "coord_sys": "gcj02", "acc_m": 8.0, "alt_m": 15.0},
            }
        )
    # 2) Move north ~1.1km (12:21 - 12:26), inject a 900m backward coarse cell-tower spike in the middle!
    events.append(
        {
            "event_id": "mv-1",
            "kind": "location.fix",
            "occurred_ms": t0 + 23 * 60_000,
            "payload": {"lat": 31.2350, "lon": 121.4700, "coord_sys": "gcj02", "acc_m": 5.0, "alt_m": 15.0},
        }
    )
    # Lagging coarse cell-tower snapback 10s later (alt=None, acc=45m, jumps 550m back!)
    events.append(
        {
            "event_id": "mv-spike",
            "kind": "location.fix",
            "occurred_ms": t0 + 23 * 60_000 + 10_000,
            "payload": {"lat": 31.2301, "lon": 121.4700, "coord_sys": "gcj02", "acc_m": 45.0},
        }
    )
    events.append(
        {
            "event_id": "mv-2",
            "kind": "location.fix",
            "occurred_ms": t0 + 26 * 60_000,
            "payload": {"lat": 31.2400, "lon": 121.4700, "coord_sys": "gcj02", "acc_m": 5.0, "alt_m": 15.0},
        }
    )
    # 3) Stay inside shop for 15 min (12:27 - 12:42) with Amap SDK Wi-Fi poi_name
    for m in range(27, 43, 5):
        events.append(
            {
                "event_id": f"shop-{m}",
                "kind": "location.fix",
                "occurred_ms": t0 + m * 60_000,
                "payload": {
                    "lat": 31.2401,
                    "lon": 121.4701,
                    "coord_sys": "gcj02",
                    "acc_m": 10.0,
                    "loc_type": 5,
                    "poi_name": "中国移动营业厅",
                    "aoi_name": "城市中心广场",
                },
            }
        )

    r = write_client.post(
        "/api/v1/ingest/batch",
        headers={"Authorization": "Bearer tok-phone-123"},
        json={"schema_version": 1, "batch_id": "b-spatial", "sent_at_ms": t0 + 3600_000, "events": events},
    )
    assert r.status_code == 200

    compute_day_spatial_segments(db, "2026-12-12", amap=None, enable_regeo=False, enable_grasproad=False)
    view = db.get_day_view("2026-12-12")
    segs = view["spatial_segments"]
    stays = [s for s in segs if s["seg_type"] == "stay"]
    trips = [s for s in segs if s["seg_type"] == "trip"]

    assert len(stays) == 2
    assert stays[0]["place_name"] == "家"
    assert stays[0]["name_source"] == "label"
    assert stays[1]["place_name"] == "城市中心广场 · 中国移动营业厅"
    assert stays[1]["name_source"] == "amap_wifi_poi"

    # Distance should be ~1.1km (NOT inflated to ~2.2km by the 550m backward spike!)
    assert len(trips) == 1
    assert 1000.0 <= view["totals"]["trip_distance_m"] <= 1250.0


def test_t05_dashboard_llm_config_and_mihealth_sqlite_import(tmp_path: Path) -> None:
    """Verify web dashboard serving, cookie auth, dynamic LLM config persistence, and MiHealth SQLite importer."""
    from server.app.mihealth_bridge import _import_mihealth_sqlite

    cfg = _make_settings(tmp_path)
    db = KnowMeDB(cfg.db_path)
    priv_client = TestClient(create_private_app(cfg, db, start_worker=False))

    # Dashboard HTML served at /
    r_html = priv_client.get("/")
    assert r_html.status_code == 200
    assert "KnowMe 知我" in r_html.text

    # ui_config sets HttpOnly cookie knowme_priv_tok
    r_ui = priv_client.get("/api/v1/ui_config", headers={"X-Token": "priv-secret-789"})
    assert r_ui.status_code == 200
    assert "knowme_priv_tok" in r_ui.cookies

    # Dynamic LLM settings save & mask key
    r_llm = priv_client.post(
        "/api/v1/llm/config",
        json={
            "base_url": "https://api.deepseek.com/v1",
            "model": "deepseek-chat",
            "enabled": True,
            "api_key": "sk-test-1234567890abcdef",
        },
    )
    assert r_llm.status_code == 200
    assert r_llm.json()["config"]["api_key_masked"] == "sk-tes...cdef"

    # Synthetic MiHealth dedup SQLite import
    mi_db = tmp_path / "mihealth_cache.db"
    conn = sqlite3.connect(str(mi_db))
    conn.execute(
        "CREATE TABLE dedup(family TEXT, key TEXT, sid TEXT, ts INTEGER, num REAL, value TEXT)"
    )
    t_morn = int(datetime(2026, 12, 12, 7, 30, 0, tzinfo=TZ8).timestamp())
    conn.execute(
        "INSERT INTO dedup VALUES(?,?,?,?,?,?)",
        (
            "sport",
            "outdoor_running",
            "watch",
            t_morn,
            None,
            json.dumps({"duration": 1800, "distance": 5020, "calories": 310, "avg_hrm": 152}),
        ),
    )
    conn.execute(
        "INSERT INTO dedup VALUES(?,?,?,?,?,?)",
        (
            "fitness",
            "sleep",
            "watch",
            t_morn - 8 * 3600,
            None,
            json.dumps(
                {
                    "bedtime": t_morn - 8 * 3600,
                    "wake_up_time": t_morn,
                    "total_duration": 480,
                    "sleep_deep_duration": 110,
                    "sleep_light_duration": 260,
                    "sleep_rem_duration": 110,
                }
            ),
        ),
    )
    conn.execute(
        "INSERT INTO dedup VALUES(?,?,?,?,?,?)",
        ("fitness", "steps", "watch", t_morn + 600, 6500.0, "{}"),
    )
    conn.commit()
    conn.close()

    imp = _import_mihealth_sqlite(db, mi_db)
    assert imp["ok"] is True
    assert imp["workouts_imported"] == 1
    assert imp["sleep_imported"] == 1

    day = priv_client.get("/api/v1/day/2026-12-12").json()  # authenticated via cookie!
    assert len(day["workouts"]) == 1
    assert day["workouts"][0]["sport_name"] == "户外跑"
    assert len(day["sleep"]) == 1
    assert day["sleep"][0]["deep_min"] == 110
    assert day["health_summary"]["steps"] == 6500


def test_t06_handwritten_safe_journal_and_model_norm(tmp_path: Path) -> None:
    """Verify handwritten journal paragraphs survive repeated KnowMe telemetry updates."""
    from server.app.journal import write_journal_file_safely
    from server.app.llm_client import _normalize_model_name

    assert _normalize_model_name("https://api.deepseek.com/v1", "deepseek-V4.1-Flash") == "deepseek-flash"
    assert _normalize_model_name("https://api.deepseek.com/v1", "DeepSeek-V4-Pro") == "deepseek-v4-pro"

    jdir = tmp_path / "journals"
    jdir.mkdir()
    handwritten = (
        "# 2026-12-12（周六）\n\n"
        "## 三行\n\n"
        "- ① 今天干了啥：去移动营业厅办卡，晚上搭好 KnowMe。\n"
        "- ② 卡在哪一步：小米二次验证，改用真浏览器扫码秒过。\n"
        "- ③ 心情（一个词）：舒坦\n\n"
        "---\n\n"
        "## 我想说的\n\n"
        "这段纯手写文字绝不能被机器覆盖！\n"
    )
    (jdir / "2026-12-12.md").write_text(handwritten, encoding="utf-8")

    day_stub = {
        "sleep": [{"is_nap": 0, "bed_ms": 1797008400000, "wake_ms": 1797030900000, "total_min": 375, "deep_min": 61, "light_min": 191, "rem_min": 121}],
        "health_summary": {"steps": 4836, "hr_avg": 74},
        "workouts": [],
        "spatial_segments": [
            {"seg_type": "stay", "start_ms": 1797049200000, "end_ms": 1797056000000, "duration_s": 6800, "place_name": "家（西苑小区）"}
        ],
        "totals": {"trip_distance_m": 6400, "combined_screen_union_ms": 5400000, "phone_active_ms": 3600000, "pc_active_ms": 2400000},
        "screen_usage": {
            "phone_top_apps": [{"app_name": "微信", "duration_ms": 1800000}],
            "pc_top_apps": [{"app_name": "Antigravity", "duration_ms": 2400000}],
        },
    }

    p1 = write_journal_file_safely(jdir, "2026-12-12", day_stub)
    txt1 = p1.read_text(encoding="utf-8")
    assert "家（西苑小区）" in txt1
    assert "这段纯手写文字绝不能被机器覆盖！" in txt1
    assert "心情（一个词）：舒坦" in txt1

    # Second update with newer step count updates telemetry block WITHOUT duplicating or losing handwritten text
    day_stub["health_summary"]["steps"] = 6120
    txt2 = write_journal_file_safely(jdir, "2026-12-12", day_stub).read_text(encoding="utf-8")
    assert "6120 步" in txt2
    assert txt2.count("<!-- KNOWME:AUTO:START -->") == 1
    assert "这段纯手写文字绝不能被机器覆盖！" in txt2
