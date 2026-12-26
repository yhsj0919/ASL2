/* Minimal TCP adapter for the unmodified SQLite library. The wire format
 * allows a single UUID record, never arbitrary SQL. */
#define _GNU_SOURCE
#include <arpa/inet.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>
#include <unistd.h>
#include <sys/time.h>

typedef struct sqlite3 sqlite3;
extern int sqlite3_open(const char *,sqlite3 **);
extern const char *sqlite3_errmsg(sqlite3 *);
extern const char *sqlite3_libversion(void);
extern int sqlite3_exec(sqlite3 *,const char *,int (*)(void*,int,char**,char**),void *,char **);

static int row(void *result,int n,char **values,char **names) {
    (void)names;
    if(n!=1 || !values[0] || strlen(values[0])!=36) return 1;
    memcpy(result,values[0],37);
    return 0;
}
int main(void) {
    signal(SIGPIPE,SIG_IGN);
    sqlite3 *db=NULL;
    if(sqlite3_open("/store/records.sqlite",&db) ||
       sqlite3_exec(db,"CREATE TABLE IF NOT EXISTS records(id INTEGER PRIMARY KEY,value TEXT NOT NULL)",NULL,NULL,NULL)) {
        fprintf(stderr,"sqlite open: %s\n",sqlite3_errmsg(db));
        return 1;
    }
    int fd=socket(AF_INET,SOCK_STREAM,0),yes=1;
    struct sockaddr_in local={.sin_family=AF_INET,.sin_port=htons(19442)};
    setsockopt(fd,SOL_SOCKET,SO_REUSEADDR,&yes,sizeof(yes));
    if(bind(fd,(void*)&local,sizeof(local)) || listen(fd,8)) {perror("db socket");return 2;}
    fprintf(stderr,"SQLite %s listening\n",sqlite3_libversion());
    for(;;) {
        int c=accept4(fd,NULL,NULL,0);
        if(c<0){perror("accept");return 3;}
        struct timeval tv={3,0};
        setsockopt(c,SOL_SOCKET,SO_RCVTIMEO,&tv,sizeof(tv));
        char cmd[38]={0},sql[128],result[37]={0};
        ssize_t n=recv(c,cmd,37,MSG_WAITALL);
        if(n==37 && cmd[0]=='W' && strspn(cmd+1,"0123456789abcdef-")==36) {
            snprintf(sql,sizeof(sql),"INSERT OR REPLACE INTO records VALUES(1,'%s')",cmd+1);
            if(sqlite3_exec(db,sql,NULL,NULL,NULL)) fprintf(stderr,"write: %s\n",sqlite3_errmsg(db));
        }
        if(n==37 && !sqlite3_exec(db,"SELECT value FROM records WHERE id=1",row,result,NULL))
            if(write(c,result,strlen(result))!=(ssize_t)strlen(result)) perror("response");
        close(c);
    }
}
