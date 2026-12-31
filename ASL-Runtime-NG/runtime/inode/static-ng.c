// Static ARM64 and Go direct syscalls. A private listener serves our own child.
// Data I/O stays on kernel FDs. Ordinary dynamic ELF keeps its preload path.
#include <linux/filter.h>
#include <linux/seccomp.h>
#include <sys/prctl.h>
#include <sys/ioctl.h>
#include <sys/uio.h>
#include <sys/wait.h>
#include <poll.h>
#include <stddef.h>
#include <linux/memfd.h>
#include <sys/vfs.h>
#ifdef NG_SCOPED_ABI
#include "tree_protocol.h"
#endif

/* 大型 ARM64 静态程序同样需要托管 inode 的执行权限和只读快照。
 * 原来一次 malloc 整个文件且只接受 16 MiB，较大的程序会误报上次
 * xattr 查询的 ENODATA。只保留固定大小的缓冲，不改原文件或权限位。 */
#define NG_STATIC_CHUNK (256u * 1024u)
static int ng_static_io(int fd, void *buf, size_t count, off_t offset, int writing) {
    unsigned char *data = buf;
    while (count) {
        ssize_t n = writing ? pwrite(fd, data, count, offset) : pread(fd, data, count, offset);
        if (n < 0 && errno == EINTR) continue;
        if (n < 0) return -1;
        if (!n) { errno = EIO; return -1; } /* 复制期间被截断，不能交付不完整快照。 */
        count -= (size_t)n;
        data += n;
        offset += n;
    }
    return 0;
}

/* 只识别已验证的 glibc TLS 启动序列。跨块保留最后七条指令，
 * 不跨 PT_LOAD 边界匹配。Go 的快照保持逐字节一致。 */
static int ng_static_stream(int fd, int copy, uint64_t size,
                            const struct ddnatv_phdr *segments, int count, off_t *site) {
    static const uint32_t before[] = {
        0xd2800c68, 0xf9007661, 0, 0xd2800301,
        0x39104660, 0xd1190280, 0xa90d8260, 0xd4000001,
    };
    const size_t overlap = sizeof(before) - sizeof(uint32_t);
    unsigned char *buf = malloc(NG_STATIC_CHUNK + overlap);
    if (!buf) return -1;
    *site = -1;
    for (uint64_t offset = 0; offset < size;) {
        size_t chunk = size - offset > NG_STATIC_CHUNK ? NG_STATIC_CHUNK : size - offset;
        size_t carry = offset && count ? overlap : 0;
        if (ng_static_io(fd, buf + carry, chunk, offset, 0) ||
                (copy >= 0 && ng_static_io(copy, buf + carry, chunk, offset, 1))) goto failed;
        uint64_t base = offset - carry;
        for (int i = 0; i < count; ++i) {
            const struct ddnatv_phdr *p = &segments[i];
            if (p->type != PT_LOAD || !(p->flags & PF_X) || p->offset % 4) continue;
            uint64_t start = p->offset > base ? p->offset : base;
            uint64_t end = p->offset + p->filesz;
            if (end > offset + chunk) end = offset + chunk;
            for (uint64_t at = start; at + sizeof(before) <= end; at += 4) {
                const uint32_t *words = (const uint32_t *)(buf + (at - base));
                if (words[0] != before[0] || words[1] != before[1]
                        || (words[2] & 0xffc003ff) != 0x39400000
                        || memcmp(words + 3, before + 3, 5 * sizeof(uint32_t))) continue;
                off_t candidate = (off_t)(at + overlap);
                if (*site >= 0 && *site != candidate) { errno = ENOEXEC; goto failed; }
                *site = candidate;
            }
        }
        offset += chunk;
        if (offset < size && count) memmove(buf, buf + carry + chunk - overlap, overlap);
    }
    free(buf);
    return 0;
failed:
    {
        int error = errno;
        free(buf);
        errno = error;
        return -1;
    }
}

static int ng_static_loader_copy(const char *path, int managed) {
    int original = open(path, O_RDONLY | O_CLOEXEC);
    if (original < 0) return -1;
    struct stat info;
    if (fstat(original, &info)) return ng_finish(original, -1);
    if (!S_ISREG(info.st_mode) || info.st_size <= 0) {
        errno = ENOEXEC;
        return ng_finish(original, -1);
    }
    /* 路径检查保留父目录搜索权限，另核对已打开的对象，避免改名后借用另一文件的执行位。 */
    if (managed && (faccessat(AT_FDCWD, path, X_OK, AT_EACCESS) ||
                    ng_fd_permit(original, NULL, &info, X_OK))) return ng_finish(original, -1);
    struct ddnatv_phdr segments[64];
    uint16_t machine;
    errno = 0;
    int n = read_elf_phdrs(original, &machine, segments, 64);
    if (n <= 0 || machine != EM_AARCH64) {
        if (n > 0 || !errno) errno = ENOEXEC;
        return ng_finish(original, -1);
    }
    uint64_t size = (uint64_t)info.st_size;
    for (int i = 0; i < n; ++i) {
        const struct ddnatv_phdr *p = &segments[i];
        if (p->type == PT_LOAD && (p->offset > size || p->filesz > size - p->offset)) {
            errno = ENOEXEC;
            return ng_finish(original, -1);
        }
    }
    int go = elf_is_go(original, segments, n);
    off_t site;
    /* 非托管 ELF 无需常驻额外副本。只有命中 glibc 兼容序列时再生成快照，
     * 复制过程中重新校验实际内容，不使用首次检查得到的偏移。 */
    if (!managed && (go || ng_static_stream(original, -1, size, segments, n, &site) || site < 0))
        return ng_finish(original, -1);
    int copy = ng_host_call(SYS_memfd_create, "ng-static-elf", MFD_CLOEXEC | MFD_ALLOW_SEALING, 0, 0, 0);
    if (copy < 0) return ng_finish(original, -1);
    int result = ng_static_stream(original, copy, size, segments, go ? 0 : n, &site);
    ng_finish(original, 0);
    if (result || (!managed && site < 0)) return ng_finish(copy, -1);
    if (site >= 0) {
        uint32_t fallback = 0x928004a0; /* mov x0, #-ENOSYS */
        if (ng_static_io(copy, &fallback, sizeof(fallback), site, 1)) return ng_finish(copy, -1);
    }
    if (fcntl(copy, F_ADD_SEALS, F_SEAL_WRITE | F_SEAL_GROW | F_SEAL_SHRINK | F_SEAL_SEAL) < 0)
        return ng_finish(copy, -1);
    return copy;
}
#undef NG_STATIC_CHUNK

static ssize_t ng_guest_copy(pid_t,void *,uintptr_t,size_t,int);
static int ng_string(pid_t,uintptr_t,char *,size_t);
static int ng_child_fd(pid_t,int,int);
#ifndef NG_SCOPED_ABI
static int ng_peer_view;
#define NG_JOB_SHM 0x4e475348u
#define NG_GUEST_EXEC_VIEW 0x4e474556u
#endif
#include "guest-netlink.c"
#include "guest-mount.c"

static int ng_listener(int trace_go, int trace_paths) {
#ifdef NG_SCOPED_ABI
    // 静态 ELF 无法走 glibc readdir。只和支持目录返回事件的外层监督器
    // 协商，旧监督器或没有监督器时不能让内核返回 ENOSYS。
    int directory_view = call_orig_syscall(SYS_prctl, NG_FS_CONTROL,
        NG_FS_STATIC_DIRENTS, 0, 0, 0, 0) == 1;
#endif
#define WATCH(x) BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_##x,0,1), BPF_STMT(BPF_RET|BPF_K,SECCOMP_RET_USER_NOTIF)
#define GO_TRACE(x) BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_##x,0,1), BPF_STMT(BPF_RET|BPF_K,trace_go?SECCOMP_RET_TRACE:SECCOMP_RET_ALLOW)
    struct sock_filter code[]={
        BPF_STMT(BPF_LD|BPF_W|BPF_ABS,offsetof(struct seccomp_data,nr)),
        /* Some Android kernels cannot install O_PATH via notification addfd.
         * Let the traced Go caller open the translated path itself. */
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_openat,0,4),
        BPF_STMT(BPF_LD|BPF_W|BPF_ABS,offsetof(struct seccomp_data,args[2])),
        BPF_JUMP(BPF_JMP|BPF_JSET|BPF_K,O_PATH,0,1),
        BPF_STMT(BPF_RET|BPF_K,trace_go?SECCOMP_RET_TRACE:SECCOMP_RET_USER_NOTIF),
        BPF_STMT(BPF_RET|BPF_K,SECCOMP_RET_USER_NOTIF),
#ifndef NG_SCOPED_ABI
#define STEP_IO(x) BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_##x,0,1), BPF_STMT(BPF_RET|BPF_K,(trace_go && ng_peer_view)?SECCOMP_RET_USER_NOTIF:SECCOMP_RET_ALLOW)
        /* Only shared file mappings can dirty the underlying tmpfs. */
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_mmap,0,5),
        BPF_STMT(BPF_LD|BPF_W|BPF_ABS,offsetof(struct seccomp_data,args[3])),
        BPF_JUMP(BPF_JMP|BPF_JSET|BPF_K,MAP_ANONYMOUS,2,0),
        BPF_JUMP(BPF_JMP|BPF_JSET|BPF_K,MAP_SHARED,0,1),
        BPF_STMT(BPF_RET|BPF_K,(trace_go && ng_peer_view)?SECCOMP_RET_USER_NOTIF:SECCOMP_RET_ALLOW),
        BPF_STMT(BPF_RET|BPF_K,SECCOMP_RET_ALLOW),
        STEP_IO(write), STEP_IO(pwrite64), STEP_IO(writev), STEP_IO(pwritev), STEP_IO(fallocate),
#undef STEP_IO
#endif
        WATCH(newfstatat), WATCH(fstat), WATCH(statx), WATCH(readlinkat), WATCH(statfs),
        WATCH(getresuid), WATCH(getresgid), WATCH(getgroups),
        WATCH(getuid), WATCH(getgid), WATCH(geteuid), WATCH(getegid),
        WATCH(linkat), WATCH(unlinkat), WATCH(faccessat), WATCH(faccessat2),
        WATCH(getxattr), WATCH(fgetxattr), WATCH(setxattr), WATCH(fsetxattr),
#if defined(SYS_fchmodat2) && !defined(NG_SCOPED_ABI)
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_fchmodat2,0,1),
        BPF_STMT(BPF_RET|BPF_K,trace_go?SECCOMP_RET_USER_NOTIF:SECCOMP_RET_ALLOW),
#endif
        WATCH(mkdirat), WATCH(fchownat), WATCH(fchmodat),
        WATCH(renameat), WATCH(renameat2), WATCH(fchmod), WATCH(fchown), WATCH(getcwd),
        WATCH(mknodat), WATCH(utimensat), WATCH(symlinkat),
#ifdef NG_SCOPED_ABI
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_getdents64,0,1),
        BPF_STMT(BPF_RET|BPF_K,directory_view?(SECCOMP_RET_TRACE|NG_STATIC_DIRECTORY_EVENT):SECCOMP_RET_ALLOW),
#else
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_getdents64,0,1),
        // 私有挂载和容器视图仍由原来的监督器处理。普通静态程序
        // 复用已有的路径跟踪，只在返回时订正托管文件的目录属性。
        BPF_STMT(BPF_RET|BPF_K,(trace_go && ng_peer_view)?SECCOMP_RET_USER_NOTIF:
            (trace_paths && !ng_mount_enabled && !ng_peer_view)?SECCOMP_RET_TRACE:SECCOMP_RET_ALLOW),
        /* inotify 的 fd 属于调用进程。只转换路径，不能在监督器里重新打开 fd。 */
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_inotify_add_watch,0,1),
        /* 私有挂载由容器监督器独立解析，不得把监听掩码当作 openat 标志。 */
        BPF_STMT(BPF_RET|BPF_K,(trace_paths && !ng_mount_enabled && !ng_peer_view)?SECCOMP_RET_TRACE:SECCOMP_RET_ALLOW),
        GO_TRACE(execve), GO_TRACE(chdir), GO_TRACE(fchdir), GO_TRACE(bind), GO_TRACE(connect),
        GO_TRACE(getsockname), GO_TRACE(getpeername),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_setresuid,0,1),
        BPF_STMT(BPF_RET|BPF_K,(trace_go && ng_peer_view)?SECCOMP_RET_USER_NOTIF:SECCOMP_RET_ALLOW),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_prctl,0,6),
        BPF_STMT(BPF_LD|BPF_W|BPF_ABS,offsetof(struct seccomp_data,args[0])),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,0x4e475841,2,0),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,NG_JOB_SHM,1,0),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,NG_GUEST_EXEC_VIEW,0,1),
        BPF_STMT(BPF_RET|BPF_K,(trace_go && ng_peer_view)?SECCOMP_RET_USER_NOTIF:SECCOMP_RET_ALLOW),
        BPF_STMT(BPF_RET|BPF_K,SECCOMP_RET_ALLOW),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_setns,0,1),
        BPF_STMT(BPF_RET|BPF_K,(trace_go && ng_peer_view && ng_nl_enabled)?SECCOMP_RET_USER_NOTIF:SECCOMP_RET_ALLOW),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_getsockopt,0,1),
        BPF_STMT(BPF_RET|BPF_K,(trace_go && ng_peer_view)?SECCOMP_RET_TRACE:SECCOMP_RET_ALLOW),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_listxattr,0,1),
        BPF_STMT(BPF_RET|BPF_K,(trace_go && ng_mount_enabled)?SECCOMP_RET_USER_NOTIF:SECCOMP_RET_ALLOW),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_flistxattr,0,1),
        BPF_STMT(BPF_RET|BPF_K,(trace_go && ng_mount_enabled)?SECCOMP_RET_USER_NOTIF:SECCOMP_RET_ALLOW),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_lsetxattr,0,1),
        BPF_STMT(BPF_RET|BPF_K,(trace_go && ng_mount_enabled)?SECCOMP_RET_USER_NOTIF:SECCOMP_RET_ALLOW),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_removexattr,0,1),
        BPF_STMT(BPF_RET|BPF_K,(trace_go && ng_mount_enabled)?SECCOMP_RET_USER_NOTIF:SECCOMP_RET_ALLOW),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_lremovexattr,0,1),
        BPF_STMT(BPF_RET|BPF_K,(trace_go && ng_mount_enabled)?SECCOMP_RET_USER_NOTIF:SECCOMP_RET_ALLOW),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_fremovexattr,0,1),
        BPF_STMT(BPF_RET|BPF_K,(trace_go && ng_mount_enabled)?SECCOMP_RET_USER_NOTIF:SECCOMP_RET_ALLOW),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_llistxattr,1,0),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_lgetxattr,0,1),
        BPF_STMT(BPF_RET|BPF_K,trace_go?SECCOMP_RET_USER_NOTIF:SECCOMP_RET_ALLOW),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_unshare,0,1),
        BPF_STMT(BPF_RET|BPF_K,(trace_go && ng_mount_enabled)?SECCOMP_RET_TRACE:SECCOMP_RET_ALLOW),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_chroot,2,0),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_mount,1,0),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_umount2,0,1),
        BPF_STMT(BPF_RET|BPF_K,(trace_go && ng_mount_enabled)?SECCOMP_RET_USER_NOTIF:SECCOMP_RET_ALLOW),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_socket,0,4),
        BPF_STMT(BPF_LD|BPF_W|BPF_ABS,offsetof(struct seccomp_data,args[0])),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,AF_NETLINK,0,1),
        BPF_STMT(BPF_RET|BPF_K,(trace_go && ng_nl_enabled)?SECCOMP_RET_USER_NOTIF:SECCOMP_RET_ALLOW),
        BPF_STMT(BPF_RET|BPF_K,SECCOMP_RET_ALLOW),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_sendto,1,0),
        BPF_JUMP(BPF_JMP|BPF_JEQ|BPF_K,SYS_recvfrom,0,1),
        BPF_STMT(BPF_RET|BPF_K,(trace_go && ng_nl_enabled)?SECCOMP_RET_TRACE:SECCOMP_RET_ALLOW),
#endif
        BPF_STMT(BPF_RET|BPF_K,SECCOMP_RET_ALLOW)
    };
#undef WATCH
#undef GO_TRACE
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
#ifndef NG_SCOPED_ABI
static struct ng_guest_mount *ng_go_mount(pid_t tid);
#endif
static int ng_child_base(pid_t pid,int dir,char *path) {
#ifndef NG_SCOPED_ABI
    struct ng_guest_mount *view=ng_go_mount(pid);
    if(view && view->rooted && *path) return ng_mount_child(view->anchor-1,pid,dir,path);
#endif
    if(path[0]=='/') return AT_FDCWD;
    return ng_child_fd(pid,dir,*path!=0);
}
#define NG_MUSL_INTERP "/lib/ld-musl-aarch64.so.1"
#ifndef NG_SCOPED_ABI
// MUSL-09: 普通 musl ELF 的文件和身份由现有监督器处理。不能把 glibc 的
// LD_PRELOAD 传给它，也不能再加载一套 inode 模块，两次转换会破坏路径和身份。
// 仅给已有空间网络端点的进程提供无 libc 依赖的 TUN 库，仍由监督器处理 geteuid。
#define NG_MUSL_TUN "/run/asl-runtime/libngtun.so"
static int ng_musl_tun_session;
static int ng_musl_tun_available(const char *loader) {
    if (!loader || strncmp(loader,g_ddnatv_root,g_ddnatv_root_len) ||
        strcmp(loader+g_ddnatv_root_len,NG_MUSL_INTERP)) return 0;
    const char *endpoint=getenv("NG_TUN_AUTO");
    return endpoint && !strncmp(endpoint,"ng-tun-",7) &&
        !getenv("NG_NETLINK_MODE") && !getenv("NG_MOUNT_VIEW") && !getenv("NG_PEER_VIEW");
}
static int ng_musl_tun_open(int flags) {
    // 客体不能指定库的来源或打开模式。仅交付与 NG 启动器同目录的一个只读文件。
    if (flags & (O_ACCMODE|O_CREAT|O_TRUNC|O_APPEND|O_PATH|O_DIRECTORY)) {
        errno=EROFS;
        return -1;
    }
    const char *slash=strrchr(g_exec_loader,'/');
    char module[PATH_MAX];
    if (!slash || snprintf(module,sizeof(module),"%.*s/libngtun.so",
            (int)(slash-g_exec_loader),g_exec_loader)>=(int)sizeof(module)) {
        errno=ENOENT;
        return -1;
    }
    return ng_host_call(SYS_openat,AT_FDCWD,module,O_RDONLY|O_CLOEXEC|O_NOFOLLOW,0,0);
}
#endif
static int ng_musl_interpreter(int fd, const struct ddnatv_phdr *segments, int count) {
    for (int i=0; i<count; ++i) {
        if (segments[i].type != PT_INTERP) continue;
        char name[sizeof(NG_MUSL_INTERP)];
        return segments[i].filesz==sizeof(name) &&
            pread(fd,name,sizeof(name),segments[i].offset)==sizeof(name) &&
            !memcmp(name,NG_MUSL_INTERP,sizeof(name));
    }
    return 0;
}
#include "go-sockets.c"
#include "go-exec.c"
#ifndef NG_SCOPED_ABI
/* Reconstruct the build guest's mount path before crossing a mount boundary.
 * Descriptor locality is checked against the image and every pinned directory. */
static int ng_step_group(struct ng_go_task *job,gid_t gid){
    if(job->egid==gid)return 1;
    for(unsigned i=0;i<job->ids.ngroups;i++)if(job->ids.groups[i]==gid)return 1;
    return 0;
}
/* The backing memfds share the mount budget. Count allocated blocks, not
 * logical lengths: truncation and sparse holes consume no data pages. */
static int ng_step_space(struct ng_bridge *b,unsigned ix,struct ng_ram_file *file,int pid,int nr,const __u64 *a){
    uint64_t quota=b->volumes[ix].quota;
    if(!quota || file->directory || file->link)return 0;
    struct stat st;
    if(ng_host_call(SYS_fstat,file->fd,&st,0,0,0))return -1;
    uint64_t off=a[3],len=a[2];
    if(nr==SYS_write || nr==SYS_writev || nr==SYS_pwrite64){
        char path[80],info[512];
        snprintf(path,sizeof(path),"/proc/%d/fdinfo/%d",pid,(int)a[0]);
        int fd=ng_host_call(SYS_openat,AT_FDCWD,path,O_RDONLY|O_CLOEXEC,0,0);
        if(fd<0)return -1;
        long n=ng_host_call(SYS_read,fd,info,sizeof(info)-1,0,0);
        close(fd);
        if(n<=0){errno=EBADF;return -1;}
        info[n]=0;
        unsigned long long pos;unsigned flags;
        if(sscanf(info,"pos: %llu flags: %o",&pos,&flags)!=2){errno=EIO;return -1;}
        if((flags&O_ACCMODE)==O_RDONLY)return 0;
        if(nr!=SYS_pwrite64)off=pos;
        if(flags&O_APPEND)off=st.st_size;
    }
    if(nr==SYS_writev || nr==SYS_pwritev){
        if(len>1024){errno=EINVAL;return -1;}
        uint64_t total=0;
        for(unsigned i=0;i<len;i++){
            struct iovec vec;
            if(ng_guest_copy(pid,&vec,a[1]+i*sizeof(vec),sizeof(vec),0)!=sizeof(vec)){errno=EFAULT;return -1;}
            if(vec.iov_len>INT64_MAX-total){errno=EINVAL;return -1;}
            total+=vec.iov_len;
        }
        len=total;
    }
    if(nr==SYS_mmap){
        off=a[5];len=a[1];
        if(!(a[2]&PROT_WRITE)||off%getpagesize()||off>=(uint64_t)st.st_size)return 0;
        if(len>(uint64_t)st.st_size-off)len=st.st_size-off;
    }
    if(nr==SYS_fallocate){
        if(a[1]&2 /* FALLOC_FL_PUNCH_HOLE */)return 0;
        off=a[2];len=a[3];
    }
    if(!len || off>INT64_MAX || len>INT64_MAX-off)return 0;
    uint64_t page=getpagesize(),limit=(quota+page-1)/page,used=0;
    for(struct ng_ram_file *f=b->volumes[ix].files;f;f=f->next){
        struct stat meta;
        if(ng_host_call(SYS_fstat,f->fd,&meta,0,0,0))return -1;
        used+=meta.st_blocks*512ULL/page;
    }
    uint64_t first=off/page,end=(off+len-1)/page+1;
    uint64_t need=end-first;
    for(uint64_t p=first;p<end;){
        off_t data=lseek(file->fd,p*page,SEEK_DATA);
        if(data<0 || (uint64_t)data/page>=end)break;
        off_t hole=lseek(file->fd,data,SEEK_HOLE);
        if(hole<=data)break;
        p=((uint64_t)hole+page-1)/page;
        need-=(p>end?end:p)-(uint64_t)data/page;
    }
    if(used+need>limit){errno=ENOSPC;return -1;}
    /* The single notification loop reserves pages before releasing a writer.
     * KEEP_SIZE leaves EOF to the guest write and the actual mapping. */
    if(need && ng_host_call(SYS_fallocate,file->fd,1,off,len,0))return -1;
    return 0;
}
static struct ng_ram_file *ng_step_fd(struct ng_bridge *b,pid_t pid,int fd,unsigned *index,int *cursor){
    if(!b || fd<0)return NULL;
    char ref[64];struct stat st,own;
    snprintf(ref,sizeof(ref),"/proc/%d/fd/%d",pid,fd);
    if(ng_host_call(SYS_newfstatat,AT_FDCWD,ref,&st,0,0))return NULL;
    for(unsigned i=0;i<b->nvol;i++)
        for(struct ng_ram_file *f=b->volumes[i].files;f;f=f->next){
            for(struct ng_cursor *c=f->cursors;c;c=c->next){
                if(!ng_host_call(SYS_fstat,c->fd,&own,0,0,0)&&st.st_dev==own.st_dev&&st.st_ino==own.st_ino){
                    if(cursor)*cursor=c->fd;
                    *index=i;return f;
                }
            }
            if(!ng_host_call(SYS_fstat,f->fd,&own,0,0,0)&&st.st_dev==own.st_dev&&st.st_ino==own.st_ino){
                *index=i;return f;
            }
        }
    return NULL;
}
static long ng_step_entries(struct ng_ram_file *head,struct ng_ram_file *dir,int cursor,int pid,uintptr_t out,size_t len){
    if(!dir->directory){errno=ENOTDIR;return -1;}
    off_t pos=lseek(cursor,0,SEEK_CUR);
    if(pos<0)return -1;
    size_t n=strlen(dir->name),used=0;
    off_t idx=0;
    for(struct ng_ram_file *f=head;idx<2||f;){
        const char *name;struct ng_ram_file *entry=dir;
        if(idx<2)name=idx?"..":".";
        else{
            entry=f;name=f->name;f=f->next;
            if(n){if(strncmp(name,dir->name,n)||name[n]!='/')continue;name+=n+1;}
            if(!*name||strchr(name,'/'))continue;
        }
        if(idx++<pos)continue;
        struct {uint64_t ino;int64_t off;uint16_t len;unsigned char type;char name[NAME_MAX+1];} item={0};
        struct stat st;
        if(ng_host_call(SYS_fstat,entry->fd,&st,0,0,0))return -1;
        item.ino=st.st_ino;item.off=idx;item.len=(19+strlen(name)+1+7)&~7;
        item.type=entry->directory?4:entry->link?10:8;
        strcpy(item.name,name);
        if(item.len>len-used){if(used)break;errno=EINVAL;return -1;}
        if(ng_guest_copy(pid,&item,out+used,item.len,1)!=item.len){errno=EFAULT;return -1;}
        used+=item.len;pos=idx;
    }
    if(lseek(cursor,pos,SEEK_SET)<0)return -1;
    return used;
}
/* Expand links before consuming "..". Re-enter the guest mount table
 * after absolute targets and enforce one hop limit for the whole walk. */
static int ng_ram_attr(struct ng_ram_file *,const char *,int,char *,size_t,unsigned);
static const char ram_access[]="system.posix_acl_access";
static const char ram_default[]="system.posix_acl_default";

static void ng_ram_mask(struct ng_acl *acl,int n,mode_t mode,int inherit){
    int mask=0;
    for(int i=0;i<(n-4)/8;i++)mask|=acl->entries[i].tag==16;
    for(int i=0;i<(n-4)/8;i++){
        struct ng_entry *e=acl->entries+i;
        unsigned shift;
        if(e->tag==1)shift=6;
        else if(e->tag==16 || (e->tag==4 && !mask))shift=3;
        else if(e->tag==32)shift=0;
        else continue;
        e->bits=(inherit?e->bits:7)&(mode>>shift);
    }
}
static int ng_ram_inherit(struct ng_ram_file *parent,struct ng_ram_file *child){
    if(!parent)return 0;
    struct ng_acl acl;
    int n=ng_ram_attr(parent,ram_default,0,(char*)&acl,sizeof(acl),0);
    if(n<0)return errno==ENODATA?0:-1;
    if(child->directory && ng_ram_attr(child,ram_default,1,(char*)&acl,n,0))return -1;
    ng_ram_mask(&acl,n,child->mode,1);
    if(ng_validate_acl(&acl,n,&child->mode)){errno=EIO;return -1;}
    return ng_ram_attr(child,ram_access,1,(char*)&acl,n,0);
}
static int ng_ram_bits(struct ng_ram_file *f,struct ng_go_task *j){
    if(f->uid==j->euid)return (f->mode>>6)&7;
    int mask=(f->mode>>3)&7;
    struct ng_acl acl;
    int n=ng_ram_attr(f,ram_access,0,(char*)&acl,sizeof(acl),0);
    if(n<0)return ng_step_group(j,f->gid)?mask:f->mode&7;
    int group=-1;
    for(int i=0;i<(n-4)/8;i++){
        struct ng_entry e=acl.entries[i];
        if(e.tag==2 && e.id==j->euid)return e.bits&mask;
        if((e.tag==4 || e.tag==8) && ng_step_group(j,e.tag==4?f->gid:e.id))
            group=(group<0?0:group)|e.bits;
    }
    return group<0?f->mode&7:group&mask;
}
static int ng_step_links(struct ng_go_task *job,char *path,int follow){
    struct ng_bridge *b=job->mounts.bridge;
    char pending[PATH_MAX],base[PATH_MAX]="/",target[PATH_MAX],next[PATH_MAX];
    strcpy(pending,path);
    unsigned hops=0;
    while(*pending){
        char *p=pending+strspn(pending,"/");
        if(!*p)break;
        char *end=p+strcspn(p,"/");
        int more=*end!=0;
        if(more)*end++=0;
        if(strlen(p)>NAME_MAX){errno=ENAMETOOLONG;return -1;}
        if(!strcmp(p,"..")){
            char *last=strrchr(base,'/');if(last==base)base[1]=0;else *last=0;
        }else if(strcmp(p,".")){
            size_t old=strlen(base);
            if(old+strlen(p)+2>PATH_MAX){errno=ENAMETOOLONG;return -1;}
            if(old>1)strcat(base,"/");
            strcat(base,p);
            if(more||follow){
                target[0]=0;int mounted=0;
                for(unsigned i=0;i<b->nvol;i++){
                    __typeof__(b->volumes[0]) *v=&b->volumes[i];
                    size_t n=strlen(v->target);
                    if(strncmp(v->target,base,n)||(base[n]&&base[n]!='/'))continue;
                    mounted=1;
                    if(!base[n])break;
                    if(v->kind=='T'){
                        for(struct ng_ram_file *f=v->files;f;f=f->next){
                            if(strcmp(f->name,base+n+1))continue;
                            if(more && f->directory && job->euid && !(ng_ram_bits(f,job)&1)){errno=EACCES;return -1;}
                            if(f->link)strcpy(target,f->link);
                            else if(more&&!f->directory){errno=ENOTDIR;return -1;}
                            break;
                        }
                    }else if(v->kind){errno=ENOTDIR;return -1;}
                    break;
                }
                if(!mounted){
                    base[old]=0;
                    int dir=ng_dir_beneath(job->mounts.anchor-1,base);
                    if(dir>=0){
                        long n=ng_host_call(SYS_readlinkat,dir,p,target,PATH_MAX-1,0);
                        close(dir);
                        if(n>0){target[n]=0;if(!strncmp(target,".ng-ref-",8))target[0]=0;}
                    }
                    if(old>1)strcat(base,"/");
                    strcat(base,p);
                }
                if(*target){
                    if(++hops>40){errno=ELOOP;return -1;}
                    if(snprintf(next,sizeof(next),"%s%s%s",target,more?"/":"",end)>=PATH_MAX){errno=ENAMETOOLONG;return -1;}
                    base[*target=='/'?1:old]=0;
                    strcpy(pending,next);continue;
                }
            }
        }
        memmove(pending,end,strlen(end)+1);
    }
    strcpy(path,base);return 0;
}
static int ng_step_path(struct ng_go_task *job,pid_t tid,int dir,char path[PATH_MAX]){
    if(!job || !job->mounts.bridge || !*path)return 0;
    struct ng_bridge *b=job->mounts.bridge;
    if(!b->nvol || (!b->build_step && !b->nested && !b->has_ram))return 0;
    if(path[0]!='/'){
        char base[PATH_MAX],here[PATH_MAX],joined[PATH_MAX];
        unsigned ix;
        struct ng_ram_file *d=ng_step_fd(b,tid,dir,&ix,NULL);
        if(d){
            if(!d->directory){errno=ENOTDIR;return -1;}
            if(snprintf(joined,sizeof(joined),"%s/%s/%s",b->volumes[ix].target,d->name,path)>=PATH_MAX){errno=ENAMETOOLONG;return -1;}
            strcpy(path,joined);return ng_step_links(job,path,0);
        }
        int anchor=ng_child_fd(tid,dir,1);
        if(anchor<0)return -1;
        int rc=ng_mount_location(anchor,here);
        ng_finish(anchor,rc);
        if(rc)return -1;
        unsigned i;
        for(i=0;i<=b->nvol;i++){
            int image=i==b->nvol;
            if(!image && b->volumes[i].kind)continue;
            if(ng_mount_location(image?job->mounts.anchor-1:b->volumes[i].fd,base))continue;
            size_t n=strlen(base);
            if(strncmp(here,base,n)||(here[n]&&here[n]!='/'))continue;
            if(snprintf(joined,sizeof(joined),"%s%s/%s",image?"":b->volumes[i].target,here+n,path)>=PATH_MAX){
                errno=ENAMETOOLONG;return -1;
            }
            strcpy(path,joined);break;
        }
        if(i>b->nvol){errno=EXDEV;return -1;}
    }
    return ng_step_links(job,path,0);
}
/* Only the listener owns these pins. Temporary data has no disk backing.
 * -2 delegates unrelated operations to the ordinary filesystem view. */
static int ng_ram_parent(struct ng_ram_file *head,const char *path){
    const char *slash=strrchr(path,'/');
    if(strlen(slash?slash+1:path)>NAME_MAX){errno=ENAMETOOLONG;return -1;}
    if(!slash)return 0;
    for(;head;head=head->next){
        if(strlen(head->name)!=(size_t)(slash-path)||strncmp(head->name,path,slash-path))continue;
        if(head->directory)return 0;
        errno=ENOTDIR;return -1;
    }
    errno=ENOENT;return -1;
}
static long ng_step_io(int listener,struct seccomp_notif *q,struct ng_go_task *job){
    struct ng_bridge *b=job?job->mounts.bridge:NULL;
    int nr=q->data.nr,pid=q->pid;
    const __u64 *a=q->data.args;
    if(b && (nr==SYS_getdents64 || nr==SYS_fstat || nr==SYS_fchmod)){
        unsigned ix;int cursor=-1;
        struct ng_ram_file *d=ng_step_fd(b,pid,a[0],&ix,&cursor);
        if(!d)return -2;
        if(nr==SYS_getdents64)return ng_step_entries(b->volumes[ix].files,d,cursor,pid,a[1],a[2]);
        if(nr==SYS_fchmod){
            if(b->volumes[ix].readonly){errno=EROFS;return -1;}
            if(job->euid && d->uid!=job->euid){errno=EPERM;return -1;}
            d->mode=a[1]&07777;return 0;
        }
        struct stat st;
        if(ng_host_call(SYS_fstat,d->fd,&st,0,0,0))return -1;
        st.st_mode=(d->directory?S_IFDIR:S_IFREG)|d->mode;st.st_uid=d->uid;st.st_gid=d->gid;
        if(ng_guest_copy(pid,&st,a[1],sizeof(st),1)!=sizeof(st)){errno=EFAULT;return -1;}
        return 0;
    }
    switch(nr){
    case SYS_symlinkat:
    case SYS_openat: case SYS_newfstatat: case SYS_statx: case SYS_faccessat:
    case SYS_faccessat2: case SYS_unlinkat: case SYS_fchownat: case SYS_fchmodat:
    case SYS_mkdirat: case SYS_readlinkat: case SYS_renameat: case SYS_renameat2: case SYS_linkat:break;
    default:return -2;
    }
    char path[PATH_MAX];
    int sym=nr==SYS_symlinkat;
    if(ng_string(pid,a[sym?2:1],path,sizeof(path)))return -1;
    if(!*path)return -2;
    if(ng_step_path(job,pid,a[sym?1:0],path))return -1;
    if(b && (nr==SYS_openat || nr==SYS_newfstatat || nr==SYS_statx || nr==SYS_faccessat || nr==SYS_faccessat2)){
        int follow=nr==SYS_openat?!(a[2]&O_NOFOLLOW):nr==SYS_faccessat?1:!(a[nr==SYS_statx?2:3]&AT_SYMLINK_NOFOLLOW);
        if(follow && ng_step_links(job,path,1))return -1;
    }
    struct ng_ram_file **files=NULL,*file=NULL;
    const char *tail=NULL;
    int ro=0,pin=-1,created=0,secret=-1,ram=-1;
    if(!b){
        for(struct ng_snapshot *v=ng_snapshots;v;v=v->next){
            if(!v->secret)continue;
            size_t n=strlen(v->target);
            if(!strncmp(path,v->target,n)&&path[n]=='/'&&path[n+1]){
                files=&v->files;tail=path+n+1;break;
            }
        }
    }else{
        for(unsigned i=0;i<b->nvol;i++){
            __typeof__(b->volumes[0]) *v=&b->volumes[i];
            if(!v->kind && ng_deepest_mount(b,path)==(int)i)return -2;
            if(!v->kind)continue;
            size_t n=strlen(v->target);
            if(strncmp(path,v->target,n)||(path[n]&&path[n]!='/'))continue;
            if(v->kind=='T'){
                ram=i;ro=v->readonly;tail=path+n+(path[n]!=0);files=&v->files;
            }else{
                if(path[n]){errno=ENOTDIR;return -1;}
                pin=v->fd;ro=v->readonly;
                if(v->kind=='S')secret=i;
            }
            break;
        }
    }
    if(!files && pin<0)return -2;
    if(ram>=0 && ro && (nr==SYS_mkdirat || nr==SYS_symlinkat || nr==SYS_unlinkat ||
       nr==SYS_fchmodat || nr==SYS_fchownat || nr==SYS_renameat || nr==SYS_renameat2 ||
       nr==SYS_linkat || (nr==SYS_openat && (a[2]&(O_CREAT|O_TRUNC|O_ACCMODE))))){
        errno=EROFS;return -1;
    }
    if(files){
        if(!strcmp(tail,".") || !strcmp(tail,"..") || (ram<0 && strchr(tail,'/'))){errno=EINVAL;return -1;}
        if(ng_ram_parent(*files,tail))return -1;
        struct ng_ram_file *parent=NULL;
        if(ram>=0 && *tail){
            const char *last=strrchr(tail,'/');
            size_t plen=last?(size_t)(last-tail):0;
            for(parent=*files;parent;parent=parent->next)
                if(strlen(parent->name)==plen&&!strncmp(parent->name,tail,plen))break;
        }
        while(*files && strcmp((*files)->name,tail))files=&(*files)->next;
        file=*files;
        int mkdir=nr==SYS_mkdirat && ram>=0;
        if(parent && job->euid){
            int bits=ng_ram_bits(parent,job);
            int remove=nr==SYS_unlinkat||nr==SYS_renameat||nr==SYS_renameat2;
            if(!(bits&1) || ((remove||mkdir||sym||(!file&&nr==SYS_openat&&(a[2]&O_CREAT)))&&!(bits&2))){errno=EACCES;return -1;}
            if(remove && file && (parent->mode&01000) && job->euid!=parent->uid && job->euid!=file->uid){errno=EPERM;return -1;}
        }
        if(sym && ram<0){errno=EPERM;return -1;}
        if(sym && file){errno=EEXIST;return -1;}
        if((nr==SYS_openat && (a[2]&O_CREAT)) || mkdir || sym || !*tail){
            if(file && (mkdir || (nr==SYS_openat && (a[2]&O_CREAT) && (a[2]&O_EXCL)))){errno=EEXIST;return -1;}
            if(!file){
                if(ram>=0 && *tail && b->volumes[ram].inodes){
                    uint64_t count=1; /* mount root, even before its first stat */
                    for(struct ng_ram_file *it=b->volumes[ram].files;it;it=it->next)
                        if(*it->name)count++;
                    if(count>=b->volumes[ram].inodes){errno=ENOSPC;return -1;}
                }
                int fd=ng_host_call(SYS_memfd_create,"ng-step",MFD_CLOEXEC|MFD_ALLOW_SEALING,0,0,0);
                if(fd<0)return -1;
                created=1;
                file=calloc(1,sizeof(*file));
                if(!file)return ng_finish(fd,-1);
                file->directory=mkdir||!*tail;
                file->mode=!*tail?01777:(mkdir?a[2]:a[3])&0777;
                if(job && *tail){file->uid=job->euid;file->gid=job->egid;}
                file->fd=fd;strcpy(file->name,tail);
                if(sym){
                    char value[PATH_MAX];
                    if(!*tail||ng_string(pid,a[0],value,sizeof(value))||!*value){ng_ram_free(file);errno=EINVAL;return -1;}
                    file->link=strdup(value);if(!file->link){ng_ram_free(file);return -1;}
                    file->mode=0777;*files=file;return 0;
                }
                if(ng_ram_inherit(parent,file)){ng_ram_free(file);return -1;}
                *files=file;
                if(mkdir){if(!*tail){errno=EEXIST;return -1;}return 0;}
            }
        }
        if(!file){errno=ENOENT;return -1;}
        pin=file->fd;
    }
    struct stat st;
    if(ng_host_call(SYS_fstat,pin,&st,0,0,0))return -1;
    if(file)st.st_mode=(file->directory?S_IFDIR:file->link?S_IFLNK:S_IFREG)|file->mode;
    if(file && file->link)st.st_size=strlen(file->link);
    st.st_uid=file?file->uid:0;st.st_gid=file?file->gid:0;
    if(secret>=0){
        st.st_mode=S_IFREG|b->volumes[secret].mode;
        st.st_uid=b->volumes[secret].uid;
        st.st_gid=b->volumes[secret].gid;
    }
    if(job && job->euid && (secret>=0||ram>=0)){
        int bits=file?ng_ram_bits(file,job):(st.st_mode>>(job->euid==st.st_uid?6:ng_step_group(job,st.st_gid)?3:0))&7;
        int need=0;
        if(nr==SYS_openat && !created && !(a[2]&O_PATH))
            need=((a[2]&O_ACCMODE)==O_RDWR?6:(a[2]&O_ACCMODE)==O_WRONLY?2:4)|((a[2]&O_TRUNC)?2:0);
        if(nr==SYS_faccessat||nr==SYS_faccessat2)need=a[2]&7;
        if(need&~bits){errno=EACCES;return -1;}
        if(nr==SYS_fchownat || (nr==SYS_fchmodat && job->euid!=st.st_uid)){errno=EPERM;return -1;}
    }
    switch(nr){
    case SYS_openat:{
        if(ro && (a[2]&(O_CREAT|O_ACCMODE|O_TRUNC|O_APPEND))){errno=EROFS;return -1;}
        if(file && file->link){errno=ELOOP;return -1;}
        int directory=file&&file->directory;
        if(directory && (a[2]&(O_ACCMODE|O_TRUNC))){errno=EISDIR;return -1;}
        if(!directory && (a[2]&O_DIRECTORY)){errno=ENOTDIR;return -1;}
        if(!directory && !S_ISREG(st.st_mode)){errno=ENXIO;return -1;}
        if(directory){
            struct ng_cursor *c=calloc(1,sizeof(*c));
            if(!c)return -1;
            c->fd=ng_host_call(SYS_memfd_create,"ng-dir",MFD_CLOEXEC,0,0,0);
            if(c->fd<0){free(c);return -1;}
            c->next=file->cursors;file->cursors=c;
            pin=c->fd;
        }
        char name[64];snprintf(name,sizeof(name),"/proc/self/fd/%d",pin);
        int fd=(directory || (created && ram<0))?fcntl(pin,F_DUPFD_CLOEXEC,3):ng_host_call(SYS_openat,AT_FDCWD,name,(a[2]&~(O_NOFOLLOW|O_CREAT|O_EXCL|O_APPEND))|O_CLOEXEC,0,0);
        if(fd<0)return -1;
        if((a[2]&O_APPEND) && !directory && fcntl(fd,F_SETFL,fcntl(fd,F_GETFL)|O_APPEND)<0)return ng_finish(fd,-1);
        struct seccomp_notif_addfd add={.id=q->id,.srcfd=fd,.newfd_flags=a[2]&O_CLOEXEC,.flags=SECCOMP_ADDFD_FLAG_SEND};
        return ng_finish(fd,ioctl(listener,SECCOMP_IOCTL_NOTIF_ADDFD,&add));
    }
    case SYS_newfstatat:
        if(ng_guest_copy(pid,&st,a[2],sizeof(st),1)!=sizeof(st)){errno=EFAULT;return -1;}return 0;
    case SYS_statx:{
        struct statx sx={0};
        if(ng_host_call(SYS_statx,pin,"",AT_EMPTY_PATH,a[3],&sx))return -1;
        sx.stx_size=st.st_size;
        sx.stx_mode=st.st_mode;sx.stx_uid=st.st_uid;sx.stx_gid=st.st_gid;
        if(ng_guest_copy(pid,&sx,a[4],sizeof(sx),1)!=sizeof(sx)){errno=EFAULT;return -1;}return 0;
    }
    case SYS_faccessat: case SYS_faccessat2:
        if(ro && (a[2]&W_OK)){errno=EROFS;return -1;}
        if((a[2]&X_OK)&&!(st.st_mode&0111)){errno=EACCES;return -1;}return 0;
    case SYS_readlinkat:
        if(file && file->link && a[3]){
            size_t len=strlen(file->link);if(len>a[3])len=a[3];
            if(ng_guest_copy(pid,file->link,a[2],len,1)!=len){errno=EFAULT;return -1;}
            return len;
        }
        errno=EINVAL;return -1;
    case SYS_unlinkat:
        if(!file || !*tail)break;
        if(file->directory!=!!(a[2]&AT_REMOVEDIR)){errno=file->directory?EISDIR:ENOTDIR;return -1;}
        if(file->directory){
            size_t n=strlen(tail);
            for(struct ng_ram_file *f=b->volumes[ram].files;f;f=f->next)
                if(!strncmp(tail,f->name,n)&&f->name[n]=='/'){errno=ENOTEMPTY;return -1;}
        }
        *files=file->next;file->next=NULL;ng_ram_free(file);return 0;
    case SYS_fchmodat:if(file){file->mode=a[2]&0777;return 0;}break;
    case SYS_fchownat:if(file){if((uid_t)a[2]!=(uid_t)-1)file->uid=a[2];if((gid_t)a[3]!=(gid_t)-1)file->gid=a[3];return 0;}break;
    case SYS_renameat:case SYS_renameat2:{
        if(ram<0 || !*tail){errno=EXDEV;return -1;}
        char dst[PATH_MAX];
        if(ng_string(pid,a[3],dst,sizeof(dst))||ng_step_path(job,pid,a[2],dst))return -1;
        __typeof__(b->volumes[0]) *v=&b->volumes[ram];
        size_t n=strlen(v->target);
        if(ng_deepest_mount(b,dst)!=ram||strncmp(dst,v->target,n)||dst[n]!='/'||!dst[n+1]){errno=EXDEV;return -1;}
        if(nr==SYS_renameat2 && (a[4]&~1UL)){errno=EINVAL;return -1;}
        if(ng_ram_parent(v->files,dst+n+1))return -1;
        const char *newname=dst+n+1;
        size_t len=strlen(tail);
        if(file->directory){
            if(!strncmp(newname,tail,len)&&newname[len]=='/'){errno=EINVAL;return -1;}
            for(struct ng_ram_file *f=v->files;f;f=f->next)
                if(!strncmp(f->name,tail,len)&&f->name[len]=='/' && strlen(newname)+strlen(f->name+len)>=PATH_MAX){errno=ENAMETOOLONG;return -1;}
        }
        struct ng_ram_file **other=&v->files;
        while(*other && strcmp((*other)->name,dst+n+1))other=&(*other)->next;
        if(*other){
            if(nr==SYS_renameat2 && (a[4]&1)){errno=EEXIST;return -1;}
            if(*other==file)return 0;
            if(file->directory && !(*other)->directory){errno=ENOTDIR;return -1;}
            if((*other)->directory){errno=EISDIR;return -1;}
            struct ng_ram_file *old=*other;*other=old->next;old->next=NULL;ng_ram_free(old);
        }
        if(file->directory){
            for(struct ng_ram_file *f=v->files;f;f=f->next)
                if(!strncmp(f->name,tail,len)&&f->name[len]=='/'){
                    memmove(f->name+strlen(newname),f->name+len,strlen(f->name+len)+1);
                    memcpy(f->name,newname,strlen(newname));
                }
        }
        strcpy(file->name,newname);return 0;
    }
    case SYS_linkat:errno=EXDEV;return -1;
    }
    errno=ro?EROFS:EBUSY;return -1;
}
/* The IPv4 profile cannot reach link-local IPv6 resolvers. Keep the
 * space's IPv4 nameservers in order, without changing its own file. */
static int ng_job_dns(int source,int embedded) {
    char buf[8193],*save=NULL;
    ssize_t n=read(source,buf,sizeof(buf)-1);
    ng_finish(source,n);
    if(n<0) return -1;
    buf[n]=0;
    int fd=ng_host_call(SYS_memfd_create,"ng-resolv",MFD_CLOEXEC|MFD_ALLOW_SEALING,0,0,0);
    if(fd<0) return -1;
    if(embedded && dprintf(fd,"nameserver 127.0.0.11\noptions ndots:0\n")<0) return ng_finish(fd,-1);
    if(!embedded) for(char *s=strtok_r(buf,"\n",&save);s;s=strtok_r(NULL,"\n",&save)) {
        char ip[64];
        unsigned a,b,c,d;
        char tail;
        if(sscanf(s," nameserver %63s",ip)==1 && sscanf(ip,"%3u.%3u.%3u.%3u%c",&a,&b,&c,&d,&tail)==4 &&
           (a|b|c|d)<=255 && dprintf(fd,"nameserver %u.%u.%u.%u\n",a,b,c,d)<0) return ng_finish(fd,-1);
    }
    if(lseek(fd,0,SEEK_SET)<0 || fcntl(fd,F_ADD_SEALS,F_SEAL_SHRINK|F_SEAL_GROW|F_SEAL_WRITE|F_SEAL_SEAL)<0)
        return ng_finish(fd,-1);
    return fd;
}
/* Only expose guest-owned attributes. Never enumerate Android labels or
 * internal inode keys. All operations use the same pinned object. */
static int ng_job_permit(struct ng_go_task *j,int fd,const struct stat *s,int want){
    if(!j->euid || !want)return 0;
    int bits=(s->st_mode>>(j->euid==s->st_uid?6:ng_step_group(j,s->st_gid)?3:0))&7;
    if(j->euid!=s->st_uid){
        struct ng_acl acl;
        int n=ng_acl_op(fd,0,0,&acl,sizeof(acl),0);
        if(n<0 && errno!=ENODATA && errno!=ENOTSUP)return -1;
        if(n>0){
            int mask=(s->st_mode>>3)&7,matched=0;
            bits=s->st_mode&7;
            for(int i=0;i<(n-4)/8;i++){
                struct ng_entry e=acl.entries[i];
                if(e.tag==2 && e.id==j->euid){bits=e.bits&mask;break;}
                if((e.tag==4 || e.tag==8) && ng_step_group(j,e.tag==4?s->st_gid:e.id)){
                    if(!matched)bits=0;
                    matched=1;
                    if((e.bits&mask&want)==want)bits=want;
                }
            }
        }
    }
    if((bits&want)==want)return 0;
    errno=EACCES;return -1;
}

/* The daemon and its layer unpacker operate outside an OCI job. Pin
 * objects through the guest walker, never through an Android pathname. */
static int ng_layer_attr_fd(pid_t pid,const __u64 *a,int change){
    char path[PATH_MAX];
    if(ng_string(pid,a[0],path,sizeof(path)))return -1;
    if(!*path){errno=ENOENT;return -1;}
    struct ng_guest_mount *view=ng_go_mount(pid);
    if((!view||!view->rooted) && ng_snapshot_path(pid,AT_FDCWD,path,change)<0)return -1;
    int parent=view && view->rooted?ng_mount_parent(view->anchor-1,pid,AT_FDCWD,path,1):
        ng_child_base(pid,AT_FDCWD,path);
    if(parent==-1)return -1;
    char ref[32];
    int fd=ng_reference(parent,path,ref)?ng_guest_open(ref,O_RDONLY|O_CLOEXEC,0):
        openat(parent,path,O_RDONLY|O_NONBLOCK|O_NOFOLLOW|O_CLOEXEC);
    if(parent>=0)ng_finish(parent,fd);
    if(fd<0 && errno==ELOOP)errno=change?EPERM:ENODATA;
    return fd;
}

static int ng_job_attr_fd(struct ng_go_task *j,pid_t pid,int nr,const __u64 *a,int change,struct ng_ram_file **ram){
    if(!j)return ng_layer_attr_fd(pid,a,change);
    struct ng_bridge *b=j->mounts.bridge;
    int image=j->mounts.anchor-1;
    if(!b || image<0){errno=EPERM;return -1;}
    if(nr==SYS_fgetxattr || nr==SYS_fsetxattr || nr==SYS_flistxattr || nr==SYS_fremovexattr){
        unsigned index;
        *ram=ng_step_fd(b,pid,a[0],&index,NULL);
        if(*ram && change && b->volumes[index].readonly){errno=EROFS;return -1;}
        if(*ram)return fcntl((*ram)->fd,F_DUPFD_CLOEXEC,3);
        int fd=ng_child_fd(pid,a[0],0);
        if(fd<0)return -1;
        if(b->build_step){
            struct stat st,pin;
            if(ng_host_call(SYS_fstat,fd,&st,0,0,0))return ng_finish(fd,-1);
            for(unsigned i=0;i<b->nvol;i++){
                char kind=b->volumes[i].kind;
                if(kind!='S' && kind!='F')continue;
                if(ng_host_call(SYS_fstat,b->volumes[i].fd,&pin,0,0,0))continue;
                if(st.st_dev!=pin.st_dev || st.st_ino!=pin.st_ino)continue;
                if(change || kind=='S'){errno=change?EROFS:ENODATA;return ng_finish(fd,-1);}
                return fd;
            }
        }
        char here[PATH_MAX],base[PATH_MAX];
        if(ng_mount_location(fd,here))return ng_finish(fd,-1);
        /* Promoted files live in the inode store. Resolve its validated
         * guest name before testing membership in any mount. */
        size_t prefix=g_ddnatv_root_len;
        if(prefix && !strncmp(here,g_ddnatv_root,prefix) &&
           !strncmp(here+prefix,"/var/lib/ng-inode/objects/",26)){
            ssize_t len=ng_display_inode_name(here+prefix,strlen(here+prefix),sizeof(here)-prefix-1);
            if(len<0){errno=ESTALE;return ng_finish(fd,-1);}
            here[prefix+len]=0;
        }
        for(unsigned i=0;i<=b->nvol;i++){
            int img=i==b->nvol;
            if(!img && b->volumes[i].kind)continue;
            if(ng_mount_location(img?image:b->volumes[i].fd,base))continue;
            size_t n=strlen(base);
            if(strncmp(here,base,n)||(here[n]&&here[n]!='/'))continue;
            if(change && (img?!b->writable_image:b->volumes[i].readonly)){
                errno=EROFS;return ng_finish(fd,-1);
            }
            return fd;
        }
        errno=ENOTSUP;return ng_finish(fd,-1);
    }
    char path[PATH_MAX],ref[32];
    if(ng_string(pid,a[0],path,sizeof(path)))return -1;
    if(!*path){errno=ENOENT;return -1;}
    if(ng_step_path(j,pid,AT_FDCWD,path))return -1;
    int follow=nr==SYS_getxattr || nr==SYS_setxattr || nr==SYS_listxattr || nr==SYS_removexattr;
    int ix=ng_deepest_mount(b,path);
    if(ix>=0 && b->volumes[ix].kind=='T'){
        if(follow && ng_step_links(j,path,1))return -1;
    }else if(*path=='/' && ng_image_resolve(image,path,follow,b))return -1;
    ix=ng_deepest_mount(b,path);
    if(ix>=0 && b->volumes[ix].kind){
        __typeof__(b->volumes[0]) *v=&b->volumes[ix];
        const char *tail=path+strlen(v->target);
        if(v->kind=='T'){
            if(change && v->readonly){errno=EROFS;return -1;}
            if(*tail)tail++;
            for(*ram=v->files;*ram;*ram=(*ram)->next){
                if(strcmp((*ram)->name,tail))continue;
                if((*ram)->link){errno=change?EPERM:ENODATA;return -1;}
                return fcntl((*ram)->fd,F_DUPFD_CLOEXEC,3);
            }
            errno=ENOENT;return -1;
        }
        if(*tail){errno=ENOTDIR;return -1;}
        if(change){errno=EROFS;return -1;}
        if(v->kind!='F'){errno=ENODATA;return -1;}
        return fcntl(v->fd,F_DUPFD_CLOEXEC,3);
    }
    int root=ng_volume_at(b,pid,AT_FDCWD,path);
    if(change && (root<0?!b->writable_image:ng_readonly_volume(b,root))){errno=EROFS;return -1;}
    int parent=ng_mount_parent(root<0?image:root,pid,AT_FDCWD,path,1);
    if(parent<0)return -1;
    int fd=ng_reference(parent,path,ref)?ng_guest_open(ref,O_RDONLY|O_CLOEXEC,0):
        ng_store_open(parent,path,O_RDONLY|O_NOFOLLOW|O_NONBLOCK|O_CLOEXEC);
    if(fd<0 && errno==ELOOP && !follow)errno=change?EPERM:ENODATA;
    return ng_finish(parent,fd);
}

/* Android memfd does not necessarily accept user attributes. Attach them
 * to the guest inode, shared by every open and discarded with the step. */
static int ng_ram_attr(struct ng_ram_file *f,const char *key,int op,char *buf,size_t size,unsigned flags){
    if(!key){
        size_t total=0;
        for(struct ng_ram_attr *v=f->attrs;v;v=v->next){
            size_t n=strlen(v->name)+1;
            if(n>65536-total){errno=E2BIG;return -1;}
            if(size && n>size-total){errno=ERANGE;return -1;}
            if(size)memcpy(buf+total,v->name,n);
            total+=n;
        }
        return total;
    }
    struct ng_ram_attr **p=&f->attrs;
    size_t used=0;
    for(struct ng_ram_attr *v=f->attrs;v;v=v->next){
        if(strcmp(v->name,key))used+=sizeof(*v)+v->size;
    }
    while(*p && strcmp((*p)->name,key))p=&(*p)->next;
    struct ng_ram_attr *old=*p;
    if(op!=1 && !old){errno=ENODATA;return -1;}
    if(!op){
        if(size && old->size>size){errno=ERANGE;return -1;}
        if(size)memcpy(buf,old->data,old->size);
        return old->size;
    }
    if(op==2){*p=old->next;free(old);return 0;}
    if(flags&~(XATTR_CREATE|XATTR_REPLACE)){errno=EINVAL;return -1;}
    if((flags&XATTR_CREATE)&&old){errno=EEXIST;return -1;}
    if((flags&XATTR_REPLACE)&&!old){errno=ENODATA;return -1;}
    if(used+sizeof(*old)+size>262144){errno=ENOSPC;return -1;}
    struct ng_ram_attr *v=malloc(sizeof(*v)+size);
    if(!v)return -1;
    v->next=old?old->next:NULL;
    strcpy(v->name,key);
    v->size=size;
    memcpy(v->data,buf,size);
    *p=v;free(old);return 0;
}
static int ng_job_attr(struct ng_go_task *j,pid_t pid,int nr,const __u64 *a){
    static const char prefix[]="user.ng.oci.";
    static const char *const keys[]={"system.posix_acl_access","system.posix_acl_default"};
    int list=nr==SYS_listxattr || nr==SYS_llistxattr || nr==SYS_flistxattr;
    int op=(nr==SYS_setxattr||nr==SYS_lsetxattr||nr==SYS_fsetxattr)?1:
           (nr==SYS_removexattr||nr==SYS_lremovexattr||nr==SYS_fremovexattr)?2:0;
    char key[256],stored[256];
    static const char capkey[]="user.ng.filecap.v1";
    int acl=-1,cap=0;
    if(!list){
        if(ng_string(pid,a[1],key,sizeof(key)))return -1;
        if(!strcmp(key,keys[0]))acl=0;
        else if(!strcmp(key,keys[1]))acl=1;
        else if(!strcmp(key,"security.capability")){
            cap=1;strcpy(stored,capkey);
            if(op && j && (j->euid || !j->mounts.bridge || !j->mounts.bridge->can_setfcap)){
                errno=EPERM;return -1;
            }
            if(op==1 && a[3]!=20 && a[3]!=24){errno=EINVAL;return -1;}
        }
        else if(strncmp(key,"user.",5)||!key[5]){errno=ENOTSUP;return -1;}
        else if(snprintf(stored,sizeof(stored),"%s%s",prefix,key+5)>=sizeof(stored)){errno=ERANGE;return -1;}
    }
    size_t n=op==2?0:a[list?2:3];
    if(n>65536 && op){errno=E2BIG;return -1;}
    if(n>65536)n=65536;
    struct ng_ram_file *ram=NULL;
    int fd=ng_job_attr_fd(j,pid,nr,a,op,&ram);
    if(fd<0)return list && errno==ENODATA?0:-1;
    struct stat st;
    if(fstat(fd,&st))return ng_finish(fd,-1);
    if(!S_ISDIR(st.st_mode)&&!S_ISREG(st.st_mode)){errno=ENOTSUP;return ng_finish(fd,-1);}
    if(ram){
        st.st_uid=ram->uid;st.st_gid=ram->gid;
        st.st_mode=(ram->directory?S_IFDIR:S_IFREG)|ram->mode;
        if(acl==1 && !ram->directory){errno=op==1?EACCES:ENODATA;return ng_finish(fd,-1);}
    }
    if(j && acl>=0 && op && j->euid && j->euid!=st.st_uid){errno=EPERM;return ng_finish(fd,-1);}
    if(j && !cap && acl<0 && !list && j->euid){
        int want=op?W_OK:R_OK;
        if(ram){
            int bits=ng_ram_bits(ram,j);
            if(!(bits&want)){errno=EACCES;return ng_finish(fd,-1);}
        }else if(ng_job_permit(j,fd,&st,want))return ng_finish(fd,-1);
    }
    char *buf=malloc(list?65632:n+1);
    if(!buf)return ng_finish(fd,-1);
    int rc=-1;
    if(op==1 && n && ng_guest_copy(pid,buf,a[2],n,0)!=n){errno=EFAULT;goto out;}
    if(cap && op==1){
        uint32_t magic;memcpy(&magic,buf,4);
        if((magic&~1u)!=(n==20?0x02000000u:0x03000000u)){errno=EINVAL;goto out;}
    }
    if(ram){
        mode_t mode=ram->mode;
        if(op==1 && acl>=0 && ng_validate_acl((struct ng_acl*)buf,n,&mode)){errno=EINVAL;goto out;}
        rc=ng_ram_attr(ram,list?NULL:key,op,buf,n,a[4]);
        if(acl==0 && rc>=0){
            if(op==1)ram->mode=mode;
            else if(!op && n)ng_ram_mask((struct ng_acl*)buf,rc,mode,0);
        }
    }else if(list){
        int len=ng_host_call(SYS_flistxattr,fd,buf,65536,0,0);
        if(len<0)goto out;
        rc=0;
        for(int i=0;i<len;){
            size_t k=strlen(buf+i)+1;
            if(!strncmp(buf+i,prefix,sizeof(prefix)-1)){
                size_t tail=k-(sizeof(prefix)-1);
                memcpy(buf+rc,"user.",5);
                memmove(buf+rc+5,buf+i+sizeof(prefix)-1,tail);
                rc+=5+tail;
            }
            i+=k;
        }
        if(ng_attr_read(fd,NULL,capkey,NULL,0)>=0){
            strcpy(buf+rc,"security.capability");rc+=sizeof("security.capability");
        }
        for(int d=0;d<2;d++)if(ng_acl_op(fd,d,0,NULL,0,0)>=0){
            strcpy(buf+rc,keys[d]);rc+=strlen(keys[d])+1;
        }
        if(n && n<rc){errno=ERANGE;rc=-1;}
    }else{
        if(acl>=0)rc=ng_acl_op(fd,acl,op,buf,n,a[4]);
        else if(op==2)rc=ng_host_call(SYS_fremovexattr,fd,stored,0,0,0);
        else if(op)rc=ng_attr_write(fd,NULL,stored,buf,n,a[4]);
        else rc=ng_attr_read(fd,NULL,stored,buf,n);
    }
    if(!op && n && rc>0 && ng_guest_copy(pid,buf,a[list?1:2],rc,1)!=rc){errno=EFAULT;rc=-1;}
out:
    free(buf);return ng_finish(fd,rc);
}
/* Only pinned directory mounts in this OCI job participate. Do not call
 * mount(2) on Android, or import arbitrary guest pathnames as host paths. */
static int ng_mount_descendant(const char *path,const char *base){
    size_t n=strlen(base);
    return !strncmp(path,base,n) && path[n]=='/';
}
/* Supervisor serializes all changes. Peer membership requires an explicit
 * shared transition on the same volume within this supervisor. */
static unsigned ng_mount_serial;
static int ng_peer_id(struct ng_bridge *self,int fd){
    struct stat st;
    if(ng_host_call(SYS_fstat,fd,&st,0,0,0))return -1;
    for(struct ng_go_task *t=ng_go_tasks;t;t=t->next){
        struct ng_bridge *b=t->mounts.bridge;
        if(!b || b==self || b->build_step)continue;
        for(unsigned i=0;i<b->nvol;i++){
            __typeof__(b->volumes[0]) *v=&b->volumes[i];
            struct stat peer;
            if(v->kind || v->dynamic || (!v->peer && !v->master))continue;
            if(!ng_host_call(SYS_fstat,v->fd,&peer,0,0,0) &&
               peer.st_dev==st.st_dev && peer.st_ino==st.st_ino)return v->peer?v->peer:v->master;
        }
    }
    return ++ng_mount_serial;
}
struct ng_fanout {
    struct ng_bridge *b;
    struct ng_fanout *next;
    unsigned n,remove;
};
static void ng_finish_mounts(struct ng_fanout *list,int commit){
    while(list){
        struct ng_fanout *item=list;
        list=item->next;
        struct ng_bridge *b=item->b;
        if(!commit){
            while(item->n>b->nvol)close(b->volumes[--item->n].fd);
        }else if(item->remove){
            unsigned n=0;
            for(unsigned i=0;i<b->nvol;i++){
                if(item->remove&(1u<<i))close(b->volumes[i].fd);
                else b->volumes[n++]=b->volumes[i];
            }
            memset(b->volumes+n,0,(b->nvol-n)*sizeof(b->volumes[0]));
            b->nvol=n;
        }else if(item->n>b->nvol){
            b->nvol=item->n;b->nested=1;ng_order_mounts(b);
        }
        free(item);
    }
}
static struct ng_fanout *ng_mount_views(struct ng_bridge *self,int group){
    struct ng_fanout *head=calloc(1,sizeof(*head));
    if(!head)return NULL;
    head->b=self;head->n=self->nvol;
    if(group)for(struct ng_go_task *t=ng_go_tasks;t;t=t->next){
        struct ng_bridge *b=t->mounts.bridge;
        if(!b || b->build_step)continue;
        struct ng_fanout *p=head;
        while(p && p->b!=b)p=p->next;
        if(p)continue;
        for(unsigned i=0;i<b->nvol;i++){
            if(b->volumes[i].peer!=group && b->volumes[i].master!=group)continue;
            p=calloc(1,sizeof(*p));
            if(!p){ng_finish_mounts(head,0);return NULL;}
            p->b=b;p->n=b->nvol;p->next=head->next;head->next=p;
            break;
        }
    }
    return head;
}
static int ng_local_mount(struct ng_go_task *j,pid_t pid,int nr,const __u64 *a){
    struct ng_bridge *b=j->mounts.bridge;
    if(j->euid || !b || !b->mount_admin || b->build_step){errno=EPERM;return -1;}
    char dst[128],src[128];
    if(ng_string(pid,a[nr==SYS_mount?1:0],dst,sizeof(dst)))return -1;
    if(dst[0]!='/' || dst[strlen(dst)-1]=='/' || strstr(dst,"//") || strstr(dst,"/.") ||
       strpbrk(dst," \t\n\\")){errno=EINVAL;return -1;}
    int at=ng_deepest_mount(b,dst);
    int exact=at>=0 && !strcmp(dst,b->volumes[at].target);
    if(nr==SYS_umount2){
        if(!exact || !b->volumes[at].dynamic || (a[1]&~(unsigned long)MNT_DETACH)){errno=EINVAL;return -1;}
        unsigned event=b->volumes[at].event;
        int peer=b->volumes[at].peer;
        struct ng_fanout *views=ng_mount_views(b,peer);
        if(!views)return -1;
        for(struct ng_fanout *view=views;view;view=view->next){
        struct ng_bridge *b=view->b;
        unsigned remove=0;
        for(unsigned i=0;i<b->nvol;i++){
            if((view!=views || i!=(unsigned)at) && (!peer || event!=b->volumes[i].event ||
               (peer!=b->volumes[i].peer && peer!=b->volumes[i].master)))continue;
            remove|=1u<<i;
            for(unsigned k=0;k<b->nvol;k++){
                if(!ng_mount_descendant(b->volumes[k].target,b->volumes[i].target))continue;
                if(!a[1] || !b->volumes[k].dynamic){ng_finish_mounts(views,0);errno=EBUSY;return -1;}
                remove|=1u<<k;
            }
        }
        view->remove=remove;
        }
        ng_finish_mounts(views,1);return 0;
    }
    unsigned long op=a[3]&~(unsigned long)MS_REC;
    int recursive=(a[3]&MS_REC)!=0;
    if(op==MS_PRIVATE || op==MS_SLAVE || op==MS_SHARED){
        if(!exact){errno=EINVAL;return -1;}
        for(unsigned i=0;i<b->nvol;i++){
            __typeof__(b->volumes[0]) *v=&b->volumes[i];
            if(i!=(unsigned)at && !(recursive && ng_mount_descendant(v->target,dst)))continue;
            if(op==MS_PRIVATE)v->master=v->peer=0;
            if(op==MS_SHARED && !v->peer){
                int id=v->dynamic || v->kind ? ++ng_mount_serial : ng_peer_id(b,v->fd);
                if(id<0)return -1;
                v->peer=id;
            }
            if(op==MS_SLAVE && v->peer){v->master=v->peer;v->peer=0;}
        }
        return 0;
    }
    if(op!=MS_BIND){errno=EOPNOTSUPP;return -1;}
    if(exact){errno=EBUSY;return -1;}
    if(ng_string(pid,a[0],src,sizeof(src)))return -1;
    int from=ng_deepest_mount(b,src);
    if(from<0 || strcmp(src,b->volumes[from].target) || b->volumes[from].kind ||
       ng_mount_descendant(dst,src)){errno=EINVAL;return -1;}
    const char *tail=at<0?dst:dst+strlen(b->volumes[at].target);
    int dir=ng_dir_beneath(at<0?j->mounts.anchor-1:b->volumes[at].fd,tail);
    if(dir<0)return -1;
    close(dir);
    for(unsigned i=0;i<b->nvol;i++)if(ng_mount_descendant(b->volumes[i].target,dst)){errno=EBUSY;return -1;}
    unsigned old=b->nvol;
    int group=at<0?0:b->volumes[at].peer;
    struct ng_fanout *views=ng_mount_views(b,group);
    if(!views)return -1;
    /* Stage the complete fan-out before publishing any descriptor. */
    for(unsigned k=0;k<old;k++){
        __typeof__(b->volumes[0]) *source=&b->volumes[k];
        if(k!=(unsigned)from && !(recursive && ng_mount_descendant(source->target,src)))continue;
        if(source->kind){errno=EOPNOTSUPP;goto fail;}
        unsigned event=++ng_mount_serial;
        int share=source->peer?source->peer:group?++ng_mount_serial:0;
        for(struct ng_fanout *view=views;view;view=view->next){
        struct ng_bridge *b=view->b;
        unsigned n=view->n;
        for(int i=view==views?-1:0;i<(int)b->nvol;i++){
            int slave=0;
            if(view!=views || i!=at){
                if(i<0 || !group)continue;
                slave=b->volumes[i].master==group;
                if(!slave && b->volumes[i].peer!=group)continue;
            }
            if(n>=16){errno=ENOSPC;goto fail;}
            __typeof__(b->volumes[0]) *v=&b->volumes[n];
            *v=*source;
            if(i>=0 && b->volumes[i].readonly)v->readonly=1;
            v->dynamic=1;v->event=event;
            v->peer=slave?0:share;
            v->master=slave?share:source->master;
            char name[128];
            int len=snprintf(name,sizeof(name),"%s%s%s",i<0?"":b->volumes[i].target,tail,source->target+strlen(src));
            if(len<0 || len>=sizeof(name)){errno=ENAMETOOLONG;goto fail;}
            for(unsigned x=0;x<n;x++)if(!strcmp(name,b->volumes[x].target)){errno=EBUSY;goto fail;}
            strcpy(v->target,name);
            v->fd=fcntl(source->fd,F_DUPFD_CLOEXEC,3);
            if(v->fd<0)goto fail;
            view->n=++n;
        }
        }
    }
    ng_finish_mounts(views,1);
    return 0;
fail:
    ng_finish_mounts(views,0);
    return -1;
}
#endif
#ifndef NG_SCOPED_ABI
#include <sys/inotify.h>
/* Android 可允许 inotify 却拒绝读取 sysctl。仅在只读查询被拒绝时，
 * 用客体已有的普通文件测一个保守下界。限制扫描量，不探到宿主耗尽；
 * 不持有测试监听，不改变后续内核对每个 watch 的权限和配额判定。 */
static int ng_watch_capacity(void) {
    static int measured;
    if(!measured) {
        DIR *bin=opendir("/usr/bin");
        if(!bin)return -1;
        int fd=inotify_init1(IN_CLOEXEC|IN_NONBLOCK);
        if(fd<0){closedir(bin);return -1;}
        int count=0;
        for(int i=0;i<4096;i++) {
            struct dirent *e=readdir(bin);
            if(!e)break;
            if(e->d_type!=DT_REG)continue;
            char name[320];
            snprintf(name,sizeof(name),"/proc/self/fd/%d/%s",dirfd(bin),e->d_name);
            int wd=ng_host_call(SYS_inotify_add_watch,fd,name,IN_ATTRIB|IN_DONT_FOLLOW|IN_MASK_CREATE,0,0);
            if(wd>=0)count++;
            else if(errno==ENOSPC)break;
        }
        close(fd);
        closedir(bin);
        if(!count){errno=EACCES;return -1;}
        measured=count;
    }
    int fd=ng_host_call(SYS_memfd_create,"ng-watch-capacity",MFD_CLOEXEC|MFD_ALLOW_SEALING,0,0,0);
    if(fd<0)return -1;
    if(dprintf(fd,"%d\n",measured)<0 ||
       fcntl(fd,F_ADD_SEALS,F_SEAL_WRITE|F_SEAL_GROW|F_SEAL_SHRINK|F_SEAL_SEAL))
        return ng_finish(fd,-1);
    char name[64];
    snprintf(name,sizeof(name),"/proc/self/fd/%d",fd);
    return ng_finish(fd,ng_store_open(AT_FDCWD,name,O_RDONLY|O_CLOEXEC));
}
#endif
static long ng_static_request(int listener, struct seccomp_notif *q, unsigned *flags,const char *executable) {
    const int nr=q->data.nr;
    const __u64 *a=q->data.args;
    pid_t pid=q->pid;
#ifndef NG_SCOPED_ABI
    struct ng_guest_mount *mount_view=ng_go_mount(pid);
    int rooted=mount_view && mount_view->rooted;
    if(nr==SYS_prctl && a[0]==NG_GUEST_EXEC_VIEW) return ng_job_prepare(pid,a);
    struct ng_go_task *job=rooted?ng_go_task_of(pid):NULL;
    if(nr==SYS_mmap || nr==SYS_write || nr==SYS_pwrite64 || nr==SYS_writev || nr==SYS_pwritev || nr==SYS_fallocate){
        struct ng_bridge *b=job?job->mounts.bridge:NULL;
        if(b && (b->build_step || b->has_ram)){
            for(unsigned i=0;i<b->nvol;i++)if(b->volumes[i].quota){
                unsigned ix;
                struct ng_ram_file *f=ng_step_fd(b,pid,a[nr==SYS_mmap?4:0],&ix,NULL);
                if(nr==SYS_fallocate && a[1]==0x4e470001){
                    if(!f || f->directory || !b->volumes[ix].quota){errno=ENODEV;return -1;}
                    if(!a[3])return 0;
                    if(a[3]!=(unsigned)getpagesize() || a[2]%a[3]){errno=EINVAL;return -1;}
                    return ng_step_space(b,ix,f,pid,nr,a);
                }
                if(f && ng_step_space(b,ix,f,pid,nr,a))return -1;
                break;
            }
        }
        *flags=SECCOMP_USER_NOTIF_FLAG_CONTINUE;return 0;
    }
    if((!rooted && ng_snapshots) || (job && job->mounts.bridge && (job->mounts.bridge->build_step || job->mounts.bridge->has_ram))){
        long rc=ng_step_io(listener,q,job);
        if(rc!=-2)return rc;
    }
    if(nr==SYS_getdents64){*flags=SECCOMP_USER_NOTIF_FLAG_CONTINUE;return 0;}
    if(nr==SYS_setresuid) {
        if(!job) {errno=EPERM;return -1;}
        unsigned ids[3]={job->ids.ruid,job->euid,job->ids.suid};
        for(unsigned i=0;i<3;i++) {
            unsigned v=a[i];
            if(v==UINT_MAX) continue;
            if(job->euid && v!=job->euid && v!=job->ids.ruid && v!=job->ids.suid) {
                errno=EPERM;return -1;
            }
            ids[i]=v;
        }
        job->ids.ruid=ids[0];job->euid=ids[1];job->ids.suid=ids[2];
        return 0;
    }
    if(nr==SYS_prctl && a[0]==0x4e475841){
        if(a[1]==2){
            /* profile() runs after binding the plan but before exec switches roots. */
            struct ng_go_task *pending=ng_go_task_of(pid);
            return ng_mount_enabled && pending && pending->job_root && pending->mounts.bridge &&
                pending->mounts.bridge->mount_admin?2:0;
        }
        return ng_mount_enabled?1:0;
    }
    if(job && !job->job_root) job=NULL;
    /* ARM64 xattr family occupies syscall numbers 5..16. */
    if(job && nr>=SYS_setxattr && nr<=SYS_fremovexattr)return ng_job_attr(job,pid,nr,a);
    if(ng_mount_enabled && !job && nr==SYS_getxattr){
        char key[256];
        if(ng_string(pid,a[1],key,sizeof(key)))return -1;
        if(!strcmp(key,"user.ng.native.snapshot")){
            int fd=ng_layer_attr_fd(pid,a,0);
            if(fd<0)return -1;
            char value[256];
            int n=ng_host_call(SYS_fgetxattr,fd,key,value,sizeof(value),0);
            ng_finish(fd,n);
            if(n<=0 || !a[3])return n;
            if(a[3]<(size_t)n){errno=ERANGE;return -1;}
            if(ng_guest_copy(pid,value,a[2],n,1)!=n){errno=EFAULT;return -1;}
            return n;
        }
    }
    if(ng_mount_enabled && !job && (nr==SYS_llistxattr || nr==SYS_lgetxattr ||
       nr==SYS_lsetxattr || nr==SYS_lremovexattr)){
        return ng_job_attr(NULL,pid,nr,a);
    }
    if(nr==SYS_listxattr || nr==SYS_flistxattr || nr==SYS_lsetxattr ||
       nr==SYS_removexattr || nr==SYS_lremovexattr || nr==SYS_fremovexattr){
        if(rooted){errno=ENOTSUP;return -1;}
        *flags=SECCOMP_USER_NOTIF_FLAG_CONTINUE;return 0;
    }
#ifdef SYS_fchmodat2
    if(nr==SYS_fchmodat2) {
        // FS-02: 解包时 chown 后重设 SGID。托管引用是内部链接，
        // nofollow 只针对客体链接，容器的挂载策略继续单独检查。
        if(!rooted && !ng_mount_enabled && a[3]==AT_SYMLINK_NOFOLLOW) {
            char leaf[PATH_MAX],ref[32];
            if(ng_string(pid,a[1],leaf,sizeof(leaf)))return -1;
            if(!*leaf){errno=ENOENT;return -1;}
            int dir=ng_child_base(pid,a[0],leaf);
            if(dir==-1)return -1;
            int rc=-1;
            if(!ng_search(dir,leaf,0)) {
                if(ng_reference(dir,leaf,ref))rc=ng_guest_mode(ref,a[2]);
                else rc=fchmodat(dir,leaf,a[2],AT_SYMLINK_NOFOLLOW);
            }
            return dir==AT_FDCWD ? rc : ng_finish(dir,rc);
        }
        /* Go uses nofollow chmod when unpacking. Never apply guest modes
         * directly to Android inodes. For other forms let libc/Go use
         * the checked fchmodat and pinned proc-fd paths below. */
        if(!rooted || job || a[3]!=AT_SYMLINK_NOFOLLOW) {errno=ENOSYS;return -1;}
        char leaf[PATH_MAX];
        if(ng_string(pid,a[1],leaf,sizeof(leaf)))return -1;
        if(!*leaf){errno=ENOENT;return -1;}
        int parent=ng_mount_parent(mount_view->anchor-1,pid,a[0],leaf,1);
        if(parent<0)return -1;
        int pin=ng_store_open(parent,leaf,O_RDONLY|O_CLOEXEC|O_NOFOLLOW|O_NONBLOCK|O_DIRECTORY);
        ng_finish(parent,pin);
        if(pin<0){
            if(errno==ENOTDIR || errno==ELOOP)errno=ENOSYS;
            return -1;
        }
        return ng_finish(pin,fchmod(pin,a[2]&07777));
    }
#endif
    if(nr==SYS_prctl) {
        struct ng_bridge *b=job?job->mounts.bridge:NULL;
        if(!b || a[0]!=NG_JOB_SHM || !b->server_mode) {errno=EPERM;return -1;}
        /* The listener serializes the namespace. FD installation is atomic
         * with the reply. IPC_RMID drops the key, existing mappings survive. */
        int vacant=-1;
        size_t total=0;
        for(int i=0;i<16;i++) {
            if(!b->shm[i].id) {vacant=i;continue;}
            total+=b->shm[i].size;
            if(a[1]==0) {
                if(!(int)a[2] || b->shm[i].key!=(int)a[2]) continue;
                if((a[4]&03000)==03000) {errno=EEXIST;return -1;}
                if(a[3]>b->shm[i].size) {errno=EINVAL;return -1;}
                return b->shm[i].id;
            }
            if(b->shm[i].id!=(int)a[2]) continue;
            if(a[1]==1) {
                struct seccomp_notif_addfd add={.id=q->id,.srcfd=b->shm[i].fd,
                    .newfd_flags=O_CLOEXEC,.flags=SECCOMP_ADDFD_FLAG_SEND};
                return ioctl(listener,SECCOMP_IOCTL_NOTIF_ADDFD,&add);
            }
            if(a[1]==2) {
                close(b->shm[i].fd);
                b->shm[i].id=0;
                return 0;
            }
            if(a[1]==3) return b->shm[i].size;
        }
        if(a[1]!=0) {errno=EINVAL;return -1;}
        if((int)a[2] && !(a[4]&01000)) {errno=ENOENT;return -1;}
        if(!a[3] || (a[4]&~03777UL)) {errno=EINVAL;return -1;}
        if(vacant<0 || a[3]>(256UL<<20)-total || b->shm_seq==INT_MAX) {errno=ENOSPC;return -1;}
        int fd=ng_host_call(SYS_memfd_create,"ng-job-shm",MFD_CLOEXEC|MFD_ALLOW_SEALING,0,0,0);
        if(fd<0) return -1;
        if(ftruncate(fd,a[3]) || fcntl(fd,F_ADD_SEALS,F_SEAL_GROW|F_SEAL_SHRINK|F_SEAL_SEAL)<0)
            return ng_finish(fd,-1);
        b->shm[vacant].fd=fd;b->shm[vacant].key=(int)a[2];b->shm[vacant].size=a[3];
        b->shm[vacant].id=++b->shm_seq;
        return b->shm[vacant].id;
    }
    if(job) {
        /* Named-volume metadata. Resolve once under the pinned volume and
         * operate on that inode only. Never chmod the mountpoint or image. */
        if((nr==SYS_fchmod || nr==SYS_fchown || (nr==SYS_utimensat && !a[1])) && job->mounts.bridge){
            if(ng_volume_fd_readonly(job->mounts.bridge,pid,a[0])){errno=EROFS;return -1;}
        }
        if(nr==SYS_fchmodat || nr==SYS_utimensat) {
            char name[PATH_MAX];
            if(!a[1]) {
                if(nr!=SYS_utimensat || a[3] || !job->mounts.bridge || !job->mounts.bridge->writable_image) {errno=EINVAL;return -1;}
                int pin=ng_child_fd(pid,a[0],0);
                if(pin<0) return -1;
                struct stat st;
                if(fstat(pin,&st)) return ng_finish(pin,-1);
                if(job->euid && job->euid!=st.st_uid) {errno=EPERM;return ng_finish(pin,-1);}
                struct timespec times[2];
                if(a[2] && ng_guest_copy(pid,times,a[2],sizeof(times),0)!=sizeof(times)) {
                    errno=EFAULT;return ng_finish(pin,-1);
                }
                return ng_finish(pin,ng_host_call(SYS_utimensat,pin,NULL,a[2]?times:NULL,0,0));
            }
            if(ng_string(pid,a[1],name,sizeof(name))) return -1;
            if(ng_image_resolve(mount_view->anchor-1,name,0,job->mounts.bridge)) return -1;
            int root=ng_volume_at(job->mounts.bridge,pid,a[0],name);
            if(ng_readonly_volume(job->mounts.bridge,root)){errno=EROFS;return -1;}
            if(root<0 && job->mounts.bridge && job->mounts.bridge->writable_image && strcmp(name,"/"))
                root=mount_view->anchor-1;
            if(root<0) {errno=EROFS;return -1;}
            if(!strcmp(name,"/")) {
                if(nr!=SYS_fchmodat || (a[2]&0700)!=0700) {errno=EPERM;return -1;}
                return fchmod(root,a[2]&0777);
            }
            int dir=ng_mount_parent(root,pid,a[0],name,1);
            if(dir<0) return -1;
            if(!strcmp(name,".") && root!=mount_view->anchor-1) {errno=EINVAL;return ng_finish(dir,-1);}
            char ref[32];
            if(ng_reference(dir,name,ref)) {
                int pin=ng_guest_open(ref,O_RDONLY|O_CLOEXEC,0);
                ng_finish(dir,pin);
                if(pin<0) return -1;
                struct stat st;
                if(fstat(pin,&st)) return ng_finish(pin,-1);
                if(job->euid && job->euid!=st.st_uid) {errno=EPERM;return ng_finish(pin,-1);}
                if(nr==SYS_fchmodat) return ng_finish(pin,fchmod(pin,a[2]&0777));
                struct timespec ts[2];
                if(a[2] && ng_guest_copy(pid,ts,a[2],sizeof(ts),0)!=sizeof(ts)) {
                    errno=EFAULT;return ng_finish(pin,-1);
                }
                return ng_finish(pin,futimens(pin,a[2]?ts:NULL));
            }
            struct stat entry;
            if(nr==SYS_utimensat && a[3]==AT_SYMLINK_NOFOLLOW &&
               !ng_host_call(SYS_newfstatat,dir,name,&entry,AT_SYMLINK_NOFOLLOW,0) && S_ISLNK(entry.st_mode)) {
                struct timespec times[2];
                if(a[2] && ng_guest_copy(pid,times,a[2],sizeof(times),0)!=sizeof(times)) {
                    errno=EFAULT;return ng_finish(dir,-1);
                }
                return ng_finish(dir,ng_host_call(SYS_utimensat,dir,name,a[2]?times:NULL,AT_SYMLINK_NOFOLLOW,0));
            }
            if(nr==SYS_fchmodat && !ng_host_call(SYS_newfstatat,dir,name,&entry,AT_SYMLINK_NOFOLLOW,0) && S_ISSOCK(entry.st_mode))
                return ng_finish(dir,ng_host_call(SYS_fchmodat,dir,name,a[2]&0777,0,0));
            int target=ng_host_call(SYS_openat,dir,name,O_RDONLY|O_NOFOLLOW|O_NONBLOCK|O_CLOEXEC,0,0);
            ng_finish(dir,target);
            if(target<0) return -1;
            struct stat st;
            if(ng_host_call(SYS_fstat,target,&st,0,0,0)) return ng_finish(target,-1);
            if((!S_ISREG(st.st_mode) && !S_ISDIR(st.st_mode)) ||
               (S_ISREG(st.st_mode) && st.st_nlink!=1)) {
                errno=EPERM;return ng_finish(target,-1);
            }
            if(nr==SYS_fchmodat)
                return ng_finish(target,ng_host_call(SYS_fchmod,target,a[2]&0777,0,0,0));
            if(a[3]&~(unsigned long)AT_SYMLINK_NOFOLLOW) {errno=EINVAL;return ng_finish(target,-1);}
            struct timespec times[2];
            if(a[2] && ng_guest_copy(pid,times,a[2],sizeof(times),0)!=sizeof(times)) {
                errno=EFAULT;return ng_finish(target,-1);
            }
            return ng_finish(target,ng_host_call(SYS_utimensat,target,NULL,a[2]?times:NULL,0,0));
        }
        if(nr==SYS_getuid) return job->ids.ruid;
        if(nr==SYS_getgid) return job->ids.rgid;
        if(nr==SYS_geteuid) return job->euid;
        if(nr==SYS_getegid) return job->egid;
        if(nr==SYS_getgroups) {
            unsigned n=job->ids.ngroups;
            if((int)a[0]<0 || (a[0] && a[0]<n)) {errno=EINVAL;return -1;}
            if(a[0] && n && ng_guest_copy(pid,job->ids.groups,a[1],4*n,1)!=4*n){errno=EFAULT;return -1;}
            return n;
        }
        if(nr==SYS_getresuid || nr==SYS_getresgid) {
            int u=nr==SYS_getresuid;
            uint32_t value[]={u?job->ids.ruid:job->ids.rgid,u?job->euid:job->egid,u?job->ids.suid:job->ids.sgid};
            for(int i=0;i<3;i++) if(ng_guest_copy(pid,&value[i],a[i],4,1)!=4) {
                errno=EFAULT;return -1;
            }
            return 0;
        }
        if(nr==SYS_openat) {
            char requested[PATH_MAX];
            if(ng_string(pid,a[1],requested,sizeof(requested))) return -1;
            struct ng_bridge *b=job->mounts.bridge;
            int mountinfo=!strcmp(requested,"/proc/self/mountinfo");
            int mounts=mountinfo || !strcmp(requested,"/proc/self/mounts") || !strcmp(requested,"/proc/mounts");
            if(b && (mounts || !strcmp(requested,"/sys/devices/system/cpu/possible") ||
                     !strcmp(requested,"/sys/devices/system/cpu/online") ||
                     !strcmp(requested,"/sys/devices/system/cpu/present") ||
                     !strcmp(requested,"/proc/cpuinfo") || !strcmp(requested,"/proc/meminfo") ||
                     !strcmp(requested,"/proc/sys/kernel/cap_last_cap"))){
                if(a[2]&~(unsigned long)(O_CLOEXEC|O_NONBLOCK|O_LARGEFILE|O_NOFOLLOW|O_NOCTTY)){errno=EACCES;return -1;}
                int ro;
                if(mounts){
                    int fd=ng_host_call(SYS_memfd_create,"ng-mounts",MFD_CLOEXEC|MFD_ALLOW_SEALING,0,0,0);
                    if(fd<0)return -1;
                    for(unsigned i=0;i<=b->nvol;i++){
                        if(i && b->volumes[i-1].kind)continue;
                        int pin=i?b->volumes[i-1].fd:mount_view->anchor-1;
                        const char *name=i?b->volumes[i-1].target:"/";
                        const char *mode=(i?b->volumes[i-1].readonly:!b->writable_image)?"ro":"rw";
                        if(strpbrk(name," \t\n\\"))continue;
                        struct stat st;struct statfs fs;
                        if(ng_host_call(SYS_fstat,pin,&st,0,0,0) || ng_host_call(SYS_fstatfs,pin,&fs,0,0,0))
                            return ng_finish(fd,-1);
                        const char *type=(unsigned)fs.f_type==0xf2f52010?"f2fs":fs.f_type==0xef53?"ext4":"none";
                        unsigned parent=0;size_t depth=0;
                        for(unsigned k=0;i && k<b->nvol;k++){
                            const char *dir=b->volumes[k].target;
                            size_t n=strlen(dir);
                            if(!b->volumes[k].kind && n>depth && !strncmp(name,dir,n) && name[n]=='/'){
                                parent=k+1;depth=n;
                            }
                        }
                        char propagation[64]="";
                        if(i && b->volumes[i-1].peer)snprintf(propagation,sizeof(propagation)," shared:%d",b->volumes[i-1].peer);
                        if(i && b->volumes[i-1].master)snprintf(propagation+strlen(propagation),sizeof(propagation)-strlen(propagation)," master:%d",b->volumes[i-1].master);
                        int rc=mountinfo?dprintf(fd,"%u %u %u:%u / %s %s%s - %s ng%u %s\n",
                            i+1,i?parent+1:0,major(st.st_dev),minor(st.st_dev),name,mode,propagation,type,i,mode):
                            dprintf(fd,"ng%u %s %s %s 0 0\n",i,name,type,mode);
                        if(rc<0)return ng_finish(fd,-1);
                    }
                    if(fcntl(fd,F_ADD_SEALS,F_SEAL_SHRINK|F_SEAL_GROW|F_SEAL_WRITE|F_SEAL_SEAL)<0)return ng_finish(fd,-1);
                    char label[64];
                    snprintf(label,sizeof(label),"/proc/self/fd/%d",fd);
                    ro=ng_store_open(AT_FDCWD,label,O_RDONLY|O_CLOEXEC);
                    ng_finish(fd,ro);
                }else if(!strcmp(requested,"/proc/sys/kernel/cap_last_cap")){
                    /* PR_CAPBSET_READ distinguishes unsupported bits (EINVAL)
                     * from supported bits absent from this task's bounding set. */
                    int bit=0;
                    for(;bit<64;bit++){
                        if(ng_host_call(SYS_prctl,PR_CAPBSET_READ,bit,0,0,0)>=0)continue;
                        if(!bit || errno!=EINVAL)return -1;
                        break;
                    }
                    int fd=ng_host_call(SYS_memfd_create,"ng-cap-limit",MFD_CLOEXEC|MFD_ALLOW_SEALING,0,0,0);
                    if(fd<0)return -1;
                    if(dprintf(fd,"%d\n",bit-1)<0 ||
                       fcntl(fd,F_ADD_SEALS,F_SEAL_SHRINK|F_SEAL_GROW|F_SEAL_WRITE|F_SEAL_SEAL)<0)return ng_finish(fd,-1);
                    char label[64];
                    snprintf(label,sizeof(label),"/proc/self/fd/%d",fd);
                    ro=ng_store_open(AT_FDCWD,label,O_RDONLY|O_CLOEXEC);
                    ng_finish(fd,ro);
                }else ro=ng_store_open(AT_FDCWD,requested,O_RDONLY|O_NOFOLLOW|O_CLOEXEC);
                if(ro<0)return -1;
                struct seccomp_notif_addfd add={.id=q->id,.srcfd=ro,.newfd_flags=a[2]&O_CLOEXEC,
                    .flags=SECCOMP_ADDFD_FLAG_SEND};
                return ng_finish(ro,ioctl(listener,SECCOMP_IOCTL_NOTIF_ADDFD,&add));
            }
            /* Expose a read-only status snapshot only for live members of this job.
             * Never reflect host UIDs, parent IDs or unrelated namespace data. */
            if(b && !strncmp(requested,"/proc/",6)){
                const char *id=requested+6;
                size_t len=strspn(id,"0123456789");
                int self=!strcmp(id,"self/status") || !strcmp(id,"thread-self/status");
                if(self || (len && len<=9 && id[0]!='0' && !strcmp(id+len,"/status"))){
                    struct ng_go_task *t=self?job:ng_go_task_of(atoi(id));
                    if(!t || !t->job_root || t->mounts.bridge!=b){errno=ENOENT;return -1;}
                    if(a[2]&~(unsigned long)(O_CLOEXEC|O_NONBLOCK|O_LARGEFILE|O_NOFOLLOW|O_NOCTTY)){errno=EACCES;return -1;}
                    char label[64],buf[8192];
                    snprintf(label,sizeof(label),"/proc/%d/status",t->tid);
                    int src=ng_store_open(AT_FDCWD,label,O_RDONLY|O_CLOEXEC);
                    if(src<0)return -1;
                    ssize_t n=ng_host_call(SYS_read,src,buf,sizeof(buf)-1,0,0);
                    ng_finish(src,n);
                    if(n<=0)return -1;
                    buf[n]=0;
                    int fd=ng_host_call(SYS_memfd_create,"ng-status",MFD_CLOEXEC|MFD_ALLOW_SEALING,0,0,0);
                    if(fd<0)return -1;
                    char *save=NULL;
                    for(char *line=strtok_r(buf,"\n",&save);line;line=strtok_r(NULL,"\n",&save)){
                        if(strncmp(line,"State:",6) && strncmp(line,"Pid:",4) &&
                           strncmp(line,"Threads:",8) && strncmp(line,"Vm",2) &&
                           strncmp(line,"Cap",3) && strncmp(line,"Seccomp:",8) &&
                           strncmp(line,"NoNewPrivs:",11))continue;
                        if(dprintf(fd,"%s\n",line)<0)return ng_finish(fd,-1);
                    }
                    if(dprintf(fd,"Uid:\t%u\t%u\t%u\t%u\nGid:\t%u\t%u\t%u\t%u\n",
                       t->ids.ruid,t->euid,t->ids.suid,t->euid,t->ids.rgid,t->egid,t->ids.sgid,t->egid)<0 ||
                       fcntl(fd,F_ADD_SEALS,F_SEAL_SHRINK|F_SEAL_GROW|F_SEAL_WRITE|F_SEAL_SEAL)<0)return ng_finish(fd,-1);
                    snprintf(label,sizeof(label),"/proc/self/fd/%d",fd);
                    int ro=ng_store_open(AT_FDCWD,label,O_RDONLY|O_CLOEXEC);
                    ng_finish(fd,ro);
                    if(ro<0)return -1;
                    struct seccomp_notif_addfd add={.id=q->id,.srcfd=ro,.newfd_flags=a[2]&O_CLOEXEC,
                        .flags=SECCOMP_ADDFD_FLAG_SEND};
                    return ng_finish(ro,ioctl(listener,SECCOMP_IOCTL_NOTIF_ADDFD,&add));
                }
            }
            /* Pin only a slave created by this job. An O_PATH reference
             * holds no live master and cannot suppress terminal hangup. */
            if(!strcmp(requested,"/dev/ptmx") || !strcmp(requested,"/dev/pts/ptmx")) {
                if((a[2]&O_ACCMODE)!=O_RDWR ||
                   (a[2]&~(unsigned long)(O_RDWR|O_CLOEXEC|O_NOCTTY|O_NONBLOCK|O_LARGEFILE|O_NOFOLLOW))) {
                    errno=EINVAL;return -1;
                }
                int fd=ng_host_call(SYS_openat,AT_FDCWD,"/dev/ptmx",a[2]|O_CLOEXEC|O_NOCTTY,0,0);
                if(fd<0) return -1;
                if(b) {
                    int number;
                    if(ng_host_call(SYS_ioctl,fd,TIOCGPTN,&number,0,0)<0) return ng_finish(fd,-1);
                    char slave[64];
                    snprintf(slave,sizeof(slave),"/dev/pts/%d",number);
                    int pin=ng_store_open(AT_FDCWD,slave,O_PATH|O_NOFOLLOW|O_CLOEXEC);
                    if(pin<0) return ng_finish(fd,-1);
                    int slot=-1;
                    for(int i=0;i<32;i++) {
                        struct stat st;
                        if(b->pts[i].pin && (b->pts[i].number==number ||
                           (!ng_host_call(SYS_fstat,b->pts[i].pin-1,&st,0,0,0) && !st.st_nlink))) {
                            close(b->pts[i].pin-1);b->pts[i].pin=0;
                        }
                        if(!b->pts[i].pin) slot=i;
                    }
                    if(slot<0) {close(pin);errno=EMFILE;return ng_finish(fd,-1);}
                    b->pts[slot].pin=pin+1;b->pts[slot].number=number;
                }
                struct seccomp_notif_addfd add={.id=q->id,.srcfd=fd,.newfd_flags=a[2]&O_CLOEXEC,
                    .flags=SECCOMP_ADDFD_FLAG_SEND};
                return ng_finish(fd,ioctl(listener,SECCOMP_IOCTL_NOTIF_ADDFD,&add));
            }
            if(b && !strncmp(requested,"/dev/pts/",9) && requested[9] &&
               strlen(requested+9)<=9 && !requested[9+strspn(requested+9,"0123456789")]) {
                if(a[2]&~(unsigned long)(O_ACCMODE|O_CLOEXEC|O_NOCTTY|O_NONBLOCK|O_LARGEFILE|O_NOFOLLOW)) {errno=EINVAL;return -1;}
                int number=atoi(requested+9);
                for(int i=0;i<32;i++) if(b->pts[i].pin && b->pts[i].number==number) {
                    char label[64];
                    snprintf(label,sizeof(label),"/proc/self/fd/%d",b->pts[i].pin-1);
                    int fd=ng_store_open(AT_FDCWD,label,(a[2]&~O_NOFOLLOW)|O_CLOEXEC|O_NOCTTY);
                    if(fd<0) return -1;
                    struct seccomp_notif_addfd add={.id=q->id,.srcfd=fd,.newfd_flags=a[2]&O_CLOEXEC,
                        .flags=SECCOMP_ADDFD_FLAG_SEND};
                    return ng_finish(fd,ioctl(listener,SECCOMP_IOCTL_NOTIF_ADDFD,&add));
                }
                errno=ENOENT;return -1;
            }
            if(b && (b->npeers || b->network_count) && !strcmp(requested,"/etc/hosts")) {
                ng_live_peers(b);
                if(a[2]&(O_ACCMODE|O_CREAT|O_TRUNC|O_APPEND)) {errno=EROFS;return -1;}
                int fd=ng_host_call(SYS_memfd_create,"ng-hosts",MFD_CLOEXEC|MFD_ALLOW_SEALING,0,0,0);
                if(fd<0) return -1;
                if(dprintf(fd,"127.0.0.1 localhost\n%s",b->hosts)<0 || lseek(fd,0,SEEK_SET)<0 ||
                   fcntl(fd,F_ADD_SEALS,F_SEAL_SHRINK|F_SEAL_GROW|F_SEAL_WRITE|F_SEAL_SEAL)<0)
                    return ng_finish(fd,-1);
                struct seccomp_notif_addfd add={.id=q->id,.srcfd=fd,.newfd_flags=a[2]&O_CLOEXEC,
                    .flags=SECCOMP_ADDFD_FLAG_SEND};
                return ng_finish(fd,ioctl(listener,SECCOMP_IOCTL_NOTIF_ADDFD,&add));
            }
            int dns=job->outbound && !strcmp(requested,"/etc/resolv.conf");
            int pages=b && b->build_step && !strcmp(requested,"/run/ng-build-pages.so");
            if(pages || dns || ((job->published_port || (b && b->server_mode)) && !strcmp(requested,"/run/ng-accept.so"))) {
                if(a[2]&~(unsigned long)(O_CLOEXEC|O_LARGEFILE|O_NOFOLLOW|O_NONBLOCK)) {errno=EROFS;return -1;}
                int fs=ng_store_open(AT_FDCWD,g_ddnatv_root,O_RDONLY|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
                if(fs<0) return -1;
                int dir=ng_dir_beneath(fs,dns?"etc":"usr/local/lib");
                ng_finish(fs,dir);
                if(dir<0) return -1;
                int fd=ng_store_open(dir,dns?"resolv.conf":pages?"libng-pages.so":"ng-accept.so",O_RDONLY|O_NOFOLLOW|O_NONBLOCK|O_CLOEXEC);
                ng_finish(dir,fd);
                if(fd<0) return -1;
                struct stat st;
                if(fstat(fd,&st) || !S_ISREG(st.st_mode)) {close(fd);errno=EACCES;return -1;}
                if(dns) ng_live_peers(b);
                if(dns && (fd=ng_job_dns(fd,b && b->dns_port))<0) return -1;
                struct seccomp_notif_addfd add={.id=q->id,.srcfd=fd,.newfd_flags=a[2]&O_CLOEXEC,
                    .flags=SECCOMP_ADDFD_FLAG_SEND};
                return ng_finish(fd,ioctl(listener,SECCOMP_IOCTL_NOTIF_ADDFD,&add));
            }
            if(!strncmp(requested,"/dev/fd/",8) && requested[8] &&
               strlen(requested+8)<=9 && strspn(requested+8,"0123456789")==strlen(requested+8) &&
               !(a[2]&~(unsigned long)(O_CLOEXEC|O_NONBLOCK|O_LARGEFILE))) {
                char pipepath[64];struct stat st;
                snprintf(pipepath,sizeof(pipepath),"/proc/%d/fd/%d",pid,atoi(requested+8));
                if(ng_host_call(SYS_newfstatat,AT_FDCWD,pipepath,&st,0,0) || !S_ISFIFO(st.st_mode))
                    {errno=EACCES;return -1;}
                int fd=ng_store_open(AT_FDCWD,pipepath,O_RDONLY|O_NONBLOCK|O_CLOEXEC);
                if(fd<0) return -1;
                if(ng_host_call(SYS_fstat,fd,&st,0,0,0) || !S_ISFIFO(st.st_mode) ||
                   fcntl(fd,F_SETFL,a[2]&O_NONBLOCK)<0) {errno=EACCES;return ng_finish(fd,-1);}
                struct seccomp_notif_addfd add={.id=q->id,.srcfd=fd,.newfd_flags=a[2]&O_CLOEXEC,
                    .flags=SECCOMP_ADDFD_FLAG_SEND};
                return ng_finish(fd,ioctl(listener,SECCOMP_IOCTL_NOTIF_ADDFD,&add));
            }
            /* A private, read-only job may discard output or read EOF.
             * Install a new descriptor to this one fixed device only. */
            if(!strcmp(requested,"/dev/null") &&
               !(a[2]&~(unsigned long)(O_ACCMODE|O_CLOEXEC|O_NONBLOCK|O_NOCTTY|O_LARGEFILE|O_NOFOLLOW|O_APPEND|O_CREAT|O_TRUNC))) {
                int fd=ng_host_call(SYS_openat,AT_FDCWD,"/dev/null",(a[2]&~(O_CREAT|O_TRUNC))|O_CLOEXEC|O_NOFOLLOW,0,0);
                if(fd<0) return -1;
                struct seccomp_notif_addfd add={.id=q->id,.srcfd=fd,.newfd_flags=a[2]&O_CLOEXEC,
                    .flags=SECCOMP_ADDFD_FLAG_SEND};
                return ng_finish(fd,ioctl(listener,SECCOMP_IOCTL_NOTIF_ADDFD,&add));
            }
        }
    }
    if(nr==SYS_setns) return ng_domain_select(pid,a[0],a[1]);
    if(rooted && (nr==SYS_getxattr || nr==SYS_setxattr)) { errno=ENOTSUP;return -1; }
    if(job && (nr==SYS_mount || nr==SYS_umount2))return ng_local_mount(job,pid,nr,a);
    if(nr==SYS_mount || nr==SYS_chroot || nr==SYS_umount2)
        return ng_mount_op(mount_view,pid,nr,a[0],a[1],a[3]);
    if(nr==SYS_llistxattr || nr==SYS_lgetxattr) {
        char path[PATH_MAX],key[256],proc[64];
        if(ng_string(pid,a[0],path,sizeof(path))) return -1;
        if(!*path) {errno=ENOENT;return -1;}
        if(!rooted && ng_snapshot_path(pid,AT_FDCWD,path,0)<0)return -1;
        if(nr==SYS_lgetxattr) {
            if(ng_string(pid,a[1],key,sizeof(key))) return -1;
            /* Don't expose the object store's user.ng.* metadata, Android
             * labels, or a capability-writing operation. */
            if(strcmp(key,"security.capability")) {errno=ENOTSUP;return -1;}
        }
        int dir=ng_child_base(pid,AT_FDCWD,path);
        if(dir==-1) return -1;
        int fd=openat(dir,path,O_CLOEXEC|O_PATH|O_NOFOLLOW);
        if(dir>=0) ng_finish(dir,fd);
        if(fd<0) return -1;
        /* O_PATH|O_NOFOLLOW pins the entry. Query the pinned inode even
         * when the name was replaced during a concurrent layer copy. */
        snprintf(proc,sizeof(proc),"/proc/self/fd/%d",fd);
        if(nr==SYS_llistxattr) {
            /* Expose only the attribute readable through the guest lgetxattr
             * view. Never copy Android labels or NG's internal attributes. */
            static const char visible[]="security.capability";
            int found=ng_host_call(SYS_getxattr,proc,visible,NULL,0,0);
            if(found<0) return ng_finish(fd,errno==ENODATA || errno==ENOTSUP ? 0 : -1);
            if(a[2] && a[2]<sizeof(visible)) {errno=ERANGE;return ng_finish(fd,-1);}
            if(a[2] && ng_guest_copy(pid,(void*)visible,a[1],sizeof(visible),1)!=sizeof(visible)) {
                errno=EFAULT;return ng_finish(fd,-1);
            }
            return ng_finish(fd,sizeof(visible));
        }
        unsigned char value[64];
        size_t size=a[3]<sizeof(value)?(size_t)a[3]:sizeof(value);
        int count=ng_host_call(SYS_getxattr,proc,key,value,size,0);
        if(count>0 && size && ng_guest_copy(pid,value,a[2],count,1)!=count) {errno=EFAULT;count=-1;}
        return ng_finish(fd,count);
    }
#else
    const int rooted=0;
#endif
    switch(nr) {
#ifndef NG_SCOPED_ABI
    case SYS_socket: return ng_nl_socket(listener,q,flags);
#endif
    case SYS_statfs: {
        /* Static callers probe the filesystem before opening files. Resolve
         * in the same guest view as openat and query the pinned filesystem. */
        char path[PATH_MAX];
        if(ng_string(pid,a[0],path,sizeof(path)))return -1;
        if(!*path){errno=ENOENT;return -1;}
        int dir,readonly=0,mode=O_CLOEXEC|O_PATH;
#ifndef NG_SCOPED_ABI
        if(!rooted && ng_snapshot_path(pid,AT_FDCWD,path,0)<0)return -1;
        if(job){
            if(ng_step_path(job,pid,AT_FDCWD,path))return -1;
            int root=ng_volume_at(job->mounts.bridge,pid,AT_FDCWD,path);
            if(root<0){
                if(ng_image_resolve(mount_view->anchor-1,path,1,job->mounts.bridge))return -1;
                root=ng_volume_at(job->mounts.bridge,pid,AT_FDCWD,path);
            }
            dir=ng_mount_child(root>=0?root:mount_view->anchor-1,pid,AT_FDCWD,path);
            readonly=ng_readonly_volume(job->mounts.bridge,root);
            mode|=O_NOFOLLOW;
        }else
#endif
            dir=ng_child_base(pid,AT_FDCWD,path);
        if(dir==-1)return -1;
        int fd=openat(dir,path,mode);
        if(dir>=0)ng_finish(dir,fd);
        if(fd<0)return -1;
        struct statfs out={0};
        int result=ng_host_call(SYS_fstatfs,fd,&out,0,0,0);
        if(!result && readonly)out.f_flags|=1; /* ST_RDONLY */
        if(!result && ng_guest_copy(pid,&out,a[1],sizeof(out),1)!=sizeof(out)){
            errno=EFAULT;result=-1;
        }
        return ng_finish(fd,result);
    }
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
    case SYS_symlinkat: {
        char target[PATH_MAX],link[PATH_MAX];
        if(ng_string(pid,a[0],target,sizeof(target)) || ng_string(pid,a[2],link,sizeof(link))) return -1;
#ifndef NG_SCOPED_ABI
        if(!rooted && ng_snapshot_path(pid,a[1],link,1)<0)return -1;
        if(job && (!job->mounts.bridge || !job->mounts.bridge->writable_image ||
            !strncmp(target,".ng-ref-",8))) {errno=EPERM;return -1;}
        if(job && ng_image_resolve(mount_view->anchor-1,link,0,job->mounts.bridge)) return -1;
        if(job){
            int fd=ng_volume_at(job->mounts.bridge,pid,a[1],link);
            if(ng_readonly_volume(job->mounts.bridge,fd)){errno=EROFS;return -1;}
            if(fd>=0){
                int parent=ng_mount_parent(fd,pid,a[1],link,1);
                if(parent<0)return -1;
                return ng_finish(parent,symlinkat(target,parent,link));
            }
        }
#endif
        int dir=ng_child_base(pid,a[1],link);
        if(dir==-1) return -1;
        int r=-1;
        if(!ng_search(dir,link,1) && !ng_parent_write(dir,link)) r=symlinkat(target,dir,link);
        return dir>=0?ng_finish(dir,r):r;
    }
    case SYS_utimensat: {
        struct timespec times[2];
        if(a[2] && ng_guest_copy(pid,times,a[2],sizeof(times),0)!=sizeof(times)) {
            errno=EFAULT;
            return -1;
        }
        char name[PATH_MAX]="";
        if(a[1] && ng_string(pid,a[1],name,sizeof(name))) return -1;
        if(!a[1] && (a[3] || (int)a[0]==AT_FDCWD)) {errno=EINVAL;return -1;}
        int dir;
#ifndef NG_SCOPED_ABI
        if(!rooted && ng_snapshot_path(pid,a[0],name,1)<0)return -1;
        if(rooted && *name && (a[3]&AT_SYMLINK_NOFOLLOW))
            dir=ng_mount_parent(mount_view->anchor-1,pid,a[0],name,1);
        else
#endif
        dir=ng_child_base(pid,a[0],name);
        if(dir==-1) return -1;
        int r;
        if(*name) {
            r=utimensat(dir,name,a[2]?times:NULL,a[3]);
        } else if(a[1] && !(a[3]&AT_EMPTY_PATH)) {
            errno=ENOENT;
            r=-1;
        } else {
            struct stat st;
            r=fstat(dir,&st);
            int now=!a[2] || (times[0].tv_nsec==UTIME_NOW && times[1].tv_nsec==UTIME_NOW);
            int omit=a[2] && times[0].tv_nsec==UTIME_OMIT && times[1].tv_nsec==UTIME_OMIT;
            if(!r && !omit && geteuid() && geteuid()!=st.st_uid) {
                if(!now) {errno=EPERM;r=-1;}
                else r=faccessat(dir,"",W_OK,AT_EMPTY_PATH|AT_EACCESS);
            }
            if(!r) r=ng_host_call(SYS_utimensat,dir,"",a[2]?times:NULL,a[3]|AT_EMPTY_PATH,0);
        }
        return dir>=0?ng_finish(dir,r):r;
    }
    case SYS_getcwd: {
        char proc[64],cwd[PATH_MAX];
        snprintf(proc,sizeof(proc),"/proc/%d/cwd",pid);
        ssize_t length=readlink(proc,cwd,sizeof(cwd)-1);
#ifndef NG_SCOPED_ABI
        if(rooted) {
            char root[PATH_MAX];
            if(ng_mount_location(mount_view->anchor-1,root)) return -1;
            length=ng_host_call(SYS_readlinkat,AT_FDCWD,proc,cwd,sizeof(cwd)-1,0);
            struct ng_bridge *b=mount_view->bridge;
            if(b && length>0) for(unsigned i=0;i<b->nvol;i++) {
                char base[PATH_MAX];
                if(ng_mount_location(b->volumes[i].fd,base)) continue;
                ssize_t prefix=strlen(base);
                if(length<prefix || memcmp(cwd,base,prefix) || (length>prefix && cwd[prefix]!='/')) continue;
                size_t dest=strlen(b->volumes[i].target);
                if(dest+length-prefix>=sizeof(cwd)) {errno=ENAMETOOLONG;return -1;}
                memmove(cwd+dest,cwd+prefix,length-prefix);
                memcpy(cwd,b->volumes[i].target,dest);
                length=dest+length-prefix;
                goto cwd_ready;
            }
            ssize_t n=strlen(root);
            if(length<n || memcmp(cwd,root,n) || (length>n && cwd[n]!='/')) {errno=ENOENT;return -1;}
            if(length==n) {cwd[0]='/';length=1;}
            else {length-=n;memmove(cwd,cwd+n,length);}
        cwd_ready: ;
        }
#endif
        if(length<0) return -1;
        if(!length || cwd[0]!='/') {errno=ENOENT;return -1;}
        cwd[length++]=0;
        if((size_t)length>a[1]) {errno=ERANGE;return -1;}
        if(ng_guest_copy(pid,cwd,a[0],length,1)!=length) {errno=EFAULT;return -1;}
        return length;
    }
    case SYS_fchmod:
    case SYS_fchown: {
#ifndef NG_SCOPED_ABI
        if(!rooted && ng_snapshot_fd(pid,a[0]))return -1;
        if(job) {
            if(!job->mounts.bridge || !job->mounts.bridge->writable_image) {errno=EROFS;return -1;}
            int pin=ng_child_fd(pid,a[0],0);
            if(pin<0) return -1;
            struct stat owner;
            if(fstat(pin,&owner)) return ng_finish(pin,-1);
            if(job->euid && (nr==SYS_fchown || owner.st_uid!=job->euid)) {
                errno=EPERM;return ng_finish(pin,-1);
            }
            return ng_finish(pin,nr==SYS_fchmod?fchmod(pin,a[1]&0777):fchown(pin,a[1],a[2]));
        }
        /* An anonymous pipe has no guest pathname or file metadata. A
         * directory reopen would both reject it and change its reader
         * count. Let the calling kernel task perform the real operation
         * on the original fd, including the kernel's ownership checks. */
        char label[80];
        struct stat st;
        snprintf(label,sizeof(label),"/proc/%d/fd/%d",pid,(int)a[0]);
        if(!ng_host_call(SYS_newfstatat,AT_FDCWD,label,&st,0,0) && S_ISFIFO(st.st_mode)) {
            char name[64];
            ssize_t len=ng_host_call(SYS_readlinkat,AT_FDCWD,label,name,sizeof(name),0);
            if(len>7 && len<(ssize_t)sizeof(name) && !memcmp(name,"pipe:[",6) && name[len-1]==']') {
                if(nr==SYS_fchown) {
                    int result=ng_pipe_owner(pid,label,&st,1,a[1],a[2]);
                    if(result!=-2) return result;
                }
                *flags=SECCOMP_USER_NOTIF_FLAG_CONTINUE;
                return 0;
            }
        }
#endif
        int fd=ng_child_fd(pid,a[0],0);
        if(fd<0) return -1;
        return ng_finish(fd,nr==SYS_fchmod ? fchmod(fd,a[1]) : fchown(fd,a[1],a[2]));
    }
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
#ifndef NG_SCOPED_ABI
            if(!rooted && set && ng_snapshot_fd(pid,a[0]))return -1;
#endif
            int fd=ng_child_fd(pid,a[0],0);
            if(fd<0) return -1;
            r=ng_finish(fd,ng_acl_op(fd,def,set,&value,n,a[4]));
        } else {
            if(ng_string(pid,a[0],path,sizeof(path))) return -1;
#ifndef NG_SCOPED_ABI
            if(!rooted && ng_snapshot_path(pid,AT_FDCWD,path,set)<0)return -1;
#endif
            r=ng_acl_path(path,def,set,&value,n,a[4]);
        }
        if(!set && n && r>0 && ng_guest_copy(pid,&value,a[2],r,1)!=r) { errno=EFAULT; return -1; }
        return r;
    }
    char path[PATH_MAX]="",dst[PATH_MAX];
    int volume_fd=-1;
    if(nr!=SYS_fstat && ng_string(pid,a[1],path,sizeof(path))) return -1;
#ifndef NG_SCOPED_ABI
    if(!rooted && nr!=SYS_fstat && ng_snapshot_path(pid,a[0],path,
        nr==SYS_openat ? !!(a[2]&(O_ACCMODE|O_CREAT|O_TRUNC|O_APPEND)) :
        nr!=SYS_newfstatat && nr!=SYS_statx && nr!=SYS_readlinkat &&
        !((nr==SYS_faccessat||nr==SYS_faccessat2)&&!(a[2]&W_OK)))<0)return -1;
    if(job && (int)a[0]>=0 && (nr==SYS_fstat ||
       (nr==SYS_newfstatat && !*path && (a[3]&AT_EMPTY_PATH)) ||
       (nr==SYS_statx && !*path && (a[2]&AT_EMPTY_PATH)))) {
        char label[64];struct stat special;
        snprintf(label,sizeof(label),"/proc/%d/fd/%d",pid,(int)a[0]);
        if(!ng_host_call(SYS_newfstatat,AT_FDCWD,label,&special,0,0) &&
           (S_ISFIFO(special.st_mode) || S_ISSOCK(special.st_mode) || S_ISCHR(special.st_mode))) {
            if(nr==SYS_statx) {
                struct statx sx={0};
                if(ng_host_call(SYS_statx,AT_FDCWD,label,0,a[3],&sx)) return -1;
                sx.stx_uid=job->euid;sx.stx_gid=job->egid;
                if(ng_guest_copy(pid,&sx,a[4],sizeof(sx),1)!=sizeof(sx)) {errno=EFAULT;return -1;}
            } else {
                special.st_uid=job->euid;special.st_gid=job->egid;
                if(ng_guest_copy(pid,&special,a[nr==SYS_fstat?1:2],sizeof(special),1)!=sizeof(special)) {errno=EFAULT;return -1;}
            }
            return 0;
        }
    }
    if(job && job->image && !strncmp(job->image,job->job_root,strlen(job->job_root)) && !strcmp(path,job->image)) {
        size_t n=strlen(job->job_root);
        if(strncmp(path,job->job_root,n) || path[n]!='/') {errno=EACCES;return -1;}
        memmove(path,path+n,strlen(path+n)+1);
    }
    if(job) {
        if(ng_step_path(job,pid,a[0],path))return -1;
        volume_fd=ng_volume_at(job->mounts.bridge,pid,a[0],path);
        if(volume_fd<0 && *path=='/') {
            int follow=nr!=SYS_readlinkat && nr!=SYS_renameat && nr!=SYS_renameat2 && nr!=SYS_unlinkat && nr!=SYS_linkat &&
                !(nr==SYS_fchownat && (a[4]&AT_SYMLINK_NOFOLLOW)) &&
                !(nr==SYS_openat && (a[2]&O_NOFOLLOW)) &&
                !(nr==SYS_newfstatat && (a[3]&AT_SYMLINK_NOFOLLOW)) &&
                !(nr==SYS_statx && (a[2]&AT_SYMLINK_NOFOLLOW));
            if(ng_image_resolve(mount_view->anchor-1,path,follow,job->mounts.bridge)) return -1;
            volume_fd=ng_volume_at(job->mounts.bridge,pid,a[0],path);
        }
        if((nr==SYS_faccessat || nr==SYS_faccessat2) && (a[2]&W_OK) &&
           ng_readonly_volume(job->mounts.bridge,volume_fd)){errno=EROFS;return -1;}
        if((nr==SYS_openat && (a[2]&(O_CREAT|O_TRUNC|O_ACCMODE|O_APPEND))) ||
           nr==SYS_renameat || nr==SYS_renameat2 || nr==SYS_unlinkat || nr==SYS_mkdirat || nr==SYS_fchownat || nr==SYS_linkat) {
            if(ng_readonly_volume(job->mounts.bridge,volume_fd)){errno=EROFS;return -1;}
            if(nr==SYS_linkat && (a[4] || !*path)) {errno=EINVAL;return -1;}
            if(nr==SYS_fchownat && (job->euid || !job->mounts.bridge || !job->mounts.bridge->writable_image)) {errno=EPERM;return -1;}
            if(volume_fd<0 && job->mounts.bridge && job->mounts.bridge->writable_image)
                volume_fd=mount_view->anchor-1;
            if(volume_fd<0 || !strcmp(path,"/")) {errno=EROFS;return -1;}
        }
    }
    /* Go's archive extractor pins /proc/self/fd before chroot for the
     * fchmodat2 fallback. Only accept that exact directory and an inode
     * proven to belong to this extraction root. */
    if(rooted && !job && nr==SYS_fchmodat && (int)a[0]>=0 && *path &&
       strspn(path,"0123456789")==strlen(path) && strlen(path)<=9) {
        int dir=ng_child_fd(pid,a[0],1);
        if(dir<0) return -1;
        /* A helper inherits the descriptor from dockerd, so its own Tgid
         * can differ. The descriptor number belongs to the caller's table. */
        char label[PATH_MAX];
        int proc=!ng_mount_location(dir,label) && !strncmp(label,"/proc/",6) &&
            strspn(label+6,"0123456789")>0 &&
            !strcmp(label+6+strspn(label+6,"0123456789"),"/fd");
        if(proc) {
            char pinned[80];
            snprintf(pinned,sizeof(pinned),"/proc/%d/fd/%d",pid,atoi(path));
            int target=ng_store_open(AT_FDCWD,pinned,O_PATH|O_CLOEXEC);
            ng_finish(dir,target);
            if(target<0) return -1;
            char root[PATH_MAX],actual[PATH_MAX];
            struct stat st;
            if(ng_mount_location(mount_view->anchor-1,root) || ng_mount_location(target,actual) ||
               strncmp(actual,root,strlen(root)) || actual[strlen(root)]!='/' ||
               ng_host_call(SYS_fstat,target,&st,0,0,0)) {
                errno=EXDEV;return ng_finish(target,-1);
            }
            if(S_ISLNK(st.st_mode)) {
                char *leaf=actual+strlen(root),guest[32];
                int parent=ng_mount_parent(mount_view->anchor-1,pid,AT_FDCWD,leaf,1);
                ng_finish(target,parent);
                if(parent<0) return -1;
                struct stat now;
                if(ng_host_call(SYS_newfstatat,parent,leaf,&now,AT_SYMLINK_NOFOLLOW,0) ||
                   st.st_dev!=now.st_dev || st.st_ino!=now.st_ino || !ng_reference(parent,leaf,guest)) {
                    errno=ELOOP;return ng_finish(parent,-1);
                }
                return ng_finish(parent,ng_guest_mode(guest,a[2]));
            }
            if(!S_ISREG(st.st_mode) && !S_ISDIR(st.st_mode)) {errno=EPERM;return ng_finish(target,-1);}
            int live=ng_child_fd(pid,atoi(path),0);
            ng_finish(target,live);
            if(live<0) return -1;
            struct stat now;
            if(ng_host_call(SYS_fstat,live,&now,0,0,0) || now.st_dev!=st.st_dev || now.st_ino!=st.st_ino) {
                errno=ESTALE;return ng_finish(live,-1);
            }
            return ng_finish(live,fchmod(live,a[2]));
        }
        close(dir);
    }
    const char *image=rooted?NULL:ng_go_exe_of(pid,path);
    if(image && nr==SYS_readlinkat) {
        if(!a[3]) {errno=EINVAL;return -1;}
        size_t n=strlen(image);
        if(n>a[3]) n=a[3];
        if(ng_guest_copy(pid,(void*)image,a[2],n,1)!=(ssize_t)n) {errno=EFAULT;return -1;}
        return n;
    }
    if(image && ((nr==SYS_openat && !(a[2]&(O_ACCMODE|O_NOFOLLOW|O_TRUNC|O_CREAT))) ||
       (nr==SYS_newfstatat && !(a[3]&AT_SYMLINK_NOFOLLOW)) ||
       (nr==SYS_statx && !(a[2]&AT_SYMLINK_NOFOLLOW))))
        ddnatv_copy_cstr(path,sizeof(path),image);
    if(!rooted && (nr==SYS_newfstatat || nr==SYS_statx || nr==SYS_fchmodat || nr==SYS_fchownat ||
        nr==SYS_faccessat || nr==SYS_faccessat2 || nr==SYS_unlinkat)
       && ng_unix_alias(path,nr==SYS_unlinkat)) return -1;
    if(!rooted && (nr==SYS_newfstatat || nr==SYS_statx || nr==SYS_openat)){
        int tree=ng_mount_enabled?ng_pid_tree_fd(path):-2;
        if(tree==-1)return -1;
        if(tree>=0){
            if(nr==SYS_openat){
                if(a[2]&(O_ACCMODE|O_CREAT|O_TRUNC|O_DIRECTORY)){errno=EACCES;return -1;}
                struct seccomp_notif_addfd add={.id=q->id,.srcfd=tree,.newfd_flags=a[2]&O_CLOEXEC,.flags=SECCOMP_ADDFD_FLAG_SEND};
                return ioctl(listener,SECCOMP_IOCTL_NOTIF_ADDFD,&add);
            }
            if(nr==SYS_newfstatat && !(a[3]&AT_SYMLINK_NOFOLLOW)){
                struct stat st;
                if(ng_host_call(SYS_fstat,tree,&st,0,0,0))return -1;
                if(ng_guest_copy(pid,&st,a[2],sizeof(st),1)!=sizeof(st)){errno=EFAULT;return -1;}
                return 0;
            }
            if(nr==SYS_statx && !(a[2]&AT_SYMLINK_NOFOLLOW)){
                struct statx sx={0};
                if(ng_host_call(SYS_statx,tree,"",AT_EMPTY_PATH,a[3],&sx))return -1;
                if(ng_guest_copy(pid,&sx,a[4],sizeof(sx),1)!=sizeof(sx)){errno=EFAULT;return -1;}
                return 0;
            }
        }
    }
    /* /proc/self in a direct syscall denotes the caller, not the listener.
     * Never resolve another process's fd against our private descriptor table. */
    if (!rooted && (nr==SYS_newfstatat || nr==SYS_statx || nr==SYS_faccessat || nr==SYS_faccessat2)) {
        const char *fd=!strncmp(path,"/proc/self/fd/",14)?path+14:
                       !strncmp(path,"/proc/thread-self/fd/",21)?path+21:NULL;
        if(fd && *fd && strlen(fd)<=10 && strspn(fd,"0123456789")==strlen(fd)) {
            snprintf(dst,sizeof(dst),"/proc/%d/fd/%.10s",pid,fd);
            strcpy(path,dst);
        }
    }
#endif
    if (nr == SYS_readlinkat) {
        const char *suffix = NULL;
        if (!rooted && !strncmp(path, "/proc/self/", 11)) suffix = path + 10;
        else if (!rooted && !strncmp(path, "/proc/thread-self/", 18)) suffix = path + 17;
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
        int dir;
#ifndef NG_SCOPED_ABI
        if(rooted && *path)
            dir=ng_mount_parent(volume_fd>=0?volume_fd:mount_view->anchor-1,pid,a[0],path,1);
        else
#endif
            dir=ng_child_base(pid,a[0],path);
        if (dir == -1) return -1;
        ssize_t length = readlinkat(dir, path, dst, cap);
        if (dir >= 0) ng_finish(dir, length);
#ifndef NG_SCOPED_ABI
        if(!rooted && ng_snapshots && length>0 && length<sizeof(dst) && !strncmp(path,"/proc/",6) && strstr(path,"/fd/")){
            dst[length]=0;
            for(struct ng_snapshot *v=ng_snapshots;v;v=v->next){
                size_t m=strlen(v->source);
                if(v->secret || v->writable || strncmp(dst,v->source,m) || dst[m]!='/')continue;
                size_t n=strlen(v->target);
                if(n+length-m>=sizeof(dst)){errno=ENAMETOOLONG;return -1;}
                memmove(dst+n,dst+m,length-m+1);
                memcpy(dst,v->target,n);length=n+length-m;
                if(length>cap)length=cap;
                break;
            }
        }
#endif
        if (length > 0 && ng_guest_copy(pid, dst, a[2], length, 1) != length) {
            errno = EFAULT;
            return -1;
        }
        return length;
    }
    // ddexec opens the selected executable using its already resolved host path.
    if (!rooted && nr==SYS_openat && !strcmp(path,executable) && !(a[2]&(O_WRONLY|O_RDWR|O_TRUNC|O_CREAT))) {
        *flags=SECCOMP_USER_NOTIF_FLAG_CONTINUE;
        return 0;
    }
    int base;
#ifndef NG_SCOPED_ABI
    if(job && job->outbound && !strcmp(path,"/etc/resolv.conf") &&
       (nr==SYS_newfstatat || nr==SYS_statx || nr==SYS_faccessat || nr==SYS_faccessat2)) {
        int fs=ng_store_open(AT_FDCWD,g_ddnatv_root,O_RDONLY|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
        if(fs<0) return -1;
        base=ng_mount_child(fs,pid,a[0],path);
        ng_finish(fs,base);
    } else if(rooted && *path && ((nr==SYS_fchownat && (a[4]&AT_SYMLINK_NOFOLLOW)) ||
              (nr==SYS_newfstatat && (a[3]&AT_SYMLINK_NOFOLLOW)) ||
              (nr==SYS_statx && (a[2]&AT_SYMLINK_NOFOLLOW)) || nr==SYS_unlinkat ||
              nr==SYS_renameat || nr==SYS_renameat2 || nr==SYS_linkat)) {
        base=ng_mount_parent(volume_fd>=0?volume_fd:mount_view->anchor-1,pid,a[0],path,1);
    } else if((job || (rooted && nr==SYS_openat && !(a[2]&(O_CREAT|O_TRUNC|O_ACCMODE)))) &&
              *path && (nr==SYS_openat || nr==SYS_newfstatat || nr==SYS_statx || nr==SYS_faccessat || nr==SYS_faccessat2 || nr==SYS_fchownat)) {
        base=ng_mount_parent(volume_fd>=0?volume_fd:mount_view->anchor-1,pid,a[0],path,1);
        if(base<0) return -1;
        struct stat raw;
        if(!ng_host_call(SYS_newfstatat,base,path,&raw,AT_SYMLINK_NOFOLLOW,0) && S_ISLNK(raw.st_mode)) {
            char guest[32];
            if(!ng_reference(base,path,guest)) {errno=ELOOP;return ng_finish(base,-1);}
            /* Check the open before O_TRUNC can alter an existing inode. */
            if(job && job->euid && nr==SYS_openat && !(a[2]&O_PATH)){
                int pin=ng_guest_open(guest,O_RDONLY|O_CLOEXEC,0);
                if(pin<0)return ng_finish(base,-1);
                int want=(a[2]&O_ACCMODE)==O_WRONLY?W_OK:(a[2]&O_ACCMODE)==O_RDWR?R_OK|W_OK:R_OK;
                if(a[2]&O_TRUNC)want|=W_OK;
                struct stat meta;
                int rc=fstat(pin,&meta);
                if(!rc && (volume_fd<0 || ng_attr_read(pin,NULL,acl_key,NULL,0)>=0))
                    rc=ng_job_permit(job,pin,&meta,want);
                ng_finish(pin,rc);
                if(rc)return ng_finish(base,-1);
            }
            close(base);
            base=AT_FDCWD;
            strcpy(path,guest);
        }
    } else if(volume_fd>=0) base=ng_mount_child(volume_fd,pid,a[0],path);
    else
#endif
    base=ng_child_base(pid,a[0],path);
    if(base==-1) {
#ifndef NG_SCOPED_ABI
        if(ng_pipes && (nr==SYS_fstat ||
           (nr==SYS_newfstatat && !*path && (a[3]&AT_EMPTY_PATH)))) {
            struct stat st;
            char label[64];
            snprintf(label,sizeof(label),"/proc/%d/fd/%d",pid,(int)a[0]);
            if(!ng_host_call(SYS_newfstatat,AT_FDCWD,label,&st,0,0) &&
               !ng_pipe_owner(pid,label,&st,0,0,0)) {
                if(ng_guest_copy(pid,&st,a[nr==SYS_fstat?1:2],sizeof(st),1)==sizeof(st)) return 0;
                errno=EFAULT;
                return -1;
            }
        }
#endif
        if(nr==SYS_fstat) { *flags=SECCOMP_USER_NOTIF_FLAG_CONTINUE; return 0; }
        return -1;
    }
    int r=-1;
    switch(nr) {
    case SYS_openat: {
        // FS-01: A publishable anonymous inode needs linkat through the caller's
        // fd table. Until supported by the managed store, report this at
        // open time so callers can use atomic named temporary files.
#ifndef NG_SCOPED_ABI
        if(!rooted && !ng_mount_enabled && ng_go_task_of(pid) &&
           (a[2]&O_TMPFILE)==O_TMPFILE && !(a[2]&O_EXCL)) {
            errno=EOPNOTSUPP;
            break;
        }
#endif
        const char *target = path;
        const char *suffix = !strncmp(path, "/proc/self/", 11) ? path + 10
                : !strncmp(path, "/proc/thread-self/", 18) ? path + 17 : NULL;
#ifndef NG_SCOPED_ABI
        /* A blocking FIFO open must run on the calling thread. Otherwise the
         * listener would be unable to service the matching open/close. */
        if (suffix && !strncmp(suffix, "/fd/", 4) && suffix[4] &&
            strspn(suffix+4,"0123456789")==strlen(suffix+4) && strlen(suffix+4)<=10) {
            struct stat own;
            snprintf(dst,sizeof(dst),"/proc/%d/fd/%.10s",pid,suffix+4);
            /* BuildKit reopens its O_PATH pin through its own procfs table. */
            if(!rooted && ng_snapshots && strtoul(suffix+4,NULL,10)<=INT_MAX &&
               (ng_snapshot_fd(pid,atoi(suffix+4)) || ng_executor_pin(pid,atoi(suffix+4)))){
                if(a[2]&(O_ACCMODE|O_CREAT|O_TRUNC)){errno=EROFS;return -1;}
                *flags=SECCOMP_USER_NOTIF_FLAG_CONTINUE;
                return 0;
            }
            if (!ng_host_call(SYS_newfstatat,AT_FDCWD,dst,&own,0,0) && S_ISFIFO(own.st_mode)) {
                *flags=SECCOMP_USER_NOTIF_FLAG_CONTINUE;
                return 0;
            }
        }
#endif
        if (suffix && (!strcmp(suffix, "/maps") || !strcmp(suffix, "/environ"))) {
            snprintf(dst, sizeof(dst), "/proc/%d%s", pid, suffix);
            target = dst;
        }
        int data=-2;
#ifndef NG_SCOPED_ABI
        if(!rooted && ng_musl_tun_session && !strcmp(path,NG_MUSL_TUN))
            data=ng_musl_tun_open(a[2]);
        else if(!rooted) data=ng_domain_open(path,a[2]);
#endif
        if(!rooted && data==-2) data=ng_open_proc_view_as(base, target, a[2], pid);
        if (data == -2) {
#ifndef NG_SCOPED_ABI
            if(job && (job->euid || !(a[3]&S_IRUSR)) && (a[2]&O_CREAT) && volume_fd==mount_view->anchor-1) {
                data=openat(base,path,a[2]|O_EXCL|O_NOFOLLOW,a[3]|0600);
                if(data>=0) {
                    char ref[32];
                    struct stat created;
                    if(fstat(data,&created) || ng_promote(base,path,ref)!=1 ||
                       ng_guest_owner(ref,job->euid,job->egid) ||
                       ng_guest_mode(ref,created.st_mode & a[3] & 0777)) {
                        int err=errno;
                        close(data);errno=err;data=-1;
                    }
                } else if(errno==EEXIST && !(a[2]&O_EXCL))
                    data=openat(base,path,(a[2]&~O_CREAT)|O_NOFOLLOW,0);
            } else
#endif
                data = openat(base, path, a[2]|(rooted?O_NOFOLLOW:0), a[3]);
        }
#ifndef NG_SCOPED_ABI
        if(data<0 && errno==EACCES && !rooted && !job &&
           !strcmp(path,"/proc/sys/fs/inotify/max_user_watches") &&
           !(a[2]&(O_ACCMODE|O_PATH|O_CREAT|O_TRUNC|O_DIRECTORY)))data=ng_watch_capacity();
        /* NG build jobs have no host cgroup. Its counters are absent. */
        if(data<0 && errno==EACCES && ng_mount_enabled && !rooted &&
           !strncmp(path,"/sys/fs/cgroup/docker/buildkit/",sizeof("/sys/fs/cgroup/docker/buildkit/")-1) &&
           !strstr(path,"/../"))errno=ENOENT;
        /* PSI is optional. Do not expose inaccessible host PSI as a guest capability. */
        if(data<0 && errno==EACCES && ng_mount_enabled && !rooted &&
           (!strcmp(path,"/proc/pressure/cpu") || !strcmp(path,"/proc/pressure/io") ||
            !strcmp(path,"/proc/pressure/memory")))errno=ENOENT;
        if(data<0 && errno==EACCES && ng_mount_enabled && !rooted && !strcmp(path,"/proc/stat") &&
           !(a[2]&(O_ACCMODE|O_CREAT|O_TRUNC|O_DIRECTORY)))data=ng_engine_stat(pid);
#endif
        if(data<0) break;
#ifndef NG_SCOPED_ABI
        if(job) {
            struct stat st;
            if(fstat(data,&st) || (!S_ISREG(st.st_mode) && !S_ISDIR(st.st_mode)) ||
               (job->euid && volume_fd<0 && !(a[2]&O_PATH) && ng_job_permit(job,data,&st,R_OK))) {
                close(data);errno=EACCES;break;
            }
        }
#endif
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
#ifndef NG_SCOPED_ABI
        if(!r && volume_fd>=0 && job) {st.st_uid=job->euid;st.st_gid=job->egid;}
#endif
        if(!r && ng_guest_copy(pid,&st,a[nr==SYS_fstat?1:2],sizeof(st),1)!=sizeof(st)) { errno=EFAULT; r=-1; }
        break;
    }
    case SYS_statx: {
        struct statx st={0};
        r=statx(base,path,a[2],a[3],&st);
#ifndef NG_SCOPED_ABI
        if(!r && volume_fd>=0 && job) {st.stx_uid=job->euid;st.stx_gid=job->egid;}
#endif
        if(!r && ng_guest_copy(pid,&st,a[4],sizeof(st),1)!=sizeof(st)) { errno=EFAULT; r=-1; }
        break;
    }
    case SYS_linkat:
    case SYS_renameat:
    case SYS_renameat2: {
        if(ng_string(pid,a[3],dst,sizeof(dst))) break;
        int other;
#ifndef NG_SCOPED_ABI
        if(!rooted && ng_snapshot_path(pid,a[2],dst,1)<0)break;
        if(volume_fd>=0) {
            if(ng_step_path(job,pid,a[2],dst))break;
            if(ng_image_resolve(mount_view->anchor-1,dst,0,job->mounts.bridge)) break;
            int dstroot=ng_volume_at(job->mounts.bridge,pid,a[2],dst);
            if(dstroot<0 && job->mounts.bridge && job->mounts.bridge->writable_image)
                dstroot=mount_view->anchor-1;
            if(dstroot!=volume_fd || !strcmp(dst,"/")) {errno=EXDEV;break;}
            other=ng_mount_parent(volume_fd,pid,a[2],dst,1);
        } else
#endif
        other=ng_child_base(pid,a[2],dst);
        if(other==-1) break;
        r=nr==SYS_linkat ? linkat(base,path,other,dst,a[4])
                         : renameat2(base,path,other,dst,nr==SYS_renameat2?a[4]:0);
        if(other>=0) ng_finish(other,r);
        break;
    }
    case SYS_unlinkat:
        r=unlinkat(base,path,a[2]);
#ifndef NG_SCOPED_ABI
        if(!r && ng_bound && path[0]=='/') {
            char actual[NG_SUN_MAX];
            ng_unix_purge(rewrite_unix_socket_path(path,actual,sizeof(actual)));
        }
#endif
        break;
    case SYS_mkdirat:
        r=mkdirat(base,path,a[2]);
#ifndef NG_SCOPED_ABI
        if(!r && job && (job->euid || job->egid) && volume_fd==mount_view->anchor-1)
            r=fchownat(base,path,job->euid,job->egid,AT_SYMLINK_NOFOLLOW);
#endif
        break;
    case SYS_mknodat:
        if(!S_ISFIFO(a[2])) {errno=EPERM;break;}
        if(!ng_search(base,path,1) && !ng_parent_write(base,path))
            r=mkfifoat(base,path,a[2]&07777);
        break;
    case SYS_fchownat:
#ifndef NG_SCOPED_ABI
        if(!a[4]) {
            r=ng_owned_socket_change(path,nr,a[2],a[3]);
            if(r!=-2) break;
        }
#endif
        r=fchownat(base,path,a[2],a[3],a[4]); break;
    case SYS_fchmodat:
#ifndef NG_SCOPED_ABI
        r=ng_owned_socket_change(path,nr,a[2],0);
        if(r!=-2) break;
#endif
        r=fchmodat(base,path,a[2],0); break;
    case SYS_faccessat:
    case SYS_faccessat2: r=faccessat(base,path,a[2],nr==SYS_faccessat?0:a[3]); break;
    default: errno=ENOSYS;
    }
    return base>=0?ng_finish(base,r):r;
}

static void ng_static_serve(int listener,pid_t child,const char *executable,int events,int traced) {
    int status=0,done=0;
    while(listener>=0) {
        unsigned n=2;
#ifdef NG_SCOPED_ABI
        struct pollfd p[]={{listener,POLLIN,0},{events,POLLIN,0}};
#else
        struct pollfd p[2+NG_NL_LIMIT]={{listener,POLLIN,0},{events,POLLIN,0}};
        for(unsigned i=0;i<ng_nl_end;i++) p[n++]=(struct pollfd){ng_ports[i].peer,POLLIN,0};
#endif
        int ready=poll(p,n,-1);
        if(ready<0 && errno==EINTR) continue;
        if(ready<=0) break;
#ifndef NG_SCOPED_ABI
        if(ng_nl_end) ng_nl_events(p+2);
#endif
        if(p[1].revents&POLLIN) {
            struct signalfd_siginfo sig;
            while(read(events,&sig,sizeof(sig))==sizeof(sig))
                if(sig.ssi_signo!=SIGCHLD && !done) kill(child,sig.ssi_signo);
#ifndef NG_SCOPED_ABI
            if(traced && ng_go_events(child,&status,&done,0)) _exit(125);
#endif
        }
        if(!(p[0].revents&POLLIN)) {
            if(p[0].revents&(POLLERR|POLLHUP|POLLNVAL)) break;
            continue;
        }
        struct seccomp_notif q={0};
        if(ioctl(listener,SECCOMP_IOCTL_NOTIF_RECV,&q)) {
            if(errno==EINTR || errno==ENOENT) continue;
            break;
        }
        struct seccomp_notif_resp reply={.id=q.id};
        if (ioctl(listener,SECCOMP_IOCTL_NOTIF_ID_VALID,&q.id)) continue;
        ng_status_origin=q.pid;
#ifndef NG_SCOPED_ABI
        /* This listener runs serially in the supervisor. Use the calling
         * task's mask for creation, then restore the daemon's private mask. */
        long prior=-1;
        if(q.data.nr==SYS_mkdirat || (q.data.nr==SYS_openat && (q.data.args[2]&O_CREAT))) {
            struct ng_go_task *task=ng_go_task_of(q.pid);
            // FS-03: 安装器临时调整 umask 时按创建者的掩码落盘，
            // 避免宿主掩码将 0440 收窄为 0400，影响配置校验。
            if(task && (!task->job_root || task->mounts.rooted)) {
                char label[64],buf[512];
                snprintf(label,sizeof(label),"/proc/%d/status",q.pid);
                int fd=ng_store_open(AT_FDCWD,label,O_RDONLY|O_CLOEXEC);
                if(fd>=0) {
                    ssize_t len=read(fd,buf,sizeof(buf)-1);
                    close(fd);
                    if(len>0) {
                        buf[len]=0;
                        const char *line=strstr(buf,"\nUmask:");
                        unsigned mask;
                        if(line && sscanf(line,"\nUmask: %o",&mask)==1 && mask<=0777)
                            prior=ng_host_call(SYS_umask,mask,0,0,0,0);
                    }
                }
            }
        }
#endif
#ifndef NG_SCOPED_ABI
        /* Go can interrupt a seccomp notification with SIGURG and retry
         * prctl. Roll back undelivered activation before servicing a retry. */
        struct ng_go_task previous,*activating=NULL;
        if(q.data.nr==SYS_prctl && q.data.args[0]==NG_GUEST_EXEC_VIEW){
            activating=ng_go_task_of(q.pid);
            if(activating)previous=*activating;
        }
#endif
        long result=ng_static_request(listener,&q,&reply.flags,executable);
#ifndef NG_SCOPED_ABI
        if(prior>=0) {
            int saved=errno;
            ng_host_call(SYS_umask,prior,0,0,0,0);
            errno=saved;
        }
#endif
        ng_status_origin=0;
        #ifndef NG_SCOPED_ABI
        if(result>=0 && q.data.nr==SYS_prctl && q.data.args[0]==NG_JOB_SHM && q.data.args[1]==1) continue;
#endif
        if(result>=0 && (q.data.nr==SYS_openat || q.data.nr==SYS_socket) && !reply.flags) continue;
        if(result<0) reply.error=-errno;
        else reply.val=result;
        int sent;
        do sent=ioctl(listener,SECCOMP_IOCTL_NOTIF_SEND,&reply);while(sent<0 && errno==EINTR);
#ifndef NG_SCOPED_ABI
        if(sent<0 && activating && result==0) {
            ng_mount_release(&activating->mounts);
            free(activating->job_root);
            *activating=previous;
        }
#endif
    }
    if(listener>=0) close(listener);
#ifndef NG_SCOPED_ABI
    /* Listener HUP can precede the last traced thread's exit report.
     * Waiting exclusively for the group leader here can deadlock. */
    if(traced && ng_go_events(child,&status,&done,1)) _exit(125);
    ng_unix_purge(NULL);
    ng_pipe_release(0);
    while(ng_snapshots)ng_snapshot_remove(&ng_snapshots);
    ng_domain_clear();
#endif
    if(events>=0) close(events);
    if(!done) while(waitpid(child,&status,0)<0) if(errno!=EINTR) _exit(125);
    _exit(WIFEXITED(status)?WEXITSTATUS(status):128+WTERMSIG(status));
}

static int ng_static_start(const char *executable, int copy, const char *go_image) {
    int direct_go=go_image!=NULL;
#ifndef NG_SCOPED_ABI
    const char *network=getenv("NG_NETLINK_MODE");
    ng_nl_enabled=direct_go && network && !strcmp(network,"loopback");
    const char *mounts=getenv("NG_MOUNT_VIEW");
    ng_mount_enabled=direct_go && mounts && !strcmp(mounts,"private");
    const char *peers=getenv("NG_PEER_VIEW");
    ng_peer_view=direct_go && peers && !strcmp(peers,"tree");
#endif
    int pair[2];
    if(socketpair(AF_UNIX,SOCK_SEQPACKET|SOCK_CLOEXEC,0,pair)) return -1;
    pid_t child=fork();
    if(child<0) { close(pair[0]); close(pair[1]); return -1; }
    unsigned char traced=0;
    if(child) {
        close(pair[1]);
        // 图形应用同样会通过 CLOEXEC 管道等待静态助手完成 exec。
        // 监督器保留写端会让启动器卡在 read，子程序则一直等初始化消息。
        ng_close_launch_channels(pair[0]);
#ifdef NG_SCOPED_ABI
        int events=direct_go?ng_go_signals():-1;
#else
        // 普通静态 ELF 也需要处理监听路径，但不启用 Go 的 exec 和网络分支。
        int events=ng_go_signals();
#endif
#ifndef NG_SCOPED_ABI
        // 在监督器自己的进程中记录，避免多个并发 exec 互相改变预加载策略。
        ng_musl_tun_session=direct_go && ng_musl_tun_available(executable);
        if(events>=0 && ng_go_attach(child)==0) {
            char guest[PATH_MAX];
            const char *image=direct_go?go_image:executable;
            const char *path=guest_path_of_host_dir(image,guest,sizeof(guest));
            if(ng_go_record(child,path?path:image)) _exit(125);
            traced=1;
        }
#endif
        if(send(pair[0],&traced,1,MSG_NOSIGNAL)!=1) _exit(125);
        int listener=ng_pass_listener(pair[0],-1);
        close(pair[0]);
        ng_static_serve(listener,child,executable,events,traced);
    }
    close(pair[0]);
    if (copy >= 0) close(copy);
    prctl(PR_SET_PDEATHSIG,SIGKILL);
    if(recv(pair[1],&traced,1,0)!=1) _exit(125);
    int fd=ng_listener(traced && direct_go,traced);
    if(fd<0 || ng_pass_listener(pair[1],fd)) { perror("NG static listener"); _exit(125); }
    close(fd);
    close(pair[1]);
    return 0;
}
