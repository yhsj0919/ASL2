# Run alongside verify-storage-build.sh in the independent acceptance package.
param(
    [Parameter(Mandatory)][ValidatePattern('^[a-zA-Z0-9._:-]+$')][string]$Serial,
    [Parameter(Mandatory)][ValidateSet('ubuntu','debian','fedora')][string]$Distro,
    [Parameter(Mandatory)][string]$Logs
)
$ErrorActionPreference='Stop'
$space=@{ubuntu='ubuntu-root-51';debian='ng-debian';fedora='ng-fedora'}[$Distro]
$pkg='dev.asl.ng.acceptance'
New-Item -Path $Logs -ItemType Directory -Force | Out-Null
$disk=Join-Path $Logs "disk-$Distro.log"
$processId=adb -s $Serial shell pidof "${pkg}:container_qa"
if($processId -notmatch '^\d+$'){throw 'Start the QA activity first'}
$seen=@{}
$instance=''
for($i=0;$i -lt 300;$i++){
    $lines=adb -s $Serial logcat -d --pid=$processId -s NGDockerQA:I
    foreach($line in $lines){
        if($line -notmatch 'IMAGE DISK (start|afterNative|afterVfs) (native\.[a-zA-Z0-9]{8})$'){continue}
        $phase=$Matches[1]
        $ns=$Matches[2]
        if($instance -and $instance -ne $ns){throw 'Mixed benchmark instances'}
        $instance=$ns
        if($seen[$phase]){continue}
        $usage=adb -s $Serial shell "run-as $pkg sh -c 'cd files/$space && du -sk var/lib/asl-docker/engine var/lib/asl-docker/ctr run/asl-docker/$ns/data && touch run/asl-docker/$ns/$phase.ready'"
        if($LASTEXITCODE -or $usage.Count -ne 3){throw 'Disk sampling failed'}
        "$phase $usage" | Out-File -FilePath $disk -Append:($seen.Count -gt 0) -Encoding utf8
        $seen[$phase]=$true
    }
    if($lines -match 'IMAGE QA-RESULT=|TRIAL_ERROR'){break}
    Start-Sleep -Seconds 1
}
$lines | Set-Content (Join-Path $Logs "bench-$Distro.log") -Encoding utf8
if($seen.Count -ne 3 -or !($lines -match 'IMAGE NG-BENCH-OK')){throw 'Incomplete benchmark'}
