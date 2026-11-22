//! Cliente HTTP mínimo para a API local do relay (127.0.0.1, token mestre).

use serde::{Deserialize, Serialize};
use std::io::{Read, Write};
use std::net::{SocketAddr, TcpStream};
use std::time::Duration;

pub struct Api {
    pub port: u16,
    pub token: String,
}

pub struct Reply {
    pub status: u16,
    pub body: String,
}

/// Separa status e corpo de uma resposta HTTP/1.1 (o relay sempre manda Content-Length e fecha a conexão).
/// Content-Length conta bytes: o corte é feito nos bytes, antes de virar texto (fatiar a String
/// no meio de um caractere UTF-8 multibyte, como "ç" ou "é", entraria em pânico).
pub fn parse_response(raw: &[u8]) -> Option<Reply> {
    let sep = raw.windows(4).position(|w| w == b"\r\n\r\n")?;
    let head = String::from_utf8_lossy(&raw[..sep]);
    let body = &raw[sep + 4..];
    let status = head.lines().next()?.split_whitespace().nth(1)?.parse().ok()?;
    let len = head
        .lines()
        .find_map(|l| l.to_ascii_lowercase().strip_prefix("content-length:").map(|v| v.trim().parse::<usize>().ok()))
        .flatten();
    let body = match len {
        Some(n) if n <= body.len() => &body[..n],
        _ => body,
    };
    Some(Reply { status, body: String::from_utf8_lossy(body).into_owned() })
}

/// Corpo do PUT /v1/profile (o mesmo para o relay local e para o de outro computador).
pub fn profile_body(base_version: i64, profile: &serde_json::Value) -> String {
    let now = std::time::SystemTime::now().duration_since(std::time::UNIX_EPOCH).map(|d| d.as_millis() as u64).unwrap_or(0);
    serde_json::json!({ "baseVersion": base_version, "updatedAt": now, "profile": profile }).to_string()
}

impl Api {
    pub fn request(&self, method: &str, path: &str, auth: bool) -> Result<Reply, String> {
        self.request_body(method, path, auth, None)
    }

    pub fn request_body(&self, method: &str, path: &str, auth: bool, body: Option<&str>) -> Result<Reply, String> {
        let addr: SocketAddr = ([127, 0, 0, 1], self.port).into();
        let mut s = TcpStream::connect_timeout(&addr, Duration::from_millis(800)).map_err(|e| format!("o Dita não está respondendo: {e}"))?;
        s.set_read_timeout(Some(Duration::from_secs(if path.starts_with("/v1/rewrite/models?") { 32 } else { 10 }))).ok();
        s.set_write_timeout(Some(Duration::from_secs(5))).ok();
        let auth_h = if auth { format!("Authorization: Bearer {}\r\n", self.token) } else { String::new() };
        let body = body.unwrap_or("");
        let ctype = if body.is_empty() { "" } else { "Content-Type: application/json\r\n" };
        let req = format!(
            "{method} {path} HTTP/1.1\r\nHost: 127.0.0.1:{}\r\n{auth_h}{ctype}Content-Length: {}\r\nConnection: close\r\n\r\n{body}",
            self.port,
            body.len()
        );
        s.write_all(req.as_bytes()).map_err(|e| e.to_string())?;
        let mut buf = Vec::new();
        s.read_to_end(&mut buf).map_err(|e| e.to_string())?;
        parse_response(&buf).ok_or_else(|| "resposta inválida do Dita".into())
    }

    fn json<T: for<'de> Deserialize<'de>>(&self, method: &str, path: &str) -> Result<T, String> {
        let r = self.request(method, path, true)?;
        if !(200..300).contains(&r.status) {
            let msg = serde_json::from_str::<serde_json::Value>(&r.body)
                .ok()
                .and_then(|v| v.get("message").and_then(|m| m.as_str()).map(String::from))
                .unwrap_or_else(|| format!("HTTP {}", r.status));
            return Err(msg);
        }
        serde_json::from_str(&r.body).map_err(|e| format!("resposta inesperada do Dita: {e}"))
    }

    pub fn profile_get(&self) -> Result<serde_json::Value, String> {
        self.json("GET", "/v1/profile")
    }

    /// PUT /v1/profile. `Ok((true, estado))` = salvo; `Ok((false, atual))` = conflito (409), refaça o merge.
    pub fn profile_put(&self, base_version: i64, profile: &serde_json::Value) -> Result<(bool, serde_json::Value), String> {
        let body = profile_body(base_version, profile);
        let r = self.request_body("PUT", "/v1/profile", true, Some(&body))?;
        let v: serde_json::Value = serde_json::from_str(&r.body).map_err(|_| format!("HTTP {}", r.status))?;
        match r.status {
            200 => Ok((true, v)),
            409 => Ok((false, v)),
            _ => Err(v.get("message").and_then(|m| m.as_str()).unwrap_or("erro ao salvar o perfil").to_string()),
        }
    }

    pub fn healthy(&self) -> bool {
        self.request("GET", "/healthz", false).is_ok_and(|r| r.status == 200)
    }

    pub fn create_secret(&self) -> Result<PairSecret, String> {
        self.json("POST", "/v1/admin/pair/secret")
    }

    pub fn pending(&self) -> Result<Vec<PendingRequest>, String> {
        self.json::<PendingList>("GET", "/v1/admin/pair/requests").map(|l| l.requests)
    }

    pub fn decide(&self, request_id: &str, approve: bool) -> Result<(), String> {
        if !request_id.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err("pedido inválido".into());
        }
        let action = if approve { "approve" } else { "deny" };
        self.json::<serde_json::Value>("POST", &format!("/v1/admin/pair/requests/{request_id}/{action}")).map(|_| ())
    }

    pub fn devices(&self) -> Result<Vec<Device>, String> {
        self.json::<DeviceList>("GET", "/v1/admin/devices").map(|l| l.devices)
    }

    pub fn revoke(&self, id: &str) -> Result<(), String> {
        if !id.bytes().all(|b| b.is_ascii_hexdigit()) {
            return Err("aparelho inválido".into());
        }
        self.json::<serde_json::Value>("DELETE", &format!("/v1/admin/devices/{id}")).map(|_| ())
    }
}

#[derive(Deserialize, Serialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct PairSecret {
    pub secret: String,
    pub expires_at: String,
}

#[derive(Deserialize, Serialize, Clone, Debug, PartialEq)]
#[serde(rename_all = "camelCase")]
pub struct PendingRequest {
    pub request_id: String,
    pub device: String,
    pub code: String,
    pub created_at: String,
    pub expires_at: String,
}

#[derive(Deserialize)]
struct PendingList {
    requests: Vec<PendingRequest>,
}

#[derive(Deserialize, Serialize, Clone, Debug)]
#[serde(rename_all = "camelCase")]
pub struct Device {
    pub id: String,
    pub name: String,
    pub created_at: String,
    #[serde(default)]
    pub last_seen_at: Option<String>,
    #[serde(default)]
    pub tailnet_node_id: Option<String>,
}

#[derive(Deserialize)]
struct DeviceList {
    devices: Vec<Device>,
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn le_resposta_http() {
        let r = parse_response(b"HTTP/1.1 202 Accepted\r\nContent-Type: application/json\r\nContent-Length: 11\r\n\r\n{\"ok\":true}lixo").unwrap();
        assert_eq!(r.status, 202);
        assert_eq!(r.body, "{\"ok\":true}");
        assert!(parse_response(b"lixo").is_none());
    }

    #[test]
    fn content_length_em_bytes_com_utf8() {
        // "ação" tem 4 caracteres e 6 bytes; o corte em bytes não pode cair no meio do "ç".
        let body = "{\"n\":\"ação\"}";
        let raw = format!("HTTP/1.1 200 OK\r\nContent-Length: {}\r\n\r\n{body}resto", body.len());
        let r = parse_response(raw.as_bytes()).unwrap();
        assert_eq!(r.body, body);
        // Content-Length que cortaria no meio de um caractere: não entra em pânico.
        let raw = "HTTP/1.1 200 OK\r\nContent-Length: 2\r\n\r\nçé".as_bytes();
        let r = parse_response(raw).unwrap();
        assert_eq!(r.body.len(), "ç".len());
        // Content-Length maior que o corpo: usa o que veio.
        let r = parse_response("HTTP/1.1 200 OK\r\nContent-Length: 99\r\n\r\nolá".as_bytes()).unwrap();
        assert_eq!(r.body, "olá");
    }
}
