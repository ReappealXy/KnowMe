"""Exercise the actual desktop sampler with simulated hardware and temporary storage."""
import sqlite3
import sys
import threading
from pathlib import Path
from types import SimpleNamespace
from datetime import datetime
from unittest.mock import Mock

import pytest

if sys.platform != "win32":
    pytest.skip("Windows collector", allow_module_level=True)

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "clients" / "windows"))
import knowme_gui as gui
import journal_store as journals

START = int(datetime(2026, 12, 13, 12).timestamp()*1000)
DAY = "2026-12-13"
VIDEO = ("Douyin.exe", "抖音", "直播", "")
EDITOR = ("Code.exe", "VS Code", "编辑", "")


@pytest.fixture
def env(tmp_path, monkeypatch):
    a = gui.KnowMeDesktopApp.__new__(gui.KnowMeDesktopApp)
    a.cfg_path = tmp_path/"config.json"
    a.cfg = {}
    a.queue = gui.LocalEventQueue(tmp_path/"pc.db")
    a.stats_db = gui.LocalStatsDB(tmp_path/"pc.db")
    a._capture_lock = threading.RLock()
    a._upload_lock = threading.Lock()
    a._browser_lock = threading.Lock()
    a._browser_ext = gui.BrowserReports()
    a._sync_event = threading.Event()
    a._journal_event = threading.Event()
    a._pending_erases = 0
    a._last_sample = a.paused_until_s = a.cur_start_ms = a._session_since = 0
    a._last_confirmed = START
    a.cur_app = a._candidate = None
    a.tray = Mock()
    a._window_id = a._visit_id = ""
    m = dict(visible={}, playing=set(), audible=set(), paused=set(), display_required=False, gamepad_ms=0)
    a.probe = SimpleNamespace(snapshot=lambda: m)
    state = SimpleNamespace(a=a, m=m, raw=EDITOR, now=START, last=START, locked=False)
    monkeypatch.setattr(gui, "get_idle_seconds", lambda: (state.now-state.last)/1000)
    monkeypatch.setattr(gui, "is_workstation_locked", lambda: state.locked)
    monkeypatch.setattr(gui, "get_foreground_app_detail", lambda: state.raw)
    monkeypatch.setattr(gui, "foreground_id", lambda: "hwnd")
    monkeypatch.setattr(gui, "time", SimpleNamespace(time=lambda: state.now/1000))
    def tick(t):
        state.now = START+t*1000
        a._sample(state.now)
    state.tick = tick
    state.day = lambda: a.stats_db.get_day_deep_dive(DAY)
    return state


def test_idle_retraction_and_media_limit(env):
    for t in range(0, 306, 5):
        env.tick(t)
    assert env.day()["total_ms"] == 0
    assert not env.a.queue.peek_batch()
    env.raw = VIDEO
    env.m["audible"].add("douyin.exe")
    env.last = START+310000
    for t in range(310, 631, 5):
        env.tick(t)
    assert env.a.media_active
    assert env.a.cur_app[0] == VIDEO[0]
    assert env.a._session_since == env.last
    env.tick(7510)
    assert env.a.cur_app is None


def test_split_view_and_return(env):
    env.m["playing"].add("douyin.exe")
    env.m["visible"]["douyin.exe"] = VIDEO
    for t in range(0, 321, 5):
        env.tick(t)
    env.last = START+321000
    env.tick(321)
    assert env.a.cur_app[0] == EDITOR[0]
    assert env.day()["total_ms"] == 321000
    assert {a["exe"] for a in env.day()["apps"]} == {"Douyin.exe"}


def test_reader_and_gamepad(env):
    env.raw = ("Acrobat.exe","Reader","chapter.pdf","")
    for t in range(0, 401, 5):
        env.tick(t)
    assert env.a.cur_app
    env.m["gamepad_ms"] = START+405000
    env.tick(405)
    assert env.a.idle_s == 0
    env.locked = True
    env.tick(406)
    assert not env.a.cur_app


def test_suspend_gap_and_blacklist(env):
    env.tick(0)
    env.tick(4)
    env.tick(18000)
    assert env.day()["total_ms"] == 4000
    env.a.cfg["blacklist_exes"] = ["code.exe"]
    env.tick(18001)
    assert env.a.state_code == "excluded"


def test_checkpoints_do_not_inflate_visits_and_midnight(env):
    a = env.a
    midnight = int(datetime(2026, 12, 14).timestamp()*1000)
    for i in range(30):
        s = START+i*120000
        a.stats_db.record_session(str(i),"chrome.exe","Chrome","course",s,s+120000,"bilibili.com")
    day = env.day()
    assert day["total_ms"] == 3600000
    assert day["switches"] == 0 and day["websites"][0]["visits_count"] == 1
    a.stats_db.record_session("cross","code.exe","Editor","test",midnight-60000,midnight+60000)
    assert env.day()["total_ms"] == 3660000
    assert a.stats_db.get_day_deep_dive("2026-12-14")["total_ms"] == 60000


def test_overlapping_foreground_sessions_count_once_without_false_switches(env):
    db = env.a.stats_db
    minute = 60_000

    def add(sid, start, end, exe="chrome.exe", domain="example.org"):
        db.record_session(sid, exe, exe, "title", START + start * minute, START + end * minute, domain)

    add("first", 45, 75)
    add("duplicate", 45, 75)
    add("hidden", 50, 65, "other.exe", "")
    add("tail", 60, 85)
    add("editor", 80, 95, "code.exe", "")
    add("covered", 81, 90)
    day = env.day()
    assert day["total_ms"] == 50 * minute
    assert day["hourly_mins"][12:14] == [15, 35]
    assert day["switches"] == 1
    chrome, editor = day["apps"]
    assert chrome["duration_ms"] == chrome["titles"][0]["duration_ms"] == 40 * minute
    assert chrome["sessions_count"] == 1
    assert editor["duration_ms"] == 10 * minute
    assert editor["hourly_mins"][12:14] == [0, 10]
    website, = day["websites"]
    assert website["visits_count"] == 1
    assert website["pages"][0]["duration_ms"] == day["web_total_ms"] == 40 * minute
    assert day["web_hourly_mins"] == chrome["hourly_mins"] == website["hourly_mins"]
    assert day["web_hourly_mins"][12:14] == [15, 25]
    assert [(row["event_id"], (row["start_ms"] - START) // minute,
             (row["end_ms"] - START) // minute) for row in day["timeline"]] == [
        ("first", 45, 75), ("tail", 75, 85), ("editor", 85, 95)]
    with sqlite3.connect(db.db_path) as conn:
        assert conn.execute("SELECT count(*), sum(duration_ms) FROM local_pc_sessions").fetchone() == (6, 124 * minute)


def test_live_overlap_is_ordered_and_clipped_at_midnight(env):
    db = env.a.stats_db
    midnight = int(datetime(2026, 12, 13).timestamp() * 1000)
    minute = 60_000
    db.record_session("old", "editor.exe", "Editor", "", midnight - minute, midnight + 5 * minute)
    db.record_session("later", "player.exe", "Player", "", midnight + 8 * minute, midnight + 15 * minute)
    live = (*EDITOR, "", "", "")
    day = db.get_day_deep_dive(DAY, live, midnight + 2 * minute, midnight + 10 * minute)
    assert day["total_ms"] == 15 * minute
    assert day["hourly_mins"][0] == 15
    assert [r["duration_ms"] for r in day["timeline"]] == [5 * minute] * 3
    assert [r["exe"] for r in day["timeline"]] == ["editor.exe", EDITOR[0], "player.exe"]
    assert day["switches"] == 2


def test_erase_and_pause(env):
    a = env.a
    env.now = START+16*60000
    a.stats_db.record_session("one","app.exe","A","A",START,START+120000)
    a.cfg.update(private_url="http://example.invalid",device_token="dummy",private_token="test")
    assert a.erase_recent_minutes(15, True)["ok"]
    assert env.day()["total_ms"] == 60000
    assert a.queue.peek_batch()[0]["payload"]["end_ms"] == START+60000
    assert a.queue.pending_erases()[0][0] == START+60000
    a.set_pause_minutes(30)
    assert a._load_cfg()["paused_until_s"] == env.now/1000+1800
    env.tick(3000)
    assert not a.is_paused()
    assert a.tray.refresh_state.call_count == 2


def test_browser_fallback_and_expiry():
    reports = gui.BrowserReports()
    reports.add(dict(browser="Google Chrome",domain="example.org",ts_ms=START), START)
    assert not reports.read(START,"msedge.exe")["connected"]
    assert reports.read(START,"chrome.exe")["domain"] == "example.org"
    assert not reports.read(START+25001,"chrome.exe")["connected"]
    assert gui.infer_domain_from_title("GitHub 怎么使用 - Google 搜索 - Google Chrome") != "github.com"


def test_journal_external_edit_and_refresh(tmp_path):
    p = tmp_path/(DAY+".md")
    block = journals.START+"\nsummary\n"+journals.END
    journals.refresh(tmp_path, DAY, dict(auto_block=block))
    old = journals.inspect_file(tmp_path, DAY)
    assert journals.save(tmp_path, DAY, "my notes", old["revision"])["ok"]
    with p.open("a",encoding="utf-8") as f:
        f.write("external\n")
    assert journals.save(tmp_path, DAY, "bad",old["revision"])["conflict"]
    journals.refresh(tmp_path, DAY, dict(auto_block=block.replace("summary","new")))
    assert "my notes\nexternal" in p.read_text(encoding="utf-8")
    assert p.read_text(encoding="utf-8").count(journals.START) == 1


def test_desktop_http_contract(env, tmp_path, monkeypatch):
    import json
    import urllib.request
    a = env.a
    a.data_dir = tmp_path
    a.res_dir = tmp_path
    a.log = Mock()
    a._nav_lock = threading.Lock()
    a._pending_nav = {"tab": "journal"}
    a._browser_fg = ""
    a._is_maximized = False
    a.idle_cutoff_s = 300
    a.last_sync_ok_str = ""
    a._refresh_ram_snapshot()
    env.tick(0)
    monkeypatch.setattr(gui, "LOCAL_BRIDGE_PORT", 0)
    port = a._start_local_http_bridge()
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))

    def request(path, body=None):
        data = json.dumps(body).encode() if body is not None else None
        with opener.open(f"http://127.0.0.1:{port}/api/local/{path}", data, timeout=3) as r:
            return json.loads(r.read())

    try:
        note = request("journal?date="+DAY)
        payload = dict(date=DAY, expected_revision=note["revision"], handwritten="first")
        assert request("journal", payload)["ok"]
        assert request("journal", dict(payload, handwritten="second"))["conflict"]
        assert request("journal?date="+DAY)["handwritten"] == "first"
        assert request("state?hud=1")["pending_nav"] is None
        assert request("state")["pending_nav"] == {"tab": "journal"}
        assert not request("erase", {"minutes":15,"remote":True})["ok"]
        assert request("erase", {"minutes":15})["ok"]
    finally:
        a._bridge_server.shutdown()
        a._bridge_server.server_close()


def test_remote_retry_and_upload_delay(env, monkeypatch):
    a = env.a
    a.log = Mock()
    a.cfg.update(private_url="http://example.invalid",device_token="dummy",private_token="test")
    a.erase_recent_minutes(15, True)
    monkeypatch.setattr(gui, "send_erase", lambda *args: False)
    a._upload_once()
    assert a.queue.pending_erases()
    monkeypatch.setattr(gui, "send_erase", lambda *args: True)
    a._upload_once()
    assert not a.queue.pending_erases()
    env.tick(0)
    env.tick(1)
    a._suspend()
    assert not a.cur_app
    send = Mock(return_value=False)
    monkeypatch.setattr(gui, "flush_once", send)
    a._upload_once()
    send.assert_not_called()
    env.now += 300000
    a._upload_once()
    send.assert_called_once()
    a.queue.pending_erases = Mock(return_value=[(START, START+10, "fixture")])
    monkeypatch.setattr(gui, "send_erase", Mock(side_effect=OSError("offline")))
    a._upload_once()
    assert send.call_count == 2
