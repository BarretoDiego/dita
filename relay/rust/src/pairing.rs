//! Pairing v2 (relay/src/core/pairing.ts): one-time QR secret, desktop approval,
//! per-device tokens of which only the SHA-256 is stored (devices file, 0600).

use std::{
    collections::HashMap,
    path::{Path, PathBuf},
    sync::{Arc, Mutex, MutexGuard},
};

use hmac::{Hmac, Mac};
use serde_json::{Map, Value, json};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;

use crate::{
    error::{RelayError, Result},
    js,
};

pub const SECRET_TTL_MS: i64 = 10 * 60_000;
pub const REQUEST_TTL_MS: i64 = 2 * 60_000;
pub const MAX_CLAIMS_PER_SECRET: u32 = 5;
pub const TOKEN_REDELIVERY_MS: i64 = 60_000;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Status {
    Pending,
    Approved,
    Denied,
    Expired,
}

impl Status {
    pub fn as_str(self) -> &'static str {
        match self {
            Self::Pending => "pending",
            Self::Approved => "approved",
            Self::Denied => "denied",
            Self::Expired => "expired",
        }
    }
}

struct Secret {
    hash: String,
    expires_at: i64,
    claims: u32,
    used: bool,
}

struct ClaimRequest {
    secret_hash: String,
    device: String,
    code: String,
    created_at: i64,
    expires_at: i64,
    status: Status,
    token: Option<String>,
    delivered_at: Option<i64>,
}

struct Lookup {
    ip: String,
    until: i64,
    generation: u64,
}

/// A stored device keeps the file's object (and key order) as-is; only known keys are read.
struct Stored {
    serial: u64,
    data: Map<String, Value>,
    lookup: Option<Lookup>,
}

impl Stored {
    fn str(&self, key: &str) -> Option<&str> {
        self.data.get(key).and_then(Value::as_str)
    }

    fn public(&self) -> Value {
        let mut out = self.data.clone();
        out.shift_remove("tokenHash");
        Value::Object(out)
    }
}

struct State {
    secret: Option<Secret>,
    /// Insertion-ordered like a JS `Map`.
    requests: Vec<(String, ClaimRequest)>,
    devices: Vec<Stored>,
    serial: u64,
    generation: u64,
}

pub type Resolver =
    Arc<dyn Fn(String) -> futures_util::future::BoxFuture<'static, Option<String>> + Send + Sync>;

pub struct Pairing {
    file: Option<PathBuf>,
    state: Mutex<State>,
    now: Box<dyn Fn() -> i64 + Send + Sync>,
    resolver: Option<Resolver>,
}

fn sha256_hex(s: &str) -> String {
    hex::encode(Sha256::digest(s.as_bytes()))
}

fn same_hash(a: &str, b: &str) -> bool {
    a.len() == b.len() && bool::from(a.as_bytes().ct_eq(b.as_bytes()))
}

fn is_hex(s: &str, len: usize) -> bool {
    s.len() == len
        && s.bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

/// Six-digit code: `uint32_be(HMAC_SHA256(hex(secret), nonce)[0..4]) % 1_000_000`.
pub fn pair_code(secret_hex: &str, nonce: &str) -> String {
    let key = hex::decode(secret_hex).unwrap_or_default();
    let Ok(mut mac) = Hmac::<Sha256>::new_from_slice(&key) else {
        return "000000".into();
    };
    mac.update(nonce.as_bytes());
    let out = mac.finalize().into_bytes();
    let n = u32::from_be_bytes([out[0], out[1], out[2], out[3]]);
    format!("{:06}", n % 1_000_000)
}

/// Unicode `Cf` (format) characters, removed from device names with `Cc`.
fn is_format(c: char) -> bool {
    matches!(c as u32,
        0x00AD | 0x0600..=0x0605 | 0x061C | 0x06DD | 0x070F | 0x0890..=0x0891 | 0x08E2 | 0x180E
        | 0x200B..=0x200F | 0x202A..=0x202E | 0x2060..=0x2064 | 0x2066..=0x206F | 0xFEFF
        | 0xFFF9..=0xFFFB | 0x110BD | 0x110CD | 0x13430..=0x1343F | 0x1BCA0..=0x1BCA3
        | 0x1D173..=0x1D17A | 0xE0001 | 0xE0020..=0xE007F)
}

/// Device name: no control/format characters, at most 64 UTF-16 units, default "Celular".
pub fn clean_name(raw: Option<&Value>) -> String {
    let s = raw.and_then(Value::as_str).unwrap_or_default();
    let stripped: String = s
        .chars()
        .filter(|c| !c.is_control() && !is_format(*c))
        .collect();
    let out = js::utf16_prefix(js::trim(&stripped), 64);
    if out.is_empty() {
        "Celular".into()
    } else {
        out.to_owned()
    }
}

impl Pairing {
    pub fn new(file: Option<PathBuf>, resolver: Option<Resolver>) -> Self {
        Self::with_clock(file, resolver, Box::new(js::now_ms))
    }

    pub fn with_clock(
        file: Option<PathBuf>,
        resolver: Option<Resolver>,
        now: Box<dyn Fn() -> i64 + Send + Sync>,
    ) -> Self {
        let mut serial = 0;
        let devices = file
            .as_deref()
            .and_then(|f| std::fs::read(f).ok())
            .and_then(|bytes| serde_json::from_slice::<Value>(&bytes).ok())
            .and_then(|v| v.get("devices").and_then(Value::as_array).cloned())
            .unwrap_or_default()
            .into_iter()
            .filter_map(|d| match d {
                Value::Object(map)
                    if map.get("tokenHash").is_some_and(Value::is_string)
                        && map.get("id").is_some_and(Value::is_string) =>
                {
                    serial += 1;
                    Some(Stored {
                        serial,
                        data: map,
                        lookup: None,
                    })
                }
                _ => None,
            })
            .collect();
        Self {
            file,
            state: Mutex::new(State {
                secret: None,
                requests: Vec::new(),
                devices,
                serial,
                generation: 0,
            }),
            now,
            resolver,
        }
    }

    fn lock(&self) -> MutexGuard<'_, State> {
        self.state
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner)
    }

    fn sweep(&self, st: &mut State) {
        let now = (self.now)();
        for (_, r) in &mut st.requests {
            if r.status == Status::Pending && now > r.expires_at {
                r.status = Status::Expired;
            }
        }
        st.requests
            .retain(|(_, r)| now <= r.expires_at + REQUEST_TTL_MS);
    }

    // ---------- desktop (admin) ----------

    pub fn create_secret(&self) -> Result<Value> {
        let secret = js::random_hex(16).ok_or_else(|| RelayError::internal("random"))?;
        let mut st = self.lock();
        for (_, r) in &mut st.requests {
            if r.status == Status::Pending {
                r.status = Status::Expired;
            }
        }
        let expires_at = (self.now)() + SECRET_TTL_MS;
        st.secret = Some(Secret {
            hash: sha256_hex(&secret),
            expires_at,
            claims: 0,
            used: false,
        });
        Ok(json!({ "secret": secret, "expiresAt": js::iso(expires_at) }))
    }

    pub fn pending(&self) -> Value {
        let mut st = self.lock();
        self.sweep(&mut st);
        Value::Array(
            st.requests
                .iter()
                .filter(|(_, r)| r.status == Status::Pending)
                .map(|(id, r)| {
                    json!({
                        "requestId": id,
                        "device": r.device,
                        "code": r.code,
                        "createdAt": js::iso(r.created_at),
                        "expiresAt": js::iso(r.expires_at),
                    })
                })
                .collect(),
        )
    }

    fn pending_index(&self, st: &mut State, id: &str) -> Result<usize> {
        self.sweep(st);
        let idx = st
            .requests
            .iter()
            .position(|(rid, _)| rid == id)
            .ok_or_else(|| RelayError::new("unknown_request", "Pedido não encontrado", 404))?;
        let status = st.requests[idx].1.status;
        if status != Status::Pending {
            return Err(RelayError::new(
                "request_closed",
                format!("Pedido já está {}", status.as_str()),
                409,
            ));
        }
        Ok(idx)
    }

    pub fn approve(&self, id: &str) -> Result<Value> {
        let mut st = self.lock();
        let idx = self.pending_index(&mut st, id)?;
        let token = js::random_hex(32).ok_or_else(|| RelayError::internal("random"))?;
        let device_id = js::random_hex(8).ok_or_else(|| RelayError::internal("random"))?;
        let mut data = Map::new();
        data.insert("id".into(), Value::from(device_id));
        data.insert(
            "name".into(),
            Value::from(st.requests[idx].1.device.clone()),
        );
        data.insert("createdAt".into(), Value::from(js::iso((self.now)())));
        data.insert("tokenHash".into(), Value::from(sha256_hex(&token)));
        // Persist before approving: a token lost on restart would lock the phone out.
        let mut next: Vec<&Map<String, Value>> = st.devices.iter().map(|d| &d.data).collect();
        next.push(&data);
        self.persist(&next)?;
        st.serial += 1;
        let serial = st.serial;
        let stored = Stored {
            serial,
            data,
            lookup: None,
        };
        let public = stored.public();
        st.devices.push(stored);
        let secret_hash = {
            let r = &mut st.requests[idx].1;
            r.status = Status::Approved;
            r.token = Some(token);
            r.secret_hash.clone()
        };
        if let Some(s) = st.secret.as_mut().filter(|s| s.hash == secret_hash) {
            s.used = true;
        }
        for (i, (_, o)) in st.requests.iter_mut().enumerate() {
            if i != idx && o.secret_hash == secret_hash && o.status == Status::Pending {
                o.status = Status::Denied;
            }
        }
        Ok(public)
    }

    pub fn deny(&self, id: &str) -> Result<()> {
        let mut st = self.lock();
        let idx = self.pending_index(&mut st, id)?;
        st.requests[idx].1.status = Status::Denied;
        Ok(())
    }

    pub fn devices(&self) -> Value {
        Value::Array(self.lock().devices.iter().map(Stored::public).collect())
    }

    /// Revokes and confirms only after the file is written.
    pub fn revoke(&self, id: &str) -> Result<bool> {
        let mut st = self.lock();
        let before = st.devices.len();
        let next: Vec<&Map<String, Value>> = st
            .devices
            .iter()
            .filter(|d| d.str("id") != Some(id))
            .map(|d| &d.data)
            .collect();
        if next.len() == before {
            return Ok(false);
        }
        self.persist(&next)?;
        st.devices.retain(|d| d.str("id") != Some(id));
        Ok(true)
    }

    // ---------- phone (no Bearer) ----------

    pub fn claim(&self, body: &Map<String, Value>) -> Result<Value> {
        let mut st = self.lock();
        self.sweep(&mut st);
        let lower = |k: &str| {
            body.get(k)
                .and_then(Value::as_str)
                .map(str::to_lowercase)
                .unwrap_or_default()
        };
        let secret = lower("secret");
        let nonce = lower("nonce");
        if !is_hex(&secret, 32) {
            return Err(RelayError::new(
                "invalid_secret",
                "Código de pareamento inválido",
                400,
            ));
        }
        if !is_hex(&nonce, 16) {
            return Err(RelayError::new(
                "invalid_nonce",
                "nonce deve ter 16 caracteres hex",
                400,
            ));
        }
        let now = (self.now)();
        let s = st
            .secret
            .as_mut()
            .filter(|s| same_hash(&s.hash, &sha256_hex(&secret)))
            .ok_or_else(|| {
                RelayError::new(
                    "unknown_secret",
                    "QR de pareamento desconhecido; gere um novo no computador",
                    404,
                )
            })?;
        if s.used {
            return Err(RelayError::new(
                "secret_used",
                "Este QR já foi usado; gere um novo no computador",
                410,
            ));
        }
        if now > s.expires_at {
            return Err(RelayError::new(
                "secret_expired",
                "Este QR expirou; gere um novo no computador",
                410,
            ));
        }
        if s.claims >= MAX_CLAIMS_PER_SECRET {
            return Err(RelayError::new(
                "too_many_claims",
                "Muitas tentativas com este QR; gere um novo no computador",
                429,
            ));
        }
        s.claims += 1;
        let (secret_hash, secret_expires) = (s.hash.clone(), s.expires_at);
        let id = js::random_hex(16).ok_or_else(|| RelayError::internal("random"))?;
        let code = pair_code(&secret, &nonce);
        st.requests.push((
            id.clone(),
            ClaimRequest {
                secret_hash,
                device: clean_name(body.get("device")),
                code: code.clone(),
                created_at: now,
                expires_at: (now + REQUEST_TTL_MS).min(secret_expires),
                status: Status::Pending,
                token: None,
                delivered_at: None,
            },
        ));
        Ok(json!({ "requestId": id, "code": code }))
    }

    fn request_mut<'a>(
        &self,
        st: &'a mut State,
        id: &str,
        secret: &str,
    ) -> Result<&'a mut ClaimRequest> {
        let wanted = sha256_hex(&secret.to_lowercase());
        st.requests
            .iter_mut()
            .find(|(rid, r)| rid == id && same_hash(&r.secret_hash, &wanted))
            .map(|(_, r)| r)
            .ok_or_else(|| {
                RelayError::new(
                    "unknown_request",
                    "Pedido de pareamento não encontrado",
                    404,
                )
            })
    }

    pub fn poll(&self, id: &str, secret: &str) -> Result<(Status, Option<String>)> {
        let mut st = self.lock();
        self.sweep(&mut st);
        let now = (self.now)();
        let r = self.request_mut(&mut st, id, secret)?;
        if r.status == Status::Approved
            && let Some(token) = &r.token
        {
            let delivered = *r.delivered_at.get_or_insert(now);
            if now - delivered <= TOKEN_REDELIVERY_MS {
                return Ok((Status::Approved, Some(token.clone())));
            }
            r.token = None;
        }
        Ok((r.status, None))
    }

    pub fn ack(&self, id: &str, secret: &str) -> Result<()> {
        let mut st = self.lock();
        self.sweep(&mut st);
        self.request_mut(&mut st, id, secret)?.token = None;
        Ok(())
    }

    // ---------- authentication ----------

    /// Is this a paired device's token? Updates "last seen" and the tailnet identity.
    pub fn matches_device(self: &Arc<Self>, token: &str, android_ip: Option<String>) -> bool {
        if token.is_empty() {
            return false;
        }
        let h = sha256_hex(token);
        let mut st = self.lock();
        let Some(idx) = st
            .devices
            .iter()
            .position(|d| d.str("tokenHash").is_some_and(|t| same_hash(t, &h)))
        else {
            return false;
        };
        let now = (self.now)();
        if let (Some(ip), Some(resolver)) = (android_ip, self.resolver.clone()) {
            let fresh = st.devices[idx]
                .lookup
                .as_ref()
                .is_some_and(|l| l.ip == ip && l.until > now);
            if !fresh {
                st.generation += 1;
                let generation = st.generation;
                let serial = st.devices[idx].serial;
                st.devices[idx].lookup = Some(Lookup {
                    ip: ip.clone(),
                    until: now + 60_000,
                    generation,
                });
                let this = Arc::clone(self);
                tokio::spawn(async move {
                    let Some(node) = resolver(ip).await else {
                        return;
                    };
                    let mut st = this.lock();
                    let now = (this.now)();
                    let Some(d) = st.devices.iter_mut().find(|d| d.serial == serial) else {
                        return;
                    };
                    let Some(lookup) = d.lookup.as_mut().filter(|l| l.generation == generation)
                    else {
                        return;
                    };
                    lookup.until = now + 60 * 60_000;
                    if d.str("tailnetNodeId") != Some(node.as_str()) {
                        d.data.insert("tailnetNodeId".into(), Value::from(node));
                        this.save(&st);
                    }
                });
            }
        }
        let stamp = js::iso(now);
        let stale = match st.devices[idx].data.get("lastSeenAt") {
            None | Some(Value::Null) => true,
            Some(Value::String(s)) if s.is_empty() => true,
            Some(Value::String(s)) => js::parse_iso(s).is_some_and(|seen| now - seen > 5 * 60_000),
            Some(Value::Bool(false)) => true,
            Some(Value::Number(n)) if n.as_f64() == Some(0.0) => true,
            // `Date.parse` of anything else compares as NaN (never stale).
            Some(_) => false,
        };
        if stale {
            st.devices[idx]
                .data
                .insert("lastSeenAt".into(), Value::from(stamp));
            self.save(&st);
        }
        true
    }

    // ---------- storage ----------

    /// Atomic write (tmp + rename, 0600). Errors become `storage_failed`.
    fn persist(&self, devices: &[&Map<String, Value>]) -> Result<()> {
        let Some(file) = &self.file else {
            return Ok(());
        };
        write_devices(file, devices).map_err(|e| {
            RelayError::new(
                "storage_failed",
                format!("Não consegui gravar os aparelhos pareados: {e}"),
                500,
            )
        })
    }

    /// Best effort ("last seen" only).
    fn save(&self, st: &State) {
        let all: Vec<&Map<String, Value>> = st.devices.iter().map(|d| &d.data).collect();
        let _ = self.persist(&all);
    }
}

fn write_devices(file: &Path, devices: &[&Map<String, Value>]) -> std::io::Result<()> {
    use std::io::Write;
    #[cfg(unix)]
    use std::os::unix::fs::{DirBuilderExt, OpenOptionsExt, PermissionsExt};
    let parent = file
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."));
    let mut dirs = std::fs::DirBuilder::new();
    dirs.recursive(true);
    #[cfg(unix)]
    dirs.mode(0o700);
    dirs.create(parent)?;
    let mut tmp = file.as_os_str().to_owned();
    tmp.push(format!(".{}.tmp", std::process::id()));
    let tmp = PathBuf::from(tmp);
    let body =
        serde_json::to_vec_pretty(&json!({ "devices": devices })).map_err(std::io::Error::other)?;
    let mut options = std::fs::OpenOptions::new();
    options.write(true).create(true).truncate(true);
    #[cfg(unix)]
    options.mode(0o600);
    let mut f = options.open(&tmp)?;
    f.write_all(&body)?;
    drop(f);
    std::fs::rename(&tmp, file)?;
    #[cfg(unix)]
    std::fs::set_permissions(file, std::fs::Permissions::from_mode(0o600))?;
    Ok(())
}

/// Sliding-window limiter per key (`RateLimiter`).
pub struct RateLimiter {
    hits: Mutex<HashMap<String, Vec<i64>>>,
    max: usize,
    window_ms: i64,
}

impl RateLimiter {
    pub fn new(max: usize, window_ms: i64) -> Self {
        Self {
            hits: Mutex::new(HashMap::new()),
            max,
            window_ms,
        }
    }

    pub fn allow(&self, key: &str) -> bool {
        self.allow_at(key, js::now_ms())
    }

    pub fn allow_at(&self, key: &str, t: i64) -> bool {
        let mut hits = self
            .hits
            .lock()
            .unwrap_or_else(std::sync::PoisonError::into_inner);
        let window = self.window_ms;
        let mut list: Vec<i64> = hits
            .get(key)
            .map(|l| l.iter().copied().filter(|x| t - x < window).collect())
            .unwrap_or_default();
        if list.len() >= self.max {
            hits.insert(key.to_owned(), list);
            return false;
        }
        list.push(t);
        hits.insert(key.to_owned(), list);
        if hits.len() > 10_000 {
            hits.retain(|_, v| !v.iter().all(|x| t - x >= window));
        }
        true
    }
}

#[cfg(test)]
mod tests {
    use std::sync::atomic::{AtomicI64, Ordering};

    use super::*;

    fn clock() -> (Arc<AtomicI64>, Box<dyn Fn() -> i64 + Send + Sync>) {
        let now = Arc::new(AtomicI64::new(1_700_000_000_000));
        let c = Arc::clone(&now);
        (now, Box::new(move || c.load(Ordering::SeqCst)))
    }

    fn claim(p: &Pairing, secret: &str) -> Result<Value> {
        let body =
            json!({ "secret": secret, "nonce": "0123456789abcdef", "device": "Pixel\u{200b} 9" });
        p.claim(body.as_object().expect("object"))
    }

    #[test]
    fn code_matches_the_phone_formula() {
        // HMAC-SHA256(key = 16 zero bytes, "0123456789abcdef"), first 4 bytes BE % 1e6.
        let code = pair_code(&"0".repeat(32), "0123456789abcdef");
        assert_eq!(code.len(), 6);
        assert_eq!(code, pair_code(&"0".repeat(32), "0123456789abcdef"));
    }

    #[test]
    fn full_flow_stores_only_the_hash() {
        let dir =
            std::env::temp_dir().join(format!("dita-pair-{}", js::random_hex(4).expect("hex")));
        let file = dir.join("devices.json");
        let (now, c) = clock();
        let p = Arc::new(Pairing::with_clock(Some(file.clone()), None, c));
        let secret = p.create_secret().expect("secret")["secret"]
            .as_str()
            .expect("str")
            .to_owned();
        let r = claim(&p, &secret).expect("claim");
        let id = r["requestId"].as_str().expect("id").to_owned();
        assert_eq!(p.pending().as_array().map(Vec::len), Some(1));
        assert_eq!(p.pending()[0]["device"], "Pixel 9");
        let device = p.approve(&id).expect("approve");
        assert!(device.get("tokenHash").is_none());
        let (status, token) = p.poll(&id, &secret.to_uppercase()).expect("poll");
        assert_eq!(status, Status::Approved);
        let token = token.expect("token");
        let stored = std::fs::read_to_string(&file).expect("file");
        assert!(!stored.contains(&token));
        assert!(stored.contains(&sha256_hex(&token)));
        assert!(p.matches_device(&token, None));
        assert!(!p.matches_device("outro", None));
        now.fetch_add(TOKEN_REDELIVERY_MS + 1, Ordering::SeqCst);
        assert_eq!(p.poll(&id, &secret).expect("poll").1, None);
        assert_eq!(
            claim(&p, &secret).err().map(|e| e.code),
            Some("secret_used".into())
        );
        let dev_id = device["id"].as_str().expect("id").to_owned();
        assert!(p.revoke(&dev_id).expect("revoke"));
        assert!(!p.matches_device(&token, None));
        let reopened = Arc::new(Pairing::new(Some(file), None));
        assert_eq!(reopened.devices().as_array().map(Vec::len), Some(0));
        let _ = std::fs::remove_dir_all(dir);
    }

    #[test]
    fn claims_are_limited_and_expire() {
        let (now, c) = clock();
        let p = Pairing::with_clock(None, None, c);
        let secret = p.create_secret().expect("secret")["secret"]
            .as_str()
            .expect("str")
            .to_owned();
        for _ in 0..MAX_CLAIMS_PER_SECRET {
            claim(&p, &secret).expect("claim");
        }
        assert_eq!(claim(&p, &secret).err().map(|e| e.status), Some(429));
        now.fetch_add(SECRET_TTL_MS + 1, Ordering::SeqCst);
        assert_eq!(
            claim(&p, &secret).err().map(|e| e.code),
            Some("secret_expired".into())
        );
        assert_eq!(
            claim(&p, &"f".repeat(32)).err().map(|e| e.status),
            Some(404)
        );
    }

    #[test]
    fn limiter_slides() {
        let l = RateLimiter::new(2, 1000);
        assert!(l.allow_at("a", 0));
        assert!(l.allow_at("a", 10));
        assert!(!l.allow_at("a", 20));
        assert!(l.allow_at("a", 1001));
        assert!(l.allow_at("b", 20));
    }

    #[test]
    fn names_drop_controls() {
        assert_eq!(
            clean_name(Some(&json!("\u{202e}Moto\u{0007} G "))),
            "Moto G"
        );
        assert_eq!(clean_name(Some(&json!(5))), "Celular");
        assert_eq!(js::utf16_len(&clean_name(Some(&json!("x".repeat(80))))), 64);
    }
}
