// Linux 用户态 ABI 验收。默认仅用测试地址。显式 external 模式只向指定测试机发固定载荷。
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
#include <signal.h>
#include <sys/wait.h>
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
// 交给 fork 出的子进程持有最后一个 TUN 描述符。父进程先关不应移除接口，
// 子进程意外退出后应自动释放，不能要求显式撤权或重启空间。
static int lifetime(void){
    int fd=make("testlife");
    CHECK(fd>=0);
    int pipefd[2];
    CHECK(!pipe(pipefd));
    pid_t child=fork();
    CHECK(child>=0);
    if(!child){
        close(pipefd[1]);
        char c;
        if(read(pipefd[0],&c,1)==1 && c=='X')raise(SIGKILL);
        _exit(1);
    }
    close(pipefd[0]);
    close(fd);
    usleep(150000);
    CHECK(make("testlife")==-1 && errno==EBUSY);
    CHECK(write(pipefd[1],"X",1)==1);
    close(pipefd[1]);
    int status=0;
    CHECK(waitpid(child,&status,0)==child && WIFSIGNALED(status) && WTERMSIG(status)==SIGKILL);
    for(int i=0;i<100;i++){
        fd=make("testlife");
        if(fd>=0){close(fd);puts("PASS TUN fork last FD and exit cleanup");return 0;}
        CHECK(errno==EBUSY);
        usleep(10000);
    }
    return 1;
}
// 模拟点对点链路另一端。只交换源和目标 IP，校验和不变，TCP 状态由 NG 双方各自维护。
static int send_part(int fd,unsigned char *buf,int n){
    ssize_t sent;
    while((sent=write(fd,buf,n))<0 && (errno==EAGAIN || errno==EINTR)){
        struct pollfd out={fd,POLLOUT,0};
        if(poll(&out,1,2000)!=1)return 0;
    }
    return sent==n;
}
// 向分片链添加两个不同位置的扩展头。逐跳选项每片都有，目的选项只属于
// 可分片部分的起始位置，后续偏移必须增加 8。重新切片以免回包超过 MTU。
static int extended6(int fd,unsigned char *buf,int n){
    int flags=buf[42]*256+buf[43],offset=flags&~7;
    for(int i=0;i<n-48;i+=1024){
        unsigned char p[1500]={0};
        int size=n-48-i;
        if(size>1024)size=1024;
        int first=!offset&&!i;
        int bits=(offset+i+(first?0:8))|((i+size<n-48)||(flags&1));
        memcpy(p,buf,40);
        p[6]=0;p[40]=44;p[48]=60;
        p[50]=bits>>8;p[51]=bits;
        memcpy(p+52,buf+44,4);
        if(first)p[56]=17;
        int header=first?64:56;
        memcpy(p+header,buf+48+i,size);
        int len=header+size-40;
        p[4]=len>>8;p[5]=len;
        if(!send_part(fd,p,header+size))return 0;
    }
    return 1;
}
static int part(int fd,unsigned char *buf,int offset,int len,int more,int id){
    unsigned char p[2048];
    memcpy(p,buf,20);
    memcpy(p+20,buf+20+offset,len);
    p[2]=(len+20)>>8;p[3]=len+20;
    p[4]=id>>8;p[5]=id;p[6]=(more?32:0)|(offset>>11);p[7]=offset>>3;
    p[10]=p[11]=0;
    unsigned sum=0;
    for(int i=0;i<20;i+=2)sum+=p[i]*256+p[i+1];
    while(sum>65535)sum=(sum&65535)+(sum>>16);
    p[10]=(~sum)>>8;p[11]=~sum;
    return send_part(fd,p,len+20);
}
int main(int argc,char **argv){
    if(argc==2 && !strcmp(argv[1],"lifetime"))return lifetime();
    int fragment=argc>1 && !strcmp(argv[1],"fragment"),id=0;
    int a=make("tun0"),b=make("tun1");CHECK(a>=0&&b>=0);
    int s=socket(AF_INET,SOCK_DGRAM,0);CHECK(s>=0);
    struct ifreq q={0};
    for(int i=0;i<2;i++){
        strcpy(q.ifr_name,i?"tun1":"tun0");
        q.ifr_flags=IFF_UP;CHECK(!ioctl(s,SIOCSIFFLAGS,&q));
        struct sockaddr_in *ip=(void*)&q.ifr_addr;
        ip->sin_family=AF_INET;ip->sin_addr.s_addr=inet_addr(i?"192.0.2.1":"192.0.2.3");
        CHECK(!ioctl(s,SIOCSIFADDR,&q));
    }
    // 可选的独立实验室回声端点。只发送固定 QA 载荷，绝不转发其他流量。
    int external=argc==3 && !strcmp(argv[1],"external");
    if(external){
        struct sockaddr_in pc={.sin_family=AF_INET,.sin_port=htons(45819)};
        CHECK(inet_pton(AF_INET,argv[2],&pc.sin_addr)==1);
        CHECK(!connect(s,(void*)&pc,sizeof pc));
    }
    puts("READY");fflush(stdout);
    unsigned char buf[2048];
    int sack_seen=0,dsack_seen=0;
    int both=argc>1 && !strcmp(argv[1],"both");
    struct pollfd f[2]={{b,POLLIN,0},{a,POLLIN,0}};
    while(poll(f,both?2:1,20000)>0){
        int out=(f[0].revents&POLLIN)?f[0].fd:f[1].fd;
        int n=read(out,buf,sizeof buf);if(n<20)break;
        if(buf[0]>>4==6){
            CHECK(n>=48);
            for(int i=8;i<24;i++){unsigned char t=buf[i];buf[i]=buf[i+16];buf[i+16]=t;}
            if(buf[6]==44 && buf[40]==17 && !(buf[42]|(buf[43]&248))){
                CHECK(n>=56);
                for(int i=48;i<50;i++){unsigned char t=buf[i];buf[i]=buf[i+2];buf[i+2]=t;}
            }
            if(buf[6]==44 && buf[40]==17){
                CHECK(extended6(out,buf,n));
                continue;
            }
            // 在短报文中加入 Hop-by-Hop 和 Destination Options。
            if(buf[6]==17 && n<=1484){
                for(int i=40;i<42;i++){unsigned char t=buf[i];buf[i]=buf[i+2];buf[i+2]=t;}
                memmove(buf+56,buf+40,n-40);
                memset(buf+40,0,16);
                buf[6]=0;buf[40]=60;buf[48]=17;
                n+=16;buf[4]=(n-40)>>8;buf[5]=n-40;
            }
            CHECK(send_part(out,buf,n));
            continue;
        }
        if(external){
            if(n!=44 || buf[9]!=17 || memcmp(buf+28,"ng-test-outbound",16))continue;
            CHECK(write(s,buf+28,16)==16);
            struct pollfd pc={s,POLLIN,0};
            if(poll(&pc,1,900)!=1)continue;
            unsigned char reply[64];
            if(read(s,reply,sizeof reply)!=16 || memcmp(reply,"ng-test-incoming",16))continue;
            memcpy(buf+28,reply,16);
            buf[26]=buf[27]=0; // IPv4 UDP 允许零校验和
        }
        if(buf[9]==17 && !(buf[6]&31) && !buf[7]){
            CHECK(n>=28);
            for(int i=20;i<22;i++){unsigned char t=buf[i];buf[i]=buf[i+2];buf[i+2]=t;}
        }
        for(int i=12;i<16;i++){unsigned char t=buf[i];buf[i]=buf[i+4];buf[i+4]=t;}
        // 非阻塞 TUN 遇到突发流量时等待可写，不能把 EAGAIN 当作链路关闭。
        if(fragment && buf[9]==6 && n>=52 && buf[42]==5 && buf[43]>=10 && !sack_seen){
            puts("PASS wire SACK");fflush(stdout);sack_seen=1;
        }
        if(fragment && n>=52 && buf[42]==5 && buf[43]>=10 && !dsack_seen){
            uint32_t end,ack;
            memcpy(&end,buf+48,4);memcpy(&ack,buf+28,4);
            if((int32_t)(ntohl(end)-ntohl(ack))<=0){
                puts("PASS wire DSACK");fflush(stdout);dsack_seen=1;
            }
        }
        if(fragment && n>72 && n>20+(buf[32]>>4)*4){
            // 第一包故意重叠，第二包直接丢弃，其余数据尾片先到，校验重传与重组。
            id++;
            if(id==2)continue;
            CHECK(part(b,buf,24,n-44,0,id));
            CHECK(part(b,buf,0,id==1?32:24,1,id));
            if(id==36)CHECK(send_part(out,buf,n));
        }else CHECK(send_part(out,buf,n));
    }
    return 0;
}
