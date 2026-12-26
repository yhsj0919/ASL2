/* NG accelerometer transport client. Build with a Linux C compiler. */
#include <stddef.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/time.h>
#include <sys/un.h>
#include <unistd.h>

int main(void)
{
    const char *name = getenv("NG_ACCEL_SOCKET");
    struct sockaddr_un address = { .sun_family = AF_UNIX };
    if (!name || !*name || strlen(name) >= sizeof(address.sun_path)) {
        fputs("NG_ACCEL_SOCKET is missing or invalid\n", stderr);
        return 1;
    }
    memcpy(address.sun_path + 1, name, strlen(name));
    int fd = socket(AF_UNIX, SOCK_STREAM | SOCK_CLOEXEC, 0);
    struct timeval timeout = { .tv_sec = 2 };
    if (fd < 0 || setsockopt(fd, SOL_SOCKET, SO_RCVTIMEO, &timeout, sizeof(timeout)) < 0
            || connect(fd, (struct sockaddr *)&address,
                       offsetof(struct sockaddr_un, sun_path) + 1 + strlen(name)) < 0) {
        perror("NG accelerometer");
        return 1;
    }
    FILE *connection = fdopen(fd, "r");
    if (!connection) {
        close(fd);
        return 1;
    }
    char line[192];
    int result = 0;
    for (int command; (command = getchar()) != EOF;) {
        if (command != 'R' && command != 'S') continue;
        char request = (char)command;
        if (send(fd, &request, 1, MSG_NOSIGNAL) != 1 || !fgets(line, sizeof(line), connection)) {
            fputs("NG accelerometer connection closed\n", stderr);
            result = 1;
            break;
        }
        fputs(line, stdout);
        fflush(stdout);
        if (strncmp(line, "ERR ", 4) == 0) break;
    }
    fclose(connection);
    return result;
}
