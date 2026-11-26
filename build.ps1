# Builds the Windows version of GadayBox. Needs Python 3.11+ on PATH and internet access to
# PyPI (the Python package site) and gyan.dev. It does NOT need GitHub.
#
# Result in the "output" folder:
#   GadayBox-Setup.exe      (if Inno Setup is installed)
#   GadayBox-portable.zip   (always; unzip anywhere and run "GadayBox.exe")
#
# If a download is blocked on your network, you can put the file in "build\bin" yourself and run build.bat again:
#   ffmpeg.exe, ffprobe.exe, deno.exe, aria2c.exe
$ErrorActionPreference = "Stop"
$ProgressPreference = "SilentlyContinue"   # makes downloads much faster
Set-Location $PSScriptRoot
[Net.ServicePointManager]::SecurityProtocol = [Net.SecurityProtocolType]::Tls12 -bor [Net.SecurityProtocolType]::Tls13

function Step($t) { Write-Host "`n==> $t" -ForegroundColor Cyan }
function Warn($t) { Write-Host $t -ForegroundColor Yellow }
function Run($exe, $argList) {
    & $exe @argList
    if ($LASTEXITCODE -ne 0) { throw "$exe failed (exit code $LASTEXITCODE)" }
}
function Fresh($path) {
    if (Test-Path $path) { Remove-Item $path -Recurse -Force }
    New-Item -ItemType Directory -Force $path | Out-Null
    return $path
}
function Unzip($zip, $dest) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    [IO.Compression.ZipFile]::ExtractToDirectory($zip, $dest)   # works for .zip and .whl alike
}
function Find-Exe($dir, $name) {
    $f = Get-ChildItem $dir -Recurse -Filter $name -ErrorAction SilentlyContinue | Select-Object -First 1
    if (-not $f) { return $null }
    return $f.FullName
}

# ---------------------------------------------------------------- Python
Step "Python environment"
$pyCmd = $null
foreach ($c in @("python", "py")) { if (Get-Command $c -ErrorAction SilentlyContinue) { $pyCmd = $c; break } }
if (-not $pyCmd) { throw "Python was not found. Install Python 3.11 or newer from python.org (tick 'Add python.exe to PATH') and run build.bat again." }
if (-not (Test-Path ".build-venv")) {
    if ($pyCmd -eq "py") { Run py @("-3", "-m", "venv", ".build-venv") } else { Run python @("-m", "venv", ".build-venv") }
}
$py = Join-Path $PSScriptRoot ".build-venv\Scripts\python.exe"
Run $py @("-m", "pip", "install", "--upgrade", "pip", "-q")
Run $py @("-m", "pip", "install", "-r", "requirements-desktop.txt", "-q")

# ---------------------------------------------------------------- helper programs
Step "ffmpeg, ffprobe, Deno and aria2c"
$bin = Join-Path $PSScriptRoot "build\bin"
New-Item -ItemType Directory -Force $bin | Out-Null
$tmp = Join-Path $env:TEMP "gaday-build"
New-Item -ItemType Directory -Force $tmp | Out-Null

# Downloads a Python wheel from PyPI (no GitHub) and returns the folder it was unpacked into.
function Get-Wheel($package, $label) {
    $dl = Fresh (Join-Path $tmp "wheel-$package")
    & $py -m pip download $package --no-deps --only-binary=:all: --platform win_amd64 --python-version 3.11 -d $dl -q | Out-Null
    if ($LASTEXITCODE -ne 0) { throw "pip could not download '$package' from PyPI" }
    $whl = Get-ChildItem $dl -Filter *.whl | Select-Object -First 1
    if (-not $whl) { throw "No wheel was downloaded for '$package'" }
    $out = Fresh (Join-Path $tmp "unpacked-$package")
    Unzip $whl.FullName $out
    return $out
}

# --- ffmpeg + ffprobe
if (-not ((Test-Path "$bin\ffmpeg.exe") -and (Test-Path "$bin\ffprobe.exe"))) {
    $urls = @(
        "https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip",
        "https://github.com/BtbN/FFmpeg-Builds/releases/download/latest/ffmpeg-master-latest-win64-gpl.zip"
    )
    $ok = $false
    foreach ($u in $urls) {
        try {
            Write-Host "Downloading $u"
            $zip = Join-Path $tmp "ffmpeg.zip"
            Invoke-WebRequest $u -OutFile $zip -TimeoutSec 600
            $out = Fresh (Join-Path $tmp "ffmpeg")
            Unzip $zip $out
            Copy-Item (Find-Exe $out "ffmpeg.exe") $bin -Force
            Copy-Item (Find-Exe $out "ffprobe.exe") $bin -Force
            $ok = $true; break
        } catch { Warn "That source failed: $($_.Exception.Message)" }
    }
    if (-not $ok) {
        throw "Could not download ffmpeg. Download 'ffmpeg-release-essentials.zip' from https://www.gyan.dev/ffmpeg/builds/ in your browser (or any mirror), copy ffmpeg.exe and ffprobe.exe from its bin folder into build\bin, and run build.bat again."
    }
} else { Write-Host "ffmpeg: already in build\bin" }

# --- Deno (the JavaScript engine YouTube needs). PyPI carries the official build from the Deno project.
if (-not (Test-Path "$bin\deno.exe")) {
    try {
        Write-Host "Deno: downloading from PyPI"
        $d = Get-Wheel "deno"
        Copy-Item (Find-Exe $d "deno.exe") $bin -Force
    } catch {
        Warn "Deno from PyPI failed: $($_.Exception.Message)"
        try {
            $u = "https://github.com/denoland/deno/releases/latest/download/deno-x86_64-pc-windows-msvc.zip"
            Write-Host "Deno: trying $u"
            $zip = Join-Path $tmp "deno.zip"
            Invoke-WebRequest $u -OutFile $zip -TimeoutSec 120
            Unzip $zip (Fresh (Join-Path $tmp "deno"))
            Copy-Item (Find-Exe (Join-Path $tmp "deno") "deno.exe") $bin -Force
        } catch {
            throw "Could not get Deno. Download deno.exe in your browser (or run: pip download deno --only-binary=:all: --platform win_amd64 --python-version 3.11, then unzip the .whl and take deno.exe) and put it in build\bin."
        }
    }
} else { Write-Host "Deno: already in build\bin" }

# --- aria2c (magnet links and torrents)
if (-not (Test-Path "$bin\aria2c.exe")) {
    $got = $false
    try {
        $u = "https://github.com/aria2/aria2/releases/download/release-1.37.0/aria2-1.37.0-win-64bit-build1.zip"
        Write-Host "aria2c: trying the official build ($u)"
        $zip = Join-Path $tmp "aria2.zip"
        Invoke-WebRequest $u -OutFile $zip -TimeoutSec 25
        Unzip $zip (Fresh (Join-Path $tmp "aria2"))
        Copy-Item (Find-Exe (Join-Path $tmp "aria2") "aria2c.exe") $bin -Force
        $got = $true
    } catch { Warn "The official build isn't reachable from here (GitHub is blocked?)." }
    if (-not $got) {
        try {
            Write-Host "aria2c: downloading a static build packaged on PyPI ('aria2' by WSH032)"
            $d = Get-Wheel "aria2"
            Copy-Item (Find-Exe $d "aria2c.exe") $bin -Force
            Warn "aria2c came from a community PyPI package, not from the aria2 project itself. It is the normal aria2 program; to use the official one, put its aria2c.exe in build\bin instead."
            $got = $true
        } catch { Warn "aria2c from PyPI failed: $($_.Exception.Message)" }
    }
    if (-not $got) {
        Warn "aria2c could not be downloaded. The app will still build, but magnet links and .torrent files won't work. Put aria2c.exe in build\bin and run build.bat again to add it."
    }
} else { Write-Host "aria2c: already in build\bin" }

# ---------------------------------------------------------------- package
Step "Packaging the app"
if (Test-Path "dist") { Remove-Item "dist" -Recurse -Force }
Run $py @("-m", "PyInstaller", "--noconfirm", "--clean", "--windowed",
    "--name", "GadayBox", "--icon", "assets\icon.ico",
    "--add-data", "static;static",
    "--collect-all", "yt_dlp", "--collect-all", "yt_dlp_ejs", "--collect-all", "webview",
    "--collect-all", "spotdl", "--collect-all", "ytmusicapi", "--collect-all", "pykakasi",
    "--collect-all", "SpotipyFree", "--collect-all", "syncedlyrics",
    "desktop.py")
Copy-Item $bin "dist\GadayBox\bin" -Recurse -Force

# ---------------------------------------------------------------- outputs
New-Item -ItemType Directory -Force "output" | Out-Null

Step "Portable zip"
$zipOut = Join-Path $PSScriptRoot "output\GadayBox-portable.zip"
if (Test-Path $zipOut) { Remove-Item $zipOut -Force }
Compress-Archive -Path "dist\GadayBox" -DestinationPath $zipOut -CompressionLevel Optimal
Write-Host "Done: output\GadayBox-portable.zip (unzip it anywhere and run 'GadayBox.exe')" -ForegroundColor Green

Step "Installer (optional)"
$candidates = @(
    "$env:ProgramFiles\Inno Setup 6\ISCC.exe",
    "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe",
    "$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe"
)
$iscc = $candidates | Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $iscc -and (Get-Command winget -ErrorAction SilentlyContinue)) {
    Write-Host "Inno Setup not found, trying to install it with winget..."
    try {
        winget install --id JRSoftware.InnoSetup -e --silent --accept-package-agreements --accept-source-agreements | Out-Null
        $iscc = $candidates | Where-Object { Test-Path $_ } | Select-Object -First 1
    } catch { }
}
if ($iscc) {
    Run $iscc @("installer.iss")
    Write-Host "Done: output\GadayBox-Setup.exe" -ForegroundColor Green
} else {
    Warn "Inno Setup isn't installed, so no Setup.exe was made. That's fine: use output\GadayBox-portable.zip."
    Warn "For a Setup.exe, install Inno Setup from https://jrsoftware.org/isdl.php and run build.bat again."
}
