"""Smoke-test the frozen service using the same pipe protocol as the Tauri host."""
import hashlib
import json
from pathlib import Path
import subprocess
import sys

binary, report = map(Path, sys.argv[1:])
day = "2026-12-13"
note = dict(date=day, expected_revision="missing", handwritten="测试日记\n第二行")
requests = [
    ("state", None), ("config", None), ("pause", {"minutes": 30}), ("pause", {"minutes": 0}),
    ("config", {"hud_enabled": False}), ("state", None),
    ("pc_day?date=" + day, None), ("journal", note), ("journal", note),
    ("journal?date=" + day, None), ("erase", {"minutes": 15}),
]
requests = [("/api/local/" + path, body) for path, body in requests]
requests.append(("/api/remote/mihealth/dates", None))
requests.extend([("/api/remote/mobile-journal/" + day, body) for body in (None, note)])
data = "".join(json.dumps(dict(path=path, body=body), ensure_ascii=False) + "\n"
               for path, body in requests)
result = subprocess.run(
    [str(binary.resolve()), "--self-test"], input=data.encode("utf-8"), capture_output=True,
    creationflags=subprocess.CREATE_NO_WINDOW, timeout=30,
)
if result.returncode or result.stderr:
    raise RuntimeError(result.stderr.decode("utf-8", "replace") or f"Exit code {result.returncode}")
replies = list(map(json.loads, result.stdout.splitlines()))
if len(replies) != len(requests):
    raise RuntimeError("Unexpected response count from packaged companion")
state, config, pause, resume, hud, next_state, pc, save, conflict, read, erase, dates, mobile_read, mobile_write = replies
checks = {
    # In self-test mode a recognized route stops at the offline check, before any network I/O.
    "health_dates_route": dates.get("offline") is True,
    "mobile_journal_routes": mobile_read.get("offline") is True and mobile_write.get("offline") is True,
    "isolated_startup": state["ok"] and not state["extension_listening"] and not state["paused"],
    "pause_resume": pause["paused"] and pause["paused_until_s"] > 0 and not resume["paused"],
    "settings": hud["ok"] and not next_state["hud_enabled"],
    "empty_history": pc["ok"] and not pc["timeline"] and not pc["annotations"],
    "journal_utf8": save["ok"] and read["handwritten"] == note["handwritten"],
    "external_edit_guard": conflict["conflict"],
    "local_erasure": erase["ok"],
    "temporary_data_removed": not Path(config["config"]["app_dir"]).exists(),
}
if not all(checks.values()):
    raise RuntimeError("Failed smoke checks: " + ", ".join(k for k,v in checks.items() if not v))
summary = {
    "executable": binary.name, "version": state["version"],
    "sha256": hashlib.sha256(binary.read_bytes()).hexdigest(),
    "requests": len(requests), "checks": checks,
}
report.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
print(json.dumps(summary))
