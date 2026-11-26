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
