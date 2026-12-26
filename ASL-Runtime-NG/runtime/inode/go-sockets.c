/* Go/ARM64 uses direct Unix socket syscalls. The calling thread retains
 * its kernel sockets, open file descriptions and blocking mode. */
#ifndef NG_SCOPED_ABI
#include <asm/ptrace.h>
/* A pipe has no place for the regular file metadata xattrs. Keep its
 * guest owner with the creating process. Pin with O_PATH only: acquiring
 * another reader/writer would break EOF, SIGPIPE and shim termination. */
struct ng_pipe_id {
    struct ng_pipe_id *next;
    dev_t dev;
    ino_t ino;
    int pin;
    pid_t process;
    uid_t uid;
    gid_t gid;
};
static struct ng_pipe_id *ng_pipes;
static void ng_pipe_release(pid_t pid) {
    for(struct ng_pipe_id **at=&ng_pipes;*at;) {
        struct ng_pipe_id *item=*at;
        if(pid && item->process!=pid) {at=&item->next;continue;}
        *at=item->next;
        close(item->pin);
        free(item);
    }
}
static int ng_pipe_owner(pid_t tid,const char *label,struct stat *st,int set,uid_t uid,gid_t gid) {
    if(!ng_peer_view || !S_ISFIFO(st->st_mode) ||
       st->st_uid!=ng_host_call(SYS_geteuid,0,0,0,0,0)) return -2;
    unsigned count=0;
    struct ng_pipe_id *p=ng_pipes;
    for(;p;p=p->next) {
        if(p->dev==st->st_dev && p->ino==st->st_ino) break;
        ++count;
    }
    if(!set) {
        if(!p) return -2;
        st->st_uid=p->uid;
        st->st_gid=p->gid;
        return 0;
    }
    if(geteuid()!=0) {errno=EPERM;return -1;}
    if(!p) {
        if(count>=512) {errno=ENFILE;return -1;}
        int pin=ng_store_open(AT_FDCWD,label,O_PATH|O_CLOEXEC);
        if(pin<0) return -1;
        struct stat check;
        if(ng_host_call(SYS_fstat,pin,&check,0,0,0) ||
           check.st_dev!=st->st_dev || check.st_ino!=st->st_ino) {
            close(pin);errno=EBADF;return -1;
        }
        p=calloc(1,sizeof(*p));
        if(!p) return ng_finish(pin,-1);
        p->process=tid;
        char status[256];
        snprintf(status,sizeof(status),"/proc/%d/status",tid);
        int fd=ng_store_open(AT_FDCWD,status,O_RDONLY|O_CLOEXEC);
        if(fd>=0) {
            ssize_t n=read(fd,status,sizeof(status)-1);
            close(fd);
            if(n>0) {
                status[n]=0;
                char *line=strstr(status,"\nTgid:");
                if(line && atoi(line+6)>0) p->process=atoi(line+6);
            }
        }
        p->pin=pin;p->dev=check.st_dev;p->ino=check.st_ino;
        p->uid=geteuid();p->gid=getegid();
        p->next=ng_pipes;ng_pipes=p;
    }
    if(uid!=(uid_t)-1) p->uid=uid;
    if(gid!=(gid_t)-1) p->gid=gid;
    return 0;
}
#define NG_SUN_MAX sizeof(((struct sockaddr_un*)0)->sun_path)
struct ng_bound_socket {
    struct ng_bound_socket *next;
    dev_t dev;
    ino_t ino;
    uid_t uid;
    char name[NG_SUN_MAX+1], actual[NG_SUN_MAX];
};
static struct ng_bound_socket *ng_bound;
struct ng_name_call {
    int op;
    uintptr_t addr, len;
    socklen_t capacity;
    char name[NG_SUN_MAX+1], actual[NG_SUN_MAX];
};

static void ng_unix_purge(const char *match) {
    for (struct ng_bound_socket **at=&ng_bound;*at;) {
        struct ng_bound_socket *node=*at;
        if(match && strcmp(node->actual,match)) {
            at=&node->next;
        } else {
            *at=node->next;
            free(node);
        }
    }
}

static int ng_socket_input(pid_t tid,struct user_pt_regs *regs,struct ng_name_call *call) {
    struct sockaddr_un addr={0};
    const size_t offset=offsetof(struct sockaddr_un,sun_path);
    size_t n=regs->regs[2];
    if(n<=offset || n>sizeof(addr) ||
       ng_guest_copy(tid,&addr,regs->regs[1],n,0)!=(ssize_t)n ||
       addr.sun_family!=AF_UNIX || addr.sun_path[0]!='/') return 0;
    memcpy(call->name,addr.sun_path,NG_SUN_MAX);
    call->name[NG_SUN_MAX]=0;
    int create=regs->regs[8]==SYS_bind;
    if((ng_search(AT_FDCWD,call->name,create) || (create&&ng_parent_write(AT_FDCWD,call->name)))
        && errno!=ENOENT && errno!=ENOTDIR) {
        regs->regs[1]=0;
        return 1;
    }
    const char *name=rewrite_unix_socket_path(call->name,call->actual,sizeof(call->actual));
    if(!name || name!=call->actual) return -1;
    memset(addr.sun_path,0,sizeof(addr.sun_path));
    ddnatv_copy_cstr(addr.sun_path,sizeof(addr.sun_path),name);
    size_t size=offset+strlen(name)+1;
    if(regs->sp<sizeof(addr)+128) return -1;
    uintptr_t at=(regs->sp-size-128)&~(uintptr_t)15;
    if(ng_guest_copy(tid,&addr,at,size,1)!=(ssize_t)size) return -1;
    regs->regs[1]=at;
    regs->regs[2]=size;
    if(create) call->op=SYS_bind;
    return 1;
}

static void ng_socket_output(pid_t tid,struct user_pt_regs *regs,struct ng_name_call *call) {
    if(!regs->regs[1] || !regs->regs[2]) return;
    socklen_t size;
    if(ng_guest_copy(tid,&size,regs->regs[2],sizeof(size),0)!=sizeof(size) || !size) return;
    call->addr=regs->regs[1];
    call->len=regs->regs[2];
    call->capacity=size;
    call->op=regs->regs[8];
}

static void ng_socket_return(pid_t tid,struct ng_name_call *call,long result) {
    int op=call->op;
    call->op=0;
    if(result) return;
    if(op==SYS_bind) {
        struct stat st;
        if(ng_host_call(SYS_newfstatat,AT_FDCWD,call->actual,&st,AT_SYMLINK_NOFOLLOW,0)
          || !S_ISSOCK(st.st_mode)) return;
        ng_unix_purge(call->actual);
        struct ng_bound_socket *b=calloc(1,sizeof(*b));
        if(!b) return;
        b->dev=st.st_dev;
        b->ino=st.st_ino;
        b->uid=geteuid();
        strcpy(b->actual,call->actual);
        strcpy(b->name,call->name);
        b->next=ng_bound;
        ng_bound=b;
        return;
    }
    struct sockaddr_un addr={0};
    socklen_t size;
    if(ng_guest_copy(tid,&size,call->len,sizeof(size),0)!=sizeof(size) ||
       size<=offsetof(struct sockaddr_un,sun_path) || size>sizeof(addr) || size>call->capacity ||
       ng_guest_copy(tid,&addr,call->addr,size,0)!=size ||
       addr.sun_family!=AF_UNIX || addr.sun_path[0]!='/' || addr.sun_path[NG_SUN_MAX-1]) return;
    const char *name=NULL;
    for(struct ng_bound_socket *b=ng_bound;b;b=b->next)
        if(!strcmp(b->actual,addr.sun_path)) {name=b->name;break;}
    if(!name) name=get_rootfs_subpath(addr.sun_path);
    if(!name || !*name || strlen(name)>=NG_SUN_MAX) return;
    size_t length=strlen(name)+1;
    memmove(addr.sun_path,name,length);
    memset(addr.sun_path+length,0,NG_SUN_MAX-length);
    socklen_t out=offsetof(struct sockaddr_un,sun_path)+length;
    size_t written=size>out?size:out;
    if(written>call->capacity) written=call->capacity;
    if(ng_guest_copy(tid,&addr,call->addr,written,1)==(ssize_t)written)
        ng_guest_copy(tid,&out,call->len,sizeof(out),1);
}

/* Long Unix socket names are shortened by NativeGuest for bind/connect.
 * Only use the alias in the absence of a real entry, and only for a socket. */
static int ng_unix_alias(char *name,int mutate) {
    if(name[0]!='/' || strlen(name)+g_ddnatv_root_len<NG_SUN_MAX) return 0;
    char full[PATH_MAX],alias[NG_SUN_MAX];
    const char *original=ng_host(AT_FDCWD,name,full);
    struct stat st;
    if(!original || !ng_host_call(SYS_newfstatat,AT_FDCWD,original,&st,AT_SYMLINK_NOFOLLOW,0)
       || errno!=ENOENT) return 0;
    const char *actual=rewrite_unix_socket_path(name,alias,sizeof(alias));
    if(!actual || strncmp(actual,g_ddnatv_root,g_ddnatv_root_len) ||
       strncmp(actual+g_ddnatv_root_len,"/tmp/.ctx_sock_",15) ||
       ng_host_call(SYS_newfstatat,AT_FDCWD,actual,&st,AT_SYMLINK_NOFOLLOW,0) || !S_ISSOCK(st.st_mode)) return 0;
    if(ng_search(AT_FDCWD,name,mutate)) return -1;
    strcpy(name,actual+g_ddnatv_root_len);
    return 0;
}

/* Allow the owner to chmod the actual socket it bound. Pin the inode before
 * applying the change so a rename or replacement cannot retarget the request. */
static int ng_owned_socket_change(const char *path,int op,unsigned first,unsigned second) {
    if(!ng_bound || path[0]!='/') return -2;
    char actual[NG_SUN_MAX];
    rewrite_unix_socket_path(path,actual,sizeof(actual));
    for(struct ng_bound_socket *b=ng_bound;b;b=b->next) {
        if(strcmp(actual,b->actual) || b->uid!=geteuid()) continue;
        if(ng_search(AT_FDCWD,path,0)) return -1;
        int fd=ng_store_open(AT_FDCWD,actual,O_PATH|O_CLOEXEC|O_NOFOLLOW);
        if(fd<0) return -1;
        struct stat st;
        if(ng_host_call(SYS_fstat,fd,&st,0,0,0) || !S_ISSOCK(st.st_mode) ||
           st.st_dev!=b->dev || st.st_ino!=b->ino) return ng_finish(fd,-2);
        char label[48];
        snprintf(label,sizeof(label),"/proc/self/fd/%d",fd);
        if(op==SYS_fchmodat)
            return ng_finish(fd,ng_host_call(SYS_fchmodat,AT_FDCWD,label,first&0777,0,0));
        /* An ordinary process may reassert its real ownership. Do not turn
         * any guest uid other than the real owner into a host chown. */
        if((first!=UINT_MAX && (first!=geteuid() || first!=st.st_uid)) ||
           (second!=UINT_MAX && (second!=getegid() || second!=st.st_gid))) return ng_finish(fd,-2);
        return ng_finish(fd,ng_host_call(SYS_fchownat,AT_FDCWD,label,first,second,0));
    }
    return -2;
}
#endif
