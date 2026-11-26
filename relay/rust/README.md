# Relay Rust da Dita

O candidato implementa o servidor da área de transferência em memória. Ele
mantém as rotas `/v1/clip`, `/v1/clip/sync` e `/v1/clip/events`, admite os
tokens por aparelho do arquivo legado e conserva o protocolo de cursor e
eventos SSE.

Use uma porta dedicada e um token de teste para executar ao lado do Node.

```sh
cd relay/rust
VOICE_RELAY_PORT=13140 VOICE_RELAY_TOKEN=local-test-token-with-24-chars cargo run --locked --release
cargo test --locked
```

A transcrição, reescrita, figurinhas, busca, perfil, gerenciamento de
pareamento, conexão ativa entre relays e integração com Dita Desktop ainda
precisam de paridade antes de trocar o servidor padrão.
