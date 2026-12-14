"""Exercise the six integrated pages in Chrome with synthetic UI preview data only."""
import argparse
import socket
import subprocess
import time
from contextlib import contextmanager
from pathlib import Path

from playwright.sync_api import sync_playwright

ROOT = Path(__file__).resolve().parents[1]
PAGES = {"life": "电脑前台明细", "websites": "developer.mozilla.org", "mobile": "微信",
         "map": "启用高德底图", "health": "8,129 步", "journal": "手写日记"}


@contextmanager
def preview(port):
    with socket.socket() as check:
        check.bind(("127.0.0.1", port))
    proc = subprocess.Popen(
        ["node", "node_modules/vite/bin/vite.js", "--config", "scripts/ui-preview/vite.config.ts",
         "--host", "127.0.0.1", "--port", str(port), "--strictPort"],
        cwd=ROOT, creationflags=getattr(subprocess, "CREATE_NO_WINDOW", 0))
    try:
        for _ in range(200):
            if proc.poll() is not None:
                raise RuntimeError("Preview server exited")
            try:
                with socket.create_connection(("127.0.0.1", port), timeout=1):
                    break
            except OSError:
                time.sleep(0.1)
        else:
            raise TimeoutError("Preview server did not start")
        yield f"http://127.0.0.1:{port}/"
    finally:
        proc.terminate()
        proc.wait(timeout=10)


def test_pages(base, screenshots):
    if screenshots:
        screenshots.mkdir(parents=True, exist_ok=True)
    with sync_playwright() as pw:
        browser = pw.chromium.launch(channel="chrome", headless=True)
        page = browser.new_page(locale="zh-CN", timezone_id="Asia/Shanghai")
        page.set_default_timeout(12000)
        errors = []
        page.on("pageerror", lambda err: errors.append(str(err)))
        page.on("response", lambda r: errors.append(f"{r.status} {r.url}") if r.status >= 400 else None)
        page.route("**/*", lambda route: route.continue_() if route.request.url.startswith(base) else route.abort())
        for theme, width, height in [("light", 1440, 900), ("dark", 1180, 760)]:
            page.set_viewport_size({"width": width, "height": height})
            for name, text in PAGES.items():
                page.goto(base + f"?page={name}&theme={theme}&motion=reduce&format=hm")
                content = page.locator("#" + name + "-content")
                content.get_by_text(text, exact=True).first.wait_for()
                page.evaluate("document.fonts.ready")
                page.wait_for_timeout(210)
                if screenshots:
                    page.screenshot(path=screenshots / f"{name}-{theme}.png")
                assert content.evaluate("m => m.scrollWidth <= m.clientWidth+1"), name
                if name == "life":
                    content.get_by_text("多轨", exact=True).click()
                    ruler = content.locator(".km-selectable").bounding_box()
                    x, y = ruler["x"], ruler["y"] + 66
                    page.mouse.move(x + 10, y)
                    page.mouse.down()
                    page.mouse.move(x + 200, y)
                    page.mouse.up()
                    content.get_by_text("取消选择", exact=True).click()
                elif name == "websites":
                    content.get_by_role("searchbox").fill("github.com")
                    content.get_by_text("github.com", exact=True).first.click()
                    content.get_by_text("项目讨论", exact=False).first.wait_for()
                elif name == "mobile":
                    content.get_by_role("button", name="双端", exact=True).click()
                    content.get_by_text("电脑 · Chrome", exact=True).first.wait_for()
                elif name == "map":
                    content.get_by_text("回放", exact=True).click()
                    content.get_by_text("暂停", exact=True).click()
                    content.get_by_text("校准", exact=True).last.click()
                    content.get_by_role("textbox").fill("临时站点")
                    content.get_by_text("保存", exact=True).click()
                    content.get_by_text("临时站点", exact=True).last.wait_for()
                elif name == "health":
                    content.get_by_role("button", name="压力", exact=True).click()
                    assert content.locator(".km-curve path").count() == 1
                elif name == "journal":
                    content.get_by_role("textbox").fill("新的草稿")
                    content.get_by_role("textbox").press("Control+s")
                    content.get_by_text("手写内容已保存", exact=True).wait_for()
                print(name, theme, "OK", flush=True)
        page.goto(base + "?page=life&offline")
        page.get_by_text("离线预览", exact=False).wait_for()
        page.get_by_text("电脑前台明细").wait_for()
        page.goto(base + "?page=map&empty")
        page.get_by_text("当天暂无轨迹").wait_for()
        browser.close()
        assert not errors, errors


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=1438)
    parser.add_argument("--screenshots", type=Path)
    options = parser.parse_args()
    with preview(options.port) as origin:
        test_pages(origin, options.screenshots)
