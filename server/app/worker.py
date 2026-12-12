from __future__ import annotations

import logging
import threading
import time
from datetime import datetime
from pathlib import Path

from .amap_client import AmapClient
from .config import Settings
from .db import KnowMeDB
from .legacy_import import sync_legacy_lifelog_once
from .llm_client import LLMClient
from .mihealth_bridge import MIHEALTH_CFG, sync_mihealth_to_knowme
from .spatial import compute_day_spatial_segments

logger = logging.getLogger("knowme.worker")


class BackgroundWorker:
    """Single-instance background loop for legacy sync, MiHealth sync, dirty-day recompute, and daily backup."""

    def __init__(self, settings: Settings, db: KnowMeDB, amap: AmapClient, llm: LLMClient):
        self.settings = settings
        self.db = db
        self.amap = amap
        self.llm = llm
        self._stop_event = threading.Event()
        self._thread: threading.Thread | None = None
        self._last_backup_day: str = ""
        self._last_mihealth_sync_s: float = 0.0

    def start(self) -> None:
        if self._thread and self._thread.is_alive():
            return
        self._stop_event.clear()
        self._thread = threading.Thread(target=self._run_loop, name="knowme-worker", daemon=True)
        self._thread.start()

    def stop(self) -> None:
        self._stop_event.set()
        if self._thread and self._thread.is_alive():
            self._thread.join(timeout=5.0)

    def run_once(self) -> None:
        # 1) Read-only incremental catch-up from legacy lifelog.db if configured
        if self.settings.legacy_lifelog_db and self.settings.legacy_lifelog_db.is_file():
            try:
                res = sync_legacy_lifelog_once(self.db, self.settings.legacy_lifelog_db)
                if res.get("imported", 0) > 0:
                    logger.info("Imported %s points from legacy lifelog.db", res["imported"])
            except Exception as exc:
                logger.warning("Legacy lifelog sync error: %s", exc)

        # 2) Periodic Xiaomi Mi Fitness incremental sync (every 30 minutes once configured)
        now_s = time.monotonic()
        if MIHEALTH_CFG.is_file() and (now_s - self._last_mihealth_sync_s >= 1800.0):
            self._last_mihealth_sync_s = now_s
            try:
                sync_mihealth_to_knowme(
                    self.db,
                    self.settings.data_dir / "mihealth_cache.db",
                    lookback_days=30,
                )
            except Exception as exc:
                logger.warning("Periodic MiHealth sync failed: %s", exc)

        # 3) Recompute dirty days (newest first)
        dirty = self.db.get_dirty_days(limit=10)
        for local_date, _rev in dirty:
            if self._stop_event.is_set():
                return
            try:
                compute_day_spatial_segments(
                    self.db,
                    local_date,
                    amap=self.amap,
                    llm=self.llm,
                    enable_regeo=self.settings.amap_enable_regeo,
                    enable_grasproad=self.settings.amap_enable_grasproad,
                )
            except Exception as exc:
                logger.warning("Spatial recompute failed for %s: %s", local_date, exc)

        # 4) Daily consistent online backup (keep latest 7 snapshots)
        today_str = datetime.now().strftime("%Y-%m-%d")
        if today_str != self._last_backup_day and self.db.db_path.is_file():
            try:
                self.db.online_backup(self.settings.backup_dir)
                self._prune_old_backups(self.settings.backup_dir, keep=7)
                self._last_backup_day = today_str
            except Exception as exc:
                logger.warning("Daily online backup failed: %s", exc)

    @staticmethod
    def _prune_old_backups(backup_dir: Path, keep: int = 7) -> None:
        if not backup_dir.is_dir():
            return
        files = sorted(backup_dir.glob("knowme-*.db"), key=lambda p: p.stat().st_mtime, reverse=True)
        for old_f in files[keep:]:
            try:
                old_f.unlink()
            except Exception:
                pass

    def _run_loop(self) -> None:
        logger.info("KnowMe background worker started")
        while not self._stop_event.is_set():
            self.run_once()
            self._stop_event.wait(timeout=30.0)
        logger.info("KnowMe background worker stopped")
