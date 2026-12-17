import { MapPin } from "lucide-react";
import { Blank, Panel, useRead } from "./common";
import { clock, duration, spanText, union, type Stay } from "./day";

type Place = { id: number; category: string };
export const isStop = (r: Stay) => r.seg_type === "stay" || r.seg_type === "brief_stop";

export function summarizeStops(rows: Stay[], date: string, places: Place[] = []) {
  const start = new Date(date + "T00:00:00").getTime();
  const end = new Date(date + "T24:00:00").getTime();
  const noon = new Date(date + "T12:00:00").getTime();
  const afternoon = new Date(date + "T14:00:00").getTime();
  const groups = new Map<string,Stay[]>();
  const gaps: Stay[] = [];
  for (const r of rows) {
    const row = {...r, start_ms:Math.max(start,r.start_ms), end_ms:Math.min(end,r.end_ms)};
    if (!(row.end_ms > row.start_ms)) continue;
    if (r.seg_type === "gap") gaps.push(row);
    if (!isStop(r)) continue;
    // A saved place has a stable identity even if its address changes.
    const key = r.place_id != null ? "id:" + r.place_id :
      JSON.stringify([r.place_name, r.address, r.place_name || r.address ? null : r.start_ms]);
    if (!groups.has(key)) groups.set(key,[]);
    groups.get(key)!.push(row);
  }
  const stops = Array.from(groups, ([key, visits]) => {
    visits.sort((a,b) => a.start_ms-b.start_ms);
    const first = visits[0];
    const total = union(visits);
    const work = places.some(p => p.id === first.place_id && p.category === "work");
    const lunch = work ? union(visits,noon,afternoon) : 0;
    // Only describe gaps bounded by consecutive visits, never a gap after a trip.
    const between = work ? gaps.filter(g => visits.some((v,i) => v.end_ms === g.start_ms &&
      visits[i+1]?.start_ms === g.end_ms)) : [];
    const unknown = union(between);
    const departure = Math.max(...visits.map(r => r.end_ms));
    const openEnd = gaps.some(g => g.start_ms === departure);
    return { key, name:first.place_name || first.address || "未命名地点",
      visits, total, work, lunch, working:total-lunch,
      arrival:first.start_ms, departure, openEnd, unknown };
  }).sort((a,b) => b.total-a.total);
  return { stops, gap:union(gaps), saving:union(gaps.filter(r=>r.gap_reason === "stationary_power_save")) };
}

export function PlaceSummary({rows, date, select}: {rows:Stay[];date:string;select:(r:Stay)=>void}) {
  const places = useRead<{places:Place[]}>(rows.some(r=>r.place_id != null) ? "/api/remote/places" : undefined);
  const {stops,gap,saving} = summarizeStops(rows,date,places.value?.places);
  return <Panel title="地点停留" actions={<small>{stops.length} 个地点 · 按累计时长排序</small>}>
    {stops.length === 0 && <Blank>当天暂无停留记录</Blank>}
    {stops.map(s => <details className="km-fold km-place" key={s.key}>
      <summary>
        <span>{s.name}
          {s.work && <small>在公司 {duration(s.total)}　·　午休重叠 {duration(s.lunch)}　·　估算工时 {duration(s.working)}</small>}
        </span>
        <small>{s.visits.length} 段　首次到达 {clock(s.arrival)}　{s.openEnd ? "末次记录" : "最后离开"} {clock(s.departure)}</small>
        <b>{duration(s.total)}</b>
      </summary>
      <div>
        {s.work && <small>估算工时只扣除在公司期间与 12:00–14:00 重叠的时间。</small>}
        {s.unknown > 0 && <small>各段公司停留之间有 {duration(s.unknown)} 定位空白，已单独排除。</small>}
        {s.visits.map((v,i) => <div key={i} className="km-row">
          <button className="panel-link" onClick={() => select(v)} aria-label={"定位 "+s.name+" "+spanText(v)}>
            <MapPin size={14}/>{spanText(v)}
          </button>
          {v.address && <small>{v.address}</small>}
          <b>{duration(v.end_ms-v.start_ms)}</b>
        </div>)}
      </div>
    </details>)}
    {gap > 0 && <small className="km-missing">定位空白 {duration(gap)}{saving > 0 && "（其中静止省电 "+duration(saving)+"）"}。
      空白不计入停留和工时，到离时间以记录起止为准。</small>}
    {places.error && <small>常用地点暂不可用，无法识别公司。<button className="panel-link" onClick={places.reload}>重试</button></small>}
  </Panel>;
}
