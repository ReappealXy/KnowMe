import { useEffect, useState } from "react";
import { Pause, Play } from "lucide-react";
import { saveTextExport } from "../api";
import { Action, Blank, Panel, Readings, Switches, reason, request, useRead } from "./common";
import { clock, duration, spanText, type RemoteDay, type Stay } from "./day";
import { PlaceSummary, isStop } from "./PlaceSummary";
import { MapCanvas } from "./MapCanvas";
import { clamp, type Feature, type Route } from "./mapGeometry";
export { locate } from "./mapGeometry";

const emptyRoute: Feature[] = [];

function Player({ date, features, selected, active }: {
  date:string; features:Feature[]; selected?: Stay; active:boolean;
}) {
  const [playing,setPlaying] = useState(false);
  const [speed,setSpeed] = useState(1);
  const [ts,setTs] = useState(0);
  const first = features[0]?.properties.start_ms ?? 0;
  const last = features[features.length - 1]?.properties.end_ms ?? 0;
  const cursor = clamp(ts,first,last);
  useEffect(() => {
    setTs(0);
    setPlaying(false);
  },[date]);
  useEffect(() => {
    if (!active || !last) setPlaying(false);
  },[active,last]);
  useEffect(() => {
    if (selected != null) { setPlaying(false); setTs(selected.start_ms); }
  },[selected]);
  useEffect(() => {
    if (!playing || !last || !active) return;
    let prev = performance.now();
    const id = window.setInterval(() => {
      const now = performance.now(), delta = (now - prev) * speed / 16000;
      prev = now;
      setTs(t => Math.min(last, Math.max(first,t) + (last-first) * delta));
    }, 40);
    return () => window.clearInterval(id);
  },[playing,speed,first,last,active]);
  useEffect(() => { if (cursor >= last) setPlaying(false); },[cursor,last]);
  return <div style={{display:features.length ? "contents" : "none"}}>
    <MapCanvas active={active} date={date} features={features} ts={cursor} selected={selected} seek={t => {setPlaying(false);setTs(t);}} />
    <div className="km-row">
      <button className="button" onClick={() => {
        if (cursor >= last) setTs(first); setPlaying(!playing);
      }}>{playing ? <Pause size={14}/> : <Play size={14}/>}{playing ? "暂停" : "回放"}</button>
      <b>{clock(cursor)}</b>
      <input type="range" aria-label="回放时间" min={first} max={last} step={1} value={cursor}
        onChange={e => { setPlaying(false); setTs(Number(e.target.value)); }} />
      <button className="panel-link" onClick={() => setSpeed(speed === 4 ? 1 : speed * 2)}>{speed}×</button>
    </div>
    <small>行程按起止时间估算进度，定位空白时段不显示光点。</small>
  </div>;
}

function Stop({ row, date, reload, seek }: {row:Stay; date:string; reload:()=>void; seek:(row:Stay)=>void}) {
  const [editing,setEditing]=useState(false);
  const [name,setName]=useState(row.place_name || "");
  const [fence,setFence]=useState(false);
  const [message,setMessage]=useState("");
  const [saving,setSaving]=useState(false);
  const stop = isStop(row);
  const title = stop ? row.place_name || "停留" : row.seg_type === "gap" ?
    (row.gap_reason === "stationary_power_save" ? "定位空白 · 静止省电" : "定位空白") :
    "出行 · " + ((row.distance_m || 0) / 1000).toFixed(2)+" km";
  return <div className="km-stop">
    <div className="km-row">
      {row.seg_type === "gap" ? <small>{spanText(row)}</small> :
        <button className="panel-link" onClick={() => seek({...row})}>{spanText(row)}</button>}
      <span>{title}</span><small>{duration(row.end_ms-row.start_ms)}</small>
      {stop && <button className="panel-link" onClick={() => {setEditing(true);setName(row.place_name || "");}}>校准</button>}
    </div>
    {row.address && <small>{row.address}</small>}
    {editing && <form onSubmit={async e => {
      e.preventDefault(); if (!name.trim() || saving) return;
      setSaving(true);
      try {
        if (fence) await request("/api/remote/places", {label:name.trim(),category:"custom",
          lat:row.center_lat,lon:row.center_lon,coord_sys:"gcj02",radius_m:90,address:row.address || null});
        else await request("/api/remote/overrides", {start_ms:row.start_ms,end_ms:row.end_ms,custom_name:name.trim()});
        setEditing(false);
        await request("/api/remote/recompute/" + date, {});
        setMessage(""); reload();
      } catch (error) { setMessage(reason(error)); }
      finally { setSaving(false); }
    }} onKeyDown={e => { if (e.key === "Escape") setEditing(false); }}>
      <div className="km-actions">
        {row.candidates?.slice(0, 5).map((place,i) => <button key={i} type="button" className="panel-link"
          onClick={() => setName(place.name)}>{place.name} · {place.distance_m} m</button>)}
      </div>
      <div className="km-row">
        <input className="km-input" value={name} aria-label="地点名" required onChange={e => setName(e.target.value)} />
        <label><input type="checkbox" checked={fence} disabled={row.center_lat == null || row.center_lon == null}
          onChange={e => setFence(e.target.checked)}/> 设为常用地点（90 米）</label>
        <button type="submit" className="button button-primary" disabled={!name.trim() || saving}>保存</button>
        <button className="button" type="button" onClick={() => setEditing(false)}>取消</button>
      </div>
    </form>}
    {message && <p role="alert">{message}</p>}
  </div>;
}

export function Footprints({date,active}: {date:string; active:boolean}) {
  const [mode,setMode]=useState<"matched"|"observed">("matched");
  const [selection,setSelection]=useState<{date:string; row:Stay}>();
  useEffect(() => setSelection(undefined), [date]);
  const seek = (row: Stay) => setSelection({date,row});
  const day = useRead<RemoteDay>("/api/remote/day/"+date,false,!active);
  const rows=day.value?.spatial_segments || [];
  const trips=rows.filter(r => r.seg_type === "trip");
  const path="/api/remote/track/" + date + "?view=" + mode + "&fmt=geojson&coord=";
  const route = useRead<Route>(path+"gcj02",false,!active);
  const reload = () => { day.reload(); route.reload(); };
  const features = route.value?.features ?? emptyRoute;
  const exportTrack = async () => {
    const geo = await request<Route>(path+"wgs84");
    const segments = geo.features.flatMap(({geometry:g}) => g.type === "LineString"
      ? ["<trkseg>"+g.coordinates.map(([lon,lat]) => '<trkpt lat="'+Number(lat)+'" lon="'+Number(lon)+'"/>').join("")+"</trkseg>"] : []);
    if (!segments.length) throw new Error("当天没有可导出的行程");
    await saveTextExport({suggestedName:"KnowMe-"+date+".gpx",filterName:"GPX",extension:"gpx",
      contents:'<?xml version="1.0" encoding="UTF-8"?><gpx version="1.1" creator="KnowMe" xmlns="http://www.topografix.com/GPX/1/1"><trk><name>'+
        date+"</name>"+segments.join("")+"</trk></gpx>"});
  };
  return <>
    {day.error && <div className="km-row warning" role="alert">
      <span>私人服务器暂不可用。{day.error}{day.value && " · 显示上次读取的数据"}</span>
      <button className="button" disabled={day.pending} onClick={reload}>重试</button>
    </div>}
    <Readings values={[
      ["行程距离", (trips.reduce((m,r) => m+(r.distance_m || 0),0)/1000).toFixed(2)+" km"],
      ["出行", trips.length+" 段"],["停留", rows.filter(isStop).length+" 次"]
    ]}/>
    {active && day.value && <PlaceSummary key={date} rows={rows} date={date} select={r => seek({...r})}/>}
    <Panel title="足迹地图" actions={<>
      <Switches options={{matched:"道路纠偏",observed:"原始路线"}} value={mode} onChange={setMode} label="轨迹显示方式" />
      <Action onClick={exportTrack} disabled={!trips.length}>导出 GPX</Action>
    </>}>
      {route.error && <Blank>{route.error}{features.length > 0 && " · 显示上次读取的路线"}
        <button className="button" onClick={route.reload}>重试</button></Blank>}
      {!features.length && !route.error && <Blank>{route.pending ? "正在读取轨迹…" : "当天暂无轨迹"}</Blank>}
      <Player date={date} active={active} features={features}
        selected={selection?.date === date ? selection.row : undefined}/>
    </Panel>
    <Panel key={date} title="行程与停留">
      {rows.length ? rows.map(row => <Stop key={row.start_ms} row={row} date={date} reload={reload} seek={seek} />)
        : <Blank>{day.pending ? "正在读取记录…" : "没有行程或停留记录"}</Blank>}
    </Panel>
  </>;
}
