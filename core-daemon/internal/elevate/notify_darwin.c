//go:build cgo

#include <CoreFoundation/CoreFoundation.h>
#include <IOKit/IOMessage.h>
#include <IOKit/pwr_mgt/IOPMLib.h>
#include <SystemConfiguration/SystemConfiguration.h>
#include <stdbool.h>
#include <unistd.h>

typedef struct hb_watch {
    CFRunLoopRef loop;
    CFRunLoopSourceRef source;
    io_connect_t root;
    io_object_t notifier;
    IONotificationPortRef port;
    SCDynamicStoreRef store;
    bool ownedConsole;
    bool stopped;
    int event;
} hb_watch;

static void powerChange(void *ctx, io_service_t service, natural_t type, void *argument) {
    (void)service;
    hb_watch *w = ctx;
    switch (type) {
        case kIOMessageCanSystemSleep:
            IOAllowPowerChange(w->root, (long)argument);
            break;
        case kIOMessageSystemWillSleep:
            w->event = 1;
            // Never hold up system sleep waiting on a core operation or lock.
            IOAllowPowerChange(w->root, (long)argument);
            break;
        case kIOMessageSystemHasPoweredOn:
            w->event = 2;
            break;
    }
}

static void consoleChange(SCDynamicStoreRef store, CFArrayRef keys, void *ctx) {
    (void)keys;
    hb_watch *w = ctx;
    uid_t uid = (uid_t)-1;
    CFStringRef user = SCDynamicStoreCopyConsoleUser(store, &uid, NULL);
    // Ignore configd errors. Only retire a user session that owned the
    // console and has actually logged out or switched to another user.
    if (user && uid == geteuid()) w->ownedConsole = true;
    else if (w->ownedConsole && (user || SCError() == kSCStatusNoKey)) w->event = 3;
    if (user) CFRelease(user);
}

void hb_watch_destroy(hb_watch *w) {
    if (w->source) {
        CFRunLoopRemoveSource(w->loop, w->source, kCFRunLoopDefaultMode);
        CFRelease(w->source);
    }
    if (w->notifier) IODeregisterForSystemPower(&w->notifier);
    if (w->port) IONotificationPortDestroy(w->port);
    if (w->root) IOServiceClose(w->root);
    if (w->store) CFRelease(w->store);
    CFRelease(w->loop);
    free(w);
}

hb_watch *hb_watch_create(bool session) {
    hb_watch *w = calloc(1,sizeof(*w));
    if (!w) return NULL;
    w->loop = (CFRunLoopRef)CFRetain(CFRunLoopGetCurrent());
    if (session) {
        SCDynamicStoreContext ctx = {.info = w};
        w->store = SCDynamicStoreCreate(NULL, CFSTR("HacBox console session"), consoleChange, &ctx);
        if (w->store) {
            CFStringRef key = SCDynamicStoreKeyCreateConsoleUser(NULL);
            if (key) {
                const void *items[] = {key};
                CFArrayRef keys = CFArrayCreate(NULL, items, 1, &kCFTypeArrayCallBacks);
                if (SCDynamicStoreSetNotificationKeys(w->store, keys, NULL)) {
                    w->source = SCDynamicStoreCreateRunLoopSource(NULL, w->store, 0);
                    consoleChange(w->store, NULL, w);
                }
                CFRelease(keys);
                CFRelease(key);
            }
        }
    } else {
        w->root = IORegisterForSystemPower(w, &w->port, powerChange, &w->notifier);
        if (w->root && w->port) {
            w->source = IONotificationPortGetRunLoopSource(w->port);
            if (w->source) CFRetain(w->source);
        }
    }
    if (!w->source) {
        hb_watch_destroy(w);
        return NULL;
    }
    CFRunLoopAddSource(w->loop, w->source, kCFRunLoopDefaultMode);
    return w;
}

int hb_watch_next(hb_watch *w) {
    while (!w->stopped && !w->event) {
        CFRunLoopRunInMode(kCFRunLoopDefaultMode, 3600, true);
    }
    int event = w->event;
    w->event = 0;
    return w->stopped ? -1 : event;
}

void hb_watch_stop(hb_watch *w) {
    CFRunLoopRef loop = (CFRunLoopRef)CFRetain(w->loop);
    // Queue a stop even if the run loop has not started yet or is currently
    // delivering a callback to Go. All watcher state stays on its own thread.
    CFRunLoopPerformBlock(loop, kCFRunLoopDefaultMode, ^{
        w->stopped = true;
        CFRunLoopStop(w->loop);
    });
    CFRunLoopWakeUp(loop);
    CFRelease(loop);
}
