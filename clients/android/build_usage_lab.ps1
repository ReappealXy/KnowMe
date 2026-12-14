$ErrorActionPreference = "Stop"
$AndroidDir = $PSScriptRoot
$OutDir = Join-Path $AndroidDir "..\..\releases\android"
$Gradle = Join-Path $AndroidDir "gradlew.bat"
if (-not (Test-Path -LiteralPath $Gradle)) {
    $Gradle = Get-ChildItem "$env:USERPROFILE\.gradle\wrapper\dists\gradle-8.10-*" -Filter "gradle.bat" -Recurse -ErrorAction SilentlyContinue |
        Select-Object -First 1 -ExpandProperty FullName
    if (-not $Gradle) { $Gradle = (Get-Command "gradle.bat" -ErrorAction Stop).Source }
}

Push-Location $AndroidDir
try {
    & $Gradle :usageLab:testReleaseUnitTest :usageLab:lintRelease :usageLab:assembleRelease
    if ($LASTEXITCODE -ne 0) { throw "Usage lab checks failed ($LASTEXITCODE)" }
    $Dir = Join-Path $AndroidDir "usageLab\build\outputs\apk\release"
    $Metadata = Get-Content -Encoding UTF8 -Raw -LiteralPath "$Dir\output-metadata.json" | ConvertFrom-Json
    $Item = $Metadata.elements[0]
    if ($Metadata.applicationId -ne "com.rexy.knowme.usagelab" -or $Item.outputFile -ne "usageLab-release.apk") {
        throw "Unexpected lab package"
    }
    New-Item -ItemType Directory -Path $OutDir -Force | Out-Null
    $Dest = Join-Path $OutDir "KnowMe-UsageLab-v$($Item.versionName).apk"
    Copy-Item -LiteralPath "$Dir\$($Item.outputFile)" -Destination $Dest -Force
    Get-FileHash -Algorithm SHA256 -LiteralPath $Dest
} finally {
    Pop-Location
}
