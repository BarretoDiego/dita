mod clips;

use std::{convert::Infallible, env, path::PathBuf, sync::Arc, time::Duration};

use async_stream::stream;
use axum::{
    Json, Router,
    body::to_bytes,
    extract::{RawQuery, Request, State},
    http::{HeaderMap, HeaderValue, Method, StatusCode, header},
    response::{
        IntoResponse, Response, Sse,
        sse::{Event, KeepAlive},
    },
    routing::any,
};
use clips::{Clip, ClipBox, MAX_BYTES};
use serde::Serialize;
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use subtle::ConstantTimeEq;
use tokio::{
    fs,
    net::TcpListener,
    signal,
    sync::{broadcast, watch},
};

struct App {
    master: [u8; 32],
    devices: Option<PathBuf>,
    clips: ClipBox,
    shutdown: watch::Sender<bool>,
}

impl App {
    async fn authorized(&self, headers: &HeaderMap) -> bool {
        let bearer = headers
            .get(header::AUTHORIZATION)
            .and_then(|value| value.to_str().ok())
            .and_then(|raw| {
                let (scheme, token) = raw.split_once(char::is_whitespace)?;
                scheme
                    .eq_ignore_ascii_case("bearer")
                    .then_some(token.trim())
            });
        let Some(bearer) = bearer.filter(|token| !token.is_empty()) else {
            return false;
        };
        let hash: [u8; 32] = Sha256::digest(bearer).into();
        if bool::from(self.master.ct_eq(&hash)) {
            return true;
        }
        let Some(path) = &self.devices else {
            return false;
        };
        let Ok(contents) = fs::read(path).await else {
            return false;
        };
        let Ok(contents) = serde_json::from_slice::<Value>(&contents) else {
            return false;
        };
        let encoded = hex::encode(hash);
        contents
            .get("devices")
            .and_then(Value::as_array)
            .is_some_and(|devices| {
                devices.iter().any(|device| {
                    device.get("id").and_then(Value::as_str).is_some()
                        && device
                            .get("tokenHash")
                            .and_then(Value::as_str)
                            .is_some_and(|token| {
                                bool::from(token.as_bytes().ct_eq(encoded.as_bytes()))
                            })
                })
            })
    }
}

#[derive(Debug)]
struct ApiError {
    status: StatusCode,
    code: &'static str,
    message: &'static str,
}

impl ApiError {
    fn bad_request(code: &'static str, message: &'static str) -> Self {
        Self {
            status: StatusCode::BAD_REQUEST,
            code,
            message,
        }
    }

    fn too_large(code: &'static str, message: &'static str) -> Self {
        Self {
            status: StatusCode::PAYLOAD_TOO_LARGE,
            code,
            message,
        }
    }

    fn internal() -> Self {
        Self {
            status: StatusCode::INTERNAL_SERVER_ERROR,
            code: "internal_error",
            message: "Erro interno",
        }
    }
}

impl IntoResponse for ApiError {
    fn into_response(self) -> Response {
        (
            self.status,
            Json(json!({"error": self.code, "message": self.message})),
        )
            .into_response()
    }
}

fn router(app: Arc<App>) -> Router {
    Router::new()
        .route("/v1/clip", any(clips))
        .route("/v1/clip/sync", any(sync))
        .route("/v1/clip/events", any(events))
        .with_state(app)
}

#[derive(Serialize)]
struct ClipList {
    clips: Vec<Arc<Clip>>,
}

async fn clips(
    State(app): State<Arc<App>>,
    RawQuery(query): RawQuery,
    request: Request,
) -> Response {
    if !app.authorized(request.headers()).await {
        return denied();
    }
    let mut response = match *request.method() {
        Method::GET => {
            let since = serde_urlencoded::from_str::<Vec<(String, String)>>(
                query.as_deref().unwrap_or_default(),
            )
            .ok()
            .and_then(|params| params.into_iter().find(|(key, _)| key == "since"))
            .and_then(|(_, raw)| raw.trim().parse::<f64>().ok())
            .filter(|since| since.is_finite())
            .unwrap_or_default();
            Json(ClipList {
                clips: app.clips.list(since).await,
            })
            .into_response()
        }
        Method::POST => match put_clip(&app, request).await {
            Ok(value) => Json(value).into_response(),
            Err(error) => error.into_response(),
        },
        _ => (
            StatusCode::METHOD_NOT_ALLOWED,
            Json(json!({"error": "method_not_allowed"})),
        )
            .into_response(),
    };
    response
        .headers_mut()
        .insert("dita-clip-protocol", HeaderValue::from_static("2"));
    response
        .headers_mut()
        .insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    response
}

async fn put_clip(app: &App, request: Request) -> Result<Value, ApiError> {
    if request
        .headers()
        .get(header::CONTENT_LENGTH)
        .and_then(|header| header.to_str().ok())
        .and_then(|raw| raw.parse::<usize>().ok())
        .is_some_and(|value| value > MAX_BYTES)
    {
        return Err(ApiError::too_large("clip_too_large", "Texto grande demais"));
    }
    let value = read_json(request).await?;
    let clip = app.clips.put(&value).await?;
    Ok(json!({"id": clip.id, "at": clip.at}))
}

async fn sync(State(app): State<Arc<App>>, request: Request) -> Response {
    if !app.authorized(request.headers()).await {
        return denied();
    }
    if request.method() != Method::POST {
        return StatusCode::NOT_FOUND.into_response();
    }
    let result = async {
        let value = read_json(request).await?;
        app.clips.import_peer(&value).await?;
        Ok::<_, ApiError>(Json(json!({"ok": true})))
    }
    .await;
    result.into_response()
}

async fn events(State(app): State<Arc<App>>, request: Request) -> Response {
    if !app.authorized(request.headers()).await {
        return denied();
    }
    if request.method() != Method::GET {
        return StatusCode::NOT_FOUND.into_response();
    }
    let mut subscription = app.clips.subscribe();
    let mut stop = app.shutdown.subscribe();
    let messages = stream! {
        yield Ok::<_, Infallible>(Event::default().comment("ok"));
        while !*stop.borrow() {
            let next = tokio::select! {
                _ = stop.changed() => break,
                result = subscription.recv() => result,
            };
            match next {
                Ok(clip) => {
                    if let Ok(event) = Event::default().event("clip").json_data(clip) {
                        yield Ok(event);
                    }
                }
                Err(broadcast::error::RecvError::Lagged(_)) => continue,
                Err(broadcast::error::RecvError::Closed) => break,
            }
        }
    };
    let mut response = Sse::new(messages)
        .keep_alive(
            KeepAlive::new()
                .interval(Duration::from_secs(25))
                .text("ping"),
        )
        .into_response();
    response
        .headers_mut()
        .insert(header::CACHE_CONTROL, HeaderValue::from_static("no-store"));
    response.headers_mut().insert(
        header::CONTENT_TYPE,
        HeaderValue::from_static("text/event-stream; charset=utf-8"),
    );
    response
        .headers_mut()
        .insert("x-accel-buffering", HeaderValue::from_static("no"));
    response
}

async fn read_json(request: Request) -> Result<Value, ApiError> {
    let bytes = to_bytes(request.into_body(), MAX_BYTES)
        .await
        .map_err(|_| ApiError::too_large("body_too_large", "Corpo maior que 257 KB"))?;
    let value = serde_json::from_slice::<Value>(&bytes)
        .ok()
        .filter(Value::is_object)
        .ok_or_else(|| ApiError::bad_request("invalid_json", "Corpo deve ser um objeto JSON"))?;
    Ok(value)
}

fn denied() -> Response {
    (
        StatusCode::UNAUTHORIZED,
        Json(json!({"error": "unauthorized", "message": "Token inválido"})),
    )
        .into_response()
}

#[tokio::main]
async fn main() -> Result<(), Box<dyn std::error::Error>> {
    let token = env::var("VOICE_RELAY_TOKEN").unwrap_or_default();
    if token.encode_utf16().count() < 24 {
        return Err("VOICE_RELAY_TOKEN ausente ou curto (mínimo 24 caracteres)".into());
    }
    let host = env::var("VOICE_RELAY_HOST").unwrap_or_else(|_| "127.0.0.1".to_owned());
    let port = env::var("VOICE_RELAY_PORT")
        .unwrap_or_else(|_| "3140".to_owned())
        .parse::<u16>()?;
    let (stop, _) = watch::channel(false);
    let app = Arc::new(App {
        master: Sha256::digest(token).into(),
        devices: if env::var("VOICE_RELAY_PAIRING").as_deref() == Ok("off") {
            None
        } else {
            env::var_os("VOICE_RELAY_DEVICES_FILE")
                .filter(|path| !path.is_empty())
                .map(PathBuf::from)
        },
        clips: ClipBox::new(),
        shutdown: stop.clone(),
    });
    let router = if env::var("VOICE_RELAY_CLIPS").as_deref() == Ok("off") {
        Router::new()
    } else {
        router(app)
    };
    let listener = TcpListener::bind((host.as_str(), port)).await?;
    eprintln!(
        "dita-relay Rust candidate listening on {}",
        listener.local_addr()?
    );
    axum::serve(listener, router)
        .with_graceful_shutdown(async move {
            shutdown().await;
            let _ = stop.send(true);
        })
        .await?;
    Ok(())
}

async fn shutdown() {
    #[cfg(unix)]
    if let Ok(mut terminate) = signal::unix::signal(signal::unix::SignalKind::terminate()) {
        tokio::select! {
            _ = signal::ctrl_c() => {},
            _ = terminate.recv() => {},
        }
        return;
    }
    let _ = signal::ctrl_c().await;
}
