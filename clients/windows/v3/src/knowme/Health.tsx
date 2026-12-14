import { useState } from "react";
import { Action, Blank, Panel, Readings, Switches, request } from "./common";
import { cleanSleep, clock, duration, hour, minute, spanText, type Point, type RemoteDay } from "./day";
import type { DurationFormat } from "../i18n";

function Curve({ start, hr, stress }: {start: number; hr: Point[]; stress: Point[]}) {
  const [mode, setMode] = useState<"both" | "hr" | "stress">("both");
  const lines: [Point[],string,string,number][] = [];
  if (mode !== "stress" && hr.length) lines.push([hr, "心率", "var(--mix-2)", Math.max(180, ...hr.map(p => p[1]))]);
  if (mode !== "hr" && stress.length) lines.push([stress, "压力", "var(--mix-6)", 100]);
  const x = (t: number) => 40 + (t - start) / (24 * hour) * 880;
  return <Panel title="心率与压力" actions={<Switches options={{both:"叠加",hr:"心率",stress:"压力"}}
    label="体征曲线" value={mode} onChange={setMode} />}>
    {!lines.length ? <Blank>没有对应的采样记录</Blank> : <>
      <svg viewBox="0 0 960 215" className="km-curve" role="img" aria-label="全天心率与压力变化">
        {[0, .25, .5, .75, 1].map(p => <g key={p}>
          <line x1={40} x2={920} y1={184 - p * 164} y2={184 - p * 164} stroke="var(--edge-strong)" strokeDasharray="4 4"/>
          {lines.map(([,name, color, max], i) => <text key={name} x={i ? 941 : 18} y={188 - p * 164} fill={color}>{Math.round(p * max)}</text>)}
        </g>)}
        {[0, 4, 8, 12, 16, 20, 24].map(h => <text key={h} x={x(start + hour * h)} y="206" fill="var(--muted)">{String(h).padStart(2, "0")}:00</text>)}
        {lines.map(([series,name,color,max]) => <g key={name}>
          <path fill="none" stroke={color} strokeWidth={2} strokeLinejoin="round"
            d={series.map(([t,v], i) => (i > 0 && t - series[i-1][0] < hour ? "L" : "M") +
              x(t) + "," + (184 - v / max * 164)).join(" ")}/>
          {series.map(([t,v], i) => <circle key={i} cx={x(t)} cy={184 - v / max * 164} fill={color} r={2.8}>
            <title>{clock(t)} · {name} {v}</title>
          </circle>)}
        </g>)}
      </svg>
      <div className="km-actions">{lines.map(([,name,color]) => <span key={name}><i className="km-dot" style={{background:color}}/>
        {name === "心率" ? "心率（次/分）" : "压力"}</span>)}</div>
    </>}
  </Panel>;
}

export function Health({ remote, date, reload, format }: {
  remote?: RemoteDay; date: string; reload: () => void; format: DurationFormat;
}) {
  const stats = remote?.health_summary || {};
  const sleep = cleanSleep(remote?.sleep ?? []);
  const total = (field: "total_min" | "light_min" | "deep_min" | "rem_min") => sleep.reduce((m, s) => m + (s[field] || 0), 0);
  const mins = total("total_min");
  const stages: [string, number, string][] = [
    ["深睡", total("deep_min"), "var(--mix-4)"],
    ["浅睡", total("light_min"), "var(--mix-1)"],
    ["快速眼动", total("rem_min"), "var(--mix-6)"]
  ];
  const staged = stages.reduce((v, stage) => v + stage[1], 0);
  if (staged < mins) stages.push(["未分期", mins - staged, "var(--mix-7)"]);
  const display = (n?: number | null, unit = "") => n == null ? "—" : n.toLocaleString("zh-CN") + unit;
  const summary = [
    ["步数", display(stats.steps," 步")], ["活动热量", display(stats.active_kcal, " kcal")],
    ["中高强度锻炼",display(stats.intensity_min, " 分钟")], ["有效站立",display(stats.valid_stand_hours, " 小时")],
    ["平均心率",display(stats.hr_avg, " 次/分"), display(stats.hr_min) + " ~ " + display(stats.hr_max)],
    ["静息心率", display(stats.resting_hr, " 次/分")],
    ["最近血氧", display(stats.spo2_latest,"%"), "平均 " + display(stats.spo2_avg,"%")],
    ["平均压力", display(stats.stress_avg), "最高 " + display(stats.stress_max)],
    ["最近体重", display(stats.weight_kg, " kg")],
    ["耳机听音", stats.headset_min == null ? "—" : duration(stats.headset_min * minute, format)],
    ["7 日元气值", display(stats.vitality_7d)]
  ];
  return <>
    <Readings values={[
      ["睡眠", mins ? duration(mins * minute,format) : "—"],
      ["步数", display(stats.steps)], ["活动热量",display(stats.active_kcal, " kcal")],
      ["最近心率", display(stats.hr_latest, " 次/分")]
    ]} />
    <Panel title="睡眠分期" actions={<Action onClick={async () => {
      await request("/api/remote/mihealth/sync?days=7", {}); reload();
    }} done="已同步近七天数据">同步小米健康</Action>}>
      {!mins ? <Blank>暂无睡眠记录。可在设置中绑定小米运动健康。</Blank> : <>
        <div className="km-spectrum">{stages.map(([name,m,color]) => m > 0 &&
          <div key={name} style={{width: 100 * m / mins + "%",background:color}} title={name + " · " + m + "分钟"} />)}</div>
        <div className="km-row">{stages.map(([name,m,color]) => <span key={name}>
          <i className="km-dot" style={{background:color}} />{name} · {m} 分钟</span>)}</div>
        {sleep.map(s => <div className="km-row" key={s.bed_ms}><span>{s.is_nap ? "小憩" : "睡眠"}</span>
          <span>{clock(s.bed_ms)} – {clock(s.wake_ms)}</span><b>{duration(s.total_min * minute)}</b></div>)}
      </>}
    </Panel>
    <Curve start={new Date(date + "T00:00:00").getTime()} hr={stats.hr_series || []} stress={stats.stress_series || []} />
    <Panel title="运动记录">
      {remote?.workouts?.length ? remote.workouts.map(w => <div key={w.start_ms} className="km-row">
        <span>{w.sport_name} · {spanText(w)}</span>
        <small>{display(w.calories_kcal," kcal")}{w.distance_m ? " · " + (w.distance_m / 1000).toFixed(2) + " km" : ""}
          {w.avg_hr ? " · 平均心率 " + w.avg_hr : ""}</small><b>{duration(w.end_ms - w.start_ms,format)}</b>
      </div>) : <Blank>当日暂无专项运动</Blank>}
    </Panel>
    <Panel title="健康指标"><div className="km-matrix">
      {summary.map(([name, value, note]) => <div key={name}><small>{name}</small><strong>{value}</strong><small>{note}</small></div>)}
    </div></Panel>
  </>;
}
