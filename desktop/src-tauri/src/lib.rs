//! Dita Desktop: roda o relay de transcrição neste computador e pareia o celular por QR code.

pub mod config;
pub mod detect;
pub mod net;
pub mod pairing;
pub mod relay;
pub mod relay_api;
pub mod secrets;
pub mod tailscale;
pub mod terminal;
pub mod tls;

use config::Config;
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, RwLock};
use std::time::Duration;
use tauri::menu::{Menu, MenuItem, PredefinedMenuItem};
use tauri::tray::TrayIconBuilder;
use tauri::{AppHandle, Emitter, Manager, RunEvent, WindowEvent};

pub struct App {
    cfg_dir: PathBuf,
    resource_dir: Option<PathBuf>,
    config: Mutex<Config>,
    relay: relay::Shared,
    path_env: RwLock<String>,
    /// Segredo do QR atual (vive só em memória, aqui e no relay).
    pair: Mutex<Option<relay_api::PairSecret>>,
    seen_requests: Mutex<Vec<String>>,
    serve_error: Mutex<Option<String>>,
}

type Res<T> = Result<T, String>;

impl App {
    fn cfg(&self) -> Config {
        self.config.lock().unwrap().clone()
    }
    fn path(&self) -> String {
        self.path_env.read().unwrap().clone()
    }
    fn api(&self) -> relay_api::Api {
        let c = self.config.lock().unwrap();
        relay_api::Api { port: c.relay_port, token: c.token.clone() }
    }
    fn running(&self) -> bool {
        self.relay.lock().unwrap().state.running
    }
    fn scratch(&self) -> PathBuf {
        self.cfg_dir.join("tmp")
    }
}

fn hostname() -> String {
    let from_env = std::env::var("COMPUTERNAME").or_else(|_| std::env::var("HOSTNAME")).unwrap_or_default();
    if !from_env.trim().is_empty() {
        return from_env.trim().to_string();
    }
    detect::run("hostname", &[], "/bin:/usr/bin:/usr/sbin", Duration::from_secs(3))
        .map(|o| o.stdout.trim().to_string())
        .unwrap_or_default()
}

/// Nome amigável: no macOS o "Nome do computador" (scutil), senão o hostname sem domínio.
fn default_device_name() -> String {
    #[cfg(target_os = "macos")]
    if let Some(o) = detect::run("/usr/sbin/scutil", &["--get", "ComputerName"], "/usr/bin:/bin", Duration::from_secs(3)) {
        let n = o.stdout.trim();
        if o.ok && !n.is_empty() {
            return n.to_string();
        }
    }
    hostname().split('.').next().unwrap_or("").to_string()
}

// ---------- ambiente do relay ----------

/// Variáveis do processo do relay. `lan_bind` é 0.0.0.0 no app (o smoke test usa 127.0.0.1).
pub fn build_env(cfg: &Config, cfg_dir: &Path, cert: Option<&tls::CertInfo>, lan_bind: &str, path_env: &str, ffmpeg: Option<&Path>) -> Vec<(String, String)> {
    let mut env: Vec<(String, String)> = vec![
        ("PATH".into(), path_env.into()),
        ("VOICE_RELAY_TOKEN".into(), cfg.token.clone()),
        ("VOICE_RELAY_HOST".into(), "127.0.0.1".into()),
        ("VOICE_RELAY_PORT".into(), cfg.relay_port.to_string()),
        ("VOICE_RELAY_NAME".into(), cfg.device_name.clone()),
        ("VOICE_RELAY_DEVICES_FILE".into(), cfg_dir.join("devices.json").display().to_string()),
        ("VOICE_RELAY_PROFILE_FILE".into(), cfg_dir.join("profile.json").display().to_string()),
        ("VOICE_DEFAULT_LANGUAGE".into(), "pt-BR".into()),
        ("NODE_NO_WARNINGS".into(), "1".into()),
    ];
    if let Some(c) = cert.filter(|_| cfg.lan_enabled) {
        env.push(("VOICE_RELAY_TLS_CERT".into(), c.cert_path.display().to_string()));
        env.push(("VOICE_RELAY_TLS_KEY".into(), c.key_path.display().to_string()));
        env.push(("VOICE_RELAY_TLS_PORT".into(), cfg.lan_port.to_string()));
        env.push(("VOICE_RELAY_TLS_HOST".into(), lan_bind.into()));
    }
    if let Some(f) = ffmpeg {
        env.push(("VOICE_FFMPEG_BIN".into(), f.display().to_string()));
    }
    if !cfg.gemini_api_key.trim().is_empty() {
        env.push(("GEMINI_API_KEY".into(), cfg.gemini_api_key.trim().into()));
    }
    if !cfg.local_model_path.trim().is_empty() {
        env.push(("LOCAL_MODEL_PATH".into(), cfg.local_model_path.trim().into()));
    }
    env
}

fn cert_for(app: &App, cfg: &Config) -> Res<tls::CertInfo> {
    let ips = net::lan_ips();
    let host = hostname();
    let mut names = vec![host.clone()];
    if !host.contains('.') && !host.is_empty() {
        names.push(format!("{host}.local"));
    }
    tls::ensure(&app.cfg_dir, &format!("Dita Desktop ({})", cfg.device_name), &names, &ips)
}

fn start_relay(handle: &AppHandle) -> Res<()> {
    let app = handle.state::<App>();
    let cfg = app.cfg();
    let path_env = app.path();
    let (check, node) = detect::detect_node(&cfg.node_path, &path_env);
    let node = node.ok_or_else(|| format!("{}. {}", check.detail, check.hint.unwrap_or_default()))?;
    let relay_dir = relay::resolve_relay_dir(&cfg.relay_dir, app.resource_dir.as_deref())
        .ok_or("Não achei o relay (src/server.ts). Confira a pasta do relay em Início > Avançado.")?;
    let cert = if cfg.lan_enabled { Some(cert_for(&app, &cfg)?) } else { None };
    let ffmpeg = detect::which("ffmpeg", &path_env);
    let env = build_env(&cfg, &app.cfg_dir, cert.as_ref(), "0.0.0.0", &path_env, ffmpeg.as_deref());
    let mut secrets = vec![cfg.token.clone()];
    if !cfg.gemini_api_key.is_empty() {
        secrets.push(cfg.gemini_api_key.clone());
    }
    let h = handle.clone();
    let sink: relay::LogSink = Arc::new(move |line| {
        let _ = h.emit("relay-log", line);
    });
    *app.pair.lock().unwrap() = None;
    relay::start(&app.relay, relay::LaunchSpec { node: node.path, node_flag: node.flag, relay_dir, env, secrets }, sink)
}

fn stop_relay(handle: &AppHandle) {
    let app = handle.state::<App>();
    relay::stop(&app.relay);
    *app.pair.lock().unwrap() = None;
}

/// Liga o `tailscale serve` se o modo estiver ativo (é idempotente; roda ao abrir e ao trocar portas).
fn apply_tailscale(app: &App, cfg: &Config) -> Res<()> {
    if !cfg.tailscale_enabled {
        return Ok(());
    }
    let path_env = app.path();
    let cli = detect::find_tailscale(&path_env).ok_or("Tailscale não instalada")?;
    let st = tailscale::status(&path_env);
    if !st.running {
        return Err("A Tailscale não está conectada. Entre na sua conta na aba Tailscale.".into());
    }
    if !st.https_enabled {
        return Err("Os certificados HTTPS estão desligados na sua tailnet. Ligue MagicDNS e \"HTTPS Certificates\" em login.tailscale.com/admin/dns.".into());
    }
    tailscale::enable_serve(&cli, cfg.tailscale_https_port, cfg.relay_port, &path_env)
}

// ---------- comandos ----------

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Overview {
    relay: relay::RelayState,
    healthy: bool,
    version: Option<String>,
    relay_dir: Option<String>,
    config: ConfigView,
    config_dir: String,
    os: &'static str,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ConfigView {
    device_name: String,
    relay_port: u16,
    tailscale_enabled: bool,
    tailscale_https_port: u16,
    lan_enabled: bool,
    lan_port: u16,
    custom_urls: Vec<String>,
    has_gemini_key: bool,
    local_model_path: String,
    node_path: String,
    relay_dir: String,
    auto_start_relay: bool,
}

fn view(c: &Config) -> ConfigView {
    ConfigView {
        device_name: c.device_name.clone(),
        relay_port: c.relay_port,
        tailscale_enabled: c.tailscale_enabled,
        tailscale_https_port: c.tailscale_https_port,
        lan_enabled: c.lan_enabled,
        lan_port: c.lan_port,
        custom_urls: c.custom_urls.clone(),
        has_gemini_key: !c.gemini_api_key.is_empty(),
        local_model_path: c.local_model_path.clone(),
        node_path: c.node_path.clone(),
        relay_dir: c.relay_dir.clone(),
        auto_start_relay: c.auto_start_relay,
    }
}

async fn blocking<T: Send + 'static>(f: impl FnOnce() -> T + Send + 'static) -> Res<T> {
    tauri::async_runtime::spawn_blocking(f).await.map_err(|e| e.to_string())
}

#[tauri::command]
async fn overview(handle: AppHandle) -> Res<Overview> {
    blocking(move || {
        let app = handle.state::<App>();
        let cfg = app.cfg();
        let state = app.relay.lock().unwrap().state.clone();
        let healthy = state.running && app.api().healthy();
        let dir = relay::resolve_relay_dir(&cfg.relay_dir, app.resource_dir.as_deref());
        Overview {
            relay: state,
            healthy,
            version: dir.as_deref().and_then(relay::relay_version),
            relay_dir: dir.map(|d| d.display().to_string()),
            config: view(&cfg),
            config_dir: app.cfg_dir.display().to_string(),
            os: std::env::consts::OS,
        }
    })
    .await
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct Checks {
    node: detect::Check,
    codex: detect::Check,
    claude: detect::Check,
    ffmpeg: detect::Check,
    local_model: detect::Check,
}

#[tauri::command]
async fn checks(handle: AppHandle) -> Res<Checks> {
    blocking(move || {
        let app = handle.state::<App>();
        let cfg = app.cfg();
        let p = app.path();
        Checks {
            node: detect::detect_node(&cfg.node_path, &p).0,
            codex: detect::detect_codex(&p),
            claude: detect::detect_claude(&p),
            ffmpeg: detect::detect_ffmpeg(&p),
            local_model: detect::detect_local_model(&cfg.local_model_path),
        }
    })
    .await
}

#[tauri::command]
async fn relay_start(handle: AppHandle) -> Res<()> {
    blocking(move || start_relay(&handle)).await?
}

#[tauri::command]
async fn relay_stop(handle: AppHandle) -> Res<()> {
    blocking(move || stop_relay(&handle)).await
}

#[tauri::command]
async fn relay_restart(handle: AppHandle) -> Res<()> {
    blocking(move || {
        stop_relay(&handle);
        start_relay(&handle)
    })
    .await?
}

#[tauri::command]
fn logs(state: tauri::State<'_, App>) -> Vec<String> {
    state.relay.lock().unwrap().logs.iter().cloned().collect()
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SettingsInput {
    device_name: Option<String>,
    relay_port: Option<u16>,
    tailscale_enabled: Option<bool>,
    tailscale_https_port: Option<u16>,
    lan_enabled: Option<bool>,
    lan_port: Option<u16>,
    custom_urls: Option<Vec<String>>,
    /// `Some("")` apaga a chave.
    gemini_api_key: Option<String>,
    local_model_path: Option<String>,
    node_path: Option<String>,
    relay_dir: Option<String>,
    auto_start_relay: Option<bool>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct SaveResult {
    restarted: bool,
    warnings: Vec<String>,
}

#[tauri::command]
async fn save_settings(handle: AppHandle, input: SettingsInput) -> Res<SaveResult> {
    blocking(move || {
        let app = handle.state::<App>();
        let old = app.cfg();
        let mut c = old.clone();
        let mut warnings = Vec::new();
        if let Some(v) = input.device_name {
            let v = v.trim().chars().filter(|ch| !ch.is_control()).take(64).collect::<String>();
            if !v.is_empty() {
                c.device_name = v;
            }
        }
        for (dst, src, label) in [
            (&mut c.relay_port, input.relay_port, "porta do relay"),
            (&mut c.tailscale_https_port, input.tailscale_https_port, "porta HTTPS da Tailscale"),
            (&mut c.lan_port, input.lan_port, "porta da rede local"),
        ] {
            if let Some(p) = src {
                if p < 1024 {
                    return Err(format!("{label}: use uma porta entre 1024 e 65535"));
                }
                *dst = p;
            }
        }
        if c.lan_port == c.relay_port {
            return Err("A porta da rede local precisa ser diferente da porta do relay.".into());
        }
        if let Some(v) = input.tailscale_enabled {
            c.tailscale_enabled = v;
        }
        if let Some(v) = input.lan_enabled {
            c.lan_enabled = v;
        }
        if let Some(urls) = input.custom_urls {
            let mut ok = Vec::new();
            for u in urls.iter().filter(|u| !u.trim().is_empty()) {
                ok.push(pairing::normalize_custom_url(u)?);
            }
            c.custom_urls = ok;
        }
        if let Some(k) = input.gemini_api_key {
            c.gemini_api_key = k.trim().to_string();
        }
        if let Some(v) = input.local_model_path {
            c.local_model_path = v.trim().into();
        }
        if let Some(v) = input.node_path {
            c.node_path = v.trim().into();
        }
        if let Some(v) = input.relay_dir {
            c.relay_dir = v.trim().into();
        }
        if let Some(v) = input.auto_start_relay {
            c.auto_start_relay = v;
        }
        c.save(&app.cfg_dir).map_err(|e| format!("não consegui salvar: {e}"))?;
        *app.config.lock().unwrap() = c.clone();

        // Tailscale: liga/desliga o serve
        let path_env = app.path();
        if old.tailscale_enabled && (!c.tailscale_enabled || old.tailscale_https_port != c.tailscale_https_port) {
            if let Some(cli) = detect::find_tailscale(&path_env) {
                if let Err(e) = tailscale::disable_serve(&cli, old.tailscale_https_port, &path_env) {
                    warnings.push(e);
                }
            }
        }
        let ts_changed = old.tailscale_enabled != c.tailscale_enabled || old.tailscale_https_port != c.tailscale_https_port || old.relay_port != c.relay_port;
        if c.tailscale_enabled && ts_changed {
            match apply_tailscale(&app, &c) {
                Ok(()) => *app.serve_error.lock().unwrap() = None,
                Err(e) => {
                    *app.serve_error.lock().unwrap() = Some(e.clone());
                    warnings.push(e);
                }
            }
        }
        let needs_restart = old.relay_port != c.relay_port
            || old.lan_enabled != c.lan_enabled
            || old.lan_port != c.lan_port
            || old.device_name != c.device_name
            || old.gemini_api_key != c.gemini_api_key
            || old.local_model_path != c.local_model_path
            || old.node_path != c.node_path
            || old.relay_dir != c.relay_dir;
        let mut restarted = false;
        if needs_restart && app.running() {
            stop_relay(&handle);
            start_relay(&handle)?;
            restarted = true;
        }
        Ok(SaveResult { restarted, warnings })
    })
    .await?
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct NetworkView {
    tailscale: tailscale::TsStatus,
    tailscale_url: Option<String>,
    serve_error: Option<String>,
    lan_ips: Vec<String>,
    fingerprint: Option<String>,
    urls: Vec<pairing::PairUrl>,
    install: tailscale::InstallPlan,
}

fn current_urls(app: &App, cfg: &Config, ts: &tailscale::TsStatus) -> (Vec<pairing::PairUrl>, Option<String>, Vec<std::net::IpAddr>) {
    let ts_url = if cfg.tailscale_enabled { tailscale::serve_url(ts, cfg.tailscale_https_port) } else { None };
    let ips = if cfg.lan_enabled { net::lan_ips() } else { vec![] };
    let fp = if cfg.lan_enabled { cert_for(app, cfg).ok().map(|c| c.fingerprint) } else { None };
    (pairing::collect_urls(ts_url.as_deref(), &ips, cfg.lan_enabled.then_some(cfg.lan_port), &cfg.custom_urls), fp, ips)
}

#[tauri::command]
async fn network(handle: AppHandle) -> Res<NetworkView> {
    blocking(move || {
        let app = handle.state::<App>();
        let cfg = app.cfg();
        let p = app.path();
        let ts = tailscale::status(&p);
        let (urls, fp, ips) = current_urls(&app, &cfg, &ts);
        let serve_error = app.serve_error.lock().unwrap().clone();
        NetworkView {
            tailscale_url: tailscale::serve_url(&ts, cfg.tailscale_https_port),
            tailscale: ts,
            serve_error,
            lan_ips: ips.iter().map(|i| i.to_string()).collect(),
            fingerprint: fp,
            urls,
            install: tailscale::install_plan(std::env::consts::OS, detect::which("brew", &p).is_some(), detect::which("winget", &p).is_some()),
        }
    })
    .await
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct PairView {
    uri: String,
    svg: String,
    urls: Vec<pairing::PairUrl>,
    fingerprint: Option<String>,
    expires_at: String,
    name: String,
}

#[tauri::command]
async fn pairing_qr(handle: AppHandle, renew: bool) -> Res<PairView> {
    blocking(move || {
        let app = handle.state::<App>();
        if !app.running() {
            return Err("Inicie o relay para gerar o QR de pareamento.".into());
        }
        let cfg = app.cfg();
        let ts = if cfg.tailscale_enabled { tailscale::status(&app.path()) } else { Default::default() };
        let (urls, fp, _) = current_urls(&app, &cfg, &ts);
        if urls.is_empty() {
            return Err("Nenhuma conexão ativa. Ligue Tailscale, rede local ou uma URL própria na aba Rede.".into());
        }
        let secret = {
            let mut cur = app.pair.lock().unwrap();
            let valid = cur.as_ref().is_some_and(|s| !expired(&s.expires_at));
            if renew || !valid {
                *cur = Some(app.api().create_secret()?);
            }
            cur.clone().unwrap()
        };
        let uri = pairing::build_uri(&cfg.device_name, &secret.secret, &urls, fp.as_deref());
        Ok(PairView { svg: pairing::qr_svg(&uri)?, uri, urls, fingerprint: fp, expires_at: secret.expires_at, name: cfg.device_name })
    })
    .await?
}

/// ISO 8601 do relay (sempre UTC "…Z") contra o relógio local.
fn expired(iso: &str) -> bool {
    parse_iso_secs(iso).is_none_or(|t| t <= now_secs() + 15)
}

fn now_secs() -> u64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0)
}

/// "2026-11-21T22:10:00.000Z" → segundos Unix.
pub fn parse_iso_secs(s: &str) -> Option<u64> {
    let (date, time) = s.trim_end_matches('Z').split_once('T')?;
    let mut d = date.split('-').map(|x| x.parse::<i64>().ok());
    let (y, m, day) = (d.next()??, d.next()??, d.next()??);
    let mut t = time.split(':');
    let (hh, mm) = (t.next()?.parse::<i64>().ok()?, t.next()?.parse::<i64>().ok()?);
    let ss = t.next()?.split('.').next()?.parse::<i64>().ok()?;
    // dias desde 1970 (algoritmo de Howard Hinnant)
    let y2 = if m <= 2 { y - 1 } else { y };
    let era = y2.div_euclid(400);
    let yoe = y2 - era * 400;
    let mp = (m + 9) % 12;
    let doy = (153 * mp + 2) / 5 + day - 1;
    let doe = yoe * 365 + yoe / 4 - yoe / 100 + doy;
    let days = era * 146_097 + doe - 719_468;
    u64::try_from(days * 86_400 + hh * 3600 + mm * 60 + ss).ok()
}

#[tauri::command]
async fn pair_requests(handle: AppHandle) -> Res<Vec<relay_api::PendingRequest>> {
    blocking(move || {
        let app = handle.state::<App>();
        if !app.running() {
            return Ok(vec![]);
        }
        app.api().pending()
    })
    .await?
}

#[tauri::command]
async fn pair_decide(handle: AppHandle, request_id: String, approve: bool) -> Res<()> {
    blocking(move || {
        let app = handle.state::<App>();
        app.api().decide(&request_id, approve)?;
        if approve {
            // segredo usado: o próximo QR é outro
            *app.pair.lock().unwrap() = None;
        }
        Ok(())
    })
    .await?
}

#[tauri::command]
async fn devices(handle: AppHandle) -> Res<Vec<relay_api::Device>> {
    blocking(move || {
        let app = handle.state::<App>();
        if !app.running() {
            return Err("Inicie o relay para ver os aparelhos.".into());
        }
        app.api().devices()
    })
    .await?
}

#[tauri::command]
async fn revoke_device(handle: AppHandle, id: String) -> Res<()> {
    blocking(move || handle.state::<App>().api().revoke(&id)).await?
}

/// Troca o token mestre (o do homelab/uso manual). Aparelhos pareados por QR continuam valendo.
#[tauri::command]
async fn rotate_master_token(handle: AppHandle) -> Res<()> {
    blocking(move || {
        let app = handle.state::<App>();
        {
            let mut c = app.config.lock().unwrap();
            c.token = secrets::generate_token();
            c.save(&app.cfg_dir).map_err(|e| e.to_string())?;
        }
        if app.running() {
            stop_relay(&handle);
            start_relay(&handle)?;
        }
        Ok(())
    })
    .await?
}

#[tauri::command]
async fn regenerate_cert(handle: AppHandle) -> Res<String> {
    blocking(move || {
        let app = handle.state::<App>();
        let cfg = app.cfg();
        let host = hostname();
        let info = tls::regenerate(&app.cfg_dir, &format!("Dita Desktop ({})", cfg.device_name), &[host], &net::lan_ips())?;
        if app.running() && cfg.lan_enabled {
            stop_relay(&handle);
            start_relay(&handle)?;
        }
        Ok(info.fingerprint)
    })
    .await?
}

#[tauri::command]
async fn open_login(handle: AppHandle, tool: String) -> Res<()> {
    blocking(move || {
        let app = handle.state::<App>();
        let p = app.path();
        let argv: Vec<String> = match tool.as_str() {
            "codex" => vec![detect::which("codex", &p).map(|x| x.display().to_string()).unwrap_or("codex".into()), "login".into()],
            "claude" => vec![detect::which("claude", &p).map(|x| x.display().to_string()).unwrap_or("claude".into()), "auth".into(), "login".into()],
            "tailscale" => {
                let st = tailscale::status(&p);
                if let Some(u) = st.auth_url {
                    return terminal::open_url(&u);
                }
                let cli = detect::find_tailscale(&p).ok_or("Tailscale não instalada")?;
                if std::env::consts::OS == "linux" {
                    vec!["sudo".into(), cli.display().to_string(), "up".into()]
                } else {
                    vec![cli.display().to_string(), "up".into()]
                }
            }
            _ => return Err("login desconhecido".into()),
        };
        config::ensure_private_dir(&app.scratch()).map_err(|e| e.to_string())?;
        terminal::open_in_terminal(&argv, &p, &app.scratch())
    })
    .await?
}

/// Instala a Tailscale (só depois da confirmação na tela): Terminal com brew/winget, ou a página oficial.
#[tauri::command]
async fn tailscale_install(handle: AppHandle) -> Res<String> {
    blocking(move || {
        let app = handle.state::<App>();
        let p = app.path();
        let plan = tailscale::install_plan(std::env::consts::OS, detect::which("brew", &p).is_some(), detect::which("winget", &p).is_some());
        if let Some(cmd) = &plan.run {
            config::ensure_private_dir(&app.scratch()).map_err(|e| e.to_string())?;
            let argv: Vec<String> = cmd.split_whitespace().map(String::from).collect();
            terminal::open_in_terminal(&argv, &p, &app.scratch())?;
            Ok("terminal".into())
        } else if plan.manual.is_some() {
            Ok("manual".into())
        } else {
            terminal::open_url(&plan.url)?;
            Ok("browser".into())
        }
    })
    .await?
}

/// Perfil do teclado: do relay quando ele está no ar; senão, o arquivo salvo (só leitura).
#[tauri::command]
async fn profile_get(handle: AppHandle) -> Res<serde_json::Value> {
    blocking(move || {
        let app = handle.state::<App>();
        if app.running() {
            if let Ok(v) = app.api().profile_get() {
                return Ok(v);
            }
        }
        let empty = serde_json::json!({ "version": 0, "updatedAt": 0, "profile": {} });
        Ok(std::fs::read_to_string(app.cfg_dir.join("profile.json"))
            .ok()
            .and_then(|s| serde_json::from_str(&s).ok())
            .unwrap_or(empty))
    })
    .await?
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct ProfileSave {
    saved: bool,
    state: serde_json::Value,
}

#[tauri::command]
async fn profile_put(handle: AppHandle, base_version: i64, profile: serde_json::Value) -> Res<ProfileSave> {
    blocking(move || {
        let app = handle.state::<App>();
        if !app.running() {
            return Err("Inicie o relay para salvar (é ele que sincroniza com o celular).".into());
        }
        let (saved, state) = app.api().profile_put(base_version, &profile)?;
        Ok(ProfileSave { saved, state })
    })
    .await?
}

#[tauri::command]
fn open_url(url: String) -> Res<()> {
    terminal::open_url(&url)
}

#[tauri::command]
fn autostart_get(handle: AppHandle) -> bool {
    use tauri_plugin_autostart::ManagerExt;
    handle.autolaunch().is_enabled().unwrap_or(false)
}

#[tauri::command]
fn autostart_set(handle: AppHandle, enabled: bool) -> Res<()> {
    use tauri_plugin_autostart::ManagerExt;
    let m = handle.autolaunch();
    if enabled { m.enable() } else { m.disable() }.map_err(|e| e.to_string())
}

// ---------- janela, bandeja e vigia de pedidos ----------

fn show_main(handle: &AppHandle) {
    if let Some(w) = handle.get_webview_window("main") {
        let _ = w.show();
        let _ = w.unminimize();
        let _ = w.set_focus();
    }
}

/// A cada segundo: pedidos de pareamento novos trazem a janela para frente; atualiza a bandeja.
fn spawn_watcher(handle: AppHandle, tray_status: MenuItem<tauri::Wry>, tray_toggle: MenuItem<tauri::Wry>) {
    std::thread::spawn(move || {
        let mut last_running = None;
        loop {
            std::thread::sleep(Duration::from_secs(1));
            let app = handle.state::<App>();
            let running = app.running();
            if last_running != Some(running) {
                last_running = Some(running);
                let _ = tray_status.set_text(if running { "Relay: rodando" } else { "Relay: parado" });
                let _ = tray_toggle.set_text(if running { "Parar relay" } else { "Iniciar relay" });
                if let Some(t) = handle.tray_by_id("main") {
                    let _ = t.set_tooltip(Some(if running { "Dita Desktop: relay rodando" } else { "Dita Desktop: relay parado" }));
                }
                let _ = handle.emit("relay-state", running);
            }
            if !running {
                continue;
            }
            let Ok(list) = app.api().pending() else { continue };
            let ids: Vec<String> = list.iter().map(|r| r.request_id.clone()).collect();
            let fresh = {
                let mut seen = app.seen_requests.lock().unwrap();
                let fresh = ids.iter().any(|id| !seen.contains(id));
                *seen = ids;
                fresh
            };
            if fresh {
                show_main(&handle);
                if let Some(w) = handle.get_webview_window("main") {
                    let _ = w.request_user_attention(Some(tauri::UserAttentionType::Critical));
                }
                let _ = handle.emit("pair-requests", &list);
            }
        }
    });
}

fn setup_tray(app: &tauri::App) -> tauri::Result<(MenuItem<tauri::Wry>, MenuItem<tauri::Wry>)> {
    let status = MenuItem::with_id(app, "status", "Relay: parado", false, None::<&str>)?;
    let open = MenuItem::with_id(app, "open", "Abrir Dita Desktop", true, None::<&str>)?;
    let toggle = MenuItem::with_id(app, "toggle", "Iniciar relay", true, None::<&str>)?;
    let quit = MenuItem::with_id(app, "quit", "Sair", true, None::<&str>)?;
    let sep = PredefinedMenuItem::separator(app)?;
    let menu = Menu::with_items(app, &[&status, &sep, &open, &toggle, &quit])?;
    let mut builder = TrayIconBuilder::with_id("main")
        .tooltip("Dita Desktop")
        .menu(&menu)
        .show_menu_on_left_click(true)
        .on_menu_event(|app, event| match event.id.as_ref() {
            "open" => show_main(app),
            "toggle" => {
                let h = app.clone();
                std::thread::spawn(move || {
                    if h.state::<App>().running() {
                        stop_relay(&h);
                    } else if let Err(e) = start_relay(&h) {
                        let _ = h.emit("relay-log", format!("[dita] {e}"));
                        show_main(&h);
                    }
                });
            }
            "quit" => {
                stop_relay(app);
                app.exit(0);
            }
            _ => {}
        });
    if let Ok(icon) = tauri::image::Image::from_bytes(include_bytes!("../icons/tray.png")) {
        builder = builder.icon(icon);
    } else if let Some(icon) = app.default_window_icon() {
        builder = builder.icon(icon.clone());
    }
    builder.build(app)?;
    Ok((status, toggle))
}

#[cfg_attr(mobile, tauri::mobile_entry_point)]
pub fn run() {
    let app = tauri::Builder::default()
        .plugin(tauri_plugin_autostart::init(tauri_plugin_autostart::MacosLauncher::LaunchAgent, Some(vec!["--minimized"])))
        .setup(|app| {
            let cfg_dir = app.path().app_config_dir()?;
            let cfg = Config::load_or_init(&cfg_dir, &default_device_name())?;
            let path_env = detect::augmented_path();
            app.manage(App {
                cfg_dir,
                resource_dir: app.path().resource_dir().ok(),
                config: Mutex::new(cfg.clone()),
                relay: Arc::new(Mutex::new(relay::Inner::default())),
                path_env: RwLock::new(path_env),
                pair: Mutex::new(None),
                seen_requests: Mutex::new(Vec::new()),
                serve_error: Mutex::new(None),
            });
            let (status, toggle) = setup_tray(app)?;
            let handle = app.handle().clone();
            spawn_watcher(handle.clone(), status, toggle);
            if !std::env::args().any(|a| a == "--minimized") {
                show_main(&handle);
            }
            // sobe o relay e reaplica o tailscale serve sem travar a janela
            std::thread::spawn(move || {
                let app = handle.state::<App>();
                let cfg = app.cfg();
                if cfg.auto_start_relay {
                    if let Err(e) = start_relay(&handle) {
                        relay::push_log(&app.relay, &(Arc::new(|_| {}) as relay::LogSink), &format!("[dita] {e}"));
                    }
                }
                if let Err(e) = apply_tailscale(&app, &cfg) {
                    *app.serve_error.lock().unwrap() = Some(e);
                }
            });
            Ok(())
        })
        .on_window_event(|window, event| {
            // fechar a janela só esconde: o relay continua rodando na bandeja
            if let WindowEvent::CloseRequested { api, .. } = event {
                api.prevent_close();
                let _ = window.hide();
            }
        })
        .invoke_handler(tauri::generate_handler![
            overview,
            checks,
            relay_start,
            relay_stop,
            relay_restart,
            logs,
            save_settings,
            network,
            pairing_qr,
            pair_requests,
            pair_decide,
            devices,
            revoke_device,
            rotate_master_token,
            regenerate_cert,
            open_login,
            tailscale_install,
            open_url,
            profile_get,
            profile_put,
            autostart_get,
            autostart_set,
        ])
        .build(tauri::generate_context!())
        .expect("erro ao iniciar o Dita Desktop");
    app.run(|handle, event| match event {
        #[cfg(target_os = "macos")]
        RunEvent::Reopen { .. } => show_main(handle),
        RunEvent::ExitRequested { .. } | RunEvent::Exit => {
            if let Some(app) = handle.try_state::<App>() {
                relay::stop(&app.relay);
            }
        }
        _ => {}
    });
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn data_iso() {
        assert_eq!(parse_iso_secs("1970-01-01T00:00:00.000Z"), Some(0));
        assert_eq!(parse_iso_secs("2026-11-21T22:10:05.123Z"), Some(1_795_299_005));
        assert!(parse_iso_secs("ontem").is_none());
        assert!(expired("2000-01-01T00:00:00Z"));
        assert!(!expired("2099-01-01T00:00:00Z"));
    }

    #[test]
    fn ambiente_do_relay() {
        let dir = tempfile::tempdir().unwrap();
        let mut cfg = Config { token: "a".repeat(64), device_name: "Mac".into(), ..Default::default() };
        let cert = tls::CertInfo { cert_path: "/c.pem".into(), key_path: "/k.pem".into(), fingerprint: "f".into() };
        let get = |env: &[(String, String)], k: &str| env.iter().find(|(a, _)| a == k).map(|(_, v)| v.clone());
        let env = build_env(&cfg, dir.path(), Some(&cert), "0.0.0.0", "/usr/bin", None);
        assert_eq!(get(&env, "VOICE_RELAY_HOST").as_deref(), Some("127.0.0.1"), "HTTP fica só local");
        assert_eq!(get(&env, "VOICE_RELAY_TLS_CERT"), None, "LAN desligada: sem TLS");
        assert_eq!(get(&env, "VOICE_RELAY_TOKEN"), Some(cfg.token.clone()));
        assert!(get(&env, "VOICE_RELAY_DEVICES_FILE").unwrap().ends_with("devices.json"));
        assert_eq!(get(&env, "GEMINI_API_KEY"), None);
        cfg.lan_enabled = true;
        cfg.gemini_api_key = "k".into();
        let env = build_env(&cfg, dir.path(), Some(&cert), "127.0.0.1", "/usr/bin", Some(Path::new("/x/ffmpeg")));
        assert_eq!(get(&env, "VOICE_RELAY_TLS_HOST").as_deref(), Some("127.0.0.1"));
        assert_eq!(get(&env, "VOICE_RELAY_TLS_PORT").as_deref(), Some("3141"));
        assert_eq!(get(&env, "VOICE_FFMPEG_BIN").as_deref(), Some("/x/ffmpeg"));
        assert_eq!(get(&env, "GEMINI_API_KEY").as_deref(), Some("k"));
    }
}
