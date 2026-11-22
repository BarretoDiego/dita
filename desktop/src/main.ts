import { Channel, invoke } from '@tauri-apps/api/core';
import { listen } from '@tauri-apps/api/event';
import themesFile from '../../shared/themes.json';
import './styles.css';
import {
  ACCENTS, BASES, DEFAULT_THEME, KEYS,
  appColors, derive, isColor, isGlossy, lightVector, resolveDark,
} from './theme.ts';
import type { Finish, Mode, NamedTheme, Theme } from './theme.ts';

// ---------- tipos vindos do Rust ----------

interface RelayState { running: boolean; pid?: number; startedAt?: number; exitCode?: number; lastError?: string }
interface ConfigView {
  deviceName: string; relayPort: number; tailscaleEnabled: boolean; tailscaleHttpsPort: number;
  lanEnabled: boolean; lanPort: number; customUrls: string[]; hasGeminiKey: boolean; localModelPath: string;
  nodePath: string; relayDir: string; autoStartRelay: boolean;
}
interface Overview { relay: RelayState; healthy: boolean; version?: string; relayDir?: string; config: ConfigView; configDir: string; os: string }
interface Check { ok: boolean; found: boolean; detail: string; path?: string; version?: string; hint?: string }
interface Checks { node: Check; codex: Check; claude: Check; ffmpeg: Check; localModel: Check }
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
interface ProfileState { version: number; updatedAt: number; profile: Profile }
interface Profile {
  theme?: Theme; customThemes?: NamedTheme[]; language?: string; postprocess?: boolean; dictionary?: string;
  defaultProvider?: Provider; enabledProviders?: Provider[]; openIn?: 'KEYS' | 'VOICE' | 'LAST';
  glide?: boolean; haptics?: boolean; learn?: boolean; toggleRight?: boolean; kbSize?: 'COMPACT' | 'NORMAL' | 'TALL'; numberRow?: boolean;
  /** Luz segue o movimento do celular. */
  lightMotion?: boolean;
  /** Graus horários a partir do topo (315 = de cima à esquerda). */
  lightAngle?: number;
  [k: string]: unknown;
}
type Provider = 'chatgpt' | 'claude' | 'gemini' | 'local';

const THEMES = themesFile as { presets: NamedTheme[]; finishes: string[]; finishLabels: Record<string, string> };
const PRESETS = THEMES.presets;
/** Acabamentos e rótulos vêm de shared/themes.json (mesma fonte do Android). */
const FINISHES = THEMES.finishes.map((id) => ({ id, label: THEMES.finishLabels[id] ?? id }));
const finishLabel = (id: string) => THEMES.finishLabels[id] ?? id;
const PROVIDERS: { id: Provider; label: string }[] = [
  { id: 'chatgpt', label: 'GPT' }, { id: 'claude', label: 'Claude' }, { id: 'gemini', label: 'Gemini' }, { id: 'local', label: 'Local' },
];

// ---------- utilidades ----------

const $ = <T extends HTMLElement = HTMLElement>(sel: string, root: ParentNode = document) => root.querySelector<T>(sel)!;
const $$ = <T extends HTMLElement = HTMLElement>(sel: string, root: ParentNode = document) => [...root.querySelectorAll<T>(sel)];
const esc = (s: unknown) => String(s ?? '').replace(/[&<>"']/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;', "'": '&#39;' })[c]!);
const call = <T>(cmd: string, args?: Record<string, unknown>) => invoke<T>(cmd, args);
const errText = (e: unknown) => (typeof e === 'string' ? e : e instanceof Error ? e.message : JSON.stringify(e));

let toastTimer = 0;
const toast = (msg: string, kind: 'ok' | 'err' = 'ok') => {
  const t = $('#toast');
  t.textContent = msg;
  t.className = `show ${kind}`;
  clearTimeout(toastTimer);
  toastTimer = window.setTimeout(() => (t.className = ''), kind === 'err' ? 6000 : 3000);
};

const run = async (btn: HTMLButtonElement | null, fn: () => Promise<unknown>, ok?: string) => {
  if (btn) btn.disabled = true;
  try {
    await fn();
    if (ok) toast(ok);
  } catch (e) {
    toast(errText(e), 'err');
  } finally {
    if (btn) btn.disabled = false;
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

const icon = (ok: boolean, found = ok) => `<span class="status-ico ${ok ? 'ok' : found ? 'warn' : 'off'}" aria-hidden="true">${ok ? '✓' : found ? '!' : '–'}</span>`;

const toggle = (id: string, checked: boolean, label: string, sub = '') =>
  `<label class="switch-row"><span><b>${esc(label)}</b>${sub ? `<small>${sub}</small>` : ''}</span><input type="checkbox" id="${id}" ${checked ? 'checked' : ''}><i class="switch"></i></label>`;

// ---------- modal ----------

const modal = (html: string, opts: { onClose?: () => void; id?: string; cls?: string; sticky?: boolean } = {}) => {
  const root = $('#modal-root');
  const wrap = document.createElement('div');
  wrap.className = 'modal-wrap';
  if (opts.id) wrap.dataset.id = opts.id;
  wrap.innerHTML = `<div class="modal ${opts.cls ?? ''}" role="dialog" aria-modal="true">${html}</div>`;
  const close = () => { wrap.remove(); opts.onClose?.(); };
  if (!opts.sticky) wrap.addEventListener('click', (e) => { if (e.target === wrap) close(); });
  root.append(wrap);
  $<HTMLElement>('.modal button', wrap)?.focus();
  return { el: wrap, close };
};

const confirmDialog = (title: string, body: string, okLabel: string, danger = false) =>
  new Promise<boolean>((resolve) => {
    let done = false;
    const m = modal(
      `<h3>${esc(title)}</h3><div class="modal-body">${body}</div>
       <div class="row end"><button class="btn ghost" data-a="no">Cancelar</button><button class="btn ${danger ? 'danger' : 'primary'}" data-a="yes">${esc(okLabel)}</button></div>`,
      { onClose: () => { if (!done) resolve(false); } },
    );
    $$('button[data-a]', m.el).forEach((b) => b.addEventListener('click', () => { done = true; resolve(b.dataset.a === 'yes'); m.close(); }));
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
  profile: { version: 0, updatedAt: 0, profile: {} } as ProfileState,
  draft: null as Profile | null,
  dirty: new Set<string>(),
  logs: [] as string[],
  autostart: false,
};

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
};
systemDark.addEventListener('change', () => { applyAppTheme(); if (state.screen === 'teclado') renderPreview(); });

// ---------- navegação ----------

const screens: Record<string, () => void> = {};

const go = (screen: string) => {
  state.screen = screen;
  $$('#nav button').forEach((b) => b.classList.toggle('active', b.dataset.screen === screen));
  screens[screen]?.();
  $('#main').scrollTop = 0;
};

$$('#nav button').forEach((b) => b.addEventListener('click', () => go(b.dataset.screen!)));

const refreshOverview = async () => {
  try {
    state.overview = await call<Overview>('overview');
  } catch { /* mantém o anterior */ }
  const o = state.overview;
  const s = $('#side-status');
  const running = !!o?.relay.running;
  const healthy = !!o?.healthy;
  s.className = `side-status ${running ? (healthy ? 'on' : 'starting') : 'off'}`;
  s.innerHTML = `<span class="dot"></span><span>${running ? (healthy ? 'Relay no ar' : 'Relay iniciando…') : 'Relay parado'}</span>`;
};

// ---------- Início ----------

screens.inicio = () => {
  const o = state.overview;
  const c = state.checks;
  const running = !!o?.relay.running;
  const acct = (key: 'codex' | 'claude', title: string, sub: string) => {
    const ch = c?.[key];
    return `<div class="acct">
      ${icon(!!ch?.ok, !!ch?.found)}
      <div class="grow"><b>${title}</b><small>${esc(ch?.detail ?? 'verificando…')}${ch?.version ? ` · ${esc(ch.version)}` : ''}</small>
      ${ch && !ch.ok && ch.hint ? `<small class="hint">${esc(ch.hint)}</small>` : ''}<small class="muted">${sub}</small></div>
      ${ch && !ch.ok ? `<button class="btn primary sm" data-login="${key}">Entrar</button>` : ''}
    </div>`;
  };
  const simple = (ch: Check | undefined, title: string) => `<div class="acct">${icon(!!ch?.ok, !!ch?.found)}<div class="grow"><b>${title}</b><small>${esc(ch?.detail ?? 'verificando…')}</small>${ch?.hint && !ch.ok ? `<small class="hint">${esc(ch.hint)}</small>` : ''}</div></div>`;
  $('#main').innerHTML = `
    <header class="page-head"><h1>Início</h1><p>O relay transcreve o ditado do celular usando as contas de IA deste computador.</p></header>
    <section class="card hero ${running ? (o?.healthy ? 'on' : 'starting') : 'off'}">
      <div class="hero-main">
        <span class="big-dot"></span>
        <div>
          <h2>${running ? (o?.healthy ? 'Relay no ar' : 'Relay iniciando…') : 'Relay parado'}</h2>
          <p>${running ? `127.0.0.1:${o?.config.relayPort}${o?.config.lanEnabled ? ` · rede local :${o.config.lanPort}` : ''}` : esc(o?.relay.lastError ?? 'Inicie para o celular conseguir ditar.')}${o?.version ? ` · relay v${esc(o.version)}` : ''}</p>
        </div>
      </div>
      <div class="row">
        ${running
          ? `<button class="btn ghost" id="b-restart">Reiniciar</button><button class="btn ghost" id="b-stop">Parar</button>`
          : `<button class="btn primary" id="b-start">Iniciar relay</button>`}
      </div>
    </section>
    ${c && !c.node.ok ? `<section class="card warn-card"><b>Node.js necessário</b><p>${esc(c.node.detail)}</p><p class="hint">${esc(c.node.hint ?? '')}</p></section>` : ''}
    <div class="grid2">
      <section class="card">
        <div class="card-head"><h3>Contas de IA</h3><button class="btn ghost sm" id="b-recheck">Verificar de novo</button></div>
        ${acct('codex', 'ChatGPT (Codex)', 'Usa ~/.codex/auth.json; o relay só lê.')}
        ${acct('claude', 'Claude', 'Usa o login do Claude Code; o relay só lê.')}
        <div class="acct">${icon(o?.config.hasGeminiKey ?? false, false)}<div class="grow"><b>Gemini</b><small>${o?.config.hasGeminiKey ? 'Chave do AI Studio salva' : 'Opcional: chave gratuita do Google AI Studio'}</small></div><button class="btn ghost sm" id="b-gemini">${o?.config.hasGeminiKey ? 'Trocar' : 'Adicionar'}</button></div>
        ${simple(c?.localModel, 'Modelo local (Qwen3-ASR)')}
      </section>
      <section class="card">
        <h3>Este computador</h3>
        ${simple(c?.node, 'Node.js')}
        ${simple(c?.ffmpeg, 'ffmpeg')}
        ${toggle('t-autostart', state.autostart, 'Abrir ao iniciar o sistema', 'Fica na bandeja, sem janela.')}
        ${toggle('t-autorelay', o?.config.autoStartRelay ?? true, 'Iniciar o relay ao abrir o app')}
        <details class="adv"><summary>Avançado</summary>
          <label class="field"><span>Modelo local (.gguf)</span><input id="f-model" value="${esc(o?.config.localModelPath)}" placeholder="/caminho/Qwen3-ASR-1.7B-Q8_0.gguf"></label>
          <label class="field"><span>Node (vazio = detectar)</span><input id="f-node" value="${esc(o?.config.nodePath)}" placeholder="${esc(c?.node.path ?? '')}"></label>
          <label class="field"><span>Pasta do relay (vazio = a do app)</span><input id="f-relaydir" value="${esc(o?.config.relayDir)}" placeholder="${esc(o?.relayDir ?? '')}"></label>
          <div class="row"><button class="btn ghost sm" id="b-adv">Salvar</button><button class="btn ghost sm" id="b-rotate">Trocar token mestre</button></div>
          <p class="muted small">Configuração em ${esc(o?.configDir)} (arquivos 0600). O token mestre é só para uso manual (ex.: homelab); celulares pareados por QR têm token próprio.</p>
        </details>
      </section>
    </div>`;
  $('#b-start')?.addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, async () => { await call('relay_start'); await afterRelayChange(); }, 'Relay iniciado'));
  $('#b-stop')?.addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, async () => { await call('relay_stop'); await afterRelayChange(); }, 'Relay parado'));
  $('#b-restart')?.addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, async () => { await call('relay_restart'); await afterRelayChange(); }, 'Relay reiniciado'));
  $('#b-recheck').addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, loadChecks));
  $$('[data-login]').forEach((b) => b.addEventListener('click', () => run(b as HTMLButtonElement, () => call('open_login', { tool: b.dataset.login }), 'Terminal aberto: termine o login lá e clique em Verificar de novo')));
  $('#t-autostart').addEventListener('change', (e) => run(null, async () => { const v = (e.target as HTMLInputElement).checked; await call('autostart_set', { enabled: v }); state.autostart = v; }));
  $('#t-autorelay').addEventListener('change', (e) => run(null, () => save({ autoStartRelay: (e.target as HTMLInputElement).checked })));
  $('#b-adv').addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, async () => {
    await save({ localModelPath: $<HTMLInputElement>('#f-model').value, nodePath: $<HTMLInputElement>('#f-node').value, relayDir: $<HTMLInputElement>('#f-relaydir').value });
    await loadChecks();
  }, 'Salvo'));
  $('#b-rotate').addEventListener('click', async (e) => {
    if (await confirmDialog('Trocar o token mestre?', '<p>O relay reinicia. Celulares pareados por QR continuam funcionando; quem usa o token mestre (ex.: um APK antigo) precisa do novo.</p>', 'Trocar'))
      run(e.currentTarget as HTMLButtonElement, () => call('rotate_master_token'), 'Token mestre trocado');
  });
  $('#b-gemini').addEventListener('click', () => {
    const m = modal(`<h3>Chave do Gemini</h3><div class="modal-body"><p>Crie uma chave gratuita em <a href="#" data-url="https://aistudio.google.com/apikey">aistudio.google.com/apikey</a> e cole aqui. Ela fica só neste computador.</p>
      <input id="f-gem" type="password" autocomplete="off" placeholder="AIza…" class="wide"></div>
      <div class="row end">${o?.config.hasGeminiKey ? '<button class="btn ghost" data-a="del">Apagar</button>' : ''}<button class="btn ghost" data-a="x">Cancelar</button><button class="btn primary" data-a="ok">Salvar</button></div>`);
    $('[data-url]', m.el).addEventListener('click', (ev) => { ev.preventDefault(); void call('open_url', { url: 'https://aistudio.google.com/apikey' }); });
    $$('button[data-a]', m.el).forEach((b) => b.addEventListener('click', () => {
      const a = b.dataset.a;
      if (a === 'x') return m.close();
      const key = a === 'del' ? '' : $<HTMLInputElement>('#f-gem', m.el).value.trim();
      if (a === 'ok' && !key) return toast('Cole a chave', 'err');
      void run(b as HTMLButtonElement, async () => { await save({ geminiApiKey: key }); m.close(); }, a === 'del' ? 'Chave apagada' : 'Chave salva');
    }));
  });
};

const save = async (input: Record<string, unknown>) => {
  const r = await call<{ restarted: boolean; warnings: string[] }>('save_settings', { input });
  if (r.warnings.length) toast(r.warnings.join(' '), 'err');
  else if (r.restarted) toast('Salvo; relay reiniciado');
  await refreshOverview();
  return r;
};

const loadChecks = async () => {
  state.checks = await call<Checks>('checks');
  if (state.screen === 'inicio') screens.inicio!();
};

const afterRelayChange = async () => {
  state.pair = null;
  await refreshOverview();
  screens[state.screen]?.();
};

// ---------- Rede ----------

screens.rede = () => {
  const o = state.overview;
  const n = state.network;
  const cfg = o?.config;
  const ts = n?.tailscale;
  const tsReady = !!ts?.running && !!ts?.httpsEnabled;
  $('#main').innerHTML = `
    <header class="page-head"><h1>Rede</h1><p>Como o celular chega até este computador. Pode ligar mais de um: o celular tenta na ordem abaixo. Tudo é HTTPS.</p></header>
    <section class="card">
      <div class="grid2 tight">
        <label class="field"><span>Nome deste computador (aparece no celular)</span><input id="f-name" maxlength="64" value="${esc(cfg?.deviceName)}"></label>
        <label class="field"><span>Porta local do relay (127.0.0.1)</span><input id="f-port" type="number" min="1024" max="65535" value="${cfg?.relayPort ?? 3140}"></label>
      </div>
    </section>
    <section class="card mode ${cfg?.tailscaleEnabled ? 'enabled' : ''}">
      <div class="card-head"><h3>1 · Tailscale HTTPS <span class="tag">recomendado</span></h3>${toggle('t-ts', !!cfg?.tailscaleEnabled, '')}</div>
      <p>Funciona em qualquer rede (casa, 4G, trabalho), sem abrir portas. O celular precisa da Tailscale ligada na mesma conta.</p>
      <div class="kv">
        <span>Estado</span><b>${!ts ? 'verificando…' : !ts.installed ? 'não instalada' : !ts.loggedIn ? 'sem login' : !ts.running ? esc(ts.backendState || 'parada') : !ts.httpsEnabled ? 'conectada, HTTPS desligado' : 'pronta'}</b>
        <span>URL</span><b class="mono">${esc(n?.tailscaleUrl ?? '—')}</b>
      </div>
      <label class="field inline"><span>Porta HTTPS na tailnet</span><input id="f-tsport" type="number" min="1024" max="65535" value="${cfg?.tailscaleHttpsPort ?? 8460}"></label>
      ${ts && !tsReady ? `<p class="hint">${!ts.installed || !ts.running ? 'Configure a Tailscale na aba Tailscale.' : 'Ligue MagicDNS e "HTTPS Certificates" no painel da Tailscale (DNS) e volte aqui.'} <a href="#" data-go="tailscale">Abrir aba Tailscale</a></p>` : ''}
      ${n?.serveError && cfg?.tailscaleEnabled ? `<p class="err">${esc(n.serveError)}</p>` : ''}
      <p class="muted small">Ao ligar, o app roda <code>tailscale serve --bg --https=${cfg?.tailscaleHttpsPort ?? 8460} http://127.0.0.1:${cfg?.relayPort ?? 3140}</code>. Ao desligar, desfaz.</p>
    </section>
    <section class="card mode ${cfg?.lanEnabled ? 'enabled' : ''}">
      <div class="card-head"><h3>2 · Rede local (Wi-Fi de casa)</h3>${toggle('t-lan', !!cfg?.lanEnabled, '')}</div>
      <p>HTTPS direto no IP deste computador, com certificado próprio. O celular confere a impressão digital do certificado que vai no QR, então ninguém se passa por este computador.</p>
      <div class="kv">
        <span>IPs</span><b class="mono">${n?.lanIps.length ? n.lanIps.map(esc).join(', ') : cfg?.lanEnabled ? 'nenhum IP de rede local' : '—'}</b>
        <span>Impressão digital</span><b class="mono fp">${esc(n?.fingerprint ? n.fingerprint.match(/.{1,4}/g)!.join(' ') : '—')}</b>
      </div>
      <div class="row"><label class="field inline"><span>Porta HTTPS</span><input id="f-lanport" type="number" min="1024" max="65535" value="${cfg?.lanPort ?? 3141}"></label>
      ${cfg?.lanEnabled ? '<button class="btn ghost sm" id="b-cert">Gerar novo certificado</button>' : ''}</div>
      <p class="muted small">O sistema pode pedir para o Node aceitar conexões de entrada: aceite só em redes privadas. Só funciona com o celular no mesmo Wi-Fi.</p>
    </section>
    <section class="card mode ${cfg?.customUrls.length ? 'enabled' : ''}">
      <h3>3 · URL própria</h3>
      <p>Se você já expõe este computador por um proxy reverso seu (Caddy, Cloudflare Tunnel…) apontando para <code>http://127.0.0.1:${cfg?.relayPort ?? 3140}</code>. Uma por linha, só <code>https://</code>.</p>
      <textarea id="f-custom" rows="3" placeholder="https://dita.seudominio.com">${esc(cfg?.customUrls.join('\n'))}</textarea>
    </section>
    <div class="row end sticky-actions"><button class="btn primary" id="b-save-net">Salvar</button></div>`;
  $('[data-go]')?.addEventListener('click', (e) => { e.preventDefault(); go('tailscale'); });
  $('#b-cert')?.addEventListener('click', async (e) => {
    if (await confirmDialog('Gerar novo certificado?', '<p>A impressão digital muda e os celulares que usam a rede local precisam parear de novo.</p>', 'Gerar', true))
      run(e.currentTarget as HTMLButtonElement, async () => { await call('regenerate_cert'); await loadNetwork(); }, 'Certificado novo');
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
    });
    state.pair = null;
    await loadNetwork();
    if (!r.warnings.length) toast(r.restarted ? 'Salvo; relay reiniciado' : 'Salvo');
  }));
};

const loadNetwork = async () => {
  state.network = await call<NetworkView>('network');
  if (state.screen === 'rede' || state.screen === 'tailscale') screens[state.screen]!();
};

// ---------- Tailscale ----------

screens.tailscale = () => {
  const n = state.network;
  const ts = n?.tailscale;
  const plan = n?.install;
  const step = (ok: boolean, title: string, body: string, action = '') =>
    `<div class="step ${ok ? 'done' : ''}">${icon(ok, false)}<div class="grow"><b>${title}</b><small>${body}</small></div>${action}</div>`;
  $('#main').innerHTML = `
    <header class="page-head"><h1>Tailscale</h1><p>Uma rede privada entre os seus aparelhos. É o jeito mais simples e seguro de usar o Dita fora de casa.</p></header>
    <section class="card">
      ${!ts ? '<p>Verificando…</p>' : `
      ${step(ts.installed, 'Instalada', ts.installed ? esc(ts.cliPath ?? '') : 'A Tailscale não está neste computador.', ts.installed ? '' : '<button class="btn primary sm" id="b-install">Instalar Tailscale</button>')}
      ${step(ts.loggedIn, 'Conta conectada', ts.loggedIn ? `Tailnet ${esc(ts.tailnet ?? '')}` : 'Entre com a mesma conta do celular.', ts.installed && !ts.loggedIn ? '<button class="btn primary sm" id="b-tslogin">Entrar</button>' : '')}
      ${step(ts.running, 'Conectada', ts.running ? esc(ts.dnsName ?? '') : esc(ts.error ?? ts.backendState ?? ''), ts.installed && ts.loggedIn && !ts.running ? '<button class="btn ghost sm" id="b-tslogin">Conectar</button>' : '')}
      ${step(ts.httpsEnabled, 'Certificados HTTPS ligados', ts.httpsEnabled ? 'O <code>tailscale serve</code> pode publicar o relay com HTTPS.' : 'No painel da Tailscale, em DNS, ligue MagicDNS e "HTTPS Certificates".', ts.running && !ts.httpsEnabled ? '<button class="btn ghost sm" id="b-dns">Abrir painel DNS</button>' : '')}
      ${step(!!state.overview?.config.tailscaleEnabled && !!n?.tailscaleUrl && !n?.serveError, 'Ligada no Dita', state.overview?.config.tailscaleEnabled ? esc(n?.serveError ?? n?.tailscaleUrl ?? '') : 'Ligue "Tailscale HTTPS" na aba Rede.', state.overview?.config.tailscaleEnabled ? '' : '<button class="btn ghost sm" id="b-gonet">Ir para Rede</button>')}
      `}
    </section>
    ${plan?.manual && ts && !ts.installed ? `<section class="card"><h3>Instalar no Linux</h3><p>${esc(plan.note)}</p><div class="code-copy"><code>${esc(plan.manual)}</code><button class="btn ghost sm" id="b-copy-inst">Copiar</button></div></section>` : ''}
    <div class="row"><button class="btn ghost sm" id="b-ts-refresh">Verificar de novo</button></div>`;
  $('#b-ts-refresh').addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, loadNetwork));
  $('#b-gonet')?.addEventListener('click', () => go('rede'));
  $('#b-dns')?.addEventListener('click', () => void call('open_url', { url: 'https://login.tailscale.com/admin/dns' }));
  $('#b-copy-inst')?.addEventListener('click', () => void copy(plan!.manual!));
  $$('#b-tslogin').forEach((b) => b.addEventListener('click', () => run(b as HTMLButtonElement, () => call('open_login', { tool: 'tailscale' }), 'Siga o login no navegador ou no terminal')));
  $('#b-install')?.addEventListener('click', async (e) => {
    if (!plan) return;
    if (plan.manual) {
      toast('No Linux, copie o comando abaixo e rode no terminal.');
      return;
    }
    const what = plan.run ? `<p>Vou abrir o terminal com:</p><div class="code-copy"><code>${esc(plan.run)}</code></div>` : `<p>Vou abrir a página oficial: <code>${esc(plan.url)}</code></p>`;
    if (await confirmDialog('Instalar a Tailscale?', `${what}<p class="muted">${esc(plan.note)}</p>`, plan.run ? 'Abrir terminal e instalar' : 'Abrir página'))
      run(e.currentTarget as HTMLButtonElement, () => call('tailscale_install'), plan.run ? 'Instalação aberta no terminal' : 'Página aberta');
  });
};

// ---------- Parear ----------

let qrTimer = 0;

screens.parear = () => {
  const p = state.pair;
  const running = !!state.overview?.relay.running;
  const kindLabel = { tailscale: 'Tailscale', lan: 'Rede local', custom: 'URL própria' };
  $('#main').innerHTML = `
    <header class="page-head"><h1>Parear celular</h1><p>No Dita do celular: Configurações › Servidor › <b>Ler QR do computador</b>. Depois confirme aqui o código de 6 dígitos que aparecer nos dois.</p></header>
    ${p?.server ? `<section class="card note-card"><b>O celular vai usar o ${esc(p.server)}.</b> O QR e o token do celular saem de lá; este app só mostra o QR e a aprovação. <a href="#" data-go="aparelhos">Trocar em Aparelhos</a></section>` : ''}
    <div class="pair-grid">
      <section class="card qr-card">
        ${p ? `<div class="qr">${p.svg}</div>
          <div class="qr-meta"><span id="qr-left"></span><button class="btn ghost sm" id="b-newqr">Gerar novo QR</button></div>`
        : `<div class="qr empty"><p>${esc(state.pairError || (running ? 'Gerando…' : 'Inicie o relay para gerar o QR.'))}</p>${running ? '' : '<button class="btn primary" id="b-start2">Iniciar relay</button>'}</div>`}
      </section>
      <section class="card">
        <h3>O que vai no QR</h3>
        <p class="muted small">Um código de uso único que vale 10 minutos, o nome <b>${esc(p?.name ?? state.overview?.config.deviceName)}</b> e os endereços abaixo. O token do relay não vai no QR: o celular só recebe um token próprio depois que você aprova.</p>
        <ol class="urls">${(p?.urls ?? []).map((u) => `<li><span class="tag">${kindLabel[u.kind]}</span><code>${esc(u.url)}</code></li>`).join('') || '<li class="muted">Nenhum endereço: ligue um modo na aba Rede.</li>'}</ol>
        ${p?.fingerprint ? `<p class="small">Certificado da rede local: <code class="fp">${esc(p.fingerprint.match(/.{1,4}/g)!.join(' '))}</code></p>` : ''}
        ${p ? `<details class="adv"><summary>Texto do QR</summary><div class="code-copy"><code class="wrap">${esc(p.uri)}</code><button class="btn ghost sm" id="b-copy-uri">Copiar</button></div></details>` : ''}
      </section>
    </div>
    <section class="card">
      <div class="card-head"><h3>Aparelhos pareados</h3><button class="btn ghost sm" id="b-dev-refresh">Atualizar</button></div>
      <div id="devices">${devicesHtml()}</div>
    </section>`;
  $$('[data-go]').forEach((a) => a.addEventListener('click', (e) => { e.preventDefault(); go(a.dataset.go!); }));
  $('#b-start2')?.addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, async () => { await call('relay_start'); await afterRelayChange(); setTimeout(() => void loadPair(false), 1200); }));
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
  state.devices.length
    ? `<ul class="devices">${state.devices.map((d) => `<li><span class="dev-ico">📱</span><div class="grow"><b>${esc(d.name)}</b><small>Pareado em ${fmtDate(d.createdAt)}${d.lastSeenAt ? ` · visto ${fmtDate(d.lastSeenAt)}` : ''}</small></div><button class="btn ghost sm danger-text" data-revoke="${esc(d.id)}" data-name="${esc(d.name)}">Revogar</button></li>`).join('')}</ul>`
    : `<p class="muted">${state.overview?.relay.running ? 'Nenhum aparelho pareado ainda.' : 'Inicie o relay para ver os aparelhos.'}</p>`;

const bindDevices = () =>
  $$('[data-revoke]').forEach((b) => b.addEventListener('click', async () => {
    if (await confirmDialog(`Revogar "${b.dataset.name}"?`, '<p>Esse aparelho para de ditar na hora e precisa parear de novo.</p>', 'Revogar', true))
      run(b as HTMLButtonElement, async () => { await call('revoke_device', { id: b.dataset.revoke }); await loadDevices(); }, 'Aparelho revogado');
  }));

const loadDevices = async () => {
  try { state.devices = await call<Device[]>('devices'); } catch { state.devices = []; }
  const el = document.getElementById('devices');
  if (el) { el.innerHTML = devicesHtml(); bindDevices(); }
};

const loadPair = async (renew: boolean) => {
  try {
    state.pair = await call<PairView>('pairing_qr', { renew });
    state.pairError = '';
  } catch (e) {
    state.pair = null;
    state.pairError = errText(e);
  }
  if (state.screen === 'parear') screens.parear!();
};

// ---------- pedidos de pareamento (aprovação com código) ----------

const shownRequests = new Map<string, { close: () => void }>();

const showRequests = (list: PendingRequest[]) => {
  const ids = new Set(list.map((r) => r.requestId));
  for (const [id, m] of shownRequests) if (!ids.has(id)) { m.close(); shownRequests.delete(id); }
  for (const r of list) {
    if (shownRequests.has(r.requestId)) continue;
    const code = `${r.code.slice(0, 3)} ${r.code.slice(3)}`;
    const m = modal(`
      <div class="req">
        <span class="req-ico">📱</span>
        <h3>“${esc(r.device)}” quer conectar</h3>
        <p>Confira se o celular mostra o mesmo código:</p>
        <div class="code">${esc(code)}</div>
        <p class="muted small">Se você não pediu isso agora, recuse.</p>
        <div class="row center"><button class="btn ghost" data-a="deny">Recusar</button><button class="btn primary" data-a="ok">Aprovar</button></div>
      </div>`, { id: r.requestId, onClose: () => shownRequests.delete(r.requestId) });
    shownRequests.set(r.requestId, m);
    $$('button[data-a]', m.el).forEach((b) => b.addEventListener('click', () => run(b as HTMLButtonElement, async () => {
      const approve = b.dataset.a === 'ok';
      await call('pair_decide', { requestId: r.requestId, approve });
      m.close();
      if (approve) {
        toast(`${r.device} pareado`);
        state.pair = null;
        await loadDevices();
        if (state.screen === 'parear') void loadPair(false);
      } else toast('Pedido recusado');
    })));
  }
};

const pollRequests = async () => {
  if (!state.overview?.relay.running && !state.pair?.server) return showRequests([]);
  try { showRequests(await call<PendingRequest[]>('pair_requests')); } catch { /* relay reiniciando */ }
};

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

const ICONS: Record<string, string> = {
  laptop: '<path d="M5 6.5A1.5 1.5 0 0 1 6.5 5h11A1.5 1.5 0 0 1 19 6.5V15H5z"/><path d="M2.5 18h19"/>',
  server: '<rect x="4" y="4" width="16" height="7" rx="2"/><rect x="4" y="13" width="16" height="7" rx="2"/><path d="M8 7.5h.01M8 16.5h.01"/>',
  desktop: '<rect x="3" y="4" width="18" height="12" rx="2"/><path d="M9 20h6M12 16v4"/>',
  phone: '<rect x="7" y="2.5" width="10" height="19" rx="2.5"/><path d="M11 18.5h2"/>',
  other: '<circle cx="12" cy="12" r="8"/><path d="M12 8v4l2.5 2"/>',
};
const nodeIcon = (n: FleetNode) => {
  const k = n.kind === 'mobile' ? 'phone' : n.os === 'macos' ? 'laptop' : n.os === 'linux' ? 'server' : n.os === 'windows' ? 'desktop' : 'other';
  return `<span class="os-tile os-${esc(n.os || 'other')}"><svg viewBox="0 0 24 24" aria-hidden="true">${ICONS[k]}</svg></span>`;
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

const transportLabel = (n: FleetNode) =>
  n.effectiveTransport === 'tailscaleSsh' ? 'Tailscale SSH' : n.effectiveTransport === 'ssh' ? 'ssh comum' : '';

const installed = (n: FleetNode) => n.dita.state === 'installed' || n.dita.state === 'outdated';

const primaryAction = (n: FleetNode) => {
  if (n.isSelf) return '';
  switch (n.dita.state) {
    case 'notInstalled': return `<button class="btn primary sm" data-act="install">Instalar</button>`;
    case 'outdated': return `<button class="btn primary sm" data-act="update">Atualizar</button>`;
    case 'installed': return n.dita.running === false ? `<button class="btn ghost sm" data-act="restart">Reiniciar</button>` : '';
    case 'mobile': return `<button class="btn ghost sm" data-act="app">Baixar o app</button>`;
    default: return '';
  }
};

const layoutLabel = (l?: string) => (l === 'dita-server' ? 'Dita Server' : l === 'voice-relay' ? 'voice-relay (instalação antiga, adotada)' : l === 'none' ? 'nenhuma' : '—');

const nodeDetail = (n: FleetNode, v: FleetView) => {
  const i = n.inspect;
  const kv = (k: string, val: string) => (val ? `<span>${k}</span><b>${val}</b>` : '');
  const ts = `<div class="kv">
    ${kv('IPs da Tailscale', `<span class="mono">${n.ips.map(esc).join(' · ')}</span>`)}
    ${kv('Dono', esc(n.owner ?? ''))}
    ${kv('Tags', n.tags.map((t) => `<span class="tag">${esc(t)}</span>`).join(' '))}
    ${n.kind === 'computer' && !n.isSelf ? kv('Acesso', n.tailscaleSsh ? 'Tailscale SSH disponível' : 'Sem Tailscale SSH: usa o ssh com as suas chaves') : ''}
    ${!n.online ? kv('Visto por último', esc(n.lastSeen ? `${fmtDate(n.lastSeen)} (${timeAgo(n.lastSeen)})` : 'não informado')) : ''}
  </div>`;
  if (n.isSelf) {
    return `${ts}<p class="muted small">Este computador roda o relay pelo próprio app (abas Início e Rede).</p>
      <div class="row">${n.isServer ? '<span class="pill accent">É o servidor do celular</span>' : '<button class="btn ghost sm" data-act="local">Usar este computador como servidor do celular</button>'}
      <button class="btn ghost sm" data-go="inicio">Abrir Início</button></div>`;
  }
  if (n.kind === 'mobile') {
    return `${ts}<p class="muted small">${n.os === 'ios' ? 'O teclado Dita é para Android. Num iPhone dá para abrir o link e ver as opções.' : 'Celulares não rodam o Dita Server: instale o teclado e pareie pela aba Parear celular.'}</p>
      <div class="row"><button class="btn ghost sm" data-act="app">Mostrar QR do app Android</button><button class="btn ghost sm" data-go="parear">Parear celular</button></div>`;
  }
  if (n.kind !== 'computer') return ts;
  const dita = `<div class="kv">
    ${kv('Endereço', n.url ? `<span class="mono">${esc(n.url)}</span>` : n.otherService ? 'outro serviço responde na porta' : installed(n) ? 'não publicado na tailnet' : '')}
    ${kv('Instalação', i ? layoutLabel(i.layout) : '')}
    ${kv('Versão', n.dita.version ? `v${esc(n.dita.version)}${v.latest && n.dita.state === 'outdated' ? ` → v${esc(v.latest)} disponível` : ''}` : '')}
    ${kv('Serviço', i && i.layout !== 'none' ? esc(i.service === 'active' ? 'rodando' : i.service === 'missing' ? 'não registrado' : i.service) : '')}
    ${kv('Node.js', i ? (i.nodeOk ? `${esc(i.node)} <span class="muted">${esc(i.nodePath)}</span>` : i.node ? `${esc(i.node)} (antigo)` : 'não encontrado') : '')}
    ${kv('Sistema', i ? esc(`${i.os} ${i.arch}${i.powershell ? ` · PowerShell ${i.powershell}` : ''}`) : '')}
    ${kv('Linger', i && i.linger && !['n/a', 'unknown', ''].includes(i.linger) ? (i.linger === 'yes' ? 'ligado' : 'desligado (para quando a sessão fecha)') : '')}
    ${kv('Verificado', i?.checkedAt ? esc(fmtDate(new Date(i.checkedAt * 1000).toISOString())) : '')}
  </div>`;
  const btn = (act: string, label: string, cls = 'ghost') => `<button class="btn ${cls} sm" data-act="${act}">${label}</button>`;
  const on = n.online;
  const acts = [
    on ? btn('inspect', i ? 'Verificar de novo' : 'Verificar') : '',
    on && !installed(n) ? btn('install', 'Instalar', 'primary') : '',
    on && installed(n) ? btn('update', n.dita.state === 'outdated' ? `Atualizar para v${esc(v.latest ?? '')}` : 'Reinstalar código', n.dita.state === 'outdated' ? 'primary' : 'ghost') : '',
    on && installed(n) ? btn('restart', 'Reiniciar') : '',
    on && installed(n) ? btn('logs', 'Ver logs') : '',
    on && installed(n) && !n.url ? btn('serve', 'Publicar na tailnet') : '',
    on && installed(n) && n.os === 'linux' && i?.linger === 'no' ? btn('linger', 'Manter rodando sem login') : '',
    on && i && !i.nodeOk ? btn('installNode', 'Instalar Node.js') : '',
    on && installed(n) && n.url && !n.isServer ? btn('useAsServer', 'Usar como servidor do celular') : '',
    on && installed(n) ? btn('uninstall', 'Desinstalar', 'ghost danger-text') : '',
  ].filter(Boolean).join('');
  return `${ts}${dita}
    <div class="node-acts">${acts || '<span class="muted small">Offline: as ações voltam quando ele conectar.</span>'}</div>
    <details class="adv"><summary>Acesso por SSH</summary>
      <div class="grid3">
        <label class="field"><span>Usuário lá</span><input data-pref="user" value="${esc(n.user)}" placeholder="${esc(v.localUser || 'usuário')}" autocomplete="off" spellcheck="false"></label>
        <label class="field"><span>Como entrar</span><select data-pref="transport">
          <option value="auto" ${n.transport === 'auto' ? 'selected' : ''}>Automático (${n.tailscaleSsh ? 'Tailscale SSH' : 'ssh'})</option>
          <option value="tailscale" ${n.transport === 'tailscale' ? 'selected' : ''}>Tailscale SSH</option>
          <option value="ssh" ${n.transport === 'ssh' ? 'selected' : ''}>ssh com as minhas chaves</option></select></label>
        <label class="field"><span>Porta HTTPS na tailnet</span><input data-pref="httpsPort" type="number" min="1024" max="65535" value="${n.httpsPort}"></label>
      </div>
      <div class="row"><button class="btn ghost sm" data-act="prefs">Salvar</button><span class="muted small">O app nunca usa senha: com ssh comum, a sua chave precisa estar autorizada lá (ssh-copy-id).</span></div>
    </details>`;
};

const nodeRow = (n: FleetNode, v: FleetView) => {
  const open = fleetState.open.has(n.dnsName || n.id);
  const sub = [n.osLabel, n.ips[0], n.owner, transportLabel(n)].filter(Boolean).map((x) => esc(x)).join(' · ');
  const label = n.dita.state === 'offline' && n.lastSeen ? `Offline · ${timeAgo(n.lastSeen)}` : n.dita.label;
  return `<li class="node ${open ? 'open' : ''} ${n.online ? '' : 'is-off'}" data-key="${esc(n.dnsName || n.id)}">
    <div class="node-row">
      <button class="node-hit" data-toggle aria-expanded="${open}">
        ${nodeIcon(n)}
        <span class="node-id"><span class="node-name"><b>${esc(n.name)}</b>${n.isServer ? '<span class="tag star">★ servidor do celular</span>' : ''}</span><small>${sub}</small></span>
      </button>
      <span class="pill ${pillClass[n.dita.state]}">${n.dita.running === false && installed(n) ? `${esc(label)} · parado` : esc(label)}</span>
      <span class="node-quick">${primaryAction(n)}</span>
      <button class="chev" data-toggle aria-label="Detalhes">›</button>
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
    <header class="page-head"><h1>Aparelhos</h1><p>Todos os aparelhos da sua tailnet. Instale o Dita Server nos outros computadores por SSH e escolha qual deles atende o celular.</p></header>
    <section class="card fleet-sum">
      <div class="sum-items">
        <div><b>${nodes.length || '—'}</b><span>aparelhos</span></div>
        <div><b>${v ? online : '—'}</b><span>online</span></div>
        <div><b>${v ? withDita : '—'}</b><span>com Dita</span></div>
        <div class="grow"><b class="srv">${server ? esc(server.name) : '—'}</b><span>servidor do celular${v?.tailnet ? ` · tailnet ${esc(v.tailnet)}` : ''}</span></div>
      </div>
      <button class="btn ghost sm" id="b-fleet-refresh" ${fleetState.loading ? 'disabled' : ''}>${fleetState.loading ? 'Procurando…' : 'Atualizar'}</button>
    </section>
    ${fleetState.error ? `<section class="card warn-card"><b>Não deu para ler a tailnet</b><p>${esc(fleetState.error)}</p><a href="#" data-go="tailscale">Abrir aba Tailscale</a></section>` : ''}
    ${v ? `<ul class="fleet">${nodes.map((n) => nodeRow(n, v)).join('')}</ul>`
      : !fleetState.error ? `<ul class="fleet">${[0, 1, 2, 3].map(() => '<li class="node skel"><div class="node-row"><span class="os-tile"></span><span class="sk"></span></div></li>').join('')}</ul>` : ''}
    <section class="card">
      <details class="adv flush"><summary>Avançado</summary>
        <label class="field"><span>Página de download do app Android (aparece em QR para os celulares da tailnet)</span>
          <input id="f-apk" value="${esc(v?.androidUrl ?? '')}" placeholder="https://…/dita.apk" spellcheck="false"></label>
        <div class="row"><button class="btn ghost sm" id="b-apk">Salvar</button></div>
        <h3 class="mt">Como funciona e o que o app nunca faz</h3>
        <ul class="safety">
          <li>A lista vem do <code>tailscale status --json</code>; o app testa <code>https://&lt;aparelho&gt;:8460/healthz</code> sem token, com tempo curto.</li>
          <li>Instalar, atualizar e o resto rodam por <b>Tailscale SSH</b> quando o aparelho tem, ou pelo <b>ssh</b> com as suas chaves (sem senha). Antes de qualquer coisa aparece o plano com os comandos exatos.</li>
          <li>O Dita Server fica nas pastas dele (<code>~/.local/share/dita-server</code>, <code>%LOCALAPPDATA%\\dita-server</code>), escuta só em <code>127.0.0.1</code> e roda como serviço do usuário. O token é gerado lá e nunca passa por aqui.</li>
          <li>Nunca usa sudo nem instala pacotes sem mostrar o comando e pedir confirmação. Não mexe em outros serviços, contêineres ou arquivos; uma instalação antiga (<code>voice-relay</code>) é adotada e a configuração dela fica.</li>
          <li>O <code>tailscale serve</code> de outro aparelho só muda quando você marca "Publicar na tailnet".</li>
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
    await loadFleet();
  }, 'Salvo'));
  $$('.node').forEach((li) => {
    const key = li.dataset.key!;
    const n = fleetState.view?.nodes.find((x) => (x.dnsName || x.id) === key);
    if (!n) return;
    $$('[data-toggle]', li).forEach((b) => b.addEventListener('click', () => {
      if (fleetState.open.has(key)) fleetState.open.delete(key); else fleetState.open.add(key);
      screens.aparelhos!();
    }));
    $$('[data-act]', li).forEach((b) => b.addEventListener('click', (e) => { e.stopPropagation(); void nodeAction(n, b.dataset.act!, b as HTMLButtonElement, li); }));
  });
};

const nodeAction = async (n: FleetNode, act: string, btn: HTMLButtonElement, li: HTMLElement) => {
  if (act === 'app') return showAndroidQr();
  if (act === 'local') return run(btn, async () => { await call('fleet_use_local'); state.pair = null; await loadFleet(); }, 'O celular volta a usar este computador');
  if (act === 'prefs') {
    const val = (k: string) => $<HTMLInputElement>(`[data-pref="${k}"]`, li).value;
    return run(btn, async () => {
      await call('fleet_prefs', { input: { dns: n.dnsName, user: val('user'), transport: val('transport'), httpsPort: Number(val('httpsPort')) || 0 } });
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
      <div class="qr small-qr">${svg}</div><div class="code-copy"><code>${esc(url)}</code><button class="btn ghost sm" data-a="copy">Copiar</button></div>
      <div class="row center"><button class="btn primary" data-a="x">Fechar</button></div></div>`);
    $('[data-a="copy"]', m.el).addEventListener('click', () => void copy(url));
    $('[data-a="x"]', m.el).addEventListener('click', () => m.close());
  } catch (e) { toast(errText(e), 'err'); }
};

const planBody = (p: Plan, n: FleetNode) => {
  const a = p.action;
  const opts = a.kind === 'install' ? `<div class="plan-opts">
      ${toggle('o-serve', a.serve, 'Publicar na tailnet', `Roda <code>tailscale serve --bg --https=${n.httpsPort}</code> lá. Muda o tailscale serve desse computador.`)}
      ${n.os === 'linux' ? toggle('o-linger', a.linger, 'Manter rodando sem login', 'loginctl enable-linger, sem sudo; se precisar de sudo, o app mostra o comando.') : ''}
    </div>` : '';
  return `<div class="plan-head">${nodeIcon(n)}<div class="grow"><h3>${esc(p.title)}</h3><p class="muted">${esc(p.intro)}</p></div></div>
    <div class="plan-via"><span class="pill soft">via ${esc(p.transport)}</span><span class="mono small">${esc(p.host)}</span></div>
    ${opts}
    <ol class="plan-steps">${p.steps.map((s, i) => `<li data-i="${i}"><div class="ps-head"><span class="ps-n">${i + 1}</span><b>${esc(s.label)}</b><span class="ps-st"></span></div>
      <pre class="cmd">${esc(s.command)}</pre>${s.detail ? `<details class="ps-detail"><summary>PowerShell que vai no -EncodedCommand</summary><pre class="cmd">${esc(s.detail)}</pre></details>` : ''}</li>`).join('')}</ol>
    ${p.notes.length ? `<ul class="plan-notes">${p.notes.map((x) => `<li>${esc(x)}</li>`).join('')}</ul>` : ''}
    <div class="plan-log" hidden><div class="log-head"><b>Progresso</b><span class="muted small">segredos aparecem como ••••</span></div><pre></pre></div>
    <div class="plan-result" hidden></div>
    <div class="row end plan-btns"><button class="btn ghost" data-a="cancel">Cancelar</button><button class="btn ${p.danger ? 'danger' : 'primary'}" data-a="run">${esc(p.okLabel)}</button></div>`;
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
  const m = modal('', { cls: 'wide', sticky: true, onClose: () => { if (finished) void loadFleet(); } });
  const box = $('.modal', m.el);
  const render = () => {
    box.innerHTML = planBody(plan, n);
    $('[data-a="cancel"]', box).addEventListener('click', () => { if (!running) m.close(); });
    $('[data-a="run"]', box).addEventListener('click', () => void start());
    $$('pre.cmd', box).forEach((pre) => { pre.title = 'Clique para ver o comando inteiro'; pre.addEventListener('click', () => pre.classList.add('full')); });
    for (const id of ['o-serve', 'o-linger']) {
      document.getElementById(id)?.addEventListener('change', async () => {
        const next: FleetAction = { kind: 'install', serve: !!$<HTMLInputElement>('#o-serve', box).checked, linger: !!document.querySelector<HTMLInputElement>('#o-linger')?.checked };
        try { plan = await call<Plan>('fleet_plan', { dns: n.dnsName, action: next }); render(); } catch (e) { toast(errText(e), 'err'); }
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
    runBtn.textContent = 'Rodando…';
    cancel.disabled = true;
    const logBox = $('.plan-log', box);
    logBox.hidden = false;
    const pre = $('pre', logBox);
    const li = (i: number) => box.querySelector<HTMLElement>(`.plan-steps li[data-i="${i}"]`);
    const ch = new Channel<RunEvent>();
    ch.onmessage = (e) => {
      if (e.type === 'step') { li(e.index)?.classList.add('now'); li(e.index)?.scrollIntoView({ block: 'nearest' }); }
      if (e.type === 'stepDone') { const el = li(e.index); el?.classList.remove('now'); el?.classList.add(e.ok ? 'ok' : 'fail'); }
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
      ${out.manual ? `<div class="code-copy"><code>${esc(out.manual)}</code><button class="btn ghost sm" data-a="copy">Copiar</button></div>` : ''}</div>`;
    $('[data-a="copy"]', res)?.addEventListener('click', () => void copy(out.manual!));
    res.scrollIntoView({ block: 'nearest', behavior: 'smooth' });
    cancel.hidden = true;
    runBtn.disabled = false;
    runBtn.className = 'btn primary';
    runBtn.textContent = 'Fechar';
    runBtn.replaceWith(runBtn.cloneNode(true));
    $('[data-a="run"]', box).addEventListener('click', () => m.close());
    if (nodeMissing) {
      const b = document.createElement('button');
      b.className = 'btn ghost';
      b.textContent = 'Instalar Node.js…';
      b.addEventListener('click', () => { m.close(); void openPlan(n, { kind: 'installNode' }); });
      $('.plan-btns', box).prepend(b);
    }
  };
  render();
};

const loadFleet = async () => {
  fleetState.loading = true;
  if (state.screen === 'aparelhos') screens.aparelhos!();
  try {
    fleetState.view = await call<FleetView>('fleet_list');
    fleetState.error = '';
  } catch (e) {
    fleetState.error = errText(e);
  } finally {
    fleetState.loading = false;
  }
  if (state.screen === 'aparelhos') screens.aparelhos!();
};

// ---------- Teclado (perfil sincronizado) ----------

const draft = (): Profile => (state.draft ??= structuredClone(state.profile.profile));
const setDraft = (k: keyof Profile, v: unknown) => {
  draft()[k] = v;
  state.dirty.add(k as string);
  updateSaveBar();
};
const setTheme = (patch: Partial<Theme>) => {
  const t = { ...currentTheme(), ...patch };
  if (!('presetId' in patch)) t.presetId = null;
  setDraft('theme', t);
  applyAppTheme();
  renderThemeEditor();
  renderPreview();
};

const sameTheme = (a: Theme, b: Theme) => a.mode === b.mode && a.accent.toUpperCase() === b.accent.toUpperCase() && a.base.toUpperCase() === b.base.toUpperCase() && (a.key ?? null) === (b.key ?? null) && a.finish === b.finish;

screens.teclado = () => {
  const p = draft();
  const sel = (id: string, v: string | undefined, opts: [string, string][]) => `<select id="${id}">${opts.map(([k, l]) => `<option value="${k}" ${v === k ? 'selected' : ''}>${esc(l)}</option>`).join('')}</select>`;
  const enabled = p.enabledProviders ?? ['chatgpt', 'claude', 'local'];
  $('#main').innerHTML = `
    <header class="page-head"><h1>Teclado</h1><p>Tema e preferências do Dita no celular. Fica sincronizado: o que você muda aqui aparece lá, e vice-versa.</p></header>
    <div class="kb-layout">
      <div class="kb-left">
        <section class="card"><h3>Temas prontos</h3><div class="presets" id="presets"></div>
          <h3 class="mt">Meus temas</h3><div class="presets" id="customs"></div></section>
        <section class="card" id="theme-editor"></section>
      </div>
      <div class="kb-right">
        <section class="card preview-card"><div id="preview"></div><p class="muted small center" id="preview-caption"></p></section>
        <section class="card">
          <h3>Ditado</h3>
          <div class="grid2 tight">
            <label class="field"><span>Idioma</span>${sel('p-lang', p.language ?? 'pt-BR', [['pt-BR', 'Português (Brasil)'], ['pt-PT', 'Português (Portugal)'], ['en-US', 'Inglês (EUA)'], ['es-ES', 'Espanhol'], ['fr-FR', 'Francês'], ['de-DE', 'Alemão'], ['it-IT', 'Italiano']])}</label>
            <label class="field"><span>Motor padrão</span>${sel('p-prov', p.defaultProvider ?? 'chatgpt', PROVIDERS.map((x) => [x.id, x.label]))}</label>
          </div>
          <div class="field"><span>Motores que aparecem no teclado</span><div class="chips">${PROVIDERS.map((x) => `<label class="chip"><input type="checkbox" data-prov="${x.id}" ${enabled.includes(x.id) ? 'checked' : ''}><span>${x.label}</span></label>`).join('')}</div></div>
          ${toggle('p-post', p.postprocess ?? false, 'Revisão com IA', 'Uma passada rápida corrige termos trocados (1 a 2 s a mais).')}
          <label class="field"><span>Dicionário (um termo por linha, ou <code>errado =&gt; certo</code>)</span><textarea id="p-dict" rows="5" placeholder="deploy&#10;login =&gt; plugin">${esc(p.dictionary ?? '')}</textarea></label>
        </section>
        <section class="card">
          <h3>Escrita</h3>
          <div class="grid2 tight">
            <label class="field"><span>Abrir em</span>${sel('p-open', p.openIn ?? 'KEYS', [['KEYS', 'Teclas'], ['VOICE', 'Ditado'], ['LAST', 'O último usado']])}</label>
            <div class="field"><span>Altura</span><div class="seg" id="p-size">${(['COMPACT', 'NORMAL', 'TALL'] as const).map((s) => `<button data-v="${s}" class="${(p.kbSize ?? 'NORMAL') === s ? 'on' : ''}">${{ COMPACT: 'Compacta', NORMAL: 'Normal', TALL: 'Alta' }[s]}</button>`).join('')}</div></div>
          </div>
          ${toggle('p-num', p.numberRow ?? true, 'Linha de números')}
          ${toggle('p-glide', p.glide ?? true, 'Deslizar para digitar')}
          ${toggle('p-hap', p.haptics ?? true, 'Vibração ao tocar')}
          ${toggle('p-learn', p.learn ?? true, 'Aprender palavras novas', 'Fica só no celular.')}
          ${toggle('p-right', p.toggleRight ?? true, 'Microfone à direita', 'Desligue para canhotos.')}
        </section>
      </div>
    </div>
    <div class="savebar" id="savebar"><span id="save-msg"></span><button class="btn ghost" id="b-discard">Descartar</button><button class="btn primary" id="b-save-prof">Salvar no celular</button></div>`;
  renderPresets();
  renderThemeEditor();
  renderPreview();
  updateSaveBar();
  $('#p-lang').addEventListener('change', (e) => setDraft('language', (e.target as HTMLSelectElement).value));
  $('#p-prov').addEventListener('change', (e) => setDraft('defaultProvider', (e.target as HTMLSelectElement).value));
  $('#p-open').addEventListener('change', (e) => setDraft('openIn', (e.target as HTMLSelectElement).value));
  $('#p-dict').addEventListener('input', (e) => setDraft('dictionary', (e.target as HTMLTextAreaElement).value));
  $$<HTMLInputElement>('[data-prov]').forEach((c) => c.addEventListener('change', () => {
    const list = $$<HTMLInputElement>('[data-prov]').filter((x) => x.checked).map((x) => x.dataset.prov as Provider);
    if (!list.length) { c.checked = true; return toast('Deixe pelo menos um motor', 'err'); }
    setDraft('enabledProviders', list);
    if (!list.includes((draft().defaultProvider ?? 'chatgpt') as Provider)) { setDraft('defaultProvider', list[0]); $<HTMLSelectElement>('#p-prov').value = list[0]!; }
  }));
  for (const [id, k] of [['p-post', 'postprocess'], ['p-num', 'numberRow'], ['p-glide', 'glide'], ['p-hap', 'haptics'], ['p-learn', 'learn'], ['p-right', 'toggleRight']] as const) {
    $(`#${id}`).addEventListener('change', (e) => { setDraft(k, (e.target as HTMLInputElement).checked); renderPreview(); });
  }
  $$('#p-size button').forEach((b) => b.addEventListener('click', () => {
    $$('#p-size button').forEach((x) => x.classList.toggle('on', x === b));
    setDraft('kbSize', b.dataset.v);
    renderPreview();
  }));
  $('#b-discard').addEventListener('click', () => { state.draft = null; state.dirty.clear(); applyAppTheme(); screens.teclado!(); });
  $('#b-save-prof').addEventListener('click', (e) => run(e.currentTarget as HTMLButtonElement, saveProfile));
};

const themeSwatch = (t: NamedTheme, custom: boolean) => {
  const d = derive(t, resolveDark(t.mode, systemDark.matches));
  const active = sameTheme(t, currentTheme());
  return `<button class="preset ${active ? 'on' : ''}" data-theme="${esc(t.id)}" data-custom="${custom ? 1 : 0}" title="${esc(t.mood ?? t.name)}">
    <span class="sw" style="background:${d.board}"><i style="background:${d.key}"></i><i style="background:${d.key}"></i><i style="background:${d.accent}"></i></span>
    <span class="pname">${esc(t.name)}</span>${custom ? `<span class="del" data-del="${esc(t.id)}" title="Apagar">×</span>` : ''}</button>`;
};

const renderPresets = () => {
  const customs = draft().customThemes ?? [];
  $('#presets').innerHTML = PRESETS.map((t) => themeSwatch(t, false)).join('');
  $('#customs').innerHTML = customs.map((t) => themeSwatch(t, true)).join('') + '<button class="preset add" id="b-addtheme"><span class="sw plus">+</span><span class="pname">Salvar o atual</span></button>';
  $$('[data-theme]').forEach((b) => b.addEventListener('click', (e) => {
    const del = (e.target as HTMLElement).dataset.del;
    if (del) {
      setDraft('customThemes', (draft().customThemes ?? []).filter((x) => x.id !== del));
      return renderPresets();
    }
    const list = b.dataset.custom === '1' ? customs : PRESETS;
    const t = list.find((x) => x.id === b.dataset.theme);
    if (!t) return;
    setTheme({ mode: t.mode, accent: t.accent, base: t.base, key: t.key ?? null, finish: t.finish, presetId: t.id });
    renderPresets();
  }));
  $('#b-addtheme').addEventListener('click', () => {
    const m = modal(`<h3>Salvar tema</h3><div class="modal-body"><label class="field"><span>Nome</span><input id="f-tname" maxlength="40" class="wide" placeholder="Meu tema"></label></div>
      <div class="row end"><button class="btn ghost" data-a="x">Cancelar</button><button class="btn primary" data-a="ok">Salvar</button></div>`);
    $('#f-tname', m.el).focus();
    $$('button[data-a]', m.el).forEach((b) => b.addEventListener('click', () => {
      if (b.dataset.a === 'ok') {
        const name = $<HTMLInputElement>('#f-tname', m.el).value.trim() || 'Meu tema';
        const t = currentTheme();
        const id = `custom-${Date.now().toString(36)}`;
        const nt: NamedTheme = { id, name, mode: t.mode, accent: t.accent, base: t.base, finish: t.finish, ...(isColor(t.key) ? { key: t.key } : {}) };
        setDraft('customThemes', [...(draft().customThemes ?? []), nt]);
        setTheme({ presetId: id });
        renderPresets();
      }
      m.close();
    }));
  });
};

const renderThemeEditor = () => {
  const el = document.getElementById('theme-editor');
  if (!el) return;
  const t = currentTheme();
  const sw = (name: string, colors: (string | null)[], cur: string | null | undefined) =>
    colors.map((c) => `<button class="color ${(cur ?? null)?.toUpperCase?.() === c?.toUpperCase() || (c === null && !isColor(cur)) ? 'on' : ''} ${c === null ? 'auto' : ''}" data-${name}="${c ?? ''}" style="${c ? `background:${c}` : ''}" title="${c ?? 'Automática'}">${c === null ? 'A' : ''}</button>`).join('') +
    `<label class="color custom" title="Outra cor"><input type="color" data-pick="${name}" value="${isColor(cur) ? cur : '#888888'}"><span>+</span></label>`;
  el.innerHTML = `
    <h3>Personalizar</h3>
    <div class="field"><span>Modo</span><div class="seg" id="th-mode">${(['SYSTEM', 'LIGHT', 'DARK'] as Mode[]).map((m) => `<button data-v="${m}" class="${t.mode === m ? 'on' : ''}">${{ SYSTEM: 'Sistema', LIGHT: 'Claro', DARK: 'Escuro' }[m]}</button>`).join('')}</div></div>
    <div class="field"><span>Cor principal</span><div class="colors">${sw('accent', ACCENTS, t.accent)}</div></div>
    <div class="field"><span>Cor alternativa (fundo)</span><div class="colors">${sw('base', BASES, t.base)}</div></div>
    <div class="field"><span>Cor das teclas</span><div class="colors">${sw('key', KEYS, t.key)}</div></div>
    <div class="field"><span>Acabamento</span><div class="chips">${FINISHES.map((f) => `<button class="chip-btn ${t.finish === f.id ? 'on' : ''}" data-finish="${esc(f.id)}">${esc(f.label)}</button>`).join('')}</div></div>
    ${isGlossy(t.finish) ? lightingHtml() : ''}`;
  $$('#th-mode button', el).forEach((b) => b.addEventListener('click', () => setTheme({ mode: b.dataset.v as Mode })));
  $$('[data-accent]', el).forEach((b) => b.addEventListener('click', () => setTheme({ accent: b.dataset.accent! })));
  $$('[data-base]', el).forEach((b) => b.addEventListener('click', () => setTheme({ base: b.dataset.base! })));
  $$('[data-key]', el).forEach((b) => b.addEventListener('click', () => setTheme({ key: b.dataset.key || null })));
  $$('[data-finish]', el).forEach((b) => b.addEventListener('click', () => setTheme({ finish: b.dataset.finish as Finish })));
  $$<HTMLInputElement>('[data-pick]', el).forEach((i) => i.addEventListener('change', () => setTheme({ [i.dataset.pick!]: i.value.toUpperCase() } as Partial<Theme>)));
  bindLighting(el);
  if (document.getElementById('presets')) {
    $$('.preset[data-theme]').forEach((b) => {
      const list = b.dataset.custom === '1' ? draft().customThemes ?? [] : PRESETS;
      const x = list.find((y) => y.id === b.dataset.theme);
      b.classList.toggle('on', !!x && sameTheme(x, t));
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
    <div><div class="seg" id="th-light"><button data-v="fixed" class="${motion ? '' : 'on'}">Fixa</button><button data-v="motion" class="${motion ? 'on' : ''}">Segue o movimento</button></div></div>
    <div class="light-row">
      <div class="dial" title="Direção da luz"><i style="left:${v.px}%;top:${v.py}%"></i></div>
      <input type="range" id="th-angle" min="0" max="359" step="1" value="${angle}" aria-label="Ângulo da luz">
      <b class="angle-val" id="th-angle-v">${angle}°</b>
    </div>
    <small class="muted">${motion ? 'No celular a luz acompanha a inclinação; o ângulo é o ponto de partida.' : 'De onde vem a luz (315° = de cima à esquerda).'}</small></div>`;
};

const bindLighting = (el: HTMLElement) => {
  const range = el.querySelector<HTMLInputElement>('#th-angle');
  if (!range) return;
  range.addEventListener('input', () => {
    const a = Number(range.value);
    setDraft('lightAngle', a);
    $('#th-angle-v', el).textContent = `${a}°`;
    const v = lightVector(a);
    const dot = el.querySelector<HTMLElement>('.dial i')!;
    dot.style.left = `${v.px}%`;
    dot.style.top = `${v.py}%`;
    setLight(a);
  });
  $$('#th-light button', el).forEach((b) => b.addEventListener('click', () => {
    setDraft('lightMotion', b.dataset.v === 'motion');
    renderThemeEditor();
    renderPreview();
  }));
};

/** Aplica o ângulo da luz na prévia (variáveis CSS usadas pelos gradientes dos acabamentos). */
const setLight = (angle: number) => {
  const kb = document.querySelector<HTMLElement>('#preview .kb');
  if (!kb) return;
  const v = lightVector(angle);
  kb.style.setProperty('--la', `${angle}deg`);
  kb.style.setProperty('--lpx', `${v.px}%`);
  kb.style.setProperty('--lpy', `${v.py}%`);
};

// "Segue o movimento": a prévia balança a luz ±30° em volta do ângulo escolhido, como o celular inclinando.
let motionRaf = 0;
const animateLight = () => {
  cancelAnimationFrame(motionRaf);
  const tick = (now: number) => {
    const p = state.draft ?? state.profile.profile;
    const kb = document.querySelector('#preview .kb');
    if (!kb || !p.lightMotion || !isGlossy(currentTheme().finish) || state.screen !== 'teclado') return;
    setLight(Math.round((p.lightAngle ?? 315) + 30 * Math.sin(now / 900)));
    motionRaf = requestAnimationFrame(tick);
  };
  motionRaf = requestAnimationFrame(tick);
};

const ROWS = [['q', 'w', 'e', 'r', 't', 'y', 'u', 'i', 'o', 'p'], ['a', 's', 'd', 'f', 'g', 'h', 'j', 'k', 'l'], ['⇧', 'z', 'x', 'c', 'v', 'b', 'n', 'm', '⌫']];

const renderPreview = () => {
  const el = document.getElementById('preview');
  if (!el) return;
  const p = draft();
  const t = currentTheme();
  const dark = resolveDark(t.mode, systemDark.matches);
  const c = derive(t, dark);
  const keyH = { COMPACT: 36, NORMAL: 42, TALL: 48 }[p.kbSize ?? 'NORMAL'];
  const right = p.toggleRight ?? true;
  const k = (label: string, cls = '') => `<span class="k ${cls}">${label}</span>`;
  const special = new Set(['⇧', '⌫']);
  const rows = [...((p.numberRow ?? true) ? [['1', '2', '3', '4', '5', '6', '7', '8', '9', '0']] : []), ...ROWS];
  el.innerHTML = `
    <div class="kb finish-${t.finish.toLowerCase().replaceAll('_', '-')} ${dark ? 'dark' : 'light'}" style="--kb-board:${c.board};--kb-key:${c.key};--kb-special:${c.special};--kb-text:${c.keyText};--kb-stext:${c.specialText};--kb-accent:${c.accent};--kb-atext:${c.accentText};--kb-h:${keyH}px">
      <div class="kb-bar">${right ? '<span class="bar-ico">⚙</span>' : '<span class="bar-ico mic">🎙</span>'}<span class="sugg">dita</span><span class="sugg on">ditado</span><span class="sugg">ditar</span>${right ? '<span class="bar-ico mic">🎙</span>' : '<span class="bar-ico">⚙</span>'}</div>
      ${rows.map((r, i) => `<div class="kb-row ${rows.length - i === 2 ? 'indent' : ''}">${r.map((x) => k(x, special.has(x) ? 'sp wide' : '')).join('')}</div>`).join('')}
      <div class="kb-row">${k('?123', 'sp wide')}${k('🙂', 'sp')}${k(',', 'sp')}${k('Dita', 'space')}${k('.', 'sp')}${k('↵', 'enter wide')}</div>
    </div>`;
  const preset = [...PRESETS, ...(p.customThemes ?? [])].find((x) => x.id === t.presetId);
  $('#preview-caption').textContent = `${preset ? preset.name : 'Personalizado'} · ${finishLabel(t.finish)} · ${dark ? 'escuro' : 'claro'}${t.mode === 'SYSTEM' ? ' (sistema)' : ''}${isGlossy(t.finish) ? ` · luz ${p.lightMotion ? 'em movimento' : `${p.lightAngle ?? 315}°`}` : ''}`;
  setLight(p.lightAngle ?? 315);
  if (p.lightMotion && isGlossy(t.finish)) animateLight();
};

const updateSaveBar = () => {
  const bar = document.getElementById('savebar');
  if (!bar) return;
  const dirty = state.dirty.size > 0;
  bar.classList.toggle('show', dirty || !state.overview?.relay.running);
  $('#save-msg').textContent = !state.overview?.relay.running
    ? 'O relay está parado: dá para ver o perfil salvo, mas salvar precisa dele no ar.'
    : dirty ? 'Alterações não salvas' : '';
  $<HTMLButtonElement>('#b-save-prof').disabled = !dirty || !state.overview?.relay.running;
  $<HTMLButtonElement>('#b-discard').disabled = !dirty;
};

const saveProfile = async () => {
  const local = draft();
  let base = state.profile.version;
  let body: Profile = local;
  for (let attempt = 0; attempt < 3; attempt++) {
    const r = await call<{ saved: boolean; state: ProfileState }>('profile_put', { baseVersion: base, profile: body });
    if (r.saved) {
      state.profile = r.state;
      state.draft = null;
      state.dirty.clear();
      applyAppTheme();
      if (state.screen === 'teclado') screens.teclado!();
      toast('Salvo. O celular recebe na próxima sincronização.');
      return;
    }
    // conflito: o celular mudou algo; mantém as mudanças daqui por cima do que veio de lá
    const remote = r.state;
    body = { ...remote.profile };
    for (const k of state.dirty) body[k] = local[k];
    base = remote.version;
    state.profile = { version: remote.version, updatedAt: remote.updatedAt, profile: remote.profile };
  }
  throw new Error('O perfil mudou várias vezes seguidas; tente de novo.');
};

const loadProfile = async () => {
  try {
    const p = await call<ProfileState>('profile_get');
    const changed = p.version !== state.profile.version;
    state.profile = { version: p.version ?? 0, updatedAt: p.updatedAt ?? 0, profile: p.profile ?? {} };
    if (changed && state.dirty.size === 0) {
      state.draft = null;
      applyAppTheme();
      if (state.screen === 'teclado') screens.teclado!();
    }
  } catch { /* relay parado */ }
};

// ---------- Logs ----------

let logFollow = true;

screens.logs = () => {
  $('#main').innerHTML = `
    <header class="page-head"><h1>Logs</h1><p>Saída do relay. Tokens e chaves aparecem mascarados (••••). O relay nunca registra o texto ditado.</p></header>
    <section class="card logs-card">
      <div class="card-head"><label class="small"><input type="checkbox" id="l-follow" ${logFollow ? 'checked' : ''}> Acompanhar</label><div class="row"><button class="btn ghost sm" id="b-copylogs">Copiar</button></div></div>
      <pre id="logbox"></pre>
    </section>`;
  const box = $('#logbox');
  box.textContent = state.logs.join('\n');
  box.scrollTop = box.scrollHeight;
  $('#l-follow').addEventListener('change', (e) => (logFollow = (e.target as HTMLInputElement).checked));
  $('#b-copylogs').addEventListener('click', () => void copy(state.logs.join('\n')));
};

const appendLog = (line: string) => {
  state.logs.push(line);
  if (state.logs.length > 2000) state.logs.splice(0, state.logs.length - 2000);
  const box = document.getElementById('logbox');
  if (box) {
    box.textContent += (box.textContent ? '\n' : '') + line;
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
  void loadChecks();
  void loadNetwork();
  void loadProfile();
  await listen<string>('relay-log', (e) => appendLog(e.payload));
  await listen<PendingRequest[]>('pair-requests', (e) => showRequests(e.payload));
  await listen<boolean>('relay-state', async () => {
    await refreshOverview();
    if (['inicio', 'parear'].includes(state.screen)) screens[state.screen]!();
    if (state.screen === 'teclado') updateSaveBar();
    if (state.overview?.relay.running) { void loadProfile(); void loadDevices(); }
  });
  setInterval(async () => {
    const was = `${state.overview?.relay.running}-${state.overview?.healthy}`;
    await refreshOverview();
    const now = `${state.overview?.relay.running}-${state.overview?.healthy}`;
    if (was !== now && state.screen === 'inicio') screens.inicio!();
    if (was !== now && state.screen === 'parear' && state.overview?.healthy && !state.pair) void loadPair(false);
  }, 2500);
  setInterval(pollRequests, 1500);
  setInterval(loadProfile, 4000);
  setInterval(() => { if (state.screen === 'rede' || state.screen === 'tailscale') void loadNetwork(); }, 10000);
  setInterval(() => { if (state.screen === 'aparelhos' && !fleetState.loading && !document.querySelector('.modal-wrap')) void loadFleet(); }, 30000);
};

const origFleet = screens.aparelhos;
screens.aparelhos = () => {
  origFleet!();
  if (!fleetState.view && !fleetState.loading && !fleetState.error) void loadFleet();
};
const origGo = screens.parear;
screens.parear = () => {
  origGo!();
  if (!state.pair && !state.pairError) void loadPair(false);
  if (!state.devices.length) void loadDevices();
};

void boot();
