//! Listeners (relay/src/listen.ts): plain HTTP on `VOICE_RELAY_HOST:VOICE_RELAY_PORT` for
//! `tailscale serve`, plus the optional HTTPS listener (`VOICE_RELAY_TLS_*`, TLS 1.2+) used by
//! the phone on the LAN and by the Dita Desktop drop-in (e.g. `0.0.0.0:3142`).

use std::{convert::Infallible, net::SocketAddr, path::Path, sync::Arc, time::Duration};

use hyper::{server::conn::http1, service::service_fn};
use hyper_util::{
    rt::{TokioIo, TokioTimer},
    server::graceful::{GracefulShutdown, Watcher},
};
use rustls::pki_types::{CertificateDer, PrivateKeyDer, pem::PemObject};
use tokio::{net::TcpListener, sync::watch};
use tokio_rustls::TlsAcceptor;

use crate::http::{App, Conn, handle};

pub fn tls_acceptor(cert: &Path, key: &Path) -> Result<TlsAcceptor, String> {
    let certs: Vec<CertificateDer<'static>> = CertificateDer::pem_file_iter(cert)
        .map_err(|e| e.to_string())?
        .collect::<Result<_, _>>()
        .map_err(|e| e.to_string())?;
    let key = PrivateKeyDer::from_pem_file(key).map_err(|e| e.to_string())?;
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let config = rustls::ServerConfig::builder_with_provider(provider)
        .with_protocol_versions(&[&rustls::version::TLS13, &rustls::version::TLS12])
        .map_err(|e| e.to_string())?
        .with_no_client_auth()
        .with_single_cert(certs, key)
        .map_err(|e| e.to_string())?;
    Ok(TlsAcceptor::from(Arc::new(config)))
}

pub async fn bind(host: &str, port: u16) -> std::io::Result<TcpListener> {
    TcpListener::bind((host, port)).await
}

/// Accepts until `stop`, then lets in-flight requests finish (bounded by the caller).
pub async fn serve(
    listener: TcpListener,
    tls: Option<TlsAcceptor>,
    app: Arc<App>,
    mut stop: watch::Receiver<bool>,
    graceful: Arc<GracefulShutdown>,
) {
    loop {
        let accepted = tokio::select! {
            a = listener.accept() => a,
            _ = stop.changed() => return,
        };
        let Ok((stream, remote)) = accepted else {
            tokio::time::sleep(Duration::from_millis(50)).await;
            continue;
        };
        let _ = stream.set_nodelay(true);
        let app = Arc::clone(&app);
        let tls = tls.clone();
        let watcher = graceful.watcher();
        tokio::spawn(async move {
            match tls {
                Some(acceptor) => {
                    let Ok(Ok(stream)) =
                        tokio::time::timeout(Duration::from_secs(30), acceptor.accept(stream))
                            .await
                    else {
                        return;
                    };
                    serve_conn(
                        TokioIo::new(stream),
                        Conn { remote, tls: true },
                        app,
                        watcher,
                    )
                    .await;
                }
                None => {
                    serve_conn(
                        TokioIo::new(stream),
                        Conn { remote, tls: false },
                        app,
                        watcher,
                    )
                    .await
                }
            }
        });
    }
}

async fn serve_conn<I>(io: I, conn: Conn, app: Arc<App>, watcher: Watcher)
where
    I: hyper::rt::Read + hyper::rt::Write + Unpin + Send + 'static,
{
    let service = service_fn(move |req| {
        let app = Arc::clone(&app);
        async move { Ok::<_, Infallible>(handle(app, conn, req).await) }
    });
    let connection = http1::Builder::new()
        .timer(TokioTimer::new())
        // Node: headersTimeout 60 s.
        .header_read_timeout(Duration::from_secs(60))
        .keep_alive(true)
        .serve_connection(io, service);
    let _ = watcher.watch(connection).await;
}

pub fn describe(addr: Option<SocketAddr>) -> u16 {
    addr.map_or(0, |a| a.port())
}
