#include <poll.h>
#include <string.h>
#include <stdio.h>
#include <fcntl.h>
#include <unistd.h>
#include <gbm.h>
#include <EGL/egl.h>
#include <EGL/eglext.h>
#include <GLES2/gl2.h>
int main(void) {
    EGLDisplay d=eglGetPlatformDisplay(EGL_PLATFORM_SURFACELESS_MESA,EGL_DEFAULT_DISPLAY,NULL);
    if(!eglInitialize(d,NULL,NULL)){printf("eglInitialize 0x%x\n",eglGetError());return 1;}
    EGLConfig config; EGLint count;
    const EGLint cfg[]={EGL_SURFACE_TYPE,EGL_PBUFFER_BIT,EGL_RENDERABLE_TYPE,EGL_OPENGL_ES2_BIT,EGL_RED_SIZE,8,EGL_NONE};
    const EGLint ctx[]={EGL_CONTEXT_CLIENT_VERSION,2,EGL_NONE};
    const EGLint size[]={EGL_WIDTH,16,EGL_HEIGHT,16,EGL_NONE};
    if(!eglChooseConfig(d,cfg,&config,1,&count)||!count)return 2;
    EGLContext c=eglCreateContext(d,config,EGL_NO_CONTEXT,ctx);
    EGLSurface s=eglCreatePbufferSurface(d,config,size);
    if(!eglMakeCurrent(d,s,s,c))return 3;
    unsigned char pixel[4]={0};
    glClearColor(1,0,0,1);glClear(GL_COLOR_BUFFER_BIT);
    glReadPixels(0,0,1,1,GL_RGBA,GL_UNSIGNED_BYTE,pixel);
    printf("renderer=%s pixel=%u,%u,%u,%u error=%x\n",glGetString(GL_RENDERER),pixel[0],pixel[1],pixel[2],pixel[3],glGetError());
    PFNEGLCREATESYNCKHRPROC create_sync=(void*)eglGetProcAddress("eglCreateSyncKHR");
    PFNEGLDUPNATIVEFENCEFDANDROIDPROC dup_fence=(void*)eglGetProcAddress("eglDupNativeFenceFDANDROID");
    PFNEGLDESTROYSYNCKHRPROC destroy_sync=(void*)eglGetProcAddress("eglDestroySyncKHR");
    int signaled=0;
    const char *extensions=eglQueryString(d,EGL_EXTENSIONS);
    if(extensions && strstr(extensions,"EGL_ANDROID_native_fence_sync") && create_sync && dup_fence && destroy_sync){
        glClear(GL_COLOR_BUFFER_BIT);
        EGLSyncKHR sync=create_sync(d,EGL_SYNC_NATIVE_FENCE_ANDROID,NULL);
        if(sync!=EGL_NO_SYNC_KHR){
            glFlush();
            int fence=dup_fence(d,sync);
            if(fence>=0){
                struct pollfd wait={.fd=fence,.events=POLLIN};
                signaled=poll(&wait,1,3000)==1 && (wait.revents&POLLIN);
                close(fence);
            }
            destroy_sync(d,sync);
        }
    }
    printf("EGL GPU native fence signaled=%d\n",signaled);
    int fd=open("/dev/mali0",O_RDWR|O_CLOEXEC);
    if(fd<0){perror("open mali0");return 4;}
    struct gbm_device *gbm=gbm_create_device(fd);
    if(!gbm){perror("gbm_create_device");return 5;}
    struct gbm_bo *bo=gbm_bo_create(gbm,64,64,GBM_FORMAT_XRGB8888,GBM_BO_USE_RENDERING|GBM_BO_USE_LINEAR);
    if(!bo){perror("gbm_bo_create");return 6;}
    int shared=gbm_bo_get_fd(bo);
    printf("gbm backend=%s export_fd=%d stride=%u\n",gbm_device_get_backend_name(gbm),shared,gbm_bo_get_stride(bo));
    if(shared<0)return 7;
    struct gbm_import_fd_data data={.fd=shared,.width=64,.height=64,.stride=gbm_bo_get_stride(bo),.format=GBM_FORMAT_XRGB8888};
    struct gbm_bo *imported=gbm_bo_import(gbm,GBM_BO_IMPORT_FD,&data,GBM_BO_USE_RENDERING);
    if(!imported){perror("gbm_bo_import");return 8;}
    puts("PASS GBM DMA-BUF import");
    gbm_bo_destroy(imported); close(shared); gbm_bo_destroy(bo); gbm_device_destroy(gbm);close(fd);
    return pixel[0]==255 && !pixel[1] && !pixel[2]?0:9;
}

