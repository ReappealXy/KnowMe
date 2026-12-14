//! Private framed channel to the Windows activity and journal service.
//! Only the legacy extension events use a loopback port.
use crate::app_state::lock_recovering;
use serde_json::{json, Value};
use std::io::{BufRead, BufReader, Write};
use std::process::{Child, ChildStdin, ChildStdout, Command, Stdio};
use std::sync::atomic::{AtomicBool, AtomicI64, Ordering};
use std::sync::Mutex;
use std::time::{Duration, Instant};

static PAUSE_UNTIL: AtomicI64 = AtomicI64::new(0);
static HUD_ENABLED: AtomicBool = AtomicBool::new(true);
static SERVICE: Mutex<Option<Service>> = Mutex::new(None);

pub fn paused() -> bool {
    chrono::Utc::now().timestamp_millis() < PAUSE_UNTIL.load(Ordering::Acquire)
}

pub fn hud_enabled() -> bool {
    HUD_ENABLED.load(Ordering::Relaxed)
}

pub fn verify_package() -> bool {
    let Ok(mut service) = Service::start(true) else {
        return false;
    };
    service
        .request("/api/local/state", Value::Null)
        .is_ok_and(|state| state["ok"] == true && state["today_total_ms"] == 0)
}

struct Service {
    child: Child,
    input: Option<ChildStdin>,
    output: BufReader<ChildStdout>,
}

impl Service {
    fn start(test: bool) -> std::io::Result<Self> {
        let exe = std::env::current_exe()?;
        let dir = exe.parent().expect("executable directory");
        let bundled = dir.join("companion").join("KnowMeCompanion.exe");
        let mut command = if bundled.is_file() {
            Command::new(bundled)
        } else if cfg!(debug_assertions) || test {
            let mut cmd = Command::new("python");
            cmd.arg("-u").arg(concat!(
                env!("CARGO_MANIFEST_DIR"),
                "/../../knowme_companion.py"
            ));
            cmd
        } else {
            return Err(std::io::Error::new(
                std::io::ErrorKind::NotFound,
                "缺少 KnowMeCompanion.exe，请重新安装完整版本",
            ));
        };
        if test {
            command.arg("--self-test");
        }
        #[cfg(windows)]
        {
            use std::os::windows::process::CommandExt;
            command.creation_flags(0x08000000); // CREATE_NO_WINDOW
        }
        let mut child = command
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .spawn()?;
        let input = child.stdin.take();
        let output = BufReader::new(child.stdout.take().unwrap());
        Ok(Self {
            child,
            input,
            output,
        })
    }

    fn request(&mut self, path: &str, body: Value) -> std::io::Result<Value> {
        let stdin = self.input.as_mut().unwrap();
        writeln!(stdin, "{}", json!({"path": path, "body": body}))?;
        stdin.flush()?;
        let mut message = String::new();
        if self.output.read_line(&mut message)? == 0 {
            return Err(std::io::Error::new(
                std::io::ErrorKind::UnexpectedEof,
                "生活记录服务已退出",
            ));
        }
        Ok(serde_json::from_str(&message)?)
    }
}

impl Drop for Service {
    fn drop(&mut self) {
        drop(self.input.take());
        let started = Instant::now();
        while started.elapsed() < Duration::from_secs(4) {
            if matches!(self.child.try_wait(), Ok(Some(_))) {
                return;
            }
            std::thread::sleep(Duration::from_millis(50));
        }
        let _ = self.child.kill();
        let _ = self.child.wait();
    }
}

pub fn stop() {
    lock_recovering(&SERVICE).take();
}

fn valid_path(path: &str) -> bool {
    (path.starts_with("/api/local/") || path.starts_with("/api/remote/"))
        && !path.contains("..")
        && !path.contains('\\')
        && !path.chars().any(char::is_control)
}

#[tauri::command(async)]
pub fn knowme_request(path: String, body: Option<Value>) -> Result<Value, String> {
    if !valid_path(&path) {
        return Err("未知的 KnowMe 接口".into());
    }
    let mut lock = lock_recovering(&SERVICE);
    if lock.is_none() {
        *lock = Some(Service::start(false).map_err(|e| format!("无法启动生活记录服务，{e}"))?);
    }
    let response = match lock
        .as_mut()
        .unwrap()
        .request(&path, body.unwrap_or(Value::Null))
    {
        Ok(value) => value,
        Err(error) => {
            lock.take();
            // A failed write might already have taken effect. Never blindly replay it.
            return Err(format!("生活记录服务暂不可用，{error}"));
        }
    };
    if matches!(
        path.as_str(),
        "/api/local/state" | "/api/local/pause" | "/api/local/config"
    ) {
        if let Some(seconds) = response["paused_until_s"].as_f64() {
            PAUSE_UNTIL.store((seconds * 1000.0) as i64, Ordering::Release);
        }
        if let Some(enabled) = response["hud_enabled"].as_bool() {
            HUD_ENABLED.store(enabled, Ordering::Relaxed);
        }
    }
    Ok(response)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_allows_local_and_configured_server_routes() {
        assert!(valid_path("/api/local/pc_day?date=2026-12-14"));
        assert!(valid_path("/api/remote/day/2026-12-14"));
        for path in [
            "https://example.org",
            "/api/remote/../local",
            "/api/local/state\n",
        ] {
            assert!(!valid_path(path));
        }
    }

    #[test]
    fn companion_round_trip_isolated() {
        let mut service = Service::start(true).unwrap();
        let state = service.request("/api/local/state", Value::Null).unwrap();
        assert_eq!(state["ok"], true, "{state}");
        assert_eq!(state["paused"], false);
        let result = service
            .request("/api/local/pause", json!({"minutes":30}))
            .unwrap();
        assert_eq!(result["paused"], true);
        let result = service
            .request("/api/local/pause", json!({"minutes":0}))
            .unwrap();
        assert_eq!(result["paused"], false);
    }
}
