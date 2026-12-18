$ErrorActionPreference = 'Stop'
$src = Join-Path $PSScriptRoot 'src\com\rexy\knowme\watch'
$out = Join-Path $PSScriptRoot 'build\tests'
New-Item -Path $out -ItemType Directory -Force | Out-Null
$tests = @(Get-ChildItem -LiteralPath "$PSScriptRoot\tests" -Filter '*Test.java' -File)
if (!$tests.Count) { throw 'No watch tests found.' }
$files = @("$src\GuardianRules.java", "$src\CardFlow.java", "$src\NightWindow.java",
           "$src\RoundScreen.java", "$src\QuietPeriod.java") + $tests.FullName
& javac.exe --release 8 -encoding UTF-8 -Xlint:-options -d $out @files
if ($LASTEXITCODE -ne 0) { throw 'Test compilation failed.' }
foreach ($test in $tests) {
    & java.exe -ea -cp $out "com.rexy.knowme.watch.$($test.BaseName)"
    if ($LASTEXITCODE -ne 0) { throw "$($test.Name) failed." }
}
