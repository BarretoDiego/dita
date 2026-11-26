//! Processo do relay: iniciar, parar, logs com segredos mascarados.

use crate::{detect, secrets::mask_secrets};
use serde::Serialize;
use std::collections::VecDeque;
use std::io::{BufRead, BufReader};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant, SystemTime, UNIX_EPOCH};

pub const MAX_LOG_LINES: usize = 2000;

#[derive(Clone, Debug)]
pub enum Runtime {
    Rust(PathBuf),
    Node { path: PathBuf, flag: Option<&'static str> },
}

impl Runtime {
    pub fn resolve(dir: &Path, node_path: &str, path: &str) -> Result<Self, String> {
        if let Some(binary) = native_binary(dir) {
            return Ok(Self::Rust(binary));
        }
        let (check, node) = detect::detect_node(node_path, path);
        let node = node.ok_or_else(|| match check.hint {
            Some(hint) => format!("{}. {hint}", check.detail),
            None => check.detail,
        })?;
        Ok(Self::Node { path: node.path, flag: node.flag })
    }

    pub fn command(&self) -> Command {
        match self {
            Self::Rust(path) => Command::new(path),
            Self::Node { path, flag } => {
                let mut command = Command::new(path);
                if let Some(flag) = flag {
                    command.arg(flag);
                }
                command.arg("src/server.ts");
                command
            }
        }
    }
}

pub fn native_binary(dir: &Path) -> Option<PathBuf> {
    if !cfg!(any(target_os = "macos", target_os = "linux")) {
        return None;
    }
    let path = dir.join("bin/dita-relay");
    path.is_file().then(|| path.canonicalize()).and_then(Result::ok)
}

#[derive(Clone, Debug)]
pub struct LaunchSpec {
    pub runtime: Runtime,
    pub relay_dir: PathBuf,
    pub env: Vec<(String, String)>,
    /// Segredos que nunca podem aparecer no log.
    pub secrets: Vec<String>,
}

#[derive(Serialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase")]
pub struct RelayState {
    pub running: bool,
    pub pid: Option<u32>,
    pub started_at: Option<u64>,
    pub exit_code: Option<i32>,
    pub last_error: Option<String>,
}

#[derive(Default)]
pub struct Inner {
    pub state: RelayState,
    pub logs: VecDeque<String>,
    pub secrets: Vec<String>,
    /// Ponta de escrita do stdin do relay: quando o app morre, o pipe fecha e o relay sai junto.
    pub stdin: Option<std::process::ChildStdin>,
    /// Incrementa a cada start, para o vigia de um processo antigo não mexer no novo.
    pub generation: u64,
}

pub type Shared = Arc<Mutex<Inner>>;

pub type LogSink = Arc<dyn Fn(String) + Send + Sync>;

fn now_secs() -> u64 {
    SystemTime::now().duration_since(UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0)
}

pub fn push_log(shared: &Shared, sink: &LogSink, line: &str) {
    let masked = {
        let mut g = shared.lock().unwrap();
        let known: Vec<&str> = g.secrets.iter().map(String::as_str).collect();
        let m = mask_secrets(line.trim_end(), &known);
        g.logs.push_back(m.clone());
        while g.logs.len() > MAX_LOG_LINES {
            g.logs.pop_front();
        }
        m
    };
    sink(masked);
}

/// Acha a pasta do relay: a configurada, a que vem dentro do app, ou a do repositório (dev).
pub fn resolve_relay_dir(configured: &str, resource_dir: Option<&Path>) -> Option<PathBuf> {
    let ok = |p: &Path| p.join("src").join("server.ts").is_file();
    if !configured.trim().is_empty() {
        let p = PathBuf::from(configured.trim());
        return ok(&p).then_some(p);
    }
    if let Some(r) = resource_dir {
        let p = r.join("relay");
        if ok(&p) {
            return Some(p);
        }
    }
    let dev = Path::new(env!("CARGO_MANIFEST_DIR")).join("..").join("..").join("relay");
    ok(&dev).then(|| dev.canonicalize().unwrap_or(dev))
}

pub fn relay_version(relay_dir: &Path) -> Option<String> {
    let s = std::fs::read_to_string(relay_dir.join("package.json")).ok()?;
    let v: serde_json::Value = serde_json::from_str(&s).ok()?;
    v.get("version")?.as_str().map(String::from)
}

pub fn start(shared: &Shared, spec: LaunchSpec, sink: LogSink) -> Result<(), String> {
    {
        let g = shared.lock().unwrap();
        if g.state.running {
            return Err("o relay já está rodando".into());
        }
    }
    let mut cmd = spec.runtime.command();
    cmd.current_dir(&spec.relay_dir)
        .env_clear()
        .envs(base_env())
        .envs(spec.env.iter().map(|(k, v)| (k.as_str(), v.as_str())))
        .env("VOICE_RELAY_EXIT_WITH_PARENT", "1")
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
    crate::detect::no_window(&mut cmd);
    let mut child = cmd.spawn().map_err(|e| format!("não consegui iniciar o relay: {e}"))?;
    let pid = child.id();
    let generation = {
        let mut g = shared.lock().unwrap();
        g.secrets = spec.secrets.clone();
        g.stdin = child.stdin.take();
        g.generation += 1;
        g.state = RelayState { running: true, pid: Some(pid), started_at: Some(now_secs()), exit_code: None, last_error: None };
        g.generation
    };
    push_log(shared, &sink, &format!("[dita] relay iniciado (pid {pid}) em {}", spec.relay_dir.display()));
    for stream in [child.stdout.take().map(|s| Box::new(s) as Box<dyn std::io::Read + Send>), child.stderr.take().map(|s| Box::new(s) as Box<dyn std::io::Read + Send>)]
        .into_iter()
        .flatten()
    {
        let shared = shared.clone();
        let sink = sink.clone();
        std::thread::spawn(move || {
            for line in BufReader::new(stream).lines().map_while(Result::ok) {
                push_log(&shared, &sink, &line);
            }
        });
    }
    let shared2 = shared.clone();
    std::thread::spawn(move || {
        let status = child.wait();
        let code = status.as_ref().ok().and_then(|s| s.code());
        {
            let mut g = shared2.lock().unwrap();
            if g.generation == generation {
                g.state.running = false;
                g.state.pid = None;
                g.stdin = None;
                g.state.exit_code = code;
                if code.is_some_and(|c| c != 0) {
                    g.state.last_error = Some(format!("o relay parou (código {})", code.unwrap_or(-1)));
                }
            }
        }
        push_log(&shared2, &sink, &format!("[dita] relay parou ({})", code.map(|c| format!("código {c}")).unwrap_or_else(|| "sinal".into())));
    });
    Ok(())
}

/// Variáveis mínimas herdadas (o resto vem do spec). Evita vazar o ambiente inteiro do app.
fn base_env() -> Vec<(String, String)> {
    const KEEP: [&str; 14] = [
        "HOME", "USER", "LOGNAME", "SHELL", "LANG", "LC_ALL", "TMPDIR", "TEMP", "TMP", "USERPROFILE", "APPDATA", "LOCALAPPDATA", "SystemRoot", "XDG_RUNTIME_DIR",
    ];
    std::env::vars().filter(|(k, _)| KEEP.contains(&k.as_str())).collect()
}

/// Para o relay: SIGTERM (desligamento limpo), espera até 5 s, depois força.
pub fn stop(shared: &Shared) {
    let pid = shared.lock().unwrap().state.pid;
    let Some(pid) = pid else { return };
    #[cfg(unix)]
    unsafe {
        libc::kill(pid as i32, libc::SIGTERM);
    }
    #[cfg(windows)]
    {
        let mut c = Command::new("taskkill");
        c.args(["/PID", &pid.to_string(), "/T", "/F"]);
        crate::detect::no_window(&mut c);
        let _ = c.status();
    }
    let t = Instant::now();
    while t.elapsed() < Duration::from_secs(5) {
        if !shared.lock().unwrap().state.running {
            return;
        }
        std::thread::sleep(Duration::from_millis(50));
    }
    #[cfg(unix)]
    unsafe {
        libc::kill(pid as i32, libc::SIGKILL);
    }
    let t = Instant::now();
    while t.elapsed() < Duration::from_secs(2) && shared.lock().unwrap().state.running {
        std::thread::sleep(Duration::from_millis(50));
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn logs_mascarados_e_limitados() {
        let shared: Shared = Arc::new(Mutex::new(Inner { secrets: vec!["segredo-do-relay-123".into()], ..Default::default() }));
        let seen = Arc::new(Mutex::new(Vec::new()));
        let s2 = seen.clone();
        let sink: LogSink = Arc::new(move |l| s2.lock().unwrap().push(l));
        push_log(&shared, &sink, "token segredo-do-relay-123 e Bearer abc\n");
        assert_eq!(seen.lock().unwrap()[0], "token •••• e Bearer ••••");
        for i in 0..(MAX_LOG_LINES + 10) {
            push_log(&shared, &sink, &format!("linha {i}"));
        }
        assert_eq!(shared.lock().unwrap().logs.len(), MAX_LOG_LINES);
    }

    #[test]
    fn acha_relay_do_repositorio() {
        let d = resolve_relay_dir("", None).expect("relay/ do repositório");
        assert!(d.join("src/server.ts").is_file());
        assert!(relay_version(&d).is_some());
        assert!(resolve_relay_dir("/nao/existe", None).is_none());
    }

    #[cfg(any(target_os = "macos", target_os = "linux"))]
    #[test]
    #[ignore = "requer o binário Rust indicado por DITA_RUST_RELAY_BIN"]
    fn relay_rust_responde_e_fecha_com_o_desktop() {
        let release = std::env::var_os("DITA_RUST_RELAY_BIN").expect("binário Rust do relay");
        let fixture = tempfile::tempdir().unwrap();
        std::fs::create_dir(fixture.path().join("bin")).unwrap();
        let installed = fixture.path().join("bin/dita-relay");
        std::fs::copy(release, &installed).unwrap();
        let runtime = Runtime::resolve(fixture.path(), "/node-inexistente", "/bin:/usr/bin").unwrap();
        assert!(matches!(runtime, Runtime::Rust(_)));

        let shared: Shared = Arc::new(Mutex::new(Inner::default()));
        let sink: LogSink = Arc::new(|_| {});
        start(
            &shared,
            LaunchSpec {
                runtime,
                relay_dir: fixture.path().into(),
                env: vec![
                    ("HOME".into(), fixture.path().display().to_string()),
                    ("VOICE_RELAY_TOKEN".into(), "dita-desktop-fixture-token".repeat(2)),
                    ("VOICE_RELAY_PORT".into(), "0".into()),
                    ("VOICE_CLAUDE_KEYCHAIN".into(), "off".into()),
                ],
                secrets: vec![],
            },
            sink,
        )
        .unwrap();
        let deadline = Instant::now() + Duration::from_secs(5);
        let port = loop {
            let found = shared.lock().unwrap().logs.iter().find_map(|line| {
                let message: serde_json::Value = serde_json::from_str(line).ok()?;
                if message.get("msg")?.as_str()? == "voice-relay ouvindo" {
                    message.get("port")?.as_u64()
                } else {
                    None
                }
            });
            if let Some(port) = found {
                break port;
            }
            if Instant::now() >= deadline {
                stop(&shared);
                panic!("relay sem resposta: {:?}", shared.lock().unwrap().logs);
            }
            std::thread::sleep(Duration::from_millis(20));
        };
        let okay = ureq::get(&format!("http://127.0.0.1:{port}/healthz")).call().is_ok();

        // Fechar o último descritor reproduz o encerramento do processo do Desktop.
        shared.lock().unwrap().stdin = None;
        let deadline = Instant::now() + Duration::from_secs(5);
        while shared.lock().unwrap().state.running && Instant::now() < deadline {
            std::thread::sleep(Duration::from_millis(20));
        }
        if shared.lock().unwrap().state.running {
            stop(&shared);
            panic!("relay continuou ativo após o stdin fechar");
        }
        assert!(okay);
        assert_eq!(shared.lock().unwrap().state.exit_code, Some(0));
    }

    #[cfg(unix)]
    #[test]
    fn inicia_e_para_um_processo() {
        // "node" falso: um sh que imprime e espera
        let d = tempfile::tempdir().unwrap();
        std::fs::create_dir_all(d.path().join("src")).unwrap();
        std::fs::write(d.path().join("src/server.ts"), "").unwrap();
        let fake = d.path().join("fake-node");
        std::fs::write(&fake, "#!/bin/sh\necho \"ouvindo com $VOICE_RELAY_TOKEN\"\nexec sleep 30\n").unwrap();
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&fake, std::fs::Permissions::from_mode(0o755)).unwrap();
        let shared: Shared = Arc::new(Mutex::new(Inner::default()));
        let sink: LogSink = Arc::new(|_| {});
        let token = "f".repeat(64);
        start(
            &shared,
            LaunchSpec {
                runtime: Runtime::Node { path: fake, flag: None },
                relay_dir: d.path().to_path_buf(),
                env: vec![("VOICE_RELAY_TOKEN".into(), token.clone()), ("PATH".into(), "/bin:/usr/bin".into())],
                secrets: vec![token.clone()],
            },
            sink.clone(),
        )
        .unwrap();
        assert!(start(&shared, LaunchSpec { runtime: Runtime::Node { path: "x".into(), flag: None }, relay_dir: d.path().into(), env: vec![], secrets: vec![] }, sink).is_err());
        let t = Instant::now();
        while shared.lock().unwrap().logs.len() < 2 && t.elapsed() < Duration::from_secs(5) {
            std::thread::sleep(Duration::from_millis(20));
        }
        {
            let g = shared.lock().unwrap();
            assert!(g.state.running);
            assert!(g.logs.iter().any(|l| l == "ouvindo com ••••"), "{:?}", g.logs);
            assert!(!g.logs.iter().any(|l| l.contains(&token)));
        }
        stop(&shared);
        assert!(!shared.lock().unwrap().state.running);
    }
}
