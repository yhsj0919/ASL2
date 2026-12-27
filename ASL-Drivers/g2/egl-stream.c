/* EGL entry point for the G2/Zink bundle. The GLVND dispatch functions
 * resolve the current context on each call and can be shared by threads. */
#define _GNU_SOURCE
#include <dlfcn.h>
#include <pthread.h>
#include <stddef.h>
#include <string.h>

enum {
    ARRAY_BUFFER = 0x8892,
    ELEMENT_ARRAY_BUFFER = 0x8893,
    BUFFER_USAGE = 0x8765,
    STREAM_DRAW = 0x88e0,
    RENDERER = 0x1f01
};

typedef void (*proc)(void);
typedef proc (*lookup_fn)(const char *);
typedef void (*update_fn)(unsigned, ptrdiff_t, ptrdiff_t, const void *);
typedef void (*query_fn)(unsigned, unsigned, int *);
typedef const unsigned char *(*string_fn)(unsigned);

static pthread_once_t egl_once = PTHREAD_ONCE_INIT;
static pthread_once_t gl_once = PTHREAD_ONCE_INIT;
static lookup_fn lookup;
static update_fn update;
static query_fn query;
static string_fn get_string;
static proc flush;

static void load_egl(void)
{
    /* This is a DT_NEEDED dependency, including for direct EGL symbols. */
    void *dispatch = dlopen("libEGL_g2_dispatch.so.1", RTLD_NOW | RTLD_LOCAL | RTLD_NOLOAD);
    if (dispatch) {
        lookup = (lookup_fn)dlsym(dispatch, "eglGetProcAddress");
        dlclose(dispatch);
    }
}

static void load_gl(void)
{
    update = (update_fn)lookup("glBufferSubData");
    query = (query_fn)lookup("glGetBufferParameteriv");
    get_string = (string_fn)lookup("glGetString");
    flush = lookup("glFlush");
}

static void update_stream(unsigned target, ptrdiff_t offset, ptrdiff_t size, const void *data)
{
    /* The same stream may be uploaded as ARRAY_BUFFER then consumed as
     * ELEMENT_ARRAY_BUFFER. Close the previous batch before Zink renames
     * its backing store. Never wait for the queue or change map flags. */
    if ((target == ARRAY_BUFFER || target == ELEMENT_ARRAY_BUFFER) &&
        offset >= 0 && size > 0 && data) {
        int usage = 0;
        query(target, BUFFER_USAGE, &usage);
        if (usage == STREAM_DRAW) {
            /* The dispatch library can also serve a software context.
             * Always consult the calling thread's renderer. */
            const char *renderer = (const char *)get_string(RENDERER);
            if (renderer && strstr(renderer, "zink") && strstr(renderer, "Mali-G2-")
                && strstr(renderer, "PANVK"))
                flush();
        }
    }
    update(target, offset, size, data);
}

proc eglGetProcAddress(const char *name)
{
    pthread_once(&egl_once, load_egl);
    if (!lookup || !name)
        return NULL;
    if (strcmp(name, "glBufferSubData"))
        return lookup(name);
    pthread_once(&gl_once, load_gl);
    return update && query && get_string && flush ? (proc)update_stream : (proc)update;
}
