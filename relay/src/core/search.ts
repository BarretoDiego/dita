import { spawn } from 'node:child_process';
import { existsSync } from 'node:fs';
import { homedir } from 'node:os';
import { join } from 'node:path';
import { RelayError } from './types.ts';
import type { Logger } from './types.ts';
import { upstream } from './upstream.ts';

/**
 * Busca para o atalho "Buscar" do teclado: o celular digita, o relay pergunta ao YouTube (yt-dlp) ou ao
 * Spotify (Web API, Client Credentials) e devolve links prontos para colar.
 *
 *  GET /v1/search?source=youtube|ytmusic|spotify&q=<texto>&limit=<1..10, padrão 8>
 *  → { results: [{ title, subtitle, url, thumb?, durationS? }] }
 *
 * Privacidade: o texto vai só para o serviço escolhido. Nada vai para disco; o relay guarda os resultados
 * em memória por SEARCH_CACHE_TTL_MS (no máximo SEARCH_CACHE_MAX buscas) e nunca escreve o texto no log.
 */

export type SearchSource = 'youtube' | 'ytmusic' | 'spotify';
export const SEARCH_SOURCES: readonly SearchSource[] = ['youtube', 'ytmusic', 'spotify'];

export interface SearchResult {
  title: string;
  /** Canal ou artistas. */
  subtitle: string;
  url: string;
  thumb?: string;
  durationS?: number;
}

export const SEARCH_MAX_CHARS = 200;
export const SEARCH_DEFAULT_LIMIT = 8;
export const SEARCH_MAX_LIMIT = 10;
export const SEARCH_CACHE_TTL_MS = 10 * 60_000;
export const SEARCH_CACHE_MAX = 200;
/** yt-dlp rodando ao mesmo tempo; o resto espera na fila. */
export const YTDLP_MAX_PARALLEL = 3;
export const YTDLP_TIMEOUT_MS = 15_000;
export const SPOTIFY_TIMEOUT_MS = 10_000;
/** Saída máxima lida do yt-dlp (o JSON de 10 itens planos tem poucos KB). */
const YTDLP_MAX_OUTPUT = 8 * 1024 * 1024;

type Env = Record<string, string | undefined>;

export interface SearchOptions {
  /** Roda o yt-dlp com estes argumentos e devolve o stdout (os testes trocam por um falso). */
  runYtDlp?: (args: string[]) => Promise<string>;
  fetch?: typeof fetch;
  env?: Env;
  now?: () => number;
  logger?: Pick<Logger, 'warn'>;
}

/**
 * yt-dlp: VOICE_YTDLP_BIN, senão ~/.local/bin/yt-dlp se existir (o PATH do serviço do systemd --user
 * costuma não ter ~/.local/bin), senão "yt-dlp" no PATH.
 */
export const ytDlpBin = (env: Env = process.env): string => {
  if (env.VOICE_YTDLP_BIN) return env.VOICE_YTDLP_BIN;
  const local = join(env.HOME || homedir(), '.local', 'bin', 'yt-dlp');
  return existsSync(local) ? local : 'yt-dlp';
};

/**
 * Roda o yt-dlp sem shell (argumentos em lista) e devolve o stdout. No tempo máximo mata o grupo inteiro
 * (o binário do PyInstaller roda um filho que seguraria a saída aberta) e falha na hora, sem esperar o pipe.
 */
export const runYtDlp = (bin: string, args: string[], timeoutMs = YTDLP_TIMEOUT_MS): Promise<string> =>
  new Promise((resolve, reject) => {
    const group = process.platform !== 'win32';
    const child = spawn(bin, args, { stdio: ['ignore', 'pipe', 'ignore'], detached: group });
    let done = false;
    const finish = (err: Error | null, out = '') => {
      if (done) return;
      done = true;
      clearTimeout(timer);
      if (err) reject(err); else resolve(out);
    };
    const kill = () => {
      try {
        if (group && child.pid) process.kill(-child.pid, 'SIGKILL'); else child.kill('SIGKILL');
      } catch { /* já saiu */ }
    };
    const timer = setTimeout(() => { kill(); finish(new Error('yt-dlp interrompido (tempo esgotado)')); }, timeoutMs);
    const chunks: Buffer[] = [];
    let size = 0;
    child.stdout.on('data', (c: Buffer) => {
      size += c.length;
      if (size > YTDLP_MAX_OUTPUT) { kill(); finish(new Error('saída do yt-dlp grande demais')); return; }
      chunks.push(c);
    });
    child.on('error', (e) => finish(new Error(`yt-dlp indisponível: ${e.message}`)));
    child.on('close', (code, sig) => {
      if (code === 0) return finish(null, Buffer.concat(chunks).toString('utf8'));
      finish(new Error(sig ? `yt-dlp interrompido (${sig})` : `yt-dlp saiu com ${code}`));
    });
  });

/** Valida os parâmetros da URL. `limit` fora de 1..10 é ajustado; texto vazio, longo ou fonte desconhecida dão 400. */
export const parseSearchParams = (params: URLSearchParams): { source: SearchSource; q: string; limit: number } => {
  const source = params.get('source') ?? '';
  const q = (params.get('q') ?? '').trim();
  if (!(SEARCH_SOURCES as readonly string[]).includes(source) || !q || q.length > SEARCH_MAX_CHARS) {
    throw new RelayError('invalid_search', 'Busca inválida', 400);
  }
  const n = Number(params.get('limit') ?? '');
  const limit = params.get('limit') && Number.isFinite(n) ? Math.min(SEARCH_MAX_LIMIT, Math.max(1, Math.round(n))) : SEARCH_DEFAULT_LIMIT;
  return { source: source as SearchSource, q, limit };
};

const VIDEO_ID = /^[A-Za-z0-9_-]{6,32}$/;
const str = (v: unknown) => (typeof v === 'string' ? v.trim() : '');
const duration = (v: unknown) => (typeof v === 'number' && Number.isFinite(v) && v >= 0 ? Math.round(v) : undefined);
const thumbOf = (id: string) => `https://i.ytimg.com/vi/${id}/mqdefault.jpg`;

const entriesOf = (json: string): Record<string, unknown>[] => {
  const v = JSON.parse(json) as { entries?: unknown };
  return Array.isArray(v?.entries) ? v.entries.filter((e): e is Record<string, unknown> => !!e && typeof e === 'object') : [];
};

/** Mapeia a saída de `yt-dlp --flat-playlist -J` (YouTube ou YouTube Music). Pula itens sem id. */
export const mapYtDlp = (source: 'youtube' | 'ytmusic', json: string, limit: number): SearchResult[] => {
  const host = source === 'ytmusic' ? 'https://music.youtube.com' : 'https://www.youtube.com';
  const out: SearchResult[] = [];
  for (const e of entriesOf(json)) {
    const id = str(e.id);
    if (!VIDEO_ID.test(id)) continue;
    const artists = source === 'ytmusic' && Array.isArray(e.artists)
      ? e.artists.map((a) => (typeof a === 'string' ? a : str((a as { name?: unknown } | null)?.name))).filter(Boolean).join(', ')
      : '';
    const r: SearchResult = {
      title: str(e.title),
      subtitle: artists || str(e.channel) || str(e.uploader),
      url: `${host}/watch?v=${id}`,
      thumb: thumbOf(id),
    };
    const d = duration(e.duration);
    if (d !== undefined) r.durationS = d;
    out.push(r);
    if (out.length >= limit) break;
  }
  return out;
};

interface SpotifyImage { url?: unknown; width?: unknown }

/** Menor capa com largura ≥ 64; sem nenhuma assim, a última da lista (o Spotify ordena da maior para a menor). */
const spotifyThumb = (images: unknown): string | undefined => {
  if (!Array.isArray(images) || !images.length) return undefined;
  const list = images as SpotifyImage[];
  const ok = list.filter((i) => typeof i?.width === 'number' && i.width >= 64 && str(i.url));
  const pick = ok.length ? ok.reduce((a, b) => ((b.width as number) < (a.width as number) ? b : a)) : list[list.length - 1];
  return str(pick?.url) || undefined;
};

export const mapSpotify = (body: unknown): SearchResult[] => {
  const items = (body as { tracks?: { items?: unknown } } | null)?.tracks?.items;
  if (!Array.isArray(items)) return [];
  const out: SearchResult[] = [];
  for (const t of items as Record<string, unknown>[]) {
    const url = str((t?.external_urls as { spotify?: unknown } | undefined)?.spotify);
    if (!url) continue;
    const artists = Array.isArray(t.artists) ? t.artists.map((a) => str((a as { name?: unknown } | null)?.name)).filter(Boolean).join(', ') : '';
    const r: SearchResult = { title: str(t.name), subtitle: artists, url };
    const thumb = spotifyThumb((t.album as { images?: unknown } | undefined)?.images);
    if (thumb) r.thumb = thumb;
    const ms = t.duration_ms;
    if (typeof ms === 'number' && Number.isFinite(ms) && ms >= 0) r.durationS = Math.round(ms / 1000);
    out.push(r);
  }
  return out;
};

export class Search {
  readonly #run: (args: string[]) => Promise<string>;
  readonly #fetch: typeof fetch;
  readonly #env: Env;
  readonly #now: () => number;
  readonly #logger?: Pick<Logger, 'warn'>;
  readonly #cache = new Map<string, { at: number; results: SearchResult[] }>();
  /** Mesma busca já em andamento: quem chega espera a mesma resposta. */
  readonly #inflight = new Map<string, Promise<SearchResult[]>>();
  #running = 0;
  readonly #queue: Array<() => void> = [];
  #spotifyToken: { value: string; until: number } | null = null;

  constructor(opts: SearchOptions = {}) {
    this.#env = opts.env ?? process.env;
    this.#run = opts.runYtDlp ?? ((args) => runYtDlp(ytDlpBin(this.#env), args));
    this.#fetch = opts.fetch ?? ((...a) => fetch(...a));
    this.#now = opts.now ?? Date.now;
    this.#logger = opts.logger;
  }

  get spotifyEnabled(): boolean {
    return !!(this.#env.VOICE_SPOTIFY_CLIENT_ID && this.#env.VOICE_SPOTIFY_CLIENT_SECRET);
  }

  /** Busca com cache. Erros: 404 spotify_off (sem as chaves), 502 search_failed (falha ou tempo esgotado). */
  async search(source: SearchSource, q: string, limit: number): Promise<SearchResult[]> {
    if (source === 'spotify' && !this.spotifyEnabled) throw new RelayError('spotify_off', 'Spotify não configurado neste relay', 404);
    const key = `${source}|${limit}|${q.trim().toLowerCase()}`;
    const hit = this.#cache.get(key);
    if (hit && this.#now() - hit.at < SEARCH_CACHE_TTL_MS) return hit.results;
    if (hit) this.#cache.delete(key);
    const pending = this.#inflight.get(key);
    if (pending) return pending;
    const job = this.#fresh(source, q.trim(), limit).then((results) => {
      this.#cache.set(key, { at: this.#now(), results });
      while (this.#cache.size > SEARCH_CACHE_MAX) this.#cache.delete(this.#cache.keys().next().value!);
      return results;
    }).finally(() => this.#inflight.delete(key));
    this.#inflight.set(key, job);
    return job;
  }

  async #fresh(source: SearchSource, q: string, limit: number): Promise<SearchResult[]> {
    const started = this.#now();
    try {
      if (source === 'spotify') return await this.#spotify(q, limit);
      const args = source === 'youtube'
        ? ['--flat-playlist', '-J', '--no-warnings', `ytsearch${limit}:${q}`]
        : ['--flat-playlist', '-J', '--no-warnings', '--playlist-end', String(limit), `https://music.youtube.com/search?q=${encodeURIComponent(q)}#songs`];
      return mapYtDlp(source, await this.#limited(() => this.#run(args)), limit);
    } catch {
      // só a fonte e o tempo: o texto da busca nunca vai para o log
      this.#logger?.warn('busca falhou', { source, ms: this.#now() - started });
      throw new RelayError('search_failed', 'Não consegui buscar agora', 502);
    }
  }

  /** No máximo YTDLP_MAX_PARALLEL processos ao mesmo tempo. */
  async #limited<T>(fn: () => Promise<T>): Promise<T> {
    // a vaga passa direto para o próximo da fila, sem brecha para um quarto processo
    if (this.#running >= YTDLP_MAX_PARALLEL) await new Promise<void>((r) => this.#queue.push(r));
    else this.#running++;
    try {
      return await fn();
    } finally {
      const next = this.#queue.shift();
      if (next) next(); else this.#running--;
    }
  }

  async #spotifyAccess(): Promise<string> {
    if (this.#spotifyToken && this.#now() < this.#spotifyToken.until) return this.#spotifyToken.value;
    const basic = Buffer.from(`${this.#env.VOICE_SPOTIFY_CLIENT_ID}:${this.#env.VOICE_SPOTIFY_CLIENT_SECRET}`).toString('base64');
    const res = await this.#fetch(upstream('https://accounts.spotify.com/api/token'), {
      method: 'POST',
      headers: { Authorization: `Basic ${basic}`, 'Content-Type': 'application/x-www-form-urlencoded' },
      body: new URLSearchParams({ grant_type: 'client_credentials' }).toString(),
      signal: AbortSignal.timeout(SPOTIFY_TIMEOUT_MS),
    });
    if (!res.ok) throw new Error(`token do Spotify: ${res.status}`);
    const body = (await res.json()) as { access_token?: unknown; expires_in?: unknown };
    const value = str(body.access_token);
    if (!value) throw new Error('token do Spotify sem access_token');
    const ttl = typeof body.expires_in === 'number' ? body.expires_in * 1000 : 3_600_000;
    // renova 60 s antes de vencer
    this.#spotifyToken = { value, until: this.#now() + ttl - 60_000 };
    return value;
  }

  async #spotify(q: string, limit: number): Promise<SearchResult[]> {
    const token = await this.#spotifyAccess();
    const qs = new URLSearchParams({ type: 'track', market: 'BR', limit: String(limit), q });
    const res = await this.#fetch(upstream(`https://api.spotify.com/v1/search?${qs}`), {
      headers: { Authorization: `Bearer ${token}` },
      signal: AbortSignal.timeout(SPOTIFY_TIMEOUT_MS),
    });
    if (res.status === 401) this.#spotifyToken = null;
    if (!res.ok) throw new Error(`busca do Spotify: ${res.status}`);
    return mapSpotify(await res.json()).slice(0, limit);
  }
}
