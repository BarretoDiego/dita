import assert from 'node:assert/strict';
import { spawn, spawnSync, type ChildProcessWithoutNullStreams } from 'node:child_process';
import { once } from 'node:events';
import { mkdir, mkdtemp, readFile, rm, stat, writeFile } from 'node:fs/promises';
import { createServer } from 'node:http';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { test } from 'node:test';
import { fileURLToPath } from 'node:url';

import { WebSocketServer } from 'ws';
import { encodeWav } from '../src/core/audio.ts';
import { pairCode } from '../src/core/pairing.ts';
import { parseWebpInfo } from '../src/core/sticker.ts';

const relay = fileURLToPath(new URL('../', import.meta.url));
const binary = process.env.DITA_RUST_RELAY_BIN;
const master = 'dita-parity-fixture-token'.repeat(2);
const auth = { Authorization: 'Bearer ' + master };
const ffmpeg = process.env.VOICE_FFMPEG_BIN ?? 'ffmpeg';

async function start(command: string, args: string[], env: NodeJS.ProcessEnv) {
  const child = spawn(command, args, { cwd: relay, env });
  const port = await new Promise<number>((resolve, reject) => {
    let output = '';
    const timer = setTimeout(() => fail(new Error('relay não anunciou a porta')), 10_000);
    function fail(error: Error) {
      clearTimeout(timer);
      child.kill();
      reject(error);
    }
    child.once('error', fail);
    child.once('exit', (code) => fail(new Error(`relay terminou (${code}): ${output}`)));
    child.stderr.on('data', (chunk) => { output += chunk; });
    let stdout = '';
    child.stdout.on('data', (chunk) => {
      stdout += chunk;
      const match = stdout.match(/"msg":"voice-relay ouvindo".*"port":(\d+)/);
      if (match) {
        clearTimeout(timer);
        resolve(Number(match[1]));
      }
    });
  });
  return { child, url: `http://127.0.0.1:${port}` };
}

async function stop(child: ChildProcessWithoutNullStreams) {
  if (child.exitCode !== null || child.signalCode !== null) return;
  const exited = once(child, 'exit');
  child.kill();
  const timer = setTimeout(() => child.kill('SIGKILL'), 6000);
  try { await exited; } finally { clearTimeout(timer); }
}

async function request(base: string, path: string, init?: RequestInit) {
  const res = await fetch(base + path, { signal: AbortSignal.timeout(10_000), ...init });
  return { status: res.status, body: await res.json(), version: res.headers.get('x-pair-v'),
    clipProtocol: res.headers.get('dita-clip-protocol') };
}

const payload = (body: object, method = 'POST', headers: HeadersInit = auth): RequestInit => ({
  method, headers: { ...headers, 'Content-Type': 'application/json' }, body: JSON.stringify(body),
});

test('processos Node e Rust preservam os contratos públicos do relay', { skip: !binary }, async (t) => {
  const root = await mkdtemp(join(tmpdir(), 'dita-parity-'));
  t.after(() => rm(root, { recursive: true, force: true }));
  const calls: { path: string; body: string }[] = [];
  const upstream = createServer(async (req, res) => {
    const chunks: Buffer[] = [];
    for await (const chunk of req) chunks.push(chunk);
    const body = Buffer.concat(chunks).toString();
    const path = req.url?.split('?')[0] ?? '';
    calls.push({ path, body });
    const replies: Record<string, object> = {
      '/backend-api/transcribe': { text: ' login de teste ' },
      '/v1beta/models/gemini-flash-latest:generateContent': {
        candidates: [{ content: { parts: [{ text: 'ignorar', thought: true }, { text: 'login de teste' }] } }],
      },
      '/v1/chat/completions': { choices: [{ finish_reason: 'stop', message: { content: 'Reescrita de teste.' } }] },
      '/v1/models': { data: [{ id: 'fixture/model' }, { id: 'fixture/backup' }] },
      '/api/tags': { models: [{ name: 'fixture/model' }] },
      '/api/show': { capabilities: ['completion'] },
      '/api/chat': { done: true, message: { content: 'Reescrita local.' } },
      '/api/token': { access_token: 'spotify-fixture', expires_in: 3600 },
      '/v1/search': { tracks: { items: [{ id: 'music-id', name: 'Faixa', artists: [{ name: 'Artista' }],
        external_urls: { spotify: 'https://open.spotify.com/track/music-id' }, duration_ms: 120000, album: { images: [] } }] } },
    };
    res.writeHead(path in replies ? 200 : 404, { 'Content-Type': 'application/json' });
    res.end(JSON.stringify(replies[path] ?? {}));
  });
  const ws = new WebSocketServer({ server: upstream });
  ws.on('connection', (socket, req) => {
    calls.push({ path: req.url?.split('?')[0] ?? '', body: '' });
    socket.on('message', (message, binary) => {
      if (!binary && JSON.parse(message.toString()).type === 'CloseStream') {
        socket.send(JSON.stringify({ type: 'TranscriptText', data: 'login de teste' }));
        socket.close(1000);
      }
    });
  });
  upstream.listen(0, '127.0.0.1');
  await once(upstream, 'listening');
  t.after(() => {
    for (const conn of ws.clients) conn.terminate();
    ws.close();
    upstream.closeAllConnections();
    return new Promise<void>((resolve, reject) => upstream.close((error) => error ? reject(error) : resolve()));
  });
  const address = upstream.address();
  assert.ok(address && typeof address !== 'string');
  const origin = `http://127.0.0.1:${address.port}`;
  const codex = join(root, 'codex');
  const claude = join(root, 'claude');
  const bins = join(root, 'bin');
  await Promise.all([mkdir(codex), mkdir(claude), mkdir(bins)]);
  const jwt = Buffer.from(JSON.stringify({ exp: Math.floor(Date.now() / 1000) + 86400 })).toString('base64url');
  await writeFile(join(codex, 'auth.json'), JSON.stringify({ auth_mode: 'chatgpt', tokens: {
    access_token: `fixture.${jwt}.signature`, account_id: 'fixture-id',
  } }));
  await writeFile(join(claude, '.credentials.json'), JSON.stringify({ claudeAiOauth: {
    accessToken: 'claude-fixture', expiresAt: Date.now() + 3600_000,
  } }));
  await writeFile(join(bins, 'claude'), '#!/bin/sh\nprintf "2.1.0 (Claude Code)\\n"\n', { mode: 0o700 });
  await writeFile(join(bins, 'yt-dlp'), '#!/bin/sh\nprintf \'%s\\n\' \'{"id":"test-video","title":"Vídeo","channel":"Canal","duration":42}\'\n', { mode: 0o700 });

  const env = {
    HOME: root, PATH: `${bins}:${process.env.PATH}`, VOICE_RELAY_HOST: '127.0.0.1', VOICE_RELAY_PORT: '0',
    VOICE_RELAY_TOKEN: master, VOICE_RELAY_NAME: 'Dita fixture', VOICE_CODEX_HOME: codex,
    VOICE_CLAUDE_CONFIG_DIR: claude, VOICE_CLAUDE_KEYCHAIN: 'off', DITA_RELAY_TEST_UPSTREAM: origin,
    GEMINI_API_KEY: 'gemini-fixture', VOICE_YTDLP_BIN: join(bins, 'yt-dlp'), VOICE_FFMPEG_BIN: ffmpeg,
    VOICE_SPOTIFY_CLIENT_ID: 'fixture-id', VOICE_SPOTIFY_CLIENT_SECRET: 'fixture-secret',
    DITA_OLLAMA_URL: origin, DITA_OLLAMA_MODEL: 'fixture/model',
    DITA_REWRITE_API_BASE: origin + '/v1', DITA_REWRITE_API_KEY: 'fixture-key', DITA_REWRITE_API_MODEL: 'fixture/model',
  };
  const state = (name: string) => ({ ...env, VOICE_RELAY_DEVICES_FILE: join(root, name + '-devices.json'),
    VOICE_RELAY_PROFILE_FILE: join(root, name + '-profile.json') });
  const node = await start(process.execPath, ['src/server.ts'], state('node'));
  t.after(() => stop(node.child));
  const rust = await start(binary!, [], state('rust'));
  t.after(() => stop(rust.child));
  const candidates = [node, rust];
  const compare = async (path: string, init?: RequestInit, expected?: number) => {
    const [node, rust] = await Promise.all(candidates.map(({ url }) => request(url, path, init)));
    assert.deepEqual(rust, node, path);
    if (expected !== undefined) assert.equal(rust.status, expected, path);
    return rust.body;
  };

  await compare('/healthz', undefined, 200);
  const manifest = await request(rust.url, '/.well-known/suite-service.json');
  assert.equal(manifest.status, 200);
  assert.equal(manifest.body.suite, 'selfstream');
  assert.equal(manifest.body.app, 'dita');
  assert.equal(manifest.body.healthPath, '/healthz');
  assert.deepEqual(manifest.body.pairing, { version: 2, scheme: 'dita://pair', claimPath: '/v1/pair/claim' });
  await compare('/v1/providers', undefined, 401);
  await compare('/v1/providers', { headers: auth }, 200);
  await compare('/v1/pair', { headers: auth }, 200);
  await compare('/inexistente', undefined, 404);
  await compare('/v1/pair/claim', payload({ secret: 'f'.repeat(32), nonce: '0123456789abcdef' }, 'POST', {}), 404);
  await compare('/v1/admin/devices', { headers: { ...auth, 'X-Forwarded-For': '100.64.0.1' } }, 403);
  await compare('/v1/clip', { headers: auth }, 200);
  await compare('/v1/clip', payload({ text: '  ' }), 400);
  await compare('/v1/profile', { headers: auth }, 200);
  const profile = { baseVersion: 0, updatedAt: 1700000000000, profile: { theme: { mode: 'DARK' }, future: { field: true } } };
  await compare('/v1/profile', payload(profile, 'PUT'), 200);
  await compare('/v1/profile', payload(profile, 'PUT'), 409);
  await compare('/v1/profile', payload({ ...profile, baseVersion: 1, profile: { lightAngle: 360 } }, 'PUT'), 400);
  await compare('/v1/rewrite', payload({ text: 'Olá', agent: 'inválido' }), 400);
  await compare('/v1/rewrite/models?agent=api', { headers: auth }, 200);
  await compare('/v1/rewrite/models?agent=ollama', { headers: auth }, 200);
  for (const agent of ['api', 'ollama']) await compare('/v1/rewrite', payload({ text: 'Olá', agent, tone: 'kind' }), 200);
  await compare('/v1/search?source=spotify&q=teste&limit=3', { headers: auth }, 200);
  await compare('/v1/search?source=youtube&q=teste', { headers: auth }, 200);
  await compare('/v1/search?source=ytmusic&q=teste', { headers: auth }, 200);
  await compare('/v1/search?source=inv%C3%A1lido&q=teste', { headers: auth }, 400);
  await compare('/v1/sticker', { method: 'POST', headers: auth, body: 'invalid' }, 415);
  await t.test('figurinhas estática e animada via FFmpeg', async (t) => {
    const encoders = spawnSync(ffmpeg, ['-hide_banner', '-encoders'], { encoding: 'utf8' });
    if (encoders.status !== 0 || !/\blibwebp_anim\b/.test(encoders.stdout) || !/\blibwebp\b/.test(encoders.stdout)) {
      t.skip('FFmpeg sem libwebp/libwebp_anim');
      return;
    }
    for (const fixture of [
      { source: 'testsrc2=size=32x24:rate=1:duration=1', format: 'image2pipe', type: 'image/png', codec: 'png', animated: false },
      { source: 'testsrc=size=32x24:rate=5:duration=1', format: 'gif', type: 'image/gif', codec: 'gif', animated: true },
    ]) {
      const generated = spawnSync(ffmpeg, ['-loglevel', 'error', '-f', 'lavfi', '-i', fixture.source,
        '-threads', '1', '-c:v', fixture.codec, '-f', fixture.format, 'pipe:1']);
      assert.equal(generated.status, 0, generated.stderr.toString());
      const images = await Promise.all(candidates.map(async ({ url }) => {
        const response = await fetch(url + '/v1/sticker', { method: 'POST',
          headers: { ...auth, 'Content-Type': fixture.type }, body: new Uint8Array(generated.stdout),
          signal: AbortSignal.timeout(10_000) });
        const image = Buffer.from(await response.arrayBuffer());
        assert.equal(response.status, 200, image.toString());
        assert.equal(response.headers.get('content-type'), 'image/webp');
        assert.equal(response.headers.get('x-sticker-bytes'), String(image.length));
        assert.equal(response.headers.get('x-sticker-animated'), fixture.animated ? '1' : '0');
        const info = parseWebpInfo(image);
        assert.ok(info);
        assert.deepEqual([info.width, info.height, info.animated], [512, 512, fixture.animated]);
        return image;
      }));
      assert.deepEqual(images[1], images[0], fixture.type);
    }
  });
  await compare('/v1/transcribe?provider=inexistente', { method: 'POST', headers: auth, body: 'invalid' }, 400);

  const wav = encodeWav(Buffer.alloc(6400), 16000);
  for (const provider of ['chatgpt', 'gemini', 'claude']) {
    const results = await Promise.all(candidates.map(async ({ url }) => {
      const res = await request(url, '/v1/transcribe?provider=' + provider, {
        method: 'POST', body: new Uint8Array(wav), headers: {
          ...auth, 'Content-Type': 'audio/wav',
          'X-Voice-Dictionary': Buffer.from('login => plugin').toString('base64'),
        },
      });
      assert.equal(res.status, 200, JSON.stringify(res));
      assert.ok(Number.isFinite(res.body.elapsedMs));
      const { elapsedMs: _, ...stable } = res.body;
      assert.equal(stable.text, 'plugin de teste');
      return stable;
    }));
    assert.deepEqual(results[1], results[0], provider);
  }

  // Compare snapshots and live frames without comparing runtime-local IDs or timestamps.
  for (const { url } of candidates) {
    const controller = new AbortController();
    const timeout = setTimeout(() => controller.abort(), 5000);
    try {
      const events = await fetch(url + '/v1/clip/events', { headers: auth, signal: controller.signal });
      assert.equal(events.status, 200);
      assert.match(events.headers.get('content-type') ?? '', /^text\/event-stream/);
      const change = await request(url, '/v1/clip', payload({ text: 'Área de transferência', from: 'phone' }));
      assert.equal(change.status, 200);
      assert.equal(change.clipProtocol, '2');
      const reader = events.body!.getReader();
      const decoder = new TextDecoder();
      let frames = '';
      while (!frames.includes('event: clip') || !frames.endsWith('\n\n')) {
        const capture = await reader.read();
        assert.ok(!capture.done, 'SSE terminou antes do evento');
        frames += decoder.decode(capture.value, { stream: true });
      }
      const data = frames.split('\n').find((line) => line.startsWith('data: '));
      assert.ok(data);
      const clip = JSON.parse(data.slice(6));
      assert.equal(clip.text, 'Área de transferência');
      assert.equal(clip.id, change.body.id);
      assert.deepEqual((await request(url, '/v1/clip?since=' + change.body.at, { headers: auth })).body, { clips: [] });
      await reader.cancel();
    } finally {
      clearTimeout(timeout);
      controller.abort();
    }
  }

  const nonce = '0123456789abcdef';
  const devices: { id: string; auth: { Authorization: string } }[] = [];
  for (const [index, { url }] of candidates.entries()) {
    const file = state(index ? 'rust' : 'node').VOICE_RELAY_DEVICES_FILE;
    const secret = (await request(url, '/v1/admin/pair/secret', { method: 'POST', headers: auth })).body.secret;
    const claim = await request(url, '/v1/pair/claim', payload({ secret, nonce, device: 'Android fixture' }, 'POST', {}));
    assert.equal(claim.status, 202);
    assert.equal(claim.version, '3');
    assert.equal(claim.body.code, pairCode(secret, nonce));
    const path = '/v1/pair/claim/' + claim.body.requestId;
    const poll = await request(url, path + '?secret=' + secret);
    assert.deepEqual(poll.body, { status: 'pending' });
    const approval = await request(url, `/v1/admin/pair/requests/${claim.body.requestId}/approve`, { method: 'POST', headers: auth });
    assert.equal(approval.status, 200, JSON.stringify(approval));
    const pairHeaders = { 'X-Pair-Secret': secret };
    const token = (await request(url, path, { headers: pairHeaders })).body.token;
    assert.match(token, /^[a-f0-9]{64}$/);
    assert.equal((await request(url, path + '/ack', { method: 'POST', headers: pairHeaders })).status, 200);
    assert.deepEqual((await request(url, path, { headers: pairHeaders })).body, { status: 'approved' });
    const disk = await readFile(file, 'utf8');
    assert.ok(disk.includes('tokenHash'));
    assert.ok(!disk.includes(token));
    assert.equal((await stat(file)).mode & 0o777, 0o600);
    const device = { Authorization: 'Bearer ' + token };
    assert.equal((await request(url, '/v1/providers', { headers: device })).status, 200);
    assert.equal((await request(url, '/v1/admin/devices', { headers: device })).status, 403);
    const list = await request(url, '/v1/admin/devices', { headers: auth });
    devices.push({ id: list.body.devices[0].id, auth: device });
  }
  await Promise.all(candidates.map(({ child }) => stop(child)));
  // Exercise cutover and rollback by reopening the exact files the other implementation created.
  const restartedNode = await start(process.execPath, ['src/server.ts'], state('rust'));
  t.after(() => stop(restartedNode.child));
  const restartedRust = await start(binary!, [], state('node'));
  t.after(() => stop(restartedRust.child));
  const restarted = [restartedRust, restartedNode];
  for (const [index, { url }] of restarted.entries()) {
    const device = devices[index]!;
    assert.equal((await request(url, '/v1/providers', { headers: device.auth })).status, 200);
    assert.deepEqual((await request(url, '/v1/profile', { headers: device.auth })).body, {
      version: 1, updatedAt: profile.updatedAt, profile: profile.profile,
    });
    assert.equal((await request(url, '/v1/admin/devices/' + device.id, { method: 'DELETE', headers: auth })).status, 200);
    assert.equal((await request(url, '/v1/providers', { headers: device.auth })).status, 401);
  }
  for (const path of ['/api/token', '/api/chat', '/v1/chat/completions', '/v1beta/models/gemini-flash-latest:generateContent']) {
    const bodies = calls.filter((call) => call.path === path).map((call) => call.body);
    assert.equal(bodies.length, 2, path);
    assert.deepEqual(path === '/api/token' ? bodies[1] : JSON.parse(bodies[1]!),
      path === '/api/token' ? bodies[0] : JSON.parse(bodies[0]!), path);
  }
  assert.equal(calls.filter((call) => call.path === '/backend-api/transcribe').length, 2);
});
