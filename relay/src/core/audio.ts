import { spawn } from 'node:child_process';
import { RelayError } from './types.ts';
import type { NormalizedAudio } from './types.ts';

export interface WavInfo {
  format: number;
  channels: number;
  sampleRate: number;
  bitsPerSample: number;
  data: Buffer;
}

/** Lê um WAV RIFF. Retorna null se não for WAV válido. */
export const parseWav = (buf: Buffer): WavInfo | null => {
  if (buf.length < 12 || buf.toString('ascii', 0, 4) !== 'RIFF' || buf.toString('ascii', 8, 12) !== 'WAVE') return null;
  let offset = 12;
  let fmt: Omit<WavInfo, 'data'> | null = null;
  while (offset + 8 <= buf.length) {
    const id = buf.toString('ascii', offset, offset + 4);
    const size = buf.readUInt32LE(offset + 4);
    const start = offset + 8;
    if (id === 'fmt ' && start + 16 <= buf.length) {
      fmt = {
        format: buf.readUInt16LE(start),
        channels: buf.readUInt16LE(start + 2),
        sampleRate: buf.readUInt32LE(start + 4),
        bitsPerSample: buf.readUInt16LE(start + 14),
      };
    } else if (id === 'data' && fmt) {
      // Alguns gravadores escrevem size 0/0xFFFFFFFF em streaming: usa o resto do buffer.
      const end = size === 0 || start + size > buf.length ? buf.length : start + size;
      return { ...fmt, data: buf.subarray(start, end) };
    }
    offset = start + size + (size % 2);
  }
  return null;
};

export const encodeWav = (pcm16: Buffer, sampleRate = 16000): Buffer => {
  const header = Buffer.alloc(44);
  header.write('RIFF', 0, 'ascii');
  header.writeUInt32LE(36 + pcm16.length, 4);
  header.write('WAVE', 8, 'ascii');
  header.write('fmt ', 12, 'ascii');
  header.writeUInt32LE(16, 16);
  header.writeUInt16LE(1, 20);
  header.writeUInt16LE(1, 22);
  header.writeUInt32LE(sampleRate, 24);
  header.writeUInt32LE(sampleRate * 2, 28);
  header.writeUInt16LE(2, 32);
  header.writeUInt16LE(16, 34);
  header.write('data', 36, 'ascii');
  header.writeUInt32LE(pcm16.length, 40);
  return Buffer.concat([header, pcm16]);
};

/** Converte qualquer formato para PCM16 mono 16 kHz via ffmpeg, só por pipes (nada vai para o disco). */
export const ffmpegToPcm16 = (input: Buffer, ffmpegBin = 'ffmpeg', signal?: AbortSignal): Promise<Buffer> =>
  new Promise((resolve, reject) => {
    const child = spawn(ffmpegBin, ['-hide_banner', '-loglevel', 'error', '-i', 'pipe:0', '-f', 's16le', '-ac', '1', '-ar', '16000', 'pipe:1'], {
      stdio: ['pipe', 'pipe', 'pipe'],
      signal,
    });
    const out: Buffer[] = [];
    let err = '';
    child.stdout.on('data', (c: Buffer) => out.push(c));
    child.stderr.on('data', (c: Buffer) => { err += c.toString(); });
    child.on('error', (e) => reject(new RelayError('audio_decode_failed', `ffmpeg indisponível: ${e.message}`, 500, { cause: e })));
    child.on('close', (code) => {
      if (code === 0) resolve(Buffer.concat(out));
      else reject(new RelayError('audio_decode_failed', `ffmpeg falhou (${code}): ${err.slice(-300)}`, 400));
    });
    child.stdin.on('error', () => {});
    child.stdin.end(input);
  });

export const normalizeAudio = async (input: Buffer, opts: { ffmpegBin?: string; signal?: AbortSignal } = {}): Promise<NormalizedAudio> => {
  if (input.length === 0) throw new RelayError('empty_audio', 'Áudio vazio', 400);
  const wav = parseWav(input);
  let pcm16: Buffer;
  if (wav && wav.format === 1 && wav.channels === 1 && wav.sampleRate === 16000 && wav.bitsPerSample === 16) {
    pcm16 = wav.data;
  } else {
    pcm16 = await ffmpegToPcm16(input, opts.ffmpegBin, opts.signal);
  }
  if (pcm16.length % 2 === 1) pcm16 = pcm16.subarray(0, pcm16.length - 1);
  const durationMs = Math.round((pcm16.length / 2 / 16000) * 1000);
  if (durationMs < 200) throw new RelayError('audio_too_short', 'Áudio curto demais (<200 ms)', 400);
  return { pcm16, wav: encodeWav(pcm16), sampleRate: 16000, durationMs };
};

export const pcm16ToFloat32 = (pcm16: Buffer): Float32Array => {
  const n = pcm16.length >> 1;
  const out = new Float32Array(n);
  for (let i = 0; i < n; i++) out[i] = pcm16.readInt16LE(i * 2) / 32768;
  return out;
};
