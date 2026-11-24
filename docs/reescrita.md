# Reescrita no Dita

No Dita Desktop, abra **Rede → Reescrita de mensagens**, ative a função e selecione o provedor e o modelo. Para usar o Ollama de outro computador, informe o endereço visto pelo relay, salve e clique em **Atualizar modelos**. O seletor consulta os modelos instalados. Modelos que o Ollama identifica como exclusivos para embeddings ficam fora do seletor. Versões antigas do Ollama podem omitir as capacidades do modelo. [API do Ollama](https://docs.ollama.com/api/show)

No celular, em **Configurações → Computador**, escolha o servidor de ditado e reescrita. Em **Configurações → Teclado → Reescrita**, ative o atalho e escolha **Padrão do servidor** para seguir as escolhas desse computador. No teclado, abra **Reescrever**, escolha o tom e toque em **Gerar**. Você também pode trocar o provedor e o modelo para esse rascunho. Use **Filtrar** no seletor de modelos para procurar pelo nome ou ID. Confira a prévia e toque em **Aplicar** para substituir o texto selecionado ou o rascunho inteiro.

### Acesso pelo teclado

![Reescrever fixado na barra de atalhos do teclado na prévia do Desktop](screenshots/desktop-fixar-reescrever.png)

Em **Atalhos** no Dita Desktop, fixe **Reescrever** para abrir a escolha de tom pela barra do teclado. A imagem registra a configuração do atalho no perfil de teste.

## Arquivo para edição e compartilhamento

Em **Rede → Reescrita de mensagens → Arquivo de configuração**, clique em **Mostrar na pasta** ou **Copiar caminho**. O arquivo `writing.json` guarda ativação, provedor padrão, endereços e modelos. O relay consulta o arquivo a cada operação. Copie-o para outro computador e ajuste os endereços vistos por aquele servidor. As chaves ficam na configuração privada de cada instalação. [Exemplo de writing.json](writing.example.json)

| Instalação | Local de writing.json |
|---|---|
| Dita Desktop no macOS | `~/Library/Application Support/dev.barreto.dita.desktop/writing.json` |
| Dita Desktop no Linux | `${XDG_CONFIG_HOME:-~/.config}/dev.barreto.dita.desktop/writing.json` |
| Relay Node independente | Informe um caminho absoluto em `DITA_WRITING_FILE` no ambiente do serviço e instale nele uma cópia do exemplo. |

No arquivo, use `ollamaModel` para Ollama, `apiModel` para a API personalizada e `models` para os demais provedores. As chaves de `models` e o valor de `defaultAgent` correspondem aos IDs abaixo. IDs ausentes em `models` usam o padrão do adaptador quando disponível. As APIs diretas OpenAI e Anthropic requerem um modelo escolhido. Salve a URL da API personalizada antes de adicionar a chave. Ao trocar de endereço, associe a chave ao novo endereço.

## Provedores e catálogos

| ID | Origem da lista de modelos | Geração |
|---|---|---|
| `ollama` | `GET /api/tags` e capacidades em `POST /api/show` | `POST /api/chat` no servidor escolhido. O padrão é `gemma3:4b`. |
| `codex-acp` | Modelos anunciados pelo adaptador `codex-acp` | Codex com o login ChatGPT do computador. |
| `claude-acp` | Modelos anunciados por `claude-agent-acp` | Claude Agent SDK e Claude Code. A disponibilidade depende da autenticação que a Anthropic aceita no SDK. |
| `opencode` | Modelos anunciados por `opencode acp` | O adaptador começa com o Ollama do servidor. Também aceita um modelo da conta ou do provedor configurado no OpenCode. O acesso efetivo depende da credencial, da cota e das capacidades do modelo escolhido. |
| `openrouter` | Catálogo público em `/api/v1/models` com entrada e saída de texto | Chat Completions com chave OpenRouter. |
| `openai` | `/v1/models` com chave OpenAI | Chat Completions. Escolha um modelo com suporte a mensagens. |
| `anthropic` | `/v1/models` com chave Anthropic | Messages API. |
| `api` | `/models` na URL base configurada | Chat Completions. Para servidores sem listagem, **Informar ID do modelo** permite registrar o ID publicado. |
| `codex` | Cache do Codex instalado ou modelo configurado | Acesso direto com o login ChatGPT, pelo endpoint do Codex. |
| `claude` | Aliases Haiku, Sonnet e Opus do Claude Code | CLI em modo texto. O acesso depende da autorização do provedor. |

Para provisionar os adaptadores de assinatura, instale o Codex e o Claude Code para o usuário que executa o relay e autentique os clientes oficiais. Instale os adaptadores nesse usuário com o comando abaixo. O Dita também procura executáveis no `PATH` do serviço. Para OpenCode, instale seu CLI e configure o provedor no próprio OpenCode. O suporte ACP já vem no executável. [Adaptador Codex](https://github.com/agentclientprotocol/codex-acp) · [Adaptador Claude](https://github.com/agentclientprotocol/claude-agent-acp) · [OpenCode ACP](https://opencode.ai/docs/acp/)

```sh
npm install --prefix "$HOME/.local/share/dita-acp" @agentclientprotocol/codex-acp @agentclientprotocol/claude-agent-acp
```

O relay descobre os modelos da sessão ACP, aplica a seleção e recebe o texto por stdio. O cliente Dita abre uma sessão com diretório temporário e sem servidores MCP, cancela pedidos de autorização e encerra a reescrita se o agente pedir uma ferramenta. O rascunho vai como conteúdo da mensagem. A opção Ollama usa o servidor configurado; cada provedor de nuvem recebe o rascunho somente quando selecionado. [Seleção de modelos no protocolo ACP](https://agentclientprotocol.com/protocol/v1/session-config-options)

Nas sessões de reescrita do OpenCode, o Dita usa um diretório pessoal e uma configuração temporários para isolar instruções e skills de desenvolvimento. O login usa o diretório de dados do OpenCode e a descoberta de modelos aproveita seu cache. Para usar um endpoint personalizado na reescrita, configure-o no Dita. [Descoberta de instruções no OpenCode](https://opencode.ai/docs/instructions/)

## API do Dita

Ambas as rotas exigem `Authorization: Bearer <token do dispositivo>`. `GET /v1/rewrite/models?agent=ollama` retorna `{ "models": [{ "id": "...", "name": "..." }], "selected": "..." }` e pode incluir `detail`. `POST /v1/rewrite` recebe `text` de até 4.000 caracteres, `tone` (`professional`, `casual`, `direct` ou `kind`), `agent` e, opcionalmente, `model`. A resposta contém `text`. Escolha `agent: "server"` para seguir o padrão configurado no computador.

## Verificação em 22 de novembro de 2026

O rascunho sintético perguntava se o destinatário poderia confirmar o deploy de sexta-feira. No Mac, o Codex por ACP devolveu “Oi, você pode confirmar o deploy de sexta, por favor?”. O acesso direto por ChatGPT devolveu “Olá, você poderia confirmar o deploy de sexta-feira?”. Pelo Ollama do homelab, Gemma 3 4B gerou “Solicito, por gentileza, a confirmação do deploy agendado para sexta-feira.”.

O Claude ACP anunciou seis modelos e pediu autenticação ao gerar, mesmo com o Claude Code indicando login no plano Max. O Claude Code em modo texto também recusou o uso da assinatura nesse ambiente. O catálogo público do OpenRouter respondeu. As gerações por OpenAI API, Anthropic API, OpenRouter e API personalizada foram verificadas com respostas simuladas nos formatos de cada serviço. Uma geração real por essas rotas ainda depende de uma chave configurada.

O OpenCode 2.3.2 com o mesmo Gemma 3 4B pelo ACP devolveu “Oi! Só queria confirmar se você ainda está de acordo com o deploy de sexta, tudo certo por aí?”. O modelo gratuito remoto do OpenCode testado retornou limite de cota.
