import { useEffect, useRef, useState } from "react";
import { km } from "../km";
import { startVisiblePolling } from "../visiblePolling";

type Job = {
  id: string | null;
  state: "idle" | "running" | "succeeded" | "failed";
  stage?: "fetching" | "importing" | null;
  error?: string;
};
type Reply = { ok: boolean; sync?: Job; error?: string; reason?: string; timeout?: boolean; invalid_response?: boolean };
type Phase = "checking" | "ready" | "starting" | "running" | "recovering" | "unknown" | "failed" | "done";
const statusPath = "/api/remote/mihealth/status";
const unknown = "暂时无法确认同步结果，服务器可能仍在处理。";
const failure = (message?: string) => message === "mihealth_not_logged_in"
  ? "请在设置中绑定小米运动健康。" : message || "同步失败，请稍后重试。";

export function HealthSync({days, reload}: {days: 7 | 30; reload?: () => void}) {
  const [phase,setPhase] = useState<Phase>("checking");
  const [note,setNote] = useState("");
  const active = useRef<string | null>(null);
  const latest = useRef(reload);
  latest.current = reload;
  const mounted = useRef(false);

  function progress(job: Job) {
    active.current = job.id;
    setPhase("running");
    setNote(job.stage === "importing" ? "正在写入健康数据…" : "正在从小米拉取健康数据…");
  }
  function finish(next: "failed" | "done" | "ready" | "unknown", message: string) {
    setPhase(next);
    setNote(message);
    if (next === "done") latest.current?.();
  }
  useEffect(() => {
    mounted.current = true;
    return () => { mounted.current = false; };
  },[]);
  useEffect(() => {
    if (phase !== "checking" && phase !== "running" && phase !== "recovering") return;
    let live = true;
    let misses = 0;
    const stop = startVisiblePolling(async () => {
      const id = active.current;
      const reply = await km<Reply>(id ? statusPath+"?id="+encodeURIComponent(id) : statusPath).catch(() => null);
      if (!live) return;
      if (!reply?.ok) {
        if (phase === "checking" && !active.current) return finish("ready","");
        if (++misses >= 3) return finish("unknown",unknown);
        setNote("暂时无法查询同步进度，正在重试…");
        return;
      }
      misses = 0;
      const job = reply.sync;
      if (job?.state === "running" && job.id && (!id || id === job.id)) {
        progress(job);
        return;
      }
      // On entry, only resume an active job. Never present a previous run's
      // terminal state as the result of a new request.
      if (phase === "checking") return finish("ready","");
      if (!id || !job || job.id !== id || job.state === "idle") {
        latest.current?.();
        return finish("ready","无法确认本次同步结果，请查看最新记录。");
      }
      if (job.state === "succeeded") finish("done","小米健康同步完成");
      else finish("failed",failure(job.error));
    },2500);
    return () => { live = false; stop(); };
  },[phase]);

  useEffect(() => {
    if (phase !== "done" && phase !== "failed" && phase !== "ready") return;
    if (!note) return;
    const timer = window.setTimeout(() => setNote(""),12000);
    return () => window.clearTimeout(timer);
  },[phase,note]);

  const busy = phase === "checking" || phase === "running" || phase === "starting" || phase === "recovering";
  const start = async () => {
    if (busy) return;
    setNote("");
    if (phase === "unknown") {
      setPhase("recovering");
      return;
    }
    active.current = null;
    setPhase("starting");
    const reply = await km<Reply>("/api/remote/mihealth/sync?days="+days+"&background=true",{}).catch(() => null);
    if (!mounted.current) return;
    if (!reply || reply.timeout || reply.invalid_response) {
      setNote("未收到同步回执，正在查询服务器进度…");
      setPhase("recovering");
      return;
    }
    if (!reply.ok) return finish("failed",failure(reply.error || reply.reason));
    const job = reply.sync;
    if (!job || job.state === "succeeded") return finish("done","小米健康同步完成");
    if (job.state === "failed") return finish("failed",failure(job.error));
    if (job.state === "running" && job.id) return progress(job);
    finish("unknown",unknown);
  };

  return <>
    <button className={days===30 ? "button button-secondary" : "button"} type="button" onClick={start} disabled={busy}>
      {phase === "starting" ? "正在提交…" : phase === "running" ? "同步中…" :
        phase === "unknown" ? "查询同步结果" : days===30 ? "同步近 30 天" : "同步小米健康"}
    </button>
    {note && <small className="km-setting-note" role={phase==="failed" ? "alert" : "status"}>{note}</small>}
  </>;
}
