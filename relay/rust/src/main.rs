//! Dita relay in Rust: drop-in replacement for `node src/server.ts` (same env, files, routes).

mod acp;
mod audio;
mod clip_network;
mod clips;
mod complete;
mod core;
mod credentials;
mod dictionary;
mod error;
mod http;
mod js;
mod local;
mod log;
mod pairing;
mod proc;
mod profile;
mod providers;
mod rewrite;
mod search;
mod server;
mod sticker;
mod tailnet;
mod upstream;

use std::{path::PathBuf, sync::Arc, time::Duration};

use hyper_util::server::graceful::GracefulShutdown;
use serde_json::json;
use tokio::{io::AsyncReadExt, sync::watch};

fn var(name: &str) -> Option<String> {
    std::env::var(name).ok()
}

/// `env.X || undefined`
fn nonempty(name: &str) -> Option<String> {
    var(name).filter(|v| !v.is_empty())
}

fn list(name: &str) -> Vec<String> {
    var(name)
        .unwrap_or_default()
        .split([',', '\n'])
        .map(|s| js::trim(s).to_owned())
        .filter(|s| !s.is_empty())
        .collect()
}

fn port(raw: Option<String>, default: u16) -> Option<u16> {
    match raw {
        None => Some(default),
        Some(v) => {
            let n = js::number(&v);
            (n.is_finite() && n.fract() == 0.0 && (0.0..=65535.0).contains(&n)).then_some(n as u16)
        }
    }
}

fn fail(msg: &str, data: Option<serde_json::Value>) -> ! {
    log::error(msg, data);
    std::process::exit(1);
}

async fn shutdown_signal(exit_with_parent: bool) -> &'static str {
    let parent = async {
        if !exit_with_parent {
            return std::future::pending::<()>().await;
        }
        // Inside Dita Desktop: when the app dies (stdin closes) the relay exits too.
        let mut stdin = tokio::io::stdin();
        let mut buf = [0_u8; 1024];
        while let Ok(n) = stdin.read(&mut buf).await {
            if n == 0 {
                break;
            }
        }
    };
    let mut term = tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()).ok();
    let terminate = async {
        match term.as_mut() {
            Some(t) => {
                t.recv().await;
            }
            None => std::future::pending().await,
        }
    };
    tokio::select! {
        () = terminate => "SIGTERM",
        _ = tokio::signal::ctrl_c() => "SIGINT",
        () = parent => "parent-exit",
    }
}

#[tokio::main]
async fn main() {
    if std::env::args_os()
        .nth(1)
        .is_some_and(|arg| arg == "--version")
    {
        println!("dita-relay {}", env!("CARGO_PKG_VERSION"));
        return;
    }
    let _ = rustls::crypto::ring::default_provider().install_default();
    let token = var("VOICE_RELAY_TOKEN").unwrap_or_default();
    if js::utf16_len(&token) < 24 {
        fail(
            "VOICE_RELAY_TOKEN ausente ou curto (mínimo 24 caracteres)",
            None,
        );
    }
    let version = env!("CARGO_PKG_VERSION").to_owned();
    let http_client = upstream::Http::new();
    let writing = rewrite::WritingConfig {
        enabled: var("DITA_REWRITE_ENABLED").as_deref() != Some("off"),
        default_agent: None,
        models: None,
        provider_keys: vec![
            ("openrouter".into(), var("OPENROUTER_API_KEY")),
            ("openai".into(), var("OPENAI_API_KEY")),
            ("anthropic".into(), var("ANTHROPIC_API_KEY")),
        ],
        ollama_url: var("DITA_OLLAMA_URL"),
        ollama_model: var("DITA_OLLAMA_MODEL"),
        api_url: var("DITA_REWRITE_API_BASE"),
        api_model: var("DITA_REWRITE_API_MODEL"),
        api_key: var("DITA_REWRITE_API_KEY"),
        api_key_base: Some(
            nonempty("DITA_REWRITE_API_KEY_BASE")
                .or_else(|| nonempty("DITA_REWRITE_API_BASE"))
                .unwrap_or_default(),
        ),
    };
    let core = core::Core::new(
        core::Config {
            writing,
            writing_file: nonempty("DITA_WRITING_FILE"),
            codex_home: var("VOICE_CODEX_HOME"),
            claude_config_dir: var("VOICE_CLAUDE_CONFIG_DIR"),
            claude_keychain: var("VOICE_CLAUDE_KEYCHAIN").as_deref() != Some("off"),
            gemini_api_key: var("GEMINI_API_KEY"),
            gemini_model: var("GEMINI_MODEL"),
            complete_gemini_model: var("DITA_COMPLETE_GEMINI_MODEL"),
            complete_local_model: var("DITA_COMPLETE_LOCAL_MODEL"),
            local_model_path: var("LOCAL_MODEL_PATH"),
            ffmpeg_bin: var("VOICE_FFMPEG_BIN"),
            default_language: var("VOICE_DEFAULT_LANGUAGE").unwrap_or_else(|| "pt-BR".into()),
            dictionary: list("VOICE_DICTIONARY"),
            postprocess_model: var("VOICE_POSTPROCESS_MODEL"),
            postprocess_enabled: var("VOICE_POSTPROCESS").as_deref() != Some("off"),
            disabled: list("VOICE_DISABLED_PROVIDERS")
                .into_iter()
                .filter(|p| core::PROVIDERS.contains(&p.as_str()))
                .collect(),
        },
        http_client.clone(),
    );

    let (stop_tx, stop_rx) = watch::channel(false);
    let clips = (var("VOICE_RELAY_CLIPS").as_deref() != Some("off"))
        .then(|| Arc::new(clips::ClipBox::new()));
    if let (Some(clips), Some(peer), Some(peer_token)) = (
        &clips,
        nonempty("DITA_CLIP_PEER_URL"),
        nonempty("DITA_CLIP_PEER_TOKEN"),
    ) {
        match clip_network::validate(&peer, &peer_token) {
            Some(url) => clip_network::spawn(
                Arc::clone(clips),
                url,
                peer_token,
                http_client.clone(),
                stop_rx.clone(),
            ),
            None => log::warn(
                "Confira o endereço HTTPS do vínculo da área de transferência.",
                None,
            ),
        }
    }
    let resolver: pairing::Resolver = Arc::new(|ip| Box::pin(tailnet::resolve_android(ip)));
    let app = Arc::new(http::App {
        master: token,
        pair_name: nonempty("VOICE_RELAY_NAME").unwrap_or_else(js::hostname),
        version: version.clone(),
        ffmpeg_bin: var("VOICE_FFMPEG_BIN"),
        pairing: (var("VOICE_RELAY_PAIRING").as_deref() != Some("off")).then(|| {
            Arc::new(pairing::Pairing::new(
                nonempty("VOICE_RELAY_DEVICES_FILE").map(PathBuf::from),
                Some(resolver),
            ))
        }),
        profile: profile::ProfileStore::open(
            nonempty("VOICE_RELAY_PROFILE_FILE").map(PathBuf::from),
        )
        .await,
        clips,
        search: (var("VOICE_RELAY_SEARCH").as_deref() != Some("off"))
            .then(|| Arc::new(search::Search::new(http_client.clone()))),
        core,
        claim_limit: pairing::RateLimiter::new(10, 60_000),
        poll_limit: pairing::RateLimiter::new(90, 60_000),
        shutdown: stop_rx.clone(),
    });

    let host = var("VOICE_RELAY_HOST").unwrap_or_else(|| "127.0.0.1".into());
    let Some(http_port) = port(var("VOICE_RELAY_PORT"), 3140) else {
        fail(
            "não consegui abrir a porta",
            Some(json!({ "error": "VOICE_RELAY_PORT inválida" })),
        );
    };
    let tls = match (
        nonempty("VOICE_RELAY_TLS_CERT"),
        nonempty("VOICE_RELAY_TLS_KEY"),
    ) {
        (None, None) => None,
        (Some(cert), Some(key)) => match server::tls_acceptor(cert.as_ref(), key.as_ref()) {
            Ok(acceptor) => {
                let tls_host = nonempty("VOICE_RELAY_TLS_HOST").unwrap_or_else(|| "0.0.0.0".into());
                let Some(tls_port) = port(var("VOICE_RELAY_TLS_PORT"), 3141) else {
                    fail(
                        "não consegui abrir a porta",
                        Some(json!({ "error": "VOICE_RELAY_TLS_PORT inválida" })),
                    );
                };
                Some((acceptor, tls_host, tls_port))
            }
            Err(e) => fail(
                "não consegui ler o certificado TLS",
                Some(json!({ "error": e })),
            ),
        },
        _ => fail(
            "TLS pede VOICE_RELAY_TLS_CERT e VOICE_RELAY_TLS_KEY juntos",
            None,
        ),
    };
    let listener = match server::bind(&host, http_port).await {
        Ok(l) => l,
        Err(e) => fail(
            "não consegui abrir a porta",
            Some(json!({ "error": e.to_string() })),
        ),
    };
    let tls_listener = match &tls {
        Some((acceptor, tls_host, tls_port)) => match server::bind(tls_host, *tls_port).await {
            Ok(l) => Some((l, acceptor.clone(), tls_host.clone())),
            Err(e) => fail(
                "não consegui abrir a porta",
                Some(json!({ "error": e.to_string() })),
            ),
        },
        None => None,
    };
    let graceful = Arc::new(GracefulShutdown::new());
    let mut listeners = Vec::new();
    let bound = server::describe(listener.local_addr().ok());
    listeners.push(tokio::spawn(server::serve(
        listener,
        None,
        Arc::clone(&app),
        stop_rx.clone(),
        Arc::clone(&graceful),
    )));
    log::info(
        "voice-relay ouvindo",
        Some(json!({ "host": host, "port": bound, "version": version })),
    );
    if let Some((l, acceptor, tls_host)) = tls_listener {
        let tls_bound = server::describe(l.local_addr().ok());
        listeners.push(tokio::spawn(server::serve(
            l,
            Some(acceptor),
            Arc::clone(&app),
            stop_rx.clone(),
            Arc::clone(&graceful),
        )));
        log::info(
            "voice-relay TLS ouvindo",
            Some(json!({ "host": tls_host, "port": tls_bound })),
        );
    }

    let signal = shutdown_signal(var("VOICE_RELAY_EXIT_WITH_PARENT").as_deref() == Some("1")).await;
    log::info("encerrando", Some(json!({ "signal": signal })));
    let _ = stop_tx.send(true);
    for l in listeners {
        let _ = l.await;
    }
    let _ = tokio::time::timeout(Duration::from_secs(5), async {
        if let Ok(graceful) = Arc::try_unwrap(graceful) {
            graceful.shutdown().await;
        }
        app.core.dispose().await;
    })
    .await;
    std::process::exit(0);
}
