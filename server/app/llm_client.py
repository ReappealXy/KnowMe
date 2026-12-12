from __future__ import annotations

import hashlib
import json
import logging
import os
import time
from typing import Any, Dict, List, Optional

import httpx

from .db import KnowMeDB

logger = logging.getLogger("knowme.llm")
CURSOR_LLM_CFG = "llm_runtime_config"


def _normalize_model_name(base_url: str, model: str) -> str:
    m = (model or "").strip()
    if not m:
        return "deepseek-flash" if "deepseek.com" in base_url.lower() else "gpt-4o-mini"
    if "deepseek.com" in base_url.lower():
        low = m.lower()
        if "flash" in low:
            return "deepseek-flash"
        if "pro" in low:
            return "deepseek-v4-pro"
    return m


class LLMClient:
    """Dynamic OpenAI-compatible LLM client for semantic place judging & daily summaries."""

    def __init__(self, db: KnowMeDB):
        self.db = db

    def get_config(self) -> Dict[str, Any]:
        saved_raw = self.db.get_cursor(CURSOR_LLM_CFG)
        saved: Dict[str, Any] = {}
        if saved_raw:
            try:
                saved = json.loads(saved_raw)
            except Exception:
                saved = {}

        base_url = (
            saved.get("base_url")
            or os.environ.get("LLM_BASE_URL")
            or "https://api.deepseek.com/v1"
        ).strip().rstrip("/")
        api_key = (
            saved.get("api_key") or os.environ.get("LLM_API_KEY") or ""
        ).strip()
        raw_model = (
            saved.get("model") or os.environ.get("LLM_MODEL") or "deepseek-flash"
        ).strip()
        model = _normalize_model_name(base_url, raw_model)
        enabled_env = os.environ.get("LLM_ENABLED", "true").lower() in ("1", "true", "yes", "on")
        enabled = bool(saved.get("enabled", enabled_env)) and bool(api_key)

        return {
            "base_url": base_url,
            "api_key": api_key,
            "model": model,
            "enabled": enabled,
        }

    def get_public_config(self) -> Dict[str, Any]:
        cfg = self.get_config()
        k = cfg["api_key"]
        masked = f"{k[:6]}...{k[-4:]}" if len(k) > 10 else ("已配置" if k else "")
        return {
            "base_url": cfg["base_url"],
            "model": cfg["model"],
            "enabled": cfg["enabled"],
            "has_api_key": bool(k),
            "api_key_masked": masked,
        }

    def save_config(
        self,
        base_url: str,
        model: str,
        enabled: bool,
        api_key: Optional[str] = None,
    ) -> Dict[str, Any]:
        cur = self.get_config()
        new_key = cur["api_key"] if (api_key is None or api_key.strip() == "") else api_key.strip()
        norm_base = base_url.strip().rstrip("/")
        payload = {
            "base_url": norm_base,
            "api_key": new_key,
            "model": _normalize_model_name(norm_base, model),
            "enabled": bool(enabled),
        }
        now_ms = int(time.time() * 1000)
        with self.db._write_lock:
            conn = self.db.connect()
            try:
                conn.execute(
                    """INSERT INTO sync_cursors(stream_key, cursor_val, updated_ms)
                       VALUES (?, ?, ?)
                       ON CONFLICT(stream_key) DO UPDATE SET
                       cursor_val=excluded.cursor_val, updated_ms=excluded.updated_ms""",
                    (CURSOR_LLM_CFG, json.dumps(payload, ensure_ascii=False), now_ms),
                )
            finally:
                conn.close()
        return self.get_public_config()

    def _use_direct_no_proxy(self, base_url: str) -> bool:
        """Domestic LLM endpoints (deepseek, siliconflow, aliyun, zhipu, moonshot) bypass local proxy."""
        domestic = ("deepseek.com", "siliconflow.cn", "aliyuncs.com", "bigmodel.cn", "moonshot.cn", "baichuan", "volces.com")
        return any(d in base_url.lower() for d in domestic)

    def test_connection(self) -> Dict[str, Any]:
        cfg = self.get_config()
        if not cfg["api_key"]:
            return {"ok": False, "error": "尚未配置 API Key"}
        t0 = time.monotonic()
        direct = self._use_direct_no_proxy(cfg["base_url"])
        try:
            with httpx.Client(trust_env=not direct, timeout=15.0) as cli:
                r = cli.post(
                    f"{cfg['base_url']}/chat/completions",
                    headers={"Authorization": f"Bearer {cfg['api_key']}"},
                    json={
                        "model": cfg["model"],
                        "messages": [{"role": "user", "content": "请仅回复 OK 两个字母"}],
                        "max_tokens": 256,
                        "temperature": 0.0,
                    },
                )
                ms = int((time.monotonic() - t0) * 1000)
                if r.status_code != 200:
                    return {"ok": False, "status_code": r.status_code, "error": r.text[:200], "latency_ms": ms}
                reply = (
                    r.json()
                    .get("choices", [{}])[0]
                    .get("message", {})
                    .get("content", "")
                    .strip()
                )
                return {"ok": True, "model": cfg["model"], "reply": reply, "latency_ms": ms}
        except Exception as exc:
            return {"ok": False, "error": str(exc)}

    def judge_stay_place(
        self,
        time_range_str: str,
        duration_min: float,
        aoi_name: Optional[str],
        wifi_poi: Optional[str],
        candidates: List[Dict[str, Any]],
        charging_occurred: bool,
        phone_apps_used: List[str],
        formatted_addr: str,
    ) -> Optional[str]:
        """Use common-sense multimodal context to choose the true visited place/shop name."""
        cfg = self.get_config()
        if not cfg["enabled"] or not cfg["api_key"]:
            return None
        if not candidates and not aoi_name and not wifi_poi:
            return None

        cand_lines = [
            f"- {c.get('name')} (类型:{c.get('type','')}, 距离:{c.get('distance_m','?')}m)"
            for c in candidates[:6]
        ]
        prompt = (
            "你是个人生命轨迹系统的地点常识裁判。请结合时间段、停留时长、是否充电、期间打开的手机App及高德候选列表，"
            "推断用户实际停留的最准确地点名称（只输出精炼地点名，如“海华·玉锦苑（住所）”或“万景外滩 · 中国移动营业厅”，不要任何解释）。\n"
            "常识规则：\n"
            "1. 若停留超过90分钟且有手机充电、或深夜/清晨长停留，优先选住宅小区/公寓/园区名，绝不要选楼下底商裁缝铺/小旅社/ATM机。\n"
            "2. 若停留10~60分钟且期间手机打开了特定业务App（如打开“中国移动”App对应候选里的移动营业厅），优先锁定该业务门店！\n"
            "3. 忽略“24小时自助银行/ATM/东门/停车场”等附属设施。\n\n"
            f"停留时段：{time_range_str}（共 {duration_min:.0f} 分钟）\n"
            f"是否充电：{'是' if charging_occurred else '否'}\n"
            f"期间使用的手机App：{', '.join(phone_apps_used[:8]) if phone_apps_used else '无记录'}\n"
            f"高德现场AOI园区：{aoi_name or '无'} | 现场Wi-Fi信号点：{wifi_poi or '无'}\n"
            f"街道地址：{formatted_addr}\n"
            f"周边85米按距离候选：\n" + ("\n".join(cand_lines) if cand_lines else "无") + "\n\n"
            "请直接输出JSON：{\"place_name\": \"最准确简短地点名\"}"
        )

        cache_sig = hashlib.sha1(
            json.dumps(
                [
                    round(duration_min, 0),
                    aoi_name,
                    wifi_poi,
                    [c.get("name") for c in candidates[:5]],
                    charging_occurred,
                    phone_apps_used[:5],
                    formatted_addr,
                ],
                ensure_ascii=False,
            ).encode("utf-8")
        ).hexdigest()[:16]
        cache_key = f"llm_stay:{cache_sig}"
        cached = self.db.get_regeo_cache(cache_key)
        if cached and cached.get("formatted_addr"):
            return str(cached["formatted_addr"])

        direct = self._use_direct_no_proxy(cfg["base_url"])
        try:
            with httpx.Client(trust_env=not direct, timeout=25.0) as cli:
                r = cli.post(
                    f"{cfg['base_url']}/chat/completions",
                    headers={"Authorization": f"Bearer {cfg['api_key']}"},
                    json={
                        "model": cfg["model"],
                        "messages": [{"role": "user", "content": prompt}],
                        "max_tokens": 512,
                        "temperature": 0.1,
                    },
                )
                if r.status_code != 200:
                    return None
                txt = (
                    r.json()
                    .get("choices", [{}])[0]
                    .get("message", {})
                    .get("content", "")
                    .strip()
                )
                i1, i2 = txt.find("{"), txt.rfind("}")
                if 0 <= i1 < i2:
                    obj = json.loads(txt[i1 : i2 + 1])
                    val = str(obj.get("place_name") or "").strip()
                    if 1 < len(val) <= 40:
                        self.db.put_regeo_cache(cache_key, val, None, [])
                        return val
        except Exception as exc:
            logger.warning("LLM judge_stay_place failed: %s", exc)
        return None
