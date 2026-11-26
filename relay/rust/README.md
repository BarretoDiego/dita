# Relay Rust da Dita

O processo independente oferece descoberta da suíte, pareamento v2, perfil,
clipboard e sincronização entre relays, figurinhas, busca, transcrição e
reescrita. Ele usa as variáveis de ambiente e os arquivos de perfil e aparelhos
do relay Node. Os tokens dos aparelhos são persistidos como hashes SHA-256.

Execute em macOS ou Linux a partir de `relay/`:

```sh
npm run build:rust
VOICE_RELAY_PORT=0 VOICE_RELAY_TOKEN=local-test-token-with-24-chars npm run start:rust
```

A porta atribuída aparece no log. O processo usa o mesmo FFmpeg, yt-dlp,
biblioteca transcribe.cpp e adaptadores de agentes das respectivas
funcionalidades. Para a transcrição local, use a biblioteca do pacote opcional
`transcribe-cpp` ou aponte `TRANSCRIBE_LIBRARY` para uma instalação compatível.

Teste com dados descartáveis e credenciais sintéticas:

```sh
cargo test --manifest-path rust/Cargo.toml --locked
npm run test:parity
```

O teste diferencial inicia os dois servidores em portas efêmeras. Ele compara
status, objetos e contratos do upstream simulado, troca os arquivos de
persistência entre os processos, testa revogação após reinício, verifica
eventos do clipboard e conferência do certificado TLS. Com FFmpeg que inclui
`libwebp` e `libwebp_anim`, compara também a saída binária da conversão estática
e animada. É possível escolher esse executável com `VOICE_FFMPEG_BIN`.

O processo independente foi testado em macOS ARM com áudio sintético em
português e o mesmo modelo local Qwen3-ASR nos dois runtimes. A transcrição foi
idêntica. Em uma medição local o RSS em repouso foi de 97.728 KiB em Node e
6.208 KiB em Rust. Com 1.000 requisições sequenciais por rota em loopback e
conexão persistente, a mediana de `/healthz` foi de 0,149 ms em Node e 0,117 ms
em Rust e a de `/v1/clip`, 0,127 ms e 0,103 ms. O p95 de ambas as rotas aumentou
nessa amostra. Um único ditado local de 4,843 s levou 3,4 s em Node e 5,7 s em
Rust, incluindo o carregamento do modelo.

A troca dos lançadores do Dita Desktop e dos instaladores remotos depende de
builds e testes do pacote por sistema operacional. Também estão pendentes a
validação no Homelab, nos aparelhos pareados e o uso de credenciais reais dos
provedores externos.

## Relay existente em Linux com systemd do usuário

Faça um backup do arquivo de ambiente e dos arquivos configurados por
`VOICE_RELAY_PROFILE_FILE` e `VOICE_RELAY_DEVICES_FILE` antes da troca. O
instalador usa a unidade `voice-relay.service` já existente, com o layout
criado por `relay/deploy/install.sh`. Um serviço com `dita-desktop --relay-service`
carrega token, TLS, provedores e outras preferências do Desktop antes de iniciar
o relay. Nesse caso, atualize primeiro o executável do Dita Desktop usado na
unidade para uma versão que aceite `DITA_RELAY_RUST_BIN`. O drop-in configura
essa variável, mantém o `ExecStart` do Desktop e verifica o executável do
processo principal após a troca. O instalador recusa lançadores antigos antes
de reiniciar o serviço.

```sh
npm run build:rust
bash deploy/install.sh --rust ./rust/target/release/dita-relay
```

Pode também indicar um artefato Linux glibc da arquitetura do host. A
transcrição local carrega a biblioteca nativa transcribe.cpp em runtime e exige
um build que suporte carregamento dinâmico.

O instalador guarda cada binário pelo SHA-256. Para o relay direto, o drop-in
seleciona o binário em `ExecStart`. Para o serviço gerenciado, o lançador
existente recebe a seleção pela variável de ambiente. Os dois modos mantêm a
configuração do serviço, o diretório de trabalho, os arquivos dos clientes,
a porta HTTP e a publicação na Tailnet. Se o serviço
não subir com saúde e manifesto da Dita, o instalador restaura o override
anterior e reinicia o processo. O relay Node continua disponível para retorno
operacional, preservando os dados escritos desde a troca. Enquanto o override
estiver ativo, o instalador Node e o atualizador remoto recusam uma
atualização que trocaria apenas os arquivos Node. Para atualizar o binário
ativo, execute `install.sh --rust` com a nova revisão. O reinício pelo
Desktop remoto usa o mesmo serviço systemd. O comando de desinstalação
remove o override junto com a unidade.

```sh
bash deploy/install.sh --rollback-rust
```

Depois da troca, confira saúde e manifesto pela Tailnet e os fluxos de
ditado, perfil e clipboard com aparelhos pareados. O teste local
`bash deploy/test-native-runtime.sh` cobre ativação e retorno com um
`systemctl` simulado. Os testes HTTP/TLS iniciam os processos reais e validam
a saída após SIGTERM.

## Pacote do Dita Desktop

No macOS e Linux, o comando normal compila o relay Rust para a arquitetura
selecionada pelo Tauri e o inclui em `relay/bin/dita-relay`. O Desktop
seleciona esse binário ao ligar seu relay local.

```sh
(cd relay && npm ci --omit=dev --omit=optional)
(cd desktop && npm ci && npm run tauri build)
```

O Windows mantém o relay Node. O relay Rust ainda depende de sinais e
controle de grupos de processos POSIX, usados por subprocessos e pelo
encerramento do servidor. Os recursos do Node também continuam disponíveis para
instalações remotas pelo Desktop. A troca de um serviço Linux já instalado
segue o instalador de ativação descrito acima.
