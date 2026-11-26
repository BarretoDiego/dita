import { silentLogger } from './types.ts';
import type { Logger } from './types.ts';
import type { CodexAuth } from './credentials/codex.ts';
import { upstream } from './upstream.ts';

export const CODEX_RESPONSES_URL = 'https://chatgpt.com/backend-api/codex/responses';

export interface PostProcessor {
  correct(text: string, opts: { language: string; terms: string[]; signal?: AbortSignal }): Promise<string>;
}

export const buildInstructions = (language: string, terms: string[]): string =>
  [
    `Você corrige transcrições de ditado (${language}). O falante mistura português com termos técnicos em inglês.`,
    'Corrija só erros evidentes de reconhecimento: termos técnicos trocados por palavras parecidas em português (ex.: "login" no lugar de "plugin"), pontuação e maiúsculas.',
    'Escreva termos técnicos em inglês na grafia correta. Não traduza, não reescreva o estilo, não adicione nem remova conteúdo.',
    terms.length ? `Dicionário do usuário (grafia preferida): ${terms.join(', ')}. Se uma palavra ou trecho soar parecido com um termo do dicionário e não fizer sentido no contexto, troque pelo termo.` : '',
    'Responda somente com o texto corrigido, sem aspas nem comentários.',
  ].filter(Boolean).join('\n');

/** Rejeita respostas que mudam demais o texto (o modelo "respondeu" em vez de corrigir). */
export const isPlausibleCorrection = (raw: string, corrected: string): boolean => {
  if (!corrected.trim()) return false;
  const ratio = corrected.length / Math.max(1, raw.length);
  return ratio > 0.6 && ratio < 1.6;
};

/** Correção curta via modelo pequeno do Codex, usando o mesmo login ChatGPT. */
export class CodexPostProcessor implements PostProcessor {
  readonly #auth: CodexAuth;
  readonly #model: string;
  readonly #log: Logger;
  readonly #timeoutMs: number;

  constructor(auth: CodexAuth, opts: { model?: string; timeoutMs?: number; logger?: Logger } = {}) {
    this.#auth = auth;
    this.#model = opts.model ?? 'gpt-6-luna';
    this.#timeoutMs = opts.timeoutMs ?? 10_000;
    this.#log = opts.logger ?? silentLogger;
  }

  async generate(text: string, instructions: string, signal?: AbortSignal, timeoutMs = this.#timeoutMs, model = this.#model): Promise<string> {
    const creds = await this.#auth.get();
    const timeout = AbortSignal.timeout(timeoutMs);
    const res = await fetch(upstream(CODEX_RESPONSES_URL), {
      method: 'POST',
      signal: signal ? AbortSignal.any([signal, timeout]) : timeout,
      headers: {
        Authorization: `Bearer ${creds.accessToken}`,
        'chatgpt-account-id': creds.accountId,
        originator: 'codex_cli_rs',
        'OpenAI-Beta': 'responses=experimental',
        'Content-Type': 'application/json',
        Accept: 'text/event-stream',
      },
      body: JSON.stringify({
        model,
        instructions,
        input: [{ type: 'message', role: 'user', content: [{ type: 'input_text', text }] }],
        stream: true,
        store: false,
        reasoning: { effort: 'low' },
      }),
    });
    if (!res.ok) throw new Error(`Codex HTTP ${res.status}`);
    let out = '';
    let complete = false;
    for (const line of (await res.text()).split('\n')) {
      if (!line.startsWith('data: ')) continue;
      try {
        const ev = JSON.parse(line.slice(6)) as { type?: string; delta?: string };
        if (ev.type === 'response.completed') complete = true;
        if (ev.type === 'response.output_text.delta' && ev.delta) out += ev.delta;
      } catch { /* linha parcial */ }
    }
    if (!complete || !out.trim()) throw new Error('Resposta incompleta do Codex');
    return out.trim();
  }

  async correct(text: string, opts: { language: string; terms: string[]; signal?: AbortSignal }): Promise<string> {
    if (!text.trim()) return text;
    try {
      const out = (await this.generate(text, buildInstructions(opts.language, opts.terms), opts.signal)).replace(/^"(.*)"$/s, '$1');
      if (!isPlausibleCorrection(text, out)) {
        this.#log.warn('pós-processamento implausível; usando texto cru');
        return text;
      }
      return out;
    } catch (e) {
      this.#log.warn('pós-processamento falhou; usando texto cru', { error: (e as Error).message });
      return text;
    }
  }
}
