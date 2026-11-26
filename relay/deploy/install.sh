#!/usr/bin/env bash
# Instala/atualiza o voice-relay no homelab (rodar no homelab, dentro da pasta relay/ sincronizada).
# Uso: bash deploy/install.sh [porta-https-tailscale=8460]
# Relay existente: bash deploy/install.sh --rust CAMINHO_DO_BINÁRIO | --rollback-rust
set -euo pipefail
case "${1:-}" in
  --rust) shift; exec bash "$(dirname "$0")/native-runtime.sh" activate "$@" ;;
  --rollback-rust) shift; exec bash "$(dirname "$0")/native-runtime.sh" rollback "$@" ;;
esac
HTTPS_PORT="${1:-8460}"
APP="$HOME/.local/share/voice-relay/app"
CONF="$HOME/.config/voice-relay"
if [ -f "$HOME/.config/systemd/user/voice-relay.service.d/zz-dita-rust.conf" ]; then
  echo "O relay Rust está configurado. Use --rust para atualizar ou --rollback-rust para voltar ao Node." >&2
  exit 1
fi
SRC="$(cd "$(dirname "$0")/.." && pwd)"

mkdir -p "$APP" "$CONF" "$HOME/.config/systemd/user"
chmod 700 "$HOME/.local/share/voice-relay" "$CONF"
if [ "$SRC" != "$APP" ]; then
  rsync -a --delete --exclude node_modules --exclude /rust/target --exclude test "$SRC/" "$APP/"
fi
cd "$APP"
npm ci --omit=dev --no-audit --no-fund

if [ ! -f "$CONF/env" ]; then
  umask 077
  cat > "$CONF/env" <<CFG
VOICE_RELAY_TOKEN=$(openssl rand -hex 24)
VOICE_RELAY_PORT=3140
VOICE_CODEX_HOME=$HOME/.codex
VOICE_CLAUDE_CONFIG_DIR=$HOME/.claude
LOCAL_MODEL_PATH=$HOME/.t3/userdata/speech/models/Qwen3-ASR-1.7B-Q8_0.gguf
VOICE_DEFAULT_LANGUAGE=pt-BR
VOICE_POSTPROCESS_MODEL=gpt-6-luna
# Termos/correções do servidor, separados por vírgula (o app também envia os dele)
VOICE_DICTIONARY="plugin,fork,merge,deploy,PR,nightly,pull request,branch,commit,rebase"
# Chave gratuita do Google AI Studio (https://aistudio.google.com/apikey)
GEMINI_API_KEY=
GEMINI_MODEL=gemini-flash-latest
# Pareamento por QR (tokens por aparelho, só o hash) e perfil do teclado sincronizado
VOICE_RELAY_DEVICES_FILE=$CONF/devices.json
VOICE_RELAY_PROFILE_FILE=$CONF/profile.json
CFG
  echo "Criado $CONF/env com token novo."
fi
chmod 600 "$CONF/env"

NODE_BIN="$(command -v node)"
NODE_BIN="$(readlink -f "$(mise which node 2>/dev/null || echo "$NODE_BIN")")"
sed "s#@NODE@#$NODE_BIN#" deploy/voice-relay.service > "$HOME/.config/systemd/user/voice-relay.service"
systemctl --user daemon-reload
systemctl --user enable voice-relay.service >/dev/null
systemctl --user restart voice-relay.service
loginctl show-user "$USER" -p Linger | grep -q yes || echo "AVISO: linger desligado; rode 'sudo loginctl enable-linger $USER' para o serviço subir sem login."

PORT="$(grep -E '^VOICE_RELAY_PORT=' "$CONF/env" | cut -d= -f2)"
tailscale serve --bg --https="$HTTPS_PORT" "http://127.0.0.1:${PORT:-3140}" >/dev/null
sleep 1
curl -fsS "http://127.0.0.1:${PORT:-3140}/healthz" && echo
echo "Relay: https://$(tailscale status --json | python3 -c 'import json,sys;print(json.load(sys.stdin)["Self"]["DNSName"].rstrip("."))'):$HTTPS_PORT"
