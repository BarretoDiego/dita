//! Shared clipboard (relay/src/core/clip.ts): memory only, 10 min per item, 20 items.

use std::sync::Arc;

use serde::Serialize;
use serde_json::Value;
use tokio::sync::{Mutex, broadcast};

use crate::{
    error::{RelayError, Result},
    js,
};

pub const MAX_CHARS: usize = 64 * 1024;
pub const MAX_BYTES: usize = 4 * MAX_CHARS + 1024;
pub const MAX_ITEMS: usize = 20;
pub const TTL_MS: i64 = 10 * 60_000;

/// Field order matches the Node object literal `{ ...origin, id, createdAt, text, from, device, at }`.
#[derive(Serialize, Debug)]
#[serde(rename_all = "camelCase")]
pub struct Clip {
    #[serde(skip_serializing_if = "Option::is_none")]
    pub origin: Option<String>,
    pub id: String,
    pub created_at: i64,
    pub text: String,
    pub from: &'static str,
    pub device: String,
    pub at: i64,
}

#[derive(Default)]
struct Items {
    clips: Vec<Arc<Clip>>,
    last: i64,
}

impl Items {
    fn sweep(&mut self, now: i64) {
        self.clips.retain(|c| c.created_at > now - TTL_MS);
    }
}

pub struct ClipBox {
    items: Mutex<Items>,
    events: broadcast::Sender<Arc<Clip>>,
}

impl Default for ClipBox {
    fn default() -> Self {
        Self::new()
    }
}

fn lower_hex(raw: &str, len: usize) -> bool {
    raw.len() == len
        && raw
            .bytes()
            .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
}

/// Total order (createdAt, then id) used to settle copies made in the same millisecond.
pub fn compare(a: (i64, &str), b: (i64, &str)) -> std::cmp::Ordering {
    a.cmp(&b)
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
        items.sweep(js::now_ms());
        items
            .clips
            .iter()
            .filter(|c| (c.at as f64) > since)
            .cloned()
            .collect()
    }

    pub async fn put(&self, body: &Value) -> Result<Arc<Clip>> {
        let id = js::random_hex(8).ok_or_else(|| RelayError::internal("random"))?;
        let now = js::now_ms();
        let mut items = self.items.lock().await;
        items.sweep(now);
        let created = now.max(items.clips.first().map_or(0, |h| h.created_at) + 1);
        self.insert(&mut items, body, id, created, now)
    }

    /// A replicated item keeps its identity and lifetime on both relays.
    pub async fn import_peer(&self, body: &Value) -> Result<()> {
        let now = js::now_ms();
        let id = body
            .get("id")
            .and_then(Value::as_str)
            .filter(|id| lower_hex(id, 16));
        let created = body
            .get("createdAt")
            .and_then(js::safe_integer)
            .filter(|at| *at <= now + 60_000);
        let (Some(id), Some(created)) = (id, created) else {
            return Err(RelayError::new(
                "invalid_clip",
                "Evento de rede inválido",
                400,
            ));
        };
        if created <= now - TTL_MS {
            return Ok(());
        }
        let mut items = self.items.lock().await;
        items.sweep(now);
        if items
            .clips
            .first()
            .is_some_and(|h| compare((created, id), (h.created_at, &h.id)).is_le())
        {
            return Ok(());
        }
        self.insert(&mut items, body, id.to_owned(), created, now)
            .map(|_| ())
    }

    fn insert(
        &self,
        items: &mut Items,
        body: &Value,
        id: String,
        created_at: i64,
        now: i64,
    ) -> Result<Arc<Clip>> {
        let text = body.get("text").and_then(Value::as_str).unwrap_or_default();
        if js::trim(text).is_empty() {
            return Err(RelayError::new("invalid_clip", "Texto vazio", 400));
        }
        if js::utf16_len(text) > MAX_CHARS {
            return Err(RelayError::new(
                "clip_too_large",
                "Texto maior que 64 mil caracteres",
                413,
            ));
        }
        let from = if body.get("from").and_then(Value::as_str) == Some("phone") {
            "phone"
        } else {
            "computer"
        };
        let device = body
            .get("device")
            .and_then(Value::as_str)
            .map(|d| js::utf16_prefix(js::trim(d), 40).to_owned())
            .unwrap_or_default();
        let origin = body
            .get("origin")
            .and_then(Value::as_str)
            .filter(|o| lower_hex(o, 32))
            .map(str::to_owned);
        items.sweep(now);
        items.clips.retain(|c| c.text != text);
        let at = now.max(items.last + 1);
        items.last = at;
        let clip = Arc::new(Clip {
            origin,
            id,
            created_at,
            text: text.to_owned(),
            from,
            device,
            at,
        });
        items.clips.insert(0, Arc::clone(&clip));
        items.clips.truncate(MAX_ITEMS);
        let _ = self.events.send(Arc::clone(&clip));
        Ok(clip)
    }
}

#[cfg(test)]
mod tests {
    use serde_json::json;

    use super::*;

    #[tokio::test]
    async fn duplicate_text_moves_up_with_a_monotonic_cursor() {
        let clips = ClipBox::new();
        let first = clips
            .put(&json!({"text": "fixture", "from": "phone"}))
            .await
            .expect("first");
        let next = clips
            .put(&json!({"text": "fixture"}))
            .await
            .expect("duplicate");
        assert!(next.at > first.at);
        let items = clips.list(first.at as f64).await;
        assert_eq!(items.len(), 1);
        assert_eq!(items[0].id, next.id);
        assert_eq!(items[0].from, "computer");
    }

    #[tokio::test]
    async fn imported_clips_keep_identity_without_replaying() {
        let clips = ClipBox::new();
        let mut events = clips.subscribe();
        let now = js::now_ms();
        let payload = json!({"id": "000000000000002a", "createdAt": now, "text": "fixture"});
        clips.import_peer(&payload).await.expect("import");
        assert_eq!(events.recv().await.expect("event").id, "000000000000002a");
        clips.import_peer(&payload).await.expect("duplicate");
        clips
            .import_peer(
                &json!({"id": "000000000000003b", "createdAt": now - TTL_MS, "text": "old"}),
            )
            .await
            .expect("expired");
        assert!(matches!(
            events.try_recv(),
            Err(broadcast::error::TryRecvError::Empty)
        ));
        assert_eq!(clips.list(0.0).await.len(), 1);
        let float =
            json!({"id": "000000000000004c", "createdAt": (now + 1) as f64, "text": "float"});
        clips
            .import_peer(&float)
            .await
            .expect("integral float is a safe integer");
    }

    #[tokio::test]
    async fn text_limit_counts_utf16_units() {
        let clips = ClipBox::new();
        clips
            .put(&json!({"text": "😀".repeat(MAX_CHARS / 2)}))
            .await
            .expect("boundary");
        let err = clips
            .put(&json!({"text": "😀".repeat(MAX_CHARS / 2 + 1)}))
            .await
            .expect_err("over");
        assert_eq!(err.code, "clip_too_large");
    }

    #[tokio::test]
    async fn serializes_in_node_key_order() {
        let clips = ClipBox::new();
        let c = clips
            .put(&json!({"text": "x", "origin": "a".repeat(32), "device": "  Mac  "}))
            .await
            .expect("put");
        let text = js::stringify_string(&*c);
        let keys: Vec<&str> = [
            "\"origin\"",
            "\"id\"",
            "\"createdAt\"",
            "\"text\"",
            "\"from\"",
            "\"device\":\"Mac\"",
            "\"at\"",
        ]
        .into_iter()
        .collect();
        let positions: Vec<usize> = keys.iter().map(|k| text.find(k).expect(k)).collect();
        assert!(positions.windows(2).all(|w| w[0] < w[1]), "{text}");
    }
}
