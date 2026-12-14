import ctypes
import json
from pathlib import Path
import sys
import threading
import time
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
    window.hud_win.native.InvokeRequired = False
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
    assert u32.SetWindowPos.call_args.args[-1] == gui.SWP_NOACTIVATE
    window.hud_win.native.Show.assert_called_once()
    window.hud_win.native.Invalidate.assert_called_once_with(True)
    window.hud_win.native.Activate.assert_not_called()
    window.hud_win.show.assert_not_called()
    u32.SetForegroundWindow.assert_not_called()
    jobs.pop()()
    assert not window._hud_visible
    window.hud_win.native.Hide.assert_called_once()
    u32.ShowWindow.assert_not_called()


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


def test_doubleclick_restores_managed_main_window_after_hidden_launch(hud):
    window, u32, _ = hud
    window.main_hwnd = 17
    window.main_win = Mock()
    u32.IsZoomed.return_value = False
    window.show_main_window()
    window.main_win.show.assert_called_once()
    u32.SetForegroundWindow.assert_called_once()
    assert u32.ShowWindow.call_args.args[1] == 9  # SW_RESTORE


def test_async_show_after_hide_is_ignored(hud, monkeypatch):
    window, u32, _ = hud
    callbacks = []
    monkeypatch.setitem(sys.modules, "System", SimpleNamespace(Action=lambda task: task))
    form = window.hud_win.native
    form.InvokeRequired = True
    form.BeginInvoke.side_effect = callbacks.append
    window.show_hud_at(700, 810)
    window.hide_hud()
    assert len(callbacks) == 2
    for action in callbacks:
        action()
    form.Invoke.assert_not_called()
    form.Show.assert_not_called()
    form.Hide.assert_called_once()
    u32.SetWindowPos.assert_not_called()


def test_hover_before_content_is_ready_can_retry(hud):
    window, u32, jobs = hud
    window.hud_win.events.loaded.wait.side_effect = [False, True]
    window.on_tray_mouse_hover(0, 0)
    jobs.pop()()
    assert not window._hover_dwell_pending
    window.hud_win.native.Show.assert_not_called()
    window.on_tray_mouse_hover(0, 0)
    jobs.pop()()
    window.hud_win.native.Show.assert_called_once()


def test_native_hud_reshows_child_without_taking_focus():
    """Exercise the real WinForms parent/child visibility cycle without a browser."""
    clr = pytest.importorskip("clr")
    clr.AddReference("System.Windows.Forms")
    from System.Drawing import Bitmap, Color, Point
    from System.Windows.Forms import Application, Form, FormBorderStyle, FormStartPosition, Label

    form = Form()
    try:
        form.ShowInTaskbar = False
        form.FormBorderStyle = getattr(FormBorderStyle, "None")
        form.StartPosition = FormStartPosition.Manual
        form.Location = Point(-5000, -5000)
        form.Opacity = 0
        label = Label()
        label.Text = "Test"
        label.BackColor = Color.Green
        form.Controls.Add(label)
        hwnd = form.Handle.ToInt64()
        u32 = gui._GUI_U32
        u32.SetWindowLongW(hwnd, -20, u32.GetWindowLongW(hwnd, -20) | gui.WS_EX_NOACTIVATE)
        form.Show()
        form.Hide()
        Application.DoEvents()

        window = gui.KnowMeDesktopApp.__new__(gui.KnowMeDesktopApp)
        window.hud_win = SimpleNamespace(native=form)
        window.hud_hwnd = hwnd
        window.running = True
        window._hud_lock = threading.RLock()
        window._hud_generation = 0
        window._hud_visible = False
        window._ensure_hwnds = window._start_hud_hover_watcher = Mock()
        window.log = Mock()

        def change_visibility(show):
            task = (lambda: window.show_hud_at(0, 900)) if show else window.hide_hud
            worker = threading.Thread(target=task, daemon=True)
            worker.start()
            deadline = time.monotonic() + 3
            while (worker.is_alive() or label.Visible != show) and time.monotonic() < deadline:
                Application.DoEvents()
                time.sleep(0.01)
            assert not worker.is_alive()
            assert form.Visible == label.Visible == show
            assert u32.GetForegroundWindow() != hwnd

        for _ in range(3):
            change_visibility(True)
            bitmap = Bitmap(form.Width, form.Height)
            try:
                form.DrawToBitmap(bitmap, form.ClientRectangle)
                assert bitmap.GetPixel(label.Width - 5, label.Height // 2).ToArgb() == Color.Green.ToArgb()
            finally:
                bitmap.Dispose()
            change_visibility(False)
    finally:
        form.Dispose()


def test_light_default_then_explicit_dark_is_preserved(tmp_path):
    window = gui.KnowMeDesktopApp.__new__(gui.KnowMeDesktopApp)
    window.cfg_path = tmp_path / "config.json"
    assert window._load_cfg()["theme"] == "light"
    window.cfg_path.write_text(json.dumps({"theme": "dark", "media_limit_min": 90}), encoding="utf-8")
    window.cfg = window._load_cfg()
    assert window.cfg["theme"] == "light"
    assert window.cfg["media_limit_min"] == 90
    window.cfg["theme"] = "dark"
    window._save_cfg()
    assert window._load_cfg()["theme"] == "dark"


@pytest.mark.parametrize(("edge", "x", "y"), [("topleft", 160, 120), ("bottomright", 0, 0)])
def test_resize_clamps_opposite_edges_at_150_percent(hud, edge, x, y):
    window, u32, jobs = hud
    window.main_hwnd = 17
    window._is_maximized = False
    window._set_dwm_corners = Mock()
    window._get_monitor_work_area = lambda *args: (0, 0, 1920, 1080)
    u32.GetDpiForWindow.return_value = 144
    u32.GetAsyncKeyState.side_effect = [0x8000, 0]
    points = iter([(0, 0), ((600, 500) if edge == "topleft" else (-600, -500))])

    def rect(_, rc):
        rc._obj.right, rc._obj.bottom = 1300, 900
        return True

    def cursor(pt):
        pt._obj.x, pt._obj.y = next(points)
        return True

    u32.GetWindowRect.side_effect = rect
    u32.GetCursorPos.side_effect = cursor
    window.start_hardware_resize(edge)
    jobs.pop()()
    assert window._normal_rect == (x, y, 1140, 780)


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
