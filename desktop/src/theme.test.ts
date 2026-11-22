import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  derive, lerp, luminance, contrastRatio, bestOn, ensureContrast, resolveDark, appColors, isGlossy, lightVector, toOklab, fromOklab,
} from './theme.ts';

test('lerp em Oklab, como o Compose', () => {
  assert.equal(lerp('#000000', '#FFFFFF', 0), '#000000');
  assert.equal(lerp('#000000', '#FFFFFF', 1), '#FFFFFF');
  // Meio do caminho em Oklab: L = 0,5 → cinza #636363 (em sRGB seria #808080).
  assert.equal(lerp('#000000', '#FFFFFF', 0.5), '#636363');
  for (const c of ['#14213D', '#FFB224', '#7A4A24', '#DCE1E8']) assert.equal(fromOklab(toOklab(c)), c, `ida e volta ${c}`);
});

test('derivação escura, clara e com cor de tecla (Appearance.keyColors)', () => {
  const t = { mode: 'DARK' as const, accent: '#FFB224', base: '#14213D', finish: 'FLAT' as const };
  const d = derive(t, true);
  assert.equal(d.board, lerp('#000000', '#14213D', 0.7));
  assert.equal(d.key, lerp('#14213D', '#FFFFFF', 0.08));
  assert.equal(d.special, lerp('#000000', '#14213D', 0.95));
  assert.equal(d.label, '#E9EDF6');
  assert.equal(d.accentText, '#1A1300', 'âmbar é claro: texto escuro');
  assert.equal(d.sheen, 0.045);
  const l = derive(t, false);
  assert.equal(l.board, lerp('#FFFFFF', '#14213D', 0.12));
  assert.equal(l.label, '#101B33');
  assert.equal(l.sheen, 0);
  const k = derive({ ...t, key: '#F5C518' }, true);
  assert.equal(k.key, '#F5C518');
  assert.equal(k.special, lerp(d.board, '#F5C518', 0.55));
  assert.equal(k.label, '#101B33');
});

test('contraste: letras ≥ 4:1, dicas e microfone ≥ 3:1, em todos os acabamentos', () => {
  for (const finish of ['FLAT', 'LEATHER', 'METAL_BRUSHED', 'METAL_POLISHED', 'GLASS', 'GLASS_FROSTED', 'ACRYLIC']) {
    for (const base of ['#14213D', '#6E737B', '#DCE1E8', '#22103F']) {
      for (const dark of [true, false]) {
        const p = derive({ mode: 'SYSTEM', accent: '#22B07D', base, finish }, dark);
        assert.ok(contrastRatio(p.micTint, p.key) >= 3 - 1e-6, `${finish} ${base} mic`);
        assert.ok(contrastRatio(p.accentText, p.accent) >= 3, `${finish} ${base} enter`);
        if (finish === 'FLAT') {
          assert.ok(contrastRatio(p.label, p.key) >= 4, `${base} letra`); // cinza médio não chega a 4,5 com nenhuma das duas tintas
          assert.ok(contrastRatio(p.hint, p.key) >= 3 - 1e-6, `${base} dica`);
        }
      }
    }
  }
  assert.equal(ensureContrast('#777777', '#777777', 3, '#000000') !== '#777777', true);
  assert.equal(bestOn('#FFFFFF'), '#101B33');
});

test('texto e modo', () => {
  assert.ok(luminance('#FFFFFF') > 0.99 && luminance('#000000') === 0);
  assert.equal(bestOn('#16171A'), '#E9EDF6');
  assert.equal(resolveDark('SYSTEM', true), true);
  assert.equal(resolveDark('LIGHT', true), false);
  const a = appColors({ mode: 'DARK', accent: '#3D7BFF', base: '#14213D', finish: 'FLAT' }, true);
  assert.equal(a['--accent'], '#3D7BFF');
  assert.equal(a['--bg'], lerp('#000000', '#14213D', 0.62));
});

test('iluminação: vetor (sin a, −cos a) e acabamentos brilhantes', () => {
  const top = lightVector(0);
  assert.ok(Math.abs(top.x) < 1e-9 && top.y === -1 && top.py === 0);
  const tl = lightVector(315);
  assert.ok(tl.x < 0 && tl.y < 0, '315° = luz de cima à esquerda');
  assert.ok(Math.abs(lightVector(90).px - 100) < 1e-9);
  for (const f of ['LEATHER_GLOSS', 'ACRYLIC', 'METAL_BRUSHED', 'METAL_POLISHED', 'METAL_MATTE', 'GLASS_FROSTED', 'GLASS']) assert.ok(isGlossy(f), f);
  for (const f of ['FLAT', 'LEATHER', 'FABRIC', 'MATTE']) assert.ok(!isGlossy(f), f);
});
