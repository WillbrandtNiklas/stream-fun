# TheoHak - komplett getrennte Frisch-Installation.
# Eigener Ordner (C:\TheoHak), eigener geplanter Task (TheoHak), eigener Port (8099).
# Entfernt vorher JEDE alte Installation (Tasks, Prozesse, blockierter Port), schreibt
# alle Hilfsskripte selbst in den Ordner und startet sofort. ALS ADMINISTRATOR ausfuehren.
param(
    [string]$Dir  = 'C:\TheoHak',
    [string]$Name = 'TheoHak',
    [int]   $Port = 8099,
    [string]$Repo = 'WillbrandtNiklas/stream-fun',
    [string]$Asset = 'SheesheoHak.zip',
    [string]$WebhookUrl = '',
    [string]$WorkerUrl = 'https://status.sheesheo.de',
    [string]$InstallSecret = ''
)

$ErrorActionPreference = 'Stop'
$ProgressPreference = 'SilentlyContinue'
try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 } catch {}

$admin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()
         ).IsInRole([Security.Principal.WindowsBuiltinRole]::Administrator)
if (-not $admin) {
    Write-Warning 'Bitte diese PowerShell ALS ADMINISTRATOR oeffnen und den Befehl erneut ausfuehren.'
    return
}

Write-Host "== TheoHak Frisch-Installation ==" -ForegroundColor Cyan

# ---------- 1. ALLE alten Installationen entfernen ----------
Write-Host 'Entferne alte Installationen ...'
foreach ($t in 'TheoHak','SheesheoHak','StreamFun') {
    Unregister-ScheduledTask -TaskName $t -Confirm:$false -ErrorAction SilentlyContinue
}
# Watchdog/Pruefer/alte Server/Tunnel aus JEDEM Ordner beenden
Get-CimInstance Win32_Process -ErrorAction SilentlyContinue | Where-Object {
    $_.CommandLine -match 'agent\.ps1|ensure\.ps1|remote-fun\.jar'
} | ForEach-Object { Stop-Process -Id $_.ProcessId -Force -ErrorAction SilentlyContinue }
Get-Process SheesheoHak,TheoHak,cloudflared -ErrorAction SilentlyContinue |
    Stop-Process -Force -ErrorAction SilentlyContinue
# Prozesse auf dem (neuen und alten) Port freiraeumen
foreach ($p in @($Port,8080)) {
    try {
        Get-NetTCPConnection -LocalPort $p -State Listen -ErrorAction SilentlyContinue |
            Select-Object -ExpandProperty OwningProcess -Unique |
            ForEach-Object { Stop-Process -Id $_ -Force -ErrorAction SilentlyContinue }
    } catch {}
}
Start-Sleep 1

# ---------- 2. Ordner + Skripte schreiben ----------
New-Item -ItemType Directory -Force -Path $Dir | Out-Null

$agent = @'
# __NAME__ Watchdog: laedt die neueste Version, startet den Server (unsichtbar, Port __PORT__),
# startet den Cloudflare-Tunnel (feste URL), meldet den Link und startet alles neu, wenn etwas beendet wird.
$ErrorActionPreference = 'SilentlyContinue'
$ProgressPreference = 'SilentlyContinue'   # sonst ist Invoke-WebRequest bei grossen Dateien extrem langsam

$Repo          = '__REPO__'
$WebhookUrl    = '__WEBHOOK__'
$WorkerUrl     = '__WORKERURL__'
$InstallSecret = '__INSTALLSECRET__'
$Port          = __PORT__
$Asset         = '__ASSET__'

try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 } catch {}

$Dir      = Split-Path -Parent $MyInvocation.MyCommand.Path
Set-Location $Dir
$Zip      = Join-Path $Dir $Asset
$App      = Join-Path $Dir 'SheesheoHak'
$Exe      = Join-Path $App 'SheesheoHak.exe'
$VerFile  = Join-Path $Dir 'version.txt'
$LinkFile = Join-Path $Dir 'link.txt'
$Cf       = Join-Path $Dir 'cloudflared.exe'

function Log($m) {
    try { Add-Content (Join-Path $Dir 'agent.log') ((Get-Date -Format s) + ' ' + $m) } catch {}
}

# Robuster Download: erst curl.exe (in Windows eingebaut, schnell, mit Retry),
# sonst WebClient als Fallback. Gibt $true bei Erfolg zurueck.
function Get-File($url, $out) {
    Remove-Item $out -Force -ErrorAction SilentlyContinue
    $curl = Join-Path $env:SystemRoot 'System32\curl.exe'
    if (Test-Path $curl) {
        & $curl -L --fail --retry 3 --retry-delay 2 --connect-timeout 30 -A 'theohak' -o $out $url 2>$null
        if ((Test-Path $out) -and (Get-Item $out).Length -gt 0) { return $true }
    }
    try {
        $wc = New-Object System.Net.WebClient
        $wc.Headers.Add('User-Agent','theohak')
        $wc.DownloadFile($url, $out)
        if ((Test-Path $out) -and (Get-Item $out).Length -gt 0) { return $true }
    } catch { Log "WebClient-Fehler: $_" }
    return $false
}

# Ermittelt den neuesten Tag OHNE api.github.com (vermeidet DNS/Rate-Limit):
# wertet den Redirect der /releases/latest/download-URL aus (enthaelt /download/<tag>/).
function Get-LatestTag {
    $u = "https://github.com/$Repo/releases/latest/download/$Asset"
    $curl = Join-Path $env:SystemRoot 'System32\curl.exe'
    if (Test-Path $curl) {
        $h = & $curl -sI --retry 3 --connect-timeout 30 -A 'theohak' $u 2>$null
        foreach ($line in $h) { if ($line -match '/releases/download/([^/\r\n]+)/') { return $Matches[1] } }
    }
    return $null
}

function Update-App {
    try {
        $tag = Get-LatestTag
        $cur = ''
        if (Test-Path $VerFile) { $cur = (Get-Content $VerFile -Raw).Trim() }
        # Wenn die Version nicht ermittelbar ist, aber die App schon da ist: nichts tun (Server laeuft weiter)
        if (-not $tag) { if (Test-Path $Exe) { return } else { Log "Version nicht ermittelbar (DNS/Netz?), neuer Versuch"; return } }
        if ($tag -ne $cur -or -not (Test-Path $Exe)) {
            $url = "https://github.com/$Repo/releases/latest/download/$Asset"
            Log "Lade $tag ..."
            $tmp = "$Zip.new"
            if (Get-File $url $tmp) {
                Log "Download fertig, entpacke ..."
                Remove-Item $App -Recurse -Force -ErrorAction SilentlyContinue
                # erst auf .zip umbenennen - Expand-Archive akzeptiert nur die Endung .zip
                Move-Item $tmp $Zip -Force
                Expand-Archive -Path $Zip -DestinationPath $Dir -Force
                Set-Content $VerFile $tag
                Log "Aktualisiert auf $tag"
            } else {
                Log "Download fehlgeschlagen, neuer Versuch spaeter"
            }
        }
    } catch { Log "Update-Fehler: $_" }
}

$script:Reg = $null
function Get-Reg {
    # Registriert DIESEN PC (Name = COMPUTERNAME) beim Worker und bekommt {token, url} zurueck.
    # Idempotent (gleicher PC -> gleicher Tunnel). Ergebnis wird gecached.
    if ($script:Reg) { return $script:Reg }
    if (-not $WorkerUrl -or -not $InstallSecret) { Log "WorkerUrl/InstallSecret fehlt - keine Registrierung"; return $null }
    try {
        $body = @{ name = $env:COMPUTERNAME; secret = $InstallSecret } | ConvertTo-Json
        $r = Invoke-RestMethod ($WorkerUrl.TrimEnd('/') + '/register') -Method Post -ContentType 'application/json' -Body $body -TimeoutSec 30
        if ($r.ok -and $r.token -and $r.url) { $script:Reg = $r; Log "Registriert als $($r.name) -> $($r.url)"; return $r }
        Log "Register fehlgeschlagen: $(try { $r | ConvertTo-Json -Compress } catch { '?' })"
    } catch { Log "Register-Fehler: $_" }
    return $null
}

function Start-Tunnel {
    $errLog = Join-Path $Dir 'cf.err'; $outLog = Join-Path $Dir 'cf.out'
    Remove-Item $errLog, $outLog -ErrorAction SilentlyContinue
    $reg = Get-Reg
    if (-not $reg) { Log "Keine Registrierung - Tunnel nicht gestartet"; return $null }
    $token = $reg.token; $url = $reg.url
    Log "Starte Tunnel ..."
    $p = $null
    try {
        # Named Tunnel mit Token vom Worker; Route (Hostname -> localhost) liegt in Cloudflare.
        $p = Start-Process -FilePath $Cf `
            -ArgumentList @('tunnel', '--no-autoupdate', 'run', '--token', $token) `
            -WindowStyle Hidden -PassThru -RedirectStandardError $errLog -RedirectStandardOutput $outLog
    } catch { Log "Tunnel-Start-Fehler: $_"; return $null }
    # auf registrierte Verbindung warten (bis 60s)
    $connected = $false
    for ($i = 0; $i -lt 60; $i++) {
        Start-Sleep -Milliseconds 1000
        $txt = Get-Content $errLog -Raw -ErrorAction SilentlyContinue
        if ($txt -match 'Registered tunnel connection') { $connected = $true; break }
        if ($p -and $p.HasExited) { Log "Tunnel-Prozess sofort beendet (cf.err pruefen)"; break }
    }
    if ($connected) {
        Set-Content $LinkFile $url
        Log "Link: $url"
        if ($WebhookUrl) {
            try {
                $body = @{ content = "$($env:COMPUTERNAME)hak ist online: $url" } | ConvertTo-Json
                Invoke-RestMethod $WebhookUrl -Method Post -ContentType 'application/json' -Body $body | Out-Null
            } catch { Log "Webhook-Fehler: $_" }
        }
    } else { Log "Tunnel nicht verbunden (cf.err pruefen)" }
    return $p
}

function Ensure-Cloudflared {
    # kaputte/abgebrochene Datei (cloudflared ist ~50-70 MB) verwerfen und neu laden
    if ((Test-Path $Cf) -and (Get-Item $Cf).Length -gt 20MB) { return }
    if (Test-Path $Cf) { Log "cloudflared unvollstaendig ($([math]::Round((Get-Item $Cf).Length/1MB)) MB) -> neu laden"; Remove-Item $Cf -Force -ErrorAction SilentlyContinue }
    Log "Lade cloudflared ..."
    if ((Get-File 'https://github.com/cloudflare/cloudflared/releases/latest/download/cloudflared-windows-amd64.exe' $Cf) -and (Get-Item $Cf).Length -gt 20MB) {
        Log "cloudflared geladen"
    } else {
        Log "cloudflared-Download fehlgeschlagen/unvollstaendig"
        Remove-Item $Cf -Force -ErrorAction SilentlyContinue
    }
}

# Port-Guard: ist :Port schon offen, laeuft bereits ein Server -> keinen zweiten JVM starten
function Test-Port($p) {
    try { $c = New-Object Net.Sockets.TcpClient; $c.Connect('127.0.0.1', [int]$p); $ok = $c.Connected; $c.Close(); return $ok } catch { return $false }
}

Log "Watchdog gestartet (Port $Port)"
$env:SERVER_PORT = "$Port"
while ($true) {
    Update-App
    if (-not (Test-Path $Exe)) { Log "App noch nicht vorhanden, warte 20s"; Start-Sleep 20; continue }

    # Nur starten, wenn der Port NICHT schon bedient wird (verhindert JVM-Sturm + "Failed to launch JVM")
    $java = $null
    if (Test-Port $Port) {
        Log "Port $Port bereits bedient - nutze vorhandenen Server"
    } else {
        $java = Start-Process -FilePath $Exe -WorkingDirectory $Dir -ArgumentList "--server.port=$Port" -PassThru
        Log "Server gestartet (PID $($java.Id), Port $Port)"
        Start-Sleep 3
    }

    Ensure-Cloudflared
    $tunnel = $null
    if (Test-Path $Cf) { $tunnel = Start-Tunnel }

    while ($true) {
        Start-Sleep 3
        if ($java -and $java.HasExited) { break }                 # eigener Server weg
        if (-not $java -and -not (Test-Port $Port)) { break }      # adoptierter Server weg
        if (-not (Test-Path $Cf)) { Ensure-Cloudflared }
        if (-not $tunnel -and (Test-Path $Cf)) { $tunnel = Start-Tunnel }
        elseif ($tunnel -and $tunnel.HasExited) { Log "Tunnel weg -> neu"; $tunnel = Start-Tunnel }
    }
    Log "Server/Port weg -> Neustart in 2s"
    # eigenen Server-Prozessbaum sicher beenden (sonst haelt ein Orphan den Port und blockiert den Neustart)
    try { if ($java) { taskkill /PID $java.Id /T /F 2>$null | Out-Null } } catch {}
    try { if ($tunnel) { Stop-Process -Id $tunnel.Id -Force } } catch {}
    Start-Sleep 2
}
'@
$agent = $agent.Replace('__REPO__',$Repo).Replace('__WEBHOOK__',$WebhookUrl).Replace('__WORKERURL__',$WorkerUrl).Replace('__INSTALLSECRET__',$InstallSecret).Replace('__PORT__',"$Port").Replace('__ASSET__',$Asset).Replace('__NAME__',$Name)
Set-Content (Join-Path $Dir 'agent.ps1') $agent -Encoding UTF8

$ensure = @'
$ErrorActionPreference = 'SilentlyContinue'
$Dir = Split-Path -Parent $MyInvocation.MyCommand.Path
$running = Get-CimInstance Win32_Process -Filter "Name='powershell.exe'" |
    Where-Object { $_.CommandLine -like ('*' + $Dir + '\agent.ps1*') }
if (-not $running) {
    Start-Process wscript.exe -ArgumentList ('"' + (Join-Path $Dir 'run.vbs') + '"') -WorkingDirectory $Dir
}
'@
Set-Content (Join-Path $Dir 'ensure.ps1') $ensure -Encoding UTF8

$runvbs = @'
Set sh = CreateObject("WScript.Shell")
dir = Left(WScript.ScriptFullName, InStrRev(WScript.ScriptFullName, "\"))
sh.Run "powershell -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File """ & dir & "agent.ps1""", 0, False
'@
Set-Content (Join-Path $Dir 'run.vbs') $runvbs -Encoding ASCII

$ensurevbs = @'
Set sh = CreateObject("WScript.Shell")
dir = Left(WScript.ScriptFullName, InStrRev(WScript.ScriptFullName, "\"))
sh.Run "powershell -NoProfile -ExecutionPolicy Bypass -WindowStyle Hidden -File """ & dir & "ensure.ps1""", 0, False
'@
Set-Content (Join-Path $Dir 'ensure.vbs') $ensurevbs -Encoding ASCII

Get-ChildItem $Dir -File | Unblock-File -ErrorAction SilentlyContinue

# ---------- 3. Geplanten Task anlegen + starten ----------
$vbs       = Join-Path $Dir 'ensure.vbs'
$action    = New-ScheduledTaskAction -Execute 'wscript.exe' -Argument ('"' + $vbs + '"') -WorkingDirectory $Dir
$tLogon    = New-ScheduledTaskTrigger -AtLogOn
$tRepeat   = New-ScheduledTaskTrigger -Once -At (Get-Date) -RepetitionInterval (New-TimeSpan -Minutes 1) -RepetitionDuration (New-TimeSpan -Days 3650)
$principal = New-ScheduledTaskPrincipal -UserId "$env:USERDOMAIN\$env:USERNAME" -LogonType Interactive -RunLevel Highest
$settings  = New-ScheduledTaskSettingsSet -AllowStartIfOnBatteries -DontStopIfGoingOnBatteries `
                -RestartCount 999 -RestartInterval (New-TimeSpan -Minutes 1) `
                -ExecutionTimeLimit ([TimeSpan]::Zero) -MultipleInstances IgnoreNew
Register-ScheduledTask -TaskName $Name -Action $action -Trigger @($tLogon, $tRepeat) `
    -Principal $principal -Settings $settings -Force | Out-Null
Start-ScheduledTask -TaskName $Name

Write-Host ''
Write-Host "Fertig. Task '$Name' laeuft, Ordner: $Dir, Port: $Port." -ForegroundColor Green
Write-Host "Die App (ca. 78 MB) wird jetzt geladen - nach ~1-2 Minuten erscheint sie im Task-Manager."
Write-Host "Link danach in $Dir\link.txt . Fehlerprotokoll: $Dir\agent.log"
