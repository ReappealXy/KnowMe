"""Decisions about foreground activity, independent of Win32 sampling."""
import re

from media_probe import MEETING_EXES, VIDEO_EXES

BROWSER_NAMES = {
    "Google Chrome": "chrome.exe", "Microsoft Edge": "msedge.exe", "Firefox": "firefox.exe",
    "Brave": "brave.exe", "Opera": "opera.exe", "Vivaldi": "vivaldi.exe",
}
READERS = {"acrord32.exe", "acrobat.exe", "sumatrapdf.exe", "foxitpdfreader.exe",
           "foxitreader.exe", "calibre.exe", "ebook-viewer.exe", "kindle.exe", "zotero.exe"}
VIDEO_SITES = ("douyin.com", "bilibili.com", "youtube.com", "iqiyi.com", "youku.com",
               "v.qq.com", "douyu.com", "huya.com", "netflix.com")


def is_reading(exe, title):
    return exe in READERS or bool(re.search(r"\.(pdf|epub)(?:$|\s+[-—|])", title.lower()))


def is_playing(exe, domain, ext, media, browser=False):
    if exe in media.get("paused", ()):
        return False
    sound = exe in media["audible"]
    playing = exe in media["playing"]
    if browser:
        if ext.get("window_minimized"):
            return False
        video = any(domain == d or domain.endswith("." + d) for d in VIDEO_SITES)
        if ext.get("connected"):
            return bool(ext.get("audible") or (video and playing and media["display_required"]))
        return video and (sound or playing)
    if exe in MEETING_EXES:
        return sound or playing
    if exe in VIDEO_EXES:
        return playing or sound or (media["display_required"] and exe in media["visible"]
                                    and len(media["visible"]) == 1)
    return playing and sound and exe not in {"cloudmusic.exe", "qqmusic.exe", "spotify.exe"}


class BrowserReports:
    def __init__(self):
        self.reports = {}

    def add(self, data, now):
        exe = BROWSER_NAMES.get(data.get("browser"))
        if not exe:
            return
        ts = int(data.get("ts_ms") or now)
        if abs(ts-now) > 25000 or ts < self.reports.get(exe, {}).get("ts_ms", 0):
            return
        entry = dict(browser=data["browser"], ts_ms=ts, window_focused=data.get("window_focused", True),
                     tab_id=data.get("tab_id"), window_id=data.get("window_id"),
                     window_minimized=data.get("window_minimized", False),
                     navigation_id=data.get("navigation_id", ""), audible=bool(data.get("audible")))
        for field in ("title", "url", "domain", "fav_icon"):
            entry[field] = str(data.get(field) or "").strip()
        entry["domain"] = entry["domain"].lower()
        self.reports[exe] = entry

    def read(self, now, exe="", foreground=True):
        if exe:
            r = self.reports.get(exe, {})
        else:
            valid = (item for item in self.reports.values() if 0 <= now - item["ts_ms"] <= 25000)
            r = max(valid, key=lambda item: (item["window_focused"],item["ts_ms"]), default={})
        if not r or not 0 <= now - r["ts_ms"] <= 25000:
            return {"connected": False}
        # No tab (including incognito) is an explicit exclusion. The
        # extension sends window_focused=false for these reports as well.
        # Dropping the tab ID here would enable the window-title fallback.
        if r.get("tab_id") == -1:
            return {"connected": True, "tab_id": -1, "browser": r["browser"], "audible": False}
        if foreground and not r["window_focused"]:
            return {"connected": False}
        return dict(r, connected=True)
