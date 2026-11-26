#!/usr/bin/env bash
# Exercita a seleção de runtime com HOME temporário e um systemctl simulado.
set -euo pipefail
dir="$(cd "$(dirname "$0")" && pwd)"
test_home="$(mktemp -d)"
trap 'rm -rf -- "$test_home"' EXIT

export HOME="$test_home"
export PATH="$HOME/bin:$PATH"
export DITA_TEST_SYSTEM="$HOME/state"
mkdir -p "$HOME/bin" "$HOME/.local/share/voice-relay/app/src" "$HOME/.config/voice-relay" "$DITA_TEST_SYSTEM"
app="$HOME/.local/share/voice-relay/app"
config="$HOME/.config/voice-relay/env"
override="$HOME/.config/systemd/user/voice-relay.service.d/zz-dita-rust.conf"
printf '%s\n' 'original server' >"$app/src/server.ts"
printf '%s\n' 'original local ASR library' >"$app/library"
printf '%s\n' 'VOICE_RELAY_TOKEN=dita-fixture-1234567890123456' 'VOICE_RELAY_PORT="3199"' >"$config"
cp "$config" "$DITA_TEST_SYSTEM/original-env"
echo node >"$DITA_TEST_SYSTEM/live"

cat >"$HOME/bin/uname" <<'SH'
#!/bin/bash
printf '%s\n' Linux
SH
if ! command -v flock >/dev/null; then
  printf '%s\n' '#!/bin/bash' 'exit 0' >"$HOME/bin/flock"
fi
cat >"$HOME/bin/systemctl" <<'SH'
#!/bin/bash
set -eu
[ "$1" = --user ]
base="$HOME/.local/share/voice-relay"
override="$HOME/.config/systemd/user/voice-relay.service.d/zz-dita-rust.conf"
saved_command() {
  local command='/usr/bin/node src/server.ts' found file
  for file in "$(dirname "$override")"/*.conf; do
    [ -f "$file" ] || continue
    found="$(sed -n 's/^ExecStart=//p' "$file" | tail -n1)"
    if [ -n "$found" ]; then
      command="${found//%h/$HOME}"
      command="${command//\"/}"
    fi
  done
  printf '%s' "$command"
}
case "$2:${3:-}" in
  daemon-reload:) ;;
  show:--property=ExecStart)
    command="$(saved_command)"
    printf '{ path=%s ; argv[]=%s ; ignore_errors=no }\n' "${command%% *}" "$command" ;;
  show:--property=MainPID) echo 123 ;;
  show:--property=WorkingDirectory) printf '%s\n' "$base/app" ;;
  show:--property=EnvironmentFiles) printf '%s (ignore_errors=no)\n' "$HOME/.config/voice-relay/env" ;;
  is-active:--quiet) [ -f "$DITA_TEST_SYSTEM/live" ] ;;
  restart:voice-relay.service)
    echo restart >>"$DITA_TEST_SYSTEM/calls"
    if [ -f "$override" ]; then
      hash="$(sed -nE 's@^(ExecStart|Environment)=.*dita-relay-([0-9a-f]{64})"$@\2@p' "$override")"
      [ -n "$hash" ] && [ -x "$base/runtimes/dita-relay-$hash" ]
      printf '%s\n' "$base/runtimes/dita-relay-$hash" >"$DITA_TEST_SYSTEM/exe"
      if [ -f "$DITA_TEST_SYSTEM/bad-hash" ] && grep -Fxq "$hash" "$DITA_TEST_SYSTEM/bad-hash"; then
        echo down >"$DITA_TEST_SYSTEM/live"
        exit 1
      fi
      echo rust >"$DITA_TEST_SYSTEM/live"
    else
      echo node >"$DITA_TEST_SYSTEM/live"
    fi
    ;;
  *) exit 2 ;;
esac
SH
cat >"$HOME/bin/curl" <<'SH'
#!/bin/bash
set -euo pipefail
case "${!#}" in
  http://127.0.0.1:3199/healthz)
    [ "$(cat "$DITA_TEST_SYSTEM/live")" != down ]
    echo '{"ok":true}' ;;
  http://127.0.0.1:3199/.well-known/suite-service.json)
    [ "$(cat "$DITA_TEST_SYSTEM/live")" = rust ]
    echo '{"suite":"selfstream","app":"dita","healthPath":"/healthz"}' ;;
  *) exit 2 ;;
esac
SH
real_readlink="$(command -v readlink)"
export DITA_TEST_READLINK="$real_readlink"
cat >"$HOME/bin/readlink" <<'SH'
#!/bin/bash
if [ "$*" = '-f /proc/123/exe' ]; then
  exec "$DITA_TEST_READLINK" -f "$(cat "$DITA_TEST_SYSTEM/exe")"
else
  exec "$DITA_TEST_READLINK" "$@"
fi
SH
chmod +x "$HOME/bin/"*

mkdir -p "$(dirname "$override")"
managed="$(dirname "$override")/dita-desktop.conf"
printf '%s\n' '[Service]' 'ExecStart=' 'ExecStart=/usr/bin/node src/server.ts' >"$managed"
cp "$managed" "$DITA_TEST_SYSTEM/original-desktop.conf"
binary="${DITA_RUST_RELAY_BIN:-$dir/../rust/target/debug/dita-relay}"
[ -x "$binary" ] || { echo 'Compile o relay Rust para executar esse teste.' >&2; exit 1; }
bash "$dir/install.sh" --rust "$binary"
[ "$(cat "$DITA_TEST_SYSTEM/live")" = rust ]
cp "$override" "$DITA_TEST_SYSTEM/active.conf"
grep -Fxq '[Service]' "$override"
if bash "$dir/install.sh"; then
  echo 'O instalador Node não pode sobrescrever a instalação ativa em Rust.' >&2
  exit 1
fi

printf '%s\n' '#!/bin/bash' 'echo dita-relay 99.0.0' >"$HOME/bin/failed-version"
hash="$(sha256sum "$HOME/bin/failed-version")"
printf '%s\n' "${hash%% *}" >"$DITA_TEST_SYSTEM/bad-hash"
if bash "$dir/install.sh" --rust "$HOME/bin/failed-version"; then
  echo 'A instalação deveria falhar e voltar ao executável Rust anterior.' >&2
  exit 1
fi
cmp "$override" "$DITA_TEST_SYSTEM/active.conf"
[ "$(cat "$DITA_TEST_SYSTEM/live")" = rust ]

bash "$dir/install.sh" --rollback-rust
[ ! -f "$override" ]
[ "$(cat "$DITA_TEST_SYSTEM/live")" = node ]
bash "$dir/install.sh" --rollback-rust
cmp "$config" "$DITA_TEST_SYSTEM/original-env"
grep -Fxq 'original server' "$app/src/server.ts"
grep -Fxq 'original local ASR library' "$app/library"

if bash "$dir/install.sh" --rust "$HOME/bin/failed-version"; then
  echo 'A primeira instalação deveria falhar e voltar ao Node.' >&2
  exit 1
fi
[ ! -f "$override" ]
[ "$(cat "$DITA_TEST_SYSTEM/live")" = node ]
cmp "$managed" "$DITA_TEST_SYSTEM/original-desktop.conf"
higher="$(dirname "$override")/zzz-policy.conf"
printf '%s\n' '[Service]' 'ExecStart=' 'ExecStart=/usr/bin/node src/server.ts' >"$higher"
restart_count="$(wc -l <"$DITA_TEST_SYSTEM/calls")"
if bash "$dir/install.sh" --rust "$binary"; then
  echo 'Um drop-in com maior prioridade deve impedir a troca.' >&2
  exit 1
fi
[ "$(wc -l <"$DITA_TEST_SYSTEM/calls")" = "$restart_count" ]
[ ! -f "$override" ]
rm -f "$higher"
printf '%s\n' '[Service]' 'ExecStart=' 'ExecStart=/usr/bin/dita-desktop --relay-service /config' >"$managed"
if bash "$dir/install.sh" --rust "$binary"; then
  echo 'O lançador gerenciado não pode ser substituído pelo relay direto.' >&2
  exit 1
fi
[ ! -f "$override" ]
grep -Fxq 'ExecStart=/usr/bin/dita-desktop --relay-service /config' "$managed"
printf '%s\n' '#!/bin/bash' '# aceita DITA_RELAY_RUST_BIN' 'exit 0' >"$HOME/bin/dita-desktop"
chmod +x "$HOME/bin/dita-desktop"
printf '%s\n' '[Service]' 'ExecStart=' "ExecStart=$HOME/bin/dita-desktop --relay-service /config" >"$managed"
cp "$managed" "$DITA_TEST_SYSTEM/managed-desktop.conf"
bash "$dir/install.sh" --rust "$binary"
[ "$(cat "$DITA_TEST_SYSTEM/live")" = rust ]
grep -q '^Environment="DITA_RELAY_RUST_BIN=' "$override"
! grep -q '^ExecStart=' "$override"
cmp "$managed" "$DITA_TEST_SYSTEM/managed-desktop.conf"
bash "$dir/install.sh" --rollback-rust
[ ! -f "$override" ]
[ "$(cat "$DITA_TEST_SYSTEM/live")" = node ]
cmp "$managed" "$DITA_TEST_SYSTEM/managed-desktop.conf"
echo 'Ativação, precedência, restauração e lançador gerenciado verificados.'
