from __future__ import annotations

import json
import sqlite3
import time
from pathlib import Path
from typing import Any, Dict

from .db import KnowMeDB
from .schemas import IngestBatchRequest, IngestEvent

CURSOR_KEY = "legacy_lifelog_id"
LEGACY_SOURCE_ID = "legacy-lifelog"


def sync_legacy_lifelog_once(
    target_db: KnowMeDB, legacy_db_path: Path, batch_size: int = 200
) -> Dict[str, Any]:
    """Read-only incremental import from existing lifelog.db ordered strictly by points.id."""
    if not legacy_db_path or not legacy_db_path.is_file():
        return {"ok": False, "reason": "legacy_db_not_found", "imported": 0}

    last_id_str = target_db.get_cursor(CURSOR_KEY)
    last_id = int(last_id_str) if last_id_str is not None else 0

    uri = f"file:{legacy_db_path.as_posix()}?mode=ro"
    src_conn = sqlite3.connect(uri, uri=True, timeout=5.0)
    src_conn.row_factory = sqlite3.Row
    total_imported = 0
    total_batches = 0

    try:
        while True:
            rows = src_conn.execute(
                """SELECT id, device, ts, lat, lon, acc, alt, vel, batt, bear, raw, recv
                   FROM points
                   WHERE id > ?
                   ORDER BY id ASC
                   LIMIT ?""",
                (last_id, batch_size),
            ).fetchall()
            if not rows:
                break

            events = []
            max_id_in_batch = last_id
            for r in rows:
                row_id = int(r["id"])
                max_id_in_batch = max(max_id_in_batch, row_id)
                bs = None
                if r["raw"]:
                    try:
                        raw_obj = json.loads(r["raw"])
                        bs = raw_obj.get("bs")
                    except Exception:
                        bs = None

                payload: Dict[str, Any] = {
                    "lat": float(r["lat"]),
                    "lon": float(r["lon"]),
                    "coord_sys": "wgs84",
                    "legacy_device": r["device"] or "phone",
                    "legacy_recv_s": r["recv"],
                }
                if r["acc"] is not None:
                    payload["acc_m"] = float(r["acc"])
                if r["alt"] is not None:
                    payload["alt_m"] = float(r["alt"])
                if r["vel"] is not None:
                    payload["speed_mps"] = float(r["vel"])
                if r["bear"] is not None:
                    payload["bearing_deg"] = float(r["bear"])
                if r["batt"] is not None:
                    payload["batt_pct"] = int(round(float(r["batt"])))
                if bs is not None:
                    payload["charge_state"] = int(bs)

                events.append(
                    IngestEvent(
                        event_id=f"legacy-pt-{row_id}",
                        kind="location.fix",
                        occurred_ms=int(r["ts"]) * 1000,
                        tz="Asia/Shanghai",
                        source_seq=row_id,
                        payload=payload,
                    )
                )

            batch_req = IngestBatchRequest(
                schema_version=1,
                batch_id=f"legacy-id-{last_id + 1}-to-{max_id_in_batch}",
                sent_at_ms=int(time.time() * 1000),
                events=events,
            )
            res = target_db.ingest_batch(
                source_id=LEGACY_SOURCE_ID,
                batch=batch_req,
                cursor_update=(CURSOR_KEY, str(max_id_in_batch)),
            )
            total_imported += int(res["inserted"])
            total_batches += 1
            last_id = max_id_in_batch

        return {
            "ok": True,
            "imported": total_imported,
            "batches": total_batches,
            "last_id": last_id,
        }
    finally:
        src_conn.close()
