$ErrorActionPreference='Stop'
$bin=Join-Path $env:ANDROID_HOME 'ndk/29.0.14206865/toolchains/llvm/prebuilt/windows-x86_64/bin'
$target=Join-Path $PSScriptRoot 'jniLibs/arm64-v8a'
New-Item -ItemType Directory -Path $target -Force |Out-Null
& "$bin/clang.exe" --target=aarch64-linux-android35 -std=c11 -O2 -Wall -Wextra -Werror -Wno-deprecated-declarations -shared -fPIC '-Wl,-z,defs,-z,max-page-size=16384' -o "$target/libng_npu_probe.so" "$PSScriptRoot/probe.c" -landroid -llog -ldl -lneuralnetworks
if ($LASTEXITCODE) {throw 'NPU QA shared library build failed'}
(Get-FileHash -LiteralPath "$target/libng_npu_probe.so").Hash
