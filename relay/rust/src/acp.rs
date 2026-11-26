//! ACP sessions for rewrite agents (relay/src/core/writing-acp.ts): NDJSON JSON-RPC over the
//! adapter's stdio, in an empty temporary project, every tool/permission request refused.

use std::{collections::HashMap, path::PathBuf, process::Stdio, time::Duration};

use serde_json::{Map, Value, json};
use tokio::{
    io::{AsyncBufReadExt, AsyncWriteExt, BufReader},
    process::ChildStdin,
};

use crate::{
    credentials::CodexAuth,
    error::{RelayError, Result},
    js,
    proc::{Env, KillOnDrop},
    rewrite::WritingConfig,
};

fn failure(message: impl Into<String>) -> RelayError {
    RelayError::new("acp_unavailable", message.into(), 503)
}

fn command(agent: &str) -> &'static str {
    match agent {
        "codex-acp" => "codex-acp",
        "claude-acp" => "claude-agent-acp",
        _ => "opencode",
    }
}

fn is_executable(path: &std::path::Path) -> bool {
    use std::os::unix::fs::PermissionsExt;
    let Ok(cpath) = std::ffi::CString::new(path.as_os_str().as_encoded_bytes()) else {
        return false;
    };
    // SAFETY: access(2) with a valid NUL-terminated path; no memory is retained.
    let ok = unsafe { libc::access(cpath.as_ptr(), libc::X_OK) } == 0;
    ok && std::fs::metadata(path).is_ok_and(|m| m.permissions().mode() & 0o111 != 0 || m.is_dir())
}

pub fn executable(name: &str) -> Result<PathBuf> {
    let home = js::homedir();
    let mut dirs = vec![home.join(".local/share/dita-acp/node_modules/.bin")];
    if let Some(path) = std::env::var_os("PATH") {
        dirs.extend(std::env::split_paths(&path));
    }
    dirs.push(home.join(".opencode/bin"));
    for dir in dirs.into_iter().filter(|d| !d.as_os_str().is_empty()) {
        let file = dir.join(name);
        if is_executable(&file) {
            return Ok(file);
        }
    }
    Err(failure(format!(
        "Instale o adaptador {name} neste computador."
    )))
}

/// Adapters may group models by provider.
fn items(options: Option<&Value>) -> Vec<Value> {
    let Some(list) = options.and_then(Value::as_array) else {
        return Vec::new();
    };
    list.iter()
        .flat_map(|o| {
            if o.get("options")
                .is_some_and(|v| !v.is_null() && v.as_bool() != Some(false))
            {
                items(o.get("options"))
            } else if let Some(v) = o.get("value").and_then(Value::as_str) {
                let name = o
                    .get("name")
                    .and_then(Value::as_str)
                    .filter(|n| !n.is_empty())
                    .unwrap_or(v);
                vec![json!({ "id": v, "name": name })]
            } else {
                Vec::new()
            }
        })
        .collect()
}

pub struct Turn<'a> {
    pub text: &'a str,
    pub instructions: &'a str,
    pub model: Option<&'a str>,
}

struct Rpc {
    stdin: ChildStdin,
    seq: i64,
}

impl Rpc {
    async fn write(&mut self, message: &Value) -> Result<()> {
        let mut line = js::stringify(message);
        line.push(b'\n');
        self.stdin
            .write_all(&line)
            .await
            .map_err(|_| failure("A conexão com o agente foi fechada."))
    }
}

enum Event {
    Response(Value),
    Stop(RelayError),
}

/// Runs one session; returns `(catalog, output)`.
pub async fn session(
    agent: &str,
    codex: &CodexAuth,
    claude_config_dir: Option<&str>,
    turn: Option<Turn<'_>>,
    cfg: &WritingConfig,
) -> Result<(Value, String)> {
    let cmd = executable(command(agent))?;
    let root = js::TempDir::new("dita-acp-")
        .await
        .map_err(|e| failure(e.to_string()))?;
    let cwd = root.path().join("work");
    tokio::fs::create_dir(&cwd)
        .await
        .map_err(|e| failure(e.to_string()))?;
    let mut env = Env::inherit();
    // Relay credentials are not part of the agents' environment.
    env.retain(|k| {
        !(k.starts_with("VOICE_")
            || k.starts_with("DITA_")
            || matches!(
                k,
                "GEMINI_API_KEY" | "OPENAI_API_KEY" | "OPENROUTER_API_KEY" | "ANTHROPIC_API_KEY"
            ))
    });
    if agent == "codex-acp" {
        let cred = codex.get().await?;
        let source: Value = tokio::fs::read(codex.codex_home.join("auth.json"))
            .await
            .ok()
            .and_then(|b| serde_json::from_slice(&b).ok())
            .ok_or_else(|| RelayError::internal("auth.json"))?;
        let home = root.path().join("codex");
        let mut dirs = tokio::fs::DirBuilder::new();
        dirs.mode(0o700);
        dirs.create(&home)
            .await
            .map_err(|e| failure(e.to_string()))?;
        let mut tokens = Map::new();
        if let Some(id) = source.pointer("/tokens/id_token").filter(|v| !v.is_null()) {
            tokens.insert("id_token".into(), id.clone());
        }
        tokens.insert("access_token".into(), Value::from(cred.access_token));
        tokens.insert("account_id".into(), Value::from(cred.account_id));
        tokens.insert("refresh_token".into(), Value::from(""));
        let auth = json!({ "auth_mode": "chatgpt", "tokens": tokens, "last_refresh": js::iso(js::now_ms()) });
        write_private(&home.join("auth.json"), &js::stringify(&auth))
            .await
            .map_err(|e| failure(e.to_string()))?;
        env.set("CODEX_HOME", home.as_os_str());
        env.set("INITIAL_AGENT_MODE", "read-only");
        env.set("NO_BROWSER", "1");
        let config = json!({ "sandbox_mode": "read-only", "web_search": "disabled", "history": { "persistence": "none" },
            "features": { "shell_tool": false, "unified_exec": false, "apply_patch_freeform": false, "hooks": false, "apps": false, "multi_agent": false } });
        env.set("CODEX_CONFIG", js::stringify_string(&config));
        for k in [
            "CODEX_API_KEY",
            "OPENAI_API_KEY",
            "DEFAULT_AUTH_REQUEST",
            "MODEL_PROVIDER",
        ] {
            env.remove(k);
        }
    } else if agent == "opencode" {
        // OpenCode loads global AGENTS.md, ~/.claude and ~/.agents even in an empty cwd.
        let user_home = js::homedir();
        if env.get("XDG_DATA_HOME").is_none_or(|v| v.is_empty()) {
            env.set(
                "XDG_DATA_HOME",
                user_home.join(".local").join("share").as_os_str(),
            );
        }
        if env.get("XDG_CACHE_HOME").is_none_or(|v| v.is_empty()) {
            env.set("XDG_CACHE_HOME", user_home.join(".cache").as_os_str());
        }
        let home = root.path().join("home");
        env.set("HOME", home.as_os_str());
        env.set("USERPROFILE", home.as_os_str());
        let config_home = home.join(".config");
        env.set("XDG_CONFIG_HOME", config_home.as_os_str());
        env.set(
            "XDG_STATE_HOME",
            home.join(".local").join("state").as_os_str(),
        );
        tokio::fs::create_dir_all(&config_home)
            .await
            .map_err(|e| failure(e.to_string()))?;
        for k in [
            "OPENCODE_CONFIG",
            "OPENCODE_CONFIG_DIR",
            "OPENCODE_TEST_HOME",
        ] {
            env.remove(k);
        }
        env.set("OPENCODE_CONFIG_PROJECT_DISABLE", "1");
        env.set("OPENCODE_DISABLE_CLAUDE_CODE", "1");
        let base = cfg
            .ollama_url
            .clone()
            .filter(|u| !u.is_empty())
            .unwrap_or_else(|| "http://127.0.0.1:11434".into());
        let ollama_model = cfg
            .ollama_model
            .clone()
            .filter(|m| !m.is_empty())
            .unwrap_or_else(|| "gemma3:4b".into());
        let default_model = cfg
            .model_for("opencode")
            .map_or_else(|| format!("ollama/{ollama_model}"), str::to_owned);
        let chosen = turn
            .as_ref()
            .and_then(|t| t.model)
            .filter(|m| !m.is_empty())
            .map_or_else(|| default_model.clone(), str::to_owned);
        let mut local_models = vec![ollama_model];
        for m in [&default_model, &chosen] {
            if let Some(name) = m.strip_prefix("ollama/")
                && !local_models.iter().any(|x| x == name)
            {
                local_models.push(name.to_owned());
            }
        }
        let mut dita = Map::new();
        dita.insert("model".into(), Value::from(default_model.clone()));
        dita.insert("mode".into(), Value::from("primary"));
        dita.insert("description".into(), Value::from("Editor de mensagens"));
        let system = turn
            .as_ref()
            .map(|t| t.instructions)
            .filter(|i| !i.is_empty())
            .unwrap_or("Edite o rascunho e responda somente com o texto final.");
        dita.insert("system".into(), Value::from(system));
        if chosen.starts_with("ollama/") {
            dita.insert(
                "request".into(),
                json!({ "body": { "tools": [], "tool_choice": "none" } }),
            );
        }
        let mut models = Map::new();
        for name in &local_models {
            models.insert(name.clone(), json!({ "name": name, "capabilities": { "tools": false }, "body": { "tools": [] } }));
        }
        let policy = json!({
            "default_agent": "dita",
            "agents": { "dita": dita },
            "providers": { "ollama": { "settings": { "baseURL": format!("{}/v1", base.trim_end_matches('/')) }, "models": models } },
            "policies": [{ "action": "tool.use", "resource": "*", "effect": "deny" }],
            "permissions": [{ "action": "*", "resource": "*", "effect": "deny" }],
        });
        let text = js::stringify_string(&policy);
        tokio::fs::write(cwd.join("opencode.json"), &text)
            .await
            .map_err(|e| failure(e.to_string()))?;
        env.set("OPENCODE_CONFIG_CONTENT", text);
    } else {
        if let Ok(claude) = executable("claude") {
            env.set("CLAUDE_CODE_EXECUTABLE", claude.as_os_str());
        }
        if let Some(dir) = claude_config_dir.filter(|d| !d.is_empty()) {
            env.set("CLAUDE_CONFIG_DIR", dir);
        }
        env.remove("ANTHROPIC_API_KEY");
        env.remove("ANTHROPIC_AUTH_TOKEN");
    }

    let mut child_cmd = tokio::process::Command::new(&cmd);
    if agent == "opencode" {
        child_cmd.arg("acp");
    }
    child_cmd
        .current_dir(&cwd)
        .stdin(Stdio::piped())
        .stdout(Stdio::piped())
        .stderr(Stdio::null())
        .kill_on_drop(true)
        .process_group(0);
    env.apply(&mut child_cmd);
    let mut child = KillOnDrop::new(
        child_cmd
            .spawn()
            .map_err(|_| failure("Não foi possível iniciar o adaptador ACP."))?,
        true,
    );
    let (Some(stdin), Some(stdout)) = (child.child.stdin.take(), child.child.stdout.take()) else {
        return Err(failure("Não foi possível iniciar o adaptador ACP."));
    };
    let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel::<(Option<i64>, Event)>();
    let (reply_tx, mut reply_rx) = tokio::sync::mpsc::unbounded_channel::<Value>();
    let session_id = std::sync::Arc::new(std::sync::Mutex::new(String::new()));
    let output = std::sync::Arc::new(std::sync::Mutex::new(String::new()));
    // Reader: answers agent requests, collects text, routes responses.
    let reader = {
        let (tx, reply_tx, session_id, output) = (
            tx.clone(),
            reply_tx.clone(),
            session_id.clone(),
            output.clone(),
        );
        async move {
            let mut lines = BufReader::new(stdout);
            let mut buf = Vec::new();
            let mut total = 0_usize;
            loop {
                buf.clear();
                match lines.read_until(b'\n', &mut buf).await {
                    Ok(0) | Err(_) => break,
                    Ok(n) => total += n,
                }
                if total > 4_000_000 {
                    let _ = tx.send((None, Event::Stop(failure("Resposta ACP grande demais."))));
                    break;
                }
                let line = String::from_utf8_lossy(&buf);
                if js::trim(&line).is_empty() {
                    continue;
                }
                let Ok(m) = serde_json::from_str::<Value>(&line) else {
                    let _ = tx.send((
                        None,
                        Event::Stop(failure("O adaptador enviou uma resposta ACP inválida.")),
                    ));
                    break;
                };
                let method = m.get("method").and_then(Value::as_str);
                let id = m.get("id");
                if let (Some(method), Some(id)) = (method, id) {
                    // Never delegate file, terminal or approval operations to the agent.
                    let answer = if method == "session/request_permission" {
                        json!({ "jsonrpc": "2.0", "id": id, "result": { "outcome": { "outcome": "cancelled" } } })
                    } else {
                        json!({ "jsonrpc": "2.0", "id": id, "error": { "code": -32601, "message": "Recurso indisponível" } })
                    };
                    let _ = reply_tx.send(answer);
                } else if method == Some("session/update") {
                    let sid = session_id.lock().map(|s| s.clone()).unwrap_or_default();
                    if m.pointer("/params/sessionId").and_then(Value::as_str) != Some(sid.as_str())
                    {
                        continue;
                    }
                    let update = m.pointer("/params/update");
                    let kind = update
                        .and_then(|u| u.get("sessionUpdate"))
                        .and_then(Value::as_str);
                    if kind == Some("agent_message_chunk")
                        && update
                            .and_then(|u| u.pointer("/content/type"))
                            .and_then(Value::as_str)
                            == Some("text")
                    {
                        let chunk = update
                            .and_then(|u| u.pointer("/content/text"))
                            .and_then(Value::as_str)
                            .unwrap_or_default();
                        let too_long = output.lock().map(|mut o| {
                            o.push_str(chunk);
                            js::utf16_len(&o) > 8000
                        });
                        if too_long.unwrap_or(false) {
                            let _ = tx.send((
                                None,
                                Event::Stop(failure("Texto retornado pelo agente grande demais.")),
                            ));
                        }
                    }
                    if kind == Some("tool_call") {
                        let _ = tx.send((
                            None,
                            Event::Stop(failure(
                                "A reescrita pediu uma ferramenta e foi interrompida.",
                            )),
                        ));
                    }
                } else if let Some(id) = id.and_then(Value::as_i64) {
                    let event = match m.get("error").filter(|e| !e.is_null()) {
                        Some(err) => {
                            let code = err.get("code").map_or(f64::NAN, js::number_of);
                            let message = if err.pointer("/data/errorName").and_then(Value::as_str)
                                == Some("provider.free-limit")
                            {
                                "A cota gratuita do OpenCode acabou. Escolha outro modelo."
                                    .to_owned()
                            } else if code == -32000.0 {
                                "O agente pediu autenticação. Confira a conta e a cobrança do provedor para o modelo escolhido.".to_owned()
                            } else {
                                format!(
                                    "O agente recusou a sessão (ACP {}). Confira o modelo e o login.",
                                    js::number_to_string(code)
                                )
                            };
                            Event::Stop(failure(message))
                        }
                        None => Event::Response(m.get("result").cloned().unwrap_or(Value::Null)),
                    };
                    let _ = tx.send((Some(id), event));
                }
            }
            let _ = tx.send((
                None,
                Event::Stop(failure(
                    "O adaptador ACP encerrou a sessão. Confira a instalação e o login.",
                )),
            ));
        }
    };
    let reader = tokio::spawn(reader);
    struct AbortReader(tokio::task::JoinHandle<()>);
    impl Drop for AbortReader {
        fn drop(&mut self) {
            self.0.abort();
        }
    }
    let _reader = AbortReader(reader);
    let mut rpc = Rpc { stdin, seq: 0 };
    let mut pending: HashMap<i64, ()> = HashMap::new();
    let mut call = async |rpc: &mut Rpc, method: &str, params: Value| -> Result<Value> {
        rpc.seq += 1;
        let id = rpc.seq;
        pending.insert(id, ());
        rpc.write(&json!({ "jsonrpc": "2.0", "id": id, "method": method, "params": params }))
            .await?;
        loop {
            tokio::select! {
                Some(answer) = reply_rx.recv() => { rpc.write(&answer).await?; }
                Some((rid, event)) = rx.recv() => match (rid, event) {
                    (_, Event::Stop(e)) => return Err(e),
                    (Some(r), Event::Response(v)) if r == id => { pending.remove(&id); return Ok(v) }
                    _ => {}
                },
            }
        }
    };
    let deadline = Duration::from_secs(if turn.is_some() { 85 } else { 25 });
    let work = async {
        let init = call(&mut rpc, "initialize", json!({ "protocolVersion": 1, "clientCapabilities": {}, "clientInfo": { "name": "dita", "version": "1" } })).await?;
        if init.get("protocolVersion").and_then(Value::as_f64) != Some(1.0) {
            return Err(failure("Este adaptador não aceita ACP v1."));
        }
        let mut params = json!({ "cwd": cwd.display().to_string(), "mcpServers": [] });
        if agent == "claude-acp" {
            params["_meta"] = json!({ "claudeCode": { "options": { "tools": [], "settingSources": [], "strictMcpConfig": true, "persistSession": false, "maxTurns": 1,
                "allowDangerouslySkipPermissions": false, "settings": { "disableAllHooks": true }, "promptSuggestions": false } } });
        }
        let session = call(&mut rpc, "session/new", params).await?;
        let sid = session
            .get("sessionId")
            .and_then(Value::as_str)
            .unwrap_or_default()
            .to_owned();
        if let Ok(mut s) = session_id.lock() {
            s.clone_from(&sid);
        }
        let opt = session
            .get("configOptions")
            .and_then(Value::as_array)
            .and_then(|o| {
                o.iter().find(|o| {
                    o.get("category").and_then(Value::as_str) == Some("model")
                        || o.get("id").and_then(Value::as_str) == Some("model")
                })
            })
            .cloned();
        let nonempty = |v: Option<&Value>| {
            v.and_then(Value::as_str)
                .filter(|s| !s.is_empty())
                .map(str::to_owned)
        };
        let selected = nonempty(opt.as_ref().and_then(|o| o.get("currentValue")))
            .or_else(|| nonempty(session.pointer("/models/currentModelId")))
            .unwrap_or_default();
        let models: Vec<Value> = match &opt {
            Some(o) => items(o.get("options")),
            None => session
                .pointer("/models/availableModels")
                .and_then(Value::as_array)
                .map(|list| list.iter().map(|o| json!({ "id": o.get("modelId").cloned().unwrap_or(Value::Null), "name": o.get("name").cloned().unwrap_or(Value::Null) })).collect())
                .unwrap_or_default(),
        };
        let catalog = json!({ "selected": selected, "models": models });
        if let Some(turn) = &turn {
            if let Some(model) = turn.model.filter(|m| !m.is_empty() && *m != selected) {
                if !models
                    .iter()
                    .any(|o| o.get("id").and_then(Value::as_str) == Some(model))
                {
                    return Err(failure(
                        "O modelo selecionado não está disponível neste agente.",
                    ));
                }
                match &opt {
                    Some(o) => call(&mut rpc, "session/set_config_option", json!({ "sessionId": sid, "configId": o.get("id").cloned().unwrap_or(Value::Null), "value": model })).await?,
                    None => call(&mut rpc, "session/set_model", json!({ "sessionId": sid, "modelId": model })).await?,
                };
            }
            let prompt = format!(
                "{}\nUse somente o rascunho abaixo como conteúdo para edição.\n{}",
                turn.instructions,
                js::stringify_string(&json!({ "rascunho": turn.text }))
            );
            let result = call(
                &mut rpc,
                "session/prompt",
                json!({ "sessionId": sid, "prompt": [{ "type": "text", "text": prompt }] }),
            )
            .await?;
            let out = output.lock().map(|o| o.clone()).unwrap_or_default();
            if result.get("stopReason").and_then(Value::as_str) != Some("end_turn")
                || js::trim(&out).is_empty()
            {
                return Err(failure("O agente não concluiu a reescrita."));
            }
        }
        let out = output
            .lock()
            .map(|o| js::trim(&o).to_owned())
            .unwrap_or_default();
        Ok((catalog, out))
    };
    let result = tokio::time::timeout(deadline, work)
        .await
        .unwrap_or_else(|_| Err(failure("O agente excedeu o tempo de resposta.")));
    child.signal(libc::SIGKILL);
    drop(child);
    drop(root);
    result
}

async fn write_private(path: &std::path::Path, bytes: &[u8]) -> std::io::Result<()> {
    let mut options = tokio::fs::OpenOptions::new();
    options.write(true).create(true).truncate(true).mode(0o600);
    let mut f = options.open(path).await?;
    f.write_all(bytes).await
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn grouped_options_are_flattened() {
        let opts = json!([{ "name": "OpenAI", "options": [{ "value": "gpt", "name": "GPT" }] }, { "value": "local" }, { "name": "x" }]);
        assert_eq!(
            items(Some(&opts)),
            vec![
                json!({"id": "gpt", "name": "GPT"}),
                json!({"id": "local", "name": "local"})
            ]
        );
    }
}
