import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { createHttpHandler } from '../src/core/http.ts';
import type { VoiceCore } from '../src/core/index.ts';
import { ClaudeAuth } from '../src/core/credentials/claude.ts';
import { startListeners } from '../src/listen.ts';

const TOKEN = 'p'.repeat(64);

const core: VoiceCore = {
  providers: async () => [
    { id: 'chatgpt', label: 'GPT', ok: true },
    { id: 'claude', label: 'Claude', ok: false, detail: 'sem login' },
  ],
  transcribe: async () => { throw new Error('não usado'); },
  dispose: async () => {},
};

test('GET /v1/pair devolve nome, versão e providers (com Bearer)', async (t) => {
  const handler = createHttpHandler(core, { token: TOKEN, pair: { name: 'Mac do Diego', version: '9.9.9' } });
  const l = await startListeners(handler, { host: '127.0.0.1', port: 0 });
  t.after(l.close);
  const base = `http://127.0.0.1:${l.httpPort}`;

  assert.equal((await fetch(`${base}/v1/pair`)).status, 401);
  assert.equal((await fetch(`${base}/v1/pair`, { headers: { Authorization: 'Bearer outro' } })).status, 401);
  const r = await fetch(`${base}/v1/pair`, { headers: { Authorization: `Bearer ${TOKEN}` } });
  assert.equal(r.status, 200);
  assert.equal(r.headers.get('cache-control'), 'no-store');
  const body = (await r.json()) as { name: string; version: string; providers: { id: string; ok: boolean }[] };
  assert.equal(body.name, 'Mac do Diego');
  assert.equal(body.version, '9.9.9');
  assert.deepEqual(body.providers.map((p) => [p.id, p.ok]), [['chatgpt', true], ['claude', false]]);
  // mesmo formato de /v1/providers
  const p = (await (await fetch(`${base}/v1/providers`, { headers: { Authorization: `Bearer ${TOKEN}` } })).json()) as { providers: unknown };
  assert.deepEqual(p.providers, body.providers);
  assert.equal((await fetch(`${base}/v1/pair`, { method: 'POST', headers: { Authorization: `Bearer ${TOKEN}` } })).status, 405);
  assert.equal((await fetch(`${base}/nada`)).status, 404);
});

test('ClaudeAuth: lê o Keychain do macOS quando não há arquivo', async (t) => {
  const dir = await mkdtemp(join(tmpdir(), 'relay-claude-'));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const fromKeychain = JSON.stringify({ claudeAiOauth: { accessToken: 'kc-token', expiresAt: Date.now() + 3600_000 } });
  let calls = 0;
  const auth = new ClaudeAuth({ configDir: dir, keychain: true, readKeychain: async () => { calls++; return fromKeychain; } });
  assert.equal((await auth.read()).accessToken, 'kc-token');
  assert.equal(calls, 1);

  await writeFile(join(dir, '.credentials.json'), JSON.stringify({ claudeAiOauth: { accessToken: 'file-token', expiresAt: 1 } }));
  assert.equal((await auth.read()).accessToken, 'file-token');
  assert.equal(calls, 1, 'com arquivo, o Keychain não é consultado');

  const off = new ClaudeAuth({ configDir: join(dir, 'nao-existe'), keychain: false, readKeychain: async () => fromKeychain });
  await assert.rejects(off.read(), /credentials\.json/);
});
