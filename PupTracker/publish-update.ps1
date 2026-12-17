# Builds a signed release of Pup Tracker and puts it where the relay hands it out to phones (relay\updates), plus a
# copy in dist\. Then (2.13) publishes it on GitHub too, with PupRelay, so phones and relays that don't use this relay
# get updates: a GitHub release with the APK (also as PupTracker.apk, the share link), latest.json, PupRelay-<v>.jar and -windows.zip, and relay-latest.txt
# signed with the relay update key (relays install nothing that isn't signed with it).
# Phones check about once a day when the app is opened, and from Settings > App updates any time; relays 3x a day.
#   powershell -ExecutionPolicy Bypass -File publish-update.ps1 [-Notes "What's new"] [-RelayNotes "..."] [-NoBuild]
#        [-UpdatesDir folder] [-NoGitHub] [-GitHubOnly] [-RelayOnly]
# -UpdatesDir: for PupRelay.exe it's the "updates" folder inside its "data" folder.
# -GitHubOnly: only the GitHub release, from what is already in relay\updates (e.g. after committing and pushing).
# -RelayOnly (2.9.11): a relay update without a new app: puts the new PupRelay files and a newly signed relay-latest.txt
#   on the app's release that is already published (v<versionName>), replacing the old relay files. Phones see nothing.
# Bump versionCode and versionName in app\build.gradle first: phones only take a higher versionCode. Bump VERSION in
# relay\src\com\puptracker\relay\PupRelay.java when the relay changed: relays only take a higher version.
# Needs keystore.properties (never committed) pointing at the signing key, and the relay update key
# F:\PupTracker-keys\relay-update.key. Keep both backed up: without them nothing can ever be updated again.
# GitHub needs a token that may write the repository's releases: F:\PupTracker-keys\github-token.txt or
# $env:GITHUB_TOKEN, else the login git itself uses for github.com.
param([string]$Notes = "", [string]$RelayNotes = "", [switch]$NoBuild, [string]$UpdatesDir = "", [switch]$NoGitHub,
      [switch]$GitHubOnly, [switch]$RelayOnly, [string]$Repo = "SynthNest/PupTracker", [string]$RelayKey = "F:\PupTracker-keys\relay-update.key")
$ErrorActionPreference = "Stop"
$root = Split-Path -Parent $MyInvocation.MyCommand.Path
if ($RelayOnly) { $GitHubOnly = $true; $NoGitHub = $false }
if (Test-Path "F:\Tools\env.ps1") { . "F:\Tools\env.ps1" }

$gradle = Get-Content (Join-Path $root "app\build.gradle") -Raw
if ($gradle -notmatch "versionCode\s+(\d+)") { Write-Host "No versionCode in app\build.gradle"; exit 1 }
$code = [int]$Matches[1]
if ($gradle -notmatch "versionName\s+'([^']+)'") { Write-Host "No versionName in app\build.gradle"; exit 1 }
$name = $Matches[1]
$updates = if ($UpdatesDir) { $UpdatesDir } else { Join-Path $root "relay\updates" }
$file = "PupTracker-$name.apk"
$latestFile = Join-Path $updates "latest.json"

if (-not $GitHubOnly) {
    if (-not (Test-Path (Join-Path $root "keystore.properties"))) { Write-Host "keystore.properties is missing, so the release can't be signed."; exit 1 }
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
    New-Item -ItemType Directory -Force $updates | Out-Null
    $certFile = Join-Path $updates "signing-cert.txt"
    if ((Test-Path $certFile) -and ((Get-Content $certFile -Raw).Trim() -ne "$cert".Trim())) {
        Write-Host "This APK is signed with a different key than earlier updates, so phones couldn't install it. Not published."; exit 1
    }
    if (Test-Path $latestFile) {
        $old = Get-Content $latestFile -Raw | ConvertFrom-Json
        if ($old.versionCode -ge $code) { Write-Host "versionCode $code isn't higher than the published $($old.versionCode). Bump it in app\build.gradle."; exit 1 }
    }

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
}
if ($NoGitHub) { exit 0 }

# ------------------------------------------------------------------------------------------------ GitHub (2.13)
if (-not (Test-Path $latestFile) -or -not (Test-Path (Join-Path $updates $file))) { Write-Host "Nothing published in $updates for $name yet."; exit 1 }
$published = Get-Content $latestFile -Raw | ConvertFrom-Json
if ($published.versionCode -ne $code) { Write-Host "relay\updates has versionCode $($published.versionCode), not $code."; exit 1 }
if (-not (Test-Path $RelayKey)) { Write-Host "The relay update key $RelayKey is missing: relays couldn't trust the release."; exit 1 }

# PupRelay: the exe zip (new installs) and the jar (what running relays download).
$relaySrc = Get-Content (Join-Path $root "relay\src\com\puptracker\relay\PupRelay.java") -Raw
if ($relaySrc -notmatch 'public static final String VERSION = "([0-9.]+)";') { Write-Host "No VERSION in PupRelay.java"; exit 1 }
$rv = $Matches[1]
$dist = Join-Path $root "dist"
$jar = Join-Path $dist "PupRelay-$rv.jar"
$zip = Join-Path $dist "PupRelay-$rv-windows.zip"
if (-not $NoBuild -or -not (Test-Path $jar) -or -not (Test-Path $zip)) {
    & powershell -NoProfile -ExecutionPolicy Bypass -File (Join-Path $root "relay\setup\build-exe.ps1")
    if ($LASTEXITCODE -ne 0) { Write-Host "Building PupRelay failed."; exit 1 }
}
$java = Join-Path $env:JAVA_HOME "bin\java.exe"
$tag = "v$name"
$stage = Join-Path $dist "release-$name"
if (Test-Path $stage) { Remove-Item $stage -Recurse -Force }
New-Item -ItemType Directory -Force $stage | Out-Null
$dl = "https://github.com/$Repo/releases/download/$tag"
$jarHash = (Get-FileHash $jar -Algorithm SHA256).Hash.ToLower()
$manifest = "pup-relay-update 1`nversion=$rv`njar=$dl/PupRelay-$rv.jar`nsize=$((Get-Item $jar).Length)`nsha256=$jarHash`n" +
    "zip=$dl/PupRelay-$rv-windows.zip`nminLauncher=1`napp=$code`nnotes=$($RelayNotes -replace '[\r\n]+', ' ')`n"
[System.IO.File]::WriteAllText((Join-Path $stage "relay-latest.txt"), $manifest, (New-Object System.Text.UTF8Encoding $false))
cmd /c "`"$java`" `"$(Join-Path $root 'relay\setup\UpdateSigner.java')`" sign `"$RelayKey`" `"$(Join-Path $stage 'relay-latest.txt')`" 2>nul"
if ($LASTEXITCODE -ne 0) { Write-Host "Signing relay-latest.txt failed."; exit 1 }
if ($RelayOnly) { Copy-Item $jar, $zip $stage }
else {
    Copy-Item (Join-Path $updates $file), $latestFile, $jar, $zip $stage
    # The same APK under a name that never changes (2.13.2): releases/latest/download/PupTracker.apk is the app's share link.
    Copy-Item (Join-Path $updates $file) (Join-Path $stage "PupTracker.apk")
}

# The token: a file, the environment, or git's own login for github.com (never printed, never saved by this).
$token = ""
$tokenFile = "F:\PupTracker-keys\github-token.txt"
if (Test-Path $tokenFile) { $token = (Get-Content $tokenFile -Raw).Trim() }
elseif ($env:GITHUB_TOKEN) { $token = $env:GITHUB_TOKEN }
else {
    $env:GCM_INTERACTIVE = "never"; $env:GIT_TERMINAL_PROMPT = "0"
    # Through a file: Windows PowerShell's pipe to a program garbles the first line.
    $ask = [IO.Path]::GetTempFileName()
    [IO.File]::WriteAllText($ask, "protocol=https`nhost=github.com`n`n", (New-Object Text.ASCIIEncoding))
    $cred = cmd /c "git credential fill < `"$ask`" 2>nul"
    Remove-Item $ask -Force
    $line = $cred | Where-Object { $_ -like "password=*" } | Select-Object -First 1
    if ($line) { $token = $line.Substring(9) }
}
if (-not $token) { Write-Host "No GitHub token: put one in $tokenFile (fine-grained, Contents: read and write on $Repo)."; exit 1 }
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12
$h = @{ Authorization = "Bearer $token"; Accept = "application/vnd.github+json"; "X-GitHub-Api-Version" = "2022-11-28"; "User-Agent" = "PupTracker-publish" }
$api = "https://api.github.com/repos/$Repo"

$types = @{ ".apk" = "application/vnd.android.package-archive"; ".json" = "application/json"; ".jar" = "application/java-archive"; ".zip" = "application/zip"; ".txt" = "text/plain"; ".sig" = "text/plain" }
function Send-Asset($rel, $f) {
    $up = "https://uploads.github.com/repos/$Repo/releases/$($rel.id)/assets?name=$([uri]::EscapeDataString($f.Name))"
    Invoke-RestMethod -Headers $h -Uri $up -Method Post -InFile $f.FullName -ContentType $types[$f.Extension] | Out-Null
    Write-Host "  uploaded $($f.Name)"
}

if ($RelayOnly) {
    # The app's release stays as it is; only the relay files change. New jar and zip first (new names), then the
    # signed relay-latest.txt that points at them, then the old relay files go. A relay asking in between finds the
    # old version or, for a moment, nothing, and asks again later.
    $rel = $null
    try { $rel = Invoke-RestMethod -Headers $h -Uri "$api/releases/tags/$tag" -Method Get } catch { $rel = $null }
    if (-not $rel -or $rel.draft) { Write-Host "Release $tag isn't published on GitHub: publish the app first."; exit 1 }
    $isRelayFile = { param($n) $n -match '^PupRelay-.*\.(jar|zip)$' -or $n -match '^relay-latest\.txt(\.sig)?$' }
    $old = @($rel.assets | Where-Object { $_ -and (& $isRelayFile $_.name) })
    $new = @(Get-ChildItem $stage -File)
    foreach ($a in $old) { if ($new.Name -contains $a.name -and $a.name -like "PupRelay-*") { Write-Host "$($a.name) is already on ${tag}: bump VERSION in PupRelay.java."; exit 1 } }
    foreach ($f in $new | Where-Object { $_.Name -like "PupRelay-*" }) { Send-Asset $rel $f }
    foreach ($a in $old | Where-Object { $_.name -like "relay-latest*" }) { Invoke-RestMethod -Headers $h -Uri "$api/releases/assets/$($a.id)" -Method Delete | Out-Null }
    foreach ($f in $new | Where-Object { $_.Name -like "relay-latest*" }) { Send-Asset $rel $f }
    foreach ($a in $old | Where-Object { $_.name -like "PupRelay-*" }) { Invoke-RestMethod -Headers $h -Uri "$api/releases/assets/$($a.id)" -Method Delete | Out-Null; Write-Host "  removed $($a.name)" }
    if ($RelayNotes) {
        $body = @{ body = "$($rel.body)`n`nRelay $rv`: $RelayNotes" } | ConvertTo-Json
        Invoke-RestMethod -Headers $h -Uri "$api/releases/$($rel.id)" -Method Patch -Body ([Text.Encoding]::UTF8.GetBytes($body)) -ContentType "application/json" | Out-Null
    }
    Write-Host "Relay $rv is on $tag on GitHub: https://github.com/$Repo/releases/tag/$tag"
    exit 0
}

# A draft first, so nobody sees the release until every file is there; then it's published as the latest.
$rel = $null
try { $rel = Invoke-RestMethod -Headers $h -Uri "$api/releases/tags/$tag" -Method Get } catch { $rel = $null }
if ($rel -and -not $rel.draft) { Write-Host "Release $tag is already published on GitHub."; exit 1 }
if (-not $rel) {
    # Drafts aren't found by tag: look through the newest ones.
    $rel = (Invoke-RestMethod -Headers $h -Uri "$api/releases?per_page=30" -Method Get) | Where-Object { $_.tag_name -eq $tag -and $_.draft } | Select-Object -First 1
}
if (-not $rel) {
    $body = @{ tag_name = $tag; target_commitish = "main"; name = "Pup Tracker $name"; body = $(if ($Notes) { $Notes } else { "Pup Tracker $name" }); draft = $true } | ConvertTo-Json
    $rel = Invoke-RestMethod -Headers $h -Uri "$api/releases" -Method Post -Body ([Text.Encoding]::UTF8.GetBytes($body)) -ContentType "application/json"
}
foreach ($a in @($rel.assets)) { if ($a) { Invoke-RestMethod -Headers $h -Uri "$api/releases/assets/$($a.id)" -Method Delete | Out-Null } }
foreach ($f in Get-ChildItem $stage -File) { Send-Asset $rel $f }
$pub = @{ draft = $false; make_latest = "true" } | ConvertTo-Json
Invoke-RestMethod -Headers $h -Uri "$api/releases/$($rel.id)" -Method Patch -Body $pub -ContentType "application/json" | Out-Null
Write-Host "Published $tag on GitHub (relay $rv): https://github.com/$Repo/releases/tag/$tag"
