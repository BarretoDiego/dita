//! `RelayError` from relay/src/core/types.ts: a code, a message and an HTTP status.

use std::borrow::Cow;

#[derive(Debug, Clone)]
pub struct RelayError {
    pub code: Cow<'static, str>,
    pub message: Cow<'static, str>,
    pub status: u16,
}

pub type Result<T, E = RelayError> = std::result::Result<T, E>;

impl RelayError {
    pub fn new(
        code: impl Into<Cow<'static, str>>,
        message: impl Into<Cow<'static, str>>,
        status: u16,
    ) -> Self {
        Self {
            code: code.into(),
            message: message.into(),
            status,
        }
    }

    /// A non-`RelayError` failure: Node answers `500 {error:'internal', message: e.message}`.
    pub fn internal(message: impl Into<Cow<'static, str>>) -> Self {
        Self::new("internal", message, 500)
    }

    pub fn is(&self, code: &str) -> bool {
        self.code == code
    }
}

impl std::fmt::Display for RelayError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.write_str(&self.message)
    }
}

impl std::error::Error for RelayError {}

/// Message of an undici `fetch` failure, so 500s read like the Node relay's.
pub fn fetch_failure(err: &reqwest::Error) -> RelayError {
    if err.is_timeout() {
        RelayError::internal("The operation was aborted due to timeout")
    } else {
        RelayError::internal("fetch failed")
    }
}
