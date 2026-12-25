"""Run python tests/check_mobile_route_chrome.py with installed Chrome and Playwright."""
from pathlib import Path
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright


WEB = Path(__file__).resolve().parents[1] / "web"
ORIGIN = "https://knowme-test.invalid"
PRIVATE = "mock-private"
READ = "km_route_" + "a" * 43
API = "/api/v1/mobile/route-token"


def check():
    methods, errors, messages = [], [], []
    response = {"ok": True, "token": READ}

    def intercept(route):
        request = route.request
        url = urlsplit(request.url)
        assert request.url.startswith(ORIGIN + "/")
        assert READ not in request.url and PRIVATE not in request.url
        if url.path == API or url.path in ("/api/v1/mobile/access-token/health", "/api/v1/mobile/access-token/life"):
            assert not url.query and not request.post_data
            assert request.headers["x-token"] == PRIVATE
            assert "cookie" not in request.headers
            methods.append(request.method)
            if url.path != API:
                scope = url.path.rsplit("/", 1)[1]
                return route.fulfill(json={"ok": True, "token": "km_" + scope + "_" + "a"*43, "revoked": True})
            return route.fulfill(json=response)
        if url.path == "/":
            return route.fulfill(path=WEB / "index.html")
        if url.path.startswith("/static/"):
            return route.fulfill(path=WEB / Path(url.path).name)
        return route.fulfill(json={})

    with sync_playwright() as playwright:
        browser = playwright.chromium.launch(channel="chrome", headless=True)
        context = browser.new_context(viewport={"width": 320, "height": 640})
        context.route("**/*", intercept)
        context.on("console", lambda msg: messages.append(msg.text))
        context.on("weberror", lambda err: errors.append(err.error))
        main = context.new_page()
        main.add_init_script(f'localStorage.setItem("knowme_token", "{PRIVATE}")')
        main.goto(ORIGIN + "/")
        main.locator("#tabBtnSettings").click()
        with context.expect_page() as result:
            main.get_by_role("link", name="管理授权").click()
        page = result.value
        page.wait_for_load_state()
        assert page.evaluate("window.opener === null")
        assert page.url == ORIGIN + "/static/mobile-route.html"
        code = page.locator("#routeCode")
        status = page.locator("#status")
        generate, revoke = page.locator("#generate"), page.locator("#revoke")
        page.once("dialog", lambda d: d.dismiss())
        generate.click()
        assert not methods
        page.once("dialog", lambda d: d.accept())
        generate.click()
        expect(code).to_have_text(READ)
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        assert page.evaluate("Object.entries(localStorage)") == [["knowme_token", PRIVATE]]
        assert page.evaluate("sessionStorage.length") == 0
        page.once("dialog", lambda d: d.dismiss())
        revoke.click()
        expect(code).to_have_text(READ)
        assert methods == ["POST"]
        page.on("dialog", lambda d: d.accept())
        page.locator("#dismiss").click()
        expect(code).to_be_empty()
        generate.click()
        expect(code).to_have_text(READ)
        page.evaluate("""() => {
            Object.defineProperty(document, 'hidden', {value: true, configurable: true});
            document.dispatchEvent(new Event('visibilitychange'));
            delete document.hidden;
        }""")
        expect(code).to_be_empty()
        response.clear()
        response.update(ok=True, revoked=True)
        revoke.click()
        expect(status).to_contain_text("已撤销")
        response.update(revoked=False)
        revoke.click()
        expect(status).to_contain_text("当前没有")
        response.clear()
        response.update(ok=False, error=READ)
        generate.click()
        expect(status).to_contain_text("未能确认")
        assert READ not in page.content()
        response.update(ok=True, token=READ)
        # A late response must not redisplay a code after the page was left.
        page.evaluate("""() => {
            document.getElementById('generate').click();
            window.dispatchEvent(new Event('pagehide'));
        }""")
        expect(status).to_contain_text("无法再次查看")
        expect(code).to_be_empty()
        for scope in ("health", "life"):
            page.select_option("#scope", scope)
            generate.click()
            expect(code).to_have_text("km_" + scope + "_" + "a"*43)
            page.select_option("#scope", "route")
            expect(code).to_be_empty()
            page.select_option("#scope", scope)
            revoke.click()
            expect(status).to_contain_text("已撤销")
        page.evaluate("localStorage.clear()")
        generate.click()
        expect(status).to_contain_text("登录")
        assert methods == ["POST", "POST", "DELETE", "DELETE", "POST", "POST"] + ["POST","DELETE"]*2
        assert READ not in "".join(messages) and PRIVATE not in "".join(messages)
        assert not errors
        browser.close()
    print("PASS: private dashboard and mobile route grant, mocked Chrome checks")


if __name__ == "__main__":
    check()
