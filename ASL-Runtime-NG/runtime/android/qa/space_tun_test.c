// Linux 用户态 ABI 验收。仅使用保留测试地址，数据包不得离开当前空间。
#include <net/if.h>
#include <net/route.h>
#include <sys/ioctl.h>
#include <arpa/inet.h>
#include <poll.h>
#include <errno.h>
#include <stdio.h>
#include <unistd.h>
#include <fcntl.h>
#include <string.h>
#define CHECK(x) do { if(!(x)){printf("FAIL %d %s errno=%d\n",__LINE__,#x,errno);return 1;} }while(0)
static int make(char *name){
    int fd=open("/dev/net/tun",O_RDWR|O_NONBLOCK);
    if(fd<0)return -1;
    struct ifreq q={0};
    strcpy(q.ifr_name,name);
    q.ifr_flags=0x1001;
    if(ioctl(fd,0x400454ca,&q)<0){int e=errno;close(fd);errno=e;return -1;}
    return fd;
}
#include <pthread.h>
static unsigned sum16(unsigned char *p,int n,unsigned s){
    for(int i=0;i<n;i+=2)s+=256*p[i]+(i+1<n?p[i+1]:0);
    while(s>>16)s=(s&65535)+(s>>16);
    return s;
}
static void swap(unsigned char *p,int n){
    for(int i=0;i<n;i++){unsigned char t=p[i];p[i]=p[n+i];p[n+i]=t;}
}
struct task {int tun,six,tcp;};
static void *echo(void *arg){
    struct task *a=arg;
    for(int i=0;i<12;i++){
        unsigned char p[1600];
        struct pollfd f={a->tun,POLLIN,0};
        if(poll(&f,1,3000)!=1)break;
        int n=read(a->tun,p,sizeof p);
        int h=a->six?40:20,start=a->six?8:12,proto=a->tcp?6:17;
        if(n<h+8 || p[0]>>4!=(a->six?6:4) || p[a->six?6:9]!=proto)continue;
        unsigned char *t=p+h;
        if(t[2]!=0x23 || t[3]!=0x45)continue;
        if(sum16(p+start,n-start,proto+n-h)!=65535)break;
        swap(p+start,a->six?16:4);swap(t,2);
        int syn=0;
        if(a->tcp){
            syn=t[13]&2;
            if(!syn && n==h+20)continue;
            uint32_t seq;
            memcpy(&seq,t+4,4);
            seq=htonl(ntohl(seq)+(syn?1:n-h-20));
            memcpy(t+4,t+8,4);memcpy(t+8,&seq,4);
            t[13]=syn?18:24;
        }
        int c=a->tcp?16:6;
        t[c]=t[c+1]=0;
        unsigned s=~sum16(p+start,n-start,proto+n-h);
        t[c]=s>>8;t[c+1]=s;
        if(write(a->tun,p,n)!=n)break;
        if(!syn)return NULL;
    }
    return (void*)1;
}
static int exchange(int tun,int six,int mode){
    int af=six?AF_INET6:AF_INET;
    struct sockaddr_in6 v6={.sin6_family=AF_INET6,.sin6_port=htons(0x2345)};
    inet_pton(AF_INET6,"2001:db8::2",&v6.sin6_addr);
    struct sockaddr_in v4={.sin_family=AF_INET,.sin_port=htons(0x2345),.sin_addr.s_addr=inet_addr("192.0.2.2")};
    struct sockaddr *sa=six?(void*)&v6:(void*)&v4;
    int len=six?sizeof v6:sizeof v4;
    int sock=socket(af,mode==1?SOCK_STREAM:SOCK_DGRAM,0);
    CHECK(sock>=0);
    pthread_t t;struct task task={tun,six,mode==1};
    CHECK(!pthread_create(&t,NULL,echo,&task));
    if(mode==2){CHECK(sendto(sock,"hello",5,0,sa,len)==5);}
    else{
        if(mode==1){
            CHECK(!fcntl(sock,F_SETFL,O_NONBLOCK));
            CHECK(connect(sock,sa,len)<0 && errno==EINPROGRESS);
            struct pollfd w={sock,POLLOUT,0};
            CHECK(poll(&w,1,3000)==1 && (w.revents&POLLOUT));
            int error=-1;socklen_t l=sizeof(error);
            CHECK(!getsockopt(sock,SOL_SOCKET,SO_ERROR,&error,&l) && !error);
        }else CHECK(connect(sock,sa,len)==0);
        CHECK(write(sock,"hello",5)==5);
    }
    struct pollfd f={sock,POLLIN,0};
    CHECK(poll(&f,1,3000)==1);
    char buf[10];
    struct sockaddr_in6 out={0};socklen_t size=sizeof out;
    CHECK(recvfrom(sock,buf,10,0,(void*)&out,&size)==5 && !memcmp(buf,"hello",5));
    CHECK(size==len && !memcmp(&out,sa,len));
    CHECK(getsockname(sock,(void*)&out,&size)==0 && out.sin6_family==af && out.sin6_port!=0);
    if(mode==2){CHECK(getpeername(sock,(void*)&out,&size)<0 && errno==ENOTCONN);}
    else {CHECK(!getpeername(sock,(void*)&out,&size) && !memcmp(&out,sa,len));}
    void *rc;CHECK(!pthread_join(t,&rc)&&!rc);close(sock);
    printf("v%d-%d ok ",six?6:4,mode);fflush(stdout);
    return 0;
}
static int dual(int s,int tun){
    struct ifreq q={0};strcpy(q.ifr_name,"tun1");
    struct sockaddr_in *ip=(void*)&q.ifr_addr;
    ip->sin_family=AF_INET;ip->sin_addr.s_addr=inet_addr("192.0.2.1");
    CHECK(!ioctl(s,SIOCSIFADDR,&q));
    CHECK(!ioctl(s,SIOCGIFINDEX,&q));
    int v=socket(AF_INET6,SOCK_DGRAM,0);CHECK(v>=0);
    struct {struct in6_addr addr;uint32_t bits;int index;} addr={.bits=128,.index=q.ifr_ifindex};
    inet_pton(AF_INET6,"2001:db8::1",&addr.addr);
    CHECK(!ioctl(v,SIOCSIFADDR,&addr));
    struct {struct in6_addr dst,src,gateway;uint32_t type;uint16_t bits,srcbits;
        uint32_t metric;unsigned long info;uint32_t flags;int index;} r={.bits=128,.flags=RTF_UP,.index=q.ifr_ifindex};
    inet_pton(AF_INET6,"2001:db8::2",&r.dst);
    CHECK(!ioctl(v,SIOCADDRT,&r));
    CHECK(ioctl(v,SIOCADDRT,&r)==-1 && errno==EEXIST);
    for(int six=0;six<2;six++)for(int m=0;m<3;m++)CHECK(!exchange(tun,six,m));
    CHECK(!ioctl(v,SIOCDELRT,&r));CHECK(ioctl(v,SIOCDELRT,&r)==-1 && errno==ESRCH);
    // 未命中空间路由的本地 UDP 应仍由内核收发，测试只使用回环地址。
    struct sockaddr_in loop={.sin_family=AF_INET,.sin_addr.s_addr=htonl(INADDR_LOOPBACK)};
    socklen_t size=sizeof loop;
    CHECK(!bind(s,(void*)&loop,size) && !getsockname(s,(void*)&loop,&size));
    CHECK(sendto(s,"L",1,0,(void*)&loop,size)==1);
    struct pollfd lf={s,POLLIN,0};char c;
    CHECK(poll(&lf,1,500)==1 && read(s,&c,1)==1 && c=='L');
    puts("loop ok");
    CHECK(!ioctl(v,SIOCDIFADDR,&addr));close(v);
    return 0;
}
// 2026-12-29 旧入口在终端启动时决定是否挂接 TUN，执行一次开关后重开
// shell 会掩盖已有终端失效的问题。由独立验收包通过同一 PTY 的换行应答，
// 逐一核对只打开设备、创建接口和最后一个文件描述符关闭时的服务状态。
static int checkpoint(const char *label) {
    puts(label);
    fflush(stdout);
    struct pollfd input={STDIN_FILENO,POLLIN,0};
    return poll(&input,1,15000)==1 && getchar()=='\n';
}
static int lifecycle(int denied) {
    CHECK(isatty(STDIN_FILENO) && isatty(STDOUT_FILENO));
    CHECK(denied ? geteuid()!=0 : geteuid()==0);
    int fd=open("/dev/net/tun",O_RDWR|O_NONBLOCK|O_CLOEXEC);
    CHECK(fd>=0);
    CHECK(checkpoint("NG_TUN_OPEN"));
    struct ifreq q={0};
    strcpy(q.ifr_name,"ngqatun");
    q.ifr_flags=0x1001; // IFF_TUN | IFF_NO_PI
    if (denied) {
        CHECK(ioctl(fd,0x400454ca,&q)==-1 && errno==EPERM);
        CHECK(close(fd)==0);
        puts("NG_TUN_EPERM");
        return 0;
    }
    CHECK(ioctl(fd,0x400454ca,&q)==0 && !strcmp(q.ifr_name,"ngqatun"));
    CHECK((fcntl(fd,F_GETFD)&FD_CLOEXEC)!=0 && (fcntl(fd,F_GETFL)&O_NONBLOCK)!=0);
    int alias=dup(fd);
    CHECK(alias>=0 && close(fd)==0);
    CHECK(make("ngqatun")==-1 && errno==EBUSY);
    int sock=socket(AF_INET,SOCK_DGRAM,0);
    CHECK(sock>=0 && ioctl(sock,SIOCGIFINDEX,&q)==0 && q.ifr_ifindex>0);
    CHECK(close(sock)==0);
    CHECK(checkpoint("NG_TUN_DUP_HELD"));
    CHECK(close(alias)==0);
    CHECK(checkpoint("NG_TUN_LAST_CLOSED"));
    puts("NG_TUN_CYCLE_OK");
    return 0;
}
int main(int argc,char **argv){
    if(argc==2 && !strcmp(argv[1],"denied"))return lifecycle(1);
    if(argc==2 && !strcmp(argv[1],"cycle"))return lifecycle(0);
    int a=make("tun0"); CHECK(a>=0);
    int b=make("tun1"); CHECK(b>=0);
    CHECK(make("tun1")==-1 && errno==EBUSY);
    int s=socket(AF_INET,SOCK_DGRAM,0);CHECK(s>=0);
    struct ifreq q={0};
    strcpy(q.ifr_name,"tun0");
    q.ifr_flags=IFF_UP;CHECK(ioctl(s,SIOCSIFFLAGS,&q)==0);
    strcpy(q.ifr_name,"tun1");CHECK(ioctl(s,SIOCSIFFLAGS,&q)==0);
    q.ifr_mtu=1300;CHECK(ioctl(s,SIOCSIFMTU,&q)==0);
    q.ifr_mtu=0;CHECK(ioctl(s,SIOCGIFMTU,&q)==0 && q.ifr_mtu==1300);
    struct rtentry r={0};
    r.rt_dev="tun1";r.rt_flags=RTF_UP|RTF_HOST;
    r.rt_dst.sa_family=r.rt_genmask.sa_family=AF_INET;
    ((struct sockaddr_in*)&r.rt_dst)->sin_addr.s_addr=inet_addr("192.0.2.2");
    ((struct sockaddr_in*)&r.rt_genmask)->sin_addr.s_addr=0xffffffff;
    CHECK(ioctl(s,SIOCADDRT,&r)==0);
    unsigned char p[24]={69,0,0,24,0,0,0,0,64,253,0,0,192,0,2,1,192,0,2,2,1,2,3,4},buf[32];
    unsigned sum=0;
    for(int i=0;i<20;i+=2)sum+=256*p[i]+p[i+1];
    sum=(sum&65535)+(sum>>16);p[10]=~sum>>8;p[11]=~sum;
    struct pollfd f={b,POLLIN,0};
    CHECK(write(a,p,24)==24 && poll(&f,1,1000)==1);
    CHECK(read(b,buf,32)==24 && buf[8]==63 && !memcmp(buf+12,p+12,12));
    if(argc>1){
        puts("READY");fflush(stdout);
        if(!strcmp(argv[1],"hold")){
            CHECK(poll(&f,1,8000)==1 && (f.revents&POLLHUP));
            puts("PASS revoke");return 0;
        }
        usleep(1200000);
        CHECK(write(a,p,24)==24 && poll(&f,1,1000)==1 && read(b,buf,32)==24);
        puts("PASS peer");
    }
    CHECK(!dual(s,b));
    // 对端不回应。确认 connect 不会同步等待超时，且 poll 不会提前报成功。
    int pending=socket(AF_INET,SOCK_STREAM|SOCK_NONBLOCK,0);
    struct sockaddr_in silent={.sin_family=AF_INET,.sin_port=htons(4567),.sin_addr.s_addr=inet_addr("192.0.2.2")};
    CHECK(connect(pending,(void*)&silent,sizeof silent)<0 && errno==EINPROGRESS);
    struct pollfd wait={pending,POLLOUT,0};
    CHECK(poll(&wait,1,60)==0);
    CHECK(poll(&wait,1,3500)==1);
    int error=0;socklen_t elen=sizeof error;
    CHECK(!getsockopt(pending,SOL_SOCKET,SO_ERROR,&error,&elen) && error==ETIMEDOUT);
    CHECK(!getsockopt(pending,SOL_SOCKET,SO_ERROR,&error,&elen) && !error);
    close(pending);puts("timeout ok");
    CHECK(ioctl(s,SIOCDELRT,&r)==0);
    while(read(b,buf,32)>0){}
    CHECK(write(a,p,24)==24 && poll(&f,1,150)==0);
    int keep=dup(b);close(b);
    CHECK(make("tun1")==-1 && errno==EBUSY);
    close(keep);usleep(100000);
    b=make("tun1");CHECK(b>=0);
    close(a);close(b);close(s);puts("PASS tun route mtu ttl dup cleanup");return 0;
}
