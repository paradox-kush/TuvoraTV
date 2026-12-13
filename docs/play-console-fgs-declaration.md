# Play Console: foreground service declaration (dataSync)

Draft for the owner to submit in Play Console → App content → Foreground service permissions. Applies to the
**playstore** flavor of Tuvora for Android TV from the release that carries branch `lane/play-recordings-1213`.

## What changed in the Play build

| | Before | Now |
| --- | --- | --- |
| `FOREGROUND_SERVICE` | removed | declared |
| `FOREGROUND_SERVICE_DATA_SYNC` | removed | declared |
| `FOREGROUND_SERVICE_MEDIA_PLAYBACK` | removed | still removed |
| `RecordingService` type | (could not run in the foreground) | `dataSync` |
| WorkManager `SystemForegroundService` (Downloads) | ran as plain background work | `dataSync` |

No service in the Play build uses `mediaPlayback`. The full (sideloaded) build is unchanged.

## Declaration text

**Foreground service type:** Data sync (`FOREGROUND_SERVICE_DATA_SYNC`)

**Which features use it**

1. **Recordings.** The user picks a TV programme in the guide and chooses Record. When the provider's catch-up copy of
   that programme becomes available, Tuvora downloads it from the user's own IPTV playlist to the device's storage so it
   can be watched later, offline. A programme is typically 30 minutes to 3 hours of video (hundreds of MB to a few GB).
   The download runs at the time the user scheduled, usually while the TV is idle or showing something else.
2. **Downloads.** When the user chooses Download on a film or episode, Tuvora saves the video file to the device for
   offline viewing.

Both are transfers of data from the network to local storage, started by a user action, with a visible notification
that shows progress and has a Cancel action (recordings). They end by themselves when the file is complete.

**Why it must start immediately and run without interruption**

A recording runs at a scheduled time with the app in the background. If Android defers or stops the work:

- the download stops part-way; the user comes back to a missing or truncated recording;
- catch-up copies are only kept by the provider for a limited number of days, so a deferred download can lose the
  programme for good;
- restarting from scratch wastes the user's bandwidth and the provider's connection (many IPTV accounts allow a
  single connection at a time).

WorkManager or a user-initiated data transfer job is not a fit for recordings: the transfer must begin at an exact,
user-chosen time (an exact alarm the user allows) and run for the programme's full length.

**What happens when Android limits it** (Android 15+: 6 hours of data sync per 24 hours)

Tuvora handles `Service.onTimeout`: it stops at once, keeps the part already saved as a playable recording, and tells
the user in a notification and on the Recordings screen ("Recording of *title* stopped: Android's daily background
limit was reached. The part recorded so far is saved."). If Android refuses to start a recording in the background,
the Recordings screen shows the reason and a **Retry** button.

## Demo video shot list (about 60–90 s, an Android TV or Google TV device on the Play build)

Record the TV output (HDMI capture) or `adb shell screenrecord`. Use a test playlist, not a real customer account.

1. **Open Tuvora → IPTV → Live TV guide.** Highlight a programme that has a catch-up badge. (5 s)
2. **Press OK → Record.** Show the confirmation that the recording is scheduled. (5 s)
3. **Open IPTV → Recordings.** Show the programme in *Scheduled*. (5 s)
4. **Press Home** to send Tuvora to the background; open another app (e.g. YouTube). (5 s)
5. **When the recording starts,** open the notification shade (or Settings → Notifications on Google TV) and show the
   ongoing "Recording … MB saved" notification with its progress bar and **Cancel** action. (10 s)
6. **Wait (or cut) to completion.** Return to Tuvora → Recordings: the programme is in *Done* with its size. (10 s)
7. **Play the recording** for a few seconds to show it was saved to the device. (10 s)
8. **Downloads:** open a film, choose **Download**, press Home, show the ongoing download notification, then show it in
   Downloads when complete. (15 s)
9. *(Optional)* **Limit handling:** show a Recordings row that reads "Stopped, Android's daily background limit was
   reached. Kept what was saved." (5 s)

Upload the video unlisted (YouTube) and paste the link into the declaration.

## Owner steps

1. Ship a Play build from this branch (internal testing track first).
2. Play Console → **App content → Foreground service permissions → Start / Manage**.
3. Tick **Data sync**. Paste the "Which features use it" and "Why it must start immediately" sections above, adapted
   to the form's fields (task description; user impact if deferred or interrupted).
4. Paste the demo video link.
5. Submit, then roll the build to production once the declaration is approved. A build that declares
   `FOREGROUND_SERVICE_DATA_SYNC` cannot pass review to production without this declaration.

## Sources

- Foreground service types, dataSync (permission, runtime prerequisites, BOOT_COMPLETED restriction):
  developer.android.com/develop/background-work/services/fgs/service-types
- Android 15 dataSync timeout (6 h per 24 h, `Service.onTimeout(int, int)`, must `stopSelf` within seconds, the timer
  resets when the user brings the app to the foreground): developer.android.com/about/versions/15/behavior-changes-15,
  developer.android.com/develop/background-work/services/fgs/timeout
- Background start exemption for an exact alarm completing a user-requested action:
  developer.android.com/develop/background-work/services/fgs/restrictions-bg-start
- Play policy for foreground service types (data transfer = dataSync): Play Console Help 13392821
