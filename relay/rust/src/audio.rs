//! Audio normalization (relay/src/core/audio.ts): PCM16 mono 16 kHz, via pipes only.

use std::process::Stdio;

use tokio::io::AsyncWriteExt;

use crate::{
    error::{RelayError, Result},
    js,
    proc::{KillOnDrop, read_capped},
};

pub struct Normalized {
    pub pcm16: Vec<u8>,
    pub wav: Vec<u8>,
    pub duration_ms: i64,
}

struct WavInfo<'a> {
    format: u16,
    channels: u16,
    sample_rate: u32,
    bits: u16,
    data: &'a [u8],
}

fn u16le(b: &[u8], at: usize) -> u16 {
    u16::from_le_bytes([b[at], b[at + 1]])
}

fn u32le(b: &[u8], at: usize) -> u32 {
    u32::from_le_bytes([b[at], b[at + 1], b[at + 2], b[at + 3]])
}

fn parse_wav(buf: &[u8]) -> Option<WavInfo<'_>> {
    if buf.len() < 12 || &buf[..4] != b"RIFF" || &buf[8..12] != b"WAVE" {
        return None;
    }
    let mut offset = 12_usize;
    let mut fmt: Option<(u16, u16, u32, u16)> = None;
    while offset + 8 <= buf.len() {
        let id = &buf[offset..offset + 4];
        let size = u32le(buf, offset + 4) as usize;
        let start = offset + 8;
        if id == b"fmt " && start + 16 <= buf.len() {
            fmt = Some((
                u16le(buf, start),
                u16le(buf, start + 2),
                u32le(buf, start + 4),
                u16le(buf, start + 14),
            ));
        } else if id == b"data"
            && let Some((format, channels, sample_rate, bits)) = fmt
        {
            let end = if size == 0 || start.saturating_add(size) > buf.len() {
                buf.len()
            } else {
                start + size
            };
            return Some(WavInfo {
                format,
                channels,
                sample_rate,
                bits,
                data: &buf[start..end],
            });
        }
        offset = start.saturating_add(size).saturating_add(size % 2);
    }
    None
}

pub fn encode_wav(pcm16: &[u8], sample_rate: u32) -> Vec<u8> {
    let len = u32::try_from(pcm16.len()).unwrap_or(u32::MAX);
    let mut out = Vec::with_capacity(44 + pcm16.len());
    out.extend_from_slice(b"RIFF");
    out.extend_from_slice(&36_u32.wrapping_add(len).to_le_bytes());
    out.extend_from_slice(b"WAVEfmt ");
    out.extend_from_slice(&16_u32.to_le_bytes());
    out.extend_from_slice(&1_u16.to_le_bytes());
    out.extend_from_slice(&1_u16.to_le_bytes());
    out.extend_from_slice(&sample_rate.to_le_bytes());
    out.extend_from_slice(&(sample_rate * 2).to_le_bytes());
    out.extend_from_slice(&2_u16.to_le_bytes());
    out.extend_from_slice(&16_u16.to_le_bytes());
    out.extend_from_slice(b"data");
    out.extend_from_slice(&len.to_le_bytes());
    out.extend_from_slice(pcm16);
    out
}

/// `ffmpeg -i pipe:0 -f s16le -ac 1 -ar 16000 pipe:1`. No timeout (as in Node); the child dies
/// with the request when the client goes away.
async fn ffmpeg_to_pcm16(input: Vec<u8>, bin: &str) -> Result<Vec<u8>> {
    let mut cmd = tokio::process::Command::new(bin);
    cmd.args([
        "-hide_banner",
        "-loglevel",
        "error",
        "-i",
        "pipe:0",
        "-f",
        "s16le",
        "-ac",
        "1",
        "-ar",
        "16000",
        "pipe:1",
    ])
    .stdin(Stdio::piped())
    .stdout(Stdio::piped())
    .stderr(Stdio::piped())
    .kill_on_drop(true);
    let mut child = match cmd.spawn() {
        Ok(c) => KillOnDrop::new(c, false),
        Err(e) => {
            return Err(RelayError::new(
                "audio_decode_failed",
                format!("ffmpeg indisponível: {}", js::spawn_error(bin, &e)),
                500,
            ));
        }
    };
    if let Some(mut stdin) = child.child.stdin.take() {
        tokio::spawn(async move {
            let _ = stdin.write_all(&input).await;
            let _ = stdin.shutdown().await;
        });
    }
    let (stdout, stderr) = (child.child.stdout.take(), child.child.stderr.take());
    let ((out, _), (err, _)) = tokio::join!(
        read_capped(stdout, usize::MAX),
        read_capped(stderr, 1024 * 1024)
    );
    let status = child.child.wait().await.ok();
    child.reaped = true;
    match status {
        Some(s) if s.success() => Ok(out),
        other => {
            let code = other
                .and_then(|s| s.code())
                .map_or_else(|| "null".to_owned(), |c| c.to_string());
            let err = String::from_utf8_lossy(&err);
            Err(RelayError::new(
                "audio_decode_failed",
                format!("ffmpeg falhou ({code}): {}", js::utf16_suffix(&err, 300)),
                400,
            ))
        }
    }
}

pub async fn normalize(input: Vec<u8>, ffmpeg: &str) -> Result<Normalized> {
    if input.is_empty() {
        return Err(RelayError::new("empty_audio", "Áudio vazio", 400));
    }
    let direct = parse_wav(&input)
        .filter(|w| w.format == 1 && w.channels == 1 && w.sample_rate == 16000 && w.bits == 16)
        .map(|w| w.data.to_vec());
    let mut pcm16 = match direct {
        Some(pcm) => pcm,
        None => ffmpeg_to_pcm16(input, ffmpeg).await?,
    };
    if pcm16.len() % 2 == 1 {
        pcm16.pop();
    }
    let duration_ms = js::round(pcm16.len() as f64 / 2.0 / 16000.0 * 1000.0) as i64;
    if duration_ms < 200 {
        return Err(RelayError::new(
            "audio_too_short",
            "Áudio curto demais (<200 ms)",
            400,
        ));
    }
    let wav = encode_wav(&pcm16, 16000);
    Ok(Normalized {
        pcm16,
        wav,
        duration_ms,
    })
}

pub fn pcm16_to_f32(pcm16: &[u8]) -> Vec<f32> {
    pcm16
        .chunks_exact(2)
        .map(|c| f32::from(i16::from_le_bytes([c[0], c[1]])) / 32768.0)
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn wav_16k_mono_skips_ffmpeg() {
        let pcm = vec![0_u8; 16000];
        let wav = encode_wav(&pcm, 16000);
        let n = normalize(wav.clone(), "/nonexistent/ffmpeg")
            .await
            .expect("direct");
        assert_eq!(n.duration_ms, 500);
        assert_eq!(n.wav, wav);
    }

    #[tokio::test]
    async fn errors_match_node() {
        assert_eq!(
            normalize(Vec::new(), "ffmpeg").await.err().map(|e| e.code),
            Some("empty_audio".into())
        );
        let short = encode_wav(&[0_u8; 3000], 16000);
        assert_eq!(
            normalize(short, "ffmpeg").await.err().map(|e| e.code),
            Some("audio_too_short".into())
        );
        let err = normalize(b"not audio".to_vec(), "/nonexistent/ffmpeg")
            .await
            .err()
            .expect("spawn");
        assert_eq!(
            (err.status, err.message.as_ref()),
            (500, "ffmpeg indisponível: spawn /nonexistent/ffmpeg ENOENT")
        );
    }
}
