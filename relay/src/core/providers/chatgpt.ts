import { arch, platform } from 'node:os';
import { RelayError, baseLanguage } from '../types.ts';
import type { NormalizedAudio, Provider, ProviderCall, ProviderStatus } from '../types.ts';
import type { CodexAuth } from '../credentials/codex.ts';
import { upstream } from '../upstream.ts';

/** Endpoint interno (não documentado) que o ditado do Codex/ChatGPT usa. */
export const CHATGPT_TRANSCRIBE_URL = 'https://chatgpt.com/backend-api/transcribe';
const DESKTOP_VERSION = '26.429.30905';

const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

export class ChatGptProvider implements Provider {
  readonly id = 'chatgpt' as const;
  readonly label = 'ChatGPT (login do Codex)';
  readonly #auth: CodexAuth;
  readonly #url: string;

  constructor(auth: CodexAuth, url = CHATGPT_TRANSCRIBE_URL) {
    this.#auth = auth;
    this.#url = url;
  }

  async status(): Promise<ProviderStatus> {
    try {
      const c = await this.#auth.read();
      const hours = Math.round((c.expiresAt - Date.now()) / 3600_000);
      return { id: this.id, label: this.label, ok: true, detail: `token expira em ~${hours} h` };
    } catch (e) {
      return { id: this.id, label: this.label, ok: false, detail: (e as Error).message };
    }
  }

  async transcribe(audio: NormalizedAudio, call: ProviderCall): Promise<string> {
    let refreshed = false;
    for (let attempt = 0; ; attempt++) {
      const creds = await this.#auth.get();
      const form = new FormData();
      form.set('language', baseLanguage(call.language));
      form.set('file', new Blob([new Uint8Array(audio.wav)], { type: 'audio/wav' }), 'dictation.wav');
      const res = await fetch(upstream(this.#url), {
        method: 'POST',
        body: form,
        signal: call.signal ? AbortSignal.any([call.signal, AbortSignal.timeout(90_000)]) : AbortSignal.timeout(90_000),
        headers: {
          Authorization: `Bearer ${creds.accessToken}`,
          'ChatGPT-Account-Id': creds.accountId,
          originator: 'Codex Desktop',
          'User-Agent': `Codex Desktop/${DESKTOP_VERSION} (${platform()}; ${arch()})`,
          Accept: 'application/json',
        },
      });
      if (res.status === 401 && !refreshed) {
        refreshed = true;
        await this.#auth.refresh();
        continue;
      }
      if ((res.status === 429 || res.status >= 500) && attempt < 2) {
        await sleep(Number(res.headers.get('retry-after')) * 1000 || 1000 * (attempt + 1));
        continue;
      }
      const body = await res.text();
      if (!res.ok) {
        throw new RelayError(`chatgpt_http_${res.status}`, `ChatGPT transcribe HTTP ${res.status}: ${body.slice(0, 300)}`, res.status === 401 || res.status === 403 ? 503 : 502);
      }
      let text: unknown;
      try { text = (JSON.parse(body) as { text?: unknown }).text; } catch { /* abaixo */ }
      if (typeof text !== 'string') throw new RelayError('chatgpt_bad_response', 'Resposta do ChatGPT sem campo text', 502);
      return text.trim();
    }
  }
}
