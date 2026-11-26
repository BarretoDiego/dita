//! Subscription logins (relay/src/core/credentials/{codex,claude}.ts). Never written here:
//! refreshes are delegated to the official CLIs, which own the files and their locks.

use std::{path::PathBuf, process::Stdio, sync::Arc, time::Duration};

use base64::Engine;
use serde_json::{Value, json};
use tokio::{
    io::{AsyncBufReadExt, AsyncWriteExt, BufReader},
    sync::{Mutex, OnceCell},
};

use crate::{
    error::{RelayError, Result},
    js, log,
    proc::{Env, Exec, Failure, KillOnDrop, command_failed},
};

fn decode_jwt(token: &str) -> Value {
    let part = token.split('.').nth(1).unwrap_or_default();
    let trimmed = part.trim_end_matches('=');
    base64::engine::general_purpose::URL_SAFE_NO_PAD
        .decode(trimmed)
        .ok()
        .or_else(|| Some(js::base64_lenient(part)))
        .and_then(|b| serde_json::from_slice(&b).ok())
        .unwrap_or_else(|| json!({}))
}

#[derive(Clone)]
pub struct CodexCredentials {
    pub access_token: String,
    pub account_id: String,
    pub expires_at: i64,
}

/// Single-flight refresh shared by concurrent callers (`this.#refreshing ??= ...`).
#[derive(Default)]
struct SingleFlight {
    current: Mutex<Option<Arc<OnceCell<Result<()>>>>>,
}

impl SingleFlight {
    async fn run<F, Fut>(&self, f: F) -> Result<()>
    where
        F: FnOnce() -> Fut,
        Fut: std::future::Future<Output = Result<()>>,
    {
        let cell = {
            let mut cur = self.current.lock().await;
            Arc::clone(cur.get_or_insert_with(|| Arc::new(OnceCell::new())))
        };
        let result = cell.get_or_init(f).await.clone();
        let mut cur = self.current.lock().await;
        if cur.as_ref().is_some_and(|c| Arc::ptr_eq(c, &cell)) {
            *cur = None;
        }
        result
    }
}

pub struct CodexAuth {
    pub codex_home: PathBuf,
    home_label: String,
    bin: String,
    refresh_before_ms: i64,
    refreshing: SingleFlight,
}

impl CodexAuth {
    pub fn new(codex_home: Option<String>) -> Self {
        let (codex_home, home_label) = match codex_home {
            Some(h) => (PathBuf::from(&h), h),
            None => {
                let p = js::homedir().join(".codex");
                let label = p.display().to_string();
                (p, label)
            }
        };
        Self {
            codex_home,
            home_label,
            bin: "codex".into(),
            refresh_before_ms: 6 * 3_600_000,
            refreshing: SingleFlight::default(),
        }
    }

    pub async fn read(&self) -> Result<CodexCredentials> {
        let unreadable = || {
            RelayError::new(
                "codex_auth_unreadable",
                format!(
                    "Não consegui ler {}/auth.json. Rode 'codex login'.",
                    self.home_label
                ),
                503,
            )
        };
        let raw = tokio::fs::read(self.codex_home.join("auth.json"))
            .await
            .map_err(|_| unreadable())?;
        let parsed: Value = serde_json::from_slice(&raw).map_err(|_| unreadable())?;
        if let Some(mode) = parsed
            .get("auth_mode")
            .filter(|m| !m.is_null() && m.as_str() != Some(""))
        {
            let mode_str = mode
                .as_str()
                .map(str::to_owned)
                .unwrap_or_else(|| js::stringify_string(mode));
            if !matches!(mode.as_str(), Some("chatgpt" | "chatgpt_auth_tokens")) {
                return Err(RelayError::new(
                    "codex_auth_mode",
                    format!("Codex está em modo {mode_str}, não login ChatGPT."),
                    503,
                ));
            }
        }
        let tokens = parsed.get("tokens");
        let access = tokens
            .and_then(|t| t.get("access_token"))
            .and_then(Value::as_str)
            .map(js::trim)
            .unwrap_or_default();
        if access.is_empty() {
            return Err(RelayError::new(
                "codex_auth_missing",
                "auth.json do Codex sem access_token.",
                503,
            ));
        }
        let claims = decode_jwt(access);
        let account = tokens
            .and_then(|t| t.get("account_id"))
            .and_then(Value::as_str)
            .filter(|a| !a.is_empty())
            .or_else(|| {
                claims
                    .get("https://api.openai.com/auth")
                    .and_then(|a| a.get("chatgpt_account_id"))
                    .and_then(Value::as_str)
            })
            .filter(|a| !a.is_empty())
            .ok_or_else(|| {
                RelayError::new(
                    "codex_auth_missing",
                    "auth.json do Codex sem account_id.",
                    503,
                )
            })?;
        let expires_at = match claims.get("exp").and_then(Value::as_f64) {
            Some(exp) => (exp * 1000.0) as i64,
            None => js::now_ms() + 3_600_000,
        };
        Ok(CodexCredentials {
            access_token: access.to_owned(),
            account_id: account.to_owned(),
            expires_at,
        })
    }

    pub async fn get(&self) -> Result<CodexCredentials> {
        let creds = self.read().await?;
        if creds.expires_at - js::now_ms() > self.refresh_before_ms {
            return Ok(creds);
        }
        log::info(
            "codex token perto de expirar; pedindo refresh ao Codex",
            None,
        );
        self.refresh().await?;
        self.read().await
    }

    pub async fn refresh(&self) -> Result<()> {
        self.refreshing.run(|| self.run_refresh()).await
    }

    /// `codex app-server`: initialize → initialized → account/read { refreshToken: true }.
    async fn run_refresh(&self) -> Result<()> {
        let mut env = Env::inherit();
        env.set("CODEX_HOME", self.codex_home.as_os_str());
        let mut cmd = tokio::process::Command::new(&self.bin);
        cmd.arg("app-server")
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .kill_on_drop(true);
        env.apply(&mut cmd);
        let mut child = match cmd.spawn() {
            Ok(c) => KillOnDrop::new(c, false),
            Err(e) => {
                return Err(RelayError::new(
                    "codex_refresh_failed",
                    format!(
                        "Falha ao executar codex: {}",
                        js::spawn_error(&self.bin, &e)
                    ),
                    503,
                ));
            }
        };
        let (Some(mut stdin), Some(stdout)) = (child.child.stdin.take(), child.child.stdout.take())
        else {
            return Err(RelayError::new(
                "codex_refresh_failed",
                "Falha ao executar codex: stdio",
                503,
            ));
        };
        let conversation = async {
            let init = json!({ "id": 1, "method": "initialize", "params": { "clientInfo": { "name": "voice-relay", "version": "0.1.0" } } });
            let _ = stdin
                .write_all(format!("{}\n", js::stringify_string(&init)).as_bytes())
                .await;
            let mut lines = BufReader::new(stdout).lines();
            while let Ok(Some(line)) = lines.next_line().await {
                let Ok(msg) = serde_json::from_str::<Value>(&line) else {
                    continue;
                };
                match msg.get("id").and_then(Value::as_f64) {
                    Some(1.0) => {
                        let a = js::stringify_string(&json!({ "method": "initialized" }));
                        let b = js::stringify_string(
                            &json!({ "id": 2, "method": "account/read", "params": { "refreshToken": true } }),
                        );
                        let _ = stdin.write_all(format!("{a}\n{b}\n").as_bytes()).await;
                    }
                    Some(2.0) => {
                        return match msg.get("error").filter(|e| !e.is_null()) {
                            Some(err) => {
                                let m =
                                    err.get("message").and_then(Value::as_str).unwrap_or("erro");
                                Err(RelayError::new(
                                    "codex_refresh_failed",
                                    format!("Codex recusou o refresh: {m}"),
                                    503,
                                ))
                            }
                            None => Ok(()),
                        };
                    }
                    _ => {}
                }
            }
            // stdout closed before an answer: Node waits for the timeout.
            std::future::pending::<Result<()>>().await
        };
        let result = tokio::time::timeout(Duration::from_secs(30), conversation)
            .await
            .unwrap_or_else(|_| {
                Err(RelayError::new(
                    "codex_refresh_timeout",
                    "codex app-server não respondeu ao refresh",
                    503,
                ))
            });
        child.signal(libc::SIGTERM);
        result
    }
}

#[derive(Clone)]
pub struct ClaudeCredentials {
    pub access_token: String,
    pub expires_at: i64,
}

pub struct ClaudeAuth {
    pub config_dir: PathBuf,
    bin: String,
    refresh_before_ms: i64,
    keychain: bool,
    refreshing: SingleFlight,
    version: OnceCell<String>,
}

impl ClaudeAuth {
    pub fn new(config_dir: Option<String>, keychain_allowed: bool) -> Self {
        let default = js::homedir().join(".claude").display().to_string();
        let config_dir = config_dir.unwrap_or_else(|| default.clone());
        // The Keychain item belongs to the default directory; a custom CLAUDE_CONFIG_DIR uses another name.
        let keychain = keychain_allowed && js::platform() == "darwin" && config_dir == default;
        let config_dir = PathBuf::from(config_dir);
        Self {
            config_dir,
            bin: "claude".into(),
            refresh_before_ms: 5 * 60_000,
            keychain,
            refreshing: SingleFlight::default(),
            version: OnceCell::new(),
        }
    }

    async fn read_raw(&self) -> std::result::Result<String, ()> {
        match tokio::fs::read(self.config_dir.join(".credentials.json")).await {
            Ok(b) => Ok(String::from_utf8_lossy(&b).into_owned()),
            Err(e) if self.keychain && e.kind() == std::io::ErrorKind::NotFound => {
                let mut exec = Exec::new(
                    "security",
                    [
                        "find-generic-password",
                        "-s",
                        "Claude Code-credentials",
                        "-w",
                    ],
                );
                exec.timeout = Some(Duration::from_secs(15));
                let out = exec.run().await;
                if out.failure.is_some() {
                    return Err(());
                }
                Ok(js::trim(&String::from_utf8_lossy(&out.stdout)).to_owned())
            }
            Err(_) => Err(()),
        }
    }

    pub async fn read(&self) -> Result<ClaudeCredentials> {
        let dir = self.config_dir.display();
        let where_ = if self.keychain {
            format!("{dir}/.credentials.json nem o Keychain")
        } else {
            format!("{dir}/.credentials.json")
        };
        let unreadable = || {
            RelayError::new(
                "claude_auth_unreadable",
                format!("Não consegui ler {where_}. Rode 'claude auth login'."),
                503,
            )
        };
        let raw = self.read_raw().await.map_err(|()| unreadable())?;
        let parsed: Value = serde_json::from_str(&raw).map_err(|_| unreadable())?;
        let oauth = parsed.get("claudeAiOauth");
        let token = oauth
            .and_then(|o| o.get("accessToken"))
            .and_then(Value::as_str)
            .filter(|t| !t.is_empty());
        let Some(token) = token else {
            return Err(RelayError::new(
                "claude_auth_missing",
                "Claude Code sem login claude.ai (OAuth).",
                503,
            ));
        };
        let expires_at = oauth
            .and_then(|o| o.get("expiresAt"))
            .and_then(Value::as_f64)
            .map_or(0, |v| v as i64);
        Ok(ClaudeCredentials {
            access_token: token.to_owned(),
            expires_at,
        })
    }

    pub async fn get(&self) -> Result<ClaudeCredentials> {
        let creds = self.read().await?;
        if creds.expires_at - js::now_ms() > self.refresh_before_ms {
            return Ok(creds);
        }
        log::info(
            "claude token perto de expirar; pedindo refresh ao Claude Code",
            None,
        );
        self.refresh().await?;
        let next = self.read().await?;
        if next.expires_at <= js::now_ms() {
            return Err(RelayError::new(
                "claude_auth_expired",
                "Login do Claude Code expirou; rode `claude auth login`.",
                503,
            ));
        }
        Ok(next)
    }

    pub async fn refresh(&self) -> Result<()> {
        self.refreshing.run(|| self.run_refresh()).await
    }

    /// A minimal `claude -p` with Haiku renews and rewrites the file under the CLI's own lock.
    async fn run_refresh(&self) -> Result<()> {
        let fail = |m: String| {
            RelayError::new(
                "claude_refresh_failed",
                format!(
                    "Claude Code não conseguiu renovar o login: {}",
                    js::utf16_prefix(&m, 200)
                ),
                503,
            )
        };
        let cwd = js::TempDir::new("voice-relay-claude-")
            .await
            .map_err(|e| fail(e.to_string()))?;
        let args = [
            "-p",
            "Responda apenas: ok",
            "--model",
            "haiku",
            "--max-turns",
            "1",
            "--no-session-persistence",
        ];
        let mut exec = Exec::new(self.bin.clone(), args);
        exec.cwd = Some(cwd.path().to_path_buf());
        exec.timeout = Some(Duration::from_secs(90));
        let mut env = Env::inherit();
        env.set("CLAUDE_CONFIG_DIR", self.config_dir.as_os_str());
        exec.env = Some(env);
        let arg_list: Vec<String> = args.iter().map(|s| (*s).to_owned()).collect();
        let out = exec.run().await;
        match out.failure {
            None => Ok(()),
            Some(Failure::Timeout) => Err(fail(format!(
                "Command failed: {} {}",
                self.bin,
                arg_list.join(" ")
            ))),
            Some(_) => Err(fail(command_failed(&self.bin, &arg_list, &out))),
        }
    }

    /// CLI version for the User-Agent, like Claude Code itself (`2.1.0` when unknown).
    pub async fn version(&self) -> String {
        self.version
            .get_or_init(|| async {
                let mut exec = Exec::new(self.bin.clone(), ["--version"]);
                exec.timeout = Some(Duration::from_secs(15));
                let out = exec.run().await;
                if out.failure.is_some() {
                    return "2.1.0".to_owned();
                }
                let text = String::from_utf8_lossy(&out.stdout);
                js::trim(&text)
                    .split(js::is_space)
                    .next()
                    .filter(|v| !v.is_empty())
                    .unwrap_or("2.1.0")
                    .to_owned()
            })
            .await
            .clone()
    }
}
