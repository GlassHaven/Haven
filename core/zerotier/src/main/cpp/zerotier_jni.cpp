#include <jni.h>
#include <arpa/inet.h>
#include <algorithm>
#include <cstdio>
#include <cstring>
#include "ZeroTierSockets.h"
#include "World.hpp"

#define JNI_FN(name) Java_sh_haven_core_zerotier_JniZeroTier_##name

namespace {
void fail(JNIEnv* env, const char* message, const char* type = "java/io/IOException") {
    if (!env->ExceptionCheck()) env->ThrowNew(env->FindClass(type), message);
}

void socketError(JNIEnv* env, const char* operation, int result) {
    const int code = result == ZTS_ERR_SOCKET ? zts_errno : result;
    const char* reason = code == ZTS_ECONNREFUSED ? "connection refused" :
                         code == ZTS_ENETUNREACH ? "network unreachable" : "socket error";
    char message[128];
    std::snprintf(message, sizeof(message), "ZeroTier %s: %s (%d)", operation, reason, code);
    fail(env, message, code == ZTS_ETIMEDOUT ? "java/net/SocketTimeoutException" : "java/net/SocketException");
}

bool retryLater(int result) {
    return result == ZTS_ERR_SOCKET && zts_errno == ZTS_EWOULDBLOCK;
}

bool nonblocking(JNIEnv* env, int fd) {
    const int result = zts_bsd_fcntl(fd, ZTS_F_SETFL, ZTS_O_NONBLOCK);
    if (result == 0) return true;
    socketError(env, "nonblocking mode", result);
    zts_bsd_close(fd);
    return false;
}

// libzt's sockaddr layout is lwIP's, NOT the host OS's. inet_pton parses
// numeric addresses only; in particular this never asks Android's resolver.
struct Endpoint {
    zts_sockaddr_storage storage{};
    zts_socklen_t length = sizeof(storage);
    zts_sockaddr* addr() { return reinterpret_cast<zts_sockaddr*>(&storage); }

    bool parse(JNIEnv* env, jstring host, jint port, bool dualStack) {
        const char* text = env->GetStringUTFChars(host, nullptr);
        if (!text) return false;
        in_addr v4{};
        const bool ipv4 = inet_pton(AF_INET, text, &v4) == 1;
        bool ok = true;
        if (ipv4 && !dualStack) {
            auto* ep = reinterpret_cast<zts_sockaddr_in*>(&storage);
            ep->sin_len = length = sizeof(*ep);
            ep->sin_family = ZTS_AF_INET;
            ep->sin_port = htons(port);
            ep->sin_addr.s_addr = v4.s_addr;
        } else {
            auto* ep = reinterpret_cast<zts_sockaddr_in6*>(&storage);
            ep->sin6_len = length = sizeof(*ep);
            ep->sin6_family = ZTS_AF_INET6;
            ep->sin6_port = htons(port);
            if (ipv4) {
                auto* bytes = reinterpret_cast<unsigned char*>(&ep->sin6_addr);
                bytes[10] = bytes[11] = 0xff;
                std::memcpy(bytes + 12, &v4, sizeof(v4));
            } else {
                ok = inet_pton(AF_INET6, text, &ep->sin6_addr) == 1;
            }
        }
        env->ReleaseStringUTFChars(host, text);
        if (!ok) fail(env, "ZeroTier requires a literal IPv4 or IPv6 address", "java/net/UnknownHostException");
        return ok;
    }

    jobject result(JNIEnv* env, int value) const {
        char text[INET6_ADDRSTRLEN]{};
        int port;
        if (storage.ss_family == ZTS_AF_INET) {
            const auto* ep = reinterpret_cast<const zts_sockaddr_in*>(&storage);
            inet_ntop(AF_INET, &ep->sin_addr, text, sizeof(text));
            port = ntohs(ep->sin_port);
        } else {
            const auto* ep = reinterpret_cast<const zts_sockaddr_in6*>(&storage);
            in6_addr ip{};
            std::memcpy(&ip, &ep->sin6_addr, sizeof(ip));
            if (IN6_IS_ADDR_V4MAPPED(&ip)) inet_ntop(AF_INET, &ip.s6_addr[12], text, sizeof(text));
            else inet_ntop(AF_INET6, &ip, text, sizeof(text));
            port = ntohs(ep->sin6_port);
        }
        const auto cls = env->FindClass("sh/haven/core/zerotier/PeerResult");
        if (!cls) return nullptr;
        const auto ctor = env->GetMethodID(cls, "<init>", "(ILjava/lang/String;I)V");
        if (!ctor) return nullptr;
        return env->NewObject(cls, ctor, value, env->NewStringUTF(text), port);
    }
};

// Never pin the Java heap across lwIP calls. Bound stream copies independently
// of the caller's array size; UDP must keep even the largest packet intact.
constexpr int streamChunk = 16384;
constexpr int maxDatagram = 65535;
}

extern "C" {
JNIEXPORT void JNICALL JNI_FN(start)(JNIEnv* env, jobject, jstring path, jbyteArray planet) {
    const int len = env->GetArrayLength(planet);
    jbyte bytes[ZTS_STORE_DATA_LEN];
    if (len <= 0 || len > ZTS_STORE_DATA_LEN) return fail(env, "Invalid ZeroTier Planet size");
    env->GetByteArrayRegion(planet, 0, len, bytes);
    try {
        ZeroTier::World world;
        const ZeroTier::Buffer<ZT_WORLD_MAX_SERIALIZED_LENGTH> data(bytes, len);
        if (world.deserialize(data) != static_cast<unsigned>(len) || world.type() != ZeroTier::World::TYPE_PLANET ||
            world.id() == 0 || world.roots().empty()) return fail(env, "Invalid ZeroTier Planet");
        bool usable = false;
        for (const auto& root : world.roots()) {
            if (!root.identity.address().toInt()) return fail(env, "Missing ZeroTier root identity");
            for (const auto& ep : root.stableEndpoints) usable |= ep.port() != 0;
        }
        if (!usable) return fail(env, "ZeroTier Planet has no root endpoints");
    } catch (...) {
        return fail(env, "Malformed ZeroTier Planet");
    }
    const char* home = env->GetStringUTFChars(path, nullptr);
    if (!home) return;
    try {
        // Keep only the device identity. Neither a cached network nor the
        // built-in TCP relay should outlive a change of custom Planet.
        if (zts_init_from_storage(home) || zts_init_allow_roots_cache(0) || zts_init_allow_peer_cache(0) ||
            zts_init_allow_net_cache(0) || zts_init_allow_tcp_relay(0) || zts_init_allow_port_mapping(0) ||
            zts_init_set_roots(bytes, len) || zts_node_start()) fail(env, "Could not start ZeroTier node");
    } catch (...) {
        fail(env, "Could not initialize ZeroTier node");
    }
    env->ReleaseStringUTFChars(path, home);
}

JNIEXPORT void JNICALL JNI_FN(stop)(JNIEnv* env, jobject) {
    if (zts_node_stop()) fail(env, "Could not stop ZeroTier node");
}

JNIEXPORT jlong JNICALL JNI_FN(nodeId)(JNIEnv*, jobject) {
    return static_cast<jlong>(zts_node_get_id());
}

JNIEXPORT jboolean JNICALL JNI_FN(online)(JNIEnv*, jobject) { return zts_node_is_online() == 1; }

JNIEXPORT void JNICALL JNI_FN(join)(JNIEnv* env, jobject, jlong network) {
    if (zts_net_join(network)) fail(env, "ZeroTier join failed");
}

JNIEXPORT jint JNICALL JNI_FN(status)(JNIEnv*, jobject, jlong network) { return zts_net_get_status(network); }

JNIEXPORT jstring JNICALL JNI_FN(address)(JNIEnv* env, jobject, jlong network) {
    char text[ZTS_IP_MAX_STR_LEN]{};
    if (zts_net_transport_is_ready(network) != 1) return nullptr;
    for (int family : {ZTS_AF_INET, ZTS_AF_INET6}) {
        if (!zts_addr_get_str(network, family, text, sizeof(text))) return env->NewStringUTF(text);
    }
    return nullptr;
}

JNIEXPORT jint JNICALL JNI_FN(open)(JNIEnv* env, jobject, jboolean ipv6, jboolean datagram) {
    const int fd = zts_bsd_socket(ipv6 ? ZTS_AF_INET6 : ZTS_AF_INET, datagram ? ZTS_SOCK_DGRAM : ZTS_SOCK_STREAM, 0);
    if (fd < 0) socketError(env, "socket", fd);
    else if (!nonblocking(env, fd)) return -1;
    return fd;
}

JNIEXPORT jboolean JNICALL JNI_FN(connect)(JNIEnv* env, jobject, jint fd, jstring host, jint port) {
    Endpoint ep;
    if (!ep.parse(env, host, port, false)) return false;
    const int result = zts_bsd_connect(fd, ep.addr(), ep.length);
    if (result == 0) return true;
    if (result != ZTS_ERR_SOCKET || zts_errno != ZTS_EINPROGRESS) socketError(env, "connect", result);
    return false;
}

JNIEXPORT void JNICALL JNI_FN(finishConnect)(JNIEnv* env, jobject, jint fd) {
    const int err = zts_get_last_socket_error(fd);
    if (err) socketError(env, "connect", err);
}

JNIEXPORT void JNICALL JNI_FN(shutdownOutput)(JNIEnv* env, jobject, jint fd) {
    const int result = zts_bsd_shutdown(fd, ZTS_SHUT_WR);
    if (result < 0) socketError(env, "shutdown", result);
}

JNIEXPORT void JNICALL JNI_FN(bind)(JNIEnv* env, jobject, jint fd, jstring host, jint port, jboolean listen) {
    Endpoint ep;
    if (!ep.parse(env, host, port, false)) return;
    int result = zts_bsd_bind(fd, ep.addr(), ep.length);
    if (result != 0) return socketError(env, "bind", result);
    if (listen && (result = zts_bsd_listen(fd, 16)) != 0) socketError(env, "listen", result);
}

JNIEXPORT jobject JNICALL JNI_FN(accept)(JNIEnv* env, jobject, jint fd) {
    Endpoint peer;
    const int client = zts_bsd_accept(fd, peer.addr(), &peer.length);
    if (client < 0) {
        if (!retryLater(client)) socketError(env, "accept", client);
        return nullptr;
    }
    if (!nonblocking(env, client)) return nullptr;
    const auto result = peer.result(env, client);
    if (!result) zts_bsd_close(client);
    return result;
}

JNIEXPORT jboolean JNICALL JNI_FN(poll)(JNIEnv* env, jobject, jint fd, jboolean writing, jint timeout) {
    zts_pollfd event{fd, static_cast<short>(writing ? ZTS_POLLOUT : ZTS_POLLIN), 0};
    const int n = zts_bsd_poll(&event, 1, timeout);
    if (n < 0) socketError(env, "poll", n);
    else if (event.revents & ZTS_POLLNVAL) fail(env, "ZeroTier socket closed");
    return n > 0; // on POLLERR let the caller retrieve SO_ERROR or the I/O error
}

JNIEXPORT jint JNICALL JNI_FN(read)(JNIEnv* env, jobject, jint fd, jbyteArray buf, jint off, jint len) {
    jbyte bytes[streamChunk];
    const int n = zts_bsd_recv(fd, bytes, std::min(len, streamChunk), 0);
    if (n < 0 && !retryLater(n)) socketError(env, "read", n);
    if (n > 0) env->SetByteArrayRegion(buf, off, n, bytes);
    return n;
}

JNIEXPORT jint JNICALL JNI_FN(write)(JNIEnv* env, jobject, jint fd, jbyteArray buf, jint off, jint len) {
    jbyte bytes[streamChunk];
    const int chunk = std::min(len, streamChunk);
    env->GetByteArrayRegion(buf, off, chunk, bytes);
    if (env->ExceptionCheck()) return -1;
    const int n = zts_bsd_send(fd, bytes, chunk, 0);
    if (n < 0 && !retryLater(n)) socketError(env, "write", n);
    return n;
}

JNIEXPORT jint JNICALL JNI_FN(send)(JNIEnv* env, jobject, jint fd, jbyteArray buf, jstring host, jint port) {
    Endpoint ep;
    if (!ep.parse(env, host, port, true)) return -1;
    const int size = env->GetArrayLength(buf);
    if (size > maxDatagram) {
        fail(env, "ZeroTier datagram too large");
        return -1;
    }
    jbyte bytes[maxDatagram];
    env->GetByteArrayRegion(buf, 0, size, bytes);
    const int n = zts_bsd_sendto(fd, bytes, size, 0, ep.addr(), ep.length);
    if (n < 0 && !retryLater(n)) socketError(env, "sendto", n);
    return n;
}

JNIEXPORT jobject JNICALL JNI_FN(receive)(JNIEnv* env, jobject, jint fd, jbyteArray buf) {
    Endpoint peer;
    jbyte bytes[maxDatagram];
    const int n = zts_bsd_recvfrom(fd, bytes, std::min(env->GetArrayLength(buf), maxDatagram), 0, peer.addr(), &peer.length);
    if (n < 0) {
        if (!retryLater(n)) socketError(env, "recvfrom", n);
        return nullptr;
    }
    env->SetByteArrayRegion(buf, 0, n, bytes);
    return peer.result(env, n);
}

JNIEXPORT void JNICALL JNI_FN(close)(JNIEnv*, jobject, jint fd) { zts_bsd_close(fd); }
}
