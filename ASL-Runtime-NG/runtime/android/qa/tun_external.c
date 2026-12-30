// 仅测试设备内授权空间到局域网验证端点的受限单报文转发。
#include <arpa/inet.h>
#include <unistd.h>
#include <poll.h>
#include <stdio.h>
#include <string.h>
int main(void){
    int fd=socket(AF_INET,SOCK_DGRAM,0),mark=0x142;
    struct sockaddr_in dst={.sin_family=AF_INET,.sin_port=htons(19123)};
    dst.sin_addr.s_addr=inet_addr("192.0.2.2");
    if(fd<0 || setsockopt(fd,SOL_SOCKET,SO_MARK,&mark,sizeof mark) ||
       connect(fd,(void*)&dst,sizeof dst))return 1;
    struct pollfd p={fd,POLLIN,0};
    for(int i=0;i<3;i++){
        char data[64];
        if(write(fd,"ng-test-outbound",16)==16 && poll(&p,1,1300)==1 &&
            read(fd,data,sizeof data)==16 && !memcmp(data,"ng-test-incoming",16)){
            puts("PASS LAN reply");return 0;
        }
    }
    puts("FAIL LAN timeout");return 2;
}
