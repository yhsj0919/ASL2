// 测试对端为 tun_peer both。只在空间内表 100 和 192.0.2.2/32 路由已建立时运行。
#include <arpa/inet.h>
#include <errno.h>
#include <fcntl.h>
#include <poll.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#include <sys/socket.h>

#define OK(expr) do { if (!(expr)) {printf("FAIL line=%d errno=%d %s\n",__LINE__,errno,#expr);return 1;} } while (0)
static int wait_for(int fd,short events) {
    struct pollfd p={fd,events,0};
    return poll(&p,1,4000)==1 && (p.revents&(events|POLLERR|POLLHUP));
}
static int multi6(void){
    struct sockaddr_in6 peer={.sin6_family=AF_INET6};
    OK(inet_pton(AF_INET6,"2001:db8::2",&peer.sin6_addr)==1);
    int fd=socket(AF_INET6,SOCK_DGRAM|SOCK_NONBLOCK,0);
    OK(fd>=0);
    for(unsigned char i=0;i<16;i++){
        peer.sin6_port=htons(9100+i);
        OK(sendto(fd,&i,1,0,(void*)&peer,sizeof peer)==1);
    }
    unsigned seen=0;
    for(int i=0;i<16;i++){
        struct sockaddr_in6 from;
        socklen_t size=sizeof from;
        unsigned char data=255;
        OK(wait_for(fd,POLLIN) && recvfrom(fd,&data,1,0,(void*)&from,&size)==1);
        OK(size==sizeof from && from.sin6_family==AF_INET6 && data<16);
        OK(!memcmp(&from.sin6_addr,&peer.sin6_addr,16) && ntohs(from.sin6_port)==9100+data);
        seen|=1u<<data;
    }
    close(fd);
    OK(seen==65535);
    puts("PASS UDP IPv6 multi-peer=16");
    return 0;
}
static int tcp(void){
    int server=socket(AF_INET,SOCK_STREAM,0);
    struct sockaddr_in addr={.sin_family=AF_INET};
    socklen_t len=sizeof addr;
    OK(server>=0 && bind(server,(void*)&addr,len)==0);
    OK(getsockname(server,(void*)&addr,&len)==0 && addr.sin_port);
    unsigned short port=addr.sin_port;
    OK(listen(server,8)==0);
    OK(getsockname(server,(void*)&addr,&len)==0 && addr.sin_port==port);
    int fd=socket(AF_INET,SOCK_STREAM,0),mark=0x142;
    addr.sin_addr.s_addr=inet_addr("192.0.2.2");
    OK(fd>=0 && !setsockopt(fd,SOL_SOCKET,SO_MARK,&mark,sizeof mark));
    OK(connect(fd,(void*)&addr,sizeof addr)==0);
    OK(wait_for(server,POLLIN));
    int child=accept(server,NULL,NULL);
    OK(child>=0 && write(fd,"T",1)==1 && wait_for(child,POLLIN));
    char x;
    OK(read(child,&x,1)==1 && x=='T');
    // 只有写侧关闭，客户端仍须接收服务端读到 EOF 后才生成的应答。
    OK(shutdown(fd,SHUT_WR)==0 && wait_for(child,POLLIN));
    OK(read(child,&x,1)==0);
    usleep(50000);
    OK(send(child,"R",1,MSG_NOSIGNAL)==1 && shutdown(child,SHUT_WR)==0);
    OK(wait_for(fd,POLLIN) && read(fd,&x,1)==1 && x=='R');
    OK(wait_for(fd,POLLIN) && read(fd,&x,1)==0);
    puts("PASS half close TCP EOF response");
    close(child);close(server);close(fd);
    printf("PASS wildcard TCP zero port=%u\n",ntohs(port));fflush(stdout);
    int pending=socket(AF_INET,SOCK_STREAM|SOCK_NONBLOCK,0);
    OK(pending>=0 && !setsockopt(pending,SOL_SOCKET,SO_MARK,&mark,sizeof mark));
    addr.sin_port=htons(10997);
    OK(connect(pending,(void*)&addr,sizeof addr)==-1 && errno==EINPROGRESS);
    OK(wait_for(pending,POLLOUT));
    int error=-1;
    len=sizeof error;
    OK(!getsockopt(pending,SOL_SOCKET,SO_ERROR,&error,&len) && error==ECONNREFUSED);
    OK(!getsockopt(pending,SOL_SOCKET,SO_ERROR,&error,&len) && !error);
    close(pending);
    puts("PASS TCP asynchronous refusal and SO_ERROR reset");
    return 0;
}
int main(int argc,char **argv){
    if(argc>1 && !strcmp(argv[1],"tcp"))return tcp();
    struct sockaddr_in peer={.sin_family=AF_INET,.sin_addr.s_addr=inet_addr("192.0.2.2")};
    int fd=socket(AF_INET,SOCK_DGRAM|SOCK_NONBLOCK|SOCK_CLOEXEC,0),mark=0x142;
    OK(fd>=0 && !setsockopt(fd,SOL_SOCKET,SO_MARK,&mark,sizeof mark));
    struct sockaddr_in local={0};
    socklen_t len=sizeof local;
    // 连续发往 16 个端口后统一接收。旧实现重建 FD，导致只能收到最后的回复。
    for(int i=0;i<16;i++){
        peer.sin_port=htons(9000+i);
        unsigned char data[2]={(unsigned char)i,123};
        struct iovec parts[]={{data,1},{data+1,1}};
        struct msghdr msg={.msg_name=&peer,.msg_namelen=sizeof peer,.msg_iov=parts,.msg_iovlen=2};
        if(i%2)OK(sendmsg(fd,&msg,0)==2);
        else OK(sendto(fd,data,sizeof data,0,(void*)&peer,sizeof peer)==2);
        if(!i){
            OK(!getsockname(fd,(void*)&local,&len) && local.sin_port);
            OK(fcntl(fd,F_GETFD)&FD_CLOEXEC);
            int alias=dup(fd);
            OK(alias>=0);
            close(fd);fd=alias;
            OK(fcntl(fd,F_GETFL)&O_NONBLOCK);
        }
    }
    struct sockaddr_in from;
    OK(getpeername(fd,(void*)&from,&len)==-1 && errno==ENOTCONN);
    int type=0;
    socklen_t size=sizeof(type);
    OK(getsockopt(fd,SOL_SOCKET,SO_TYPE,&type,&size)==0 && type==SOCK_DGRAM);
    OK(getsockopt(fd,SOL_SOCKET,SO_DOMAIN,&type,&size)==0 && type==AF_INET);
    OK(getsockopt(fd,SOL_SOCKET,SO_PROTOCOL,&type,&size)==0 && type==IPPROTO_UDP);
    OK(write(fd,"bad",3)==-1 && errno==EDESTADDRREQ);
    unsigned seen=0;
    for(int i=0;i<16;i++){
        OK(wait_for(fd,POLLIN));
        unsigned char data[2]={0};
        struct sockaddr_in preview={0};
        len=sizeof preview;
        OK(recvfrom(fd,data,1,MSG_PEEK|MSG_TRUNC,(void*)&preview,&len)==2);
        OK(len==sizeof preview && ntohs(preview.sin_port)==9000+data[0]);
        len=sizeof from;
        if(i%2){
            struct iovec parts[]={{data,1},{data+1,1}};
            struct msghdr msg={.msg_name=&from,.msg_namelen=sizeof from,.msg_iov=parts,.msg_iovlen=2};
            OK(recvmsg(fd,&msg,0)==2 && msg.msg_namelen==sizeof from);
        }else OK(recvfrom(fd,data,sizeof data,0,(void*)&from,&len)==2 && len==sizeof from);
        OK(from.sin_family==AF_INET && from.sin_addr.s_addr==peer.sin_addr.s_addr);
        OK(!memcmp(&preview,&from,sizeof from));
        OK(data[0]<16 && data[1]==123 && ntohs(from.sin_port)==9000+data[0]);
        seen|=1u<<data[0];
    }
    OK(seen==65535 && !getsockname(fd,(void*)&from,&len) && from.sin_port==local.sin_port);
    unsigned char one;
    OK(recv(fd,&one,1,0)==-1 && errno==EAGAIN);
    OK(sendto(fd,"",0,0,(void*)&peer,sizeof peer)==0 && wait_for(fd,POLLIN));
    OK(recv(fd,&one,1,0)==0);
    OK(sendto(fd,"Q",1,0,(void*)&peer,sizeof peer)==1 && wait_for(fd,POLLIN));
    OK(read(fd,&one,1)==1 && one=='Q');
    close(fd);
    printf("PASS UDP multi-peer=16 local=%u dup nonblock recvmsg peek trunc zero read\n",ntohs(local.sin_port));
    fd=socket(AF_INET,SOCK_DGRAM,0);
    OK(fd>=0 && !setsockopt(fd,SOL_SOCKET,SO_MARK,&mark,sizeof mark));
    OK(!connect(fd,(void*)&peer,sizeof peer));
    OK(send(fd,"",0,0)==0 && wait_for(fd,POLLIN) && recv(fd,&one,1,0)==0);
    OK(send(fd,"A",1,0)==1 && wait_for(fd,POLLIN) && recv(fd,&one,1,0)==1 && one=='A');
    close(fd);
    puts("PASS connected UDP empty datagram and reuse");
    return multi6();
}
