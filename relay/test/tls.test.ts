import { test } from 'node:test';
import assert from 'node:assert/strict';
import { execFileSync, spawn } from 'node:child_process';
import { once } from 'node:events';
import { createHash, X509Certificate } from 'node:crypto';
import { mkdtemp, readFile, rm } from 'node:fs/promises';
import { request } from 'node:https';
import type { PeerCertificate } from 'node:tls';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { fileURLToPath } from 'node:url';
import { createHttpHandler } from '../src/core/http.ts';
import type { VoiceCore } from '../src/core/index.ts';
import { startListeners } from '../src/listen.ts';

const TOKEN = 't'.repeat(64);
const SERVER = fileURLToPath(new URL('../src/server.ts', import.meta.url));

const hasOpenssl = (() => {
  try {
    execFileSync('openssl', ['version'], { stdio: 'ignore' });
    return true;
  } catch {
    return false;
  }
})();

/** Certificado autoassinado temporário (o app de desktop gera o dele com rcgen; aqui basta o openssl). */
const makeCert = async () => {
  const dir = await mkdtemp(join(tmpdir(), 'relay-tls-'));
  const cert = join(dir, 'cert.pem');
  const key = join(dir, 'key.pem');
  execFileSync('openssl', [
    'req', '-x509', '-newkey', 'ec', '-pkeyopt', 'ec_paramgen_curve:prime256v1', '-nodes', '-days', '2',
    '-subj', '/CN=Dita relay test', '-addext', 'subjectAltName=IP:127.0.0.1,DNS:localhost',
    '-keyout', key, '-out', cert,
  ], { stdio: 'ignore' });
  const pem = await readFile(cert, 'utf8');
  // fingerprint do contrato: SHA-256 do DER do certificado folha, hex minúsculo sem ":".
  const fp = createHash('sha256').update(new X509Certificate(pem).raw).digest('hex');
  return { dir, cert, key, pem, keyPem: await readFile(key, 'utf8'), fp };
};

interface Reply { status: number; body: string; peerFp?: string }

const httpsGet = (url: string, opts: { ca?: string; insecure?: boolean; token?: string }) =>
  new Promise<Reply>((resolve, reject) => {
    const req = request(url, {
      ca: opts.ca,
      rejectUnauthorized: !opts.insecure,
      headers: opts.token ? { Authorization: `Bearer ${opts.token}` } : {},
    }, (res) => {
      const peer = (res.socket as unknown as { getPeerCertificate(): PeerCertificate }).getPeerCertificate();
      let body = '';
      res.setEncoding('utf8');
      res.on('data', (c: string) => { body += c; });
      res.on('end', () => resolve({ status: res.statusCode ?? 0, body, peerFp: peer?.fingerprint256?.replaceAll(':', '').toLowerCase() }));
    });
    req.on('error', reject);
    req.end();
  });

const core: VoiceCore = {
  providers: async () => [{ id: 'chatgpt', label: 'GPT', ok: true }],
  transcribe: async () => { throw new Error('não usado'); },
  dispose: async () => {},
};

test('listener TLS: mesmo handler, certificado próprio fixado pelo SHA-256', { skip: !hasOpenssl && 'openssl ausente' }, async (t) => {
  const c = await makeCert();
  t.after(() => rm(c.dir, { recursive: true, force: true }));
  const handler = createHttpHandler(core, { token: TOKEN, pair: { name: 'teste', version: '1.2.3' } });
  const l = await startListeners(handler, { host: '127.0.0.1', port: 0, tls: { cert: c.pem, key: c.keyPem, host: '127.0.0.1', port: 0 } });
  t.after(l.close);
  assert.ok(l.httpsPort && l.httpsPort !== l.httpPort);
  const base = `https://127.0.0.1:${l.httpsPort}`;

  // sem confiar no certificado: recusa
  await assert.rejects(httpsGet(`${base}/healthz`, {}), /self.signed|unable to verify|certificate/i);
  // confiando no certificado (como CA): ok e verifica o SAN de IP
  const ok = await httpsGet(`${base}/v1/pair`, { ca: c.pem, token: TOKEN });
  assert.equal(ok.status, 200);
  assert.deepEqual(JSON.parse(ok.body), { name: 'teste', version: '1.2.3', providers: [{ id: 'chatgpt', label: 'GPT', ok: true }] });
  // como o celular faz: ignora a cadeia e compara o fingerprint com o `fp` do QR
  const pinned = await httpsGet(`${base}/v1/pair`, { insecure: true, token: TOKEN });
  assert.equal(pinned.peerFp, c.fp);
  assert.equal((await httpsGet(`${base}/v1/pair`, { ca: c.pem })).status, 401);
  // o HTTP local continua em texto puro
  assert.equal((await fetch(`http://127.0.0.1:${l.httpPort}/healthz`)).status, 200);
});

const runtimes = [
  { name: 'Node', executable: process.execPath, args: [SERVER] },
  { name: 'Rust', executable: process.env.DITA_RUST_RELAY_BIN, args: [] },
];
for (const runtime of runtimes) {
  test(`relay ${runtime.name} sobe HTTP + TLS pelas variáveis de ambiente`, {
    skip: !runtime.executable || (!hasOpenssl && 'openssl ausente'),
  }, async (t) => {
    const c = await makeCert();
    t.after(() => rm(c.dir, { recursive: true, force: true }));
    const child = spawn(runtime.executable!, runtime.args, {
      env: {
        PATH: process.env.PATH,
        HOME: c.dir,
        VOICE_RELAY_TOKEN: TOKEN,
        VOICE_RELAY_HOST: '127.0.0.1',
        VOICE_RELAY_PORT: '0',
        VOICE_RELAY_TLS_CERT: c.cert,
        VOICE_RELAY_TLS_KEY: c.key,
        VOICE_RELAY_TLS_HOST: '127.0.0.1',
        VOICE_RELAY_TLS_PORT: '0',
        VOICE_RELAY_NAME: 'Mac de teste',
        VOICE_CODEX_HOME: join(c.dir, 'codex'),
        VOICE_CLAUDE_CONFIG_DIR: join(c.dir, 'claude'),
        VOICE_CLAUDE_KEYCHAIN: 'off',
        VOICE_DISABLED_PROVIDERS: 'local',
      },
      stdio: ['ignore', 'pipe', 'pipe'],
    });
    t.after(async () => {
      if (child.exitCode !== null || child.signalCode !== null) return;
      const exited = once(child, 'exit');
      child.kill('SIGTERM');
      const timer = setTimeout(() => child.kill('SIGKILL'), 6000);
      try { await exited; } finally { clearTimeout(timer); }
    });
    const ports = await new Promise<{ http: number; https: number }>((resolve, reject) => {
      const found: { http?: number; https?: number } = {};
      let buf = '';
      const timer = setTimeout(() => reject(new Error(`relay não subiu: ${buf}`)), 15_000);
      child.stdout.setEncoding('utf8');
      child.stdout.on('data', (d: string) => {
        buf += d;
        for (const line of buf.split('\n')) {
          try {
            const j = JSON.parse(line) as { msg?: string; port?: number };
            if (j.msg === 'voice-relay ouvindo') found.http = j.port;
            if (j.msg === 'voice-relay TLS ouvindo') found.https = j.port;
          } catch { /* linha incompleta */ }
        }
        if (found.http && found.https) { clearTimeout(timer); resolve(found as { http: number; https: number }); }
      });
      child.on('exit', (code) => reject(new Error(`relay saiu (${code}): ${buf}`)));
    });
    const base = `https://127.0.0.1:${ports.https}`;
    await assert.rejects(httpsGet(base + '/healthz', {}), /self.signed|unable to verify|certificate/i);
    const pinned = await httpsGet(base + '/v1/pair', { insecure: true, token: TOKEN });
    assert.equal(pinned.peerFp, c.fp);
    const r = await httpsGet(base + '/v1/pair', { ca: c.pem, token: TOKEN });
    assert.equal(r.status, 200);
    const body = JSON.parse(r.body) as { name: string; version: string; providers: { id: string; ok: boolean }[] };
    assert.equal(body.name, 'Mac de teste');
    assert.match(body.version, /^\d+\.\d+\.\d+/);
    assert.deepEqual(body.providers.map((p) => p.id), ['chatgpt', 'claude', 'gemini']);
    assert.ok(body.providers.every((p) => !p.ok), 'sem credenciais no HOME temporário');
    assert.equal((await fetch(`http://127.0.0.1:${ports.http}/healthz`)).status, 200);
    const exited = once(child, 'exit', { signal: AbortSignal.timeout(7000) });
    child.kill('SIGTERM');
    assert.deepEqual(await exited, [0, null]);
  });
}
