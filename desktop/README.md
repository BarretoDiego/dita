# Dita Desktop

App de desktop (Tauri v2, Rust + TypeScript/Vite) que roda o relay de transcrição do Dita no seu Mac, Windows ou Linux, usando as contas de IA já logadas no computador, e pareia o celular por QR code.

## O Desktop em uso

![Área de transferência com uma legenda enviada e a frase reconhecida pelo motor local no cartão de recebidos.](../docs/screenshots/desktop-transcricao-e-copia.png)

O relay transcreveu áudio sintético em português. Um cliente de teste enviou o resultado ao clipboard compartilhado. O Desktop também enviou uma segunda frase copiada na sessão gráfica.

![Tela Teclado com o tema Pulp selecionado, prévia das teclas e motor Local como primeira opção.](../docs/screenshots/desktop-tema-e-ditado.png)

O Desktop salvou o tema Pulp e a preferência pelo motor Local no perfil do relay de demonstração.

![Tela Atalhos com Reescrever fixado e quatro posições ocupadas na prévia da barra.](../docs/screenshots/desktop-fixar-reescrever.png)

Fixar Reescrever acrescentou o lápis à barra do teclado na prévia do tema Néon 86.

[Ambiente, passos de reprodução e cobertura](../docs/screenshots/README.md).

## Telas

Em **Rede → Reescrita de mensagens**, escolha o provedor e o modelo usados pelo teclado. Em **Arquivo de configuração**, use **Mostrar na pasta** para editar ou compartilhar `writing.json`. As chaves de API ficam em `config.json`, privado de cada instalação. [Configurar provedores e modelos](../docs/reescrita.md)

Em **Área de transferência**, escolha o servidor usado por este computador. Para copiar entre clientes de servidores diferentes, ative **Vincular este servidor a outro** em uma ponta. O homelab também atende o cliente de terminal `dita-clip`. [Configuração da área de transferência na rede](../README.md#uma-área-de-transferência-para-a-rede)

- **Início**: "Pronto para o celular" / "Desligado" (Ligar, Desligar, Reiniciar; porta, versão e processo em **Detalhes**); contas de IA: ChatGPT (login do Codex em `~/.codex/auth.json`, só verifica se existe e é válido), Claude (CLI `claude` e login em `~/.claude/.credentials.json` ou no Keychain do macOS, só verifica se existe), Gemini (chave opcional) e o modelo local. "Entrar" abre o login oficial num terminal (`codex login`, `claude auth login`). O cartão **Este computador** mostra uma linha só ("Este computador está pronto") quando o relay e o ffmpeg estão prontos. No Windows, o diagnóstico também verifica o Node.js. Os detalhes técnicos (versões e caminhos) ficam em **Avançado**. Um interruptor só, **Manter o Dita sempre ligado** ("abre junto com o computador e fica pronto para o celular"), liga ou desliga juntas as duas configurações: abrir ao iniciar o sistema (`autostart_set`) e ligar o relay ao abrir o app (`autoStartRelay`); ligar também liga o relay se estiver parado. No macOS, **Só na barra de menu do Mac** (gravado como `menuBarOnly`) esconde o ícone do Dock com `set_activation_policy` (`Accessory`) e deixa o app só no ícone da bandeja; com a opção desligada ele volta ao `Regular` e aparece de novo no Dock. A escolha vale já na próxima abertura e em cada login.
- **Rede**: jeitos de conectar, que podem ficar ligados ao mesmo tempo (portas, comando do `tailscale serve` e impressão digital ficam em **Detalhes**). O refresh a cada 10 s não apaga o que você está editando: valores, foco e cursor dos campos alterados são mantidos até Salvar. O celular tenta nesta ordem:
  1. **Tailscale HTTPS** (recomendado): `tailscale serve --bg --https=<porta> http://127.0.0.1:<relay>`, URL `https://<máquina>.<tailnet>.ts.net:<porta>`.
  2. **Rede local HTTPS**: o relay escuta com TLS no IP da rede local, com certificado autoassinado gerado na primeira vez (ECDSA P-256, SANs com os IPs da rede local, o nome do computador e localhost). O celular fixa o SHA-256 do certificado.
  3. **URL própria**: o seu proxy reverso, só `https://`.
- **Tailscale**: instalação (por sistema), login, conexão, certificados HTTPS da tailnet. "Instalar Tailscale" pede confirmação e abre `brew install --cask tailscale` (macOS com Homebrew), a página oficial (macOS sem Homebrew) ou `winget install --id tailscale.tailscale -e` (Windows). No Linux o app só mostra o comando oficial; ele nunca roda `sudo`.
- **Parear celular**: QR grande (válido por 10 min, de uso único), os endereços que estão nele, a impressão digital do certificado, e a lista **Aparelhos pareados** (nome, data, visto por último, **Revogar**). Quando um celular lê o QR, a janela vem para a frente com "‘Galaxy S24’ quer conectar, código 482 913" e os botões **Aprovar** e **Recusar** (o foco começa em Recusar; Esc ou clicar fora recusa). Dois pedidos ao mesmo tempo viram **um** diálogo só, com aviso, o código de cada um, "Aprovar este" e "Recusar todos". O caminho no celular é **Configurações › Relay de transcrição › Parear com computador**.
- **Teclado**: o tema e as preferências do teclado, sincronizados com o celular (`/v1/profile`). Temas prontos (de `shared/themes.json`, a mesma fonte do Android), temas próprios, modo, cor principal, cor alternativa, cor das teclas, acabamento (os 11 de `shared/themes.json`, com rótulos de lá) e iluminação (fixa ou seguindo o movimento, com ângulo; só nos acabamentos brilhantes), com prévia do teclado desenhada em WebGL com o **mesmo shader dos materiais do Android** (`MATERIAL_AGSL` portado para GLSL ES em `src/preview.ts`, mesmos uniforms: `size`, `origin`, `radius`, `base`, `dark`, `mode`, `isKey`, `dp`, `light`) e o mesmo layout (`KeyLayout`/`KbDims`: linha de números, dicas de segurar no canto, cores das teclas especiais, borda de baixo que afunda no toque, microfone parado na cor principal). Sem WebGL, a prévia cai para uma versão em CSS. Mais idioma, motor padrão (sempre entra nos motores visíveis) e motores visíveis, revisão com IA, dicionário, abrir em (padrão: o último usado), letra das teclas (`keyFont`), deslizar, vibração, aprender, botão à direita, altura e linha de números. O próprio app usa o tema escolhido.
- **Aparelhos**: todos os aparelhos da tailnet, com o estado do Dita em cada um; instala, atualiza e gerencia o Dita Server nos outros computadores por SSH. Veja [Aparelhos da tailnet](#aparelhos-da-tailnet).
- **Logs**: o que o Dita deste computador fez por último, com tokens, chaves, `pair=`/`secret=` e cabeçalhos `Bearer` mascarados (••••).

### Visual

O desktop segue o Android: os mesmos tokens de canto (`Radii` em `Theme.kt`: tecla 9, controle 12, tile 14, campo 16, cartão 24, painel 28, pílulas inteiras; cantos concêntricos = raio externo − margem), as mesmas cores (`theme.ts` reproduz `Appearance.keyColors` e `appScheme`, com `lerp` em Oklab como o Compose e texto escolhido por razão de contraste), Bricolage Grotesque nos títulos, toque com mola (pílulas 0,97, ícones 0,92), um movimento de entrada por troca de tela (aparece subindo 8 px em 220 ms), diálogos `<dialog>` com entrada e saída (escala 0,96 → 1), interruptores e segmentados animados, foco visível na cor principal, esqueletos nos carregamentos e uma família só de ícones de traço. Com "reduzir movimento" do sistema, nada desloca nem escala: só opacidade.

Fechar a janela só a esconde: o relay continua rodando e o ícone da bandeja tem Abrir, Iniciar/Parar relay e Sair. No macOS, com **Só na barra de menu do Mac** ligado, o app não tem ícone no Dock: a bandeja é o jeito de abrir a janela e sair.

## Como funciona

- Os pacotes normais do macOS e Linux iniciam o relay Rust incluído, em `relay/bin/dita-relay`. No Windows, o app roda o relay em Node.js 22.18 ou mais novo (22.6 a 22.17 com `--experimental-strip-types`). O app junta o PATH do shell de login com as pastas comuns para localizar o ffmpeg e as ferramentas dos provedores.
- O HTTP do relay fica sempre em `127.0.0.1` (é onde o `tailscale serve` entrega). Só o modo rede local abre uma porta HTTPS em `0.0.0.0`.
- Configuração na pasta de config do app (macOS: `~/Library/Application Support/dev.barreto.dita.desktop/`; Linux: `~/.config/dev.barreto.dita.desktop/`; Windows: `%APPDATA%\dev.barreto.dita.desktop\`), pasta 0700 e arquivos 0600:
  - `config.json`: token mestre (32 bytes aleatórios em hex), portas, modos, nome, chave do Gemini.
  - `lan-cert.pem` / `lan-key.pem`: certificado da rede local.
  - `devices.json`: aparelhos pareados, só com o SHA-256 dos tokens.
  - `profile.json`: perfil do teclado.
- O token mestre nunca sai do computador (não vai no QR). Ele autentica o app na API local do relay e serve para uso manual (ex.: o homelab).

## Aparelhos da tailnet

Um Android aparece como **Dita instalado** depois de acessar o relay pela Tailscale com sua credencial de pareamento. O relay associa esse acesso ao ID estável que a Tailscale devolve para o aparelho. O nome do modelo e o nome na rede podem ser diferentes. O painel consulta os pareamentos do relay local e do servidor selecionado.

A tela **Aparelhos** lista todos os nós do `tailscale status --json` (este computador e os peers): nome MagicDNS, sistema, online/offline e quando foi visto, IPs da Tailscale, dono e tags, e se o nó tem **Tailscale SSH** (a Tailscale publica `sshHostKeys` para ele; não existe outro campo por peer que diga isso). Em cada computador online o app testa `GET https://<nó>:<porta>/healthz` sem token e com 2,5 s de limite, nas portas 8460, na porta HTTPS configurada para o nó e na deste app. O `/healthz` só responde `{"ok":true}` e a rota com versão (`/v1/pair`) exige Bearer, então a versão vem da **verificação** por SSH, que fica guardada na config (`fleet.nodes`).

Estados: **Este computador**, **Dita instalado (vX)**, **Desatualizado (vX)** (mais velho que o relay que vem com o app), **Sem Dita**, **Offline** (com "visto há…") e **Celular/tablet** (Android/iOS: sem instalação; "Baixar o app" mostra em QR o link configurado em Aparelhos › Avançado).

Ações por computador: Verificar, Instalar, Atualizar, Reiniciar, Ver logs, Publicar na tailnet, Manter rodando sem login (Linux), Instalar Node.js, Desinstalar e **Usar como servidor do celular**. Em "Acesso por SSH" dá para trocar o usuário remoto (padrão: o seu usuário daqui), o transporte e a porta HTTPS.

### Como roda

- **Transporte**: `tailscale ssh <usuário>@<nó> <comando>` quando o nó tem Tailscale SSH; senão o `ssh` do sistema com as suas chaves/agente: `-T -o BatchMode=yes -o ConnectTimeout=8 -o StrictHostKeyChecking=accept-new`. Nunca pede senha: se a chave não for aceita, a mensagem diz para rodar `ssh-copy-id usuário@nó` uma vez.
- **Scripts**: `relay/deploy/remote/linux.sh` ou `macos.sh` + `lib.sh` (bash, compatível com o 3.2 do macOS) e `windows.ps1`. Vão embutidos no app e seguem pelo stdin (`bash -s -- <comando>`; no Windows, `powershell -EncodedCommand` com um trecho que lê o script do stdin), então nada fica salvo lá além do Dita. Comandos: `inspect`, `install <porta> <nome>`, `update`, `restart`, `logs`, `uninstall`, `linger`, `serve <https>`, `pair-secret`, `pair-requests`, `pair-decide`. Saída: linhas `· …` e no fim `DITA_RESULT {json}` ou `DITA_ERROR <código> <mensagem>`.
- **Pacote**: o app monta um `.tgz` com os mesmos arquivos que empacota (`src/`, `package.json`, `node_modules/ws/`) e envia pelo stdin do ssh para `~/.cache/dita-server/bundle.tgz` (em base64 no Windows). Não usa `scp` nem `tailscale file`.
- **Instalação** (Dita Server, sem janela): Linux em `~/.local/share/dita-server` com o serviço systemd do usuário `dita-server.service`; macOS no mesmo caminho com o agente `~/Library/LaunchAgents/dev.barreto.dita.server.plist`; Windows em `%LOCALAPPDATA%\dita-server` com a tarefa agendada "Dita Server" ao entrar na conta. Config em `~/.config/dita-server/env` (0600; no Windows, ACL só do usuário). O token é gerado **lá**, com o próprio Node, e nunca é impresso nem passa pelo desktop. O relay escuta só em `127.0.0.1`; publicar na tailnet (`tailscale serve --bg --https=<porta> http://127.0.0.1:<porta>`) é uma opção separada, desmarcável.
- **Instalação antiga** (`relay/deploy/install.sh`: `~/.local/share/voice-relay/app` + `voice-relay.service`): é detectada como "Dita instalado". **Atualizar** troca só `src/`, `package.json` e `node_modules/ws` e reinicia o `voice-relay.service`; o env, o token, os aparelhos, a unit e os outros `node_modules` ficam. **Instalar** por cima é recusado.
- **Atualizar** guarda a versão anterior (`app.prev` / `src.prev`) e volta sozinho para ela se a nova não responder no `/healthz` em 15 s.
- **Node.js**: precisa do 22.6+ lá (o script procura no PATH, nvm, mise, fnm, Volta, Homebrew). Se faltar, o app para e mostra a instrução oficial; "Instalar Node.js" é um plano à parte (nvm na pasta do usuário, ou `winget` no Windows), com o comando exato.
- **Servidor do celular**: com outro computador escolhido, o QR da aba Parear passa a ter só o endereço dele, e o segredo do QR é criado lá (`pair-secret` por SSH, que fala com a API local de lá usando o token de lá). Os pedidos são lidos por SSH no máximo a cada 3 s, só enquanto o QR vale, e aprovar/recusar roda `pair-decide`. O token do celular é criado lá e vai direto para o celular. Sem isso, só reordenar as URLs não funcionaria: o celular fica com o token de quem aprovou.

### Modelo de segurança

- Toda operação remota abre um **Plano**: primeiro os passos em português ("Copiar o Dita para lá", "Instalar, criar a chave de acesso lá e ligar o Dita"…), e os comandos exatos em **Ver comandos**, sempre disponíveis antes de confirmar (o argv completo; no Windows também o PowerShell decodificado do `-EncodedCommand`), o transporte e o que muda. Só roda depois da confirmação; **Desinstalar** pede duas vezes. O JS só recebe o texto do plano: o app guarda os comandos e executa pelo id, uma vez, e o plano expira em 10 min.
- Progresso ao vivo, com toda linha passando pela máscara de segredos (Bearer, JWT, chaves, hex longo, `token=`/`pair=`/`secret=`). Erros em português (chave recusada, ACL da tailnet, host key mudou, tempo esgotado, Node ausente…).
- Os scripts só mexem nos próprios caminhos e serviço (`safe_rm` recusa qualquer outro caminho); nunca usam `sudo` nem gerenciador de pacotes. Quando o linger precisa de administrador, o app mostra `sudo loginctl enable-linger <usuário>` para você rodar. Usuário e host são validados (sem espaços nem opções disfarçadas).
- Testes: `cargo test` (parser com uma tailnet de exemplo em `src-tauri/tests/fixtures`, sondagem e execução com runner falso, sem rede) e `bash relay/deploy/remote/test.sh` (roda os scripts de Linux e macOS aqui, com HOME temporário e `systemctl`/`launchctl`/`curl` falsos).

## Contrato de pareamento (v2)

O app Android implementa exatamente isto.

**QR** (texto):
```
dita://pair?v=2&name=<nome>&pair=<segredo>&url=<https>&url=<...>&fp=<sha256>
```
- `name`: nome do computador, codificado como componente de URL (espaço vira `%20`).
- `pair`: segredo de pareamento, 32 caracteres hex, de uso único, vale 10 min. **O token do relay não vai no QR.**
- `url`: repete, em ordem de preferência: Tailscale (`https://x.y.ts.net:porta`), rede local (`https://192.168.x.y:porta`), URLs próprias. Todas HTTPS.
- `fp`: só quando a rede local está ligada. SHA-256 do DER do certificado folha, hex minúsculo sem `:`.
- **Validação por rota** (o celular decide pelo host da URL): rota de **rede local** (IP privado 10/8, 172.16/12, 192.168/16, `*.local`, link-local 169.254/16 e fe80::/10, CGNAT 100.64/10, IPv6 ULA fc00::/7) **exige** o fingerprint `fp` e só aceita o certificado com esse SHA-256. **Tailscale** (`*.ts.net`) e **URL própria** usam a validação normal do sistema (cadeia de certificados + nome do host), sem fixar fingerprint.

**Fluxo**:
1. Celular: `POST <url>/v1/pair/claim` (sem Bearer), JSON `{"secret": "<pair>", "device": "<nome do aparelho>", "nonce": "<16 hex aleatórios>"}` → `202 {"requestId": "<32 hex>", "code": "482913"}`.
   `code` = `uint32_be(HMAC_SHA256(key = hex_decode(secret), msg = utf8(nonce))[0..4]) % 1_000_000`, com zeros à esquerda (6 dígitos). O celular calcula o mesmo e aborta se for diferente.
   Vetor de teste: secret `00112233445566778899aabbccddeeff`, nonce `0123456789abcdef` → `625877`.
2. Desktop: mostra "‘<device>’ quer conectar, código 625 877" com **Aprovar** / **Recusar**.
3. Celular: `GET <url>/v1/pair/claim/<requestId>` com o segredo no header `X-Pair-Secret: <pair>` (o relay ainda aceita `?secret=<pair>`, de celulares antigos) a cada 1,5 s → `{"status": "pending" | "approved" | "denied" | "expired"}`. Com `approved` vem também `"token"` (token exclusivo do aparelho, 64 hex). Se a resposta se perder no caminho, o mesmo token é **reentregue** ao mesmo pedido por até **60 s** depois da primeira entrega; passado isso, só `{"status":"approved"}`. "approved" sem token não encerra o pareamento: o celular repete a consulta por uma janela curta.
   Guardado o token, o celular confirma com `POST <url>/v1/pair/claim/<requestId>/ack` (mesmo `X-Pair-Secret`, sem Bearer) → `200 {"ok":true}`, e o relay apaga a cópia de reentrega.
4. Depois: `Authorization: Bearer <token do aparelho>` em tudo. `GET /v1/pair` (Bearer) → `{"name", "version", "providers": [...]}` confirma o pareamento.

**Regras**: segredo de uso único (cai após uma aprovação, e os outros pedidos dele viram `denied`); expira em 10 min (`410 secret_expired`); já usado: `410 secret_used`; desconhecido ou substituído por "Gerar novo QR": `404 unknown_secret`; no máximo 5 claims por segredo (`429 too_many_claims`); o pedido expira em 2 min. As rotas de claim (claim, consulta e ack) são as únicas sem Bearer e têm limite por IP (10 claims e 90 consultas por minuto; atrás do `tailscale serve` vale o último `X-Forwarded-For`). O relay aceita vários tokens (um por aparelho, guarda só o hash) e continua aceitando o token mestre.

**API local do desktop** (só de `127.0.0.1`, sem cabeçalhos de proxy, com o token mestre; pela rede responde 403): `POST /v1/admin/pair/secret`, `GET /v1/admin/pair/requests`, `POST /v1/admin/pair/requests/<id>/approve|deny`, `GET /v1/admin/devices`, `DELETE /v1/admin/devices/<id>`.

## Perfil do teclado (sincronizado)

- `GET /v1/profile` (Bearer) → `{"version": <int>, "updatedAt": <epoch ms>, "profile": {...}}` (`{"version":0,"updatedAt":0,"profile":{}}` se vazio).
- `PUT /v1/profile` (Bearer), corpo `{"baseVersion": <int>, "updatedAt": <epoch ms>, "profile": {...}}` → `200` com a versão nova; `409` com o estado atual (`version`, `updatedAt`, `profile`) se `baseVersion` não for a versão atual: o cliente refaz o merge e tenta de novo. Até 256 KB (`413`). Campos conhecidos com tipo errado: `400`; campos desconhecidos passam.
- `GET /v1/profile/events` (Bearer): SSE, `event: profile` com o estado atual ao conectar e a cada versão nova.
- Campos (todos opcionais): `theme {mode: SYSTEM|LIGHT|DARK, accent, base, key?, finish, presetId?}`, `customThemes [{id, name, mode, accent, base, key?, finish}]`, `language`, `postprocess`, `dictionary`, `defaultProvider`, `enabledProviders`, `openIn: KEYS|VOICE|LAST`, `glide`, `haptics`, `learn`, `toggleRight`, `kbSize: COMPACT|NORMAL|TALL`, `numberRow`, `lightMotion` (luz segue o movimento do celular), `lightAngle` (inteiro 0 a 359, graus horários a partir do topo; 315 = de cima à esquerda), `keyFont` (texto de até 64 caracteres: a fonte das teclas; ids do catálogo do Android em `KeyFonts.kt`: `system`, `bricolage`, `atkinson`, `inter`, `lexend`, `nunito`, `jetbrains`, `fraunces`; `user-…` = fonte importada no próprio celular, que fica só lá). Sem `openIn`, o padrão é `LAST`.
- `finish`: a lista e os rótulos ficam em `shared/themes.json` (`finishes`, `finishLabels`): FLAT, LEATHER, LEATHER_GLOSS, FABRIC, MATTE, ACRYLIC, METAL_BRUSHED, METAL_POLISHED, METAL_MATTE, GLASS_FROSTED, GLASS. O relay aceita qualquer nome no formato `[A-Z_]`, para versões novas do app não quebrarem a sincronização.

**Merge por campo editado**: o desktop nunca reenvia o perfil inteiro que carregou. O `PUT` leva o perfil mais novo que ele conhece com **só os campos editados aqui** por cima; num `409`, refaz com o estado que veio na resposta e de novo só esses campos (até 3 tentativas). Se o celular muda algo enquanto você edita, os outros campos acompanham e os seus ficam.

## Modo demonstração

Para ver as telas no navegador, sem o app nativo nem o relay:

```bash
npm run demo        # DITA_DEMO=1 vite --port 5199 --strictPort → http://127.0.0.1:5199
```

Um plugin do `vite.config.ts` injeta `dev/tauri-mock.ts` só no servidor de dev e só com `DITA_DEMO=1`; ele simula o backend Tauri (`invoke` e eventos) com dados fictícios (MacBook do Diego, Tailscale pronta, dois celulares pareados, QR de mentira) e, uns 4 s depois de abrir, um pedido de pareamento para mostrar a aprovação. A tela Aparelhos usa uma tailnet fictícia (`dev/fleet-mock.ts`: Mac, homelab Linux com voice-relay v0.2.0, PC Windows sem Dita, VPS offline, Android e iPhone) e finge a execução dos planos. Nada disso entra em `vite build` nem em `tauri build`. Parâmetros opcionais na URL: `?pending=0` (sem pedido de pareamento) ou `?pending=<ms>`, `?relay=off`, `?ts=nohttps|missing`, `?theme=<id>`, `?mode=LIGHT|DARK`, `?two=1` (dois pedidos de pareamento ao mesmo tempo), `?slow=<ms>` (ritmo do progresso dos planos) e `?fail=<ação>` (a ação falha no último passo).

## Desenvolvimento

```bash
cd relay && npm install            # recursos para o Windows e para instalação remota
cd ../desktop && npm install
npm run relay:bundle               # macOS e Linux: prepara o Rust para usar em dev
npm run tauri dev                  # janela com recarga
npm run tauri build                # prepara e inclui automaticamente o relay Rust no macOS/Linux
npm test                           # testes Rust (cargo test)
node --test src/theme.test.ts      # derivação de cores do tema (Oklab, contraste)
bash ../relay/deploy/remote/test.sh  # scripts remotos (Linux/macOS), local e sem rede
```

Smoke test sem janela (relay com HTTP + TLS **só em 127.0.0.1**, certificado temporário, QR em PNG; aprova sozinho o primeiro pedido):
```bash
cd desktop/src-tauri
cargo run --example smoke -- /tmp/dita-smoke "$PWD/target/release/bundle/macos/Dita Desktop.app/Contents/Resources/relay"
# em outro terminal: curl --cacert /tmp/dita-smoke/lan-cert.pem https://127.0.0.1:<porta>/healthz ...
touch /tmp/dita-smoke/stop
```

Windows e Linux: `.github/workflows/desktop.yml` compila os três sistemas com `tauri-action` (o Linux precisa de `libwebkit2gtk-4.1-dev`, `libappindicator3-dev`, `librsvg2-dev`).

## Limitações

- Os pacotes não são assinados nem notarizados: no macOS, a primeira abertura pede "Abrir mesmo assim" (Ajustes > Privacidade e Segurança); no Windows, o SmartScreen avisa.
- O Node não vai junto: precisa estar instalado. O modelo local (`transcribe-cpp`) também não vai no pacote; para usá-lo, aponte "Pasta do relay" para um checkout com `npm install` completo.
- No modo rede local, o firewall do sistema pode pedir permissão para o Node. Se o IP do computador mudar, gere um QR novo (o certificado continua o mesmo, só a URL muda).
- No macOS, ler o login do Claude no Keychain faz o sistema pedir permissão para o Node na primeira vez.
- Aparelhos: no Windows o Dita Server roda com a conta aberta (tarefa agendada "ao entrar", sem administrador); no Linux sem linger, para quando a última sessão fecha. A CLI da Tailscale do app da App Store pode não ter `tailscale ssh`: troque o acesso do aparelho para ssh comum.
- O ícone da bandeja é o ícone colorido do app (não um ícone monocromático de modelo).
