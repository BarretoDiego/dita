//! Voice core (relay/src/core/index.ts): providers, transcription pipeline and rewrite dispatch.

use std::{
    sync::{
        Arc,
        atomic::{AtomicUsize, Ordering},
    },
    time::{Duration, Instant},
};

use serde_json::{Value, json};

use crate::{
    acp, audio,
    complete::{CompleteInput, CompleteResult, Completer},
    credentials::{ClaudeAuth, CodexAuth},
    dictionary::{self, Dictionary},
    error::{RelayError, Result},
    js,
    local::Local,
    log,
    providers::{self, Call, Gemini, PostProcessor},
    rewrite::{self, RewriteInput, WritingConfig},
    upstream::Http,
};

pub const PROVIDERS: [&str; 4] = ["chatgpt", "claude", "gemini", "local"];

pub struct Config {
    pub writing: WritingConfig,
    pub writing_file: Option<String>,
    pub codex_home: Option<String>,
    pub claude_config_dir: Option<String>,
    pub claude_keychain: bool,
    pub gemini_api_key: Option<String>,
    pub gemini_model: Option<String>,
    pub complete_gemini_model: Option<String>,
    pub complete_local_model: Option<String>,
    pub local_model_path: Option<String>,
    pub ffmpeg_bin: Option<String>,
    pub default_language: String,
    pub dictionary: Vec<String>,
    pub postprocess_model: Option<String>,
    pub postprocess_enabled: bool,
    pub disabled: Vec<String>,
}

pub struct Core {
    pub http: Http,
    enabled: Vec<&'static str>,
    disabled: Vec<String>,
    pub codex: Arc<CodexAuth>,
    claude: Arc<ClaudeAuth>,
    gemini: Gemini,
    completer: Completer,
    local: Arc<Local>,
    writer: PostProcessor,
    server_dict: Dictionary,
    default_language: String,
    ffmpeg: String,
    postprocess_enabled: bool,
    writing: WritingConfig,
    writing_file: Option<String>,
    postprocess_model: Option<String>,
    claude_config_dir: Option<String>,
    active: AtomicUsize,
}

pub struct TranscribeInput {
    pub audio: Vec<u8>,
    pub provider: String,
    pub language: Option<String>,
    pub dictionary: Vec<String>,
    pub postprocess: bool,
}

struct Slot<'a>(&'a AtomicUsize);

impl Drop for Slot<'_> {
    fn drop(&mut self) {
        self.0.fetch_sub(1, Ordering::SeqCst);
    }
}

impl Core {
    pub fn new(cfg: Config, http: Http) -> Self {
        let enabled = PROVIDERS
            .iter()
            .copied()
            .filter(|p| !cfg.disabled.iter().any(|d| d == p))
            .collect();
        Self {
            enabled,
            disabled: cfg.disabled,
            codex: Arc::new(CodexAuth::new(cfg.codex_home)),
            claude: Arc::new(ClaudeAuth::new(
                cfg.claude_config_dir.clone(),
                cfg.claude_keychain,
            )),
            gemini: Gemini::new(cfg.gemini_api_key.clone(), cfg.gemini_model),
            completer: Completer::new(
                cfg.gemini_api_key,
                cfg.complete_gemini_model,
                cfg.writing.ollama_url.clone(),
                cfg.complete_local_model,
            ),
            local: Arc::new(Local::new(cfg.local_model_path)),
            writer: PostProcessor {
                model: cfg
                    .postprocess_model
                    .clone()
                    .unwrap_or_else(|| "gpt-6-luna".into()),
            },
            server_dict: dictionary::parse(&cfg.dictionary),
            default_language: cfg.default_language,
            ffmpeg: cfg.ffmpeg_bin.unwrap_or_else(|| "ffmpeg".into()),
            postprocess_enabled: cfg.postprocess_enabled,
            writing: cfg.writing,
            writing_file: cfg.writing_file,
            postprocess_model: cfg.postprocess_model,
            claude_config_dir: cfg.claude_config_dir,
            active: AtomicUsize::new(0),
            http,
        }
    }

    pub async fn providers(&self) -> Value {
        let mut out = Vec::new();
        for id in &self.enabled {
            out.push(match *id {
                "chatgpt" => providers::chatgpt_status(&self.codex).await,
                "claude" => providers::claude_status(&self.claude).await,
                "gemini" => self.gemini.status(),
                _ => self.local.status().await,
            });
        }
        Value::Array(out)
    }

    pub async fn transcribe(&self, input: TranscribeInput) -> Result<Value> {
        let started = Instant::now();
        let Some(provider) = self.enabled.iter().copied().find(|p| *p == input.provider) else {
            return Err(RelayError::new(
                "unknown_provider",
                format!("Provider indisponível: {}", input.provider),
                400,
            ));
        };
        let language = input.language.filter(|l| !l.is_empty()).unwrap_or_else(|| {
            if self.default_language.is_empty() {
                "pt-BR".into()
            } else {
                self.default_language.clone()
            }
        });
        let client = dictionary::parse(&input.dictionary);
        let dict = dictionary::merge(&[&self.server_dict, &client]);
        let audio = audio::normalize(input.audio, &self.ffmpeg).await?;
        let call = Call {
            language: &language,
            terms: &dict.terms,
        };
        let raw = match provider {
            "chatgpt" => {
                providers::chatgpt_transcribe(&self.http, &self.codex, &audio.wav, &call).await?
            }
            "claude" => {
                providers::claude_transcribe(
                    &self.claude,
                    &self.http,
                    &audio.pcm16,
                    audio.duration_ms,
                    &call,
                )
                .await?
            }
            "gemini" => {
                self.gemini
                    .transcribe(&self.http, &audio.wav, &call)
                    .await?
            }
            _ => {
                self.local
                    .transcribe(
                        &audio.pcm16,
                        &providers::base_language(&language),
                        &dict.terms,
                    )
                    .await?
            }
        };
        let mut text = dictionary::apply(&raw, &dict.replacements);
        // The local engine exists so text stays home: it never goes to the cloud corrector.
        let want_post = input.postprocess && self.postprocess_enabled && provider != "local";
        if want_post && !text.is_empty() {
            let corrected = self
                .writer
                .correct(&self.http, &self.codex, &text, &language, &dict.terms)
                .await;
            text = dictionary::apply(&corrected, &dict.replacements);
        }
        let elapsed = started.elapsed().as_millis() as u64;
        log::info(
            "transcrição",
            Some(
                json!({ "provider": provider, "audioMs": audio.duration_ms, "elapsedMs": elapsed, "postprocessed": want_post, "chars": js::utf16_len(&text) }),
            ),
        );
        Ok(json!({
            "text": text,
            "raw": raw,
            "provider": provider,
            "language": language,
            "postprocessed": want_post,
            "audioMs": audio.duration_ms,
            "elapsedMs": elapsed,
        }))
    }

    async fn writing_config(&self) -> Result<WritingConfig> {
        rewrite::read_config(&self.writing, self.writing_file.as_deref()).await
    }

    fn limit(&self) -> Result<Slot<'_>> {
        if self.active.fetch_add(1, Ordering::SeqCst) >= 4 {
            self.active.fetch_sub(1, Ordering::SeqCst);
            return Err(RelayError::new(
                "writing_busy",
                "Há outras reescritas em andamento. Tente novamente.",
                429,
            ));
        }
        Ok(Slot(&self.active))
    }

    fn resolve_agent(requested: &str, cfg: &WritingConfig) -> String {
        if requested == "server" {
            cfg.default_agent
                .clone()
                .filter(|a| !a.is_empty())
                .unwrap_or_else(|| "ollama".into())
        } else {
            requested.to_owned()
        }
    }

    pub async fn writing_models(&self, requested: &str) -> Result<Value> {
        let cfg = self.writing_config().await?;
        let agent = Self::resolve_agent(requested, &cfg);
        if !rewrite::is_agent(&agent) {
            return Err(RelayError::new("invalid_agent", "Agente desconhecido", 400));
        }
        let _slot = self.limit()?;
        let codex_model = self.postprocess_model.as_deref();
        if matches!(agent.as_str(), "codex-acp" | "claude-acp" | "opencode") {
            let selected = rewrite::selected_model(&agent, &cfg, codex_model);
            let (mut catalog, _) = acp::session(
                &agent,
                &self.codex,
                self.claude_config_dir.as_deref(),
                None,
                &cfg,
            )
            .await?;
            if !selected.is_empty() {
                catalog["selected"] = Value::from(selected);
            }
            return Ok(catalog);
        }
        rewrite::discover(
            &self.http,
            &agent,
            &cfg,
            &self.codex.codex_home,
            codex_model,
        )
        .await
    }

    pub async fn rewrite(&self, input: RewriteInput) -> Result<String> {
        let cfg = self.writing_config().await?;
        if !cfg.enabled {
            return Err(RelayError::new(
                "rewrite_disabled",
                "Reescrita desligada no relay",
                503,
            ));
        }
        let agent = Self::resolve_agent(&input.agent, &cfg);
        let instructions = rewrite::instructions(&input.tone);
        let chosen = input.model.clone().unwrap_or_else(|| {
            rewrite::selected_model(&agent, &cfg, self.postprocess_model.as_deref())
        });
        if rewrite::is_http_writer(&agent) {
            let _slot = self.limit()?;
            return rewrite::model_rewrite(
                &self.http,
                &agent,
                &cfg,
                &input.text,
                &instructions,
                Some(&chosen),
            )
            .await;
        }
        if matches!(agent.as_str(), "codex-acp" | "claude-acp" | "opencode") {
            let _slot = self.limit()?;
            let turn = acp::Turn {
                text: &input.text,
                instructions: &instructions,
                model: Some(chosen.as_str()).filter(|m| !m.is_empty()),
            };
            return acp::session(
                &agent,
                &self.codex,
                self.claude_config_dir.as_deref(),
                Some(turn),
                &cfg,
            )
            .await
            .map(|(_, out)| out);
        }
        let provider = if agent == "codex" {
            "chatgpt"
        } else {
            "claude"
        };
        if self.disabled.iter().any(|d| d == provider) {
            return Err(RelayError::new(
                "agent_disabled",
                "Este agente está desligado no relay",
                503,
            ));
        }
        let output = if agent == "codex" {
            let model = Some(chosen.as_str()).filter(|m| !m.is_empty());
            self.writer
                .generate(
                    &self.http,
                    &self.codex,
                    &input.text,
                    &instructions,
                    Duration::from_secs(45),
                    model,
                )
                .await
                .map_err(|_| None)
        } else {
            rewrite::claude_rewrite(
                &input.text,
                &instructions,
                self.claude_config_dir.as_deref(),
                &chosen,
            )
            .await
            .map_err(|e| e.is("claude_subscription").then_some(e))
        };
        match output {
            Ok(out) if !out.is_empty() && js::utf16_len(&out) <= 8000 => Ok(out),
            Err(Some(subscription)) => Err(subscription),
            _ => Err(RelayError::new(
                "rewrite_failed",
                format!(
                    "O {} não concluiu a reescrita. Confira o login e o limite da assinatura no relay ou tente o outro agente.",
                    if agent == "codex" { "Codex" } else { "Claude" }
                ),
                503,
            )),
        }
    }

    pub async fn complete(&self, input: &CompleteInput) -> Result<CompleteResult> {
        self.completer
            .complete(&self.http, &self.codex, &self.writer, input)
            .await
    }

    pub async fn dispose(&self) {
        self.local.dispose().await;
    }
}
