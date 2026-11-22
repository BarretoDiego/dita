//! Payload do QR de pareamento (contrato v2 com o app Android):
//! `dita://pair?v=2&name=<nome>&pair=<segredo 32 hex>&url=<https>&url=<...>&fp=<sha256 hex>`
//! O QR não leva o token do relay: o segredo é de uso único, expira em 10 min e só vira token
//! depois que a pessoa aprova no computador o código de 6 dígitos que aparece nos dois lados.

use percent_encoding::{utf8_percent_encode, AsciiSet, NON_ALPHANUMERIC};
use serde::Serialize;
use std::net::IpAddr;

/// Codifica tudo menos os caracteres não reservados do RFC 3986 (espaço vira %20, nunca "+").
const COMPONENT: &AsciiSet = &NON_ALPHANUMERIC.remove(b'-').remove(b'.').remove(b'_').remove(b'~');

pub fn encode(s: &str) -> String {
    utf8_percent_encode(s, COMPONENT).to_string()
}

#[derive(Serialize, Clone, Debug, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct PairUrl {
    /// "tailscale" | "lan" | "custom"
    pub kind: &'static str,
    pub url: String,
}

/// Valida uma URL personalizada: só HTTPS, com host, sem espaço. Tira a barra final.
pub fn normalize_custom_url(raw: &str) -> Result<String, String> {
    let u = raw.trim().trim_end_matches('/').to_string();
    if u.is_empty() {
        return Err("URL vazia".into());
    }
    let Some(rest) = u.strip_prefix("https://") else {
        return Err(format!("{u}: use https:// (o celular não aceita conexão sem criptografia)"));
    };
    let host = rest.split(['/', '?', '#']).next().unwrap_or("");
    if host.is_empty() || host.starts_with(':') || u.chars().any(|c| c.is_whitespace()) || rest.contains(['?', '#']) {
        return Err(format!("{u}: URL inválida"));
    }
    Ok(u)
}

/// Ordem do contrato: Tailscale primeiro, depois a rede local, depois as personalizadas.
pub fn collect_urls(tailscale: Option<&str>, lan_ips: &[IpAddr], lan_port: Option<u16>, custom: &[String]) -> Vec<PairUrl> {
    let mut out: Vec<PairUrl> = Vec::new();
    let mut push = |kind: &'static str, url: String| {
        if !out.iter().any(|p| p.url == url) {
            out.push(PairUrl { kind, url });
        }
    };
    if let Some(ts) = tailscale {
        push("tailscale", ts.trim_end_matches('/').to_string());
    }
    if let Some(port) = lan_port {
        for ip in lan_ips {
            let host = match ip {
                IpAddr::V4(v4) => v4.to_string(),
                IpAddr::V6(v6) => format!("[{v6}]"),
            };
            push("lan", format!("https://{host}:{port}"));
        }
    }
    for c in custom {
        if let Ok(u) = normalize_custom_url(c) {
            push("custom", u);
        }
    }
    out
}

/// Monta o texto do QR. `fp` só entra quando a rede local (certificado próprio) está ligada.
pub fn build_uri(name: &str, secret: &str, urls: &[PairUrl], fp: Option<&str>) -> String {
    let mut s = format!("dita://pair?v=2&name={}&pair={}", encode(name), encode(secret));
    for u in urls {
        s.push_str("&url=");
        s.push_str(&encode(&u.url));
    }
    if let Some(fp) = fp {
        s.push_str("&fp=");
        s.push_str(&fp.replace(':', "").to_lowercase());
    }
    s
}

/// QR em SVG (para a tela) com as cores da marca.
pub fn qr_svg(text: &str) -> Result<String, String> {
    let code = qrcode::QrCode::with_error_correction_level(text.as_bytes(), qrcode::EcLevel::M).map_err(|e| e.to_string())?;
    Ok(code
        .render::<qrcode::render::svg::Color>()
        .min_dimensions(320, 320)
        .quiet_zone(true)
        .dark_color(qrcode::render::svg::Color("#14213D"))
        .light_color(qrcode::render::svg::Color("#FFFFFF"))
        .build())
}

/// QR em PNG (preto no branco, o melhor para câmeras).
pub fn qr_png(text: &str, path: &std::path::Path) -> Result<(), String> {
    let code = qrcode::QrCode::with_error_correction_level(text.as_bytes(), qrcode::EcLevel::M).map_err(|e| e.to_string())?;
    let img = code.render::<image::Luma<u8>>().min_dimensions(512, 512).quiet_zone(true).build();
    img.save(path).map_err(|e| e.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn codifica_componentes() {
        assert_eq!(encode("Mac do Diego"), "Mac%20do%20Diego");
        assert_eq!(encode("https://a.b.ts.net:8460"), "https%3A%2F%2Fa.b.ts.net%3A8460");
        assert_eq!(encode("João & cia+1"), "Jo%C3%A3o%20%26%20cia%2B1");
        assert_eq!(encode("a-b_c.d~e"), "a-b_c.d~e");
    }

    #[test]
    fn urls_em_ordem_sem_repetir() {
        let ips: Vec<IpAddr> = vec!["192.168.0.12".parse().unwrap(), "10.0.0.5".parse().unwrap()];
        let urls = collect_urls(
            Some("https://mac.tail123.ts.net:8460/"),
            &ips,
            Some(3141),
            &["https://dita.exemplo.com/".into(), "http://inseguro.com".into(), "https://dita.exemplo.com".into()],
        );
        let got: Vec<(&str, &str)> = urls.iter().map(|u| (u.kind, u.url.as_str())).collect();
        assert_eq!(
            got,
            vec![
                ("tailscale", "https://mac.tail123.ts.net:8460"),
                ("lan", "https://192.168.0.12:3141"),
                ("lan", "https://10.0.0.5:3141"),
                ("custom", "https://dita.exemplo.com"),
            ]
        );
        assert!(collect_urls(None, &ips, None, &[]).is_empty(), "LAN desligada não entra");
    }

    #[test]
    fn payload_do_contrato() {
        let urls = vec![
            PairUrl { kind: "tailscale", url: "https://mac.tail123.ts.net:8460".into() },
            PairUrl { kind: "lan", url: "https://192.168.0.12:3141".into() },
        ];
        let fp = "AB:CD:".to_string() + &"0".repeat(60);
        let uri = build_uri("Mac do Diego", "00112233445566778899aabbccddeeff", &urls, Some(&fp));
        assert_eq!(
            uri,
            format!(
                "dita://pair?v=2&name=Mac%20do%20Diego&pair=00112233445566778899aabbccddeeff&url=https%3A%2F%2Fmac.tail123.ts.net%3A8460&url=https%3A%2F%2F192.168.0.12%3A3141&fp=abcd{}",
                "0".repeat(60)
            )
        );
        let no_fp = build_uri("PC", "t", &urls[..1], None);
        assert!(!no_fp.contains("fp="));
        assert!(!uri.contains("token="), "v2: o token nunca vai no QR");
        assert!(qr_svg(&uri).unwrap().starts_with("<?xml"));
    }

    #[test]
    fn valida_url_personalizada() {
        assert_eq!(normalize_custom_url(" https://x.com/dita/ ").unwrap(), "https://x.com/dita");
        assert!(normalize_custom_url("http://x.com").is_err());
        assert!(normalize_custom_url("https://").is_err());
        assert!(normalize_custom_url("https://x .com").is_err());
        assert!(normalize_custom_url("https://x.com/?a=1").is_err());
    }
}
