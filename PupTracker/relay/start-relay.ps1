# Starts the Pup Tracker relay on this computer, in the background, and keeps a log in relay.log next to this script.
# Messages waiting for a phone that's offline (sealed; the relay can't read them) are kept in the mailbox folder here.
# Run it again any time: it says so if the relay is already running. stop-relay.ps1 stops it.
# relay.log also notes each phone line (opened, inboxes claimed, letters, dropped and why: 2.5.15), to help find
# connection problems; -Quiet leaves those details out.
#   powershell -ExecutionPolicy Bypass -File start-relay.ps1 [-Port 48400] [-Java C:\path\to\java.exe] [-Quiet]
param([int]$Port = 48400, [string]$Java = "", [switch]$Quiet)

$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$source = Join-Path $here "src\com\puptracker\relay\PupRelay.java"
$log = Join-Path $here "relay.log"

if (-not $Java) {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) { $Java = Join-Path $env:JAVA_HOME "bin\java.exe" }
    else {
        $found = Get-ChildItem "F:\Tools" -Directory -Filter "jdk-*" -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1
        if ($found) { $Java = Join-Path $found.FullName "bin\java.exe" }
        else { $cmd = Get-Command java -ErrorAction SilentlyContinue; if ($cmd) { $Java = $cmd.Source } }
    }
}
if (-not $Java -or -not (Test-Path $Java)) { Write-Host "Java 11 or newer is needed. Install a JDK, or pass -Java C:\path\to\java.exe"; exit 1 }

$running = Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object { $_.CommandLine -match "PupRelay" }
if ($running) { Write-Host "The relay is already running (process $($running.ProcessId -join ', '))."; exit 0 }

# Started through WMI so it keeps running after this window (or the program that ran this script) closes.
# -XX:-UsePerfData and the temp folder keep Java from writing anything outside this folder.
$detail = ' --verbose'
if ($Quiet) { $detail = '' }
$line = "cmd.exe /c `"`"$Java`" -Xmx256m -XX:-UsePerfData `"-Djava.io.tmpdir=$here`" `"$source`" --port $Port --data `"$(Join-Path $here "mailbox")`" --updates `"$(Join-Path $here "updates")`"$detail >> `"$log`" 2>&1`""
$r = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{ CommandLine = $line; CurrentDirectory = $here }
if ($r.ReturnValue -ne 0) { Write-Host "Couldn't start the relay (error $($r.ReturnValue))."; exit 1 }
Start-Sleep -Seconds 4
$ok = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
if ($ok) { Write-Host "The relay is running on port $Port. Log: $log" } else { Write-Host "The relay didn't start listening yet. Look in $log" }
