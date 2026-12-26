# 常规复测传入 -SourceDir 复制已固定的样片。只有缺少素材时才用 -Ffmpeg 产生新候选。
# 首次取样用 Windows 版 imageio-ffmpeg 0.6.0 随附的 FFmpeg 7.1 essentials。
# x264 多线程 VBV 编码结果可能变化。散列不同的候选不能进入同一轮对照。
param(
 [Parameter(Mandatory=$true,ParameterSetName='Copy')][string]$SourceDir,
 [Parameter(Mandatory=$true,ParameterSetName='Generate')][string]$Ffmpeg,
 [Parameter(Mandatory=$true)][string]$OutputDir,
 [switch]$IncludeBFrames
)
$ErrorActionPreference='Stop'
$dir = (Get-Item -LiteralPath $OutputDir).FullName
$clips = Get-Content -LiteralPath "$PSScriptRoot/local-clips.json" -Raw | ConvertFrom-Json
if ($Ffmpeg) {
 $ff = (Get-Item -LiteralPath $Ffmpeg).FullName
 & $ff -hide_banner -version |Select-Object -First 1
}
$specs=@('1080p60 1920x1080 14 4.2','4k60 3840x2160 42 5.2')
if ($IncludeBFrames) { $specs+='bframes60 1920x1080 0 4.2' }
foreach($spec in $specs){
 $name,$size,$rate,$level=$spec.Split(' ')
 $dest=Join-Path $dir "g2-$name.mp4"
 if (Test-Path $dest){throw 'clip exists'}
 if ($SourceDir) {
     $src=Join-Path $SourceDir "g2-$name.mp4"
     if ((Get-FileHash -LiteralPath $src).Hash -ne $clips.$name.sha){throw "源文件散列不符 $name"}
     Copy-Item -LiteralPath $src -Destination $dest
     if ((Get-FileHash -LiteralPath $dest).Hash -ne $clips.$name.sha){throw "目标文件散列不符 $name"}
     "$name $($clips.$name.sha)"
     continue
 }
 if ($name -eq 'bframes60') {
     & $ff -nostdin -hide_banner -loglevel error -n -f lavfi -i "testsrc2=size=${size}:rate=60" -frames:v 900 -an -c:v libx264 -preset veryfast -threads 6 -pix_fmt yuv420p -profile:v high -level:v $level -bf 3 -b_strategy 0 -g 60 -sc_threshold 0 -crf 21 -movflags +faststart $dest
 } else {
     & $ff -nostdin -hide_banner -loglevel error -n -f lavfi -i "testsrc2=size=${size}:rate=60" -frames:v 2400 -an -c:v libx264 -preset ultrafast -threads 6 -pix_fmt yuv420p -profile:v baseline -level:v $level -bf 0 -g 120 -b:v "${rate}M" -maxrate "${rate}M" -bufsize "$([int]$rate*2)M" -movflags +faststart $dest
 }
 if($LASTEXITCODE){throw 'encode'}
 & $ff -hide_banner -nostdin -i $dest -c:v copy -f null - 2>&1 |Tee-Object "$dest.info" |Select-String 'Duration|Video:|frame=\s*(2400|900)'
 if($LASTEXITCODE){throw 'verify'}
 $hash=(Get-FileHash -LiteralPath $dest -Algorithm SHA256).Hash
 if ($hash -ne $clips.$name.sha){throw "样片散列不符，请核对编码器与生成环境 $name $hash"}
 "$name $hash"
}
