# Build the private stdin/stdout service in an isolated Python environment.
$ErrorActionPreference = "Stop"
$WindowsDir = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot "..")).Path
$RootDir = (Resolve-Path -LiteralPath (Join-Path $WindowsDir "..\..")).Path
$Stage = Join-Path $RootDir "releases\windows\v3-sidecar"
$Environment = Join-Path $Stage "build-venv"
$Python = Join-Path $Environment "Scripts\python.exe"
$Work = Join-Path $Stage "work"
$Companion = Join-Path $Stage "companion"
$Executable = Join-Path $Companion "KnowMeCompanion.exe"

New-Item -ItemType Directory -Force -Path $Work | Out-Null
if (-not (Test-Path -LiteralPath $Python)) {
    python -m venv $Environment
    if ($LASTEXITCODE -ne 0) { throw "Creating the companion build environment failed." }
}
& $Python -m pip install -q --disable-pip-version-check --only-binary=:all: -r (Join-Path $PSScriptRoot "requirements-companion.txt")
if ($LASTEXITCODE -ne 0) { throw "Installing the companion dependencies failed." }

# PyInstaller names the onedir folder after the executable. Rename only
# the generated file afterwards to match the Tauri child process path.
& $Python -m PyInstaller --noconfirm --clean --console --onedir --noupx --log-level WARN `
    --paths $WindowsDir --icon (Join-Path $WindowsDir "assets\app_icon.ico") `
    --collect-all winrt --collect-all pycaw --hidden-import win32gui --hidden-import win32process `
    --exclude-module webview --exclude-module pythonnet --exclude-module tkinter `
    --distpath $Stage --workpath $Work --specpath $Work `
    --name companion (Join-Path $WindowsDir "knowme_companion.py")
if ($LASTEXITCODE -ne 0) { throw "Bundling the companion failed." }
Rename-Item -LiteralPath (Join-Path $Companion "companion.exe") -NewName "KnowMeCompanion.exe"
& $Python (Join-Path $PSScriptRoot "verify_companion.py") $Executable (Join-Path $Stage "self-test.json")
if ($LASTEXITCODE -ne 0) { throw "The bundled companion did not pass the isolated self-test." }
Write-Host "Verified $Executable"
