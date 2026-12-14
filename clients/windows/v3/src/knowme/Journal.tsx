import { useEffect, useRef, useState } from "react";
import { Action, Panel, reason, request } from "./common";

type Entry = { handwritten: string; revision: string; auto_block?: string; file_path?: string };
type Draft = { text: string; base_revision: string };
const draftKey = (day: string) => "knowme_journal_draft_v1:" + day;
const memory = new Map<string, Draft>();

function draftFor(date: string): Draft | undefined {
  try {
    const d = memory.get(date) || JSON.parse(localStorage.getItem(draftKey(date)) || "null");
    return typeof d?.text === "string" ? d : undefined;
  } catch { return memory.get(date); }
}

function keep(date: string, draft?: Draft) {
  if (draft) memory.set(date, draft);
  else memory.delete(date);
  try {
    if (draft) localStorage.setItem(draftKey(date), JSON.stringify(draft));
    else localStorage.removeItem(draftKey(date));
    return true;
  } catch { return false; }
}

export function Journal({ date }: {date: string}) {
  const [entry, setEntry] = useState<Entry>();
  const [text, setText] = useState("");
  const [revision, setRevision] = useState("");
  const [busy, setBusy] = useState(true);
  const [message, setMessage] = useState("");
  const [compare, setCompare] = useState(false);
  const active = useRef(0);
  const conflict = !!entry && revision !== entry.revision;
  const dirty = text !== (entry?.handwritten || "");
  const read = async () => {
    const ticket = ++active.current;
    setBusy(true);
    try {
      const data = await request<Entry>("/api/local/journal?date=" + date);
      if (active.current !== ticket) return;
      if (!data.revision) throw new Error("未取得文件版本，已暂停写入");
      const draft = draftFor(date);
      const changed = draft && draft.text !== data.handwritten;
      setEntry(data);
      setText(changed ? draft.text : data.handwritten || "");
      setRevision(changed ? draft.base_revision : data.revision);
      setMessage(changed ? "已恢复本机草稿" : "");
      setCompare(!!changed && draft.base_revision !== data.revision);
      if (!changed && draft) keep(date);
    } catch (error) {
      if (active.current !== ticket) return;
      setEntry(undefined);
      const draft = draftFor(date);
      setText(draft?.text || "");
      setRevision(draft?.base_revision || "");
      setMessage("读取失败，暂时只保留草稿。" + reason(error));
    } finally { if (active.current === ticket) setBusy(false); }
  };
  useEffect(() => { void read(); return () => { active.current++; }; }, [date]);

  const change = (next: string, base = revision) => {
    const saved = keep(date, next !== entry?.handwritten ? {text:next, base_revision:base} : undefined);
    setText(next);
    setRevision(base);
    setMessage(saved ? (next !== entry?.handwritten ? "草稿已保留在本机" : "") : "草稿仅保存在内存中，关闭前请保存文件");
  };
  const save = async () => {
    if (!entry || busy || conflict || !dirty) return;
    const ticket = ++active.current;
    setBusy(true);
    try {
      const saved = await request<Entry>("/api/local/journal", {
        date, handwritten:text, expected_revision:revision, auto_block:entry.auto_block || ""
      });
      if (draftFor(date)?.text === text) keep(date);
      if (ticket !== active.current) return;
      setEntry({ ...entry, ...saved, handwritten:saved.handwritten ?? text });
      setText(saved.handwritten ?? text);
      setRevision(saved.revision);
      setMessage("手写内容已保存");
    } catch (error) {
      if (ticket !== active.current) return;
      await read();
      setMessage("保存失败，草稿已保留。" + reason(error));
    } finally { if (ticket === active.current) setBusy(false); }
  };
  return <>
    <div className="km-row">
      <span role="status">{busy ? "正在处理…" : message || entry?.file_path}</span>
      <div className="km-actions">
        <Action onClick={() => request("/api/local/open_path", {target:"journal_dir"})}>打开目录</Action>
        <button className="button" disabled={busy} onClick={read}>刷新摘要</button>
        <button className="button button-primary" disabled={!entry || busy || !dirty || conflict} onClick={save}>保存日记</button>
      </div>
    </div>
    {conflict && <div role="alert" className="warning">日记文件已被修改。先对照文件与草稿，再决定保留的内容。
      <div className="km-actions">
        <button className="button" onClick={() => setCompare(!compare)}>{compare ? "查看摘要" : "对照文件"}</button>
        <button className="button" onClick={() => { change(text, entry.revision); setCompare(false); }}>已核对，保留编辑区内容</button>
      </div>
    </div>}
    <div className="km-journal">
      <Panel title={compare ? "当前文件 · 手写区" : "自动摘要"} actions={<small>只读</small>}>
        <pre className="paper">{compare ? entry?.handwritten || "手写区为空" :
          entry?.auto_block?.replace(/<!-- KNOWME:AUTO:(START|END) -->/g, "").trim() || "暂无摘要。连接私人服务器后刷新。"}</pre>
      </Panel>
      <Panel title="手写日记" actions={<small>Markdown · {text.length} 字 · Ctrl + S 保存</small>}>
        <textarea aria-label="手写日记" spellCheck={false} disabled={busy} value={text}
          onChange={e => change(e.target.value)} placeholder="写下今天想记住的事…"
          onKeyDown={event => {
            if (event.ctrlKey && event.key.toLowerCase() === "s") {
              event.preventDefault(); event.stopPropagation(); void save();
            }
          }} />
      </Panel>
    </div>
  </>;
}
