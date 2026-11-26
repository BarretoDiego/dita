//! Relay-to-relay clipboard link (relay/src/core/clip-network.ts). Bidirectional; each relay
//! keeps serving its own clients while the link is down. Configured with
//! `DITA_CLIP_PEER_URL` (HTTPS) and `DITA_CLIP_PEER_TOKEN`.

use std::{sync::Arc, time::Duration};

use serde_json::Value;
use tokio::sync::watch;

use crate::{
    clips::{self, ClipBox},
    js, log,
    upstream::Http,
};

pub fn validate(address: &str, token: &str) -> Option<String> {
    let base = url::Url::parse(address).ok()?;
    if base.scheme() != "https"
        || !base.username().is_empty()
        || base.password().is_some()
        || base.query().is_some_and(|q| !q.is_empty())
        || base.fragment().is_some_and(|f| !f.is_empty())
        || token.is_empty()
    {
        return None;
    }
    Some(format!("{}/v1/clip", base.as_str().trim_end_matches('/')))
}

struct Link {
    url: String,
    token: String,
    http: Http,
    remote_cursor: i64,
    local_cursor: f64,
    remote_head: Option<(i64, String)>,
}

impl Link {
    async fn request(
        &self,
        path: &str,
        clip: Option<&clips::Clip>,
    ) -> Result<reqwest::Response, String> {
        let url = format!("{}{path}", self.url);
        let req = match clip {
            Some(c) => self.http.strict.post(url).body(js::stringify(c)),
            None => self.http.strict.get(url),
        };
        let res = req
            .header("Authorization", format!("Bearer {}", self.token))
            .header("Content-Type", "application/json")
            .timeout(Duration::from_secs(7))
            .send()
            .await
            .map_err(|e| e.to_string())?;
        if !res.status().is_success() {
            return Err(format!("HTTP {}", res.status().as_u16()));
        }
        Ok(res)
    }

    async fn sync(&mut self, clips: &ClipBox) -> Result<(), String> {
        let local = clips.list(self.local_cursor).await;
        let reply = self
            .request(&format!("?since={}", self.remote_cursor), None)
            .await?;
        let length = reply
            .headers()
            .get("content-length")
            .and_then(|v| v.to_str().ok())
            .map_or(f64::INFINITY, js::number);
        let max = (clips::MAX_ITEMS * clips::MAX_BYTES + 1024) as f64;
        if reply
            .headers()
            .get("dita-clip-protocol")
            .and_then(|v| v.to_str().ok())
            != Some("2")
            || length > max
        {
            return Err("Servidor incompatível".into());
        }
        let bytes = tokio::time::timeout(Duration::from_secs(7), reply.bytes())
            .await
            .map_err(|_| "timeout")?
            .map_err(|e| e.to_string())?;
        let body: Value = serde_json::from_slice(&bytes).map_err(|e| e.to_string())?;
        let list = body
            .get("clips")
            .and_then(Value::as_array)
            .filter(|l| l.len() <= clips::MAX_ITEMS)
            .ok_or("Histórico inválido")?;
        for c in list.iter().rev() {
            let at = c
                .get("at")
                .and_then(js::safe_integer)
                .filter(|at| *at > 0)
                .ok_or("Cursor inválido")?;
            clips
                .import_peer(c)
                .await
                .map_err(|e| e.message.into_owned())?;
            self.remote_cursor = self.remote_cursor.max(at);
            let id = c
                .get("id")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .to_owned();
            let created = c
                .get("createdAt")
                .and_then(js::safe_integer)
                .unwrap_or_default();
            if self
                .remote_head
                .as_ref()
                .is_none_or(|(hc, hi)| clips::compare((created, &id), (*hc, hi)).is_gt())
            {
                self.remote_head = Some((created, id));
            }
        }
        for c in local.iter().rev() {
            if self
                .remote_head
                .as_ref()
                .is_none_or(|(hc, hi)| clips::compare((c.created_at, &c.id), (*hc, hi)).is_gt())
            {
                let res = self.request("/sync", Some(c)).await?;
                drop(res);
                self.remote_head = Some((c.created_at, c.id.clone()));
            }
            self.local_cursor = self.local_cursor.max(c.at as f64);
        }
        Ok(())
    }
}

/// Starts the link; it stops when `stop` flips to true.
pub fn spawn(
    clips: Arc<ClipBox>,
    url: String,
    token: String,
    http: Http,
    mut stop: watch::Receiver<bool>,
) {
    tokio::spawn(async move {
        let mut link = Link {
            url,
            token,
            http,
            remote_cursor: 0,
            local_cursor: 0.0,
            remote_head: None,
        };
        let mut retry = Duration::from_secs(1);
        let mut failed = false;
        loop {
            let outcome = tokio::select! {
                r = link.sync(&clips) => r,
                _ = stop.changed() => return,
            };
            match outcome {
                Ok(()) => {
                    retry = Duration::from_secs(1);
                    failed = false;
                }
                Err(_) => {
                    if !failed && !*stop.borrow() {
                        log::warn(
                            "Vínculo da área de transferência indisponível. Tentando reconectar.",
                            None,
                        );
                    }
                    failed = true;
                    retry = (retry * 2).min(Duration::from_secs(30));
                }
            }
            tokio::select! {
                () = tokio::time::sleep(retry) => {}
                _ = stop.changed() => return,
            }
        }
    });
}
