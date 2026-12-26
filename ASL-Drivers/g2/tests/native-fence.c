/* Linux ARM64 EGL native-fence regression for the scoped G2 component.
 * Alternate exports immediately after flush and after confirmed completion. */
#define _GNU_SOURCE
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <errno.h>
#include <fcntl.h>
#include <linux/sync_file.h>
#include <poll.h>
#include <stdio.h>
#include <string.h>
#include <sys/ioctl.h>
#include <unistd.h>

#define CHECK(x) do { if (!(x)) { int e = errno; \
    fprintf(stderr, "ng-native-fence: failed line=%d op=%s frame=%u errno=%d EGL=%x GL=%x\n", \
            __LINE__, #x, frame, e, eglGetError(), glGetError()); return 1; } } while (0)

int main(void)
{
    unsigned frame = 0, waited = 0, pending = 0;
    alarm(60);
    EGLDisplay d = eglGetPlatformDisplay(EGL_PLATFORM_SURFACELESS_MESA, EGL_DEFAULT_DISPLAY, NULL);
    CHECK(d != EGL_NO_DISPLAY && eglInitialize(d, NULL, NULL));
    const char *extensions = eglQueryString(d, EGL_EXTENSIONS);
    CHECK(extensions && strstr(extensions, "EGL_ANDROID_native_fence_sync"));
    PFNEGLCREATESYNCKHRPROC create = (PFNEGLCREATESYNCKHRPROC)eglGetProcAddress("eglCreateSyncKHR");
    PFNEGLDESTROYSYNCKHRPROC destroy = (PFNEGLDESTROYSYNCKHRPROC)eglGetProcAddress("eglDestroySyncKHR");
    PFNEGLCLIENTWAITSYNCKHRPROC wait = (PFNEGLCLIENTWAITSYNCKHRPROC)eglGetProcAddress("eglClientWaitSyncKHR");
    PFNEGLDUPNATIVEFENCEFDANDROIDPROC export_fd =
        (PFNEGLDUPNATIVEFENCEFDANDROIDPROC)eglGetProcAddress("eglDupNativeFenceFDANDROID");
    CHECK(create && destroy && wait && export_fd);
    const EGLint ca[] = {EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES2_BIT,
                          EGL_RED_SIZE,8,EGL_GREEN_SIZE,8,EGL_BLUE_SIZE,8,EGL_NONE};
    const EGLint size[] = {EGL_WIDTH,512,EGL_HEIGHT,512,EGL_NONE};
    const EGLint attrs[] = {EGL_CONTEXT_CLIENT_VERSION,2,EGL_NONE};
    EGLint count;
    EGLConfig cfg;
    CHECK(eglChooseConfig(d, ca, &cfg, 1, &count) && count == 1);
    EGLSurface surf = eglCreatePbufferSurface(d, cfg, size);
    EGLContext ctx = eglCreateContext(d, cfg, EGL_NO_CONTEXT, attrs);
    CHECK(surf != EGL_NO_SURFACE && ctx != EGL_NO_CONTEXT);
    CHECK(eglMakeCurrent(d, surf, surf, ctx));
    const char *renderer = (const char *)glGetString(GL_RENDERER);
    CHECK(renderer && strstr(renderer, "Mali") && strstr(renderer, "zink"));
    fprintf(stderr, "ng-native-fence: renderer=%s\n", renderer);
    for (;frame<1200;frame++) {
        const int red = frame & 1;
        glClearColor(red, !red, 0, 1);
        glClear(GL_COLOR_BUFFER_BIT);
        EGLSyncKHR sync = create(d, EGL_SYNC_NATIVE_FENCE_ANDROID, NULL);
        CHECK(sync != EGL_NO_SYNC_KHR);
        glFlush();
        if (frame & 1) {
            CHECK(wait(d, sync, 0, 3000000000ull) == EGL_CONDITION_SATISFIED_KHR);
            waited++;
        }
        int fd = export_fd(d, sync);
        CHECK(fd >= 0);
        CHECK(destroy(d, sync));
        struct pollfd f = {.fd=fd, .events=POLLIN};
        int ret = poll(&f, 1, 0);
        if (ret == 0) {
            pending++;
            do { ret = poll(&f, 1, 3000); } while (ret < 0 && errno == EINTR);
        }
        CHECK(ret == 1 && (f.revents & POLLIN) && !(f.revents & (POLLERR|POLLNVAL|POLLHUP)));
        struct sync_file_info info = {0};
        CHECK(!ioctl(fd, SYNC_IOC_FILE_INFO, &info) && info.status == 1);
        CHECK(!close(fd));
        unsigned char pixel[4] = {0};
        glReadPixels(255, 257, 1, 1, GL_RGBA, GL_UNSIGNED_BYTE, pixel);
        CHECK(!glGetError() && pixel[0] == 255*red && pixel[1] == 255*!red && pixel[2] == 0);
    }
    CHECK(eglMakeCurrent(d, EGL_NO_SURFACE, EGL_NO_SURFACE, EGL_NO_CONTEXT));
    CHECK(eglDestroyContext(d, ctx) && eglDestroySurface(d, surf) && eglTerminate(d));
    fprintf(stderr,"ng-native-fence: exports=%u after_wait=%u pending_at_poll=%u pixels=ok\n",frame,waited,pending);
    return 0;
}
