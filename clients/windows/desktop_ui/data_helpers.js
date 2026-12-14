(function (root) {
  "use strict";

  function validSession(row) {
    return row && row.start_ms != null && row.end_ms != null &&
      Number.isFinite(Number(row.start_ms)) && Number.isFinite(Number(row.end_ms)) &&
      Number(row.start_ms) < Number(row.end_ms);
  }

  function mergePcTimelines(localRows, remoteRows) {
    const byStart = new Map();
    const eventId = row => row.event_id || row.session_id;
    // An erasure can split a single event into several disjoint surviving parts.
    // Older server rows lack event IDs and URL details, so also match exact spans.
    for (const row of [...(remoteRows || []), ...(localRows || [])]) {
      if (!validSession(row)) continue;
      const app = String(row.exe || row.app_id || row.app_name || "").toLowerCase();
      const key = Number(row.start_ms);
      if (!byStart.has(key)) byStart.set(key, []);
      const group = byStart.get(key);
      const match = group.find(r => {
        if (r.source_id && row.source_id && r.source_id !== row.source_id) return false;
        if (eventId(r) && eventId(row)) return eventId(r) === eventId(row);
        return Number(r.end_ms) === Number(row.end_ms) &&
          String(r.exe || r.app_id || r.app_name || "").toLowerCase() === app;
      });
      if (!match) {
        group.push({ ...row });
      } else {
        const source = row.source_id || match.source_id;
        const id = eventId(row) || eventId(match);
        // A trimmed local copy takes precedence over a pending stale upload.
        Object.assign(match, row, { duration_ms: Number(row.end_ms) - key });
        if (source) match.source_id = source;
        if (id) match.event_id = id;
      }
    }
    return [...byStart.values()].flat().sort((a, b) => a.start_ms - b.start_ms);
  }

  function intervalUnionMs(intervals, startMs = -Infinity, endMs = Infinity) {
    const sorted = (intervals || [])
      .filter(validSession)
      .map((item) => ({
        start: Math.max(startMs, Number(item.start_ms)),
        end: Math.min(endMs, Number(item.end_ms)),
      }))
      .filter((item) => Number.isFinite(item.start) && Number.isFinite(item.end) && item.end > item.start)
      .sort((a, b) => a.start - b.start);
    let total = 0;
    let start = null;
    let end = null;
    for (const item of sorted) {
      if (start === null) {
        start = item.start;
        end = item.end;
      } else if (item.start <= end) {
        end = Math.max(end, item.end);
      } else {
        total += end - start;
        start = item.start;
        end = item.end;
      }
    }
    return start === null ? 0 : total + end - start;
  }

  function summarizeUsage(rows, ws, we, labelFn = row => row.app_name || row.exe || row.app_id) {
    const sessions = (rows || []).filter(r => validSession(r) && r.start_ms < we && r.end_ms > ws);
    const grouped = (short) => {
      const byLabel = new Map();
      for (const row of sessions) {
        const label = labelFn(row, short);
        if (!label) continue;
        if (!byLabel.has(label)) byLabel.set(label, []);
        byLabel.get(label).push(row);
      }
      return [...byLabel].map(([label, spans]) => [label, intervalUnionMs(spans, ws, we)])
        .filter(([, ms]) => ms > 0)
        .sort((a, b) => b[1] - a[1]);
    };
    return { totalMs: intervalUnionMs(sessions, ws, we), topApps: grouped(false), topShort: grouped(true) };
  }

  function phoneBins(rows, ws, we, labelFn) {
    const step = 15 * 60000;
    const buckets = new Map();
    for (const row of rows || []) {
      if (!validSession(row)) continue;
      const start = Math.max(ws, row.start_ms);
      const end = Math.min(we, row.end_ms);
      if (end <= start) continue;
      for (let t = Math.floor(start / step) * step; t < end; t += step) {
        if (!buckets.has(t)) buckets.set(t, []);
        buckets.get(t).push(row);
      }
    }
    return [...buckets].sort(([a], [b]) => a - b).map(([t, spans]) => {
      const s = Math.max(ws, t);
      const e = Math.min(we, t + step);
      const { totalMs, topApps } = summarizeUsage(spans, s, e, labelFn);
      return { s, e, activeMs: totalMs, topApps };
    });
  }

  function zonedDayBounds(dateString, timeZone) {
    const [year, month, day] = String(dateString).split("-").map(Number);
    const tz = timeZone || Intl.DateTimeFormat().resolvedOptions().timeZone || "UTC";
    const resolveMidnight = (y, m, d) => {
      const targetUtc = Date.UTC(y, m - 1, d);
      let guess = targetUtc;
      for (let i = 0; i < 4; i += 1) {
        const parts = new Intl.DateTimeFormat("en-US", {
          timeZone: tz,
          year: "numeric",
          month: "2-digit",
          day: "2-digit",
          hour: "2-digit",
          minute: "2-digit",
          second: "2-digit",
          hourCycle: "h23",
        }).formatToParts(new Date(guess));
        const value = Object.fromEntries(parts.map((part) => [part.type, part.value]));
        const displayedUtc = Date.UTC(
          Number(value.year), Number(value.month) - 1, Number(value.day),
          Number(value.hour), Number(value.minute), Number(value.second),
        );
        const next = targetUtc - (displayedUtc - guess);
        if (next === guess) break;
        guess = next;
      }
      return guess;
    };
    const nextDay = new Date(Date.UTC(year, month - 1, day + 1));
    return {
      start_ms: resolveMidnight(year, month, day),
      end_ms: resolveMidnight(nextDay.getUTCFullYear(), nextDay.getUTCMonth() + 1, nextDay.getUTCDate()),
    };
  }

  function haversineMeters(lat1, lon1, lat2, lon2) {
    const rad = (value) => (value * Math.PI) / 180;
    const dLat = rad(lat2 - lat1);
    const dLon = rad(lon2 - lon1);
    const a = Math.sin(dLat / 2) ** 2 + Math.cos(rad(lat1)) * Math.cos(rad(lat2)) * Math.sin(dLon / 2) ** 2;
    return 6371000 * 2 * Math.atan2(Math.sqrt(a), Math.sqrt(1 - a));
  }

  function isStop(segment) {
    return segment && (segment.seg_type === "stay" || segment.seg_type === "brief_stop");
  }

  function samePlace(a, b) {
    if (!isStop(a) || !isStop(b)) return false;
    const left = String(a.place_name || "").trim();
    const right = String(b.place_name || "").trim();
    const hasLeftId = a.place_id != null;
    const hasRightId = b.place_id != null;
    if (hasLeftId && hasRightId && a.place_id !== b.place_id) return false;
    if (left && right && left !== right) return false;
    if (hasLeftId && hasRightId) return true;
    if (left && right) return true;
    if (a.center_lat == null || a.center_lon == null || b.center_lat == null || b.center_lon == null) return false;
    return haversineMeters(a.center_lat, a.center_lon, b.center_lat, b.center_lon) <= 220;
  }

  function mergeSpatialForTimeline(rawSegments) {
    const segments = (Array.isArray(rawSegments) ? rawSegments : [])
      .filter((s) => s && Number(s.end_ms) > Number(s.start_ms))
      .map((s) => ({ ...s }))
      .sort((a, b) => Number(a.start_ms) - Number(b.start_ms));
    let i = 0;
    while (i < segments.length) {
      const current = segments[i];
      if (!isStop(current)) {
        i += 1;
        continue;
      }
      let j = i + 1;
      const gaps = [];
      while (j < segments.length && segments[j].seg_type === "gap") gaps.push(segments[j++]);
      const gapMs = gaps.reduce((sum, gap) => sum + Math.max(0, Number(gap.end_ms) - Number(gap.start_ms)), 0);
      const explicitPowerSave = gaps.length > 0 && gaps.every((gap) => gap.gap_reason === "stationary_power_save");
      const hasExplicitOtherReason = gaps.some((gap) => gap.gap_reason && gap.gap_reason !== "stationary_power_save");
      const next = segments[j];
      const actualGapMs = next ? Math.max(0, Number(next.start_ms) - Number(current.end_ms)) : Infinity;
      const reasonableGap = gaps.length === 0
        ? actualGapMs <= 2 * 3600000
        : (explicitPowerSave && gapMs <= 12 * 3600000) || (!hasExplicitOtherReason && actualGapMs <= 2 * 3600000);
      if (j < segments.length && isStop(next) && reasonableGap && samePlace(current, next)) {
        current.end_ms = Math.max(Number(current.end_ms), Number(next.end_ms));
        current.seg_type = "stay";
        current.place_name = current.place_name || next.place_name;
        current.place_id = current.place_id ?? next.place_id;
        current.address = current.address || next.address;
        current.bridged_count = (current.bridged_count || 1) + 1;
        segments.splice(i + 1, j - i);
        continue;
      }
      const trailing = segments[i + 1];
      if (
        trailing && trailing.seg_type === "gap" && trailing.gap_reason === "stationary_power_save" &&
        Number(trailing.start_ms) - Number(current.end_ms) <= 180000 &&
        Number(trailing.end_ms) - Number(current.end_ms) <= 12 * 3600000
      ) {
        current.end_ms = Math.max(Number(current.end_ms), Number(trailing.end_ms));
        current.seg_type = "stay";
        segments.splice(i + 1, 1);
        continue;
      }
      i += 1;
    }
    return segments;
  }

  const api = { intervalUnionMs, summarizeUsage, phoneBins, mergePcTimelines, mergeSpatialForTimeline, zonedDayBounds };
  root.KnowMeData = api;
  if (typeof module !== "undefined" && module.exports) module.exports = api;
})(typeof globalThis !== "undefined" ? globalThis : this);
