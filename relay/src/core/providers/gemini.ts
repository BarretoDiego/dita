import { RelayError } from '../types.ts';
import type { NormalizedAudio, Provider, ProviderCall, ProviderStatus } from '../types.ts';
import { upstream } from '../upstream.ts';

export interface GeminiOptions {
  /** Chave gratuita do Google AI Studio (https://aistudio.google.com/apikey). */
  apiKey?: string;
  model?: string;
}

export const buildGeminiPrompt = (language: string, terms: string[]): string =>
  [
    `Transcreva literalmente o áudio (idioma principal: ${language}).`,
    'O falante mistura português com termos técnicos em inglês: escreva esses termos em inglês, como são escritos (ex.: plugin, fork, merge, deploy, PR, nightly).',
    terms.length ? `Vocabulário esperado: ${terms.join(', ')}.` : '',
    'Não traduza, não resuma, não comente. Responda apenas com o texto transcrito, com pontuação.',
  ].filter(Boolean).join('\n');

/** Gemini pela API pública do AI Studio (generateContent com áudio inline). */
export class GeminiProvider implements Provider {
  readonly id = 'gemini' as const;
  readonly label = 'Gemini (chave AI Studio)';
  readonly #apiKey?: string;
  readonly #model: string;

  constructor(opts: GeminiOptions = {}) {
    this.#apiKey = opts.apiKey?.trim() || undefined;
    this.#model = opts.model ?? 'gemini-flash-latest';
  }

  async status(): Promise<ProviderStatus> {
    return this.#apiKey
      ? { id: this.id, label: this.label, ok: true, detail: `modelo ${this.#model}` }
      : { id: this.id, label: this.label, ok: false, detail: 'GEMINI_API_KEY não configurada (crie em aistudio.google.com/apikey)' };
  }

  async transcribe(audio: NormalizedAudio, call: ProviderCall): Promise<string> {
    if (!this.#apiKey) throw new RelayError('gemini_not_configured', 'Gemini sem GEMINI_API_KEY no relay', 503);
    const url = upstream(`https://generativelanguage.googleapis.com/v1beta/models/${encodeURIComponent(this.#model)}:generateContent`);
    const res = await fetch(url, {
      method: 'POST',
      signal: call.signal ? AbortSignal.any([call.signal, AbortSignal.timeout(90_000)]) : AbortSignal.timeout(90_000),
      headers: { 'Content-Type': 'application/json', 'x-goog-api-key': this.#apiKey },
      body: JSON.stringify({
        contents: [{ role: 'user', parts: [{ text: buildGeminiPrompt(call.language, call.terms) }, { inline_data: { mime_type: 'audio/wav', data: audio.wav.toString('base64') } }] }],
        generationConfig: { temperature: 0 },
      }),
    });
    const body = await res.text();
    if (!res.ok) throw new RelayError(`gemini_http_${res.status}`, `Gemini HTTP ${res.status}: ${body.slice(0, 300)}`, 502);
    const parsed = JSON.parse(body) as { candidates?: Array<{ content?: { parts?: Array<{ text?: string; thought?: boolean }> } }> };
    const text = parsed.candidates?.[0]?.content?.parts?.filter((p) => !p.thought).map((p) => p.text ?? '').join('') ?? '';
    if (!text.trim()) throw new RelayError('gemini_empty', 'Gemini não devolveu texto', 502);
    return text.trim();
  }
}
