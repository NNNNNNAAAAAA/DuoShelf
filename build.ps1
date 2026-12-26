param([Parameter(ValueFromRemainingArguments=$true)][string[]]$Tasks)
$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot
if (!$Tasks) { $Tasks = @(':app:testQaUnitTest', ':app:assembleDebug') }
$local = Join-Path $PSScriptRoot '.local'
$env:ANDROID_USER_HOME = Join-Path $local 'android-user'
$env:GRADLE_USER_HOME = Join-Path $local 'gradle'
if (Test-Path -LiteralPath "$local\sdk\platforms\android-36\android.jar") {
    $env:ANDROID_HOME = "$local\sdk"
}
if (Test-Path -LiteralPath "$local\tools.ps1") { . "$local\tools.ps1" }
if (!$gradleCommand) { $gradleCommand = Join-Path $PSScriptRoot 'gradlew.bat' }
& $gradleCommand --console=plain @Tasks
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
if (($Tasks -match 'assembleDebug') -and (Test-Path -LiteralPath 'app\build\outputs\apk\debug\app-debug.apk')) {
    New-Item -ItemType Directory -Force -Path 'dist' | Out-Null
    Copy-Item -LiteralPath 'app\build\outputs\apk\debug\app-debug.apk' -Destination 'dist\DuoShelf-debug.apk'
    Get-FileHash -LiteralPath 'dist\DuoShelf-debug.apk' -Algorithm SHA256
}
