use std::{
    collections::HashSet,
    path::{Path, PathBuf},
    sync::Arc,
};

use serde::Serialize;
use serde_json::{Map, Value};
use tokio::{
    fs,
    sync::{Mutex, broadcast},
};

use crate::{
    error::{RelayError as ApiError, Result},
    js,
};

pub const MAX_PROFILE_BYTES: usize = 256 * 1024;
const PROVIDERS: &[&str] = &["chatgpt", "claude", "gemini", "local"];
const REWRITE_AGENTS: &[&str] = &[
    "server",
    "ollama",
    "codex-acp",
    "claude-acp",
    "opencode",
    "openrouter",
    "openai",
    "anthropic",
    "codex",
    "claude",
    "api",
];

/// `{version, updatedAt, profile}` in this key order; `updatedAt` keeps the client's number.
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ProfileState {
    pub version: i64,
    updated_at: Value,
    profile: Map<String, Value>,
}

impl Default for ProfileState {
    fn default() -> Self {
        Self {
            version: 0,
            updated_at: Value::from(0),
            profile: Map::new(),
        }
    }
}

pub struct ProfileStore {
    path: Option<PathBuf>,
    state: Mutex<Arc<ProfileState>>,
    updates: broadcast::Sender<Arc<ProfileState>>,
}

pub enum WriteOutcome {
    Applied(Arc<ProfileState>),
    Conflict(Arc<ProfileState>),
}

impl ProfileStore {
    pub async fn open(path: Option<PathBuf>) -> Self {
        let state = if let Some(path) = &path {
            fs::read(path)
                .await
                .ok()
                .and_then(|bytes| parse_state(&bytes))
                .unwrap_or_default()
        } else {
            ProfileState::default()
        };
        let (updates, _) = broadcast::channel(64);
        Self {
            path,
            state: Mutex::new(Arc::new(state)),
            updates,
        }
    }

    pub async fn current(&self) -> Arc<ProfileState> {
        Arc::clone(&*self.state.lock().await)
    }

    pub async fn subscribe(&self) -> (Arc<ProfileState>, broadcast::Receiver<Arc<ProfileState>>) {
        let state = self.state.lock().await;
        (Arc::clone(&state), self.updates.subscribe())
    }

    pub async fn put(&self, payload: Value) -> Result<WriteOutcome> {
        let base = payload
            .get("baseVersion")
            .filter(|v| js::is_integer(v))
            .and_then(Value::as_f64)
            .ok_or_else(|| {
                ApiError::new(
                    "invalid_profile",
                    "baseVersion (inteiro) é obrigatório",
                    400,
                )
            })?;
        let mut errors = Vec::new();
        let profile = payload
            .get("profile")
            .and_then(Value::as_object)
            .ok_or_else(|| ApiError::new("invalid_profile", "profile deve ser objeto", 400))?;
        validate_profile(profile, &mut errors);
        if !errors.is_empty() {
            errors.truncate(5);
            return Err(ApiError::new("invalid_profile", errors.join("; "), 400));
        }
        let mut state = self.state.lock().await;
        if state.version as f64 != base {
            return Ok(WriteOutcome::Conflict(Arc::clone(&state)));
        }
        let next = Arc::new(ProfileState {
            version: state
                .version
                .checked_add(1)
                .ok_or_else(|| ApiError::internal("version overflow"))?,
            updated_at: payload
                .get("updatedAt")
                .filter(|v| v.as_f64().is_some_and(f64::is_finite))
                .cloned()
                .unwrap_or_else(|| Value::from(js::now_ms())),
            profile: profile.clone(),
        });
        if let Some(path) = &self.path {
            let _ = save(path, &next).await;
        }
        *state = Arc::clone(&next);
        let _ = self.updates.send(Arc::clone(&next));
        Ok(WriteOutcome::Applied(next))
    }
}

fn parse_state(bytes: &[u8]) -> Option<ProfileState> {
    let value: Value = serde_json::from_slice(bytes).ok()?;
    let version = value
        .get("version")
        .filter(|v| js::is_integer(v))
        .and_then(js::safe_integer)?;
    // `Number(s.updatedAt) || 0`
    let updated = value.get("updatedAt").map_or(0.0, js::number_of);
    let updated_at = if updated.is_nan() || updated == 0.0 {
        Value::from(0)
    } else {
        serde_json::Number::from_f64(updated).map_or(Value::from(0), Value::Number)
    };
    Some(ProfileState {
        version,
        updated_at,
        profile: value.get("profile")?.as_object()?.clone(),
    })
}

async fn save(path: &Path, state: &ProfileState) -> std::io::Result<()> {
    use tokio::io::AsyncWriteExt;
    let parent = path
        .parent()
        .filter(|p| !p.as_os_str().is_empty())
        .unwrap_or_else(|| Path::new("."));
    let mut dirs = fs::DirBuilder::new();
    dirs.recursive(true);
    #[cfg(unix)]
    dirs.mode(0o700);
    dirs.create(parent).await?;
    let mut random = [0_u8; 8];
    getrandom::fill(&mut random)
        .map_err(|_| std::io::Error::other("random profile staging name"))?;
    let temporary = parent.join(format!(".dita-profile-{}", hex::encode(random)));
    let encoded = serde_json::to_vec(state).map_err(std::io::Error::other)?;
    let mut options = fs::OpenOptions::new();
    options.write(true).create_new(true);
    #[cfg(unix)]
    options.mode(0o600);
    let mut file = options.open(&temporary).await?;
    let result = async {
        file.write_all(&encoded).await?;
        file.sync_all().await?;
        drop(file);
        fs::rename(&temporary, path).await
    }
    .await;
    if result.is_err() {
        let _ = fs::remove_file(temporary).await;
    }
    result
}

fn safe_integer(raw: &Value) -> Option<i64> {
    let value = raw.as_f64()?;
    (value.is_finite() && value.fract() == 0.0 && value.abs() <= 9_007_199_254_740_991.0)
        .then_some(value as i64)
}

fn is_string(raw: &Value, max: usize) -> bool {
    raw.as_str()
        .is_some_and(|value| value.encode_utf16().count() <= max)
}

fn one_of(raw: &Value, values: &[&str]) -> bool {
    raw.as_str().is_some_and(|value| values.contains(&value))
}

fn check(
    profile: &Map<String, Value>,
    key: &str,
    where_: &str,
    errors: &mut Vec<String>,
    valid: impl FnOnce(&Value) -> bool,
) {
    if profile.get(key).is_some_and(|value| !valid(value)) {
        let prefix = if where_.is_empty() {
            String::new()
        } else {
            format!("{where_}.")
        };
        errors.push(format!("{prefix}{key} inválido"));
    }
}

fn validate_profile(profile: &Map<String, Value>, errors: &mut Vec<String>) {
    if let Some(theme) = profile.get("theme") {
        validate_theme(theme, "theme", false, errors);
    }
    if let Some(themes) = profile.get("customThemes") {
        if let Some(themes) = themes.as_array().filter(|items| items.len() <= 100) {
            for (index, theme) in themes.iter().enumerate() {
                validate_theme(theme, &format!("customThemes[{index}]"), true, errors);
            }
        } else {
            errors.push("customThemes inválido".into());
        }
    }
    check(profile, "rewriteAgent", "", errors, |v| {
        one_of(v, REWRITE_AGENTS)
    });
    check(profile, "language", "", errors, |v| is_string(v, 35));
    check(profile, "postprocess", "", errors, Value::is_boolean);
    check(profile, "dictionary", "", errors, |v| {
        is_string(v, 64 * 1024)
    });
    check(profile, "defaultProvider", "", errors, |v| {
        one_of(v, PROVIDERS)
    });
    check(profile, "enabledProviders", "", errors, |v| {
        v.as_array()
            .is_some_and(|items| items.iter().all(|item| one_of(item, PROVIDERS)))
    });
    check(profile, "openIn", "", errors, |v| {
        one_of(v, &["KEYS", "VOICE", "LAST"])
    });
    for key in [
        "rewriteEnabled",
        "glide",
        "autoCorrect",
        "haptics",
        "learn",
        "inlineAutofill",
        "toggleRight",
        "numberRow",
    ] {
        check(profile, key, "", errors, Value::is_boolean);
    }
    check(profile, "kbSize", "", errors, |v| {
        one_of(v, &["COMPACT", "NORMAL", "TALL"])
    });
    check(profile, "lightMotion", "", errors, Value::is_boolean);
    check(profile, "lightAngle", "", errors, |v| {
        safe_integer(v).is_some_and(|value| (0..=359).contains(&value))
    });
    check(profile, "keyFont", "", errors, |v| is_string(v, 64));
    if let Some(shortcuts) = profile.get("shortcuts") {
        validate_shortcuts(shortcuts, errors);
    }
}

fn validate_theme(theme: &Value, path: &str, need_id: bool, errors: &mut Vec<String>) {
    let Some(theme) = theme.as_object() else {
        errors.push(format!("{path} deve ser objeto"));
        return;
    };
    let color = |v: &Value| {
        v.as_str().is_some_and(|raw| {
            raw.len() == 7
                && raw.starts_with('#')
                && raw[1..].bytes().all(|part| part.is_ascii_hexdigit())
        })
    };
    check(theme, "mode", path, errors, |v| {
        one_of(v, &["SYSTEM", "LIGHT", "DARK"])
    });
    check(theme, "accent", path, errors, color);
    check(theme, "base", path, errors, color);
    check(theme, "key", path, errors, |v| v.is_null() || color(v));
    check(theme, "finish", path, errors, |v| {
        v.as_str().is_some_and(|raw| {
            (2..=32).contains(&raw.len())
                && raw.as_bytes()[0].is_ascii_uppercase()
                && raw
                    .bytes()
                    .all(|part| part.is_ascii_uppercase() || part == b'_')
        })
    });
    check(theme, "presetId", path, errors, |v| {
        v.is_null() || is_string(v, 64)
    });
    if need_id {
        let has_id = theme
            .get("id")
            .and_then(Value::as_str)
            .is_some_and(|raw| !raw.is_empty() && raw.encode_utf16().count() <= 64);
        if !has_id {
            errors.push(format!("{path}.id obrigatório"));
        }
        check(theme, "name", path, errors, |v| is_string(v, 64));
    }
}

fn validate_shortcuts(value: &Value, errors: &mut Vec<String>) {
    let Some(value) = value.as_object() else {
        errors.push("shortcuts deve ser objeto".into());
        return;
    };
    let enabled = shortcut_ids(value, "enabled", 64, true, errors);
    let pinned = shortcut_ids(value, "pinned", 4, false, errors);
    if let (Some(enabled), Some(pinned)) = (&enabled, &pinned)
        && !pinned.is_subset(enabled)
    {
        errors.push("shortcuts.pinned fora de enabled".into());
    }
    let off = shortcut_ids(value, "off", 64, false, errors);
    if let (Some(enabled), Some(off)) = (&enabled, &off)
        && !off.is_disjoint(enabled)
    {
        errors.push("shortcuts.off dentro de enabled".into());
    }
}

fn shortcut_ids<'a>(
    value: &'a Map<String, Value>,
    key: &str,
    max: usize,
    required: bool,
    errors: &mut Vec<String>,
) -> Option<HashSet<&'a str>> {
    if !required && !value.contains_key(key) {
        return Some(HashSet::new());
    }
    let parsed = value
        .get(key)
        .and_then(Value::as_array)
        .filter(|items| items.len() <= max)
        .and_then(|items| {
            let mut ids = HashSet::with_capacity(items.len());
            for item in items {
                let id = item.as_str().filter(|id| {
                    (1..=32).contains(&id.len())
                        && id.as_bytes()[0].is_ascii_alphabetic()
                        && id
                            .bytes()
                            .all(|part| part.is_ascii_alphanumeric() || part == b'_')
                })?;
                if !ids.insert(id) {
                    return None;
                }
            }
            Some(ids)
        });
    if parsed.is_none() {
        errors.push(format!("shortcuts.{key} inválido"));
    }
    parsed
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[tokio::test]
    async fn simultaneous_writes_accept_one_version_and_publish_once() {
        let store = ProfileStore::open(None).await;
        let (_, mut events) = store.subscribe().await;
        let (first, second) = tokio::join!(
            store.put(json!({"baseVersion":0,"profile":{"language":"pt-BR"}})),
            store.put(json!({"baseVersion":0,"profile":{"language":"en"}})),
        );
        let first = first.expect("valid candidate");
        let second = second.expect("valid candidate");
        assert!(matches!(
            (&first, &second),
            (WriteOutcome::Applied(_), WriteOutcome::Conflict(_))
                | (WriteOutcome::Conflict(_), WriteOutcome::Applied(_))
        ));
        assert_eq!(store.current().await.version, 1);
        assert_eq!(events.recv().await.expect("committed event").version, 1);
        assert!(matches!(
            events.try_recv(),
            Err(broadcast::error::TryRecvError::Empty)
        ));
    }
}
