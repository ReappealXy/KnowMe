"""End-to-end desktop companion contracts, using temporary storage and simulated input."""
from datetime import datetime
import io
import json
from pathlib import Path
import subprocess
import sys
from types import SimpleNamespace
import urllib.error
import urllib.request

import pytest

if sys.platform != "win32":
    pytest.skip("Windows companion", allow_module_level=True)

WINDOWS = Path(__file__).resolve().parents[1] / "clients" / "windows"
sys.path.insert(0, str(WINDOWS))

import knowme_companion as api
import knowme_gui as gui
import knowme_tray as tray

DAY = "2026-12-13"
START = int(datetime(2026, 12, 13, 23, 59, 30).timestamp() * 1000)
EDITOR = ("Code.exe", "VS Code", "编辑", "")
VIDEO = ("Douyin.exe", "抖音", "直播", "")
READER = ("Acrobat.exe", "阅读", "chapter.pdf", "")


@pytest.fixture()
def sim(tmp_path, monkeypatch):
    m = dict(visible={}, playing=set(), audible=set(), paused=set(), display_required=False, gamepad_ms=0)
    state = SimpleNamespace(now=START, last=START, raw=EDITOR, locked=False, m=m)
    clock = SimpleNamespace(time=lambda: state.now / 1000)
    monkeypatch.setattr(gui, "time", clock)
    monkeypatch.setattr(api, "time", clock)
    monkeypatch.setattr(gui, "get_idle_seconds", lambda: (state.now - state.last) / 1000)
    monkeypatch.setattr(gui, "get_foreground_app_detail", lambda: state.raw)
    monkeypatch.setattr(gui, "foreground_id", lambda: "wnd")
    monkeypatch.setattr(gui, "is_workstation_locked", lambda: state.locked)

    app = state.app = api.Companion(tmp_path, offline=True)
    monkeypatch.setattr(app.probe, "snapshot", lambda: m)
    state.call = lambda endpoint, body=None: app.dispatch("/api/local/" + endpoint, body)
    state.day = lambda day=DAY: state.call("pc_day?date=" + day)

    def tick(t):
        state.now = START + t*1000
        app._sample(state.now)
    state.tick = tick
    yield state
    app.close()


def test_media_does_not_replace_frontmost_editor_or_double_charge_time(sim):
    sim.m["playing"].add("douyin.exe")
    sim.m["visible"]["douyin.exe"] = VIDEO
    for t in range(0, 322, 3):
        sim.tick(t)
    before, after = sim.day(), sim.day("2026-12-14")
    for day, seconds in [(before, 30), (after, 291)]:
        assert day["total_ms"] == seconds * 1000
        assert {a["exe"] for a in day["apps"]} == {"Code.exe"}
        mark, = day["annotations"]
        assert mark["kind"] == "media" and mark["exe"] == "Douyin.exe"
        assert mark["duration_ms"] == seconds * 1000
    assert sim.call("state")["cur_app"]["exe"] == "Code.exe"
    assert all(row["payload"]["exe"] == "Code.exe" for row in sim.app.queue.peek_batch())
    sim.locked = True
    sim.tick(322)
    assert sim.call("state")["annotations"] == []
    assert sim.day("2026-12-14")["annotations"][0]["duration_ms"] == 292_000


def test_reader_and_gamepad_coexist_pause_restart_and_erasure(sim, tmp_path):
    sim.raw = READER
    sim.m["gamepad_ms"] = START
    sim.tick(0)
    sim.tick(1)
    assert {x["kind"] for x in sim.call("state")["annotations"]} == {"reading", "gamepad"}
    for t in range(2, 22):
        sim.tick(t)
    assert [x["kind"] for x in sim.call("state")["annotations"]] == ["reading"]
    pause = sim.call("pause", {"minutes": 30})
    assert pause["paused"] and sim.call("state")["paused_until_s"] == START/1000 + 21 + 1800
    other = api.Companion(tmp_path, offline=True)
    try:
        day = other.dispatch("/api/local/pc_day?date=" + DAY)
        assert day["total_ms"] == 21000
        assert {x["kind"]: x["duration_ms"] for x in day["annotations"]} == {"reading": 21000, "gamepad": 2000}
        assert other.dispatch("/api/local/state")["paused"]
    finally:
        other.close()
    assert not sim.call("pause", {"minutes": 0})["paused"]
    assert sim.call("erase", {"minutes": 15})["ok"]
    assert not sim.day()["annotations"] and not sim.day()["total_ms"]


def test_long_idle_retracts_pending_reader_labels_and_queue(sim):
    sim.raw = READER
    for t in range(0, 901, 5):
        sim.tick(t)
    for day in [sim.day(), sim.day("2026-12-14")]:
        assert not day["total_ms"] and not day["annotations"]
    assert not sim.app.queue.peek_batch()


def test_missed_window_at_idle_boundary_still_retracts_all_299_seconds(sim):
    for t in range(0, 296, 5):
        sim.tick(t)
    sim.raw = None
    sim.tick(299)
    sim.raw = EDITOR
    sim.tick(300)
    assert sim.day()["total_ms"] == sim.day("2026-12-14")["total_ms"] == 0
    assert not sim.app.queue.peek_batch()


def test_continuous_missing_window_at_idle_boundary_retracts_old_time(sim):
    for t in range(0, 296, 5):
        sim.tick(t)
    sim.raw = None
    sim.tick(299)
    sim.tick(300)
    sim.raw = EDITOR
    sim.last = START + 301000
    sim.tick(301)
    assert sim.day()["total_ms"] == sim.day("2026-12-14")["total_ms"] == 0


def test_suspend_gap_and_manual_clip_are_consistent(sim):
    sim.raw = VIDEO
    sim.m["playing"].add("douyin.exe")
    for t in range(0, 76, 5):
        sim.tick(t)
    assert sim.call("erase", {"minutes": 1})["ok"]
    day = sim.day()
    assert day["total_ms"] == day["annotations"][0]["duration_ms"] == 15000
    assert not sim.day("2026-12-14")["annotations"]
    sim.tick(80)
    sim.tick(85)
    sim.tick(3600)
    next_day = sim.day("2026-12-14")
    assert next_day["annotations"][0]["duration_ms"] == next_day["total_ms"] == 5000


def test_extension_reports_and_blacklist_via_narrow_http_endpoint(sim):
    sim.raw = ("chrome.exe", "Chrome", "title", "")
    server = api.start_extension_listener(sim.app, 0)
    url = f"http://127.0.0.1:{server.server_address[1]}/api/local/"
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    try:
        data = {"browser": "Google Chrome", "tab_id": 7, "window_focused": True,
                "title": "页面", "url": "https://example.org/watch", "domain": "example.org"}
        body = json.dumps(data).encode()
        headers = {"Origin": "chrome-extension://test", "Content-Type": "application/json"}
        request = urllib.request.Request(url + "browser_event", body, headers)
        with opener.open(request, timeout=3) as response:
            assert json.load(response)["ok"]
        with pytest.raises(urllib.error.HTTPError):
            opener.open(urllib.request.Request(url + "config", body, headers), timeout=3)
        bad = urllib.request.Request(url + "browser_event", body, {**headers, "Origin": "https://example.org"})
        with pytest.raises(urllib.error.HTTPError):
            opener.open(bad, timeout=3)
    finally:
        server.shutdown()
        server.server_close()
    sim.tick(0)
    sim.tick(2)
    assert sim.day()["websites"][0]["pages"][0]["title"] == "页面"
    assert sim.call("blacklist_domain_add", {"domain": "example.org"})["ok"]
    sim.tick(3)
    assert not sim.call("state")["cur_app"]


def test_companion_does_not_echo_tokens_and_routes_remote_day(sim, monkeypatch):
    assert sim.call("config", {"private_url": "https://example.invalid", "private_token": "test-data",
                               "device_token": "test-data", "hud_enabled": False})["ok"]
    config = sim.call("config")["config"]
    assert config["device_token_set"] and config["private_token_set"]
    assert "private_token" not in config and "device_token" not in config
    assert not sim.call("state")["hud_enabled"]
    assert sim.app.dispatch("/api/remote/day/" + DAY)["offline"]
    assert not sim.app.dispatch("https://example.invalid/api/remote/day/" + DAY)["ok"]

    def answer(request, timeout):
        assert request.full_url == "https://example.invalid/api/v1/day/" + DAY
        assert request.get_header("X-token") == "test-data"
        return io.BytesIO(b'{"spatial_segments":[]}')
    monkeypatch.setattr(urllib.request, "build_opener", lambda *args: SimpleNamespace(open=answer))
    sim.app.offline = False
    assert sim.app.dispatch("/api/remote/day/" + DAY) == {"spatial_segments": []}


def test_mobile_journal_routes_and_local_notes_are_separate(sim, monkeypatch, tmp_path):
    sim.app.cfg.update(private_url="https://example.invalid", private_token="test", journal_dir=str(tmp_path))
    sim.app.offline = False
    block = api.journal_store.START + "\n摘要\n" + api.journal_store.END
    remote = dict(auto_block=block, markdown="# 日期\n\n" + block + "\n\n手机手写区")
    monkeypatch.setattr(gui, "fetch_journal", lambda *args: remote)
    local = sim.call("journal?date=" + DAY)
    assert local["handwritten"] == "" and local["auto_block"] == block
    api.journal_store.refresh(tmp_path, DAY, remote)
    assert sim.call("journal?date=" + DAY)["handwritten"] == ""

    def answer(request, timeout):
        assert request.full_url == "https://example.invalid/api/v1/mobile-journal/" + DAY
        if request.get_method() == "GET":
            return io.BytesIO(b'{"handwritten":"mobile","revision":"one"}')
        assert json.loads(request.data) == {"handwritten": "change", "expected_revision": "one"}
        raise urllib.error.HTTPError(request.full_url, 409, "Conflict", {}, None)

    monkeypatch.setattr(urllib.request, "build_opener", lambda *args: SimpleNamespace(open=answer))
    path = "/api/remote/mobile-journal/" + DAY
    assert sim.app.dispatch(path)["handwritten"] == "mobile"
    assert sim.app.dispatch(path, {"handwritten": "change", "expected_revision": "one"})["conflict"]
    assert not sim.app.dispatch(path + "/upload", {})["ok"]


def test_anonymous_tab_reset_does_not_fall_back_to_raw_window_title(sim):
    sim.raw = ("chrome.exe", "Chrome", "private search - GitHub - Google Chrome", "")
    sim.app.update_browser_event(dict(browser="Google Chrome", tab_id=-1,
                                      window_focused=False, window_minimized=True))
    sim.tick(0)
    sim.tick(4)
    assert not sim.day()["timeline"]
    assert not sim.call("state")["cur_app"]
    sim.app.update_browser_event(dict(browser="Google Chrome", tab_id=14, window_focused=True,
                                      domain="example.org", title="public"))
    sim.tick(5)
    sim.tick(7)
    assert sim.day()["web_total_ms"] == 2000
    assert sim.day()["websites"][0]["domain"] == "example.org"


def test_legacy_bootstrap_and_config_with_windows_utf8_bom(tmp_path, monkeypatch):
    pointer = tmp_path / "bootstrap.json"
    storage = tmp_path / "旧资料"
    storage.mkdir()
    pointer.write_text(json.dumps({"data_dir": str(storage)}, ensure_ascii=False), "utf-8-sig")
    (storage / "desktop_config.json").write_text(json.dumps({
        "private_url": "https://example.invalid", "private_token": "test-only",
        "media_limit_min": 90, "blacklist_exes": ["Code.exe"]
    }), "utf-8-sig")
    monkeypatch.delenv("KNOWME_DATA_DIR", raising=False)
    monkeypatch.setattr(tray, "BOOTSTRAP_FILE", pointer)
    assert tray.resolve_data_dir() == storage
    app = api.Companion(tray.resolve_data_dir(), offline=True)
    try:
        initial = app.dispatch("/api/local/config")["config"]
        assert initial["private_token_set"] and initial["blacklist_exes"] == ["Code.exe"]
        assert app.dispatch("/api/local/config", {"hud_enabled": False})["ok"]
        saved = json.loads(app.cfg_path.read_text("utf-8"))
        assert saved["private_token"] == "test-only" and saved["media_limit_min"] == 90
    finally:
        app.close()


def test_stdio_utf8_journal_revision_and_isolation(tmp_path):
    script = str(WINDOWS / "knowme_companion.py")
    note = dict(date=DAY, handwritten="你好，知我\n第二行", expected_revision="missing")
    lines = [
        {"path": "/api/local/config"},
        {"path": "/api/local/journal", "body": note},
        {"path": "/api/local/journal", "body": note},
        {"path": "/api/local/journal?date=" + DAY},
        {"path": "/api/local/pc_day?date=" + DAY},
    ]
    inputs = ("bad-json\n" + "".join(json.dumps(l, ensure_ascii=False) + "\n" for l in lines)).encode()
    result = subprocess.run([sys.executable, script, "--self-test"], cwd=tmp_path, input=inputs,
                            capture_output=True, timeout=30, check=True)
    malformed, config, saved, conflict, fetched, empty = map(json.loads, result.stdout.splitlines())
    assert not malformed["ok"]
    assert saved["ok"] and conflict["conflict"] and fetched["handwritten"] == note["handwritten"]
    assert empty["total_ms"] == 0
    assert not result.stderr
    assert not Path(config["config"]["app_dir"]).exists()


def test_v2_history_preserves_originals_during_storage_move(tmp_path, monkeypatch):
    old, target = tmp_path / "old", tmp_path / "target"
    monkeypatch.setenv("KNOWME_DATA_DIR", str(old))
    pointers = []
    monkeypatch.setattr(gui, "save_custom_data_dir_pointer", pointers.append)
    path = old / "pc_queue.db"
    gui.LocalEventQueue(path)
    gui.LocalStatsDB(path).record_session(
        "old-pc", "chrome.exe", "Chrome", "旧网页", START, START + 5000, "example.org",
        "https://example.org/archive", window_id="window1", visit_id="visit1")
    (old / "desktop_config.json").write_text(
        json.dumps({"hud_enabled": False, "journal_dir": str(old / "journals")}), "utf-8")
    app = api.Companion(old, offline=True)
    try:
        assert not app.dispatch("/api/local/state")["hud_enabled"]
        before = app.dispatch("/api/local/pc_day?date=" + DAY)
        assert before["annotations"] == [] and before["web_total_ms"] == 5000
        assert before["websites"][0]["pages"][0]["title"] == "旧网页"
        note = dict(date=DAY, expected_revision="missing", handwritten="原来的日记")
        assert app.dispatch("/api/local/journal", note)["ok"]
        app.offline = False  # No workers started. Registry writes replaced by the list above.
        occupied = tmp_path / "occupied" / "journals"
        occupied.mkdir(parents=True)
        previous = occupied / (DAY + ".md")
        previous.write_text("另一份日记", "utf-8")
        assert not app.dispatch("/api/local/migrate_storage", {"new_dir": str(occupied.parent)})["ok"]
        assert previous.read_text("utf-8") == "另一份日记"
        assert app.dispatch("/api/local/migrate_storage", {"new_dir": str(target)})["ok"]
        assert pointers == [target]
        assert app.dispatch("/api/local/pc_day?date=" + DAY) == before
        assert app.queue.peek_batch()[0]["event_id"] == "old-pc"
        assert app.dispatch("/api/local/journal?date=" + DAY)["handwritten"] == "原来的日记"
        assert Path(app.cfg["journal_dir"]) == target / "journals"
        assert (old / "journals" / (DAY + ".md")).read_bytes() == (target / "journals" / (DAY + ".md")).read_bytes()
        assert not app.dispatch("/api/local/migrate_storage", {"new_dir": str(old)})["ok"]
        assert gui.LocalStatsDB(path).get_day_deep_dive(DAY)["total_ms"] == 5000
    finally:
        app.close()


def test_legacy_settings_are_never_replaced_on_parse_failure(tmp_path):
    config = tmp_path / "desktop_config.json"
    config.write_bytes(b'{"private_url":')
    with pytest.raises(ValueError):
        api.Companion(tmp_path, offline=True)
    assert config.read_bytes() == b'{"private_url":'


def test_upload_requires_exact_receipt_and_replays_without_duplicates(sim, tmp_path, monkeypatch):
    from server.app.db import KnowMeDB
    from server.app.schemas import IngestBatchRequest, ms_to_local_date

    server = KnowMeDB(tmp_path / "simulated-server.db")
    sim.app.cfg.update(write_url="https://example.invalid", device_token="test-data")
    sim.m["playing"].add("douyin.exe")
    sim.m["visible"]["douyin.exe"] = VIDEO
    for t in range(0, 16, 5):
        sim.tick(t)
    queue = sim.app.queue
    assert queue.count() == 1
    responses = []

    class Response(io.BytesIO):
        status = 200

    def upload(request, timeout):
        assert request.full_url == "https://example.invalid/api/v1/ingest/batch"
        batch = IngestBatchRequest.model_validate_json(request.data)
        receipt = server.ingest_batch("fixture-pc", batch)
        responses.append(receipt)
        if len(responses) == 1:
            return Response(b"<html>200 OK</html>")
        if len(responses) == 2:
            receipt = {**receipt, "batch_id": "other"}
        elif len(responses) == 3:
            receipt = {**receipt, "accepted_ids": []}
        return Response(json.dumps(receipt).encode())

    monkeypatch.setattr(urllib.request, "build_opener", lambda *args: SimpleNamespace(open=upload))
    sim.app._upload_once()
    assert responses == []  # still inside the five-minute confirmation delay
    sim.now += 300_000
    for _ in range(3):
        sim.app._upload_once()
        assert queue.count() == 1
    sim.app._upload_once()
    assert queue.count() == 0 and len(responses) == 4
    assert all(r == responses[0] for r in responses)
    stored = server.get_day_view(ms_to_local_date(START))["screen_usage"]["pc_timeline"]
    assert len(stored) == 1 and stored[0]["app_id"] == "Code.exe"
    assert stored[0]["end_ms"] - stored[0]["start_ms"] == 15000

@pytest.mark.parametrize("issue,flag", [
    (TimeoutError(), "timeout"), (urllib.error.URLError(TimeoutError()), "timeout"),
    (OSError(), "offline"), (ValueError(), "invalid_response")
])
def test_health_timeout_is_distinct_from_bad_response_and_disconnection(sim, monkeypatch, issue, flag):
    def send(req, timeout):
        assert req.full_url.endswith("/mihealth/sync?days=7&background=true")
        raise issue
    sim.app.offline = False
    sim.app.cfg.update(private_url="https://example.invalid", private_token="test-only")
    monkeypatch.setattr(urllib.request, "build_opener", lambda *args: SimpleNamespace(open=send))
    reply = sim.app.dispatch("/api/remote/mihealth/sync?days=7&background=true", {})
    assert not reply["ok"] and reply[flag]
    assert bool(reply.get("offline")) == (flag == "offline")


def test_optional_map_layer_is_separate_from_local_records(sim, monkeypatch):
    assert sim.app._map_layer is None
    assert not sim.call("map_layer", {"enabled": True})["ok"]
    sim.app.cfg.update(private_url="https://example.invalid", private_token="test-only-private")
    monkeypatch.setattr(sim.app, "_remote", lambda url, body: {
        "ok": True, "has_amap_js": True, "amap_js_key": "publicmaptestkey",
    })
    url = sim.call("map_layer", {"enabled": True})["url"]
    assert url.startswith("http://127.0.0.1:")
    assert sim.call("map_layer", {"enabled": True})["url"] == url
    client = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    with client.open(url, timeout=2) as response:
        page = response.read()
        assert response.headers["Cache-Control"] == "no-store"
        assert b"publicmaptestkey" in page and b"test-only-private" not in page
    for path in ("api/local/state", "api/remote/day/" + DAY, "service/v3/place/text"):
        with pytest.raises(urllib.error.HTTPError) as err:
            client.open(url + path, timeout=2)
        assert err.value.code == 404
    assert sim.call("map_layer", {"enabled": False})["ok"]
    assert sim.app._map_layer is None
    with pytest.raises(urllib.error.URLError):
        client.open(url, timeout=0.3)
