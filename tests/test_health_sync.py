import threading
import time

from fastapi.testclient import TestClient

from server.app import mihealth_bridge as bridge
from server.app.config import Settings
from server.app.main_private import create_private_app


def test_background_health_sync_is_immediate_shared_and_reports_final_result(tmp_path, monkeypatch):
    entered, release, imported = threading.Event(), threading.Event(), threading.Event()
    calls = []

    def simulate(db, cache, days, on_import):
        calls.append(days)
        entered.set()
        assert release.wait(5)
        on_import()
        assert imported.wait(5)
        return {"ok": True, "sleep_imported": 4}

    monkeypatch.setattr(bridge, "sync_mihealth_to_knowme", simulate)
    monkeypatch.setattr(bridge, "MIHEALTH_CFG", tmp_path / "absent")
    cfg = Settings(data_dir=tmp_path, db_path=tmp_path / "test.db", backup_dir=tmp_path,
                   private_token="test-only", token_to_source={}, legacy_lifelog_db=None)
    client = TestClient(create_private_app(cfg, start_worker=False))
    prefix = "/api/v1/mihealth/"
    assert client.get(prefix+"status").status_code == 401
    assert client.post(prefix+"sync?background=true").status_code == 401
    client.headers["X-Token"] = cfg.private_token
    assert client.get(prefix+"status").json()["sync"]["state"] == "idle"
    job = client.post(prefix+"sync?days=7&background=true").json()["sync"]
    assert entered.wait(2)
    assert job["state"] == "running" and job["stage"] == "fetching"
    assert client.post(prefix+"sync?days=30&background=true").json()["sync"] == job
    assert calls == [7]

    def wait_for(key, field, expected):
        for _ in range(100):
            reply = client.get(prefix+"status", params={"id": key})
            assert reply.headers["cache-control"] == "no-store"
            status = reply.json()["sync"]
            if status[field] == expected:
                return status
            time.sleep(.01)
        raise AssertionError(status)

    release.set()
    wait_for(job["id"], "stage", "importing")
    imported.set()
    wait_for(job["id"], "state", "succeeded")
    assert client.post(prefix+"sync?days=30").json() == {"ok": True, "sleep_imported": 4}
    assert calls == [7, 30]

    def fail_job(*args, **kwargs):
        raise TimeoutError("timeout with internal account data")
    monkeypatch.setattr(bridge, "sync_mihealth_to_knowme", fail_job)
    other = client.post(prefix+"sync?background=true").json()["sync"]
    assert job["id"] != other["id"]
    failed = wait_for(other["id"], "state", "failed")
    assert "超时" in failed["error"] and "internal" not in str(failed)
    wait_for(job["id"], "state", "succeeded")
    assert client.get(prefix+"status?id=missing").json()["sync"]["state"] == "idle"


def test_health_login_and_cache_errors_are_distinct():
    assert "绑定" in bridge._sync_error({"reason":"mihealth_not_logged_in"}, "fetching")
    assert "导入" in bridge._sync_error({"reason":"raw_cache_db_missing"}, "importing")


def test_background_sync_system_exit_is_reported_as_failed(tmp_path, monkeypatch):
    def exit_sync(*args, **kwargs):
        raise SystemExit(2)

    monkeypatch.setattr(bridge, "sync_mihealth_to_knowme", exit_sync)
    cfg = Settings(data_dir=tmp_path, db_path=tmp_path / "test.db", backup_dir=tmp_path,
                   private_token="test-only", token_to_source={}, legacy_lifelog_db=None)
    client = TestClient(create_private_app(cfg, start_worker=False))
    client.headers["X-Token"] = cfg.private_token

    job = client.post("/api/v1/mihealth/sync?background=true").json()["sync"]
    for _ in range(100):
        status = client.get("/api/v1/mihealth/status", params={"id": job["id"]}).json()["sync"]
        if status["state"] != "running":
            break
        time.sleep(.01)
    assert status["state"] == "failed"
    assert status["error"] == bridge._sync_error({"error": "401"}, "fetching")


def test_health_dates_endpoint_is_authenticated_and_empty_on_new_database(tmp_path):
    cfg = Settings(data_dir=tmp_path, db_path=tmp_path / "test.db", backup_dir=tmp_path,
                   private_token="test-only", token_to_source={}, legacy_lifelog_db=None)
    client = TestClient(create_private_app(cfg, start_worker=False))
    assert client.get("/api/v1/mihealth/dates").status_code == 401
    client.headers["X-Token"] = cfg.private_token
    assert client.get("/api/v1/mihealth/dates").json() == {"ok": True, "dates": []}
