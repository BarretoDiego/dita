import WebSocket from 'ws';
import { RelayError, baseLanguage } from '../types.ts';
import type { NormalizedAudio, Provider, ProviderCall, ProviderStatus } from '../types.ts';
import type { ClaudeAuth } from '../credentials/claude.ts';
import { upstream } from '../upstream.ts';

/** Endpoint interno (não documentado) do ditado do Claude Code (`/voice`). */
export const CLAUDE_VOICE_URL = 'wss://api.anthropic.com/api/ws/speech_to_text/voice_stream';
const CHUNK_BYTES = 3200; // 100 ms de PCM16 a 16 kHz

/** Mesmo tratamento que o Claude Code aplica em x-config-keyterms (ASCII, sem vírgulas, até 1024 chars). */
export const formatKeyterms = (terms: string[]): string => {
  const seen = new Set<string>();
  const out: string[] = [];
  let len = 0;
  for (const t of terms) {
    const clean = t.replace(/,/g, ' ').replace(/[^\x20-\x7E]/g, '').replace(/\s+/g, ' ').trim();
    if (!clean || seen.has(clean)) continue;
    const add = clean.length + (out.length ? 1 : 0);
    if (len + add > 1024) break;
    seen.add(clean);
    out.push(clean);
    len += add;
  }
  return out.join(',');
};

export class ClaudeProvider implements Provider {
  readonly id = 'claude' as const;
  readonly label = 'Claude (ditado do Claude Code)';
  readonly #auth: ClaudeAuth;
  readonly #url: string;

  constructor(auth: ClaudeAuth, url = CLAUDE_VOICE_URL) {
    this.#auth = auth;
    this.#url = url;
  }

  async status(): Promise<ProviderStatus> {
    try {
      const c = await this.#auth.read();
      const min = Math.round((c.expiresAt - Date.now()) / 60_000);
      return { id: this.id, label: this.label, ok: true, detail: min > 0 ? `token expira em ~${min} min (renovado sob demanda)` : 'token expirado; será renovado no próximo uso' };
    } catch (e) {
      return { id: this.id, label: this.label, ok: false, detail: (e as Error).message };
    }
  }

  async transcribe(audio: NormalizedAudio, call: ProviderCall): Promise<string> {
    try {
      return await this.#once(audio, call);
    } catch (e) {
      if (e instanceof RelayError && e.code === 'claude_http_401') {
        await this.#auth.refresh();
        return this.#once(audio, call);
      }
      throw e;
    }
  }

  async #once(audio: NormalizedAudio, call: ProviderCall): Promise<string> {
    const creds = await this.#auth.get();
    const version = await this.#auth.version();
    const params = new URLSearchParams({
      encoding: 'linear16',
      sample_rate: '16000',
      channels: '1',
      endpointing_ms: '300',
      utterance_end_ms: '1000',
      language: baseLanguage(call.language),
      use_conversation_engine: 'true',
    });
    const headers: Record<string, string> = {
      Authorization: `Bearer ${creds.accessToken}`,
      'User-Agent': `claude-cli/${version} (external, cli)`,
      'x-app': 'cli',
    };
    const keyterms = formatKeyterms(call.terms);
    if (keyterms) headers['x-config-keyterms'] = keyterms;

    return new Promise<string>((resolve, reject) => {
      const ws = new WebSocket(`${upstream(this.#url)}?${params}`, { headers });
      const finals: string[] = [];
      let interim = '';
      let settled = false;
      let closeSent = false;
      const safety = setTimeout(() => finish(), Math.max(15_000, audio.durationMs + 15_000));
      const finish = (err?: Error) => {
        if (settled) return;
        settled = true;
        clearTimeout(safety);
        call.signal?.removeEventListener('abort', onAbort);
        if (interim) finals.push(interim);
        try { ws.close(); } catch { /* ignore */ }
        if (err) reject(err);
        else resolve(finals.join(' ').replace(/\s+/g, ' ').trim());
      };
      const onAbort = () => finish(new RelayError('aborted', 'Cancelado', 499));
      call.signal?.addEventListener('abort', onAbort);

      ws.on('unexpected-response', (_req, res) => {
        res.resume();
        finish(new RelayError(`claude_http_${res.statusCode}`, `Claude voice_stream recusou a conexão (HTTP ${res.statusCode})`, res.statusCode === 401 || res.statusCode === 403 ? 503 : 502));
      });
      ws.on('error', (e) => finish(new RelayError('claude_ws_error', `Erro no voice_stream: ${e.message}`, 502, { cause: e })));
      ws.on('open', async () => {
        ws.send(JSON.stringify({ type: 'KeepAlive' }));
        // Envia mais rápido que tempo real, em blocos de 100 ms.
        for (let i = 0; i < audio.pcm16.length && !settled; i += CHUNK_BYTES * 4) {
          for (let j = i; j < Math.min(i + CHUNK_BYTES * 4, audio.pcm16.length); j += CHUNK_BYTES) {
            ws.send(audio.pcm16.subarray(j, Math.min(j + CHUNK_BYTES, audio.pcm16.length)));
          }
          await new Promise((r) => setTimeout(r, 40));
        }
        if (!settled) {
          closeSent = true;
          ws.send(JSON.stringify({ type: 'CloseStream' }));
        }
      });
      ws.on('message', (data) => {
        let msg: { type?: string; data?: string; description?: string; error_code?: string; message?: string };
        try { msg = JSON.parse(data.toString()); } catch { return; }
        switch (msg.type) {
          case 'TranscriptInterim':
          case 'TranscriptText':
            if (msg.data) interim = msg.data;
            break;
          case 'TranscriptEndpoint':
            if (interim) finals.push(interim);
            interim = '';
            break;
          case 'TranscriptError':
          case 'error':
            finish(new RelayError('claude_transcript_error', `Claude: ${msg.description ?? msg.error_code ?? msg.message ?? 'erro'}`, 502));
            break;
          default:
            break;
        }
      });
      ws.on('close', (code, reason) => {
        if (!closeSent && code !== 1000 && !settled) {
          finish(new RelayError('claude_ws_closed', `voice_stream fechou (${code} ${reason.toString()})`, 502));
          return;
        }
        finish();
      });
    });
  }
}
