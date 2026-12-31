/* Linux/arm64: a Go program invokes execve without going through libc.
 * Only attach to the child we forked, before the first guest instruction.
 * Translate executable arguments just as the dynamic launcher does. The
 * kernel still performs the exec and every namespace, SELinux and seccomp
 * check. No program text is changed. */
#include <sys/signalfd.h>
#ifndef NG_SCOPED_ABI
#include <sys/ptrace.h>
#include <ctype.h>
#include <asm/ptrace.h>
#include "static-entries.h"

/* The kernel sees ddexec. Go's os.Executable has to name the guest ELF,
 * including when a newly launched helper starts another copy of itself.
 * Only publish an exec change after PTRACE_EVENT_EXEC confirms success. */
struct ng_go_task {
    struct ng_go_task *next;
    struct ng_directory_read directory;
    pid_t tid;
    uid_t euid;
    gid_t egid;
    struct {
        unsigned ruid,suid,rgid,sgid,ngroups,groups[32];
    } ids;
    char *image, *pending;
    int path_errno;
    int early_stop;
    char *job_root;
    unsigned short loopback_port;
    unsigned short published_port;
    int outbound;
    unsigned pending_port;
    ino_t pending_socket;
    int check_close;
    struct ng_nl_call netlink;
    struct ng_guest_mount mounts;
    struct ng_name_call socket_name;
};
static struct ng_go_task *ng_go_tasks;

static struct ng_go_task *ng_go_task_of(pid_t tid) {
    for(struct ng_go_task *t=ng_go_tasks;t;t=t->next) if(t->tid==tid) return t;
    return NULL;
}
static struct ng_guest_mount *ng_go_mount(pid_t tid) {
    if(!ng_mount_enabled) return NULL;
    struct ng_go_task *t=ng_go_task_of(tid);
    return t?&t->mounts:NULL;
}
static void ng_go_forget(pid_t tid) {
    ng_pipe_release(tid);
    for(struct ng_go_task **at=&ng_go_tasks;*at;at=&(*at)->next) {
        struct ng_go_task *t=*at;
        if(t->tid!=tid) continue;
        *at=t->next;
        ng_mount_release(&t->mounts);
        free(t->image);
        free(t->pending);
        free(t->job_root);
        free(t);
        return;
    }
}
static int ng_go_record(pid_t tid,const char *image) {
    struct ng_go_task *t=calloc(1,sizeof(*t));
    if(!t) return -1;
    t->tid=tid;
    t->euid=geteuid();
    t->egid=getegid();
    if(image && !(t->image=strdup(image))) {free(t);return -1;}
    ng_go_forget(tid);
    t->next=ng_go_tasks;
    ng_go_tasks=t;
    return 0;
}

/* SO_PEERCRED is read by the tracee itself. Map only a live peer in
 * this supervised process tree, matched by kernel PID and both Android
 * credentials. An unrelated socket, including another NG invocation
 * with the same Android uid, must not acquire the tree's identity. */
static void ng_go_peer(pid_t tid,struct ng_name_call *call,long result) {
    call->op=0;
    socklen_t size=0;
    struct ucred cred;
    if(result || ng_guest_copy(tid,&size,call->len,sizeof(size),0)!=sizeof(size) ||
       size!=sizeof(cred) || ng_guest_copy(tid,&cred,call->addr,size,0)!=size ||
       cred.pid<=0 || cred.uid!=ng_host_call(SYS_geteuid,0,0,0,0,0) ||
       cred.gid!=ng_host_call(SYS_getegid,0,0,0,0,0)) return;
    struct ng_go_task *peer=ng_go_task_of(cred.pid);
    if(!peer) return;
    cred.uid=peer->euid;
    cred.gid=peer->egid;
    ng_guest_copy(tid,&cred,call->addr,sizeof(cred),1);
}

/* NG's voluntary, one-way restriction for a new guest executable.
 * Pin the root before exec. Publish it only on PTRACE_EVENT_EXEC. */
#include <dirent.h>
// Only read atomically published records below the pinned network directory.
// Refresh on lookup and connect so a running client observes replacements.
static int ng_grow_routes(void **rows,unsigned *cap,unsigned count,size_t stride){
    if(count<*cap)return 1;
    if(*cap>=1048576)return 0;
    unsigned next=*cap?*cap*2:16;
    void *p=realloc(*rows,next*stride);
    if(!p)return 0;
    *rows=p;*cap=next;return 1;
}
#define NG_ROUTE_SPACE(b,field,count) ng_grow_routes((void**)&(b)->field,&(b)->field##_cap,count,sizeof(*(b)->field))
static void ng_live_peers(struct ng_bridge *b) {
    if(!b || !b->network_count) return;
    b->nbind=b->declared;
    b->nbind6=b->nprefix6=b->n6=b->dns_port=b->nsubnets=b->npeers=0;
    b->hosts[0]=0;
    size_t len=0;
    for(unsigned group=0; group<b->network_count; group++) {
        int fd=ng_host_call(SYS_openat,b->live_dir[group],".",O_RDONLY|O_DIRECTORY|O_CLOEXEC,0,0);
        if(fd<0) continue;
        DIR *dir=fdopendir(fd);
        if(!dir) {close(fd);continue;}
        struct dirent *ent;
        // Pin the committed view before parsing. A concurrent network
        // connect may replace routes while directory enumeration is in flight.
        int snapshot=ng_host_call(SYS_openat,fd,"routes",O_RDONLY|O_NOFOLLOW|O_NONBLOCK|O_CLOEXEC,0,0);
        int single=snapshot>=0;
        while(1) {
            int f;
            if(single){
                if(snapshot<0)break;
                f=snapshot;snapshot=-1;
            }else{
                ent=readdir(dir);
                if(!ent)break;
                if(ent->d_name[0]=='.')continue;
                f=ng_host_call(SYS_openat,fd,ent->d_name,O_RDONLY|O_NOFOLLOW|O_NONBLOCK|O_CLOEXEC,0,0);
            }
            if(f<0) continue;
            char name[64],*save=NULL;
            struct stat st;
            if(fstat(f,&st)||st.st_size<1||st.st_size>8388608){close(f);continue;}
            size_t size=st.st_size,used=0;
            char *buf=malloc(size+1);
            if(!buf){close(f);continue;}
            while(used<size){
                ssize_t n=read(f,buf+used,size-used);
                if(n<0 && errno==EINTR)continue;
                if(n<=0)break;
                used+=n;
            }
            close(f);
            if(used!=size){free(buf);continue;}
            buf[used]=0;
            for(char *line=strtok_r(buf,"\n",&save);line;line=strtok_r(NULL,"\n",&save)) {
                unsigned ip,g,h,dest;
                if(sscanf(line,"B %u %u %u",&ip,&g,&h)==3 && ip>>24==127 && g && g<=65535 && h>=1024 && h<=65535){
                    unsigned i=0;
                    while(i<b->nbind && b->binds[i].guest!=g)i++;
                    if(i==b->nbind && NG_ROUTE_SPACE(b,binds,i)){
                        b->binds[i].ip=ip;b->binds[i].guest=g;b->binds[i].host=h;b->nbind++;
                    }
                    continue;
                }
                char addr6[48];
                unsigned any,local,self;
                if(sscanf(line,"L %47s %u %u %u %u %u",addr6,&g,&h,&any,&local,&self)==6 &&
                   any>=1024 && any<=65535 && local>=1024 && local<=65535 && self>=1024 && self<=65535 && g && g<=65535 && h>=1024 && h<=65535 && NG_ROUTE_SPACE(b,binds6,b->nbind6)){
                    unsigned i=b->nbind6;
                    if(inet_pton(AF_INET6,addr6,b->binds6[i].ip)==1){
                        b->binds6[i].guest=g;b->binds6[i].host=h;
                        b->binds6[i].any=any;b->binds6[i].local=local;b->binds6[i].self=self;
                        b->nbind6++;
                    }
                    continue;
                }
                if(sscanf(line,"P %47s %u",addr6,&h)==2 && h<=128 && b->nprefix6<64){
                    if(inet_pton(AF_INET6,addr6,b->prefixes6[b->nprefix6].ip)==1)
                        b->prefixes6[b->nprefix6++].bits=h;
                    continue;
                }
                if(line[0]=='6') {
                    char address[48],entry[128];
                    unsigned char raw[16];
                    if(sscanf(line,"6 %47s %u %u %63[a-zA-Z0-9_.-]",address,&g,&h,name)!=4 ||
                       inet_pton(AF_INET6,address,raw)!=1 || g>65535 || h>65535 || (g && h<1024)) continue;
                    int count=snprintf(entry,sizeof(entry),"%s %s\n",address,name);
                    if(count>0 && count<(int)sizeof(entry) && len+count<sizeof(b->hosts) && !strstr(b->hosts,entry)){
                        memcpy(b->hosts+len,entry,count+1);len+=count;
                    }
                    if(!g)continue;
                    unsigned i=0;
                    while(i<b->n6 && (memcmp(b->peers6[i].ip,raw,16)||b->peers6[i].guest!=g))i++;
                    if(i==b->n6 && NG_ROUTE_SPACE(b,peers6,i)){
                        memcpy(b->peers6[i].ip,raw,16);b->peers6[i].guest=g;b->peers6[i].host=h;b->n6++;
                    }
                    continue;
                }
                if(sscanf(line,"D %u",&h)==1 && h>=1024 && h<=65535){b->dns_port=h;continue;}
                if(sscanf(line,"S %u %u",&ip,&h)==2 && b->nsubnets<64){
                    b->subnets[b->nsubnets].base=ip;
                    b->subnets[b->nsubnets++].mask=h;
                    continue;
                }
                if(sscanf(line,"R %u %u %u %u %63[a-zA-Z0-9_.-]",&ip,&dest,&g,&h,name)!=5){
                    if(sscanf(line,"%u %u %u %63[a-zA-Z0-9_.-]",&ip,&g,&h,name)!=4)continue;
                    dest=ip;
                }
                if(dest>>24!=127 || g>65535 || h>65535 || (g && h<1024)) continue;
                char row[88];
                int bytes=snprintf(row,sizeof(row),"%u.%u.%u.%u %s\n",ip>>24,(ip>>16)&255,(ip>>8)&255,ip&255,name);
                if(bytes<=0 || bytes>=(int)sizeof(row)) continue;
                if(!strstr(b->hosts,row) && len+bytes<sizeof(b->hosts)) {
                    memcpy(b->hosts+len,row,bytes+1);
                    len+=bytes;
                }
                if(!g) continue;
                unsigned i=0;
                while(i<b->npeers && (b->peers[i].ip!=ip || b->peers[i].guest!=g)) i++;
                if(i<b->npeers || !NG_ROUTE_SPACE(b,peers,i)) continue;
                b->npeers++;
                b->peers[i].ip=ip;b->peers[i].dest=dest;
                b->peers[i].guest=g;b->peers[i].host=h;
            }
            free(buf);
        }
        if(snapshot>=0)close(snapshot);
        closedir(dir);
    }
}
// Request a backend from the gateway in the pinned per-container directory.
// Only a route committed by the gateway is authoritative.
static void ng_port_request(struct ng_bridge *b,unsigned port,int drop){
    if(!b || b->network_count!=1 || !port)return;
    if(!drop)for(unsigned i=0;i<b->nbind;i++)if(b->binds[i].guest==port)return;
    ng_live_peers(b);
    if(!b->dns_port)return;
    char path[40];
    snprintf(path,sizeof(path),drop?".drop-%u":".bind-%u",port);
    int fd=ng_host_call(SYS_openat,b->live_dir[0],path,O_CREAT|O_WRONLY|O_EXCL|O_CLOEXEC|O_NOFOLLOW,0600,0);
    if(fd>=0)close(fd);
    // A hint only: the gateway reads the request from its pinned view.
    // No addresses, credentials or port numbers travel in this datagram.
    int wake=ng_host_call(SYS_socket,AF_INET,SOCK_DGRAM|SOCK_CLOEXEC|SOCK_NONBLOCK,0,0,0);
    if(wake>=0){
        struct sockaddr_in local={.sin_family=AF_INET,.sin_port=htons(b->dns_port),.sin_addr.s_addr=htonl(INADDR_LOOPBACK)};
        if(!ng_host_call(SYS_connect,wake,&local,sizeof(local),0,0))
            ng_host_call(SYS_write,wake,"NGP",3,0,0);
        close(wake);
    }
    for(unsigned i=0;i<200;i++){
        int f=ng_host_call(SYS_openat,b->live_dir[0],path,O_PATH|O_CLOEXEC|O_NOFOLLOW,0,0);
        if(f<0)break;
        close(f);
        usleep(i<10?250:1000);
    }
    ng_live_peers(b);
}
// A socket can survive close through dup, fork, or a shared files table.
// Scan the live job only when a tracked socket is closed or a task exits.
static ino_t ng_socket_ino(pid_t tid,int fd){
    struct stat st;
    char path[80];
    snprintf(path,sizeof(path),"/proc/%d/fd/%d",tid,fd);
    if(ng_host_call(SYS_newfstatat,AT_FDCWD,path,&st,0,0)||!S_ISSOCK(st.st_mode))return 0;
    return st.st_ino;
}
static void ng_listener_sweep(struct ng_bridge *b,pid_t exiting){
    if(!b || !b->listeners)return;
    for(struct ng_listener *p=b->listeners;p;p=p->next)p->seen=0;
    for(struct ng_go_task *t=ng_go_tasks;t;t=t->next){
        if(t->mounts.bridge!=b||t->tid==exiting)continue;
        char path[64];
        snprintf(path,sizeof(path),"/proc/%d/fd",t->tid);
        int fd=ng_host_call(SYS_openat,AT_FDCWD,path,O_RDONLY|O_DIRECTORY|O_CLOEXEC,0,0);
        if(fd<0){if(errno==ENOENT)continue;return;}
        DIR *dir=fdopendir(fd);
        if(!dir){close(fd);return;}
        struct dirent *ent;
        while((ent=readdir(dir))){
            if(ent->d_name[0]=='.')continue;
            struct stat st;
            if(ng_host_call(SYS_newfstatat,fd,ent->d_name,&st,0,0)||!S_ISSOCK(st.st_mode))continue;
            for(struct ng_listener *p=b->listeners;p;p=p->next)if(p->inode==st.st_ino)p->seen=1;
        }
        closedir(dir);
    }
    struct ng_listener **at=&b->listeners;
    while(*at){
        struct ng_listener *p=*at;
        if(p->seen){at=&p->next;continue;}
        unsigned port=p->port;
        *at=p->next;free(p);
        for(p=b->listeners;p && p->port!=port;p=p->next){}
        if(!p)ng_port_request(b,port,1);
    }
}
static void ng_listener_start(struct ng_go_task *t,int fd,unsigned port){
    struct ng_bridge *b=t->mounts.bridge;
    if(!b || !b->dns_port || !port)return;
    t->pending_socket=ng_socket_ino(t->tid,fd);
    t->pending_port=port;
}
static void ng_listener_result(struct ng_go_task *t,long result){
    struct ng_bridge *b=t->mounts.bridge;
    unsigned port=t->pending_port;
    t->pending_port=0;
    if(!b)return;
    if(result==0 && t->pending_socket){
        struct ng_listener *p=calloc(1,sizeof(*p));
        if(p){p->inode=t->pending_socket;p->port=port;p->next=b->listeners;b->listeners=p;}
    }else if(result<0){
        struct ng_listener *p=b->listeners;
        while(p && p->port!=port)p=p->next;
        if(!p)ng_port_request(b,port,1);
    }
}
// Guest IPv6 destinations terminate on the network adapter's dual-stack relay.
static int ng_v6_route(pid_t tid,struct user_pt_regs *regs,struct ng_bridge *b,int arg,struct sockaddr_in6 *ip6,int outbound,int *error){
    if(b && b->network_count){
        ng_live_peers(b);
        unsigned port=ntohs(ip6->sin6_port), mapped=0;
        const unsigned char *raw=ip6->sin6_addr.s6_addr;
        if(regs->regs[8]==SYS_bind){
            for(int retry=0;!b->dns_port && retry<4;retry++){usleep(1000);ng_live_peers(b);}
            ng_port_request(b,port,0);
        }
        if(regs->regs[8]==SYS_sendto && port>=1024 && IN6_IS_ADDR_LOOPBACK(&ip6->sin6_addr)){
            char path[64];
            snprintf(path,sizeof(path),".reply-%u-%u",b->dns_port,port);
            int f=ng_host_call(SYS_openat,b->live_dir[0],path,O_PATH|O_NOFOLLOW|O_CLOEXEC,0,0);
            if(f>=0){close(f);return 0;}
        }
        if(regs->regs[8]==SYS_bind || IN6_IS_ADDR_LOOPBACK(&ip6->sin6_addr)){
            for(unsigned i=0;i<b->nbind6;i++){
                if(port!=b->binds6[i].guest)continue;
                if(IN6_IS_ADDR_UNSPECIFIED(&ip6->sin6_addr))mapped=b->binds6[i].any;
                else if(IN6_IS_ADDR_LOOPBACK(&ip6->sin6_addr))
                    mapped=regs->regs[8]==SYS_bind?b->binds6[i].local:b->binds6[i].self;
                else if(!memcmp(raw,b->binds6[i].ip,16))mapped=b->binds6[i].host;
                if(mapped)break;
            }
        }else{
            for(unsigned i=0;i<b->n6;i++){
                if(!memcmp(raw,b->peers6[i].ip,16)&&port==b->peers6[i].guest){mapped=b->peers6[i].host;break;}
            }
            if(!mapped && outbound && (raw[0]&0xe0)==0x20){
                for(unsigned i=0;i<b->nprefix6;i++){
                    unsigned bits=b->prefixes6[i].bits, n=bits/8, rem=bits%8;
                    unsigned char *base=b->prefixes6[i].ip;
                    if(!memcmp(raw,base,n) && (!rem || ((raw[n]^base[n])>>(8-rem))==0))goto denied6;
                }
                return 0;
            }
        }
        if(mapped){
            if(regs->regs[8]==SYS_bind)ng_listener_start(ng_go_task_of(tid),regs->regs[0],port);
            ip6->sin6_addr=in6addr_loopback;
            ip6->sin6_port=htons(mapped);ip6->sin6_scope_id=0;
            uintptr_t at=(regs->sp-256)&~(uintptr_t)15;
            if(regs->sp>256&&ng_guest_copy(tid,ip6,at,sizeof(*ip6),1)==sizeof(*ip6)){regs->regs[arg]=at;return 1;}
        }
    }
denied6:
    regs->regs[arg]=0;*error=EACCES;return 1;
}
static int ng_local_mount(struct ng_go_task *,pid_t,int,const __u64 *);
static void ng_order_mounts(struct ng_bridge *b){
    // A nested mount shadows its parent regardless of OCI ordering.
    for(unsigned i=1;i<b->nvol;i++){
        __typeof__(b->volumes[0]) v=b->volumes[i];
        unsigned j=i;
        while(j && strlen(b->volumes[j-1].target)<strlen(v.target)){
            b->volumes[j]=b->volumes[j-1];j--;
        }
        b->volumes[j]=v;
    }
}
static int ng_job_plan(struct ng_guest_mount *view,int fs,const char *root,char *plan) {
    const char *split=strstr(root,"/vfs/dir/");
    if(!split && !ng_native_layer(root,0))return -1;
    const char *engine=split?root:"/var/lib/asl-docker/engine";
    size_t engine_len=split?(size_t)(split-root):strlen(engine);
    struct ng_bridge *b=calloc(1,sizeof(*b));
    if(!b) return -1;
    view->bridge=b;
    b->refs=1;
    for(struct ng_snapshot *v=ng_snapshots;v;v=v->next)
        if(v->writable && !strcmp(v->source,root))b->build_step=1;
    int legacy=strncmp(plan,"NG2\n",4)!=0;
    char *save=NULL;
    for(char *line=strtok_r(plan+(legacy?0:4),"\n",&save);line;line=strtok_r(NULL,"\n",&save)) {
        unsigned ip,dest,g,h;
        char name[64],tail;
        if(!legacy && sscanf(line,"G %u%c",&g,&tail)==1){
            if(!b->build_step || b->ngroups>=32 || g==UINT_MAX)return -1;
            b->groups[b->ngroups++]=g;
        } else if(!legacy && !strncmp(line,"N ",2)) {
            if(b->network_count>=8 || strlen(line+2)!=64 || strspn(line+2,"abcdef0123456789")!=64) return -1;
            char path[PATH_MAX];
            if(snprintf(path,sizeof(path),"%.*s/ng-live/%s",(int)engine_len,engine,line+2)>=(int)sizeof(path)) return -1;
            int fd=ng_dir_beneath(fs,path);
            if(fd<0) return -1;
            b->live_dir[b->network_count++]=fd;
        } else if(!legacy && !strcmp(line,"E")) {
            b->server_mode=1;
        } else if(!legacy && !strcmp(line,"C")) {
            b->can_setfcap=1;
        } else if(!legacy && !strcmp(line,"M")) {
            if(b->build_step)return -1;
            b->mount_admin=1;
        } else if(!legacy && !strcmp(line,"W")) {
            if(b->writable_image) return -1;
            b->writable_image=1;
        } else if(!legacy && sscanf(line,"B %u %u %u%c",&ip,&g,&h,&tail)==3) {
            if(!NG_ROUTE_SPACE(b,binds,b->nbind) || ip>>24!=127 || g<1 || g>65535 || h<1024 || h>65535) return -1;
            unsigned i=b->nbind++;
            b->binds[i].ip=ip;b->binds[i].guest=g;b->binds[i].host=h;
        } else if(!legacy && sscanf(line,"P %u %u %u %u %63[a-zA-Z0-9_.-]%c",&ip,&g,&dest,&h,name,&tail)==5) {
            if(!NG_ROUTE_SPACE(b,peers,b->npeers) || ip>>24!=127 || dest>>24!=127 || g<1 || g>65535 || h<1024 || h>65535) return -1;
            unsigned i=b->npeers++;
            b->peers[i].ip=ip;b->peers[i].guest=g;b->peers[i].dest=dest;b->peers[i].host=h;
            size_t n=strlen(b->hosts);
            if(snprintf(b->hosts+n,sizeof(b->hosts)-n,"127.%u.%u.%u %s\n",(ip>>16)&255,(ip>>8)&255,ip&255,name)>=(int)(sizeof(b->hosts)-n)) return -1;
        } else {
            char *target="/data",*volume=line;
            if(!legacy) {
                if(!strchr("VOKRFAST",*line)||line[1]!=' '||line[2]!='/')return -1;
                target=line+2;volume=strchr(target,' ');
                if(!volume) return -1;
                *volume++=0;
            }
            size_t n=strlen(target);
            if(b->nvol>=16 || n<2 || n>=128 || target[n-1]=='/' || strstr(target,"//") ||
               strstr(target,"/.")) return -1;
            for(unsigned i=0;i<b->nvol;i++) {
                const char *old=b->volumes[i].target;
                size_t m=strlen(old),k=m<n?m:n;
                if(!strncmp(old,target,k) && (m==n || old[k]=='/' || target[k]=='/')){
                    if(m==n || legacy)return -1;
                    b->nested=1;
                    char parent=m<n?b->volumes[i].kind:*line;
                    if(strchr("FAS",parent) && parent)return -1;
                }
            }
            if(!legacy && strchr("FAST",*line)){
                if(*line=='T')b->has_ram=1;
                else if(!b->build_step)return -1;
                int pin=-1;
                if(*line=='F'){
                    for(struct ng_snapshot *v=ng_snapshots;v;v=v->next)
                        if(v->single && !strcmp(volume,v->target)){pin=fcntl(v->fd,F_DUPFD_CLOEXEC,3);break;}
                }else if(*line=='S'){
                    for(struct ng_snapshot *v=ng_snapshots;v;v=v->next){
                        size_t len=strlen(v->target);
                        if(!v->secret || strncmp(volume,v->target,len) || volume[len]!='/')continue;
                        for(struct ng_ram_file *f=v->files;f;f=f->next)
                            if(!strcmp(volume+len+1,f->name)){
                                b->volumes[b->nvol].uid=f->uid;
                                b->volumes[b->nvol].gid=f->gid;
                                b->volumes[b->nvol].mode=f->mode;
                                pin=fcntl(f->fd,F_DUPFD_CLOEXEC,3);break;
                            }
                    }
                }else if(*line=='A'){
                    const char *base="/var/lib/asl-docker/engine/tmp/.buildkit-ssh-sock";
                    if(strncmp(volume,base,strlen(base)))return -1;
                    const char *num=volume+strlen(base);
                    if(!isdigit(*num)||strcmp(num+strspn(num,"0123456789"),"/ssh_auth_sock"))return -1;
                    char alias[PATH_MAX];strcpy(alias,volume);
                    if(ng_unix_alias(alias,0))return -1;
                    pin=ng_store_open(fs,alias+1,O_PATH|O_NOFOLLOW|O_CLOEXEC);
                    struct stat st;
                    if(pin>=0 && (ng_host_call(SYS_fstat,pin,&st,0,0,0)||!S_ISSOCK(st.st_mode)))return ng_finish(pin,-1);
                }else if(strcmp(volume,"tmpfs") && (strncmp(volume,"tmpfs:",6) || !isdigit(volume[6])))return -1;
                if(pin<0 && *line!='T')return -1;
                if(*line=='S' && fcntl(pin,F_ADD_SEALS,F_SEAL_WRITE|F_SEAL_GROW|F_SEAL_SHRINK)<0)return ng_finish(pin,-1);
                unsigned index=b->nvol++;
                int readonly=*line!='T';
                if(*line=='T' && !strncmp(volume,"tmpfs:",6)){
                    char *end;
                    unsigned long long bytes=strtoull(volume+6,&end,10);
                    if(*end==':'){
                        char *count=end+1;
                        if(!isdigit(*count))return -1;
                        unsigned long long nodes=strtoull(count,&end,10);
                        if(nodes>INT64_MAX)return -1;
                        b->volumes[index].inodes=nodes;
                    }
                    if(!strcmp(end,":ro")){readonly=1;end+=3;}
                    if(*end || bytes>INT64_MAX)return -1;
                    b->volumes[index].quota=bytes;
                }
                b->volumes[index].kind=*line;
                b->volumes[index].readonly=readonly;
                b->volumes[index].fd=pin;
                if(*line=='T'){
                    int rootfd=ng_host_call(SYS_memfd_create,"ng-step",MFD_CLOEXEC|MFD_ALLOW_SEALING,0,0,0);
                    if(rootfd<0)return -1;
                    struct ng_ram_file *dir=calloc(1,sizeof(*dir));
                    if(!dir)return ng_finish(rootfd,-1);
                    dir->directory=1;dir->mode=01777;dir->fd=rootfd;
                    b->volumes[index].files=dir;
                }
                strcpy(b->volumes[index].target,target);
                continue;
            }
            if(!legacy && (*line=='K' ||*line=='R')){
                struct ng_snapshot *active=ng_snapshots;
                while(active && (!active->writable || strcmp(active->source,root)))active=active->next;
                const char *prefix="/var/lib/asl-docker/engine/vfs/dir/";
                if(!active)return -1;
                if(!ng_native_layer(volume,0)){
                if(strncmp(volume,prefix,strlen(prefix)))return -1;
                const char *id=volume+strlen(prefix);
                if(!*id || id[strspn(id,"abcdefghijklmnopqrstuvwxyz0123456789")])return -1;
                }
                b->volumes[b->nvol].readonly=*line=='R';
            }else if(!strncmp(volume,"/home/",6)) {
                const char *sub=strchr(volume+6,'/');
                if(!sub || !sub[1] || strstr(volume,"/.") || strstr(volume,"//")) return -1;
            } else {
                if(strncmp(volume,engine,engine_len) || strncmp(volume+engine_len,"/volumes/",9)) return -1;
                const char *id=volume+engine_len+9;
                size_t len=strspn(id,"abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789_.-");
                if(!len || len>255 || !isalnum((unsigned char)*id) || strcmp(id+len,"/_data")) return -1;
            }
            if(!legacy && *line=='O')b->volumes[b->nvol].readonly=1;
            int fd=ng_dir_beneath(fs,volume);
            if(fd<0) return -1;
            strcpy(b->volumes[b->nvol].target,target);
            b->volumes[b->nvol++].fd=fd;
        }
    }
    ng_order_mounts(b);
    b->declared=b->nbind;
    if(b->nbind)b->server_mode=1;
    return 0;
}
static int ng_job_prepare(pid_t tid,const __u64 *args) {
    struct ng_go_task *t=ng_go_task_of(tid);
    if(!t || !ng_mount_enabled || !ng_peer_view || t->mounts.anchor || t->euid ||
       args[2]>=UINT_MAX || args[3]>=UINT_MAX ||
       (args[4]>>35) || ((unsigned)args[4] &&
        ((unsigned short)args[4]<1024 || (unsigned short)(args[4]>>16)<1024))) {
        errno=EPERM;return -1;
    }
    char root[PATH_MAX];
    if(ng_string(tid,args[1],root,sizeof(root))) return -1;
    if(root[0]!='/' || !root[1] || root[strlen(root)-1]=='/') {errno=EINVAL;return -1;}
    const char *layer=strstr(root,"/vfs/dir/");
    if(!ng_native_layer(root,0) && (!layer || !layer[9] || layer[9]=='.' || strchr(layer+9,'/'))) {errno=EINVAL;return -1;}
    int fs=ng_store_open(AT_FDCWD,g_ddnatv_root,O_RDONLY|O_DIRECTORY|O_NOFOLLOW|O_CLOEXEC);
    if(fs<0) return -1;
    int anchor=ng_dir_beneath(fs,root);
    if(anchor>=0 && args[5]) {
        char plan[16384];
        if(ng_string(tid,args[5],plan,sizeof(plan)) || ng_job_plan(&t->mounts,fs,root,plan)) {
            ng_mount_release(&t->mounts);close(anchor);close(fs);errno=EACCES;return -1;
        }
    }
    ng_finish(fs,anchor);
    if(anchor<0) return -1;
    t->job_root=strdup(root);
    if(!t->job_root) {ng_mount_release(&t->mounts);return ng_finish(anchor,-1);}
    t->euid=args[2]; t->egid=args[3];
    if(t->mounts.bridge && t->mounts.bridge->build_step){
        t->ids.ngroups=t->mounts.bridge->ngroups;
        memcpy(t->ids.groups,t->mounts.bridge->groups,sizeof(t->ids.groups));
    }
    t->ids.ruid=t->ids.suid=t->euid;
    t->ids.rgid=t->ids.sgid=t->egid;
    t->loopback_port=args[4];
    t->published_port=args[4]>>16;
    t->outbound=(args[4]>>32)&1;
    t->mounts.anchor=anchor+1;
    return 0;
}
static const char *ng_go_exe_of(pid_t tid,const char *path) {
    if(!ng_go_tasks || strncmp(path,"/proc/",6)) return NULL;
    char self[48];
    snprintf(self,sizeof(self),"/proc/%d/exe",tid);
    if(strcmp(path,"/proc/self/exe") && strcmp(path,"/proc/thread-self/exe") &&
       strcmp(path,self)) return NULL;
    struct ng_go_task *t=ng_go_task_of(tid);
    return t?t->image:NULL;
}

#endif
/* The listener survives exec, unlike the process that originally called it.
 * Do not hold a second copy of the caller's CLOEXEC handshake socket or pipe.
 * In particular, an exec parent must observe EOF before it starts its timer. */
static void ng_drop_launch_channel(int fd, int channel) {
    if (fd == channel) return;
    int flags=ng_host_call(SYS_fcntl,fd,F_GETFD,0,0,0);
    struct stat st;
    if(flags>=0 && (flags&FD_CLOEXEC) && !ng_host_call(SYS_fstat,fd,&st,0,0,0)
            && (S_ISFIFO(st.st_mode) || S_ISSOCK(st.st_mode))) ng_host_call(SYS_close,fd,0,0,0,0);
}
static void ng_close_launch_channels(int channel) {
    int base=ng_store_open(AT_FDCWD,"/proc/self/fd",O_CLOEXEC|O_RDONLY|O_DIRECTORY);
    if(base<0) {
        // 受监督的进程可能没有枚举 proc 的权限。只查询本进程的
        // 描述符标志，保持标准流、监听通道和非 CLOEXEC 文件不变。
        struct rlimit limit;
        if(!getrlimit(RLIMIT_NOFILE,&limit))
            for(int i=3;i<INT_MAX && (rlim_t)i<limit.rlim_cur;++i) ng_drop_launch_channel(i,channel);
        return;
    }
    // 这里清理的是代理自身的继承表。客体 readdir 可能隐藏代理 FD，
    // 也可能在 fork 后等待其他线程持有的锁，使用内部只读目录游标。
    struct ng_raw_cursor cursor={0};
    struct dirent record;
    while(ng_raw_entry(base,&cursor,&record)>0) {
        char *end=NULL;
        long number=strtol(record.d_name,&end,10);
        if(*end || number<3 || number>INT_MAX || number==channel || number==base) continue;
        ng_drop_launch_channel((int)number,channel);
    }
    close(base);
}

#ifndef NG_SCOPED_ABI
static int ng_go_attach(pid_t child) {
    const long opts=PTRACE_O_EXITKILL|PTRACE_O_TRACESYSGOOD|PTRACE_O_TRACEFORK|PTRACE_O_TRACEVFORK|
                    PTRACE_O_TRACECLONE|PTRACE_O_TRACEEXEC|PTRACE_O_TRACESECCOMP;
    return ptrace(PTRACE_SEIZE,child,NULL,(void*)opts);
}

/* Keep the original fd, flags and open-file description. In particular, an
 * O_PATH FIFO must not be turned into an O_RDONLY FIFO in the supervisor. */
static int ng_go_path(pid_t tid, struct user_pt_regs *regs, int *path_errno) {
    char path[PATH_MAX], resolved[PATH_MAX];
    int cd=regs->regs[8]==SYS_chdir, index=cd?0:1;
    // inotify 的第一个参数是监听实例，不能当作 openat 的目录描述符。
    int watch=regs->regs[8]==SYS_inotify_add_watch;
    if ((!cd && !watch && !(regs->regs[2]&O_PATH)) || ng_string(tid,regs->regs[index],path,sizeof(path))) return 0;
    if (!path[0]) return 0;
    struct ng_guest_mount *view=ng_go_mount(tid);
    if(view && view->rooted) {
        /* Use the actual private cwd. Never translate a rooted O_PATH
         * lookup via the top-level workspace or outside bind mounts. */
        int root=view->anchor-1;
        int volume=ng_volume_at(view->bridge,tid,cd?AT_FDCWD:(int)regs->regs[0],path);
        if(volume>=0) root=volume;
        int fd;
        if(!cd) {
            int dir=ng_mount_parent(root,tid,(int)regs->regs[0],path,!!(regs->regs[2]&O_NOFOLLOW));
            if(dir<0) {*path_errno=errno;regs->regs[index]=0;return 1;}
            fd=ng_host_call(SYS_openat,dir,path,O_PATH|O_CLOEXEC|O_NOFOLLOW|(regs->regs[2]&O_DIRECTORY),0,0);
            ng_finish(dir,fd);
            regs->regs[2]|=O_NOFOLLOW;
        } else if(path[0]=='/') fd=ng_dir_beneath(root,path);
        else {
            int dir=ng_mount_child(root,tid,AT_FDCWD,path);
            if(dir<0) {*path_errno=errno;regs->regs[index]=0;return 1;}
            fd=ng_dir_beneath(dir,path);
            ng_finish(dir,fd);
        }
        if(fd<0 || ng_mount_location(fd,resolved)) {
            *path_errno=errno;regs->regs[index]=0;
            if(fd>=0) close(fd);
            return 1;
        }
        close(fd);
        size_t n=strlen(resolved)+1;
        if(regs->sp<n+128) return -1;
        uintptr_t at=(regs->sp-n-128)&~(uintptr_t)15;
        if(ng_guest_copy(tid,resolved,at,n,1)!=(ssize_t)n) return -1;
        regs->regs[index]=at;
        return 1;
    }
    int base=(cd||watch)?AT_FDCWD:(int)regs->regs[0];
    if(ng_snapshot_path(tid,base,path,0)<0){*path_errno=errno;regs->regs[index]=0;return 1;}
    int dir=ng_child_base(tid,base,path);
    int denied=dir==-1 || ng_search(dir,path,0) || (cd && ng_native_access(dir,path,X_OK)) ||
        (watch && ng_native_access(dir,path,R_OK));
    int saved=errno;
    if(dir>=0) close(dir);
    if (denied) {
        /* Never retry a denied guest path as a host path. Return the real
         * lookup errno instead of reporting an artificial EFAULT. */
        *path_errno=saved?saved:EACCES;
        regs->regs[index]=0;
        return 1;
    }
    if (path[0]!='/') return 0;
    const char *host=rewrite_path(path,resolved,sizeof(resolved));
    if (!host || !strcmp(path,host)) return 0; /* /proc, /dev and other host mappings */
    size_t size=strlen(host)+1;
    if(regs->sp<size+128) return -1;
    uintptr_t at=(regs->sp-size-128)&~(uintptr_t)15;
    if(ng_guest_copy(tid,(void*)host,at,size,1)!=(ssize_t)size) return -1;
    regs->regs[index]=at;
    return 1;
}

/* Direct exec supports guest ELF files. Leave scripts, non-guest files,
 * malformed argv and non-ARM64 targets to the normal kernel error path. */
static int ng_translate_go_exec(pid_t pid,struct user_pt_regs *regs) {
    char program[PATH_MAX];
    struct ng_go_task *task=ng_go_task_of(pid);
    if(!task) return -1;
    if(task->mounts.rooted) {
        char script[PATH_MAX]="",line[257]={0};
        const char *opt=NULL;
        int root=task->mounts.anchor-1;
        if(!task->job_root || !g_exec_loader[0] || ng_string(pid,regs->regs[0],program,sizeof(program)) ||
           program[0]!='/' || ng_image_resolve(root,program,1,NULL)) goto reject_exec;
        char path[PATH_MAX],loader[PATH_MAX]="/lib/ld-linux-aarch64.so.1";
    check_program:
        strcpy(path,program);
        int parent=ng_mount_parent(root,pid,AT_FDCWD,path,1);
        if(parent<0) goto reject_exec;
        char guest[32];
        int fd=ng_reference(parent,path,guest)?ng_guest_open(guest,O_RDONLY|O_CLOEXEC,0):
            ng_store_open(parent,path,O_RDONLY|O_NOFOLLOW|O_CLOEXEC|O_NONBLOCK);
        ng_finish(parent,fd);
        if(fd<0) goto reject_exec;
        struct stat st;
        struct ddnatv_phdr segments[64];
        uint16_t arch=0;
        int valid=!fstat(fd,&st) && S_ISREG(st.st_mode) && !(st.st_mode&(S_ISUID|S_ISGID)) && (st.st_mode&1);
        if(valid && !script[0] && pread(fd,line,256,0)>2 && !strncmp(line,"#!",2)) {
            close(fd);
            char *end=strchr(line,'\n');
            if(!end) goto reject_exec;
            *end=0;
            char *interp=line+2+strspn(line+2," \t");
            char *split=interp+strcspn(interp," \t");
            if(*split) {
                *split++=0;split+=strspn(split," \t");
                if(*split) opt=split;
            }
            if(*interp!='/' || ng_string(pid,regs->regs[0],script,sizeof(script))) goto reject_exec;
            strcpy(program,interp);
            if(ng_image_resolve(root,program,1,NULL)) goto reject_exec;
            goto check_program;
        }
        int count=valid?read_elf_phdrs(fd,&arch,segments,64):0;
        close(fd);
        if(count<=0 || arch!=EM_AARCH64 || ng_image_resolve(root,loader,1,NULL)) goto reject_exec;
        uintptr_t original[512],out[524];
        ssize_t bytes=ng_guest_copy(pid,original,regs->regs[1],sizeof(original),0);
        if(bytes<8) goto reject_exec;
        size_t n=0;
        while(n<(size_t)bytes/8 && original[n]) n++;
        if(!n || n==(size_t)bytes/8) goto reject_exec;
        const char *words[]={g_exec_loader,loader,loader,"--preload","/run/ng-accept.so","--argv0",NULL,program,opt,script};
        uintptr_t at=regs->sp-128;
        int prefix=0;
        for(int i=0;i<10;i++) {
            if((i==3 || i==4) && !task->published_port &&
               (!task->mounts.bridge || !task->mounts.bridge->server_mode)) continue;
            if(i==6) {if(!*script){out[prefix++]=original[0];continue;} words[i]=program;}
            if(!words[i] || !*words[i]) continue;
            size_t len=strlen(words[i])+1;
            at-=len;
            if(ng_guest_copy(pid,(void*)words[i],at,len,1)!=(ssize_t)len) goto reject_exec;
            out[prefix++]=at;
        }
        memcpy(out+prefix,original+1,n*8);
        size_t size=(n+prefix)*8;
        at=(at-size)&~(uintptr_t)15;
        if(ng_guest_copy(pid,out,at,size,1)!=(ssize_t)size) goto reject_exec;
        free(task->pending);
        task->pending=strdup(program);
        if(!task->pending) return -1;
        regs->regs[0]=out[0];regs->regs[1]=at;
        return 1;
    reject_exec:
        regs->regs[0]=0;task->path_errno=EACCES;return 1;
    }
    free(task->pending);
    task->pending=NULL;
    if(!g_exec_loader[0] || ng_string(pid,regs->regs[0],program,sizeof(program))) return 0;
    const char *self=ng_go_exe_of(pid,program);
    if(self) ddnatv_copy_cstr(program,sizeof(program),self);
    if(task->job_root) {
        size_t n=strlen(task->job_root);
        if(strncmp(program,task->job_root,n) || program[n]!='/' || strstr(program,"/../")) {
            regs->regs[0]=0;task->path_errno=EACCES;return 1;
        }
    }
    if(!program[0]) return 0;
    if(program[0]!='/') {
        char proc[64],cwd[PATH_MAX],rel[PATH_MAX];
        snprintf(proc,sizeof(proc),"/proc/%d/cwd",pid);
        ssize_t len=readlink(proc,cwd,sizeof(cwd)-1);
        if(len<=0 || len>=sizeof(cwd)-1 || cwd[0]!='/') return 0;
        cwd[len]=0;
        strcpy(rel,program);
        if(snprintf(program,sizeof(program),"%s%s%s",cwd,len==1?"":"/",rel)>=(int)sizeof(program))return 0;
    }
    if(!strcmp(program,g_exec_loader) || !strncmp(program,"/proc/",6)) return 0;
    // MUSL-02: 包安装器通过相对路径启动带参数的 shebang 脚本；
    // 在客体内解析解释器，保留原脚本名及参数，不交给 Android shell。
    char script_name[PATH_MAX]={0}, shebang[257]={0};
    const char *option=NULL;
check_guest_program:
    ;
    struct stat st;
    if(ng_search(AT_FDCWD,program,0) || stat(program,&st) || !S_ISREG(st.st_mode)
       || (st.st_mode&(S_ISUID|S_ISGID)) || !(st.st_mode&0111)
       || faccessat(AT_FDCWD,program,X_OK,AT_EACCESS)) return 0;
    int file=open(program,O_RDONLY|O_CLOEXEC);
    if(file<0) return 0;
    if(!script_name[0] && pread(file,shebang,256,0)>2 && !strncmp(shebang,"#!",2)) {
        close(file);
        char *end=strchr(shebang,'\n');
        if(!end)return 0;
        *end=0;
        char *name=shebang+2+strspn(shebang+2," \t");
        if(*name!='/')return 0;
        char *split=name+strcspn(name," \t");
        if(*split) {
            *split++=0;
            split+=strspn(split," \t");
            if(*split) option=split;
        }
        strcpy(script_name,program);
        strcpy(program,name);
        goto check_guest_program;
    }
    struct ddnatv_phdr segments[64];
    uint16_t arch=0;
    int count=read_elf_phdrs(file,&arch,segments,64);
    int musl=ng_musl_interpreter(file,segments,count);
    close(file);
    if(count<=0 || arch!=EM_AARCH64) return 0;
    int dynamic=0;
    for(int i=0;i<count;i++) if(segments[i].type==PT_INTERP) dynamic=1;
    char interpreter[PATH_MAX], ld_guest[PATH_MAX];
    if(musl) strcpy(ld_guest,NG_MUSL_INTERP);
    else if(dynamic && (!find_dynamic_linker_for_machine(g_ddnatv_root,arch,interpreter,sizeof(interpreter))
       || !guest_path_of_host_dir(interpreter,ld_guest,sizeof(ld_guest)))) return 0;

    /* Reuse the guest's strings, including argv[0]. Only a small aligned
     * argument vector and the launcher names need space below the AAPCS64 SP. */
    uintptr_t argv[512];
    if(!regs->regs[1]) return 0;
    ssize_t bytes=ng_guest_copy(pid,argv,regs->regs[1],sizeof(argv),0);
    if(bytes<8) return 0;
    size_t n=0;
    while(n<(size_t)bytes/sizeof(*argv) && argv[n]) n++;
    if(!n || n==(size_t)bytes/sizeof(*argv)) return 0;
    // MUSL-09: BusyBox、脚本解释器再次 exec 时不继承上次加载器的 --preload。
    // 只在普通 musl 会话重传网络模块，直接运行时必须保留原 argv[0]（含 applet 名）。
    int tun=musl && ng_musl_tun_session && !task->job_root;
    if(script_name[0] || tun) {
        if(!musl || regs->sp<16384) return 0;
        const char *words[]={g_exec_loader,ld_guest,ld_guest,tun?"--preload":NULL,
            tun?NG_MUSL_TUN:NULL,"--argv0",script_name[0]?program:NULL,program,
            option,script_name[0]?script_name:NULL};
        uintptr_t out[522],at=regs->sp-128;
        int used=0;
        for(size_t i=0;i<sizeof(words)/sizeof(*words);i++){
            if(i==6 && !script_name[0]){out[used++]=argv[0];continue;}
            if(!words[i])continue;
            size_t len=strlen(words[i])+1;
            at-=len;
            if(ng_guest_copy(pid,(void*)words[i],at,len,1)!=(ssize_t)len)return 0;
            out[used++]=at;
        }
        memcpy(out+used,argv+1,n*sizeof(*argv));
        size_t len=(used+n)*sizeof(*argv);
        at=(at-len)&~(uintptr_t)15;
        if(ng_guest_copy(pid,out,at,len,1)!=(ssize_t)len)return 0;
        task->pending=strdup(program);
        if(!task->pending)return -1;
        regs->regs[0]=out[0]; regs->regs[1]=at;
        return 1;
    }
    const size_t prefix=dynamic?5:2;
    size_t size=(n+prefix+1)*sizeof(uintptr_t);
    size_t launcher_len=strlen(g_exec_loader)+1;
    size_t ld_len=dynamic?strlen(ld_guest)+1:0;
    size_t name_len=strlen(program)+1;
    size_t total=size+launcher_len+ld_len+sizeof("--argv0")+name_len;
    if(total>8192 || regs->sp<total+128) return 0;
    uintptr_t bottom=(regs->sp-total-128)&~(uintptr_t)15;
    uintptr_t vectors[520];
    vectors[0]=bottom+size;
    uintptr_t guest_name=bottom+total-name_len;
    if(dynamic) {
        vectors[1]=vectors[2]=vectors[0]+launcher_len;
        vectors[3]=vectors[1]+ld_len;
        vectors[4]=argv[0];
        vectors[5]=guest_name;
        memcpy(&vectors[6],&argv[1],n*sizeof(*argv));
    } else {
        vectors[1]=guest_name;
        memcpy(&vectors[2],argv,(n+1)*sizeof(*argv));
    }
    if(ng_guest_copy(pid,program,guest_name,name_len,1)!=(ssize_t)name_len ||
       ng_guest_copy(pid,vectors,bottom,size,1)!=(ssize_t)size ||
       ng_guest_copy(pid,g_exec_loader,vectors[0],launcher_len,1)!=(ssize_t)launcher_len ||
       (dynamic && (ng_guest_copy(pid,ld_guest,vectors[1],ld_len,1)!=(ssize_t)ld_len ||
       ng_guest_copy(pid,"--argv0",vectors[3],sizeof("--argv0"),1)!=sizeof("--argv0")))) return 0;
    task->pending=strdup(program);
    if(!task->pending) return -1;
    regs->regs[0]=vectors[0];
    regs->regs[1]=bottom;
    return 1;
}

static int ng_go_events(pid_t root,int *status,int *done,int draining) {
    for(;;) {
        int event;
        pid_t tid=waitpid(-1,&event,__WALL|__WNOTHREAD|(draining?0:WNOHANG));
        if(tid==0) return 0;
        if(tid<0) {
            if(errno==EINTR) continue;
            return errno==ECHILD && *done ? 0 : -1;
        }
        if(!WIFSTOPPED(event)) {
            if(tid==root) {*status=event;*done=1;}
            struct ng_go_task *ended=ng_go_task_of(tid);
            struct ng_bridge *job=ended?ended->mounts.bridge:NULL;
            if(job && job->leader!=tid)ng_listener_sweep(job,tid);
            if(job && job->leader==tid) {
                job->leader=0;
                for(struct ng_go_task *t=ng_go_tasks;t;t=t->next)
                    if(t!=ended && t->mounts.bridge==job) kill(t->tid,SIGKILL);
            }
            ng_go_forget(tid);
            continue;
        }
        unsigned reason=(unsigned)event>>16;
        int signal=reason?0:WSTOPSIG(event);
        /* waitpid(-1) can report a newborn's initial stop before the
         * corresponding parent clone event. Do not run that child (or
         * lose its first syscall) before its parent view is installed. */
        if(reason==PTRACE_EVENT_STOP && !ng_go_task_of(tid)) {
            if(ng_go_record(tid,NULL)) return -1;
            ng_go_tasks->early_stop=1;
            continue;
        }
        if(reason==PTRACE_EVENT_FORK || reason==PTRACE_EVENT_CLONE || reason==PTRACE_EVENT_VFORK ||
           reason==PTRACE_EVENT_EXEC) {
            unsigned long other=0;
            if(ptrace(PTRACE_GETEVENTMSG,tid,NULL,&other)<0) {
                if(errno==ESRCH) continue;
                return -1;
            }
            if(reason==PTRACE_EVENT_EXEC) {
                struct ng_go_task *t=ng_go_task_of(other?other:tid);
                if(!t) return -1;
                if(t->tid!=tid) {ng_go_forget(tid);t->tid=tid;}
                ng_listener_sweep(t->mounts.bridge,0);
                if(t->pending) {free(t->image);t->image=t->pending;t->pending=NULL;}
                if(t->job_root) {
                    if(!t->mounts.rooted && t->mounts.bridge) t->mounts.bridge->leader=tid;
                    t->mounts.rooted=1;
                }
            } else {
                struct ng_go_task *t=ng_go_task_of(tid);
                struct ng_go_task *born=ng_go_task_of((pid_t)other);
                int stopped=born && born->early_stop;
                if(!t || ng_go_record((pid_t)other,t->image)) return -1;
                if(ng_mount_inherit(&ng_go_tasks->mounts,&t->mounts)) return -1;
                ng_go_tasks->euid=t->euid;
                ng_go_tasks->egid=t->egid;
                if(t->job_root) {
                    ng_go_tasks->job_root=strdup(t->job_root);
                    if(!ng_go_tasks->job_root) return -1;
                    ng_go_tasks->loopback_port=t->loopback_port;
                    ng_go_tasks->published_port=t->published_port;
                    ng_go_tasks->outbound=t->outbound;
                    ng_go_tasks->ids=t->ids;
                }
                if(stopped && ptrace(PTRACE_CONT,(pid_t)other,NULL,NULL)<0 && errno!=ESRCH) return -1;
            }
        }
        struct ng_go_task *current=ng_go_task_of(tid);
        /* On Android the app sandbox traps mount and umount2 before either
         * reaches the VFS. A Linux caller without CAP_SYS_ADMIN expects a
         * failed syscall. Keep the denial, never retry it in the supervisor.
         * All unrelated SIGSYS (including user signals) are delivered. */
        if(current && signal==SIGSYS) {
            siginfo_t info={0};
            // Plain static guests inherit a fixed guest identity. A request
            // to drop to the existing real ID is valid only if the effective
            // ID already matches too. Never change the Android credentials.
            if(!current->job_root && !ptrace(PTRACE_GETSIGINFO,tid,NULL,&info) &&
               info.si_code==1 && (info.si_syscall==SYS_setgid || info.si_syscall==SYS_setuid)) {
                struct user_pt_regs regs;
                struct iovec view={&regs,sizeof(regs)};
                if(!ptrace(PTRACE_GETREGSET,tid,(void*)NT_PRSTATUS,&view) &&
                   view.iov_len==sizeof(regs) && regs.regs[8]==(unsigned)info.si_syscall) {
                    int uid=info.si_syscall==SYS_setuid;
                    unsigned real=uid?getuid():getgid(), effective=uid?geteuid():getegid();
                    unsigned requested=regs.regs[0];
                    regs.regs[0]=(real==effective && requested==real && requested!=UINT_MAX)
                        ? 0 : -(long)EPERM;
                    if(!ptrace(PTRACE_SETREGSET,tid,(void*)NT_PRSTATUS,&view)) signal=0;
                }
            }
            /* Credential changes are scoped to the guest task. */
            if(current->job_root && current->mounts.rooted &&
               !ptrace(PTRACE_GETSIGINFO,tid,NULL,&info) && info.si_code==1 &&
               (info.si_syscall==SYS_setuid || info.si_syscall==SYS_setgid ||
                info.si_syscall==SYS_setresuid || info.si_syscall==SYS_setresgid ||
                info.si_syscall==SYS_setreuid || info.si_syscall==SYS_setregid ||
                info.si_syscall==SYS_setfsuid || info.si_syscall==SYS_setfsgid ||
                info.si_syscall==SYS_setgroups)) {
                struct user_pt_regs regs;
                struct iovec iov={&regs,sizeof(regs)};
                if(!ptrace(PTRACE_GETREGSET,tid,(void*)NT_PRSTATUS,&iov) &&
                   iov.iov_len==sizeof(regs) && regs.regs[8]==(unsigned)info.si_syscall) {
                    int nr=info.si_syscall;
                    int user=nr==SYS_setuid || nr==SYS_setreuid || nr==SYS_setresuid;
                    unsigned *r=user?&current->ids.ruid:&current->ids.rgid;
                    unsigned *e=user?&current->euid:&current->egid;
                    unsigned *s=user?&current->ids.suid:&current->ids.sgid;
                    unsigned a=regs.regs[0],b=regs.regs[1],c=regs.regs[2];
                    int privileged=current->euid==0,rc=0;
                    /* Linux returns the previous filesystem ID even when
                     * a requested change isn't permitted. This job pins
                     * the filesystem identity to its effective IDs. */
                    if(nr==SYS_setfsuid) regs.regs[0]=current->euid;
                    else if(nr==SYS_setfsgid) regs.regs[0]=current->egid;
                    else {
                        if(nr==SYS_setgroups) {
                            unsigned groups[32];
                            if(!privileged) rc=-EPERM;
                            else if(a>32) rc=-EINVAL;
                            else if(a && ng_guest_copy(tid,groups,regs.regs[1],4*a,0)!=4*a) rc=-EFAULT;
                            else {memcpy(current->ids.groups,groups,4*a);current->ids.ngroups=a;}
                        } else if(nr==SYS_setuid || nr==SYS_setgid) {
                            if(a==UINT_MAX) rc=-EINVAL;
                            else if(privileged) *r=*e=*s=a;
                            else if(a==*r || a==*s) *e=a;
                            else rc=-EPERM;
                        } else {
                            int two=nr==SYS_setreuid || nr==SYS_setregid;
                            if(two) c=UINT_MAX;
                            if(!privileged && ((a!=UINT_MAX && a!=*r && a!=*e && (two || a!=*s)) ||
                               (b!=UINT_MAX && b!=*r && b!=*e && b!=*s) ||
                               (c!=UINT_MAX && c!=*r && c!=*e && c!=*s))) rc=-EPERM;
                            else {
                                if(two && (a!=UINT_MAX || (b!=UINT_MAX && b!=*r))) *s=b==UINT_MAX?*e:b;
                                if(a!=UINT_MAX) *r=a;
                                if(b!=UINT_MAX) *e=b;
                                if(c!=UINT_MAX) *s=c;
                            }
                        }
                        regs.regs[0]=rc;
                    }
                    if(!ptrace(PTRACE_SETREGSET,tid,(void*)NT_PRSTATUS,&iov)) signal=0;
                }
            }
            /* glibc probes robust lists and libuv probes io_uring and libnuma probes memory policy at startup. Preserve
             * Android's refusal and report the unsupported ABI to libc. */
            if(!ptrace(PTRACE_GETSIGINFO,tid,NULL,&info) &&
               info.si_code==1 && (info.si_syscall==SYS_set_robust_list || info.si_syscall==SYS_rseq ||
                 (current->job_root && current->mounts.rooted && (info.si_syscall==425 /* io_uring_setup */ || info.si_syscall==SYS_get_mempolicy)))) {
                struct user_pt_regs regs;
                struct iovec iov={&regs,sizeof(regs)};
                if(!ptrace(PTRACE_GETREGSET,tid,(void*)NT_PRSTATUS,&iov) &&
                   iov.iov_len==sizeof(regs) && regs.regs[8]==(unsigned)info.si_syscall) {
                    regs.regs[0]=-(long)ENOSYS;
                    if(!ptrace(PTRACE_SETREGSET,tid,(void*)NT_PRSTATUS,&iov)) signal=0;
                }
            }
            if(!ptrace(PTRACE_GETSIGINFO,tid,NULL,&info) && info.si_code==1 /* SYS_SECCOMP */
               && (info.si_syscall==SYS_umount2 || info.si_syscall==SYS_mount ||
                   (info.si_syscall==SYS_setns && ng_nl_enabled && ng_peer_view) ||
                   (info.si_syscall==SYS_chroot && ng_mount_enabled))) {
                struct user_pt_regs regs;
                struct iovec view={&regs,sizeof(regs)};
                if(!ptrace(PTRACE_GETREGSET,tid,(void*)NT_PRSTATUS,&view) &&
                   view.iov_len==sizeof(regs) && regs.regs[8]==(unsigned)info.si_syscall) {
                    int result=info.si_syscall==SYS_setns?ng_domain_select(tid,regs.regs[0],regs.regs[1]):
                        current && current->job_root && current->mounts.rooted &&
                        (info.si_syscall==SYS_mount || info.si_syscall==SYS_umount2)?
                        ng_local_mount(current,tid,info.si_syscall,regs.regs):
                        ng_mount_op(&current->mounts,tid,info.si_syscall,
                                           regs.regs[0],regs.regs[1],regs.regs[3]);
                    regs.regs[0]=result<0?-(long)errno:result;
                    if(!ptrace(PTRACE_SETREGSET,tid,(void*)NT_PRSTATUS,&view)) signal=0;
                }
            }
        }
        if(current && current->job_root && signal==SIGSYS){
            siginfo_t cause={0};
            if(!ptrace(PTRACE_GETSIGINFO,tid,NULL,&cause) && cause.si_code==1)
                dprintf(2,"NG job SIGSYS syscall=%d\n",cause.si_syscall);
        }
        int returning=signal==(SIGTRAP|0x80);
        if(reason==PTRACE_EVENT_SECCOMP || returning) {
            if(!current) return -1;
            struct user_pt_regs regs;
            struct iovec view={&regs,sizeof(regs)};
            if(ptrace(PTRACE_GETREGSET,tid,(void*)NT_PRSTATUS,&view)<0) {
                if(errno==ESRCH) continue;
                return -1;
            }
            if(view.iov_len!=sizeof(regs)) return -1;
            int changed=0;
            if(returning) {
                signal=0;
                if (current->directory.buffer) {
                    ng_directory_return(tid, &current->directory, (long)regs.regs[0]);
                    current->directory.buffer = 0;
                }
                if(current->pending_port)ng_listener_result(current,(long)regs.regs[0]);
                if(current->check_close){current->check_close=0;ng_listener_sweep(current->mounts.bridge,0);}
                if(current->mounts.changing) ng_mount_started(&current->mounts,(long)regs.regs[0]);
                if(current->path_errno) {
                    regs.regs[0]=-(long)current->path_errno;
                    current->path_errno=0;
                    changed=1;
                }
                if(current->socket_name.op==SYS_getsockopt)
                    ng_go_peer(tid,&current->socket_name,regs.regs[0]);
                else if(current->socket_name.op) ng_socket_return(tid,&current->socket_name,regs.regs[0]);
                if(current->netlink.op) ng_nl_output(tid,&current->netlink,regs.regs[0]);
            } else switch(regs.regs[8]) {
            case SYS_getdents64:
                current->directory = (struct ng_directory_read){
                    .fd = (int)regs.regs[0], .buffer = regs.regs[1], .size = (unsigned)regs.regs[2]};
                break;
            case SYS_close: case SYS_dup3:{
                struct ng_bridge *b=current->mounts.bridge;
                if(b && b->listeners){
                    ino_t ino=ng_socket_ino(tid,regs.regs[regs.regs[8]==SYS_dup3?1:0]);
                    for(struct ng_listener *p=b->listeners;p;p=p->next)
                        if(p->inode==ino){current->check_close=1;break;}
                }
                break;
            }
            case SYS_kill: {
                /* Only a live task in this exact inherited job can be addressed.
                 * Never forward wildcard/group signals to Android. */
                pid_t target=(pid_t)regs.regs[0];
                struct ng_go_task *peer=target>0 ? ng_go_task_of(target) : NULL;
                if(!peer || !current->job_root || !current->mounts.rooted ||
                   !current->mounts.bridge || current->mounts.bridge!=peer->mounts.bridge ||
                   current->euid!=peer->euid) {
                    regs.regs[0]=0;regs.regs[1]=UINT_MAX;
                    current->path_errno=target<=0?EPERM:ESRCH;changed=1;
                }
                break;
            }
            case SYS_unshare:
                ng_mount_start(&current->mounts,&regs);
                changed=current->mounts.changing;
                break;
            case SYS_execve: changed=ng_translate_go_exec(tid,&regs);break;
            case SYS_getsockopt:
                if(ng_peer_view && regs.regs[1]==SOL_SOCKET && regs.regs[2]==SO_PEERCRED) {
                    current->socket_name.addr=regs.regs[3];
                    current->socket_name.len=regs.regs[4];
                    current->socket_name.op=SYS_getsockopt;
                }
                break;
            case SYS_fchdir: {
                if(!current->job_root || !current->mounts.rooted)break;
                // Only restore directories belonging to this image or a pinned volume.
                int fd=(int)regs.regs[0];
                char dot[]=".";
                int root=ng_volume_at(current->mounts.bridge,tid,fd,dot);
                int pin=fd<0?-1:ng_mount_parent(root>=0?root:current->mounts.anchor-1,tid,fd,dot,1);
                if(pin<0){
                    current->path_errno=fd<0?EBADF:errno;
                    regs.regs[0]=(unsigned long)-1;
                    changed=1;
                }else close(pin);
                break;
            }
            case SYS_inotify_add_watch:
            case SYS_openat: case SYS_chdir: changed=ng_go_path(tid,&regs,&current->path_errno);break;
            case SYS_sendto:
                if(current->job_root && current->mounts.rooted && regs.regs[4] && regs.regs[5]==sizeof(struct sockaddr_in6)){
                    struct sockaddr_in6 ip6;
                    if(ng_guest_copy(tid,&ip6,regs.regs[4],sizeof(ip6),0)==sizeof(ip6)&&ip6.sin6_family==AF_INET6){
                        changed=ng_v6_route(tid,&regs,current->mounts.bridge,4,&ip6,current->outbound,&current->path_errno);break;
                    }
                }
                if(current->job_root && current->mounts.rooted && regs.regs[4] && regs.regs[5]==sizeof(struct sockaddr_in)){
                    struct sockaddr_in dst;
                    struct ng_bridge *b=current->mounts.bridge;
                    if(b && b->network_count && ng_guest_copy(tid,&dst,regs.regs[4],sizeof(dst),0)==sizeof(dst) && dst.sin_family==AF_INET){
                        unsigned ip=ntohl(dst.sin_addr.s_addr),port=ntohs(dst.sin_port),to=INADDR_LOOPBACK,h=0;
                        ng_live_peers(b);
                        int managed=ip==0x7f00000b;
                        if(managed && port==53) h=b->dns_port;
                        for(unsigned i=0;i<b->nsubnets;i++) if((ip&b->subnets[i].mask)==b->subnets[i].base) managed=1;
                        for(unsigned i=0;i<b->npeers;i++) if(b->peers[i].ip==ip && b->peers[i].guest==port){
                            to=b->peers[i].dest;h=b->peers[i].host;break;
                        }
                        if(h){
                            uintptr_t addr=(regs.sp-256)&~(uintptr_t)15;
                            dst.sin_addr.s_addr=htonl(to);dst.sin_port=htons(h);
                            if(regs.sp>256 && ng_guest_copy(tid,&dst,addr,sizeof(dst),1)==sizeof(dst)){
                                regs.regs[4]=addr;changed=1;break;
                            }
                        }
                        if(managed || h || (b->build_step && (!ip || ip>>24==127))){regs.regs[4]=0;current->path_errno=EACCES;changed=1;break;}
                    }
                }
                /* fall through */
            case SYS_recvfrom:
                changed=ng_nl_input(tid,&regs,&current->netlink,&current->path_errno);
                break;
            case SYS_connect: case SYS_bind:
                if(current->job_root && current->mounts.rooted) {
                    struct sockaddr_un local={0};
                    if(regs.regs[2]>offsetof(struct sockaddr_un,sun_path) && regs.regs[2]<=sizeof(local) &&
                       ng_guest_copy(tid,&local,regs.regs[1],regs.regs[2],0)==(ssize_t)regs.regs[2] &&
                       local.sun_family==AF_UNIX && local.sun_path[0]=='/' &&
                       memchr(local.sun_path,0,sizeof(local.sun_path))) {
                        char name[PATH_MAX];
                        strcpy(name,local.sun_path);
                        struct ng_bridge *bridge=current->mounts.bridge;
                        if(bridge && regs.regs[8]==SYS_connect){
                            for(unsigned i=0;i<bridge->nvol;i++){
                                if(bridge->volumes[i].kind!='A'||strcmp(name,bridge->volumes[i].target))continue;
                                int len=snprintf(local.sun_path,sizeof(local.sun_path),"/proc/%d/fd/%d",
                                    (int)ng_host_call(SYS_getpid,0,0,0,0,0),bridge->volumes[i].fd);
                                uintptr_t at=(regs.sp-256)&~(uintptr_t)15;
                                if(regs.sp>256 && ng_guest_copy(tid,&local,at,sizeof(local),1)==sizeof(local)){
                                    regs.regs[1]=at;regs.regs[2]=offsetof(struct sockaddr_un,sun_path)+len+1;changed=1;
                                }
                            }
                            if(changed)break;
                        }
                        if(!ng_image_resolve(current->mounts.anchor-1,name,0,current->mounts.bridge)) {
                            int vol=ng_bridge_volume(current->mounts.bridge,name);
                            if(vol>=0 && name[1] && !strchr(name+1,'/') && strcmp(name,"/.") && strcmp(name,"/..")) {
                                struct stat st;
                                int found=!ng_host_call(SYS_newfstatat,vol,name+1,&st,AT_SYMLINK_NOFOLLOW,0);
                                if((!found && errno==ENOENT) || (found && S_ISSOCK(st.st_mode))) {
                                    int len=snprintf(local.sun_path,sizeof(local.sun_path),"/proc/%d/fd/%d/%s",
                                        (int)ng_host_call(SYS_getpid,0,0,0,0,0),vol,name+1);
                                    uintptr_t at=(regs.sp-256)&~(uintptr_t)15;
                                    if(len>0 && len<(int)sizeof(local.sun_path) && regs.sp>256 &&
                                       ng_guest_copy(tid,&local,at,sizeof(local),1)==sizeof(local)) {
                                        regs.regs[1]=at;regs.regs[2]=offsetof(struct sockaddr_un,sun_path)+len+1;
                                        changed=1;break;
                                    }
                                }
                            }
                        }
                    }
                    struct sockaddr_in6 ip6;
                    if(regs.regs[2]==sizeof(ip6) && ng_guest_copy(tid,&ip6,regs.regs[1],sizeof(ip6),0)==sizeof(ip6) && ip6.sin6_family==AF_INET6){
                        changed=ng_v6_route(tid,&regs,current->mounts.bridge,1,&ip6,current->outbound,&current->path_errno);break;
                    }
                    struct sockaddr_in dest={0};
                    if(regs.regs[2]==sizeof(dest) &&
                       ng_guest_copy(tid,&dest,regs.regs[1],sizeof(dest),0)==sizeof(dest) &&
                       dest.sin_family==AF_INET) {
                        struct ng_bridge *b=current->mounts.bridge;
                        unsigned ip=ntohl(dest.sin_addr.s_addr),port=ntohs(dest.sin_port),to=INADDR_LOOPBACK,h=0;
                        if(regs.regs[8]==SYS_connect) {
                            ng_live_peers(b);
                            int managed=0;
                            if(b && ip==0x7f00000b && port==53) h=b->dns_port;
                            if(b) for(unsigned i=0;i<b->nsubnets;i++)
                                if((ip&b->subnets[i].mask)==b->subnets[i].base) managed=1;
                            if(b) for(unsigned i=0;i<b->npeers;i++) {
                                if(b->peers[i].ip==ip && b->peers[i].guest==port) {
                                    to=b->peers[i].dest;h=b->peers[i].host;break;
                                }
                            }
                            if(!managed && !h && current->outbound && (ip>>24!=127 || ip==INADDR_LOOPBACK) &&
                               (!b || !b->build_step || (ip && ip>>24!=127))) break;
                        } else if(!ip || ip==INADDR_LOOPBACK) {
                            if(!ip)ng_port_request(b,port,0);
                            if(port==current->loopback_port) h=current->published_port;
                            if(b) for(unsigned i=0;i<b->nbind;i++) if(b->binds[i].guest==port) {
                                to=b->binds[i].ip;h=b->binds[i].host;break;
                            }
                        }
                        if(h) {
                            uintptr_t addr=(regs.sp-256)&~(uintptr_t)15;
                            dest.sin_addr.s_addr=htonl(to);
                            dest.sin_port=htons(h);
                            if(regs.sp>256 && ng_guest_copy(tid,&dest,addr,sizeof(dest),1)==sizeof(dest)) {
                                if(regs.regs[8]==SYS_bind)ng_listener_start(current,regs.regs[0],port);
                                regs.regs[1]=addr;changed=1;break;
                            }
                        }
                    }
                    regs.regs[1]=0;current->path_errno=EACCES;changed=1;
                    break;
                }
                if(regs.regs[8]==SYS_bind && (changed=ng_nl_input(tid,&regs,&current->netlink,&current->path_errno))) break;
                changed=ng_socket_input(tid,&regs,&current->socket_name);
                break;
            case SYS_getsockname: case SYS_getpeername:
                if(regs.regs[8]==SYS_getsockname && (changed=ng_nl_input(tid,&regs,&current->netlink,&current->path_errno))) break;
                ng_socket_output(tid,&regs,&current->socket_name);
                break;
            }
            if(changed<0) return -1;
            if(changed && ptrace(PTRACE_SETREGSET,tid,(void*)NT_PRSTATUS,&view)<0) {
                if(errno==ESRCH) continue;
                return -1;
            }
        }
        int request=(reason==PTRACE_EVENT_STOP && WSTOPSIG(event)!=SIGTRAP)?PTRACE_LISTEN:PTRACE_CONT;
        if(current && (current->directory.buffer || current->check_close || current->pending_port || current->socket_name.op || current->path_errno || current->netlink.op ||
                       current->mounts.changing) &&
           request==PTRACE_CONT) request=PTRACE_SYSCALL;
        if(ptrace(request,tid,NULL,(void*)(uintptr_t)signal)<0 && errno!=ESRCH) return -1;
    }
}
#endif

static int ng_go_signals(void) {
    sigset_t mask;
    sigemptyset(&mask);
    sigaddset(&mask,SIGCHLD);
    sigaddset(&mask,SIGTERM);
    sigaddset(&mask,SIGINT);
    sigaddset(&mask,SIGHUP);
    if(sigprocmask(SIG_BLOCK,&mask,NULL)) return -1;
    struct sigaction action={.sa_handler=SIG_DFL};
    sigemptyset(&action.sa_mask);
    if(sigaction(SIGCHLD,&action,NULL)) return -1;
    return signalfd(-1,&mask,SFD_CLOEXEC|SFD_NONBLOCK);
}
