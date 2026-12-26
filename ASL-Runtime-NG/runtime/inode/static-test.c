#define _GNU_SOURCE
#include <unistd.h>
#include <sys/stat.h>
#include <sys/syscall.h>
#include <fcntl.h>
#include <stdio.h>
#include <errno.h>
#include <stdlib.h>
#define CHECK(cond) do { if(!(cond)) { perror(#cond); return __LINE__; } } while(0)
int main(int argc,char **argv) {
    if (argc!=2) return 2;
    int uid=atoi(argv[1]);
    uid_t real,effective,saved;
    CHECK(!getresuid(&real,&effective,&saved) && real==uid && effective==uid && saved==uid);
    CHECK(getgroups(0,NULL)==0);
    CHECK(syscall(SYS_geteuid)==uid && syscall(SYS_getgid)==77);
    int d=syscall(SYS_openat,AT_FDCWD,"/tmp",O_RDONLY|O_DIRECTORY,0);
    CHECK(d>=0);
    int fd=syscall(SYS_openat,d,"ng-phase-data",O_RDONLY,0);
    if(uid==4444) {
        CHECK(fd==-1 && errno==EACCES);
        puts("PASS ACL deny");
        return 0;
    }
    CHECK(fd>=0);
    struct stat st,other;
    CHECK(!syscall(SYS_fstat,fd,&st) && st.st_uid==1234 && st.st_gid==2345);
    CHECK(!syscall(SYS_newfstatat,d,"ng-phase-data",&other,0) && other.st_ino==st.st_ino);
    struct statx sx;
    CHECK(!syscall(SYS_statx,d,"ng-phase-data",0,STATX_BASIC_STATS,&sx) && sx.stx_uid==1234);
    char acl[128];
    CHECK(syscall(SYS_fgetxattr,fd,"system.posix_acl_access",acl,sizeof(acl))==44);
    if(uid) {
        CHECK(syscall(SYS_openat,d,"ng-phase-data",O_WRONLY,0)==-1 && errno==EACCES);
        puts("PASS ACL read only, stat, dirfd, uid/gid");
        return 0;
    }
    char name[80],alias[80];
    snprintf(name,sizeof(name),"ng-link-%d",getpid());
    snprintf(alias,sizeof(alias),"ng-other-%d",getpid());
    int f=syscall(SYS_openat,d,name,O_CREAT|O_EXCL|O_RDWR,0600);
    CHECK(f>=0);
    CHECK(!syscall(SYS_linkat,d,name,d,alias,0));
    CHECK(!syscall(SYS_fstat,f,&st) && st.st_nlink==2);
    CHECK(write(f,"ok",2)==2);
    int b=syscall(SYS_openat,d,alias,O_RDONLY,0);
    CHECK(b>=0);
    CHECK(!syscall(SYS_unlinkat,d,name,0));
    CHECK(!syscall(SYS_fstat,b,&other) && other.st_ino==st.st_ino && other.st_nlink==1);
    char data[2];
    CHECK(read(b,data,2)==2 && data[0]=='o' && data[1]=='k');
    CHECK(!syscall(SYS_unlinkat,d,alias,0));
    puts("PASS absolute, dirfd, fstat/statx, ACL, link/write/unlink/read");
}
