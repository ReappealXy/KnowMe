"""Exercise the Vite synthetic preview with installed Google Chrome and Python Playwright.

Run after npm ci in clients/windows/v3. No installed app, user profile or live server is used.
"""

from contextlib import contextmanager
from pathlib import Path
import re
import socket
import subprocess
import time
from urllib.parse import urlsplit
from urllib.request import ProxyHandler, build_opener

from playwright.sync_api import expect, sync_playwright


ROOT = Path(__file__).resolve().parents[1]
OUT = ROOT.parents[2] / "releases/windows/preview"
PORT = 1449
ORIGIN = f"http://127.0.0.1:{PORT}"


@contextmanager
def preview():
    with socket.socket() as check:
        check.bind(("127.0.0.1", PORT))
    # Invoke Vite directly so that teardown owns just this Node process.
    command = [
        "node", "node_modules/vite/bin/vite.js", "--config", "scripts/ui-preview/vite.config.ts",
        "--host", "127.0.0.1", "--port", str(PORT), "--strictPort",
    ]
    process = subprocess.Popen(command, cwd=ROOT, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    opener = build_opener(ProxyHandler({}))
    try:
        for _ in range(100):
            if process.poll() is not None:
                raise RuntimeError("Vite exited before the preview was ready")
            try:
                with opener.open(ORIGIN, timeout=1) as response:
                    assert b"ui-preview/preview-main.tsx" in response.read()
                break
            except OSError:
                time.sleep(0.2)
        else:
            raise RuntimeError("Vite startup timed out")
        yield
    finally:
        if process.poll() is None:
            process.terminate()
        process.wait(timeout=10)


def capture(page, name):
    page.mouse.move(1, 1)
    page.evaluate("document.fonts.ready")
    page.wait_for_timeout(450)
    assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth"), name
    page.screenshot(path=OUT / f"{name}.png", animations="disabled")
    print(f"Captured {name}", flush=True)


def assert_sidebar(page):
    keys = page.locator(".side-nav button")
    expect(keys).to_have_count(13)
    assert keys.evaluate_all("""items => items.every(el => {
        const r = el.getBoundingClientRect();
        const end = document.querySelector('.sidebar-footer').getBoundingClientRect().top;
        return r.top >= 0 && r.bottom <= end + 1 && r.height >= 32;
    })"""), "Navigation must fit above footer at supported sizes"


def desktop(page):
    page.goto(ORIGIN + "/?theme=light")
    expect(page.locator(".brand h1")).to_have_text("KnowMe")
    expect(page.locator(".brand img")).to_have_attribute("src", re.compile(r"knowme[.]png|^data:image/png"))
    expect(page.locator(".usage-panel")).to_be_visible()
    assert_sidebar(page)
    await_target = {
        "overview": ".usage-panel", "software": ".discovered-panel", "background": ".table-panel",
        "statistics": ".stats-panel", "timeline": ".tl-key:not([aria-disabled])",
        "achievements": ".ach-comings", "settings": ".settings-privacy",
    }
    for route, target in await_target.items():
        key = page.locator(f'.nav-key-slot[data-page="{route}"] button')
        key.click()
        expect(key).to_have_attribute("aria-current", "page")
        page.locator(target).first.wait_for()
        expect(page.locator(".km-service-warning")).to_have_count(0)
        capture(page, route)
        if route == "overview":
            page.get_by_role("button", name="前一天").click()
            page.get_by_role("button", name="今天", exact=True).click()
        if route == "timeline":
            page.locator(".tl-key").click()
            expect(page.locator(".timeline-page")).to_have_attribute("data-stage", "replay")
            play = page.locator(".tl-rp-play")
            page.locator(".tl-rp-restart").click()
            if play.get_attribute("aria-pressed") == "false":
                play.click()
            expect(play).to_have_attribute("aria-pressed", "true")
            page.wait_for_timeout(400)
            play.click()
            expect(play).to_have_attribute("aria-pressed", "false")
            page.locator(".tl-rp-speeds button").last.click()
            expect(page.locator(".tl-rp-speeds button").last).to_have_attribute("aria-pressed", "true")
            capture(page, "timeline-replay")
            page.locator(".tl-rp-back").click()
            page.locator(".tl-key:not([aria-disabled])").wait_for()

    page.get_by_text("暂停与擦除", exact=True).click()
    page.get_by_text("暂停软件计时和生活记录", exact=True).click()
    expect(page.locator(".live-status")).to_have_text("已暂停记录")
    page.get_by_text("恢复记录", exact=True).click()
    expect(page.locator(".live-status")).to_have_text("正在记录")
    page.get_by_text("擦除记录…", exact=True).click()
    page.get_by_text("取消", exact=True).click()
    expect(page.get_by_text("确认永久删除", exact=True)).to_have_count(0)
    page.get_by_text("暂停与擦除", exact=True).click()
    page.get_by_text("悬浮窗、影音与隐私屏蔽", exact=True).click()
    page.get_by_label("屏蔽软件").fill("example.exe")
    page.get_by_label("影音播放无操作上限").select_option("90")
    page.get_by_text("保存记录偏好", exact=True).click()
    expect(page.get_by_text("记录偏好已保存", exact=True)).to_be_visible()
    page.locator(".km-preferences").evaluate("el => el.scrollIntoView({block:'center'})")
    capture(page, "settings-privacy")
    page.get_by_text("悬浮窗、影音与隐私屏蔽", exact=True).click()
    page.get_by_role("radio", name="日记", exact=True).click()
    expect(page.get_by_role("radio", name="日记", exact=True)).to_have_attribute("aria-checked", "true")
    page.get_by_role("radio", name="深色", exact=True).click()
    expect(page.locator("html")).to_have_attribute("data-theme", "dark")
    page.get_by_role("button", name="概览", exact=True).click()
    page.locator(".usage-panel").wait_for()
    capture(page, "overview-dark")
    page.set_viewport_size({"width": 1180, "height": 760})
    assert_sidebar(page)
    page.get_by_role("button", name="设置", exact=True).click()
    page.locator(".settings-privacy").wait_for()
    capture(page, "settings-dark-compact")
    page.get_by_role("radio", name="浅色", exact=True).click()
    expect(page.locator("html")).to_have_attribute("data-theme", "light")
    page.get_by_text("悬浮窗、影音与隐私屏蔽", exact=True).click()
    expect(page.get_by_label("屏蔽软件")).to_have_value("example.exe")
    expect(page.get_by_label("影音播放无操作上限")).to_have_value("90")


def hud(page):
    page.set_viewport_size({"width": 320, "height": 264})
    for theme in ("light", "dark"):
        page.goto(f"{ORIGIN}/hud.html?theme={theme}")
        expect(page.locator("html")).to_have_attribute("data-theme", theme)
        expect(page.locator("ol li")).to_have_count(3)
        for key in ("#active", "#all"):
            expect(page.locator(key)).to_have_text(re.compile(r"^[0-9]+:[0-9]{2}:[0-9]{2}$"))
        assert page.locator("footer").evaluate("el => el.getBoundingClientRect().bottom <= innerHeight")
        capture(page, f"hud-{theme}")
        page.locator("#pause").click()
        expect(page.locator("#pause")).to_have_text("恢复记录")
        page.locator("#pause").click()
        expect(page.locator("#pause")).to_have_text("暂停 30 分钟")


def main():
    OUT.mkdir(parents=True, exist_ok=True)
    errors = []
    with preview(), sync_playwright() as driver:
        browser = driver.chromium.launch(channel="chrome", headless=True)
        try:
            page = browser.new_page(viewport={"width": 1440, "height": 900}, locale="zh-CN")
            page.set_default_timeout(12000)
            page.on("pageerror", lambda error: errors.append(str(error)))
            page.route("**/*", lambda route: route.continue_()
                       if urlsplit(route.request.url).netloc == f"127.0.0.1:{PORT}" else route.abort())
            desktop(page)
            hud(page)
            assert not errors, errors
        finally:
            browser.close()
    print("Desktop and HUD preview passed.")


if __name__ == "__main__":
    main()

