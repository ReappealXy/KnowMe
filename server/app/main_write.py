from __future__ import annotations

import time
from collections import defaultdict, deque
from datetime import date, datetime, timedelta
from typing import Deque, Dict, Optional

from fastapi import FastAPI, HTTPException, Request, Response
from fastapi.responses import JSONResponse
from starlette.middleware.gzip import GZipMiddleware
from starlette.types import ASGIApp, Receive, Scope, Send

from .config import Settings
from .db import BatchConflictError, KnowMeDB
from .mobile import register_public_mobile
from .schemas import IngestBatchRequest, get_tz
from .track import track_geojson

MAX_BODY_BYTES = 512 * 1024  # 512 KiB
AUTH_FAIL_WINDOW_S = 60.0
AUTH_FAIL_LIMIT = 15


class MobileReadCompression:
    """Keep timeline downloads small on mobile connections without changing ingest responses."""

    def __init__(self, app: ASGIApp) -> None:
        self.app = app
        self.compressed = GZipMiddleware(app, minimum_size=2048, compresslevel=4)

    async def __call__(self, scope: Scope, receive: Receive, send: Send) -> None:
        if (scope["type"] == "http" and scope["method"] == "GET"
                and scope["path"].startswith("/api/v1/mobile/")):
            await self.compressed(scope, receive, send)
        else:
            await self.app(scope, receive, send)


def _extract_token(request: Request) -> str:
    auth = request.headers.get("Authorization", "")
    if auth.lower().startswith("bearer "):
        return auth[7:].strip()
    return request.headers.get("X-Token", "").strip()


def create_write_app(
    settings: Optional[Settings] = None, db: Optional[KnowMeDB] = None
) -> FastAPI:
    """Public ingest, legacy seven-day map and independently authorized Android routes."""
    cfg = settings or Settings.from_env()
    store = db or KnowMeDB(cfg.db_path, report_tz=cfg.report_tz)
    auth_failures: Dict[str, Deque[float]] = defaultdict(deque)

    app = FastAPI(
        title="KnowMe Write Ingress",
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
        redirect_slashes=False,
    )
    app.add_middleware(MobileReadCompression)
    register_public_mobile(app, cfg, store)

    @app.get("/ingest/ping")
    async def ping() -> Dict[str, object]:
        return {"ok": True, "service": "knowme-write-only"}

    @app.get("/api/v1/mobile/track/{local_date}")
    def get_mobile_track(local_date: str, request: Request) -> Response:
        headers = {"Cache-Control": "no-store"}
        # Only trust the ASGI scheme (Uvicorn can restore it from a trusted TLS proxy).
        if request.url.scheme != "https":
            raise HTTPException(403, "HTTPS required", headers=headers)
        auth = request.headers.getlist("authorization")
        if (
            len(auth) != 1
            or not auth[0].lower().startswith("bearer ")
            or not store.verify_mobile_route_token(auth[0][7:])
        ):
            raise HTTPException(401, "Mobile route token required", headers=headers)
        if request.query_params:
            raise HTTPException(400, "No query parameters supported", headers=headers)
        try:
            requested = date.fromisoformat(local_date)
            if requested.isoformat() != local_date:
                raise ValueError()
        except ValueError:
            raise HTTPException(400, "Date must be YYYY-MM-DD", headers=headers) from None
        today = datetime.now(get_tz(store.report_tz)).date()
        if not today - timedelta(days=6) <= requested <= today:
            raise HTTPException(403, "Only the last seven report days are available", headers=headers)
        segments = store.get_published_track(local_date)
        return JSONResponse(track_geojson(segments, "gcj02"), media_type="application/geo+json", headers=headers)

    @app.post("/api/v1/ingest/batch")
    async def ingest_batch(request: Request) -> Response:
        client_ip = request.client.host if request.client else "unknown"
        now = time.monotonic()

        # Check auth failure rate limit
        q = auth_failures[client_ip]
        while q and now - q[0] > AUTH_FAIL_WINDOW_S:
            q.popleft()
        if len(q) >= AUTH_FAIL_LIMIT:
            return JSONResponse(
                status_code=429,
                content={"ok": False, "error": "too_many_auth_failures"},
                headers={"Retry-After": "60"},
            )

        raw_bytes = await request.body()
        if len(raw_bytes) > MAX_BODY_BYTES:
            raise HTTPException(status_code=413, detail="Batch payload exceeds 512 KiB")

        token = _extract_token(request)
        source_id = cfg.resolve_write_source(token)
        if not source_id:
            q.append(now)
            raise HTTPException(status_code=401, detail="Invalid or revoked device write token")

        try:
            batch = IngestBatchRequest.model_validate_json(raw_bytes)
        except Exception as exc:
            raise HTTPException(status_code=422, detail=str(exc)) from exc

        try:
            receipt = store.ingest_batch(source_id=source_id, batch=batch)
        except BatchConflictError as exc:
            raise HTTPException(status_code=409, detail=str(exc)) from exc

        return JSONResponse(status_code=200, content=receipt)

    return app


app = create_write_app()
