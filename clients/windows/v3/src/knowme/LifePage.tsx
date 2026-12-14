import type { DurationFormat } from "../i18n";
import { formatLocalDate } from "../statisticsRange";
import { useRead } from "./common";
import type { LifeSection, LocalDay, RemoteDay } from "./day";
import { Health } from "./Health";
import { Journal } from "./Journal";
import { Review } from "./Review";
import { Screens } from "./Screens";
import { Footprints } from "./Footprints";
import "./life.css";

type PageProps = {
  page: LifeSection; date: string; durationFormat?: DurationFormat; onNavigate?: (page: LifeSection) => void;
};

function Records({ page, date, durationFormat: format = "hours_minutes", onNavigate }: PageProps) {
  const today = date === formatLocalDate(new Date());
  const local = useRead<LocalDay>(["life", "mobile", "websites"].includes(page) ?
    "/api/local/pc_day?date=" + date : undefined, today);
  const remote = useRead<RemoteDay>(page !== "websites" ? "/api/remote/day/" + date : undefined, today && page !== "map");
  const props = { local: local.value, remote: remote.value, date, format };
  return <>
    {[[local, "电脑记录"], [remote, "私人服务器"]].map(([source, name]) => {
      if (typeof source === "string" || typeof name !== "string" || !source.error) return null;
      return <div key={name} className="km-row warning" role="alert">
        <span>{name}暂不可用。{source.error}{source.value && " · 显示上次读取的数据"}</span>
        <button className="button" disabled={source.pending} onClick={source.reload}>重试</button></div>;
    })}
    {!local.value && !remote.value && (local.pending || remote.pending) ?
      <p className="empty-state" role="status">正在读取记录…</p> :
      page === "life" ? <Review {...props} go={onNavigate} /> :
      page === "health" ? <Health {...props} reload={remote.reload} /> :
      page === "map" ? <Footprints {...props} reload={remote.reload}/> :
      <Screens {...props} websites={page === "websites"} />}
  </>;
}

export function LifePage(props: PageProps) {
  const { date, page } = props;
  return <main key={page + date} className="km-page" id={page + "-content"}>
    {page === "journal" ? <Journal date={date} /> : <Records {...props} />}
  </main>;
}
