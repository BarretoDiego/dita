// Paridade do shader de materiais: os números do MATERIAL_AGSL (Android, lido do Kotlin) têm que ser os mesmos
// do GLSL da prévia (preview.ts) e, por tabela, do porte em TypeScript que mede o contraste (material.ts).
// Compara, bloco a bloco ("isMode(N)"), a sequência de literais numéricos; mudou um número num lado, falha aqui.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { readFileSync, existsSync } from 'node:fs';

const KT = new URL('../../android/app/src/main/java/dev/barreto/voicekeyboard/Appearance.kt', import.meta.url);
const PREVIEW = new URL('./preview.ts', import.meta.url);
const MATERIAL = new URL('./material.ts', import.meta.url);

/** Texto do MATERIAL_AGSL (entre as aspas triplas) e do FRAG (entre as crases). */
const agsl = (s: string) => s.split('private const val MATERIAL_AGSL = """')[1]?.split('"""')[0] ?? '';
const glsl = (s: string) => s.split('const FRAG = `')[1]?.split('`;')[0] ?? '';

const noComments = (s: string) => s.replace(/\/\*[\s\S]*?\*\//g, '').replace(/\/\/.*$/gm, '');
const nums = (s: string) => (noComments(s).match(/(?<![\w.])\d+\.\d+|(?<![\w.])\d+(?![\w.])/g) ?? []).map((n) => Number(n));

/** Blocos de cada modo (isMode(N.0) ... até o próximo isMode ou o fim do main). */
const modeBlocks = (shader: string): Map<number, string> => {
  const body = noComments(shader);
  const out = new Map<number, string>();
  const re = /isMode\((\d+)(?:\.0)?\)/g;
  const marks: { mode: number; at: number }[] = [];
  for (let m = re.exec(body); m; m = re.exec(body)) marks.push({ mode: Number(m[1]), at: m.index });
  const end = body.search(/c = clamp\(c, 0\.0, 1\.0\);/);
  marks.forEach((m, i) => out.set(m.mode, body.slice(m.at, marks[i + 1]?.at ?? (end > 0 ? end : body.length))));
  return out;
};

// Linhas de estado do bloco, sem a chamada de função do modo (a assinatura difere entre AGSL e GLSL).
// O AGSL escreve o quadrado como pow(x, 2.0); o GLSL da prévia, como q * q: o 2.0 do pow não conta.
const dropPow2 = (s: string) => {
  let out = '', i = 0;
  for (let at = s.indexOf('pow(', i); at >= 0; at = s.indexOf('pow(', i)) {
    let depth = 0, j = at + 3, comma = -1;
    for (; j < s.length; j++) {
      if (s[j] === '(') depth++;
      else if (s[j] === ')' && --depth === 0) break;
      else if (s[j] === ',' && depth === 1) comma = j;
    }
    const exp = comma > 0 ? s.slice(comma + 1, j).trim() : '';
    out += s.slice(i, exp === '2.0' ? comma : j + 1);
    i = exp === '2.0' ? j : j + 1;
  }
  return out + s.slice(i);
};
const comparable = (block: string) => nums(dropPow2(block.replace(/leather\([^)]*\)/g, 'leather()')));

test('shader do desktop: mesmos números do MATERIAL_AGSL do Android, modo a modo', { skip: !existsSync(KT) && 'sem o código do Android' }, () => {
  const a = modeBlocks(agsl(readFileSync(KT, 'utf8')));
  const g = modeBlocks(glsl(readFileSync(PREVIEW, 'utf8')));
  assert.ok(a.size >= 10, `achou ${a.size} modos no AGSL`);
  // O desktop tem a mais só o modo 0 (liso, com o brilho "sheen"), que no Android é desenhado em Compose.
  assert.deepEqual([...g.keys()].filter((k) => k !== 0).sort((x, y) => x - y), [...a.keys()].sort((x, y) => x - y), 'mesmos modos');
  for (const [mode, block] of a) assert.deepEqual(comparable(g.get(mode)!), comparable(block), `modo ${mode}: números do GLSL ≠ AGSL`);
});

test('shader do desktop: funções auxiliares (leather, spot, rimLight) com os mesmos números do AGSL', { skip: !existsSync(KT) && 'sem o código do Android' }, () => {
  const head = (s: string) => s.slice(0, s.search(/isMode\(\d/ ) > 0 ? s.search(/half4 main|void main\(\)/) : s.length);
  const a = nums(head(agsl(readFileSync(KT, 'utf8'))).split(/uniform[^;]*;/).join(''));
  const g = nums(head(glsl(readFileSync(PREVIEW, 'utf8'))));
  // O GLSL tem declarações a mais (precision, varyings); compara os literais que o AGSL tem, na ordem em que ele os usa.
  let at = 0;
  for (const n of a) {
    const i = g.indexOf(n, at);
    assert.ok(i >= 0, `literal ${n} do AGSL não aparece (na ordem) no GLSL`);
    at = i + 1;
  }
});

test('porte em TypeScript (material.ts): cada modo traz os literais do bloco GLSL', () => {
  const g = modeBlocks(glsl(readFileSync(PREVIEW, 'utf8')));
  const ts = readFileSync(MATERIAL, 'utf8');
  const tsBlocks = new Map<number, string>();
  const re = /isMode\((\d+)\)/g;
  const marks: { mode: number; at: number }[] = [];
  for (let m = re.exec(ts); m; m = re.exec(ts)) marks.push({ mode: Number(m[1]), at: m.index });
  const end = ts.indexOf('return { c: [clamp01');
  marks.forEach((m, i) => tsBlocks.set(m.mode, ts.slice(m.at, marks[i + 1]?.at ?? end)));
  for (const [mode, block] of g) {
    // Os literais do GLSL (menos 0, 1 e 2 de índices e 0,5 de centro, que o TS escreve de outro jeito) estão no TS.
    const have = new Set(nums(tsBlocks.get(mode) ?? ''));
    const miss = [...new Set(nums(block))].filter((n) => !have.has(n) && ![0, 1, 2, 0.5].includes(n));
    assert.deepEqual(miss, [], `modo ${mode}: números do GLSL ausentes no material.ts`);
  }
});
