# shellcheck shell=bash
# shellcheck disable=SC2034 # NODE_FLAG é lido pelo arquivo de cada sistema (svc_install)
# Dita Server, parte comum (Linux e macOS). O Dita Desktop envia `<sistema>.sh` + este arquivo pelo stdin
# do ssh (`bash -s -- <comando> [args]`); nada disso fica salvo no computador remoto.
#
# Regras:
#   - só mexe nos próprios caminhos: ~/.local/share/dita-server, ~/.config/dita-server, ~/.cache/dita-server,
#     e, ao adotar uma instalação antiga, ~/.local/share/voice-relay/app e o serviço voice-relay;
#   - nunca usa sudo nem gerenciador de pacotes;
#   - nunca imprime o token (ele é gerado aqui, com o próprio node, e vai direto para o env com 0600);
#   - é idempotente: rodar de novo deixa tudo igual.
#
# Saída: linhas "· texto" de progresso, e no fim uma linha "DITA_RESULT {json}" ou "DITA_ERROR <código> <mensagem>".
#
# Comandos: inspect | install <porta> <nome> | update | restart | logs [linhas] | uninstall | linger
#           serve <porta-https> | pair-secret | pair-requests | pair-decide <id> approve|deny
#           devices | revoke <id> | profile-get | profile-put <perfil em base64>

set -Eeuo pipefail
umask 077

DS_ROOT="$HOME/.local/share/dita-server"
DS_APP="$DS_ROOT/app"
DS_CONF="$HOME/.config/dita-server"
DS_CACHE="$HOME/.cache/dita-server"
BUNDLE="$DS_CACHE/bundle.tgz"
VR_APP="$HOME/.local/share/voice-relay/app"
VR_CONF="$HOME/.config/voice-relay"
VR_RUST_OVERRIDE="$HOME/.config/systemd/user/voice-relay.service.d/zz-dita-rust.conf"
NODE_MIN_MINOR_22=6

say() { printf '· %s\n' "$*"; }
fail() {
  local code="$1"
  shift
  printf 'DITA_ERROR %s %s\n' "$code" "$*"
  exit 3
}

json_str() {
  local s="${1-}"
  s="${s//\\/\\\\}"
  s="${s//\"/\\\"}"
  s="$(printf '%s' "$s" | tr -d '\000-\037')"
  printf '"%s"' "$s"
}

# Remove só caminhos do próprio Dita.
safe_rm() {
  local p="$1"
  [ -n "$HOME" ] && [ "$HOME" != "/" ] || fail unsafe_path "HOME inválido"
  case "$p" in
    "$DS_ROOT" | "$DS_ROOT"/* | "$DS_CONF" | "$DS_CONF"/* | "$DS_CACHE" | "$DS_CACHE"/* | "$VR_APP" | "$VR_APP"/*) ;;
    "$HOME/.config/systemd/user/dita-server.service" | "$HOME/.config/systemd/user/voice-relay.service" | "$VR_RUST_OVERRIDE") ;;
    "$HOME/Library/LaunchAgents/dev.barreto.dita.server.plist") ;;
    *) fail unsafe_path "recusei apagar $p (fora das pastas do Dita)" ;;
  esac
  rm -rf -- "$p"
}

env_get() {
  local key="$1" file="$2" v
  [ -f "$file" ] || return 0
  v="$(grep -E "^${key}=" "$file" | tail -n 1 | cut -d= -f2- || true)"
  v="${v%\"}"
  v="${v#\"}"
  printf '%s' "$v"
}

pkg_version() {
  [ -f "$1/package.json" ] || return 0
  sed -n 's/.*"version"[[:space:]]*:[[:space:]]*"\([^"]*\)".*/\1/p' "$1/package.json" | head -n 1
}

# ---------- node ----------

NODE=""
NODE_VERSION=""
NODE_FLAG=""

node_ok_version() {
  # v22.18.0 → ok se >= 22.6 (22.6–22.17 e 23.0–23.5 precisam de --experimental-strip-types)
  local v="${1#v}" major minor
  major="${v%%.*}"
  minor="${v#*.}"
  minor="${minor%%.*}"
  case "$major$minor" in *[!0-9]*) return 1 ;; esac
  [ "$major" -gt 22 ] || { [ "$major" -eq 22 ] && [ "$minor" -ge "$NODE_MIN_MINOR_22" ]; }
}

node_flag_for() {
  local v="${1#v}" major minor
  major="${v%%.*}"
  minor="${v#*.}"
  minor="${minor%%.*}"
  if { [ "$major" -eq 22 ] && [ "$minor" -lt 18 ]; } || { [ "$major" -eq 23 ] && [ "$minor" -lt 6 ]; }; then
    printf '%s' "--experimental-strip-types"
  fi
}

find_node() {
  local c v best=""
  local cands=()
  if command -v mise >/dev/null 2>&1; then
    c="$(mise which node 2>/dev/null || true)"
    [ -n "$c" ] && cands+=("$c")
  fi
  c="$(command -v node 2>/dev/null || true)"
  [ -n "$c" ] && cands+=("$c")
  local d
  for d in "$HOME"/.nvm/versions/node/*/bin "$HOME"/.local/share/mise/installs/node/*/bin "$HOME"/.local/share/fnm/node-versions/*/installation/bin; do
    [ -x "$d/node" ] && cands+=("$d/node")
  done
  cands+=("$HOME/.volta/bin/node" /opt/homebrew/bin/node /usr/local/bin/node /usr/bin/node)
  for c in "${cands[@]}"; do
    [ -x "$c" ] || continue
    v="$("$c" -v 2>/dev/null </dev/null || true)"
    [ -n "$v" ] || continue
    [ -z "$best" ] && best="$c|$v"
    if node_ok_version "$v"; then
      NODE="$c"
      NODE_VERSION="$v"
      NODE_FLAG="$(node_flag_for "$v")"
      return 0
    fi
  done
  # achou um node velho: guarda a versão para explicar
  if [ -n "$best" ]; then NODE_VERSION="${best#*|}"; fi
  return 1
}

require_node() {
  if ! find_node; then
    if [ -n "$NODE_VERSION" ]; then
      fail node_old "Node.js $NODE_VERSION é antigo; o Dita precisa do 22.6 ou mais novo (22.18+ recomendado)"
    fi
    fail node_missing "Node.js não encontrado neste computador"
  fi
}

# ---------- instalação existente ----------

LAYOUT=none
APP=""
ENVF=""
SVC=""

detect_layout() {
  if [ -f "$DS_CONF/env" ] || [ -f "$DS_APP/src/server.ts" ]; then
    LAYOUT=dita-server
    APP="$DS_APP"
    ENVF="$DS_CONF/env"
    SVC="$(svc_name dita-server)"
  elif [ -f "$VR_APP/src/server.ts" ] || svc_exists voice-relay; then
    LAYOUT=voice-relay
    APP="$VR_APP"
    ENVF="$VR_CONF/env"
    SVC=voice-relay
  else
    LAYOUT=none
  fi
}

# O serviço Linux integrado ao Desktop lê porta e chave do mesmo arquivo da janela.
desktop_setting() {
  [ "$LAYOUT" = voice-relay ] || return 1
  local f="${XDG_CONFIG_HOME:-$HOME/.config}/dev.barreto.dita.desktop/config.json"
  [ -f "$f" ] && [ -n "$NODE" ] || return 1
  "$NODE" -e 'try { const cfg = JSON.parse(require("node:fs").readFileSync(process.argv[1], "utf8"));
    if (cfg.linuxUserService !== true || !cfg[process.argv[2]]) process.exit(1);
    process.stdout.write(String(cfg[process.argv[2]])); } catch { process.exit(1); }' "$f" "$1" </dev/null
}

relay_port() {
  local p
  if desktop_setting relayPort; then return; fi
  p="$(env_get VOICE_RELAY_PORT "$ENVF")"
  printf '%s' "${p:-3140}"
}

healthy() {
  local port="$1"
  if command -v curl >/dev/null 2>&1; then
    curl -fsS -m 3 "http://127.0.0.1:$port/healthz" >/dev/null 2>&1
  elif [ -n "$NODE" ]; then
    "$NODE" -e "fetch('http://127.0.0.1:'+process.argv[1]+'/healthz').then(r=>process.exit(r.ok?0:1),()=>process.exit(1))" "$port" </dev/null >/dev/null 2>&1
  else
    return 1
  fi
}

wait_healthy() {
  local port="$1"
  local _
  for _ in 1 2 3 4 5 6 7 8 9 10 11 12 13 14 15; do
    if healthy "$port"; then return 0; fi
    sleep 1
  done
  return 1
}

# ---------- pacote do relay ----------

STAGE=""

extract_bundle() {
  [ -f "$BUNDLE" ] || fail bundle_missing "pacote do relay não chegou em $BUNDLE"
  STAGE="$DS_CACHE/stage"
  safe_rm "$STAGE"
  mkdir -p "$STAGE"
  tar -xzf "$BUNDLE" -C "$STAGE" || fail bundle_bad "não consegui abrir o pacote do relay"
  [ -f "$STAGE/src/server.ts" ] && [ -f "$STAGE/package.json" ] || fail bundle_bad "pacote do relay incompleto"
}

cleanup_bundle() {
  safe_rm "$STAGE"
  safe_rm "$BUNDLE"
}

write_env() {
  local port="$1" name="$2" token
  mkdir -p "$DS_CONF"
  chmod 700 "$DS_CONF"
  if [ -f "$DS_CONF/env" ]; then
    say "configuração existente mantida ($DS_CONF/env)"
    chmod 600 "$DS_CONF/env"
    return 0
  fi
  token="$("$NODE" -e "process.stdout.write(require('crypto').randomBytes(32).toString('hex'))" </dev/null)"
  [ "${#token}" -eq 64 ] || fail token "não consegui gerar o token"
  {
    printf 'VOICE_RELAY_TOKEN=%s\n' "$token"
    printf 'VOICE_RELAY_HOST=127.0.0.1\n'
    printf 'VOICE_RELAY_PORT=%s\n' "$port"
    printf 'VOICE_RELAY_NAME="%s"\n' "$name"
    printf 'VOICE_RELAY_DEVICES_FILE=%s\n' "$DS_CONF/devices.json"
    printf 'VOICE_RELAY_PROFILE_FILE=%s\n' "$DS_CONF/profile.json"
    printf 'VOICE_CODEX_HOME=%s\n' "$HOME/.codex"
    printf 'VOICE_CLAUDE_CONFIG_DIR=%s\n' "$HOME/.claude"
    printf 'VOICE_DEFAULT_LANGUAGE=pt-BR\n'
    printf 'NODE_NO_WARNINGS=1\n'
  } >"$DS_CONF/env.tmp"
  token=""
  chmod 600 "$DS_CONF/env.tmp"
  mv -f "$DS_CONF/env.tmp" "$DS_CONF/env"
  say "configuração criada com token novo ($DS_CONF/env, 0600)"
}

# ---------- comandos ----------

cmd_inspect() {
  local os arch kernel nodeok=false port="" ver="" status=missing health=false ts=false
  os="$(uname -s)"
  arch="$(uname -m)"
  kernel="$(uname -r)"
  if find_node; then nodeok=true; fi
  detect_layout
  if [ "$LAYOUT" != none ]; then
    port="$(relay_port)"
    ver="$(pkg_version "$APP")"
    status="$(svc_status "$SVC")"
    if healthy "$port"; then health=true; fi
  fi
  command -v tailscale >/dev/null 2>&1 && ts=true
  printf 'DITA_RESULT {"os":%s,"arch":%s,"kernel":%s,"user":%s,"node":%s,"nodePath":%s,"nodeOk":%s,"layout":%s,"version":%s,"service":%s,"port":%s,"healthy":%s,"linger":%s,"tailscaleCli":%s}\n' \
    "$(json_str "$os")" "$(json_str "$arch")" "$(json_str "$kernel")" "$(json_str "$(id -un)")" \
    "$(json_str "$NODE_VERSION")" "$(json_str "$NODE")" "$nodeok" "$(json_str "$LAYOUT")" "$(json_str "$ver")" \
    "$(json_str "$status")" "$(json_str "$port")" "$health" "$(json_str "$(linger_status)")" "$ts"
}

cmd_install() {
  local port="${1:-3140}" name="${2:-Dita Server}"
  case "$port" in '' | *[!0-9]*) fail bad_args "porta inválida" ;; esac
  name="$(printf '%s' "$name" | tr -cd 'A-Za-z0-9 ._()-' | cut -c1-60)"
  require_node
  say "Node.js $NODE_VERSION em $NODE"
  detect_layout
  if [ "$LAYOUT" = voice-relay ]; then
    fail adopt_existing "já existe um voice-relay em $VR_APP; use Atualizar para manter a configuração dele"
  fi
  extract_bundle
  mkdir -p "$DS_ROOT"
  chmod 700 "$DS_ROOT"
  safe_rm "$DS_ROOT/app.new"
  mv "$STAGE" "$DS_ROOT/app.new"
  if [ -d "$DS_APP" ]; then
    safe_rm "$DS_ROOT/app.prev"
    mv "$DS_APP" "$DS_ROOT/app.prev"
  fi
  mv "$DS_ROOT/app.new" "$DS_APP"
  say "relay v$(pkg_version "$DS_APP") copiado para $DS_APP"
  write_env "$port" "$name"
  detect_layout
  port="$(relay_port)"
  svc_install
  say "serviço registrado e iniciado"
  cleanup_bundle
  if wait_healthy "$port"; then
    say "relay respondendo em 127.0.0.1:$port"
  else
    fail not_healthy "o serviço subiu mas não respondeu em 127.0.0.1:$port; veja os logs"
  fi
  printf 'DITA_RESULT {"ok":true,"layout":"dita-server","version":%s,"port":%s,"linger":%s}\n' \
    "$(json_str "$(pkg_version "$DS_APP")")" "$(json_str "$port")" "$(json_str "$(linger_status)")"
}

cmd_update() {
  local port old
  detect_layout
  [ "$LAYOUT" != none ] || fail not_installed "não achei o Dita neste computador"
  if [ "$LAYOUT" = voice-relay ] && [ -f "$VR_RUST_OVERRIDE" ]; then
    safe_rm "$BUNDLE"
    fail runtime_native "o relay ativo é Rust; atualize o binário com deploy/install.sh --rust no servidor"
  fi
  require_node
  extract_bundle
  port="$(relay_port)"
  old="$(pkg_version "$APP")"
  if [ "$LAYOUT" = dita-server ]; then
    safe_rm "$DS_ROOT/app.new"
    mv "$STAGE" "$DS_ROOT/app.new"
    safe_rm "$DS_ROOT/app.prev"
    mv "$DS_APP" "$DS_ROOT/app.prev"
    mv "$DS_ROOT/app.new" "$DS_APP"
    svc_install
  else
    # voice-relay adotado: troca só o código (src, package.json, ws); env, token, aparelhos e unit ficam
    safe_rm "$VR_APP/src.prev"
    mv "$VR_APP/src" "$VR_APP/src.prev"
    cp -R "$STAGE/src" "$VR_APP/src"
    cp "$VR_APP/package.json" "$VR_APP/src.prev/.package.json.prev"
    cp "$STAGE/package.json" "$VR_APP/package.json"
    if [ -d "$STAGE/node_modules/ws" ]; then
      mkdir -p "$VR_APP/node_modules"
      safe_rm "$VR_APP/node_modules/ws"
      cp -R "$STAGE/node_modules/ws" "$VR_APP/node_modules/ws"
    fi
    svc_restart "$SVC"
  fi
  say "código trocado: v$old → v$(pkg_version "$APP") (configuração mantida em $ENVF)"
  cleanup_bundle
  if wait_healthy "$port"; then
    say "relay respondendo em 127.0.0.1:$port"
  else
    say "o relay novo não respondeu; voltando para v$old"
    if [ "$LAYOUT" = dita-server ] && [ -d "$DS_ROOT/app.prev" ]; then
      safe_rm "$DS_APP"
      mv "$DS_ROOT/app.prev" "$DS_APP"
      svc_install
    elif [ -d "$VR_APP/src.prev" ]; then
      safe_rm "$VR_APP/src"
      mv "$VR_APP/src.prev" "$VR_APP/src"
      [ -f "$VR_APP/src/.package.json.prev" ] && mv "$VR_APP/src/.package.json.prev" "$VR_APP/package.json"
      svc_restart "$SVC"
    fi
    fail rolled_back "a versão nova não respondeu em 127.0.0.1:$port; a anterior (v$old) foi restaurada"
  fi
  printf 'DITA_RESULT {"ok":true,"layout":%s,"version":%s,"previous":%s,"port":%s}\n' \
    "$(json_str "$LAYOUT")" "$(json_str "$(pkg_version "$APP")")" "$(json_str "$old")" "$(json_str "$port")"
}

cmd_restart() {
  detect_layout
  [ "$LAYOUT" != none ] || fail not_installed "não achei o Dita neste computador"
  find_node || true
  svc_restart "$SVC"
  if wait_healthy "$(relay_port)"; then say "relay respondendo"; else fail not_healthy "reiniciou mas não respondeu; veja os logs"; fi
  printf 'DITA_RESULT {"ok":true}\n'
}

cmd_logs() {
  local n="${1:-200}"
  case "$n" in '' | *[!0-9]*) n=200 ;; esac
  detect_layout
  [ "$LAYOUT" != none ] || fail not_installed "não achei o Dita neste computador"
  svc_logs "$SVC" "$n"
  printf 'DITA_RESULT {"ok":true}\n'
}

cmd_uninstall() {
  detect_layout
  case "$LAYOUT" in
    none) say "nada instalado" ;;
    dita-server)
      svc_remove "$SVC"
      safe_rm "$DS_ROOT"
      safe_rm "$DS_CONF"
      say "Dita Server removido ($DS_ROOT, $DS_CONF e o serviço)"
      ;;
    voice-relay)
      safe_rm "$VR_RUST_OVERRIDE"
      svc_remove voice-relay
      safe_rm "$VR_APP"
      say "voice-relay removido ($VR_APP e o serviço); a configuração em $VR_CONF ficou"
      ;;
  esac
  safe_rm "$DS_CACHE"
  say "o tailscale serve deste computador não foi alterado"
  printf 'DITA_RESULT {"ok":true}\n'
}

cmd_serve() {
  local https="$1" port ts
  case "$https" in '' | *[!0-9]*) fail bad_args "porta HTTPS inválida" ;; esac
  detect_layout
  [ "$LAYOUT" != none ] || fail not_installed "instale o Dita antes"
  port="$(relay_port)"
  ts="$(command -v tailscale || true)"
  [ -n "$ts" ] || fail no_tailscale "a CLI tailscale não está no PATH deste computador"
  if ! "$ts" serve --bg --https="$https" "http://127.0.0.1:$port" </dev/null 2>&1; then
    fail serve_failed "tailscale serve falhou (no Linux pode precisar de: sudo tailscale set --operator=$(id -un))"
  fi
  printf 'DITA_RESULT {"ok":true,"https":%s}\n' "$(json_str "$https")"
}

# Pareamento, celulares pareados e perfil do teclado com este computador como servidor: fala com a API
# local (127.0.0.1 + token mestre daqui). O token nunca sai: vai para o node por variável de ambiente.
# O perfil (profile-put) chega em base64 como argumento e é conferido como JSON antes de ir para a API.
admin_api() {
  detect_layout
  [ "$LAYOUT" != none ] || fail not_installed "o Dita não está instalado aqui"
  require_node
  DITA_PORT="$(relay_port)" DITA_TOKEN="$(desktop_setting token || env_get VOICE_RELAY_TOKEN "$ENVF")" "$NODE" --input-type=module -e '
const [, cmd, a1, a2] = process.argv;
const h = { authorization: "Bearer " + process.env.DITA_TOKEN };
const root = "http://127.0.0.1:" + process.env.DITA_PORT;
const pair = root + "/v1/admin/pair";
const bad = (m) => { console.log("DITA_ERROR bad_args " + m); process.exit(3); };
let r;
try {
  if (cmd === "secret") r = await fetch(pair + "/secret", { method: "POST", headers: h });
  else if (cmd === "requests") r = await fetch(pair + "/requests", { headers: h });
  else if (cmd === "decide") {
    if (!/^[0-9a-f]{32}$/.test(a1 ?? "")) bad("pedido inválido");
    r = await fetch(pair + "/requests/" + a1 + "/" + (a2 === "approve" ? "approve" : "deny"), { method: "POST", headers: h });
  } else if (cmd === "devices") r = await fetch(root + "/v1/admin/devices", { headers: h });
  else if (cmd === "revoke") {
    if (!/^[0-9a-f]{16}$/.test(a1 ?? "")) bad("aparelho inválido");
    r = await fetch(root + "/v1/admin/devices/" + a1, { method: "DELETE", headers: h });
  } else if (cmd === "profile-get") r = await fetch(root + "/v1/profile", { headers: h });
  else if (cmd === "profile-put") {
    if (!/^[A-Za-z0-9+\/]+={0,2}$/.test(a1 ?? "")) bad("perfil inválido");
    let body;
    try { body = JSON.stringify(JSON.parse(Buffer.from(a1, "base64").toString("utf8"))); } catch { bad("perfil inválido"); }
    r = await fetch(root + "/v1/profile", { method: "PUT", headers: { ...h, "content-type": "application/json" }, body });
  } else bad("comando inválido");
} catch { console.log("DITA_ERROR relay_down o Dita não responde aqui"); process.exit(3); }
const t = await r.text();
let v = null;
try { v = JSON.parse(t); } catch {}
if (cmd === "profile-put" && (r.status === 200 || r.status === 409)) { console.log("DITA_RESULT " + JSON.stringify({ saved: r.status === 200, state: v })); process.exit(0); }
if (!r.ok) { console.log(r.status === 404 && cmd === "revoke" ? "DITA_ERROR unknown_device esse celular não está mais pareado aqui" : "DITA_ERROR pair_failed HTTP " + r.status); process.exit(3); }
console.log("DITA_RESULT " + JSON.stringify(v));
' "$@" </dev/null
}

main() {
  exec </dev/null
  local cmd="${1:-}"
  shift || true
  case "$cmd" in
    inspect) cmd_inspect ;;
    install) cmd_install "$@" ;;
    update) cmd_update ;;
    restart) cmd_restart ;;
    logs) cmd_logs "$@" ;;
    uninstall) cmd_uninstall ;;
    linger) cmd_linger ;;
    serve) cmd_serve "$@" ;;
    pair-secret) admin_api secret ;;
    pair-requests) admin_api requests ;;
    pair-decide) admin_api decide "$@" ;;
    devices) admin_api devices ;;
    revoke) admin_api revoke "$@" ;;
    profile-get) admin_api profile-get ;;
    profile-put) admin_api profile-put "$@" ;;
    *) fail bad_args "comando desconhecido: $cmd" ;;
  esac
}

main "$@"
