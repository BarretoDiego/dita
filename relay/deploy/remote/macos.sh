#!/usr/bin/env bash
# shellcheck shell=bash
# Dita Server no macOS: agente do launchd do usuário (~/Library/LaunchAgents), sem sudo.
# O Dita Desktop junta este arquivo com lib.sh. Compatível com o bash 3.2 do macOS.

LABEL="dev.barreto.dita.server"
PLIST="$HOME/Library/LaunchAgents/$LABEL.plist"
LOGFILE="$HOME/.local/share/dita-server/server.log"

svc_name() {
  if [ "$1" = dita-server ]; then printf '%s' "$LABEL"; else printf '%s' "$1"; fi
}

svc_exists() { [ "$1" = dita-server ] && [ -f "$PLIST" ]; }

domain() {
  local uid
  uid="$(id -u)"
  if launchctl print "gui/$uid" >/dev/null 2>&1; then printf 'gui/%s' "$uid"; else printf 'user/%s' "$uid"; fi
}

svc_status() {
  if [ "$1" != "$LABEL" ] || [ ! -f "$PLIST" ]; then
    printf 'missing'
    return 0
  fi
  if launchctl print "$(domain)/$LABEL" 2>/dev/null | grep -q 'state = running'; then printf 'active'; else printf 'inactive'; fi
}

xml_esc() { printf '%s' "$1" | sed -e 's/&/\&amp;/g' -e 's/</\&lt;/g' -e 's/>/\&gt;/g'; }

svc_install() {
  local run="$DS_ROOT/run.sh" bindir
  bindir="$(dirname "$NODE")"
  cat >"$run.tmp" <<RUN
#!/bin/bash
# Gerado pelo Dita Desktop. Carrega a configuração (0600) e roda o relay.
set -a
. "\$HOME/.config/dita-server/env"
set +a
cd "\$HOME/.local/share/dita-server/app" || exit 1
exec "$NODE" ${NODE_FLAG:+$NODE_FLAG }src/server.ts
RUN
  chmod 700 "$run.tmp"
  mv -f "$run.tmp" "$run"
  mkdir -p "$HOME/Library/LaunchAgents"
  # log não cresce sem limite: recomeça acima de 5 MB
  if [ -f "$LOGFILE" ] && [ "$(wc -c <"$LOGFILE")" -gt 5242880 ]; then : >"$LOGFILE"; fi
  cat >"$PLIST.tmp" <<PL
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0">
<dict>
  <key>Label</key><string>$LABEL</string>
  <key>ProgramArguments</key>
  <array><string>/bin/bash</string><string>$(xml_esc "$run")</string></array>
  <key>EnvironmentVariables</key>
  <dict><key>PATH</key><string>$(xml_esc "$bindir"):/opt/homebrew/bin:/usr/local/bin:/usr/bin:/bin</string></dict>
  <key>RunAtLoad</key><true/>
  <key>KeepAlive</key><dict><key>SuccessfulExit</key><false/></dict>
  <key>ThrottleInterval</key><integer>5</integer>
  <key>StandardOutPath</key><string>$(xml_esc "$LOGFILE")</string>
  <key>StandardErrorPath</key><string>$(xml_esc "$LOGFILE")</string>
</dict>
</plist>
PL
  chmod 644 "$PLIST.tmp"
  mv -f "$PLIST.tmp" "$PLIST"
  launchctl bootout "$(domain)/$LABEL" >/dev/null 2>&1 || true
  launchctl bootstrap "$(domain)" "$PLIST" || fail launchd "o launchd recusou o agente $LABEL"
  launchctl kickstart -k "$(domain)/$LABEL" >/dev/null 2>&1 || true
}

svc_restart() {
  [ "$1" = "$LABEL" ] || fail unsupported "no macOS só o Dita Server ($LABEL) é gerenciado"
  launchctl kickstart -k "$(domain)/$LABEL" || fail launchd "não consegui reiniciar $LABEL"
}

svc_logs() {
  if [ -f "$LOGFILE" ]; then tail -n "$2" "$LOGFILE"; else say "sem log ainda"; fi
}

svc_remove() {
  launchctl bootout "$(domain)/$LABEL" >/dev/null 2>&1 || true
  [ -f "$PLIST" ] && safe_rm "$PLIST"
  return 0
}

linger_status() { printf 'n/a'; }

cmd_linger() {
  say "no macOS o agente sobe quando você entra na sua conta"
  printf 'DITA_RESULT {"ok":true,"linger":"n/a"}\n'
}
