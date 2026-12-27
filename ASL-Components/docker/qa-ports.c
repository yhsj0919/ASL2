#include <arpa/inet.h>
#include <errno.h>
#include <signal.h>
#include <stdio.h>
#include <stdlib.h>
#include <sys/wait.h>
#include <unistd.h>

#define COUNT 96
static void check(int ok,const char *what){
    if(!ok){perror(what);exit(2);}
}
static int endpoint(int port,int client){
    int fd=socket(AF_INET6,SOCK_STREAM,0);
    int yes=1;
    struct sockaddr_in6 a={.sin6_family=AF_INET6,.sin6_port=htons(port)};
    if(client)inet_pton(AF_INET6,"fd42:87::41",&a.sin6_addr);
    check(fd>=0,"socket");
    check(!setsockopt(fd,SOL_SOCKET,SO_REUSEADDR,&yes,sizeof(yes)),"reuse");
    if(client)check(!connect(fd,(void*)&a,sizeof(a)),"connect");
    else{
        if(bind(fd,(void*)&a,sizeof(a))){fprintf(stderr,"port=%d ",port);check(0,"bind");}
        check(!listen(fd,4),"listen");
    }
    return fd;
}
static void phase(int n){
    char file[64];
    snprintf(file,sizeof(file),"/test/go%d",n);
    fprintf(stderr,"PHASE %d\n",n);
    for(int i=0;i<1500;i++){
        if(!access(file,F_OK))return;
        usleep(20000);
    }
    exit(9);
}
int main(void){
    int fds[COUNT];
    for(int i=0;i<COUNT;i++)fds[i]=endpoint(19000+i,0);
    int copy=dup(fds[0]);
    check(copy>=0,"dup");
    close(fds[0]);
    phase(1);
    alarm(20);
    int last=endpoint(19095,1),peer=accept(fds[95],NULL,NULL);
    check(peer>=0,"last listener");
    close(last);close(peer);
    int client=endpoint(19000,1),accepted=accept(copy,NULL,NULL);
    check(accepted>=0,"accept");
    close(copy);
    char c=0;
    check(write(accepted,"x",1)==1 && read(client,&c,1)==1 && c=='x',"established stream");
    close(client);close(accepted);
    for(int i=1;i<COUNT;i++)close(fds[i]);
    alarm(0);
    fprintf(stderr,"PASS established\n");
    phase(2);
    for(int i=0;i<128;i++)close(endpoint(19000+i%8,0));
    fprintf(stderr,"PASS rebind 128\n");
    phase(3);
    int inherited=endpoint(19400,0);
    pid_t child=fork();
    check(child>=0,"fork");
    if(!child){phase(6);_exit(7);}
    close(inherited);
    int status;
    check(waitpid(child,&status,0)==child && WIFEXITED(status) && WEXITSTATUS(status)==7,"wait");
    fprintf(stderr,"PASS inherited\n");
    phase(4);
    for(int i=0;i<COUNT;i++)fds[i]=endpoint(19000+i,0);
    phase(5);
    for(;;)sleep(1);
}
