//! Smoke test local do Dita Desktop sem janela:
//! gera o certificado da rede local (rcgen), sobe o relay com HTTP + TLS **só em 127.0.0.1**,
//! cria um segredo de pareamento pela API local, monta o QR v2 e salva o PNG.
//! Uso: cargo run --example smoke -- <pasta-de-trabalho> [pasta-do-relay]
//! Deixa o relay rodando até existir <pasta>/stop; escreve <pasta>/smoke.json (0600) para o curl.

use dita_desktop_lib::{build_env, config::Config, detect, pairing, relay, relay_api::Api, secrets, tls};
use std::net::TcpListener;
use std::path::PathBuf;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};

fn free_port() -> u16 {
    TcpListener::bind("127.0.0.1:0").unwrap().local_addr().unwrap().port()
}

fn main() {
    let mut args = std::env::args().skip(1);
    let work = PathBuf::from(args.next().expect("pasta de trabalho"));
    let relay_dir = args
        .next()
        .map(PathBuf::from)
        .or_else(|| relay::resolve_relay_dir("", None))
        .expect("pasta do relay");
    std::fs::create_dir_all(&work).unwrap();

    let cfg = Config {
        token: secrets::generate_token(),
        device_name: "Mac de teste (smoke)".into(),
        relay_port: free_port(),
        lan_enabled: true,
        lan_port: free_port(),
        ..Default::default()
    };
    let ip: std::net::IpAddr = "127.0.0.1".parse().unwrap();
    let cert = tls::ensure(&work, "Dita Desktop (smoke)", &["localhost".into()], &[ip]).unwrap();
    let path_env = detect::augmented_path();
    let (check, node) = detect::detect_node("", &path_env);
    let node = node.unwrap_or_else(|| panic!("node: {}", check.detail));
    let mut env = build_env(&cfg, &work, Some(&cert), "127.0.0.1", &path_env, None);
    // sem credenciais reais no teste
    for (k, v) in [
        ("VOICE_CODEX_HOME", work.join("codex").display().to_string()),
        ("VOICE_CLAUDE_CONFIG_DIR", work.join("claude").display().to_string()),
        ("VOICE_CLAUDE_KEYCHAIN", "off".into()),
    ] {
        env.push((k.into(), v));
    }
    let shared: relay::Shared = Arc::new(Mutex::new(relay::Inner::default()));
    let sink: relay::LogSink = Arc::new(|l| println!("relay | {l}"));
    relay::start(&shared, relay::LaunchSpec { node: node.path, node_flag: node.flag, relay_dir, env, secrets: vec![cfg.token.clone()] }, sink).unwrap();

    let api = Api { port: cfg.relay_port, token: cfg.token.clone() };
    let t = Instant::now();
    while !api.healthy() {
        assert!(t.elapsed() < Duration::from_secs(15), "relay não subiu");
        std::thread::sleep(Duration::from_millis(100));
    }
    let secret = api.create_secret().unwrap();
    let urls = pairing::collect_urls(None, &[ip], Some(cfg.lan_port), &[]);
    let uri = pairing::build_uri(&cfg.device_name, &secret.secret, &urls, Some(&cert.fingerprint));
    let png = work.join("pair-qr.png");
    pairing::qr_png(&uri, &png).unwrap();
    std::fs::write(work.join("pair-qr.svg"), pairing::qr_svg(&uri).unwrap()).unwrap();
    let info = serde_json::json!({
        "httpPort": cfg.relay_port, "tlsPort": cfg.lan_port, "fingerprint": cert.fingerprint,
        "cert": cert.cert_path, "secret": secret.secret, "masterToken": cfg.token, "uri": uri,
    });
    dita_desktop_lib::config::write_private(&work.join("smoke.json"), info.to_string().as_bytes()).unwrap();
    println!("smoke | QR: {}", png.display());
    println!("smoke | URI: {}", secrets::mask_secrets(&uri, &[]));
    println!("smoke | https://127.0.0.1:{} fp={}", cfg.lan_port, cert.fingerprint);
    println!("smoke | pronto");

    // aprova automaticamente o primeiro pedido (no app, é a pessoa que aprova vendo o código)
    let stop = work.join("stop");
    let t = Instant::now();
    while !stop.exists() && t.elapsed() < Duration::from_secs(120) {
        if let Ok(list) = api.pending() {
            for r in list {
                println!("smoke | pedido de \"{}\" código {} → aprovando", r.device, r.code);
                api.decide(&r.request_id, true).unwrap();
            }
        }
        std::thread::sleep(Duration::from_millis(300));
    }
    let devices = api.devices().unwrap_or_default();
    println!("smoke | aparelhos: {:?}", devices.iter().map(|d| d.name.as_str()).collect::<Vec<_>>());
    relay::stop(&shared);
    println!("smoke | relay parado");
}
