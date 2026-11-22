#!/usr/bin/env bash
# shellcheck shell=bash
# Dita Server no Linux: serviço systemd do usuário (sem sudo). O Dita Desktop junta este arquivo com lib.sh.
# Instalações antigas feitas com relay/deploy/install.sh (serviço voice-relay) são adotadas, não substituídas.

UNIT_DIR="$HOME/.config/systemd/user"

if [ -z "${XDG_RUNTIME_DIR:-}" ] && [ -d "/run/user/$(id -u)" ]; then
  XDG_RUNTIME_DIR="/run/user/$(id -u)"
  export XDG_RUNTIME_DIR
fi

svc_name() { printf '%s' "$1"; }

svc_exists() { [ -f "$UNIT_DIR/$1.service" ]; }

sctl() {
  command -v systemctl >/dev/null 2>&1 || fail no_systemd "este Linux não tem systemd; rode o relay manualmente (node src/server.ts)"
  systemctl --user "$@"
}

svc_status() {
  if ! svc_exists "$1"; then
    printf 'missing'
    return 0
  fi
  systemctl --user is-active "$1.service" 2>/dev/null || true
}

svc_install() {
  local unit="$UNIT_DIR/dita-server.service" bindir
  mkdir -p "$UNIT_DIR"
  bindir="$(dirname "$NODE")"
  cat >"$unit.tmp" <<UNIT
[Unit]
Description=Dita Server (relay de ditado do Dita)
After=network-online.target

[Service]
Type=simple
WorkingDirectory=%h/.local/share/dita-server/app
EnvironmentFile=%h/.config/dita-server/env
Environment=PATH=$bindir:%h/.local/bin:/usr/local/bin:/usr/bin:/bin
ExecStart=$NODE ${NODE_FLAG:+$NODE_FLAG }src/server.ts
Restart=on-failure
RestartSec=3
PrivateTmp=yes
NoNewPrivileges=yes

[Install]
WantedBy=default.target
UNIT
  chmod 644 "$unit.tmp"
  mv -f "$unit.tmp" "$unit"
  sctl daemon-reload || fail systemd "systemctl --user não respondeu (sessão sem systemd do usuário?)"
  sctl enable dita-server.service >/dev/null 2>&1 || true
  sctl restart dita-server.service || fail systemd "não consegui iniciar dita-server.service"
}

svc_restart() {
  sctl restart "$1.service" || fail systemd "não consegui reiniciar $1.service"
}

svc_logs() {
  if command -v journalctl >/dev/null 2>&1; then
    journalctl --user -u "$1.service" -n "$2" --no-pager -o short-iso 2>&1 || true
  else
    say "journalctl indisponível"
  fi
}

svc_remove() {
  if svc_exists "$1"; then
    sctl disable --now "$1.service" >/dev/null 2>&1 || true
    safe_rm "$UNIT_DIR/$1.service"
    sctl daemon-reload || true
  fi
}

linger_status() {
  local v
  v="$(loginctl show-user "$(id -un)" -p Linger --value 2>/dev/null || true)"
  printf '%s' "${v:-unknown}"
}

# Mantém o serviço rodando sem sessão aberta. Tenta sem sudo (o polkit costuma permitir para o próprio usuário).
cmd_linger() {
  if [ "$(linger_status)" = yes ]; then
    say "linger já está ligado"
  elif loginctl enable-linger "$(id -un)" </dev/null 2>/dev/null; then
    say "linger ligado"
  else
    fail needs_sudo "sudo loginctl enable-linger $(id -un)"
  fi
  printf 'DITA_RESULT {"ok":true,"linger":%s}\n' "$(json_str "$(linger_status)")"
}
