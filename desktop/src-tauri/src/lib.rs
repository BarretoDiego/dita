//! Dita Desktop: roda o serviço de ditado do Dita (o "relay") neste computador e pareia o celular por QR code.
//! Textos para a pessoa nunca dizem "relay": é sempre "o Dita".

mod clip_toast;
pub mod clipsync;
pub mod config;
pub mod detect;
pub mod fleet;
pub mod fonts;
pub mod net;
pub mod pairing;
pub mod relay;
pub mod relay_api;
pub mod remote;
pub mod secrets;
pub mod tailscale;
pub mod terminal;
pub mod tls;

use config::Config;
use serde::{Deserialize, Serialize};
use std::collections::HashMap;
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex, RwLock};
use std::time::{Duration, Instant};
use tauri::ipc::Channel;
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
    /// Serializa alterações de rota na inicialização e ao salvar as configurações.
    serve_lock: Mutex<()>,
    /// Último `tailscale status` lido pela tela Aparelhos.
    fleet: Mutex<Option<fleet::Fleet>>,
    /// Planos mostrados e ainda não executados (o JS só manda o id; os comandos ficam aqui).
    plans: Mutex<HashMap<String, PlanEntry>>,
    /// Nó remoto que criou o segredo do QR atual (quando outro computador é o servidor do celular).
    pair_remote: Mutex<Option<String>>,
    /// Cache dos pedidos de pareamento do nó remoto (o SSH roda no máximo a cada 3 s).
    remote_requests: Mutex<(Option<Instant>, Vec<relay_api::PendingRequest>)>,
    /// Uma consulta SSH de pedidos por vez (a janela e o vigia perguntam ao mesmo tempo).
    remote_fetch: Mutex<()>,
    /// Perfil do teclado lido do servidor remoto: (nó, quando, estado). Evita um SSH a cada 4 s.
    remote_profile: Mutex<Option<(String, Instant, serde_json::Value)>>,
    /// Área de transferência compartilhada com o celular.
    clip: clipsync::ClipSync,
    clip_toast: std::sync::mpsc::Sender<String>,
    /// Um pareamento da área de transferência por vez.
    clip_pair_busy: Mutex<()>,
    /// Última falha ao parear este computador com o nó remoto: (nó, quando, mensagem). Evita SSH em loop.
    clip_pair_fail: Mutex<Option<(String, Instant, String)>>,
}

/// Quanto tempo vale o perfil lido do servidor remoto.
const REMOTE_PROFILE_TTL: Duration = Duration::from_secs(12);
/// Um plano mostrado e não confirmado vale 10 minutos.
const PLAN_TTL: Duration = Duration::from_secs(600);

struct PlanEntry {
    plan: remote::Plan,
    target: remote::Target,
    bundle: Option<remote::Bundle>,
    created: Instant,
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
        if cfg!(target_os = "linux") && self.config.lock().unwrap().linux_user_service {
            return detect::run("systemctl", &["--user", "is-active", "--quiet", "voice-relay.service"], &self.path(), Duration::from_secs(4)).is_some_and(|o| o.ok);
        }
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
        ("DITA_WRITING_FILE".into(), cfg_dir.join("writing.json").display().to_string()),
        ("DITA_REWRITE_ENABLED".into(), if cfg.writing.enabled { "on" } else { "off" }.into()),
    ];
    if let Some(cli) = detect::find_tailscale(path_env) {
        env.push(("DITA_TAILSCALE_BIN".into(), cli.display().to_string()));
    }
    for (key, value) in [("DITA_OLLAMA_URL", &cfg.writing.ollama_url), ("DITA_OLLAMA_MODEL", &cfg.writing.ollama_model),
        ("DITA_REWRITE_API_BASE", &cfg.writing.api_base), ("DITA_REWRITE_API_MODEL", &cfg.writing.api_model),
        ("DITA_REWRITE_API_KEY_BASE", &cfg.writing_api_key_base), ("DITA_REWRITE_API_KEY", &cfg.writing_api_key)] {
        if !value.trim().is_empty() { env.push((key.into(), value.trim().into())); }
    }
    for (agent, var) in [("openrouter","OPENROUTER_API_KEY"),("openai","OPENAI_API_KEY"),("anthropic","ANTHROPIC_API_KEY")] {
        if let Some(key) = cfg.writing_keys.get(agent) { env.push((var.into(), key.clone())); }
    }
    if let Some(token) = cfg.clip_hubs.get(&cfg.clip_peer) {
        env.push(("DITA_CLIP_PEER_URL".into(), cfg.clip_peer.clone()));
        env.push(("DITA_CLIP_PEER_TOKEN".into(), token.clone()));
    }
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

/// O serviço usa a mesma configuração da janela e o diretório de providers já instalado.
#[cfg(target_os = "linux")]
pub fn serve_linux(cfg_dir: &Path) -> Res<()> {
    use std::os::unix::process::CommandExt;
    let cfg = Config::load_or_init(cfg_dir, &default_device_name()).map_err(|e| e.to_string())?;
    let path = detect::augmented_path();
    let dir = if cfg.relay_dir.is_empty() { std::env::current_dir().map_err(|e| e.to_string())? } else { PathBuf::from(&cfg.relay_dir) };
    let runtime = match std::env::var_os("DITA_RELAY_RUST_BIN") {
        Some(binary) => {
            let binary = PathBuf::from(binary);
            relay::Runtime::Rust(binary.canonicalize().map_err(|err| {
                format!("Não consegui acessar o relay Rust em {}: {err}", binary.display())
            })?)
        }
        None => relay::Runtime::resolve(&dir, &cfg.node_path, &path)?,
    };
    let cert = if cfg.lan_enabled {
        Some(tls::ensure(cfg_dir, &cfg.device_name, &[hostname()], &net::lan_ips())?)
    } else { None };
    let ffmpeg = detect::which("ffmpeg", &path);
    let mut cmd = runtime.command();
    cmd.current_dir(dir);
    for (key, value) in build_env(&cfg, cfg_dir, cert.as_ref(), "0.0.0.0", &path, ffmpeg.as_deref()) {
        // O serviço existente pode guardar o perfil e os aparelhos fora da pasta da janela.
        if matches!(key.as_str(), "VOICE_RELAY_PROFILE_FILE" | "VOICE_RELAY_DEVICES_FILE") && std::env::var_os(&key).is_some() { continue; }
        cmd.env(key, value);
    }
    cmd.env_remove("VOICE_RELAY_EXIT_WITH_PARENT");
    Err(cmd.exec().to_string())
}

fn service_action(app: &App, action: &str) -> Res<()> {
    let r = detect::run("systemctl", &["--user", action, "voice-relay.service"], &app.path(), Duration::from_secs(25))
        .ok_or("systemctl não respondeu")?;
    if r.ok { Ok(()) } else { Err(format!("Falha no serviço voice-relay ({action}): {}", r.stderr.trim())) }
}

fn start_relay(handle: &AppHandle) -> Res<()> {
    let app = handle.state::<App>();
    let cfg = app.cfg();
    if cfg!(target_os = "linux") && cfg.linux_user_service { return service_action(&app, "start"); }
    let path_env = app.path();
    let relay_dir = relay::resolve_relay_dir(&cfg.relay_dir, app.resource_dir.as_deref())
        .ok_or("Não achei o serviço do Dita. Confira a pasta do serviço em Início › Avançado.")?;
    let runtime = relay::Runtime::resolve(&relay_dir, &cfg.node_path, &path_env)?;
    let cert = if cfg.lan_enabled { Some(cert_for(&app, &cfg)?) } else { None };
    let ffmpeg = detect::which("ffmpeg", &path_env);
    let env = build_env(&cfg, &app.cfg_dir, cert.as_ref(), "0.0.0.0", &path_env, ffmpeg.as_deref());
    let mut secrets = vec![cfg.token.clone()];
    if !cfg.gemini_api_key.is_empty() {
        secrets.push(cfg.gemini_api_key.clone());
    }
    secrets.extend(cfg.writing_keys.values().cloned());
    secrets.extend(cfg.clip_hubs.values().cloned());
    secrets.extend(cfg.clip_tokens.values().cloned());
    if !cfg.writing_api_key.is_empty() { secrets.push(cfg.writing_api_key.clone()); }
    let h = handle.clone();
    let sink: relay::LogSink = Arc::new(move |line| {
        let _ = h.emit("relay-log", line);
    });
    *app.pair.lock().unwrap() = None;
    relay::start(&app.relay, relay::LaunchSpec { runtime, relay_dir, env, secrets }, sink)
}

fn stop_relay(handle: &AppHandle) -> Res<()> {
    let app = handle.state::<App>();
    if cfg!(target_os = "linux") && app.cfg().linux_user_service { return service_action(&app, "stop"); }
    relay::stop(&app.relay);
    *app.pair.lock().unwrap() = None;
    Ok(())
}

/// Liga o `tailscale serve` se o modo estiver ativo (é idempotente; roda ao abrir e ao trocar portas).
fn apply_tailscale(app: &App, cfg: &Config) -> Res<()> {
    if !cfg.tailscale_enabled {
        return Ok(());
    }
    let path_env = app.path();
    let st = tailscale::status(&path_env);
    if tailscale::published_url(&st, cfg.tailscale_https_port, cfg.relay_port, &path_env)?.is_some() {
        return Ok(());
    }
    let cli = st.cli_path.as_deref().ok_or("Tailscale não instalada")?;
    tailscale::enable_serve(Path::new(cli), cfg.tailscale_https_port, cfg.relay_port, &path_env)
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
    clip_hub: String,
    clip_peer: String,
    clip_hubs: Vec<String>,
    has_gemini_key: bool,
    writing: config::WritingServer,
    has_writing_api_key: bool,
    writing_key_agents: Vec<String>,
    local_model_path: String,
    node_path: String,
    relay_dir: String,
    auto_start_relay: bool,
    menu_bar_only: bool,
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
        clip_hub: c.clip_hub.clone(),
        clip_peer: c.clip_peer.clone(),
        clip_hubs: c.clip_hubs.keys().cloned().collect(),
        has_gemini_key: !c.gemini_api_key.is_empty(),
        writing: c.writing.clone(),
        has_writing_api_key: !c.writing_api_key.is_empty(),
        writing_key_agents: c.writing_keys.keys().cloned().collect(),
        local_model_path: c.local_model_path.clone(),
        node_path: c.node_path.clone(),
        relay_dir: c.relay_dir.clone(),
        auto_start_relay: c.auto_start_relay,
        menu_bar_only: c.menu_bar_only,
    }
}

async fn blocking<T: Send + 'static>(f: impl FnOnce() -> T + Send + 'static) -> Res<T> {
    tauri::async_runtime::spawn_blocking(f).await.map_err(|e| e.to_string())
}

#[tauri::command]
async fn overview(handle: AppHandle) -> Res<Overview> {
    blocking(move || {
        let app = handle.state::<App>();
        let mut cfg = app.cfg();
        if let Ok(w) = config::WritingServer::read(&app.cfg_dir) { cfg.writing = w; }
        let mut state = app.relay.lock().unwrap().state.clone();
        if cfg!(target_os = "linux") && cfg.linux_user_service { state.running = app.running(); }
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
    native_relay: bool,
    node: detect::Check,
    codex: detect::Check,
    claude: detect::Check,
    ffmpeg: detect::Check,
    local_model: detect::Check,
}

#[tauri::command]
fn reveal_writing_file(handle: AppHandle) -> Res<()> {
    let app = handle.state::<App>();
    #[cfg(target_os = "macos")]
    let cmd = std::process::Command::new("/usr/bin/open")
        .arg("-R").arg(app.cfg_dir.join("writing.json")).spawn();
    #[cfg(target_os = "linux")]
    let cmd = std::process::Command::new("xdg-open").arg(&app.cfg_dir).spawn();
    #[cfg(target_os = "windows")]
    let cmd = std::process::Command::new("explorer.exe").arg(&app.cfg_dir).spawn();
    cmd.map(|mut child| { std::thread::spawn(move || { let _ = child.wait(); }); })
        .map_err(|_| "Não foi possível abrir a pasta de configuração.".into())
}

#[tauri::command]
async fn writing_models(handle: AppHandle, agent: String) -> Res<serde_json::Value> {
    if !agent.bytes().all(|c| c.is_ascii_lowercase() || c == b'-') { return Err("Agente inválido".into()); }
    blocking(move || {
        let api = handle.state::<App>().api();
        let reply = api.request("GET", &format!("/v1/rewrite/models?agent={agent}"), true)?;
        let data: serde_json::Value = serde_json::from_str(&reply.body).map_err(|_| "Resposta de catálogo inválida")?;
        if reply.status != 200 { return Err(data["message"].as_str().unwrap_or("Catálogo indisponível").into()); }
        Ok(data)
    }).await?
}

#[tauri::command]
async fn checks(handle: AppHandle) -> Res<Checks> {
    blocking(move || {
        let app = handle.state::<App>();
        let cfg = app.cfg();
        let p = app.path();
        let native_relay = relay::resolve_relay_dir(&cfg.relay_dir, app.resource_dir.as_deref())
            .as_deref().and_then(relay::native_binary).is_some();
        Checks {
            native_relay,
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
    blocking(move || stop_relay(&handle)).await?
}

#[tauri::command]
async fn relay_restart(handle: AppHandle) -> Res<()> {
    blocking(move || {
        stop_relay(&handle)?;
        start_relay(&handle)
    })
    .await?
}

#[tauri::command]
async fn logs(handle: AppHandle) -> Res<Vec<String>> {
    blocking(move || {
        let state = handle.state::<App>();
        if cfg!(target_os = "linux") && state.cfg().linux_user_service {
            if let Some(out) = detect::run("journalctl", &["--user", "-u", "voice-relay.service", "-n", "100", "--no-pager", "-o", "cat"], &state.path(), Duration::from_secs(4)) {
                return out.stdout.lines().map(|l| secrets::mask_secrets(l, &[])).collect();
            }
        }
        let lines = state.relay.lock().unwrap().logs.iter().cloned().collect();
        lines
    }).await
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct SettingsInput {
    clip_peer: Option<String>,
    device_name: Option<String>,
    relay_port: Option<u16>,
    tailscale_enabled: Option<bool>,
    tailscale_https_port: Option<u16>,
    lan_enabled: Option<bool>,
    lan_port: Option<u16>,
    custom_urls: Option<Vec<String>>,
    /// `Some("")` apaga a chave.
    gemini_api_key: Option<String>,
    writing: Option<config::WritingServer>,
    writing_api_key: Option<String>,
    writing_key_agent: Option<String>,
    local_model_path: Option<String>,
    node_path: Option<String>,
    relay_dir: Option<String>,
    auto_start_relay: Option<bool>,
    menu_bar_only: Option<bool>,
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
        let route_guard = app.serve_lock.lock().unwrap();
        let old = app.cfg();
        let mut c = old.clone();
        let mut warnings = Vec::new();
        if let Some(peer) = input.clip_peer {
            if !peer.is_empty() && !c.clip_hubs.contains_key(&peer) { return Err("Configure a chave desse servidor primeiro.".into()); }
            c.clip_peer = peer;
        }
        if let Some(v) = input.device_name {
            let v = v.trim().chars().filter(|ch| !ch.is_control()).take(64).collect::<String>();
            if !v.is_empty() {
                c.device_name = v;
            }
        }
        for (dst, src, label) in [
            (&mut c.relay_port, input.relay_port, "porta local do Dita"),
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
            return Err("A porta da rede local precisa ser diferente da porta local do Dita.".into());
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
        if let Some(writing) = input.writing {
            for (label, base) in [("Ollama", &writing.ollama_url), ("API", &writing.api_base)] {
                if base.is_empty() { continue; }
                let url = tauri::Url::parse(base).map_err(|_| format!("Endereço inválido para {label}"))?;
                if !matches!(url.scheme(), "http" | "https") || url.host_str().is_none()
                    || !url.username().is_empty() || url.password().is_some() || url.query().is_some() || url.fragment().is_some() {
                    return Err(format!("Use uma URL HTTP ou HTTPS para {label}, com a chave no campo próprio."));
                }
            }
            let agents = ["ollama","api","codex-acp","claude-acp","opencode","openrouter","openai","anthropic","claude","codex"];
            if !agents.contains(&writing.default_agent.as_str()) || writing.models.iter().any(|(a, m)| !agents.contains(&a.as_str()) || m.len() > 256 || m.chars().any(char::is_control)) {
                return Err("Agente ou modelo inválido".into());
            }
            writing.save(&app.cfg_dir).map_err(|e| e.to_string())?;
            c.writing = writing;
        }
        if let Some(key) = input.writing_api_key {
            let agent = input.writing_key_agent.as_deref().unwrap_or("api");
            if agent == "api" {
                c.writing_api_key = key.trim().into();
                c.writing_api_key_base = config::WritingServer::read(&app.cfg_dir).unwrap_or_else(|_| c.writing.clone()).api_base;
                if !c.writing_api_key.is_empty() && c.writing_api_key_base.is_empty() { return Err("Salve a URL da API antes da chave.".into()); }
            } else if ["openrouter","openai","anthropic"].contains(&agent) {
                if key.trim().is_empty() { c.writing_keys.remove(agent); } else { c.writing_keys.insert(agent.into(), key.trim().into()); }
            } else { return Err("Provedor desconhecido.".into()); }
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
        if let Some(v) = input.menu_bar_only {
            c.menu_bar_only = v;
        }
        c.save(&app.cfg_dir).map_err(|e| format!("não consegui salvar: {e}"))?;
        *app.config.lock().unwrap() = c.clone();
        if old.menu_bar_only != c.menu_bar_only {
            if let Err(e) = apply_menu_bar_only(&handle, c.menu_bar_only) {
                warnings.push(e);
            }
        }

        // Tailscale: liga/desliga o serve
        let path_env = app.path();
        let ts_changed = old.tailscale_enabled != c.tailscale_enabled || old.tailscale_https_port != c.tailscale_https_port || old.relay_port != c.relay_port;
        if old.tailscale_enabled && ts_changed {
            let st = tailscale::status(&path_env);
            match tailscale::published_url(&st, old.tailscale_https_port, old.relay_port, &path_env) {
                Ok(Some(_)) => {
                    if let Some(cli) = st.cli_path {
                        if let Err(e) = tailscale::disable_serve(Path::new(&cli), old.tailscale_https_port, &path_env) {
                            warnings.push(e);
                        }
                    }
                }
                Ok(None) => {}
                Err(e) => warnings.push(e),
            }
        }
        if c.tailscale_enabled && ts_changed {
            if let Err(e) = apply_tailscale(&app, &c) { warnings.push(e); }
        }
        drop(route_guard);
        let needs_restart = old.clip_peer != c.clip_peer || old.relay_port != c.relay_port
            || old.lan_enabled != c.lan_enabled
            || old.lan_port != c.lan_port
            || old.device_name != c.device_name
            || old.gemini_api_key != c.gemini_api_key
            || old.writing_keys != c.writing_keys || old.writing_api_key_base != c.writing_api_key_base || old.writing_api_key != c.writing_api_key
            || old.local_model_path != c.local_model_path
            || old.node_path != c.node_path
            || old.relay_dir != c.relay_dir;
        let mut restarted = false;
        if needs_restart && app.running() {
            stop_relay(&handle)?;
            start_relay(&handle)?;
            restarted = true;
        }
        if old.relay_port != c.relay_port {
            clip_nudge(&handle);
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

fn dita_tailscale_url(cfg: &Config, ts: &tailscale::TsStatus, path: &str) -> Res<Option<String>> {
    if !cfg.tailscale_enabled { return Ok(None); }
    let url = tailscale::published_url(ts, cfg.tailscale_https_port, cfg.relay_port, path)?;
    url.map(Some).ok_or_else(|| "A rota HTTPS do Dita ainda não está publicada neste computador.".into())
}

fn current_urls(app: &App, cfg: &Config, ts_url: Option<&str>) -> (Vec<pairing::PairUrl>, Option<String>, Vec<std::net::IpAddr>) {
    let ips = if cfg.lan_enabled { net::lan_ips() } else { vec![] };
    let fp = if cfg.lan_enabled { cert_for(app, cfg).ok().map(|c| c.fingerprint) } else { None };
    (pairing::collect_urls(ts_url, &ips, cfg.lan_enabled.then_some(cfg.lan_port), &cfg.custom_urls), fp, ips)
}

#[tauri::command]
async fn network(handle: AppHandle) -> Res<NetworkView> {
    blocking(move || {
        let app = handle.state::<App>();
        let cfg = app.cfg();
        let p = app.path();
        let ts = tailscale::status(&p);
        let route = dita_tailscale_url(&cfg, &ts, &p);
        let ts_url = route.as_ref().ok().and_then(|url| url.as_deref());
        let (urls, fp, ips) = current_urls(&app, &cfg, ts_url);
        NetworkView {
            tailscale_url: ts_url.map(str::to_owned),
            tailscale: ts,
            serve_error: route.err(),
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
    /// Nome do nó remoto quando outro computador é o servidor do celular.
    server: Option<String>,
}

#[tauri::command]
async fn pairing_qr(handle: AppHandle, renew: bool) -> Res<PairView> {
    blocking(move || {
        let app = handle.state::<App>();
        let cfg = app.cfg();
        if let Some(node) = remote_server(&app, &cfg)? {
            return remote_pair_view(&app, &cfg, &node, renew);
        }
        if !app.running() {
            return Err("Ligue o Dita (em Início) para gerar o QR de pareamento.".into());
        }
        if app.pair_remote.lock().unwrap().take().is_some() {
            // o segredo anterior era de outro computador
            *app.pair.lock().unwrap() = None;
        }
        let path = app.path();
        let ts = if cfg.tailscale_enabled { tailscale::status(&path) } else { Default::default() };
        let route = dita_tailscale_url(&cfg, &ts, &path);
        let (urls, fp, _) = current_urls(&app, &cfg, route.as_ref().ok().and_then(|url| url.as_deref()));
        if urls.is_empty() {
            route?;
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
        Ok(PairView { svg: pairing::qr_svg(&uri)?, uri, urls, fingerprint: fp, expires_at: secret.expires_at, name: cfg.device_name, server: None })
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

/// Pedidos de pareamento de quem atende o celular: o nó remoto (só enquanto o QR dele vale, no
/// máximo um SSH a cada 3 s) ou o Dita daqui. A janela e o vigia da bandeja usam este mesmo caminho.
fn pending_requests(app: &App) -> Res<Vec<relay_api::PendingRequest>> {
    let remote_host = app.pair_remote.lock().unwrap().clone();
    if let Some(host) = remote_host {
        let valid = app.pair.lock().unwrap().as_ref().is_some_and(|s| !expired(&s.expires_at));
        if !valid {
            return Ok(vec![]);
        }
        let fresh = || {
            let cache = app.remote_requests.lock().unwrap();
            cache.0.is_some_and(|t| t.elapsed() < Duration::from_secs(3)).then(|| cache.1.clone())
        };
        if let Some(list) = fresh() {
            return Ok(list);
        }
        let _one = app.remote_fetch.lock().unwrap();
        if let Some(list) = fresh() {
            return Ok(list);
        }
        let cfg = app.cfg();
        let node = find_node(app, &host)?;
        let target = target_for(app, &cfg, &node)?;
        let list = remote::pair_requests(&target, &remote::ProcRunner { path_env: app.path() })?;
        *app.remote_requests.lock().unwrap() = (Some(Instant::now()), list.clone());
        return Ok(list);
    }
    if !app.running() {
        return Ok(vec![]);
    }
    app.api().pending()
}

#[tauri::command]
async fn pair_requests(handle: AppHandle) -> Res<Vec<relay_api::PendingRequest>> {
    blocking(move || pending_requests(&handle.state::<App>())).await?
}

#[tauri::command]
async fn pair_decide(handle: AppHandle, request_id: String, approve: bool) -> Res<()> {
    blocking(move || {
        let app = handle.state::<App>();
        let remote_host = app.pair_remote.lock().unwrap().clone();
        if let Some(host) = remote_host {
            let cfg = app.cfg();
            let node = find_node(&app, &host)?;
            let target = target_for(&app, &cfg, &node)?;
            remote::pair_decide(&target, &remote::ProcRunner { path_env: app.path() }, &request_id, approve)?;
            *app.remote_requests.lock().unwrap() = (None, vec![]);
        } else {
            app.api().decide(&request_id, approve)?;
        }
        if approve {
            // segredo usado: o próximo QR é outro
            *app.pair.lock().unwrap() = None;
            *app.pair_remote.lock().unwrap() = None;
        }
        Ok(())
    })
    .await?
}

/// O computador que atende o celular quando não é este: o nó e como entrar nele.
fn server_target(app: &App, cfg: &Config) -> Res<Option<(fleet::Node, remote::Target)>> {
    let Some(node) = remote_server(app, cfg)? else { return Ok(None) };
    if !node.online {
        return Err(format!("{} (o computador que atende o celular) está desligado agora. Ligue-o ou volte para este computador em Aparelhos.", node.name));
    }
    let target = target_for(app, cfg, &node)?;
    Ok(Some((node, target)))
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct DevicesView {
    /// Nome do computador cuja lista é esta, quando não é este.
    server: Option<String>,
    devices: Vec<relay_api::Device>,
}

/// Celulares pareados em quem atende o celular (este computador ou o servidor escolhido em Aparelhos).
#[tauri::command]
async fn devices(handle: AppHandle) -> Res<DevicesView> {
    blocking(move || {
        let app = handle.state::<App>();
        let cfg = app.cfg();
        if let Some((node, target)) = server_target(&app, &cfg)? {
            let list = remote::devices(&target, &remote::ProcRunner { path_env: app.path() })?;
            return Ok(DevicesView { server: Some(node.name), devices: list });
        }
        if !app.running() {
            return Err("Ligue o Dita (em Início) para ver os celulares.".into());
        }
        Ok(DevicesView { server: None, devices: app.api().devices()? })
    })
    .await?
}

#[tauri::command]
async fn revoke_device(handle: AppHandle, id: String) -> Res<()> {
    blocking(move || {
        let app = handle.state::<App>();
        let cfg = app.cfg();
        if let Some((_, target)) = server_target(&app, &cfg)? {
            return remote::revoke(&target, &remote::ProcRunner { path_env: app.path() }, &id);
        }
        app.api().revoke(&id)
    })
    .await?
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
            stop_relay(&handle)?;
            start_relay(&handle)?;
        }
        clip_nudge(&handle);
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
            stop_relay(&handle)?;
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

/// Perfil do teclado de quem atende o celular. Remoto: pelo SSH (com cache curto), com `server` = nome
/// do computador. Local: do Dita quando está ligado; senão, o arquivo salvo (só leitura).
#[tauri::command]
async fn profile_get(handle: AppHandle) -> Res<serde_json::Value> {
    blocking(move || {
        let app = handle.state::<App>();
        let cfg = app.cfg();
        if let Some((node, target)) = server_target(&app, &cfg)? {
            let cached = app.remote_profile.lock().unwrap().clone();
            let mut v = match cached {
                Some((host, at, v)) if host == node.dns_name && at.elapsed() < REMOTE_PROFILE_TTL => v,
                _ => {
                    let v = remote::profile_get(&target, &remote::ProcRunner { path_env: app.path() })?;
                    *app.remote_profile.lock().unwrap() = Some((node.dns_name.clone(), Instant::now(), v.clone()));
                    v
                }
            };
            if let Some(o) = v.as_object_mut() {
                o.insert("server".into(), serde_json::Value::String(node.name));
            }
            return Ok(v);
        }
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
    /// Computador onde ficou salvo, quando não é este.
    server: Option<String>,
}

#[tauri::command]
async fn profile_put(handle: AppHandle, base_version: i64, profile: serde_json::Value) -> Res<ProfileSave> {
    blocking(move || {
        let app = handle.state::<App>();
        let cfg = app.cfg();
        if let Some((node, target)) = server_target(&app, &cfg)? {
            let body = relay_api::profile_body(base_version, &profile);
            let (saved, state) = remote::profile_put(&target, &remote::ProcRunner { path_env: app.path() }, &body)?;
            *app.remote_profile.lock().unwrap() = Some((node.dns_name.clone(), Instant::now(), state.clone()));
            return Ok(ProfileSave { saved, state, server: Some(node.name) });
        }
        if !app.running() {
            return Err("Ligue o Dita (em Início) para salvar: é ele que leva as mudanças para o celular.".into());
        }
        let (saved, state) = app.api().profile_put(base_version, &profile)?;
        Ok(ProfileSave { saved, state, server: None })
    })
    .await?
}

/// Fonte do catálogo das teclas (os mesmos arquivos e SHA-256 do Android), baixada uma vez e guardada.
/// Vai como bytes crus para a prévia carregar com FontFace.
#[tauri::command]
async fn key_font(handle: AppHandle, id: String) -> Res<tauri::ipc::Response> {
    blocking(move || {
        let app = handle.state::<App>();
        let bytes = fonts::load(&app.cfg_dir.join("fonts"), &id, &fonts::HttpFetch::new())?;
        Ok(tauri::ipc::Response::new(bytes))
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

// ---------- aparelhos da tailnet ----------

fn local_user() -> String {
    std::env::var("USER").or_else(|_| std::env::var("USERNAME")).unwrap_or_default().trim().to_string()
}

fn read_fleet(app: &App) -> Res<fleet::Fleet> {
    let p = app.path();
    let cli = detect::find_tailscale(&p).ok_or("A Tailscale não está instalada neste computador.")?;
    let o = detect::run(&cli, &["status", "--json"], &p, Duration::from_secs(8)).ok_or("a Tailscale não respondeu")?;
    if o.stdout.trim().is_empty() {
        return Err("A Tailscale não está rodando. Conecte na aba Tailscale.".into());
    }
    let f = fleet::parse_fleet(&o.stdout)?;
    *app.fleet.lock().unwrap() = Some(f.clone());
    Ok(f)
}

fn find_node(app: &App, dns: &str) -> Res<fleet::Node> {
    let cached = app.fleet.lock().unwrap().clone();
    let f = match cached {
        Some(f) if f.nodes.iter().any(|n| n.dns_name == dns) => f,
        _ => read_fleet(app)?,
    };
    f.nodes.into_iter().find(|n| n.dns_name == dns).ok_or_else(|| format!("{dns} não está mais na tailnet"))
}

fn prefs_of(cfg: &Config, dns: &str) -> config::NodePrefs {
    cfg.fleet.nodes.get(dns).cloned().unwrap_or_default()
}

fn node_https_port(cfg: &Config, dns: &str) -> u16 {
    match prefs_of(cfg, dns).https_port {
        0 => remote::DEFAULT_HTTPS_PORT,
        p => p,
    }
}

fn target_for(app: &App, cfg: &Config, node: &fleet::Node) -> Res<remote::Target> {
    let platform = remote::platform_for(&node.os).ok_or_else(|| format!("{} ({}) não roda o Dita Server.", node.name, node.os_label))?;
    if node.dns_name.is_empty() {
        return Err("Esse aparelho não tem nome MagicDNS. Ligue o MagicDNS na tailnet.".into());
    }
    let prefs = prefs_of(cfg, &node.dns_name);
    let user = if prefs.user.trim().is_empty() { local_user() } else { prefs.user.trim().to_string() };
    let p = app.path();
    let ts_cli = detect::find_tailscale(&p);
    let transport = match prefs.transport.as_str() {
        "ssh" => remote::Transport::Ssh,
        "tailscale" => remote::Transport::TailscaleSsh,
        _ if node.tailscale_ssh && ts_cli.is_some() => remote::Transport::TailscaleSsh,
        _ => remote::Transport::Ssh,
    };
    let program = match transport {
        remote::Transport::TailscaleSsh => ts_cli.ok_or("A CLI da Tailscale não está neste computador.")?.display().to_string(),
        remote::Transport::Ssh => detect::which("ssh", &p).ok_or("Não achei o ssh neste computador.")?.display().to_string(),
    };
    remote::Target::new(&node.dns_name, &user, platform, transport, &program)
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct NodeView {
    #[serde(flatten)]
    node: fleet::Node,
    dita: fleet::Classified,
    /// URL HTTPS onde o Dita respondeu agora.
    url: Option<String>,
    other_service: bool,
    user: String,
    transport: String,
    /// Transporte que vai ser usado (auto resolvido).
    effective_transport: Option<remote::Transport>,
    https_port: u16,
    relay_port: u16,
    inspect: Option<remote::Inspect>,
    is_server: bool,
    platform: Option<remote::Platform>,
}

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
struct FleetView {
    tailnet: Option<String>,
    nodes: Vec<NodeView>,
    /// Versão do relay que este app instala.
    latest: Option<String>,
    server_node: String,
    android_url: String,
    local_user: String,
}

#[tauri::command]
async fn fleet_list(handle: AppHandle) -> Res<FleetView> {
    blocking(move || {
        let app = handle.state::<App>();
        let cfg = app.cfg();
        let f = read_fleet(&app)?;
        let latest = relay::resolve_relay_dir(&cfg.relay_dir, app.resource_dir.as_deref()).as_deref().and_then(relay::relay_version);
        let prober = fleet::HttpsProber::new(Duration::from_millis(2500));
        let local_ts_port = cfg.tailscale_https_port;
        let ports = |n: &fleet::Node| {
            let mut v = vec![node_https_port(&cfg, &n.dns_name), remote::DEFAULT_HTTPS_PORT, local_ts_port];
            v.dedup();
            let mut seen = Vec::new();
            v.retain(|p| if seen.contains(p) { false } else { seen.push(*p); true });
            v
        };
        let probes = fleet::probe_all(&f.nodes, &ports, &prober);
        let server = cfg.fleet.server_node.clone();
        let p = app.path();
        let mut paired = app.api().devices().unwrap_or_default();
        if let Some(peer) = f.nodes.iter().find(|n| !n.is_self && n.online && n.dns_name == server && !server.is_empty()) {
            if let Ok(target) = target_for(&app, &cfg, peer) {
                if let Ok(remote_devices) = remote::devices(&target, &remote::ProcRunner { path_env: p.clone() }) {
                    paired.extend(remote_devices);
                }
            }
        }
        let ts_cli = detect::find_tailscale(&p).is_some();
        let nodes = f
            .nodes
            .into_iter()
            .map(|n| {
                let prefs = prefs_of(&cfg, &n.dns_name);
                let probe = probes.get(&n.id);
                let dita = fleet::classify(&n, probe, prefs.inspect.as_ref(), latest.as_deref(), &paired);
                let platform = remote::platform_for(&n.os);
                let effective = platform.filter(|_| !n.is_self).map(|_| match prefs.transport.as_str() {
                    "ssh" => remote::Transport::Ssh,
                    "tailscale" => remote::Transport::TailscaleSsh,
                    _ if n.tailscale_ssh && ts_cli => remote::Transport::TailscaleSsh,
                    _ => remote::Transport::Ssh,
                });
                let url = if n.is_self {
                    cfg.tailscale_enabled.then(|| fleet::https_url(&n.dns_name, cfg.tailscale_https_port)).filter(|_| !n.dns_name.is_empty())
                } else {
                    probe.and_then(|p| p.url.clone())
                };
                NodeView {
                    is_server: if n.is_self { server.is_empty() || server == n.dns_name } else { !server.is_empty() && server == n.dns_name },
                    other_service: probe.is_some_and(|p| p.other_service),
                    user: prefs.user.clone(),
                    transport: if prefs.transport.is_empty() { "auto".into() } else { prefs.transport.clone() },
                    effective_transport: effective,
                    https_port: node_https_port(&cfg, &n.dns_name),
                    relay_port: if prefs.relay_port == 0 { remote::DEFAULT_RELAY_PORT } else { prefs.relay_port },
                    inspect: prefs.inspect.clone(),
                    platform,
                    url,
                    dita,
                    node: n,
                }
            })
            .collect();
        Ok(FleetView { tailnet: f.tailnet, nodes, latest, server_node: server, android_url: cfg.fleet.android_url.clone(), local_user: local_user() })
    })
    .await?
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct NodePrefsInput {
    dns: String,
    user: Option<String>,
    transport: Option<String>,
    https_port: Option<u16>,
    relay_port: Option<u16>,
}

#[tauri::command]
async fn fleet_prefs(handle: AppHandle, input: NodePrefsInput) -> Res<()> {
    blocking(move || {
        let app = handle.state::<App>();
        remote::validate_host(&input.dns)?;
        let mut c = app.cfg();
        let e = c.fleet.nodes.entry(input.dns.clone()).or_default();
        if let Some(u) = input.user {
            let u = u.trim().to_string();
            if !u.is_empty() {
                remote::validate_user(&u)?;
            }
            e.user = u;
        }
        if let Some(t) = input.transport {
            if !["auto", "tailscale", "ssh"].contains(&t.as_str()) {
                return Err("transporte inválido".into());
            }
            e.transport = if t == "auto" { String::new() } else { t };
        }
        for (dst, v) in [(&mut e.https_port, input.https_port), (&mut e.relay_port, input.relay_port)] {
            if let Some(p) = v {
                if p != 0 && p < 1024 {
                    return Err("use uma porta entre 1024 e 65535".into());
                }
                *dst = p;
            }
        }
        c.save(&app.cfg_dir).map_err(|e| e.to_string())?;
        *app.config.lock().unwrap() = c;
        Ok(())
    })
    .await?
}

#[tauri::command]
async fn fleet_settings(handle: AppHandle, android_url: String) -> Res<()> {
    blocking(move || {
        let app = handle.state::<App>();
        let url = android_url.trim();
        let url = if url.is_empty() { String::new() } else { pairing::normalize_custom_url(url)? };
        let mut c = app.cfg();
        c.fleet.android_url = url;
        c.save(&app.cfg_dir).map_err(|e| e.to_string())?;
        *app.config.lock().unwrap() = c;
        Ok(())
    })
    .await?
}

/// Volta o servidor do celular para este computador (não roda nada remoto).
#[tauri::command]
async fn fleet_use_local(handle: AppHandle) -> Res<()> {
    blocking(move || {
        let app = handle.state::<App>();
        let mut c = app.cfg();
        c.fleet.server_node = String::new();
        c.save(&app.cfg_dir).map_err(|e| e.to_string())?;
        *app.config.lock().unwrap() = c;
        *app.pair.lock().unwrap() = None;
        *app.pair_remote.lock().unwrap() = None;
        *app.remote_profile.lock().unwrap() = None;
        clip_nudge(&handle);
        Ok(())
    })
    .await?
}

#[tauri::command]
fn fleet_android_qr(url: String) -> Res<String> {
    let url = pairing::normalize_custom_url(&url)?;
    pairing::qr_svg(&url)
}

#[tauri::command]
async fn fleet_plan(handle: AppHandle, dns: String, action: remote::Action) -> Res<remote::Plan> {
    blocking(move || {
        let app = handle.state::<App>();
        let cfg = app.cfg();
        let node = find_node(&app, &dns)?;
        if node.is_self {
            return Err("Este computador é gerenciado nas outras abas do app.".into());
        }
        if !node.online && !matches!(action, remote::Action::Inspect) {
            return Err(format!("{} está offline.", node.name));
        }
        let target = target_for(&app, &cfg, &node)?;
        let prefs = prefs_of(&cfg, &dns);
        let bundle = if matches!(action, remote::Action::Install { .. } | remote::Action::Update) {
            let dir = relay::resolve_relay_dir(&cfg.relay_dir, app.resource_dir.as_deref()).ok_or("Não achei o serviço do Dita deste app (src/server.ts).")?;
            let version = relay::relay_version(&dir).unwrap_or_else(|| "0.0.0".into());
            Some(remote::build_bundle(&dir, &app.scratch().join("bundles"), &version)?)
        } else {
            None
        };
        let id = secrets::generate_token()[..24].to_string();
        let server_name: String = node.name.chars().filter(|c| c.is_ascii_alphanumeric() || " ._()-".contains(*c)).take(60).collect();
        let ctx = remote::PlanCtx {
            node_id: &node.id,
            node_name: &node.name,
            target: &target,
            relay_port: if prefs.relay_port == 0 { remote::DEFAULT_RELAY_PORT } else { prefs.relay_port },
            https_port: node_https_port(&cfg, &dns),
            server_name: &server_name,
            bundle: bundle.as_ref(),
            inspect: prefs.inspect.as_ref(),
        };
        let plan = remote::build_plan(&action, &ctx, &id)?;
        let mut plans = app.plans.lock().unwrap();
        plans.retain(|_, e| e.created.elapsed() < PLAN_TTL);
        plans.insert(id, PlanEntry { plan: plan.clone(), target, bundle, created: Instant::now() });
        Ok(plan)
    })
    .await?
}

/// Tira o plano da lista (só roda uma vez) e recusa o que passou de 10 minutos: o estado do outro
/// computador pode ter mudado desde que o plano foi mostrado.
fn take_plan(plans: &Mutex<HashMap<String, PlanEntry>>, id: &str) -> Res<PlanEntry> {
    let entry = plans.lock().unwrap().remove(id).ok_or("Esse plano expirou. Abra de novo.")?;
    if entry.created.elapsed() >= PLAN_TTL {
        return Err("Esse plano expirou (passou de 10 minutos). Abra de novo para ver o estado atual.".into());
    }
    Ok(entry)
}

/// Roda um plano já mostrado e confirmado (pelo id; só uma vez). O progresso vai pelo canal.
#[tauri::command]
async fn fleet_run(handle: AppHandle, plan_id: String, on_event: Channel<remote::Event>) -> Res<remote::Outcome> {
    blocking(move || {
        let app = handle.state::<App>();
        let entry = take_plan(&app.plans, &plan_id)?;
        let bundle = entry.bundle.as_ref().map(remote::bundle_bytes).transpose()?;
        let script = remote::script_text(entry.target.platform);
        let runner = remote::ProcRunner { path_env: app.path() };
        let out = remote::execute(&entry.plan, &entry.target, &runner, &remote::Inputs { script: &script, bundle: bundle.as_deref() }, &mut |e| {
            let _ = on_event.send(e);
        });
        if let Some(b) = &entry.bundle {
            let _ = std::fs::remove_file(&b.path);
        }
        // guarda o que se aprendeu sobre o nó
        let mut c = app.cfg();
        let dns = entry.plan.host.clone();
        let prefs = c.fleet.nodes.entry(dns.clone()).or_default();
        if let Some(i) = &out.inspect {
            prefs.inspect = Some(i.clone());
        }
        if out.ok {
            let r = out.result.clone().unwrap_or_default();
            let ins = prefs.inspect.get_or_insert_with(Default::default);
            match &entry.plan.action {
                remote::Action::Install { .. } | remote::Action::Update => {
                    if let Some(v) = r.get("version").and_then(|v| v.as_str()) {
                        ins.version = v.into();
                    }
                    if let Some(l) = r.get("layout").and_then(|v| v.as_str()) {
                        ins.layout = l.into();
                    }
                    ins.healthy = true;
                }
                remote::Action::Uninstall => {
                    prefs.inspect = Some(remote::Inspect { layout: "none".into(), checked_at: remote::now_secs(), ..Default::default() });
                    if c.fleet.server_node == dns {
                        c.fleet.server_node = String::new();
                    }
                }
                remote::Action::UseAsServer => {
                    c.fleet.server_node = dns.clone();
                    *app.pair.lock().unwrap() = None;
                    *app.pair_remote.lock().unwrap() = None;
                    *app.remote_profile.lock().unwrap() = None;
                }
                remote::Action::Linger => {
                    if let Some(l) = r.get("linger").and_then(|v| v.as_str()) {
                        ins.linger = l.into();
                    }
                }
                _ => {}
            }
        }
        let server_changed = c.fleet.server_node != app.cfg().fleet.server_node;
        c.save(&app.cfg_dir).map_err(|e| e.to_string())?;
        *app.config.lock().unwrap() = c;
        if server_changed {
            clip_nudge(&handle);
        }
        Ok(out)
    })
    .await?
}

/// O nó remoto escolhido como servidor do celular, se houver.
fn remote_server(app: &App, cfg: &Config) -> Res<Option<fleet::Node>> {
    if cfg.fleet.server_node.is_empty() {
        return Ok(None);
    }
    let n = find_node(app, &cfg.fleet.server_node)?;
    Ok((!n.is_self).then_some(n))
}

fn remote_pair_view(app: &App, cfg: &Config, node: &fleet::Node, renew: bool) -> Res<PairView> {
    if !node.online {
        return Err(format!("{} (o servidor do celular) está offline. Ligue-o ou volte o servidor para este computador na aba Aparelhos.", node.name));
    }
    let target = target_for(app, cfg, node)?;
    let runner = remote::ProcRunner { path_env: app.path() };
    let secret = {
        let same = app.pair_remote.lock().unwrap().as_deref() == Some(node.dns_name.as_str());
        let cur = app.pair.lock().unwrap().clone();
        match cur {
            Some(s) if same && !renew && !expired(&s.expires_at) => s,
            _ => {
                let s = remote::pair_secret(&target, &runner)?;
                *app.pair.lock().unwrap() = Some(s.clone());
                *app.pair_remote.lock().unwrap() = Some(node.dns_name.clone());
                *app.remote_requests.lock().unwrap() = (None, vec![]);
                s
            }
        }
    };
    let urls = vec![pairing::PairUrl { kind: "tailscale", url: fleet::https_url(&node.dns_name, node_https_port(cfg, &node.dns_name)) }];
    let uri = pairing::build_uri(&node.name, &secret.secret, &urls, None);
    Ok(PairView { svg: pairing::qr_svg(&uri)?, uri, urls, fingerprint: None, expires_at: secret.expires_at, name: node.name.clone(), server: Some(node.name.clone()) })
}

// ---------- área de transferência compartilhada ----------

/// O lado do app que a área de transferência usa: para onde falar, token, avisos.
struct ClipHost(AppHandle);

fn clip_nudge(handle: &AppHandle) {
    handle.state::<App>().clip.restart(Arc::new(ClipHost(handle.clone())));
}

impl clipsync::Host for ClipHost {
    fn endpoint(&self) -> Res<clipsync::Endpoint> {
        let app = self.0.state::<App>();
        let cfg = app.cfg();
        if !cfg.clip_hub.is_empty() {
            let base = cfg.clip_hub;
            let token = cfg.clip_hubs.get(&base).ok_or("Escolha um servidor da área de transferência.")?.clone();
            return Ok(clipsync::Endpoint { server: Some(base.clone()), key: base.clone(), base, token });
        }
        let Some(node) = remote_server(&app, &cfg)? else {
            if !app.running() {
                return Err("O Dita está desligado neste computador. Ligue-o em Início.".into());
            }
            return Ok(clipsync::Endpoint {
                base: format!("http://127.0.0.1:{}", cfg.relay_port),
                token: cfg.token.clone(),
                server: None,
                key: format!("local:{}", cfg.relay_port),
            });
        };
        let dns = node.dns_name.clone();
        let base = fleet::https_url(&dns, node_https_port(&cfg, &dns));
        let ep = |token: String| clipsync::Endpoint { base: base.clone(), token, server: Some(node.name.clone()), key: format!("remote:{base}") };
        if let Some(t) = cfg.clip_tokens.get(&dns) {
            return Ok(ep(t.clone()));
        }
        if !node.online {
            return Err(format!("{} (o computador que atende o celular) está desligado agora.", node.name));
        }
        let _one = app.clip_pair_busy.lock().unwrap();
        // outra rodada pode ter pareado enquanto esperava
        if let Some(t) = app.cfg().clip_tokens.get(&dns) {
            return Ok(ep(t.clone()));
        }
        if let Some((n, at, msg)) = app.clip_pair_fail.lock().unwrap().as_ref() {
            if *n == dns && at.elapsed() < Duration::from_secs(300) {
                return Err(msg.clone());
            }
        }
        // Uma vez por nó: pareamento v2 com os dois lados daqui (segredo e aprovação por SSH, claim por HTTPS).
        // O computador aparece na lista de aparelhos de lá com o nome dele e pode ser desconectado.
        let target = target_for(&app, &cfg, &node)?;
        let runner = remote::ProcRunner { path_env: app.path() };
        let res = clipsync::pair_over_https(
            &base,
            &cfg.device_name,
            || {
                let s = remote::pair_secret(&target, &runner)?;
                // o segredo novo invalida o QR daquele nó que estivesse na tela
                if app.pair_remote.lock().unwrap().as_deref() == Some(dns.as_str()) {
                    *app.pair.lock().unwrap() = None;
                    *app.pair_remote.lock().unwrap() = None;
                }
                Ok(s.secret)
            },
            |id| remote::pair_decide(&target, &runner, id, true),
        );
        match res {
            Ok(token) => {
                let mut c = app.config.lock().unwrap();
                c.clip_tokens.insert(dns.clone(), token.clone());
                c.save(&app.cfg_dir).map_err(|e| format!("não consegui salvar: {e}"))?;
                drop(c);
                *app.clip_pair_fail.lock().unwrap() = None;
                Ok(ep(token))
            }
            Err(e) => {
                let msg = format!("Não consegui ligar este computador ao {}: {e}", node.name);
                *app.clip_pair_fail.lock().unwrap() = Some((dns, Instant::now(), msg.clone()));
                Err(msg)
            }
        }
    }

    fn token_rejected(&self, ep: &clipsync::Endpoint) {
        if ep.server.is_none() {
            return;
        }
        let app = self.0.state::<App>();
        let mut c = app.config.lock().unwrap();
        let before = c.clip_tokens.len();
        c.clip_tokens.retain(|_, t| *t != ep.token);
        if c.clip_tokens.len() != before {
            let _ = c.save(&app.cfg_dir);
        }
    }

    fn origin(&self) -> String { self.0.state::<App>().cfg().clip_origin }

    fn device_name(&self) -> String {
        self.0.state::<App>().cfg().device_name
    }

    fn changed(&self, status: &clipsync::Status) {
        let _ = self.0.emit("clip-state", status);
    }

    fn received(&self, device: &str) {
        let _ = self.0.state::<App>().clip_toast.send(clipsync::received_notice(device));
    }

    fn sent(&self) {
        let _ = self.0.state::<App>().clip_toast.send("Enviado à área compartilhada".into());
    }
}

#[tauri::command]
async fn clip_select_hub(handle: AppHandle, url: String, token: Option<String>) -> Res<()> {
    blocking(move || {
        let app = handle.state::<App>();
        let mut stored = app.config.lock().unwrap();
        let mut cfg = stored.clone();
        let base = url.trim().trim_end_matches('/');
        if !base.is_empty() {
            let parsed = tauri::Url::parse(base).map_err(|_| "Endereço inválido")?;
            if parsed.scheme() != "https" || parsed.host_str().is_none() || !parsed.username().is_empty()
                || parsed.password().is_some() || parsed.query().is_some() || parsed.fragment().is_some() {
                return Err("Use o endereço HTTPS do Dita.".into());
            }
            if let Some(key) = token {
                let key = key.trim();
                if key.is_empty() || key.contains(['\r','\n']) { return Err("Informe a chave deste servidor.".into()); }
                cfg.clip_hubs.insert(base.into(), key.into());
            } else if !cfg.clip_hubs.contains_key(base) { return Err("Servidor ainda não configurado.".into()); }
        }
        cfg.clip_hub = base.into();
        cfg.save(&app.cfg_dir).map_err(|e| e.to_string())?;
        *stored = cfg;
        drop(stored);
        clip_nudge(&handle);
        Ok(())
    }).await?
}

#[tauri::command]
fn clip_test_notice(state: tauri::State<'_, App>) -> Res<()> {
    state.clip_toast.send("Este é o aviso de transferência".into()).map_err(|_| "Aviso indisponível".into())
}

#[tauri::command]
fn clip_status(state: tauri::State<'_, App>) -> clipsync::Status {
    state.clip.status()
}

/// Liga/desliga a área de transferência compartilhada (fica salvo).
#[tauri::command]
async fn clip_set(handle: AppHandle, enabled: bool) -> Res<clipsync::Status> {
    blocking(move || {
        let app = handle.state::<App>();
        {
            let mut c = app.config.lock().unwrap();
            c.clip_sync = enabled;
            c.save(&app.cfg_dir).map_err(|e| format!("não consegui salvar: {e}"))?;
        }
        let host = ClipHost(handle.clone());
        if enabled {
            // desligar e ligar de novo também libera a espera depois de uma falha
            *app.clip_pair_fail.lock().unwrap() = None;
            app.clip.start(Arc::new(host));
        } else {
            app.clip.stop(&host);
        }
        Ok(app.clip.status())
    })
    .await?
}

// ---------- janela, bandeja e vigia de pedidos ----------

/// No macOS, esconde o ícone do Dock e deixa o Dita só na barra de menu (Accessory); desligar volta
/// ao normal (Regular). Nos outros sistemas não muda nada: lá a janela e a bandeja já bastam.
fn apply_menu_bar_only(handle: &AppHandle, on: bool) -> Res<()> {
    #[cfg(target_os = "macos")]
    {
        let policy = if on { tauri::ActivationPolicy::Accessory } else { tauri::ActivationPolicy::Regular };
        handle.set_activation_policy(policy).map_err(|e| format!("não consegui mudar o ícone do Dock: {e}"))?;
    }
    #[cfg(not(target_os = "macos"))]
    let _ = (handle, on);
    Ok(())
}

fn show_main(handle: &AppHandle) {
    if let Some(w) = handle.get_webview_window("main") {
        let _ = w.show();
        let _ = w.unminimize();
        let _ = w.set_focus();
    }
}

/// Textos da bandeja: (situação, botão, dica do ícone).
pub fn tray_texts(running: bool) -> (&'static str, &'static str, &'static str) {
    if running {
        ("Dita: pronto para o celular", "Desligar o Dita", "Dita: pronto para o celular")
    } else {
        ("Dita: desligado", "Ligar o Dita", "Dita: desligado")
    }
}

/// A cada segundo: pedidos de pareamento novos (daqui ou do computador que atende o celular) trazem a
/// janela para frente; atualiza a bandeja.
fn spawn_watcher(handle: AppHandle, tray_status: MenuItem<tauri::Wry>, tray_toggle: MenuItem<tauri::Wry>) {
    std::thread::spawn(move || {
        let mut last_running: Option<bool> = None;
        loop {
            std::thread::sleep(Duration::from_secs(1));
            let app = handle.state::<App>();
            let running = app.running();
            if last_running != Some(running) {
                let was = last_running.replace(running);
                let (status, toggle, tip) = tray_texts(running);
                let _ = tray_status.set_text(status);
                let _ = tray_toggle.set_text(toggle);
                if let Some(t) = handle.tray_by_id("main") {
                    let _ = t.set_tooltip(Some(tip));
                }
                let _ = handle.emit("relay-state", running);
                // o Dita daqui ligou/desligou: a área de transferência reconecta já (sem esperar o intervalo)
                if was.is_some() && app.cfg().fleet.server_node.is_empty() {
                    clip_nudge(&handle);
                }
            }
            let Ok(list) = pending_requests(&app) else { continue };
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
    let (status_text, toggle_text, _) = tray_texts(false);
    let status = MenuItem::with_id(app, "status", status_text, false, None::<&str>)?;
    let open = MenuItem::with_id(app, "open", "Abrir o Dita", true, None::<&str>)?;
    let toggle = MenuItem::with_id(app, "toggle", toggle_text, true, None::<&str>)?;
    let quit = MenuItem::with_id(app, "quit", "Sair", true, None::<&str>)?;
    let sep = PredefinedMenuItem::separator(app)?;
    let menu = Menu::with_items(app, &[&status, &sep, &open, &toggle, &quit])?;
    let mut builder = TrayIconBuilder::with_id("main")
        .tooltip(tray_texts(false).2)
        .menu(&menu)
        .show_menu_on_left_click(true)
        .on_menu_event(|app, event| match event.id.as_ref() {
            "open" => show_main(app),
            "toggle" => {
                let h = app.clone();
                std::thread::spawn(move || {
                    if h.state::<App>().running() {
                        let _ = stop_relay(&h);
                    } else if let Err(e) = start_relay(&h) {
                        let _ = h.emit("relay-log", format!("[dita] {e}"));
                        show_main(&h);
                    }
                });
            }
            "quit" => {
                relay::stop(&app.state::<App>().relay);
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
            // Só na barra de menu (Início › Este computador): aplique antes de qualquer janela aparecer.
            #[cfg(target_os = "macos")]
            if cfg.menu_bar_only {
                app.set_activation_policy(tauri::ActivationPolicy::Accessory);
            }
            let path_env = detect::augmented_path();
            app.manage(App {
                cfg_dir,
                resource_dir: app.path().resource_dir().ok(),
                config: Mutex::new(cfg.clone()),
                relay: Arc::new(Mutex::new(relay::Inner::default())),
                path_env: RwLock::new(path_env),
                pair: Mutex::new(None),
                seen_requests: Mutex::new(Vec::new()),
                serve_lock: Mutex::new(()),
                fleet: Mutex::new(None),
                plans: Mutex::new(HashMap::new()),
                pair_remote: Mutex::new(None),
                remote_requests: Mutex::new((None, vec![])),
                remote_fetch: Mutex::new(()),
                remote_profile: Mutex::new(None),
                clip: clipsync::ClipSync::new(),
                clip_toast: clip_toast::start(app.handle().clone()),
                clip_pair_busy: Mutex::new(()),
                clip_pair_fail: Mutex::new(None),
            });
            let (status, toggle) = setup_tray(app)?;
            let handle = app.handle().clone();
            if cfg.clip_sync {
                handle.state::<App>().clip.start(Arc::new(ClipHost(handle.clone())));
            }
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
                // No login do sistema, a janela pode abrir antes do daemon da VPN.
                for delay in [0, 2, 5, 15, 30, 60] {
                    std::thread::sleep(Duration::from_secs(delay));
                    let _guard = app.serve_lock.lock().unwrap();
                    match apply_tailscale(&app, &app.cfg()) {
                        Ok(()) => break,
                        Err(e) if delay == 60 => relay::push_log(&app.relay, &(Arc::new(|_| {}) as relay::LogSink), &format!("[dita] {e}")),
                        Err(_) => {}
                    }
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
            writing_models,
            reveal_writing_file,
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
            fleet_list,
            fleet_prefs,
            fleet_settings,
            fleet_use_local,
            fleet_android_qr,
            fleet_plan,
            fleet_run,
            key_font,
            clip_select_hub,
            clip_status,
            clip_test_notice,
            clip_set,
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
    fn plano_vencido_nao_roda() {
        let t = remote::Target::new("h.tail0000.ts.net", "p", remote::Platform::Linux, remote::Transport::Ssh, "ssh").unwrap();
        let ctx = remote::PlanCtx { node_id: "n", node_name: "h", target: &t, relay_port: 3140, https_port: 8460, server_name: "h", bundle: None, inspect: None };
        let plan = remote::build_plan(&remote::Action::Restart, &ctx, "p1").unwrap();
        let plans = Mutex::new(HashMap::new());
        let entry = |created| PlanEntry { plan: plan.clone(), target: t.clone(), bundle: None, created };
        plans.lock().unwrap().insert("novo".to_string(), entry(Instant::now()));
        assert!(take_plan(&plans, "novo").is_ok());
        assert!(take_plan(&plans, "novo").is_err(), "só roda uma vez");
        if let Some(old) = Instant::now().checked_sub(PLAN_TTL + Duration::from_secs(1)) {
            plans.lock().unwrap().insert("velho".to_string(), entry(old));
            assert!(take_plan(&plans, "velho").err().unwrap().contains("10 minutos"));
            assert!(plans.lock().unwrap().is_empty(), "e sai da lista");
        }
    }

    #[test]
    fn bandeja_em_linguagem_simples() {
        for running in [true, false] {
            let (a, b, c) = tray_texts(running);
            for s in [a, b, c] {
                assert!(!s.to_lowercase().contains("relay"), "{s}");
            }
        }
        assert_eq!(tray_texts(true).1, "Desligar o Dita");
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
        cfg.writing.enabled = false;
        cfg.writing.ollama_url = "http://modelo.local:11434".into();
        cfg.writing_api_key = "test-secret".into();
        let env = build_env(&cfg, dir.path(), Some(&cert), "127.0.0.1", "/usr/bin", Some(Path::new("/x/ffmpeg")));
        assert_eq!(get(&env, "VOICE_RELAY_TLS_HOST").as_deref(), Some("127.0.0.1"));
        assert_eq!(get(&env, "VOICE_RELAY_TLS_PORT").as_deref(), Some("3141"));
        assert_eq!(get(&env, "VOICE_FFMPEG_BIN").as_deref(), Some("/x/ffmpeg"));
        assert_eq!(get(&env, "GEMINI_API_KEY").as_deref(), Some("k"));
        assert_eq!(get(&env, "DITA_REWRITE_ENABLED").as_deref(), Some("off"));
        assert_eq!(get(&env, "DITA_OLLAMA_URL").as_deref(), Some("http://modelo.local:11434"));
        assert_eq!(get(&env, "DITA_REWRITE_API_KEY").as_deref(), Some("test-secret"));
        assert!(!serde_json::to_string(&view(&cfg)).unwrap().contains("test-secret"));
    }
}
