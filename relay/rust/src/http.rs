//! Request dispatch, mirroring `createHttpHandler` in relay/src/core/http.ts statement by
//! statement: same order of checks, statuses, JSON error shapes, headers and SSE framing.

use std::{
    convert::Infallible,
    net::{IpAddr, SocketAddr},
    sync::Arc,
    time::{Duration, Instant},
};

use bytes::Bytes;
use http::{HeaderMap, HeaderName, HeaderValue, Method, Response, StatusCode, header};
use http_body_util::{BodyExt, Full, StreamBody, combinators::UnsyncBoxBody};
use hyper::body::{Frame, Incoming};
use serde_json::{Map, Value, json};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use tokio::sync::{broadcast, watch};

use crate::{
    clips::{self, ClipBox},
    complete,
    core::{Core, PROVIDERS, TranscribeInput},
    error::{RelayError, Result},
    js,
    pairing::{Pairing, RateLimiter, Status},
    profile::{MAX_PROFILE_BYTES, ProfileStore, WriteOutcome},
    rewrite,
    search::{self, Search},
    sticker,
};

pub type Body = UnsyncBoxBody<Bytes, Infallible>;

pub const PAIR_CONTRACT_VERSION: &str = "3";
const MAX_AUDIO: usize = 25 * 1024 * 1024;
const MAX_STICKER: usize = 25 * 1024 * 1024;
pub const REQUEST_TIMEOUT: Duration = Duration::from_secs(180);
const ROUTES: [&str; 13] = [
    "/v1/complete",
    "/v1/rewrite",
    "/v1/rewrite/models",
    "/v1/providers",
    "/v1/pair",
    "/v1/transcribe",
    "/v1/sticker",
    "/v1/profile",
    "/v1/profile/events",
    "/v1/clip",
    "/v1/clip/events",
    "/v1/clip/sync",
    "/v1/search",
];

pub struct App {
    pub master: String,
    pub pair_name: String,
    pub version: String,
    pub ffmpeg_bin: Option<String>,
    pub pairing: Option<Arc<Pairing>>,
    pub profile: ProfileStore,
    pub clips: Option<Arc<ClipBox>>,
    pub search: Option<Arc<Search>>,
    pub core: Core,
    pub claim_limit: RateLimiter,
    pub poll_limit: RateLimiter,
    pub shutdown: watch::Receiver<bool>,
}

#[derive(Clone, Copy)]
pub struct Conn {
    pub remote: SocketAddr,
    pub tls: bool,
}

fn full(bytes: impl Into<Bytes>) -> Body {
    Full::new(bytes.into()).boxed_unsync()
}

/// `send(res, status, body)`.
pub fn send(status: u16, body: &Value) -> Response<Body> {
    let json = js::stringify(body);
    let mut res = Response::new(full(json.clone()));
    *res.status_mut() = StatusCode::from_u16(status).unwrap_or(StatusCode::INTERNAL_SERVER_ERROR);
    let h = res.headers_mut();
    h.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("application/json; charset=utf-8"),
    );
    h.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    h.insert(header::CONTENT_LENGTH, HeaderValue::from(json.len()));
    res
}

fn error_response(e: &RelayError) -> Response<Body> {
    send(e.status, &json!({ "error": e.code, "message": e.message }))
}

/// The listener's fallback when no route matched (listen.ts).
pub fn not_found() -> Response<Body> {
    let mut res = Response::new(full(&b"{\"error\":\"not_found\"}"[..]));
    *res.status_mut() = StatusCode::NOT_FOUND;
    res.headers_mut().insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("application/json"),
    );
    res
}

pub fn request_timeout() -> Response<Body> {
    let mut res = Response::new(full(Bytes::new()));
    *res.status_mut() = StatusCode::REQUEST_TIMEOUT;
    res.headers_mut()
        .insert(header::CONNECTION, HeaderValue::from_static("close"));
    res
}

/// Header as Node sees it: first value for auth/UA/content headers, latin1-decoded.
fn header_first(h: &HeaderMap, name: &str) -> Option<String> {
    h.get(name).map(|v| js::latin1(v.as_bytes()))
}

/// Duplicated generic headers are joined with ", " by Node.
fn header_joined(h: &HeaderMap, name: &str) -> Option<String> {
    let all: Vec<String> = h
        .get_all(name)
        .iter()
        .map(|v| js::latin1(v.as_bytes()))
        .collect();
    (!all.is_empty()).then(|| all.join(", "))
}

/// `/^Bearer\s+(.+)$/i`, trimmed.
pub fn bearer_of(header: Option<&str>) -> Option<String> {
    let h = header?;
    let rest = h
        .get(..6)
        .filter(|p| p.eq_ignore_ascii_case("bearer"))
        .map(|_| &h[6..])?;
    let after = rest.trim_start_matches(js::is_space);
    let spaces = rest.len() - after.len();
    if spaces == 0 {
        return None;
    }
    if !after.is_empty() {
        return Some(js::trim(after).to_owned());
    }
    // backtracking gives one whitespace character to `(.+)`
    (rest.chars().count() >= 2).then(String::new)
}

pub fn token_matches(expected: &str, header: Option<&str>) -> bool {
    let Some(got) = bearer_of(header) else {
        return false;
    };
    if expected.is_empty() {
        return false;
    }
    let a: [u8; 32] = Sha256::digest(got.as_bytes()).into();
    let b: [u8; 32] = Sha256::digest(expected.as_bytes()).into();
    bool::from(a.ct_eq(&b))
}

fn is_loopback(addr: &str) -> bool {
    addr == "::1" || addr.starts_with("127.") || addr.starts_with("::ffff:127.")
}

fn remote_string(conn: &Conn) -> String {
    match conn.remote.ip() {
        IpAddr::V6(v6) if v6.to_ipv4_mapped().is_some() => format!(
            "::ffff:{}",
            v6.to_ipv4_mapped()
                .map(|v| v.to_string())
                .unwrap_or_default()
        ),
        ip => ip.to_string(),
    }
}

/// Request from this computer, not relayed by `tailscale serve` or another proxy.
pub fn is_local(conn: &Conn, h: &HeaderMap) -> bool {
    is_loopback(&remote_string(conn))
        && !conn.tls
        && !h.contains_key("x-forwarded-for")
        && !h.contains_key("forwarded")
        && !h.contains_key("tailscale-user-login")
}

/// Rate-limit key: the LAST X-Forwarded-For hop (what the local proxy saw), else the Tailscale login.
pub fn client_ip(conn: &Conn, h: &HeaderMap) -> String {
    let remote = remote_string(conn);
    if !is_loopback(&remote) {
        return remote;
    }
    let xff = header_joined(h, "x-forwarded-for").unwrap_or_default();
    if let Some(last) = xff.split(',').map(js::trim).rfind(|s| !s.is_empty()) {
        return last.to_owned();
    }
    if let Some(login) = header_joined(h, "tailscale-user-login").filter(|l| !l.is_empty()) {
        return format!("ts:{login}");
    }
    remote
}

fn word_android(ua: &str) -> bool {
    let is_word = |b: u8| b.is_ascii_alphanumeric() || b == b'_';
    let bytes = ua.as_bytes();
    ua.match_indices("Android").any(|(i, _)| {
        let before = i.checked_sub(1).map(|j| bytes[j]);
        let after = bytes.get(i + 7).copied();
        !before.is_some_and(is_word) && !after.is_some_and(is_word)
    })
}

fn tailnet_ip(ip: &str) -> bool {
    match ip.parse::<IpAddr>() {
        Ok(IpAddr::V4(v4)) => {
            let o = v4.octets();
            ip.starts_with("100.") && (64..128).contains(&o[1])
        }
        Ok(IpAddr::V6(_)) => ip.starts_with("fd7a:115c:a1e0:"),
        Err(_) => false,
    }
}

impl App {
    fn is_master(&self, h: &HeaderMap) -> bool {
        token_matches(&self.master, header_first(h, "authorization").as_deref())
    }

    fn authorized(&self, conn: &Conn, h: &HeaderMap) -> bool {
        if self.is_master(h) {
            return true;
        }
        let token = bearer_of(header_first(h, "authorization").as_deref());
        let (Some(token), Some(pairing)) = (token.filter(|t| !t.is_empty()), &self.pairing) else {
            return false;
        };
        let ua = header_first(h, "user-agent").unwrap_or_default();
        let android_ua = (ua.starts_with("Dalvik/") && word_android(&ua[7..]))
            || ua.starts_with("Dita-Android/");
        let android_ip = android_ua
            .then(|| {
                let ip = client_ip(conn, h).to_lowercase();
                ip.strip_prefix("::ffff:").map_or(ip.clone(), str::to_owned)
            })
            .filter(|ip| tailnet_ip(ip));
        pairing.matches_device(&token, android_ip)
    }
}

enum ReadError {
    TooLarge,
    Timeout,
    Failed(String),
}

/// Reads the whole body; past `limit` it keeps draining (so the client gets the answer) and fails.
async fn read_body(
    body: Incoming,
    limit: usize,
    deadline: Instant,
) -> std::result::Result<Vec<u8>, ReadError> {
    let mut body = body;
    let mut out = Vec::new();
    let mut size = 0_usize;
    let reading = async {
        while let Some(frame) = body.frame().await {
            let frame = frame.map_err(|e| ReadError::Failed(e.to_string()))?;
            if let Ok(data) = frame.into_data() {
                size += data.len();
                if size <= limit {
                    out.extend_from_slice(&data);
                } else {
                    out = Vec::new();
                }
            }
        }
        Ok(())
    };
    match tokio::time::timeout_at(deadline.into(), reading).await {
        Err(_) => Err(ReadError::Timeout),
        Ok(Err(e)) => Err(e),
        Ok(Ok(())) if size > limit => Err(ReadError::TooLarge),
        Ok(Ok(())) => Ok(out),
    }
}

enum Fail {
    Relay(RelayError),
    Timeout,
}

impl From<RelayError> for Fail {
    fn from(e: RelayError) -> Self {
        Self::Relay(e)
    }
}

type Outcome = std::result::Result<Option<Response<Body>>, Fail>;

async fn read_json(
    body: Incoming,
    limit: usize,
    deadline: Instant,
) -> std::result::Result<Map<String, Value>, Fail> {
    let raw = match read_body(body, limit, deadline).await {
        Ok(raw) => raw,
        Err(ReadError::TooLarge) => {
            let kb = js::number_to_string(js::round(limit as f64 / 1024.0));
            return Err(
                RelayError::new("body_too_large", format!("Corpo maior que {kb} KB"), 413).into(),
            );
        }
        Err(ReadError::Timeout) => return Err(Fail::Timeout),
        Err(ReadError::Failed(m)) => return Err(RelayError::internal(m).into()),
    };
    match serde_json::from_str::<Value>(&String::from_utf8_lossy(&raw)) {
        Ok(Value::Object(map)) => Ok(map),
        _ => Err(RelayError::new("invalid_json", "Corpo deve ser um objeto JSON", 400).into()),
    }
}

async fn read_media(
    body: Incoming,
    limit: usize,
    what: &str,
    deadline: Instant,
) -> std::result::Result<Vec<u8>, Fail> {
    match read_body(body, limit, deadline).await {
        Ok(raw) => Ok(raw),
        Err(ReadError::TooLarge) => {
            let mb = js::number_to_string(js::round(limit as f64 / 1e6));
            let message = if what == "audio" {
                format!("Áudio maior que {mb} MB")
            } else {
                format!("Arquivo maior que {mb} MB")
            };
            Err(RelayError::new(format!("{what}_too_large"), message, 413).into())
        }
        Err(ReadError::Timeout) => Err(Fail::Timeout),
        Err(ReadError::Failed(m)) => Err(RelayError::internal(m).into()),
    }
}

/// `X-Voice-Dictionary`: base64 of UTF-8, one entry per line, at most 500 lines.
pub fn decode_dictionary_header(value: Option<&str>) -> Vec<String> {
    let Some(v) = value.filter(|v| !v.is_empty()) else {
        return Vec::new();
    };
    let text = String::from_utf8_lossy(&js::base64_lenient(v)).into_owned();
    text.split('\n')
        .map(|l| l.strip_suffix('\r').unwrap_or(l).to_owned())
        .take(500)
        .collect()
}

fn content_length(h: &HeaderMap) -> f64 {
    header_first(h, "content-length").map_or(0.0, |v| js::number(&v))
}

fn sse_headers(res: &mut Response<Body>) {
    let h = res.headers_mut();
    h.insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("text/event-stream; charset=utf-8"),
    );
    h.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    h.insert(header::CONNECTION, HeaderValue::from_static("keep-alive"));
    h.insert(
        HeaderName::from_static("x-accel-buffering"),
        HeaderValue::from_static("no"),
    );
}

/// SSE body: `first`, then each broadcast item as `event: <name>`, `: ping` every 25 s.
/// Ends (and drops the subscription) when the client disconnects or the relay shuts down.
fn sse<T: serde::Serialize + Send + Sync + 'static>(
    name: &'static str,
    first: Bytes,
    rx: broadcast::Receiver<Arc<T>>,
    stop: watch::Receiver<bool>,
) -> Response<Body> {
    struct State<T> {
        rx: broadcast::Receiver<Arc<T>>,
        stop: watch::Receiver<bool>,
        ping: tokio::time::Interval,
        first: Option<Bytes>,
    }
    let mut ping = tokio::time::interval_at(
        tokio::time::Instant::now() + Duration::from_secs(25),
        Duration::from_secs(25),
    );
    ping.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Delay);
    let state = State {
        rx,
        stop,
        ping,
        first: Some(first),
    };
    let stream = futures_util::stream::unfold(state, move |mut st| async move {
        if let Some(first) = st.first.take() {
            return Some((Ok::<_, Infallible>(Frame::data(first)), st));
        }
        loop {
            if *st.stop.borrow() {
                return None;
            }
            tokio::select! {
                _ = st.stop.changed() => return None,
                _ = st.ping.tick() => return Some((Ok(Frame::data(Bytes::from_static(b": ping\n\n"))), st)),
                item = st.rx.recv() => match item {
                    Ok(v) => {
                        let mut line = format!("event: {name}\ndata: ").into_bytes();
                        line.extend_from_slice(&js::stringify(&*v));
                        line.extend_from_slice(b"\n\n");
                        return Some((Ok(Frame::data(Bytes::from(line))), st));
                    }
                    Err(broadcast::error::RecvError::Lagged(_)) => {}
                    Err(broadcast::error::RecvError::Closed) => return None,
                },
            }
        }
    });
    let mut res = Response::new(BodyExt::boxed_unsync(StreamBody::new(stream)));
    sse_headers(&mut res);
    res
}

fn ok_json(body: Value) -> Outcome {
    Ok(Some(send(200, &body)))
}

fn method_not_allowed() -> Outcome {
    ok_json_status(405, json!({ "error": "method_not_allowed" }))
}

fn ok_json_status(status: u16, body: Value) -> Outcome {
    Ok(Some(send(status, &body)))
}

fn query_get(url: &url::Url, key: &str) -> Option<String> {
    url.query_pairs()
        .find(|(k, _)| k == key)
        .map(|(_, v)| v.into_owned())
}

/// Parses the target like `new URL(req.url, 'http://relay.local')`.
fn parse_target(uri: &http::Uri) -> Option<url::Url> {
    let base = url::Url::parse("http://relay.local/").ok()?;
    let raw = uri
        .path_and_query()
        .map_or("/", http::uri::PathAndQuery::as_str);
    let target = if uri.scheme().is_some() {
        uri.to_string()
    } else {
        raw.to_owned()
    };
    base.join(&target).ok()
}

pub async fn handle(app: Arc<App>, conn: Conn, req: http::Request<Incoming>) -> Response<Body> {
    let started = Instant::now();
    let deadline = started + REQUEST_TIMEOUT;
    let Some(url) = parse_target(req.uri()) else {
        return not_found();
    };
    let path = url.path().to_owned();
    let mut extra = HeaderMap::new();
    // Pairing contract version: the phone falls back to ?secret= only on a 404 without it.
    if path == "/v1/pair" || path.starts_with("/v1/pair/") {
        extra.insert(
            HeaderName::from_static("x-pair-v"),
            HeaderValue::from_static(PAIR_CONTRACT_VERSION),
        );
    }
    let outcome = route(&app, conn, req, &url, &path, deadline, &mut extra).await;
    let mut res = match outcome {
        Ok(Some(res)) => res,
        Ok(None) => not_found(),
        Err(Fail::Relay(e)) => error_response(&e),
        Err(Fail::Timeout) => return request_timeout(),
    };
    for (k, v) in &extra {
        if !res.headers().contains_key(k) {
            res.headers_mut().insert(k.clone(), v.clone());
        }
    }
    res
}

#[allow(clippy::too_many_lines)]
async fn route(
    app: &App,
    conn: Conn,
    req: http::Request<Incoming>,
    url: &url::Url,
    path: &str,
    deadline: Instant,
    extra: &mut HeaderMap,
) -> Outcome {
    let (parts, body) = req.into_parts();
    let (method, h) = (&parts.method, &parts.headers);
    if path == "/healthz" && method == Method::GET {
        return ok_json(json!({ "ok": true }));
    }
    if path == "/.well-known/suite-service.json" && method == Method::GET {
        let mut capabilities = vec!["transcription", "keyboard-profile", "stickers"];
        if app.clips.is_some() {
            capabilities.push("clipboard");
        }
        if app.search.is_some() {
            capabilities.push("media-search");
        }
        return ok_json(json!({
            "suite": "selfstream",
            "schemaVersion": 1,
            "app": "dita",
            "displayName": "Dita Keyboard",
            "version": app.version,
            "pairing": { "version": 2, "scheme": "dita://pair", "claimPath": "/v1/pair/claim" },
            "capabilities": capabilities,
            "healthPath": "/healthz",
            "license": "AGPL-3.0-or-later",
        }));
    }
    let pair_secret = || {
        header_joined(h, "x-pair-secret")
            .map(|v| js::trim(&v).to_owned())
            .filter(|v| !v.is_empty())
            .or_else(|| query_get(url, "secret").filter(|s| !s.is_empty()))
            .unwrap_or_default()
    };
    if let Some(pairing) = &app.pairing {
        if path == "/v1/pair/claim" {
            if method != Method::POST {
                return method_not_allowed();
            }
            if !app.claim_limit.allow(&client_ip(&conn, h)) {
                return Err(RelayError::new(
                    "rate_limited",
                    "Muitas tentativas; espere um minuto",
                    429,
                )
                .into());
            }
            let body = read_json(body, 4096, deadline).await?;
            return ok_json_status(202, pairing.claim(&body)?);
        }
        let claim_id = path.strip_prefix("/v1/pair/claim/");
        if let Some(id) = claim_id
            .and_then(|r| r.strip_suffix("/ack"))
            .filter(|id| is_hex32(id))
        {
            if method != Method::POST {
                return method_not_allowed();
            }
            if !app.poll_limit.allow(&client_ip(&conn, h)) {
                return Err(RelayError::new(
                    "rate_limited",
                    "Muitas consultas; espere um minuto",
                    429,
                )
                .into());
            }
            pairing.ack(id, &pair_secret())?;
            return ok_json(json!({ "ok": true }));
        }
        if let Some(id) = claim_id.filter(|id| is_hex32(id)) {
            if method != Method::GET {
                return method_not_allowed();
            }
            if !app.poll_limit.allow(&client_ip(&conn, h)) {
                return Err(RelayError::new(
                    "rate_limited",
                    "Muitas consultas; espere um minuto",
                    429,
                )
                .into());
            }
            let (status, token) = pairing.poll(id, &pair_secret())?;
            return ok_json(match token {
                Some(token) if status == Status::Approved => {
                    json!({ "status": status.as_str(), "token": token, "name": app.pair_name })
                }
                _ => json!({ "status": status.as_str() }),
            });
        }
        if path.starts_with("/v1/admin/") {
            // only the desktop app, on this computer, with the master token
            if !is_local(&conn, h) || !app.is_master(h) {
                return ok_json_status(
                    403,
                    json!({ "error": "forbidden", "message": "Só o app do computador" }),
                );
            }
            if path == "/v1/admin/pair/secret" && method == Method::POST {
                return ok_json(pairing.create_secret()?);
            }
            if path == "/v1/admin/pair/requests" && method == Method::GET {
                return ok_json(json!({ "requests": pairing.pending() }));
            }
            if let Some(rest) = path.strip_prefix("/v1/admin/pair/requests/")
                && let Some((id, action)) = rest
                    .split_once('/')
                    .filter(|(id, a)| is_hex32(id) && matches!(*a, "approve" | "deny"))
                && method == Method::POST
            {
                if action == "approve" {
                    return ok_json(json!({ "device": pairing.approve(id)? }));
                }
                pairing.deny(id)?;
                return ok_json(json!({ "ok": true }));
            }
            if path == "/v1/admin/devices" && method == Method::GET {
                return ok_json(json!({ "devices": pairing.devices() }));
            }
            if let Some(id) = path
                .strip_prefix("/v1/admin/devices/")
                .filter(|id| id.len() == 16 && is_lower_hex(id))
                && method == Method::DELETE
            {
                if !pairing.revoke(id)? {
                    return Err(
                        RelayError::new("unknown_device", "Aparelho não encontrado", 404).into(),
                    );
                }
                return ok_json(json!({ "ok": true }));
            }
            return ok_json_status(404, json!({ "error": "not_found" }));
        }
    }
    if !ROUTES.contains(&path) {
        return Ok(None);
    }
    if app.clips.is_none() && path.starts_with("/v1/clip") {
        return Ok(None);
    }
    if app.search.is_none() && path == "/v1/search" {
        return Ok(None);
    }
    if !app.authorized(&conn, h) {
        return ok_json_status(
            401,
            json!({ "error": "unauthorized", "message": "Token inválido" }),
        );
    }
    if path == "/v1/complete" && method == Method::POST {
        let payload = read_json(body, complete::MAX_BODY_BYTES, deadline).await?;
        let input = complete::parse_request(&payload)?;
        let out = app.core.complete(&input).await?;
        return ok_json(out.to_json());
    }
    if path == "/v1/rewrite/models" && method == Method::GET {
        let agent = query_get(url, "agent")
            .filter(|a| !a.is_empty())
            .unwrap_or_else(|| "server".into());
        return ok_json(app.core.writing_models(&agent).await?);
    }
    if path == "/v1/rewrite" && method == Method::POST {
        let input = rewrite::parse(&read_json(body, 32 * 1024, deadline).await?)?;
        return ok_json(json!({ "text": app.core.rewrite(input).await? }));
    }
    if path == "/v1/providers" && method == Method::GET {
        return ok_json(json!({ "providers": app.core.providers().await }));
    }
    if path == "/v1/profile" {
        if method == Method::GET {
            return ok_json(js_value(&*app.profile.current().await));
        }
        if method == Method::PUT {
            if content_length(h) > MAX_PROFILE_BYTES as f64 {
                return Err(
                    RelayError::new("body_too_large", "Perfil maior que 256 KB", 413).into(),
                );
            }
            let payload = read_json(body, MAX_PROFILE_BYTES, deadline).await?;
            return match app.profile.put(Value::Object(payload)).await? {
                WriteOutcome::Applied(state) => ok_json(js_value(&*state)),
                WriteOutcome::Conflict(current) => {
                    let mut body = Map::new();
                    body.insert("error".into(), Value::from("version_conflict"));
                    body.insert(
                        "message".into(),
                        Value::from("O perfil mudou em outro aparelho; refaça o merge"),
                    );
                    if let Value::Object(state) = js_value(&*current) {
                        body.extend(state);
                    }
                    ok_json_status(409, Value::Object(body))
                }
            };
        }
    }
    if path == "/v1/profile/events" && method == Method::GET {
        // current state on connect, then every new version
        let (current, changes) = app.profile.subscribe().await;
        let mut first = b"event: profile\ndata: ".to_vec();
        first.extend_from_slice(&js::stringify(&*current));
        first.extend_from_slice(b"\n\n");
        return Ok(Some(sse(
            "profile",
            Bytes::from(first),
            changes,
            app.shutdown.clone(),
        )));
    }
    if let Some(clips) = &app.clips {
        if path == "/v1/clip/sync" && method == Method::POST {
            clips
                .import_peer(&Value::Object(
                    read_json(body, clips::MAX_BYTES, deadline).await?,
                ))
                .await?;
            return ok_json(json!({ "ok": true }));
        }
        if path == "/v1/clip" {
            extra.insert(
                HeaderName::from_static("dita-clip-protocol"),
                HeaderValue::from_static("2"),
            );
            extra.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
            if method == Method::GET {
                let since = js::number(&query_get(url, "since").unwrap_or_else(|| "0".into()));
                let list = clips
                    .list(if since.is_finite() { since } else { 0.0 })
                    .await;
                let mut res = send(200, &Value::Null);
                let body = [b"{\"clips\":".as_slice(), &js::stringify(&list), b"}"].concat();
                res.headers_mut()
                    .insert(header::CONTENT_LENGTH, HeaderValue::from(body.len()));
                *res.body_mut() = full(body);
                return Ok(Some(res));
            }
            if method == Method::POST {
                if content_length(h) > clips::MAX_BYTES as f64 {
                    return Err(
                        RelayError::new("clip_too_large", "Texto grande demais", 413).into(),
                    );
                }
                let clip = clips
                    .put(&Value::Object(
                        read_json(body, clips::MAX_BYTES, deadline).await?,
                    ))
                    .await?;
                return ok_json(json!({ "id": clip.id, "at": clip.at }));
            }
            return method_not_allowed();
        }
        if path == "/v1/clip/events" && method == Method::GET {
            // every new item; reconnecting clients catch up with GET /v1/clip?since=
            return Ok(Some(sse(
                "clip",
                Bytes::from_static(b": ok\n\n"),
                clips.subscribe(),
                app.shutdown.clone(),
            )));
        }
    }
    if let Some(search) = &app.search
        && path == "/v1/search"
    {
        if method != Method::GET {
            return method_not_allowed();
        }
        let (source, q, limit) = search::parse_params(|k| query_get(url, k))?;
        let results = search.search(&source, &q, limit).await?;
        return ok_json(json!({ "results": &*results }));
    }
    if path == "/v1/pair" && method == Method::GET {
        return ok_json(
            json!({ "name": app.pair_name, "version": app.version, "providers": app.core.providers().await }),
        );
    }
    if path == "/v1/transcribe" && method == Method::POST {
        let provider = query_get(url, "provider").unwrap_or_else(|| "chatgpt".into());
        if !PROVIDERS.contains(&provider.as_str()) {
            return Err(RelayError::new(
                "unknown_provider",
                format!("Provider inválido: {provider}"),
                400,
            )
            .into());
        }
        let audio = read_media(body, MAX_AUDIO, "audio", deadline).await?;
        let result = app
            .core
            .transcribe(TranscribeInput {
                audio,
                provider,
                language: query_get(url, "language"),
                dictionary: decode_dictionary_header(
                    header_joined(h, "x-voice-dictionary").as_deref(),
                ),
                postprocess: matches!(
                    query_get(url, "postprocess").as_deref(),
                    Some("1" | "true" | "on")
                ),
            })
            .await?;
        return ok_json(result);
    }
    if path == "/v1/sticker" && method == Method::POST {
        let num = |name: &str| -> Result<Option<f64>> {
            match query_get(url, name) {
                None => Ok(None),
                Some(v) if v.is_empty() => Ok(None),
                Some(v) => {
                    let n = js::number(&v);
                    if n.is_finite() {
                        Ok(Some(n))
                    } else {
                        Err(RelayError::new(
                            "invalid_param",
                            format!("Parâmetro {name} inválido"),
                            400,
                        ))
                    }
                }
            }
        };
        let start = num("start")?;
        let duration = num("duration")?;
        let media = read_media(body, MAX_STICKER, "media", deadline).await?;
        let ffmpeg = app.ffmpeg_bin.clone().unwrap_or_else(|| "ffmpeg".into());
        let mime = header_first(h, "content-type");
        let made = sticker::make(media, mime.as_deref(), start, duration, &ffmpeg).await?;
        let len = made.webp.len();
        let mut res = Response::new(full(made.webp));
        let hh = res.headers_mut();
        hh.insert(header::CONTENT_TYPE, HeaderValue::from_static("image/webp"));
        hh.insert(header::CONTENT_LENGTH, HeaderValue::from(len));
        hh.insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
        hh.insert(
            HeaderName::from_static("x-sticker-animated"),
            HeaderValue::from_static(if made.animated { "1" } else { "0" }),
        );
        hh.insert(
            HeaderName::from_static("x-sticker-bytes"),
            HeaderValue::from(len),
        );
        return Ok(Some(res));
    }
    method_not_allowed()
}

fn js_value<T: serde::Serialize>(v: &T) -> Value {
    serde_json::to_value(v).unwrap_or(Value::Null)
}

fn is_lower_hex(s: &str) -> bool {
    s.bytes()
        .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

fn is_hex32(s: &str) -> bool {
    s.len() == 32 && is_lower_hex(s)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn bearer_parsing_matches_the_regex() {
        assert_eq!(bearer_of(Some("Bearer abc")), Some("abc".into()));
        assert_eq!(bearer_of(Some("bearer   abc ")), Some("abc".into()));
        assert_eq!(bearer_of(Some("Bearer")), None);
        assert_eq!(bearer_of(Some("Bearerabc")), None);
        assert_eq!(bearer_of(Some("Basic abc")), None);
        assert!(token_matches("secret-token", Some("Bearer secret-token")));
        assert!(!token_matches("secret-token", Some("Bearer other")));
        assert!(!token_matches("", Some("Bearer ")));
    }

    #[test]
    fn local_and_client_ip() {
        let local = Conn {
            remote: "127.0.0.1:5000".parse().expect("addr"),
            tls: false,
        };
        let mut h = HeaderMap::new();
        assert!(is_local(&local, &h));
        assert!(!is_local(&Conn { tls: true, ..local }, &h));
        h.append(
            "x-forwarded-for",
            HeaderValue::from_static("1.1.1.1, 100.64.0.9"),
        );
        assert!(!is_local(&local, &h));
        assert_eq!(client_ip(&local, &h), "100.64.0.9");
        let remote = Conn {
            remote: "10.0.0.2:1".parse().expect("addr"),
            tls: false,
        };
        assert_eq!(client_ip(&remote, &h), "10.0.0.2");
        let mut ts = HeaderMap::new();
        ts.insert(
            "tailscale-user-login",
            HeaderValue::from_static("eu@example.com"),
        );
        assert_eq!(client_ip(&local, &ts), "ts:eu@example.com");
    }

    #[test]
    fn android_detection() {
        assert!(word_android("(Linux; U; Android 14; Pixel)"));
        assert!(!word_android("(AndroidX)"));
        assert!(tailnet_ip("100.100.1.2"));
        assert!(!tailnet_ip("100.128.1.2"));
        assert!(tailnet_ip("fd7a:115c:a1e0::1"));
    }

    #[test]
    fn dictionary_header() {
        assert_eq!(
            decode_dictionary_header(Some("cGx1Z2luDQpmb3Jr")),
            vec!["plugin", "fork"]
        );
        assert!(decode_dictionary_header(None).is_empty());
    }

    #[test]
    fn targets_parse_like_whatwg() {
        let u = parse_target(&"/v1/../healthz?x=1".parse().expect("uri")).expect("url");
        assert_eq!(u.path(), "/healthz");
        let u = parse_target(&"/v1/%2e%2e/healthz".parse().expect("uri")).expect("url");
        assert_eq!(u.path(), "/healthz");
    }
}
