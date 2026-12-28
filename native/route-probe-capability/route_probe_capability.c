#define _GNU_SOURCE
#include <jni.h>
#include <errno.h>
#include <sys/socket.h>
#include <unistd.h>
#include <netinet/in.h>
#include <netinet/ip.h>

JNIEXPORT jlongArray JNICALL
Java_com_novaping_app_RouteProbeCapabilityNative_nativeCheck(JNIEnv *env, jobject thiz) {
    (void) thiz;
    jlong values[4] = {0, 0, 0, 0};
    int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, IPPROTO_ICMP);
    if (fd < 0) {
        values[0] = -1;
        values[1] = (jlong) errno;
    } else {
        values[0] = 1;
        int enabled = 1;
        if (setsockopt(fd, IPPROTO_IP, IP_RECVERR, &enabled, sizeof(enabled)) == 0) {
            values[2] = 1;
        } else {
            values[2] = -1;
            values[3] = (jlong) errno;
        }
        close(fd);
    }
    jlongArray result = (*env)->NewLongArray(env, 4);
    if (result == NULL) return NULL;
    (*env)->SetLongArrayRegion(env, result, 0, 4, values);
    return result;
}
