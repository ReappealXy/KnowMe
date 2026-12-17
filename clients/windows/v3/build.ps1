param([switch]$ReuseCompanion, [switch]$ReuseNodeModules)
$ErrorActionPreference = "Stop"
$Root = (Resolve-Path "$PSScriptRoot\..\..\..").Path
$Out = Join-Path $Root "releases\windows"
$Stage = Join-Path $Out ("v3-package-" + [guid]::NewGuid().ToString("N"))
New-Item -ItemType Directory -Force -Path $Stage | Out-Null
Push-Location $PSScriptRoot
try {
    if (-not $ReuseNodeModules) {
        npm.cmd ci --no-audit --no-fund
        if ($LASTEXITCODE) { throw "npm ci failed" }
    }
    npm.cmd run build
    if ($LASTEXITCODE) { throw "UI build failed" }
    cargo build --manifest-path src-tauri/Cargo.toml --locked --release --features custom-protocol
    if ($LASTEXITCODE) { throw "Desktop build failed" }
    if (-not $ReuseCompanion) { & "$PSScriptRoot\build_companion.ps1" }
    Copy-Item -LiteralPath "src-tauri\target\release\knowme-desktop.exe" -Destination "$Stage\KnowMe.exe"
    Copy-Item -LiteralPath "$Out\v3-sidecar\companion","..\browser_extension" -Recurse -Destination $Stage
    Copy-Item -LiteralPath "LICENSE","NOTICE.md","TRADEMARKS.md","INSTALL.txt" -Destination $Stage
    Get-ChildItem -LiteralPath "src\assets\fonts" -Recurse -File -Include "*.txt","*.md" | ForEach-Object {
        $dir = Join-Path "$Stage\fonts" $_.Directory.Name
        New-Item -ItemType Directory -Force -Path $dir | Out-Null
        Copy-Item -LiteralPath $_.FullName -Destination $dir
    }
    python verify_companion.py "$Stage\companion\KnowMeCompanion.exe" "$Out\v3-companion-report.json"
    if ($LASTEXITCODE) { throw "Companion self-test failed" }
    $Probe = Start-Process -FilePath "$Stage\KnowMe.exe" -ArgumentList "--verify-package" -WindowStyle Hidden -Wait -PassThru
    if ($Probe.ExitCode) { throw "Headless package check failed ($($Probe.ExitCode))" }
    $Iscc = @("$env:LOCALAPPDATA\Programs\Inno Setup 6\ISCC.exe",
        "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe","$env:ProgramFiles\Inno Setup 6\ISCC.exe") |
        Where-Object { Test-Path -LiteralPath $_ } | Select-Object -First 1
    if (-not $Iscc) { $Iscc = (Get-Command ISCC.exe -ErrorAction Stop).Source }
    & $Iscc /Q "/DStage=$Stage" "/DOutput=$Out" "KnowMe3.iss"
    if ($LASTEXITCODE) { throw "Installer build failed" }
    Get-FileHash -Algorithm SHA256 "$Out\KnowMe-Setup-v3.0.2-x64.exe"
} finally { Pop-Location }
