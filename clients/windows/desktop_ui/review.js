(function(root) {
  "use strict";
  const min = 60000;
  const clamp = (n, l, h) => Math.min(h, Math.max(l, n));
  const intersects = (r, s, e) => r && r.start_ms < e && r.end_ms > s && r.end_ms > r.start_ms;
  function buildDay(model, now, label) {
    const { dStart, dEnd, pcTl, phoneTl, sleeps, workouts, mergedSpatial } = model;
    const limit = Math.min(now, dEnd);
    const windows = [];
    const add = (data, s, e, type) => {
      s = Math.max(dStart, Number(s));
      e = Math.min(limit, Number(e));
      if (e > s) windows.push({ data, s, e, type });
    };
    sleeps.forEach(r => add(r, r.bed_ms, r.wake_ms, "sleep"));
    workouts.forEach(r => add(r, r.start_ms, r.end_ms, "sport"));
    for (const r of mergedSpatial) {
      if (r.seg_type !== "gap") add(r, r.start_ms, r.end_ms, r.seg_type === "trip" ? "trip" : "stay");
    }
    // Combine nearby device activity for the narrative only. Durations use the
    // original intervals, including true breaks between sessions.
    const devices = [...pcTl, ...phoneTl].filter(r => intersects(r, dStart, limit)).sort((a,b) => a.start_ms-b.start_ms);
    const groups = [];
    for (const r of devices) {
      const prev = groups.at(-1);
      if (prev && r.start_ms <= prev.e + 20*min) prev.e = Math.max(prev.e, r.end_ms);
      else groups.push({ s:r.start_ms, e:r.end_ms });
    }
    groups.forEach(g => add(g, g.s, g.e, "screen"));
    const boundaries = [...new Set(windows.flatMap(x => [x.s, x.e]))].sort((a,b) => a-b);
    const parts = [];
    for (let i = 1; i < boundaries.length; i++) {
      const s = boundaries[i-1], e = boundaries[i];
      const active = windows.filter(w => w.s < e && w.e > s);
      if (!active.length) continue;
      const body = active.find(w => w.type !== "stay" && w.type !== "screen");
      const stay = active.find(w => w.type === "stay");
      const screen = active.find(w => w.type === "screen");
      // GPS coverage starting or ending partway through a session is not a change of activity.
      const throughStay = screen && stay && (screen.s < stay.s || screen.e > stay.e);
      const key = body || (throughStay ? screen : stay) || screen;
      const previous = parts.at(-1);
      if (previous?.key === key && previous.e === s) previous.e = e;
      else parts.push({s, e, key});
    }
    const events = [];
    for (const p of parts) {
      const {s,e,key} = p;
      const r = key.data;
      const pc = root.KnowMeData.summarizeUsage(pcTl, s, e, label);
      const phone = root.KnowMeData.summarizeUsage(phoneTl, s, e, label);
      const loc = mergedSpatial.find(x => intersects(x,s,e) && x.place_name && x.seg_type !== "gap");
      let type = key.type, title, value = e-s;
      const period = ["凌晨","上午","下午","晚间"][Math.min(3, Math.floor(((s+e)/2-dStart)/(360*min)))];
      if (type === "sleep") {
        title = r.is_nap ? "午睡" : "睡眠";
        if (r.total_min > 0 && s === r.bed_ms && e === r.wake_ms) value = Math.min(value, r.total_min*min);
      } else if (type === "sport") title = r.sport_name || "运动";
      else if (type === "trip") title = "出行";
      else if (type === "stay" && (Math.max(pc.totalMs,phone.totalMs) < (e-s)*0.12 || r.start_ms === s && s > dStart && parts.some(x => x.e === s && x.key.type === "trip"))) {
        title = r.place_name ? `停留在${r.place_name}` : "地点停留";
      } else if (pc.totalMs || phone.totalMs) {
        type = pc.totalMs >= phone.totalMs ? "pc" : "phone";
        value = type === "pc" ? pc.totalMs : phone.totalMs;
        title = `${period} · ${type === "pc" ? "电脑使用" : "手机使用"}`;
      } else continue;
      events.push({s,e,type,title,value,pc,phone,place:loc?.place_name,data:r});
      if (type === "sleep" && e === r.wake_ms && e < dEnd) {
        events.push({type:"wake",s:e,e,title:r.is_nap ? "午睡结束" : "醒来"});
      }
    }
    return events;
  }

  function viewport(start, end, factor, center) {
    const span = end-start;
    if (!(span > 0) || !Number.isFinite(center) || !Number.isFinite(factor)) return [0,24];
    const next = clamp(Math.round(span*60*factor), 15, 1440);
    const left = clamp(Math.round(60*center - (center-start)/span*next), 0, 1440-next);
    return [left/60, (left+next)/60];
  }
  const api = {buildDay, viewport};
  if (typeof module !== "undefined") module.exports = api;
  root.KnowMeReview = api;
})(globalThis);
