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
patch(`    if (sane && wanted && ahb_swapchain_advertised() && p->count < DISPLAY_BUFFERS_MAX_PER_CLIENT)
        ahb = compressed ? allocate_ubwc(q->width, q->height, format, q->stride, &fd, &need) : allocate(q, format, &fd);`,
`    if (sane && wanted && ahb_swapchain_advertised() && p->count < DISPLAY_BUFFERS_MAX_PER_CLIENT) {
        const int64_t begin = allocation_clock();
        if (!compressed && format == 5u) {
            ahb = warm_take(q, p->pid, &fd);
            warm_observe(q, p->pid, format);
        }
        const bool warmed = ahb != NULL;
        if (!ahb)
            ahb = compressed ? allocate_ubwc(q->width, q->height, format, q->stride, &fd, &need) : allocate(q, format, &fd);
        if (getenv("NG_PRESENT_FENCE_TRACE"))
            droiddeck_log("layer", "NG gralloc request %ux%u bytes=%llu warm=%d ok=%d begin=%lld end=%lld",
                          q->width, q->height, (unsigned long long)q->size, warmed, ahb != NULL,
                          (long long)begin, (long long)allocation_clock());
    }`);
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
