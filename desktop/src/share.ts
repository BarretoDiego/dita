// Código de tema "dita-tema:…", o mesmo do Android (Appearance.toCode/fromCode): JSON
// {"v":1,"name","mode","finish","accent","base","key"?} em UTF-8, base64 de URL sem "=".

import { isColor } from './theme.ts';
import type { Mode, Theme } from './theme.ts';

export const CODE_PREFIX = 'dita-tema:';
const MODES: Mode[] = ['SYSTEM', 'LIGHT', 'DARK'];

const b64url = (bytes: Uint8Array) => {
  let bin = '';
  for (const b of bytes) bin += String.fromCharCode(b);
  return btoa(bin).replaceAll('+', '-').replaceAll('/', '_').replace(/=+$/, '');
};

const fromB64url = (s: string) => {
  const t = s.replaceAll('-', '+').replaceAll('_', '/');
  const bin = atob(t + '='.repeat((4 - (t.length % 4)) % 4));
  return Uint8Array.from(bin, (c) => c.charCodeAt(0));
};

export const encodeThemeCode = (name: string, t: Theme): string => {
  const o: Record<string, unknown> = { v: 1, name, mode: t.mode, finish: t.finish, accent: t.accent.toUpperCase(), base: t.base.toUpperCase() };
  if (isColor(t.key)) o.key = t.key.toUpperCase();
  return CODE_PREFIX + b64url(new TextEncoder().encode(JSON.stringify(o)));
};

/** O texto que vai para quem recebe (igual ao do Android). */
export const shareText = (name: string, t: Theme) =>
  `Tema “${name}” do teclado Dita. Abra o Dita > Aparência > Importar e cole:\n${encodeThemeCode(name, t)}`;

/**
 * Lê um código (pode vir no meio de uma mensagem). Devolve nome e tema, ou null se não for um tema.
 * `finishes`: os acabamentos conhecidos (um desconhecido vira liso, como no Android).
 */
export const decodeThemeCode = (text: string, finishes: string[]): { name: string; theme: Theme } | null => {
  const m = /dita-tema:\s*([A-Za-z0-9_-]+)/.exec(text);
  if (!m) return null;
  try {
    const o = JSON.parse(new TextDecoder().decode(fromB64url(m[1]!))) as Record<string, unknown>;
    const hex = (v: unknown) => (typeof v === 'string' && isColor(v.trim()) ? v.trim().toUpperCase() : null);
    const accent = hex(o.accent);
    const base = hex(o.base);
    if (!accent || !base) return null;
    const mode = MODES.includes(o.mode as Mode) ? (o.mode as Mode) : 'SYSTEM';
    const finish = typeof o.finish === 'string' && finishes.includes(o.finish) ? o.finish : 'FLAT';
    const name = (typeof o.name === 'string' && o.name.trim() ? o.name.trim() : 'Tema importado').slice(0, 40);
    return { name, theme: { mode, accent, base, finish, key: hex(o.key) } };
  } catch {
    return null;
  }
};
