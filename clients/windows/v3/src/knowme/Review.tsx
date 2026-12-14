import { useMemo, useState } from "react";
import { ArrowUpRight, Minus, Plus } from "lucide-react";
import type { DurationFormat } from "../i18n";
import { Blank, Fold, Panel, Readings, Switches } from "./common";
import {
  category, clock, consecutive, duration, groupUsage, label, makeModel, minute, review, spanText, times,
  union, type Annotation, type LifeSection, type LocalDay, type RemoteDay, type Span, type Usage
} from "./day";

type Bounds = [number, number];
type TrackItem = Span & { name: string };
type Props = { date: string; local?: LocalDay; remote?: RemoteDay; format: DurationFormat; go?: (page: LifeSection) => void };

function Summary({ rows, name, span }: { rows: Usage[]; name: string; span: Bounds }) {
  const stats = times.summarizeUsage(rows, ...span, label);
  if (!stats.totalMs) return null;
  return <div className="km-usage"><b>{name} · {duration(stats.totalMs)}</b>
    {stats.topApps.map(([app, ms]) => <span key={app}>{app} <b>{duration(ms)}</b></span>)}</div>;
}

function noteLabel(row: Annotation) {
  return category[row.kind] + " · " + label(row);
}

function Ruler({ bounds, select, lanes }: {
  bounds: Bounds; select: (span: Bounds) => void; lanes: [string, TrackItem[], string][];
}) {
  const [left, right] = bounds;
  const width = right - left;
  const pct = (ms: number) => 100 * ms / width + "%";
  const [drag, setDrag] = useState<Bounds>();
  const at = (e: React.PointerEvent) => {
    const rect = e.currentTarget.getBoundingClientRect();
    return left + Math.min(1, Math.max(0, (e.clientX - rect.left) / rect.width)) * width;
  };
  return <div className="km-ruler">
    <div><small>时间</small>{lanes.map(([name]) => <b key={name}>{name}</b>)}</div>
    <div className="km-selectable" onPointerDown={e => {
      if (e.button !== 0) return;
      e.currentTarget.setPointerCapture(e.pointerId);
      setDrag([at(e), at(e)]);
    }} onPointerMove={e => { if (drag) setDrag([drag[0], at(e)]); }}
      onPointerCancel={() => setDrag(undefined)}
      onPointerUp={e => {
        if (!drag) return;
        const pos = at(e);
        if (Math.abs(pos - drag[0]) > width * .006) {
          select([Math.min(drag[0], pos), Math.max(drag[0], pos)]);
        } else {
          const hit = document.elementFromPoint(e.clientX, e.clientY)?.closest("button");
          if (hit?.dataset.begin) select([Number(hit.dataset.begin), Number(hit.dataset.finish)]);
        }
        setDrag(undefined);
      }}>
      <div className="km-row">{Array.from({ length: 7 }, (_, i) =>
        <small key={i}>{clock(left + i * width / 6)}</small>)}</div>
      {lanes.map(([name, rows, color]) => <div key={name}>
        {rows.filter(row => row.start_ms < right && row.end_ms > left).map((row, i) => {
          const s = Math.max(left, row.start_ms), e = Math.min(right, row.end_ms);
          const title = spanText(row) + " · " + row.name + " · " + duration(row.end_ms - row.start_ms);
          return <button key={i} aria-label={title} title={title} data-begin={s} data-finish={e}
            onClick={event => { if (!event.detail) select([s, e]); }}
            style={{ left: pct(s - left), width: pct(e - s), background: color }}>
            {e - s > .095 * width ? row.name : null}
          </button>;
        })}
      </div>)}
      {drag && <i style={{ left: pct(Math.min(...drag) - left), width: pct(Math.abs(drag[1] - drag[0])) }} />}
    </div>
  </div>;
}

export function Review({ date, local, remote, format, go }: Props) {
  const model = useMemo(() => makeModel(date, local, remote), [date, local, remote]);
  const { dStart, dEnd, pcTl, phoneTl, sleeps, mergedSpatial, workouts } = model;
  const [mode, setMode] = useState<"story" | "tracks">("story");
  const [selection, setSelection] = useState<Bounds>();
  const [bounds, setBounds] = useState<Bounds>([dStart, dEnd]);
  const events = useMemo(() => review.buildDay(model, Date.now(), label).reverse(), [model]);
  const annotations = local?.annotations ?? [];
  const lanes = useMemo<[string, TrackItem[], string][]>(() => [
    ["睡眠", sleeps.map(s => ({ start_ms: s.bed_ms, end_ms: s.wake_ms, name: s.is_nap ? "午睡" : "睡眠" })), "var(--mix-4)"],
    ["足迹", mergedSpatial.filter(s => s.seg_type !== "gap").map(s => ({...s, name: s.place_name || (s.seg_type === "trip" ? "出行" : "停留")})), "var(--mix-3)"],
    ["电脑", consecutive(pcTl, label).map(s => ({ ...s, name: label(s, true) })), "var(--mix-1)"],
    ["手机", consecutive(phoneTl, label).map(s => ({ ...s, name: label(s) })), "var(--mix-6)"],
    ...(workouts.length ? [["运动", workouts.map(s => ({ ...s, name: s.sport_name })), "var(--mix-2)"] as [string, TrackItem[], string]] : []),
    ...(annotations.length ? [["识别", annotations.map(s => ({ ...s, name: noteLabel(s) })), "var(--mix-5)"] as [string, TrackItem[], string]] : [])
  ], [model, local]);
  const zoom = (factor: number) => {
    const middle = selection || bounds;
    const w = Math.max(15 * minute, Math.min(dEnd - dStart, factor * (bounds[1] - bounds[0])));
    const s = Math.min(dEnd - w, Math.max(dStart, (middle[0] + middle[1] - w) / 2));
    setBounds([s, s + w]);
  };
  const span = selection || bounds;
  const total = union([...pcTl, ...phoneTl], ...span);
  const show = (ms: number) => duration(ms, format);
  const pc = groupUsage(pcTl, item => label({...item, url_domain: undefined}));
  return <>
    <Readings values={[
      [remote ? "屏幕合计" : "已知屏幕时间", show(union([...pcTl, ...phoneTl], dStart, dEnd)), "同时使用只算一次"],
      ["电脑前台", show(union(pcTl, dStart, dEnd)), "含本机历史与同步记录"],
      ["手机使用", remote ? show(union(phoneTl, dStart, dEnd)) : "—"],
      ["睡眠", sleeps.length ? show(sleeps.reduce((v, s) => v + s.total_min * minute, 0)) : "—"]
    ]} />
    <Panel title={mode === "story" ? "生活回顾" : "多轨时间轴"} actions={<>
      <Switches options={{ story: "按时段", tracks: "多轨" }} value={mode} onChange={setMode} label="回顾方式" />
      {go && <button className="panel-link" onClick={() => go("journal")}>写日记 <ArrowUpRight size={14}/></button>}
    </>}>
      {mode === "story" ? (events.length ? events.map(event => {
        const jump = ({stay:"map",trip:"map",wake:"health",sport:"health",sleep:"health",phone:"mobile",pc:"websites"} as const)[event.type];
        return <Fold name={event.title} key={event.s + event.type}
          detail={event.s === event.e ? clock(event.s) : clock(event.s) + " – " + clock(event.e)}
          value={event.value ? duration(event.value) : ""}>
          {event.place && <p>{event.place}</p>}
          <Summary rows={pcTl} name="电脑" span={[event.s, event.e]} />
          <Summary rows={phoneTl} name="手机" span={[event.s, event.e]} />
          <div className="km-actions">
            {event.e > event.s && <button className="panel-link" onClick={() => {
              setSelection([event.s, event.e]); setBounds([dStart, dEnd]); setMode("tracks");
            }}>查看这一段</button>}
            {go && <button className="panel-link" onClick={() => go(jump)}>
              {{map:"查看足迹",health:"查看健康",mobile:"手机详情",websites:"网页详情"}[jump]}
            </button>}
          </div>
        </Fold>;
      }) : <Blank>这天还没有生活记录</Blank>) : <>
        <div className="km-row"><small>点击色块或拖选时间，按 Esc 取消选择</small>
          <div className="km-actions">
            <button className="panel-link" aria-label="缩小" onClick={() => zoom(2)}><Minus size={14}/></button>
            <button className="panel-link" aria-label="放大" onClick={() => zoom(.5)}><Plus size={14}/></button>
            <button className="panel-link" onClick={() => { setSelection(undefined); setBounds([dStart, dEnd]); }}>全天</button>
          </div>
        </div>
        <div tabIndex={-1} onKeyDown={e => { if (e.key === "Escape") setSelection(undefined); }}
          onPointerDown={e => e.currentTarget.focus({ preventScroll: true })}>
          <Ruler bounds={bounds} select={setSelection} lanes={lanes} />
        </div>
        <div className="km-row"><b>{clock(span[0])} – {clock(span[1])} · 屏幕合计 {duration(total)}</b>
          {selection && <button className="panel-link" onClick={() => setSelection(undefined)}>取消选择</button>}</div>
        <Summary rows={pcTl} span={span} name="电脑" /><Summary rows={phoneTl} span={span} name="手机" />
        {lanes.filter(([name]) => !["电脑", "手机"].includes(name)).map(([name, items]) =>
          <Summary key={name} name={name} rows={items.map(i => ({...i, app_name:i.name}))} span={span}/>)}
      </>}
    </Panel>
    <Panel title="电脑前台明细" actions={<small>含旧版使用记录 · {pc.length} 款软件</small>}>
      {pc.length ? pc.map(row => <Fold key={row.name} name={row.name} value={duration(row.total)}>
        {groupUsage(row.spans, r => r.win_title || r.url_domain || row.name).map(win =>
          <div key={win.name} className="km-row"><span>{win.name}</span><b>{duration(win.total)}</b></div>)}
      </Fold>) : <Blank>没有电脑使用记录</Blank>}
    </Panel>
    <Panel title="影音、阅读与手柄" actions={<small>单独标记，与前台时间有重叠</small>}>
      {annotations.length ? groupUsage(annotations, u => noteLabel(u as Annotation)).map(row =>
        <Fold key={row.name} name={row.name} value={duration(row.total)}>
          {consecutive(row.spans, () => row.name).map(s => <div key={s.start_ms} className="km-row">
            <span>{spanText(s)}</span><b>{duration(s.end_ms - s.start_ms)}</b>
          </div>)}
        </Fold>) : <Blank>这天没有识别到相关活动</Blank>}
    </Panel>
  </>;
}
