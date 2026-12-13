# Dita

![Dita](docs/brand/dita-feature.png)

Teclado Android completo (teclas com deslizar para digitar, emojis e figurinhas) com ditado que transcreve **pelas assinaturas que você já paga** (ChatGPT/Codex, Claude, Gemini) em vez de chaves de API pagas, mais um modelo local gratuito. Feito para ditar em pt-BR misturando termos técnicos em inglês (plugin, fork, merge, deploy, PR, nightly).

```
Android (IME) ──HTTPS tailnet──▶ voice-relay (homelab) ──▶ ChatGPT / Claude / Gemini / Qwen3 local
  grava WAV 16 kHz no aparelho   credenciais ficam aqui      áudio em memória, nada em disco
  (guardado até virar texto)
```

- `desktop/`: Dita Desktop (Tauri), roda o relay no seu computador e pareia o celular por QR.
- `relay/`: serviço Node/TypeScript no homelab. O núcleo dos providers (`relay/src/core/`) é isolado e reutilizável (ver "Plugin do T3 Code").
- `android/`: app Kotlin + Jetpack Compose (minSdk 31, target 36).
- `dist/dita-0.12.0.apk` é o instalador que permite parear pelo QR do Dita Desktop. O instalador pessoal `dist/dita-0.12.0-pessoal.apk` já inclui a URL e o token do relay do dono.
- `docs/brand/`: ícone (SVG e PNG 512) e imagem de divulgação.

## Providers: o que cada um usa

| Botão | Como funciona | Credencial | Estado |
|---|---|---|---|
| **GPT** | `POST https://chatgpt.com/backend-api/transcribe` (multipart, mesmo endpoint do ditado do Codex/ChatGPT Desktop) | `~/.codex/auth.json` (login ChatGPT do Codex) | ✅ testado, ~0,8 s para 5 s de áudio |
| **Claude** | WebSocket `wss://api.anthropic.com/api/ws/speech_to_text/voice_stream` (o mesmo do `/voice` do Claude Code), PCM16 16 kHz, dicionário via `x-config-keyterms` | `~/.claude/.credentials.json` (login claude.ai, plano Max) | ✅ testado, ~2 s; o melhor com termos em inglês |
| **Gemini** | API pública do AI Studio, `generateContent` com áudio inline | `GEMINI_API_KEY` (chave **gratuita** do AI Studio) | ⏳ pronto, falta criar a chave |
| **Local** | transcribe.cpp (pacote npm `transcribe-cpp`, Vulkan) com o modelo Qwen3-ASR 1.7B do T3, só leitura | nenhuma | ✅ testado; ~7 a 17 s a frio, ~1,5 s quente |

**Pós-processamento** (opcional, chave no app): passada curta com `gpt-6-luna` (raciocínio low) pelo endpoint `chatgpt.com/backend-api/codex/responses`, usando o mesmo login do Codex. Corrige termos trocados (ex.: "nibcli" → "nightly") e aplica o dicionário. Soma 1 a 2 s. Se falhar, demorar mais de 10 s ou devolver algo muito diferente, o relay mantém o texto cru.

**Dicionário**: no app (e em `VOICE_DICTIONARY` no servidor). Uma linha por termo (`deploy`) ou correção fixa (`login => plugin`). Os termos vão como dica para Claude (keyterms), Gemini (prompt), local (vocabulary) e pós-processamento; as correções são aplicadas sempre, sem custo.

### Vários computadores (Mac Mini, homelab…)
Pareie o celular com cada computador que roda o relay (Dita Desktop no Mac Mini, o relay do homelab). O escolhido em Ajustes → Computador é o preferido; os outros entram na ordem da lista. Enquanto você fala, o app pergunta a todos (`/v1/providers`, 3 s) quem está no ar e com login para o provider ativo; ao enviar, tenta o primeiro disponível e, se ele falhar (sem rede, 401/403/404/429/5xx, por exemplo sem login do Codex), passa para o próximo. Quem falhou vai para o fim da fila por 30 s (60 s se só o provider falhou), mas ainda é tentado por último. Erros do pedido (400, 413) não trocam de computador. A chave "Trocar de computador se falhar" desliga isso.

### Renovação dos logins (sem quebrar os CLIs do homelab)
O relay **só lê** os arquivos de credenciais. Quando precisa renovar, quem renova é o próprio CLI:
- **Codex**: se faltar menos de 6 h para expirar, ou em HTTP 401, o relay roda `codex app-server` e chama `account/read` com `refreshToken: true`. O Codex renova e grava o `auth.json` do jeito dele. Testado: o Codex continuou logado.
- **Claude**: se faltar menos de 5 min, ou em 401, o relay roda `claude -p "Responda apenas: ok" --model haiku --max-turns 1 --no-session-persistence` (chamada mínima), e o Claude Code renova com o lock dele. O refresh token do Claude rotaciona, por isso o relay nunca renova sozinho.

### O que não foi possível e por quê
- **Gemini CLI (login Google do Mac)**: testado em 21/11/2026; o Google respondeu "This client is no longer supported for Gemini Code Assist for individuals… migrate to Antigravity". Não existe chave do AI Studio no Mac nem no homelab.
- **Gemini pela assinatura Google (Antigravity)**: o Gemini CLI do homelab não está logado. O Antigravity está, mas a interface ACP dele declara `audio: false` (não aceita áudio). Usar o token OAuth dele por fora significaria imitar o cliente oficial contra a API interna `cloudcode-pa`. O Google já suspendeu contas por usar tokens do Antigravity em ferramentas de terceiros, então não vale o risco para a conta principal. Por isso, chave gratuita do AI Studio.
- **Claude** funcionou, ao contrário do esperado: o Claude Code tem ditado próprio pela assinatura.

## Privacidade
- **No celular, o ditado fica salvo até virar texto.** A gravação é escrita em disco enquanto você fala (`filesDir/pending-audio`, privado do app, fora de backup e transferência) e só é apagada depois que o texto entra no campo. Se a rede ou a Tailscale falharem, se você trocar de app, de teclado ou de campo, o áudio continua lá: o teclado de voz mostra "N áudios não enviados", tocar reenvia (do mais antigo para o mais novo) e a lixeira descarta (dois toques). Limite de 30 áudios ou 14 dias. Cancelar (X) durante a gravação descarta de propósito.
- O relay não grava áudio: decodifica em memória (ffmpeg só por pipes, quando o formato não é WAV 16 kHz) e descarta. O log registra provider, duração e tempo, nunca o texto.
- Figurinhas: a mídia fica só numa pasta temporária própria (no `/tmp` privado do serviço) durante a conversão e é apagada ao responder, com sucesso ou erro.
- O áudio sai para o provider escolhido: OpenAI (GPT e pós-processamento, que só recebe texto), Anthropic (Claude), Google (Gemini). **Local** não sai do homelab.
- A resposta do ChatGPT inclui `asset_ttl: 30d`: a OpenAI guarda o áudio do lado dela por até 30 dias. Para algo sensível, use **Local**.
- O token do relay fica no app em armazenamento privado, com backup e transferência entre aparelhos desligados.

## Relay (homelab)

- Código: `~/.local/share/voice-relay/app`
- Config e segredos: `~/.config/voice-relay/env` (chmod 600)
- Serviço systemd de usuário: `voice-relay.service`, escuta em `127.0.0.1:3140`
- Exposto só na tailnet: `https://homelab.sua-tailnet.ts.net:8460` (`tailscale serve`, sem porta na LAN e sem mexer no ufw)

```bash
# instalar/atualizar (do Mac, na raiz do repo)
rsync -a --delete --exclude node_modules --exclude test relay/ homelab:.local/share/voice-relay/app/
ssh homelab 'bash ~/.local/share/voice-relay/app/deploy/install.sh 8460'

# reiniciar / status / logs
ssh homelab 'systemctl --user restart voice-relay'
ssh homelab 'systemctl --user status voice-relay'
ssh homelab 'journalctl --user -u voice-relay -f'

# ver o token (para colar no app)
ssh homelab 'grep ^VOICE_RELAY_TOKEN= ~/.config/voice-relay/env | cut -d= -f2'

# trocar o token
ssh homelab 'sed -i "s/^VOICE_RELAY_TOKEN=.*/VOICE_RELAY_TOKEN=$(openssl rand -hex 24)/" ~/.config/voice-relay/env && systemctl --user restart voice-relay'
# depois cole o novo token no app (Configurações > Token)

# ativar o Gemini: crie a chave em https://aistudio.google.com/apikey e então
ssh homelab 'sed -i "s/^GEMINI_API_KEY=.*/GEMINI_API_KEY=SUA_CHAVE/" ~/.config/voice-relay/env && systemctl --user restart voice-relay'

# teste real de todos os providers (com e sem pós-processamento)
ssh homelab 'cd ~/.local/share/voice-relay/app && set -a && . ~/.config/voice-relay/env && set +a && node scripts/smoke.ts /caminho/audio.wav'
```

Variáveis em `env`: `VOICE_RELAY_TOKEN`, `VOICE_RELAY_PORT`, `VOICE_CODEX_HOME` (padrão `~/.codex`; o shell do homelab usa `~/.codex-profiles/work`, mesma conta), `VOICE_CLAUDE_CONFIG_DIR`, `LOCAL_MODEL_PATH`, `VOICE_DEFAULT_LANGUAGE`, `VOICE_DICTIONARY`, `VOICE_POSTPROCESS` (`off` desliga no servidor), `VOICE_POSTPROCESS_MODEL`, `VOICE_DISABLED_PROVIDERS`, `GEMINI_API_KEY`, `GEMINI_MODEL`, `VOICE_FFMPEG_BIN` (ffmpeg das figurinhas; precisa de `libwebp`), `VOICE_RELAY_NAME` (nome em `/v1/pair`), `VOICE_RELAY_DEVICES_FILE` (aparelhos pareados, só hashes), `VOICE_RELAY_PROFILE_FILE` (perfil do teclado), `VOICE_RELAY_TLS_CERT`/`VOICE_RELAY_TLS_KEY`/`VOICE_RELAY_TLS_PORT`/`VOICE_RELAY_TLS_HOST` (HTTPS na rede local, padrão `0.0.0.0:3141`; o HTTP continua em `127.0.0.1`), `VOICE_RELAY_SEARCH` (`off` desliga `/v1/search`), `VOICE_YTDLP_BIN` (yt-dlp da busca; padrão `~/.local/bin/yt-dlp` se existir, senão `yt-dlp` no PATH), `VOICE_SPOTIFY_CLIENT_ID`/`VOICE_SPOTIFY_CLIENT_SECRET` (app do Spotify for Developers; sem as duas, a busca no Spotify responde `spotify_off`).

### API
- `GET /healthz`
- `GET /v1/providers` → estado de cada provider (com `Authorization: Bearer <token>`)
- `GET /v1/pair` → `{ name, version, providers }` (Bearer; confirma o pareamento). `POST /v1/pair/claim`, `GET /v1/pair/claim/<id>` (segredo no header `X-Pair-Secret`; `?secret=` continua aceito para apps antigos) e `POST /v1/pair/claim/<id>/ack` são o pareamento por QR, sem Bearer e com limite por IP (atrás do `tailscale serve`, vale o último salto do `X-Forwarded-For`) (ver "App de desktop e pareamento"). Tokens aceitos: o mestre (`VOICE_RELAY_TOKEN`) e os de cada aparelho pareado.
- `GET /v1/profile`, `PUT /v1/profile` (`{baseVersion, updatedAt, profile}`; 409 com o atual se a versão mudou; até 256 KB) e `GET /v1/profile/events` (SSE): tema e preferências do teclado, sincronizados entre celular e desktop.
- `POST /v1/transcribe?provider=chatgpt|claude|gemini|local&language=pt-BR&postprocess=0|1`: corpo é o áudio (WAV 16 kHz mono de preferência; outros formatos passam por ffmpeg); header opcional `X-Voice-Dictionary` (base64 do dicionário em UTF-8). Resposta: `{ text, raw, provider, language, postprocessed, audioMs, elapsedMs }`. Com `provider=local` o relay ignora `postprocess=1` (o texto do motor local nunca vai para a correção na nuvem).
- `GET /v1/rewrite/models?agent=ollama` lista modelos do provedor. `POST /v1/rewrite` recebe `text`, `agent`, `tone` e, opcionalmente, `model`. Ambas as rotas usam o token do relay. [Contrato e provedores de reescrita](docs/reescrita.md)
- `POST /v1/sticker?start=0&duration=5`: corpo é uma imagem (png, jpeg, webp, gif) ou vídeo curto (mp4, webm, mov), até 25 MB; o formato vem dos bytes (o `Content-Type` só ajuda). Devolve figurinha do WhatsApp em `image/webp`: 512x512 com fundo transparente, estática < 100 KB, ou animada (GIF com vários quadros ou vídeo) < 500 KB, até 10 s e 15 fps, em loop. `start`/`duration` (segundos, `duration` ≤ 10) escolhem o trecho. Se não couber, o relay baixa qualidade, fps e duração; se mesmo assim passar, responde 422. Headers `X-Sticker-Animated: 1|0` e `X-Sticker-Bytes`. A mídia passa por uma pasta temporária apagada ao responder.
- `GET /v1/search?source=youtube|ytmusic|spotify&q=<texto>&limit=<1..10, padrão 8>` (Bearer): busca do atalho **Buscar** do teclado. Resposta: `{ results: [{ title, subtitle, url, thumb?, durationS? }] }`. YouTube e YouTube Music passam pelo `yt-dlp` (sem shell, no máximo 3 ao mesmo tempo, 15 s cada); o Spotify usa a Web API com Client Credentials e só funciona com as chaves configuradas. Erros: 400 `invalid_search` (texto vazio, com mais de 200 caracteres ou fonte desconhecida), 404 `spotify_off` (Spotify sem chaves), 502 `search_failed` (falha ou tempo esgotado). Privacidade: o texto da busca vai para o YouTube ou para o Spotify; o relay não grava nada em disco, só guarda os resultados em memória por 10 minutos (até 200 buscas), e o log registra apenas a fonte e o tempo, nunca o texto.

### Servidor de reescrita

No Desktop, abra **Rede → Reescrita de mensagens** e escolha o provedor e um modelo do catálogo. No Android, ative **Configurações → Teclado → Reescrita**. No teclado, você pode mudar o modelo e o tom antes de aplicar a sugestão. As preferências do servidor ficam em `writing.json`. [Configuração, ACP, APIs e arquivo de exemplo](docs/reescrita.md)

No homelab, ajuste as variáveis em `~/.config/voice-relay/env` e execute `systemctl --user restart voice-relay`. Use os seguintes valores conforme a instalação.

| Variável | Valor |
|---|---|
| `DITA_REWRITE_ENABLED` | `off` desativa a reescrita para todos os clientes do relay. O padrão é ligado. |
| `DITA_OLLAMA_URL` | Endereço do Ollama visto pelo relay. Padrão `http://127.0.0.1:11434`. Também aceita um servidor na LAN. |
| `DITA_OLLAMA_MODEL` | Nome de um modelo instalado. Padrão `gemma3:4b`. |
| `DITA_REWRITE_API_BASE` | URL base da API compatível com Chat Completions, incluindo o prefixo da versão, como `https://api.example.com/v1`. |
| `DITA_REWRITE_API_MODEL` | Identificador do modelo nesse provedor. |
| `DITA_REWRITE_API_KEY` | Chave Bearer do provedor, se exigida. Guarde no arquivo privado do relay. |

### Desenvolvimento
```bash
cd relay && npm install && npm test && npm run typecheck   # Node ≥ 22.18, roda .ts direto (type stripping)
```

### Plugin do T3 Code
O núcleo não depende do servidor:
```ts
import { createVoiceCore } from './relay/src/core/index.ts';
import { createHttpHandler } from './relay/src/core/http.ts';
const core = createVoiceCore({ geminiApiKey, localModelPath /* ... */ });
const handler = createHttpHandler(core, { token, basePath: '/voice' }); // (req, res) => Promise<boolean>
// host.http.register(...) → encaminhar para handler(req, res); ou chamar core.transcribe() direto.
```
Ainda não liguei ao SDK de plugins do T3, porque a assinatura exata de `host.http.register` precisa ser conferida. O handler segue o formato `node:http` e devolve `false` quando a rota não é dele.

## App de desktop e pareamento

`desktop/` é o **Dita Desktop** (Tauri v2): roda o relay no seu Mac, Windows ou Linux com as contas de IA já logadas ali (Codex/ChatGPT, Claude Code), sem homelab. Telas: Início (relay e contas), Rede, Tailscale, Parear celular, Teclado (tema e preferências sincronizados com o celular) e Logs. Detalhes, build e limitações em [`desktop/README.md`](desktop/README.md).

**Conexão** (pode ligar mais de uma; tudo HTTPS): Tailscale (`tailscale serve` → `https://<máquina>.<tailnet>.ts.net:8460`, recomendado), rede local (HTTPS no IP do Wi-Fi com certificado próprio que o celular fixa pelo SHA-256) e URL própria (seu proxy reverso).

**Pareamento v2** (o QR não leva o token do relay):
1. O QR traz `dita://pair?v=2&name=<nome>&pair=<segredo 32 hex, uso único, 10 min>&url=<https>&url=<...>&fp=<sha256 do certificado da rede local, opcional>`. As URLs vêm em ordem: Tailscale, rede local, próprias.
2. O celular faz `POST <url>/v1/pair/claim` `{"secret","device","nonce"}` → `{"requestId","code"}`. O código de 6 dígitos é `uint32_be(HMAC_SHA256(hex(secret), nonce)[0..4]) % 1000000` e aparece nos dois lados.
3. No computador: "‘Galaxy S24’ quer conectar, código 482 913" → **Aprovar** / **Recusar**.
4. O celular consulta `GET <url>/v1/pair/claim/<requestId>` com o segredo no header `X-Pair-Secret: <pair>` (o relay ainda aceita `?secret=<pair>` dos apps antigos); aprovado, recebe o **token do aparelho**, e passa a usar `Authorization: Bearer <token>`. Se a resposta se perder, o mesmo pedido recebe o mesmo token de novo por até 60 s depois da primeira entrega; ao guardar o token, o celular chama `POST <url>/v1/pair/claim/<requestId>/ack` (mesmo header) e o relay apaga a cópia. `GET /v1/pair` confirma.
5. Certificado: endereço da rede local (IP privado, `.local`, link-local, CGNAT) só vale com o certificado do `fp`; Tailscale (`*.ts.net`) e URL própria usam a cadeia do sistema e o nome do host, sem pino.

Revogar um aparelho só responde 200 depois de gravar o `devices.json` (gravação atômica); se o disco falhar, responde 500 e o aparelho continua valendo.

Cada aparelho tem token próprio (o relay guarda só o hash) e pode ser revogado na tela Parear. O token mestre continua valendo (o homelab segue igual). O contrato completo, com códigos de erro e o vetor de teste do código, está em `desktop/README.md`.

### Uma área de transferência para a rede

No Android, abra **Configurações → Computador**. Escolha o Mac ou o homelab em **Servidor de ditado e reescrita**. Em **Servidor da área de transferência**, escolha um deles ou **Usar o mesmo do ditado**. O pareamento por QR e a opção **Endereço e token** guardam cada computador com suas próprias credenciais. O APK pessoal deste S24+ inclui também o homelab. A instalação distribuível começa pelo pareamento.

No Dita Desktop, abra **Área de transferência → Servidor da área de transferência**. Escolha o mesmo servidor nos aparelhos que devem trocar texto. O homelab ligado continuamente permite que os demais troquem itens mesmo quando o Mac está desligado. Na opção **Vincular este servidor a outro**, um vínculo em um dos computadores distribui texto nos dois sentidos. O homelab está vinculado ao Mac, de modo que clientes desses dois servidores participam da mesma rede. Durante uma interrupção, cada servidor continua localmente. Na reconexão prevalece a cópia mais recente ainda válida. Cada item fica na memória dele por até 10 minutos, com limite de 20 itens.

Mac e Linux enviam e recebem o texto da área de transferência gráfica automaticamente enquanto o Dita Desktop está em execução. No Android, **Configurações → Computador → Sincronizar ao copiar** liga a troca automática com o Dita como teclado padrão, inclusive com o teclado recolhido enquanto o Android mantém o serviço do teclado ativo. A edição pessoal do S24+ vem com a opção ligada. Nos demais aparelhos ela é opcional. Com a opção desligada, os textos recebidos ficam em **Copiados** ao abrir o teclado e o envio é manual. Itens marcados como sensíveis ficam fora do envio automático. Para ver os avisos fora do teclado, permita as notificações do Dita. No Mac, use **Área de transferência → Testar aviso** para conferir o banner sem copiar texto. No Linux, gerenciadores de senhas podem copiar conteúdo sem um sinal que o Dita consiga reconhecer. O interruptor da tela **Área de transferência** pausa o compartilhamento.

O instalador Ubuntu/Debian x86-64 fica em `dist/dita-desktop-0.3.4-amd64.deb`. Instale com `sudo apt install ./dist/dita-desktop-0.3.4-amd64.deb`. O pacote inclui o cliente de terminal `dita-clip`. Em um Raspberry Pi sem sessão gráfica, copie o script `desktop/linux/dita-clip` para `~/.local/bin`, execute `dita-clip configure https://servidor:porta` e informe a chave quando solicitado. Para enviar, use `printf %s 'texto' | dita-clip copy`. Para receber, use `dita-clip paste`. O cliente guarda apenas endereço, identificação e chave em `~/.config/dita-clip/config.json` com permissão 0600.

No homelab, o serviço `voice-relay.service` atende antes do login gráfico e continua ativo depois de fechar a janela. O Desktop abre junto com a sessão GNOME. Reinicie o serviço com `systemctl --user restart voice-relay`. A configuração local da janela e do serviço fica em `~/.config/dev.barreto.dita.desktop/config.json`, que contém chaves privadas. O serviço preserva os arquivos de aparelhos e perfil definidos em `~/.config/voice-relay/env`.

## App Android (Dita)

**Identidade.** Nome: **Dita** (de "ditado"; também é o imperativo "dita!"). O ícone é um cursor de texto âmbar de onde saem duas ondas de voz; juntos formam um D. Paleta "tinta e sinal": azul-marinho de tinta (`#14213D`) e o âmbar da luz de "no ar" (`#FFB224`), que acende quando você fala. Títulos em Bricolage Grotesque (OFL), o resto na fonte do sistema. Arquivos em `docs/brand/`.

### Dita em uso

![Teclado Dita aberto sob o campo com a frase Dita em teste e sugestões para a última palavra.](docs/screenshots/teclado-android-em-uso.png)

As teclas do Dita inseriram “Dita em teste” no campo de teste do próprio app.

![Área de transferência com uma legenda enviada e a frase reconhecida pelo motor local no cartão de recebidos.](docs/screenshots/desktop-transcricao-e-copia.png)

O relay transcreveu áudio sintético em português. Um cliente de teste enviou o resultado ao clipboard compartilhado. O Desktop também enviou uma segunda frase copiada na sessão gráfica.

Veja também [os temas e os atalhos no Desktop](desktop/README.md#o-desktop-em-uso) e [como reproduzir as capturas](docs/screenshots/README.md).

### Emojis e atalhos no campo de texto

![O emoji sorridente aparece após Dita em teste no campo e na seção Recentes do teclado.](docs/screenshots/android-inserir-emoji.png)

Um toque na primeira carinha inseriu o emoji no campo em foco e o acrescentou aos recentes.

![Grade de atalhos em modo de organização, com Buscar na primeira posição, seguido de Colar e Copiados.](docs/screenshots/android-organizar-atalhos.png)

Na grade do teclado, Buscar foi movido da segunda linha para a primeira posição usando Organizar.

### Uso
- **Teclas**: linha de números no topo; segure um número para o símbolo do canto (`2` → `@`, `3` → `#`…). Segure uma vogal para acentos (á ã à â), o `c` para ç, o `.` para `? ! , : ; …`, a `,` para `@ # ; :`. Dois espaços viram ". ". Maiúscula automática no início de frase; toque duplo no shift trava. Arraste na barra de espaço para mover o cursor; segure o espaço para trocar de teclado.
- **Deslizar para digitar**: passe o dedo pelas letras sem soltar. O espaço entra sozinho; as outras opções aparecem na barra e trocam a palavra com um toque. Funciona com palavras em português, inglês do dia a dia e os termos do dicionário.
- **Correção automática** vem ligada em **Configurações → Teclado → Digitação**. Espaço, pontuação e Enter corrigem acentos frequentes e erros com uma alternativa clara. Toque em apagar logo depois do espaço ou da pontuação para recuperar a grafia digitada. O cálculo acontece no celular.
- **Sugestões** na barra conforme você digita (`nao` → "não"), e um **emoji sugerido** quando a palavra tem um (`pizza` → 🍕, `kkk` → 😂).
- **Aprende com o uso**: palavras que você digita, desliza, escolhe ou dita sobem nas sugestões e no deslizar; palavras novas (nomes, gírias, termos) passam a ser sugeridas depois de usadas duas vezes, com a grafia que você usou (`GitHub`). Fica só no aparelho (`files/learned.tsv`); dá para desligar ou apagar em Configurações > Teclado.
- **Ditado**: o microfone da barra abre o ditado já ouvindo; o disco "voa" da barra para o centro. Toque para terminar, ou segure para falar e solte para enviar. Chips trocam o motor (GPT · Claude · Local). **⌨** volta às teclas (segure: outros teclados), **↶** desfaz o último ditado, **␣**, **⌫** e **↵** ficam à mão.
- **Tamanho**: o teclado ocupa só a parte de baixo e nunca entra em tela cheia (nem deitado). Altura normal ≈ 276 dp + barra de navegação, cerca de um terço da tela do S24; nunca passa de 42% da altura em pé e 50% deitado. Em Configurações > Teclado: altura **Compacta / Normal / Alta** e **Linha de números** (desligada, os números vão para o segurar da linha qwerty e o teclado fica uma linha mais baixo). Ditado e emojis usam a mesma altura das teclas.
- **Lado do botão**: por padrão o microfone (nas teclas) e o ⌨ (no ditado) ficam à **direita**, e a engrenagem à esquerda. Para canhotos: Configurações > Teclado > "Microfone à direita".
- **Emojis**: tecla 🙂 ao lado do `?123`. Recentes, 9 categorias, tons de pele (segure, ponto no canto indica), e **busca em português** pelas palavras-chave do Unicode CLDR (`coração`, `valeu`, `kkk`).
- **Figurinhas**: aba ao lado de Emojis. Toque para enviar: no WhatsApp entra como figurinha de verdade (`image/webp.wasticker` via `commitContent`); em outros apps, como imagem.
- **Atalhos**: o botão de grade na barra (ao lado da engrenagem) abre um painel na mesma altura das teclas: Colar, Copiados, Copiar, Recortar, Selecionar tudo, Desfazer/Refazer (Ctrl+Z / Ctrl+Shift+Z), Cursor (setas, início/fim, seleção com as setas), Câmera, Galeria, Ler texto, Ler QR, Ditar, Emojis, Figurinhas, Bitwarden, Trocar teclado e Configurações. Até 4 ficam fixados na barra quando não há palavras sugeridas; logo depois de copiar, um chip **Colar** com a prévia aparece por 2 minutos. Na própria grade, toque em **Organizar**. Segure e arraste um atalho ou toque nele, role a grade e toque na posição de destino. **Pronto** volta ao uso normal. Em Configurações > Atalhos: ligar/desligar, arrastar para reordenar (TalkBack: "Mover para cima/baixo"), fixar na barra. Sincroniza com o Desktop como `shortcuts: {enabled, pinned}`.
  - **Reescrever** usa a seleção ou a mensagem inteira. Escolha **Profissional**, **Casual**, **Direto** ou **Gentil**. **Gerar** envia o trecho ao agente escolhido pelo relay. **Aplicar** substitui o trecho depois da revisão. **Cancelar** preserva o original.
  - **Buscar** (lupa com globo): busca digitada com as próprias teclas, em três abas, e cola o link no campo. Durante a digitação, a área de resultados mantém a altura e o texto da consulta rola até o cursor. Tocar num resultado cola o link (✓ e vibração); o ↗ abre no app; na sugestão do Google, ↖ refina a busca. Com texto selecionado, a busca já começa com ele.
    - *Google*: sugestões abertas do Google; o link é o da pesquisa.
    - *YouTube*: vídeos pelo relay (`/v1/search`, yt-dlp no computador), com miniatura, canal e duração. Sem o computador pareado, oferece o link da busca no YouTube.
    - *Música*: catálogo da Apple (iTunes Search, Brasil), sem chave, com capa, artista e duração. O link sai no serviço marcado (o último fica guardado): Spotify (pela chave do Spotify no relay; sem ela, o link da busca no Spotify), YouTube Music e YouTube (relay), Apple Music (direto) e Deezer (API aberta).
    - Privacidade: o que você digita na busca vai para o serviço da aba (Google, Apple, e YouTube/Spotify pelo relay); a digitação comum e a correção automática são locais.
  - **Copiados**: o que foi copiado na última hora, só no aparelho (memória; os fixados num arquivo privado). Nunca guarda o que o app marcou como sensível (`EXTRA_IS_SENSITIVE`, ex.: Bitwarden) nem o que foi copiado com um campo de senha ou anônimo em foco. Nunca vai para o perfil sincronizado.
  - **Câmera e Galeria**: o app de câmera do sistema tira a foto (o Dita não pede a permissão da câmera) e ela entra no campo de origem por `commitContent` quando a conversa volta; se o app não aceita imagem pelo teclado, o atalho fica apagado e avisa. A foto temporária (`cache/capture`) é apagada 10 minutos depois do envio.
  - **Ler texto**: foto → ML Kit Text Recognition no aparelho → revisar → inserir; a foto é apagada logo após a leitura. **Ler QR** usa o leitor do Google Play services.
  - Em campos de senha não aparecem câmera, galeria, leitores, copiados, copiar nem recortar (colar simples fica).

### Figurinhas (Configurações > Figurinhas)
- **De uma foto**: recorte automático do fundo (ML Kit Subject Segmentation, no aparelho; o módulo é baixado pelo Google Play services na primeira vez), legenda com contorno e o emoji que ela representa.
- **De GIF ou vídeo**: o app manda o arquivo ao relay, que converte com ffmpeg (`POST /v1/sticker`) para WebP animado 512×512, até 10 s, dentro dos 500 KB do WhatsApp, e apaga tudo ao responder.
- **Baixar pacotes** de fontes abertas, sem conta nem chave. Todo pacote abre numa **prévia** com as figurinhas já baixadas para a tela: toque tira ou põe uma, segure para ver grande (em movimento, se for animada), e só as escolhidas são gravadas (os bytes da prévia são reaproveitados, nada é baixado duas vezes).
  - *Comunidade do Signal* (signalstickers.org): mais de 8 mil pacotes, com capa na lista e busca por título e tag. Cada pacote vem cifrado na CDN do Signal; o app decifra com a chave do próprio link (HKDF + AES-CBC + HMAC). Cada pacote tem a licença do autor.
  - *Brasileiras*: os pacotes do catálogo do Signal marcados como brasileiros (tags `brasil`, `português`, `br`… ou 🇧🇷 no título).
  - *Emojis animados do Google* (Noto Animated Emoji, CC BY 4.0), *Emojis 3D da Microsoft* (Fluent Emoji, MIT) e *OpenMoji* (CC BY-SA 4.0): pacotes por categoria, em partes de até 30 (limite do WhatsApp), e **busca em português** que monta um pacote com o que achar (`gato`, `festa`, `coração`). A ligação emoji → arquivo de cada fonte está em `assets/emoji_sources.tsv`, gerado por `scripts/gen_emoji_sources.py` (o Fluent fica fixado num commit).
  - *Link de pacote*: cole um `signal.art/addstickers/#pack_id=…&pack_key=…` e veja a prévia.
- **Adicionar ao WhatsApp**: botão em cada pacote com 3 ou mais figurinhas. Usa o contrato oficial dos apps de figurinhas do WhatsApp (ContentProvider `dev.barreto.voicekeyboard.stickercontentprovider`). Estáticas e animadas ficam em pacotes separados, como o WhatsApp exige.

### Campos sensíveis e ditado
- Senha (inclusive `VISIBLE_PASSWORD`, que apps usam para "mostrar senha", códigos de verificação e chaves) e PIN contam como secretos: sem ditado, sem aprender, sem sugestões, sem emoji e sem o balão de prévia das teclas. Focar um campo desses cancela a gravação ou a transcrição em andamento.
- O ditado fica preso ao campo em que começou: se o foco muda de campo (ou o campo termina) antes do texto chegar, o resultado é descartado em vez de cair em outro lugar.
- Teclado numérico: separador decimal do idioma do aparelho (pt-BR: vírgula; o outro no segurar) só em campo decimal, `-` só em campo com sinal, sem espaço em número e PIN; data e hora só com os próprios separadores.

### Acesso às configurações
O Dita pede a biometria forte ou o PIN, padrão ou senha do Android ao abrir as configurações e ao voltar depois de sair da tela. Links de tema aguardam essa confirmação. Em um aparelho sem bloqueio de tela, cadastre uma credencial no Android para acessar os ajustes. O teclado continua disponível durante a digitação.

### Senhas (Bitwarden)
O Dita mostra os logins do Bitwarden na barra do teclado, como o Gboard. O teclado **nunca lê nem guarda senhas**: usa a API de sugestões em linha do Android 11+ (`onCreateInlineSuggestionsRequest`), e cada chip é uma janela desenhada pelo sistema com as cores das teclas do tema. Tocar num chip preenche o campo direto pelo Android.
- **Configurações > Senhas** mostra o estado ao vivo (Bitwarden instalado? é o serviço de preenchimento?) e os passos com botões: instalar, entrar na conta, usar como preenchimento automático e mostrar no teclado.
- **Preenchimento automático**: no Bitwarden, Configurações > Preenchimento automático > ligar *Serviços de preenchimento automático* (abre o diálogo do sistema; nenhum app pode escolher outro como padrão). Ou pelo Android (One UI): Configurações > Gerenciamento geral > Senhas, chaves de acesso e preenchimento automático > Serviço preferido > Bitwarden.
- Para ver os logins na barra, no Bitwarden abra **Configurações → Preenchimento automático → Exibir sugestões de preenchimento automático → Embutida (aparece no teclado)**. No Dita, ative **Configurações → Senhas → Sugestões de login**.
- Para usar a digital, no Bitwarden abra **Configurações → Segurança da conta → Desbloquear com biometria** e confirme sua digital. Em **Ação do limite de tempo da sessão**, escolha **Bloquear**. Você pode manter o intervalo que já usa. Se a sessão for encerrada, é preciso entrar na conta novamente. [Biometria no Bitwarden](https://bitwarden.com/help/biometrics/) · [Bloqueio da sessão](https://bitwarden.com/help/vault-timeout/)
- Toque na sugestão do Bitwarden para preencher. Se a barra mostrar **Preencher**, esse botão pede preenchimento ao aplicativo onde você está digitando. Alguns editores ignoram esse pedido. **Abrir cofre**, no painel de atalhos, abre o aplicativo Bitwarden manualmente.
- No Android 14+ o app nem sempre consegue ler qual é o serviço de preenchimento; nesse caso a tela diz que não dá para confirmar daqui, em vez de chutar.

### Build (Mac)
```bash
cd android
export JAVA_HOME=$(mise where java)   # android/mise.toml fixa o JDK 17 (AGP 8.11; o Java 27 do sistema é novo demais)
./gradlew testDebugUnitTest assembleRelease   # → app/build/outputs/apk/release/app-release.apk (sem URL nem token)
./gradlew assembleRelease -Pdita.personal=true # APK pessoal: embute URL e token de relay.properties
```
O `assembleRelease` falha se `relay.properties` tiver `relayToken` e faltar `-Pdita.personal=true`: um APK de release com token embutido dá acesso ao relay a quem tiver o arquivo. Sem a flag, o release também não leva a URL; a primeira abertura pede o QR (ou endereço e token à mão em Servidor). Builds de debug continuam lendo os dois.
SDK em `/opt/homebrew/share/android-commandlinetools` (`android/local.properties`, fora do git). Assinatura: `~/.config/voice-keyboard/keystore.properties` + `release.jks`, fora do repo (**guarde um backup**: sem ela, atualizações exigem desinstalar). Sem esse arquivo, o build assina com a chave de debug.

Testes na JVM (`app/src/test`): decodificador do deslizar, sugestões, aprendizado, busca de emoji e decifragem de um pacote real do Signal (pulado sem rede).

Dados embutidos em `app/src/main/assets/`:
- `lexicon.txt`: 46 mil palavras com frequência, de FrequencyWords (hermitdave, CC BY-SA 4.0), pt-BR + 10 mil do inglês + termos técnicos.
- `emoji.tsv`: Unicode 16 (`emoji-test.txt`) + nomes e palavras-chave em português do CLDR 46.

### Instalar no S24
Com o S24 conectado e a depuração USB autorizada, execute `adb install -r dist/dita-0.12.0.apk` a partir da raiz do projeto. A assinatura e o identificador `dev.barreto.voicekeyboard` permitem atualizar a instalação e preservar as preferências. Para instalar a edição pessoal no seu próprio aparelho, use `dist/dita-0.12.0-pessoal.apk`. Esse arquivo contém a credencial do seu relay.

### Zero configuração
O build pessoal (`-Pdita.personal=true`) embute a URL e o token do relay, lidos de `~/.config/voice-keyboard/relay.properties` (fora do repo). No celular só falta:
1. Tailscale ligado (mesma tailnet do homelab).
2. Ligar o teclado: Configurações > Gerenciamento geral > Lista de teclados e padrão > ligar **Dita** (o app mostra o passo com o botão **Abrir**) e escolher o Dita como teclado (botão **Escolher**).
3. No primeiro toque no microfone, aceitar a permissão.

O app abre com um painel de estado ("Pronto para ditar" ou os passos que faltam), um campo para experimentar o teclado, e as seções Transcrição, Escrita, Teclado, Figurinhas e Servidor. O relay já vem configurado e só aparece em Servidor, se precisar trocar.
