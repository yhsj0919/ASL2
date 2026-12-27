#include <errno.h>
#include <fcntl.h>
#include <stdio.h>
#include <string.h>
#include <sys/mount.h>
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
static int propagation(int privileged) {
  if (!privileged) {
    CHECK(mount(NULL, "/source", NULL, MS_SHARED | MS_REC, NULL) < 0 &&
          errno == EPERM);
    puts("NO-MOUNT-OK");
    return 0;
  }
  CHECK(!mount(NULL, "/source", NULL, MS_SHARED | MS_REC, NULL));
  CHECK(!mount("/source", "/peer", NULL, MS_BIND | MS_REC, NULL));
  CHECK(!mount("/source", "/child", NULL, MS_BIND | MS_REC, NULL));
  CHECK(!mount(NULL, "/child", NULL, MS_SLAVE | MS_REC, NULL));
  CHECK(!access("/child/inner/pre", R_OK));
  CHECK(!access("/peer/inner/pre", R_OK));
  CHECK(!mount("/new", "/source/sub", NULL, MS_BIND, NULL));
  CHECK(!access("/peer/sub/marker", R_OK));
  CHECK(!access("/child/sub/marker", R_OK));
  CHECK(!umount2("/peer/sub", 0));
  CHECK(access("/source/sub/marker", F_OK) < 0 && errno == ENOENT);
  CHECK(access("/child/sub/marker", F_OK) < 0 && errno == ENOENT);
  CHECK(!mount("/new", "/child/sub", NULL, MS_BIND, NULL));
  CHECK(access("/source/sub/marker", F_OK) < 0 && errno == ENOENT);
  CHECK(!umount2("/child/sub", 0));
  CHECK(!mount(NULL, "/peer", NULL, MS_PRIVATE | MS_REC, NULL));
  CHECK(!mount("/new", "/source/sub", NULL, MS_BIND, NULL));
  CHECK(access("/peer/sub/marker", F_OK) < 0 && errno == ENOENT);
  CHECK(!access("/child/sub/marker", R_OK));
  CHECK(!umount2("/source/sub", 0));
  CHECK(!umount2("/peer", MNT_DETACH));
  CHECK(!umount2("/child", MNT_DETACH));
  puts("PROPAGATION-OK");
  return 0;
}
int main(int argc, char **argv) {
  if (argc == 2 && !strcmp(argv[1], "mount"))
    return propagation(1);
  if (argc == 2 && !strcmp(argv[1], "deny"))
    return propagation(0);
  int image = argc == 2 && !strncmp(argv[1], "image-", 6);
  int create = argc == 1 || !strcmp(argv[1], "image-new");
  const char *path = "/outer/mid/file", *key = "user.qa",
             *access = "system.posix_acl_access";
  unsigned acl[] = {2,    1 | (6 << 16),
                    ~0u,  2 | (4 << 16),
                    1234, 4,
                    ~0u,  16 | (4 << 16),
                    ~0u,  32,
                    ~0u};
  char buf[512], val[] = {0, 1, 2, 0, 3};
  int fd = open(path, create ? O_CREAT | O_RDWR : O_RDONLY, 0644);
  CHECK(fd >= 0);
  if (create) {
    CHECK(write(fd, "safe", 4) == 4);
    CHECK(!setxattr(path, key, val, sizeof val, XATTR_CREATE));
    CHECK(fsetxattr(fd, key, val, sizeof val, XATTR_CREATE) < 0 &&
          errno == EEXIST);
    CHECK(!setxattr(path, access, acl, sizeof acl, 0));
    CHECK(!setxattr("/outer/mid", "system.posix_acl_default", acl, sizeof acl,
                    0));
  }
  if (image &&
      (!strcmp(argv[1], "image-change") || !strcmp(argv[1], "image-final"))) {
    val[1] = 9;
    if (!strcmp(argv[1], "image-change"))
      CHECK(!setxattr(path, key, val, sizeof val, XATTR_REPLACE));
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
  if (!image)
    CHECK(setxattr("/outer/mid/inner", key, val, sizeof val, 0) < 0 &&
          errno == EROFS);
  if (create) {
    int child = open("/outer/mid/inherit", O_CREAT | O_RDWR, 0666);
    CHECK(child >= 0);
    CHECK(fgetxattr(child, access, buf, sizeof buf) == sizeof acl &&
          !memcmp(buf, acl, sizeof acl));
    close(child);
  }
  if (!create && strcmp(argv[1], "image-change")) {
    CHECK(read(fd, buf, 4) == 4 && !memcmp(buf, "safe", 4));
    CHECK(!fremovexattr(fd, key));
    CHECK(getxattr(path, key, NULL, 0) < 0 && errno == ENODATA);
    CHECK(!removexattr(path, access));
  }
  puts("ATTR-OK");
}
