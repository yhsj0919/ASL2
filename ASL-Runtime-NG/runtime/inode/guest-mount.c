/* Optional private guest mount view for native filesystem workers. The
 * kernel must first give the thread a real private fs_struct (cwd, umask).
 * No host mount is attempted. Only a self-bind of the guest root and
 * non-propagating root changes are supported. Never grant user/pid/net NS. */
#ifndef NG_SCOPED_ABI
#include <sys/mount.h>
#include <sched.h>
/* Shared only by tasks inheriting a pinned OCI root. The supervisor
 * handles creation, inheritance and exit on its single wait loop. */
struct ng_cursor { struct ng_cursor *next; int fd; };
struct ng_ram_attr { struct ng_ram_attr *next; size_t size; char name[256]; char data[]; };
struct ng_ram_file { struct ng_ram_attr *attrs; struct ng_cursor *cursors; struct ng_ram_file *next; int fd; uid_t uid; gid_t gid; mode_t mode; int directory; char *link; char name[PATH_MAX]; };
static void ng_ram_free(struct ng_ram_file *f){
    while(f){struct ng_ram_file *next=f->next;while(f->cursors){struct ng_cursor *c=f->cursors;f->cursors=c->next;close(c->fd);free(c);}
        while(f->attrs){struct ng_ram_attr *v=f->attrs;f->attrs=v->next;free(v);}
        close(f->fd);free(f->link);free(f);f=next;}
}
struct ng_listener {ino_t inode; unsigned port,seen; struct ng_listener *next;};
struct ng_bridge {
    int nested,mount_admin,has_ram,can_setfcap;
    unsigned ngroups,groups[32];
    struct ng_listener *listeners;
    unsigned server_mode,declared,binds_cap,binds6_cap,peers_cap,peers6_cap;
    unsigned refs, nvol, nbind, npeers;
    int writable_image, build_step, live_dir[8];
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
    struct { int fd,readonly,dynamic,peer,master; unsigned event; uint64_t quota,inodes; uid_t uid; gid_t gid; mode_t mode; char kind; struct ng_ram_file *files; char target[128]; } volumes[16];
    struct { unsigned ip; unsigned short guest,host; } *binds;
    struct { unsigned ip,dest; unsigned short guest,host; } *peers;
    char hosts[4096];
};
static int ng_readonly_volume(struct ng_bridge *b,int fd){
    if(b && fd>=0)for(unsigned i=0;i<b->nvol;i++)
        if(b->volumes[i].fd==fd)return b->volumes[i].readonly;
    return 0;
}
static int ng_deepest_mount(struct ng_bridge *b,const char *path){
    if(b)for(unsigned i=0;i<b->nvol;i++){
        size_t n=strlen(b->volumes[i].target);
        if(!strncmp(path,b->volumes[i].target,n)&&(!path[n]||path[n]=='/'))return (int)i;
    }
    return -1;
}
static int ng_bridge_volume(struct ng_bridge *b,char *path) {
    if(!b) return -1;
    for(unsigned i=0;i<b->nvol;i++) {
        size_t n=strlen(b->volumes[i].target);
        if(!strncmp(path,b->volumes[i].target,n) && (!path[n] || path[n]=='/')) {
            if(b->volumes[i].kind)return -1;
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
        for(unsigned i=0;i<b->nvol;i++){if(b->volumes[i].fd>=0)close(b->volumes[i].fd);ng_ram_free(b->volumes[i].files);}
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
// Private to the supervised engine tree. A VFS snapshot is pinned until
// detach. Never create a link at the target or make a host mount.
/* Restricted Android builds deny global CPU counters. Report only the
 * requesting process's user/system ticks, not fabricated host totals. */
static int ng_engine_stat(pid_t tid) {
    char path[64],buf[4096];
    snprintf(path,sizeof(path),"/proc/%d/status",tid);
    int pid=tid;
    for(int i=0;i<2;i++){
        int f=ng_host_call(SYS_openat,AT_FDCWD,path,O_RDONLY|O_CLOEXEC,0,0);
        if(f<0)return -1;
        long n=ng_host_call(SYS_read,f,buf,sizeof(buf)-1,0,0);
        ng_finish(f,n);
        if(n<=0)return -1;
        buf[n]=0;
        if(!i){
            char *id=strstr(buf,"\nTgid:");
            if(!id || sscanf(id+6,"%d",&pid)!=1){errno=EIO;return -1;}
            snprintf(path,sizeof(path),"/proc/%d/stat",pid);
        }
    }
    char *p=strrchr(buf,')');
    if(p)p+=1;
    for(int field=3;p && field<14;field++)p=strchr(p+1,' ');
    unsigned long long user,system;
    if(!p || sscanf(p,"%llu %llu",&user,&system)!=2){errno=EIO;return -1;}
    int n=snprintf(buf,sizeof(buf),"cpu  %llu 0 %llu 0 0 0 0 0 0 0\n",user,system);
    int fd=ng_host_call(SYS_memfd_create,"ng-engine-cpu",MFD_CLOEXEC|MFD_ALLOW_SEALING,0,0,0);
    if(fd<0)return -1;
    if(ng_host_call(SYS_write,fd,buf,n,0,0)!=n || lseek(fd,0,SEEK_SET)<0 ||
       fcntl(fd,F_ADD_SEALS,F_SEAL_WRITE|F_SEAL_SHRINK|F_SEAL_GROW|F_SEAL_SEAL)<0)return ng_finish(fd,-1);
    return fd;
}
struct ng_snapshot {
    struct ng_snapshot *next;
    int fd, writable, single, secret, native_pin;
    struct ng_ram_file *files;
    char target[PATH_MAX];
    char source[PATH_MAX];
};
static struct ng_snapshot *ng_snapshots;
static void ng_snapshot_remove(struct ng_snapshot **at){
    struct ng_snapshot *v=*at;
    if(v->native_pin){
        ng_host_call(SYS_fremovexattr,v->native_pin-1,"user.ng.native.snapshot",0,0,0);
        close(v->native_pin-1);
    }
    *at=v->next;ng_ram_free(v->files);close(v->fd);free(v);
}
static int ng_mount_location(int fd,char out[PATH_MAX]);
#define NG_NATIVE_ROOT "/var/lib/asl-docker/ctr/io.containerd.snapshotter.v1.native/snapshots/"
static int ng_native_layer(const char *path,int subpath){
    const size_t n=sizeof(NG_NATIVE_ROOT)-1;
    if(strncmp(path,NG_NATIVE_ROOT,n))return 0;
    const char *id=path+n;
    size_t count=strspn(id,"0123456789");
    return count && count<=20 && (!id[count] || (subpath && id[count]=='/' && !strstr(id,"/..")));
}
static int ng_snapshot_mount(pid_t tid,int op,uintptr_t src,uintptr_t dst,unsigned long flags){
    char path[PATH_MAX],source[PATH_MAX];
    if(op!=SYS_mount && op!=SYS_umount2)return -2;
    if(ng_string(tid,op==SYS_mount?dst:src,path,sizeof(path)))return -1;
    const char *prefix="/var/lib/asl-docker/engine/tmp/buildkit-mount";
    const char *executor="/var/lib/asl-docker/engine/buildkit/executor/";
    const char *secretbase="/var/lib/asl-docker/engine/tmp/buildkit-secrets";
    int secret=!strncmp(path,secretbase,strlen(secretbase));
    if(secret)prefix=secretbase;
    const char *instance="/run/asl-docker/native.";
    char worker[128],scratch[128],secrets[128];
    if(!strncmp(path,instance,strlen(instance)) &&
       strspn(path+strlen(instance),"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789")==8 &&
       path[strlen(instance)+8]=='/'){
        int n=strlen(instance)+8;
        snprintf(worker,sizeof(worker),"%.*s/data/buildkit/executor/",n,path);
        snprintf(scratch,sizeof(scratch),"%.*s/data/tmp/buildkit-mount",n,path);
        snprintf(secrets,sizeof(secrets),"%.*s/data/tmp/buildkit-secrets",n,path);
        executor=worker;
        secret=!strncmp(path,secrets,strlen(secrets));
        prefix=secret?secrets:scratch;
    }
    int writable=!strncmp(path,executor,strlen(executor));
    const char *tmp="/var/lib/asl-docker/ctr/tmpmounts/containerd-mount";
    if(!strncmp(path,"/tmp/containerd-mount",21))tmp="/tmp/containerd-mount";
    int native_temp=!strncmp(path,tmp,strlen(tmp));
    const char *rootbase="/var/lib/asl-docker/engine/rootfs/native/";
    const char *id=NULL;
    if(!strncmp(path,rootbase,strlen(rootbase)))id=path+strlen(rootbase);
    const char *testbase="/run/asl-docker/native.";
    if(!strncmp(path,testbase,strlen(testbase))){
        const char *name=path+strlen(testbase);
        const char *sub="/data/rootfs/native/";
        if(strspn(name,"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789")==8 &&
           !strncmp(name+8,sub,strlen(sub)))id=name+8+strlen(sub);
    }
    /* Docker probes IPC cleanup even for a private, never-mounted shm.
     * Report a missing directory or an existing non-mount, never success. */
    if(op==SYS_umount2 && dst==MNT_DETACH){
        const char *containers="/var/lib/asl-docker/engine/containers/";
        const char *cid=NULL;
        if(!strncmp(path,containers,strlen(containers)))cid=path+strlen(containers);
        if(!strncmp(path,testbase,strlen(testbase))){
            const char *name=path+strlen(testbase),*sub="/data/containers/";
            if(strspn(name,"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789")==8 &&
               !strncmp(name+8,sub,strlen(sub)))cid=name+8+strlen(sub);
        }
        if(cid && strspn(cid,"0123456789abcdef")==64 && !strcmp(cid+64,"/mounts/shm")){
            int root=ng_store_open(AT_FDCWD,g_ddnatv_root,O_RDONLY|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
            if(root<0)return -1;
            int dir=ng_dir_beneath(root,path);
            ng_finish(root,dir);
            if(dir>=0){close(dir);errno=EINVAL;}
            return -1;
        }
    }
    if(id){
        if(strlen(id)!=64 || strspn(id,"0123456789abcdef")!=64)return -2;
        native_temp=1;
        writable=!(flags&MS_RDONLY);
    }else if(native_temp){
        const char *id=path+strlen(tmp);
        if(!*id || strlen(id)>20 || id[strspn(id,"0123456789")])return -2;
        writable=!(flags&MS_RDONLY);
    }else if(writable){
        const char *id=path+strlen(executor);
        size_t n=strspn(id,"0123456789abcdefghijklmnopqrstuvwxyz");
        if(!n || strcmp(id+n,"/rootfs"))return -2;
    }else{
        if(strncmp(path,prefix,strlen(prefix)))return -2;
        char *suffix=path+strlen(prefix);
        size_t digits=strspn(suffix,"0123456789");
        if(!digits || (suffix[digits] && (secret || strcmp(suffix+digits,"/file"))))return -2;
    }
    struct ng_snapshot **at=&ng_snapshots;
    while(*at && strcmp((*at)->target,path))at=&(*at)->next;
    if(op==SYS_umount2){
        if(!*at || (dst&~(unsigned long)MNT_DETACH)){errno=EINVAL;return -1;}
        ng_snapshot_remove(at);return 0;
    }
    if(*at){
        if((flags&~MS_REC)==(MS_REMOUNT|MS_RDONLY|MS_BIND)){(*at)->writable=0;return 0;}
        errno=EBUSY;return -1;
    }
    if(secret){
        if(flags!=(MS_NOEXEC|MS_NOSUID|MS_NODEV)||ng_string(tid,src,source,sizeof(source))||strcmp(source,"tmpfs"))return -2;
        int root=ng_store_open(AT_FDCWD,g_ddnatv_root,O_RDONLY|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
        if(root<0)return -1;
        int fd=ng_dir_beneath(root,path);
        ng_finish(root,fd);
        if(fd<0)return -1;
        struct ng_snapshot *v=calloc(1,sizeof(*v));
        if(!v)return ng_finish(fd,-1);
        v->fd=fd;v->secret=1;strcpy(v->target,path);
        v->next=ng_snapshots;ng_snapshots=v;
        return 0;
    }
    if((flags&~MS_REC)!=(writable?MS_BIND:(MS_BIND|MS_RDONLY)))return -2;
    if(ng_string(tid,src,source,sizeof(source)))return -1;
    if(native_temp && !ng_native_layer(source,0)){errno=EPERM;return -1;}
    const char *base="/var/lib/asl-docker/engine/vfs/dir/";
    if(!writable && !strncmp(source,"/proc/self/fd/",14) && source[14] && strlen(source+14)<10 &&
       !source[14+strspn(source+14,"0123456789")]){
        char ref[80],location[PATH_MAX];
        snprintf(ref,sizeof(ref),"/proc/%d/fd/%d",tid,atoi(source+14));
        int fd=ng_host_call(SYS_openat,AT_FDCWD,ref,O_PATH|O_CLOEXEC,0,0);
        if(fd<0)return -1;
        struct stat st;
        if(ng_mount_location(fd,location) || ng_host_call(SYS_fstat,fd,&st,0,0,0) || (!S_ISREG(st.st_mode)&&!S_ISDIR(st.st_mode))){
            errno=EINVAL;return ng_finish(fd,-1);
        }
        size_t len=strlen(g_ddnatv_root);
        if(len && g_ddnatv_root[len-1]=='/')len--;
        if(strncmp(location,g_ddnatv_root,len)||(strncmp(location+len,base,strlen(base)) && !ng_native_layer(location+len,1))){errno=EXDEV;return ng_finish(fd,-1);}
        struct ng_snapshot *v=calloc(1,sizeof(*v));
        if(!v)return ng_finish(fd,-1);
        v->fd=fd;v->single=S_ISREG(st.st_mode);
        strcpy(v->target,path);strcpy(v->source,location+len);
        v->next=ng_snapshots;ng_snapshots=v;return 0;
    }
    if(!ng_native_layer(source,0)){
        if(strncmp(source,base,strlen(base)))return -2;
        char *id=source+strlen(base);
        if(!*id || id[strspn(id,"0123456789abcdefghijklmnopqrstuvwxyz")])return -2;
    }
    int root=ng_store_open(AT_FDCWD,g_ddnatv_root,O_RDONLY|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
    if(root<0)return -1;
    int target=ng_dir_beneath(root,path);
    if(target<0)return ng_finish(root,-1);
    int fd=ng_dir_beneath(root,source);
    ng_finish(root,fd);
    if(fd<0)return ng_finish(target,-1);
    struct ng_snapshot *v=calloc(1,sizeof(*v));
    if(!v){close(target);return ng_finish(fd,-1);}
    /* Dockerd and the containerd shim can have separate supervisors. */
    if(id){
        if(ng_host_call(SYS_fsetxattr,target,"user.ng.native.snapshot",source,strlen(source),0)){
            free(v);ng_finish(target,-1);return ng_finish(fd,-1);
        }
        v->native_pin=target+1;
    }else close(target);
    v->writable=writable;v->fd=fd;strcpy(v->source,source);strcpy(v->target,path);
    v->next=ng_snapshots;ng_snapshots=v;
    return 0;
}
static int ng_snapshot_path(pid_t tid,int dir,char *path,int write_access){
    if(!ng_snapshots)return 0;
    char ref[80],host[PATH_MAX];
    if(*path!='/'){
        if(!write_access)return 0;
        if(dir==AT_FDCWD)snprintf(ref,sizeof(ref),"/proc/%d/cwd",tid);
        else snprintf(ref,sizeof(ref),"/proc/%d/fd/%d",tid,dir);
        long n=ng_host_call(SYS_readlinkat,AT_FDCWD,ref,host,sizeof(host)-1,0);
        if(n<=0)return 0;
        host[n]=0;
    }
    for(struct ng_snapshot *v=ng_snapshots;v;v=v->next){
        if(v->secret)continue;
        if(*path!='/'){
            if(v->writable)continue;
            size_t n=strlen(g_ddnatv_root);
            if(strncmp(host,g_ddnatv_root,n))continue;
            const char *sub=host+n;
            if(n && g_ddnatv_root[n-1]=='/')sub--;
            size_t m=strlen(v->source);
            if(strncmp(sub,v->source,m)||(sub[m] && sub[m]!='/'))continue;
        }else{
            size_t n=strlen(v->target);
            if(strncmp(path,v->target,n)||(path[n]&&path[n]!='/'))continue;
            if(!write_access || v->writable){
                if(ng_mount_location(v->fd,host))return -1;
                size_t rootlen=strlen(g_ddnatv_root);
                if(rootlen && g_ddnatv_root[rootlen-1]=='/')rootlen--;
                if(strncmp(host,g_ddnatv_root,rootlen)||strcmp(host+rootlen,v->source)){
                    errno=ESTALE;return -1;
                }
                size_t m=strlen(v->source);
                if(m+strlen(path+n)>=PATH_MAX){errno=ENAMETOOLONG;return -1;}
                memmove(path+m,path+n,strlen(path+n)+1);memcpy(path,v->source,m);
                return 1;
            }
        }
        errno=EROFS;return -1;
    }
    return 0;
}
static int ng_executor_pin(pid_t tid,int fd){
    char ref[64],host[PATH_MAX];
    snprintf(ref,sizeof(ref),"/proc/%d/fd/%d",tid,fd);
    long len=ng_host_call(SYS_readlinkat,AT_FDCWD,ref,host,sizeof(host)-1,0);
    if(len<=0||len>=sizeof(host)-1)return 0;
    host[len]=0;
    size_t n=strlen(g_ddnatv_root);
    if(n && g_ddnatv_root[n-1]=='/')n--;
    if(strncmp(host,g_ddnatv_root,n))return 0;
    for(struct ng_snapshot *v=ng_snapshots;v;v=v->next){
        size_t m=strlen(v->source);
        if(v->writable && m && !strncmp(host+n,v->source,m) && host[n+m]=='/')return 1;
    }
    return 0;
}
static int ng_snapshot_fd(pid_t tid,int fd){
    char empty[1]={0};
    return ng_snapshot_path(tid,fd,empty,1)<0;
}
static int ng_mount_op(struct ng_guest_mount *view,pid_t tid,int op,
                       uintptr_t source,uintptr_t dest,unsigned long flags) {
    if(ng_mount_enabled && view && !view->rooted) {
        int snap=ng_snapshot_mount(tid,op,source,dest,flags);
        if(snap!=-2)return snap;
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
static int ng_volume_fd_readonly(struct ng_bridge *b,pid_t pid,int fd){
    if(!b)return 0;
    char ref[64],host[PATH_MAX],base[PATH_MAX];
    snprintf(ref,sizeof(ref),"/proc/%d/fd/%d",pid,fd);
    for(unsigned i=0;i<b->nvol;i++){
        if(!b->volumes[i].readonly || b->volumes[i].fd<0)continue;
        if(b->volumes[i].kind){
            struct stat a,z;
            if(!ng_host_call(SYS_fstat,b->volumes[i].fd,&a,0,0,0) &&
               !ng_host_call(SYS_newfstatat,AT_FDCWD,ref,&z,0,0) && a.st_dev==z.st_dev && a.st_ino==z.st_ino)return 1;
            continue;
        }
        long n=ng_host_call(SYS_readlinkat,AT_FDCWD,ref,host,sizeof(host)-1,0);
        if(n<=0 || ng_mount_location(b->volumes[i].fd,base))return 1;
        host[n]=0;
        size_t len=strlen(base);
        if(!strncmp(host,base,len)&&(!host[len]||host[len]=='/'))return 1;
    }
    return 0;
}
static int ng_volume_at(struct ng_bridge *b,pid_t tid,int dir,char *path) {
    if(!b || !b->nvol || !*path) return -1;
    if(*path=='/') return ng_bridge_volume(b,path);
    int fd=ng_child_fd(tid,dir,1);
    if(fd<0) return -1;
    char here[PATH_MAX],base[PATH_MAX];
    int ok=!ng_mount_location(fd,here);
    close(fd);
    if(ok) for(unsigned i=0;i<b->nvol;i++) {
        if(b->volumes[i].kind || ng_mount_location(b->volumes[i].fd,base)) continue;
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
