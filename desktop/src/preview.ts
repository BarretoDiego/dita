// Prévia do teclado com os materiais de verdade: o MESMO shader do Android (MATERIAL_AGSL em
// Appearance.kt) portado para GLSL ES, desenhando o fundo e cada tecla num canvas WebGL só.
// Medidas em dp iguais ao teclado (KbDims, KeyLayout, KeyView); o texto vai numa camada HTML por cima.
// Sem WebGL (ou se o contexto cair: suspensão, troca de GPU), a MESMA prévia sai em CSS, com as mesmas
// teclas, dicas, idioma e microfone; quando o contexto volta, o WebGL é recriado.
// O mesmo shader pinta as miniaturas dos temas, os blocos de acabamento e o fundo do logo (thumb()).

import { FINISH_CODE, derive, lerp, lightVector, luminance, rgb01 } from './theme.ts';
import type { Palette, Theme } from './theme.ts';
const VERT = `
attribute vec2 aPos;
uniform vec4 uRect;      // x, y, w, h em px do canvas (origem no canto de cima)
uniform vec2 uCanvas;
varying vec2 vFc;
void main() {
  vFc = aPos * uRect.zw;
  vec2 p = uRect.xy + vFc;
  gl_Position = vec4(p.x / uCanvas.x * 2.0 - 1.0, 1.0 - p.y / uCanvas.y * 2.0, 0.0, 1.0);
}`;

// Porte linha a linha do AGSL. Diferenças: half4 → vec4, float2/3 → vec2/3, pow(x, 2.0) → x*x
// (pow de base negativa é indefinido em GLSL), e uma máscara de cantos arredondados no fim
// (no Android quem recorta é o clip da tecla). mode < 0 = cor sólida (borda de baixo da tecla).
const FRAG = `
precision highp float;
varying vec2 vFc;
uniform vec2 size;
uniform vec2 origin;
uniform float radius;
uniform vec3 base;
uniform float dark;
uniform float mode;
uniform float isKey;
uniform float dp;
uniform vec2 light;
uniform float sheen;
uniform float clipR;     // raio da máscara (px); < 0 = sem máscara
uniform vec4 cutRect;    // retângulo (local) a recortar fora, para a borda não passar por trás da face
uniform float cutR;

float hash(vec2 p) { return fract(sin(dot(p, vec2(12.9898, 78.233))) * 43758.5453); }

vec2 hash2(vec2 p) {
  p = vec2(dot(p, vec2(127.1, 311.7)), dot(p, vec2(269.5, 183.3)));
  return fract(sin(p) * 43758.5453);
}

float noise(vec2 p) {
  vec2 i = floor(p);
  vec2 f = fract(p);
  vec2 u = f * f * (3.0 - 2.0 * f);
  return mix(mix(hash(i), hash(i + vec2(1.0, 0.0)), u.x),
             mix(hash(i + vec2(0.0, 1.0)), hash(i + vec2(1.0, 1.0)), u.x), u.y);
}

float fbm(vec2 p) {
  float v = 0.0;
  float a = 0.5;
  for (int k = 0; k < 4; k++) { v += a * noise(p); p *= 2.03; a *= 0.5; }
  return v;
}

vec2 voronoi(vec2 x) {
  vec2 n = floor(x);
  vec2 f = fract(x);
  float f1 = 8.0;
  float f2 = 8.0;
  for (int j = -1; j <= 1; j++) {
    for (int i = -1; i <= 1; i++) {
      vec2 g = vec2(float(i), float(j));
      vec2 r = g + hash2(n + g) - f;
      float d = dot(r, r);
      if (d < f1) { f2 = f1; f1 = d; } else if (d < f2) { f2 = d; }
    }
  }
  return vec2(sqrt(f1), sqrt(f2));
}

float sdRound(vec2 p, vec2 b, float r) {
  vec2 q = abs(p) - b + r;
  return length(max(q, 0.0)) + min(max(q.x, q.y), 0.0) - r;
}

bool isMode(float k) { return abs(mode - k) < 0.5; }

float spot(vec2 uv, vec2 L, float tight) {
  vec2 d = (uv - (vec2(0.5) + L * 0.32)) * vec2(1.0, 1.25);
  return exp(-dot(d, d) * tight);
}

float rimLight(vec2 fc, float edgeIn, vec2 L, float width) {
  vec2 n = normalize(fc - size * 0.5 + vec2(0.001));
  float side = clamp(dot(n, L), 0.0, 1.0);
  return (1.0 - smoothstep(0.0, width, edgeIn)) * (0.25 + 0.75 * side);
}

vec3 leather(vec2 w, vec2 uv, float edgeIn, vec2 fc, float gloss) {
  vec2 v = voronoi(w * 0.55);
  float pebble = 1.0 - smoothstep(0.0, 0.8, v.x);
  float crease = smoothstep(0.0, mix(0.32, 0.22, gloss), v.y - v.x);
  float pores = fbm(w * 3.2);
  vec3 c = base * (0.80 + 0.20 * crease) * (0.90 + 0.16 * pebble) * (0.95 + 0.08 * pores * (1.0 - gloss));
  if (isKey > 0.5) {
    c *= 0.84 + 0.16 * smoothstep(0.0, 7.0, edgeIn);
    if (min(size.x, size.y) / dp > 20.0) {
      float along = fract((fc.x + fc.y) / dp / 2.7);
      float dash = step(0.38, along);
      float line = abs(edgeIn - 1.8);
      float st = (1.0 - smoothstep(0.32, 0.62, line)) * dash;
      float shade = (1.0 - smoothstep(0.3, 0.8, abs(edgeIn - 1.4))) * dash;
      vec3 thread = mix(base, vec3(0.96, 0.91, 0.82), 0.62 + 0.18 * dark);
      c = mix(c, c * 0.62, shade * 0.55);
      c = mix(c, thread, st * 0.92);
    }
  }
  return c;
}

vec4 material(vec2 fc) {
  vec2 w = (fc + origin) / dp;
  vec2 uv = fc / size;
  vec2 L = normalize(light + vec2(0.0001));
  float edgeIn = -sdRound(fc - size * 0.5, size * 0.5, radius) / dp;
  vec3 c = base;
  float a = 1.0;

  if (mode < -0.5) {
    c = base;
  } else if (isMode(0.0)) {
    // Liso: no escuro, um brilho leve no topo da face (KeyColors.sheen).
    c = mix(base, vec3(1.0), sheen * (1.0 - uv.y));
  } else if (isMode(1.0)) {
    c = leather(w, uv, edgeIn, fc, 0.0);
    c += (1.0 - uv.y) * 0.035 * isKey;
  } else if (isMode(6.0)) {
    c = leather(w, uv, edgeIn, fc, 1.0);
    vec2 v = voronoi(w * 0.55);
    float dome = 1.0 - smoothstep(0.0, 0.7, v.x);
    c += spot(uv, L, 5.0) * (0.07 + 0.17 * dome) * (0.6 + 0.4 * isKey);
    c += rimLight(fc, edgeIn, L, 1.4) * 0.25 * isKey;
  } else if (isMode(2.0)) {
    vec2 u = w / 0.9;
    vec2 cell = floor(u);
    vec2 f = fract(u);
    float chk = mod(cell.x + cell.y, 2.0);
    float h = mix(sin(f.y * 3.14159), sin(f.x * 3.14159), chk);
    float fiber = fbm(mix(w * vec2(9.0, 1.2), w * vec2(1.2, 9.0), chk));
    c *= 0.76 + 0.28 * h + 0.10 * (fiber - 0.5);
    c *= 0.95 + 0.08 * fbm(w * 0.25);
  } else if (isMode(3.0)) {
    if (isKey > 0.5) {
      // Reflexo e faixa contidos: o pior pixel atrás da letra ainda dá 4,5:1 (surfaceRange no Kotlin).
      vec3 tint = mix(base, vec3(1.0), 0.12 + 0.16 * (1.0 - uv.y));
      float band = (1.0 - smoothstep(0.0, 0.07, abs((uv.x * 0.55 + uv.y) - 0.5 + L.x * 0.25))) * 0.06;
      c = tint + band + rimLight(fc, edgeIn, L, 1.3) * 0.42 + spot(uv, L, 7.0) * 0.04;
      c -= (1.0 - smoothstep(0.0, 2.2, edgeIn)) * uv.y * 0.14;
      a = 0.80;
    } else {
      float blobs = fbm(w * 0.03 + vec2(3.1, 1.7));
      c = base * (0.70 + 0.55 * blobs) + (1.0 - uv.y) * 0.05;
      c += (hash(fc + origin) - 0.5) * 0.012;
    }
  } else if (isMode(10.0)) {
    float frost = (hash(fc + origin) - 0.5) * 0.06 + (fbm(w * 2.5) - 0.5) * 0.06;
    if (isKey > 0.5) {
      c = mix(base, vec3(1.0), 0.18 + 0.12 * (1.0 - uv.y)) + frost;
      c += rimLight(fc, edgeIn, L, 1.6) * 0.22 + spot(uv, L, 3.0) * 0.06;
      a = 0.88;
    } else {
      c = base * (0.90 + 0.14 * fbm(w * 0.03)) + frost * 0.6;
    }
  } else if (isMode(4.0)) {
    c = base * (0.84 + 0.30 * (1.0 - uv.y));
    if (isKey > 0.5) {
      c += spot(uv, L, 4.0) * 0.16;
      c += rimLight(fc, edgeIn, L, 1.2) * 0.42;
      c += (1.0 - smoothstep(0.0, 3.0, edgeIn)) * 0.03;
    } else {
      c += (1.0 - smoothstep(0.0, 0.22, abs(uv.x * 0.5 - uv.y + 0.15 + L.x * 0.2))) * 0.06;
    }
    c += (hash(fc + origin) - 0.5) * 0.006;
  } else if (isMode(5.0)) {
    c = base * (0.92 + 0.11 * (1.0 - uv.y));
    c += (hash(fc + origin) - 0.5) * 0.05;
    c *= 0.97 + 0.05 * fbm(w * 1.6);
    if (isKey > 0.5) c += rimLight(fc, edgeIn, L, 1.0) * 0.08;
  } else if (isMode(7.0)) {
    float g = dot(base, vec3(0.299, 0.587, 0.114));
    vec3 mb = mix(base, vec3(g), 0.35) * 1.05;
    float streak = noise(vec2(w.x * 0.08, w.y * 9.0)) * 0.6 + noise(vec2(w.x * 0.35, w.y * 34.0)) * 0.4;
    c = mb * (0.80 + 0.30 * streak);
    float q = (uv.x - (0.5 + L.x * 0.42)) * 3.2;
    float band = exp(-q * q);
    c += band * (0.08 + 0.04 * streak) * (0.25 + 0.75 * isKey);
    if (isKey > 0.5) {
      c += rimLight(fc, edgeIn, L, 1.1) * 0.35;
      c -= (1.0 - smoothstep(0.0, 1.6, edgeIn)) * (1.0 - clamp(dot(normalize(fc - size * 0.5 + 0.001), L), 0.0, 1.0)) * 0.12;
    }
  } else if (isMode(8.0)) {
    float t = uv.y + dot(uv - 0.5, L) * 0.45;
    // Cromo esfumaçado: o horizonte continua, numa faixa em que o texto claro fica com 4,5:1 (CHROME_* no Kotlin).
    vec3 sky = mix(vec3(0.44), vec3(0.36), smoothstep(0.0, 0.45, t));
    vec3 ground = mix(vec3(0.24), vec3(0.33), smoothstep(0.55, 1.0, t));
    vec3 env = mix(sky, ground, smoothstep(0.38, 0.62, t));
    vec3 tint = mix(vec3(1.0), base * 1.8 + 0.1, 0.38);
    c = env * tint * (0.75 + 0.25 * isKey);
    if (isKey > 0.5) {
      c += rimLight(fc, edgeIn, L, 1.0) * 0.5;
      c += spot(uv, L, 9.0) * 0.06;
    }
    c += (hash(fc + origin) - 0.5) * 0.008;
  } else if (isMode(9.0)) {
    c = base * (0.90 + 0.14 * (1.0 - uv.y));
    c += (hash(fc + origin) - 0.5) * 0.035;
    c += spot(uv, L, 2.2) * 0.045;
    if (isKey > 0.5) c += rimLight(fc, edgeIn, L, 1.0) * 0.16;
  }
  c = clamp(c, 0.0, 1.0);
  return vec4(c * a, a);
}

void main() {
  vec4 col = material(vFc);
  float m = 1.0;
  if (clipR >= 0.0) m = clamp(0.5 - sdRound(vFc - size * 0.5, size * 0.5, clipR), 0.0, 1.0);
  if (cutRect.z > 0.0) {
    float d = sdRound(vFc - (cutRect.xy + cutRect.zw * 0.5), cutRect.zw * 0.5, cutR);
    m *= clamp(0.5 + d, 0.0, 1.0);
  }
  gl_FragColor = col * m;
}`;

type Kind = 'char' | 'shift' | 'back' | 'sym' | 'emoji' | 'space' | 'enter';
interface Key { kind: Kind; label: string; row: number; x: number; w: number; hint?: string }

const ACCENTS: Record<string, string> = { a: 'á', e: 'é', i: 'í', o: 'ó', u: 'ú', c: 'ç', n: 'ñ' };
const NUM_SYMBOLS = ['!', '@', '#', '$', '%', '&', '*', '(', ')', '-'];
const LANG_LABEL: Record<string, string> = {
  'pt-BR': 'Português', 'pt-PT': 'Português', 'en-US': 'English', 'es-ES': 'Español', 'fr-FR': 'Français', 'de-DE': 'Deutsch', 'it-IT': 'Italiano',
};

/** KeyLayout.letters (com e sem a linha de números). */
const layout = (numberRow: boolean, language: string): Key[] => {
  const keys: Key[] = [];
  const o = numberRow ? 1 : 0;
  const chars = (s: string, row: number, x0: number, hint: (c: string, i: number) => string | undefined) =>
    [...s].forEach((c, i) => keys.push({ kind: 'char', label: c, row, x: x0 + i, w: 1, hint: hint(c, i) }));
  if (numberRow) chars('1234567890', 0, 0, (_, i) => NUM_SYMBOLS[i]);
  // Sem a linha de números, os números vão para o "segurar" da primeira linha (a dica mostra o número).
  chars('qwertyuiop', o, 0, (c, i) => (numberRow ? ACCENTS[c] : String((i + 1) % 10)));
  chars('asdfghjkl', o + 1, 0.5, (c) => ACCENTS[c]);
  keys.push({ kind: 'shift', label: '', row: o + 2, x: 0, w: 1.5 });
  chars('zxcvbnm', o + 2, 1.5, (c) => ACCENTS[c]);
  keys.push({ kind: 'back', label: '', row: o + 2, x: 8.5, w: 1.5 });
  const r = o + 3;
  keys.push(
    { kind: 'sym', label: '?123', row: r, x: 0, w: 1.5 },
    // Mesma ordem do Android (e do Gboard): vírgula antes do emoji.
    { kind: 'char', label: ',', row: r, x: 1.5, w: 1, hint: '@' },
    { kind: 'emoji', label: '', row: r, x: 2.5, w: 1 },
    { kind: 'space', label: LANG_LABEL[language] ?? 'Português', row: r, x: 3.5, w: 4 },
    { kind: 'char', label: '.', row: r, x: 7.5, w: 1, hint: '?' },
    { kind: 'enter', label: '', row: r, x: 8.5, w: 1.5 },
  );
  return keys;
};

// Ícones das teclas (traço como os Material Outlined do Android).
const SVG = (d: string, size: number, color: string, fill = false) =>
  `<svg viewBox="0 0 24 24" style="width:calc(var(--dp)*${size});height:calc(var(--dp)*${size})" aria-hidden="true">${
    fill ? `<path d="${d}" fill="${color}"/>` : `<path d="${d}" fill="none" stroke="${color}" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round"/>`}</svg>`;
const ICON = {
  shift: 'M12 4.5 4.5 12.5H9V19h6v-6.5h4.5z',
  back: 'M8.6 5.5H19a1.5 1.5 0 0 1 1.5 1.5v10a1.5 1.5 0 0 1-1.5 1.5H8.6L3.5 12zM11 9.5l5 5M16 9.5l-5 5',
  emoji: 'M12 20.5a8.5 8.5 0 1 0 0-17 8.5 8.5 0 0 0 0 17zM8.6 14.3c.8 1.3 2 2 3.4 2s2.6-.7 3.4-2M9.2 9.8h.01M14.8 9.8h.01',
  enter: 'M19 6v5a2 2 0 0 1-2 2H6M9.5 9.5 6 13l3.5 3.5',
  gear: 'M12 15.2a3.2 3.2 0 1 0 0-6.4 3.2 3.2 0 0 0 0 6.4zM19.4 13.5l1.6 1.2-1.8 3.1-1.9-.7a7 7 0 0 1-1.8 1l-.3 2H10.8l-.3-2a7 7 0 0 1-1.8-1l-1.9.7L5 14.7l1.6-1.2a7 7 0 0 1 0-3L5 9.3l1.8-3.1 1.9.7a7 7 0 0 1 1.8-1l.3-2h3.4l.3 2a7 7 0 0 1 1.8 1l1.9-.7 1.8 3.1-1.6 1.2a7 7 0 0 1 0 3z',
  mic: 'M12 14.5a3 3 0 0 0 3-3V6a3 3 0 1 0-6 0v5.5a3 3 0 0 0 3 3zm5.3-3a.8.8 0 0 1 1.6 0 6.9 6.9 0 0 1-6.1 6.8V20h2.4a.8.8 0 0 1 0 1.6H9.8a.8.8 0 0 1 0-1.6h2.4v-1.7a6.9 6.9 0 0 1-6.1-6.8.8.8 0 0 1 1.6 0 5.3 5.3 0 0 0 10.6 0z',
};

export interface PreviewOpts {
  theme: Theme;
  dark: boolean;
  kbSize: 'COMPACT' | 'NORMAL' | 'TALL';
  numberRow: boolean;
  toggleRight: boolean;
  language: string;
  /** Família CSS para as letras (fonte do teclado). */
  font: string;
  lightAngle: number;
}

/** Largura lógica do teclado em dp (um celular de ~6,7"). */
const W_DP = 384;
const FACTOR = { COMPACT: 0.88, NORMAL: 1, TALL: 1.1 };

/** Uma superfície para desenhar (px do canvas). */
interface Surface {
  x: number; y: number; w: number; h: number; color: string; isKey: boolean; mode: number;
  clipR: number; radius: number; originX: number; originY: number; sheen?: number;
  cut?: [number, number, number, number, number];
}

const UNIFORMS = ['uRect', 'uCanvas', 'size', 'origin', 'radius', 'base', 'dark', 'mode', 'isKey', 'dp', 'light', 'sheen', 'clipR', 'cutRect', 'cutR'];

/**
 * Um contexto WebGL com o programa dos materiais. Sem preserveDrawingBuffer: quem precisa da imagem
 * (miniaturas) copia logo depois de desenhar, na mesma tarefa. Contexto perdido → `ok = false` e avisa;
 * contexto devolvido → recria o programa e avisa de novo.
 */
class Renderer {
  canvas = document.createElement('canvas');
  gl: WebGLRenderingContext | null = null;
  loc: Record<string, WebGLUniformLocation | null> = {};
  ok = false;
  private listeners = new Set<() => void>();

  constructor() {
    this.canvas.className = 'kb-gl';
    this.canvas.setAttribute('aria-hidden', 'true');
    this.canvas.addEventListener('webglcontextlost', (e) => { e.preventDefault(); this.ok = false; this.notify(); });
    this.canvas.addEventListener('webglcontextrestored', () => { this.init(); this.notify(); });
    this.init();
  }

  onChange(cb: () => void) { this.listeners.add(cb); return () => this.listeners.delete(cb); }
  private notify() { for (const cb of this.listeners) cb(); }

  private init() {
    this.ok = false;
    try {
      const gl = this.gl ?? this.canvas.getContext('webgl', { premultipliedAlpha: true, alpha: true, antialias: false });
      if (!gl || gl.isContextLost()) return;
      const sh = (type: number, src: string) => {
        const s = gl.createShader(type)!;
        gl.shaderSource(s, src);
        gl.compileShader(s);
        if (!gl.getShaderParameter(s, gl.COMPILE_STATUS)) throw new Error(gl.getShaderInfoLog(s) ?? 'shader');
        return s;
      };
      const p = gl.createProgram()!;
      gl.attachShader(p, sh(gl.VERTEX_SHADER, VERT));
      gl.attachShader(p, sh(gl.FRAGMENT_SHADER, FRAG));
      gl.linkProgram(p);
      if (!gl.getProgramParameter(p, gl.LINK_STATUS)) throw new Error(gl.getProgramInfoLog(p) ?? 'link');
      gl.useProgram(p);
      const buf = gl.createBuffer();
      gl.bindBuffer(gl.ARRAY_BUFFER, buf);
      gl.bufferData(gl.ARRAY_BUFFER, new Float32Array([0, 0, 1, 0, 0, 1, 1, 1]), gl.STATIC_DRAW);
      const a = gl.getAttribLocation(p, 'aPos');
      gl.enableVertexAttribArray(a);
      gl.vertexAttribPointer(a, 2, gl.FLOAT, false, 0, 0);
      gl.enable(gl.BLEND);
      gl.blendFunc(gl.ONE, gl.ONE_MINUS_SRC_ALPHA);
      for (const n of UNIFORMS) this.loc[n] = gl.getUniformLocation(p, n);
      this.gl = gl;
      this.ok = true;
    } catch (e) {
      console.warn('[dita] sem WebGL para os materiais:', e);
      this.ok = false;
    }
  }

  /** Desenha as superfícies; devolve false se o contexto não está disponível. */
  draw(surfaces: Surface[], o: { pxPerDp: number; dark: boolean; angle: number }): boolean {
    const gl = this.gl;
    if (!this.ok || !gl || gl.isContextLost()) return false;
    const L = lightVector(o.angle);
    gl.viewport(0, 0, this.canvas.width, this.canvas.height);
    gl.clearColor(0, 0, 0, 0);
    gl.clear(gl.COLOR_BUFFER_BIT);
    const u = this.loc;
    gl.uniform2f(u.uCanvas!, this.canvas.width, this.canvas.height);
    gl.uniform1f(u.dark!, o.dark ? 1 : 0);
    gl.uniform1f(u.dp!, o.pxPerDp);
    gl.uniform2f(u.light!, L.x, L.y);
    for (const s of surfaces) {
      const c = rgb01(s.color);
      gl.uniform4f(u.uRect!, s.x, s.y, s.w, s.h);
      gl.uniform2f(u.size!, s.w, s.h);
      gl.uniform2f(u.origin!, s.originX, s.originY);
      gl.uniform1f(u.radius!, s.radius);
      gl.uniform3f(u.base!, c[0], c[1], c[2]);
      gl.uniform1f(u.mode!, s.mode);
      gl.uniform1f(u.isKey!, s.isKey ? 1 : 0);
      gl.uniform1f(u.sheen!, s.sheen ?? 0);
      gl.uniform1f(u.clipR!, s.clipR);
      const cut = s.cut ?? [0, 0, 0, 0, 0];
      gl.uniform4f(u.cutRect!, cut[0], cut[1], cut[2], cut[3]);
      gl.uniform1f(u.cutR!, cut[4]);
      gl.drawArrays(gl.TRIANGLE_STRIP, 0, 4);
    }
    return true;
  }
}

let previewR: Renderer | null = null;
let thumbR: Renderer | null = null;
const previewRenderer = () => (previewR ??= new Renderer());
const thumbRenderer = () => (thumbR ??= new Renderer());

/** Chamado quando o WebGL da prévia cai ou volta (quem chama remonta a prévia). */
export const onPreviewRendererChange = (cb: () => void) => previewRenderer().onChange(cb);
/** Chamado quando o WebGL das miniaturas cai ou volta (as imagens são refeitas). */
export const onThumbRendererChange = (cb: () => void) => thumbRenderer().onChange(cb);

// ---------- miniaturas (temas, acabamentos, logo) ----------

export interface ThumbSpec {
  /** Tamanho em px de CSS. */
  w: number;
  h: number;
  finish: string;
  color: string;
  dark: boolean;
  isKey: boolean;
  /** Raio dos cantos em px de CSS (0 = reto). */
  radius: number;
  /** Fundo por baixo (para o vidro da tecla compor). */
  under?: string;
  angle?: number;
}

const thumbCache = new Map<string, HTMLCanvasElement>();
const thumbKey = (t: ThumbSpec, dpr: number) => `${t.w}x${t.h}@${dpr}|${t.finish}|${t.color}|${t.dark}|${t.isKey}|${t.radius}|${t.under ?? ''}|${t.angle ?? 315}`;

/**
 * Uma superfície no material, guardada num canvas 2D (cópia do WebGL feita logo depois de desenhar),
 * no tamanho pedido e na densidade da tela. null sem WebGL (quem chama fica com a cor lisa).
 */
export const thumb = (t: ThumbSpec): HTMLCanvasElement | null => {
  const dpr = Math.min(window.devicePixelRatio || 1, 3);
  const key = thumbKey(t, dpr);
  const hit = thumbCache.get(key);
  if (hit) return hit;
  const r = thumbRenderer();
  if (!r.ok) return null;
  r.canvas.width = Math.round(t.w * dpr);
  r.canvas.height = Math.round(t.h * dpr);
  const W = r.canvas.width, H = r.canvas.height;
  const mode = FINISH_CODE[t.finish] ?? 0;
  const surfaces: Surface[] = [];
  if (t.under) surfaces.push({ x: 0, y: 0, w: W, h: H, color: t.under, isKey: false, mode: -1, clipR: t.radius * dpr, radius: t.radius * dpr, originX: 0, originY: 0 });
  surfaces.push({ x: 0, y: 0, w: W, h: H, color: t.color, isKey: t.isKey, mode, clipR: t.radius > 0 ? t.radius * dpr : -1, radius: t.radius * dpr, originX: 0, originY: 0 });
  // A textura usa dp: nas miniaturas, 1 px de CSS = 1 dp (o mesmo grão do teclado).
  if (!r.draw(surfaces, { pxPerDp: dpr, dark: t.dark, angle: t.angle ?? 315 })) return null;
  const c = document.createElement('canvas');
  c.width = W;
  c.height = H;
  c.getContext('2d')?.drawImage(r.canvas, 0, 0);
  if (thumbCache.size > 400) thumbCache.clear();
  thumbCache.set(key, c);
  return c;
};

/** Pinta a miniatura em `target` (um <canvas> da página). false = sem WebGL: fica a cor de fundo do CSS. */
export const drawThumb = (target: HTMLCanvasElement, t: ThumbSpec): boolean => {
  const src = thumb(t);
  if (!src) { target.width = 0; target.height = 0; return false; }
  target.width = src.width;
  target.height = src.height;
  const ctx = target.getContext('2d');
  if (!ctx) return false;
  ctx.clearRect(0, 0, src.width, src.height);
  ctx.drawImage(src, 0, 0);
  return true;
};

/** Esquece as miniaturas (o contexto caiu ou mudou a densidade da tela). */
export const clearThumbs = () => thumbCache.clear();

// ---------- a prévia ----------

export interface PreviewOpts {
  theme: Theme;
  dark: boolean;
  kbSize: 'COMPACT' | 'NORMAL' | 'TALL';
  numberRow: boolean;
  toggleRight: boolean;
  language: string;
  /** Família CSS para as letras (fonte do teclado). */
  font: string;
  lightAngle: number;
}

export interface PreviewHandle {
  /** 'gl' = WebGL com os materiais; 'css' = a mesma prévia em CSS (sem WebGL ou contexto perdido). */
  mode: 'gl' | 'css';
  /** Redesenha só a luz (o resto fica igual). */
  setLight: (angle: number) => void;
  /** Tecla apertada (índice) ou null: afunda 1,5 dp, cor de tecla pressionada. */
  press: (i: number | null) => void;
}

const finishClass = (f: string) => `finish-${f.toLowerCase().replaceAll('_', '-')}`;

/**
 * Monta a prévia dentro de `host`: WebGL quando dá, senão a mesma prévia em CSS (`forceCss` também).
 */
export const mountPreview = (host: HTMLElement, o: PreviewOpts, forceCss = false): PreviewHandle => {
  const r = previewRenderer();
  const gl = !forceCss && r.ok;
  const p: Palette = derive(o.theme, o.dark);
  const finish = o.theme.finish || 'FLAT';
  const mode = FINISH_CODE[finish] ?? 0;
  const f = FACTOR[o.kbSize] ?? 1;
  const strip = 44 * f;
  const rows = (o.numberRow ? [40, 48, 48, 48, 48] : [48, 48, 48, 48]).map((h) => h * f);
  const compact = rows[rows.length - 1]! < 44;
  const keysTop = strip;
  const H_DP = strip + rows.reduce((a, b) => a + b, 0) + 6;
  const keys = layout(o.numberRow, o.language);
  const cellW = W_DP / 10;
  const padX = 3;
  const padY = compact ? 3 : 4;
  const kr = compact ? 8 : 9;
  const textured = finish !== 'FLAT';
  const rowTop = (i: number) => keysTop + rows.slice(0, i).reduce((a, b) => a + b, 0);
  let pressed: number | null = null;
  let angle = o.lightAngle;

  const cssW = host.clientWidth || 520;
  const cssPerDp = cssW / W_DP;
  const dpr = Math.min(window.devicePixelRatio || 1, 3);
  const pxPerDp = cssPerDp * dpr;

  // Cores de cada tecla (as mesmas do KeyView): face, apertada e borda de baixo.
  const colorsOf = (k: Key, down: boolean) => {
    const special = k.kind !== 'char' && k.kind !== 'space';
    const enter = k.kind === 'enter';
    const face = enter ? (down ? lerp(p.accent, '#000000', 0.12) : p.accent)
      : special ? (down ? lerp(p.special, p.specialLabel, 0.12) : p.special)
      : down ? p.keyPressed : p.key;
    const edge = enter ? lerp(p.accent, '#000000', 0.25) : special ? p.specialEdge : p.edge;
    return { face, edge, special, enter };
  };

  // ---- camada de texto (em dp, via --dp) ----
  const shadow = (col: string) => (textured && luminance(col) > 0.5 ? `text-shadow:0 calc(var(--dp)*1.5) calc(var(--dp)*1.5) rgba(0,0,0,.45);` : '');
  const stitched = finish === 'LEATHER' || finish === 'LEATHER_GLOSS';
  const at = (x: number, y: number, w: number, h: number) => `left:calc(var(--dp)*${x});top:calc(var(--dp)*${y});width:calc(var(--dp)*${w});height:calc(var(--dp)*${h})`;
  const keyHtml = keys.map((k, i) => {
    const x = k.x * cellW + padX;
    const y = rowTop(k.row) + padY;
    const w = k.w * cellW - 2 * padX;
    const h = rows[k.row]! - 2 * padY - 1.5; // face: a borda de baixo ocupa 1,5 dp
    const ink = k.kind === 'enter' ? p.accentText : k.kind === 'char' || k.kind === 'space' ? p.label : p.specialLabel;
    let inner = '';
    if (k.kind === 'char') {
      const digitRow = k.row === 0 && /\d/.test(k.label) && o.numberRow;
      const size = digitRow ? Math.min(compact ? 15 : 17, h * 0.6) : compact ? Math.min(19, h * 0.72) : /[a-z]/.test(k.label) ? 22 : 21;
      // Pontuação baixa senta na linha de base (sem a descida de 1,5 dp das letras). No Android a caixa
      // do texto é ascendente + descendente; aqui (line-height 1) a vírgula cairia ~2 dp mais baixo.
      // Linha de números: algarismo menor, centrado como as outras teclas; a dica fica no mesmo canto.
      const dy = digitRow ? (h < 26 ? 0 : 1.5) : k.label === ',' ? -2.5 : k.label === '.' ? -1 : 1.5;
      const dx = 0;
      inner = `<span class="kl" style="font-size:calc(var(--dp)*${size});color:${p.label};transform:translate(calc(var(--dp)*${dx}),calc(var(--dp)*${dy}));${shadow(p.label)}">${k.label}</span>`;
      if (k.hint) {
        inner += `<span class="kh" style="top:calc(var(--dp)*${stitched ? 3 : 2});right:calc(var(--dp)*${stitched ? 3.5 : 2.5});min-width:calc(var(--dp)*10);height:calc(var(--dp)*10);font-size:calc(var(--dp)*${digitRow ? 8 : 9});color:${p.hint};${shadow(p.hint)}">${k.hint}</span>`;
      }
    } else if (k.kind === 'space') {
      // "Português" na cor das letras com 72% (ou mais, até chegar a 4,5:1 no pior pixel do material).
      inner = `<span class="kl" style="font-size:calc(var(--dp)*13);color:${p.label};opacity:${p.spaceAlpha};${shadow(p.label)}">${k.label}</span>`;
    } else if (k.kind === 'sym') {
      inner = `<span class="kl" style="font-size:calc(var(--dp)*15);font-weight:500;color:${ink};${shadow(ink)}">${k.label}</span>`;
    } else {
      const d = k.kind === 'shift' ? ICON.shift : k.kind === 'back' ? ICON.back : k.kind === 'emoji' ? ICON.emoji : ICON.enter;
      inner = SVG(d, k.kind === 'enter' ? 24 : 22, ink);
    }
    return `<span class="kk" data-k="${i}" style="${at(x, y, w, h)}">${inner}</span>`;
  }).join('');
  // Barra: engrenagem (cor sobre o fundo) e microfone num disco da cor da tecla, na cor principal;
  // "Microfone à direita" desligado troca os dois de lado. Divisores de 1 dp entre as sugestões.
  const gearX = o.toggleRight ? 6 : W_DP - 6 - 44;
  const micX = o.toggleRight ? W_DP - 6 - 44 : 6;
  const div = `<i class="kb-div" style="width:calc(var(--dp)*1);height:calc(var(--dp)*18);background:${p.onBoardHint}"></i>`;
  const sugg = (t: string, b = false) => `<${b ? 'b' : 'span'} style="font-size:calc(var(--dp)*15)">${t}</${b ? 'b' : 'span'}>`;
  const bar = `
    <span class="kb-ico" style="${at(gearX, 0, 44, strip)}">${SVG(ICON.gear, 22, p.onBoard)}</span>
    <span class="kb-sugg" style="${at(56, 0, W_DP - 112, strip)};color:${p.onBoard}">${sugg('dita')}${div}${sugg('ditado', true)}${div}${sugg('ditar')}</span>
    <span class="kb-ico" style="${at(micX, 0, 44, strip)}"><span class="kb-mic" style="width:calc(var(--dp)*36);height:calc(var(--dp)*36);background:${p.key}">${SVG(ICON.mic, 20, p.micTint, true)}</span></span>`;

  // ---- faces em CSS (só sem WebGL): mesma geometria, cores e acabamento aproximado ----
  const cssFaces = () => {
    const faces = keys.map((k, i) => {
      const { face, edge, special, enter } = colorsOf(k, false);
      const cx = k.x * cellW + padX;
      const cy = rowTop(k.row) + padY;
      const cw = k.w * cellW - 2 * padX;
      const ch = rows[k.row]! - 2 * padY - 1.5;
      return `<span class="kf ${special ? 'sp' : ''} ${enter ? 'enter' : ''}" data-f="${i}" style="${at(cx, cy, cw, ch)};background-color:${face};--kb-key:${face};--kb-edge:${edge};border-radius:calc(var(--dp)*${kr})"></span>`;
    }).join('');
    return `<div class="kb-css ${finishClass(finish)} ${o.dark ? 'dark' : 'light'}" style="background-color:${p.board};--kb-text:${p.label};--kb-accent:${p.accent}">${faces}</div>`;
  };

  host.innerHTML = `<div class="kb-wrap ${gl ? 'is-gl' : 'is-css'}" style="--dp:${cssPerDp}px;height:${H_DP * cssPerDp}px;font-family:${o.font}"></div>`;
  const wrap = host.firstElementChild as HTMLElement;
  if (gl) {
    r.canvas.width = Math.round(W_DP * pxPerDp);
    r.canvas.height = Math.round(H_DP * pxPerDp);
    r.canvas.style.width = `${cssW}px`;
    r.canvas.style.height = `${H_DP * cssPerDp}px`;
    wrap.append(r.canvas);
  } else {
    wrap.insertAdjacentHTML('beforeend', cssFaces());
  }
  wrap.insertAdjacentHTML('beforeend', `<div class="kb-text">${bar}${keyHtml}</div>`);
  const setCssLight = (a: number) => {
    const v = lightVector(a);
    wrap.style.setProperty('--la', `${a}deg`);
    wrap.style.setProperty('--lpx', `${v.px}%`);
    wrap.style.setProperty('--lpy', `${v.py}%`);
  };

  // ---- superfícies (px do canvas) ----
  const build = (): Surface[] => {
    const s: Surface[] = [];
    const D = pxPerDp;
    s.push({ x: 0, y: 0, w: W_DP * D, h: H_DP * D, color: p.board, isKey: false, mode, clipR: -1, radius: 0, originX: 0, originY: 0 });
    keys.forEach((k, i) => {
      const down = pressed === i;
      const sink = down ? 1.5 : 0;
      const cx = k.x * cellW + padX;
      const cy = rowTop(k.row) + padY;
      const cw = k.w * cellW - 2 * padX;
      const ch = rows[k.row]! - 2 * padY;
      const { face, edge, enter } = colorsOf(k, down);
      // Borda de baixo: só a faixa abaixo da face (nunca por trás dela: o vidro não mostra sombra atravessando).
      s.push({
        x: cx * D, y: (cy + 2) * D, w: cw * D, h: (ch - 2) * D, color: edge, isKey: true, mode: -1, clipR: kr * D, radius: kr * D, originX: 0, originY: 0,
        cut: [0, (sink - 2) * D, cw * D, (ch - 1.5) * D, kr * D],
      });
      s.push({
        x: cx * D, y: (cy + sink) * D, w: cw * D, h: (ch - 1.5) * D, color: face, isKey: true, mode, clipR: kr * D, radius: kr * D,
        originX: k.x * cellW * D, originY: (rowTop(k.row) - keysTop) * D, sheen: enter ? 0 : p.sheen,
      });
    });
    return s;
  };

  const draw = () => {
    if (gl) r.draw(build(), { pxPerDp, dark: o.dark, angle });
    else {
      setCssLight(angle);
      wrap.querySelectorAll<HTMLElement>('.kf').forEach((el) => el.classList.toggle('down', Number(el.dataset.f) === pressed));
    }
  };
  draw();

  // Toque com resposta: a tecla afunda enquanto o ponteiro está nela.
  const text = wrap.querySelector<HTMLElement>('.kb-text')!;
  text.addEventListener('pointerdown', (e) => {
    const k = (e.target as HTMLElement).closest<HTMLElement>('.kk');
    if (!k) return;
    pressed = Number(k.dataset.k);
    k.classList.add('down');
    draw();
    const up = () => { pressed = null; k.classList.remove('down'); draw(); window.removeEventListener('pointerup', up); window.removeEventListener('pointercancel', up); };
    window.addEventListener('pointerup', up);
    window.addEventListener('pointercancel', up);
  });

  return {
    mode: gl ? 'gl' : 'css',
    setLight: (a: number) => { if (a === angle) return; angle = a; draw(); },
    press: (i) => { pressed = i; draw(); },
  };
};
