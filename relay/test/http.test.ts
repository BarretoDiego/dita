import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createServer } from 'node:http';
import type { AddressInfo } from 'node:net';
import { createHttpHandler, tokenMatches } from '../src/core/http.ts';
import type { VoiceCore } from '../src/core/index.ts';
import { RelayError } from '../src/core/types.ts';

const TOKEN = 'x'.repeat(32);

const startServer = async (core: VoiceCore) => {
  const h = createHttpHandler(core, { token: TOKEN, maxAudioBytes: 1000 });
  const server = createServer(async (req, res) => { if (!(await h(req, res))) { res.writeHead(404); res.end(); } });
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r));
  const base = `http://127.0.0.1:${(server.address() as AddressInfo).port}`;
  return { base, close: () => new Promise<void>((r) => server.close(() => r())) };
};

test('tokenMatches', () => {
  assert.ok(tokenMatches(TOKEN, `Bearer ${TOKEN}`));
  assert.ok(!tokenMatches(TOKEN, 'Bearer errado'));
  assert.ok(!tokenMatches(TOKEN, undefined));
  assert.ok(!tokenMatches('', 'Bearer '));
});

test('rotas, auth, parâmetros e erros', async (t) => {
  let seen: Parameters<VoiceCore['transcribe']>[0] | undefined;
  const core: VoiceCore = {
    providers: async () => [{ id: 'chatgpt', label: 'x', ok: true }],
    transcribe: async (input) => {
      seen = input;
      if (input.provider === 'gemini') throw new RelayError('gemini_not_configured', 'sem chave', 503);
      return { text: 'oi', raw: 'oi', provider: input.provider, language: 'pt-BR', postprocessed: false, audioMs: 1, elapsedMs: 1 };
    },
    dispose: async () => {},
  };
  const s = await startServer(core);
  t.after(s.close);
  const auth = { Authorization: `Bearer ${TOKEN}` };

  assert.equal((await fetch(`${s.base}/healthz`)).status, 200);
  assert.equal((await fetch(`${s.base}/v1/providers`)).status, 401);
  assert.equal((await fetch(`${s.base}/v1/providers`, { headers: { Authorization: 'Bearer nope' } })).status, 401);
  const p = await fetch(`${s.base}/v1/providers`, { headers: auth });
  assert.equal(p.status, 200);
  assert.equal(((await p.json()) as { providers: unknown[] }).providers.length, 1);

  const dict = Buffer.from('login => plugin\nnightly', 'utf8').toString('base64');
  const r = await fetch(`${s.base}/v1/transcribe?provider=claude&language=pt-BR&postprocess=1`, {
    method: 'POST', headers: { ...auth, 'Content-Type': 'audio/wav', 'X-Voice-Dictionary': dict }, body: new Uint8Array(Buffer.from('abc')),
  });
  assert.equal(r.status, 200);
  assert.equal(seen!.provider, 'claude');
  assert.equal(seen!.postprocess, true);
  assert.deepEqual(seen!.dictionary, ['login => plugin', 'nightly']);
  assert.equal(seen!.audio.toString(), 'abc');

  const bad = await fetch(`${s.base}/v1/transcribe?provider=siri`, { method: 'POST', headers: auth, body: 'x' });
  assert.equal(bad.status, 400);
  const big = await fetch(`${s.base}/v1/transcribe`, { method: 'POST', headers: auth, body: new Uint8Array(5000) });
  assert.equal(big.status, 413);
  const g = await fetch(`${s.base}/v1/transcribe?provider=gemini`, { method: 'POST', headers: auth, body: 'x' });
  assert.equal(g.status, 503);
  assert.equal(((await g.json()) as { error: string }).error, 'gemini_not_configured');
  assert.equal((await fetch(`${s.base}/outro`)).status, 404);
});

test('reescrita exige autenticação, valida agente, tom e tamanho antes de chamar o agente', async (t) => {
  const seen: string[] = [];
  const s = await startServer({
    providers: async () => [], dispose: async () => {}, transcribe: async () => { throw Error(); },
    rewrite: async ({ text, agent, tone }) => { seen.push(agent, tone, text); return 'Podemos conversar amanhã?'; },
  });
  t.after(s.close);
  const payload = { text: 'falamos amanhã?', agent: 'codex', tone: 'professional' };
  const post = (body: object, auth = true) => fetch(s.base + '/v1/rewrite', {
    method: 'POST', headers: auth ? { Authorization: 'Bearer ' + TOKEN } : {}, body: JSON.stringify(body),
  });
  assert.equal((await post(payload, false)).status, 401);
  for (const invalid of [{ tone: 'unknown' }, { agent: 'invalid' }, { text: '  ' }, { text: 'a'.repeat(4001) }]) {
    assert.equal((await post({ ...payload, ...invalid })).status, 400);
  }
  const res = await post(payload);
  assert.equal(res.status, 200);
  assert.deepEqual(await res.json(), { text: 'Podemos conversar amanhã?' });
  assert.deepEqual(seen, ['codex', 'professional', 'falamos amanhã?']);
});

test('Ollama e API compatível usam somente o destino escolhido pelo administrador', async (t) => {
  const { createVoiceCore } = await import('../src/core/index.ts');
  const calls: { url: string; key?: string; model: string }[] = [];
  const upstream = createServer(async (req, res) => {
    let data = '';
    for await (const chunk of req) data += chunk;
    const request = JSON.parse(data);
    calls.push({ url: req.url!, key: req.headers.authorization, model: request.model });
    res.setHeader('Content-Type', 'application/json');
    res.end(JSON.stringify(req.url === '/api/chat' ? { done: true, message: { content: 'Olá!' } }
      : { choices: [{ finish_reason: 'stop', message: { content: 'Bom dia!' } }] }));
  });
  await new Promise<void>((r) => upstream.listen(0, '127.0.0.1', r));
  t.after(() => new Promise<void>((r) => upstream.close(() => r())));
  const url = 'http://127.0.0.1:' + (upstream.address() as AddressInfo).port;
  const core = createVoiceCore({ writing: { ollamaUrl: url, ollamaModel: 'gemma3:4b', apiUrl: url + '/v1', apiModel: 'test', apiKey: 'test-key' } });
  const signal = new AbortController().signal;
  const draft = { text: 'oi', tone: 'kind' } as const;
  assert.equal(await core.rewrite!({ ...draft, agent: 'ollama' }, signal), 'Olá!');
  assert.equal(await core.rewrite!({ ...draft, agent: 'api' }, signal), 'Bom dia!');
  await assert.rejects(createVoiceCore({ writing: { enabled: false } }).rewrite!({ ...draft, agent: 'ollama' }, signal), /desligada/);
  assert.deepEqual(calls, [{ url: '/api/chat', key: undefined, model: 'gemma3:4b' }, { url: '/v1/chat/completions', key: 'Bearer test-key', model: 'test' }]);
});
