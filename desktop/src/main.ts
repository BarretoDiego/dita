import { Channel, invoke } from '@tauri-apps/api/core';
import { listen } from '@tauri-apps/api/event';
import themesFile from '../../shared/themes.json';
import './styles.css';
import {
  ACCENTS, BASES, DEFAULT_THEME, KEYS,
  appColors, brandColors, derive, isColor, isGlossy, lightVector, luminance, resolveDark,
} from './theme.ts';
import type { Finish, Mode, NamedTheme, Theme } from './theme.ts';
import { clearThumbs, drawThumb, mountPreview, onPreviewRendererChange, onThumbRendererChange } from './preview.ts';
import type { PreviewHandle, ThumbSpec } from './preview.ts';
import { decodeThemeCode, encodeThemeCode, shareText } from './share.ts';
import {
  MAX_PINNED, SHORTCUTS,
  canPin, enabledKnown, isDefault, isEnabled, isPinned, mergeShortcuts, move, normalize, panel, pinnedKnown, prefsOf,
  resetToDefault, setEnabled, setPinned, shortcutDef, shortcutsSummary, strip,
} from './shortcuts.ts';
import type { ShortcutPrefs } from './shortcuts.ts';
import { SHORTCUT_ICONS, UI_ICONS } from './shortcut-icons.ts';

// ---------- tipos vindos do Rust ----------

interface RelayState { running: boolean; pid?: number; startedAt?: number; exitCode?: number; lastError?: string }
interface ConfigView {
  clipHub: string; clipPeer: string; clipHubs: string[];
  deviceName: string; relayPort: number; tailscaleEnabled: boolean; tailscaleHttpsPort: number;
  lanEnabled: boolean; lanPort: number; customUrls: string[]; hasGeminiKey: boolean; localModelPath: string;
  nodePath: string; relayDir: string; autoStartRelay: boolean; menuBarOnly: boolean;
  writing: { enabled: boolean; defaultAgent?: string; models?: Record<string,string>; ollamaUrl: string; ollamaModel: string; apiBase: string; apiModel: string };
  hasWritingApiKey: boolean; writingKeyAgents?: string[];
}
interface Overview { relay: RelayState; healthy: boolean; version?: string; relayDir?: string; config: ConfigView; configDir: string; os: string }
interface Check { ok: boolean; found: boolean; detail: string; path?: string; version?: string; hint?: string }
interface Checks { nativeRelay: boolean; node: Check; codex: Check; claude: Check; ffmpeg: Check; localModel: Check }
interface TsStatus {
  installed: boolean; cliPath?: string; backendState: string; loggedIn: boolean; running: boolean;
  dnsName?: string; tailnet?: string; httpsEnabled: boolean; authUrl?: string; error?: string;
}
interface PairUrl { kind: 'tailscale' | 'lan' | 'custom'; url: string }
interface InstallPlan { url: string; run?: string; manual?: string; note: string }
interface NetworkView { tailscale: TsStatus; tailscaleUrl?: string; serveError?: string; lanIps: string[]; fingerprint?: string; urls: PairUrl[]; install: InstallPlan }
interface PairView { uri: string; svg: string; urls: PairUrl[]; fingerprint?: string; expiresAt: string; name: string; server?: string }
interface PendingRequest { requestId: string; device: string; code: string; createdAt: string; expiresAt: string }
interface Device { id: string; name: string; createdAt: string; lastSeenAt?: string }
/** `server`: nome do outro computador que atende o celular (a lista e o perfil são de lá). */
interface DevicesView { server?: string; devices: Device[] }
interface ProfileState { version: number; updatedAt: number; profile: Profile; server?: string }
interface Profile {
  theme?: Theme; customThemes?: NamedTheme[]; language?: string; postprocess?: boolean; dictionary?: string;
  defaultProvider?: Provider; enabledProviders?: Provider[]; openIn?: 'KEYS' | 'VOICE' | 'LAST';
  rewriteEnabled?: boolean; rewriteAgent?: string; autoCorrect?: boolean; glide?: boolean; haptics?: boolean; learn?: boolean; toggleRight?: boolean; kbSize?: 'COMPACT' | 'NORMAL' | 'TALL'; numberRow?: boolean;
  /** Luz segue o movimento do celular. */
  lightMotion?: boolean;
  /** Graus horários a partir do topo (315 = de cima à esquerda). */
  lightAngle?: number;
  /** Fonte das teclas (catálogo do Android: system, bricolage, atkinson…; "user-…" = importada no celular). */
  keyFont?: string;
  /** Atalhos: ligados na ordem do painel e os fixos na barra (até 4). Ids desconhecidos ficam guardados. */
  shortcuts?: ShortcutPrefs;
  [k: string]: unknown;
}
type Provider = 'chatgpt' | 'claude' | 'gemini' | 'local';
/** Área de transferência compartilhada (clipsync.rs). `snippet` é só um trecho curto, nunca o texto inteiro. */
interface ClipItem { snippet: string; at: number; device: string }
interface ClipStatus {
  enabled: boolean; conn: 'off' | 'connecting' | 'connected' | 'error' | 'outdated'; message: string; server?: string;
  lastSent?: ClipItem; lastReceived?: ClipItem; lastSkipped?: string; hiddenDetection: boolean;
}

const THEMES = themesFile as { presets: NamedTheme[]; finishes: string[]; finishLabels: Record<string, string> };
const PRESETS = THEMES.presets;
/** Acabamentos e rótulos vêm de shared/themes.json (mesma fonte do Android). */
const FINISHES = THEMES.finishes.map((id) => ({ id, label: THEMES.finishLabels[id] ?? id }));
const finishLabel = (id: string) => THEMES.finishLabels[id] ?? id;
const PROVIDERS: { id: Provider; label: string }[] = [
  { id: 'chatgpt', label: 'GPT' }, { id: 'claude', label: 'Claude' }, { id: 'gemini', label: 'Gemini' }, { id: 'local', label: 'Local' },
];
/**
 * Catálogo de fontes das teclas (KeyFonts.catalog no Android). As baixáveis vêm do mesmo arquivo do
 * Android (google/fonts num commit fixo, SHA-256 conferido no Rust) e entram na prévia com FontFace.
 */
const KEY_FONTS: { id: string; name: string; css: string; download?: boolean }[] = [
  { id: 'system', name: 'Sistema (a do celular)', css: "system-ui, -apple-system, Roboto, 'Segoe UI', sans-serif" },
  { id: 'bricolage', name: 'Bricolage Grotesque (a da marca)', css: "'Bricolage Grotesque', system-ui, sans-serif" },
  { id: 'atkinson', name: 'Atkinson Hyperlegible (leitura fácil)', css: 'system-ui, sans-serif', download: true },
  { id: 'inter', name: 'Inter (neutra e nítida)', css: 'system-ui, sans-serif', download: true },
  { id: 'lexend', name: 'Lexend (larga e arejada)', css: 'system-ui, sans-serif', download: true },
  { id: 'nunito', name: 'Nunito (redonda)', css: 'system-ui, sans-serif', download: true },
  { id: 'jetbrains', name: 'JetBrains Mono (monoespaçada)', css: 'ui-monospace, monospace', download: true },
  { id: 'fraunces', name: 'Fraunces (serifada)', css: 'Georgia, serif', download: true },
];
const fontState = new Map<string, 'loading' | 'ready' | 'error'>();
const fontFamilyName = (id: string) => `DitaKey ${id}`;
const fontCss = (id?: string) => {
  const f = KEY_FONTS.find((x) => x.id === id) ?? KEY_FONTS[0]!;
  return f.download && fontState.get(f.id) === 'ready' ? `'${fontFamilyName(f.id)}', ${f.css}` : f.css;
};
/** Baixa (uma vez, pelo Rust) e registra a fonte do catálogo; redesenha a prévia quando chega. */
const ensureKeyFont = async (id?: string) => {
  const f = KEY_FONTS.find((x) => x.id === id);
  if (!f?.download || fontState.has(f.id)) return;
  fontState.set(f.id, 'loading');
  updateFontNote();
  try {
    const buf = await invoke<ArrayBuffer>('key_font', { id: f.id });
    const face = new FontFace(fontFamilyName(f.id), buf, { weight: '100 900' });
    await face.load();
    document.fonts.add(face);
    fontState.set(f.id, 'ready');
  } catch (e) {
    console.warn('[dita] fonte', f.id, e);
    fontState.set(f.id, 'error');
  }
  updateFontNote();
  if (state.screen === 'teclado') { renderPreview(); renderThemeEditor(); }
  if (state.screen === 'atalhos') scPreview(scPrefs());
};
const updateFontNote = () => {
  const el = document.getElementById('font-note');
  if (!el) return;
  const id = (state.draft ?? state.profile.profile).keyFont ?? 'system';
  const st = fontState.get(id);
  el.textContent = st === 'loading' ? 'Baixando a fonte para a prévia…'
    : st === 'error' ? 'Não deu para baixar a fonte agora: a prévia usa uma parecida. No celular ela é baixada na primeira vez.'
    : KEY_FONTS.find((x) => x.id === id)?.download ? 'A prévia usa o mesmo arquivo do celular (baixado uma vez e conferido).'
    : 'No celular, as fontes do catálogo são baixadas na primeira vez.';
};

// ---------- utilidades ----------

const $ = <T extends HTMLElement = HTMLElement>(sel: string, root: ParentNode = document) => root.querySelector<T>(sel)!;
const $$ = <T extends HTMLElement = HTMLElement>(sel: string, root: ParentNode = document) => [...root.querySelectorAll<T>(sel)];
const esc = (s: unknown) => String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c]!);
const call = <T>(cmd: string, args?: Record<string, unknown>) => invoke<T>(cmd, args);
const errText = (e: unknown) => (typeof e === 'string' ? e : e instanceof Error ? e.message : JSON.stringify(e));
const reducedMotion = window.matchMedia('(prefers-reduced-motion: reduce)');

// Ícones: uma família só, de traço (24×24, 1,75), em SVG embutido.
const IC: Record<string, string> = {
  home: 'M3.5 10.5 12 4l8.5 6.5V19a1.5 1.5 0 0 1-1.5 1.5h-4v-6h-6v6H5A1.5 1.5 0 0 1 3.5 19z',
  wifi: 'M2.5 9a14 14 0 0 1 19 0M5.5 12.5a9.5 9.5 0 0 1 13 0M8.5 16a5 5 0 0 1 7 0M12 19.5h.01',
  shield: 'M12 3 4.5 6v5.5c0 4.6 3.2 8.3 7.5 9.5 4.3-1.2 7.5-4.9 7.5-9.5V6zM9 12l2 2 4-4',
  devices: 'M3 6.5A1.5 1.5 0 0 1 4.5 5h11A1.5 1.5 0 0 1 17 6.5V9M3 6.5V15h10M1.5 18h11.5M17.5 11h3a1 1 0 0 1 1 1v7a1 1 0 0 1-1 1h-3a1 1 0 0 1-1-1v-7a1 1 0 0 1 1-1z',
  qr: 'M4 4h6v6H4zM14 4h6v6h-6zM4 14h6v6H4zM14 14h2.5v2.5H14zM17.5 17.5H20V20h-2.5zM14 20h.01M20 14h.01',
  keyboard: 'M3.5 6h17A1.5 1.5 0 0 1 22 7.5v9a1.5 1.5 0 0 1-1.5 1.5h-17A1.5 1.5 0 0 1 2 16.5v-9A1.5 1.5 0 0 1 3.5 6zM6.5 10h.01M10 10h.01M14 10h.01M17.5 10h.01M6.5 13.5h.01M17.5 13.5h.01M9.5 14h5',
  logs: 'M9 6h11M9 12h11M9 18h11M4.5 6h.01M4.5 12h.01M4.5 18h.01',
  check: 'M5 12.5l4.5 4.5L19 7.5',
  alert: 'M12 7.5v6M12 17h.01',
  minus: 'M7 12h10',
  phone: 'M8 2.5h8A1.5 1.5 0 0 1 17.5 4v16a1.5 1.5 0 0 1-1.5 1.5H8A1.5 1.5 0 0 1 6.5 20V4A1.5 1.5 0 0 1 8 2.5zM11 18.5h2',
  refresh: 'M20 11a8 8 0 1 0-2.3 5.7M20 4.5V11h-6.5',
  power: 'M12 3v8M6.4 6.4a8 8 0 1 0 11.2 0',
  copy: 'M9 9h10.5v10.5H9zM15 9V4.5H4.5V15H9',
  chevron: 'M9 6l6 6-6 6',
  plus: 'M12 5v14M5 12h14',
  close: 'M6 6l12 12M18 6 6 18',
  download: 'M12 4v11M7 10l5 5 5-5M5 20h14',
  terminal: 'M4 5h16v14H4zM8 9.5l2.5 2.5L8 14.5M12.5 14.5h3.5',
  external: 'M14 4h6v6M20 4l-9 9M18 14v5a1 1 0 0 1-1 1H5a1 1 0 0 1-1-1V7a1 1 0 0 1 1-1h5',
  star: 'M12 3.5l2.6 5.3 5.9.9-4.3 4.1 1 5.8L12 16.9l-5.2 2.7 1-5.8-4.3-4.1 5.9-.9z',
  laptop: 'M5 6.5A1.5 1.5 0 0 1 6.5 5h11A1.5 1.5 0 0 1 19 6.5V15H5zM2.5 18h19',
  server: 'M4 5.5A1.5 1.5 0 0 1 5.5 4h13A1.5 1.5 0 0 1 20 5.5v4a1.5 1.5 0 0 1-1.5 1.5h-13A1.5 1.5 0 0 1 4 9.5zM4 14.5A1.5 1.5 0 0 1 5.5 13h13a1.5 1.5 0 0 1 1.5 1.5v4a1.5 1.5 0 0 1-1.5 1.5h-13A1.5 1.5 0 0 1 4 18.5zM8 7.5h.01M8 16.5h.01',
  desktop: 'M3 5.5A1.5 1.5 0 0 1 4.5 4h15A1.5 1.5 0 0 1 21 5.5v9a1.5 1.5 0 0 1-1.5 1.5h-15A1.5 1.5 0 0 1 3 14.5zM9 20h6M12 16v4',
  other: 'M12 20a8 8 0 1 0 0-16 8 8 0 0 0 0 16zM12 8v4l2.5 2',
  key: 'M14.5 9.5a4 4 0 1 1-1.2-2.8M14.5 9.5 21 16v3.5h-3V17h-2.5v-2.5L13.3 12.3',
};
const ico = (name: string, cls = '') => `<svg class="ic ${cls}" viewBox="0 0 24 24" aria-hidden="true"><path d="${IC[name] ?? IC.other}"/></svg>`;

let toastTimer = 0;
const toast = (msg: string, kind: 'ok' | 'err' = 'ok') => {
  const t = $('#toast');
  t.innerHTML = `${ico(kind === 'ok' ? 'check' : 'alert')}<span>${esc(msg)}</span>`;
  t.className = `show ${kind}`;
  clearTimeout(toastTimer);
  toastTimer = window.setTimeout(() => (t.className = kind), kind === 'err' ? 6000 : 3000);
};

const run = async (btn: HTMLButtonElement | null, fn: () => Promise<unknown>, ok?: string) => {
  if (btn) { btn.disabled = true; btn.classList.add('busy'); }
  try {
    await fn();
    if (ok) toast(ok);
  } catch (e) {
    toast(errText(e), 'err');
  } finally {
    if (btn) { btn.disabled = false; btn.classList.remove('busy'); }
  }
};

const copy = async (text: string) => {
  try {
    await navigator.clipboard.writeText(text);
  } catch {
    const ta = document.createElement('textarea');
    ta.value = text;
    document.body.append(ta);
    ta.select();
    document.execCommand('copy');
    ta.remove();
  }
  toast('Copiado');
};

const fmtDate = (iso?: string) => {
  if (!iso) return '—';
  const d = new Date(iso);
  return Number.isNaN(d.getTime()) ? '—' : d.toLocaleString('pt-BR', { dateStyle: 'short', timeStyle: 'short' });
};

const icon = (ok: boolean, found = ok) => `<span class="status-ico ${ok ? 'ok' : found ? 'warn' : 'off'}" aria-hidden="true">${ico(ok ? 'check' : found ? 'alert' : 'minus')}</span>`;

/** Interruptor. Sem rótulo visível, `aria` dá o nome (cada um o seu: "Usar a Tailscale", "Usar o mesmo Wi-Fi"). */
const toggle = (id: string, checked: boolean, label: string, sub = '', aria = '') =>
  `<label class="switch-row"><span>${label ? `<b>${esc(label)}</b>` : ''}${sub ? `<small>${sub}</small>` : ''}</span><input type="checkbox" role="switch" id="${id}" ${checked ? 'checked' : ''} ${label ? '' : `aria-label="${esc(aria || 'Ligar')}"`}><i class="switch" aria-hidden="true"></i></label>`;

/** Linhas de carregamento (brilho passando). */
const skel = (n = 3) => `<div class="skel" aria-busy="true" aria-label="Carregando">${Array.from({ length: n }, (_, i) => `<div class="sk-row"><span class="sk sk-dot"></span><span class="grow"><span class="sk" style="width:${58 - i * 9}%"></span><span class="sk sm" style="width:${36 + i * 7}%"></span></span></div>`).join('')}</div>`;

/** Controle segmentado com indicador que desliza até a opção escolhida. */
const seg = (id: string, opts: [string, string][], cur: string, label: string) => {
  const has = opts.some(([v]) => v === cur);
  return `<div class="seg" id="${id}" role="radiogroup" aria-label="${esc(label)}"><i class="seg-ind" aria-hidden="true"></i>${opts.map(([v, l], i) => {
    const on = v === cur;
    return `<button type="button" role="radio" aria-checked="${on}" tabindex="${on || (!has && i === 0) ? 0 : -1}" data-v="${esc(v)}" class="${on ? 'on' : ''}">${esc(l)}</button>`;
  }).join('')}</div>`;
};
// Segmentado como radiogroup de verdade: Tab entra na opção escolhida; setas, Home e End trocam e escolhem.
document.addEventListener('keydown', (e) => {
  const b = (e.target as HTMLElement | null)?.closest?.<HTMLButtonElement>('.seg button[role="radio"]');
  if (!b) return;
  const all = $$<HTMLButtonElement>('button[role="radio"]', b.parentElement!);
  const i = all.indexOf(b);
  const to = e.key === 'ArrowRight' || e.key === 'ArrowDown' ? (i + 1) % all.length
    : e.key === 'ArrowLeft' || e.key === 'ArrowUp' ? (i - 1 + all.length) % all.length
    : e.key === 'Home' ? 0 : e.key === 'End' ? all.length - 1 : -1;
  if (to < 0) return;
  e.preventDefault();
  all[to]!.focus();
  all[to]!.click();
});
const placeSeg = (el: HTMLElement, instant = false) => {
  const on = el.querySelector<HTMLElement>('button.on');
  const ind = el.querySelector<HTMLElement>('.seg-ind');
  if (!ind) return;
  if (!on) { ind.style.opacity = '0'; return; }
  if (instant) ind.classList.add('instant');
  ind.style.opacity = '1';
  ind.style.width = `${on.offsetWidth}px`;
  ind.style.transform = `translateX(${on.offsetLeft - 3}px)`;
  if (instant) requestAnimationFrame(() => requestAnimationFrame(() => ind.classList.remove('instant')));
};
const segPick = (el: HTMLElement, b: HTMLElement) => {
  $$('button', el).forEach((x) => { x.classList.toggle('on', x === b); x.setAttribute('aria-checked', String(x === b)); x.tabIndex = x === b ? 0 : -1; });
  placeSeg(el);
};
const initSegs = (root: ParentNode) => $$('.seg', root).forEach((s) => placeSeg(s, true));

// ---------- diálogos (<dialog> + showModal: foco preso, Esc, foco volta para quem abriu) ----------

interface Modal { el: HTMLDialogElement; box: HTMLElement; close: () => void }

const modal = (html: string, opts: { onClose?: () => void; cls?: string; canClose?: () => boolean; onCancel?: () => void; label?: string } = {}): Modal => {
  const prev = document.activeElement as HTMLElement | null;
  const d = document.createElement('dialog');
  d.className = `modal ${opts.cls ?? ''}`;
  if (opts.label) d.setAttribute('aria-label', opts.label);
  d.innerHTML = `<div class="modal-box">${html}</div>`;
  const box = d.firstElementChild as HTMLElement;
  let closed = false;
  const close = () => {
    if (closed) return;
    closed = true;
    const done = () => {
      if (!d.isConnected) return;
      d.close();
      d.remove();
      if (prev?.isConnected) prev.focus({ preventScroll: true });
      opts.onClose?.();
    };
    if (reducedMotion.matches) return done();
    d.classList.add('closing');
    d.addEventListener('animationend', done, { once: true });
    setTimeout(done, 260);
  };
  const canClose = opts.canClose ?? (() => true);
  // Esc: o navegador dispara "cancel"; quem abriu decide (ex.: recusar o pedido).
  d.addEventListener('cancel', (e) => {
    e.preventDefault();
    if (!canClose()) return;
    if (opts.onCancel) opts.onCancel(); else close();
  });
  // Clique fora da caixa (no fundo escurecido) fecha.
  d.addEventListener('click', (e) => { if (e.target === d && canClose()) { if (opts.onCancel) opts.onCancel(); else close(); } });
  $('#modal-root').append(d);
  d.showModal();
  (box.querySelector<HTMLElement>('[autofocus]') ?? box.querySelector<HTMLElement>('button, input, select, textarea'))?.focus();
  return { el: d, box, close };
};

const confirmDialog = (title: string, body: string, okLabel: string, danger = false) =>
  new Promise<boolean>((resolve) => {
    let done = false;
    const m = modal(
      `<h3>${esc(title)}</h3><div class="modal-body">${body}</div>
       <div class="row end"><button class="btn ghost" data-a="no" autofocus>Cancelar</button><button class="btn ${danger ? 'danger' : 'primary'}" data-a="yes">${esc(okLabel)}</button></div>`,
      { onClose: () => { if (!done) resolve(false); }, label: title },
    );
    $$('button[data-a]', m.box).forEach((b) => b.addEventListener('click', () => { done = true; resolve(b.dataset.a === 'yes'); m.close(); }));
  });

// ---------- estado ----------

const state = {
  screen: 'inicio',
  overview: null as Overview | null,
  checks: null as Checks | null,
  network: null as NetworkView | null,
  pair: null as PairView | null,
  pairError: '',
  devices: [] as Device[],
  devicesLoaded: false,
  /** Outro computador cuja lista de celulares é esta ('' = este). */
  devicesServer: '',
  devicesError: '',
  profile: { version: 0, updatedAt: 0, profile: {} } as ProfileState,
  /** Outro computador onde o perfil fica ('' = este). */
  profileServer: '',
  draft: null as Profile | null,
  /** Campos do perfil mexidos aqui e ainda não confirmados (`language`, `theme.accent`…). */
  dirty: new Set<string>(),
  save: { status: 'idle' as 'idle' | 'saving' | 'saved' | 'error' | 'offline', error: '', at: 0 },
  logs: [] as string[],
  autostart: false,
  clip: null as ClipStatus | null,
};

// ---------- edições em andamento ----------
// Por tela: o refresh em segundo plano não apaga o que você digitou, e trocar de tela não perde o
// rascunho (a tela fica marcada no menu até você salvar ou descartar). Voltar ao valor original desmarca.

type Field = HTMLInputElement | HTMLTextAreaElement | HTMLSelectElement;
const drafts = new Map<string, Map<string, string | boolean>>();
const editsOf = (screen = state.screen) => {
  let m = drafts.get(screen);
  if (!m) drafts.set(screen, (m = new Map()));
  return m;
};
const originalOf = (el: Field): string | boolean =>
  el instanceof HTMLInputElement && el.type === 'checkbox' ? el.defaultChecked
  : el instanceof HTMLSelectElement ? ([...el.options].find((o) => o.defaultSelected) ?? el.options[0])?.value ?? ''
  : el.defaultValue;
const trackEdit = (e: Event) => {
  const el = e.target;
  if (!(el instanceof HTMLInputElement || el instanceof HTMLTextAreaElement || el instanceof HTMLSelectElement)) return;
  if (!el.id || !el.closest('#main') || el.closest('[data-no-keep]')) return;
  const v = el instanceof HTMLInputElement && el.type === 'checkbox' ? el.checked : el.value;
  const m = editsOf();
  if (v === originalOf(el)) { m.delete(el.id); el.classList.remove('edited'); } else { m.set(el.id, v); el.classList.add('edited'); }
  updateDirtyUi();
};
document.addEventListener('input', trackEdit, true);
document.addEventListener('change', trackEdit, true);

const SCREEN_NAMES: Record<string, string> = { inicio: 'Início', rede: 'Rede', tailscale: 'Tailscale', aparelhos: 'Aparelhos', parear: 'Parear celular', clip: 'Área de transferência', teclado: 'Teclado', atalhos: 'Atalhos', logs: 'Logs' };
/** Menu: ponto nas telas com alterações não salvas; barra de salvar da Rede. */
const updateDirtyUi = () => {
  // O perfil é um só, mas cada tela marca o que é dela: `shortcuts` em Atalhos, o resto em Teclado.
  const keyboardDirty = [...state.dirty].some((k) => k !== 'shortcuts');
  const shortcutsDirty = state.dirty.has('shortcuts');
  $$('#nav button').forEach((b) => {
    const sc = b.dataset.screen!;
    const dirty = (drafts.get(sc)?.size ?? 0) > 0 || (sc === 'teclado' && keyboardDirty) || (sc === 'atalhos' && shortcutsDirty);
    b.classList.toggle('dirty', dirty);
    b.setAttribute('aria-label', dirty ? `${SCREEN_NAMES[sc]} (alterações não salvas)` : SCREEN_NAMES[sc]!);
  });
  const bar = document.getElementById('net-bar');
  if (bar) {
    const n = editsOf('rede').size;
    bar.classList.toggle('show', n > 0);
    bar.toggleAttribute('inert', n === 0);
    $('#net-dirty', bar).textContent = n === 1 ? '1 alteração não salva' : `${n} alterações não salvas`;
  }
};

/** Redesenha a tela atual mantendo o que a pessoa estava editando (valores, foco, cursor e "Detalhes" abertos). */
const render = (screen = state.screen) => {
  if (screen !== state.screen) return;
  const main = $('#main');
  const active = document.activeElement as HTMLInputElement | null;
  const focusId = active?.closest('#main') ? active.id : '';
  const sel = focusId && 'selectionStart' in active! ? [active!.selectionStart, active!.selectionEnd] : null;
  const scroll = main.scrollTop;
  const openDetails = new Set($$<HTMLDetailsElement>('details', main).map((d, i) => (d.open ? detailsKey(d, i) : '')).filter(Boolean));
  screens[screen]?.();
  $$<HTMLDetailsElement>('details', main).forEach((d, i) => { if (openDetails.has(detailsKey(d, i))) d.open = true; });
  for (const [id, v] of editsOf(screen)) {
    const el = document.getElementById(id) as HTMLInputElement | null;
    if (!el || el.closest('[data-no-keep]')) continue;
    if (typeof v === 'boolean') el.checked = v; else el.value = v;
    el.classList.add('edited');
  }
  if (focusId) {
    const el = document.getElementById(focusId) as HTMLInputElement | null;
    el?.focus({ preventScroll: true });
    if (el && sel) try { el.setSelectionRange(sel[0], sel[1]); } catch { /* campo sem seleção */ }
  }
  main.scrollTop = scroll;
  initSegs(main);
  updateDirtyUi();
};
/** Chave de um <details> para reabrir depois do refresh: o id, ou a posição + o título. */
const detailsKey = (d: HTMLDetailsElement, i: number) => d.id || `${i}:${d.querySelector('summary')?.textContent?.trim() ?? ''}`;

// ---------- tema do próprio app ----------

const systemDark = window.matchMedia('(prefers-color-scheme: dark)');
const currentTheme = (): Theme => ({ ...DEFAULT_THEME, ...((state.draft ?? state.profile.profile).theme ?? {}) });

const applyAppTheme = () => {
  const t = currentTheme();
  const dark = resolveDark(t.mode, systemDark.matches);
  const vars = appColors(t, dark);
  const rootStyle = document.documentElement.style;
  for (const [k, v] of Object.entries(vars)) rootStyle.setProperty(k, v);
  document.documentElement.dataset.mode = dark ? 'dark' : 'light';
  renderLogo();
};
systemDark.addEventListener('change', () => {
  applyAppTheme();
  if (state.screen === 'teclado') { renderPreview(); renderPresets(); renderThemeEditor(); }
  if (state.screen === 'atalhos') scPreview(scPrefs());
});

// ---------- navegação ----------

const screens: Record<string, () => void> = {};

const go = (screen: string) => {
  const changed = screen !== state.screen;
  state.screen = screen;
  $$('#nav button').forEach((b) => {
    const on = b.dataset.screen === screen;
    b.classList.toggle('active', on);
    if (on) b.setAttribute('aria-current', 'page'); else b.removeAttribute('aria-current');
  });
  const main = $('#main');
  screens[screen]?.();
  // O rascunho desta tela volta aos campos (trocar de tela não perde o que foi digitado).
  for (const [id, v] of editsOf(screen)) {
    const el = document.getElementById(id) as HTMLInputElement | null;
    if (!el || el.closest('[data-no-keep]')) continue;
    if (typeof v === 'boolean') el.checked = v; else el.value = v;
    el.classList.add('edited');
  }
  initSegs(main);
  updateDirtyUi();
  main.scrollTop = 0;
  // Um movimento de entrada por troca de tela (sobe 8 px e aparece).
  if (changed || !main.dataset.entered) {
    main.dataset.entered = '1';
    main.classList.remove('enter');
    void main.offsetWidth;
    main.classList.add('enter');
    setTimeout(() => main.classList.remove('enter'), 400);
  }
};

$$('#nav button').forEach((b) => b.addEventListener('click', () => go(b.dataset.screen!)));

const relayLabel = (o: Overview | null) => {
  const running = !!o?.relay.running;
  if (!running) return 'Desligado';
  if (!o?.healthy) return 'Ligando…';
  return o.config.tailscaleEnabled || o.config.lanEnabled || o.config.customUrls.length ? 'Relay ativo' : 'Configurar conexão';
};

const refreshOverview = async () => {
  try {
    state.overview = await call<Overview>('overview');
  } catch { /* mantém o anterior */ }
  const o = state.overview;
  const s = $('#side-status');
  const running = !!o?.relay.running;
  const healthy = !!o?.healthy;
  s.className = `side-status ${running ? (healthy ? 'on' : 'starting') : 'off'}`;
  s.innerHTML = `<span class="dot"></span><span>${relayLabel(o)}</span>`;
};

// ---------- Início ----------

const NODE_URL = 'https://nodejs.org/pt/download';
const FFMPEG_URL = 'https://ffmpeg.org/download.html';
/** Comando entre crases numa dica do Rust (ex.: `brew install node`). */
const cmdIn = (hint?: string) => /`([^`]+)`/.exec(hint ?? '')?.[1] ?? '';

screens.inicio = () => {
  const o = state.overview;
  const c = state.checks;
  const running = !!o?.relay.running;
  const healthy = !!o?.healthy;
  const acct = (key: 'codex' | 'claude', title: string) => {
    const ch = c?.[key];
    return `<div class="acct">
      ${icon(!!ch?.ok, !!ch?.found)}
      <div class="grow"><b>${title}</b><small>${esc(ch?.detail ?? '')}</small>
      ${ch && !ch.ok && ch.hint ? `<small class="hint">${esc(ch.hint)}</small>` : ''}</div>
      ${ch && !ch.ok ? `<button class="btn primary sm" data-login="${key}">Entrar</button>` : ''}
    </div>`;
  };
  const tech = (ch: Check | undefined, title: string) =>
    `<div class="acct">${icon(!!ch?.ok, !!ch?.found)}<div class="grow"><b>${title}</b><small>${esc(ch?.detail ?? '')}${ch?.version ? ` · ${esc(ch.version)}` : ''}</small>${ch?.path ? `<small class="mono">${esc(ch.path)}</small>` : ''}</div></div>`;
  // "Este computador": uma linha quando está tudo certo; senão, só o que falta, com o jeito de resolver.
  const missing: string[] = [];
  if (c && !c.nativeRelay && !c.node.ok) {
    const cmd = cmdIn(c.node.hint);
    missing.push(`<div class="need">
      ${icon(false, c.node.found)}<div class="grow"><b>${c.node.found ? 'O Node.js deste computador é antigo' : 'Falta o Node.js'}</b>
      <small>O Dita usa esse programa gratuito para rodar. Instale a versão 22 ou mais nova e volte aqui.</small>
      ${cmd ? `<div class="code-copy"><code>${esc(cmd)}</code><button class="btn ghost sm" data-copy="${esc(cmd)}">${ico('copy')}Copiar</button></div>` : ''}
      <div class="row mt-s"><button class="btn primary sm" data-open="${NODE_URL}">${ico('download')}Baixar o Node.js</button><button class="btn ghost sm" data-recheck>${ico('refresh')}Já instalei</button></div></div></div>`);
  }
  if (c && !c.ffmpeg.ok) {
    const cmd = cmdIn(c.ffmpeg.hint);
    missing.push(`<div class="need">
      ${icon(false, c.ffmpeg.found)}<div class="grow"><b>${c.ffmpeg.found ? 'Figurinhas precisam de um ffmpeg completo' : 'Figurinhas precisam do ffmpeg'}</b>
      <small>Opcional: só serve para criar figurinhas. O ditado funciona sem ele.</small>
      ${cmd ? `<div class="code-copy"><code>${esc(cmd)}</code><button class="btn ghost sm" data-copy="${esc(cmd)}">${ico('copy')}Copiar</button></div>` : ''}
      <div class="row mt-s"><button class="btn ghost sm" data-open="${FFMPEG_URL}">${ico('external')}Como instalar</button></div></div></div>`);
  }
  const alwaysOn = state.autostart && (o?.config.autoStartRelay ?? true);
  $('#main').innerHTML = `
    <header class="page-head"><h1>Início</h1><p>O Dita deste computador transforma a sua voz em texto para o teclado do celular, usando as contas de IA que já estão aqui.</p></header>
    <section class="card hero ${running ? (healthy ? 'on' : 'starting') : 'off'}">
      <div class="hero-main">
        <span class="big-dot" aria-hidden="true"></span>
        <div>
          <h2>${relayLabel(o)}</h2>
          <p>${running ? (healthy ? 'Use Parear celular para conferir o endereço de conexão.' : 'Só um instante.') : esc(o?.relay.lastError ? `Parou: ${o.relay.lastError}` : 'Ligue para o celular conseguir ditar.')}</p>
        </div>
      </div>
      <div class="row">
        ${running
          ? `<button class="btn ghost" id="b-restart">${ico('refresh')}Reiniciar</button><button class="btn ghost" id="b-stop">${ico('power')}Desligar</button>`
          : `<button class="btn primary" id="b-start">${ico('power')}Ligar</button>`}
      </div>
      ${running ? `<details class="adv hero-more"><summary>Detalhes</summary><div class="kv">
        <span>Endereço local</span><b class="mono">127.0.0.1:${o?.config.relayPort}</b>
        ${o?.config.lanEnabled ? `<span>Rede local</span><b class="mono">porta ${o.config.lanPort}</b>` : ''}
        ${o?.version ? `<span>Versão</span><b>${esc(o.version)}</b>` : ''}
        ${o?.relay.pid ? `<span>Processo</span><b class="mono">${o.relay.pid}</b>` : ''}
      </div></details>` : ''}
    </section>
    <div class="grid2">
      <section class="card">
        <div class="card-head"><h3>Contas de IA</h3><button class="btn ghost sm" id="b-recheck">${ico('refresh')}Verificar de novo</button></div>
        <p class="muted small lead">O Dita usa os logins que já estão neste computador. Ele só lê; não muda nada nas suas contas.</p>
        ${!c ? skel(4) : `
        ${acct('codex', 'ChatGPT')}
        ${acct('claude', 'Claude')}
        <div class="acct">${icon(o?.config.hasGeminiKey ?? false, false)}<div class="grow"><b>Gemini</b><small>${o?.config.hasGeminiKey ? 'Chave salva neste computador' : 'Opcional: uma chave gratuita do Google'}</small></div><button class="btn ghost sm" id="b-gemini">${o?.config.hasGeminiKey ? 'Trocar' : 'Adicionar'}</button></div>
        <div class="acct">${icon(c.localModel.ok, c.localModel.found)}<div class="grow"><b>No próprio computador</b><small>${c.localModel.ok ? 'Modelo de voz instalado: funciona sem internet' : 'Opcional: transcrever sem internet, com um modelo de voz baixado'}</small></div>${c.localModel.ok ? '' : '<button class="btn ghost sm" id="b-local">Configurar</button>'}</div>`}
      </section>
      <section class="card">
        <h3>Este computador</h3>
        ${!c ? skel(1) : missing.length ? missing.join('') : `<div class="ready-line">${icon(true)}<div class="grow"><b>Este computador está pronto</b><small>Tem tudo o que o Dita precisa.</small></div></div>`}
        ${phonesHtml()}
        <div data-no-keep>${toggle('t-always', alwaysOn, 'Manter o Dita sempre ligado', 'Abre junto com o computador e fica pronto para o celular.')}</div>
        ${o?.os === 'macos' ? `<div data-no-keep>${toggle('t-menubar', !!o.config.menuBarOnly, 'Só na barra de menu do Mac', 'Sem ícone no Dock: para abrir, clique no ícone do Dita na barra de menu.')}</div>` : ''}
        <details class="adv" id="adv-inicio"><summary>Avançado</summary>
          ${c ? `${c.nativeRelay ? tech({ ok: true, found: true, detail: 'Relay Rust' }, 'Serviço do Dita') : tech(c.node, 'Node.js')}${tech(c.ffmpeg, 'ffmpeg')}` : ''}
          <label class="field"><span>Modelo de voz local (.gguf)</span><input id="f-model" value="${esc(o?.config.localModelPath)}" placeholder="/caminho/Qwen3-ASR-1.7B-Q8_0.gguf" spellcheck="false"></label>
          <label class="field"><span>Node.js (vazio = achar sozinho)</span><input id="f-node" value="${esc(o?.config.nodePath)}" placeholder="${esc(c?.node.path ?? '')}" spellcheck="false"></label>
          <label class="field"><span>Pasta do serviço do Dita (vazio = a do app)</span><input id="f-relaydir" value="${esc(o?.config.relayDir)}" placeholder="${esc(o?.relayDir ?? '')}" spellcheck="false"></label>
          <div class="row"><button class="btn ghost sm" id="b-adv">Salvar</button><button class="btn ghost sm" id="b-rotate">${ico('key')}Trocar a chave mestra</button></div>
          <p class="muted small">Configuração em ${esc(o?.configDir)} (só a sua conta lê). A chave mestra serve para uso manual, como um servidor seu; aparelhos pareados por QR têm chave própria.</p>
        </details>
      </section>
    </div>`;
  $('#b-start')?.addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, async () => { await call('relay_start'); await afterRelayChange(); }, 'Ligado'));
  $('#b-stop')?.addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, async () => { await call('relay_stop'); await afterRelayChange(); }, 'Desligado'));
  $('#b-restart')?.addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, async () => { await call('relay_restart'); await afterRelayChange(); }, 'Reiniciado'));
  $('#b-recheck').addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, loadChecks));
  // "Configurar" abre o Avançado e leva direto ao campo do modelo de voz.
  $('#b-local')?.addEventListener('click', () => {
    const d = $<HTMLDetailsElement>('#adv-inicio');
    d.open = true;
    const f = $<HTMLInputElement>('#f-model');
    f.scrollIntoView({ block: 'center', behavior: reducedMotion.matches ? 'auto' : 'smooth' });
    f.focus({ preventScroll: true });
  });
  $$('[data-go]').forEach((a) => a.addEventListener('click', (e) => { e.preventDefault(); go(a.dataset.go!); }));
  $$('[data-recheck]').forEach((b) => b.addEventListener('click', () => run(b as HTMLButtonElement, loadChecks)));
  $$('[data-copy]').forEach((b) => b.addEventListener('click', () => void copy(b.dataset.copy!)));
  $$('[data-open]').forEach((b) => b.addEventListener('click', () => void call('open_url', { url: b.dataset.open })));
  $$('[data-login]').forEach((b) => b.addEventListener('click', () => run(b as HTMLButtonElement, () => call('open_login', { tool: b.dataset.login }), 'Abri o login num terminal: termine lá e clique em Verificar de novo')));
  // Um interruptor só: abrir com o computador + ligar o Dita ao abrir (as duas configurações juntas).
  $('#t-always').addEventListener('change', (e) => {
    const input = e.target as HTMLInputElement;
    const v = input.checked;
    void run(null, async () => {
      try {
        await call('autostart_set', { enabled: v });
        state.autostart = v;
        await save({ autoStartRelay: v });
        if (v && !state.overview?.relay.running) { await call('relay_start'); await afterRelayChange(); }
        toast(v ? 'O Dita vai ficar sempre ligado' : 'O Dita só liga quando você abrir');
      } catch (err) {
        input.checked = !v;
        throw err;
      }
    });
  });
  $('#t-menubar')?.addEventListener('change', (e) => {
    const input = e.target as HTMLInputElement;
    const v = input.checked;
    void run(null, async () => {
      try {
        await save({ menuBarOnly: v });
        render('inicio');
        toast(v ? 'O Dita agora fica só na barra de menu' : 'O Dita voltou para o Dock');
      } catch (err) {
        input.checked = !v;
        throw err;
      }
    });
  });
  $('#b-adv').addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, async () => {
    await save({ localModelPath: $<HTMLInputElement>('#f-model').value, nodePath: $<HTMLInputElement>('#f-node').value, relayDir: $<HTMLInputElement>('#f-relaydir').value });
    editsOf('inicio').clear();
    await loadChecks();
  }, 'Salvo'));
  $('#b-rotate').addEventListener('click', async (e) => {
    if (await confirmDialog('Trocar a chave mestra?', '<p>O Dita reinicia. Aparelhos pareados por QR continuam funcionando; quem usa a chave mestra (um servidor seu, um APK antigo) precisa da nova.</p>', 'Trocar'))
      void run(e.currentTarget as HTMLButtonElement, () => call('rotate_master_token'), 'Chave mestra trocada');
  });
  $('#b-gemini')?.addEventListener('click', () => {
    const m = modal(`<h3>Chave do Gemini</h3><div class="modal-body"><p>Crie uma chave gratuita em <a href="#" data-url="https://aistudio.google.com/apikey">aistudio.google.com/apikey</a> e cole aqui. Ela fica só neste computador.</p>
      <input id="f-gem" type="password" autocomplete="off" placeholder="AIza…" class="wide" autofocus></div>
      <div class="row end">${o?.config.hasGeminiKey ? '<button class="btn ghost danger-text" data-a="del">Apagar</button>' : ''}<button class="btn ghost" data-a="x">Cancelar</button><button class="btn primary" data-a="ok">Salvar</button></div>`, { label: 'Chave do Gemini' });
    $('[data-url]', m.box).addEventListener('click', (ev) => { ev.preventDefault(); void call('open_url', { url: 'https://aistudio.google.com/apikey' }); });
    $$('button[data-a]', m.box).forEach((b) => b.addEventListener('click', () => {
      const a = b.dataset.a;
      if (a === 'x') return m.close();
      const key = a === 'del' ? '' : $<HTMLInputElement>('#f-gem', m.box).value.trim();
      if (a === 'ok' && !key) return toast('Cole a chave', 'err');
      void run(b as HTMLButtonElement, async () => { await save({ geminiApiKey: key }); m.close(); render('inicio'); }, a === 'del' ? 'Chave apagada' : 'Chave salva');
    }));
  });
};

/** Celulares que usam o Dita (daqui ou do outro computador escolhido) e quando foram usados por último. */
const phonesHtml = () => {
  const srv = state.devicesServer;
  const list = [...state.devices].sort((a, b) => Date.parse(b.lastSeenAt ?? b.createdAt) - Date.parse(a.lastSeenAt ?? a.createdAt));
  if (!state.devicesLoaded) return '';
  if (!list.length) {
    return `<div class="phones"><span class="dev-ico">${ico('phone')}</span><div class="grow"><b>Nenhum aparelho pareado${srv ? ` em ${esc(srv)}` : ''}</b><small>Para começar, <a href="#" data-go="parear">pareie o celular</a>.</small></div></div>`;
  }
  const shown = list.slice(0, 3);
  return `<div class="phones"><span class="dev-ico">${ico('phone')}</span><div class="grow">
    <b>${list.length === 1 ? '1 aparelho pareado' : `${list.length} aparelhos pareados`}${srv ? ` (pelo ${esc(srv)})` : ''}</b>
    <ul class="phone-list">${shown.map((d) => `<li><span>${esc(d.name)}</span><small>${d.lastSeenAt ? `usado ${esc(timeAgo(d.lastSeenAt))}` : 'ainda não usou'}</small></li>`).join('')}</ul>
    ${list.length > shown.length ? `<small><a href="#" data-go="parear">e mais ${list.length - shown.length}</a></small>` : ''}</div></div>`;
};

const save = async (input: Record<string, unknown>) => {
  const r = await call<{ restarted: boolean; warnings: string[] }>('save_settings', { input });
  if (r.warnings.length) toast(r.warnings.join(' '), 'err');
  else if (r.restarted) toast('Salvo; o Dita reiniciou');
  await refreshOverview();
  return r;
};

const loadChecks = async () => {
  state.checks = await call<Checks>('checks');
  render('inicio');
};

const afterRelayChange = async () => {
  state.pair = null;
  await refreshOverview();
  render();
};

const writers: [string, string][] = [
  ['ollama', 'Ollama'], ['codex-acp', 'Codex · ACP'], ['claude-acp', 'Claude Code · ACP'], ['opencode', 'OpenCode · ACP'],
  ['openrouter', 'OpenRouter · API'], ['openai', 'OpenAI · API'], ['anthropic', 'Anthropic · API'],
  ['api', 'API compatível com OpenAI'], ['codex', 'ChatGPT · assinatura'], ['claude', 'Claude Code · CLI'],
];
interface WritingCatalog { models: { id: string; name: string }[]; selected: string; detail?: string }
const catalogs = new Map<string, WritingCatalog>();
const loadingCatalogs = new Set<string>();
const catalogEpoch = new Map<string, number>();

const loadModels = async (id: string, refresh = false) => {
  if (loadingCatalogs.has(id) || (!refresh && catalogs.has(id))) return;
  const epoch = catalogEpoch.get(id) ?? 0;
  loadingCatalogs.add(id);
  try {
    const result = await call<WritingCatalog>('writing_models', { agent: id });
    if (epoch === (catalogEpoch.get(id) ?? 0)) catalogs.set(id, result);
  } catch (e) {
    if (epoch === (catalogEpoch.get(id) ?? 0)) catalogs.set(id, { models: [], selected: '', detail: errText(e) });
  } finally {
    loadingCatalogs.delete(id);
    render('rede');
  }
};
const clearModels = () => {
  for (const [a] of writers) catalogEpoch.set(a, (catalogEpoch.get(a) ?? 0) + 1);
  catalogs.clear();
};
function writerFields(id: string, label: string, cfg?: ConfigView) {
  const w = cfg?.writing;
  const saved = (id === 'ollama' ? w?.ollamaModel ?? 'gemma3:4b' : id === 'api' ? w?.apiModel : w?.models?.[id]) || '';
  const current = String(editsOf('rede').get('w-model-' + id) ?? saved);
  const list = catalogs.get(id);
  const opts = new Map((list?.models ?? []).map(m => [m.id, m.name]));
  for (const model of [saved, current]) if (model && !opts.has(model)) opts.set(model, model);
  const key = id === 'api' ? cfg?.hasWritingApiKey : cfg?.writingKeyAgents?.includes(id);
  return `<div data-writer="${id}" hidden>
    ${id === 'ollama' ? `<label class="field"><span>Endereço do Ollama</span><input id="w-url" type="url" value="${esc(w?.ollamaUrl ?? 'http://127.0.0.1:11434')}"></label>` : ''}
    ${id === 'api' ? `<label class="field"><span>URL base da API</span><input id="w-api" type="url" placeholder="https://provedor.com/v1" value="${esc(w?.apiBase)}"></label>` : ''}
    <label class="field"><span>Modelo · ${esc(label)}</span><select id="w-model-${id}">
      <option value="" ${!saved ? 'selected' : ''}>${['openai','anthropic','api'].includes(id) ? 'Selecione um modelo' : 'Padrão do provedor' + (list?.selected ? ' · ' + esc(list.selected) : '')}</option>
      ${[...opts].map(([v,n]) => `<option value="${esc(v)}" ${v === saved ? 'selected' : ''}>${esc(n)}</option>`).join('')}
    </select></label>
    <div class="row"><button class="btn ghost sm" data-refresh-models="${id}">${loadingCatalogs.has(id) ? 'Buscando modelos…' : 'Atualizar modelos'}</button>
    ${id === 'api' ? '<button class="btn ghost sm" id="w-model-manual">Informar ID do modelo</button>' : ''}
    ${['api','openai','anthropic','openrouter'].includes(id) ? `<button class="btn ghost sm" data-writing-key="${id}">${key ? 'Gerenciar' : 'Adicionar'} chave</button>` : ''}</div>
    ${list?.detail ? `<p class="hint" role="status">${esc(list.detail)}</p>` : ''}
    </div>`;
}

// ---------- Rede ----------

screens.rede = () => {
  const o = state.overview;
  const n = state.network;
  const cfg = o?.config;
  const ts = n?.tailscale;
  const enabled = !!cfg?.tailscaleEnabled;
  const published = enabled && !!n?.tailscaleUrl;
  const tsReady = published && !!o?.healthy;
  const tsState = !enabled ? 'Desligada no Dita' : tsReady ? 'Pronta neste computador'
    : published ? 'Rota publicada. Aguardando o relay.' : n?.serveError ?? 'Verificando a rota HTTPS…';
  $('#main').innerHTML = `
    <header class="page-head"><h1>Rede</h1><p>Como o celular chega até este computador. Dá para ligar mais de um jeito: o celular tenta na ordem abaixo. A conexão é sempre protegida.</p></header>
    <section class="card">
      <label class="field"><span>Nome deste computador (aparece no celular)</span><input id="f-name" maxlength="64" value="${esc(cfg?.deviceName)}"></label>
    </section>
    <section class="card mode ${cfg?.tailscaleEnabled ? 'enabled' : ''}">
      <div class="card-head"><h3><span class="num">1</span>Pela Tailscale <span class="tag">recomendado</span></h3>${toggle('t-ts', !!cfg?.tailscaleEnabled, '', '', 'Usar a Tailscale')}</div>
      <p>Funciona em qualquer lugar (casa, 4G, trabalho), sem abrir portas no roteador. O celular precisa da Tailscale ligada na mesma conta.</p>
      ${!n || !cfg ? skel(1) : `<div class="status-line ${tsReady ? 'ok' : enabled ? 'warn' : ''}">${icon(tsReady, enabled)}<b>${esc(tsState)}</b>${published ? `<span class="mono muted">${esc(n.tailscaleUrl)}</span>` : ''}</div>`}
      ${ts && enabled && !published ? '<p class="hint"><a href="#" data-go="tailscale">Abrir aba Tailscale</a></p>' : ''}
      <details class="adv"><summary>Detalhes</summary>
        <label class="field inline"><span>Porta na Tailscale</span><input id="f-tsport" type="number" min="1024" max="65535" value="${cfg?.tailscaleHttpsPort ?? 8460}"></label>
        <p class="muted small">Ao ligar, o app roda <code>tailscale serve --bg --https=${cfg?.tailscaleHttpsPort ?? 8460} http://127.0.0.1:${cfg?.relayPort ?? 3140}</code>. Ao desligar, desfaz.</p>
      </details>
    </section>
    <section class="card mode ${cfg?.lanEnabled ? 'enabled' : ''}">
      <div class="card-head"><h3><span class="num">2</span>No mesmo Wi-Fi</h3>${toggle('t-lan', !!cfg?.lanEnabled, '', '', 'Usar o mesmo Wi-Fi')}</div>
      <p>O celular fala direto com este computador quando os dois estão na mesma rede. A conexão é protegida, e o celular confere que é mesmo este computador antes de mandar qualquer coisa.</p>
      ${!n ? skel(1) : `<div class="status-line">${icon(!!n.lanIps.length, !!cfg?.lanEnabled)}<b>${n.lanIps.length ? `Endereço: ${n.lanIps.map(esc).join(', ')}` : cfg?.lanEnabled ? 'Sem rede local agora' : 'Desligado'}</b></div>`}
      <p class="muted small">Se o computador perguntar se o Dita pode receber conexões, aceite só em redes de confiança (casa, trabalho).</p>
      <details class="adv"><summary>Detalhes</summary>
        <p class="muted small">No aviso do sistema, o Dita aparece como “node”, o programa que ele usa para rodar.</p>
        <div class="kv"><span>Impressão digital do certificado</span><b class="mono fp">${esc(n?.fingerprint ? n.fingerprint.match(/.{1,4}/g)!.join(' ') : '—')}</b></div>
        <div class="row"><label class="field inline"><span>Porta</span><input id="f-lanport" type="number" min="1024" max="65535" value="${cfg?.lanPort ?? 3141}"></label>
        ${cfg?.lanEnabled ? '<button class="btn ghost sm" id="b-cert">Gerar novo certificado</button>' : ''}</div>
      </details>
    </section>
    <section class="card mode ${cfg?.customUrls.length ? 'enabled' : ''}">
      <h3><span class="num">3</span>Pelo seu próprio endereço</h3>
      <p>Para quem já publica este computador na internet com um serviço próprio (Caddy, Cloudflare Tunnel…). Um endereço por linha, sempre começando com <code>https://</code>.</p>
      <textarea id="f-custom" rows="3" placeholder="https://dita.seudominio.com">${esc(cfg?.customUrls.join('\n'))}</textarea>
      <details class="adv"><summary>Detalhes</summary>
        <p class="muted small">O seu serviço deve apontar para <code>http://127.0.0.1:${cfg?.relayPort ?? 3140}</code>.</p>
        <label class="field inline"><span>Porta local</span><input id="f-port" type="number" min="1024" max="65535" value="${cfg?.relayPort ?? 3140}"></label>
      </details>
    </section>
    <section class="card">
      <div class="card-head"><h3>Reescrita de mensagens</h3>${toggle('w-enabled', cfg?.writing?.enabled ?? true, '', '', 'Permitir reescrita neste servidor')}</div>
      <label class="field"><span>Provedor padrão</span><select id="w-agent">${writers.map(([id,label]) => `<option value="${id}" ${id === (cfg?.writing?.defaultAgent || 'ollama') ? 'selected' : ''}>${label}</option>`).join('')}</select></label>
      ${writers.map(([id,label]) => writerFields(id, label, cfg)).join('')}
      <details class="adv"><summary>Arquivo de configuração</summary>
        <p>Você pode editar ou copiar os provedores e modelos por este arquivo. As chaves ficam na configuração privada de cada computador.</p>
        <code>${esc(o?.configDir)}/writing.json</code><button class="btn ghost sm" id="w-reveal">Mostrar na pasta</button><button class="btn ghost sm" id="w-copy-path">Copiar caminho</button></details>
    </section>
    <div class="savebar" id="net-bar" role="region" aria-label="Salvar alterações da Rede" inert><span id="net-dirty"></span><button class="btn ghost" id="b-discard-net">Descartar</button><button class="btn primary" id="b-save-net">Salvar</button></div>`;
  const showWriter = () => {
    if (!document.querySelector('#w-agent')) return;
    const id = $<HTMLSelectElement>('#w-agent').value;
    $$<HTMLElement>('[data-writer]').forEach(el => { el.hidden = el.dataset.writer !== id; });
    if (o?.healthy) void loadModels(id);
  };
  queueMicrotask(showWriter); // O render restaura os campos que a pessoa ainda não salvou.
  $('#w-agent').addEventListener('change', showWriter);
  $('#w-reveal').addEventListener('click', () => void call('reveal_writing_file').catch(e => toast(errText(e), 'err')));
  $('#w-copy-path').addEventListener('click', () => void copy((o?.configDir || '') + '/writing.json'));
  $$<HTMLButtonElement>('[data-refresh-models]').forEach(b => b.addEventListener('click', () => void loadModels(b.dataset.refreshModels!, true)));
  $('#w-model-manual').addEventListener('click', () => {
    const m = modal('<h3>Modelo da API</h3><label class="field"><span>ID publicado pelo provedor</span><input id="w-manual-id" maxlength="256" autofocus></label><div class="row end"><button class="btn primary">Usar modelo</button></div>');
    $('button', m.box).onclick = () => {
      const v = $<HTMLInputElement>('#w-manual-id',m.box).value.trim();
      if (!v) return;
      const field = $<HTMLSelectElement>('#w-model-api');
      if (![...field.options].some(o => o.value === v)) field.add(new Option(v,v));
      field.value = v; field.dispatchEvent(new Event('change', { bubbles: true })); m.close();
    };
  });
  $$<HTMLButtonElement>('[data-writing-key]').forEach(button => button.addEventListener('click', () => {
    const agent = button.dataset.writingKey!;
    if (agent === 'api' && (!cfg?.writing.apiBase || editsOf('rede').has('w-api'))) return toast('Salve a URL da API antes da chave.', 'err');
    const hasKey = agent === 'api' ? cfg?.hasWritingApiKey : cfg?.writingKeyAgents?.includes(agent);
    const m = modal(`<h3>Chave de ${esc(writers.find(a => a[0] === agent)?.[1])}</h3><input id="w-secret" type="password" autocomplete="off" aria-label="Chave da API" autofocus>
      <div class="row end">${hasKey ? '<button class="btn ghost" data-a="del">Apagar chave</button>' : ''}<button class="btn ghost" data-a="cancel">Cancelar</button><button class="btn primary" data-a="ok">Salvar chave</button></div>`, { label: 'Chave da API de reescrita' });
    $$('button[data-a]', m.box).forEach(b => b.addEventListener('click', () => {
      if (b.dataset.a === 'cancel') return m.close();
      const key = b.dataset.a === 'del' ? '' : $<HTMLInputElement>('#w-secret', m.box).value.trim();
      if (b.dataset.a === 'ok' && !key) return toast('Cole a chave da API', 'err');
      void run(b as HTMLButtonElement, async () => { await save({ writingApiKey: key, writingKeyAgent: agent }); clearModels(); m.close(); render('rede'); });
    }));
  }));
  $('[data-go]')?.addEventListener('click', (e) => { e.preventDefault(); go('tailscale'); });
  $('#b-discard-net').addEventListener('click', () => { editsOf('rede').clear(); render('rede'); toast('Alterações descartadas'); });
  $('#b-cert')?.addEventListener('click', async (e) => {
    if (await confirmDialog('Gerar novo certificado?', '<p>Os celulares que usam o Wi-Fi para chegar aqui vão precisar parear de novo.</p>', 'Gerar', true))
      void run(e.currentTarget as HTMLButtonElement, async () => { await call('regenerate_cert'); await loadNetwork(); }, 'Certificado novo');
  });
  $('#b-save-net').addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, async () => {
    const num = (id: string) => Number($<HTMLInputElement>(id).value);
    const r = await save({
      deviceName: $<HTMLInputElement>('#f-name').value,
      relayPort: num('#f-port'),
      tailscaleEnabled: $<HTMLInputElement>('#t-ts').checked,
      tailscaleHttpsPort: num('#f-tsport'),
      lanEnabled: $<HTMLInputElement>('#t-lan').checked,
      lanPort: num('#f-lanport'),
      customUrls: $<HTMLTextAreaElement>('#f-custom').value.split('\n').map((s) => s.trim()).filter(Boolean),
      writing: {
        enabled: $<HTMLInputElement>('#w-enabled').checked,
        ollamaUrl: $<HTMLInputElement>('#w-url').value.trim(), ollamaModel: $<HTMLSelectElement>('#w-model-ollama').value,
        apiBase: $<HTMLInputElement>('#w-api').value.trim(), apiModel: $<HTMLSelectElement>('#w-model-api').value,
        defaultAgent: $<HTMLSelectElement>('#w-agent').value,
        models: Object.fromEntries(writers.filter(([id]) => id !== 'ollama' && id !== 'api').map(([id]) => [id, $<HTMLSelectElement>('#w-model-' + id).value]).filter(([,value]) => value)),
      },
    });
    state.pair = null;
    state.pairError = '';
    editsOf('rede').clear();
    clearModels();
    await loadNetwork();
    if (!r.warnings.length) toast(r.restarted ? 'Salvo; o Dita reiniciou' : 'Salvo');
  }));
};

const loadNetwork = async (background = false) => {
  state.network = await call<NetworkView>('network');
  // Recriar um select focado fecha o menu nativo enquanto a pessoa procura o modelo.
  if (background && document.activeElement instanceof HTMLSelectElement) return;
  if (state.screen === 'rede' || state.screen === 'tailscale') render();
};

// ---------- Tailscale ----------

screens.tailscale = () => {
  const n = state.network;
  const ts = n?.tailscale;
  const plan = n?.install;
  const step = (ok: boolean, title: string, body: string, action = '') =>
    `<li class="step ${ok ? 'done' : ''}">${icon(ok, false)}<div class="grow"><b>${title}</b><small>${body}</small></div>${action}</li>`;
  const on = !!state.overview?.config.tailscaleEnabled;
  $('#main').innerHTML = `
    <header class="page-head"><h1>Tailscale</h1><p>Uma rede particular entre os seus aparelhos, gratuita para uso pessoal. É o jeito mais simples e seguro de ditar fora de casa.</p></header>
    <section class="card">
      ${!ts ? skel(5) : `<ol class="steps">
      ${step(ts.installed, 'Instalada neste computador', ts.installed ? 'Tudo certo.' : 'A Tailscale ainda não está aqui.', ts.installed ? '' : '<button class="btn primary sm" id="b-install">Instalar a Tailscale</button>')}
      ${step(ts.loggedIn, 'Conta conectada', ts.loggedIn ? `Rede ${esc(ts.tailnet ?? '')}` : 'Entre com a mesma conta do celular.', ts.installed && !ts.loggedIn ? '<button class="btn primary sm" data-tslogin>Entrar</button>' : '')}
      ${step(ts.running, 'Ligada', ts.running ? `Este computador é ${esc(ts.dnsName ?? '')}` : esc(ts.error ?? 'Desligada'), ts.installed && ts.loggedIn && !ts.running ? '<button class="btn ghost sm" data-tslogin>Ligar</button>' : '')}
      ${step(ts.httpsEnabled, 'Conexão segura ligada', ts.httpsEnabled ? 'O celular consegue falar com este computador de forma protegida.' : 'No painel da Tailscale, em DNS, ligue MagicDNS e “HTTPS Certificates”.', ts.running && !ts.httpsEnabled ? `<button class="btn ghost sm" id="b-dns">${ico('external')}Abrir o painel</button>` : '')}
      ${step(on && !!n?.tailscaleUrl, 'Rota do Dita publicada', on ? esc(n?.tailscaleUrl ?? n?.serveError ?? 'Verificando a rota HTTPS…') : 'Ligue “Pela Tailscale” na aba Rede.', on ? '' : '<button class="btn ghost sm" id="b-gonet">Ir para Rede</button>')}
      </ol>`}
    </section>
    ${plan?.manual && ts && !ts.installed ? `<section class="card"><h3>Instalar no Linux</h3><p>${esc(plan.note)}</p><div class="code-copy"><code>${esc(plan.manual)}</code><button class="btn ghost sm" id="b-copy-inst">${ico('copy')}Copiar</button></div></section>` : ''}
    ${ts?.installed ? `<section class="card"><details class="adv flush"><summary>Detalhes</summary><div class="kv">
      ${ts.cliPath ? `<span>Programa</span><b class="mono">${esc(ts.cliPath)}</b>` : ''}
      <span>Estado</span><b>${esc(ts.backendState)}</b>
      ${n?.tailscaleUrl ? `<span>Endereço do Dita</span><b class="mono">${esc(n.tailscaleUrl)}</b>` : ''}
    </div></details></section>` : ''}
    <div class="row"><button class="btn ghost sm" id="b-ts-refresh">${ico('refresh')}Verificar de novo</button></div>`;
  $('#b-ts-refresh').addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, loadNetwork));
  $('#b-gonet')?.addEventListener('click', () => go('rede'));
  $('#b-dns')?.addEventListener('click', () => void call('open_url', { url: 'https://login.tailscale.com/admin/dns' }));
  $('#b-copy-inst')?.addEventListener('click', () => void copy(plan!.manual!));
  $$('[data-tslogin]').forEach((b) => b.addEventListener('click', () => run(b as HTMLButtonElement, () => call('open_login', { tool: 'tailscale' }), 'Siga o login no navegador ou no terminal')));
  $('#b-install')?.addEventListener('click', async (e) => {
    if (!plan) return;
    if (plan.manual) {
      toast('No Linux, copie o comando abaixo e rode no terminal.');
      return;
    }
    const what = plan.run ? `<p>Vou abrir o terminal com:</p><div class="code-copy"><code>${esc(plan.run)}</code></div>` : `<p>Vou abrir a página oficial: <code>${esc(plan.url)}</code></p>`;
    if (await confirmDialog('Instalar a Tailscale?', `${what}<p class="muted">${esc(plan.note)}</p>`, plan.run ? 'Abrir terminal e instalar' : 'Abrir página'))
      void run(e.currentTarget as HTMLButtonElement, () => call('tailscale_install'), plan.run ? 'Instalação aberta no terminal' : 'Página aberta');
  });
};

// ---------- Parear ----------

let qrTimer = 0;

screens.parear = () => {
  const p = state.pair;
  const running = !!state.overview?.relay.running;
  const kindLabel = { tailscale: 'Tailscale', lan: 'Mesmo Wi-Fi', custom: 'Seu endereço' };
  $('#main').innerHTML = `
    <header class="page-head"><h1>Parear celular</h1><p>No Dita do celular, abra <b>Configurações › Conectar ao computador › Parear com computador</b> e aponte a câmera para o QR. Depois confira se o código de 6 dígitos é o mesmo nos dois.</p></header>
    ${p?.server ? `<section class="card note-card"><b>O celular vai usar o ${esc(p.server)}.</b> O QR e a chave do celular saem de lá; este app só mostra o QR e a aprovação. <a href="#" data-go="aparelhos">Trocar em Aparelhos</a></section>` : ''}
    <div class="pair-grid">
      <section class="card qr-card">
        ${p ? `<div class="qr">${p.svg}</div>
          <div class="qr-meta"><span id="qr-left"></span><button class="btn ghost sm" id="b-newqr">${ico('refresh')}Gerar novo QR</button></div>`
        : running && !state.pairError ? '<div class="qr sk-block" aria-busy="true" aria-label="Gerando o QR"></div>'
        : `<div class="qr empty"><p>${esc(state.pairError || 'Ligue o Dita para gerar o QR.')}</p>${running ? '<button class="btn primary" data-go="rede">Configurar rede</button><button class="btn ghost sm" id="b-retry-qr">Tentar novamente</button>' : `<button class="btn primary" id="b-start2">${ico('power')}Ligar</button>`}</div>`}
      </section>
      <section class="card">
        <h3>O que vai no QR</h3>
        <p class="muted small">Um código que vale 10 minutos e só pode ser usado uma vez, o nome <b>${esc(p?.name ?? state.overview?.config.deviceName)}</b> e os endereços abaixo. Nenhuma senha vai no QR: o celular só recebe a chave dele depois que você aprova aqui.</p>
        <ol class="urls">${(p?.urls ?? []).map((u) => `<li><span class="tag">${kindLabel[u.kind]}</span><code>${esc(u.url)}</code></li>`).join('') || `<li class="muted">${p ? 'Nenhum endereço: ligue um jeito de conectar na aba Rede.' : '—'}</li>`}</ol>
        ${p ? `<details class="adv"><summary>Detalhes</summary>
          ${p.fingerprint ? `<p class="small">Impressão digital do certificado (Wi-Fi): <code class="fp">${esc(p.fingerprint.match(/.{1,4}/g)!.join(' '))}</code></p>` : ''}
          <div class="code-copy"><code class="wrap">${esc(p.uri)}</code><button class="btn ghost sm" id="b-copy-uri">${ico('copy')}Copiar</button></div></details>` : ''}
      </section>
    </div>
    <section class="card">
      <div class="card-head"><h3>Aparelhos pareados${state.devicesServer ? ` <span class="tag">em ${esc(state.devicesServer)}</span>` : ''}</h3><button class="btn ghost sm" id="b-dev-refresh">${ico('refresh')}Atualizar</button></div>
      ${state.devicesServer ? `<p class="muted small lead">Estes celulares usam o ${esc(state.devicesServer)}, que atende o celular. Desconectar aqui desconecta lá.</p>` : ''}
      <div id="devices">${devicesHtml()}</div>
    </section>`;
  $$('[data-go]').forEach((a) => a.addEventListener('click', (e) => { e.preventDefault(); go(a.dataset.go!); }));
  $('#b-start2')?.addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, async () => { await call('relay_start'); await afterRelayChange(); setTimeout(() => void loadPair(false), 1200); }));
  $('#b-retry-qr')?.addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, () => loadPair(false)));
  $('#b-newqr')?.addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, () => loadPair(true), 'QR novo'));
  $('#b-copy-uri')?.addEventListener('click', () => void copy(p!.uri));
  $('#b-dev-refresh').addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, loadDevices));
  bindDevices();
  clearInterval(qrTimer);
  const tick = () => {
    const el = document.getElementById('qr-left');
    if (!el || !state.pair) return clearInterval(qrTimer);
    const left = Math.max(0, Math.round((Date.parse(state.pair.expiresAt) - Date.now()) / 1000));
    el.textContent = left > 0 ? `Vale por ${Math.floor(left / 60)}:${String(left % 60).padStart(2, '0')}` : 'Expirou';
    if (left <= 0) { clearInterval(qrTimer); void loadPair(true); }
  };
  tick();
  qrTimer = window.setInterval(tick, 1000);
};

const devicesHtml = () =>
  !state.devicesLoaded && (state.overview?.relay.running || state.devicesServer) ? skel(2)
  : state.devicesError && !state.devices.length ? `<p class="muted empty-line">${esc(state.devicesError)}</p>`
  : state.devices.length
    ? `<ul class="devices">${state.devices.map((d) => `<li><span class="dev-ico">${ico('phone')}</span><div class="grow"><b>${esc(d.name)}</b><small>Pareado em ${fmtDate(d.createdAt)}${d.lastSeenAt ? ` · usado ${timeAgo(d.lastSeenAt)}` : ''}</small></div><button class="btn ghost sm danger-text" data-revoke="${esc(d.id)}" data-name="${esc(d.name)}" aria-label="Desconectar ${esc(d.name)}">Desconectar</button></li>`).join('')}</ul>`
    : `<p class="muted empty-line">${state.overview?.relay.running || state.devicesServer ? 'Nenhum aparelho pareado ainda. Leia o QR acima com o Dita do celular.' : 'Ligue o Dita para ver os aparelhos.'}</p>`;

const bindDevices = () =>
  $$('[data-revoke]').forEach((b) => b.addEventListener('click', async () => {
    if (await confirmDialog(`Desconectar “${b.dataset.name}”?`, '<p>Esse celular para de ditar na hora e precisa ler o QR de novo para voltar.</p>', 'Desconectar', true))
      void run(b as HTMLButtonElement, async () => { await call('revoke_device', { id: b.dataset.revoke }); await loadDevices(); }, 'Celular desconectado');
  }));

const loadDevices = async () => {
  try {
    const v = await call<DevicesView>('devices');
    state.devices = v.devices;
    state.devicesServer = v.server ?? '';
    state.devicesError = '';
    state.devicesLoaded = true;
  } catch (e) {
    state.devicesError = errText(e);
  }
  const el = document.getElementById('devices');
  if (el) { el.innerHTML = devicesHtml(); bindDevices(); }
  if (state.screen === 'inicio') render('inicio');
};

const loadPair = async (renew: boolean) => {
  try {
    state.pair = await call<PairView>('pairing_qr', { renew });
    state.pairError = '';
  } catch (e) {
    state.pair = null;
    state.pairError = errText(e);
  }
  render('parear');
};

// ---------- pedidos de pareamento (aprovação com código) ----------
// Um diálogo só, mesmo com dois pedidos ao mesmo tempo (aí com um aviso). Esc ou clicar fora = recusar.

/** O diálogo aberto e a lista ATUAL de pedidos (Esc e clique fora recusam o que está na tela agora). */
let reqModal: (Modal & { key: string; list: PendingRequest[] }) | null = null;
const fmtCode = (c: string) => `${c.slice(0, 3)} ${c.slice(3)}`;

const decide = async (list: PendingRequest[], approveId: string | null, btn?: HTMLButtonElement) => {
  await run(btn ?? null, async () => {
    if (approveId) {
      await call('pair_decide', { requestId: approveId, approve: true });
      // O segredo do QR é de uso único: os outros pedidos dele caem sozinhos; recusa explícita por garantia.
      for (const r of list) if (r.requestId !== approveId) await call('pair_decide', { requestId: r.requestId, approve: false }).catch(() => undefined);
      const r = list.find((x) => x.requestId === approveId);
      toast(`${r?.device ?? 'Celular'} pareado`);
      state.pair = null;
      await loadDevices();
      if (state.screen === 'parear') void loadPair(false);
    } else {
      for (const r of list) await call('pair_decide', { requestId: r.requestId, approve: false }).catch(() => undefined);
      toast(list.length > 1 ? 'Pedidos recusados' : 'Pedido recusado');
    }
    reqModal?.close();
    reqModal = null;
  });
};

const spokenCode = (c: string) => c.split('').join(' ');
const requestsHtml = (list: PendingRequest[]) => {
  if (list.length === 1) {
    const r = list[0]!;
    return `<div class="req">
      <span class="req-ico">${ico('phone')}</span>
      <h3 id="req-title">“${esc(r.device)}” quer conectar</h3>
      <p id="req-hint">Confira se o celular mostra o mesmo código:</p>
      <div class="code" id="req-code-0" aria-label="Código ${esc(spokenCode(r.code))}">${esc(fmtCode(r.code))}</div>
      <p class="muted small">Se você não pediu isso agora, recuse.</p>
      <div class="row center"><button class="btn ghost" data-deny autofocus aria-label="Recusar ${esc(r.device)}">Recusar</button><button class="btn primary" data-ok="${esc(r.requestId)}" aria-label="Aprovar ${esc(r.device)}" aria-describedby="req-hint req-code-0">Aprovar</button></div>
    </div>`;
  }
  return `<div class="req multi">
    <span class="req-ico warn">${ico('alert')}</span>
    <h3 id="req-title">${list.length} celulares pediram para conectar</h3>
    <p class="warn-text" id="req-hint">Só um deles deve ser o seu. Aprove apenas o que mostra no celular o mesmo código daqui. Na dúvida, recuse todos e gere um QR novo.</p>
    <ul class="req-list">${list.map((r, i) => `<li><span class="dev-ico">${ico('phone')}</span><div class="grow"><b>${esc(r.device)}</b><span class="code sm" id="req-code-${i}" aria-label="Código ${esc(spokenCode(r.code))}">${esc(fmtCode(r.code))}</span></div><button class="btn ghost sm" data-ok="${esc(r.requestId)}" aria-label="Aprovar ${esc(r.device)}" aria-describedby="req-code-${i}">Aprovar este</button></li>`).join('')}</ul>
    <div class="row center"><button class="btn primary" data-deny autofocus aria-label="Recusar os ${list.length} pedidos">Recusar todos</button></div>
  </div>`;
};

const showRequests = (list: PendingRequest[]) => {
  const key = list.map((r) => r.requestId).sort().join(',');
  if (!list.length) { reqModal?.close(); reqModal = null; return; }
  if (reqModal?.key === key) return;
  // Os botões e o Esc sempre leem reqModal.list: um pedido que chegou depois também é recusado.
  const current = () => reqModal?.list ?? list;
  const bind = (m: Modal) => {
    $$<HTMLButtonElement>('[data-ok]', m.box).forEach((b) => b.addEventListener('click', () => void decide(current(), b.dataset.ok!, b)));
    $<HTMLButtonElement>('[data-deny]', m.box).addEventListener('click', (e) => void decide(current(), null, e.currentTarget as HTMLButtonElement));
  };
  if (reqModal) {
    // Chegou outro pedido com o diálogo aberto: troca o conteúdo (vira a versão com aviso), sem abrir outro.
    reqModal.box.innerHTML = requestsHtml(list);
    reqModal.key = key;
    reqModal.list = list;
    bind(reqModal);
    $<HTMLElement>('[autofocus]', reqModal.box).focus();
    return;
  }
  const m = modal(requestsHtml(list), {
    cls: 'req-modal',
    label: 'Pedido de pareamento',
    onCancel: () => void decide(current(), null),
    onClose: () => { if (reqModal?.el === m.el) reqModal = null; },
  });
  m.el.setAttribute('aria-labelledby', 'req-title');
  m.el.setAttribute('aria-describedby', 'req-hint');
  reqModal = { ...m, key, list };
  bind(m);
};

const pollRequests = async () => {
  if (!state.overview?.relay.running && !state.pair?.server) return showRequests([]);
  if (pollBusy) return;
  pollBusy = true;
  try { showRequests(await call<PendingRequest[]>('pair_requests')); } catch { /* reiniciando */ } finally { pollBusy = false; }
};
let pollBusy = false;

// ---------- Aparelhos da tailnet ----------

type Platform = 'linux' | 'macos' | 'windows';
type DitaState = 'thisComputer' | 'installed' | 'outdated' | 'notInstalled' | 'offline' | 'mobile' | 'other';
interface Inspect {
  os: string; arch: string; kernel: string; powershell: string; user: string; node: string; nodePath: string; nodeOk: boolean;
  layout: string; version: string; service: string; port: string; healthy: boolean; linger: string; tailscaleCli: boolean; checkedAt: number;
}
interface FleetNode {
  id: string; hostName: string; dnsName: string; name: string; os: string; osLabel: string; kind: 'computer' | 'mobile' | 'other';
  online: boolean; lastSeen?: string; ips: string[]; owner?: string; tags: string[]; tailscaleSsh: boolean; isSelf: boolean;
  dita: { state: DitaState; label: string; version?: string; running?: boolean };
  url?: string; otherService: boolean; user: string; transport: 'auto' | 'tailscale' | 'ssh'; effectiveTransport?: 'tailscaleSsh' | 'ssh';
  httpsPort: number; relayPort: number; inspect?: Inspect; isServer: boolean; platform?: Platform;
}
interface FleetView { tailnet?: string; nodes: FleetNode[]; latest?: string; serverNode: string; androidUrl: string; localUser: string }
type FleetAction =
  | { kind: 'inspect' | 'update' | 'restart' | 'logs' | 'uninstall' | 'serve' | 'linger' | 'installNode' | 'useAsServer' }
  | { kind: 'install'; serve: boolean; linger: boolean };
interface PlanStep { label: string; command: string; detail?: string }
interface Plan {
  id: string; nodeId: string; host: string; nodeName: string; action: FleetAction; title: string; intro: string; transport: string;
  steps: PlanStep[]; notes: string[]; danger: boolean; confirmTwice: boolean; okLabel: string;
}
type RunEvent =
  | { type: 'step'; index: number; label: string }
  | { type: 'line'; index: number; text: string }
  | { type: 'stepDone'; index: number; ok: boolean }
  | { type: 'done'; ok: boolean; message: string };
interface Outcome { ok: boolean; message: string; manual?: string; inspect?: Inspect; result?: unknown; log: string[] }

const fleetState = {
  view: null as FleetView | null,
  error: '',
  loading: false,
  open: new Set<string>(),
};

const nodeIcon = (n: FleetNode) => {
  const k = n.kind === 'mobile' ? 'phone' : n.os === 'macos' ? 'laptop' : n.os === 'linux' ? 'server' : n.os === 'windows' ? 'desktop' : 'other';
  return `<span class="os-tile os-${esc(n.os || 'other')}">${ico(k)}</span>`;
};

const timeAgo = (iso?: string) => {
  if (!iso) return '';
  const s = Math.max(0, (Date.now() - Date.parse(iso)) / 1000);
  if (Number.isNaN(s)) return '';
  if (s < 3600) return `há ${Math.max(1, Math.round(s / 60))} min`;
  if (s < 86_400) return `há ${Math.round(s / 3600)} h`;
  if (s < 14 * 86_400) return `há ${Math.round(s / 86_400)} dias`;
  if (s < 60 * 86_400) return `há ${Math.round(s / 604_800)} semanas`;
  return `em ${fmtDate(iso).split(' ')[0]}`;
};

const pillClass: Record<DitaState, string> = {
  thisComputer: 'accent', installed: 'ok', outdated: 'warn', notInstalled: 'muted', offline: 'off', mobile: 'soft', other: 'off',
};

const installed = (n: FleetNode) => n.dita.state === 'installed' || n.dita.state === 'outdated';

const primaryAction = (n: FleetNode) => {
  if (n.isSelf) return '';
  switch (n.dita.state) {
    case 'notInstalled': return n.online ? `<button class="btn primary sm" data-act="install">Instalar</button>` : '';
    case 'outdated': return `<button class="btn primary sm" data-act="update">Atualizar</button>`;
    case 'installed': return n.dita.running === false ? `<button class="btn ghost sm" data-act="restart">Religar</button>` : '';
    case 'mobile': return n.os === 'ios' ? '' : `<button class="btn ghost sm" data-act="app">Baixar o app</button>`;
    default: return '';
  }
};

const layoutLabel = (l?: string) => (l === 'dita-server' ? 'Dita Server' : l === 'voice-relay' ? 'instalação antiga (voice-relay), adotada' : l === 'none' ? 'nenhuma' : '—');

const nodeDetail = (n: FleetNode, v: FleetView) => {
  const i = n.inspect;
  const kv = (k: string, val: string) => (val ? `<span>${k}</span><b>${val}</b>` : '');
  const ts = `<div class="kv">
    ${kv('Endereços na Tailscale', `<span class="mono">${n.ips.map(esc).join(' · ')}</span>`)}
    ${kv('Dono', esc(n.owner ?? ''))}
    ${kv('Etiquetas', n.tags.map((t) => `<span class="tag">${esc(t)}</span>`).join(' '))}
    ${n.kind === 'computer' && !n.isSelf ? kv('Acesso', n.effectiveTransport === 'tailscaleSsh' ? 'Pela Tailscale (sem senha)' : 'Pelo ssh, com as suas chaves') : ''}
    ${!n.online ? kv('Visto por último', esc(n.lastSeen ? `${fmtDate(n.lastSeen)} (${timeAgo(n.lastSeen)})` : 'não informado')) : ''}
  </div>`;
  if (n.isSelf) {
    return `${ts}<p class="muted small">Este computador roda o Dita pelo próprio app (abas Início e Rede).</p>
      <div class="row">${n.isServer ? `<span class="pill accent">Atende o celular</span>` : '<button class="btn ghost sm" data-act="local">Usar este computador para o celular</button>'}
      <button class="btn ghost sm" data-go="inicio">Abrir Início</button></div>`;
  }
  if (n.kind === 'mobile') {
    // iPhone/iPad: o teclado Dita só existe para Android; sem baixar nem parear.
    if (n.os === 'ios') return `${ts}<p class="muted small">Disponível para Android. Ainda não há Dita para iPhone e iPad.</p>`;
    if (installed(n)) return `${ts}<p class="muted small">Este Android já acessou o Dita com um pareamento ativo.</p>`;
    return `${ts}<p class="muted small">No celular, instale o teclado e pareie pela aba Parear celular.</p>
      <div class="row"><button class="btn ghost sm" data-act="app">Mostrar QR do app Android</button><button class="btn ghost sm" data-go="parear">Parear celular</button></div>`;
  }
  if (n.kind !== 'computer') return ts;
  const dita = `<div class="kv">
    ${kv('Endereço', n.url ? `<span class="mono">${esc(n.url)}</span>` : n.otherService ? 'outro programa responde nessa porta' : installed(n) ? 'o celular ainda não alcança' : '')}
    ${kv('Instalação', i ? layoutLabel(i.layout) : '')}
    ${kv('Versão', n.dita.version ? `${esc(n.dita.version)}${v.latest && n.dita.state === 'outdated' ? ` → ${esc(v.latest)} disponível` : ''}` : '')}
    ${kv('Situação', i && i.layout !== 'none' ? esc(i.service === 'active' ? 'ligado' : i.service === 'missing' ? 'não registrado' : i.service) : '')}
    ${kv('Node.js', i ? (i.nodeOk ? `${esc(i.node)} <span class="muted">${esc(i.nodePath)}</span>` : i.node ? `${esc(i.node)} (antigo)` : 'não encontrado') : '')}
    ${kv('Sistema', i ? esc(`${i.os} ${i.arch}${i.powershell ? ` · PowerShell ${i.powershell}` : ''}`) : '')}
    ${kv('Sem ninguém conectado', i && i.linger && !['n/a', 'unknown', ''].includes(i.linger) ? (i.linger === 'yes' ? 'continua ligado' : 'desliga quando o usuário sai') : '')}
    ${kv('Verificado', i?.checkedAt ? esc(fmtDate(new Date(i.checkedAt * 1000).toISOString())) : '')}
  </div>`;
  const btn = (act: string, label: string, cls = 'ghost') => `<button class="btn ${cls} sm" data-act="${act}">${label}</button>`;
  const on = n.online;
  const acts = [
    on ? btn('inspect', i ? 'Verificar de novo' : 'Verificar') : '',
    on && !installed(n) ? btn('install', 'Instalar', 'primary') : '',
    on && installed(n) ? btn('update', n.dita.state === 'outdated' ? `Atualizar para ${esc(v.latest ?? '')}` : 'Reinstalar', n.dita.state === 'outdated' ? 'primary' : 'ghost') : '',
    on && installed(n) ? btn('restart', 'Religar') : '',
    on && installed(n) ? btn('logs', 'Ver registro') : '',
    on && installed(n) && !n.url ? btn('serve', 'Deixar o celular alcançar') : '',
    on && installed(n) && n.os === 'linux' && i?.linger === 'no' ? btn('linger', 'Deixar sempre ligado') : '',
    on && i && !i.nodeOk ? btn('installNode', 'Instalar Node.js') : '',
    on && installed(n) && n.url && !n.isServer ? btn('useAsServer', 'Usar para o celular') : '',
    on && installed(n) ? btn('uninstall', 'Desinstalar', 'ghost danger-text') : '',
  ].filter(Boolean).join('');
  const k = (n.dnsName || n.id).replace(/[^a-zA-Z0-9-]/g, '-');
  return `${ts}${dita}
    <div class="node-acts">${acts || '<span class="muted small">Desligado: as ações voltam quando ele conectar.</span>'}</div>
    <details class="adv"><summary>Como o app entra nesse computador</summary>
      <div class="grid3">
        <label class="field"><span>Usuário lá</span><input id="pref-user-${k}" data-pref="user" value="${esc(n.user)}" placeholder="${esc(v.localUser || 'usuário')}" autocomplete="off" spellcheck="false"></label>
        <label class="field"><span>Como entrar</span><select id="pref-transport-${k}" data-pref="transport">
          <option value="auto" ${n.transport === 'auto' ? 'selected' : ''}>Automático (${n.tailscaleSsh ? 'pela Tailscale' : 'ssh'})</option>
          <option value="tailscale" ${n.transport === 'tailscale' ? 'selected' : ''}>Pela Tailscale (Tailscale SSH)</option>
          <option value="ssh" ${n.transport === 'ssh' ? 'selected' : ''}>ssh com as minhas chaves</option></select></label>
        <label class="field"><span>Porta na Tailscale</span><input id="pref-https-${k}" data-pref="httpsPort" type="number" min="1024" max="65535" value="${n.httpsPort}"></label>
      </div>
      <div class="row"><button class="btn ghost sm" data-act="prefs">Salvar</button><span class="muted small">O app nunca usa senha. Com ssh, a sua chave precisa estar autorizada lá (ssh-copy-id).</span></div>
    </details>`;
};

const nodeRow = (n: FleetNode, v: FleetView) => {
  const open = fleetState.open.has(n.dnsName || n.id);
  const sub = [n.osLabel, n.ips[0], n.owner].filter(Boolean).map((x) => esc(x)).join(' · ');
  const label = n.dita.state === 'offline' && n.lastSeen ? `Desligado · ${timeAgo(n.lastSeen)}` : n.dita.state === 'offline' ? 'Desligado' : n.os === 'ios' ? 'Disponível para Android' : n.dita.label;
  return `<li class="node ${open ? 'open' : ''} ${n.online ? '' : 'is-off'}" data-key="${esc(n.dnsName || n.id)}">
    <div class="node-row">
      <button class="node-hit" data-toggle aria-expanded="${open}">
        ${nodeIcon(n)}
        <span class="node-id"><span class="node-name"><b>${esc(n.name)}</b>${n.isServer ? `<span class="tag star">${ico('star')}atende o celular</span>` : ''}</span><small>${sub}</small></span>
      </button>
      <span class="pill ${pillClass[n.dita.state]}">${n.dita.running === false && installed(n) ? `${esc(label)} · parado` : esc(label)}</span>
      <span class="node-quick">${primaryAction(n)}</span>
      <button class="chev" data-toggle aria-label="${open ? 'Fechar' : 'Abrir'} detalhes de ${esc(n.name)}" aria-expanded="${open}">${ico('chevron')}</button>
    </div>
    ${open ? `<div class="node-detail">${nodeDetail(n, v)}</div>` : ''}
  </li>`;
};

screens.aparelhos = () => {
  const v = fleetState.view;
  const nodes = v?.nodes ?? [];
  const online = nodes.filter((n) => n.online).length;
  const withDita = nodes.filter((n) => installed(n) || n.isSelf).length;
  const server = nodes.find((n) => n.isServer);
  $('#main').innerHTML = `
    <header class="page-head"><h1>Aparelhos</h1><p>Todos os aparelhos da sua rede Tailscale. Instale o Dita nos seus outros computadores e escolha qual deles atende o celular.</p></header>
    <section class="card fleet-sum">
      <div class="sum-items">
        <div><b>${v ? nodes.length : '—'}</b><span>aparelhos</span></div>
        <div><b>${v ? online : '—'}</b><span>ligados</span></div>
        <div><b>${v ? withDita : '—'}</b><span>com Dita</span></div>
        <div class="grow"><b class="srv">${server ? esc(server.name) : '—'}</b><span>atende o celular</span></div>
      </div>
      <button class="btn ghost sm" id="b-fleet-refresh" ${fleetState.loading ? 'disabled' : ''}>${ico('refresh', fleetState.loading ? 'spin' : '')}${fleetState.loading ? 'Procurando…' : 'Atualizar'}</button>
    </section>
    ${fleetState.error ? `<section class="card warn-card"><b>Não deu para ver a rede Tailscale</b><p>${esc(fleetState.error)}</p><a href="#" data-go="tailscale">Abrir aba Tailscale</a></section>` : ''}
    ${v ? `<ul class="fleet">${nodes.map((n) => nodeRow(n, v)).join('')}</ul>`
      : !fleetState.error ? `<ul class="fleet">${[0, 1, 2, 3].map((i) => `<li class="node skel-node"><div class="node-row"><span class="os-tile sk"></span><span class="grow"><span class="sk" style="width:${44 - i * 5}%"></span><span class="sk sm" style="width:${30 + i * 6}%"></span></span></div></li>`).join('')}</ul>` : ''}
    <section class="card">
      <details class="adv flush"><summary>Avançado</summary>
        <label class="field"><span>Página para baixar o app Android (vira QR para os celulares da lista)</span>
          <input id="f-apk" value="${esc(v?.androidUrl ?? '')}" placeholder="https://…/dita.apk" spellcheck="false"></label>
        <div class="row"><button class="btn ghost sm" id="b-apk">Salvar</button></div>
        <h3 class="mt">Como funciona e o que o app nunca faz</h3>
        <ul class="safety">
          <li>A lista vem da Tailscale deste computador. Nos computadores, o Dita verifica se o servidor responde. No Android, identifica o aparelho pelo acesso pareado via Tailscale.</li>
          <li>Instalar, atualizar e o resto entram no outro computador pela <b>Tailscale</b> (quando ele permite) ou pelo <b>ssh</b> com as suas chaves, nunca com senha. Antes de qualquer coisa aparece o plano, com os comandos exatos em “Ver comandos”.</li>
          <li>O Dita fica numa pasta só dele, atende só o próprio computador até você deixar o celular alcançá-lo, e a chave de acesso é criada lá.</li>
          <li>Nunca usa senha de administrador nem instala outros programas sem mostrar o comando e pedir confirmação. Não mexe em outros serviços ou arquivos.</li>
        </ul>
      </details>
    </section>`;
  bindFleet();
};

const bindFleet = () => {
  $('#b-fleet-refresh')?.addEventListener('click', () => void loadFleet());
  $$('[data-go]').forEach((a) => a.addEventListener('click', (e) => { e.preventDefault(); go(a.dataset.go!); }));
  $('#b-apk')?.addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, async () => {
    await call('fleet_settings', { androidUrl: $<HTMLInputElement>('#f-apk').value });
    editsOf('aparelhos').delete('f-apk');
    await loadFleet();
  }, 'Salvo'));
  $$('.node').forEach((li) => {
    const key = li.dataset.key!;
    const n = fleetState.view?.nodes.find((x) => (x.dnsName || x.id) === key);
    if (!n) return;
    $$('[data-toggle]', li).forEach((b) => b.addEventListener('click', () => {
      if (fleetState.open.has(key)) fleetState.open.delete(key); else fleetState.open.add(key);
      render('aparelhos');
      document.querySelector<HTMLElement>(`.node[data-key="${CSS.escape(key)}"] .chev`)?.focus({ preventScroll: true });
    }));
    $$('[data-act]', li).forEach((b) => b.addEventListener('click', (e) => { e.stopPropagation(); void nodeAction(n, b.dataset.act!, b as HTMLButtonElement, li); }));
  });
};

const nodeAction = async (n: FleetNode, act: string, btn: HTMLButtonElement, li: HTMLElement) => {
  if (act === 'app') return showAndroidQr();
  if (act === 'local') return run(btn, async () => { await call('fleet_use_local'); state.pair = null; await loadFleet(); }, 'O celular volta a usar este computador');
  if (act === 'prefs') {
    const field = (k: string) => $<HTMLInputElement>(`[data-pref="${k}"]`, li);
    return run(btn, async () => {
      await call('fleet_prefs', { input: { dns: n.dnsName, user: field('user').value, transport: field('transport').value, httpsPort: Number(field('httpsPort').value) || 0 } });
      for (const k of ['user', 'transport', 'httpsPort']) editsOf('aparelhos').delete(field(k).id);
      await loadFleet();
    }, 'Salvo');
  }
  const action: FleetAction = act === 'install' ? { kind: 'install', serve: !n.url, linger: false } : { kind: act as Exclude<FleetAction['kind'], 'install'> };
  await openPlan(n, action, btn);
};

const showAndroidQr = async () => {
  const url = fleetState.view?.androidUrl ?? '';
  if (!url) {
    toast('Coloque o link do app Android em Aparelhos › Avançado.', 'err');
    return;
  }
  try {
    const svg = await call<string>('fleet_android_qr', { url });
    const m = modal(`<div class="req"><h3>App Dita para Android</h3><p class="muted">Aponte a câmera do celular para baixar.</p>
      <div class="qr small-qr">${svg}</div><div class="code-copy"><code>${esc(url)}</code><button class="btn ghost sm" data-a="copy">${ico('copy')}Copiar</button></div>
      <div class="row center"><button class="btn primary" data-a="x" autofocus>Fechar</button></div></div>`, { label: 'App Dita para Android' });
    $('[data-a="copy"]', m.box).addEventListener('click', () => void copy(url));
    $('[data-a="x"]', m.box).addEventListener('click', () => m.close());
  } catch (e) { toast(errText(e), 'err'); }
};

const planBody = (p: Plan, n: FleetNode) => {
  const a = p.action;
  const opts = a.kind === 'install' ? `<div class="plan-opts">
      ${toggle('o-serve', a.serve, 'Deixar o celular alcançar esse computador', 'Pela Tailscale. Muda o que esse computador mostra na Tailscale (só esta porta).')}
      ${n.os === 'linux' ? toggle('o-linger', a.linger, 'Deixar sempre ligado', 'Continua ligado mesmo sem ninguém conectado nele. Se precisar de administrador, o app mostra o comando.') : ''}
    </div>` : '';
  // Primeiro o que vai acontecer, em português; os comandos exatos ficam em "Ver comandos" (antes de confirmar).
  return `<div class="plan-head">${nodeIcon(n)}<div class="grow"><h3 id="plan-title">${esc(p.title)}</h3><p class="muted">${esc(p.intro)}</p></div></div>
    ${opts}
    <ol class="plan-steps">${p.steps.map((s, i) => `<li data-i="${i}"><span class="ps-n">${i + 1}</span><b>${esc(s.label)}</b><span class="ps-st" aria-hidden="true"></span></li>`).join('')}</ol>
    ${p.notes.length ? `<ul class="plan-notes">${p.notes.map((x) => `<li>${esc(x)}</li>`).join('')}</ul>` : ''}
    <details class="adv plan-cmds"><summary>${ico('terminal')}Ver comandos</summary>
      <p class="muted small">Entra em <span class="mono">${esc(p.host)}</span> via ${esc(p.transport)}. O app roda exatamente isto, nesta ordem:</p>
      <ol class="cmd-list">${p.steps.map((s) => `<li><pre class="cmd">${esc(s.command)}</pre>${s.detail ? `<details class="ps-detail"><summary>PowerShell que vai no -EncodedCommand</summary><pre class="cmd">${esc(s.detail)}</pre></details>` : ''}</li>`).join('')}</ol>
    </details>
    <p class="sr-only" id="plan-live" role="status" aria-live="polite"></p>
    <div class="plan-log" hidden><div class="log-head"><b>Progresso</b><span class="muted small">chaves e senhas aparecem como ••••</span></div><pre tabindex="0" aria-label="Registro do progresso"></pre></div>
    <div class="plan-result" hidden></div>
    <div class="row end plan-btns"><button class="btn ghost" data-a="cancel" autofocus>Cancelar</button><button class="btn ${p.danger ? 'danger' : 'primary'}" data-a="run">${esc(p.okLabel)}</button></div>`;
};

const openPlan = async (n: FleetNode, action: FleetAction, btn?: HTMLButtonElement) => {
  if (btn) btn.disabled = true;
  let plan: Plan;
  try {
    plan = await call<Plan>('fleet_plan', { dns: n.dnsName, action });
  } catch (e) {
    toast(errText(e), 'err');
    return;
  } finally {
    if (btn) btn.disabled = false;
  }
  let running = false;
  let finished = false;
  const m = modal('', { cls: 'wide', canClose: () => !running, onClose: () => { if (finished) void loadFleet(); }, label: plan.title });
  const box = m.box;
  const render = () => {
    box.innerHTML = planBody(plan, n);
    $('[data-a="cancel"]', box).addEventListener('click', () => { if (!running) m.close(); });
    $('[data-a="run"]', box).addEventListener('click', () => void start());
    $$('pre.cmd', box).forEach((pre) => { pre.title = 'Clique para ver o comando inteiro'; pre.addEventListener('click', () => pre.classList.add('full')); });
    for (const id of ['o-serve', 'o-linger']) {
      box.querySelector<HTMLInputElement>(`#${id}`)?.addEventListener('change', async () => {
        const next: FleetAction = { kind: 'install', serve: !!box.querySelector<HTMLInputElement>('#o-serve')?.checked, linger: !!box.querySelector<HTMLInputElement>('#o-linger')?.checked };
        const open = box.querySelector<HTMLDetailsElement>('.plan-cmds')?.open;
        try { plan = await call<Plan>('fleet_plan', { dns: n.dnsName, action: next }); render(); if (open) box.querySelector<HTMLDetailsElement>('.plan-cmds')!.open = true; box.querySelector<HTMLElement>(`#${id}`)?.focus(); } catch (e) { toast(errText(e), 'err'); }
      });
    }
  };
  const start = async () => {
    if (plan.confirmTwice && !(await confirmDialog(`Desinstalar mesmo de ${plan.nodeName}?`, `<p>${plan.notes.map(esc).join('</p><p>')}</p>`, 'Sim, desinstalar', true))) return;
    running = true;
    box.classList.add('running');
    $$('.plan-opts input', box).forEach((i) => ((i as HTMLInputElement).disabled = true));
    const runBtn = $<HTMLButtonElement>('[data-a="run"]', box);
    const cancel = $<HTMLButtonElement>('[data-a="cancel"]', box);
    runBtn.disabled = true;
    runBtn.classList.add('busy');
    runBtn.textContent = 'Rodando…';
    $('#plan-live', box).textContent = `Começou: ${plan.title}`;
    cancel.disabled = true;
    const logBox = $('.plan-log', box);
    logBox.hidden = false;
    const pre = $('pre', logBox);
    const li = (i: number) => box.querySelector<HTMLElement>(`.plan-steps li[data-i="${i}"]`);
    // Leitor de tela: cada passo e o resultado são anunciados (o registro linha a linha fica no <pre>).
    const live = $('#plan-live', box);
    const say = (t: string) => { live.textContent = t; };
    const total = plan.steps.length;
    const ch = new Channel<RunEvent>();
    ch.onmessage = (e) => {
      if (e.type === 'step') { li(e.index)?.classList.add('now'); li(e.index)?.scrollIntoView({ block: 'nearest' }); say(`Passo ${e.index + 1} de ${total}: ${e.label}`); }
      if (e.type === 'stepDone') { const el = li(e.index); el?.classList.remove('now'); el?.classList.add(e.ok ? 'ok' : 'fail'); if (!e.ok) say(`O passo ${e.index + 1} falhou`); }
      if (e.type === 'done') say(e.message);
      if (e.type === 'line') { pre.textContent += (pre.textContent ? '\n' : '') + e.text; pre.scrollTop = pre.scrollHeight; }
    };
    let out: Outcome;
    try {
      out = await call<Outcome>('fleet_run', { planId: plan.id, onEvent: ch });
    } catch (e) {
      out = { ok: false, message: errText(e), log: [] };
    }
    running = false;
    finished = true;
    box.classList.remove('running');
    const res = $('.plan-result', box);
    res.hidden = false;
    res.className = `plan-result ${out.ok ? 'ok' : 'fail'}`;
    const nodeMissing = !out.ok && out.inspect && !out.inspect.nodeOk;
    res.innerHTML = `${icon(out.ok, true)}<div class="grow"><b>${esc(out.message)}</b>
      ${out.manual ? `<div class="code-copy"><code>${esc(out.manual)}</code><button class="btn ghost sm" data-a="copy">${ico('copy')}Copiar</button></div>` : ''}</div>`;
    $('[data-a="copy"]', res)?.addEventListener('click', () => void copy(out.manual!));
    res.scrollIntoView({ block: 'nearest', behavior: reducedMotion.matches ? 'auto' : 'smooth' });
    cancel.hidden = true;
    const close = document.createElement('button');
    close.className = 'btn primary';
    close.textContent = 'Fechar';
    close.addEventListener('click', () => m.close());
    runBtn.replaceWith(close);
    close.focus();
    if (nodeMissing) {
      const b = document.createElement('button');
      b.className = 'btn ghost';
      b.textContent = 'Instalar Node.js…';
      b.addEventListener('click', () => { m.close(); void openPlan(n, { kind: 'installNode' }); });
      $('.plan-btns', box).prepend(b);
    }
  };
  render();
  m.el.setAttribute('aria-labelledby', 'plan-title');
};

const loadFleet = async () => {
  fleetState.loading = true;
  render('aparelhos');
  try {
    fleetState.view = await call<FleetView>('fleet_list');
    fleetState.error = '';
  } catch (e) {
    fleetState.error = errText(e);
  } finally {
    fleetState.loading = false;
  }
  render('aparelhos');
};

// ---------- Teclado (perfil sincronizado) ----------
// Salva sozinho 1,2 s depois da última mudança (como o Android). Só os campos mexidos aqui vão por cima
// do perfil mais novo; o tema conta por propriedade (modo, cor principal, fundo, teclas, acabamento),
// então mudar a cor aqui não desfaz um acabamento trocado no celular. O que mudar durante o envio fica
// marcado e vai no próximo.

const THEME_PROPS = ['mode', 'accent', 'base', 'key', 'finish', 'presetId'] as const;
type ThemeProp = (typeof THEME_PROPS)[number];

const draft = (): Profile => (state.draft ??= structuredClone(state.profile.profile));
const setDraft = (k: keyof Profile, v: unknown) => {
  draft()[k] = v;
  state.dirty.add(k as string);
  scheduleSave();
};
const setTheme = (patch: Partial<Theme>) => {
  const t = { ...currentTheme(), ...patch };
  if (!('presetId' in patch)) t.presetId = null;
  draft().theme = t;
  for (const k of Object.keys(patch)) state.dirty.add(`theme.${k}`);
  state.dirty.add('theme.presetId');
  scheduleSave();
  applyAppTheme();
  renderThemeEditor();
  renderPreview();
};

/** Valor de um campo marcado (`theme.accent`, `language`…) como texto, para saber se mudou durante o envio. */
const snapOf = (p: Profile, k: string) => JSON.stringify(k.startsWith('theme.') ? (p.theme as Record<string, unknown> | undefined)?.[k.slice(6)] ?? null : p[k] ?? null);

/** Só os campos editados aqui (o tema por propriedade), por cima do perfil mais novo do servidor. */
const withEdits = (base: Profile, local: Profile): Profile => {
  const out: Profile = { ...base };
  for (const k of state.dirty) {
    if (k.startsWith('theme.')) {
      const prop = k.slice(6) as ThemeProp;
      const t: Record<string, unknown> = { ...DEFAULT_THEME, ...(out.theme ?? {}) };
      const v = (local.theme as Record<string, unknown> | undefined)?.[prop];
      if (v === undefined) delete t[prop]; else t[prop] = v;
      out.theme = t as unknown as Theme;
    } else if (k === 'shortcuts') {
      // A ordem e os fixos são os daqui; ids que só o outro lado conhece (versão mais nova) continuam lá.
      out.shortcuts = mergeShortcuts(base.shortcuts, local.shortcuts);
    } else if (local[k] === undefined) delete out[k];
    else out[k] = local[k];
  }
  return out;
};

const canSave = () => !!state.overview?.relay.running || !!state.profileServer;
let saveTimer = 0;
let saving = false;
const scheduleSave = () => {
  clearTimeout(saveTimer);
  updateSaveUi();
  saveTimer = window.setTimeout(() => void flushSave(), 1200);
};

const flushSave = async () => {
  clearTimeout(saveTimer);
  if (!state.dirty.size || saving) return;
  if (!canSave()) { state.save = { status: 'offline', error: '', at: 0 }; updateSaveUi(); return; }
  saving = true;
  state.save = { status: 'saving', error: '', at: 0 };
  updateSaveUi();
  // O que vai neste envio: ao voltar, só desmarca o que não mudou de novo enquanto isso.
  const sent = new Map([...state.dirty].map((k) => [k, snapOf(draft(), k)]));
  try {
    let base = state.profile.version;
    let body = withEdits(state.profile.profile, draft());
    let done = false;
    for (let attempt = 0; attempt < 3 && !done; attempt++) {
      const r = await call<{ saved: boolean; state: ProfileState; server?: string }>('profile_put', { baseVersion: base, profile: body });
      const st = r.state;
      state.profile = { version: st.version ?? 0, updatedAt: st.updatedAt ?? 0, profile: st.profile ?? {} };
      state.profileServer = r.server ?? '';
      if (r.saved) { done = true; break; }
      // Conflito (409): o celular mudou algo; refaz só com os campos editados aqui por cima do que veio de lá.
      base = state.profile.version;
      body = withEdits(state.profile.profile, draft());
    }
    if (!done) throw new Error('O perfil mudou várias vezes seguidas no celular; tente de novo.');
    for (const [k, v] of sent) if (snapOf(draft(), k) === v) state.dirty.delete(k);
    state.draft = state.dirty.size ? withEdits(state.profile.profile, state.draft ?? {}) : null;
    state.save = { status: 'saved', error: '', at: Date.now() };
  } catch (e) {
    state.save = { status: 'error', error: errText(e), at: 0 };
  } finally {
    saving = false;
  }
  applyAppTheme();
  updateSaveUi();
  if (state.dirty.size && state.save.status === 'saved') scheduleSave();
};

const discardProfile = () => {
  clearTimeout(saveTimer);
  state.draft = null;
  state.dirty.clear();
  state.save = { status: 'idle', error: '', at: 0 };
  applyAppTheme();
  if (state.screen === 'teclado') render('teclado');
  if (state.screen === 'atalhos') scRerender();
  updateSaveUi();
  toast('Mudanças descartadas');
};

/**
 * Situação do salvamento: um selo discreto na tela Teclado e, se não deu para salvar (Dita desligado ou
 * erro), uma barra em QUALQUER tela com "Tentar de novo" e "Descartar": nada fica pendente escondido.
 */
const updateSaveUi = () => {
  const st = state.save.status;
  const pending = state.dirty.size > 0;
  const chip = document.getElementById('save-state');
  if (chip) {
    const [cls, text] = saving || st === 'saving' ? ['busy', 'Salvando…']
      : pending && st === 'offline' ? ['warn', 'Guardado aqui: vai quando o Dita ligar']
      : pending && st === 'error' ? ['warn', 'Não salvou']
      : pending ? ['busy', 'Salvando…']
      : st === 'saved' ? ['ok', state.profileServer ? `Salvo no ${state.profileServer}` : 'Salvo no celular']
      : ['', state.profileServer ? `Sincroniza pelo ${state.profileServer}` : 'Sincronizado com o celular'];
    chip.className = `save-chip ${cls}`;
    chip.innerHTML = `${cls === 'ok' ? ico('check') : cls === 'warn' ? ico('alert') : cls === 'busy' ? '<i class="mini-spin" aria-hidden="true"></i>' : ''}<span>${esc(text)}</span>`;
  }
  const bar = $('#global-save');
  const show = pending && (st === 'error' || st === 'offline') && !saving;
  bar.classList.toggle('show', show);
  bar.toggleAttribute('inert', !show);
  document.body.classList.toggle('gs-on', show);
  $('#gs-msg').textContent = st === 'offline'
    ? 'Mudanças do teclado guardadas aqui: o Dita está desligado. Elas vão para o celular quando ele ligar.'
    : `Não deu para salvar o teclado: ${state.save.error}`;
  $<HTMLButtonElement>('#gs-retry').hidden = st === 'offline' && !canSave();
  updateDirtyUi();
};

const sameTheme = (a: Theme, b: Theme) => a.mode === b.mode && a.accent.toUpperCase() === b.accent.toUpperCase() && a.base.toUpperCase() === b.base.toUpperCase() && (a.key ?? null) === (b.key ?? null) && a.finish === b.finish;

screens.teclado = () => {
  const p = draft();
  const sel = (id: string, v: string | undefined, opts: [string, string][]) => `<select id="${id}">${opts.map(([k, l]) => `<option value="${esc(k)}" ${v === k ? 'selected' : ''}>${esc(l)}</option>`).join('')}</select>`;
  const enabled = p.enabledProviders ?? ['chatgpt', 'claude', 'local'];
  const font = p.keyFont ?? 'system';
  const fonts: [string, string][] = KEY_FONTS.map((f) => [f.id, f.name]);
  if (!KEY_FONTS.some((f) => f.id === font)) fonts.push([font, 'Fonte instalada no celular']);
  const srv = state.profileServer;
  $('#main').innerHTML = `
    <div data-no-keep>
    <header class="page-head with-chip"><div><h1>Teclado</h1><p>Tema e preferências do Dita no celular. Salva sozinho e fica sincronizado: o que você muda aqui aparece lá, e vice-versa.</p></div><span id="save-state" class="save-chip" role="status" aria-live="polite"></span></header>
    ${srv ? `<section class="card note-card"><b>O celular usa o ${esc(srv)}.</b> Estas configurações ficam guardadas lá. <a href="#" data-go="aparelhos">Trocar em Aparelhos</a></section>` : ''}
    <div class="kb-layout">
      <div class="kb-left">
        <section class="card"><h3>Temas prontos</h3><div class="presets" id="presets"></div>
          <div class="card-head mt"><h3>Meus temas</h3><div class="row"><button class="btn ghost sm" id="b-share">${ico('copy')}Compartilhar</button><button class="btn ghost sm" id="b-import">${ico('download')}Importar</button></div></div>
          <div class="presets" id="customs"></div></section>
        <section class="card" id="theme-editor"></section>
      </div>
      <div class="kb-right">
        <section class="card preview-card"><div id="preview"></div><p class="muted small center" id="preview-caption"></p></section>
        <section class="card">
          <h3>Ditado</h3>
          <div class="grid2 tight">
            <label class="field"><span>Idioma</span>${sel('p-lang', p.language ?? 'pt-BR', [['pt-BR', 'Português (Brasil)'], ['pt-PT', 'Português (Portugal)'], ['en-US', 'Inglês (EUA)'], ['es-ES', 'Espanhol'], ['fr-FR', 'Francês'], ['de-DE', 'Alemão'], ['it-IT', 'Italiano']])}</label>
            <label class="field"><span>Quem transcreve primeiro</span>${sel('p-prov', p.defaultProvider ?? 'chatgpt', PROVIDERS.map((x) => [x.id, x.label]))}</label>
          </div>
          <div class="field"><span>Opções que aparecem no teclado</span><div class="chips">${PROVIDERS.map((x) => `<label class="chip"><input type="checkbox" data-prov="${x.id}" ${enabled.includes(x.id) ? 'checked' : ''}><span>${x.label}</span></label>`).join('')}</div></div>
          ${toggle('p-post', p.postprocess ?? false, 'Revisão com IA', 'Uma passada rápida corrige palavras trocadas (1 a 2 s a mais).')}
          <label class="field"><span>Dicionário (um termo por linha, ou <code>errado =&gt; certo</code>)</span><textarea id="p-dict" rows="5" placeholder="deploy&#10;login =&gt; plugin">${esc(p.dictionary ?? '')}</textarea></label>
        </section>
        <section class="card">
          <h3>Escrita</h3>
          <div class="grid2 tight">
            <label class="field"><span>Abrir em</span>${sel('p-open', p.openIn ?? 'LAST', [['LAST', 'O último usado'], ['KEYS', 'Teclas'], ['VOICE', 'Ditado']])}</label>
            <div class="field"><span>Altura</span>${seg('p-size', [['COMPACT', 'Compacta'], ['NORMAL', 'Normal'], ['TALL', 'Alta']], p.kbSize ?? 'NORMAL', 'Altura do teclado')}</div>
          </div>
          <label class="field"><span>Letra das teclas</span>${sel('p-font', font, fonts)}</label>
          <p class="muted small" id="font-note" aria-live="polite"></p>
          ${toggle('p-num', p.numberRow ?? true, 'Linha de números')}
          ${toggle('p-rewrite', p.rewriteEnabled ?? true, 'Reescrever mensagens')}
          <label class="field"><span>Agente de reescrita</span>${sel('p-agent', p.rewriteAgent ?? 'server', [['server', 'Padrão do servidor'], ...writers])}</label>
          ${toggle('p-correct', p.autoCorrect ?? true, 'Correção automática')}
          ${toggle('p-glide', p.glide ?? true, 'Deslizar para digitar')}
          ${toggle('p-hap', p.haptics ?? true, 'Vibrar ao tocar')}
          ${toggle('p-learn', p.learn ?? true, 'Aprender palavras novas', 'Fica só no celular.')}
          ${toggle('p-right', p.toggleRight ?? true, 'Microfone à direita', 'Desligue para canhotos.')}
          <a href="#" class="link-row" data-go="atalhos"><span class="sc-ico" aria-hidden="true">${scIcon(UI_ICONS.grid)}</span><span><b>Atalhos</b><small>${esc(shortcutsSummary(scPrefs()))}</small></span>${ico('chevron', 'chev-ic')}</a>
        </section>
      </div>
    </div>
    </div>`;
  renderPresets();
  renderThemeEditor();
  renderPreview();
  updateSaveUi();
  updateFontNote();
  void ensureKeyFont(font);
  $$('[data-go]').forEach((a) => a.addEventListener('click', (e) => { e.preventDefault(); go(a.dataset.go!); }));
  $('#p-lang').addEventListener('change', (e) => { setDraft('language', (e.target as HTMLSelectElement).value); renderPreview(); });
  // O motor padrão precisa estar entre os visíveis.
  $('#p-prov').addEventListener('change', (e) => {
    const v = (e.target as HTMLSelectElement).value as Provider;
    setDraft('defaultProvider', v);
    const list = draft().enabledProviders ?? ['chatgpt', 'claude', 'local'];
    if (!list.includes(v)) {
      setDraft('enabledProviders', PROVIDERS.map((x) => x.id).filter((id) => id === v || list.includes(id)));
      const c = document.querySelector<HTMLInputElement>(`[data-prov="${v}"]`);
      if (c) c.checked = true;
    }
  });
  $('#p-open').addEventListener('change', (e) => setDraft('openIn', (e.target as HTMLSelectElement).value));
  $('#p-font').addEventListener('change', (e) => {
    const id = (e.target as HTMLSelectElement).value;
    setDraft('keyFont', id);
    updateFontNote();
    void ensureKeyFont(id);
    renderPreview();
    renderThemeEditor();
  });
  $('#p-dict').addEventListener('input', (e) => setDraft('dictionary', (e.target as HTMLTextAreaElement).value));
  $$<HTMLInputElement>('[data-prov]').forEach((c) => c.addEventListener('change', () => {
    const list = $$<HTMLInputElement>('[data-prov]').filter((x) => x.checked).map((x) => x.dataset.prov as Provider);
    if (!list.length) { c.checked = true; return toast('Deixe pelo menos uma opção', 'err'); }
    setDraft('enabledProviders', list);
    if (!list.includes((draft().defaultProvider ?? 'chatgpt') as Provider)) { setDraft('defaultProvider', list[0]); $<HTMLSelectElement>('#p-prov').value = list[0]!; }
  }));
  $('#p-agent').addEventListener('change', (e) => setDraft('rewriteAgent', (e.target as HTMLSelectElement).value));
  for (const [id, k] of [['p-post', 'postprocess'], ['p-num', 'numberRow'], ['p-glide', 'glide'], ['p-correct', 'autoCorrect'], ['p-rewrite', 'rewriteEnabled'], ['p-hap', 'haptics'], ['p-learn', 'learn'], ['p-right', 'toggleRight']] as const) {
    $(`#${id}`).addEventListener('change', (e) => { setDraft(k, (e.target as HTMLInputElement).checked); renderPreview(); });
  }
  $$('#p-size button').forEach((b) => b.addEventListener('click', () => {
    segPick($('#p-size'), b);
    setDraft('kbSize', b.dataset.v);
    renderPreview();
  }));
  $('#b-share').addEventListener('click', () => {
    const t = currentTheme();
    const named = [...PRESETS, ...(draft().customThemes ?? [])].find((x) => sameTheme(x, t));
    const name = named?.name ?? 'Meu tema';
    void copy(shareText(name, t)).then(() => toast(`Código do tema “${name}” copiado: cole numa conversa ou no Dita de outro celular`));
  });
  $('#b-import').addEventListener('click', () => importTheme());
};

// ---------- Atalhos (perfil sincronizado: campo `shortcuts`) ----------
// A mesma tela do Android (Configurações › Atalhos): ligados (arrastar pela alça para reordenar, alfinete
// para fixar até 4 na barra), desligados, "Voltar ao padrão" e a prévia da barra e do painel no tema atual.
// Teclado: Alt+↑/↓ move a linha de qualquer controle; na alça, Espaço pega, setas movem, Espaço solta e
// Esc desfaz; ↑/↓ sozinhas levam ao mesmo controle da linha vizinha. Cada mudança anuncia a nova posição.

const scPrefs = (): ShortcutPrefs => prefsOf(draft().shortcuts);
/** Linha que acabou de ser fixada (o alfinete e o ícone na barra dão um pulinho). */
let scPop = '';
/** Arrasto em andamento: o refresh do perfil espera (não remonta a lista debaixo do dedo). */
let scBusy = false;
let scPendingRender = false;
/** Alça "pega" pelo teclado: id e posição de partida (Esc volta para lá). */
let scGrab: { id: string; from: number } | null = null;

const scIcon = (d: string, cls = '') => `<svg class="ic ${cls}" viewBox="0 0 24 24" aria-hidden="true"><path d="${d}"/></svg>`;
const scPinIcon = (on: boolean) =>
  `<svg class="ic sc-pin-ic ${on ? 'on' : ''}" viewBox="0 0 24 24" aria-hidden="true"><path class="head" d="${UI_ICONS.pinHead}"/><path d="${UI_ICONS.pinNeedle}"/></svg>`;
const scTitle = (id: string) => shortcutDef(id)?.title ?? id;
const scAnnounce = (msg: string) => {
  const el = document.getElementById('sc-live');
  if (!el) return;
  // Mesmo texto duas vezes seguidas também é lido.
  el.textContent = '';
  requestAnimationFrame(() => { el.textContent = msg; });
};

const setShortcuts = (next: ShortcutPrefs) => {
  setDraft('shortcuts', normalize(next.enabled, next.pinned, next.off));
};

/** Redesenha a tela animando as linhas da posição antiga para a nova (FLIP) e mantém o foco à vista. */
const scRerender = () => {
  if (state.screen !== 'atalhos') return;
  const before = new Map($$('.sc-row').map((el) => [el.dataset.id!, el.getBoundingClientRect()]));
  render('atalhos');
  const focused = document.activeElement as HTMLElement | null;
  if (focused?.closest('.sc-row')) focused.scrollIntoView({ block: 'nearest', behavior: reducedMotion.matches ? 'auto' : 'smooth' });
  if (reducedMotion.matches) return;
  for (const el of $$('.sc-row')) {
    const b = before.get(el.dataset.id!);
    const a = el.getBoundingClientRect();
    if (!b) { el.animate([{ opacity: 0, transform: 'translateY(6px)' }, { opacity: 1, transform: 'none' }], { duration: 220, easing: 'cubic-bezier(.2,.8,.2,1)' }); continue; }
    const dx = b.left - a.left, dy = b.top - a.top;
    if (Math.abs(dx) < 1 && Math.abs(dy) < 1) continue;
    el.animate([{ transform: `translate(${dx}px, ${dy}px)` }, { transform: 'none' }], { duration: 300, easing: 'cubic-bezier(.2,.8,.2,1)' });
  }
};

const scRow = (id: string, p: ShortcutPrefs, i: number, n: number, full: boolean) => {
  const d = shortcutDef(id)!;
  const on = isEnabled(p, id);
  const pinned = isPinned(p, id);
  const blocked = full && !pinned;
  const t = esc(d.title);
  const note = id === 'bitwarden' ? 'Aparece quando o Bitwarden estiver instalado no celular' : d.detail;
  return `<li class="sc-row ${on ? 'on' : 'off'} ${pinned ? 'pinned' : ''} ${scGrab?.id === id ? 'grabbed' : ''}" data-id="${esc(id)}" data-i="${i}">
    <span class="sc-ico" aria-hidden="true">${scIcon(SHORTCUT_ICONS[id] ?? '')}</span>
    <span class="sc-text"><b id="sc-t-${esc(id)}">${t}</b><small>${esc(note)}</small></span>
    ${on ? `<span class="sc-move"><button type="button" class="sc-mini" data-move="-1" tabindex="-1" aria-label="Subir ${t}" ${i === 0 ? 'disabled' : ''}>${scIcon(UI_ICONS.up)}</button><button type="button" class="sc-mini" data-move="1" tabindex="-1" aria-label="Descer ${t}" ${i === n - 1 ? 'disabled' : ''}>${scIcon(UI_ICONS.down)}</button></span>` : ''}
    <button type="button" class="sc-pin ${pinned ? 'on' : ''} ${scPop === id ? 'pop' : ''}" id="sc-pin-${esc(id)}" data-col="pin" aria-pressed="${pinned}" aria-label="Fixar ${t} na barra"
      ${blocked ? `aria-disabled="true" aria-describedby="sc-full"` : ''} title="${pinned ? 'Na barra: clique para tirar' : blocked ? 'Barra cheia: tire um para fixar este' : 'Fixar na barra'}">${scPinIcon(pinned)}</button>
    <label class="switch-row sc-switch" title="${on ? 'Desligar' : 'Ligar'}"><input type="checkbox" role="switch" id="sc-on-${esc(id)}" data-col="on" ${on ? 'checked' : ''} aria-labelledby="sc-t-${esc(id)}"><i class="switch" aria-hidden="true"></i></label>
    ${on ? `<button type="button" class="sc-handle" id="sc-h-${esc(id)}" data-col="handle" aria-label="Reordenar ${t}, posição ${i + 1} de ${n}" aria-describedby="sc-help" aria-keyshortcuts="Alt+ArrowUp Alt+ArrowDown" aria-pressed="${scGrab?.id === id}">${scIcon(UI_ICONS.drag)}</button>` : '<span class="sc-handle-gap" aria-hidden="true"></span>'}
  </li>`;
};

screens.atalhos = () => {
  const p = scPrefs();
  const on = enabledKnown(p);
  const off = SHORTCUTS.map((s) => s.id).filter((id) => !isEnabled(p, id));
  const full = !canPin(p);
  const bar = pinnedKnown(p).length;
  const srv = state.profileServer;
  $('#main').innerHTML = `
    <div data-no-keep>
    <header class="page-head with-chip"><div><h1>Atalhos</h1><p>Colar, copiados, câmera e os outros botões do teclado. Toque em ${scIcon(UI_ICONS.grid, 'inline')} no teclado para abrir todos; os fixados ficam na barra quando não há palavras sugeridas (até ${MAX_PINNED}).</p></div><span id="save-state" class="save-chip" role="status" aria-live="polite"></span></header>
    ${srv ? `<section class="card note-card"><b>O celular usa o ${esc(srv)}.</b> Estes atalhos ficam guardados lá. <a href="#" data-go="aparelhos">Trocar em Aparelhos</a></section>` : ''}
    <div class="sc-layout">
      <div class="sc-lists">
        <section class="card sc-card" aria-labelledby="sc-on-h">
          <div class="card-head"><h3 id="sc-on-h">Ligados <span class="sc-count">${on.length}</span></h3>
            <span class="sc-meter ${full ? 'full' : ''}" aria-label="${bar} de ${MAX_PINNED} na barra">${Array.from({ length: MAX_PINNED }, (_, i) => `<i class="${i < bar ? 'on' : ''}"></i>`).join('')}<b>${bar} de ${MAX_PINNED} na barra</b></span></div>
          <p class="muted small" id="sc-help">Arraste pela alça ${scIcon(UI_ICONS.drag, 'inline')} para mudar a ordem (ou Alt/⌥ + ↑ ↓). Na alça, Espaço pega e solta; Esc desfaz.</p>
          ${on.length ? `<ol class="sc-list" id="sc-on" aria-labelledby="sc-on-h">${on.map((id, i) => scRow(id, p, i, on.length, full)).join('')}</ol>`
            : `<div class="sc-empty">${scIcon(UI_ICONS.grid)}<b>Nenhum atalho ligado</b><span class="muted small">Ligue abaixo os que quiser usar.</span></div>`}
          <p class="sc-full muted small" id="sc-full" ${full ? '' : 'hidden'}>${ico('alert')}Barra cheia: tire um da barra para fixar outro.</p>
        </section>
        ${off.length ? `<section class="card sc-card" aria-labelledby="sc-off-h"><h3 id="sc-off-h">Desligados <span class="sc-count">${off.length}</span></h3>
          <ul class="sc-list" id="sc-off" aria-labelledby="sc-off-h">${off.map((id, i) => scRow(id, p, i, off.length, full)).join('')}</ul></section>` : ''}
      </div>
      <aside class="sc-side">
        <section class="card sc-preview-card" aria-labelledby="sc-prev-h">
          <h3 id="sc-prev-h">Como fica no teclado</h3>
          <div class="sc-strip-wrap"><div class="sc-strip" id="sc-strip" role="img"></div></div>
          <p class="muted small">A barra, quando não há palavras sugeridas.</p>
          <div class="sc-panel" id="sc-panel"></div>
          <p class="muted small">O painel que abre no ${scIcon(UI_ICONS.grid, 'inline')}, na ordem da lista.</p>
          <div class="row end"><button type="button" class="btn ghost sm" id="sc-reset" ${isDefault(p) ? 'disabled' : ''}>${ico('refresh')}Voltar ao padrão</button></div>
        </section>
        <p class="muted small sc-foot">Câmera, galeria e leitores não aparecem em campos de senha. O que você copia fica só no celular, por 1 hora.</p>
      </aside>
    </div>
    <div class="sr-only" id="sc-live" aria-live="polite"></div>
    </div>`;
  scPreview(p);
  updateSaveUi();
  scPop = '';
  void ensureKeyFont(draft().keyFont);
  $$('[data-go]').forEach((a) => a.addEventListener('click', (e) => { e.preventDefault(); go(a.dataset.go!); }));
  $('#sc-reset').addEventListener('click', () => {
    setShortcuts(resetToDefault(scPrefs()));
    scRerender();
    // O botão fica desligado (já é o padrão): o foco vai para o título da lista, não se perde.
    const h = $('#sc-on-h');
    h.tabIndex = -1;
    h.focus({ preventScroll: true });
    scAnnounce('Atalhos de volta ao padrão');
    toast('Atalhos de volta ao padrão');
  });
  bindShortcutRows();
};

/** A prévia: a barra (configurações, ▦, os fixados e o microfone) e o painel, no tema e no material atuais. */
const scPreview = (p: ShortcutPrefs) => {
  const sEl = document.getElementById('sc-strip');
  const pEl = document.getElementById('sc-panel');
  if (!sEl || !pEl) return;
  const prof = draft();
  const t = currentTheme();
  const dark = resolveDark(t.mode, systemDark.matches);
  const pal = derive(t, dark);
  const finish = t.finish || 'FLAT';
  const right = prof.toggleRight ?? true;
  // Na prévia o Bitwarden conta como instalado (no celular, só aparece se estiver).
  const pinned = strip(p, { bitwardenInstalled: true });
  const ico44 = (d: string, cls = '') => `<span class="sc-k ${cls}">${scIcon(d)}</span>`;
  const mic = `<span class="sc-k"><span class="sc-mic" style="background:${pal.key};color:${pal.micTint}">${scIcon(SHORTCUT_ICONS.dictation!)}</span></span>`;
  const sides = [ico44(SHORTCUT_ICONS.settings!), ico44(UI_ICONS.grid)];
  sEl.style.backgroundColor = pal.board;
  sEl.style.color = pal.onBoardHint;
  sEl.innerHTML = `<canvas class="sc-mat" aria-hidden="true"></canvas>
    ${right ? sides.join('') : mic}
    <span class="sc-mid">${pinned.length ? pinned.map((id) => ico44(SHORTCUT_ICONS[id]!, scPop === id ? 'pop' : '')).join('') : '<span class="sc-none">Sem atalhos na barra</span>'}</span>
    ${right ? mic : [...sides].reverse().join('')}`;
  sEl.setAttribute('aria-label', pinned.length ? `Prévia da barra: ${pinned.map(scTitle).join(', ')}` : 'Prévia da barra: sem atalhos fixados');
  const list = panel(p, { bitwardenInstalled: true });
  pEl.style.backgroundColor = pal.board;
  pEl.style.fontFamily = fontCss(prof.keyFont);
  const gridScroll = pEl.querySelector('.sc-grid')?.scrollTop ?? 0;
  // Só a grade rola (como no celular, três fileiras à vista); o fundo no material fica parado atrás.
  pEl.innerHTML = `<canvas class="sc-mat" aria-hidden="true"></canvas>${list.length
    ? `<div class="sc-grid" role="region" tabindex="0" aria-label="${esc(`Prévia do painel: ${list.map(scTitle).join(', ')}`)}">${list.map((id) => `<span class="sc-tile ${scPop === id ? 'pop' : ''}" aria-hidden="true" style="background-color:${pal.key};color:${pal.label}"><canvas class="sc-mat" aria-hidden="true"></canvas>${scIcon(SHORTCUT_ICONS[id]!)}<small>${esc(shortcutDef(id)!.label)}</small></span>`).join('')}</div>`
    : `<div class="sc-panel-empty" role="img" aria-label="Prévia do painel: nenhum atalho ligado" style="color:${pal.onBoardHint}">${scIcon(UI_ICONS.grid)}<b>Nenhum atalho ligado</b><small>Ligue na lista os que quiser usar.</small></div>`}`;
  const grid = pEl.querySelector<HTMLElement>('.sc-grid');
  if (grid) grid.scrollTop = gridScroll;
  // Material de verdade (o mesmo shader dos temas): fundo da barra, do painel e de cada quadradinho.
  const paint = (c: HTMLCanvasElement, color: string, isKey: boolean, radius: number) => {
    const host = c.parentElement!;
    const w = Math.round(host.clientWidth), h = Math.round(host.clientHeight);
    if (!w || !h) return;
    if (drawThumb(c, { w, h, finish, color, dark, isKey, radius, angle: prof.lightAngle ?? 315 })) { c.style.width = `${w}px`; c.style.height = `${h}px`; }
  };
  paint(sEl.querySelector('canvas')!, pal.board, false, 14);
  paint(pEl.querySelector(':scope > canvas')!, pal.board, false, 14);
  $$<HTMLCanvasElement>('.sc-tile canvas', pEl).forEach((c) => paint(c, pal.key, true, 14));
};

/** Ordem atual na tela (durante o arrasto ela muda antes do estado). */
const scDomOrder = () => $$('#sc-on .sc-row').map((el) => el.dataset.id!);

const scMove = (id: string, to: number, announce = true) => {
  const p = scPrefs();
  const list = enabledKnown(p);
  const from = list.indexOf(id);
  const dest = Math.max(0, Math.min(list.length - 1, to));
  if (from < 0 || from === dest) return false;
  setShortcuts(move(p, from, dest));
  scRerender();
  if (announce) scAnnounce(`${scTitle(id)}: posição ${dest + 1} de ${list.length}`);
  return true;
};

const bindShortcutRows = () => {
  const main = $('#main');
  $$<HTMLInputElement>('.sc-row input[data-col="on"]').forEach((c) => c.addEventListener('change', () => {
    const id = c.closest<HTMLElement>('.sc-row')!.dataset.id!;
    setShortcuts(setEnabled(scPrefs(), id, c.checked));
    scPreview(scPrefs());
    scAnnounce(c.checked ? `${scTitle(id)} ligado, no fim da lista` : `${scTitle(id)} desligado`);
    // O interruptor termina de deslizar e só então a linha muda de lista.
    window.setTimeout(scRerender, reducedMotion.matches ? 0 : 170);
  }));
  $$<HTMLButtonElement>('.sc-row .sc-pin').forEach((b) => b.addEventListener('click', () => {
    const id = b.closest<HTMLElement>('.sc-row')!.dataset.id!;
    const p = scPrefs();
    const pinned = isPinned(p, id);
    if (!pinned && !canPin(p)) {
      b.classList.remove('shake'); void b.offsetWidth; b.classList.add('shake');
      scAnnounce('Barra cheia: tire um da barra para fixar outro');
      return toast('Barra cheia: tire um da barra para fixar outro.', 'err');
    }
    const next = setPinned(p, id, !pinned);
    setShortcuts(next);
    if (!pinned) scPop = id;
    scRerender();
    scAnnounce(pinned ? `${scTitle(id)} saiu da barra` : `${scTitle(id)} fixado na barra (${pinnedKnown(next).length} de ${MAX_PINNED})${isEnabled(p, id) ? '' : ', e ligado'}`);
  }));
  $$<HTMLButtonElement>('.sc-row [data-move]').forEach((b) => b.addEventListener('click', () => {
    const row = b.closest<HTMLElement>('.sc-row')!;
    const id = row.dataset.id!;
    if (scMove(id, Number(row.dataset.i) + Number(b.dataset.move))) {
      // Clique com o mouse: o botão fica sob o ponteiro se a linha ainda puder andar.
      requestAnimationFrame(() => document.querySelector<HTMLButtonElement>(`.sc-row[data-id="${CSS.escape(id)}"] [data-move="${b.dataset.move}"]:not(:disabled)`)?.focus({ preventScroll: true }));
    }
  }));
  // Teclado na lista: Alt+↑/↓ move; ↑/↓ vão ao mesmo controle da linha vizinha; a alça tem o modo "pegar".
  main.querySelectorAll<HTMLElement>('.sc-list').forEach((list) => list.addEventListener('keydown', (e) => {
    const t = e.target as HTMLElement;
    const row = t.closest<HTMLElement>('.sc-row');
    if (!row) return;
    const id = row.dataset.id!;
    const i = Number(row.dataset.i);
    const inOn = list.id === 'sc-on';
    const vertical = e.key === 'ArrowUp' || e.key === 'ArrowDown';
    const delta = e.key === 'ArrowUp' ? -1 : 1;
    const isHandle = t.classList.contains('sc-handle');
    if (isHandle && (e.key === ' ' || e.key === 'Enter')) {
      e.preventDefault();
      if (scGrab?.id === id) {
        scGrab = null;
        scRerender();
        scAnnounce(`${scTitle(id)} solto na posição ${i + 1}`);
      } else {
        scGrab = { id, from: i };
        scRerender();
        scAnnounce(`${scTitle(id)} pego, na posição ${i + 1}. Setas movem, Espaço solta, Esc desfaz.`);
      }
      return;
    }
    if (isHandle && e.key === 'Escape' && scGrab?.id === id) {
      e.preventDefault();
      e.stopPropagation();
      const from = scGrab.from;
      scGrab = null;
      if (!scMove(id, from, false)) scRerender();
      scAnnounce(`Desfeito: ${scTitle(id)} de volta à posição ${from + 1}`);
      return;
    }
    if (inOn && ((vertical && (e.altKey || (isHandle && scGrab?.id === id))) || (isHandle && scGrab?.id === id && (e.key === 'Home' || e.key === 'End')))) {
      e.preventDefault();
      const to = e.key === 'Home' ? 0 : e.key === 'End' ? Infinity : i + delta;
      if (!scMove(id, to === Infinity ? enabledKnown(scPrefs()).length - 1 : to)) scAnnounce(i === 0 && delta < 0 ? `${scTitle(id)} já é o primeiro` : `${scTitle(id)} já é o último`);
      return;
    }
    if (vertical && !e.altKey && !e.shiftKey && !e.metaKey && !e.ctrlKey) {
      const col = t.dataset.col;
      const rows = $$('.sc-row', main);
      const next = rows[rows.indexOf(row) + delta];
      const target = next?.querySelector<HTMLElement>(`[data-col="${col}"]`) ?? next?.querySelector<HTMLElement>('[data-col="on"]');
      if (target) { e.preventDefault(); target.focus(); }
    }
  }));
  // Saiu da alça "pega" (Tab, clique fora): solta onde está. A remontagem da lista também tira o foco por
  // um instante; por isso confere no quadro seguinte se o foco voltou para a mesma alça.
  main.querySelectorAll<HTMLElement>('.sc-handle').forEach((h) => h.addEventListener('blur', () => {
    const id = h.closest<HTMLElement>('.sc-row')!.dataset.id!;
    if (scGrab?.id !== id) return;
    requestAnimationFrame(() => {
      if (scGrab?.id !== id || document.activeElement?.id === `sc-h-${id}`) return;
      scGrab = null;
      document.querySelector(`.sc-row[data-id="${CSS.escape(id)}"]`)?.classList.remove('grabbed');
      document.getElementById(`sc-h-${id}`)?.setAttribute('aria-pressed', 'false');
      scAnnounce(`${scTitle(id)} solto`);
    });
  }));
  main.querySelectorAll<HTMLElement>('#sc-on .sc-handle').forEach((h) => h.addEventListener('pointerdown', (e) => scDragStart(e, h)));
};

/**
 * Arrastar pela alça: a linha segue o ponteiro e as vizinhas abrem espaço quando o centro dela passa do meio
 * delas (como no Android). A ordem só vai para o perfil ao soltar; a prévia acompanha em tempo real.
 * Perto das bordas a tela rola sozinha. Esc cancela.
 */
const scDragStart = (e: PointerEvent, handle: HTMLElement) => {
  if (e.button !== 0 || scBusy) return;
  e.preventDefault();
  const li = handle.closest<HTMLElement>('.sc-row')!;
  const list = li.parentElement!;
  const main = $('#main');
  const id = li.dataset.id!;
  const from = Number(li.dataset.i);
  handle.setPointerCapture(e.pointerId);
  handle.focus({ preventScroll: true });
  scBusy = true;
  scGrab = null;
  let lastY = e.clientY;
  const base = e.clientY + main.scrollTop;
  let shift = 0;
  let raf = 0;
  let ended = false;
  li.classList.add('dragging');
  document.body.classList.add('sc-dragging');
  const neighbors = (dir: 1 | -1) => (dir > 0 ? li.nextElementSibling : li.previousElementSibling) as HTMLElement | null;
  const slide = (el: HTMLElement, dy: number) => {
    if (reducedMotion.matches) return;
    el.animate([{ transform: `translateY(${dy}px)` }, { transform: 'none' }], { duration: 200, easing: 'cubic-bezier(.2,.8,.2,1)' });
  };
  const update = () => {
    let offset = lastY + main.scrollTop - base - shift;
    for (;;) {
      const next = neighbors(1);
      const prev = neighbors(-1);
      if (offset > 0 && next && offset > next.offsetHeight / 2) {
        const h = next.offsetHeight;
        list.insertBefore(next, li);
        shift += h; offset -= h;
        slide(next, li.offsetHeight);
      } else if (offset < 0 && prev && -offset > prev.offsetHeight / 2) {
        const h = prev.offsetHeight;
        list.insertBefore(li, prev);
        shift -= h; offset += h;
        slide(prev, -li.offsetHeight);
      } else break;
      const order = scDomOrder();
      scPreview(normalize([...order, ...scPrefs().enabled.filter((x) => !order.includes(x))], scPrefs().pinned));
    }
    // Não passa do começo nem do fim da lista.
    const top = list.firstElementChild === li ? Math.max(offset, -8) : offset;
    li.style.transform = `translateY(${list.lastElementChild === li ? Math.min(top, 8) : top}px)`;
  };
  const autoscroll = () => {
    const r = main.getBoundingClientRect();
    const edge = 56;
    const v = lastY < r.top + edge ? -(r.top + edge - lastY) / 4 : lastY > r.bottom - edge ? (lastY - (r.bottom - edge)) / 4 : 0;
    if (v) { main.scrollTop += Math.max(-14, Math.min(14, v)); update(); }
    raf = requestAnimationFrame(autoscroll);
  };
  raf = requestAnimationFrame(autoscroll);
  const onMove = (ev: PointerEvent) => { lastY = ev.clientY; update(); };
  const finish = (cancel: boolean) => {
    if (ended) return;
    ended = true;
    cancelAnimationFrame(raf);
    handle.removeEventListener('pointermove', onMove);
    handle.removeEventListener('pointerup', onUp);
    handle.removeEventListener('pointercancel', onCancel);
    window.removeEventListener('keydown', onKey, true);
    document.body.classList.remove('sc-dragging');
    const to = scDomOrder().indexOf(id);
    // A linha assenta no lugar novo (mola curta) e só então a lista é remontada com a ordem salva.
    li.style.transition = reducedMotion.matches ? '' : 'transform 220ms var(--spring)';
    li.style.transform = '';
    const done = () => {
      li.classList.remove('dragging');
      li.style.transition = '';
      scBusy = false;
      if (!cancel && to >= 0 && to !== from) {
        setShortcuts(move(scPrefs(), from, to));
        scAnnounce(`${scTitle(id)}: posição ${to + 1} de ${scDomOrder().length}`);
      }
      if (cancel || scPendingRender || to !== from) { scPendingRender = false; scRerender(); }
      document.getElementById(`sc-h-${id}`)?.focus({ preventScroll: true });
    };
    if (reducedMotion.matches) done(); else window.setTimeout(done, 200);
  };
  const onUp = () => finish(false);
  const onCancel = () => finish(true);
  const onKey = (ev: KeyboardEvent) => { if (ev.key === 'Escape') { ev.preventDefault(); ev.stopPropagation(); finish(true); } };
  handle.addEventListener('pointermove', onMove);
  handle.addEventListener('pointerup', onUp);
  handle.addEventListener('pointercancel', onCancel);
  window.addEventListener('keydown', onKey, true);
};

// ---------- miniaturas com o material de verdade ----------

/** <canvas> que vai receber uma miniatura; o desenho acontece em paintThumbs (depois do innerHTML). */
const thumbSpecs = new Map<string, ThumbSpec>();
let thumbSeq = 0;
const thumbTag = (spec: ThumbSpec, cls: string) => {
  const id = `t${++thumbSeq}`;
  thumbSpecs.set(id, spec);
  return `<canvas class="${cls}" data-th="${id}" aria-hidden="true" style="width:${spec.w}px;height:${spec.h}px"></canvas>`;
};
const paintThumbs = (root: ParentNode) => {
  $$<HTMLCanvasElement>('canvas[data-th]', root).forEach((c) => {
    const spec = thumbSpecs.get(c.dataset.th!);
    if (spec) drawThumb(c, spec);
    thumbSpecs.delete(c.dataset.th!);
  });
};

/** Cartão de tema como no Android: fundo e quatro teclas no material do tema, nome e clima. */
const themeSwatch = (t: NamedTheme, custom: boolean) => {
  const dark = resolveDark(t.mode, systemDark.matches);
  const d = derive(t, dark);
  const active = sameTheme(t, currentTheme());
  const key = (ch: string, color: string, ink: string) =>
    `<i style="background-color:${color}">${thumbTag({ w: 28, h: 34, finish: t.finish, color, dark, isKey: true, radius: 8 }, 'th-key')}<b style="color:${ink}">${ch}</b></i>`;
  return `<span class="preset-wrap"><button class="preset ${active ? 'on' : ''}" data-theme="${esc(t.id)}" data-custom="${custom ? 1 : 0}" aria-pressed="${active}" aria-label="Tema ${esc(t.name)}${t.mood ? `: ${esc(t.mood)}` : ''}">
    <span class="sw" style="background-color:${d.board}">${thumbTag({ w: 200, h: 76, finish: t.finish, color: d.board, dark, isKey: false, radius: 0 }, 'th-bg')}
      <span class="sw-keys">${['D', 'i', 't'].map((ch) => key(ch, d.key, d.label)).join('')}${key('a', d.accent, d.accentText)}</span></span>
    <span class="pname">${esc(t.name)}</span>${t.mood ? `<span class="pmood">${esc(t.mood)}</span>` : ''}</button>${custom ? `<button class="del" data-del="${esc(t.id)}" aria-label="Apagar o tema ${esc(t.name)}">${ico('close')}</button>` : ''}</span>`;
};

const renderPresets = () => {
  const el = document.getElementById('presets');
  if (!el) return;
  const customs = draft().customThemes ?? [];
  el.innerHTML = PRESETS.map((t) => themeSwatch(t, false)).join('');
  $('#customs').innerHTML = customs.map((t) => themeSwatch(t, true)).join('') + `<button class="preset add" id="b-addtheme"><span class="sw plus">${ico('plus')}</span><span class="pname">Salvar o atual</span></button>`;
  paintThumbs(el);
  paintThumbs($('#customs'));
  $$('[data-del]').forEach((b) => b.addEventListener('click', () => {
    setDraft('customThemes', (draft().customThemes ?? []).filter((x) => x.id !== b.dataset.del));
    renderPresets();
  }));
  $$('[data-theme]').forEach((b) => b.addEventListener('click', () => {
    const list = b.dataset.custom === '1' ? customs : PRESETS;
    const t = list.find((x) => x.id === b.dataset.theme);
    if (!t) return;
    setTheme({ mode: t.mode, accent: t.accent, base: t.base, key: t.key ?? null, finish: t.finish, presetId: t.id });
    renderPresets();
    document.querySelector<HTMLElement>(`[data-theme="${CSS.escape(t.id)}"]`)?.focus({ preventScroll: true });
  }));
  $('#b-addtheme').addEventListener('click', () => {
    const m = modal(`<h3>Salvar tema</h3><div class="modal-body"><label class="field"><span>Nome</span><input id="f-tname" maxlength="40" class="wide" placeholder="Meu tema" autofocus></label></div>
      <div class="row end"><button class="btn ghost" data-a="x">Cancelar</button><button class="btn primary" data-a="ok">Salvar</button></div>`, { label: 'Salvar tema' });
    const ok = () => {
      const name = $<HTMLInputElement>('#f-tname', m.box).value.trim() || 'Meu tema';
      addCustomTheme(name, currentTheme());
      m.close();
    };
    $('#f-tname', m.box).addEventListener('keydown', (e) => { if (e.key === 'Enter') ok(); });
    $$('button[data-a]', m.box).forEach((b) => b.addEventListener('click', () => (b.dataset.a === 'ok' ? ok() : m.close())));
  });
};

const addCustomTheme = (name: string, t: Theme) => {
  const id = `custom-${Date.now().toString(36)}`;
  const nt: NamedTheme = { id, name, mode: t.mode, accent: t.accent, base: t.base, finish: t.finish, ...(isColor(t.key) ? { key: t.key } : {}) };
  setDraft('customThemes', [...(draft().customThemes ?? []), nt]);
  setTheme({ mode: t.mode, accent: t.accent, base: t.base, key: t.key ?? null, finish: t.finish, presetId: id });
  renderPresets();
};

/** Importar um código dita-tema: (do Android ou de outro desktop): vira um tema salvo e já fica em uso. */
const importTheme = () => {
  const m = modal(`<h3>Importar tema</h3><div class="modal-body"><p>Cole o código que começa com <code>dita-tema:</code> (pode colar a mensagem inteira).</p>
    <textarea id="f-tcode" rows="4" class="wide" spellcheck="false" placeholder="dita-tema:…" autofocus aria-describedby="f-tcode-err"></textarea>
    <p class="err small" id="f-tcode-err" role="alert"></p></div>
    <div class="row end"><button class="btn ghost" data-a="x">Cancelar</button><button class="btn primary" data-a="ok">Importar</button></div>`, { label: 'Importar tema' });
  const ok = () => {
    const r = decodeThemeCode($<HTMLTextAreaElement>('#f-tcode', m.box).value, THEMES.finishes);
    if (!r) { $('#f-tcode-err', m.box).textContent = 'Esse código não é um tema do Dita.'; return; }
    addCustomTheme(r.name, r.theme);
    m.close();
    toast(`Tema “${r.name}” importado`);
  };
  $$('button[data-a]', m.box).forEach((b) => b.addEventListener('click', () => (b.dataset.a === 'ok' ? ok() : m.close())));
};

/** Direção da luz em palavras (8 direções, como um relógio). */
const lightName = (a: number) => ['do alto', 'do alto à direita', 'da direita', 'de baixo à direita', 'de baixo', 'de baixo à esquerda', 'da esquerda', 'do alto à esquerda'][Math.round((((a % 360) + 360) % 360) / 45) % 8]!;

const renderThemeEditor = () => {
  const el = document.getElementById('theme-editor');
  if (!el) return;
  const t = currentTheme();
  const font = fontCss((state.draft ?? state.profile.profile).keyFont);
  const sw = (name: string, colors: (string | null)[], cur: string | null | undefined, label: string) =>
    colors.map((c) => {
      const on = (cur ?? null)?.toUpperCase?.() === c?.toUpperCase() || (c === null && !isColor(cur));
      return `<button class="color ${on ? 'on' : ''} ${c === null ? 'auto' : ''}" data-${name}="${c ?? ''}" style="${c ? `background:${c}` : ''}" aria-label="${esc(label)}: ${c ?? 'automática'}" aria-pressed="${on}">${c === null ? 'A' : ''}</button>`;
    }).join('') +
    `<label class="color custom" title="Outra cor"><input type="color" data-pick="${name}" value="${isColor(cur) ? cur : '#888888'}" aria-label="${esc(label)}: outra cor">${ico('plus')}</label>`;
  const dark = resolveDark(t.mode, systemDark.matches);
  // Bloco de cada acabamento: fundo e uma tecla "A" no material, nas cores do tema atual (FinishTile).
  const tile = (f: { id: string; label: string }) => {
    const d = derive({ ...t, finish: f.id }, dark);
    const on = t.finish === f.id;
    return `<button class="finish-tile ${on ? 'on' : ''}" data-finish="${esc(f.id)}" aria-pressed="${on}" aria-label="Acabamento ${esc(f.label)}">
      <span class="ft-box" style="background-color:${d.board}">${thumbTag({ w: 64, h: 64, finish: f.id, color: d.board, dark, isKey: false, radius: 14 }, 'th-bg')}
        <span class="ft-key" style="background-color:${d.key}">${thumbTag({ w: 42, h: 42, finish: f.id, color: d.key, dark, isKey: true, radius: 9 }, 'th-key')}<b style="color:${d.label};font-family:${font}">A</b></span></span>
      <span class="ft-name">${esc(f.label)}</span></button>`;
  };
  el.innerHTML = `
    <h3>Personalizar</h3>
    <div class="field"><span>Modo</span><div>${seg('th-mode', [['SYSTEM', 'Sistema'], ['LIGHT', 'Claro'], ['DARK', 'Escuro']], t.mode, 'Modo')}</div></div>
    <div class="field"><span>Cor principal</span><div class="colors">${sw('accent', ACCENTS, t.accent, 'Cor principal')}</div></div>
    <div class="field"><span>Cor alternativa (fundo)</span><div class="colors">${sw('base', BASES, t.base, 'Cor do fundo')}</div></div>
    <div class="field"><span>Cor das teclas</span><div class="colors">${sw('key', KEYS, t.key, 'Cor das teclas')}</div></div>
    <div class="field"><span>Acabamento</span><div class="finish-tiles">${FINISHES.map(tile).join('')}</div></div>
    ${isGlossy(t.finish) ? lightingHtml() : ''}`;
  paintThumbs(el);
  initSegs(el);
  const keepFocus = (sel: string) => requestAnimationFrame(() => document.querySelector<HTMLElement>(sel)?.focus({ preventScroll: true }));
  $$('#th-mode button', el).forEach((b) => b.addEventListener('click', () => { setTheme({ mode: b.dataset.v as Mode }); keepFocus(`#th-mode [data-v="${b.dataset.v}"]`); }));
  $$('[data-accent]', el).forEach((b) => b.addEventListener('click', () => { setTheme({ accent: b.dataset.accent! }); keepFocus(`[data-accent="${b.dataset.accent}"]`); }));
  $$('[data-base]', el).forEach((b) => b.addEventListener('click', () => { setTheme({ base: b.dataset.base! }); keepFocus(`[data-base="${b.dataset.base}"]`); }));
  $$('[data-key]', el).forEach((b) => b.addEventListener('click', () => { setTheme({ key: b.dataset.key || null }); keepFocus(`[data-key="${b.dataset.key}"]`); }));
  $$('[data-finish]', el).forEach((b) => b.addEventListener('click', () => { setTheme({ finish: b.dataset.finish as Finish }); keepFocus(`[data-finish="${b.dataset.finish}"]`); }));
  $$<HTMLInputElement>('[data-pick]', el).forEach((i) => i.addEventListener('change', () => setTheme({ [i.dataset.pick!]: i.value.toUpperCase() } as Partial<Theme>)));
  bindLighting(el);
  if (document.getElementById('presets')) {
    $$('.preset[data-theme]').forEach((b) => {
      const list = b.dataset.custom === '1' ? draft().customThemes ?? [] : PRESETS;
      const x = list.find((y) => y.id === b.dataset.theme);
      const on = !!x && sameTheme(x, t);
      b.classList.toggle('on', on);
      b.setAttribute('aria-pressed', String(on));
    });
  }
};

// Iluminação dos acabamentos brilhantes: fixa num ângulo ou seguindo o movimento do celular.
const lightingHtml = () => {
  const p = draft();
  const angle = p.lightAngle ?? 315;
  const motion = p.lightMotion ?? false;
  const v = lightVector(angle);
  return `<div class="field"><span>Iluminação</span>
    <div>${seg('th-light', [['fixed', 'Fixa'], ['motion', 'Segue o movimento']], motion ? 'motion' : 'fixed', 'Iluminação')}</div>
    <div class="light-row">
      <div class="dial" aria-hidden="true"><i style="left:${v.px}%;top:${v.py}%"></i></div>
      <input type="range" id="th-angle" min="0" max="359" step="1" value="${angle}" aria-label="De onde vem a luz" aria-valuetext="Luz ${lightName(angle)}">
      <b class="angle-val" id="th-angle-v">${esc(lightName(angle))}</b>
    </div>
    <small class="muted">${motion ? 'No celular a luz acompanha a inclinação; esta é a posição de partida.' : 'Arraste para mudar de onde vem a luz.'}</small></div>`;
};

const bindLighting = (el: HTMLElement) => {
  const range = el.querySelector<HTMLInputElement>('#th-angle');
  if (!range) return;
  range.addEventListener('input', () => {
    const a = Number(range.value);
    setDraft('lightAngle', a);
    $('#th-angle-v', el).textContent = lightName(a);
    range.setAttribute('aria-valuetext', `Luz ${lightName(a)}`);
    const v = lightVector(a);
    const dot = el.querySelector<HTMLElement>('.dial i')!;
    dot.style.left = `${v.px}%`;
    dot.style.top = `${v.py}%`;
    setLight(a);
    updateCaption();
  });
  $$('#th-light button', el).forEach((b) => b.addEventListener('click', () => {
    setDraft('lightMotion', b.dataset.v === 'motion');
    renderThemeEditor();
    renderPreview();
    requestAnimationFrame(() => document.querySelector<HTMLElement>(`#th-light [data-v="${b.dataset.v}"]`)?.focus({ preventScroll: true }));
  }));
};

let preview: PreviewHandle | null = null;

/** Aplica o ângulo da luz na prévia (só redesenha se mudou). */
const setLight = (angle: number) => preview?.setLight(angle);

// "Segue o movimento": a prévia balança a luz ±30° em volta do ângulo escolhido, como o celular inclinando.
// No máximo 30 quadros por segundo, só quando o ângulo muda, e parada com a janela escondida ou sem foco.
let motionRaf = 0;
let motionLast = 0;
const lightMoving = () => {
  const p = state.draft ?? state.profile.profile;
  return state.screen === 'teclado' && !!document.getElementById('preview') && !!p.lightMotion && isGlossy(currentTheme().finish)
    && !reducedMotion.matches && !document.hidden && document.hasFocus();
};
const animateLight = () => {
  cancelAnimationFrame(motionRaf);
  if (!lightMoving()) return;
  const tick = (now: number) => {
    if (!lightMoving()) return;
    if (now - motionLast >= 33) {
      motionLast = now;
      const p = state.draft ?? state.profile.profile;
      setLight(Math.round((p.lightAngle ?? 315) + 30 * Math.sin(now / 900)));
    }
    motionRaf = requestAnimationFrame(tick);
  };
  motionRaf = requestAnimationFrame(tick);
};
document.addEventListener('visibilitychange', animateLight);
window.addEventListener('blur', () => cancelAnimationFrame(motionRaf));
window.addEventListener('focus', animateLight);

const updateCaption = () => {
  const el = document.getElementById('preview-caption');
  if (!el) return;
  const p = draft();
  const t = currentTheme();
  const dark = resolveDark(t.mode, systemDark.matches);
  const preset = [...PRESETS, ...(p.customThemes ?? [])].find((x) => x.id === t.presetId);
  el.textContent = `${preset ? preset.name : 'Personalizado'} · ${finishLabel(t.finish)} · ${dark ? 'escuro' : 'claro'}${t.mode === 'SYSTEM' ? ' (sistema)' : ''}${isGlossy(t.finish) ? ` · luz ${p.lightMotion ? 'em movimento' : lightName(p.lightAngle ?? 315)}` : ''}${preview?.mode === 'css' ? ' · prévia simplificada' : ''}`;
};

const renderPreview = () => {
  const el = document.getElementById('preview');
  if (!el) return;
  const p = draft();
  const t = currentTheme();
  const dark = resolveDark(t.mode, systemDark.matches);
  preview = mountPreview(el, {
    theme: t, dark, kbSize: p.kbSize ?? 'NORMAL', numberRow: p.numberRow ?? true, toggleRight: p.toggleRight ?? true,
    language: p.language ?? 'pt-BR', font: fontCss(p.keyFont), lightAngle: p.lightAngle ?? 315,
  });
  updateCaption();
  animateLight();
};
// O WebGL da prévia caiu (suspensão, troca de GPU) ou voltou: remonta na hora (CSS ou WebGL).
onPreviewRendererChange(() => { if (state.screen === 'teclado') renderPreview(); });
// O das miniaturas também: refaz temas, acabamentos e logo.
onThumbRendererChange(() => {
  clearThumbs();
  renderLogo();
  if (state.screen === 'teclado') { renderPresets(); renderThemeEditor(); }
  if (state.screen === 'atalhos') scPreview(scPrefs());
});

let resizeTimer = 0;
window.addEventListener('resize', () => {
  clearTimeout(resizeTimer);
  resizeTimer = window.setTimeout(() => {
    if (state.screen === 'teclado') renderPreview();
    if (state.screen === 'atalhos' && !scBusy) scPreview(scPrefs());
    initSegs($('#main'));
  }, 120);
});

const loadProfile = async () => {
  try {
    const p = await call<ProfileState>('profile_get');
    const changed = p.version !== state.profile.version || (p.server ?? '') !== state.profileServer;
    state.profile = { version: p.version ?? 0, updatedAt: p.updatedAt ?? 0, profile: p.profile ?? {} };
    state.profileServer = p.server ?? '';
    if (!changed) return;
    if (state.dirty.size === 0) {
      state.draft = null;
      applyAppTheme();
      render('teclado');
      // Durante um arrasto a lista não é remontada debaixo do ponteiro: remonta ao soltar.
      if (scBusy) scPendingRender = true; else scRerender();
    } else if (state.draft) {
      // Mudou no celular enquanto você edita aqui: os outros campos acompanham, os seus ficam.
      state.draft = withEdits(state.profile.profile, state.draft);
      if (state.screen === 'atalhos') { if (scBusy) scPendingRender = true; else scRerender(); }
    }
    updateSaveUi();
  } catch { /* desligado */ }
};

// ---------- logo (BrandMark do Android) ----------

/**
 * Mesma geometria do BrandMark: canto 30/108, cursor e duas ondas ampliados 1,15× em volta do centro.
 * Fundo no material do tema (o mesmo shader) ou, no liso, o degradê da cor alternativa.
 */
const renderLogo = () => {
  const host = document.getElementById('logo');
  if (!host) return;
  const t = currentTheme();
  const b = brandColors(t);
  const size = 40;
  const finish = t.finish || 'FLAT';
  const material = finish !== 'FLAT' ? thumbTag({ w: size, h: size, finish, color: b.base, dark: luminance(b.base) < 0.45, isKey: true, radius: size * 30 / 108 }, 'logo-bg') : '';
  // O degradê fica sempre no SVG; com material, o canvas pinta por cima (e, sem WebGL, o degradê aparece).
  host.innerHTML = `<svg viewBox="0 0 108 108" aria-hidden="true" class="logo-under"><defs><linearGradient id="lgu" x1="18" y1="0" x2="90" y2="108" gradientUnits="userSpaceOnUse"><stop offset="0" stop-color="${b.top}"/><stop offset="1" stop-color="${b.bottom}"/></linearGradient></defs><rect width="108" height="108" rx="30" fill="url(#lgu)"/></svg>${material}<svg viewBox="0 0 108 108" aria-hidden="true">

    <rect x="33" y="28.7" width="9.2" height="50.6" rx="4.6" fill="${b.cursor}"/>
    <path d="M49.219 40.801A14.95 14.95 0 0 1 49.219 67.199M53.425 28.787A27.6 27.6 0 0 1 53.425 79.213" fill="none" stroke="${b.wave}" stroke-width="8.05" stroke-linecap="round"/>
  </svg>`;
  paintThumbs(host);
};

// ---------- Área de transferência ----------

const clipPill = (c: ClipStatus) => {
  const [cls, label] = !c.enabled ? ['off', 'Desligada']
    : c.conn === 'connected' ? ['ok', 'Funcionando']
    : c.conn === 'connecting' ? ['muted', 'Conectando…']
    : c.conn === 'outdated' ? ['warn', 'Precisa atualizar o servidor']
    : ['warn', 'Sem conexão'];
  return `<span class="pill ${cls}">${label}</span>`;
};
const clipTime = (ms: number) => new Date(ms).toLocaleTimeString('pt-BR', { hour: '2-digit', minute: '2-digit' });
const clipItem = (title: string, it?: ClipItem, from = '') =>
  `<div class="clip-item"><span>${title}</span>${it
    ? `<q>${esc(it.snippet)}</q><small>${from ? `${esc(from)} · ` : ''}às ${clipTime(it.at)}</small>`
    : '<small class="muted">Nada ainda</small>'}</div>`;

screens.clip = () => {
  const c = state.clip;
  $('#main').innerHTML = `
    <header class="page-head"><h1>Área de transferência</h1><p>Os aparelhos que usam o mesmo servidor compartilham texto. No celular, ative “Sincronizar ao copiar” para compartilhar também com a área de transferência do Android.</p></header>
    <section class="card"><label class="field"><span>Servidor da área de transferência</span><select id="c-hub">
      <option value="">Usar o servidor do ditado</option>
      ${(state.overview?.config.clipHubs ?? []).map(url => `<option value="${esc(url)}" ${url === state.overview?.config.clipHub ? 'selected' : ''}>${esc(url)}</option>`).join('')}
    </select></label><button class="btn ghost sm" id="c-add">Configurar servidor…</button>
      <label class="field"><span>Vincular este servidor a outro para trocar textos entre as duas redes</span><select id="c-peer">
        <option value="">Sem vínculo</option>
        ${(state.overview?.config.clipHubs ?? []).map(url => `<option value="${esc(url)}" ${url === state.overview?.config.clipPeer ? 'selected' : ''}>${esc(url)}</option>`).join('')}
      </select></label></section>
    <section class="card" data-no-keep>
      ${toggle('c-on', !!c?.enabled, 'Compartilhar a área de transferência', 'Só texto (links incluídos).')}
      ${c ? `<div class="clip-state" role="status">${clipPill(c)}${c.enabled && c.message ? `<span class="muted small">${esc(c.message)}</span>` : ''}</div>` : skel(1)}
      ${state.overview?.os === 'macos' ? '<button class="btn ghost sm" id="clip-test">Testar aviso</button>' : ''}
      ${c?.enabled ? `<div class="clip-items">
        ${clipItem('Último texto enviado', c.lastSent)}
        ${clipItem('Último texto recebido', c.lastReceived, c.lastReceived?.device || 'Outro aparelho')}
      </div>
      ${c.lastSkipped ? `<p class="small clip-skip">${ico('alert')}${esc(c.lastSkipped)}</p>` : ''}` : ''}
    </section>
    <section class="card">
      <h3>Como funciona</h3>
      <ul class="clip-how">
        <li>${ico('check')}<span><b>Entre computadores é automático:</b> o que você copia aqui vai sozinho.</span></li>
        <li>${ico('phone')}<span><b>Do celular para cá:</b> com a sincronização automática ligada, basta copiar. Para enviar manualmente, toque em <b>Enviar ao computador</b>.</span></li>
        <li>${ico('key')}<span>${c && !c.hiddenDetection
          ? '<b>Neste sistema o Dita não reconhece senhas copiadas.</b> Se for copiar senhas, desligue antes.'
          : '<b>Senhas não vão:</b> o que gerenciadores de senha copiam marcado como oculto fica só aqui.'}</span></li>
        <li>${ico('other')}<span>O servidor guarda cada item por <b>10 minutos</b>, só na memória: nada vai para o disco.</span></li>
        ${c?.server ? `<li>${ico('laptop')}<span>A área de transferência usa <b>${esc(c.server)}</b>. Os itens chegam aos aparelhos que escolherem esse endereço.</span></li>` : ''}
      </ul>
    </section>`;
  const selectHub = async (url: string, token?: string) => {
    await call('clip_select_hub', { url, token: token ?? null });
    state.overview = await call<Overview>('overview');
    await loadClip();
  };
  $('#c-hub').addEventListener('change', e => void run(null, () => selectHub((e.target as HTMLSelectElement).value)));
  $('#c-peer').addEventListener('change', e => void run(null, async () => {
    await call('save_settings', { input: { clipPeer: (e.target as HTMLSelectElement).value } });
    state.overview = await call<Overview>('overview');
    await loadClip();
  }));
  $('#c-add').addEventListener('click', () => {
    const m = modal(`<h3>Servidor da área de transferência</h3>
      <form><label class="field"><span>Endereço HTTPS</span><input id="hub-url" type="url" required placeholder="https://…"></label>
      <label class="field"><span>Chave deste servidor</span><input id="hub-key" type="password" required autocomplete="off"></label>
      <div class="row end"><button type="button" class="btn ghost">Cancelar</button><button class="btn primary">Salvar</button></div></form>`,
      { label: 'Servidor da área de transferência' });
    m.box.querySelector('button')!.onclick = m.close;
    m.box.querySelector('form')!.onsubmit = e => {
      e.preventDefault();
      void run(null, async () => {
        await selectHub($<HTMLInputElement>('#hub-url').value, $<HTMLInputElement>('#hub-key').value);
        m.close();
      });
    };
  });
  $('#clip-test')?.addEventListener('click', e => void run(e.currentTarget as HTMLButtonElement, () => call('clip_test_notice')));
  $('#c-on').addEventListener('change', (e) => {
    const input = e.target as HTMLInputElement;
    const v = input.checked;
    void run(null, async () => {
      try {
        state.clip = await call<ClipStatus>('clip_set', { enabled: v });
        render('clip');
        toast(v ? 'Área de transferência compartilhada' : 'Área de transferência só neste computador');
      } catch (err) {
        input.checked = !v;
        throw err;
      }
    });
  });
};

const loadClip = async () => {
  try {
    state.clip = await call<ClipStatus>('clip_status');
  } catch { /* mantém o anterior */ }
  render('clip');
};

// ---------- Logs ----------

let logFollow = true;

screens.logs = () => {
  $('#main').innerHTML = `
    <header class="page-head"><h1>Logs</h1><p>O que o Dita deste computador fez por último. Chaves e senhas aparecem escondidas (••••), e o texto que você dita nunca fica registrado.</p></header>
    <section class="card logs-card" data-no-keep>
      <div class="card-head">${toggle('l-follow', logFollow, 'Acompanhar as novas linhas')}<button class="btn ghost sm" id="b-copylogs">${ico('copy')}Copiar</button></div>
      <pre id="logbox" tabindex="0" aria-label="Registro"></pre>
    </section>`;
  const box = $('#logbox');
  box.textContent = state.logs.join('\n') || 'Nada por enquanto.';
  box.scrollTop = box.scrollHeight;
  $('#l-follow').addEventListener('change', (e) => (logFollow = (e.target as HTMLInputElement).checked));
  $('#b-copylogs').addEventListener('click', () => void copy(state.logs.join('\n')));
};

const appendLog = (line: string) => {
  state.logs.push(line);
  if (state.logs.length > 2000) state.logs.splice(0, state.logs.length - 2000);
  const box = document.getElementById('logbox');
  if (box) {
    box.textContent = state.logs.length === 1 ? line : `${box.textContent}\n${line}`;
    if (logFollow) box.scrollTop = box.scrollHeight;
  }
};

// ---------- início ----------

const boot = async () => {
  applyAppTheme();
  await refreshOverview();
  go('inicio');
  state.logs = await call<string[]>('logs').catch(() => []);
  state.autostart = await call<boolean>('autostart_get').catch(() => false);
  render('inicio');
  void loadChecks();
  void loadNetwork();
  void loadProfile();
  void loadDevices();
  void loadClip();
  await listen<string>('relay-log', (e) => appendLog(e.payload));
  await listen<ClipStatus>('clip-state', (e) => { state.clip = e.payload; render('clip'); });
  await listen<PendingRequest[]>('pair-requests', (e) => showRequests(e.payload));
  await listen<boolean>('relay-state', async () => {
    await refreshOverview();
    if (['inicio', 'parear'].includes(state.screen)) render();
    updateSaveUi();
    if (state.overview?.relay.running) { void loadProfile(); void loadDevices(); void flushSave(); }
  });
  $('#gs-retry').addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, flushSave));
  $('#gs-discard').addEventListener('click', discardProfile);
  setInterval(async () => {
    const was = `${state.overview?.relay.running}-${state.overview?.healthy}`;
    await refreshOverview();
    const now = `${state.overview?.relay.running}-${state.overview?.healthy}`;
    if (was !== now && state.screen === 'inicio') render('inicio');
    if (was !== now && state.screen === 'parear' && state.overview?.healthy && !state.pair) void loadPair(false);
  }, 2500);
  setInterval(pollRequests, 1500);
  setInterval(loadProfile, 4000);
  setInterval(() => { if (state.screen === 'inicio' || state.screen === 'parear') void loadDevices(); }, 30000);
  setInterval(() => { if (state.screen === 'rede' || state.screen === 'tailscale') void loadNetwork(true); }, 10000);
  setInterval(() => { if (state.screen === 'aparelhos' && !fleetState.loading && !document.querySelector('dialog[open]')) void loadFleet(); }, 30000);
};

const origFleet = screens.aparelhos;
screens.aparelhos = () => {
  origFleet!();
  if (!fleetState.view && !fleetState.loading && !fleetState.error) void loadFleet();
};
const origPair = screens.parear;
screens.parear = () => {
  origPair!();
  if (!state.pair && !state.pairError) void loadPair(false);
  if (!state.devicesLoaded) void loadDevices();
};

void boot();
