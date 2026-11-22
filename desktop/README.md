# Dita Desktop

App de desktop (Tauri v2, Rust + TypeScript/Vite) que roda o relay de transcrição do Dita no seu Mac, Windows ou Linux, usando as contas de IA já logadas no computador, e pareia o celular por QR code.

## Telas

- **Início**: relay no ar ou parado (iniciar, parar, reiniciar, porta e versão); contas detectadas: ChatGPT (login do Codex em `~/.codex/auth.json`, só verifica se existe e é válido), Claude (CLI `claude` e login em `~/.claude/.credentials.json` ou no Keychain do macOS, só verifica se existe), Gemini (chave opcional), modelo local, Node e ffmpeg. "Entrar" abre o login oficial num terminal (`codex login`, `claude auth login`). Abrir ao iniciar o sistema, iniciar o relay ao abrir e opções avançadas.
- **Rede**: modos de conexão, que podem ficar ligados ao mesmo tempo. O celular tenta nesta ordem:
  1. **Tailscale HTTPS** (recomendado): `tailscale serve --bg --https=<porta> http://127.0.0.1:<relay>`, URL `https://<máquina>.<tailnet>.ts.net:<porta>`.
  2. **Rede local HTTPS**: o relay escuta com TLS no IP da rede local, com certificado autoassinado gerado na primeira vez (ECDSA P-256, SANs com os IPs da rede local, o nome do computador e localhost). O celular fixa o SHA-256 do certificado.
  3. **URL própria**: o seu proxy reverso, só `https://`.
- **Tailscale**: instalação (por sistema), login, conexão, certificados HTTPS da tailnet. "Instalar Tailscale" pede confirmação e abre `brew install --cask tailscale` (macOS com Homebrew), a página oficial (macOS sem Homebrew) ou `winget install --id tailscale.tailscale -e` (Windows). No Linux o app só mostra o comando oficial; ele nunca roda `sudo`.
- **Parear celular**: QR grande (válido por 10 min, de uso único), os endereços que estão nele, a impressão digital do certificado, e a lista **Aparelhos pareados** (nome, data, visto por último, **Revogar**). Quando um celular lê o QR, a janela vem para a frente com "‘Galaxy S24’ quer conectar, código 482 913" e os botões **Aprovar** e **Recusar**.
- **Teclado**: o tema e as preferências do teclado, sincronizados com o celular (`/v1/profile`). Temas prontos (de `shared/themes.json`, a mesma fonte do Android), temas próprios, modo, cor principal, cor alternativa, cor das teclas, acabamento (os 11 de `shared/themes.json`, com rótulos de lá) e iluminação (fixa ou seguindo o movimento, com ângulo; só nos acabamentos brilhantes), com prévia do teclado em HTML/CSS usando a mesma derivação de cores do Android. Mais idioma, motor padrão e motores visíveis, revisão com IA, dicionário, deslizar, vibração, aprender, botão à direita, altura e linha de números. O próprio app usa o tema escolhido.
- **Logs**: saída do relay, com tokens, chaves, `pair=`/`secret=` e cabeçalhos `Bearer` mascarados (••••).

Fechar a janela só a esconde: o relay continua rodando e o ícone da bandeja tem Abrir, Iniciar/Parar relay e Sair.

## Como funciona

- O app roda `node src/server.ts` (o relay de `../relay`, que vai empacotado dentro do app). Precisa do Node 22.18 ou mais novo (22.6 a 22.17 funcionam com `--experimental-strip-types`, que o app adiciona sozinho). Apps de janela no macOS não herdam o PATH do terminal; o app junta o PATH do seu shell de login com as pastas comuns (Homebrew, Volta, mise, asdf, npm global).
- O HTTP do relay fica sempre em `127.0.0.1` (é onde o `tailscale serve` entrega). Só o modo rede local abre uma porta HTTPS em `0.0.0.0`.
- Configuração na pasta de config do app (macOS: `~/Library/Application Support/dev.barreto.dita.desktop/`; Linux: `~/.config/dev.barreto.dita.desktop/`; Windows: `%APPDATA%\dev.barreto.dita.desktop\`), pasta 0700 e arquivos 0600:
  - `config.json`: token mestre (32 bytes aleatórios em hex), portas, modos, nome, chave do Gemini.
  - `lan-cert.pem` / `lan-key.pem`: certificado da rede local.
  - `devices.json`: aparelhos pareados, só com o SHA-256 dos tokens.
  - `profile.json`: perfil do teclado.
- O token mestre nunca sai do computador (não vai no QR). Ele autentica o app na API local do relay e serve para uso manual (ex.: o homelab).

## Contrato de pareamento (v2)

O app Android implementa exatamente isto.

**QR** (texto):
```
dita://pair?v=2&name=<nome>&pair=<segredo>&url=<https>&url=<...>&fp=<sha256>
```
- `name`: nome do computador, codificado como componente de URL (espaço vira `%20`).
- `pair`: segredo de pareamento, 32 caracteres hex, de uso único, vale 10 min. **O token do relay não vai no QR.**
- `url`: repete, em ordem de preferência: Tailscale (`https://x.y.ts.net:porta`), rede local (`https://192.168.x.y:porta`), URLs próprias. Todas HTTPS.
- `fp`: só quando a rede local está ligada. SHA-256 do DER do certificado folha, hex minúsculo sem `:`. O celular só aceita um host que não seja `*.ts.net` nem tenha certificado público se o certificado do servidor tiver esse fingerprint.

**Fluxo**:
1. Celular: `POST <url>/v1/pair/claim` (sem Bearer), JSON `{"secret": "<pair>", "device": "<nome do aparelho>", "nonce": "<16 hex aleatórios>"}` → `202 {"requestId": "<32 hex>", "code": "482913"}`.
   `code` = `uint32_be(HMAC_SHA256(key = hex_decode(secret), msg = utf8(nonce))[0..4]) % 1_000_000`, com zeros à esquerda (6 dígitos). O celular calcula o mesmo e aborta se for diferente.
   Vetor de teste: secret `00112233445566778899aabbccddeeff`, nonce `0123456789abcdef` → `625877`.
2. Desktop: mostra "‘<device>’ quer conectar, código 625 877" com **Aprovar** / **Recusar**.
3. Celular: `GET <url>/v1/pair/claim/<requestId>?secret=<pair>` a cada 1,5 s → `{"status": "pending" | "approved" | "denied" | "expired"}`. Na primeira resposta `approved` vêm também `"token"` (token exclusivo do aparelho, 64 hex) e `"name"`; depois disso, só `{"status":"approved"}`.
4. Depois: `Authorization: Bearer <token do aparelho>` em tudo. `GET /v1/pair` (Bearer) → `{"name", "version", "providers": [...]}` confirma o pareamento.

**Regras**: segredo de uso único (cai após uma aprovação, e os outros pedidos dele viram `denied`); expira em 10 min (`410 secret_expired`); já usado: `410 secret_used`; desconhecido ou substituído por "Gerar novo QR": `404 unknown_secret`; no máximo 5 claims por segredo (`429 too_many_claims`); o pedido expira em 2 min. As rotas de claim são as únicas sem Bearer e têm limite por IP (10 claims e 90 consultas por minuto; atrás do `tailscale serve` vale o `X-Forwarded-For`). O relay aceita vários tokens (um por aparelho, guarda só o hash) e continua aceitando o token mestre.

**API local do desktop** (só de `127.0.0.1`, sem cabeçalhos de proxy, com o token mestre; pela rede responde 403): `POST /v1/admin/pair/secret`, `GET /v1/admin/pair/requests`, `POST /v1/admin/pair/requests/<id>/approve|deny`, `GET /v1/admin/devices`, `DELETE /v1/admin/devices/<id>`.

## Perfil do teclado (sincronizado)

- `GET /v1/profile` (Bearer) → `{"version": <int>, "updatedAt": <epoch ms>, "profile": {...}}` (`{"version":0,"updatedAt":0,"profile":{}}` se vazio).
- `PUT /v1/profile` (Bearer), corpo `{"baseVersion": <int>, "updatedAt": <epoch ms>, "profile": {...}}` → `200` com a versão nova; `409` com o estado atual (`version`, `updatedAt`, `profile`) se `baseVersion` não for a versão atual: o cliente refaz o merge e tenta de novo. Até 256 KB (`413`). Campos conhecidos com tipo errado: `400`; campos desconhecidos passam.
- `GET /v1/profile/events` (Bearer): SSE, `event: profile` com o estado atual ao conectar e a cada versão nova.
- Campos (todos opcionais): `theme {mode: SYSTEM|LIGHT|DARK, accent, base, key?, finish, presetId?}`, `customThemes [{id, name, mode, accent, base, key?, finish}]`, `language`, `postprocess`, `dictionary`, `defaultProvider`, `enabledProviders`, `openIn: KEYS|VOICE|LAST`, `glide`, `haptics`, `learn`, `toggleRight`, `kbSize: COMPACT|NORMAL|TALL`, `numberRow`, `lightMotion` (luz segue o movimento do celular), `lightAngle` (inteiro 0 a 359, graus horários a partir do topo; 315 = de cima à esquerda).
- `finish`: a lista e os rótulos ficam em `shared/themes.json` (`finishes`, `finishLabels`): FLAT, LEATHER, LEATHER_GLOSS, FABRIC, MATTE, ACRYLIC, METAL_BRUSHED, METAL_POLISHED, METAL_MATTE, GLASS_FROSTED, GLASS. O relay aceita qualquer nome no formato `[A-Z_]`, para versões novas do app não quebrarem a sincronização.

No desktop, o merge de conflito mantém os campos alterados aqui por cima do que veio do celular.

## Desenvolvimento

```bash
cd relay && npm install            # o app empacota relay/src e relay/node_modules/ws
cd ../desktop && npm install
npm run tauri dev                  # janela com recarga
npm run tauri build                # macOS: .app e .dmg em src-tauri/target/release/bundle/
npm test                           # testes Rust (cargo test)
node --test src/theme.test.ts      # derivação de cores do tema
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
- O ícone da bandeja é o ícone colorido do app (não um ícone monocromático de modelo).
