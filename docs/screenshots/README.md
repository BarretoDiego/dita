# Como reproduzir as capturas do Dita

As imagens do [manifesto](manifest.json) foram capturadas em 24 de novembro de 2026 no commit `d863f692a5f031c7a0cc4b01aff41f11a7ec7019`. O Android usou o APK distribuível 0.12.0 (build 21), e o Linux usou o pacote Dita Desktop 0.3.4 para amd64.

### Teclado Android

1. Inicie um emulador Android 16 descartável com bloqueio de tela, instale o APK distribuível e habilite o teclado Dita nos ajustes do Android.
2. Abra o Dita, desbloqueie os ajustes do aplicativo e toque em **Escolher** para selecionar o teclado Dita.
3. Em **Teclado**, toque em **Teste o teclado aqui** e digite **Dita em teste** usando as teclas virtuais. Com o cursor no fim da frase, aparecem as sugestões de palavras.
4. Capture a tela pelo painel Device. A captura usa o tema Tinta claro.
5. Abra a carinha ao lado do espaço e toque no primeiro emoji de **Carinhas**. Capture a frase e a lista **Recentes** na mesma tela.
6. Abra a grade de atalhos e toque em **Organizar**, depois em **Buscar** e na primeira posição da grade. Capture a nova ordem e toque em **Pronto**.

### Transcrição e cópia no Desktop

1. Em uma sessão Linux descartável com X11 (1240 × 900 para a janela), instale o pacote Desktop, o Node e as dependências do relay. Use um diretório de configuração novo, um modelo Qwen3-ASR local e um token exclusivo dessa sessão. Mantenha a conexão restrita a loopback. O ensaio usou Xvfb, uma área de transferência X11 própria e um contêiner sem rede externa durante a execução.
2. Gere a fala **O teclado transforma a voz em texto.** com voz sintética em português brasileiro. Na captura usamos a voz Eddy do macOS a 156 palavras por minuto. Converta o arquivo para WAV PCM de 16 bits, mono, a 16 kHz.
3. Envie o WAV ao relay com a autorização da sessão. O exemplo usa Bash, curl e jq. Defina a variável `DITA_TOKEN` com o token descartável e use o WAV gerado no passo anterior.

   ```bash
   set -euo pipefail
   relay=http://127.0.0.1:3140/v1
   auth="Authorization: Bearer ${DITA_TOKEN:?}"
   curl -fsS -H "$auth" -H 'Content-Type: audio/wav' --data-binary @frase.wav \
     "$relay/transcribe?provider=local&language=pt-BR&postprocess=0" |
     jq -ce '{text: (.text | select(length > 0)), from: "phone", device: "Celular de teste"}' |
     curl -fsS -H "$auth" -H 'Content-Type: application/json' --data-binary @- "$relay/clip"
   ```

4. Em **Área de transferência**, confira a resposta do reconhecimento em **Último texto recebido**. Nesta execução, 2.854 ms de áudio produziram “o teclado transforma voz em texto.”. O rótulo “Celular de teste” identifica o cliente HTTP da demonstração. O áudio entrou pela API do relay.
5. Copie **A legenda da aula está pronta.** na área de transferência X11 da sessão e confira **Último texto enviado**. Capture apenas a janela do Dita após o aviso desaparecer.

### Perfil e atalhos

- Em **Teclado**, selecione **Néon 86**. Em **Atalhos**, fixe **Reescrever**. A barra da prévia passa de três para quatro ícones fixados.
- Em **Teclado**, selecione **Pulp**, mantenha **Português (Brasil)** e escolha **Local** em **Quem transcreve primeiro**. Reabra a aba para verificar o perfil salvo e capture a prévia. O perfil pertence ao relay isolado.

![Tema Pulp selecionado, prévia do teclado e motor Local como primeira opção](desktop-tema-e-ditado.png)

O Dita Desktop salva o tema e a ordem dos motores de ditado no perfil do relay.

### Cobertura pendente

Faltam capturas atuais do ditado pelo microfone do Android até a inserção no editor, da reescrita gerada por um agente, do preenchimento pelo Bitwarden, de busca com resultados externos, do envio de figurinhas e de câmera/OCR. A sessão isolada também não demonstra pareamento entre aparelhos, federação entre relays, VPN nem autenticação de provedores de nuvem. O manifesto lista apenas os arquivos inspecionados desta execução.
