$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$adb = if ($env:DUOSHELF_ADB) { $env:DUOSHELF_ADB } elseif (Test-Path -LiteralPath "$root\.local\sdk\platform-tools\adb.exe") { "$root\.local\sdk\platform-tools\adb.exe" } else { (Get-Command adb.exe).Source }
$expected = $env:DUOSHELF_TEST_MODEL
if (!$expected) { throw 'Set DUOSHELF_TEST_MODEL to the exact model of a dedicated test device.' }
$pattern = '^\S+\s+device\s+.*\bmodel:' + [regex]::Escape($expected.Replace(' ', '_')) + '(\s|$)'
$found = @(& $adb devices -l | Where-Object { $_ -match $pattern })
if ($found.Count -ne 1) { throw 'Expected a single connected device of the configured model.' }
$serial = ($found[0] -split '\s+')[0]
$model = (& $adb -s $serial shell getprop ro.product.model | Out-String).Trim()
if ($model -ne $expected) { throw 'Refusing to operate on an unverified device.' }
function Invoke-CheckedAdb {
    & $adb -s $serial @args
    if ($LASTEXITCODE) {throw "ADB failed (code $LASTEXITCODE)"}
}
