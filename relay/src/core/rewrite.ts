import { execFile } from 'node:child_process';
import { mkdtemp, rm } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { httpTarget, selectedModel } from './writing-models.ts';
import type { HttpWriter } from './writing-models.ts';
import { RelayError } from './types.ts';

const tones = {
  professional: 'profissional, claro e respeitoso',
  casual: 'informal e natural, como uma conversa',
  direct: 'direto e conciso',
  kind: 'gentil e acolhedor',
};

export const writingAgents = ['ollama', 'codex-acp', 'claude-acp', 'opencode', 'openrouter', 'openai', 'anthropic', 'api', 'codex', 'claude'] as const;
export type WritingAgent = typeof writingAgents[number];
export function isWritingAgent(v: unknown): v is WritingAgent { return writingAgents.some(a => v === a); }
export interface RewriteInput {
  agent: WritingAgent | 'server';
  model?: string;
  tone: keyof typeof tones;
  text: string;
}

export function parseRewrite(body: Record<string, unknown>): RewriteInput {
  const { agent, tone, text } = body;
  if (agent !== 'server' && !isWritingAgent(agent)) throw new RelayError('invalid_agent', 'Agente desconhecido', 400);
  if (typeof tone !== 'string' || !Object.hasOwn(tones, tone)) throw new RelayError('invalid_tone', 'Tom desconhecido', 400);
  if (typeof text !== 'string' || !text.trim() || text.length > 4000) throw new RelayError('invalid_text', 'Escolha um texto de até 4.000 caracteres', 400);
  const model = body.model;
  if (model !== undefined && (typeof model !== 'string' || model.length > 256 || /[\x00-\x1f\x7f]/.test(model))) throw new RelayError('invalid_model', 'Modelo inválido', 400);
  return { agent, tone: tone as keyof typeof tones, text, ...(typeof model === 'string' && model.trim() ? { model: model.trim() } : {}) };
}

export function rewriteInstructions(tone: RewriteInput['tone']): string {
  return `Você edita rascunhos. Reescreva a última mensagem em tom ${tones[tone]}, no mesmo idioma e na voz de quem escreveu. Preserve quem está pedindo ou oferecendo cada coisa. Se o autor faz um pedido, devolva o pedido reescrito. Nunca responda pelo destinatário. Preserve fatos, nomes, termos técnicos e links existentes. Não invente informações, links nem espaços para preencher. Entregue apenas a mensagem pronta para enviar.`;
}

export interface WritingConfig {
  enabled?: boolean;
  defaultAgent?: WritingAgent;
  models?: Partial<Record<WritingAgent, string>>;
  providerKeys?: Partial<Record<WritingAgent, string>>;
  ollamaUrl?: string;
  ollamaModel?: string;
  apiUrl?: string;
  apiModel?: string;
  apiKey?: string;
  apiKeyBase?: string;
}

export async function modelRewrite(agent: HttpWriter, cfg: WritingConfig, text: string, instructions: string, signal: AbortSignal, chosen?: string): Promise<string> {
  const local = agent === 'ollama';
  const anthropic = agent === 'anthropic';
  const { base, headers, key } = httpTarget(agent, cfg);
  if (!local && agent !== 'api' && !key) throw new RelayError('model_key', 'Configure a chave do provedor no Dita Desktop.', 503);
  const model = chosen || selectedModel(agent, cfg);
  if (!model) throw new RelayError('model_config', 'Selecione um modelo de reescrita no Dita Desktop.', 503);
  try {
    const url = base + (local ? '/api/chat' : anthropic ? '/messages' : '/chat/completions');
    const messages = [
      { role: 'system', content: instructions },
      { role: 'user', content: 'vê pra mim se o horário da reunião mudou' },
      { role: 'assistant', content: 'Pode confirmar se o horário da reunião mudou?' },
      { role: 'user', content: text },
    ];
    const res = await fetch(url, {
      method: 'POST', headers, redirect: 'error', signal: AbortSignal.any([signal, AbortSignal.timeout(90_000)]),
      body: JSON.stringify({ model, ...(anthropic ? { system: instructions, messages: messages.slice(1), max_tokens: 2000 } : { messages }), stream: false, ...(local ? { truncate: false, options: { num_ctx: 4096, num_predict: 1500, temperature: 0.15 } } : {}) }),
    });
    if (!res.ok) throw Error();
    const reply = await res.json();
    const content = anthropic ? reply.content?.filter((c: any) => c.type === 'text').map((c: any) => c.text).join('') : local ? reply.message?.content : reply.choices?.[0]?.message?.content;
    const complete = anthropic ? reply.stop_reason === 'end_turn' : local ? reply.done && reply.done_reason !== 'length' : reply.choices?.[0]?.finish_reason === 'stop';
    if (!complete || typeof content !== 'string' || !content.trim() || content.length > 8000) throw Error();
    return content.trim();
  } catch {
    throw new RelayError('model_unavailable', `O provedor ${agent} não concluiu a reescrita. Confira o endereço e o modelo configurados no relay.`, 503);
  }
}

export async function claudeRewrite(text: string, instructions: string, signal: AbortSignal, bin = 'claude', configDir?: string, model = 'haiku'): Promise<string> {
  const cwd = await mkdtemp(join(tmpdir(), 'dita-write-'));
  try {
    const env = { ...process.env };
    delete env.ANTHROPIC_API_KEY;
    delete env.ANTHROPIC_AUTH_TOKEN;
    if (configDir) env.CLAUDE_CONFIG_DIR = configDir;
    // O rascunho entra pelo stdin. Uma única resposta, sem ferramentas ou sessão salva.
    return await new Promise<string>((resolve, reject) => {
      const child = execFile(bin, ['-p', '--model', model, '--output-format', 'json', '--max-turns', '1',
        '--no-session-persistence', '--tools', '', '--strict-mcp-config', '--disable-slash-commands',
        '--setting-sources', '', '--settings', '{"disableAllHooks":true}', '--system-prompt', instructions],
      { cwd, env, signal, timeout: 45_000, maxBuffer: 256 * 1024 }, (error, stdout) => {
        try {
          const answer = JSON.parse(stdout);
          if (!error && answer.is_error === false && typeof answer.result === 'string') {
            resolve(answer.result.trim()); return;
          }
          if (typeof answer.result === 'string' && answer.result.includes("can't use your Claude subscription")) {
            reject(new RelayError('claude_subscription', 'O Claude Code recusou a assinatura. Confira a cobrança da conta Claude ou escolha Codex.', 503));
            return;
          }
        } catch { /* erro genérico sem o texto do usuário */ }
        reject(new Error('O Claude Code não concluiu a reescrita'));
      });
      child.stdin?.on('error', () => { /* saída antecipada do CLI tratada no callback */ });
      child.stdin?.end(text);
    });
  } finally {
    await rm(cwd, { recursive: true, force: true });
  }
}
