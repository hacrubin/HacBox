// A local (ad-hoc) seal identifies an exact executable, not a publisher.
// Never authorize a privileged operation by bundle identifier alone.
#pragma once
#import <Foundation/Foundation.h>
#import <Security/Security.h>

#define HB_TUN_LABEL "com.hacrubin.hacbox.tun"
#define HB_TUN_APP_ID @"com.hacrubin.hacbox"
#define HB_TUN_CORE_ID @"com.hacrubin.hacbox.core"
#define HB_TUN_HELPER_ID @HB_TUN_LABEL
#define HB_UPDATE_ID @"com.hacrubin.hacbox.update"
#define HB_TUN_HELPER @"Contents/Library/LaunchServices/hacbox-tun-helper"
#define HB_TUN_CORE @"Contents/MacOS/hacbox-core"

static inline SecRequirementRef HBCreateRequirement(NSString *text) {
    SecRequirementRef result = NULL;
    if (text) SecRequirementCreateWithString((__bridge CFStringRef)text, kSecCSDefaultFlags, &result);
    return result;
}

static inline NSString *HBCDHash(SecStaticCodeRef code) {
    CFDictionaryRef info = NULL;
    if (SecCodeCopySigningInformation(code, kSecCSSigningInformation, &info) != errSecSuccess) return nil;
    NSData *hash = ((__bridge NSDictionary *)info)[(__bridge NSString *)kSecCodeInfoUnique];
    NSMutableString *hex = nil;
    if (hash.length == 20) {
        hex = [NSMutableString stringWithCapacity:40];
        const unsigned char *bytes = hash.bytes;
        for (NSUInteger i = 0; i < hash.length; i++) [hex appendFormat:@"%02x", bytes[i]];
    }
    CFRelease(info);
    return hex;
}

// Verify the seal before using its cdhash as a local identity. This works with
// the identity-free signatures produced by codesign -s - on Apple Silicon.
static inline NSString *HBFileHash(NSString *path, NSString *identifier, SecCSFlags flags) {
    if (!path) return nil;
    SecStaticCodeRef code = NULL;
    if (SecStaticCodeCreateWithPath((__bridge CFURLRef)[NSURL fileURLWithPath:path], kSecCSDefaultFlags, &code) != errSecSuccess) return nil;
    SecRequirementRef req = HBCreateRequirement([NSString stringWithFormat:@"identifier \"%@\"", identifier]);
    NSString *value = nil;
    if (req && SecStaticCodeCheckValidity(code, kSecCSStrictValidate | flags, req) == errSecSuccess) {
        value = HBCDHash(code);
    }
    if (req) CFRelease(req);
    CFRelease(code);
    return value;
}

static inline NSString *HBPeerRequirement(NSString *identifier, NSString *hash) {
    if (hash.length != 40 || [hash rangeOfCharacterFromSet:
            [NSCharacterSet characterSetWithCharactersInString:@"0123456789abcdef"].invertedSet].location != NSNotFound) return nil;
    return [NSString stringWithFormat:@"identifier \"%@\" and cdhash H\"%@\"", identifier, hash];
}

static inline BOOL HBRunningMatches(NSString *identifier, NSString *hash) {
    SecRequirementRef req = HBCreateRequirement(HBPeerRequirement(identifier, hash));
    if (!req) return NO;
    SecCodeRef code = NULL;
    BOOL ok = SecCodeCopySelf(kSecCSDefaultFlags, &code) == errSecSuccess &&
              SecCodeCheckValidity(code, kSecCSDefaultFlags, req) == errSecSuccess;
    if (code) CFRelease(code);
    CFRelease(req);
    return ok;
}
