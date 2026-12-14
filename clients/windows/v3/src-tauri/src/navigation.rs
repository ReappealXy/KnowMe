//! One-shot handover from a second knowme:// launch to the visible main window.
use serde_json::{json, Value};
use std::path::PathBuf;

fn target(uri: &str) -> Option<Value> {
    let path = uri.strip_prefix("knowme://")?.trim_end_matches('/');
    match path {
        "open" | "" => Some(json!({"page":"overview"})),
        "sync" => Some(json!({"page":"life","sync":true})),
        _ => {
            let (kind, value) = path.split_once('/')?;
            if kind == "day"
                && value.len() == 10
                && chrono::NaiveDate::parse_from_str(value, "%Y-%m-%d").is_ok()
            {
                return Some(json!({"page":"life","date":value}));
            }
            if kind != "tab" {
                return None;
            }
            let page = match value {
                "screen" | "apps" => "software",
                "track" | "routes" => "map",
                "web" => "websites",
                "overview" | "timeline" | "software" | "achievements" | "statistics"
                | "background" | "settings" | "life" | "websites" | "map" | "mobile" | "health"
                | "journal" => value,
                _ => return None,
            };
            Some(json!({"page":page}))
        }
    }
}

fn pending() -> Option<PathBuf> {
    Some(
        PathBuf::from(std::env::var_os("LOCALAPPDATA")?)
            .join("com.rexy.knowme.desktop")
            .join("navigation.txt"),
    )
}

pub fn enqueue() {
    let Some(path) = pending() else { return };
    if let Some(uri) = std::env::args_os()
        .filter_map(|s| s.into_string().ok())
        .find(|s| target(s).is_some())
    {
        let _ = std::fs::create_dir_all(path.parent().unwrap());
        let _ = std::fs::write(path, uri);
    }
}

#[tauri::command(async)]
pub fn take_navigation() -> Option<Value> {
    let path = pending()?;
    let meta = path.metadata().ok()?;
    if meta.len() > 100 || meta.modified().ok()?.elapsed().ok()?.as_secs() > 60 {
        return None;
    }
    let uri = std::fs::read_to_string(&path).ok()?;
    std::fs::remove_file(path).ok()?;
    let mut nav = target(&uri)?;
    if nav["sync"] == true {
        let _ = crate::companion::knowme_request("/api/local/sync".into(), Some(json!({})));
        nav["sync"] = Value::Null;
    }
    Some(nav)
}

#[test]
fn shortcuts_accept_only_known_pages_and_dates() {
    assert_eq!(target("knowme://day/2026-12-14").unwrap()["page"], "life");
    assert_eq!(target("knowme://tab/web").unwrap()["page"], "websites");
    assert!(target("knowme://day/2026-02-29").is_none());
    assert!(target("knowme://tab/../config").is_none());
}
