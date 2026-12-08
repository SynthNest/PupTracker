# Background push without FCM: investigation and decision (v2.5.9, 2026-12-08)

Answer to the brief "Investigation Brief for Background Push and Synchronization": can Pup Tracker get partner updates
while closed **without** Live notifications' always-on foreground service, and without Google's push (FCM)?

**Short answer.** No Android app outside Google Play Services can keep a hidden, always-ready push connection. Every
UnifiedPush distributor that works without FCM keeps its own connection with **its own foreground service and
permanent notification**, the same thing Live notifications already does. So UnifiedPush would add a second app and a
second server, give no battery saving for one app, and still show a permanent notification. It wasn't adopted.
Instead, 2.5.9 does two things:

1. **Background checks** (new, for Live notifications **off**): about every half hour, when Android allows it, the
   phone opens its relay lines for a few seconds, takes the sealed letters waiting at the relay, merges them in the
   background with notifications, answers, and closes again. No permanent notification. Not instant.
2. **Cheaper Live notifications** (for Live **on**): the three biggest background costs were cut. Details below.

## 1. What already existed (source map)

| Piece | Where | What it does |
|---|---|---|
| Live switch | `app.js` `pushLive()` → `MainActivity.Bridge.setLive` → `LiveAlerts.configure` → `LiveService.sync` | Stores the setting; starts/stops the service |
| Foreground service | `LiveService.onStartCommand` / `refresh` / `onDestroy` | `connectedDevice` FGS, permanent notification, calls `LanSync.setBackgroundListening(true/false)`; `START_STICKY` |
| Listening | `LanSync.setBackgroundListening`, `onForeground`, `onBackground` | `ensureServer` (Wi-Fi TCP), `startNsd` (mDNS), `startRemote` (punch thread + `updateLines`) |
| Relay lines | `LanSync.updateLines` → `RelayLine` (`PUPLINE2`) | One TCP connection per relay: claims own inboxes ('S'), watches partners' ('W'), relay pings ('p'/'q') |
| Mailbox | `Mailbox` (AES-GCM, HMAC claims/passes), `PupRelay.post/keep` | Sealed letters; kept per inbox+slot (newest SYNC replaces older) until acknowledged ('A') |
| Taking letters | `lineHandler.onLetter` → `takeLetter` → `listener.mergeFromPartner` | Opens, checks sender/recipient/sequence, merges, acks only after a successful merge, answers with a REPLY letter |
| Closed app | `SyncHub.mergeFromPartner` → `LiveAlerts.receiveInBackground` | Stores the newest payload per partner (`live-inbox-<peer>.json`), shows alerts (deduplicated by alert id), answers with the saved snapshot; the page merges the inbox on open (`takeInbox`) |
| Timing | `punchLoop` / `nextSlot` / `scheduleWake` / `PunchWakeReceiver` | Exact alarms for meeting slots; every 15 min when letters cover every partner |
| Restart | `BootReceiver` | Restarts `LiveService` after boot / update |

**Why Live keeps sync alive:** the switch doesn't just show banners. It keeps the process alive (foreground service),
which keeps the relay line open, which is what lets the relay hand a letter over at once.

**What already worked with the recipient disconnected:** the relay keeps the newest sealed SYNC/REPLY letter for an
inbox (persisted with `keepIn`, 30 days), re-sends it on the next claim, and drops it only on acknowledgement. Since
2.5.8, a phone that has seen its partner's inbox on a relay (`lineSeen`) always leaves letters there.

**Retention vs wake-up:** the relay already *retains*. What was missing is a way for Android to *run* the closed app
so it fetches what's retained. That is the whole problem; the mailbox needed no change.

## 2. UnifiedPush and ntfy: what was verified

- UnifiedPush separates an app server from an on-phone distributor; current distributors are ntfy, NextPush
  (Nextcloud), Conversations (XMPP), and Sunup (Mozilla autopush). The distributor keeps a constant connection to its
  push server and forwards messages to registered apps.
  ([unifiedpush.org distributors](https://unifiedpush.org/users/distributors/),
  [F-Droid: UnifiedPush](https://f-droid.org/2022/12/18/unifiedpush.html))
- **ntfy**: the Android app doesn't use Firebase for self-hosted servers, and the F-Droid build never does. For
  instant delivery it runs a foreground service, "which you'll see as a permanent notification"; in the F-Droid build
  all subscriptions use instant delivery. It can act as a UnifiedPush distributor.
  ([ntfy docs: phone](https://docs.ntfy.sh/subscribe/phone/))
- **Sunup** also shows a persistent notification to keep its background process alive, and depends on Mozilla's
  autopush servers unless self-hosted. ([unifiedpush.org](https://unifiedpush.org/))

**Conclusion.** Without FCM, the push connection has to live in *some* app's foreground service. With UnifiedPush it
lives in ntfy's instead of Pup Tracker's: same permanent notification, same radio wake-ups (one connection either
way), plus a second app to install, a second server on the PC (ntfy) reachable from the internet through another
forwarded port, endpoint registration and rotation to secure, and a second path to test. UnifiedPush pays off only
when one distributor serves *many* apps (Element, Tusky, ...). For a couple running one app with their own relay,
the existing line already *is* a self-hosted push channel. So, per the brief's own rule ("prefer the smallest change
that solves the actual problem"), it wasn't built. A device test (Phase B) was skipped for the same reason: it would
need ntfy downloaded and installed, and the documented behaviour already settles the question.

## 3. Options compared

| Option | Instant | Permanent notification | Battery | Extra parts | Verdict |
|---|---|---|---|---|---|
| Live notifications (relay line in our FGS) | Yes | Yes (ours; can be set to Silent) | Low after 2.5.9 | None | **Keep**, made cheaper |
| UnifiedPush via ntfy (self-hosted) | Yes | Yes (ntfy's) | Same as above | ntfy app + ntfy server + port | Not adopted |
| Socket without a foreground service | No (killed in minutes) | No | Low | None | Not reliable |
| **Periodic JobScheduler check** | No (≈30 min, later in Doze) | **No** | Very low | None | **Added** (background checks) |
| Exact alarms every few minutes | Nearly | No | High; Play policy limits | None | Not adopted |
| Custom distributor | Yes | Yes | Same | A whole push system | Not adopted |

## 4. What 2.5.9 changed

### Background checks (Live off)
- `MailCheckJob` (JobScheduler, no libraries): periodic 30 min (flex 10 min), any network, persisted across reboot.
  Scheduled by `MailCheckJob.sync`, called from `LiveService.sync` (app resume, setting changes, boot). Only while
  `LiveAlerts.checksOn` and **not** `isOn` (Live covers it) and `LanSync.canCheckMail()` (paired, internet sync on, a
  relay for some partner); otherwise cancelled.
- `LanSync.checkMail(30 s)`: if the app isn't open and Live is off, sets `checking` (which `updateLines` treats like a
  running punch thread), opens the lines, waits until connected and 3 s quiet (the relay hands kept letters over at
  once on the claim), waits for the letter thread to merge/answer, gives acknowledgements a second, then closes the
  lines unless the app or Live started meanwhile. Interrupting the job (`onStopJob`) closes them too.
- Letters go through the **unchanged** path: `takeLetter` → `mergeFromPartner` → `LiveAlerts.receiveInBackground`
  (which now accepts `takesInBackground` = Live **or** checks), so sequence checks, ack-after-merge, alert-id dedup and
  per-partner inboxes all apply. Photos/recordings aren't fetched by a check (they need a meeting); the open app does.
- Web app: setting `bgCheck` (default on), sent as `check` in `setLive`; snapshots are kept when Live **or** checks are
  on. Settings → Live notifications shows "Check in the background while Live notifications are off" when Live is off.
- Partner side: nothing new. Their phone already leaves letters at the relay for a phone it has seen there.

### Cheaper Live notifications
- **Wi-Fi discovery in bursts.** `startNsd` used to hold a Wi-Fi multicast lock and run mDNS discovery for as long as
  Live was on. The lock makes the Wi-Fi chip wake the phone for every broadcast on the network. Now, in the background,
  discovery runs for `DISCOVERY_BURST_MS` (60 s) after listening starts, the app goes to the background, or the
  network changes, then stops (`trimDiscovery`) **if relay letters reach every partner** (`allCovered`). Without a
  relay nothing changes, so Wi-Fi-only couples keep finding each other. The service is still announced; the stored
  partner address is still tried first. The app in front looks continuously as before.
- **Longer pings where the network allows.** `RelayLine` climbs `PING_STEPS` (8 → 12 → 18 → 25 min) after hearing 3
  relay pings at a step, reconnecting right after a ping to ask for the next (the relay reads the interval from the
  hello; no relay change). A silent drop halves the interval (as in 2.5.8) and caps that network below the failed step
  (`pingCeiling`); a network change starts over. Fewer pings means fewer radio wake-ups, the main cost of an open line.
- **Short wake-ups for line-only slots.** With letters covering everyone and nothing waiting, the 15-minute slot alarm
  holds the phone awake ~5 s instead of ~16 s, unless a line needs a check (`linesNeedKick`).

## 5. Security review
- No new network endpoint, port, server, token, or identifier. A check uses the existing line protocol, claims
  (HMAC-derived from the pairing key) and sealed letters; the relay still can't read or forge content.
- Background-check notifications use the same privacy setting (generic text by default) and quiet hours.
- Snapshots (our copy of shared data used to answer while closed) are now also kept when only background checks are
  on, in app-private storage, as with Live; both off deletes them.
- The job is `exported=false` with `BIND_JOB_SERVICE`; nothing outside the app can start it.

## 6. Test results (emulators, through the real relay, Wi-Fi skipped)
- Live off, B closed: A's check-in → "Sent. … gets it as soon as it's online"; `cmd jobscheduler run -f` on B → "1
  line(s) reached", B stored A's payload and answered (A's last sync updated through the relay); opening B merged it.
  The check-in's alert had been shown on an earlier day and was correctly not shown again.
- Live on: the job is cancelled; the multicast lock is held right after closing and released ~60 s later; A's
  check-in reached closed B within the same minute with the notification "Something new from Pup".
- JVM 94 (new: `aLineThatKeepsHearingPingsAsksForThemLessOften`), Node 91, lint 0 errors.

## 7. Limits and unknowns (need real phones)
- Android decides when jobs run: about every 30 min while the app is used regularly, and much less often in deep Doze
  or for apps not opened in days (app-standby buckets: hours to a day). Samsung's "Sleeping apps" can stop them.
- Actual battery numbers before/after need Settings → Battery on real phones.
- How long real carriers keep a quiet line (does 25 min hold on her network and yours?).
- A partner who hasn't been seen at the relay since 2.5.8 still needs one meeting or letter first (as before).
