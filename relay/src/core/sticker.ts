import { spawn } from 'node:child_process';
import { mkdtemp, readFile, rm, stat, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { RelayError } from './types.ts';

/** Limites do WhatsApp para figurinhas. */
export const STICKER_SIZE = 512;
export const STATIC_MAX_BYTES = 100 * 1024;
export const ANIMATED_MAX_BYTES = 500 * 1024;
export const MAX_DURATION_S = 10;
export const MAX_FPS = 15;

export type MediaFormat = 'png' | 'jpeg' | 'webp' | 'gif' | 'mp4' | 'mov' | 'webm';

const MIME_FORMATS: Record<string, MediaFormat> = {
  'image/png': 'png',
  'image/apng': 'png',
  'image/jpeg': 'jpeg',
  'image/jpg': 'jpeg',
  'image/webp': 'webp',
  'image/gif': 'gif',
  'video/mp4': 'mp4',
  'video/quicktime': 'mov',
  'video/webm': 'webm',
  'video/x-matroska': 'webm',
};

const VIDEO_FORMATS = new Set<MediaFormat>(['mp4', 'mov', 'webm']);

/** Detecta o formato pelos bytes iniciais; cai para o Content-Type só se os bytes não disserem nada. */
export const sniffMedia = (buf: Buffer, mimeType?: string): MediaFormat | null => {
  const ascii = (a: number, b: number) => (buf.length >= b ? buf.toString('latin1', a, b) : '');
  if (buf.length >= 8 && buf.readUInt32BE(0) === 0x89504e47) return 'png';
  if (buf.length >= 3 && buf[0] === 0xff && buf[1] === 0xd8 && buf[2] === 0xff) return 'jpeg';
  if (ascii(0, 4) === 'GIF8') return 'gif';
  if (ascii(0, 4) === 'RIFF' && ascii(8, 12) === 'WEBP') return 'webp';
  if (buf.length >= 4 && buf.readUInt32BE(0) === 0x1a45dfa3) return 'webm';
  const box = ascii(4, 8);
  if (box === 'ftyp') return ascii(8, 12) === 'qt  ' ? 'mov' : 'mp4';
  if (['moov', 'mdat', 'wide', 'free', 'skip'].includes(box)) return 'mov';
  const mime = (mimeType ?? '').split(';')[0]!.trim().toLowerCase();
  return MIME_FORMATS[mime] ?? null;
};

/** Conta quadros de um GIF (para no `limit`). Retorna 0 se o arquivo estiver truncado antes do 1º quadro. */
export const gifFrameCount = (buf: Buffer, limit = Infinity): number => {
  if (buf.length < 13 || buf.toString('latin1', 0, 4) !== 'GIF8') return 0;
  let p = 13;
  const packed = buf[10]!;
  if (packed & 0x80) p += 3 * 2 ** ((packed & 0x07) + 1);
  const skipSubBlocks = () => {
    while (p < buf.length) {
      const size = buf[p]!;
      p += 1 + size;
      if (size === 0) return;
    }
  };
  let frames = 0;
  while (p < buf.length && frames < limit) {
    const marker = buf[p++];
    if (marker === 0x21) {
      p++; // label
      skipSubBlocks();
    } else if (marker === 0x2c) {
      if (p + 9 > buf.length) break;
      const local = buf[p + 8]!;
      p += 9;
      if (local & 0x80) p += 3 * 2 ** ((local & 0x07) + 1);
      p++; // LZW min code size
      skipSubBlocks();
      frames++;
    } else {
      break; // 0x3B (fim) ou lixo
    }
  }
  return frames;
};

export interface WebpInfo {
  width: number;
  height: number;
  animated: boolean;
  /** Quadros ANMF (1 para imagem estática). */
  frames: number;
}

/** Lê dimensões e animação de um WebP pelo cabeçalho (VP8X, VP8 ou VP8L). */
export const parseWebpInfo = (buf: Buffer): WebpInfo | null => {
  if (buf.length < 30 || buf.toString('latin1', 0, 4) !== 'RIFF' || buf.toString('latin1', 8, 12) !== 'WEBP') return null;
  const chunk = buf.toString('latin1', 12, 16);
  const d = 20;
  if (chunk === 'VP8X') {
    const animated = (buf[d]! & 0x02) !== 0;
    const width = buf.readUIntLE(d + 4, 3) + 1;
    const height = buf.readUIntLE(d + 7, 3) + 1;
    let frames = 0;
    let p = 12;
    while (p + 8 <= buf.length) {
      if (buf.toString('latin1', p, p + 4) === 'ANMF') frames++;
      const size = buf.readUInt32LE(p + 4);
      p += 8 + size + (size % 2);
    }
    return { width, height, animated, frames: animated ? frames : 1 };
  }
  if (chunk === 'VP8 ') {
    if (buf[d + 3] !== 0x9d || buf[d + 4] !== 0x01 || buf[d + 5] !== 0x2a) return null;
    return { width: buf.readUInt16LE(d + 6) & 0x3fff, height: buf.readUInt16LE(d + 8) & 0x3fff, animated: false, frames: 1 };
  }
  if (chunk === 'VP8L') {
    if (buf[d] !== 0x2f) return null;
    const bits = buf.readUInt32LE(d + 1);
    return { width: (bits & 0x3fff) + 1, height: ((bits >>> 14) & 0x3fff) + 1, animated: false, frames: 1 };
  }
  return null;
};

/** A entrada vira figurinha animada? (vídeo, GIF com mais de 1 quadro, WebP animado). */
export const isAnimatedInput = (buf: Buffer, format: MediaFormat): boolean => {
  if (VIDEO_FORMATS.has(format)) return true;
  if (format === 'gif') return gifFrameCount(buf, 2) > 1;
  if (format === 'webp') return parseWebpInfo(buf)?.animated ?? false;
  return false;
};

export interface StickerOptions {
  mimeType?: string;
  /** Início do trecho, em segundos (vídeo/GIF). */
  start?: number;
  /** Duração do trecho, em segundos (máx. 10). */
  duration?: number;
  ffmpegBin?: string;
  /** Tempo máximo de cada execução do ffmpeg (padrão 60 s). */
  timeoutMs?: number;
  /** Orçamento total para todas as tentativas (padrão 150 s). */
  totalTimeoutMs?: number;
  signal?: AbortSignal;
  /** Pasta-base dos temporários (padrão os.tmpdir()). */
  tmpRoot?: string;
}

export interface StickerResult {
  webp: Buffer;
  animated: boolean;
  bytes: number;
  /** Parâmetros da tentativa que coube no limite. */
  quality: number;
  fps?: number;
  duration?: number;
  attempts: number;
}

const fitFilter = [
  `scale=${STICKER_SIZE}:${STICKER_SIZE}:force_original_aspect_ratio=decrease:flags=lanczos`,
  'format=rgba',
  `pad=${STICKER_SIZE}:${STICKER_SIZE}:(ow-iw)/2:(oh-ih)/2:color=0x00000000`,
].join(',');

const runFfmpeg = (bin: string, args: string[], timeoutMs: number, signal?: AbortSignal): Promise<void> =>
  new Promise((resolve, reject) => {
    const child = spawn(bin, ['-hide_banner', '-loglevel', 'error', '-nostdin', '-y', ...args], {
      stdio: ['ignore', 'ignore', 'pipe'],
      signal,
      timeout: timeoutMs,
      killSignal: 'SIGKILL',
    });
    let err = '';
    child.stderr.on('data', (c: Buffer) => { if (err.length < 4000) err += c.toString(); });
    child.on('error', (e) => {
      if ((e as NodeJS.ErrnoException).code === 'ABORT_ERR') return; // o 'close' vem em seguida
      reject(new RelayError('ffmpeg_unavailable', `ffmpeg indisponível: ${e.message}`, 500, { cause: e }));
    });
    child.on('close', (code, sig) => {
      if (code === 0) return resolve();
      if (signal?.aborted) return reject(new RelayError('aborted', 'Requisição cancelada', 499));
      if (sig) return reject(new RelayError('sticker_timeout', 'A conversão demorou demais e foi interrompida', 504));
      reject(new RelayError('sticker_convert_failed', `Não consegui converter a mídia: ${err.trim().slice(-300) || `ffmpeg saiu com ${code}`}`, 422));
    });
  });

interface Attempt { quality: number; fps?: number; duration?: number }

const staticLadder: Attempt[] = [90, 80, 70, 60, 50, 40, 30, 20, 10].map((quality) => ({ quality }));

const animatedLadder = (duration: number): Attempt[] => {
  const steps: Array<[number, number, number]> = [
    // [qualidade, fps, fração da duração]
    [75, 15, 1], [60, 15, 1], [50, 12, 1], [40, 10, 1], [30, 10, 1],
    [30, 8, 0.75], [25, 8, 0.5], [20, 6, 0.4], [15, 5, 0.3],
  ];
  return steps.map(([quality, fps, frac]) => ({ quality, fps, duration: Math.max(0.5, Math.round(duration * frac * 100) / 100) }));
};

const parseSeconds = (v: number | undefined, name: string): number | undefined => {
  if (v === undefined) return undefined;
  if (!Number.isFinite(v) || v < 0) throw new RelayError('invalid_param', `Parâmetro ${name} inválido`, 400);
  return v;
};

/**
 * Converte imagem (png/jpeg/webp/gif) ou vídeo curto (mp4/webm/mov) em figurinha do WhatsApp:
 * WebP 512x512 com fundo transparente, estática < 100 KB ou animada < 500 KB (até 10 s, até 15 fps, loop infinito).
 * Trabalha numa pasta temporária própria, apagada sempre ao final.
 */
export const makeSticker = async (input: Buffer, opts: StickerOptions = {}): Promise<StickerResult> => {
  if (input.length === 0) throw new RelayError('empty_media', 'Mídia vazia', 400);
  const format = sniffMedia(input, opts.mimeType);
  if (!format) throw new RelayError('unsupported_media', 'Formato não suportado (use png, jpeg, webp, gif, mp4, webm ou mov)', 415);
  const start = parseSeconds(opts.start, 'start') ?? 0;
  const wanted = parseSeconds(opts.duration, 'duration');
  if (wanted !== undefined && (wanted === 0 || wanted > MAX_DURATION_S)) {
    throw new RelayError('invalid_param', `duration deve ficar entre 0 e ${MAX_DURATION_S} segundos`, 400);
  }
  const animated = isAnimatedInput(input, format);
  const bin = opts.ffmpegBin ?? 'ffmpeg';
  const perRun = opts.timeoutMs ?? 60_000;
  const deadline = Date.now() + (opts.totalTimeoutMs ?? 150_000);

  const dir = await mkdtemp(join(opts.tmpRoot ?? tmpdir(), 'voice-sticker-'));
  try {
    const src = join(dir, `in.${format}`);
    const out = join(dir, 'out.webp');
    await writeFile(src, input, { mode: 0o600 });
    const limit = animated ? ANIMATED_MAX_BYTES : STATIC_MAX_BYTES;
    const ladder = animated ? animatedLadder(wanted ?? MAX_DURATION_S) : staticLadder;
    let attempts = 0;
    let smallest = Infinity;
    for (const a of ladder) {
      const remaining = deadline - Date.now();
      if (remaining <= 1000) break;
      attempts++;
      const args = animated
        ? [
            '-i', src, '-ss', String(start), '-t', String(a.duration),
            '-vf', `fps=${a.fps},${fitFilter}`,
            '-an', '-sn', '-c:v', 'libwebp_anim', '-lossless', '0', '-quality', String(a.quality),
            '-compression_level', '4', '-loop', '0', '-f', 'webp', out,
          ]
        : [
            '-i', src, '-frames:v', '1', '-vf', fitFilter,
            '-an', '-c:v', 'libwebp', '-lossless', '0', '-quality', String(a.quality),
            '-compression_level', '6', '-f', 'webp', out,
          ];
      await runFfmpeg(bin, args, Math.min(perRun, remaining), opts.signal);
      const size = (await stat(out)).size;
      if (size === 0) throw new RelayError('sticker_convert_failed', 'Não consegui converter a mídia: saída vazia (o trecho escolhido existe?)', 422);
      smallest = Math.min(smallest, size);
      if (size < limit) {
        const webp = await readFile(out);
        return { webp, animated, bytes: webp.length, quality: a.quality, fps: a.fps, duration: a.duration, attempts };
      }
    }
    const kb = Number.isFinite(smallest) ? ` (menor tentativa: ${Math.round(smallest / 1024)} KB)` : '';
    throw new RelayError(
      'sticker_too_large',
      animated
        ? `Não foi possível deixar a figurinha animada abaixo de 500 KB${kb}. Tente um trecho mais curto (duration) ou um vídeo com menos movimento.`
        : `Não foi possível deixar a figurinha abaixo de 100 KB${kb}.`,
      422,
    );
  } finally {
    await rm(dir, { recursive: true, force: true });
  }
};
