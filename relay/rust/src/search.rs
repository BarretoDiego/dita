//! Keyboard search (relay/src/core/search.ts): YouTube/YouTube Music through yt-dlp, Spotify
//! through the Web API. Results live 10 minutes in memory; the query never reaches the log.

use std::{
    collections::{HashMap, VecDeque},
    sync::Arc,
    time::Duration,
};

use base64::Engine;
use serde_json::{Map, Value, json};
use tokio::sync::{Mutex, Semaphore, watch};

use crate::{
    error::{RelayError, Result},
    js, log,
    proc::{Exec, Failure},
    upstream::{self, Http},
};

pub const MAX_CHARS: usize = 200;
pub const DEFAULT_LIMIT: u32 = 8;
pub const MAX_LIMIT: u32 = 10;
pub const CACHE_TTL_MS: i64 = 10 * 60_000;
pub const CACHE_MAX: usize = 200;
const YTDLP_PARALLEL: usize = 3;
const YTDLP_TIMEOUT: Duration = Duration::from_secs(15);
const SPOTIFY_TIMEOUT: Duration = Duration::from_secs(10);
const YTDLP_MAX_OUTPUT: usize = 8 * 1024 * 1024;

pub fn parse_params(get: impl Fn(&str) -> Option<String>) -> Result<(String, String, u32)> {
    let source = get("source").unwrap_or_default();
    let q = get("q")
        .map(|q| js::trim(&q).to_owned())
        .unwrap_or_default();
    if !matches!(source.as_str(), "youtube" | "ytmusic" | "spotify")
        || q.is_empty()
        || js::utf16_len(&q) > MAX_CHARS
    {
        return Err(RelayError::new("invalid_search", "Busca inválida", 400));
    }
    let raw = get("limit").unwrap_or_default();
    let n = js::number(&raw);
    let limit = if !raw.is_empty() && n.is_finite() {
        js::round(n).clamp(1.0, f64::from(MAX_LIMIT)) as u32
    } else {
        DEFAULT_LIMIT
    };
    Ok((source, q, limit))
}

fn s(v: Option<&Value>) -> String {
    v.and_then(Value::as_str)
        .map(|x| js::trim(x).to_owned())
        .unwrap_or_default()
}

fn duration(v: Option<&Value>) -> Option<i64> {
    v.and_then(Value::as_f64)
        .filter(|x| x.is_finite() && *x >= 0.0)
        .map(|x| js::round(x) as i64)
}

fn video_id(id: &str) -> bool {
    (6..=32).contains(&id.len())
        && id
            .bytes()
            .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

fn result(
    title: String,
    subtitle: String,
    url: String,
    thumb: Option<String>,
    secs: Option<i64>,
) -> Value {
    let mut r = Map::new();
    r.insert("title".into(), Value::from(title));
    r.insert("subtitle".into(), Value::from(subtitle));
    r.insert("url".into(), Value::from(url));
    if let Some(t) = thumb {
        r.insert("thumb".into(), Value::from(t));
    }
    if let Some(d) = secs {
        r.insert("durationS".into(), Value::from(d));
    }
    Value::Object(r)
}

pub fn map_ytdlp(source: &str, json: &str, limit: usize) -> std::result::Result<Vec<Value>, ()> {
    let v: Value = serde_json::from_str(json).map_err(|_| ())?;
    let host = if source == "ytmusic" {
        "https://music.youtube.com"
    } else {
        "https://www.youtube.com"
    };
    let mut out = Vec::new();
    let entries = v
        .get("entries")
        .and_then(Value::as_array)
        .cloned()
        .unwrap_or_default();
    for e in entries.iter().filter(|e| e.is_object()) {
        let id = s(e.get("id"));
        if !video_id(&id) {
            continue;
        }
        let artists = if source == "ytmusic" {
            e.get("artists")
                .and_then(Value::as_array)
                .map(|list| {
                    list.iter()
                        .map(|a| a.as_str().map_or_else(|| s(a.get("name")), str::to_owned))
                        .filter(|a| !a.is_empty())
                        .collect::<Vec<_>>()
                        .join(", ")
                })
                .unwrap_or_default()
        } else {
            String::new()
        };
        let subtitle = [artists, s(e.get("channel")), s(e.get("uploader"))]
            .into_iter()
            .find(|x| !x.is_empty())
            .unwrap_or_default();
        out.push(result(
            s(e.get("title")),
            subtitle,
            format!("{host}/watch?v={id}"),
            Some(format!("https://i.ytimg.com/vi/{id}/mqdefault.jpg")),
            duration(e.get("duration")),
        ));
        if out.len() >= limit {
            break;
        }
    }
    Ok(out)
}

fn spotify_thumb(images: Option<&Value>) -> Option<String> {
    let list = images?.as_array().filter(|l| !l.is_empty())?;
    let ok: Vec<&Value> = list
        .iter()
        .filter(|i| {
            i.get("width")
                .and_then(Value::as_f64)
                .is_some_and(|w| w >= 64.0)
                && !s(i.get("url")).is_empty()
        })
        .collect();
    let pick = if ok.is_empty() {
        list.last()
    } else {
        ok.iter().copied().reduce(|a, b| {
            let w = |x: &Value| x.get("width").and_then(Value::as_f64).unwrap_or(f64::NAN);
            if w(b) < w(a) { b } else { a }
        })
    };
    Some(s(pick.and_then(|p| p.get("url")))).filter(|u| !u.is_empty())
}

pub fn map_spotify(body: &Value) -> Vec<Value> {
    let Some(items) = body.pointer("/tracks/items").and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for t in items {
        let url = s(t.pointer("/external_urls/spotify"));
        if url.is_empty() {
            continue;
        }
        let artists = t
            .get("artists")
            .and_then(Value::as_array)
            .map(|l| {
                l.iter()
                    .map(|a| s(a.get("name")))
                    .filter(|n| !n.is_empty())
                    .collect::<Vec<_>>()
                    .join(", ")
            })
            .unwrap_or_default();
        let secs = t
            .get("duration_ms")
            .and_then(Value::as_f64)
            .filter(|x| x.is_finite() && *x >= 0.0)
            .map(|ms| js::round(ms / 1000.0) as i64);
        out.push(result(
            s(t.get("name")),
            artists,
            url,
            spotify_thumb(t.pointer("/album/images")),
            secs,
        ));
    }
    out
}

/// `VOICE_YTDLP_BIN`, else `~/.local/bin/yt-dlp` when present, else `yt-dlp` on PATH.
pub fn ytdlp_bin() -> String {
    if let Some(b) = std::env::var("VOICE_YTDLP_BIN")
        .ok()
        .filter(|b| !b.is_empty())
    {
        return b;
    }
    let home = std::env::var_os("HOME")
        .filter(|h| !h.is_empty())
        .map_or_else(js::homedir, std::path::PathBuf::from);
    let local = home.join(".local").join("bin").join("yt-dlp");
    if local.exists() {
        local.display().to_string()
    } else {
        "yt-dlp".into()
    }
}

/// Results by key, plus insertion order for FIFO eviction.
type Cache = (HashMap<String, (i64, Arc<Vec<Value>>)>, VecDeque<String>);
type Shared = watch::Receiver<Option<std::result::Result<Arc<Vec<Value>>, ()>>>;

pub struct Search {
    http: Http,
    spotify: Option<(String, String)>,
    cache: Mutex<Cache>,
    inflight: Mutex<HashMap<String, Shared>>,
    slots: Semaphore,
    token: Mutex<Option<(String, i64)>>,
}

impl Search {
    pub fn new(http: Http) -> Self {
        let id = std::env::var("VOICE_SPOTIFY_CLIENT_ID")
            .ok()
            .filter(|v| !v.is_empty());
        let secret = std::env::var("VOICE_SPOTIFY_CLIENT_SECRET")
            .ok()
            .filter(|v| !v.is_empty());
        Self {
            http,
            spotify: id.zip(secret),
            cache: Mutex::new((HashMap::new(), VecDeque::new())),
            inflight: Mutex::new(HashMap::new()),
            slots: Semaphore::new(YTDLP_PARALLEL),
            token: Mutex::new(None),
        }
    }

    pub async fn search(
        self: &Arc<Self>,
        source: &str,
        q: &str,
        limit: u32,
    ) -> Result<Arc<Vec<Value>>> {
        if source == "spotify" && self.spotify.is_none() {
            return Err(RelayError::new(
                "spotify_off",
                "Spotify não configurado neste relay",
                404,
            ));
        }
        let q = js::trim(q).to_owned();
        let key = format!("{source}|{limit}|{}", q.to_lowercase());
        {
            let mut cache = self.cache.lock().await;
            if let Some((at, results)) = cache.0.get(&key) {
                if js::now_ms() - at < CACHE_TTL_MS {
                    return Ok(Arc::clone(results));
                }
                cache.0.remove(&key);
                cache.1.retain(|k| k != &key);
            }
        }
        let failed = || RelayError::new("search_failed", "Não consegui buscar agora", 502);
        let mut rx = {
            let mut inflight = self.inflight.lock().await;
            if let Some(rx) = inflight.get(&key) {
                rx.clone()
            } else {
                let (tx, rx) = watch::channel(None);
                inflight.insert(key.clone(), rx.clone());
                let (this, source, key) = (Arc::clone(self), source.to_owned(), key.clone());
                // Detached like the shared Node promise: the first caller leaving does not cancel it.
                tokio::spawn(async move {
                    let fresh = this.fresh(&source, &q, limit).await.map(Arc::new);
                    if let Ok(results) = &fresh {
                        let mut cache = this.cache.lock().await;
                        cache
                            .0
                            .insert(key.clone(), (js::now_ms(), Arc::clone(results)));
                        cache.1.retain(|k| k != &key);
                        cache.1.push_back(key.clone());
                        while cache.0.len() > CACHE_MAX {
                            let Some(oldest) = cache.1.pop_front() else {
                                break;
                            };
                            cache.0.remove(&oldest);
                        }
                    }
                    this.inflight.lock().await.remove(&key);
                    let _ = tx.send(Some(fresh));
                });
                rx
            }
        };
        loop {
            if let Some(done) = rx.borrow().clone() {
                return done.map_err(|()| failed());
            }
            if rx.changed().await.is_err() {
                return Err(failed());
            }
        }
    }

    async fn fresh(
        &self,
        source: &str,
        q: &str,
        limit: u32,
    ) -> std::result::Result<Vec<Value>, ()> {
        let started = js::now_ms();
        let result = if source == "spotify" {
            self.spotify(q, limit).await
        } else {
            let args: Vec<String> = if source == "youtube" {
                vec![
                    "--flat-playlist".into(),
                    "-J".into(),
                    "--no-warnings".into(),
                    format!("ytsearch{limit}:{q}"),
                ]
            } else {
                let encoded: String = url::form_urlencoded::byte_serialize(q.as_bytes())
                    .collect::<String>()
                    .replace('+', "%20");
                let encoded = encoded
                    .replace("%21", "!")
                    .replace("%27", "'")
                    .replace("%28", "(")
                    .replace("%29", ")")
                    .replace("%7E", "~")
                    .replace("%2A", "*");
                vec![
                    "--flat-playlist".into(),
                    "-J".into(),
                    "--no-warnings".into(),
                    "--playlist-end".into(),
                    limit.to_string(),
                    format!("https://music.youtube.com/search?q={encoded}#songs"),
                ]
            };
            match self.slots.acquire().await {
                Ok(_permit) => match run_ytdlp(&ytdlp_bin(), args).await {
                    Ok(out) => map_ytdlp(source, &out, limit as usize),
                    Err(()) => Err(()),
                },
                Err(_) => Err(()),
            }
        };
        if result.is_err() {
            log::warn(
                "busca falhou",
                Some(json!({ "source": source, "ms": js::now_ms() - started })),
            );
        }
        result
    }

    async fn access(&self) -> std::result::Result<String, ()> {
        let mut token = self.token.lock().await;
        if let Some((value, until)) = token.as_ref()
            && js::now_ms() < *until
        {
            return Ok(value.clone());
        }
        let (id, secret) = self.spotify.as_ref().ok_or(())?;
        let basic = base64::engine::general_purpose::STANDARD.encode(format!("{id}:{secret}"));
        let res = self
            .http
            .follow
            .post(upstream::url("https://accounts.spotify.com/api/token"))
            .timeout(SPOTIFY_TIMEOUT)
            .header("Authorization", format!("Basic {basic}"))
            .header("Content-Type", "application/x-www-form-urlencoded")
            .body("grant_type=client_credentials")
            .send()
            .await
            .map_err(|_| ())?;
        if !res.status().is_success() {
            return Err(());
        }
        let body: Value =
            serde_json::from_slice(&res.bytes().await.map_err(|_| ())?).map_err(|_| ())?;
        let value = s(body.get("access_token"));
        if value.is_empty() {
            return Err(());
        }
        let ttl = body
            .get("expires_in")
            .and_then(Value::as_f64)
            .map_or(3_600_000.0, |e| e * 1000.0);
        *token = Some((value.clone(), js::now_ms() + ttl as i64 - 60_000));
        Ok(value)
    }

    async fn spotify(&self, q: &str, limit: u32) -> std::result::Result<Vec<Value>, ()> {
        let token = self.access().await?;
        let qs: String = url::form_urlencoded::Serializer::new(String::new())
            .append_pair("type", "track")
            .append_pair("market", "BR")
            .append_pair("limit", &limit.to_string())
            .append_pair("q", q)
            .finish();
        let res = self
            .http
            .follow
            .get(upstream::url(&format!(
                "https://api.spotify.com/v1/search?{qs}"
            )))
            .timeout(SPOTIFY_TIMEOUT)
            .header("Authorization", format!("Bearer {token}"))
            .send()
            .await
            .map_err(|_| ())?;
        if res.status().as_u16() == 401 {
            *self.token.lock().await = None;
        }
        if !res.status().is_success() {
            return Err(());
        }
        let body: Value =
            serde_json::from_slice(&res.bytes().await.map_err(|_| ())?).map_err(|_| ())?;
        Ok(map_spotify(&body)
            .into_iter()
            .take(limit as usize)
            .collect())
    }
}

/// No shell; on timeout the whole process group dies (PyInstaller's child would hold the pipe).
pub async fn run_ytdlp(bin: &str, args: Vec<String>) -> std::result::Result<String, ()> {
    let mut exec = Exec::new(bin, args);
    exec.group = true;
    exec.kill_signal = libc::SIGKILL;
    exec.timeout = Some(YTDLP_TIMEOUT);
    exec.max_buffer = YTDLP_MAX_OUTPUT;
    let out = exec.run().await;
    match out.failure {
        None => Ok(String::from_utf8_lossy(&out.stdout).into_owned()),
        Some(Failure::Spawn(_) | Failure::Timeout | Failure::MaxBuffer | Failure::Exit(_)) => {
            Err(())
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn params(pairs: &[(&str, &str)]) -> Result<(String, String, u32)> {
        let owned: Vec<(String, String)> = pairs
            .iter()
            .map(|(k, v)| ((*k).to_owned(), (*v).to_owned()))
            .collect();
        parse_params(|k| owned.iter().find(|(x, _)| x == k).map(|(_, v)| v.clone()))
    }

    #[test]
    fn params_clamp_like_node() {
        assert_eq!(
            params(&[("source", "youtube"), ("q", " lofi "), ("limit", "0")]).expect("ok"),
            ("youtube".into(), "lofi".into(), 1)
        );
        assert_eq!(
            params(&[("source", "spotify"), ("q", "x"), ("limit", "abc")])
                .expect("ok")
                .2,
            8
        );
        assert_eq!(
            params(&[("source", "spotify"), ("q", "x"), ("limit", "99")])
                .expect("ok")
                .2,
            10
        );
        assert_eq!(
            params(&[("source", "spotify"), ("q", "x"), ("limit", "2.5")])
                .expect("ok")
                .2,
            3
        );
        assert!(params(&[("source", "vimeo"), ("q", "x")]).is_err());
        assert!(params(&[("source", "youtube"), ("q", &"x".repeat(201))]).is_err());
    }

    #[test]
    fn maps_ytdlp_and_spotify() {
        let yt = r#"{"entries":[{"id":"abc123def45","title":" T ","artists":[{"name":"A"},"B"],"duration":61.6},{"id":"bad id"},{"id":"zzzzzz","channel":"C"}]}"#;
        let r = map_ytdlp("ytmusic", yt, 8).expect("json");
        assert_eq!(
            r[0],
            json!({"title":"T","subtitle":"A, B","url":"https://music.youtube.com/watch?v=abc123def45","thumb":"https://i.ytimg.com/vi/abc123def45/mqdefault.jpg","durationS":62})
        );
        assert_eq!(r.len(), 2);
        let sp = json!({"tracks":{"items":[{"name":"N","artists":[{"name":"X"}],"external_urls":{"spotify":"https://open.spotify.com/track/1"},
            "album":{"images":[{"url":"big","width":640},{"url":"mid","width":300},{"url":"tiny","width":32}]},"duration_ms":1500}]}});
        assert_eq!(
            map_spotify(&sp)[0],
            json!({"title":"N","subtitle":"X","url":"https://open.spotify.com/track/1","thumb":"mid","durationS":2})
        );
    }
}
