#include <errno.h>
#include <fcntl.h>
#include <jni.h>
#include <stdint.h>
#include <sys/stat.h>

static struct timespec timestamp(jlong nanos) {
    if (nanos == INT64_MIN) return (struct timespec){.tv_nsec = UTIME_OMIT};
    struct timespec value = {.tv_sec = nanos / 1000000000, .tv_nsec = nanos % 1000000000};
    if (value.tv_nsec < 0) {
        --value.tv_sec;
        value.tv_nsec += 1000000000;
    }
    return value;
}

JNIEXPORT jint JNICALL Java_dev_asl_ng_runtime_UbuntuBackupArchive_setLinkTimes(
        JNIEnv *env, jclass type, jbyteArray path, jlong accessed, jlong modified) {
    (void)type;
    jbyte *name = (*env)->GetByteArrayElements(env, path, 0);
    if (!name) return ENOMEM;
    const struct timespec times[] = {timestamp(accessed), timestamp(modified)};
    int result = utimensat(AT_FDCWD, (const char *)name, times, AT_SYMLINK_NOFOLLOW) == 0 ? 0 : errno;
    (*env)->ReleaseByteArrayElements(env, path, name, JNI_ABORT);
    return result;
}
