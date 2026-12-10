# Builds PupRelay.exe: the relay plus its setup window, with its own small Java inside, so the person running it doesn't
# need to install anything. Needs a JDK 17 or newer (it has jlink and jpackage); nothing is downloaded.
#   powershell -ExecutionPolicy Bypass -File build-exe.ps1 [-Jdk C:\path\to\jdk]
# Result: ..\..\dist\PupRelay-<version>-windows.zip (unzip anywhere, double-click PupRelay.exe) and
# ..\..\dist\PupRelay-<version>.jar (what a running PupRelay.exe downloads to update itself, 2.13).
# The version is PupRelay.VERSION.
param([string]$Jdk = "")
$ErrorActionPreference = "Stop"

$here = Split-Path -Parent $MyInvocation.MyCommand.Path
$relay = Split-Path -Parent $here
$root = Split-Path -Parent $relay
if (-not $Jdk) {
    if ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME "bin\jpackage.exe"))) { $Jdk = $env:JAVA_HOME }
    else { $Jdk = (Get-ChildItem "F:\Tools" -Directory -Filter "jdk-*" | Sort-Object Name -Descending | Select-Object -First 1).FullName }
}
$bin = Join-Path $Jdk "bin"
if (-not (Test-Path (Join-Path $bin "jpackage.exe"))) { throw "Need a JDK 17+ with jpackage (pass -Jdk)." }

$relaySrc = Get-Content (Join-Path $relay "src\com\puptracker\relay\PupRelay.java") -Raw
if ($relaySrc -notmatch 'public static final String VERSION = "([0-9.]+)";') { throw "No VERSION in PupRelay.java" }
$Version = $Matches[1]

$build = Join-Path $here "build"
if (Test-Path $build) { Remove-Item $build -Recurse -Force }
$classes = Join-Path $build "classes"; $inDir = Join-Path $build "input"; $image = Join-Path $build "image"
New-Item -ItemType Directory -Force $classes, $inDir, $image | Out-Null

Write-Host "Compiling..."
$sources = @(
    (Join-Path $relay "src\com\puptracker\relay\PupRelay.java"),
    (Join-Path $relay "src\com\puptracker\relay\RouterSetup.java"),
    (Join-Path $here "src\com\puptracker\relay\setup\RelayApp.java"),
    (Join-Path $here "src\com\puptracker\relay\setup\Launcher.java"))
& (Join-Path $bin "javac.exe") --release 17 -encoding UTF-8 -d $classes @sources
if ($LASTEXITCODE -ne 0) { throw "javac failed" }
& (Join-Path $bin "jar.exe") --create --file (Join-Path $inDir "pup-relay.jar") --main-class com.puptracker.relay.setup.Launcher -C $classes .
if ($LASTEXITCODE -ne 0) { throw "jar failed" }

$ico = Join-Path $build "PupRelay.ico"
& (Join-Path $bin "java.exe") -cp $classes com.puptracker.relay.setup.RelayApp --make-icon $ico
if ($LASTEXITCODE -ne 0) { throw "icon failed" }

Write-Host "Making a small Java for it..."
$runtime = Join-Path $build "runtime"
& (Join-Path $bin "jlink.exe") --add-modules java.base,java.desktop,jdk.crypto.ec --strip-debug --no-header-files --no-man-pages --compress=2 --output $runtime
if ($LASTEXITCODE -ne 0) { throw "jlink failed" }

Write-Host "Packaging PupRelay.exe..."
& (Join-Path $bin "jpackage.exe") --type app-image --name PupRelay --input $inDir --main-jar pup-relay.jar `
    --main-class com.puptracker.relay.setup.Launcher --runtime-image $runtime --icon $ico --dest $image `
    --app-version $Version --vendor "Pup Tracker" --description "Pup Tracker relay" `
    --java-options "-Xmx256m" --java-options "-XX:-UsePerfData"
if ($LASTEXITCODE -ne 0) { throw "jpackage failed" }

$app = Join-Path $image "PupRelay"
Copy-Item (Join-Path $here "Start here.txt") $app

$dist = Join-Path $root "dist"
New-Item -ItemType Directory -Force $dist | Out-Null
Copy-Item (Join-Path $inDir "pup-relay.jar") (Join-Path $dist "PupRelay-$Version.jar") -Force
$zip = Join-Path $dist "PupRelay-$Version-windows.zip"
if (Test-Path $zip) { Remove-Item $zip -Force }
Compress-Archive -Path $app -DestinationPath $zip
$mb = [math]::Round((Get-Item $zip).Length / 1MB, 1)
Write-Host "Done: $zip ($mb MB)"
