import { useState } from "react";
import type { DurationFormat } from "../i18n";
import { Action, Blank, Fold, Hours, Panel, Readings, Switches, request, useRead } from "./common";
import { consecutive, duration, groupUsage, hour, label, makeModel, spanText, union, type LocalDay, type RemoteDay, type Usage } from "./day";

type Props = {date: string; local?: LocalDay; remote?: RemoteDay; format: DurationFormat; websites: boolean};
function pageName(row: Usage) { return row.win_title || row.url_domain || "无标题"; }
function historyName(row: Usage) { return [row.app_id, row.page_url, pageName(row)].join("\n"); }

export function Screens({ date, local, remote, websites, format }: Props) {
  const [tab, setTab] = useState<"phone" | "pc" | "both">("phone");
  const [search, setSearch] = useState("");
  const [selected, pick] = useState<number | null>(null);
  const [view, setView] = useState<"rank" | "time">("rank");
  const { value: status } = useRead<{browser_ext?:{ connected: boolean; browser?:string }}>(
    websites ? "/api/local/state?hud=1" : undefined, true);
  const { pcTl, phoneTl, dStart } = makeModel(date, local, remote);
  const sites = local?.websites || [];
  const pc = pcTl.map(row => ({ ...row, app_name: row.app_name || row.exe || row.app_id }));
  const rows = websites ? pc.filter(s => s.url_domain) : tab === "phone" ? phoneTl : tab === "pc" ? pc : [...phoneTl, ...pc];
  const pcRows = new Set<Usage>(pc);
  const appName = (row: Usage) => websites ? row.url_domain! :
    (tab === "both" ? pcRows.has(row) ? "电脑 · " : "手机 · " : "") + label({ ...row, url_domain: undefined });
  const needle = search.trim().toLowerCase();
  const filtered = rows.filter(r => [appName(r), r.win_title, r.page_url, r.app_id].join(" ").toLowerCase().includes(needle));
  const start = dStart + (selected ?? 0) * hour;
  const end = start + (selected == null ? 24 : 1) * hour;
  const scoped = filtered.filter(s => s.start_ms < end && s.end_ms > start).map(s =>
    ({...s, name: appName(s), start_ms:Math.max(s.start_ms, start), end_ms:Math.min(s.end_ms, end)}));
  const groups = groupUsage(scoped, row => (row as typeof scoped[number]).name);
  const history = consecutive(scoped, historyName).reverse();
  const sum = union(scoped);
  const show = (ms: number) => duration(ms, format);
  return <>
    <Readings values={websites ? [
      ["网页时间", show(union(rows))],
      ["访问网站", sites.length + " 个"],
      ["访问次数", sites.reduce((v, s) => v + s.visits_count, 0) + " 次"],
      ["浏览器扩展", status?.browser_ext?.connected ? "已连接" : "未连接", status?.browser_ext?.browser || "未连接时根据窗口标题识别"]
    ] : [
      ["手机使用", remote ? show(union(phoneTl)) : "—"],
      ["应用数量", remote ? groupUsage(phoneTl, r => r.app_id || label(r)).length + " 款" : "—"],
      ["电脑前台", (remote || local) ? show(union(pcTl)) : "—"],
      ["双端合计", remote ? show(union([...pcTl, ...phoneTl])) : "—", "重叠时段只计一次"]
    ]} />
    <div className="km-row">
      <input type="search" className="km-input" aria-label={websites ? "搜索网站" : "搜索应用"}
        placeholder={websites ? "搜索域名、标题或网址" : "搜索应用名称或包名"} value={search}
        onChange={event => setSearch(event.target.value)} />
      {websites ? <Action onClick={() => request("/api/local/open_path", { target:"browser_ext_dir" })}>打开扩展目录</Action>
        : <Switches options={{phone:"手机",pc:"电脑",both:"双端"}} value={tab} label="设备"
          onChange={next => { setTab(next); pick(null); }} />}
    </div>
    <Hours rows={filtered} start={dStart} selected={selected} pick={pick} />
    <Panel title={websites ? "网站使用" : "应用使用"} actions={<>
      <small>{groups.length} 项 · {duration(sum)}</small>
      <Switches options={{rank:"排行",time:"时间轴"}} value={view} onChange={setView} label="明细视图" />
    </>}>
      {!groups.length ? <Blank>{search || selected != null ? "没有符合条件的记录" : websites
        ? "暂无网页记录。可在 Chrome 的扩展管理中加载本机扩展目录。" : "暂无使用记录"}</Blank>
      : view === "time" ? history.map((s, i) => <div key={i} className="km-row km-session">
        <small>{spanText(s)}</small><div><span>{(s as typeof scoped[number]).name}</span>
          {s.win_title && <small>{s.win_title}</small>}</div><b>{duration(s.end_ms - s.start_ms)}</b>
      </div>)
      : groups.map(group => {
        const info = websites ? sites.find(site => site.domain === group.name) : undefined;
        const sessions = consecutive(group.spans, historyName);
        const count = info && selected === null && !needle ? info.visits_count + " 次访问" : sessions.length + " 段";
        return <div className="km-ranked" key={group.name}>
          <Fold name={group.name} value={duration(group.total)} detail={count + " · " + Math.round(group.total / sum * 100) + "%"}>
            {info && <div className="km-row"><small>{info.browsers?.join(" · ")}</small>
              <Action onClick={() => request("/api/local/blacklist_domain_add", { domain:group.name })}
                done="已加入排除列表">停止记录此网站</Action></div>}
            {websites ? groupUsage(group.spans, row => [pageName(row), row.page_url].join("\n")).map(page =>
              <div key={page.name} className="km-row">
                <div>{pageName(page.spans[0])}<small>{page.spans[0].page_url}</small></div><b>{duration(page.total)}</b>
              </div>) : sessions.map((s, index) => <div className="km-row" key={index}>
                <small>{spanText(s)}</small><span>{s.win_title || s.app_id}</span><b>{duration(s.end_ms - s.start_ms)}</b>
              </div>)}
          </Fold>
          <i style={{width: group.total / groups[0].total * 100 + "%"}} />
        </div>;
      })}
    </Panel>
  </>;
}
