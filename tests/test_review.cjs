const test = require('node:test');
const assert = require('node:assert/strict');
require('../clients/windows/desktop_ui/data_helpers.js');
const { buildDay, viewport } = require('../clients/windows/desktop_ui/review.js');

const minute = 60_000;
const dStart = Date.parse('2026-12-13T00:00:00+08:00');
const at = (hour, minutes = 0) => dStart + (hour * 60 + minutes) * minute;
const dEnd = at(24);
const span = (start_ms, end_ms, extra = {}) => ({ start_ms, end_ms, ...extra });
const day = (rows, now = dEnd) => buildDay({
  dStart, dEnd, pcTl: [], phoneTl: [], mergedSpatial: [], workouts: [], sleeps: [], ...rows,
}, now);

test('11:24 to 16:43 reports 5h19m of PC use even when overlapping rows add up to 6h09m', () => {
  const events = day({
    sleeps: [{ bed_ms: at(3, 36), wake_ms: at(11, 24), total_min: 468 }],
    mergedSpatial: [span(at(0,10), at(14,28), {seg_type: 'stay', place_name: 'Home'})],
    pcTl: [
      span(at(14, 10), at(16, 43), { app_name: 'Editor' }),
      span(at(11, 24), at(15), { app_name: 'Editor' }),
    ],
    phoneTl: [span(at(11, 30), at(11, 40), { app_name: 'Chat' })],
  });
  assert.deepEqual(events.map(r => [r.type, r.s, r.e]), [
    ['stay', at(0, 10), at(3, 36)],
    ['sleep', at(3, 36), at(11, 24)],
    ['wake', at(11, 24), at(11, 24)],
    ['pc', at(11, 24), at(16, 43)],
  ]);
  const pc = events[3];
  assert.equal(pc.value, 319 * minute);
  assert.equal(pc.pc.totalMs, 319 * minute);
  assert.deepEqual(pc.pc.topApps, [['Editor', 319 * minute]]);
  assert.equal(pc.phone.totalMs, 10 * minute);
});

test('no activity is invented for an empty day, missing GPS, or a future day', () => {
  assert.deepEqual(day({}), []);
  assert.deepEqual(day({phoneTl: [null, span(at(5), at(4))]}), []);
  assert.deepEqual(day({ mergedSpatial: [span(dStart, dEnd, { seg_type: 'gap' })] }), []);
  assert.deepEqual(day({
    sleeps: [{ bed_ms: at(-1), wake_ms: at(7) }],
    pcTl: [span(at(10), at(13))],
  }, at(-2)), []);
});

test('only the selected day contributes to overnight sleep and screen use', () => {
  const events = day({
    sleeps: [{ bed_ms: at(-1), wake_ms: at(6), total_min: 420 }],
    phoneTl: [span(at(23, 40), at(25)), span(at(24), at(26))],
    pcTl: [span(at(-1), dStart)],
  }, at(26));
  assert.deepEqual(events.map(r => [r.type, r.s, r.e]), [
    ['sleep', dStart, at(6)],
    ['wake', at(6), at(6)],
    ['phone', at(23, 40), dEnd],
  ]);
  assert.equal(events[0].value, 360 * minute);
  assert.equal(events[2].value, 20 * minute);
});

test('current time clips ongoing sessions and suppresses future wake events and workouts', () => {
  const events = day({
    sleeps: [{ bed_ms: at(12), wake_ms: at(14), is_nap: true }],
    workouts: [span(at(15), at(16))],
    phoneTl: [span(at(12, 50), at(13, 30))],
  }, at(13));
  assert.equal(events.length, 1);
  assert.equal(events[0].type, 'sleep');
  assert.equal(events[0].e, at(13));
  assert.equal(events[0].value, 60 * minute);
  assert.equal(events[0].phone.totalMs, 10 * minute);
});

test('nearby sessions share a chapter without counting the break, longer gaps stay separate', () => {
  const events = day({
    pcTl: [span(at(9), at(9, 10)), span(at(9, 30), at(10)), span(at(10, 21), at(11))],
  });
  assert.deepEqual(events.map(r => [r.s, r.e, r.value]), [
    [at(9), at(10), 40 * minute],
    [at(10, 21), at(11), 39 * minute],
  ]);
});

test('a workout during a stay keeps concurrent device details without duplicating time', () => {
  const events = day({
    mergedSpatial: [span(at(8), at(10), { seg_type: 'stay', place_name: 'Park' })],
    workouts: [span(at(8, 30), at(9), { sport_name: 'Run' })],
    pcTl: [span(at(8, 35), at(8, 55))],
    phoneTl: [span(at(8, 25), at(9, 5))],
  });
  const workout = events.find(r => r.type === 'sport');
  assert.equal(workout.place, 'Park');
  assert.equal(workout.value, 30 * minute);
  assert.equal(workout.pc.totalMs, 20 * minute);
  assert.equal(workout.phone.totalMs, 30 * minute);
  assert.equal(events.reduce((sum, r) => sum + r.phone.totalMs, 0), 40 * minute);
  assert.deepEqual(events.map(r => [r.s, r.e]), [
    [at(8), at(8, 30)], [at(8, 30), at(9)], [at(9), at(10)],
  ]);
});

test('zoom keeps the pointed time at the same relative position and reverses cleanly', () => {
  const zoomed = viewport(8, 16, 0.5, 10);
  assert.deepEqual(zoomed, [9, 13]);
  assert.deepEqual(viewport(...zoomed, 2, 10), [8, 16]);
});

test('zoom stops at 15 minutes and 24 hours without crossing either edge of the day', () => {
  assert.deepEqual(viewport(0, 0, 1, 0), [0, 24]);
  assert.deepEqual(viewport(0, 1, 0.01, 0), [0, 0.25]);
  assert.deepEqual(viewport(23, 24, 0.01, 24), [23.75, 24]);
  assert.deepEqual(viewport(0, 4, 2, 1), [0, 8]);
  assert.deepEqual(viewport(20, 24, 2, 23), [16, 24]);
  assert.deepEqual(viewport(10, 14, 100, 11), [0, 24]);
});
