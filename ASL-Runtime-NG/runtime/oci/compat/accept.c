#define _GNU_SOURCE
#include <sys/socket.h>

/* Android ARM64 exposes accept4. Zero flags preserve Linux accept semantics. */
int accept(int fd, struct sockaddr *address, socklen_t *length) {
    return accept4(fd, address, length, 0);
}
