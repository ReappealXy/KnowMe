"""Exercise both services against the same temporary storage, as deployed on the host."""
from concurrent.futures import ThreadPoolExecutor
from contextlib import closing
import re

from fastapi.testclient import TestClient
import pytest

from server.app.config import Settings
from server.app.db import KnowMeDB
from server.app.main_private import create_private_app
from server.app.schemas import local_day_bounds_ms


BASE = "/api/v1/mobile/"
ADMIN = BASE + "access-token/"
DAY = "2026-01-15"
START = local_day_bounds_ms(DAY)[0]


@pytest.fixture
def cfg(tmp_path):
    return Settings(
        tmp_path, tmp_path / "fixture.db", tmp_path / "backups", None,
        private_token="example-admin", token_to_source={"example-write": "device"},
        amap_enable_regeo=False, amap_enable_grasproad=False,
    )


@pytest.fixture
def services(cfg, monkeypatch):
    monkeypatch.setattr(Settings, "from_env", classmethod(lambda cls: cfg))
    from server.app.main_write import create_write_app
    store = KnowMeDB(cfg.db_path)
    private = TestClient(create_private_app(cfg, store, start_worker=False))
    private.headers["X-Token"] = cfg.private_token
    public = TestClient(create_write_app(cfg), base_url="https://testserver", follow_redirects=False)
    return private, public, store


def grant(private, scope):
    result = private.post(ADMIN + scope)
    assert result.status_code == 200 and result.headers["Cache-Control"] == "no-store"
    token = result.json()["token"]
    assert re.fullmatch("km_" + scope + "_[A-Za-z0-9_-]{43}", token)
    return {"Authorization": "Bearer " + token}


def test_phone_grant_requires_unique_explicit_source(tmp_path, monkeypatch):
    env_file = tmp_path / "no-env"
    monkeypatch.setenv("KNOWME_PRIVATE_TOKEN", "example-admin")
    monkeypatch.setenv("KNOWME_DEVICE_TOKENS", "phone:one,desktop:two")
    monkeypatch.delenv("KNOWME_MOBILE_LIFE_SOURCE", raising=False)
    assert not Settings.from_env(env_file).allows_mobile_life("one")
    monkeypatch.setenv("KNOWME_MOBILE_LIFE_SOURCE", " phone ")
    cfg = Settings.from_env(env_file)
    assert cfg.allows_mobile_life("one")
    assert not cfg.allows_mobile_life("two")
    for bindings in (
        "phone:one,phone:two", "desktop:one,phone:one", "phone:one,desktop:one",
        "phone-2:one", "Phone:one", "phone:example-admin", "phone:km_route_test",
        "phone:km_health_test", "phone:km_life_test",
    ):
        monkeypatch.setenv("KNOWME_DEVICE_TOKENS", bindings)
        cfg = Settings.from_env(env_file)
        assert not any(cfg.allows_mobile_life(token) for token in cfg.token_to_source)


def test_phone_upload_token_reuses_mobile_life_routes_only(services, cfg):
    private, public, _ = services
    cfg.token_to_source = {"phone-upload": "phone", "pc-upload": "pc", "other-upload": "phone-2"}
    cfg.mobile_life_source = "phone"
    phone = {"Authorization": "Bearer phone-upload"}
    journal = BASE + "journal/" + DAY
    note = dict(handwritten="一条记录", expected_revision="missing")
    route = private.post(BASE + "route-token").json()["token"]
    for token, source in cfg.token_to_source.items():
        event = dict(event_id=source, occurred_ms=START, kind="collector.status", payload={"state": "ok"})
        batch = dict(batch_id=source, sent_at_ms=START, events=[event])
        response = public.post("/api/v1/ingest/batch", json=batch, headers={"Authorization": "Bearer " + token})
        assert response.json()["source_id"] == source
    for token in ("pc-upload", "other-upload", route, "example-admin"):
        headers = {"Authorization": "Bearer " + token}
        assert public.get(BASE + "health/status", headers=headers).status_code == 401
        assert public.get(BASE + "history/" + DAY, headers=headers).status_code == 401
        assert public.post(journal, headers=headers, json=note).status_code == 401
    for path in ("health/status", "health/" + DAY, "status", "dates", "day/" + DAY,
                 "history/" + DAY + "?days=7", "trends/" + DAY + "?days=7", "journal/" + DAY, "places"):
        response = public.get(BASE + path, headers=phone)
        assert response.status_code == 200 and response.headers["Cache-Control"] == "no-store"
    assert public.post(journal, headers=phone, json=note).json()["handwritten"] == note["handwritten"]
    place = dict(label="图书馆", lat=31.0, lon=121.0)
    place_id = public.post(BASE + "places", json=place, headers=phone).json()["place_id"]
    assert public.delete(BASE + "places/" + str(place_id), headers=phone).json()["deleted"]
    assert public.get(BASE + "track/" + DAY, headers=phone).status_code == 401
    private.headers.pop("X-Token")
    assert private.post(ADMIN + "life", headers=phone).status_code == 401
    assert private.get("/api/v1/day/" + DAY, headers=phone).status_code == 401


def test_phone_upload_grant_requires_bearer_https_and_follows_rotation(services, cfg):
    private, public, _ = services
    cfg.mobile_life_source = "device"
    endpoint = BASE + "status"
    phone = {"Authorization": "Bearer example-write"}
    grant_life = grant(private, "life")
    grant_health = grant(private, "health")
    assert public.get(endpoint, headers=phone).status_code == 200
    assert public.get("http://testserver" + endpoint, headers=phone).status_code == 403
    assert public.get(endpoint, headers={"X-Token": "example-write"}).status_code == 401
    assert public.get(endpoint, headers=list(phone.items()) * 2).status_code == 401
    assert public.get(endpoint + "?token=example-write").status_code == 401
    assert public.get(endpoint + "?token=example-write", headers=phone).status_code == 400
    assert public.get(endpoint, headers=grant_health).status_code == 403
    cfg.token_to_source = {"replacement": "device"}
    replacement = {"Authorization": "Bearer replacement"}
    assert public.get(endpoint, headers=phone).status_code == 401
    assert public.get(endpoint, headers=replacement).status_code == 200
    cfg.token_to_source.clear()
    assert public.get(endpoint, headers=replacement).status_code == 401
    assert public.get(endpoint, headers=grant_life).status_code == 200
    assert public.get(BASE + "health/status", headers=grant_health).status_code == 200


def test_scopes_rotation_and_revoke(services):
    private, public, store = services
    health = grant(private, "health")
    life = grant(private, "life")
    old = private.post(BASE + "route-token").json()["token"]
    with closing(store.connect()) as conn:
        dump = "".join(conn.iterdump())
        for headers in (health, life):
            assert headers["Authorization"].split()[1] not in dump
    endpoint = BASE + "health/status"
    for headers in (health, life):
        assert public.get(endpoint, headers=headers).headers["Cache-Control"] == "no-store"
        assert public.get("http://testserver" + endpoint, headers=headers).status_code == 403
    for token in (old, "example-write", "example-admin"):
        assert public.get(endpoint, headers={"Authorization": f"Bearer {token}"}).status_code == 401
    for path in ("day/" + DAY, "history/" + DAY, "dates", "status", "journal/" + DAY, "places"):
        assert public.get(BASE + path, headers=health).status_code == 403
    assert public.post(BASE + "places", headers=health, json={}).status_code == 403
    assert public.get(BASE + "track/" + DAY, headers=life).status_code == 401
    assert public.post(ADMIN + "life", headers=life).status_code == 404
    assert public.get(endpoint + "?token=value", headers=life).status_code == 400
    assert public.get(BASE + "health/2026-02-30", headers=life).status_code == 400
    assert public.get(BASE + "history/" + DAY + "?days=8", headers=life).status_code == 422
    assert public.get(BASE + "trends/" + DAY + "?days=32", headers=life).status_code == 422
    renewed = grant(private, "life")
    assert public.get(endpoint, headers=life).status_code == 401
    assert public.get(endpoint, headers=renewed).status_code == 200
    assert private.delete(ADMIN + "life").json()["revoked"]
    assert public.get(endpoint, headers=renewed).status_code == 401
    assert public.get(endpoint, headers=health).status_code == 200
    private.headers.pop("X-Token")
    private.cookies.set("knowme_priv_tok", "example-admin")
    assert private.post(ADMIN + "life").status_code == 401
    assert private.delete(ADMIN + "health").status_code == 401


def test_compression_on_mobile_reads_preserves_data_and_auth(services, cfg):
    _, public, store = services
    cfg.mobile_life_source = "device"
    url = BASE + "day/" + DAY
    with closing(store.connect()) as conn:
        conn.executemany(
            """INSERT INTO usage_sessions(local_date,device_kind,source_id,app_id,start_ms,end_ms,duration_ms)
               VALUES (?, 'phone', 'device', 'reader', ?, ?, 5000)""",
            [(DAY, START + i * 10000, START + i * 10000 + 5000) for i in range(100)],
        )
    assert public.get(url, headers={"Accept-Encoding": "gzip"}).status_code == 401
    public.headers["Authorization"] = "Bearer example-write"
    plain = public.get(url, headers={"Accept-Encoding": "identity"})
    zipped = public.get(url, headers={"Accept-Encoding": "gzip"})
    assert plain.status_code == zipped.status_code == 200
    assert "Content-Encoding" not in plain.headers
    assert zipped.headers["Content-Encoding"] == "gzip"
    assert zipped.headers["Cache-Control"] == "no-store"
    assert "accept-encoding" in zipped.headers["Vary"].lower()
    assert int(zipped.headers["Content-Length"]) < len(plain.content)
    assert zipped.json() == plain.json()
    assert zipped.headers["ETag"] == plain.headers["ETag"]
    checked = public.get(url, headers={"Accept-Encoding": "gzip", "If-None-Match": plain.headers["ETag"]})
    assert checked.status_code == 304 and not checked.content
    assert checked.headers["Cache-Control"] == "no-store"
    assert checked.headers["Vary"] == "Accept-Encoding"
    assert checked.headers["ETag"] == zipped.headers["ETag"]
    assert "Content-Encoding" not in checked.headers


def test_snapshot_validator_covers_mobile_offline_reads_only(services):
    private, public, store = services
    life = grant(private, "life")
    health = grant(private, "health")
    for path in (
        "health/dates", "health/status", "health/" + DAY, "health/trends/" + DAY + "?days=7",
        "dates", "status", "day/" + DAY, "trends/" + DAY + "?days=30", "history/" + DAY + "?days=7",
    ):
        credentials = health if path.startswith("health/") else life
        original = public.get(BASE + path, headers=credentials)
        assert original.status_code == 200
        tag = original.headers["ETag"]
        assert re.fullmatch(r'W/"[a-f0-9]{64}"', tag)
        # GET uses weak comparison even when the client sends a strong tag.
        unchanged = public.get(
            BASE + path, headers={**credentials, "If-None-Match": '"unrelated,quoted", ' + tag.removeprefix("W/")},
        )
        assert unchanged.status_code == 304 and not unchanged.content
        assert unchanged.headers["ETag"] == tag
        assert unchanged.headers["Cache-Control"] == "no-store"
    for endpoint in ("journal/" + DAY, "places"):
        read = public.get(BASE + endpoint, headers={**life, "If-None-Match": "*"})
        assert read.status_code == 200 and "ETag" not in read.headers

    # A valid tag is never sufficient to get a response when a code is denied.
    endpoint = BASE + "day/" + DAY
    tag = public.get(endpoint, headers=life).headers["ETag"]
    for auth, status in (({}, 401), (health, 403), ({"Authorization": "Bearer example-write"}, 401)):
        denied = public.get(endpoint, headers={**auth, "If-None-Match": tag})
        assert denied.status_code == status and "ETag" not in denied.headers
    denied = public.get("http://testserver" + endpoint, headers={**life, "If-None-Match": tag})
    assert denied.status_code == 403 and "ETag" not in denied.headers
    private.delete(ADMIN + "life")
    denied = public.get(endpoint, headers={**life, "If-None-Match": tag})
    assert denied.status_code == 401 and "ETag" not in denied.headers
    malformed = public.get(BASE + "health/2026-02-30", headers={**health, "If-None-Match": "*"})
    assert malformed.status_code == 400 and "ETag" not in malformed.headers

    endpoint = BASE + "health/" + DAY
    tag = public.get(endpoint, headers=health).headers["ETag"]
    with closing(store.connect()) as conn:
        conn.execute("INSERT INTO health_timeseries(metric,ts_ms,val) VALUES ('steps_min',?,42)", (START,))
    changed = public.get(endpoint, headers={**health, "If-None-Match": tag})
    assert changed.status_code == 200 and changed.headers["ETag"] != tag
    assert changed.json()["health_summary"]["steps"] == 42


def test_health_projection_and_usage_trends(services):
    private, public, store = services
    with closing(store.connect()) as conn:
        conn.executemany(
            "INSERT INTO health_timeseries(metric,ts_ms,val) VALUES (?,?,?)",
            [("steps_min", START, 5), ("steps_min", START + 60000, 15), ("spo2", START, 97)],
        )
        conn.execute(
            """INSERT INTO workouts(sport_id,sport_type,sport_name,start_ms,end_ms,duration_s,route_json,updated_ms)
               VALUES('secret-id','run','跑步',?,?,60,'secret-route',?)""",
            (START, START + 60000, START),
        )
        conn.execute(
            """INSERT INTO sleep_records(sleep_id,local_date,bed_ms,wake_ms,total_min,updated_ms)
               VALUES('secret-sleep',?,?,?,?,?)""", (DAY, START - 60000, START, 1, START)
        )
        for kind, app, start, end in (("phone", "A", 0, 6), ("phone", "B", 4, 10), ("pc", "C", 3, 12)):
            conn.execute(
                """INSERT INTO usage_sessions(local_date,device_kind,source_id,app_id,win_title,start_ms,end_ms,duration_ms)
                   VALUES (?,?,'secret-device',?,'secret-title',?,?,?)""",
                (DAY, kind, app, START + start * 60000, START + end * 60000, (end-start) * 60000),
            )
        conn.execute("INSERT INTO sync_cursors VALUES('mihealth_last_sync','secret-details',?)", (START,))
    store.save_health_sync_result("登录已失效")
    public.headers.update(grant(private, "health"))
    health = public.get(BASE + "health/" + DAY).json()
    assert health["health_summary"]["spo2_series"] == [[START, 97]]
    assert health["sleep"][0]["total_min"] == 1
    assert health["workouts"][0]["sport_name"] == "跑步"
    assert not {"totals", "screen_usage", "spatial_segments"}.intersection(health)
    assert "secret-" not in str(health)
    assert public.get(BASE + "health/dates").json()["dates"] == [DAY]
    status = public.get(BASE + "health/status").json()
    assert status["sync"]["last_success_ms"] == START and status["sync"]["error"] == "登录已失效"
    assert "pc_ms" not in status and "secret-" not in str(status)
    trend = public.get(BASE + "health/trends/" + DAY + "?days=7").json()["days"]
    assert len(trend) == 7 and trend[-1]["steps"] == 20 and "phone_ms" not in trend[-1]
    public.headers.update(grant(private, "life"))
    data = public.get(BASE + "day/" + DAY).json()
    assert "secret-" not in str(data) and len(data["screen_usage"]["phone_timeline"]) == 2
    assert public.get(BASE + "status").json()["pc_ms"] == START + 12 * 60000
    days = public.get(BASE + "trends/" + DAY + "?days=30").json()["days"]
    assert len(days) == 30 and days[-1]["screen_union_ms"] == 12 * 60000
    assert days[-1]["night_ms"] == days[-1]["phone_ms"] == days[-1]["longest_ms"] == 10 * 60000
    assert len(days[-1]["phone_apps"]) == 2 and days[-1]["pc_ms"] == 9 * 60000


def test_trends_only_query_selected_range_and_skip_empty_days(services, monkeypatch):
    private, public, store = services
    with closing(store.connect()) as conn:
        conn.executemany(
            "INSERT INTO health_timeseries(metric,ts_ms,val) VALUES ('steps_min',?,?)",
            [(START - 1, 3), (START, 9), (START + 86400000, 4)],
        )
    public.headers.update(grant(private, "health"))
    assert public.get(BASE + "health/dates").json()["dates"] == ["2026-01-14", DAY, "2026-01-16"]
    def reject_full_day(*args, **kwargs):
        pytest.fail("A trend request should never load the full day")
    monkeypatch.setattr(KnowMeDB, "get_day_view", reject_full_day)
    result = public.get(BASE + "health/trends/" + DAY + "?days=3")
    assert [row["steps"] for row in result.json()["days"]] == [None, 3, 9]


def test_old_history_breaks_and_alias_management(services):
    private, public, store = services
    public.headers.update(grant(private, "life"))
    path = [[121 + i / 10000, 31] for i in range(256)]
    trip = dict(seg_type="trip", duration_s=600, start_ms=START, end_ms=START + 600000,
                raw_path=path, distance_m=1000)
    gap = dict(seg_type="gap", duration_s=300, start_ms=trip["end_ms"], end_ms=START + 900000,
               gap_reason="signal_loss")
    assert store.publish_spatial_day(DAY, 1, [trip, gap], [])
    assert public.get(BASE + "dates").json()["track_dates"] == [DAY]
    daily = public.get(BASE + "history/" + DAY).json()
    assert len(daily["features"][0]["geometry"]["coordinates"]) == 256
    weekly = public.get(BASE + "history/2026-01-20?days=7").json()
    assert weekly["gaps"][0]["gap_reason"] == "signal_loss"
    assert weekly["features"][0]["properties"]["date"] == DAY
    points = weekly["features"][0]["geometry"]["coordinates"]
    assert len(points) == 128 and points[0] == path[0] and points[-1] == path[-1]
    body = dict(label="图书馆", lat=31.0, lon=121.0)
    place_id = public.post(BASE + "places", json=body).json()["place_id"]
    body.update(id=place_id, label="书店")
    assert public.post(BASE + "places", json=body).json()["place_id"] == place_id
    assert public.get(BASE + "places").json()["places"] == [dict(**body, radius_m=90)]
    assert public.delete(BASE + "places/" + str(place_id)).json()["deleted"]
    assert public.post(BASE + "places", json=body).status_code == 404


def test_shared_journal_compare_and_swap(services):
    private, public, _ = services
    public.headers.update(grant(private, "life"))
    phone = BASE + "journal/" + DAY
    desktop = "/api/v1/mobile-journal/" + DAY
    web = "/api/v1/journal/" + DAY
    assert public.get(phone).json()["revision"] == "missing"
    assert public.post(phone, json={"handwritten": "first"}).status_code == 422
    note = dict(handwritten="今天\n#散步", expected_revision="missing")
    saved = public.post(phone, json=note).json()
    assert saved == private.get(desktop).json()
    web_entry = private.get(web).json()
    assert web_entry["revision"] == saved["revision"]
    assert note["handwritten"] in web_entry["markdown"]
    assert private.post(desktop, json=note).status_code == 409
    assert public.post(phone, json=dict(handwritten="<!-- KNOWME:AUTO:END -->",
                                       expected_revision=saved["revision"])).status_code == 400
    with ThreadPoolExecutor(2) as pool:
        futures = [
            pool.submit(client.post, url, json=dict(handwritten=msg, expected_revision=saved["revision"]))
            for client, url, msg in [(private, desktop, "电脑"), (public, phone, "手机")]
        ]
    results = [f.result() for f in futures]
    assert sorted(r.status_code for r in results) == [200, 409]
    accepted = next(r.json() for r in results if r.status_code == 200)
    assert private.get(desktop).json() == public.get(phone).json() == accepted
