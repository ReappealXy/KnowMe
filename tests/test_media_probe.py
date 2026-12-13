from types import SimpleNamespace as NS

from clients.windows import media_probe as media


def test_smtc_maps_apps_and_does_not_treat_another_paused_tab_as_stopped():
    status = NS(PLAYING=4, PAUSED=5, STOPPED=3)

    def session(app, value):
        return NS(source_app_user_model_id=app, get_playback_info=lambda: NS(playback_status=value))

    manager = NS(get_sessions=lambda: [
        session("Chrome", 5), session("Chrome", 4),
        session("C:\\Apps\\Douyin.exe", 4), session("Microsoft.ZuneVideo_8wekyb3d8bbwe!Video", 3),
        session("Unknown App Id", 4), session("Bilibili", 0),
    ])
    assert media._playback(manager, status) == ({"chrome.exe", "douyin.exe"}, {"video.ui.exe"})


def test_audio_meters_use_audible_sessions_on_each_output_and_parent_process():
    def proc(name, parent=None):
        return NS(name=lambda: name, parent=lambda: parent)

    browser_host = proc("msedgewebview2.exe", proc("Douyin.exe", proc("explorer.exe")))
    api = NS(IAudioSessionControl2=2, IAudioMeterInformation=3, ISimpleAudioVolume=4)

    def control(pid, peak=0.4, muted=False, state=1):
        ctl = NS(GetState=lambda: state, GetProcessId=lambda: pid, GetPeakValue=lambda: peak,
                 GetMute=lambda: muted, GetMasterVolume=lambda: 1)
        ctl.QueryInterface = lambda _: ctl
        return ctl

    def endpoint(items):
        enum = NS(GetCount=lambda: len(items), GetSession=lambda i: items[i])
        return NS(GetSessionEnumerator=lambda: enum)

    meters = media._AudioMeters(api, {1: proc("Bilibili.exe"), 2: browser_host,
                                      3: proc("noise.exe")}.get)
    meters.refresh_at = 999
    meters.managers = [
        endpoint([control(1), control(3, peak=0), control(3, state=0)]),
        endpoint([control(2), control(3, muted=True)]),
    ]
    assert meters.read(10) == {"bilibili.exe", "msedgewebview2.exe", "douyin.exe"}


def test_stale_signals_expire_and_explicit_pause_beats_audio_tail(monkeypatch):
    probe = media.MediaProbe()
    probe._smtc = (101, {"chrome.exe"}, {"douyin.exe"})
    probe._windows = (101, True, {"chrome.exe": ("chrome.exe", "Chrome", "title", "")})
    probe._levels = {"douyin.exe": 100, "chrome.exe": 100}
    monkeypatch.setattr(media.time, "monotonic", lambda: 103)
    assert probe.snapshot()["audible"] == {"chrome.exe"}
    snap = probe.snapshot()
    snap["visible"].clear()
    assert probe.snapshot()["visible"]
    monkeypatch.setattr(media.time, "monotonic", lambda: 116)
    assert probe.snapshot() == {
        "audible": set(), "paused": set(), "playing": set(),
        "visible": {}, "gamepad_ms": 0, "display_required": False,
    }


def test_controller_ignores_drift_and_packet_noise():
    state = media._XInputState(packet=1)
    at_rest = state.activity()
    state.lx, state.ry, state.lt, state.packet = 700, -1000, 3, 2
    assert state.activity() == at_rest
    state.ry = -12000
    assert state.activity() != at_rest
    state.ry = 0
    state.buttons = 0x1000
    assert state.activity() != at_rest


def test_window_must_be_on_screen_and_exposed(monkeypatch):
    monkeypatch.setattr(media.ctypes, "windll", NS(dwmapi=NS(DwmGetWindowAttribute=lambda *args: 0)),
                        raising=False)
    gui = NS(IsWindowVisible=lambda hwnd: True, IsIconic=lambda hwnd: False,
             GetWindowRect=lambda hwnd: (-1600, 0, 0, 900), WindowFromPoint=lambda pt: 22,
             GetAncestor=lambda hwnd, flags: 11)
    assert media._exposed(gui, 11)
    assert not media._exposed(gui, 12)
    gui.IsIconic = lambda hwnd: True
    assert not media._exposed(gui, 11)
