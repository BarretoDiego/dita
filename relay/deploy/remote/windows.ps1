# Dita Server no Windows (OpenSSH): tarefa agendada ao entrar na conta, sem administrador.
# O Dita Desktop envia este arquivo pelo stdin do ssh e o roda como scriptblock; nada fica salvo além do Dita.
#
# Regras: só mexe em %LOCALAPPDATA%\dita-server, %USERPROFILE%\.cache\dita-server e na tarefa "Dita Server";
# nunca pede administrador nem instala pacotes; nunca imprime o token; é idempotente.
# Saída: linhas "· texto", e no fim "DITA_RESULT {json}" ou "DITA_ERROR <código> <mensagem>".
# Comandos: inspect | install <porta> <nome> | update | restart | logs [linhas] | uninstall | linger
#           serve <porta-https> | pair-secret | pair-requests | pair-decide <id> approve|deny
#           devices | revoke <id> | profile-get | profile-put <perfil em base64>
param([string]$Cmd = '', [string]$A1 = '', [string]$A2 = '')

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
try { [Console]::OutputEncoding = New-Object System.Text.UTF8Encoding $false } catch { }

$Root = Join-Path $env:LOCALAPPDATA 'dita-server'
$App = Join-Path $Root 'app'
$Conf = Join-Path $Root 'conf'
$EnvF = Join-Path $Conf 'env'
$Log = Join-Path $Root 'server.log'
$Cache = Join-Path $HOME '.cache\dita-server'
$Bundle = Join-Path $Cache 'bundle.tgz'
$TaskName = 'Dita Server'
$Utf8 = New-Object System.Text.UTF8Encoding $false

function Say([string]$m) { Write-Output "· $m" }
function Fail([string]$code, [string]$m) { Write-Output "DITA_ERROR $code $m"; exit 3 }
function Result($obj) { Write-Output ('DITA_RESULT ' + ($obj | ConvertTo-Json -Compress)) }

function Safe-Remove([string]$p) {
  $full = [IO.Path]::GetFullPath($p)
  $ok = @($Root, $Cache) | Where-Object { $full -eq $_ -or $full.StartsWith($_ + '\') }
  if (-not $ok) { Fail 'unsafe_path' "recusei apagar $full (fora das pastas do Dita)" }
  if (Test-Path -LiteralPath $full) { Remove-Item -LiteralPath $full -Recurse -Force }
}

function Write-Private([string]$path, [string]$text) {
  [IO.File]::WriteAllText($path, $text, $Utf8)
  & icacls.exe $path /inheritance:r /grant:r "$($env:USERNAME):(F)" | Out-Null
}

function Env-Get([string]$key) {
  if (-not (Test-Path -LiteralPath $EnvF)) { return '' }
  $line = Get-Content -LiteralPath $EnvF | Where-Object { $_ -match "^$key=" } | Select-Object -Last 1
  if (-not $line) { return '' }
  return ($line -replace "^$key=", '').Trim('"')
}

function Pkg-Version([string]$dir) {
  $p = Join-Path $dir 'package.json'
  if (-not (Test-Path -LiteralPath $p)) { return '' }
  try { return [string](Get-Content -LiteralPath $p -Raw | ConvertFrom-Json).version } catch { return '' }
}

# ---------- node ----------

$script:Node = ''
$script:NodeVersion = ''
$script:NodeFlag = ''

function Node-Ok([string]$v) {
  if ($v -notmatch '^v(\d+)\.(\d+)') { return $false }
  $maj = [int]$matches[1]; $min = [int]$matches[2]
  return ($maj -gt 22) -or ($maj -eq 22 -and $min -ge 6)
}

function Find-Node {
  $cands = @()
  $c = Get-Command node.exe -ErrorAction SilentlyContinue
  if ($c) { $cands += $c.Source }
  foreach ($p in @("$env:ProgramFiles\nodejs\node.exe", "$env:NVM_SYMLINK\node.exe", "$env:LOCALAPPDATA\Volta\bin\node.exe", "$env:LOCALAPPDATA\Programs\nodejs\node.exe")) {
    if ($p -and (Test-Path -LiteralPath $p)) { $cands += $p }
  }
  foreach ($n in $cands) {
    try { $v = (& $n -v 2>$null | Out-String).Trim() } catch { continue }
    if (-not $v) { continue }
    if (-not $script:NodeVersion) { $script:NodeVersion = $v }
    if (Node-Ok $v) {
      $script:Node = $n; $script:NodeVersion = $v
      $null = $v -match '^v(\d+)\.(\d+)'
      $maj = [int]$matches[1]; $min = [int]$matches[2]
      $script:NodeFlag = if (($maj -eq 22 -and $min -lt 18) -or ($maj -eq 23 -and $min -lt 6)) { '--experimental-strip-types' } else { '' }
      return $true
    }
  }
  return $false
}

function Require-Node {
  if (-not (Find-Node)) {
    if ($script:NodeVersion) { Fail 'node_old' "Node.js $($script:NodeVersion) é antigo; o Dita precisa do 22.6 ou mais novo" }
    Fail 'node_missing' 'Node.js não encontrado neste computador'
  }
}

# ---------- serviço (tarefa agendada) ----------

function Installed { return (Test-Path -LiteralPath $EnvF) -or (Test-Path -LiteralPath (Join-Path $App 'src\server.ts')) }
function Relay-Port { $p = Env-Get 'VOICE_RELAY_PORT'; if ($p) { return $p } else { return '3140' } }

function Healthy([string]$port) {
  try { $r = Invoke-WebRequest -UseBasicParsing -TimeoutSec 3 "http://127.0.0.1:$port/healthz"; return $r.StatusCode -eq 200 } catch { return $false }
}

function Wait-Healthy([string]$port) {
  for ($i = 0; $i -lt 15; $i++) { if (Healthy $port) { return $true }; Start-Sleep -Seconds 1 }
  return $false
}

function Task-Status {
  $t = Get-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue
  if (-not $t) { return 'missing' }
  if ($t.State -eq 'Running') { return 'active' } else { return 'inactive' }
}

function Stop-Relay {
  Stop-ScheduledTask -TaskName $TaskName -ErrorAction SilentlyContinue
  $server = Join-Path $App 'src\server.ts'
  Get-CimInstance Win32_Process -Filter "Name='node.exe'" -ErrorAction SilentlyContinue |
    Where-Object { $_.CommandLine -and $_.CommandLine.Contains($server) } |
    ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
}

function Install-Task {
  $run = Join-Path $Root 'run.ps1'
  $server = Join-Path $App 'src\server.ts'
  $flag = $script:NodeFlag
  $text = @"
# Gerado pelo Dita Desktop. Carrega a configuração e roda o relay.
`$ErrorActionPreference = 'Continue'
Get-Content -LiteralPath '$EnvF' | ForEach-Object { if (`$_ -match '^([A-Z0-9_]+)=(.*)$') { [Environment]::SetEnvironmentVariable(`$matches[1], `$matches[2].Trim('"'), 'Process') } }
Set-Location -LiteralPath '$App'
if ((Test-Path -LiteralPath '$Log') -and ((Get-Item -LiteralPath '$Log').Length -gt 5MB)) { Clear-Content -LiteralPath '$Log' }
& cmd.exe /d /s /c "`"$($script:Node)`" $flag `"$server`" >>`"$Log`" 2>&1"
"@
  [IO.File]::WriteAllText($run, $text, $Utf8)
  $user = "$env:USERDOMAIN\$env:USERNAME"
  $action = New-ScheduledTaskAction -Execute 'powershell.exe' -Argument "-NoProfile -NonInteractive -WindowStyle Hidden -ExecutionPolicy Bypass -File `"$run`""
  $trigger = New-ScheduledTaskTrigger -AtLogOn -User $user
  $settings = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries -ExecutionTimeLimit ([TimeSpan]::Zero) -RestartCount 3 -RestartInterval (New-TimeSpan -Minutes 1) -MultipleInstances IgnoreNew
  $principal = New-ScheduledTaskPrincipal -UserId $user -LogonType Interactive -RunLevel Limited
  Stop-Relay
  Register-ScheduledTask -TaskName $TaskName -Action $action -Trigger $trigger -Settings $settings -Principal $principal -Force | Out-Null
  Start-ScheduledTask -TaskName $TaskName
}

function Extract-Bundle {
  if (-not (Test-Path -LiteralPath $Bundle)) { Fail 'bundle_missing' "pacote do relay não chegou em $Bundle" }
  $stage = Join-Path $Cache 'stage'
  Safe-Remove $stage
  New-Item -ItemType Directory -Force -Path $stage | Out-Null
  & tar.exe -xzf $Bundle -C $stage
  if ($LASTEXITCODE -ne 0) { Fail 'bundle_bad' 'não consegui abrir o pacote do relay (tar.exe)' }
  if (-not (Test-Path -LiteralPath (Join-Path $stage 'src\server.ts'))) { Fail 'bundle_bad' 'pacote do relay incompleto' }
  return $stage
}

function Swap-App([string]$stage) {
  $prev = Join-Path $Root 'app.prev'
  Safe-Remove $prev
  if (Test-Path -LiteralPath $App) { Move-Item -LiteralPath $App -Destination $prev }
  Move-Item -LiteralPath $stage -Destination $App
}

# ---------- comandos ----------

function Cmd-Inspect {
  $ok = Find-Node
  $inst = Installed
  $port = if ($inst) { Relay-Port } else { '' }
  $ts = [bool](Get-Command tailscale.exe -ErrorAction SilentlyContinue) -or (Test-Path "$env:ProgramFiles\Tailscale\tailscale.exe")
  Result ([ordered]@{
    os = 'Windows'; arch = [string]$env:PROCESSOR_ARCHITECTURE; kernel = [Environment]::OSVersion.Version.ToString()
    powershell = $PSVersionTable.PSVersion.ToString(); user = [string]$env:USERNAME
    node = $script:NodeVersion; nodePath = $script:Node; nodeOk = $ok
    layout = $(if ($inst) { 'dita-server' } else { 'none' }); version = $(if ($inst) { Pkg-Version $App } else { '' })
    service = $(if ($inst) { Task-Status } else { 'missing' }); port = $port
    healthy = $(if ($inst) { Healthy $port } else { $false }); linger = 'n/a'; tailscaleCli = $ts
  })
}

function Cmd-Install([string]$port, [string]$name) {
  if ($port -notmatch '^\d+$') { Fail 'bad_args' 'porta inválida' }
  $name = ($name -replace '[^A-Za-z0-9 ._()-]', '')
  if ($name.Length -gt 60) { $name = $name.Substring(0, 60) }
  if (-not $name) { $name = 'Dita Server' }
  Require-Node
  Say "Node.js $($script:NodeVersion) em $($script:Node)"
  New-Item -ItemType Directory -Force -Path $Root, $Conf | Out-Null
  & icacls.exe $Root /inheritance:r /grant:r "$($env:USERNAME):(OI)(CI)(F)" | Out-Null
  $stage = Extract-Bundle
  Stop-Relay
  Swap-App $stage
  Say "relay v$(Pkg-Version $App) copiado para $App"
  if (Test-Path -LiteralPath $EnvF) {
    Say "configuração existente mantida ($EnvF)"
  } else {
    $token = (& $script:Node -e "process.stdout.write(require('crypto').randomBytes(32).toString('hex'))" | Out-String).Trim()
    if ($token.Length -ne 64) { Fail 'token' 'não consegui gerar o token' }
    $lines = @(
      "VOICE_RELAY_TOKEN=$token", 'VOICE_RELAY_HOST=127.0.0.1', "VOICE_RELAY_PORT=$port", "VOICE_RELAY_NAME=$name",
      "VOICE_RELAY_DEVICES_FILE=$(Join-Path $Conf 'devices.json')", "VOICE_RELAY_PROFILE_FILE=$(Join-Path $Conf 'profile.json')",
      "VOICE_CODEX_HOME=$(Join-Path $HOME '.codex')", "VOICE_CLAUDE_CONFIG_DIR=$(Join-Path $HOME '.claude')",
      'VOICE_DEFAULT_LANGUAGE=pt-BR', 'NODE_NO_WARNINGS=1'
    )
    Write-Private $EnvF (($lines -join "`n") + "`n")
    $token = ''; $lines = $null
    Say "configuração criada com token novo ($EnvF, só o seu usuário lê)"
  }
  $port = Relay-Port
  Install-Task
  Say 'tarefa agendada "Dita Server" registrada e iniciada'
  Safe-Remove $Bundle
  if (-not (Wait-Healthy $port)) { Fail 'not_healthy' "não respondeu em 127.0.0.1:$port. No Windows o Dita Server roda com a sua conta aberta no computador; veja os logs" }
  Say "relay respondendo em 127.0.0.1:$port"
  Result ([ordered]@{ ok = $true; layout = 'dita-server'; version = (Pkg-Version $App); port = $port; linger = 'n/a' })
}

function Cmd-Update {
  if (-not (Installed)) { Fail 'not_installed' 'não achei o Dita neste computador' }
  Require-Node
  $old = Pkg-Version $App
  $port = Relay-Port
  $stage = Extract-Bundle
  Stop-Relay
  Swap-App $stage
  Install-Task
  Safe-Remove $Bundle
  Say "código trocado: v$old -> v$(Pkg-Version $App) (configuração mantida em $EnvF)"
  if (-not (Wait-Healthy $port)) {
    Say "o relay novo não respondeu; voltando para v$old"
    $prev = Join-Path $Root 'app.prev'
    if (Test-Path -LiteralPath $prev) { Stop-Relay; Safe-Remove $App; Move-Item -LiteralPath $prev -Destination $App; Install-Task }
    Fail 'rolled_back' "a versão nova não respondeu; a anterior (v$old) foi restaurada"
  }
  Result ([ordered]@{ ok = $true; layout = 'dita-server'; version = (Pkg-Version $App); previous = $old; port = $port })
}

function Cmd-Restart {
  if (-not (Installed)) { Fail 'not_installed' 'não achei o Dita neste computador' }
  Stop-Relay
  Start-ScheduledTask -TaskName $TaskName
  if (-not (Wait-Healthy (Relay-Port))) { Fail 'not_healthy' 'reiniciou mas não respondeu; veja os logs' }
  Say 'relay respondendo'
  Result @{ ok = $true }
}

function Cmd-Logs([string]$n) {
  if ($n -notmatch '^\d+$') { $n = '200' }
  if (Test-Path -LiteralPath $Log) { Get-Content -LiteralPath $Log -Tail ([int]$n) } else { Say 'sem log ainda' }
  Result @{ ok = $true }
}

function Cmd-Uninstall {
  Stop-Relay
  Unregister-ScheduledTask -TaskName $TaskName -Confirm:$false -ErrorAction SilentlyContinue
  Safe-Remove $Root
  Safe-Remove $Cache
  Say "Dita Server removido ($Root e a tarefa agendada)"
  Say 'o tailscale serve deste computador não foi alterado'
  Result @{ ok = $true }
}

function Cmd-Serve([string]$https) {
  if ($https -notmatch '^\d+$') { Fail 'bad_args' 'porta HTTPS inválida' }
  if (-not (Installed)) { Fail 'not_installed' 'instale o Dita antes' }
  $ts = Get-Command tailscale.exe -ErrorAction SilentlyContinue
  $cli = if ($ts) { $ts.Source } else { "$env:ProgramFiles\Tailscale\tailscale.exe" }
  if (-not (Test-Path -LiteralPath $cli)) { Fail 'no_tailscale' 'a CLI tailscale não está neste computador' }
  & $cli serve --bg "--https=$https" "http://127.0.0.1:$(Relay-Port)"
  if ($LASTEXITCODE -ne 0) { Fail 'serve_failed' 'tailscale serve falhou' }
  Result @{ ok = $true; https = $https }
}

function Pair-Api([string]$what, [string]$id, [string]$act) {
  if (-not (Installed)) { Fail 'not_installed' 'o Dita não está instalado aqui' }
  Require-Node
  New-Item -ItemType Directory -Force -Path $Cache | Out-Null
  $js = Join-Path $Cache 'pair.mjs'
  $code = @'
const [, , cmd, a1, a2] = process.argv;
const h = { authorization: 'Bearer ' + process.env.DITA_TOKEN };
const root = 'http://127.0.0.1:' + process.env.DITA_PORT;
const pair = root + '/v1/admin/pair';
const bad = (m) => { console.log('DITA_ERROR bad_args ' + m); process.exit(3); };
let r;
try {
  if (cmd === 'secret') r = await fetch(pair + '/secret', { method: 'POST', headers: h });
  else if (cmd === 'requests') r = await fetch(pair + '/requests', { headers: h });
  else if (cmd === 'decide') {
    if (!/^[0-9a-f]{32}$/.test(a1 ?? '')) bad('pedido inválido');
    r = await fetch(pair + '/requests/' + a1 + '/' + (a2 === 'approve' ? 'approve' : 'deny'), { method: 'POST', headers: h });
  } else if (cmd === 'devices') r = await fetch(root + '/v1/admin/devices', { headers: h });
  else if (cmd === 'revoke') {
    if (!/^[0-9a-f]{16}$/.test(a1 ?? '')) bad('aparelho inválido');
    r = await fetch(root + '/v1/admin/devices/' + a1, { method: 'DELETE', headers: h });
  } else if (cmd === 'profile-get') r = await fetch(root + '/v1/profile', { headers: h });
  else if (cmd === 'profile-put') {
    if (!/^[A-Za-z0-9+\/]+={0,2}$/.test(a1 ?? '')) bad('perfil inválido');
    let body;
    try { body = JSON.stringify(JSON.parse(Buffer.from(a1, 'base64').toString('utf8'))); } catch { bad('perfil inválido'); }
    r = await fetch(root + '/v1/profile', { method: 'PUT', headers: { ...h, 'content-type': 'application/json' }, body });
  } else bad('comando inválido');
} catch { console.log('DITA_ERROR relay_down o Dita não responde aqui'); process.exit(3); }
const t = await r.text();
let v = null;
try { v = JSON.parse(t); } catch {}
if (cmd === 'profile-put' && (r.status === 200 || r.status === 409)) { console.log('DITA_RESULT ' + JSON.stringify({ saved: r.status === 200, state: v })); process.exit(0); }
if (!r.ok) { console.log(r.status === 404 && cmd === 'revoke' ? 'DITA_ERROR unknown_device esse celular não está mais pareado aqui' : 'DITA_ERROR pair_failed HTTP ' + r.status); process.exit(3); }
console.log('DITA_RESULT ' + JSON.stringify(v));
'@
  [IO.File]::WriteAllText($js, $code, $Utf8)
  $env:DITA_PORT = Relay-Port
  $env:DITA_TOKEN = Env-Get 'VOICE_RELAY_TOKEN'
  try { & $script:Node $js $what $id $act } finally { $env:DITA_TOKEN = ''; Remove-Item -LiteralPath $js -Force -ErrorAction SilentlyContinue }
  exit $LASTEXITCODE
}

switch ($Cmd) {
  'inspect' { Cmd-Inspect }
  'install' { Cmd-Install $A1 $A2 }
  'update' { Cmd-Update }
  'restart' { Cmd-Restart }
  'logs' { Cmd-Logs $A1 }
  'uninstall' { Cmd-Uninstall }
  'linger' { Say 'no Windows a tarefa sobe quando você entra na sua conta'; Result @{ ok = $true; linger = 'n/a' } }
  'serve' { Cmd-Serve $A1 }
  'pair-secret' { Pair-Api 'secret' '' '' }
  'pair-requests' { Pair-Api 'requests' '' '' }
  'pair-decide' { Pair-Api 'decide' $A1 $A2 }
  'devices' { Pair-Api 'devices' '' '' }
  'revoke' { Pair-Api 'revoke' $A1 '' }
  'profile-get' { Pair-Api 'profile-get' '' '' }
  'profile-put' { Pair-Api 'profile-put' $A1 '' }
  default { Fail 'bad_args' "comando desconhecido: $Cmd" }
}
