#include <netinet/in.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/poll.h>
#include <unistd.h>

static int server(int port, struct in6_addr ip) {
    int s = socket(AF_INET6, SOCK_STREAM, 0), one = 1;
    struct sockaddr_in6 a = {.sin6_family=AF_INET6, .sin6_port=htons(port), .sin6_addr=ip};
    if (setsockopt(s, IPPROTO_IPV6, IPV6_V6ONLY, &one, sizeof(one)) ||
        bind(s, (void*)&a, sizeof(a)) || listen(s, 8)) {
        perror("listen6");
        exit(1);
    }
    return s;
}

int main(void) {
    struct pollfd fds[] = {{server(18181,in6addr_any),POLLIN,0},
                           {server(18182,in6addr_loopback),POLLIN,0}};
    int client = socket(AF_INET6,SOCK_STREAM,0);
    struct sockaddr_in6 a = {.sin6_family=AF_INET6,.sin6_port=htons(18182),.sin6_addr=in6addr_loopback};
    alarm(5);
    if (connect(client,(void*)&a,sizeof(a))) return 2;
    int peer=accept(fds[1].fd,0,0);
    char ch;
    if (peer<0 || write(peer,"x",1)!=1 || read(client,&ch,1)!=1 || ch!='x') return 3;
    close(peer);
    close(client);
    alarm(0);
    fprintf(stderr,"private-ok\n");
    while (poll(fds,2,-1)>0) {
        for (int i=0;i<2;i++) if (fds[i].revents & POLLIN) {
            int fd=accept(fds[i].fd,0,0);
            if (fd<0) return 4;
            write(fd,i ? "private\n" : "native6\n",8);
            close(fd);
        }
    }
    return 5;
}
