"""Explicit HTTPS projections for the Android client. No proxying to private APIs."""
from __future__ import annotations

import json
import re
from contextlib import closing
from datetime import date, datetime, timedelta
from hashlib import sha256
from itertools import groupby
from sqlite3 import Row
from typing import Any, Callable, Iterable, Literal

from fastapi import APIRouter, Depends, FastAPI, HTTPException, Query, Request, Response
from pydantic import BaseModel, ConfigDict, Field

from .config import Settings
from .db import IGNORED_PHONE_PACKAGES, KnowMeDB, compute_intervals_union_ms
from .journal import JournalConflict, journal_entry
from .schemas import PlaceLabelCreate, get_tz, local_day_bounds_ms
from .track import track_geojson

NO_STORE = {"Cache-Control": "no-store"}
Scope = Literal["health", "life"]
Record = dict[str, Any]
_ENTITY_TAG = r'(?:W/)?"[\x21\x23-\x7e\x80-\xff]*"'
_TAG_LIST = re.compile(rf"[ \t]*{_ENTITY_TAG}(?:[ \t]*,[ \t]*{_ENTITY_TAG})*[ \t]*")
_TAG = re.compile(_ENTITY_TAG)


def _read_snapshot(request: Request, data: Record, *, media_type: str = "application/json") -> Response:
    """Revalidate only after authorization and projection. No shared HTTP cache."""
    body = json.dumps(data, sort_keys=True, separators=(",", ":"), ensure_ascii=False, allow_nan=False).encode("utf-8")
    # Identity and gzip represent the same snapshot. Compare weakly for GET.
    tag = f'"{sha256(body).hexdigest()}"'
    headers = {**NO_STORE, "ETag": "W/" + tag}
    validators = ",".join(request.headers.getlist("if-none-match"))
    if validators.strip() == "*" or (
        _TAG_LIST.fullmatch(validators)
        and any(value.removeprefix("W/") == tag for value in _TAG.findall(validators))
    ):
        return Response(status_code=304, headers={**headers, "Vary": "Accept-Encoding"})
    return Response(body, media_type=media_type, headers=headers)


class MobileJournal(BaseModel):
    model_config = ConfigDict(extra="forbid")
    handwritten: str = Field(max_length=100_000)
    expected_revision: str = Field(min_length=1, max_length=64)


class MobilePlace(BaseModel):
    model_config = ConfigDict(extra="forbid", str_strip_whitespace=True)
    id: int | None = Field(default=None, gt=0)
    label: str = Field(min_length=1, max_length=64)
    lat: float = Field(ge=-90, le=90)
    lon: float = Field(ge=-180, le=180)
    radius_m: float = Field(default=90, ge=20, le=1000)


def _date(value: str) -> date:
    try:
        result = date.fromisoformat(value)
        if result.isoformat() != value or not 2000 <= result.year <= 9998:
            raise ValueError()
        return result
    except ValueError:
        raise HTTPException(400, "Date must be YYYY-MM-DD", headers=NO_STORE) from None


def _days(end_date: str, count: int) -> list[str]:
    end = _date(end_date)
    return [(end - timedelta(days=i)).isoformat() for i in reversed(range(count))]


def _project(record: Record, fields: str) -> Record:
    return {key: record[key] for key in fields.split() if key in record}


def _day(store: KnowMeDB, local_date: str, *, health_only: bool) -> Record:
    data = store.get_day_view(_date(local_date).isoformat(), compact=True)
    # Workouts are projected in SQL without paths, device identifiers or the raw metrics JSON.
    result = _project(data, "ok date tz health_summary workouts")
    result["sleep"] = [
        _project(row, "is_nap bed_ms wake_ms total_min deep_min light_min rem_min awake_min stages")
        for row in data["sleep"]
    ]
    if not health_only:
        result.update(_project(data, "totals spatial_segments"))
        usage = data["screen_usage"]
        for key in ("phone_timeline", "pc_timeline"):
            usage[key] = [_project(row, "start_ms end_ms app_name app_id duration_ms") for row in usage[key]]
        result["screen_usage"] = usage
    return result


def _usage_trend(day: str, timezone: str, entries: Iterable[Row]) -> Record:
    # Merge overlaps across apps as well as contiguous app switches into screen sessions.
    periods: list[tuple[int, int]] = []
    pc: list[tuple[int, int]] = []
    by_app: dict[str, list[tuple[int, int]]] = {}
    names = {}
    for entry in entries:  # ordered by start_ms
        start, end = entry["start_ms"], entry["end_ms"]
        if entry["device_kind"] == "pc":
            pc.append((start, end))
            continue
        if entry["app_id"] in IGNORED_PHONE_PACKAGES:
            continue
        names[entry["app_id"]] = entry["app_name"] or entry["app_id"]
        by_app.setdefault(entry["app_id"], []).append((start, end))
        if periods and start <= periods[-1][1]:
            periods[-1] = periods[-1][0], max(end, periods[-1][1])
        else:
            periods.append((start, end))
    apps = [
        dict(app_id=app, app_name=names[app], duration_ms=compute_intervals_union_ms(intervals))
        for app, intervals in by_app.items()
    ]
    dawn = datetime.fromisoformat(day).replace(hour=6, tzinfo=get_tz(timezone))
    cutoff = int(dawn.timestamp() * 1000)
    return dict(
        phone_ms=sum(end - start for start, end in periods),
        pc_ms=compute_intervals_union_ms(pc),
        screen_union_ms=compute_intervals_union_ms(periods + pc),
        phone_apps=sorted(apps, key=lambda app: -app["duration_ms"]),
        night_ms=sum(max(0, min(end, cutoff) - start) for start, end in periods),
        longest_ms=max((end - start for start, end in periods), default=0),
    )


def _trends(store: KnowMeDB, local_date: str, days: int, *, health_only: bool) -> Record:
    dates = _days(local_date, days)
    span = (dates[0], dates[-1])
    # Boundaries use the report timezone, including 23/25-hour days. Only scan
    # the selected metrics, never routes, titles, full workout or sleep JSON.
    bounds = [(d, *local_day_bounds_ms(d, store.report_tz)) for d in dates]
    placeholders = ",".join(["(?,?,?)"] * days)
    series: dict[str, Record] = {}
    with closing(store.connect()) as conn:
        conn.execute("BEGIN")
        rows = conn.execute(
            f"""WITH days(day,start,end) AS (VALUES {placeholders})
                SELECT day, SUM(CASE WHEN metric='steps_min' THEN val END) AS steps,
                    SUM(CASE WHEN metric='calories_min' THEN val END) AS kcal,
                    AVG(CASE WHEN metric='heart_rate' AND val>20 THEN val END) AS hr,
                    AVG(CASE WHEN metric='stress' AND val>0 THEN val END) AS stress,
                    AVG(CASE WHEN metric='spo2' AND val>50 THEN val END) AS spo2
                FROM days LEFT JOIN health_timeseries ON ts_ms>=start AND ts_ms<end GROUP BY day""",
            [value for row in bounds for value in row],
        )
        for row in rows:
            series[row["day"]] = dict(
                date=row["day"], sleep_min=None,
                steps=round(row["steps"]) if (row["steps"] or 0) > 0 else None,
                active_kcal=round(row["kcal"]) if (row["kcal"] or 0) > 0 else None,
                hr_avg=round(row["hr"]) if row["hr"] else None,
                stress_avg=round(row["stress"]) if row["stress"] else None,
                spo2_avg=round(row["spo2"], 1) if row["spo2"] else None,
            )
        for day, minutes in conn.execute(
            "SELECT local_date,SUM(total_min) FROM sleep_records WHERE local_date BETWEEN ? AND ? GROUP BY local_date",
            span,
        ):
            series[day]["sleep_min"] = minutes
        if not health_only:
            for day in dates:
                series[day].update(distance_m=0, stays_count=0, trip_count=0,
                                   phone_ms=0, pc_ms=0, screen_union_ms=0, phone_apps=[], night_ms=0, longest_ms=0)
            for day, meters, stops, trips in conn.execute(
                """SELECT local_date, SUM(CASE WHEN seg_type='trip' THEN distance_m ELSE 0 END),
                          SUM(seg_type IN ('stay','brief_stop')), SUM(seg_type='trip')
                   FROM spatial_segments WHERE local_date BETWEEN ? AND ? GROUP BY local_date""", span,
            ):
                series[day].update(distance_m=round(meters or 0, 1), stays_count=stops, trip_count=trips)
            usage = conn.execute(
                """SELECT local_date, device_kind, start_ms, end_ms, app_id, app_name
                   FROM usage_sessions WHERE local_date BETWEEN ? AND ? ORDER BY local_date, start_ms""", span,
            )
            for day, entries in groupby(usage, key=lambda row: row["local_date"]):
                series[day].update(_usage_trend(day, store.report_tz, entries))
    return dict(ok=True, days=[series[day] for day in dates])


def _status(store: KnowMeDB, *, health_only: bool) -> Record:
    with closing(store.connect()) as conn:
        health_ms = conn.execute(
            """SELECT MAX(ts) FROM (
                   SELECT MAX(ts_ms) AS ts FROM health_timeseries
                   UNION ALL SELECT MAX(wake_ms) FROM sleep_records
                   UNION ALL SELECT MAX(end_ms) FROM workouts WHERE source='mihealth')"""
        ).fetchone()[0]
        success = conn.execute(
            "SELECT updated_ms FROM sync_cursors WHERE stream_key='mihealth_last_sync'"
        ).fetchone()
        outcome = conn.execute(
            "SELECT cursor_val,updated_ms FROM sync_cursors WHERE stream_key='mihealth_result'"
        ).fetchone()
        last_ok = success[0] if success else None
        error = outcome[0] if outcome and outcome[1] >= (last_ok or 0) else None
        state = "failed" if error else ("succeeded" if outcome or success else "idle")
        result = dict(
            ok=True, health_ms=health_ms,
            sync=dict(state=state, error=error or None, last_success_ms=last_ok,
                      updated_ms=max(last_ok or 0, outcome[1] if outcome else 0) or None),
        )
        if not health_only:
            result["gps_ms"] = conn.execute(
                "SELECT MAX(ts_ms) FROM location_points WHERE is_outlier=0"
            ).fetchone()[0]
            for device in ("phone", "pc"):
                result[device + "_ms"] = conn.execute(
                    "SELECT MAX(end_ms) FROM usage_sessions WHERE device_kind=?", (device,)
                ).fetchone()[0]
    return result


def _history(store: KnowMeDB, local_date: str, days: int) -> Record:
    dates = _days(local_date, days)
    combined = track_geojson([], "gcj02")
    for day in dates:
        segments = store.get_published_track(day)
        if days > 1:
            # Only thin the multi-day overview. Keep both endpoints and each original break.
            for segment in segments:
                path = segment.get("matched_path") or segment.get("raw_path")
                if path and len(path) > 128:
                    segment["matched_path" if segment.get("matched_path") else "raw_path"] = [
                        path[round(i * (len(path) - 1) / 127)] for i in range(128)
                    ]
        for feature in track_geojson(segments, "gcj02")["features"]:
            feature["properties"]["date"] = day
            combined["features"].append(feature)
    with closing(store.connect()) as conn:
        combined["gaps"] = [
            dict(row) for row in conn.execute(
                """SELECT local_date AS date, start_ms, end_ms, gap_reason FROM spatial_segments
                   WHERE seg_type='gap' AND local_date BETWEEN ? AND ? ORDER BY start_ms""",
                (dates[0], dates[-1]),
            )
        ]
    return combined


def journal_response(cfg: Settings, data: Record, **kwargs: Any) -> Record:
    try:
        return journal_entry(cfg.data_dir / "journals", data["date"], data, cfg.report_tz, **kwargs)
    except JournalConflict:
        raise HTTPException(409, "日记已变动，请重新读取并核对内容", headers=NO_STORE) from None
    except ValueError:
        raise HTTPException(400, "日记内容格式不正确", headers=NO_STORE) from None


def _journal_routes(router: APIRouter, path: str, cfg: Settings, store: KnowMeDB) -> None:
    @router.get(path)
    def read_journal(local_date: str, response: Response) -> Record:
        response.headers.update(NO_STORE)
        data = store.get_day_view(_date(local_date).isoformat(), compact=True)
        entry = journal_response(cfg, data)
        entry.pop("markdown")
        return entry

    @router.post(path)
    def save_journal(local_date: str, body: MobileJournal, response: Response) -> Record:
        response.headers.update(NO_STORE)
        data = store.get_day_view(_date(local_date).isoformat(), compact=True)
        entry = journal_response(cfg, data, **body.model_dump())
        entry.pop("markdown")
        return entry


def register_private_mobile(app: FastAPI, cfg: Settings, store: KnowMeDB,
                            admin: Callable, private: Callable) -> None:
    @app.post("/api/v1/mobile/access-token/{scope}", dependencies=[Depends(admin)])
    def create_access(scope: Scope) -> Record:
        return dict(ok=True, scope=scope, token=store.rotate_mobile_access(scope))

    @app.delete("/api/v1/mobile/access-token/{scope}", dependencies=[Depends(admin)])
    def revoke_access(scope: Scope) -> Record:
        return dict(ok=True, scope=scope, revoked=store.revoke_mobile_access(scope))

    desktop = APIRouter(dependencies=[Depends(private)])
    _journal_routes(desktop, "/api/v1/mobile-journal/{local_date}", cfg, store)
    app.include_router(desktop)


def register_public_mobile(app: FastAPI, cfg: Settings, store: KnowMeDB) -> None:
    def require_access(request: Request, response: Response) -> str:
        response.headers.update(NO_STORE)
        if request.url.scheme != "https":
            raise HTTPException(403, "HTTPS required", headers=NO_STORE)
        auth = request.headers.getlist("authorization")
        if len(auth) != 1 or not auth[0].lower().startswith("bearer "):
            raise HTTPException(401, "Mobile token required", headers=NO_STORE)
        token = auth[0][7:]
        scope = store.mobile_access_scope(token)
        if scope is None and cfg.allows_mobile_life(token):
            scope = "life"
        if scope is None:
            raise HTTPException(401, "Invalid or revoked mobile token", headers=NO_STORE)
        if any(key != "days" for key in request.query_params) or len(request.query_params.getlist("days")) > 1:
            raise HTTPException(400, "Unexpected query parameters", headers=NO_STORE)
        return scope

    def require_life(scope: str = Depends(require_access)) -> None:
        if scope != "life":
            raise HTTPException(403, "Life access required", headers=NO_STORE)

    health = APIRouter(prefix="/api/v1/mobile/health", dependencies=[Depends(require_access)])
    life = APIRouter(prefix="/api/v1/mobile", dependencies=[Depends(require_life)])

    @health.get("/dates")
    def health_dates(request: Request) -> Response:
        return _read_snapshot(request, dict(ok=True, dates=store.get_mihealth_dates()))

    @health.get("/status")
    def health_status(request: Request) -> Response:
        return _read_snapshot(request, _status(store, health_only=True))

    @health.get("/trends/{local_date}")
    def health_trends(request: Request, local_date: str, days: int = Query(7, ge=1, le=31)) -> Response:
        return _read_snapshot(request, _trends(store, local_date, days, health_only=True))

    @health.get("/{local_date}")
    def health_day(request: Request, local_date: str) -> Response:
        return _read_snapshot(request, _day(store, local_date, health_only=True))

    @life.get("/dates")
    def record_dates(request: Request) -> Response:
        with closing(store.connect()) as conn:
            track_dates = [row[0] for row in conn.execute(
                """SELECT DISTINCT local_date FROM spatial_segments
                   WHERE seg_type IN ('stay','brief_stop','trip') ORDER BY local_date"""
            )]
        return _read_snapshot(request, dict(ok=True, health_dates=store.get_mihealth_dates(), track_dates=track_dates))

    @life.get("/status")
    def status(request: Request) -> Response:
        return _read_snapshot(request, _status(store, health_only=False))

    @life.get("/day/{local_date}")
    def full_day(request: Request, local_date: str) -> Response:
        return _read_snapshot(request, _day(store, local_date, health_only=False))

    @life.get("/trends/{local_date}")
    def trends(request: Request, local_date: str, days: int = Query(7, ge=1, le=31)) -> Response:
        return _read_snapshot(request, _trends(store, local_date, days, health_only=False))

    @life.get("/history/{local_date}")
    def history(request: Request, local_date: str, days: int = Query(1, ge=1, le=7)) -> Response:
        return _read_snapshot(request, _history(store, local_date, days), media_type="application/geo+json")

    @life.get("/places")
    def places() -> Record:
        return dict(ok=True, places=[
            dict(id=row["id"], label=row["label"], lat=row["gcj_lat"], lon=row["gcj_lon"], radius_m=row["radius_m"])
            for row in store.list_place_labels()
        ])

    @life.post("/places")
    def save_place(body: MobilePlace) -> Record:
        item = PlaceLabelCreate(**body.model_dump(exclude={"id"}), category="custom")
        try:
            return dict(ok=True, place_id=store.add_place_label(item, replace_id=body.id))
        except KeyError:
            raise HTTPException(404, "Place not found", headers=NO_STORE) from None

    @life.delete("/places/{place_id}")
    def delete_place(place_id: int) -> Record:
        return dict(ok=True, deleted=store.delete_place_label(place_id))

    _journal_routes(life, "/journal/{local_date}", cfg, store)
    app.include_router(health)
    app.include_router(life)
