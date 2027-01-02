#import "../../../core-daemon/internal/mactun/signing_darwin.h"
#include <unistd.h>

// The updater is an ordinary child of this app, never a privileged helper.
int hacbox_can_update(void) {
    @autoreleasepool {
        if (geteuid() == 0 || geteuid() != getuid()) return 0;
        NSString *app = NSBundle.mainBundle.bundlePath;
        NSString *helper = [app stringByAppendingPathComponent:@"Contents/MacOS/hacbox-update"];
        return HBRunningMatches(HB_TUN_APP_ID, HBFileHash(app, HB_TUN_APP_ID, 0)) &&
               HBFileHash(helper, HB_UPDATE_ID, 0) != nil;
    }
}
