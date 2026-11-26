import { readFile } from 'node:fs/promises';
import { join } from 'node:path';
import type { CodexAuth } from './credentials/codex.ts';
import { acpSession } from './writing-acp.ts';
import type { ModelItem, ModelList } from './writing-acp.ts';
import { isWritingAgent } from './rewrite.ts';
import type { WritingAgent, WritingConfig } from './rewrite.ts';
import { RelayError } from './types.ts';
import { upstream } from './upstream.ts';

export type HttpWriter = 'ollama' | 'api' | 'openai' | 'anthropic' | 'openrouter';
export function isHttpWriter(a: WritingAgent): a is HttpWriter { return ['ollama','api','openai','anthropic','openrouter'].includes(a); }
const bases = { openai: 'https://api.openai.com/v1', anthropic: 'https://api.anthropic.com/v1', openrouter: 'https://openrouter.ai/api/v1' };
export function httpTarget(a: HttpWriter, c: WritingConfig) {
  const base = (a === 'ollama' ? c.ollamaUrl || 'http://127.0.0.1:11434' : a === 'api' ? c.apiUrl : upstream(bases[a]))?.replace(/\/+$/, '');
  if (!base) throw new RelayError('model_config', 'Configure a URL do provedor no Dita Desktop.', 503);
  const u = new URL(base);
  if (!['https:', 'http:'].includes(u.protocol) || u.username || u.password || u.search || u.hash) throw new RelayError('model_config', 'Endereço do provedor inválido.', 503);
  const key = a === 'api' ? (base === c.apiKeyBase?.replace(/\/+$/, '') || c.apiKeyBase === undefined ? c.apiKey : undefined) : c.providerKeys?.[a];
  const headers: Record<string, string> = { 'Content-Type': 'application/json' };
  if (a === 'anthropic') {
    headers['anthropic-version'] = '2023-06-01';
    if (key) headers['x-api-key'] = key;
  } else if (key && a !== 'ollama') headers.Authorization = 'Bearer ' + key;
  return { base, key, headers };
}

export function selectedModel(agent: WritingAgent, cfg: WritingConfig, codexModel?: string): string {
  if (agent === 'ollama') return cfg.ollamaModel || 'gemma3:4b';
  if (agent === 'api') return cfg.apiModel || '';
  if (agent === 'opencode') return cfg.models?.opencode || 'ollama/' + (cfg.ollamaModel || 'gemma3:4b');
  return cfg.models?.[agent] || ({ openrouter: 'openrouter/auto', claude: 'haiku', codex: codexModel || 'gpt-6-luna' } as Record<string,string>)[agent] || '';
}

function supportsText(row: any): boolean {
  const inputs = row.architecture?.input_modalities ?? row.input_modalities ?? row.modalities?.input;
  const outputs = row.architecture?.output_modalities ?? row.output_modalities ?? row.modalities?.output;
  return [inputs, outputs].every(modes => !Array.isArray(modes) || modes.includes('text'));
}

async function ollamaWriters(base: string, rows: ModelItem[], signal: AbortSignal): Promise<ModelItem[]> {
  // Ollama mais antigo não informa capabilities; preserve esses modelos no seletor.
  const usable = rows.map(() => true);
  const deadline = AbortSignal.any([signal, AbortSignal.timeout(5000)]);
  let next = 0;
  async function worker() {
    while (next < rows.length && !deadline.aborted) {
      const i = next++;
      try {
        const r = await fetch(base + '/api/show', { method: 'POST', headers: { 'Content-Type': 'application/json' },
          body: JSON.stringify({ model: rows[i]!.id }), redirect: 'error', signal: deadline });
        if (!r.ok) continue;
        const { capabilities } = await r.json();
        if (Array.isArray(capabilities)) usable[i] = capabilities.includes('completion');
      } catch { /* capacidade desconhecida */ }
    }
  }
  await Promise.all(Array.from({ length: Math.min(4, rows.length) }, worker));
  signal.throwIfAborted();
  return rows.filter((_, i) => usable[i]);
}

export async function discoverModels(agent: WritingAgent, cfg: WritingConfig, codex: CodexAuth, claudeDir: string | undefined,
  signal: AbortSignal, codexModel?: string): Promise<ModelList> {
  const selected = selectedModel(agent, cfg, codexModel);
  if (agent === 'codex-acp' || agent === 'claude-acp' || agent === 'opencode') {
    const { catalog } = await acpSession(agent, codex, claudeDir, signal, undefined, cfg);
    return { ...catalog, selected: selected || catalog.selected };
  }
  if (agent === 'claude') return { selected, models: ['haiku','sonnet','opus'].map(id => ({ id, name: id })), detail: 'Aliases do Claude Code' };
  if (agent === 'codex') {
    let models: ModelItem[] = [];
    try {
      const data = JSON.parse(await readFile(join(codex.codexHome, 'models_cache.json'), 'utf8'));
      models = data.models.filter((m: any) => m.visibility !== 'hide' && typeof m.slug === 'string').map((m: any) => ({ id: m.slug, name: m.display_name || m.slug }));
    } catch { /* diretório ainda sem catálogo */ }
    return { selected, models: models.length ? models : [{ id: selected, name: selected }], detail: models.length ? 'Catálogo do Codex instalado' : 'Modelo configurado no relay' };
  }
  const { base, headers, key } = httpTarget(agent, cfg);
  if ((agent === 'openai' || agent === 'anthropic') && !key) throw new RelayError('model_key', 'Adicione a chave do provedor no Dita Desktop.', 503);
  let models: ModelItem[] = [];
  try {
    const r = await fetch(base + (agent === 'ollama' ? '/api/tags' : '/models'), { headers, redirect: 'error', signal: AbortSignal.any([signal, AbortSignal.timeout(8000)]) });
    if (!r.ok) throw Error();
    const data = await r.json();
    const rows = agent === 'ollama' ? data.models : data.data;
    models = rows.filter(supportsText).map((m: any) => ({ id: agent === 'ollama' ? m.name : m.id, name: m.display_name || m.name || m.id }))
      .filter((m: ModelItem) => typeof m.id === 'string' && m.id.length > 0 && m.id.length <= 256 && typeof m.name === 'string').slice(0, 4000);
    if (agent === 'ollama') models = await ollamaWriters(base, models, signal);
  } catch { throw new RelayError('models_unavailable', 'O provedor não respondeu com a lista de modelos. Confira o endereço e a credencial.', 503); }
  return { selected, models };
}

// Apenas preferências portáteis. Executáveis e chaves pertencem à instalação local.
export async function readWritingConfig(base: WritingConfig, file?: string): Promise<WritingConfig> {
  if (!file) return base;
  try {
    const f = JSON.parse(await readFile(file, 'utf8'));
    if (!f || typeof f !== 'object' || Array.isArray(f)) throw Error();
    const cfg: WritingConfig = { ...base };
    if ('enabled' in f) { if (typeof f.enabled !== 'boolean') throw Error(); cfg.enabled = f.enabled; }
    if ('defaultAgent' in f) { if (!isWritingAgent(f.defaultAgent)) throw Error(); cfg.defaultAgent = f.defaultAgent; }
    for (const [from,to] of [['ollamaUrl','ollamaUrl'],['ollamaModel','ollamaModel'],['apiBase','apiUrl'],['apiModel','apiModel']] as const) {
      if (from in f) { if (typeof f[from] !== 'string') throw Error(); cfg[to] = f[from]; }
    }
    if (f.models) {
      cfg.models = {};
      for (const [a, model] of Object.entries(f.models)) {
        if (!isWritingAgent(a) || typeof model !== 'string' || model.length > 256) throw Error();
        cfg.models[a] = model;
      }
    }
    return cfg;
  } catch { throw new RelayError('writing_file', 'Confira o formato de writing.json neste servidor.', 503); }
}
