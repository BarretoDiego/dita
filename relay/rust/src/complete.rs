//! Contextual keyboard autocomplete & phrase prediction (`POST /v1/complete`).
//!
//! 3-tier automatic fallback on each relay node:
//! 1. Gemini Flash-Lite (`thinkingLevel: MINIMAL`, strict JSON) — sharpest pt-BR & typo fix
//! 2. Codex fast (`CODEX_RESPONSES_URL`, low reasoning) — uses ChatGPT/Codex OAuth
//! 3. Local Ollama micro-model (`qwen2.5:1.5b` / `gemma3:1b` / `qwen2.5:0.5b`) — offline capable
//!
//! When the client requests a specific preferred tier (`gemini`, `codex`, `local`), that tier
//! is tried first and the remaining tiers stay active as automatic fallbacks.

use std::{
    sync::atomic::{AtomicI64, Ordering},
    time::{Duration, Instant},
};

use serde_json::{Map, Value, json};

use crate::{
    credentials::CodexAuth,
    error::{RelayError, Result},
    js,
    providers::PostProcessor,
    upstream::{self, Http},
};

pub const MAX_BODY_BYTES: usize = 16 * 1024;
const DEFAULT_GEMINI_COMPLETE_MODEL: &str = "gemini-3.5-flash-lite";
const FALLBACK_GEMINI_COMPLETE_MODEL: &str = "gemini-3.1-flash-lite";
const DEFAULT_OLLAMA_URL: &str = "http://127.0.0.1:11434";
const DEFAULT_LOCAL_MODELS: [&str; 3] = ["qwen2.5:1.5b", "gemma3:1b", "qwen2.5:0.5b"];
const OLLAMA_COOLDOWN_MS: i64 = 30_000;

#[derive(Debug, Clone)]
pub struct CompleteInput {
    pub before: String,
    pub after: String,
    pub word: String,
    pub recent: Vec<String>,
    pub app: String,
    pub app_name: String,
    pub field_action: String,
    pub field_label: String,
    pub hint: String,
    pub vocab: Vec<String>,
    pub language: String,
    pub mode: String,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct CompleteResult {
    pub fix: String,
    pub words: Vec<String>,
    pub phrases: Vec<String>,
    pub source: String,
    pub elapsed_ms: i64,
}

impl CompleteResult {
    pub fn to_json(&self) -> Value {
        json!({
            "fix": self.fix,
            "words": self.words,
            "phrases": self.phrases,
            "source": self.source,
            "elapsedMs": self.elapsed_ms,
        })
    }
}

pub struct Completer {
    gemini_key: Option<String>,
    gemini_model: String,
    ollama_url: String,
    local_model: Option<String>,
    ollama_down_until: AtomicI64,
}

impl Completer {
    pub fn new(
        gemini_key: Option<String>,
        gemini_model: Option<String>,
        ollama_url: Option<String>,
        local_model: Option<String>,
    ) -> Self {
        Self {
            gemini_key: gemini_key.filter(|s| !js::trim(s).is_empty()),
            gemini_model: gemini_model
                .filter(|s| !js::trim(s).is_empty())
                .unwrap_or_else(|| DEFAULT_GEMINI_COMPLETE_MODEL.into()),
            ollama_url: ollama_url
                .filter(|s| !js::trim(s).is_empty())
                .unwrap_or_else(|| DEFAULT_OLLAMA_URL.into())
                .trim_end_matches('/')
                .to_owned(),
            local_model: local_model.filter(|s| !js::trim(s).is_empty()),
            ollama_down_until: AtomicI64::new(0),
        }
    }

    pub async fn complete(
        &self,
        http: &Http,
        codex: &CodexAuth,
        writer: &PostProcessor,
        input: &CompleteInput,
    ) -> Result<CompleteResult> {
        let started = Instant::now();
        let order = tier_order(&input.mode);
        let mut last_err: Option<String> = None;

        for tier in order {
            let attempt = match tier {
                "gemini" => self.try_gemini(http, input).await,
                "codex" => self.try_codex(http, codex, writer, input).await,
                "local" => self.try_local(http, input).await,
                _ => continue,
            };
            match attempt {
                Ok((source, raw_json)) => {
                    if let Some((fix, words, phrases)) =
                        parse_completion(&raw_json, &input.before, &input.word)
                    {
                        if !fix.is_empty() || !words.is_empty() || !phrases.is_empty() {
                            return Ok(CompleteResult {
                                fix,
                                words,
                                phrases,
                                source,
                                elapsed_ms: started.elapsed().as_millis() as i64,
                            });
                        }
                    }
                    last_err = Some(format!("{tier}: resposta vazia"));
                }
                Err(e) => {
                    last_err = Some(format!("{tier}: {e}"));
                }
            }
        }

        Err(RelayError::new(
            "complete_unavailable",
            last_err.unwrap_or_else(|| "Nenhum motor de autocomplete disponível".into()),
            503,
        ))
    }

    async fn try_gemini(
        &self,
        http: &Http,
        input: &CompleteInput,
    ) -> std::result::Result<(String, String), String> {
        let Some(key) = &self.gemini_key else {
            return Err("GEMINI_API_KEY ausente".into());
        };
        let mut models = vec![self.gemini_model.as_str()];
        if self.gemini_model != FALLBACK_GEMINI_COMPLETE_MODEL {
            models.push(FALLBACK_GEMINI_COMPLETE_MODEL);
        }
        let mut last_err = String::new();
        for model in models {
            match self.call_gemini_model(http, key, model, input).await {
                Ok(out) => return Ok((format!("gemini:{model}"), out)),
                Err(e) => last_err = e,
            }
        }
        Err(last_err)
    }

    async fn call_gemini_model(
        &self,
        http: &Http,
        key: &str,
        model: &str,
        input: &CompleteInput,
    ) -> std::result::Result<String, String> {
        let url = upstream::url(&format!(
            "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
        ));
        let thinking = if model.starts_with("gemini-3.5") {
            json!({ "thinkingLevel": "MINIMAL" })
        } else {
            json!({ "thinkingBudget": 0 })
        };
        let body = json!({
            "systemInstruction": { "parts": [{ "text": system_prompt(&input.language) }] },
            "contents": [{ "role": "user", "parts": [{ "text": user_prompt(input) }] }],
            "generationConfig": {
                "temperature": 0.3,
                "maxOutputTokens": 128,
                "responseMimeType": "application/json",
                "thinkingConfig": thinking
            }
        });
        let res = http
            .follow
            .post(&url)
            .timeout(Duration::from_millis(3200))
            .header("Content-Type", "application/json")
            .header("x-goog-api-key", key)
            .body(js::stringify(&body))
            .send()
            .await
            .map_err(|e| format!("rede: {e}"))?;
        let code = res.status().as_u16();
        let text = res.text().await.map_err(|e| format!("leitura: {e}"))?;
        if !(200..300).contains(&code) {
            return Err(format!("HTTP {code}"));
        }
        let parsed: Value = serde_json::from_str(&text).map_err(|e| e.to_string())?;
        let out: String = parsed
            .pointer("/candidates/0/content/parts")
            .and_then(Value::as_array)
            .map(|parts| {
                parts
                    .iter()
                    .filter(|p| {
                        !p.get("thought")
                            .is_some_and(|t| t.as_bool().unwrap_or(!t.is_null()))
                    })
                    .map(|p| p.get("text").and_then(Value::as_str).unwrap_or_default())
                    .collect()
            })
            .unwrap_or_default();
        if js::trim(&out).is_empty() {
            return Err("resposta vazia".into());
        }
        Ok(out)
    }

    async fn try_codex(
        &self,
        http: &Http,
        codex: &CodexAuth,
        writer: &PostProcessor,
        input: &CompleteInput,
    ) -> std::result::Result<(String, String), String> {
        let out = writer
            .generate(
                http,
                codex,
                &user_prompt(input),
                &system_prompt(&input.language),
                Duration::from_millis(4500),
                None,
            )
            .await?;
        Ok((format!("codex:{}", writer.model), out))
    }

    async fn try_local(
        &self,
        http: &Http,
        input: &CompleteInput,
    ) -> std::result::Result<(String, String), String> {
        let now = js::now_ms();
        if self.ollama_down_until.load(Ordering::Relaxed) > now {
            return Err("ollama em pausa".into());
        }
        let mut candidates: Vec<String> = Vec::new();
        if let Some(m) = &self.local_model {
            candidates.push(m.clone());
        }
        for m in DEFAULT_LOCAL_MODELS {
            if !candidates.iter().any(|c| c == m) {
                candidates.push(m.into());
            }
        }
        let url = format!("{}/api/generate", self.ollama_url);
        let prompt = format!("{}\nSaída:", user_prompt(input));
        let sys = system_prompt_local(&input.language);

        for model in candidates {
            let body = json!({
                "model": model,
                "system": sys,
                "prompt": prompt,
                "stream": false,
                "format": "json",
                "keep_alive": "30m",
                "options": {
                    "num_predict": 84,
                    "temperature": 0.2,
                    "top_p": 0.9,
                    "repeat_penalty": 1.08
                }
            });
            let resp = http
                .follow
                .post(&url)
                .timeout(Duration::from_millis(2400))
                .header("Content-Type", "application/json")
                .body(js::stringify(&body))
                .send()
                .await;
            let res = match resp {
                Ok(r) => r,
                Err(e) => {
                    // Connection refused / offline: cool down local Ollama briefly.
                    self.ollama_down_until
                        .store(js::now_ms() + OLLAMA_COOLDOWN_MS, Ordering::Relaxed);
                    return Err(format!("ollama indisponível: {e}"));
                }
            };
            let code = res.status().as_u16();
            if code == 404 {
                continue; // model not pulled locally, try next candidate
            }
            if !(200..300).contains(&code) {
                return Err(format!("ollama HTTP {code}"));
            }
            let text = res.text().await.map_err(|e| format!("leitura: {e}"))?;
            let parsed: Value = serde_json::from_str(&text).map_err(|e| e.to_string())?;
            let out = parsed
                .get("response")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_owned();
            if !js::trim(&out).is_empty() {
                self.ollama_down_until.store(0, Ordering::Relaxed);
                return Ok((format!("local:{model}"), out));
            }
        }
        Err("nenhum micro-modelo instalado no ollama".into())
    }
}

pub fn parse_request(body: &Map<String, Value>) -> Result<CompleteInput> {
    let str_field = |k: &str, max: usize| -> String {
        let raw = body.get(k).and_then(Value::as_str).unwrap_or_default();
        raw.chars().take(max).collect()
    };
    let before = str_field("before", 1600);
    let after = str_field("after", 240);
    let word = str_field("word", 60);
    let app = str_field("app", 100);
    let app_name = str_field("appName", 60);
    let field_action = str_field("fieldAction", 40);
    let field_label = str_field("fieldLabel", 80);
    let hint = str_field("hint", 80);
    let language = str_field("language", 24);
    let mode = str_field("mode", 16).to_lowercase();
    let recent: Vec<String> = body
        .get("recent")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .map(|s| s.trim().chars().take(200).collect::<String>())
                .filter(|s| !s.is_empty())
                .take(5)
                .collect()
        })
        .unwrap_or_default();
    let vocab: Vec<String> = body
        .get("vocab")
        .and_then(Value::as_array)
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .map(|s| s.trim().chars().take(40).collect::<String>())
                .filter(|s| !s.is_empty())
                .take(24)
                .collect()
        })
        .unwrap_or_default();

    if before.trim().is_empty() && word.trim().is_empty() {
        return Err(RelayError::new(
            "empty_context",
            "Contexto vazio para autocomplete",
            400,
        ));
    }

    Ok(CompleteInput {
        before,
        after,
        word,
        recent,
        app,
        app_name,
        field_action,
        field_label,
        hint,
        vocab,
        language: if language.trim().is_empty() {
            "pt-BR".into()
        } else {
            language
        },
        mode: match mode.as_str() {
            "gemini" | "codex" | "local" => mode,
            _ => "auto".into(),
        },
    })
}

pub fn tier_order(mode: &str) -> [&'static str; 3] {
    match mode {
        "local" => ["local", "gemini", "codex"],
        "codex" => ["codex", "gemini", "local"],
        "gemini" => ["gemini", "codex", "local"],
        _ => ["gemini", "codex", "local"],
    }
}

fn system_prompt(language: &str) -> String {
    format!(
        "Você é o motor de autocomplete em tempo real de um teclado Android pessoal ({language}).\n\
         Continue o pensamento do usuário de forma NATURAL, ESPECÍFICA e REALISTA — nunca genérica, robótica ou clichê.\n\
         Regras rígidas:\n\
         1. ESPELHE o estilo exato do usuário: se ele escreve informal ('vc', 'tô', 'tá', 'pra', 'aí', sem ponto final), mantenha esse mesmo registro; se escreve técnico ou formal, acompanhe.\n\
         2. ADAPTE ao app e contexto:\n\
            - Chat pessoal (WhatsApp/Telegram/Instagram): humano, direto e curto; nunca frases prontas tipo 'vou tentar usar nos meus projetos' ou 'fico à disposição'.\n\
            - Chat com IA / código / terminal (T3 Code, ChatGPT, Claude, Gemini, GitHub, Termux): instruções técnicas, pedidos de código, debug ou produto.\n\
            - E-mail (Gmail/Outlook): objetivo e polido.\n\
            - Busca: termos curtos de pesquisa, nunca frases conversacionais.\n\
            - Notas: anotações concisas.\n\
         3. GERE 3 CONTINUAÇÕES REALMENTE DISTINTAS em 'phrases' (não 3 paráfrases iguais): 1ª = rumo mais provável; 2ª = alternativa distinta; 3ª = fechamento ou próximo passo curto.\n\
         4. CONTINUE EXATAMENTE DO CURSOR (2 a 7 palavras cada frase), SEM repetir palavras já escritas antes do cursor. Se houver palavra parcial no cursor, complete-a naturalmente.\n\
         5. Responda SOMENTE um objeto JSON puro (sem markdown): \
         {{\"fix\":\"\",\"words\":[\"w1\",\"w2\",\"w3\"],\"phrases\":[\"p1\",\"p2\",\"p3\"]}}. \
         'fix' só é preenchido se a última palavra tiver erro claro de digitação ou acento."
    )
}

fn system_prompt_local(language: &str) -> String {
    format!(
        "Você completa mensagens ({language}) para teclado de celular no mesmo tom do usuário. \
         Retorne SOMENTE JSON com fix, words (3 palavras) e phrases (3 continuações curtas e distintas sem repetir o início).\n\
         Exemplo:\n\
         Texto: \"chego aí em uns 15 min, já pode ir \"\n\
         Saída: {{\"fix\":\"\",\"words\":[\"pedindo\",\"adiantando\",\"abrindo\"],\"phrases\":[\"pedindo a comida\",\"adiantando isso aí\",\"me esperando na porta\"]}}"
    )
}

fn user_prompt(input: &CompleteInput) -> String {
    let mut parts = Vec::new();
    let ctx = classify_context(input);
    if !ctx.is_empty() {
        parts.push(format!("Contexto do app: {ctx}"));
    }
    if !input.field_action.is_empty() {
        parts.push(format!("Ação do campo: {}", input.field_action));
    }
    let hint = [input.field_label.as_str(), input.hint.as_str()]
        .into_iter()
        .map(str::trim)
        .filter(|s| !s.is_empty())
        .collect::<Vec<_>>()
        .join(" · ");
    if !hint.is_empty() {
        parts.push(format!("Rótulo/dica do campo: {hint}"));
    }
    if !input.vocab.is_empty() {
        parts.push(format!("Vocabulário do usuário: {}", input.vocab.join(", ")));
    }
    if !input.recent.is_empty() {
        parts.push(format!("Mensagens recentes neste app: {}", input.recent.join(" | ")));
    }
    // Keep up to 900 chars before cursor so multi-sentence context stays intact.
    let before_tail: String = input
        .before
        .chars()
        .rev()
        .take(900)
        .collect::<Vec<_>>()
        .into_iter()
        .rev()
        .collect();
    parts.push(format!("Texto antes do cursor: \"{}\"", before_tail));
    if !input.word.is_empty() {
        parts.push(format!("Palavra parcial no cursor: \"{}\"", input.word));
    }
    if !input.after.trim().is_empty() {
        let after_head: String = input.after.chars().take(120).collect();
        parts.push(format!("Texto depois do cursor: \"{}\"", after_head));
    }
    parts.join("\n")
}

fn classify_context(input: &CompleteInput) -> String {
    let joined = format!(
        "{} {} {} {}",
        input.app, input.app_name, input.field_label, input.hint
    )
    .to_ascii_lowercase();
    let label = if !input.app_name.is_empty() {
        input.app_name.as_str()
    } else {
        input.app.as_str()
    };
    let category = if input.field_action.contains("busc")
        || joined.contains("pesquis")
        || joined.contains("search")
    {
        "campo de busca"
    } else if joined.contains("t3")
        || joined.contains("claude")
        || joined.contains("chatgpt")
        || joined.contains("openai")
        || joined.contains("anthropic")
        || joined.contains("gemini")
        || joined.contains("antigravity")
        || joined.contains("termux")
        || joined.contains("github")
        || joined.contains("cursor")
        || joined.contains("prompt")
        || joined.contains("pergunte")
        || joined.contains("ask anything")
    {
        "chat de IA / desenvolvimento / código"
    } else if joined.contains("whatsapp")
        || joined.contains("telegram")
        || joined.contains("signal")
        || joined.contains("messenger")
        || joined.contains("instagram")
        || joined.contains("sms")
        || joined.contains("messaging")
    {
        "conversa pessoal (chat informal)"
    } else if joined.contains("slack")
        || joined.contains("teams")
        || joined.contains("discord")
        || joined.contains("mattermost")
    {
        "chat de trabalho / equipe"
    } else if joined.contains("gmail")
        || joined.contains("outlook")
        || joined.contains("mail")
        || joined.contains("spark")
    {
        "e-mail"
    } else if joined.contains("nota")
        || joined.contains("obsidian")
        || joined.contains("notion")
        || joined.contains("keep")
        || joined.contains("notes")
        || joined.contains("caderno")
    {
        "anotações pessoais"
    } else if joined.contains("linkedin") {
        "rede profissional"
    } else if joined.contains("chrome")
        || joined.contains("firefox")
        || joined.contains("brave")
        || joined.contains("browser")
        || joined.contains("samsung") && joined.contains("sbrowser")
    {
        "navegador web (adapte ao texto e histórico)"
    } else {
        ""
    };
    match (label.trim().is_empty(), category.is_empty()) {
        (true, true) => String::new(),
        (false, true) => label.trim().to_owned(),
        (true, false) => category.to_owned(),
        (false, false) => format!("{} ({category})", label.trim()),
    }
}

pub fn parse_completion(
    raw: &str,
    before: &str,
    partial_word: &str,
) -> Option<(String, Vec<String>, Vec<String>)> {
    let trimmed = raw.trim();
    let json_slice = extract_json_object(trimmed)?;
    let val: Value = serde_json::from_str(json_slice).ok()?;
    let obj = val.as_object()?;

    let last_word = last_token(before);

    let fix_raw = obj
        .get("fix")
        .and_then(Value::as_str)
        .map(str::trim)
        .unwrap_or_default();
    let fix = if !fix_raw.is_empty()
        && fix_raw.len() <= 32
        && !fix_raw.contains(char::is_whitespace)
        && !fix_raw.eq_ignore_ascii_case(last_word)
        && !last_word.is_empty()
    {
        fix_raw.to_owned()
    } else {
        String::new()
    };

    let mut words = Vec::new();
    if let Some(arr) = obj.get("words").and_then(Value::as_array) {
        for item in arr {
            let Some(s) = item.as_str() else { continue };
            let w = s.trim();
            if w.is_empty() || w.len() > 28 || w.contains('\n') {
                continue;
            }
            // Keep single word (or short 2-word contraction).
            if w.split_whitespace().count() > 2 {
                continue;
            }
            if !words.iter().any(|x: &String| x.eq_ignore_ascii_case(w)) {
                words.push(w.to_owned());
            }
            if words.len() >= 3 {
                break;
            }
        }
    }

    let mut phrases = Vec::new();
    let list = obj
        .get("phrases")
        .and_then(Value::as_array)
        .or_else(|| obj.get("g").and_then(Value::as_array));
    if let Some(arr) = list {
        for item in arr {
            let Some(s) = item.as_str() else { continue };
            let cleaned = clean_phrase(s, before, partial_word);
            if cleaned.is_empty() || cleaned.len() > 90 {
                continue;
            }
            if !phrases
                .iter()
                .any(|x: &String| x.eq_ignore_ascii_case(&cleaned))
            {
                phrases.push(cleaned);
            }
            if phrases.len() >= 3 {
                break;
            }
        }
    } else if let Some(single) = obj.get("ghost").and_then(Value::as_str) {
        let cleaned = clean_phrase(single, before, partial_word);
        if !cleaned.is_empty() && cleaned.len() <= 90 {
            phrases.push(cleaned);
        }
    }

    Some((fix, words, phrases))
}

fn extract_json_object(s: &str) -> Option<&str> {
    let start = s.find('{')?;
    let end = s.rfind('}')?;
    (end >= start).then_some(&s[start..=end])
}

fn last_token(before: &str) -> &str {
    before
        .trim_end()
        .rsplit(|c: char| c.is_whitespace() || matches!(c, '(' | '[' | '"' | '“' | '\''))
        .next()
        .unwrap_or_default()
        .trim_end_matches(|c: char| matches!(c, '.' | ',' | ';' | ':' | '!' | '?'))
}

/// Strips accidental repetition of the tail of `before` and whitespace/quotes from a phrase suggestion.
fn clean_phrase(raw: &str, before: &str, partial_word: &str) -> String {
    let mut s = raw
        .trim()
        .trim_matches('"')
        .replace('\n', " ")
        .split_whitespace()
        .collect::<Vec<_>>()
        .join(" ");
    if s.is_empty() {
        return String::new();
    }
    // Strip if the model echoed the entire `before` prefix.
    let before_trim = before.trim();
    if !before_trim.is_empty() {
        let s_low = s.to_lowercase();
        let b_low = before_trim.to_lowercase();
        if s_low.starts_with(&b_low) {
            s = s[before_trim.len()..].trim_start().to_owned();
        }
    }
    // Strip duplicated last word if `before` ended with space and phrase repeats that exact word.
    if before.ends_with(char::is_whitespace) && partial_word.is_empty() {
        let lw = last_token(before);
        if lw.len() >= 2 {
            let mut parts = s.splitn(2, char::is_whitespace);
            if let (Some(first), Some(rest)) = (parts.next(), parts.next()) {
                if first.eq_ignore_ascii_case(lw) {
                    s = rest.trim_start().to_owned();
                }
            }
        }
    }
    // Reject obvious placeholder hallucinations.
    let low = s.to_lowercase();
    if low.starts_with("continuação ") || low == "continuação" || low == "p1" {
        return String::new();
    }
    s
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_clean_json_and_strips_echoed_prefix() {
        let raw = r#"```json
        {"fix":"arquivo","words":["agora","hoje","aqui"],"phrases":["Vou te mandar o arquivo agora mesmo","reunião amanhã às 10h?","continuação 1"]}
        ```"#;
        let (fix, words, phrases) =
            parse_completion(raw, "Vou te mandar o arquvo ", "").unwrap();
        assert_eq!(fix, "arquivo");
        assert_eq!(words, vec!["agora", "hoje", "aqui"]);
        assert_eq!(
            phrases,
            vec!["Vou te mandar o arquivo agora mesmo", "reunião amanhã às 10h?"]
        );
    }

    #[test]
    fn strips_duplicated_last_word() {
        let raw = r#"{"fix":"","words":["amanhã"],"phrases":["reunião amanhã de manhã?"]}"#;
        let (_, _, phrases) =
            parse_completion(raw, "A gente pode fazer a reunião ", "").unwrap();
        assert_eq!(phrases, vec!["amanhã de manhã?"]);
    }

    #[test]
    fn tier_order_respects_preference_with_full_fallback() {
        assert_eq!(tier_order("auto"), ["gemini", "codex", "local"]);
        assert_eq!(tier_order("local"), ["local", "gemini", "codex"]);
        assert_eq!(tier_order("codex"), ["codex", "gemini", "local"]);
    }
}
