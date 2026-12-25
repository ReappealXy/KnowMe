import { useEffect, useLayoutEffect, useMemo, useRef, useState } from "react";
import { Minus, Plus } from "lucide-react";
import { spanText, type Point, type Stay } from "./day";
import { fit, locate, pan, screen, zoomAt, type View, type Feature } from "./mapGeometry";
import { MapLayer, remember, remembered } from "./MapLayer";

type Drag = { id:number; x:number; y:number; view:View; moved:boolean; time?:number };

function routeLayer(features:Feature[], view:View) {
  const paths = [], markers = [];
  const used: {x:number; y:number; width:number; name:string; anchor:Point}[] = [];
  for (const [i,{geometry:g,properties:props}] of features.entries()) {
    if (g.type === "LineString") {
      const points = g.coordinates.map(c => screen(view,c).join(",")).join(" ");
      paths.push(<g key={i} fill="none" strokeLinejoin="round" strokeLinecap="round" pointerEvents="none">
        <polyline points={points} stroke="white" strokeWidth={8} opacity=".8"/>
        <polyline points={points} strokeWidth={5} stroke={props.road_matched ? "#2563eb" : "#009c83"}/>
      </g>);
      continue;
    }
    const [x,y]=screen(view,g.coordinates);
    if (x < -10 || x > 970 || y < -10 || y > 490) continue;
    const full = props.place_name || "停留";
    const name = full.length > 24 ? full.slice(0,23)+"…" : full;
    const width = name.length*16 + 18;
    const left = Math.max(4,Math.min(x-width/2,956-width));
    const duplicate = used.some(b => b.name===full && Math.hypot(b.anchor[0]-x,b.anchor[1]-y)<80);
    const top = duplicate ? undefined : [y-44,y+16,y-76,y+48].find(t => t >= 4 && t < 448 &&
      !used.some(b => left < b.x+b.width+4 && left+width+4 > b.x && Math.abs(t-b.y)<30));
    if (top != null) used.push({x:left,y:top,width,name:full,anchor:[x,y]});
    markers.push(<g key={i} data-time={props.start_ms} transform={"translate("+x+","+y+")"}>
      <title>{full} · {spanText(props)}</title>
      <circle r={9} fill="#175dba" stroke="white" strokeWidth={3}/>
      {top != null && <g transform={"translate("+(left-x)+","+(top-y)+")"}>
        <rect width={width} height={26} rx={7} fill="var(--glass-solid)" stroke="var(--rule)" />
        <text x={width/2} y={18} textAnchor="middle" fill="var(--ink)" fontSize={16}>{name}</text>
      </g>}
    </g>);
  }
  return <>{paths}{markers}</>;
}

type CanvasProps = {
  features:Feature[];ts:number;seek:(t:number)=>void;selected?:Stay;active:boolean;
};

// Retain the last camera while waiting, including across days without any points.
// A new date fits its first valid route. Switching route modes preserves manual zoom.
export function MapCanvas({date,...props}: CanvasProps & {date:string}) {
  const [initial, setInitial] = useState<{date:string; view:View}>();
  if (props.features.length && initial?.date !== date) {
    setInitial({date,view:fit(props.features)});
  }
  return initial ? <Canvas {...props} initialView={initial.view}/> : null;
}

function Canvas({features,ts,seek,selected,initialView,active}: CanvasProps & {initialView:View}) {
  const [view,setView] = useState<View>(initialView);
  useLayoutEffect(() => setView(initialView), [initialView]);
  const [enabled,setEnabled] = useState(remembered);
  const svg = useRef<SVGSVGElement>(null);
  const drag = useRef<Drag>();
  const focused = useRef<Stay>();
  useEffect(() => {
    if (!selected || !features.length || !active || focused.current === selected) return;
    focused.current = selected;
    const center:Point | undefined = selected.center_lon != null && selected.center_lat != null ?
      [selected.center_lon,selected.center_lat] : locate(features,selected.start_ms);
    if (center && selected.seg_type !== "gap") setView({center,zoom:17});
    svg.current?.scrollIntoView?.({block:"center"});
  },[selected,features,active]);
  useEffect(() => {
    const node = svg.current!;
    const wheel = (e:WheelEvent) => {
      e.preventDefault();
      if (drag.current || !e.deltaY) return;
      const box = node.getBoundingClientRect();
      const factor = 960 / Math.max(1,box.width);
      setView(v => zoomAt(v, -Math.sign(e.deltaY), (e.clientX-box.left)*factor, (e.clientY-box.top)*factor));
    };
    node.addEventListener("wheel",wheel,{passive:false});
    return () => node.removeEventListener("wheel",wheel);
  },[]);
  const current = locate(features,ts);
  const p = current && screen(view,current);
  const layer = useMemo(() => routeLayer(features,view),[features,view]);

  return <>
    <div className="km-row">
      <div className="km-actions">
        <button className="panel-link" aria-label="缩小地图" disabled={view.zoom===3}
          onClick={() => setView(v=>zoomAt(v,-1))}><Minus size={15}/></button>
        <button className="panel-link" aria-label="放大地图" disabled={view.zoom===20}
          onClick={() => setView(v=>zoomAt(v,1))}><Plus size={15}/></button>
        <button className="panel-link" onClick={() => setView(fit(features))}>完整路线</button>
      </div>
      <small>{enabled ? "滚轮缩放 · 按住拖动 · 点击地点定位时间" : "启用后自动加载，高德会收到视野中心和缩放级别"}</small>
      <button className="panel-link" onClick={() => {remember(!enabled);setEnabled(!enabled);}}>
        {enabled ? "关闭高德底图" : "启用高德底图"}</button>
    </div>
    <div className="km-map-box">
      {enabled && <MapLayer view={view} active={active && features.length > 0}/>}
      <svg ref={svg} className="km-map" viewBox="0 0 960 480" aria-label="足迹路线图" role="img"
        onPointerDown={e => {
          if (e.button !== 0 || drag.current) return;
          const time = (e.target as Element).closest("[data-time]")?.getAttribute("data-time");
          e.currentTarget.setPointerCapture(e.pointerId);
          drag.current = {id:e.pointerId,x:e.clientX,y:e.clientY,view,moved:false,time:time ? Number(time) : undefined};
        }}
        onPointerMove={e => {
          const d = drag.current;
          if (!d || d.id !== e.pointerId) return;
          const dx = e.clientX-d.x, dy = e.clientY-d.y;
          if (!d.moved && Math.hypot(dx,dy) < 3) return;
          d.moved = true;
          const k = 960 / Math.max(1,e.currentTarget.getBoundingClientRect().width);
          setView(pan(d.view,dx*k,dy*k));
        }}
        onPointerUp={e => {
          const d = drag.current;
          if (!d || d.id !== e.pointerId) return;
          if (!d.moved && d.time != null) seek(d.time);
          drag.current = undefined;
        }}
        onLostPointerCapture={e => {if (drag.current?.id === e.pointerId) drag.current=undefined;}}>
        {layer}
        {p && <circle cx={p[0]} cy={p[1]} r={9} fill="var(--signal)" stroke="#fff" strokeWidth={3} pointerEvents="none"/>}
      </svg>
    </div>
  </>;
}
