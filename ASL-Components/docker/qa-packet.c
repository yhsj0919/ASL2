#include <arpa/inet.h>
#include <poll.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

static int endpoint(const char *ip,int port,int type,int client){
    struct sockaddr_storage ss={0};
    int af=strchr(ip,':')?AF_INET6:AF_INET;
    int fd=socket(af,type,0),one=1;
    socklen_t size;
    if(af==AF_INET6){
        struct sockaddr_in6 *a=(void*)&ss;
        a->sin6_family=af;a->sin6_port=htons(port);size=sizeof(*a);
        inet_pton(af,ip,&a->sin6_addr);
        if(setsockopt(fd,IPPROTO_IPV6,IPV6_V6ONLY,&one,sizeof(one)))exit(9);
    }else{
        struct sockaddr_in *a=(void*)&ss;
        a->sin_family=af;a->sin_port=htons(port);size=sizeof(*a);
        inet_pton(af,ip,&a->sin_addr);
    }
    if(client?connect(fd,(void*)&ss,size):bind(fd,(void*)&ss,size)){
        perror(ip);fprintf(stderr,"port %d\n",port);exit(2);
    }
    if(!client && type==SOCK_STREAM && listen(fd,8))exit(3);
    return fd;
}
int main(int argc,char **argv){
    if(argc==2){
        alarm(12);
        for(int i=0;i<4;i++){
            int udp=i%2;
            int fd=endpoint(i<2?"fd42:86::41":"172.30.86.41",18200+i,udp?SOCK_DGRAM:SOCK_STREAM,1);
            if(udp && write(fd,"ping",4)!=4)return 4;
            char buf[8]={0};
            if(read(fd,buf,8)!=4 || memcmp(buf,"pong",4)){fprintf(stderr,"reply failed %d\n",i);return 5;}
            close(fd);
            fprintf(stderr,"PASS undeclared %d\n",18200+i);
        }
        return 0;
    }
    struct pollfd pf[6];
    for(int i=0;i<6;i++){
        pf[i]=(struct pollfd){endpoint(i==2||i==3?"0.0.0.0":"::",18200+i,i%2?SOCK_DGRAM:SOCK_STREAM,0),POLLIN,0};
    }
    fprintf(stderr,"READY6\n");
    while(poll(pf,6,-1)>0){
        for(int i=0;i<6;i++)if(pf[i].revents&POLLIN){
            int s=pf[i].fd;
            if(i%2){
                struct sockaddr_storage addr;
                socklen_t len=sizeof(addr);
                char buf[32];
                if(recvfrom(s,buf,sizeof(buf),0,(void*)&addr,&len)==4 && !memcmp(buf,"ping",4))
                    if(sendto(s,"pong",4,0,(void*)&addr,len)!=4)perror("sendto");
            }else{
                int c=accept(s,NULL,NULL);
                if(c>=0){write(c,"pong",4);close(c);}
            }
        }
    }
    return 1;
}
