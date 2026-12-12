from __future__ import annotations

import time
from collections import defaultdict, deque
from typing import Deque, Dict, Optional

from fastapi import FastAPI, HTTPException, Request, Response
from fastapi.responses import JSONResponse

from .config import Settings
from .db import BatchConflictError, KnowMeDB
from .schemas import IngestBatchRequest

MAX_BODY_BYTES = 512 * 1024  # 512 KiB
AUTH_FAIL_WINDOW_S = 60.0
AUTH_FAIL_LIMIT = 15


def _extract_token(request: Request) -> str:
    auth = request.headers.get("Authorization", "")
    if auth.lower().startswith("bearer "):
        return auth[7:].strip()
    return request.headers.get("X-Token", "").strip()


def create_write_app(
    settings: Optional[Settings] = None, db: Optional[KnowMeDB] = None
) -> FastAPI:
    """Create the strictly write-only public ingress FastAPI app (:8090).
    Physically excludes docs, query, dashboard, export, and admin routes.
    """
    cfg = settings or Settings.from_env()
    store = db or KnowMeDB(cfg.db_path, report_tz=cfg.report_tz)
    auth_failures: Dict[str, Deque[float]] = defaultdict(deque)

    app = FastAPI(
        title="KnowMe Write Ingress",
        docs_url=None,
        redoc_url=None,
        openapi_url=None,
    )

    @app.get("/ingest/ping")
    async def ping() -> Dict[str, object]:
        return {"ok": True, "service": "knowme-write-only"}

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
