# A push service of our own: is a ground-up design worth it? (investigation, 2026-12-08, app 2.5.13/2.5.14)

Answer to the brief "Ground-Up, Google-Independent Android Push Architecture". No code was changed. Labels used below:
**[src]** verified in source, **[docs]** verified in current Android/Firebase documentation, **[emu]** measured on the
API 33 emulators today, **[inf]** engineering inference, **[phone]** needs a real-phone test.

## 0. Short answer

- Discord, Facebook, Grindr and every other Play-Store messenger get cheap notifications from **one** connection that
  Google Play Services keeps open for *all* apps. Play Services is built into the phone's system image, so Android
  exempts it from Doze and never asks it to show an ongoing notification. Its keepalive is roughly every 15 min on Wi-Fi
  and 28 min on mobile (community-reported, not an official spec), and Firebase asks networks to keep idle connections
  for at least 30 min **[docs]**. The trick isn't a clever protocol. It's sharing one connection, plus system privileges.
- Pup Tracker's relay line is already the same design for one app: one idle TCP connection to a server you own, pings
  sent **by the relay** (not the phone), interval adapting up to 25 min, sealed letters queued at the server and handed
  over the moment they arrive **[src]**. Per connection, that costs about what FCM's connection costs **[inf]**.
- What an ordinary app can't copy is the system privilege. Without root, a custom ROM or building the app into the
  phone's firmware, an app's connection has to live in a foreground service with its notification. That holds for
  ours, for ntfy's, and for any separate "push app" we could write.
- **Recommendation:** don't build a new transport or a separate push app. Neither would measurably cut radio or CPU use
  for one app. Instead, make the existing line quieter (section 6): mainly, stop the phone's own 15-minute wake-ups, so
  that only the relay's pings wake it, and remember what each network tolerates. Then measure on your Samsung before and
  after.
- **New fact from today's test [emu]:** with Live on, a letter reached a phone in **forced deep Doze**. Android reported
  the app's network as "blocked by Doze, but allowed because of the foreground service" (effective: not blocked).
- **Correction (later the same day):** the "~100 s delay" first reported here was a measuring mistake (it timed a
  field that only changes for relay letters). Timed by the receiver's saved file and notification, a check-in arrived
  in under a second over Wi-Fi, dozing or not. The real problem found instead: a **half-open relay line** (the relay
  had dropped a phone's line while the phone's end still looked open), so letters waited at the relay until the phone
  noticed, up to ~25 minutes in the background. Fixed in 2.5.15 (handoff section 47).

## 1. The existing system (what it actually does)

| Piece | Where | Behaviour |
|---|---|---|
| Live service | `LiveService` | Foreground service, type `connectedDevice`, `START_STICKY`, notification on channel `live` (created `IMPORTANCE_MIN`). Calls `LanSync.setBackgroundListening(true)` when Live is on and paired. Wake lock only while a far pairing is open (renewed every 15 s, lapses by itself). **[src]** |
| Boot | `BootReceiver` → `LiveService.sync` | Restarts the service after a reboot or an app update. `connectedDevice` isn't among the types Android 15 forbids from BOOT_COMPLETED (dataSync, camera, mediaPlayback, phoneCall, mediaProjection, microphone). **[src][docs]** |
| Relay line | `RelayLine` (`PUPLINE2`) | One TCP connection per relay. Hello = magic + ping minutes. The **relay** sends 'p' every N minutes and the phone answers 'q'. N starts at 8 (`LINE_PING_MINUTES`) and climbs 8→12→18→25 after 3 heard pings per step; each climb **reconnects** to announce the new interval. A silent death halves N and caps that network below the failed step. A network change resets to 8. The phone's read timeout is 2N+1 min. Backoff 2 s→5 min. **[src]** |
| Relay side | `PupRelay` | A pinger thread checks lines every 15 s, pings when N has passed, and drops a line silent for N+2 min. An unknown frame type closes the line (relevant for any protocol change). **[src]** |
| Mailbox | `Mailbox`, `PupRelay.post/keep` | AES-GCM sealed letters. The relay keeps the newest SYNC/REPLY per inbox and slot (30 days) until the phone acknowledges it, and acks come only after a successful merge. Claims and post passes are derived from the pairing key, so the relay can't read or forge. **[src]** |
| Receiving | `onLetter` (60 s wake lock) → `takeLetter` → `mergeFromPartner` → `LiveAlerts.receiveInBackground` | Checks sender, recipient and sequence; merges; acks; replies. Alerts are deduplicated by alert id. **[src]** |
| Phone's own timer | `punchLoop` / `nextSlot` / `scheduleWake` → `PunchWakeReceiver` | When relay letters cover every partner, an **exact alarm every 15 min** (`setExactAndAllowWhileIdle`) wakes the phone. It holds a wake lock about 4-5 s and checks the lines (a ping only if a line has been quiet too long). If **any** partner isn't covered by a relay, it falls back to slots every 2-6 min with wake locks up to 75 s. **[src]** |
| Wi-Fi discovery | `startNsd` / `trimDiscovery` | Multicast lock and mDNS for 60 s after going to the background or changing networks, then off when letters cover everyone. **[src]** |
| Live off | `MailCheckJob` | JobScheduler every ~30 min (flex 10 min), any network. Opens the lines for a few seconds, takes letters, closes. Not instant. **[src]** |

Measured on emulator B today (Live on, 1 partner covered, deep Doze) **[emu]**:
- Process state FGS with capability `N` (network). Netpolicy: `blocked=DOZE, allowed=FOREGROUND, effective=NONE`.
- `PUNCH_WAKE` alarms fired in Doze on time (`late 0-1 ms`), each holding `PupTracker:sync` for about 5.5 s.
- Letters arrived and merged while the device stayed in deep IDLE.

## 2. Why UnifiedPush/ntfy were ruled out (from BACKGROUND_SYNC_INVESTIGATION.md, 2.5.9)

- Without FCM, every distributor (ntfy, NextPush, Sunup, ...) keeps its own connection in **its own foreground service
  with a permanent notification**.
- So: the same notification and the same radio wake-ups (one connection either way). On top of that: a second app, a
  second server on the PC behind another forwarded port, endpoint registration to secure, and a second path to test.
- It pays off only when one distributor serves many apps. Nothing found since changes that. Not reopened.

## 3. What an ordinary Android app can and can't do

| Wish | Possible for a sideloaded app? |
|---|---|
| Socket that survives Doze | **Yes, inside a foreground service.** Seen today: Doze's network block is lifted for FGS processes **[emu]**. The docs list FGS network as "No restrictions" **[docs]**. |
| No ongoing notification while connected | **No.** An FGS must post one. The channel can be "minimized". On Android 14+ the user can swipe it away and the service keeps running (**[inf]**, to confirm on your Samsung **[phone]**). |
| Hidden background socket, no FGS | No. Doze's network firewall applies, and the process is frozen or killed within minutes. |
| Restart after force-stop | No. A force-stopped app gets no broadcasts, alarms or jobs until the user opens it. Not even FCM revives a force-stopped app. |
| Restart after reboot | Yes, via BOOT_COMPLETED (`connectedDevice` allowed) **[docs]**. |
| Exempt from Doze like Play Services | Only as a **privileged system app** (in the firmware image, allow-listed in the system config). That needs root or a custom ROM. On Samsung it means unlocking the bootloader (trips Knox, can't be undone, kills Samsung Pay/Secure Folder). Not realistic for partners' phones. |
| Device-owner app | Takes over a factory-reset phone as its manager. Far too invasive for this; no. |
| Hardware keepalive offload (`SocketKeepalive`) | The TCP version is a system API needing `PACKET_KEEPALIVE_OFFLOAD` (privileged). The public variant is only for IPsec NAT-T UDP sockets. An experimental "UDP push over NAT-T socket" hack is conceivable, but it still needs the FGS and mainly saves CPU wake-ups, not radio. **Not recommended.** |
| FGS type | `connectedDevice` (current) needs one of CHANGE_NETWORK_STATE / CHANGE_WIFI_MULTICAST_STATE / ..., which we declare **[src][docs]**. `remoteMessaging` ("transfer text messages from one device to another") is a defensible alternative with no runtime prerequisite. **Never `dataSync`:** apps targeting 35 get 6 h/day max and can't start it at boot **[docs]**. Play review doesn't apply (sideloaded), so no change is needed now. |
| Samsung extras | Battery "Unrestricted" and keeping the app out of "Sleeping apps" matter for a long-lived FGS. The app already hints at this (`live-battery-hint`) **[src]**. How Samsung treats it over days **[phone]**. |

## 4. Requirements (proposed targets, to be measured, not promised)

| Situation | Target | Basis |
|---|---|---|
| Screen off, idle, Live on, Wi-Fi or mobile | Letter shown within ~10 s of reaching the relay | Line is open and the relay forwards immediately **[src]**; FGS network isn't blocked in Doze **[emu]** |
| Battery attributable to Pup Tracker, Live on, quiet day | Measure first. Hoped-for: low single-digit % per 24 h on mobile, less on Wi-Fi | **[inf]**. Must come from Samsung's battery screen / batterystats, not guessed |
| Network switch Wi-Fi↔mobile | Line back within seconds; no burst of short pings afterwards | Network callback already kicks lines **[src]**; the climb from 8 min is the waste |
| Relay PC off/restarting | No retry storm: backoff to 5 min, back within ≤5 min after the relay returns | `BACKOFF_MS` **[src]** (jitter missing, but only 2-8 phones per relay) |
| Process death (not force-stop) | Service restarts (`START_STICKY`), letters kept at the relay meanwhile | **[src]**, timing **[phone]** |
| Force-stop | Nothing until the app is opened; letters wait at the relay (30 days) | Android rule; same as FCM |
| Reboot | Service back after boot | **[src]** |
| Live off | Within ~30 min to hours (Android decides), no ongoing notification | `MailCheckJob` **[src]** |
| Ongoing notification | Acceptable only as minimized/silent | Unavoidable for instant delivery |
| Scope | Pup Tracker only | One app: a shared daemon has nothing to share |

## 5. The three strategies compared

| | 1. Evolve PUPLINE2 | 2. New transport inside the app | 3. Separate push app |
|---|---|---|---|
| Radio wake-ups | Can drop to "only relay pings" (section 6) | Same floor: any always-on TCP/TLS/WebSocket/MQTT link needs the same NAT keepalives | Same as 1 or 2 (still one connection) |
| CPU wake-ups | Phone's 15-min alarm can go | Same | Same, plus IPC to wake Pup Tracker |
| Ongoing notification | Yes (ours) | Yes (ours) | Yes (the push app's), and Pup Tracker still needs to run to merge |
| Doze/OEM survival | FGS: works in Doze **[emu]** | Same | Same or worse (two apps for Samsung to put to sleep) |
| Security | Unchanged, proven | Must re-prove auth, replay, claims | New local API is a new attack surface |
| Work and risk | Small, phone-only, compatible with every relay | Large; migration; could break Wi-Fi/relay sync | Largest; second app to install and update |
| Advantage shown? | **Yes, specific wasted wake-ups identified** | **None found** | **None for one app** |

Protocol overhead isn't the problem. A ping is a 5-byte frame plus the reply, about 2 small TCP segments each way.
WebSocket or MQTT would add bytes, not remove wake-ups. The radio cost is the **number** of wake-ups (each one keeps a
mobile radio in high-power mode for several seconds afterwards), not the bytes **[inf]**. So a "new protocol" can only
win by waking less, and the current one can be made to wake less without changing it.

"Wake hint, then fetch" (section 7 of the brief) would be **worse** here: letters are small and already arrive inside
the wake-up. Splitting them into a hint plus a fetch adds a second round trip on the radio **[inf]**.

## 6. Proposed design: "quiet line" (Strategy 1), in priority order

1. **Watchdog alarm instead of the fixed 15-min wake** (phone only).
   - While relay letters cover every partner and nothing is waiting, don't keep a 15-min slot.
   - Instead keep one alarm at `lastHeard + N + 90 s`. Every relay ping that arrives (the phone is awake for it anyway)
     moves the alarm later.
   - A healthy line never lets it fire. It fires only when a ping is missed, i.e. the line really died, which is exactly
     when a check is needed.
   - Removes up to ~96 phone-initiated wake-ups a day of ~5 s each (~8 min awake per day) **[inf]**.
   - The 2-6 min punch slots stay for partners without a relay (unchanged behaviour).
2. **Remember per network what worked.**
   - Today every network change restarts at 8 min and climbs (8×3, 12×3, 18×3: about 9 extra pings and 3 reconnects,
     ~2 h of shorter pings) **[src]**.
   - Keep the last good interval and ceiling per network kind (Wi-Fi / mobile, plus the network's identity where
     Android gives one without extra permissions), and start there.
   - A silent drop still halves it.
3. **Try longer pings, carefully** (experimental).
   - Allow steps beyond 25 (e.g. 35, 45) where a network has held 25 cleanly for a day.
   - The existing silent-drop fallback is the safety net. The relay already accepts up to 30 in the hello, so 31+ needs
     a relay update.
   - Worth it only if the measurements in §8 show pings dominate.
4. **Skip a ping that traffic already proved** (relay side).
   - Set `lastPing` when any frame goes either way, so a letter delivery counts as a ping.
   - Small gain; needs a relay update, but no phone or protocol change.
5. **Change the interval without reconnecting** (optional).
   - A new frame would need a relay version check first: today's relay **closes the line on any unknown frame** [src].
   - Only 3 reconnects per climb are saved, so low priority. With item 2 the climbs mostly disappear anyway.
6. **Measure it** (needed before and after anything else).
   - A small "line diary": per day, pings heard, reconnects and their causes, silent drops, alarm wake-ups, wake-lock
     milliseconds, letters and their delay from relay to phone.
   - Shown under Settings → Live notifications (debug detail), so your Samsung can report without a USB cable.

Security: items 1-4 change no frames, keys, claims or letters. Item 5 is a new frame, gated by version. All keep
ack-after-merge, sequence checks and per-partner inboxes.

## 7. Failure modes

| Event | Today | With quiet line |
|---|---|---|
| Doze | Line stays usable (FGS) **[emu]**; 15-min alarm keeps firing | Same delivery; alarm fires only if a ping is missed |
| Network dropped the idle connection (NAT timeout) | Found by the next 15-min slot or the read timeout | Found by the watchdog at N+90 s; N halves |
| Wi-Fi↔mobile switch | Network callback kicks lines; pings restart at 8 | Kicks lines; starts at the remembered interval |
| Relay PC off / restarted | Backoff to 5 min; letters kept on disk | Same |
| Process killed (not force-stop) | `START_STICKY` restart; letters wait at the relay | Same |
| Force-stop | Nothing until opened | Same (Android rule) |
| Reboot | BootReceiver restarts Live | Same |
| Samsung sleeping apps / battery limits | Hint in Settings | Same; check after days **[phone]** |
| Ping arrives but the phone sleeps before answering | Relay drops the line after N+2 min; the phone reconnects | Same (watchdog catches it) |

## 8. Proof of concept and phone test plan

**PoC (smallest useful):**
1. Line diary (item 6).
2. Watchdog alarm (item 1) behind a debug switch, so the same build runs A/B.

No relay change, no protocol change.

**Real-phone runs** (your Samsung, then your partner's), each 8-12 h overnight, screen off, Live on, one partner:

1. Wi-Fi, current behaviour. 2. Wi-Fi, watchdog. 3. Mobile data, current. 4. Mobile data, watchdog.
5. Live off, background checks only (baseline for "no ongoing notification").

Collect from each run:
- Samsung Settings → Battery → Pup Tracker % (and screen-off time)
- The line diary
- Optionally, if you connect the phone to the PC: `adb shell dumpsys batterystats --charged com.puptracker.app`
  (wake locks, alarms, mobile radio active time)

Also during the runs:
- Send 3-5 letters spaced through the night to time delivery.
- Switch Wi-Fi off and on once.
- Stop and restart the relay once (you do this step).

Pass criteria:
- No missed or duplicated letters.
- Delivery within ~10 s of the relay.
- Watchdog runs show fewer wake-ups and lower % than current.
- Results repeat on a second night.

## 9. Unknowns, ranked

1. **How much battery Live costs on your Samsung today** (Settings → Battery). If it's already small, items 1-2 are
   polish. If it's large, the diary shows whether pings, alarms or something else dominate.
2. ~~Sender-side delay~~ **Answered:** not real (a measuring mistake; under a second over Wi-Fi). The delay people
   could feel was half-open relay lines, fixed in 2.5.15 (see the correction at the top).
3. How long your carrier and home router keep a quiet connection (decides whether pings can go past 25 min).
4. Whether Samsung keeps the FGS and its network alive over several days with "Unrestricted" battery.
5. Whether a swiped-away Live notification on your Android version keeps the service running **[phone]**.

## 10. Migration

None needed for items 1, 2 and 6: they're phone-only and work with every relay version. Item 4 is relay-only and
backward compatible. Item 5 is the only protocol change; it would ship relay first and be gated by a version byte in
the relay's hello. Rollback: the debug switch, or reinstalling the previous APK (same key).

## 11. Recommendation

- Keep the current architecture (Strategy 1). A ground-up transport or a separate push app hasn't shown any advantage
  that Android would let a normal app realize.
- The one real advantage FCM has, being a privileged system component, isn't available without rooting or reflashing
  the phones.
- Next steps, in order: the line diary and the watchdog alarm (PoC), then a measured night on your Samsung, then
  per-network memory if network switches show up as a cost.
- The watchdog alarm shipped in 2.5.15, together with the half-open line fixes.

Sources: [FGS service types](https://developer.android.com/develop/background-work/services/fgs/service-types),
[FGS timeouts (Android 15)](https://developer.android.com/develop/background-work/services/fgs/timeout),
[Android 15 behaviour changes](https://developer.android.com/about/versions/15/behavior-changes-15),
[Power management details](https://developer.android.com/topic/performance/power/power-details),
[Doze and App Standby](https://developer.android.com/training/monitoring-device-state/doze-standby),
[SocketKeepalive](https://developer.android.com/reference/android/net/SocketKeepalive),
[FCM network configuration](https://firebase.google.com/docs/cloud-messaging/network-configuration),
[FCM heartbeat (community)](https://github.com/joaopedronardari/AndroidHeartBeatFixer).
