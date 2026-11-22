import { test } from 'node:test';
import assert from 'node:assert/strict';
import { derive, lerp, luminance, textOn, resolveDark, appColors, isGlossy, lightVector } from './theme.ts';

test('lerp em sRGB', () => {
  assert.equal(lerp('#000000', '#FFFFFF', 0.5), '#808080');
  assert.equal(lerp('#000000', '#14213D', 0.7), '#0E172B');
  assert.equal(lerp('#14213D', '#FFFFFF', 0.08), '#27334D');
});

test('derivação escura, clara e com cor de tecla', () => {
  const t = { mode: 'DARK' as const, accent: '#FFB224', base: '#14213D', finish: 'FLAT' as const };
  const d = derive(t, true);
  assert.equal(d.board, '#0E172B');
  assert.equal(d.key, '#27334D');
  assert.equal(d.special, lerp('#000000', '#14213D', 0.95));
  assert.equal(d.keyText, '#E9EDF6');
  assert.equal(d.accentText, '#101B33', 'âmbar é claro: texto escuro');
  const l = derive(t, false);
  assert.equal(l.board, lerp('#FFFFFF', '#14213D', 0.12));
  assert.equal(l.key, lerp('#FFFFFF', '#14213D', 0.015));
  assert.equal(l.keyText, '#101B33');
  const k = derive({ ...t, key: '#F5C518' }, true);
  assert.equal(k.key, '#F5C518');
  assert.equal(k.special, lerp(d.board, '#F5C518', 0.55));
  assert.equal(k.keyText, '#101B33');
});

test('texto e modo', () => {
  assert.ok(luminance('#FFFFFF') > 0.99 && luminance('#000000') === 0);
  assert.equal(textOn('#16171A'), '#E9EDF6');
  assert.equal(resolveDark('SYSTEM', true), true);
  assert.equal(resolveDark('LIGHT', true), false);
  assert.equal(appColors({ mode: 'DARK', accent: '#3D7BFF', base: '#14213D', finish: 'FLAT' }, true)['--accent'], '#3D7BFF');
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
