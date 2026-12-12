$ErrorActionPreference = "Stop"
[Console]::OutputEncoding = [System.Text.Encoding]::UTF8

$RepoRoot  = (Resolve-Path "$PSScriptRoot\..\..").Path
$WinDir    = "$RepoRoot\clients\windows"
$OutDir    = "$RepoRoot\releases\windows"
$BuildRoot = "$env:TEMP\knowme_v2_build"
$DistRoot  = "$BuildRoot\pyi_dist"
$WorkRoot  = "$BuildRoot\pyi_work"

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
New-Item -ItemType Directory -Force -Path $BuildRoot | Out-Null

# Ensure UTF-8 with BOM on Inno Setup files so Chinese renders cleanly in ISCC Unicode
python -c "
from pathlib import Path
inst = Path(r'$WinDir\installer')
for name in ('ChineseSimplified.isl', 'LICENSE_CN.txt', 'KnowMeSetup.iss'):
    p = inst / name
    raw = p.read_bytes()
    if not raw.startswith(b'\xef\xbb\xbf'):
        p.write_bytes(b'\xef\xbb\xbf' + raw)
"

# Gracefully stop any running KnowMe.exe before packaging
Get-Process -Name "KnowMe" -ErrorAction SilentlyContinue | Stop-Process -Force -ErrorAction SilentlyContinue

Write-Host "[1/2] Building KnowMe v2.0 Native WebView2 Application via PyInstaller (--onedir)..." -ForegroundColor Cyan
python -m PyInstaller --noconfirm --noconsole --onedir --clean `
    --paths "$WinDir" `
    --icon "$WinDir\assets\app_icon.ico" `
    --add-data "$WinDir\desktop_ui;desktop_ui" `
    --add-data "$WinDir\assets;assets" `
    --add-data "$WinDir\icon_candidates;icon_candidates" `
    --add-data "$WinDir\browser_extension;browser_extension" `
    --collect-all webview `
    --collect-all pythonnet `
    --collect-all clr_loader `
    --exclude-module numpy `
    --exclude-module scipy `
    --exclude-module matplotlib `
    --exclude-module pandas `
    --exclude-module PySide6 `
    --exclude-module PyQt6 `
    --exclude-module tkinter `
    --distpath "$DistRoot" `
    --workpath "$WorkRoot" `
    --specpath "$BuildRoot" `
    --name "KnowMe" `
    "$WinDir\knowme_gui.py"

if ($LASTEXITCODE -ne 0) {
    throw "PyInstaller build failed with exit code $LASTEXITCODE"
}

# Locate Inno Setup 6 Compiler (ISCC.exe)
$IsccCandidates = @(
    "$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe",
    "C:\Program Files (x86)\Inno Setup 6\ISCC.exe",
    "C:\Program Files\Inno Setup 6\ISCC.exe"
)
$IsccExe = $IsccCandidates | Where-Object { Test-Path $_ } | Select-Object -First 1
if (-not $IsccExe) {
    $cmd = Get-Command "iscc" -ErrorAction SilentlyContinue
    if ($cmd) { $IsccExe = $cmd.Source }
}
if (-not $IsccExe) {
    throw "Inno Setup 6 (ISCC.exe) not found!"
}

# Remove older installer builds in releases/windows so only the latest official installer remains
Get-ChildItem "$OutDir\KnowMe*.exe" -ErrorAction SilentlyContinue | Remove-Item -Force -ErrorAction SilentlyContinue

Write-Host "[2/2] Compiling Full Chinese Windows Setup Wizard via Inno Setup 6..." -ForegroundColor Cyan
& $IsccExe /Qp "/DDistDir=$DistRoot\KnowMe" "/DOutputDirPath=$OutDir" "$WinDir\installer\KnowMeSetup.iss"
if ($LASTEXITCODE -ne 0) {
    throw "Inno Setup compilation failed with exit code $LASTEXITCODE"
}

$SetupFile = "$OutDir\KnowMe-Setup-v2.1.0-x64.exe"
$SizeMB = [math]::Round((Get-Item $SetupFile).Length / 1MB, 2)
Write-Host "Successfully built installer: $SetupFile ($SizeMB MB)" -ForegroundColor Green
