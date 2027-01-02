//! Listen for changes to the effective proxy. Never poll or write preferences.
//! The app's existing read-only probe handles ownership and stale results.
use std::sync::{Arc, Mutex, mpsc};
use std::thread::{self, JoinHandle};
use std::time::Duration;

use core_foundation::{
    array::CFArray,
    runloop::{CFRunLoop, kCFRunLoopCommonModes},
    string::CFString,
};
use system_configuration::dynamic_store::{SCDynamicStoreBuilder, SCDynamicStoreCallBackContext};

use crate::{PlatformError, PlatformResult, SystemProxyWatcher};

enum Event {
    Change,
    Stop,
}

struct Worker {
    events: mpsc::Sender<Event>,
    thread: JoinHandle<()>,
}

#[derive(Default)]
pub struct MacOsSystemProxyWatcher(Mutex<Option<Worker>>);

impl SystemProxyWatcher for MacOsSystemProxyWatcher {
    fn start(&self, on_change: Arc<dyn Fn() + Send + Sync>) -> PlatformResult<()> {
        let mut worker = self.0.lock().unwrap();
        if worker.is_some() {
            return Ok(());
        }

        let (events, receiver) = mpsc::channel();
        let (ready, started) = mpsc::sync_channel(1);
        let sender = events.clone();
        let thread = thread::Builder::new()
            .name("macos-proxy".into())
            .spawn(move || {
                let Some(store) = SCDynamicStoreBuilder::new("HacBox")
                    .callback_context(SCDynamicStoreCallBackContext {
                        callout: |_, _, tx: &mut mpsc::Sender<Event>| {
                            let _ = tx.send(Event::Change);
                        },
                        info: sender,
                    })
                    .build()
                else {
                    return;
                };
                let keys =
                    CFArray::from_CFTypes(&[CFString::from("State:/Network/Global/Proxies")]);
                let patterns: CFArray<CFString> = CFArray::from_CFTypes(&[]);
                if !store.set_notification_keys(&keys, &patterns) {
                    return;
                }
                let Some(source) = store.create_run_loop_source() else {
                    return;
                };
                // AppKit drives this loop. CFRunLoop permits adding and removing
                // sources from another thread. Only a channel send runs on the UI.
                let run_loop = CFRunLoop::get_main();
                // SAFETY: CoreFoundation exports this constant for the process lifetime.
                let mode = unsafe { kCFRunLoopCommonModes };
                run_loop.add_source(&source, mode);
                if ready.send(()).is_ok() {
                    process_events(receiver, &*on_change);
                }
                run_loop.remove_source(&source, mode);
            })?;
        if started.recv().is_err() {
            let _ = thread.join();
            return Err(PlatformError::Other(
                "Cannot watch macOS proxy changes".into(),
            ));
        }
        *worker = Some(Worker { events, thread });
        Ok(())
    }

    fn stop(&self) {
        if let Some(worker) = self.0.lock().unwrap().take() {
            let _ = worker.events.send(Event::Stop);
            let _ = worker.thread.join();
        }
    }
}

impl Drop for MacOsSystemProxyWatcher {
    fn drop(&mut self) {
        self.stop();
    }
}

fn process_events(receiver: mpsc::Receiver<Event>, on_change: &dyn Fn()) {
    while let Ok(Event::Change) = receiver.recv() {
        loop {
            match receiver.recv_timeout(Duration::from_millis(150)) {
                Ok(Event::Change) => continue,
                Ok(Event::Stop) | Err(mpsc::RecvTimeoutError::Disconnected) => return,
                Err(mpsc::RecvTimeoutError::Timeout) => break,
            }
        }
        on_change();
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn coalesces_changes_and_stops_without_a_final_probe() {
        let (tx, rx) = mpsc::channel();
        tx.send(Event::Change).unwrap();
        tx.send(Event::Change).unwrap();
        let count = std::cell::Cell::new(0);
        process_events(rx, &|| {
            count.set(count.get() + 1);
            tx.send(Event::Change).unwrap();
            tx.send(Event::Stop).unwrap();
        });
        assert_eq!(count.get(), 1);
    }

    #[test]
    fn native_watcher_can_start_stop_and_restart_without_writing_preferences() {
        let watcher = MacOsSystemProxyWatcher::default();
        for _ in 0..2 {
            watcher.start(Arc::new(|| {})).unwrap();
            watcher.stop();
        }
    }
}
