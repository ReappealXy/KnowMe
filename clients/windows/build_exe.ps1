$ErrorActionPreference = "Stop"
$RepoRoot = (Resolve-Path "$PSScriptRoot\..\..").Path
$WinDir   = "$RepoRoot\clients\windows"
$OutDir   = "$RepoRoot\releases\windows"
$IcoPath  = "$env:TEMP\knowme_build.ico"

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null

python -c "import sys; sys.path.insert(0, r'$WinDir'); from knowme_gui import create_knowme_icon_image; create_knowme_icon_image(256, False).save(r'$IcoPath', format='ICO', sizes=[(16,16),(32,32),(48,48),(64,64),(256,256)])"

pyinstaller --noconfirm --noconsole --onefile --clean `
    --paths "$WinDir" `
    --icon "$IcoPath" `
    --distpath "$OutDir" `
    --workpath "$env:TEMP\knowme_pyi_build" `
    --specpath "$env:TEMP\knowme_pyi_build" `
    --name "KnowMe" `
    "$WinDir\knowme_gui.py"

Write-Host "Built standalone executable: $OutDir\KnowMe.exe"
