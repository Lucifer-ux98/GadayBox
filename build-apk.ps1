# Builds the Android APK on Windows. No GitHub and no Android Studio needed.
# It downloads (once) into the "build-android" folder: a JDK 17 (Microsoft), the Android command-line tools and
# SDK 35 (dl.google.com), and Gradle 8.9 (services.gradle.org). The app's libraries come from Google Maven and
# Maven Central. About 1.5 GB of downloads the first time, then it is quick.
# Result: output\GadayBox-<type>.apk  (if unsure, use the "universal" one)
$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"
Set-Location $PSScriptRoot
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 -bor [Net.SecurityProtocolType]::Tls13

function Step($t) { Write-Host "`n==> $t" -ForegroundColor Cyan }
function Unzip($zip, $dest) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [IO.Compression.ZipFile]::ExtractToDirectory($zip, $dest)
}
function Get-File($url, $out) {
    Write-Host "Downloading $url"
    Invoke-WebRequest $url -OutFile $out -TimeoutSec 1800
}

$root = Join-Path $PSScriptRoot "build-android"
New-Item -ItemType Directory -Force $root | Out-Null

Step "Java 17"
$jdkHome = $null
$existing = Get-ChildItem (Join-Path $root "jdk") -Directory -ErrorAction SilentlyContinue | Select-Object -First 1
if ($existing) { $jdkHome = $existing.FullName }
if (-not $jdkHome) {
    $zip = Join-Path $root "jdk.zip"
    Get-File "https://aka.ms/download-jdk/microsoft-jdk-17-windows-x64.zip" $zip
    $dest = Join-Path $root "jdk"
    New-Item -ItemType Directory -Force $dest | Out-Null
    Unzip $zip $dest
    Remove-Item $zip
    $jdkHome = (Get-ChildItem $dest -Directory | Select-Object -First 1).FullName
}
$env:JAVA_HOME = $jdkHome
$env:Path = "$jdkHome\bin;$env:Path"
Write-Host "Using $jdkHome"

Step "Android SDK"
$sdk = Join-Path $root "sdk"
$sdkmanager = Join-Path $sdk "cmdline-tools\latest\bin\sdkmanager.bat"
if (-not (Test-Path $sdkmanager)) {
    $zip = Join-Path $root "cmdline-tools.zip"
    Get-File "https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip" $zip
    $tmp = Join-Path $root "cmdline-tmp"
    if (Test-Path $tmp) { Remove-Item $tmp -Recurse -Force }
    Unzip $zip $tmp
    New-Item -ItemType Directory -Force (Join-Path $sdk "cmdline-tools") | Out-Null
    Move-Item (Join-Path $tmp "cmdline-tools") (Join-Path $sdk "cmdline-tools\latest")
    Remove-Item $tmp -Recurse -Force; Remove-Item $zip
}
if (-not (Test-Path (Join-Path $sdk "platforms\android-35"))) {
    # accept the SDK licences (Google's standard terms) and install what the app needs
    ("y`n" * 40) | & $sdkmanager "--sdk_root=$sdk" --licenses | Out-Null
    & $sdkmanager "--sdk_root=$sdk" "platforms;android-35" "build-tools;35.0.0"
    if ($LASTEXITCODE -ne 0) { throw "The Android SDK could not be installed (is dl.google.com reachable?)" }
}
$env:ANDROID_HOME = $sdk
$env:ANDROID_SDK_ROOT = $sdk
Set-Content -Path "android\local.properties" -Value ("sdk.dir=" + ($sdk -replace "\\", "\\")) -Encoding ASCII

Step "Gradle"
$gradleDir = Join-Path $root "gradle-8.9"
if (-not (Test-Path "$gradleDir\bin\gradle.bat")) {
    $zip = Join-Path $root "gradle.zip"
    Get-File "https://services.gradle.org/distributions/gradle-8.9-bin.zip" $zip
    Unzip $zip $root
    Remove-Item $zip
}

Step "Building the APK (the first time takes 10 to 20 minutes)"
& "$gradleDir\bin\gradle.bat" -p android assembleRelease --no-daemon
if ($LASTEXITCODE -ne 0) { throw "Gradle failed (exit code $LASTEXITCODE). Scroll up for the first red error." }

Step "Collecting the APK"
New-Item -ItemType Directory -Force "output" | Out-Null
$apks = Get-ChildItem "android\app\build\outputs\apk\release" -Filter "app-*-release.apk"
if (-not $apks) { $apks = Get-ChildItem "android\app\build\outputs\apk\release" -Filter "*.apk" }
foreach ($f in $apks) {
    $n = $f.Name -replace "^app-", "" -replace "-release\.apk$", "" -replace "\.apk$", ""
    Copy-Item $f.FullName "output\GadayBox-$n.apk" -Force
    Write-Host "Done: output\GadayBox-$n.apk" -ForegroundColor Green
}
Write-Host "If unsure which to use, pick the "universal" file; it works on every phone. Copy it to your phone and open it to install." -ForegroundColor Green
