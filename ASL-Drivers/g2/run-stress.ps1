# Run from E:\ASL2 after preparing the independent acceptance package and QA files.
param([ValidateSet("panvk_g2","manet")]$Driver="panvk_g2",
      [ValidateSet(4,5)][int]$Depth=5,
      [ValidateRange(240,36000)][int]$Frames=36000,
      [ValidatePattern('^[A-Za-z0-9_-]*$')][string]$RunTag='',
      [switch]$InputTest)
$ErrorActionPreference='Stop'
if (!$env:ANDROID_SERIAL) { throw '请先设置 ANDROID_SERIAL，指定独立验收设备' }
$id="$RunTag$Driver$Depth"
if($InputTest){$id="input-$id"}
if((adb shell dumpsys SurfaceFlinger | Select-String 'powerMode=' | Select-Object -First 1).Line -notmatch 'powerMode=On'){throw 'Physical display off'}
adb shell "am force-stop dev.asl.ng.acceptance; am start --display 0 -n dev.asl.ng.acceptance/dev.asl.ng.WaylandQaActivity; sleep 1; dumpsys SurfaceFlinger | grep powerMode"

$dir='ASL2/.stage/stress'
New-Item -ItemType Directory -Force $dir | Out-Null
$pidqa=(adb shell pidof dev.asl.ng.acceptance:wayland_qa).Trim()
if(!$pidqa){throw "missing QA"}
$log=Start-Process adb -ArgumentList "logcat -T 1 --pid=$pidqa -s DroidDeckWayland:I" -RedirectStandardOutput "$dir/$id.host" -WindowStyle Hidden -PassThru
$tr='buffers { size_kb: 65536 fill_policy: RING_BUFFER } data_sources { config { name: "android.surfaceflinger.frametimeline" } } duration_ms: 600000' | adb shell -T perfetto --txt -c - -o /data/misc/perfetto-traces/ng-$id.pftrace --background-wait
$tr
try{
if("$tr" -notmatch '^\d+$'){throw "trace pid"}
$package='dev.asl.ng.acceptance'
$x=((adb shell pm path $package).Trim().Replace('package:','').Replace('base.apk','lib/arm64/libddexec.so'))
$sh=@'
set -e
p=/data/user/0/dev.asl.ng.acceptance/files
r=$p/ubuntu-root-29
q=$r/tmp/ng-vkqa
cd $q
cp /data/local/tmp/ng-native-qa/ngapps/usr/bin/vkcube .
cp /data/local/tmp/ng-native-qa/ng-wsi-libs/* .
d=@DRIVER@

cp /data/local/tmp/ng-native-qa/@SOURCE@ libvulkan_${d}_fifo.so
export NG_WSI_FIFO_IMAGES=@DEPTH@
sed "s/$d.so/${d}_fifo.so/g" $d.json >${d}_fifo.json
x=EXECUTABLE
s=$(ls -td /data/user/0/dev.asl.ng.acceptance/cache/wl-* | head -1)
ls $s
m=$q/mesa/usr/lib/aarch64-linux-gnu
echo '{"file_format_version":"1.0.0","ICD":{"library_path":"libEGL_mesa.so.0"}}' >eglwsi.json
export WAYLAND_DISPLAY=$s/wayland-0 XDG_RUNTIME_DIR=$s NG_WL_FULLSCREEN=1 NG_WAYLAND_GRALLOC_DIR=$s
export DDNATV_ROOT=$r DDNATV_EXEC=$x DDNATV_REAL_EXE=$q/vkcube DDNATV_BINDS='/proc:/proc|/dev:/dev|/sys:/sys'
export VK_LOADER_DEBUG=error,warn VK_DRIVER_FILES=$q/${d}_fifo.json __EGL_VENDOR_LIBRARY_FILENAMES=$q/eglwsi.json LIBGL_DRIVERS_PATH=$m/dri GBM_BACKENDS_PATH=$m/gbm MESA_LOADER_DRIVER_OVERRIDE=zink GALLIUM_DRIVER=zink
hook=$(ls -t $p/libng-hook-*.so | head -1)
export PAN_USE_KRAID=cs,internal HOME=/root NG_WSI_DEBUG=1 WAYLAND_DEBUG=1 LD_PRELOAD=$hook LD_LIBRARY_PATH=$m:$q:$r/usr/lib/aarch64-linux-gnu:$r/usr/lib64:$r/usr/lib
exec $x $r/usr/lib/ld-linux-aarch64.so.1 ld-linux-aarch64.so.1 --library-path $LD_LIBRARY_PATH $q/vkcube --wsi wayland --width 3408 --height 2272 --c @FRAMES@
'@
$source='ng-wsi-g2/driver/build/src/panfrost/vulkan/libvulkan_panfrost.so'
if($Driver -eq 'manet'){$source='ng-wsi-manet/build/src/panfrost/vulkan/libvulkan_manet.so'}
$sh=$sh.Replace('@DRIVER@',$Driver).Replace('@SOURCE@',$source).Replace('@DEPTH@',"$Depth").Replace('@FRAMES@',"$Frames")
if($InputTest){
    $sh=$sh.Replace('export NG_WSI_FIFO_IMAGES=', 'export MESA_VK_WSI_PRESENT_MODE=fifo NG_WSI_FIFO_IMAGES=').Replace('ngapps/usr/bin/vkcube','ng-input/input-egl').Replace('vkcube','input-egl') + ' 0>"$s/test-input"'
}
$sh.Replace('EXECUTABLE',$x).Replace("`r","") | adb shell -T run-as $package sh > $dir/$id.client 2>&1
Get-Content $dir/$id.client -Tail 12
} finally {
if("$tr" -match '^\d+$'){
adb shell "kill -INT $tr; sleep 2; dumpsys SurfaceFlinger | grep powerMode; dumpsys battery | grep temperature"
adb pull /data/misc/perfetto-traces/ng-$id.pftrace $dir/
}
if(!$log.HasExited){$log.Kill()}
}



