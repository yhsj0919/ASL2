$ErrorActionPreference='Stop'
foreach($driver in 'panvk_g2','manet'){
    $lines=Get-Content "$PSScriptRoot/$driver-android-fence.log"
    $valid=@(foreach($line in $lines){
        if($line -match 'video present fence token=\d+ signal_ns=([1-9][0-9]*)'){[long]$Matches[1]}
    })
    $unique=@($valid | Sort-Object -Unique)
    $rate=if($unique.Count -gt 1){[math]::Round(($unique.Count-1)*1e9/($unique[-1]-$unique[0]),2)}
    [pscustomobject]@{
        Driver=$driver
        PresentCallbacks=@($lines|Select-String 'video present fence').Count
        ValidPresentFences=$valid.Count
        UniquePresentTimes=$unique.Count
        PresentFenceFPS=$rate
        VerifiedReleaseFences=@($lines|Select-String 'NG display release signaled').Count
        AlreadyReleased=@($lines|Select-String 'NG display already released').Count
        ReleaseErrors=@($lines|Select-String 'NG display release error|NG display retirement unconfirmed|NG release watcher unavailable').Count
    }
}
