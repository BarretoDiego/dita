import { randomBytes } from 'node:crypto';
import { RelayError } from './types.ts';

/**
 * Área de transferência compartilhada entre o celular e os computadores pareados.
 *
 * Só em memória: nada vai para disco, cada item some depois de CLIP_TTL_MS e o relay guarda no
 * máximo CLIP_MAX itens. Reiniciar o relay apaga tudo. Só texto (links incluídos), até CLIP_MAX_CHARS.
 *
 *  POST /v1/clip          {text, from: "phone"|"computer", device?}  → {id, at}
 *  GET  /v1/clip?since=ms → {clips: Clip[]} (mais novo primeiro, só os ainda válidos e mais novos que since)
 *  GET  /v1/clip/events   SSE: `event: clip` a cada item novo
 */

export const CLIP_TTL_MS = 10 * 60_000;
export const CLIP_MAX = 20;
export const CLIP_MAX_CHARS = 64 * 1024;
export const CLIP_MAX_BYTES = 4 * CLIP_MAX_CHARS + 1024;

export type ClipFrom = 'phone' | 'computer';

export interface Clip {
  id: string;
  text: string;
  from: ClipFrom;
  /** Nome curto do aparelho que mandou (ex.: "MacBook"), para mostrar de onde veio. */
  device: string;
  /** Epoch ms em que o relay recebeu. */
  at: number;
}

export class ClipBox {
  #items: Clip[] = [];
  readonly #listeners = new Set<(c: Clip) => void>();
  readonly #now: () => number;
  #last = 0;

  constructor(opts: { now?: () => number } = {}) {
    this.#now = opts.now ?? Date.now;
  }

  #sweep(): void {
    const min = this.#now() - CLIP_TTL_MS;
    this.#items = this.#items.filter((c) => c.at > min);
  }

  put(body: unknown): Clip {
    const b = (body ?? {}) as Record<string, unknown>;
    const text = typeof b.text === 'string' ? b.text : '';
    if (!text.trim()) throw new RelayError('invalid_clip', 'Texto vazio', 400);
    if (text.length > CLIP_MAX_CHARS) throw new RelayError('clip_too_large', 'Texto maior que 64 mil caracteres', 413);
    const from: ClipFrom = b.from === 'phone' ? 'phone' : 'computer';
    const device = typeof b.device === 'string' ? b.device.trim().slice(0, 40) : '';
    this.#sweep();
    // Mesmo texto mandado de novo: só sobe para o topo (não duplica).
    this.#items = this.#items.filter((c) => c.text !== text);
    // `at` estritamente crescente: o `since` dos clientes nunca perde um item do mesmo milissegundo.
    const at = Math.max(this.#now(), this.#last + 1);
    this.#last = at;
    const clip: Clip = { id: randomBytes(8).toString('hex'), text, from, device, at };
    this.#items.unshift(clip);
    this.#items.length = Math.min(this.#items.length, CLIP_MAX);
    for (const l of this.#listeners) l(clip);
    return clip;
  }

  list(since = 0): Clip[] {
    this.#sweep();
    return this.#items.filter((c) => c.at > since);
  }

  subscribe(fn: (c: Clip) => void): () => void {
    this.#listeners.add(fn);
    return () => this.#listeners.delete(fn);
  }

  clear(): void {
    this.#items = [];
  }
}
