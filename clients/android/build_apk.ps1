$ErrorActionPreference = "Stop"
$RepoRoot   = (Resolve-Path "$PSScriptRoot\..\..").Path
$AndroidDir = "$RepoRoot\clients\android"
$OutDir     = "$RepoRoot\releases\android"

New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
Push-Location $AndroidDir
try {
    if (Test-Path ".\gradlew.bat") {
        .\gradlew.bat assembleRelease
    } else {
        $GradleBat = Get-ChildItem -Path "$env:USERPROFILE\.gradle\wrapper\dists" -Filter "gradle.bat" -Recurse | Select-Object -First 1 -ExpandProperty FullName
        if (-not $GradleBat) { throw "gradle.bat not found" }
        & $GradleBat assembleRelease
    }
    Copy-Item "$AndroidDir\app\build\outputs\apk\release\app-release.apk" "$OutDir\KnowMe-latest.apk" -Force
    Write-Host "Built signed APK: $OutDir\KnowMe-latest.apk"
} finally {
    Pop-Location
}
