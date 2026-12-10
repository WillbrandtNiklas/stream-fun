# Entfernt TheoHak komplett. Am besten ALS ADMINISTRATOR ausfuehren.
# Aufruf (Admin-PowerShell):
#   $f="$env:TEMP\off.ps1";iwr https://raw.githubusercontent.com/WillbrandtNiklas/stream-fun/master/deploy/off.ps1 -OutFile $f;powershell -ep bypass -File $f
$ErrorActionPreference = 'SilentlyContinue'

# 1. Autostart-Task entfernen (auch alte Namen)
foreach ($t in 'TheoHak','SheesheoHak','StreamFun') {
    Unregister-ScheduledTask -TaskName $t -Confirm:$false
}

# 2. Watchdog + Pruefer beenden (versteckte powershell-Prozesse)
Get-CimInstance Win32_Process | Where-Object {
    $_.CommandLine -match 'agent\.ps1|ensure\.ps1'
} | ForEach-Object { taskkill /PID $_.ProcessId /T /F 2>$null | Out-Null }

# 3. Server + Tunnel beenden
Get-Process SheesheoHak,cloudflared -ErrorAction SilentlyContinue | Stop-Process -Force

Start-Sleep 1

# 4. Ordner loeschen
Remove-Item 'C:\TheoHak' -Recurse -Force

Write-Host 'TheoHak entfernt. Startet auch nach Neustart nicht mehr.'
