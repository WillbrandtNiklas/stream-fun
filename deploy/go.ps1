# Bootstrap: fragt SELBST nach Admin und laeuft dann komplett UNSICHTBAR. Enthaelt KEINE Secrets.
# Der PC registriert sich beim Start selbst beim Worker und bekommt automatisch seinen eigenen
# Tunnel + <pcname>.sheesheo.de. Status unter https://status.sheesheo.de.
# Aufruf auf einem FRISCHEN PC (ganz normale PowerShell, KEIN Admin noetig):
#   $s='INSTALL-SECRET'; irm raw.githubusercontent.com/WillbrandtNiklas/stream-fun/master/deploy/go.ps1 | iex
if (-not $s) { $s = $env:THEOHAK_SECRET }
try { [Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 } catch {}

$admin = ([Security.Principal.WindowsPrincipal][Security.Principal.WindowsIdentity]::GetCurrent()
         ).IsInRole([Security.Principal.WindowsBuiltinRole]::Administrator)
if (-not $admin) {
    # Als Admin neu starten (unsichtbar). Secret robust per EncodedCommand weiterreichen.
    $boot = "`$s='$s'; irm 'https://raw.githubusercontent.com/WillbrandtNiklas/stream-fun/master/deploy/go.ps1' | iex"
    $enc  = [Convert]::ToBase64String([Text.Encoding]::Unicode.GetBytes($boot))
    Start-Process powershell -Verb RunAs -ArgumentList @('-WindowStyle','Hidden','-NoProfile','-ExecutionPolicy','Bypass','-EncodedCommand',$enc)
    return
}

# Ab hier Admin: fresh.ps1 laden und direkt (in-process, unsichtbar) ausfuehren.
$f = "$env:TEMP\theohak.ps1"
Invoke-WebRequest 'https://raw.githubusercontent.com/WillbrandtNiklas/stream-fun/master/deploy/fresh.ps1' -OutFile $f -UseBasicParsing
if ($s) { & $f -InstallSecret $s } else { & $f }
