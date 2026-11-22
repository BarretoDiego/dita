import { test } from 'node:test';
import assert from 'node:assert/strict';
import { createHttpHandler } from '../src/core/http.ts';
import type { VoiceCore } from '../src/core/index.ts';
import { mkdtemp, rm, writeFile } from 'node:fs/promises';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { SEARCH_CACHE_TTL_MS, Search, YTDLP_MAX_PARALLEL, parseSearchParams, runYtDlp, ytDlpBin } from '../src/core/search.ts';
import { startListeners } from '../src/listen.ts';

const TOKEN = 's'.repeat(64);
const core: VoiceCore = {
  providers: async () => [],
  transcribe: async () => { throw new Error('não usado'); },
  dispose: async () => {},
};

const YT_JSON = JSON.stringify({
  entries: [
    { id: 'dQw4w9WgXcQ', title: 'Música A', channel: 'Canal A', duration: 212.0 },
    { id: 'abcdefghijk', title: 'Vídeo B', uploader: 'Uploader B' },
    { title: 'sem id' },
    { id: 'zzzzzzzzzzz', title: 'Live C', duration: null },
  ],
});
const YTM_JSON = JSON.stringify({
  entries: [
    { id: 'm1m1m1m1m1m', title: 'Faixa', artists: ['Artista 1', 'Artista 2'], channel: 'Canal', duration: 180 },
    { id: 'm2m2m2m2m2m', title: 'Outra', channel: 'Só canal' },
    { title: 'pulada' },
  ],
});

/** yt-dlp falso: guarda os argumentos de cada chamada. */
const fakeRunner = (out: string | (() => Promise<string>)) => {
  const calls: string[][] = [];
  const run = async (args: string[]) => {
    calls.push(args);
    return typeof out === 'string' ? out : out();
  };
  return { calls, run };
};

test('youtube: mapeia o JSON do yt-dlp e a busca vai como um argumento só, sem shell', async () => {
  const r = fakeRunner(YT_JSON);
  const s = new Search({ runYtDlp: r.run, env: {} });
  const q = 'a"b; rm -rf ~ $(x) `y`';
  const res = await s.search('youtube', q, 8);
  assert.deepEqual(r.calls, [['--flat-playlist', '-J', '--no-warnings', `ytsearch8:${q}`]]);
  assert.deepEqual(res, [
    { title: 'Música A', subtitle: 'Canal A', url: 'https://www.youtube.com/watch?v=dQw4w9WgXcQ', thumb: 'https://i.ytimg.com/vi/dQw4w9WgXcQ/mqdefault.jpg', durationS: 212 },
    { title: 'Vídeo B', subtitle: 'Uploader B', url: 'https://www.youtube.com/watch?v=abcdefghijk', thumb: 'https://i.ytimg.com/vi/abcdefghijk/mqdefault.jpg' },
    { title: 'Live C', subtitle: '', url: 'https://www.youtube.com/watch?v=zzzzzzzzzzz', thumb: 'https://i.ytimg.com/vi/zzzzzzzzzzz/mqdefault.jpg' },
  ]);
});

test('ytmusic: URL de busca codificada, --playlist-end, artistas juntos e itens sem id pulados', async () => {
  const r = fakeRunner(YTM_JSON);
  const s = new Search({ runYtDlp: r.run, env: {} });
  const res = await s.search('ytmusic', 'ação & cia', 5);
  assert.deepEqual(r.calls, [['--flat-playlist', '-J', '--no-warnings', '--playlist-end', '5',
    `https://music.youtube.com/search?q=${encodeURIComponent('ação & cia')}#songs`]]);
  assert.deepEqual(res, [
    { title: 'Faixa', subtitle: 'Artista 1, Artista 2', url: 'https://music.youtube.com/watch?v=m1m1m1m1m1m', thumb: 'https://i.ytimg.com/vi/m1m1m1m1m1m/mqdefault.jpg', durationS: 180 },
    { title: 'Outra', subtitle: 'Só canal', url: 'https://music.youtube.com/watch?v=m2m2m2m2m2m', thumb: 'https://i.ytimg.com/vi/m2m2m2m2m2m/mqdefault.jpg' },
  ]);
});

test('cache: a mesma busca (maiúsculas e espaços à parte) não roda de novo; expira em 10 min', async () => {
  let now = 1_000_000;
  const r = fakeRunner(YT_JSON);
  const s = new Search({ runYtDlp: r.run, env: {}, now: () => now });
  await s.search('youtube', 'Lofi', 8);
  await s.search('youtube', '  lofi ', 8);
  assert.equal(r.calls.length, 1);
  await s.search('youtube', 'lofi', 3);
  await s.search('ytmusic', 'lofi', 8);
  assert.equal(r.calls.length, 3, 'outro limite ou outra fonte é outra busca');
  now += SEARCH_CACHE_TTL_MS + 1;
  await s.search('youtube', 'lofi', 8);
  assert.equal(r.calls.length, 4);
});

test('no máximo 3 yt-dlp ao mesmo tempo; o resto espera', async () => {
  let running = 0;
  let peak = 0;
  const r = fakeRunner(async () => {
    running++;
    peak = Math.max(peak, running);
    await new Promise((res) => setTimeout(res, 10));
    running--;
    return YT_JSON;
  });
  const s = new Search({ runYtDlp: r.run, env: {} });
  await Promise.all(Array.from({ length: 8 }, (_, i) => s.search('youtube', `q${i}`, 8)));
  assert.equal(r.calls.length, 8);
  assert.equal(peak, YTDLP_MAX_PARALLEL);
});

test('falha ou tempo esgotado do yt-dlp → 502 search_failed, e o log não leva o texto', async () => {
  const logs: unknown[] = [];
  const s = new Search({
    runYtDlp: async () => { throw new Error('timeout'); },
    env: {},
    logger: { warn: (msg, data) => logs.push({ msg, ...data }) },
  });
  await assert.rejects(s.search('youtube', 'segredo da busca', 8), (e: { code?: string; status?: number }) => e.code === 'search_failed' && e.status === 502);
  assert.equal(logs.length, 1);
  assert.doesNotMatch(JSON.stringify(logs), /segredo/);
  assert.match(JSON.stringify(logs), /"source":"youtube"/);
  // JSON quebrado também é falha
  const bad = new Search({ runYtDlp: async () => 'não é json', env: {} });
  await assert.rejects(bad.search('ytmusic', 'x', 8), { code: 'search_failed' });
});

test('validação: texto vazio, longo demais ou fonte desconhecida → invalid_search; limit ajustado', () => {
  const p = (qs: string) => parseSearchParams(new URLSearchParams(qs));
  for (const qs of ['source=youtube', 'source=youtube&q=%20%20', `source=youtube&q=${'a'.repeat(201)}`, 'source=tiktok&q=oi', 'q=oi']) {
    assert.throws(() => p(qs), { code: 'invalid_search', status: 400 }, qs);
  }
  assert.deepEqual(p('source=spotify&q=%20oi%20'), { source: 'spotify', q: 'oi', limit: 8 });
  assert.equal(p('source=youtube&q=oi&limit=50').limit, 10);
  assert.equal(p('source=youtube&q=oi&limit=0').limit, 1);
  assert.equal(p('source=youtube&q=oi&limit=abc').limit, 8);
  assert.equal(p(`source=youtube&q=${'a'.repeat(200)}`).q.length, 200);
});

test('spotify sem as chaves → 404 spotify_off (sem chamar nada)', async () => {
  let fetched = 0;
  const s = new Search({ env: { VOICE_SPOTIFY_CLIENT_ID: 'id' }, fetch: (async () => { fetched++; return new Response('{}'); }) as typeof fetch });
  await assert.rejects(s.search('spotify', 'oi', 8), { code: 'spotify_off', status: 404 });
  assert.equal(fetched, 0);
});

test('spotify: token Client Credentials guardado até 60 s antes de vencer; mapeia faixas', async () => {
  let now = 5_000_000;
  const calls: { url: string; init?: RequestInit }[] = [];
  const track = (n: number) => ({
    name: `Faixa ${n}`,
    duration_ms: 201_600,
    artists: [{ name: 'A' }, { name: 'B' }],
    external_urls: { spotify: `https://open.spotify.com/track/${n}` },
    album: { images: [{ url: 'big', width: 640 }, { url: 'mid', width: 300 }, { url: 'small', width: 64 }] },
  });
  const fakeFetch = (async (input: string | URL | Request, init?: RequestInit) => {
    const url = String(input);
    calls.push({ url, init });
    if (url.startsWith('https://accounts.spotify.com/api/token')) return Response.json({ access_token: `tok${calls.length}`, expires_in: 3600 });
    return Response.json({ tracks: { items: [track(1), { ...track(2), album: { images: [{ url: 'a', width: 50 }, { url: 'b', width: 40 }] } }] } });
  }) as typeof fetch;
  const s = new Search({ env: { VOICE_SPOTIFY_CLIENT_ID: 'cid', VOICE_SPOTIFY_CLIENT_SECRET: 'csecret' }, fetch: fakeFetch, now: () => now });

  const res = await s.search('spotify', 'pagode 90', 5);
  assert.deepEqual(res, [
    { title: 'Faixa 1', subtitle: 'A, B', url: 'https://open.spotify.com/track/1', thumb: 'small', durationS: 202 },
    { title: 'Faixa 2', subtitle: 'A, B', url: 'https://open.spotify.com/track/2', thumb: 'b', durationS: 202 },
  ]);
  const tokenCall = calls[0]!;
  assert.equal(tokenCall.init?.method, 'POST');
  assert.equal((tokenCall.init?.headers as Record<string, string>).Authorization, `Basic ${Buffer.from('cid:csecret').toString('base64')}`);
  assert.equal(tokenCall.init?.body, 'grant_type=client_credentials');
  assert.ok(tokenCall.init?.signal, 'com tempo máximo');
  const searchUrl = new URL(calls[1]!.url);
  assert.equal(searchUrl.origin + searchUrl.pathname, 'https://api.spotify.com/v1/search');
  assert.deepEqual(Object.fromEntries(searchUrl.searchParams), { type: 'track', market: 'BR', limit: '5', q: 'pagode 90' });
  assert.equal((calls[1]!.init?.headers as Record<string, string>).Authorization, 'Bearer tok1');

  await s.search('spotify', 'outra', 5);
  assert.equal(calls.filter((c) => c.url.includes('accounts.spotify.com')).length, 1, 'token reaproveitado');
  now += 3600_000 - 59_000; // menos de 60 s para vencer
  await s.search('spotify', 'mais uma', 5);
  assert.equal(calls.filter((c) => c.url.includes('accounts.spotify.com')).length, 2, 'token renovado antes de vencer');
  assert.equal((calls.at(-1)!.init?.headers as Record<string, string>).Authorization, `Bearer tok${calls.length - 1}`);
});

test('spotify fora do ar → 502 search_failed', async () => {
  const s = new Search({
    env: { VOICE_SPOTIFY_CLIENT_ID: 'cid', VOICE_SPOTIFY_CLIENT_SECRET: 'cs' },
    fetch: (async () => new Response('erro', { status: 503 })) as typeof fetch,
  });
  await assert.rejects(s.search('spotify', 'oi', 8), { code: 'search_failed', status: 502 });
});

test('HTTP /v1/search: exige token, valida, busca e responde os erros no formato do relay', async (t) => {
  const r = fakeRunner(YT_JSON);
  let fail = false;
  const search = new Search({ runYtDlp: async (args) => { if (fail) throw new Error('x'); return r.run(args); }, env: {} });
  const l = await startListeners(createHttpHandler(core, { token: TOKEN, search }), { host: '127.0.0.1', port: 0 });
  t.after(l.close);
  const base = `http://127.0.0.1:${l.httpPort}/v1/search`;
  const auth = { Authorization: `Bearer ${TOKEN}` };

  assert.equal((await fetch(`${base}?source=youtube&q=oi`)).status, 401);
  assert.equal((await fetch(`${base}?source=youtube&q=oi`, { headers: { Authorization: 'Bearer errado' } })).status, 401);
  assert.equal(r.calls.length, 0);

  const ok = await fetch(`${base}?source=youtube&q=${encodeURIComponent('olá mundo')}&limit=3`, { headers: auth });
  assert.equal(ok.status, 200);
  const body = (await ok.json()) as { results: { url: string }[] };
  assert.equal(body.results[0]!.url, 'https://www.youtube.com/watch?v=dQw4w9WgXcQ');
  assert.deepEqual(r.calls[0], ['--flat-playlist', '-J', '--no-warnings', 'ytsearch3:olá mundo']);

  const bad = await fetch(`${base}?source=youtube&q=`, { headers: auth });
  assert.equal(bad.status, 400);
  assert.equal(((await bad.json()) as { error: string }).error, 'invalid_search');
  assert.equal((await fetch(`${base}?source=bing&q=oi`, { headers: auth })).status, 400);

  const off = await fetch(`${base}?source=spotify&q=oi`, { headers: auth });
  assert.equal(off.status, 404);
  assert.equal(((await off.json()) as { error: string }).error, 'spotify_off');

  fail = true;
  const failed = await fetch(`${base}?source=youtube&q=nova`, { headers: auth });
  assert.equal(failed.status, 502);
  assert.equal(((await failed.json()) as { error: string }).error, 'search_failed');

  assert.equal((await fetch(`${base}?source=youtube&q=oi`, { method: 'POST', headers: auth })).status, 405);
});

test('HTTP sem a busca ligada: a rota não existe', async (t) => {
  const l = await startListeners(createHttpHandler(core, { token: TOKEN }), { host: '127.0.0.1', port: 0 });
  t.after(l.close);
  const res = await fetch(`http://127.0.0.1:${l.httpPort}/v1/search?source=youtube&q=oi`, { headers: { Authorization: `Bearer ${TOKEN}` } });
  assert.equal(res.status, 404);
});

test('runYtDlp de verdade: argumentos chegam intactos, sem shell, e o processo morre no tempo máximo', { skip: process.platform === 'win32' && 'sem sh' }, async (t) => {
  const dir = await mkdtemp(join(tmpdir(), 'ytdlp-'));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const echo = join(dir, 'echo-args');
  await writeFile(echo, '#!/bin/sh\nfor a in "$@"; do printf "%s\\n" "$a"; done\n', { mode: 0o755 });
  const weird = 'ytsearch8:$(touch pwned) ; `id` "x"';
  assert.equal(await runYtDlp(echo, ['-J', weird]), `-J\n${weird}\n`);
  const slow = join(dir, 'slow');
  await writeFile(slow, '#!/bin/sh\nsleep 5\n', { mode: 0o755 });
  const t0 = Date.now();
  await assert.rejects(runYtDlp(slow, [], 200), /interrompido/);
  assert.ok(Date.now() - t0 < 3000);
  await assert.rejects(runYtDlp(join(dir, 'nao-existe'), []), /indisponível/);
  assert.equal(ytDlpBin({ VOICE_YTDLP_BIN: '/opt/yt-dlp' }), '/opt/yt-dlp');
  assert.equal(ytDlpBin({ HOME: dir }), 'yt-dlp', 'sem ~/.local/bin/yt-dlp, usa o do PATH');
});
