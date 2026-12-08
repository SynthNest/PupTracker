# Builds a signed release of Pup Tracker and puts it where the relay hands it out to phones (relay\updates), plus a
# copy in dist\. Phones check about once a day when the app is opened, and from Settings > App updates any time.
#   powershell -ExecutionPolicy Bypass -File publish-update.ps1 [-Notes "What's new"] [-NoBuild] [-UpdatesDir folder]
# -UpdatesDir: for PupRelay.exe it's the "updates" folder inside its "data" folder.
# Bump versionCode and versionName in app\build.gradle first: phones only take a higher versionCode.
# Needs keystore.properties (never committed) pointing at the signing key. Keep that key backed up: without it no
# phone can ever be updated again.
param([string]$Notes = "", [switch]$NoBuild, [string]$UpdatesDir = "")
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
if (Test-Path "F:\Tools\env.ps1") { . "F:\Tools\env.ps1" }
if (-not (Test-Path (Join-Path $root "keystore.properties"))) { Write-Host "keystore.properties is missing, so the release can't be signed."; exit 1 }

$gradle = Get-Content (Join-Path $root "app\build.gradle") -Raw
if ($gradle -notmatch "versionCode\s+(\d+)") { Write-Host "No versionCode in app\build.gradle"; exit 1 }
$code = [int]$Matches[1]
if ($gradle -notmatch "versionName\s+'([^']+)'") { Write-Host "No versionName in app\build.gradle"; exit 1 }
$name = $Matches[1]

if (-not $NoBuild) {
    Push-Location $root
    try { & .\gradlew.bat --console=plain assembleRelease; if ($LASTEXITCODE -ne 0) { Write-Host "The build failed."; exit 1 } }
    finally { Pop-Location }
}
$built = Join-Path $root "app\build\outputs\apk\release\app-release.apk"
if (-not (Test-Path $built)) { Write-Host "No signed release APK at $built"; exit 1 }

# Signed, and with the same key as the last one handed out (a different key could never install over it).
$buildTools = Get-ChildItem (Join-Path $env:ANDROID_HOME "build-tools") -Directory | Sort-Object { [version]$_.Name } | Select-Object -Last 1
$apksigner = Join-Path $buildTools.FullName "apksigner.bat"
# Through cmd, so Java's notes on stderr don't count as an error here.
$cert = (cmd /c "`"$apksigner`" verify --print-certs `"$built`" 2>nul" | Select-String "certificate SHA-256 digest") -replace ".*digest:\s*", ""
if (-not $cert) { Write-Host "The APK isn't signed."; exit 1 }
$updates = if ($UpdatesDir) { $UpdatesDir } else { Join-Path $root "relay\updates" }
New-Item -ItemType Directory -Force $updates | Out-Null
$certFile = Join-Path $updates "signing-cert.txt"
if ((Test-Path $certFile) -and ((Get-Content $certFile -Raw).Trim() -ne "$cert".Trim())) {
    Write-Host "This APK is signed with a different key than earlier updates, so phones couldn't install it. Not published."; exit 1
}
$latestFile = Join-Path $updates "latest.json"
if (Test-Path $latestFile) {
    $old = Get-Content $latestFile -Raw | ConvertFrom-Json
    if ($old.versionCode -ge $code) { Write-Host "versionCode $code isn't higher than the published $($old.versionCode). Bump it in app\build.gradle."; exit 1 }
}

$file = "PupTracker-$name.apk"
Copy-Item $built (Join-Path $updates $file) -Force
New-Item -ItemType Directory -Force (Join-Path $root "dist") | Out-Null
Copy-Item $built (Join-Path $root "dist\$file") -Force
$hash = (Get-FileHash (Join-Path $updates $file) -Algorithm SHA256).Hash.ToLower()
$size = (Get-Item (Join-Path $updates $file)).Length
$json = [ordered]@{ versionCode = $code; versionName = $name; file = $file; size = $size; sha256 = $hash; notes = $Notes } | ConvertTo-Json -Compress
# Written whole, then swapped in, so a phone never reads half of it.
$tmp = "$latestFile.tmp"
[System.IO.File]::WriteAllText($tmp, $json, (New-Object System.Text.UTF8Encoding $false))
Move-Item $tmp $latestFile -Force
Set-Content -Path $certFile -Value "$cert".Trim() -Encoding ascii
Get-ChildItem $updates -Filter "PupTracker-*.apk" | Where-Object { $_.Name -ne $file } | Remove-Item -Force -ErrorAction SilentlyContinue
Write-Host "Published $name (versionCode $code, $([math]::Round($size / 1MB, 1)) MB). Phones on this relay get it within a day, or from Settings > App updates."
Write-Host "Copy also in dist\$file"
