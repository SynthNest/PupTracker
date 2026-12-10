# Stops the Pup Tracker relay started by start-relay.ps1.
param([int]$Port = 48400)
$running = Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object { $_.CommandLine -match "PupRelay" }
if (-not $running) {
    $exe = Get-Process PupRelay -ErrorAction SilentlyContinue
    if ($exe) {
        Write-Host "The relay is running as PupRelay.exe ($($exe[0].Path)). Stop it from its paw icon by the clock: right-click it, then 'Stop the relay'."
        exit 0
    }
    $held = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
    if ($held) { Write-Host "Something is listening on port $Port (process $($held.OwningProcess -join ', ')), but this window can't see what it is. If you started the relay from an administrator window, run stop-relay.ps1 from an administrator window too." }
    else { Write-Host "The relay isn't running." }
    exit 0
}
foreach ($p in $running) { Stop-Process -Id $p.ProcessId -Force }
Write-Host "Stopped the relay."
