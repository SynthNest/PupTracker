# Starts the Pup Tracker relay on this computer, in the background, and keeps a log in relay.log next to this script
# (when it passes 5 MB it becomes relay.log.1). If Java itself fails to start the relay, relay-start.log says why.
# Messages waiting for a phone that's offline (sealed; the relay can't read them) are kept in the mailbox folder here.
# Run it again any time: it says so if the relay is already running. stop-relay.ps1 stops it.
# relay.log also notes each phone line (opened, inboxes claimed, letters, dropped and why: 2.5.15), to help find
# connection problems; -Quiet leaves those details out. Addresses in the log are cut short (2.6.1).
# Remote control (2.6.1): the relay's owner can check on it and restart it from the app. The code for that is in
# admin-code.txt next to this script (made at the first start; keep it to yourself).
# Relay key (2.7): in relay-key.txt next to this script. "private: yes" there (or Make it private in the app) lets only
# phones that know the key use the relay. Phones learn the key by themselves from the owner's phone and their partners.
#   powershell -ExecutionPolicy Bypass -File start-relay.ps1 [-Port 48400] [-Java C:\path\to\java.exe] [-Quiet]
# -WaitFor <process id> is used by the relay itself when it restarts: wait for that process to end, then start.
param([int]$Port = 48400, [string]$Java = "", [switch]$Quiet, [int]$WaitFor = 0)

$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$self = $MyInvocation.MyCommand.Path
$source = Join-Path $here "src\com\puptracker\relay\PupRelay.java"
$log = Join-Path $here "relay.log"
$startLog = Join-Path $here "relay-start.log"
$admin = Join-Path $here "admin-code.txt"
$keyFile = Join-Path $here "relay-key.txt"

if ($WaitFor -gt 0) {
    # A restart: the old relay stops itself right after starting this script.
    for ($i = 0; $i -lt 100 -and (Get-Process -Id $WaitFor -ErrorAction SilentlyContinue); $i++) { Start-Sleep -Milliseconds 300 }
    for ($i = 0; $i -lt 50 -and (Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue); $i++) { Start-Sleep -Milliseconds 200 }
}

if (-not $Java) {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\java.exe"))) { $Java = Join-Path $env:JAVA_HOME "bin\java.exe" }
    else {
        $found = Get-ChildItem "F:\Tools" -Directory -Filter "jdk-*" -ErrorAction SilentlyContinue | Sort-Object Name -Descending | Select-Object -First 1
        if ($found) { $Java = Join-Path $found.FullName "bin\java.exe" }
        else { $cmd = Get-Command java -ErrorAction SilentlyContinue; if ($cmd) { $Java = $cmd.Source } }
    }
}
if (-not $Java -or -not (Test-Path $Java)) { Write-Host "Java 11 or newer is needed. Install a JDK, or pass -Java C:\path\to\java.exe"; exit 1 }

$running = Get-CimInstance Win32_Process -Filter "Name='java.exe'" | Where-Object { $_.CommandLine -match "PupRelay" -and $_.CommandLine -match "--port $Port" }
if ($running) { Write-Host "The relay is already running (process $($running.ProcessId -join ', '))."; exit 0 }
if (Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue) {
    Write-Host "Something else is already using port $Port. If it's the relay started from an administrator window, stop it there (stop-relay.ps1 as administrator), then run this again from a normal window: the relay doesn't need administrator rights, and is safer without them."
    exit 1
}

# Started through WMI so it keeps running after this window (or the program that ran this script) closes.
# -XX:-UsePerfData and the temp folder keep Java from writing anything outside this folder.
$detail = ' --verbose'
if ($Quiet) { $detail = '' }
$line = "cmd.exe /c `"`"$Java`" -Xmx256m -XX:-UsePerfData `"-Djava.io.tmpdir=$here`" `"$source`" --port $Port --data `"$(Join-Path $here "mailbox")`" --updates `"$(Join-Path $here "updates")`" --log `"$log`" --admin `"$admin`" --key `"$keyFile`" --restart-with `"$self`"$detail > `"$startLog`" 2>&1`""
$r = Invoke-CimMethod -ClassName Win32_Process -MethodName Create -Arguments @{ CommandLine = $line; CurrentDirectory = $here }
if ($r.ReturnValue -ne 0) { Write-Host "Couldn't start the relay (error $($r.ReturnValue))."; exit 1 }
Start-Sleep -Seconds 4
$ok = Get-NetTCPConnection -LocalPort $Port -State Listen -ErrorAction SilentlyContinue
if ($ok) { Write-Host "The relay is running on port $Port. Log: $log" } else { Write-Host "The relay didn't start listening yet. Look in $log and $startLog" }
if (Test-Path $admin) { Write-Host "Remote-control code (to check on or restart the relay from your phone): in $admin" }
if (Test-Path $keyFile) { Write-Host "Relay key (for a private relay): in $keyFile" }
