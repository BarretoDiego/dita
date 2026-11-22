//! Detecção do ambiente: node, contas de IA (Codex, Claude), ffmpeg, modelo local e o CLI da Tailscale.
//! Só verifica existência e formato; nunca lê nem devolve tokens.

use serde::Serialize;
use std::ffi::OsStr;
use std::io::Read;
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::time::{Duration, Instant};

#[cfg(windows)]
pub const PATH_SEP: char = ';';
#[cfg(not(windows))]
pub const PATH_SEP: char = ':';

/// Esconde a janela de console dos processos filhos no Windows.
pub fn no_window(cmd: &mut Command) -> &mut Command {
    #[cfg(windows)]
    {
        use std::os::windows::process::CommandExt;
        cmd.creation_flags(0x0800_0000); // CREATE_NO_WINDOW
    }
    cmd
}

pub struct RunOutput {
    pub ok: bool,
    pub code: Option<i32>,
    pub stdout: String,
    pub stderr: String,
}

/// Roda um comando com PATH próprio e tempo limite. `None` se não deu para iniciar ou estourou o tempo.
pub fn run(program: impl AsRef<OsStr>, args: &[&str], path_env: &str, timeout: Duration) -> Option<RunOutput> {
    let mut cmd = Command::new(program);
    cmd.args(args).env("PATH", path_env).stdin(Stdio::null()).stdout(Stdio::piped()).stderr(Stdio::piped());
    no_window(&mut cmd);
    let mut child = cmd.spawn().ok()?;
    let mut out = child.stdout.take()?;
    let mut err = child.stderr.take()?;
    let t_out = std::thread::spawn(move || {
        let mut s = Vec::new();
        let _ = out.read_to_end(&mut s);
        s
    });
    let t_err = std::thread::spawn(move || {
        let mut s = Vec::new();
        let _ = err.read_to_end(&mut s);
        s
    });
    let start = Instant::now();
    let status = loop {
        match child.try_wait() {
            Ok(Some(s)) => break s,
            Ok(None) if start.elapsed() < timeout => std::thread::sleep(Duration::from_millis(30)),
            _ => {
                let _ = child.kill();
                let _ = child.wait();
                return None;
            }
        }
    };
    Some(RunOutput {
        ok: status.success(),
        code: status.code(),
        stdout: String::from_utf8_lossy(&t_out.join().unwrap_or_default()).into_owned(),
        stderr: String::from_utf8_lossy(&t_err.join().unwrap_or_default()).into_owned(),
    })
}

pub fn home_dir() -> PathBuf {
    std::env::var_os(if cfg!(windows) { "USERPROFILE" } else { "HOME" })
        .map(PathBuf::from)
        .unwrap_or_else(|| PathBuf::from("."))
}

/// Pastas onde instaladores comuns colocam node/codex/claude/ffmpeg/tailscale.
pub fn extra_path_dirs(os: &str, home: &Path) -> Vec<PathBuf> {
    let h = |p: &str| home.join(p);
    match os {
        "windows" => {
            let mut v = Vec::new();
            for var in ["ProgramFiles", "ProgramFiles(x86)"] {
                if let Some(pf) = std::env::var_os(var) {
                    let pf = PathBuf::from(pf);
                    v.push(pf.join("nodejs"));
                    v.push(pf.join("Tailscale"));
                }
            }
            if let Some(appdata) = std::env::var_os("APPDATA") {
                v.push(PathBuf::from(appdata).join("npm"));
            }
            v.push(h(".local\\bin"));
            v.push(h("scoop\\shims"));
            v
        }
        _ => {
            let mut v: Vec<PathBuf> = [
                ".local/bin",
                ".npm-global/bin",
                ".local/share/npm-global/bin",
                ".volta/bin",
                ".local/share/mise/shims",
                ".asdf/shims",
                ".bun/bin",
                ".claude/local",
            ]
            .iter()
            .map(|p| h(p))
            .collect();
            v.extend(
                ["/opt/homebrew/bin", "/usr/local/bin", "/usr/bin", "/bin", "/usr/sbin", "/sbin", "/snap/bin"]
                    .iter()
                    .map(PathBuf::from),
            );
            v
        }
    }
}

/// PATH para os processos filhos. Apps de janela no macOS não herdam o PATH do terminal,
/// então junta o PATH do shell de login do usuário e as pastas comuns.
pub fn augmented_path() -> String {
    let os = std::env::consts::OS;
    let mut parts: Vec<String> = Vec::new();
    let mut add = |p: &str| {
        for piece in p.split(PATH_SEP) {
            let piece = piece.trim();
            if !piece.is_empty() && !parts.iter().any(|x| x == piece) {
                parts.push(piece.to_string());
            }
        }
    };
    if os != "windows" {
        if let Some(shell) = std::env::var_os("SHELL") {
            let marker = "__DITA_PATH__";
            let script = format!("printf '{marker}%s{marker}' \"$PATH\"");
            if let Some(o) = run(&shell, &["-l", "-c", &script], &std::env::var("PATH").unwrap_or_default(), Duration::from_secs(4)) {
                if let Some(p) = o.stdout.split(marker).nth(1) {
                    add(p);
                }
            }
        }
    }
    add(&std::env::var("PATH").unwrap_or_default());
    for d in extra_path_dirs(os, &home_dir()) {
        add(&d.to_string_lossy());
    }
    parts.join(&PATH_SEP.to_string())
}

/// Procura um executável no PATH dado (com .exe/.cmd no Windows).
pub fn which(name: &str, path_env: &str) -> Option<PathBuf> {
    let exts: &[&str] = if cfg!(windows) { &[".exe", ".cmd", ".bat", ""] } else { &[""] };
    for dir in path_env.split(PATH_SEP).filter(|d| !d.is_empty()) {
        for ext in exts {
            let p = Path::new(dir).join(format!("{name}{ext}"));
            if is_executable(&p) {
                return Some(p);
            }
        }
    }
    None
}

fn is_executable(p: &Path) -> bool {
    match std::fs::metadata(p) {
        Ok(m) if m.is_file() => {
            #[cfg(unix)]
            {
                use std::os::unix::fs::PermissionsExt;
                m.permissions().mode() & 0o111 != 0
            }
            #[cfg(not(unix))]
            true
        }
        _ => false,
    }
}

// ---------- Node ----------

pub fn parse_node_version(s: &str) -> Option<(u32, u32, u32)> {
    let v = s.trim().trim_start_matches('v');
    let mut it = v.split(['.', '-']).map(|p| p.parse::<u32>().ok());
    Some((it.next()??, it.next()??, it.next().flatten().unwrap_or(0)))
}

/// Como rodar TypeScript direto: `Ok(None)` = nativo (≥ 23.6 ou ≥ 22.18),
/// `Ok(Some(flag))` = precisa do flag (22.6 a 22.17, 23.0 a 23.5), `Err` = node velho demais.
pub fn strip_types_flag(v: (u32, u32, u32)) -> Result<Option<&'static str>, String> {
    let (major, minor, _) = v;
    let native = major > 23 || (major == 23 && minor >= 6) || (major == 22 && minor >= 18);
    let flagged = (major == 22 && minor >= 6) || major == 23;
    if native {
        Ok(None)
    } else if flagged {
        Ok(Some("--experimental-strip-types"))
    } else {
        Err(format!("Node {major}.{minor} é antigo demais: o Dita precisa do Node 22.6 ou mais novo (recomendado 22.18+)."))
    }
}

pub fn node_install_hint(os: &str) -> &'static str {
    match os {
        "macos" => "Instale o Node.js LTS: `brew install node` ou baixe em https://nodejs.org",
        "windows" => "Instale o Node.js LTS: `winget install OpenJS.NodeJS.LTS` ou baixe em https://nodejs.org",
        _ => "Instale o Node.js LTS (22.18 ou mais novo) pelo gerenciador da distribuição ou em https://nodejs.org",
    }
}

#[derive(Serialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase")]
pub struct Check {
    pub ok: bool,
    /// Algo encontrado, mesmo que não esteja pronto (ex.: CLI instalado sem login).
    pub found: bool,
    pub detail: String,
    pub path: Option<String>,
    pub version: Option<String>,
    pub hint: Option<String>,
}

#[derive(Clone, Debug)]
pub struct NodeInfo {
    pub path: PathBuf,
    pub flag: Option<&'static str>,
    pub version: String,
}

pub fn detect_node(override_path: &str, path_env: &str) -> (Check, Option<NodeInfo>) {
    let os = std::env::consts::OS;
    let path = if !override_path.trim().is_empty() {
        Some(PathBuf::from(override_path.trim()))
    } else {
        which("node", path_env)
    };
    let Some(path) = path else {
        return (
            Check { detail: "Node.js não encontrado".into(), hint: Some(node_install_hint(os).into()), ..Default::default() },
            None,
        );
    };
    let out = run(&path, &["--version"], path_env, Duration::from_secs(8));
    let ver_s = out.map(|o| o.stdout.trim().to_string()).unwrap_or_default();
    let Some(v) = parse_node_version(&ver_s) else {
        return (
            Check {
                found: true,
                detail: format!("não consegui rodar {}", path.display()),
                path: Some(path.display().to_string()),
                hint: Some(node_install_hint(os).into()),
                ..Default::default()
            },
            None,
        );
    };
    match strip_types_flag(v) {
        Ok(flag) => (
            Check {
                ok: true,
                found: true,
                detail: format!("Node {ver_s}{}", if flag.is_some() { " (com --experimental-strip-types)" } else { "" }),
                path: Some(path.display().to_string()),
                version: Some(ver_s.clone()),
                hint: None,
            },
            Some(NodeInfo { path, flag, version: ver_s }),
        ),
        Err(e) => (
            Check {
                found: true,
                detail: e,
                path: Some(path.display().to_string()),
                version: Some(ver_s),
                hint: Some(node_install_hint(os).into()),
                ..Default::default()
            },
            None,
        ),
    }
}

// ---------- Codex ----------

pub fn codex_home() -> PathBuf {
    std::env::var_os("CODEX_HOME").map(PathBuf::from).unwrap_or_else(|| home_dir().join(".codex"))
}

/// O auth.json existe, é JSON e tem tokens do login ChatGPT? (não devolve nada do conteúdo)
pub fn codex_auth_state(auth_json: Option<&str>) -> Result<(), &'static str> {
    let Some(s) = auth_json else { return Err("sem ~/.codex/auth.json") };
    let v: serde_json::Value = serde_json::from_str(s).map_err(|_| "auth.json ilegível")?;
    if let Some(mode) = v.get("auth_mode").and_then(|m| m.as_str()) {
        if !["chatgpt", "chatgpt_auth_tokens"].contains(&mode) {
            return Err("Codex logado com chave de API, não com a conta ChatGPT");
        }
    }
    let has = v
        .get("tokens")
        .and_then(|t| t.get("access_token"))
        .and_then(|a| a.as_str())
        .is_some_and(|a| !a.is_empty());
    if has {
        Ok(())
    } else {
        Err("Codex sem login ChatGPT")
    }
}

pub fn detect_codex(path_env: &str) -> Check {
    let home = codex_home();
    let raw = std::fs::read_to_string(home.join("auth.json")).ok();
    let cli = which("codex", path_env);
    let state = codex_auth_state(raw.as_deref());
    let hint = (state.is_err()).then(|| {
        if cli.is_some() {
            "Clique em Entrar e faça login com a sua conta ChatGPT (`codex login`).".to_string()
        } else {
            "Instale o Codex CLI (`npm i -g @openai/codex`) e faça login com `codex login`.".to_string()
        }
    });
    Check {
        ok: state.is_ok(),
        found: cli.is_some() || raw.is_some(),
        detail: match state {
            Ok(()) => "ChatGPT conectado (login do Codex)".into(),
            Err(e) => e.into(),
        },
        path: cli.map(|p| p.display().to_string()),
        version: None,
        hint,
    }
}

// ---------- Claude ----------

pub fn claude_dir() -> PathBuf {
    std::env::var_os("CLAUDE_CONFIG_DIR").map(PathBuf::from).unwrap_or_else(|| home_dir().join(".claude"))
}

/// No macOS o Claude Code guarda o login no Keychain. `find-generic-password` sem `-w` só confirma que o item existe.
fn mac_keychain_has_claude(path_env: &str) -> bool {
    cfg!(target_os = "macos")
        && run("/usr/bin/security", &["find-generic-password", "-s", "Claude Code-credentials"], path_env, Duration::from_secs(5))
            .is_some_and(|o| o.ok)
}

pub fn detect_claude(path_env: &str) -> Check {
    let cli = which("claude", path_env);
    let version = cli
        .as_ref()
        .and_then(|p| run(p, &["--version"], path_env, Duration::from_secs(15)))
        .filter(|o| o.ok)
        .map(|o| o.stdout.split_whitespace().next().unwrap_or("").to_string());
    let file = claude_dir().join(".credentials.json");
    let file_ok = std::fs::read_to_string(&file)
        .ok()
        .and_then(|s| serde_json::from_str::<serde_json::Value>(&s).ok())
        .is_some_and(|v| v.get("claudeAiOauth").and_then(|o| o.get("accessToken")).is_some());
    let keychain = !file_ok && mac_keychain_has_claude(path_env);
    let logged = file_ok || keychain;
    Check {
        ok: logged,
        found: cli.is_some() || logged,
        detail: match (logged, cli.is_some()) {
            (true, _) => format!("Claude conectado ({})", if file_ok { "~/.claude/.credentials.json" } else { "Keychain do macOS" }),
            (false, true) => "Claude Code instalado, sem login".into(),
            (false, false) => "Claude Code não encontrado".into(),
        },
        path: cli.as_ref().map(|p| p.display().to_string()),
        version,
        hint: (!logged).then(|| {
            if cli.is_some() {
                "Clique em Entrar e faça login com a sua conta claude.ai (`claude auth login`).".into()
            } else {
                "Instale o Claude Code (https://claude.com/claude-code) e faça login.".into()
            }
        }),
    }
}

// ---------- ffmpeg ----------

pub fn detect_ffmpeg(path_env: &str) -> Check {
    let Some(p) = which("ffmpeg", path_env) else {
        let hint = match std::env::consts::OS {
            "macos" => "`brew install ffmpeg` (só é preciso para figurinhas e áudio fora de WAV)",
            "windows" => "`winget install Gyan.FFmpeg` (só é preciso para figurinhas e áudio fora de WAV)",
            _ => "Instale o ffmpeg pela distribuição (só é preciso para figurinhas e áudio fora de WAV)",
        };
        return Check { detail: "ffmpeg não encontrado (opcional)".into(), hint: Some(hint.into()), ..Default::default() };
    };
    let enc = run(&p, &["-hide_banner", "-encoders"], path_env, Duration::from_secs(10)).map(|o| o.stdout).unwrap_or_default();
    let webp = enc.contains("libwebp");
    Check {
        ok: true,
        found: true,
        detail: if webp { "ffmpeg com WebP (figurinhas ok)".into() } else { "ffmpeg sem libwebp: ditado ok, figurinhas não".into() },
        path: Some(p.display().to_string()),
        version: None,
        hint: (!webp).then(|| "Para figurinhas, use um ffmpeg com libwebp (ex.: builds estáticos de ffmpeg.org).".into()),
    }
}

pub fn detect_local_model(path: &str) -> Check {
    if path.trim().is_empty() {
        return Check { detail: "Modelo local não configurado (opcional)".into(), ..Default::default() };
    }
    let exists = Path::new(path.trim()).is_file();
    Check {
        ok: exists,
        found: exists,
        detail: if exists { "Modelo local encontrado".into() } else { "Arquivo do modelo não existe".into() },
        path: Some(path.trim().into()),
        version: None,
        hint: (!exists).then(|| "Aponte para um .gguf do Qwen3-ASR (o pacote transcribe-cpp precisa estar instalado no serviço do Dita).".into()),
    }
}

// ---------- Tailscale ----------

/// Lugares onde o CLI da Tailscale costuma estar, por sistema (antes de olhar o PATH).
pub fn tailscale_candidates(os: &str) -> Vec<PathBuf> {
    match os {
        "macos" => vec![PathBuf::from("/Applications/Tailscale.app/Contents/MacOS/Tailscale")],
        "windows" => vec![PathBuf::from(r"C:\Program Files\Tailscale\tailscale.exe")],
        _ => vec![],
    }
}

pub fn find_tailscale(path_env: &str) -> Option<PathBuf> {
    tailscale_candidates(std::env::consts::OS)
        .into_iter()
        .find(|p| p.is_file())
        .or_else(|| which("tailscale", path_env))
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn versao_do_node() {
        assert_eq!(parse_node_version("v22.18.0\n"), Some((22, 18, 0)));
        assert_eq!(parse_node_version("v25.9.0"), Some((25, 9, 0)));
        assert_eq!(parse_node_version("v24.0.0-nightly2025"), Some((24, 0, 0)));
        assert_eq!(parse_node_version("lixo"), None);
        assert_eq!(strip_types_flag((22, 18, 0)), Ok(None));
        assert_eq!(strip_types_flag((23, 6, 0)), Ok(None));
        assert_eq!(strip_types_flag((26, 0, 0)), Ok(None));
        assert_eq!(strip_types_flag((22, 6, 0)), Ok(Some("--experimental-strip-types")));
        assert_eq!(strip_types_flag((23, 5, 1)), Ok(Some("--experimental-strip-types")));
        assert!(strip_types_flag((22, 5, 9)).is_err());
        assert!(strip_types_flag((20, 11, 0)).is_err());
    }

    #[test]
    fn caminhos_da_tailscale_por_sistema() {
        assert_eq!(tailscale_candidates("macos"), vec![PathBuf::from("/Applications/Tailscale.app/Contents/MacOS/Tailscale")]);
        assert_eq!(tailscale_candidates("windows"), vec![PathBuf::from(r"C:\Program Files\Tailscale\tailscale.exe")]);
        assert!(tailscale_candidates("linux").is_empty(), "no Linux, só o PATH");
    }

    #[test]
    fn pastas_extras_do_path() {
        let home = Path::new("/home/u");
        let mac = extra_path_dirs("macos", home);
        assert!(mac.contains(&PathBuf::from("/opt/homebrew/bin")));
        assert!(mac.contains(&PathBuf::from("/home/u/.local/bin")));
        assert!(mac.contains(&PathBuf::from("/home/u/.volta/bin")));
    }

    #[cfg(unix)]
    #[test]
    fn which_acha_executavel() {
        use std::os::unix::fs::PermissionsExt;
        let d = tempfile::tempdir().unwrap();
        let bin = d.path().join("tailscale");
        std::fs::write(&bin, "#!/bin/sh\necho 1.2.3\n").unwrap();
        std::fs::set_permissions(&bin, std::fs::Permissions::from_mode(0o644)).unwrap();
        let path_env = format!("/nao/existe:{}", d.path().display());
        assert_eq!(which("tailscale", &path_env), None, "sem permissão de execução não conta");
        std::fs::set_permissions(&bin, std::fs::Permissions::from_mode(0o755)).unwrap();
        assert_eq!(which("tailscale", &path_env), Some(bin.clone()));
        let o = run(&bin, &[], &path_env, Duration::from_secs(5)).unwrap();
        assert!(o.ok);
        assert_eq!(o.stdout.trim(), "1.2.3");
    }

    #[cfg(unix)]
    #[test]
    fn run_respeita_tempo_limite() {
        let t = Instant::now();
        assert!(run("/bin/sleep", &["5"], "/bin:/usr/bin", Duration::from_millis(200)).is_none());
        assert!(t.elapsed() < Duration::from_secs(3));
    }

    #[test]
    fn estado_do_codex_sem_vazar_nada() {
        assert!(codex_auth_state(None).is_err());
        assert!(codex_auth_state(Some("{")).is_err());
        assert_eq!(codex_auth_state(Some(r#"{"auth_mode":"apikey","OPENAI_API_KEY":"x"}"#)), Err("Codex logado com chave de API, não com a conta ChatGPT"));
        assert!(codex_auth_state(Some(r#"{"auth_mode":"chatgpt","tokens":{"access_token":""}}"#)).is_err());
        assert_eq!(codex_auth_state(Some(r#"{"auth_mode":"chatgpt","tokens":{"access_token":"a.b.c"}}"#)), Ok(()));
        assert_eq!(codex_auth_state(Some(r#"{"tokens":{"access_token":"a.b.c"}}"#)), Ok(()));
    }
}
