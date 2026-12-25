from __future__ import annotations

import hmac
import os
from dataclasses import dataclass, field
from pathlib import Path
from typing import Dict, Optional


def load_dotenv_file(env_path: Path) -> None:
    """Minimal zero-dependency .env loader (does not override existing os.environ)."""
    if not env_path.is_file():
        return
    for raw_line in env_path.read_text(encoding="utf-8").splitlines():
        line = raw_line.strip()
        if not line or line.startswith("#") or "=" not in line:
            continue
        key, val = line.split("=", 1)
        key = key.strip()
        val = val.strip().strip("'").strip('"')
        if key and key not in os.environ:
            os.environ[key] = val


@dataclass
class Settings:
    data_dir: Path
    db_path: Path
    backup_dir: Path
    legacy_lifelog_db: Optional[Path]
    write_host: str = "127.0.0.1"
    write_port: int = 8090
    private_host: str = "0.0.0.0"
    private_port: int = 8091
    report_tz: str = "Asia/Shanghai"
    # token -> source_id
    token_to_source: Dict[str, str] = field(default_factory=dict)
    private_token: str = ""
    amap_web_service_key: str = ""
    amap_js_key: str = ""
    amap_js_secret: str = ""
    amap_enable_grasproad: bool = True
    amap_enable_regeo: bool = True
    mobile_life_source: str = ""

    @classmethod
    def from_env(cls, env_file: Optional[Path] = None) -> "Settings":
        if env_file:
            load_dotenv_file(env_file)
        else:
            for candidate in (Path(".env"), Path("/home/rexy/knowme/.env")):
                if candidate.is_file():
                    load_dotenv_file(candidate)
                    break

        data_dir = Path(os.environ.get("KNOWME_DATA_DIR", "./data")).resolve()
        db_path = Path(os.environ.get("KNOWME_DB_PATH", str(data_dir / "knowme.db"))).resolve()
        backup_dir = Path(os.environ.get("KNOWME_BACKUP_DIR", "./backups")).resolve()
        legacy_raw = os.environ.get("LEGACY_LIFELOG_DB", "").strip()
        legacy_db = Path(legacy_raw) if legacy_raw else None

        token_map: Dict[str, str] = {}
        mobile_life_source = os.environ.get("KNOWME_MOBILE_LIFE_SOURCE", "").strip()
        raw_pairs = os.environ.get("KNOWME_DEVICE_TOKENS", "").strip()
        if raw_pairs:
            for pair in raw_pairs.split(","):
                pair = pair.strip()
                if ":" in pair:
                    src, tok = pair.split(":", 1)
                    src, tok = src.strip(), tok.strip()
                    if src and tok:
                        # Keep existing ingest parsing, but never upgrade a shared token.
                        previous = token_map.get(tok)
                        if previous and previous != src and mobile_life_source in (previous, src):
                            mobile_life_source = ""
                        token_map[tok] = src

        def _bool(name: str, default: bool) -> bool:
            v = os.environ.get(name)
            if v is None:
                return default
            return v.strip().lower() in ("1", "true", "yes", "on")

        return cls(
            data_dir=data_dir,
            db_path=db_path,
            backup_dir=backup_dir,
            legacy_lifelog_db=legacy_db,
            write_host=os.environ.get("KNOWME_WRITE_HOST", "127.0.0.1"),
            write_port=int(os.environ.get("KNOWME_WRITE_PORT", "8090")),
            private_host=os.environ.get("KNOWME_PRIVATE_HOST", "0.0.0.0"),
            private_port=int(os.environ.get("KNOWME_PRIVATE_PORT", "8091")),
            report_tz=os.environ.get("KNOWME_REPORT_TZ", "Asia/Shanghai"),
            token_to_source=token_map,
            private_token=os.environ.get("KNOWME_PRIVATE_TOKEN", "").strip(),
            amap_web_service_key=os.environ.get("AMAP_WEB_SERVICE_KEY", "").strip(),
            amap_js_key=os.environ.get("AMAP_JS_KEY", "").strip(),
            amap_js_secret=os.environ.get("AMAP_JS_SECRET", "").strip(),
            amap_enable_grasproad=_bool("AMAP_ENABLE_GRASPROAD", True),
            amap_enable_regeo=_bool("AMAP_ENABLE_REGEO", True),
            mobile_life_source=mobile_life_source,
        )

    def resolve_write_source(self, token: str) -> Optional[str]:
        """Constant-time token verification returning bound source_id."""
        if not token:
            return None
        matched_source: Optional[str] = None
        for expected_tok, src in self.token_to_source.items():
            if hmac.compare_digest(expected_tok.encode("utf-8"), token.encode("utf-8")):
                matched_source = src
        return matched_source

    def allows_mobile_life(self, token: str) -> bool:
        """Only a single, explicitly selected uploader may double as a mobile life grant."""
        source = self.mobile_life_source
        if not source or token.startswith(("km_route_", "km_health_", "km_life_")):
            return False
        if self.private_token and self.verify_private_token(token):
            return False
        return (
            self.resolve_write_source(token) == source
            and sum(src == source for src in self.token_to_source.values()) == 1
        )

    def verify_private_token(self, token: str) -> bool:
        if not self.private_token:
            return True
        if not token:
            return False
        return hmac.compare_digest(
            self.private_token.encode("utf-8"), token.encode("utf-8")
        )
