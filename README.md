# Voice Keyboard

Teclado de voz Android (IME) que transcreve **pelas assinaturas que você já paga** (ChatGPT/Codex, Claude, Gemini) em vez de chaves de API pagas, mais um modelo local gratuito. Feito para ditar em pt-BR misturando termos técnicos em inglês (plugin, fork, merge, deploy, PR, nightly).

```
Android (IME) ──HTTPS tailnet──▶ voice-relay (homelab) ──▶ ChatGPT / Claude / Gemini / Qwen3 local
  grava WAV 16 kHz               credenciais ficam aqui      áudio em memória, nada em disco
```

- `relay/`: serviço Node/TypeScript no homelab. O núcleo dos providers (`relay/src/core/`) é isolado e reutilizável (ver "Plugin do T3 Code").
- `android/`: app Kotlin + Jetpack Compose (minSdk 31, target 36).
- `dist/voice-keyboard-0.2.0.apk`: APK assinado, já configurado (URL e token do relay embutidos).

## Providers: o que cada um usa

| Botão | Como funciona | Credencial | Estado |
|---|---|---|---|
| **GPT** | `POST https://chatgpt.com/backend-api/transcribe` (multipart, mesmo endpoint do ditado do Codex/ChatGPT Desktop) | `~/.codex/auth.json` (login ChatGPT do Codex) | ✅ testado, ~0,8 s para 5 s de áudio |
| **Claude** | WebSocket `wss://api.anthropic.com/api/ws/speech_to_text/voice_stream` (o mesmo do `/voice` do Claude Code), PCM16 16 kHz, dicionário via `x-config-keyterms` | `~/.claude/.credentials.json` (login claude.ai, plano Max) | ✅ testado, ~2 s; o melhor com termos em inglês |
| **Gemini** | API pública do AI Studio, `generateContent` com áudio inline | `GEMINI_API_KEY` (chave **gratuita** do AI Studio) | ⏳ pronto, falta criar a chave |
| **Local** | transcribe.cpp (pacote npm `transcribe-cpp`, Vulkan) com o modelo Qwen3-ASR 1.7B do T3, só leitura | nenhuma | ✅ testado; ~7 a 17 s a frio, ~1,5 s quente |

**Pós-processamento** (opcional, chave no app): passada curta com `gpt-6-luna` (raciocínio low) pelo endpoint `chatgpt.com/backend-api/codex/responses`, usando o mesmo login do Codex. Corrige termos trocados (ex.: "nibcli" → "nightly") e aplica o dicionário. Soma 1 a 2 s. Se falhar, demorar mais de 10 s ou devolver algo muito diferente, o relay mantém o texto cru.

**Dicionário**: no app (e em `VOICE_DICTIONARY` no servidor). Uma linha por termo (`deploy`) ou correção fixa (`login => plugin`). Os termos vão como dica para Claude (keyterms), Gemini (prompt), local (vocabulary) e pós-processamento; as correções são aplicadas sempre, sem custo.

### Renovação dos logins (sem quebrar os CLIs do homelab)
O relay **só lê** os arquivos de credenciais. Quando precisa renovar, quem renova é o próprio CLI:
- **Codex**: se faltar menos de 6 h para expirar, ou em HTTP 401, o relay roda `codex app-server` e chama `account/read` com `refreshToken: true`. O Codex renova e grava o `auth.json` do jeito dele. Testado: o Codex continuou logado.
- **Claude**: se faltar menos de 5 min, ou em 401, o relay roda `claude -p "Responda apenas: ok" --model haiku --max-turns 1 --no-session-persistence` (chamada mínima), e o Claude Code renova com o lock dele. O refresh token do Claude rotaciona, por isso o relay nunca renova sozinho.

### O que não foi possível e por quê
- **Gemini CLI (login Google do Mac)**: testado em 21/11/2026; o Google respondeu "This client is no longer supported for Gemini Code Assist for individuals… migrate to Antigravity". Não existe chave do AI Studio no Mac nem no homelab.
- **Gemini pela assinatura Google (Antigravity)**: o Gemini CLI do homelab não está logado. O Antigravity está, mas a interface ACP dele declara `audio: false` (não aceita áudio). Usar o token OAuth dele por fora significaria imitar o cliente oficial contra a API interna `cloudcode-pa`. O Google já suspendeu contas por usar tokens do Antigravity em ferramentas de terceiros, então não vale o risco para a conta principal. Por isso, chave gratuita do AI Studio.
- **Claude** funcionou, ao contrário do esperado: o Claude Code tem ditado próprio pela assinatura.

## Privacidade
- O relay não grava áudio: decodifica em memória (ffmpeg só por pipes, quando o formato não é WAV 16 kHz) e descarta. O log registra provider, duração e tempo, nunca o texto.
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

Variáveis em `env`: `VOICE_RELAY_TOKEN`, `VOICE_RELAY_PORT`, `VOICE_CODEX_HOME` (padrão `~/.codex`; o shell do homelab usa `~/.codex-profiles/work`, mesma conta), `VOICE_CLAUDE_CONFIG_DIR`, `LOCAL_MODEL_PATH`, `VOICE_DEFAULT_LANGUAGE`, `VOICE_DICTIONARY`, `VOICE_POSTPROCESS` (`off` desliga no servidor), `VOICE_POSTPROCESS_MODEL`, `VOICE_DISABLED_PROVIDERS`, `GEMINI_API_KEY`, `GEMINI_MODEL`.

### API
- `GET /healthz`
- `GET /v1/providers` → estado de cada provider (com `Authorization: Bearer <token>`)
- `POST /v1/transcribe?provider=chatgpt|claude|gemini|local&language=pt-BR&postprocess=0|1`: corpo é o áudio (WAV 16 kHz mono de preferência; outros formatos passam por ffmpeg); header opcional `X-Voice-Dictionary` (base64 do dicionário em UTF-8). Resposta: `{ text, raw, provider, language, postprocessed, audioMs, elapsedMs }`.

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

## App Android

### Build (Mac)
```bash
cd android
export JAVA_HOME=$(mise where java)   # android/mise.toml fixa o JDK 17 (AGP 8.11; o Java 27 do sistema é novo demais)
./gradlew assembleRelease                          # → app/build/outputs/apk/release/app-release.apk
```
SDK em `/opt/homebrew/share/android-commandlinetools` (`android/local.properties`, fora do git). Assinatura: `~/.config/voice-keyboard/keystore.properties` + `release.jks`, fora do repo (**guarde um backup**: sem ela, atualizações exigem desinstalar). Sem esse arquivo, o build assina com a chave de debug.

### Instalar no S24
**Por arquivo**: copie `dist/voice-keyboard-0.2.0.apk` para o celular (Drive, Quick Share, cabo) e abra. Permita "instalar apps desconhecidos" para o app usado. Se o Play Protect avisar, escolha "Instalar mesmo assim" (app não publicado).

**Por adb** (depuração USB ligada em Opções do desenvolvedor):
```bash
adb install -r dist/voice-keyboard-0.2.0.apk
```

### Zero configuração
O build embute a URL e o token do relay, lidos de `~/.config/voice-keyboard/relay.properties` (fora do repo; recrie com o token do homelab se trocar). No celular só falta:
1. Tailscale ligado (mesma tailnet do homelab).
2. Ativar o teclado: Configurações > Gerenciamento geral > Lista de teclados e padrão > Teclados na tela > ligar **Teclado de voz** (ou pelo app, botão **Abrir**).
3. No primeiro toque no microfone, o Android pede a permissão; toque em "Durante o uso do app".

Download pela tailnet: `https://homelab.sua-tailnet.ts.net:8461/voice-keyboard.apk` (servidor temporário `vk-download` no homelab; some ao reiniciar). O APK contém o token do relay: não compartilhe fora da sua tailnet.

### Configurar (opcional)
Abra **Voice Keyboard** para mudar algo:
   - Primeiros passos: **Microfone → Permitir**; **Ativar o teclado → Abrir** e ligue "Teclado de voz" (o Android avisa que teclados podem ler o que você digita: o app só lê o texto antes do cursor para acertar espaço e maiúscula).
   - **URL**: já vem `https://homelab.sua-tailnet.ts.net:8460`. **Token**: cole o do comando acima. Toque em **Testar conexão**: deve listar GPT, Claude e Local com ✓.
   - Provider padrão (botão grande), quais aparecem, idioma (pt-BR), pós-processamento e dicionário.
3. Dica: no Samsung Keyboard/Gboard, o botão de troca de teclado (ou "Teclado de voz" em Configurações > Gerenciamento geral > Teclado) alterna para ele.

### Uso (painel no estilo do ditado do Gboard)
- **Chips no topo** (GPT · Claude · Local): escolhem o provider; a escolha fica salva. Gemini aparece quando ativado nas configurações.
- **Microfone central**: toque para começar a falar e toque de novo para terminar, ou segure para falar e solte para enviar. O anel em volta segue o volume da voz.
- **⌨** volta ao teclado anterior (Gboard/Samsung); segurar abre o seletor de teclados. **↶** desfaz o último ditado (vira **✕** cancelar durante a gravação). **⌫** apaga (segure para repetir), **↵** enter/enviar. A engrenagem abre as configurações.

| Repouso | Gravando | Tema escuro |
|---|---|---|
| ![](docs/screenshots/teclado.png) | ![](docs/screenshots/teclado-gravando.png) | ![](docs/screenshots/teclado-escuro.png) |
