#!/usr/bin/env bash
# shellcheck disable=SC2016,SC2034 # as condições do check são avaliadas depois (eval), com as variáveis do momento
# Testa os scripts remotos aqui mesmo, sem rede e sem tocar no sistema: HOME temporário e systemctl,
# loginctl, journalctl, launchctl, curl e tailscale falsos no PATH (só registram as chamadas).
# Uso: bash relay/deploy/remote/test.sh      (precisa de node 22.6+ e tar)
set -Eeuo pipefail

HERE="$(cd "$(dirname "$0")" && pwd)"
RELAY="$(cd "$HERE/../.." && pwd)"
WORK="$(mktemp -d)"
SRV=""
cleanup() {
  if [ -n "$SRV" ]; then
    kill "$SRV" 2>/dev/null || true
    wait "$SRV" 2>/dev/null || true
  fi
  rm -rf "$WORK"
}
trap cleanup EXIT
FAILS=0

ok() { printf '  ok  %s\n' "$1"; }
no() {
  printf '  FALHOU  %s\n' "$1"
  FAILS=$((FAILS + 1))
}
check() { if eval "$2"; then ok "$1"; else no "$1"; fi; }

fakebin() {
  local bin="$WORK/bin"
  mkdir -p "$bin"
  for c in systemctl loginctl journalctl launchctl tailscale; do
    cat >"$bin/$c" <<EOF
#!/usr/bin/env bash
echo "$c \$*" >>"$WORK/calls"
case "$c \$1" in
  "systemctl --user") [ "\${2:-}" = is-active ] && echo active ;;
  "loginctl show-user") echo no ;;
  "launchctl print") [ "\${2:-}" != "\${2#gui/}" ] && echo "state = running" ;;
esac
exit 0
EOF
    chmod +x "$bin/$c"
  done
  # curl falso: o "relay" responde se o env existir
  cat >"$bin/curl" <<EOF
#!/usr/bin/env bash
echo "curl \$*" >>"$WORK/calls"
[ -n "\${FAKE_DOWN:-}" ] && exit 7
exit 0
EOF
  chmod +x "$bin/curl"
  ln -sf "$(command -v node)" "$bin/node"
  printf '%s' "$bin"
}

bundle() {
  local out="$1/.cache/dita-server"
  mkdir -p "$out"
  tar -czf "$out/bundle.tgz" -C "$RELAY" src package.json
}

run() {
  # run <os> <home> <comando...>
  local os="$1" home="$2"
  shift 2
  cat "$HERE/$os.sh" "$HERE/lib.sh" |
    HOME="$home" XDG_CONFIG_HOME="$home/.config" XDG_RUNTIME_DIR="$home/.runtime" \
      USER=pessoa PATH="$BIN:/usr/bin:/bin" bash -s -- "$@"
}

BIN="$(fakebin)"

echo "Linux: instalação nova"
H="$WORK/home-linux"
mkdir -p "$H"
OUT="$(run linux "$H" inspect)"
check "inspect sem Dita" '[[ "$OUT" == *"\"layout\":\"none\""* && "$OUT" == *"\"nodeOk\":true"* ]]'
bundle "$H"
OUT="$(run linux "$H" install 3140 'Meu PC; rm -rf /')"
check "instalou" '[[ "$OUT" == *"DITA_RESULT {\"ok\":true"* ]]'
check "app copiado" '[ -f "$H/.local/share/dita-server/app/src/server.ts" ]'
check "env 0600" '[ "$(stat -c %a "$H/.config/dita-server/env" 2>/dev/null || stat -f %Lp "$H/.config/dita-server/env")" = 600 ]'
check "token não aparece na saída" '! grep -q "$(grep VOICE_RELAY_TOKEN "$H/.config/dita-server/env" | cut -d= -f2)" <<<"$OUT"'
check "nome sanitizado" 'grep -q "^VOICE_RELAY_NAME=\"Meu PC rm -rf \"" "$H/.config/dita-server/env"'
check "só escuta local" 'grep -q "^VOICE_RELAY_HOST=127.0.0.1$" "$H/.config/dita-server/env"'
check "unit do usuário" 'grep -q "ExecStart=.*src/server.ts" "$H/.config/systemd/user/dita-server.service"'
check "pacote apagado" '[ ! -f "$H/.cache/dita-server/bundle.tgz" ]'
check "nunca sudo" '! grep -q sudo "$WORK/calls"'
TOKEN1="$(grep VOICE_RELAY_TOKEN "$H/.config/dita-server/env")"
bundle "$H"
run linux "$H" install 3140 X >/dev/null
check "reinstalar mantém o token" '[ "$TOKEN1" = "$(grep VOICE_RELAY_TOKEN "$H/.config/dita-server/env")" ]'
bundle "$H"
OUT="$(run linux "$H" update)"
check "atualizar" '[[ "$OUT" == *"\"layout\":\"dita-server\""* ]]'
OUT="$(run linux "$H" linger || true)"
check "linger pede sudo como comando" '[[ "$OUT" == "DITA_ERROR needs_sudo sudo loginctl enable-linger"* ]] || [[ "$OUT" == *"DITA_RESULT"* ]]'
bundle "$H"
OUT="$(FAKE_DOWN=1 run linux "$H" update || true)"
check "relay novo fora do ar volta a versão anterior" '[[ "$OUT" == *"DITA_ERROR rolled_back"* ]] && [ -f "$H/.local/share/dita-server/app/src/server.ts" ]'
OUT="$(run linux "$H" uninstall)"
check "desinstalar remove só o Dita" '[ ! -e "$H/.local/share/dita-server" ] && [ ! -e "$H/.config/dita-server" ] && [ ! -e "$H/.config/systemd/user/dita-server.service" ]'

echo "Linux: adota um voice-relay antigo"
H="$WORK/home-vr"
mkdir -p "$H/.local/share/voice-relay/app/src" "$H/.local/share/voice-relay/app/node_modules/transcribe-cpp" "$H/.config/voice-relay" "$H/.config/systemd/user" "$H/.config/outro"
printf 'console.log("velho")\n' >"$H/.local/share/voice-relay/app/src/server.ts"
printf '{"version":"0.1.0"}\n' >"$H/.local/share/voice-relay/app/package.json"
printf 'VOICE_RELAY_TOKEN=segredo-antigo\nVOICE_RELAY_PORT=3199\n' >"$H/.config/voice-relay/env"
printf '[Service]\nExecStart=/x\n' >"$H/.config/systemd/user/voice-relay.service"
printf 'não mexa\n' >"$H/.config/outro/arquivo"
OUT="$(run linux "$H" inspect)"
check "detecta voice-relay" '[[ "$OUT" == *"\"layout\":\"voice-relay\""* && "$OUT" == *"\"version\":\"0.1.0\""* && "$OUT" == *"\"port\":\"3199\""* ]]'
bundle "$H"
OUT="$(run linux "$H" install 3140 X || true)"
check "instalar por cima recusa" '[[ "$OUT" == *"DITA_ERROR adopt_existing"* ]]'
VR_OVERRIDE="$H/.config/systemd/user/voice-relay.service.d/zz-dita-rust.conf"
mkdir -p "$(dirname "$VR_OVERRIDE")"
printf '[Service]\n' >"$VR_OVERRIDE"
OUT="$(run linux "$H" update || true)"
check "instalador remoto reconhece o relay Rust" '[[ "$OUT" == *"DITA_ERROR runtime_native"* ]] && grep -q velho "$H/.local/share/voice-relay/app/src/server.ts"'
rm -f "$VR_OVERRIDE"
bundle "$H"
OUT="$(run linux "$H" update)"
check "atualiza o código" 'grep -q "\"version\"" "$H/.local/share/voice-relay/app/package.json" && ! grep -q velho "$H/.local/share/voice-relay/app/src/server.ts"'
check "env e unit intactos" 'grep -q segredo-antigo "$H/.config/voice-relay/env" && grep -q "ExecStart=/x" "$H/.config/systemd/user/voice-relay.service"'
check "outros node_modules ficam" '[ -d "$H/.local/share/voice-relay/app/node_modules/transcribe-cpp" ]'
check "reinicia o voice-relay" 'grep -q "systemctl --user restart voice-relay.service" "$WORK/calls"'
printf '[Service]\n' >"$VR_OVERRIDE"
run linux "$H" uninstall >/dev/null
check "desinstalar remove o override do relay Rust" '[ ! -f "$VR_OVERRIDE" ]'
check "desinstalar mantém a config antiga" '[ -f "$H/.config/voice-relay/env" ] && [ ! -e "$H/.local/share/voice-relay/app" ] && [ -f "$H/.config/outro/arquivo" ]'

echo "macOS: agente do launchd"
H="$WORK/home-mac"
mkdir -p "$H"
bundle "$H"
OUT="$(run macos "$H" install 3140 Mac)"
check "instalou" '[[ "$OUT" == *"DITA_RESULT {\"ok\":true"* ]]'
check "plist e run.sh" '[ -f "$H/Library/LaunchAgents/dev.barreto.dita.server.plist" ] && [ -x "$H/.local/share/dita-server/run.sh" ]'
check "bootstrap no launchd" 'grep -q "launchctl bootstrap" "$WORK/calls"'
OUT="$(run macos "$H" inspect)"
check "inspect ativo" '[[ "$OUT" == *"\"service\":\"active\""* ]]'
run macos "$H" uninstall >/dev/null
check "desinstalou" '[ ! -e "$H/Library/LaunchAgents/dev.barreto.dita.server.plist" ] && [ ! -e "$H/.local/share/dita-server" ]'

echo "Proteções"
OUT="$(run linux "$WORK/home-x" nada || true)"
check "comando desconhecido" '[[ "$OUT" == "DITA_ERROR bad_args"* ]]'
OUT="$(run linux "$WORK/home-x" pair-decide 'x;id' approve || true)"
check "pair sem instalação" '[[ "$OUT" == "DITA_ERROR not_installed"* ]]'

echo "Celulares e perfil pela API local (relay falso)"
H="$WORK/home-admin"
PORT_FILE="$WORK/admin-relay.port"
mkdir -p "$H/.local/share/voice-relay/app/src" "$H/.config/voice-relay"
printf 'x\n' >"$H/.local/share/voice-relay/app/src/server.ts"
printf '{"version":"0.3.0"}\n' >"$H/.local/share/voice-relay/app/package.json"
node -e '
const http = require("http");
let profile = { version: 3, updatedAt: 1, profile: { language: "pt-BR" } };
const server = http.createServer((req, res) => {
  const send = (s, b) => { res.writeHead(s, { "content-type": "application/json" }); res.end(JSON.stringify(b)); };
  if (req.headers.authorization !== "Bearer tok-admin") return send(401, { error: "unauthorized" });
  if (req.url === "/v1/admin/devices") return send(200, { devices: [{ id: "0123456789abcdef", name: "Galaxy S24+", createdAt: "a" }] });
  if (req.url === "/v1/admin/devices/0123456789abcdef" && req.method === "DELETE") return send(200, { ok: true });
  if (req.url.startsWith("/v1/admin/devices/")) return send(404, { error: "unknown_device" });
  if (req.url === "/v1/profile" && req.method === "GET") return send(200, profile);
  if (req.url === "/v1/profile" && req.method === "PUT") {
    let b = ""; req.on("data", (c) => (b += c)); req.on("end", () => {
      const j = JSON.parse(b);
      if (j.baseVersion !== profile.version) return send(409, { error: "conflict", ...profile });
      profile = { version: profile.version + 1, updatedAt: j.updatedAt, profile: j.profile };
      send(200, profile);
    });
    return;
  }
  send(404, { error: "not_found" });
});
server.listen(0, "127.0.0.1", () => console.log(server.address().port));
setTimeout(() => process.exit(0), 20000);
' > "$PORT_FILE" &
SRV=$!
for attempt in {1..50}; do
  [ -s "$PORT_FILE" ] && break
  kill -0 "$SRV" || break
  sleep 0.1
done
PORT="$(cat "$PORT_FILE")"
[[ "$PORT" =~ ^[0-9]+$ ]] || { echo 'O relay de teste não anunciou a porta.' >&2; exit 1; }
printf 'VOICE_RELAY_TOKEN=tok-admin\nVOICE_RELAY_PORT=%s\n' "$PORT" >"$H/.config/voice-relay/env"
OUT="$(run linux "$H" devices)"
check "lista os celulares" '[[ "$OUT" == *"DITA_RESULT {\"devices\":[{\"id\":\"0123456789abcdef\""* ]]'
OUT="$(run linux "$H" revoke 0123456789abcdef)"
check "desconecta" '[[ "$OUT" == *"DITA_RESULT {\"ok\":true}"* ]]'
OUT="$(run linux "$H" revoke ffffffffffffffff || true)"
check "celular desconhecido" '[[ "$OUT" == *"DITA_ERROR unknown_device"* ]]'
OUT="$(run linux "$H" revoke 'x;id' || true)"
check "id inválido não chega na API" '[[ "$OUT" == *"DITA_ERROR bad_args"* ]]'
OUT="$(run linux "$H" profile-get)"
check "lê o perfil" '[[ "$OUT" == *"\"version\":3"* ]]'
B64="$(printf '{"baseVersion":3,"updatedAt":9,"profile":{"language":"en-US"}}' | base64 | tr -d '\n')"
OUT="$(run linux "$H" profile-put "$B64")"
check "salva o perfil" '[[ "$OUT" == *"\"saved\":true"* && "$OUT" == *"en-US"* ]]'
OUT="$(run linux "$H" profile-put "$B64")"
check "conflito volta com o atual" '[[ "$OUT" == *"\"saved\":false"* && "$OUT" == *"\"version\":4"* ]]'
OUT="$(run linux "$H" profile-put 'não é base64' || true)"
check "perfil inválido" '[[ "$OUT" == *"DITA_ERROR bad_args"* ]]'
if [ "$FAILS" -gt 0 ]; then
  echo "$FAILS falha(s)"
  exit 1
fi
echo "tudo certo"
