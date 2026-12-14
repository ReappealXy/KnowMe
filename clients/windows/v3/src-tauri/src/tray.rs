use tauri::{
    menu::{Menu, MenuItem},
    tray::{MouseButton, MouseButtonState, TrayIconBuilder, TrayIconEvent},
    App, Manager,
};

pub fn setup_tray(app: &App) -> tauri::Result<()> {
    let show = MenuItem::with_id(app, "show", "打开仪表盘", true, None::<&str>)?;
    let pause = MenuItem::with_id(app, "pause", "暂停 30 分钟 / 恢复", true, None::<&str>)?;
    let sync = MenuItem::with_id(app, "sync", "立即同步", true, None::<&str>)?;
    let quit = MenuItem::with_id(app, "quit", "退出", true, None::<&str>)?;
    let menu = Menu::with_items(app, &[&show, &pause, &sync, &quit])?;

    TrayIconBuilder::new()
        .icon(tauri::include_image!("./icons/tray.png"))
        .tooltip("KnowMe")
        .menu(&menu)
        .show_menu_on_left_click(false)
        .on_menu_event(|app, event| match event.id.as_ref() {
            "show" => show_main_window(app),
            "pause" | "sync" => {
                let action = event.id.as_ref().to_owned();
                std::thread::spawn(move || {
                    let minutes = if crate::companion::paused() { 0 } else { 30 };
                    let _ = crate::companion::knowme_request(
                        format!("/api/local/{action}"),
                        Some(serde_json::json!({"minutes": minutes})),
                    );
                });
            }
            "quit" => crate::app_state::exit_app(app, crate::app_state::ExitReason::TrayQuit),
            _ => {}
        })
        .on_tray_icon_event(|tray, event| {
            if let TrayIconEvent::Enter { position, .. } = &event {
                hover(tray.app_handle().clone(), *position);
            }
            if let TrayIconEvent::Click {
                button: MouseButton::Left,
                button_state: MouseButtonState::Up,
                ..
            } = event
            {
                show_main_window(tray.app_handle());
            }
        })
        .build(app)?;

    Ok(())
}

#[tauri::command]
pub fn open_dashboard(app: tauri::AppHandle) {
    show_main_window(&app);
}

fn show_main_window(app: &tauri::AppHandle) {
    if let Some(hud) = app.get_webview_window("hud") {
        let _ = hud.hide();
    }
    let window = match app.get_webview_window("main") {
        Some(window) => window,
        // The window went away without an exit and GST kept recording (v0.5.1):
        // build it again from the app's own window config.
        None => match rebuild_main_window(app) {
            Ok(window) => window,
            Err(error) => {
                eprintln!("could not rebuild the main window: {error}");
                return;
            }
        },
    };
    let _ = window.show();
    let _ = window.unminimize();
    let _ = window.set_focus();
}

fn hover(app: tauri::AppHandle, origin: tauri::PhysicalPosition<f64>) {
    use std::sync::atomic::{AtomicBool, Ordering};
    use std::time::{Duration, Instant};
    static BUSY: AtomicBool = AtomicBool::new(false);
    if !crate::companion::hud_enabled() || BUSY.swap(true, Ordering::AcqRel) {
        return;
    }
    std::thread::spawn(move || {
        let _ = show_hover(&app, origin);
        BUSY.store(false, Ordering::Release);
    });

    fn show_hover(
        app: &tauri::AppHandle,
        origin: tauri::PhysicalPosition<f64>,
    ) -> tauri::Result<()> {
        std::thread::sleep(Duration::from_millis(300));
        let Some(monitor) = app.monitor_from_point(origin.x, origin.y)? else {
            return Ok(());
        };
        let scale = monitor.scale_factor();
        let near = |p: tauri::PhysicalPosition<f64>| {
            (p.x - origin.x).abs().max((p.y - origin.y).abs()) <= 28.0 * scale
        };
        if !near(app.cursor_position()?) {
            return Ok(());
        }
        let window = match app.get_webview_window("hud") {
            Some(window) => window,
            None => tauri::WebviewWindowBuilder::new(
                app,
                "hud",
                tauri::WebviewUrl::App("hud.html".into()),
            )
            .title("KnowMe Quick HUD")
            .visible(false)
            .decorations(false)
            .resizable(false)
            .focusable(false)
            .focused(false)
            .skip_taskbar(true)
            .always_on_top(true)
            .inner_size(320., 264.)
            .build()?,
        };
        let area = monitor.work_area();
        let width = 320. * scale;
        let height = 264. * scale;
        let x = (origin.x - width * 0.5)
            .min((area.position.x + area.size.width as i32) as f64 - width - 8.)
            .max(area.position.x as f64);
        let y = (origin.y - height - 22. * scale)
            .min((area.position.y + area.size.height as i32) as f64 - height - 8.)
            .max(area.position.y as f64);
        if !near(app.cursor_position()?) {
            return Ok(());
        }
        window.set_position(tauri::PhysicalPosition::new(x as i32, y as i32))?;
        window.show()?;
        let mut inside = Instant::now();
        while window.is_visible().unwrap_or(false) && crate::companion::hud_enabled() {
            std::thread::sleep(Duration::from_millis(100));
            let Ok(p) = app.cursor_position() else { break };
            if near(p) || (p.x >= x && p.x <= x + width && p.y >= y && p.y <= y + height) {
                inside = Instant::now();
            }
            if inside.elapsed() > Duration::from_millis(380) {
                break;
            }
        }
        window.hide()
    }
}

/// Builds the main window again, hidden, with the taskbar icon and 文字大小
/// start-up gives it; the caller shows it when the user asks for it.
pub fn rebuild_main_window(app: &tauri::AppHandle) -> tauri::Result<tauri::WebviewWindow> {
    let config = app
        .config()
        .app
        .windows
        .iter()
        .find(|window| window.label == "main")
        .ok_or(tauri::Error::WindowNotFound)?;
    let window = tauri::WebviewWindowBuilder::from_config(app, config)?
        .visible(false)
        .build()?;
    #[cfg(windows)]
    if let Err(error) = crate::window_icon::apply(&window) {
        eprintln!("could not set the taskbar icon: {error}");
    }
    crate::commands::apply_stored_text_size(app);
    Ok(window)
}
