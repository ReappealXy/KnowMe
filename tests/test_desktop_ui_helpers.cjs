const test = require('node:test');
const assert = require('node:assert/strict');
const { intervalUnionMs, mergePcTimelines, mergeSpatialForTimeline, zonedDayBounds } = require('../clients/windows/desktop_ui/data_helpers.js');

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
