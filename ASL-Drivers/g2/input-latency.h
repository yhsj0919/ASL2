#include <pthread.h>
#include <time.h>
#include <stdatomic.h>
static uint64_t sent[80], received[80];
static atomic_uint sent_count;
static unsigned key_count, painted;
static uint64_t boot_ns(void) {
    struct timespec ts;
    clock_gettime(CLOCK_BOOTTIME, &ts);
    return (uint64_t)ts.tv_sec*1000000000ull + ts.tv_nsec;
}
static void *inject(void *unused) {
    usleep(400000);
    for (unsigned i=0; i<80; ++i) {
        usleep(90000 + (i*7907)%24000);
        sent[i]=boot_ns();
        atomic_store(&sent_count,i+1);
        if(write(STDIN_FILENO,"key 30\n",7)!=7){perror("test-input"); break;}
    }
    return NULL;
}
static void keymap(void *d,struct wl_keyboard *k,uint32_t f,int fd,uint32_t sz){close(fd);}
static void enter(void *d,struct wl_keyboard *k,uint32_t s,struct wl_surface *w,struct wl_array *a){}
static void leave(void *d,struct wl_keyboard *k,uint32_t s,struct wl_surface *w){}
static void mods(void *d,struct wl_keyboard *k,uint32_t s,uint32_t a,uint32_t b,uint32_t c,uint32_t g){}
static void key(void *d,struct wl_keyboard *k,uint32_t s,uint32_t t,uint32_t code,uint32_t down){
    if(code==30 && down && key_count<atomic_load(&sent_count))received[key_count++]=boot_ns();
}
static const struct wl_keyboard_listener keys={keymap,enter,leave,key,mods};
static void capabilities(void *d,struct wl_seat *seat,uint32_t caps){
    static struct wl_keyboard *kbd;
    if(!kbd && (caps & WL_SEAT_CAPABILITY_KEYBOARD)){
        kbd=wl_seat_get_keyboard(seat);
        wl_keyboard_add_listener(kbd,&keys,NULL);
    }
}
static const struct wl_seat_listener seats={capabilities};

