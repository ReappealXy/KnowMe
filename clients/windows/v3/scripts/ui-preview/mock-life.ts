/** Synthetic data for preview:ui only. No disk, service or collector connections. */
const config = {
  private_url: "http://example.invalid", private_token_set: true, device_token_set: true,
  media_limit_min:120, blacklist_exes:[], blacklist_keywords:[], blacklist_domains:[], hud_enabled:true
};
const state = { ok:true, paused:false, paused_until_s:0, browser_ext:{connected:true, browser:"Chrome"}, queue_depth:2 };
const diary = new Map<string,string>();
let place = "图书馆";

export function mockLife(path:string, body:Record<string,unknown> | null, params:URLSearchParams) {
  const url = new URL(path,"http://localhost");
  const route = url.pathname;
  const empty = params.has("empty");
  if (params.has("offline") && route.startsWith("/api/remote/")) return {ok:false,error:"离线预览"};
  const date = url.searchParams.get("date") || String(body?.date || route.split("/").pop());
  const start = new Date(date + "T00:00:00").getTime();
  const span = (from:number,to:number) => ({start_ms:start + from*60_000,end_ms:start+to*60_000,duration_ms:(to-from)*60_000});
  if (route === "/api/local/config") {
    if (body) Object.assign(config,body);
    return {ok:true,config};
  }
  if (route === "/api/local/state") return {...state};
  if (route === "/api/local/pause") {
    state.paused = !!body?.minutes;
    state.paused_until_s = state.paused ? Date.now()/1000 + Number(body?.minutes)*60 : 0;
    return {...state};
  }
  if (route === "/api/local/erase") return {ok:true,erased_local_sessions:0};
  if (route === "/api/local/storage_info") {
    return {ok:true,db_bytes:840123,total_bytes:980023,icon_cache_bytes:139900,disk_free_gb:23,data_dir:"预览目录"};
  }
  if (route === "/api/remote/llm/config") return {ok:true,config:{enabled:false,base_url:"",model:""}};
  if (route === "/api/remote/llm/test") return {ok:true,latency_ms:20};
  if (route === "/api/remote/mihealth/status") return {ok:true,configured:true};
  if (route === "/api/remote/mihealth/browser/start") return {ok:true,logged_in:true};
  if (route === "/api/local/journal") {
    if (body) diary.set(date,String(body.handwritten));
    return {ok:true, handwritten:diary.get(date) ?? (empty ? "" : "散步时想到一个新点子，明天继续。"),
      auto_block:empty ? "" : "## 当天记录\n\n07:30  起床\n08:20  步行前往图书馆\n09:10  阅读资料\n11:40  离开图书馆",
      revision:"saved",file_path:date+".md"};
  }
  const stops = [
    { ...span(448,500),seg_type:"stay",place_name:"公园",center_lon:121.457,center_lat:31.23 },
    { ...span(500,540),seg_type:"trip",distance_m:2180,mode_guess:"walk" },
    { ...span(540,700),seg_type:"stay",place_name:place,center_lon:121.473,center_lat:31.222 }
  ];
  if (route === "/api/remote/overrides" || route === "/api/remote/places") {
    place = String(body?.custom_name || body?.label || place);
  }
  if (route === "/api/remote/map/background") return {ok:false,error:"预览不访问高德"};
  if (route.startsWith("/api/remote/track/")) {
    return {ok:true,features:empty ? [] : stops.map(s => ({properties:{...s, road_matched:url.searchParams.get("view")==="matched"},
      geometry:"center_lon" in s ? {type:"Point",coordinates:[s.center_lon,s.center_lat]} :
        {type:"LineString", coordinates:[[121.457,31.23],[121.461,31.229],[121.462,31.227],[121.468,31.225],[121.473,31.222]]}}))};
  }
  if (route === "/api/local/pc_day") {
    const web = [
      ["developer.mozilla.org", 555, 591, "CSS 参考手册"], ["github.com",600,644,"开源软件"],
      ["example.org",746,760,"阅读清单"], ["github.com",786,834,"项目讨论"]
    ] as const;
    const browser = web.map(([url_domain,a,b,win_title]) => ({
      ...span(a,b),app_id:"chrome.exe",app_name:"Chrome",win_title,url_domain,page_url:"https://"+url_domain+"/"
    }));
    return {ok:true,timeline:empty ? [] : [...browser, {...span(646,689),app_name:"VS Code",app_id:"Code.exe",win_title:"读书笔记.md"}],
      websites:empty ? [] : [...new Set(web.map(s => s[0]))].map(domain => ({
        domain, browsers:["Chrome"], visits_count:web.filter(s=>s[0]===domain).length
      })), annotations:empty ? [] : [{...span(797,819),kind:"reading",app_name:"阅读器"}]};
  }
  if (route.startsWith("/api/remote/day/")) {
    if (empty) return {ok:true};
    const points = (base:number) => Array.from({length:120},(_,i) => [start+i*720_000, Math.round(base+7*Math.cos(i/5)+4*Math.sin(i))]);
    return {ok:true, sleep:[{bed_ms:start-60*60_000,wake_ms:start+450*60_000,total_min:506,light_min:290,deep_min:127,rem_min:89}],
      screen_usage:{phone_timeline:[
        {...span(450,484),app_name:"微信"}, {...span(495,512),app_name:"高德地图"}, {...span(513,540),app_name:"微信"},
        {...span(700,743),app_name:"哔哩哔哩"}, {...span(814,837),app_name:"小红书"}
      ]}, spatial_segments:stops, workouts:[{...span(500,540),sport_name:"户外步行",distance_m:2180,avg_hr:96,calories_kcal:121}],
      health_summary:{steps:8129,active_kcal:410,intensity_min:33,valid_stand_hours:10,hr_avg:72,hr_latest:69,hr_min:61,hr_max:94,
        spo2_latest:98,spo2_avg:97,resting_hr:61,stress_avg:38,stress_max:54,vitality_7d:97,hr_series:points(72),stress_series:points(38)}};
  }
  return {ok:true};
}
