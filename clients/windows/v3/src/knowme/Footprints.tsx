import { useEffect, useMemo, useState } from "react";
import { Minus, Pause, Play, Plus } from "lucide-react";
import { saveTextExport } from "../api";
import { Action, Blank, Panel, Readings, Switches, reason, request, useRead } from "./common";
import { clock, duration, spanText, type Point, type RemoteDay, type Span, type Stay } from "./day";

type Feature = {
  geometry: {type:"LineString";coordinates:Point[]} | {type:"Point";coordinates:Point};
  properties: Span & {place_name?:string; road_matched?:boolean};
};
type Route = {features:Feature[]};
type View = {center:Point; zoom:number};
const clamp = (x:number, min:number, max:number) => Math.max(min,Math.min(x,max));
const rad = Math.PI / 180;

function project([lon,lat]:Point):Point {
  return [(lon + 180) / 360, .5 - Math.asinh(Math.tan(clamp(lat,-85,85) * rad)) / (2 * Math.PI)];
}
function inverse([x,y]:Point):Point {
  return [clamp(x * 360 - 180,-180,180), clamp(Math.atan(Math.sinh((1 - 2*y) * Math.PI)) / rad,-85,85)];
}
function fit(features:Feature[]):View {
  let x0=1,x1=0,y0=1,y1=0;
  for (const {geometry:g} of features) {
    for (const point of g.type === "Point" ? [g.coordinates] : g.coordinates) {
      const [x,y]=project(point);
      x0=Math.min(x,x0); x1=Math.max(x,x1); y0=Math.min(y,y0); y1=Math.max(y,y1);
    }
  }
  const pixels=Math.min(840 / (x1-x0), 370 / (y1-y0));
  return {center:inverse([(x0+x1)/2,(y0+y1)/2]), zoom:clamp(Math.floor(Math.log2(pixels / 256)),1,17)};
}

// Each trip has only a start and finish timestamp. Interpolate within that trip,
// never across an unobserved gap, and hold still throughout a stay.
export function locate(features:Feature[], ts:number): Point | undefined {
  const f = features.find(row => ts >= row.properties.start_ms && ts <= row.properties.end_ms);
  if (!f) return;
  if (f.geometry.type === "Point") return f.geometry.coordinates;
  const path = f.geometry.coordinates;
  if (path.length <= 1) return path[0];
  const pos = (ts - f.properties.start_ms) / Math.max(1,f.properties.end_ms - f.properties.start_ms) * (path.length - 1);
  const i = Math.min(path.length-2,Math.floor(pos));
  return [path[i][0]+(path[i+1][0]-path[i][0])*(pos-i),path[i][1]+(path[i+1][1]-path[i][1])*(pos-i)];
}

function MapCanvas({ features, ts, seek }: {features:Feature[]; ts:number; seek:(t:number)=>void}) {
  const [view, setView] = useState<View>(() => fit(features));
  const [drag, setDrag] = useState<Point>();
  const [enabled, setEnabled] = useState(false);
  const [image, setImage] = useState("");
  const [note, setNote] = useState("");
  const scale = 256 * 2 ** view.zoom;
  const [cx, cy] = project(view.center);
  const xy = (p:Point):Point => {
    const [x,y] = project(p);
    return [480+(x-cx)*scale,240+(y-cy)*scale];
  };
  useEffect(() => {
    setImage(""); setNote("");
    if (!enabled) return;
    let live = true;
    const timer = window.setTimeout(async () => {
      setNote("正在加载高德底图…");
      try {
        const data = await request<{image:string}>("/api/remote/map/background?lon=" + view.center[0].toFixed(6) +
          "&lat=" + view.center[1].toFixed(6) + "&zoom=" + view.zoom);
        if (!/^data:image\/(png|jpeg);base64,/.test(data.image)) throw new Error();
        if (live) {setImage(data.image); setNote("");}
      } catch {
        if (live) setNote("高德底图不可用。请检查服务器版本和高德 Web 服务密钥。");
      }
    }, 300);
    return () => { live=false; window.clearTimeout(timer); };
  }, [enabled, view]);
  const current = locate(features, ts);
  const p = current && xy(current);
  const layer = useMemo(() => features.map(({geometry:g,properties:props},i) => {
    if (g.type === "LineString") return <polyline key={i} fill="none" strokeWidth={5}
      points={g.coordinates.map(c=>xy(c).join(",")).join(" ")} strokeLinejoin="round" strokeLinecap="round"
      stroke={props.road_matched ? "#2563eb" : "#009c83"}/>;
    const [x,y]=xy(g.coordinates);
    return <g key={i} transform={"translate("+x+","+y+")"} onClick={() => seek(props.start_ms)}>
      <title>{props.place_name} · {spanText(props)}</title>
      <circle r={10} fill="#175dba" stroke="white" strokeWidth={3}/>
      <text y="-17" textAnchor="middle" stroke="var(--glass-solid)" strokeWidth={4}
        paintOrder="stroke" fill="var(--ink)" fontSize={16}>{props.place_name || "停留"}</text>
    </g>;
  }),[view, features, seek]);
  return <>
    <div className="km-row">
      <div className="km-actions">
        <button className="panel-link" aria-label="缩小地图" disabled={view.zoom === 1}
          onClick={() => setView({...view,zoom:view.zoom-1})}><Minus size={15}/></button>
        <button className="panel-link" aria-label="放大地图" disabled={view.zoom === 17}
          onClick={() => setView({...view,zoom:view.zoom+1})}><Plus size={15}/></button>
        <button className="panel-link" onClick={() => setView(fit(features))}>完整路线</button>
      </div>
      <small>{note || (enabled ? "底图 · 高德地图" : "启用后高德将收到地图中心坐标和缩放级别")}</small>
      <button className="panel-link" onClick={() => setEnabled(!enabled)}>{enabled?"关闭高德底图":"启用高德底图"}</button>
    </div>
    <svg className="km-map" viewBox="0 0 960 480" aria-label="足迹路线图" role="img"
      onPointerDown={e => { setDrag([e.clientX,e.clientY]); }}
      onPointerUp={e => {
        if (!drag) return;
        const dx = e.clientX - drag[0], dy = e.clientY - drag[1];
        const factor = 960 / Math.max(1,e.currentTarget.getBoundingClientRect().width) / scale;
        setDrag(undefined);
        if (Math.hypot(dx,dy) > 4) setView({...view, center: inverse([cx - dx*factor,cy - dy*factor])});
      }} onPointerLeave={() => setDrag(undefined)}>
      {image && <image href={image} width="960" height="480"/>}
      {layer}
      {p && <circle cx={p[0]} cy={p[1]} r={9} fill="var(--signal)" stroke="#fff" strokeWidth={3} pointerEvents="none"/>}
    </svg>
  </>;
}

function Player({ path, selected }: {path:string; selected?: number}) {
  const route = useRead<Route>(path);
  const features = route.value?.features ?? [];
  const [playing,setPlaying] = useState(false);
  const [speed,setSpeed] = useState(1);
  const [ts,setTs] = useState(0);
  const first = features[0]?.properties.start_ms ?? 0;
  const last = features[features.length - 1]?.properties.end_ms ?? 0;
  const cursor = clamp(ts,first,last);
  useEffect(() => {
    if (selected != null) { setPlaying(false); setTs(selected); }
  },[selected]);
  useEffect(() => {
    if (!playing || !last) return;
    let prev = performance.now();
    const id = window.setInterval(() => {
      const now = performance.now(), delta = (now - prev) * speed / 16000;
      prev = now;
      setTs(t => Math.min(last, Math.max(first,t) + (last-first) * delta));
    }, 40);
    return () => window.clearInterval(id);
  },[playing,speed,first,last]);
  useEffect(() => { if (cursor >= last) setPlaying(false); },[cursor,last]);
  if (route.error) return <Blank>{route.error}<button className="button" onClick={route.reload}>重试</button></Blank>;
  if (!features.length) return <Blank>{route.pending ? "正在读取轨迹…" : "当天暂无轨迹"}</Blank>;
  return <>
    <MapCanvas features={features} ts={cursor} seek={setTs} />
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
  </>;
}

function Stop({ row, date, reload, seek }: {row:Stay; date:string; reload:()=>void; seek:(t:number)=>void}) {
  const [editing,setEditing]=useState(false);
  const [name,setName]=useState(row.place_name || "");
  const [fence,setFence]=useState(false);
  const [message,setMessage]=useState("");
  const [saving,setSaving]=useState(false);
  const stop = row.seg_type === "stay" || row.seg_type === "brief_stop";
  const title = stop ? row.place_name || "停留" : row.seg_type === "gap" ? "定位空白" :
    "出行 · " + ((row.distance_m || 0) / 1000).toFixed(2)+" km";
  return <div className="km-stop">
    <div className="km-row">
      <button className="panel-link" onClick={() => seek(row.start_ms)}>{spanText(row)}</button>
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

export function Footprints({remote,date,reload}: {remote?:RemoteDay;date:string;reload:()=>void}) {
  const [mode,setMode]=useState<"matched"|"observed">("matched");
  const [selected,seek]=useState<number>();
  const rows=remote?.spatial_segments || [];
  const trips=rows.filter(r => r.seg_type === "trip");
  const path="/api/remote/track/" + date + "?view=" + mode + "&fmt=geojson&coord=";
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
    <Readings values={[
      ["行程距离", (trips.reduce((m,r) => m+(r.distance_m || 0),0)/1000).toFixed(2)+" km"],
      ["出行", trips.length+" 段"],["停留", rows.filter(s => s.seg_type==="stay" || s.seg_type==="brief_stop").length+" 次"]
    ]}/>
    <Panel title="足迹地图" actions={<>
      <Switches options={{matched:"道路纠偏",observed:"原始路线"}} value={mode} onChange={setMode} label="轨迹显示方式" />
      <Action onClick={exportTrack} disabled={!trips.length}>导出 GPX</Action>
    </>}>
      {remote ? <Player key={mode+JSON.stringify(rows.map(r=>r.place_name))} path={path+"gcj02"} selected={selected} /> :
        <Blank>连接私人服务器后可查看手机轨迹</Blank>}
    </Panel>
    <Panel title="行程与停留">
      {rows.length ? rows.map(row => <Stop key={row.start_ms} row={row} date={date} reload={reload} seek={seek} />)
        : <Blank>没有行程或停留记录</Blank>}
    </Panel>
  </>;
}
