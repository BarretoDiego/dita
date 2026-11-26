//! Outbound HTTP/WebSocket plumbing shared by providers, rewrite, search and the clip link.
//!
//! `DITA_RELAY_TEST_UPSTREAM` (test only, never set in production) rewrites the origin of every
//! fixed third-party URL to a local fake, exactly like relay/src/core/upstream.ts, so the parity
//! harness can run both relays without calling paid APIs.

use std::{sync::Arc, time::Duration};

use reqwest::{Client, redirect::Policy};

/// `upstream(url)`: same path and query, test origin when the hook is set.
pub fn url(fixed: &str) -> String {
    let Some(base) = std::env::var("DITA_RELAY_TEST_UPSTREAM")
        .ok()
        .filter(|b| !b.is_empty())
    else {
        return fixed.to_owned();
    };
    let Ok(parsed) = url::Url::parse(fixed) else {
        return fixed.to_owned();
    };
    let ws = matches!(parsed.scheme(), "ws" | "wss");
    let Ok(local) = url::Url::parse(&base) else {
        return fixed.to_owned();
    };
    if local.scheme() != "http"
        || local.host_str() != Some("127.0.0.1")
        || local.port().is_none()
        || !local.username().is_empty()
        || local.password().is_some()
        || local.path() != "/"
        || local.query().is_some()
        || local.fragment().is_some()
    {
        return fixed.to_owned();
    }
    let base = local.origin().ascii_serialization();
    let base = if ws {
        base.replacen("http://", "ws://", 1)
    } else {
        base
    };
    let mut rest = parsed.path().to_owned();
    if let Some(q) = parsed.query() {
        rest.push('?');
        rest.push_str(q);
    }
    format!("{base}{rest}")
}

pub fn tls_config() -> Option<Arc<rustls::ClientConfig>> {
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let builder = rustls::ClientConfig::builder_with_provider(Arc::clone(&provider))
        .with_safe_default_protocol_versions()
        .ok()?;
    let verifier = rustls_platform_verifier::Verifier::new(provider).ok()?;
    Some(Arc::new(
        builder
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(verifier))
            .with_no_client_auth(),
    ))
}

#[derive(Clone)]
pub struct Http {
    /// `fetch` default: follows redirects.
    pub follow: Client,
    /// `fetch(..., { redirect: 'error' })`.
    pub strict: Client,
    pub tls: Option<Arc<rustls::ClientConfig>>,
}

impl Http {
    pub fn new() -> Self {
        let tls = tls_config();
        let build = |policy: Policy| {
            let mut b = Client::builder()
                .redirect(policy)
                .http1_only()
                .pool_idle_timeout(Duration::from_secs(4))
                .user_agent("node");
            if let Some(cfg) = &tls {
                b = b.tls_backend_preconfigured((**cfg).clone());
            }
            b.build().unwrap_or_else(|_| Client::new())
        };
        let strict = build(Policy::custom(|attempt| attempt.error("redirect")));
        Self {
            follow: build(Policy::limited(20)),
            strict,
            tls,
        }
    }
}

impl Default for Http {
    fn default() -> Self {
        Self::new()
    }
}
