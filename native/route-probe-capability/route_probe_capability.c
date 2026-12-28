#define _GNU_SOURCE
#include <jni.h>
#include <errno.h>
#include <poll.h>
#include <stdint.h>
#include <string.h>
#include <time.h>
#include <unistd.h>
#include <arpa/inet.h>
#include <netinet/in.h>
#include <netinet/ip.h>
#include <netinet/ip_icmp.h>
#include <linux/errqueue.h>
#include <sys/socket.h>

enum { RESULT_LOCAL_ERROR = -1, RESULT_NO_RESPONSE = 0, RESULT_TIME_EXCEEDED = 1,
       RESULT_DEST_UNREACHABLE = 2, RESULT_ECHO_REPLY = 3 };

static int64_t monotonic_ms(void) {
    struct timespec ts;
    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) return -1;
    return (int64_t)ts.tv_sec * 1000 + ts.tv_nsec / 1000000;
}

JNIEXPORT jlongArray JNICALL
Java_com_novaping_app_RouteProbeCapabilityNative_nativeProbe(
        JNIEnv *env, jobject thiz, jint ttl) {
    (void)thiz;
    jlong out[5] = { RESULT_LOCAL_ERROR, 0, 0, 0, 0 };
    if (ttl < 1 || ttl > 3) { out[1] = EINVAL; goto done; }
    int fd = socket(AF_INET, SOCK_DGRAM | SOCK_CLOEXEC, IPPROTO_ICMP);
    if (fd < 0) { out[1] = errno; goto done; }
    int enabled = 1;
    if (setsockopt(fd, IPPROTO_IP, IP_RECVERR, &enabled, sizeof(enabled)) != 0) {
        out[1] = errno; close(fd); goto done;
    }
    if (setsockopt(fd, IPPROTO_IP, IP_TTL, &ttl, sizeof(ttl)) != 0) {
        out[1] = errno; close(fd); goto done;
    }
    struct sockaddr_in dst;
    memset(&dst, 0, sizeof(dst));
    dst.sin_family = AF_INET;
    if (inet_pton(AF_INET, "1.1.1.1", &dst.sin_addr) != 1) {
        out[1] = EINVAL; close(fd); goto done;
    }
    static const uint8_t payload[8] = { 'N','O','V','A','P','R','B','1' };
    int64_t started = monotonic_ms();
    if (started < 0) { out[1] = errno ? errno : EIO; close(fd); goto done; }
    ssize_t sent = sendto(fd, payload, sizeof(payload), 0,
                          (struct sockaddr *)&dst, sizeof(dst));
    if (sent != (ssize_t)sizeof(payload)) {
        out[1] = sent < 0 ? errno : EIO; close(fd); goto done;
    }
    const int64_t deadline = started + 1000;
    struct pollfd pfd = { .fd = fd, .events = POLLERR | POLLIN };
    int pr;
    do {
        int64_t now = monotonic_ms();
        int remaining = (now < 0 || now >= deadline) ? 0 : (int)(deadline - now);
        pr = poll(&pfd, 1, remaining);
    } while (pr < 0 && errno == EINTR && monotonic_ms() < deadline);
    if (pr == 0) {
        out[0] = RESULT_NO_RESPONSE;
    } else if (pr < 0) {
        out[1] = errno;
    } else {
        int handled = 0;
        if (pfd.revents & POLLERR) {
            char data[256], control[512];
            struct sockaddr_in name;
            struct iovec iov = { .iov_base = data, .iov_len = sizeof(data) };
            struct msghdr msg;
            memset(&msg, 0, sizeof(msg));
            memset(&name, 0, sizeof(name));
            msg.msg_name = &name; msg.msg_namelen = sizeof(name);
            msg.msg_iov = &iov; msg.msg_iovlen = 1;
            msg.msg_control = control; msg.msg_controllen = sizeof(control);
            ssize_t n = recvmsg(fd, &msg, MSG_ERRQUEUE | MSG_DONTWAIT);
            if (n >= 0 && !(msg.msg_flags & MSG_CTRUNC)) {
                for (struct cmsghdr *cm = CMSG_FIRSTHDR(&msg); cm; cm = CMSG_NXTHDR(&msg, cm)) {
                    if (cm->cmsg_level == IPPROTO_IP && cm->cmsg_type == IP_RECVERR &&
                        cm->cmsg_len >= CMSG_LEN(sizeof(struct sock_extended_err))) {
                        struct sock_extended_err *ee = (struct sock_extended_err *)CMSG_DATA(cm);
                        if (ee->ee_origin == SO_EE_ORIGIN_ICMP) {
                            if (ee->ee_type == ICMP_TIME_EXCEEDED) out[0] = RESULT_TIME_EXCEEDED;
                            else if (ee->ee_type == ICMP_DEST_UNREACH) out[0] = RESULT_DEST_UNREACHABLE;
                            else { out[0] = RESULT_LOCAL_ERROR; out[1] = EPROTO; }
                            struct sockaddr_in *off = (struct sockaddr_in *)SO_EE_OFFENDER(ee);
                            if (off && off->sin_family == AF_INET) out[3] = ntohl(off->sin_addr.s_addr);
                            handled = 1; break;
                        }
                    }
                }
            }
        }
        if (!handled && (pfd.revents & POLLIN)) {
            uint8_t payload_reply[256];
            struct sockaddr_in peer;
            socklen_t plen = sizeof(peer);
            ssize_t n = recvfrom(fd, payload_reply, sizeof(payload_reply), MSG_DONTWAIT,
                                 (struct sockaddr *)&peer, &plen);
            /* Linux ping datagram sockets deliver the echo payload, not the ICMP header. */
            if (n >= 0) {
                out[0] = RESULT_ECHO_REPLY;
                if (peer.sin_family == AF_INET) out[3] = ntohl(peer.sin_addr.s_addr);
            } else {
                out[0] = RESULT_LOCAL_ERROR;
                out[1] = errno;
            }
            handled = 1;
        }
        if (!handled) out[0] = RESULT_NO_RESPONSE;
    }
    {
        int64_t ended = monotonic_ms();
        if (ended >= started) out[2] = ended - started;
    }
    close(fd);
done:
    {
        jlongArray result = (*env)->NewLongArray(env, 5);
        if (result == NULL) return NULL;
        (*env)->SetLongArrayRegion(env, result, 0, 5, out);
        return result;
    }
}
