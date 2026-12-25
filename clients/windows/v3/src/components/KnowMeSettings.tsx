import { useCallback, useEffect, useRef, useState, type ReactNode } from "react";
import { ArrowRightLeft, ChevronDown, Cloud, Database, Monitor, ShieldCheck, Watch, type LucideIcon } from "lucide-react";
import { km } from "../km";
import { HealthSync } from "../knowme/HealthSync";
import { startVisiblePolling } from "../visiblePolling";
import { formatFileSize } from "./RestoreDialog";
import "./KnowMeSettings.css";

interface Collector {
  error?: string;
  paused: boolean;
  paused_until_s: number;
  pending_remote_erases?: number;
  queue_depth?: number;
  browser_ext?: { connected?: boolean; browser?: string };
}

export interface CollectorProps {
  state: Collector | null;
  refreshState: () => Promise<void>;
}

export function useCollectorState(): CollectorProps {
  const [state, setState] = useState<Collector | null>(null);
  const request = useRef(0);
  const refreshState = useCallback(async () => {
    const id = ++request.current;
    try {
      const data = await km<Collector & {ok: boolean}>("/api/local/state");
      if (id === request.current && (data?.ok || data?.error)) setState(data);
    } catch {
      if (id === request.current) {
        setState({ paused: false, paused_until_s: 0, error: "生活记录服务暂不可用，正在重试" });
      }
    }
  }, []);
  useEffect(() => startVisiblePolling(refreshState, 5000), [refreshState]);
  return { state, refreshState };
}

interface LifeConfig {
  write_url?: string;
  private_url?: string;
  device_token_set?: boolean;
  private_token_set?: boolean;
  journal_dir?: string;
  hud_enabled?: boolean;
  media_limit_min?: number;
  blacklist_exes?: string[];
  blacklist_domains?: string[];
  blacklist_keywords?: string[];
}

interface StorageInfo {
  total_bytes: number;
  db_bytes: number;
  icon_cache_bytes: number;
  disk_free_gb: number;
  data_dir: string;
}

async function request<T = object>(path: string, body?: object) {
  const res = await km<T & { ok: boolean; error?: string; reason?: string }>(path, body);
  if (!res || res.ok === false) throw new Error(res?.error || res?.reason || "服务暂不可用，请检查连接");
  return res;
}

function useTask() {
  const [busy, setBusy] = useState(false);
  const [message, setMessage] = useState("");
  const [failed, setFailed] = useState(false);
  const run = async (job: () => Promise<string>) => {
    if (busy) return;
    setBusy(true);
    setMessage("");
    setFailed(false);
    try {
      setMessage(await job());
    } catch (e) {
      setMessage(e instanceof Error ? e.message : "操作失败，请检查服务连接");
      setFailed(true);
    } finally {
      setBusy(false);
    }
  };
  const feedback = busy || message ? (
    <p className="km-setting-note" role={failed ? "alert" : "status"}>{busy ? "正在处理…" : message}</p>
  ) : null;
  return { run, busy, feedback };
}

function Group({title, icon: Icon, children, onOpen}: {
  title: string; icon: LucideIcon; children: ReactNode; onOpen?: (open: boolean) => void;
}) {
  return (
    <details className="km-settings-group" onToggle={event => onOpen?.(event.currentTarget.open)}>
      <summary>
        <span className="settings-row-icon"><Icon size={18} aria-hidden="true" /></span>
        {title}
        <ChevronDown size={16} aria-hidden="true" />
      </summary>
      <div className="km-settings-body">{children}</div>
    </details>
  );
}

function Action({children, onClick, primary = false, disabled}: {
  children: ReactNode; onClick: () => void; primary?: boolean; disabled?: boolean;
}) {
  return <button type="button" className={primary ? "button button-primary" : "button button-secondary"}
    onClick={onClick} disabled={disabled}>{children}</button>;
}

function RecordingControls({state, refreshState}: CollectorProps) {
  const {busy, run, feedback} = useTask();
  const [minutes, setMinutes] = useState("30");
  const [erase, setErase] = useState(15);
  const [remote, setRemote] = useState(false);
  const [confirm, setConfirm] = useState(false);
  const pause = (value: number) => run(async () => {
    await request("/api/local/pause", {minutes: value});
    await refreshState();
    return value ? "已暂停软件计时和生活记录" : "已恢复记录";
  });
  const clear = () => run(async () => {
    setConfirm(false);
    setRemote(false);
    const res = await request<{erased_local_sessions: number}>("/api/local/erase", {minutes: erase, remote});
    await refreshState();
    return "已擦除 " + res.erased_local_sessions + " 段本机记录" + (remote ? "，中枢删除请求已提交或排队" : "");
  });

  return (
    <fieldset disabled={busy} className="km-settings-body">
      <div className="km-setting-line">
        {state?.paused ? <>
          <span>已暂停至 {new Date(state.paused_until_s * 1000).toLocaleTimeString("zh-CN")}</span>
          <Action onClick={() => pause(0)} primary>恢复记录</Action>
        </> : <>
          <label>暂停时长 <input type="number" aria-label="暂停分钟数" value={minutes}
            onChange={event => setMinutes(event.target.value)} min={5} max={720} /> 分钟</label>
          <Action onClick={() => pause(Number(minutes))} disabled={!Number.isInteger(+minutes) || +minutes < 5 || +minutes > 720}>
            暂停软件计时和生活记录
          </Action>
        </>}
      </div>
      <div className="km-setting-line">
        <label>擦除时段 <select value={erase} disabled={confirm} onChange={event => setErase(Number(event.target.value))}>
          <option value={15}>最近 15 分钟</option><option value={60}>最近 1 小时</option><option value={180}>最近 3 小时</option>
        </select></label>
        <label><input type="checkbox" checked={remote} disabled={confirm}
          onChange={event => setRemote(event.target.checked)} /> 同时删除中枢对应记录</label>
        {!confirm && <Action onClick={() => setConfirm(true)}>擦除记录…</Action>}
      </div>
      {confirm && (
        <div className="km-setting-line km-confirm" role="group" aria-label="确认擦除">
          <p>永久删除最近 {erase} 分钟的本机生活记录、网页和待传数据。{remote && "中枢同步删除，离线时请求会排队。"}此操作无法撤销。</p>
          <Action onClick={() => { setConfirm(false); setRemote(false); }}>取消</Action>
          <Action onClick={clear}>确认永久删除</Action>
        </div>
      )}
      <p className="km-setting-note">擦除和屏蔽只影响生活记录与网页。软件计时仍然保留，可在「软件」中隐藏。</p>
      {!!state?.pending_remote_erases && <p className="km-setting-note">{state.pending_remote_erases} 项删除请求正在等待中枢确认</p>}
      {feedback}
    </fieldset>
  );
}

async function openFolder(target: string) {
  await request("/api/local/open_path", {target});
  return "";
}

async function pickFolder(initial_dir: string) {
  const result = await request<{folder?:string}>("/api/local/win_ctl", {action:"pick_folder", initial_dir});
  return result.folder || initial_dir;
}

function PrivacySettings({config, state}: {config: LifeConfig; state: Collector | null}) {
  const {busy, run, feedback} = useTask();
  const [hud, setHud] = useState(config.hud_enabled ?? true);
  const [limit, setLimit] = useState(config.media_limit_min ?? 120);
  const [exes, setExes] = useState((config.blacklist_exes || []).join("\n"));
  const [domains, setDomains] = useState((config.blacklist_domains || []).join("\n"));
  const [keywords, setKeywords] = useState((config.blacklist_keywords || []).join("\n"));
  const entries = (value: string) => Array.from(new Set(value.split(/[\n,，]/).map(v => v.trim()).filter(Boolean)));
  const save = () => run(async () => {
    await request("/api/local/config", {
      hud_enabled: hud, media_limit_min: limit, blacklist_exes: entries(exes.toLowerCase()),
      blacklist_domains: entries(domains.toLowerCase()), blacklist_keywords: entries(keywords),
    });
    return "记录偏好已保存";
  });

  return (
    <Group title="悬浮窗、影音与隐私屏蔽" icon={Monitor}>
      <fieldset disabled={busy} className="km-settings-body">
        <div className="km-setting-line">
          <label><input type="checkbox" checked={hud} onChange={e => setHud(e.target.checked)} /> 显示悬浮窗</label>
          <label>影音播放无操作上限 <select value={limit} onChange={e => setLimit(Number(e.target.value))}>
            {[60,90,120,180].map(v => <option value={v} key={v}>{v} 分钟</option>)}
          </select></label>
        </div>
        <div className="km-setting-grid km-setting-lists">
          <label>屏蔽软件<textarea value={exes} placeholder="example.exe" onChange={e => setExes(e.target.value)} /></label>
          <label>屏蔽域名<textarea value={domains} placeholder="example.com" onChange={e => setDomains(e.target.value)} /></label>
          <label>标题脱敏关键词<textarea value={keywords} placeholder="窗口标题中的关键词" onChange={e => setKeywords(e.target.value)} /></label>
        </div>
        <p className="km-setting-note">每行一项。屏蔽软件和域名后，生活记录跳过这些窗口。标题含关键词时，仅隐藏标题与网页详情。</p>
        <div className="km-setting-line">
          <Action onClick={save} primary>保存记录偏好</Action>
          <Action onClick={() => run(() => openFolder("browser_ext_dir"))}>打开浏览器扩展目录</Action>
          <span className="km-setting-note">{state?.browser_ext?.connected ? "已连接 " + state.browser_ext.browser : "扩展未连接"}</span>
        </div>
        {feedback}
      </fieldset>
    </Group>
  );
}

function SyncSettings({config, state, refreshState, onChange}: CollectorProps & {config: LifeConfig; onChange: () => void}) {
  const {busy, run, feedback} = useTask();
  const [write, setWrite] = useState(config.write_url || "");
  const [read, setRead] = useState(config.private_url || "");
  const [device, setDevice] = useState("");
  const [privateKey, setPrivateKey] = useState("");
  const [saved, setSaved] = useState(config);
  const [forget, setForget] = useState(false);
  const [forgetRead, setForgetRead] = useState(false);
  const save = () => run(async () => {
    const toSave = {
      write_url: write.trim(), private_url: read.trim(),
      ...((forget || device.trim()) && {device_token: forget ? "" : device.trim()}),
      ...((forgetRead || privateKey.trim()) && {private_token: forgetRead ? "" : privateKey.trim()}),
    };
    await request("/api/local/config", toSave);
    // Saving the private connection also closes the companion's map-only listener.
    window.dispatchEvent(new Event("knowme-server-changed"));
    setSaved({
      ...saved, write_url: write.trim(), private_url: read.trim(),
      device_token_set: !forget && Boolean(device.trim() || saved.device_token_set),
      private_token_set: !forgetRead && Boolean(privateKey.trim() || saved.private_token_set),
    });
    setDevice(""); setPrivateKey(""); setForget(false); setForgetRead(false);
    onChange();
    return "已保存中枢连接";
  });
  const sync = () => run(async () => {
    await request("/api/local/sync", {});
    await refreshState();
    return "已请求同步";
  });
  return (
    <Group icon={ArrowRightLeft} title="私有中枢与同步">
      <fieldset className="km-settings-body" disabled={busy}>
        <div className="km-setting-grid">
          <label>写入地址<input type="url" value={write} onChange={e => setWrite(e.target.value)} /></label>
          <label>设备令牌<input type="password" autoComplete="new-password" value={device} disabled={forget}
            placeholder={saved.device_token_set ? "已配置，留空保留" : "输入设备令牌"} onChange={e => setDevice(e.target.value)} /></label>
          <label>私有接口地址<input type="url" value={read} onChange={e => setRead(e.target.value)} /></label>
          <label>私有令牌<input type="password" autoComplete="new-password" value={privateKey} disabled={forgetRead}
            placeholder={saved.private_token_set ? "已配置，留空保留" : "输入私有令牌"} onChange={e => setPrivateKey(e.target.value)} /></label>
        </div>
        <div className="km-setting-line">
          {saved.device_token_set && <label><input type="checkbox" checked={forget} onChange={e => setForget(e.target.checked)} /> 清除设备令牌</label>}
          {saved.private_token_set && <label><input type="checkbox" checked={forgetRead} onChange={e => setForgetRead(e.target.checked)} /> 清除私有令牌</label>}
        </div>
        <p className="km-setting-note">仅填写你信任的中枢地址。更换地址前请核对相应令牌，保存后生效。</p>
        <div className="km-setting-line">
          <Action onClick={save} primary>保存中枢连接</Action>
          <Action onClick={sync}>立即同步</Action>
          <Action onClick={() => run(() => openFolder("web_dashboard"))}>打开网页看板</Action>
          {state?.queue_depth != null && <span className="km-setting-note">待传 {state.queue_depth} 条</span>}
        </div>
        {feedback}
      </fieldset>
    </Group>
  );
}

function StorageSettings({config}: {config: LifeConfig}) {
  const {busy, run, feedback} = useTask();
  const [info, setInfo] = useState<StorageInfo>();
  const [dir, setDir] = useState("");
  const [journal, setJournal] = useState(config.journal_dir || "");
  const [confirm, setConfirm] = useState(false);
  const loadStorage = useCallback(async () => {
    const res = await request<StorageInfo>("/api/local/storage_info");
    setInfo(res);
    setDir(res.data_dir);
    return "";
  }, []);
  useEffect(() => { void loadStorage().catch(() => setInfo(undefined)); }, [loadStorage]);
  const migrate = () => run(async () => {
    setConfirm(false);
    await request("/api/local/migrate_storage", {new_dir: dir.trim()});
    await loadStorage();
    return "已迁移生活记录";
  });
  return (
    <Group title="生活记录与日记目录" icon={Database}>
      <fieldset className="km-settings-body" disabled={busy}>
        {info ? <>
          <p className="km-setting-note">生活记录共 {formatFileSize(info.total_bytes)} · 数据库 {formatFileSize(info.db_bytes)} ·
            图标缓存 {formatFileSize(info.icon_cache_bytes)} · 磁盘可用 {info.disk_free_gb} GB</p>
          <label>生活记录目录<input type="text" value={dir} onChange={e => setDir(e.target.value)} disabled={confirm} /></label>
          {confirm ? (
            <div className="km-setting-line km-confirm">
              <p>将生活记录和缓存迁移到 {dir.trim()}，确认继续吗？</p>
              <Action onClick={() => setConfirm(false)}>取消</Action>
              <Action onClick={migrate}>确认迁移</Action>
            </div>
          ) : (
            <div className="km-setting-line">
              <Action onClick={() => run(async () => { setDir(await pickFolder(dir)); return ""; })}>选择数据目录</Action>
              <Action onClick={() => setConfirm(true)} disabled={!dir.trim() || dir.trim() === info.data_dir}>迁移数据…</Action>
              <Action onClick={() => run(() => openFolder("app_dir"))}>打开当前目录</Action>
              <Action onClick={() => run(() => openFolder("icon_dir"))}>打开图标目录</Action>
              <Action onClick={() => run(async () => {
                const r = await request<{freed_bytes:number}>("/api/local/clean_cache", {});
                await loadStorage();
                return "已清理缓存，释放 " + (r.freed_bytes ? formatFileSize(r.freed_bytes) : "0 KB");
              })}>清理缓存</Action>
            </div>
          )}
        </> : <Action onClick={() => run(loadStorage)}>读取存储信息</Action>}
        <label>Markdown 日记同步目录<input type="text" value={journal} onChange={e => setJournal(e.target.value)} /></label>
        <div className="km-setting-line">
          <Action onClick={() => run(async () => { setJournal(await pickFolder(journal)); return ""; })}>选择日记目录</Action>
          <Action onClick={() => run(async () => {
            await request("/api/local/config", {journal_dir:journal.trim()});
            return "已保存日记目录";
          })} primary>保存日记目录</Action>
          <Action onClick={() => run(() => openFolder("journal_dir"))}>打开已保存目录</Action>
        </div>
        {feedback}
      </fieldset>
    </Group>
  );
}

interface ModelConfig {
  base_url: string;
  model: string;
  enabled: boolean;
  has_api_key: boolean;
}

function ModelSettings() {
  const {busy, run, feedback} = useTask();
  const [model, setModel] = useState<ModelConfig>();
  const [apiKey, setApiKey] = useState("");
  const read = () => run(async () => {
    const res = await request<{config:ModelConfig}>("/api/remote/llm/config");
    setModel(res.config);
    return "";
  });
  const save = () => run(async () => {
    if (!model) return "";
    const res = await request<{config:ModelConfig}>("/api/remote/llm/config", {
      enabled: model.enabled, base_url: model.base_url.trim(), model: model.model.trim(),
      api_key: apiKey.trim() || null,
    });
    setApiKey("");
    setModel(res.config);
    return "已更新模型配置";
  });
  const test = () => run(async () => {
    const res = await request<{latency_ms:number}>("/api/remote/llm/test", {});
    return "已连接模型服务，耗时 " + res.latency_ms + " 毫秒";
  });
  return (
    <Group title="日记摘要与模型服务" icon={Cloud}>
      <fieldset className="km-settings-body" disabled={busy}>
        <p className="km-setting-note">启用后，中枢可把当天的活动信息发送给所选服务生成摘要。请确认服务可信。</p>
        {!model ? <Action onClick={read}>读取中枢模型配置</Action> : <>
          <div className="km-setting-grid">
            <label>模型服务地址<input type="url" value={model.base_url} onChange={e => setModel({...model, base_url:e.target.value})} /></label>
            <label>模型名称<input value={model.model} onChange={e => setModel({...model, model:e.target.value})} /></label>
            <label>服务密钥<input type="password" autoComplete="new-password" value={apiKey}
              placeholder={model.has_api_key ? "已配置，留空保留" : "输入 API Key"} onChange={e => setApiKey(e.target.value)} /></label>
          </div>
          <div className="km-setting-line">
            <label><input type="checkbox" checked={model.enabled} onChange={e => setModel({...model, enabled:e.target.checked})} /> 启用模型服务</label>
            <Action primary onClick={save}>保存模型配置</Action>
            <Action onClick={test}>测试已保存的连接</Action>
          </div>
        </>}
        {feedback}
      </fieldset>
    </Group>
  );
}

interface MiView {
  screenshot?: string;
  screenshot_b64?: string;
  logged_in?: boolean;
  authorized?: boolean;
}

function HealthSettings() {
  const {busy, run, feedback} = useTask();
  const [open, setOpen] = useState(false);
  const [image, setImage] = useState("");
  const [notice, setNotice] = useState("");
  const session = useRef(0);
  const show = useCallback((view: MiView) => {
    if (view.logged_in || view.authorized) {
      setImage("");
      setNotice("已绑定小米运动健康");
      return;
    }
    const data = view.screenshot || (view.screenshot_b64 && "data:image/jpeg;base64," + view.screenshot_b64);
    if (!data || !/^data:image\/(png|jpe?g);base64,/i.test(data)) throw new Error("未获取到扫码画面，请重试");
    setImage(data);
    setNotice("请用手机扫描二维码。如需刷新，可直接点击画面中的刷新按钮。");
  }, []);
  const viewing = !!image;
  useEffect(() => {
    if (!viewing) return;
    let active = true;
    const stop = startVisiblePolling(async () => {
        const id = session.current;
        try {
          const result = await request<MiView>("/api/remote/mihealth/browser/view");
          if (active && id === session.current) show(result);
        } catch {
          if (active && id === session.current) {
            setImage("");
            setNotice("扫码画面已断开，请重新打开。");
          }
        }
      }, 2400);
    return () => { active = false; stop(); };
  }, [show, viewing]);
  const start = () => run(async () => {
    ++session.current;
    setNotice("");
    show(await request<MiView>("/api/remote/mihealth/browser/start", {mode:"qrcode", phone:""}));
    return "";
  });
  const status = () => run(async () => {
    const result = await request<{configured:boolean}>("/api/remote/mihealth/status");
    setNotice(result.configured ? "已绑定小米运动健康" : "尚未绑定");
    return "";
  });
  return (
    <Group title="小米运动健康" icon={Watch} onOpen={setOpen}>
      <fieldset disabled={busy} className="km-settings-body">
        <div className="km-setting-line">
          {viewing ? <Action onClick={() => { ++session.current; setImage(""); setNotice(""); }}>关闭扫码画面</Action> : <>
            <Action onClick={status}>查询绑定状态</Action>
            <Action onClick={start}>扫码绑定</Action>
            {open && <HealthSync days={30}/>}
          </>}
        </div>
        {notice && <p className="km-setting-note" role="status">{notice}</p>}
        {viewing && <img className="km-login-qr" src={image} alt="小米运动健康扫码登录"
          onClick={event => {
            if (busy) return;
            const el = event.currentTarget;
            const bounds = el.getBoundingClientRect();
            const x = (event.clientX - bounds.left) * el.naturalWidth / bounds.width;
            const y = (event.clientY - bounds.top) * el.naturalHeight / bounds.height;
            void run(async () => {
              ++session.current;
              show(await request<MiView>("/api/remote/mihealth/browser/click", {x, y}));
              return "";
            });
          }} />}
        {feedback}
      </fieldset>
    </Group>
  );
}

export function KnowMeSettings(props: CollectorProps) {
  const [config, setConfig] = useState<LifeConfig>();
  const [loading, setLoading] = useState(true);
  const [revision, setRevision] = useState(0);
  const [hubRevision, setHubRevision] = useState(0);
  useEffect(() => {
    let current = true;
    setLoading(true);
    request<{config: LifeConfig}>("/api/local/config")
      .then(data => { if (current) setConfig(data.config); })
      .catch(() => { if (current) setConfig(undefined); })
      .finally(() => { if (current) setLoading(false); });
    return () => { current = false; };
  }, [revision]);

  return (
    <section className="panel settings-group km-preferences" aria-labelledby="km-settings-heading">
      <h3 id="km-settings-heading">生活记录与同步</h3>
      <Group title="暂停与擦除" icon={ShieldCheck}><RecordingControls {...props} /></Group>
      {config ? <>
        <PrivacySettings config={config} state={props.state} />
        <SyncSettings config={config} {...props} onChange={() => setHubRevision(r => r + 1)} />
        <StorageSettings config={config} />
        <HealthSettings key={"mi-" + hubRevision} />
        <ModelSettings key={"llm-" + hubRevision} />
      </> : (
        <div className="km-setting-line km-unavailable">
          {loading ? "正在读取生活记录设置…" : <>
            <span>暂时无法读取生活记录设置</span>
            <Action onClick={() => setRevision(r => r + 1)}>重新读取</Action>
          </>}
        </div>
      )}
    </section>
  );
}
