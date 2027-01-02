// Exercise the same exact-code requirement in both directions on an anonymous
// XPC connection. No launchd registration, administrator rights or real TUN.
#import "../signing_darwin.h"
#import <xpc/xpc.h>

static BOOL roundTrip(NSString *requirement) {
    dispatch_queue_t queue = dispatch_queue_create("HacBox.test.peer", DISPATCH_QUEUE_SERIAL);
    xpc_connection_t listener = xpc_connection_create(NULL, queue);
    if (!listener) return NO;
    xpc_connection_set_event_handler(listener, ^(xpc_object_t event) {
        if (xpc_get_type(event) != XPC_TYPE_CONNECTION) return;
        xpc_connection_t peer = event;
        if (xpc_connection_set_peer_code_signing_requirement(peer, requirement.UTF8String)) {
            xpc_connection_cancel(peer);
            return;
        }
        xpc_connection_set_target_queue(peer, queue);
        xpc_connection_set_event_handler(peer, ^(xpc_object_t msg) {
            if (xpc_get_type(msg) != XPC_TYPE_DICTIONARY) return;
            xpc_object_t response = xpc_dictionary_create_reply(msg);
            if (!response) return;
            xpc_dictionary_set_bool(response, "accepted", true);
            xpc_connection_send_message(xpc_dictionary_get_remote_connection(msg), response);
        });
        xpc_connection_resume(peer);
    });
    xpc_connection_resume(listener);
    xpc_endpoint_t endpoint = xpc_endpoint_create(listener);
    xpc_connection_t client = xpc_connection_create_from_endpoint(endpoint);
    if (!client || xpc_connection_set_peer_code_signing_requirement(client, requirement.UTF8String)) return NO;
    xpc_connection_set_event_handler(client, ^(xpc_object_t event) {});
    xpc_connection_resume(client);
    dispatch_semaphore_t done = dispatch_semaphore_create(0);
    __block BOOL accepted = NO;
    xpc_connection_send_message_with_reply(client, xpc_dictionary_create_empty(), queue, ^(xpc_object_t reply) {
        accepted = xpc_get_type(reply) == XPC_TYPE_DICTIONARY && xpc_dictionary_get_bool(reply, "accepted");
        dispatch_semaphore_signal(done);
    });
    long timeout = dispatch_semaphore_wait(done, dispatch_time(DISPATCH_TIME_NOW, 5 * NSEC_PER_SEC));
    xpc_connection_cancel(client);
    xpc_connection_cancel(listener);
    return !timeout && accepted;
}

int main(void) {
    @autoreleasepool {
        NSString *path = NSBundle.mainBundle.executablePath;
        NSString *hash = HBFileHash(path, HB_TUN_CORE_ID, 0);
        NSString *wrong = @"0000000000000000000000000000000000000000";
        if (!HBRunningMatches(HB_TUN_CORE_ID, hash) || HBRunningMatches(HB_TUN_CORE_ID, wrong) ||
            HBRunningMatches(HB_TUN_HELPER_ID, hash) || HBFileHash(path, HB_TUN_HELPER_ID, 0)) {
            NSLog(@"local code identity check failed");
            return 1;
        }
        if (!roundTrip(HBPeerRequirement(HB_TUN_CORE_ID, hash))) {
            NSLog(@"XPC rejected the verified local executable");
            return 1;
        }
        return 0;
    }
}
