from server.app.spatial import _match_vehicle_core, _preserve_moving_edges, compute_day_spatial_segments
from server.app.db import KnowMeDB
from server.app.schemas import local_day_bounds_ms


def point(seconds, east_m, speed=0, accuracy=5):
    return dict(ts_ms=seconds*1000, gcj_lat=30.0, gcj_lon=120.0+east_m/96000,
                speed_mps=speed, loc_type=1, acc_m=accuracy)


def test_trim_only_observed_walking_edges_and_keep_stays():
    points = [point(t, 0) for t in range(0, 600, 30)]
    points += [point(600, 5, 1), point(620, 26, 1.1), point(640, 30),
               point(660, 130, 7), point(680, 270, 7), point(700, 360, 6),
               point(720, 400, 1.2), point(740, 415, 1), point(760, 490, 2, 90)]
    points += [point(t, 420) for t in range(780, 1400, 30)]
    spans = [(0,22,"stay"), (25,len(points)-1,"stay")]
    assert _preserve_moving_edges(points,spans) == [(0,20,"stay"),(27,len(points)-1,"stay")]
    points[20]["acc_m"] = 100
    points[26]["loc_type"] = 5
    assert _preserve_moving_edges(points,spans) == spans
    points[20]["acc_m"] = 5
    points[23]["ts_ms"] = 720_000
    assert _preserve_moving_edges(points,spans)[0] == spans[0]


def test_road_matching_preserves_real_ends_and_rejects_distant_snaps():
    points = [point(i*10, 60*i, speed) for i,speed in enumerate([1,1,6,6,6,6,1,1])]
    raw = [[p["gcj_lon"],p["gcj_lat"]] for p in points]
    class Roads:
        shift = .00001

        def grasp_driving_road(self, middle):
            assert middle == points[2:6]
            return [[p["gcj_lon"], p["gcj_lat"] + self.shift] for p in middle], 180
    roads = Roads()
    path, distance = _match_vehicle_core(roads,points,raw)
    assert path[:2] == raw[:2] and path[-2:] == raw[-2:]
    assert path[2:6] != raw[2:6]
    assert 400 < distance < 440
    roads.shift = .001
    assert _match_vehicle_core(roads,points,raw) is None
    assert _match_vehicle_core(roads,points[:3],raw[:3]) is None

    # A single bad last vertex must not discard a matching core.
    points.insert(5, point(45, 270, 6))
    raw.insert(5, [points[5]["gcj_lon"], 30.0])
    class Junction:
        def grasp_driving_road(self, middle):
            return raw[2:4] + [raw[3]] * 3 + raw[4:6] + [[120.05, 30.0]], 900

    path, distance = _match_vehicle_core(Junction(), points, raw)
    assert path[-3:] == raw[-3:] and distance < 440


def test_interrupted_trip_has_no_line_over_missing_samples(tmp_path):
    db = KnowMeDB(tmp_path / "test.db")
    date = "2026-12-10"
    start = local_day_bounds_ms(date, db.report_tz)[0] + 3_600_000
    with db.connect() as conn:
        for n,sec in enumerate((0,20,40,250,270,290)):
            lat, lon = 30, 120+n*.002
            conn.execute("""INSERT INTO location_points(source_id,event_id,ts_ms,lat,lon,gcj_lat,gcj_lon)
                          VALUES(?,?,?,?,?,?,?)""", ("phone",str(n),start+sec*1000,lat,lon,lat,lon))
    assert compute_day_spatial_segments(db,date,enable_regeo=False,enable_grasproad=False)
    rows = db.get_day_view(date)["spatial_segments"]
    assert [r["seg_type"] for r in rows] == ["trip","gap","trip"]
    assert rows[1]["duration_s"] == 210
