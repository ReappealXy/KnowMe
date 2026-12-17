import type { Point, Span } from "./day";

export type Feature = {
  geometry: {type:"LineString";coordinates:Point[]} | {type:"Point";coordinates:Point};
  properties: Span & {place_name?:string; road_matched?:boolean};
};
export type Route = {features:Feature[]};
export type View = {center:Point; zoom:number};
export const clamp = (x:number, min:number, max:number) => Math.max(min,Math.min(x,max));
const rad = Math.PI / 180;

export function project([lon,lat]:Point):Point {
  return [(lon + 180) / 360, .5 - Math.asinh(Math.tan(clamp(lat,-85,85) * rad)) / (2 * Math.PI)];
}
export function inverse([x,y]:Point):Point {
  return [clamp(x * 360 - 180,-180,180), clamp(Math.atan(Math.sinh((1 - 2*y) * Math.PI)) / rad,-85,85)];
}
export function fit(features:Feature[]):View {
  let x0=1,x1=0,y0=1,y1=0;
  for (const {geometry:g} of features) {
    for (const point of g.type === "Point" ? [g.coordinates] : g.coordinates) {
      const [x,y]=project(point);
      x0=Math.min(x,x0); x1=Math.max(x,x1); y0=Math.min(y,y0); y1=Math.max(y,y1);
    }
  }
  const pixels=Math.min(840 / (x1-x0), 370 / (y1-y0));
  return {center:inverse([(x0+x1)/2,(y0+y1)/2]), zoom:clamp(Math.floor(Math.log2(pixels / 256)),3,17)};
}

// Each trip has only a start and finish timestamp. Interpolate within that trip,
// never across an unobserved gap, and hold still throughout a stay.
export function locate(features:Feature[], ts:number): Point | undefined {
  const f = features.find(row => ts >= row.properties.start_ms && ts < row.properties.end_ms)
    ?? features.find(row => ts === row.properties.end_ms);
  if (!f) return;
  if (f.geometry.type === "Point") return f.geometry.coordinates;
  const path = f.geometry.coordinates;
  if (path.length <= 1) return path[0];
  const pos = (ts - f.properties.start_ms) / Math.max(1,f.properties.end_ms - f.properties.start_ms) * (path.length - 1);
  const i = Math.min(path.length-2,Math.floor(pos));
  return [path[i][0]+(path[i+1][0]-path[i][0])*(pos-i),path[i][1]+(path[i+1][1]-path[i][1])*(pos-i)];
}

export function screen(view: View, point: Point): Point {
  const [cx,cy] = project(view.center), [x,y] = project(point);
  const scale = 256 * 2 ** view.zoom;
  return [480+(x-cx)*scale,240+(y-cy)*scale];
}

// Keep a cursor's geographic position fixed while the scale changes.
export function zoomAt(view: View, step: number, x = 480, y = 240): View {
  const zoom = clamp(view.zoom+step,3,20);
  if (zoom === view.zoom) return view;
  const [cx,cy] = project(view.center);
  const delta = (2 ** -view.zoom - 2 ** -zoom) / 256;
  return {zoom,center:inverse([cx+(x-480)*delta,cy+(y-240)*delta])};
}

export function pan(view: View, dx: number, dy: number): View {
  const [cx,cy] = project(view.center);
  const scale = 256 * 2 ** view.zoom;
  return {...view,center:inverse([cx-dx/scale,cy-dy/scale])};
}
