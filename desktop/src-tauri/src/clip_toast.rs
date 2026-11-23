//! Um único aviso curto por vez, mesmo quando a janela principal está na bandeja.
use std::sync::mpsc::{self, RecvTimeoutError, Sender};
use std::time::Duration;
use tauri::{AppHandle, Manager, PhysicalPosition};

const LIFETIME: Duration = Duration::from_millis(2600);

pub fn start(app: AppHandle) -> Sender<String> {
    let (output, input) = mpsc::channel::<String>();
    std::thread::spawn(move || {
        let Some(window) = app.get_webview_window("clip-toast") else { return };
        // GTK só cria a superfície nativa quando a janela aparece pela primeira vez.
        #[cfg(not(target_os = "linux"))]
        let _ = window.set_ignore_cursor_events(true);
        #[cfg(target_os = "linux")]
        let mut notification_id = String::from("0");
        while let Ok(mut message) = input.recv() {
            loop {
                // Em rajadas, basta o aviso mais recente.
                while let Ok(next) = input.try_recv() { message = next; }
                #[cfg(target_os = "linux")]
                if std::env::var_os("WAYLAND_DISPLAY").is_some() && wayland_notice(&message, &mut notification_id) {
                    let _ = window.hide();
                    break;
                }

                let monitor = app.cursor_position().ok().and_then(|p| app.monitor_from_point(p.x, p.y).ok().flatten())
                    .or_else(|| app.primary_monitor().ok().flatten());
                if let Some(monitor) = monitor {
                    let area = monitor.work_area();
                    let gap = (16.0 * monitor.scale_factor()).round() as i32;
                    let width = (320.0 * monitor.scale_factor()).round() as i32;
                    let x = area.position.x + (area.size.width as i32 - width - gap).max(0);
                    let _ = window.set_position(PhysicalPosition::new(x, area.position.y + gap));
                }
                let text = serde_json::Value::String(message).to_string();
                let _ = window.eval(format!("document.getElementById('message').textContent = {text}"));
                if window.show().is_ok() {
                    #[cfg(target_os = "linux")]
                    let _ = window.set_ignore_cursor_events(true);
                }
                match input.recv_timeout(LIFETIME) {
                    Ok(next) => message = next,
                    Err(RecvTimeoutError::Timeout) => { let _ = window.hide(); break; }
                    Err(RecvTimeoutError::Disconnected) => return,
                }
            }
        }
    });
    output
}

// O compositor Wayland posiciona os banners. A notificação transitória respeita o Não Perturbe.
#[cfg(target_os = "linux")]
fn wayland_notice(message: &str, id: &mut String) -> bool {
    let path = std::env::var("PATH").unwrap_or_default();
    let body = message.replace('&', "&amp;").replace('<', "&lt;").replace('>', "&gt;");
    let args = ["-a", "Dita", "-i", "edit-paste", "-h", "boolean:transient:true", "-t", "2600",
        "-p", "-r", id.as_str(), "--", "Dita · Área de transferência", &body];
    let Some(out) = crate::detect::run("notify-send", &args, &path, Duration::from_secs(2)) else { return false };
    if !out.ok { return false; }
    *id = out.stdout.trim().parse::<u32>().unwrap_or(0).to_string();
    true
}
