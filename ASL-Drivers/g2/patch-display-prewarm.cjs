const fs = require('node:fs');
const path = require('node:path');
const dir = path.join(process.argv[2], 'waylandcomp/src');
const target = path.join(dir, 'display_buffers.c');
let source = fs.readFileSync(target, 'utf8');
function patch(anchor, replacement) {
    if (source.includes(replacement)) return;
    if (!source.includes(anchor)) throw Error('Display prewarm anchor missing: ' + anchor);
    source = source.replace(anchor, replacement);
}
patch('#include <errno.h>', '#include <errno.h>\n#include <pthread.h>\n#include <stdatomic.h>\n#include <stdbool.h>\n#include <time.h>');
patch('static int reply(struct peer *p,', '#include "display-prewarm.inc"\n\nstatic int reply(struct peer *p,');
// GBM 导入能协商步长。严格匹配失败时仅返回本次 AHB 实测值，不能把
// 旧 BO 的步长当成新图的步长。预热与普通 WSI 仍只接受原有精确布局。
patch('static AHardwareBuffer *allocate(const struct display_buffers_request *q, uint32_t format, int *fd) {',
      'static AHardwareBuffer *allocate(const struct display_buffers_request *q, uint32_t format, int *fd, uint32_t *hint) {');
patch(`        if (AHardwareBuffer_allocate(&d, &ahb) != 0 || !ahb) continue;
        AHardwareBuffer_Desc got;
        AHardwareBuffer_describe(ahb, &got);
        *fd = (uint64_t)got.stride * 4 == q->stride ? sc_layer_ahb_fd(ahb, q->size) : -1;`,
`        int err = AHardwareBuffer_allocate(&d, &ahb);
        if (err != 0 || !ahb) {
            if (getenv("NG_GBM_BUFFER_TRACE"))
                droiddeck_log("layer", "NG gralloc rejected %ux%u ahb=%u err=%d", d.width, d.height, format, err);
            continue;
        }
        AHardwareBuffer_Desc got;
        AHardwareBuffer_describe(ahb, &got);
        const int shape = got.width == d.width && got.height == d.height && got.layers == 1 &&
                          got.format == format && got.stride >= got.width && got.stride <= DISPLAY_BUFFERS_MAX_SIDE;
        if (shape && !i && got.stride * 4 != q->stride && q->id == 0x4e47424dU)
            *hint = got.stride * 4;
        *fd = shape && got.stride * 4 == q->stride ? sc_layer_ahb_fd(ahb, q->size) : -1;
        if (*fd < 0 && getenv("NG_GBM_BUFFER_TRACE"))
            droiddeck_log("layer", "NG gralloc layout %ux%u ahb=%u pitch=%u wanted=%u bytes=%llu shape=%d",
                          got.width, got.height, got.format, got.stride * 4, q->stride, (unsigned long long)q->size, shape);`);
patch(`    if (sane && wanted && ahb_swapchain_advertised() && p->count < DISPLAY_BUFFERS_MAX_PER_CLIENT)
        ahb = compressed ? allocate_ubwc(q->width, q->height, format, q->stride, &fd, &need) : allocate(q, format, &fd);`,
`    if (sane && wanted && ahb_swapchain_advertised() && p->count < DISPLAY_BUFFERS_MAX_PER_CLIENT) {
        const int64_t begin = allocation_clock();
        if (!compressed && format == 5u) {
            ahb = warm_take(q, p->pid, &fd);
            warm_observe(q, p->pid, format);
        }
        const bool warmed = ahb != NULL;
        uint32_t hint = 0;
        if (!ahb)
            ahb = compressed ? allocate_ubwc(q->width, q->height, format, q->stride, &fd, &need) : allocate(q, format, &fd, &hint);
        if (!ahb && hint) {
            r.status = 2;
            r.size = hint;
        }
        if (getenv("NG_PRESENT_FENCE_TRACE"))
            droiddeck_log("layer", "NG gralloc request %ux%u bytes=%llu warm=%d ok=%d begin=%lld end=%lld",
                          q->width, q->height, (unsigned long long)q->size, warmed, ahb != NULL,
                          (long long)begin, (long long)allocation_clock());
    }`);
patch('if (sized && wanted && (compressed || !g_refused_logged)) {',
      'if (r.status != 2 && sized && wanted && (compressed || !g_refused_logged)) {');
patch('void display_buffers_shutdown(void) {', 'void display_buffers_shutdown(void) {\n    warm_shutdown();');
fs.writeFileSync(target, source);
fs.copyFileSync(path.join(__dirname, 'display-prewarm.inc'), path.join(dir, 'display-prewarm.inc'));

const jni = path.join(dir, 'waylandcomp_jni.c');
const nativeSource = fs.readFileSync(jni, 'utf8');
const bridge = `
extern void display_buffers_set_warm_allowed(bool allowed);

JNIEXPORT void JNICALL
Java_com_droiddeck_launcher_wayland_WaylandCompositor_nativeSetResizeCacheAllowed(
        JNIEnv *env, jclass clazz, jboolean allowed) {
    (void)env;
    (void)clazz;
    display_buffers_set_warm_allowed(allowed == JNI_TRUE);
}
`;
if (!nativeSource.includes(bridge)) fs.writeFileSync(jni, nativeSource + bridge);
