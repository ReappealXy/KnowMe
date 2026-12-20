param([string]$Sdk)

$ErrorActionPreference = 'Stop'
if (!$Sdk) {
    $Sdk = @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT, "$env:LOCALAPPDATA\Android\Sdk", 'D:\Environment\android-sdk') |
        Where-Object { $_ -and (Test-Path -LiteralPath "$_\platforms\android-35\android.jar") } |
        Select-Object -First 1
}
if (!$Sdk) { throw 'Android SDK 35 not found. Pass -Sdk with its location.' }

$tools = Join-Path $Sdk 'build-tools\35.0.0'
$android = Join-Path $Sdk 'platforms\android-35\android.jar'
$build = Join-Path $PSScriptRoot 'build'
$work = Join-Path $build ([guid]::NewGuid().ToString('N'))
$keyDir = Join-Path $env:LOCALAPPDATA 'KnowMe\Watch'
$key = Join-Path $keyDir 'knowme-watch-local.jks'
$apk = Join-Path $build 'KnowMe-Watch.apk'

function Invoke-WatchBuildTool($tool) {
    & $tool @args
    if ($LASTEXITCODE -ne 0) { throw "$tool failed with exit code $LASTEXITCODE" }
}

New-Item -ItemType Directory -Force -Path "$work\classes", "$work\dex", "$work\gen", $keyDir | Out-Null
try {
    $sources = @(Get-ChildItem -LiteralPath "$PSScriptRoot\src" -File -Recurse -Filter '*.java' |
        Select-Object -ExpandProperty FullName)
    if (!$sources.Count) { throw 'No Java sources found.' }

    Invoke-WatchBuildTool "$tools\aapt2.exe" compile --dir "$PSScriptRoot\res" -o "$work\res.zip"
    Invoke-WatchBuildTool "$tools\aapt2.exe" link -o "$work\app.apk" -I $android `
        -0 .mp4 `
        --java "$work\gen" `
        --manifest "$PSScriptRoot\AndroidManifest.xml" --min-sdk-version 30 --target-sdk-version 35 "$work\res.zip"
    $genSources = @(Get-ChildItem -LiteralPath "$work\gen" -File -Recurse -Filter '*.java' |
        Select-Object -ExpandProperty FullName)
    $allSources = $sources + $genSources
    Invoke-WatchBuildTool javac.exe --release 8 -encoding UTF-8 -classpath $android -d "$work\classes" @allSources
    Invoke-WatchBuildTool jar.exe cf "$work\classes.jar" -C "$work\classes" .
    Invoke-WatchBuildTool "$tools\d8.bat" --min-api 30 --lib $android --output "$work\dex" "$work\classes.jar"
    Invoke-WatchBuildTool jar.exe uf "$work\app.apk" -C "$work\dex" classes.dex
    Invoke-WatchBuildTool "$tools\zipalign.exe" -f 4 "$work\app.apk" "$work\aligned.apk"

    if (!(Test-Path -LiteralPath $key)) {
        Invoke-WatchBuildTool keytool.exe -genkeypair -noprompt -keystore $key -alias knowmewatch `
            -storepass knowmewatch -keypass knowmewatch -keyalg RSA -keysize 2048 -validity 10000 `
            -dname 'CN=KnowMe Watch Local'
    }
    Invoke-WatchBuildTool "$tools\apksigner.bat" sign --ks $key --ks-key-alias knowmewatch `
        --ks-pass pass:knowmewatch --key-pass pass:knowmewatch --v4-signing-enabled false `
        --out "$work\signed.apk" "$work\aligned.apk"
    Invoke-WatchBuildTool "$tools\apksigner.bat" verify --verbose "$work\signed.apk"
    Copy-Item -LiteralPath "$work\signed.apk" -Destination $apk -Force
    Write-Output $apk
} finally {
    if ((Split-Path -Parent $work) -eq $build -and (Split-Path -Leaf $work) -match '^[a-f0-9]{32}$') {
        Remove-Item -LiteralPath $work -Recurse -Force
    }
}
