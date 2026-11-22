import { chmodSync, mkdirSync, readFileSync, renameSync, writeFileSync } from 'node:fs';
import { dirname } from 'node:path';
import { RelayError } from './types.ts';

/**
 * Perfil do teclado (tema e preferências), sincronizado entre o celular e o Dita Desktop.
 * Controle de concorrência otimista: PUT manda `baseVersion`; se não for a versão atual, 409 com o atual
 * e o cliente refaz o merge.
 */

export const PROFILE_MAX_BYTES = 256 * 1024;

export interface ProfileState {
  version: number;
  updatedAt: number;
  profile: Record<string, unknown>;
}

const COLOR = /^#[0-9A-Fa-f]{6}$/;
const MODES = ['SYSTEM', 'LIGHT', 'DARK'];
// Acabamentos: a lista oficial está em shared/themes.json e cresce com o app; o relay aceita qualquer nome no formato.
const FINISH = /^[A-Z][A-Z_]{1,31}$/;
const PROVIDERS = ['chatgpt', 'claude', 'gemini', 'local'];
/** Atalhos que o app conhece hoje; versões novas trazem outros, então qualquer id no formato passa. */
export const SHORTCUTS = [
  'paste', 'clipboard', 'sendclip', 'rewrite', 'search', 'copy', 'cut', 'selectAll', 'undo', 'redo', 'cursor', 'camera',
  'gallery', 'scanText', 'scanQr', 'dictation', 'emoji', 'stickers', 'bitwarden', 'switchKeyboard', 'settings',
];
const SHORTCUT_ID = /^[A-Za-z][A-Za-z0-9_]{0,31}$/;
export const MAX_PINNED_SHORTCUTS = 4;
const MAX_SHORTCUTS = 64;

type Check = (v: unknown) => boolean;
const isBool: Check = (v) => typeof v === 'boolean';
const isStr = (max: number): Check => (v) => typeof v === 'string' && v.length <= max;
const oneOf = (list: string[]): Check => (v) => typeof v === 'string' && list.includes(v);
const isObj = (v: unknown): v is Record<string, unknown> => !!v && typeof v === 'object' && !Array.isArray(v);

const themeErrors = (t: unknown, where: string, needId: boolean): string[] => {
  if (!isObj(t)) return [`${where} deve ser objeto`];
  const errs: string[] = [];
  const opt = (k: string, ok: Check) => { if (t[k] !== undefined && !ok(t[k])) errs.push(`${where}.${k} inválido`); };
  opt('mode', oneOf(MODES));
  opt('accent', (v) => typeof v === 'string' && COLOR.test(v));
  opt('base', (v) => typeof v === 'string' && COLOR.test(v));
  opt('key', (v) => v === null || (typeof v === 'string' && COLOR.test(v)));
  opt('finish', (v) => typeof v === 'string' && FINISH.test(v));
  opt('presetId', (v) => v === null || isStr(64)(v));
  if (needId) {
    if (!isStr(64)(t.id) || !(t.id as string)) errs.push(`${where}.id obrigatório`);
    opt('name', isStr(64));
  }
  return errs;
};

const isShortcutId = (v: unknown): v is string => typeof v === 'string' && (SHORTCUTS.includes(v) || SHORTCUT_ID.test(v));

/**
 * `shortcuts: { enabled: [ids na ordem do painel], pinned: [ids na barra], off?: [ids desligados de propósito] }`,
 * com pinned ⊆ enabled e no máximo 4; off é opcional (perfis antigos não têm) e não cruza com enabled.
 */
const shortcutErrors = (v: unknown): string[] => {
  if (!isObj(v)) return ['shortcuts deve ser objeto'];
  const errs: string[] = [];
  const list = (k: 'enabled' | 'pinned' | 'off', max: number): string[] | null => {
    const a = v[k];
    if (!Array.isArray(a) || a.length > max || !a.every(isShortcutId) || new Set(a).size !== a.length) {
      errs.push(`shortcuts.${k} inválido`);
      return null;
    }
    return a as string[];
  };
  const enabled = list('enabled', MAX_SHORTCUTS);
  const pinned = v.pinned === undefined ? [] : list('pinned', MAX_PINNED_SHORTCUTS);
  if (enabled && pinned && !pinned.every((id) => enabled.includes(id))) errs.push('shortcuts.pinned fora de enabled');
  const off = v.off === undefined ? [] : list('off', MAX_SHORTCUTS);
  if (enabled && off && off.some((id) => enabled.includes(id))) errs.push('shortcuts.off dentro de enabled');
  return errs;
};

/** Confere os campos conhecidos; campos desconhecidos passam (versões futuras do app). */
export const validateProfile = (p: unknown): string[] => {
  if (!isObj(p)) return ['profile deve ser objeto'];
  const errs: string[] = [];
  const opt = (k: string, ok: Check) => { if (p[k] !== undefined && !ok(p[k])) errs.push(`${k} inválido`); };
  if (p.theme !== undefined) errs.push(...themeErrors(p.theme, 'theme', false));
  if (p.customThemes !== undefined) {
    if (!Array.isArray(p.customThemes) || p.customThemes.length > 100) errs.push('customThemes inválido');
    else p.customThemes.forEach((t, i) => errs.push(...themeErrors(t, `customThemes[${i}]`, true)));
  }
  opt('rewriteAgent', oneOf(['server', 'ollama', 'codex-acp', 'claude-acp', 'opencode', 'openrouter', 'openai', 'anthropic', 'codex', 'claude', 'api']));
  opt('language', isStr(35));
  opt('postprocess', isBool);
  opt('dictionary', isStr(64 * 1024));
  opt('defaultProvider', oneOf(PROVIDERS));
  opt('enabledProviders', (v) => Array.isArray(v) && v.every((x) => PROVIDERS.includes(x as string)));
  opt('openIn', oneOf(['KEYS', 'VOICE', 'LAST']));
  for (const k of ['rewriteEnabled', 'glide', 'autoCorrect', 'haptics', 'learn', 'inlineAutofill', 'toggleRight', 'numberRow']) opt(k, isBool);
  opt('kbSize', oneOf(['COMPACT', 'NORMAL', 'TALL']));
  opt('lightMotion', isBool);
  opt('lightAngle', (v) => Number.isInteger(v) && (v as number) >= 0 && (v as number) <= 359);
  opt('keyFont', isStr(64));
  if (p.shortcuts !== undefined) errs.push(...shortcutErrors(p.shortcuts));
  return errs;
};

export class ProfileConflict extends RelayError {
  readonly current: ProfileState;
  constructor(current: ProfileState) {
    super('version_conflict', 'O perfil mudou em outro aparelho; refaça o merge', 409);
    this.current = current;
  }
}

export class ProfileStore {
  readonly #file?: string;
  #state: ProfileState = { version: 0, updatedAt: 0, profile: {} };
  readonly #listeners = new Set<(s: ProfileState) => void>();

  constructor(opts: { file?: string } = {}) {
    this.#file = opts.file;
    if (this.#file) {
      try {
        const s = JSON.parse(readFileSync(this.#file, 'utf8')) as ProfileState;
        if (Number.isInteger(s.version) && isObj(s.profile)) this.#state = { version: s.version, updatedAt: Number(s.updatedAt) || 0, profile: s.profile };
      } catch { /* vazio */ }
    }
  }

  get(): ProfileState {
    return structuredClone(this.#state);
  }

  put(input: { baseVersion?: unknown; updatedAt?: unknown; profile?: unknown }): ProfileState {
    if (!Number.isInteger(input.baseVersion)) throw new RelayError('invalid_profile', 'baseVersion (inteiro) é obrigatório', 400);
    const errs = validateProfile(input.profile);
    if (errs.length) throw new RelayError('invalid_profile', errs.slice(0, 5).join('; '), 400);
    if (input.baseVersion !== this.#state.version) {
      throw new ProfileConflict(this.get());
    }
    const updatedAt = typeof input.updatedAt === 'number' && Number.isFinite(input.updatedAt) ? input.updatedAt : Date.now();
    this.#state = { version: this.#state.version + 1, updatedAt, profile: input.profile as Record<string, unknown> };
    this.#save();
    const snap = this.get();
    for (const l of this.#listeners) l(snap);
    return snap;
  }

  /** Para o SSE: avisa a cada versão nova. Devolve a função que cancela. */
  subscribe(fn: (s: ProfileState) => void): () => void {
    this.#listeners.add(fn);
    return () => this.#listeners.delete(fn);
  }

  #save() {
    if (!this.#file) return;
    try {
      mkdirSync(dirname(this.#file), { recursive: true, mode: 0o700 });
      const tmp = `${this.#file}.tmp`;
      writeFileSync(tmp, JSON.stringify(this.#state), { mode: 0o600 });
      renameSync(tmp, this.#file);
      chmodSync(this.#file, 0o600);
    } catch { /* fica em memória */ }
  }
}
