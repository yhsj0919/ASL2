/* Read-only rtnetlink for a guest with no managed external interfaces.
 * AF_UNIX pairs carry the messages. There is deliberately no host netlink
 * endpoint and no forwarding of multicast, configuration, XFRM or firewall
 * commands. This is a topology view, never a network security boundary. */
#ifndef NG_SCOPED_ABI
#include <linux/netlink.h>
#include <linux/rtnetlink.h>
#include <net/if.h>
#include <arpa/inet.h>
#include <asm/ptrace.h>
#define NG_NL_LIMIT 32
struct ng_nl_port {
    int peer, protocol;
    unsigned port;
    dev_t dev;
    ino_t ino;
};
static struct ng_nl_port ng_ports[NG_NL_LIMIT];
static unsigned ng_nl_end;
static int ng_nl_enabled;
#include "guest-netview.c"

static struct ng_nl_port *ng_nl_find(pid_t tid,int fd) {
    if(!ng_nl_end) return NULL;
    char path[64];
    struct stat st;
    snprintf(path,sizeof(path),"/proc/%d/fd/%d",tid,fd);
    if(ng_host_call(SYS_newfstatat,AT_FDCWD,path,&st,0,0) || !S_ISSOCK(st.st_mode)) return NULL;
    for(unsigned i=0;i<ng_nl_end;i++)
        if(ng_ports[i].dev==st.st_dev && ng_ports[i].ino==st.st_ino) return &ng_ports[i];
    return NULL;
}

static long ng_nl_socket(int listener,struct seccomp_notif *q,unsigned *flags) {
    int kind=q->data.args[1], protocol=q->data.args[2];
    if(!ng_nl_enabled || q->data.args[0]!=AF_NETLINK ||
       (protocol!=NETLINK_ROUTE && protocol!=NETLINK_XFRM && protocol!=NETLINK_NETFILTER)) {
        *flags=SECCOMP_USER_NOTIF_FLAG_CONTINUE;
        return 0;
    }
    int type=kind&~(SOCK_CLOEXEC|SOCK_NONBLOCK);
    if(type!=SOCK_RAW && type!=SOCK_DGRAM) {errno=ESOCKTNOSUPPORT;return -1;}
    if(ng_nl_end==NG_NL_LIMIT) {errno=ENFILE;return -1;}
    int pair[2];
    if(socketpair(AF_UNIX,SOCK_SEQPACKET|SOCK_CLOEXEC|(kind&SOCK_NONBLOCK),0,pair)) return -1;
    struct stat st;
    if(ng_host_call(SYS_fstat,pair[0],&st,0,0,0)) {
        int saved=errno;
        close(pair[0]);close(pair[1]);errno=saved;return -1;
    }
    struct seccomp_notif_addfd add={.id=q->id,.srcfd=pair[0],.newfd_flags=kind&SOCK_CLOEXEC,
                                   .flags=SECCOMP_ADDFD_FLAG_SEND};
    int fd=ioctl(listener,SECCOMP_IOCTL_NOTIF_ADDFD,&add), saved=errno;
    close(pair[0]);
    if(fd<0) {close(pair[1]);errno=saved;return -1;}
    ng_ports[ng_nl_end++]=(struct ng_nl_port){pair[1],protocol,0,st.st_dev,st.st_ino};
    return fd;
}

static int ng_nl_port_in_use(int protocol,unsigned port) {
    for(unsigned i=0;i<ng_nl_end;i++)
        if(ng_ports[i].protocol==protocol && ng_ports[i].port==port) return 1;
    return 0;
}

/* Record the port on the socket, not on a file number. Dup, fork, exec
 * and close therefore follow the same reference lifetime as the caller. */
struct ng_nl_call {
    int op;
    unsigned port;
    uintptr_t address, length;
    socklen_t capacity;
    dev_t dev;
    ino_t ino;
};
static int ng_nl_input(pid_t tid,struct user_pt_regs *r,struct ng_nl_call *call,int *error) {
    int op=r->regs[8];
    int slot=(op==SYS_sendto || op==SYS_recvfrom)?4:1;
    if(!ng_nl_end || !r->regs[slot]) return 0;
    struct ng_nl_port *ep=ng_nl_find(tid,r->regs[0]);
    if(!ep) return 0;
    if(op==SYS_getsockname || op==SYS_recvfrom) {
        socklen_t capacity;
        if(ng_guest_copy(tid,&capacity,r->regs[slot+1],sizeof(capacity),0)!=sizeof(capacity)) return 0;
        *call=(struct ng_nl_call){op,op==SYS_getsockname?ep->port:0,
                                   r->regs[slot],r->regs[slot+1],capacity,0,0};
        return 1;
    }
    struct sockaddr_nl addr={0};
    if(r->regs[slot+1]<sizeof(addr) ||
       ng_guest_copy(tid,&addr,r->regs[slot],sizeof(addr),0)!=sizeof(addr) ||
       addr.nl_family!=AF_NETLINK) return 0;
    if(addr.nl_groups || (op==SYS_sendto && addr.nl_pid)) *error=EOPNOTSUPP;
    else if(op==SYS_bind && ep->port) *error=EINVAL;
    else if(op==SYS_bind && addr.nl_pid && ng_nl_port_in_use(ep->protocol,addr.nl_pid)) *error=EADDRINUSE;
    if(*error) {
        r->regs[slot]=1; /* invalid address, never deliver a rejected datagram */
        return 1;
    }
    if(op==SYS_sendto) {
        r->regs[4]=r->regs[5]=0; /* connected pair, destination is this guest endpoint */
        return 1;
    }
    if(op!=SYS_bind) return 0;
    unsigned port=addr.nl_pid?addr.nl_pid:(unsigned)tid;
    while(ng_nl_port_in_use(ep->protocol,port)) ++port;
    /* Let the kernel perform an anonymous bind. No filesystem node. */
    sa_family_t local=AF_UNIX;
    if(r->sp<160) return -1;
    uintptr_t at=(r->sp-160)&~(uintptr_t)15;
    if(ng_guest_copy(tid,&local,at,sizeof(local),1)!=sizeof(local)) return -1;
    r->regs[1]=at;r->regs[2]=sizeof(local);
    *call=(struct ng_nl_call){.op=op,.port=port,.dev=ep->dev,.ino=ep->ino};
    return 1;
}

static void ng_nl_output(pid_t tid,struct ng_nl_call *call,long result) {
    int op=call->op;
    call->op=0;
    if(result<0) return;
    if(op==SYS_bind) {
        for(unsigned i=0;i<ng_nl_end;i++)
            if(ng_ports[i].dev==call->dev && ng_ports[i].ino==call->ino) ng_ports[i].port=call->port;
        return;
    }
    struct sockaddr_nl addr={.nl_family=AF_NETLINK,.nl_pid=call->port};
    socklen_t size=sizeof(addr);
    size_t n=call->capacity<size?call->capacity:size;
    if(ng_guest_copy(tid,&addr,call->address,n,1)==(ssize_t)n)
        ng_guest_copy(tid,&size,call->length,sizeof(size),1);
}

struct ng_nl_buffer { unsigned char data[4096] __attribute__((aligned(8))); size_t used; };
static struct nlmsghdr *ng_nl_message(struct ng_nl_buffer *out,const struct nlmsghdr *in,
        unsigned port,unsigned type,size_t bytes,int multi) {
    size_t length=NLMSG_SPACE(bytes);
    if(out->used+length>sizeof(out->data)) return NULL;
    struct nlmsghdr *h=(void*)(out->data+out->used);
    *h=(struct nlmsghdr){.nlmsg_len=NLMSG_LENGTH(bytes),.nlmsg_type=type,.nlmsg_seq=in->nlmsg_seq,
                         .nlmsg_flags=multi?NLM_F_MULTI:0,.nlmsg_pid=port};
    out->used+=length;
    return h;
}
static void ng_nl_attr(struct ng_nl_buffer *out,struct nlmsghdr *h,unsigned type,const void *value,size_t n) {
    if(!h || out->used+RTA_SPACE(n)>sizeof(out->data)) return;
    struct rtattr *attr=(void*)(out->data+out->used);
    attr->rta_type=type;attr->rta_len=RTA_LENGTH(n);
    memcpy(RTA_DATA(attr),value,n);
    /* Include trailing alignment in the message, never in rta_len. */
    h->nlmsg_len=NLMSG_ALIGN(h->nlmsg_len)+RTA_SPACE(n);
    out->used+=RTA_SPACE(n);
}
static void ng_nl_respond(struct ng_nl_port *ep,const struct nlmsghdr *in) {
    struct ng_nl_buffer out={0};
    int dump=(in->nlmsg_flags&NLM_F_DUMP)==NLM_F_DUMP;
    int err=EOPNOTSUPP;
    unsigned type=in->nlmsg_type;
    unsigned family=in->nlmsg_len>NLMSG_HDRLEN?*(const unsigned char*)NLMSG_DATA(in):AF_UNSPEC;
    if(ep->protocol==NETLINK_ROUTE && (in->nlmsg_flags&NLM_F_REQUEST)) {
        if(type==RTM_GETLINK && (dump || (ng_peer_view && in->nlmsg_len>=NLMSG_LENGTH(sizeof(struct ifinfomsg))))) {
            if(!dump) {
                const struct ifinfomsg *q=NLMSG_DATA(in);
                int bytes=IFLA_PAYLOAD(in);
                int match=q->ifi_index==1;
                for(struct rtattr *a=IFLA_RTA(q);RTA_OK(a,bytes);a=RTA_NEXT(a,bytes)) {
                    if(a->rta_type==IFLA_IFNAME)
                        match=RTA_PAYLOAD(a)>=2 && RTA_PAYLOAD(a)<=3 &&
                            !memcmp(RTA_DATA(a),"lo",RTA_PAYLOAD(a));
                }
                if(!match) {err=ENODEV;goto respond;}
            }
            struct nlmsghdr *h=ng_nl_message(&out,in,ep->port,RTM_NEWLINK,sizeof(struct ifinfomsg),dump);
            struct ifinfomsg *link=NLMSG_DATA(h);
            link->ifi_index=1;link->ifi_type=772; /* ARPHRD_LOOPBACK */
            link->ifi_flags=ng_domain_flags;
            unsigned mtu=65536;
            ng_nl_attr(&out,h,IFLA_IFNAME,"lo",3);
            ng_nl_attr(&out,h,IFLA_MTU,&mtu,sizeof(mtu));
            err=0;
        } else if(type==RTM_GETADDR && dump) {
            for(int v6=0;v6<2;v6++) {
                unsigned f=v6?AF_INET6:AF_INET;
                if(family!=AF_UNSPEC && family!=f) continue;
                struct nlmsghdr *h=ng_nl_message(&out,in,ep->port,RTM_NEWADDR,sizeof(struct ifaddrmsg),1);
                struct ifaddrmsg *a=NLMSG_DATA(h);
                a->ifa_family=f;a->ifa_prefixlen=v6?128:8;a->ifa_scope=RT_SCOPE_HOST;a->ifa_index=1;
                unsigned char address[16]={127,0,0,1};
                if(v6){memset(address,0,sizeof(address));address[15]=1;}
                ng_nl_attr(&out,h,IFA_ADDRESS,address,v6?16:4);
                ng_nl_attr(&out,h,IFA_LOCAL,address,v6?16:4);
                ng_nl_attr(&out,h,IFA_LABEL,"lo",3);
            }
            err=0;
        } else if((type==RTM_GETROUTE || type==RTM_GETNEIGH) && dump) {
            /* The guest owns no external routes or neighbour entries. */
            err=0;
        } else if(type==RTM_NEWLINK && ng_peer_view && !geteuid() &&
                  in->nlmsg_len==NLMSG_LENGTH(sizeof(struct ifinfomsg))) {
            const struct ifinfomsg *req=NLMSG_DATA(in);
            if(req->ifi_index==1 && req->ifi_change==IFF_UP && req->ifi_flags==IFF_UP) {
                ng_domain_flags|=IFF_UP|IFF_RUNNING;
                err=0;
            } else err=EPERM;
        } else if(type==RTM_NEWLINK || type==RTM_DELLINK || type==RTM_SETLINK ||
                  type==RTM_NEWROUTE || type==RTM_DELROUTE || type==RTM_NEWADDR || type==RTM_DELADDR)
            err=EPERM;
    }
respond:
    if(err || (!dump && (in->nlmsg_flags&NLM_F_ACK))) {
        struct nlmsghdr *h=ng_nl_message(&out,in,ep->port,NLMSG_ERROR,sizeof(struct nlmsgerr),0);
        struct nlmsgerr *e=NLMSG_DATA(h);
        e->error=-err;e->msg=*in;
    } else if(dump) ng_nl_message(&out,in,ep->port,NLMSG_DONE,sizeof(int),1);
    send(ep->peer,out.data,out.used,MSG_DONTWAIT|MSG_NOSIGNAL);
}

static void ng_nl_events(struct pollfd *p) {
    for(int i=(int)ng_nl_end-1;i>=0;--i) {
        struct ng_nl_port *ep=&ng_ports[i];
        if(p[i].revents&(POLLERR|POLLHUP|POLLNVAL)) {
            close(ep->peer);*ep=ng_ports[--ng_nl_end];continue;
        }
        if(!(p[i].revents&POLLIN)) continue;
        unsigned char buf[8192] __attribute__((aligned(8)));
        ssize_t n=recv(ep->peer,buf,sizeof(buf),MSG_DONTWAIT|MSG_TRUNC);
        if(n<0 || n>(ssize_t)sizeof(buf)) continue;
        for(struct nlmsghdr *h=(void*)buf;NLMSG_OK(h,n);h=NLMSG_NEXT(h,n))
            ng_nl_respond(ep,h);
    }
}
#endif
