"""Shared journal operations for the editor and the background refresher."""
import hashlib
import os
import tempfile
from datetime import date
from pathlib import Path
from threading import RLock

START, END = "<!-- KNOWME:AUTO:START -->", "<!-- KNOWME:AUTO:END -->"
LOCK = RLock()


def atomic_text(path: Path, text: str):
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = tempfile.NamedTemporaryFile(mode="w", encoding="utf-8", dir=path.parent, delete=False, newline="")
    try:
        with tmp:
            tmp.write(text)
            tmp.flush()
            os.fsync(tmp.fileno())
        os.replace(tmp.name, path)
    finally:
        Path(tmp.name).unlink(missing_ok=True)


def split(text, day):
    start, end = text.find(START), text.find(END)
    if (start >= 0 or end >= 0) and (not 0 <= start < end or text.count(START) != 1 or text.count(END) != 1):
        raise ValueError("日志自动摘要标记不完整，请先检查原文件")
    auto = text[start:end + len(END)] if start >= 0 else ""
    manual = text.replace(auto, "", 1) if auto else text
    first, _, rest = manual.partition("\n")
    if first.startswith("# "):
        return first, rest.strip("\n"), auto
    return f"# {day} 个人记忆日志", manual.strip("\n"), auto


def inspect_file(folder, day, remote=None):
    path = Path(folder) / (date.fromisoformat(day).isoformat() + ".md")
    remote = remote or {}
    with LOCK:
        exists = path.is_file()
        # Mobile notes have a separate editor and revision. Only the summary is shared.
        text = path.read_text(encoding="utf-8") if exists else ""
    header, notes, auto = split(text, day)
    # Auto-only changes do not conflict with drafts.
    revision = hashlib.sha256((header + "\n" + notes).encode("utf-8")).hexdigest() if exists else "missing"
    return dict(ok=True, date=day, file_path=str(path), has_local_file=exists,
                journal_dir=str(folder), handwritten=notes, revision=revision, header=header,
                auto_block=remote.get("auto_block") or auto)


def save(folder, day, notes, revision, auto=""):
    with LOCK:
        curr = inspect_file(folder, day)
        if curr["revision"] != revision:
            return dict(ok=False, conflict=True, error="文件已被修改，草稿已保留，请核对后再保存")
        if START in notes or END in notes:
            raise ValueError("手写区不能包含系统的自动摘要标记")
        block = curr["auto_block"] or auto
        if block and split(block, day)[2] != block:
            raise ValueError("自动摘要格式异常")
        text = "\n\n".join(x for x in (curr["header"], block, notes.strip("\n")) if x) + "\n"
        atomic_text(Path(curr["file_path"]), text)
        return inspect_file(folder, day)


def refresh(folder, day, data):
    block = data.get("auto_block") or ""
    if not block or split(block, day)[2] != block:
        raise ValueError("自动摘要格式异常")
    with LOCK:
        path = Path(folder) / (date.fromisoformat(day).isoformat() + ".md")
        if path.is_file():
            text = path.read_text(encoding="utf-8")
            old = split(text, day)[2]
            if old:
                text = text.replace(old, block, 1)
            else:
                first, _, rest = text.partition("\n")
                text = (first + "\n\n" + block + "\n\n" + rest if first.startswith("# ")
                        else text.rstrip("\n") + "\n\n" + block + "\n")
        else:
            text = f"# {day} 个人记忆日志\n\n{block}\n"
        atomic_text(path, text)
        return path
