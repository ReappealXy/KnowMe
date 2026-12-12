from __future__ import annotations

import math
from datetime import datetime, timedelta, timezone
from typing import Any, Dict, List, Literal, Optional
from zoneinfo import ZoneInfo

from pydantic import BaseModel, Field, field_validator, model_validator

AllowedEventKind = Literal[
    "location.fix",
    "collector.status",
    "phone.usage",
    "pc.focus",
    "pc.presence",
    "life.event",
]


def get_tz(tz_name: str):
    try:
        return ZoneInfo(tz_name)
    except Exception:
        return timezone(timedelta(hours=8))


def ms_to_local_date(ts_ms: int, tz_name: str = "Asia/Shanghai") -> str:
    tz = get_tz(tz_name)
    return datetime.fromtimestamp(ts_ms / 1000.0, tz=tz).strftime("%Y-%m-%d")


def local_day_bounds_ms(local_date: str, tz_name: str = "Asia/Shanghai") -> tuple[int, int]:
    tz = get_tz(tz_name)
    y, m, d = (int(x) for x in local_date.split("-"))
    start_dt = datetime(y, m, d, 0, 0, 0, tzinfo=tz)
    end_dt = start_dt + timedelta(days=1)
    return int(start_dt.timestamp() * 1000), int(end_dt.timestamp() * 1000)


def split_interval_by_local_days(
    start_ms: int, end_ms: int, tz_name: str = "Asia/Shanghai"
) -> List[tuple[str, int, int]]:
    """Split [start_ms, end_ms) cleanly across local midnight boundaries."""
    if end_ms <= start_ms:
        return []
    out: List[tuple[str, int, int]] = []
    cur = start_ms
    while cur < end_ms:
        d_str = ms_to_local_date(cur, tz_name)
        _, day_end = local_day_bounds_ms(d_str, tz_name)
        seg_end = min(end_ms, day_end)
        if seg_end > cur:
            out.append((d_str, cur, seg_end))
        cur = seg_end if seg_end > cur else cur + 1
    return out


class IngestEvent(BaseModel):
    event_id: str = Field(..., min_length=1, max_length=128)
    kind: AllowedEventKind
    occurred_ms: int = Field(..., gt=946684800000)  # > year 2000 in ms
    tz: str = Field(default="Asia/Shanghai", max_length=64)
    source_seq: Optional[int] = None
    payload: Dict[str, Any] = Field(default_factory=dict)

    @model_validator(mode="after")
    def validate_payload_by_kind(self) -> "IngestEvent":
        p = self.payload
        if self.kind == "location.fix":
            if "lat" not in p or "lon" not in p:
                raise ValueError("location.fix requires lat and lon")
            lat = float(p["lat"])
            lon = float(p["lon"])
            if not (math.isfinite(lat) and math.isfinite(lon)):
                raise ValueError("lat/lon must be finite numbers")
            if not (-90.0 <= lat <= 90.0 and -180.0 <= lon <= 180.0):
                raise ValueError("lat/lon out of range")
            cs = str(p.get("coord_sys", "gcj02")).lower()
            if cs not in ("gcj02", "wgs84"):
                raise ValueError("coord_sys must be gcj02 or wgs84")
        elif self.kind == "collector.status":
            if "state" not in p:
                raise ValueError("collector.status requires state")
        elif self.kind in ("phone.usage", "pc.focus"):
            app_id = p.get("app_id") or p.get("package") or p.get("exe")
            if not app_id:
                raise ValueError(f"{self.kind} requires app_id/package/exe")
            if "end_ms" in p:
                start_ms = int(p.get("start_ms", self.occurred_ms))
                end_ms = int(p["end_ms"])
                if end_ms <= start_ms:
                    raise ValueError("end_ms must be > start_ms")
        return self


class IngestBatchRequest(BaseModel):
    schema_version: int = Field(default=1, ge=1, le=1)
    batch_id: str = Field(..., min_length=1, max_length=128)
    sent_at_ms: int = Field(..., gt=0)
    events: List[IngestEvent] = Field(..., min_length=1, max_length=200)

    @field_validator("events")
    @classmethod
    def check_unique_event_ids_in_batch(cls, v: List[IngestEvent]) -> List[IngestEvent]:
        seen = set()
        for ev in v:
            if ev.event_id in seen:
                raise ValueError(f"Duplicate event_id within batch: {ev.event_id}")
            seen.add(ev.event_id)
        return v


class IngestBatchResponse(BaseModel):
    ok: bool = True
    source_id: str
    batch_id: str
    accepted_ids: List[str]
    inserted: int
    duplicates: int


class PlaceLabelCreate(BaseModel):
    label: str = Field(..., min_length=1, max_length=64)
    category: str = Field(default="other", max_length=32)
    lat: float = Field(..., ge=-90.0, le=90.0)
    lon: float = Field(..., ge=-180.0, le=180.0)
    coord_sys: Literal["gcj02", "wgs84"] = "gcj02"
    radius_m: float = Field(default=100.0, ge=20.0, le=1000.0)
    address: Optional[str] = None


class StayOverrideCreate(BaseModel):
    start_ms: int
    end_ms: int
    custom_name: str = Field(..., min_length=1, max_length=128)
    note: Optional[str] = None
