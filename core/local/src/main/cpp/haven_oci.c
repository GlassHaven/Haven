/* Static guest CLI client for Haven's daemonless OCI / Dockerfile / Compose bridge (#863).
 *
 * Bind-mounted inside PRoot and chroot-ng at /usr/local/bin/haven-docker and
 * /usr/local/bin/docker. Connects over AF_UNIX (/tmp/.haven-oci.sock or
 * $HAVEN_OCI_SOCK) to OciBridgeServer in Haven's process (verified via SO_PEERCRED),
 * transmits $HAVEN_DISTRO_ID, getcwd(), and argv[1..argc-1], and streams stdout/stderr
 * frames back to the guest terminal until MSG_EXIT arrives.
 */
#include <errno.h>
#include <limits.h>
#include <signal.h>
#include <stdint.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

#define DEFAULT_SOCK_PATH "/tmp/.haven-oci.sock"
#define MAX_FRAME_LEN (1024u * 1024u)

#define MSG_STDOUT 0x11
#define MSG_STDERR 0x12
#define MSG_EXIT   0x14

static int write_all(int fd, const void *buf, size_t len) {
    const uint8_t *p = (const uint8_t *)buf;
    while (len > 0) {
        ssize_t n = write(fd, p, len);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) return -1;
        p += (size_t)n;
        len -= (size_t)n;
    }
    return 0;
}

static int read_exact(int fd, void *buf, size_t len) {
    uint8_t *p = (uint8_t *)buf;
    while (len > 0) {
        ssize_t n = read(fd, p, len);
        if (n < 0) {
            if (errno == EINTR) continue;
            return -1;
        }
        if (n == 0) return 1; /* EOF */
        p += (size_t)n;
        len -= (size_t)n;
    }
    return 0;
}

static void put_u16_be(uint8_t *dst, uint16_t v) {
    dst[0] = (uint8_t)((v >> 8) & 0xffu);
    dst[1] = (uint8_t)(v & 0xffu);
}

static void put_u32_be(uint8_t *dst, uint32_t v) {
    dst[0] = (uint8_t)((v >> 24) & 0xffu);
    dst[1] = (uint8_t)((v >> 16) & 0xffu);
    dst[2] = (uint8_t)((v >> 8) & 0xffu);
    dst[3] = (uint8_t)(v & 0xffu);
}

static uint32_t get_u32_be(const uint8_t *src) {
    return ((uint32_t)src[0] << 24) |
           ((uint32_t)src[1] << 16) |
           ((uint32_t)src[2] << 8) |
           (uint32_t)src[3];
}

int main(int argc, char **argv) {
    signal(SIGPIPE, SIG_IGN);

    const char *sock_path = getenv("HAVEN_OCI_SOCK");
    if (sock_path == NULL || sock_path[0] == '\0') {
        sock_path = DEFAULT_SOCK_PATH;
    }
    const char *distro_id = getenv("HAVEN_DISTRO_ID");
    if (distro_id == NULL) {
        distro_id = "";
    }

    char cwd_buf[PATH_MAX];
    const char *cwd = getcwd(cwd_buf, sizeof(cwd_buf));
    if (cwd == NULL) {
        cwd = "/";
    }

    size_t distro_len = strlen(distro_id);
    size_t cwd_len = strlen(cwd);
    if (distro_len > 4096u || cwd_len > 65535u) {
        fprintf(stderr, "haven-docker: path or distro id exceeds maximum length\n");
        return 1;
    }

    /* If invoked via a symlink named `docker-compose`, prepend `compose` automatically. */
    const char *prog = argv[0] != NULL ? argv[0] : "docker";
    const char *base = strrchr(prog, '/');
    base = (base != NULL) ? (base + 1) : prog;
    int inject_compose = (strcmp(base, "docker-compose") == 0) ? 1 : 0;

    int user_argc = (argc > 1) ? (argc - 1) : 0;
    int total_argc = user_argc + inject_compose;
    if (total_argc > 512) {
        fprintf(stderr, "haven-docker: too many arguments (%d > 512)\n", total_argc);
        return 1;
    }

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof(addr));
    addr.sun_family = AF_UNIX;
    if (strlen(sock_path) >= sizeof(addr.sun_path)) {
        fprintf(stderr, "haven-docker: socket path too long: %s\n", sock_path);
        return 1;
    }
    strncpy(addr.sun_path, sock_path, sizeof(addr.sun_path) - 1);

    int sock = socket(AF_UNIX, SOCK_STREAM, 0);
    if (sock < 0) {
        fprintf(stderr, "haven-docker: socket() failed: %s\n", strerror(errno));
        return 1;
    }
    if (connect(sock, (const struct sockaddr *)&addr, sizeof(addr)) < 0) {
        fprintf(stderr, "haven-docker: could not connect to Haven OCI bridge (%s): %s\n",
                sock_path, strerror(errno));
        close(sock);
        return 1;
    }

    uint8_t hdr[7];
    hdr[0] = 'H';
    hdr[1] = 'O';
    hdr[2] = 'C';
    hdr[3] = 'I';
    hdr[4] = 1;
    put_u16_be(hdr + 5, (uint16_t)distro_len);
    if (write_all(sock, hdr, sizeof(hdr)) < 0 ||
        (distro_len > 0 && write_all(sock, distro_id, distro_len) < 0)) {
        fprintf(stderr, "haven-docker: failed to write request header\n");
        close(sock);
        return 1;
    }

    uint8_t u16buf[2];
    put_u16_be(u16buf, (uint16_t)cwd_len);
    if (write_all(sock, u16buf, 2) < 0 ||
        (cwd_len > 0 && write_all(sock, cwd, cwd_len) < 0)) {
        fprintf(stderr, "haven-docker: failed to write cwd\n");
        close(sock);
        return 1;
    }

    put_u16_be(u16buf, (uint16_t)total_argc);
    if (write_all(sock, u16buf, 2) < 0) {
        fprintf(stderr, "haven-docker: failed to write argc\n");
        close(sock);
        return 1;
    }

    if (inject_compose) {
        uint8_t lenbuf[4];
        put_u32_be(lenbuf, 7u);
        if (write_all(sock, lenbuf, 4) < 0 || write_all(sock, "compose", 7) < 0) {
            close(sock);
            return 1;
        }
    }

    for (int i = 1; i < argc; i++) {
        const char *a = argv[i] != NULL ? argv[i] : "";
        size_t alen = strlen(a);
        if (alen > 65535u) {
            fprintf(stderr, "haven-docker: argument %d exceeds 65535 bytes\n", i);
            close(sock);
            return 1;
        }
        uint8_t lenbuf[4];
        put_u32_be(lenbuf, (uint32_t)alen);
        if (write_all(sock, lenbuf, 4) < 0 || (alen > 0 && write_all(sock, a, alen) < 0)) {
            fprintf(stderr, "haven-docker: failed to write argument %d\n", i);
            close(sock);
            return 1;
        }
    }

    uint8_t *payload = NULL;
    size_t payload_cap = 0;
    int exit_code = 1;

    for (;;) {
        uint8_t fhdr[5];
        int rc = read_exact(sock, fhdr, sizeof(fhdr));
        if (rc != 0) break;
        uint8_t ftype = fhdr[0];
        uint32_t flen = get_u32_be(fhdr + 1);
        if (flen > MAX_FRAME_LEN) {
            fprintf(stderr, "haven-docker: frame size %u exceeds limit\n", flen);
            break;
        }
        if (flen > payload_cap) {
            uint8_t *next = (uint8_t *)realloc(payload, flen);
            if (next == NULL) {
                fprintf(stderr, "haven-docker: out of memory\n");
                break;
            }
            payload = next;
            payload_cap = flen;
        }
        if (flen > 0 && read_exact(sock, payload, flen) != 0) {
            break;
        }
        if (ftype == MSG_STDOUT) {
            if (flen > 0) (void)write_all(STDOUT_FILENO, payload, flen);
        } else if (ftype == MSG_STDERR) {
            if (flen > 0) (void)write_all(STDERR_FILENO, payload, flen);
        } else if (ftype == MSG_EXIT) {
            if (flen == 4u) {
                exit_code = (int)get_u32_be(payload);
            }
            break;
        }
    }

    free(payload);
    close(sock);
    return exit_code;
}
