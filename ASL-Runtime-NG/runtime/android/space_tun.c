// NG 空间专用 Linux ABI 插件。普通动态会话从启动起即可按需创建虚拟网卡。
// 控制请求通过每空间随机端点，数据描述符由 SCM_RIGHTS 返回，读写和 poll 直接走内核。
#define _GNU_SOURCE
#include <dlfcn.h>
#include <fcntl.h>
#include <sys/socket.h>
#include <sys/uio.h>
#include <sys/un.h>
#include <sys/syscall.h>
#include <asm/ioctl.h>
#include <linux/if.h>
#include <linux/if_tun.h>
#include <linux/sockios.h>
#include <linux/route.h>
#include <netinet/in.h>
#include <stdlib.h>
#include <string.h>
#include <stdint.h>
#include <unistd.h>
#include <errno.h>
#include <stdarg.h>
#include <stdatomic.h>
#include <stdio.h>
#include <linux/memfd.h>
extern int *__errno_location(void);
#undef errno
#define errno (*__errno_location())
struct request { int op; char name[16]; int value; uint32_t ip,mask; char reserved[8]; uint8_t source[16]; uint32_t mark,guest_uid; };
_Static_assert(sizeof(struct request)==64, "control ABI");
// 插件加载期间（例如 GStreamer 探测 libcamera）会在持有加载器锁时启动工作线程。
// 若工作线程第一次 socket/read 再调用 dlsym，可能与库的构造函数互等。
// 在 NG 自己的构造期解析下一层；更早的加载器调用仍然按需解析。
#define NG_SYMBOLS(X) X(ioctl) X(socket) X(sendmsg) X(recvmsg) X(bind) X(getpeername) X(getsockname) X(recvfrom) X(recv) X(readv) X(writev) X(send) X(connect) X(sendto) X(listen) X(accept4) X(setsockopt) X(getsockopt) X(if_nametoindex) X(read) X(write) X(open) X(openat) X(open64) X(openat64) X(fopen) X(fopen64)
#define NG_SLOT(sym) static void *ng_next_##sym;
NG_SYMBOLS(NG_SLOT)
#define NG_RESOLVE(sym) ng_next_##sym=dlsym(RTLD_NEXT,#sym);
__attribute__((constructor)) static void ng_load_next(void){NG_SYMBOLS(NG_RESOLVE)}
#define NG_NEXT(sym) (ng_next_##sym ? ng_next_##sym : dlsym(RTLD_NEXT,#sym))

static int fail(int n){errno=n;return -1;}
static uint64_t cookie(int fd);
static int control(struct request *req,int *out) {
    int op=req->op;
    // 仅用于诊断显示，授权仍由空间租约和宿主对端凭据决定。
    if((req->op>=20 && req->op<=23)||req->op==31||req->op==32||req->op==38||req->op==39)
        req->guest_uid=geteuid();
    // 同一份客体库覆盖已打开的终端和后启动的程序。只有 TUNSETIFF 唤醒
    // 主进程，其余请求查数据端点，未创建网卡时保留原网络栈和接口探测。
    const char *key=getenv("NG_TUN_AUTO");
    int automatic=key!=NULL;
    if(!automatic)key=getenv("NG_TUN_ENDPOINT");
    if(!key || strncmp(key,"ng-tun-",7) || strlen(key)>80) return fail(ENODEV);
    struct sockaddr_un sa={.sun_family=AF_UNIX};
    strcpy(sa.sun_path+1,key);
    if(automatic && op==1){
        req->guest_uid=geteuid();
        if(req->guest_uid)return fail(EPERM);
        // ng-tun- + 36 字节进程标识 + 36 字节空间标识。启动控制与数据控制分离。
        if(strlen(key)!=79)return fail(ENODEV);
        strcpy(sa.sun_path+1+43,"-wake");
    }
    int sock=socket(AF_UNIX,SOCK_STREAM|SOCK_CLOEXEC,0);
    if(sock<0)return -1;
    int error=EIO;
    if(syscall(SYS_connect,sock,&sa,offsetof(struct sockaddr_un,sun_path)+1+strlen(sa.sun_path+1))<0) {
        error=automatic && errno==ECONNREFUSED && op!=1 ? ENOENT : ENODEV;
        goto end;
    }
    struct timeval tv={.tv_sec=3};
    setsockopt(sock,SOL_SOCKET,SO_RCVTIMEO,&tv,sizeof(tv));
    if(automatic && op==1 && send(sock,key+43,36,MSG_NOSIGNAL)!=36)goto end;
    if(send(sock,req,sizeof(*req),MSG_NOSIGNAL)!=sizeof(*req))goto end;
    union { struct cmsghdr align; char data[CMSG_SPACE(sizeof(int))]; } ancillary;
    struct iovec io={req,sizeof(*req)};
    struct msghdr msg={.msg_iov=&io,.msg_iovlen=1,.msg_control=ancillary.data,.msg_controllen=sizeof(ancillary)};
    ssize_t n=recvmsg(sock,&msg,MSG_WAITALL|MSG_CMSG_CLOEXEC);
    if(n<0)goto end;
    struct cmsghdr *c=CMSG_FIRSTHDR(&msg);
    int fd=-1;
    if(c && c->cmsg_level==SOL_SOCKET && c->cmsg_type==SCM_RIGHTS && c->cmsg_len==CMSG_LEN(sizeof(int)))
        memcpy(&fd,CMSG_DATA(c),sizeof(fd));
    if(n==sizeof(*req))error=req->op;
    if(fd>=0 && (error || !out))close(fd);
    if(!error && out){
        if(fd<0)error=EIO;
        else {
            *out=fd;
            // 只回报实际交接的客体端 SO_COOKIE。诊断失败不阻塞数据收发。
            if((op>=20 && op<=23)||op==31||op==32||op==34||op==38||op==39){
                uint64_t id=cookie(fd);
                if(id)send(sock,&id,sizeof(id),MSG_NOSIGNAL|MSG_DONTWAIT);
            }
        }
    }
end:
    close(sock);
    return error?fail(error):0;
}
static int tunpath(const char *p){return p && !strcmp(p,"/dev/net/tun");}
// Android 应用不能读宿主 ip_local_port_range。仅在启用空间网络的进程中，
// 由分配器提供只读、可回卷的快照，覆盖 libc 内部不会经过 open 的 fopen 路径。
static int range_path(const char *p){
    return p && !strcmp(p,"/proc/sys/net/ipv4/ip_local_port_range");
}
static int range_file(int flags){
    if((flags&O_ACCMODE)!=O_RDONLY || flags&O_TRUNC)return fail(EACCES);
    if(flags&O_DIRECTORY)return fail(ENOTDIR);
    struct request req={.op=42};
    if(control(&req,NULL))return -1;
    size_t size=strnlen(req.name,sizeof(req.name));
    if(!size || size==sizeof(req.name))return fail(EIO);
    int fd=syscall(SYS_memfd_create,"ng-port-range",MFD_ALLOW_SEALING|((flags&O_CLOEXEC)?MFD_CLOEXEC:0));
    if(fd<0)return -1;
    if(syscall(SYS_write,fd,req.name,size)!=(ssize_t)size || lseek(fd,0,SEEK_SET)<0 ||
       fcntl(fd,F_ADD_SEALS,F_SEAL_SHRINK|F_SEAL_GROW|F_SEAL_WRITE|F_SEAL_SEAL)<0){
        int e=errno;close(fd);return fail(e?e:EIO);
    }
    return fd;
}
#define RANGE_FOPEN(fn) FILE *fn(const char *p,const char *mode){ \
    if(!range_path(p))return ((FILE*(*)(const char*,const char*))NG_NEXT(fn))(p,mode); \
    if(mode[0]!='r'||strchr(mode,'+')){errno=EACCES;return NULL;} \
    int fd=range_file(strchr(mode,'e')?O_CLOEXEC:0);if(fd<0){ \
        if(errno==ENOENT)return ((FILE*(*)(const char*,const char*))NG_NEXT(fn))(p,mode); \
        return NULL; } \
    FILE *f=fdopen(fd,mode);if(!f){int e=errno;close(fd);errno=e;}return f; }
RANGE_FOPEN(fopen)
#undef fopen64
RANGE_FOPEN(fopen64)
// 使用内核 socket cookie 标识打开实例，避免 close 后 FD 数字复用误认其他文件。
struct handle { uint64_t cookie; char name[16]; };
static struct handle handles[128];
static atomic_flag guard=ATOMIC_FLAG_INIT;
static uint64_t cookie(int fd){
    int saved=errno;
    uint64_t value=0; socklen_t len=sizeof(value);
    if(syscall(SYS_getsockopt,fd,SOL_SOCKET,SO_COOKIE,&value,&len))value=0;
    errno=saved;
    return value;
}
static int lookup(int fd,char *name,int save){
    uint64_t id=cookie(fd);
    if(!id)return 0;
    while(atomic_flag_test_and_set(&guard)){}
    static unsigned pos;
    int ok=0;
    if(save){
        struct handle *h=&handles[pos++%128]; h->cookie=id;memcpy(h->name,name,16);ok=1;
    }else for(unsigned i=0;i<128;i++)if(handles[i].cookie==id){memcpy(name,handles[i].name,16);ok=1;break;}
    atomic_flag_clear(&guard);
    return ok;
}
static int device(int flags){
    if((flags&O_ACCMODE)!=O_RDWR)return fail(EACCES);
    int fd=socket(AF_UNIX,SOCK_SEQPACKET|(flags&(O_NONBLOCK|O_CLOEXEC)),0);
    char blank[16]={0};
    if(fd>=0 && !lookup(fd,blank,1)){close(fd);return fail(ENOTSUP);}
    return fd;
}
#define MODE(flags) (((flags)&O_CREAT)||(((flags)&O_TMPFILE)==O_TMPFILE))
#define OPEN(fn) int fn(const char *path,int flags,...){ \
    if(tunpath(path))return device(flags); \
    if(range_path(path)){int f=range_file(flags);if(f>=0||errno!=ENOENT)return f;} \
    va_list ap;va_start(ap,flags);int mode=MODE(flags)?va_arg(ap,int):0;va_end(ap); \
    return ((int(*)(const char*,int,...))NG_NEXT(fn))(path,flags,mode); }
#define OPENAT(fn) int fn(int dir,const char *path,int flags,...){ \
    if(tunpath(path))return device(flags); \
    if(range_path(path)){int f=range_file(flags);if(f>=0||errno!=ENOENT)return f;} \
    va_list ap;va_start(ap,flags);int mode=MODE(flags)?va_arg(ap,int):0;va_end(ap); \
    return ((int(*)(int,const char*,int,...))NG_NEXT(fn))(dir,path,flags,mode); }
OPEN(open)
OPENAT(openat)
#undef open64
#undef openat64
OPEN(open64)
OPENAT(openat64)

int ioctl(int fd,int cmd,...){
    va_list args;va_start(args,cmd);void *ptr=va_arg(args,void*);va_end(args);
    int (*next)(int,int,...)=NG_NEXT(ioctl);
    struct request req={0};
    struct ifreq *ifr=ptr;
    if(cmd==TUNSETIFF || cmd==(int)TUNGETIFF || cmd==(int)TUNGETFEATURES){
        if(!lookup(fd,req.name,0))return next(fd,cmd,ptr);
        if(!ptr)return fail(EFAULT);
        if(cmd==(int)TUNGETFEATURES){*(unsigned*)ptr=IFF_TUN|IFF_NO_PI;return 0;}
        if(cmd==TUNSETIFF){
            if(req.name[0])return fail(EINVAL);
            if((uint16_t)ifr->ifr_flags!=(IFF_TUN|IFF_NO_PI))return fail(EOPNOTSUPP);
            memcpy(req.name,ifr->ifr_name,16);
            req.op=1;
            int link=-1;
            if(control(&req,&link))return -1;
            int flags=fcntl(fd,F_GETFL);
            int clo=fcntl(fd,F_GETFD);
            if(fcntl(link,F_SETFL,flags&O_NONBLOCK)<0 || syscall(SYS_dup3,link,fd,(clo&FD_CLOEXEC)?O_CLOEXEC:0)<0){
                int err=errno;close(link);return fail(err);
            }
            close(link);
            if(!lookup(fd,req.name,1))return fail(EIO);
        }
        if(!req.name[0])return fail(EBADFD);
        memcpy(ifr->ifr_name,req.name,16);
        ifr->ifr_flags=IFF_TUN|IFF_NO_PI;
        return 0;
    }
    // AF_INET6 下 Linux 使用 in6_ifreq 和 in6_rtmsg，不能按 IPv4 ifreq 解读。
    if(cmd==SIOCSIFADDR || cmd==SIOCDIFADDR || cmd==SIOCADDRT || cmd==SIOCDELRT){
        int domain=0;
        socklen_t size=sizeof(domain);
        if(!ptr)return fail(EFAULT);
        if(getsockopt(fd,SOL_SOCKET,SO_DOMAIN,&domain,&size)<0)return -1;
        if(domain==AF_INET6){
            if(cmd==SIOCSIFADDR || cmd==SIOCDIFADDR){
                struct addr6 {struct in6_addr addr;uint32_t bits;int index;} *a=ptr;
                req.op=cmd==SIOCSIFADDR?13:16;
                req.value=a->index;
                memcpy(req.name,&a->bits,4);
                memcpy((char*)&req+24,&a->addr,16);
            }else{
                struct route6 {struct in6_addr dst,src,gateway;uint32_t type;uint16_t bits,srcbits;
                    uint32_t metric;unsigned long info;uint32_t flags;int index;} *r=ptr;
                if((r->flags&RTF_GATEWAY)||r->srcbits)return fail(EOPNOTSUPP);
                req.op=cmd==SIOCADDRT?14:15;
                req.value=r->index;
                memcpy(req.name,&r->bits,2);
                memcpy((char*)&req+24,&r->dst,16);
            }
            return control(&req,NULL);
        }
        if(cmd==SIOCDIFADDR)return fail(EOPNOTSUPP);
    }
    if(cmd==SIOCADDRT || cmd==SIOCDELRT){
        struct rtentry *rt=ptr;
        if(!rt || !rt->rt_dev || (rt->rt_flags & RTF_GATEWAY))return fail(EOPNOTSUPP);
        req.op=cmd==SIOCADDRT?10:11;
        strncpy(req.name,rt->rt_dev,15);
        req.ip=((struct sockaddr_in*)&rt->rt_dst)->sin_addr.s_addr;
        req.mask=((struct sockaddr_in*)&rt->rt_genmask)->sin_addr.s_addr;
        return control(&req,NULL);
    }
    switch(cmd){
        case SIOCSIFFLAGS:req.op=2;break;
        case SIOCGIFFLAGS:req.op=3;break;
        case SIOCSIFMTU:req.op=4;break;
        case SIOCGIFMTU:req.op=5;break;
        case SIOCSIFADDR:req.op=6;break;
        case SIOCGIFADDR:req.op=7;break;
        case SIOCSIFNETMASK:req.op=8;break;
        case SIOCGIFNETMASK:req.op=9;break;
        case SIOCGIFTXQLEN:case SIOCGIFINDEX:req.op=12;break;
        default:return next(fd,cmd,ptr);
    }
    if(!ptr)return fail(EFAULT);
    memcpy(req.name,ifr->ifr_name,16);
    req.value=cmd==SIOCSIFFLAGS?ifr->ifr_flags:ifr->ifr_mtu;
    struct sockaddr_in *addr=(struct sockaddr_in*)&ifr->ifr_addr;
    req.ip=req.mask=addr->sin_addr.s_addr;
    if(control(&req,NULL)) {
        if((errno==ENODEV||errno==ENOENT) && (cmd==SIOCGIFFLAGS||cmd==SIOCGIFMTU||cmd==SIOCGIFADDR||cmd==SIOCGIFNETMASK||cmd==SIOCGIFINDEX))
            return next(fd,cmd,ptr);
        return -1;
    }
    switch(cmd){
        case SIOCGIFFLAGS:ifr->ifr_flags=req.value;break;
        case SIOCGIFTXQLEN:ifr->ifr_qlen=500;break;
        case SIOCGIFMTU:case SIOCGIFINDEX:ifr->ifr_mtu=req.value;break;
        case SIOCGIFADDR:case SIOCGIFNETMASK:
            memset(addr,0,sizeof(*addr));addr->sin_family=AF_INET;
            addr->sin_addr.s_addr=cmd==SIOCGIFADDR?req.ip:req.mask;break;
    }
    return 0;
}

// 用内核 socket cookie 关联四元组，避免描述符复用、dup 和正常关闭后误报地址。
struct flow_info {
    uint64_t id;
    struct sockaddr_in6 remote,local;
    int type,unconnected,token,multiplex; uint32_t mark;
    socklen_t size;
};
static struct flow_info cache[1024];
static unsigned cursor;
static int flow_info(int fd,struct flow_info *f,int save){
    static atomic_bool populated;
    if(!save && !atomic_load_explicit(&populated,memory_order_relaxed))return 0;
    uint64_t id=cookie(fd);
    if(!id)return 0;
    int found=0;
    while(atomic_flag_test_and_set(&guard)){}
    if(save){
        atomic_store_explicit(&populated,1,memory_order_relaxed);
        f->id=id;
        for(unsigned i=0;i<1024;i++)if(cache[i].id==id){cache[i]=*f;found=1;break;}
        if(!found){cache[cursor++%1024]=*f;found=1;}
    }else for(unsigned i=0;i<1024;i++)if(cache[i].id==id){*f=cache[i];found=1;break;}
    atomic_flag_clear(&guard);
    return found;
}
static int address_out(struct sockaddr *sa,socklen_t *len,const void *src,socklen_t n){
    if(!sa || !len)return fail(EFAULT);
    memcpy(sa,src,*len<n?*len:n);
    *len=n;return 0;
}

// Guest rtnetlink uses a private sequenced socket. Never forward route changes to Android.
#include <linux/netlink.h>
enum { NG_NETLINK=900, NG_LISTENER=901, NG_UEVENT=902 };
int socket(int domain,int type,int protocol){
    int (*next)(int,int,int)=NG_NEXT(socket);
    // 没有 udevd 的容器中，libudev 仍会为零组监听申请一个可轮询的 FD。
    // Android 拒绝创建内核 uevent socket，部分客户端随后解引用空的 monitor。
    // 只在宿主拒绝时提供独立、无发送者的空接收队列，保留 poll/dup/close 语义。
    // 不接收宿主设备事件，不把无法支持的多播订阅报告为成功。
    if(domain==AF_NETLINK && protocol==NETLINK_KOBJECT_UEVENT &&
       (type & ~(SOCK_NONBLOCK|SOCK_CLOEXEC))==SOCK_RAW){
        int raw=next(domain,type,protocol);
        if(raw>=0 || (errno!=EACCES && errno!=EPERM))return raw;
        int fd=next(AF_UNIX,SOCK_DGRAM|(type&(SOCK_NONBLOCK|SOCK_CLOEXEC)),0);
        if(fd<0)return -1;
        struct flow_info f={.type=NG_UEVENT};
        if(!flow_info(fd,&f,1)){close(fd);return fail(EIO);}
        return fd;
    }
    if(domain!=AF_NETLINK || (protocol!=NETLINK_ROUTE && protocol!=NETLINK_SOCK_DIAG))return next(domain,type,protocol);
    struct request r={.op=30,.value=protocol};
    int fd;
    if(control(&r,&fd)){
        if(errno==ENOENT)return next(domain,type,protocol);
        return -1;
    }
    struct flow_info f={.type=NG_NETLINK};
    if(!flow_info(fd,&f,1)){close(fd);return fail(EIO);}
    if(!(type&SOCK_CLOEXEC))fcntl(fd,F_SETFD,0);
    if(type&SOCK_NONBLOCK)fcntl(fd,F_SETFL,O_NONBLOCK);
    return fd;
}
static int netlink(int fd){
    struct flow_info f;
    return flow_info(fd,&f,0)&&(f.type==NG_NETLINK || f.type==NG_UEVENT);
}
static struct sockaddr_nl kernel={.nl_family=AF_NETLINK};
// 未连接 UDP 共享一个内核收包队列。每个包携带独立地址而不是用最后一次
// sendto 的目标解释所有应答。头布局和 TunDatagrams.kt 保持同步。
struct udp_envelope { uint32_t mark; struct sockaddr_in6 address; };
_Static_assert(sizeof(struct udp_envelope)==32,"UDP local ABI");
static atomic_bool datagram_seen;
static int is_mux(int fd,struct flow_info *f){
    if(!atomic_load_explicit(&datagram_seen,memory_order_relaxed))return 0;
    return flow_info(fd,f,0) && f->multiplex;
}
static int diverted(int fd,const struct sockaddr *sa,socklen_t len,int datagram);
static ssize_t udp_message(int fd,struct msghdr *m,int flags,int sending,const struct flow_info *f){
    if(!m)return fail(EFAULT);
    if(m->msg_iovlen>=1024)return fail(EMSGSIZE);
    if(m->msg_iovlen && !m->msg_iov)return fail(EFAULT);
    struct udp_envelope envelope={.mark=f->mark};
    struct iovec small[9],*vec=small;
    if(sending){
        if(!m->msg_name)return fail(EDESTADDRREQ);
        if(m->msg_namelen<f->size)return fail(EINVAL);
        if(m->msg_controllen)return fail(EOPNOTSUPP);
        memcpy(&envelope.address,m->msg_name,f->size);
        if(envelope.address.sin6_family!=f->local.sin6_family)return fail(EAFNOSUPPORT);
        if(!envelope.address.sin6_port)return fail(EINVAL);
        size_t left=f->size==28?65527:65507;
        for(size_t i=0;i<m->msg_iovlen;i++){
            if(m->msg_iov[i].iov_len>left)return fail(EMSGSIZE);
            left-=m->msg_iov[i].iov_len;
        }
    }
    if(m->msg_iovlen>8){
        vec=malloc(sizeof(*vec)*(m->msg_iovlen+1));
        if(!vec)return fail(ENOMEM);
    }
    vec[0]=(struct iovec){&envelope,sizeof(envelope)};
    if(m->msg_iovlen)memcpy(vec+1,m->msg_iov,m->msg_iovlen*sizeof(*vec));
    struct msghdr wire={.msg_iov=vec,.msg_iovlen=m->msg_iovlen+1};
    // wire 已含客体目的地址。直接交给下层 AF_UNIX 实现，避免再次进入
    // 客体 UDP 无地址写入检查，否则会把内部消息当作无目标报文拒绝。
    ssize_t rc=sending
        ? ((ssize_t(*)(int,const struct msghdr*,int))NG_NEXT(sendmsg))(fd,&wire,flags)
        : ((ssize_t(*)(int,struct msghdr*,int))NG_NEXT(recvmsg))(fd,&wire,flags);
    int saved=errno;
    if(vec!=small)free(vec);
    if(rc<0)return fail(saved);
    if(!rc)return fail(ENETDOWN);
    if((size_t)rc<sizeof(envelope))return fail(EPROTO);
    if(!sending){
        if(m->msg_name){
            if(address_out(m->msg_name,&m->msg_namelen,&envelope.address,f->size))return -1;
        }else m->msg_namelen=0;
        m->msg_flags=wire.msg_flags;
        m->msg_controllen=0;
    }
    return rc-sizeof(envelope);
}
static int virtual_bind(int fd,const struct sockaddr *sa,int six,int port){
    struct request r={.op=six?32:31,.value=port};
    memcpy((char*)&r+24,(const char*)sa+(six?8:4),six?16:4);
    int link;
    if(control(&r,&link))return -1;
    struct flow_info f={.type=NG_LISTENER,.size=six?28:16};
    memcpy(&f.local,sa,f.size);
    f.local.sin6_port=htons(r.value);
    memcpy(&f.unconnected,r.name,4);
    int flags=fcntl(fd,F_GETFL),clo=fcntl(fd,F_GETFD);
    if(flags<0 || clo<0 || !flow_info(link,&f,1)||fcntl(link,F_SETFL,flags&O_NONBLOCK)<0 ||
       syscall(SYS_dup3,link,fd,(clo&FD_CLOEXEC)?O_CLOEXEC:0)<0){
        int e=errno;close(link);return fail(e?e:EIO);
    }
    close(link);return 0;
}
int bind(int fd,const struct sockaddr *sa,socklen_t len){
    if(netlink(fd)){
        if(!sa || len<sizeof(kernel) || sa->sa_family!=AF_NETLINK)return fail(EINVAL);
        return ((const struct sockaddr_nl*)sa)->nl_groups?fail(EOPNOTSUPP):0;
    }
    if(sa && ((sa->sa_family==AF_INET && len>=16)||(sa->sa_family==AF_INET6 && len>=28))){
        int type=0; socklen_t size=sizeof(type);
        int six=sa->sa_family==AF_INET6;
        int port=ntohs(((const struct sockaddr_in*)sa)->sin_port);
        if(!port){
            struct request r={.op=six?37:36};
            memcpy((char*)&r+24,(const char*)sa+(six?8:4),six?16:4);
            if(!control(&r,NULL)){
                struct flow_info f={0};flow_info(fd,&f,0);
                if(f.size)return fail(EINVAL);
                f.size=six?28:16;memcpy(&f.local,sa,f.size);
                return flow_info(fd,&f,1)?0:fail(EIO);
            }
        }
        if(port && !getsockopt(fd,SOL_SOCKET,SO_TYPE,&type,&size) && type==SOCK_STREAM){
            if(!virtual_bind(fd,sa,six,port))return 0;
            if(errno!=ENOENT && errno!=ENODEV)return -1;
        }
    }
    return ((int(*)(int,const struct sockaddr*,socklen_t))NG_NEXT(bind))(fd,sa,len);
}
ssize_t sendmsg(int fd,const struct msghdr *m,int flags){
    struct msghdr copy;
    if(m && netlink(fd)){copy=*m;copy.msg_name=NULL;copy.msg_namelen=0;m=&copy;}
    else if(m){
        int rc=diverted(fd,m->msg_name,m->msg_namelen,1);
        if(rc<0)return -1;
        struct flow_info f;
        if(is_mux(fd,&f)){copy=*m;return udp_message(fd,&copy,flags,1,&f);}
        if(rc){copy=*m;copy.msg_name=NULL;copy.msg_namelen=0;m=&copy;}
    }
    return ((ssize_t(*)(int,const struct msghdr*,int))NG_NEXT(sendmsg))(fd,m,flags);
}
static void nl_pid(void *data,size_t n){
    if(n>=16 && data)((struct nlmsghdr*)data)->nlmsg_pid=getpid();
}
ssize_t recvmsg(int fd,struct msghdr *m,int flags){
    struct flow_info f;
    if(is_mux(fd,&f))return udp_message(fd,m,flags,0,&f);
    int nl=m && netlink(fd);
    socklen_t len=nl?m->msg_namelen:0;
    ssize_t n=((ssize_t(*)(int,struct msghdr*,int))NG_NEXT(recvmsg))(fd,m,flags);
    if(n>0 && nl){
        if(m->msg_name){address_out(m->msg_name,&len,&kernel,sizeof(kernel));m->msg_namelen=len;}
        if(m->msg_iovlen && m->msg_iov[0].iov_len>=16)nl_pid(m->msg_iov[0].iov_base,n);
    }
    return n;
}
int getpeername(int fd,struct sockaddr *sa,socklen_t *len){
    struct flow_info f;
    if(flow_info(fd,&f,0) && f.type)return f.unconnected?fail(ENOTCONN):address_out(sa,len,&f.remote,f.size);
    return ((int(*)(int,struct sockaddr*,socklen_t*))NG_NEXT(getpeername))(fd,sa,len);
}
int getsockname(int fd,struct sockaddr *sa,socklen_t *len){
    struct flow_info f;
    if(netlink(fd)){
        struct sockaddr_nl addr={.nl_family=AF_NETLINK,.nl_pid=getpid()};
        return address_out(sa,len,&addr,sizeof(addr));
    }
    if(flow_info(fd,&f,0) && f.size)return address_out(sa,len,&f.local,f.size);
    return ((int(*)(int,struct sockaddr*,socklen_t*))NG_NEXT(getsockname))(fd,sa,len);
}
ssize_t recvfrom(int fd,void *buf,size_t n,int flags,struct sockaddr *sa,socklen_t *len){
    struct flow_info f;
    if(is_mux(fd,&f)){
        if(sa && !len)return fail(EFAULT);
        struct iovec io={buf,n};
        struct msghdr m={.msg_name=sa,.msg_namelen=sa?*len:0,.msg_iov=&io,.msg_iovlen=1};
        ssize_t rc=udp_message(fd,&m,flags,0,&f);
        if(rc>=0 && sa)*len=m.msg_namelen;
        return rc;
    }
    int routed=sa && flow_info(fd,&f,0) && f.type;
    ssize_t result=((ssize_t(*)(int,void*,size_t,int,struct sockaddr*,socklen_t*))NG_NEXT(recvfrom))
        (fd,buf,n,flags,routed?NULL:sa,routed?NULL:len);
    if(result>0 && routed && f.type==NG_NETLINK){
        if(n>=16)nl_pid(buf,result);
        if(address_out(sa,len,&kernel,sizeof(kernel)))return -1;
        return result;
    }
    if(result>=0 && routed && address_out(sa,len,&f.remote,f.size))return -1;
    return result;
}
ssize_t recv(int fd,void *buf,size_t n,int flags){
    struct flow_info f;
    if(is_mux(fd,&f))return recvfrom(fd,buf,n,flags,NULL,NULL);
    return ((ssize_t(*)(int,void*,size_t,int))NG_NEXT(recv))(fd,buf,n,flags);
}
ssize_t read(int fd,void *buf,size_t n){
    struct flow_info f;
    if(is_mux(fd,&f))return n?recvfrom(fd,buf,n,0,NULL,NULL):0;
    return ((ssize_t(*)(int,void*,size_t))NG_NEXT(read))(fd,buf,n);
}
ssize_t readv(int fd,const struct iovec *iov,int count){
    struct flow_info f;
    if(is_mux(fd,&f)){
        if(count<0)return fail(EINVAL);
        struct msghdr m={.msg_iov=(struct iovec*)iov,.msg_iovlen=count};
        return count?udp_message(fd,&m,0,0,&f):0;
    }
    return ((ssize_t(*)(int,const struct iovec*,int))NG_NEXT(readv))(fd,iov,count);
}
// 无目标地址的写入应由 Linux 返回 EDESTADDRREQ，不能误把负载当成 UDP 地址头。
ssize_t write(int fd,const void *buf,size_t n){
    struct flow_info f;
    if(is_mux(fd,&f))return fail(EDESTADDRREQ);
    return ((ssize_t(*)(int,const void*,size_t))NG_NEXT(write))(fd,buf,n);
}
ssize_t writev(int fd,const struct iovec *iov,int count){
    struct flow_info f;
    if(is_mux(fd,&f))return fail(EDESTADDRREQ);
    return ((ssize_t(*)(int,const struct iovec*,int))NG_NEXT(writev))(fd,iov,count);
}
ssize_t send(int fd,const void *buf,size_t n,int flags){
    struct flow_info f;
    if(is_mux(fd,&f))return fail(EDESTADDRREQ);
    return ((ssize_t(*)(int,const void*,size_t,int))NG_NEXT(send))(fd,buf,n,flags);
}

// 只处理已匹配的空间路由。控制端异常或握手失败时不能回落到宿主网络。
static int diverted(int fd,const struct sockaddr *sa,socklen_t len,int datagram) {
    if(!sa || len<2 || (sa->sa_family!=AF_INET && sa->sa_family!=AF_INET6))return 0;
    int six=sa->sa_family==AF_INET6;
    if(len<(six?sizeof(struct sockaddr_in6):sizeof(struct sockaddr_in)))return 0;
    struct flow_info f={0};
    flow_info(fd,&f,0);
    int prior=f.type!=0;
    if(prior && f.type==SOCK_STREAM)return fail(EISCONN);
    if(prior && datagram && f.remote.sin6_family==sa->sa_family && !memcmp(&f.remote,sa,f.size))return 1;
    int type=0;
    socklen_t size=sizeof(type);
    if(getsockopt(fd,SOL_SOCKET,SO_TYPE,&type,&size)<0)return -1;
    if(prior)type=f.type;
    if(type!=SOCK_STREAM && type!=SOCK_DGRAM)return 0;
    if(datagram && type!=SOCK_DGRAM)return 0;
    const struct sockaddr_in *v4=(const void*)sa;
    const struct sockaddr_in6 *v6=(const void*)sa;
    int mux=datagram && type==SOCK_DGRAM && (!prior || f.multiplex);
    struct request req={.op=mux?38+six:20+2*six+(type==SOCK_DGRAM),.value=ntohs(v4->sin_port)};
    memcpy((char*)&req+24,six?(const void*)&v6->sin6_addr:(const void*)&v4->sin_addr,six?16:4);
    int async=type==SOCK_STREAM && (fcntl(fd,F_GETFL)&O_NONBLOCK);
    memcpy(req.name,&async,4);
    req.mark=f.mark;
    if((!prior || f.multiplex) && f.size){
        if(sa->sa_family!=f.local.sin6_family)return fail(EAFNOSUPPORT);
        memcpy(req.source,(char*)&f.local+(six?8:4),six?16:4);
    }
    if(mux && prior){
        // 只校验新对端是否命中本空间的路由。不能销毁旧队列，更不能将旧应答
        // 或由空间标记的包悄悄改投宿主网卡。
        req.op=40+six;
        if(control(&req,NULL))return errno==ENOENT?fail(ENETUNREACH):-1;
        return 1;
    }
    int link=-1;
    if(control(&req,&link)){
        if(errno!=ENOENT)return -1;
        if(!prior)return 0;
        // 上次 sendto 命中虚拟路由、本次未命中，恢复原生 UDP 数据通道。
        link=socket(sa->sa_family,SOCK_DGRAM|SOCK_CLOEXEC,0);
        if(link<0)return -1;
    }else{
        memset(&f,0,sizeof(f));
        f.type=type;f.unconnected=datagram;f.mark=req.mark;
        f.multiplex=mux;
        if(mux)atomic_store_explicit(&datagram_seen,1,memory_order_relaxed);
        if(async)memcpy(&f.token,req.name,4);
        f.size=six?sizeof(*v6):sizeof(*v4);
        memcpy(&f.remote,sa,f.size);
        f.local.sin6_family=sa->sa_family;
        f.local.sin6_port=htons(req.value);
        memcpy((char*)&f.local+(six?8:4),mux?req.source:(uint8_t*)&req+24,six?16:4);
        if(!flow_info(link,&f,1)){close(link);return fail(EIO);}
    }
    int flags=fcntl(fd,F_GETFL),clo=fcntl(fd,F_GETFD);
    if(flags<0 || clo<0 || fcntl(link,F_SETFL,flags&O_NONBLOCK)<0 ||
       syscall(SYS_dup3,link,fd,(clo&FD_CLOEXEC)?O_CLOEXEC:0)<0){
        int e=errno;close(link);return fail(e);
    }
    close(link);
    if(async && !req.op)return fail(EINPROGRESS);
    return req.op==0?1:0;
}
int connect(int fd,const struct sockaddr *sa,socklen_t len){
    int rc=diverted(fd,sa,len,0);
    if(rc)return rc<0?-1:0;
    return ((int(*)(int,const struct sockaddr*,socklen_t))NG_NEXT(connect))(fd,sa,len);
}
ssize_t sendto(int fd,const void *buf,size_t n,int flags,const struct sockaddr *sa,socklen_t len){
    int rc=netlink(fd)?1:diverted(fd,sa,len,1);
    if(rc<0)return -1;
    struct flow_info f;
    if(is_mux(fd,&f)){
        struct iovec io={(void*)buf,n};
        struct msghdr m={.msg_name=(void*)sa,.msg_namelen=len,.msg_iov=&io,.msg_iovlen=1};
        return udp_message(fd,&m,flags,1,&f);
    }
    return ((ssize_t(*)(int,const void*,size_t,int,const struct sockaddr*,socklen_t))NG_NEXT(sendto))
        (fd,buf,n,flags,rc?NULL:sa,rc?0:len);
}
int listen(int fd,int backlog){
    struct flow_info f;
    // bind(INADDR_ANY,0) 先由内核选端口，避免把主动连接误当成监听器。
    // 只有 listen 确认用途后才把同一端口注册到空间。
    if(!flow_info(fd,&f,0) || !f.type){
        struct sockaddr_in6 local={0};
        socklen_t size=sizeof(local),type_size=sizeof(int);
        int type;
        if(!getsockname(fd,(void*)&local,&size) &&
           (local.sin6_family==AF_INET || local.sin6_family==AF_INET6) &&
           !getsockopt(fd,SOL_SOCKET,SO_TYPE,&type,&type_size) && type==SOCK_STREAM){
            if(virtual_bind(fd,(void*)&local,local.sin6_family==AF_INET6,ntohs(local.sin6_port)) &&
               errno!=ENOENT && errno!=ENODEV)return -1;
        }
    }
    if(!flow_info(fd,&f,0)||f.type!=NG_LISTENER)
        return ((int(*)(int,int))NG_NEXT(listen))(fd,backlog);
    struct request r={.op=33,.value=backlog};
    memcpy(r.name,&f.unconnected,4);
    return control(&r,NULL);
}
int accept4(int fd,struct sockaddr *sa,socklen_t *len,int flags){
    struct flow_info f;
    if(!flow_info(fd,&f,0)||f.type!=NG_LISTENER)
        return ((int(*)(int,struct sockaddr*,socklen_t*,int))NG_NEXT(accept4))(fd,sa,len,flags);
    if(flags&~(SOCK_CLOEXEC|SOCK_NONBLOCK))return fail(EINVAL);
    struct request r={.op=34};
    ssize_t n=read(fd,&r.value,4);
    if(n!=4)return n<0?-1:fail(ECONNABORTED);
    memcpy(r.name,&f.unconnected,4);
    int app;
    if(control(&r,&app))return -1;
    f.unconnected=0;f.type=SOCK_STREAM;
    memcpy((char*)&f.local+(f.size==28?8:4),r.source,f.size==28?16:4);
    f.remote.sin6_family=f.local.sin6_family;
    f.remote.sin6_port=htons(r.value);
    memcpy((char*)&f.remote+(f.size==28?8:4),(char*)&r+24,f.size==28?16:4);
    if(!flow_info(app,&f,1) || (sa && address_out(sa,len,&f.remote,f.size))){close(app);return fail(EIO);}
    if(!(flags&SOCK_CLOEXEC))fcntl(app,F_SETFD,0);
    if(flags&SOCK_NONBLOCK)fcntl(app,F_SETFL,O_NONBLOCK);
    return app;
}
int accept(int fd,struct sockaddr *sa,socklen_t *len){return accept4(fd,sa,len,0);}

// SO_MARK 仅在客体策略表中解释，不修改宿主 socket 的路由标记。
int setsockopt(int fd,int level,int opt,const void *in,socklen_t len){
    if(level==SOL_SOCKET && opt==SO_MARK){
        if(!in||len<4)return fail(EINVAL);
        struct flow_info f={0};flow_info(fd,&f,0);memcpy(&f.mark,in,4);
        return flow_info(fd,&f,1)?0:fail(EBADF);
    }
    return ((int(*)(int,int,int,const void*,socklen_t))NG_NEXT(setsockopt))(fd,level,opt,in,len);
}
int getsockopt(int fd,int level,int opt,void *out,socklen_t *len){
    if(level==SOL_SOCKET && opt==SO_MARK){
        if(!out||!len||*len<4)return fail(EINVAL);
        struct flow_info info={0};
        if(!cookie(fd))return fail(EBADF);
        flow_info(fd,&info,0);memcpy(out,&info.mark,4);*len=4;return 0;
    }
    struct flow_info f;
    if(level==SOL_SOCKET && (opt==SO_DOMAIN || opt==SO_TYPE || opt==SO_PROTOCOL) &&
        flow_info(fd,&f,0) && (f.type==SOCK_DGRAM || f.type==SOCK_STREAM || f.type==NG_LISTENER || f.type==NG_UEVENT)){
        if(!len || !out)return fail(EFAULT);
        int value=f.type==NG_UEVENT?(opt==SO_DOMAIN?AF_NETLINK:opt==SO_TYPE?SOCK_RAW:NETLINK_KOBJECT_UEVENT):
            opt==SO_DOMAIN?f.local.sin6_family:
            opt==SO_TYPE?(f.type==NG_LISTENER?SOCK_STREAM:f.type):
            (f.type==SOCK_DGRAM?IPPROTO_UDP:IPPROTO_TCP);
        if(*len>sizeof(value))*len=sizeof(value);
        memcpy(out,&value,*len);
        return 0;
    }
    if(level==SOL_SOCKET && opt==SO_ERROR && flow_info(fd,&f,0) && f.token){
        if(!len || !out || *len<4)return fail(EINVAL);
        struct request r={.op=35};
        memcpy(r.name,&f.token,4);
        *(int*)out=control(&r,NULL)?errno:0;
        *len=4;return 0;
    }
    return ((int(*)(int,int,int,void*,socklen_t*))NG_NEXT(getsockopt))(fd,level,opt,out,len);
}

// libc 内部 ioctl 可能直接发往宿主，因此名字解析也必须从空间取索引。
unsigned if_nametoindex(const char *name){
    struct request req={.op=12};
    if(strlen(name)>=16){errno=ENODEV;return 0;}
    strcpy(req.name,name);
    if(!control(&req,NULL))return req.value;
    return ((unsigned(*)(const char*))NG_NEXT(if_nametoindex))(name);
}
