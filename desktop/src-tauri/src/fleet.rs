//! Aparelhos da tailnet: lista os nós do `tailscale status --json` (só leitura) e sonda o Dita em cada um
//! com um GET em `https://<nome>:<porta>/healthz` (sem token, tempo curto).
//!
//! O `/healthz` do relay só diz que ele está no ar (`{"ok":true}`); a versão vem da verificação por SSH
//! (`remote::Inspect`), que fica guardada na config de cada nó.

use crate::remote::Inspect;
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;
use std::time::Duration;

#[derive(Serialize, Deserialize, Clone, Copy, Debug, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum NodeKind {
    Computer,
    Mobile,
    Other,
}

#[derive(Serialize, Clone, Debug, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Node {
    /// NodeID estável da Tailscale.
    pub id: String,
    pub host_name: String,
    /// Nome MagicDNS completo, sem o ponto final (vazio se a tailnet não tiver MagicDNS).
    pub dns_name: String,
    /// Primeiro rótulo do nome DNS (ou o hostname).
    pub name: String,
    /// Sistema em minúsculas, como a Tailscale informa: linux, macos, windows, android, ios…
    pub os: String,
    pub os_label: String,
    pub kind: NodeKind,
    pub online: bool,
    /// ISO 8601; `None` quando a Tailscale não informa (nó online ou nunca visto).
    pub last_seen: Option<String>,
    pub ips: Vec<String>,
    pub owner: Option<String>,
    pub tags: Vec<String>,
    /// O nó publica chaves de host do Tailscale SSH (`sshHostKeys`): dá para usar `tailscale ssh`.
    pub tailscale_ssh: bool,
    pub is_self: bool,
}

#[derive(Serialize, Clone, Debug, Default, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Fleet {
    pub tailnet: Option<String>,
    /// Este computador primeiro; depois online antes de offline, e por nome.
    pub nodes: Vec<Node>,
}

fn s(v: &serde_json::Value, k: &str) -> String {
    v.get(k).and_then(|x| x.as_str()).unwrap_or("").to_string()
}

fn strs(v: &serde_json::Value, k: &str) -> Vec<String> {
    v.get(k)
        .and_then(|x| x.as_array())
        .map(|a| a.iter().filter_map(|x| x.as_str().map(String::from)).collect())
        .unwrap_or_default()
}

pub fn os_label(os: &str) -> (String, NodeKind) {
    match os {
        "linux" => ("Linux".into(), NodeKind::Computer),
        "macos" => ("macOS".into(), NodeKind::Computer),
        "windows" => ("Windows".into(), NodeKind::Computer),
        "freebsd" | "openbsd" | "illumos" => (os.to_string(), NodeKind::Computer),
        "android" => ("Android".into(), NodeKind::Mobile),
        "ios" => ("iPhone/iPad".into(), NodeKind::Mobile),
        "tvos" => ("Apple TV".into(), NodeKind::Other),
        "" => ("Desconhecido".into(), NodeKind::Other),
        other => (other.to_string(), NodeKind::Other),
    }
}

fn node_from(v: &serde_json::Value, users: &serde_json::Map<String, serde_json::Value>, is_self: bool) -> Option<Node> {
    let id = [s(v, "ID"), s(v, "NodeID"), s(v, "PublicKey")].into_iter().find(|x| !x.is_empty())?;
    let dns_name = s(v, "DNSName").trim_end_matches('.').to_string();
    let host_name = s(v, "HostName");
    let name = dns_name.split('.').next().filter(|x| !x.is_empty()).map(String::from).unwrap_or_else(|| host_name.clone());
    let os = s(v, "OS").to_lowercase();
    let (os_label, kind) = os_label(&os);
    let last_seen = Some(s(v, "LastSeen")).filter(|x| !x.is_empty() && !x.starts_with("0001-"));
    let owner = v
        .get("UserID")
        .and_then(|u| u.as_u64().map(|n| n.to_string()).or_else(|| u.as_str().map(String::from)))
        .and_then(|uid| users.get(&uid))
        .and_then(|u| u.get("LoginName").and_then(|x| x.as_str()).or_else(|| u.get("DisplayName").and_then(|x| x.as_str())))
        .map(String::from);
    Some(Node {
        id,
        host_name,
        dns_name,
        name,
        os,
        os_label,
        kind,
        // o próprio computador está online se a Tailscale está rodando
        online: is_self || v.get("Online").and_then(|x| x.as_bool()).unwrap_or(false),
        last_seen,
        ips: strs(v, "TailscaleIPs"),
        owner,
        tags: strs(v, "Tags"),
        tailscale_ssh: v.get("sshHostKeys").and_then(|x| x.as_array()).is_some_and(|a| !a.is_empty()),
        is_self,
    })
}

/// Interpreta o `tailscale status --json` (Self + Peer).
pub fn parse_fleet(json: &str) -> Result<Fleet, String> {
    let v: serde_json::Value = serde_json::from_str(json).map_err(|e| format!("status ilegível: {e}"))?;
    let empty = serde_json::Map::new();
    let users = v.get("User").and_then(|u| u.as_object()).unwrap_or(&empty);
    let mut nodes = Vec::new();
    if let Some(me) = v.get("Self").and_then(|x| node_from(x, users, true)) {
        nodes.push(me);
    }
    if let Some(peers) = v.get("Peer").and_then(|p| p.as_object()) {
        let mut rest: Vec<Node> = peers.values().filter_map(|p| node_from(p, users, false)).collect();
        rest.sort_by(|a, b| b.online.cmp(&a.online).then_with(|| a.name.to_lowercase().cmp(&b.name.to_lowercase())));
        nodes.extend(rest);
    }
    let tailnet = v
        .get("CurrentTailnet")
        .and_then(|t| t.get("MagicDNSSuffix"))
        .or_else(|| v.get("MagicDNSSuffix"))
        .and_then(|x| x.as_str())
        .map(|x| x.trim_end_matches('.').to_string())
        .filter(|x| !x.is_empty());
    Ok(Fleet { tailnet, nodes })
}

// ---------- sondagem ----------

#[derive(Clone, Debug, PartialEq)]
pub enum Probe {
    /// `/healthz` respondeu 200.
    Ok,
    /// Respondeu, mas com outro status (outro serviço na porta?).
    Status(u16),
    /// Não conectou (porta fechada, sem `tailscale serve`, nó dormindo…).
    Unreachable,
}

pub trait Prober: Sync {
    fn healthz(&self, url: &str) -> Probe;
}

/// GET HTTPS com certificado público (os `*.ts.net` usam Let's Encrypt). Sem token, sem cookies.
pub struct HttpsProber {
    agent: ureq::Agent,
}

impl HttpsProber {
    pub fn new(timeout: Duration) -> Self {
        let agent = ureq::Agent::config_builder()
            .timeout_global(Some(timeout))
            .http_status_as_error(false)
            .max_redirects(0)
            .user_agent("dita-desktop")
            .build()
            .into();
        HttpsProber { agent }
    }
}

impl Prober for HttpsProber {
    fn healthz(&self, url: &str) -> Probe {
        match self.agent.get(url).call() {
            Ok(r) if r.status().as_u16() == 200 => Probe::Ok,
            Ok(r) => Probe::Status(r.status().as_u16()),
            Err(_) => Probe::Unreachable,
        }
    }
}

pub fn https_url(dns: &str, port: u16) -> String {
    if port == 443 {
        format!("https://{dns}")
    } else {
        format!("https://{dns}:{port}")
    }
}

#[derive(Serialize, Clone, Debug, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct ProbeResult {
    /// URL base onde o Dita respondeu.
    pub url: Option<String>,
    pub port: Option<u16>,
    /// Alguma porta respondeu com outra coisa que não o Dita.
    pub other_service: bool,
}

/// Sonda as portas de cada computador online (não este, não celulares), em paralelo.
pub fn probe_all(nodes: &[Node], ports_for: &dyn Fn(&Node) -> Vec<u16>, prober: &dyn Prober) -> BTreeMap<String, ProbeResult> {
    let targets: Vec<(&Node, Vec<u16>)> = nodes
        .iter()
        .filter(|n| n.online && !n.is_self && n.kind == NodeKind::Computer && !n.dns_name.is_empty())
        .map(|n| (n, ports_for(n)))
        .collect();
    std::thread::scope(|scope| {
        let handles: Vec<_> = targets
            .iter()
            .map(|(n, ports)| {
                scope.spawn(move || {
                    let mut res = ProbeResult { url: None, port: None, other_service: false };
                    for &p in ports {
                        let base = https_url(&n.dns_name, p);
                        match prober.healthz(&format!("{base}/healthz")) {
                            Probe::Ok => {
                                res.url = Some(base);
                                res.port = Some(p);
                                break;
                            }
                            Probe::Status(_) => res.other_service = true,
                            Probe::Unreachable => {}
                        }
                    }
                    (n.id.clone(), res)
                })
            })
            .collect();
        handles.into_iter().filter_map(|h| h.join().ok()).collect()
    })
}

// ---------- estado do Dita em cada nó ----------

#[derive(Serialize, Clone, Copy, Debug, PartialEq, Eq)]
#[serde(rename_all = "camelCase")]
pub enum DitaState {
    ThisComputer,
    Installed,
    Outdated,
    NotInstalled,
    Offline,
    Mobile,
    Other,
}

/// "0.10.2" > "0.9.9"; partes não numéricas valem 0.
pub fn version_lt(a: &str, b: &str) -> bool {
    let parse = |v: &str| -> Vec<u64> { v.trim_start_matches('v').split(['.', '-', '+']).take(3).map(|x| x.parse().unwrap_or(0)).collect() };
    let (mut x, mut y) = (parse(a), parse(b));
    x.resize(3, 0);
    y.resize(3, 0);
    x < y
}

#[derive(Serialize, Clone, Debug, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct Classified {
    pub state: DitaState,
    pub label: String,
    pub version: Option<String>,
    /// `Some(true)` = respondeu agora; `Some(false)` = instalado mas parado; `None` = não se sabe.
    pub running: Option<bool>,
}

pub fn classify(node: &Node, probe: Option<&ProbeResult>, inspect: Option<&Inspect>, latest: Option<&str>, paired: &[crate::relay_api::Device]) -> Classified {
    let mk = |state, label: &str| Classified { state, label: label.into(), version: None, running: None };
    if node.is_self {
        return mk(DitaState::ThisComputer, "Este computador");
    }
    match node.kind {
        NodeKind::Mobile if node.os == "android" && paired.iter().any(|d| d.tailnet_node_id.as_deref() == Some(node.id.as_str())) => {
            return mk(DitaState::Installed, "Dita instalado");
        }
        NodeKind::Mobile => return mk(DitaState::Mobile, "Celular/tablet"),
        NodeKind::Other => return mk(DitaState::Other, node.os_label.as_str()),
        NodeKind::Computer => {}
    }
    let inspected = inspect.filter(|i| i.layout != "none" && !i.layout.is_empty());
    let version = inspected.map(|i| i.version.clone()).filter(|v| !v.is_empty());
    if !node.online {
        let mut c = mk(DitaState::Offline, "Offline");
        c.version = version;
        return c;
    }
    let answered = probe.is_some_and(|p| p.url.is_some());
    if !answered && inspected.is_none() {
        return mk(DitaState::NotInstalled, "Sem Dita");
    }
    let running = if answered { Some(true) } else { inspected.map(|i| i.healthy) };
    let (state, label) = match (&version, latest) {
        (Some(v), Some(l)) if version_lt(v, l) => (DitaState::Outdated, format!("Desatualizado (v{v})")),
        (Some(v), _) => (DitaState::Installed, format!("Dita instalado (v{v})")),
        (None, _) => (DitaState::Installed, "Dita instalado".into()),
    };
    Classified { state, label, version, running }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::sync::Mutex;

    const FIXTURE: &str = include_str!("../tests/fixtures/tailscale-status.json");

    #[test]
    fn le_a_tailnet_com_varios_sistemas() {
        let f = parse_fleet(FIXTURE).unwrap();
        assert_eq!(f.tailnet.as_deref(), Some("tail0000.ts.net"));
        let names: Vec<&str> = f.nodes.iter().map(|n| n.name.as_str()).collect();
        assert_eq!(names, ["macbook", "homelab", "iphone", "pc-sala", "pixel", "vps-antiga"], "este primeiro, online antes de offline");
        let me = &f.nodes[0];
        assert!(me.is_self && me.online);
        assert_eq!(me.os_label, "macOS");
        let home = f.nodes.iter().find(|n| n.name == "homelab").unwrap();
        assert_eq!(home.dns_name, "homelab.tail0000.ts.net");
        assert_eq!(home.ips, ["100.64.0.2", "fd7a:115c:a1e0::2"]);
        assert!(home.tailscale_ssh, "tem sshHostKeys");
        assert_eq!(home.owner.as_deref(), Some("pessoa@example.com"));
        assert_eq!(home.last_seen, None, "0001-01-01 não é data");
        let pc = f.nodes.iter().find(|n| n.name == "pc-sala").unwrap();
        assert_eq!((pc.os.as_str(), pc.kind, pc.tailscale_ssh), ("windows", NodeKind::Computer, false));
        let vps = f.nodes.iter().find(|n| n.name == "vps-antiga").unwrap();
        assert!(!vps.online);
        assert_eq!(vps.last_seen.as_deref(), Some("2026-10-02T11:20:00Z"));
        assert_eq!(vps.tags, ["tag:server"]);
        assert_eq!(vps.owner.as_deref(), Some("pessoa@example.com"), "UserID numérico vira LoginName");
        let iphone = f.nodes.iter().find(|n| n.name == "iphone").unwrap();
        assert_eq!((iphone.kind, iphone.os_label.as_str()), (NodeKind::Mobile, "iPhone/iPad"));
        assert!(parse_fleet("{}").unwrap().nodes.is_empty());
        assert!(parse_fleet("nada").is_err());
    }

    struct FakeProber {
        up: Vec<&'static str>,
        other: Vec<&'static str>,
        seen: Mutex<Vec<String>>,
    }
    impl Prober for FakeProber {
        fn healthz(&self, url: &str) -> Probe {
            self.seen.lock().unwrap().push(url.to_string());
            if self.up.contains(&url) {
                Probe::Ok
            } else if self.other.contains(&url) {
                Probe::Status(404)
            } else {
                Probe::Unreachable
            }
        }
    }

    #[test]
    fn sonda_so_computadores_online_e_para_na_primeira_porta() {
        let f = parse_fleet(FIXTURE).unwrap();
        let prober = FakeProber {
            up: vec!["https://homelab.tail0000.ts.net:8460/healthz"],
            other: vec!["https://pc-sala.tail0000.ts.net:8460/healthz"],
            seen: Mutex::new(vec![]),
        };
        let res = probe_all(&f.nodes, &|_| vec![8460, 8470], &prober);
        let seen = prober.seen.lock().unwrap().clone();
        assert!(!seen.iter().any(|u| u.contains("macbook") || u.contains("iphone") || u.contains("pixel") || u.contains("vps")), "nem este, nem celulares, nem offline: {seen:?}");
        assert!(!seen.contains(&"https://homelab.tail0000.ts.net:8470/healthz".to_string()), "achou na 8460, não tenta a 8470");
        let home = &res[&f.nodes.iter().find(|n| n.name == "homelab").unwrap().id];
        assert_eq!(home.url.as_deref(), Some("https://homelab.tail0000.ts.net:8460"));
        let pc = &res[&f.nodes.iter().find(|n| n.name == "pc-sala").unwrap().id];
        assert!(pc.url.is_none() && pc.other_service);
        assert_eq!(https_url("a.ts.net", 443), "https://a.ts.net");
    }

    fn inspect(layout: &str, version: &str, healthy: bool) -> Inspect {
        Inspect { layout: layout.into(), version: version.into(), healthy, ..Default::default() }
    }

    #[test]
    fn classifica_cada_caso() {
        let f = parse_fleet(FIXTURE).unwrap();
        let by = |n: &str| f.nodes.iter().find(|x| x.name == n).unwrap().clone();
        let ok = ProbeResult { url: Some("https://x".into()), port: Some(8460), other_service: false };
        assert_eq!(classify(&by("macbook"), None, None, Some("0.3.0"), &[]).state, DitaState::ThisComputer);
        assert_eq!(classify(&by("iphone"), None, None, None, &[]).label, "Celular/tablet");
        assert_eq!(classify(&by("vps-antiga"), None, Some(&inspect("dita-server", "0.2.0", true)), None, &[]).state, DitaState::Offline);
        assert_eq!(classify(&by("pc-sala"), None, None, None, &[]).label, "Sem Dita");
        assert_eq!(classify(&by("pc-sala"), None, Some(&inspect("none", "", false)), None, &[]).state, DitaState::NotInstalled);
        let c = classify(&by("homelab"), Some(&ok), None, Some("0.3.0"), &[]);
        assert_eq!((c.state, c.label.as_str(), c.running), (DitaState::Installed, "Dita instalado", Some(true)));
        let c = classify(&by("homelab"), Some(&ok), Some(&inspect("voice-relay", "0.2.0", true)), Some("0.3.0"), &[]);
        assert_eq!((c.state, c.label.as_str()), (DitaState::Outdated, "Desatualizado (v0.2.0)"));
        let c = classify(&by("homelab"), None, Some(&inspect("dita-server", "0.3.0", false)), Some("0.3.0"), &[]);
        assert_eq!((c.state, c.label.as_str(), c.running), (DitaState::Installed, "Dita instalado (v0.3.0)", Some(false)));
    }

    #[test]
    fn reconhece_android_pelo_no_pareado_mesmo_offline() {
        let fleet = parse_fleet(FIXTURE).unwrap();
        let mut phone = fleet.nodes.into_iter().find(|n| n.os == "android").unwrap();
        let mut pairing: crate::relay_api::Device = serde_json::from_value(serde_json::json!({
            "id": "pair-a", "name": phone.name, "createdAt": "2026-01-01"
        })).unwrap();
        assert_eq!(classify(&phone, None, None, None, &[pairing.clone()]).state, DitaState::Mobile);
        pairing.name = "Nome diferente no Android".into();
        pairing.tailnet_node_id = Some(phone.id.clone());
        phone.online = false;
        assert_eq!(classify(&phone, None, None, None, &[pairing.clone()]).state, DitaState::Installed);
        phone.id = "outro-no".into();
        assert_eq!(classify(&phone, None, None, None, &[pairing]).state, DitaState::Mobile);
    }

    #[test]
    fn compara_versoes() {
        assert!(version_lt("0.2.0", "0.3.0"));
        assert!(version_lt("0.9.9", "0.10.0"));
        assert!(version_lt("v1.2", "1.2.1"));
        assert!(!version_lt("0.3.0", "0.3.0"));
        assert!(!version_lt("1.0.0", "0.99.0"));
    }
}

/// Confere o parser com a tailnet de verdade, sem imprimir nomes nem IPs:
/// `DITA_TS_JSON=/caminho/status.json cargo test status_real -- --ignored --nocapture`
#[cfg(test)]
#[test]
#[ignore]
fn status_real() {
    let Ok(path) = std::env::var("DITA_TS_JSON") else { return };
    let f = parse_fleet(&std::fs::read_to_string(path).unwrap()).unwrap();
    assert!(f.nodes.first().is_some_and(|n| n.is_self));
    for n in &f.nodes {
        println!("self={} os={} kind={:?} online={} ssh={} ips={} dns={}", n.is_self, n.os, n.kind, n.online, n.tailscale_ssh, n.ips.len(), !n.dns_name.is_empty());
    }
}
