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

static void global(void *data, struct wl_registry *registry, uint32_t name,
                   const char *interface, uint32_t version)
{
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

#include <GLES2/gl2ext.h>
#include <linux/dma-buf.h>
#include <sys/ioctl.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <poll.h>
#include <errno.h>

struct slot { int fd, busy; struct wl_buffer *buffer; GLuint color, fbo; };
static void release_slot(void *data, struct wl_buffer *buffer) {
    ((struct slot *)data)->busy=0;
}
static const struct wl_buffer_listener releases={release_slot};

static int allocate_slot(int socket_fd, int width, int height, int stride) {
    struct {
        uint32_t magic, version, op, width, height, format, stride, offset;
        uint64_t size, id, modifier;
    } request={0x42444444,1,1,width,height,0x34324241,stride,0,(uint64_t)stride*height,0,0};
    if(send(socket_fd,&request,sizeof(request),MSG_NOSIGNAL)!=sizeof(request))return -1;
    struct {uint32_t magic,status;uint64_t id,size;} reply;
    union {struct cmsghdr align;char bytes[CMSG_SPACE(sizeof(int))];} control;
    struct iovec iov={&reply,sizeof(reply)};
    struct msghdr msg={.msg_iov=&iov,.msg_iovlen=1,.msg_control=control.bytes,.msg_controllen=sizeof(control.bytes)};
    if(recvmsg(socket_fd,&msg,MSG_CMSG_CLOEXEC)!=sizeof(reply))return -1;
    struct cmsghdr *c=CMSG_FIRSTHDR(&msg);
    if(reply.magic!=0x42444444 || reply.status || (msg.msg_flags&MSG_CTRUNC) || !c ||
            c->cmsg_level!=SOL_SOCKET || c->cmsg_type!=SCM_RIGHTS || c->cmsg_len!=CMSG_LEN(sizeof(int)))return -1;
    int fd;
    memcpy(&fd,CMSG_DATA(c),sizeof(fd));
    return fd;
}

static int wait_consumer(int fd) {
    struct dma_buf_export_sync_file request={.flags=DMA_BUF_SYNC_WRITE,.fd=-1};
    if(ioctl(fd,DMA_BUF_IOCTL_EXPORT_SYNC_FILE,&request)<0)return -1;
    struct pollfd fence={.fd=request.fd,.events=POLLIN};
    int status;
    do {status=poll(&fence,1,3000);} while(status<0 && errno==EINTR);
    close(request.fd);
    return status==1 && (fence.revents&POLLIN) ? 0 : -1;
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
    EGLDisplay egl=eglGetPlatformDisplay(EGL_PLATFORM_SURFACELESS_MESA,EGL_DEFAULT_DISPLAY,NULL);
    if(!eglInitialize(egl,NULL,NULL))return 20;
    const EGLint ca[]={EGL_CONTEXT_CLIENT_VERSION,2,EGL_NONE};
    EGLContext context=eglCreateContext(egl,EGL_NO_CONFIG_KHR,EGL_NO_CONTEXT,ca);
    if(!eglMakeCurrent(egl,EGL_NO_SURFACE,EGL_NO_SURFACE,context))return 22;
    PFNGLEGLIMAGETARGETRENDERBUFFERSTORAGEOESPROC bind_image=
        (void*)eglGetProcAddress("glEGLImageTargetRenderbufferStorageOES");
    if(!bind_image)return 25;
    printf("renderer=%s size=%dx%d fullscreen=%d\n",glGetString(GL_RENDERER),width,height,fullscreen);
    struct sockaddr_un address={.sun_family=AF_UNIX};
    const char *runtime=getenv("XDG_RUNTIME_DIR");
    if(!runtime || snprintf(address.sun_path,sizeof(address.sun_path),"%s/droiddeck-display-buffers",runtime)>=(int)sizeof(address.sun_path))return 26;
    int peer=socket(AF_UNIX,SOCK_SEQPACKET|SOCK_CLOEXEC,0);
    if(peer<0 || connect(peer,(void*)&address,sizeof(address))<0){perror("display buffer socket");return 27;}
    struct slot slots[3]={0};
    int stride=0;
    for(int i=0;i<3;i++){
        struct slot *s=&slots[i];
        if(!stride){
            for(int a=1;a<=256;a*=2){
                int candidate=((width+a-1)/a)*a*4;
                s->fd=allocate_slot(peer,width,height,candidate);
                if(s->fd>=0){stride=candidate;break;}
            }
        } else s->fd=allocate_slot(peer,width,height,stride);
        if(!stride || s->fd<0){fprintf(stderr,"host denied gralloc allocation\n");return 28;}
        EGLAttrib attrs[]={EGL_WIDTH,width,EGL_HEIGHT,height,EGL_LINUX_DRM_FOURCC_EXT,0x34324241,
            EGL_DMA_BUF_PLANE0_FD_EXT,s->fd,EGL_DMA_BUF_PLANE0_OFFSET_EXT,0,EGL_DMA_BUF_PLANE0_PITCH_EXT,stride,EGL_NONE};
        EGLImage image=eglCreateImage(egl,EGL_NO_CONTEXT,EGL_LINUX_DMA_BUF_EXT,NULL,attrs);
        if(image==EGL_NO_IMAGE){fprintf(stderr,"EGL DMA-BUF import: %x\n",eglGetError());return 29;}
        glGenRenderbuffers(1,&s->color);glBindRenderbuffer(GL_RENDERBUFFER,s->color);
        bind_image(GL_RENDERBUFFER,image);
        glGenFramebuffers(1,&s->fbo);glBindFramebuffer(GL_FRAMEBUFFER,s->fbo);
        glFramebufferRenderbuffer(GL_FRAMEBUFFER,GL_COLOR_ATTACHMENT0,GL_RENDERBUFFER,s->color);
        if(glCheckFramebufferStatus(GL_FRAMEBUFFER)!=GL_FRAMEBUFFER_COMPLETE){fprintf(stderr,"gralloc FBO incomplete, GL error %x\n",glGetError());return 30;}
        eglDestroyImage(egl,image);
        struct zwp_linux_buffer_params_v1 *params=zwp_linux_dmabuf_v1_create_params(dmabuf);
        zwp_linux_buffer_params_v1_add(params,s->fd,0,0,stride,0,0);
        s->buffer=zwp_linux_buffer_params_v1_create_immed(params,width,height,0x34324241,0);
        zwp_linux_buffer_params_v1_destroy(params);
        wl_buffer_add_listener(s->buffer,&releases,s);
    }
    unsigned reuse=0;
    for(unsigned i=0;i<120;i++){
        struct slot *s=&slots[i%3];
        while(s->busy)if(wl_display_dispatch(display)<0)return 31;
        if(i>=3){
            if(wait_consumer(s->fd)){fprintf(stderr,"consumer fence unavailable or unsignaled at frame %u\n",i);return 32;}
            reuse++;
        }
        glBindFramebuffer(GL_FRAMEBUFFER,s->fbo);glViewport(0,0,width,height);
        glClearColor(i%2?.1f:.8f,.3f,.9f,1);glClear(GL_COLOR_BUFFER_BIT);glFinish();
        if(glGetError()!=GL_NO_ERROR)return 33;
        frame_ready=0;
        if(presentation)wp_presentation_feedback_add_listener(wp_presentation_feedback(presentation,surface),&feedback,NULL);
        wl_callback_add_listener(wl_surface_frame(surface),&frame_listener,NULL);
        wl_surface_attach(surface,s->buffer,0,0);s->busy=1;
        wl_surface_damage(surface,0,0,width,height);wl_surface_commit(surface);
        while(!frame_ready)if(wl_display_dispatch(display)<0)return 34;
    }
    for(unsigned i=0;i<20 && presented_count+discarded_count<120;i++){
        usleep(10000);
        if(wl_display_roundtrip(display)<0)break;
    }
    printf("consumer_waits=%u presentation=%u discarded=%u unresolved=%u fps=%.2f\n",reuse,
        presented_count,discarded_count,120-presented_count-discarded_count,
        last_ns>first_ns?(presented_count-1)*1e9/(last_ns-first_ns):0.0);
    wl_display_disconnect(display);
    close(peer);
    return 0;
}


