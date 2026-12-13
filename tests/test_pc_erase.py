from __future__ import annotations

import json
from datetime import datetime, timedelta, timezone
from pathlib import Path

from fastapi.testclient import TestClient

from server.app.config import Settings
from server.app.db import KnowMeDB
from server.app.main_private import create_private_app
from server.app.schemas import IngestBatchRequest, IngestEvent

TZ8 = timezone(timedelta(hours=8))


def _settings(tmp_path: Path) -> Settings:
    return Settings(
        data_dir=tmp_path / "data",
        db_path=tmp_path / "data" / "knowme.db",
        backup_dir=tmp_path / "backups",
        legacy_lifelog_db=None,
        token_to_source={"pc-token": "win-mainpc", "phone-token": "android-mi17"},
        private_token="private-token",
        amap_enable_grasproad=False,
        amap_enable_regeo=False,
    )


def _ms(hour: int, minute: int, second: int = 0) -> int:
    return int(datetime(2026, 12, 12, hour, minute, second, tzinfo=TZ8).timestamp() * 1000)


def _event(event_id: str, kind: str, start_ms: int, end_ms: int, app_id: str) -> IngestEvent:
    return IngestEvent(
        event_id=event_id,
        kind=kind,
        occurred_ms=start_ms,
        payload={
            "exe" if kind == "pc.focus" else "package": app_id,
            "app_name": app_id,
            "start_ms": start_ms,
            "end_ms": end_ms,
            "win_title": f"{app_id} private title",
        },
    )


def _ingest(db: KnowMeDB, source: str, event: IngestEvent, batch_id: str) -> dict:
    return db.ingest_batch(
        source,
        IngestBatchRequest(
            batch_id=batch_id,
            sent_at_ms=event.occurred_ms,
            events=[event],
        ),
    )


def test_private_erase_clips_only_target_device_and_preserves_handwritten_journal(tmp_path: Path) -> None:
    cfg = _settings(tmp_path)
    db = KnowMeDB(cfg.db_path)
    pc_event = _event("pc-original", "pc.focus", _ms(10, 0), _ms(11, 0), "Code.exe")
    phone_event = _event("phone-original", "phone.usage", _ms(10, 0), _ms(11, 0), "com.tencent.mm")
    _ingest(db, "win-mainpc", pc_event, "batch-pc")
    _ingest(db, "android-mi17", phone_event, "batch-phone")

    client = TestClient(create_private_app(cfg, db, start_worker=False))
    auth = {"X-Token": "private-token"}
    saved = client.post(
        "/api/v1/journal/2026-12-12",
        headers=auth,
        json={"handwritten": "这段手写内容必须保留。"},
    )
    assert saved.status_code == 200

    response = client.post(
        "/api/v1/pc/erase",
        headers=auth,
        json={"device_token": "pc-token", "start_ms": _ms(10, 15), "end_ms": _ms(10, 45)},
    )
    assert response.status_code == 200
    result = response.json()
    assert result["source_id"] == "win-mainpc"
    assert result["redacted_events"] == 1
    assert result["trimmed_sessions"] == 1
    assert result["journals_refreshed"] == ["2026-12-12"]

    day = db.get_day_view("2026-12-12")
    pc_rows = day["screen_usage"]["pc_timeline"]
    assert [(r["start_ms"], r["end_ms"]) for r in pc_rows] == [
        (_ms(10, 0), _ms(10, 15)),
        (_ms(10, 45), _ms(11, 0)),
    ]
    assert all(r["source_id"] == "win-mainpc" and r["event_id"] for r in pc_rows)
    assert day["totals"]["pc_active_ms"] == 30 * 60_000
    assert day["totals"]["phone_active_ms"] == 60 * 60_000

    conn = db.connect()
    try:
        original = conn.execute(
            "SELECT kind,payload_json,event_sha256 FROM raw_events WHERE source_id=? AND event_id=?",
            ("win-mainpc", "pc-original"),
        ).fetchone()
        assert original["kind"] == "pc.focus.erased"
        assert json.loads(original["payload_json"]) == {}
        journal = (cfg.data_dir / "journals" / "2026-12-12.md").read_text(encoding="utf-8")
        assert "这段手写内容必须保留。" in journal
        assert "Code.exe" in journal and "30" in journal
    finally:
        conn.close()


def test_erase_tombstone_clips_delayed_uploads_and_is_idempotent(tmp_path: Path) -> None:
    db = KnowMeDB(_settings(tmp_path).db_path)
    start, end = _ms(10, 15), _ms(10, 45)
    erased = db.erase_pc_usage_range("win-mainpc", start, end)
    assert erased["affected_dates"] == ["2026-12-12"]

    # A delayed event that overlaps the erased window can contribute only its retained tail.
    late = _event("late-partial", "pc.focus", _ms(10, 40), _ms(10, 50), "Browser.exe")
    _ingest(db, "win-mainpc", late, "late-partial-batch")
    # An event wholly within the erased range remains only as a digest tombstone.
    hidden = _event("late-hidden", "pc.focus", _ms(10, 20), _ms(10, 30), "Private.exe")
    _ingest(db, "win-mainpc", hidden, "late-hidden-batch")

    day = db.get_day_view("2026-12-12")
    assert [(r["start_ms"], r["end_ms"]) for r in day["screen_usage"]["pc_timeline"]] == [
        (_ms(10, 45), _ms(10, 50)),
    ]

    repeated = db.erase_pc_usage_range("win-mainpc", start, end)
    assert repeated["redacted_events"] == 0
    assert repeated["trimmed_sessions"] == 0
    replay = _ingest(db, "win-mainpc", hidden, "late-hidden-new-batch")
    assert replay["duplicates"] == 1
    assert db.get_day_view("2026-12-12")["totals"]["pc_active_ms"] == 5 * 60_000


def test_private_erase_requires_private_auth_and_device_token(tmp_path: Path) -> None:
    cfg = _settings(tmp_path)
    client = TestClient(create_private_app(cfg, KnowMeDB(cfg.db_path), start_worker=False))
    body = {"device_token": "pc-token", "start_ms": _ms(10, 15), "end_ms": _ms(10, 45)}
    assert client.post("/api/v1/pc/erase", json=body).status_code == 401
    assert client.post(
        "/api/v1/pc/erase", headers={"X-Token": "private-token"}, json={**body, "device_token": "bad"}
    ).status_code == 403
    assert client.post(
        "/api/v1/pc/erase",
        headers={"X-Token": "private-token"},
        json={**body, "end_ms": body["start_ms"]},
    ).status_code == 400
