from __future__ import annotations

from collections import defaultdict
from datetime import datetime
from typing import TYPE_CHECKING, Any, Dict, List, Optional, Tuple

from .amap_client import AmapClient
from .coords import bearing_deg, haversine_m
from .db import KnowMeDB
from .schemas import get_tz, local_day_bounds_ms

if TYPE_CHECKING:
    from .llm_client import LLMClient

# Prefer retail/service/office/food POIs over generic ATM/doorway sub-POIs when picking display name
LOW_PRIORITY_POI_KEYWORDS = ("24小时自助", "ATM", "停车场", "出入口", "东门", "西门", "南门", "北门", "公厕")


def _distance(a: Dict[str, Any], b: Dict[str, Any]) -> float:
    return haversine_m(a["gcj_lat"], a["gcj_lon"], b["gcj_lat"], b["gcj_lon"])


def _network_fix(pt: Dict[str, Any]) -> bool:
    return pt.get("loc_type") in (2, 4, 5, 6, 9, 12)


def _weak_fix(pt: Dict[str, Any]) -> bool:
    return _network_fix(pt) or (pt.get("acc_m") or 0) >= 40


def _drift_candidate(pt: Dict[str, Any]) -> bool:
    # A degraded GPS fix can also carry a stale non-zero speed.
    limit = 4.0 if (pt.get("acc_m") or 0) >= 80 else 1.5
    return _weak_fix(pt) and (pt.get("speed_mps") or 0) <= limit


def _stationary_jump_end(points: List[Dict[str, Any]], start: int, before: Dict[str, Any]) -> int:
    """Skip an isolated cluster of repeated indoor fixes only after a return."""
    first = points[start]
    if not _drift_candidate(first):
        return start
    if first["ts_ms"] - before["ts_ms"] > 90_000 or _distance(before, first) < 180:
        return start
    end = start + 1
    while end < len(points):
        pt = points[end]
        if not _drift_candidate(pt) or _distance(first, pt) > 55:
            break
        if pt["ts_ms"] - first["ts_ms"] > 180_000:
            return start
        end += 1
    if end == len(points):
        return start
    after = points[end]
    if (after["ts_ms"] - points[end - 1]["ts_ms"] <= 180_000
            and _distance(before, after) <= 100 and _distance(first, after) >= 180
            and max(before.get("speed_mps") or 0, after.get("speed_mps") or 0) < 4.8):
        return end
    return start


def _break_trip(a: Dict[str, Any], b: Dict[str, Any]) -> bool:
    """Leave an explicit gap rather than charge a doubtful shortcut as travel."""
    seconds = (b["ts_ms"] - a["ts_ms"]) / 1000.0
    if seconds > 180:
        return True
    meters = _distance(a, b)
    if meters <= 120:
        return False
    # Allow for both accuracy radii. Fast, consistent GPS samples (e.g. rail)
    # are not evidence of drift just because the distance is large.
    net = meters - (a.get("acc_m") or 0) - (b.get("acc_m") or 0)
    speed = max(a.get("speed_mps") or 0, b.get("speed_mps") or 0)
    weak = _weak_fix(a) or _weak_fix(b)
    speed_limit = 80 if weak else max(80, speed * 1.6)
    if net > speed_limit * seconds:
        return True
    if seconds > 90 and net > 400 and speed < 2 and all(
        p.get("speed_mps") is not None for p in (a, b)
    ):
        return True
    if weak:
        return net > max(90, max(2.0, speed * 1.6) * seconds)
    return False


def detect_outliers_and_clean(points: List[Dict[str, Any]]) -> Tuple[List[Dict[str, Any]], List[int]]:
    """Filter lagging coarse cell-tower snapbacks & bidirectional hairpin spikes."""
    if not points:
        return [], []

    outlier_ids: List[int] = []
    stage1: List[Dict[str, Any]] = []
    last_good_sat_ts: Optional[int] = None
    last_good_pt: Optional[Dict[str, Any]] = None

    for pt in points:
        acc = float(pt["acc_m"]) if pt.get("acc_m") is not None else 25.0
        # Network fixes can carry a placeholder altitude of zero. A GPS fix
        # near sea level, on the other hand, is perfectly legitimate.
        loc_type = pt.get("loc_type")
        has_alt = pt.get("alt_m") is not None and (loc_type == 1 or pt["alt_m"] != 0)

        # Extreme coarse cell-tower fix (>120m)
        if acc > 120.0 or (loc_type == 6 and acc > 80.0):
            outlier_ids.append(int(pt["id"]))
            continue

        is_high_trust = (acc <= 18.0) or (has_alt and acc <= 25.0) or (loc_type in (1, 5) and acc <= 25.0)

        # Preserve the legacy filter for records without a source. For known
        # sources wait for the return below; a genuine new destination is not
        # an outlier just because the first indoor fix is weak.
        if (
            loc_type is None
            and not is_high_trust
            and not has_alt
            and acc >= 30.0
            and last_good_sat_ts is not None
            and last_good_pt is not None
            and 0 <= (pt["ts_ms"] - last_good_sat_ts) <= 90_000
        ):
            if _distance(last_good_pt, pt) > 120:
                outlier_ids.append(int(pt["id"]))
                continue

        if is_high_trust:
            last_good_sat_ts = pt["ts_ms"]
            last_good_pt = pt
        stage1.append(pt)

    # Pass 2: check repeated stale coordinates before single-point spikes.
    cleaned: List[Dict[str, Any]] = []
    n = len(stage1)
    i = 0
    while i < n:
        if 0 < i < n - 1 and cleaned:
            a = cleaned[-1]
            end = _stationary_jump_end(stage1, i, a)
            if end > i:
                outlier_ids.extend(int(pt["id"]) for pt in stage1[i:end])
                i = end
                continue
            b = stage1[i]
            c = stage1[i + 1]
            dt_ab = max(1.0, (b["ts_ms"] - a["ts_ms"]) / 1000.0)
            dt_bc = max(1.0, (c["ts_ms"] - b["ts_ms"]) / 1000.0)
            d_ab = _distance(a, b)
            d_bc = _distance(b, c)
            d_ac = _distance(a, c)
            v_ab = d_ab / dt_ab
            v_bc = d_bc / dt_bc

            # Impossible ground jump (>45 m/s = 162 km/h) or sharp hairpin snapback
            is_spike = (
                (d_ab > 150.0 and (v_ab > 45.0 or v_bc > 45.0) and d_ac < 0.5 * (d_ab + d_bc))
                or (d_ab > 250.0 and d_bc > 250.0 and d_ac < 0.35 * (d_ab + d_bc))
            )
            if is_spike:
                outlier_ids.append(int(b["id"]))
                i += 1
                continue
        cleaned.append(stage1[i])
        i += 1

    return cleaned, outlier_ids


def _time_weighted_centroid(cluster: List[Dict[str, Any]]) -> Tuple[float, float]:
    """Compute (gcj_lat, gcj_lon) weighted by dwell time * accuracy confidence (dt / acc^2)."""
    if len(cluster) == 1:
        return float(cluster[0]["gcj_lat"]), float(cluster[0]["gcj_lon"])

    w_sum = 0.0
    lat_sum = 0.0
    lon_sum = 0.0
    m = len(cluster)
    for idx, pt in enumerate(cluster):
        prev_dt = (pt["ts_ms"] - cluster[idx - 1]["ts_ms"]) / 2000.0 if idx > 0 else 5.0
        next_dt = (cluster[idx + 1]["ts_ms"] - pt["ts_ms"]) / 2000.0 if idx + 1 < m else 5.0
        # Cap per-point dwell contribution at 15 min so long sleep silence doesn't over-dominate single noisy point
        dt_s = max(1.0, min(900.0, prev_dt) + min(900.0, next_dt))
        acc = max(5.0, float(pt.get("acc_m") or 20.0))
        weight = dt_s / (acc * acc)
        w_sum += weight
        lat_sum += float(pt["gcj_lat"]) * weight
        lon_sum += float(pt["gcj_lon"]) * weight

    return lat_sum / w_sum, lon_sum / w_sum


def _extract_raw_stays(
    points: List[Dict[str, Any]],
    major_radius_m: float = 115.0,
    major_min_s: int = 8 * 60,
    brief_radius_m: float = 55.0,
    brief_min_s: int = 3 * 60,
    max_internal_gap_s: int = 45 * 60,
) -> List[Tuple[int, int, str]]:
    """Return non-overlapping (start_idx, end_idx, 'stay'|'brief_stop') index spans."""
    spans: List[Tuple[int, int, str]] = []
    n = len(points)
    i = 0
    while i < n:
        # 1) Try major stay (115m, >= 8 min)
        j = i
        anchor_lat, anchor_lon = points[i]["gcj_lat"], points[i]["gcj_lon"]
        while j + 1 < n:
            gap_s = (points[j + 1]["ts_ms"] - points[j]["ts_ms"]) / 1000.0
            if gap_s > max_internal_gap_s:
                break
            d = haversine_m(anchor_lat, anchor_lon, points[j + 1]["gcj_lat"], points[j + 1]["gcj_lon"])
            if d > major_radius_m:
                break
            j += 1

        dur_s = (points[j]["ts_ms"] - points[i]["ts_ms"]) // 1000
        if j > i and dur_s >= major_min_s:
            spans.append((i, j, "stay"))
            i = j + 1
            continue

        # 2) Try high-precision brief stop (55m, 3~8 min, avg acc <= 25m)
        jb = i
        while jb + 1 < n:
            gap_s = (points[jb + 1]["ts_ms"] - points[jb]["ts_ms"]) / 1000.0
            if gap_s > 10 * 60:
                break
            d = haversine_m(anchor_lat, anchor_lon, points[jb + 1]["gcj_lat"], points[jb + 1]["gcj_lon"])
            if d > brief_radius_m:
                break
            jb += 1
        dur_b = (points[jb]["ts_ms"] - points[i]["ts_ms"]) // 1000
        if jb > i and dur_b >= brief_min_s:
            accs = [float(p.get("acc_m") or 25.0) for p in points[i : jb + 1]]
            if sum(accs) / len(accs) <= 25.0:
                spans.append((i, jb, "brief_stop"))
                i = jb + 1
                continue

        i += 1

    # Merge adjacent stays within 15 minutes if centroids are within 120m and no far excursion in between
    merged: List[Tuple[int, int, str]] = []
    for s_idx, e_idx, kind in spans:
        if not merged:
            merged.append((s_idx, e_idx, kind))
            continue
        ps, pe, pkind = merged[-1]
        gap_s = (points[s_idx]["ts_ms"] - points[pe]["ts_ms"]) / 1000.0
        if gap_s <= 15 * 60:
            clat1, clon1 = _time_weighted_centroid(points[ps : pe + 1])
            clat2, clon2 = _time_weighted_centroid(points[s_idx : e_idx + 1])
            if haversine_m(clat1, clon1, clat2, clon2) <= 120.0:
                between = points[pe + 1 : s_idx]
                if all(
                    haversine_m(clat1, clon1, bp["gcj_lat"], bp["gcj_lon"]) <= 180.0
                    for bp in between
                ):
                    new_dur = (points[e_idx]["ts_ms"] - points[ps]["ts_ms"]) // 1000
                    new_kind = "stay" if (pkind == "stay" or kind == "stay" or new_dur >= major_min_s) else "brief_stop"
                    merged[-1] = (ps, e_idx, new_kind)
                    continue
        merged.append((s_idx, e_idx, kind))

    return merged


def _preserve_moving_edges(
    points: List[Dict[str, Any]], spans: List[Tuple[int, int, str]]
) -> List[Tuple[int, int, str]]:
    """A place radius identifies a stay, but walking to/from it is part of the trip."""
    def edge(start: int, limit: int, step: int) -> int:
        # Look into an existing stay only from an adjacent journey. Require
        # continuous, accurate GPS observations, not a jump to an indoor fix.
        outside = start - step
        if not (0 <= outside < len(points)):
            return start
        if abs(points[outside]["ts_ms"] - points[start]["ts_ms"]) > 60_000:
            return start
        end = start
        moving = 0
        distance = 0.0
        for i in range(start, limit, step):
            p = points[i]
            if p.get("loc_type") != 1 or not 0 < (p.get("acc_m") or 0) <= 25:
                break
            if abs(p["ts_ms"] - points[start]["ts_ms"]) > 120_000:
                break
            if i != start:
                prev = points[i - step]
                dt = abs(p["ts_ms"] - prev["ts_ms"]) / 1000
                delta = haversine_m(prev["gcj_lat"], prev["gcj_lon"], p["gcj_lat"], p["gcj_lon"])
                if not 0 < dt <= 45 or delta > 45 * dt:
                    break
                distance += delta
            if (p.get("speed_mps") or 0) >= 0.8:
                moving += 1
                if distance >= 12 and moving >= 2:
                    end = i
        return end

    result = []
    for index, (start, end, kind) in enumerate(spans):
        left = spans[index - 1][1] if index else -1
        right = spans[index + 1][0] if index + 1 < len(spans) else len(points)
        arrival = edge(start, end, 1) if start > left + 1 else start
        departure = edge(end, start, -1) if end + 1 < right else end
        minimum = 480_000 if kind == "stay" else 180_000
        if points[departure]["ts_ms"] - points[arrival]["ts_ms"] < minimum:
            arrival, departure = start, end
        result.append((arrival, departure, kind))
    return result


def _match_vehicle_core(
    amap: AmapClient, points: List[Dict[str, Any]], raw: List[List[float]]
) -> Optional[Tuple[List[List[float]], float]]:
    # Reserve both observed endpoints and slow approaches. A road matcher
    # can otherwise move a pedestrian entrance onto the closest road.
    fast = [i for i in range(1, len(points) - 1) if (points[i].get("speed_mps") or 0) >= 4.8]
    if len(fast) < 3:
        return None
    first, last = fast[0], fast[-1]
    # Sustained travel above 162 km/h is not a reliable candidate for driving
    # directions. Keep those observations, including long straight rail tracks.
    if any(all((p.get("speed_mps") or 0) > 45 for p in points[i:i + 3])
           for i in range(first, last - 1)):
        return None
    snapped = amap.grasp_driving_road(points[first:last + 1])
    if not snapped or len(snapped[0]) < 2:
        return None
    road, _ = snapped

    def meters(a: List[float], b: List[float]) -> float:
        return haversine_m(a[1], a[0], b[1], b[0])

    # At a junction the matcher can extend a road past the actual exit.
    # Move the join inward to a nearby observed vertex, never across a loop.
    def join(index: int, step: int) -> Optional[Tuple[int, int]]:
        window = min(20, max(1, len(road) // 4))
        candidates = range(window) if step == 1 else range(len(road)-1, len(road)-window-1, -1)
        for offset in range(min(4, (last-first)//2 + 1)):
            i = index + step * offset
            j = min(candidates, key=lambda k: meters(raw[i], road[k]))
            if meters(raw[i], road[j]) <= 25:
                return i, j
        return None

    start, finish = join(first, 1), join(last, -1)
    if not start or not finish or finish[0] - start[0] < 2 or finish[1] <= start[1]:
        return None
    core = road[start[1]:finish[1]+1]
    observed = raw[start[0]:finish[0]+1]
    longest = max(meters(a, b) for a, b in zip(observed, observed[1:]))
    if any(meters(a, b) > max(250, longest * 2) for a, b in zip(core, core[1:])):
        return None
    path = raw[:start[0]] + core + raw[finish[0]+1:]
    return path, round(sum(meters(a, b) for a, b in zip(path, path[1:])), 1)


def _pick_best_poi_name(
    aoi_name: Optional[str], pois: List[Dict[str, Any]], formatted_addr: str
) -> str:
    """Choose crispest human-readable shop or building name from Amap candidates."""
    for p in pois:
        nm = p.get("name") or ""
        dist = float(p.get("distance_m") or 999.0)
        if dist <= 45.0 and nm and not any(kw in nm for kw in LOW_PRIORITY_POI_KEYWORDS):
            if aoi_name and aoi_name not in nm:
                return f"{aoi_name} · {nm}"
            return nm
    if aoi_name:
        return aoi_name
    if pois:
        return pois[0].get("name") or formatted_addr or "未知停留点"
    return formatted_addr or "未知停留点"


def compute_day_spatial_segments(
    db: KnowMeDB,
    local_date: str,
    amap: Optional[AmapClient] = None,
    llm: Optional["LLMClient"] = None,
    enable_regeo: bool = True,
    enable_grasproad: bool = True,
) -> bool:
    """Recompute stays, trips, and honest gaps for local_date outside DB write transactions."""
    day_start, day_end = local_day_bounds_ms(local_date, db.report_tz)
    pad_ms = 30 * 60 * 1000

    conn = db.connect()
    try:
        st = conn.execute(
            "SELECT input_rev FROM day_state WHERE local_date=?", (local_date,)
        ).fetchone()
        expected_rev = int(st["input_rev"]) if st else 1

        pt_rows = conn.execute(
            """SELECT * FROM location_points
               WHERE ts_ms >= ? AND ts_ms < ?
               ORDER BY ts_ms ASC, id ASC""",
            (day_start - pad_ms, day_end + pad_ms),
        ).fetchall()
        points = [dict(r) for r in pt_rows]

        hb_rows = conn.execute(
            """SELECT ts_ms, state FROM collector_status
               WHERE ts_ms >= ? AND ts_ms < ?
               ORDER BY ts_ms ASC""",
            (day_start - pad_ms, day_end + pad_ms),
        ).fetchall()
        heartbeats = [dict(r) for r in hb_rows]

        labels = [dict(r) for r in conn.execute("SELECT * FROM place_labels").fetchall()]
        overrides = [
            dict(r)
            for r in conn.execute(
                "SELECT * FROM stay_overrides WHERE start_ms < ? AND end_ms > ? ORDER BY id DESC",
                (day_end, day_start),
            ).fetchall()
        ]
        phone_usage_rows = [
            dict(r)
            for r in conn.execute(
                "SELECT app_id, app_name, start_ms, end_ms, duration_ms FROM usage_sessions WHERE local_date=? AND device_kind='phone'",
                (local_date,),
            ).fetchall()
        ]
    finally:
        conn.close()

    cleaned, outlier_ids = detect_outliers_and_clean(points)
    # Padding supplies context only. Never publish flags for a neighbouring day.
    day_ids = {p["id"] for p in points if day_start <= p["ts_ms"] < day_end}
    outlier_ids = [pid for pid in outlier_ids if pid in day_ids]
    day_pts = [p for p in cleaned if p["id"] in day_ids]
    if not day_pts:
        return db.publish_spatial_day(local_date, expected_rev, [], outlier_ids)

    stay_spans = _preserve_moving_edges(day_pts, _extract_raw_stays(day_pts))
    segments: List[Dict[str, Any]] = []

    def _has_stationary_heartbeat(t1: int, t2: int) -> bool:
        return any(
            t1 <= hb["ts_ms"] <= t2 and "stationary" in str(hb.get("state", "")).lower()
            for hb in heartbeats
        )

    def _emit_moving_or_gaps(run_pts: List[Dict[str, Any]]) -> None:
        if len(run_pts) < 2:
            return
        # Never road-match or draw a trip across a prolonged loss of fixes.
        sub_runs: List[List[Dict[str, Any]]] = [[run_pts[0]]]

        for k in range(1, len(run_pts)):
            p_prev, p_cur = run_pts[k - 1], run_pts[k]
            if _break_trip(p_prev, p_cur):
                sub_runs.append([p_cur])
            else:
                sub_runs[-1].append(p_cur)

        for idx_r, srun in enumerate(sub_runs):
            if len(srun) >= 2:
                dur_s = max(1, (srun[-1]["ts_ms"] - srun[0]["ts_ms"]) // 1000)
                obs_dist = 0.0
                enriched: List[Dict[str, Any]] = []
                speeds: List[float] = []
                for pi, p in enumerate(srun):
                    cp = dict(p)
                    if pi > 0:
                        prev_p = srun[pi - 1]
                        step_d = haversine_m(
                            prev_p["gcj_lat"], prev_p["gcj_lon"], p["gcj_lat"], p["gcj_lon"]
                        )
                        step_dt = max(1.0, (p["ts_ms"] - prev_p["ts_ms"]) / 1000.0)
                        obs_dist += step_d
                        if cp.get("speed_mps") is None:
                            cp["speed_mps"] = step_d / step_dt
                        if cp.get("bearing_deg") is None and step_d >= 12.0:
                            cp["bearing_deg"] = bearing_deg(
                                prev_p["gcj_lat"], prev_p["gcj_lon"], p["gcj_lat"], p["gcj_lon"]
                            )
                    if cp.get("speed_mps") is not None:
                        speeds.append(float(cp["speed_mps"]))
                    enriched.append(cp)

                if obs_dist >= 35.0:
                    avg_spd = obs_dist / dur_s
                    p80_spd = sorted(speeds)[int(len(speeds) * 0.8)] if speeds else avg_spd
                    if p80_spd > 6.0 or avg_spd > 4.8:
                        mode = "vehicle"
                    elif p80_spd > 2.3 or avg_spd > 1.9:
                        mode = "bike"
                    else:
                        mode = "walk"

                    raw_coords = [
                        [round(float(x["gcj_lon"]), 6), round(float(x["gcj_lat"]), 6)]
                        for x in enriched
                    ]
                    matched_coords = None
                    final_dist = round(obs_dist, 1)
                    if (
                        mode == "vehicle"
                        and enable_grasproad
                        and amap is not None
                        and amap.enabled
                    ):
                        snapped = _match_vehicle_core(amap, enriched, raw_coords)
                        if snapped is not None:
                            matched_coords, road_dist = snapped
                            if road_dist > 0:
                                final_dist = road_dist

                    segments.append(
                        {
                            "seg_type": "trip",
                            "start_ms": int(srun[0]["ts_ms"]),
                            "end_ms": int(srun[-1]["ts_ms"]),
                            "duration_s": int(dur_s),
                            "distance_m": final_dist,
                            "mode_guess": mode,
                            "raw_path": raw_coords,
                            "matched_path": matched_coords,
                            "point_count": len(srun),
                        }
                    )

            # Check if a gap follows this sub_run
            if idx_r < len(sub_runs) - 1:
                g_start = int(srun[-1]["ts_ms"])
                g_end = int(sub_runs[idx_r + 1][0]["ts_ms"])
                if g_end > g_start:
                    reason = (
                        "stationary_power_save"
                        if _has_stationary_heartbeat(g_start, g_end)
                        else "signal_or_process_gap"
                    )
                    segments.append(
                        {
                            "seg_type": "gap",
                            "start_ms": g_start,
                            "end_ms": g_end,
                            "duration_s": (g_end - g_start) // 1000,
                            "gap_reason": reason,
                        }
                    )

    cursor_idx = 0
    for s_idx, e_idx, stay_kind in stay_spans:
        if s_idx > cursor_idx:
            # Include boundary endpoints so trips touch stay arrival/departure smoothly
            _emit_moving_or_gaps(day_pts[cursor_idx : s_idx + 1])

        cluster = day_pts[s_idx : e_idx + 1]
        s_ms = int(cluster[0]["ts_ms"])
        e_ms = int(cluster[-1]["ts_ms"])
        dur_s = max(1, (e_ms - s_ms) // 1000)
        clat, clon = _time_weighted_centroid(cluster)

        place_id: Optional[int] = None
        place_name: Optional[str] = None
        address: Optional[str] = None
        name_source: str = "coords_only"
        candidates: List[Dict[str, Any]] = []

        # L1: Single-stay user override
        for ov in overrides:
            if int(ov["start_ms"]) < e_ms and int(ov["end_ms"]) > s_ms:
                place_name = ov["custom_name"]
                name_source = "override"
                break

        # L2: Private saved place geofence label
        if not place_name:
            best_lbl = None
            best_d = 1e9
            for lbl in labels:
                d_lbl = haversine_m(clat, clon, float(lbl["gcj_lat"]), float(lbl["gcj_lon"]))
                if d_lbl <= float(lbl["radius_m"]) and d_lbl < best_d:
                    best_d = d_lbl
                    best_lbl = lbl
            if best_lbl is not None:
                place_id = int(best_lbl["id"])
                place_name = str(best_lbl["label"])
                address = best_lbl.get("address")
                name_source = "label"

        # L3: On-site Wi-Fi fingerprint POI/AOI from Amap Android Location SDK
        top_aoi: Optional[str] = None
        top_poi: Optional[str] = None
        if not place_name:
            poi_votes: Dict[str, float] = defaultdict(float)
            aoi_votes: Dict[str, float] = defaultdict(float)
            for idx_c, cp in enumerate(cluster):
                dt_w = (
                    (cluster[idx_c + 1]["ts_ms"] - cp["ts_ms"]) / 1000.0
                    if idx_c + 1 < len(cluster)
                    else 15.0
                )
                dt_w = max(1.0, min(600.0, dt_w))
                if cp.get("poi_name"):
                    poi_votes[str(cp["poi_name"])] += dt_w
                if cp.get("aoi_name"):
                    aoi_votes[str(cp["aoi_name"])] += dt_w
                if not address and cp.get("address"):
                    address = str(cp["address"])

            top_aoi = max(aoi_votes.items(), key=lambda kv: kv[1])[0] if aoi_votes else None
            top_poi = max(poi_votes.items(), key=lambda kv: kv[1])[0] if poi_votes else None
            if top_poi or top_aoi:
                if top_aoi and top_poi and top_aoi not in top_poi:
                    place_name = f"{top_aoi} · {top_poi}"
                else:
                    place_name = top_poi or top_aoi
                name_source = "amap_wifi_poi"

        # L4: Local grid cache -> Amap Web Service regeo + place/around fallback
        cached_aoi: Optional[str] = None
        if not place_name or not candidates:
            grid_key = f"{clon:.4f},{clat:.4f}"
            cached = db.get_regeo_cache(grid_key)
            if cached is None and enable_regeo and amap is not None and amap.enabled:
                fetched = amap.reverse_geocode_and_around(clon, clat)
                if fetched is not None:
                    db.put_regeo_cache(
                        grid_key,
                        fetched["formatted_addr"],
                        fetched["aoi_name"],
                        fetched["pois"],
                    )
                    cached = fetched

            if cached is not None:
                candidates = cached.get("pois") or []
                cached_aoi = cached.get("aoi_name")
                if not address:
                    address = cached.get("formatted_addr")
                if not place_name:
                    place_name = _pick_best_poi_name(
                        cached_aoi,
                        candidates,
                        cached.get("formatted_addr") or "",
                    )
                    name_source = "amap_regeo"

        # L5: Multimodal LLM Commonsense Judge (refines ambiguous regeo/Wi-Fi shops using charging + App usage!)
        if name_source not in ("override", "label") and llm is not None and dur_s >= 5 * 60:
            batts = [int(cp["batt_pct"]) for cp in cluster if cp.get("batt_pct") is not None]
            charging_occurred = any(cp.get("charge_state") in (2, 3) for cp in cluster) or (
                len(batts) >= 2 and (max(batts) - batts[0]) >= 3
            )
            app_dur: Dict[str, int] = defaultdict(int)
            for ur in phone_usage_rows:
                ov_s = max(s_ms, int(ur["start_ms"]))
                ov_e = min(e_ms, int(ur["end_ms"]))
                if ov_e > ov_s:
                    app_dur[str(ur.get("app_name") or ur["app_id"])] += ov_e - ov_s
            apps_used = [k for k, _v in sorted(app_dur.items(), key=lambda kv: kv[1], reverse=True)]

            tz_obj = get_tz(db.report_tz)
            tr_str = (
                datetime.fromtimestamp(s_ms / 1000.0, tz=tz_obj).strftime("%H:%M")
                + " - "
                + datetime.fromtimestamp(e_ms / 1000.0, tz=tz_obj).strftime("%H:%M")
            )
            judged = llm.judge_stay_place(
                time_range_str=tr_str,
                duration_min=dur_s / 60.0,
                aoi_name=top_aoi or cached_aoi,
                wifi_poi=top_poi,
                candidates=candidates,
                charging_occurred=charging_occurred,
                phone_apps_used=apps_used,
                formatted_addr=address or "",
            )
            if judged:
                place_name = judged
                name_source = "llm_judge"

        if not place_name:
            place_name = f"({clat:.4f}, {clon:.4f})"

        segments.append(
            {
                "seg_type": stay_kind,
                "start_ms": s_ms,
                "end_ms": e_ms,
                "duration_s": int(dur_s),
                "center_lat": round(clat, 6),
                "center_lon": round(clon, 6),
                "place_id": place_id,
                "place_name": place_name,
                "address": address,
                "name_source": name_source,
                "candidates": candidates,
                "distance_m": 0.0,
                "point_count": len(cluster),
            }
        )
        cursor_idx = e_idx

    if cursor_idx < len(day_pts) - 1:
        _emit_moving_or_gaps(day_pts[cursor_idx:])

    segments.sort(key=lambda s: (s["start_ms"], s["end_ms"]))
    return db.publish_spatial_day(local_date, expected_rev, segments, outlier_ids)
