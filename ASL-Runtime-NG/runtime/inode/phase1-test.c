#define _GNU_SOURCE
#include <stdint.h>
#include <sys/xattr.h>
#include <sys/syscall.h>
#include <sys/stat.h>
#include <fcntl.h>
#include <unistd.h>
#include <stdio.h>
#include <errno.h>
int main(int argc, char **argv) {
    const char *path="/tmp/ng-phase-data";
#ifdef RAW
    if(argc>1) {
        char c;
        if(syscall(SYS_read,0,&c,1)!=1 || c!='Y') return 3;
        puts("raw inherited FD read OK");
        return 0;
    }
    int fd=syscall(SYS_openat,AT_FDCWD,path,O_RDONLY,0);
    if(fd<0) { perror("raw open"); return 1; }
    struct stat st;
    if(syscall(SYS_fstat,fd,&st)) return 2;
    printf("raw owner=%u\n",st.st_uid);
    return st.st_uid!=1234;
#else
    struct { uint32_t v; struct { uint16_t tag,bits; uint32_t id; } e[5]; }
        acl={2,{{1,6,-1},{2,4,3333},{4,0,-1},{16,4,-1},{32,0,-1}}};
    const char *key="system.posix_acl_access";
    if(!geteuid()) {
        int plain=open("/tmp/ng-acl-fd",O_CREAT|O_RDWR,0600);
        if(plain<0 || fsetxattr(plain,key,&acl,sizeof(acl),0) ||
           fgetxattr(plain,key,&acl,sizeof(acl))!=sizeof(acl)) { perror("fd ACL"); return 1; }
        close(plain);
        mkdir("/tmp/ng-acld",0777);
        acl.e[0].bits=7; acl.e[1].bits=5; acl.e[3].bits=5;
        if(setxattr("/tmp/ng-acld","system.posix_acl_default",&acl,sizeof(acl),0)) {
            perror("default"); return 1;
        }
        if(mkdir("/tmp/ng-acld/sub",0777) && errno!=EEXIST) { perror("mkdir"); return 1; }
        int child=open("/tmp/ng-acld/sub/data",O_CREAT|O_RDWR,0666);
        if(child<0) { perror("child"); return 1; }
        close(child);
        acl.e[0].bits=6; acl.e[1].bits=4; acl.e[3].bits=4;
        int fd=open(path,O_CREAT|O_RDWR,0600);
        if(fd<0 || write(fd,"Y",1)!=1 || close(fd) || chown(path,1234,2345)
            || setxattr(path,key,&acl,sizeof(acl),0)
            || getxattr(path,key,&acl,sizeof(acl))!=sizeof(acl)) { perror("acl"); return 1; }
    }
    int r=open(path,O_RDONLY),w=open(path,O_WRONLY);
    printf("uid=%u read=%d write=%d\n",geteuid(),r,w);
    int child=open("/tmp/ng-acld/sub/data",O_RDONLY);
    printf("child=%d access=%d\n",child,access(path,R_OK));
    if ((child>=0)!=(r>=0) || (access(path,R_OK)==0)!=(r>=0)) return 2;
    return (r>=0)!=(geteuid()==0||geteuid()==3333) || (w>=0)!=(geteuid()==0);
#endif
}
