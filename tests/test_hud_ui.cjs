const { test } = require("node:test");
const assert = require("node:assert/strict");
const fs = require("node:fs");
const path = require("node:path");
const vm = require("node:vm");

const dir = path.join(__dirname, "../clients/windows/desktop_ui");
const script = fs.readFileSync(path.join(dir, "app.js"), "utf8");
const markup = fs.readFileSync(path.join(dir, "index.html"), "utf8");
const flush = () => new Promise(resolve => setImmediate(resolve));

// Run the actual HUD branch against a small DOM that records all writes.
function createHud() {
  const writes = [];
  const track = (tag, target) => new Proxy(target, {
    set(obj, key, value) {
      writes.push(tag + "." + key);
      obj[key] = value;
      return true;
    },
  });
  const slots = [];
  function node(id) {
    return track(id, {
      style: track(id + ".style", {}),
      classList: { add() {} },
      getAttribute(name) { return this[name]; },
      addEventListener(type, callback) { this[type] = callback; },
      appendChild(row) { slots.push(row); },
    });
  }
  const el = Object.fromEntries([...markup.matchAll(/id="([^"]+)"/g)].map(([, id]) => [id, node(id)]));
  el.hudRankTemplate.content = { firstElementChild: { cloneNode() {
    const refs = {};
    const row = node("row" + slots.length);
    row.querySelector = key => refs[key] ||= node(key);
    return row;
  } } };
  const win = node("window");
  const state = { theme: "dark", cur_app: {exe: "a.exe", app_name: "demo", cur_dur_ms: 1000},
    top_apps_short: [{exe: "a.exe", app_name:"demo", duration_ms: 65000}] };
  const env = { tick: null, theme: "light", state, el, slots, writes, win, calls: [], hold: null };
  env.root = {dataset: track("root", {})};
  vm.runInNewContext(script, {
    URLSearchParams, location: {search: "?mode=hud"}, window: win,
    document: {getElementById: id => el[id], documentElement: env.root},
    localStorage: {getItem: () => env.theme},
    setInterval(fn) { env.tick = fn; },
    async fetch(url) {
      env.calls.push(url);
      if (env.hold && url.includes("/state?")) await env.hold;
      return {json: async () => state};
    },
  });
  return env;
}

test("identical polls perform zero writes and elapsed seconds only change the clock", async () => {
  const hud = createHud();
  await flush();
  assert.equal(hud.slots.length, 3);
  assert.equal(hud.slots[0].querySelector(".hud-bar-name").textContent, "demo");
  hud.writes.length = 0;
  await hud.tick();
  assert.deepEqual(hud.writes, []);
  hud.state.cur_app.cur_dur_ms += 1000;
  await hud.tick();
  assert.deepEqual(hud.writes, ["hudCurDur.textContent"]);
  hud.state.top_apps_short = [];
  await hud.tick();
  assert.equal(hud.el.hudNoApps.hidden, false);
  assert.equal(hud.slots[0].hidden, true);
});

test("HUD follows the main theme, including while a stale state response is pending", async () => {
  const hud = createHud();
  await flush();
  assert.equal(hud.root.dataset.theme, "light");
  hud.state.theme = "light";
  hud.theme = "dark";
  hud.win.storage({ key: "knowme_desktop_theme", newValue: "dark" });
  assert.equal(hud.root.dataset.theme, "dark");
  await hud.tick();
  assert.equal(hud.root.dataset.theme, "dark");
});

test("polls serialize and preserve a post-action refresh", async () => {
  const hud = createHud();
  await flush();
  let release;
  hud.hold = new Promise(resolve => { release = resolve; });
  const pending = hud.tick();
  await hud.tick();
  await hud.el.btnHudPause.click();
  assert.deepEqual(hud.calls, ["/api/local/state?hud=1", "/api/local/state?hud=1", "/api/local/pause"]);
  hud.state.paused = true;
  release();
  await pending;
  await flush();
  assert.equal(hud.calls.length, 4);
  assert.equal(hud.el.hudPauseTxt.textContent, "恢复记录");
});
