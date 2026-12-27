#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/stat.h>
#include <sys/xattr.h>
#include <unistd.h>
#define CHECK(x)                                                               \
  do {                                                                         \
    if (!(x)) {                                                                \
      perror(#x);                                                              \
      return 1;                                                                \
    }                                                                          \
  } while (0)
int main(int argc, char **argv) {
  const char *path = "/outer/mid/file", *key = "user.qa",
             *access = "system.posix_acl_access";
  unsigned acl[] = {2,    1 | (6 << 16),
                    ~0u,  2 | (4 << 16),
                    1234, 4,
                    ~0u,  16 | (4 << 16),
                    ~0u,  32,
                    ~0u};
  char buf[512], val[] = {0, 1, 2, 0, 3};
  int fd = open(path, argc == 1 ? O_CREAT | O_RDWR : O_RDONLY, 0644);
  CHECK(fd >= 0);
  if (argc == 1) {
    CHECK(write(fd, "safe", 4) == 4);
    CHECK(!setxattr(path, key, val, sizeof val, XATTR_CREATE));
    CHECK(fsetxattr(fd, key, val, sizeof val, XATTR_CREATE) < 0 &&
          errno == EEXIST);
    CHECK(!setxattr(path, access, acl, sizeof acl, 0));
    CHECK(!setxattr("/outer/mid", "system.posix_acl_default", acl, sizeof acl,
                    0));
  }
  CHECK(getxattr(path, key, NULL, 0) == sizeof val);
  CHECK(fgetxattr(fd, key, buf, 1) < 0 && errno == ERANGE);
  CHECK(fgetxattr(fd, key, buf, sizeof buf) == sizeof val &&
        !memcmp(buf, val, sizeof val));
  CHECK(lgetxattr(path, access, buf, sizeof buf) == sizeof acl &&
        !memcmp(buf, acl, sizeof acl));
  CHECK(getxattr("/outer/mid", "system.posix_acl_default", buf, sizeof buf) ==
            sizeof acl &&
        !memcmp(buf, acl, sizeof acl));
  int count = flistxattr(fd, buf, sizeof buf), seen = 0;
  CHECK(count > 0);
  for (int i = 0; i < count; i += strlen(buf + i) + 1) {
    CHECK(!strcmp(buf + i, key) || !strcmp(buf + i, access));
    seen++;
  }
  CHECK(seen == 2);
  CHECK(setxattr("/outer/mid/inner", key, val, sizeof val, 0) < 0 &&
        errno == EROFS);
  if (argc == 1) {
    int child = open("/outer/mid/inherit", O_CREAT | O_RDWR, 0666);
    CHECK(child >= 0);
    CHECK(fgetxattr(child, access, buf, sizeof buf) == sizeof acl &&
          !memcmp(buf, acl, sizeof acl));
    close(child);
  }
  if (argc > 1) {
    CHECK(read(fd, buf, 4) == 4 && !memcmp(buf, "safe", 4));
    CHECK(!fremovexattr(fd, key));
    CHECK(getxattr(path, key, NULL, 0) < 0 && errno == ENODATA);
    CHECK(!removexattr(path, access));
  }
  puts("ATTR-OK");
}
