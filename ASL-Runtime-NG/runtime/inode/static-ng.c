// Static ARM64 guest only. A private listener serves our own child.
// Data I/O stays on kernel FDs. No listener is installed for dynamic exec.
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <sys/prctl.h>
#include <sys/ioctl.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <poll.h>
#include <stddef.h>
#include <linux/memfd.h>

/* The reviewed Ubuntu ARM64 glibc TLS startup sequence. Only its robust-list
 * call is replaced. Use a sealed executable copy and leave the input intact. */
static int ng_static_glibc_copy(const char *path) {
    static const uint32_t before[] = {
        0xd2800c68, 0xf9007661, 0, 0xd2800301,
        0x39104660, 0xd1190280, 0xa90d8260, 0xd4000001,
    };
    int original = open(path, O_RDONLY | O_CLOEXEC);
    if (original < 0) return -1;
    struct stat info;
    struct ddnatv_phdr segments[64];
    uint16_t machine;
    int n = read_elf_phdrs(original, &machine, segments, 64);
    if (n < 0 || machine != EM_AARCH64 || fstat(original, &info)
            || !S_ISREG(info.st_mode) || info.st_size <= 0 || info.st_size > 16 * 1024 * 1024
            || elf_is_go(original, segments, n)) {
        close(original);
        return -1;
    }
    size_t size = info.st_size;
    unsigned char *image = malloc(size);
    if (!image) { close(original); return -1; }
    ssize_t bytes = pread(original, image, size, 0);
    close(original);
    uint32_t *site = NULL;
    if (bytes == (ssize_t)size) for (int segment = 0; segment < n; ++segment) {
        struct ddnatv_phdr *p = &segments[segment];
        if (p->type != PT_LOAD || !(p->flags & PF_X) || p->offset % 4
                || p->offset > size || p->filesz > size - p->offset
                || p->filesz < sizeof(before)) continue;
        for (size_t at = p->offset; at <= p->offset + p->filesz - sizeof(before); at += 4) {
            uint32_t *words = (uint32_t *)(image + at);
            if (words[0] != before[0] || words[1] != before[1]
                    || (words[2] & 0xffc003ff) != 0x39400000
                    || memcmp(words + 3, before + 3, 5 * sizeof(uint32_t))) continue;
            if (site) { free(image); return -1; }
            site = words + 7;
        }
    }
    int copy = -1;
    if (site) {
        *site = 0x928004a0; /* mov x0, #-ENOSYS */
        copy = ng_host_call(SYS_memfd_create, "ng-static-glibc", MFD_CLOEXEC | MFD_ALLOW_SEALING, 0, 0, 0);
        if (copy >= 0 && (write(copy, image, size) != (ssize_t)size
                || fcntl(copy, F_ADD_SEALS, F_SEAL_WRITE | F_SEAL_GROW | F_SEAL_SHRINK | F_SEAL_SEAL) < 0)) {
            close(copy);
            copy = -1;
        }
    }
    free(image);
    return copy;
}

static int ng_listener(void) {
#define WATCH(x) BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_##x,0,1), BPF_STMT(BPF_RET|BPF_K,SECCOMP_RET_USER_NOTIF)
    struct sock_filter code[]={
        BPF_STMT(BPF_LD|BPF_W|BPF_ABS,offsetof(struct seccomp_data,nr)),
        WATCH(openat), WATCH(newfstatat), WATCH(fstat), WATCH(statx), WATCH(readlinkat),
        WATCH(getresuid), WATCH(getresgid), WATCH(getgroups),
        WATCH(getuid), WATCH(getgid), WATCH(geteuid), WATCH(getegid),
        WATCH(linkat), WATCH(unlinkat), WATCH(faccessat), WATCH(faccessat2),
        WATCH(getxattr), WATCH(fgetxattr), WATCH(setxattr), WATCH(fsetxattr),
        WATCH(mkdirat), WATCH(fchownat), WATCH(fchmodat),
        BPF_STMT(BPF_RET|BPF_K,SECCOMP_RET_ALLOW)
    };
#undef WATCH
    struct sock_fprog prog={sizeof(code)/sizeof(code[0]),code};
    if (ng_host_call(SYS_prctl,PR_SET_NO_NEW_PRIVS,1,0,0,0)) return -1;
    return ng_host_call(SYS_seccomp,SECCOMP_SET_MODE_FILTER,SECCOMP_FILTER_FLAG_NEW_LISTENER,&prog,0,0);
}

static int ng_pass_listener(int sock,int fd) {
    char c=0;
    struct iovec vec={&c,1};
    union { struct cmsghdr align; char bytes[CMSG_SPACE(sizeof(int))]; } u={0};
    struct msghdr msg={.msg_iov=&vec,.msg_iovlen=1,.msg_control=u.bytes,.msg_controllen=sizeof(u)};
    struct cmsghdr *h;
    if (fd>=0) {
        h=CMSG_FIRSTHDR(&msg);
        h->cmsg_level=SOL_SOCKET;
        h->cmsg_type=SCM_RIGHTS;
        h->cmsg_len=CMSG_LEN(sizeof(int));
        memcpy(CMSG_DATA(h),&fd,sizeof(fd));
        return sendmsg(sock,&msg,MSG_NOSIGNAL)==1 ? 0 : -1;
    }
    if (recvmsg(sock,&msg,MSG_CMSG_CLOEXEC)!=1) return -1;
    h=CMSG_FIRSTHDR(&msg);
    if(!h || h->cmsg_type!=SCM_RIGHTS || h->cmsg_len!=CMSG_LEN(sizeof(int))) return -1;
    memcpy(&fd,CMSG_DATA(h),sizeof(fd));
    return fd;
}

static ssize_t ng_guest_copy(pid_t pid,void *buf,uintptr_t address,size_t len,int out) {
    struct iovec local={buf,len}, remote={(void *)address,len};
    return call_orig_syscall(out?SYS_process_vm_writev:SYS_process_vm_readv,pid,
        (unsigned long)&local,1,(unsigned long)&remote,1,0);
}
static int ng_string(pid_t pid,uintptr_t addr,char *buf,size_t cap) {
    if(!addr) { errno=EFAULT; return -1; }
    ssize_t n=ng_guest_copy(pid,buf,addr,cap,0);
    if(n<0) return -1;
    if(!memchr(buf,0,n)) { errno=n==(ssize_t)cap?ENAMETOOLONG:EFAULT; return -1; }
    return 0;
}
static int ng_child_fd(pid_t pid,int fd,int directory) {
    char p[80];
    if (fd==AT_FDCWD) snprintf(p,sizeof(p),"/proc/%d/cwd",pid);
    else snprintf(p,sizeof(p),"/proc/%d/fd/%d",pid,fd);
    struct stat meta;
    if(ng_host_call(SYS_newfstatat,AT_FDCWD,p,&meta,0,0)) { errno=EBADF; return -1; }
    if (!S_ISREG(meta.st_mode) && !S_ISDIR(meta.st_mode)) { errno=ENOTDIR; return -1; }
    int copy=ng_store_open(AT_FDCWD,p,O_CLOEXEC|O_NONBLOCK|(directory?O_DIRECTORY:0));
    if(copy<0 && errno==ENOENT) errno=EBADF;
    return copy;
}
static int ng_child_base(pid_t pid,int dir,const char *path) {
    if(path[0]=='/') return AT_FDCWD;
    return ng_child_fd(pid,dir,*path!=0);
}
static long ng_static_request(int listener, struct seccomp_notif *q, unsigned *flags,const char *executable) {
    const int nr=q->data.nr;
    const __u64 *a=q->data.args;
    pid_t pid=q->pid;
    switch(nr) {
    case SYS_getgroups: {
        int count=getgroups(0,NULL);
        if (count<0 || !a[0]) return count;
        if ((int)a[0]<count || count>65536) { errno=EINVAL; return -1; }
        if (!count) return 0;
        size_t len=sizeof(gid_t)*count;
        gid_t *groups=malloc(len);
        if (!groups) return -1;
        int result=getgroups(count,groups);
        if (result>=0 && ng_guest_copy(pid,groups,a[1],len,1)!=(ssize_t)len) {
            errno=EFAULT; result=-1;
        }
        free(groups);
        return result;
    }
    case SYS_getresuid:
    case SYS_getresgid: {
        uint32_t value=nr==SYS_getresuid?getuid():getgid();
        for (int i=0;i<3;i++) if(ng_guest_copy(pid,&value,a[i],sizeof(value),1)!=sizeof(value)) {
            errno=EFAULT; return -1;
        }
        return 0;
    }
    case SYS_getuid: return getuid();
    case SYS_getgid: return getgid();
    case SYS_geteuid: return geteuid();
    case SYS_getegid: return getegid();
    }
    if (nr==SYS_getxattr || nr==SYS_fgetxattr || nr==SYS_setxattr || nr==SYS_fsetxattr) {
        char key[256],path[PATH_MAX];
        struct ng_acl value;
        int set=nr==SYS_setxattr || nr==SYS_fsetxattr;
        int byfd=nr==SYS_fgetxattr || nr==SYS_fsetxattr;
        if(ng_string(pid,a[1],key,sizeof(key))) return -1;
        int def=!strcmp(key,"system.posix_acl_default");
        if (!def && strcmp(key,"system.posix_acl_access")) { errno=ENOTSUP; return -1; }
        if(set && a[3]>sizeof(value)) { errno=E2BIG; return -1; }
        size_t n=a[3]>sizeof(value)?sizeof(value):a[3];
        if(set && ng_guest_copy(pid,&value,a[2],n,0)!=(ssize_t)n) { errno=EFAULT; return -1; }
        int r;
        if(byfd) {
            int fd=ng_child_fd(pid,a[0],0);
            if(fd<0) return -1;
            r=ng_finish(fd,ng_acl_op(fd,def,set,&value,n,a[4]));
        } else {
            if(ng_string(pid,a[0],path,sizeof(path))) return -1;
            r=ng_acl_path(path,def,set,&value,n,a[4]);
        }
        if(!set && n && r>0 && ng_guest_copy(pid,&value,a[2],r,1)!=r) { errno=EFAULT; return -1; }
        return r;
    }
    char path[PATH_MAX]="",dst[PATH_MAX];
    if(nr!=SYS_fstat && ng_string(pid,a[1],path,sizeof(path))) return -1;
    if (nr == SYS_readlinkat) {
        const char *suffix = NULL;
        if (!strncmp(path, "/proc/self/", 11)) suffix = path + 10;
        else if (!strncmp(path, "/proc/thread-self/", 18)) suffix = path + 17;
        if (suffix && !strcmp(suffix, "/root")) {
            if (!a[3]) { errno = EINVAL; return -1; }
            if (ng_guest_copy(pid, "/", a[2], 1, 1) != 1) { errno = EFAULT; return -1; }
            return 1;
        }
        if (suffix) {
            int length = snprintf(dst, sizeof(dst), "/proc/%d%s", pid, suffix);
            if (length < 0 || (size_t)length >= sizeof(dst)) { errno = ENAMETOOLONG; return -1; }
            memcpy(path, dst, length + 1);
        }
        size_t cap = a[3] > sizeof(dst) ? sizeof(dst) : a[3];
        int dir = ng_child_base(pid, a[0], path);
        if (dir == -1) return -1;
        ssize_t length = readlinkat(dir, path, dst, cap);
        if (dir >= 0) ng_finish(dir, length);
        if (length > 0 && ng_guest_copy(pid, dst, a[2], length, 1) != length) {
            errno = EFAULT;
            return -1;
        }
        return length;
    }
    // ddexec opens the selected executable using its already resolved host path.
    if (nr==SYS_openat && !strcmp(path,executable) && !(a[2]&(O_WRONLY|O_RDWR|O_TRUNC|O_CREAT))) {
        *flags=SECCOMP_USER_NOTIF_FLAG_CONTINUE;
        return 0;
    }
    int base=ng_child_base(pid,a[0],path);
    if(base==-1) {
        if(nr==SYS_fstat) { *flags=SECCOMP_USER_NOTIF_FLAG_CONTINUE; return 0; }
        return -1;
    }
    int r=-1;
    switch(nr) {
    case SYS_openat: {
        const char *target = path;
        const char *suffix = !strncmp(path, "/proc/self/", 11) ? path + 10
                : !strncmp(path, "/proc/thread-self/", 18) ? path + 17 : NULL;
        if (suffix && (!strcmp(suffix, "/maps") || !strcmp(suffix, "/environ"))) {
            snprintf(dst, sizeof(dst), "/proc/%d%s", pid, suffix);
            target = dst;
        }
        int data = ng_open_proc_view_as(base, target, a[2], pid);
        if (data == -2) data = openat(base, path, a[2], a[3]);
        if(data<0) break;
        struct seccomp_notif_addfd add={.id=q->id,.srcfd=data,.newfd_flags=a[2]&O_CLOEXEC,
            .flags=SECCOMP_ADDFD_FLAG_SEND};
        r=ng_finish(data,ioctl(listener,SECCOMP_IOCTL_NOTIF_ADDFD,&add));
        break;
    }
    case SYS_fstat:
    case SYS_newfstatat: {
        struct stat st;
        int direct=nr==SYS_fstat || (!*path && (a[3]&AT_EMPTY_PATH));
        r=direct?fstat(base,&st):fstatat(base,path,&st,a[3]);
        if(!r && ng_guest_copy(pid,&st,a[nr==SYS_fstat?1:2],sizeof(st),1)!=sizeof(st)) { errno=EFAULT; r=-1; }
        break;
    }
    case SYS_statx: {
        struct statx st={0};
        r=statx(base,path,a[2],a[3],&st);
        if(!r && ng_guest_copy(pid,&st,a[4],sizeof(st),1)!=sizeof(st)) { errno=EFAULT; r=-1; }
        break;
    }
    case SYS_linkat: {
        if(ng_string(pid,a[3],dst,sizeof(dst))) break;
        int other=ng_child_base(pid,a[2],dst);
        if(other==-1) break;
        r=linkat(base,path,other,dst,a[4]);
        if(other>=0) ng_finish(other,r);
        break;
    }
    case SYS_unlinkat: r=unlinkat(base,path,a[2]); break;
    case SYS_mkdirat: r=mkdirat(base,path,a[2]); break;
    case SYS_fchownat: r=fchownat(base,path,a[2],a[3],a[4]); break;
    case SYS_fchmodat: r=fchmodat(base,path,a[2],0); break;
    case SYS_faccessat:
    case SYS_faccessat2: r=faccessat(base,path,a[2],nr==SYS_faccessat?0:a[3]); break;
    default: errno=ENOSYS;
    }
    return base>=0?ng_finish(base,r):r;
}

static void ng_static_serve(int listener,pid_t child,const char *executable) {
    int status=0;
    while(listener>=0) {
        struct pollfd p={.fd=listener,.events=POLLIN};
        int ready=poll(&p,1,-1);
        if(ready<0 && errno==EINTR) continue;
        if(ready<=0 || !(p.revents&POLLIN)) break;
        struct seccomp_notif q={0};
        if(ioctl(listener,SECCOMP_IOCTL_NOTIF_RECV,&q)) {
            if(errno==EINTR || errno==ENOENT) continue;
            break;
        }
        struct seccomp_notif_resp reply={.id=q.id};
        if (ioctl(listener,SECCOMP_IOCTL_NOTIF_ID_VALID,&q.id)) continue;
        ng_status_origin=q.pid;
        long result=ng_static_request(listener,&q,&reply.flags,executable);
        ng_status_origin=0;
        if(result>=0 && q.data.nr==SYS_openat && !reply.flags) continue;
        if(result<0) reply.error=-errno;
        else reply.val=result;
        while(ioctl(listener,SECCOMP_IOCTL_NOTIF_SEND,&reply)<0 && errno==EINTR) {}
    }
    if(listener>=0) close(listener);
    while(waitpid(child,&status,0)<0) if(errno!=EINTR) _exit(125);
    _exit(WIFEXITED(status)?WEXITSTATUS(status):128+WTERMSIG(status));
}

static int ng_static_start(const char *executable, int copy) {
    int pair[2];
    if(socketpair(AF_UNIX,SOCK_SEQPACKET|SOCK_CLOEXEC,0,pair)) return -1;
    pid_t child=fork();
    if(child<0) { close(pair[0]); close(pair[1]); return -1; }
    if(child) {
        close(pair[1]);
        int listener=ng_pass_listener(pair[0],-1);
        close(pair[0]);
        ng_static_serve(listener,child,executable);
    }
    close(pair[0]);
    if (copy >= 0) close(copy);
    prctl(PR_SET_PDEATHSIG,SIGKILL);
    int fd=ng_listener();
    if(fd<0 || ng_pass_listener(pair[1],fd)) { perror("NG static listener"); _exit(125); }
    close(fd);
    close(pair[1]);
    return 0;
}
