import { access } from 'node:fs/promises';
import { RelayError, baseLanguage, silentLogger } from '../types.ts';
import type { Logger, NormalizedAudio, Provider, ProviderCall, ProviderStatus } from '../types.ts';
import { pcm16ToFloat32 } from '../audio.ts';

export interface LocalOptions {
  /** Caminho do modelo GGUF (lido, nunca alterado). */
  modelPath?: string;
  /** Descarrega o modelo da GPU depois desse tempo sem uso. */
  idleUnloadMs?: number;
  logger?: Logger;
}

interface TcModel {
  transcribe(pcm: Float32Array, opts: Record<string, unknown>): Promise<{ text: string }>;
  dispose(): void;
}

/** Transcrição local com transcribe.cpp (Qwen3-ASR, Whisper etc.), privada e gratuita. */
export class LocalProvider implements Provider {
  readonly id = 'local' as const;
  readonly label = 'Local (Qwen3-ASR no homelab)';
  readonly #modelPath?: string;
  readonly #idleUnloadMs: number;
  readonly #log: Logger;
  #model: Promise<TcModel> | null = null;
  #queue: Promise<unknown> = Promise.resolve();
  #idleTimer: NodeJS.Timeout | null = null;

  constructor(opts: LocalOptions = {}) {
    this.#modelPath = opts.modelPath;
    this.#idleUnloadMs = opts.idleUnloadMs ?? 10 * 60_000;
    this.#log = opts.logger ?? silentLogger;
  }

  async status(): Promise<ProviderStatus> {
    if (!this.#modelPath) return { id: this.id, label: this.label, ok: false, detail: 'LOCAL_MODEL_PATH não configurado' };
    try {
      await access(this.#modelPath);
      await import('transcribe-cpp');
      return { id: this.id, label: this.label, ok: true, detail: this.#model ? 'modelo carregado' : 'modelo carrega no primeiro uso (~10 s)' };
    } catch (e) {
      return { id: this.id, label: this.label, ok: false, detail: (e as Error).message };
    }
  }

  #load(): Promise<TcModel> {
    if (!this.#modelPath) throw new RelayError('local_not_configured', 'LOCAL_MODEL_PATH não configurado', 503);
    const path = this.#modelPath;
    this.#model ??= (async () => {
      const t0 = Date.now();
      const { TranscribeModel } = await import('transcribe-cpp');
      const model = (await TranscribeModel.load(path)) as unknown as TcModel;
      this.#log.info('modelo local carregado', { ms: Date.now() - t0 });
      return model;
    })().catch((e) => {
      this.#model = null;
      throw new RelayError('local_load_failed', `Falha ao carregar modelo local: ${(e as Error).message}`, 503, { cause: e });
    });
    return this.#model;
  }

  #scheduleUnload() {
    if (this.#idleTimer) clearTimeout(this.#idleTimer);
    this.#idleTimer = setTimeout(() => void this.dispose(), this.#idleUnloadMs);
    this.#idleTimer.unref();
  }

  transcribe(audio: NormalizedAudio, call: ProviderCall): Promise<string> {
    // Um job por vez: a GPU é compartilhada com o T3.
    const job = this.#queue.then(async () => {
      const model = await this.#load();
      try {
        const opts: Record<string, unknown> = { language: baseLanguage(call.language) };
        if (call.terms.length) opts.vocabulary = call.terms.slice(0, 64);
        if (call.signal) opts.signal = call.signal;
        const r = await model.transcribe(pcm16ToFloat32(audio.pcm16), opts);
        return r.text.trim();
      } finally {
        this.#scheduleUnload();
      }
    });
    this.#queue = job.catch(() => undefined);
    return job;
  }

  async dispose(): Promise<void> {
    if (this.#idleTimer) clearTimeout(this.#idleTimer);
    this.#idleTimer = null;
    const m = this.#model;
    this.#model = null;
    if (m) {
      try { (await m).dispose(); this.#log.info('modelo local descarregado'); } catch { /* já falhou */ }
    }
  }
}
