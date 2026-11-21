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
