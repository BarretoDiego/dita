//! WhatsApp stickers (relay/src/core/sticker.ts): WebP 512x512, static < 100 KB or
//! animated < 500 KB, through a quality ladder of ffmpeg runs in a private temp dir.

use std::time::{Duration, Instant};

use crate::{
    error::{RelayError, Result},
    js,
    proc::{Exec, Failure},
};

pub const STATIC_MAX_BYTES: u64 = 100 * 1024;
pub const ANIMATED_MAX_BYTES: u64 = 500 * 1024;
pub const MAX_DURATION_S: f64 = 10.0;

#[derive(Clone, Copy, PartialEq, Eq, Debug)]
pub enum Format {
    Png,
    Jpeg,
    Webp,
    Gif,
    Mp4,
    Mov,
    Webm,
}

impl Format {
    fn ext(self) -> &'static str {
        match self {
            Self::Png => "png",
            Self::Jpeg => "jpeg",
            Self::Webp => "webp",
            Self::Gif => "gif",
            Self::Mp4 => "mp4",
            Self::Mov => "mov",
            Self::Webm => "webm",
        }
    }

    fn video(self) -> bool {
        matches!(self, Self::Mp4 | Self::Mov | Self::Webm)
    }
}

/// Format from the leading bytes; the Content-Type only when the bytes say nothing.
pub fn sniff(buf: &[u8], mime: Option<&str>) -> Option<Format> {
    let ascii = |a: usize, b: usize| buf.get(a..b).unwrap_or_default();
    if buf.len() >= 8 && buf[..4] == [0x89, 0x50, 0x4e, 0x47] {
        return Some(Format::Png);
    }
    if buf.len() >= 3 && buf[..3] == [0xff, 0xd8, 0xff] {
        return Some(Format::Jpeg);
    }
    if ascii(0, 4) == b"GIF8" {
        return Some(Format::Gif);
    }
    if ascii(0, 4) == b"RIFF" && ascii(8, 12) == b"WEBP" {
        return Some(Format::Webp);
    }
    if buf.len() >= 4 && buf[..4] == [0x1a, 0x45, 0xdf, 0xa3] {
        return Some(Format::Webm);
    }
    let bx = ascii(4, 8);
    if bx == b"ftyp" {
        return Some(if ascii(8, 12) == b"qt  " {
            Format::Mov
        } else {
            Format::Mp4
        });
    }
    if [&b"moov"[..], b"mdat", b"wide", b"free", b"skip"].contains(&bx) {
        return Some(Format::Mov);
    }
    let mime = js::trim(
        mime.unwrap_or_default()
            .split(';')
            .next()
            .unwrap_or_default(),
    )
    .to_lowercase();
    Some(match mime.as_str() {
        "image/png" | "image/apng" => Format::Png,
        "image/jpeg" | "image/jpg" => Format::Jpeg,
        "image/webp" => Format::Webp,
        "image/gif" => Format::Gif,
        "video/mp4" => Format::Mp4,
        "video/quicktime" => Format::Mov,
        "video/webm" | "video/x-matroska" => Format::Webm,
        _ => return None,
    })
}

pub fn gif_frame_count(buf: &[u8], limit: usize) -> usize {
    if buf.len() < 13 || &buf[..4] != b"GIF8" {
        return 0;
    }
    let mut p = 13_usize;
    let packed = buf[10];
    if packed & 0x80 != 0 {
        p += 3 * (1 << ((packed & 0x07) + 1));
    }
    let skip_sub_blocks = |p: &mut usize| {
        while *p < buf.len() {
            let size = usize::from(buf[*p]);
            *p += 1 + size;
            if size == 0 {
                return;
            }
        }
    };
    let mut frames = 0;
    while p < buf.len() && frames < limit {
        let marker = buf[p];
        p += 1;
        if marker == 0x21 {
            p += 1;
            skip_sub_blocks(&mut p);
        } else if marker == 0x2c {
            if p + 9 > buf.len() {
                break;
            }
            let local = buf[p + 8];
            p += 9;
            if local & 0x80 != 0 {
                p += 3 * (1 << ((local & 0x07) + 1));
            }
            p += 1;
            skip_sub_blocks(&mut p);
            frames += 1;
        } else {
            break;
        }
    }
    frames
}

pub fn webp_animated(buf: &[u8]) -> bool {
    buf.len() >= 30
        && &buf[..4] == b"RIFF"
        && &buf[8..12] == b"WEBP"
        && &buf[12..16] == b"VP8X"
        && buf[20] & 0x02 != 0
}

fn animated_input(buf: &[u8], format: Format) -> bool {
    match format {
        f if f.video() => true,
        Format::Gif => gif_frame_count(buf, 2) > 1,
        Format::Webp => webp_animated(buf),
        _ => false,
    }
}

pub struct Sticker {
    pub webp: Vec<u8>,
    pub animated: bool,
}

const FIT: &str = "scale=512:512:force_original_aspect_ratio=decrease:flags=lanczos,format=rgba,pad=512:512:(ow-iw)/2:(oh-ih)/2:color=0x00000000";

/// `Math.max(0.5, Math.round(duration * frac * 100) / 100)` for each rung.
fn animated_ladder(duration: f64) -> Vec<(u32, u32, f64)> {
    [
        (75, 15, 1.0),
        (60, 15, 1.0),
        (50, 12, 1.0),
        (40, 10, 1.0),
        (30, 10, 1.0),
        (30, 8, 0.75),
        (25, 8, 0.5),
        (20, 6, 0.4),
        (15, 5, 0.3),
    ]
    .into_iter()
    .map(|(q, fps, frac)| {
        (
            q,
            fps,
            (js::round(duration * frac * 100.0) / 100.0).max(0.5),
        )
    })
    .collect()
}

pub fn check_seconds(v: Option<f64>, name: &str) -> Result<Option<f64>> {
    match v {
        Some(x) if !x.is_finite() || x < 0.0 => Err(RelayError::new(
            "invalid_param",
            format!("Parâmetro {name} inválido"),
            400,
        )),
        other => Ok(other),
    }
}

async fn run_ffmpeg(bin: &str, args: Vec<String>, timeout: Duration) -> Result<()> {
    let mut all: Vec<String> = ["-hide_banner", "-loglevel", "error", "-nostdin", "-y"]
        .iter()
        .map(|s| (*s).to_owned())
        .collect();
    all.extend(args);
    let mut exec = Exec::new(bin, all);
    exec.timeout = Some(timeout);
    exec.kill_signal = libc::SIGKILL;
    exec.max_buffer = 4000;
    exec.truncate_only = true;
    let out = exec.run().await;
    match out.failure {
        None => Ok(()),
        Some(Failure::Spawn(e)) => Err(RelayError::new(
            "ffmpeg_unavailable",
            format!("ffmpeg indisponível: {}", js::spawn_error(bin, &e)),
            500,
        )),
        Some(Failure::Timeout) => Err(RelayError::new(
            "sticker_timeout",
            "A conversão demorou demais e foi interrompida",
            504,
        )),
        Some(Failure::Exit(status)) if status.code().is_none() => Err(RelayError::new(
            "sticker_timeout",
            "A conversão demorou demais e foi interrompida",
            504,
        )),
        Some(other) => {
            let err = String::from_utf8_lossy(&out.stderr);
            let err = js::trim(&err);
            let code = match other {
                Failure::Exit(s) => s
                    .code()
                    .map_or_else(|| "null".to_owned(), |c| c.to_string()),
                _ => "null".to_owned(),
            };
            let detail = if err.is_empty() {
                format!("ffmpeg saiu com {code}")
            } else {
                js::utf16_suffix(err, 300).to_owned()
            };
            Err(RelayError::new(
                "sticker_convert_failed",
                format!("Não consegui converter a mídia: {detail}"),
                422,
            ))
        }
    }
}

pub async fn make(
    input: Vec<u8>,
    mime: Option<&str>,
    start: Option<f64>,
    duration: Option<f64>,
    ffmpeg: &str,
) -> Result<Sticker> {
    if input.is_empty() {
        return Err(RelayError::new("empty_media", "Mídia vazia", 400));
    }
    let Some(format) = sniff(&input, mime) else {
        return Err(RelayError::new(
            "unsupported_media",
            "Formato não suportado (use png, jpeg, webp, gif, mp4, webm ou mov)",
            415,
        ));
    };
    let start = check_seconds(start, "start")?.unwrap_or(0.0);
    let wanted = check_seconds(duration, "duration")?;
    if wanted.is_some_and(|w| w == 0.0 || w > MAX_DURATION_S) {
        return Err(RelayError::new(
            "invalid_param",
            "duration deve ficar entre 0 e 10 segundos",
            400,
        ));
    }
    let animated = animated_input(&input, format);
    let per_run = Duration::from_secs(60);
    let deadline = Instant::now() + Duration::from_secs(150);
    let dir = js::TempDir::new("voice-sticker-")
        .await
        .map_err(|e| RelayError::internal(e.to_string()))?;
    let src = dir.path().join(format!("in.{}", format.ext()));
    let out = dir.path().join("out.webp");
    write_private(&src, &input)
        .await
        .map_err(|e| RelayError::internal(e.to_string()))?;
    let limit = if animated {
        ANIMATED_MAX_BYTES
    } else {
        STATIC_MAX_BYTES
    };
    let rungs: Vec<(u32, Option<u32>, Option<f64>)> = if animated {
        animated_ladder(wanted.unwrap_or(MAX_DURATION_S))
            .into_iter()
            .map(|(q, f, d)| (q, Some(f), Some(d)))
            .collect()
    } else {
        [90, 80, 70, 60, 50, 40, 30, 20, 10]
            .into_iter()
            .map(|q| (q, None, None))
            .collect()
    };
    let (src_s, out_s) = (src.display().to_string(), out.display().to_string());
    let mut smallest: Option<u64> = None;
    for (quality, fps, dur) in rungs {
        let remaining = deadline.saturating_duration_since(Instant::now());
        if remaining <= Duration::from_secs(1) {
            break;
        }
        let args: Vec<String> = match (fps, dur) {
            (Some(fps), Some(d)) => vec![
                "-i".into(),
                src_s.clone(),
                "-ss".into(),
                js::number_to_string(start),
                "-t".into(),
                js::number_to_string(d),
                "-vf".into(),
                format!("fps={fps},{FIT}"),
                "-an".into(),
                "-sn".into(),
                "-c:v".into(),
                "libwebp_anim".into(),
                "-lossless".into(),
                "0".into(),
                "-quality".into(),
                quality.to_string(),
                "-compression_level".into(),
                "4".into(),
                "-loop".into(),
                "0".into(),
                "-f".into(),
                "webp".into(),
                out_s.clone(),
            ],
            _ => vec![
                "-i".into(),
                src_s.clone(),
                "-frames:v".into(),
                "1".into(),
                "-vf".into(),
                FIT.into(),
                "-an".into(),
                "-c:v".into(),
                "libwebp".into(),
                "-lossless".into(),
                "0".into(),
                "-quality".into(),
                quality.to_string(),
                "-compression_level".into(),
                "6".into(),
                "-f".into(),
                "webp".into(),
                out_s.clone(),
            ],
        };
        run_ffmpeg(ffmpeg, args, per_run.min(remaining)).await?;
        let size = tokio::fs::metadata(&out)
            .await
            .map_err(|e| RelayError::internal(e.to_string()))?
            .len();
        if size == 0 {
            return Err(RelayError::new(
                "sticker_convert_failed",
                "Não consegui converter a mídia: saída vazia (o trecho escolhido existe?)",
                422,
            ));
        }
        smallest = Some(smallest.map_or(size, |s| s.min(size)));
        if size < limit {
            let webp = tokio::fs::read(&out)
                .await
                .map_err(|e| RelayError::internal(e.to_string()))?;
            return Ok(Sticker { webp, animated });
        }
    }
    let kb = smallest
        .map(|s| {
            format!(
                " (menor tentativa: {} KB)",
                js::number_to_string(js::round(s as f64 / 1024.0))
            )
        })
        .unwrap_or_default();
    Err(RelayError::new(
        "sticker_too_large",
        if animated {
            format!(
                "Não foi possível deixar a figurinha animada abaixo de 500 KB{kb}. Tente um trecho mais curto (duration) ou um vídeo com menos movimento."
            )
        } else {
            format!("Não foi possível deixar a figurinha abaixo de 100 KB{kb}.")
        },
        422,
    ))
}

async fn write_private(path: &std::path::Path, bytes: &[u8]) -> std::io::Result<()> {
    use tokio::io::AsyncWriteExt;
    let mut options = tokio::fs::OpenOptions::new();
    options.write(true).create(true).truncate(true).mode(0o600);
    let mut f = options.open(path).await?;
    f.write_all(bytes).await
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn sniffs_by_bytes_then_mime() {
        assert_eq!(sniff(b"\x89PNG\r\n\x1a\n", None), Some(Format::Png));
        assert_eq!(sniff(b"\0\0\0\x18ftypqt  ", None), Some(Format::Mov));
        assert_eq!(sniff(b"\0\0\0\x18ftypisom", None), Some(Format::Mp4));
        assert_eq!(
            sniff(b"????", Some("Video/WebM; codecs=vp9")),
            Some(Format::Webm)
        );
        assert_eq!(sniff(b"????", Some("text/plain")), None);
    }

    #[test]
    fn ladder_matches_node() {
        let l = animated_ladder(3.0);
        assert_eq!(l[0], (75, 15, 3.0));
        assert_eq!(l[5], (30, 8, 2.25));
        assert_eq!(l[8], (15, 5, 0.9));
        assert_eq!(animated_ladder(1.0)[8].2, 0.5);
    }

    #[test]
    fn gif_frames() {
        let mut gif = b"GIF89a\x01\x00\x01\x00\x00\x00\x00".to_vec();
        for _ in 0..2 {
            gif.extend_from_slice(&[0x2c, 0, 0, 0, 0, 1, 0, 1, 0, 0, 2, 2, 0x4c, 0x01, 0]);
        }
        gif.push(0x3b);
        assert_eq!(gif_frame_count(&gif, 10), 2);
        assert!(animated_input(&gif, Format::Gif));
    }
}
