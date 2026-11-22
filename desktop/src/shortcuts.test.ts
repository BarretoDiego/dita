// Atalhos: paridade com o Android (Shortcuts.kt é a fonte da verdade) e com o relay, e a lógica de
// ligar, fixar, reordenar e mesclar.
import { test } from 'node:test';
import assert from 'node:assert/strict';
import { existsSync, readFileSync } from 'node:fs';
import {
  DEFAULT_SHORTCUTS, MAX_ENABLED, MAX_ID, MAX_PINNED, SHORTCUTS,
  canPin, fromProfile, isDefault, mergeShortcuts, move, normalize, panel, prefsOf, resetToDefault,
  setEnabled, setPinned, settingsOrder, shortcutsSummary, strip,
} from './shortcuts.ts';
import type { ShortcutPrefs } from './shortcuts.ts';
import { SHORTCUT_ICONS } from './shortcut-icons.ts';

const KT = new URL('../../android/app/src/main/java/dev/barreto/voicekeyboard/Shortcuts.kt', import.meta.url);
const PANEL_KT = new URL('../../android/app/src/main/java/dev/barreto/voicekeyboard/ShortcutsPanel.kt', import.meta.url);
const RELAY = new URL('../../relay/src/core/profile.ts', import.meta.url);
const noAndroid = !existsSync(KT) && 'sem o código do Android';

/** Entradas do enum ShortcutId: NOME("wire", "rótulo", "título", "detalhe"). */
const ktEntries = (kt: string) => {
  const body = kt.split('enum class ShortcutId')[1]!.split('companion object')[0]!;
  return [...body.matchAll(/^\s*([A-Z_]+)\("([^"]*)",\s*"([^"]*)",\s*"([^"]*)",\s*"([^"]*)"\),?\s*$/gm)]
    .map(([, name, id, label, title, detail]) => ({ name: name!, id: id!, label: label!, title: title!, detail: detail! }));
};
const ktConst = (kt: string, name: string) => Number(new RegExp(`const val ${name} = (\\d+)`).exec(kt)?.[1]);

test('catálogo: mesmos ids, ordem, rótulos, títulos e detalhes do ShortcutId (Android)', { skip: noAndroid }, () => {
  const kt = ktEntries(readFileSync(KT, 'utf8'));
  assert.ok(kt.length >= 18, `achou ${kt.length} atalhos no Kotlin`);
  assert.deepEqual(SHORTCUTS.map(({ id, label, title, detail }) => ({ id, label, title, detail })), kt.map(({ id, label, title, detail }) => ({ id, label, title, detail })));
});

test('padrão e limites iguais ao Shortcuts.kt (até 4 fixos, 64 ligados, id de até 32)', { skip: noAndroid }, () => {
  const src = readFileSync(KT, 'utf8');
  assert.equal(MAX_PINNED, ktConst(src, 'MAX_PINNED'));
  assert.equal(MAX_ID, ktConst(src, 'MAX_ID'));
  assert.equal(MAX_ENABLED, ktConst(src, 'MAX_ENABLED'));
  const wire = new Map(ktEntries(src).map((e) => [e.name, e.id]));
  const def = /val DEFAULT = ShortcutPrefs\(([\s\S]*?)\n {4}\)/.exec(src)?.[1] ?? '';
  assert.match(def, /enabled = ShortcutId\.entries\.map/, 'padrão: todos ligados, na ordem do catálogo');
  assert.deepEqual([...DEFAULT_SHORTCUTS.enabled], ktEntries(src).map((e) => e.id));
  const pinned = /pinned = listOf\(([^)]*)\)/.exec(def)?.[1]?.split(',').map((s) => wire.get(s.trim().replace('ShortcutId.', '')));
  assert.deepEqual([...DEFAULT_SHORTCUTS.pinned], pinned);
  const re = /private val ID = Regex\("(.+)"\)/.exec(src)?.[1];
  assert.equal(re, '^[A-Za-z][A-Za-z0-9_]{0,31}$');
});

test('todo atalho tem ícone, e o Android desenha cada um (shortcutIcon)', () => {
  for (const s of SHORTCUTS) assert.ok(SHORTCUT_ICONS[s.id], `sem ícone para ${s.id}`);
  assert.deepEqual(Object.keys(SHORTCUT_ICONS).sort(), SHORTCUTS.map((s) => s.id).sort(), 'ícone sobrando');
  if (!existsSync(PANEL_KT)) return;
  const names = [...readFileSync(PANEL_KT, 'utf8').matchAll(/ShortcutId\.([A-Z_]+) -> Icons\./g)].map((m) => m[1]);
  const wire = new Map(ktEntries(readFileSync(KT, 'utf8')).map((e) => [e.name, e.id]));
  assert.deepEqual(names.map((n) => wire.get(n!)).sort(), SHORTCUTS.map((s) => s.id).sort());
});

test('relay conhece os mesmos atalhos e o mesmo limite da barra', { skip: !existsSync(RELAY) && 'sem o relay' }, () => {
  const src = readFileSync(RELAY, 'utf8');
  const list = /export const SHORTCUTS = \[([\s\S]*?)\];/.exec(src)?.[1] ?? '';
  assert.deepEqual([...list.matchAll(/'([^']+)'/g)].map((m) => m[1]), SHORTCUTS.map((s) => s.id));
  assert.equal(Number(/MAX_PINNED_SHORTCUTS = (\d+)/.exec(src)?.[1]), MAX_PINNED);
});

// ---------- lógica (os mesmos casos do ShortcutsTest do Android) ----------

const P = (enabled: string[], pinned: string[] = []): ShortcutPrefs => ({ enabled, pinned });

test('normalize: tira repetidos e inválidos, fixos só entre ligados, na ordem deles, no máximo 4', () => {
  assert.deepEqual(normalize(['paste', 'paste', '9bad', 'x'.repeat(33), 'copy', 'cut', 'undo', 'redo'], ['redo', 'undo', 'cut', 'copy', 'paste', 'camera']),
    P(['paste', 'copy', 'cut', 'undo', 'redo'], ['paste', 'copy', 'cut', 'undo']));
  assert.equal(normalize(Array.from({ length: 80 }, (_, i) => `id${i}`), []).enabled.length, MAX_ENABLED);
});

test('fromProfile: perfil inválido ou ausente → null (usa o padrão); pinned é opcional', () => {
  assert.equal(fromProfile(undefined), null);
  assert.equal(fromProfile({ pinned: [] }), null);
  assert.equal(fromProfile({ enabled: ['paste', 3] }), null);
  assert.equal(fromProfile({ enabled: ['paste'], pinned: 'paste' }), null);
  assert.deepEqual(fromProfile({ enabled: ['copy', 'paste'] }), P(['copy', 'paste']));
  assert.deepEqual(prefsOf(null), { enabled: [...DEFAULT_SHORTCUTS.enabled], pinned: [...DEFAULT_SHORTCUTS.pinned] });
});

test('ligar e desligar: desligar tira da barra; ligar põe no fim', () => {
  let p = P(['paste', 'copy'], ['paste']);
  p = setEnabled(p, 'paste', false);
  assert.deepEqual(p, P(['copy']));
  p = setEnabled(p, 'paste', true);
  assert.deepEqual(p, P(['copy', 'paste']), 'volta ligado, mas fora da barra');
  assert.deepEqual(setEnabled(p, 'paste', true), p, 'ligar de novo não repete');
});

test('fixar: liga o atalho, respeita a ordem dos ligados e para em 4', () => {
  let p = P(['paste', 'copy', 'cut', 'undo'], []);
  p = setPinned(p, 'camera', true);
  assert.deepEqual(p, P(['paste', 'copy', 'cut', 'undo', 'camera'], ['camera']), 'fixar um desligado liga');
  p = setPinned(setPinned(setPinned(p, 'cut', true), 'paste', true), 'undo', true);
  assert.deepEqual(p.pinned, ['paste', 'cut', 'undo', 'camera'], 'na ordem dos ligados');
  assert.equal(canPin(p), false);
  assert.deepEqual(setPinned(p, 'copy', true), p, 'barra cheia: não muda nada');
  p = setPinned(p, 'cut', false);
  assert.deepEqual(p.pinned, ['paste', 'undo', 'camera']);
  assert.equal(canPin(p), true);
});

test('mover: índices na lista de ligados conhecidos; desconhecidos ficam no fim; fixos acompanham', () => {
  const p = P(['paste', 'futuro', 'copy', 'cut'], ['cut', 'paste']);
  const m = move(p, 2, 0);
  assert.deepEqual(m, P(['cut', 'paste', 'copy', 'futuro'], ['cut', 'paste']));
  assert.deepEqual(move(p, 0, 9), normalize(p.enabled, p.pinned), 'fora da lista: nada muda');
  assert.deepEqual(move(p, 1, 1), normalize(p.enabled, p.pinned));
  assert.deepEqual(strip(m), ['cut', 'paste'], 'a barra segue a nova ordem');
  assert.deepEqual(panel(m), ['cut', 'paste', 'copy'], 'o painel não mostra o desconhecido');
});

test('ordem da tela: ligados na ordem escolhida, depois os desligados na ordem do catálogo', () => {
  const order = settingsOrder(P(['undo', 'paste', 'futuro']));
  assert.deepEqual(order.slice(0, 3), ['undo', 'paste', 'clipboard']);
  assert.equal(order.length, SHORTCUTS.length);
  assert.ok(!order.includes('futuro'));
});

test('barra e painel respeitam o campo: senha esconde câmera e copiados; Bitwarden só instalado', () => {
  const p = P(['paste', 'clipboard', 'camera', 'bitwarden'], ['paste', 'clipboard', 'camera', 'bitwarden']);
  assert.deepEqual(strip(p, { secret: true }), ['paste']);
  assert.deepEqual(strip(p, { bitwardenInstalled: true }), ['paste', 'clipboard', 'camera', 'bitwarden']);
  assert.deepEqual(panel(p), ['paste', 'clipboard', 'camera']);
});

test('voltar ao padrão guarda os ids que esta versão não conhece', () => {
  const p = resetToDefault(P(['futuro', 'copy'], ['copy', 'futuro']));
  assert.deepEqual(p.enabled, [...DEFAULT_SHORTCUTS.enabled, 'futuro']);
  assert.deepEqual(p.pinned, [...DEFAULT_SHORTCUTS.pinned]);
  assert.ok(isDefault(p), 'o desconhecido não conta para "é o padrão"');
  assert.ok(!isDefault(move(p, 0, 1)));
});

test('mesclar: a ordem e os fixos daqui ganham; desconhecidos do outro lado continuam (409 ou perfil novo)', () => {
  const remote = { enabled: ['paste', 'copy', 'novo', 'futuro'], pinned: ['paste', 'novo'] };
  const local = { enabled: ['copy', 'paste', 'futuro'], pinned: ['copy'] };
  assert.deepEqual(mergeShortcuts(remote, local), P(['copy', 'paste', 'futuro', 'novo'], ['copy', 'novo']));
  // Sem campo válido do outro lado: fica o daqui. Sem o daqui: padrão + desconhecidos de lá.
  assert.deepEqual(mergeShortcuts(undefined, local), P(['copy', 'paste', 'futuro'], ['copy']));
  assert.deepEqual(mergeShortcuts({ enabled: 'x' }, local), P(['copy', 'paste', 'futuro'], ['copy']));
  // Barra cheia aqui: o fixo desconhecido de lá não empurra os daqui para fora.
  const full = { enabled: ['paste', 'copy', 'cut', 'undo'], pinned: ['paste', 'copy', 'cut', 'undo'] };
  assert.deepEqual(mergeShortcuts(remote, full).pinned, ['paste', 'copy', 'cut', 'undo']);
});

test('resumo como no Android', () => {
  assert.equal(shortcutsSummary(P([])), 'Nenhum ligado');
  assert.equal(shortcutsSummary(P(['paste', 'futuro'])), '1 ligado, nenhum na barra');
  assert.equal(shortcutsSummary(prefsOf(undefined)), `${SHORTCUTS.length} ligados, 3 na barra`);
});
