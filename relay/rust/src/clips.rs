use std::{
    sync::Arc,
    time::{SystemTime, UNIX_EPOCH},
};

use serde::Serialize;
use serde_json::Value;
use tokio::sync::{Mutex, broadcast};

use crate::ApiError;

pub const MAX_BYTES: usize = 4 * MAX_CHARS + 1024;
const MAX_CHARS: usize = 64 * 1024;
const MAX_ITEMS: usize = 20;
const TTL_MS: i64 = 600_000;

#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Clip {
    pub id: String,
    pub text: String,
    pub from: &'static str,
    pub device: String,
    #[serde(skip_serializing_if = "Option::is_none")]
    pub origin: Option<String>,
    pub created_at: i64,
    pub at: i64,
}

#[derive(Default)]
struct Items {
    clips: Vec<Arc<Clip>>,
    last_received_at: i64,
}

pub struct ClipBox {
    items: Mutex<Items>,
    events: broadcast::Sender<Arc<Clip>>,
}

impl ClipBox {
    pub fn new() -> Self {
        let (events, _) = broadcast::channel(64);
        Self {
            items: Mutex::new(Items::default()),
            events,
        }
    }

    pub fn subscribe(&self) -> broadcast::Receiver<Arc<Clip>> {
        self.events.subscribe()
    }

    pub async fn list(&self, since: f64) -> Vec<Arc<Clip>> {
        let mut items = self.items.lock().await;
        items.sweep(now_ms());
        items
            .clips
            .iter()
            .filter(|clip| (clip.at as f64) > since)
            .cloned()
            .collect()
    }

    pub async fn put(&self, body: &Value) -> Result<Arc<Clip>, ApiError> {
        let now = now_ms();
        let mut bytes = [0_u8; 8];
        getrandom::fill(&mut bytes).map_err(|_| ApiError::internal())?;
        let mut items = self.items.lock().await;
        items.sweep(now);
        let created_at = items
            .clips
            .first()
            .map_or(now, |head| now.max(head.created_at + 1));
        self.insert(&mut items, body, hex::encode(bytes), created_at, now)
    }

    pub async fn import_peer(&self, body: &Value) -> Result<(), ApiError> {
        let now = now_ms();
        let id = body
            .get("id")
            .and_then(Value::as_str)
            .filter(|id| lower_hex(id, 16));
        let created_at = body
            .get("createdAt")
            .and_then(Value::as_i64)
            .filter(|at| *at >= -9_007_199_254_740_991 && *at <= now + 60_000);
        let (Some(id), Some(created_at)) = (id, created_at) else {
            return Err(ApiError::bad_request(
                "invalid_clip",
                "Evento de rede inválido",
            ));
        };
        if created_at <= now - TTL_MS {
            return Ok(());
        }
        let mut items = self.items.lock().await;
        items.sweep(now);
        if items
            .clips
            .first()
            .is_some_and(|head| (created_at, id) <= (head.created_at, head.id.as_str()))
        {
            return Ok(());
        }
        self.insert(&mut items, body, id.to_owned(), created_at, now)?;
        Ok(())
    }

    fn insert(
        &self,
        items: &mut Items,
        body: &Value,
        id: String,
        created_at: i64,
        now: i64,
    ) -> Result<Arc<Clip>, ApiError> {
        let text = body.get("text").and_then(Value::as_str).unwrap_or_default();
        if text.trim().is_empty() {
            return Err(ApiError::bad_request("invalid_clip", "Texto vazio"));
        }
        if text.encode_utf16().count() > MAX_CHARS {
            return Err(ApiError::too_large(
                "clip_too_large",
                "Texto maior que 64 mil caracteres",
            ));
        }
        let from = if body.get("from").and_then(Value::as_str) == Some("phone") {
            "phone"
        } else {
            "computer"
        };
        let device = short_device(
            body.get("device")
                .and_then(Value::as_str)
                .unwrap_or_default()
                .trim(),
        );
        let origin = body
            .get("origin")
            .and_then(Value::as_str)
            .filter(|origin| lower_hex(origin, 32))
            .map(str::to_owned);

        items.clips.retain(|clip| clip.text != text);
        let at = now.max(items.last_received_at + 1);
        items.last_received_at = at;
        let clip = Arc::new(Clip {
            id,
            text: text.to_owned(),
            from,
            device,
            origin,
            created_at,
            at,
        });
        items.clips.insert(0, Arc::clone(&clip));
        items.clips.truncate(MAX_ITEMS);
        let _ = self.events.send(Arc::clone(&clip));
        Ok(clip)
    }
}

impl Items {
    fn sweep(&mut self, now: i64) {
        self.clips.retain(|clip| clip.created_at > now - TTL_MS);
    }
}

fn lower_hex(raw: &str, len: usize) -> bool {
    raw.len() == len
        && raw
            .bytes()
            .all(|byte| byte.is_ascii_digit() || (b'a'..=b'f').contains(&byte))
}

fn short_device(raw: &str) -> String {
    let mut units = 0;
    raw.chars()
        .take_while(|ch| {
            units += ch.len_utf16();
            units <= 40
        })
        .collect()
}

pub fn now_ms() -> i64 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .ok()
        .and_then(|duration| i64::try_from(duration.as_millis()).ok())
        .unwrap_or_default()
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;

    #[tokio::test]
    async fn reordering_duplicate_text_keeps_a_monotonic_cursor() {
        let clips = ClipBox::new();
        let first = clips
            .put(&json!({"text":"fixture", "from":"phone"}))
            .await
            .expect("first clip");
        let next = clips
            .put(&json!({"text":"fixture"}))
            .await
            .expect("duplicate");
        assert!(next.at > first.at);
        let items = clips.list(first.at as f64).await;
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].id, next.id);
        assert_eq!(items[0].from, "computer");
    }

    #[tokio::test]
    async fn imported_clips_preserve_identity_without_replaying_stale_events() {
        let clips = ClipBox::new();
        let mut events = clips.subscribe();
        let now = now_ms();
        let id = "000000000000002a";
        let payload = json!({"id":id,"createdAt":now,"text":"fixture"});
        clips.import_peer(&payload).await.expect("import");
        assert_eq!(events.recv().await.expect("event").id, id);
        clips.import_peer(&payload).await.expect("duplicate");
        clips
            .import_peer(&json!({
                "id":"000000000000003b", "createdAt":now - TTL_MS, "text":"expired"
            }))
            .await
            .expect("expired");
        assert!(matches!(
            events.try_recv(),
            Err(broadcast::error::TryRecvError::Empty)
        ));
        assert_eq!(clips.list(0.0).await.len(), 1);
    }

    #[tokio::test]
    async fn text_limit_uses_the_legacy_utf16_code_units() {
        let clips = ClipBox::new();
        let emoji = "😀";
        let accepted = emoji.repeat(MAX_CHARS / 2);
        clips
            .put(&json!({"text":accepted}))
            .await
            .expect("on boundary");
        let rejected = emoji.repeat(MAX_CHARS / 2 + 1);
        let error = clips
            .put(&json!({"text":rejected}))
            .await
            .err()
            .expect("over limit");
        assert_eq!(error.code, "clip_too_large");
    }
}
