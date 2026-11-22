// Modo demonstração: simula o backend Tauri no navegador, só para mostrar as telas sem o app nativo.
// Injetado pelo plugin em vite.config.ts apenas no `vite` (dev) com DITA_DEMO=1; nunca entra no build.
// Dados 100% fictícios: nenhum token, segredo ou conta real.
//
// Parâmetros de URL (opcionais):
//   ?pending=0        não mostra o pedido de pareamento
//   ?pending=<ms>     atraso do pedido (padrão 4000)
//   ?theme=<id>       tema pronto do perfil (padrão: caramelo)
//   ?mode=LIGHT|DARK  força o modo do tema (padrão: o do tema)
//   ?two=1            dois pedidos de pareamento ao mesmo tempo (diálogo com aviso)
//   ?relay=off        relay parado
//   ?ts=nohttps       Tailscale conectada, mas sem certificados HTTPS
//   ?ts=missing       Tailscale não instalada
//   ?slow=<ms>, ?fail=<ação>   tela Aparelhos (ver dev/fleet-mock.ts)
//   ?server=homelab   outro computador já atende o celular (celulares e perfil vêm de lá)
//   ?saveDelay=<ms>   demora do salvamento do perfil (padrão 350)
//   ?saveFail=1       o salvamento do perfil falha (barra "Tentar de novo")
//   ?gl=off           sem WebGL (prévia em CSS)
//   ?shortcuts=full|none|default   atalhos do perfil: barra cheia (4 fixos), nenhum ligado, ou sem o campo (padrão do app)
//   ?phoneEdit=<ms>   o "celular" muda a ordem dos atalhos depois de <ms> (testa a mesclagem com 409)
//   ?clip=off|outdated|error|linux   área de transferência desligada, servidor antigo, sem conexão ou sem detecção de senhas
/// <reference types="vite/client" />
import qrSvg from './qr-demo.svg?raw';
import themesFile from '../../shared/themes.json';
import { fleetCommands, fleetServer } from './fleet-mock.ts';

type Cb = (payload: unknown) => void;
const params = new URLSearchParams(location.search);
const now = () => Date.now();
const iso = (ms: number) => new Date(ms).toISOString();
const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));

// ---------- callbacks e eventos (o que @tauri-apps/api/core e /event usam) ----------

let nextId = 1;
const callbacks = new Map<number, Cb>();
const listeners = new Map<number, { event: string; handler: number }>();

const transformCallback = (cb?: Cb, once = false) => {
  const id = nextId++;
  callbacks.set(id, (p) => { if (once) callbacks.delete(id); cb?.(p); });
  return id;
};

const emit = (event: string, payload: unknown) => {
  for (const [eventId, l] of listeners) {
    if (l.event === event) callbacks.get(l.handler)?.({ event, id: eventId, payload });
  }
};

// ---------- estado fictício ----------

const presets = (themesFile as { presets: { id: string }[] }).presets;
const preset = presets.find((p) => p.id === params.get('theme')) ?? presets.find((p) => p.id === 'caramelo')!;
const FP = 'ab12'.repeat(16);

/**
 * Atalhos do perfil fictício. Sempre leva "translateBeta", um id de uma versão mais nova do app: a tela não o
 * mostra, mas ele tem que continuar no perfil depois de qualquer mudança feita aqui (confira no profile_put).
 */
function demoShortcuts(kind: string | null) {
  const all = ['paste', 'clipboard', 'copy', 'cut', 'selectAll', 'undo', 'redo', 'cursor', 'camera', 'gallery',
    'scanText', 'scanQr', 'dictation', 'emoji', 'stickers', 'bitwarden', 'switchKeyboard', 'settings'];
  if (kind === 'none') return { enabled: ['translateBeta'], pinned: [] };
  if (kind === 'full') return { enabled: ['paste', 'clipboard', 'camera', 'undo', 'emoji', 'gallery', 'cursor', 'scanQr', 'translateBeta'], pinned: ['paste', 'clipboard', 'camera', 'undo'] };
  if (kind === 'default') return undefined;
  // Padrão do demo: quase todos ligados, numa ordem pessoal, três na barra.
  const on = ['paste', 'clipboard', 'camera', 'undo', 'redo', 'copy', 'cut', 'selectAll', 'cursor', 'gallery', 'scanText', 'scanQr', 'emoji', 'dictation', 'switchKeyboard'];
  return { enabled: [...on.filter((id) => all.includes(id)), 'translateBeta'], pinned: ['paste', 'clipboard', 'camera'] };
}

/** As mesmas regras do relay (relay/src/core/profile.ts) para o campo shortcuts: o demo recusa o que lá seria 400. */
const shortcutsError = (v: unknown): string => {
  if (v === undefined) return '';
  const o = v as { enabled?: unknown; pinned?: unknown; off?: unknown };
  const ok = (a: unknown, max: number) => Array.isArray(a) && a.length <= max && a.every((x) => typeof x === 'string' && /^[A-Za-z][A-Za-z0-9_]{0,31}$/.test(x)) && new Set(a).size === a.length;
  if (!o || typeof o !== 'object' || !ok(o.enabled, 64)) return 'shortcuts.enabled inválido';
  if (o.pinned !== undefined && !ok(o.pinned, 4)) return 'shortcuts.pinned inválido';
  if (((o.pinned as string[] | undefined) ?? []).some((id) => !(o.enabled as string[]).includes(id))) return 'shortcuts.pinned fora de enabled';
  if (o.off !== undefined && !ok(o.off, 64)) return 'shortcuts.off inválido';
  if (((o.off as string[] | undefined) ?? []).some((id) => (o.enabled as string[]).includes(id))) return 'shortcuts.off dentro de enabled';
  return '';
};

let relayRunning = params.get('relay') !== 'off';
let autostart = true;
let profileVersion = 7;
let profileUpdatedAt = now() - 3_600_000;
let profile: Record<string, unknown> = {
  theme: { ...preset, presetId: preset.id, ...(params.get('mode') ? { mode: params.get('mode') } : {}) },
  language: 'pt-BR',
  postprocess: true,
  defaultProvider: 'chatgpt',
  enabledProviders: ['chatgpt', 'claude', 'local'],
  openIn: 'KEYS',
  glide: true,
  haptics: true,
  learn: true,
  toggleRight: true,
  kbSize: 'NORMAL',
  numberRow: true,
  lightMotion: false,
  lightAngle: 315,
  dictionary: 'Dita\nTailscale\nfieldpro => FieldPRO',
  shortcuts: demoShortcuts(params.get('shortcuts')),
};
// O "celular" mexe no perfil: um id novo (de uma versão mais nova) entra nos atalhos e o idioma muda.
// Com uma edição pendente aqui, o próximo salvamento leva 409 e refaz a mesclagem por campo.
if (params.has('phoneEdit')) {
  setTimeout(() => {
    const sc = (profile.shortcuts ?? { enabled: [], pinned: [] }) as { enabled: string[]; pinned: string[]; off?: string[] };
    profile = { ...profile, language: 'en-US', shortcuts: { ...sc, enabled: [...sc.enabled.filter((x) => x !== 'aiReply'), 'aiReply'], off: sc.off?.filter((x) => x !== 'aiReply') } };
    profileVersion += 1;
    profileUpdatedAt = now();
    console.info('[demo] o celular mudou o perfil (v%d)', profileVersion);
  }, Number(params.get('phoneEdit')) || 6000);
}

let config = {
  deviceName: 'MacBook do Diego',
  relayPort: 3140,
  tailscaleEnabled: true,
  tailscaleHttpsPort: 8460,
  lanEnabled: true,
  lanPort: 3141,
  customUrls: [] as string[],
  hasGeminiKey: false,
  localModelPath: '',
  nodePath: '',
  relayDir: '',
  autoStartRelay: true,
  clipHub: '',
  clipPeer: '',
  clipHubs: ['https://homelab.example.ts.net:8460'],
};

let devices = [
  { id: 'dev-s24', name: 'Galaxy S24+', createdAt: iso(now() - 12 * 86_400_000), lastSeenAt: iso(now() - 2 * 60_000) },
  { id: 'dev-px8', name: 'Pixel 8', createdAt: iso(now() - 40 * 86_400_000), lastSeenAt: iso(now() - 5 * 86_400_000) },
];

const pendingDelay = params.has('pending') ? Number(params.get('pending')) : 4000;
const pendingReq = { requestId: 'demo0000000000000000000000000001', device: 'Galaxy S24+', code: '482913', createdAt: '', expiresAt: '' };
const secondReq = { requestId: 'demo0000000000000000000000000002', device: 'Pixel 8', code: '771204', createdAt: '', expiresAt: '' };
const pendingList = () => (params.has('two') ? [pendingReq, secondReq] : [pendingReq]);
let pendingActive = false; // vira true depois do atraso; some quando decidido
let pendingDone = false;

const logs: string[] = [
  '[relay] Dita relay v1.4.0 iniciando',
  '[relay] escutando em http://127.0.0.1:3140',
  '[relay] HTTPS na rede local em https://0.0.0.0:3141 (certificado fixado por impressão digital)',
  '[relay] provedores: chatgpt ok, claude ok, gemini sem chave, local sem modelo',
  '[relay] GET /healthz 200 1ms',
  '[relay] GET /v1/pair 200 3ms Authorization: Bearer ••••',
  '[relay] GET /v1/profile 200 2ms',
  '[relay] POST /v1/transcribe 200 1214ms provider=chatgpt',
  '[relay] POST /v1/transcribe 200 987ms provider=claude',
  '[relay] GET /v1/profile 200 2ms',
];

const tsMode = params.get('ts');
const tailscale = () => {
  if (tsMode === 'missing') return { installed: false, backendState: 'NoState', loggedIn: false, running: false, httpsEnabled: false };
  return {
    installed: true,
    cliPath: '/Applications/Tailscale.app/Contents/MacOS/Tailscale',
    backendState: 'Running',
    loggedIn: true,
    running: true,
    dnsName: 'macbook.tail1234.ts.net',
    tailnet: 'tail1234.ts.net',
    httpsEnabled: tsMode !== 'nohttps',
  };
};

const urls = () => [
  ...(tsMode === 'missing' || tsMode === 'nohttps' ? [] : [{ kind: 'tailscale', url: `https://macbook.tail1234.ts.net:${config.tailscaleHttpsPort}` }]),
  ...(config.lanEnabled ? [{ kind: 'lan', url: `https://192.168.0.42:${config.lanPort}` }] : []),
  ...config.customUrls.map((url) => ({ kind: 'custom', url })),
];

let pairExpires = now() + 10 * 60_000;

const overview = () => ({
  relay: relayRunning ? { running: true, pid: 48213, startedAt: now() - 25 * 60_000 } : { running: false },
  healthy: relayRunning,
  version: relayRunning ? '1.4.0' : undefined,
  relayDir: '/Applications/Dita Desktop.app/Contents/Resources/relay',
  config,
  configDir: '/Users/diego/Library/Application Support/dev.barreto.dita.desktop',
  os: 'macos',
});

const check = (o: Record<string, unknown>) => o;

// Área de transferência: textos fictícios; de vez em quando o "celular" manda um.
const clipMode = params.get('clip');
let clipEnabled = clipMode !== 'off';
let clipSent: { snippet: string; at: number; device: string } | undefined = { snippet: 'https://exemplo.com.br/receita-de-pao', at: now() - 4 * 60_000, device: '' };
let clipReceived: { snippet: string; at: number; device: string } | undefined;
const clipStatus = () => {
  const srv = fleetServer();
  const base = { enabled: clipEnabled, server: config.clipHub || srv?.name, lastSent: clipSent, lastReceived: clipReceived, hiddenDetection: clipMode !== 'linux' };
  if (!clipEnabled) return { ...base, conn: 'off', message: 'Desligado' };
  if (clipMode === 'outdated') return { ...base, conn: 'outdated', message: 'O servidor ainda não tem essa função. Atualize o Dita no servidor (em Aparelhos) e depois desligue e ligue de novo.' };
  if (clipMode === 'error' || (!srv && !relayRunning)) return { ...base, conn: 'error', message: srv ? `Sem conexão com o ${srv.name}. Tentando de novo…` : 'O Dita está desligado neste computador. Ligue-o em Início.' };
  return { ...base, conn: 'connected', message: srv ? `Conectado pelo ${srv.name}` : 'Conectado por este computador', lastSkipped: params.get('clip') === 'skip' ? 'Não enviado: o gerenciador de senhas marcou como oculto.' : undefined };
};

// ---------- comandos ----------

const commands: Record<string, (a: Record<string, any>) => unknown | Promise<unknown>> = {
  overview: () => overview(),
  reveal_writing_file: () => null,
  writing_models: ({agent}) => {
    const models = (agent === 'ollama' ? ['gemma3:4b','qwen3:4b'] : ['modelo-de-exemplo']).map(id => ({ id, name: id }));
    return { models, selected: models[0]!.id };
  },
  checks: async () => {
    await sleep(250);
    return {
      node: check({ ok: true, found: true, detail: 'Node.js encontrado', path: '/opt/homebrew/bin/node', version: 'v22.19.0' }),
      codex: check({ ok: true, found: true, detail: 'Logado com a conta ChatGPT', version: 'codex 0.50' }),
      claude: check({ ok: true, found: true, detail: 'Logado no Claude Code', version: '2.1.0' }),
      ffmpeg: check({ ok: true, found: true, detail: 'ffmpeg encontrado', path: '/opt/homebrew/bin/ffmpeg', version: '7.1' }),
      localModel: check({ ok: false, found: false, detail: 'Modelo local não configurado', hint: 'Opcional: baixe o Qwen3-ASR (.gguf) e informe o caminho em Avançado.' }),
    };
  },
  network: async () => {
    await sleep(200);
    const ts = tailscale();
    return {
      tailscale: ts,
      tailscaleUrl: ts.httpsEnabled && config.tailscaleEnabled ? `https://macbook.tail1234.ts.net:${config.tailscaleHttpsPort}` : undefined,
      lanIps: ['192.168.0.42'],
      fingerprint: FP,
      urls: urls(),
      install: { url: 'https://tailscale.com/download/mac', run: 'brew install --cask tailscale', note: 'Instala pelo Homebrew e abre o app.' },
    };
  },
  key_font: async (a) => {
    // Mesmo arquivo e SHA-256 do Android (o Rust faz o mesmo e guarda em disco).
    const cat: Record<string, [string, string]> = {
      atkinson: ['ofl/atkinsonhyperlegiblenext/AtkinsonHyperlegibleNext%5Bwght%5D.ttf', '5a455d1cfa099b601ab70751bb9673e8fe1854dc4500c80e1a220d0d75e31745'],
      inter: ['ofl/inter/Inter%5Bopsz%2Cwght%5D.ttf', '29160a80ff49ddcab2c97711247e08b1fab27a484a329ce8b813d820dc559031'],
      lexend: ['ofl/lexend/Lexend%5Bwght%5D.ttf', '3add53e641fbc81da64da4bb254285e2831b52b029527bc0714e2b9610832ee6'],
      nunito: ['ofl/nunito/Nunito%5Bwght%5D.ttf', 'bb55a5ca5c2042335b3991af27c4d0705d0ef41cac6164ac737fd8f2a1e85207'],
      jetbrains: ['ofl/jetbrainsmono/JetBrainsMono%5Bwght%5D.ttf', '48715a42ec242c21e9f02692891e147d022299a52e48d5e413e1a942193ffeda'],
      fraunces: ['ofl/fraunces/Fraunces%5BSOFT%2CWONK%2Copsz%2Cwght%5D.ttf', '177ff6c0f14e5550a3c624247cd1189611d4eb65d000b14944c63d967958abbb'],
    };
    const f = cat[a.id];
    if (!f) throw 'Essa fonte não é do catálogo';
    const buf = await (await fetch(`https://raw.githubusercontent.com/google/fonts/06bfe0d62a98375cb09c942fa18e68bd32cff057/${f[0]}`)).arrayBuffer();
    const hex = [...new Uint8Array(await crypto.subtle.digest('SHA-256', buf))].map((b) => b.toString(16).padStart(2, '0')).join('');
    if (hex !== f[1]) throw 'A fonte baixada não confere (SHA-256).';
    return buf;
  },
  pairing_qr: (a) => {
    const srv = fleetServer();
    if (srv) {
      if (a.renew) pairExpires = now() + 10 * 60_000;
      const list = [{ kind: 'tailscale', url: `https://${srv.dnsName}:${srv.httpsPort}` }];
      const uri = `dita://pair?v=2&name=${srv.name}&pair=00000000demo0000000000000000demo&url=${encodeURIComponent(list[0]!.url)}`;
      return { uri, svg: qrSvg, urls: list, expiresAt: iso(pairExpires), name: srv.name, server: srv.name };
    }
    if (!relayRunning) throw 'Ligue o Dita (em Início) para gerar o QR de pareamento.';
    if (a.renew) pairExpires = now() + 10 * 60_000;
    const list = urls();
    const uri = `dita://pair?v=2&name=MacBook%20do%20Diego&pair=00000000demo0000000000000000demo${list.map((u) => `&url=${encodeURIComponent(u.url)}`).join('')}&fp=${FP}`;
    return { uri, svg: qrSvg, urls: list, fingerprint: FP, expiresAt: iso(pairExpires), name: config.deviceName };
  },
  // Desligado: o Rust devolve o perfil salvo em disco (só leitura). Com outro servidor, vem de lá.
  profile_get: () => ({ version: profileVersion, updatedAt: profileUpdatedAt, profile, ...(fleetServer() ? { server: fleetServer()!.name } : {}) }),
  profile_put: async (a) => {
    const srv = fleetServer()?.name;
    if (!relayRunning && !srv) throw 'Ligue o Dita (em Início) para salvar: é ele que leva as mudanças para o celular.';
    await sleep(Number(params.get('saveDelay') ?? 350));
    if (params.get('saveFail')) throw `${srv ?? 'o Dita'} não respondeu a tempo`;
    if (a.baseVersion !== profileVersion) return { saved: false, state: { version: profileVersion, updatedAt: profileUpdatedAt, profile }, server: srv };
    const bad = shortcutsError((a.profile as Record<string, unknown>).shortcuts);
    if (bad) throw `invalid_profile: ${bad}`;
    profile = a.profile;
    console.info('[demo] perfil salvo; atalhos:', JSON.stringify(profile.shortcuts));
    profileVersion += 1;
    profileUpdatedAt = now();
    return { saved: true, state: { version: profileVersion, updatedAt: profileUpdatedAt, profile }, server: srv };
  },
  devices: () => {
    const srv = fleetServer();
    if (srv) return { server: srv.name, devices: [{ id: '00aa11bb22cc33dd', name: 'Galaxy S24+', createdAt: iso(now() - 30 * 86_400_000), lastSeenAt: iso(now() - 3 * 60_000) }] };
    if (!relayRunning) throw 'Ligue o Dita (em Início) para ver os celulares.';
    return { devices };
  },
  revoke_device: (a) => { devices = devices.filter((d) => d.id !== a.id); },
  pair_requests: () => {
    if (!relayRunning || !pendingActive || pendingDone) return [];
    return pendingList().map((r) => ({ ...r, createdAt: iso(now() - 5_000), expiresAt: iso(now() + 115_000) }));
  },
  pair_decide: (a) => {
    pendingDone = true;
    pendingActive = false;
    const req = pendingList().find((r) => r.requestId === a.requestId) ?? pendingReq;
    if (a.approve) devices = [{ id: 'dev-new', name: req.device, createdAt: iso(now()), lastSeenAt: iso(now()) }, ...devices.filter((d) => d.name !== req.device)];
    emit('pair-requests', []);
  },
  logs: () => logs,
  autostart_get: () => autostart,
  autostart_set: (a) => { autostart = !!a.enabled; },
  relay_start: async () => { await sleep(300); relayRunning = true; emit('relay-state', true); },
  relay_stop: async () => { await sleep(200); relayRunning = false; emit('relay-state', false); },
  relay_restart: async () => { await sleep(500); relayRunning = true; emit('relay-state', true); },
  save_settings: (a) => {
    const { geminiApiKey, ...rest } = a.input as Record<string, unknown>;
    config = { ...config, ...rest } as typeof config;
    if (typeof geminiApiKey === 'string') config.hasGeminiKey = geminiApiKey.length > 0;
    return { restarted: false, warnings: [] };
  },
  open_url: () => undefined,
  open_login: () => undefined,
  regenerate_cert: () => undefined,
  rotate_master_token: () => undefined,
  tailscale_install: () => undefined,
  clip_select_hub: ({ url }) => {
    if (url && !config.clipHubs.includes(url)) config.clipHubs.push(url);
    config.clipHub = url;
    emit('clip-state', clipStatus());
  },
  clip_status: () => clipStatus(),
  clip_set: async (a) => { await sleep(200); clipEnabled = !!a.enabled; return clipStatus(); },
  ...fleetCommands,
};

const invoke = async (cmd: string, args: Record<string, any> = {}) => {
  if (cmd === 'plugin:event|listen') {
    const eventId = nextId++;
    listeners.set(eventId, { event: args.event, handler: args.handler });
    return eventId;
  }
  if (cmd === 'plugin:event|unlisten') {
    listeners.delete(args.eventId);
    return undefined;
  }
  if (cmd.startsWith('plugin:')) return undefined;
  const fn = commands[cmd];
  if (!fn) throw `comando desconhecido no modo demonstração: ${cmd}`;
  return fn(args);
};

const w = window as unknown as Record<string, unknown>;
w.__TAURI_INTERNALS__ = {
  invoke,
  transformCallback,
  unregisterCallback: (id: number) => callbacks.delete(id),
  convertFileSrc: (p: string) => p,
  metadata: { currentWindow: { label: 'main' }, currentWebview: { label: 'main', windowLabel: 'main' } },
};
w.__TAURI_EVENT_PLUGIN_INTERNALS__ = {
  unregisterListener: (_event: string, eventId: number) => listeners.delete(eventId),
};

// ---------- movimento ao vivo ----------

if (pendingDelay > 0) {
  setTimeout(() => {
    pendingActive = true;
    emit('pair-requests', pendingList().map((r) => ({ ...r, createdAt: iso(now()), expiresAt: iso(now() + 120_000) })));
  }, pendingDelay);
}

const sample = [
  '[relay] POST /v1/transcribe 200 1102ms provider=chatgpt',
  '[relay] GET /v1/profile 200 2ms',
  '[relay] POST /v1/transcribe 200 934ms provider=claude',
];
setTimeout(() => {
  if (!clipEnabled || clipMode) return;
  clipReceived = { snippet: 'Endereço: Rua das Flores, 120, apto 31', at: now(), device: 'Galaxy S24+' };
  emit('clip-state', clipStatus());
  emit('clip-received', 'Galaxy S24+');
}, 9000);

let i = 0;
setInterval(() => { if (relayRunning) emit('relay-log', sample[i++ % sample.length]); }, 7000);

if (params.get('gl') === 'off') {
  const orig = HTMLCanvasElement.prototype.getContext;
  HTMLCanvasElement.prototype.getContext = function (this: HTMLCanvasElement, type: string, ...rest: unknown[]) {
    return type === 'webgl' || type === 'webgl2' ? null : (orig as any).call(this, type, ...rest);
  } as typeof orig;
}

console.info('[dita] modo demonstração: backend Tauri simulado (DITA_DEMO=1)');
