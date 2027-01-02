//go:build cgo

#import "../../internal/mactun/signing_darwin.h"
#import <SystemConfiguration/SystemConfiguration.h>
#import <xpc/xpc.h>
#include <arpa/inet.h>
#include <libproc.h>
#include <unistd.h>
#include "_cgo_export.h"

static xpc_connection_t listener;

// Only inspect the authenticated requester's own TCP listeners. Both the
// normal loopback bind and the optional "allow LAN" wildcard serve 127.0.0.1.
bool hb_network_owns_listener(int pid, uint16_t port) {
    if (pid <= 0 || port < 1024) return false;
    int size = proc_pidinfo(pid, PROC_PIDLISTFDS, 0, NULL, 0);
    if (size <= 0 || size > 8 * 1024 * 1024) return false;
    size += 32 * sizeof(struct proc_fdinfo);
    struct proc_fdinfo *fds = malloc(size);
    if (!fds) return false;
    int bytes = proc_pidinfo(pid, PROC_PIDLISTFDS, 0, fds, size);
    bool found = false;
    for (int i = 0; i < bytes / (int)sizeof(*fds); i++) {
        if (fds[i].proc_fdtype != PROX_FDTYPE_SOCKET) continue;
        struct socket_fdinfo fd;
        if (proc_pidfdinfo(pid, fds[i].proc_fd, PROC_PIDFDSOCKETINFO, &fd, sizeof(fd)) != sizeof(fd) ||
            fd.psi.soi_kind != SOCKINFO_TCP || fd.psi.soi_protocol != IPPROTO_TCP) continue;
        const struct tcp_sockinfo *tcp = &fd.psi.soi_proto.pri_tcp;
        const struct in_sockinfo *in = &tcp->tcpsi_ini;
        if (tcp->tcpsi_state != TSI_S_LISTEN || !(in->insi_vflag & INI_IPV4) ||
            ntohs(in->insi_lport) != port) continue;
        uint32_t addr = ntohl(in->insi_laddr.ina_46.i46a_addr4.s_addr);
        if (addr == INADDR_LOOPBACK || addr == INADDR_ANY) {
            found = true;
            break;
        }
    }
    free(fds);
    return found;
}

// launchd supplies a local identity approved by an administrator. Never look
// up a replacement core in a user-writable .app from this privileged process.
bool hb_console_user(unsigned int approvedUID) {
    uid_t uid = (uid_t)-1;
    CFStringRef user = SCDynamicStoreCopyConsoleUser(NULL, &uid, NULL);
    if (!user) return NO;
    CFRelease(user);
    return uid == approvedUID;
}

bool hb_tun_listen(int version, int release, int maxPayload, uid_t approvedUID, const char *coreHash) {
    @autoreleasepool {
        NSString *req = HBPeerRequirement(HB_TUN_CORE_ID, [NSString stringWithUTF8String:coreHash]);
        if (!req || approvedUID == 0 || approvedUID == (uid_t)-1) return false;
        dispatch_queue_t queue = dispatch_queue_create(HB_TUN_LABEL, DISPATCH_QUEUE_SERIAL);
        listener = xpc_connection_create_mach_service(HB_TUN_LABEL, queue, XPC_CONNECTION_MACH_SERVICE_LISTENER);
        if (!listener) return false;
        __block uint64_t nextPeer = 0;
        xpc_connection_set_event_handler(listener, ^(xpc_object_t incoming) {
            if (xpc_get_type(incoming) != XPC_TYPE_CONNECTION) return;
            xpc_connection_t peer = incoming;
            if (xpc_connection_set_peer_code_signing_requirement(peer, req.UTF8String)) {
                xpc_connection_cancel(peer);
                return;
            }
            uint64_t session = ++nextPeer;
            xpc_connection_set_target_queue(peer, queue);
            xpc_connection_set_event_handler(peer, ^(xpc_object_t msg) {
                @autoreleasepool {
                    int fd = -1;
                    if (xpc_get_type(msg) == XPC_TYPE_ERROR) {
                        free(hbTunRequest(session, 0, release, NULL, 0, &fd));
                        return;
                    }
                    if (xpc_get_type(msg) != XPC_TYPE_DICTIONARY) return;
                    xpc_object_t reply = xpc_dictionary_create_reply(msg);
                    if (!reply) return;
                    xpc_connection_t sender = xpc_dictionary_get_remote_connection(msg);
                    int64_t op = xpc_dictionary_get_int64(msg, "operation");
                    size_t length = 0;
                    const void *data = xpc_dictionary_get_data(msg, "config", &length);
                    if (xpc_connection_get_euid(sender) != approvedUID || !hb_console_user(approvedUID)) {
                        free(hbTunRequest(session, 0, release, NULL, 0, &fd));
                        xpc_dictionary_set_string(reply, "error", "HacBox network service requires the active console user");
                    } else if (op <= 0 || op > INT_MAX || length > (size_t)maxPayload ||
                               xpc_dictionary_get_int64(msg, "version") != version) {
                        xpc_dictionary_set_string(reply, "error", "incompatible network service request");
                    } else {
                        char *error = hbTunRequest(session, xpc_connection_get_pid(sender), (int)op, (void *)data, (int)length, &fd);
                        if (error) {
                            xpc_dictionary_set_string(reply, "error", error);
                            free(error);
                        } else {
                            xpc_dictionary_set_int64(reply, "version", version);
                            xpc_dictionary_set_int64(reply, "operation", op);
                            if (fd >= 0) xpc_dictionary_set_fd(reply, "tunnel", fd);
                        }
                    }
                    xpc_connection_send_message(sender, reply);
                }
            });
            xpc_connection_resume(peer);
        });
        xpc_connection_resume(listener);
        return true;
    }
}
