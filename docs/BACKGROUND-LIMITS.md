# Background Limits

bitcoind runs as a child process of the app's foreground service (`BitcoindService`).
Android can still kill it:

- **Phantom process killer (Android 12+).** Android counts the child processes of
  apps ("phantom processes") and kills them with SIGKILL when there are more than 32
  across all apps, or when one uses too much CPU in the background. A node doing its
  initial sync is exactly that kind of process.
- **Battery optimization and the low-memory killer.** Some vendors stop background
  work aggressively unless the app is exempt from battery optimization.

## What the app does

When bitcoind dies with SIGKILL and the app did not stop it, the service:

1. logs it (`BitcoindService: bitcoind exited unexpectedly: killed (SIGKILL) after Ns`)
   and counts it in the app's preferences (`bitcoind_kill_count`, `bitcoind_last_kill_time`);
2. shows a notification, once, explaining why the node stopped: if the app is not
   exempt from battery optimization, tapping it opens Android's battery optimization
   list; if it is exempt already, tapping it opens this page;
3. starts bitcoind again after 30 s, then 2 min, then 8 min. After three restarts in a
   row it stops trying and says so in a notification: open the app to start the node
   again. A bitcoind that stayed up for an hour starts the count again.

Any other exit (exit code 0 or 1, other signals) is logged and left alone, as before.
A stop or restart made by the app (stop button, power mode change, version switch) is
never taken for a kill.

One case is not covered: when the app starts and finds a bitcoind already running
(left over from an earlier run of the app), it attaches to it over RPC. It did not
start that process, so it cannot wait for its exit, and a kill of that bitcoind is
not noticed or restarted until the node is started again from the app.

## What you can do

1. **Exempt the app from battery optimization:** Settings → Apps → Pocket Node →
   Battery → Unrestricted (the wording changes between vendors; on some it is
   "Not optimized" in Settings → Battery optimization).
2. **Vendor settings:** some phones have extra background limits ("app auto-launch",
   "sleeping apps"). [dontkillmyapp.com](https://dontkillmyapp.com) lists them by vendor.
3. **Optional, with adb, at your own risk: turn off the phantom process limit.** This
   changes a system setting for all apps; the app never does it for you.
   - Android 14 and later: Settings → Developer options → "Disable child process
     restrictions".
   - Android 12L and 13 (also works on 14):
     ```
     adb shell settings put global settings_enable_monitor_phantom_procs false
     ```
     Undo with `true` instead of `false`.
   - Android 12 (not 12L) has no such switch; the limit can only be raised with
     `device_config` (`max_phantom_processes`), which Android may reset.

   Details: [phantom, cached and empty processes](https://github.com/agnostic-apollo/Android-Docs/blob/master/en/docs/apps/processes/phantom-cached-and-empty-processes.md).

## Checking whether it happens

```
adb logcat -s BitcoindService:*          # kills seen by the app and its restarts
adb logcat -b all | grep -i phantom      # the system's side
```
