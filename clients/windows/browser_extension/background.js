"use strict";

const ENDPOINT = "http://127.0.0.1:18910/api/local/browser_event";

function detectBrowserName() {
  const ua = navigator.userAgent || "";
  const brands = (navigator.userAgentData?.brands || []).map(({brand}) => brand);
  if (ua.includes("Edg/") || brands.includes("Microsoft Edge")) return "Microsoft Edge";
  if (ua.includes("OPR/") || ua.includes("Opera") || brands.includes("Opera")) return "Opera";
  if (ua.includes("Vivaldi") || brands.includes("Vivaldi")) return "Vivaldi";
  if (ua.includes("Brave") || navigator.brave || brands.includes("Brave")) return "Brave";
  if (ua.includes("Firefox/")) return "Firefox";
  return ua.includes("Chrome/") || brands.includes("Google Chrome") ? "Google Chrome" : "Unknown";
}

function parseDomain(rawUrl) {
  if (!rawUrl) return "";
  try {
    const u = new URL(rawUrl);
    if (u.protocol === "http:" || u.protocol === "https:") {
      return u.hostname.replace(/^www\./i, "").toLowerCase();
    }
    if (u.protocol === "file:") return "本地网页文件";
    return "";
  } catch (_e) {
    return "";
  }
}

function sanitizeUrl(rawUrl) {
  if (!rawUrl) return "";
  try {
    const u = new URL(rawUrl);
    if (u.protocol !== "http:" && u.protocol !== "https:") return "";
    // Strip sensitive query tokens/hashes while preserving clean host + path
    return `${u.origin}${u.pathname}`;
  } catch (_e) {
    return "";
  }
}

let lastState = {
  connected: false,
  domain: "",
  title: "",
  audible: false,
  updatedAt: 0,
};

// Navigation and tab selection are different events. A title change (e.g.
// a minute counter) does not begin a visit. Keep these IDs in memory only.
const navigations = new Map();
let generation = 0;
let lastEventMs = 0, navigationSequence = 0;
let lastFocusId;

function updateNavigation(tab, change = {}) {
  if (tab.incognito) {
    navigations.delete(tab.id);
    return "";
  }
  const prior = navigations.get(tab.id);
  const loading = (change.status || tab.status) === "loading";
  // Only compare the URL locally. Different query strings can identify videos
  // on the same path, but query strings must not be included in the payload.
  const url = change.url || tab.url || "";
  // Loading and the committed URL can arrive separately for one navigation.
  const fresh = !prior || (loading && !prior.loading) ||
    (!prior.loading && url !== prior.url);
  const id = fresh ? Date.now() + "-" + (++navigationSequence) : prior.id;
  navigations.set(tab.id, {
    id, url,
    loading,
  });
  return id;
}

async function reportActiveTab() {
  const seq = ++generation;
  const now = Date.now();
  const ts = lastEventMs = lastEventMs - now > 25000 ? now : Math.max(now, lastEventMs + 1);
  try {
    // Query the tab of this specific window, even after switching to another
    // browser. Do not confuse "last focused" with currently focused.
    let win, tab;
    try {
      win = await chrome.windows.getLastFocused();
      if (seq !== generation) return;
      if (win && win.id >= 0 && !win.incognito) {
        [tab] = await chrome.tabs.query({ active: true, windowId: win.id });
      }
    } catch (_e) {
      // A window closing between these calls must also clear stale data.
    }
    if (seq !== generation) return;
    if (!tab || tab.incognito || tab.windowId !== win.id) tab = null;
    const rawUrl = tab?.url || "";
    const domain = parseDomain(rawUrl);
    const cleanUrl = sanitizeUrl(rawUrl);
    const title = (tab?.title || "").trim();
    const favIcon = sanitizeUrl(tab?.favIconUrl);
    const audible = Boolean(tab?.audible && !tab.mutedInfo?.muted);

    const payload = {
      browser: detectBrowserName(),
      tab_id: tab?.id ?? -1,
      window_id: tab?.windowId ?? -1,
      navigation_id: tab ? updateNavigation(tab) : "",
      domain,
      url: cleanUrl,
      title,
      fav_icon: favIcon,
      audible,
      window_focused: Boolean(tab && win.focused && win.state !== "minimized" &&
        (lastFocusId === undefined || lastFocusId === win.id)),
      window_minimized: Boolean(!tab || win.state === "minimized"),
      ts_ms: ts,
    };

    const resp = await fetch(ENDPOINT, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload),
      signal: AbortSignal.timeout(3000),
    });
    if (seq !== generation) return;
    lastState = {
      connected: resp.ok,
      domain: tab ? domain || "浏览器内部页" : "无可记录标签页",
      focused: payload.window_focused,
      title,
      audible,
      updatedAt: Date.now(),
    };
    chrome.action.setBadgeText({ text: "" });
  } catch (_err) {
    if (seq === generation) lastState = { connected: false };
  }
}

chrome.tabs.onActivated.addListener(() => {
  reportActiveTab();
});

chrome.tabs.onUpdated.addListener((_tabId, changeInfo, tab) => {
  if (!tab) return;
  if (
    changeInfo.url !== undefined ||
    changeInfo.title !== undefined ||
    changeInfo.audible !== undefined ||
    changeInfo.mutedInfo !== undefined ||
    changeInfo.status !== undefined
  ) {
    if (tab.active || navigations.has(tab.id)) updateNavigation(tab, changeInfo);
    if (tab.active) reportActiveTab();
  }
});

chrome.tabs.onRemoved.addListener((id) => {
  navigations.delete(id);
  reportActiveTab();
});

chrome.windows.onFocusChanged.addListener((winId) => {
  lastFocusId = winId;
  reportActiveTab();
});

chrome.alarms.create("knowme_tab_sync", { periodInMinutes: 0.5 });
chrome.alarms.onAlarm.addListener((alarm) => {
  if (alarm.name === "knowme_tab_sync") {
    reportActiveTab();
  }
});

chrome.runtime.onMessage.addListener((msg, _sender, sendResponse) => {
  if (msg && msg.type === "GET_STATUS") {
    reportActiveTab().finally(() => sendResponse(lastState));
    return true;
  }
  return false;
});

setInterval(reportActiveTab, 5000);
reportActiveTab();
