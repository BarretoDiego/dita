import { test } from 'node:test';
import assert from 'node:assert/strict';
import {
  derive, lerp, luminance, contrastRatio, bestOn, ensureContrast, resolveDark, appColors, isGlossy, lightVector, toOklab, fromOklab,
  materialWorst, worstContrast, over, brandColors,
} from './theme.ts';
import { extremes, shadeAt } from './material.ts';
import themesFile from '../../shared/themes.json' with { type: 'json' };

const PRESETS = (themesFile as { presets: { id: string; mode: 'SYSTEM' | 'LIGHT' | 'DARK'; accent: string; base: string; key?: string; finish: string }[] }).presets;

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
        // Cromo: a cor lisa da tecla não é o que se vê (o espelho é bem mais escuro, e o texto vira papel); o microfone
        // usa a mesma conta do Android (contra a cor lisa), então só os outros acabamentos conferem aqui.
        if (finish !== 'METAL_POLISHED') assert.ok(contrastRatio(p.micTint, p.key) >= 3 - 1e-6, `${finish} ${base} mic`);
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

test('material na CPU: liso é a própria cor; couro tem dobras; vidro compõe sobre o fundo', () => {
  const flat = extremes({ mode: 0, color: '#336699', board: '#000000', dark: false, isKey: true, light: [-0.7, -0.7] });
  assert.equal(flat.darkest, '#336699');
  assert.equal(flat.lightest, '#336699');
  const leather = extremes({ mode: 1, color: '#7A4A24', board: '#000000', dark: true, isKey: true, light: [-0.7, -0.7] });
  assert.ok(luminance(leather.lightest) > luminance(leather.darkest) * 1.3, 'couro varia');
  const glass = shadeAt(16, 19, { w: 32.4, h: 38.5, radius: 9, base: [0.2, 0.2, 0.3], dark: true, mode: 3, isKey: true, light: [-0.7, -0.7] });
  assert.equal(glass.a, 0.8);
});

test('contraste contra o pior pixel do material, em todos os temas prontos (claro e escuro)', () => {
  const report: string[] = [];
  for (const t of PRESETS) {
    for (const dark of [true, false]) {
      const theme = { ...t, mode: t.mode, key: t.key ?? null };
      const p = derive(theme, dark);
      const w = materialWorst(theme, dark);
      const label = worstContrast(p.label, w.key);
      const hint = worstContrast(p.hint, w.key);
      const space = Math.min(...w.key.map((b) => contrastRatio(over(p.label, b, p.spaceAlpha), b)));
      const onBoardHint = worstContrast(p.onBoardHint, w.board);
      const onBoard = worstContrast(p.onBoard, w.board);
      report.push(`${t.id}/${dark ? 'escuro' : 'claro'}: letra ${label.toFixed(2)} dica ${hint.toFixed(2)} espaço ${space.toFixed(2)} (α ${p.spaceAlpha}) barra ${onBoardHint.toFixed(2)}`);
      // Letras são texto grande (≥ 18 pt): 3:1. O metal polido (espelho) não chega com cor nenhuma: usa sombra no texto.
      if (t.finish !== 'METAL_POLISHED') assert.ok(label >= 3, `${t.id} letra ${label}`);
      // Dica: 3:1 sempre que a própria cor das letras chega lá (a dica nunca fica pior que a letra).
      assert.ok(hint >= Math.min(3, label) - 1e-6, `${t.id} dica ${hint} < ${Math.min(3, label)}`);
      // "Português": 4,5:1 com opacidade 0,72 ou mais; se nem a cor cheia chega, fica cheia.
      if (label >= 4.5) assert.ok(space >= 4.5 - 1e-6, `${t.id} espaço ${space}`);
      else assert.equal(p.spaceAlpha, 1, `${t.id}: cor cheia quando 4,5 não dá`);
      assert.ok(p.spaceAlpha >= 0.72 && p.spaceAlpha <= 1);
      assert.ok(onBoardHint >= Math.min(3, onBoard) - 1e-6, `${t.id} barra ${onBoardHint}`);
    }
  }
  console.log(report.join('\n'));
});

test('logo: cursor com 3:1 sobre a base, ondas na cor das teclas só quando contrastam', () => {
  for (const t of PRESETS) {
    const b = brandColors({ ...t, key: t.key ?? null });
    assert.ok(contrastRatio(b.cursor, b.base) >= 3 - 1e-6, `${t.id} cursor`);
    assert.ok(contrastRatio(b.wave, b.base) >= 3 - 1e-6, `${t.id} ondas`);
  }
  assert.equal(brandColors({ mode: 'DARK', accent: '#FFB224', base: '#0E0E0E', key: '#F5C518', finish: 'MATTE' }).wave, '#F5C518');
  assert.equal(brandColors({ mode: 'DARK', accent: '#FFB224', base: '#F3E6CC', key: '#F3E6CC', finish: 'MATTE' }).wave, '#14213D');
});

test('destaque suave: texto com 4,5:1 em qualquer tema (inclusive personalizados claros)', () => {
  for (const accent of ['#FFB224', '#3D7BFF', '#22B07D', '#14B3C2', '#F05A8D', '#8B5CF6', '#EF4444', '#C7CDD8', '#FFFF00', '#00FFFF']) {
    for (const base of ['#14213D', '#DCE1E8', '#B89F7B', '#FFFFFF']) {
      for (const dark of [true, false]) {
        const a = appColors({ mode: 'SYSTEM', accent, base, finish: 'FLAT' }, dark);
        assert.ok(contrastRatio(a['--on-accent-soft']!, a['--accent-soft']!) >= 4.5 - 1e-6, `${accent} ${base} ${dark}`);
      }
    }
  }
});
