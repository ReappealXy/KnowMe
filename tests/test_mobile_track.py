"""Public map reads use an isolated SQLite file and in-process ASGI clients."""
from __future__ import annotations

import hashlib
import re
from contextlib import closing
from datetime import datetime, timezone

import pytest
from fastapi.testclient import TestClient

from server.app.config import Settings
from server.app.db import KnowMeDB
from server.app.main_private import create_private_app


ADMIN = "/api/v1/mobile/route-token"
TRACK = "/api/v1/mobile/track/"
DAY = "2026-12-13"
ADMIN_HEADER = {"X-Token": "synthetic-admin"}


@pytest.fixture
def services(tmp_path, monkeypatch):
    cfg = Settings(
        tmp_path, tmp_path / "fixture.db", tmp_path / "backups", None,
        private_token=ADMIN_HEADER["X-Token"], token_to_source={"synthetic-write": "test-phone"},
        amap_enable_regeo=False, amap_enable_grasproad=False,
    )
    # main_write exposes an ASGI application at import time.
    monkeypatch.setattr(Settings, "from_env", classmethod(lambda cls: cfg))
    from server.app import main_write

    class Clock(datetime):
        @classmethod
        def now(cls, tz=None):
            # One minute into Dec 13 in Shanghai, still Dec 12 UTC.
            return datetime(2026, 12, 12, 16, 1, tzinfo=timezone.utc).astimezone(tz)

    monkeypatch.setattr(main_write, "datetime", Clock)
    database = KnowMeDB(cfg.db_path)
    private = TestClient(create_private_app(cfg, database, start_worker=False))
    public = TestClient(
        main_write.create_write_app(cfg, KnowMeDB(cfg.db_path)),
        base_url="https://testserver", follow_redirects=False,
    )
    return private, public, database, cfg


def grant(private):
    response = private.post(ADMIN, headers=ADMIN_HEADER)
    assert response.status_code == 200
    assert response.headers["Cache-Control"] == "no-store"
    token = response.json()["token"]
    assert re.fullmatch(r"km_route_[A-Za-z0-9_-]{43}", token)
    return {"Authorization": "Bearer " + token}


def test_rotation_and_revocation_apply_to_separately_opened_public_db(services):
    private, public, db, _ = services
    first = grant(private)
    assert public.get(TRACK + DAY, headers=first).status_code == 200
    second = grant(private)
    assert second != first
    assert public.get(TRACK + DAY, headers=first).status_code == 401
    assert public.get(TRACK + DAY, headers=second).status_code == 200
    token = second["Authorization"].split()[1]
    with closing(db.connect()) as conn:
        rows = conn.execute("SELECT token_sha256 FROM mobile_route_tokens").fetchall()
        assert [row[0] for row in rows] == [hashlib.sha256(token.encode()).hexdigest()]
        assert token not in "".join(conn.iterdump())
    revoked = private.delete(ADMIN, headers=ADMIN_HEADER)
    assert revoked.headers["Cache-Control"] == "no-store"
    assert revoked.json() == {"ok": True, "revoked": True}
    assert public.get(TRACK + DAY, headers=second).status_code == 401
    assert private.delete(ADMIN, headers=ADMIN_HEADER).json()["revoked"] is False


def test_management_requires_explicit_private_authentication(services):
    private, public, _, cfg = services
    auth = grant(private)
    private.cookies.set("knowme_priv_tok", cfg.private_token)
    assert private.post(ADMIN).status_code == 401
    assert private.delete(ADMIN, headers=auth).status_code == 401
    assert private.get(ADMIN, headers=ADMIN_HEADER).status_code == 405
    assert private.post(ADMIN, params={"token": cfg.private_token}).status_code == 401
    assert public.post(ADMIN, headers=ADMIN_HEADER).status_code == 404
    assert public.delete(ADMIN, headers=ADMIN_HEADER).status_code == 404
    cfg.private_token = ""
    assert private.post(ADMIN, headers=ADMIN_HEADER).status_code == 401
    assert private.delete(ADMIN, headers=ADMIN_HEADER).status_code == 401


def test_mobile_auth_is_bearer_only_https_and_separate_from_ingest(services):
    private, public, _, _ = services
    auth = grant(private)
    public.cookies.set("knowme_priv_tok", auth["Authorization"].split()[1])
    for headers in ({}, {"X-Token": auth["Authorization"].split()[1]},
                    {"Authorization": "Bearer synthetic-admin"}, {"Authorization": "Bearer synthetic-write"}):
        response = public.get(TRACK + DAY, headers=headers)
        assert response.status_code == 401
        assert response.headers["Cache-Control"] == "no-store"
    assert public.get("http://testserver" + TRACK + DAY, headers=auth).status_code == 403
    assert public.get(TRACK + DAY + "/", headers=auth).status_code == 404
    assert public.post("/api/v1/ingest/batch", headers=auth, json={}).status_code == 401
    assert private.get("/api/v1/day/" + DAY, headers=auth).status_code == 401
    for url in ("/api/v1/status", "/api/v1/day/" + DAY, "/api/v1/track/" + DAY, "/openapi.json"):
        assert public.get(url, headers=auth).status_code == 404


def test_only_seven_calendar_dates_in_reporting_timezone(services):
    private, public, _, _ = services
    auth = grant(private)
    for n in range(7, 14):
        result = public.get(TRACK + f"2026-12-{n:02d}", headers=auth)
        assert result.status_code == 200
        assert result.json() == {"type": "FeatureCollection", "coord_sys": "gcj02", "features": []}
    for date in ("2026-12-06", "2026-12-14"):
        assert public.get(TRACK + date, headers=auth).status_code == 403
    for invalid in ("20261213", "2026-12-7", "2026-12-32", DAY + "?view=observed", DAY + "?fmt=gpx"):
        assert public.get(TRACK + invalid, headers=auth).status_code == 400


def test_mobile_matches_published_desktop_map_without_exposing_extra_fields(services):
    private, public, db, _ = services
    auth = grant(private)
    stop = dict(
        seg_type="stay", start_ms=1797091200000, end_ms=1797091800000, duration_s=600,
        center_lat=31.0, center_lon=120.0, place_name="Example", address="excluded-address",
    )
    trip = dict(
        seg_type="trip", start_ms=stop["end_ms"], end_ms=stop["end_ms"] + 60_000, duration_s=60,
        matched_path=[[120.001, 31.0], [120.002, 31.0]], raw_path=[[120.0, 31.0], [120.003, 31.0]],
        mode_guess="walk", distance_m=100.0,
    )
    assert db.publish_spatial_day(DAY, 1, [stop, trip], [])
    mobile = public.get(TRACK + DAY, headers=auth)
    assert mobile.status_code == 200
    assert mobile.headers["Cache-Control"] == "no-store"
    assert mobile.headers["Content-Type"] == "application/geo+json"
    assert "excluded-address" not in mobile.text
    desktop = "/api/v1/track/" + DAY
    matched = private.get(desktop + "?coord=gcj02", headers=ADMIN_HEADER)
    assert matched.json() == mobile.json()
    assert matched.json()["features"][1]["geometry"]["coordinates"] == trip["matched_path"]
    observed = private.get(desktop + "?view=observed&coord=gcj02", headers=ADMIN_HEADER)
    assert observed.json()["features"][1]["geometry"]["coordinates"] == trip["raw_path"]
    gpx = private.get(desktop + "?fmt=gpx", headers=ADMIN_HEADER)
    assert gpx.status_code == 200 and gpx.text.count("<trkpt ") == 2
