# 只在独立验收包已启动 KDE、已开启双屏扩展时运行。另行启动 dual-motion.py，
# 持续时间要覆盖整个循环。每轮只等本次创建的 scrcpy 到时退出，保留其他投屏。
param(
    [Parameter(Mandatory)][ValidatePattern('^[A-Za-z0-9._:-]+$')][string]$Serial,
    [Parameter(Mandatory)][string]$Scrcpy,
    [Parameter(Mandatory)][string]$OutputDir,
    [ValidateRange(1, 1000)][int]$Rounds = 16
)
$ErrorActionPreference = 'Stop'
$modes = '1280x720/160','1920x1080/240','2560x1440/320','1600x1000/200'
$measure = Join-Path $PSScriptRoot 'Measure-DualDesktop.ps1'
$Scrcpy = (Get-Item -LiteralPath $Scrcpy).FullName
$dir = (New-Item -ItemType Directory -Path $OutputDir).FullName

function Read-PanelShell([string]$Command) {
    $lines = & adb -s $Serial shell -T $Command
    if ($LASTEXITCODE) { throw "ADB read failed ($LASTEXITCODE)" }
    $lines
}

function Assert-DesktopIdlePanel {
    $focus = Read-PanelShell 'dumpsys window | grep mCurrentFocus'
    # ActivityRecordInputSink 在移除虚拟屏后仍可能被系统保留。它没有图形缓冲。
    # 检查实际活动、SurfaceView 和挂在它上的直出层，不能只搜 Activity 名称。
    $layers = Read-PanelShell 'dumpsys SurfaceFlinger --list'
    if (!($focus -match 'mCurrentFocus=Window\{.* dev\.asl\.ng\.acceptance/dev\.asl\.ng\.KdeDesktopActivity\}') -or
        ($focus -match 'DesktopPanel') -or
        ($layers -match 'SurfaceView\[dev\.asl\.ng\.acceptance/dev\.asl\.ng\.DesktopPanel\]') -or
        ($layers -match '\{asl_wayland_window#') -or
        ((Read-PanelShell 'dumpsys activity activities') -match 'Hist .* dev\.asl\.ng\.acceptance/dev\.asl\.ng\.DesktopPanel ')) {
        throw 'Expected independent KDE in foreground without a secondary surface'
    }
}

function Read-PanelEvent {
    Read-PanelShell "logcat -d --pid=$($initial.pid.host) -v time NGOutput:I '*:S' | grep 'WL-1 ' | tail -1"
}

function Read-PanelSample([string]$File, [int]$Seconds) {
    $data = & $measure -Serial $Serial -Seconds $Seconds -SmallBuffers -Json
    Set-Content -LiteralPath (Join-Path $dir "$File.json") -Value $data -Encoding UTF8
    $sample = $data | ConvertFrom-Json
    if (!$sample.pid.kwin_wayland -or ($initial -and
        ($sample.pid.host -ne $initial.pid.host -or $sample.pid.kwin_wayland -ne $initial.pid.kwin_wayland))) {
        throw "Desktop process changed at $File"
    }
    $sample
}

Assert-DesktopIdlePanel
$initial = $null
$initial = Read-PanelSample 'baseline' 0
$lastDirect = [long]$initial.lastPanelLog.direct
for ($i = 1; $i -le $Rounds; $i++) {
    $id = '{0:d3}' -f $i
    $mode = $modes[($i - 1) % $modes.Count]
    if ($i -gt 1) {
        $null = Read-PanelSample "$id-before" 0
        Assert-DesktopIdlePanel
    }
    $previous = Read-PanelEvent
    $arguments = "--serial=$Serial","--new-display=$mode",'--no-vd-destroy-content',
        '--no-vd-system-decorations','--no-audio','--max-fps=60','--window-title=ASL2-QA-Display','--time-limit=20'
    $process = Start-Process -FilePath $Scrcpy -ArgumentList $arguments -WindowStyle Hidden -PassThru `
        -RedirectStandardError (Join-Path $dir "$id.err") -RedirectStandardOutput (Join-Path $dir "$id.log")
    try {
        Start-Sleep -Seconds 3
        $enabled = Read-PanelEvent
        $enabled | Set-Content -LiteralPath (Join-Path $dir "$id.events") -Encoding UTF8
        if ($process.HasExited -or !$enabled -or $enabled -eq $previous -or $enabled -notmatch 'WL-1 enable .*code=0\]') {
            throw "No successful WL-1 enable for $id $mode"
        }
        $during = Read-PanelSample "$id-on" 12
    } finally {
        if (!$process.WaitForExit(25000)) { throw "scrcpy did not exit on its own for $id" }
        $process.Dispose()
    }
    Start-Sleep -Milliseconds 2500
    $disabled = Read-PanelEvent
    $disabled | Add-Content -LiteralPath (Join-Path $dir "$id.events") -Encoding UTF8
    $after = Read-PanelSample "$id-off" 0
    $events = Read-PanelShell "logcat -d --pid=$($initial.pid.host) -v time DroidDeckWayland:I '*:S' | grep -E 'NG panel |asl_wayland_window: SurfaceControl retired|asl_wayland_window geometry:' | tail -40"
    $events | Set-Content -LiteralPath (Join-Path $dir "$id.layers") -Encoding UTF8
    Assert-DesktopIdlePanel
    $panel = $during.frames.DesktopPanel
    $counters = $after.lastPanelLog
    if (!$disabled -or $disabled -notmatch 'WL-1 disable .*code=0\]' -or !$panel.intervalHz -or
        !$during.frames.KdeDesktopActivity.intervalHz -or !$counters -or
        $counters.output -ne $mode.Split('/')[0] -or $counters.direct -le $lastDirect -or
        !($events -match 'asl_wayland_window: SurfaceControl retired')) { throw "Missing output, frame or direct path evidence for $id $mode" }
    $lastDirect = $counters.direct
    $small = $after.memory.smallBuffers | Where-Object bytes -eq 28672
    $count = if ($small) { $small.count } else { 0 }
    Write-Output "$id $mode main=$($during.frames.KdeDesktopActivity.sfHz) panel=$($panel.sfHz) interval=$($panel.intervalHz) p95=$($panel.p95Ms)ms long=$($panel.longCount) direct=$lastDirect fallback=$($counters.fallback) dmaMiB=$($during.memory.dmaMiB)/$($after.memory.dmaMiB) 28KiB=$count"
}
