param([string]$Ndk = "$env:ANDROID_HOME/ndk/29.0.14206865", [switch]$TraceCodec)
$ErrorActionPreference = 'Stop'
$source = (Resolve-Path "$PSScriptRoot/../../ASL-Runtime-NG/archive/ASL2/dependencies/media-codec").Path
$compiler = Join-Path $Ndk 'toolchains/llvm/prebuilt/windows-x86_64/bin/clang++.exe'
$out = Join-Path $PSScriptRoot 'jniLibs/arm64-v8a/libaslcodec.so'
# 保留 VDEC_CONTROL、逐解码器通道与 SO_PEERCRED。使用会话私有目录的文件套接字。
$code = [IO.File]::ReadAllText((Join-Path $source 'venc_server.cpp'))
$replace = @{
    'memcpy(addr.sun_path + 1, name, size);' = 'memcpy(addr.sun_path, name, size + 1);'
    # Only the opt-in M2M queue can export a new backing per decoded frame.
    # VA and fixed EXPBUF users retain their pre-registered allocations.
    '    int raw_fd(uint32_t index) const {' = ('#include "m2m-slots.inc"' + "`n" + '    int raw_fd(uint32_t index) const {')
    'for (uint32_t i=0; i<VDEC_MAX_SURFACES; ++i) release_capture(i);' = ('ng_slots_ = 0;' + "`n        " + 'for (uint32_t i=0; i<VDEC_MAX_SURFACES; ++i) release_capture(i);')
    'capture >= VDEC_MAX_SURFACES || captures_[capture].fd < 0' = 'capture >= VDEC_MAX_SURFACES || (capture >= ng_slots_ && captures_[capture].fd < 0)'
    'if (!p010 && (display_consumer || borrowed_.load' = 'if (!p010 && (ng_slots_ || display_consumer || borrowed_.load'
    'const bool copied=valid && write_surface(buffer,crop.right,crop.bottom,capture);' = 'const bool copied=valid && ng_prepare_transfer(capture) && write_surface(buffer,crop.right,crop.bottom,capture);'
    '        // Let the client drain ready output before retrying a full input queue.' = '        if (fenced) { if (int rc = ng_drain_ready_avc()) return rc; }'
}
if ($TraceCodec) {
    $replace['    int submit(const vdec_packet &p) {'] = @'
    static long long ng_clock_ns() {
        timespec ts{};
        clock_gettime(CLOCK_MONOTONIC, &ts);
        return (long long)ts.tv_sec * 1000000000 + ts.tv_nsec;
    }
    int submit(const vdec_packet &p) {
        const long long ng_in = ng_clock_ns();
'@
    $replace['const auto queued = AMediaCodec_queueInputBuffer(codec_, (size_t)in, 0, p.bytes, p.pts_us, 0);'] = @'
const auto queued = AMediaCodec_queueInputBuffer(codec_, (size_t)in, 0, p.bytes, p.pts_us, 0);
        LOG("NG input %lld %lld %lld %u %u", (long long)p.pts_us, ng_in, ng_clock_ns(), p.bytes, p.capture);
'@
    $replace['const bool delivered = receive_surface(out, info, captures_[capture], keep_backing);'] = @'
const long long ng_out = ng_clock_ns();
                const bool delivered = receive_surface(out, info, captures_[capture], keep_backing);
                LOG("NG output %lld %lld %lld %lld %u %d", (long long)info.presentationTimeUs,
                    ng_out, ng_acquired_, ng_clock_ns(), capture, int(keep_backing));
'@
    $replace['if (!image && !frame) return false;'] = 'ng_acquired_ = ng_clock_ns(); if (!image && !frame) return false;'
    $replace['unsigned peak_held_images_ = 0;'] = 'long long ng_acquired_ = 0; unsigned peak_held_images_ = 0;'
}
foreach ($pattern in $replace.Keys) {
    if ([regex]::Matches($code, [regex]::Escape($pattern)).Count -ne 1) {
        throw "视频桥源文件已变更，请核对适配点 $pattern"
    }
    $code = $code.Replace($pattern, $replace[$pattern])
}
$temp = Join-Path ([IO.Path]::GetTempPath()) ("ng-codec-" + [guid]::NewGuid() + ".cpp")
try {
    [IO.File]::WriteAllText($temp, $code + [Environment]::NewLine + '#include "m2m-server.cpp"')
    & $compiler --target=aarch64-linux-android35 -std=c++20 -O2 -fPIC -shared -static-libstdc++ `
        '-Wl,-z,max-page-size=16384' "-I$source" "-I$PSScriptRoot" $temp -o "$out.new" -lmediandk -landroid -llog -lvulkan -ldl
    if ($LASTEXITCODE) { throw '视频桥构建失败' }
    Move-Item -LiteralPath "$out.new" -Destination $out -Force
} finally {
    Remove-Item -LiteralPath $temp -ErrorAction SilentlyContinue
}
