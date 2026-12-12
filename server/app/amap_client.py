from __future__ import annotations

import logging
from typing import Any, Dict, List, Optional, Tuple

import httpx

from .coords import haversine_m

logger = logging.getLogger("knowme.amap")

STREET_POI_TYPES = (
    "050000|060000|070000|080000|090000|100000|120000|140000|150000|160000|170000"
)


class AmapClient:
    """Stateless Amap Web Service client (strictly trust_env=False to bypass local proxy)."""

    def __init__(self, web_service_key: str, timeout_s: float = 8.0):
        self.key = (web_service_key or "").strip()
        self.timeout_s = timeout_s

    @property
    def enabled(self) -> bool:
        return bool(self.key)

    def _client(self) -> httpx.Client:
        return httpx.Client(trust_env=False, timeout=self.timeout_s)

    def reverse_geocode_and_around(
        self, gcj_lon: float, gcj_lat: float
    ) -> Optional[Dict[str, Any]]:
        """Query AOI enclosure via regeo + ground-floor street shops via place/around."""
        if not self.enabled:
            return None
        loc_str = f"{gcj_lon:.6f},{gcj_lat:.6f}"
        formatted_addr = ""
        aoi_name: Optional[str] = None
        candidates: List[Dict[str, Any]] = []

        try:
            with self._client() as cli:
                r_regeo = cli.get(
                    "https://restapi.amap.com/v3/geocode/regeo",
                    params={
                        "key": self.key,
                        "location": loc_str,
                        "extensions": "all",
                        "radius": "120",
                    },
                )
                d_regeo = r_regeo.json()
                if d_regeo.get("status") == "1" and d_regeo.get("infocode") == "10000":
                    rg = d_regeo.get("regeocode") or {}
                    fc = rg.get("formatted_address")
                    formatted_addr = fc if isinstance(fc, str) else ""
                    aois = rg.get("aois") or []
                    if isinstance(aois, list) and aois:
                        aois_sorted = sorted(
                            aois, key=lambda a: float(a.get("distance") or 9999.0)
                        )
                        if float(aois_sorted[0].get("distance") or 9999.0) <= 60.0:
                            aoi_name = str(aois_sorted[0].get("name") or "") or None

                r_around = cli.get(
                    "https://restapi.amap.com/v3/place/around",
                    params={
                        "key": self.key,
                        "location": loc_str,
                        "radius": "85",
                        "offset": "8",
                        "sortrule": "distance",
                        "types": STREET_POI_TYPES,
                    },
                )
                d_around = r_around.json()
                if d_around.get("status") == "1" and d_around.get("infocode") == "10000":
                    for p in d_around.get("pois") or []:
                        name = p.get("name")
                        if not isinstance(name, str) or not name:
                            continue
                        try:
                            dist_m = float(p.get("distance") or 999.0)
                        except Exception:
                            dist_m = 999.0
                        ptype = p.get("type") if isinstance(p.get("type"), str) else ""
                        paddr = p.get("address") if isinstance(p.get("address"), str) else ""
                        candidates.append(
                            {
                                "name": name,
                                "type": ptype,
                                "distance_m": round(dist_m, 1),
                                "address": paddr,
                            }
                        )
        except Exception as exc:
            logger.warning("Amap regeo/around failed for %s: %s", loc_str, exc)
            return None

        if not formatted_addr and not aoi_name and not candidates:
            return None

        return {
            "formatted_addr": formatted_addr,
            "aoi_name": aoi_name,
            "pois": candidates[:6],
        }

    def grasp_driving_road(
        self, points: List[Dict[str, Any]]
    ) -> Optional[Tuple[List[List[float]], float]]:
        """Stateless Amap /v4/grasproad/driving for vehicle segments (chunks <= 500 pts).
        Returns ([[gcj_lon, gcj_lat], ...], road_distance_m) or None on failure.
        """
        if not self.enabled or len(points) < 3:
            return None

        # Deduplicate to 1 fix per Unix second (keep best accuracy)
        by_sec: Dict[int, Dict[str, Any]] = {}
        for pt in points:
            sec = int(pt["ts_ms"] // 1000)
            prev = by_sec.get(sec)
            if prev is None or (pt.get("acc_m") or 50.0) < (prev.get("acc_m") or 50.0):
                by_sec[sec] = pt

        ordered = [by_sec[s] for s in sorted(by_sec)]
        if len(ordered) < 3:
            return None

        all_coords: List[List[float]] = []
        total_dist_m = 0.0

        # Slice with 2-point overlap when > 500 points
        step = 498
        try:
            with self._client() as cli:
                for start_idx in range(0, len(ordered), step):
                    chunk = ordered[start_idx : start_idx + 500]
                    if len(chunk) < 3:
                        break
                    t0 = int(chunk[0]["ts_ms"] // 1000)
                    body = []
                    for idx, pt in enumerate(chunk):
                        ts_s = int(pt["ts_ms"] // 1000)
                        tm_val = t0 if idx == 0 else max(1, ts_s - t0)
                        sp_kmh = round(float(pt.get("speed_mps") or 0.0) * 3.6, 1)
                        ag_deg = int(round(float(pt.get("bearing_deg") or 0.0))) % 360
                        body.append(
                            {
                                "x": round(float(pt["gcj_lon"]), 6),
                                "y": round(float(pt["gcj_lat"]), 6),
                                "sp": sp_kmh,
                                "ag": ag_deg,
                                "tm": tm_val,
                            }
                        )

                    resp = cli.post(
                        "https://restapi.amap.com/v4/grasproad/driving",
                        params={"key": self.key},
                        json=body,
                    )
                    data = resp.json()
                    if data.get("errcode") != 0:
                        logger.info("Amap grasproad rejected chunk: %s", data.get("errmsg"))
                        return None

                    rdata = data.get("data") or {}
                    rpts = rdata.get("points") or []
                    chunk_coords = [
                        [round(float(p["x"]), 6), round(float(p["y"]), 6)]
                        for p in rpts
                        if "x" in p and "y" in p
                    ]
                    if not chunk_coords:
                        return None

                    chunk_dist = float(rdata.get("distance") or 0.0)
                    if start_idx > 0 and len(chunk) >= 2:
                        # Subtract overlap distance between chunk[0] and chunk[1]
                        overlap_d = haversine_m(
                            chunk[0]["gcj_lat"],
                            chunk[0]["gcj_lon"],
                            chunk[1]["gcj_lat"],
                            chunk[1]["gcj_lon"],
                        )
                        chunk_dist = max(0.0, chunk_dist - overlap_d)
                        all_coords.extend(chunk_coords[1:])
                    else:
                        all_coords.extend(chunk_coords)
                    total_dist_m += chunk_dist
        except Exception as exc:
            logger.warning("Amap grasproad exception: %s", exc)
            return None

        return (all_coords, round(total_dist_m, 1)) if len(all_coords) >= 2 else None
