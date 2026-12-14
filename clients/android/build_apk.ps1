$ErrorActionPreference = "Stop"
$RepoRoot   = (Resolve-Path "$PSScriptRoot\..\..").Path
$AndroidDir = "$RepoRoot\clients\android"
$OutDir     = "$RepoRoot\releases\android"

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
Push-Location $AndroidDir
try {
    if (Test-Path ".\gradlew.bat") {
        .\gradlew.bat :app:assembleRelease
    } else {
        $GradleBat = Get-ChildItem -Path "$env:USERPROFILE\.gradle\wrapper\dists\gradle-8.10-*" -Filter "gradle.bat" -Recurse | Select-Object -First 1 -ExpandProperty FullName
        if (-not $GradleBat) { throw "gradle.bat not found" }
        & $GradleBat :app:assembleRelease
    }
    if ($LASTEXITCODE -ne 0) { throw "Android build failed ($LASTEXITCODE)" }
    $ReleaseDir = "$AndroidDir\app\build\outputs\apk\release"
    $Metadata = Get-Content -Raw -Encoding UTF8 "$ReleaseDir\output-metadata.json" | ConvertFrom-Json
    $Version = $Metadata.elements[0].versionName
    if ($Metadata.elements[0].outputFile -ne "app-release.apk") { throw "A signed release is required" }
    Copy-Item "$ReleaseDir\app-release.apk" "$OutDir\KnowMe-v$Version.apk" -Force
    Copy-Item "$ReleaseDir\app-release.apk" "$OutDir\KnowMe-latest.apk" -Force
    Write-Host "Built signed APK: $OutDir\KnowMe-v$Version.apk"
} finally {
    Pop-Location
}
