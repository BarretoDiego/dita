#!/usr/bin/env bash
# Seleciona o relay Rust numa instalação Linux existente de voice-relay.service.
set -euo pipefail
umask 077

fail() { printf '%s\n' "$*" >&2; exit 1; }
action="${1:-}"
case "$action:$#" in
  activate:2|rollback:1) ;;
  *) fail "Use install.sh --rust CAMINHO_DO_BINÁRIO ou install.sh --rollback-rust." ;;
esac
[ "$(uname -s)" = Linux ] || fail "A troca do serviço requer Linux com systemd de usuário."

service=voice-relay.service
home="$HOME/.local/share/voice-relay"
app="$home/app"
config="$HOME/.config/voice-relay"
drop_dir="$HOME/.config/systemd/user/$service.d"
override="$drop_dir/zz-dita-rust.conf"
env_file="$config/env"
manager() { systemctl --user "$@"; }

[ -f "$app/src/server.ts" ] && [ -f "$env_file" ] ||
  fail "Instale o relay padrão antes da troca para manter o retorno ao Node."
[ "$(manager show --property=WorkingDirectory --value "$service")" = "$app" ] ||
  fail "O diretório de trabalho do serviço difere da instalação padrão."
env_files="$(manager show --property=EnvironmentFiles --value "$service")"
case "$env_files" in
  "$env_file"|"$env_file "*) ;;
  *) fail "O caminho do arquivo de ambiente do serviço difere da instalação padrão." ;;
esac

port="$(awk -F= '/^[[:space:]]*VOICE_RELAY_PORT[[:space:]]*=/ {
  value = substr($0, index($0, "=") + 1)
  gsub(/^[[:space:]]+|[[:space:]\r]+$/, "", value)
  if (value ~ /^"[0-9]+"$/ || value ~ /^\047[0-9]+\047$/) value = substr(value, 2, length(value) - 2)
} END { print value }' "$env_file")"
port="${port:-3140}"
[[ "$port" =~ ^[0-9]{1,5}$ ]] && ((10#$port > 0 && 10#$port <= 65535)) ||
  fail "A porta local em VOICE_RELAY_PORT deve ser um inteiro de 1 a 65535."
origin="http://127.0.0.1:$((10#$port))"

check_relay() {
  manager is-active --quiet "$service" &&
    curl --noproxy '*' -fsS --max-time 2 "$origin/healthz" 2>/dev/null |
      python3 -c 'import json, sys; sys.exit(json.load(sys.stdin).get("ok") is not True)' 2>/dev/null || return 1
  if [ "$1" = rust ]; then
    curl --noproxy '*' -fsS --max-time 2 "$origin/.well-known/suite-service.json" 2>/dev/null |
      python3 -c 'import json, sys; m=json.load(sys.stdin); sys.exit((m.get("suite"),m.get("app"),m.get("healthPath")) != ("selfstream","dita","/healthz"))' 2>/dev/null || return 1
    if [ -n "${2:-}" ]; then
      local pid running
      pid="$(manager show --property=MainPID --value "$service")"
      [[ "$pid" =~ ^[1-9][0-9]*$ ]] || return 1
      running="$(readlink -f "/proc/$pid/exe" 2>/dev/null)" || return 1
      [ "$running" = "$(readlink -f "$2")" ] || return 1
    fi
  fi
}

wait_for_relay() {
  local attempt
  for ((attempt = 0; attempt < 20; attempt++)); do
    check_relay "$@" && return 0
    sleep 0.5
  done
  return 1
}

[ ! -L "$override" ] || fail "O override do relay Rust é um link simbólico inesperado."
command -v flock >/dev/null || fail "Instale o flock do util-linux para serializar a troca do relay."
exec 9>"$config/native-runtime.lock"
flock -n 9 || fail "Outra troca do relay está em andamento."
if [ "$action" = rollback ] && [ ! -f "$override" ]; then
  printf '%s\n' "O override do relay Rust já está ausente."
  exit 0
fi
if [ "$action" = activate ]; then
  check_relay active || fail "O relay atual precisa responder antes da troca."
  current_exec="$(manager show --property=ExecStart --value "$service")"
  if [[ "$current_exec" == *" --relay-service "* ]]; then
    desktop="${current_exec#*path=}"
    desktop="${desktop%% ;*}"
    [ -x "$desktop" ] && LC_ALL=C grep -aq -- DITA_RELAY_RUST_BIN "$desktop" ||
      fail "Atualize o lançador do Dita Desktop para uma versão que aceite DITA_RELAY_RUST_BIN."
    if grep -qE '^[[:space:]]*DITA_RELAY_RUST_BIN[[:space:]]*=' "$env_file"; then
      fail "DITA_RELAY_RUST_BIN já está definido no arquivo de ambiente do serviço."
    fi
  elif [ ! -f "$override" ] && [[ "$current_exec" != *"src/server.ts ;"* ]]; then
    fail "O comando atual difere do relay Node padrão."
  fi
fi

mkdir -p "$drop_dir"
staged="$(mktemp -d "$drop_dir/.native-runtime.XXXXXX")"
changed=false
restarted=false

finish() {
  local result=$?
  trap - EXIT INT TERM
  if [ "$changed" = true ]; then
    printf '%s\n' "Restaurando o comando anterior do relay…" >&2
    local runtime=active
    if [ -f "$staged/previous.conf" ]; then
      mv -f "$staged/previous.conf" "$override"
      runtime=rust
    else
      rm -f "$override"
    fi
    if manager daemon-reload && { [ "$restarted" = false ] || manager restart "$service"; } && wait_for_relay "$runtime"; then
      printf '%s\n' "O relay anterior voltou a responder." >&2
    else
      printf '%s\n' "O comando anterior foi restaurado. Confira o estado de $service antes de usar o relay." >&2
    fi
  fi
  rm -rf -- "$staged"
  exit "$result"
}
trap finish EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

if [ -f "$override" ]; then
  cp -p "$override" "$staged/previous.conf"
fi

if [ "$action" = activate ]; then
  [ -f "$2" ] || fail "Binário Rust ausente."
  install -m 700 "$2" "$staged/dita-relay"
  version="$("$staged/dita-relay" --version)" || fail "O binário Rust não executa neste host."
  [[ "$version" =~ ^dita-relay[[:space:]][0-9]+\.[0-9]+\.[0-9]+([.a-zA-Z0-9+-]*)$ ]] ||
    fail "O executável fornecido não reportou uma versão do relay Dita."
  hash="$(sha256sum "$staged/dita-relay")"
  hash="${hash%% *}"
  mkdir -p "$home/runtimes"
  installed="$home/runtimes/dita-relay-$hash"
  install -m 700 "$staged/dita-relay" "$installed"
  specifier="%h/.local/share/voice-relay/runtimes/dita-relay-$hash"
  if [ -n "${desktop:-}" ]; then
    printf '%s\n' '[Service]' "Environment=\"DITA_RELAY_RUST_BIN=$specifier\"" >"$staged/next.conf"
  else
    printf '%s\n' '[Service]' 'ExecStart=' "ExecStart=\"$specifier\"" >"$staged/next.conf"
  fi
  changed=true
  mv -f "$staged/next.conf" "$override"
  target=rust
else
  changed=true
  rm -f "$override"
  target=active
fi

manager daemon-reload || fail "O systemd não recarregou a unidade."
if [ "$target" = rust ]; then
  loaded_exec="$(manager show --property=ExecStart --value "$service")"
  if [ -n "${desktop:-}" ]; then
    [[ "$loaded_exec" == *"path=$desktop ;"* && "$loaded_exec" == *" --relay-service "* ]] ||
      fail "Outro drop-in do systemd alterou o lançador do Dita Desktop."
  else
    [[ "$loaded_exec" == *"path=$installed ;"* ]] ||
      fail "Outro drop-in do systemd tem prioridade sobre o comando do relay Rust."
  fi
fi
restarted=true
manager restart "$service" && wait_for_relay "$target" "${installed:-}" ||
  fail "A troca do relay falhou na verificação local."
changed=false
printf '%s\n' "O relay responde em $origin/healthz."
