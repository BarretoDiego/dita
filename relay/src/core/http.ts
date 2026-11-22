import { createHash, timingSafeEqual } from 'node:crypto';
import type { IncomingMessage, ServerResponse } from 'node:http';
import { RelayError, isProviderId } from './types.ts';
import type { VoiceCore } from './index.ts';
import { makeSticker } from './sticker.ts';

export interface HttpHandlerOptions {
  /** Token exigido em `Authorization: Bearer <token>`. */
  token: string;
  maxAudioBytes?: number;
  /** Limite do corpo em POST /v1/sticker (padrão 25 MB). */
  maxStickerBytes?: number;
  /** Binário do ffmpeg usado nas figurinhas (padrão "ffmpeg" no PATH). */
  ffmpegBin?: string;
  /** Prefixo das rotas, útil ao montar como plugin (ex.: "/voice"). */
  basePath?: string;
}

const digest = (s: string) => createHash('sha256').update(s).digest();

export const tokenMatches = (expected: string, header: string | undefined): boolean => {
  const m = /^Bearer\s+(.+)$/i.exec(header ?? '');
  if (!m || !expected) return false;
  return timingSafeEqual(digest(m[1]!.trim()), digest(expected));
};

const send = (res: ServerResponse, status: number, body: unknown) => {
  const json = JSON.stringify(body);
  res.writeHead(status, { 'Content-Type': 'application/json; charset=utf-8', 'Cache-Control': 'no-store', 'Content-Length': Buffer.byteLength(json) });
  res.end(json);
};

/**
 * Lê o corpo até `limit`. Se passar, rejeita com 413 mas continua drenando (descartando) o resto,
 * para o cliente receber a resposta em vez de um ECONNRESET.
 */
const readBody = (req: IncomingMessage, limit: number, what: 'audio' | 'media' = 'audio'): Promise<Buffer> =>
  new Promise((resolve, reject) => {
    const chunks: Buffer[] = [];
    let size = 0;
    let over = false;
    req.on('data', (chunk: Buffer) => {
      if (over) return;
      size += chunk.length;
      if (size > limit) {
        over = true;
        chunks.length = 0;
        const mb = Math.round(limit / 1e6);
        reject(new RelayError(`${what}_too_large`, what === 'audio' ? `Áudio maior que ${mb} MB` : `Arquivo maior que ${mb} MB`, 413));
        return;
      }
      chunks.push(chunk);
    });
    req.on('end', () => { if (!over) resolve(Buffer.concat(chunks)); });
    req.on('error', reject);
  });

/** Decodifica o dicionário enviado no header X-Voice-Dictionary (base64 de UTF-8, uma entrada por linha). */
export const decodeDictionaryHeader = (value: string | string[] | undefined): string[] => {
  const v = Array.isArray(value) ? value[0] : value;
  if (!v) return [];
  try {
    return Buffer.from(v, 'base64').toString('utf8').split(/\r?\n/).slice(0, 500);
  } catch {
    return [];
  }
};

/**
 * Handler HTTP no formato (req, res) do node:http. Rotas:
 *  GET  {base}/healthz
 *  GET  {base}/v1/providers
 *  POST {base}/v1/transcribe?provider=chatgpt&language=pt-BR&postprocess=1   (corpo: áudio, ex. audio/wav)
 *  POST {base}/v1/sticker?start=0&duration=5   (corpo: imagem ou vídeo curto; resposta: image/webp 512x512)
 * Retorna false quando a rota não é dele (para compor com outros handlers).
 */
export const createHttpHandler = (core: VoiceCore, opts: HttpHandlerOptions) => {
  const base = (opts.basePath ?? '').replace(/\/$/, '');
  const limit = opts.maxAudioBytes ?? 25 * 1024 * 1024;
  const stickerLimit = opts.maxStickerBytes ?? 25 * 1024 * 1024;
  return async (req: IncomingMessage, res: ServerResponse): Promise<boolean> => {
    const url = new URL(req.url ?? '/', 'http://relay.local');
    if (!url.pathname.startsWith(`${base}/`)) return false;
    const path = url.pathname.slice(base.length);
    try {
      if (path === '/healthz' && req.method === 'GET') {
        send(res, 200, { ok: true });
        return true;
      }
      if (path !== '/v1/providers' && path !== '/v1/transcribe' && path !== '/v1/sticker') return false;
      if (!tokenMatches(opts.token, req.headers.authorization)) {
        send(res, 401, { error: 'unauthorized', message: 'Token inválido' });
        return true;
      }
      if (path === '/v1/providers' && req.method === 'GET') {
        send(res, 200, { providers: await core.providers() });
        return true;
      }
      if (path === '/v1/transcribe' && req.method === 'POST') {
        const provider = url.searchParams.get('provider') ?? 'chatgpt';
        if (!isProviderId(provider)) throw new RelayError('unknown_provider', `Provider inválido: ${provider}`, 400);
        const abort = new AbortController();
        res.on('close', () => { if (!res.writableEnded) abort.abort(); });
        const audio = await readBody(req, limit);
        const result = await core.transcribe({
          audio,
          mimeType: req.headers['content-type'],
          provider,
          language: url.searchParams.get('language') ?? undefined,
          postprocess: ['1', 'true', 'on'].includes(url.searchParams.get('postprocess') ?? ''),
          dictionary: decodeDictionaryHeader(req.headers['x-voice-dictionary']),
          signal: abort.signal,
        });
        send(res, 200, result);
        return true;
      }
      if (path === '/v1/sticker' && req.method === 'POST') {
        const abort = new AbortController();
        res.on('close', () => { if (!res.writableEnded) abort.abort(); });
        const num = (name: string) => {
          const v = url.searchParams.get(name);
          if (v === null || v === '') return undefined;
          const n = Number(v);
          if (!Number.isFinite(n)) throw new RelayError('invalid_param', `Parâmetro ${name} inválido`, 400);
          return n;
        };
        const start = num('start');
        const duration = num('duration');
        const media = await readBody(req, stickerLimit, 'media');
        const sticker = await makeSticker(media, {
          mimeType: req.headers['content-type'],
          start,
          duration,
          ffmpegBin: opts.ffmpegBin,
          signal: abort.signal,
        });
        res.writeHead(200, {
          'Content-Type': 'image/webp',
          'Content-Length': sticker.bytes,
          'Cache-Control': 'no-store',
          'X-Sticker-Animated': sticker.animated ? '1' : '0',
          'X-Sticker-Bytes': String(sticker.bytes),
        });
        res.end(sticker.webp);
        return true;
      }
      send(res, 405, { error: 'method_not_allowed' });
      return true;
    } catch (e) {
      const err = e instanceof RelayError ? e : new RelayError('internal', (e as Error).message, 500);
      if (!res.headersSent) send(res, err.status, { error: err.code, message: err.message });
      return true;
    }
  };
};
