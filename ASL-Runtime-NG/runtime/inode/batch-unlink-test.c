// Ordinary (non-supervised) counterpart of index-unlink-test.c.
// cc -O2 -Wall -Wextra -Werror batch-unlink-test.c -o batch-unlink-test
#define _GNU_SOURCE
#include <assert.h>
#include <sys/stat.h>
#include <sys/wait.h>
#include <unistd.h>

static unsigned reads;
static ssize_t counted(int d, const char *p, char *buf, size_t n) {
    ++reads;
    return readlinkat(d,p,buf,n);
}
// 让所有操作都落在同一时间戳内。跨进程别名保护必须依靠代际。
static int same_tick(int fd, struct stat *st) {
    int rc = fstat(fd, st);
    if (!rc) st->st_ctim = (struct timespec){0};
    return rc;
}
#define NG_STORE_FSTAT same_tick
#define readlinkat counted
#include "store.c"
#undef readlinkat
#undef NG_STORE_FSTAT

static int make_file(struct ng_store *s, const char *name) {
    int fd = ng_create(s,name,(struct ng_owner){1001,1001},0600,O_RDWR);
    assert(fd >= 0);
    return fd;
}

int main(void) {
    char tmp[] = "./ng-batch-XXXXXX";
    assert(mkdtemp(tmp));
    int root = open(tmp,O_DIRECTORY|O_RDONLY);
    struct ng_store s;
    assert(root >= 0 && !ng_init(&s,root));
    int data = make_file(&s,"base");
    assert(write(data,"X",1) == 1);
    assert(!ng_link(&s,"base","old-alias"));
    for (int i=0; i<400; ++i) {
        char name[32];
        snprintf(name,sizeof(name),"test%d",i);
        close(make_file(&s,name));
    }
    reads=0;
    for (int i=0; i<400; ++i) {
        char name[32];
        snprintf(name,sizeof(name),"test%d",i);
        assert(!ng_unlink(&s,name));
    }
    printf("400 unlinks readlinkat=%u\n",reads);
    assert(reads < 1200);
    char id[17], ch;
    assert(!ng_resolve(s.names,"base",id) && !ng_only_name(&ng_batch,id));
    assert(!ng_unlink(&s,"old-alias"));
    assert(!ng_resolve(s.names,"base",id) && ng_count(s.names,id)==1);
    assert(ng_only_name(&ng_batch,id));
    close(make_file(&s,"warm"));
    ng_batch.directory = 0;
    assert(!ng_unlink(&s,"warm"));
    assert(ng_only_name(&ng_batch,id));
    pid_t child=fork();
    if (!child) _exit(ng_link(&s,"base","child")!=0);
    int status;
    assert(child>0 && waitpid(child,&status,0)==child && status==0);
    int one=1;
    assert(!fsetxattr(data,count_key,&one,sizeof(one),0));
    assert(!ng_unlink(&s,"base"));
    int live=ng_open(&s,"child",O_RDONLY);
    assert(live>=0 && read(live,&ch,1)==1 && ch=='X');
    close(live);
    // Interruption between generation invalidation and a new alias.
    assert(!fremovexattr(s.names,alias_key));
    assert(!symlinkat(id,s.names,"recovered"));
    assert(!ng_unlink(&s,"child"));
    assert(ng_count(s.names,id)==1);
    assert(!ng_unlink(&s,"recovered"));
    assert(ng_count(s.names,id)==0 && pread(data,&ch,1,0)==1 && ch=='X');
    close(data);
    close(s.names);
    close(s.objects);
    assert(!unlinkat(root,"names",AT_REMOVEDIR));
    assert(!unlinkat(root,"objects",AT_REMOVEDIR));
    close(root);
    assert(!rmdir(tmp));

    // 人为构造四列分别碰撞的 ID，重复 ID 一律必须回退计数。
    // 列碰撞最多导致多一次扫描，不允许把真别名漏掉。
    memset(&ng_batch, 0, sizeof(ng_batch));
    ng_batch.ready = 1;
    const char *a = "0000000000000000", *b = "0004000400040004";
    const char *collision = "0004000000040000";
    ng_record_name(&ng_batch,a);
    ng_record_name(&ng_batch,b);
    assert(ng_only_name(&ng_batch,a) && ng_only_name(&ng_batch,b));
    ng_record_name(&ng_batch,a);
    ng_record_name(&ng_batch,b);
    assert(!ng_only_name(&ng_batch,a) && !ng_only_name(&ng_batch,b));
    assert(!ng_only_name(&ng_batch,collision));
    assert(ng_only_name(&ng_batch,"ffffffffffffffff"));
    puts("PASS repeated deletion, peer alias, interrupted alias, stale count, open fd");
    return 0;
}
