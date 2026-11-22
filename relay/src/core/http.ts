import { isIP } from 'node:net';
import { parseRewrite } from './rewrite.ts';
import { createHash, timingSafeEqual } from 'node:crypto';
import { hostname } from 'node:os';
import type { IncomingMessage, ServerResponse } from 'node:http';
import { RelayError, isProviderId } from './types.ts';
import type { VoiceCore } from './index.ts';
import { makeSticker } from './sticker.ts';
import { Pairing, RateLimiter } from './pairing.ts';
import { PROFILE_MAX_BYTES, ProfileConflict } from './profile.ts';
import type { ProfileStore } from './profile.ts';
import { CLIP_MAX_BYTES } from './clip.ts';
import type { ClipBox } from './clip.ts';
import { parseSearchParams } from './search.ts';
import type { Search } from './search.ts';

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
  /** Identidade devolvida em GET /v1/pair (o celular confirma o pareamento por ela). */
  pair?: { name: string; version: string };
  /**
   * Pareamento v2 (QR com segredo de uso único + aprovação no desktop) e tokens por aparelho.
   * Sem isso, só o token mestre vale e as rotas de claim/admin não existem.
   */
  pairing?: Pairing;
  /** Limites por IP das rotas sem Bearer (claim e polling). */
  /** Perfil do teclado (tema e preferências) sincronizado entre celular e desktop. */
  profile?: ProfileStore;
  /** Área de transferência compartilhada (só memória). */
  clips?: ClipBox;
  /** Busca no YouTube, YouTube Music e Spotify (GET /v1/search). Sem isso, a rota não existe. */
  search?: Search;
  claimRateLimit?: { max: number; windowMs: number };
  pollRateLimit?: { max: number; windowMs: number };
}

const digest = (s: string) => createHash('sha256').update(s).digest();

export const bearerOf = (header: string | undefined): string | null => {
  const m = /^Bearer\s+(.+)$/i.exec(header ?? '');
  return m ? m[1]!.trim() : null;
};

export const tokenMatches = (expected: string, header: string | undefined): boolean => {
  const got = bearerOf(header);
  if (got === null || !expected) return false;
  return timingSafeEqual(digest(got), digest(expected));
};

const isLoopback = (addr: string | undefined) => !!addr && (addr === '::1' || addr.startsWith('127.') || addr.startsWith('::ffff:127.'));

/** Pedido feito no próprio computador (não repassado por tailscale serve/proxy). */
export const isLocalRequest = (req: IncomingMessage): boolean =>
  isLoopback(req.socket.remoteAddress) &&
  !('encrypted' in req.socket && (req.socket as { encrypted?: boolean }).encrypted) &&
  !req.headers['x-forwarded-for'] && !req.headers['forwarded'] && !req.headers['tailscale-user-login'];

/**
 * Chave do cliente para o limite de taxa. Atrás de um proxy local (tailscale serve), vale o ÚLTIMO salto do
 * X-Forwarded-For (o que o proxy viu; os anteriores o cliente pode inventar) ou, sem ele, o login do Tailscale.
 * Fora disso, o endereço do socket.
 */
export const clientIp = (req: IncomingMessage): string => {
  const remote = req.socket.remoteAddress ?? '?';
  if (!isLoopback(remote)) return remote;
  const xff = req.headers['x-forwarded-for'];
  const hops = (Array.isArray(xff) ? xff.join(',') : xff ?? '').split(',').map((h) => h.trim()).filter(Boolean);
  if (hops.length) return hops[hops.length - 1]!;
  const login = req.headers['tailscale-user-login'];
  if (login) return `ts:${Array.isArray(login) ? login[0] : login}`;
  return remote;
};

/** Contrato de pareamento (header X-Pair-V): 3 = segredo no header X-Pair-Secret, 404 com corpo JSON e ack. */
export const PAIR_CONTRACT_VERSION = '3';

/** Segredo do pareamento: header X-Pair-Secret (preferido) ou ?secret= (celulares antigos). */
const pairSecretOf = (req: IncomingMessage, url: URL): string => {
  const h = req.headers['x-pair-secret'];
  const v = Array.isArray(h) ? h[0] : h;
  return v?.trim() || url.searchParams.get('secret') || '';
};

const readJson = async (req: IncomingMessage, limit = 4096): Promise<Record<string, unknown>> => {
  const raw = await new Promise<Buffer>((resolve, reject) => {
    const chunks: Buffer[] = [];
    let size = 0;
    req.on('data', (c: Buffer) => {
      size += c.length;
      if (size <= limit) chunks.push(c);
    });
    req.on('end', () => (size > limit ? reject(new RelayError('body_too_large', `Corpo maior que ${Math.round(limit / 1024)} KB`, 413)) : resolve(Buffer.concat(chunks))));
    req.on('error', reject);
  });
  try {
    const v = JSON.parse(raw.toString('utf8')) as unknown;
    if (v && typeof v === 'object' && !Array.isArray(v)) return v as Record<string, unknown>;
  } catch { /* cai no erro abaixo */ }
  throw new RelayError('invalid_json', 'Corpo deve ser um objeto JSON', 400);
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
 *  GET  {base}/v1/pair      → { name, version, providers }
 *  POST {base}/v1/pair/claim, GET {base}/v1/pair/claim/<id> (X-Pair-Secret ou ?secret=), POST …/<id>/ack   (sem Bearer; pareamento v2)
 *  /v1/admin/...  (só local + token mestre: segredo do QR, aprovar/recusar, aparelhos)
 *  POST {base}/v1/transcribe?provider=chatgpt&language=pt-BR&postprocess=1   (corpo: áudio, ex. audio/wav)
 *  POST {base}/v1/sticker?start=0&duration=5   (corpo: imagem ou vídeo curto; resposta: image/webp 512x512)
 *  POST/GET {base}/v1/clip, GET {base}/v1/clip/events   (área de transferência compartilhada, só memória)
 *  GET  {base}/v1/search?source=youtube|ytmusic|spotify&q=…&limit=8   → { results }
 * Retorna false quando a rota não é dele (para compor com outros handlers).
 */
export const createHttpHandler = (core: VoiceCore, opts: HttpHandlerOptions) => {
  const base = (opts.basePath ?? '').replace(/\/$/, '');
  const limit = opts.maxAudioBytes ?? 25 * 1024 * 1024;
  const stickerLimit = opts.maxStickerBytes ?? 25 * 1024 * 1024;
  const pair = opts.pair ?? { name: hostname(), version: '0.0.0' };
  const pairing = opts.pairing;
  const claimLimit = new RateLimiter(opts.claimRateLimit?.max ?? 10, opts.claimRateLimit?.windowMs ?? 60_000);
  const pollLimit = new RateLimiter(opts.pollRateLimit?.max ?? 90, opts.pollRateLimit?.windowMs ?? 60_000);
  const isMaster = (req: IncomingMessage) => tokenMatches(opts.token, req.headers.authorization);
  const authorized = (req: IncomingMessage) => {
    if (isMaster(req)) return true;
    const t = bearerOf(req.headers.authorization);
    if (!t || !pairing) return false;
    const ua = req.headers['user-agent'] ?? '';
    let androidIp: string | undefined;
    if (/^Dalvik\/.*\bAndroid\b/.test(ua) || ua.startsWith('Dita-Android/')) {
      const ip = clientIp(req).toLowerCase().replace(/^::ffff:/, '');
      if ((isIP(ip) === 4 && ip.startsWith('100.') && +ip.split('.')[1]! >= 64 && +ip.split('.')[1]! < 128)
        || (isIP(ip) === 6 && ip.startsWith('fd7a:115c:a1e0:'))) androidIp = ip;
    }
    return pairing.matchesDevice(t, androidIp);
  };
  return async (req: IncomingMessage, res: ServerResponse): Promise<boolean> => {
    const url = new URL(req.url ?? '/', 'http://relay.local');
    if (!url.pathname.startsWith(`${base}/`)) return false;
    const path = url.pathname.slice(base.length);
    // Versão do contrato de pareamento: o celular só cai para ?secret= quando um 404 vem sem este header (relay antigo).
    if (path === '/v1/pair' || path.startsWith('/v1/pair/')) res.setHeader('X-Pair-V', PAIR_CONTRACT_VERSION);
    try {
      if (path === '/healthz' && req.method === 'GET') {
        send(res, 200, { ok: true });
        return true;
      }
      if (pairing && path === '/v1/pair/claim') {
        if (req.method !== 'POST') { send(res, 405, { error: 'method_not_allowed' }); return true; }
        if (!claimLimit.allow(clientIp(req))) throw new RelayError('rate_limited', 'Muitas tentativas; espere um minuto', 429);
        const body = await readJson(req);
        send(res, 202, pairing.claim({ secret: body.secret, device: body.device, nonce: body.nonce }));
        return true;
      }
      const ackMatch = /^\/v1\/pair\/claim\/([0-9a-f]{32})\/ack$/.exec(path);
      if (pairing && ackMatch) {
        if (req.method !== 'POST') { send(res, 405, { error: 'method_not_allowed' }); return true; }
        if (!pollLimit.allow(clientIp(req))) throw new RelayError('rate_limited', 'Muitas consultas; espere um minuto', 429);
        pairing.ack(ackMatch[1]!, pairSecretOf(req, url));
        send(res, 200, { ok: true });
        return true;
      }
      const claimMatch = /^\/v1\/pair\/claim\/([0-9a-f]{32})$/.exec(path);
      if (pairing && claimMatch) {
        if (req.method !== 'GET') { send(res, 405, { error: 'method_not_allowed' }); return true; }
        if (!pollLimit.allow(clientIp(req))) throw new RelayError('rate_limited', 'Muitas consultas; espere um minuto', 429);
        const r = pairing.poll(claimMatch[1]!, pairSecretOf(req, url));
        send(res, 200, r.status === 'approved' && r.token ? { status: r.status, token: r.token, name: pair.name } : { status: r.status });
        return true;
      }
      if (pairing && path.startsWith('/v1/admin/')) {
        // só o desktop, no próprio computador, com o token mestre
        if (!isLocalRequest(req) || !isMaster(req)) { send(res, 403, { error: 'forbidden', message: 'Só o app do computador' }); return true; }
        const reqMatch = /^\/v1\/admin\/pair\/requests\/([0-9a-f]{32})\/(approve|deny)$/.exec(path);
        const devMatch = /^\/v1\/admin\/devices\/([0-9a-f]{16})$/.exec(path);
        if (path === '/v1/admin/pair/secret' && req.method === 'POST') { send(res, 200, pairing.createSecret()); return true; }
        if (path === '/v1/admin/pair/requests' && req.method === 'GET') { send(res, 200, { requests: pairing.pending() }); return true; }
        if (reqMatch && req.method === 'POST') {
          if (reqMatch[2] === 'approve') send(res, 200, { device: pairing.approve(reqMatch[1]!) });
          else { pairing.deny(reqMatch[1]!); send(res, 200, { ok: true }); }
          return true;
        }
        if (path === '/v1/admin/devices' && req.method === 'GET') { send(res, 200, { devices: pairing.devices() }); return true; }
        if (devMatch && req.method === 'DELETE') {
          if (!pairing.revoke(devMatch[1]!)) throw new RelayError('unknown_device', 'Aparelho não encontrado', 404);
          send(res, 200, { ok: true });
          return true;
        }
        send(res, 404, { error: 'not_found' });
        return true;
      }
      if (!['/v1/rewrite', '/v1/rewrite/models', '/v1/providers', '/v1/pair', '/v1/transcribe', '/v1/sticker', '/v1/profile', '/v1/profile/events', '/v1/clip', '/v1/clip/events', '/v1/clip/sync', '/v1/search'].includes(path)) return false;
      if (!opts.profile && path.startsWith('/v1/profile')) return false;
      if (!opts.clips && path.startsWith('/v1/clip')) return false;
      if (!opts.search && path === '/v1/search') return false;
      if (!authorized(req)) {
        send(res, 401, { error: 'unauthorized', message: 'Token inválido' });
        return true;
      }
      if (path === '/v1/rewrite/models' && req.method === 'GET') {
        if (!core.writingModels) throw new RelayError('unavailable', 'Catálogo indisponível', 503);
        const abort = new AbortController();
        res.once('close', () => { if (!res.writableEnded) abort.abort(); });
        send(res, 200, await core.writingModels(url.searchParams.get('agent') || 'server', abort.signal));
        return true;
      }
      if (path === '/v1/rewrite' && req.method === 'POST') {
        if (!core.rewrite) throw new RelayError('unavailable', 'Reescrita indisponível neste relay', 503);
        const abort = new AbortController();
        res.once('close', () => { if (!res.writableEnded) abort.abort(); });
        const input = parseRewrite(await readJson(req, 32 * 1024));
        send(res, 200, { text: await core.rewrite(input, abort.signal) });
        return true;
      }
      if (path === '/v1/providers' && req.method === 'GET') {
        send(res, 200, { providers: await core.providers() });
        return true;
      }
      if (opts.profile && path === '/v1/profile') {
        if (req.method === 'GET') { send(res, 200, opts.profile.get()); return true; }
        if (req.method === 'PUT') {
          const len = Number(req.headers['content-length'] ?? 0);
          if (len > PROFILE_MAX_BYTES) throw new RelayError('body_too_large', 'Perfil maior que 256 KB', 413);
          const body = await readJson(req, PROFILE_MAX_BYTES);
          try {
            send(res, 200, opts.profile.put(body));
          } catch (e) {
            if (e instanceof ProfileConflict) { send(res, 409, { error: e.code, message: e.message, ...e.current }); return true; }
            throw e;
          }
          return true;
        }
      }
      if (opts.profile && path === '/v1/profile/events' && req.method === 'GET') {
        // SSE: o estado atual na conexão e cada versão nova depois
        res.writeHead(200, { 'Content-Type': 'text/event-stream; charset=utf-8', 'Cache-Control': 'no-store', Connection: 'keep-alive', 'X-Accel-Buffering': 'no' });
        const push = (st: unknown) => res.write(`event: profile\ndata: ${JSON.stringify(st)}\n\n`);
        push(opts.profile.get());
        const off = opts.profile.subscribe(push);
        const ping = setInterval(() => res.write(': ping\n\n'), 25_000);
        res.on('close', () => { off(); clearInterval(ping); });
        return true;
      }
      if (opts.clips && path === '/v1/clip/sync' && req.method === 'POST') {
        opts.clips.importPeer(await readJson(req, CLIP_MAX_BYTES));
        send(res, 200, { ok: true });
        return true;
      }
      if (opts.clips && path === '/v1/clip') {
        res.setHeader('Dita-Clip-Protocol', '2');
        res.setHeader('Cache-Control', 'no-store');
        if (req.method === 'GET') {
          const since = Number(url.searchParams.get('since') ?? 0);
          send(res, 200, { clips: opts.clips.list(Number.isFinite(since) ? since : 0) });
          return true;
        }
        if (req.method === 'POST') {
          const len = Number(req.headers['content-length'] ?? 0);
          if (len > CLIP_MAX_BYTES) throw new RelayError('clip_too_large', 'Texto grande demais', 413);
          const c = opts.clips.put(await readJson(req, CLIP_MAX_BYTES));
          send(res, 200, { id: c.id, at: c.at });
          return true;
        }
        send(res, 405, { error: 'method_not_allowed' });
        return true;
      }
      if (opts.clips && path === '/v1/clip/events' && req.method === 'GET') {
        // SSE: cada item novo; quem conecta pega o que perdeu com GET /v1/clip?since=
        res.writeHead(200, { 'Content-Type': 'text/event-stream; charset=utf-8', 'Cache-Control': 'no-store', Connection: 'keep-alive', 'X-Accel-Buffering': 'no' });
        res.write(': ok\n\n');
        const off = opts.clips.subscribe((c) => res.write(`event: clip\ndata: ${JSON.stringify(c)}\n\n`));
        const ping = setInterval(() => res.write(': ping\n\n'), 25_000);
        res.on('close', () => { off(); clearInterval(ping); });
        return true;
      }
      if (opts.search && path === '/v1/search') {
        if (req.method !== 'GET') { send(res, 405, { error: 'method_not_allowed' }); return true; }
        const { source, q, limit } = parseSearchParams(url.searchParams);
        send(res, 200, { results: await opts.search.search(source, q, limit) });
        return true;
      }
      if (path === '/v1/pair' && req.method === 'GET') {
        send(res, 200, { name: pair.name, version: pair.version, providers: await core.providers() });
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
