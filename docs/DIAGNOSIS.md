# Wi-Fi Keeper: diagnosis and plan (v1.5 to v1.6)

## Why v1.5 behaved worse than v1.3

`git diff v1.3..v1.5` shows that the Wi-Fi logic did not change. `KeepAliveService.kt` differs by one
line (the notification now opens `TvIntents` instead of the accessibility class). The probes, scans,
suggestions and Wi-Fi lock are identical.

The one runtime difference is that v1.3 shipped an enabled accessibility service. Android binds an
enabled accessibility service permanently, protects its process and restarts it if it dies. The
keep-alive service lived in that same process, so Android had far less reason to kill it. In v1.5 the
process is an ordinary cached process, and a TV with aggressive memory management can kill it in
standby. `START_STICKY` then brings it back late, and Wi-Fi is left alone in between.

This is a well-supported explanation, not a proven one. v1.6 records the evidence (see the event log
below), so the next log will confirm or rule it out. Other possible causes are a different hotspot,
signal strength or phone on the day of testing.

## What v1.6 changes, in priority order

1. **Event log.** Last 300 events, timestamped, saved to a file so they survive a process kill. It
   records: network available or lost, hotspot gateway and DNS, whether Android validated the
   internet, supplicant state and authentication errors, scan results, the status code of every
   `addNetworkSuggestions` call, every probe state change, screen on/off, Doze, low-memory warnings,
   `startForeground` failures, a restart after the process was killed, and the length of any silent
   gap. The app shows the newest 60 lines. "Share log" and "Save log file" export all of it.
2. **Process survival without accessibility.** An inexact alarm every 5 minutes checks a heartbeat
   and restarts the service if it stopped. Together with `START_STICKY` and the battery exemption
   this replaces most of what the accessibility service gave us. On Android 12 and later Android may
   refuse a background service start from an alarm; the log says so when it happens.
3. **Two-stage probes.** Every probe is bound to the Wi-Fi network (`Network.bindSocket`). The app now
   asks two questions: does the phone (hotspot gateway) answer, and does the internet answer?
   - Gateway and internet both answer: online.
   - Gateway answers, internet does not: the phone's mobile data has paused. Wi-Fi is left alone.
   - Neither answers three times in a row, and the gateway has answered before: link recovery
     (at most once a minute). Without that history nothing is reset, so a phone that ignores the
     gateway probe can never cause a reconnect loop.
   The interval is a button: 5, 10 or 20 seconds. Probes use UDP DNS first, then HTTPS
   `generate_204`. No port scans, no TCP resets.
4. **Reconnect and scan buttons.** "Reconnect now" and "Scan now" run on the service thread and log
   what Android answered.
5. **Suggestion handling.** Before each add, all of this app's suggestions are removed, so an old SSID
   or password cannot linger. The status code is logged by name. An error never causes a retry loop
   (the earlier code retried every tick on some errors). If the hotspot is already saved in TV Wi-Fi,
   untick "Let this app suggest the hotspot", which removes the app's suggestions.
6. **Wi-Fi lock options.** High performance (default, as in v1.3), Low latency, or Off, and a tick box
   to hold the lock all the time instead of only while connected. Use these to compare on your TV.
7. **Signing.** With the four GitHub secrets set, every build uses the same key and installs over the
   previous one with settings kept. Without them the build still works with a temporary key.
8. **Robustness.** All background work catches `Throwable` (a missing-method error on an older
   Android used to kill the keep-alive loop silently). Failed `startForeground` calls are caught and
   logged. The broadcast receiver is no longer exported. Backups of the saved password are off.
   Every control has explicit D-pad focus links.

## Two builds: modern and compat

| | modern (targetSdk 34) | compat (targetSdk 28) |
|---|---|---|
| Play Protect | no "older Android" warning | warns "built for an older version of Android"; More details, then Install anyway |
| Android 9 and below | old Wi-Fi calls work | same |
| Android 10 and later | cannot call reconnect, disconnect or toggle Wi-Fi; uses suggestions and the system decides when to join | the old calls still work for an app that targets 28 or lower, so the app can force a reconnect |

The service checks which case applies at run time and the log shows the result of each call
(`netId`, `enable`, `reconnect`), so you can see whether a call was honoured. Start with modern. Use
compat only if the log shows the hotspot visible for a long time without Android joining it.

## Quick access to Wi-Fi settings, without accessibility

| Option | Works from inside other apps | Cost |
|---|---|---|
| "Wi-Fi Settings" tile on the TV home screen (new) | no, Home first | none |
| Remote button via a remapper from the Play Store (tvQuickActions, Button Mapper), pointed at `com.example.wifikeeper/.WifiShortcutActivity` | yes, if the remote button can be remapped | one extra app; the remapper holds the accessibility permission, not this app |
| Notification tap | depends on the TV's notification panel | none |
| "Open Wi-Fi" button in the app | no | none |
| Accessibility service (v1.3, v1.4) | yes | Play Protect blocked v1.4 outright on your TV |
| Overlay or picture-in-picture | would need "display over other apps", which most TVs do not offer | not worth it |

## Not done, and why

- **Device Owner or adb mode.** It needs `adb shell dpm set-device-owner`, which needs developer
  options, and your TV has none.
- **WorkManager.** It needs AndroidX, its shortest period is 15 minutes, and it is subject to the
  same background-start limits as the alarm.

## Checking it on the TV

1. Uninstall v1.5 once (the signing key changes), install v1.6, select Save & Start, allow Location
   and notifications, select Allow Always Run.
2. Hotspot on. The log should show "Wi-Fi network available", "Hotspot gateway ...", then "Online OK".
3. Turn the phone's mobile data off while the hotspot stays on. Expect "phone has no internet" and no
   reconnect.
4. Turn the hotspot off for a minute, then on. Note how long it takes to reach "Online OK".
5. Put the TV in standby for 10 minutes and wake it. Look for "Service had been silent" or
   "Android restarted the service". That is the process-kill evidence.
6. If it still drops, use Share log or Save log file and send it.
