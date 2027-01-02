//go:build cgo

#import "signing_darwin.h"
#import <xpc/xpc.h>
#include <unistd.h>

@interface HBTunClient : NSObject
@property(nonatomic, strong) xpc_connection_t connection;
@property(atomic) BOOL alive;
@property(nonatomic, copy) NSString *coreHash;
@property(nonatomic, copy) NSString *helperHash;
@end
@implementation HBTunClient
@end

static NSString *HBBundle(void) {
    NSString *dir = [NSBundle mainBundle].executablePath.stringByResolvingSymlinksInPath.stringByDeletingLastPathComponent;
    NSString *bundle = dir.stringByDeletingLastPathComponent.stringByDeletingLastPathComponent;
    if (![dir isEqualToString:[bundle stringByAppendingPathComponent:@"Contents/MacOS"]]) return nil;
    return bundle;
}

// Pin the installed service to the exact helper bundled with this core.
// These checks work with the local seals in an ordinary Apple Silicon build.
static NSString *bundleHash(NSString *bundle, NSString *name, NSString *identifier) {
    return HBFileHash([bundle stringByAppendingPathComponent:name], identifier, 0);
}

static NSString *coreHash(NSString *bundle) {
    NSString *hash = bundleHash(bundle, HB_TUN_CORE, HB_TUN_CORE_ID);
    return HBRunningMatches(HB_TUN_CORE_ID, hash) ? hash : nil;
}

// The connection has already authenticated the running processes. For periodic
// replacement checks, compare on-disk identities without hashing the entire
// core every 30 seconds. Never use this shortcut to approve a new executable.
static BOOL stillInstalled(NSString *path, NSString *pinnedHash) {
    SecStaticCodeRef code = NULL;
    NSURL *url = [NSURL fileURLWithPath:path];
    if (SecStaticCodeCreateWithPath((__bridge CFURLRef)url, kSecCSDefaultFlags, &code) != errSecSuccess) return NO;
    BOOL matches = [pinnedHash isEqualToString:HBCDHash(code)];
    CFRelease(code);
    return matches;
}

bool hb_tun_current(void *opaque) {
    @autoreleasepool {
        HBTunClient *client = (__bridge HBTunClient *)opaque;
        NSString *bundle = HBBundle();
        return bundle && stillInstalled([bundle stringByAppendingPathComponent:HB_TUN_CORE], client.coreHash) &&
            stillInstalled([bundle stringByAppendingPathComponent:HB_TUN_HELPER], client.helperHash);
    }
}

// Obtained directly from this process at approval time. The helper must not
// re-read its client policy from a replaceable application directory.
char *hb_tun_core_hash(void) {
    @autoreleasepool {
        if (geteuid() == 0 || getuid() != geteuid()) return NULL;
        NSString *bundle = HBBundle();
        if (![bundle.pathExtension isEqualToString:@"app"] ||
            !HBFileHash(bundle, HB_TUN_APP_ID, kSecCSCheckNestedCode) ||
            !bundleHash(bundle, HB_TUN_HELPER, HB_TUN_HELPER_ID)) return NULL;
        NSString *hash = coreHash(bundle);
        return hash ? strdup(hash.UTF8String) : NULL;
    }
}

void *hb_tun_connect(void) {
    @autoreleasepool {
        NSString *bundle = HBBundle();
        NSString *helperHash = bundleHash(bundle, HB_TUN_HELPER, HB_TUN_HELPER_ID);
        NSString *requirement = HBPeerRequirement(HB_TUN_HELPER_ID, helperHash);
        if (!requirement) return NULL;
        HBTunClient *client = [HBTunClient new];
        client.coreHash = coreHash(bundle);
        client.helperHash = helperHash;
        if (!client.coreHash) return NULL;
        xpc_connection_t peer = xpc_connection_create_mach_service(HB_TUN_LABEL, NULL, XPC_CONNECTION_MACH_SERVICE_PRIVILEGED);
        if (!peer) return NULL;
        if (xpc_connection_set_peer_code_signing_requirement(peer, requirement.UTF8String)) {
            xpc_connection_cancel(peer);
            return NULL;
        }
        client.connection = peer;
        client.alive = YES;
        __weak HBTunClient *weakClient = client;
        xpc_connection_set_event_handler(peer, ^(xpc_object_t event) {
            if (xpc_get_type(event) == XPC_TYPE_ERROR) weakClient.alive = NO;
        });
        xpc_connection_resume(peer);
        return (__bridge_retained void *)client;
    }
}

bool hb_tun_alive(void *opaque) {
    return ((__bridge HBTunClient *)opaque).alive;
}

char *hb_tun_call(void *opaque, int version, int op, const void *data, size_t length, int *fd) {
    @autoreleasepool {
        HBTunClient *client = (__bridge HBTunClient *)opaque;
        if (!client.alive) return strdup("network service disconnected");
        xpc_object_t request = xpc_dictionary_create_empty();
        xpc_dictionary_set_int64(request, "version", version);
        xpc_dictionary_set_int64(request, "operation", op);
        if (length) xpc_dictionary_set_data(request, "config", data, length);
        dispatch_semaphore_t done = dispatch_semaphore_create(0);
        __block xpc_object_t reply = nil;
        xpc_connection_send_message_with_reply(client.connection, request, NULL, ^(xpc_object_t result) {
            reply = result;
            dispatch_semaphore_signal(done);
        });
        if (dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC))) {
            client.alive = NO;
            return strdup("network service timed out");
        }
        if (xpc_get_type(reply) != XPC_TYPE_DICTIONARY || xpc_connection_get_euid(client.connection) != 0) {
            client.alive = NO;
            return strdup("network service connection or signature validation failed");
        }
        const char *error = xpc_dictionary_get_string(reply, "error");
        if (error) return strdup(error);
        if (xpc_dictionary_get_int64(reply, "version") != version ||
            xpc_dictionary_get_int64(reply, "operation") != op) return strdup("incompatible network service");
        if (fd) *fd = xpc_dictionary_dup_fd(reply, "tunnel");
        return NULL;
    }
}

void hb_tun_disconnect(void *opaque) {
    @autoreleasepool {
        HBTunClient *client = (__bridge_transfer HBTunClient *)opaque;
        xpc_connection_cancel(client.connection);
    }
}
