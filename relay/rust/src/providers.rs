//! Cloud transcription providers (relay/src/core/providers/{chatgpt,claude,gemini}.ts) and the
//! Codex post-processor (relay/src/core/postprocess.ts).

use std::{
    sync::atomic::{AtomicBool, Ordering},
    time::Duration,
};

use base64::Engine;
use futures_util::{SinkExt, StreamExt};
use serde_json::{Value, json};
use tokio_tungstenite::tungstenite::{self, Message, client::IntoClientRequest, http::HeaderValue};

use crate::{
    credentials::{ClaudeAuth, CodexAuth},
    error::{RelayError, Result, fetch_failure},
    js, log,
    upstream::{self, Http},
};

pub const CHATGPT_TRANSCRIBE_URL: &str = "https://chatgpt.com/backend-api/transcribe";
pub const CODEX_RESPONSES_URL: &str = "https://chatgpt.com/backend-api/codex/responses";
pub const CLAUDE_VOICE_URL: &str = "wss://api.anthropic.com/api/ws/speech_to_text/voice_stream";
const DESKTOP_VERSION: &str = "26.429.30905";
const CHUNK_BYTES: usize = 3200;

/// `"pt-BR" -> "pt"`.
pub fn base_language(language: &str) -> String {
    let first = language
        .split(['-', '_'])
        .next()
        .unwrap_or_default()
        .to_lowercase();
    if first.is_empty() { "pt".into() } else { first }
}

pub struct Call<'a> {
    pub language: &'a str,
    pub terms: &'a [String],
}

fn status(id: &str, label: &str, ok: bool, detail: impl Into<String>) -> Value {
    json!({ "id": id, "label": label, "ok": ok, "detail": detail.into() })
}

// ---------------------------------------------------------------- ChatGPT

pub const CHATGPT_LABEL: &str = "ChatGPT (login do Codex)";

pub async fn chatgpt_status(auth: &CodexAuth) -> Value {
    match auth.read().await {
        Ok(c) => {
            let hours = js::round((c.expires_at - js::now_ms()) as f64 / 3_600_000.0);
            status(
                "chatgpt",
                CHATGPT_LABEL,
                true,
                format!("token expira em ~{} h", js::number_to_string(hours)),
            )
        }
        Err(e) => status("chatgpt", CHATGPT_LABEL, false, e.message),
    }
}

fn multipart(language: &str, wav: &[u8]) -> (String, Vec<u8>) {
    let digits: String = js::random_hex(6)
        .unwrap_or_default()
        .bytes()
        .map(|b| char::from(b'0' + b % 10))
        .take(11)
        .collect();
    let boundary = format!("----formdata-undici-0{digits}");
    let mut body = Vec::with_capacity(wav.len() + 512);
    body.extend_from_slice(format!("--{boundary}\r\nContent-Disposition: form-data; name=\"language\"\r\n\r\n{language}\r\n").as_bytes());
    body.extend_from_slice(
        format!("--{boundary}\r\nContent-Disposition: form-data; name=\"file\"; filename=\"dictation.wav\"\r\nContent-Type: audio/wav\r\n\r\n")
            .as_bytes(),
    );
    body.extend_from_slice(wav);
    body.extend_from_slice(format!("\r\n--{boundary}--\r\n").as_bytes());
    (format!("multipart/form-data; boundary={boundary}"), body)
}

pub async fn chatgpt_transcribe(
    http: &Http,
    auth: &CodexAuth,
    wav: &[u8],
    call: &Call<'_>,
) -> Result<String> {
    let url = upstream::url(CHATGPT_TRANSCRIBE_URL);
    let mut refreshed = false;
    let mut attempt = 0_u32;
    loop {
        let creds = auth.get().await?;
        let (content_type, body) = multipart(&base_language(call.language), wav);
        let res = http
            .follow
            .post(&url)
            .timeout(Duration::from_secs(90))
            .header("Authorization", format!("Bearer {}", creds.access_token))
            .header("ChatGPT-Account-Id", creds.account_id)
            .header("originator", "Codex Desktop")
            .header(
                "User-Agent",
                format!(
                    "Codex Desktop/{DESKTOP_VERSION} ({}; {})",
                    js::platform(),
                    js::arch()
                ),
            )
            .header("Accept", "application/json")
            .header("Content-Type", content_type)
            .body(body)
            .send()
            .await
            .map_err(|e| fetch_failure(&e))?;
        let code = res.status().as_u16();
        if code == 401 && !refreshed {
            refreshed = true;
            auth.refresh().await?;
            attempt += 1;
            continue;
        }
        if (code == 429 || code >= 500) && attempt < 2 {
            let header = res
                .headers()
                .get("retry-after")
                .and_then(|v| v.to_str().ok())
                .map_or(0.0, js::number);
            let wait = header * 1000.0;
            let ms = if wait.is_nan() || wait == 0.0 {
                f64::from(1000 * (attempt + 1))
            } else {
                wait.max(0.0)
            };
            tokio::time::sleep(Duration::from_millis(ms.min(86_400_000.0) as u64)).await;
            attempt += 1;
            continue;
        }
        let text = res.text().await.map_err(|e| fetch_failure(&e))?;
        if !(200..300).contains(&code) {
            let status = if code == 401 || code == 403 { 503 } else { 502 };
            return Err(RelayError::new(
                format!("chatgpt_http_{code}"),
                format!(
                    "ChatGPT transcribe HTTP {code}: {}",
                    js::utf16_prefix(&text, 300)
                ),
                status,
            ));
        }
        let parsed: Option<Value> = serde_json::from_str(&text).ok();
        return match parsed
            .as_ref()
            .and_then(|v| v.get("text"))
            .and_then(Value::as_str)
        {
            Some(t) => Ok(js::trim(t).to_owned()),
            None => Err(RelayError::new(
                "chatgpt_bad_response",
                "Resposta do ChatGPT sem campo text",
                502,
            )),
        };
    }
}

// ---------------------------------------------------------------- Claude

pub const CLAUDE_LABEL: &str = "Claude (ditado do Claude Code)";

pub async fn claude_status(auth: &ClaudeAuth) -> Value {
    match auth.read().await {
        Ok(c) => {
            let min = js::round((c.expires_at - js::now_ms()) as f64 / 60_000.0);
            let detail = if min > 0.0 {
                format!(
                    "token expira em ~{} min (renovado sob demanda)",
                    js::number_to_string(min)
                )
            } else {
                "token expirado; será renovado no próximo uso".to_owned()
            };
            status("claude", CLAUDE_LABEL, true, detail)
        }
        Err(e) => status("claude", CLAUDE_LABEL, false, e.message),
    }
}

/// Same cleanup Claude Code applies to `x-config-keyterms` (ASCII, no commas, ≤ 1024 chars).
pub fn format_keyterms(terms: &[String]) -> String {
    let mut out: Vec<String> = Vec::new();
    let mut len = 0;
    for t in terms {
        let ascii: String = t
            .replace(',', " ")
            .chars()
            .filter(|c| (' '..='~').contains(c))
            .collect();
        let clean = js::trim(&js::collapse_spaces(&ascii)).to_owned();
        if clean.is_empty() || out.contains(&clean) {
            continue;
        }
        let add = clean.len() + usize::from(!out.is_empty());
        if len + add > 1024 {
            break;
        }
        len += add;
        out.push(clean);
    }
    out.join(",")
}

pub async fn claude_transcribe(
    auth: &ClaudeAuth,
    http: &Http,
    pcm16: &[u8],
    duration_ms: i64,
    call: &Call<'_>,
) -> Result<String> {
    match claude_once(auth, http, pcm16, duration_ms, call).await {
        Err(e) if e.is("claude_http_401") => {
            auth.refresh().await?;
            claude_once(auth, http, pcm16, duration_ms, call).await
        }
        other => other,
    }
}

fn joined(finals: &[String]) -> String {
    js::trim(&js::collapse_spaces(&finals.join(" "))).to_owned()
}

async fn claude_once(
    auth: &ClaudeAuth,
    http: &Http,
    pcm16: &[u8],
    duration_ms: i64,
    call: &Call<'_>,
) -> Result<String> {
    let creds = auth.get().await?;
    let version = auth.version().await;
    let query: String = url::form_urlencoded::Serializer::new(String::new())
        .append_pair("encoding", "linear16")
        .append_pair("sample_rate", "16000")
        .append_pair("channels", "1")
        .append_pair("endpointing_ms", "300")
        .append_pair("utterance_end_ms", "1000")
        .append_pair("language", &base_language(call.language))
        .append_pair("use_conversation_engine", "true")
        .finish();
    let target = format!("{}?{query}", upstream::url(CLAUDE_VOICE_URL));
    let ws_error =
        |m: String| RelayError::new("claude_ws_error", format!("Erro no voice_stream: {m}"), 502);
    let mut request = target
        .as_str()
        .into_client_request()
        .map_err(|e| ws_error(e.to_string()))?;
    let headers = request.headers_mut();
    let header = |v: &str| HeaderValue::from_str(v).map_err(|e| ws_error(e.to_string()));
    headers.insert(
        "Authorization",
        header(&format!("Bearer {}", creds.access_token))?,
    );
    headers.insert(
        "User-Agent",
        header(&format!("claude-cli/{version} (external, cli)"))?,
    );
    headers.insert("x-app", HeaderValue::from_static("cli"));
    let keyterms = format_keyterms(call.terms);
    if !keyterms.is_empty() {
        headers.insert("x-config-keyterms", header(&keyterms)?);
    }

    let mut finals: Vec<String> = Vec::new();
    let mut interim = String::new();
    let finish = |finals: &mut Vec<String>, interim: &mut String| {
        if !interim.is_empty() {
            finals.push(std::mem::take(interim));
        }
        joined(finals)
    };
    // The safety timer starts before connecting, like the Node Promise: on expiry it resolves
    // with whatever was transcribed (possibly empty).
    let safety = tokio::time::sleep(Duration::from_millis(
        u64::try_from((duration_ms + 15_000).max(15_000)).unwrap_or(15_000),
    ));
    tokio::pin!(safety);
    let connector = http.tls.clone().map(tokio_tungstenite::Connector::Rustls);
    let connect = tokio_tungstenite::connect_async_tls_with_config(request, None, false, connector);
    let ws = tokio::select! {
        () = &mut safety => return Ok(finish(&mut finals, &mut interim)),
        r = connect => match r {
            Ok((ws, _)) => ws,
            Err(tungstenite::Error::Http(res)) => {
                let code = res.status().as_u16();
                return Err(RelayError::new(
                    format!("claude_http_{code}"),
                    format!("Claude voice_stream recusou a conexão (HTTP {code})"),
                    if code == 401 || code == 403 { 503 } else { 502 },
                ));
            }
            Err(e) => return Err(ws_error(e.to_string())),
        },
    };
    let (mut sink, mut stream) = ws.split();
    let close_sent = AtomicBool::new(false);
    let sender = async {
        sink.send(Message::text(r#"{"type":"KeepAlive"}"#)).await?;
        // Faster than real time, four 100 ms blocks every 40 ms.
        for group in pcm16.chunks(CHUNK_BYTES * 4) {
            for chunk in group.chunks(CHUNK_BYTES) {
                sink.send(Message::binary(chunk.to_vec())).await?;
            }
            tokio::time::sleep(Duration::from_millis(40)).await;
        }
        close_sent.store(true, Ordering::SeqCst);
        sink.send(Message::text(r#"{"type":"CloseStream"}"#))
            .await?;
        Ok::<_, tungstenite::Error>(sink)
    };
    tokio::pin!(sender);
    let mut sending = true;
    let mut _keep_sink = None;
    loop {
        tokio::select! {
            () = &mut safety => return Ok(finish(&mut finals, &mut interim)),
            sent = &mut sender, if sending => {
                sending = false;
                match sent {
                    Ok(sink) => _keep_sink = Some(sink),
                    Err(e) => return Err(ws_error(e.to_string())),
                }
            }
            next = stream.next() => {
                let raw = match next {
                    Some(Ok(Message::Text(t))) => t.as_str().to_owned(),
                    Some(Ok(Message::Binary(b))) => String::from_utf8_lossy(&b).into_owned(),
                    Some(Ok(Message::Close(frame))) => {
                        let (code, reason) = frame.map_or((1005, String::new()), |f| (u16::from(f.code), f.reason.as_str().to_owned()));
                        if !close_sent.load(Ordering::SeqCst) && code != 1000 {
                            return Err(RelayError::new("claude_ws_closed", format!("voice_stream fechou ({code} {reason})"), 502));
                        }
                        return Ok(finish(&mut finals, &mut interim));
                    }
                    Some(Ok(_)) => continue,
                    None | Some(Err(tungstenite::Error::ConnectionClosed | tungstenite::Error::AlreadyClosed))
                    | Some(Err(tungstenite::Error::Protocol(tungstenite::error::ProtocolError::ResetWithoutClosingHandshake))) => {
                        if !close_sent.load(Ordering::SeqCst) {
                            return Err(RelayError::new("claude_ws_closed", "voice_stream fechou (1006 )", 502));
                        }
                        return Ok(finish(&mut finals, &mut interim));
                    }
                    Some(Err(e)) => return Err(ws_error(e.to_string())),
                };
                let Ok(msg) = serde_json::from_str::<Value>(&raw) else { continue };
                let text_of = |k: &str| msg.get(k).and_then(Value::as_str).filter(|s| !s.is_empty()).map(str::to_owned);
                match msg.get("type").and_then(Value::as_str) {
                    Some("TranscriptInterim" | "TranscriptText") => {
                        if let Some(d) = text_of("data") {
                            interim = d;
                        }
                    }
                    Some("TranscriptEndpoint") => {
                        if !interim.is_empty() {
                            finals.push(std::mem::take(&mut interim));
                        }
                    }
                    Some("TranscriptError" | "error") => {
                        let what = msg
                            .get("description")
                            .or_else(|| msg.get("error_code"))
                            .or_else(|| msg.get("message"))
                            .filter(|v| !v.is_null())
                            .map_or_else(|| "erro".to_owned(), |v| v.as_str().map_or_else(|| js::stringify_string(v), str::to_owned));
                        return Err(RelayError::new("claude_transcript_error", format!("Claude: {what}"), 502));
                    }
                    _ => {}
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Gemini

pub const GEMINI_LABEL: &str = "Gemini (chave AI Studio)";

pub struct Gemini {
    pub api_key: Option<String>,
    pub model: String,
}

impl Gemini {
    pub fn new(api_key: Option<String>, model: Option<String>) -> Self {
        Self {
            api_key: api_key
                .map(|k| js::trim(&k).to_owned())
                .filter(|k| !k.is_empty()),
            model: model.unwrap_or_else(|| "gemini-flash-latest".into()),
        }
    }

    pub fn status(&self) -> Value {
        if self.api_key.is_some() {
            status(
                "gemini",
                GEMINI_LABEL,
                true,
                format!("modelo {}", self.model),
            )
        } else {
            status(
                "gemini",
                GEMINI_LABEL,
                false,
                "GEMINI_API_KEY não configurada (crie em aistudio.google.com/apikey)",
            )
        }
    }

    pub async fn transcribe(&self, http: &Http, wav: &[u8], call: &Call<'_>) -> Result<String> {
        let Some(key) = &self.api_key else {
            return Err(RelayError::new(
                "gemini_not_configured",
                "Gemini sem GEMINI_API_KEY no relay",
                503,
            ));
        };
        let model: String = url::form_urlencoded::byte_serialize(self.model.as_bytes())
            .collect::<String>()
            .replace('+', "%20");
        let model = model
            .replace("%21", "!")
            .replace("%27", "'")
            .replace("%28", "(")
            .replace("%29", ")")
            .replace("%7E", "~")
            .replace("%2A", "*");
        let url = upstream::url(&format!(
            "https://generativelanguage.googleapis.com/v1beta/models/{model}:generateContent"
        ));
        let mut prompt = vec![
            format!("Transcreva literalmente o áudio (idioma principal: {}).", call.language),
            "O falante mistura português com termos técnicos em inglês: escreva esses termos em inglês, como são escritos (ex.: plugin, fork, merge, deploy, PR, nightly).".to_owned(),
        ];
        if !call.terms.is_empty() {
            prompt.push(format!("Vocabulário esperado: {}.", call.terms.join(", ")));
        }
        prompt.push("Não traduza, não resuma, não comente. Responda apenas com o texto transcrito, com pontuação.".to_owned());
        let body = json!({
            "contents": [{ "role": "user", "parts": [
                { "text": prompt.join("\n") },
                { "inline_data": { "mime_type": "audio/wav", "data": base64::engine::general_purpose::STANDARD.encode(wav) } },
            ] }],
            "generationConfig": { "temperature": 0 },
        });
        let res = http
            .follow
            .post(url)
            .timeout(Duration::from_secs(90))
            .header("Content-Type", "application/json")
            .header("x-goog-api-key", key)
            .body(js::stringify(&body))
            .send()
            .await
            .map_err(|e| fetch_failure(&e))?;
        let code = res.status().as_u16();
        let text = res.text().await.map_err(|e| fetch_failure(&e))?;
        if !(200..300).contains(&code) {
            return Err(RelayError::new(
                format!("gemini_http_{code}"),
                format!("Gemini HTTP {code}: {}", js::utf16_prefix(&text, 300)),
                502,
            ));
        }
        let parsed: Value =
            serde_json::from_str(&text).map_err(|e| RelayError::internal(e.to_string()))?;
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
            return Err(RelayError::new(
                "gemini_empty",
                "Gemini não devolveu texto",
                502,
            ));
        }
        Ok(js::trim(&out).to_owned())
    }
}

// ---------------------------------------------------------------- Codex post-processor

pub fn correction_instructions(language: &str, terms: &[String]) -> String {
    let mut lines = vec![
        format!("Você corrige transcrições de ditado ({language}). O falante mistura português com termos técnicos em inglês."),
        "Corrija só erros evidentes de reconhecimento: termos técnicos trocados por palavras parecidas em português (ex.: \"login\" no lugar de \"plugin\"), pontuação e maiúsculas.".to_owned(),
        "Escreva termos técnicos em inglês na grafia correta. Não traduza, não reescreva o estilo, não adicione nem remova conteúdo.".to_owned(),
    ];
    if !terms.is_empty() {
        lines.push(format!(
            "Dicionário do usuário (grafia preferida): {}. Se uma palavra ou trecho soar parecido com um termo do dicionário e não fizer sentido no contexto, troque pelo termo.",
            terms.join(", ")
        ));
    }
    lines.push("Responda somente com o texto corrigido, sem aspas nem comentários.".to_owned());
    lines.join("\n")
}

pub fn plausible(raw: &str, corrected: &str) -> bool {
    if js::trim(corrected).is_empty() {
        return false;
    }
    let ratio = js::utf16_len(corrected) as f64 / js::utf16_len(raw).max(1) as f64;
    ratio > 0.6 && ratio < 1.6
}

pub struct PostProcessor {
    pub model: String,
}

impl PostProcessor {
    /// Short Codex call with the same ChatGPT login (`/backend-api/codex/responses`, SSE).
    pub async fn generate(
        &self,
        http: &Http,
        auth: &CodexAuth,
        text: &str,
        instructions: &str,
        timeout: Duration,
        model: Option<&str>,
    ) -> std::result::Result<String, String> {
        let creds = auth.get().await.map_err(|e| e.message.into_owned())?;
        let body = json!({
            "model": model.unwrap_or(&self.model),
            "instructions": instructions,
            "input": [{ "type": "message", "role": "user", "content": [{ "type": "input_text", "text": text }] }],
            "stream": true,
            "store": false,
            "reasoning": { "effort": "low" },
        });
        let send = async {
            let res = http
                .follow
                .post(upstream::url(CODEX_RESPONSES_URL))
                .header("Authorization", format!("Bearer {}", creds.access_token))
                .header("chatgpt-account-id", &creds.account_id)
                .header("originator", "codex_cli_rs")
                .header("OpenAI-Beta", "responses=experimental")
                .header("Content-Type", "application/json")
                .header("Accept", "text/event-stream")
                .body(js::stringify(&body))
                .send()
                .await
                .map_err(|_| "fetch failed".to_owned())?;
            let code = res.status().as_u16();
            if !(200..300).contains(&code) {
                return Err(format!("Codex HTTP {code}"));
            }
            res.text().await.map_err(|_| "fetch failed".to_owned())
        };
        let raw = tokio::time::timeout(timeout, send)
            .await
            .map_err(|_| "The operation was aborted due to timeout".to_owned())??;
        let mut out = String::new();
        let mut complete = false;
        for line in raw.split('\n') {
            let Some(data) = line.strip_prefix("data: ") else {
                continue;
            };
            let Ok(ev) = serde_json::from_str::<Value>(data) else {
                continue;
            };
            match ev.get("type").and_then(Value::as_str) {
                Some("response.completed") => complete = true,
                Some("response.output_text.delta") => {
                    if let Some(d) = ev.get("delta").and_then(Value::as_str) {
                        out.push_str(d);
                    }
                }
                _ => {}
            }
        }
        if !complete || js::trim(&out).is_empty() {
            return Err("Resposta incompleta do Codex".into());
        }
        Ok(js::trim(&out).to_owned())
    }

    pub async fn correct(
        &self,
        http: &Http,
        auth: &CodexAuth,
        text: &str,
        language: &str,
        terms: &[String],
    ) -> String {
        if js::trim(text).is_empty() {
            return text.to_owned();
        }
        match self
            .generate(
                http,
                auth,
                text,
                &correction_instructions(language, terms),
                Duration::from_secs(10),
                None,
            )
            .await
        {
            Ok(out) => {
                let out = out
                    .strip_prefix('"')
                    .and_then(|o| o.strip_suffix('"'))
                    .filter(|_| out.len() >= 2)
                    .map_or(out.clone(), str::to_owned);
                if !plausible(text, &out) {
                    log::warn("pós-processamento implausível; usando texto cru", None);
                    return text.to_owned();
                }
                out
            }
            Err(e) => {
                log::warn(
                    "pós-processamento falhou; usando texto cru",
                    Some(json!({ "error": e })),
                );
                text.to_owned()
            }
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn keyterms_are_cleaned_like_claude_code() {
        let terms = vec![
            "pull, request".to_owned(),
            "ação".to_owned(),
            "pull  request".to_owned(),
            "PR".to_owned(),
        ];
        assert_eq!(format_keyterms(&terms), "pull request,ao,PR");
    }

    #[test]
    fn base_language_and_plausibility() {
        assert_eq!(base_language("pt-BR"), "pt");
        assert_eq!(base_language("EN_us"), "en");
        assert_eq!(base_language(""), "pt");
        assert!(plausible("abcdefghij", "abcdefgh"));
        assert!(!plausible("abcdefghij", "ab"));
    }
}
