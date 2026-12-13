(function (root) {
  "use strict";

  function sessionKey(row) {
    const source = String(row.source_id || "pc");
    const eventId = String(row.event_id || row.session_id || "");
    if (eventId) return `${source}:${eventId}`;
    return [
      row.exe || row.app_id || "",
      row.app_name || "",
      row.win_title || row.title || "",
      row.url_domain || "",
      Number(row.start_ms || 0),
      Number(row.end_ms || 0),
    ].join("|");
  }

  function mergePcTimelines(localRows, remoteRows) {
    const byKey = new Map();
    const localByEventId = new Map();
    for (const row of localRows || []) {
      const id = String(row && (row.event_id || row.session_id) || "");
      if (id) localByEventId.set(id, row);
    }
    const localRefs = new Set(localRows || []);
    for (const sourceRow of [...(remoteRows || []), ...(localRows || [])]) {
      let row = sourceRow;
      if (!row || Number(row.end_ms) <= Number(row.start_ms)) continue;
      const id = String(row.event_id || row.session_id || "");
      const local = id ? localByEventId.get(id) : null;
      const sameSource = local && (!local.source_id || !row.source_id || local.source_id === row.source_id);
      if (id && !localRefs.has(row)) {
        if (sameSource) row = { ...row, ...local, source_id: local.source_id || row.source_id };
      }
      const key = sameSource ? `event:${id}` : sessionKey(row);
      const previous = byKey.get(key);
      // Prefer the local row because it contains the unredacted local detail
      // allowed by the user's privacy settings and may include a live title.
      if (!previous || localRefs.has(sourceRow)) byKey.set(key, { ...row });
    }
    return [...byKey.values()].sort((a, b) => Number(a.start_ms) - Number(b.start_ms));
  }

  function intervalUnionMs(intervals, startMs = -Infinity, endMs = Infinity) {
    const sorted = (intervals || [])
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

  const api = { intervalUnionMs, mergePcTimelines, mergeSpatialForTimeline, zonedDayBounds };
  root.KnowMeData = api;
  if (typeof module !== "undefined" && module.exports) module.exports = api;
})(typeof globalThis !== "undefined" ? globalThis : this);
