//! Tailscale: estado (só leitura, `tailscale status --json`) e o `tailscale serve` para HTTPS na tailnet.

use crate::detect;
use serde::Serialize;
use std::path::Path;
use std::time::Duration;

#[derive(Serialize, Clone, Debug, Default, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct TsStatus {
    pub installed: bool,
    pub cli_path: Option<String>,
    /// "Running", "NeedsLogin", "Stopped", "NoState"...
    pub backend_state: String,
    pub logged_in: bool,
    pub running: bool,
    /// Nome DNS desta máquina na tailnet, sem o ponto final.
    pub dns_name: Option<String>,
    pub tailnet: Option<String>,
    /// Certificados HTTPS habilitados na tailnet (necessário para o `tailscale serve --https`).
    pub https_enabled: bool,
    pub auth_url: Option<String>,
    pub error: Option<String>,
}

/// Interpreta o JSON do `tailscale status --json`.
pub fn parse_status(json: &str) -> Result<TsStatus, String> {
    let v: serde_json::Value = serde_json::from_str(json).map_err(|e| format!("status ilegível: {e}"))?;
    let state = v.get("BackendState").and_then(|s| s.as_str()).unwrap_or("").to_string();
    let dns = v
        .get("Self")
        .and_then(|s| s.get("DNSName"))
        .and_then(|s| s.as_str())
        .map(|s| s.trim_end_matches('.').to_string())
        .filter(|s| !s.is_empty());
    let certs = v.get("CertDomains").and_then(|c| c.as_array()).map(|a| !a.is_empty()).unwrap_or(false);
    let tailnet = v
        .get("CurrentTailnet")
        .and_then(|t| t.get("MagicDNSSuffix"))
        .or_else(|| v.get("MagicDNSSuffix"))
        .and_then(|s| s.as_str())
        .map(|s| s.trim_end_matches('.').to_string())
        .filter(|s| !s.is_empty());
    let auth_url = v.get("AuthURL").and_then(|s| s.as_str()).filter(|s| s.starts_with("https://")).map(String::from);
    Ok(TsStatus {
        installed: true,
        cli_path: None,
        logged_in: !matches!(state.as_str(), "NeedsLogin" | "NoState" | ""),
        running: state == "Running",
        backend_state: state,
        dns_name: dns,
        tailnet,
        https_enabled: certs,
        auth_url,
        error: None,
    })
}

/// URL HTTPS da tailnet para o `tailscale serve` nesta porta.
pub fn serve_url(st: &TsStatus, port: u16) -> Option<String> {
    let dns = st.dns_name.as_ref()?;
    if !st.running || !dns.ends_with(".ts.net") {
        return None;
    }
    Some(if port == 443 { format!("https://{dns}") } else { format!("https://{dns}:{port}") })
}

/// Só a raiz HTTPS deste nome e porta encaminhada ao relay é um endereço do Dita.
fn route_is_published(config: &serde_json::Value, dns: &str, port: u16, relay: u16) -> Result<bool, String> {
    let host = format!("{dns}:{port}");
    let tcp = &config["TCP"][port.to_string()];
    if config["AllowFunnel"][&host].as_bool() == Some(true) {
        return Err(format!("A porta {port} tem Funnel público. Escolha uma porta privada para o Dita."));
    }
    if !tcp.is_null() && tcp["HTTPS"].as_bool() != Some(true) {
        return Err(format!("A porta {port} da Tailscale já está em uso por outro serviço."));
    }
    let handler = &config["Web"][&host]["Handlers"]["/"];
    if handler.is_null() {
        return Ok(false);
    }
    let target = format!("http://127.0.0.1:{relay}");
    if handler["Proxy"].as_str().map(|s| s.trim_end_matches('/')) != Some(target.as_str()) {
        return Err(format!("A rota HTTPS na porta {port} já aponta para outro destino. Escolha outra porta para o Dita."));
    }
    Ok(!tcp.is_null())
}

/// Consulta ao daemon; um nome MagicDNS sozinho não confirma que o Serve publicou a rota.
pub fn published_url(st: &TsStatus, port: u16, relay: u16, path_env: &str) -> Result<Option<String>, String> {
    if let Some(error) = &st.error { return Err(error.clone()); }
    let cli = st.cli_path.as_deref().ok_or("Tailscale não instalada neste computador.")?;
    if !st.running {
        return Err(match st.backend_state.as_str() {
            "NeedsLogin" => "Entre na sua conta na aba Tailscale.",
            "NeedsMachineAuth" => "Autorize este computador no painel da Tailscale.",
            "Stopped" => "A Tailscale está desligada neste computador.",
            _ => "Aguardando a conexão deste computador com a Tailscale.",
        }.into());
    }
    if !st.https_enabled { return Err("Ative os certificados HTTPS no painel DNS da Tailscale.".into()); }
    let url = serve_url(st, port).ok_or("O endereço MagicDNS deste computador ainda não está disponível.")?;
    let result = detect::run(cli, &["serve", "status", "--json"], path_env, Duration::from_secs(5))
        .ok_or("A consulta ao Tailscale Serve expirou.")?;
    if !result.ok { return Err(explain_serve_error(&result.stderr)); }
    let config = serde_json::from_str(&result.stdout).map_err(|_| "O Tailscale Serve retornou um estado ilegível.")?;
    Ok(route_is_published(&config, st.dns_name.as_deref().unwrap_or_default(), port, relay)?.then_some(url))
}

pub fn status(path_env: &str) -> TsStatus {
    let Some(cli) = detect::find_tailscale(path_env) else {
        return TsStatus { backend_state: "NotInstalled".into(), ..Default::default() };
    };
    let cli_s = cli.display().to_string();
    match detect::run(&cli, &["status", "--json"], path_env, Duration::from_secs(8)) {
        Some(o) if !o.stdout.trim().is_empty() => match parse_status(&o.stdout) {
            Ok(mut st) => {
                st.cli_path = Some(cli_s);
                st
            }
            Err(e) => TsStatus { installed: true, cli_path: Some(cli_s), error: Some(e), ..Default::default() },
        },
        Some(o) => TsStatus {
            installed: true,
            cli_path: Some(cli_s),
            backend_state: "Stopped".into(),
            error: Some(first_line(&o.stderr).unwrap_or_else(|| "a Tailscale não está rodando".into())),
            ..Default::default()
        },
        None => TsStatus { installed: true, cli_path: Some(cli_s), error: Some("tailscale não respondeu".into()), ..Default::default() },
    }
}

fn first_line(s: &str) -> Option<String> {
    s.lines().map(str::trim).find(|l| !l.is_empty()).map(String::from)
}

/// Explica o erro do `tailscale serve` em português (HTTPS desligado, serve não liberado etc.).
pub fn explain_serve_error(out: &str) -> String {
    let lower = out.to_lowercase();
    let url = out.split_whitespace().find(|w| w.starts_with("https://login.tailscale.com")).map(String::from);
    if let Some(u) = url {
        return format!("A Tailscale pede para liberar o Serve nesta tailnet. Abra {u} e tente de novo.");
    }
    if lower.contains("https") && (lower.contains("not enabled") || lower.contains("disabled") || lower.contains("certificates")) {
        return "Os certificados HTTPS estão desligados na sua tailnet. No painel da Tailscale (login.tailscale.com/admin/dns), ligue MagicDNS e \"HTTPS Certificates\", e tente de novo.".into();
    }
    if lower.contains("access denied") || lower.contains("permission") {
        return "Sem permissão para configurar o Serve. No Linux, rode uma vez `sudo tailscale set --operator=$USER` e tente de novo.".into();
    }
    format!("tailscale serve falhou: {}", first_line(out).unwrap_or_else(|| "sem detalhes".into()))
}

/// `tailscale serve --bg --https=<porta> http://127.0.0.1:<relay>` (só quando a pessoa liga o modo no app).
pub fn enable_serve(cli: &Path, https_port: u16, relay_port: u16, path_env: &str) -> Result<(), String> {
    let https = format!("--https={https_port}");
    let target = format!("http://127.0.0.1:{relay_port}");
    match detect::run(cli, &["serve", "--bg", "--yes", &https, &target], path_env, Duration::from_secs(20)) {
        Some(o) if o.ok => Ok(()),
        Some(o) if o.stderr.contains("unknown flag") || o.stderr.contains("--yes") => {
            // versões antigas sem --yes
            match detect::run(cli, &["serve", "--bg", &https, &target], path_env, Duration::from_secs(20)) {
                Some(o) if o.ok => Ok(()),
                Some(o) => Err(explain_serve_error(&format!("{}\n{}", o.stderr, o.stdout))),
                None => Err("tailscale serve não respondeu (talvez esteja esperando liberação no navegador)".into()),
            }
        }
        Some(o) => Err(explain_serve_error(&format!("{}\n{}", o.stderr, o.stdout))),
        None => Err("tailscale serve não respondeu (talvez esteja esperando liberação no navegador)".into()),
    }
}

pub fn disable_serve(cli: &Path, https_port: u16, path_env: &str) -> Result<(), String> {
    let https = format!("--https={https_port}");
    match detect::run(cli, &["serve", &https, "off"], path_env, Duration::from_secs(15)) {
        Some(o) if o.ok => Ok(()),
        Some(o) => Err(explain_serve_error(&format!("{}\n{}", o.stderr, o.stdout))),
        None => Err("tailscale serve não respondeu".into()),
    }
}

/// Como instalar, por sistema. `run` = comando que o app pode abrir no terminal (com confirmação);
/// `manual` = comando que a pessoa roda (o app nunca usa sudo).
#[derive(Serialize, Clone, Debug, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct InstallPlan {
    pub url: String,
    pub run: Option<String>,
    pub manual: Option<String>,
    pub note: String,
}

pub fn install_plan(os: &str, has_brew: bool, has_winget: bool) -> InstallPlan {
    match os {
        "macos" => InstallPlan {
            url: "https://tailscale.com/download/mac".into(),
            run: has_brew.then(|| "brew install --cask tailscale".into()),
            manual: None,
            note: if has_brew {
                "Vai abrir o Terminal com `brew install --cask tailscale`. Depois abra a Tailscale e entre na sua conta.".into()
            } else {
                "Vai abrir a página oficial de download. Instale, abra a Tailscale e entre na sua conta.".into()
            },
        },
        "windows" => InstallPlan {
            url: "https://tailscale.com/download/windows".into(),
            run: has_winget.then(|| "winget install --id tailscale.tailscale -e".into()),
            manual: None,
            note: "Depois de instalar, a Tailscale abre na bandeja; entre na sua conta.".into(),
        },
        _ => InstallPlan {
            url: "https://tailscale.com/download/linux".into(),
            run: None,
            manual: Some("curl -fsSL https://tailscale.com/install.sh | sh && sudo tailscale up".into()),
            note: "No Linux a instalação pede sudo: copie o comando e rode no terminal.".into(),
        },
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    const RUNNING: &str = r#"{"Version":"1.90.0","BackendState":"Running","AuthURL":"","Self":{"DNSName":"meu-mac.tail1234.ts.net.","Online":true},
        "MagicDNSSuffix":"tail1234.ts.net","CurrentTailnet":{"Name":"x@y","MagicDNSSuffix":"tail1234.ts.net"},"CertDomains":["meu-mac.tail1234.ts.net"]}"#;

    #[test]
    fn status_rodando() {
        let st = parse_status(RUNNING).unwrap();
        assert!(st.running && st.logged_in && st.https_enabled);
        assert_eq!(st.dns_name.as_deref(), Some("meu-mac.tail1234.ts.net"));
        assert_eq!(st.tailnet.as_deref(), Some("tail1234.ts.net"));
        assert_eq!(serve_url(&st, 8460).as_deref(), Some("https://meu-mac.tail1234.ts.net:8460"));
        assert_eq!(serve_url(&st, 443).as_deref(), Some("https://meu-mac.tail1234.ts.net"));
    }

    #[test]
    fn status_sem_login_e_sem_https() {
        let st = parse_status(r#"{"BackendState":"NeedsLogin","AuthURL":"https://login.tailscale.com/a/abc","Self":{"DNSName":""},"CertDomains":null}"#).unwrap();
        assert!(!st.logged_in && !st.running && !st.https_enabled);
        assert_eq!(st.auth_url.as_deref(), Some("https://login.tailscale.com/a/abc"));
        assert_eq!(serve_url(&st, 8460), None);
        let st = parse_status(r#"{"BackendState":"Running","Self":{"DNSName":"pc.tail9.ts.net."},"CertDomains":[]}"#).unwrap();
        assert!(st.running && !st.https_enabled);
        assert!(parse_status("não").is_err());
    }

    #[test]
    fn rota_exige_https_nome_porta_e_destino_atuais() {
        let dns = "mac.exemplo.ts.net";
        let config = serde_json::json!({
            "TCP": {"8460": {"HTTPS": true}},
            "Web": {"mac.exemplo.ts.net:8460": {"Handlers": {"/": {"Proxy": "http://127.0.0.1:3140"}}}}
        });
        assert_eq!(route_is_published(&config, dns, 8460, 3140), Ok(true));
        assert_eq!(route_is_published(&config, dns, 8461, 3140), Ok(false));
        assert_eq!(route_is_published(&config, "outro.exemplo.ts.net", 8460, 3140), Ok(false));
        assert!(route_is_published(&config, dns, 8460, 3141).is_err());
        assert_eq!(route_is_published(&serde_json::Value::Null, dns, 8460, 3140), Ok(false));
        let mut broken = config.clone();
        broken["TCP"]["8460"] = serde_json::json!({"TCPForward": "127.0.0.1:90"});
        assert!(route_is_published(&broken, dns, 8460, 3140).is_err());
        let mut public = config;
        public["AllowFunnel"] = serde_json::json!({"mac.exemplo.ts.net:8460": true});
        assert!(route_is_published(&public, dns, 8460, 3140).is_err());
    }

    #[test]
    fn erros_explicados() {
        assert!(explain_serve_error("error: HTTPS is not enabled for this tailnet").contains("HTTPS Certificates"));
        assert!(explain_serve_error("Serve is not enabled on your tailnet.\nTo enable, visit:\n  https://login.tailscale.com/f/serve?node=abc").contains("https://login.tailscale.com/f/serve?node=abc"));
        assert!(explain_serve_error("Access denied: serve config denied").contains("operator"));
    }

    #[test]
    fn plano_de_instalacao_por_sistema() {
        assert_eq!(install_plan("macos", true, false).run.as_deref(), Some("brew install --cask tailscale"));
        assert_eq!(install_plan("macos", false, false).run, None);
        assert_eq!(install_plan("windows", false, true).run.as_deref(), Some("winget install --id tailscale.tailscale -e"));
        let l = install_plan("linux", true, true);
        assert!(l.run.is_none(), "nunca roda sudo pelo app");
        assert!(l.manual.unwrap().contains("https://tailscale.com/install.sh"));
    }
}
