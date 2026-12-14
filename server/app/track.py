"""Shared route serialization. Only project fields intended for the map."""
from __future__ import annotations

from typing import Any, Dict, List, Literal

from .coords import gcj02_to_wgs84


def track_geojson(
    segments: List[Dict[str, Any]], coord: str, view: Literal["matched", "observed"] = "matched"
) -> Dict[str, Any]:
    """Shared matched-track projection used by the private UI and mobile read API."""
    features: List[Dict[str, Any]] = []

    def convert(lon: float, lat: float) -> List[float]:
        if coord == "wgs84":
            lon, lat = gcj02_to_wgs84(lon, lat)
        return [round(lon, 6), round(lat, 6)]

    for segment in segments:
        kind = segment["seg_type"]
        if kind in ("stay", "brief_stop") and segment.get("center_lon") is not None:
            features.append(
                {
                    "type": "Feature",
                    "geometry": {
                        "type": "Point",
                        "coordinates": convert(float(segment["center_lon"]), float(segment["center_lat"])),
                    },
                    "properties": {
                        "seg_type": kind,
                        "place_name": segment.get("place_name"),
                        "name_source": segment.get("name_source"),
                        "start_ms": segment["start_ms"],
                        "end_ms": segment["end_ms"],
                        "duration_s": segment["duration_s"],
                    },
                }
            )
        elif kind == "trip":
            matched_path = segment.get("matched_path")
            path = matched_path if view == "matched" and matched_path else segment.get("raw_path")
            if path and len(path) >= 2:
                features.append(
                    {
                        "type": "Feature",
                        "geometry": {
                            "type": "LineString",
                            "coordinates": [convert(float(point[0]), float(point[1])) for point in path],
                        },
                        "properties": {
                            "seg_type": "trip",
                            "mode_guess": segment.get("mode_guess"),
                            "distance_m": segment.get("distance_m"),
                            "road_matched": bool(view == "matched" and matched_path),
                            "start_ms": segment["start_ms"],
                            "end_ms": segment["end_ms"],
                            "duration_s": segment["duration_s"],
                        },
                    }
                )
    return {"type": "FeatureCollection", "coord_sys": coord, "features": features}
