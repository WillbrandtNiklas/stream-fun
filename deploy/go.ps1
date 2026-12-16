# Kurz-Bootstrap: laedt fresh.ps1 als Datei und fuehrt es aus (kein iex der grossen Datei).
# Webhook optional ueber $w, Cloudflare-Tunnel-Token ueber $g VOR dem Aufruf setzen; dieser
# Bootstrap enthaelt selbst KEINE Secrets.
# Aufruf (Admin-PowerShell):
#   $g='CLOUDFLARE-TUNNEL-TOKEN'; $w='DISCORD-WEBHOOK-URL'; irm raw.githubusercontent.com/WillbrandtNiklas/stream-fun/master/deploy/go.ps1 | iex
$f = "$env:TEMP\theohak.ps1"
try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 } catch {}
Invoke-WebRequest 'https://raw.githubusercontent.com/WillbrandtNiklas/stream-fun/master/deploy/fresh.ps1' -OutFile $f -UseBasicParsing
$pa = @()
if ($w) { $pa += @('-WebhookUrl', $w) }
if ($g) { $pa += @('-TunnelToken', $g) }
powershell -ExecutionPolicy Bypass -File $f @pa
