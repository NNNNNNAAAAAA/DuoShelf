param([string]$NotesFile)
$ErrorActionPreference = 'Stop'
Set-Location -LiteralPath $PSScriptRoot
$local = Join-Path $PSScriptRoot '.local'
if (Test-Path -LiteralPath "$local\sdk\build-tools\36.0.0\apksigner.bat") { $env:ANDROID_HOME = "$local\sdk" }
if (Test-Path -LiteralPath "$local\tools.ps1") { . "$local\tools.ps1" }
if (!(Test-Path -LiteralPath 'app\build\outputs\apk\release\app-release-unsigned.apk')) {
    throw 'Build the unsigned release APK first'
}
$version = [regex]::Match((Get-Content 'app/build.gradle.kts' -Raw),'versionName\s*=\s*"([0-9.]+)"').Groups[1].Value
if ($version -notmatch '^(0|[1-9][0-9]{0,3})\.(0|[1-9][0-9]?)\.(0|[1-9][0-9]?)$') { throw 'Expected a stable version x.y.z' }
$code = [int]$Matches[1] * 10000 + [int]$Matches[2] * 100 + [int]$Matches[3]
if ($code -lt 10200) { throw 'cn.duoshelf starts at version 1.2.0' }
$notes = if ($NotesFile) { (Get-Content -LiteralPath $NotesFile -Raw -Encoding utf8).Trim() } else { '' }
if ($notes.Length -gt 1500) { throw 'Update notes are limited to 1500 characters' }
$keystore = $env:DUOSHELF_KEYSTORE
$aliasName = if ($env:DUOSHELF_ALIAS) { $env:DUOSHELF_ALIAS } else { 'duoshelf' }
$inherited = $env:DUOSHELF_STORE_PASS
try {
    if (!$keystore -and (Test-Path -LiteralPath "$local\signing\password.dpapi")) {
        $keystore = "$local\signing\duoshelf.p12"
        $protected = ConvertTo-SecureString (Get-Content "$local\signing\password.dpapi" -Raw).Trim()
        $env:DUOSHELF_STORE_PASS = [Net.NetworkCredential]::new('', $protected).Password
    }
    if (!$keystore -or !$env:DUOSHELF_STORE_PASS) {
        throw 'Missing release keystore or passphrase. See README for signing.'
    }
    $bin = Join-Path $env:ANDROID_HOME 'build-tools\36.0.0'
    $unsigned = 'app\build\outputs\apk\release\app-release-unsigned.apk'
    $badging = & "$bin\aapt2.exe" dump badging $unsigned
    $identity = "package: name='cn.duoshelf' versionCode='$code' versionName='$version' "
    if ($LASTEXITCODE -or !$badging[0].StartsWith($identity) -or ($badging -match 'application-debuggable')) {
        throw 'Unexpected release package or version. Run :app:assembleRelease first.'
    }
    New-Item -ItemType Directory -Force -Path 'dist' | Out-Null
    $name = "DuoShelf-Android-$version.apk"
    $dest = "dist\$name"
    & "$bin\zipalign.exe" -c -P 16 4 $unsigned
    if ($LASTEXITCODE) {throw 'APK alignment check failed'}
    & "$bin\apksigner.bat" sign --ks $keystore --ks-key-alias $aliasName --ks-pass env:DUOSHELF_STORE_PASS --key-pass env:DUOSHELF_STORE_PASS --v4-signing-enabled false --out $dest $unsigned
    if ($LASTEXITCODE) {throw 'Signing failed'}
    & "$bin\apksigner.bat" verify --verbose --print-certs $dest
    if ($LASTEXITCODE) {throw 'Signature verification failed'}
    $hash = (Get-FileHash -LiteralPath $dest -Algorithm SHA256).Hash.ToLowerInvariant()
    "$hash  $name" | Set-Content -Encoding ascii -LiteralPath "$dest.sha256"
    $manifest = [ordered]@{
        packageName = 'cn.duoshelf'
        version = $version
        versionCode = $code
        size = (Get-Item -LiteralPath $dest).Length
        sha256 = $hash
        notes = $notes
    } | ConvertTo-Json
    [IO.File]::WriteAllText((Join-Path $PWD 'dist\cn.duoshelf.json'), $manifest, [Text.UTF8Encoding]::new($false))
    # Older clients fall back to duoshelf.json when the old asset name isn't present.
    # The last compatible APK stays on its existing v1.1.15 release.
    Copy-Item -LiteralPath 'release\duoshelf.json' -Destination 'dist\duoshelf.json'
    Write-Output "$hash  $dest"
} finally { $env:DUOSHELF_STORE_PASS = $inherited }
