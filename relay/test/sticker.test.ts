import { test } from 'node:test';
import assert from 'node:assert/strict';
import { spawnSync } from 'node:child_process';
import { mkdtempSync, readFileSync, readdirSync, rmSync } from 'node:fs';
import { createServer } from 'node:http';
import type { AddressInfo } from 'node:net';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import { ANIMATED_MAX_BYTES, STATIC_MAX_BYTES, gifFrameCount, makeSticker, parseWebpInfo, sniffMedia } from '../src/core/sticker.ts';
import { createHttpHandler } from '../src/core/http.ts';
import type { VoiceCore } from '../src/core/index.ts';

const FFMPEG = process.env.VOICE_FFMPEG_BIN ?? 'ffmpeg';
const encoders = spawnSync(FFMPEG, ['-hide_banner', '-encoders'], { encoding: 'utf8' });
const hasWebp = encoders.status === 0 && /\blibwebp_anim\b/.test(encoders.stdout) && /\blibwebp\b/.test(encoders.stdout);
const skip = hasWebp ? false : 'ffmpeg com libwebp/libwebp_anim indisponível';

const fixtures = mkdtempSync(join(tmpdir(), 'sticker-fixtures-'));
process.on('exit', () => rmSync(fixtures, { recursive: true, force: true }));

/** Gera uma mídia de teste com o lavfi do ffmpeg e devolve os bytes. */
const make = (name: string, args: string[]): Buffer => {
  const file = join(fixtures, name);
  const r = spawnSync(FFMPEG, ['-hide_banner', '-loglevel', 'error', '-y', ...args, file], { encoding: 'utf8' });
  assert.equal(r.status, 0, r.stderr);
  return readFileSync(file);
};

test('sniffMedia pelos bytes, com Content-Type só de reserva', () => {
  const png = Buffer.from([0x89, 0x50, 0x4e, 0x47, 0x0d, 0x0a, 0x1a, 0x0a, 0]);
  assert.equal(sniffMedia(png, 'image/gif'), 'png');
  assert.equal(sniffMedia(Buffer.from([0xff, 0xd8, 0xff, 0xe0])), 'jpeg');
  assert.equal(sniffMedia(Buffer.from('GIF89a......')), 'gif');
  assert.equal(sniffMedia(Buffer.from('RIFF\0\0\0\0WEBPVP8 ')), 'webp');
  assert.equal(sniffMedia(Buffer.from([0x1a, 0x45, 0xdf, 0xa3, 0])), 'webm');
  assert.equal(sniffMedia(Buffer.from('\0\0\0\x18ftypisom')), 'mp4');
  assert.equal(sniffMedia(Buffer.from('\0\0\0\x14ftypqt  ')), 'mov');
  assert.equal(sniffMedia(Buffer.from('????????'), 'video/mp4; codecs=x'), 'mp4');
  assert.equal(sniffMedia(Buffer.from('????????'), 'text/plain'), null);
});

test('makeSticker rejeita entradas inválidas sem chamar o ffmpeg', async () => {
  const opts = { ffmpegBin: '/nonexistent' };
  await assert.rejects(makeSticker(Buffer.alloc(0), opts), { status: 400 });
  await assert.rejects(makeSticker(Buffer.from('texto qualquer'), opts), { status: 415 });
  const gif = Buffer.from('GIF89a');
  await assert.rejects(makeSticker(gif, { ...opts, duration: 11 }), { status: 400 });
  await assert.rejects(makeSticker(gif, { ...opts, start: -1 }), { status: 400 });
});

test('PNG vira WebP estático 512x512 < 100 KB, sem sobrar temporário', { skip }, async () => {
  const png = make('a.png', ['-f', 'lavfi', '-i', 'testsrc2=size=300x180:rate=1', '-frames:v', '1']);
  const tmpRoot = mkdtempSync(join(fixtures, 'tmp-'));
  const r = await makeSticker(png, { mimeType: 'image/png', tmpRoot, ffmpegBin: FFMPEG });
  assert.equal(r.animated, false);
  assert.ok(r.bytes < STATIC_MAX_BYTES, `${r.bytes} bytes`);
  const info = parseWebpInfo(r.webp)!;
  assert.deepEqual([info.width, info.height, info.animated], [512, 512, false]);
  assert.deepEqual(readdirSync(tmpRoot), []);
});

test('JPEG grande e ruidoso cabe em 100 KB baixando a qualidade', { skip }, async () => {
  const jpg = make('noise.jpg', ['-f', 'lavfi', '-i', 'nullsrc=size=1600x1600,geq=random(1)*255:128:128', '-frames:v', '1', '-q:v', '2']);
  const r = await makeSticker(jpg, { ffmpegBin: FFMPEG });
  assert.equal(r.animated, false);
  assert.ok(r.bytes < STATIC_MAX_BYTES, `${r.bytes} bytes`);
  assert.equal(parseWebpInfo(r.webp)!.width, 512);
});

test('GIF animado vira WebP animado 512x512 < 500 KB; GIF de 1 quadro fica estático', { skip }, async () => {
  const gif = make('a.gif', ['-f', 'lavfi', '-i', 'testsrc=size=160x120:rate=10:duration=1']);
  assert.ok(gifFrameCount(gif) > 1);
  const r = await makeSticker(gif, { mimeType: 'image/gif', ffmpegBin: FFMPEG });
  assert.equal(r.animated, true);
  assert.ok(r.bytes < ANIMATED_MAX_BYTES, `${r.bytes} bytes`);
  const info = parseWebpInfo(r.webp)!;
  assert.deepEqual([info.width, info.height, info.animated], [512, 512, true]);
  assert.ok(info.frames > 1 && info.frames <= 15, `${info.frames} quadros`);

  const still = make('still.gif', ['-f', 'lavfi', '-i', 'testsrc=size=160x120:rate=1', '-frames:v', '1']);
  assert.equal(gifFrameCount(still), 1);
  const s = await makeSticker(still, { ffmpegBin: FFMPEG });
  assert.equal(s.animated, false);
  assert.equal(parseWebpInfo(s.webp)!.animated, false);
});

test('vídeo: corta em start/duration, fps ≤ 15 e cabe em 500 KB', { skip }, async () => {
  const mp4 = make('a.mp4', ['-f', 'lavfi', '-i', 'testsrc2=size=640x360:rate=30:duration=14', '-c:v', 'mpeg4', '-q:v', '4']);
  const r = await makeSticker(mp4, { mimeType: 'video/mp4', start: 1.5, duration: 2, ffmpegBin: FFMPEG });
  assert.equal(r.animated, true);
  assert.ok(r.bytes < ANIMATED_MAX_BYTES, `${r.bytes} bytes`);
  const info = parseWebpInfo(r.webp)!;
  assert.deepEqual([info.width, info.height], [512, 512]);
  assert.ok(info.frames <= 2 * 15 + 1, `${info.frames} quadros`);
  // Sem duration: limita a 10 s mesmo com vídeo de 14 s.
  const full = await makeSticker(mp4, { ffmpegBin: FFMPEG });
  assert.ok(full.bytes < ANIMATED_MAX_BYTES);
  assert.ok(parseWebpInfo(full.webp)!.frames <= 10 * 15 + 1);
});

test('POST /v1/sticker: auth, headers, 413 e mídia inválida', async (t) => {
  const TOKEN = 'y'.repeat(32);
  const h = createHttpHandler({} as VoiceCore, { token: TOKEN, maxStickerBytes: 200_000, ffmpegBin: FFMPEG });
  const server = createServer(async (req, res) => { if (!(await h(req, res))) { res.writeHead(404); res.end(); } });
  await new Promise<void>((r) => server.listen(0, '127.0.0.1', r));
  t.after(() => new Promise<void>((r) => server.close(() => r())));
  const url = `http://127.0.0.1:${(server.address() as AddressInfo).port}/v1/sticker`;
  const auth = { Authorization: `Bearer ${TOKEN}` };
  assert.equal((await fetch(url, { method: 'POST', body: 'x' })).status, 401);
  const big = await fetch(url, { method: 'POST', headers: auth, body: new Uint8Array(300_000) });
  assert.equal(big.status, 413);
  const q = await fetch(`${url}?start=abc`, { method: 'POST', headers: auth, body: 'x' });
  assert.equal(q.status, 400);
  const txt = await fetch(url, { method: 'POST', headers: { ...auth, 'Content-Type': 'text/plain' }, body: 'oi' });
  assert.equal(txt.status, 415);
  if (!hasWebp) return t.skip('ffmpeg com libwebp indisponível: só auth/limites testados');

  const gif = make('h.gif', ['-f', 'lavfi', '-i', 'testsrc=size=96x96:rate=8:duration=1']);
  const r = await fetch(`${url}?duration=1`, { method: 'POST', headers: { ...auth, 'Content-Type': 'image/gif' }, body: new Uint8Array(gif) });
  assert.equal(r.status, 200);
  assert.equal(r.headers.get('content-type'), 'image/webp');
  assert.equal(r.headers.get('x-sticker-animated'), '1');
  const body = Buffer.from(await r.arrayBuffer());
  assert.equal(r.headers.get('x-sticker-bytes'), String(body.length));
  assert.equal(parseWebpInfo(body)!.width, 512);

  const bad = await fetch(url, { method: 'POST', headers: { ...auth, 'Content-Type': 'image/png' }, body: new Uint8Array(Buffer.from('\x89PNG\r\n\x1a\n lixo')) });
  assert.equal(bad.status, 422);
  assert.match(((await bad.json()) as { message: string }).message, /converter/);
});
