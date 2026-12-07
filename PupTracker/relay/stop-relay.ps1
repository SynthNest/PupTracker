# Stops the Pup Tracker relay started by start-relay.ps1.
$running = Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object { $_.CommandLine -match "PupRelay" }
if (-not $running) { Write-Host "The relay isn't running."; exit 0 }
foreach ($p in $running) { Stop-Process -Id $p.ProcessId -Force }
Write-Host "Stopped the relay."
