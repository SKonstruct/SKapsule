// Minimal "xdg-open" for the :game process: SK execs `xdg-open <url>`, Android has none, and a forked app process cannot reach the
// intent system (SELinux blocks exec of /system/bin/am). So this relays the URL over an abstract AF_UNIX socket to GameActivity,
// which fires ACTION_VIEW. Shipped as libxdgopen.so so it lands in nativeLibraryDir, the only app dir we may exec from; a PATH
// symlink named "xdg-open" points here (GameActivity). Exit 0 on delivery.
#include <stddef.h>
#include <string.h>
#include <sys/socket.h>
#include <sys/un.h>
#include <unistd.h>

// Must match the Kotlin LocalServerSocket name byte for byte. The leading NUL selects the abstract namespace: no filesystem entry,
// same-uid only.
#define SOCK_NAME "com.skarm.launcher.xdgopen"

static int write_all(int fd, const char *buf, size_t len) {
    size_t off = 0;
    while (off < len) {
        ssize_t n = write(fd, buf + off, len - off);
        if (n <= 0) return -1;
        off += (size_t)n;
    }
    return 0;
}

int main(int argc, char **argv) {
    if (argc < 2 || argv[1][0] == '\0') return 2;

    int fd = socket(AF_UNIX, SOCK_STREAM, 0);
    if (fd < 0) return 1;

    struct sockaddr_un addr;
    memset(&addr, 0, sizeof addr);
    addr.sun_family = AF_UNIX;
    size_t namelen = strlen(SOCK_NAME);
    if (namelen + 1 > sizeof addr.sun_path) { close(fd); return 1; }
    memcpy(addr.sun_path + 1, SOCK_NAME, namelen);  // sun_path[0] stays NUL
    socklen_t addrlen = (socklen_t)(offsetof(struct sockaddr_un, sun_path) + 1 + namelen);

    if (connect(fd, (struct sockaddr *)&addr, addrlen) < 0) { close(fd); return 1; }

    const char *url = argv[1];
    if (write_all(fd, url, strlen(url)) < 0 || write_all(fd, "\n", 1) < 0) {
        close(fd);
        return 1;
    }
    close(fd);
    return 0;
}
