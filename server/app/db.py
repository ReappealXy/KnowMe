from __future__ import annotations

import hashlib
import hmac
import json
import secrets
import sqlite3
import threading
import time
from contextlib import closing
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any, Dict, List, Optional, Set, Tuple

from .coords import ensure_gcj02, haversine_m
from .schemas import (
    IngestBatchRequest,
    IngestEvent,
    PlaceLabelCreate,
    StayOverrideCreate,
    local_day_bounds_ms,
    ms_to_local_date,
    split_interval_by_local_days,
)


IGNORED_PHONE_PACKAGES = frozenset({"com.xiaomi.subscreencenter", "com.android.systemui", "com.miui.home"})


class BatchConflictError(Exception):
    """Raised on HTTP 409 batch or event ID payload conflict."""


def _canonical_json(obj: Any) -> str:
    return json.dumps(obj, sort_keys=True, separators=(",", ":"), ensure_ascii=False)


def _sha256_hex(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def compute_intervals_union_ms(intervals: List[Tuple[int, int]]) -> int:
    """Compute exact union duration in ms of [start_ms, end_ms) intervals."""
    valid = sorted((s, e) for s, e in intervals if e > s)
    if not valid:
        return 0
    total = 0
    cur_s, cur_e = valid[0]
    for s, e in valid[1:]:
        if s <= cur_e:
            if e > cur_e:
                cur_e = e
        else:
            total += cur_e - cur_s
            cur_s, cur_e = s, e
    total += cur_e - cur_s
    return total


SCHEMA_SQL = """
CREATE TABLE IF NOT EXISTS raw_events (
    source_id       TEXT NOT NULL,
    event_id        TEXT NOT NULL,
    kind            TEXT NOT NULL,
    occurred_ms     INTEGER NOT NULL,
    received_ms     INTEGER NOT NULL,
    tz              TEXT NOT NULL DEFAULT 'Asia/Shanghai',
    source_seq      INTEGER,
    payload_json    TEXT NOT NULL CHECK (json_valid(payload_json)),
    event_sha256    TEXT NOT NULL,
    PRIMARY KEY (source_id, event_id)
);
CREATE INDEX IF NOT EXISTS idx_raw_time ON raw_events(occurred_ms);
CREATE INDEX IF NOT EXISTS idx_raw_kind ON raw_events(kind, occurred_ms);

CREATE TABLE IF NOT EXISTS batch_receipts (
    source_id       TEXT NOT NULL,
    batch_id        TEXT NOT NULL,
    request_sha256  TEXT NOT NULL,
    response_json   TEXT NOT NULL CHECK (json_valid(response_json)),
    committed_ms    INTEGER NOT NULL,
    PRIMARY KEY (source_id, batch_id)
);

CREATE TABLE IF NOT EXISTS sync_cursors (
    stream_key      TEXT PRIMARY KEY,
    cursor_val      TEXT NOT NULL,
    updated_ms      INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS day_state (
    local_date      TEXT PRIMARY KEY,
    input_rev       INTEGER NOT NULL DEFAULT 1,
    built_rev       INTEGER NOT NULL DEFAULT 0,
    updated_ms      INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS collector_status (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    source_id       TEXT NOT NULL,
    event_id        TEXT NOT NULL,
    ts_ms           INTEGER NOT NULL,
    state           TEXT NOT NULL,
    queue_depth     INTEGER,
    last_fix_ms     INTEGER,
    batt_pct        INTEGER,
    reason_code     TEXT,
    UNIQUE(source_id, event_id)
);
CREATE INDEX IF NOT EXISTS idx_status_src_ts ON collector_status(source_id, ts_ms DESC);

CREATE TABLE IF NOT EXISTS location_points (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    source_id       TEXT NOT NULL,
    event_id        TEXT NOT NULL,
    ts_ms           INTEGER NOT NULL,
    lat             REAL NOT NULL,
    lon             REAL NOT NULL,
    coord_sys       TEXT NOT NULL DEFAULT 'gcj02',
    gcj_lat         REAL NOT NULL,
    gcj_lon         REAL NOT NULL,
    acc_m           REAL,
    alt_m           REAL,
    speed_mps       REAL,
    bearing_deg     REAL,
    loc_type        INTEGER,
    trusted_level   INTEGER,
    poi_name        TEXT,
    aoi_name        TEXT,
    floor           TEXT,
    address         TEXT,
    batt_pct        INTEGER,
    charge_state    INTEGER,
    is_outlier      INTEGER NOT NULL DEFAULT 0,
    UNIQUE(source_id, event_id)
);
CREATE INDEX IF NOT EXISTS idx_loc_ts ON location_points(ts_ms);

CREATE TABLE IF NOT EXISTS place_labels (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    label           TEXT NOT NULL,
    category        TEXT NOT NULL DEFAULT 'other',
    lat             REAL NOT NULL,
    lon             REAL NOT NULL,
    coord_sys       TEXT NOT NULL DEFAULT 'gcj02',
    gcj_lat         REAL NOT NULL,
    gcj_lon         REAL NOT NULL,
    radius_m        REAL NOT NULL DEFAULT 100,
    address         TEXT,
    created_ms      INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS stay_overrides (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    start_ms        INTEGER NOT NULL,
    end_ms          INTEGER NOT NULL,
    custom_name     TEXT NOT NULL,
    note            TEXT,
    created_ms      INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS regeo_cache (
    grid_key        TEXT PRIMARY KEY,
    formatted_addr  TEXT,
    aoi_name        TEXT,
    pois_json       TEXT,
    updated_ms      INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS spatial_segments (
    id                INTEGER PRIMARY KEY AUTOINCREMENT,
    local_date        TEXT NOT NULL,
    seg_type          TEXT NOT NULL,
    start_ms          INTEGER NOT NULL,
    end_ms            INTEGER NOT NULL,
    duration_s        INTEGER NOT NULL,
    center_lat        REAL,
    center_lon        REAL,
    place_id          INTEGER,
    place_name        TEXT,
    address           TEXT,
    name_source       TEXT,
    candidates_json   TEXT,
    distance_m        REAL,
    mode_guess        TEXT,
    raw_path_json     TEXT,
    matched_path_json TEXT,
    gap_reason        TEXT,
    point_count       INTEGER DEFAULT 0
);
CREATE INDEX IF NOT EXISTS idx_spatial_date ON spatial_segments(local_date, start_ms);

CREATE TABLE IF NOT EXISTS usage_open_states (
    source_id       TEXT NOT NULL,
    device_kind     TEXT NOT NULL,
    app_id          TEXT NOT NULL,
    app_name        TEXT,
    win_title       TEXT,
    url_domain      TEXT,
    resume_ms       INTEGER NOT NULL,
    PRIMARY KEY (source_id)
);

CREATE TABLE IF NOT EXISTS usage_sessions (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    event_id        TEXT,
    local_date      TEXT NOT NULL,
    device_kind     TEXT NOT NULL,
    source_id       TEXT NOT NULL,
    app_id          TEXT NOT NULL,
    app_name        TEXT,
    win_title       TEXT,
    url_domain      TEXT,
    start_ms        INTEGER NOT NULL,
    end_ms          INTEGER NOT NULL,
    duration_ms     INTEGER NOT NULL,
    UNIQUE(source_id, app_id, start_ms, end_ms)
);
CREATE INDEX IF NOT EXISTS idx_usage_date ON usage_sessions(local_date, device_kind, start_ms);
CREATE INDEX IF NOT EXISTS idx_usage_latest ON usage_sessions(device_kind, end_ms);

-- Persistent privacy tombstones prevent a delayed/offline PC upload from
-- restoring data the user already erased.
CREATE TABLE IF NOT EXISTS pc_usage_erasures (
    source_id       TEXT NOT NULL,
    start_ms        INTEGER NOT NULL,
    end_ms          INTEGER NOT NULL,
    created_ms      INTEGER NOT NULL,
    PRIMARY KEY (source_id, start_ms, end_ms),
    CHECK (end_ms > start_ms)
);
CREATE INDEX IF NOT EXISTS idx_pc_erasure_range ON pc_usage_erasures(source_id, start_ms, end_ms);

CREATE TABLE IF NOT EXISTS workouts (
    sport_id        TEXT PRIMARY KEY,
    source          TEXT NOT NULL DEFAULT 'mihealth',
    sport_type      TEXT NOT NULL,
    sport_name      TEXT NOT NULL,
    start_ms        INTEGER NOT NULL,
    end_ms          INTEGER NOT NULL,
    duration_s      INTEGER NOT NULL,
    distance_m      REAL,
    calories_kcal   REAL,
    steps           INTEGER,
    avg_hr          INTEGER,
    max_hr          INTEGER,
    avg_pace_s      INTEGER,
    metrics_json    TEXT,
    route_json      TEXT,
    updated_ms      INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_workouts_time ON workouts(start_ms);

CREATE TABLE IF NOT EXISTS sleep_records (
    sleep_id        TEXT PRIMARY KEY,
    local_date      TEXT NOT NULL,
    is_nap          INTEGER NOT NULL DEFAULT 0,
    bed_ms          INTEGER NOT NULL,
    wake_ms         INTEGER NOT NULL,
    total_min       INTEGER NOT NULL,
    deep_min        INTEGER,
    light_min       INTEGER,
    rem_min         INTEGER,
    awake_min       INTEGER,
    stages_json     TEXT,
    updated_ms      INTEGER NOT NULL
);
CREATE INDEX IF NOT EXISTS idx_sleep_date ON sleep_records(local_date);

CREATE TABLE IF NOT EXISTS health_timeseries (
    metric          TEXT NOT NULL,
    ts_ms           INTEGER NOT NULL,
    val             REAL NOT NULL,
    source_sid      TEXT NOT NULL DEFAULT 'primary',
    PRIMARY KEY (metric, ts_ms, source_sid)
);
CREATE INDEX IF NOT EXISTS idx_health_timestamp ON health_timeseries(ts_ms);

CREATE TABLE IF NOT EXISTS life_events (
    id              INTEGER PRIMARY KEY AUTOINCREMENT,
    source_id       TEXT NOT NULL,
    event_id        TEXT NOT NULL,
    domain          TEXT NOT NULL,
    title           TEXT NOT NULL,
    ts_ms           INTEGER NOT NULL,
    end_ms          INTEGER,
    amount          REAL,
    payload_json    TEXT,
    UNIQUE(source_id, event_id)
);
CREATE INDEX IF NOT EXISTS idx_life_ts ON life_events(ts_ms);

-- One independently revocable, read-only public mobile route credential.
-- The plaintext bearer token is never persisted.
CREATE TABLE IF NOT EXISTS mobile_route_tokens (
    token_id        INTEGER PRIMARY KEY CHECK (token_id = 1),
    token_sha256    TEXT NOT NULL,
    created_ms      INTEGER NOT NULL
);

CREATE TABLE IF NOT EXISTS mobile_access_tokens (
    scope           TEXT PRIMARY KEY CHECK(scope IN ('life','health')),
    token_sha256    TEXT NOT NULL,
    created_ms      INTEGER NOT NULL
);
"""


class KnowMeDB:
    """Single-writer serialized SQLite WAL storage engine."""

    def __init__(self, db_path: Path, report_tz: str = "Asia/Shanghai"):
        self.db_path = Path(db_path)
        self.report_tz = report_tz
        self._write_lock = threading.Lock()
        self.db_path.parent.mkdir(parents=True, exist_ok=True)
        self._init_schema()

    def connect(self, full_sync: bool = False) -> sqlite3.Connection:
        conn = sqlite3.connect(str(self.db_path), timeout=10.0, isolation_level=None)
        conn.row_factory = sqlite3.Row
        conn.execute("PRAGMA journal_mode=WAL;")
        conn.execute(f"PRAGMA synchronous={'FULL' if full_sync else 'NORMAL'};")
        conn.execute("PRAGMA foreign_keys=ON;")
        conn.execute("PRAGMA busy_timeout=5000;")
        return conn

    def _init_schema(self) -> None:
        with self._write_lock:
            conn = self.connect(full_sync=True)
            try:
                conn.executescript(SCHEMA_SQL)
                usage_cols = {r[1] for r in conn.execute("PRAGMA table_info(usage_sessions)").fetchall()}
                if "event_id" not in usage_cols:
                    conn.execute("ALTER TABLE usage_sessions ADD COLUMN event_id TEXT")
            finally:
                conn.close()

    def rotate_mobile_route_token(self) -> str:
        """Rotate the seven-day route token independently of other mobile grants."""
        token = "km_route_" + secrets.token_urlsafe(32)
        with self._write_lock:
            conn = self.connect(full_sync=True)
            try:
                conn.execute(
                    """INSERT INTO mobile_route_tokens(token_id,token_sha256,created_ms)
                       VALUES(1,?,?) ON CONFLICT(token_id) DO UPDATE SET
                       token_sha256=excluded.token_sha256,created_ms=excluded.created_ms""",
                    (_sha256_hex(token), int(time.time() * 1000)),
                )
                return token
            finally:
                conn.close()

    def revoke_mobile_route_token(self) -> bool:
        with self._write_lock:
            conn = self.connect(full_sync=True)
            try:
                cur = conn.execute("DELETE FROM mobile_route_tokens WHERE token_id=1")
                return cur.rowcount > 0
            finally:
                conn.close()

    def verify_mobile_route_token(self, token: str) -> bool:
        if not token.startswith("km_route_") or len(token) != 52:
            return False

        candidate = _sha256_hex(token)
        conn = self.connect()
        try:
            row = conn.execute(
                "SELECT token_sha256 FROM mobile_route_tokens WHERE token_id=1"
            ).fetchone()
        finally:
            conn.close()
        return bool(row and hmac.compare_digest(str(row["token_sha256"]), candidate))

    def rotate_mobile_access(self, scope: str) -> str:
        token = f"km_{scope}_" + secrets.token_urlsafe(32)
        with self._write_lock, closing(self.connect(full_sync=True)) as conn:
            conn.execute(
                "INSERT OR REPLACE INTO mobile_access_tokens VALUES(?,?,?)",
                (scope, _sha256_hex(token), int(time.time() * 1000)),
            )
        return token

    def revoke_mobile_access(self, scope: str) -> bool:
        with self._write_lock, closing(self.connect(full_sync=True)) as conn:
            return conn.execute("DELETE FROM mobile_access_tokens WHERE scope=?", (scope,)).rowcount > 0

    def mobile_access_scope(self, token: str) -> Optional[str]:
        scope = next((s for s in ("health", "life") if token.startswith(f"km_{s}_")), None)
        if scope is None or len(token) != len(f"km_{scope}_") + 43:
            return None
        with closing(self.connect()) as conn:
            row = conn.execute(
                "SELECT token_sha256 FROM mobile_access_tokens WHERE scope=?", (scope,)
            ).fetchone()
        return scope if row and hmac.compare_digest(row[0], _sha256_hex(token)) else None

    def save_health_sync_result(self, error: Optional[str]) -> None:
        """Share only the sanitized outcome with the separate mobile service."""
        with self._write_lock, closing(self.connect()) as conn:
            conn.execute(
                "INSERT OR REPLACE INTO sync_cursors VALUES('mihealth_result',?,?)",
                (error or "", int(time.time() * 1000)),
            )

    def get_published_track(self, local_date: str) -> List[Dict[str, Any]]:
        """Read only the last committed map segments. The private worker computes updates."""
        conn = self.connect()
        try:
            rows = conn.execute(
                """SELECT seg_type,start_ms,end_ms,duration_s,center_lat,center_lon,
                          place_name,name_source,distance_m,mode_guess,raw_path_json,matched_path_json
                   FROM spatial_segments WHERE local_date=? AND seg_type IN ('stay','brief_stop','trip')
                   ORDER BY start_ms""", (local_date,),
            ).fetchall()
        finally:
            conn.close()
        segments = []
        for row in rows:
            segment = dict(row)
            for key in ("raw_path", "matched_path"):
                path = segment.pop(key + "_json")
                if path:
                    segment[key] = json.loads(path)
            segments.append(segment)
        return segments

    @staticmethod
    def _event_digest(ev: IngestEvent) -> str:
        return _sha256_hex(
            _canonical_json(
                {
                    "kind": ev.kind,
                    "occurred_ms": ev.occurred_ms,
                    "tz": ev.tz,
                    "payload": ev.payload,
                }
            )
        )

    @staticmethod
    def _batch_digest(source_id: str, batch: IngestBatchRequest) -> str:
        return _sha256_hex(
            _canonical_json(
                {
                    "source_id": source_id,
                    "schema_version": batch.schema_version,
                    "events": [
                        {
                            "event_id": ev.event_id,
                            "kind": ev.kind,
                            "occurred_ms": ev.occurred_ms,
                            "tz": ev.tz,
                            "payload": ev.payload,
                        }
                        for ev in batch.events
                    ],
                }
            )
        )

    @staticmethod
    def _subtract_ranges(
        start_ms: int, end_ms: int, ranges: List[Tuple[int, int]]
    ) -> List[Tuple[int, int]]:
        """Return portions of [start_ms, end_ms) not covered by erase ranges."""
        if end_ms <= start_ms:
            return []
        kept: List[Tuple[int, int]] = []
        cursor = start_ms
        for erase_start, erase_end in sorted(ranges):
            if erase_end <= cursor or erase_start >= end_ms:
                continue
            if erase_start > cursor:
                kept.append((cursor, min(erase_start, end_ms)))
            cursor = max(cursor, erase_end)
            if cursor >= end_ms:
                break
        if cursor < end_ms:
            kept.append((cursor, end_ms))
        return [(s, e) for s, e in kept if e > s]

    @staticmethod
    def _pc_erasure_ranges(
        conn: sqlite3.Connection, source_id: str
    ) -> List[Tuple[int, int]]:
        rows = conn.execute(
            "SELECT start_ms, end_ms FROM pc_usage_erasures WHERE source_id=? ORDER BY start_ms",
            (source_id,),
        ).fetchall()
        merged: List[Tuple[int, int]] = []
        for row in rows:
            start_ms, end_ms = int(row[0]), int(row[1])
            if merged and start_ms <= merged[-1][1]:
                merged[-1] = (merged[-1][0], max(merged[-1][1], end_ms))
            else:
                merged.append((start_ms, end_ms))
        return merged

    @staticmethod
    def _pc_fragment_id(event_id: str, start_ms: int, end_ms: int, index: int) -> str:
        suffix = hashlib.sha256(f"{event_id}:{start_ms}:{end_ms}".encode("utf-8")).hexdigest()[:12]
        return f"{event_id[:100]}-keep-{index}-{suffix}"

    def _store_pc_focus_fragments(
        self,
        conn: sqlite3.Connection,
        source_id: str,
        ev: IngestEvent,
        fragments: List[Tuple[int, int]],
        now_ms: int,
        dirty_dates: Set[str],
        original_digest: Optional[str] = None,
    ) -> int:
        """Store only non-erased pieces of a PC interval, retaining replay identity."""
        original_digest = original_digest or self._event_digest(ev)
        conn.execute(
            """INSERT INTO raw_events(
                source_id, event_id, kind, occurred_ms, received_ms, tz, source_seq,
                payload_json, event_sha256
            ) VALUES (?, ?, 'pc.focus.erased', ?, ?, ?, ?, '{}', ?)""",
            (source_id, ev.event_id, ev.occurred_ms, now_ms, ev.tz, ev.source_seq, original_digest),
        )
        inserted = 1
        for idx, (start_ms, end_ms) in enumerate(fragments):
            fragment_id = self._pc_fragment_id(ev.event_id, start_ms, end_ms, idx)
            fragment_payload = dict(ev.payload)
            fragment_payload["start_ms"] = start_ms
            fragment_payload["end_ms"] = end_ms
            fragment_event = IngestEvent(
                event_id=fragment_id,
                kind="pc.focus",
                occurred_ms=max(ev.occurred_ms, start_ms),
                tz=ev.tz,
                source_seq=ev.source_seq,
                payload=fragment_payload,
            )
            digest = self._event_digest(fragment_event)
            conn.execute(
                """INSERT OR IGNORE INTO raw_events(
                    source_id, event_id, kind, occurred_ms, received_ms, tz, source_seq,
                    payload_json, event_sha256
                ) VALUES (?, ?, 'pc.focus', ?, ?, ?, ?, ?, ?)""",
                (
                    source_id,
                    fragment_id,
                    fragment_event.occurred_ms,
                    now_ms,
                    fragment_event.tz,
                    fragment_event.source_seq,
                    _canonical_json(fragment_payload),
                    digest,
                ),
            )
            self._materialize_event(conn, source_id, fragment_event, dirty_dates)
            inserted += 1
        return inserted

    def ingest_batch(
        self,
        source_id: str,
        batch: IngestBatchRequest,
        cursor_update: Optional[Tuple[str, str]] = None,
    ) -> Dict[str, Any]:
        """Atomically ingest a batch with SHA-256 receipt replay & dirty-day tracking."""
        req_sha = self._batch_digest(source_id, batch)
        now_ms = int(time.time() * 1000)

        with self._write_lock:
            conn = self.connect(full_sync=True)
            try:
                conn.execute("BEGIN IMMEDIATE;")
                existing_rcpt = conn.execute(
                    "SELECT request_sha256, response_json FROM batch_receipts WHERE source_id=? AND batch_id=?",
                    (source_id, batch.batch_id),
                ).fetchone()
                if existing_rcpt is not None:
                    if existing_rcpt["request_sha256"] != req_sha:
                        conn.execute("ROLLBACK;")
                        raise BatchConflictError(
                            f"Batch {batch.batch_id} replayed with different payload"
                        )
                    conn.execute("COMMIT;")
                    return json.loads(existing_rcpt["response_json"])

                accepted_ids: List[str] = []
                inserted = 0
                duplicates = 0
                dirty_dates: Set[str] = set()

                for ev in batch.events:
                    ev_sha = self._event_digest(ev)
                    row = conn.execute(
                        "SELECT event_sha256 FROM raw_events WHERE source_id=? AND event_id=?",
                        (source_id, ev.event_id),
                    ).fetchone()
                    if row is not None:
                        if row["event_sha256"] != ev_sha:
                            conn.execute("ROLLBACK;")
                            raise BatchConflictError(
                                f"Event {ev.event_id} conflicts with previously committed event"
                            )
                        duplicates += 1
                        accepted_ids.append(ev.event_id)
                        continue

                    if ev.kind == "pc.focus":
                        erasures = self._pc_erasure_ranges(conn, source_id)
                        if erasures:
                            if "end_ms" in ev.payload:
                                start_ms = int(ev.payload.get("start_ms", ev.occurred_ms))
                                end_ms = int(ev.payload["end_ms"])
                                fragments = self._subtract_ranges(start_ms, end_ms, erasures)
                                if fragments != [(start_ms, end_ms)]:
                                    inserted += self._store_pc_focus_fragments(
                                        conn, source_id, ev, fragments, now_ms, dirty_dates
                                    )
                                    accepted_ids.append(ev.event_id)
                                    continue
                            elif any(s <= ev.occurred_ms < e for s, e in erasures):
                                inserted += self._store_pc_focus_fragments(
                                    conn, source_id, ev, [], now_ms, dirty_dates
                                )
                                accepted_ids.append(ev.event_id)
                                continue

                    payload_str = _canonical_json(ev.payload)
                    conn.execute(
                        """INSERT INTO raw_events(
                            source_id, event_id, kind, occurred_ms, received_ms,
                            tz, source_seq, payload_json, event_sha256
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                        (
                            source_id,
                            ev.event_id,
                            ev.kind,
                            ev.occurred_ms,
                            now_ms,
                            ev.tz,
                            ev.source_seq,
                            payload_str,
                            ev_sha,
                        ),
                    )
                    self._materialize_event(conn, source_id, ev, dirty_dates)
                    inserted += 1
                    accepted_ids.append(ev.event_id)

                if inserted > 0:
                    for d_str in sorted(dirty_dates):
                        conn.execute(
                            """INSERT INTO day_state(local_date, input_rev, built_rev, updated_ms)
                               VALUES (?, 1, 0, ?)
                               ON CONFLICT(local_date) DO UPDATE SET
                               input_rev = input_rev + 1,
                               updated_ms = excluded.updated_ms""",
                            (d_str, now_ms),
                        )

                if cursor_update is not None:
                    c_key, c_val = cursor_update
                    conn.execute(
                        """INSERT INTO sync_cursors(stream_key, cursor_val, updated_ms)
                           VALUES (?, ?, ?)
                           ON CONFLICT(stream_key) DO UPDATE SET
                           cursor_val = excluded.cursor_val,
                           updated_ms = excluded.updated_ms""",
                        (c_key, c_val, now_ms),
                    )

                resp_obj = {
                    "ok": True,
                    "source_id": source_id,
                    "batch_id": batch.batch_id,
                    "accepted_ids": accepted_ids,
                    "inserted": inserted,
                    "duplicates": duplicates,
                }
                conn.execute(
                    """INSERT INTO batch_receipts(
                        source_id, batch_id, request_sha256, response_json, committed_ms
                    ) VALUES (?, ?, ?, ?, ?)""",
                    (source_id, batch.batch_id, req_sha, _canonical_json(resp_obj), now_ms),
                )
                conn.execute("COMMIT;")
                return resp_obj
            except Exception:
                if conn.in_transaction:
                    conn.execute("ROLLBACK;")
                raise
            finally:
                conn.close()

    def erase_pc_usage_range(
        self, source_id: str, start_ms: int, end_ms: int
    ) -> Dict[str, Any]:
        """Erase one source's PC usage in [start_ms, end_ms), including future replays."""
        if end_ms <= start_ms:
            raise ValueError("end_ms must be greater than start_ms")
        now_ms = int(time.time() * 1000)
        dirty_dates: Set[str] = {
            d for d, _s, _e in split_interval_by_local_days(start_ms, end_ms, self.report_tz)
        }
        redacted_events = 0
        trimmed_sessions = 0
        with self._write_lock:
            conn = self.connect(full_sync=True)
            try:
                conn.execute("BEGIN IMMEDIATE;")
                conn.execute(
                    "INSERT OR IGNORE INTO pc_usage_erasures(source_id,start_ms,end_ms,created_ms) VALUES (?,?,?,?)",
                    (source_id, start_ms, end_ms, now_ms),
                )
                erasures = self._pc_erasure_ranges(conn, source_id)

                rows = conn.execute(
                    """SELECT * FROM raw_events
                       WHERE source_id=? AND kind='pc.focus'
                         AND COALESCE(CAST(json_extract(payload_json,'$.start_ms') AS INTEGER), occurred_ms) < ?
                         AND COALESCE(CAST(json_extract(payload_json,'$.end_ms') AS INTEGER), occurred_ms + 1) > ?
                       ORDER BY occurred_ms""",
                    (source_id, end_ms, start_ms),
                ).fetchall()
                for row in rows:
                    try:
                        payload = json.loads(row["payload_json"])
                        event_start = int(payload.get("start_ms", row["occurred_ms"]))
                        event_end = int(payload["end_ms"])
                    except (ValueError, TypeError, KeyError, json.JSONDecodeError):
                        # Redact point-like PC events if their timestamp was erased.
                        if not (start_ms <= int(row["occurred_ms"]) < end_ms):
                            continue
                        event_start = int(row["occurred_ms"])
                        event_end = event_start + 1
                        payload = {}

                    if event_start >= end_ms or event_end <= start_ms:
                        continue
                    fragments = self._subtract_ranges(event_start, event_end, erasures)
                    if fragments == [(event_start, event_end)]:
                        continue

                    ev = IngestEvent(
                        event_id=row["event_id"],
                        kind="pc.focus",
                        occurred_ms=max(946684800001, int(row["occurred_ms"])),
                        tz=row["tz"],
                        source_seq=row["source_seq"],
                        payload=(payload if "exe" in payload or "app_id" in payload else {"exe": "erased"}),
                    )
                    conn.execute(
                        "DELETE FROM raw_events WHERE source_id=? AND event_id=?",
                        (source_id, row["event_id"]),
                    )
                    self._store_pc_focus_fragments(
                        conn,
                        source_id,
                        ev,
                        fragments,
                        now_ms,
                        dirty_dates,
                        original_digest=row["event_sha256"],
                    )
                    redacted_events += 1

                sessions = conn.execute(
                    """SELECT * FROM usage_sessions
                       WHERE source_id=? AND device_kind='pc' AND start_ms < ? AND end_ms > ?
                       ORDER BY start_ms""",
                    (source_id, end_ms, start_ms),
                ).fetchall()
                for row in sessions:
                    original_start, original_end = int(row["start_ms"]), int(row["end_ms"])
                    fragments = self._subtract_ranges(original_start, original_end, erasures)
                    if fragments == [(original_start, original_end)]:
                        continue
                    dirty_dates.add(row["local_date"])
                    conn.execute("DELETE FROM usage_sessions WHERE id=?", (row["id"],))
                    for fragment_start, fragment_end in fragments:
                        local_date = ms_to_local_date(fragment_start, self.report_tz)
                        conn.execute(
                            """INSERT OR IGNORE INTO usage_sessions(
                                event_id, local_date, device_kind, source_id, app_id, app_name,
                                win_title, url_domain, start_ms, end_ms, duration_ms
                            ) VALUES (?, ?, 'pc', ?, ?, ?, ?, ?, ?, ?, ?)""",
                            (
                                row["event_id"],
                                local_date,
                                source_id,
                                row["app_id"],
                                row["app_name"],
                                row["win_title"],
                                row["url_domain"],
                                fragment_start,
                                fragment_end,
                                fragment_end - fragment_start,
                            ),
                        )
                    trimmed_sessions += 1

                for local_date in sorted(dirty_dates):
                    conn.execute(
                        """INSERT INTO day_state(local_date,input_rev,built_rev,updated_ms)
                           VALUES (?,1,0,?)
                           ON CONFLICT(local_date) DO UPDATE SET
                           input_rev=input_rev+1, updated_ms=excluded.updated_ms""",
                        (local_date, now_ms),
                    )
                conn.execute("COMMIT;")
                return {
                    "ok": True,
                    "source_id": source_id,
                    "redacted_events": redacted_events,
                    "trimmed_sessions": trimmed_sessions,
                    "affected_dates": sorted(dirty_dates),
                }
            except Exception:
                if conn.in_transaction:
                    conn.execute("ROLLBACK;")
                raise
            finally:
                conn.close()

    def _mark_date_with_boundary(self, ts_ms: int, dirty_dates: Set[str]) -> None:
        d = ms_to_local_date(ts_ms, self.report_tz)
        dirty_dates.add(d)
        day_start, day_end = local_day_bounds_ms(d, self.report_tz)
        # Near midnight (within 30 min): also mark adjacent day for cross-day stays/trips
        if ts_ms - day_start <= 30 * 60 * 1000:
            dirty_dates.add(ms_to_local_date(day_start - 1000, self.report_tz))
        if day_end - ts_ms <= 30 * 60 * 1000:
            dirty_dates.add(ms_to_local_date(day_end + 1000, self.report_tz))

    def _materialize_event(
        self,
        conn: sqlite3.Connection,
        source_id: str,
        ev: IngestEvent,
        dirty_dates: Set[str],
    ) -> None:
        p = ev.payload
        if ev.kind == "location.fix":
            lat = float(p["lat"])
            lon = float(p["lon"])
            cs = str(p.get("coord_sys", "gcj02")).lower()
            gcj_lon, gcj_lat = ensure_gcj02(lon, lat, cs)
            conn.execute(
                """INSERT OR IGNORE INTO location_points(
                    source_id, event_id, ts_ms, lat, lon, coord_sys, gcj_lat, gcj_lon,
                    acc_m, alt_m, speed_mps, bearing_deg, loc_type, trusted_level,
                    poi_name, aoi_name, floor, address, batt_pct, charge_state
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                (
                    source_id,
                    ev.event_id,
                    ev.occurred_ms,
                    lat,
                    lon,
                    cs,
                    gcj_lat,
                    gcj_lon,
                    p.get("acc_m") if p.get("acc_m") is not None else p.get("acc"),
                    p.get("alt_m") if p.get("alt_m") is not None else p.get("alt"),
                    p.get("speed_mps") if p.get("speed_mps") is not None else p.get("vel"),
                    p.get("bearing_deg") if p.get("bearing_deg") is not None else p.get("bear"),
                    p.get("loc_type"),
                    p.get("trusted_level"),
                    p.get("poi_name"),
                    p.get("aoi_name"),
                    p.get("floor"),
                    p.get("address"),
                    p.get("batt_pct") if p.get("batt_pct") is not None else p.get("batt"),
                    p.get("charge_state") if p.get("charge_state") is not None else p.get("bs"),
                ),
            )
            self._mark_date_with_boundary(ev.occurred_ms, dirty_dates)

        elif ev.kind == "collector.status":
            conn.execute(
                """INSERT OR IGNORE INTO collector_status(
                    source_id, event_id, ts_ms, state, queue_depth, last_fix_ms, batt_pct, reason_code
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                (
                    source_id,
                    ev.event_id,
                    ev.occurred_ms,
                    str(p.get("state", "unknown")),
                    p.get("queue_depth"),
                    p.get("last_fix_ms"),
                    p.get("batt_pct"),
                    p.get("reason_code"),
                ),
            )

        elif ev.kind in ("phone.usage", "pc.focus"):
            device_kind = "phone" if ev.kind == "phone.usage" else "pc"
            app_id = str(p.get("app_id") or p.get("package") or p.get("exe") or "unknown")
            app_name = p.get("app_name") or p.get("name")
            win_title = p.get("win_title")
            url_domain = p.get("url_domain")

            if "end_ms" in p:
                start_ms = int(p.get("start_ms", ev.occurred_ms))
                end_ms = int(p["end_ms"])
                self._insert_usage_interval(
                    conn,
                    device_kind,
                    source_id,
                    app_id,
                    app_name,
                    win_title,
                    url_domain,
                    start_ms,
                    end_ms,
                    dirty_dates,
                    event_id=ev.event_id,
                )
            elif "action" in p:
                action = str(p["action"]).lower()
                open_row = conn.execute(
                    "SELECT * FROM usage_open_states WHERE source_id=?", (source_id,)
                ).fetchone()
                if action == "resume":
                    if open_row and ev.occurred_ms > open_row["resume_ms"]:
                        # Close previous open app if within 12h sanity window
                        if ev.occurred_ms - open_row["resume_ms"] <= 12 * 3600 * 1000:
                            self._insert_usage_interval(
                                conn,
                                open_row["device_kind"],
                                source_id,
                                open_row["app_id"],
                                open_row["app_name"],
                                open_row["win_title"],
                                open_row["url_domain"],
                                open_row["resume_ms"],
                                ev.occurred_ms,
                                dirty_dates,
                                event_id=ev.event_id,
                            )
                    conn.execute(
                        """INSERT INTO usage_open_states(
                            source_id, device_kind, app_id, app_name, win_title, url_domain, resume_ms
                        ) VALUES (?, ?, ?, ?, ?, ?, ?)
                        ON CONFLICT(source_id) DO UPDATE SET
                            device_kind=excluded.device_kind,
                            app_id=excluded.app_id,
                            app_name=excluded.app_name,
                            win_title=excluded.win_title,
                            url_domain=excluded.url_domain,
                            resume_ms=excluded.resume_ms""",
                        (source_id, device_kind, app_id, app_name, win_title, url_domain, ev.occurred_ms),
                    )
                elif action in ("pause", "stop", "screen_off", "lock"):
                    if open_row and (
                        action in ("screen_off", "lock") or open_row["app_id"] == app_id
                    ):
                        if 0 < ev.occurred_ms - open_row["resume_ms"] <= 12 * 3600 * 1000:
                            self._insert_usage_interval(
                                conn,
                                open_row["device_kind"],
                                source_id,
                                open_row["app_id"],
                                open_row["app_name"],
                                open_row["win_title"],
                                open_row["url_domain"],
                                open_row["resume_ms"],
                                ev.occurred_ms,
                                dirty_dates,
                                event_id=ev.event_id,
                            )
                        conn.execute(
                            "DELETE FROM usage_open_states WHERE source_id=?", (source_id,)
                        )

        elif ev.kind == "pc.presence":
            state = str(p.get("state", "")).lower()
            if state in ("idle", "lock", "sleep"):
                open_row = conn.execute(
                    "SELECT * FROM usage_open_states WHERE source_id=?", (source_id,)
                ).fetchone()
                if open_row and 0 < ev.occurred_ms - open_row["resume_ms"] <= 12 * 3600 * 1000:
                    self._insert_usage_interval(
                        conn,
                        open_row["device_kind"],
                        source_id,
                        open_row["app_id"],
                        open_row["app_name"],
                        open_row["win_title"],
                        open_row["url_domain"],
                        open_row["resume_ms"],
                        ev.occurred_ms,
                        dirty_dates,
                        event_id=ev.event_id,
                    )
                    conn.execute(
                        "DELETE FROM usage_open_states WHERE source_id=?", (source_id,)
                    )

        elif ev.kind == "life.event":
            conn.execute(
                """INSERT OR IGNORE INTO life_events(
                    source_id, event_id, domain, title, ts_ms, end_ms, amount, payload_json
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)""",
                (
                    source_id,
                    ev.event_id,
                    str(p.get("domain", "note")),
                    str(p.get("title", "")),
                    ev.occurred_ms,
                    p.get("end_ms"),
                    p.get("amount"),
                    _canonical_json(p),
                ),
            )
            dirty_dates.add(ms_to_local_date(ev.occurred_ms, self.report_tz))

    def _insert_usage_interval(
        self,
        conn: sqlite3.Connection,
        device_kind: str,
        source_id: str,
        app_id: str,
        app_name: Optional[str],
        win_title: Optional[str],
        url_domain: Optional[str],
        start_ms: int,
        end_ms: int,
        dirty_dates: Set[str],
        event_id: Optional[str] = None,
    ) -> None:
        allowed = (
            self._subtract_ranges(start_ms, end_ms, self._pc_erasure_ranges(conn, source_id))
            if device_kind == "pc"
            else [(start_ms, end_ms)]
        )
        for kept_start, kept_end in allowed:
            for d_str, s_ms, e_ms in split_interval_by_local_days(
                kept_start, kept_end, self.report_tz
            ):
                conn.execute(
                    """INSERT OR IGNORE INTO usage_sessions(
                        event_id, local_date, device_kind, source_id, app_id, app_name,
                        win_title, url_domain, start_ms, end_ms, duration_ms
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                    (
                        event_id,
                        d_str,
                        device_kind,
                        source_id,
                        app_id,
                        app_name,
                        win_title,
                        url_domain,
                        s_ms,
                        e_ms,
                        e_ms - s_ms,
                    ),
                )
                dirty_dates.add(d_str)

    def get_cursor(self, stream_key: str) -> Optional[str]:
        conn = self.connect()
        try:
            row = conn.execute(
                "SELECT cursor_val FROM sync_cursors WHERE stream_key=?", (stream_key,)
            ).fetchone()
            return row["cursor_val"] if row else None
        finally:
            conn.close()

    def get_dirty_days(self, limit: int = 10) -> List[Tuple[str, int]]:
        conn = self.connect()
        try:
            rows = conn.execute(
                """SELECT local_date, input_rev FROM day_state
                   WHERE built_rev < input_rev
                   ORDER BY local_date DESC LIMIT ?""",
                (limit,),
            ).fetchall()
            return [(r["local_date"], int(r["input_rev"])) for r in rows]
        finally:
            conn.close()

    def publish_spatial_day(
        self,
        local_date: str,
        expected_rev: int,
        segments: List[Dict[str, Any]],
        outlier_ids: List[int],
    ) -> bool:
        """Atomically publish computed spatial segments only if input_rev hasn't advanced."""
        now_ms = int(time.time() * 1000)
        with self._write_lock:
            conn = self.connect()
            try:
                conn.execute("BEGIN IMMEDIATE;")
                cur = conn.execute(
                    "SELECT input_rev FROM day_state WHERE local_date=?", (local_date,)
                ).fetchone()
                if cur is not None and int(cur["input_rev"]) != expected_rev:
                    conn.execute("ROLLBACK;")
                    return False

                # Flags are derived from the entire day; late fixes may vindicate
                # a point previously marked as drift. Never edit the measurements.
                start, end = local_day_bounds_ms(local_date, self.report_tz)
                conn.execute(
                    "UPDATE location_points SET is_outlier=0 WHERE ts_ms>=? AND ts_ms<? AND is_outlier=1",
                    (start, end),
                )
                conn.executemany(
                    "UPDATE location_points SET is_outlier=1 WHERE id=? AND ts_ms>=? AND ts_ms<?",
                    ((pt_id, start, end) for pt_id in outlier_ids),
                )

                conn.execute("DELETE FROM spatial_segments WHERE local_date=?", (local_date,))
                for seg in segments:
                    conn.execute(
                        """INSERT INTO spatial_segments(
                            local_date, seg_type, start_ms, end_ms, duration_s,
                            center_lat, center_lon, place_id, place_name, address,
                            name_source, candidates_json, distance_m, mode_guess,
                            raw_path_json, matched_path_json, gap_reason, point_count
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                        (
                            local_date,
                            seg["seg_type"],
                            seg["start_ms"],
                            seg["end_ms"],
                            seg["duration_s"],
                            seg.get("center_lat"),
                            seg.get("center_lon"),
                            seg.get("place_id"),
                            seg.get("place_name"),
                            seg.get("address"),
                            seg.get("name_source"),
                            _canonical_json(seg["candidates"])
                            if seg.get("candidates") is not None
                            else None,
                            seg.get("distance_m"),
                            seg.get("mode_guess"),
                            _canonical_json(seg["raw_path"])
                            if seg.get("raw_path") is not None
                            else None,
                            _canonical_json(seg["matched_path"])
                            if seg.get("matched_path") is not None
                            else None,
                            seg.get("gap_reason"),
                            seg.get("point_count", 0),
                        ),
                    )

                conn.execute(
                    """INSERT INTO day_state(local_date, input_rev, built_rev, updated_ms)
                       VALUES (?, ?, ?, ?)
                       ON CONFLICT(local_date) DO UPDATE SET
                       built_rev = excluded.built_rev,
                       updated_ms = excluded.updated_ms""",
                    (local_date, max(1, expected_rev), max(1, expected_rev), now_ms),
                )
                conn.execute("COMMIT;")
                return True
            except Exception:
                if conn.in_transaction:
                    conn.execute("ROLLBACK;")
                raise
            finally:
                conn.close()

    def add_place_label(self, item: PlaceLabelCreate, *, replace_id: Optional[int] = None) -> int:
        now_ms = int(time.time() * 1000)
        gcj_lon, gcj_lat = ensure_gcj02(item.lon, item.lat, item.coord_sys)
        with self._write_lock:
            conn = self.connect()
            try:
                conn.execute("BEGIN IMMEDIATE;")
                if replace_id is None:
                    cur = conn.execute(
                        """INSERT INTO place_labels(
                            label, category, lat, lon, coord_sys, gcj_lat, gcj_lon, radius_m, address, created_ms
                        ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?)""",
                        (item.label, item.category, item.lat, item.lon, item.coord_sys,
                         gcj_lat, gcj_lon, item.radius_m, item.address, now_ms),
                    )
                    place_id = int(cur.lastrowid)
                else:
                    cur = conn.execute(
                        """UPDATE place_labels SET label=?,lat=?,lon=?,coord_sys=?,gcj_lat=?,gcj_lon=?,radius_m=?
                           WHERE id=?""",
                        (item.label, item.lat, item.lon, item.coord_sys, gcj_lat, gcj_lon, item.radius_m, replace_id),
                    )
                    if not cur.rowcount:
                        raise KeyError(replace_id)
                    place_id = replace_id
                # Mark all existing days dirty so stays get re-labeled immediately
                conn.execute(
                    "UPDATE day_state SET input_rev = input_rev + 1, updated_ms = ?",
                    (now_ms,),
                )
                conn.execute("COMMIT;")
                return place_id
            finally:
                conn.close()

    def list_place_labels(self) -> List[Dict[str, Any]]:
        conn = self.connect()
        try:
            rows = conn.execute("SELECT * FROM place_labels ORDER BY id ASC").fetchall()
            return [dict(r) for r in rows]
        finally:
            conn.close()

    def delete_place_label(self, place_id: int) -> bool:
        now_ms = int(time.time() * 1000)
        with self._write_lock:
            conn = self.connect()
            try:
                conn.execute("BEGIN IMMEDIATE;")
                cur = conn.execute("DELETE FROM place_labels WHERE id=?", (place_id,))
                deleted = int(cur.rowcount or 0) > 0
                if deleted:
                    conn.execute("UPDATE day_state SET input_rev = input_rev + 1, updated_ms = ?", (now_ms,))
                conn.execute("COMMIT;")
                return deleted
            finally:
                conn.close()

    def add_stay_override(self, item: StayOverrideCreate) -> int:
        now_ms = int(time.time() * 1000)
        d_str = ms_to_local_date(item.start_ms, self.report_tz)
        with self._write_lock:
            conn = self.connect()
            try:
                conn.execute("BEGIN IMMEDIATE;")
                cur = conn.execute(
                    """INSERT INTO stay_overrides(start_ms, end_ms, custom_name, note, created_ms)
                       VALUES (?, ?, ?, ?, ?)""",
                    (item.start_ms, item.end_ms, item.custom_name, item.note, now_ms),
                )
                oid = int(cur.lastrowid)
                conn.execute(
                    """INSERT INTO day_state(local_date, input_rev, built_rev, updated_ms)
                       VALUES (?, 1, 0, ?)
                       ON CONFLICT(local_date) DO UPDATE SET input_rev = input_rev + 1, updated_ms = ?""",
                    (d_str, now_ms, now_ms),
                )
                conn.execute("COMMIT;")
                return oid
            finally:
                conn.close()

    def get_regeo_cache(self, grid_key: str) -> Optional[Dict[str, Any]]:
        conn = self.connect()
        try:
            row = conn.execute(
                "SELECT * FROM regeo_cache WHERE grid_key=?", (grid_key,)
            ).fetchone()
            if not row:
                return None
            return {
                "formatted_addr": row["formatted_addr"],
                "aoi_name": row["aoi_name"],
                "pois": json.loads(row["pois_json"]) if row["pois_json"] else [],
            }
        finally:
            conn.close()

    def put_regeo_cache(
        self,
        grid_key: str,
        formatted_addr: str,
        aoi_name: Optional[str],
        pois: List[Dict[str, Any]],
    ) -> None:
        now_ms = int(time.time() * 1000)
        with self._write_lock:
            conn = self.connect()
            try:
                conn.execute(
                    """INSERT INTO regeo_cache(grid_key, formatted_addr, aoi_name, pois_json, updated_ms)
                       VALUES (?, ?, ?, ?, ?)
                       ON CONFLICT(grid_key) DO UPDATE SET
                       formatted_addr=excluded.formatted_addr,
                       aoi_name=excluded.aoi_name,
                       pois_json=excluded.pois_json,
                       updated_ms=excluded.updated_ms""",
                    (grid_key, formatted_addr, aoi_name, _canonical_json(pois), now_ms),
                )
            finally:
                conn.close()

    def get_status_summary(self) -> Dict[str, Any]:
        conn = self.connect()
        try:
            total_events = conn.execute("SELECT COUNT(*) c FROM raw_events").fetchone()["c"]
            total_points = conn.execute("SELECT COUNT(*) c FROM location_points").fetchone()["c"]
            dirty_count = conn.execute(
                "SELECT COUNT(*) c FROM day_state WHERE built_rev < input_rev"
            ).fetchone()["c"]
            cursors = {
                r["stream_key"]: {
                    "cursor": r["cursor_val"],
                    "updated_ms": r["updated_ms"],
                }
                for r in conn.execute("SELECT * FROM sync_cursors").fetchall()
                if r["stream_key"] != "llm_runtime_config"
            }
            sources = []
            for r in conn.execute(
                """SELECT source_id, COUNT(*) n, MAX(occurred_ms) last_occurred_ms,
                          MAX(received_ms) last_received_ms
                   FROM raw_events GROUP BY source_id ORDER BY last_received_ms DESC"""
            ).fetchall():
                st = conn.execute(
                    "SELECT state, queue_depth, ts_ms FROM collector_status WHERE source_id=? ORDER BY ts_ms DESC LIMIT 1",
                    (r["source_id"],),
                ).fetchone()
                sources.append(
                    {
                        "source_id": r["source_id"],
                        "event_count": r["n"],
                        "last_occurred_ms": r["last_occurred_ms"],
                        "last_received_ms": r["last_received_ms"],
                        "latest_status": dict(st) if st else None,
                    }
                )
            return {
                "ok": True,
                "total_events": total_events,
                "total_location_points": total_points,
                "pending_recompute_days": dirty_count,
                "cursors": cursors,
                "sources": sources,
            }
        finally:
            conn.close()

    def get_mihealth_dates(self) -> List[str]:
        """Return local dates with at least one imported Xiaomi health record."""
        conn = self.connect()
        try:
            dates = {
                row["local_date"]
                for row in conn.execute("SELECT DISTINCT local_date FROM sleep_records")
            }
            # Jump to the next local midnight in the timestamp index. Converting
            # every minute-level sample on each calendar open gets expensive.
            first = conn.execute("SELECT MIN(ts_ms) FROM health_timeseries").fetchone()[0]
            while first is not None:
                local_date = ms_to_local_date(first, self.report_tz)
                dates.add(local_date)
                _, midnight = local_day_bounds_ms(local_date, self.report_tz)
                first = conn.execute(
                    "SELECT MIN(ts_ms) FROM health_timeseries WHERE ts_ms>=?", (midnight,)
                ).fetchone()[0]
            dates.update(
                ms_to_local_date(row["start_ms"], self.report_tz)
                for row in conn.execute(
                    "SELECT DISTINCT start_ms FROM workouts WHERE source='mihealth'"
                )
            )
            return sorted(dates)
        finally:
            conn.close()

    def get_day_view(self, local_date: str, *, compact: bool = False) -> Dict[str, Any]:
        day_start, day_end = local_day_bounds_ms(local_date, self.report_tz)
        conn = self.connect()
        try:
            st = conn.execute(
                "SELECT * FROM day_state WHERE local_date=?", (local_date,)
            ).fetchone()
            # Mobile day views and trends do not need full maps or POI candidates.
            columns = ("seg_type,start_ms,end_ms,duration_s,place_name,mode_guess,distance_m,gap_reason"
                       if compact else "*")
            segs_raw = conn.execute(
                f"SELECT {columns} FROM spatial_segments WHERE local_date=? ORDER BY start_ms ASC",
                (local_date,),
            ).fetchall()
            segments = []
            observed_distance_m = 0.0
            stay_count = 0
            gap_count = 0
            for r in segs_raw:
                d = dict(r)
                for jf in ("candidates_json", "raw_path_json", "matched_path_json"):
                    if d.get(jf):
                        d[jf[:-5]] = json.loads(d[jf])
                    d.pop(jf, None)
                if d["seg_type"] in ("stay", "brief_stop"):
                    stay_count += 1
                elif d["seg_type"] == "trip" and d.get("distance_m"):
                    observed_distance_m += float(d["distance_m"])
                elif d["seg_type"] == "gap":
                    gap_count += 1
                segments.append(d)

            usage_rows = conn.execute(
                "SELECT * FROM usage_sessions WHERE local_date=? ORDER BY start_ms ASC",
                (local_date,),
            ).fetchall()
            phone_intervals: List[Tuple[int, int]] = []
            pc_intervals: List[Tuple[int, int]] = []
            phone_app_ivs: Dict[str, List[Tuple[int, int]]] = {}
            pc_app_ivs: Dict[str, List[Tuple[int, int]]] = {}
            phone_app_names: Dict[str, str] = {}
            pc_app_names: Dict[str, str] = {}
            for u in usage_rows:
                aid = u["app_id"]
                if u["device_kind"] == "phone" and aid in IGNORED_PHONE_PACKAGES:
                    continue
                iv = (int(u["start_ms"]), int(u["end_ms"]))
                if u["device_kind"] == "phone":
                    phone_intervals.append(iv)
                    phone_app_ivs.setdefault(aid, []).append(iv)
                    phone_app_names[aid] = u["app_name"] or aid
                else:
                    pc_intervals.append(iv)
                    pc_app_ivs.setdefault(aid, []).append(iv)
                    pc_app_names[aid] = u["app_name"] or aid

            phone_by_app = {
                aid: {"app_id": aid, "app_name": phone_app_names[aid], "duration_ms": compute_intervals_union_ms(ivs)}
                for aid, ivs in phone_app_ivs.items()
            }
            pc_by_app = {
                aid: {"app_id": aid, "app_name": pc_app_names[aid], "duration_ms": compute_intervals_union_ms(ivs)}
                for aid, ivs in pc_app_ivs.items()
            }

            phone_total_ms = compute_intervals_union_ms(phone_intervals)
            pc_total_ms = compute_intervals_union_ms(pc_intervals)
            combined_union_ms = compute_intervals_union_ms(phone_intervals + pc_intervals)

            workout_rows = conn.execute(
                ("SELECT sport_type,sport_name,start_ms,end_ms,duration_s,distance_m,calories_kcal,"
                 "steps,avg_hr,max_hr,avg_pace_s " if compact else "SELECT * ") +
                "FROM workouts WHERE start_ms < ? AND end_ms > ? ORDER BY start_ms ASC",
                (day_end, day_start),
            ).fetchall()
            sleep_rows = conn.execute(
                "SELECT * FROM sleep_records WHERE local_date=? ORDER BY bed_ms ASC",
                (local_date,),
            ).fetchall()
            pt_count = conn.execute(
                "SELECT COUNT(*) c FROM location_points WHERE ts_ms >= ? AND ts_ms < ? AND is_outlier = 0",
                (day_start, day_end),
            ).fetchone()["c"]

            # Daily health metrics from health_timeseries
            ht_rows = conn.execute(
                "SELECT metric, ts_ms, val FROM health_timeseries WHERE ts_ms >= ? AND ts_ms < ? ORDER BY ts_ms ASC",
                (day_start, day_end),
            ).fetchall()
            steps_sum = 0.0
            kcal_sum = 0.0
            intensity_sum = 0.0
            stand_sum = 0.0
            headset_sum = 0.0
            resting_hr_val: Optional[int] = None
            vitality_val: Optional[int] = None
            hrs: List[float] = []
            stresses: List[float] = []
            spo2s: List[float] = []
            hr_series: List[List[Any]] = []
            stress_series: List[List[Any]] = []
            spo2_series: List[List[Any]] = []
            for hr in ht_rows:
                m = hr["metric"]
                v = float(hr["val"])
                t = int(hr["ts_ms"])
                if m == "steps_min":
                    steps_sum += v
                elif m == "calories_min":
                    kcal_sum += v
                elif m == "intensity_min":
                    intensity_sum += v
                elif m == "valid_stand_hr":
                    stand_sum += v
                elif m == "headset_min":
                    headset_sum += v
                elif m == "resting_hr" and v > 20:
                    resting_hr_val = int(round(v))
                elif m == "vitality_7d":
                    vitality_val = int(round(v))
                elif m == "heart_rate" and v > 20:
                    hrs.append(v)
                    hr_series.append([t, int(round(v))])
                elif m == "stress" and v > 0:
                    stresses.append(v)
                    stress_series.append([t, int(round(v))])
                elif m == "spo2" and v > 50:
                    spo2s.append(v)
                    spo2_series.append([t, round(v, 1)])

            latest_w = conn.execute(
                "SELECT val FROM health_timeseries WHERE metric='weight_kg' AND ts_ms < ? ORDER BY ts_ms DESC LIMIT 1",
                (day_end,),
            ).fetchone()
            weight_kg = round(float(latest_w["val"]), 2) if latest_w else None
            if vitality_val is None:
                latest_vit = conn.execute(
                    "SELECT val FROM health_timeseries WHERE metric='vitality_7d' AND ts_ms < ? ORDER BY ts_ms DESC LIMIT 1",
                    (day_end,),
                ).fetchone()
                if latest_vit:
                    vitality_val = int(round(float(latest_vit["val"])))

            kcal_int = int(round(kcal_sum)) if kcal_sum > 0 else None
            health_summary = {
                "steps": int(round(steps_sum)) if steps_sum > 0 else None,
                "active_kcal": kcal_int,
                "calories_kcal": kcal_int,
                "intensity_min": int(round(intensity_sum)) if intensity_sum > 0 else None,
                "valid_stand_hours": int(round(stand_sum)) if stand_sum > 0 else None,
                "hr_latest": int(round(hrs[-1])) if hrs else None,
                "hr_avg": int(round(sum(hrs) / len(hrs))) if hrs else None,
                "hr_min": int(round(min(hrs))) if hrs else None,
                "hr_max": int(round(max(hrs))) if hrs else None,
                "resting_hr": resting_hr_val,
                "stress_latest": int(round(stresses[-1])) if stresses else None,
                "stress_avg": int(round(sum(stresses) / len(stresses))) if stresses else None,
                "stress_max": int(round(max(stresses))) if stresses else None,
                "spo2_latest": round(spo2s[-1], 1) if spo2s else None,
                "spo2_avg": round(sum(spo2s) / len(spo2s), 1) if spo2s else None,
                "weight_kg": weight_kg,
                "headset_min": int(round(headset_sum)) if headset_sum > 0 else None,
                "vitality_7d": vitality_val,
                "hr_series": hr_series[:: max(1, len(hr_series) // 120)] if hr_series else [],
                "stress_series": stress_series[:: max(1, len(stress_series) // 120)] if stress_series else [],
                "spo2_series": spo2_series[:: max(1, len(spo2_series) // 120)],
            }

            phone_timeline = [
                {
                    "event_id": u["event_id"],
                    "source_id": u["source_id"],
                    "app_id": u["app_id"],
                    "app_name": u["app_name"] or u["app_id"],
                    "start_ms": int(u["start_ms"]),
                    "end_ms": int(u["end_ms"]),
                    "duration_ms": int(u["duration_ms"]),
                }
                for u in usage_rows
                if u["device_kind"] == "phone" and u["app_id"] not in IGNORED_PHONE_PACKAGES
            ]
            pc_timeline = [
                {
                    "event_id": u["event_id"],
                    "source_id": u["source_id"],
                    "app_id": u["app_id"],
                    "app_name": u["app_name"] or u["app_id"],
                    "win_title": u["win_title"],
                    "start_ms": int(u["start_ms"]),
                    "end_ms": int(u["end_ms"]),
                    "duration_ms": int(u["duration_ms"]),
                }
                for u in usage_rows
                if u["device_kind"] == "pc"
            ]

            sleep_list = []
            for s in sleep_rows:
                sd = dict(s)
                if sd.get("stages_json"):
                    try:
                        sd["stages"] = json.loads(sd["stages_json"])
                    except Exception:
                        sd["stages"] = []
                del sd["stages_json"]
                sleep_list.append(sd)

            return {
                "ok": True,
                "date": local_date,
                "tz": self.report_tz,
                "revision": {
                    "input_rev": int(st["input_rev"]) if st else 0,
                    "built_rev": int(st["built_rev"]) if st else 0,
                    "up_to_date": bool(st and st["built_rev"] == st["input_rev"]) if st else True,
                },
                "totals": {
                    "valid_location_points": pt_count,
                    "stays_count": stay_count,
                    "gaps_count": gap_count,
                    "trip_distance_m": round(observed_distance_m, 1),
                    "phone_active_ms": phone_total_ms,
                    "pc_active_ms": pc_total_ms,
                    "combined_screen_union_ms": combined_union_ms,
                },
                "spatial_segments": segments,
                "screen_usage": {
                    "phone_top_apps": sorted(
                        phone_by_app.values(), key=lambda x: x["duration_ms"], reverse=True
                    )[:15],
                    "pc_top_apps": sorted(
                        pc_by_app.values(), key=lambda x: x["duration_ms"], reverse=True
                    )[:15],
                    "phone_timeline": phone_timeline,
                    "pc_timeline": pc_timeline,
                },
                "health_summary": health_summary,
                "workouts": [dict(w) for w in workout_rows],
                "sleep": sleep_list,
            }
        finally:
            conn.close()

    def online_backup(self, backup_dir: Path) -> Path:
        """Consistent online snapshot using SQLite Online Backup API."""
        backup_dir.mkdir(parents=True, exist_ok=True)
        stamp = datetime.now().strftime("%Y%m%d-%H%M%S")
        dest_path = backup_dir / f"knowme-{stamp}.db"
        src = sqlite3.connect(str(self.db_path), timeout=10.0)
        dst = sqlite3.connect(str(dest_path))
        try:
            src.backup(dst)
        finally:
            dst.close()
            src.close()
        return dest_path
