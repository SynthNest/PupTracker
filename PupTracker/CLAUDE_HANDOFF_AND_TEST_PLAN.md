# Pup Tracker — Claude Project Handoff & Test Plan

**Document purpose:** Give Claude (or another developer) an accurate handoff for continuing the Pup Tracker Android project. It covers what exists, how it is built and tested, and what is still open. Nothing here claims a test passed unless it was run. §13 is the report from the last development pass.

**Project snapshot:** v2.5.10 (`versionCode 33`)
**Package/application ID:** `com.puptracker.app` (namespace is the same)
**Language mix:** Java (Android shell, reminders, LAN and internet sync), HTML, CSS, vanilla JavaScript (ES2017)
**Architecture:** native Android `WebView` wrapper around a bundled local web app, with a narrow JavaScript bridge.
**Build status:** builds from the command line with the included Gradle wrapper. Debug and release (R8-minified) APKs are produced. Lint is clean. Tested on API 35 and API 33 emulators.
**Data model:** local-first. State lives in WebView `localStorage` (`pup_state_v2`): one relationship as a single state, several (v2.0, up to 8 partners) as a book of private relationships (§27). Optional direct phone-to-phone sync runs over the local Wi-Fi network, or (opt-in, v1.10) straight over the internet between the phones. There is no server.
**Design direction:** dark purple/pink puppy-themed routine tracker with playful, accessible, positive reinforcement.

---

## 1. Project goals and product boundaries

Pup Tracker is a mobile-first routine and task tracker with a puppy-themed visual style:

- An **owner** (role value `organizer`) who sets up tasks and rewards and oversees, and a **pup** (role value `participant`) who completes them, earns the points and sends requests. This owner/pup mode applies only when two paired phones chose different roles (`C.roles`); alone, or paired with the same role, everyone has full and equal controls. The owner never gets control over the pup's safety tools: pause, red, declining, withdrawing and unlinking stay with each person.
- Due dates, reminders and repeating tasks.
- Points, a user-editable reward catalog and a redemption history.
- Puppy avatar, collar colour, themes, sound packs and badges.
- Optional pairing of two Android phones.
- Tools for a consensual power-exchange (D/s) relationship, all built on consent and positive reinforcement:
  - traffic-light check-ins with a one-tap red stop
  - kind notes (praise) with optional bonus points
  - written agreements (rules, hard and soft limits, aftercare) with explicit, withdrawable consent
  - role names such as Dom/sub or Handler/Pup (labels only)
  - consequences (punishments) agreed in advance, which the receiver can accept or decline (v1.3, added at the owner's request)

  Consequences exist only as a consent-first feature (§4.8b): both people must agree to each one beforehand, the receiver can always decline, and red or a pause stops them. Nothing in the app lets one person override the other's stop, pause, limits or consent.

### Product safety and consent requirements

The app focuses on voluntary, mutually agreed routines, positive reinforcement and ordinary accountability. The product enforces this, not just the documentation:

- Each person can **pause their own participation**. This stops their reminders and shows the partner a gentle "taking a break" note. Only that person can resume.
- **Red always means stop.** One tap from the home screen pauses that person immediately, with no confirmation and no reason needed, and the partner sees an alert after the next sync. Only that person can resume.
- **Consent is explicit and withdrawable.** A rule counts only when both people agree to its current wording, a changed rule needs fresh agreement, and either person can withdraw at any time without giving a reason. Limits and aftercare needs belong to the person who set them, and the partner's phone can't change them (enforced again in `applyMerge`).
- **Consequences are opt-in on both sides.** One can only be given if both people agreed to that exact consequence (and its point cost) in advance. The receiver can accept or decline, even after accepting, with no reason needed, and declining returns any points. Nothing can be given while either person is paused or right after the receiver checked in yellow or red, and at most three can be open at once. Calling red sets aside every open consequence for that person.
- Each person can **unlink** at any time without the other's permission. Each phone keeps its own copy of the data.
- Copy avoids shaming. Missed tasks are labelled "Earlier", and the footer reminds users that tasks are agreements, not punishments.
- Notification text is **generic by default**, so task titles don't appear on the lock screen unless the user opts in.
- No analytics, no third-party SDKs and no cloud backup. Nothing leaves the phone except the encrypted sync traffic, which goes directly to the paired phone on the local network.

---

## 2. Repository structure

The project sits in the `PupTracker/` folder of the `SynthNest/PupTracker` repository.

```text
PupTracker/
├── build.gradle                  # AGP 8.7.3
├── settings.gradle
├── gradle.properties
├── gradlew, gradlew.bat, gradle/wrapper/   # Gradle 8.9 wrapper
├── package.json                  # `npm test` → node --test (no dependencies)
├── tests/core.test.js            # 35 Node tests for js/core.js
├── README.md
├── CLAUDE_HANDOFF_AND_TEST_PLAN.md
└── app/
    ├── build.gradle              # SDK 23–35, R8 for release, optional signing, lint config
    ├── proguard-rules.pro        # keeps @JavascriptInterface bridge methods
    └── src/
        ├── main/
        │   ├── AndroidManifest.xml
        │   ├── assets/
        │   │   ├── index.html    # UI markup, CSP, dialogs
        │   │   ├── styles.css
        │   │   └── js/
        │   │       ├── boot-check.js  # ES5: shows "update WebView" if the app can't start
        │   │       ├── core.js        # pure logic (no DOM): state, ledger, recurrence, reminders, validation, backup, sync merge
        │   │       └── app.js         # UI controller + native bridge glue
        │   ├── java/com/puptracker/app/
        │   │   ├── MainActivity.java          # WebView setup, bridge, file picker, insets, back handling
        │   │   ├── ReminderScheduler.java     # alarm set/replace/cancel, snooze, persisted reminder set
        │   │   ├── ReminderReceiver.java      # builds the notification (channel, privacy, actions)
        │   │   ├── ReminderActionReceiver.java# Done / Snooze notification actions
        │   │   ├── BootReceiver.java          # restores alarms after reboot / app update
        │   │   └── sync/
        │   │       ├── SyncCrypto.java        # pairing codes, PBKDF2-HMAC-SHA256, AES-256-GCM
        │   │       ├── SyncProtocol.java      # framed pairing + sync protocol (pure Java, unit-tested)
        │   │       └── LanSync.java           # sockets, mDNS discovery, Android Keystore key wrapping
        │   └── res/  (values, values-v31 splash, drawable + mipmap vector/adaptive icons, xml/data_extraction_rules.xml)
        ├── test/java/com/puptracker/app/sync/SyncProtocolTest.java   # 12 JVM tests
        └── androidTest/java/com/puptracker/app/
            ├── WebUiTest.java       # 12 instrumentation tests (UI via evaluateJavascript)
            └── ReminderTest.java    # 6 instrumentation tests (alarms, boot restore, actions)
```

Git ignores the following, which must never be committed: `build/`, `.gradle/`, `local.properties`, `keystore.properties`, `*.jks`/`*.keystore`, `*.apk`/`*.aab` and `node_modules/`.

### File responsibilities

| File | Responsibility |
|---|---|
| `js/core.js` | Single source of truth for business rules. Loaded as `window.PupCore` in the app and through `require` in Node tests. No DOM, no bridge calls. |
| `js/app.js` | Rendering, dialogs, event handling, sounds, persistence calls and the native bridge. Exposes `window.PupApp` (`onNative`, `handleBack`, `handleSyncRequest`) for Java. |
| `MainActivity.java` | Creates a hardened WebView, injects the bridge, handles the file picker, edge-to-edge insets, the back button and lifecycle. Forwards native events to JS. |
| `ReminderScheduler.java` | Receives the **full** reminder set from JS and replaces all alarms. Validates every entry. Persists the set for boot restore. |
| `LanSync.java` | Local TCP server/client, NSD (mDNS) discovery, pairing state, and the Keystore-wrapped shared key. |

---

## 3. Build configuration

- Android Gradle Plugin `8.7.3` and Gradle `8.9` (wrapper), with JDK 17.
- `compileSdk 35`, `targetSdk 35`, `minSdk 23`.
- `versionCode 2`, `versionName 1.1.0`.
- The release build uses `minifyEnabled true` and `shrinkResources true` (R8). Signing is optional, read from an untracked `keystore.properties`.
- Lint uses `abortOnError true` and `checkReleaseBuilds true`. `GradleDependency` is disabled because test-library versions are pinned on purpose.
- **The shipped app has no third-party dependencies.** Only test code uses JUnit 4.13.2 and AndroidX Test (runner 1.6.2, rules 1.6.1, core 1.6.1, ext-junit 1.2.1).

### Build steps

```bash
npm test                                   # Node ≥21
./gradlew lintDebug testDebugUnitTest assembleDebug assembleRelease
./gradlew connectedDebugAndroidTest        # with an emulator/device attached
```

Build outputs:
- Debug APK: `app/build/outputs/apk/debug/app-debug.apk` (about 114 KB)
- Release APK: `app/build/outputs/apk/release/app-release-unsigned.apk` (about 66 KB). It is `app-release.apk` when `keystore.properties` exists.

To build in Android Studio, open the `PupTracker` folder and run **Build → Build APK(s)**.

---

## 4. Functionality — what actually exists

### 4.1 Navigation
- Sections: **Tasks, Rewards, Check-in, Agreements**, and under More **Progress, Profile, Settings** (see §4.8e and §20; the original tablist was replaced in v1.6).
- The system back button closes an open dialog first, then returns to the Tasks tab, then leaves the app.
- Rotation doesn't recreate the activity because `configChanges` is set.
- Edge-to-edge insets are handled. This is required on Android 15, and the v1 header drew under the status bar there.

### 4.2 Tasks
- Add, edit and delete tasks through a modal dialog with focus management.
- Fields: title (required, up to 80 characters), due date and time (required, validated), points (0–1000 integer), note (up to 300 characters) and repeat.
- Everything is rendered with `textContent` or escaped templates. An HTML-like title shows as text.
- Open tasks are sorted by due time. Overdue tasks are labelled "Earlier".
- Completed items are in a collapsible "Completed (n)" section.
- Deleting is a soft delete (a tombstone). Points already earned stay in the ledger.

### 4.3 Completion and points (ledger)
- `ledger[]` is append-only, with entries of type `complete`, `reopen`, `redeem` or `adjust`.
- Balance, total earned and history come from `foldLedger`.
- A duplicate completion of the same task occurrence is ignored, whether from a double tap, a notification action plus a tap, or both partners completing it offline.
- Reopening a task reverses exactly the points that were awarded.
- Editing the points of a completed task does not change history.

### 4.4 Repeats
- Types:
  - `daily` (every N days)
  - `weekdays` (Monday to Friday)
  - `weekly` (chosen weekdays, every N weeks)
  - `monthly` (every N months, with the day clamped to the month's length, e.g. Jan 31 → Feb 28/29)
- Any repeat can have an end date.
- Due times are *floating local wall-clock times*, and date arithmetic uses civil dates. An 08:00 task stays at 08:00 across DST changes.
- Completing a task creates exactly one next occurrence with the same `seriesId`. Occurrences are de-duplicated by `seriesId + due`.
- Completing late jumps to the next slot after now rather than creating a backlog.

### 4.5 Rewards
- A user-editable catalog (title, emoji, cost) where rewards can be added, edited and deleted.
- Redeeming requires enough balance and asks for confirmation. Redemptions appear in the Progress history.

### 4.6 Progress
- Current and best streak, a "This week" chart, totals and badges (first task, streaks, point milestones, first reward and others).
- A recent activity history.

### 4.7 Personalization and sound
- Name, avatar, collar colour, four themes (berry, lilac, mint, honey) and completion sounds (off, clicker, chime, pop) with a volume setting. The clicker plays the bundled recording `assets/sounds/clicker.mp3` (supplied by the owner) through an `<audio>` element, allowed by `media-src 'self' file:` in the CSP. If it can't play, the synthesized click is used.
- All sounds share a single `AudioContext`.

### 4.8 Reminders and notifications
- `computeReminders(state, now)` in core.js decides what to schedule:
  - It covers open, non-deleted tasks due within 400 days, up to 200 entries.
  - It applies the lead time (0, 5, 10, 15, 30, 60 or 120 minutes, or 1 day).
  - Quiet hours move a reminder to the end of the quiet window.
  - Privacy: generic text (the default) or the task title.
  - Pausing yields no reminders.
- After every change, JS sends the whole set to `setReminders`. `ReminderScheduler` then cancels every alarm that is no longer in the set and sets the rest. Editing, completing, deleting, importing and pausing are therefore all handled by one code path.
- The alarm's identity is the intent data URI `puptracker://reminder/<id>`.
- Timing:
  - Where allowed, alarms use `setExactAndAllowWhileIdle`. That is always the case before Android 12. On Android 12+ the manifest declares `SCHEDULE_EXACT_ALARM`, and the user decides in **Alarms & reminders**. The setting defaults to on for Android 12–13 and off for Android 14+.
  - Without that permission, alarms fall back to `setAndAllowWhileIdle`, which is inexact. On the API 35 emulator the window was about +1.5 minutes.
  - Settings shows the state. When exact alarms are denied, the **Allow precise reminder times** button opens the system screen (`openExactAlarmSettings`).
  - Revoking the permission makes Android drop the app's exact alarms. Android sends no broadcast for that, so the reminders return the next time the app opens. Granting sends `SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED`, and the alarms are rescheduled as exact right away.
- `BootReceiver` reschedules on these broadcasts:
  - `BOOT_COMPLETED`
  - `MY_PACKAGE_REPLACED`
  - `TIMEZONE_CHANGED`
  - `SCHEDULE_EXACT_ALARM_PERMISSION_STATE_CHANGED`
- Time zones: due times are floating local times. `replaceAll` records the zone the set was computed in (`tz` pref). On a zone change, `rescheduleAll` moves each stored reminder to the same local wall-clock time in the new zone (`shiftWallClock`, which is DST-aware), so this works with the app closed. Snoozes are absolute and are not shifted. When the app next opens, JS recomputes the set anyway.
- The notification channel is `pup_task_reminders` (default importance, lock-screen visibility private). A generic public version is used for the lock screen.
- Actions:
  - **Done** queues a completion that JS applies once on the next resume.
  - **Snooze 15 min** reschedules natively.
- Permission:
  - On Android 13+ the app asks once on first run.
  - If the user denies, the app keeps working and Settings shows the state with a button to the system notification settings.
  - If notifications are blocked, `ReminderReceiver` checks this and skips posting.

### 4.8a Check-ins, kind notes and agreements (v1.2)
- **Check-ins** (`addCheckin`) record a colour (green, yellow or red), an optional mood (1–5), optional needs, a note of up to 200 characters, and a `private` flag.
  - Red sets `settings.paused` and logs a `paused` activity. The UI's red button skips any dialog and syncs immediately when paired.
  - Private check-ins are filtered out of `syncPayload` and are not written to the shared activity log.
  - `partnerAlert` returns the partner's latest yellow or red check-in from the last 24 h. The UI shows it as a banner until **Seen** is tapped (stored locally in `pup_alert_seen`), and announces it with a chime and a toast when a sync brings it in.
  - `checkinHistory` gives a 14-day strip showing the most serious colour each day. Only the author can delete a check-in; the tombstone drops the note, needs and mood.
- **Daily check-in reminder** (`settings.checkinReminder` and `checkinTime`):
  - `computeReminders` adds `checkin-YYYYMMDD` for today, or for tomorrow once today's check-in is done or the time has passed. Paused or notifications-off means no reminder.
  - `ReminderReceiver.isCheckin` leaves out the **Done** action, so only "Snooze" appears.
  - The JS adds the pending check-in id to `activeTaskIds`, so a shown or snoozed check-in notification clears once you check in.
- **Kind notes** (`sendNote`) carry text of up to 200 characters, a sticker and 0–50 bonus points.
  - Bonus points are an ordinary `adjust` ledger entry with id `l-<noteId>`, so older app versions can still read the ledger.
  - Only the sender can delete a note, and points already given stay.
- **Agreements** (`saveAgreement`, `respondAgreement`, `deleteAgreement`, `agreementStatus`):
  - Kinds are `rule`, `limit`, `soft-limit` and `aftercare`.
  - Consent is stored per person as `consents[deviceId] = { v, yes, at }`, where `v` is the content version (`updatedAt`) that was agreed to. A wording change bumps `updatedAt`, so older consents no longer count.
  - A rule is active when every current member (you, plus your partner if paired) has `yes` for the current version. Limits and aftercare apply immediately; for them, consent means acknowledgement.
  - Saving unchanged wording keeps existing consent. Only the creator may edit or delete a non-rule item or change its kind.
- **Role names** (`settings.roleNames`, per phone): `ROLE_NAMES` maps the two roles to display labels. Role values (`organizer`/`participant`) and rights are unchanged.

### 4.8b Consequences (v1.3)
- A **consequence agreement** is an agreement with `kind: "consequence"` and `points` (0–50). Like a rule it is shared (`SHARED_KINDS`): either person can edit it, and it is active only when both agree to the current version. Changing the wording or the points needs fresh agreement.
- `giveConsequence(state, agreementId, { reason }, ctx)` creates a record in `state.consequences` with `status: "pending"`. It copies the title, details and points from the agreement at that moment. It is refused when:
  - the agreement is not an active consequence;
  - there is no partner, either person is paused, or `partnerAlert` shows a yellow or red check-in from the last 24 h (`canGiveConsequence` gives the reason for the UI);
  - the receiver already has 3 open (pending or accepted) consequences.
- `respondConsequence(state, id, action, ctx)`:
  - the receiver can `accept` (pending → accepted), `done` (accepted → done) or `decline` (pending or accepted → declined);
  - the giver can `cancel` ("Let it go": pending or accepted → cancelled).
- **Points:** accepting adds an `adjust` ledger entry `l-q-<id>` for minus the points, capped at the current balance so it never goes below zero. If the consequence then ends declined or cancelled, `reconcileConsequencePoints` adds a refund `l-qr-<id>`. The ids are derived from the consequence id, and `applyMerge` runs the reconcile too, so if one phone accepts while the other lets it go, both phones converge and no points are lost.
- **Red check-in:** `addCheckin` with red declines every open consequence for that person and returns the points (`setAside` in the result).
- Only the giver can remove a closed one from the list (`deleteConsequence`; the tombstone drops the reason and details).
- The UI is in the Agreements tab: a "Consequences" panel shows open ones and those closed in the last 14 days, and consequence agreements have a **Give** button when paired. An incoming one plays a chime and shows a toast. Both people have the same buttons whatever their role names.

### 4.8c Owner/pup roles, separate points, requests and deductions (v1.4)
- **Mode** (`roles(state)`): `solo` (not paired, `pup` = self), `owner-pup` (paired, one `organizer` and one `participant`, read from `members[id].role`), or `equal`. `canManage` (tasks and rewards) is the owner only in `owner-pup` mode.
- **Separate points:** each ledger entry has `for` (the person whose points it is). `forOf(e) = e.for || e.by`. `foldLedger(ledger, who)` totals only that person, while the `done` map stays global. `summary`, `dailyCounts`, `streaks` and `badges` take a person, which defaults to `pointsPerson(state)` (the pup on the owner's phone, otherwise yourself).
  - Completions credit `task.assignee` (set to the pup on new owner tasks) or `earnerFor(state, by)`. Reopens credit the original entry's person. Note bonuses go to `note.to`, and consequence charges and refunds to `q.to`.
  - `assignLedgerOwners` fills `for` on pre-1.4 note bonuses and consequence charges after load, import and merge.
- **Role lock (v1.6.1):** the first time `roles(state)` comes out `owner-pup`, `settleRoles` stores `partner.lock = { owner, pup, at }` on that phone. `settleRoles` runs after `applyMerge`, `applyData` (backup import), `loadState`, pairing and reset.
  - While the lock stands, `roleOf` reads roles from the lock, not from `members` or the profile. A partner's member record saying otherwise changes nothing.
  - `settleRoles` also forces this phone's own `profile.role` back to its locked role.
  - `roleChangeBlocked` greys out the role picker with the reason.
  - `forgetPartner` (unlink, or Android reporting no pairing on start) clears the partner and lock and sets the role to `solo` ("Just me").
  - Equals (no owner/pup split yet) can still pick roles after pairing; the lock forms when one is owner and the other pup.
  - On a new pairing, the peer's announced role replaces any role left in `members` from an earlier pairing.
  - Limit: rules are checked by the phone doing the action. A modified app on the pup's phone could still send changes the owner's phone merges; the lock stops role changes through the app itself.
- **Owner/pup rules:** only the owner adds, edits or deletes tasks and rewards, gives consequences, attaches bonus points to notes, and deducts. The pup can't redeem directly (`redeemReward` returns `reason: "request"`) and asks instead. The owner can tick a task on the pup's behalf, and the points still go to the pup.
- **Requests** (`sendRequest`, `answerRequest`, `withdrawRequest`): kinds are `reward`, `permission`, `task` and `attention`; status is pending → approved, declined or withdrawn.
  - Approving a reward checks the pup's balance and adds a `redeem` entry `l-rq-<id>`. If the request ends up not approved after a conflicting merge, `reconcileConsequencePoints` refunds it (`l-rqr-<id>`).
  - The UI's "Add as task" opens the task dialog prefilled and approves the request on save. At most 10 can be pending per person.
- **Deductions** (`canDeduct`, `deductPoints`): need an active `deduction` agreement, whose `points` is the most one deduction may take (1–50).
  - Only the owner, and only in owner/pup mode. Blocked by the same readiness checks as consequences (`partnerReadiness`: either person paused, or the pup yellow or red in the last 24 h). At most 3 per 24 h.
  - A reason is required, the amount is capped at the pup's balance, and the ledger id is `l-d-…`. The pup gets a toast with the reason.
- **UI:**
  - **Owner home:** an overview of the pup (avatar, latest check-in, a "requests waiting" button, open consequences) and "Wren: N pts".
  - **Tasks tab:** a Requests panel (Ask button for the pup; Approve or Decline for the owner) and role-aware titles. Edit and Add are hidden from the pup.
  - **Rewards tab:** the pup sees "Ask for it"; the owner sees no redeem button.
  - **Profile page** (Together before v1.6.2): explains the current mode, including when both chose the same role.
- **Sync:** `SYNC_FORMAT` is now `pup-tracker-sync-v2`. A v1 payload gets "Your partner's Pup Tracker is an older version…", so 1.3 and 1.4 phones never merge points with different rules. Storage and backups stay `schemaVersion` 2: the new fields are optional.

### 4.8d Avatars and photos (v1.5)
- **Looks:** `AVATARS` (pup looks) and `OWNER_AVATARS`; `ALL_AVATARS` is what validation accepts, so anyone may use either set. Settings lists the set for your own role first. Choosing the owner role swaps an untouched 🐶 for 👑, and back.
- **Style:** `frame` is `auto` | `collar` | `ring` | `plain`; `auto` means a ring for `organizer` and a collar otherwise. `collar` is the colour of either (now also black and silver). `badge` is one of `AVATAR_BADGES` ("" = none). `C.avatarLook(p, role)` resolves all of this with safe fallbacks.
- **Photo:** `profile.photo` is "" or a data URL that passes `C.validPhoto`: `data:image/(jpeg|png|webp);base64,…`, at most `LIMITS.photo` (60 000) characters. Nothing else (links, SVG, `javascript:`) is accepted, so it can safely go in an `img src`.
  - Android: `AndroidBridge.pickPhoto()` opens the system photo picker (`ACTION_PICK_IMAGES` on API 33+, otherwise `ACTION_OPEN_DOCUMENT`; no storage permission). `PhotoCrop` decodes with a sample size, applies the EXIF orientation, crops a square (35 % from the top for portraits), scales it to 160 px and encodes JPEG, lowering the quality until it fits. The result arrives as the `photoPicked` event.
  - Browser: a hidden file input, then `createImageBitmap` and a canvas do the same crop.
- **Sync:** `members[id]` now carries `collar`, `frame`, `badge` and `photo` (about 4–10 KB). `cleanMembers` drops anything invalid. The sync format is unchanged: a 1.4 phone just shows the default avatar for looks it doesn't know.

### 4.8e Clicker, Live notifications and the bottom bar (v1.6)
- **Clicks** are notes with `clicks` (1–20), so they sync, merge and show in the notes list with no new list. `sendNote` accepts an empty text when `clicks > 0`.
  - `canClick`: needs a partner. In owner/pup mode only the owner clicks. A paused receiver can't be clicked.
  - The home screen batches quick taps (1.2 s after the last one) into one note, then calls `syncSoon()`, skipping the usual 4 s wait.
  - On the receiving phone, `announceIncoming` plays the clicker n times (at most 10), vibrates (`VIBRATE`) and shows a toast. Clicks merged from the Live inbox (`opts.away`) don't replay the sound.
- **Self-clicks:** agreement kind `selfclick` (shared, both must agree). Its `points` (0–50) is the price of one self-click.
  - `canSelfClick` and `selfClick`: the owner can't self-click. In owner/pup mode a pup needs an active agreement. Solo, or equals without an agreement, it's free and nothing is logged.
  - A paid self-click adds a ledger entry `l-sc-…` (`adjust`, negative points) and an activity entry.
- **Partner alerts:** `alertsFor(state, partnerId, now)` lists, newest first and at most 40, what this phone did for the partner in the last 24 h:
  - notes and clicks;
  - pending requests, and answers to the partner's requests;
  - consequences given, and answers to the partner's consequences;
  - deductions;
  - yellow and red check-ins (never private ones);
  - new tasks assigned to the partner (the first task of a series only, not later repeats);
  - shared agreements waiting for the partner.

  Each alert has a stable `id` (e.g. `n:<noteId>`, `ra:<requestId>:<status>`). `syncPayload` adds them as a top-level `alerts` array, which the web app's validation ignores.
- **Live notifications** (`settings.live`, per phone; Android only):
  - `AndroidBridge.setLive` stores the on/off switch, privacy, sound and quiet hours in prefs `pup_live`, and starts or stops `LiveService`.
  - `LiveService` is a foreground service (`connectedDevice` type; `FOREGROUND_SERVICE_CONNECTED_DEVICE` plus `CHANGE_NETWORK_STATE`/`CHANGE_WIFI_MULTICAST_STATE`). It shows a minimum-importance "Live notifications are on" notification and calls `LanSync.setBackgroundListening(true)`, so the server and mDNS keep running after `onPause`. It is started from `onResume`, from `setLive`, and from `BootReceiver` (boot and package replaced), and restarts as `START_STICKY`.
  - `LanSync` now belongs to the process (`SyncHub.lanSync`). `SyncHub.mergeFromPartner` hands the payload to the page when the activity is resumed (`MainActivity.mergeInPage`). Otherwise `LiveAlerts.receiveInBackground` takes it.
  - `receiveInBackground` keeps the newest partner payload as `files/live-inbox.json` (each payload is the partner's full shared state). It replies with `files/live-snapshot.json`, our last payload, which the page pushes 1.5 s after each save. Then it posts one notification per unseen alert.
  - Alerts are posted on channels `clicks` (clicker sound from `res/raw/clicker.mp3`, vibration), `partner`, and `partner_quiet` (during quiet hours; yellow and red ignore quiet hours). The text follows `notificationPrivacy`: generic shows "Something new from Alex" or "🔔 Click!".
  - Seen alert ids are kept for 3 days in prefs `pup_live_seen`. Ids in payloads handled while the app is open (and in our own sync replies) are marked seen without a notification, so nothing is announced twice.
  - On resume the page calls `takeInbox()` and merges it, and `LiveAlerts.clearPosted` removes the partner notifications.
- **Sync format** is now `pup-tracker-sync-v3`, because older phones reject clicks with empty text and the `selfclick` kind. v1 and v2 get "older version"; a higher version gets "newer version".
- **Navigation:** a fixed bottom bar (`#bottom-nav`) with Tasks, Rewards, Check-in (`#tab-connect`), Agreements and More. More opens `#more-menu` with Progress (`#tab-history`), Profile (`#tab-profile`, Together before v1.6.2) and Settings.
  - The More button shows the current More section, and buttons use `aria-current="page"`. `handleBack` closes the menu first.
  - Choosing a section scrolls to it (Tasks scrolls to the top). The bar hides while a text field has focus, and toasts sit above it.

### 4.9 Persistence and migration
- State is stored under `localStorage["pup_state_v2"]` with `schemaVersion 2`.
- On first run, the v1 keys (`pup_tasks`, `pup_settings`, `pup_points`) are migrated to v2. The aggregate v1 points become one `adjust` ledger entry. The v1 keys are left in place.
- A corrupt saved state is kept under a `pup_state_corrupt_*` key and the app starts fresh instead of crashing.

### 4.10 Backup and restore
- Export uses the Android `ACTION_CREATE_DOCUMENT` file picker (the browser preview downloads instead). The format is `pup-tracker-backup-v2`.
- Import uses `ACTION_OPEN_DOCUMENT`, with a 10 MB limit.
- `parseBackup` validates every field (types, ranges, ids, dates and ledger references). It is all-or-nothing: an invalid file changes nothing and lists the first problems.
- A confirmation dialog shows what will be replaced. v1 backups are accepted and migrated.

### 4.11 Pairing (optional; Phase 2; in Settings since v1.6.2)
See §6 for the design decision and §7 for the security model.
- **Pairing:**
  1. Phone A shows a code and its Wi-Fi address.
  2. Phone B enters both.
  3. The phones derive a pairing key and exchange a random 256-bit shared key, encrypted.
  4. Each phone wraps the shared key with a non-exportable Android Keystore AES key.
- **Sync:**
  - Runs automatically about 4 s after any change while paired, or when the user taps **Sync now**.
  - The phones exchange encrypted payloads and both merge with the same deterministic rules, so they converge.
- **Discovery:** NSD/mDNS (`_puptracker._tcp`) finds the partner's current address. The address can also be typed by hand as `ip[:port]`.
- **Pause:** shared through member records. The partner sees "<name> is taking a break".
- **Unlink:** either side can unlink. This deletes the key and stops the server immediately.

---

## 5. Data model (v2)

```js
{
  schemaVersion: 2,
  deviceId: "d-…",                        // random per install
  profile:  { name, role: "solo"|"organizer"|"participant", avatar, collar, theme,
              frame: "auto"|"collar"|"ring"|"plain", badge, photo: "" | "data:image/jpeg;base64,…" },
  settings: { sound, volume, notifications, leadMinutes, quietEnabled, quietStart, quietEnd,
              notificationPrivacy: "generic"|"detailed", paused, pausedAt, live: boolean /* v1.6 */ },
  tasks: [{ id, seriesId, title, due: "YYYY-MM-DDTHH:MM", points, note,
            repeat: { freq: "none"|"daily"|"weekdays"|"weekly"|"monthly", interval, days: [0-6], until },
            createdAt, updatedAt, updatedBy, deleted }],
  ledger:  [{ id, at, by, type: "complete"|"reopen"|"redeem"|"adjust", taskId?, due?, points, rewardId?, note? }],
  rewards: [{ id, title, emoji, cost, description, updatedAt, updatedBy, deleted }],
  activity:[{ id, at, by, type, ref, text }],
  members: { [deviceId]: { name, role, avatar, collar, frame, badge, photo, paused, updatedAt } },
  partner: null | { deviceId, name, role, pairedAt, lock?: { owner, pup, at } /* v1.6.1: roles locked while paired */ },
  // v1.2 additions (optional in backups and sync payloads, so v1.1 data and partners still work):
  checkins:   [{ id, at, by, color: "green"|"yellow"|"red", mood: 0-5, needs: [..NEEDS], note, private,
                 updatedAt, updatedBy, deleted }],
  notes:      [{ id, at, by, to, text, emoji, points: 0-50, clicks?: 1-20 /* v1.6: a click; text may then be "" */, updatedAt, updatedBy, deleted }],
  agreements: [{ id, kind: "rule"|"limit"|"soft-limit"|"aftercare", title, details, reviewOn: ""|"YYYY-MM-DD",
                 createdAt, createdBy, updatedAt, updatedBy, deleted, consents: { [deviceId]: { v, yes, at } } }],
  // v1.3: agreements may also have kind "consequence" and every agreement carries points (0-50, non-zero only for consequences).
  consequences: [{ id, at, by, to, agreementId, title, details, points: 0-50, reason,
                   status: "pending"|"accepted"|"declined"|"done"|"cancelled", updatedAt, updatedBy, deleted }],
  // v1.4: ledger entries may carry `for` (whose points), tasks may carry `assignee`, agreements may be kind "deduction".
  requests: [{ id, at, by, to, kind: "reward"|"permission"|"task"|"attention", text, rewardId, title, cost,
               status: "pending"|"approved"|"declined"|"withdrawn", reply, updatedAt, updatedBy, deleted }]
}
```

`settings` also gained `roleNames`, `checkinReminder` and `checkinTime`.

**Why `schemaVersion` stays 2:** the v1.2 additions are purely additive and optional.
- v1.1 ignores the unknown keys in backups and sync payloads.
- v1.2 treats missing lists as empty, and merging with a v1.1 partner keeps local items (`mergeById` union).
- Bonus points use the existing `adjust` ledger type.

Two phones on different versions therefore keep syncing; the v1.1 phone just doesn't see the new features. This is covered by the test "new collections survive backup round trip and are optional for older data".

**v1.3 compatibility:** the `consequences` list is optional in the same way. A v1.2 phone, however, rejects an agreement whose kind is `consequence`, so once a consequence agreement exists **both phones must run v1.3** for sync to work. No v1.2 build was ever installed on a real phone, so this was accepted.

A task is complete when the ledger folds to "completed" for that task and occurrence. Completion is never only a mutable boolean.

The starter tasks and rewards use fixed ids (`t-starter-*` and `r-starter-*`), so two freshly installed phones don't duplicate them when paired.

---

## 6. Phase 2 backend decision: Supabase vs Firebase vs direct LAN sync

The original plan asked for an evaluation of Supabase and Firebase. Both were evaluated:

| | Supabase | Firebase | Direct LAN sync (chosen) |
|---|---|---|---|
| Accounts and recovery | Built-in auth (email, OAuth) | Built-in auth | Not needed. The pairing code is the trust ceremony. |
| Realtime sync | Postgres changes / Realtime | Firestore listeners | When both apps are open on the same Wi-Fi |
| Authorization | Row-level security policies | Security rules | Only the two phones holding the key |
| Export and deletion | SQL / API | Console / API | Already local: backup export and Unlink |
| Cost and operations | Free tier, then paid; a project to run | Free tier, then paid; Google project | Free, nothing to operate |
| Third parties | Supabase (data held off-device) | Google (data held off-device) | None |
| Works away from home | Yes | Yes | No. Same network only. |

**Decision:** the project owner explicitly asked for no third-party services ("free to use and local"). Supabase and Firebase were therefore **rejected**, and Phase 2 is a direct, end-to-end encrypted phone-to-phone sync on the local network.

The trade-off is that partners only sync when both apps are open on the same Wi-Fi. Internet-wide sync would require a server, either self-hosted or third-party, and that decision belongs to the owner.

The proposed logical entities map onto the local model:
- `tasks` and `task_occurrences` become `tasks`, linked by `seriesId`.
- `task_completions` and `reward_redemptions` become `ledger`.
- `reward_catalog` becomes `rewards`.
- `activity_events` becomes `activity`.
- `group_members` becomes `members` and `partner`.
- `invitations` become single-use pairing codes.
- `consent_preferences` become `settings.paused` and `notificationPrivacy`.

### Merge rules (`mergeShared` in core.js)
- **tasks** and **rewards:** last writer wins per `id`, using `(updatedAt, updatedBy)`. Deletions are tombstones, so they propagate. Duplicate routine occurrences (same `seriesId + due`, different id) are collapsed deterministically.
- **ledger** and **activity:** union by `id`, sorted deterministically. Duplicate completions of one occurrence are ignored when folding.
- **members:** last writer wins per device. Each phone only writes its own member record, so nobody can un-pause the other person.
- **checkins** and **notes:** last writer wins per id, with tombstones; the newest 1000 and 500 are kept.
- **agreements:** wording is last writer wins (`newer`), and `consents` are merged per person (the latest `at` wins), so agreeing and editing at the same time can't lose either decision. `applyMerge` then restores this phone's own consent entries, and its own limits and aftercare items, from local state. Partner data can't change them.
- **requests:** last writer wins per id, with tombstones; the newest 500 are kept. Reward refunds are reconciled after the merge.
- **consequences:** last writer wins per id, with tombstones; the newest 500 are kept. After merging, `reconcileConsequencePoints` adds any missing refund, so conflicting answers from the two phones never lose points.
- Both phones run the same pure function on the union, so they converge. Unit tests cover this, and §13 records it on two emulators.

---

## 7. Security and privacy (status of each requirement)

| # | Requirement | Status |
|---|---|---|
| 1 | No privileged secrets in the APK or JS | ✅ There are none. The pairing key is derived per pairing, and the shared key lives only in Keystore-wrapped preferences. |
| 2 | Trusted authentication and authorization | ✅ for the LAN design. Only a phone that holds the 256-bit shared key can sync. Pairing requires the single-use code. |
| 3 | A participant only accesses groups they joined | ✅ A phone has at most one partner. Payloads from any other device id are rejected (`unknown-device`). |
| 4 | Organizer can't reach unrelated accounts | ✅ There are no accounts. Roles are labels only. |
| 5 | Invitation tokens random, single-use and expiring | ✅ 12 characters from a 32-symbol alphabet (60 bits) via `SecureRandom`. Valid for 10 minutes, single use, invalidated after 5 wrong attempts. Stretched with PBKDF2-HMAC-SHA256 (120k iterations) and the host's random nonce. |
| 6 | No task data to analytics | ✅ No analytics or third-party SDKs. The WebView has `setBlockNetworkLoads(true)`, and CSP `connect-src 'none'`. |
| 7 | Generic or configurable lock-screen notifications | ✅ Generic by default, channel visibility private, and a generic public version. |
| 8 | Export and deletion | ✅ Backup export, Unlink, and Settings → Reset. Android cloud and device-transfer backup are disabled (`allowBackup=false` plus `dataExtractionRules`). |
| 9 | Validate all data where it is trusted | ✅ Backups and sync payloads are fully validated (`validateData` / `validateSyncPayload`) before merging. Native code validates every bridge argument (id regex, time window, counts, sizes, file names). |
| 10 | Audit trail in shared mode | ✅ The `activity` log (created, edited, completed, deleted, redeemed, paused, paired, unlinked, with device id) syncs between partners. |
| 11 | Pause, leave and revoke understandable | ✅ "Take a break" card, the Unlink button, and Cancel on a pairing code. Plain-language copy. |
| 12 | No arbitrary remote content in the bridged WebView | ✅ Assets only. Non-asset requests get a 403 from `shouldInterceptRequest`. Navigation outside the asset root is blocked. File and content access is off. The bridge checks the `pageTrusted` flag on every call. |

### Sync transport details
- TCP on port 47391. If that port is busy, the OS picks a free one.
- Only private, link-local or loopback IPv4 peers are accepted (loopback only in debug builds). Both the client target and the server's remote address are checked.
- Frames are length-prefixed with a 16 MB maximum.
- Every frame after the hello is AES-256-GCM with a random 96-bit IV. The associated data binds the message type and the server's nonce, which stops replay across sessions.
- `PBKDF2` is implemented by hand because API 23–25 don't provide `PBKDF2WithHmacSHA256`. It is verified against the RFC 7914 test vector and the JDK implementation.
- **Not protected against:** someone who learns the 12-character code while it is on screen and races the real partner on the same network. Mitigations: the code is single use, valid for 10 minutes, limited to 5 attempts, and the screen asks the user to keep it private. An attacker on the network can also see that two phones are talking and the traffic sizes, but not the content.

---

## 8. Testing strategy (as implemented)

**A. JavaScript unit tests.** `tests/core.test.js` uses Node's built-in runner with no dependencies. It pins `TZ=America/New_York` so DST cases are deterministic. It covers:
- dates and validation
- CRUD
- the ledger and double completion
- rewards
- every repeat type, month and year ends, and the DST spring-forward and fall-back days
- reminders, lead time, quiet hours, privacy and pause
- backup round trip and rejection cases
- v1 migration and `loadState` corruption handling
- summary, streaks and badges
- sync merge convergence, last-writer-wins, tombstones and shared pause
- no duplication of starter tasks
- native Done actions
- check-ins: red pauses only the caller, private check-ins never sync, history, the daily reminder (including DST)
- kind notes and bonus points through the `adjust` ledger
- agreements: both-must-agree, a change needs re-agreement, withdrawal, review dates, creator-only limits, rejection of forged partner data, commutative merge
- compatibility of the new lists with v1.1 backups and partners

**B. JVM unit tests.** `SyncProtocolTest` covers:
- code generation and normalization
- PBKDF2 against the RFC 7914 vector and the JDK
- GCM tamper and associated-data checks
- the full pairing and sync over piped streams
- wrong code, wrong key, oversized frames and replay

**C. Instrumentation tests**, which run on a device or emulator:
- `WebUiTest` drives the real WebView through `evaluateJavascript`. Espresso-Web needs `unsafe-eval`, which the CSP deliberately forbids. It covers:
  - launch and tabs
  - add, edit, complete and delete through the UI
  - validation errors and HTML escaping
  - persistence across activity recreation
  - backup import with confirmation, and rejection of an invalid backup
  - the back button closing dialogs
  - the sync bridge status
- `ReminderTest` covers:
  - alarms set, replaced and cancelled through the bridge
  - boot restore
  - time-zone change while closed (same local time) and the DST-aware wall-clock shift
  - exact alarms used where allowed
  - invalid entries ignored
  - the Done action queued and applied once
  - Snooze rescheduling
  - a check-in reminder shows only the "later" action
- `WebUiTest` also covers:
  - one-tap red, which pauses without a dialog
  - a check-in with needs (HTML shown as text)
  - a kind note adding points
  - adding an agreement, including its validation

**D. Manual matrix** (results in §13):

| Device/API | Focus |
|---|---|
| Emulator, Android 15 / API 35 (WebView 124) | Primary: edge-to-edge, permission flow, v1→v2 upgrade, pairing host |
| Emulator, Android 13 / API 33 (WebView 109) | Runtime notification permission, pairing joiner |
| API 23–31, physical devices | **Not tested in this pass.** |

---

## 9. Acceptance test cases

These are the original cases. Results for this pass are in §13.3.

**UI and navigation:** launch without a blank WebView, switch tabs, rotate, small screen and large font, TalkBack and keyboard.
**Task CRUD:** add with all fields, ordering, edit persists, delete, blank title rejected, points range, HTML in the title shows as text, persists after relaunch.
**Completion and points:** +10 once, reopen −10 once, rapid toggling, edit points on a completed task, delete a completed task, reset.
**Recurrence:** daily +1 day, weekly +7 days, history kept, new occurrence open, month/year end and DST, exactly one next occurrence.
**Notifications:**
- grant permission and receive a notification
- deny and keep working
- grant later
- editing the due time replaces the reminder
- completing or deleting cancels it
- data survives a force-stop
- reminders survive a reboot
- Doze accuracy

**Backup/restore:** export, clear, import, malformed JSON, structurally invalid data, re-export compare.
**Privacy and consent:** pause messaging, no shaming, no network in local mode, lock-screen privacy, unlink without the organizer.

---

## 10. Architecture roadmap

- **Phase 1 — stabilize the local app:** ✅ done. Logic is separated into `core.js`, with schema validation and v1 migration, a completion ledger, a single replace-all reminder path with boot restore, three automated test layers, and APKs built and run.
- **Phase 2 — shared accounts:** ✅ done as **local pairing** (see §6). The Supabase/Firebase comparison was made, and both were rejected at the owner's request. Optional future work: internet sync through a self-hosted relay that only ever sees ciphertext (the existing encrypted payloads could be reused).
- **Phase 3 — product polish:** ✅ mostly done. Reward creator and redemption, profile, collars, themes, sound packs, badges, lead times, quiet hours, notification privacy, weekly summary, accessibility pass, app icon and splash, R8 release and signing setup. **Not done:** localization (strings are not yet externalized), Play Store listing assets and policy forms.

---

## 11. Instructions to Claude: how to continue

1. Read this handoff and inspect the files before editing. Business rules belong in `js/core.js`, with a Node test alongside.
2. Run `npm test` and `./gradlew lintDebug testDebugUnitTest assembleDebug` before and after changes. Run `connectedDebugAndroidTest` on an emulator for UI and native changes.
3. Never claim a test passed unless it was run. Record the API level and device for manual tests.
4. Keep the shipped APK free of third-party libraries and network access, except LAN sync, unless the owner decides otherwise.
5. If the sync payload or the stored schema changes, bump `SCHEMA_VERSION` / the protocol version, add a migration and test both directions.
6. Keep the dark purple/pink puppy aesthetic and the consent and pause principles in §1.

### Required completion report
At the end of each development pass, report:
- files changed
- features added or fixed
- the exact build command and its result
- the APK path
- devices and API levels tested
- automated test results
- manual test cases passed, failed or not run
- known remaining defects
- any setup or secrets the owner must provide

---

## 12. Status summary

| Capability | Status |
|---|---|
| Puppy-themed UI, themes, avatar, collars, sounds | ✅ Implemented, tested on emulators |
| Native WebView wrapper (hardened) | ✅ |
| Add, edit and delete tasks with validation | ✅ Unit and instrumentation tests |
| Points ledger (no double award) | ✅ |
| Repeats: daily, weekdays, weekly (days and interval), monthly, end date | ✅ Includes DST and month/year-end tests |
| Reminder lead time, quiet hours, privacy | ✅ |
| Notification Done and Snooze actions | ✅ Instrumentation test |
| Reboot and app-update reminder restore | ✅ Instrumentation test plus a real `adb reboot` (API 33) |
| Exact reminder times, time-zone changes while closed | ✅ Instrumentation tests plus manual checks (§13.8) |
| Continuous integration | ✅ GitHub Actions: `.github/workflows/android.yml` (npm test, lint, JVM tests, debug and release builds) |
| Reward catalog editor and redemption | ✅ |
| Progress: streaks, weekly chart, badges, history | ✅ |
| Backup export/import (validated, all-or-nothing, v1 compatible) | ✅ |
| v1 → v2 data migration | ✅ Unit test plus a manual upgrade from the real v1 APK |
| Organizer/participant roles | ✅ Labels; equal rights |
| Pairing and invitations | ✅ LAN pairing code |
| Sync between two phones | ✅ Same Wi-Fi, end-to-end encrypted, tested on two emulators |
| Pause and unlink controls | ✅ |
| Traffic-light check-ins with one-tap red stop, private check-ins, daily check-in reminder | ✅ Unit, instrumentation and two-emulator tests (§14) |
| Kind notes with bonus points | ✅ |
| Agreements (rules, hard and soft limits, aftercare) with withdrawable consent | ✅ |
| Role names (Dom/sub, Handler/Pup, …) | ✅ Labels only |
| Cloud backend, internet sync, accounts | ❌ Not implemented, by decision (§6) |
| Localization | ❌ English only; strings are not externalized |
| Signed release APK | ⚙️ Configured. The owner must create a keystore (see README). |

---

## 13. Development pass report — 2026-12-04

### 13.1 Build
- Tooling: JDK 17.0.21 (Temurin), Android SDK (platform 35, build-tools 35), Gradle 8.9 wrapper, Node 22.12.
- Command:

  ```bash
  npm test
  ./gradlew lintDebug testDebugUnitTest assembleDebug assembleRelease connectedDebugAndroidTest
  ```

- Result: **BUILD SUCCESSFUL**. Lint reports **no issues found**. All tests pass (counts in 13.4).
- APKs:
  - `app/build/outputs/apk/debug/app-debug.apk`
  - `app/build/outputs/apk/release/app-release-unsigned.apk`

### 13.2 Devices
- Android 15 / API 35 emulator (`PupTest35`, x86_64, Google APIs, WebView 124)
- Android 13 / API 33 emulator (`PupTest33`, x86_64, Google APIs, WebView 109)
- No physical devices were tested.

### 13.3 Manual test results

| Case | Result |
|---|---|
| Baseline: built the original v1 APK unchanged | ✅ Built. Found a defect: on Android 15 the header drew under the status bar (fixed in v1.1). |
| v1 → v2 upgrade (install v1, add data, install v1.1 over it) | ✅ API 35. 25 points kept, completed tasks kept, "upgraded" toast shown, data kept after force-stop. |
| Launch, all tabs, no blank WebView | ✅ API 35 and API 33 |
| Notification permission prompt; **Don't allow** | ✅ API 35. The app stays usable and Settings shows that notifications are off. |
| Pairing: A (API 35) shows a code; B (API 33) enters the address and code | ✅ Both show "Paired with Pup". The first sync merged both sides (A 25 + B 15 = 40 points and the same task list on both). |
| Sync B → A after pairing | ✅ "Synced just now". B's pause appeared on A ("Pup is taking a break"). |
| Sync A → B after pairing | ✅ A's resume cleared the break note on B. |
| Wrong address or unreachable partner | ✅ Clear error ("Couldn't reach that phone…"). The UI recovers. |
| Rotation, export through DocumentsUI, real reboot, real delivered notification, TalkBack, large font | First pass: not run. All but TalkBack were run in the second pass (§13.8). |
| Doze/battery-saver timing | First pass: not run. Passed in the second pass (§13.8). |

**Emulator networking note:** two emulators can't reach each other's guest IPs, so the pairing test used `adb forward` (host 47391 → A, host 47392 → B), with each phone pointed at `10.0.2.2:<port>`. Debug builds accept loopback and the emulator gateway. On real Wi-Fi, the address shown on the partner's screen is used directly, and mDNS fills it in automatically.

### 13.4 Automated test results
- `npm test`: **35/35 passed**
- `testDebugUnitTest` (`SyncProtocolTest`): **12/12 passed**
- `connectedDebugAndroidTest`: **18/18 passed on API 35** and **18/18 passed on API 33** (WebUiTest 12, ReminderTest 6).
- The first run in this pass had 1 failure on each emulator: `syncStatusIsAvailableAndUnpaired` assumed the device was unpaired, but a pairing was left over from the manual test. The test setup now unpairs first (`AndroidBridge.unpair()`), and the rerun passed.

### 13.5 Defects found and fixed during testing
- Android 15 edge-to-edge overlap in v1 → fixed with insets.
- Sync merge could order tasks differently on the two phones → fixed with a deterministic sort and copy-on-tombstone.
- Lint `NewApi`: `areNotificationsEnabled` on API 23 → guarded.
- Pairing two fresh installs duplicated the three starter tasks and rewards → fixed with fixed starter ids, plus a regression test.
- A partner address typed into the field was lost if the screen re-rendered before **Sync now** → it is now saved when the field changes.
- A non-default partner port was dropped from the field, so **Sync now** reset it to 47391 → the port is now shown and kept.
- LAN sync failures were silent in logcat → they now log the exception class only (`PupSync` tag; no data or keys).

### 13.6 Known remaining defects and limitations
1. Sync only works while both apps are open on the same network. There is no background or internet sync.
2. On Android 14+, reminders are inexact (about 1–2 minutes late) unless the user allows **Alarms & reminders**. If the user later revokes that permission, Android drops the alarms until the app is opened again.
3. TalkBack has not been run end-to-end. The markup has labels, roles and focus handling, but it hasn't been tested with a screen reader.
4. Strings are hard-coded in English. Localization is not started.
5. Phones that were already paired on the earlier build may still show duplicated starter tasks. Delete the extras by hand; the deletions sync.
6. Some routers block discovery (mDNS) or peer-to-peer traffic (client isolation). If discovery is blocked, type the address by hand. If peer-to-peer traffic is blocked, sync isn't possible on that network.
7. Not verified on API 23–31 or on physical hardware.
8. Requires a reasonably current Android System WebView (Chrome 80+ recommended). Older WebViews show the update message from `boot-check.js`.

### 13.8 Second pass (same day): emulator-only hardening
Everything below was verified without a physical phone.

**Changes**
- Exact alarms where allowed, plus the Settings status and button (§4.8).
- Reminders keep their local time across time-zone changes while the app is closed (§4.8).
- The notification-action test now polls for the posted notification, because `notify()` is asynchronous. It had been flaky on API 33.
- Narrow screens (≤520 px CSS):
  - Task rows put the title and details on the first line and the points and buttons on the second. At 320 dp the title used to wrap one word per line.
  - The status pill no longer cuts off "ON THIS DEVICE".
  - Chips don't break mid-word.
- Choosing a tab scrolls it into view in the sideways tab strip.
- Form-field borders now use `--field-line` for 3:1 non-text contrast.
- `.gitattributes` keeps `gradlew` LF and executable for CI.
- CI: `.github/workflows/android.yml` (Ubuntu, JDK 17, Node 22) runs `npm test`, `lintDebug`, `testDebugUnitTest`, `assembleDebug` and `assembleRelease`, and uploads the APKs. Instrumentation tests still run locally.

**Manual results**

| Case | Result |
|---|---|
| Real reboot (`adb reboot`, API 33) | ✅ The alarm was restored after boot with no app launch (exact, `window=0`). |
| Delivered notification in forced deep Doze, app killed, unplugged, screen off (API 35, exact alarms denied) | ✅ Posted at about +1.5 min. Detailed privacy showed the task title on the private version and the generic text on the public version. Both actions were present. |
| Exact alarms granted (`appops … allow`, API 35) | ✅ Settings changed to "delivered at the exact minute" and the button hid. A new reminder was exact (`exactAllowReason=permission`). |
| Exact alarms revoked | ⚠️ Android dropped the alarm. Reopening the app restored it as inexact. Documented in §13.6. |
| Time zone LA → NY with the app closed (API 33) | ✅ The alarm moved to 08:00 New York time. Reopening the app left it unchanged. |
| Time zone → Berlin with the app open | ✅ The WebView picked up the zone live, and the alarm moved to 08:00 CET. |
| Export through DocumentsUI, then clear data and import (API 33) | ✅ A v2 file with 4 tasks; the confirmation dialog showed; all 4 tasks were restored and their alarms set. |
| Rotation to landscape (API 35) | ✅ Layout fits, no horizontal overflow, data kept. An open Add-task dialog and its typed text survive rotation (`configChanges`). |
| Font scale 1.3 (API 35) | ✅ WebView text scales; no overflow. |
| 320 dp wide screen plus font scale 1.3 | ❌→✅ The task-row layout broke, then was fixed (see above). No element overflows on any tab. |
| TalkBack | ⏸ Not run. |

**Automated results after these changes**
- `npm test`: 35/35.
- `testDebugUnitTest`: 12/12.
- `connectedDebugAndroidTest`: **21/21 on API 35** and **21/21 on API 33** (WebUiTest 12, ReminderTest 9).
- Lint: no issues. `assembleDebug` and `assembleRelease` succeed.

### 13.7 Setup needed from the owner
- **Release signing:** create a keystore and `keystore.properties` (README → "Release signing"). Never commit either file.
- No other secrets or accounts are needed.

**End of handoff.**

---

## 14. Feature pass report: v1.2.0 relationship tools (2026-12-04)

**Added:** traffic-light check-ins (one-tap red stop), kind notes with bonus points, agreements with explicit and withdrawable consent, role names, a daily check-in reminder, and a Connect tab and an Agreements tab (§4.8a). The app has 7 tabs now; the tab strip scrolls on narrow screens.

**Native change:** `ReminderReceiver` leaves out **Done** for `checkin-*` ids. No new permissions.

**Automated results**
- `npm test`: **46/46**.
- `testDebugUnitTest`: 12/12.
- `connectedDebugAndroidTest`: **24/24 on API 35** and **24/24 on API 33**.
- Lint: no issues. Debug and release builds succeed.

**Two-emulator manual test** (API 35 "Alex" as host, API 33 "Sam" as joiner, paired over `adb forward`)

| Case | Result |
|---|---|
| Role names "Dom and sub" on Alex's phone | ✅ Alex sees "Paired with Sam (sub)"; Sam's phone keeps its own labels. |
| Alex adds a rule and syncs | ✅ Sam sees "⏳ Waiting for you" with an **Agree** button. |
| Sam agrees and adds a hard limit, then syncs | ✅ Alex sees "✅ Agreed by both of you". For the limit, Alex sees "Set by Sam · not acknowledged by you yet", with **Acknowledge** and no Edit. |
| Alex acknowledges and sends a note with +10 points | ✅ Sam gets "🌟 New note from Alex"; the balance is 10 points on both. |
| Sam taps **Red · stop** | ✅ Sam is paused at once (no dialog) and the sync goes out right away. Alex sees the banner "Sam called red just now. Please stop and check in with them gently." and "Sam is taking a break". |
| Sam resumes and saves a private yellow check-in, then syncs | ✅ Alex's data has only the red check-in. The private note text appears nowhere in Alex's storage, and the pause cleared. |
| Daily check-in reminder at 22:15 | ✅ An alarm was set for 22:15 (`checkin-20261204`). |

**Emulator note:** after an incoming sync, a phone remembers the address the partner connected from. Through `adb forward` that address is `127.0.0.1`, so the next sync from Alex's side failed until the address was set again. On real Wi-Fi it is the partner's actual address, so this doesn't happen.

**Known limitations (in addition to §13.6)**
- A red check-in reaches the partner only when both apps are open on the same Wi-Fi (no background or internet sync). It always takes effect immediately on the phone where it was called.
- Check-ins, notes and agreements are not localized (English only).
- TalkBack was not run end to end on the new screens. They use labelled fieldsets, real buttons and live regions.

---

## 15. Feature pass report: v1.3.0 consequences (2026-12-05)

**Added at the owner's request:** consent-first consequences (punishments), described in §4.8b. Both people agree to a consequence in advance, the receiver can accept or decline, and red or a pause stops them. There are no native changes and no new permissions. The real-phone checklist for the owner is in `PHONE_TESTING.md`.

**Automated results**
- `npm test`: **51/51**. The 5 new tests cover: pre-agreement and re-agreement, roles, points capped at the balance, refunds, the yellow/red/pause blocks, the limit of three open, red setting consequences aside, conflicting answers converging, and backup validation.
- `testDebugUnitTest`: 12/12.
- `connectedDebugAndroidTest`: **25/25 on API 35** and **25/25 on API 33**. The new WebUiTest covers accept with confirmation, decline with refund, no **Give** without a real pairing, and red setting consequences aside.
- Lint: no issues. Debug and release builds succeed.

**Two-emulator manual test** (API 35 "Alex", role names Dom/sub; API 33 "Sam"; paired over `adb forward`)

| Case | Result |
|---|---|
| Alex adds the consequence agreement "Early night" (10 pts) | ✅ The points field appears only for this kind. Alex sees "⏳ Waiting for Sam". |
| Sam agrees | ✅ Both see "✅ Agreed by both of you" and a **Give** button. |
| Alex gives it with a reason | ✅ Sam gets "⚖️ Alex gave you a consequence" with a chime. |
| Sam calls red with one open consequence | ✅ It changes to "Declined, no problem" and the balance is unchanged. Alex's **Give** says "Your partner is paused. Check in with them instead." |
| Sam resumes and checks in green; Alex gives again; Sam accepts | ✅ The confirmation says the cost. The balance goes 30 → 20 on both phones, and Alex sees "Accepted" with **Let it go**. |
| Sam taps **Mark done** | ✅ Alex sees ✅ Done. The activity history lists given, agreed and added. |

The emulator-only sync address issue from §14 happened again on Alex's side, and syncing from Sam's side worked around it. Emulators and adb were stopped afterwards, and `%USERPROFILE%\.android` was removed.

---

## 16. Feature pass report: v1.4.0 owner/pup roles (2026-12-05)

**Asked for by the owner:**
- separate points;
- the owner's phone should reflect the owner role and let them oversee the pup;
- pups don't give tasks but can make requests;
- a solo pup keeps full control;
- direct deductions only if pre-agreed.

The design is in §4.8c. Earlier fixes on the same day: the current check-in colour is highlighted (1.3.1), and the clicker plays the owner's recording (1.3.2).

**Automated results**
- `npm test`: **59/59**. The 8 new tests cover the mode rules, task and reward rights, separate balances, notes and consequences only flowing from owner to pup, requests, approve/withdraw conflict refunds, the deduction allowance and its limits, older partners being refused, and the legacy ledger owner fix.
- `testDebugUnitTest`: 12/12.
- `connectedDebugAndroidTest`: **26/26 on API 35** and **26/26 on API 33**.
- Lint: no issues. Debug and release builds succeed.

**Two-emulator manual test** (API 35 "Alex" as Owner, API 33 "Wren" as Pet, names "Owner and Pet")

| Case | Result |
|---|---|
| Home screens | ✅ Alex: "You're overseeing Wren, your pet", "Wren: 0 pts", Wren's check-in, "No requests waiting". Wren: "Your owner Alex sets your tasks", **Ask Alex**, no Add task, no Edit buttons. |
| Owner adds a task; pup completes it | ✅ Wren 10 pts on both phones. |
| Owner note with +20 | ✅ Wren 30 pts. The pup's note form has no points field. |
| Pup asks for "Pick the playlist" (15), permission, and a task | ✅ Alex gets a toast and "3 requests waiting". Approving the reward asks for confirmation, and Wren goes to 15 pts. The permission is declined. "Add as task" opens the dialog prefilled, and saving adds the task and approves the request. |
| Deduction allowance "Up to 5" | ✅ Waiting for Wren, then agreed. Only Alex has **Deduct**. 9 pts is refused ("Choose 1–5 points"). 3 pts with "Ignored bedtime" brings Wren to 12, and Wren gets "➖ Ignored bedtime (-3 pts)". |
| Wren checks in yellow | ✅ Alex's **Deduct** says "Your partner checked in yellow or red recently…". |

Emulators, adb and the files they left on C: were removed afterwards.

---

## 17. Feature pass report: v1.5.0 avatars and photos (2026-12-05)

**Asked for by the owner:**
- the owner should be able to pick something other than pup avatars and collar colours;
- premade owner avatars and more customisation;
- uploading a photo as your own avatar, for both owners and pets.

The design is in §4.8d.

**Automated results**
- `npm test`: **62/62**. The 3 new tests cover looks and style defaults, photo validation (links, SVG, script URLs, oversize and broken base64 are refused), and looks and photos surviving backup and sync, with bad values dropped.
- `testDebugUnitTest`: 12/12.
- `connectedDebugAndroidTest`: **28/28 on API 35** and **28/28 on API 33**.
  - `photoIsCroppedToASmallUprightSquare`: a 900×1600 picture becomes a 160×160 JPEG within the limit. The photo shows on the home and settings screens, a non-image is refused, and it can be removed.
  - `ownersGetOwnerLooksARingAndABadge`: the role swaps 🐶 for 👑, owner looks are listed first, the label reads "Ring color", and the badge and colour persist.
- Lint: no issues.

**Two-emulator manual test** (Alex as Owner on API 35, Wren as Pet on API 33)

| Case | Result |
|---|---|
| **Use a photo** on both phones | ✅ The system photo picker opened ("This app can only access the photos you select"). The picked photo became the avatar, at about 4 KB. |
| Owner picks 🦁 with a gold ring and a 👑 badge, then syncs | ✅ Wren's Connect tab shows Alex's avatar with the ring and badge. Alex's overview shows Wren's photo with a collar. |
| Owner removes the photo, then syncs | ✅ Both phones show 🦁 again. |

---

## 18. Feature pass report: v1.6.0 clicker, Live notifications, bottom bar (2026-12-05)

**Asked for by the owner:**
- a clicker button the owner uses to click the pet through the phone, which can be tied to kind notes;
- the pup can click themselves for a price both agree on;
- a setting called "Live notifications", with a short explanation, that keeps notifications coming with the app closed, for everything in the app and not only clicks;
- the horizontally scrolling tabs confused the pup, so: a bottom bar with More (the owner's choice).

The design is in §4.8e.

**Automated results**
- `npm test`: **66/66**. The 4 new tests cover:
  - who may click whom, paused receivers, and backup validation of clicks;
  - self-click pricing, the agreement and withdrawal, balance checks, and free solo clicks;
  - `alertsFor` contents, ids, the 24 h expiry, private check-ins left out, and repeats not announced as new tasks;
  - sync format v3 messages for older and newer partners.
- `testDebugUnitTest`: 12/12. Lint: no issues.
- `connectedDebugAndroidTest`: **31/31 on API 35** and **31/31 on API 33**. New tests:
  - the More menu, Back and where-you-are labels;
  - an incoming partner click (built with `PupCore`) gives the toast "Alex clicked you ×2: Good pup", and a solo self-click is free;
  - `LiveAlerts`: answers with the snapshot, keeps the inbox, posts each alert once, and refuses when off.

**Two-emulator manual test** (Alex as Owner on API 35, Wren as Pet on API 33, Live notifications on for Wren)

| Case | Result |
|---|---|
| Live notifications on | ✅ `LiveService` runs in the foreground (`connectedDevice`) with "Live notifications are on · Listening for Alex on your Wi-Fi". |
| Wren's app in the background and the screen locked; Alex taps Click twice | ✅ The `clicks` channel notification arrived ("🔔 Click!" in private mode). |
| Alex sends a note with a click and +5 | ✅ It arrived. With "Show the task name", a later note showed "💖 Note from Alex · Dinner at 7, good pup". |
| Wren opens the app | ✅ The notifications were cleared, the inbox merged ("Alex clicked you ×5: Proud of you today while you were away"), and the balance was 5. |
| Alex proposes a self-click price of 3 while Wren's app is closed | ✅ "📜 Alex proposed an agreement · Self-clicks" arrived. After agreeing, one self-click cost 3 (5 → 2), and the next was refused ("You need 1 more"). |
| Updating the app | ✅ Live notifications stayed on, and the service restarted. |

Emulator note: syncs coming in through `adb forward` look like they come from 127.0.0.1, so the owner's stored partner address had to be set to `10.0.2.2:47392` again before each owner-to-pup sync. On real Wi-Fi the partner's real address is learned.

Emulators, adb and the files they left on C: were removed afterwards.

---

## 19. Fix pass: v1.6.1 click options before pairing, role lock (2026-12-05)

- **Click options before pairing:** an unpaired owner saw neither the Click button nor "Send a click with it". Both now show greyed out, with "Pair with your … in Together first to send clicks."
- **Role lock:** the owner asked that a pup can't switch roles after pairing to get owner controls, and that an unpaired app defaults to "Just me". The design is in §4.8c ("Role lock").
- **Tests:**
  - `npm test`: 68/68. Two new tests cover the lock against the picker, partner data, backups and saved state, its forming only at an owner/pup split, and unlinking back to "Just me".
  - New device test `aPhoneThatIsNotReallyPairedGoesBackToJustMe`.

---

## 20. Layout pass: v1.6.2 Check-in and Profile (2026-12-05)

The owner asked to rename two pages and move some panels:
- **Check-in:** the bottom-bar button "Connect" is now "Check-in". The page's id stays `connect`.
- **Profile:** the old Together page (`#together` / `#tab-together`) is now `#profile` / `#tab-profile` in More, with 🐾.
  - It holds the look panel moved from Settings, now titled "Name and look" (name, photo, avatar, style, color, badge, accent theme), and **Your role**.
- **Settings:** now starts with **Pair two phones** and **Take a break**, and ends with the Privacy note.
  - Opening Settings refreshes the pairing status, as opening Together used to.
- **Wording:** "in Together" became "in Settings" (pairing hints, Live status, the role-lock reason "unlink in Settings").
- **Tests:** the device tests check the new labels and where each panel sits.

---

## 21. Feature pass: v1.7.0 countdown reminders and missed tasks (2026-12-05)

**Asked for by the owner:**
- reminders at 1 hour, 30 minutes and 10 minutes before, then at the due time;
- a minute after the deadline, an unfinished task should take points off automatically, lock, and be marked failed.

Following the project's consent rules (§4.8b–c), the automatic part only runs under a shared agreement both people accepted.

**Countdown** (`settings.countdown`, default true; old backups get it too):
- `computeReminders` emits steps at `COUNTDOWN = [60, 30, 10, 0]` minutes, plus `leadMinutes` when it's over 60. Ids are `<task>_60`, `<task>_30`, `<task>_10` and `<task>`. Each reminder has a `task` field.
- Steps that have passed or fall in quiet hours are dropped or moved. Duplicates are removed.
- In owner/pup mode, the owner's phone gets only the due-time reminder for the pup's tasks.
- With countdown off, the old single lead time applies.
- **Native side:**
  - `ReminderScheduler.clean` keeps `task` and `kind`.
  - The notification id, the Done and Snooze buttons, and the `shown` list use the task id, so countdown steps update one notification.
  - `kind: "missed"` notices have no buttons.

**Missed tasks:**
- **Agreement:** kind `missed` (shared); `points` 0–50 are taken per missed task. `missedAgreement`, plus `agreedSince` (when the last person agreed to the current version).
- **Who is charged** (`missTarget`): in owner/pup mode, the task's assignee or the pup; solo, yourself; equals, nobody.
- **`processMissed(state, ctx)`** handles each task due on or after `agreedSince`, at least `MISS_GRACE_MS` (60 s) ago, that isn't done or already handled:
  - **Excused** (`missExcused`: the person is paused, or checked in yellow/red from 24 h before the deadline until now): ledger `excuse` `l-exc-<task>`, 0 points. The task stays open and is never missed later.
  - **Otherwise:** ledger `miss` `l-miss-<task>`, dated deadline + 60 s, points `-min(agreed, balance)`. It also adds activity `task-missed` and the routine's next occurrence (`addNextOccurrence`, shared with `completeTask`).
  - The ids are fixed per task, so whichever phone records it, merges agree.
- **`foldLedger` additions:**
  - `failed` (task → miss in effect) and `handled`.
  - A miss is ignored when the task was already completed (a completion dated earlier, e.g. on the unsynced other phone) or excused.
  - A completion after a miss doesn't count (locked).
  - `forgive` (`forgiveMiss`, owner only, or solo) refunds and unlocks; the task can't be missed again.
- **`completeTask`** refuses a missed task, except a completion dated before the miss (a notification Done queued while closed). The app applies pending actions before `checkMissed`.
- **App:**
  - `checkMissed()` runs at start, on resume and every 15 s.
  - The Tasks page has a **Missed** list (locked rows, −pts, Forgive).
  - Toasts and a buzz announce misses, also misses arriving by sync.
  - `alertsFor` adds kind `missed`, so Live notifications tell the partner.
- **The missed notice** (`<task>_miss`, `kind: "missed"`) is scheduled at deadline + 60 s, when the agreement applies and the person isn't excused at scheduling time.
- **Sync format `pup-tracker-sync-v4`** (new ledger types). v1–v3 get "older version".

**Tests:**
- `npm test`: 72/72. New: countdown; miss, lock, forgive and the grace minute; the other phone's in-time completion winning; routines; the zero floor; excuses; withdrawal; equals; solo. The four old reminder tests now set `countdown: false`.
- New device tests: `countdownStepsShareTheTasksNotificationAndMissedHasNoButtons` and `aMissedTaskLocksCostsTheAgreedPointsAndCanBeForgiven`.

## 22. Feature pass: v1.8.0 proof for tasks (2026-12-05)

**Asked for by the owner:** completion requirements when setting up a task, such as photos of the cleaned area, or a voice recording (daily affirmations) before the pup can hit complete. The owner is notified, sees the photos or listens to the recording, and marks the task actually complete.

**Data (core.js):**
- `task.proof`: `{ photos: 0–5, voice: bool }` or `null` (`normalizeProof`; strict validation rejects other shapes). Old tasks get `null`.
- New synced list `submissions` (`LIMITS.submissions` 1000): `{ id "pf-…", taskId, title, at, by, photos: ["ph-…"], audio: "au-…" | "", note, status: pending | approved | returned | withdrawn, reply, reviewedAt, reviewedBy, updatedAt, updatedBy, deleted }`. Last-writer-wins merge, validated (`validateSubmissionRecord`; file ids must match `^(ph|au)-[A-Za-z0-9_-]{8,40}$`), in backups and sync payloads.
- **Sync format `pup-tracker-sync-v5`**. v1–v4 get "older version".

**Rules:**
- `completeTask` refuses a proof task with reason `proof`, unless `ctx.proofOk` (an approval) or the caller is the owner (`canSkipProof`; the UI asks first). An owner tick also approves a pending hand-in.
- `submitProof`: only the task's person (`canHandIn`: the pup in owner/pup mode); everything required must be there; one pending hand-in per task; not for done or missed tasks. Solo: approved and completed at once. Otherwise pending.
- `reviewProof` (the reviewer is `proofReviewer`: the owner, or the other person as equals; never your own): approve completes the task (points to the assignee, or to the submitter as equals, via `ctx.earner`); send back keeps it open with the reply. `withdrawProof` by the submitter while pending.
- **Missed tasks:** `handedInOnTime` (a non-withdrawn hand-in at or before deadline + 60 s) means the task is never missed, even if sent back. `settleHandIns` (run by `processMissed` and before approving) cancels a miss the other phone recorded before it heard about an on-time hand-in, with a fixed-id `excuse` `l-exc-<task>`.
- **Reminders:** a task with a pending hand-in gets no more reminders or missed notice. Proof tasks' reminders carry `proof: true`, and the notification (also after Snooze) has no Done button.
- **Alerts:** kinds `proof` (`pf:<id>`, to the reviewer) and `proof-answer` (`pa:<id>:<status>`, to the pup).

**Native:**
- `sync/ProofFiles`: files in `files/proof/<id>` (app-private; not in backups: `allowBackup=false`). Checks that bytes match the id (JPEG magic, or `ftyp` for M4A), size limits (photo 3 MB, audio 6 MB), atomic writes, `prune(keep, 6 h, now)`.
- **Photos:** `takeProofPhoto("camera")` sends `ACTION_IMAGE_CAPTURE` with `EXTRA_OUTPUT` pointing at `CaptureProvider` (our own non-exported provider; it serves only `cache/capture/shot.jpg`, with a one-off URI grant), so nothing lands in the gallery and no CAMERA permission is declared. `"gallery"` uses the photo picker. `PhotoCrop.toProofJpeg`: upright (EXIF), at most 1600 px, JPEG 82→55 under 3 MB. Event `proofPhoto {ok, id}`.
- **Voice:** `startRecording` asks for `RECORD_AUDIO` (runtime, only on first Record) and runs `MediaRecorder` (AAC in MPEG-4, mono, 44.1 kHz, 64 kbps, at most 3 minutes) into a `.part` file; `stopRecording` adopts it (`proofAudio {ok, id, ms}`), `cancelRecording` deletes it. Leaving the app (`onPause`) stops a recording. Events `recording {state: started | stopped | denied | error}`.
- **Bridge:** `mediaUrl(id)` (a data: URL; CSP now allows `media-src data:`), `missingMedia`, `fetchMedia`, `deleteMedia`, `pruneMedia(keep)`.
- **Transfer:** `SyncProtocol.TYPE_MEDIA 'M'`: the request is the encrypted file id, the reply is the encrypted bytes (empty when not there). `Host.onMedia` serves from `ProofFiles`. `LanSync.fetchMedia(ids)` runs on the io executor, one connection per file with an 8 s read timeout, stops at the first unreachable attempt, stores only files that check out, and reports `mediaReady {ok, got, missing}`. With the app closed (Live), `SyncHub` fetches the files of pending hand-ins as soon as the partner's sync arrives.

**App:**
- Task dialog: "Proof to hand in" (photos 0–5, voice), with a hint for the mode.
- Task rows: a 📸 chip, then 📸 (hand in), ⏳ "Waiting for …" with Take back, ↩️ "Sent back: …", Check for the reviewer, and 📸 on completed tasks to look again.
- Hand-in dialog: camera/picker buttons, thumbnails with remove, recorder with live timer and playback, message, **Hand in** enabled only when complete. Closing without handing in deletes the draft files.
- **📸 Handed in** card on Tasks for the reviewer; check dialog with photos (tap for full size), audio player, message, **Send back** / **Approve (+N pts)**. Missing files: "Getting it from …", then "Couldn't reach …"; it retries every 15 s while open.
- Toasts and chimes for incoming hand-ins and answers. `pruneProofMedia` at start keeps files of pending hand-ins and those checked in the last 30 days (`proofKeepIds`).

**Fixed on the way (older bug):** after an app update the page could call `getSyncStatus` before `onPageStarted` marked it trusted, get `{}`, and drop the partner (and role lock) as "not really paired". Now the page is trusted from `loadUrl`, `status()` reports a stored pairing without unwrapping the key, and the page only unlinks on an explicit `paired: false`.

**Tests:**
- `npm test`: 77/77. New: hand-in and approval in owner/pup mode (requirements, file-id filtering, one at a time, alerts, reminders stop, points, file retention); send back, hand in again, withdraw, owner tick; solo and equals; on-time hand-in vs a miss recorded first on the other phone; validation.
- JVM: `mediaIsFetchedByIdWithTheSharedKey`, `mediaNeedsTheKeyAndAProperId`, `proofFilesOnlyKeepWhatTheyClaimToBe` (15 total).
- Device (37 on each of Android 13 and 15): `aTaskThatNeedsProofIsHandedInWithAPhotoAndARecording`, `theCameraCanOnlyWriteTheOneCaptureFile`, `aTaskThatNeedsProofHasNoDoneButton`.
- Live, two emulators paired as owner (Android 13) and pup (Android 15): camera capture through the provider, the microphone prompt and a real recording (7.6 s, plays on the owner's phone), hand-in, owner notified and files fetched, send back with a message, hand in again, approve (+15 pts on both phones); with the owner's app closed and Live on: notification posted and both photos fetched in the background; pup's app closed: "Couldn't reach", then the photo arrived 17 s after the pup's app reopened; pairing kept across reinstalling both apps.
- Lint: no issues.

## 23. Feature pass: v1.9.0 routines, training goals, sealed letters, agreement reviews (2026-12-05)

**Asked for by the owner:** four of the ideas offered after 1.8: daily routines with streaks, training goals with stages, sealed letters, and regular agreement reviews.

**Data (core.js), all synced (last-writer-wins per record), validated, and in backups:**
- `routines`: `{ id "rt-…", title ≤40, emoji, days [0–6], by "HH:mm", bonus 0–50, steps [{ id /^[a-z][0-9a-f]{6}$/, title, points 0–100, proof|null }] (1–10), active, start "YYYY-MM-DD" (creation day), createdAt/By, updatedAt/By, deleted }`.
- `goals`: `{ id "gl-…", title ≤70, emoji, details ≤400, stages [{ id, title, points, doneAt, doneBy, round }] (1–12), createdAt/By, updatedAt/By, deleted }`.
- `letters`: `{ id "lt-…", at, by, to, title ≤60, body ≤1000, opensAt (local string) | goalId, openedAt, updatedAt/By, deleted }` (a deleted letter's body is blanked).
- `reviewPlan`: `{ months 0|1|3|6 (default 3), updatedAt, updatedBy }`; `agreement.reviews`: `{ deviceId: at }`, merged by max and kept out of `updatedAt` so consents (tied to `updatedAt`) are untouched.
- `task.routineId` on routine steps.
- **Sync format `pup-tracker-sync-v6`**; v1–v5 get "older version".

**Routines:**
- `syncRoutineTasks` sets out today's and tomorrow's steps as ordinary tasks with deterministic ids `t-rt-<routine>-<yyyymmdd>-<step>` (both phones make the same ones; the merge dedupes by id), `seriesId s-<routine>-<step>`, due `<day>T<by>`, the pup as assignee in owner/pup mode. Untouched steps (not done, missed, excused or handed in) follow routine edits, and are tombstoned when their step/day is removed or the routine rests or is deleted. A step tombstoned after the routine's last change stays deleted.
- `visibleTasks` leaves steps out of open/done (a missed step is still listed); `routineBoard` gives each routine's today steps, done count and streak.
- `routineStreak`: walks scheduled days from `start` to today; a day counts when it has steps and all are done; today never breaks it; a day with no steps set out, an all-excused/forgiven day, or a `daysOff` day (yellow/red check-in, or paused per the paused/resumed activity entries and the current pause) is skipped. Returns `{ current, best, runStart, today, lastBy }`.
- `processRoutines` (run every 15 s with `checkMissed`, after a step is ticked, and after every merge) sets out steps and pays `STREAK_BONUS` (7 → ×1, 30 → ×3, 100 → ×10 of `bonus`) as `adjust` entries with fixed ids `l-rb-<routine>-<runStart>-<days>`.
- Reminders: one group per routine and day, id `rt-<routine>-<yyyymmdd>` (+ `_<minutes>` countdown, `_miss` with a "Missed tasks" agreement), `proof: true` so there's no Done button. `activeNoticeIds` (used by `pushReminders`) keeps group, letter and review notifications alive.

**Goals:** `saveGoal` (canManage) keeps done stages first and replaces the rest; `markStage`/`undoStage` (owner in owner/pup mode, `canMarkGoal`) work in order; points via `adjust` ids `l-gs-<goal>-<stage>-<round>` and the reversal `l-gu-…`; `round` increments on undo so a re-mark pays again exactly once. Finished goals are appended to `badges()` as trophies.

**Letters:** `saveLetter` (anyone; to the partner, or to yourself unpaired; ≤50 sealed per writer), editable by the writer until opened; `letterReady` (time reached, or goal finished/removed); `openLetter` by the recipient only; `deleteLetter` by the writer, or by the reader after opening. Reminder `lt-<id>` with `kind: "info"`.

**Reviews:** `lastReviewed` = max(current-version consent time, `reviews[who]`), only for agreements the person currently agrees to; `agreementsToReview`, `nextReviewAt`, `keepAgreement`, `setReviewPlan`; reminder `review-<yyyymmdd>` (`kind: "info"`). The older per-agreement `reviewOn` date stays as it was.

**Native:** `ReminderScheduler.clean` passes `kind: "info"`; `ReminderReceiver` shows such notifications without buttons.

**Alerts (Live):** new routine (`rt:`), streak bonus (`rb:`), stage/goal (`gs:`), sealed letter (`lt:`), letter opened (`lo:`). Routine steps don't raise "new task" alerts.

**App:** Routines card on Tasks (steps reuse the task row, without Edit/×), routine dialog with a step editor (title, points, proof); Training goals on Progress with progress bar, stage list, mark/undo; Sealed letters on Check-in with envelope/ready/opened states; review banner, review dialog (Keep it / Change / Withdraw / Remove) and the "Regular reviews" setting on Agreements. Toasts for incoming stages, letters, routines and bonuses.

**Tests:**
- `npm test`: 83/83. New: routine set-out, same ids on both phones, owner-only, grouped reminders, edits and deletion; streak with a day off, the 7-day bonus paid once, and a break; routine validation; goals (order, owner-only, undo/re-mark, edit keeps done stages, trophy, alert); letters (sealed, reminder, writer-only edits, reader-only opening, goal-based, alerts); reviews (due date, keep without re-agreeing, merge, plan change, validation).
- Device: `routinesGoalsAndLettersWorkThroughTheUi` (routine card and grouped native reminder without Done, goal points, letter hidden with an "info" reminder).
- Checked in the browser preview at phone size: routine dialog and card, goal card and trophy, letters (sealed, goal-opened), review banner and dialog.

## 24. Feature pass: v1.10.0 internet sync, no servers (2026-12-05)

The user asked for the ideas in a P2P/NAT note (direct sync over the internet, IPv6 first, hole punching, connection
codes, automatic recovery) without third-party services, and without breaking Wi-Fi sync, which stays the primary path.

**Design:**
- Off by default (`remoteOn` pref, per phone). `syncNow`/`fetchMedia` first try the LAN exactly as before (same address,
  timeouts, protocol and messages); with internet sync off nothing else happens. Only after the LAN fails are internet
  routes tried.
- `RemoteLink` (pure Java, JVM-tested): knock `'K'|nonce16|flags|HMAC(key,"PUPK1"|nonce|flags)`, answer
  `"PUPOK"|HMAC(key,"PUPK2"|nonce)` (mutual proof of the key before any data), then a *session*: several
  `SyncProtocol` exchanges on one connection (each with a fresh host nonce). Address info `PUPA1` text (port, punch
  port, global IP literals only, optional user-typed endpoint, `at`). Connection code `PUPC1.` + base64url(AES-GCM(key,
  info, aad "PUPC1")). `negotiate` for punched sockets (both knock; the side with work asks; tie → larger nonce).
  `punch` = TCP simultaneous open from a fixed local port (47393) with retries until a deadline.
- `SyncProtocol`: new request types `'A'` (swap addresses) and `'K'` (knock instead of a request → session).
  `Host.onKnock`/`onAddresses` default to refusing, so 1.9 phones just close such connections.
- `LanSync` server: private-address connections take the old path (pairing allowed; `'K'` upgrades to a session for
  VPN/hairpin cases). Public addresses only with internet sync on, ≤30/min and 2 at a time, and the phone sends
  nothing until a valid, non-replayed knock arrives (`readExact`, no large allocation). Pairing is never offered
  over a session. Sessions never overwrite the LAN `peerHost`.
- Client routes: LAN → the partner's endpoint (DNS only for that user-typed name) → its global IPv6/IPv4 literals
  (5 s connect each) → otherwise queue the work (`Work`: payload, media ids, test) for the punch windows.
- Punch windows: a thread runs while listening with internet sync on; every 30 s on the wall clock it opens a 12 s
  window: pending work first tries direct again, then every (my global address × partner address of the same family)
  pair dials at once; the first connection wins, roles are negotiated, the host serves a session (its data goes back in
  the reply), the client runs its work. Work gives up after 3 windows with a specific reason. No punching when a Wi-Fi
  sync happened in the last 2 minutes.
- Addresses swap after each LAN sync (throttled: when they change or every 30 min) and at the end of each session.
  A `ConnectivityManager` default-network callback emits `networkChanged` when this phone's addresses change; the page
  then syncs. With internet sync on, the open page also syncs every 90 s while nothing came in.
- Self-protection: own knocks are remembered (`RemoteLink.isOwn`) and refused by the server; a punched socket that
  reads its own nonce fails; own addresses are never dialled, punched or stored as the partner's (found on the
  emulators, where both phones share 10.0.2.15).
- Debug builds only: `AndroidBridge.setRemoteTestMode(true)` skips the LAN and allows private addresses, so the
  internet path can be exercised on two emulators.
- Permission added: `ACCESS_NETWORK_STATE` (normal). Unlink clears the key, addresses and setting.

**Not possible without a server, by design:** IPv4 NAT on both sides (carrier-grade NAT) can't be punched without an
outside helper (STUN) to learn the public port, nor relayed without TURN. The app reports this instead of using one.
UDP hole punching was not used: it would need a reliable transport on top for multi-megabyte proof files, and on IPv6
(where punching works without STUN) TCP simultaneous open opens the same firewall states.

**Tests:**
- JVM: `RemoteLinkTest` 14 (knock, replay, own-knock, info parsing and filtering, endpoints, global ranges, code seal,
  base64url, public and LAN-greeted sessions with sync + media + addresses, silence to strangers and oversized frames,
  client refusing a partner without the key, role negotiation, punch deadline, simultaneous open on loopback). With
  `SyncProtocolTest`: 29/29.
- Device: `RemoteLinkDeviceTest` (simultaneous open on Android's TCP stack carrying a real sync; a socket connected to
  itself is refused). `connectedDebugAndroidTest`: 40/40 on Android 13 and 15.
- Live on two emulators: Wi-Fi sync with internet sync off (both ways) unchanged; addresses swapped over Wi-Fi; with
  Wi-Fi skipped (test mode) notes went both ways over sessions; Test connection; connection code (partner's accepted,
  own and junk refused); partner with internet sync off → refused, then a clear failure after the punch windows.
- **Not tested:** real phones on real mobile networks or IPv6. The emulators have no IPv6 and sit behind QEMU's NAT, so
  the cross-network punch was only verified on loopback (JVM and Android). See PHONE_TESTING.md for the checklist.

## 25. Feature pass: v1.11.0 pairing from far away (2026-12-05)

The user: remote pairing and syncing are "very important … as long as it is very secure". Pairing was LAN-only (a
6-digit code that also works as a PBKDF2 password, which is fine on a LAN but too weak to expose to the internet).

**Design (`RemotePair`, pure Java, JVM-tested):**
- Invite `PUPI1.` + base64url(id 8 | secret 16 | expiresAt 8 | `PUPA1` address info). 15 min, single use, max 3
  attempts, 5 wrong knocks cancel it. Reply `PUPR1.` + base64url(id | HMAC16(secret, "PUPR1"|id|info) | info) for when
  the joiner can't reach the host directly; then both phones meet in the punch windows (`pairWindow`).
- Knock `'J'` (same format as `'K'`, label `PUPJ1`, keyed with the invite secret), answered with
  `"PUPOK"|HMAC(secret,"PUPJ2"|nonce)`. A server only listens for it while an invite is open.
- Exchange: joiner → commit SHA-256("PUPC-COMMIT"|joinerKey); host → hostKey; joiner → joinerKey (checked against the
  commit); ECDH P-256 `z`; transcript = SHA-256("PUPPAIR1"|id|len|hostKey|len|joinerKey); prk = HMAC(secret|id,
  z|transcript); pair key, message key and the 6-digit number come from prk. Info swapped under AES-GCM(message key).
- The secret only gates who may start (the messenger can read it). Protection against a go-between is the number
  (short authentication string): two separate exchanges give unrelated numbers; the commitment stops a go-between
  from choosing its key after seeing the other. 1 in 10^6 per attempt, ≤3 attempts per invite.
- Confirmation is symmetric: each phone sends its own person's answer (AES-GCM, so a yes also proves equal keys) as soon
  as it's given, while a reader thread waits for the other's; a "no" or a dropped connection calls
  `Confirm.peerStopped()`, which closes the question on the other phone at once. `NotConfirmed.byPartner` picks the
  message. 3 min timeout. After the number was shown, any failure burns the invite.
- On success: `storePairing`, internet sync on, partner's addresses stored, `pairResult {remote:true}`. While an
  invite or join is open, the server stays up in the background; a join while backgrounded posts notification 7200
  ("Finish pairing in Pup Tracker").
- UI: Settings → "🌐 Pair from far away" (`farBoxHtml`, `renderRemotePairing`), `#sas-dialog` (big number,
  "Different" / "The numbers match"), share via `shareText`.

**Tests:**
- JVM: `RemotePairTest` 8 (invite/reply codes and tampering, same key and number on both, either "no" stops both and
  says who, a "no" closes the other phone's question at once, fresh keys per run, a go-between gets different numbers,
  commitment enforced, invite knocks need the secret). With `RemoteLinkTest` and `SyncProtocolTest`: 37 (1 skipped:
  Windows has no loopback simultaneous open; the Android device test covers it).
- Device: `RemotePairDeviceTest` (knock, ECDH and number check over a real socket with Android's providers).
- Live on two emulators (test mode, via adb forwards): same number on both; "Different" on one closed both at once
  and burned the invite; a damaged invite was refused; both confirming paired them with internet sync on; syncs then
  went both ways over the internet route. Seen while testing: the share sheet that opens after "Make an invite"
  puts the app in the background, so syncs to that phone fail until it's back in front (correct behaviour).
- **Not tested:** real phones on real networks. Same reach limits as 1.10 (one side needs IPv6 or a forwarded port).

## 26. Fix pass: v1.12.0 staying in sync while apart (2026-12-05)

User report after 1.11: remote pairing and syncing worked, but the phones "desync" quickly while still paired, and
they asked whether switching to another app stops the app. It does. Four causes found:
1. Without Live notifications, `onBackground` stops the server and the punch thread the moment the app leaves the
   screen, so the partner can't reach this phone at all.
2. With Live notifications, the punch thread slept with `Thread.sleep`, which stops while the CPU sleeps: a locked
   phone missed every 30-second meeting slot, so punching (the only route through most firewalls) never met.
3. A waiting sync first dialled each of the partner's addresses directly (5 s each) inside the 12 s slot. Firewalls
   drop those silently, so the slot was gone before the punch started, and a waiting sync gave up after 3 slots.
4. After a network change, the partner's phone keeps dialling our old address; nothing told the person.

**Changes:**
- Slots: half-minute in front or with a sync waiting; in the background every 2 min (6 min after 30 min without use
  or a sync). Both cadences are multiples of each other on the wall clock, so phones on different cadences still meet.
  The punch loop waits on `this` in ≤1 s steps and re-checks the clock, so a woken phone notices a slot at once and
  an app opened mid-wait speeds up immediately (`notifyAll` in `onForeground`).
- `PunchWakeReceiver` (new, not exported): an exact allow-while-idle alarm (`PUNCH_WAKE`, request code 7300) fires
  1.5 s before each background slot and holds a partial wake lock (`PupTracker:sync`, timeout ≤ 75 s, about 15 s)
  through it. Without exact-alarm access it fires ~50 s early (inexact) and holds until the slot. Cancelled when in
  front or when internet sync stops. Permission added: `WAKE_LOCK`. Verified on the Android 15 emulator in forced deep
  Doze, locked: see tests.
- Waiting syncs: kept for 15 min (`PENDING_MS`) instead of 3 slots; direct retries inside a slot are 2 addresses ×
  1.5 s, leaving the rest for the punch.
- Addresses: lasting IPv6 addresses first, short-lived privacy addresses after, retired (deprecated/tentative/
  DAD-failed) ones left out, using `LinkAddress.getFlags()` from every network's `LinkProperties`.
- `knownByPartner` pref: our addresses as of the last exchange (sessions, LAN exchange, remote pairing). Status
  `remote.addressChanged` is true when none of them is ours any more and no public address is set; the panel says so.
- Page: warning + "Turn on Live notifications" in the internet panel while Live is off; "Allow alarms" when exact
  alarms are denied; an offer to turn Live on after pairing from far away and when internet sync is switched on.
  Live notification wording no longer says "on your Wi-Fi" only.
- "Share → Pup Tracker": `MainActivity` accepts `ACTION_SEND text/plain`; the page takes it (`takeSharedText`) and
  only acts on Pup Tracker codes: a connection code is applied (sealed with the pair key, own code refused), a pairing
  reply is applied to an open invite, an invite is filled in for the person to tap Join. Anything else: a toast.

**Battery:** in the background with internet sync and Live on, the phone wakes 10–30 times an hour for up to ~15 s
(radio on while punching). Not measured on real phones yet; PHONE_TESTING asks for it.

## 27. Feature pass: v2.0.0 several partners (2026-12-05)

User request: pair with more than one partner. Subs can have several Doms and the other way round; switches manage
each other. Items are labelled by who made them; a Dom picks which sub an item is for. Same pages, not a page per
person. User decisions: each relationship is **private** (a partner sees only what's between the two of you);
**points per relationship** (each Dom has their own balance and reward shop); **roles per pairing** (I lead / they
lead / we both lead), so a person can lead one partner and follow another.

**Data model: one relationship = one classic state.** core.js keeps a *book*:
`{ format: "pup-book-v1", deviceId, order: [partnerIds], rels: { [partnerId]: state }, solo: state|null }`.
- Each `rels[id]` is exactly a pre-2.0 single-partner state. Every core.js rule (roles, role lock, ledger, proof,
  routines, merge) works per relationship, unchanged. Sync with partner P sends `syncPayload(rels[P])` and merges
  into `rels[P]` only: privacy by construction. The sync format stays v6, so 2.0 syncs with 1.9–1.12 phones.
- `solo` is "Just me" while there are no partners. The first pairing adopts it (existing tasks become shared with
  the first partner, as before). Later pairings start with an empty state carrying your profile and settings
  (`addRel`). Unlinking the last partner turns it back into `solo`; unlinking one of several deletes that
  relationship from this phone (`removeRel`; the dialog says so, the partner keeps their copy).
- Profile (name, look) and phone settings are copied into every relationship by `shareProfile` on each save; it
  returns the partners whose copy changed so they get synced. `profile.role` stays per relationship.
- **Storage:** one relationship (or none) is still saved as a single state under `pup_state_v2`, so downgrades and
  the device tests keep reading `JSON.parse(localStorage.pup_state_v2).ledger`. Only 2+ partners save a book.
  `loadBook` reads either. Backups: one partner = old format; several = `pup-tracker-book-backup-v1`, whose import
  matches relationships by partner id.
- Check-ins to "Everyone" are one copy per relationship sharing the same id, so the merged list shows one entry
  "to Alex & Sam". Red always goes to everyone. Pause applies to every relationship.

**Page (app.js).** The global `state` is "the relationship being worked on".
- `withRel(st, fn)` swaps it for a call; `eachRel(fn)` maps over all. Renders loop and merge, so every existing
  helper (taskRow, permissions, roles, points) stays right for its relationship.
- `tagRel(html)` adds `data-rel` to an item's first tag; `relChip()` adds "from Alex" (they lead), "for Sam" (you lead)
  or "with Kit" (equals), only with 2+ partners. Capture-phase click/change/input/submit listeners set `state` from
  the nearest `[data-rel]`, or from a form's `.rel-pick select` on submit, so existing handlers need no changes.
- `relPicker(form, filter, opts)` injects a **With** select after the form's heading, listing relationships where
  `filter()` holds (e.g. `canManage`). Hidden when editing, or with one choice. `opts.all` adds "Everyone"
  (`relTargets` then loops). `relPickHooks[id]` re-fill dependent fields (proof hint, request rewards, goal list…).
- Header shows per-partner balances; Rewards shows one shop per relationship (`.rel-shop`); the clicker has one
  button per partner you may click.
- Settings: partner cards (`.partner-card`, ids `#sync-now/#peer-host/#unpair/#sync-msg` only with one partner),
  "not linked any more" cards with Remove, and **➕ Pair with someone else** (`#add-partner`) with `#pair-role`
  (stored as `pup_pair_role` and sent in `deviceInfo`). The role card (`#role-card`) gets its own With picker.
- Sync: `dirty` (Set of partner ids) collects changes; `startSync(quiet, ids)` sends per partner;
  `syncBusy`/`syncMsg` are per partner; `queueAutoSync(true)` syncs everyone (resume, network change).
  `mergeIncoming(text, opts, peer)` requires `payload.from === peer` and merges only into that relationship.
  `refreshSyncStatus` adopts a peer Android has but the page lacks (pairing finished while the page was away) and
  drops a single relationship Android no longer has (back to solo, as before).

**Native.**
- `LanSync`: per-partner prefs `pup_peer_<id>` (key, name, role, host, port, lastSync, peer info, knownByPartner);
  `peers` list in the main prefs; `MAX_PEERS = 8`; `migrateSinglePeer()` moves pre-2.0 fields on first start.
  Bridge calls take the partner id: `syncNow`, `fetchMedia`, `unpair`, `setPeerAddress`, `remoteCode`, `testRemote`,
  `setSnapshot`. `useRemoteCode` returns `{peer}` or `{error}`. Events carry `peer`. Status has `peers[]` (each with
  its own `remote` block) and phone-wide `remote`.
- `SyncProtocol.open()` tries each partner's key (`Host.sharedKeys()`), then `usePeer(i)` tells the host who is
  talking. Knocks are checked against each key the same way. NSD registers one service per partner.
- Pairing (LAN code and remote invite) is allowed while paired, up to 8.
- `LiveAlerts`: snapshot and inbox per partner (`live-snapshot-<id>.json`, `live-inbox-<id>.json`); a background
  payload must come `from` that partner; notifications use the sender's name. A pre-2.0 inbox goes to the only
  partner.

**Tests run (2026-12-05):**
- Node: 89 pass (6 new book tests: migrate and round-trip, first/later partners, per-relationship sync payloads,
  shared profile vs per-pairing role, unlinking, a damaged relationship).
- JVM unit tests pass, including `severalPartnersEachSyncWithTheirOwnKey`. Lint clean. Instrumentation:
  41/41 on API 33.
- Browser (desktop, no bridge): a fake book with Alex (leads Kit) and Sam (led by Kit): pickers appear only where
  allowed; a task picked for Sam lands only in Sam's relationship; the reply to Alex carries nothing of Sam's;
  a payload from Alex presented as Sam's is refused.
- Three emulators (API 33, 35, 33), Wi-Fi: Kit pairs with Alex (stored as the old single format), then pairs with Sam
  as the lead (book). Kit's task for Sam reaches Sam only; Alex's tasks reach Kit; Alex's and Sam's stored data
  contain nothing of the other. "Everyone" yellow check-in reaches both with one id. With Kit's app in the
  background and Live on, notes from Alex and Sam each produce "Something new from …", sit in separate inboxes, and
  merge into the right relationship on reopening. Unlinking Sam returns Kit to the single format with Sam's data and
  snapshot gone. Internet sync (test mode, public endpoints) between Kit and Alex works with per-partner codes.
- Emulator note: through adb port forwards a partner's address is learned as 127.0.0.1, so the test re-enters
  `10.0.2.2:<port>`. Real Wi-Fi learns the real address.

**Open:** real-phone test with three people. Each new relationship starts with the default reward set (seen in the
browser test); worth checking how that looks on the partner who doesn't lead. No per-partner pause (pause is about
you, so it applies with everyone).

## 28. v2.1.0 recent activity: keep for, and a scrolling list (2026-12-06)

User request: recent activity never went away. Add a setting both people can set freely for how long it's kept
(6 h, 12 h, 1 day, 3 days, week, month, indefinitely, not at all), and a scrolling list with ten rows visible.

- **Setting:** `settings.activityKeep` (`6h|12h|1d|3d|1w|1m|forever|off`, default `forever` so updating deletes
  nothing). It's a phone setting like the others: never synced, copied across relationships by `shareProfile`, so
  each person picks their own. Picker sits beside the "Recent activity" heading on Progress (`#activity-keep`).
- **core.js:** `ACTIVITY_KEEP`, `activityCutoff`, `recentActivity(state, now)` (newest first, within the period),
  `pruneActivity(state, now)`. Pruning keeps `paused`/`resumed` marks (hidden), because `daysOff` uses them for
  streaks. `cleanSettings` accepts the new key; older versions ignore it.
- **Sync:** activity merges as a union, so a partner who keeps longer sends old entries back. They're hidden by
  `recentActivity` and dropped again by `pruneActivity`, which `persist()` runs on every relationship. Nothing is
  removed from the partner's phone.
- **List:** shows up to 300 kept entries across relationships. `fitActivityList()` measures the 10th row (rows can
  wrap) and sets `max-height`; it reruns when the Progress view (`history`) opens and on resize, since a hidden
  list can't be measured. Styled thin scrollbar.

**Tests run:** Node 91 pass (2 new: keep-for/prune incl. pause marks and validation; a partner's old activity merged
back in is hidden and pruned while theirs stays). Browser: 25 entries show 10 rows then scroll (desktop and 375 px);
1 day keeps the 8 entries from the last 24 h; Don't keep empties the list and storage.

## 29. v2.2.0 simpler pairing: "We're together" (2026-12-06)

User request: pairing and syncing were too complex for new users.

What was hard: on the same Wi-Fi one person read out an IP address and a 12-character code for the other to type;
far-away pairing, the code flow and internet sync were three separate boxes; the partner card led with an address
field; internet sync was a "beta" card full of codes and addresses.

- **Pairing nearby (no typing).** `LanSync.startNearby(info)` makes a nearby invite (`RemotePair.nearbyInvite`: id +
  secret, info `"PUPA1\n"` with no addresses) and announces it over mDNS as `pupnew-<id hex>` with TXT `n` (name) and
  `i` (`RemotePair.encodeNearby`: b64 of id|secret|expiry). It also discovers other `pupnew-*` services, resolving them
  one at a time (`resolveNearbyLoop`, retries FAILURE_ALREADY_ACTIVE), and lists them in `status().nearby.found`
  (event `nearbyFound`). `joinNearby(key, info)` stops this phone's own announcement, connects straight to the found
  LAN address, sends the invite knock and runs the existing `RemotePair.join`. The other phone takes it through the
  existing LAN invite-knock path (`handle` → `hostInvite(s, k, remoteHost)`). Both confirm the 6-digit number (SAS).
- **Security:** same model as far-away pairing: the secret is public on the LAN (like a messenger reading an invite),
  ECDH + commitment + number check protect the key. Nearby invites are refused from public connections (`acceptLoop`
  doesn't admit public sockets for them, `handlePublic` returns). 3 attempts, 15 minutes.
- **Finishing:** `finishRemotePairing(res, initiator, lanHost, lanPort, nearby)`: nearby stores the partner's LAN
  address and does **not** force internet sync on (far-away still does). `RemotePair.isNearby(inv)` decides (info
  without addresses), not mutable fields, so a race can't mislabel it. `sasNearby` words the number dialog.
- **Both tap at once:** `joinNearby` returns quietly while this phone is already hosting (`pairingBusy`/`pendingSas`),
  and a failed join while hosting stays silent. Emulator test: both tapped together → one number on both phones.
- **Page:** pairing card = role picker + two big choices (**📱 We're together**, **🌐 We're apart**) + "Pair with a code
  instead" link (old flow, kept for partners on ≤2.1). `pairView` ("", "far", "code") picks the open flow. Home card
  gets `#pair-cta` while unpaired. Partner card: name, status, Sync now, Unlink; address under **Not syncing?**.
  After a nearby pairing `offerApart(name)` asks "Stay in sync when you're apart?" → internet sync + Live in one go.
  Internet card renamed **Stay in sync when apart**; codes/test/public address under **Trouble syncing while apart?**
  (opens itself when the phone moved networks). `ask()` takes `cancelLabel`. `pairRole()` reads `#pair-role` for the
  first partner too; `deviceInfo()` always remembers it in `pup_pair_role`.
- **Debug:** `debugAddNearby(host, port, name, invite)` and `status().nearby.debugInvite/debugPort` (debug builds) in
  case mDNS can't cross emulator networks. On this machine's emulators (API 33 + 35) mDNS worked anyway (addresses
  10.0.2.17/18), so the real path was tested.

**Tests run:** JVM unit tests incl. `nearbyInvitesRoundTripAndRejectJunk`; Node 91; lint clean; instrumentation
41/41 (API 33). Two emulators, fresh installs: the home button opens pairing; both tap "We're together" and find each
other by name; Kit picks Alex; both show 087 198; both confirm → paired with the right roles (organizer/participant),
LAN addresses learned, first sync done; "Stay in sync when apart?" on both → internet sync and Live on; a task synced.
Both tapping at once → one number on both. "Different" on one → both report nothing saved. Cancel stops searching and
syncing still works. Code fallback pairs as before.

**Open:** real phones on a home router (multicast can be filtered on some routers/mesh systems; hotspot is the fallback).

## 30. v2.3.0 experimental UDP punch (2026-12-06)

User request: a custom protocol so "the phone itself" is trusted and reachable anywhere, no servers. Explained that trust
was already key-based and the limit is reachability: two IPv4 carrier NATs can't be crossed without a third machine
(relay or STUN), which the user doesn't want. They chose option A: an experimental UDP punch, for users who can't run
a relay. It helps where TCP simultaneous open doesn't get through (UDP is what calls and games use; many firewalls and
home routers keep UDP mappings that TCP doesn't), mainly on IPv6 and on some IPv4 home routers. It does not beat CGNAT.

- **`UdpLink` (new, plain Java).** Meeting: `'H'|nonce16|echo16|HMAC(key,"PUPU1"|'H'|nonce|echo)[16]`, sent every
  200 ms from each socket to each partner address; a phone has met when a valid hello echoes its own nonce (so packets
  got through both ways and the partner holds the key; replays echo old nonces). Stream: session key
  `HMAC(key,"PUPU2"|lower nonce|higher nonce)`, conn id = its first 8 bytes, 8-byte HMAC tag on every packet. DATA
  `'D'|id|seq4|flags(FIN)|data|tag`, ACK `'A'|id|cum4|sack64|tag`. RTO (Karn), fast retransmit on 3 dup acks, cwnd
  16→256 (halves on loss), MSS 1100, flush after 15 ms, keepalive 5 s, dead after 30 s, FIN; closing waits ≤3 s for
  the FIN ack unless the partner already ended. `Conn` keeps every meeting socket open and the follower (higher
  nonce) moves to the path the leader's new signed packets arrive on, so phones that met on different paths (IPv4 vs
  IPv6, two addresses) settle on one. `testLoss` (tests only) drops packets.
- **Ports:** `UdpLink.portFor(key)` = 45000 + HMAC(key,"PUPU3") mod 2000: each pairing (or invite) has its own port,
  because all partners' slots run at the same moment and two sockets on one UDP port would get each other's packets.
  Busy → any port. Info line `udp 47393` only says "speaks UDP" (`RemoteLink.Info.udpPort`, 0 = before 2.3; old
  phones ignore the line).
- **`Pipe` (new):** one interface over a TCP `Socket` or a `UdpLink.Conn`; `Route` holds a Pipe. `runJoin` /
  `runHostPairing` take Pipes.
- **`LanSync.punchBoth(peer, key, deadline)`** replaces the TCP-only punch in `runWindow` and `pairWindow`: TCP
  (`punchAny`, now with an outside stop flag) and UDP at once; UDP preferred; when TCP wins first UDP gets
  `UDP_GRACE_MS` 1500 more. No joining of the losing try (a late result closes itself). Route label `udp`
  ("the internet (both phones met over UDP)" in app.js `ROUTE_LABEL`).
- **Fixed on the way:** in a slot, "together on Wi-Fi recently, skip" only applies when this phone has no work.
- **Debug:** `setPunchMode("udp"|"tcp"|"both"|"auto")` (debug builds, bridge + LanSync): anything but "auto" skips
  every direct route (LAN and direct internet, in `syncNow`, `testRemote` and slots) and meets in a slot over that.

**Tests run:** JVM `UdpLinkTest` 11 (hello tamper/wrong key, per-pairing ports, Info `udp` line and old text, meet and
600 KB both ways, 15% loss, wrong key never meets, unsigned junk ignored, read timeout, several sockets, different
paths settle (both leader orders), full negotiate + SyncProtocol sync 250 KB + 300 KB media over UDP at 5% loss);
all JVM 50; Node 91; lint (4 old ApplySharedPref warnings); instrumentation 41/41 (API 33). Two emulators (API 33 +
35), paired nearby, connection codes swapped in test mode: "udp" → met in 0.1 s / 0.9 s every slot, Test connection
and a task synced with route `udp`; "both" → UDP wins, roles agreed, task synced; "auto" + test mode off → Wi-Fi sync
unchanged (route wifi). "tcp" alone did not meet between these emulators (QEMU networking; the TCP punch was only
ever verified on loopback, see §24), while UDP did.

**Open:** real phones: IPv6 mobile ↔ home Wi-Fi, both mobile, 2.3 ↔ 2.2 fallback (PHONE_TESTING "Meeting over UDP").

## 31. v2.4.0 relay computer (2026-12-07)

User report: pairing with someone across the internet didn't work with 2.3. The user then chose option B from §30: their
own PC as a relay ("use my pc as the relay"), with the app working "from anywhere on both all parties phones". Still no
third-party service: the relay is a program the couple runs on their own computer, and it never has the key.

- **`relay/src/com/puptracker/relay/PupRelay.java` (new, plain Java 11+, no libraries, runs on a computer, not in the
  app).** Phone → relay `"PUPRLY1"|token32|phone16`; relay → phone `'W'` (waiting), then `'G'|match8` (joined: raw
  bytes both ways from here) or `'X'|reason` (1 busy, 2 timeout, 3 duplicate, 4 full). All-zero token = check (answers
  `'W'`, closes). `GET`/`HEAD` → a small "relay is running" page (for checking from a phone's browser). Joins two
  connections with the same token and different phone ids; a phone that reaches the relay twice in one meeting (IPv6 and
  IPv4) is joined to its partner once (`DUPLICATE_MS` 8 s for the same token + phone pair). A waiting phone that hangs
  up is dropped, so nobody is joined to a dead connection. Limits: hello 10 s, wait 45 s, idle 2 min, 30 min and
  512 MB per pair, 400 connections, 40 per address, 4 waiting per token. Half-close aware (each side finishes before both
  close). Logs only "joined two phones (n so far)". `start-relay.ps1` (starts it through WMI so it outlives the shell;
  `-XX:-UsePerfData`, temp dir in `relay/`), `stop-relay.ps1`, `relay/README.md` (setup and router notes). The test
  source set includes `../relay/src` (app/build.gradle), so the JVM tests run the real relay.
- **`RelayLink` (new, app, plain Java):** `token(key)` = HMAC(key, "PUPRLY-T"); `meet` (one relay; `Outcome` records
  whether any relay answered or refused); `meetAny` (every relay address at once; after the first join waits
  `SETTLE_MS` 400 for others and keeps the smallest match id, which both ends of a join share, so both phones keep the
  same connection); `check` (Settings button). After a join the phones run `RemoteLink.negotiate` exactly as after a
  punch, so the relay adds nothing to trust.
- **`RemoteLink.Info.relays`** (`relay host:port` lines, ≤3, normalised by `relayAddress`, default port 48400; old
  phones ignore the line). Counts in `samePlaces` and `isEmpty` (an invite or code with only a relay is usable).
- **`LanSync`:** `punchBoth` is now a three-way race (`race`/`bestRank`/`closeConnection`): UDP (rank 0), TCP punch (1),
  relay (2); the best that gets through wins, a lower rank waits `UDP_GRACE_MS` 1500 for better ones. Relays used = this
  phone's (`myRelays`, prefs `relays`) + the partner's from Info (`relaysFor`); host names are looked up then
  (`relayTargets`: one IPv6 + one IPv4 each). `relayPhone` = random per app start. `relayState` ("ok", "alone",
  "unreachable") feeds `remoteHint` and the status line. `canPunch` is true with a relay even without IPv6.
  `setRelays` / `checkRelays` (+ bridge, event `relayCheck`). Pairing: `pairWindow` hosting without a reply meets at
  its own relays; `joinFirstTry` goes straight to the relay (stage `relay`, no reply) when the invite has one, and only
  asks for a reply when the inviter has none. Unpairing the last partner keeps `relays` (everything else is cleared as
  before). Debug `setPunchMode("relay")`; any forced mode now also skips `tryJoinDirect`.
- **UI:** Settings → Stay in sync when apart → **🖥️ Relay computer** (address, Save, Check relay, result line); the
  "We're apart" screen has the same field (saved on Make an invite / Join, with Check). `ROUTE_LABEL.relay`,
  `REMOTE_STAGE.relay`, status line "Relay computer: … (last meeting worked ✓ / reached it, but the other phone didn't
  come / couldn't reach it last time)", and "meets this one at the relay computer" when that's the only way known.

**Tests run:** JVM `RelayLinkTest` 12 against the real relay (token, meet + full negotiate/sync 250 KB + 300 KB media,
different pairs never joined, never joined to itself, reaching the relay twice → one connection, two relays → both
phones keep the same one (3 rounds), waiting too long → `X` timeout, junk dropped silently, stop flag, check, browser
page, Info relay lines); all JVM 62; Node 91; lint (4 old warnings). Two emulators (API 33), relay on the PC reached
at 10.0.2.2:48400, test mode + `setPunchMode("relay")`: pairing from far away through the relay (inviter had the relay,
joiner had none; "Meeting … at their relay computer", same number on both, paired, joiner learned the relay), Test
connection via relay, a task synced via relay (met in ~0.1 s every slot, roles agreed); `auto` mode → direct route,
task in ~10 s; test mode off → Wi-Fi sync unchanged (3 s). Relay check button: answered.

**Open:** real phones through a real home relay over IPv6 and IPv4 (PHONE_TESTING "Relay computer"); whether the
owner's router lets incoming IPv6 through to the relay without a port forward.

## 32. v2.5.0 always connected through the relay (2026-12-07)

User report: the 2.4 relay answered, but syncing was still unreliable ("reached it, but the other phone didn't come":
both phones had to be awake in the same slot). The user asked how messaging apps stay in sync with the app off screen,
then: "build 2.5.0 the app should always b synced. My pc is always on anyway ... It can b a background process. Just
make it as secure and power efficient as u can". So: a persistent connection to their own relay (no FCM, no cloud),
which also holds sealed letters for an offline phone.

- **Relay (`PupRelay`, "always-on lines and the mailbox"):** a connection starting `"PUPLINE1"|pingMinutes` is a line.
  Frames `type|len32|body`. Phone→relay: `S` claims (32 B each, ≤16, replaces the list; inbox = SHA-256("PUPIN1"|claim);
  kept letters for those inboxes follow), `W` inboxes to watch (≤16; answered with `P` for each), `M`
  `inbox|keep|slot|blob` (answered `K` status: 1 handed over now, 2 kept, 3 both, 0 refused), `A` id8 (forget; only the
  line that claimed that inbox can), `p`/`q` ping/answer. Relay→phone: `H` version once, `D` `inbox|id8|slot|blob`,
  `P` `inbox|present`, `K`, `p` every pingMinutes (lines silent for ping+2 min are dropped). Kept per (inbox, slot),
  newer replaces older; slot 0 never kept. Each line writes through its own queue + thread (a phone that stops reading
  can't stall others; >24 MB queued closes it). `keepIn(dir)`: letters as `<inbox>-<slot>.msg` (`id8|at8|fromLen|from|blob`),
  written via .tmp + fsync + move, loaded at start, 30-day TTL (purged hourly). Kept letters get a strictly increasing
  `at` so they're handed over in order. Limits: 300 lines, 60 posts/min per line, 9 MB per letter, 512 MB kept, 64 MB per
  source address. `--data` (default `mailbox`); `start-relay.ps1` passes `relay/mailbox` and `-Xmx256m`; `.gitignore`
  has `mailbox/`.
- **`Mailbox` (new, app, plain Java):** `claim(key, id)` = HMAC(key, "PUPCLAIM1"|id), `inbox(claim)`, letters sealed
  with HMAC(key, "PUPMAILKEY1") as AES-GCM key, AAD "PUPMB1"|inbox|slot. Plain: `1|kind|seq8|at8|from|to|deflate(payload)`.
  Kinds S sync, R reply, T test, U test answer, M meet now. Slots 0 now, 1 sync, 2 reply.
- **`RelayLine` (new, app, plain Java):** one line; reader thread + single writer executor; `setInterest`, `post` (waits
  for its `K`, FIFO), `ack`, `kick` (ping; drops the connection if no frame within 15 s), presence map, backoff 2 s…5 min,
  read timeout 2×ping+1 min. Reports "relay needs updating" (2.4 relay waits for a meeting hello and closes), "relay is
  full", "not a Pup Tracker relay", "unreachable".
- **`LanSync`:** lines for the relays in `relaysFor` (≤3), each claiming this phone's inbox for every partner using that
  relay and watching the partner's. Needs this phone's id as the partner knows it (`myId` in peer prefs: from
  `myInfoJson` at pairing, and from every payload's `from` in `syncNow` and replies, `learnMyId`/`fromOf`). `updateLines`
  on startRemote, setRelays, storePeerInfo (relays changed), storePairing, unpair, learnMyId; `closeLines` on stopRemote.
  `syncNow`: LAN first, then `syncByLetter` (when `covered`: a line is up and the partner is on it or has sent letters
  before), then direct, then the slot queue. Skips a letter when `contentHash` (data minus members' `updatedAt`) equals
  the partner's last letter or what was posted <10 min ago. Event `syncResult` `{ok, via:"relay", queued|same}`.
  `takeLetter` (single letter thread, partial wakelock 60 s): open, check from/to, kept letters need `seq` >
  `mailInSeq`; merge via `mergeFromPartner` (foreground page or `LiveAlerts` in the background); on failure no ack (the
  relay keeps it); else ack, store seq, reply `R` if our merged state differs. Now-letters: within 3 min and not seen.
  `T`→`U` (`testByLetter`, used first by `testRemote`, route "line"). Pending work (media) + partner on the line →
  `ring` (`M` letter, ≤ every 30 s) → `meetNow` on both phones → `runWindow(peer, deadline, summoned)` (wakelock;
  `meeting` set stops two meetings with one partner). Clock slots skip covered partners (work is requeued and rung
  instead); `nextSlot` uses `LINE_CHECK_MS` 15 min when every partner is covered and nothing waits. Lines are kicked on
  network change and on slots when quiet > ping+1 min. `seq` = max(stored+1, now ms). Status: `remote.lines[]`
  `{relay, connected, problem}`, peer `remote.line` ("online", "mailbox", "") and `lineReady`. Debug punch mode "line"
  (letters only). Event `lineChanged` refreshes the page. `fetchMedia` skips the direct try in forced debug modes.
- **UI:** "Always connected to … ✓" / "Connecting to … (reason)"; per partner "Connected through the relay computer now ✓"
  or "Not connected right now: changes wait …"; sync messages "Sent to X's phone ✓", "Sent. X's phone gets it as soon
  as it's online.", "In sync ✓"; Live text says "within seconds through your relay computer" when a line is up.

**Tests run:** JVM `RelayLineTest` 10 against the real relay (sealing bound to key/inbox/slot + compression; claims;
live delivery + presence + ack; offline letter waits, newest per slot kept, now-letters dropped; only the claiming line
can ack; a stranger with the inbox gets nothing; letters survive a relay restart (disk) and the file is removed on ack;
line reconnects after a restart; 2.4-style relay → "relay needs updating"; post while down fails fast). All JVM 72
(`UdpLinkTest.lostPacketsAreSentAgain` timed out once under load, passed alone and on rerun). Device: `MailboxDeviceTest`
3 (Android crypto, `contentHash`, `fromOf`), all 44 on-device tests. Node 91. Lint 0 errors (4 old warnings). Two
emulators + a 2.5 relay at 10.0.2.2:48401: paired from far away through the relay; both lines up, each partner
"online"; task synced as a letter in ~3 s (foreground); B with Live on in the background → arrived in seconds; B in forced
Doze (`deviceidle force-idle`) → arrived; B force-stopped → A "Sent. Sam's phone gets it as soon as it's online.", letter
on disk, relay restarted, B opened → delivered and acked (mailbox empty); Test connection → via "line"; proof fetch →
`M` letter rang B and they met at once (~0.1 s, no slot). The owner's relay (port 48400) was restarted on the 2.5 code
and answers a line on the public IPv4 address.

**Open:** real phones apart on mobile data with Live on (PHONE_TESTING "Always connected"); carrier NAT timeouts shorter
than the 8-minute ping (would show as reconnects; lower `LINE_PING_MINUTES` if so); battery figures over a day.

## 33. v2.5.1 the relay address travels with pairing (2026-12-07)

User request: when one person has the relay set up and pairs with someone who hasn't, the other phone should get the
address and save it by itself ("Just one less step for ppl to do"), whichever side has it.

- **`LanSync.adoptRelays(theirs, name)`:** when this phone has no relays and `relaysCleared` isn't set, save the
  partner's (≤3, normalised) as this phone's `relays`, restart remote/lines, emit `relaysAdopted {relays, name}`.
  Called from: typed-code LAN pairing on both sides (pairing info now carries `relays`, via `withRelays`; `relaysIn`
  reads it; older phones ignore/omit it), remote and nearby pairing (`finishRemotePairing`, from the partner's `net`
  info, which has carried relays since 2.4), and `storePeerInfo` (address exchanges and connection codes, so couples who
  paired earlier get it too). `setRelays` sets `relaysCleared` when the person saves an empty field, so a deliberately
  cleared relay isn't brought back (the partner's relay is still used through `relaysFor`). The JS saves the field only
  when it changed, so an untouched empty field never sets the flag. Unpairing the last partner resets the flag.
- **UI:** toast "Saved Sam's relay computer for syncing apart 🖥️" (2.6 s later, after "Paired with …"); the Settings
  field shows the address.

**Tests run:** JVM 72, Node 91, lint 0 errors. Device: `MailboxDeviceTest.relaysAreReadFromPairingInfo`; 45 on-device
(`RemoteLinkDeviceTest.punchedConnectionCarriesASync` failed once on its random loopback port, passed on rerun).
Emulators (fresh data each time, relay 10.0.2.2:48401, host port 47400 redirected to the hosting emulator): typed code,
host has relay → joiner saved it + toast; typed code, joiner has relay → host saved it; far-away invite, inviter has
relay → joiner saved it; cleared on purpose, then the partner's connection code → stays empty, partner's relay known.

## 34. v2.5.2 relay hardening, faster letters, pairing cards fix (2026-12-07)

User asked whether the relay port is "fully secure or is it just open to the internet", for anything to maximise
security of the relay and the app (incoming and outgoing), speed-ups, and reported that "We're together" / "We're
apart" needed several taps.

- **Tap fix (`app.js`):** the id-based click handlers (pairing, remote settings, far view) used `e.target.id`; a tap on
  the emoji/`strong`/`small` inside `.pair-way` buttons had no id. Now `closest("button")`. Device test
  `WebUiTest.pairingCardsWorkWhenTheTapLandsOnTheirText`.
- **Relay, line protocol 2 (`PUPLINE2`; 2.5.0/2.5.1 phones fall back to meetings until updated):** `S` entries are
  `claim | postCheck` (64 B); postCheck = SHA-256("PUPPOSTH" | pass), pass = HMAC(key, "PUPPOST1" | recipientId)
  (`Mailbox.postPass/postCheck/interest`). `M` = `inbox | pass | keep | slot | blob`; the 66-byte head is read and the
  pass checked against the inbox's registered check before the body is allocated; wrong pass or unknown inbox → `K` 0,
  drained, line closed. Registered inboxes persist in `mailbox/inboxes.txt` (`inbox check lastSeen`, saved by the
  pinger, 90-day TTL, ≤20000, least-recently-seen evicted, ≤64 new per address per hour). `S` must come first and within
  `claimWithinMs` 30 s; `W` before `S` closes the line (the app now sends `S` then `W`). Non-`M` frames ≤1 KB. Global
  `maxInFlightBytes` 96 MB, ≤10 lines and ≤60 new connections/min per address. Kept letters: unique file names
  `<inbox>-<slot>-<id>.msg` (old names still load; duplicates keep the newer), written after live delivery and outside
  the lock. Web page neutral ("Relay is running.", no app name) with nosniff/CSP/no-referrer headers. `Line.drain`
  makes a refusal reach the phone before the close.
- **Speed:** LAN try uses a 1.5 s connect timeout (was 6 s) when letters reach the partner; auto-sync debounce 2 s
  (was 4 s); a sync queued for a meeting goes as a letter as soon as the partner is covered (`sendWaitingByLetter`,
  on presence, on line connect via `sendAllWaiting`, and in covered slots) instead of waiting for a meeting.
- **Not changed (explained to the user):** phone↔relay transport isn't encrypted beyond the sealed letters (content is
  end-to-end; observers on the path see claims/inboxes/sizes and could only disrupt). The PC's firewall rule for Java
  allows any Java program on any port (Public profile): a tighter rule is in relay/README, needs the owner's OK and an
  admin shell. The debug APK has WebView debugging on.

**Tests run:** JVM 77 (`RelayLineTest` 15: + post pass required and line closed, registry survives restart, silent
connection closed, a stranger can't make the relay read a big letter, neutral page); Node 91; lint 0 errors; device 46.
Emulators + test relay: paired from far away, task as a letter (~2 s incl. debounce), B stopped → kept, relay killed
and restarted (registry from disk) → B opened → delivered and acked. Owner's relay restarted on 2.5.2: line hello and
neutral page answered on the public IPv4.

## 35. PupRelay.exe: the relay with a setup window (2026-12-07)

The owner asked for a way for less technical people to set up the relay without PowerShell, finding their IPv4 or
port forwarding. The phone app is unchanged (still 2.5.2); this is a Windows package of the same relay.

- **`relay/src/com/puptracker/relay/RouterSetup.java`** (plain Java, no libraries; compiled into the JVM tests with the
  relay): UPnP IGD client. SSDP M-SEARCH from each private IPv4 interface; answers only from private/link-local
  addresses; the description must come from the responder's own address, and every control URL must be on it (literal
  addresses only, no redirects, no proxy, 128 KB cap, regex parsing with no entity expansion). Picks WANIPConnection:2
  > :1 > WANPPPConnection:1, preferring one that knows a public address. `externalAddress`, `forwardedTo`/`mapping`,
  `forward` (lease 0, falls back to 7 days; never replaces a forward to another device unless its description is ours,
  which means this computer got a new LAN address), `unforward` (only ours), `openIpv6`/`renewIpv6`
  (WANIPv6FirewallControl pinhole, 1 day), `relayAnswers` (GET / → "Relay is running"), `isPublicIpv4`, `isLocal`.
- **`relay/setup/src/com/puptracker/relay/setup/RelayApp.java`** (Swing + tray; not in the Android test source set):
  "Set it up for me" = elevated firewall rule (one UAC prompt: removes every rule for this exe and any named "Pup Tracker
  relay", adds Allow TCP 48400 for this exe, all profiles) → start relay on `::` → router (UPnP) → autostart (HKCU Run
  `PupTrackerRelay` = `"<exe>" --background`) and keep-awake (hidden PowerShell holding
  `SetThreadExecutionState(ES_CONTINUOUS|ES_SYSTEM_REQUIRED)` and `Wait-Process` on the relay's PID, so it ends with it).
  Address shown = router's public IPv4, else a typed one (box appears when the router can't say), else the computer's
  lasting IPv6 (SuffixOrigin Dhcp/Link, never the temporary Random ones). **Check** tests IPv4 from the PC (works when
  the router does NAT loopback; says to use a phone on mobile data otherwise; IPv6 can't be checked from the PC).
  Refresh every 20 min (forward, pinhole, address; tray balloon if the address changes). Second launch signals the first
  through `data/running.txt` (loopback port + random token) and exits. Log `data/relay.log` rotates at 1 MB.
  "Remove setup…" undoes startup, router forward (ours only) and the firewall rule (UAC), then quits. Data: `data\` next
  to the exe if writable, else `%LOCALAPPDATA%\PupTrackerRelay`. Options `--background --port --data --bind`.
- **`relay/setup/build-exe.ps1`**: javac (release 17) → jar → `--make-icon` (the app's paw drawn in Java2D, written
  as a PNG-in-ICO) → jlink (java.base, java.desktop) → jpackage `--type app-image` (no WiX needed) → adds
  "Start here.txt" → `dist/PupRelay-2.5.2-windows.zip` (28 MB). Unsigned: SmartScreen shows "More info → Run anyway".
  jpackage's launcher runs the JVM in a child PupRelay.exe (same path, so the firewall rule by program path matches).

**Tests run:** `RouterSetupTest` 10 (fake IGD over loopback: find + external address + forward/unforward, never takes
another device's port, moves its own old forward, 7-day fallback, IPv6 pinhole open/renew/firewall-off, rejects a
description from another host, rejects control URLs on another host, XML escaping, relayAnswers, isPublicIpv4).
On the owner's PC, read-only: addresses and gateway found (0.5 s), firewall check (1 s), the router (the internet provider's gateway)
doesn't answer UPnP (UPnP is off there; TVs/Chromecasts answered and were ignored), NAT loopback works (the real relay
answered on the public IPv4 from the PC). Window rendered off-screen in four states. The packaged exe ran with
`--background --bind 127.0.0.1 --port 48402 --data F:\…` : relay answered, a second launch handed over and exited in
1.1 s, the keep-awake helper ended with it. **Not run here:** the UAC firewall step, autostart and a real UPnP router
(owner away / router has UPnP off / not changing the owner's router without asking).

## 36. v2.5.3 tappable invite links (2026-12-07)

The owner asked for the far-away invite to be a link that opens the app and joins, to make pairing less clunky.

- **Link:** `shareInvite` sends `Pup Tracker invite from <name>. Tap to join: http://<relay>/open#puptracker://join?i=<PUPI1…>&r=<inviter's role>&n=<name>`
  when this phone has a relay that isn't a bracketed IPv6 address (`relayForLinks`), else "Copy this whole message…"
  plus the bare `puptracker://` link. No emoji (an emoji makes an SMS UCS-2, about 3× the parts). `r`/`n` are
  unauthenticated hints for the UI only; the real name comes in the number check.
- **Relay `/open`** (`PupRelay.OPEN_PAGE/OPEN_SCRIPT/OPEN_SCRIPT_HASH`): generic page; script follows
  `location.hash` only if it matches `^[a-z][a-z0-9.+-]{1,30}://join\?[A-Za-z0-9._~=&%-]{1,4000}$` and isn't
  intent/javascript/data/file/content/http(s)/ftp/blob/about/chrome/market/vbscript; CSP `script-src 'sha256-…'`;
  `X-Robots-Tag: noindex`. Any other path → the plain "Relay is running." page.
- **App:** manifest VIEW filter `puptracker://join` (DEFAULT + BROWSABLE). `MainActivity.takeShare` keeps the URI as
  shared text (cleared after). `onWindowFocusChanged(true)` → `focus` event → `checkCopiedInvite()` (only when not
  paired, or on the "We're apart" screen; not while joining/inviting/verifying) → bridge `clipInvite()` →
  `copiedInvite()`: reads the clipboard only if its timestamp (API 26+) is newer than the last one looked at and under
  20 min old, then only returns a valid, unexpired invite that isn't this phone's own or the one it's joining
  (`LanSync.isOwnInvite`). Android 12+ shows its "pasted from your clipboard" note when it reads.
- **One-tap join:** `offerJoin` (link, share, copy) → `#join-dialog` "Join Sam's invite?" with `#join-role`
  preselected to the match of `r` (`MATCH_ROLE`), else the usual default. **Never joins by itself:** roles lock once
  paired (owner/pup), and any web page or app can fire a `puptracker://` link. Join → `joinInvite` with that role
  (`joinRole` keeps the far view's role picker on it until the partner is added or it's cancelled) → the number check
  as before.

**Tests run:** JVM 88 (+ `RelayLineTest.theLinkPageHandsTheLinkToTheAppAndSaysNothingElse`); the page script run
in Node against 10 hashes (only the real app link opens); Node 91; lint 0 errors; device 46. Emulators: B made an
invite with the test relay; the text was delivered to A's Google Messages (emulator SMS), where the whole
`http://…/open#puptracker://…` link was tappable; the bare `puptracker://` link was not. Chrome on the test emulator
stopped at its first-run terms screen (not accepted), so the browser→app hop was done with the same VIEW intent the
page fires: A showed "Join Pup's invite?", Join → both showed 080 190 → confirmed → paired. Share → Pup Tracker with
`r=organizer` → "Participant: they lead" preselected. A copied invite on B → offered after switching back, not offered
again the next time. Owner's relay restarted on 2.5.3: `/open` and `/` answer on the public IPv4.

## 37. v2.5.4 far-away pairing works while the inviting app is closed (2026-12-07)

**Bug (owner's phones):** A on mobile data made an invite and sent it by SMS; B tapped the link → Join → "Meeting
your partner's phone at their relay computer…", then nothing. The relay log showed "joined two phones" every half
minute, so both reached it.

**Cause:** Android's cached-app freezer. The inviting person leaves Pup Tracker to send the invite; with no
foreground service the process is cached and frozen within seconds (Android 13 emulator with
`freeze_debounce_timeout` 10 s reproduces it: `isFrozen=true`). Its relay connection stays open in the kernel, so
the relay joins it to B, but the frozen app never sends its knock: B's `negotiate` times out after 15 s
("pairing punch failed: SocketTimeoutException"). On the same Wi-Fi the joiner connects straight to A's server
socket, which is why "together"/same-Wi-Fi pairing still worked. Emulator relay tests passed before because both
apps stayed in the foreground.

**Fix:**
- `LanSync.farPairingActive()`: an invite from afar is open (not "We're together"), or joining one.
- `LiveService` also runs for that (mode PAIRING; Live notifications are mode LIVE, unchanged): notification
  "Pairing with your partner" (`pair_wait_title`/`pair_wait_text`, channel `live`, type connectedDevice as before).
  Started from the bridge's `createInvite`/`joinInvite` while the app is in front (`stayAwakeForPairing`), checked
  again every 15 s and on every `pairResult` (`SyncHub` → `LiveService.refreshIfRunning`): stops when the pairing
  ends, switches to LIVE when the pairing finished and Live is on. `START_NOT_STICKY` for a pairing.
  `setBackgroundListening(false)` on destroy only if it had been set (LIVE).
- Joiner: met but no answer (timeout/EOF in `negotiate`) → stage `noAnswer`: "Reached the meeting point, but your
  partner's phone didn't answer. Ask them to open Pup Tracker (or update it)…".
- Host text: "You can switch to your messenger: Pup Tracker keeps waiting (you'll see its notification)."

**Tests run:** JVM 88, Node 91, device 46, lint 0 errors (4 old warnings). Emulators against the owner's relay at its public
IPv4 (hairpin through the router), `setPunchMode("both")` (no direct connection; UDP, TCP punch and relay race):
2.5.3 with B in the background (frozen) → A "met over relay", then SocketTimeoutException, no number (the bug).
2.5.4: B in the background stays `curProcState=4` (foreground service), not frozen → met over relay, both showed
085 926, confirmed, paired (Sam organizer / Pup participant); B's service stopped by itself. Live notifications on →
service in the foreground, background listening on; off → service gone.

## 38. v2.5.5 pairing from afar with a locked phone, and a "Details" list (2026-12-07)

**Report:** still no pairing apart (mobile data, possibly separate Wi-Fis). Relay log: "joined two phones" at
17:24:30, 17:25:00, 17:25:30 with one more connection left open after each, so they met and one side never
answered.

**Cause:** 2.5.4's foreground service stops the freezer, but not the processor sleeping. A locked phone suspends
its CPU; the pair loop's `Thread.sleep` (monotonic clock) then runs late, and a `RelayLink.meet` already waiting at
the relay can't check its deadline or answer when joined. Background *sync* already handles this
(`PunchWakeReceiver`: exact alarm + wake lock per slot); the pair loop had nothing. Emulators never suspend, so
2.5.4's test passed. On the same Wi-Fi the joiner connects straight to the host's server, so it never mattered.

**Fix:** `LiveService` in PAIRING mode holds a partial wake lock `PupTracker:pairing` (not reference counted),
renewed at every 15 s check with a 60 s timeout (so it lapses by itself), released when the mode changes or the
service ends. Plus a pairing trace: `LanSync.trace()` keeps the last 6 steps ({time, text, count}, repeats count
up), cleared on a new invite or join, sent as `remoteInvite.trace` / `remoteJoin.trace` and a `pairTrace` event;
the page shows it folded as "Details (what each try did)" (`pairTraceHtml`, open state kept across re-renders).
Steps: trying their phone directly (n addresses), met (relay / direct TCP / direct UDP), at the relay but they
didn't come, couldn't reach the relay, connected, didn't answer (exception class), dropped while pairing.

**Tests run:** JVM 88, Node 91, device 46, lint 0 errors (4 old warnings). Emulators, owner's relay on its public IPv4,
`setPunchMode("both")`: B made the invite, HOME, screen off (`KEYCODE_SLEEP`, `mWakefulness=Asleep`), forced deep
Doze → `PupTracker:pairing` held; A joined → both met over relay at the next slot, both showed 493 354, traces as
expected on both, confirmed → paired; afterwards the wake lock and the service were gone. Emulators can't truly
suspend the CPU, so the locked-phone case still needs the real phones (PHONE_TESTING 4c).

## 39. v2.5.6 the 1.11 way back as a second route: a reply alongside the relay (2026-12-07)

**Owner's note:** pairing from afar worked once on 1.11.0 (Kennewick ↔ Spokane, one on a VPN Wi-Fi, one on the
home Wi-Fi), before relays existed.

**What changed since 1.11:** 1.11 joined directly, else the joiner showed a reply (`PUPR1.`); once the inviter
pasted it, both phones punched toward each other every half minute (TCP, later also UDP). Since 2.4, when the
invite carries a relay, `joinFirstTry` skipped the reply: the inviter never learned the joiner's addresses, so
`pairWindow` on the inviter ran `punchBoth(null, …)` = relay only. The relay became the only way, with no
fallback. (Direct joining is unchanged: `tryJoinDirect` still runs first every slot, and the server still admits
public connections while an invite is open.)

**Change:**
- `joinFirstTry` with a relay also prepares `joinReply` when this phone has an address to offer
  (`addrs` or `endpoint`); status `remoteJoin.relays` (the inviter's relays) for the link.
- Joiner UI: with a relay, a quiet "Taking more than a minute? Also send your partner this reply…" +
  **Send a reply too**; without a relay the old wording. The reply is shared as
  `http://<relay>/open#puptracker://join?p=PUPR1.…` (the relay's page pattern already allows it; no relay change),
  else as plain text with the code.
- Inviter takes it from the link/share (`takeShared` PUPR1 branch → `useReply`), from the clipboard
  (`copiedInvite` returns a PUPR1 text only if `LanSync.isReplyToMyInvite` — HMAC with the invite secret — and no
  reply yet; `checkCopiedInvite` while an invite waits), or pasted as before. A reply with no open invite → toast.
- Trace: "Got their reply: trying their phone directly too".

**Tests run:** JVM 88, Node 91, device 46, lint 0 errors (4 old warnings). Emulators, test mode, `setPunchMode("udp")` (no
direct, no TCP, no relay), B's invite carrying a relay: A joined → "Send a reply too" shown; A's reply opened on B
as `puptracker://join?p=…` (VIEW) → hasReply, trace line → next slot both "met over udp", both 249 223, confirmed
→ paired (Sam organizer / Pup participant).

## 40. v2.5.7 audit of pairing from afar (cellular / different Wi-Fis) (2026-12-07)

**Owner's question:** what else can make pairing apart fail, and why did 1.11.0 pair "instantly" with no reply?
**1.11:** the joiner connected straight to the inviting phone (`tryJoinDirect`), which was on a home Wi-Fi with a
reachable IPv6 address: no slot, no reply. That path is unchanged, but a phone on mobile data is almost never
reachable that way (carrier firewalls/CGNAT), so with Wi-Fi off the relay is the route that has to work.

**Found and fixed:**
- *Slow meeting.* Both phones went to the relay only at :00/:30 and stayed 12 s (`WINDOW_OPEN_MS`), so the
  number took up to half a minute, and a few seconds' clock difference (or a slow direct try first) could make
  them miss each other. Now `pairLoop`: an inviter with no reply yet stays at the relay `WINDOW_MS - 2500` of every 30 s, and both
  the joiner (invite has relays) and the inviter (has relays) go right away on their first pass (`now1`, joiner
  skips the direct try it just made). Emulators through the real relay (public IPv4, hairpin): number in about
  2.3 s on all 4 runs of the final build (15 s on a run before the inviter's first-pass change).
- *Relay idle cut during the number check.* PupRelay closes a joined pair after `idleMs` 120 s with no bytes;
  the number can show for `CONFIRM_TIMEOUT_MS` 3 min and nothing was sent meanwhile (mobile NATs drop idle TCP
  too). Now `RemotePair.decide` sends an encrypted `STILL_HERE` (2) frame every `keepaliveMs` 20 s until this
  person answers, and the reader skips them. Only when both pair infos carry `"pairKeepalive":1`
  (`KEEPALIVE_FLAG`, set in `myPairInfo`), so an older phone never sees a byte it doesn't understand. Emulators:
  number left 150 s through the real relay → paired.
- *Direct tries in a row.* `tryJoinDirect` tried each address with a 5 s connect, one after another (phones list
  several IPv6 addresses), eating the slot. Now `RemoteLink.connectFirst` opens all at once; the first that
  connects and passes the invite knock wins, the rest are closed.
- *A stalled exchange held pairing for minutes.* The pipe's read timeout before the number shows is now
  `PAIR_EXCHANGE_TIMEOUT_MS` 20 s (`runJoin`/`runHostPairing`); `Confirm.beforeNumber()` raises it to
  `CONFIRM_TIMEOUT_MS + 60 s` once the number is about to show.
- *Home-only relay address in links.* `relayForLinks` skips 10/8, 127/8, 192.168/16, 172.16/12, 169.254/16,
  100.64/10 and fc/fd/fe80 IPv6, so a link never points at an address that only works on the relay's own Wi-Fi;
  saving relays that are all home-only shows a toast naming PupRelay's "Address for the app".

**Known limits (not fixable in the app):** a network that blocks outgoing port 48400 (some guest/hotel/school/work
Wi-Fi or VPNs) can't reach the relay: the reply route or another network is the way then. Battery restrictions
("deep sleeping" apps on Samsung, etc.) can still stop the foreground service. The relay's public IPv4 can change
(home internet); invites then point at the old one until the address is updated. The relay refuses a second meeting
for the same token within `DUPLICATE_MS` 8 s (the loop's timing keeps well clear of it).

**Tests run:** JVM 91 (+3: keepalive with both on 2.5.7, an older joiner gets no still-here frames,
`connectFirst` all-at-once/winner/losers closed), Node 91, device 46, lint 0 errors (4 old warnings). Emulators:
relay route (punch mode both) ×4, 150 s number wait, reply route over UDP (no relays), same-Wi-Fi code pairing + sync.

## 41. v2.5.8 audit of syncing apart (cellular / different Wi-Fis) (2026-12-07)

**Owner's question:** after the pairing audit (§40), what else can stop syncing while apart?

**Paths reviewed:** `syncNow` (LAN → letter → `openDirect` → `queueForWindow`), `runWindowOnce` (slots, `punchBoth`
UDP/TCP/relay), the relay lines and mailbox (`RelayLine`, `updateLines`, `covered`, `syncByLetter`, `takeLetter`,
`ring`/`meetNow`), background merging (`SyncHub.mergeFromPartner` → `mergeInPage` / `LiveAlerts.receiveInBackground`),
`LiveService`/boot, wake alarms, network callbacks, and the relay's line/mailbox code (`PupRelay` pinger, claim,
post, keep).

**Found and fixed:**
- *Quiet line dropped by the network.* The relay pings every 8 min; mobile carriers' NATs, VPNs and some Wi-Fis drop
  idle TCP sooner, silently. The phone then looked connected (and the relay delivered "now" into a dead connection;
  kept letters waited) until the next 15-minute check. Now `RelayLine.kick(quiet)` — a check because nothing came for
  longer than `pingMinutes()+1 min` — that gets no answer calls `diedInSilence()`: the next connection asks for pings
  every 4, then 2 min (`MIN_PING_MINUTES`); a SocketTimeout on the line does the same. `resetPing()` on every change
  of network (`kickLines(true)`). The relay already honours the phone's ping minutes from the hello: no relay change.
- *Answer within the same millisecond counted as none.* `kick()` compared `lastHeard` timestamps, so a fast relay
  (same Wi-Fi, loopback in tests) answering within 1 ms made a healthy line look dead and dropped it. Now it counts
  frames (`framesHeard`). Found by the new test; present since 2.5.
- *No line check when the network changes but the addresses don't.* `networkChanged` returned early when
  `placesKey(myInfo())` was unchanged, which is the normal case on IPv4-only networks (no global addresses to list).
  Now it also compares the default `Network` and kicks all lines on any switch (emulator: Wi-Fi off → line back in
  ~4 s, next check-in at B in 1 s).
- *A sync to a closed app went nowhere.* `covered()` needed the partner online or `mailInSeq > 0` (a letter received
  from them). After pairing, if the partner's state already matched, it never replied, so the first phone kept using
  meeting slots, which can't reach a closed app, and gave up after 15 min. Now a partner whose inbox was ever seen on
  one of these relays (`onPresence` → `markSeen`, pref `lineSeen`) counts: the relay knows that inbox and the phone
  reads letters. Emulator: A's `mailInSeq` deleted, B force-stopped → A "mailbox", check-in → "Sent. … as soon as
  it's online"; B opened → B's `mailInSeq` = A's `mailOutSeq`.
- *A letter that couldn't be merged waited for the next reconnection.* `takeLetter` leaves it unacknowledged (page
  not ready, merge timeout); the relay only re-sends kept letters on a claim. Now `RelayLine.redeliver()` re-sends the
  claim 45, 90 and 135 s later at most (`redeliverLater`, `redeliverTries`, so a letter that can't be taken until
  the app opens isn't fetched over and over on mobile data), and `onForeground` does it after 4 s if one was missed.
- *Direct tries in a row.* `openDirect` (syncs and media when letters don't cover the partner) tried up to 6
  addresses × 5 s; now `RemoteLink.connectFirst` (all at once, §40).
- *Home-only relay addresses.* The settings status says when a line can't reach a 10.x/192.168.x/… relay address from
  here, and the "Saved Sam's relay computer" toast says so when the adopted address only works on its own Wi-Fi.
  The remote warning without Live notifications now says changes wait at the relay computer when there is one.

**Checked and fine:** Doze (the foreground service keeps network access), boot (`BootReceiver` restarts
`LiveService`), Android 14 foreground-service type (connectedDevice with CHANGE_NETWORK_STATE), relay session limits
for photos (30 min / 512 MB), kept letters surviving a relay restart (`keepIn`), duplicate lines to the same relay
under two addresses (the newest claim owns the inbox; duplicates dropped by `mailInSeq`).

**Known limits:** without Live notifications a closed app doesn't listen (letters wait at the relay); photos and
recordings need both phones listening at once (a letter starts the meeting); networks blocking outgoing port 48400;
battery restrictions; the relay's public IPv4 can change (both phones need the new address).

**Tests run:** JVM 93 (+2: a silently dropped line asks for pings 8 → 4 → 2 and resets on a new network, an
unacknowledged letter comes again on `redeliver()`), Node 91, device 46, lint 0 errors (4 old warnings). Emulators via
the real relay: both online → check-in at B in ~1 s; B closed + A's `mailInSeq` removed → letter kept → delivered on
open; A Wi-Fi off → line back in ~4 s, sync in 1 s.

## 42. v2.5.9 background push investigation, background checks, cheaper Live (2026-12-08)

**Owner's question:** can the relay be its own push service so Live notifications (and its permanent notification and
battery use) aren't needed? The owner supplied a brief asking to investigate UnifiedPush/ntfy first. Full write-up:
`BACKGROUND_SYNC_INVESTIGATION.md`.

**Finding:** without FCM, every UnifiedPush distributor (ntfy F-Droid/self-hosted, Sunup, …) keeps its own connection
in its own foreground service with a permanent notification. For one app with its own relay that is no gain (same
notification, same radio wake-ups, plus a second app, server and port), so it wasn't built.

**Built instead:**
- `MailCheckJob` (JobScheduler, 30 min ± 10, any network, persisted) → `LanSync.checkMail(30 s)`: opens the lines
  (`checking` makes `updateLines` run without the punch thread), waits for connect + 3 s quiet + the letter thread,
  closes them. Scheduled from `LiveService.sync` only when `LiveAlerts.checksOn && !isOn && canCheckMail()`.
  `receiveInBackground`/`setSnapshot` accept Live **or** checks (`takesInBackground`); `SyncHub` fetches proof media
  only with Live on. Web setting `bgCheck` (default true) → `setLive {check}`; `#check-box` in the Live panel.
- Discovery bursts: `startNsd` split into registration + `startDiscovery`; in the background `trimDiscovery` stops
  discovery and releases the multicast lock after `DISCOVERY_BURST_MS` (60 s) when `allCovered()`; `lookAgain` on a
  network move; every slot trims too. Without relays nothing changes.
- `RelayLine` ping steps `PING_STEPS` up to `MAX_PING_MINUTES` 25: after `growAfter` (3) relay pings, reconnect
  quietly (`renewing`: no onState(false), no back-off) asking for the next step; `diedInSilence` also lowers
  `pingCeiling` below the failed step; `resetPing` clears it. Relay: `pingMinuteMs` test knob only.
- `wakeHoldFor`: ~5 s instead of ~16 s for slots that only look after healthy lines (`linesNeedKick`).

**Verified:** emulators through the real relay (test mode): Live off + B closed → forced job took A's letter, answered,
inbox merged on open; Live on → job cancelled, multicast lock released ~60 s after closing, closed B got A's check-in
with a notification within the minute. JVM 94, Node 91, lint 0 errors / 4 old warnings.

## 43. v2.5.10 relay-only "Stay in sync when apart" card; kind notes per phone (2026-12-08)

**Owner's requests:** the sync-apart card doesn't need the connection code and test parts any more; it should be
about the relay (a button explaining how to set one up and test it) and show which relays this phone is connected
to. Kind notes need a keep time like Recent activity, and either partner may delete any note, on their own phone only.

**Card (`index.html` #remote-card, `app.js` renderRemote):** removed the `remote-toggle` switch, `remote-share`,
`remote-test`, `remote-code`/`remote-use`, `remote-endpoint`, the "How it works" list and per-partner Send/Test
buttons. Shows lines ("Connected to X ✓" / home-only hint / connecting), per partner online/mailbox/not seen, the
Live and alarms warnings. `#relay-guide-toggle` opens `#relay-guide` (PupRelay steps, address box, Save, Check
relay). `saveRelays` → `setRemote(!!value)` (`setRemoteSync`); `adoptRelays` (LanSync) now also sets `remoteOn`.
Phones with internet sync on and no relay get "Only sync on the same Wi-Fi"; a saved relay with sync off gets "Sync
through it". `useConnectionCode` (codes shared in from a messenger) and `onRemoteTest` stay.

**Notes (`core.js`):** `settings.notesKeep` (ACTIVITY_KEEP keys; UI offers 1d…forever) and `state.hiddenNotes`
(ids removed on this phone, saved with the state via `loadState`, capped at 1000). `visibleNotes` filters hidden and
old notes; `hideNote` (any note, local only; ledger untouched); `pruneNotes` in `persist()` like `pruneActivity`
(a partner's sync merges them back, the next save drops them again). `deleteNote` (sender tombstone) is kept for old
data but unused by the UI. Also fixed: `cleanSettings` now keeps `bgCheck` (2.5.9 lost an "off" on reload).

**Verified:** Node 93 (2 new), JVM 94, lint 0 errors; emulators: card shows "Connected to … ✓" and partner online,
Check relay answered; A's note removed on B stayed removed after two syncs while A kept it.

## 44. v2.5.11 home-screen widgets; no free clicks from the sound test (2026-12-08)

**Owner's requests:** a paw clicker widget for Doms/switches, set to one sub at a time (a menu picks who, and it
stays), for rapid clicks; a widget with upcoming tasks/routine that subs can complete from, proof included; and the
Settings sound test gave pups free clicks: it should cost what the agreed self-click costs.

**Sound loophole (`app.js`):** `paidClickRel()` = a relationship where I'm the pup (owner/pup) or a self-click price
> 0 is agreed. There `previewSound(kind, viaTest)` never previews the clicker (sound picker, volume); **Test** runs
`selfClick` in that relationship (agreed price, or its "agree a price first" reason). `playSound()` without a kind
(the "done" sound) uses the chime instead of the clicker there, so ticking a task off and on isn't a free click.

**Widgets (native):** `Widgets` (prefs `pup_widgets`: `data` from the page, `queue` of taps, `result_*`, per-widget
`target_<id>`, `arm_<id>`), `WidgetTapReceiver` (NOT exported; all widget buttons broadcast to it), providers
`ClickerWidget`, `TasksWidget`, `CheckinWidget` (exported for the launcher; only draw), `WidgetPickActivity` (dialog
list, not exported), layouts `widget_*.xml`, `xml/widget_*.xml`. A tap is queued, the widget answers at once (SoundPool
clicker at the app's volume unless sounds are off, 35 ms buzz, "🔔 ×n" / "Finishing…" / "Sending …"), then
`WidgetRunner.tapped` gathers taps for 0.9 s and hands them over: to `MainActivity` if it exists (event `widget`),
else to a **headless WebView** (same lockdown as MainActivity, `HeadlessBridge`: getInfo, setReminders,
takePendingActions, setSnapshot, takeInbox, getSyncStatus, syncNow, setWidgetData, takeWidgetActions, widgetResult,
isHeadless) that is destroyed 20 s after the last tap or when MainActivity is created. `SyncHub.onSyncEvent` sends
events to it when there's no activity. `LanSync.holdLines(ms)` opens the relay lines with the app closed (like
`checkMail`, extended by each tap) so the letter goes at once. Don't `goAsync()` in the tap receiver: Android delivers
a receiver's broadcasts one at a time, so holding one delays the next tap (seen: taps 9 s apart).

**Page (`app.js`):** `widgetData()` (pushed from `persist`, debounced): `targets` = partners with `C.canClick` "",
`tasks` = open tasks + today's undone routine steps that this person does (owner/pup: only the pup's), with
due/points/proof (needs a hand-in and I can't skip proof)/waiting, sorted by due, 8 max; `settings.widgetNames`
(core default true) hides titles. `applyWidgetActions()` (boot, resume, `widget` event): clicks per partner →
`sendNote({clicks})` after `canClick`; completes → `completeTask` at the tap time (proof tasks refuse: "tap 📷");
check-in → `addCheckinTo(allRels())` + `afterCheckin` (red wins in a burst); then save and `startSync` those
partners. 📷 opens MainActivity with extra `widgetHandIn` → bridge `takeOpenRequest` → `openHandIn`.

**Verified:** Node 94, JVM 94 (two loopback timing tests flaked while two emulators loaded the PC; all pass with them
stopped; they don't touch the changed code), lint 0 errors; emulators (API 33, paired, real relay): app killed → 5 quick paw taps = one ×5 click on
the partner; ✓✓ finished a task with the app closed and the points synced; 📷 opened the hand-in; 🟡 reached the
partner; the picker lists who can be clicked.

## 45. v2.5.12 app updates from the relay computer; release builds (2026-12-08)
**Signing.** Every APK since 2.4.0 was signed by `F:\Android\.android\debug.keystore` (cert SHA-256 `9b05ad2f…ad7f`,
valid to 2056). That key is now the release key: a copy at `F:\PupTracker-keys\pup-release.keystore`, named by
`keystore.properties` (gitignored; alias `androiddebugkey`, still the default password until the owner changes it).
When that file exists, **debug builds are signed with it too**, so debug and release install over each other. The
owner must keep a backup of the key file. Release builds: R8 + resource shrinking, not debuggable (so `js.sh`/`run-as`
don't work on them; test with debug builds or the UI). `proguard-rules.pro` keeps every `@JavascriptInterface` method
(the widgets' `HeadlessBridge` too, not just `MainActivity$Bridge`).

**Relay.** `PupRelay.serveUpdatesFrom(dir)` (`--updates`, default `updates`; start-relay.ps1 passes `relay\updates`;
RelayApp uses `data\updates`). `GET /pup-update/latest.json` and `/pup-update/PupTracker-*.apk` only (regex, no
slashes), 404 for anything else, 150 MB cap. The relay running before 2.5.12 answers those paths with its plain page
(200 HTML): the app treats that as "no update".

**App.** `Updater` (Java): `check` asks `LanSync.updateRelays()` (this phone's relays, then partners') over a plain
socket (HTTP/1.0, size-capped), keeps the highest valid `latest.json` in prefs `pup_update`. `install`: no
`canRequestPackageInstalls` → opens `ACTION_MANAGE_UNKNOWN_APP_SOURCES` (event `permission`; the page re-runs install on
resume once allowed). Else downloads to `cache/update/update.apk` with progress events, checks size + SHA-256, then
`getPackageArchiveInfo`: same package, versionCode == manifest and > installed, same current signer set as the
installed app. Then a `PackageInstaller` session with `USER_ACTION_REQUIRED` (API 31+), result to the non-exported
`UpdateResultReceiver` (explicit mutable PendingIntent) which launches Android's confirm screen. Errors: norelay,
unreachable, corrupt, notours, older, install, declined, permission, space. Events `update` {stage: checked | progress
| installing | permission | failed} carry the status; every stage but progress says busy=false (it was stale before).
**Page:** `autoCheckUpdates` on boot (+4 s) and resume: checks when the last check is over 24 h old, else
`announceUpdate` (the "Update ready 🐾" ask, once per versionCode via localStorage `pup_update_told`). Settings → App
updates panel (native only). `sayIfUpdated` toasts "Updated to X" when `pup_version` changes. `publish-update.ps1`
builds, checks the signer against `updates\signing-cert.txt` and that versionCode went up, writes the APK, then
latest.json atomically, removes older APKs, copies to `dist\`.

**Verified:** Node 94, JVM 95 (new `theRelayHandsOutUpdatesButNothingElseFromThatFolder`), lint 0 errors. Emulator
(API 33, test relay on 48401): 2.5.12 release installed over 2.5.11 debug with data kept; the old real relay → "newest";
a 2.5.13 re-signed with another key → "isn't a real Pup Tracker update"; wrong SHA-256 → "didn't come through right";
the real one → Install unknown apps → back → carried on → Android's "update this app?" → Cancel ("wasn't installed")
→ Install → 2.5.13, data kept, "Updated to 2.5.13 🐾". Clock +25 h → "Update ready 🐾" once; Later → not again.

## 46. v2.5.13 Samsung Auto Blocker step in app updates (2026-12-08)
Samsung's Auto Blocker (One UI 6+, Android 14+) blocks every install whose installer isn't the Play Store or Galaxy
Store, so it blocks this app's `PackageInstaller` session too (the owner hit it installing 2.5.12 from Files).
`Updater.samsung()` = manufacturer samsung and API 34+ (debug builds: prefs `pup_update` boolean `testSamsung`
pretends). There's no public intent for the Auto Blocker screen, so `autoBlockerScreen()` lists the activities of
`com.android.settings`, `com.samsung.android.lool` and `com.samsung.android.sm.devicesecurity` (declared in the
manifest's `<queries>`) and picks an exported, permission-free one whose name contains "autoblocker" (not a
dialog/popup/notice), preferring "setting…Activity". Else `ACTION_SECURITY_SETTINGS` (Security and privacy), else
Settings. Bridge `updateOpenAutoBlocker()` → "autoblocker" | "security" | "failed". The app never changes the setting.
**Page:** `startInstall()` (Settings Install button and the "Update ready" ask): on Samsung, asks "Switch off Auto
Blocker for a moment" (Open Auto Blocker / It's off already). Open → localStorage `pup_ab_off`=1, and on `resume` the
install carries on. Failure "install" on Samsung → says Auto Blocker stopped it. `remindAutoBlocker()` after
"Updated to X" (or a failure that wasn't the block) offers to open it again to switch it back on, once.
**Not verified on a real Samsung** (no device here): which screen opens on One UI. The fallback path was verified on
the API 33 emulator pretending to be Samsung: ask → Security settings → back → Android's confirm → 2.5.14 installed →
"Switch Auto Blocker back on? 🛡️" → its button opened Security settings. Node 94, JVM 95, lint 0 errors.

## 47. v2.5.15 half-open relay lines: watchdog, retry, network moves; relay connection log (2026-12-08)
**What was wrong.** After the push investigation (`PUSH_ARCHITECTURE_INVESTIGATION.md`), the "~100 s delay" turned out
to be a measuring mistake (peer `lastSync` only changes for relay letters; timed by B's `files/live-inbox-<peer>.json`
mtime and its notification `when=`, a check-in over Wi-Fi arrives in under a second, Doze or not). The real problem:
**half-open lines.** Emulator B's line to the real relay (reached through the home router's public address, i.e.
hairpin NAT) stayed ESTABLISHED on the phone (Recv-Q/Send-Q 0) while the relay no longer had it as the inbox owner:
A saw B as "mailbox", letters were KEPT, not handed over. Seen twice, the second time with B awake (the relay's
silence limit, ping + 2 min, after its ping never reached B). The relay pings on its own clock from when a line opens
(`lastPing`), regardless of other frames. B only noticed by its read timeout (2N+1 min) or a 15-min line slot
(`kickLines(false)` needs quiet > N+1), so up to ~25 min of letters waiting. Not reproduced against a test relay at
10.0.2.2 (no router in between), so it's the home router forgetting quiet hairpin connections after some minutes;
mobile networks do the same with their own timeouts.

**Phone (RelayLine):** `Handler.onPing` (default no-op) after answering each 'p'. `post()` with no answer in time now
drops the connection (it was dead though open) before throwing. `awaitConnected(ms)`. `reconnect()`: a fresh connection
now, not counted as a silent death and not reported as down (`renewing`), or a wake-up of the backoff wait if it's down.
**Phone (LanSync):**
- **Watchdog slot.** When letters cover every partner and nothing waits, `nextSlot` no longer returns 15-min clock
  slots: it returns `min over lines of lastHeard + pingMinutes + 90 s` (`lineDeadline`, 0 if a line is down → the old
  15-min slots), at least `lastLineCheck + 30 s`, and sets `watchdogSlot`. Each relay ping calls `lineHeard()`, which
  moves the alarm later (`scheduleWake`), so a healthy line never wakes the phone by itself (about 96 fewer alarms a
  day) and a silently dead one is kicked ~1.5 min after its missed ping (`kick(true)` → reconnect, pings halved on that
  network). `punchLoop` takes the later time for watchdog slots, doesn't skip a late one, records `lastLineCheck`.
  `wakeHoldFor`: a watchdog slot that's late still gets an 18 s hold (enough for `kickWaitMs`).
- **Network moves** (`networkChanged`, default network changed): `moveLines()` = `resetPing(); reconnect()` on each
  line, instead of a check that waited for the old connection to fail.
- **postLetter:** on IOException, waits up to 12 s for the line to reconnect and posts once more (POST_WAIT_MS 20 s).
**Relay:** `--verbose` logs each line: opened (address, ping minutes), claims (first 8 hex of each inbox, takeovers
"from line Y"), posts (handed to line Y / kept / NOT kept), drops with the reason (phone closed it, bad frame, letter
refused, closed by the relay, silent N s, exception). Lines have ids. `start-relay.ps1` passes `--verbose` unless
`-Quiet`. Relay protocol unchanged; old phones and old relays work as before. **The owner must restart the relay**
(stop-relay.ps1, start-relay.ps1) to get the log.
**Tests:** RelayLineTest `aLetterNobodyAnswersStartsTheLineOverAndCanGoAgain`, `movingNetworksConnectsAgainQuietly`,
`eachRelayPingIsReported`.
**Verified:** Node 94, JVM 98 (3 new), lint 0 errors, debug + release build. Emulators (API 33, both on the real relay
via the public IPv4, B with Live on in the background, A open): B's line opened 17:10; the relay's 17:18 ping never
reached it; B's watchdog checked at 17:21:36 (last frame 17:12:06 + 8 min + 90 s), found it dead and reconnected
within seconds, about 30 s before the relay itself would have dropped it. The new line asked for 4-min pings, held
for 12 min with no further checks, then renewed normally after 3 pings. B in forced deep Doze: A's yellow check-in
(letter through the relay) was a notification on B about 1 s after submitting. B's Wi-Fi off: its line moved to mobile
data within 3 s; Wi-Fi back: back on Wi-Fi within 4 s (old connection closed); A saw B online throughout.
**Not verified:** a real Samsung over a night on mobile data, and battery use (PHONE_TESTING 4i). Known leftover: when a
line renews for longer pings, it's down for a moment, and if the slot clock lands right then the phone runs one
ordinary 2-min meeting slot (up to ~75 s awake); old behaviour, a few times per network.

## 48. v2.6.0 several partners: people row, focus, attention badges, tasks split by side (2026-12-08)
**Why:** the owner, paired with 3 people, saw the UI fall apart as pairings grow: the header pill overflowed, the
hero points chip became "A: 30 pts · B: 0 pts · C: 85 pts", the clicker stacked a row per partner (plus greyed "Click
myself (X)" rows), Settings repeated a big "Not syncing?" block per partner, the relay card had a long line per
partner, and Live said "Listening for A, B & C". They asked for a split between tasks *I* must do and tasks for others,
and for ways to tell at a glance what is from whom and what needs attention.
**Design (app.js unless noted):**
- **Focus.** `focusId` (localStorage `pup_focus`): "" = everyone, or a partner's deviceId. `focusRel()`,
  `shownRels()`, `eachShown(fn)`, `multi()` = several partners and no focus. With a focus, `renderAll` sets
  `state` to that relationship and every section uses the single-partner layout, so adding things goes to that person.
  A focus on someone unlinked is dropped. The people row (`#people-bar`, sticky, horizontal) has "Everyone" plus a
  chip per partner with a badge count; hidden in Settings/More and with one partner. A "Showing only X's things · Show
  everyone" line sits on the home card while focused. **Alerts, red and pause are never filtered.**
- **Attention (core.js, tested):** `taskSide(state, task, me)` → mine/shared/theirs; `todayCounts(state, now, me,
  sides)`; `attention(state, me, now)` → items waiting for me (partner alert, requests to me, proof to review,
  consequences to answer, agreements waiting for me or due for review, unopened ready letters to me, my late tasks),
  each with the tab it belongs to. Used for person rows, people-row badges and bottom-tab badges (`renderNavBadges`).
- **Home card, several partners:** `renderPeople` replaces the clicker/overview: one `.person-row` per partner (colour
  bar, avatar, name, role tag, points, what waits / last check-in, a 🔔 button when that person can be clicked),
  sorted red > yellow > waiting > rest, first 5 then "Show all N". Progress counts only my and shared tasks ("for you
  today"); the points chip is hidden (points are per relationship and show on each row).
- **Alert banner:** `unseenAlerts()` across all relationships, red first, then newest; shows the first and "Also: X
  (yellow)…"; "Seen all" stores up to 40 ids in `pup_alert_seen` (JSON; the old single id is still read). Before this,
  a newer yellow from one partner could hide another partner's red.
- **Tasks:** "Yours to do" (mine + shared) and a new `#oversee-section` "Their tasks": one `details.person-group` per
  person I lead with counts (open, done today, proof to check, late, next due) and "＋ Task for X" (opens the form with
  X picked). Groups are open with ≤2 people or when opened by hand (remembered for the session).
- **Rewards:** one foldable shelf per relationship with its points. **Check-in:** person cards coloured, red/yellow
  first, more than 5 → "Show all". **Notes** list scrolls inside its card (max 70vh). **Agreements:** "Needs you" chip
  and sorted first (`agreementNeedsMe`).
- **Colours:** `PERSON_COLORS` (8) by `book.order`; `pcStyle(id)` sets `--pc`, `--pc-soft` (hex+24), `--pc-line`
  (hex+73) inline. No `color-mix()`: the API 33 emulator's WebView is Chrome 109 and doesn't support it.
- **Settings:** compact `partner-card` (avatar, name, role tag, last sync + relay state, Sync now, Unlink, "Not
  syncing?" link toggling the address box, state kept in `helpOpen`). Relay card groups partners by state in one line
  each when there are several. Header pill is a button ("N PARTNERS", full names in aria-label) that opens Settings.
- **Names in running text:** `namesShort()` (≤3 names / 40 chars, else "your N partners"), `namesPossessive()`,
  `liveName()` for the Live notification (≤32 chars, else "N partners").
- **Dev harness (not shipped):** `tools/ui-preview/serve.js` (node, 127.0.0.1:5178) serves the assets with
  `mock-bridge.js` (pretend AndroidBridge) before boot-check.js and `seed.js` before app.js. `?partners=0..8` builds a
  pretend book (owners, pups, equals, a long name, a red and a yellow check-in, requests, proof, letters…),
  `&fresh=1` rebuilds it. `.claude/launch.json` entry "ui-preview".
**Verified:** Node 97 (3 new: taskSide, todayCounts, attention), JVM 98, lint 0 errors, debug + release build. In the
harness at 375x812 with 1, 3 and 8 partners: every tab, focus on/off, "＋ Task for Kai" preselects Kai, a person-row
click, Settings and relay card, no console errors; one partner looks as in 2.5.15. API 33 emulator (A, one real
partner): installs and opens, tab badge shows, people row hidden; its WebView (109) supports every CSS feature used
(sticky, flex gap, line-clamp, 8-digit hex). **Not verified:** several real partners on phones (emulators only have
one pairing; the owner's Samsung with 3 partners is the real test, PHONE_TESTING 4j); TalkBack reading of the new rows.

## 49. v2.6.1 relay security review; remote control of the relay from the owner's phone (2026-12-08)
**Why:** a partner of the owner was uneasy about the relay. The owner asked for a security review of the relay and the
app, fixes for what's found, and (if possible) a way to restart the relay from their phone. The owner allowed
restarting the real relay for this change (they were away from home).
**Review (what holds):** letters are AES-GCM sealed with a key from the pairing key, bound to inbox and slot, with
from/to, freshness and a never-decreasing sequence checked on arrival (no replay, no redirect); inboxes are hashes of a
pair-only claim; posting needs a pair-only pass (checked against a registered hash before the body is read); joins use
an HMAC token and the phones then authenticate with the key; remote pairing needs the human-checked number; updates are
safe over plain HTTP (size + SHA-256 + same signer + higher versionCode + Android's own prompt; notes capped and shown
as text). WebView: own page only, no file/content access, bridge checks `trusted()`, cleartext off, backup off, only
the launcher-facing widget providers exported. Relay parsing is length-bounded everywhere, files are name-checked.
**Findings fixed in the relay:**
- **IPv6 limits:** every per-address limit (connections, lines, connects/minute, new inboxes/hour, stored bytes) was
  keyed on the full address. A home or phone has a whole /64, so one person could pass every limit, fill the 20 000
  inbox table (evicting offline phones' inboxes, so their partners' letters got refused) or the 512 MB letter store.
  Now `addrKey()`: IPv4 address, or the IPv6 /64. Line.addr and Kept.from use it.
- **Addresses in the log:** the verbose log (2.5.15) wrote full phone IPs into relay.log for ever (the README said "no
  addresses"). Now `masked()`: `a.b.x.x` / first three IPv6 groups.
- **Log growth:** relay.log was a cmd `>>` redirect and grew without end. Now `--log`: `PupRelay.LogFile` appends and
  rolls over to `.1` past 5 MB (stdout and stderr). Java start failures go to relay-start.log (overwritten each start).
- Not changed (noted for the owner): connections aren't TLS (contents are sealed anyway; an ISP sees who/when/how much);
  the relay is open to anyone who speaks its protocol, limited by the caps (a "private relay" key would close that, but
  needs a protocol change for every phone: offered as an idea); the update channel is plain HTTP (safe, see above).
**Remote control (relay):** "PUPADMN1" → 'H' 1 | challenge(32) (or 'X' OFF/LOCKED); phone: command(1) | HMAC(key,
"PUPADMIN1"|challenge|command); relay: 'O' | len(2) | JSON | HMAC(key, "PUPADMOK1"|challenge|command|JSON), or 'X'
WRONG/CANT/UNKNOWN. key = SHA-256("PUPADMINKEY1" | 16-char code from the pairing-code alphabet, 80 bits). Lock: 5
wrong per address-key or 20 in all per clock hour. Commands: 's' status (`statusJson`: version, upMs, lines,
connections, joins, kept, keptBytes, inboxes, canRestart, update = versionName in updates/latest.json), 'r' restart
(`restartAction`; null → CANT). `--admin file` reads or makes the code (`adminCodeFile`); `--restart-with script`
sets restartAction (only with --admin): spawn `powershell -File start-relay.ps1 -WaitFor <pid> -Port p -Java <this
java> [-Quiet]` (output to relay-restart.log), then `close()` and exit. ProcessHandle is reached by reflection because
PupRelay.java is also compiled into the app's JVM tests against android.jar. `VERSION = "2.6.1"`.
**start-relay.ps1:** passes `--log`, `--admin admin-code.txt`, `--restart-with` itself; `-WaitFor` waits for the old
process and the port; the "already running" check now matches the port (a test relay copy on 48401 doesn't block it).
**App:** `sync/RelayAdmin` (normalizeCode, key, ask → JSON or `Refused(reason)`; checks the relay's signature).
LanSync: `relayAdminSave(relay, code)` checks the code with a status call before saving; the key is stored wrapped
with the Keystore (`wrap`, new `unwrap` shared with `loadKey`) in prefs `adminKey` + `adminRelay`; `relayAdmin("status"
|"restart")`, `relayAdminForget`, `relayAdminRelay`; event "relayAdmin" { ok, command, relay, status | error }. UI in
the relay guide box: code field + Save, then Check on it / Restart relay (confirm) / Forget code.
**Not done:** PupRelay.exe (RelayApp) doesn't turn remote control on yet (it would need the code shown in its window
and an in-process restart); the app says "isn't turned on" for such relays. CLAUDE.md's rule that Claude never
restarts the real relay is unchanged (only the owner may change it).
**Verified:** Node 97, JVM 107 (RelayAdminTest 9: same key both sides, status, wrong code + lock, restart only with a
way and the code, off without a code, code file, /64 keys and masking, log roll-over), lint 0 errors, builds. Test
relay on 48401 started by a copy of start-relay.ps1 (the real WMI path), emulator A (API 33) pointed at 10.0.2.2:48401:
wrong code refused and not saved, malformed code caught, right code saved with status; Restart relay → new relay
process within 3 s, old one gone, the phone's line back within 1 s, Check on it → "running for 0 min". The first try
found a reflection bug (IllegalAccessException); the relay logged it and kept running.
**The real relay was NOT restarted:** it had been started from an administrator window (its command line is hidden from
a normal window, `Stop-Process` → Access denied). Not elevated on purpose (never approve UAC). A start attempt then
failed silently: the port was taken, and the new relay couldn't open relay.log (still held by the old cmd window), so
its error was lost. Fixed: `LogFile` falls back to the console (relay-start.log) when the file can't be written (test
`aLogFileThatCantBeOpenedWritesToTheFallback`); start-relay.ps1 refuses with a message when the port is already in use;
stop-relay.ps1 says when something holds the port but the window can't see it (an admin-started relay). Security
note for the owner: run the relay from a normal window; it doesn't need administrator rights. JVM tests: 107.


## 50. v2.7.0 private relay (relay key); PupRelay.exe 2.7.0 with remote control (2026-12-08)
**Why:** the owner wants people to feel the phone app and the PC relay are secure from strangers: "implement the
private relay key" (offered in §49) and "update PupRelay.exe so it's compatible and user friendly".
**Relay key (PupRelay):** 16-char code (same alphabet as the admin code, 80 bits); key = SHA-256("PUPRELAYKEY1" |
code). `--key relay-key.txt` reads or makes it (`keyFile()`): first line the code, then `private: yes|no`, then an
explanation; `setPrivate()` rewrites it (tmp + move). Handshake as a prefix to any protocol: "PUPKEY01" → 'C' |
challenge(16) (or 'X' NO_WRONG_KEY=10 when locked/no key); phone: first 16 bytes of HMAC(key, "PUPKEY1"|challenge);
relay: 'K' (then the usual PUPRLY1/PUPLINE2 hello on the same connection) or 'X' NO_WRONG_KEY. Lock: 20 wrong per
address-key per clock hour (`maxWrongKeysPerAddress`, cleared with the admin hour). Private mode (`privateOnly`): a
keyless meeting/line gets 'X' NO_PRIVATE=9 right after its first 4 bytes. GET (page, /open, /pup-update/) and PUPA
(remote control) are handled before the key check, so they stay open. Turning private on closes every open keyless
socket (`plainSockets`); keyed ones are in `keyedSockets`. Usage memory: `keyedSeen`/`plainSeen` (address-key → last
seen, 24 h). Admin: new commands 'p' (private) / 'o' (open), CANT when there's no key; `statusJson(adminKey,
challenge)` adds private, keyedPlaces, plainPlaces, keyedNow, plainNow and "key" = hex(code XOR HMAC(adminKey,
"PUPKEYWRAP1"|challenge)) (sealed per answer). `VERSION = "2.7.0"`. start-relay.ps1 passes `--key relay-key.txt`.
.gitignore: relay/relay-key.txt, relay/*.tmp.
**App:** `sync/RelayKey` (normalize/format/key, `split("addr#KEY")`, `prove(socket, target, timeout)`, keys remembered
per connect address in a static map, `Refused(PRIVATE|WRONG_KEY)`). `RelayLink.meet` and `check`, `RelayLine.
connectAndServe` call `prove` right after connecting; `Outcome.needsKey/wrongKey`; line problems "private relay" /
"wrong relay key"; relayState "private"/"wrongkey" with plain messages. LanSync: `relayTargets` (now an instance
method) registers each relay's key for its addresses; `relayKeyFor(relay)` = saved (prefs `relayKeys` JSON) → newest
partner's info → `heardKeys` (invites/pairing, this run). `RemoteLink.Info.relayKeys` → "relaykey host:port CODE"
lines (only for relays in the info; old phones ignore unknown lines); `myInfo()` includes them, so they travel in the
encrypted address exchange, connection codes and invites. `setRelays` accepts `address#KEY`. RelayAdmin unseals the
key into "keyCode"; `askRelay` saves it (`saveRelayKey` → reconnect that line so it proves the key, then tell online
partners). New letter kind `Mailbox.PLACES` ('P', SLOT_NOW): `sendPlacesByLetter(peer)` when the partner comes online
on the line and the info changed or is 30 min old; the receiver stores it and answers likewise. Needed because
partners who only ever meet through the relay never exchanged addresses after pairing (found on the emulators). Older
phones ignore unknown kinds (NOW: dropped; kept slots: acked). UI (relay guide → Run this relay yourself?): a box with
Open/Private state, "Right now: N connections with the key, M without", last-day networks, **Make it private** (warns
when keyless phones were seen) / **Open it to everyone**, **Share address with key** (share sheet); "Check on it" runs
by itself when the guide opens; "Connected to … ✓ 🔒" for keyed lines; Check relay says "and this phone has its key 🔒".
**PupRelay.exe (RelayApp) 2.7.0:** starts the relay with the key file and the admin code (data folder), restartAction =
in-process restart (`restartRelay`: close, wait for the port, start again with the files as they are). New window
section "Who may use it": Private checkbox (confirm dialog that counts keyless connections), state line, relay key +
**Copy address with key**, remote-control code (hidden; Show / Copy) with where to type it. `PupRelay.keyedAndPlain
Now()` for the window. build-exe.ps1 default version 2.7.0; "Start here.txt" steps 5–6.
**Compatibility:** an open relay behaves exactly as before for every phone. A 2.6 relay never answers "PUPKEY01" with
'C' (it reads it as a bad hello and closes), so a phone with a key for an old relay can't use it: only happens if
someone types address#KEY for a relay that has no key, and the line then says so. Phones < 2.7 can't use a private
relay but can still update from it.
**Verified:** Node 97, JVM 119 (RelayKeyTest 12: same key both sides + address#KEY parsing, open relay with/without
key, private: none/wrong/right key, wrong-key lock, meeting at a private relay + needsKey, line needs the key, turning
private drops keyless lines only, owner gets the key sealed + p/o commands, key not on the wire in the clear, key file
keeps key + setting, page still served when private, relaykey lines round-trip and malformed ones dropped), lint 0
errors. PupRelay.exe built (28 MB zip), run on 127.0.0.1:48401 with a test data folder (setup pre-marked done, router
"manual", so no firewall/router changes): made relay-key.txt and admin-code.txt; a test client did status, private
(file says yes), restart (same process, new relay, still private); window screenshot checked. Emulators A+B (API 33)
on a test relay at 10.0.2.2:48401: A saved the admin code and got the right key (matches relay-key.txt), line
reconnected with it; after the PLACES letter fix B stored A's info with the relaykey line; Make it private on A's
screen → B's keyless line dropped and came back with the key within 2 s (keyedNow 2, plainNow 0); a test letter went
both ways; B's Check relay: "has its key 🔒". Emulators set back to the real relay, test relay stopped, C: cleaned.
**Not verified:** real Samsung phones, the real relay (still runs the old code; the owner restarts it), PupRelay.exe
on a second PC with Set it up for me.

## 51. v2.7.1 old "clicked you" messages came back on every app open (2026-12-08)
**Report (owner):** the little message at the bottom ("so-and-so clicked you ×N", "New note from …") showed every time
the app opened, even for things hours old.
**Cause:** notes removed on this phone (`hideNote`) or older than its "Keep for" (`notesKeep`) are only taken out by
`pruneNotes`, which ran when saving (`persist`). Every partner sync merges the partner's full note list back in, and
`announceIncoming` compares against the notes from before the merge, so those notes looked new: a toast each time
(most syncs happen right when the app opens, from `takeInbox` and the first sync).
**Fix:** `applyMerge` ends with `pruneNotes(state, now)`, so removed/expired notes never reappear, not even between the
merge and the save. Test "notes removed here or past Keep for don't come back with a sync, even for a moment" (fails
without the fix). Node 98.
**Not verified on a phone:** the app path is mergeInto → applyMerge → announceIncoming, the same calls the test makes.

## 52. v2.7.2 the partner's points show when you both lead (2026-12-08)
**Report (owner):** sent Juniper a note with +20 pts; their Progress showed 0, so it looked like nothing happened.
**Cause (not a bug):** in "we both lead" (roles mode "equal") each person earns their own points, and `pointsPerson`
is this phone's own person, so Progress, Rewards and the people rows showed only your own points. The +20 was in the
shared ledger (for: Juniper) at once and reaches their phone at the next sync (2.5.15 reads it: "adjust" type).
**Change (app.js only):** `theirPoints(now)` = `C.summary(state, now, partnerId).balance` when the mode is "equal",
else null (with a pup, this phone already shows the pup's points). Shown in: the people rows ("you: X · Name: Y pts"),
Progress (`#partner-points` under the stats: "Name has Y pts (you each have your own points)"; several shown: one
per partner), Rewards ("You have X points to spend. Name has Y." / per-person shelf "you have X pts, Name has Y"), and
the note-sent toast ("Note sent with +20 pts 💖 · Name has N now", every mode). Counted from this phone's copy, so
sent points show before the partner's phone syncs (their own spending shows after the next sync).
**Verified:** emulator A (API 33, both lead with Wren): before "Wren has 0 pts"; sent a note with +20 from the
Check-in screen: toast "… · Wren has 20 now", Progress "Wren has 20 pts …", Rewards "You have 15 points to spend.
Wren has 20."; screenshot checked. The people rows (only with several partners) were not seen on an emulator.
Node 98, JVM 119, lint 0.

## 53. v2.7.3 answered requests leave the list (2026-12-08)
**Ask (owner):** requests should go away once they're declined or done.
**Change (app.js `renderRequests`):** the Requests list shows only requests still waiting ("pending"). Approved,
declined and withdrawn ones leave it on both phones as soon as the answer is there (before: kept for 7 days, up to 6).
Nothing is deleted from the data: the asker's "✅ Approved / Declined: …" message still fires when the answer arrives
(announceIncoming compares statuses), a reward's redemption stays in the points history, and Recent activity keeps
"X declined …" / "You asked for …". Old answered requests are still trimmed by LIMITS.requests as before.
**Verified:** emulators A + B (API 33, both lead, through the real relay's lines as they are set up): A asked
"May I have a test cookie?" → waiting on both; B tapped Decline → gone from B's list at once; on A within seconds:
"Declined: May I have a test cookie?" message, list empty, Recent activity has both lines. Node 98, JVM 119, lint 0.

## 54. v2.8.0 fresh session keys (Noise check) and the relay as secure web traffic (2026-12-09)
**Ask (owner, from a friend's advice):** check the communication protocol against a well-known design (Noise), fix
real gaps, and add WebSockets so connections get through more networks.

**Review against Noise (summary given to the owner):**
- Building blocks are standard (AES-256-GCM, P-256 ECDH, HMAC-SHA256, PBKDF2) with a distinct label for every use;
  random GCM IVs are fine at this volume. Nearby pairing (60-bit one-time code, PBKDF2 120k, host nonce) can't be
  brute-forced offline in practice. Remote pairing (commitment, ECDH, 6-digit number check) matches the well-known
  numeric-comparison designs (ZRTP/Bluetooth). Knocks have a replay cache; letters carry time, sender and recipient.
- **Gap fixed: no forward secrecy.** Every sync, session and relay meeting was encrypted directly with the long-term
  pairing key, and only the host added fresh randomness (an attacker on the path could replay an old host reply to a
  client, harmless with the merge but still a gap). **Fresh keys (SyncProtocol.TYPE_FRESH 'E')**, Noise NNpsk0-style:
  client sends an ephemeral P-256 key sealed with the pairing key; host answers with its own; session =
  HMAC(pairKey, "PUPFRESH1" | nonce | len|clientEph | len|hostEph | ECDH). The rest of the connection uses the session
  key (`serve` serves one more request with it; `RemoteLink.serveLoop` switches for the whole session; no second 'E').
- Not changed: mailbox letters are store-and-forward, so they can't have per-connection fresh keys (Signal would need a
  ratchet); they stay sealed with a key made from the pairing key and bound to inbox and slot.

**Compatibility (never break Wi-Fi sync):** every phone still answers the old requests. A phone opens fresh keys only
with a partner known to understand them (`LanSync.partnerFresh`): its address info says `fresh 1` (RemoteLink.Info,
older phones ignore the line), or it opened one with us (host `onFresh`). Over the local network an unknown partner is
tried once a day: a 2.7 phone just closes on 'E' (no penalty), the client notes `freshOldUntil` (+24 h), reconnects and
syncs the old way. Never a trial over internet/relay sessions. Per-partner prefs `fresh`, `freshOldUntil`.

**WebSockets (relay as secure web traffic):** `WsSocket` (TLS + RFC 6455 framing, a Socket subclass so all relay code
is unchanged; frames survive read timeouts; close frame = half-close). The relay sniffs the first bytes on its usual
port: 0x16 0x03 → TLS with its own certificate (EC P-256, self-signed, written by hand in DER; kept as `tls.p12` in
the data folder), then inside TLS only `GET`/`HEAD`: `/pup-ws` upgrades to a WebSocket and the connection is handled
like any other; other paths are the normal web page/updates. Phones accept any certificate (envelope, not lock: the
content is sealed end to end and a private relay still checks its key inside; lint warns about the custom
TrustManager, deliberately). `RelayTransport`: ways PLAIN → WEB (same port) → WEB_443; preferred way per relay; a
connection that can't be made goes to 443 at once; one made but unanswered moves the next try to the next way
(`worked`/`failed` from RelayLink.meet/check, RelayLine, RelayAdmin (never retried: restart must not be sent twice),
Updater.fetch (TLS only, HTTP inside)). Reset on network change. Relay status JSON has `web` (count since start); the
app's relay lock text mentions it. Relay VERSION 2.8.0; PupRelay.exe's runtime now includes jdk.crypto.ec (TLS needs
ECDHE). The real relay runs single-file, so WsSocket lives inside PupRelay.java too; WebRelayTest keeps both copies equal.

**Verified:** JVM 134 (new: 7 fresh-key tests in SyncProtocolTest; WebRelayTest 8: same class both sides, check over
web, plain phone + web phone meet and run a fresh-keyed 250 KB sync and 300 KB file through the relay, a letter from a
plain line to a web line, silent network → web on "443", blocked port → 443 at once, updates over TLS and the
certificate kept across restarts, TLS without WebSocket only serves web requests). Node 98, lint 0 errors.
Emulators A + B (API 33) on a test relay 2.8.0 at 10.0.2.2:48401 (private, with key): B forced to the web way
(debug file test-web-relay): relay log "secure web connection", both lines connected; B's connection test went as
letters B(web) → A(plain) → B through the relay; a note from A arrived on B over the direct route with fresh keys
(debug log "fresh session key with a partner" on both; both phones' prefs `fresh`=true from the info exchange).
PupRelay.exe 2.8.0: its bundled Java served a web connection on a test port and made tls.p12. Not verified on
emulators: a meeting (join) over the web way (JVM-tested), the 443 way through a real router, a 2.7 partner on LAN
(fallback JVM-tested only). Emulators set back to the real relay address; test relay stopped; C: cleaned.
**Owner must:** restart the real relay (stop-relay.ps1 from an admin window, start-relay.ps1) to get web
connections; optionally forward outside TCP 443 → PC 48400 on the router; replace PupRelay.exe users' copy with
dist/PupRelay-2.8.0-windows.zip.

## 55. v2.8.1 notifications say who and open where to read; Connected / Out of sync; clicks aren't notes (2026-12-09)
**Ask (owner, with screenshots from their Samsung):** phone notifications must say who clicked / checked in / sent a
kind note, and tapping one should open where it can be read; the Live notification should just say "Connected" or
"Out of sync" instead of listing partners; the Check-in page shouldn't list clicks ("a click is just a click").

**Notifications (LiveAlerts.post):** the private ("generic") wording now names the sender: "🔔 Name clicked you",
"💌 Kind note from Name" (alert ids `n:`), "Name checked in" (kind checkin), else "Something new from Name". Detailed
wording is unchanged (the alert titles already carried names). Each one's tap intent carries the partner (`openPeer`)
and alert id (`openAlert`), validated against the same patterns; request code = notification id so extras don't mix.
MainActivity keeps them (`openTarget`) and the page takes them with `takeOpenTarget()` on resume:
`openFromNotification` focuses that partner (with several) and opens the place by the alert id's prefix
(`ALERT_PLACES`: n → Check-in Notes, c → check-ins (details opened), lt/lo → letters, rq/ra/t/rt/pa → Tasks, pf → the
proof review, q/qa/ag → Agreements, x/d/rb/gs → Progress); a plain click only opens the app. Clicks now replace each
other per partner (id 7202+). Partner alerts get their own notification group (`partner-alerts`): on the emulator,
Android otherwise stacked them with the Live notification, and a tap on the collapsed stack used the Live
notification's plain "open app".

**Live notification (LiveService):** text is `Connected` / `Out of sync` (strings live_connected / live_out_of_sync;
live_on_text removed). `LanSync.reachableNow()` (lock-free, `lineList` snapshot): with relay lines, every partner in
`lineRelays` has at least one connected line (a stale relay some partner still lists doesn't count against it);
without lines, the phone has a network. SyncHub refreshes the service on `lineChanged` / `networkChanged`, and it
re-posts only when the text changes.

**Clicks (core.js):** `isPlainClick(n)` = clicks without text or points. Still sent as a note (that's what plays the
clicker and notifies the partner) but: not in `visibleNotes`, no activity entry (`recentActivity` also hides plain
"clicked" entries older phones still record), and `pruneNotes` drops them after `CLICK_KEEP_MS` (1 day) whatever
"Keep for" says, so a partner's sync can't bring one back as a new click (same reason as the 2.7.1 fix). Clicks with
words or points stay kind notes.

**Verified:** Node 99 (new: plain clicks test), JVM 134, lint 0 errors. Emulators A (Wren, Live on, closed) + B
(Pup), API 33: a click from B showed "🔔 Pup clicked you"; kind notes showed "💌 Kind note from Pup"; tapping a note
opened Check-in with the Notes heading at the top; both phones' note lists had no clicks (the old "Click!" entries
gone); Live said "Connected", "Out of sync" with Wi-Fi and data off, "Connected" ~5 s after they came back (that
emulator lists a stale test relay for an old test partner, which is why the rule is per partner). Not verified:
tapping request/task/proof notifications (same code path, by id prefix), Samsung's notification shade.

## 56. v2.9.0 kind notes became Messages: chats, reactions, replies, seen, unsend, group chats (2026-12-09)
**Ask (owner):** turn kind notes into a messenger (reactions and other messenger features), cleaner and obviously for
talking back and forth; keep clicks and points with a message and the "keep for" setting; group chats with chosen
partners. Owner's choices: group messages are passed on by the group maker's phone (no server), the chat stays on
Check-in, extras = reply, seen ticks, unsend, unread badges.

**Data (core.js, "messages (2.9)"):** a message is still a note (old phones keep showing them as kind notes). New
note fields `chat` (group id), `name` (writer's name in groups), `reply` {id, name, text ≤ 80}. New shared arrays
`reactions` (id `x-<hash(note|by)>`, emoji "" = taken back), `chatStates` (per chat and person: seenAt, joined /
declined / left; id `cs-<hash(chat|by)>`) and `chats` (group records: id, name, hub, members {id, name, status},
deleted). Everyone is the only authority over their own reactions and chat states (`mergeChatData` keeps local
copies of one's own); a group record is accepted only from the partner who is its hub. Chat keys `p:<partner>` /
`g:<group>`; `chatHome` finds which relationships a chat writes to; `chatItems` unions them (the hub takes only items
written by that relationship's partner or by itself, so a member can't forge someone else's words).
`chatMessages`/`chatList`/`unreadCount`/`seenBy` read; `sendChatMessage`/`reactTo`/`unsendMessage`/`markChatSeen`/
`createGroup`/`editGroup`/`endGroup`/`answerGroup` write and return the changed states; `relayGroups` (hub only)
copies to each joined member what others wrote since they joined, plus reactions and states. Group messages carry no
clicks or points. `pruneChats` drops an ended group's messages and reactions to missing messages.

**Alerts:** pair messages titled "💬 Name"; group invite `gi:`, join `gj:` (to the hub), group messages `n:` with
`name`, reactions `rx:`; a silent `rl:<group>:<latest>` (kind relay) from member to hub: LiveAlerts doesn't show it
but calls `WidgetRunner.wake`, which holds the relay lines and sends "inbox" to the open page or starts the headless
page (which takes the inbox, merges, runs relayGroups after every merge and syncs). Generic wording: "💬 Message from
Name" (the alert's `name` when a hub passes on someone else's), "Name reacted to your message".

**UI (app.js, index.html, styles.css):** the Kind notes card became 💬 Messages (chat rows, 👥 New group with 2+
partners, keep-for select). `#chat-dialog` full screen: header (avatar, role or group members), bubbles grouped by
writer within 5 minutes, reaction chips, quotes, "✓ Seen", composer with auto-growing box and ＋ (click / points, one-
to-one only, same rules as the old form via `canClick`, pup can't give points). `#msg-dialog` sheet: reactions, Reply,
Unsend (own), Remove from this phone (`hideNote`). `#group-dialog` create/change; ⋯ = change (hub) / leave (member);
invitations show Join / No thanks. Unread counts add to the Check-in tab badge; `pup_chat_since` (localStorage, set on
first run of 2.9) makes older notes count as read. Notification taps for n/rx/gi/gj open the chat. Incoming toasts
say "💬 Name: text" except for the chat open on screen.

**Verified:** Node 103 (4 new: pair messages, old-phone compatibility, group invite/join/relay/anti-forgery/hub-only,
leave/remove/end), JVM and lint (below). Emulators API 33, A (Pup) + B (Wren): old notes became bubbles with day
dividers; A → B message arrived in seconds with an unread badge; B's ❤️ reaction and quoted reply showed on A; "Seen"
showed only after the other phone opened the chat; with A's app in the background and Live on, B's message showed
"💬 Message from Wren" and tapping it opened that chat; ＋ click + 3 points arrived as 🔔 +3 pts; Unsend removed it on
B. Not verified on phones: group chats (need three phones; covered by the Node tests), the hub being woken with its
app closed, Samsung's shade.

## 57. v2.9.1 chat list and message sheet stay on screen (2026-12-09)
**Owner's report (Samsung screenshots):** a long last message pushed the chat row past the Messages card, and the
message options sheet sat off to the right. Cause: the row's one-line preview made the grid track (min-width auto)
as wide as the whole text, so the page became wider than the screen, and the modal sheet was centred in that wider
page. Fix (styles.css): `.chat-list` uses `minmax(0,1fr)` and its items `min-width:0`, names ellipsize too; the
reaction row is an 8-column grid that shrinks (font `clamp`), the sheet is `min(100% - 24px, 400px)`; `main` has
`overflow-x:clip` so nothing on a page can widen it again. **Verified:** emulator API 33 with font scale 1.3 and a
long message: preview ends in "…" inside the card, page width = screen width, the sheet is centred with all 8
reactions. Node 103, JVM 134, lint 0.

## 58. v2.10.0 pack leaderboard in group chats (2026-12-09)
**Ask (owner):** subs enjoy some competition: when a Dom sets up a group with subs they're paired with, the subs can
see each other's points and stats, like a leaderboard, if the subs and the Dom agree. Owner's choices: show points
this week, tasks done this week, routine/day streak and points balance; ranked with medals (nobody labelled last).

**Rules (core.js, "pack board"):** the group record (hub-authored, so 2.9.0 phones just drop the field) gets
`board: { on, since, rows }`. `setPackBoard` (hub only; on only when `roles(st)` is owner-pup with the hub as owner
in every live copy). Each member answers with `answerPackBoard` → their own chat state `board: "in" | "out"` (own
authority, like seen/joined). `relayGroups` computes rows on the hub (`hubBoardRows`: joined the group, "in", led by
the hub) from its own copy of each relationship (`packStats`: points this week = completed tasks + positive bonuses
since local Monday (`weekStart`), tasks = completions, streak = `streaks().current`, balance) and writes them only
into the copies of members who are "in"; others get `rows: []`. A member's copy comes only from the hub
(`mergeChatData`), so a sub can't fake numbers. Paused (red) members get `away` and are listed last without a place.
`rankBoard`: by week points, then tasks, then name; ties share a place. `packBoard` is the view model. Alert
`gb:<gid>:<since>` (kind note) asks members who haven't answered; LiveAlerts generic text "🏆 %s started a pack
leaderboard" (and group invites now say "💬 %s invited you to a group chat"). app.js `save()` runs `relayGroups` so
the hub's own changes (tasks approved, bonuses) refresh the board.

**UI:** 🏆 button in a group chat's header (hub always; members once it's on), a gold "started a leaderboard" bar for
members who haven't answered, `#board-dialog` (switch for the hub, explanation, ranked rows, "Not on it: …" for the
hub, Join / No thanks, Leave). Notification tap `gb` opens the chat and the board.

**Verified:** Node 105 (2 new: opt-in, privacy, anti-forgery, away, Monday reset, leave, off; leads-everyone rule),
JVM and lint (below). UI checked in the desktop preview (tools/ui-preview, 375 px) with a Dom + two subs built by
core.js: the Dom's board (switch, explanation, 🥇 Juniper 23 / 🥈 Rex 23 by tasks), Juniper's board (You first),
Leave → board hidden and Join offered again; saving on the hub refreshes the rows with no console errors. Not
verified on phones (needs three paired phones).

## 59. v2.10.1 a repeat's next copy waits for its day; proof photos from the camera only (2026-12-09)
**Owner's report (Samsung screenshot):** after a repeating task is completed, its next copy can be ticked straight
away (free points); and proof photos should only be live pictures, not uploads.

**Repeats (core.js `opensAt`):** for a task in a repeating series, find the previous copy (same `seriesId`, latest due
before this one); the next copy opens at the start of the day after the later of that copy's due time and its
completion, but never later than the start of its own due day (so a late finish doesn't lock today's copy). One-off
tasks, routine steps (repeat none) and a series' first copy are always open. `completeTask` refuses with reason
`not-yet` (+ `opensAt`), `submitProof` refuses too. UI: 🔒 instead of the checkbox and "Opens tomorrow / Sat / Dec 12";
toasts for list, widget and notification taps; the Up next widget skips copies whose `opens` is in the future (it
redraws every 30 min). A partner still on 2.10.0 could still tick early on their phone.

**Proof photos:** the hand-in has only 📷 Take a photo; `takeProofPhoto` refuses anything but "camera" (gallery code
removed), so a gallery pick can't be made even by an old page.

**Verified:** Node 106 (new: daily, weekly, late finish), JVM and lint (below). Desktop preview (375 px): ticking
"Morning stretch" (daily) showed tomorrow's copy with 🔒 "Opens tomorrow"; the hand-in shows only "📷 Take a photo".
Not verified on a phone: the camera path itself (unchanged), the widget after midnight.

Noticed, not changed: a weekly task can be saved with a due date on a day that isn't one of its chosen days (the
owner's "Walk outside of work" says Weekly · Fri but is due Sat, Dec 12); its first copy keeps that date, later ones
follow the chosen days.

## 60. v2.10.2 repeats start on a matching day; closing ways a sub could get free points (2026-12-09)
**Owner's ask:** move a weekly/monthly task's first date automatically, and look for other ways a sub could cheat out
points or subvert tasks and routines.

**First dates (core.js `alignToRepeat`):** when a task is added or edited (`validateTaskInput(…, {align: true})`, never
on load or sync), weekly-on-days moves the due date forward to the first chosen day, weekdays skips Sat/Sun, keeping the
time; `repeat.start` follows. Daily/monthly unchanged. The save toast says "starts <date>, the first day it repeats on".
Existing tasks move only when edited and saved.

**Audit, and what changed:**
- Routine steps for tomorrow are set out a day ahead and could be ticked early: `opensAt` now opens a routine step at
  the start of its own day.
- Clock set back: `completeTask` let a missed task be completed when `ctx.now` was before the miss (meant for
  notification taps). Now only a tap carries `ctx.tapped` (widget/notification actions with their tap time); in the app
  a missed task stays locked.
- Clock set by hand (forward or back unlocks "not yet", streaks, timings): Java `clockIsAutomatic()` (Settings.Global
  AUTO_TIME) → `settings.clockManual` → shared in the member record (`clockManual`) → a gold ⏰ banner on the phone and
  on every partner's phone. Checked at start and on resume. Warn only; nothing is blocked.
- Backup restore: a sub could export, edit (add adjust entries) and restore; it then synced to the Dom. `mayImportInto`
  refuses a single-relationship restore and skips such relationships in a book restore when this phone is the pup in
  owner-pup mode.
- Sync: `trustedFromPartner` (in `mergeShared`, only on the owner's phone in owner-pup mode) drops pup-authored
  `forgive` entries and positive `adjust` entries except routine streak bonuses (`l-rb-<routine>-<date>-<7|30|100>`, the
  routine must exist, points ≤ praiseMax × multiplier) and refunds (`l-qr-`/`l-rqr-` matching an existing charge of the
  same size). An honest app never makes anything else, so normal syncing is unchanged; the pup's own phone may still
  show forged points locally, but the Dom's numbers are the truth (deterministic on the Dom's side only by design).
- Tasks and completions from the pup (`trustedTasksFromPartner`, same owner-only rule): a pup's version of a task the
  owner's phone has is ignored (the pup can't edit tasks; routine upkeep runs on both phones anyway); a new task from
  the pup counts only as a routine step (points/proof from its step) or a repeat's next copy (points/proof/title from
  its series). A pup's completion counts only for a known task and is clamped to the task's points, even if dated
  before the pairing (a clock set back). Things the pup made before pairing (`partner.pairedAt`) are otherwise taken
  as they are, so a sub's solo history isn't lost. Still possible only with a modified app or rooted phone: forging
  an "excuse" entry, or backdating forged entries to before the pairing.
- Requests: an approved reward withdrawn on a phone that hadn't synced used to win by last-writer and refund the
  points. `mergeRequest`: an answer (approved/declined) beats a withdrawal. The old test was changed to match.
- Demo reset while paired made new starter tasks with points that synced to the partner: paired resets are empty now.
- Checked fine: sendNote (pup can't give points), proof approval, canManage on task edits, role lock, forgive and
  goal stages owner-only, redeem goes through requests, answerRequest only by the receiver.
- **Not changed, owner's call:** a yellow (or red) check-in within a day of a deadline excuses a miss, so a sub could
  check in yellow every day and never be charged. Options: limit excuses per week, or let the Dom see/undo excuses.

**Verified:** Node 112 (6 new: clock-back lock, routine steps, request merge, forged points + clock flag, forged
tasks/completions with honest copies still syncing; one old test updated), JVM 134, lint 0. Emulators (API 33): B's automatic time off → gold ⏰ banner on B and, after a sync, "Wren's
phone clock is set by hand…" on A; back on → gone on both. Not verified on phones: backup refusal UI, routine 🔒.

## 61. v2.10.3 after a yellow check-in, the owner decides what's still due (2026-12-09)
**Owner's decision** (from the 2.10.2 audit: a sub could check in yellow daily and never miss): yellow means "slow down
and talk", not pause. The Dom gets the yellow and decides per task, after talking, whether it still needs finishing.
Red is unchanged (pauses, excuses everything).

**Core:**
- Task fields `yellow` ("" | "due" | "wait") and `yellowAt` (validated, kept by `cleanTask`, dropped from a repeat's
  next copy). Set only by `decideYellow` (owner in owner-pup mode; as equals, the other partner; never yourself).
- `missExcused(state, who, missAt, now, task)`: paused → "paused"; red near → "called red"; a yellow near excuses
  unless `task.yellow === "due"` and every near yellow is at or before `yellowAt` (so a new yellow re-opens the
  question). Callers pass the task (processMissed, reminders' miss notice).
- `yellowBoard(state, me, now)` → { decide, review }: only with a missed-tasks agreement; decide = undecided tasks of
  the partner's due within a day of a yellow (deadline not passed); review = tasks a yellow excused (`l-exc-`, title
  says yellow) in the last week and not decided since. `attention` kind "yellow" (💛 n to decide).
- Counting an excused one: `decideYellow(…, true)` adds miss `l-mx-<task>` (agreed points, never below 0); `foldLedger`
  lets an `l-mx-` miss count even though the task was excused (so it locks). A 2.10.2 phone ignores it (excuse wins)
  until updated.
- `yellowStatus(state, t, now)` for tags; `alertsFor` sends "💛 <name>: still due / this can wait" (`yd:`).

**UI:** a 💛 panel above Requests in Tasks (Still due / Can wait; for excused ones Let it go / Count as missed with a
confirm); 💛 chips on task rows; the yellow banner says to talk, then decide. Missed-agreement hint and activity
verbs updated. Preview seed gives "Kai" a missed agreement.

**Verified:** Node 113 (new: decide / review / count / pup can't decide / red not decidable), JVM and lint below.
Desktop preview (375 px, real app.js/core.js): the panel with 4 cards for Kai; Still due → chip "💛 Still due";
Count as missed → confirm → "−5 pts", task moved to Missed, panel 4 → 2; no new console errors. Not verified on
phones (needs a missed-tasks agreement between two phones).

## 62. v2.11.0 Tracker: consensual location sharing (2026-12-09)
**Owner's ask:** ethical, fully consensual GPS tracking: an agreement all parties make and can leave any time, people
always know GPS is on ("GPS: Live" next to the partners pill and on the Live notification), opening the tracker pings
the other phone, subs can look too if the agreement allows, opens Google Maps (owner chose Maps; checked first that a
`geo:` intent needs no API key or account; Google's docs say so). Decisions: each person opts in to share their own
location; red/break keeps sharing; a notification every time someone starts looking. Tracker lives in More.

**Consent model (core.js):** agreement kind `location` (shared, both agree). `settings.shareLocation` per relationship,
switched only by the person (`setShareLocation`; on needs `locationAgreement`). `touchMember` turns it off whenever the
agreement isn't active (withdrawn, or wording changed), so re-agreeing never re-shares by itself. The member record
carries `locShare` so the partner knows. `sharesLocation(state, who, now)`.

**Older phones:** a 2.10 phone rejects a whole sync with an unknown agreement kind, so `NEWER_KINDS` agreements travel
in `data.agreementsMore` (ignored by old phones; new phones validate them with the rest, skipping kinds they don't know).

**Transport (no sync change):**
- Same Wi-Fi: new request type `'L'` in `SyncProtocol` (`location()` client, `Host.onLocation`, JSON ≤ 4 KB, opened
  with the pairing/session key like media; older phones close the connection, which reads as "away").
- Apart: relay letters of kind `Mailbox.LOCATION` in slot 0 (never kept, only delivered if the partner's line is up,
  sealed, freshness- and replay-checked by the existing letter code; old phones ignore the kind; the relay needs no
  change). A question letter is answered with a letter; newer fixes are pushed while someone looks.
- `LanSync.askLocation(peer, json)` (Wi-Fi first with 2.5 s timeouts, then relay; own executor `locIo` so syncs don't
  hold it up), `pushLocation`, `takeLocationLetter`; events `location {peer, json, via}`. Listener default
  `onLocationAsk` → `SyncHub` → `LocationShare.ask`.

**LocationShare (Java):** the page mirrors who this person shares with (`setLocationShares`); a question from anyone
else gets `{"off":1}`. On a question: remember the watcher (45 s), notify "📍 <name> is looking at your location"
(once per 5 min per partner; CH_PARTNER), tell the page/Live notification. Answers `noperm` (no permission, or only
"while using" with the app closed), `gpsoff`, or `{fix:{lat,lng,acc,age,gps}}` + `wait` while no fresh fix. GPS
(`GPS_PROVIDER`, 3 s) runs only while someone watches; until its first fix, Android's cached last-known fixes are used
(no new request to anyone). Fix kept in memory only, forgotten 3 min after the last question. Permissions:
FINE/COARSE/BACKGROUND in the manifest; `requestLocationPermission("while"|"always")`, `openAppSettings`.
`openMap(lat,lng,label)`: `geo:0,0?q=lat,lng(label)` to Google Maps, falling back to any maps app.

**UI:** More → 📍 Tracker: a card per partner (agreement state / Make one; own switch; "👀 looking now"; Find, spot
age and accuracy, Open in Google Maps, Stop looking; permission hints). Polling every 10 s while the tab is shown and
visible, looks end after 15 min; the first fix opens Maps. Header `#gps-pill` (GPS on / GPS: Live), Live notification
suffix. Agreement kind text, activity verbs.

**Verified:** Node 115 (2 new: consent rules, old-phone payload split), JVM 135 (new: location over Wi-Fi with the key
only; a non-answering phone closes), lint 0 errors. Emulators (API 33, through the real relay, fake GPS): A made the
agreement, B agreed and switched on; A → Find: B notified "📍 Pup is looking at your location", B's pill "GPS: Live",
Live notification "Connected · 📍 GPS: Live"; Google Maps opened on A with pin "Wren" at 48.8584, 2.2945 (Maps'
first-run sign-in skipped, nothing accepted). B's app closed + moved: A's newest spot 48.8606, 2.3376. Stop looking:
B back to "GPS on", GPS unregistered ~45 s after the last question. B switched off while A looked: A shows "isn't
sharing". Not verified: Samsung battery limits, real GPS indoors, the Wi-Fi path between real phones (emulators can't
reach each other directly), the permission dialogs (granted with adb here).

## 63. v2.12.0 Several relays: meeting relays and relay consent (2026-12-09)
**Owner's question:** does it break anything when partners each run their own relay, should relays network together,
and is it OK to use someone's relay automatically. Findings (reported before any change):
- Two people on two relays already worked: each phone uses its relays plus the partner's (`relaysFor`), so both
  connect to both. But `MAX_LINES = 3` was filled first come first served: with 4+ distinct relays among a person and
  their partners, two partners could have no line in common (only clock meetings every 2–6 min, no waiting letters,
  Tracker "away").
- Leak: a phone without a relay adopts its partner's (`adoptRelays`) and then told it (with its private key) to all
  its other partners, who used that computer without its owner agreeing.
- Relay-to-relay networking: rejected for now (home PCs often can't reach each other, relays would learn where
  inboxes live, a bad relay could drop or flood, much relay code). The owner agreed to the two fixes below.

**Fix 1, meeting relays (LanSync):** `meetingOrder(key, relays)` sorts a pair's relays by SHA-256(pairing key ‖ 0 ‖
address); both phones compute it over the same set (what each told the other), so they agree on the first, the
pair's meeting relay. `planLines(ranked, max)`: every partner's meeting relay (no limit; ≤ 8 partners), then second
choices, then the rest, while fewer than `MAX_LINES` (now 5). `updateLines` uses it; `lineRelays` lists the meeting
relay first. Self-healing: if the two phones briefly disagree (stale info), they fall back to clock meetings, which
exchange addresses.

**Fix 2, relay consent:**
- `relayFrom` (prefs, relay → partner id): relays taken from a partner. Typed ones have no entry. `adoptRelays` now
  records the partner; `setRelays` forgets entries of removed relays, and a relay typed *with its key* becomes the
  person's own; `unpair` removes that partner's relays (and keeps `relayShare` when the last partner goes).
- `myRelaysFor(peer)` / `tellable(...)`: what a partner (or, with null, someone being paired) may know: own relays, ones
  from that very partner, and ones from a partner who allows passing them on. `myInfoFor(peer)` replaces `myInfo()`
  everywhere (addresses exchange, letters, connection codes, invites, pairing info, `withRelays`); pairing and invites
  use `myRelaysFor(null)`. `relaysFor(id, info)` (lines, punch meetings) uses it too.
- `RemoteLink.Info.shareable` ("relayshare host:port", older phones ignore it): set only for the sender's own relays
  while its person allows (`relayShare`, Settings switch, `setRelaySharing` bridge, off by default). One step only: a
  relay passed on is never marked passable again. When a giver's mark changes, the phone resends its info.
- Migration (once, `relayFromSet`): a private relay whose key this phone didn't save (typed or from the relay) but a
  partner told it counts as that partner's; open relays can't be told apart and stay "own".
- New invite error when the only relay is someone else's and not shareable.

**Bug found while testing (old, made worse by 2.12):** `storePeerInfo` drops info equal to this phone's own places
("never take our own addresses"). Two phones without global addresses (emulators; mobile data without IPv6) on the
same relay send identical info, so each threw the other's updates away: relay keys and the new share mark never
arrived. `ownPlaces` now never matches info without any address or endpoint (nothing of ours to mistake then).

**UI:** relay card labels ("(Pup's relay)"), a line per borrowed relay, "Meeting relays: A → … · B → …" with several
partners and relays, the owner's switch (shown when the phone has a relay of its own). Partner status gets `via`.

**Verified:** JVM 141 (new `RelayChoiceTest`: same order on both phones; the old failure case; 200 random groups of
3–12 people with 0–2 relays each where every pair shares a planned line; extras capped, meeting relays not; the
consent rule; the `relayshare` line and its filtering), Node 115, lint 0. Emulators (API 33): A on the real relay, B
on its own private test relay (48401, `--key F:\Tools\tmp\key-test\relay-key.txt`): both connected to both, same
meeting relay, Tracker location arrived. B with no relay adopted A's ("relayFrom" = A); B's invite refused with "belongs
to Pup…" while A's sharing was off, worked once A switched it on, refused again after off (after the ownPlaces fix;
before it, A's update never landed). Settings screens checked. Not verified: unlinking removes the borrowed relay (code
only), 3+ phones on emulators (covered by the random-group test), real phones. Emulator relay lines get reset after a
few idle minutes (emulator NAT), so presence flaps there; not seen on real phones.


## 64. v2.13.0 GitHub releases: app updates and PupRelay updating itself (relay 2.9.0) (2026-12-09)
The owner wants others to run their own relays, so phones and relays must get updates without the owner's relay. The
owner made github.com/SynthNest/PupTracker public (history checked first: no home IPs, keys or secrets in any commit).

**Release layout.** `publish-update.ps1` now also makes a GitHub release `v<app version>` (draft first, files uploaded,
then published as latest): `PupTracker-<v>.apk`, `latest.json` (same as relay\updates), `PupRelay-<rv>.jar`,
`PupRelay-<rv>-windows.zip`, `relay-latest.txt` + `.sig`. Every release carries the relay files, so
`releases/latest/download/<name>` always works. `-GitHubOnly` publishes from what's already in relay\updates (after
committing and pushing, so the tag lands on the pushed main); `-NoGitHub` skips it. Token: `F:\PupTracker-keys\github-token.txt`,
`$env:GITHUB_TOKEN`, else git's own stored login for github.com (`git credential fill`, never printed or saved).

**App (Updater).** GitHub is a second source next to the relays (pref `github`, default on; Settings → App updates →
"Also look on GitHub"). `web()` uses HttpsURLConnection (https only; GitHub redirects to its download host, https
too), Content-Length/max checked like the relay path. The highest versionCode wins (relays win ties); download tries
where it was found first, then the others. All install checks unchanged (size, SHA-256, package, newer, signer,
USER_ACTION_REQUIRED). Requests to relays now carry `X-Pup-App: <versionCode>`. The page checks right after the app's
version changes (localStorage `pup_ran_version`) so relays hear about a new app quickly. Debug builds: pref
`testGithub` = `http://10.0.2.2:PORT/pup-update/` makes a test relay stand in for GitHub.

**Relay (PupRelay 2.9.0).** `relay-latest.txt` ("pup-relay-update 1", version, jar, size, sha256, zip, minLauncher, app,
notes) signed with Ed25519; public key `PupRelay.UPDATE_KEY`, private key `F:\PupTracker-keys\relay-update.key`
(made with `relay/setup/UpdateSigner.java keygen`; back it up). `Update.parse` refuses a bad signature, a URL that
isn't `https://github.com/SynthNest/PupTracker/releases/download/<tag>/<file>`, odd versions, size 0 or over 20 MB.
`-Dpuprelay.updateBase=http://127.0.0.1:PORT/` (localhost only) is for tests. The relay calls `onNewerApp` when a phone's
`X-Pup-App` on `/pup-update/latest.json` is the highest seen. Script mode (`java PupRelay.java`) only logs that a
newer relay is out (`--no-update-check`); the real relay isn't changed by any of this until the owner restarts it.

**PupRelay.exe.** Main class is now `setup.Launcher` (VERSION 1): picks the newest `data\app\PupRelay-<v>.jar` newer
than the built-in relay whose signed `.txt`/`.sig` check out again and whose SHA-256 matches, loads it in a
URLClassLoader (parent: platform loader) and runs its RelayApp. `ok-<v>` once its relay listens; `trying-<v>` counts
starts, 3 without ok → `bad-<v>` and the built-in runs. Older versions' files are deleted. RelayApp checks 3 min after
start, every 8 h (+ up to 20 min jitter), and on `onNewerApp` when the version is above the last known `app` (rate
limit 30 min); downloads, then (if setup is done) starts `PupRelay.exe --after <pid> [--background] [--data/--port/--bind]`
and exits; the new process waits for the old one to end. Window: "Keep the relay up to date by itself" (cfg
`autoUpdate`) and a status line. `build-exe.ps1` takes the version from PupRelay.VERSION and also writes
`dist\PupRelay-<v>.jar`.

**Verified.** JVM 147 pass (new `RelayUpdateTest`: real key parses, signed manifest accepted, other key / changed byte
/ bad sig refused, bad URLs refused, version compare, download kept only when it matches, relay hears `X-Pup-App`),
Node 115 pass, lint 0 errors. PupRelay.exe 2.9.0 on 48401 (loopback, local file server on 48402 standing in for
GitHub, manifest signed with the real key): a phone's hint → downloaded 2.9.1 → restarted into it within a second;
started again → straight into 2.9.1; jar tampered → skipped, built-in 2.9.0 ran; manifest changed after signing →
"isn't signed with the Pup Tracker update key", nothing downloaded. Emulator API 33 (A) with 2.13.0 debug: GitHub
stand-in offered 2.13.1-test (from: github), install downloaded from it and passed every check up to Android's
"Do you want to update this app?" (cancelled); the GitHub switch saves both ways. Not verified: install through the
real GitHub before the first release exists (checked after publishing, see below), a real relay restart on the
owner's PC (the real relay is the script, not the exe), real phones.

**Published and checked on the real GitHub (2026-12-09).** The owner made the release in the web page (tag `Tasks`,
"Pup Tracker 2.13.0"); its 6 files were then uploaded through the API with git's stored login (`relay-latest.txt`
signed for the `Tasks` tag, since it holds the download addresses). A leftover draft `v2.13.0` from an interrupted
script run may still be listed for the owner (harmless; delete it on the releases page). `publish-update.ps1` fix:
Windows PowerShell's pipe into `git credential fill` garbles the first line, so it now goes through a temp file.
- `releases/latest/download/*`: all files 200 via release-assets.githubusercontent.com; APK and jar byte-identical.
- PupRelay.exe built as 2.8.9 (test folder, 48401 loopback, no stand-in): a phone hint → downloaded 2.9.0 from GitHub,
  verified, restarted into it in ~1 s. Fresh data, no hint: the 3-minute check did the same. The updated 2.9.0's own
  check 3 minutes later changed nothing (no loop).
- Emulator B (API 33) with a 2.13 build labelled 54 and the relay blocked inside the emulator (iptables): found 2.13.0
  `from: github`, downloaded, Android asked, Update → real release 2.13.0 installed, app opened with its data intact.
  Restored afterwards (debug 2.13.0, blocks removed, unroot).

**Relay 2.9.1 and the owner's relay on PupRelay.exe (2026-12-09).** With the owner's go-ahead the script relay was
stopped and PupRelay.exe installed on F: with the old relay's `relay-key.txt`, `admin-code.txt`, `mailbox\` and
`updates\` copied into its `data` folder (same file names). Started with no options it died at once without a
message: `RelayApp.writable()` called `File.createTempFile("w", …)`, and Java needs a 3+ character prefix, so the
IllegalArgumentException escaped (only IOException was caught). This was older than 2.13 but every test passed
`--data`, which skips that check. Fixed in relay 2.9.1 (prefix "pup-write-test", RuntimeException caught, and
`Launcher` now wraps finding the data folder too). The GitHub release's 2.9.0 jar and zip were replaced by 2.9.1 and
`relay-latest.txt` re-signed; the zip downloaded from GitHub then started fine with no `--data`. The owner ran setup:
firewall rule added (their UAC yes), router UPnP not found (fine: the hand-made port forward exists), start with
Windows on, keep awake on, auto-update on, open relay (as before). 4 phones connected; port 48400 reachable on the
public IPv4; its first update check said up to date. `stop-relay.ps1` now says when PupRelay.exe holds the port.

## 65. v2.13.1 Relay setup guided from the phone; relays follow app updates at once (relay 2.9.2) (2026-12-09)
The owner asked for a Settings button that installs PupRelay on a PC from a phone plugged in by USB. Not possible:
over USB a phone is at most a storage drive and Windows runs nothing from devices by itself (AutoRun for devices was
removed long ago). The owner chose a guided setup instead. Settings → Stay in sync when apart → **Set up or test a
relay computer** now has six numbered steps: get PupRelay (**Send the link to my computer** = share sheet with
`https://github.com/SynthNest/PupTracker/releases/latest`, **Copy link** = clipboard with a selection fallback),
Extract All, the SmartScreen "Run anyway", Set it up for me (firewall prompt, router / Do it myself…), type the
address PupRelay shows + Save + Check relay, check off Wi-Fi; plus a line that it keeps itself up to date. The
remote-control hint now says PupRelay shows the code (Show). `Start here.txt` mentions updates and the phone guide.
A single-file installer instead of the zip needs a packaging tool (WiX for jpackage --type exe/msi), so it waits for
the owner's go-ahead to download one.

**Relays follow an app update at once.** Before: the phone told its relays its version only when the app was next
opened (2.13's check after a version change), and a relay ignored hints for 30 minutes after a check. Now
`BootReceiver` on `MY_PACKAGE_REPLACED` calls `Updater.tellRelays` (goAsync, a thread, ≤8 s: one latest.json
request with `X-Pup-App` per relay, answers ignored), and RelayApp's hint limit is 5 minutes (`UPDATE_SOONEST_MS`).
Hints still only count when the version is above the newest app the relay knows of (`app` in relay-latest.txt).

**Verified (2.13.1 / relay 2.9.2).** JVM 147, Node 115, lint 0 errors. Emulator A (API 33, relay = the owner's real
PupRelay): `adb install -r` of 2.13.1 → BootReceiver ran for MY_PACKAGE_REPLACED without the app opening, and within
a second the real relay logged "A phone has a newer app (56)". Guide: six steps render; Send the link opens the share
sheet with the text; Copy link said "Link copied." (WebView's own clipboard is refused there, hence the native
`copyText` bridge). Published 2.13.1 to `F:\PupRelay\data\updates` and GitHub release v2.13.1 (relay 2.9.2) in one run
of the fixed script. **The owner's own relay updated itself**: one `X-Pup-App: 57` ping from this PC at 18:40:22 →
downloaded 2.9.2 from GitHub → restarted as 2.9.2 at 18:40:24, still private, keep-awake on; 3 phone connections back
within 20 s.

**Gap found, fixed in relay 2.9.3 (not released yet; goes out with the next app release).** `appSeen` passed on a
version only when it was higher than any seen, so a phone that got an app before its GitHub release (e.g. from the
owner's relay between the two publish steps) pinged once, the relay found nothing new, and then ignored that version
until its 8-hour check. Now the newest version is passed on again each time; RelayApp still only checks when it's
above the newest release it knows of, at most every 5 minutes. RelayUpdateTest updated.

## 66. v2.13.2 Share the app with a link; relay 2.9.3 goes out (2026-12-09)
**Asked:** a share feature in Settings that makes a download link for the newest APK, which the receiver taps to
download it.
**Design.** Every GitHub release now also carries the APK as `PupTracker.apk` (publish-update.ps1 copies it into the
staged files), so `releases/latest/download/PupTracker.apk` is a permanent link to the newest app; no server of ours
and nothing new to host. Settings → **Share Pup Tracker** (`#share-app-panel`): "Share the download link" sends
`shareAppText()` (name + link + install hints, nothing about the sender) through the existing `shareText` bridge;
"Copy link" uses the `copyText` bridge from 2.13.1. Old releases (≤ 2.13.1) have no `PupTracker.apk`, but
`latest/download` only ever resolves against the newest release, which has it.
**Also released here:** relay 2.9.3 (§65 addendum: keeps checking while phones have an app newer than the newest
release it knows of).
**Verified.** JVM 147, Node 115, lint 0 errors. Emulator A (API 33): panel renders in the purple look; Copy link →
"Link copied."; Share opens the share sheet with the message. After publishing: the link (curl -L) downloads the same
bytes as latest.json's SHA-256.

## 67. v2.13.3 Nothing is late (or missed) before it could have been done (2026-12-09)
**Reported:** the owner made a morning routine (by 10:30 AM) at 9:50 PM; all of today's steps showed **Late** at once.
Worse, with a "Missed tasks" agreement they would have been missed a minute later and cost points. Asked to check tasks
for the same kind of thing.
**Cause.** `syncRoutineTasks` set out today's steps whatever the time; `processMissed` only checked that a deadline
was after the agreement, not after the task was set.
**Fix (core.js).**
- Routines: a day whose time was already over at the routine's `updatedAt` (made, changed, rested and resumed) gets no
  steps; unsettled steps an older version set out late for it (createdAt ≥ due) are taken away; on-time steps stay,
  and a time change never moves today's steps earlier than they were. `routineBoard` gives `startsOn`; the card and
  the save toast say "starts tomorrow". Steps set out late only because no phone was open stay missable (their
  routine wasn't changed after the deadline), so a closed app isn't a way out.
- Tasks: new field `dueSetAt` (addTask, a due change in updateTask, the next copy of a repeating task; kept by
  `cleanTask`; older phones drop it and fall back to `createdAt`). `setOutLate(state, t)`: never missed, no "late"
  attention, no missed notice. A repeating task whose first time is over starts at its next one (`firstDueFrom`), toast
  "first one …". A rename doesn't move `dueSetAt`, so editing an overdue task doesn't excuse it.
**Tests:** 3 new Node tests (routine made late; old late steps removed / on-time steps kept / time moved earlier;
tasks with past deadlines, moved deadlines, rename). One 2.10.2 test made its routine at 09:05 for 09:00; now 11:00.
**Verified.** Node 118, JVM 147 (RemotePairTest flaked once while the emulator booted, passed on rerun), lint 0.
Emulator A (API 33): routine by 21:09 added at 22:09 → "Today's 9:09 PM had already passed when this was set, so it
starts tomorrow", toast likewise, no steps; daily task at 21:09 → "first one Tomorrow 9:09 PM".
**For the owner's phones:** steps already marked missed by 2.13.2 stay missed; the owner can forgive them (points
come back). Unfinished late steps disappear once the update runs on either phone.

## 68. v2.13.4 Clicks with the app closed play the clicker again (2026-12-09)
**Reported:** the sound setting is the clicker, but a click from the owner (app closed) played the normal
notification sound.
**Cause.** `LiveAlerts.clickerUri` was `android.resource://pkg/<R.raw.clicker as a number>`, stored in the "clicks"
channel when it was first made. The number was 0x7f040000 until 2.5.11 and 0x7f060000 since (widgets added resources);
0x7f040000 is now `layout/widget_checkin`. A channel's sound can't be changed by the app, so every phone whose channel
was made before 2.5.11 got Android's fallback, the default sound. The emulator's old channel showed exactly
`android.resource://com.puptracker.app/2130968576`.
**Fix.** `clickerUri` is `android.resource://pkg/raw/clicker` (by name; stable); `res/raw/keep.xml` keeps it under
resource shrinking. New channel id `clicks-2`; `ensureChannels` deletes the old `clicks` channel. (The in-app sound and
widget sound use the asset / `R.raw.clicker` at run time and were never affected.)
**Verified.** Emulator A (API 33): after the update, `clicks` deleted=true and `clicks-2` sound=`.../raw/clicker`.
End to end through a private test relay on 48401 (both emulators, A in the background with Live on): B's click posted
on `clicks-2`, SystemUI played a USAGE_NOTIFICATION sound with no errors. Release APK still has `raw/clicker`. Emulators
restored afterwards (relay 73.35…, A paused, Live off). JVM 147, Node 118, lint 0.

## 69. v2.13.5 Private notifications say what happened (2026-12-10)
**Asked:** notifications only said "Something new from <name>"; they should say "Message from", "New task from",
"Task approved by" and so on.
**Cause.** With Notification text = Private (the default), `LiveAlerts.post` showed its own wording only for clicks,
messages, reactions, group invites, boards and check-ins; every other alert from `alertsFor` (tasks, routines,
requests and answers, consequences, missed, deductions, hand-ins and their answers, yellow decisions, streak bonuses,
goals, letters, agreements, group joins) fell back to `live_generic`.
**Fix.** `LiveAlerts.privateText(id, kind, title)` picks a fixed string per alert from its kind and id shape
(`ra:<id>:approved`, `pa:<id>:returned`, `qa:<id>:done`, prefixes `t: rt: gs: lt: lo: yd: rb: gj:`...). The receiver
chooses the words, never the sender's text (the sender's title only picks between two fixed wordings: red/yellow,
whose missed task, goal reached/stage), so the lock screen shows no more than "what happened and who". Unknown kinds
from a newer app keep "Something new from". Red and yellow check-ins now say which. 27 new strings.
**Tests:** `PrivateTextTest` (every alert kind alertsFor makes has its own wording; a sample of exact choices).
JVM 149, Node 118, lint 0. Not run end to end on emulators this time (the delivery path is the one verified in §68;
only the chosen string changed).

## 70. v2.13.6 More notifications (2026-12-10)
**Asked:** add the notification variations that help people see at a glance what happened (after §69 offered "pup
finished a task").
**New alerts** (`core.js moreAlertsFor`, called from `alertsFor`; ids end in the wording the receiver should pick):
`dn:<ledger>:mine` finished a task (owner of a pup, or a partner as equals) / `:yours` ticked off for them (skipped when
the completion came from an approved hand-in: `pa:` covers it); `rf:<routine>:<yyyymmdd>` a routine's day fully done
(steps themselves aren't announced); `fg:` forgiven miss; `ru:` reward used (not request-approved ones, `l-rq-`);
`sc:` paid self-click (to the owner); from activity: `te:<task>:<at>` changed (text "title · due Mar 1, 21:00"; not
for a task removed since), `tx:` removed, `rn:` new reward, `gn:` new goal, `aa:<agreement>:<at>:yes|no` agreed /
withdrew, `pz:<at>:on|off` break / back (not the pause a red check-in makes: that's "called red"). A message with
points is kind `gift` ("🦴 Rex gave you 3 pts"; older apps still say "Message from"). Java `privateText` has a wording
for each; `ALERT_PLACES` opens the right screen when tapped.
**Tests:** a Node test covering each new alert and its exclusions; the old live-alert test now expects `gift`;
`PrivateTextTest` extended. Node 119, JVM 149, lint 0.
**Emulators (API 33, both on 2.13.6, through a private test relay on 48401):** A in the background with Live on and
Private wording; B added and finished a task and added a reward → A showed "✅ Wren finished a task" and "🎁 New
reward from Wren"; tapping the reward one opened Rewards. Emulators restored (relay 73.35…, A paused, Live off).

## 71. v2.13.7 Locked when checked off, check-ins "Keep for", one-line colours (2026-12-10)
**Asked (owner, 3 things):** Recent check-ins need a "how long it's kept" setting like messages and activity; the
quick Green/Yellow/Red buttons must stay on one line; a task (or routine step) completed by the owner, or reviewed and
approved by its maker, must be locked: no undoing it, by them or by the sub tapping it by accident. Repeating tasks
still open their next copy.
**Locking** (`core.js`): `lockedDone(c)` = a completion whose `by` isn't the person it's `for` (owner ticked it, or the
partner approved the proof), dated from `LOCK_SINCE` (2026-12-10 UTC, so past history is untouched). `reopenTask`
refuses (`reason: "locked"`), and `foldLedger` ignores a reopen of a locked completion, so a reopen from an older app
or a tampered phone changes nothing (points and done stay). `doneLocked(state, id)`, `tickLocks(state, task, by)`
exported. UI: locked box disabled + "🔒 Locked" chip; the owner is asked before ticking someone else's task (the
proof "Mark done without proof?" dialog gains the same sentence instead of a second dialog). The pup's own tick can
still be undone. In equal mode tasks have no assignee, so only a proof approval locks.
**Check-ins keep:** `settings.checkinsKeep` (same values as notesKeep; per phone, set for every relationship),
`recentCheckins` filters the list, `pruneCheckins` (run in `persist`) forgets older ones but keeps the last 15 days
(colour strip, yellow/red-excuses-a-miss) and older yellow/red ones (streak days off). Partners keep their own copies.
**Colours:** `.light-row` no longer wraps; buttons share the width; under 430px "· stop" is hidden (aria-label keeps
"Red: stop").
**Tests:** Node 121 (2 new: locking incl. an old-app reopen and pre-2.13.7 completions; check-in keep + save), JVM 149,
lint 0.
**Emulator (API 33, PupTest33b alone):** a partner-ticked task showed disabled with "🔒 Locked"; the colours stayed
on one line at 360 dp, also with "Yellow ✓"; the keep select saved `1d`. Test task and check-in removed, density
reset. Not tested on two phones in owner/pup mode (the emulators are paired as equals): item 4zf.

## 72. v2.13.8 No edits once done, Completed "Keep for", scrolling lists (2026-12-10)
**Asked:** after the owner confirmed 2.13.7's locking works on two phones in owner/pup mode: a completed or approved
task must not be editable; a repeating one can only be revised once its next copy unlocks. Completed needs a "Keep
for" like messages and a scroll bar; Recent check-ins a scroll bar; look for other places that need one (Everyone
view with ~6 partners).
**Edit lock** (`core.js editLock(state, task, now)`): "done" while a completion is in effect (the pup's own tick can be
undone first, a locked one never), "not-yet" while `opensAt` is in the future (a repeating task's next copy).
`updateTask` refuses with `reason`; the Edit button isn't drawn for done / not-yet rows, and the click handler checks
again. Routines were already safe: `syncRoutineTasks` never rewrites a settled step. An older app can still edit a
done task's record through sync (last writer wins); points aren't affected (they're in the ledger).
**Completed keep:** `settings.doneKeep` (notesKeep values, per phone for every relationship). `visibleTasks(state,
now)` filters done by completion time only when `now` is given (the rule code calls it without). Display only:
nothing is deleted. The done list is now sorted by completion time and shows up to 300.
**Scrolling:** `.scroll-box` (max-height min(68vh, 620px), thin bar) on done, missed, check-ins, check-in people,
chats, letters, requests, proof, yellow, consequences, goals, redeem history and each agreement group. Open tasks,
routines and rewards stay page-scrolled (they're the main content). Lists that were cut short now show more:
check-ins 300 (was 20), missed 200 (30), redeem history 200 (20).
**Tests:** Node 123 (2 new), JVM 149, lint 0.
**Emulator (API 33, PupTest33b):** 14 check-ins → the list stopped at 529 of 988 px and scrolled with a visible bar; a
ticked task in Completed had no Edit; the keep select is there. Test data removed (waited 15 s before stopping, so
localStorage was written: in §71 a removal was lost by stopping the emulator 2 s after it).

## 73. v2.14.0 Saved rewards (tickets), gifts, use-by (2026-12-10)
**Asked:** a reward approved now but used later ("pick the next concert, when I choose"), sitting where the holder
sees it until they redeem it. Owner approved the proposal and the extras (use-by date with a reminder, "Gift a reward").
**Model:** a new synced list `tickets` (limit 300). Record: `id, kind (saved|gift), rewardId, title, emoji, note, cost,
holder, giver, requestId, at, expiresAt, status (saved|used|returned|expired), usedAt, updatedAt, updatedBy, deleted`.
- Paying: the charge is ledger `l-tk-<ticketId>` (type redeem, for the holder) when the ticket is made: on the owner's
  approval of a `later` request (ticket id `tk-<requestId>`, no `l-rq-` charge) or on an equal-mode "Save for later".
  Gifts cost 0. Refunds (hand back, expiry, withdrawn request) are `l-tkr-<ticketId>` by the holder; the owner's phone
  accepts a pup's positive entry only if it's a `tkr` refund matching an `l-tk-` charge of the same points
  (`trustedFromPartner`), so a pup can't invent refunds.
- Authority (`mergeTicket`): only the holder's changes count (`updatedBy === holder`); the facts (cost, holder, giver,
  title, expiry) come from the earliest record, so a partner can't edit or take back a ticket. `settleTickets` (on
  persist and on merge) expires tickets past `expiresAt` and refunds paid ones once; it also returns tickets whose
  request was withdrawn.
- Use-by: `useByFrom("YYYY-MM-DD")` = end of that day, not past, within 400 days. Reminder `tk-…` at 10:00 the day
  before, only on the holder's phone.
- Alerts: `tks:` saved (equal mode, not from a request), `tku:` used, `tkr:` handed back, `tkg:` gift (with note);
  Java kinds ticket-saved/-used/-returned/-gift with private wording; taps open Rewards → #ticket-panel. The old
  "reward used" alert skips `l-tk-` charges. Used/expired tickets show in Treats enjoyed.
- Old apps: they ignore `tickets` and keep sending none; `applyMerge` keeps local tickets then. An old owner app
  approving a `later` request charges it as use-now (the request's `later` flag is simply ignored), so both phones
  should be on 2.14.
**UI:** request form "🎟️ Save it for later"; approve asks for an optional use-by (`ask()` gained `useBy` and an extra
button); equal-mode Redeem asks Use now / Save for later; 🎟️ Saved rewards panel above the reward list with
"🎁 Gift one" (shortened from "Gift a reward", which wrapped to two lines on a 1080 px screen) and dashed ticket cards.
**Tests:** Node 126 (3 new: request→ticket→use with forgery checks; hand back / fake refund / expiry; gifts, equal
mode, old-partner merge, backup), JVM 149 (PrivateTextTest covers the 4 kinds), lint 0.
**Emulator (API 33, A = owner side "Pup", B = "Wren", equal mode, test relay 48401):** B Redeem showed the three
buttons; Save for later put the ticket in Saved rewards (15 pts, Hand back / Use it now); A (in the background, Live
on) got "🎟️ … saved a reward for later"; B gifted "Extra cuddles" with a note → A got "🎁 … gave you a reward" and the
card showed "Gift from …" with the note; B used its ticket → A got "🎟️ … is using a saved reward", B's Treats enjoyed
showed it. Tapping the gift notification opened A's Rewards at Saved rewards.
Note: early in the run A rejected all of B's syncs ("data this version can't read") because B's own device id had
changed: an earlier test today injected a task without `seriesId`, so B's saved data failed to load and the app made a
fresh start (old data kept aside, as designed). Restored B's id and name; not a 2.14 problem.

## 74. v2.14.1 Folding routines, scrolling open tasks (2026-12-10)
**Asked:** a scroll bar for tasks someone has to do, and for routines; routines collapsible so a long one (the owner's
5-step Morning Routine) takes less space. (Also asked: does a click make the clicker sound with the app open? Yes:
`announceIncoming` plays one click per click (max 10), buzzes and toasts; not if Sound is off or the click is over 2
minutes old; no system notification while open.)
**Done:** `.scroll-box` on `#task-list`, `#routine-list` and each overseen person's list (`renderOversee`); this
reverses 2.13.8's choice to leave open tasks and routines page-scrolled. Routines fold: tapping the head (not Edit or
the streak chip) or the ▾ button (`.routine-fold`, aria-expanded) toggles; stored per phone in localStorage
`pup_routine_folds` as `<rel>:<routineId>` → "c" (folded until opened) or "o:<YYYY-MM-DD>" (opened that day; max 200
keys). A routine all done today folds by itself unless opened today. Folded shows the head only; its meta gets
"✨ n/n today". The head now wraps: streak, Edit and ▾ sit in `.routine-tools` and move to a second line when the name
needs the room (on a large-font emulator the name had broken as "Mornin g").
**Tests:** Node 126, JVM 149, lint 0 (UI only, no rule changes).
**Emulator (API 33, PupTest33):** folded and unfolded by tap; folding survived an app restart; ticking both steps
folded it with "✨ 2/2 today"; test ticks undone, fold setting cleared.

## 75. v2.14.2 Clock-proof changes (2026-12-10)
**Background:** someone forked the app at 2.5.11 into a Kotlin/Compose rewrite (made in Google AI Studio,
not Flutter). Reviewed read-only, not built (it needs JDK 21, Gradle 9.3.1, SDK 36 and Maven libraries). Its "no relay
needed" falls back to four public Nostr relays (third parties; the owner rejected that), and its "relay nodes as a
mesh" idea was declined as too much effort for the gain (strangers' PCs, discovery needs a directory, most home PCs
unreachable). No language switch either. The one idea taken: its event log orders changes with a hybrid logical
clock, so a wrong phone clock can't make an older change win.
**Done:** `nextStamp(prev, now) = max(now, prev + 1)` in core.js (exported). Most records already did this
(routines, goals, letters, requests, consequences, tickets, chats, agreements and consents, review plan). Now also:
`updateTask`, `deleteTask`, `saveReward` (edit), `deleteReward`; `touchMember` (my own name/role/pause/location
switch: before, after a phone's clock went back, the partner ignored pause changes until the clock passed the old
stamp, because members merge only takes a strictly newer record); a reopen is stamped `c.at + 1` (was `max(now,
c.at)`, so an equal stamp left the order to the ids); a tick after an undo goes after that undo in the ledger.
Wire format unchanged, so older partners merge as before.
**Tests:** Node 129 (3 new; each fails on the old stamping), JVM 149, lint 0. No emulator run: rules only, fully
covered by the Node tests (PHONE_TESTING 4zj describes an optional hand check).

## 76. v2.15.0 Less battery for staying in sync, connection diary; relay 2.9.4 (2026-12-10)
**Background:** the owner's ideas list (STUN on the relay, UDP relay, per-network discovery, health profiles, delta
sync, metadata privacy, relay-assisted direct connections) was checked against the code. Verdicts and reasons are in
`CONNECTIVITY_PLAN.md` (pushed first, commit 9e4080e). Built: P1-P6. Not built (owner's call later): own-relay address
answer (STUN-like; CLAUDE.md names STUN), IPv6 inbound check, throwaway keys for direct sessions, padding, delta sync.
Rejected: UDP relay (quiet UDP mappings die in 30 s-2 min, so more keepalives = more battery), Wi-Fi + mobile at once
(keeps the mobile radio up), a transport rewrite (risk to Wi-Fi sync).
**P1 per-network memory:** `sync/NetMemory` (plain Java): per network (hash of `LanSync.networkKey()`: "mobile|MCC+MNC",
or wifi/eth/vpn + DNS servers + IPv4 subnet + gateway; no SSID, which needs location) and per relay (hash of the line
name / `host:port`): ping interval, ceiling + when it was set (believed 2 days, then the longer step is tried again),
transport way. 12 networks, 8 relays each, forgotten after 90 days unused; saved in prefs `pup_netmem` (`v1`).
`RelayLine.setMemory` → `useLearned()` (also in `resetPing`), `remember()` after a climb or `diedInSilence`.
`RelayTransport.memory`: `preferred()` falls back to the memory after `reset()`; `worked`/`failed` note the way
(not with the debug `test-web-relay` file). `networkChanged` calls `netMemory.useNetwork(networkKey())` before
`moveLines`; new lines get `setMemory` (network looked up first if unknown).
**P2:** `kickLines(true)` (new addresses, same network) no longer resets the pings.
**P3:** `RelayLine.refusal(why)` (private relay / wrong relay key / relay is full) jumps to the last backoff step (5
min); every wait gets ±20% (`jittered`). Punch windows still kick down lines as before (foreground every 30 s).
**P4:** `sync/SlotPlan`: background slots 2 min (used in the last 30 min, or a change waiting less than an hour), else
6 min, 30 min when the partners letters don't reach weren't synced for 6 h (`lastSync`/`pairedAt`), 60 min after 2
days. Slots stay on epoch multiples, and each interval divides the longer ones, so a slow phone's slots are always a
fast (or old) phone's slots too. `nextSlot` keeps its watchdog / 15-min line-check branch unchanged (also in front).
**P5 relay 2.9.4:** `Line.writeLoop` sets `lastPing` after every frame it sends, so the pinger skips a ping after
traffic. Phones unaffected (their watchdog uses `lastHeard`, which is never older than the relay's `lastPing`).
**P6 diary:** `sync/LineDiary` (plain Java): counts per local day, 7 days, prefs `pup_diary`. Hooks in LanSync:
`onPing` PINGS, `onState(true)` CONNECTS (incl. reconnects to climb), `RelayLine.Handler.onDiedInSilence` SILENT,
`wakeHoldFor` WAKES, `runWindowOnce` past the covered check SLOTS, `checkMail` CHECKS, `postLetter` OUT + bytes per
line posted, `takeLetter` IN + bytes. Bridge `connectionDiary()` (JSON: days, today, lines' ping/ceiling/ok, no relay
names since an address may carry its key), `clearConnectionDiary()`. UI: Settings → Stay in sync when apart →
📊 Connection diary (`renderDiary`, table `.diary`).
**Bug found on the emulators and fixed before release:** a relay whose way was known but no pings yet was saved with
ping 0, and loading clamped that to 2 minutes, so after a restart the line asked for pings every 2 min (more battery).
Loading now keeps 0 as "nothing learned" (`aRelayWithOnlyItsWayKnownHasNoPingsAfterARestart`); after reinstalling,
both emulators started at 8 again.
**Tests:** JVM 162 (new: NetMemoryTest 9, SlotPlanTest 2, LineDiaryTest 1, RelayLineTest.lettersOnTheLineStandInForPings,
which fails with the old relay), Node 129, lint 0 errors.
**Emulators (API 33, debug build, test relay 2.9.4 on 48401 with the test key):** lines connected, SYNC/REPLY letters
both ways; Pup's unpause and pause reached Wren in seconds; the diary counted connections, letters and bytes (the
two phones' byte counts mirror each other); `pup_netmem` holds hashes only; switching one emulator mobile → Wi-Fi →
mobile reconnected at once each time (relay log: old line dropped, new one opened within a second), a second network
was recorded, and sync still worked after the move. Not seen on emulators: the pings climbing and a restart starting
at the learned step (takes 24+ min of pings; JVM tests cover it), background wake counts, P4 (needs 6 h apart).
Note: in this run emulator-5554 was Wren and 5556 Pup (start order decides); tell them apart by `deviceId`.

## 77. v2.15.1 / relay 2.9.5: the setup window sees a hand-made port forward (2026-12-10)
**Why:** the owner's PupRelay window said "Couldn't find automatic setup on your router (it may be switched off)" in
orange although the hand-made port forward works (2 phones were connected from internet IPv4 addresses, and the
public address answered). Router UPnP is off, so the automatic step can't succeed; the message only meant that.
**Done:** `PupRelay.lastLineFromInternetV4` (memory only) is set in `handleLine` when a phone's line comes from an
internet IPv4 address (`isInternetV4`: not private, loopback, link-local, 100.64/10, 0/8, multicast or 240+). Such a
line came through the router's forward. `RelayApp.reachedFromOutside()` keeps it in the settings (`outsideAt`, written
at most hourly) and believes it for 7 days; the router row then shows "✓ Phones reach the relay from the internet (port
48400 is forwarded on the router)" in green. `updateStatus` (every 3 s) re-renders when that changes. The app itself
didn't change; 2.15.1 only carries the relay update out (relays update from GitHub releases).
Also told the owner: use the public IPv4 (not the PC's 10.0.0.x) in "Your home's public IPv4 address", and only the
IPv4 address in the app (both would mean two lines to one relay: double pings).
**Tests:** JVM 163 (new `RouterSetupTest.onlyInternetIpv4AddressesCountAsComingFromOutside`), Node 129, lint 0. The
relay and setup sources compile with javac 17. The window itself wasn't opened here (the real relay owns 48400); the
owner sees it once PupRelay.exe updates itself to 2.9.5.

## 78. v2.15.2 A seen yellow/red no longer keeps the Check-in tab's count (2026-12-10)
**Bug (owner's report):** after a partner called red, the Check-in tab kept a "1" for a day although nothing was
left to do there. `renderNavBadges` counted every `C.attention` item, and `attention` lists the partner's latest
non-green check-in for 24 h (`partnerAlert`) whether or not it was marked seen; the banner's Seen only hid the banner.
**Fix (app.js only):** `renderNavBadges` skips `alert` items whose id is in `seenAlerts()` (`pup_alert_seen`), and the
Seen button re-renders the badges. The person's dot, their check-in card and the people overview still show the
alert (they show status, not a to-do).
**Verified on emulators (API 33, test relay 48401):** Wren checked in yellow → Pup's banner showed and the tab said
2 (the alert + an old unread test message); Seen → 1, still 1 after a reload (the unread message). The test check-in
was removed afterwards (both phones), the relay setting put back, Pup paused, Live off.
**Tests:** JVM 163, Node 129, lint 0 (no rule changed in core.js).

## 79. v2.16.0 Routine start day; tasks that can't be done before a set time (2026-12-10)
**Asked:** a routine made today (today's already done as a task) should start tomorrow; one-time tasks the owner set
for tomorrow could be ticked today.
**Routines:** they always had `start` (YYYY-MM-DD, set to the creation day; `routineScheduled` needs `key >= start`),
so nothing new syncs and older apps honour it. `validateRoutineInput` accepts an optional `start` (error field
`start`); `saveRoutine` applies `routineStartFrom(asked, current, now)`: "" keeps it (same, or the routine has started
and a day up to today is asked: an edit from the form, which shows today, must not reset the streak's start); a past
day for one not started yet → today; at most a year ahead. `syncRoutineTasks` then drops today's/tomorrow's unsettled
steps that no longer belong. `routineBoard` adds `later` (start after today) and finds `startsOn` up to 380 days out.
UI: "Starts" date next to "Everything done by" (min today; an already-started routine shows today), card
"🗓️ Starts tomorrow.", toast "· starts tomorrow"; `startsLabel` shows a date beyond 6 days.
**Tasks:** new optional field `notBefore` (local datetime, stored only when set; `validateTaskInput` checks it's valid
and, not in strict mode, not after `due`). `opensAt` = max(`seriesOpensAt` (the old 2.10.1 rule), notBefore), so the
existing paths follow: row 🔒 + "Opens …", `completeTask` "not-yet", hand-in, widgets (`opens`). `editLock` uses
`seriesOpensAt` only, and the row's Edit button now uses `editLock` (it hid Edit for any not-yet task; found on the
emulator). `addNextOccurrence` strips `notBefore` (only the first copy waits). `updateTask` deletes it when cleared.
`trustedFromPartner`: a pup's `complete` dated before the task's `notBefore` isn't taken. `opensLabel` adds a time
unless midnight ("at 6:00 PM", "tomorrow at 9:00 AM"). An older app drops the unknown field when it re-cleans the task
and doesn't enforce it, so both phones should update (the owner's phone still ignores early ticks).
**Tests:** Node 132 (3 new: the task lock on both phones incl. a forged early tick, the edit lock and clearing it; a
repeating task's first copy only and a backup round trip; routine start incl. the "made today, start tomorrow" case,
an edited started routine keeping its start, past and too-far dates). JVM 163, lint 0.
**Emulator (API 33, Pup):** task form: ticking the lock filled tomorrow 12:00 AM; row 🔒 "Opens tomorrow", no tick box;
after the fix Edit shows and opens with the lock filled in; changed to 11:30 PM today → "Opens at 11:30 PM" and the
toast "Task updated · 🔒 opens at 11:30 PM". Routine with Starts tomorrow: only tomorrow's step made, card "🗓️ Starts
tomorrow.", toast "Routine added 🌅 · starts tomorrow". Test task and routine removed afterwards. Not run: two-phone
sync of the lock (covered by Node), the widget's "Not yet" toast (existing path).

## 80. v2.16.1 Updates: relay first, GitHub as fallback; spacing (2026-12-10)
**Asked:** no need for an "Also look on GitHub" box: ask the relay, and GitHub only if no relay is available. Some
cards/buttons touched.
**Done:** `Updater.check` asks every relay, then GitHub only when `best == null` (no relay reached, none set up, or
relays that hand out no app updates). The `github` pref, `useGithub`/`setGithub`, the bridge `updateSetGithub`, the
`#update-github` box and the state's `github` field were removed; `download` still tries where it was found first,
then the relays, then GitHub. CSS: `#ticket-panel{margin-bottom:14px}` (Saved rewards touched the first reward card),
`#diary-toggle{margin-top:10px}` (touched "Set up or test a relay computer").
**Emulator (API 33, Pup):** no box; Check with the real relay set → manifest `from` = the relay; relay set to an unused
port → `from` = "github", "That's the newest one". Relay setting put back. Screenshots: both gaps there.
**Tests:** JVM 163, Node 132, lint 0.

## 81. v2.17.0 Look and motion (2026-12-10)
**Asked:** "make it really shine": smoother transitions, button animations, more customisation (colours) in Profile.
**Colours:** every surface/status colour in styles.css became a variable (`--bg --glow --panel --panel2 --card1 --card2
--sunk --raise --raise2 --soft --soft2 --soft-hi --btn --active --active-line --active-ink --dialog --chat-bg --line
--field-line --ink --ink-soft --muted --nav-bg --shadow`, tints `--gold-bg --red-bg --blue-bg --blue-ink --yellow-bg
--green-bg --gold-line --red-line --green-line`, accent `--accent --accent2 --accent-ink --accent-text --accent-wash`,
`--round`). Six backgrounds as `body[data-bg]` blocks (midnight = the old look, light sets darker gold/mint/danger).
Text in the accent colour uses `--accent-text`, which look.js darkens/lightens until it reads 4.5:1 on the background.
Card styles `body[data-cards]`; corners multiply radii by `--round`.
**look.js** (loaded before core.js): load/save `localStorage.pup_look` (phone-only, validated; the old `profile.theme`
seeds the accent), apply (body data/vars, theme-color, `setLook` to Android), and the effects: `burst` (emoji bits in
`#fx-layer`), `ripple`, `roll` (numbers by element id; ignores its own frames; starts from the number on screen),
`unwrap` overlay, `enterView` (tab slide direction from tab order). `motionOn()` = setting on and no
prefers-reduced-motion. app.js: Look panel (`renderLook`, handlers), tick → burst + `.fx-leave` + 360 ms wait before
redraw, clicker ripple, reward used → unwrap / saved → burst, goal reached → unwrap, flame span in streak chips,
`roll` on `#done-count #balance-chip #reward-balance` after each `renderAll`, partner colour override in `personColor`.
**Android:** `MainActivity` renamed `AppActivity` (no LAUNCHER filter); launcher = activity-aliases (`.MainActivity`
enabled by default so existing home-screen icons survive the update; others disabled). `Look.java`: prefs `pup_look`
(bg colour, light, text zoom 90/100/115/130), applied in onCreate (root/WebView background, status/nav bar colours,
light bar icons, `setTextZoom`) and on `setLook`; `setIcon` enables the chosen alias, then disables the rest
(DONT_KILL_APP). Bridge: `setLook`, `appIcon`, `setAppIcon`. Icons: vector adaptive icons heart/bone/collar/discreet
(+ monochrome, + pre-26 mipmap vectors); discreet label `@string/app_name_discreet` = "Checklist".
**Verified on emulator (API 33, Pup):** Look panel; Soft light on Tasks/Check-in (dark status icons); Deep ocean + Glass
+ Sky on Rewards and the Add task dialog; Pure black + Larger text; tick → 9 bits, `.fx-leave`, balance rolled 5→15 and
back (found and fixed: a roll that jumped backwards for one frame, rAF time before t0; and redraws mid-roll);
unwrap screenshot; icon → Heart (only `.IconHeart` launchable, app kept running, opened from the heart), → Discreet
("Checklist" in the app list), → Paw (`am start .MainActivity` works again). Look reset afterwards. Not checked: a real
Samsung launcher's handling of the icon switch, the glass blur's speed on older phones.
**Tests (2.17.0):** Node 134 (new tests/look.test.js: accent text ≥ 4.5:1 on every background for every preset and 7 own hues,
text on accent buttons ≥ 4.5:1; a bad saved look falls back), JVM 163, lint 0.

## 82. v2.17.1 Welcome tour; celebration preview in the middle (2026-12-10)
**Asked:** the celebration preview played in the top-left corner; drop "Try it"; a tutorial for new people.
**Preview:** the Look panel is redrawn on every change, so the label the burst was aimed at was gone (rect 0,0). It now
bursts in the middle of the screen; "Try it" removed.
**Tour (app.js `TOUR`, `startTour`/`showTourStep`/`placeTour`/`endTour`, CSS `#tour`):** 8 steps: a welcome card,
spotlights on `.hero`, `#tab-tasks`, `#tab-rewards`, `#tab-connect`, `#tab-agreements`, `#tab-more` (switching to that
section behind it), then "Last step: connect" with "Pair now" (Settings → `#pair-card`) / "Set up my profile" /
"Later". The spotlight is a box with a 9999px shadow (so the target shows through, no z-index games); the bubble goes
above or below the target and is kept on screen using its own height. Starts by itself only when `firstRun` (nothing
saved under STORAGE_KEY and not a v1 upgrade) and `pup_tour` is unset; ending or skipping sets `pup_tour=done`.
Settings has "🐾 Show the tour". The first-run notification permission request moved into `askNotificationsOnce()`,
called at start unless the tour runs, else when it ends (they used to stack: the system dialog over the tour).
**Verified on emulator (PupTest35, API 35):** it is paired, so a temporary Android user (`pm create-user`) gave a true
first start: tour started by itself, steps 1–7 screenshotted (spotlight on the hero and tabs), "Pair now" → Settings
with the pair card at the top and `pup_tour=done`; after `pm clear --user 10` with the final build: tour first, no
permission dialog; Skip → the permission dialog. Celebration preview: 16 bits at the screen centre. The test user was
removed afterwards. Tests: Node 134, JVM 163, lint 0.

## 83. v2.18.0 + relay 2.9.6: IPv4 or IPv6, learned per network (2026-12-10)
**Asked:** the owner's EXPERIMENTAL_SYNC_IDEAS.md (relay-driven keepalive, IPv4/IPv6 path memory, diary-predicted
wake-ups, a UDP side channel, partner-assisted delivery, HTTP/2-QUIC framing). Verdicts (told to the owner): relay-driven
pings can't help (letters already arrive at once while the line is up; when it's down the relay can't reach the phone),
diary prediction has no time data and would be a privacy step back, UDP mappings die sooner than TCP on mobile, a
partner's phone is behind the same kind of NAT, heavier web framing only if a carrier kills the current line. Built #2.
**Why it helps:** the owner's relay address is a literal IPv4, so phones only ever used IPv4; many mobile networks are
IPv6 inside and push IPv4 through a NAT64/CGNAT translator that forgets quiet connections sooner. Fewer pings for the
same reliability = fewer radio wake-ups.
**Relay (PupRelay 2.9.6):** new line frame 'I' right after 'H': (len 4|16, address, port(2)) each, one per kind.
`alsoAt(list)` drops non-internet addresses unless `announceLocal` (tests, and `--also-at` on the command line, which
takes literal "ipv4:port,[ipv6]:port"). RelayApp.announce() (called from update()) tells the public IPv4 (router's or
typed) and the lasting IPv6 it already finds (`findAddresses`, SuffixOrigin not Random). Old apps skip unknown frames
(RelayLine reads the body first; default case), verified on an emulator with 2.17.1.
**App:** `RelayLine`: `family` (4/6), `memoryKey(f)` (IPv4 = the line name, as before, so 2.15 lessons carry over;
IPv6 = name + "|6"), `choose()`, `ordered()`, `useFamily()` (a switch loads that kind's learned pings), `kindFailed()`.
Choice: no known network → as listed (typed first); a kind marked unreachable goes last; nothing learned → IPv6 first;
one unknown → try it only if the known one's ceiling < 25; else higher ceiling, then higher ping, tie → the one in use.
After each relay ping, if the other kind would be chosen, the line renews quietly (like the ping-step renewal). While the
other kind is left to try, a kind gets `otherKindTimeoutMs` (4 s). A kind that can't connect, or connects but fails before
the relay's 'H' (refusal by key, not-a-relay, closed), is marked unreachable (`NetMemory.noteUnreachable`, 12 h,
saved as an 8th field; 7-field lines still load) so the line can't get stuck on a wrong IPv6 address. `noteReachable`
on 'H'. `LanSync`: `heardAlsoAt` keeps internet addresses (debug: any but loopback) per relay hash in prefs
`pup_relay_also`; `lineTargets(relay)` = relayTargets + those (with the relay key remembered for them); only lines use
them (pairing, mailbox posts, updates unchanged). Diary JSON: `family`, `other`, `otherPing`, `otherCeiling`,
`otherDown`, `network` (mobile/wifi); app.js shows "On mobile data. Relay: connected over IPv6, pings every 18 min. IPv4
on this network: …".
**Tests:** `RelayFamilyTest` (11, real relay; "IPv6"/"IPv4" are ::1/127.0.0.1 through middle boxes that can swallow
traffic): the frame is told and parsed, a real relay only tells internet addresses, an old handler is fine, no network →
typed first, new network → IPv6, refused IPv6 → IPv4 at once and skipped after, IPv6 that isn't the relay doesn't
strand the line, per-kind learning and switching back (8/4/2 steps), switch at a ping without a "down", IPv4 at 25 never
tries IPv6, unreachable marks (expiry, save/load, old format). JVM 174, Node 134, lint 0.
**Emulators (API 33, A = Pup, B = Wren):** the emulators have IPv6 to the PC (fec0::2). Private test relay on 48401
with `--also-at [fec0::2]:48401`: both phones stored the address, their lines reopened over IPv6 (relay log "opened from
0:0:0:…"), diary "On Wi-Fi/mobile data. Relay: connected over IPv6…", pause synced both ways. Relay restarted with
`--also-at [2001:db8::1]:48401` (unreachable): after an app restart both fell back to IPv4 (~9 s incl. app start), diary
"IPv6 on this network: couldn't connect lately", the next restart connected in 1.3 s (IPv6 skipped), pause synced both
ways. B downgraded to the 2.17.1 release: its line stayed open and exchanged letters with A through the 2.9.6 relay.
Put back: B on the debug build, both relays back to the real relay, A paused, test relay stopped, C: cleaned.
**Not verified:** real carrier IPv6 on the owner's Samsung (whether IPv6 really lasts longer there): PHONE_TESTING 4zq.

## 84. v2.18.1 Update checks every 8 hours (2026-12-11)
**Asked:** a partner opened the app the morning after 2.18.0 and wasn't told about it. The app checks only when opened
or resumed (`autoCheckUpdates`, 3-4 s after start/resume) and only if `checkedAt` was over `UPDATE_EVERY` ago: 24 h,
so a phone that checked the evening before a release waited until the next evening. Now 8 h (the owner suggested 2-3
times a day). Each check is one small request to the relay (GitHub only when no relay has an update file). No change to
when Android is asked or to the updater's checks. Tests: Node 134, JVM 174, lint 0. Not run on an emulator (one
constant).

## 85. v2.18.2 Messages stay on the task (2026-12-11)
**Asked:** the message typed when handing in proof (`#handin-note`, submission `note`) and when approving
(`#review-reply`, submission `reply`) should stay visible on the task. Both were already saved and synced in
`submissions`; the task card only showed the reply when sent back. Now `taskRow` adds `taskNotes(sub, withReply)`:
for a done task the latest *approved* submission's note ("💬 name: …") and reply ("✅ approver: …"); for a pending
hand-in its note. A sent-back reply stays in its chip; a task ticked without a hand-in shows nothing (an old returned
reply would mislead on a done task). Routine steps use taskRow, so they get it too. CSS `.task-notes/.task-note`
(variables only). Display only: nothing new syncs, so older partner apps are unaffected (they just don't show it).
**Verified on emulators (API 33, equal mode, test relay 48401):** A made a 1-photo task; B handed it in with a real
emulator-camera photo and a message (its waiting card showed "💬 You: …"); A saw the message in the check dialog and
approved with a message; the completed card showed both lines on both phones with the right names (screenshot). Test
task removed, relays put back, test relay stopped, C: cleaned. Tests: Node 134, JVM 174, lint 0.

## 86. v2.18.3 A message on any done task (2026-12-11)
**Asked:** ticking an ordinary task (and routine steps) should also offer an optional message that stays on the task.
**Rules (core.js):** new synced list `taskNotes` {id "tn-…", taskId, by, text ≤ 200, at, updatedAt, updatedBy,
deleted}, LIMITS.taskNote/taskNotes (600), wired through createState, validateData (list, count, record, unique,
clean), backup, applyData, syncPayload, mergeShared, applyMerge. `setTaskMessage(state, taskId, text, ctx)`: only on a
done task, one per person per task (a second write changes it, empty removes it; stamped later than the version it
replaces), `taskMessages`, `myTaskMessage`. Merge: each message is its writer's alone: only records by the partner come
in (none in our name), ours never change from what arrives; an older partner sends none and ours stay; old apps ignore
the unknown key. Tests: 2 new (writing/changing/removing, a forged and an altered message refused, old partner,
backup round trip, too-long refused). Node 136.
**UI (app.js):** `toast(msg, { label, run })` can carry a button (shown 6 s; `#toast.show.act` takes taps); after a
successful tick the "Good job" toast offers "💬 Add a message" → `openTaskNote(id)` (dialog `#tasknote-dialog`, Save /
Remove / Cancel). Every done task and routine step gets a 💬 task-action (not in the headless widget runner); the
messages show under the task ("💬 name: …", your own with an accent edge) after any hand-in/approval lines.
**Verified on emulators (API 33, equal mode, test relay 48401):** B ticked an ordinary task, a real tap on the toast's
button opened the box, typed with the keyboard, saved; A received it, added its own with 💬; B showed both (screenshot).
A ticked a routine step and used the toast offer; B saw the message on the step. B downgraded to the 2.18.2 release: A's
sync with the messages reached it ("Sent to Wren's phone ✓", B's screen followed A's pause) and A kept its 3
messages. Test tasks removed, the step reopened, B back on the debug build, relays put back, C: cleaned. JVM 174,
Node 136, lint 0.

## 87. v2.18.4 + relay 2.9.7: relay security exercise and hardening (2026-12-11)
**Asked:** try to break into the relay as a security exercise; is anything on the relay that needs encrypting? Then:
fix weak spots 1-3.
**Exercise:** a Python script (not kept in the repo) against a test relay on 48401 set up like the real one (private,
key, admin code, updates folder): web page and 24 path tricks on /pup-update/ (all 404), no upload method, headers not
echoed, /open not reflecting, 200 KB request, HTTPS envelope (raw line inside TLS dropped), meet/line/WebSocket without
the key (X 9), replayed key proof (X 10), wrong-key and admin guessing limits, line frames (M before S, 2 GB and
negative sizes), posting without the pass (K 0, line closed), claiming an inbox by its id (gets nothing), unclaimed line
closed after 30 s, 40 per address, silent connections dropped after the hello timeout. Nothing got in. The real relay
only got harmless checks from this PC (page, path tricks, line/meet without key → X 9); no guesses, so no lockouts.
On disk: mailbox .msg files measure ~8 bits/byte (sealed), inboxes.txt = ids + post-check hashes + times, the log is
masked, the launcher re-verifies downloaded relay jars at every start. relay-key.txt/admin-code.txt are plain text and
readable by every Windows account (F: default ACL: Authenticated Users Modify); fine for a one-account PC.
**Weak spots fixed (PupRelay.java):** (1) `maxAdminFailsPerHour` 20 → 10 000 (only bounds memory/log): 20 wrong
answers from 4 addresses used to lock the owner's remote control for the hour. (2) `unproven` (LinkedHashMap of accepted
sockets, oldest first) + `acceptedHere` ThreadLocal + `proven()` (after a key proof, a valid meet-up hello, a line
accepted): when `open >= maxConnections`, the oldest unproven connection is closed to make room instead of refusing
the newcomer (per-address and per-minute limits unchanged); 400 slots could be held by ~10 IPv6 /64s of silent sockets.
(3) `maxWrongKeysPerAddress` 20 → 200: a phone with an old key retries every 5 min (RelayLine BACKOFF_MS max) plus
syncs, which could pass 20/h and lock out every phone on that address. Guessing stays hopeless (80-bit key).
Not fixed (minor, offered): a fake X-Pup-App number makes RelayApp check GitHub every 5 min until restart.
**Tests:** RelayAdminTest.strangersFromManyPlacesCantLockTheOwnerOut (wrong answers bound to 127.0.0.2-7, 30 in all;
assumes the system can bind 127.0.0.x), RelayKeyTest.aPhoneWithAnOldKeyDoesntLockOutOthersOnItsInternetAddress (30
wrong then right), RelayKeyTest.aFullRelayDropsSilentStrangersSoAPhoneGetsIn (maxConnections 4: a keyed phone + 3
silent; a new phone gets in, the oldest silent one is closed, the keyed one stays). JVM 177 (1 skipped: the old
RemoteLinkTest.simultaneousOpenMeetsInTheMiddle), Node 136, lint 0. The attack script rerun against 2.9.7: all held;
the owner's code works from a fresh address after 23 wrong answers from 4 others; key guesses stop at 200 per address
per hour (and 60 connections a minute per address slow them first). App 2.18.4 only carries the relay (no app change).

## 88. v2.18.5 A pup's self-click price follows them into switch relationships (2026-12-11)
**Asked:** if someone is the sub in a clicker-price agreement with one partner, that agreement must apply in switch
mode with another partner too, or a pup could pair with someone as a switch just to get free clicks.
**Rule (core.js):** `pupElsewhere(state, others)`: this phone's other relationships (same deviceId, other partner) in
owner/pup mode where this person is the pup. `canSelfClick(state, now, others)` / `selfClick(state, ctx, others)`: in an
equal or solo relationship, if `pupElsewhere` finds one, self-clicks are off (`heldBy` = that owner) with the reason
"As X's pup, you click yourself with X, at the price you both agreed" (or "…wait until you and X agree a price" when
none is agreed), even if the equal relationship has its own (cheaper) self-click agreement. In owner/pup relationships
nothing changes (each owner's own rule). Being an owner elsewhere doesn't limit anyone. `others` is optional, so old
callers behave as before. Nothing crosses relationships: the reason shows only on the pup's own phone, and nothing is
charged or recorded in the switch relationship. The sound test / "done" sound already looked at every relationship
(`paidClickRel`, 2.5.11). Widgets only click partners, never the person themselves.
**UI (app.js):** clickerHtml and selfClick pass `allRels()`.
**Limits (told the owner):** a switch partner clicking the pup is someone else giving a click, so it still plays; a pup
could still use a second phone with a separate install, which no app can see.
**Tests:** 1 new core test (no price yet → off; an equal relationship's own 1-pt price doesn't open a back door; with
the owner's 4-pt agreement the pup clicks with the owner and pays there, nothing in the switch relationship; an owner
elsewhere doesn't limit; solo is limited too). It fails against the 2.18.4 core.js. Node 137, JVM 177, lint 0.
**Verified in a browser** (assets served on 5317, a made-up book: Kai = Alex's pup with a 4-pt price and 10 pts, and
equals with Sky): Sky's view shows "Click myself" greyed with the reason (tapping it only shows the reason); Alex's view
"Click myself · 4 pts" worked, Alex points 10 → 6, nothing charged with Sky. Browser storage cleared afterwards. Not
run on the emulators (they're paired only with each other as equals).

## 89. v2.18.6 Asking about one task: pause until a day, change, take off for good (2026-12-11)
**Asked:** let whoever does a task ask whoever sets it to take a task off permanently, adjust it, or pause it for a
while, from Requests or straight from the task.
**Rules (core.js):** a "task" request may carry `taskId`, `change` (TASK_CHANGES: remove / change / pause) and `until`
("YYYY-MM-DD", pause only: after today, at most TASK_PAUSE_MAX_DAYS = 90 days, not after a repeating task's end).
`sendRequest` checks the task is open (`openCopyOf`: the task, or its series' open copy once that one is done or
missed), routine steps only "change", "change" needs words, one waiting request per task/series
(`pendingTaskRequest`). Its `text` is written for people and older apps ("⏸️ Pause “Drink water” until Mar 4: why",
"🗑️ Take “Walk” off for good: why", "✏️ Change “Tidy”: what"). `answerRequest` approve → `applyTaskChange` on the
approver's phone (needs canManage): remove deletes every open copy of the series (points earned stay); pause moves the
open copy's due to that day (same time; a repeating one's next occurrence on/after it via nextDue) and sets
`notBefore` to that day's start, so it can't be ticked during the pause and nothing is missed; change does nothing by
itself. A forged "approved" from the pup's phone changes no task (only the approver's own answer applies anything).
validateRequestRecord/cleanRequest know the fields; mergeRequest keeps them when an older app's copy (which drops
them) wins.
**UI (app.js, index.html):** task rows for whoever can't manage tasks get a 🙋 task-action (or a "🙋 Asked to …" chip
while one waits); the request dialog has `#request-task-row` (Which task? `requestableTasks()`: open tasks for me +
today's routine steps), `#request-change` (steps: only change), `#request-until` (date, min tomorrow, max +90).
Request cards: "Pause it" / "Take it off" / "Approve and edit" with a confirmation; "change" opens openTaskDialog on
the open copy (a step: "Change it in the routine"). The pup's task footnote mentions 🙋.
**Tests:** 2 new core tests (validation, wording, forged approval, pause moves + locks + syncs, remove, change, routine
step; an older owner app's answer keeps the fields, backup round trip, a bad `change` refused). Node 139, JVM 177, lint 0.
**Verified in a browser** (assets on 5317, made-up Kai = Alex's pup): 🙋 on "Drink water" → form preselected, paused to
Mon Dec 14 with a reason → chip on the task; as Alex: "Pause it" → confirm → task due 2026-12-14T21:00, notBefore
00:00, "Opens Mon"; "Approve and edit" opened the editor on "Evening walk"; Requests → task picker → Take it off →
Alex confirmed → deleted; a routine step offered only "change". Storage cleared. Not run on the emulators (they're
paired as equals, where both can edit tasks directly and the 🙋 button doesn't show).

## 90. v2.19.0 Walking routes checked by GPS (2026-12-11)
**Asked:** let whoever sets tasks give a walking route, show it to the walker (and open it in Google Maps), and know
whether they left the path. Plan first (`WALK_ROUTE_PLAN.md`); the owner then left the choices to Claude and asked for
very thorough testing.
**Decisions:** routes come from recording by walking (WalkService in "record" mode) or a GPX file (file picker, or
shared/opened into the app). A Google Maps share link is NOT read: it holds only start/stops, and getting the streets
needs Google's servers (a third party). "Open in Google Maps" is only an intent: a `google.com/maps/dir/?api=1` walking
link with up to 9 evenly spaced waypoints (AppActivity `DIRECTIONS` regex; Maps app first, else any app). No map
tiles: routes are drawn as SVG by the app. The partner sees the walk summary; the path only if the walker ticks "Let …
see the path I walk" (default off). No live alerts to the partner. Per task: "checked first" or counts by itself at
75/85/95%; never by itself if the task also asks for photos or a recording.
**Rules (core.js, "walking routes"):** E5 integer coordinates, a local flat projection. `makeRoute` (8 m
simplification, 50 m–100 km, ≤400 points, corridor 25/40/60/100), `normalizeRoute`, `parseGpx` (trkpt, else rtept),
`cleanFixes` (drops lone GPS jumps and a stale first fix from far away), `trackLength`, `analyzeWalk` (progress is
measured ALONG the route: 25 m pieces, each fix placed at its position along the route preferring forward, the
stretch since the last fix ticked when close and recent, so a shortcut or detour doesn't count the skipped part and
out-and-back routes work; off the route = more than corridor + slack (min(acc,30)), a detour counts at ≥30 s and
≥corridor+20 m; finish = ≥80% and within 30 m of the end; too fast >15 km/h over ≥45 s; GPS gaps >60 s; the mock
flag), `walkCounts`, `saveWalk` (record `wk-…` with summary, stop done/unsafe/cancel, `track` only when shared, ≤600
points). New synced list `walks` (writer-only merge, limits, validation, backup, old partner keeps its list). A route
task needs proof (`needsProof`); `submitProof` takes `walkId` (the walker's own walk for that task) and closes it at
once when the task counts walks by itself and this one qualifies. `trustedFromPartner`: a pup's completion of a route
task is accepted only with a walk that counts; `trustedTasksFromPartner` copies `route` from the sibling.
**Android:** `WalkService` (foreground service type location, GPS every 2 s, fixes to `files/walk/fixes.jsonl`, stops
itself after 4 h, START_NOT_STICKY, notification "Walking · N min" / "Off the route: about N m. The route is to the
south.") and `RouteGuide` (distance/direction to the route; `Watch` buzzes 3× when really off, once when back; the
vibration uses navigation-guidance audio attributes). Manifest: FOREGROUND_SERVICE_LOCATION, the service, SEND/VIEW
filters for GPX. Bridge: walkStart/Stop/State/Fixes/Clear, openGpx, takeSharedGpx, openDirections.
**UI:** task form "🗺️ Walking route" (record / import GPX / remove, how close, counts by itself); walk dialog (ready,
live with "On the route ✓"/"Off the route … ↗", record, ended, result, saved); a pause or red stops a walk and saves it
("⏸️ Stopped by a pause"); "🛑 Stop: I'm not safe" saves it marked and offers a check-in; hand-in and review show the
walk map and facts; Tracker → 🚶 Walks. The task form waits to close until recording really started (Android may ask
for location first).
**Tests:** Node 146 (routes, GPX, honest/shortcut/wobble/detour/jump/stale fix/sprint walks, out-and-back, partial
progress, skipped stretch, speed, mock, gaps, loops, hand-in/review, private/shared path, counts by itself, forged
ticks, with photos never by itself, forged/broken walks, old partner, backup, repeats). JVM 181 (RouteGuideTest 4
new). Lint 0 errors, 24 warnings.
**Verified on emulators** (A/B API 33 through a private test relay on 48401; walks fed with `adb emu geo fix` by
`F:\Tools\tmp\walkfeed.py`): recording a 700 m loop on A with the screen off (703 m), recovery after the app was
reinstalled mid-recording, Stop and use it → task synced to B; B walked it sharing the path with a 120 m detour:
buzzes off/back with the screen off (dumpsys vibrator), notification "Off the route: about 102 m …", 931 m 100% off
once; hand-in with message, A's review drew the shared path, approved with a message, both messages on both phones;
GPX import through the real file picker (500 m, counts by itself at 85%) → B walked it → "That counts 🎉" +15 on both
ledgers; "Stop: I'm not safe" (saved unsafe 29%, GPS off, Check in offered, synced to A); pausing B mid-walk stopped
and saved it; the Google Maps button opened Maps' MapsActivity with the VIEW link (offline, so no directions shown).
API 35 (PupTest35): location permission revoked → the app explained, Android's dialog appeared, "While using the app"
→ recording started as a foreground service of type location (types=0x8); 247 m recorded with the screen off and
brought back into the form. Found and fixed during testing: the first fix from the emulator's default location,
single GPS jumps reading as "too fast", recorded routes too long from GPS noise, "0 m so far", the empty map after a
stopped recording, the owner's shared-path drawing, progress running ahead (95 m showed 29%: now measured along the
route), the task form closing before the permission was given.
**Not verified:** a real Samsung outdoors (GPS quality, the buzz, battery use for an hour's walk); the "Hand in" from
an old partner app (covered in Node). Both phones need 2.19.0; an older partner app shows a route task as a proof task
and its ticks on it earn nothing on the owner's phone.

## 91. v2.19.1 Routes a pup makes and sends for a task ("My routes") (2026-12-11)
**Asked:** a way for whoever does the tasks to make a route on their own, save it, and send it to whoever sets them,
so a walk task can be made with it.
**Rules (core.js):** a "task" request may carry `route` (normalizeRoute) with the route's name in `title` (≤ 60,
`LIMITS.routeName`); `sendRequest` needs a valid route and a name and writes the text for people and older apps
("🗺️ A walking route for a task: “Park loop” (1.1 km): why", `routeRequestText`). validateRequestRecord (route only on
"task" requests, must normalize), cleanRequest, mergeRequest (the route never changes; an older app's copy without it
doesn't drop it). `capRouteRequests`: only the newest `LIMITS.routeRequests` (30) requests keep their route, applied in
validateData and mergeShared so both phones cut alike and syncs don't grow. Approving does nothing by itself.
`cleanSavedRoutes` for the phone-only list (≤ `LIMITS.savedRoutes` 50, newest first, broken/nameless/repeat ids
dropped).
**UI (app.js, index.html, styles.css):** Tracker → `#my-routes` card (`pup_routes` in localStorage, never synced):
🔴 Record (WalkService record mode with `target: "mine"`, kept through leaving the app via walkState), 📂 GPX
(`gpxTarget`), name dialog `#route-name-dialog` (`askRouteName`, the GPX `<name>` as a guess), rows with 📤 Send (where
this person can send requests), 🐾 Make a task (where they set tasks), ✏️ Rename, 🗑️. Request dialog kind "route" (sent
as kind "task" + route) with `#request-route` and a map. Request card: the map; for the receiver "🐾 Make a task" (the
existing "Add as task" flow, now with the route and name; adding the task approves the request) and "💾 Keep in My
routes". A GPX shared into the app by someone who sets no tasks goes to My routes. finishWalk/useRecording ignore a
second call while finishing.
**Tests:** 3 new core tests (send/validate/sync/make the task; an older owner app, backups, a broken route, the 30-route
cap on both phones; My routes cleaning). Node 149, JVM 181, lint 0 errors / 24 warnings.
**Verified:** in a browser with a made-up owner/pup (pup: My routes with Send and no Make a task, request with the map;
owner: Make a task → form with route and name → task added, request approved, synced back; owner's My routes: Make a
task, rename with an empty-name check, delete); on the emulators (A/B API 33, private test relay): B recorded a route
into My routes (also after leaving the app and coming back mid-recording), named it, sent it with a message; A got it
with the map, kept it in My routes, made a 7-pt task from it; the task reached B and the request showed approved on
both. A imported a GPX into My routes through the real file picker (name read from the file). Test data removed.
**Testing note:** text typed with `adb shell input text` into a field focused only by script (no keyboard shown) can
make the WebView close the open dialog and leave a grey veil until the app restarts. Tapping the field first (the
keyboard opens) types normally; the back button closes dialogs cleanly. Focus fields with a real tap in UI tests.
**Not verified:** an owner-pup pair on real phones (the emulators are equals; the owner-pup screens were checked in
the browser).

## 92. v2.20.0 Steps (walks and step goals) and reading aloud (2026-12-11)
**Asked:** after looking at what the S24 Ultra offers (Galaxy AI has no public API for other apps; Gemini Nano needs
Google's ML Kit library, against the no-third-party rule), the owner chose the step counter (against cheating on walks,
plus step-goal tasks) and reading aloud (hands-free). Both use only what Android has built in.
**Rules (core.js):** `WALK.stepStretch` 250 m / `WALK.maxStride` 3 m; `walkSteps(good)`: steps since the walk began
(fixes carry `steps`) and `nostep` = some stretch of ≥ 250 m (straight line, so GPS wobble while standing never counts)
covered with fewer than one step per 3 m. `analyzeWalk` returns `steps` (-1 = not counted) and `nostep`; `saveWalk`
stores them. `walkCounts`: a walk that has a `steps` field counts by itself only with steps counted and no `nostep`
(a walk from 2.19 has no field and is judged as before). Step goals: task `steps: { goal 100–100000, auto }`
(`STEPS`, `normalizeStepGoal`; a task is a route or a step goal, not both; `steps: null` takes it off when editing;
the repeating sibling copies it); `needsProof` true. `saveStepCount` keeps a count as a walk record with `kind:
"steps"`, `goal`, `steps`, `pct`, `finished` (synced, backed up and handed in like a walk; validate/clean know the new
fields). `submitProof` needs the count; `trustedFromPartner` accepts a pup's completion of a step task only with a
count that counts by the task's rule (same line as route tasks).
**Android:** `StepCounter` (TYPE_STEP_COUNTER, batched 5 s, `ACTIVITY_RECOGNITION` asked only when someone starts;
walks: WalkService listens during the walk and adds `steps` to each fix; step goals: a session in prefs `pup_steps`
with the counter's total when it began, kept across app restarts and a phone restart (`since()`, `StepCounterTest`);
AppActivity listens only while the app is open and there's a session; the chip counts meanwhile anyway). Debug builds:
`files/test-steps` holds a fake total. `Speaker` (TextToSpeech; reading aloud as media, walk directions as navigation
guidance so music ducks); manifest `<queries>` for TTS_SERVICE. Bridge: stepStatus, requestStepPermission, stepsStart,
stepsState, stepsClear, speak, stopSpeaking; events `stepPermission`, `speech`. Walk config `voice: true` makes
WalkService say `walk_say_off` / `walk_say_back`. Leaving the app stops reading aloud.
**UI:** task form 👣 Step goal (hides the route box and the other way round); task row 👣 → `#steps-dialog` (Start
counting → asks once, Android's prompt, then starts by itself; live count with a bar; 🏁 + paws at the goal; Save →
hand-in; Stop counting; 🔊 Say the count); "👣 Counting: n" on the task; done task shows "👣 n steps"; hand-in and
Check show `stepFacts`; Tracker → Walks lists counts with 👣. Walk ready screen: "🔊 Say directions out loud"
(`pup_walk_voice`), "Allow step counting" while not allowed, a one-time question before the first walk
(`pup_steps_asked`); results show steps and "⚠️ Moved without steps at times". 🔊 next to Add task (today's open tasks
that are yours), on routines, on opened letters; a pause clears a running count.
**Tests:** 3 new core tests (steps on walks incl. a car stretch, standing still, running and no counter; walks with
steps counting by themselves, an impossible count refused; step goals: checked and self-counting, owner can't count for
the pup, a forged completion dropped, backups, repeating copies, taking the goal off). `StepCounterTest` (4). A Node
script ran the 2.20.0 rules against 2.19.1's in both directions (new owner/old pup: the old app shows a plain task and
its tick earns nothing on the owner's phone, the goal survives; old owner/new pup: a walk with steps counts and syncs).
**Verified on emulators** (A/B API 33, private test relay; fake step totals through `files/test-steps`): A added a
1,000-step goal through the form (route box hides); B got it with 👣, Start → our question → Android's "physical
activity" prompt → Allow → counting started by itself; the count followed the fake total live, survived a force-stop
of the app ("👣 Counting: 1,100" on the task after reopening), 🏁 at the goal, Save and hand in → A's Check showed the
steps → Approve → done on both with "👣 1,100 steps". A self-counting 500-step goal completed at once (+5 on both).
Pausing B mid-count cleared it. A route walk on B (stepwalk.py: 150 m on foot, a 100 m detour for 35 s, back, 350 m
with no steps) with spoken directions: the Google voice synthesized twice (off, back on), the result showed 501 steps,
"Moved without steps" (and "Faster than walking"), "Walk saved." instead of counting, and the hand-in waited for A with
the flag. 🔊 Read today, a routine's 🔊 and an opened letter's 🔊 all spoke (speech start/done events; a second tap
stops). API 35 (PupTest35): the permission prompt, counting and a self-counting goal (+10). Test data removed, phones
put back. Found and fixed: "Your walk" heading above a step count; `USAGE_ASSISTANT` (API 26) on reading aloud (now
media). Build: Node 152, JVM 185, lint 0 errors / 25 warnings (1 new: a plurals hint on the spoken string).
**Not verified:** a real step chip (Samsung counts are batched and can lag a few seconds; shaking a phone also counts,
which the form says), a real voice outdoors with the screen off, the phone-restart path of a running count (JVM test
only), Samsung's TTS engine.

## 93. v2.20.1 🔊 Read today also reads the tasks you oversee (2026-12-11)
**Reported:** on the pup's page (owner view, "Kai's tasks" with 2 open tasks) 🔊 said "Nothing left to do today. Good
pup." `tasksToSay` skipped every task whose side is "theirs". Now it reads like the list: your own and shared tasks
("You have 2 tasks today."), then each overseen person ("Kai has 2 tasks left today." + the tasks); "Good pup!" only
when every shown relationship is one where you're the pup. Due later than today and routine steps still skipped.
**Verified** in the browser pane with a scratch copy of the assets and a pretend AndroidBridge recording `speak`:
made-up owner Alex / pup Kai (2 tasks today, 1 tomorrow): owner view read "Kai has 2 tasks left today…", the pup's
view "You have 2 tasks today…", tomorrow's left out. Node 152, JVM 185.

## 94. v2.20.2 Pausing routine steps, and pausing directly (2026-12-12)
**Asked:** the pup couldn't ask to pause a routine step (only "Change it" was allowed since 2.18.6), and whoever sets
the tasks should be able to pause a task or routine step themselves.
**Rules (core.js):** a routine step may carry `pausedUntil` (YYYY-MM-DD; validated in `validateRoutineInput`, strict
for synced records); `syncRoutineTasks` doesn't set a step out on days before it (today's unsettled copy is deleted);
`routineBoard` lists `paused` steps; the streak counts the steps that exist that day, so it goes on. `saveRoutine`
keeps a step's pause when the routine form doesn't mention it. `pauseRoutineStep(state, routineId, stepId, until)`
("" = bring back now), `pauseTask(state, taskId, until)` (canManage; a step goes to pauseRoutineStep, a task is moved
with the shared `moveTaskTo`, exactly as approving a pause request), `pauseUntilError` (after today, ≤ 90 days, before
a repeating task's end). Requests: steps may ask "pause" and "remove"; approving acts on the routine (remove refuses the
only step). An older partner app drops `pausedUntil` from its copy but can't undo it (Node script against 2.20.1:
the owner keeps the pause over several syncs and the old phone's copy of the paused step goes away).
**UI:** request dialog enables every option for steps with a hint; owner's ⏸️ on open tasks and steps → `#pause-dialog`
(Back on, min tomorrow, max 90 days); routine card lists paused steps with **Bring it back now** for whoever sets tasks;
approve messages for steps say the routine goes on without it.
**Tests:** 2 new core tests (step pause by request, streak kept, back by itself, kept through an edit, resume, direct
pause rules, take a step off, the only step, backup, a broken date refused; direct task pause), the 2.18.6 test now
expects a step pause request to work. Node 154.
**Verified** in the browser pane (scratch copy with a pretend bridge, made-up owner Alex / pup Kai, routine Meds,
Teeth, Shower, synced with the app's own rules between the two): the pup's 🙋 on Shower offered all three options and
sent "⏸️ Pause “Shower” until Dec 15: …"; the owner's **Pause it** removed today's Shower, showed the paused line;
⏸️ on a task refused today and moved it to the 17th ("Opens Thu"); ⏸️ on Meds paused the step; Bring it back now
returned Shower; the pup's view showed the pause without any ⏸️ or Bring back buttons.
**Not verified:** on the emulators (they're paired as equals) or real phones.

## 95. v2.20.3 No "routine due" reminder right after finishing it (2026-12-12)
**Reported:** a pup finished her morning routine and still got a reminder that the routine was coming up.
**Cause:** `computeReminders` reminds about a routine per day with steps open, and tomorrow's steps already exist
(`syncRoutineTasks` sets out today and tomorrow). With a long lead ("1 day before", or a 1-day lead still saved while
countdown mode is on, which adds leads over an hour), tomorrow's reminder fired exactly at today's deadline ("You have a
routine due in 1 day") and read like a nudge for the routine just done. **Fix:** routine reminders get `skipAt`: never at
a time on another day that the routine also runs (a daily routine only reminds on its own day; a Mon/Wed routine may
still remind on Tuesday). Test (fails on 2.20.2): daily routine with a 1-day lead, finished early → nothing that day,
tomorrow's still comes; countdown with the saved lead; Mon/Wed keeps the Tuesday reminder. Node 155. Only the
reminder list changed; the Android scheduling is unchanged. Not checked on an emulator.
**Open question for the owner:** if the reminder said "in 30 min" / "in 1 hour" rather than "in 1 day", this wasn't it.

## 96. v2.20.4 + relay 2.9.8: syncing on mobile data (2026-12-12)
**Reported:** partners showed "Couldn't reach your partner on Wi-Fi or over the internet…" though "Connected through the
relay ✓"; a friend's phone synced fine as soon as it moved from mobile data to Wi-Fi. The relay itself was healthy
(log clean, three phones on lines; the owner's phone over IPv6 at home, two partners over mobile IPv4). Emulators on the
real relay (opened by the owner for the test) synced normally, also with Wi-Fi off (emulated mobile).
**Found (emulator, rooted, `ip6tables` DROP on the line's local port = a carrier forgetting the connection silently):**
1. `postLetter`'s retry "on the fresh connection" (2.5.15) called `awaitConnected`, which returned at once because the
   dead connection still looked connected; both tries failed in the same millisecond ("letter not posted: no answer"
   twice), and the sync went the long way (queued for a meeting, which can't happen on mobile networks). Fix:
   `RelayLine.connection()` / `awaitNewConnection(old, ms)` (a counter per connection); the retry waits up to 20 s
   (`RECONNECT_WAIT_MS`, was 12) for a different connection. Verified: one "no answer", the line back ~2 s later, the
   retry delivered, the page said "Sent to Wren's phone ✓".
2. Relay: a line its phone had replaced (silently dropped by the network, the phone connected again) kept counting
   against `maxLinesPerAddress` (10) until its read timeout (ping interval + 150 s, up to ~27 min), so a phone whose
   mobile connection was dropped repeatedly could be refused as "full" — and "relay is full" makes the phone wait 5 min.
   Fix (relay 2.9.8): `Line.replaced` set in `claim` when another line takes all its inboxes; replaced lines don't
   count and are closed when a line comes from the same address (or the relay is full). Test
   `linesLeftOverByASilentlyDroppedConnectionDontLockThePhoneOut` (fails on 2.9.7, passes now; other phones from one
   address are still limited).
3. Page: a partner whose last sync failed is synced again (at most once a minute) when the relay line comes back or the
   partner appears on it, so "Couldn't reach…" doesn't stay up while the way is open again. Verified on the emulator.
Tests: JVM 187 (2 new), Node 155, lint 0 errors. **Not verified:** on real phones on mobile data; whether these were the
whole cause (the owner's exact failure wasn't reproduced; the line was healthy when looked at).

## 97. v2.20.5 + relay 2.9.9: more mobile-data weak spots (2026-12-12)
**Asked:** look for any other reason a phone on mobile data has trouble syncing through the relay, since "Check the
relay" works from anywhere. (That check opens a fresh connection; the always-on line is a long-lived one, which mobile
carriers drop silently when quiet. Every problem below is about that.)
**Found and fixed:**
1. Phone, sending: a letter on a silently dropped line waited 20 s for the relay's answer before anything else.
   `RelayLine.alive(quietMs, waitMs)`: before a letter, a line quiet ≥ 60 s (`LanSync.PROBE_QUIET_MS`) gets a 'p' and
   up to 6 s for any frame; none → `diedInSilence` + drop, wait for a new connection (`awaitNewConnection`), then post.
2. Phone, big letters: the 20 s answer wait started before the letter was written; a big letter (measured: 20–100 KB
   sealed with normal use, ~600 KB with 200 walks) on a slow uplink could time out mid-send and be dropped as dead.
   The wait now starts once the write finished, with `timeout + size / 8 KB/s` while still writing.
3. Phone, receiving: the line's read timeout was 2 pings + 60 s (up to 51 min with 25-min pings), so a dropped line
   went unnoticed that long with letters for it parked. Now ping + 90 s (the relay looks every 15 s and never stays
   quiet longer than a ping interval; it closes silent lines at ping + 120 s).
4. Relay 2.9.9, presence: a letter handed to a silently dropped line counted as "handed over" and the sender saw
   "Connected through the relay ✓" until the relay's read timeout. Now a line handed a kept letter (slot ≠ 0) that says
   nothing for `answerWithinMs` (45 s) + size / 8 KB/s is closed (phones always 'A' kept letters within seconds; no
   extra ping, so 2.9.4's letters-instead-of-pings and the phone's ping learning are untouched; an early version that
   pinged after each letter broke `lettersOnTheLineStandInForPings` and was dropped). The sender then sees "Not connected
   now: changes wait at the relay"; the letter stays kept and is handed over when that phone connects again.
**Tests:** JVM 189 (new: `aQuickPingFindsAConnectionTheNetworkDroppedSilently`, `theRelayClosesALineThatDoesntAnswerAfterALetter`,
both with a test proxy `Cuttable` that stops passing data without closing), Node 155, lint 0 errors. `UdpLinkTest`
flaked once (known), clean on rerun.
**Emulators** (2.20.5 debug, test relay 2.9.9 on 48401 with --verbose, relay-only mode, rooted, iptables DROP on the
line's port): Wren's line cut, Pup sends → relay "handed to line 2, kept", then "no answer 47 s after a letter,
closing", Pup's card switched to "Not connected now: changes wait at the relay". Wren then changes something: the
probe found its line dead in 6 s, new line 2 s later, it got Pup's kept letter and its own went out ("Sent to Pup's
phone ✓"), ~9 s in all. A sync over an emulated EDGE connection with EDGE delay went through normally. Afterwards: pause
states, relay setting (the real relay, see CLAUDE.local.md), punch mode auto restored; test relay stopped; C: cleaned.
**Not verified:** real carriers; the 90 s read-timeout margin against a busy relay PC over days.

## 98. v2.20.6 + relay 2.9.10: who's connected in the relay window (2026-12-12)
**Asked:** the PupRelay window only said "Running · N phones connected"; the owner saw 7 when 4 were possible and wants
a list of who is connected, by the names the app shows.
**Design:** the relay knows only inbox ids (by design). The owner's phone, which has the relay's remote-control code,
knows which inboxes are its own (`myInboxes`) and its partners' (`theirInboxes`), so it sends "inbox<TAB>name" lines
with a new remote-control command `'n'` (`RelayAdmin.NAMES`): after the usual signed ask, a 2-byte length, the payload
and `HMAC(code key, "PUPADMNAMES1", challenge, payload)`. The relay (`takeNames`, `parseNames`, `cleanName`: max 64
names, 40 chars, no control chars or `<>&`) keeps them in `names.txt` (data folder) and answers with the status.
Older relays answer "unknown" and the phone doesn't ask again for 6 h. The phone sends when the names or inboxes change
(`setRelayNames` from the page's `pushRelayNames` on save/foreground, and when lines are rebuilt), when its line to that
relay connects, after saving the code, after Check on it, and at least every 6 h; never to a relay it has no code for.
`PupRelay.connections()` (name, since, masked address, ping, left over, waiting for an answer) and `phoneLines()`
(without left-over lines; the status line uses it now, which explains "7 phones": left-over connections were counted).
Window: "▸ Who's connected" toggle under the status line, list refreshed every 3 s while open (`RelayApp.whoHtml`).
**Tests:** `RelayAdminTest.theOwnersPhoneNamesWhoIsConnected` (wrong code can't name, markup stripped, names.txt, a
restarted relay remembers). JVM 190, Node 155, lint 0 errors.
**Verified:** emulators (2.20.6 debug) on a test relay 2.9.10 with a remote-control code: after saving the code on Pup,
`names.txt` held "Pup (you)" and "Wren" for exactly the inboxes the two phones' lines claimed; the relay log showed
"names from". The list itself drawn from an in-process relay with sample phones (Rex (you), Owner, Kai, a nameless
phone; a left-over line closed when the same address connected again). Not run: the real PupRelay.exe window (it
would touch this PC's startup settings); the owner sees it after the self-update.

## 99. v2.20.7: relay names right after the relay updates (2026-12-12)
**Reported:** after the relay self-updated to 2.9.10 the window still said "Names show once…". Relay log: the owner's
phone fetched 2.20.6 at 17:08:34 and sent the names to the still-2.9.9 relay (unknown command); that same phone's newer
app made the relay update itself 9 s later, and 2.20.6 then waited 6 h before sending again. Workaround: Check on it.
**Fix:** an "unknown command" refusal sets `namesTooOld`; when the line to the admin relay connects again (it does right
after the relay restarts) the names go at once. A wrong code is still not retried for 6 h. JVM 190 (RemotePairTest
timing flake once, clean on rerun), Node 155, lint 0 errors. Not run on emulators (the path was verified in §98; this
only changes when it's retried).

## 100. v2.21.0: waiting requests block a miss, short pauses, whole routines, forgive as done, missed list 24 h (2026-12-13)
**Asked for:** a pause request was still unanswered when the task came due, and it was marked missed. Also: pause a whole
routine, pause by hours and minutes, forgive a task as completed, missed tasks gone after 24 hours without a decision.

**Design (core.js):**
- `askHold(state, t, now)` → `{ wait, excuse, until }` from requests (`change` set) by the task's person, sent no later
  than deadline + 1 min. Pending = wait. Answered after the deadline = an hour's grace (`ASK_GRACE_MS`), except an approved
  pause that came too late to move it (excuse). Routine steps: once their day is over, excuse. Withdrawn or late requests
  don't count. Used by `processMissed` and `computeReminders` (no missed notice while waiting; it moves to the grace's end).
- The other phone may record `l-miss-<id>` before the request reaches it: `settleAsks` adds `l-exc-<id>` titled "Waiting for
  an answer: …" (points back), only within 24 h of the deadline, so a request dated back can't undo an old miss. A later
  real miss is then `l-mx-<id>` (the id `foldLedger` counts after an excuse, as for yellow). Forgiven stays forgiven.
- Short pause: request field `minutes` (5-1439); task field `dueFrom` = the usual deadline, so the next copy keeps its
  time (`usualDue`) and `syncRoutineTasks` leaves the day's step alone. Changing the routine's time clears it. Routine steps
  never pass midnight (asking is refused; a late approval is cut to 23:59).
- Whole routine: `pauseRoutine` sets `pausedUntil` on every step (so 2.20.2+ partners follow it), `routinePausedUntil`
  derives "all paused"; request field `routineId`. `delayRoutine` moves what's left of today.
- `forgiveMiss(…, asDone)`: forgive + complete one ms later. Only who may forgive; solo can't skip proof.
- `visibleTasks(state, now).missed`: `MISSED_SHOW_MS` (24 h from the miss). Only the list changes; nothing is deleted.
- Older partner apps: 2.20.7 accepts the new fields (checked with its own `validateSyncPayload`) but drops them. An older
  owner app shows the request's words, and approving a short or whole-routine pause there changes nothing.

**Verified:** Node 167 (12 new: both phones, offline order, forged and back-dated requests, old app in between, midnight,
daily copies, streaks), JVM 190, lint 0 errors / 25 warnings. Browser preview at phone size: all dialogs and buttons.
Two emulators (API 33, owner/pup through test relay 2.9.10, real clock): of three tasks due 11:31 only the one without
a request was missed (118 -> 113 points on both); forgiven as done -> 128 on both; late "no" moved the missed notice to
one hour after it; the 10-minute pause's missed notice came at 11:42 with the app killed; a whole routine paused until a
day showed on the pup's phone. Not seen on a device: the 24 h list expiry (tested in Node) and Samsung phones.

## 101. v2.21.1: GPX picker opens where the GPX files are (2026-12-13)
**Asked for:** both GPX buttons opened "some random folder" (Android's Recent or last used place). `openGpx` now passes
`EXTRA_INITIAL_URI` (API 26+): the folder of the last picked GPX, first time Downloads. `GpxFolder.of` (pure,
`GpxFolderTest`) gets the folder from the picked document's id; prefs `pup_files` / `gpx_folder`, phone-only. Files picked
through "Recent"/"Downloads" have ids without a path (`msf:…`): then Downloads itself. Cloud providers: the old folder stays. The
task form also got a list of My routes (`#route-mine`), since "where the routes are saved" can mean those.
**Verified:** emulator API 33: opens in Download first; after picking in Documents/Walks the task form's import opens
there; picked from Recent -> Download; a deleted folder falls back to Recent. JVM 192, Node 167, lint 0 errors.
Not checked on Samsung's picker.

## 102. v2.22.0: the walking view (2026-12-13)
**Asked for:** the static north-up map made it hard to tell which way to go; wanted something like Google Maps' tilted
navigation that moves and turns with the person, for following and for making a route. Mockups were shown and approved
(fixed tilt, a toggle to the whole map, "Left in 50 m" signs), with a free hand for what makes it easier to use.

**Design:**
- `walkview.js`: a canvas, about 30 frames/s, skipped when nothing moved. Eye behind and above the walker; grid fixed to the
  ground; ribbons for path / walked / detour; three cameras (route, off the route, recording). Colours from the look's
  variables (`--walk-off` is new). Long routes: only the parts within sight are drawn (`runsNear`, again every 25 m).
- core.js, all tested: `routeLine` (a point every 3 m, corners rounded by a 6 m mean, so metres along it match
  `analyzeWalk`'s new `s`), `routeTurns` (a bend = 30 degrees or more for real; jogs round something are dropped; gentle curves
  told at their beginning), `nextTurn`, `viewSpot` (within about 12 m of the route the walker is drawn on it; off it,
  exactly where GPS says), `walkCourse`, `walkHeading` (compass turns the view at once; after 10 s of going straight the real
  direction slowly corrects the compass; no compass: the direction walked), `signDist`.
- `Heading.java`: rotation vector (fallbacks: geomagnetic, accelerometer + magnetometer), true north from Android's
  built-in model, works flat, tilted, upright and with the screen sideways. Polled through `heading()`; off 3 s after the last
  question, and nothing while the app isn't in front. `keepScreenOn` only while the walking view shows.
- Extras: spoken bends and finish from `WalkService` (`RouteGuide.Turns`; the app sends `turns` with `walkStart`); the way to
  the start; feet and miles (`pup_units`, else the phone's region; only display, synced data stays metric); a figure-8
  hint when the compass says it's unreliable for 6 s while standing still (at most every 3 minutes).
- Nothing synced changed: partners on older versions aren't affected.

**Verified:** Node 173 (6 new), JVM 199 (7 new), lint 0 errors / 24 warnings. Browser preview with a pretend walk: following,
bends, off the route, start elsewhere, finish, recording, Soft light. Emulator API 33: the real (virtual) compass
sensor; a 370 m walk with a compass 30 degrees off (straight again after about 30 s); bends and finish spoken at the right
places, also with the app in the background; a detour; sideways screen; result screen; the release build too.
**Not verified:** a Samsung phone, a real compass outdoors (noise, metal, cases), battery use, hearing the voice.

## 103. v2.23.0: the GPX files on the phone, listed in the app (2026-12-13)
**Asked for:** the GPX buttons shouldn't open a file manager; list all GPX files on the phone in a scrollable list, each route
collapsible. (The owner also confirmed 2.22's walking view turns smoothly on their Samsung, no jitter.)

**Design:** Android hides other apps' files unless the person switches on "All files access" (MANAGE_EXTERNAL_STORAGE, API
30+; READ_EXTERNAL_STORAGE with `requestLegacyExternalStorage` before that). There is no smaller permission for non-media
files, and a folder grant can't cover Downloads, so that is what the button asks for, after explaining (`openGpxList`).
Refused: pick one file the old way (`openGpx`, kept only for this). `GpxFiles.find` walks the phone and SD card on a worker
thread (skips hidden folders, other apps' private folders and kinds of files that can't be folders; 500 newest, 25 s at
most); `titleIn` takes the route's own `<name>`, not the author's or a marked place's. Events `gpxAccess`, `gpxFiles`; ids are
scan-index, so the page can't ask for any other path. UI: `#gpx-dialog`, `<details class="gpx-item">`, a file is only
read and drawn when opened. Also: tall, narrow routes get room at the sides, so "N" no longer sits on the finish.

**Verified:** Node 173, JVM 203 (4 new), lint 0 errors / 24 warnings. Browser preview: list, long names, a file without a
route, refused, empty, both targets. Emulator API 33 with 5,500 other files: 3 files found in 0.1 s, refused and allowed
through Android's real page, open and fold by touch, used in a task, other ids and paths refused. API 35: the release build,
from the question to the opened route. **Not verified:** a Samsung phone, an SD card, Android 10 and older (no such emulator).

## 104. v2.23.1: the tour shows every page (2026-12-13)
**Asked for (with screenshots from the owner's Samsung):** the ring round the tab is off; explain why Live notifications and the
relay matter (no third-party servers); touch on every page, above all the Tracker and routes.

**Why the ring was off:** near the edge of the screen its left side was pushed in but its width wasn't (Tasks, More), the bottom
was cut the same way, and the dark veil was painted over the ring. Now the gap is the same on all four sides and shrinks near an edge.

**Design:** `#tour` is an SVG veil with a mask of two holes (the part of the page, its tab) and two rings. `TOUR` steps: `tab` opens
the page, `el`/`from` the part that lights up, `art` a picture when there's nothing to point at (relay card before pairing), `only`
leaves a step out (people row with one partner). The page scrolls so the part is at the top (below the sticky people row); the words sit
above the bottom bar, so Next stays put. `placeTour` measures again after 80/300/700 ms. While touring: no page slide-in, More
stays open on its step, room below the page to scroll. The phone's Back goes a step back. The end is a checklist (`tourTodoHtml`).
Existing users aren't shown the tour again by themselves.

**Verified:** Node 173, JVM 203, lint 0 errors / 24 warnings. Browser preview: 0, 1 and 3 partners, 320x568 and 360x780. Emulator API 33: all
steps on a paired phone, real taps, Back, taps on the page behind do nothing, a true first start through to pairing and Android's
notification question, text at 130%. **Not verified:** a Samsung phone; light backgrounds.

## 105. v2.23.2: walking with the phone in a pocket (2026-12-13)
**Asked for:** could anything stop a recording with the screen off and music on? Of what was found, the owner chose: keep the phone
awake and warn about battery limits, and lower the music for spoken directions. App sounds stay on media volume (moving them to
notification volume was offered; "just 2 and 3 for now"; it would also silence the clicker on a muted phone).

**Design:**
- `WalkService.stayAwake`: partial wake lock, released in `quiet()` (every way a walk ends), 4 h 2 min at most.
- `WalkService.power` -> `walkPower()`: battery restricted / optimized / free, power saving on, and whether it stops GPS with the
  screen off (Android 9+ says so). `walkPowerWarnings` (core.js, tested): what stops it for sure is said every time, what only might
  ("optimized" is the normal setting) once; told again after the phone stopped a walk. Asked in `startWalkNative` after location
  permission and GPS are fine, so tasks, recordings and My routes all get it; a pause or a closed dialog meanwhile = no start.
- `Speaker`: audio focus GAIN_TRANSIENT_MAY_DUCK, navigation speech only. Given back when the newest text ends, on stop, on error,
  and after 20 s in case the speech engine never answers.
- Nothing synced changed; partners on older versions aren't affected.

**Verified:** Node 174 (1 new), JVM 203, lint 0 errors / 24 warnings. Emulator API 33: recording with the screen off, unplugged and in
forced deep Doze: 58 fixes, longest gap 2.0 s, lock released at the end. "Restricted" really ends it about a minute after leaving
the app (kept, and warned about again). Each warning, its settings page, Not now, Start anyway. Another app playing music: for all
5 spoken directions Android ducked it at once and undid it after the voice; stopping mid-sentence too. Walk tasks' Start button in
the browser preview. The release build: warning, start, wake lock.
**Not verified:** a Samsung phone (its own battery lists can't be read by apps), hearing it, real music apps, Android 8 and older.

## 106. v2.23.3: "late" for a step nobody can see (2026-12-14)
**Reported by the owner:** the app said something from their owner was waiting, but Tasks had nothing new. They suspected a
yellow check-in; their backup showed the real cause.

**Cause:** a routine step asked to be paused just before its deadline, answered the next day. Waiting for the answer it was excused,
so it was neither done nor missed. The checklist only shows today's steps and Missed only missed ones, so it was nowhere, while
`attention` counted every undone step with a past deadline as late, for good. The same happened to a step excused by a yellow, red
or pause, and to any undone step without a missed-tasks agreement.

**Fix (core.js):** `stepOnBoard` = the same rule as the checklist (its day is today and the routine runs today); `attention` counts a
routine step as late only then. `activeNoticeIds` no longer keeps reminders of past routine days in the shade. One-off tasks are
unchanged: they stay on the list, so they stay late. No stored data, points or sync changed; a partner's version doesn't matter.

**Verified:** Node 175 (1 new, fails on 2.23.2), JVM 203, lint 0 errors / 24 warnings. The owner's backup: 1 hidden late before, 0 after.
Browser preview, 2.23.2 next to 2.23.3 with the same leftovers: 4 late against 2, both of which are listed. Emulator API 33 (debug
build): update in place, yesterday's routine reminder leaves the shade, every late item counted is on the page.
**Not verified:** a Samsung phone.

## 107. v2.24.0: switches follow the owner-and-pup rules (2026-12-14)
**Asked for (with a backup):** in "we both lead" tasks and everything else should follow the same rules as Dom/sub: only the taskee
does the task, tasks open on their set date, and so on.

**What was different:** "equal" mode was treated like being on your own: tasks had no `assignee`, so either person could tick,
edit, pause or delete anything and the points went to whoever ticked; rewards were redeemed without asking; anyone marked goal
stages for themselves; missed tasks, forgiving, deductions and yellow decisions did nothing; self-clicks were free. The
"opens on a day" rules (`notBefore`, a repeat's next copy) already applied to everyone.

**Design (core.js):** each task (`assignee`), routine, goal and reward (`for`) is for one person; the other one leads it.
`doerOf` (owner-pup: always the pup; solo: you; equal: assignee/for, a routine step its routine's, else the other one of
createdBy/updatedBy), `leadOf`, `canLead`, `rewardFor` ("" = either, for rewards from before), `canEditReward`, `forOther`.
Every owner-only action checks `canLead` per item (update/delete/pause/delay task, routine save/delete/pause/step pause,
goal save/delete/mark/undo, `applyTaskChange`, forgive, skip proof); `missTarget`, `routinePerson`, `canHandIn`, `tickLocks`,
`completeTask`'s `for`, `markStage` go by `doerOf`. Requests: only about your own tasks/routines/rewards. `redeemReward` asks
whenever paired. `canDeduct`, `canSelfClick` (needs a price), `summary` (own open/today), `taskSide` (mine/theirs/shared),
reminders (`forOther`), alerts (new task/routine/goal, finished routine, self-click) follow.
`settleDoers` (load, every save, `applyMerge`) settles things from before without new timestamps: last person a completion was
for (task, series, routine, goal stage), else the other one of the setter; owner-pup: undone tasks assigned to the owner go to
the pup (switches who later pair as owner/pup). `keepDoer` writes it down before `updatedBy` changes.
**Consent:** `switchReady`: a missed or deduction agreement only counts as switches once both consents are from `SWITCH_SINCE`
(2026-12-15 UTC) on, since it had no effect when agreed; the card says so with **Agree again**. Missed only counts tasks due after.
**Sync:** payload `data.rules: 1`. `newerFor(key)` keeps `assignee`/`for` when an older app's copy drops it and settles a tie the
same way on both phones. `pupSide` for equal returns `{ both: true }` only once `partner.rulesAt` is set (their app was seen to
send `rules`): then their versions of tasks they do are ignored (except routine steps and repeats, as for a pup), who a task is
for never changes, and ledger entries for themselves are checked like a pup's (no forgive, completions only of their own tasks
at the task's points, bonuses only streak bonuses of their own routines and refunds). Entries for the other person (what they
lead) are taken. Until then an older partner is trusted as before, so the phones never disagree.
**UI (app.js):** with switches, Tasks splits like several partners ("Yours to do" + "<name>'s tasks" with ＋ Task for), chips
from/for also with one partner, buttons by `leads(item)`, dialogs "Add a … for <name>", rewards "For you / For <name> / For
either of you" with Ask for it, the agreement hints for switches, Deduct for switches, the role text. Left as before: restoring a
backup into a switch relationship (blocked only for a pup; blocking both would leave nobody able to restore).

**Verified:** Node 185 (10 new: both directions, proof, opens later, missed/forgive/yellow, old agreements, rewards/goals/routines,
settling older data on both phones and against an older app's copy, a tampered phone's tasks/points/forgive/goal stage/assignee
refused, an older partner still trusted, switches who become owner/pup), JVM 203, lint 0 errors / 24 warnings. The owner's backup:
points unchanged in all three relationships, the switch partner's task settled as theirs, nothing late. Browser preview with that
backup: every page, dialogs, tick for them, ask for a reward, deduct, mark a stage, agreement hints. Emulators API 33 A + B (equal,
both with real older data): A on 2.24.0 with B on 2.23.0 (B's tick arrives as before), then both on 2.24.0: both settle the same
owners, no edit/delete for B on A's task, ask to pause → approve → moved on B, reward ask → approve, missed (−5 for B, once), forgive
as done, goal stages only by A, countdown notifications only on B's phone, release build starts with the data. Emulators put back.
**Not verified:** a Samsung phone; a real relay between versions (no relay code changed); photo/voice hand-in on the emulators.

## 108. v2.24.1: pausing a step goal didn't pause the count (2026-12-16)
**Reported by the owner:** their pup had a 3,000-step task with counting on, asked to pause it, the owner approved, and the
count kept going.

**Cause:** pausing a task only moves its deadline (`delayDue`: `dueFrom` + new `dueSetAt`) or locks it until a day
(`moveTaskTo`: `notBefore`). The counting session lives in the phone (`StepCounter`, prefs `pup_steps`) and only stopped
for the person's own pause or red, and then threw the count away.

**Fix:**
- core.js `stepsShouldPause(state, t, session, now)`: the task can't be done now (`opensAt`), or was paused for some hours after
  the count began or went on (`dueFrom` and `dueSetAt` > max(startedAt, resumedAt)). An ordinary edit that moves the
  deadline isn't a pause. `stepsGoOnError`: not before the day it opens, not while the person is paused.
  `stepsPausedSince`: the person's `pausedAt`, else the task's `dueSetAt`, never before the count began or went on.
- `StepCounter`: `pauseSession(at)` freezes `seen` at the count when the pause was made, from a short list of readings
  (`hist`, at most 30, at least 20 s apart, newest always current; `countAt`). Needed because the chip is only read while
  the app is open: a pause arriving while it was closed would otherwise freeze at a reading taken after the break.
  `resumeSession` carries the kept steps; start and resume wait for a reading newer than themselves (`freshEnough`), so
  steps the chip counted while nobody read it aren't added. Paused sessions return `paused`, `pausedAt`, `resumedAt`.
- app.js: `stopStepsIfPaused` pauses (person paused/red too, which used to discard the count) and says so; a gone task
  still ends the count. The steps dialog: kept count, why, Stop counting / Save the count / ▶️ Go on counting (grey with
  the reason while it can't go on). Task chip "⏸️ Paused at N".
Nothing synced changed; only the counting phone needs 2.24.1.

**Verified:** Node 187 (2 new), JVM 207 (3 new), lint 0 errors / 24 warnings. Emulators API 33 (A leads, B counts, through a
test relay, `files/test-steps`): pause for an hour → B paused at once with the steps so far, later steps not added; Go on
counting carries on; pause until a day → paused, Go on grey; with B's app in the background during the pause and 600
steps taken in the break: kept 400 (the count when the pause was made); B pausing everything pauses (kept) instead of
clearing. Release build starts with existing data. Emulators restored.
**Not verified:** a real step chip (Samsung), and a pause that reaches an open app more than ~10 minutes after it was made
while walking (the oldest kept reading is used then).

## 109. Relay 2.9.11: the relay also answers on port 443 (2026-12-16)
**Asked:** the owner read an outside guide on mobile-data connections (IPv6 racing, Tailscale/WireGuard, port 443,
adaptive keepalives, network callbacks, small UDP packets, resumable photos, Eco mode, diagnostics). Checked against the
code: nearly all of it was already there (network callback since 2.5.8, per-network ping learning 2.15, IPv4/IPv6 per
network 2.18, web way on 443 since 2.8, UDP MSS 1100, jittered backoff, slot back-off, deflated letters, Connection
diary). Tailscale: a third party (accounts, their coordination servers and DERP relays) and an always-on VPN; own
WireGuard needs ~25 s keepalives on mobile, far more wake-ups than the TCP line's learned 8–25 min. Not taken. The one
gap: the web-on-443 way only works if the router passes outside 443 to the relay.

**Found:** the owner forwarded TCP 443 in their router's app, which only takes one port number, so it goes to this PC's
port 443, where nothing listened (public:443 timed out; public:48400 answered). The firewall rule also allowed TCP
48400 only.

**Fix (relay 2.9.11, no app change):**
- `PupRelay.alsoListen(bind)`: a second ServerSocket with its own accept thread into the same relay (same limits, keys,
  mailbox, lines); returns false, changing nothing, when the port is taken. `extraPorts()`; `close()` closes them.
  Script relay: `--also-port 443` (opt-in).
- `RelayApp.startRelay`: also listens on 443 when its port isn't 443 (`web443`); logs "also on port 443" or that another
  program has it. The firewall rule covers `firewallPorts()` (48400,443); `checkFirewall` says `ports` when an allow rule
  lacks 443 (and isn't Any), and the window then asks to Allow (one Windows prompt, done by the owner).
- `publish-update.ps1 -RelayOnly`: a relay update without a new app: uploads the new PupRelay jar/zip to the published
  release, replaces the signed relay-latest.txt(.sig), removes the old relay files.

**Verified:** JVM 209 (2 new in `WebRelayTest`: a blocked phone gets in through the extra port as web traffic, the plain
page answers there and the port closes with the relay; a taken port is skipped). A test copy of RelayApp (compiled
classes, `--port 48401`, own data folder) bound 443: public IPv4:443 answered plain and TLS (200) through the router,
IPv6:443 too, so the owner's forward works. The script relay with `--also-port 48402` answered on both. The
firewall check (read-only) against the real rule: 48400 → ok, 48400+443 → not ok.
**Owner must:** after the relay updates itself, open PupRelay from the tray, click Allow next to Windows firewall, and
Yes on the Windows prompt. Until then 443 is blocked by the firewall (48400 works as before).

## 110. v2.24.2: IPv6 to the relay no longer written off for 12 hours (2026-12-16)
**Reported by the owner:** the Connection diary on their Samsung, at home on Wi-Fi: "Relay: connected over IPv4, pings
every 4 min. IPv6 on this network: couldn't connect lately", although it had shown both working before.

**Cause:** one failed IPv6 try (RelayLine `kindFailed`) marked IPv6 unreachable on that network for 12 h
(`NetMemory.UNREACHABLE_KEEP_MS`). A single bad moment is enough: the relay restarting (IPv6 gets 4 s, the IPv4 try
that follows waits up to 8 s and can land after the relay is back, which marks IPv6 as the failure; the owner's relay
restarted twice that evening), or a phone that has just joined Wi-Fi and has its IPv4 address before its IPv6 one.
At home IPv4 goes out through the router and back in (hairpin NAT), which forgets quiet connections: pings every 4
min. IPv6 goes straight to the PC on the same network, so longer pings are likely. The relay side was fine: its
lasting IPv6 address (DHCPv6) hasn't changed since 2026-12-14, the firewall allows it, it answers.

**Fix (phone only):** `NetMemory` keeps `failures` per (network, relay, kind) as a 9th saved field; a mark lasts
`UNREACHABLE_STEPS_MS` = 15 min, 1 h, 4 h, 12 h for 1, 2, 3, 4+ failures in a row; failing again while still marked
doesn't grow it; one success (`noteReachable`) clears both. Lines saved by 2.18-2.24.1 (8 fields) load as one failure.
Once a mark ends, the next ping (`otherKindIsBetter`) moves the line back, as before.

**Tests:** `RelayFamilyTest.anUnreachableMarkGrowsOnlyWhileItKeepsFailing`. New `No443` test helper: tests that expect
"nothing answers there" point the app's web-on-443 way at a closed port, because the PC's real relay (2.9.11) now
answers on 443 and answered for every refused address in RelayFamilyTest/RelayLinkTest (seen as failures).

**Verified:** JVM 210 (1 new), Node 187, lint 0 errors / 24 warnings. Emulator A (API 33, 2.24.2 debug, test relay on
48401 with `--also-at "10.0.2.2:48401,[fec0::2]:48401"`): the new 9-field memory is saved and read, the line runs over
IPv4 and then IPv6 (fec0::2), an injected IPv6 mark (failures 1) that expired doesn't move the line off IPv6 at the
next ping. Seen: right after the app starts the network isn't known yet, so the first connection ignores marks (as in
2.18). The emulator's NAT drops quiet connections within minutes, so the "marked → IPv4 → back at the next ping"
sequence wasn't caught there; it's covered by the JVM tests and 2.18's switching tests. A's netmem and relay setting
were put back.
**Not verified:** the owner's Samsung at home (PHONE_TESTING 4zzn).

## 111. v2.24.3: proof photos sent to one partner were deleted by the others' (2026-12-16)
**Reported by the owner:** a photo hand-in, approved by their owner 14 h later without seeing it. Both phones
said "Photo 1 not here yet"; the owner's said "Couldn't reach <name>'s phone. Both phones need to be on the same
Wi-Fi…" while both were on the same Wi-Fi, and the pup's own phone said "Couldn't reach You's phone".

**Cause:** `pruneProofMedia` (app start) built its keep list with `C.proofKeepIds(state, …)`, i.e. only the relationship
open on screen, but every relationship's files share one folder (`files/proof`), and `ProofFiles.prune` deletes
anything not kept that is older than 6 h. The owner has three partners, so photos handed in to one partner went the
first time the app started more than 6 h later with another partner open. The owner's phone only fetches a photo when
the hand-in is opened, so by then there was nothing to fetch. The fetch did reach the pup's phone (`mediaReady` ok:
true, missing: [id]), but the page treated every miss as "couldn't reach".

**Fix:** core.js `proofKeepIdsAll(states, now)`; `pruneProofMedia` keeps the files of `allRels()` (+ `book.solo`), and
doesn't prune in the widget runner (`headless`) or after a load problem (`startupNotice`: the saved data may be
incomplete). Review text: `mediaFetch.gone` = ids the partner's phone answered for without having them ("<name>'s phone
doesn't have it any more", placeholder "not kept any more", no 15 s retries for those); cleared when asked again. A
person's own hand-in missing here: "It isn't on this phone any more. Asking <partner>'s phone for a copy…" / "…or
<partner>'s any more" (the partner may still have a copy, which then comes back). "Couldn't reach" no longer mentions
the same Wi-Fi (the fetch also goes through the relay). The lost photo can't be brought back (deleted on the pup's
phone, never fetched by the owner's).

**Tests:** core.test.js proof test: `proofKeepIdsAll` keeps another relationship's files.

**Verified:** Node 187, JVM 210, lint 0 errors / 24 warnings. Emulators A+B (API 33, 2.24.3 debug, test relay 48401 with
the test key): a photo hand-in made by putting a JPEG in A's `files/proof` and feeding `proofPhoto` to the open hand-in
dialog; aged to 7 h with an old unreferenced file beside it, app restarted: the hand-in's photo stayed, the other went.
B opened the review: the photo came through the relay. Deleted on both: B said "Pup's phone doesn't have it any more";
A (its own) said "It isn't on this phone or Wren's any more". Only B had it: A got the copy back. A's app closed:
B said "Getting it from Pup's phone…" and the photo came as soon as A was opened (found and fixed on the way: B kept
"doesn't have it" from an earlier answer; a new request now clears it). Test task removed, relays put back.
**Not verified:** a phone with several real relationships (emulators have one each; the rule is Node-tested and the
wiring is `allRels()`), the 15-minute give-up text, Samsung.

## 112. v2.24.4: pages fold up when left; the Live notification comes back when swiped (2026-12-17)
**Asked by the owner:** unfolded things should fold when you go to another tab; the "Live notifications are on"
notification could be swiped away on their Samsung, after which Live seemed off although the app said on (they had to
switch it off and on), so it shouldn't be swipeable; other notifications stay swipeable.

**Folding (app.js `foldAway(viewId)`, called by `selectTab` when the tab changes):** closes every open `<details>` on
the page left, except, while a pairing is under way (same test as the partner list's `busy`), `#add-partner`,
`#join-box`, `#pair-trace`. Person groups and reward shelves aren't closed directly (their toggle listeners would
remember that as the person's choice): `openGroups`/`closedGroups` and `openShops`/`closedShops` are cleared and the page
drawn again, so they start as they normally do (open with one or two people, folded with more). Routine folds: "o:<day>"
entries (opened after all done) are dropped, so done routines fold again; "c" (folded by hand) stays. Also hides
"Not syncing?" boxes (`helpOpen` cleared), `#relay-guide` and `#diary-box`. Chat extras (inputs) are left alone.

**Live notification:** since Android 14 even an ongoing foreground-service notification can be swiped away (only call,
media and device-policy notifications can't). The service keeps running, but the notification is gone. Now it has a
delete intent to `LiveDismissReceiver` (new, not exported), which calls `LiveService.showAgain`: post it again at once
when the service runs and Live (or a pairing) is still wanted; otherwise `sync` (start it if it should run, which Android
may refuse from the background, as before). Turning Live off stops the service; Android doesn't send the delete intent
then, so it stays gone.

**Verified:** Node 187, JVM 210, lint 0 errors / 24 warnings. PupTest35 (API 35, paired, debug 2.24.4): Live on, swiped
the notification in the shade: events log `notification_canceled … reason 2` (user) then `notification_enqueue` 6 ms
later, notification still listed; Live off: gone, and stays gone. PupTest33 A (API 33): Done section opened, to Rewards
and back: folded; connection diary + "Not syncing?" opened, to Tasks and back: both closed; the person group folded by
hand opened again after leaving (one partner: starts open). No console errors. Live left off on PupTest35.
**Not verified:** Samsung (One UI 6+), three partners' groups and reward shelves (emulators have one partner each).

## 113. v2.24.5: everything folds when a page is left (2026-12-17)
**Reported by the owner** (screenshots, three partners): after 2.24.4 the two "Their tasks" groups and
routines with steps still to do stayed open.

**Cause:** 2.24.4 put things back to how they start, and they start open: person groups and reward shelves with two or
fewer people, routines not yet all done.

**Change:** groups and shelves start folded from two people on (`groups.length === 1` / `shops === 1` instead of `<= 2`);
`foldAway` marks every routine on the page left as folded (`routineFolds[key] = "c"`), done or not; "Show all" lists go
back to short (`checkinAll` on Check-in, `peopleAll` in the people bar at the top). Audit of everything that can unfold:
all `<details>` (Done, Missed, Recent check-ins, person groups, shelves, letters "What you wrote", partner list pairing
boxes, GPX list in its dialog), routines, "Not syncing?", relay set-up, connection diary, the More menu (closed by
`selectTab` already), the two "Show all" lists. Left alone: chat ＋ extras (inside the chat dialog, a form), form
options in dialogs.

**Verified:** Node 187, JVM 210, lint 0 errors / 24 warnings. PupTest33 A (API 33, debug 2.24.5): two open routines,
Done opened, to Rewards and back: routines and Done folded; one opened again by tap, to Check-in and back: folded; the
Check-in page's sections opened, left: closed; the one-partner group stays open. A's `pup_routine_folds` put back to {}.
**Not verified:** two or more groups/shelves and "Show all" lists (emulators have one partner), Samsung.

## 114. v2.24.6: a phone never asks itself for its partner's things (2026-12-17)
**Reported by the owner** (screenshot): a voice hand-in from a partner, opened a minute after it was handed in, said
"Recording not kept any more" and "<partner>'s phone doesn't have it any more"; that partner's older hand-ins still played.

**Cause:** `LanSync` remembers each partner's last Wi-Fi address (`peerHost`) and tries it first for syncs, proof files
and location questions. When the network later gives this phone that same address, the request goes to this phone's own
server, which has the pair key too (`SyncProtocol.open` tries every partner's key), so it answers: no such file
(`mediaReady` ok + missing, shown since 2.24.3 as "doesn't have it any more"), a "sync" that never left the phone, or its
own location as the partner's. Reproduced on PupTest33b (2.24.3): file only on A, B's `peerHost` for A set to B's own
wlan address, `fetchMedia` → `{ok:true, missing:[id]}` at once.

**Change:** `lanAddress(host)` = `parseAllowedHost` but null when the address is one of `localAddresses()`; used for
syncs, proof files and location (the three `peerHost` reads). An incoming Wi-Fi sync no longer stores the sender's
address when it is one of ours. Discovery already skipped our own addresses. Only the asking phone needs the update.

**Verified:** Node 187, JVM 210, lint 0 errors / 24 warnings. Emulators (API 33, debug 2.24.6), private test relay on
48401: the same setup on B with the fix → B skipped its own address and got the file from A through the relay (~50 s,
`{ok:true, got:[id]}`); the same the other way on A. Test files deleted, `peerHost`s and relay settings put back.
**Not verified:** Samsung, and that this is what happened on the owner's phone (no logs from it); the reviewer seeing
"Getting it…" until the partner's phone is reachable is the expected result now.

## 115. v2.24.7: proof files go through the relay with the hand-in (2.24.7, 2026-12-17)
**Asked by the owner** after §114: "shouldn't the recording be sent through the relay or held there until it's sent".

**Design:** on Hand in (not for hand-ins that complete by themselves), the page calls `sendProofFiles(partner, ids)`.
`LanSync` keeps a queue (prefs `pup_sync` `filesOut`, at most 60, a week each) and, on its own thread (`fileWork`, so
incoming letters aren't held up), posts each file as a kept letter of kind `Mailbox.FILE` ('F') whenever a line to that
partner's relay is up (also when a line connects later). Payload `PUPFILE1\n<id>\n<base64>` (`Mailbox.fileLetter` /
`readFileLetter`: strict base64, `ProofFiles.looksRight` on the bytes). Slots 3..9 in turn per partner (`fileSlot`): the
relay keeps one letter per slot, so an eighth file before the first was collected replaces it and that one is fetched
from the phone as before. A 6 MB recording fits a letter (test). Receiving: handled before the sequence check (a file is
the same whenever it comes), never replaces a file already there (proof stays as it came), at most 400 files in the
folder; event `mediaArrived` redraws an open review. Older apps ack and drop unknown kept letters (they keep only SYNC
and REPLY), so nothing changes for them; the relay needed no change (slots 0..9, 9 MB letters, 30 days).

**Verified:** Node 187, JVM 212 (2 new in `RelayLineTest`: file letters round-trip and refuse damage, a 6 MB recording
kept for an offline phone), lint 0 errors / 24 warnings. Emulators (API 33, debug 2.24.7) on a private test relay: B
offline, A handed in a recording (relay log "slot 3: nobody there, kept"), A force-stopped, B opened: file arrived
byte-identical (md5), review showed the player. B on the published 2.24.6: a file letter was handed over, acked and
dropped (no kept files left at the relay), no crash, sync went on. Test task deleted, files removed, relays set back.
**Not verified:** Samsung, real photos/recordings over mobile data, the week-long wait for a line.

## 116. v2.25.0: pictures, GIFs, stickers and voice messages in chats (2026-12-17)
**Asked by the owner** (a friend's idea): GIFs, pictures and recordings in the messenger, using the phone's own
keyboard; "there is already a setting for how long messages are kept so it can use the same logic".

**Design:**
- A message may carry `file: { id, kind: photo|gif|sticker|voice, ms? }` (`cleanFile`: the id prefix must match the
  kind). With no words, the label ("📷 Photo", "GIF", "Sticker", "🎙️ Voice message") is the text and `fileOnly: true`, so an
  older app (it drops unknown fields) still shows something and its validation (text required) passes. Unsend drops the
  file from the record. Older partners send back copies without `file`; our own record wins the tie (`newer`).
- Files: `ph-` (JPEG), `au-` (recording), new `im-` (GIF, or a keyboard's PNG/WebP sticker, as it came; up to 6 MB,
  `ProofFiles.imageType` sniffs the type, `mediaUrl` uses it). Camera and gallery pictures (and keyboard JPEGs) go
  through `PhotoCrop.toProofJpeg`, so EXIF/location never travels. Gallery uses the system photo picker.
- Keyboard: `KeyboardWebView` overrides `onCreateInputConnection` and sets `EditorInfo.contentMimeTypes` only while the
  page says the chat box has focus (`chatTyping`, with `imm.restartInput`), wrapping the connection so
  `commitContent` reads the content URI (with the keyboard's read grant) on a thread → "chatImage" { id, kind }.
- Delivery: the same as proof since 2.24.7 (sealed `Mailbox.FILE` letters, `sendProofFiles`, fetch as fallback).
  app.js `sendChatFiles` (debounced, after saves, relays and arrivals; `pup_chat_files_sent` remembers what went):
  my files to each partner I wrote to, and as a group's hub, members' files to the other members. Missing files are
  fetched from the relationship the message came through (`askForChatFiles`, once a minute per file).
- Consent: `settings.noMediaFrom` = partners who may not send me files. Settings are copied to every relationship
  (`shareProfile`), so it's a list, changed in all of them (`setTakeMedia(states, partner, on)`); each relationship
  tells only its own partner (`members[me].noMedia`), and the list itself never travels. Off: words still come,
  files aren't shown, fetched or kept, and the partner's buttons are grey. Groups: the sender's phone doesn't refuse.
- Keeping: `chatFileIds` (messages shown here, within "Keep for" = `notesKeep`, mine always, others' only when taken)
  joins the proof keep list in `pruneMedia`. Up to 1000 files in the folder.
- Chat screen: 📎 opens Camera / Photo / Voice, the keyboard hint and the switch; a chosen file shows before sending;
  pictures open full size (`#photo-viewer`); a redraw keeps playing audio and loaded pictures (`data-media-key`).

**Verified:** Node 189 (2 new: files, labels, kinds, switch and privacy of the list, keeping, unsend, older partner,
backup; a group sticker through the hub), JVM 212 (picture types, file letters for GIF/PNG/WebP/JPEG), lint 0 errors /
24 warnings. Emulators (API 33, debug 2.25.0) on a private test relay: gallery picture (a PNG → fresh JPEG) sent and
shown on B; voice recorded on A (real mic), sent while B was closed, A then stopped, B opened: file byte-identical,
plays (0:05); Gboard showed GIF/sticker buttons in the chat box (`dumpsys input_method`: contentMimeTypes set only
there), a real Gboard GIF arrived as `im-` and played on B (md5 equal); switch off on B: "not shown" on B, A's
buttons grey, a keyboard GIF refused; B on the published 2.24.7: words shown, file letter dropped, no crash, sync went on.
Test messages unsent, files removed, relays set back. **Not verified:** Samsung Keyboard (the owner's phones), camera
photos (emulator camera not used), group chats with files on phones (one partner per emulator), stickers from a keyboard.
