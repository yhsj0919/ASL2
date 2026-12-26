const fs = require("fs");
const p = require("path").join(process.argv[2],"waylandcomp/src/sc_layer.c");
let s = fs.readFileSync(p,"utf8");
if (s.includes("ng_set_timeline")) process.exit(0);
const anchor="static void apply_present_time(ASurfaceTransaction *tx, int game) {";
if (!s.includes(anchor)) throw Error("missing timeline anchor");
s=s.replace("#include <dlfcn.h>",`#include <dlfcn.h>
#include <jni.h>
#include <stdatomic.h>
struct ASurfaceTransaction;
static _Atomic int64_t ng_vsync;
static void (*ng_set_timeline)(struct ASurfaceTransaction *, int64_t);
JNIEXPORT void JNICALL Java_dev_asl_ng_WaylandQaActivity_tagFrame(JNIEnv *env, jclass klass, jlong id) {
    atomic_store(&ng_vsync, id);
}`).replace('    SYM(txApply,', '    ng_set_timeline = dlsym(lib, "ASurfaceTransaction_setFrameTimeline");\n    SYM(txApply,')
.replace(anchor,anchor+`
    const int64_t id = atomic_load(&ng_vsync);
    if (id > 0 && ng_set_timeline) ng_set_timeline(tx, id);`);
fs.writeFileSync(p,s);

