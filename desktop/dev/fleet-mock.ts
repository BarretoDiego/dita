/// <reference types="vite/client" />
// Modo demonstração: a tela Aparelhos com uma tailnet fictícia (nomes, IPs e contas inventados).
// Os planos usam as mesmas regras do src-tauri/src/remote.rs para os comandos ficarem iguais aos reais;
// a execução só finge (nada roda, nada sai do navegador).
//
// Parâmetros de URL (opcionais):
//   ?slow=<ms>       intervalo entre as linhas do progresso (padrão 450)
//   ?fail=<ação>     a ação falha no último passo (ex.: ?fail=install)

type Any = Record<string, any>;
const params = new URLSearchParams(location.search);
const sleep = (ms: number) => new Promise((r) => setTimeout(r, ms));
const now = () => Date.now();
const iso = (ms: number) => new Date(ms).toISOString();
const LINE_MS = Number(params.get('slow') ?? 450);
const TAILNET = 'tail1234.ts.net';
const LATEST = '0.3.0';
const TS_CLI = '/Applications/Tailscale.app/Contents/MacOS/Tailscale';
const NVM_INSTALL = 'https://raw.githubusercontent.com/nvm-sh/nvm/v0.40.3/install.sh';
const NVM_SHA256 = '2d8359a64a3cb07c02389ad88ceecd43f2fa469c06104f92f98df5b6f315275f';

// ---------- mesmas regras de remote.rs ----------

const shQuote = (s: string) => (s && /^[A-Za-z0-9_./:=@-]+$/.test(s) ? s : `'${s.replaceAll("'", "'\\''")}'`);
const psQuote = (s: string) => `'${s.replaceAll("'", "''")}'`;
const encodePs = (s: string) => {
  let bin = '';
  for (let i = 0; i < s.length; i++) {
    const c = s.charCodeAt(i);
    bin += String.fromCharCode(c & 255, c >> 8);
  }
  return btoa(bin);
};
const psCommand = (snippet: string) => `powershell -NoProfile -NonInteractive -ExecutionPolicy Bypass -EncodedCommand ${encodePs(snippet)}`;
const scriptCmd = (os: string, args: string[]): [string, string | undefined] => {
  if (os === 'windows') {
    const snippet = `[Console]::InputEncoding = New-Object System.Text.UTF8Encoding $false; $s = [Console]::In.ReadToEnd(); & ([scriptblock]::Create($s)) ${args.map(psQuote).join(' ')}`;
    return [psCommand(snippet), snippet];
  }
  return [`bash -s -- ${args.map(shQuote).join(' ')}`, undefined];
};
const uploadCmd = (os: string): [string, string | undefined] => {
  if (os === 'windows') {
    const snippet = "$d = Join-Path $HOME '.cache\\dita-server'; New-Item -ItemType Directory -Force -Path $d | Out-Null; [IO.File]::WriteAllBytes((Join-Path $d 'bundle.tgz'), [Convert]::FromBase64String([Console]::In.ReadToEnd()))";
    return [psCommand(snippet), snippet];
  }
  return [`sh -c 'umask 077 && mkdir -p "$HOME/.cache/dita-server" && cat > "$HOME/.cache/dita-server/bundle.tgz"'`, undefined];
};
const scriptName = (os: string) => (os === 'windows' ? 'relay/deploy/remote/windows.ps1' : `relay/deploy/remote/${os}.sh + lib.sh`);

// ---------- tailnet fictícia ----------

const LOCAL_USER = 'diego';
const node = (o: Any) => ({
  hostName: o.name, dnsName: `${o.name}.${TAILNET}`, tags: [], owner: 'voce@example.com', tailscaleSsh: false, isSelf: false,
  online: true, kind: 'computer', user: '', transport: 'auto', httpsPort: 8460, relayPort: 3140, otherService: false, ...o,
});

let serverNode = '';
let androidUrl = 'https://dita.example.com/android';
const nodes: Any[] = [
  node({ id: 'nSELF', name: 'macbook', os: 'macos', osLabel: 'macOS', ips: ['100.101.12.7', 'fd7a:115c:a1e0::7'], isSelf: true }),
  node({
    id: 'nHOME', name: 'homelab', os: 'linux', osLabel: 'Linux', ips: ['100.88.40.2', 'fd7a:115c:a1e0::2'], tailscaleSsh: true,
    inspect: { os: 'Linux', arch: 'x86_64', kernel: '6.8.0-49-generic', powershell: '', user: 'diego', node: 'v22.19.0', nodePath: '/home/diego/.local/share/mise/installs/node/22.19.0/bin/node', nodeOk: true, layout: 'voice-relay', version: '0.2.0', service: 'active', port: '3140', healthy: true, linger: 'yes', tailscaleCli: true, checkedAt: Math.round(now() / 1000) - 3 * 3600 },
  }),
  node({ id: 'nPCSL', name: 'pc-sala', os: 'windows', osLabel: 'Windows', ips: ['100.92.3.15', 'fd7a:115c:a1e0::f'] }),
  node({
    id: 'nVPSA', name: 'vps-antiga', os: 'linux', osLabel: 'Linux', ips: ['100.70.9.44'], online: false, tailscaleSsh: true, tags: ['tag:server'],
    lastSeen: iso(now() - 49 * 86_400_000),
    inspect: { os: 'Linux', arch: 'aarch64', kernel: '6.1.0', powershell: '', user: 'diego', node: 'v22.12.0', nodePath: '/usr/bin/node', nodeOk: true, layout: 'dita-server', version: '0.1.0', service: 'active', port: '3140', healthy: true, linger: 'no', tailscaleCli: true, checkedAt: Math.round(now() / 1000) - 52 * 86_400 },
  }),
  node({ id: 'nPIX8', name: 'pixel-8', os: 'android', osLabel: 'Android', kind: 'mobile', ips: ['100.64.80.8'] }),
  node({ id: 'nIPHN', name: 'iphone', os: 'ios', osLabel: 'iPhone/iPad', kind: 'mobile', ips: ['100.64.80.9'], owner: 'familia@example.com' }),
];
/** Onde o Dita responde de verdade (o /healthz da demonstração). */
const answering = new Set(['homelab']);

const ver = (v: string) => v.split('.').map(Number);
const lt = (a: string, b: string) => { const x = ver(a), y = ver(b); for (let i = 0; i < 3; i++) { if ((x[i] ?? 0) !== (y[i] ?? 0)) return (x[i] ?? 0) < (y[i] ?? 0); } return false; };

const classify = (n: Any) => {
  if (n.isSelf) return { state: 'thisComputer', label: 'Este computador' };
  if (n.kind === 'mobile') return { state: 'mobile', label: 'Celular/tablet' };
  const ins = n.inspect && n.inspect.layout !== 'none' ? n.inspect : null;
  const version = ins?.version || undefined;
  if (!n.online) return { state: 'offline', label: 'Offline', version };
  const ans = answering.has(n.name);
  if (!ans && !ins) return { state: 'notInstalled', label: 'Sem Dita' };
  const running = ans ? true : ins?.healthy;
  if (version && lt(version, LATEST)) return { state: 'outdated', label: `Desatualizado (v${version})`, version, running };
  return { state: 'installed', label: version ? `Dita instalado (v${version})` : 'Dita instalado', version, running };
};

const view = (n: Any) => {
  const isServer = n.isSelf ? !serverNode : serverNode === n.dnsName;
  const effectiveTransport = n.isSelf || n.kind !== 'computer' ? undefined : n.transport === 'ssh' ? 'ssh' : n.transport === 'tailscale' || n.tailscaleSsh ? 'tailscaleSsh' : 'ssh';
  const url = n.isSelf ? `https://${n.dnsName}:8460` : answering.has(n.name) && n.online ? `https://${n.dnsName}:${n.httpsPort}` : undefined;
  return { ...n, dita: classify(n), url, isServer, effectiveTransport, platform: n.kind === 'computer' ? n.os : undefined };
};

// ---------- planos ----------

const plans = new Map<string, Any>();
const find = (dns: string) => {
  const n = nodes.find((x) => x.dnsName === dns);
  if (!n) throw `${dns} não está mais na tailnet`;
  return n;
};

const target = (n: Any) => {
  const user = n.user || LOCAL_USER;
  const ts = n.transport === 'tailscale' || (n.transport === 'auto' && n.tailscaleSsh);
  const argv = (remote: string) => ts
    ? [TS_CLI, 'ssh', `${user}@${n.dnsName}`, remote]
    : ['/usr/bin/ssh', '-T', '-o', 'BatchMode=yes', '-o', 'ConnectTimeout=8', '-o', 'StrictHostKeyChecking=accept-new', '-o', 'ServerAliveInterval=15', '-o', 'ServerAliveCountMax=3', `${user}@${n.dnsName}`, remote];
  return { user, ts, argv, label: ts ? `Tailscale SSH como ${user}` : `ssh (suas chaves) como ${user}` };
};

const buildPlan = (n: Any, action: Any) => {
  const t = target(n);
  const os = n.os;
  const script = scriptName(os);
  const step = (label: string, [remote, detail]: [string, string | undefined], stdin: string) => ({
    label, command: t.argv(remote).map(shQuote).join(' ') + (stdin ? ` < ${stdin}` : ''), detail,
  });
  const inspect = () => step('Ver o que já existe nesse computador (não muda nada)', scriptCmd(os, ['inspect']), script);
  const runStep = (label: string, args: string[]) => step(label, scriptCmd(os, args), script);
  const upload = () => step(`Copiar o Dita v${LATEST} para lá`, uploadCmd(os), `dita-relay-v${LATEST}.tgz (212 KB${os === 'windows' ? ', em base64' : ''})`);
  const home = os === 'windows' ? '%LOCALAPPDATA%\\dita-server' : '~/.local/share/dita-server';
  const layout = n.inspect?.layout ?? '';
  const notes: string[] = [];
  const base = { id: `plan-${Math.random().toString(16).slice(2, 10)}`, nodeId: n.id, host: n.dnsName, nodeName: n.name, action, transport: t.label, danger: false, confirmTwice: false };
  switch (action.kind) {
    case 'inspect':
      return { ...base, title: `Verificar ${n.name}`, intro: 'Vê o sistema e se o Dita já está instalado. Não muda nada.', steps: [inspect()], notes, okLabel: 'Verificar' };
    case 'install': {
      if (layout === 'voice-relay') throw 'Esse computador já tem um voice-relay instalado. Use Atualizar, que mantém a configuração dele.';
      const steps = [inspect(), upload(), runStep('Instalar, criar a chave de acesso lá e ligar o Dita', ['install', '3140', n.name])];
      if (action.linger && os === 'linux') steps.push(runStep('Deixar ligado mesmo sem ninguém conectado', ['linger']));
      if (action.serve) steps.push(runStep(`Deixar o celular alcançar esse computador pela Tailscale (porta ${n.httpsPort})`, ['serve', String(n.httpsPort)]));
      notes.push(`Fica em ${home}. A chave de acesso é criada lá e nunca passa por este computador.`);
      notes.push('Não pede senha de administrador nem instala outros programas. O Dita de lá só atende o próprio computador até você deixar o celular alcançá-lo.');
      notes.push(os === 'windows' ? 'Liga sozinho quando essa conta entra no Windows, sem precisar de administrador.'
        : os === 'linux' ? 'Liga sozinho quando esse usuário entra no computador. Sem "Deixar ligado", desliga quando ele sai.'
        : 'Liga sozinho quando essa conta entra no Mac.');
      if (!action.serve) notes.push('Sem a opção da Tailscale, o celular não alcança esse computador: marque a opção ou faça isso depois.');
      return { ...base, title: `Instalar o Dita em ${n.name}`, intro: 'O app faz estes passos, nesta ordem, e para no primeiro erro.', steps, notes, okLabel: 'Instalar' };
    }
    case 'update':
      notes.push('Troca só o programa. As configurações e os celulares pareados continuam.');
      if (layout === 'voice-relay') notes.push('Instalação antiga (voice-relay): a configuração dela, em ~/.config/voice-relay, continua como está.');
      notes.push('Se a versão nova não responder em 15 s, volta sozinho para a anterior.');
      return { ...base, title: `Atualizar o Dita em ${n.name}`, intro: `Atualiza para o Dita v${LATEST} que vem com este app.`, steps: [inspect(), upload(), runStep('Trocar pela versão nova e religar o Dita', ['update'])], notes, okLabel: 'Atualizar' };
    case 'restart':
      return { ...base, title: `Reiniciar o Dita em ${n.name}`, intro: 'Desliga e liga de novo só o Dita.', steps: [runStep('Religar o Dita', ['restart'])], notes, okLabel: 'Reiniciar' };
    case 'logs':
      return { ...base, title: `Logs do Dita em ${n.name}`, intro: 'Mostra as últimas 300 linhas do registro do Dita. Chaves e senhas aparecem escondidas.', steps: [runStep('Ler o registro de atividade', ['logs', '300'])], notes, okLabel: 'Ver logs' };
    case 'uninstall':
      notes.push(layout === 'voice-relay' ? 'Apaga a instalação antiga do Dita. A configuração dela (chave e celulares) fica guardada em ~/.config/voice-relay.'
        : `Remove o serviço e ${home} com a configuração e os aparelhos pareados nele. Celulares que usam esse computador param de ditar.`);
      notes.push('Não mexe em mais nada nesse computador, nem na Tailscale dele.');
      return { ...base, title: `Desinstalar o Dita de ${n.name}`, intro: 'Isso não dá para desfazer.', steps: [runStep('Desligar e apagar o Dita desse computador', ['uninstall'])], notes, okLabel: 'Desinstalar', danger: true, confirmTwice: true };
    case 'serve':
      notes.push('Isso muda o que esse computador mostra na Tailscale (só esta porta).');
      return { ...base, title: `Deixar o celular alcançar ${n.name}`, intro: `O celular passa a alcançar https://${n.dnsName}:${n.httpsPort}.`, steps: [runStep(`Deixar o celular alcançar esse computador pela Tailscale (porta ${n.httpsPort})`, ['serve', String(n.httpsPort)])], notes, okLabel: 'Publicar' };
    case 'linger':
      return { ...base, title: `Manter o Dita rodando em ${n.name}`, intro: 'O Dita continua ligado nesse computador mesmo quando ninguém está conectado nele. Se precisar de senha de administrador, o app mostra o que rodar.', steps: [runStep('Deixar ligado mesmo sem ninguém conectado', ['linger'])], notes, okLabel: 'Ligar' };
    case 'installNode':
      notes.push(os === 'windows' ? 'Usa o winget, o instalador de programas do Windows, na conta desse usuário.' : 'Instala na pasta desse usuário (~/.nvm), sem senha de administrador.');
      notes.push(os === 'windows' ? 'Fonte oficial: https://nodejs.org/pt/download' : 'Usa o instalador oficial do nvm, conferido byte a byte (SHA-256) antes de rodar.');
      return { ...base, title: `Instalar o Node.js em ${n.name}`, intro: 'O Dita precisa do Node.js para rodar. O app baixa e instala a versão 22 na conta desse usuário.', steps: [step('Instalar o Node.js 22 LTS', [os === 'windows' ? 'winget install --id OpenJS.NodeJS.LTS -e --accept-source-agreements --accept-package-agreements' : `bash -c 'f=$(mktemp) && trap "rm -f $f" EXIT && curl -fsSL ${NVM_INSTALL} -o "$f" && h=$( (sha256sum "$f" 2>/dev/null || shasum -a 256 "$f") | cut -d" " -f1) && if [ "$h" != ${NVM_SHA256} ]; then echo "DITA_ERROR bad_hash o instalador do nvm baixado não confere (SHA-256 $h)"; exit 3; fi && bash "$f" && . "$HOME/.nvm/nvm.sh" && nvm install 22'`, undefined], '')], notes, okLabel: 'Instalar Node.js' };
    case 'useAsServer':
      notes.push('O QR de pareamento passa a apontar para esse computador, e o código do QR é criado lá.');
      notes.push('Durante o pareamento, o app conversa com esse computador pela Tailscale para ver e responder os pedidos. A chave do celular é criada lá e vai direto para o celular.');
      return { ...base, title: `Usar ${n.name} como servidor do celular`, intro: 'Confere se o Dita desse computador responde. Não muda nada lá.', steps: [runStep('Conferir se o Dita de lá responde', ['pair-requests'])], notes, okLabel: 'Usar como servidor' };
  }
  throw 'ação desconhecida';
};

// ---------- execução fingida ----------

const scriptLines = (n: Any, action: Any): string[][] => {
  const win = n.os === 'windows';
  const nodePath = win ? 'C:\\Program Files\\nodejs\\node.exe' : n.inspect?.nodePath ?? '/usr/bin/node';
  const home = win ? `C:\\Users\\${n.user || LOCAL_USER}\\AppData\\Local\\dita-server` : `/home/${n.user || LOCAL_USER}/.local/share/dita-server`;
  const inspect = [win ? `Windows ${'10.0.22631'} · AMD64 · PowerShell 5.1.22621.4391` : `Linux x86_64 · Node.js ${n.inspect?.node ?? 'v22.19.0'}`];
  switch (action.kind) {
    case 'install':
      return [
        inspect,
        [],
        [
          `· Node.js v22.19.0 em ${nodePath}`,
          `· relay v${LATEST} copiado para ${home}${win ? '\\app' : '/app'}`,
          `· configuração criada com token novo (${win ? `${home}\\conf\\env, só o seu usuário lê` : `/home/${n.user || LOCAL_USER}/.config/dita-server/env, 0600`})`,
          win ? '· tarefa agendada "Dita Server" registrada e iniciada' : '· serviço registrado e iniciado',
          '· relay respondendo em 127.0.0.1:3140',
        ],
        ...(action.linger && n.os === 'linux' ? [['· linger ligado']] : []),
        ...(action.serve ? [[`Available within your tailnet:`, ``, `https://${n.dnsName}:${n.httpsPort}/`, `|-- proxy http://127.0.0.1:3140`, ``, `Serve started and running in the background.`]] : []),
      ];
    case 'update':
      return [
        inspect,
        [],
        [
          `· código trocado: v${n.inspect?.version ?? '0.2.0'} → v${LATEST} (configuração mantida em ${n.inspect?.layout === 'voice-relay' ? `/home/${n.user || LOCAL_USER}/.config/voice-relay/env` : `${home}/env`})`,
          '· relay respondendo em 127.0.0.1:3140',
        ],
      ];
    case 'logs':
      return [[
        '2026-11-22T09:12:03-0300 homelab node[2114]: {"level":"info","msg":"voice-relay ouvindo","host":"127.0.0.1","port":3140,"version":"0.2.0"}',
        '2026-11-22T09:40:51-0300 homelab node[2114]: {"level":"info","msg":"transcrição","provider":"chatgpt","audioMs":4200,"ms":1180}',
        '2026-11-22T09:41:07-0300 homelab node[2114]: {"level":"info","msg":"GET /v1/profile","auth":"Bearer ••••","status":200}',
        '2026-11-22T10:02:44-0300 homelab node[2114]: {"level":"info","msg":"transcrição","provider":"claude","audioMs":6100,"ms":1422}',
      ]];
    case 'restart':
      return [['· relay respondendo']];
    case 'uninstall':
      return [[`· Dita Server removido`, '· o tailscale serve deste computador não foi alterado']];
    case 'serve':
      return [[`https://${n.dnsName}:${n.httpsPort}/`, '|-- proxy http://127.0.0.1:3140', 'Serve started and running in the background.']];
    default:
      return [[]];
  }
};

const runPlan = async (plan: Any, onEvent: { onmessage: (e: unknown) => void }) => {
  const n = find(plan.host);
  const send = (e: unknown) => onEvent.onmessage(e);
  const lines = scriptLines(n, plan.action);
  const failAt = params.get('fail') === plan.action.kind ? plan.steps.length - 1 : -1;
  for (let i = 0; i < plan.steps.length; i++) {
    send({ type: 'step', index: i, label: plan.steps[i].label });
    await sleep(LINE_MS);
    for (const l of lines[i] ?? []) {
      send({ type: 'line', index: i, text: l });
      await sleep(LINE_MS);
    }
    if (i === failAt) {
      send({ type: 'line', index: i, text: 'erro: o serviço subiu mas não respondeu em 127.0.0.1:3140; veja os logs' });
      send({ type: 'stepDone', index: i, ok: false });
      const message = `${n.dnsName}: o serviço subiu mas não respondeu em 127.0.0.1:3140; veja os logs`;
      send({ type: 'done', ok: false, message });
      return { ok: false, message, log: [] };
    }
    send({ type: 'stepDone', index: i, ok: true });
  }
  const checkedAt = Math.round(now() / 1000);
  const a = plan.action;
  let message = 'Verificado';
  if (a.kind === 'install') {
    n.inspect = { os: n.os === 'windows' ? 'Windows' : 'Linux', arch: 'AMD64', kernel: '10.0.22631', powershell: n.os === 'windows' ? '5.1.22621.4391' : '', user: n.user || LOCAL_USER, node: 'v22.19.0', nodePath: 'C:\\Program Files\\nodejs\\node.exe', nodeOk: true, layout: 'dita-server', version: LATEST, service: 'active', port: '3140', healthy: true, linger: 'n/a', tailscaleCli: true, checkedAt };
    if (a.serve) answering.add(n.name);
    message = `Dita instalado em ${n.name}`;
  } else if (a.kind === 'update') {
    n.inspect = { ...n.inspect, version: LATEST, healthy: true, checkedAt };
    message = `Dita atualizado em ${n.name}`;
  } else if (a.kind === 'uninstall') {
    n.inspect = { layout: 'none', checkedAt };
    answering.delete(n.name);
    if (serverNode === n.dnsName) serverNode = '';
    message = `Dita removido de ${n.name}`;
  } else if (a.kind === 'useAsServer') {
    serverNode = n.dnsName;
    message = `${n.name} agora é o servidor do celular`;
  } else if (a.kind === 'serve') {
    answering.add(n.name);
    message = `O celular já alcança ${n.name}`;
  } else if (a.kind === 'restart') message = 'Reiniciado';
  else if (a.kind === 'logs') message = 'Log lido';
  else if (a.kind === 'inspect') n.inspect = { ...(n.inspect ?? { layout: 'none', nodeOk: true, node: 'v22.19.0' }), checkedAt };
  send({ type: 'done', ok: true, message });
  return { ok: true, message, inspect: n.inspect, log: lines.flat() };
};

export const fleetServer = () => (serverNode ? nodes.find((n) => n.dnsName === serverNode) : undefined);
/** ?server=homelab: abre a demonstração com outro computador já atendendo o celular. */
if (params.get('server')) {
  const n = nodes.find((x) => x.name === params.get('server'));
  if (n) { serverNode = n.dnsName; answering.add(n.name); n.inspect = { ...(n.inspect ?? {}), layout: 'dita-server', version: LATEST, healthy: true }; }
}

export const fleetCommands: Record<string, (a: Any) => unknown> = {
  fleet_list: async () => {
    await sleep(700);
    return { tailnet: TAILNET, nodes: nodes.map(view), latest: LATEST, serverNode, androidUrl, localUser: LOCAL_USER };
  },
  fleet_prefs: (a) => {
    const n = find(a.input.dns);
    if (a.input.user !== undefined) n.user = a.input.user;
    if (a.input.transport) n.transport = a.input.transport;
    if (a.input.httpsPort) n.httpsPort = a.input.httpsPort;
  },
  fleet_settings: (a) => { androidUrl = String(a.androidUrl ?? '').trim(); },
  fleet_use_local: () => { serverNode = ''; },
  fleet_android_qr: async () => (await import('./qr-demo.svg?raw')).default,
  fleet_plan: async (a) => {
    await sleep(250);
    const n = find(a.dns);
    if (n.isSelf) throw 'Este computador é gerenciado nas outras abas do app.';
    if (!n.online && a.action.kind !== 'inspect') throw `${n.name} está offline.`;
    const p = buildPlan(n, a.action);
    plans.set(p.id, p);
    return p;
  },
  fleet_run: async (a) => {
    const p = plans.get(a.planId);
    if (!p) throw 'Esse plano expirou. Abra de novo.';
    plans.delete(a.planId);
    return runPlan(p, a.onEvent);
  },
};
