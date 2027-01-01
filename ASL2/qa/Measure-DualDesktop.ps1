# 只读独立验收包。静态快照用 -Seconds 0，帧率采样时需单独保持画面变化。
# SF 第二列为呈现时间戳，第三列只反映画面准备。虚拟屏无物理扫描证据。
# -SmallBuffers 保存 64 KiB 以内的 inode。-BaselinePath 接受前一次保存的完整 JSON，
# 对比前后仍可见和新出现的缓冲，不推断 inode 重用或两次采样之间的临时分配。
param(
    [ValidateRange(0, 3600)][int]$Seconds = 5,
    [string]$Serial,
    [switch]$Json,
    [switch]$SmallBuffers,
    [string]$BaselinePath,
    [Alias('Role')][ValidateSet('DesktopPanel', 'KdeDesktopActivity', 'Both')][string]$RequestedRole = 'Both',
    [ValidateRange(1, 1000)][double]$LongMs = 25
)
$ErrorActionPreference = 'Stop'
$target = if ($Serial) { @('-s', $Serial) } else { @() }
function Read-DesktopShell([string]$command) {
    $lines = & adb @target shell -T $command
    if ($LASTEXITCODE) { throw "ADB read failed ($LASTEXITCODE)" }
    return $lines
}
function Get-DesktopProcesses {
    $rows = Read-DesktopShell 'ps -A -o USER,PID,NAME,COMM'
    $processes = @{}
    foreach ($row in $rows) {
        if ($row -match '^(\S+)\s+(\d+)\s+dev\.asl\.ng\.acceptance:kde_desktop\s') {
            $account = $Matches[1]
            $processes['host'] = [int]$Matches[2]
        }
    }
    if (!$processes.host) { throw 'Independent KDE host not running' }
    foreach ($row in $rows) {
        if ($row -match "^$account\s+(\d+)\s+\S+\s+\[?(kwin_wayland|plasmashell)\]?\s*$") {
            $processes[$Matches[2]] = [int]$Matches[1]
        }
    }
    return $processes
}
function Get-DesktopLayers {
    $rows = Read-DesktopShell 'dumpsys SurfaceFlinger --list'
    $parents = @{}
    $layers = @{}
    foreach ($row in $rows) {
        if ($row -match 'SurfaceView\[dev\.asl\.ng\.acceptance/dev\.asl\.ng\.(KdeDesktopActivity|DesktopPanel)\]\(BLAST\)#(\d+)') {
            $parents[$Matches[2]] = $Matches[1]
        }
    }
    foreach ($row in $rows) {
        if ($row -match '\{((?:droiddeck_wayland_game|asl_wayland_window)#\d+) parentId=(\d+)' -and $parents[$Matches[2]]) {
            $role = $parents[$Matches[2]]
            if ($RequestedRole -ne 'Both' -and $role -ne $RequestedRole) { continue }
            if ($layers[$role]) { throw "Ambiguous SF layers for $role" }
            $layers[$role] = $Matches[1]
        }
    }
    return $layers
}
function Get-InnerPower {
    $lines = Read-DesktopShell "dumpsys SurfaceFlinger | grep -E 'connectionType=|powerMode='"
    if (($lines -join ' ') -match 'connectionType=Internal\s+powerMode=(\w+)') { return $Matches[1] }
    return 'Unknown'
}
function Get-SmallBuffers($buffers, $holders, $baseline) {
    $groups = @{}
    $old = @{}
    foreach ($group in $baseline.memory.smallBuffers) {
        $size = [long]$group.bytes
        $old[$size] = @($group.inodes)
        $groups[$size] = @()
    }
    foreach ($inode in $buffers.Keys) {
        $size = $buffers[$inode]
        if ($size -le 64KB) { $groups[$size] = @($groups[$size]) + $inode }
    }
    foreach ($size in ($groups.Keys | Sort-Object)) {
        $inodes = @($groups[$size] | Where-Object { $_ } | Sort-Object)
        $held = [ordered]@{}
        foreach ($inode in $inodes) {
            foreach ($process in $holders[$inode].Keys) { $held[$process]++ }
        }
        $entry = [ordered]@{ bytes=$size; count=$inodes.Count; held=$held; inodes=$inodes }
        if ($baseline) {
            $entry.added = @($inodes | Where-Object { $_ -notin $old[$size] })
            $entry.retained = $inodes.Count - $entry.added.Count
            $entry.gone = @($old[$size] | Where-Object { $_ -and $_ -notin $inodes })
        }
        $entry
    }
}
function Get-DesktopMemory($processes, $baseline) {
    # 软件进程间共享的 DMA-BUF 只计一次。fdinfo 看不到完整 GPU 私有分配，不能叠加到 PSS。
    $script = @'
for p in "$@"; do
  cat "/proc/$p"/fdinfo/* 2>/dev/null | awk '
    /^pos:/{i=s=0} /^ino:/{i=$2} /^size:/{s=$2}
    /^exp_name:/{if(i&&s) print i,s;i=s=0} /^flags:/{n++}
    END{if(n)print "DONE"}'
done
'@
    $roles = @($processes.Keys)
    $ids = @($roles | ForEach-Object { $processes[$_] })
    $rows = $script.Replace("`r","") | & adb @target shell -T run-as dev.asl.ng.acceptance sh -s -- @ids
    if ($LASTEXITCODE) { throw 'Independent package fdinfo unavailable' }
    $buffers = @{}
    $holders = @{}
    $complete = 0
    foreach ($row in $rows) {
        if ($row -match '^(\d+) (\d+)$') {
            $inode = $Matches[1]
            $buffers[$inode] = [long]$Matches[2]
            if ($SmallBuffers -and $buffers[$inode] -le 64KB) {
                if (!$holders[$inode]) { $holders[$inode] = @{} }
                $holders[$inode][$roles[$complete]] = $true
            }
        }
        if ($row -eq 'DONE') { $complete++ }
    }
    $pss = [ordered]@{}
    foreach ($role in $processes.Keys) {
        $mem = Read-DesktopShell "dumpsys meminfo $($processes[$role])"
        $pss[$role] = if (($mem -join ' ') -match 'TOTAL PSS:\s*([\d,]+)') {
            [Math]::Round([long]($Matches[1].Replace(',', '')) / 1024, 1)
        }
    }
    $memory = [ordered]@{
        pssMiB = $pss
        dmaCount = if ($complete -eq $ids.Count) { $buffers.Count }
        dmaMiB = if ($complete -eq $ids.Count) { [Math]::Round(($buffers.Values | Measure-Object -Sum).Sum / 1MB, 1) }
    }
    if ($SmallBuffers) {
        if ($complete -ne $ids.Count) { throw 'Incomplete fdinfo snapshot' }
        $memory.smallBuffers = @(Get-SmallBuffers $buffers $holders $baseline)
    }
    $memory
}
function Get-FrameIntervals($timestamps, $readyByPresent) {
    # 环形记录跨轮询会重叠。采集完再排序，避免统计开销延长单轮 adb 间隔。
    # intervalHz 覆盖首尾呈现之间的区间，sfHz 则保留采样窗口内的空闲时段。
    $times = [long[]]@($timestamps)
    [array]::Sort($times)
    $count = $times.Length - 1
    $intervals = [long[]]::new($count)
    $slow = 0
    $paired = 0
    $readySlow = 0
    for ($i = 0; $i -lt $count; $i++) {
        $intervals[$i] = $times[$i+1] - $times[$i]
        if ($intervals[$i] -gt ($LongMs * 1e6)) {
            $slow++
            # 同一行配对，不能将去重后的第二列与第三列按数组下标对齐。
            # 分辨长间隔发生在缓冲就绪之前，还是就绪之后的显示排队阶段。
            $a = $readyByPresent[$times[$i]]
            $b = $readyByPresent[$times[$i+1]]
            if ($a -and $b -and $b -gt $a) {
                $paired++
                if ($b - $a -gt ($LongMs * 1e6)) { $readySlow++ }
            }
        }
    }
    [array]::Sort($intervals)
    [ordered]@{
        intervalHz = [math]::Round($count * 1e9 / ($times[-1] - $times[0]), 2)
        p95Ms = [math]::Round($intervals[[math]::Ceiling($count * .95) - 1] / 1e6, 3)
        maxMs = [math]::Round($intervals[-1] / 1e6, 3)
        longMs = $LongMs
        longCount = $slow
        longPaired = $paired
        longAlsoReady = $readySlow
    }
}
function Get-PanelCounters([int]$processId) {
    # 拔出后的末条计数仍在日志里。对比插拔前后时必须同时核对日志时间和图层。
    $lines = Read-DesktopShell "logcat -d --pid=$processId -v time DroidDeckWayland:I '*:S' | grep 'NG panel .*direct=' | tail -1"
    if ($lines -match '^(\d+-\d+ [\d:.]+) .*NG panel (\d+x\d+) direct=(\d+) fallback=(\d+)') {
        return [ordered]@{ time=$Matches[1]; output=$Matches[2]; direct=[long]$Matches[3]; fallback=[long]$Matches[4] }
    }
}

$procs = Get-DesktopProcesses
$baseline = $null
if ($BaselinePath) {
    $SmallBuffers = $true
    $baseline = Get-Content -Raw -LiteralPath $BaselinePath -Encoding UTF8 | ConvertFrom-Json
    if ($null -eq $baseline.memory.smallBuffers -or $baseline.pid.host -ne $procs.host) {
        throw 'Expected a -SmallBuffers baseline from the same desktop host'
    }
}
$result = [ordered]@{ pid=$procs; memory=Get-DesktopMemory $procs $baseline; lastPanelLog=Get-PanelCounters $procs.host }
if ($Seconds) {
    $layers = Get-DesktopLayers
    if (!$layers.Count) { throw 'Independent desktop has no visible direct layer' }
    $power = Get-InnerPower
    $command = @()
    $samples = @{}
    foreach ($layer in $layers.Values) {
        $command += "echo LAYER=$layer; dumpsys SurfaceFlinger --latency $layer"
        $samples[$layer] = @{ readyByPresent = @{} }
        for ($n = 1; $n -le 2; $n++) { $samples[$layer][$n] = [Collections.Generic.HashSet[long]]::new() }
    }
    # 首轮仅建立高水位，避免把上一轮的历史帧算进去。环形记录可能重复和带未完成标志。
    $first = $true
    $high = @{}
    $clock = [Diagnostics.Stopwatch]::StartNew()
    $previous = 0
    $longest = 0
    do {
        if (!$first) { Start-Sleep -Milliseconds 260 }
        $rows = Read-DesktopShell ($command -join '; ')
        if ($first) { $clock.Restart() }
        $now = $clock.Elapsed.TotalSeconds
        $longest = [math]::Max($now - $previous, [double]$longest)
        $previous = $now
        foreach ($row in $rows) {
            if ($row -match '^LAYER=(.+)$') { $layer = $Matches[1]; continue }
            if ($row -notmatch '^\s*\d+\s+(\d+)\s+(\d+)\s*$') { continue }
            for ($n = 1; $n -le 2; $n++) {
                $value = [long]$Matches[$n]
                if (!$value -or $value -eq [long]::MaxValue) { continue }
                $key = "$layer/$n"
                if ($first) { $high[$key] = [math]::Max([long]$high[$key], $value) }
                elseif ($value -gt [long]$high[$key]) {
                    [void]$samples[$layer][$n].Add($value)
                    if ($n -eq 1 -and [long]$Matches[2] -gt 0 -and [long]$Matches[2] -ne [long]::MaxValue) {
                        $samples[$layer].readyByPresent[$value] = [long]$Matches[2]
                    }
                }
            }
        }
        $first = $false
    } while ($now -lt $Seconds)
    $after = Get-DesktopLayers
    if ($after.Count -ne $layers.Count -or (Get-InnerPower) -ne $power) { throw 'Display changed during sample' }
    $result.power = $power
    $result.duration = [math]::Round($now, 2)
    $result.pollMaxMs = [math]::Round($longest * 1000)
    $result.frames = [ordered]@{}
    foreach ($role in $layers.Keys) {
        $layer = $layers[$role]
        if ($after[$role] -ne $layer) { throw 'Layer changed during sample' }
        $presented = $samples[$layer][1].Count
        $ready = $samples[$layer][2].Count
        $valid = $presented -ge 2 -and $longest -lt 0.8 -and ($role -ne 'KdeDesktopActivity' -or $power -eq 'On')
        $result.frames[$role] = [ordered]@{
            layer = $layer
            presented = $presented
            sfHz = if ($valid) { [math]::Round($presented / $now, 1) }
            ready = $ready
            readyHz = if ($ready -ge 2 -and $longest -lt 0.8) { [math]::Round($ready / $now, 1) }
        }
        if ($valid) { $result.frames[$role] += Get-FrameIntervals $samples[$layer][1] $samples[$layer].readyByPresent }
    }
    $result.lastPanelLog = Get-PanelCounters $procs.host
}
$final = Get-DesktopProcesses
foreach ($role in $procs.Keys) { if ($procs[$role] -ne $final[$role]) { throw 'Desktop process changed during sample' } }
if ($Json) { $result | ConvertTo-Json -Depth 5 -Compress } else { $result | ConvertTo-Json -Depth 5 }
