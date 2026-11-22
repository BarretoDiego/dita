import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, readFile, rm, stat } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { createHttpHandler } from '../src/core/http.ts';
import type { VoiceCore } from '../src/core/index.ts';
import { Pairing, RateLimiter, pairCode, SECRET_TTL_MS, REQUEST_TTL_MS } from '../src/core/pairing.ts';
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
  assert.deepEqual(p.poll(c1.requestId, secret), { status: 'approved' }, 'token só uma vez');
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
  const pairing = new Pairing();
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

  const poll = async (s = secret) => fetch(`${base}/v1/pair/claim/${requestId}?secret=${s}`);
  assert.deepEqual(await (await poll()).json(), { status: 'pending' });
  assert.equal((await poll('0'.repeat(32))).status, 404);

  // desktop vê o pedido com o mesmo código e aprova
  const pend = (await (await fetch(`${base}/v1/admin/pair/requests`, { headers: admin })).json()) as { requests: { requestId: string; code: string; device: string }[] };
  assert.deepEqual(pend.requests.map((r) => [r.requestId, r.code, r.device]), [[requestId, code, 'Galaxy S24']]);
  assert.equal((await fetch(`${base}/v1/admin/pair/requests/${requestId}/approve`, { method: 'POST', headers: admin })).status, 200);

  const done = (await (await poll()).json()) as { status: string; token: string; name: string };
  assert.equal(done.status, 'approved');
  assert.equal(done.name, 'Mac do Diego');
  assert.deepEqual(await (await poll()).json(), { status: 'approved' }, 'token entregue uma única vez');
  assert.equal((await fetch(`${base}/v1/pair/claim`, json({ secret, device: 'x', nonce: n }))).status, 410);

  // token do aparelho vale nas rotas normais, mas não no admin
  const dev = { Authorization: `Bearer ${done.token}` };
  const pair = (await (await fetch(`${base}/v1/pair`, { headers: dev })).json()) as { name: string; providers: unknown[] };
  assert.equal(pair.name, 'Mac do Diego');
  assert.equal((await fetch(`${base}/v1/providers`, { headers: dev })).status, 200);
  assert.equal((await fetch(`${base}/v1/admin/devices`, { headers: dev })).status, 403);
  // o mestre continua valendo (homelab)
  assert.equal((await fetch(`${base}/v1/providers`, { headers: admin })).status, 200);

  const devices = (await (await fetch(`${base}/v1/admin/devices`, { headers: admin })).json()) as { devices: { id: string; name: string; tokenHash?: string }[] };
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
