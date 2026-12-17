import "../../../desktop_ui/data_helpers.js";
import "../../../desktop_ui/review.js";
import { formatClock, formatDurationZh, type DurationFormat } from "../i18n";

export type LifeSection = "life" | "websites" | "mobile" | "map" | "health" | "journal";
export type Span = { start_ms: number; end_ms: number };
export type Usage = Span & {
  event_id?: string; source_id?: string; app_id?: string; app_name?: string;
  exe?: string; url_domain?: string; win_title?: string; page_url?: string;
};
export type Annotation = Usage & { kind: "reading" | "media" | "gamepad" };
export type Website = {
  domain: string; duration_ms: number; visits_count: number; browsers: string[];
  pages: { title: string; url: string; duration_ms: number }[];
};
export type LocalDay = {
  timeline?: Usage[]; annotations?: Annotation[]; websites?: Website[]; switches?: number;
};
export type Stay = Span & {
  seg_type: "stay" | "brief_stop" | "trip" | "gap"; distance_m?: number; mode_guess?: string;
  place_id?: number | null; center_lat?: number; center_lon?: number; place_name?: string; address?: string; gap_reason?: string;
  candidates?: {name: string; distance_m: number}[];
};
export type Sleep = {
  bed_ms: number; wake_ms: number; total_min: number; is_nap: boolean;
  light_min?: number; deep_min?: number; rem_min?: number;
};
export type Workout = Span & {
  sport_name: string; calories_kcal?: number; distance_m?: number; avg_hr?: number;
};
export type Point = [number, number];
type Metrics = Partial<Record<
  "steps" | "active_kcal" | "intensity_min" | "valid_stand_hours" | "resting_hr" | "hr_avg" |
  "hr_min" | "hr_max" | "hr_latest" | "spo2_latest" | "spo2_avg" | "stress_avg" | "stress_max" |
  "stress_latest" | "weight_kg" | "headset_min" | "vitality_7d", number | null
>> & { hr_series?: Point[]; stress_series?: Point[] };
export type RemoteDay = {
  screen_usage?: { phone_timeline?: Usage[]; pc_timeline?: Usage[] };
  spatial_segments?: Stay[]; sleep?: Sleep[]; workouts?: Workout[]; health_summary?: Metrics;
};
type DayModel = {
  dStart: number; dEnd: number; pcTl: Usage[]; phoneTl: Usage[];
  mergedSpatial: Stay[]; sleeps: Sleep[]; workouts: Workout[];
};
type Summary = { totalMs: number; topApps: [string, number][] };
export type Story = {
  type: "sleep" | "wake" | "trip" | "stay" | "sport" | "pc" | "phone";
  s: number; e: number; title: string; value?: number; place?: string;
  pc?: Summary; phone?: Summary;
};

// Keep one implementation of the timeline, including how split erasures and overlaps are resolved.
const shared = globalThis as unknown as {
  KnowMeData: {
    intervalUnionMs(r: Span[], s?: number, e?: number): number;
    mergePcTimelines(local: Usage[], remote: Usage[]): Usage[];
    summarizeUsage(r: Usage[], s: number, e: number, name: typeof label): Summary;
  };
  KnowMeReview: { buildDay(m: DayModel, now: number, name: typeof label): Story[] };
};
export const times = shared.KnowMeData;
export const union = times.intervalUnionMs;
export const review = shared.KnowMeReview;
export const minute = 60_000;
export const hour = 60 * minute;
export const clock = (ms: number) => formatClock(ms, false);
export const spanText = (row: Span) => clock(row.start_ms) + " – " + clock(row.end_ms);
export function duration(ms: number, format: DurationFormat = "hours_minutes") {
  if (ms <= 0) return "0分钟";
  if (ms < minute) return (ms < 1000 ? "<1" : Math.floor(ms / 1000)) + "秒";
  return formatDurationZh(ms / 1000, ms < 3 * minute ? "hours_minutes" : format);
}
export const category = { reading: "阅读", media: "影音", gamepad: "手柄" };
const names: Record<string, string> = {
  "com.tencent.mm": "微信", "com.taobao.taobao": "淘宝", "com.ss.android.ugc.aweme": "抖音",
  "com.eg.android.AlipayGphone": "支付宝", "com.xunmeng.pinduoduo": "拼多多",
  "com.xingin.xhs": "小红书", "tv.danmaku.bili": "哔哩哔哩", "com.alibaba.wireless": "阿里巴巴"
};
export function label(row: Usage, short = false) {
  const name = row.app_name || row.exe || row.app_id || "未知应用";
  const app = names[name] || name;
  return row.url_domain ? (short ? row.url_domain : app + " · " + row.url_domain) : app;
}

export function cleanSleep(sleeps: Sleep[]) {
  const valid = sleeps.filter(s => s.wake_ms > s.bed_ms && s.total_min > 0);
  const main = valid.filter(s => !s.is_nap && s.total_min >= 10);
  return valid.filter(s => s.is_nap
    ? s.total_min >= 10 && s.wake_ms - s.bed_ms >= 10 * minute &&
      !main.some(m => s.bed_ms >= m.bed_ms - 5 * minute && s.wake_ms <= m.wake_ms + 5 * minute)
    : s.total_min >= 10 || !main.length);
}

export function makeModel(date: string, local?: LocalDay, remote?: RemoteDay): DayModel {
  const d = new Date(date + "T00:00:00");
  const dStart = d.getTime();
  const dEnd = d.setDate(d.getDate() + 1);
  return {
    dStart, dEnd, pcTl: times.mergePcTimelines(local?.timeline ?? [], remote?.screen_usage?.pc_timeline ?? []),
    phoneTl: remote?.screen_usage?.phone_timeline ?? [],
    // The legacy timeline bridges even trailing power-save gaps. Keep the same
    // observed boundaries as Footprints for location labels and durations.
    mergedSpatial: (remote?.spatial_segments ?? []).filter(s => s.end_ms > s.start_ms)
      .sort((a,b) => a.start_ms - b.start_ms),
    sleeps: cleanSleep(remote?.sleep ?? []), workouts: remote?.workouts ?? []
  };
}

export function hourly(rows: Span[], start: number) {
  return Array.from({ length: 24 }, (_, i) => union(rows, start + i * hour, start + (i + 1) * hour));
}

export function groupUsage(rows: Usage[], by: (u: Usage) => string) {
  const groups = new Map<string, Usage[]>();
  for (const row of rows) {
    if (!(row.end_ms > row.start_ms)) continue;
    const key = by(row);
    if (!groups.has(key)) groups.set(key, []);
    groups.get(key)!.push(row);
  }
  return Array.from(groups, ([name, spans]) => ({ name, spans, total: union(spans) }))
    .sort((a, b) => b.total - a.total);
}

// Checkpoint rows are storage fragments. Only adjacent rows with identical labels are
// collapsed for display. Never extend a session over a blank interval.
export function consecutive(rows: Usage[], by: (r: Usage) => string) {
  const out: Usage[] = [];
  for (const row of [...rows].sort((a, b) => a.start_ms - b.start_ms)) {
    const prev = out[out.length - 1];
    if (prev && row.start_ms <= prev.end_ms && by(prev) === by(row)) {
      prev.end_ms = Math.max(prev.end_ms, row.end_ms);
    } else if (row.end_ms > row.start_ms) out.push({ ...row });
  }
  return out;
}
