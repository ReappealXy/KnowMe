import { useEffect, useState, type ReactNode } from "react";
import { km } from "../km";
import { startVisiblePolling } from "../visiblePolling";
import { duration, hour, hourly, type Span } from "./day";

type State<T> = { value?: T; error?: string; pending: boolean };
export const reason = (error: unknown) => error instanceof Error ? error.message : String(error);
export async function request<T>(path: string, body?: object): Promise<T> {
  const result = await km<T & { ok?: boolean; error?: string }>(path, body);
  if (!result || result.ok === false) throw new Error(result?.error || "连接未就绪");
  return result;
}

// Persistent views can change paths without a remount. Never present data under the wrong date.
export function useRead<T>(path?: string, poll = false, paused = false) {
  const [state, setState] = useState<State<T> & {path?:string}>({ path, pending: !!path });
  const [version, setVersion] = useState(0);
  useEffect(() => {
    if (!path || paused) return;
    let live = true;
    const read = async () => {
      try {
        const value = await request<T>(path);
        if (live) setState({ path, value, pending: false });
      } catch (error) {
        if (live) setState(prev => ({ ...prev, error: reason(error), pending: false }));
      }
    };
    setState(prev => prev.path === path ? { ...prev, pending: true } : { path, pending: true });
    const stop = poll ? startVisiblePolling(read, 30_000) : void read();
    return () => { live = false; stop?.(); };
  }, [path, version, poll, paused]);
  const current: State<T> = state.path === path ? state : {pending: !!path};
  return { ...current, reload: () => setVersion(v => v + 1) };
}

export function Panel({ title, actions, children }: {title: string; actions?: ReactNode; children: ReactNode}) {
  return <section className="panel km-panel" aria-label={title}>
    <div className="panel-head"><h2>{title}</h2>{actions && <div className="km-actions">{actions}</div>}</div>
    <div className="km-body">{children}</div>
  </section>;
}

export function Readings({ values }: { values: Array<[string, string, string?]> }) {
  return <section className="readout" aria-label="当日摘要">
    <div className="paper km-readings">
      {values.map(([name, value, note]) => <div key={name}>
        <p>{name}</p><strong title={value}>{value}</strong>{note && <small>{note}</small>}
      </div>)}
    </div>
  </section>;
}

export function Switches<T extends string>({ options, value, onChange, label }: {
  options: Record<T, string>; value: T; onChange: (t: T) => void; label: string;
}) {
  return <div role="group" aria-label={label} className="km-switch">
    {(Object.keys(options) as T[]).map(key => <button type="button" key={key} aria-pressed={value === key}
      onClick={() => onChange(key)}>{options[key]}</button>)}
  </div>;
}

export function Action({ onClick, children, done, disabled }: {
  onClick: () => Promise<unknown>; children: ReactNode; done?: string; disabled?: boolean;
}) {
  const [working, setWorking] = useState(false);
  const [note, setNote] = useState("");
  return <>
    <button className="button" disabled={working || disabled} onClick={async () => {
      setNote(""); setWorking(true);
      try { await onClick(); setNote(done || ""); } catch (error) { setNote(reason(error)); }
      finally { setWorking(false); }
    }}>{working ? "处理中…" : children}</button>
    {note && <small role="status">{note}</small>}
  </>;
}

export function Hours({ rows, start, selected, pick }: {
  rows: Span[]; start: number; selected: number | null; pick: (v: number | null) => void;
}) {
  const bars = hourly(rows, start);
  return <Panel title="分时使用" actions={<>
    <small>{selected !== null ? selected + " 时 · " + duration(bars[selected]) : "选择一小时查看明细"}</small>
    {selected !== null && <button className="panel-link" onClick={() => pick(null)}>全天</button>}
  </>}>
    <div className="km-hours">
      {bars.map((ms, i) => <button key={i} aria-pressed={selected === i}
        title={i + " 时 · " + duration(ms)} aria-label={i + " 时 · " + duration(ms)}
        onClick={() => pick(i === selected ? null : i)}>
        <span><i style={{height: ms ? "max(2px, " + (ms / hour * 100) + "%)" : 0}} /></span>
        <small>{String(i).padStart(2, "0")}</small>
      </button>)}
    </div>
  </Panel>;
}

export function Fold({ name, value, detail, children }: {
  name: string; value: string; detail?: string; children: ReactNode;
}) {
  return <details className="km-fold">
    <summary><span>{name}</span>{detail && <small>{detail}</small>}<b>{value}</b></summary>
    <div>{children}</div>
  </details>;
}

export function Blank({ children }: {children: ReactNode}) {
  return <div className="empty-state">{children}</div>;
}
