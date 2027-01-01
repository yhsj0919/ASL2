param([string]$Ndk = "$env:ANDROID_HOME/ndk/29.0.14206865", [switch]$TraceCodec, [switch]$AuditTargets)
$ErrorActionPreference = 'Stop'
$source = (Resolve-Path "$PSScriptRoot/../../ASL-Runtime-NG/archive/ASL2/dependencies/media-codec").Path
$compiler = Join-Path $Ndk 'toolchains/llvm/prebuilt/windows-x86_64/bin/clang++.exe'
$out = Join-Path $PSScriptRoot 'jniLibs/arm64-v8a/libaslcodec.so'
if ($AuditTargets) {
    # 逐帧 fstat 仅用于测试。独立输出，不能替换正式桥或进入普通包。
    $out = Join-Path $PSScriptRoot '../.stage/turnip/video-audit/arm64-v8a/libaslcodec.so'
    [IO.Directory]::CreateDirectory([IO.Path]::GetDirectoryName($out)) | Out-Null
    $flags = @('-DNG_VIDEO_AUDIT_TARGETS=1')
} else { $flags = @() }
# 保留 VDEC_CONTROL、逐解码器通道与 SO_PEERCRED。使用会话私有目录的文件套接字。
$code = [IO.File]::ReadAllText((Join-Path $source 'venc_server.cpp'))
$replace = @{
    'memcpy(addr.sun_path + 1, name, size);' = 'memcpy(addr.sun_path, name, size + 1);'
    # Only the opt-in M2M queue can export a new backing per decoded frame.
    # VA and fixed EXPBUF users retain their pre-registered allocations.
    '    int raw_fd(uint32_t index) const {' = ('#include "m2m-slots.inc"' + "`n" + '    int raw_fd(uint32_t index) const {')
    '#include "ahb_nv12_gpu.h"' = ('#include "ahb_nv12_gpu.h"' + "`n" + '#include "qcom-nv12.h"')
    '        if (!codec_ && use_surface && decoder_p010(c.codec)) {' = @'
        if (!codec_ && use_surface && c.codec == VENC_H264) ng_open_linear(c);
        if (!codec_ && use_surface && decoder_p010(c.codec)) {
'@
    '        if (!image && !frame) return false;' = @'
        if (!image && !frame) return false;
        if (ng_linear_) return ng_deliver_linear(image, info, capture, keep_backing);
'@
    'surface_ ? (gpu_ ?' = 'ng_linear_ ? "gralloc NV12" : surface_ ? (gpu_ ?'
    'LOG("ASL %s first frame delivered", gpu_ ?' = 'LOG("ASL %s first frame delivered", ng_linear_ ? "gralloc NV12" : gpu_ ?'
    'LOG("ASL %s delivery failed", gpu_ ?' = 'LOG("ASL %s delivery failed", ng_linear_ ? "gralloc NV12" : gpu_ ?'
    'for (uint32_t i=0; i<VDEC_MAX_SURFACES; ++i) release_capture(i);' = ('ng_slots_ = 0;' + "`n        " + 'for (uint32_t i=0; i<VDEC_MAX_SURFACES; ++i) release_capture(i);')
    'capture >= VDEC_MAX_SURFACES || captures_[capture].fd < 0' = 'capture >= VDEC_MAX_SURFACES || (capture >= ng_slots_ && captures_[capture].fd < 0)'
    'if (!p010 && (display_consumer || borrowed_.load' = 'if (!p010 && (ng_slots_ || display_consumer || borrowed_.load'
    'const bool copied=valid && write_surface(buffer,crop.right,crop.bottom,capture);' = 'const bool copied=valid && ng_prepare_transfer(capture) && write_surface(buffer,crop.right,crop.bottom,capture);'
    '        // Let the client drain ready output before retrying a full input queue.' = '        if (fenced) { if (int rc = ng_drain_ready_avc()) return rc; }'
    # 原统计仅覆盖 Surface 输出。ByteBuffer 成功写回也必须计为一次转存，
    # 并单独记录 VA 已固定目标的帧数，不能把缺少统计当成没有拷贝。
    '    void release_surface() {' = "    void release_surface() {`n        ng_output_summary();"
    'copy(data + info.offset, (size_t)info.size, captures_[capture]))' = 'ng_byte_output(data + info.offset, (size_t)info.size, captures_[capture], keep_backing))'
    '*frame = copy(data + info.offset, (size_t)info.size, captures_[p.capture]) || *frame;' = '*frame = ng_byte_output(data + info.offset, (size_t)info.size, captures_[p.capture], true) || *frame;'
    '    bool copy(const uint8_t *src, size_t size, const Capture &cap) {' = ('#include "nv12-output.inc"' + "`n" + '    bool copy(const uint8_t *src, size_t size, const Capture &cap) {')
    # 等行距连续布局整块传输，带 padding、平面转换或非连续行仍按原有边界逐行写。
    '        uint8_t *y = cap.data, *uv = cap.data + (size_t)config_.stride * config_.rows;' = @'
        if (!src_planar_ && cap.data && !(w & 1u) && !(h & 1u) &&
            (size_t)w * bytes_per_sample == config_.stride && config_.stride == src_stride_ &&
            h == config_.rows && h == src_rows_) {
            memcpy(cap.data, src, luma + chroma);
            ++ng_contiguous_;
            sync.flags = kDmaBufSyncEnd | kDmaBufSyncWrite;
            return cap.cpu_write || sync_capture(cap.fd, sync);
        }
        uint8_t *y = cap.data, *uv = cap.data + (size_t)config_.stride * config_.rows;
'@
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
    $replace['        if (!image && !frame) return false;'] = '        ng_acquired_ = ng_clock_ns();' + "`n" + $replace['        if (!image && !frame) return false;']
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
    & $compiler @flags --target=aarch64-linux-android35 -std=c++20 -O2 -fPIC -shared -static-libstdc++ `
        '-Wl,-z,max-page-size=16384' "-I$source" "-I$PSScriptRoot" $temp -o "$out.new" -lmediandk -landroid -llog -lvulkan -ldl
    if ($LASTEXITCODE) { throw '视频桥构建失败' }
    Move-Item -LiteralPath "$out.new" -Destination $out -Force
} finally {
    Remove-Item -LiteralPath $temp -ErrorAction SilentlyContinue
}
