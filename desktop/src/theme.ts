// Cores do tema do teclado com a MESMA derivação do app Android (Appearance.keyColors e appScheme em
// Theme.kt). O `lerp` do Compose interpola em Oklab, então aqui também: lerp em sRGB dá cores diferentes.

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

/** Espelho de KeyColors (Theme.kt) + a cor sobre a principal (onAccent). */
export interface Palette {
  dark: boolean;
  board: string;
  key: string;
  keyPressed: string;
  special: string;
  /** Texto das letras. */
  label: string;
  /** Texto e ícones das teclas especiais (shift, apagar, ?123). */
  specialLabel: string;
  /** Dicas de segurar e "Português": 3:1 sobre a tecla. */
  hint: string;
  edge: string;
  specialEdge: string;
  /** Brilho no topo da face (só no liso escuro). */
  sheen: number;
  /** Texto e ícones sobre o fundo (barra de sugestões). */
  onBoard: string;
  onBoardHint: string;
  accent: string;
  /** Texto sobre a cor principal (enter, botões). */
  accentText: string;
  /** Microfone parado: na cor principal, com 3:1 sobre a tecla. */
  micTint: string;
  /** Compatibilidade: nomes antigos. */
  keyText: string;
  specialText: string;
}

export const DEFAULT_THEME: Theme = { mode: 'SYSTEM', accent: '#FFB224', base: '#14213D', finish: 'FLAT', presetId: 'tinta' };

export const ACCENTS = ['#FFB224', '#3D7BFF', '#22B07D', '#14B3C2', '#F05A8D', '#8B5CF6', '#EF4444', '#C7CDD8'];
export const BASES = ['#14213D', '#2A2E35', '#7A4A24', '#4B5A2E', '#5E1A2A', '#34505F', '#B89F7B', '#DCE1E8'];
/** `null` = automática (derivada da base). */
export const KEYS: (string | null)[] = [null, '#F7F8FA', '#F3E6CC', '#F5C518', '#8A919E', '#16171A'];

/** Código numérico do acabamento no shader (Finish.code no Android). */
export const FINISH_CODE: Record<string, number> = {
  FLAT: 0, LEATHER: 1, FABRIC: 2, GLASS: 3, ACRYLIC: 4, MATTE: 5, LEATHER_GLOSS: 6,
  METAL_BRUSHED: 7, METAL_POLISHED: 8, METAL_MATTE: 9, GLASS_FROSTED: 10,
};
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

/** Cor em 0..1 (para o shader). */
export const rgb01 = (hex: string): RGB => hexToRgb(hex).map((v) => v / 255) as RGB;

const toLin = (v: number) => (v <= 0.04045 ? v / 12.92 : ((v + 0.055) / 1.055) ** 2.4);
const fromLin = (v: number) => (v <= 0.0031308 ? 12.92 * v : 1.055 * v ** (1 / 2.4) - 0.055);

/** sRGB (0..255) → Oklab (Björn Ottosson, a mesma base do ColorSpaces.Oklab do Compose). */
export const toOklab = (hex: string): RGB => {
  const [r, g, b] = hexToRgb(hex).map((v) => toLin(v / 255)) as RGB;
  const l = Math.cbrt(0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b);
  const m = Math.cbrt(0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b);
  const s = Math.cbrt(0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b);
  return [
    0.2104542553 * l + 0.793617785 * m - 0.0040720468 * s,
    1.9779984951 * l - 2.428592205 * m + 0.4505937099 * s,
    0.0259040371 * l + 0.7827717662 * m - 0.808675766 * s,
  ];
};

export const fromOklab = ([L, A, B]: RGB): string => {
  const l = (L + 0.3963377774 * A + 0.2158037573 * B) ** 3;
  const m = (L - 0.1055613458 * A - 0.0638541728 * B) ** 3;
  const s = (L - 0.0894841775 * A - 1.291485548 * B) ** 3;
  const lin: RGB = [
    4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
    -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
    -0.0041960863 * l - 0.7034186147 * m + 1.707614701 * s,
  ];
  return rgbToHex(lin.map((v) => fromLin(Math.max(0, Math.min(1, v))) * 255) as RGB);
};

/** Interpolação igual ao `lerp(Color, Color, t)` do Compose (em Oklab). */
export const lerp = (a: string, b: string, t: number): string => {
  if (t <= 0) return a.toUpperCase();
  if (t >= 1) return b.toUpperCase();
  const x = toOklab(a);
  const y = toOklab(b);
  return fromOklab([x[0] + (y[0] - x[0]) * t, x[1] + (y[1] - x[1]) * t, x[2] + (y[2] - x[2]) * t]);
};

/** Luminância relativa (WCAG), 0 a 1. */
export const luminance = (hex: string): number => {
  const [r, g, b] = hexToRgb(hex).map((v) => toLin(v / 255)) as RGB;
  return 0.2126 * r + 0.7152 * g + 0.0722 * b;
};

/** Razão de contraste WCAG (1..21). */
export const contrastRatio = (a: string, b: string): number => {
  const la = luminance(a);
  const lb = luminance(b);
  return (Math.max(la, lb) + 0.05) / (Math.min(la, lb) + 0.05);
};

/** Tinta e papel: as duas cores de texto do app. */
export const INK_TEXT = '#101B33';
export const PAPER_TEXT = '#E9EDF6';

/** A cor de texto com mais contraste sobre [bg] (bestOn no Android). */
export const bestOn = (bg: string, dark = INK_TEXT, light = PAPER_TEXT): string =>
  contrastRatio(dark, bg) >= contrastRatio(light, bg) ? dark : light;

/** Compatibilidade com o nome antigo. */
export const textOn = (bg: string): string => bestOn(bg);

/** Puxa [fg] na direção de [toward] só o necessário para chegar a [min]:1 sobre [bg] (ensureContrast). */
export const ensureContrast = (fg: string, bg: string, min: number, toward = bestOn(bg)): string => {
  if (contrastRatio(fg, bg) >= min) return fg;
  for (let t = 0.08; t < 1; t += 0.08) {
    const c = lerp(fg, toward, t);
    if (contrastRatio(c, bg) >= min) return c;
  }
  return toward;
};

export const resolveDark = (mode: Mode, systemDark: boolean): boolean => (mode === 'SYSTEM' ? systemDark : mode === 'DARK');

const BLACK = '#000000';
const WHITE = '#FFFFFF';

/** Cor média que o shader pinta sobre `c` (surfaceOf no Android), para escolher o texto. */
const surfaceOf = (finish: string, c: string, board: string, isKey: boolean): string => {
  const [r, g, b] = rgb01(c);
  const clamp = (v: number) => Math.max(0, Math.min(1, v));
  switch (finish) {
    case 'GLASS': return isKey ? lerp(lerp(c, WHITE, 0.23), board, 0.2) : c;
    case 'GLASS_FROSTED': return isKey ? lerp(lerp(c, WHITE, 0.24), board, 0.12) : c;
    case 'METAL_POLISHED': {
      const ch = (v: number) => 1 + ((v * 1.8 + 0.1) - 1) * 0.38;
      const k = isKey ? 0.5 : 0.375;
      return rgbToHex([clamp(ch(r) * k) * 255, clamp(ch(g) * k) * 255, clamp(ch(b) * k) * 255]);
    }
    case 'METAL_BRUSHED': {
      const gr = r * 0.299 + g * 0.587 + b * 0.114;
      const m = rgb01(lerp(c, rgbToHex([gr * 255, gr * 255, gr * 255]), 0.35));
      return rgbToHex(m.map((v) => clamp(v + 0.05) * 255) as RGB);
    }
    default: return c;
  }
};

/** Cores das teclas a partir do tema (Appearance.keyColors). */
export const derive = (t: Theme, dark: boolean): Palette => {
  const base = isColor(t.base) ? t.base : DEFAULT_THEME.base;
  const accent = isColor(t.accent) ? t.accent : DEFAULT_THEME.accent;
  const finish = t.finish || 'FLAT';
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
    key = t.key.toUpperCase();
    special = lerp(board, t.key, 0.55);
  }
  const keySurface = surfaceOf(finish, key, board, true);
  const specialSurface = surfaceOf(finish, special, board, true);
  const boardSurface = surfaceOf(finish, board, board, false);
  const label = bestOn(keySurface);
  const specialLabel = bestOn(specialSurface);
  const onBoard = bestOn(boardSurface);
  return {
    dark,
    board,
    key,
    keyPressed: lerp(key, label, 0.12),
    special,
    label,
    specialLabel,
    hint: ensureContrast(lerp(label, keySurface, 0.45), keySurface, 3, label),
    edge: lerp(board, BLACK, dark ? 0.55 : 0.18),
    specialEdge: lerp(board, BLACK, dark ? 0.6 : 0.24),
    sheen: dark && finish === 'FLAT' ? 0.045 : 0,
    onBoard,
    onBoardHint: ensureContrast(lerp(onBoard, boardSurface, 0.4), boardSurface, 3, onBoard),
    accent,
    accentText: bestOn(accent, '#1A1300', WHITE),
    micTint: ensureContrast(accent, key, 3, label),
    keyText: label,
    specialText: specialLabel,
  };
};

/** Cores do próprio app do desktop a partir do tema (appScheme no Android). */
export const appColors = (t: Theme, dark: boolean): Record<string, string> => {
  const base = isColor(t.base) ? t.base : DEFAULT_THEME.base;
  const accent = isColor(t.accent) ? t.accent : DEFAULT_THEME.accent;
  const bg = dark ? lerp(BLACK, base, 0.62) : lerp(WHITE, base, 0.07);
  const card = dark ? lerp(lerp(bg, base, 0.55), WHITE, 0.04) : lerp(WHITE, base, 0.015);
  const text = bestOn(bg);
  const ready = dark ? lerp(lerp(bg, base, 0.9), WHITE, 0.1) : base;
  const onAccent = bestOn(accent, '#1A1300', WHITE);
  return {
    '--bg': bg,
    '--text': text,
    '--muted': lerp(text, bg, 0.32),
    '--card': card,
    '--surface-low': lerp(card, bg, 0.5),
    '--card-2': lerp(card, text, 0.05),
    '--surface-high': lerp(card, text, 0.09),
    '--surface-highest': lerp(card, text, 0.14),
    '--side': lerp(card, bg, 0.5),
    '--line': lerp(text, bg, 0.82),
    '--outline': lerp(text, bg, 0.55),
    '--accent': accent,
    '--accent-text': onAccent,
    '--accent-soft': lerp(card, accent, dark ? 0.3 : 0.24),
    '--on-accent-soft': lerp(bestOn(card), accent, 0.3),
    '--secondary-soft': lerp(card, text, 0.1),
    '--ready': ready,
    '--on-ready': bestOn(ready),
    '--ink': base,
    // Destaque legível como texto sobre o cartão (links, números).
    '--accent-ink': ensureContrast(accent, card, 4.5),
  };
};
