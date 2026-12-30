param([switch]$Install,[ValidateSet(2,3)][int]$Dialect=3,
    [ValidateSet('engine','playback','window','vlc','next','chooser','paste','content','reader','ui','tv','destination','large','recover','release','artifact','languages')][string]$Mode="engine",
    [ValidatePattern('^[a-fA-F0-9]{64}$')][string]$ExpectedSigner,
    [ValidatePattern('^[a-fA-F0-9]{64}$')][string]$GeneratedClipSha256)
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
    $proc.Arguments="-s $serial shell -T run-as cn.duoshelf.qa sh -c 'base64 -d > cache/$Name'"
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
    $actual = (& $adb -s $serial shell run-as cn.duoshelf.qa sha256sum "cache/$Name" | Out-String).Split(' ')[0]
    if ($actual -ne (Get-FileHash -LiteralPath $Source).Hash) { throw 'Test file digest mismatch' }
}

if ($Mode -in 'artifact','release','recover','languages') {
    if ($Mode -eq 'artifact') {
        $manifest = Get-Content 'dist\cn.duoshelf.json' -Raw | ConvertFrom-Json
        if ($manifest.packageName -cne 'cn.duoshelf') { throw 'Wrong update channel' }
        $v = $manifest.version
        if ($v -notmatch '^\d+\.\d+\.\d+$') { throw 'Unexpected release name' }
        Send-DuoShelfTestFile 'dist\cn.duoshelf.json' 'duoshelf-candidate.json'
        Send-DuoShelfTestFile "dist\DuoShelf-Android-$v.apk" 'duoshelf-candidate.apk'
    }
    $extra = @()
    if ($ExpectedSigner) { $extra = @('-e','expectedSigner',$ExpectedSigner) }
    $log = & $adb -s $serial shell am instrument -w -e mode $Mode @extra cn.duoshelf.qa.test/cn.duoshelf.DeviceChecks
    $log
    if ($LASTEXITCODE -or (($log -join ' ') -notmatch 'DUOSHELF_QA_PASS')) {throw 'Device test failed'}
    return
}
$playerCheck = $Mode -in 'vlc','next','chooser'
if ($playerCheck) {
    if ($serial -notmatch '^emulator-[0-9]+$' -or
        (Invoke-CheckedAdb shell getprop ro.kernel.qemu | Out-String).Trim() -ne '1') {throw 'Players are AVD-only'}
    $path = Join-Path $root '.local\fixture\generated-bars.mp4'
    if (!$GeneratedClipSha256) {
        & ffmpeg -hide_banner -loglevel error -nostdin -f lavfi -i 'testsrc2=size=640x360:rate=24' -f lavfi -i 'anullsrc=r=44100:cl=stereo' -t 122 -map_metadata -1 -c:v libx264 -preset veryfast -profile:v main -threads 2 -pix_fmt yuv420p -g 48 -b:v 2400k -maxrate 2900k -bufsize 4800k -c:a aac -b:a 64k -movflags +faststart -y $path
        if ($LASTEXITCODE) {throw 'Synthetic movie generation failed'}
    }
    $digest = (Get-FileHash -LiteralPath $path).Hash
    if ($GeneratedClipSha256 -and $digest -ine $GeneratedClipSha256) {throw 'Generated clip digest changed'}
    "Generated clip SHA256=$digest"
    $clip = [IO.File]::ReadAllBytes($path)
    if ($clip.Length -le 0 -or $clip.Length -gt 64MB) {throw 'Unexpected generated clip size'}
}
$port = Get-Random -Minimum 30000 -Maximum 48000
$token = [Guid]::NewGuid().ToString('N')
$info = [System.Diagnostics.ProcessStartInfo]::new()
$info.FileName = (Resolve-Path .local\fixture\Fixture.exe).Path
$info.Arguments = if ($playerCheck) { "$port $Dialect clip" } else { "$port $Dialect scratch" }
$info.UseShellExecute = $false
$info.CreateNoWindow = $true
$info.WindowStyle = [System.Diagnostics.ProcessWindowStyle]::Hidden
$info.RedirectStandardInput = $true
$info.RedirectStandardOutput = $true
$process = [System.Diagnostics.Process]::Start($info)
$forward = $false
try {
    $process.StandardInput.WriteLine($token)
    if ($playerCheck) {
        $process.StandardInput.WriteLine($clip.Length)
        for ($i=0; $i -lt $clip.Length; $i+=48KB) {
            $process.StandardInput.WriteLine([Convert]::ToBase64String($clip,$i,[Math]::Min(48KB,$clip.Length-$i)))
        }
    }
    $process.StandardInput.Flush()
    if ($process.StandardOutput.ReadLine() -ne 'READY') {throw 'Failed to start loopback fixture'}
    $devicePort = $port
    $extra = @()
    if (($playerCheck -or $Mode -in 'ui','tv','paste','content','reader','playback','window','large','destination') -and $serial -match '^emulator-[0-9]+$' -and
        (Invoke-CheckedAdb shell getprop ro.kernel.qemu | Out-String).Trim() -eq '1') {
        # The Android emulator exposes the host's loopback at 10.0.2.2.
        $extra = @('-e','emulatorLoopback','true')
    } else {
        Invoke-CheckedAdb reverse --no-rebind "tcp:$devicePort" "tcp:$port"
        $forward = $true
    }
    $log = & $adb -s $serial shell am instrument -w -e port $devicePort -e token $token -e mode $Mode @extra cn.duoshelf.qa.test/cn.duoshelf.DeviceChecks
    $log | ForEach-Object {$_.Replace($token,'[temporary test token]')}
    if ($LASTEXITCODE -or (($log -join ' ') -notmatch 'DUOSHELF_QA_PASS')) {throw 'Device test failed'}
} finally {
    if ($forward) { & $adb -s $serial reverse --remove "tcp:$devicePort" }
    $process.StandardInput.Close()
    if (!$process.WaitForExit(5000)) { $process.Kill() }
    if ($playerCheck) { $process.StandardOutput.ReadToEnd() }
    $process.Dispose()
}
