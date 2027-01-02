//go:build cgo

#import <Foundation/Foundation.h>
#import <SystemConfiguration/SystemConfiguration.h>
#include <arpa/inet.h>
#include <net/if.h>
#include <net/if_utun.h>
#include <netinet6/in6_var.h>
#include <sys/ioctl.h>
#include <sys/kern_control.h>
#include <sys/sys_domain.h>
#include <unistd.h>

static int configure4(const char *name, int mtu) {
    int sock = socket(AF_INET, SOCK_DGRAM, 0);
    if (sock < 0) return errno;
    struct ifreq request = {0};
    strlcpy(request.ifr_name, name, IFNAMSIZ);
    request.ifr_mtu = mtu;
    int err = 0;
    if (ioctl(sock, SIOCSIFMTU, &request) < 0) {
        err = errno;
    } else {
        struct ifaliasreq alias = {0};
        strlcpy(alias.ifra_name, name, IFNAMSIZ);
        struct sockaddr_in addr = {.sin_len = sizeof(addr), .sin_family = AF_INET};
        inet_pton(AF_INET, "172.19.0.1", &addr.sin_addr);
        memcpy(&alias.ifra_addr, &addr, sizeof(addr));
        memcpy(&alias.ifra_broadaddr, &addr, sizeof(addr));
        inet_pton(AF_INET, "255.255.255.252", &addr.sin_addr);
        memcpy(&alias.ifra_mask, &addr, sizeof(addr));
        if (ioctl(sock, SIOCAIFADDR, &alias) < 0) err = errno;
    }
    close(sock);
    return err;
}

static int configure6(const char *name) {
    int sock = socket(AF_INET6, SOCK_DGRAM, 0);
    if (sock < 0) return errno;
    struct in6_aliasreq alias = {0};
    strlcpy(alias.ifra_name, name, IFNAMSIZ);
    alias.ifra_addr.sin6_family = AF_INET6;
    alias.ifra_addr.sin6_len = sizeof(alias.ifra_addr);
    inet_pton(AF_INET6, "fdfe:dcba:9877::1", &alias.ifra_addr.sin6_addr);
    alias.ifra_prefixmask = alias.ifra_addr;
    inet_pton(AF_INET6, "ffff:ffff:ffff:ffff:ffff:ffff:ffff:fffc", &alias.ifra_prefixmask.sin6_addr);
    alias.ifra_flags = IN6_IFF_NODAD;
    alias.ifra_lifetime.ia6t_vltime = UINT32_MAX;
    alias.ifra_lifetime.ia6t_pltime = UINT32_MAX;
    int err = ioctl(sock, SIOCAIFADDR_IN6, &alias) < 0 ? errno : 0;
    close(sock);
    return err;
}

int hb_open_device(int mtu, bool ipv6, int *out, int *index) {
    if (mtu < 1280 || mtu > 9000) return EINVAL;
    int fd = socket(AF_SYSTEM, SOCK_DGRAM, SYSPROTO_CONTROL);
    if (fd < 0) return errno;
    struct ctl_info ctl = {0};
    strlcpy(ctl.ctl_name, UTUN_CONTROL_NAME, sizeof(ctl.ctl_name));
    int err = 0;
    if (ioctl(fd, CTLIOCGINFO, &ctl) < 0) {
        err = errno;
    } else {
        // A zero unit asks the kernel for a new, unused utun. The core
        // cannot nominate some other interface to reconfigure.
        struct sockaddr_ctl address = {
            .sc_len = sizeof(address), .sc_family = AF_SYSTEM,
            .ss_sysaddr = AF_SYS_CONTROL, .sc_id = ctl.ctl_id,
        };
        char name[IFNAMSIZ] = {0};
        socklen_t length = sizeof(name);
        if (connect(fd, (struct sockaddr *)&address, sizeof(address)) < 0 ||
            getsockopt(fd, SYSPROTO_CONTROL, UTUN_OPT_IFNAME, name, &length) < 0) {
            err = errno;
        } else if (strncmp(name, "utun", 4) || !(*index = (int)if_nametoindex(name))) {
            err = ENODEV;
        } else {
            err = configure4(name, mtu);
            if (!err && ipv6) err = configure6(name);
            int pending = 512 * 1024 / mtu + 1;
            if (!err && setsockopt(fd, SYSPROTO_CONTROL, UTUN_OPT_MAX_PENDING_PACKETS, &pending, sizeof(pending)) < 0) err = errno;
        }
    }
    if (err) close(fd);
    else *out = fd;
    return err;
}

// A paused core can retain its duplicate descriptor indefinitely. Resolve
// the name from our live control socket, never from an XPC request.
int hb_deactivate_device(int fd, int index, bool ipv6) {
    char name[IFNAMSIZ] = {0};
    socklen_t length = sizeof(name);
    if (getsockopt(fd, SYSPROTO_CONTROL, UTUN_OPT_IFNAME, name, &length) < 0) return errno;
    if (strncmp(name, "utun", 4) || if_nametoindex(name) != (unsigned)index) return ENODEV;
    int err = 0;
    int sock = socket(AF_INET, SOCK_DGRAM, 0);
    if (sock < 0) {
        err = errno;
    } else {
        struct ifreq req = {0};
        strlcpy(req.ifr_name, name, IFNAMSIZ);
        if (ioctl(sock, SIOCGIFFLAGS, &req) < 0) {
            err = errno;
        } else {
            req.ifr_flags &= ~IFF_UP;
            if (ioctl(sock, SIOCSIFFLAGS, &req) < 0) err = errno;
        }
        struct sockaddr_in addr = {.sin_len = sizeof(addr), .sin_family = AF_INET};
        inet_pton(AF_INET, "172.19.0.1", &addr.sin_addr);
        memcpy(&req.ifr_addr, &addr, sizeof(addr));
        if (ioctl(sock, SIOCDIFADDR, &req) < 0 && errno != EADDRNOTAVAIL && !err) err = errno;
        close(sock);
    }
    if (ipv6) {
        int sock6 = socket(AF_INET6, SOCK_DGRAM, 0);
        if (sock6 < 0) return err ?: errno;
        struct in6_ifreq req6 = {0};
        strlcpy(req6.ifr_name, name, IFNAMSIZ);
        req6.ifr_addr.sin6_family = AF_INET6;
        req6.ifr_addr.sin6_len = sizeof(req6.ifr_addr);
        inet_pton(AF_INET6, "fdfe:dcba:9877::1", &req6.ifr_addr.sin6_addr);
        if (ioctl(sock6, SIOCDIFADDR_IN6, &req6) < 0 && errno != EADDRNOTAVAIL && !err) err = errno;
        close(sock6);
    }
    return err;
}

static CFStringRef const dnsKey = CFSTR("State:/Network/Service/com.hacrubin.hacbox.tun/DNS");

static NSDictionary *tunnelResolver(bool ipv6) {
    NSArray *servers = ipv6 ? @[@"172.19.0.2", @"fdfe:dcba:9877::2"] : @[@"172.19.0.2"];
    return @{
        (__bridge NSString *)kSCPropNetDNSServerAddresses: servers,
        (__bridge NSString *)kSCPropNetDNSSupplementalMatchDomains: @[@""],
        (__bridge NSString *)kSCPropNetDNSSupplementalMatchOrders: @[@1],
        (__bridge NSString *)kSCPropNetDNSSearchOrder: @1
    };
}

void *hb_publish_dns(bool ipv6) {
    @autoreleasepool {
        SCDynamicStoreRef store = SCDynamicStoreCreate(NULL, CFSTR("HacBox TUN"), NULL, NULL);
        if (!store) return NULL;
        if (!SCDynamicStoreAddTemporaryValue(store, dnsKey, (__bridge CFDictionaryRef)tunnelResolver(ipv6))) {
            CFRelease(store);
            return NULL;
        }
        return (void *)store;
    }
}

bool hb_check_dns(void *store, bool ipv6) {
    @autoreleasepool {
        CFPropertyListRef current = SCDynamicStoreCopyValue((SCDynamicStoreRef)store, dnsKey);
        if (!current) return false;
        bool valid = CFEqual(current, (__bridge CFDictionaryRef)tunnelResolver(ipv6));
        CFRelease(current);
        return valid;
    }
}

void hb_release_dns(void *store) {
    // The key is removed only if this session still owns it. configd also
    // performs that cleanup if the helper is killed or crashes.
    CFRelease((SCDynamicStoreRef)store);
}
