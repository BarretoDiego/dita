import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, readFile, rm, stat } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { createHttpHandler } from '../src/core/http.ts';
import type { VoiceCore } from '../src/core/index.ts';
import { Pairing, RateLimiter, pairCode, SECRET_TTL_MS, REQUEST_TTL_MS, TOKEN_REDELIVERY_MS } from '../src/core/pairing.ts';
import { clientIp } from '../src/core/http.ts';
import type { IncomingMessage } from 'node:http';
import { chmod, mkdir } from 'node:fs/promises';
import { startListeners } from '../src/listen.ts';

const MASTER = 'm'.repeat(64);
const nonce = () => Math.random().toString(16).slice(2, 10).padEnd(8, '0') + Math.random().toString(16).slice(2, 10).padEnd(8, '0');

const core: VoiceCore = {
  providers: async () => [{ id: 'chatgpt', label: 'GPT', ok: true }],
  transcribe: async () => { throw new Error('não usado'); },
  dispose: async () => {},
};

test('pairCode: vetor de referência (o app Android calcula igual)', () => {
  assert.equal(pairCode('00112233445566778899aabbccddeeff', '0123456789abcdef'), '625877');
  assert.match(pairCode('ffffffffffffffffffffffffffffffff', 'aaaaaaaaaaaaaaaa'), /^\d{6}$/);
});

test('Pairing: uso único, expiração, limite de claims, revogação, só hash em disco', async (t) => {
  const dir = await mkdtemp(join(tmpdir(), 'relay-pair-'));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const file = join(dir, 'sub', 'devices.json');
  let now = 1_000_000;
  const p = new Pairing({ devicesFile: file, now: () => now });

  assert.throws(() => p.claim({ secret: 'a'.repeat(32), nonce: '0'.repeat(16) }), (e: { status: number }) => e.status === 404);
  const { secret } = p.createSecret();
  assert.match(secret, /^[0-9a-f]{32}$/);
  assert.throws(() => p.claim({ secret, nonce: 'xyz' }), (e: { status: number }) => e.status === 400);

  const n = '0123456789abcdef';
  const c1 = p.claim({ secret, device: 'Galaxy\u0000 S24', nonce: n });
  assert.equal(c1.code, pairCode(secret, n));
  assert.deepEqual(p.pending().map((r) => [r.requestId, r.device, r.code]), [[c1.requestId, 'Galaxy S24', c1.code]]);
  assert.deepEqual(p.poll(c1.requestId, secret), { status: 'pending' });
  assert.throws(() => p.poll(c1.requestId, 'b'.repeat(32)), (e: { status: number }) => e.status === 404);

  const c2 = p.claim({ secret, device: 'Intruso', nonce: nonce() });
  const dev = p.approve(c1.requestId);
  assert.equal(dev.name, 'Galaxy S24');
  const first = p.poll(c1.requestId, secret);
  assert.equal(first.status, 'approved');
  assert.match(first.token!, /^[0-9a-f]{64}$/);
  // resposta perdida: o mesmo pedido recebe o mesmo token de novo dentro da janela
  assert.deepEqual(p.poll(c1.requestId, secret), first, 'reentrega na janela');
  now += TOKEN_REDELIVERY_MS + 1;
  assert.deepEqual(p.poll(c1.requestId, secret), { status: 'approved' }, 'depois da janela, sem token');
  now -= TOKEN_REDELIVERY_MS + 1;
  assert.deepEqual(p.poll(c2.requestId, secret), { status: 'denied' }, 'outros pedidos do mesmo QR caem');
  assert.throws(() => p.claim({ secret, nonce: nonce() }), (e: { status: number; code: string }) => e.status === 410 && e.code === 'secret_used');

  assert.ok(p.matchesDevice(first.token!));
  assert.ok(!p.matchesDevice('f'.repeat(64)));
  const disk = await readFile(file, 'utf8');
  assert.ok(!disk.includes(first.token!), 'o token não vai para o disco');
  assert.ok(disk.includes('tokenHash'));
  if (process.platform !== 'win32') assert.equal((await stat(file)).mode & 0o777, 0o600);
  // outro processo lê o mesmo arquivo
  assert.ok(new Pairing({ devicesFile: file }).matchesDevice(first.token!));

  assert.ok(p.revoke(dev.id));
  assert.ok(!p.matchesDevice(first.token!));
  assert.ok(!p.revoke(dev.id));
  // reabrir o arquivo: a revogação foi gravada antes de confirmar
  assert.ok(!new Pairing({ devicesFile: file }).matchesDevice(first.token!), 'revogado também depois de reabrir');

  // expiração do segredo e do pedido
  const s2 = p.createSecret().secret;
  const late = p.claim({ secret: s2, nonce: nonce() });
  now += REQUEST_TTL_MS + 1;
  assert.deepEqual(p.poll(late.requestId, s2), { status: 'expired' });
  assert.throws(() => p.approve(late.requestId), (e: { status: number }) => e.status === 409);
  now += SECRET_TTL_MS;
  assert.throws(() => p.claim({ secret: s2, nonce: nonce() }), (e: { code: string; status: number }) => e.status === 410 && e.code === 'secret_expired');

  // no máximo 5 claims por segredo
  const s3 = p.createSecret().secret;
  for (let i = 0; i < 5; i++) p.claim({ secret: s3, nonce: nonce() });
  assert.throws(() => p.claim({ secret: s3, nonce: nonce() }), (e: { status: number }) => e.status === 429);
  // gerar novo QR invalida o anterior
  p.createSecret();
  assert.throws(() => p.claim({ secret: s3, nonce: nonce() }), (e: { status: number }) => e.status === 404);
});

test('RateLimiter por janela', () => {
  let now = 0;
  const r = new RateLimiter(2, 1000, () => now);
  assert.ok(r.allow('a'));
  assert.ok(r.allow('a'));
  assert.ok(!r.allow('a'));
  assert.ok(r.allow('b'));
  now = 1001;
  assert.ok(r.allow('a'));
});

test('HTTP: fluxo completo de pareamento v2 e rotas de admin só locais', async (t) => {
  const pairing = new Pairing({ resolveAndroid: async ip => ip === '100.64.0.9' ? 'nTestPhone' : undefined });
  const handler = createHttpHandler(core, { token: MASTER, pairing, pair: { name: 'Mac do Diego', version: '0.2.0' }, claimRateLimit: { max: 5, windowMs: 60_000 } });
  const l = await startListeners(handler, { host: '127.0.0.1', port: 0 });
  t.after(l.close);
  const base = `http://127.0.0.1:${l.httpPort}`;
  const admin = { Authorization: `Bearer ${MASTER}` };
  const json = (body: unknown) => ({ method: 'POST', headers: { 'Content-Type': 'application/json' }, body: JSON.stringify(body) });

  // admin: exige token mestre e pedido local (não repassado por proxy)
  assert.equal((await fetch(`${base}/v1/admin/pair/secret`, { method: 'POST' })).status, 403);
  assert.equal((await fetch(`${base}/v1/admin/pair/secret`, { method: 'POST', headers: { ...admin, 'X-Forwarded-For': '100.1.2.3' } })).status, 403);
  const { secret } = (await (await fetch(`${base}/v1/admin/pair/secret`, { method: 'POST', headers: admin })).json()) as { secret: string };

  // celular: claim sem Bearer
  const n = '00112233aabbccdd';
  assert.equal((await fetch(`${base}/v1/pair/claim`, json({ secret: 'f'.repeat(32), device: 'x', nonce: n }))).status, 404);
  assert.equal((await fetch(`${base}/v1/pair/claim`, { method: 'POST', body: 'não json' })).status, 400);
  const claim = await fetch(`${base}/v1/pair/claim`, json({ secret, device: 'Galaxy S24', nonce: n }));
  assert.equal(claim.status, 202);
  const { requestId, code } = (await claim.json()) as { requestId: string; code: string };
  assert.equal(code, pairCode(secret, n));

  // segredo no header (celular novo) ou na URL (celular antigo)
  const poll = async (s = secret) => fetch(`${base}/v1/pair/claim/${requestId}`, { headers: { 'X-Pair-Secret': s } });
  const pollLegacy = async (s = secret) => fetch(`${base}/v1/pair/claim/${requestId}?secret=${s}`);
  assert.deepEqual(await (await poll()).json(), { status: 'pending' });
  assert.deepEqual(await (await pollLegacy()).json(), { status: 'pending' });
  const wrong = await poll('0'.repeat(32));
  assert.equal(wrong.status, 404);
  // contrato novo: o 404 traz a versão e um corpo JSON (o celular só cai para ?secret= sem os dois)
  assert.equal(wrong.headers.get('x-pair-v'), '3');
  assert.equal(((await wrong.json()) as { error: string }).error, 'unknown_request');
  assert.equal((await poll()).headers.get('x-pair-v'), '3');
  assert.equal(claim.headers.get('x-pair-v'), '3');
  assert.equal((await fetch(`${base}/v1/pair/claim/${'e'.repeat(32)}`, { headers: { 'X-Pair-Secret': secret } })).headers.get('x-pair-v'), '3', 'pedido expirado ou desconhecido');
  assert.equal((await fetch(`${base}/v1/pair/claim/${requestId}`)).status, 404, 'sem segredo');

  // desktop vê o pedido com o mesmo código e aprova
  const pend = (await (await fetch(`${base}/v1/admin/pair/requests`, { headers: admin })).json()) as { requests: { requestId: string; code: string; device: string }[] };
  assert.deepEqual(pend.requests.map((r) => [r.requestId, r.code, r.device]), [[requestId, code, 'Galaxy S24']]);
  assert.equal((await fetch(`${base}/v1/admin/pair/requests/${requestId}/approve`, { method: 'POST', headers: admin })).status, 200);

  const done = (await (await poll()).json()) as { status: string; token: string; name: string };
  assert.equal(done.status, 'approved');
  assert.equal(done.name, 'Mac do Diego');
  const again = (await (await pollLegacy()).json()) as { token?: string };
  assert.equal(again.token, done.token, 'reentregue ao mesmo pedido até o ack');
  assert.equal((await fetch(`${base}/v1/pair/claim/${requestId}/ack`, { method: 'POST', headers: { 'X-Pair-Secret': '0'.repeat(32) } })).status, 404);
  assert.equal((await fetch(`${base}/v1/pair/claim/${requestId}/ack`, { method: 'POST', headers: { 'X-Pair-Secret': secret } })).status, 200);
  assert.deepEqual(await (await poll()).json(), { status: 'approved' }, 'depois do ack, sem token');
  assert.equal((await fetch(`${base}/v1/pair/claim`, json({ secret, device: 'x', nonce: n }))).status, 410);

  // token do aparelho vale nas rotas normais, mas não no admin
  const dev = { Authorization: `Bearer ${done.token}` };
  const pair = (await (await fetch(`${base}/v1/pair`, { headers: dev })).json()) as { name: string; providers: unknown[] };
  assert.equal(pair.name, 'Mac do Diego');
  assert.equal((await fetch(`${base}/v1/providers`, { headers: dev })).status, 200);
  assert.equal((await fetch(`${base}/v1/admin/devices`, { headers: dev })).status, 403);
  // o mestre continua valendo (homelab)
  assert.equal((await fetch(`${base}/v1/providers`, { headers: admin })).status, 200);

  const phone = { ...dev, 'X-Forwarded-For': '100.64.0.9', 'User-Agent': 'Dalvik/2.1.0 (Linux; U; Android 17; SM-S926B)' };
  assert.equal(pairing.devices()[0]?.tailnetNodeId, undefined);
  await fetch(`${base}/v1/pair`, { headers: { ...phone, Authorization: 'Bearer invalido' } });
  assert.equal(pairing.devices()[0]?.tailnetNodeId, undefined);
  await fetch(`${base}/v1/pair`, { headers: phone });
  const devices = (await (await fetch(`${base}/v1/admin/devices`, { headers: admin })).json()) as { devices: { id: string; name: string; tokenHash?: string; tailnetNodeId?: string }[] };
  assert.equal(devices.devices[0]?.tailnetNodeId, 'nTestPhone');
  assert.equal(devices.devices.length, 1);
  assert.equal(devices.devices[0]!.tokenHash, undefined, 'hash não sai pela API');
  assert.equal((await fetch(`${base}/v1/admin/devices/${devices.devices[0]!.id}`, { method: 'DELETE', headers: admin })).status, 200);
  assert.equal((await fetch(`${base}/v1/pair`, { headers: dev })).status, 401, 'revogado');

  // recusa
  const s2 = ((await (await fetch(`${base}/v1/admin/pair/secret`, { method: 'POST', headers: admin })).json()) as { secret: string }).secret;
  const c2 = (await (await fetch(`${base}/v1/pair/claim`, json({ secret: s2, device: 'y', nonce: n }))).json()) as { requestId: string };
  assert.equal((await fetch(`${base}/v1/admin/pair/requests/${c2.requestId}/deny`, { method: 'POST', headers: admin })).status, 200);
  assert.deepEqual(await (await fetch(`${base}/v1/pair/claim/${c2.requestId}?secret=${s2}`)).json(), { status: 'denied' });

  // limite por IP nas rotas sem Bearer (5 por minuto neste teste; já foram 5)
  const limited = await fetch(`${base}/v1/pair/claim`, json({ secret: s2, device: 'z', nonce: n }));
  assert.equal(limited.status, 429);
});

test('Pairing: ack apaga a reentrega; segredo errado no ack é 404', () => {
  let now = 5_000_000;
  const p = new Pairing({ now: () => now });
  const { secret } = p.createSecret();
  const c = p.claim({ secret, device: 'A', nonce: nonce() });
  p.approve(c.requestId);
  assert.ok(p.poll(c.requestId, secret).token);
  assert.throws(() => p.ack(c.requestId, 'a'.repeat(32)), (e: { status: number }) => e.status === 404);
  p.ack(c.requestId, secret);
  assert.deepEqual(p.poll(c.requestId, secret), { status: 'approved' });
});

test('Pairing: falha ao gravar a revogação vira erro e o aparelho continua valendo', { skip: process.platform === 'win32' || process.getuid?.() === 0 }, async (t) => {
  const dir = await mkdtemp(join(tmpdir(), 'relay-pair-ro-'));
  t.after(async () => { await chmod(join(dir, 'ro'), 0o700).catch(() => {}); await rm(dir, { recursive: true, force: true }); });
  await mkdir(join(dir, 'ro'));
  const file = join(dir, 'ro', 'devices.json');
  const p = new Pairing({ devicesFile: file });
  const { secret } = p.createSecret();
  const c = p.claim({ secret, device: 'A', nonce: nonce() });
  const dev = p.approve(c.requestId);
  const token = p.poll(c.requestId, secret).token!;
  await chmod(join(dir, 'ro'), 0o500); // sem escrita na pasta: o rename falha
  assert.throws(() => p.revoke(dev.id), (e: { status: number; code: string }) => e.status === 500 && e.code === 'storage_failed');
  assert.ok(p.matchesDevice(token), 'não confirmou, então continua valendo');
  assert.ok(new Pairing({ devicesFile: file }).matchesDevice(token), 'o arquivo não mudou');
});

test('clientIp: último salto do X-Forwarded-For atrás do proxy local; senão o socket', () => {
  const req = (remote: string, headers: Record<string, string>) => ({ socket: { remoteAddress: remote }, headers }) as unknown as IncomingMessage;
  assert.equal(clientIp(req('127.0.0.1', { 'x-forwarded-for': '6.6.6.6, 100.64.0.7' })), '100.64.0.7', 'o primeiro o cliente pode forjar');
  assert.equal(clientIp(req('127.0.0.1', { 'tailscale-user-login': 'a@b' })), 'ts:a@b');
  assert.equal(clientIp(req('192.168.0.9', { 'x-forwarded-for': '1.2.3.4' })), '192.168.0.9', 'fora do loopback o cabeçalho não vale');
});
