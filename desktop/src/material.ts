// O shader dos materiais (o FRAG de preview.ts, porte do MATERIAL_AGSL do Android) em TypeScript, para
// medir na CPU o pior pixel de cada acabamento: o mais claro e o mais escuro onde fica o texto.
// O contraste das dicas, do "Português" e do microfone é garantido contra esses dois pixels, não contra a
// cor lisa (um couro com dobras ou um metal com reflexo tem partes bem mais claras e mais escuras).
// Linha a linha igual ao GLSL; o ruído usa o mesmo hash com seno (em float64 os valores mudam um pouco,
// a distribuição não).

type V2 = [number, number];
type V3 = [number, number, number];

const fract = (x: number) => x - Math.floor(x);
const clamp01 = (x: number) => Math.max(0, Math.min(1, x));
const smoothstep = (a: number, b: number, x: number) => {
  const t = clamp01((x - a) / (b - a));
  return t * t * (3 - 2 * t);
};
const mix = (a: number, b: number, t: number) => a + (b - a) * t;
const mix3 = (a: V3, b: V3, t: number): V3 => [mix(a[0], b[0], t), mix(a[1], b[1], t), mix(a[2], b[2], t)];
const add3 = (a: V3, k: number): V3 => [a[0] + k, a[1] + k, a[2] + k];
const mul3 = (a: V3, k: number): V3 => [a[0] * k, a[1] * k, a[2] * k];
const step = (edge: number, x: number) => (x < edge ? 0 : 1);

const hash = (x: number, y: number) => fract(Math.sin(x * 12.9898 + y * 78.233) * 43758.5453);
const hash2 = (x: number, y: number): V2 => [
  fract(Math.sin(x * 127.1 + y * 311.7) * 43758.5453),
  fract(Math.sin(x * 269.5 + y * 183.3) * 43758.5453),
];

const noise = (x: number, y: number) => {
  const ix = Math.floor(x), iy = Math.floor(y);
  const fx = x - ix, fy = y - iy;
  const ux = fx * fx * (3 - 2 * fx), uy = fy * fy * (3 - 2 * fy);
  return mix(mix(hash(ix, iy), hash(ix + 1, iy), ux), mix(hash(ix, iy + 1), hash(ix + 1, iy + 1), ux), uy);
};

const fbm = (x: number, y: number) => {
  let v = 0, a = 0.5;
  for (let k = 0; k < 4; k++) { v += a * noise(x, y); x *= 2.03; y *= 2.03; a *= 0.5; }
  return v;
};

const voronoi = (x: number, y: number): V2 => {
  const nx = Math.floor(x), ny = Math.floor(y);
  const fx = x - nx, fy = y - ny;
  let f1 = 8, f2 = 8;
  for (let j = -1; j <= 1; j++) {
    for (let i = -1; i <= 1; i++) {
      const h = hash2(nx + i, ny + j);
      const rx = i + h[0] - fx, ry = j + h[1] - fy;
      const d = rx * rx + ry * ry;
      if (d < f1) { f2 = f1; f1 = d; } else if (d < f2) f2 = d;
    }
  }
  return [Math.sqrt(f1), Math.sqrt(f2)];
};

const sdRound = (px: number, py: number, bx: number, by: number, r: number) => {
  const qx = Math.abs(px) - bx + r, qy = Math.abs(py) - by + r;
  return Math.hypot(Math.max(qx, 0), Math.max(qy, 0)) + Math.min(Math.max(qx, qy), 0) - r;
};

export interface Shade {
  /** Tamanho da superfície em dp (aqui 1 px = 1 dp). */
  w: number;
  h: number;
  radius: number;
  base: V3;
  dark: boolean;
  mode: number;
  isKey: boolean;
  light: V2;
  sheen?: number;
}

/** Cor (0..1, sem alfa pré-multiplicado) e alfa do material no ponto (x, y) da superfície. */
export const shadeAt = (x: number, y: number, s: Shade): { c: V3; a: number } => {
  const { w, h, base, mode } = s;
  const isKey = s.isKey ? 1 : 0;
  const dark = s.dark ? 1 : 0;
  const wx = x, wy = y; // origin = 0, dp = 1
  const u = x / w, v = y / h;
  const ll = Math.hypot(s.light[0], s.light[1]) || 1;
  const L: V2 = [s.light[0] / ll, s.light[1] / ll];
  const edgeIn = -sdRound(x - w / 2, y - h / 2, w / 2, h / 2, s.radius);
  const spot = (tight: number) => {
    const dx = u - (0.5 + L[0] * 0.32), dy = (v - (0.5 + L[1] * 0.32)) * 1.25;
    return Math.exp(-(dx * dx + dy * dy) * tight);
  };
  const rim = (width: number) => {
    const nx = x - w / 2 + 0.001, ny = y - h / 2 + 0.001;
    const nl = Math.hypot(nx, ny) || 1;
    const side = clamp01((nx / nl) * L[0] + (ny / nl) * L[1]);
    return (1 - smoothstep(0, width, edgeIn)) * (0.25 + 0.75 * side);
  };
  const leather = (gloss: number): V3 => {
    const vo = voronoi(wx * 0.55, wy * 0.55);
    const pebble = 1 - smoothstep(0, 0.8, vo[0]);
    const crease = smoothstep(0, mix(0.32, 0.22, gloss), vo[1] - vo[0]);
    const pores = fbm(wx * 3.2, wy * 3.2);
    let c = mul3(base, (0.80 + 0.20 * crease) * (0.90 + 0.16 * pebble) * (0.95 + 0.08 * pores * (1 - gloss)));
    if (isKey) {
      c = mul3(c, 0.84 + 0.16 * smoothstep(0, 7, edgeIn));
      if (Math.min(w, h) > 20) {
        const along = fract((x + y) / 2.7);
        const dash = step(0.38, along);
        const st = (1 - smoothstep(0.32, 0.62, Math.abs(edgeIn - 1.8))) * dash;
        const shadeK = (1 - smoothstep(0.3, 0.8, Math.abs(edgeIn - 1.4))) * dash;
        const thread = mix3(base, [0.96, 0.91, 0.82], 0.62 + 0.18 * dark);
        c = mix3(c, mul3(c, 0.62), shadeK * 0.55);
        c = mix3(c, thread, st * 0.92);
      }
    }
    return c;
  };
  let c: V3 = base;
  let a = 1;
  const isMode = (k: number) => Math.abs(mode - k) < 0.5;
  if (mode < -0.5) c = base;
  else if (isMode(0)) c = mix3(base, [1, 1, 1], (s.sheen ?? 0) * (1 - v));
  else if (isMode(1)) c = add3(leather(0), (1 - v) * 0.035 * isKey);
  else if (isMode(6)) {
    c = leather(1);
    const vo = voronoi(wx * 0.55, wy * 0.55);
    const dome = 1 - smoothstep(0, 0.7, vo[0]);
    c = add3(c, spot(5) * (0.07 + 0.17 * dome) * (0.6 + 0.4 * isKey));
    c = add3(c, rim(1.4) * 0.25 * isKey);
  } else if (isMode(2)) {
    const ux = wx / 0.9, uy = wy / 0.9;
    const cx = Math.floor(ux), cy = Math.floor(uy);
    const fx = ux - cx, fy = uy - cy;
    const chk = ((cx + cy) % 2 + 2) % 2;
    const hh = mix(Math.sin(fy * 3.14159), Math.sin(fx * 3.14159), chk);
    const fiber = fbm(mix(wx * 9, wx * 1.2, chk), mix(wy * 1.2, wy * 9, chk));
    c = mul3(base, 0.76 + 0.28 * hh + 0.10 * (fiber - 0.5));
    c = mul3(c, 0.95 + 0.08 * fbm(wx * 0.25, wy * 0.25));
  } else if (isMode(3)) {
    if (isKey) {
      const tint = mix3(base, [1, 1, 1], 0.12 + 0.16 * (1 - v));
      const band = (1 - smoothstep(0, 0.07, Math.abs((u * 0.55 + v) - 0.5 + L[0] * 0.25))) * 0.06;
      c = add3(tint, band + rim(1.3) * 0.42 + spot(7) * 0.04);
      c = add3(c, -(1 - smoothstep(0, 2.2, edgeIn)) * v * 0.14);
      a = 0.80;
    } else {
      const blobs = fbm(wx * 0.03 + 3.1, wy * 0.03 + 1.7);
      c = add3(mul3(base, 0.70 + 0.55 * blobs), (1 - v) * 0.05 + (hash(x, y) - 0.5) * 0.012);
    }
  } else if (isMode(10)) {
    const frost = (hash(x, y) - 0.5) * 0.06 + (fbm(wx * 2.5, wy * 2.5) - 0.5) * 0.06;
    if (isKey) {
      c = add3(mix3(base, [1, 1, 1], 0.18 + 0.12 * (1 - v)), frost + rim(1.6) * 0.22 + spot(3) * 0.06);
      a = 0.88;
    } else {
      c = add3(mul3(base, 0.90 + 0.14 * fbm(wx * 0.03, wy * 0.03)), frost * 0.6);
    }
  } else if (isMode(4)) {
    c = mul3(base, 0.84 + 0.30 * (1 - v));
    if (isKey) c = add3(c, spot(4) * 0.16 + rim(1.2) * 0.42 + (1 - smoothstep(0, 3, edgeIn)) * 0.03);
    else c = add3(c, (1 - smoothstep(0, 0.22, Math.abs(u * 0.5 - v + 0.15 + L[0] * 0.2))) * 0.06);
    c = add3(c, (hash(x, y) - 0.5) * 0.006);
  } else if (isMode(5)) {
    c = add3(mul3(base, 0.92 + 0.11 * (1 - v)), (hash(x, y) - 0.5) * 0.05);
    c = mul3(c, 0.97 + 0.05 * fbm(wx * 1.6, wy * 1.6));
    if (isKey) c = add3(c, rim(1.0) * 0.08);
  } else if (isMode(7)) {
    const g = base[0] * 0.299 + base[1] * 0.587 + base[2] * 0.114;
    const mb = mul3(mix3(base, [g, g, g], 0.35), 1.05);
    const streak = noise(wx * 0.08, wy * 9) * 0.6 + noise(wx * 0.35, wy * 34) * 0.4;
    c = mul3(mb, 0.80 + 0.30 * streak);
    const q = (u - (0.5 + L[0] * 0.42)) * 3.2;
    c = add3(c, Math.exp(-q * q) * (0.08 + 0.04 * streak) * (0.25 + 0.75 * isKey));
    if (isKey) {
      const nx = x - w / 2 + 0.001, ny = y - h / 2 + 0.001;
      const nl = Math.hypot(nx, ny) || 1;
      c = add3(c, rim(1.1) * 0.35 - (1 - smoothstep(0, 1.6, edgeIn)) * (1 - clamp01((nx / nl) * L[0] + (ny / nl) * L[1])) * 0.12);
    }
  } else if (isMode(8)) {
    const t = v + ((u - 0.5) * L[0] + (v - 0.5) * L[1]) * 0.45;
    const sky = mix(0.44, 0.36, smoothstep(0, 0.45, t));
    const ground = mix(0.24, 0.33, smoothstep(0.55, 1, t));
    const env = mix(sky, ground, smoothstep(0.38, 0.62, t));
    const tint = mix3([1, 1, 1], add3(mul3(base, 1.8), 0.1), 0.38);
    c = mul3(tint, env * (0.75 + 0.25 * isKey));
    if (isKey) c = add3(c, rim(1.0) * 0.5 + spot(9) * 0.06);
    c = add3(c, (hash(x, y) - 0.5) * 0.008);
  } else if (isMode(9)) {
    c = add3(mul3(base, 0.90 + 0.14 * (1 - v)), (hash(x, y) - 0.5) * 0.035 + spot(2.2) * 0.045);
    if (isKey) c = add3(c, rim(1.0) * 0.16);
  }
  return { c: [clamp01(c[0]), clamp01(c[1]), clamp01(c[2])], a };
};

const toLin = (x: number) => (x <= 0.04045 ? x / 12.92 : ((x + 0.055) / 1.055) ** 2.4);
const lum = (c: V3) => 0.2126 * toLin(c[0]) + 0.7152 * toLin(c[1]) + 0.0722 * toLin(c[2]);
const hex = (c: V3) => '#' + c.map((x) => Math.round(clamp01(x) * 255).toString(16).padStart(2, '0')).join('').toUpperCase();
const rgb = (h: string): V3 => {
  const n = parseInt(h.slice(1), 16);
  return [((n >> 16) & 255) / 255, ((n >> 8) & 255) / 255, (n & 255) / 255];
};

export interface Extremes {
  /** Pixel mais escuro e mais claro (já compostos sobre o fundo, no vidro). */
  darkest: string;
  lightest: string;
}

/**
 * O pixel mais escuro e o mais claro de uma tecla (ou do fundo) desse material, só na área onde vai
 * texto: a face a 3,5 dp ou mais da borda arredondada (a costura do couro, a 1,8 dp, e o aro de luz do
 * vidro e do metal, até ~1,6 dp, ficam de fora; a dica do canto começa a 2 dp e o glifo dela, mais para
 * dentro). Tecla de 32,4 × 38,5 dp (uma letra do teclado normal).
 * Vidro: compõe sobre a cor do fundo, como na tela.
 */
export const extremes = (o: { mode: number; color: string; board: string; dark: boolean; isKey: boolean; light: V2; sheen?: number }): Extremes => {
  const w = o.isKey ? 32.4 : 120;
  const h = o.isKey ? 38.5 : 44;
  const shade: Shade = { w, h, radius: o.isKey ? 9 : 0, base: rgb(o.color), dark: o.dark, mode: o.mode, isKey: o.isKey, light: o.light, sheen: o.sheen };
  const under = o.isKey ? rgb(o.board) : null;
  const minEdge = o.isKey ? 3.5 : -1;
  let lo = Infinity, hi = -Infinity;
  let dk: V3 = shade.base, lt: V3 = shade.base;
  const nx = 40, ny = 44;
  for (let j = 0; j <= ny; j++) {
    for (let i = 0; i <= nx; i++) {
      const x = (w * i) / nx;
      const y = (h * j) / ny;
      if (-sdRound(x - w / 2, y - h / 2, w / 2, h / 2, shade.radius) < minEdge) continue;
      const { c, a } = shadeAt(x, y, shade);
      const px: V3 = under && a < 1 ? [c[0] * a + under[0] * (1 - a), c[1] * a + under[1] * (1 - a), c[2] * a + under[2] * (1 - a)] : c;
      const l = lum(px);
      if (l < lo) { lo = l; dk = px; }
      if (l > hi) { hi = l; lt = px; }
    }
  }
  return { darkest: hex(dk), lightest: hex(lt) };
};
