//! Rewrite (relay/src/core/{rewrite,writing-models}.ts): tones, writing config, HTTP model
//! providers, the Claude Code CLI and model catalogs.

use std::time::Duration;

use serde_json::{Map, Value, json};

use crate::{
    error::{RelayError, Result},
    js,
    proc::{Env, Exec, Failure},
    upstream::{self, Http},
};

pub const AGENTS: [&str; 10] = [
    "ollama",
    "codex-acp",
    "claude-acp",
    "opencode",
    "openrouter",
    "openai",
    "anthropic",
    "api",
    "codex",
    "claude",
];

pub fn is_agent(v: &str) -> bool {
    AGENTS.contains(&v)
}

pub fn is_http_writer(a: &str) -> bool {
    matches!(a, "ollama" | "api" | "openai" | "anthropic" | "openrouter")
}

fn tone_text(tone: &str) -> Option<&'static str> {
    Some(match tone {
        "professional" => "profissional, claro e respeitoso",
        "casual" => "informal e natural, como uma conversa",
        "direct" => "direto e conciso",
        "kind" => "gentil e acolhedor",
        _ => return None,
    })
}

pub struct RewriteInput {
    pub agent: String,
    pub model: Option<String>,
    pub tone: String,
    pub text: String,
}

pub fn parse(body: &Map<String, Value>) -> Result<RewriteInput> {
    let agent = body
        .get("agent")
        .and_then(Value::as_str)
        .filter(|a| *a == "server" || is_agent(a));
    let Some(agent) = agent else {
        return Err(RelayError::new("invalid_agent", "Agente desconhecido", 400));
    };
    let tone = body
        .get("tone")
        .and_then(Value::as_str)
        .filter(|t| tone_text(t).is_some());
    let Some(tone) = tone else {
        return Err(RelayError::new("invalid_tone", "Tom desconhecido", 400));
    };
    let text = body
        .get("text")
        .and_then(Value::as_str)
        .filter(|t| !js::trim(t).is_empty() && js::utf16_len(t) <= 4000);
    let Some(text) = text else {
        return Err(RelayError::new(
            "invalid_text",
            "Escolha um texto de até 4.000 caracteres",
            400,
        ));
    };
    let model = match body.get("model") {
        None => None,
        Some(Value::String(m))
            if js::utf16_len(m) <= 256 && !m.chars().any(|c| c < '\u{20}' || c == '\u{7f}') =>
        {
            Some(js::trim(m).to_owned()).filter(|m| !m.is_empty())
        }
        Some(_) => return Err(RelayError::new("invalid_model", "Modelo inválido", 400)),
    };
    Ok(RewriteInput {
        agent: agent.to_owned(),
        model,
        tone: tone.to_owned(),
        text: text.to_owned(),
    })
}

pub fn instructions(tone: &str) -> String {
    format!(
        "Você edita rascunhos. Reescreva a última mensagem em tom {}, no mesmo idioma e na voz de quem escreveu. Preserve quem está pedindo ou oferecendo cada coisa. Se o autor faz um pedido, devolva o pedido reescrito. Nunca responda pelo destinatário. Preserve fatos, nomes, termos técnicos e links existentes. Não invente informações, links nem espaços para preencher. Entregue apenas a mensagem pronta para enviar.",
        tone_text(tone).unwrap_or_default()
    )
}

#[derive(Clone, Default, Debug)]
pub struct WritingConfig {
    pub enabled: bool,
    pub default_agent: Option<String>,
    pub models: Option<Vec<(String, String)>>,
    pub provider_keys: Vec<(String, Option<String>)>,
    pub ollama_url: Option<String>,
    pub ollama_model: Option<String>,
    pub api_url: Option<String>,
    pub api_model: Option<String>,
    pub api_key: Option<String>,
    pub api_key_base: Option<String>,
}

impl WritingConfig {
    pub fn model_for(&self, agent: &str) -> Option<&str> {
        self.models
            .as_ref()?
            .iter()
            .find(|(a, _)| a == agent)
            .map(|(_, m)| m.as_str())
            .filter(|m| !m.is_empty())
    }

    fn key_for(&self, agent: &str) -> Option<&str> {
        self.provider_keys
            .iter()
            .find(|(a, _)| a == agent)
            .and_then(|(_, k)| k.as_deref())
    }
}

/// `writing.json`: only portable preferences; executables and keys stay with the installation.
pub async fn read_config(base: &WritingConfig, file: Option<&str>) -> Result<WritingConfig> {
    let Some(file) = file else {
        return Ok(base.clone());
    };
    let bad = || {
        RelayError::new(
            "writing_file",
            "Confira o formato de writing.json neste servidor.",
            503,
        )
    };
    let raw = tokio::fs::read(file).await.map_err(|_| bad())?;
    let parsed: Value = serde_json::from_slice(&raw).map_err(|_| bad())?;
    let Value::Object(f) = parsed else {
        return Err(bad());
    };
    let mut cfg = base.clone();
    if let Some(v) = f.get("enabled") {
        cfg.enabled = v.as_bool().ok_or_else(bad)?;
    }
    if let Some(v) = f.get("defaultAgent") {
        cfg.default_agent = Some(
            v.as_str()
                .filter(|a| is_agent(a))
                .ok_or_else(bad)?
                .to_owned(),
        );
    }
    for (from, to) in [
        ("ollamaUrl", 0),
        ("ollamaModel", 1),
        ("apiBase", 2),
        ("apiModel", 3),
    ] {
        if let Some(v) = f.get(from) {
            let s = Some(v.as_str().ok_or_else(bad)?.to_owned());
            match to {
                0 => cfg.ollama_url = s,
                1 => cfg.ollama_model = s,
                2 => cfg.api_url = s,
                _ => cfg.api_model = s,
            }
        }
    }
    match f.get("models") {
        None | Some(Value::Null | Value::Bool(false)) => {}
        Some(Value::Number(n)) if n.as_f64() == Some(0.0) => {}
        Some(Value::String(s)) if s.is_empty() => {}
        // Object.entries of a string yields index keys, never a writing agent.
        Some(Value::String(_)) => return Err(bad()),
        Some(Value::Object(models)) => {
            let mut list = Vec::new();
            for (a, m) in models {
                let m = m
                    .as_str()
                    .filter(|m| is_agent(a) && js::utf16_len(m) <= 256)
                    .ok_or_else(bad)?;
                list.push((a.clone(), m.to_owned()));
            }
            cfg.models = Some(list);
        }
        Some(Value::Array(items)) => {
            // Object.entries of an array yields index keys, never a writing agent.
            if !items.is_empty() {
                return Err(bad());
            }
            cfg.models = Some(Vec::new());
        }
        Some(_) => cfg.models = Some(Vec::new()),
    }
    Ok(cfg)
}

pub fn selected_model(agent: &str, cfg: &WritingConfig, codex_model: Option<&str>) -> String {
    let ollama = cfg
        .ollama_model
        .as_deref()
        .filter(|m| !m.is_empty())
        .unwrap_or("gemma3:4b");
    match agent {
        "ollama" => ollama.to_owned(),
        "api" => cfg.api_model.clone().unwrap_or_default(),
        "opencode" => cfg
            .model_for("opencode")
            .map_or_else(|| format!("ollama/{ollama}"), str::to_owned),
        _ => cfg
            .model_for(agent)
            .map(str::to_owned)
            .or_else(|| match agent {
                "openrouter" => Some("openrouter/auto".to_owned()),
                "claude" => Some("haiku".to_owned()),
                "codex" => Some(
                    codex_model
                        .filter(|m| !m.is_empty())
                        .unwrap_or("gpt-6-luna")
                        .to_owned(),
                ),
                _ => None,
            })
            .unwrap_or_default(),
    }
}

pub struct Target {
    pub base: String,
    pub key: Option<String>,
    pub headers: Vec<(&'static str, String)>,
}

pub fn http_target(agent: &str, c: &WritingConfig) -> Result<Target> {
    let fixed = |b: &str| upstream::url(b);
    let base = match agent {
        "ollama" => Some(
            c.ollama_url
                .clone()
                .filter(|u| !u.is_empty())
                .unwrap_or_else(|| "http://127.0.0.1:11434".into()),
        ),
        "api" => c.api_url.clone(),
        "openai" => Some(fixed("https://api.openai.com/v1")),
        "anthropic" => Some(fixed("https://api.anthropic.com/v1")),
        "openrouter" => Some(fixed("https://openrouter.ai/api/v1")),
        _ => None,
    };
    let base = base
        .map(|b| b.trim_end_matches('/').to_owned())
        .filter(|b| !b.is_empty());
    let Some(base) = base else {
        return Err(RelayError::new(
            "model_config",
            "Configure a URL do provedor no Dita Desktop.",
            503,
        ));
    };
    let u = url::Url::parse(&base).map_err(|_| RelayError::internal("Invalid URL"))?;
    if !matches!(u.scheme(), "https" | "http")
        || !u.username().is_empty()
        || u.password().is_some()
        || u.query().is_some_and(|q| !q.is_empty())
        || u.fragment().is_some_and(|f| !f.is_empty())
    {
        return Err(RelayError::new(
            "model_config",
            "Endereço do provedor inválido.",
            503,
        ));
    }
    let key = if agent == "api" {
        let key_base = c.api_key_base.as_deref().map(|b| b.trim_end_matches('/'));
        if key_base == Some(base.as_str()) || c.api_key_base.is_none() {
            c.api_key.clone()
        } else {
            None
        }
    } else {
        c.key_for(agent).map(str::to_owned)
    };
    let mut headers = vec![("Content-Type", "application/json".to_owned())];
    match (agent, key.as_deref().filter(|k| !k.is_empty())) {
        ("anthropic", k) => {
            headers.push(("anthropic-version", "2023-06-01".into()));
            if let Some(k) = k {
                headers.push(("x-api-key", k.to_owned()));
            }
        }
        ("ollama", _) | (_, None) => {}
        (_, Some(k)) => headers.push(("Authorization", format!("Bearer {k}"))),
    }
    Ok(Target { base, key, headers })
}

fn request(
    http: &Http,
    method: reqwest::Method,
    url: String,
    headers: &[(&'static str, String)],
) -> reqwest::RequestBuilder {
    let mut r = http.strict.request(method, url);
    for (k, v) in headers {
        r = r.header(*k, v);
    }
    r
}

pub async fn model_rewrite(
    http: &Http,
    agent: &str,
    cfg: &WritingConfig,
    text: &str,
    instructions: &str,
    chosen: Option<&str>,
) -> Result<String> {
    let local = agent == "ollama";
    let anthropic = agent == "anthropic";
    let target = http_target(agent, cfg)?;
    if !local && agent != "api" && target.key.as_deref().is_none_or(str::is_empty) {
        return Err(RelayError::new(
            "model_key",
            "Configure a chave do provedor no Dita Desktop.",
            503,
        ));
    }
    let model = chosen
        .filter(|m| !m.is_empty())
        .map_or_else(|| selected_model(agent, cfg, None), str::to_owned);
    if model.is_empty() {
        return Err(RelayError::new(
            "model_config",
            "Selecione um modelo de reescrita no Dita Desktop.",
            503,
        ));
    }
    let failed = || {
        RelayError::new(
            "model_unavailable",
            format!(
                "O provedor {agent} não concluiu a reescrita. Confira o endereço e o modelo configurados no relay."
            ),
            503,
        )
    };
    let url = format!(
        "{}{}",
        target.base,
        if local {
            "/api/chat"
        } else if anthropic {
            "/messages"
        } else {
            "/chat/completions"
        }
    );
    let messages = json!([
        { "role": "system", "content": instructions },
        { "role": "user", "content": "vê pra mim se o horário da reunião mudou" },
        { "role": "assistant", "content": "Pode confirmar se o horário da reunião mudou?" },
        { "role": "user", "content": text },
    ]);
    let mut body = Map::new();
    body.insert("model".into(), Value::from(model));
    if anthropic {
        body.insert("system".into(), Value::from(instructions));
        body.insert(
            "messages".into(),
            Value::Array(
                messages
                    .as_array()
                    .map(|m| m[1..].to_vec())
                    .unwrap_or_default(),
            ),
        );
        body.insert("max_tokens".into(), Value::from(2000));
    } else {
        body.insert("messages".into(), messages);
    }
    body.insert("stream".into(), Value::from(false));
    if local {
        body.insert("truncate".into(), Value::from(false));
        body.insert(
            "options".into(),
            json!({ "num_ctx": 4096, "num_predict": 1500, "temperature": 0.15 }),
        );
    }
    let send = request(http, reqwest::Method::POST, url, &target.headers)
        .body(js::stringify(&Value::Object(body)))
        .send();
    let res = tokio::time::timeout(Duration::from_secs(90), send)
        .await
        .map_err(|_| failed())?
        .map_err(|_| failed())?;
    if !res.status().is_success() {
        return Err(failed());
    }
    let raw = tokio::time::timeout(Duration::from_secs(90), res.bytes())
        .await
        .map_err(|_| failed())?
        .map_err(|_| failed())?;
    let reply: Value = serde_json::from_slice(&raw).map_err(|_| failed())?;
    let content = if anthropic {
        reply.get("content").and_then(Value::as_array).map(|items| {
            items
                .iter()
                .filter(|c| c.get("type").and_then(Value::as_str) == Some("text"))
                .map(|c| c.get("text").and_then(Value::as_str).unwrap_or_default())
                .collect::<String>()
        })
    } else if local {
        reply
            .pointer("/message/content")
            .and_then(Value::as_str)
            .map(str::to_owned)
    } else {
        reply
            .pointer("/choices/0/message/content")
            .and_then(Value::as_str)
            .map(str::to_owned)
    };
    let truthy = |v: Option<&Value>| match v {
        None | Some(Value::Null | Value::Bool(false)) => false,
        Some(Value::Number(n)) => n.as_f64().is_some_and(|x| x != 0.0 && !x.is_nan()),
        Some(Value::String(s)) => !s.is_empty(),
        Some(_) => true,
    };
    let complete = if anthropic {
        reply.get("stop_reason").and_then(Value::as_str) == Some("end_turn")
    } else if local {
        truthy(reply.get("done"))
            && reply.get("done_reason").and_then(Value::as_str) != Some("length")
    } else {
        reply
            .pointer("/choices/0/finish_reason")
            .and_then(Value::as_str)
            == Some("stop")
    };
    match content {
        Some(c) if complete && !js::trim(&c).is_empty() && js::utf16_len(&c) <= 8000 => {
            Ok(js::trim(&c).to_owned())
        }
        _ => Err(failed()),
    }
}

/// `claude -p` with the draft on stdin: one answer, no tools, no saved session.
pub async fn claude_rewrite(
    text: &str,
    instructions: &str,
    config_dir: Option<&str>,
    model: &str,
) -> Result<String> {
    let generic = || {
        RelayError::new(
            "rewrite_generic",
            "O Claude Code não concluiu a reescrita",
            500,
        )
    };
    let cwd = js::TempDir::new("dita-write-")
        .await
        .map_err(|_| generic())?;
    let mut env = Env::inherit();
    env.remove("ANTHROPIC_API_KEY");
    env.remove("ANTHROPIC_AUTH_TOKEN");
    if let Some(dir) = config_dir.filter(|d| !d.is_empty()) {
        env.set("CLAUDE_CONFIG_DIR", dir);
    }
    let args = [
        "-p",
        "--model",
        model,
        "--output-format",
        "json",
        "--max-turns",
        "1",
        "--no-session-persistence",
        "--tools",
        "",
        "--strict-mcp-config",
        "--disable-slash-commands",
        "--setting-sources",
        "",
        "--settings",
        "{\"disableAllHooks\":true}",
        "--system-prompt",
        instructions,
    ];
    let mut exec = Exec::new("claude", args);
    exec.cwd = Some(cwd.path().to_path_buf());
    exec.env = Some(env);
    exec.stdin = Some(text.as_bytes().to_vec());
    exec.timeout = Some(Duration::from_secs(45));
    exec.max_buffer = 256 * 1024;
    let out = exec.run().await;
    if let Ok(answer) = serde_json::from_slice::<Value>(&out.stdout) {
        let result = answer.get("result").and_then(Value::as_str);
        if out.failure.is_none()
            && answer.get("is_error") == Some(&Value::Bool(false))
            && let Some(r) = result
        {
            return Ok(js::trim(r).to_owned());
        }
        if result.is_some_and(|r| r.contains("can't use your Claude subscription")) {
            return Err(RelayError::new(
                "claude_subscription",
                "O Claude Code recusou a assinatura. Confira a cobrança da conta Claude ou escolha Codex.",
                503,
            ));
        }
    }
    let _ = matches!(out.failure, Some(Failure::Timeout));
    Err(generic())
}

fn supports_text(row: &Value) -> bool {
    let pick = |a: &str, b: &str, c: &str| {
        row.pointer(&format!("/architecture/{a}"))
            .filter(|v| !v.is_null())
            .or_else(|| row.get(b).filter(|v| !v.is_null()))
            .or_else(|| row.pointer(&format!("/modalities/{c}")))
    };
    [
        pick("input_modalities", "input_modalities", "input"),
        pick("output_modalities", "output_modalities", "output"),
    ]
    .into_iter()
    .all(|modes| match modes.and_then(Value::as_array) {
        Some(list) => list.iter().any(|m| m.as_str() == Some("text")),
        None => true,
    })
}

fn js_or<'a>(values: &[Option<&'a Value>]) -> Option<&'a Value> {
    values.iter().copied().flatten().find(|v| match v {
        Value::Null | Value::Bool(false) => false,
        Value::String(s) => !s.is_empty(),
        Value::Number(n) => n.as_f64().is_some_and(|x| x != 0.0),
        _ => true,
    })
}

async fn ollama_writers(
    http: &Http,
    base: &str,
    rows: Vec<(String, String)>,
) -> Vec<(String, String)> {
    // Older Ollama has no capabilities; keep those models.
    let usable = std::sync::Mutex::new(vec![true; rows.len()]);
    let next = std::sync::atomic::AtomicUsize::new(0);
    let worker = || async {
        loop {
            let i = next.fetch_add(1, std::sync::atomic::Ordering::SeqCst);
            let Some((id, _)) = rows.get(i) else { break };
            let body = js::stringify(&json!({ "model": id }));
            let r = http
                .strict
                .post(format!("{base}/api/show"))
                .header("Content-Type", "application/json")
                .body(body)
                .send()
                .await;
            let Ok(r) = r else { continue };
            if !r.status().is_success() {
                continue;
            }
            let Ok(v) = r.json_value().await else {
                continue;
            };
            if let Some(caps) = v.get("capabilities").and_then(Value::as_array)
                && let Ok(mut u) = usable.lock()
            {
                u[i] = caps.iter().any(|c| c.as_str() == Some("completion"));
            }
        }
    };
    let workers: Vec<_> = (0..rows.len().min(4)).map(|_| worker()).collect();
    let _ = tokio::time::timeout(
        Duration::from_secs(5),
        futures_util::future::join_all(workers),
    )
    .await;
    let usable = usable.into_inner().unwrap_or_default();
    rows.into_iter()
        .zip(usable)
        .filter(|(_, ok)| *ok)
        .map(|(r, _)| r)
        .collect()
}

trait JsonValue {
    async fn json_value(self) -> std::result::Result<Value, ()>;
}

impl JsonValue for reqwest::Response {
    async fn json_value(self) -> std::result::Result<Value, ()> {
        let bytes = self.bytes().await.map_err(|_| ())?;
        serde_json::from_slice(&bytes).map_err(|_| ())
    }
}

fn model_items(list: &[(String, String)]) -> Value {
    Value::Array(
        list.iter()
            .map(|(id, name)| json!({ "id": id, "name": name }))
            .collect(),
    )
}

/// Catalog for HTTP providers and the two CLI agents (ACP agents live in `acp`).
pub async fn discover(
    http: &Http,
    agent: &str,
    cfg: &WritingConfig,
    codex_home: &std::path::Path,
    codex_model: Option<&str>,
) -> Result<Value> {
    let selected = selected_model(agent, cfg, codex_model);
    if agent == "claude" {
        let models: Vec<(String, String)> = ["haiku", "sonnet", "opus"]
            .iter()
            .map(|m| ((*m).to_owned(), (*m).to_owned()))
            .collect();
        return Ok(
            json!({ "selected": selected, "models": model_items(&models), "detail": "Aliases do Claude Code" }),
        );
    }
    if agent == "codex" {
        let mut models: Vec<(String, String)> = Vec::new();
        if let Ok(raw) = tokio::fs::read(codex_home.join("models_cache.json")).await
            && let Some(rows) = serde_json::from_slice::<Value>(&raw)
                .ok()
                .and_then(|v| v.get("models").and_then(Value::as_array).cloned())
        {
            for m in rows {
                let Some(slug) = m.get("slug").and_then(Value::as_str) else {
                    continue;
                };
                if m.get("visibility").and_then(Value::as_str) == Some("hide") {
                    continue;
                }
                let name = js_or(&[m.get("display_name")]).map_or(Value::from(slug), Clone::clone);
                models.push((
                    slug.to_owned(),
                    name.as_str()
                        .map_or_else(|| js::stringify_string(&name), str::to_owned),
                ));
            }
        }
        let (list, detail) = if models.is_empty() {
            (
                vec![(selected.clone(), selected.clone())],
                "Modelo configurado no relay",
            )
        } else {
            (models, "Catálogo do Codex instalado")
        };
        return Ok(json!({ "selected": selected, "models": model_items(&list), "detail": detail }));
    }
    let target = http_target(agent, cfg)?;
    if matches!(agent, "openai" | "anthropic") && target.key.as_deref().is_none_or(str::is_empty) {
        return Err(RelayError::new(
            "model_key",
            "Adicione a chave do provedor no Dita Desktop.",
            503,
        ));
    }
    let unavailable = || {
        RelayError::new(
            "models_unavailable",
            "O provedor não respondeu com a lista de modelos. Confira o endereço e a credencial.",
            503,
        )
    };
    let url = format!(
        "{}{}",
        target.base,
        if agent == "ollama" {
            "/api/tags"
        } else {
            "/models"
        }
    );
    let headers: Vec<(&'static str, String)> = target.headers.clone();
    let fetch = async {
        let r = request(http, reqwest::Method::GET, url, &headers)
            .send()
            .await
            .map_err(|_| ())?;
        if !r.status().is_success() {
            return Err(());
        }
        r.json_value().await
    };
    let data = tokio::time::timeout(Duration::from_secs(8), fetch)
        .await
        .map_err(|_| unavailable())?
        .map_err(|()| unavailable())?;
    let rows = if agent == "ollama" {
        data.get("models")
    } else {
        data.get("data")
    };
    let rows = rows.and_then(Value::as_array).ok_or_else(unavailable)?;
    let mut models = Vec::new();
    for m in rows.iter().filter(|r| supports_text(r)) {
        let id = if agent == "ollama" {
            m.get("name")
        } else {
            m.get("id")
        };
        let name = js_or(&[m.get("display_name"), m.get("name"), m.get("id")]);
        let (Some(Value::String(id)), Some(Value::String(name))) = (id, name) else {
            continue;
        };
        if id.is_empty() || js::utf16_len(id) > 256 {
            continue;
        }
        models.push((id.clone(), name.clone()));
        if models.len() >= 4000 {
            break;
        }
    }
    if agent == "ollama" {
        models = ollama_writers(http, &target.base, models).await;
    }
    Ok(json!({ "selected": selected, "models": model_items(&models) }))
}

#[cfg(test)]
mod tests {
    use super::*;

    fn obj(v: Value) -> Map<String, Value> {
        v.as_object().cloned().unwrap_or_default()
    }

    #[test]
    fn parse_validates_like_node() {
        let ok = parse(&obj(
            json!({"agent": "server", "tone": "kind", "text": "oi", "model": "  m  "}),
        ))
        .expect("valid");
        assert_eq!(ok.model.as_deref(), Some("m"));
        assert_eq!(
            parse(&obj(json!({"agent": "x", "tone": "kind", "text": "oi"})))
                .err()
                .map(|e| e.code),
            Some("invalid_agent".into())
        );
        assert_eq!(
            parse(&obj(json!({"agent": "codex", "tone": "x", "text": "oi"})))
                .err()
                .map(|e| e.code),
            Some("invalid_tone".into())
        );
        assert_eq!(
            parse(&obj(json!({"agent": "codex", "tone": "kind", "text": " "})))
                .err()
                .map(|e| e.code),
            Some("invalid_text".into())
        );
        assert_eq!(
            parse(&obj(
                json!({"agent": "codex", "tone": "kind", "text": "a", "model": "a\nb"})
            ))
            .err()
            .map(|e| e.code),
            Some("invalid_model".into())
        );
        assert!(
            parse(&obj(
                json!({"agent": "codex", "tone": "kind", "text": "a", "model": "  "})
            ))
            .expect("blank")
            .model
            .is_none()
        );
    }

    #[test]
    fn targets_and_models() {
        let cfg = WritingConfig {
            api_url: Some("http://x/v1/".into()),
            api_key: Some("k".into()),
            api_key_base: Some("http://x/v1".into()),
            ..Default::default()
        };
        let t = http_target("api", &cfg).expect("api");
        assert_eq!(t.base, "http://x/v1");
        assert_eq!(t.key.as_deref(), Some("k"));
        assert!(
            t.headers
                .iter()
                .any(|(k, v)| *k == "Authorization" && v == "Bearer k")
        );
        let other = WritingConfig {
            api_key_base: Some("http://y".into()),
            ..cfg.clone()
        };
        assert!(http_target("api", &other).expect("api").key.is_none());
        let bad = WritingConfig {
            ollama_url: Some("ftp://x".into()),
            ..Default::default()
        };
        assert_eq!(
            http_target("ollama", &bad).err().map(|e| e.code),
            Some("model_config".into())
        );
        assert_eq!(
            selected_model("opencode", &WritingConfig::default(), None),
            "ollama/gemma3:4b"
        );
        assert_eq!(
            selected_model("codex", &WritingConfig::default(), Some("gpt-x")),
            "gpt-x"
        );
        assert_eq!(
            selected_model("codex-acp", &WritingConfig::default(), None),
            ""
        );
    }
}
