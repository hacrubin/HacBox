//go:build darwin && cgo

#import <Foundation/Foundation.h>
#import <ImageIO/ImageIO.h>
#include <string.h>

// Both XML and binary plists are common. Read metadata without loading the
// application or executing a command for every installed bundle.
char *hacbox_bundle_fields(const char *path) {
    @autoreleasepool {
        NSString *file = [NSString stringWithUTF8String:path];
        if (!file) return NULL;
        NSData *data = [NSData dataWithContentsOfFile:file];
        if (!data) return NULL;
        id info = [NSPropertyListSerialization propertyListWithData:data
                         options:NSPropertyListImmutable format:NULL error:NULL];
        if (![info isKindOfClass:[NSDictionary class]]) return NULL;
        NSMutableDictionary *fields = [NSMutableDictionary dictionary];
        for (NSString *key in @[@"CFBundleExecutable", @"CFBundleIdentifier",
                                @"CFBundleDisplayName", @"CFBundleName", @"CFBundleIconFile"]) {
            if ([info[key] isKindOfClass:[NSString class]]) fields[key] = info[key];
        }
        NSData *json = [NSJSONSerialization dataWithJSONObject:fields options:0 error:NULL];
        return json ? strndup(json.bytes, json.length) : NULL;
    }
}

void hacbox_icon_thumbnail(const char *src, const char *dst) {
    @autoreleasepool {
        NSString *input = [NSString stringWithUTF8String:src];
        NSString *output = [NSString stringWithUTF8String:dst];
        if (!input || !output) return;
        NSURL *url = [NSURL fileURLWithPath:input];
        CGImageSourceRef image = CGImageSourceCreateWithURL((CFURLRef)url, NULL);
        if (!image) return;
        NSDictionary *options = @{(NSString *)kCGImageSourceCreateThumbnailFromImageAlways: @YES,
                                  (NSString *)kCGImageSourceThumbnailMaxPixelSize: @64};
        CGImageRef thumb = CGImageSourceCreateThumbnailAtIndex(image, 0, (CFDictionaryRef)options);
        CFRelease(image);
        if (!thumb) return;
        NSMutableData *png = [NSMutableData data];
        CGImageDestinationRef dest = CGImageDestinationCreateWithData(
            (CFMutableDataRef)png, CFSTR("public.png"), 1, NULL);
        if (dest) {
            CGImageDestinationAddImage(dest, thumb, NULL);
            if (CGImageDestinationFinalize(dest)) [png writeToFile:output atomically:YES];
            CFRelease(dest);
        }
        CGImageRelease(thumb);
    }
}
