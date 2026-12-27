#define _GNU_SOURCE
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
static int signal_file(const char *name) {
  int fd = open(name, O_WRONLY | O_CREAT | O_EXCL, 0644);
  return fd < 0 ? -1 : close(fd);
}
static int await_file(const char *name) {
  for (int i = 0; i < 300; i++) {
    if (!access(name, F_OK))
      return 0;
    usleep(50000);
  }
  fprintf(stderr, "timeout %s\n", name);
  return -1;
}
static int shared(int send) {
  CHECK(!mount(NULL, "/source", NULL, MS_SHARED, NULL));
  if (send) {
    CHECK(!await_file("/source/ready"));
    CHECK(!mount("/new", "/source/sub", NULL, MS_BIND, NULL));
    CHECK(!await_file("/source/seen"));
    CHECK(!umount2("/source/sub", 0));
    CHECK(!signal_file("/source/done"));
  } else {
    CHECK(!signal_file("/source/ready"));
    CHECK(!await_file("/source/sub/marker"));
    CHECK(!signal_file("/source/seen"));
    CHECK(!await_file("/source/done"));
    CHECK(access("/source/sub/marker", F_OK) < 0 && errno == ENOENT);
  }
  puts("SHARED-OK");
  return 0;
}
static int caps(int allow) {
  unsigned data[] = {0x02000001, 1024, 0, 0, 0}, copy[5];
  const char *key = "security.capability";
  int fd = open("/tmp/cap", O_CREAT | O_RDWR, 0700);
  CHECK(fd >= 0);
  if (allow) {
    CHECK(fsetxattr(fd, key, data, 19, 0) < 0 && errno == EINVAL);
    CHECK(!fsetxattr(fd, key, data, 20, 0));
    CHECK(fgetxattr(fd, key, copy, 20) == 20 && !memcmp(copy, data, 20));
    CHECK(!fremovexattr(fd, key));
    CHECK(fgetxattr(fd, key, copy, 20) < 0 && errno == ENODATA);
  } else
    CHECK(fsetxattr(fd, key, data, 20, 0) < 0 && errno == EPERM);
  puts("CAP-OK");
  return 0;
}
int main(int argc, char **argv) {
  if (argc == 2 && !strcmp(argv[1], "watch"))
    return shared(0);
  if (argc == 2 && !strcmp(argv[1], "send"))
    return shared(1);
  if (argc == 2 && !strcmp(argv[1], "allow"))
    return caps(1);
  if (argc == 2 && !strcmp(argv[1], "drop"))
    return caps(0);

  if (argc == 2 && !strcmp(argv[1], "mount"))
    return propagation(1);
  if (argc == 2 && !strcmp(argv[1], "deny"))
    return propagation(0);
  if (argc == 2 && !strcmp(argv[1], "named")) {
    CHECK(!setresgid(1234, 1234, 1234));
    CHECK(!setresuid(1234, 1234, 1234));
    int fd = open("/outer/mid/inherit", O_RDONLY);
    CHECK(fd >= 0);
    close(fd);
    CHECK(open("/outer/mid/inherit", O_WRONLY) < 0 && errno == EACCES);
    puts("ACL-NAMED-OK");
    return 0;
  }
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
  if (image && !create) {
    const char *cap = "security.capability";
    unsigned data[] = {0x02000001, 1024, 0, 0, 0};

    CHECK(getxattr("/outer/mid/inherit", cap, buf, sizeof(buf)) ==
              sizeof(data) &&
          !memcmp(data, buf, sizeof(data)));
  }
  if (!image)
    CHECK(setxattr("/outer/mid/inner", key, val, sizeof val, 0) < 0 &&
          errno == EROFS);
  if (create) {
    int child = open("/outer/mid/inherit", O_CREAT | O_RDWR, 0666);
    CHECK(child >= 0);
    CHECK(fgetxattr(child, access, buf, sizeof buf) == sizeof acl &&
          !memcmp(buf, acl, sizeof acl));
    if (image) {
      unsigned data[] = {0x02000001, 1024, 0, 0, 0};
      CHECK(!fsetxattr(child, "security.capability", data, sizeof(data), 0));
    }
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
