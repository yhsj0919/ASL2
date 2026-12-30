// 独立 Linux 程序。源地址与 SO_MARK 各占一半，只有策略命中 tun1 才有测试对端。
#include <arpa/inet.h>
#include <poll.h>
#include <stdio.h>
#include <errno.h>
#include <string.h>
#include <unistd.h>
#include <fcntl.h>
#include <time.h>
#include <sys/socket.h>
#include <stdint.h>
#include <stdlib.h>
#define N 128
#ifndef BLOCK
#define BLOCK 128
#endif
#define OK(x) do{ if(!(x)){printf("FAIL line=%d fd_index=%d errno=%d round=%d\n",__LINE__,i,errno,round);return 1;} }while(0)
static int ready(int fd,short mask){
    struct pollfd f={fd,mask,0};return poll(&f,1,5000)==1 && (f.revents&mask);
}
static long ms(void){
    struct timespec ts;clock_gettime(CLOCK_MONOTONIC,&ts);
    return ts.tv_sec*1000L+ts.tv_nsec/1000000;
}
static int check(int fd,uint32_t *packet){
    uint32_t got[BLOCK/4];int n=0;
    while(n<BLOCK){
        if(!ready(fd,POLLIN))return 0;
        int len=read(fd,(char*)got+n,BLOCK-n);
        if(len<=0)return 0;
        n+=len;
    }
    return !memcmp(packet,got,BLOCK);
}
int main(int argc,char **argv){
    const int count=argc>2?atoi(argv[2]):N;
    if(count<1 || count>N)return 2;
    const long duration=(argc>=2?strtol(argv[1],NULL,10):60)*1000;
    if((duration<1000 || duration>3600000) && strcmp(argv[1],"udp"))return 2;
    int i=0,round=0,c[N],s[N];
    // 大于 MTU 的已连接 UDP 经真实空间网卡分片，在对端交换地址、端口后回送。
    if(argc>1 && !strcmp(argv[1],"udp")){
        unsigned char sent[8192],got[8192];
        for(int k=0;k<8192;k++)sent[k]=(k*3+k/256)&255;
        for(i=0;i<2;i++){
            struct sockaddr_in6 remote={.sin6_family=AF_INET6,.sin6_port=htons(9876)};
            struct sockaddr_in v4={.sin_family=AF_INET,.sin_port=htons(9876)};
            OK(inet_pton(AF_INET6,"2001:db8::2",&remote.sin6_addr)==1);
            v4.sin_addr.s_addr=inet_addr("192.0.2.2");
            int fd=socket(i?AF_INET6:AF_INET,SOCK_DGRAM,0);
            OK(fd>=0);
            int mark=0x142;
            if(!i)OK(!setsockopt(fd,SOL_SOCKET,SO_MARK,&mark,sizeof mark));
            OK(!connect(fd,i?(void*)&remote:(void*)&v4,i?sizeof remote:sizeof v4));
            OK(write(fd,sent,sizeof sent)==sizeof sent);
            OK(ready(fd,POLLIN));
            OK(read(fd,got,sizeof got)==sizeof got);
            OK(!memcmp(sent,got,sizeof got));
            if(i){
                OK(write(fd,sent,96)==96);
                OK(ready(fd,POLLIN));
                OK(read(fd,got,sizeof got)==96 && !memcmp(sent,got,96));
                puts("PASS IPv6 extension chain");
            }
            close(fd);
            printf("PASS UDP IPv%d 8192\n",i?6:4);
        }
        return 0;
    }
    struct sockaddr_in local={.sin_family=AF_INET,.sin_port=htons(8765)};
    int server=socket(AF_INET,SOCK_STREAM,0);
    OK(server>=0);
    OK(!bind(server,(void*)&local,sizeof local));
    OK(!listen(server,N));
    struct sockaddr_in remote=local;
    remote.sin_addr.s_addr=inet_addr("192.0.2.2");
    local.sin_port=0;local.sin_addr.s_addr=inet_addr("192.0.2.1");
    for(i=0;i<count;i++){
        c[i]=socket(AF_INET,SOCK_STREAM,0);OK(c[i]>=0);
        if(i%2){
            int mark=0x142;
            OK(!setsockopt(c[i],SOL_SOCKET,SO_MARK,&mark,sizeof mark));
        }else OK(!bind(c[i],(void*)&local,sizeof local));
        OK(!connect(c[i],(void*)&remote,sizeof remote));
        OK(ready(server,POLLIN));
        s[i]=accept(server,NULL,NULL);OK(s[i]>=0);
        struct sockaddr_in a;socklen_t size=sizeof a;
        OK(!getsockname(s[i],(void*)&a,&size) && a.sin_addr.s_addr==local.sin_addr.s_addr);
    }
    puts("READY");fflush(stdout);
    long start=ms();
    uint32_t data[N][BLOCK/4];
    long min_rtt=3600000,report=start;
    do {
        long before=ms();
        for(i=0;i<count;i++){
            for(int j=0;j<BLOCK/4;j++)data[i][j]=(round*65537u+i*(BLOCK/4)+j);
            OK(write(c[i],data[i],BLOCK)==BLOCK);
        }
        for(i=0;i<count;i++){
            OK(check(s[i],data[i]));
            OK(write(s[i],data[i],BLOCK)==BLOCK);
        }
        for(i=0;i<count;i++)OK(check(c[i],data[i]));
        long rtt=ms()-before;
        if(rtt<min_rtt)min_rtt=rtt;
        round++;
        if(ms()-report>=60000){
            report=ms();
            printf("tick ms=%ld rounds=%d bytes=%ld\n",report-start,round,2L*BLOCK*count*round);
            fflush(stdout);
        }
        usleep(100000);
    }while(ms()-start<duration);
    printf("PASS sessions=%d rounds=%d ms=%ld bytes=%ld min_batch_ms=%ld\n",count,round,ms()-start,2L*BLOCK*count*round,min_rtt);
    for(i=0;i<count;i++){close(c[i]);close(s[i]);}
    close(server);
    return 0;
}
