import { invoke } from "@tauri-apps/api/core";
import type { DashboardSummary } from "./api";
import { km } from "./km";

const node = (id: string) => document.getElementById(id)!;
const duration = (n: number) => [Math.floor(n / 3600), Math.floor(n / 60) % 60, Math.floor(n) % 60]
  .map(x => String(x).padStart(2, "0")).join(":");
let paused = false;
let pending = false;
async function refresh() {
  if (document.hidden || pending) return;
  pending = true;
  try {
    const [day, state, settings] = await Promise.all([
      invoke<DashboardSummary>("get_dashboard_summary"), km("/api/local/state"),
      invoke<{theme:string}>("get_app_settings"),
    ]);
    document.documentElement.dataset.theme = settings.theme;
    paused = state.paused;
    node("status").textContent = paused ? "已暂停" : state.state_label || state.error || "等待操作";
    node("all").textContent = duration(day.recorded_today_seconds);
    node("active").textContent = duration(day.active_today_seconds);
    node("pause").textContent = paused ? "恢复记录" : "暂停 30 分钟";
    document.querySelector("ol")!.replaceChildren(...day.apps.slice().sort((a,b) =>
      b.active_today_seconds - a.active_today_seconds).slice(0, 3).map(app => {
      const line = document.createElement("li");
      const label = document.createElement("span");
      const time = document.createElement("em");
      label.textContent = app.display_name;
      time.textContent = duration(app.active_today_seconds);
      line.append(label, time);
      return line;
    }));
  } catch { node("status").textContent = "暂时无法读取数据"; }
  finally { pending = false; }
}
node("pause").onclick = async () => {
  try { await km("/api/local/pause", {minutes: paused ? 0 : 30}); await refresh(); }
  catch { node("status").textContent = "操作未完成"; }
};
node("open").onclick = () => invoke("open_dashboard");
document.addEventListener("visibilitychange", refresh);
setInterval(refresh, 2000);
void refresh();
