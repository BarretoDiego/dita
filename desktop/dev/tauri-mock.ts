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
};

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

// ---------- comandos ----------

const commands: Record<string, (a: Record<string, any>) => unknown | Promise<unknown>> = {
  overview: () => overview(),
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
  pairing_qr: (a) => {
    const srv = fleetServer();
    if (srv) {
      if (a.renew) pairExpires = now() + 10 * 60_000;
      const list = [{ kind: 'tailscale', url: `https://${srv.dnsName}:${srv.httpsPort}` }];
      const uri = `dita://pair?v=2&name=${srv.name}&pair=00000000demo0000000000000000demo&url=${encodeURIComponent(list[0]!.url)}`;
      return { uri, svg: qrSvg, urls: list, expiresAt: iso(pairExpires), name: srv.name, server: srv.name };
    }
    if (!relayRunning) throw 'Inicie o relay para gerar o QR de pareamento.';
    if (a.renew) pairExpires = now() + 10 * 60_000;
    const list = urls();
    const uri = `dita://pair?v=2&name=MacBook%20do%20Diego&pair=00000000demo0000000000000000demo${list.map((u) => `&url=${encodeURIComponent(u.url)}`).join('')}&fp=${FP}`;
    return { uri, svg: qrSvg, urls: list, fingerprint: FP, expiresAt: iso(pairExpires), name: config.deviceName };
  },
  profile_get: () => {
    if (!relayRunning) throw 'relay parado';
    return { version: profileVersion, updatedAt: profileUpdatedAt, profile };
  },
  profile_put: (a) => {
    if (a.baseVersion !== profileVersion) return { saved: false, state: { version: profileVersion, updatedAt: profileUpdatedAt, profile } };
    profile = a.profile;
    profileVersion += 1;
    profileUpdatedAt = now();
    return { saved: true, state: { version: profileVersion, updatedAt: profileUpdatedAt, profile } };
  },
  devices: () => {
    if (!relayRunning) throw 'relay parado';
    return devices;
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
let i = 0;
setInterval(() => { if (relayRunning) emit('relay-log', sample[i++ % sample.length]); }, 7000);

console.info('[dita] modo demonstração: backend Tauri simulado (DITA_DEMO=1)');
