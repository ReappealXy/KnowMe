import { afterEach, beforeEach, expect, it, vi } from "vitest";
import { cleanup, fireEvent, render, screen, waitFor } from "@testing-library/react";
import { km } from "../km";
import { LifePage } from "./LifePage";
import { locate, pan, screen as pixel, zoomAt, type View } from "./mapGeometry";
import { summarizeStops } from "./PlaceSummary";
import { cleanSleep, consecutive, hourly, label, makeModel, minute, union, type RemoteDay, type LocalDay } from "./day";

vi.mock("../km", () => ({ km: vi.fn() }));
const date = "2026-12-01";
const zero = new Date(date + "T00:00:00").getTime();
const span = (a:number,b:number) => ({ start_ms:zero+a*minute, end_ms:zero+b*minute });
const chrome = { ...span(45,75), app_id:"Chrome.exe", app_name:"Chrome", url_domain:"example.org",
  page_url:"https://example.org/demo", win_title:"测试网页", event_id:"pc-123" };
const local = {
  timeline:[chrome], websites:[{domain:"example.org",visits_count:1,browsers:["Chrome"],duration_ms:30*minute,pages:[]}],
  annotations:[{...span(50,90),kind:"media",app_name:"播放器"}]
} satisfies LocalDay;
const remote = {
  screen_usage:{pc_timeline:[{...chrome,...span(45,90)}],
    phone_timeline:[{...span(60,120),app_id:"com.tencent.mm"}]},
  sleep:[{bed_ms:zero,wake_ms:zero+30*minute,total_min:30,deep_min:12,is_nap:false}],
  spatial_segments:[{...span(0,10),place_name:"图书馆",seg_type:"stay"},{...span(11,20),seg_type:"trip"}],
  health_summary:{steps:456,hr_series:[[zero,89],[zero+minute,70]]}
} satisfies RemoteDay;
const line = {geometry:{type:"LineString" as const,coordinates:[[121,31],[122,32]] as [number,number][]},properties:span(11,20)};
const mock = vi.mocked(km);
beforeEach(() => {
  mock.mockReset().mockImplementation(async path => {
    if (path.startsWith("/api/local/pc_day")) return local;
    if (path.startsWith("/api/remote/day/")) return remote;
    if (path.startsWith("/api/remote/track/")) return {features:[line]};
    return {ok:true};
  });
});
afterEach(cleanup);

it("uses the clipped local version over a stale upload, sums overlaps once and splits hours", () => {
  const m = makeModel(date,local,remote);
  expect(union([...m.pcTl,...m.phoneTl])).toBe(75 * minute);
  expect(hourly(m.pcTl,zero).slice(0,2)).toEqual([15*minute,15*minute]);
  expect(consecutive([chrome,{...chrome,...span(75,76)},{...chrome,...span(77,78)}],label)).toHaveLength(2);
  expect(cleanSleep([...remote.sleep,{...remote.sleep[0],is_nap:true}])).toHaveLength(1);
});

it("lists activities and the separate annotation without adding it to foreground", async () => {
  render(<LifePage page="life" date={date}/>);
  expect(await screen.findByText("影音 · 播放器")).toBeVisible();
  expect(screen.getByText("1小时15分钟")).toBeVisible();
  fireEvent.click(screen.getByRole("button",{name:"多轨"}));
  expect(screen.getByText("电脑")).toBeVisible();
  expect(screen.getByText("手机")).toBeVisible();
  fireEvent.click(screen.getByRole("button",{name:"放大"}));
  expect(screen.getByText("06:00")).toBeVisible();
});

it("keeps local records accessible when the private server cannot respond", async () => {
  mock.mockResolvedValueOnce(local).mockResolvedValueOnce({ok:false,error:"离线"});
  render(<LifePage page="life" date={date}/>);
  expect(await screen.findByRole("alert")).toHaveTextContent("离线");
  expect(screen.getByText("影音 · 播放器")).toBeVisible();
});

it("shows page titles, filters sites and selects an hour", async () => {
  render(<LifePage page="websites" date={date}/>);
  fireEvent.click(await screen.findByText("example.org"));
  expect(screen.getByText(chrome.page_url)).toBeVisible();
  fireEvent.click(screen.getByRole("button",{name:"1 时 · 15分钟"}));
  expect(screen.getByText("1 项 · 15分钟")).toBeVisible();
  fireEvent.change(screen.getByRole("searchbox"),{target:{value:"abc.example.org"}});
  expect(screen.getByText("没有符合条件的记录")).toBeVisible();
});

it("changes both mobile and desktop usage charts with the device selection", async () => {
  render(<LifePage page="mobile" date={date}/>);
  expect(await screen.findByText("微信")).toBeVisible();
  fireEvent.click(screen.getByRole("button",{name:"双端"}));
  expect(screen.getByText("2 项 · 1小时15分钟")).toBeVisible();
  fireEvent.click(screen.getByRole("button",{name:"电脑"}));
  expect(screen.getByText("1 项 · 30分钟")).toBeVisible();
});

it("only requests an AMap image after enabling it and never moves across a gap", async () => {
  expect(locate([line],zero+minute)).toBeUndefined();
  expect(locate([line],zero+15.5*minute)).toEqual([121.5,31.5]);
  render(<LifePage page="map" date={date}/>);
  const enable = await screen.findByText("启用高德底图");
  const requested = () => mock.mock.calls.some(([route]) => route.startsWith("/api/remote/map/background"));
  expect(requested()).toBe(false);
  fireEvent.click(enable);
  await waitFor(() => expect(requested()).toBe(true),{timeout:3000});
  expect(screen.getByRole("slider")).toBeVisible();
  fireEvent.click(screen.getByText("原始路线"));
  await waitFor(() => expect(mock.mock.calls.some(c => c[0].includes("view=observed"))).toBe(true));
});

it("keeps a single map iframe across navigation, an empty day and route mode changes", async () => {
  vi.stubGlobal("ResizeObserver", class { observe() {} disconnect() {} });
  const url = "http://127.0.0.1:12345/"+"a".repeat(32)+"/";
  const mapCalls = () => mock.mock.calls.filter(([path]) => path === "/api/local/map_layer").map(([,body])=>body);
  mock.mockImplementation(async path => {
    if (path === "/api/local/map_layer") return {ok:true,url};
    if (path.startsWith("/api/remote/track/")) return {features:path.includes("2026-12-02") ? [] : [line]};
    return remote;
  });
  try {
    const map = (active = true, day = date) => <LifePage page="map" date={day} active={active}/>;
    const {rerender} = render(map(false));
    expect(mock).not.toHaveBeenCalled();
    rerender(map());
    fireEvent.click(await screen.findByText("启用高德底图"));
    const frame = await screen.findByTitle("高德地图底图") as HTMLIFrameElement;
    fireEvent(window,new MessageEvent("message",{
      source: frame.contentWindow, origin:new URL(url).origin, data:{layer:"ready"},
    }));
    expect(frame).toBeVisible();
    fireEvent.click(screen.getByRole("button",{name:"放大地图"}));
    const zoomed = document.querySelector(".km-map polyline")?.getAttribute("points");
    fireEvent.click(screen.getByText("原始路线"));
    await waitFor(() => expect(screen.getByRole("slider")).toBeVisible());
    expect(screen.getByTitle("高德地图底图")).toBe(frame);
    expect(document.querySelector(".km-map polyline")?.getAttribute("points")).toBe(zoomed);
    fireEvent.click(screen.getByText("回放"));
    const calls = mock.mock.calls.length;
    rerender(map(false, "2026-12-03"));
    expect(frame).not.toBeVisible();
    expect(mock.mock.calls).toHaveLength(calls);
    rerender(map());
    expect(await screen.findByText("回放")).toBeVisible();
    expect(document.querySelector(".km-map polyline")?.getAttribute("points")).toBe(zoomed);
    rerender(map(true, "2026-12-02"));
    expect(await screen.findByText("当天暂无轨迹")).toBeVisible();
    expect(frame).not.toBeVisible();
    expect(document.querySelector(".km-map polyline")).toBeNull();
    rerender(map(true, "2026-12-03"));
    await waitFor(() => expect(screen.getByTitle("高德地图底图")).toBeVisible());
    expect(screen.getByTitle("高德地图底图")).toBe(frame);
    expect(mapCalls()).toEqual([{enabled:true}]);
    fireEvent.click(screen.getByText("关闭高德底图"));
    expect(frame).not.toBeInTheDocument();
    expect(mapCalls()).toEqual([{enabled:true},{enabled:false}]);
    fireEvent.click(screen.getByText("启用高德底图"));
    const next = await screen.findByTitle("高德地图底图");
    rerender(map(false));
    fireEvent(window,new Event("knowme-server-changed"));
    expect(next).not.toBeInTheDocument();
    expect(mapCalls()).toEqual([{enabled:true},{enabled:false},{enabled:true},{enabled:false}]);
  } finally {
    vi.unstubAllGlobals();
  }
});

it("shows health readings, sleep and selectable series", async () => {
  render(<LifePage page="health" date={date}/>);
  expect(await screen.findByText("456 步")).toBeVisible();
  expect(screen.getByText("深睡 · 12 分钟")).toBeVisible();
  fireEvent.click(screen.getByRole("button",{name:"压力"}));
  expect(screen.getByText("没有对应的采样记录")).toBeVisible();
});

it("retains an unsaved draft and requires explicit review after an external edit", async () => {
  mock.mockResolvedValueOnce({revision:"one", handwritten:"已有文字"})
    .mockResolvedValueOnce({ok:false,conflict:true,error:"已修改"})
    .mockResolvedValueOnce({revision:"two", handwritten:"外部修改"})
    .mockResolvedValueOnce({revision:"three",handwritten:"草稿"});
  render(<LifePage page="journal" date={date}/>);
  const editor = await screen.findByDisplayValue("已有文字");
  fireEvent.change(editor,{target:{value:"草稿"}});
  fireEvent.keyDown(editor,{key:"s",ctrlKey:true});
  expect(await screen.findByText("外部修改")).toBeVisible();
  expect(editor).toHaveValue("草稿");
  expect(screen.getByRole("button",{name:"保存日记"})).toBeDisabled();
  fireEvent.click(screen.getByText("已核对，保留编辑区内容"));
  fireEvent.click(screen.getByText("保存日记"));
  await screen.findByText("手写内容已保存");
  expect(mock).toHaveBeenLastCalledWith("/api/local/journal",expect.objectContaining({expected_revision:"two",handwritten:"草稿"}));
});

it("isolates mobile drafts and requires review when the phone writes first", async () => {
  const day = "2026-12-06";
  const path = "/api/remote/mobile-journal/"+day;
  const localEntry = {revision:"local", handwritten:"本机手写"};
  let mobile = {revision:"a", handwritten:"手机随记"};
  mock.mockImplementation(async (r,body) => {
    if (r.startsWith("/api/local/journal?")) return localEntry;
    if (r === path && !body) return mobile;
    if (r === path && body && "expected_revision" in body && body.expected_revision === "b") {
      return {revision:"c",handwritten:"电脑新稿"};
    }
    return {ok:false,error:"版本冲突",status:409};
  });
  const {rerender} = render(<LifePage page="journal" date={day}/>);
  fireEvent.change(await screen.findByDisplayValue("本机手写"),{target:{value:"不上传的草稿"}});
  fireEvent.click(screen.getByText("手机同步日记"));
  const editor = await screen.findByDisplayValue("手机随记");
  expect(mock.mock.calls.every(([,body])=>!body)).toBe(true);
  fireEvent.change(editor,{target:{value:"电脑新稿"}});
  mobile = {revision:"b",handwritten:"手机新稿"};
  fireEvent.click(screen.getByText("保存到服务器"));
  expect(await screen.findByText("手机新稿")).toBeVisible();
  expect(editor).toHaveValue("电脑新稿");
  expect(screen.getByText("保存到服务器")).toBeDisabled();
  fireEvent.click(screen.getByText("已核对，保留编辑区内容"));
  fireEvent.click(screen.getByText("保存到服务器"));
  await screen.findByText("已保存到私人服务器，手机可刷新查看");
  expect(mock).toHaveBeenLastCalledWith(path,{handwritten:"电脑新稿",expected_revision:"b"});
  fireEvent.click(screen.getByText("本机文件"));
  expect(await screen.findByDisplayValue("不上传的草稿")).toBeVisible();
  fireEvent.click(screen.getByText("手机同步日记"));
  rerender(<LifePage page="journal" date="2026-12-07"/>);
  await waitFor(() => expect(mock).toHaveBeenLastCalledWith("/api/remote/mobile-journal/2026-12-07",undefined));
});

it("keeps trips and power savings gaps out of work and clips only the lunch overlap", () => {
  const stop = {seg_type:"stay" as const,place_name:"工作地点",place_id:4};
  const gap = {seg_type:"gap" as const,gap_reason:"stationary_power_save"};
  const rows = [
    {...stop,...span(540,550)}, {...span(550,560),seg_type:"trip" as const},
    {...gap,...span(560,700)}, {...stop,...span(700,730)},
    {...gap,...span(730,820)}, {...stop,...span(820,850)}, {...gap,...span(850,900)}
  ];
  const {stops,saving} = summarizeStops(rows,date,[{id:4,category:"work"}]);
  expect(stops).toHaveLength(1);
  expect(stops[0]).toMatchObject({total:70*minute,lunch:30*minute,working:40*minute,
    unknown:90*minute,arrival:zero+540*minute,departure:zero+850*minute,openEnd:true});
  expect(saving).toBe(280*minute);
  expect(makeModel(date,undefined,{spatial_segments:rows}).mergedSpatial).toEqual(rows);
});

it("clips at midnight, combines overlapping visits once and distinguishes places with the same name", () => {
  const place = {place_name:"公园",seg_type:"brief_stop" as const};
  const {stops} = summarizeStops([{...place,place_id:2,...span(-20,12)},
    {...place,place_id:2,...span(7,15)}, {...place,place_id:1,...span(1430,1450)}],date);
  expect(stops.map(s=>s.total)).toEqual([15*minute,10*minute]);
});

it("keeps the point under the wheel stationary and pans by the pointer displacement", () => {
  const view:View = {center:[121,31],zoom:16};
  const p:[number,number] = [121.006,30.996];
  const [x,y] = pixel(view,p);
  const next = zoomAt(view,1,x,y);
  expect(pixel(next,p)[0]).toBeCloseTo(x,5);
  expect(pixel(next,p)[1]).toBeCloseTo(y,5);
  const moved = pixel(pan(next,100,-50),p);
  expect(moved[0]).toBeCloseTo(x+100,5);
  expect(moved[1]).toBeCloseTo(y-50,5);
  expect(zoomAt({...view,zoom:20},1).zoom).toBe(20);
});

it("shows the visit list without the basemap and remembers explicit map choices", async () => {
  const content = <LifePage page="map" date={date}/>;
  const first = render(content);
  fireEvent.click(await screen.findByText("图书馆",{selector:"summary span"}));
  fireEvent.click(screen.getByRole("button",{name:/定位 图书馆/}));
  expect(mock.mock.calls.some(([r])=>r.includes("map_layer"))).toBe(false);
  fireEvent.click(await screen.findByText("启用高德底图"));
  first.unmount();
  const second = render(content);
  fireEvent.click(await screen.findByText("关闭高德底图"));
  second.unmount();
  render(content);
  expect(await screen.findByText("启用高德底图")).toBeVisible();
});
