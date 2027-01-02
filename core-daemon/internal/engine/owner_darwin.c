//go:build darwin && cgo

#include <arpa/inet.h>
#include <libproc.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

struct client_tuple {
    int protocol;
    int ipv4;
    const unsigned char *source;
    uint16_t source_port;
    const unsigned char *destination;
    uint16_t destination_port;
};

static int matches_socket(const struct socket_fdinfo *socket, const struct client_tuple *client) {
    const struct socket_info *info = &socket->psi;
    if (info->soi_protocol != client->protocol || (socket->pfi.fi_status & PROC_FP_SHARED))
        return 0;

    const struct in_sockinfo *inet;
    if (client->protocol == IPPROTO_TCP && info->soi_kind == SOCKINFO_TCP) {
        inet = &info->soi_proto.pri_tcp.tcpsi_ini;
    } else if (client->protocol == IPPROTO_UDP && info->soi_kind == SOCKINFO_IN) {
        // Reusable UDP sockets can share even the same local port.
        if (info->soi_options & (SO_REUSEADDR | SO_REUSEPORT)) return 0;
        inet = &info->soi_proto.pri_in;
    } else {
        return 0;
    }
    if (!(inet->insi_vflag & (client->ipv4 ? INI_IPV4 : INI_IPV6)) ||
        ntohs(inet->insi_lport) != client->source_port) return 0;

    // The SDK stores IPv4 in the final four bytes of the address union.
    size_t offset = client->ipv4 ? 12 : 0;
    size_t size = 16 - offset;
    const unsigned char *local = inet->insi_laddr.ina_6.s6_addr + offset;
    const unsigned char *peer = inet->insi_faddr.ina_6.s6_addr + offset;
    if (memcmp(local, client->source + offset, size) != 0 &&
        !(client->protocol == IPPROTO_UDP && !memcmp(local, &in6addr_any, size))) return 0;
    if (client->protocol == IPPROTO_UDP && inet->insi_fport == 0)
        return !memcmp(peer, &in6addr_any, size); // unique, unconnected socket
    return ntohs(inet->insi_fport) == client->destination_port &&
           !memcmp(peer, client->destination + offset, size);
}

static int own_process(int pid) {
    struct proc_bsdshortinfo details;
    return proc_pidinfo(pid, PROC_PIDT_SHORTBSDINFO, 0, &details, sizeof(details)) == sizeof(details)
        && details.pbsi_uid == geteuid();
}

// Only retrieve a path after finding a matching live socket. Re-read the
// descriptor to reject closes, descriptor replacement, and PID reuse.
static int process_owns_socket(int pid, const struct client_tuple *client, char *path) {
    struct proc_fdinfo stack[256];
    struct proc_fdinfo *fds = stack;
    int size = sizeof(stack);
    int used = proc_pidinfo(pid, PROC_PIDLISTFDS, 0, stack, size);
    if (used >= size) {
        size = proc_pidinfo(pid, PROC_PIDLISTFDS, 0, NULL, 0);
        if (size <= 0) return 0;
        fds = malloc(size);
        if (!fds) return 0;
        used = proc_pidinfo(pid, PROC_PIDLISTFDS, 0, fds, size);
    }
    if (used > size) used = 0;
    int found = 0;
    for (int i = used / (int)sizeof(*fds) - 1; i >= 0; i--) {
        if (fds[i].proc_fdtype != PROX_FDTYPE_SOCKET) continue;
        int fd = fds[i].proc_fd;
        struct socket_fdinfo socket, verify;
        if (proc_pidfdinfo(pid, fd, PROC_PIDFDSOCKETINFO, &socket, sizeof(socket)) != sizeof(socket) ||
            !matches_socket(&socket, client)) continue;
        if (own_process(pid) && proc_pidpath(pid, path, PROC_PIDPATHINFO_MAXSIZE) > 0 && path[0] == '/' &&
            proc_pidfdinfo(pid, fd, PROC_PIDFDSOCKETINFO, &verify, sizeof(verify)) == sizeof(verify) &&
            socket.psi.soi_so == verify.psi.soi_so && matches_socket(&verify, client))
            found = 1;
        break;
    }
    if (fds != stack) free(fds);
    return found;
}

int hacbox_socket_owner(int protocol, int ipv4, const unsigned char *source,
                        uint16_t source_port, const unsigned char *destination,
                        uint16_t destination_port, const int *recent,
                        size_t recent_count, char *path) {
    struct client_tuple client = {protocol, ipv4, source, source_port, destination, destination_port};
    for (size_t i = 0; i < recent_count && recent[i] > 0; i++) {
        if (own_process(recent[i]) && process_owns_socket(recent[i], &client, path))
            return recent[i];
    }

    // No privilege escalation. Restrict the search to this desktop user's
    // processes. No descriptor contents, command lines or paths of unrelated
    // processes are read or retained.
    uid_t uid = geteuid();
    int size = proc_listpids(PROC_UID_ONLY, uid, NULL, 0);
    if (size <= 0) return 0;
    int *pids = malloc(size);
    if (!pids) return 0;
    int used = proc_listpids(PROC_UID_ONLY, uid, pids, size);
    if (used > size) used = 0;
    int owner = 0;
    for (int i = 0; i < used / (int)sizeof(*pids); i++) {
        if (pids[i] > 0 && process_owns_socket(pids[i], &client, path)) {
            owner = pids[i];
            break;
        }
    }
    free(pids);
    return owner;
}
