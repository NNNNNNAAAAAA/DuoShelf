# Standalone test sender. No Gradle, ADB, network or project source edits.
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
$here = $PSScriptRoot
[xml]$manifest = Get-Content -LiteralPath (Join-Path $here 'AndroidManifest.xml') -Raw -Encoding UTF8
$authority = $manifest.manifest.application.provider.authorities
foreach ($receiver in $manifest.manifest.queries.package) {
    if ($authority -eq $receiver.name -or $authority -like "$($receiver.name).*") {
        throw "The sender authority would be rejected as a self-reference by $($receiver.name)"
    }
}
$root = (Resolve-Path -LiteralPath (Join-Path $here '..\..')).Path
$local = Join-Path $root '.local'
if (Test-Path -LiteralPath "$local\tools.ps1") { . "$local\tools.ps1" }
$jdk = Join-Path $env:JAVA_HOME 'bin'
$sdk = if (Test-Path -LiteralPath "$local\sdk\platforms\android-36\android.jar") { "$local\sdk" } else { $env:ANDROID_HOME }
$bt = Join-Path $sdk 'build-tools\36.0.0'
$android = Join-Path $sdk 'platforms\android-36\android.jar'
$out = Join-Path $local 'incoming-qa\build'
$classes = Join-Path $out 'classes-cn.duoshelf'
$dex = Join-Path $out 'dex'
$apk = Join-Path $local 'incoming-qa\IncomingFixture.apk'
foreach ($dir in @($out,$classes,$dex)) {
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
}
function Invoke-FixtureBuildTool([string]$Tool, [string[]]$Arguments) {
    & $Tool @Arguments
    if ($LASTEXITCODE -ne 0) { throw "Fixture tool failed ($LASTEXITCODE) $Tool" }
}
$src = @(Get-ChildItem (Join-Path $here 'src') -File -Filter '*.java' | ForEach-Object { $_.FullName })
Invoke-FixtureBuildTool "$jdk\javac.exe" (@('-J-Duser.language=en','-Xlint:-options','--release','8','-encoding','UTF-8','-classpath',$android,'-d',$classes) + $src)
Invoke-FixtureBuildTool "$jdk\jar.exe" @('--create','--file',"$out\fixture.jar",'-C',$classes,'.')
Invoke-FixtureBuildTool "$bt\d8.bat" @('--lib',$android,'--min-api','26','--output',$dex,"$out\fixture.jar")
Invoke-FixtureBuildTool "$bt\aapt2.exe" @('link','-I',$android,'--manifest',"$here\AndroidManifest.xml",'-o',"$out\base.apk")
Invoke-FixtureBuildTool "$jdk\jar.exe" @('--update','--file',"$out\base.apk",'-C',$dex,'classes.dex')
Invoke-FixtureBuildTool "$bt\zipalign.exe" @('-f','-p','4',"$out\base.apk","$out\aligned.apk")

# Unique local test identity. Never access project signing materials or the default Android debug key.
$store = Join-Path $out 'fixture.p12'
$pass = Join-Path $out 'fixture.pass'
if (!(Test-Path -LiteralPath $store)) {
    [IO.File]::WriteAllText($pass, [Guid]::NewGuid().ToString('N'), [Text.Encoding]::ASCII)
    Invoke-FixtureBuildTool "$jdk\keytool.exe" @('-J-Duser.language=en','-genkeypair','-alias','fixture','-storetype','PKCS12',
        '-keystore',$store,'-storepass:file',$pass,'-keyalg','RSA','-keysize','2048','-validity','3650',
        '-dname','CN=Offline incoming test fixture','-noprompt')
}
Invoke-FixtureBuildTool "$bt\apksigner.bat" @('sign','--ks',$store,'--ks-pass',"file:$pass",'--ks-key-alias','fixture',
    '--out',$apk,"$out\aligned.apk")
Invoke-FixtureBuildTool "$bt\apksigner.bat" @('verify','--verbose','--print-certs',$apk)
Invoke-FixtureBuildTool "$bt\zipalign.exe" @('-c','4',$apk)
Get-FileHash -LiteralPath $apk -Algorithm SHA256
