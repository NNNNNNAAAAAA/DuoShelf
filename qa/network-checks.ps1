param([switch]$Install,[switch]$UseAdbReverse)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\target.ps1"
Set-Location -LiteralPath $root
if ($Install) {
    Invoke-CheckedAdb install -r -t app\build\outputs\apk\qa\app-qa.apk
    Invoke-CheckedAdb install -r -t app\build\outputs\apk\androidTest\qa\app-qa-androidTest.apk
}
$token = [Guid]::NewGuid().ToString('N')
$info = [System.Diagnostics.ProcessStartInfo]::new()
$info.FileName = (Resolve-Path .local\protocol-test\Scripts\python.exe).Path
$direct = (!$UseAdbReverse -and $serial -match '^emulator-[0-9]+$' -and
    (Invoke-CheckedAdb shell getprop ro.kernel.qemu | Out-String).Trim() -eq '1')
$extra = @()
if ($direct) { $extra = @('-e','emulatorLoopback','true') }
$sockets = @(1..4 | ForEach-Object {
    $sock = [System.Net.Sockets.TcpListener]::new([System.Net.IPAddress]::Loopback,0)
    $sock.Start()
    $sock
})
$passive = @($sockets | ForEach-Object { $_.LocalEndpoint.Port })
$info.Arguments = "qa\protocols.py"
if ($direct) { $info.Arguments += " --emulator" } else { $info.Arguments += " " + ($passive -join ' ') }
$info.UseShellExecute = $false
$info.CreateNoWindow = $true
$info.WindowStyle = [System.Diagnostics.ProcessWindowStyle]::Hidden
$info.RedirectStandardInput = $true
$info.RedirectStandardOutput = $true
$process = [System.Diagnostics.Process]::Start($info)
$forward = @()
try {
    $process.StandardInput.WriteLine($token)
    $process.StandardInput.Flush()
    $fields = $process.StandardOutput.ReadLine().Split(' ')
    if ($fields.Count -ne 7 -or $fields[5] -notmatch '^[0-9a-f]{64}$' -or $fields[6] -notmatch '^[A-Za-z0-9+/=]+$') {
        throw 'Failed to launch the isolated loopback servers'
    }
    $ports = @(0..4 | ForEach-Object { [int]$fields[$_] })
    foreach ($port in ($ports + $passive)) {
        if ($direct) { break }
        Invoke-CheckedAdb reverse --no-rebind "tcp:$port" "tcp:$port"
        $forward += $port
    }
    $sockets | ForEach-Object { $_.Stop() }
    $portList = $ports -join ','
    $log = & $adb -s $serial shell am instrument -w -e mode protocols -e ports $portList -e token $token -e digest $fields[5] -e cert $fields[6] @extra cn.duoshelf.qa.test/cn.duoshelf.DeviceChecks
    $log | ForEach-Object {$_.Replace($token,'[temporary test token]')}
    if ($LASTEXITCODE -or (($log -join ' ') -notmatch 'DUOSHELF_QA_PASS')) {throw 'Protocol test failed'}
} finally {
    $sockets | ForEach-Object { $_.Stop() }
    foreach ($port in $forward) { & $adb -s $serial reverse --remove "tcp:$port" }
    $process.StandardInput.Close()
    if (!$process.WaitForExit(7000)) { $process.Kill() }
    $process.Dispose()
}
