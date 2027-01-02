//go:build darwin && cgo

#import <Foundation/Foundation.h>
#import <Security/Authorization.h>
#import <SystemConfiguration/SystemConfiguration.h>
#include <string.h>
#include <unistd.h>

// Neither the on-disk journal nor the Go bridge should see credentials,
// PAC contents, scoped configuration, or any unrelated preference keys.
static NSArray *managedKeys(void) {
    return @[@"HTTPEnable", @"HTTPProxy", @"HTTPPort",
             @"HTTPSEnable", @"HTTPSProxy", @"HTTPSPort",
             @"SOCKSEnable", @"SOCKSProxy", @"SOCKSPort",
             @"ProxyAutoConfigEnable", @"ProxyAutoDiscoveryEnable",
             @"ExceptionsList", @"ExcludeSimpleHostnames"];
}

static NSDictionary *project(NSDictionary *config) {
    NSMutableDictionary *result = [NSMutableDictionary dictionary];
    for (NSString *key in managedKeys()) {
        if (config[key]) result[key] = config[key];
    }
    return result;
}

static char *encode(NSDictionary *dict) {
    NSData *data = [NSJSONSerialization dataWithJSONObject:dict options:0 error:NULL];
    return data ? strndup(data.bytes, data.length) : NULL;
}

// Include inactive services when reading, so switching Network Location or
// disabling Wi-Fi does not strand a proxy on the previous service.
char *hacbox_read_proxies(int effective) {
    @autoreleasepool {
        if (effective) {
            CFDictionaryRef live = SCDynamicStoreCopyProxies(NULL);
            if (!live) return NULL;
            char *json = encode(project((NSDictionary *)live));
            CFRelease(live);
            return json;
        }

        SCPreferencesRef prefs = SCPreferencesCreate(NULL, CFSTR("HacBox"), NULL);
        if (!prefs) return NULL;
        SCNetworkSetRef current = SCNetworkSetCopyCurrent(prefs);
        CFArrayRef members = current ? SCNetworkSetCopyServices(current) : NULL;
        CFArrayRef services = SCNetworkServiceCopyAll(prefs);
        NSMutableSet *enabledIDs = [NSMutableSet set];
        for (id item in (NSArray *)members) {
            SCNetworkServiceRef service = (SCNetworkServiceRef)item;
            if (SCNetworkServiceGetEnabled(service))
                [enabledIDs addObject:(NSString *)SCNetworkServiceGetServiceID(service)];
        }
        NSMutableDictionary *result = [NSMutableDictionary dictionary];
        for (id item in (NSArray *)services) {
            SCNetworkServiceRef service = (SCNetworkServiceRef)item;
            SCNetworkProtocolRef proxy = SCNetworkServiceCopyProtocol(service, kSCNetworkProtocolTypeProxies);
            if (!proxy) continue;
            NSString *key = (NSString *)SCNetworkServiceGetServiceID(service);
            BOOL enabled = [enabledIDs containsObject:key] && SCNetworkProtocolGetEnabled(proxy);
            result[key] = @{@"enabled": @(enabled),
                            @"proxy": project((NSDictionary *)SCNetworkProtocolGetConfiguration(proxy))};
            CFRelease(proxy);
        }
        char *json = services ? encode(result) : NULL;
        if (services) CFRelease(services);
        if (members) CFRelease(members);
        if (current) CFRelease(current);
        CFRelease(prefs);
        return json;
    }
}

// Only edit the supplied preferences session. The caller owns the lock and
// decides whether to commit the complete batch.
static int stageChanges(SCPreferencesRef prefs, NSDictionary *changes) {
    for (NSString *key in changes) {
        SCNetworkServiceRef service = SCNetworkServiceCopy(prefs, (CFStringRef)key);
        if (!service) return 1;
        SCNetworkProtocolRef proxy = SCNetworkServiceCopyProtocol(service, kSCNetworkProtocolTypeProxies);
        CFRelease(service);
        if (!proxy) return 1;
        NSDictionary *live = (NSDictionary *)SCNetworkProtocolGetConfiguration(proxy);
        NSDictionary *change = changes[key];
        if (![project(live) isEqual:change[@"from"]]) {
            CFRelease(proxy);
            return 1; // changed since the snapshot, discard the whole uncommitted batch
        }
        NSMutableDictionary *updated = [NSMutableDictionary dictionaryWithDictionary:live ?: @{}];
        NSDictionary *to = change[@"to"];
        for (NSString *field in managedKeys()) {
            if (to[field]) updated[field] = to[field];
            else [updated removeObjectForKey:field];
        }
        Boolean ok = SCNetworkProtocolSetConfiguration(proxy, (CFDictionaryRef)updated);
        CFRelease(proxy);
        if (!ok) return SCError() ?: kSCStatusFailed;
    }
    return 0;
}

static int publishChanges(SCPreferencesRef prefs, NSDictionary *changes) {
    // An empty batch retries publication after a committed restore.
    // Apply the current preferences without rewriting user edits.
    if (changes.count) {
        int status = stageChanges(prefs, changes);
        if (status) return status;
        if (!SCPreferencesCommitChanges(prefs)) return SCError() ?: kSCStatusFailed;
    }
    if (!SCPreferencesApplyChanges(prefs)) return SCError() ?: kSCStatusFailed;
    return 0;
}

// Retry only lock contention. Never replay Commit or Apply.
static Boolean lockPreferences(SCPreferencesRef prefs) {
    for (unsigned attempt = 0; ; attempt++) {
        if (SCPreferencesLock(prefs, false)) return true;
        if (SCError() != kSCStatusPrefsBusy || attempt == 5) return false;
        usleep(50000);
    }
}

// Try the caller's existing authority first. Only an unprivileged caller
// denied the initial lock can ask macOS for an interactive authorization.
// Never repeat a write that might already have committed.
int hacbox_set_proxies(const char *json) {
    @autoreleasepool {
        NSData *data = [NSData dataWithBytes:json length:strlen(json)];
        NSDictionary *changes = [NSJSONSerialization JSONObjectWithData:data options:0 error:NULL];
        if (![changes isKindOfClass:NSDictionary.class]) return kSCStatusInvalidArgument;
        SCPreferencesRef prefs = SCPreferencesCreate(NULL, CFSTR("HacBox"), NULL);
        if (prefs && lockPreferences(prefs)) {
            int result = publishChanges(prefs, changes);
            SCPreferencesUnlock(prefs);
            CFRelease(prefs);
            return result;
        }
        int error = SCError() ?: kSCStatusFailed;
        if (prefs) CFRelease(prefs);
        if (geteuid() == 0 || error != kSCStatusAccessError) return error;

        AuthorizationRef auth = NULL;
        OSStatus status = AuthorizationCreate(NULL, kAuthorizationEmptyEnvironment,
                                              kAuthorizationFlagDefaults, &auth);
        if (status != errAuthorizationSuccess) return status;
        prefs = SCPreferencesCreateWithAuthorization(NULL, CFSTR("HacBox"), NULL, auth);
        if (prefs && lockPreferences(prefs)) {
            status = publishChanges(prefs, changes);
            SCPreferencesUnlock(prefs);
        } else {
            status = SCError() ?: kSCStatusFailed;
        }
        if (prefs) CFRelease(prefs);
        AuthorizationFree(auth, kAuthorizationFlagDefaults);
        return status;
    }
}
