"""Background Windows media signals. Never read audio samples or media metadata.

The collector only reads a snapshot. A slow driver must not block foreground
polling, and a stalled probe must not leave a media exemption active forever.
"""

from __future__ import annotations

import asyncio
import ctypes
import logging
import ntpath
import os
import threading
import time
from collections.abc import Iterator
from typing import Any

_log = logging.getLogger("knowme.win")

VIDEO_EXES = {
    "douyin.exe", "douyinpc.exe", "bilibili.exe", "bilibiliwin.exe", "哔哩哔哩.exe",
    "potplayer.exe", "potplayer64.exe", "potplayermini.exe", "potplayermini64.exe",
    "vlc.exe", "mpv.exe", "mpvnet.exe", "wmplayer.exe", "mediaplayer.exe",
    "mpc-hc.exe", "mpc-hc64.exe", "mpc-be.exe", "mpc-be64.exe", "qqvideo.exe",
    "qqlive.exe", "qiyiclient.exe", "youku.exe", "video.ui.exe",
}
MEETING_EXES = {
    "wemeetapp.exe", "wemeet.exe", "voovmeeting.exe", "zoom.exe",
    "teams.exe", "ms-teams.exe", "webex.exe", "ciscocollabhost.exe",
}
_BROWSERS = {
    "chrome.exe", "msedge.exe", "firefox.exe", "brave.exe", "arc.exe",
    "vivaldi.exe", "opera.exe", "360chrome.exe", "qqbrowser.exe", "quark.exe",
}
_MEDIA_APPS = VIDEO_EXES | MEETING_EXES | _BROWSERS
_MEDIA_IDS = {
    "chrome": "chrome.exe", "microsoft.windows.chrome": "chrome.exe",
    "msedge": "msedge.exe", "microsoft.microsoftedge": "msedge.exe",
    "microsoft.zunevideo": "video.ui.exe", "microsoft.zunemusic": "mediaplayer.exe",
    "org.videolan.vlc": "vlc.exe", "msteams": "ms-teams.exe",
    **{exe[:-4]: exe for exe in _MEDIA_APPS},
}
_WINDOW = tuple[str, str, str, str]
_STALE_SECONDS = 6


def _media_exe(app_id: str) -> str:
    """SMTC gives an application ID, not necessarily an executable path."""
    name = ntpath.basename(app_id.strip()).lower()
    if name.endswith(".exe"):
        return name
    # Packaged apps expose PackageFamilyName!App; omit the publisher suffix.
    if "!" in name:
        name = name.split("!", 1)[0].rsplit("_", 1)[0]
    return _MEDIA_IDS.get(name, "")


def _playback(manager: Any, status: Any) -> tuple[set[str], set[str]]:
    playing: set[str] = set()
    paused: set[str] = set()
    for session in manager.get_sessions():
        try:
            exe = _media_exe(session.source_app_user_model_id)
            if not exe:
                continue
            state = session.get_playback_info().playback_status
            if state == status.PLAYING:
                playing.add(exe)
            elif state in (status.PAUSED, status.STOPPED):
                paused.add(exe)
        except (OSError, RuntimeError, AttributeError):
            continue  # A tab can close while the session list is read.
    return playing, paused - playing


def _audio_owners(process: Any) -> Iterator[str]:
    """Walk from e.g. a WebView audio child to its host, stopping at the app."""
    for _ in range(5):
        if process is None:
            break
        exe = process.name().lower()
        if exe in ("explorer.exe", "svchost.exe", "services.exe", "system", "wininit.exe"):
            break
        yield exe
        if exe in _MEDIA_APPS or exe in {"cloudmusic.exe", "qqmusic.exe", "spotify.exe"}:
            break
        process = process.parent()


class _AudioMeters:
    def __init__(self, api: Any, process_fn: Any):
        self.api = api
        self.process_fn = process_fn
        self.managers: list[Any] = []
        self.refresh_at = 0.0

    def _refresh(self) -> None:
        api = self.api
        # All active render devices, including Bluetooth/USB and app-specific
        # output routing. No capture endpoints or microphone permissions.
        devices = api.AudioUtilities.GetDeviceEnumerator().EnumAudioEndpoints(
            api.EDataFlow.eRender.value, api.DEVICE_STATE.ACTIVE.value
        )
        self.managers = []
        for idx in range(devices.GetCount()):
            try:
                # CLSCTX_ALL
                obj = devices.Item(idx).Activate(api.IAudioSessionManager2._iid_, 23, None)
                self.managers.append(obj.QueryInterface(api.IAudioSessionManager2))
            except Exception:
                continue

    def read(self, now: float) -> set[str]:
        if now >= self.refresh_at:
            self.refresh_at = now + 5.0
            self._refresh()
        heard: set[str] = set()
        api = self.api
        for mgr in self.managers:
            try:
                sessions = mgr.GetSessionEnumerator()
                count = sessions.GetCount()
            except Exception:
                self.refresh_at = 0.0  # Endpoint disconnected.
                continue
            for index in range(count):
                try:
                    ctl = sessions.GetSession(index).QueryInterface(api.IAudioSessionControl2)
                    if ctl.GetState() != 1:  # AudioSessionStateActive
                        continue
                    pid = ctl.GetProcessId()
                    if not pid or ctl.QueryInterface(api.IAudioMeterInformation).GetPeakValue() <= 0.0001:
                        continue
                    volume = ctl.QueryInterface(api.ISimpleAudioVolume)
                    if not volume.GetMute() and volume.GetMasterVolume() > 0:
                        heard.update(_audio_owners(self.process_fn(pid)))
                except Exception:
                    continue  # Process terminated or protected audio stream.
        return heard


def _display_required() -> bool:
    # POWER_INFORMATION_LEVEL.SystemExecutionState = 16, ES_DISPLAY_REQUIRED = 2.
    # This signal is global. The caller must also check app identity and visibility.
    state = ctypes.c_uint32()
    status = ctypes.windll.powrprof.CallNtPowerInformation(
        16, None, 0, ctypes.byref(state), ctypes.sizeof(state)
    )
    return status == 0 and bool(state.value & 2)


def _exposed(gui: Any, hwnd: int) -> bool:
    """Ignore minimized, cloaked and completely covered windows."""
    if not gui.IsWindowVisible(hwnd) or gui.IsIconic(hwnd):
        return False
    cloaked = ctypes.c_uint32()
    ctypes.windll.dwmapi.DwmGetWindowAttribute(
        ctypes.c_void_p(hwnd), 14, ctypes.byref(cloaked), ctypes.sizeof(cloaked)
    )
    if cloaked.value:
        return False
    left, top, right, bottom = gui.GetWindowRect(hwnd)
    if right - left < 120 or bottom - top < 80:
        return False
    for dx, dy in ((2, 2), (1, 1), (3, 1), (1, 3), (3, 3)):
        point = (left + (right - left) * dx // 4, top + (bottom - top) * dy // 4)
        hit = gui.WindowFromPoint(point)
        if hit and (hit == hwnd or gui.GetAncestor(hit, 2) == hwnd):  # GA_ROOT
            return True
    return False


def _visible(candidates: set[str]) -> dict[str, _WINDOW]:
    if not candidates:
        return {}
    import psutil
    import win32gui as gui
    import win32process

    result: dict[str, _WINDOW] = {}
    ambiguous: set[str] = set()

    def inspect(hwnd: int, _: Any) -> bool:
        try:
            if not gui.IsWindowVisible(hwnd) or gui.IsIconic(hwnd):
                return True
            pid = win32process.GetWindowThreadProcessId(hwnd)[1]
            proc = psutil.Process(pid)
            name = proc.name()
            exe = name.lower()
            if exe not in candidates or not _exposed(gui, hwnd):
                return True
            title = gui.GetWindowText(hwnd).strip()
            if title:
                if exe in result:
                    # Per-process media signals cannot distinguish these windows.
                    ambiguous.add(exe)
                result[exe] = (name, name[:-4], title, proc.exe())
        except Exception:
            pass  # Window may now be gone.
        return True

    gui.EnumWindows(inspect, None)
    return {k: v for k, v in result.items() if k not in ambiguous}


class _XInputState(ctypes.Structure):
    _fields_ = [
        ("packet", ctypes.c_uint32), ("buttons", ctypes.c_uint16),
        ("lt", ctypes.c_uint8), ("rt", ctypes.c_uint8),
        ("lx", ctypes.c_int16), ("ly", ctypes.c_int16),
        ("rx", ctypes.c_int16), ("ry", ctypes.c_int16),
    ]

    def activity(self) -> tuple[int, ...]:
        # Drop drift at rest and quantize sticks to avoid noise in the packet ID.
        return (
            self.buttons, self.lt // 32, self.rt // 32,
            int(self.lx / 8000), int(self.ly / 8000), int(self.rx / 9000), int(self.ry / 9000),
        )


class MediaProbe:
    """Windows-only workers publish timestamped facts, never application records."""

    def __init__(self) -> None:
        self._lock = threading.Lock()
        self._stop = threading.Event()
        self._threads: list[threading.Thread] = []
        self._gamepad_ms = 0
        self._levels: dict[str, float] = {}
        self._smtc: tuple[float, set[str], set[str]] = (0, set(), set())
        self._windows: tuple[float, bool, dict[str, _WINDOW]] = (0, False, {})

    def start(self) -> None:
        if os.name != "nt" or self._threads:
            return
        for target in (self._audio_loop, self._smtc_loop, self._windows_loop, self._gamepad_loop):
            worker = threading.Thread(target=self._run, args=(target,), name=target.__name__, daemon=True)
            self._threads.append(worker)
            worker.start()

    def stop(self) -> None:
        self._stop.set()
        for worker in self._threads:
            worker.join(timeout=0.25)

    def _run(self, target: Any) -> None:
        try:
            target()
        except Exception as exc:
            _log.warning("Media probe %s disabled (%s)", target.__name__, type(exc).__name__)

    def snapshot(self) -> dict[str, Any]:
        now = time.monotonic()
        with self._lock:
            ts, playing, paused = self._smtc
            if now - ts > _STALE_SECONDS:
                playing, paused = set(), set()
            win_ts, display, visible = self._windows
            if now - win_ts > _STALE_SECONDS:
                display, visible = False, {}
            audible = {exe for exe, last in self._levels.items() if now - last < 15}
            return dict(
                playing=playing.copy(), paused=paused.copy(), audible=audible - paused,
                display_required=display, visible=visible.copy(), gamepad_ms=self._gamepad_ms,
            )

    def _audio_loop(self) -> None:
        import comtypes
        import psutil
        from pycaw import pycaw

        comtypes.CoInitialize()
        try:
            meters = _AudioMeters(pycaw, psutil.Process)
            while not self._stop.is_set():
                now = time.monotonic()
                try:
                    heard = meters.read(now)
                except Exception:
                    heard = set()
                with self._lock:
                    self._levels = {exe: t for exe, t in self._levels.items() if now - t < 15}
                    self._levels.update({exe: now for exe in heard})
                self._stop.wait(0.75)
            del meters
        finally:
            comtypes.CoUninitialize()

    def _smtc_loop(self) -> None:
        from winrt.runtime import ApartmentType, init_apartment, uninit_apartment
        from winrt.windows.media.control import (
            GlobalSystemMediaTransportControlsSessionManager as Manager,
            GlobalSystemMediaTransportControlsSessionPlaybackStatus as Status,
        )

        async def request() -> Any:
            return await Manager.request_async()

        init_apartment(ApartmentType.MULTI_THREADED)
        manager = None
        try:
            while not self._stop.is_set():
                try:
                    if manager is None:
                        manager = asyncio.run(request())
                    playing, paused = _playback(manager, Status)
                    with self._lock:
                        self._smtc = (time.monotonic(), playing, paused)
                    self._stop.wait(1.5)
                except Exception:
                    manager = None
                    self._stop.wait(15)
        finally:
            del manager
            uninit_apartment()

    def _windows_loop(self) -> None:
        while not self._stop.is_set():
            now = time.monotonic()
            state = self.snapshot()
            display = _display_required()
            candidates = (state["audible"] | state["playing"]) & _MEDIA_APPS
            if display:
                candidates |= VIDEO_EXES | MEETING_EXES
            try:
                visible = _visible(candidates - state["paused"])
            except Exception:
                visible = {}
            with self._lock:
                self._windows = (now, display, visible)
            self._stop.wait(1.5)

    def _gamepad_loop(self) -> None:
        for dll in ("xinput1_4", "xinput1_3", "xinput9_1_0"):
            try:
                query = ctypes.WinDLL(dll).XInputGetState
                break
            except OSError:
                continue
        else:
            return
        query.argtypes = (ctypes.c_uint32, ctypes.POINTER(_XInputState))
        query.restype = ctypes.c_uint32
        previous: dict[int, tuple[int, ...]] = {}
        while not self._stop.is_set():
            for idx in range(4):
                state = _XInputState()
                if query(idx, ctypes.byref(state)) != 0:
                    previous.pop(idx, None)
                    continue
                current = state.activity()
                if current != previous.get(idx) and (idx in previous or any(current)):
                    with self._lock:
                        self._gamepad_ms = int(time.time() * 1000)
                previous[idx] = current
            self._stop.wait(0.15 if previous else 2)
