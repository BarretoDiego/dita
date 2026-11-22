import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdir, mkdtemp, rm, writeFile } from 'node:fs/promises';
import { execFile } from 'node:child_process';
import { promisify } from 'node:util';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { parseRewrite, modelRewrite } from '../src/core/rewrite.ts';
import { httpTarget, discoverModels, readWritingConfig, selectedModel } from '../src/core/writing-models.ts';
import { CodexAuth } from '../src/core/credentials/codex.ts';

test('escolha do modelo e agente pelo teclado, inclusive clientes anteriores', () => {
  assert.equal(selectedModel('opencode', { ollamaModel:'gemma3:4b' }), 'ollama/gemma3:4b');
  for (const agent of ['server','ollama','opencode','codex-acp','claude-acp','openrouter','openai','anthropic','claude','codex','api']) {
    assert.equal(parseRewrite({ agent, tone: 'kind', text: 'oi', model: 'modelo-1' }).model, 'modelo-1');
    assert.equal(parseRewrite({ agent, tone: 'kind', text: 'oi' }).model, undefined);
  }
  assert.throws(() => parseRewrite({ agent: 'opencode', tone: 'kind', text: 'oi', model: {} }));
});

test('arquivo compartilhado reaplica preferências sem trocar chaves nem reenviar credencial a outra URL', async () => {
  const dir = await mkdtemp(join(tmpdir(), 'dita-writing-test-'));
  try {
    const file = join(dir, 'writing.json');
    const privateCfg = { apiUrl: 'https://original.test/v1', apiKeyBase: 'https://original.test/v1', apiKey: 'apenas-teste' };
    await writeFile(file, JSON.stringify({ defaultAgent: 'claude-acp', models: { 'claude-acp': 'sonnet' }, apiBase: 'https://outro.test', apiKey:'injetada' }));
    const cfg = await readWritingConfig(privateCfg, file);
    assert.equal(cfg.defaultAgent, 'claude-acp');
    assert.equal(cfg.apiKey, privateCfg.apiKey);
    assert.equal(httpTarget('api', cfg).headers.Authorization, undefined);
    await writeFile(file, JSON.stringify({ enabled: false }));
    assert.equal((await readWritingConfig(privateCfg, file)).enabled, false);
    await writeFile(file, '{');
    await assert.rejects(readWritingConfig(privateCfg, file), /writing.json/);
  } finally { await rm(dir, { recursive: true, force: true }); }
});

test('catálogos dos provedores e contratos distintos de conclusão com o modelo escolhido', async t => {
  for (const agent of ['ollama','openai','openrouter','anthropic','api'] as const) {
    await t.test(agent, async t => {
      const cfg = { apiUrl: 'https://privado.test/v1', apiKey: 'chave-teste', providerKeys: { openai:'oa',anthropic:'an', openrouter:'or' } };
      const calls: { url: string; headers: Record<string,string>; body: any }[] = [];
      t.mock.method(globalThis, 'fetch', async (url: string | URL, init: RequestInit) => {
        calls.push({ url: String(url), headers: init.headers as Record<string,string>, body: init.body && JSON.parse(String(init.body)) });
        if (!init.body) return Response.json(agent === 'ollama' ? { models: [{ name: 'm1' }, { name: 'embed' }, { name: 'antigo' }] }
          : { data: [{ id: 'm1', name: 'M1' }, { id: 'voz', architecture: { output_modalities: ['audio'] } }] });
        if (String(url).endsWith('/api/show')) {
          const model = JSON.parse(String(init.body)).model;
          return Response.json(model === 'antigo' ? {} : { capabilities: [model === 'embed' ? 'embedding' : 'completion'] });
        }
        return Response.json(agent === 'ollama' ? { done: true, message:{content:'Oi'} } : agent === 'anthropic' ?
          { stop_reason:'end_turn', content:[{type:'text',text:'Oi'}] } : { choices:[{finish_reason:'stop',message:{content:'Oi'}}] });
      });
      const signal = AbortSignal.timeout(3000);
      const list = await discoverModels(agent,cfg,new CodexAuth(),undefined,signal);
      assert.deepEqual(list.models.map(m => m.id), agent === 'ollama' ? ['m1', 'antigo'] : ['m1']);
      assert.equal(await modelRewrite(agent,cfg,'rascunho','instrução',signal,'m1'), 'Oi');
      const post = calls.at(-1)!;
      assert.equal(post.body.model, 'm1');
      assert.equal(post.body.messages.at(-1).content, 'rascunho');
      if (agent === 'anthropic') {
        assert.ok(post.url.endsWith('/v1/messages'));
        assert.equal(post.headers['x-api-key'], 'an');
        assert.equal(post.body.system,'instrução');
      } else assert.equal(post.body.messages[0].role, 'system');
      if (agent === 'openrouter') assert.ok(post.url.startsWith('https://openrouter.ai/api/v1/'));
    });
  }
});

test('sessão ACP aplica o modelo, mantém o rascunho como dado e recusa ferramentas', { skip: process.platform === 'win32' }, async () => {
  const home = await mkdtemp(join(tmpdir(), 'dita-acp-test-'));
  const bin = join(home, '.local/share/dita-acp/node_modules/.bin');
  try {
    await mkdir(bin, { recursive: true });
    const adapter = `#!${process.execPath}
const fs = require('node:fs'), lines = require('node:readline').createInterface({input:process.stdin});
const assert = require('node:assert/strict');
let model, promptId;
const send = data => console.log(JSON.stringify({jsonrpc:'2.0',...data}));
lines.on('line', line => {
  const msg = JSON.parse(line), p = msg.params;
  const ok = result => send({ id: msg.id, result });
  switch (msg.method) {
    case 'initialize':
      assert.deepEqual(p.clientCapabilities, {}); return ok({protocolVersion:1});
    case 'session/new': {
      assert.deepEqual(p.mcpServers, []);
      const path = require('node:path');
      const opencodeConfig = path.join(process.env.XDG_CONFIG_HOME, 'opencode', 'AGENTS.md');
      assert.ok(!fs.existsSync(opencodeConfig), 'OpenCode herdou as regras globais de desenvolvimento');
      assert.ok(!fs.existsSync(path.join(process.env.HOME, '.agents', 'skills', 'regra')));
      assert.equal(process.env.OPENCODE_CONFIG, undefined);
      assert.equal(process.env.OPENCODE_CONFIG_DIR, undefined);
      assert.equal(process.env.OPENCODE_TEST_HOME, undefined);
      assert.equal(process.env.OPENCODE_DISABLE_CLAUDE_CODE, '1');
      assert.equal(process.env.OPENCODE_CONFIG_PROJECT_DISABLE, '1');
      assert.equal(process.env.XDG_DATA_HOME, path.join(process.env.TEST_ORIGINAL_HOME, '.local/share'));
      const policy = JSON.parse(fs.readFileSync('opencode.json'));
      assert.ok(policy.policies.some(rule => rule.action === 'tool.use' && rule.effect === 'deny'));
      assert.ok(!JSON.stringify(policy).includes('teste-sintético'));
      return ok({sessionId:'session',configOptions:[{id:'model',category:'model',currentValue:'fixture/1',
        options:[{name:'Fixture',options:[{value:'fixture/1',name:'Um'},{value:'fixture/2',name:'Dois'}]}]}]});
    }
    case 'session/set_config_option':
      model = p.value; return ok({});
    case 'session/prompt':
      assert.equal(model, 'fixture/2'); assert.ok(p.prompt[0].text.includes('teste-sintético'));
      promptId = msg.id; return send({id:'req',method:'session/request_permission',params:{sessionId:'session'}});
    default:
      assert.equal(msg.id, 'req'); assert.equal(msg.result.outcome.outcome, 'cancelled');
      const update = data => send({method:'session/update',params:{sessionId:'session', update:data}});
      if (process.env.TEST_TOOL_CALL) return update({sessionUpdate:'tool_call'});
      update({sessionUpdate:'agent_message_chunk',content:{type:'text',text:'Teste concluído.'}});
      send({id:promptId,result:{stopReason:'end_turn'}});
  }
});`;
    await writeFile(join(bin, 'opencode'), adapter, { mode: 0o700 });
    const mod = new URL('../src/core/index.ts', import.meta.url).href;
    const run = `import {createVoiceCore} from ${JSON.stringify(mod)};const core=createVoiceCore({});
      const result=await core.rewrite({agent:'opencode',model:'fixture/2',tone:'kind',text:'teste-sintético'}, AbortSignal.timeout(4000));
      console.log(result);`;
    const configHome = join(home, '.config');
    const rulesDir = join(configHome, 'opencode');
    await mkdir(rulesDir, { recursive: true });
    await writeFile(join(rulesDir, 'AGENTS.md'), 'Comece a resposta com um marcador sintético.');
    await mkdir(join(home, '.agents/skills/regra'), { recursive: true });
    const exec = (testToolCall: string) => promisify(execFile)(process.execPath, ['--input-type=module', '-e', run], {
      env: { ...process.env, HOME: home, TEST_ORIGINAL_HOME: home, XDG_CONFIG_HOME: configHome,
        XDG_DATA_HOME: join(home, '.local/share'), OPENCODE_CONFIG: join(rulesDir, 'opencode.json'),
        OPENCODE_CONFIG_DIR: rulesDir, OPENCODE_TEST_HOME: home, TEST_TOOL_CALL: testToolCall }, timeout: 7000 });
    assert.equal((await exec('')).stdout.trim(), 'Teste concluído.');
    await assert.rejects(exec('1'), /pediu uma ferramenta/);
  } finally { await rm(home, { recursive: true, force: true }); }
});
