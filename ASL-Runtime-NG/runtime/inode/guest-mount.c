/* Optional private guest mount view for native filesystem workers. The
 * kernel must first give the thread a real private fs_struct (cwd, umask).
 * No host mount is attempted. Only a self-bind of the guest root and
 * non-propagating root changes are supported. Never grant user/pid/net NS. */
#ifndef NG_SCOPED_ABI
#include <sys/mount.h>
#include <sched.h>
/* Shared only by tasks inheriting a pinned OCI root. The supervisor
 * handles creation, inheritance and exit on its single wait loop. */
struct ng_listener {ino_t inode; unsigned port,seen; struct ng_listener *next;};
struct ng_bridge {
    struct ng_listener *listeners;
    unsigned server_mode,declared,binds_cap,binds6_cap,peers_cap,peers6_cap;
    unsigned refs, nvol, nbind, npeers;
    int writable_image, live_dir[8];
    unsigned network_count, dns_port, nsubnets,n6;
    unsigned nbind6, nprefix6;
    struct {unsigned char ip[16];unsigned bits;} prefixes6[64];
    struct {unsigned char ip[16];unsigned short guest,host,any,local,self;} *binds6;
    struct {unsigned char ip[16];unsigned short guest,host;} *peers6;
    struct {unsigned base,mask;} subnets[64];
    struct { int pin, number; } pts[32];
    pid_t leader;
    unsigned shm_seq;
    struct { int key, id, fd; size_t size; } shm[16];
    struct { int fd; char target[128]; } volumes[16];
    struct { unsigned ip; unsigned short guest,host; } *binds;
    struct { unsigned ip,dest; unsigned short guest,host; } *peers;
    char hosts[4096];
};
static int ng_bridge_volume(struct ng_bridge *b,char *path) {
    if(!b) return -1;
    for(unsigned i=0;i<b->nvol;i++) {
        size_t n=strlen(b->volumes[i].target);
        if(!strncmp(path,b->volumes[i].target,n) && (!path[n] || path[n]=='/')) {
            memmove(path,path+n,strlen(path+n)+1);
            if(!*path) strcpy(path,"/");
            return b->volumes[i].fd;
        }
    }
    return -1;
}
struct ng_guest_mount {
    int anchor;         /* pinned directory, stored as fd+1 */
    int root_bind;
    int changing;
    int no_propagation;
    int rooted;
    struct ng_bridge *bridge;
};
static int ng_mount_enabled;

static void ng_mount_release(struct ng_guest_mount *view) {
    if(view->anchor) close(view->anchor-1);
    struct ng_bridge *b=view->bridge;
    if(b && !--b->refs) {
        for(unsigned i=0;i<b->nvol;i++) close(b->volumes[i].fd);
        for(unsigned i=0;i<16;i++) if(b->shm[i].id) close(b->shm[i].fd);
        for(unsigned i=0;i<32;i++) if(b->pts[i].pin) close(b->pts[i].pin-1);
        for(unsigned i=0;i<b->network_count;i++) close(b->live_dir[i]);
        while(b->listeners){struct ng_listener *next=b->listeners->next;free(b->listeners);b->listeners=next;}
        free(b->binds);free(b->binds6);free(b->peers);free(b->peers6);
        free(b);
    }
    if(view->root_bind) close(view->root_bind-1);
    memset(view,0,sizeof(*view));
}
static int ng_mount_inherit(struct ng_guest_mount *to,const struct ng_guest_mount *from) {
    if(!from->anchor) return 0;
    int anchor=fcntl(from->anchor-1,F_DUPFD_CLOEXEC,3);
    if(anchor<0) return -1;
    *to=*from;
    to->changing=0;
    to->anchor=anchor+1;
    if(from->root_bind) {
        int bind_fd=fcntl(from->root_bind-1,F_DUPFD_CLOEXEC,3);
        if(bind_fd<0) {close(anchor);memset(to,0,sizeof(*to));return -1;}
        to->root_bind=bind_fd+1;
    }
    if(to->bridge) to->bridge->refs++;
    return 0;
}
static void ng_mount_start(struct ng_guest_mount *view,struct user_pt_regs *regs) {
    unsigned long requested=regs->regs[0];
    if(!ng_mount_enabled || geteuid() || view->anchor ||
       (requested!=CLONE_NEWNS && requested!=(CLONE_NEWNS|CLONE_FS))) return;
    int fd=ng_store_open(AT_FDCWD,g_ddnatv_root,O_RDONLY|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
    if(fd<0) return;
    view->anchor=fd+1;
    view->changing=1;
    regs->regs[0]=CLONE_FS;
}
static void ng_mount_started(struct ng_guest_mount *view,long result) {
    view->changing=0;
    if(result) ng_mount_release(view);
}

/* Work down from a pinned parent without following links or consulting
 * the supervisor's cwd. Unsupported links fail closed rather than resolving
 * an absolute target against Android or another guest's root. */
static int ng_dir_beneath(int anchor,const char *path) {
    int here=fcntl(anchor,F_DUPFD_CLOEXEC,3);
    if(here<0) return -1;
    while(*path) {
        if(*path=='/') {path++;continue;}
        size_t n=strcspn(path,"/");
        if(n==1 && *path=='.') {path++;continue;}
        if(n==2 && !memcmp(path,"..",2)) {errno=EXDEV;return ng_finish(here,-1);}
        if(n>NAME_MAX) {errno=ENAMETOOLONG;return ng_finish(here,-1);}
        char item[NAME_MAX+1];
        memcpy(item,path,n);item[n]=0;
        int next=ng_store_open(here,item,O_DIRECTORY|O_RDONLY|O_CLOEXEC|O_NOFOLLOW);
        if(next<0) return ng_finish(here,-1);
        close(here);here=next;path+=n;
    }
    return here;
}
static int ng_mount_op(struct ng_guest_mount *view,pid_t tid,int op,
                       uintptr_t source,uintptr_t dest,unsigned long flags) {
    if(ng_mount_enabled && view && !view->rooted) {
        int result=ng_domain_binding(tid,op,source,dest,flags);
        if(result!=-2) return result;
    }
    if(!view || !view->anchor || view->changing || geteuid()) {errno=EPERM;return -1;}
    char target[PATH_MAX];
    if(ng_string(tid,op==SYS_mount?dest:source,target,sizeof(target))) return -1;
    if(op==SYS_chroot) {
        if(view->rooted || !view->no_propagation || target[0]!='/') {errno=EPERM;return -1;}
        int fd=ng_dir_beneath(view->anchor-1,target);
        if(fd<0) return -1;
        close(view->anchor-1);
        view->anchor=fd+1;
        view->rooted=1;
        return 0;
    }
    if(view->rooted || strcmp(target,"/")) {errno=EPERM;return -1;}
    if(op==SYS_umount2) {
        if(!view->root_bind || (dest&~MNT_DETACH)) {errno=EINVAL;return -1;}
        close(view->root_bind-1);
        view->root_bind=0;
        return 0;
    }
    unsigned long operation=flags&~(unsigned long)MS_REC;
    if(operation==MS_BIND) {
        char from[PATH_MAX];
        if(ng_string(tid,source,from,sizeof(from))) return -1;
        if(strcmp(from,"/") || view->root_bind) {errno=EPERM;return -1;}
        int fd=fcntl(view->anchor-1,F_DUPFD_CLOEXEC,3);
        if(fd<0) return -1;
        view->root_bind=fd+1;
        return 0;
    }
    if(operation!=MS_SLAVE && operation!=MS_PRIVATE) {errno=EOPNOTSUPP;return -1;}
    view->no_propagation=1;
    return 0;
}
static int ng_mount_location(int fd,char out[PATH_MAX]) {
    char descriptor[64];
    snprintf(descriptor,sizeof(descriptor),"/proc/self/fd/%d",fd);
    long length=ng_host_call(SYS_readlinkat,AT_FDCWD,descriptor,out,PATH_MAX-1,0);
    if(length<=0 || length>=PATH_MAX-1) {errno=ENOENT;return -1;}
    out[length]=0;
    if(out[0]!='/') {errno=ENOTDIR;return -1;}
    return 0;
}
/* Relative lookups must stay on the volume that contains cwd/dirfd.
 * ng_mount_parent revalidates the live descriptor before the operation. */
static int ng_volume_at(struct ng_bridge *b,pid_t tid,int dir,char *path) {
    if(!b || !b->nvol || !*path) return -1;
    if(*path=='/') return ng_bridge_volume(b,path);
    int fd=ng_child_fd(tid,dir,1);
    if(fd<0) return -1;
    char here[PATH_MAX],base[PATH_MAX];
    int ok=!ng_mount_location(fd,here);
    close(fd);
    if(ok) for(unsigned i=0;i<b->nvol;i++) {
        if(ng_mount_location(b->volumes[i].fd,base)) continue;
        size_t n=strlen(base);
        if(!strncmp(here,base,n) && (!here[n] || here[n]=='/')) return b->volumes[i].fd;
    }
    return -1;
}
/* Walk read-only image links with guest-root semantics. Never pass an
 * absolute link target to the Android path walker. Re-open each directory
 * with O_NOFOLLOW. The final component is still checked by ng_mount_parent. */
static int ng_image_resolve(int root,char *path,int follow,struct ng_bridge *b) {
    if(*path!='/') return 0;
    char rest[PATH_MAX],prefix[PATH_MAX]="/",link[PATH_MAX],next[PATH_MAX];
    strcpy(rest,path);
    unsigned links=0;
    for(;;) {
        char *part=rest+strspn(rest,"/");
        if(!*part) break;
        char *tail=part+strcspn(part,"/");
        int more=*tail!=0;
        if(more) *tail++=0;
        if(strlen(part)>NAME_MAX) {errno=ENAMETOOLONG;return -1;}
        if(!strcmp(part,"..")) {
            char *prev=strrchr(prefix,'/');
            if(prev==prefix) prefix[1]=0;else *prev=0;
        } else if(strcmp(part,".")) {
            if(follow || more) {
                int dir=ng_dir_beneath(root,prefix);
                if(dir<0) return -1;
                ssize_t n=ng_host_call(SYS_readlinkat,dir,part,link,sizeof(link)-1,0);
                int saved=errno;
                close(dir);
                if(n>=0) {
                    if(++links>40) {errno=ELOOP;return -1;}
                    if(n>=sizeof(link)-1) {errno=ENAMETOOLONG;return -1;}
                    link[n]=0;
                    /* NG stores guest-absolute links with the outer space
                     * prefix. Rebase their original spelling into the image. */
                    if(g_ddnatv_root_len && n>=g_ddnatv_root_len &&
                       !strncmp(link,g_ddnatv_root,g_ddnatv_root_len) &&
                       (!link[g_ddnatv_root_len] || link[g_ddnatv_root_len]=='/')) {
                        memmove(link,link+g_ddnatv_root_len,n-g_ddnatv_root_len+1);
                        if(!*link) strcpy(link,"/");
                    }
                    if(!strncmp(link,".ng-ref-",8)) {
                        if(more) {errno=ENOTDIR;return -1;}
                    } else {
                        if(link[0]=='/') prefix[1]=0;
                        if(snprintf(next,sizeof(next),"%s%s%s",link,more?"/":"",tail)>=(int)sizeof(next))
                            {errno=ENAMETOOLONG;return -1;}
                        strcpy(rest,next);
                        continue;
                    }
                } else if(saved!=EINVAL && saved!=ENOENT) {errno=saved;return -1;}
            }
            if(strlen(prefix)+strlen(part)+2>sizeof(prefix)) {errno=ENAMETOOLONG;return -1;}
            if(prefix[1]) strcat(prefix,"/");
            strcat(prefix,part);
        }
        if(b && more) for(unsigned j=0;j<b->nvol;j++) {
            if(!strcmp(prefix,b->volumes[j].target)) {
                if(snprintf(path,PATH_MAX,"%s/%s",prefix,tail)>=PATH_MAX){errno=ENAMETOOLONG;return -1;}
                return 0;
            }
        }
        memmove(rest,tail,strlen(tail)+1);
    }
    strcpy(path,prefix);
    return 0;
}
static int ng_mount_parent(int root,pid_t tid,int dir,char *path,int nofollow) {
    int base=root;
    char base_path[PATH_MAX], target[PATH_MAX];
    if(*path!='/') {
        base=ng_child_fd(tid,dir,1);
        if(base<0) return -1;
        if(ng_mount_location(root,base_path) || ng_mount_location(base,target))
            return ng_finish(base,-1);
        size_t n=strlen(base_path);
        if(strncmp(base_path,target,n) || (target[n] && target[n]!='/')) {
            errno=EXDEV;return ng_finish(base,-1);
        }
    }
    char *last=strrchr(path,'/');
    int parent;
    if(last) {
        *last=0;
        parent=ng_dir_beneath(base,path);
        memmove(path,last+1,strlen(last+1)+1);
        if(!*path) strcpy(path,".");
    } else parent=fcntl(base,F_DUPFD_CLOEXEC,3);
    if(base!=root) ng_finish(base,parent);
    if(parent<0) return -1;
    if(!strcmp(path,"..")) {errno=EXDEV;return ng_finish(parent,-1);}
    struct stat st;
    if(!nofollow && !ng_host_call(SYS_newfstatat,parent,path,&st,AT_SYMLINK_NOFOLLOW,0) && S_ISLNK(st.st_mode)) {
        errno=ELOOP;return ng_finish(parent,-1);
    }
    return parent;
}
static int ng_mount_child(int root,pid_t tid,int dir,char *path) {
    return ng_mount_parent(root,tid,dir,path,0);
}
#endif
