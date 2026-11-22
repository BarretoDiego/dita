import { test } from 'node:test';
import assert from 'node:assert/strict';
import { mkdtemp, readFile, rm, stat } from 'node:fs/promises';
import { join } from 'node:path';
import { tmpdir } from 'node:os';
import { request } from 'node:http';
import { createHttpHandler } from '../src/core/http.ts';
import type { VoiceCore } from '../src/core/index.ts';
import { MAX_PINNED_SHORTCUTS, ProfileStore, SHORTCUTS, validateProfile } from '../src/core/profile.ts';
import { startListeners } from '../src/listen.ts';

const TOKEN = 'q'.repeat(64);
const core: VoiceCore = {
  providers: async () => [],
  transcribe: async () => { throw new Error('não usado'); },
  dispose: async () => {},
};

const sample = {
  theme: { mode: 'DARK', accent: '#FFB224', base: '#14213D', finish: 'LEATHER', presetId: 'caramelo' },
  customThemes: [{ id: 'meu', name: 'Meu', mode: 'LIGHT', accent: '#3D7BFF', base: '#DCE1E8', key: '#F7F8FA', finish: 'GLASS' }],
  language: 'pt-BR', postprocess: true, dictionary: 'deploy\nlogin => plugin', defaultProvider: 'claude',
  enabledProviders: ['chatgpt', 'claude', 'local'], openIn: 'LAST', glide: true, haptics: false, learn: true,
  toggleRight: true, kbSize: 'NORMAL', numberRow: false, lightMotion: true, lightAngle: 315, futuroCampo: { x: 1 },
  shortcuts: { enabled: ['paste', 'clipboard', 'camera', 'undo'], pinned: ['paste', 'camera'] },
};

test('validateProfile: campos conhecidos com tipo certo, desconhecidos passam', () => {
  assert.deepEqual(validateProfile(sample), []);
  assert.deepEqual(validateProfile({}), []);
  assert.ok(validateProfile([]).length);
  assert.ok(validateProfile({ theme: { accent: 'amarelo' } }).some((e) => e.includes('theme.accent')));
  assert.deepEqual(validateProfile({ theme: { finish: 'METAL_BRUSHED' } }), [], 'acabamentos novos passam');
  assert.ok(validateProfile({ theme: { finish: 'madeira' } }).length);
  assert.ok(validateProfile({ inlineAutofill: 'sim' }).some((e) => e.includes('inlineAutofill')));
  assert.deepEqual(validateProfile({ inlineAutofill: false, autoCorrect: false }), []);
  assert.ok(validateProfile({ autoCorrect: 'false' }).some((e) => e.includes('autoCorrect')));
  assert.ok(validateProfile({ lightAngle: 360 }).length);
  assert.ok(validateProfile({ lightAngle: 12.5 }).length);
  assert.ok(validateProfile({ lightMotion: 'sim' }).length);
  assert.ok(validateProfile({ customThemes: [{ name: 'sem id' }] }).some((e) => e.includes('id')));
  assert.ok(validateProfile({ defaultProvider: 'siri' }).length);
  assert.ok(validateProfile({ enabledProviders: ['chatgpt', 'x'] }).length);
  assert.ok(validateProfile({ kbSize: 'HUGE', glide: 'sim' }).length === 2);
});

test('validateProfile: atalhos (ids conhecidos ou no formato, fixos dentro dos ligados, até 4)', () => {
  const ok = (shortcuts: unknown) => assert.deepEqual(validateProfile({ shortcuts }), [], JSON.stringify(shortcuts));
  const bad = (shortcuts: unknown, hint: string) =>
    assert.ok(validateProfile({ shortcuts }).some((e) => e.includes(hint)), `${JSON.stringify(shortcuts)} deveria falhar com ${hint}`);
  ok({ enabled: [], pinned: [] });
  ok({ enabled: ['paste', 'camera'] });
  ok({ enabled: ['paste', 'futureThing_2'], pinned: ['futureThing_2'] });
  ok({ enabled: SHORTCUTS, pinned: SHORTCUTS.slice(0, MAX_PINNED_SHORTCUTS) });
  bad('paste', 'shortcuts');
  bad([], 'shortcuts');
  bad({ pinned: [] }, 'shortcuts.enabled');
  bad({ enabled: 'paste' }, 'shortcuts.enabled');
  bad({ enabled: ['paste', 3] }, 'shortcuts.enabled');
  bad({ enabled: ['paste', 'paste'] }, 'shortcuts.enabled');
  bad({ enabled: ['a'.repeat(33)] }, 'shortcuts.enabled');
  bad({ enabled: ['com espaço'] }, 'shortcuts.enabled');
  bad({ enabled: ['1paste'] }, 'shortcuts.enabled');
  bad({ enabled: Array.from({ length: 65 }, (_, i) => `x${i}`) }, 'shortcuts.enabled');
  bad({ enabled: ['paste'], pinned: ['camera'] }, 'fora de enabled');
  bad({ enabled: SHORTCUTS, pinned: SHORTCUTS.slice(0, 5) }, 'shortcuts.pinned');
  bad({ enabled: ['paste'], pinned: 'paste' }, 'shortcuts.pinned');
  // off: opcional; ids válidos (conhecidos ou do futuro), sem repetir, até 64, fora de enabled.
  ok({ enabled: ['paste'], pinned: ['paste'], off: ['sendclip', 'camera', 'futureOff'] });
  ok({ enabled: [], off: SHORTCUTS });
  ok({ enabled: ['paste'], off: [] });
  bad({ enabled: ['paste'], off: 'camera' }, 'shortcuts.off');
  bad({ enabled: ['paste'], off: ['camera', 3] }, 'shortcuts.off');
  bad({ enabled: ['paste'], off: ['camera', 'camera'] }, 'shortcuts.off');
  bad({ enabled: ['paste'], off: ['1camera'] }, 'shortcuts.off');
  bad({ enabled: ['paste'], off: Array.from({ length: 65 }, (_, i) => `x${i}`) }, 'shortcuts.off');
  bad({ enabled: ['paste', 'camera'], off: ['camera'] }, 'dentro de enabled');
});

test('HTTP: GET/PUT /v1/profile, 409 com o atual, limite de 256 KB, arquivo 0600', async (t) => {
  const dir = await mkdtemp(join(tmpdir(), 'relay-profile-'));
  t.after(() => rm(dir, { recursive: true, force: true }));
  const file = join(dir, 'profile.json');
  const profile = new ProfileStore({ file });
  const l = await startListeners(createHttpHandler(core, { token: TOKEN, profile }), { host: '127.0.0.1', port: 0 });
  t.after(l.close);
  const base = `http://127.0.0.1:${l.httpPort}/v1/profile`;
  const auth = { Authorization: `Bearer ${TOKEN}` };
  const put = (body: unknown) => fetch(base, { method: 'PUT', headers: { ...auth, 'Content-Type': 'application/json' }, body: JSON.stringify(body) });

  assert.equal((await fetch(base)).status, 401);
  assert.deepEqual(await (await fetch(base, { headers: auth })).json(), { version: 0, updatedAt: 0, profile: {} });

  const r1 = await put({ baseVersion: 0, updatedAt: 1700000000000, profile: sample });
  assert.equal(r1.status, 200);
  assert.deepEqual(await r1.json(), { version: 1, updatedAt: 1700000000000, profile: sample });

  // outro aparelho com versão velha: 409 com o atual
  const stale = await put({ baseVersion: 0, updatedAt: 1, profile: { glide: false } });
  assert.equal(stale.status, 409);
  const conflict = (await stale.json()) as { error: string; version: number; profile: typeof sample };
  assert.equal(conflict.error, 'version_conflict');
  assert.equal(conflict.version, 1);
  assert.equal(conflict.profile.kbSize, 'NORMAL');

  const merged = await put({ baseVersion: 1, updatedAt: 1700000000500, profile: { ...conflict.profile, glide: false } });
  assert.equal(((await merged.json()) as { version: number }).version, 2);

  assert.equal((await put({ baseVersion: 2, profile: { theme: { accent: 'x' } } })).status, 400);
  assert.equal((await put({ profile: {} })).status, 400, 'baseVersion obrigatório');
  const big = await put({ baseVersion: 2, profile: { dictionary: 'a'.repeat(300 * 1024) } });
  assert.equal(big.status, 413);

  const disk = JSON.parse(await readFile(file, 'utf8')) as { version: number; profile: { glide: boolean } };
  assert.equal(disk.version, 2);
  assert.equal(disk.profile.glide, false);
  if (process.platform !== 'win32') assert.equal((await stat(file)).mode & 0o777, 0o600);
  assert.equal(new ProfileStore({ file }).get().version, 2, 'sobrevive a reinício');
});

test('SSE /v1/profile/events manda o atual e cada versão nova', async (t) => {
  const profile = new ProfileStore();
  const l = await startListeners(createHttpHandler(core, { token: TOKEN, profile }), { host: '127.0.0.1', port: 0 });
  t.after(l.close);
  const events: { version: number }[] = [];
  await new Promise<void>((resolve, reject) => {
    const req = request({ host: '127.0.0.1', port: l.httpPort, path: '/v1/profile/events', headers: { Authorization: `Bearer ${TOKEN}` } }, (res) => {
      assert.equal(res.headers['content-type'], 'text/event-stream; charset=utf-8');
      let buf = '';
      res.setEncoding('utf8');
      res.on('data', (d: string) => {
        buf += d;
        const parts = buf.split('\n\n');
        buf = parts.pop() ?? '';
        for (const p of parts) {
          const data = p.split('\n').find((x) => x.startsWith('data: '));
          if (data) events.push(JSON.parse(data.slice(6)) as { version: number });
        }
        if (events.length === 1) profile.put({ baseVersion: 0, profile: { haptics: true } });
        if (events.length === 2) { req.destroy(); resolve(); }
      });
    });
    req.on('error', (e) => { if (events.length < 2) reject(e); });
    req.end();
  });
  assert.deepEqual(events.map((e) => e.version), [0, 1]);
});
