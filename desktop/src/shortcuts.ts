// Atalhos do teclado: catálogo, regras e a escolha do usuário (quais ligados, em que ordem, quais ficam na
// barra). Espelho de Shortcuts.kt (Android); o teste de paridade (shortcuts.test.ts) lê o Kotlin e confere
// ids, rótulos, padrões e limites. Lógica pura, sem DOM: os testes rodam no node.
//
// No perfil sincronizado: `shortcuts: { enabled: [ids na ordem do painel], pinned: [ids na barra],
// off: [ids desligados de propósito] }`. Um id do catálogo fora de enabled e de off é novo (chegou numa
// atualização) e entra ligado na leitura (`restore`). Perfil sem `off` é de antes dele: desligados são os
// de LEGACY fora de enabled. Ids desconhecidos (de versões mais novas do app) ficam guardados, mas não aparecem.

export interface ShortcutDef {
  id: string;
  /** Rótulo curto do quadradinho no painel. */
  label: string;
  /** Nome nas configurações (pode ser mais longo que o rótulo). */
  title: string;
  detail: string;
}

/** Mesma ordem do enum ShortcutId: é a ordem do padrão e a dos desligados na tela. */
export const SHORTCUTS: readonly ShortcutDef[] = [
  { id: 'paste', label: 'Colar', title: 'Colar', detail: 'O que está copiado agora' },
  { id: 'clipboard', label: 'Copiados', title: 'Copiados', detail: 'O que você copiou na última hora' },
  { id: 'sendclip', label: 'Enviar ao PC', title: 'Enviar ao computador', detail: 'Manda o que está copiado para o computador' },
  { id: 'rewrite', label: 'Reescrever', title: 'Reescrever mensagem', detail: 'Muda o tom com o agente escolhido' },
  { id: 'search', label: 'Buscar', title: 'Buscar e compartilhar', detail: 'Google, YouTube e música: toque para colar o link' },
  { id: 'copy', label: 'Copiar', title: 'Copiar', detail: 'O texto selecionado' },
  { id: 'cut', label: 'Recortar', title: 'Recortar', detail: 'Copia e apaga a seleção' },
  { id: 'selectAll', label: 'Selecionar tudo', title: 'Selecionar tudo', detail: 'Todo o texto do campo' },
  { id: 'undo', label: 'Desfazer', title: 'Desfazer', detail: 'Volta a última edição' },
  { id: 'redo', label: 'Refazer', title: 'Refazer', detail: 'Refaz o que foi desfeito' },
  { id: 'cursor', label: 'Cursor', title: 'Mover o cursor', detail: 'Setas, início, fim e seleção' },
  { id: 'camera', label: 'Câmera', title: 'Câmera', detail: 'Tira uma foto e envia como imagem' },
  { id: 'gallery', label: 'Galeria', title: 'Galeria', detail: 'Envia uma foto ou GIF do celular' },
  { id: 'scanText', label: 'Ler texto', title: 'Ler texto de foto', detail: 'Fotografa e escreve o texto (no celular)' },
  { id: 'scanQr', label: 'Ler QR', title: 'Ler QR ou código de barras', detail: 'Escreve o conteúdo do código' },
  { id: 'dictation', label: 'Ditar', title: 'Ditar', detail: 'Abre o ditado já ouvindo' },
  { id: 'emoji', label: 'Emojis', title: 'Emojis', detail: 'Abre os emojis' },
  { id: 'stickers', label: 'Figurinhas', title: 'Figurinhas', detail: 'Abre suas figurinhas' },
  { id: 'bitwarden', label: 'Abrir cofre', title: 'Abrir cofre', detail: 'Abre o aplicativo Bitwarden' },
  { id: 'switchKeyboard', label: 'Trocar teclado', title: 'Trocar de teclado', detail: 'Volta ao teclado anterior' },
  { id: 'settings', label: 'Ajustes', title: 'Configurações do Dita', detail: 'Abre as configurações' },
];

/** Até 4 atalhos na barra, quando não há palavras sugeridas. */
export const MAX_PINNED = 4;
/** Mesmos limites do relay. */
export const MAX_ID = 32;
export const MAX_ENABLED = 64;
const ID = /^[A-Za-z][A-Za-z0-9_]{0,31}$/;

export interface ShortcutPrefs { enabled: string[]; pinned: string[]; off: string[] }

/** O que o campo e o aparelho permitem (o mesmo ShortcutContext do Android). */
export interface ShortcutContext { rewrite?: boolean; secret?: boolean; voice?: boolean; emoji?: boolean; bitwardenInstalled?: boolean }

const BY_ID = new Map(SHORTCUTS.map((s) => [s.id, s]));
export const shortcutDef = (id: string): ShortcutDef | undefined => BY_ID.get(id);
export const isKnown = (id: string) => BY_ID.has(id);
export const validId = (s: unknown): s is string => typeof s === 'string' && s.length <= MAX_ID && ID.test(s);

export const DEFAULT_SHORTCUTS: Readonly<ShortcutPrefs> = Object.freeze({
  enabled: SHORTCUTS.map((s) => s.id),
  pinned: ['paste', 'clipboard', 'camera'],
  off: [],
});

/**
 * Ids que existiam antes de guardarmos `off` (o mesmo Shortcuts.LEGACY do Android). Num perfil sem `off`, o
 * que não está ligado desta lista foi desligado pela pessoa; o resto do catálogo é novo. Lista fixa.
 */
export const LEGACY: readonly string[] = Object.freeze([
  'paste', 'clipboard', 'copy', 'cut', 'selectAll', 'undo', 'redo', 'cursor', 'camera', 'gallery',
  'scanText', 'scanQr', 'dictation', 'emoji', 'stickers', 'bitwarden', 'switchKeyboard', 'settings',
]);

const uniq = (a: string[]) => [...new Set(a)];

/**
 * Forma canônica: ids válidos sem repetir, no máximo MAX_ENABLED; fixos só entre os ligados, na ordem
 * dos ligados, no máximo MAX_PINNED no total (o relay recusa mais que isso); desligados válidos sem
 * repetir, fora dos ligados, no máximo MAX_ENABLED.
 */
export const normalize = (enabled: readonly string[], pinned: readonly string[], off: readonly string[] = []): ShortcutPrefs => {
  const e = uniq(enabled.filter(validId)).slice(0, MAX_ENABLED);
  const want = new Set(pinned);
  const on = new Set(e);
  return {
    enabled: e,
    pinned: e.filter((id) => want.has(id)).slice(0, MAX_PINNED),
    off: uniq(off.filter((id) => validId(id) && !on.has(id))).slice(0, MAX_ENABLED),
  };
};
const norm = (p: ShortcutPrefs) => normalize(p.enabled, p.pinned, p.off ?? []);

/**
 * Leitura do que foi guardado. Sem `off` (perfil antigo): desligados são os de LEGACY fora dos ligados.
 * Depois, cada id do catálogo que não está ligado nem desligado é novo: entra ligado (não fixado), logo
 * depois do id que o precede no catálogo, ou no fim se esse não estiver ligado.
 */
export const restore = (enabled: readonly string[], pinned: readonly string[], off: readonly string[] | undefined): ShortcutPrefs => {
  const n = normalize(enabled, pinned, off ?? LEGACY.filter((id) => !enabled.includes(id)));
  const e = [...n.enabled];
  const o = new Set(n.off);
  SHORTCUTS.forEach(({ id }, i) => {
    if (e.includes(id) || o.has(id)) return;
    const at = i > 0 ? e.indexOf(SHORTCUTS[i - 1]!.id) : -1;
    if (at >= 0) e.splice(at + 1, 0, id); else e.push(id);
  });
  return normalize(e, n.pinned, n.off);
};

/** O que veio do perfil; inválido (ou ausente) devolve null e quem chama usa o padrão. */
export const fromProfile = (v: unknown): ShortcutPrefs | null => {
  if (!v || typeof v !== 'object' || Array.isArray(v)) return null;
  const o = v as Record<string, unknown>;
  const strings = (a: unknown): string[] | null => (Array.isArray(a) && a.every((x) => typeof x === 'string') ? a as string[] : null);
  const e = strings(o.enabled);
  const p = o.pinned === undefined ? [] : strings(o.pinned);
  const off = o.off === undefined ? undefined : strings(o.off);
  return e && p && off !== null ? restore(e, p, off) : null;
};
export const prefsOf = (v: unknown): ShortcutPrefs => fromProfile(v) ?? structuredClone({ ...DEFAULT_SHORTCUTS });

export const enabledKnown = (p: ShortcutPrefs) => p.enabled.filter(isKnown);
export const pinnedKnown = (p: ShortcutPrefs) => norm(p).pinned.filter(isKnown);
export const isEnabled = (p: ShortcutPrefs, id: string) => p.enabled.includes(id);
export const isPinned = (p: ShortcutPrefs, id: string) => p.pinned.includes(id);

export const canPin = (p: ShortcutPrefs) => pinnedKnown(p).length < MAX_PINNED;

/** Desligar tira da barra e guarda em `off`; ligar põe no fim e tira de lá. */
export const setEnabled = (p: ShortcutPrefs, id: string, on: boolean): ShortcutPrefs => {
  const off = p.off ?? [];
  if (on) return normalize(p.enabled.includes(id) ? p.enabled : [...p.enabled, id], p.pinned, off.filter((x) => x !== id));
  return normalize(p.enabled.filter((x) => x !== id), p.pinned.filter((x) => x !== id), off.includes(id) ? off : [...off, id]);
};

/** Fixa ou solta da barra. Fixar liga o atalho; com a barra cheia, não muda nada. */
export const setPinned = (p: ShortcutPrefs, id: string, on: boolean): ShortcutPrefs => {
  const off = p.off ?? [];
  if (!on) return normalize(p.enabled, p.pinned.filter((x) => x !== id), off);
  if (p.pinned.includes(id) || !canPin(p)) return norm(p);
  const e = p.enabled.includes(id) ? p.enabled : [...p.enabled, id];
  return normalize(e, [...p.pinned, id], off.filter((x) => x !== id));
};

/**
 * Move um atalho ligado de `from` para `to` (índices na lista de ligados conhecidos, como na tela).
 * Ids desconhecidos ficam no fim, na ordem em que estavam.
 */
export const move = (p: ShortcutPrefs, from: number, to: number): ShortcutPrefs => {
  const known = enabledKnown(p);
  const ok = (i: number) => Number.isInteger(i) && i >= 0 && i < known.length;
  if (!ok(from) || !ok(to) || from === to) return norm(p);
  const [item] = known.splice(from, 1);
  known.splice(to, 0, item!);
  return normalize([...known, ...p.enabled.filter((id) => !isKnown(id))], p.pinned, p.off ?? []);
};

/** Ordem da tela: ligados na ordem escolhida, depois os desligados na ordem do catálogo. */
export const settingsOrder = (p: ShortcutPrefs): string[] =>
  [...enabledKnown(p), ...SHORTCUTS.map((s) => s.id).filter((id) => !p.enabled.includes(id))];

/** O campo e o aparelho permitem este atalho agora? */
export const available = (id: string, c: ShortcutContext = {}): boolean => {
  const secret = !!c.secret;
  switch (id) {
    case 'clipboard': case 'sendclip': case 'search': case 'copy': case 'cut': case 'camera': case 'gallery': case 'scanText': case 'scanQr': return !secret;
    case 'rewrite': return (c.rewrite ?? true) && !secret;
    case 'dictation': return (c.voice ?? true) && !secret;
    case 'emoji': case 'stickers': return (c.emoji ?? true) && !secret;
    case 'bitwarden': return !!c.bitwardenInstalled;
    default: return isKnown(id);
  }
};

/** Quadradinhos do painel, na ordem escolhida. */
export const panel = (p: ShortcutPrefs, c: ShortcutContext = {}) => enabledKnown(p).filter((id) => available(id, c));
/** Ícones fixos na barra (na ordem dos ligados). */
export const strip = (p: ShortcutPrefs, c: ShortcutContext = {}) => pinnedKnown(p).filter((id) => available(id, c)).slice(0, MAX_PINNED);

/** "Voltar ao padrão": o padrão do app (tudo ligado, `off` vazio), guardando no fim os ids ligados que esta versão não conhece. */
export const resetToDefault = (p: ShortcutPrefs): ShortcutPrefs =>
  normalize([...DEFAULT_SHORTCUTS.enabled, ...p.enabled.filter((id) => !isKnown(id))], DEFAULT_SHORTCUTS.pinned);

/** Igual ao padrão no que esta versão mostra (os desconhecidos não contam). */
export const isDefault = (p: ShortcutPrefs) => {
  const n = norm(p);
  const same = (a: string[], b: readonly string[]) => a.length === b.length && a.every((x, i) => x === b[i]);
  return same(enabledKnown(n), DEFAULT_SHORTCUTS.enabled) && same(n.pinned.filter(isKnown), DEFAULT_SHORTCUTS.pinned);
};

/**
 * Mesclagem do campo `shortcuts` (409 ou perfil novo chegando enquanto você edita): a ordem, os ligados,
 * os desligados e os fixos conhecidos são os daqui (depois da leitura, todo id do catálogo está ligado ou
 * desligado aqui, então não há o que herdar de lá). Os ids desconhecidos que este lado não cita (nem ligado
 * nem desligado) ficam como o outro lado deixou: ligados no fim (e, se cabem, na barra) ou desligados.
 * Um desconhecido que um lado desligou e o outro não mexeu fica desligado. Nada que uma versão mais nova
 * gravou se perde.
 */
export const mergeShortcuts = (remote: unknown, local: unknown): ShortcutPrefs => {
  const l = prefsOf(local);
  const r = fromProfile(remote);
  if (!r) return l;
  const untouched = (id: string) => !isKnown(id) && !l.enabled.includes(id) && !l.off.includes(id);
  const extra = r.enabled.filter(untouched);
  const extraPinned = r.pinned.filter((id) => extra.includes(id));
  const extraOff = r.off.filter(untouched);
  return normalize([...l.enabled, ...extra], [...l.pinned, ...extraPinned], [...l.off, ...extraOff]);
};

/** Resumo como no Android (Configurações › Atalhos). */
export const shortcutsSummary = (p: ShortcutPrefs) => {
  const on = enabledKnown(p).length;
  const bar = pinnedKnown(p).length;
  if (on === 0) return 'Nenhum ligado';
  return `${on} ligado${on === 1 ? '' : 's'}, ${bar === 0 ? 'nenhum' : bar} na barra`;
};
