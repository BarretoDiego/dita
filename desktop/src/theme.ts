// Cores do tema do teclado, com a mesma derivação do app Android (lerp em sRGB).

export type Mode = 'SYSTEM' | 'LIGHT' | 'DARK';
/** Nome do acabamento; a lista e os rótulos vêm de shared/themes.json. */
export type Finish = string;

export interface Theme {
  mode: Mode;
  accent: string;
  base: string;
  key?: string | null;
  finish: Finish;
  presetId?: string | null;
}

export interface NamedTheme extends Theme {
  id: string;
  name: string;
  mood?: string;
}

export interface Palette {
  dark: boolean;
  board: string;
  key: string;
  special: string;
  keyText: string;
  specialText: string;
  accent: string;
  accentText: string;
}

export const DEFAULT_THEME: Theme = { mode: 'SYSTEM', accent: '#FFB224', base: '#14213D', finish: 'FLAT', presetId: 'tinta' };

export const ACCENTS = ['#FFB224', '#3D7BFF', '#22B07D', '#14B3C2', '#F05A8D', '#8B5CF6', '#EF4444', '#C7CDD8'];
export const BASES = ['#14213D', '#2A2E35', '#7A4A24', '#4B5A2E', '#5E1A2A', '#34505F', '#B89F7B', '#DCE1E8'];
/** `null` = automática (derivada da base). */
export const KEYS: (string | null)[] = [null, '#F7F8FA', '#F3E6CC', '#F5C518', '#8A919E', '#16171A'];
/** Acabamentos com brilho: neles a iluminação (ângulo e movimento) faz diferença. */
export const isGlossy = (f: string): boolean => f === 'LEATHER_GLOSS' || f === 'ACRYLIC' || f.startsWith('METAL_') || f.startsWith('GLASS');

/** Direção da luz: graus horários a partir do topo → vetor (sin a, −cos a) e posição em % na tecla. */
export const lightVector = (angle: number) => {
  const a = (((angle % 360) + 360) % 360) * Math.PI / 180;
  const x = Math.sin(a);
  const y = -Math.cos(a);
  return { x, y, px: 50 + 50 * x, py: 50 + 50 * y };
};

export const isColor = (s: unknown): s is string => typeof s === 'string' && /^#[0-9a-fA-F]{6}$/.test(s);

export type RGB = [number, number, number];

export const hexToRgb = (hex: string): RGB => {
  const n = parseInt(hex.slice(1), 16);
  return [(n >> 16) & 255, (n >> 8) & 255, n & 255];
};

export const rgbToHex = (c: RGB): string =>
  '#' + c.map((v) => Math.max(0, Math.min(255, Math.round(v))).toString(16).padStart(2, '0')).join('').toUpperCase();

export const lerp = (a: string, b: string, t: number): string => {
  const x = hexToRgb(a);
  const y = hexToRgb(b);
  return rgbToHex([x[0] + (y[0] - x[0]) * t, x[1] + (y[1] - x[1]) * t, x[2] + (y[2] - x[2]) * t]);
};

/** Luminância relativa (WCAG), 0 a 1. */
export const luminance = (hex: string): number => {
  const lin = (v: number) => {
    const s = v / 255;
    return s <= 0.04045 ? s / 12.92 : ((s + 0.055) / 1.055) ** 2.4;
  };
  const [r, g, b] = hexToRgb(hex);
  return 0.2126 * lin(r) + 0.7152 * lin(g) + 0.0722 * lin(b);
};

export const textOn = (bg: string): string => (luminance(bg) > 0.45 ? '#101B33' : '#E9EDF6');

export const resolveDark = (mode: Mode, systemDark: boolean): boolean => (mode === 'SYSTEM' ? systemDark : mode === 'DARK');

const BLACK = '#000000';
const WHITE = '#FFFFFF';

export const derive = (t: Theme, dark: boolean): Palette => {
  const base = isColor(t.base) ? t.base : DEFAULT_THEME.base;
  const accent = isColor(t.accent) ? t.accent : DEFAULT_THEME.accent;
  let board: string, key: string, special: string;
  if (dark) {
    board = lerp(BLACK, base, 0.7);
    key = lerp(base, WHITE, 0.08);
    special = lerp(BLACK, base, 0.95);
  } else {
    board = lerp(WHITE, base, 0.12);
    key = lerp(WHITE, base, 0.015);
    special = lerp(WHITE, base, 0.24);
  }
  if (isColor(t.key)) {
    key = t.key;
    special = lerp(board, t.key, 0.55);
  }
  return { dark, board, key, special, keyText: textOn(key), specialText: textOn(special), accent, accentText: textOn(accent) };
};

/** Cores do próprio app do desktop a partir do tema (fundo da base, destaques na cor principal). */
export const appColors = (t: Theme, dark: boolean): Record<string, string> => {
  const p = derive(t, dark);
  const base = isColor(t.base) ? t.base : DEFAULT_THEME.base;
  const bg = dark ? lerp(BLACK, base, 0.62) : lerp(WHITE, base, 0.07);
  const card = dark ? lerp(bg, WHITE, 0.06) : WHITE;
  const card2 = dark ? lerp(bg, WHITE, 0.1) : lerp(WHITE, base, 0.05);
  const text = dark ? '#E9EDF6' : '#101B33';
  return {
    '--bg': bg,
    '--card': card,
    '--card-2': card2,
    '--side': dark ? lerp(BLACK, base, 0.5) : lerp(WHITE, base, 0.11),
    '--line': dark ? lerp(bg, WHITE, 0.14) : lerp(WHITE, base, 0.16),
    '--text': text,
    '--muted': lerp(text, bg, 0.42),
    '--accent': p.accent,
    '--accent-text': p.accentText,
    '--accent-soft': lerp(card, p.accent, dark ? 0.2 : 0.14),
    '--ink': base,
  };
};
