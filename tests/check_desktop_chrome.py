"""Run python tests/check_desktop_chrome.py with installed Google Chrome and playwright."""
from datetime import datetime
from os import environ
from pathlib import Path
from tempfile import gettempdir
from urllib.parse import urlsplit

from playwright.sync_api import expect, sync_playwright

SRC = Path(environ.get("KNOWME_UI_DIR", Path(__file__).resolve().parents[1] / "clients/windows/desktop_ui"))
OUT = Path(gettempdir()) / "KnowMeV214UI-qa"
ORIGIN = "https://knowme-ui.invalid"
DATE = "2026-12-13"
MIDNIGHT = int(datetime.fromisoformat(DATE + "T00:00:00+08:00").timestamp() * 1000)
MIN = 60000


def at(minutes):
    return MIDNIGHT + minutes * MIN


def session(start, end, name, event_id):
    return dict(start_ms=at(start), end_ms=at(end), duration_ms=(end-start)*MIN,
                app_name=name, exe=name+".exe", app_id=name+".exe", event_id=event_id,
                win_title="KnowMe 研究笔记 " + "A very long title " * 8)


def fixtures():
    pc = [session(4, 206, "Antigravity", "a"), session(684, 900, "ChatGPT", "b"),
          session(850, 1003, "ChatGPT", "c")]
    phone = [session(100, 106, "微信", "p1"), session(719, 721, "钱包", "p2"),
             session(758, 766, "微信", "p3")]
    apps = [dict(exe=r["exe"], app_name=r["app_name"], duration_ms=duration * MIN,
                 sessions_count=2, titles=[dict(title=r["win_title"], duration_ms=duration * MIN)])
            for r, duration in [(pc[1], 319), (pc[0], 202)]]
    remote = dict(
        date=DATE, tz="Asia/Shanghai",
        screen_usage=dict(phone_timeline=phone, pc_timeline=pc, phone_top_apps=phone[:1]),
        sleep=[dict(bed_ms=at(216), wake_ms=at(684), total_min=468, deep_min=78,
                    light_min=218, rem_min=155, is_nap=False)],
        spatial_segments=[dict(seg_type="stay", place_name="家（西苑小区）", start_ms=at(10),
                               end_ms=at(868), duration_s=858*60, center_lat=31, center_lon=121)],
        health_summary=dict(steps=1935, hr_avg=81, calories=156),
        totals=dict(pc_active_ms=521*MIN, phone_active_ms=16*MIN, combined_screen_union_ms=521*MIN),
        workouts=[],
    )
    return {
        "/api/local/state": dict(cur_app=dict(exe="Code.exe", app_name="编辑器长名称测试 Code",
                                              cur_dur_ms=10*MIN, win_title="KnowMe 研究笔记"),
                                 theme="light", media_active=True, paused=False, top_apps_short=apps,
                                 today_total_ms=521*MIN, idle_s=30, switches_today=32, state_label="正在记录"),
        "/api/local/pc_day": dict(total_ms=521*MIN, apps=apps, timeline=pc, hourly_mins=[0]*24,
                                  websites=[], switches=32),
        "/api/local/pc_trends": dict(days=[dict(date=DATE, total_ms=521*MIN)]),
        "/api/remote/day/"+DATE: remote,
        "/api/remote/status": dict(sources=[], total_events=234),
        "/api/local/config": dict(config={}),
        "/api/local/icons_gallery": dict(items=[]),
        "/api/local/journal": dict(handwritten="今日回顾", revision="demo"),
        "/api/local/storage_info": dict(disk_free_gb=289),
    }


def intercept(route, data):
    url = urlsplit(route.request.url)
    if url.hostname != "knowme-ui.invalid":
        return route.abort()
    path = url.path
    if path in ("/index.html", "/app.js", "/style.css", "/review.css", "/review.js",
                "/dawn_micro.js", "/data_helpers.js"):
        asset = SRC / path[1:]
        return route.fulfill(path=asset) if asset.is_file() else route.fulfill(status=404)
    if path.endswith(".png") or path in ("/api/local/icon", "/favicon.ico"):
        return route.fulfill(path=SRC.parent / "assets/app_icon.png")
    return route.fulfill(json={"ok": True, **data.get(path, {})})


MEASURE = """() => {
  const items = [...document.querySelectorAll('header.titlebar button,header.titlebar input,#liveCapsule')];
  const errors = [];
  for (const [i, item] of items.entries()) {
    const r = item.getBoundingClientRect();
    if (!r.width) continue;
    if (r.left < -1 || r.right > innerWidth + 1) errors.push(item.id + ' clipped');
    if (item.id === 'liveCapsule' && item.scrollWidth > item.clientWidth + 2)
      errors.push(item.id + ' overflow');
    for (const other of items.slice(i+1)) {
      if (item.contains(other) || other.contains(item)) continue;
      const q = other.getBoundingClientRect();
      if (Math.min(r.right, q.right) - Math.max(r.left, q.left) > 1 &&
          Math.min(r.bottom, q.bottom) - Math.max(r.top, q.top) > 1)
        errors.push(item.id + ' intersects ' + other.id);
    }
  }
  for (const el of document.querySelectorAll('#mainViewport,.view-pane.is-active')) {
    const excess = el.scrollWidth - el.clientWidth;
    if (excess > 2) errors.push(el.id + ' horizontal overflow ' + excess);
  }
  return errors;
}"""


def check_bottom_gap(page, capture=None):
    viewport = page.locator("#mainViewport")
    original = viewport.evaluate("el => el.scrollTop")
    for position, fraction in (("top", 0), ("middle", 0.5), ("bottom", 1)):
        result = viewport.evaluate("""(el, fraction) => {
            const max = el.scrollHeight - el.clientHeight;
            el.scrollTop = max * fraction;
            const frame = document.querySelector('#mainApp');
            // The 1px outer frame is not part of the background gutter.
            const edge = frame.getBoundingClientRect().top + frame.clientTop + frame.clientHeight;
            const rect = el.getBoundingClientRect();
            const rail = document.querySelector('.mesh-capsule').getBoundingClientRect();
            return {
                gap: edge - rect.bottom,
                railGap: rail.width ? edge - rail.bottom : null,
                underContent: el.contains(document.elementFromPoint((rect.left + rect.right)/2, edge - 8)),
                scrollError: Math.abs(el.scrollTop - max * fraction)
            };
        }""", fraction)
        assert result["gap"] == 16 and not result["underContent"], (position, result)
        assert result["railGap"] in (16, None), (position, result)
        assert result["scrollError"] <= 1, (position, result)
        if capture:
            page.screenshot(path=OUT/f"{capture}-{position}.png", animations="disabled")
    viewport.evaluate("(el, y) => el.scrollTop = y", original)


def check_interactions(page):
    page.locator(".nav-item[data-tab=overview]").click()
    page.locator("#reviewTabs [data-mode=story]").click()
    expect(page.locator("#reviewFeed > :first-child")).to_contain_text("现在")
    expect(page.locator("#reviewFeed details").first).to_contain_text("ChatGPT")
    starts = page.locator("#reviewFeed details").evaluate_all(
        "els => els.map(el => Number(el.dataset.key.split('-')[0]))")
    assert len(starts) >= 3 and starts == sorted(starts, reverse=True), starts
    # The two ChatGPT sessions overlap by 50 min and cross several hours.
    event = page.locator("#reviewFeed details").filter(has_text="ChatGPT")
    expect(event.locator(".review-length")).to_have_text("5h 19m")
    expect(page.locator(".hour-summary-btn[data-hr='14'] .tag-pc")).to_have_text("电脑 1h 0m")
    event.locator("summary").click()
    expect(event.locator(".review-body")).to_be_visible()
    issues = page.evaluate(MEASURE)
    assert not issues, issues
    page.locator("#reviewBand button.c-sleep").click()
    sleep = page.locator("#reviewFeed details[open]")
    expect(sleep.locator("summary")).to_contain_text("睡眠")
    sleep.locator("[data-event]").click()
    inspector = page.locator("#scrubberInspector")
    band = page.locator("#scrubberLockBand")
    expect(inspector).to_contain_text("已锁定 03:36–11:24")
    expect(band).to_be_visible()
    page.keyboard.press("Escape")
    expect(band).to_be_hidden()
    expect(inspector).not_to_contain_text("已锁定")
    expect(page.locator("#scrubberTracks .t-row")).to_have_count(4)
    expect(page.locator("#scrubberTracks")).not_to_contain_text("运动锻炼")
    phone = page.locator("#scrubberTracks [data-track=phone]")
    heat = phone.evaluate_all("els => els.map(e => +e.style.getPropertyValue('--heat'))")
    assert len(heat) == 6 and 0 < min(heat) < max(heat) <= 1, heat
    page.locator("#scrubberTracks [data-track=pc]").last.click()
    expect(inspector).to_contain_text("已锁定 11:24–16:43")
    expect(band).to_be_visible()
    page.locator("#btnTlUnlock").click()
    expect(band).to_be_hidden()

    lane = page.locator("#scrubberTracks .t-lane").first
    lane.scroll_into_view_if_needed()
    box = lane.bounding_box()
    y = box["y"] + box["height"] / 2
    page.mouse.move(box["x"] + box["width"] / 4, y)
    page.mouse.down()
    page.mouse.move(box["x"] + box["width"] / 2, y, steps=8)
    page.mouse.up()
    expect(inspector).to_contain_text("选中")
    expect(band).to_be_visible()
    assert abs(band.bounding_box()["width"] - box["width"] / 4) < 2
    page.keyboard.press("Escape")
    expect(band).to_be_hidden()
    window = page.locator("#tlWindow")
    expect(window).to_have_text("00:00–24:00")
    # Zoom towards 06:00, allowing the cursor to round to a whole pixel.
    lane.hover(position={"x": box["width"] / 4, "y": box["height"] / 2})
    page.mouse.wheel(0, -100)
    expect(window).not_to_have_text("00:00–24:00")
    left, right = [int(t[:2]) * 60 + int(t[3:]) for t in window.inner_text().split("–")]
    assert right - left == 720 and abs(left - 180) < 3, (left, right)
    page.locator("#tlEarlier").click()
    expect(page.locator("#tlEarlier")).to_be_disabled()
    expect(window).to_have_text("00:00–12:00")
    page.locator("#tlLater").click()
    expect(window).to_have_text("06:00–18:00")
    page.locator("#tlLess").click()
    expect(window).to_have_text("00:00–24:00")
    print("Checked review, timeline, heat, lock, drag, Escape, zoom and pan", flush=True)


def run(browser):
    OUT.mkdir(parents=True, exist_ok=True)
    print("Screenshots", OUT, flush=True)
    data, errors = fixtures(), []
    context = browser.new_context(viewport={"width": 1280, "height": 800},
                                  timezone_id="Asia/Shanghai", service_workers="block", locale="zh-CN")
    context.route("**/*", lambda route: intercept(route, data))
    context.clock.set_fixed_time(datetime.fromisoformat(DATE+"T16:43:00+08:00"))
    context.set_default_timeout(3000)
    hud = context.new_page()
    page = context.new_page()
    for tab in (hud, page):
        tab.on("pageerror", lambda err: errors.append(str(err)))
    hud.set_viewport_size({"width": 356, "height": 468})
    hud.goto(ORIGIN+"/index.html?mode=hud")
    page.goto(ORIGIN+"/index.html")
    hud.wait_for_function("document.querySelector('#hudTodayTotal').innerText !== '0m'")
    hud.screenshot(path=OUT/"hud.png")
    if not hud.locator("#hudApp").is_visible() or not hud.locator("#hudCurApp").inner_text():
        errors.append("HUD content missing")
    if page.locator("html").get_attribute("data-theme") != "light":
        errors.append("default theme")
    for theme in ("dark", "light"):
        page.locator("#btnToggleTheme").click()
        for tab in (page, hud):
            tab.wait_for_function("theme => document.documentElement.dataset.theme === theme", arg=theme)
            tab.reload()
            expect(tab.locator("html")).to_have_attribute("data-theme", theme)
        hud.wait_for_function("document.querySelector('#hudTodayTotal').innerText !== '0m'")
        hud.screenshot(path=OUT/f"hud-{theme}.png")
    for width in (760, 896, 960, 980, 1080, 1280):
        page.set_viewport_size({"width": width, "height": 800})
        for tab in ("overview", "tracks", "screen", "map", "health", "journal", "settings"):
            if tab == "tracks":
                page.locator("#reviewTabs [data-mode=tracks]").click()
            else:
                page.locator(f".nav-item[data-tab={tab}]").click()
                page.locator("#view-"+tab).wait_for(state="visible")
                if tab == "overview" and not page.locator("#reviewStory").is_visible():
                    page.locator("#reviewTabs [data-mode=story]").click()
            page.wait_for_timeout(475)
            if tab == "screen":
                page.locator("#screenDeviceTabs [data-sdev=phone]").click()
                expect(page.locator("#screenSummaryNote")).to_contain_text("手机已同步 16m")
                expect(page.locator("#hourlyRhythmChart title").nth(1)).to_contain_text("活跃 6 分钟")
                expect(page.locator("#screenDeepList")).to_contain_text("14m")
                assert page.locator("#hourlyRhythmChart rect").evaluate_all(
                    "bars => Math.max(...bars.map(b => +b.getAttribute('height'))) > 0")
                page.screenshot(path=OUT/"1280-screen-phone.png", animations="disabled")
                page.locator("#screenDeviceTabs [data-sdev=both]").click()
                expect(page.locator("#screenSummaryNote")).to_contain_text("8h 41m")
                expect(page.locator("#hourlyRhythmChart title").nth(1)).to_contain_text("活跃 60 分钟")
                page.screenshot(path=OUT/"1280-screen-both.png", animations="disabled")
                page.locator("#screenDeviceTabs [data-sdev=pc]").click()
            check_bottom_gap(page, f"{width}-overview" if tab == "overview" and width == 1280 else None)
            page.screenshot(path=OUT/f"{width}-{tab}.png")
            issues = page.evaluate(MEASURE)
            if tab == "overview" and not page.locator("#reviewFeed .review-event").count():
                issues.append("empty review")
            if tab == "tracks" and not page.locator("#scrubberStage .t-lane").count():
                issues.append("empty timeline")
            if issues:
                errors.append((width, tab, issues))
        assert not errors, errors
        check_interactions(page)
        print("Checked", width, "px", flush=True)
    page.set_viewport_size({"width": 760, "height": 520})
    page.locator("#reviewTabs [data-mode=story]").click()
    for _ in range(2):
        page.locator("#btnToggleRail").click()
        page.wait_for_timeout(450)
        assert not page.evaluate(MEASURE)
        check_bottom_gap(page)
    expect(page.locator("#mainViewport")).to_have_css("padding-bottom", "64px")
    expect(page.locator("#hourlyStream .hour-drawer").first).to_have_css("padding-bottom", "20px")
    check_bottom_gap(page, "760")
    page.locator("#mainViewport").evaluate("el => el.scrollTop = 0")
    page.screenshot(path=OUT/"760-minimum.png", animations="disabled")
    context.close()
    assert not errors, errors


if __name__ == "__main__":
    with sync_playwright() as pw:
        chrome = pw.chromium.launch(channel="chrome", headless=True,
                                    args=["--disable-background-networking", "--disable-sync"])
        try:
            run(chrome)
        finally:
            chrome.close()
