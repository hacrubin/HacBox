//go:build darwin && cgo

#import "../../internal/mactun/signing_darwin.h"
#import <libproc.h>
#import <unistd.h>

// The release digest authenticates the bytes relative to the update feed.
// Local seals check integrity and bind the caller to this particular install.
int HBUpdateTrust(const char *path, const char *version, int current) {
    @autoreleasepool {
        if (geteuid() == 0 || getuid() != geteuid()) return 0;
        NSString *app = [NSString stringWithUTF8String:path];
        if (!app) return 0;
        NSString *plist = [app stringByAppendingPathComponent:@"Contents/Info.plist"];
        NSDictionary *info = [NSDictionary dictionaryWithContentsOfFile:plist];
        if (![info[@"CFBundleIdentifier"] isEqual:HB_TUN_APP_ID] ||
            ![info[@"CFBundleExecutable"] isEqual:@"HacBox"]) return 0;
        if (!current && ![info[@"HacBoxVersion"] isEqual:[NSString stringWithUTF8String:version]]) return 0;
        NSString *hash = HBFileHash(app, HB_TUN_APP_ID, kSecCSCheckAllArchitectures | kSecCSCheckNestedCode);
        if (!hash) return 0;
        NSString *helper = [app stringByAppendingPathComponent:@"Contents/MacOS/hacbox-update"];
        NSString *helperHash = HBFileHash(helper, HB_UPDATE_ID, 0);
        if (!current) {
            return helperHash &&
                   HBFileHash([app stringByAppendingPathComponent:@"Contents/MacOS/hacbox-cli"], @"com.hacrubin.hacbox.cli", 0) &&
                   HBFileHash([app stringByAppendingPathComponent:HB_TUN_CORE], HB_TUN_CORE_ID, 0) &&
                   HBFileHash([app stringByAppendingPathComponent:HB_TUN_HELPER], HB_TUN_HELPER_ID, 0);
        }
        if (!HBRunningMatches(HB_UPDATE_ID, helperHash)) return 0;
        char parent[PROC_PIDPATHINFO_MAXSIZE];
        pid_t pid = getppid();
        if (pid <= 1 || proc_pidpath(pid, parent, sizeof(parent)) <= 0) return 0;
        NSString *expected = [app stringByAppendingPathComponent:@"Contents/MacOS/HacBox"];
        if (![[NSString stringWithUTF8String:parent] isEqualToString:expected]) return 0;
        SecRequirementRef req = HBCreateRequirement(HBPeerRequirement(HB_TUN_APP_ID, hash));
        if (!req) return 0;
        SecCodeRef caller = NULL;
        NSDictionary *attrs = @{(__bridge NSString *)kSecGuestAttributePid: @(pid)};
        BOOL trusted = SecCodeCopyGuestWithAttributes(NULL, (__bridge CFDictionaryRef)attrs,
            kSecCSDefaultFlags, &caller) == errSecSuccess &&
            SecCodeCheckValidity(caller, kSecCSDefaultFlags, req) == errSecSuccess;
        if (caller) CFRelease(caller);
        CFRelease(req);
        return trusted;
    }
}
