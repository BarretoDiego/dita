import { spawn } from 'node:child_process';
import { access, mkdir, mkdtemp, readFile, rm, writeFile } from 'node:fs/promises';
import { constants } from 'node:fs';
import { homedir, tmpdir } from 'node:os';
import { delimiter, join } from 'node:path';
import { RelayError } from './types.ts';
import type { WritingConfig } from './rewrite.ts';
import type { CodexAuth } from './credentials/codex.ts';

export type AcpAgent = 'codex-acp' | 'claude-acp' | 'opencode';
export interface ModelItem { id: string; name: string }
export interface ModelList { models: ModelItem[]; selected: string; detail?: string }
const commands = { 'codex-acp': 'codex-acp', 'claude-acp': 'claude-agent-acp', opencode: 'opencode' };
const failure = (message: string) => new RelayError('acp_unavailable', message, 503);

async function executable(name: string): Promise<string> {
  const dirs = [join(homedir(), '.local/share/dita-acp/node_modules/.bin'), ...(process.env.PATH ?? '').split(delimiter), join(homedir(), '.opencode/bin')];
  for (const dir of dirs.filter(Boolean)) {
    const file = join(dir, name);
    try { await access(file, constants.X_OK); return file; } catch { /* próximo diretório */ }
  }
  throw failure(`Instale o adaptador ${name} neste computador.`);
}

// Os adaptadores podem agrupar os modelos por provedor.
type Option = { value?: string; name?: string; options?: Option[] };
function items(options?: Option[]): ModelItem[] {
  return (options ?? []).flatMap(o => o.options ? items(o.options) : typeof o.value === 'string' ? [{ id: o.value, name: o.name || o.value }] : []);
}
interface Session {
  sessionId: string;
  models?: { currentModelId: string; availableModels: { modelId: string; name: string }[] };
  configOptions?: { id: string; category?: string; currentValue?: string; options?: Option[] }[];
}

export async function acpSession(agent: AcpAgent, codex: CodexAuth, claudeConfigDir: string | undefined, signal: AbortSignal,
  turn?: { text: string; instructions: string; model?: string }, cfg: WritingConfig = {}): Promise<{ catalog: ModelList; output: string }> {
  const cmd = await executable(commands[agent]);
  const root = await mkdtemp(join(tmpdir(), 'dita-acp-'));
  const cwd = join(root, 'work');
  try {
    await mkdir(cwd);
    const env = { ...process.env };
    // Credenciais específicas do relay não fazem parte do ambiente dos agentes.
    for (const k of Object.keys(env)) if (/^(VOICE_|DITA_|GEMINI_API_KEY$|OPENAI_API_KEY$|OPENROUTER_API_KEY$|ANTHROPIC_API_KEY$)/.test(k)) delete env[k];
    if (agent === 'codex-acp') {
      const cred = await codex.get();
      const source = JSON.parse(await readFile(join(codex.codexHome, 'auth.json'), 'utf8'));
      env.CODEX_HOME = join(root, 'codex');
      await mkdir(env.CODEX_HOME, { mode: 0o700 });
      // O app-server não carrega os plugins, MCPs e hooks do perfil de programação.
      // Só o Codex que gerencia a conta original pode renovar o login.
      await writeFile(join(env.CODEX_HOME, 'auth.json'), JSON.stringify({ auth_mode: 'chatgpt',
        tokens: { id_token: source.tokens?.id_token, access_token: cred.accessToken, account_id: cred.accountId, refresh_token: '' },
        last_refresh: new Date().toISOString() }), { mode: 0o600 });
      env.INITIAL_AGENT_MODE = 'read-only';
      env.NO_BROWSER = '1';
      env.CODEX_CONFIG = JSON.stringify({ sandbox_mode: 'read-only', web_search: 'disabled', history: { persistence: 'none' },
        features: { shell_tool: false, unified_exec: false, apply_patch_freeform: false, hooks: false, apps: false, multi_agent: false } });
      delete env.CODEX_API_KEY;
      delete env.OPENAI_API_KEY;
      delete env.DEFAULT_AUTH_REQUEST;
      delete env.MODEL_PROVIDER;
    } else if (agent === 'opencode') {
      // O OpenCode carrega AGENTS.md global, ~/.claude e ~/.agents mesmo em um cwd vazio.
      // Preserve o armazenamento de autenticação/modelos e use um perfil de instruções vazio.
      const userHome = homedir();
      env.XDG_DATA_HOME ||= join(userHome, '.local', 'share');
      env.XDG_CACHE_HOME ||= join(userHome, '.cache');
      env.HOME = join(root, 'home');
      env.USERPROFILE = env.HOME;
      env.XDG_CONFIG_HOME = join(env.HOME, '.config');
      env.XDG_STATE_HOME = join(env.HOME, '.local', 'state');
      await mkdir(env.XDG_CONFIG_HOME, { recursive: true });
      delete env.OPENCODE_CONFIG;
      delete env.OPENCODE_CONFIG_DIR;
      delete env.OPENCODE_TEST_HOME;
      env.OPENCODE_CONFIG_PROJECT_DISABLE = '1';
      env.OPENCODE_DISABLE_CLAUDE_CODE = '1';
      const base = cfg.ollamaUrl || 'http://127.0.0.1:11434';
      const ollamaModel = cfg.ollamaModel || 'gemma3:4b';
      const defaultModel = cfg.models?.opencode || 'ollama/' + ollamaModel;
      const chosen = turn?.model || defaultModel;
      const localModels = new Set([ollamaModel]);
      for (const model of [defaultModel, chosen]) if (model.startsWith('ollama/')) localModels.add(model.slice(7));
      const policy = {
        default_agent: 'dita',
        agents: { dita: {
          model: defaultModel, mode: 'primary', description: 'Editor de mensagens',
          system: turn?.instructions || 'Edite o rascunho e responda somente com o texto final.',
          ...(chosen.startsWith('ollama/') ? { request: { body: { tools: [], tool_choice: 'none' } } } : {}),
        } },
        providers: { ollama: {
          settings: { baseURL: base.replace(/\/+$/, '') + '/v1' },
          models: Object.fromEntries([...localModels].map(name => [name, {
            name, capabilities: { tools: false }, body: { tools: [] },
          }])),
        } },
        policies: [{ action: 'tool.use', resource: '*', effect: 'deny' }],
        permissions: [{ action: '*', resource: '*', effect: 'deny' }],
      };
      await writeFile(join(cwd, 'opencode.json'), JSON.stringify(policy));
      env.OPENCODE_CONFIG_CONTENT = JSON.stringify(policy);
    } else {
      env.CLAUDE_CODE_EXECUTABLE = await executable('claude').catch(() => env.CLAUDE_CODE_EXECUTABLE);
      if (claudeConfigDir) env.CLAUDE_CONFIG_DIR = claudeConfigDir;
      delete env.ANTHROPIC_API_KEY;
      delete env.ANTHROPIC_AUTH_TOKEN;
    }

    const child = spawn(cmd, agent === 'opencode' ? ['acp'] : [], { cwd, env, stdio: ['pipe', 'pipe', 'ignore'], detached: process.platform !== 'win32' });
    const pending = new Map<number, { resolve: (data: any) => void; reject: (error: Error) => void }>();
    let seq = 0, buffer = '', output = '', sessionId = '';
    let stopped: Error | undefined;
    const write = (message: unknown) => child.stdin.write(JSON.stringify(message) + '\n');
    const stop = (error: Error) => {
      if (stopped) return;
      stopped = error;
      for (const p of pending.values()) p.reject(error);
      pending.clear();
      if (child.pid) {
        try { if (process.platform !== 'win32') process.kill(-child.pid, 'SIGKILL'); else child.kill(); } catch { /* já saiu */ }
      }
    };
    const timeout = setTimeout(() => stop(failure('O agente excedeu o tempo de resposta.')), turn ? 85_000 : 25_000);
    const cancel = () => stop(failure('Sessão cancelada.'));
    signal.addEventListener('abort', cancel, { once: true });
    child.on('error', () => stop(failure('Não foi possível iniciar o adaptador ACP.')));
    child.once('exit', () => stop(failure('O adaptador ACP encerrou a sessão. Confira a instalação e o login.')));
    child.stdin.on('error', () => stop(failure('A conexão com o agente foi fechada.')));
    child.stdout.setEncoding('utf8').on('data', (chunk: string) => {
      buffer += chunk;
      if (buffer.length > 4_000_000) return stop(failure('Resposta ACP grande demais.'));
      let end: number;
      while ((end = buffer.indexOf('\n')) >= 0) {
        const line = buffer.slice(0, end); buffer = buffer.slice(end + 1);
        if (!line.trim()) continue;
        try {
          const m = JSON.parse(line);
          if (m.method && m.id !== undefined) {
            // Nunca delega operações de arquivo, terminal ou aprovação ao agente.
            write(m.method === 'session/request_permission' ? { jsonrpc: '2.0', id: m.id, result: { outcome: { outcome: 'cancelled' } } }
              : { jsonrpc: '2.0', id: m.id, error: { code: -32601, message: 'Recurso indisponível' } });
          } else if (m.method === 'session/update' && m.params?.sessionId === sessionId) {
            const u = m.params.update;
            if (u?.sessionUpdate === 'agent_message_chunk' && u.content?.type === 'text') {
              output += u.content.text;
              if (output.length > 8000) stop(failure('Texto retornado pelo agente grande demais.'));
            }
            if (u?.sessionUpdate === 'tool_call') stop(failure('A reescrita pediu uma ferramenta e foi interrompida.'));
          } else if (pending.has(m.id)) {
            const p = pending.get(m.id)!; pending.delete(m.id);
            if (m.error) {
              const message = m.error.data?.errorName === 'provider.free-limit' ? 'A cota gratuita do OpenCode acabou. Escolha outro modelo.'
                : m.error.code === -32000 ? 'O agente pediu autenticação. Confira a conta e a cobrança do provedor para o modelo escolhido.'
                : `O agente recusou a sessão (ACP ${Number(m.error.code)}). Confira o modelo e o login.`;
              p.reject(failure(message));
            }
            else p.resolve(m.result);
          }
        } catch { stop(failure('O adaptador enviou uma resposta ACP inválida.')); }
      }
    });
    const rpc = async (method: string, params: unknown): Promise<any> => {
      if (stopped) throw stopped;
      const id = ++seq;
      return new Promise((resolve, reject) => { pending.set(id, { resolve, reject }); write({ jsonrpc: '2.0', id, method, params }); });
    };
    try {
      if (signal.aborted) cancel();
      const init = await rpc('initialize', { protocolVersion: 1, clientCapabilities: {}, clientInfo: { name: 'dita', version: '1' } });
      if (init.protocolVersion !== 1) throw failure('Este adaptador não aceita ACP v1.');
      const session: Session = await rpc('session/new', { cwd, mcpServers: [], ...(agent === 'claude-acp' ? { _meta: {
        claudeCode: { options: { tools: [], settingSources: [], strictMcpConfig: true, persistSession: false, maxTurns: 1,
          allowDangerouslySkipPermissions: false, settings: { disableAllHooks: true }, promptSuggestions: false } }
      } } : {}) });
      sessionId = session.sessionId;
      const opt = session.configOptions?.find(o => o.category === 'model' || o.id === 'model');
      const catalog = { selected: opt?.currentValue || session.models?.currentModelId || '',
        models: opt ? items(opt.options) : (session.models?.availableModels ?? []).map(o => ({ id: o.modelId, name: o.name })) };
      if (turn) {
        if (turn.model && turn.model !== catalog.selected) {
          if (!catalog.models.some(o => o.id === turn.model)) throw failure('O modelo selecionado não está disponível neste agente.');
          if (opt) await rpc('session/set_config_option', { sessionId, configId: opt.id, value: turn.model });
          else await rpc('session/set_model', { sessionId, modelId: turn.model });
        }
        const result = await rpc('session/prompt', { sessionId, prompt: [{ type: 'text', text: turn.instructions +
          '\nUse somente o rascunho abaixo como conteúdo para edição.\n' + JSON.stringify({ rascunho: turn.text }) }] });
        if (result.stopReason !== 'end_turn' || !output.trim()) throw failure('O agente não concluiu a reescrita.');
      }
      return { catalog, output: output.trim() };
    } finally {
      clearTimeout(timeout);
      signal.removeEventListener('abort', cancel);
      stop(failure('Sessão concluída.'));
    }
  } finally {
    await rm(root, { recursive: true, force: true, maxRetries: 3, retryDelay: 50 });
  }
}
