/* Build twice. First as the test dispatch DSO, then as the test runner. */
#include <assert.h>
#include <stddef.h>
#include <stdio.h>
#include <string.h>

typedef void (*proc)(void);
typedef void (*write_fn)(unsigned, ptrdiff_t, ptrdiff_t, const void *);

#ifdef TEST_DISPATCH
static char events[32];
static unsigned count;
static const char *renderer;
static int usage;
static int sample;

static void flush(void) { events[count++] = 'F'; }
static const char *name(unsigned key) { assert(key == 0x1f01); return renderer; }
static void param(unsigned target, unsigned key, int *value)
{
    assert(target == 0x8892 || target == 0x8893);
    assert(key == 0x8765);
    *value = usage;
}
static void update(unsigned target, ptrdiff_t offset, ptrdiff_t size, const void *data)
{
    assert(target != 0 && offset == 8 && size == sizeof sample && data == &sample);
    events[count++] = 'W';
}
proc eglGetProcAddress(const char *symbol)
{
    if (!strcmp(symbol, "glBufferSubData")) return (proc)update;
    if (!strcmp(symbol, "glGetBufferParameteriv")) return (proc)param;
    if (!strcmp(symbol, "glGetString")) return (proc)name;
    if (!strcmp(symbol, "glFlush")) return flush;
    return NULL;
}
void exercise(write_fn write)
{
    usage = 0x88e0;
    renderer = "zink Vulkan 1.4(Mali-G2-Ultra-NX MC16 (MESA_PANVK))";
    write(0x8892, 8, sizeof sample, &sample);
    write(0x8893, 8, sizeof sample, &sample);
    write(0x8a11, 8, sizeof sample, &sample);
    usage = 0x88e4;
    write(0x8892, 8, sizeof sample, &sample);
    usage = 0x88e0;
    renderer = "llvmpipe";
    write(0x8892, 8, sizeof sample, &sample);
    renderer = "zink Vulkan 1.4(other)";
    write(0x8892, 8, sizeof sample, &sample);
    assert(!strcmp(events, "FWFWWWWW"));
}
#else
#include <dlfcn.h>
int main(void)
{
    void *egl = dlopen("./libEGL.so.1", RTLD_NOW | RTLD_LOCAL);
    if (!egl) { fprintf(stderr, "%s\n", dlerror()); return 1; }
    proc (*get)(const char *) = dlsym(egl, "eglGetProcAddress");
    void (*run)(write_fn) = dlsym(egl, "exercise");
    assert(get && run && get("glFlush") && !get("unknown"));
    run((write_fn)get("glBufferSubData"));
    dlclose(egl);
    puts("PASS G2 stream update order and dispatch");
    return 0;
}
#endif
