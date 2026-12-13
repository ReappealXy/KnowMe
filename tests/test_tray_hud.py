import ctypes
from pathlib import Path
import sys
import threading
from types import SimpleNamespace
from unittest.mock import Mock

import pytest

if sys.platform != "win32":
    pytest.skip("Windows tray", allow_module_level=True)

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "clients" / "windows"))
import knowme_gui as gui


@pytest.fixture
def hud(monkeypatch):
    window = gui.KnowMeDesktopApp.__new__(gui.KnowMeDesktopApp)
    window.hud_win = Mock()
    window.hud_hwnd = 42
    window.running = True
    window._hud_lock = threading.RLock()
    window._hud_generation = 0
    window._hover_dwell_pending = window._hud_visible = False
    window._ensure_hwnds = Mock()
    u32 = Mock()
    u32.MonitorFromPoint.return_value = 0
    u32.GetAsyncKeyState.return_value = 0
    monkeypatch.setattr(gui, "_GUI_U32", u32)
    jobs = []
    monkeypatch.setattr(gui, "threading", SimpleNamespace(
        Thread=lambda target, daemon: SimpleNamespace(start=lambda: jobs.append(target))))
    clock = [1.0]
    monkeypatch.setattr(gui, "time", SimpleNamespace(
        monotonic=lambda: clock[0],
        sleep=lambda seconds: clock.__setitem__(0, clock[0] + seconds)))
    return window, u32, jobs


def test_hover_stays_inactive_and_auto_hides(hud):
    window, u32, jobs = hud
    coords = iter([(700, 810), (700, 810), (700, 800), (700, 705)] + [(50, 50)] * 8)

    def cursor(pt):
        pt._obj.x, pt._obj.y = next(coords)
        return True

    u32.GetCursorPos.side_effect = cursor
    for _ in range(10):
        window.on_tray_mouse_hover(700, 810)
    assert len(jobs) == 1
    jobs.pop()()
    assert window._hud_visible
    window.on_tray_mouse_hover(700, 810)
    u32.SetWindowPos.assert_called_once()
    assert u32.SetWindowPos.call_args.args[-1] == 0x50
    window.hud_win.show.assert_not_called()
    u32.SetForegroundWindow.assert_not_called()
    jobs.pop()()
    assert not window._hud_visible
    u32.ShowWindow.assert_called_once()
    assert u32.ShowWindow.call_args.args[1] == 0


def test_old_hover_cannot_reopen_after_doubleclick(hud):
    window, u32, jobs = hud
    window.on_tray_mouse_hover(400, 800)
    window.hide_hud()
    window.on_tray_mouse_hover(400, 800)
    jobs.pop(0)()
    assert window._hover_dwell_pending
    u32.SetWindowPos.assert_not_called()
    window.show_hud_at(400, 800)
    old_watcher = jobs.pop()
    window.hide_hud()
    window.show_hud_at(403, 801)
    old_watcher()
    assert window._hud_visible
    u32.GetCursorPos.assert_not_called()


@pytest.mark.parametrize("version4", [True, False])
def test_shell_tooltip_disabled_on_add_and_refresh(monkeypatch, version4):
    shell, u32, k32 = Mock(), Mock(), Mock()
    u32.CreateWindowExW.return_value = 32
    u32.GetMessageW.return_value = 0
    u32.DefWindowProcW.return_value = 0
    k32.GetModuleHandleW.return_value = 1
    monkeypatch.setattr(gui, "_GUI_U32", u32)
    monkeypatch.setattr(gui, "_GUI_K32", k32)
    monkeypatch.setattr(ctypes.windll, "shell32", shell)
    calls = []

    def notify(op, ptr):
        item = ptr._obj
        calls.append((op, item.uFlags, item.uTimeoutOrVersion))
        return version4 if op == 4 else True

    shell.Shell_NotifyIconW.side_effect = notify
    tray = gui.Win32TrayController(Path("a"), Path("b"), *[Mock() for _ in range(7)], lambda: False)
    tray._load_hicon = Mock(return_value=1)
    tray._show_context_menu = Mock()
    tray._run_loop()
    tray.refresh_state()
    assert calls == [(0, 3, 0), (4, 3, 4), (1, 2, 0)]
    wproc = tray._wndproc_ref
    for ev in (gui.WM_RBUTTONUP, gui.WM_CONTEXTMENU, gui.WM_LBUTTONDBLCLK):
        wproc(32, gui.WM_TRAYICON, 0, ev | (1 << 16))
    tray._show_context_menu.assert_called_once()
    tray.on_double_click.assert_called_once()
