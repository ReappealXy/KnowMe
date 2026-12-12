#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""KnowMe Read-Only Local MCP Server (JSON-RPC 2.0 over stdio, zero third-party deps).

Environment variables:
  KNOWME_CORE_URL       Default: http://172.16.2.13:8091
  KNOWME_PRIVATE_TOKEN  Required private read token (or read from %LOCALAPPDATA%\\KnowMe\\desktop_config.json)
"""
from __future__ import annotations

import json
import os
import sys
import urllib.parse
import urllib.request
from datetime import datetime
from pathlib import Path
from typing import Any, Dict


def _load_conn_config() -> tuple[str, str]:
    url = os.environ.get("KNOWME_CORE_URL", "").strip()
    tok = os.environ.get("KNOWME_PRIVATE_TOKEN", "").strip()
    if not (url and tok):
        cfg_file = Path(os.environ.get("LOCALAPPDATA", str(Path.home()))) / "KnowMe" / "desktop_config.json"
        if cfg_file.is_file():
            try:
                c = json.loads(cfg_file.read_text(encoding="utf-8"))
                url = url or c.get("private_url", "")
                tok = tok or c.get("private_token", "")
            except Exception:
                pass
    return (url or "http://172.16.2.13:8091").rstrip("/"), tok


def _api_get(path: str) -> Any:
    base, tok = _load_conn_config()
    opener = urllib.request.build_opener(urllib.request.ProxyHandler({}))
    req = urllib.request.Request(f"{base}{path}", headers={"X-Token": tok})
    with opener.open(req, timeout=20) as resp:
        return json.loads(resp.read().decode("utf-8"))


TOOLS = [
    {
        "name": "get_day_context",
        "description": "获取指定日期(YYYY-MM-DD)的全维度个人记录：空间停留店名与出行里程、手机与电脑屏幕使用排行与并集时长、手环睡眠分期、运动记录与心率压力。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "date": {"type": "string", "description": "YYYY-MM-DD，留空默认今天"},
            },
        },
    },
    {
        "name": "get_daily_markdown_journal",
        "description": "生成并获取指定日期的 KnowMe 客观档案 Markdown（可用于写个人日报或复盘）。",
        "inputSchema": {
            "type": "object",
            "properties": {
                "date": {"type": "string", "description": "YYYY-MM-DD，留空默认今天"},
            },
        },
    },
    {
        "name": "list_saved_places",
        "description": "列出所有已保存的私人常去地点围栏（如家、公司等）。",
        "inputSchema": {"type": "object", "properties": {}},
    },
    {
        "name": "get_knowme_status",
        "description": "查看 KnowMe 各采集端（手机、电脑、小米运动健康、大模型裁判）在线同步状态。",
        "inputSchema": {"type": "object", "properties": {}},
    },
]


def _handle_tool_call(name: str, args: Dict[str, Any]) -> str:
    today = datetime.now().strftime("%Y-%m-%d")
    if name == "get_day_context":
        d = (args.get("date") or today).strip()
        res = _api_get(f"/api/v1/day/{urllib.parse.quote(d)}")
        return json.dumps(res, ensure_ascii=False, indent=2)
    if name == "get_daily_markdown_journal":
        d = (args.get("date") or today).strip()
        res = _api_get(f"/api/v1/journal/{urllib.parse.quote(d)}?fmt=json")
        return res.get("markdown") or json.dumps(res, ensure_ascii=False)
    if name == "list_saved_places":
        return json.dumps(_api_get("/api/v1/places"), ensure_ascii=False, indent=2)
    if name == "get_knowme_status":
        return json.dumps(_api_get("/api/v1/status"), ensure_ascii=False, indent=2)
    raise ValueError(f"Unknown tool: {name}")


def main() -> None:
    for raw_line in sys.stdin:
        line = raw_line.strip()
        if not line:
            continue
        try:
            msg = json.loads(line)
        except Exception:
            continue

        method = msg.get("method", "")
        req_id = msg.get("id")
        if req_id is None:
            continue

        try:
            if method == "initialize":
                result = {
                    "protocolVersion": "2024-11-05",
                    "capabilities": {"tools": {}},
                    "serverInfo": {"name": "knowme-lifelog", "version": "1.0.0"},
                }
            elif method == "tools/list":
                result = {"tools": TOOLS}
            elif method == "tools/call":
                params = msg.get("params") or {}
                txt = _handle_tool_call(params.get("name", ""), params.get("arguments") or {})
                result = {"content": [{"type": "text", "text": txt}]}
            elif method == "ping":
                result = {}
            else:
                resp = {"jsonrpc": "2.0", "id": req_id, "error": {"code": -32601, "message": f"Method not found: {method}"}}
                sys.stdout.write(json.dumps(resp, ensure_ascii=False) + "\n")
                sys.stdout.flush()
                continue

            resp = {"jsonrpc": "2.0", "id": req_id, "result": result}
        except Exception as exc:
            resp = {
                "jsonrpc": "2.0",
                "id": req_id,
                "result": {"content": [{"type": "text", "text": f"Error: {exc}"}], "isError": True},
            }

        sys.stdout.write(json.dumps(resp, ensure_ascii=False) + "\n")
        sys.stdout.flush()


if __name__ == "__main__":
    main()
