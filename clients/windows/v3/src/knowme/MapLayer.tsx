import { useEffect, useRef, useState } from "react";
import { request } from "./common";
import { screen, type View } from "./mapGeometry";

const preference = "knowme.footprints.amap";
export function remembered() {
  try { return localStorage.getItem(preference) === "on"; }
  catch { return false; }
}
export function remember(enabled: boolean) {
  try {
    if (enabled) localStorage.setItem(preference,"on");
    else localStorage.removeItem(preference);
  } catch { /* Storage may be disabled. The switch still works for this view. */ }
}

function StaticLayer({ view, active }: {view: View; active:boolean}) {
  const [image,setImage] = useState<{data:string; view:View}>();
  const [error,setError] = useState(false);
  useEffect(() => {
    let live = true;
    const zoom = Math.min(17,view.zoom);
    if (!active || (image && image.view.zoom === zoom && image.view.center[0] === view.center[0] &&
        image.view.center[1] === view.center[1])) return;
    const timer = window.setTimeout(async () => {
      try {
        const data = await request<{image:string}>("/api/remote/map/background?lon=" + view.center[0].toFixed(6) +
          "&lat=" + view.center[1].toFixed(6) + "&zoom=" + zoom);
        if (!live || !/^data:image\/(png|jpeg);base64,/.test(data.image)) throw new Error();
        const next = new Image();
        next.src = data.image;
        await next.decode();
        if (live) {
          setImage({data:data.image,view:{...view,zoom}});
          setError(false);
        }
      } catch {
        if (live) setError(true);
      }
    },180);
    return () => { live=false; window.clearTimeout(timer); };
  },[view,active,image]);

  // Leave the last decoded image in geographic alignment until its replacement is ready.
  const [x,y] = image ? screen(view,image.view.center) : [0,0];
  const scale = image ? 2 ** (view.zoom-image.view.zoom) : 1;
  return <>
    {image && <svg className="km-raster" viewBox="0 0 960 480" aria-hidden="true">
      <image href={image.data} x={x-480*scale} y={y-240*scale} width={960*scale} height={480*scale}/>
    </svg>}
    <small className="km-map-note" role="status">{error ? "高德底图暂不可用，路线仍可操作" :
      image ? "高德静态底图" : "正在加载高德静态底图…"}</small>
  </>;
}

export function MapLayer({view,active}: {view: View; active:boolean}) {
  const [url,setUrl] = useState<URL>();
  const [state,setState] = useState<"loading"|"ready"|"fallback">("loading");
  const frame = useRef<HTMLIFrameElement>(null);
  const camera = useRef(view);
  const post = () => {
    if (url) frame.current?.contentWindow?.postMessage(camera.current,url.origin);
  };
  useEffect(() => {
    if (state === "fallback") return;
    let live = true;
    let started = false;
    const launch = window.setTimeout(async () => {
      started = true;
      try {
        const result = await request<{url:string}>("/api/local/map_layer",{enabled:true});
        if (!/^http:\/\/127\.0\.0\.1:\d{1,5}\/[A-Za-z0-9_-]{32}\/$/.test(result.url)) throw new Error();
        if (live) setUrl(new URL(result.url));
      } catch {
        if (live) setState("fallback");
      }
    },0);
    return () => {
      live = false;
      window.clearTimeout(launch);
      if (started) void request("/api/local/map_layer",{enabled:false}).catch(()=>{});
    };
  },[state === "fallback"]);
  useEffect(() => {
    if (state !== "loading" || !active) return;
    const timer = window.setTimeout(() => setState("fallback"),12000);
    return () => window.clearTimeout(timer);
  },[state,active]);
  useEffect(() => {
    if (!url || state === "fallback") return;
    const receive = (event:MessageEvent) => {
      if (event.origin !== url.origin || event.source !== frame.current?.contentWindow) return;
      if (event.data?.layer === "waiting") post();
      if (event.data?.layer === "ready") setState("ready");
      if (event.data?.layer === "failed") setState("fallback");
    };
    window.addEventListener("message",receive);
    return () => window.removeEventListener("message",receive);
  },[url,state]);
  useEffect(() => {
    camera.current = view;
    const id = requestAnimationFrame(post);
    return () => cancelAnimationFrame(id);
  },[view,url]);

  useEffect(() => {
    const node = frame.current;
    const parent = node?.parentElement;
    if (!node || !parent) return;
    const resize = () => {
      if (parent.clientWidth > 0) node.style.transform = "scale(" + parent.clientWidth/960 + ")";
    };
    resize();
    const observer = new ResizeObserver(resize);
    observer.observe(parent);
    return () => observer.disconnect();
  },[url,state]);

  if (state === "fallback") return <StaticLayer view={view} active={active}/>;
  return <>
    {url && <iframe ref={frame} className="km-vector" src={url.href} tabIndex={-1}
      title="高德地图底图" sandbox="allow-scripts allow-same-origin" referrerPolicy="no-referrer"
      style={{visibility:state === "ready" ? "visible" : "hidden"}} onLoad={post} />}
    {state === "loading" && <small className="km-map-note" role="status">正在加载高德底图…</small>}
  </>;
}
