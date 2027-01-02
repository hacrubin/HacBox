// A disposable stand-in for the GUI. This is compiled only by the distribution
// smoke test, never linked into HacBox. Exercise the same parent/child checks.
#import <Foundation/Foundation.h>
#include <unistd.h>

extern int hacbox_can_update(void);

int main(int argc, const char **argv) {
    @autoreleasepool {
        if (argc == 2 && !strcmp(argv[1], "--show")) {
            // The second update deliberately exits before the observation
            // interval, exercising recovery and relaunch of the first one.
            if ([NSBundle.mainBundle.infoDictionary[@"HacBoxVersion"] isEqual:@"2.0.0"]) sleep(12);
            return 0;
        }
        if (argc != 5 || !hacbox_can_update()) {
            NSLog(@"ad-hoc bundle failed update eligibility");
            return 1;
        }
        NSString *dir = [NSString stringWithUTF8String:argv[1]];
        NSString *version = [NSString stringWithUTF8String:argv[2]];
        NSString *sha = [NSString stringWithUTF8String:argv[3]];
        NSDictionary *plan = @{
            @"package_path": [dir stringByAppendingPathComponent:@"update.zip"],
            @"sha256": sha, @"target_version": version, @"updates_dir": dir, @"data_dir": dir,
            @"current_pid": @(getpid()), @"relaunch_args": @[@"--show"]
        };
        NSTask *task = [NSTask new];
        task.executableURL = [NSBundle.mainBundle.bundleURL URLByAppendingPathComponent:@"Contents/MacOS/hacbox-update"];
        task.arguments = @[@"--apply"];
        NSPipe *input = [NSPipe pipe], *output = [NSPipe pipe];
        task.standardInput = input;
        task.standardOutput = output;
        NSError *error = nil;
        if (![task launchAndReturnError:&error]) {
            NSLog(@"cannot launch updater: %@", error);
            return 1;
        }
        NSMutableData *request = [[NSJSONSerialization dataWithJSONObject:plan options:0 error:NULL] mutableCopy];
        [request appendBytes:"\n" length:1];
        [input.fileHandleForWriting writeData:request];
        NSData *response = output.fileHandleForReading.availableData;
        NSDictionary *reply = [NSJSONSerialization JSONObjectWithData:response options:0 error:NULL];
        NSString *expected = [NSString stringWithUTF8String:argv[4]];
        if (![reply[@"status"] isEqual:expected]) {
            NSLog(@"unexpected update response: %@", reply);
            return 1;
        }
        if ([expected isEqual:@"ready"]) {
            [input.fileHandleForWriting writeData:[@"apply\n" dataUsingEncoding:NSUTF8StringEncoding]];
        } else {
            [task waitUntilExit];
        }
        return 0;
    }
}
