# Deployt den TheoHak Status-Worker ueber die Cloudflare-API (kein wrangler/node noetig).
# Legt Bindings + Secrets an und haengt die Custom Domain status.sheesheo.de an.
# Aufruf:  powershell -ExecutionPolicy Bypass -File deploy-worker.ps1 -ApiToken '<CF-API-TOKEN>'
# Gibt am Ende das INSTALL_SECRET aus (fuer die PC-Installer).
param(
    [Parameter(Mandatory = $true)] [string]$ApiToken,
    [string]$Account = '2475dcc4d927467305132c80601b5d91',
    [string]$ZoneName = 'sheesheo.de',
    [string]$WorkerName = 'theohak-status',
    [string]$StatusHost = 'status.sheesheo.de',
    [string]$Port = '8099',
    [string]$InstallSecret = '',
    [string]$WorkerFile = (Join-Path $PSScriptRoot '..\status\worker.js')
)
$ErrorActionPreference = 'Stop'
try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 } catch {}
$base = 'https://api.cloudflare.com/client/v4'
$H = @{ Authorization = "Bearer $ApiToken" }

if (-not (Test-Path $WorkerFile)) { throw "worker.js nicht gefunden: $WorkerFile" }

# 1) Token kurz pruefen
try { $v = Invoke-RestMethod "$base/user/tokens/verify" -Headers $H } catch { throw "API-Token ungueltig: $($_.Exception.Message)" }
Write-Host "Token OK (Status: $($v.result.status))"

# 2) Zone-ID holen
$z = Invoke-RestMethod "$base/zones?name=$ZoneName" -Headers $H
$zoneId = $z.result[0].id
if (-not $zoneId) { throw "Zone '$ZoneName' nicht gefunden (hat der Token Zugriff darauf?)" }
Write-Host "Zone-ID: $zoneId"

# 3) Install-Secret erzeugen, falls nicht vorgegeben
if (-not $InstallSecret) {
    $InstallSecret = -join ((48..57) + (97..122) | Get-Random -Count 40 | ForEach-Object { [char]$_ })
}

# 4) Metadata (Bindings + Secrets) schreiben
$bindings = @(
    @{ type = 'plain_text';  name = 'CF_ACCOUNT_ID'; text = $Account }
    @{ type = 'plain_text';  name = 'ZONE_ID';       text = $zoneId }
    @{ type = 'plain_text';  name = 'ZONE_NAME';     text = $ZoneName }
    @{ type = 'plain_text';  name = 'PORT';          text = $Port }
    @{ type = 'secret_text'; name = 'CF_API_TOKEN';  text = $ApiToken }
    @{ type = 'secret_text'; name = 'INSTALL_SECRET'; text = $InstallSecret }
)
$meta = @{ main_module = 'worker.js'; compatibility_date = '2024-11-01'; bindings = $bindings } | ConvertTo-Json -Depth 6
$metaFile = Join-Path $env:TEMP 'theohak-wk-meta.json'
[IO.File]::WriteAllText($metaFile, $meta, (New-Object Text.UTF8Encoding $false))

# 5) Worker hochladen (Multipart via curl.exe; Auth-Header ueber Config-Datei, nicht auf der Kommandozeile)
$kf = Join-Path $env:TEMP 'theohak-wk.cfg'
[IO.File]::WriteAllText($kf, "header = `"Authorization: Bearer $ApiToken`"`n", (New-Object Text.ASCIIEncoding))
try {
    $raw = & curl.exe -s -X PUT "$base/accounts/$Account/workers/scripts/$WorkerName" `
        -K $kf `
        -F "metadata=<$metaFile;type=application/json" `
        -F "worker.js=@$WorkerFile;type=application/javascript+module"
} finally {
    Remove-Item $kf, $metaFile -Force -ErrorAction SilentlyContinue
}
$res = $null; try { $res = $raw | ConvertFrom-Json } catch {}
if (-not ($res -and $res.success)) { Write-Host $raw; throw "Worker-Upload fehlgeschlagen" }
Write-Host "Worker '$WorkerName' hochgeladen."

# 6) Custom Domain status.sheesheo.de anhaengen (legt DNS + Route an)
$body = @{ zone_id = $zoneId; hostname = $StatusHost; service = $WorkerName; environment = 'production' } | ConvertTo-Json
try {
    Invoke-RestMethod "$base/accounts/$Account/workers/domains" -Method Put -Headers $H -ContentType 'application/json' -Body $body | Out-Null
    Write-Host "Custom Domain gesetzt: https://$StatusHost"
} catch {
    Write-Host "Custom-Domain-Hinweis: $($_.Exception.Message)"
}

Write-Host ''
Write-Host '================= FERTIG ================='
Write-Host "Status-Seite:   https://$StatusHost"
Write-Host "INSTALL_SECRET: $InstallSecret"
Write-Host '=========================================='
# Secret auch als Rueckgabewert, damit aufrufende Skripte es weiterverwenden koennen:
$InstallSecret
