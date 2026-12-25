# Run on a dedicated, booted test AVD. JVM tests do not verify the APK's DEX on ART.
param(
    [Parameter(Mandatory)][ValidatePattern('^emulator-[0-9]+$')][string]$Serial,
    [string]$Apk = "$PSScriptRoot\app\build\outputs\apk\release\app-release.apk",
    [int]$AdbPort = 5037
)

$ErrorActionPreference = 'Stop'
$adb = if ($env:ANDROID_HOME) { "$env:ANDROID_HOME\platform-tools\adb.exe" } else { 'adb.exe' }
function Invoke-EmulatorAdb {
    $output = & $adb -P $AdbPort -s $Serial @args
    if ($LASTEXITCODE -ne 0) { throw "ADB command '$args' failed on $Serial. $output" }
    $output
}

if ((Invoke-EmulatorAdb shell getprop ro.kernel.qemu) -ne '1' -or
    (Invoke-EmulatorAdb shell getprop sys.boot_completed) -ne '1') {
    throw 'A fully booted test emulator is required.'
}
$package = 'com.rexy.knowme'
Invoke-EmulatorAdb install -r (Resolve-Path -LiteralPath $Apk).Path
$launch = Invoke-EmulatorAdb shell am start -S -W -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -n "$package/.MainActivity"
$launch
# Android can return "Status: ok" even when MainActivity crashes in onCreate.
if (-not ($launch -match 'Status: ok')) {
    throw 'Android could not launch KnowMe.'
}
$initialPid = Invoke-EmulatorAdb shell "pidof $package || true"
if (!$initialPid) { throw 'KnowMe exited while opening MainActivity.' }
Start-Sleep -Seconds 6
$currentPid = Invoke-EmulatorAdb shell "pidof $package || true"
$activities = Invoke-EmulatorAdb shell dumpsys activity activities
if ($initialPid -ne $currentPid -or
    -not ($activities -match '(topResumedActivity|mResumedActivity).*com\.rexy\.knowme/\.MainActivity\b')) {
    throw 'KnowMe did not stay in the foreground after startup.'
}
Write-Output "PASS: MainActivity remained in the foreground on $Serial (pid $currentPid)."
