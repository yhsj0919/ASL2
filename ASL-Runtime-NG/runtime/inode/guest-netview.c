/* An optional loopback routing domain, owned by this supervisor only.
 * This is an NG virtual device. A guest namespace descriptor refers to its
 * lifetime, never to an Android nsfs inode. Mounts pin an existing guest
 * file and disappear with the broker. No host mount/setns is issued. */
#ifndef NG_SCOPED_ABI
#include <sched.h>
#include <sys/mount.h>
static struct ng_go_task *ng_go_task_of(pid_t);
struct ng_domain_mount {
    struct ng_domain_mount *next;
    char *name;
    int anchor;
};
static struct ng_domain_mount *ng_domain_mounts;
static int ng_domain_fd=-1;
static int ng_pid_tree=-1;
/* Stable identity for processes tracked by this supervisor. This descriptor
 * does not grant entry into Android namespaces or implement setns. */
static int ng_pid_tree_fd(const char *path){
    if(!ng_peer_view || strncmp(path,"/proc/",6))return -2;
    const char *id=path+6;
    size_t n=strspn(id,"0123456789");
    if(strcmp(id,"self/ns/pid") && strcmp(id,"thread-self/ns/pid") &&
       (!n || n>9 || strcmp(id+n,"/ns/pid") || !ng_go_task_of(atoi(id))))return -2;
    if(ng_pid_tree<0){
        int fd=ng_host_call(SYS_memfd_create,"ng-pid-tree",MFD_CLOEXEC|MFD_ALLOW_SEALING,0,0,0);
        if(fd<0)return -1;
        if(fcntl(fd,F_ADD_SEALS,F_SEAL_SHRINK|F_SEAL_GROW|F_SEAL_WRITE|F_SEAL_SEAL))return ng_finish(fd,-1);
        ng_pid_tree=fd;
    }
    return ng_pid_tree;
}
static unsigned ng_domain_flags=IFF_LOOPBACK|IFF_UP|IFF_RUNNING;
static int ng_domain_init(void) {
    if(ng_domain_fd>=0) return 0;
    int fd=ng_host_call(SYS_memfd_create,"ng-loopback",MFD_CLOEXEC|MFD_ALLOW_SEALING,0,0,0);
    if(fd<0) return -1;
    if(fcntl(fd,F_ADD_SEALS,F_SEAL_SHRINK|F_SEAL_GROW|F_SEAL_WRITE|F_SEAL_SEAL))
        return ng_finish(fd,-1);
    ng_domain_fd=fd;
    return 0;
}
static void ng_domain_clear(void) {
    while(ng_domain_mounts) {
        struct ng_domain_mount *m=ng_domain_mounts;
        ng_domain_mounts=m->next;
        close(m->anchor);free(m->name);free(m);
    }
    if(ng_pid_tree>=0)close(ng_pid_tree);
    ng_pid_tree=-1;
    if(ng_domain_fd>=0) close(ng_domain_fd);
    ng_domain_fd=-1;
}
static int ng_domain_source(const char *name) {
    if(!strcmp(name,"/proc/self/ns/net") || !strcmp(name,"/proc/thread-self/ns/net")) return 1;
    if(strncmp(name,"/proc/",6)) return 0;
    const char *p=name+6;
    if(!strncmp(p,"self/task/",10)) p+=10;
    else {
        size_t n=strspn(p,"0123456789");
        if(!n || n>10 || !ng_go_task_of(atoi(p))) return 0;
        if(!strcmp(p+n,"/ns/net")) return 1;
        if(strncmp(p+n,"/task/",6)) return 0;
        p+=n+6;
    }
    size_t n=strspn(p,"0123456789");
    return n && n<=10 && !strcmp(p+n,"/ns/net") && ng_go_task_of(atoi(p));
}
/* containerd and dockerd run under separate supervisors. Only recognize
 * a live OCI init holding its own space's activation directory on fd 4.
 * No Android namespace descriptor is opened or passed to the guest. */
static int ng_domain_activation(const char *origin,const char *dest) {
    const char *prefix="/run/asl-docker/exec/runtime-runc/moby/ng-tasks/";
    const char *net="/run/asl-docker/exec/netns/";
    const char *base="/run/asl-docker/";
    char runtime[160],network[96];
    if(!strncmp(dest,base,strlen(base)) && !strncmp(dest+strlen(base),"native.",7)){
        const char *ns=dest+strlen(base);
        if(strspn(ns+7,"0123456789abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ")!=8 ||
            strncmp(ns+15,"/exec/netns/",12))return 0;
        snprintf(runtime,sizeof(runtime),"%s%.15s/exec/runtime-runc/%.15s/ng-tasks/",base,ns,ns);
        snprintf(network,sizeof(network),"%s%.15s/exec/netns/",base,ns);
        prefix=runtime;net=network;
    }
    if(strncmp(dest,net,strlen(net)) || strchr(dest+strlen(net),'/') || strncmp(origin,"/proc/",6)) return 0;
    size_t n=strspn(origin+6,"0123456789");
    if(!n || n>9 || strcmp(origin+6+n,"/ns/net")) return 0;
    char label[64],actual[PATH_MAX],local[PATH_MAX];
    snprintf(label,sizeof(label),"/proc/%d/fd/4",atoi(origin+6));
    ssize_t len=ng_host_call(SYS_readlinkat,AT_FDCWD,label,actual,sizeof(actual)-1,0);
    if(len<=65 || len>=sizeof(actual)) return 0;
    actual[len]=0;
    const char *id=actual+len-64;
    if(id[-1]!='/' || strspn(id,"0123456789abcdef")!=64) return 0;
    snprintf(local,sizeof(local),"%s%s",prefix,id);
    struct stat pinned,expected;
    return !ng_host_call(SYS_newfstatat,AT_FDCWD,label,&pinned,0,0) &&
        !lstat(local,&expected) && S_ISDIR(expected.st_mode) &&
        pinned.st_dev==expected.st_dev && pinned.st_ino==expected.st_ino;
}
static int ng_domain_binding(pid_t tid,int op,uintptr_t src,uintptr_t dst,unsigned long flags) {
    if(!ng_nl_enabled || !ng_peer_view || geteuid() || (op!=SYS_mount && op!=SYS_umount2)) return -2;
    char name[PATH_MAX];
    if(ng_string(tid,op==SYS_mount?dst:src,name,sizeof(name))) return -1;
    struct ng_domain_mount **at=&ng_domain_mounts;
    unsigned count=0;
    while(*at && strcmp(name,(*at)->name)){at=&(*at)->next;count++;}
    if(op==SYS_umount2) {
        if(!*at) return -2;
        if(dst&~(unsigned long)MNT_DETACH) {errno=EINVAL;return -1;}
        struct ng_domain_mount *m=*at;
        *at=m->next;close(m->anchor);free(m->name);free(m);
        return 0;
    }
    if(flags!=MS_BIND) return -2;
    char origin[PATH_MAX];
    if(ng_string(tid,src,origin,sizeof(origin))) return -1;
    if(!ng_domain_source(origin) && !ng_domain_activation(origin,name)) return -2;
    if(*at) {errno=EBUSY;return -1;}
    if(count>=64) {errno=ENOSPC;return -1;}
    if(name[0]!='/' || strstr(name,"/../") || !strncmp(name,"/proc/",6) ||
       !strncmp(name,"/dev/",5) || !strncmp(name,"/sys/",5)) {errno=EPERM;return -1;}
    if(ng_domain_init()) return -1;
    int fd=open(name,O_RDONLY|O_NOFOLLOW|O_CLOEXEC|O_NONBLOCK);
    if(fd<0) return -1;
    struct stat st;
    if(fstat(fd,&st) || !S_ISREG(st.st_mode) || st.st_size) {errno=EINVAL;return ng_finish(fd,-1);}
    struct ng_domain_mount *m=calloc(1,sizeof(*m));
    if(!m || !(m->name=strdup(name))) {free(m);return ng_finish(fd,-1);}
    m->anchor=fd;
    *at=m;
    return 0;
}
static int ng_domain_open(const char *path,int flags) {
    if(!ng_nl_enabled || !ng_peer_view || *path!='/') return -2;
    if(!ng_domain_source(path)) {
        struct ng_domain_mount *m=ng_domain_mounts;
        while(m && strcmp(path,m->name)) m=m->next;
        if(!m) return -2;
        struct stat st,other;
        if(fstat(m->anchor,&st) || lstat(path,&other) ||
           st.st_dev!=other.st_dev || st.st_ino!=other.st_ino) {errno=ESTALE;return -1;}
    }
    if(flags&(O_ACCMODE|O_TRUNC|O_CREAT|O_DIRECTORY)) {errno=EACCES;return -1;}
    if(ng_domain_init()) return -1;
    char label[64];
    snprintf(label,sizeof(label),"/proc/self/fd/%d",ng_domain_fd);
    return ng_store_open(AT_FDCWD,label,O_RDONLY|O_CLOEXEC);
}
static int ng_domain_select(pid_t tid,int fd,int type) {
    if(!ng_nl_enabled || !ng_peer_view || ng_domain_fd<0 || (type && type!=CLONE_NEWNET)) {
        errno=EPERM;return -1;
    }
    /* There is exactly one routable domain in a tree. Re-selecting it is
     * idempotent. Never accept a descriptor from a sibling or the host. */
    char path[64];
    struct stat ref,received;
    snprintf(path,sizeof(path),"/proc/%d/fd/%d",tid,fd);
    if(ng_host_call(SYS_newfstatat,AT_FDCWD,path,&received,0,0) ||
       ng_host_call(SYS_fstat,ng_domain_fd,&ref,0,0,0) ||
       ref.st_ino!=received.st_ino || ref.st_dev!=received.st_dev) {errno=EPERM;return -1;}
    return 0;
}
#endif
