//! Child processes with the same limits as Node's `execFile`/`spawn` calls in the relay:
//! timeouts, output caps, process-group kills. Every child is killed when its owner is
//! dropped (client disconnect cancels the request future), so nothing outlives a request.

use std::{
    collections::BTreeMap,
    ffi::OsString,
    io,
    path::PathBuf,
    process::{ExitStatus, Stdio},
    time::Duration,
};

use tokio::{
    io::{AsyncRead, AsyncReadExt, AsyncWriteExt},
    process::{Child, Command},
    time::{Instant, sleep_until},
};

/// Environment for a child, starting from the relay's own (`{ ...process.env }`).
#[derive(Clone, Default)]
pub struct Env(pub BTreeMap<OsString, OsString>);

impl Env {
    pub fn inherit() -> Self {
        Self(std::env::vars_os().collect())
    }

    pub fn set(&mut self, key: &str, value: impl Into<OsString>) {
        self.0.insert(key.into(), value.into());
    }

    pub fn remove(&mut self, key: &str) {
        self.0.remove(&OsString::from(key));
    }

    pub fn get(&self, key: &str) -> Option<String> {
        self.0
            .get(&OsString::from(key))
            .map(|v| v.to_string_lossy().into_owned())
    }

    pub fn retain(&mut self, keep: impl Fn(&str) -> bool) {
        self.0.retain(|k, _| keep(&k.to_string_lossy()));
    }

    pub fn apply(&self, cmd: &mut Command) {
        cmd.env_clear();
        cmd.envs(&self.0);
    }
}

#[derive(Debug)]
pub enum Failure {
    Spawn(io::Error),
    /// Killed by the timeout (Node: `error.killed`, `signal` set).
    Timeout,
    /// stdout or stderr passed `maxBuffer`.
    MaxBuffer,
    /// Non-zero exit (or killed by a signal we did not send).
    Exit(ExitStatus),
}

pub struct Output {
    pub stdout: Vec<u8>,
    pub stderr: Vec<u8>,
    pub failure: Option<Failure>,
}

pub struct Exec {
    pub bin: String,
    pub args: Vec<String>,
    pub cwd: Option<PathBuf>,
    pub env: Option<Env>,
    pub stdin: Option<Vec<u8>>,
    pub timeout: Option<Duration>,
    /// Signal sent at the timeout (`SIGTERM` like execFile's default, or `SIGKILL`).
    pub kill_signal: i32,
    /// Byte cap for stdout and for stderr (execFile default: 1 MiB).
    pub max_buffer: usize,
    /// Start the child in its own process group and signal the whole group.
    pub group: bool,
    /// Keep only `max_buffer` bytes but let the child run (no `MaxBuffer` failure).
    pub truncate_only: bool,
}

impl Exec {
    pub fn new(bin: impl Into<String>, args: impl IntoIterator<Item = impl Into<String>>) -> Self {
        Self {
            bin: bin.into(),
            args: args.into_iter().map(Into::into).collect(),
            cwd: None,
            env: None,
            stdin: None,
            timeout: None,
            kill_signal: libc::SIGTERM,
            max_buffer: 1024 * 1024,
            group: false,
            truncate_only: false,
        }
    }

    pub fn command(&self) -> Command {
        let mut cmd = Command::new(&self.bin);
        cmd.args(&self.args).kill_on_drop(true);
        if let Some(cwd) = &self.cwd {
            cmd.current_dir(cwd);
        }
        if let Some(env) = &self.env {
            env.apply(&mut cmd);
        }
        #[cfg(unix)]
        if self.group {
            cmd.process_group(0);
        }
        cmd
    }

    /// Runs to completion and captures output (`execFile`).
    pub async fn run(self) -> Output {
        let mut cmd = self.command();
        cmd.stdin(if self.stdin.is_some() {
            Stdio::piped()
        } else {
            Stdio::null()
        })
        .stdout(Stdio::piped())
        .stderr(Stdio::piped());
        let mut child = match cmd.spawn() {
            Ok(child) => KillOnDrop::new(child, self.group),
            Err(e) => {
                return Output {
                    stdout: Vec::new(),
                    stderr: Vec::new(),
                    failure: Some(Failure::Spawn(e)),
                };
            }
        };
        if let (Some(input), Some(mut stdin)) = (self.stdin, child.child.stdin.take()) {
            tokio::spawn(async move {
                let _ = stdin.write_all(&input).await;
                let _ = stdin.shutdown().await;
            });
        }
        let stdout = child.child.stdout.take();
        let stderr = child.child.stderr.take();
        let cap = self.max_buffer;
        let drain = self.truncate_only;
        let deadline = self.timeout.map(|t| Instant::now() + t);
        let reading = async {
            let (out, err) = tokio::join!(
                read_limited(stdout, cap, drain),
                read_limited(stderr, cap, drain)
            );
            (out, err)
        };
        tokio::pin!(reading);
        let timed_out = async {
            match deadline {
                Some(at) => sleep_until(at).await,
                None => std::future::pending().await,
            }
        };
        tokio::select! {
            ((out, out_over), (err, err_over)) = &mut reading => {
                if out_over || err_over {
                    child.signal(libc::SIGTERM);
                    let _ = child.wait_briefly().await;
                    return Output { stdout: out, stderr: err, failure: Some(Failure::MaxBuffer) };
                }
                let status = match deadline {
                    Some(at) => tokio::select! {
                        s = child.child.wait() => s.ok(),
                        () = sleep_until(at) => {
                            child.signal(self.kill_signal);
                            let _ = child.wait_briefly().await;
                            return Output { stdout: out, stderr: err, failure: Some(Failure::Timeout) };
                        }
                    },
                    None => child.child.wait().await.ok(),
                };
                child.reaped = true;
                let failure = match status {
                    Some(s) if s.success() => None,
                    Some(s) => Some(Failure::Exit(s)),
                    None => Some(Failure::Spawn(io::Error::other("wait"))),
                };
                Output { stdout: out, stderr: err, failure }
            }
            () = timed_out => {
                child.signal(self.kill_signal);
                let _ = child.wait_briefly().await;
                Output { stdout: Vec::new(), stderr: Vec::new(), failure: Some(Failure::Timeout) }
            }
        }
    }
}

/// Reads until EOF, keeping at most `cap` bytes; reports whether the cap was passed.
pub async fn read_capped<R: AsyncRead + Unpin>(reader: Option<R>, cap: usize) -> (Vec<u8>, bool) {
    read_limited(reader, cap, false).await
}

/// Like [`read_capped`]; with `drain` it keeps reading (and discarding) past the cap.
pub async fn read_limited<R: AsyncRead + Unpin>(
    reader: Option<R>,
    cap: usize,
    drain: bool,
) -> (Vec<u8>, bool) {
    let Some(mut reader) = reader else {
        return (Vec::new(), false);
    };
    let mut out = Vec::new();
    let mut buf = [0_u8; 16 * 1024];
    loop {
        match reader.read(&mut buf).await {
            Ok(0) | Err(_) => return (out, false),
            Ok(n) => {
                if out.len() + n > cap {
                    let room = cap - out.len();
                    out.extend_from_slice(&buf[..room]);
                    if drain {
                        continue;
                    }
                    return (out, true);
                }
                out.extend_from_slice(&buf[..n]);
            }
        }
    }
}

/// Owns a child: on drop the child (or its whole group) gets SIGKILL.
pub struct KillOnDrop {
    pub child: Child,
    group: bool,
    pub reaped: bool,
}

impl KillOnDrop {
    pub fn new(child: Child, group: bool) -> Self {
        Self {
            child,
            group,
            reaped: false,
        }
    }

    pub fn signal(&self, sig: i32) {
        let Some(pid) = self.child.id().and_then(|p| i32::try_from(p).ok()) else {
            return;
        };
        let target = if self.group { -pid } else { pid };
        // SAFETY: plain kill(2) on a pid (or process group) we spawned and still own;
        // an already-exited target just yields ESRCH.
        unsafe {
            libc::kill(target, sig);
        }
    }

    /// After a signal, waits up to 5 s, then escalates to SIGKILL.
    pub async fn wait_briefly(&mut self) -> Option<ExitStatus> {
        match tokio::time::timeout(Duration::from_secs(5), self.child.wait()).await {
            Ok(status) => {
                self.reaped = true;
                status.ok()
            }
            Err(_) => {
                self.signal(libc::SIGKILL);
                let status = self.child.wait().await.ok();
                self.reaped = true;
                status
            }
        }
    }
}

impl Drop for KillOnDrop {
    fn drop(&mut self) {
        if self.group {
            // The group may hold children that outlive the leader (yt-dlp, ACP adapters).
            self.signal(libc::SIGKILL);
        } else if !self.reaped {
            self.signal(libc::SIGKILL);
        }
    }
}

/// Node's "Command failed: <cmd>" message prefix for execFile rejections.
pub fn command_failed(bin: &str, args: &[String], out: &Output) -> String {
    match &out.failure {
        Some(Failure::Spawn(e)) => crate::js::spawn_error(bin, e),
        Some(Failure::MaxBuffer) => "stdout maxBuffer length exceeded".to_owned(),
        _ => {
            let mut message = format!("Command failed: {bin} {}", args.join(" "));
            let stderr = String::from_utf8_lossy(&out.stderr);
            if !stderr.is_empty() {
                message.push('\n');
                message.push_str(&stderr);
            }
            message
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn timeout_kills_the_child() {
        let mut exec = Exec::new("sh", ["-c", "sleep 30"]);
        exec.timeout = Some(Duration::from_millis(100));
        let started = std::time::Instant::now();
        let out = exec.run().await;
        assert!(matches!(out.failure, Some(Failure::Timeout)));
        assert!(started.elapsed() < Duration::from_secs(5));
    }

    #[tokio::test]
    async fn max_buffer_stops_reading() {
        let mut exec = Exec::new("sh", ["-c", "yes | head -c 100000"]);
        exec.max_buffer = 1000;
        let out = exec.run().await;
        assert!(matches!(out.failure, Some(Failure::MaxBuffer)));
        assert_eq!(out.stdout.len(), 1000);
    }

    #[tokio::test]
    async fn stdin_and_exit_status() {
        let mut exec = Exec::new("sh", ["-c", "cat; exit 3"]);
        exec.stdin = Some(b"rascunho".to_vec());
        let out = exec.run().await;
        assert_eq!(out.stdout, b"rascunho");
        assert!(matches!(out.failure, Some(Failure::Exit(s)) if s.code() == Some(3)));
    }

    #[tokio::test]
    async fn group_kill_reaches_grandchildren() {
        let dir = std::env::temp_dir().join(format!("dita-proc-{}", std::process::id()));
        let _ = std::fs::create_dir_all(&dir);
        let marker = dir.join("alive");
        let script = format!("(sleep 1; touch {}) & sleep 30", marker.display());
        let mut exec = Exec::new("sh", ["-c", script.as_str()]);
        exec.group = true;
        exec.kill_signal = libc::SIGKILL;
        exec.timeout = Some(Duration::from_millis(100));
        let out = exec.run().await;
        assert!(matches!(out.failure, Some(Failure::Timeout)));
        tokio::time::sleep(Duration::from_millis(1500)).await;
        assert!(!marker.exists(), "grandchild survived the group kill");
        let _ = std::fs::remove_dir_all(dir);
    }
}
