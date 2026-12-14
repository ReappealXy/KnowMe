"""Local-only evidence of reading, playback and XInput activity.

Annotations can overlap. They neither create foreground events nor increase
screen time. Checkpoints extend a single interval until its observed app changes.
"""
from datetime import datetime, timedelta
import sqlite3
from contextlib import closing


class ActivityAnnotations:
    def __init__(self, db_path):
        self.db_path = db_path
        self.active = {}
        self.pending = {}
        self.saved_at = 0
        with closing(sqlite3.connect(db_path)) as conn, conn:
            conn.execute("""CREATE TABLE IF NOT EXISTS pc_annotations (
                kind TEXT NOT NULL, exe TEXT NOT NULL, app_name TEXT NOT NULL,
                start_ms INTEGER NOT NULL, end_ms INTEGER NOT NULL,
                PRIMARY KEY(kind, start_ms), CHECK (end_ms > start_ms))""")
            conn.execute("CREATE INDEX IF NOT EXISTS ix_annotations_end ON pc_annotations(end_ms)")

    def observe(self, kind, app):
        self.pending[kind] = app[:2]

    def tick(self, now, *, stop=False):
        observed = {} if stop else self.pending
        self.pending = {}
        checkpoint = now - self.saved_at >= 15000
        if checkpoint or any(observed.get(kind) != app for kind, (app, _) in self.active.items()):
            rows = [(kind, *app, start, now) for kind, (app, start) in self.active.items() if start < now]
            if rows:
                with closing(sqlite3.connect(self.db_path)) as conn, conn:
                    conn.executemany("""INSERT OR REPLACE INTO pc_annotations
                         (kind, exe, app_name, start_ms, end_ms) VALUES (?, ?, ?, ?, ?)""", rows)
            self.saved_at = now
        self.active = {
            kind: (app, self.active[kind][1] if kind in self.active and self.active[kind][0] == app else now)
            for kind, app in observed.items()
        }

    def trim(self, conn, cutoff):
        """Clip live and committed annotations together with foreground erasure."""
        for kind, (app, start) in self.active.items():
            if start < cutoff:
                conn.execute("INSERT OR REPLACE INTO pc_annotations VALUES (?,?,?,?,?)",
                             (kind, *app, start, cutoff))
        conn.execute("DELETE FROM pc_annotations WHERE start_ms >= ?", (cutoff,))
        conn.execute("UPDATE pc_annotations SET end_ms = ? WHERE end_ms > ?", (cutoff, cutoff))
        self.active.clear()
        self.pending.clear()

    def live(self):
        return [dict(kind=kind, exe=exe, app_name=name, start_ms=start)
                for kind, ((exe, name), start) in self.active.items()]

    def day(self, date, now):
        midnight = datetime.strptime(date, "%Y-%m-%d")
        lo = int(midnight.timestamp() * 1000)
        hi = int((midnight + timedelta(days=1)).timestamp() * 1000)
        with closing(sqlite3.connect(self.db_path)) as conn, conn:
            rows = conn.execute("""SELECT kind, exe, app_name, start_ms, end_ms
                FROM pc_annotations WHERE start_ms < ? AND end_ms > ?""", (hi, lo)).fetchall()
        rows.extend((kind, *app, start, now) for kind, (app, start) in self.active.items())
        spans = {}
        for kind, exe, name, start, end in rows:
            start, end = max(lo, start), min(hi, end)
            if end > start:
                # The currently observed span may already have a checkpoint.
                spans[kind, start] = dict(kind=kind, exe=exe, app_name=name,
                                          start_ms=start, end_ms=end, duration_ms=end - start)
        return sorted(spans.values(), key=lambda row: row["start_ms"])
