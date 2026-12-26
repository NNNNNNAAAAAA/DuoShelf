param([switch]$Install,[ValidateSet(2,3)][int]$Dialect=3,
    [ValidateSet('engine','paste','ui','tv','destination','large','recover','release','artifact')][string]$Mode="engine",
    [ValidatePattern('^[a-fA-F0-9]{64}$')][string]$ExpectedSigner)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\target.ps1"
Set-Location -LiteralPath $root
if ($Install) {
    Invoke-CheckedAdb install -r -t app\build\outputs\apk\qa\app-qa.apk
    Invoke-CheckedAdb install -r -t app\build\outputs\apk\androidTest\qa\app-qa-androidTest.apk
}
function Send-DuoShelfTestFile([string]$Source,[ValidateSet('duoshelf-candidate.json','duoshelf-candidate.apk')][string]$Name) {
    # Some Windows ADB versions normalize CRLF on shell stdin even with -T.
    # Stream ASCII Base64 and decode in QA private storage, then check every byte.
    $proc=[Diagnostics.ProcessStartInfo]::new()
    $proc.FileName=$adb
    $proc.Arguments="-s $serial shell -T run-as cn.k90.smb.qa sh -c 'base64 -d > cache/$Name'"
    $proc.UseShellExecute=$false
    $proc.RedirectStandardInput=$true
    $proc.CreateNoWindow=$true
    $proc.WindowStyle=[Diagnostics.ProcessWindowStyle]::Hidden
    $stream=[IO.File]::OpenRead((Resolve-Path -LiteralPath $Source))
    try {
        $io=[Diagnostics.Process]::Start($proc)
        try {
            $encoder = [Security.Cryptography.ToBase64Transform]::new()
            $encoded = [Security.Cryptography.CryptoStream]::new($io.StandardInput.BaseStream, $encoder,
                [Security.Cryptography.CryptoStreamMode]::Write, $true)
            try {
                $stream.CopyTo($encoded)
                $encoded.FlushFinalBlock()
            } finally {
                $encoded.Dispose()
                $encoder.Dispose()
            }
            $io.StandardInput.Close()
            if (!$io.WaitForExit(30000)) { $io.Kill(); throw 'Transfer timed out' }
            if ($io.ExitCode) { throw 'Test file transfer failed' }
        } finally { $io.Dispose() }
    } finally { $stream.Dispose() }
    $actual = (& $adb -s $serial shell run-as cn.k90.smb.qa sha256sum "cache/$Name" | Out-String).Split(' ')[0]
    if ($actual -ne (Get-FileHash -LiteralPath $Source).Hash) { throw 'Test file digest mismatch' }
}

if ($Mode -in 'artifact','release','recover') {
    if ($Mode -eq 'artifact') {
        $manifest = Get-Content 'dist\duoshelf.json' -Raw | ConvertFrom-Json
        $v = $manifest.version
        if ($v -notmatch '^\d+\.\d+\.\d+$') { throw 'Unexpected release name' }
        Send-DuoShelfTestFile 'dist\duoshelf.json' 'duoshelf-candidate.json'
        Send-DuoShelfTestFile "dist\DuoShelf-$v.apk" 'duoshelf-candidate.apk'
    }
    $extra = @()
    if ($ExpectedSigner) { $extra = @('-e','expectedSigner',$ExpectedSigner) }
    $log = & $adb -s $serial shell am instrument -w -e mode $Mode @extra cn.k90.smb.qa.test/cn.k90.smb.DeviceChecks
    $log
    if ($LASTEXITCODE -or (($log -join ' ') -notmatch 'DUOSHELF_QA_PASS')) {throw 'Device test failed'}
    return
}
$port = Get-Random -Minimum 30000 -Maximum 48000
$token = [Guid]::NewGuid().ToString('N')
$info = [System.Diagnostics.ProcessStartInfo]::new()
$info.FileName = (Resolve-Path .local\fixture\Fixture.exe).Path
$info.Arguments = "$port $Dialect scratch"
$info.UseShellExecute = $false
$info.CreateNoWindow = $true
$info.WindowStyle = [System.Diagnostics.ProcessWindowStyle]::Hidden
$info.RedirectStandardInput = $true
$info.RedirectStandardOutput = $true
$process = [System.Diagnostics.Process]::Start($info)
$forward = $false
try {
    $process.StandardInput.WriteLine($token)
    $process.StandardInput.Flush()
    if ($process.StandardOutput.ReadLine() -ne 'READY') {throw 'Failed to start loopback fixture'}
    $devicePort = $port
    $extra = @()
    if ($Mode -in 'ui','tv','paste','large','destination' -and $serial -match '^emulator-[0-9]+$' -and
        (Invoke-CheckedAdb shell getprop ro.kernel.qemu | Out-String).Trim() -eq '1') {
        # The Android emulator exposes the host's loopback at 10.0.2.2.
        $extra = @('-e','emulatorLoopback','true')
    } else {
        Invoke-CheckedAdb reverse --no-rebind "tcp:$devicePort" "tcp:$port"
        $forward = $true
    }
    $log = & $adb -s $serial shell am instrument -w -e port $devicePort -e token $token -e mode $Mode @extra cn.k90.smb.qa.test/cn.k90.smb.DeviceChecks
    $log | ForEach-Object {$_.Replace($token,'[temporary test token]')}
    if ($LASTEXITCODE -or (($log -join ' ') -notmatch 'DUOSHELF_QA_PASS')) {throw 'Device test failed'}
} finally {
    if ($forward) { & $adb -s $serial reverse --remove "tcp:$devicePort" }
    $process.StandardInput.Close()
    if (!$process.WaitForExit(5000)) { $process.Kill() }
    $process.Dispose()
}
