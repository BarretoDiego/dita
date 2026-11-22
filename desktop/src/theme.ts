// Cores do tema do teclado com a MESMA derivação do app Android (Appearance.keyColors e appScheme em
// Theme.kt). O `lerp` do Compose interpola em Oklab, então aqui também: lerp em sRGB dá cores diferentes.
// Contraste das dicas, do "Português" e do texto sobre o fundo: medido contra o pior pixel do material
// (material.ts), não contra a cor lisa.

import { extremes } from './material.ts';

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
  /** Dicas de segurar: 3:1 sobre o pior pixel da tecla. */
  hint: string;
  /** Opacidade do "Português" (cor das letras): 0,72, ou mais se precisar para 4,5:1 no pior pixel. */
  spaceAlpha: number;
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

/** Pior contraste de [fg] contra várias cores de fundo (os pixels extremos de um material). */
export const worstContrast = (fg: string, bgs: string[]): number => Math.min(...bgs.map((b) => contrastRatio(fg, b)));

/** Como ensureContrast, mas sobre todos os fundos de [bgs] ao mesmo tempo. */
export const ensureContrastAll = (fg: string, bgs: string[], min: number, toward: string): string => {
  if (worstContrast(fg, bgs) >= min) return fg;
  for (let t = 0.08; t < 1; t += 0.08) {
    const c = lerp(fg, toward, t);
    if (worstContrast(c, bgs) >= min) return c;
  }
  return toward;
};

/** Texto [fg] com opacidade [a] sobre [bg], como a tela compõe (em sRGB). */
export const over = (fg: string, bg: string, a: number): string => {
  const f = hexToRgb(fg), b = hexToRgb(bg);
  return rgbToHex([f[0] * a + b[0] * (1 - a), f[1] * a + b[1] * (1 - a), f[2] * a + b[2] * (1 - a)]);
};

/** Menor opacidade a partir de [start] para [fg] chegar a [min]:1 sobre todos os [bgs] (1 se nem assim). */
export const alphaFor = (fg: string, bgs: string[], min: number, start: number): number => {
  for (let a = start; a < 1; a = Math.round((a + 0.02) * 100) / 100) {
    if (bgs.every((b) => contrastRatio(over(fg, b, a), b) >= min)) return a;
  }
  return 1;
};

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
    case 'GLASS': return isKey ? lerp(lerp(c, WHITE, 0.2), board, 0.2) : c;
    case 'GLASS_FROSTED': return isKey ? lerp(lerp(c, WHITE, 0.24), board, 0.12) : c;
    case 'METAL_POLISHED': {
      // env ≈ 0,34 (céu 0,44→0,36, chão 0,24→0,33) × tinta da cor; o fundo a 75 %.
      const ch = (v: number) => 1 + ((v * 1.8 + 0.1) - 1) * 0.38;
      const k = isKey ? 0.34 : 0.255;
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

/** Pixels extremos do material em todas as direções de luz que importam (só os brilhantes mudam com a luz). */
const worstPixels = (finish: string, color: string, board: string, dark: boolean, isKey: boolean, sheen = 0): string[] => {
  const mode = FINISH_CODE[finish] ?? 0;
  const angles = isGlossy(finish) ? [315, 45, 135, 225] : [315];
  const out: string[] = [];
  for (const a of angles) {
    const v = lightVector(a);
    const e = extremes({ mode, color, board, dark, isKey, light: [v.x, v.y], sheen });
    out.push(e.darkest, e.lightest);
  }
  return out;
};

const paletteCache = new Map<string, Palette>();

/** Cores das teclas a partir do tema (Appearance.keyColors). Guarda o resultado (a medição custa alguns ms). */
export const derive = (t: Theme, dark: boolean): Palette => {
  const k = `${t.base}|${t.accent}|${t.key ?? ''}|${t.finish}|${dark}`;
  const hit = paletteCache.get(k);
  if (hit) return hit;
  const p = deriveRaw(t, dark);
  if (paletteCache.size > 400) paletteCache.clear();
  paletteCache.set(k, p);
  return p;
};

const deriveRaw = (t: Theme, dark: boolean): Palette => {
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
  const sheen = dark && finish === 'FLAT' ? 0.045 : 0;
  const keyPx = worstPixels(finish, key, board, dark, true, sheen);
  const boardPx = worstPixels(finish, board, board, dark, false);
  return {
    dark,
    board,
    key,
    keyPressed: lerp(key, label, 0.12),
    special,
    label,
    specialLabel,
    hint: ensureContrastAll(lerp(label, keySurface, 0.45), keyPx, 3, label),
    spaceAlpha: alphaFor(label, keyPx, 4.5, 0.72),
    edge: lerp(board, BLACK, dark ? 0.55 : 0.18),
    specialEdge: lerp(board, BLACK, dark ? 0.6 : 0.24),
    sheen,
    onBoard,
    onBoardHint: ensureContrastAll(lerp(onBoard, boardSurface, 0.4), boardPx, 3, onBoard),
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
    // Texto sobre o destaque suave: sempre 4,5:1 (temas claros personalizados podiam ficar abaixo).
    // (Puxa para o preto ou o branco puro: um dos dois sempre passa de 4,5:1, tinta e papel nem sempre.)
    '--on-accent-soft': ensureContrast(lerp(bestOn(card), accent, 0.3), lerp(card, accent, dark ? 0.3 : 0.24), 4.5, bestOn(lerp(card, accent, dark ? 0.3 : 0.24), BLACK, WHITE)),
    '--secondary-soft': lerp(card, text, 0.1),
    '--ready': ready,
    '--on-ready': bestOn(ready),
    '--ink': base,
    // Destaque legível como texto sobre o cartão (links, números).
    '--accent-ink': ensureContrast(accent, card, 4.5),
  };
};

/** Pixels extremos da tecla e do fundo (para testes e para quem quiser conferir o contraste). */
export const materialWorst = (t: Theme, dark: boolean) => {
  const p = derive(t, dark);
  const finish = t.finish || 'FLAT';
  return { key: worstPixels(finish, p.key, p.board, dark, true, p.sheen), board: worstPixels(finish, p.board, p.board, dark, false) };
};

/**
 * Logo (BrandMark do Android): fundo na cor alternativa, cursor na principal com 3:1 sobre o fundo,
 * ondas na cor das teclas quando contrastam (3:1), senão tinta ou branco.
 */
export const brandColors = (t: Theme) => {
  const base = isColor(t.base) ? t.base : DEFAULT_THEME.base;
  const accent = isColor(t.accent) ? t.accent : DEFAULT_THEME.accent;
  const keyOk = isColor(t.key) && contrastRatio(t.key, base) >= 3;
  const wave = keyOk ? t.key!.toUpperCase() : bestOn(base, '#14213D', WHITE);
  return {
    base,
    top: lerp(base, WHITE, 0.10),
    bottom: lerp(base, BLACK, 0.25),
    cursor: ensureContrast(accent, base, 3, wave),
    wave,
  };
};
