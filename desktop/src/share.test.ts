import { test } from 'node:test';
import assert from 'node:assert/strict';
import { decodeThemeCode, encodeThemeCode, shareText } from './share.ts';

const FIN = ['FLAT', 'LEATHER', 'GLASS', 'METAL_BRUSHED'];

test('código dita-tema: ida e volta, com acento no nome', () => {
  const t = { mode: 'DARK' as const, accent: '#ffb224', base: '#7A4A24', finish: 'LEATHER', key: null };
  const code = encodeThemeCode('Caramelo à noite', t);
  assert.match(code, /^dita-tema:[A-Za-z0-9_-]+$/, 'base64 de URL sem "="');
  const back = decodeThemeCode(code, FIN)!;
  assert.equal(back.name, 'Caramelo à noite');
  assert.deepEqual(back.theme, { mode: 'DARK', accent: '#FFB224', base: '#7A4A24', finish: 'LEATHER', key: null });
});

test('lê o código do Android (mesmo JSON, base64 de URL) e o texto inteiro compartilhado', () => {
  // Gerado como no Android: JSONObject(v,name,mode,finish,accent,base,key) + Base64.getUrlEncoder().withoutPadding()
  const json = '{"v":1,"name":"Faixa Amarela","mode":"DARK","finish":"MATTE","accent":"#E11D2E","base":"#0E0E0E","key":"#F5C518"}';
  const code = 'dita-tema:' + Buffer.from(json).toString('base64url');
  const msg = `Tema “Faixa Amarela” do teclado Dita. Abra o Dita > Aparência > Importar e cole:\n${code}`;
  const r = decodeThemeCode(msg, [...FIN, 'MATTE'])!;
  assert.equal(r.theme.key, '#F5C518');
  assert.equal(r.theme.finish, 'MATTE');
  assert.ok(shareText('X', r.theme).endsWith(encodeThemeCode('X', r.theme)));
});

test('rejeita o que não é tema e corrige o que não conhece', () => {
  assert.equal(decodeThemeCode('olá', FIN), null);
  assert.equal(decodeThemeCode('dita-tema:!!!', FIN), null);
  assert.equal(decodeThemeCode('dita-tema:' + Buffer.from('{"accent":"azul"}').toString('base64url'), FIN), null);
  const odd = decodeThemeCode('dita-tema:' + Buffer.from('{"accent":"#000000","base":"#FFFFFF","mode":"X","finish":"OURO","name":"' + 'n'.repeat(80) + '"}').toString('base64url'), FIN)!;
  assert.equal(odd.theme.mode, 'SYSTEM');
  assert.equal(odd.theme.finish, 'FLAT');
  assert.equal(odd.name.length, 40);
});
