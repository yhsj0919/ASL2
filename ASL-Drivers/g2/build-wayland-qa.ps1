param([string] $Sdk=$env:ANDROID_HOME)
$ErrorActionPreference='Stop'
$repo=(Resolve-Path "$PSScriptRoot/../..").Path
$src="$repo/ASL-Runtime-NG/archive/ASL2-retired/build/asl2-window-compositor/source"
$stage="$repo/ASL2/.stage"
$work="$stage/ng-fence-compositor"
$cpp="$work/app/src/main/cpp"
if (!(Test-Path "$cpp/CMakeLists.txt")) {
    New-Item -Type Directory -Force $work | Out-Null
    Copy-Item "$src/app","$src/tools" -Destination $work -Recurse
}
$root="$cpp/CMakeLists.txt"
$s=Get-Content -Raw $root
$cut=$s.IndexOf('add_subdirectory(thirdparty/dxbc)')
if($cut -ge 0){Set-Content -Encoding ascii $root ($s.Substring(0,$cut)+'add_subdirectory(waylandcomp)')}
foreach ($patch in 'patch-release-fence.cjs','patch-present-trace.cjs','patch-display-format.cjs','patch-timeline.cjs','patch-display-release.cjs','patch-adjacent-x11-dialogs.cjs','patch-copy-trace.cjs','patch-resize-direct.cjs','patch-display-prewarm.cjs','patch-resource-trace.cjs','patch-surface-input.cjs','patch-dialog-output.cjs','patch-direct-backdrop.cjs','patch-initial-focus.cjs','patch-nested-scale.cjs','patch-render-device.cjs','patch-nested-direct.cjs'){
    node "$PSScriptRoot/$patch" $cpp
    if($LASTEXITCODE){exit $LASTEXITCODE}
}
$cm="$Sdk/cmake/3.22.1/bin"
$nd="$Sdk/ndk/30.0.16248370"
& "$cm/cmake.exe" -S $cpp -B "$work/obj" -G Ninja "-DCMAKE_MAKE_PROGRAM=$cm/ninja.exe" "-DCMAKE_TOOLCHAIN_FILE=$nd/build/cmake/android.toolchain.cmake" -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_shared -DCMAKE_BUILD_TYPE=Release
if($LASTEXITCODE){exit $LASTEXITCODE}
& "$cm/cmake.exe" --build "$work/obj" --target droiddeckwayland --parallel 6
if($LASTEXITCODE){exit $LASTEXITCODE}
$jni="$stage/wayland-qa-jni/arm64-v8a"
New-Item -Type Directory -Force $jni | Out-Null
foreach($name in 'libwayland-server.so','libffi.so','libc++_shared.so'){
    Copy-Item "$repo/ASL-Runtime-NG/archive/ASL/app/src/main/jniLibs/arm64-v8a/$name" $jni
}
Copy-Item "$work/obj/waylandcomp/libdroiddeckwayland.so" $jni



