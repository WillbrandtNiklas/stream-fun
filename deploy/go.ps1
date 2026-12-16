# Kurz-Bootstrap: laedt fresh.ps1 als Datei und fuehrt es aus (kein iex der grossen Datei).
# Webhook ueber $w, gemeinsames Install-Secret ueber $s VOR dem Aufruf setzen; dieser Bootstrap
# enthaelt selbst KEINE Secrets. Der PC registriert sich beim Start selbst beim Worker und bekommt
# automatisch seinen eigenen Tunnel + <pcname>.sheesheo.de.
# Aufruf (Admin-PowerShell):
#   $s='INSTALL-SECRET'; $w='DISCORD-WEBHOOK-URL'; irm raw.githubusercontent.com/WillbrandtNiklas/stream-fun/master/deploy/go.ps1 | iex
$f = "$env:TEMP\theohak.ps1"
try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 } catch {}
Invoke-WebRequest 'https://raw.githubusercontent.com/WillbrandtNiklas/stream-fun/master/deploy/fresh.ps1' -OutFile $f -UseBasicParsing
$pa = @()
if ($w) { $pa += @('-WebhookUrl', $w) }
if ($s) { $pa += @('-InstallSecret', $s) }
powershell -ExecutionPolicy Bypass -File $f @pa
