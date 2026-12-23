from __future__ import annotations

import base64
import json
from contextlib import asynccontextmanager
from datetime import datetime, timedelta
from pathlib import Path
from typing import Any, Dict, List, Literal, Optional
from xml.sax.saxutils import escape

import httpx
from fastapi import Depends, FastAPI, HTTPException, Query, Request, Response
from fastapi.responses import FileResponse, HTMLResponse, PlainTextResponse
from fastapi.staticfiles import StaticFiles
from pydantic import BaseModel

from .amap_client import AmapClient
from .config import Settings
from .coords import gcj02_to_wgs84
from .db import KnowMeDB
from .journal import merge_journal_markdown, render_knowme_auto_block, write_journal_file_safely
from .legacy_import import sync_legacy_lifelog_once
from .llm_client import LLMClient
from .mihealth_bridge import MiHealthBrowserAuth, MiHealthSync
from .schemas import PlaceLabelCreate, StayOverrideCreate
from .spatial import compute_day_spatial_segments
from .track import track_geojson
from .worker import BackgroundWorker


class LLMConfigUpdate(BaseModel):
    base_url: str
    model: str
    enabled: bool = True
    api_key: Optional[str] = None


class BrowserStartReq(BaseModel):
    phone: str = ""
    mode: Literal["qrcode", "sms"] = "qrcode"


class BrowserClickReq(BaseModel):
    x: float
    y: float


class BrowserTypeReq(BaseModel):
    text: str
    press_enter: bool = False


class JournalSaveReq(BaseModel):
    handwritten: str = ""


class PcUsageEraseReq(BaseModel):
    device_token: str
    start_ms: int
    end_ms: int


def _extract_private_token(request: Request) -> str:
    auth = request.headers.get("Authorization", "")
    if auth.lower().startswith("bearer "):
        return auth[7:].strip()
    hdr = request.headers.get("X-Token", "").strip()
    if hdr:
        return hdr
    ck = request.cookies.get("knowme_priv_tok", "").strip()
    if ck:
        return ck
    return request.query_params.get("token", "").strip()


def create_private_app(
    settings: Optional[Settings] = None,
    db: Optional[KnowMeDB] = None,
    start_worker: bool = True,
) -> FastAPI:
    """Create the private query, dashboard, management & AMap proxy service (:8091)."""
    cfg = settings or Settings.from_env()
    store = db or KnowMeDB(cfg.db_path, report_tz=cfg.report_tz)
    amap = AmapClient(cfg.amap_web_service_key)
    llm = LLMClient(store)
    mi_sync = MiHealthSync(store, cfg.data_dir / "mihealth_cache.db")
    mi_browser = MiHealthBrowserAuth(store, mi_sync)
    worker = BackgroundWorker(cfg, store, amap, llm, mi_sync)

    @asynccontextmanager
    async def lifespan(_app: FastAPI):
        if start_worker:
            worker.start()
        try:
            yield
        finally:
            mi_browser.close()
            if start_worker:
                worker.stop()

    app = FastAPI(title="KnowMe Private Core", lifespan=lifespan)

    def require_private_auth(request: Request) -> None:
        tok = _extract_private_token(request)
        if not cfg.verify_private_token(tok):
            raise HTTPException(status_code=401, detail="Private authentication required")

    def require_mobile_admin(request: Request, response: Response) -> None:
        # Never allow the optional anonymous dashboard mode, cookies or URL tokens
        # to grant or revoke access from outside the private network.
        response.headers["Cache-Control"] = "no-store"
        auth = request.headers.get("Authorization", "")
        token = auth[7:] if auth.lower().startswith("bearer ") else request.headers.get("X-Token", "")
        if request.query_params or not cfg.private_token or not cfg.verify_private_token(token.strip()):
            raise HTTPException(401, "Private token header required", headers={"Cache-Control": "no-store"})

    @app.post("/api/v1/mobile/route-token", dependencies=[Depends(require_mobile_admin)])
    def create_mobile_route_token() -> Dict[str, Any]:
        return {"ok": True, "token": store.rotate_mobile_route_token()}

    @app.delete("/api/v1/mobile/route-token", dependencies=[Depends(require_mobile_admin)])
    def revoke_mobile_route_token() -> Dict[str, Any]:
        return {"ok": True, "revoked": store.revoke_mobile_route_token()}

    @app.get("/api/v1/ui_config", dependencies=[Depends(require_private_auth)])
    def get_ui_config(request: Request, response: Response) -> Dict[str, Any]:
        tok = _extract_private_token(request)
        if tok:
            response.set_cookie("knowme_priv_tok", tok, httponly=True, samesite="lax", max_age=30 * 86400)
        return {
            "ok": True,
            "amap_js_key": cfg.amap_js_key,
            "has_amap_js": bool(cfg.amap_js_key and cfg.amap_js_secret),
            "mihealth": mi_browser.is_configured(),
            "llm": llm.get_public_config(),
        }

    @app.get("/api/v1/status", dependencies=[Depends(require_private_auth)])
    def get_status() -> Dict[str, Any]:
        summary = store.get_status_summary()
        summary["amap_configured"] = {
            "web_service": bool(cfg.amap_web_service_key),
            "js_api": bool(cfg.amap_js_key and cfg.amap_js_secret),
        }
        summary["mihealth"] = mi_browser.is_configured()
        summary["llm"] = llm.get_public_config()
        return summary

    @app.get("/api/v1/day/{local_date}", dependencies=[Depends(require_private_auth)])
    def get_day(local_date: str) -> Dict[str, Any]:
        try:
            datetime.strptime(local_date, "%Y-%m-%d")
        except ValueError as exc:
            raise HTTPException(status_code=400, detail="Date must be YYYY-MM-DD") from exc

        view = store.get_day_view(local_date)
        if not view["revision"]["up_to_date"]:
            compute_day_spatial_segments(
                store,
                local_date,
                amap=amap,
                llm=llm,
                enable_regeo=cfg.amap_enable_regeo,
                enable_grasproad=cfg.amap_enable_grasproad,
            )
            view = store.get_day_view(local_date)
        return view

    @app.get("/api/v1/mihealth/dates", dependencies=[Depends(require_private_auth)])
    def mihealth_dates() -> Dict[str, Any]:
        return {"ok": True, "dates": store.get_mihealth_dates()}

    @app.get("/api/v1/track/{local_date}", dependencies=[Depends(require_private_auth)])
    def get_track(
        local_date: str,
        view: Literal["matched", "observed"] = Query(default="matched"),
        fmt: Literal["geojson", "gpx"] = Query(default="geojson"),
        coord: Literal["wgs84", "gcj02"] = Query(default="wgs84"),
    ) -> Response:
        segments = get_day(local_date)["spatial_segments"]
        if fmt == "geojson":
            return Response(
                content=json.dumps(track_geojson(segments, coord, view), ensure_ascii=False),
                media_type="application/geo+json",
            )

        lines = [
            '<?xml version="1.0" encoding="UTF-8"?>',
            '<gpx version="1.1" creator="KnowMe" xmlns="http://www.topografix.com/GPX/1/1">',
            f"  <trk><name>{escape(local_date)}</name>",
        ]
        for segment in segments:
            if segment["seg_type"] != "trip":
                continue
            path = (segment.get("matched_path") if view == "matched" else None) or segment.get("raw_path")
            if not path or len(path) < 2:
                continue
            lines.append("    <trkseg>")
            for point in path:
                lon, lat = gcj02_to_wgs84(float(point[0]), float(point[1]))
                lines.append(f'      <trkpt lat="{lat:.6f}" lon="{lon:.6f}"></trkpt>')
            lines.append("    </trkseg>")
        lines.append("  </trk></gpx>")
        return PlainTextResponse("\n".join(lines), media_type="application/gpx+xml")

    @app.get("/api/v1/map/background", dependencies=[Depends(require_private_auth)])
    def map_background(
        response: Response,
        lon: float = Query(..., ge=-180, le=180),
        lat: float = Query(..., ge=-85, le=85),
        zoom: int = Query(..., ge=1, le=17),
    ) -> Dict[str, Any]:
        """One optional GCJ-02 map image. The route is drawn locally in KnowMe."""
        response.headers["Cache-Control"] = "no-store"
        if not amap.enabled:
            raise HTTPException(503, "请先配置高德 Web 服务密钥")
        try:
            with httpx.Client(timeout=8, trust_env=False) as client:
                result = client.get(
                    "https://restapi.amap.com/v3/staticmap",
                    params={
                        "key": amap.key,
                        "location": f"{lon:.6f},{lat:.6f}",
                        "zoom": zoom, "size": "960*480", "scale": 1,
                    },
                )
                result.raise_for_status()
        except httpx.HTTPError:
            raise HTTPException(502, "高德底图暂不可用") from None
        media = result.headers.get("content-type", "").split(";", 1)[0].lower()
        if media not in {"image/png", "image/jpeg"} or not 0 < len(result.content) <= 3 * 1024**2:
            raise HTTPException(502, "高德没有返回地图图片，请检查密钥与配额")
        encoded = base64.b64encode(result.content).decode("ascii")
        return {"ok": True, "image": f"data:{media};base64,{encoded}"}

    @app.get("/api/v1/places", dependencies=[Depends(require_private_auth)])
    def list_places() -> Dict[str, Any]:
        return {"ok": True, "places": store.list_place_labels()}

    @app.post("/api/v1/places", dependencies=[Depends(require_private_auth)])
    def create_place(body: PlaceLabelCreate) -> Dict[str, Any]:
        pid = store.add_place_label(body)
        return {"ok": True, "place_id": pid}

    @app.delete("/api/v1/places/{place_id}", dependencies=[Depends(require_private_auth)])
    def remove_place(place_id: int) -> Dict[str, Any]:
        deleted = store.delete_place_label(place_id)
        return {"ok": True, "deleted": deleted}

    @app.get("/api/v1/trends", dependencies=[Depends(require_private_auth)])
    def get_trends(
        end_date: Optional[str] = Query(default=None),
        days: int = Query(default=7, ge=3, le=30),
    ) -> Dict[str, Any]:
        base_dt = datetime.strptime(end_date, "%Y-%m-%d") if end_date else datetime.now()
        series: List[Dict[str, Any]] = []
        for offset in range(days - 1, -1, -1):
            d_str = (base_dt - timedelta(days=offset)).strftime("%Y-%m-%d")
            dv = store.get_day_view(d_str)
            tot = dv.get("totals") or {}
            hs = dv.get("health_summary") or {}
            sleep_min = sum(int(s.get("total_min") or 0) for s in (dv.get("sleep") or []))
            series.append(
                {
                    "date": d_str,
                    "screen_union_ms": tot.get("combined_screen_union_ms") or 0,
                    "phone_ms": tot.get("phone_active_ms") or 0,
                    "pc_ms": tot.get("pc_active_ms") or 0,
                    "distance_m": tot.get("trip_distance_m") or 0,
                    "stays_count": tot.get("stays_count") or 0,
                    "sleep_min": sleep_min,
                    "steps": hs.get("steps") or 0,
                    "hr_avg": hs.get("hr_avg"),
                }
            )
        return {"ok": True, "days": series}

    @app.post("/api/v1/overrides", dependencies=[Depends(require_private_auth)])
    def create_override(body: StayOverrideCreate) -> Dict[str, Any]:
        oid = store.add_stay_override(body)
        return {"ok": True, "override_id": oid}

    @app.post("/api/v1/recompute/{local_date}", dependencies=[Depends(require_private_auth)])
    def manual_recompute(local_date: str) -> Dict[str, Any]:
        published = compute_day_spatial_segments(
            store,
            local_date,
            amap=amap,
            llm=llm,
            enable_regeo=cfg.amap_enable_regeo,
            enable_grasproad=cfg.amap_enable_grasproad,
        )
        return {"ok": True, "published": published, "day": store.get_day_view(local_date)}

    @app.post("/api/v1/pc/erase", dependencies=[Depends(require_private_auth)])
    def erase_pc_usage(body: PcUsageEraseReq) -> Dict[str, Any]:
        if body.end_ms <= body.start_ms:
            raise HTTPException(status_code=400, detail="end_ms must be greater than start_ms")
        source_id = cfg.resolve_write_source(body.device_token.strip())
        if not source_id:
            raise HTTPException(status_code=403, detail="Invalid device token")
        # A privacy request must identify one physical source unambiguously.
        if sum(1 for mapped_source in cfg.token_to_source.values() if mapped_source == source_id) != 1:
            raise HTTPException(status_code=409, detail="Device token is not uniquely bound to a source")

        try:
            result = store.erase_pc_usage_range(source_id, body.start_ms, body.end_ms)
        except ValueError as exc:
            raise HTTPException(status_code=400, detail=str(exc)) from exc

        refreshed: List[str] = []
        refresh_errors: List[str] = []
        for local_date in result["affected_dates"]:
            try:
                # Usage totals are read live from SQLite. Refresh the auto block
                # from that view while the merge helper preserves handwritten text.
                day_data = store.get_day_view(local_date)
                write_journal_file_safely(
                    cfg.data_dir / "journals", local_date, day_data, tz_name=cfg.report_tz
                )
                refreshed.append(local_date)
            except Exception:
                refresh_errors.append(local_date)
        result["journals_refreshed"] = refreshed
        result["journal_refresh_errors"] = refresh_errors
        return result

    @app.post("/api/v1/legacy/sync", dependencies=[Depends(require_private_auth)])
    def manual_legacy_sync() -> Dict[str, Any]:
        if not cfg.legacy_lifelog_db:
            return {"ok": False, "reason": "LEGACY_LIFELOG_DB not configured"}
        return sync_legacy_lifelog_once(store, cfg.legacy_lifelog_db)

    @app.get("/api/v1/journal/{local_date}", dependencies=[Depends(require_private_auth)])
    def get_day_journal(
        local_date: str,
        fmt: Literal["json", "md"] = Query(default="json"),
    ) -> Response:
        day_data = get_day(local_date)
        saved_path = write_journal_file_safely(
            cfg.data_dir / "journals", local_date, day_data, tz_name=cfg.report_tz
        )
        md_text = saved_path.read_text(encoding="utf-8")
        if fmt == "md":
            return PlainTextResponse(
                md_text,
                media_type="text/markdown; charset=utf-8",
                headers={"Content-Disposition": f'attachment; filename="{local_date}.md"'},
            )
        return Response(
            content=json.dumps(
                {
                    "ok": True,
                    "date": local_date,
                    "auto_block": render_knowme_auto_block(day_data, tz_name=cfg.report_tz),
                    "markdown": md_text,
                },
                ensure_ascii=False,
            ),
            media_type="application/json",
        )

    @app.post("/api/v1/journal/{local_date}", dependencies=[Depends(require_private_auth)])
    def save_day_journal(local_date: str, body: JournalSaveReq) -> Dict[str, Any]:
        day_data = get_day(local_date)
        auto_block = render_knowme_auto_block(day_data, tz_name=cfg.report_tz)
        jdir = cfg.data_dir / "journals"
        jdir.mkdir(parents=True, exist_ok=True)
        target = jdir / f"{local_date}.md"
        notes = (body.handwritten or "").strip()
        parts = [f"# {local_date} 个人记忆档案", auto_block]
        if notes:
            parts.append(notes)
        full_md = "\n\n".join(parts) + "\n"
        target.write_text(full_md, encoding="utf-8")
        return {"ok": True, "date": local_date, "markdown": full_md, "auto_block": auto_block}

    # ---- LLM Dynamic Settings Endpoints ----
    @app.get("/api/v1/llm/config", dependencies=[Depends(require_private_auth)])
    def get_llm_cfg() -> Dict[str, Any]:
        return {"ok": True, "config": llm.get_public_config()}

    @app.post("/api/v1/llm/config", dependencies=[Depends(require_private_auth)])
    def update_llm_cfg(body: LLMConfigUpdate) -> Dict[str, Any]:
        updated = llm.save_config(body.base_url, body.model, body.enabled, body.api_key)
        return {"ok": True, "config": updated}

    @app.post("/api/v1/llm/test", dependencies=[Depends(require_private_auth)])
    def test_llm_cfg() -> Dict[str, Any]:
        return llm.test_connection()

    # ---- Xiaomi Health Real-Browser Interactive Login & Sync Endpoints ----
    @app.get("/api/v1/mihealth/status", dependencies=[Depends(require_private_auth)])
    def mihealth_status(response: Response, id: Optional[str] = None) -> Dict[str, Any]:
        response.headers["Cache-Control"] = "no-store"
        return {"ok": True, **mi_browser.is_configured(), "sync": mi_sync.status(id)}

    @app.post("/api/v1/mihealth/browser/start", dependencies=[Depends(require_private_auth)])
    def mihealth_browser_start(body: BrowserStartReq) -> Dict[str, Any]:
        return mi_browser.start_browser(body.phone, body.mode)

    @app.post("/api/v1/mihealth/browser/click", dependencies=[Depends(require_private_auth)])
    def mihealth_browser_click(body: BrowserClickReq) -> Dict[str, Any]:
        return mi_browser.click(body.x, body.y)

    @app.post("/api/v1/mihealth/browser/type", dependencies=[Depends(require_private_auth)])
    def mihealth_browser_type(body: BrowserTypeReq) -> Dict[str, Any]:
        return mi_browser.type_text(body.text, body.press_enter)

    @app.get("/api/v1/mihealth/browser/view", dependencies=[Depends(require_private_auth)])
    def mihealth_browser_view() -> Dict[str, Any]:
        return mi_browser.refresh_view()

    @app.post("/api/v1/mihealth/sync", dependencies=[Depends(require_private_auth)])
    def mihealth_manual_sync(days: int = Query(default=30, ge=1, le=365),
                             background: bool = False) -> Dict[str, Any]:
        return mi_sync.start(days, wait=not background)

    @app.api_route(
        "/_AMapService/{rest_of_path:path}",
        methods=["GET", "POST"],
        dependencies=[Depends(require_private_auth)],
    )
    async def amap_js_security_proxy(rest_of_path: str, request: Request) -> Response:
        """Official AMap JS API 2.0 serviceHost proxy attaching jscode server-side."""
        if not cfg.amap_js_secret:
            raise HTTPException(status_code=503, detail="AMAP_JS_SECRET not configured")
        params = dict(request.query_params)
        params.pop("token", None)
        params["jscode"] = cfg.amap_js_secret
        target_url = f"https://restapi.amap.com/{rest_of_path.lstrip('/')}"
        async with httpx.AsyncClient(trust_env=False, timeout=10.0) as cli:
            if request.method == "GET":
                upstream = await cli.get(target_url, params=params)
            else:
                body = await request.body()
                upstream = await cli.post(
                    target_url,
                    params=params,
                    content=body,
                    headers={"Content-Type": request.headers.get("Content-Type", "application/json")},
                )
        return Response(
            content=upstream.content,
            status_code=upstream.status_code,
            media_type=upstream.headers.get("content-type", "application/json"),
        )

    web_dir = Path(__file__).resolve().parents[2] / "web"
    if web_dir.is_dir():
        app.mount("/static", StaticFiles(directory=str(web_dir)), name="static")

    @app.get("/")
    def root_page() -> Response:
        index_html = web_dir / "index.html"
        if index_html.is_file():
            return FileResponse(str(index_html))
        return HTMLResponse("<h3>KnowMe Core (:8091)</h3>")

    return app
