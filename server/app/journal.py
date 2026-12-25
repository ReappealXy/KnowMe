from __future__ import annotations

import hashlib
import os
import tempfile
from contextlib import contextmanager
from datetime import date, datetime
from pathlib import Path
from typing import Any, Dict, Iterator, List, Optional

from .schemas import get_tz

AUTO_START = "<!-- KNOWME:AUTO:START -->"
AUTO_END = "<!-- KNOWME:AUTO:END -->"
WEEKDAYS_CN = ("周一", "周二", "周三", "周四", "周五", "周六", "周日")
MODE_CN = {"vehicle": "乘车/驾车", "bike": "骑行/电动车", "walk": "步行"}


def _fmt_hm(ms: Optional[int], tz_name: str) -> str:
    if not ms:
        return "--:--"
    return datetime.fromtimestamp(ms / 1000.0, tz=get_tz(tz_name)).strftime("%H:%M")


def _fmt_dur_ms(ms: int) -> str:
    if ms <= 0:
        return "0 分钟"
    total_m = max(1, round(ms / 60000))
    h, m = divmod(total_m, 60)
    if h > 0 and m > 0:
        return f"{h} 小时 {m} 分"
    if h > 0:
        return f"{h} 小时"
    return f"{m} 分钟"


def _fmt_dur_sec(sec: int) -> str:
    return _fmt_dur_ms(sec * 1000)


def render_knowme_auto_block(day_view: Dict[str, Any], tz_name: str = "Asia/Shanghai") -> str:
    """Render the deterministic telemetry markdown block enclosed in KNOWME:AUTO markers."""
    lines: List[str] = [AUTO_START, "## 今日全维度客观档案（KnowMe 自动同步）", ""]

    # 1) Sleep & Health
    sleeps = day_view.get("sleep") or []
    hs = day_view.get("health_summary") or {}
    workouts = day_view.get("workouts") or []
    lines.append("### 1. 睡眠、生理与运动")
    if sleeps:
        for sl in sleeps:
            tag = "午睡/小憩" if sl.get("is_nap") else "夜间主睡眠"
            bed = _fmt_hm(sl.get("bed_ms"), tz_name)
            wake = _fmt_hm(sl.get("wake_ms"), tz_name)
            tot = _fmt_dur_ms(int(sl.get("total_min") or 0) * 60000)
            stages = ""
            if sl.get("deep_min") or sl.get("light_min") or sl.get("rem_min"):
                stages = f"（深睡 {sl.get('deep_min', 0)}m / 浅睡 {sl.get('light_min', 0)}m / REM {sl.get('rem_min', 0)}m）"
            lines.append(f"- **{tag}**：{bed} – {wake}，共 {tot}{stages}")
    else:
        lines.append("- **睡眠**：暂无手环睡眠记录")

    phys_parts = []
    if hs.get("steps") is not None:
        phys_parts.append(f"步数 {hs['steps']} 步")
    if hs.get("calories_kcal") is not None:
        phys_parts.append(f"热量 {hs['calories_kcal']} kcal")
    if hs.get("intensity_min") is not None:
        phys_parts.append(f"中高强度 {hs['intensity_min']} 分钟")
    if hs.get("valid_stand_hours") is not None:
        phys_parts.append(f"有效站立 {hs['valid_stand_hours']} 次")
    if hs.get("hr_avg") is not None:
        rhr = f"，静息 {hs['resting_hr']}" if hs.get("resting_hr") else ""
        phys_parts.append(f"均心率 {hs['hr_avg']} bpm（{hs.get('hr_min')}~{hs.get('hr_max')}{rhr}）")
    if hs.get("stress_avg") is not None:
        phys_parts.append(f"均压力 {hs['stress_avg']}")
    if hs.get("spo2_avg") is not None:
        phys_parts.append(f"血氧 {hs['spo2_avg']}%")
    if hs.get("weight_kg") is not None:
        phys_parts.append(f"体重 {hs['weight_kg']:.2f} kg")
    if hs.get("headset_min") is not None:
        phys_parts.append(f"耳机听音 {_fmt_dur_ms(int(hs['headset_min']) * 60000)}")
    if hs.get("vitality_7d") is not None:
        phys_parts.append(f"7日元气值 {hs['vitality_7d']}")
    if phys_parts:
        lines.append("- **生理指标**：" + " · ".join(phys_parts))

    for w in workouts:
        w_tr = f"{_fmt_hm(w.get('start_ms'), tz_name)} – {_fmt_hm(w.get('end_ms'), tz_name)}"
        dist = f" · {(float(w['distance_m']) / 1000.0):.2f} km" if w.get("distance_m") else ""
        kcal = f" · {round(float(w['calories_kcal']))} kcal" if w.get("calories_kcal") else ""
        hr = f" · 均心率 {w['avg_hr']} bpm" if w.get("avg_hr") else ""
        lines.append(
            f"- **专项运动（{w.get('sport_name')}）**：{w_tr}（{_fmt_dur_sec(int(w.get('duration_s') or 0))}{dist}{kcal}{hr}）"
        )
    lines.append("")

    # 2) Spatial Trajectory & Stays
    segs = day_view.get("spatial_segments") or []
    totals = day_view.get("totals") or {}
    km_total = (float(totals.get("trip_distance_m") or 0.0)) / 1000.0
    lines.append(f"### 2. 空间足迹与停留（有效出行 {km_total:.2f} km）")
    if segs:
        lines.append("| 时段 | 状态 / 地点 | 时长 / 里程 |")
        lines.append("|---|---|---|")
        for s in segs:
            tr = f"{_fmt_hm(s.get('start_ms'), tz_name)} – {_fmt_hm(s.get('end_ms'), tz_name)}"
            st = s.get("seg_type")
            if st in ("stay", "brief_stop"):
                nm = s.get("place_name") or "未知停留点"
                lines.append(f"| {tr} | 📍 {nm} | 停留 {_fmt_dur_sec(int(s.get('duration_s') or 0))} |")
            elif st == "trip":
                md = MODE_CN.get(s.get("mode_guess") or "", "移动")
                dkm = (float(s.get("distance_m") or 0.0)) / 1000.0
                lines.append(f"| {tr} | 🛣️ {md} | {dkm:.2f} km（{_fmt_dur_sec(int(s.get('duration_s') or 0))}） |")
            else:
                lines.append(f"| {tr} | ⚪ 静默省电/信号缺口 | {_fmt_dur_sec(int(s.get('duration_s') or 0))} |")
    else:
        lines.append("- 当日暂无空间轨迹记录。")
    lines.append("")

    # 3) Screen Usage (Phone + PC Union)
    lines.append(
        f"### 3. 数字屏幕活跃（跨端去重并集 {_fmt_dur_ms(int(totals.get('combined_screen_union_ms') or 0))}）"
    )
    su = day_view.get("screen_usage") or {}
    phone_top = su.get("phone_top_apps") or []
    pc_top = su.get("pc_top_apps") or []
    if phone_top:
        p_items = [f"{a['app_name']}（{_fmt_dur_ms(int(a['duration_ms']))}）" for a in phone_top[:6]]
        lines.append(
            f"- **手机端（共 {_fmt_dur_ms(int(totals.get('phone_active_ms') or 0))}）**：" + "、".join(p_items)
        )
    else:
        lines.append("- **手机端**：暂无记录")

    if pc_top:
        c_items = [f"{a['app_name']}（{_fmt_dur_ms(int(a['duration_ms']))}）" for a in pc_top[:6]]
        lines.append(
            f"- **电脑端（共 {_fmt_dur_ms(int(totals.get('pc_active_ms') or 0))}）**：" + "、".join(c_items)
        )
    else:
        lines.append("- **电脑端**：暂无记录")

    lines.append(AUTO_END)
    return "\n".join(lines)


def merge_journal_markdown(
    local_date: str,
    auto_block: str,
    existing_text: Optional[str] = None,
) -> str:
    """Merge auto_block into existing journal markdown without touching any handwritten sections."""
    dt = datetime.strptime(local_date, "%Y-%m-%d")
    wd = WEEKDAYS_CN[dt.weekday()]
    title_line = f"# {local_date}（{wd}）"

    if not existing_text or not existing_text.strip():
        return (
            f"{title_line}\n\n"
            f"{auto_block}\n\n"
            "## 三行\n\n"
            "- ① 今天干了啥：\n"
            "- ② 卡在哪一步：\n"
            "- ③ 心情（一个词）：\n\n"
            "---\n\n"
            "## 我想说的\n\n"
            "\n"
        )

    i_start = existing_text.find(AUTO_START)
    i_end = existing_text.find(AUTO_END)
    if 0 <= i_start < i_end:
        before = existing_text[:i_start].rstrip("\n")
        after = existing_text[i_end + len(AUTO_END) :].lstrip("\n")
        return f"{before}\n\n{auto_block}\n\n{after}"

    # Existing handwritten file without markers yet: insert auto_block right below `# Title`
    lines = existing_text.splitlines()
    if lines and lines[0].startswith("# "):
        head = lines[0]
        rest = "\n".join(lines[1:]).lstrip("\n")
        return f"{head}\n\n{auto_block}\n\n{rest}"
    return f"{title_line}\n\n{auto_block}\n\n{existing_text}"


class JournalConflict(Exception):
    pass


@contextmanager
def _journal_lock(journal_dir: Path) -> Iterator[None]:
    """The public phone service and the private desktop service are separate processes."""
    journal_dir.mkdir(parents=True, exist_ok=True)
    with (journal_dir / ".journal.lock").open("a+b") as lock:
        if os.name == "nt":
            import msvcrt
            lock.seek(0)
            msvcrt.locking(lock.fileno(), msvcrt.LK_LOCK, 1)
        else:
            import fcntl
            fcntl.flock(lock, fcntl.LOCK_EX)
        yield  # Closing the descriptor releases the lock on either platform.


def _replace_text(target: Path, text: str) -> None:
    tmp = tempfile.NamedTemporaryFile(mode="w", dir=target.parent, encoding="utf-8", delete=False)
    try:
        with tmp:
            tmp.write(text)
            tmp.flush()
            os.fsync(tmp.fileno())
        os.replace(tmp.name, target)
    finally:
        Path(tmp.name).unlink(missing_ok=True)


def _journal_parts(text: str, local_date: str) -> tuple[str, str, str]:
    """Revision covers the user's text and title, never the refreshed telemetry."""
    if AUTO_START in text or AUTO_END in text:
        if text.count(AUTO_START) != 1 or text.count(AUTO_END) != 1 or text.index(AUTO_START) > text.index(AUTO_END):
            raise JournalConflict("Invalid automatic section")
        text = text[:text.index(AUTO_START)] + text[text.index(AUTO_END) + len(AUTO_END):]
    header, _, notes = text.partition("\n")
    if not header.startswith("# "):
        header, notes = f"# {local_date} 个人记忆档案", text
    notes = notes.strip("\n")
    revision = hashlib.sha256(f"{header}\n{notes}".encode()).hexdigest()
    return header, notes, revision


def journal_entry(
    journal_dir: Path,
    local_date: str,
    day_view: Dict[str, Any],
    tz_name: str,
    *,
    handwritten: Optional[str] = None,
    expected_revision: Optional[str] = None,
    refresh: bool = False,
) -> Dict[str, Any]:
    """Read or compare-and-swap one journal. Read-only phones never create a diary entry."""
    target = journal_dir / f"{date.fromisoformat(local_date).isoformat()}.md"
    auto_block = render_knowme_auto_block(day_view, tz_name=tz_name)
    if auto_block.count(AUTO_START) != 1 or auto_block.count(AUTO_END) != 1:
        raise JournalConflict("Invalid automatic section")
    with _journal_lock(journal_dir):
        if target.is_symlink():
            raise JournalConflict("Linked journal cannot be edited")
        exists = target.is_file()
        markdown = target.read_text(encoding="utf-8") if exists else ""
        header, notes, revision = _journal_parts(markdown, local_date)
        if not exists:
            revision = "missing"
        if handwritten is not None:
            if expected_revision is not None and expected_revision != revision:
                raise JournalConflict("Journal changed")
            if AUTO_START in handwritten or AUTO_END in handwritten:
                raise ValueError("Reserved automatic section marker")
            notes = handwritten.strip("\n")
            markdown = "\n\n".join(p for p in (header, auto_block, notes) if p) + "\n"
        elif refresh:
            markdown = merge_journal_markdown(local_date, auto_block, existing_text=markdown)
        if handwritten is not None or refresh:
            _, notes, revision = _journal_parts(markdown, local_date)
            _replace_text(target, markdown)
    return dict(ok=True, date=local_date, auto_block=auto_block, handwritten=notes,
                revision=revision, markdown=markdown)


def write_journal_file_safely(journal_dir: Path, local_date: str, day_view: Dict[str, Any], tz_name: str = "Asia/Shanghai") -> Path:
    journal_entry(journal_dir, local_date, day_view, tz_name, refresh=True)
    return journal_dir / f"{local_date}.md"
