#include <stdlib.h>
#include <wayland-egl.h>
#include "presentation-time-client-protocol.h"
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
#include <fcntl.h>
#include <linux/dma-buf.h>
#include <linux/dma-heap.h>
#include <sys/ioctl.h>
#include <sys/mman.h>
#include <stdint.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#include <wayland-client.h>
#include "linux-dmabuf-v1-client-protocol.h"
#include "xdg-shell-client-protocol.h"

struct wl_compositor *compositor;
struct zwp_linux_dmabuf_v1 *dmabuf;
struct xdg_wm_base *shell;
static int configured, frame_ready, fullscreen, width=640, height=360;
static struct wp_presentation *presentation;
static unsigned presented_count, discarded_count;
static uint64_t first_ns, last_ns;
static void sync_output(void *d, struct wp_presentation_feedback *f, struct wl_output *o) {}
static void presented(void *d, struct wp_presentation_feedback *f, uint32_t hi, uint32_t lo,
                      uint32_t ns, uint32_t refresh, uint32_t seqhi, uint32_t seqlo, uint32_t flags) {
    uint64_t stamp=(((uint64_t)hi<<32)|lo)*1000000000ull+ns;
    if(!presented_count)first_ns=stamp;
    last_ns=stamp;
    presented_count++;
    printf("presented %u ns=%llu refresh=%u seq=%u:%u flags=%x\n",presented_count,
            (unsigned long long)stamp,refresh,seqhi,seqlo,flags);
    wp_presentation_feedback_destroy(f);
}
static void discarded(void *d, struct wp_presentation_feedback *f) {
    discarded_count++;
    wp_presentation_feedback_destroy(f);
}
static const struct wp_presentation_feedback_listener feedback={sync_output,presented,discarded};

#ifdef NG_INPUT_QA
#include "input-latency.h"
#endif
static void global(void *data, struct wl_registry *registry, uint32_t name,
                   const char *interface, uint32_t version)
{
#ifdef NG_INPUT_QA
    if (!strcmp(interface,"wl_seat"))
        wl_seat_add_listener(wl_registry_bind(registry,name,&wl_seat_interface,1),&seats,NULL);
#endif
    if (!strcmp(interface, "wl_compositor"))
        compositor = wl_registry_bind(registry, name, &wl_compositor_interface, 1);
    else if (!strcmp(interface, "zwp_linux_dmabuf_v1") && version >= 2)
        dmabuf = wl_registry_bind(registry, name, &zwp_linux_dmabuf_v1_interface, 2);
    else if (!strcmp(interface, "wp_presentation"))
        presentation=wl_registry_bind(registry,name,&wp_presentation_interface,1);
    else if (!strcmp(interface, "xdg_wm_base"))
        shell = wl_registry_bind(registry, name, &xdg_wm_base_interface, 1);
}
static void removed(void *data, struct wl_registry *registry, uint32_t name) {}
static void ping(void *data, struct xdg_wm_base *wm, uint32_t serial)
{
    xdg_wm_base_pong(wm, serial);
}
static void configure(void *data, struct xdg_surface *surface, uint32_t serial)
{
    xdg_surface_ack_configure(surface, serial);
    configured = 1;
}
static void toplevel_configure(void *data, struct xdg_toplevel *top, int32_t w,
                               int32_t h, struct wl_array *states) { if(fullscreen && w>0 && h>0){width=w;height=h;} }
static void close_window(void *data, struct xdg_toplevel *top) {}
static void drawn(void *data, struct wl_callback *cb, uint32_t time)
{
    frame_ready = 1;
    wl_callback_destroy(cb);
}

int main(int argc, char **argv)
{
    fullscreen=getenv("NG_WL_FULLSCREEN")!=NULL;
    static const struct wl_registry_listener registry_listener = {global, removed};
    static const struct xdg_wm_base_listener shell_listener = {ping};
    static const struct xdg_surface_listener surface_listener = {configure};
    static const struct xdg_toplevel_listener toplevel_listener = {toplevel_configure, close_window};
    static const struct wl_callback_listener frame_listener = {drawn};
    struct wl_display *display = wl_display_connect(NULL);
    if (!display) return 10;
    struct wl_registry *registry = wl_display_get_registry(display);
    wl_registry_add_listener(registry, &registry_listener, NULL);
    if (wl_display_roundtrip(display) < 0 || !compositor || !dmabuf || !shell) return 11;
    xdg_wm_base_add_listener(shell, &shell_listener, NULL);
    struct wl_surface *surface = wl_compositor_create_surface(compositor);
    struct xdg_surface *xdg = xdg_wm_base_get_xdg_surface(shell, surface);
    xdg_surface_add_listener(xdg, &surface_listener, NULL);
    struct xdg_toplevel *top = xdg_surface_get_toplevel(xdg);
    xdg_toplevel_add_listener(top, &toplevel_listener, NULL);
    xdg_toplevel_set_title(top, "NG Wayland EGL");
    xdg_toplevel_set_app_id(top, "asl-dmabuf-pattern");
    if(fullscreen)xdg_toplevel_set_fullscreen(top,NULL);
    wl_surface_commit(surface);
    while (!configured)
        if (wl_display_dispatch(display) < 0) return 12;

    if(fullscreen){
        struct wl_region *opaque=wl_compositor_create_region(compositor);
        wl_region_add(opaque,0,0,width,height);
        wl_surface_set_opaque_region(surface,opaque);
        wl_region_destroy(opaque);
    }
    EGLDisplay egl=eglGetPlatformDisplay(EGL_PLATFORM_WAYLAND_KHR,display,NULL);
    if(!eglInitialize(egl,NULL,NULL)){fprintf(stderr,"eglInitialize %x\n",eglGetError());return 20;}
    const EGLint cf[]={EGL_SURFACE_TYPE,EGL_WINDOW_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES2_BIT,EGL_RED_SIZE,8,EGL_NONE};
    const EGLint ca[]={EGL_CONTEXT_CLIENT_VERSION,2,EGL_NONE};
    EGLConfig config; EGLint n;
    if(!eglChooseConfig(egl,cf,&config,1,&n)||!n)return 21;
    struct wl_egl_window *window=wl_egl_window_create(surface,width,height);
    EGLSurface es=eglCreateWindowSurface(egl,config,(EGLNativeWindowType)window,NULL);
    EGLContext context=eglCreateContext(egl,config,EGL_NO_CONTEXT,ca);
    if(!eglMakeCurrent(egl,es,es,context)){fprintf(stderr,"eglMakeCurrent %x\n",eglGetError());return 22;}
    printf("renderer=%s\n",glGetString(GL_RENDERER));
    printf("size=%dx%d fullscreen=%d\n",width,height,fullscreen);
#ifdef NG_INPUT_QA
    pthread_t sender;
    if(pthread_create(&sender,NULL,inject,NULL))return 30;
    const unsigned total=1200;
#else
    const unsigned total=120;
#endif
    for(unsigned i=0;i<total;i++){
        if(presentation)wp_presentation_feedback_add_listener(wp_presentation_feedback(presentation,surface),&feedback,NULL);
        frame_ready=0;
        wl_callback_add_listener(wl_surface_frame(surface),&frame_listener,NULL);
#ifdef NG_INPUT_QA
        while(painted<key_count){
            unsigned j=painted++;
            fprintf(stderr,"INPUT %u %u %llu %llu %llu\n",j,i+1,(unsigned long long)sent[j],
                    (unsigned long long)received[j],(unsigned long long)boot_ns());
        }
        glClearColor(painted%2 ? .1f : .8f,.3f,.9f,1);
#else
        glClearColor(i%2 ? .1f : .8f,.3f,.9f,1);
#endif
        glClear(GL_COLOR_BUFFER_BIT);
        if(!eglSwapBuffers(egl,es)){fprintf(stderr,"swap %u %x\n",i,eglGetError());return 23;}
        while(!frame_ready)if(wl_display_dispatch(display)<0)return 24;
    }
#ifdef NG_INPUT_QA
    pthread_join(sender,NULL);
    if(painted!=80)return 31;
#endif
    printf("PASS %u swaps and frame callbacks\n",total);
    fflush(stdout);
    for(unsigned i=0;i<20 && presented_count+discarded_count<total;i++){
        usleep(10000);
        if(wl_display_roundtrip(display)<0)break;
    }
    printf("presentation=%u discarded=%u unresolved=%u fps=%.2f\n",presented_count,discarded_count,
      total-presented_count-discarded_count,
      last_ns>first_ns?(presented_count-1)*1e9/(last_ns-first_ns):0.0);
    eglDestroySurface(egl,es);
    eglDestroyContext(egl,context);
    eglTerminate(egl);
    wl_egl_window_destroy(window);
    wl_display_disconnect(display);
    return 0;
}






