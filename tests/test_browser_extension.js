"use strict";

const test = require("node:test");
const assert = require("node:assert/strict");
const vm = require("node:vm");
const fs = require("node:fs");
const path = require("node:path");
const source = fs.readFileSync(path.resolve(__dirname, "../clients/windows/browser_extension/background.js"), "utf8");
const settle = () => new Promise((resolve) => setImmediate(resolve));

function fixture(userAgent = "Chrome/120") {
  const events = {};
  const event = (key) => ({ addListener(fn) { events[key] = fn; } });
  const state = {
    win: { id: 10, focused: true, state: "normal" },
    tab: {
      windowId: 10, id: 1, active: true, audible: true,
      title: "lecture", url: "https://www.example.test/watch?id=1#time",
      favIconUrl: "https://cdn.test/icon?t=14",
    },
    payloads: [], events,
    query: async () => state.tab ? [state.tab] : [],
  };
  vm.runInNewContext(source, {
    navigator: { userAgent }, URL, AbortSignal,
    setInterval: (fn) => { events.tick = fn; },
    fetch: async (_url, opts) => {
      state.payloads.push(JSON.parse(opts.body));
      return { ok: true };
    },
    chrome: {
      runtime: { onMessage: event("status") },
      tabs: {
        query: (opts) => state.query(opts),
        onActivated: event("activate"), onUpdated: event("update"), onRemoved: event("remove"),
      },
      windows: { getLastFocused: async () => state.win, onFocusChanged: event("focus") },
      alarms: { create() {}, onAlarm: event("alarm") },
      action: { setBadgeText() {} },
    },
  });
  return state;
}

test("browser and focused-window identity are separate, blur retains media only for matching window", async () => {
  const chrome = fixture();
  const edge = fixture("Chrome/120 Edg/120");
  await settle();
  assert.equal(chrome.payloads[0].browser, "Google Chrome");
  assert.equal(edge.payloads[0].browser, "Microsoft Edge");
  assert.equal(edge.payloads[0].window_focused, true);
  assert.equal(edge.payloads[0].url, "https://www.example.test/watch");
  assert.equal(edge.payloads[0].fav_icon, "https://cdn.test/icon");
  edge.events.focus(-1);
  await settle();
  const blurred = edge.payloads.at(-1);
  assert.equal(blurred.window_focused, false);
  assert.equal(blurred.window_id, 10);
  assert.equal(blurred.audible, true);
  edge.win.state = "minimized";
  edge.events.tick();
  await settle();
  assert.equal(edge.payloads.at(-1).window_minimized, true);
});

test("anonymous or closed tabs clear cached identity and media flags", async () => {
  const s = fixture();
  await settle();
  s.tab.incognito = true;
  s.events.activate();
  await settle();
  s.tab = null;
  s.events.remove(1);
  await settle();
  assert.equal(s.payloads.length, 3);
  for (const p of s.payloads.slice(1)) {
    assert.equal(p.tab_id, -1);
    assert.equal(p.window_id, -1);
    assert.equal(p.domain + p.title + p.url + p.fav_icon + p.navigation_id, "");
    assert.equal(p.audible, false);
    assert.equal(p.window_focused, false);
  }
});

test("title changes, reloading the same URL and query-only navigation use appropriate visit IDs", async () => {
  const s = fixture();
  await settle();
  const change = async (fields) => {
    Object.assign(s.tab, fields);
    s.events.update(1, fields, s.tab);
    await settle();
    return s.payloads.at(-1).navigation_id;
  };
  const original = s.payloads[0].navigation_id;
  assert.equal(await change({title: "lecture (10:00)"}), original);
  const reload = await change({status: "loading"});
  assert.notEqual(reload, original);
  assert.equal(await change({status: "complete"}), reload);
  const next = await change({url: "https://www.example.test/watch?id=2"});
  assert.notEqual(next, reload);
  assert.equal(s.payloads.at(-1).url, "https://www.example.test/watch");
  await change({mutedInfo: {muted: true}});
  assert.equal(s.payloads.at(-1).audible, false);
  assert.ok(s.payloads.every((p, n) => !n || p.ts_ms > s.payloads[n - 1].ts_ms));
});

test("a delayed old tab query cannot overwrite a newer tab", async () => {
  const s = fixture();
  let resolveOld;
  const original = s.tab;
  s.query = () => new Promise((resolve) => { resolveOld = resolve; });
  await settle();
  s.query = async () => [{...original, id: 99, title: "latest"}];
  s.events.activate();
  await settle();
  resolveOld([original]);
  await settle();
  assert.deepEqual(s.payloads.map((p) => p.tab_id), [99]);
});
