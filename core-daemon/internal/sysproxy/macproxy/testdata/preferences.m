// Use a private preferences session and stub both OS writes. The first
// publication fails after the commit, then succeeds on a fresh attempt.
#import <Foundation/Foundation.h>
#import <Security/Authorization.h>
#import <SystemConfiguration/SystemConfiguration.h>
#include <unistd.h>
#include <assert.h>
static int commits, applications;
static int locks, prompts, status;
static uid_t uid;
static SCPreferencesRef fixture;
// Do not contact SecurityAgent or lock any real preferences.
#define SCPreferencesCreate(a,b,c) ((SCPreferencesRef)CFRetain(fixture))
#define SCPreferencesCreateWithAuthorization(a,b,c,d) ((SCPreferencesRef)CFRetain(fixture))
#define SCPreferencesLock(prefs,wait) (++locks > 1 || status == 0)
#define SCPreferencesUnlock(prefs) ((void)0)
#define AuthorizationCreate(a,b,c,d) (++prompts, errAuthorizationSuccess)
#define AuthorizationFree(a,b) ((void)0)
#define geteuid() uid
#define SCError() status
#define SCPreferencesCommitChanges(prefs) (++commits > 0)
#define SCPreferencesApplyChanges(prefs) (++applications > 1)
#include "../native_darwin.m"
#undef SCPreferencesCreate

static NSDictionary *proxySettings(SCPreferencesRef prefs) {
    NSDictionary *services = (NSDictionary *)SCPreferencesGetValue(prefs, CFSTR("NetworkServices"));
    return services[@"test-id"][@"Proxies"];
}

int main(int argc, const char **argv) {
    @autoreleasepool {
        assert(argc == 2);
        NSString *file = [NSString stringWithUTF8String:argv[1]];
        assert(file.isAbsolutePath && ![[NSFileManager defaultManager] fileExistsAtPath:file]);
        SCPreferencesRef prefs = SCPreferencesCreate(NULL, CFSTR("HacBoxTests"), (CFStringRef)file);
        assert(prefs);
        NSDictionary *before = @{@"HTTPEnable": @0, @"ExceptionsList": @[@"local.example"],
                                 @"ProxyAutoConfigURLString": @"https://example.invalid/proxy.pac",
                                 @"FTPEnable": @1};
        NSDictionary *services = @{@"test-id": @{
            @"Interface": @{@"DeviceName": @"en0", @"Hardware": @"Ethernet", @"Type": @"Ethernet"},
            @"Proxies": before
        }};
        assert(SCPreferencesSetValue(prefs, CFSTR("NetworkServices"), (CFDictionaryRef)services));
        NSDictionary *from = project(before);
        assert(from.count == 2);
        NSDictionary *to = @{@"HTTPEnable": @1, @"HTTPProxy": @"127.0.0.1", @"HTTPPort": @2080};
        NSDictionary *changes = @{@"test-id": @{@"from": from, @"to": to}};
        assert(stageChanges(prefs, changes) == 0);
        NSDictionary *live = proxySettings(prefs);
        assert([project(live) isEqual:to]);
        assert([live[@"FTPEnable"] isEqual:@1]);
        assert([live[@"ProxyAutoConfigURLString"] isEqual:before[@"ProxyAutoConfigURLString"]]);
        assert(stageChanges(prefs, changes) == 1); // stale snapshot, no second write
        NSDictionary *restore = @{@"test-id": @{@"from": to, @"to": from}};
        assert(publishChanges(prefs, restore) != 0);
        assert(commits == 1 && applications == 1);
        assert([proxySettings(prefs) isEqual:before]);
        assert(publishChanges(prefs, @{}) == 0);
        assert(commits == 1 && applications == 2);
        assert([proxySettings(prefs) isEqual:before]);

        fixture = prefs;
        for (uid = 0; uid <= 1; ++uid) {
            locks = prompts = status = 0;
            assert(hacbox_set_proxies("{}") == 0);
            assert(locks == 1 && prompts == 0);
            locks = 0;
            status = kSCStatusPrefsBusy;
            assert(hacbox_set_proxies("{}") == status);
            assert(locks == 1 && prompts == 0);
            locks = 0;
            status = kSCStatusAccessError;
            assert(hacbox_set_proxies("{}") == (uid == 0 ? status : 0));
            assert(locks == (uid == 0 ? 1 : 2) && prompts == uid);
        }
        // A failure after committing changes must not request a second write.
        uid = 501;
        locks = prompts = status = commits = applications = 0;
        char *json = encode(changes);
        assert(hacbox_set_proxies(json) != 0);
        assert(locks == 1 && prompts == 0 && commits == 1 && applications == 1);
        free(json);
        CFRelease(prefs);
    }
    return 0;
}
