# Run against the isolated acceptance package only. Supply a single adb serial.
param(
    [Parameter(Mandatory)][string]$Serial,
    [Parameter(Mandatory)][string]$Logs,
    [ValidateSet('ubuntu','debian','fedora')][string]$Distro='ubuntu'
)
$ErrorActionPreference = 'Stop'
$package = 'dev.asl.ng.acceptance'
$root = @{ ubuntu='files/ubuntu-root-51'; debian='files/ng-debian'; fedora='files/ng-fedora' }[$Distro]
$cycle = [guid]::NewGuid().ToString('N').Substring(0,10)
New-Item -ItemType Directory -Force -Path $Logs | Out-Null
function Invoke-QADevice([string]$Command) {
    $output = adb -s $Serial shell $Command
    if ($LASTEXITCODE) { throw "QA device command failed: $Command" }
    return $output
}
foreach ($phase in 'host','image') {
    $interrupt = if ($phase -eq 'host') { 'true' } else { 'false' }
    Invoke-QADevice "run-as $package touch cache/allow-container-$Distro-image && am start -S -W -n $package/dev.asl.ng.ContainerTrialActivity --es distro $Distro --es test image --es cycle $cycle --ez interrupt $interrupt"
    $owner = Invoke-QADevice "pidof ${package}:container_qa"
    if ($owner -notmatch '^\d+$') { throw 'Missing QA process' }
    $log = Join-Path $Logs "$phase-$Distro.log"
    for ($i=0; $i -lt 120; $i++) {
        $events = adb -s $Serial logcat -d --pid=$owner -s NGDockerQA:I
        $lines = @($events)
        if ($events -match 'TRIAL_ERROR|END .* image code=0|HOST-ARMED' -or $i % 4 -eq 3) {
            $raw = @(adb -s $Serial exec-out run-as $package cat "cache/build-$cycle.log")
            if ($raw -match 'NGDockerQA: IMAGE ') {
                $events | Set-Content -Encoding utf8 -LiteralPath "$log.logcat"
                $lines = @($raw) + @($events | Where-Object { $_ -notmatch 'NGDockerQA *: IMAGE ' })
            }
        }
        $lines | Set-Content -Encoding utf8 -LiteralPath $log
        if ($lines -match 'TRIAL_ERROR') { throw "Failed QA. See $log" }
        if ($phase -eq 'host' -and ($lines -match 'IMAGE #\d+ [0-9.]+ HOST-ARMED')) {
            $key = @(Invoke-QADevice "run-as $package ls $root/run/asl-docker/build-steps")
            if ($key.Count -ne 1 -or $key[0] -cnotmatch '^[a-z0-9]{25}$') { throw 'Expected one build record' }
            $key = $key[0]
            Invoke-QADevice "run-as $package test -f $root/var/lib/asl-docker/engine/buildkit/executor/$key/config.json"
            Invoke-QADevice "am force-stop $package"
            Start-Sleep -Seconds 2
            Invoke-QADevice "! pidof ${package}:container_qa"
            # Inject only newly-created fixtures, never mutate the live record.
            $stub = "qa${cycle}0000000000000"
            $records = "$root/run/asl-docker/build-steps"
            $incomplete = "$records/.pending-$stub-123"
            $empty = "$root/var/lib/asl-docker/engine/buildkit/executor/$stub"
            Invoke-QADevice "run-as $package sh -c 'set -C; mkdir $empty && echo short > $incomplete && cp $records/$key $records/$stub'"
            break
        }
        if ($phase -eq 'image' -and ($lines -match "END $Distro image code=0")) { break }
        Start-Sleep -Seconds 1
    }
    if ($i -eq 120) { throw "Timed out. See $log" }
    Invoke-QADevice "run-as $package rm -f cache/build-$cycle.log"
}
Invoke-QADevice "run-as $package sh -c 'test ! -e $root/run/asl-docker/build-steps/$key && test ! -e $root/var/lib/asl-docker/engine/buildkit/executor/$key'"
Invoke-QADevice "run-as $package sh -c 'test ! -e $empty && test ! -e $records/$stub && test ! -e $incomplete'"
Write-Output "Interrupted journal write and partial cleanup recovered"
python -B "$PSScriptRoot/verify.py" $Logs image-restart --distro $Distro
if ($LASTEXITCODE) { throw 'Build recovery verification failed' }
