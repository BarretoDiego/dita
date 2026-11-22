import { test } from 'node:test';
import assert from 'node:assert/strict';
import { encodeWav, normalizeAudio, parseWav, pcm16ToFloat32 } from '../src/core/audio.ts';
import { applyReplacements, mergeDictionaries, parseDictionary } from '../src/core/dictionary.ts';
import { formatKeyterms } from '../src/core/providers/claude.ts';
import { isPlausibleCorrection } from '../src/core/postprocess.ts';
import { createVoiceCoreFrom } from '../src/core/index.ts';
import type { NormalizedAudio, Provider, ProviderCall } from '../src/core/types.ts';

const tone = (ms: number) => {
  const n = Math.round((16000 * ms) / 1000);
  const b = Buffer.alloc(n * 2);
  for (let i = 0; i < n; i++) b.writeInt16LE(Math.round(Math.sin(i / 10) * 8000), i * 2);
  return b;
};

test('wav roundtrip', () => {
  const pcm = tone(500);
  const wav = encodeWav(pcm);
  const info = parseWav(wav)!;
  assert.equal(info.sampleRate, 16000);
  assert.equal(info.channels, 1);
  assert.equal(info.bitsPerSample, 16);
  assert.deepEqual(info.data, pcm);
  assert.equal(parseWav(Buffer.from('not a wav')), null);
});

test('normalizeAudio aceita wav 16k sem ffmpeg e mede duração', async () => {
  const a = await normalizeAudio(encodeWav(tone(1000)), { ffmpegBin: '/nonexistent' });
  assert.equal(a.durationMs, 1000);
  await assert.rejects(normalizeAudio(encodeWav(tone(50))), /curto/);
  await assert.rejects(normalizeAudio(Buffer.alloc(0)), /vazio/);
});

test('pcm16ToFloat32', () => {
  const b = Buffer.alloc(4);
  b.writeInt16LE(16384, 0);
  b.writeInt16LE(-32768, 2);
  assert.deepEqual([...pcm16ToFloat32(b)], [0.5, -1]);
});

test('dicionário: termos e correções', () => {
  const d = parseDictionary(['deploy, fork', '# comentário', 'login => plugin', '', 'nightly']);
  assert.deepEqual(d.terms.sort(), ['deploy', 'fork', 'nightly', 'plugin']);
  assert.deepEqual(d.replacements, [{ from: 'login', to: 'plugin' }]);
  assert.equal(applyReplacements('Instalei o Login, não o loginx.', d.replacements), 'Instalei o plugin, não o loginx.');
  assert.equal(applyReplacements('ação login', d.replacements), 'ação plugin');
  const m = mergeDictionaries(parseDictionary(['a => b']), parseDictionary(['A => c', 'x']));
  assert.deepEqual(m.replacements, [{ from: 'a', to: 'b' }]);
});

test('keyterms no formato do Claude Code', () => {
  assert.equal(formatKeyterms(['merge', 'pull request, PR', 'ação', 'merge']), 'merge,pull request PR,ao');
  assert.ok(formatKeyterms(Array.from({ length: 500 }, (_, i) => `termo${i}`)).length <= 1024);
});

test('pós-processamento plausível', () => {
  assert.ok(isPlausibleCorrection('fazer o merge do login', 'fazer o merge do plugin'));
  assert.ok(!isPlausibleCorrection('oi', 'Claro! Aqui está a transcrição corrigida do seu texto.'));
  assert.ok(!isPlausibleCorrection('texto', ''));
});

test('core: aplica dicionário, pós-processa sob demanda', async () => {
  const calls: ProviderCall[] = [];
  const fake: Provider = {
    id: 'chatgpt',
    label: 'fake',
    status: async () => ({ id: 'chatgpt', label: 'fake', ok: true }),
    transcribe: async (_a: NormalizedAudio, c: ProviderCall) => { calls.push(c); return 'fiz o merge do login'; },
  };
  const core = createVoiceCoreFrom([fake], {
    dictionary: ['deploy'],
    postprocessor: { correct: async (t) => `${t}.` },
  });
  const wav = encodeWav(tone(400));
  const r1 = await core.transcribe({ audio: wav, provider: 'chatgpt', dictionary: ['login => plugin'] });
  assert.equal(r1.text, 'fiz o merge do plugin');
  assert.equal(r1.raw, 'fiz o merge do login');
  assert.equal(r1.postprocessed, false);
  assert.equal(r1.language, 'pt-BR');
  assert.deepEqual(calls[0]!.terms.sort(), ['deploy', 'plugin']);
  const r2 = await core.transcribe({ audio: wav, provider: 'chatgpt', postprocess: true, language: 'en-US' });
  assert.equal(r2.text, 'fiz o merge do login.');
  assert.equal(r2.postprocessed, true);
  await assert.rejects(core.transcribe({ audio: wav, provider: 'claude' }), /indisponível/);
});

test('core: motor local nunca manda o texto para a correção na nuvem', async () => {
  let corrected = 0;
  const local: Provider = {
    id: 'local',
    label: 'local',
    status: async () => ({ id: 'local', label: 'local', ok: true }),
    transcribe: async () => 'texto sigiloso',
  };
  const core = createVoiceCoreFrom([local], { postprocessor: { correct: async (t) => { corrected++; return `${t}!`; } } });
  const r = await core.transcribe({ audio: encodeWav(tone(400)), provider: 'local', postprocess: true });
  assert.equal(r.text, 'texto sigiloso');
  assert.equal(r.postprocessed, false);
  assert.equal(corrected, 0);
});
