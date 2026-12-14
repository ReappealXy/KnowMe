const test = require('node:test');
const assert = require('node:assert/strict');
const { intervalUnionMs, summarizeUsage, phoneBins, mergePcTimelines, mergeSpatialForTimeline, zonedDayBounds } = require('../clients/windows/desktop_ui/data_helpers.js');

test('computer timeline merges local and server copies by event id without dropping unique rows', () => {
  const local = [
    { event_id: 'pc-1', exe: 'Code.exe', start_ms: 0, end_ms: 1000, win_title: 'KnowMe' },
    { event_id: 'pc-2', exe: 'chrome.exe', start_ms: 1500, end_ms: 2500 },
  ];
  const remote = [
    { event_id: 'pc-1', source_id: 'win-mainpc', exe: 'Code.exe', start_ms: 0, end_ms: 1000 },
    { event_id: 'pc-other', source_id: 'win-mainpc', exe: 'notepad.exe', start_ms: 3000, end_ms: 4000 },
  ];
  const merged = mergePcTimelines(local, remote);
  assert.equal(merged.length, 3);
  assert.equal(merged[0].win_title, 'KnowMe');
  assert.deepEqual(merged.map((row) => row.start_ms), [0, 1500, 3000]);
});

test('screen interval union counts simultaneous phone and PC use once', () => {
  assert.equal(intervalUnionMs([
    { start_ms: 0, end_ms: 30 * 60000 },
    { start_ms: 10 * 60000, end_ms: 60 * 60000 },
  ]), 60 * 60000);
  assert.equal(intervalUnionMs([
    { start_ms: 0, end_ms: 30 },
    { start_ms: 40, end_ms: 60 },
  ]), 50);
});

test('11:24–16:43 shows 5h19m even if raw records add up to 6h09m', () => {
  const at = (h, m) => (h * 60 + m) * 60000;
  const data = [
    { app_name: 'Editor', start_ms: at(11, 24), end_ms: at(15, 0) },
    { app_name: 'Editor', start_ms: at(14, 10), end_ms: at(16, 43) },
  ];
  const result = summarizeUsage(data, at(11, 24), at(16, 43));
  assert.equal(result.totalMs, at(5, 19));
  assert.deepEqual(result.topApps, [['Editor', at(5, 19)]]);
});

test('usage durations use actual bounds, retain gaps and union labels independently', () => {
  const rows = [
    { app_name: 'A', url_domain: 'x', start_ms: 0, end_ms: 200, duration_ms: 900 },
    { app_name: 'A', url_domain: 'x', start_ms: 50, end_ms: 200 },
    { app_name: 'A', url_domain: 'y', start_ms: 160, end_ms: 230 },
    { app_name: 'B', url_domain: 'x', start_ms: 250, end_ms: 500 },
    { app_name: 'invalid', start_ms: 30, end_ms: 5 }, null,
  ];
  const result = summarizeUsage(rows, 100, 290, (r, short) => short ? r.url_domain : r.app_name);
  assert.deepEqual(result, {
    totalMs: 170, topApps: [['A', 130], ['B', 40]], topShort: [['x', 140], ['y', 70]],
  });
  assert.equal(summarizeUsage(rows, 230, 250).totalMs, 0);
});

test('old records without IDs merge with rich local details and split server rows survive', () => {
  const first = { source_id: 'win-1', app_id: 'chrome.exe', start_ms: 0, end_ms: 100 };
  const local = [{ event_id: 'id', exe: 'Chrome.exe', start_ms: 0, end_ms: 100, url_domain: 'a.org' }];
  const split = { source_id: 'win-1', event_id: 'two', app_id: 'editor.exe' };
  const merged = mergePcTimelines(local, [
    first, { ...first, source_id: 'win-2' },
    { ...split, start_ms: 100, end_ms: 200 }, { ...split, start_ms: 230, end_ms: 300 },
  ]);
  assert.equal(merged.length, 4);
  assert.equal(merged[0].url_domain, 'a.org');
  assert.equal(merged[0].source_id, 'win-1');
  assert.equal(intervalUnionMs(merged), 270);
});

test('quarter hours align to the clock, clip partial bins and omit inactive gaps', () => {
  const m = 60_000;
  const rows = [
    { app_name: 'Chat', start_ms: 14*m, end_ms: 16*m },
    { app_name: 'Chat', start_ms: 14*m, end_ms: 15*m },
    { app_name: 'News', start_ms: 45*m, end_ms: 50*m },
  ];
  const bins = phoneBins(rows, 14.5*m, 46*m, r => r.app_name.toLowerCase());
  assert.deepEqual(bins, [
    { s: 14.5*m, e: 15*m, activeMs: 30_000, topApps: [['chat', 30_000]] },
    { s: 15*m, e: 30*m, activeMs: m, topApps: [['chat', m]] },
    { s: 45*m, e: 46*m, activeMs: m, topApps: [['news', m]] },
  ]);
});

test('a local trim supersedes stale duration on the same PC and preserves other devices', () => {
  const local = { event_id: 'pc-9', source_id: 'win-a', start_ms: 9, end_ms: 19 };
  const remote = { ...local, end_ms: 99, duration_ms: 90 };
  const result = mergePcTimelines([local], [remote, { ...remote, source_id: 'win-b' }]);
  assert.deepEqual(result, [{ ...local, duration_ms: 10 }, { ...remote, source_id: 'win-b' }]);
});

test('midnight phone session is split between adjacent dates without inflating short bursts', () => {
  const {start_ms: lo, end_ms: midnight} = zonedDayBounds('2026-12-13', 'Asia/Shanghai');
  const rows = [{ app_name: 'Chat', start_ms: midnight-550, end_ms: midnight+750 }];
  assert.equal(phoneBins(rows, lo, midnight)[0].activeMs, 550);
  assert.equal(phoneBins(rows, midnight, midnight+86400000)[0].activeMs, 750);
  assert.equal(summarizeUsage(rows, midnight, midnight+86400000).totalMs, 750);
});

test('screen interval clipping uses the report timezone day boundaries', () => {
  const bounds = zonedDayBounds('2026-12-13', 'Asia/Shanghai');
  assert.equal(bounds.start_ms, Date.parse('2026-12-12T16:00:00Z'));
  assert.equal(bounds.end_ms - bounds.start_ms, 86400000);
  const losAngeles = zonedDayBounds('2026-12-13', 'America/Los_Angeles');
  assert.equal(losAngeles.start_ms, Date.parse('2026-12-13T08:00:00Z'));
});

test('same-place location stays are not bridged across long uncertain GPS gaps', () => {
  const at = (hours) => hours * 3600000;
  const longGap = mergeSpatialForTimeline([
    { seg_type: 'stay', start_ms: at(0), end_ms: at(1), place_id: 1, place_name: '家', center_lat: 31, center_lon: 121 },
    { seg_type: 'gap', start_ms: at(1), end_ms: at(9), gap_reason: 'gps_unavailable' },
    { seg_type: 'stay', start_ms: at(9), end_ms: at(10), place_id: 1, place_name: '家', center_lat: 31, center_lon: 121 },
  ]);
  assert.deepEqual(longGap.map((item) => item.seg_type), ['stay', 'gap', 'stay']);

  const powerSave = mergeSpatialForTimeline([
    { seg_type: 'stay', start_ms: at(0), end_ms: at(1), place_id: 1, place_name: '家', center_lat: 31, center_lon: 121 },
    { seg_type: 'gap', start_ms: at(1), end_ms: at(9), gap_reason: 'stationary_power_save' },
    { seg_type: 'stay', start_ms: at(9), end_ms: at(10), place_id: 1, place_name: '家', center_lat: 31, center_lon: 121 },
  ]);
  assert.equal(powerSave.length, 1);
  assert.equal(powerSave[0].end_ms, at(10));
});

test('location merge respects shop identity and explicit GPS-gap reasons', () => {
  const at = (hours) => hours * 3600000;
  const base = { center_lat: 31, center_lon: 121 };
  const differentShops = mergeSpatialForTimeline([
    { ...base, seg_type: 'stay', start_ms: at(0), end_ms: at(1), place_id: 1, place_name: '咖啡店' },
    { ...base, seg_type: 'stay', start_ms: at(1.1), end_ms: at(2), place_id: 2, place_name: '隔壁餐厅' },
  ]);
  assert.equal(differentShops.length, 2);

  const explicitGap = mergeSpatialForTimeline([
    { ...base, seg_type: 'stay', start_ms: at(0), end_ms: at(1), place_id: 1, place_name: '家' },
    { seg_type: 'gap', start_ms: at(1), end_ms: at(1.5), gap_reason: 'gps_unavailable' },
    { ...base, seg_type: 'stay', start_ms: at(1.5), end_ms: at(2), place_id: 1, place_name: '家' },
  ]);
  assert.deepEqual(explicitGap.map((item) => item.seg_type), ['stay', 'gap', 'stay']);

  const unmarkedLongGap = mergeSpatialForTimeline([
    { ...base, seg_type: 'stay', start_ms: at(0), end_ms: at(1), place_id: 1, place_name: '家' },
    { ...base, seg_type: 'stay', start_ms: at(6), end_ms: at(7), place_id: 1, place_name: '家' },
  ]);
  assert.equal(unmarkedLongGap.length, 2);
});
