from server.app.db import KnowMeDB
from server.app.schemas import local_day_bounds_ms
from server.app.spatial import (
    _break_trip, _match_vehicle_core, compute_day_spatial_segments,
    detect_outliers_and_clean,
)
from server.app.track import track_geojson


def fix(t, meters, source=1, acc=5, speed=0):
    return dict(id=int(t * 1000), ts_ms=int(t * 1000), gcj_lat=30.0,
                gcj_lon=120.0 + meters / 96000, loc_type=source, acc_m=acc,
                speed_mps=speed, alt_m=0.0)


def sample_day(tmp_path, points):
    db = KnowMeDB(tmp_path / "routes.db")
    day = "2026-12-21"
    start = local_day_bounds_ms(day, db.report_tz)[0]
    with db.connect() as conn:
        for pt in points:
            conn.execute("""INSERT INTO location_points
                (source_id,event_id,ts_ms,lat,lon,gcj_lat,gcj_lon,loc_type,acc_m,speed_mps,alt_m)
                VALUES ('phone',:id,:ts_ms,:gcj_lat,:gcj_lon,:gcj_lat,:gcj_lon,
                        :loc_type,:acc_m,:speed_mps,:alt_m)""", dict(pt, ts_ms=start + pt["ts_ms"]))
    return db, day


def test_repeated_network_snapback_is_not_a_return_trip(tmp_path):
    # Arrival, Wi-Fi jump, four cached copies, six unusable fixes, GPS recovery.
    points = [fix(0, -400, speed=8), fix(20, -200, speed=8), fix(40, 0),
              fix(64, 12, 2, 30), fix(86, 12, 2, 30)]
    points += [fix(104 + 20*i, -485, 5 if not i else 2, 30) for i in range(5)]
    points += [fix(214 + 24*i, 45, 6, 550) for i in range(6)]
    points += [fix(363.65 + 20*i, 42, acc=10) for i in range(31)]
    clean, rejected = detect_outliers_and_clean(points)
    assert set(rejected) == {p["id"] for p in points[5:16]}
    assert clean == points[:5] + points[16:]
    db, day = sample_day(tmp_path, points)
    for _ in range(2):
        assert compute_day_spatial_segments(db, day, enable_grasproad=False, enable_regeo=False)
        rows = db.get_day_view(day)["spatial_segments"]
        assert [r["seg_type"] for r in rows] == ["trip", "stay"]
        assert 395 < rows[0]["distance_m"] < 410
        assert rows[0]["end_ms"] == rows[1]["start_ms"]
        with db.connect() as conn:
            assert tuple(conn.execute("SELECT count(*), sum(is_outlier) FROM location_points").fetchone()) == (
                len(points), 11)


def test_zero_altitude_network_and_degraded_gps_cluster():
    pts = [fix(0, 0), fix(20, 500, 5, 30), fix(40, 10)]
    assert detect_outliers_and_clean(pts)[1] == [20000]
    pts = [fix(0, 0), fix(20, 220, 1, 96, 3), fix(21, 224, 1, 109, 3), fix(67, 5, 2, 30)]
    assert detect_outliers_and_clean(pts)[1] == [20000, 21000]
    # No supporting return and no recent GPS: keep the evidence, break the line.
    pts = [fix(0, 0, 2, 30), fix(20, 500, 5, 30), fix(40, 505, 2, 30)]
    assert detect_outliers_and_clean(pts)[0] == pts
    assert _break_trip(pts[0], pts[1])


def test_short_gap_splits_both_maps_and_does_not_inflate_distance(tmp_path):
    pts = [fix(0, -80), fix(20, 0, 2, 30), fix(199.65, 527, acc=35, speed=1.4), fix(220, 607)]
    db, day = sample_day(tmp_path, pts)
    assert compute_day_spatial_segments(db, day)
    rows = db.get_day_view(day)["spatial_segments"]
    assert [r["seg_type"] for r in rows] == ["trip", "gap", "trip"]
    assert rows[1]["duration_s"] == 179
    assert 155 < sum(r["distance_m"] or 0 for r in rows) < 165
    for mode in ("observed", "matched"):
        features = track_geojson(rows, "gcj02", mode)["features"]
        assert len(features) == 2
        assert all(len(f["geometry"]["coordinates"]) == 2 for f in features)


def test_consistent_fast_gps_is_preserved_and_not_forced_onto_roads():
    pts = [fix(i*8, i*520, acc=41 if i % 2 else 8, speed=65) for i in range(8)]
    assert detect_outliers_and_clean(pts) == (pts, [])
    assert not any(_break_trip(a, b) for a, b in zip(pts, pts[1:]))
    assert _break_trip(fix(0, 0), fix(20, 2292, speed=38))
    assert _break_trip(fix(0, 0), fix(179.65, 527, speed=1))
    assert _break_trip(fix(0, 0, None, 100), fix(6, 933, None, 100, 176))
    assert not _break_trip(fix(0, 0), fix(20, 180, speed=9))
    assert _match_vehicle_core(None, pts, []) is None


def test_road_match_with_artificial_shortcut_is_rejected():
    pts = [fix(i*10, i*80, speed=8) for i in range(8)]
    raw = [[p["gcj_lon"], p["gcj_lat"]] for p in pts]

    class Jump:
        def grasp_driving_road(self, middle):
            return [raw[1], raw[2], [120.03, 30], raw[5], raw[6]], 6000

    assert _match_vehicle_core(Jump(), pts, raw) is None


def test_real_indoor_destination_and_deliberate_return_are_not_drift():
    pts = [fix(0, 0)] + [fix(t, 320, 5, 30) for t in range(20, 640, 20)] + [fix(660, 0)]
    assert detect_outliers_and_clean(pts) == (pts, [])
    assert _break_trip(pts[0], pts[1])
    moving = [fix(0, 0), fix(20, 180, speed=9), fix(40, 205, speed=1),
              fix(60, 145, speed=5), fix(80, 10, speed=7)]
    assert detect_outliers_and_clean(moving) == (moving, [])


def test_recompute_replaces_flags_for_one_day_only(tmp_path):
    db, day = sample_day(tmp_path, [fix(-15, 0), fix(0, 1), fix(20, 15)])
    with db.connect() as conn:
        conn.execute("UPDATE location_points SET is_outlier=1")
    assert compute_day_spatial_segments(db, day)
    with db.connect() as conn:
        assert [r[0] for r in conn.execute("SELECT is_outlier FROM location_points ORDER BY ts_ms")] == [1, 0, 0]
