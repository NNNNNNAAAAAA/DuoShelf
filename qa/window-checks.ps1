param([ValidateRange(1,50)][int]$Cycles = 16)
$ErrorActionPreference = 'Stop'
. "$PSScriptRoot\target.ps1"
if ($serial -notmatch '^emulator-[0-9]+$' -or
    (Invoke-CheckedAdb shell getprop ro.kernel.qemu | Out-String).Trim() -ne '1' -or
    [int](Invoke-CheckedAdb shell getprop ro.build.version.sdk | Out-String).Trim() -lt 37) {
    throw 'Only run this test in an isolated Android 37+ AVD.'
}

function Get-DuoShelfWindowState {
    $record = (Invoke-CheckedAdb shell dumpsys activity activities cn.duoshelf | Out-String)
    $task = [regex]::Match($record,'\* Task\{[^#]*#(\d+) type=standard A=\d+:cn\.duoshelf .+?mode=(\w+)')
    if (!$task.Success -or $record -notmatch 'topResumedActivity=.+cn\.duoshelf/\.MainActivity') {
        throw 'Start the installed release of DuoShelf and leave its main window in the foreground.'
    }
    [pscustomobject]@{
        Task = $task.Groups[1].Value
        Mode = $task.Groups[2].Value
        App = (Invoke-CheckedAdb shell pidof cn.duoshelf | Out-String).Trim()
        System = (Invoke-CheckedAdb shell pidof system_server | Out-String).Trim()
    }
}
function Get-DuoShelfWindowStats([string]$AppId) {
    $stats = Invoke-CheckedAdb shell dumpsys meminfo cn.duoshelf | Out-String
    $events = @(Invoke-CheckedAdb logcat -d -b events --pid=$AppId -s wm_on_create_called wm_on_destroy_called |
        Where-Object { $_ -match 'cn\.duoshelf\.MainActivity' })
    [pscustomobject]@{
        PssKiB = [regex]::Match($stats,'TOTAL PSS:\s*(\d+)').Groups[1].Value
        Activities = [regex]::Match($stats,'Activities:\s*(\d+)').Groups[1].Value
        Created = @($events | Where-Object { $_ -match 'wm_on_create_called' }).Count
        Destroyed = @($events | Where-Object { $_ -match 'wm_on_destroy_called' }).Count
    }
}

$initial = Get-DuoShelfWindowState
if ($initial.Mode -ne 'fullscreen' -or !$initial.App -or !$initial.System -or
    (Invoke-CheckedAdb shell wm get-display-windowing-mode | Out-String) -notmatch 'mode=fullscreen') {
    throw 'Start from a fullscreen task on a fullscreen display.'
}
$before = Get-DuoShelfWindowStats $initial.App
$before | Format-List
try {
    for ($i=1; $i -le $Cycles; $i++) {
        Invoke-CheckedAdb shell wm set-display-windowing-mode 5
        Start-Sleep -Milliseconds 900
        $small = Get-DuoShelfWindowState
        if ($small.Mode -ne 'freeform' -or $small.Task -ne $initial.Task) {throw 'Expected freeform task'}
        Invoke-CheckedAdb shell am task resize $initial.Task 36 260 734 1450
        Start-Sleep -Milliseconds 600
        Invoke-CheckedAdb shell wm set-display-windowing-mode 1
        Start-Sleep -Milliseconds 900
        $large = Get-DuoShelfWindowState
        if ($large.Mode -ne 'fullscreen' -or $large.Task -ne $initial.Task -or
            $large.App -ne $initial.App -or $large.System -ne $initial.System) {
            throw "Unexpected process, task or mode in cycle $i"
        }
    }
} finally {
    Invoke-CheckedAdb shell wm set-display-windowing-mode 1
}
$after = Get-DuoShelfWindowStats $initial.App
$after | Format-List
"Cycles=$Cycles creates=" + ($after.Created-$before.Created) + " destroys=" + ($after.Destroyed-$before.Destroyed)
