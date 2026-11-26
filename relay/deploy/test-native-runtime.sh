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
override="$HOME/.config/systemd/user/voice-relay.service.d/30-dita-rust.conf"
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
override="$HOME/.config/systemd/user/voice-relay.service.d/30-dita-rust.conf"
case "$2:${3:-}" in
  daemon-reload:) ;;
  show:--property=WorkingDirectory) printf '%s\n' "$base/app" ;;
  show:--property=EnvironmentFiles) printf '%s (ignore_errors=no)\n' "$HOME/.config/voice-relay/env" ;;
  is-active:--quiet) [ -f "$DITA_TEST_SYSTEM/live" ] ;;
  restart:voice-relay.service)
    if [ -f "$override" ]; then
      grep -Fxq 'ExecStart=' "$override"
      hash="$(sed -nE 's|^ExecStart=.*dita-relay-([0-9a-f]{64})"$|\1|p' "$override")"
      [ -n "$hash" ] && [ -x "$base/runtimes/dita-relay-$hash" ]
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
chmod +x "$HOME/bin/"*

binary="${DITA_RUST_RELAY_BIN:-$dir/../rust/target/debug/dita-relay}"
[ -x "$binary" ] || { echo 'Compile o relay Rust para executar esse teste.' >&2; exit 1; }
bash "$dir/install.sh" --rust "$binary"
[ "$(cat "$DITA_TEST_SYSTEM/live")" = rust ]
cp "$override" "$DITA_TEST_SYSTEM/active.conf"
grep -Fxq '[Service]' "$override"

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
echo 'Ativação, restauração automática e retorno ao Node verificados.'
