"use strict";

const ENDPOINT = "http://127.0.0.1:18910/api/local/browser_event";

function detectBrowserName() {
  const ua = navigator.userAgent || "";
  if (ua.includes("Edg/")) return "Microsoft Edge";
  if (ua.includes("OPR/") || ua.includes("Opera")) return "Opera";
  if (ua.includes("Vivaldi")) return "Vivaldi";
  if (ua.includes("Brave")) return "Brave";
  if (ua.includes("Firefox/")) return "Firefox";
  return "Google Chrome";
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

async function reportActiveTab() {
  try {
    const tabs = await chrome.tabs.query({ active: true, lastFocusedWindow: true });
    const tab = tabs && tabs[0];
    if (!tab || tab.incognito) {
      return;
    }

    const rawUrl = tab.url || tab.pendingUrl || "";
    const domain = parseDomain(rawUrl);
    const cleanUrl = sanitizeUrl(rawUrl);
    const title = (tab.title || "").trim();
    const favIcon = tab.favIconUrl && /^https?:\/\//i.test(tab.favIconUrl) ? tab.favIconUrl : "";
    const audible = Boolean(tab.audible);

    const payload = {
      browser: detectBrowserName(),
      domain,
      url: cleanUrl,
      title,
      fav_icon: favIcon,
      audible,
      window_focused: true,
      ts_ms: Date.now(),
    };

    const resp = await fetch(ENDPOINT, {
      method: "POST",
      headers: { "Content-Type": "application/json" },
      body: JSON.stringify(payload),
    });

    lastState = {
      connected: resp.ok,
      domain: domain || "浏览器内部页",
      title,
      audible,
      updatedAt: Date.now(),
    };
    chrome.action.setBadgeText({ text: "" });
  } catch (_err) {
    lastState.connected = false;
  }
}

chrome.tabs.onActivated.addListener(() => {
  reportActiveTab();
});

chrome.tabs.onUpdated.addListener((_tabId, changeInfo, tab) => {
  if (!tab || !tab.active || tab.incognito) return;
  if (
    changeInfo.url !== undefined ||
    changeInfo.title !== undefined ||
    changeInfo.audible !== undefined ||
    changeInfo.status === "complete"
  ) {
    reportActiveTab();
  }
});

chrome.windows.onFocusChanged.addListener((winId) => {
  if (winId !== chrome.windows.WINDOW_ID_NONE) {
    reportActiveTab();
  }
});

chrome.alarms.create("knowme_tab_sync", { periodInMinutes: 0.4 });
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
