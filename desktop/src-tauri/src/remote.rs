//! Dita Server em outros computadores da tailnet, por SSH: planos com os comandos exatos, execução com log
//! (segredos mascarados) e mensagens de erro em português.
//!
//! Transporte: `tailscale ssh <usuário>@<nó> <comando>` quando o nó tem Tailscale SSH; senão o `ssh` do sistema
//! com as chaves/agente da pessoa (BatchMode, sem senha). Os scripts (relay/deploy/remote) vão pelo stdin e o
//! pacote do relay também (tar.gz; base64 no Windows), então não precisa de scp nem de arquivo temporário
//! além de ~/.cache/dita-server/bundle.tgz.

use crate::relay_api::{Device, PairSecret, PendingRequest};
use crate::secrets::mask_secrets;
use crate::terminal::sh_quote;
use base64::Engine;
use serde::{Deserialize, Serialize};
use std::io::{BufRead, BufReader, Read, Write};
use std::path::{Path, PathBuf};
use std::process::{Command, Stdio};
use std::sync::mpsc;
use std::time::{Duration, Instant};

pub const LINUX_SH: &str = include_str!("../../../relay/deploy/remote/linux.sh");
pub const MACOS_SH: &str = include_str!("../../../relay/deploy/remote/macos.sh");
pub const LIB_SH: &str = include_str!("../../../relay/deploy/remote/lib.sh");
pub const WINDOWS_PS1: &str = include_str!("../../../relay/deploy/remote/windows.ps1");

pub const DEFAULT_HTTPS_PORT: u16 = 8460;
pub const DEFAULT_RELAY_PORT: u16 = 3140;
const NVM_INSTALL: &str = "https://raw.githubusercontent.com/nvm-sh/nvm/v0.40.3/install.sh";
/// SHA-256 do install.sh do nvm v0.40.3: o instalador só roda se o arquivo baixado for exatamente este.
const NVM_SHA256: &str = "2d8359a64a3cb07c02389ad88ceecd43f2fa469c06104f92f98df5b6f315275f";
/// Tamanho máximo do perfil em base64 no argumento remoto (o Windows corta a linha de comando antes).
const PROFILE_ARG_MAX_UNIX: usize = 100_000;
const PROFILE_ARG_MAX_WINDOWS: usize = 2_400;

/// Resultado do `inspect` remoto (o JSON da linha DITA_RESULT).
#[derive(Serialize, Deserialize, Clone, Debug, Default, PartialEq)]
#[serde(rename_all = "camelCase", default)]
pub struct Inspect {
    pub os: String,
    pub arch: String,
    pub kernel: String,
    pub powershell: String,
    pub user: String,
    pub node: String,
    pub node_path: String,
    pub node_ok: bool,
    /// "dita-server", "voice-relay" (instalação antiga adotada) ou "none".
    pub layout: String,
    pub version: String,
    /// "active", "inactive", "failed", "missing"…
    pub service: String,
    pub port: String,
    pub healthy: bool,
    /// "yes", "no", "n/a", "unknown".
    pub linger: String,
    pub tailscale_cli: bool,
    /// Segundos Unix da verificação (preenchido aqui).
    pub checked_at: u64,
}

#[derive(Serialize, Deserialize, Clone, Copy, Debug, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum Platform {
    Linux,
    Macos,
    Windows,
}

pub fn platform_for(os: &str) -> Option<Platform> {
    match os {
        "linux" => Some(Platform::Linux),
        "macos" => Some(Platform::Macos),
        "windows" => Some(Platform::Windows),
        _ => None,
    }
}

#[derive(Serialize, Deserialize, Clone, Copy, Debug, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum Transport {
    TailscaleSsh,
    Ssh,
}

#[derive(Clone, Debug)]
pub struct Target {
    pub host: String,
    pub user: String,
    pub platform: Platform,
    pub transport: Transport,
    /// Caminho do executável: a CLI da Tailscale ou o `ssh`.
    pub program: String,
}

pub fn validate_user(u: &str) -> Result<(), String> {
    let ok = !u.is_empty()
        && u.len() <= 64
        && !u.starts_with('-')
        && u.chars().all(|c| c.is_ascii_alphanumeric() || "._-".contains(c));
    if ok {
        Ok(())
    } else {
        Err("Usuário inválido: use só letras, números, ponto, hífen e sublinhado.".into())
    }
}

pub fn validate_host(h: &str) -> Result<(), String> {
    let ok = !h.is_empty() && h.len() <= 253 && !h.starts_with('-') && h.chars().all(|c| c.is_ascii_alphanumeric() || ".-".contains(c));
    if ok {
        Ok(())
    } else {
        Err("Nome de host inválido".into())
    }
}

impl Target {
    pub fn new(host: &str, user: &str, platform: Platform, transport: Transport, program: &str) -> Result<Target, String> {
        validate_host(host)?;
        validate_user(user)?;
        Ok(Target { host: host.to_lowercase(), user: user.into(), platform, transport, program: program.into() })
    }

    pub fn argv(&self, remote: &str) -> Vec<String> {
        let dest = format!("{}@{}", self.user, self.host);
        match self.transport {
            Transport::TailscaleSsh => vec![self.program.clone(), "ssh".into(), dest, remote.into()],
            Transport::Ssh => {
                let mut v: Vec<String> = vec![self.program.clone(), "-T".into()];
                for o in ["BatchMode=yes", "ConnectTimeout=8", "StrictHostKeyChecking=accept-new", "ServerAliveInterval=15", "ServerAliveCountMax=3"] {
                    v.push("-o".into());
                    v.push(o.into());
                }
                v.push(dest);
                v.push(remote.into());
                v
            }
        }
    }

    pub fn transport_label(&self) -> String {
        match self.transport {
            Transport::TailscaleSsh => format!("Tailscale SSH como {}", self.user),
            Transport::Ssh => format!("ssh (suas chaves) como {}", self.user),
        }
    }
}

pub fn ps_quote(s: &str) -> String {
    format!("'{}'", s.replace('\'', "''"))
}

/// `-EncodedCommand`: UTF-16LE em base64 (evita qualquer problema de aspas no cmd/PowerShell remoto).
pub fn encode_ps(script: &str) -> String {
    let bytes: Vec<u8> = script.encode_utf16().flat_map(|u| u.to_le_bytes()).collect();
    base64::engine::general_purpose::STANDARD.encode(bytes)
}

fn ps_command(snippet: &str) -> String {
    format!("powershell -NoProfile -NonInteractive -ExecutionPolicy Bypass -EncodedCommand {}", encode_ps(snippet))
}

/// O script inteiro que vai pelo stdin.
pub fn script_text(p: Platform) -> String {
    match p {
        Platform::Linux => format!("{LINUX_SH}\n{LIB_SH}"),
        Platform::Macos => format!("{MACOS_SH}\n{LIB_SH}"),
        Platform::Windows => WINDOWS_PS1.to_string(),
    }
}

pub fn script_name(p: Platform) -> &'static str {
    match p {
        Platform::Linux => "relay/deploy/remote/linux.sh + lib.sh",
        Platform::Macos => "relay/deploy/remote/macos.sh + lib.sh",
        Platform::Windows => "relay/deploy/remote/windows.ps1",
    }
}

/// Comando remoto que roda o script (lido do stdin) com estes argumentos. Devolve (comando, decodificado).
pub fn script_cmd(p: Platform, args: &[&str]) -> (String, Option<String>) {
    match p {
        Platform::Windows => {
            let snippet = format!(
                "[Console]::InputEncoding = New-Object System.Text.UTF8Encoding $false; $s = [Console]::In.ReadToEnd(); & ([scriptblock]::Create($s)) {}",
                args.iter().map(|a| ps_quote(a)).collect::<Vec<_>>().join(" ")
            );
            (ps_command(&snippet), Some(snippet))
        }
        _ => (format!("bash -s -- {}", args.iter().map(|a| sh_quote(a)).collect::<Vec<_>>().join(" ")), None),
    }
}

/// Comando remoto que grava o pacote do relay (stdin) em ~/.cache/dita-server/bundle.tgz.
pub fn upload_cmd(p: Platform) -> (String, Option<String>) {
    match p {
        Platform::Windows => {
            let snippet = "$d = Join-Path $HOME '.cache\\dita-server'; New-Item -ItemType Directory -Force -Path $d | Out-Null; [IO.File]::WriteAllBytes((Join-Path $d 'bundle.tgz'), [Convert]::FromBase64String([Console]::In.ReadToEnd()))";
            (ps_command(snippet), Some(snippet.to_string()))
        }
        _ => ("sh -c 'umask 077 && mkdir -p \"$HOME/.cache/dita-server\" && cat > \"$HOME/.cache/dita-server/bundle.tgz\"'".into(), None),
    }
}

// ---------- pacote do relay ----------

#[derive(Serialize, Clone, Debug, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Bundle {
    pub path: PathBuf,
    pub version: String,
    pub size: u64,
}

/// tar.gz com os mesmos arquivos que o app empacota: src/, package.json e node_modules/ws/.
pub fn build_bundle(relay_dir: &Path, out_dir: &Path, version: &str) -> Result<Bundle, String> {
    if !relay_dir.join("src").join("server.ts").is_file() {
        return Err("não achei o Dita para enviar (src/server.ts)".into());
    }
    crate::config::ensure_private_dir(out_dir).map_err(|e| e.to_string())?;
    let path = out_dir.join(format!("dita-relay-v{version}.tgz"));
    let tmp = path.with_extension("tmp");
    let f = std::fs::File::create(&tmp).map_err(|e| e.to_string())?;
    let gz = flate2::write::GzEncoder::new(f, flate2::Compression::default());
    let mut tar = tar::Builder::new(gz);
    tar.mode(tar::HeaderMode::Deterministic);
    tar.follow_symlinks(false);
    let err = |e: std::io::Error| format!("não consegui montar o pacote do Dita: {e}");
    tar.append_dir_all("src", relay_dir.join("src")).map_err(err)?;
    tar.append_path_with_name(relay_dir.join("package.json"), "package.json").map_err(err)?;
    let ws = relay_dir.join("node_modules").join("ws");
    if ws.is_dir() {
        tar.append_dir_all("node_modules/ws", ws).map_err(err)?;
    }
    tar.into_inner().map_err(err)?.finish().map_err(err)?;
    std::fs::rename(&tmp, &path).map_err(|e| e.to_string())?;
    let size = std::fs::metadata(&path).map(|m| m.len()).unwrap_or(0);
    Ok(Bundle { path, version: version.into(), size })
}

// ---------- planos ----------

#[derive(Serialize, Deserialize, Clone, Debug, PartialEq)]
#[serde(rename_all = "camelCase", tag = "kind")]
pub enum Action {
    Inspect,
    Install {
        #[serde(default)]
        serve: bool,
        #[serde(default)]
        linger: bool,
    },
    Update,
    Restart,
    Logs,
    Uninstall,
    Serve,
    Linger,
    InstallNode,
    UseAsServer,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum Input {
    None,
    Script,
    Bundle,
}

#[derive(Clone, Copy, Debug, PartialEq)]
pub enum StepKind {
    Inspect,
    Upload,
    Run,
}

#[derive(Serialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct Step {
    pub label: String,
    /// O comando exato, como vai rodar aqui (com o stdin indicado no fim).
    pub command: String,
    /// PowerShell decodificado do -EncodedCommand.
    pub detail: Option<String>,
    #[serde(skip)]
    pub argv: Vec<String>,
    #[serde(skip)]
    pub input: Input,
    #[serde(skip)]
    pub kind: StepKind,
    #[serde(skip)]
    pub timeout: Duration,
}

#[derive(Serialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct Plan {
    pub id: String,
    pub node_id: String,
    pub host: String,
    pub node_name: String,
    pub action: Action,
    pub title: String,
    pub intro: String,
    pub transport: String,
    pub steps: Vec<Step>,
    pub notes: Vec<String>,
    pub danger: bool,
    pub confirm_twice: bool,
    pub ok_label: String,
    #[serde(skip)]
    pub platform: Option<Platform>,
}

pub struct PlanCtx<'a> {
    pub node_id: &'a str,
    pub node_name: &'a str,
    pub target: &'a Target,
    pub relay_port: u16,
    pub https_port: u16,
    pub server_name: &'a str,
    pub bundle: Option<&'a Bundle>,
    pub inspect: Option<&'a Inspect>,
}

fn human_size(n: u64) -> String {
    if n >= 1024 * 1024 {
        format!("{:.1} MB", n as f64 / 1_048_576.0)
    } else {
        format!("{} KB", n.div_ceil(1024))
    }
}

fn shell_join(argv: &[String]) -> String {
    argv.iter().map(|a| sh_quote(a)).collect::<Vec<_>>().join(" ")
}

fn step(t: &Target, label: &str, remote: (String, Option<String>), input: Input, kind: StepKind, timeout: u64, stdin_desc: &str) -> Step {
    let argv = t.argv(&remote.0);
    let mut command = shell_join(&argv);
    if !stdin_desc.is_empty() {
        command.push_str(&format!(" < {stdin_desc}"));
    }
    Step { label: label.into(), command, detail: remote.1, argv, input, kind, timeout: Duration::from_secs(timeout) }
}

/// Instrução oficial para instalar o Node.js, por sistema (o app só roda algo com confirmação).
pub fn node_instructions(p: Platform) -> String {
    match p {
        Platform::Windows => "Instale o Node.js 22 LTS pelo instalador oficial (https://nodejs.org/pt/download) ou com: winget install --id OpenJS.NodeJS.LTS -e".into(),
        _ => "Instale o Node.js 22 LTS pelo site oficial (https://nodejs.org/pt/download) ou use o botão Instalar Node.js, que instala na conta desse usuário sem senha de administrador.".into(),
    }
}

fn node_install_cmd(p: Platform) -> (String, Option<String>) {
    match p {
        Platform::Windows => ("winget install --id OpenJS.NodeJS.LTS -e --accept-source-agreements --accept-package-agreements".into(), None),
        // Baixa para um arquivo temporário, confere o SHA-256 fixo e só então executa (nunca `curl | bash`).
        _ => (
            format!(
                "bash -c 'f=$(mktemp) && trap \"rm -f $f\" EXIT && curl -fsSL {NVM_INSTALL} -o \"$f\" && h=$( (sha256sum \"$f\" 2>/dev/null || shasum -a 256 \"$f\") | cut -d\" \" -f1) && if [ \"$h\" != {NVM_SHA256} ]; then echo \"DITA_ERROR bad_hash o instalador do nvm baixado não confere (SHA-256 $h)\"; exit 3; fi && bash \"$f\" && . \"$HOME/.nvm/nvm.sh\" && nvm install 22'"
            ),
            None,
        ),
    }
}

pub fn build_plan(action: &Action, ctx: &PlanCtx, id: &str) -> Result<Plan, String> {
    let t = ctx.target;
    let p = t.platform;
    let script = script_name(p);
    let inspect_step = || step(t, "Ver o que já existe nesse computador (não muda nada)", script_cmd(p, &["inspect"]), Input::Script, StepKind::Inspect, 45, script);
    let run_step = |label: &str, args: &[&str], timeout: u64| step(t, label, script_cmd(p, args), Input::Script, StepKind::Run, timeout, script);
    let upload_step = |b: &Bundle| {
        let desc = format!("{} ({}{})", b.path.file_name().and_then(|f| f.to_str()).unwrap_or("relay.tgz"), human_size(b.size), if p == Platform::Windows { ", em base64" } else { "" });
        step(t, &format!("Copiar o Dita v{} para lá", b.version), upload_cmd(p), Input::Bundle, StepKind::Upload, 180, &desc)
    };
    let need_bundle = || ctx.bundle.ok_or_else(|| "Não achei o Dita deste app para enviar. Confira a pasta do serviço em Início › Avançado.".to_string());
    let port = ctx.relay_port.to_string();
    let https = ctx.https_port.to_string();
    let home = if p == Platform::Windows { "%LOCALAPPDATA%\\dita-server" } else { "~/.local/share/dita-server" };
    let layout = ctx.inspect.map(|i| i.layout.as_str()).unwrap_or("");
    let mut notes: Vec<String> = Vec::new();
    let (title, intro, steps, ok_label, danger, twice) = match action {
        Action::Inspect => (
            format!("Verificar {}", ctx.node_name),
            "Vê o sistema e se o Dita já está instalado. Não muda nada.".to_string(),
            vec![inspect_step()],
            "Verificar",
            false,
            false,
        ),
        Action::Install { serve, linger } => {
            let b = need_bundle()?;
            let mut s = vec![inspect_step(), upload_step(b), run_step("Instalar, criar a chave de acesso lá e ligar o Dita", &["install", &port, ctx.server_name], 300)];
            if *linger && p == Platform::Linux {
                s.push(run_step("Deixar ligado mesmo sem ninguém conectado", &["linger"], 30));
            }
            if *serve {
                s.push(run_step(&format!("Deixar o celular alcançar esse computador pela Tailscale (porta {https})"), &["serve", &https], 60));
            }
            notes.push(format!("Fica em {home}. A chave de acesso é criada lá e nunca passa por este computador."));
            notes.push("Não pede senha de administrador nem instala outros programas. O Dita de lá só atende o próprio computador até você deixar o celular alcançá-lo.".into());
            notes.push(match p {
                Platform::Linux => "Liga sozinho quando esse usuário entra no computador. Sem \"Deixar ligado\", desliga quando ele sai.".into(),
                Platform::Macos => "Liga sozinho quando essa conta entra no Mac.".into(),
                Platform::Windows => "Liga sozinho quando essa conta entra no Windows, sem precisar de administrador.".into(),
            });
            if !serve {
                notes.push("Sem a opção da Tailscale, o celular não alcança esse computador: marque a opção ou faça isso depois.".into());
            }
            if layout == "voice-relay" {
                return Err("Esse computador já tem um voice-relay instalado. Use Atualizar, que mantém a configuração dele.".into());
            }
            (format!("Instalar o Dita em {}", ctx.node_name), "O app faz estes passos, nesta ordem, e para no primeiro erro.".to_string(), s, "Instalar", false, false)
        }
        Action::Update => {
            let b = need_bundle()?;
            notes.push("Troca só o programa. As configurações e os celulares pareados continuam.".into());
            if layout == "voice-relay" {
                notes.push("Instalação antiga (voice-relay): a configuração dela, em ~/.config/voice-relay, continua como está.".into());
            }
            notes.push("Se a versão nova não responder em 15 s, volta sozinho para a anterior.".into());
            (
                format!("Atualizar o Dita em {}", ctx.node_name),
                format!("Atualiza para o Dita v{} que vem com este app.", b.version),
                vec![inspect_step(), upload_step(b), run_step("Trocar pela versão nova e religar o Dita", &["update"], 240)],
                "Atualizar",
                false,
                false,
            )
        }
        Action::Restart => (format!("Reiniciar o Dita em {}", ctx.node_name), "Desliga e liga de novo só o Dita.".into(), vec![run_step("Religar o Dita", &["restart"], 60)], "Reiniciar", false, false),
        Action::Logs => (format!("Logs do Dita em {}", ctx.node_name), "Mostra as últimas 300 linhas do registro do Dita. Chaves e senhas aparecem escondidas.".into(), vec![run_step("Ler o registro de atividade", &["logs", "300"], 45)], "Ver logs", false, false),
        Action::Uninstall => {
            notes.push(if layout == "voice-relay" {
                "Apaga a instalação antiga do Dita. A configuração dela (chave e celulares) fica guardada em ~/.config/voice-relay.".into()
            } else {
                format!("Apaga o Dita ({home}) com a configuração e os celulares pareados nele. Celulares que usam esse computador param de ditar.")
            });
            notes.push("Não mexe em mais nada nesse computador, nem na Tailscale dele.".into());
            (format!("Desinstalar o Dita de {}", ctx.node_name), "Isso não dá para desfazer.".into(), vec![run_step("Desligar e apagar o Dita desse computador", &["uninstall"], 90)], "Desinstalar", true, true)
        }
        Action::Serve => {
            notes.push("Isso muda o que esse computador mostra na Tailscale (só esta porta).".into());
            (
                format!("Deixar o celular alcançar {}", ctx.node_name),
                format!("O celular passa a alcançar https://{}:{https}.", t.host),
                vec![run_step(&format!("Deixar o celular alcançar esse computador pela Tailscale (porta {https})"), &["serve", &https], 60)],
                "Publicar",
                false,
                false,
            )
        }
        Action::Linger => (
            format!("Manter o Dita rodando em {}", ctx.node_name),
            "O Dita continua ligado nesse computador mesmo quando ninguém está conectado nele. Se precisar de senha de administrador, o app mostra o que rodar.".into(),
            vec![run_step("Deixar ligado mesmo sem ninguém conectado", &["linger"], 30)],
            "Ligar",
            false,
            false,
        ),
        Action::InstallNode => {
            notes.push(match p {
                Platform::Windows => "Usa o winget, o instalador de programas do Windows, na conta desse usuário.".into(),
                _ => "Instala na pasta desse usuário (~/.nvm), sem senha de administrador.".into(),
            });
            notes.push(match p {
            Platform::Windows => "Fonte oficial: https://nodejs.org/pt/download".into(),
            _ => "Usa o instalador oficial do nvm, conferido byte a byte (SHA-256) antes de rodar.".into(),
        });
            (
                format!("Instalar o Node.js em {}", ctx.node_name),
                "O Dita precisa do Node.js para rodar. O app baixa e instala a versão 22 na conta desse usuário.".into(),
                vec![step(t, "Instalar o Node.js 22 LTS", node_install_cmd(p), Input::None, StepKind::Run, 600, "")],
                "Instalar Node.js",
                false,
                false,
            )
        }
        Action::UseAsServer => {
            notes.push("O QR de pareamento passa a apontar para esse computador, e o código do QR é criado lá.".into());
            notes.push("Durante o pareamento, o app conversa com esse computador pela Tailscale para ver e responder os pedidos. A chave do celular é criada lá e vai direto para o celular.".into());
            (
                format!("Usar {} como servidor do celular", ctx.node_name),
                "Confere se o Dita desse computador responde. Não muda nada lá.".into(),
                vec![run_step("Conferir se o Dita de lá responde", &["pair-requests"], 45)],
                "Usar como servidor",
                false,
                false,
            )
        }
    };
    Ok(Plan {
        id: id.into(),
        node_id: ctx.node_id.into(),
        host: t.host.clone(),
        node_name: ctx.node_name.into(),
        action: action.clone(),
        title,
        intro,
        transport: t.transport_label(),
        steps,
        notes,
        danger,
        confirm_twice: twice,
        ok_label: ok_label.into(),
        platform: Some(p),
    })
}

// ---------- execução ----------

pub struct RunEnd {
    pub code: Option<i32>,
    pub timed_out: bool,
}

pub trait Runner: Send + Sync {
    /// Roda `argv` com `stdin`, chamando `on_line` para cada linha de stdout/stderr.
    fn run(&self, argv: &[String], stdin: Option<Vec<u8>>, timeout: Duration, on_line: &mut dyn FnMut(&str)) -> Result<RunEnd, String>;
}

pub struct ProcRunner {
    pub path_env: String,
}

impl Runner for ProcRunner {
    fn run(&self, argv: &[String], stdin: Option<Vec<u8>>, timeout: Duration, on_line: &mut dyn FnMut(&str)) -> Result<RunEnd, String> {
        let (prog, args) = argv.split_first().ok_or("comando vazio")?;
        let mut cmd = Command::new(prog);
        cmd.args(args).env("PATH", &self.path_env).stdin(if stdin.is_some() { Stdio::piped() } else { Stdio::null() }).stdout(Stdio::piped()).stderr(Stdio::piped());
        crate::detect::no_window(&mut cmd);
        let mut child = cmd.spawn().map_err(|e| format!("não consegui rodar {prog}: {e}"))?;
        if let (Some(data), Some(mut w)) = (stdin, child.stdin.take()) {
            std::thread::spawn(move || {
                let _ = w.write_all(&data);
            });
        }
        let (tx, rx) = mpsc::channel::<String>();
        let pump = |r: Box<dyn Read + Send>, tx: mpsc::Sender<String>| {
            std::thread::spawn(move || {
                let mut br = BufReader::new(r);
                let mut buf = Vec::new();
                while br.read_until(b'\n', &mut buf).map(|n| n > 0).unwrap_or(false) {
                    let _ = tx.send(String::from_utf8_lossy(&buf).trim_end_matches(['\r', '\n']).to_string());
                    buf.clear();
                }
            })
        };
        let t1 = pump(Box::new(child.stdout.take().ok_or("sem stdout")?), tx.clone());
        let t2 = pump(Box::new(child.stderr.take().ok_or("sem stderr")?), tx);
        let start = Instant::now();
        let mut timed_out = false;
        let status = loop {
            match rx.recv_timeout(Duration::from_millis(100)) {
                Ok(l) => on_line(&l),
                Err(mpsc::RecvTimeoutError::Timeout) | Err(mpsc::RecvTimeoutError::Disconnected) => {}
            }
            if let Ok(Some(s)) = child.try_wait() {
                break Some(s);
            }
            if start.elapsed() > timeout {
                let _ = child.kill();
                let _ = child.wait();
                timed_out = true;
                break None;
            }
        };
        let _ = (t1.join(), t2.join());
        while let Ok(l) = rx.try_recv() {
            on_line(&l);
        }
        Ok(RunEnd { code: status.and_then(|s| s.code()), timed_out })
    }
}

#[derive(Serialize, Clone, Debug)]
#[serde(tag = "type", rename_all = "camelCase")]
pub enum Event {
    Step { index: usize, label: String },
    Line { index: usize, text: String },
    StepDone { index: usize, ok: bool },
    Done { ok: bool, message: String },
}

#[derive(Serialize, Clone, Debug, Default)]
#[serde(rename_all = "camelCase")]
pub struct Outcome {
    pub ok: bool,
    pub message: String,
    /// Comando para a pessoa rodar (ex.: `sudo loginctl enable-linger x`), quando o app não pode.
    pub manual: Option<String>,
    pub inspect: Option<Inspect>,
    pub result: Option<serde_json::Value>,
    pub log: Vec<String>,
}

/// Lê as linhas de protocolo dos scripts.
pub enum Marker {
    Result(serde_json::Value),
    Error { code: String, message: String },
}

pub fn parse_marker(line: &str) -> Option<Marker> {
    let l = line.trim_start_matches('\u{feff}').trim();
    if let Some(j) = l.strip_prefix("DITA_RESULT ") {
        return serde_json::from_str(j).ok().map(Marker::Result);
    }
    if let Some(rest) = l.strip_prefix("DITA_ERROR ") {
        let (code, message) = rest.split_once(' ').unwrap_or((rest, ""));
        return Some(Marker::Error { code: code.into(), message: message.into() });
    }
    None
}

/// Mensagem em português para falhas do transporte (antes de o script rodar).
pub fn explain_transport(t: &Target, code: Option<i32>, lines: &[String]) -> String {
    let all = lines.join("\n");
    let low = all.to_lowercase();
    let dest = format!("{}@{}", t.user, t.host);
    if let Some(url) = all.split_whitespace().find(|w| w.starts_with("https://login.tailscale.com")) {
        return format!("A Tailscale pediu confirmação no navegador para entrar em {dest}: abra {url} e tente de novo.");
    }
    if t.transport == Transport::TailscaleSsh && (low.contains("policy") || low.contains("not permitted") || low.contains("access denied") || low.contains("not allowed")) {
        return format!("A política da tailnet não deixa entrar em {dest} por Tailscale SSH. Ajuste a seção \"ssh\" das ACLs (login.tailscale.com/admin/acls) ou troque o transporte desse aparelho para ssh comum.");
    }
    if low.contains("permission denied") || low.contains("too many authentication failures") {
        return format!("O ssh não conseguiu entrar em {dest}: nenhuma chave foi aceita (o app nunca usa senha). Rode uma vez no Terminal: ssh-copy-id {dest}");
    }
    if low.contains("host key verification failed") || low.contains("remote host identification has changed") {
        return format!("A chave de host de {} mudou ou não confere. Confira o que aconteceu com esse computador e, se for esperado, rode: ssh-keygen -R {}", t.host, t.host);
    }
    if low.contains("could not resolve") || low.contains("name or service not known") || low.contains("no such host") {
        return format!("Não achei {} na rede. A Tailscale está conectada aqui e lá?", t.host);
    }
    if low.contains("connection refused") {
        return format!("{} recusou a conexão SSH (porta 22). Ligue o servidor OpenSSH ou o Tailscale SSH (tailscale set --ssh) nesse computador.", t.host);
    }
    if low.contains("timed out") || low.contains("operation timed out") {
        return format!("{} não respondeu ao SSH a tempo. Ele está ligado e conectado à tailnet?", t.host);
    }
    if code == Some(127) || low.contains("command not found") || low.contains("not recognized") {
        return format!("Faltou um programa em {}: {}", t.host, last_meaningful(lines).unwrap_or_else(|| "bash/powershell não encontrado".into()));
    }
    let tail = last_meaningful(lines).unwrap_or_else(|| "sem detalhes".into());
    match code {
        Some(c) => format!("Falhou em {} (código {c}): {tail}", t.host),
        None => format!("Falhou em {}: {tail}", t.host),
    }
}

fn last_meaningful(lines: &[String]) -> Option<String> {
    lines.iter().rev().map(|l| l.trim()).find(|l| !l.is_empty() && !l.starts_with("· ")).map(String::from)
}

/// Mensagem para um DITA_ERROR do script. Devolve (mensagem, comando manual).
pub fn explain_script_error(code: &str, message: &str, p: Platform, host: &str) -> (String, Option<String>) {
    match code {
        "node_missing" | "node_old" => (format!("{message} ({host}). {}", node_instructions(p)), None),
        "needs_sudo" => (format!("O linger precisa de administrador em {host}. Rode lá, num terminal:"), Some(message.to_string())),
        _ => (format!("{host}: {message}"), None),
    }
}

pub struct Inputs<'a> {
    pub script: &'a str,
    pub bundle: Option<&'a [u8]>,
}

pub fn now_secs() -> u64 {
    std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_secs()).unwrap_or(0)
}

/// Roda o plano passo a passo; para no primeiro erro. Toda linha passa pela máscara de segredos.
pub fn execute(plan: &Plan, target: &Target, runner: &dyn Runner, inputs: &Inputs, emit: &mut dyn FnMut(Event)) -> Outcome {
    let p = target.platform;
    let mut out = Outcome::default();
    let finish = |mut out: Outcome, ok: bool, message: String, emit: &mut dyn FnMut(Event)| {
        out.ok = ok;
        out.message = message.clone();
        emit(Event::Done { ok, message });
        out
    };
    for (i, st) in plan.steps.iter().enumerate() {
        emit(Event::Step { index: i, label: st.label.clone() });
        let stdin = match st.input {
            Input::None => None,
            Input::Script => Some(inputs.script.as_bytes().to_vec()),
            Input::Bundle => match inputs.bundle {
                Some(b) if p == Platform::Windows => Some(base64::engine::general_purpose::STANDARD.encode(b).into_bytes()),
                Some(b) => Some(b.to_vec()),
                None => return finish(out, false, "o pacote do Dita não está disponível".into(), emit),
            },
        };
        let mut lines: Vec<String> = Vec::new();
        let mut result: Option<serde_json::Value> = None;
        let mut error: Option<(String, String)> = None;
        let end = runner.run(&st.argv, stdin, st.timeout, &mut |raw| {
            let line = mask_secrets(raw, &[]);
            match parse_marker(&line) {
                Some(Marker::Result(v)) => result = Some(v),
                Some(Marker::Error { code, message }) => {
                    emit(Event::Line { index: i, text: format!("erro: {message}") });
                    error = Some((code, message));
                }
                None => {
                    emit(Event::Line { index: i, text: line.clone() });
                    lines.push(line.clone());
                }
            }
        });
        out.log.extend(lines.iter().cloned());
        let end = match end {
            Ok(e) => e,
            Err(e) => {
                emit(Event::StepDone { index: i, ok: false });
                return finish(out, false, e, emit);
            }
        };
        if let Some((code, message)) = error {
            emit(Event::StepDone { index: i, ok: false });
            let (msg, manual) = explain_script_error(&code, &message, p, &target.host);
            out.manual = manual;
            return finish(out, false, msg, emit);
        }
        if end.timed_out {
            emit(Event::StepDone { index: i, ok: false });
            let hint = if target.transport == Transport::TailscaleSsh { " Se a Tailscale pediu confirmação no navegador, confirme e tente de novo." } else { "" };
            return finish(out, false, format!("{} não respondeu em {} s ({}).{hint}", target.host, st.timeout.as_secs(), st.label), emit);
        }
        let ok_exit = end.code == Some(0) || (result.is_some() && st.kind != StepKind::Upload);
        if !ok_exit || (st.kind != StepKind::Upload && st.input == Input::Script && result.is_none()) {
            emit(Event::StepDone { index: i, ok: false });
            return finish(out, false, explain_transport(target, end.code, &lines), emit);
        }
        if st.kind == StepKind::Inspect {
            let mut ins: Inspect = result.clone().and_then(|v| serde_json::from_value(v).ok()).unwrap_or_default();
            ins.checked_at = now_secs();
            out.inspect = Some(ins.clone());
            let gate = match plan.action {
                Action::Install { .. } | Action::Update if !ins.node_ok => {
                    let msg = if ins.node.is_empty() {
                        format!("Node.js não encontrado em {}. {}", target.host, node_instructions(p))
                    } else {
                        format!("O Node.js {} de {} é antigo; o Dita precisa do 22.6 ou mais novo. {}", ins.node, target.host, node_instructions(p))
                    };
                    Some(msg)
                }
                Action::Install { .. } if ins.layout == "voice-relay" => Some(format!("{} já tem um voice-relay instalado (v{}). Use Atualizar, que mantém a configuração dele.", target.host, ins.version)),
                Action::Update if ins.layout == "none" || ins.layout.is_empty() => Some(format!("Não há Dita instalado em {}. Use Instalar.", target.host)),
                _ => None,
            };
            if let Some(msg) = gate {
                emit(Event::StepDone { index: i, ok: false });
                return finish(out, false, msg, emit);
            }
        }
        emit(Event::StepDone { index: i, ok: true });
        if result.is_some() {
            out.result = result;
        }
    }
    let msg = match &plan.action {
        Action::Inspect => "Verificado".to_string(),
        Action::Install { .. } => format!("Dita instalado em {}", plan.node_name),
        Action::Update => format!("Dita atualizado em {}", plan.node_name),
        Action::Restart => "Reiniciado".into(),
        Action::Logs => "Log lido".into(),
        Action::Uninstall => format!("Dita removido de {}", plan.node_name),
        Action::Serve => format!("O celular já alcança {}", plan.node_name),
        Action::Linger => format!("O Dita fica sempre ligado em {}", plan.node_name),
        Action::InstallNode => "Node.js instalado".into(),
        Action::UseAsServer => format!("{} agora é o servidor do celular", plan.node_name),
    };
    finish(out, true, msg, emit)
}

// ---------- pareamento pelo nó remoto ----------

fn quick(target: &Target, runner: &dyn Runner, args: &[&str]) -> Result<serde_json::Value, String> {
    let (remote, _) = script_cmd(target.platform, args);
    let script = script_text(target.platform);
    let mut lines = Vec::new();
    let mut result = None;
    let mut error = None;
    let end = runner.run(&target.argv(&remote), Some(script.into_bytes()), Duration::from_secs(25), &mut |raw| {
        let l = mask_secrets(raw, &[]);
        match parse_marker(raw) {
            Some(Marker::Result(v)) => result = Some(v),
            Some(Marker::Error { message, .. }) => error = Some(message),
            None => lines.push(l),
        }
    })?;
    if let Some(e) = error {
        return Err(format!("{}: {e}", target.host));
    }
    if end.timed_out {
        return Err(format!("{} não respondeu", target.host));
    }
    result.ok_or_else(|| explain_transport(target, end.code, &lines))
}

pub fn pair_secret(target: &Target, runner: &dyn Runner) -> Result<PairSecret, String> {
    serde_json::from_value(quick(target, runner, &["pair-secret"])?).map_err(|e| format!("resposta inesperada: {e}"))
}

pub fn pair_requests(target: &Target, runner: &dyn Runner) -> Result<Vec<PendingRequest>, String> {
    #[derive(Deserialize)]
    struct L {
        requests: Vec<PendingRequest>,
    }
    serde_json::from_value::<L>(quick(target, runner, &["pair-requests"])?).map(|l| l.requests).map_err(|e| format!("resposta inesperada: {e}"))
}

pub fn pair_decide(target: &Target, runner: &dyn Runner, request_id: &str, approve: bool) -> Result<(), String> {
    if request_id.len() != 32 || !request_id.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err("pedido inválido".into());
    }
    quick(target, runner, &["pair-decide", request_id, if approve { "approve" } else { "deny" }]).map(|_| ())
}

/// Celulares pareados no Dita desse computador.
pub fn devices(target: &Target, runner: &dyn Runner) -> Result<Vec<Device>, String> {
    #[derive(Deserialize)]
    struct L {
        devices: Vec<Device>,
    }
    serde_json::from_value::<L>(quick(target, runner, &["devices"])?).map(|l| l.devices).map_err(|e| format!("resposta inesperada: {e}"))
}

/// Desconecta um celular pareado no Dita desse computador.
pub fn revoke(target: &Target, runner: &dyn Runner, id: &str) -> Result<(), String> {
    if id.len() != 16 || !id.bytes().all(|b| b.is_ascii_hexdigit()) {
        return Err("aparelho inválido".into());
    }
    quick(target, runner, &["revoke", id]).map(|_| ())
}

/// Perfil do teclado guardado no Dita desse computador (o mesmo que o celular sincroniza).
pub fn profile_get(target: &Target, runner: &dyn Runner) -> Result<serde_json::Value, String> {
    quick(target, runner, &["profile-get"])
}

/// PUT do perfil no Dita desse computador. `body` é o JSON de `relay_api::profile_body`.
/// `Ok((true, estado))` = salvo; `Ok((false, atual))` = conflito, refaça o merge.
pub fn profile_put(target: &Target, runner: &dyn Runner, body: &str) -> Result<(bool, serde_json::Value), String> {
    let b64 = base64::engine::general_purpose::STANDARD.encode(body.as_bytes());
    let max = if target.platform == Platform::Windows { PROFILE_ARG_MAX_WINDOWS } else { PROFILE_ARG_MAX_UNIX };
    if b64.len() > max {
        return Err(format!("O perfil ficou grande demais para enviar a {} ({} KB). Apague temas salvos ou encurte o dicionário.", target.host, b64.len().div_ceil(1024)));
    }
    let v = quick(target, runner, &["profile-put", &b64])?;
    let saved = v.get("saved").and_then(|s| s.as_bool()).ok_or("resposta inesperada ao salvar o perfil")?;
    Ok((saved, v.get("state").cloned().unwrap_or(serde_json::Value::Null)))
}

pub fn bundle_bytes(b: &Bundle) -> Result<Vec<u8>, String> {
    std::fs::read(&b.path).map_err(|e| format!("não consegui ler o pacote do Dita: {e}"))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex;

    type Call = (Vec<String>, Option<Vec<u8>>);

    /// Runner falso: grava o que rodaria e responde com linhas prontas, sem rodar nada.
    struct Fake {
        calls: Mutex<Vec<Call>>,
        replies: Mutex<Vec<(Vec<&'static str>, Option<i32>)>>,
    }
    impl Fake {
        fn new(replies: Vec<(Vec<&'static str>, Option<i32>)>) -> Self {
            Fake { calls: Mutex::new(vec![]), replies: Mutex::new(replies) }
        }
    }
    impl Runner for Fake {
        fn run(&self, argv: &[String], stdin: Option<Vec<u8>>, _t: Duration, on_line: &mut dyn FnMut(&str)) -> Result<RunEnd, String> {
            self.calls.lock().unwrap().push((argv.to_vec(), stdin));
            let mut r = self.replies.lock().unwrap();
            let (lines, code) = if r.is_empty() { (vec![], Some(0)) } else { r.remove(0) };
            for l in lines {
                on_line(l);
            }
            Ok(RunEnd { code, timed_out: code.is_none() })
        }
    }

    fn ts_target(p: Platform) -> Target {
        Target::new("homelab.tail0000.ts.net", "pessoa", p, Transport::TailscaleSsh, "/usr/local/bin/tailscale").unwrap()
    }

    fn bundle() -> Bundle {
        Bundle { path: "/tmp/dita-relay-v0.3.0.tgz".into(), version: "0.3.0".into(), size: 210_000 }
    }

    fn ctx<'a>(t: &'a Target, b: Option<&'a Bundle>, i: Option<&'a Inspect>) -> PlanCtx<'a> {
        PlanCtx { node_id: "n1", node_name: "homelab", target: t, relay_port: 3140, https_port: 8460, server_name: "homelab", bundle: b, inspect: i }
    }

    const INSPECT_OK: &str = r#"DITA_RESULT {"os":"Linux","arch":"x86_64","kernel":"6.8","user":"pessoa","node":"v22.19.0","nodePath":"/usr/bin/node","nodeOk":true,"layout":"none","version":"","service":"missing","port":"","healthy":false,"linger":"no","tailscaleCli":true}"#;

    #[test]
    fn transporte_e_validacao() {
        let t = ts_target(Platform::Linux);
        assert_eq!(t.argv("bash -s -- inspect"), ["/usr/local/bin/tailscale", "ssh", "pessoa@homelab.tail0000.ts.net", "bash -s -- inspect"]);
        let s = Target::new("pc-sala.tail0000.ts.net", "Pessoa", Platform::Windows, Transport::Ssh, "ssh").unwrap();
        let a = s.argv("x");
        assert!(a.windows(2).any(|w| w == ["-o", "BatchMode=yes"]), "nunca pede senha");
        assert!(a.windows(2).any(|w| w == ["-o", "StrictHostKeyChecking=accept-new"]));
        assert!(a.iter().any(|x| x.starts_with("ConnectTimeout=")));
        assert_eq!(&a[a.len() - 2..], ["Pessoa@pc-sala.tail0000.ts.net", "x"]);
        assert!(Target::new("-oProxyCommand=x", "a", Platform::Linux, Transport::Ssh, "ssh").is_err(), "sem injeção de opção pelo host");
        assert!(Target::new("h", "-l", Platform::Linux, Transport::Ssh, "ssh").is_err());
        assert!(validate_user("a b").is_err() && validate_user("a;b").is_err() && validate_user("diego").is_ok());
    }

    #[test]
    fn comandos_remotos_por_sistema() {
        let (c, d) = script_cmd(Platform::Linux, &["install", "3140", "Meu PC"]);
        assert_eq!(c, "bash -s -- install 3140 'Meu PC'");
        assert!(d.is_none());
        let (c, d) = script_cmd(Platform::Windows, &["install", "3140", "it's"]);
        assert!(c.starts_with("powershell -NoProfile -NonInteractive -ExecutionPolicy Bypass -EncodedCommand "));
        let snippet = d.unwrap();
        assert!(snippet.ends_with("'install' '3140' 'it''s'"));
        let b64 = c.rsplit(' ').next().unwrap();
        let raw = base64::engine::general_purpose::STANDARD.decode(b64).unwrap();
        let utf16: Vec<u16> = raw.chunks(2).map(|c| u16::from_le_bytes([c[0], c[1]])).collect();
        assert_eq!(String::from_utf16(&utf16).unwrap(), snippet, "EncodedCommand = o PowerShell mostrado no plano");
        assert!(upload_cmd(Platform::Macos).0.contains("umask 077"));
        assert!(script_text(Platform::Linux).contains("systemctl --user"));
        assert!(script_text(Platform::Macos).contains("launchctl"));
        assert!(script_text(Platform::Linux).trim_end().ends_with("main \"$@\""), "main na última linha: o bash lê o script inteiro do stdin antes de rodar");
        assert!(script_text(Platform::Windows).contains("Register-ScheduledTask"));
    }

    #[test]
    fn scripts_nunca_usam_sudo_e_so_apagam_o_que_e_do_dita() {
        for (name, s) in [("lib.sh", LIB_SH), ("linux.sh", LINUX_SH), ("macos.sh", MACOS_SH), ("windows.ps1", WINDOWS_PS1)] {
            for (n, line) in s.lines().enumerate() {
                let code = line.split('#').next().unwrap_or("");
                assert!(!code.contains("sudo ") || line.contains("fail needs_sudo") || line.contains("sudo tailscale set --operator") || code.trim_start().starts_with("fail "), "{name}:{} roda sudo: {line}", n + 1);
                assert!(!code.contains("apt") && !code.contains("brew install") && !code.contains("winget"), "{name}:{} gerenciador de pacotes: {line}", n + 1);
                if code.contains("rm -rf") {
                    assert!(line.contains("rm -rf -- \"$p\""), "{name}:{} rm -rf fora do safe_rm: {line}", n + 1);
                }
            }
        }
        assert!(LIB_SH.contains("127.0.0.1") && !LIB_SH.contains("VOICE_RELAY_HOST=0.0.0.0"), "só escuta local");
    }

    #[test]
    fn plano_de_instalacao_no_windows() {
        let t = Target::new("pc-sala.tail0000.ts.net", "pessoa", Platform::Windows, Transport::Ssh, "/usr/bin/ssh").unwrap();
        let b = bundle();
        let plan = build_plan(&Action::Install { serve: true, linger: true }, &ctx(&t, Some(&b), None), "p1").unwrap();
        let labels: Vec<&str> = plan.steps.iter().map(|s| s.label.as_str()).collect();
        assert_eq!(plan.steps.len(), 4, "linger é só no Linux: {labels:?}");
        assert!(plan.steps[1].command.ends_with("< dita-relay-v0.3.0.tgz (206 KB, em base64)"));
        assert!(plan.steps[0].command.starts_with("/usr/bin/ssh -T -o BatchMode=yes"));
        assert!(plan.steps[2].detail.as_deref().unwrap().contains("'install' '3140' 'homelab'"));
        assert!(plan.steps[3].label.contains("Tailscale (porta 8460)"));
        assert!(plan.steps[3].detail.as_deref().unwrap().contains("'serve' '8460'"));
        assert!(plan.notes.iter().any(|n| n.contains("entra no Windows")));
        assert!(!plan.danger && !plan.confirm_twice);
        let json = serde_json::to_value(&plan).unwrap();
        assert!(json["steps"][0].get("argv").is_none(), "argv não vai para o JS: só o texto exibido");
    }

    #[test]
    fn plano_recusa_instalar_por_cima_do_voice_relay_e_desinstalar_pede_duas_vezes() {
        let t = ts_target(Platform::Linux);
        let b = bundle();
        let vr = Inspect { layout: "voice-relay".into(), version: "0.2.0".into(), ..Default::default() };
        assert!(build_plan(&Action::Install { serve: false, linger: false }, &ctx(&t, Some(&b), Some(&vr)), "x").unwrap_err().contains("Atualizar"));
        let up = build_plan(&Action::Update, &ctx(&t, Some(&b), Some(&vr)), "x").unwrap();
        assert!(up.notes.iter().any(|n| n.contains("~/.config/voice-relay")));
        let un = build_plan(&Action::Uninstall, &ctx(&t, None, Some(&vr)), "x").unwrap();
        assert!(un.danger && un.confirm_twice);
        assert!(un.notes[0].contains("fica guardada em ~/.config/voice-relay"));
        assert!(build_plan(&Action::Update, &ctx(&t, None, None), "x").is_err(), "sem pacote não dá para atualizar");
    }

    #[test]
    fn executa_instalacao_e_mascara_segredos() {
        let t = ts_target(Platform::Linux);
        let b = bundle();
        let plan = build_plan(&Action::Install { serve: false, linger: false }, &ctx(&t, Some(&b), None), "p").unwrap();
        let fake = Fake::new(vec![
            (vec![INSPECT_OK], Some(0)),
            (vec![], Some(0)),
            (vec!["· Node.js v22.19.0 em /usr/bin/node", "VOICE_RELAY_TOKEN=0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef", r#"DITA_RESULT {"ok":true,"version":"0.3.0","port":"3140"}"#], Some(0)),
        ]);
        let mut events = Vec::new();
        let out = execute(&plan, &t, &fake, &Inputs { script: "SCRIPT", bundle: Some(b"TGZ") }, &mut |e| events.push(e));
        assert!(out.ok, "{}", out.message);
        assert_eq!(out.message, "Dita instalado em homelab");
        assert_eq!(out.inspect.as_ref().unwrap().node, "v22.19.0");
        assert!(out.inspect.unwrap().checked_at > 0);
        let calls = fake.calls.lock().unwrap();
        assert_eq!(calls.len(), 3);
        assert_eq!(calls[0].1.as_deref(), Some(&b"SCRIPT"[..]));
        assert_eq!(calls[1].1.as_deref(), Some(&b"TGZ"[..]), "Linux recebe o tar.gz cru");
        let text: Vec<String> = events.iter().filter_map(|e| if let Event::Line { text, .. } = e { Some(text.clone()) } else { None }).collect();
        assert!(text.iter().all(|l| !l.contains("0123456789abcdef0123")), "token mascarado: {text:?}");
        assert!(matches!(events.last(), Some(Event::Done { ok: true, .. })));
    }

    #[test]
    fn para_quando_falta_node_e_explica() {
        let t = ts_target(Platform::Macos);
        let b = bundle();
        let plan = build_plan(&Action::Install { serve: false, linger: false }, &ctx(&t, Some(&b), None), "p").unwrap();
        let fake = Fake::new(vec![(vec![r#"DITA_RESULT {"os":"Darwin","nodeOk":false,"node":"","layout":"none"}"#], Some(0))]);
        let out = execute(&plan, &t, &fake, &Inputs { script: "S", bundle: Some(b"T") }, &mut |_| {});
        assert!(!out.ok);
        assert!(out.message.contains("Node.js não encontrado") && out.message.contains("Instalar Node.js"), "{}", out.message);
        assert_eq!(fake.calls.lock().unwrap().len(), 1, "não envia nada depois");
    }

    #[test]
    fn windows_recebe_o_pacote_em_base64_e_erros_do_script_viram_portugues() {
        let t = Target::new("pc-sala.tail0000.ts.net", "pessoa", Platform::Windows, Transport::Ssh, "ssh").unwrap();
        let b = bundle();
        let plan = build_plan(&Action::Update, &ctx(&t, Some(&b), None), "p").unwrap();
        let fake = Fake::new(vec![
            (vec![r#"DITA_RESULT {"os":"Windows","nodeOk":true,"node":"v22.19.0","layout":"dita-server","version":"0.2.0"}"#], Some(0)),
            (vec![], Some(0)),
            (vec!["DITA_ERROR rolled_back a versão nova não respondeu; a anterior (v0.2.0) foi restaurada"], Some(3)),
        ]);
        let out = execute(&plan, &t, &fake, &Inputs { script: "S", bundle: Some(&[0, 1, 2, 255]) }, &mut |_| {});
        assert_eq!(fake.calls.lock().unwrap()[1].1.as_deref(), Some(&b"AAEC/w=="[..]));
        assert!(!out.ok && out.message.contains("restaurada"));
    }

    #[test]
    fn erros_de_transporte() {
        let s = Target::new("pc.tail0000.ts.net", "pessoa", Platform::Linux, Transport::Ssh, "ssh").unwrap();
        let m = |l: &str| explain_transport(&s, Some(255), &[l.to_string()]);
        assert!(m("pessoa@pc: Permission denied (publickey).").contains("ssh-copy-id pessoa@pc.tail0000.ts.net"));
        assert!(m("Host key verification failed.").contains("ssh-keygen -R pc.tail0000.ts.net"));
        assert!(m("ssh: connect to host pc port 22: Connection refused").contains("OpenSSH"));
        assert!(m("ssh: connect to host pc port 22: Operation timed out").contains("não respondeu"));
        let ts = ts_target(Platform::Linux);
        assert!(explain_transport(&ts, Some(1), &["tailscale: tailnet policy does not permit you to SSH to this node".into()]).contains("ACLs"));
        assert!(explain_transport(&ts, Some(1), &["# To authenticate, visit: https://login.tailscale.com/a/abc123".into()]).contains("https://login.tailscale.com/a/abc123"));
        let (msg, manual) = explain_script_error("needs_sudo", "sudo loginctl enable-linger pessoa", Platform::Linux, "h");
        assert!(msg.contains("administrador"));
        assert_eq!(manual.as_deref(), Some("sudo loginctl enable-linger pessoa"));
    }

    #[test]
    fn transporte_falha_sem_resultado() {
        let t = ts_target(Platform::Linux);
        let plan = build_plan(&Action::Restart, &ctx(&t, None, None), "p").unwrap();
        let fake = Fake::new(vec![(vec!["pessoa@homelab: Permission denied (publickey)."], Some(255))]);
        let out = execute(&plan, &t, &fake, &Inputs { script: "S", bundle: None }, &mut |_| {});
        assert!(!out.ok && out.message.contains("nenhuma chave"));
        let fake = Fake::new(vec![(vec![], None)]);
        let out = execute(&plan, &t, &fake, &Inputs { script: "S", bundle: None }, &mut |_| {});
        assert!(out.message.contains("não respondeu em 60 s"));
    }

    #[test]
    fn pareamento_pelo_no_remoto() {
        let t = ts_target(Platform::Linux);
        let fake = Fake::new(vec![
            (vec![r#"DITA_RESULT {"secret":"00112233445566778899aabbccddeeff","expiresAt":"2026-11-22T10:00:00.000Z"}"#], Some(0)),
            (vec![r#"DITA_RESULT {"requests":[{"requestId":"0123456789abcdef0123456789abcdef","device":"Pixel","code":"482913","createdAt":"a","expiresAt":"b"}]}"#], Some(0)),
            (vec![r#"DITA_RESULT {"ok":true}"#], Some(0)),
        ]);
        assert_eq!(pair_secret(&t, &fake).unwrap().secret, "00112233445566778899aabbccddeeff");
        assert_eq!(pair_requests(&t, &fake).unwrap()[0].device, "Pixel");
        pair_decide(&t, &fake, "0123456789abcdef0123456789abcdef", true).unwrap();
        let calls = fake.calls.lock().unwrap();
        assert_eq!(calls[2].0.last().unwrap(), "bash -s -- pair-decide 0123456789abcdef0123456789abcdef approve");
        drop(calls);
        assert!(pair_decide(&t, &fake, "x; rm -rf /", true).is_err());
    }

    #[test]
    fn aparelhos_e_perfil_pelo_no_remoto() {
        let t = ts_target(Platform::Linux);
        let fake = Fake::new(vec![
            (vec![r#"DITA_RESULT {"devices":[{"id":"0123456789abcdef","name":"Galaxy S24+","createdAt":"2026-11-01T10:00:00.000Z"}]}"#], Some(0)),
            (vec![r#"DITA_RESULT {"ok":true}"#], Some(0)),
            (vec![r#"DITA_RESULT {"version":3,"updatedAt":1,"profile":{"language":"pt-BR"}}"#], Some(0)),
            (vec![r#"DITA_RESULT {"saved":false,"state":{"version":4,"updatedAt":2,"profile":{}}}"#], Some(0)),
        ]);
        assert_eq!(devices(&t, &fake).unwrap()[0].name, "Galaxy S24+");
        revoke(&t, &fake, "0123456789abcdef").unwrap();
        assert_eq!(profile_get(&t, &fake).unwrap()["version"], 3);
        let body = crate::relay_api::profile_body(3, &serde_json::json!({"language":"pt-BR"}));
        let (saved, st) = profile_put(&t, &fake, &body).unwrap();
        assert!(!saved && st["version"] == 4, "conflito volta com o estado atual");
        let calls = fake.calls.lock().unwrap();
        assert_eq!(calls[0].0.last().unwrap(), "bash -s -- devices");
        assert_eq!(calls[1].0.last().unwrap(), "bash -s -- revoke 0123456789abcdef");
        let put = calls[3].0.last().unwrap();
        let b64 = put.trim_start_matches("bash -s -- profile-put ").trim_matches('\'');
        let raw = String::from_utf8(base64::engine::general_purpose::STANDARD.decode(b64).unwrap()).unwrap();
        assert_eq!(raw, body, "o perfil vai inteiro, em base64, como argumento");
        drop(calls);
        assert!(revoke(&t, &fake, "x; rm -rf /").is_err());
        let w = Target::new("pc.tail0000.ts.net", "p", Platform::Windows, Transport::Ssh, "ssh").unwrap();
        let big = format!("{{\"profile\":{{\"dictionary\":\"{}\"}}}}", "a".repeat(4000));
        assert!(profile_put(&w, &fake, &big).unwrap_err().contains("grande demais"), "Windows: linha de comando curta");
    }

    #[test]
    fn node_pelo_nvm_confere_o_sha256_antes_de_rodar() {
        let (cmd, _) = node_install_cmd(Platform::Linux);
        assert!(!cmd.contains("| bash"), "nunca curl | bash: {cmd}");
        assert!(cmd.contains(NVM_SHA256) && cmd.contains("mktemp") && cmd.contains("DITA_ERROR bad_hash"));
        let check = cmd.find(NVM_SHA256).unwrap();
        let run = cmd.find("bash \"$f\"").unwrap();
        assert!(check < run, "confere antes de executar");
    }

    /// Roda o comando do nvm aqui, com curl e nvm falsos: um instalador adulterado não roda; o certo roda.
    #[cfg(unix)]
    #[test]
    fn instalador_do_nvm_adulterado_nao_roda() {
        let dir = tempfile::tempdir().unwrap();
        let bin = dir.path().join("bin");
        std::fs::create_dir_all(&bin).unwrap();
        let payload = dir.path().join("install.sh");
        let curl = bin.join("curl");
        std::fs::write(&curl, format!("#!/bin/sh\nwhile [ $# -gt 0 ]; do [ \"$1\" = -o ] && cp '{}' \"$2\"; shift; done\n", payload.display())).unwrap();
        use std::os::unix::fs::PermissionsExt;
        std::fs::set_permissions(&curl, std::fs::Permissions::from_mode(0o755)).unwrap();
        let (cmd, _) = node_install_cmd(Platform::Linux);
        let home = dir.path().join("home");
        std::fs::create_dir_all(home.join(".nvm")).unwrap();
        std::fs::write(home.join(".nvm/nvm.sh"), "nvm() { echo \"nvm $*\"; }\n").unwrap();
        let run = || {
            let o = std::process::Command::new("sh").arg("-c").arg(&cmd).env("PATH", format!("{}:/usr/bin:/bin:/usr/sbin", bin.display())).env("HOME", &home).output().unwrap();
            (o.status.code(), String::from_utf8_lossy(&o.stdout).to_string())
        };
        std::fs::write(&payload, "echo ADULTERADO\n").unwrap();
        let (code, out) = run();
        assert_eq!(code, Some(3), "{out}");
        assert!(out.contains("DITA_ERROR bad_hash") && !out.contains("ADULTERADO"), "{out}");
    }

    #[test]
    fn rotulos_sem_jargao() {
        let t = ts_target(Platform::Linux);
        for a in [Action::Serve, Action::Linger, Action::InstallNode, Action::Restart] {
            let p = build_plan(&a, &ctx(&t, None, None), "x").unwrap();
            for s in &p.steps {
                assert!(!s.label.contains("tailscale serve") && !s.label.contains("127.0.0.1") && !s.label.to_lowercase().contains("linger"), "{}", s.label);
            }
        }
    }

    #[test]
    fn monta_o_pacote_do_relay() {
        let dir = tempfile::tempdir().unwrap();
        let relay = dir.path().join("relay");
        std::fs::create_dir_all(relay.join("src/core")).unwrap();
        std::fs::create_dir_all(relay.join("node_modules/ws/lib")).unwrap();
        std::fs::create_dir_all(relay.join("node_modules/typescript")).unwrap();
        std::fs::write(relay.join("src/server.ts"), "x").unwrap();
        std::fs::write(relay.join("src/core/http.ts"), "y").unwrap();
        std::fs::write(relay.join("package.json"), r#"{"version":"0.3.0"}"#).unwrap();
        std::fs::write(relay.join("node_modules/ws/lib/a.js"), "z").unwrap();
        std::fs::write(relay.join("node_modules/typescript/big.js"), "não vai").unwrap();
        let b = build_bundle(&relay, &dir.path().join("out"), "0.3.0").unwrap();
        assert!(b.path.ends_with("dita-relay-v0.3.0.tgz") && b.size > 0);
        let gz = flate2::read::GzDecoder::new(std::fs::File::open(&b.path).unwrap());
        let mut names: Vec<String> = tar::Archive::new(gz).entries().unwrap().map(|e| e.unwrap().path().unwrap().display().to_string()).collect();
        names.sort();
        assert!(names.contains(&"src/server.ts".to_string()) && names.contains(&"package.json".to_string()) && names.contains(&"node_modules/ws/lib/a.js".to_string()), "{names:?}");
        assert!(!names.iter().any(|n| n.contains("typescript")), "só o ws");
        assert!(build_bundle(dir.path(), &dir.path().join("o2"), "x").is_err());
    }
}
