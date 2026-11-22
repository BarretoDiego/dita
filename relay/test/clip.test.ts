import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createHttpHandler } from '../src/core/http.ts';
import type { VoiceCore } from '../src/core/index.ts';
import { CLIP_MAX, CLIP_TTL_MS, ClipBox } from '../src/core/clip.ts';
import { startListeners } from '../src/listen.ts';

const TOKEN = 'c'.repeat(64);
const core: VoiceCore = {
  providers: async () => [],
  transcribe: async () => { throw new Error('não usado'); },
  dispose: async () => {},
};

test('ClipBox: expira, limita, não duplica e since nunca perde item', () => {
  let now = 1_000_000;
  const box = new ClipBox({ now: () => now });
  const a = box.put({ text: 'oi', from: 'phone', device: 'S24' });
  const b = box.put({ text: 'link', from: 'computer' });
  assert.ok(b.at > a.at, 'at cresce mesmo no mesmo ms');
  assert.deepEqual(box.list(a.at).map((c) => c.text), ['link']);
  box.put({ text: 'oi', from: 'computer' });
  assert.deepEqual(box.list().map((c) => c.text), ['oi', 'link'], 'repetido sobe sem duplicar');
  for (let i = 0; i < CLIP_MAX + 5; i++) box.put({ text: `t${i}`, from: 'phone' });
  assert.equal(box.list().length, CLIP_MAX);
  now += CLIP_TTL_MS + 1_000;
  assert.equal(box.list().length, 0, 'tudo expira');
  assert.throws(() => box.put({ text: '   ' }), /vazio/);
});

test('HTTP /v1/clip: exige token, grava, lista e transmite por SSE', async (t) => {
  const clips = new ClipBox();
  const l = await startListeners(createHttpHandler(core, { token: TOKEN, clips }), { host: '127.0.0.1', port: 0 });
  t.after(l.close);
  const base = `http://127.0.0.1:${l.httpPort}/v1/clip`;
  const auth = { Authorization: `Bearer ${TOKEN}` };
  assert.equal((await fetch(base)).status, 401);

  const ac = new AbortController();
  const events = await fetch(`${base}/events`, { headers: auth, signal: ac.signal });
  assert.equal(events.status, 200);
  const reader = events.body!.getReader();

  const post = await fetch(base, { method: 'POST', headers: { ...auth, 'Content-Type': 'application/json' }, body: JSON.stringify({ text: 'https://exemplo.com', from: 'computer', device: 'Mac', origin: 'a'.repeat(32) }) });
  assert.equal(post.status, 200);
  const { at } = (await post.json()) as { at: number };

  let got = '';
  while (!got.includes('event: clip')) got += new TextDecoder().decode((await reader.read()).value);
  assert.match(got, /https:\/\/exemplo\.com/);

  const list = (await (await fetch(`${base}?since=${at - 1}`, { headers: auth })).json()) as { clips: { text: string; from: string; device: string }[] };
  assert.deepEqual(list.clips.map((c) => [c.text, c.from, c.device]), [['https://exemplo.com', 'computer', 'Mac']]);
  assert.equal((list.clips[0] as { origin?: string }).origin, 'a'.repeat(32));
  assert.match(got, /"origin":"a{32}"/);
  assert.equal(((await (await fetch(`${base}?since=${at}`, { headers: auth })).json()) as { clips: unknown[] }).clips.length, 0);
  const big = await fetch(base, { method: 'POST', headers: { ...auth, 'Content-Type': 'application/json' }, body: JSON.stringify({ text: 'x'.repeat(70_000) }) });
  assert.equal(big.status, 413);
  // fecha o SSE antes de desligar o servidor (senão o close espera a conexão aberta)
  await reader.cancel().catch(() => {});
  ac.abort();
});

test('servidores vinculados convergem sem eco, reversão ou renovação do prazo', () => {
  let now = 10_000;
  const left = new ClipBox({ now: () => now });
  const right = new ClipBox({ now: () => now });
  const first = left.put({ text: 'um' });
  right.importPeer(first);
  const second = right.put({ text: 'dois' });
  let events = 0;
  left.subscribe(() => events++);
  left.importPeer(second);
  left.importPeer(second);
  left.importPeer(first);
  assert.equal(events, 1);
  assert.equal(left.list()[0]?.id, right.list()[0]?.id);
  now += CLIP_TTL_MS + 3;
  left.importPeer(second);
  assert.deepEqual(left.list(), []);
});
