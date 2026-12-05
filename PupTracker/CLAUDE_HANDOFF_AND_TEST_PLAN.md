# Pup Tracker — Claude Project Handoff & Test Plan

**Document purpose:** Give Claude (or another developer) a complete, accurate handoff for continuing the Pup Tracker Android project, understanding its current implementation, identifying defects, and testing it without assuming features exist when they do not.

**Project snapshot:** v1.1 source project  
**Package/application ID:** `com.puptracker.app`  
**Android namespace:** `com.puptracker.app`  
**Version:** `1.0.0` (`versionCode 1`)  
**Language mix:** Java (Android shell), HTML, CSS, vanilla JavaScript  
**Current architecture:** Native Android `WebView` wrapper around a local web app  
**Build status:** Android Studio project files exist; an APK has not yet been built or verified  
**Data model:** Local-only browser `localStorage`; no server or multi-device synchronization  
**Primary design direction:** Dark purple / pink puppy-themed routine tracker with playful, accessible, positive reinforcement

---

## 1. Project goals and product boundaries

Pup Tracker is a mobile-first routine and task tracker with a puppy-themed visual style. The intended product direction includes:

- A task organizer who can create and schedule tasks.
- A participant who can see tasks, complete them, and track progress.
- Due dates and reminders.
- Recurring tasks.
- Points and a customizable reward catalog.
- Puppy-themed visual customization, badges, sounds, and profile decorations.
- Eventually, separate accounts and secure synchronization between two Android devices.

The current codebase is only the first local prototype. Do not describe it as a completed shared service.

### Product safety and consent requirements

Keep the application focused on voluntary, mutually agreed routines, positive reinforcement, and ordinary accountability. Do not add coercive control, forced penalties, humiliation workflows, public shaming, sexualized content, or features designed to override a participant's ability to pause or withdraw. Both participants should be able to pause participation and renegotiate or remove tasks. Avoid features that expose private task or relationship information to third parties.

If a future shared version is built, include clear consent and privacy controls in the product design, not merely in documentation.

---

## 2. Repository structure

Current project layout:

```text
PupTrackerAndroid/
├── settings.gradle
├── build.gradle
├── gradle.properties
├── README.md
└── app/
    ├── build.gradle
    └── src/
        └── main/
            ├── AndroidManifest.xml
            ├── assets/
            │   ├── index.html
            │   ├── styles.css
            │   └── app.js
            ├── java/
            │   └── com/puptracker/app/
            │       ├── MainActivity.java
            │       ├── ReminderReceiver.java
            │       └── BootReceiver.java
            └── res/
                └── values/
                    └── styles.xml
```

There are no automated tests, backend files, database migrations, image assets, or Gradle wrapper scripts in the current project.

### File responsibilities

| File | Responsibility |
|---|---|
| `settings.gradle` | Configures plugin and dependency repositories; includes `:app`. |
| Root `build.gradle` | Declares Android Gradle Plugin version `8.7.3`. |
| `gradle.properties` | AndroidX and Gradle JVM settings. |
| `app/build.gradle` | Android application configuration, SDK levels, app ID and version. |
| `AndroidManifest.xml` | App declaration, activity, notification permission, and broadcast receivers. |
| `MainActivity.java` | Creates the WebView, enables JavaScript/local storage, loads bundled HTML, and exposes the JavaScript bridge. |
| `ReminderReceiver.java` | Builds and displays a local Android notification when an alarm fires. |
| `BootReceiver.java` | Declared for device boot, but currently empty; it does not restore alarms. |
| `assets/index.html` | App structure, tabs, task form, reward shelf, progress and settings views. |
| `assets/styles.css` | Responsive dark purple/pink UI styling. |
| `assets/app.js` | Task state, local persistence, rendering, recurring task creation, clicker, backup import/export, and bridge calls. |
| `res/values/styles.xml` | Native Android theme and system bar colors. |

---

## 3. Current build configuration

`app/build.gradle` currently uses:

- Android Gradle Plugin: `8.7.3`
- `compileSdk`: `35`
- `targetSdk`: `35`
- `minSdk`: `23`
- `applicationId`: `com.puptracker.app`
- `versionCode`: `1`
- `versionName`: `1.0.0`

There are no third-party Android dependencies.

### Build environment requirements

Use a current Android Studio installation compatible with Android Gradle Plugin 8.7.3, a compatible JDK (normally JDK 17 for this AGP generation), and Android SDK Platform 35.

The original development environment used to create the project did not have Android SDK, Gradle, `adb`, or `sdkmanager` installed. Therefore, APK compilation and device execution have not been verified.

### Build steps

1. Open the `PupTrackerAndroid` directory in Android Studio.
2. Allow Gradle sync to complete.
3. Install Android SDK Platform 35 if prompted.
4. Resolve any Gradle/JDK compatibility prompt using Android Studio's supported JDK.
5. Run **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
6. Confirm the debug APK appears at:

   `app/build/outputs/apk/debug/app-debug.apk`

7. Install on a physical Android device or emulator and perform the test plan below.

There is currently no Gradle wrapper (`gradlew`). Add one through Android Studio or a compatible Gradle installation if reproducible command-line builds are needed. Do not invent a wrapper distribution version without checking AGP compatibility.

---

## 4. Current functionality — what actually exists

### 4.1 Main dashboard

The UI includes four tabs:

- Tasks
- Rewards
- Progress
- Settings

The top dashboard displays a greeting, completed task count, total task count, and a progress bar.

### 4.2 Task creation

The task dialog currently supports:

- Task title (required, maximum 70 characters).
- Due date and time (`datetime-local`).
- Points (clamped in JavaScript to 0–100).
- Recurrence: none, daily, weekly.
- Optional note (maximum 180 characters).

New tasks are stored locally and rendered in due-date order.

### 4.3 Task editing and deletion

Tasks can be edited or deleted from the task list.

Deletion uses a browser confirmation dialog. Editing updates the task object and attempts to reschedule its reminder.

Potential issue to inspect: when an edited task's due time changes, the old Android alarm is not explicitly cancelled before a new alarm is scheduled. The same `PendingIntent` identity should normally update the existing alarm because the task ID is unchanged, but verify this on-device.

### 4.4 Completion and points

Checking a task as complete:

1. Sets `done = true`.
2. Adds its point value to the local earned-points total.
3. Plays a short synthesized clicker tone if enabled.
4. Cancels its pending reminder through the Android bridge.
5. Creates the next occurrence if the task is daily or weekly.
6. Saves local state and rerenders the UI.

Unchecking a completed task:

1. Sets `done = false`.
2. Subtracts its points, with a floor of zero.
3. Attempts to schedule its reminder again.
4. Saves and rerenders.

Important behavior to review: points are a single aggregate value, not a transaction ledger. If a user edits a completed task's point value, deletes a completed task, or imports unusual data, historical totals can become inconsistent. A robust future version should calculate points from immutable completion records rather than mutating one aggregate counter.

### 4.5 Recurrence

A completed daily task creates a new task one calendar day after the previous due date. A completed weekly task creates a new task seven calendar days after the previous due date.

The completed occurrence remains in the task list and the new occurrence is appended.

Recurrence is completion-driven. It does **not** automatically create a new task when a deadline passes. It also does not support monthly schedules, weekdays, custom intervals, end dates, or time-zone-aware recurrence rules.

Review daylight-saving transitions and local date handling. The current implementation uses JavaScript `Date` parsing and local date formatting, which needs explicit tests around DST boundaries.

### 4.6 Clicker

The clicker is generated using the Web Audio API. It is a short oscillator tone, not a packaged audio asset. It is optional in settings.

Test browser/WebView audio support and verify the tone is not excessively loud or startling. Consider adding volume and sound selection controls, with sound off by default if users prefer.

### 4.7 Android notifications

The JavaScript app calls the `AndroidBridge` interface:

- `requestNotifications()`
- `scheduleReminder(id, title, timeMillis)`
- `cancelReminder(id)`

`MainActivity` implements the bridge and schedules an `AlarmManager` alarm using `setAndAllowWhileIdle`. `ReminderReceiver` displays a notification in channel `pup_task_reminders`.

The app requests `POST_NOTIFICATIONS` permission on Android 13+.

Limitations and issues:

- Exact alarm delivery is not guaranteed; `setAndAllowWhileIdle` is inexact and subject to Android battery/background policies.
- The code does not check whether notifications are enabled before scheduling.
- Permission request and alarm scheduling can happen close together; test denial and later grant.
- The receiver's notification content uses the task title.
- `BootReceiver` is empty, so alarms are not restored after reboot.
- There is no notification action to complete or snooze a task.
- There is no dedicated reminder lead-time setting. The current alarm is scheduled for the due timestamp itself, not before the deadline, despite the UI label saying reminders are before deadlines. Fix the wording or implement configurable lead time.
- The manifest currently declares `RECEIVE_BOOT_COMPLETED`, but no restoration logic exists.
- Android 12+ exact alarm permission is not requested. Do not add exact-alarm access without evaluating whether exact timing is truly required and reviewing current Play policy requirements.

### 4.8 Local persistence

The app stores data using WebView `localStorage`:

- `pup_tasks`
- `pup_settings`
- `pup_points`

This means data belongs to the app's local WebView storage on one device. It is not shared, encrypted application-level storage, or a server backup.

### 4.9 Backup and restore

Settings supports:

- Exporting a JSON backup.
- Importing a JSON backup after confirmation.
- Resetting demo data.

Backup format identifier:

`pup-tracker-backup-v1`

Shape:

```json
{
  "format": "pup-tracker-backup-v1",
  "exportedAt": "ISO-8601 timestamp",
  "tasks": [],
  "settings": {},
  "earned": 0
}
```

The import code currently checks only the format string and that `tasks` is an array. It does not validate individual task objects, task ID uniqueness, due-date validity, point ranges, string lengths, settings types, or imported content. Add strict schema validation before treating backup import as robust.

---

## 5. Data model

Current task objects are approximately:

```json
{
  "id": 1733333333333,
  "title": "Morning routine",
  "due": "2026-12-04T08:00",
  "points": 10,
  "note": "Start the day gently.",
  "repeat": "daily",
  "done": false
}
```

Expected values:

- `id`: currently numeric timestamp-based ID.
- `title`: string.
- `due`: local datetime string in `YYYY-MM-DDTHH:mm` format.
- `points`: integer from 0 to 100 under normal UI creation.
- `note`: string.
- `repeat`: `none`, `daily`, or `weekly`.
- `done`: boolean.

Settings currently resemble:

```json
{
  "name": "Pup",
  "clicker": true,
  "notifications": true
}
```

Current state is intentionally small and should be migrated to a more formal schema before a backend is introduced.

---

## 6. Known defects, risks, and engineering tasks

Claude should verify and address these rather than assuming they are already fixed.

### Priority 0 — build and launch

- [ ] Run Gradle sync in Android Studio.
- [ ] Build a debug APK.
- [ ] Install and launch on an emulator.
- [ ] Install and launch on at least one physical Android device.
- [ ] Verify WebView loads `file:///android_asset/index.html`.
- [ ] Verify localStorage persists after force-stop and relaunch.
- [ ] Verify system back button behavior.
- [ ] Verify no runtime crashes or JavaScript console errors.

### Priority 1 — functional correctness

- [ ] Fix reminder label or implement a configurable reminder lead time.
- [ ] Ensure edited deadlines replace existing alarms correctly.
- [ ] Cancel alarms when tasks are deleted.
- [ ] Cancel/reschedule reminders correctly on import and reset.
- [ ] Decide how reminders behave when notification permission is denied.
- [ ] Handle task IDs robustly; avoid random timestamp collisions.
- [ ] Validate imported backup data.
- [ ] Ensure duplicate task completion events cannot award points twice.
- [ ] Decide how editing/deleting completed tasks affects points.
- [ ] Fix recurrence edge cases, especially completion after the due date.
- [ ] Verify recurring task generation cannot create duplicate next occurrences.
- [ ] Handle invalid or missing dates safely.
- [ ] Consider a proper completion history/ledger instead of aggregate points.
- [ ] Add accessible labels and keyboard/focus behavior to dialogs and controls.

### Priority 2 — Android reliability

- [ ] Implement boot restoration if alarms are expected to survive reboot.
- [ ] Test notification permission denial and re-enabling in Android settings.
- [ ] Test Android 12, 13, 14, and 15+ behavior where possible.
- [ ] Verify notification channel settings.
- [ ] Test Doze/battery optimization behavior.
- [ ] Verify alarm replacement semantics with `PendingIntent`.
- [ ] Ensure native bridge methods validate arguments and do not accept unsafe values.
- [ ] Review WebView settings and disable unnecessary capabilities.
- [ ] Add app icon, adaptive icon, splash screen, and proper release metadata.
- [ ] Add a Gradle wrapper for reproducible builds.

### Priority 3 — product and backend

- [ ] Design organizer and participant roles.
- [ ] Design secure invitation/pairing flow.
- [ ] Select a backend (evaluate Supabase and Firebase rather than committing blindly).
- [ ] Add authentication and account recovery.
- [ ] Define database schema and authorization policies.
- [ ] Add real-time task synchronization.
- [ ] Add shared completion history.
- [ ] Add conflict resolution for simultaneous edits.
- [ ] Add data export and account deletion.
- [ ] Add explicit pause/leave controls.
- [ ] Add user-configurable reward catalog and point costs.
- [ ] Add achievement badges and optional profile customization.
- [ ] Add recurring schedule options with timezone-aware rules.

---

## 7. Security and privacy requirements

These are required design constraints for any shared or production version:

1. Never put backend service-role keys, admin secrets, or privileged credentials in Android assets or JavaScript.
2. Use a trusted authentication provider and enforce authorization server-side.
3. Ensure a participant can only access groups they have explicitly joined.
4. Ensure organizer permissions do not allow access to unrelated user accounts.
5. Use invitation tokens that are random, single-use or expiring, and stored securely.
6. Do not expose task titles or notification content to third-party analytics.
7. Make notifications generic or configurable for lock-screen privacy.
8. Provide export and account deletion workflows.
9. Validate all data on the server; client-side checks are not security boundaries.
10. Keep a clear audit trail for task creation, edits, completion, and deletion in shared mode.
11. Make pause, leave-group, and revoke-invitation operations available and understandable.
12. Do not load arbitrary remote content inside the privileged WebView bridge. The current bridge should remain available only to bundled trusted app code.

---

## 8. Recommended testing strategy

Use three levels of testing.

### A. JavaScript unit tests

Refactor `app.js` so core logic can be tested independently of the DOM and Android bridge. Extract functions for:

- Task validation.
- Creating/updating/deleting tasks.
- Completing/reopening tasks.
- Point calculations.
- Recurrence calculations.
- Backup serialization and validation.
- Reminder scheduling decisions.

Suggested tools: Vitest or Jest. Do not add a framework until the project has a package manifest and a deliberate test setup.

### B. Android instrumentation/UI tests

Use AndroidX test and Espresso (or UI Automator) after setting up dependencies. Cover:

- App launches.
- Main tabs switch.
- Add task form opens and validates.
- Task can be added, edited, completed and deleted.
- Notification permission prompt appears on Android 13+.
- Local notification is delivered.
- State persists across app restart.
- Backup export/import works using Android's file picker once a native document flow is implemented.

### C. Manual device matrix

At minimum:

| Device/API | Test focus |
|---|---|
| Android 8 / API 26 | Notification channel and minimum supported runtime |
| Android 11 / API 30 | WebView, storage, notifications |
| Android 12 / API 31 | PendingIntent mutability and alarm behavior |
| Android 13 / API 33 | Runtime notification permission |
| Android 14 / API 34 | Background alarm and notification behavior |
| Android 15 / API 35 | Target SDK 35 behavior and edge-to-edge compatibility |

The declared minimum SDK is 23, so ideally include one API 23/24 test if those versions remain supported. The table above is a practical modern test matrix, not proof that all those versions have been tested.

---

## 9. Concrete acceptance test cases

Run these and record actual results, Android version, device/emulator, and build hash.

### UI and navigation

1. Launch app; verify dashboard appears without blank WebView.
2. Switch to Rewards, Progress, Settings, and back to Tasks.
3. Rotate device if orientation is supported; verify no content is lost.
4. Test small-screen layout and large font/display scaling.
5. Verify buttons and fields are reachable with TalkBack or keyboard navigation where applicable.

### Task CRUD

1. Add a task with title, due time, points, recurrence, and note.
2. Confirm it appears in chronological order.
3. Edit title and due time; confirm changes persist.
4. Delete task; confirm it disappears.
5. Try blank title; confirm it is rejected.
6. Try negative and excessive points; confirm they are clamped or rejected.
7. Try special characters and HTML-like strings in title/note; verify they render as text, not executable markup.
8. Relaunch app; verify task remains.

### Completion and points

1. Complete a 10-point task; confirm points increase by 10 once.
2. Toggle it back to incomplete; confirm points decrease once.
3. Rapidly toggle checkbox; verify no double award or inconsistent state.
4. Edit points on a completed task; inspect and document current behavior.
5. Delete a completed task; inspect and document current behavior.
6. Reset demo data; confirm tasks and points return to defaults.

### Recurrence

1. Complete a daily task; verify next occurrence is one day later.
2. Complete a weekly task; verify next occurrence is seven days later.
3. Verify the completed occurrence remains in history/list.
4. Verify new occurrence is incomplete.
5. Test due dates around month end, year end, and daylight-saving transitions.
6. Verify repeated completion creates exactly one next occurrence.

### Notifications

1. Grant notification permission; create a task due soon; verify notification.
2. Deny permission; create a task; verify app remains usable and does not crash.
3. Grant permission later; verify new reminders can be scheduled.
4. Edit due time; verify only the intended reminder fires.
5. Complete task; verify reminder is cancelled.
6. Delete task; verify reminder is cancelled.
7. Force-stop and relaunch; verify app data persists.
8. Reboot device; record whether reminder survives (current code is not expected to restore alarms).
9. Test Doze/battery saver and note timing accuracy.

### Backup/restore

1. Export a backup with several tasks and non-default settings.
2. Clear app data or use a second install.
3. Import backup; verify tasks, points, and settings.
4. Import malformed JSON; verify safe error handling and no partial corruption.
5. Import a structurally valid but invalid task list; current code may accept it, so use this to verify the new validator after implementing it.
6. Export again and compare semantic data.

### Privacy and consent UX

1. Verify pause/renegotiation messaging is visible and clear.
2. Verify the UI does not shame users for missed tasks.
3. Verify no task data is transmitted over the network in local-only mode.
4. Verify lock-screen notification privacy settings once added.
5. Verify participant can exit or unlink from a future shared group without needing organizer permission.

---

## 10. Suggested architecture for the next version

Do not rush into backend integration before stabilizing the local model and tests.

### Phase 1 — Stabilize local app

- Refactor JavaScript into modules or clearly separated services.
- Add schema validation and migrations for local data.
- Add a completion ledger.
- Fix notification scheduling, cancellation, and reboot restoration.
- Add automated tests.
- Build and test APK.

### Phase 2 — Shared accounts

Evaluate Supabase and Firebase against:

- Android SDK support.
- Authentication and recovery.
- Realtime synchronization.
- Row-level authorization / security rules.
- Data export and deletion.
- Operational cost and ease of maintenance.

Proposed logical entities:

- `users`
- `groups` or `partnerships`
- `group_members`
- `invitations`
- `tasks`
- `task_occurrences`
- `task_completions`
- `reward_catalog`
- `reward_redemptions`
- `activity_events`
- `consent_preferences`

A task should belong to a group and have an explicit creator/owner. Completion should be represented as an event/record, not only a mutable boolean, so shared history is reliable.

### Phase 3 — Product polish

- Custom reward creator and redemption flow.
- Puppy profile, collars, badges, color themes, and sound packs.
- Configurable reminder lead times.
- Quiet hours and notification privacy.
- Weekly/monthly progress summaries.
- Accessibility and localization.
- Signed release build and Play distribution readiness.

---

## 11. Instructions to Claude: how to continue

Please follow this order:

1. Read this handoff and inspect every file in the repository before editing.
2. Confirm the actual project tree and compare it to this document; update this document if anything differs.
3. Run a build first and report concrete build errors rather than guessing.
4. Fix the highest-priority correctness issues, especially notification timing/permissions, recurrence behavior, import validation, and point accounting.
5. Add automated tests for extracted business logic.
6. Build a debug APK and run it on an emulator or connected device if available.
7. Record which tests passed, failed, or could not be run. Never claim a test passed unless it was actually executed.
8. Do not implement cloud sync until the local data model, security model, and test coverage are ready.
9. If backend work begins, present a short comparison of Supabase and Firebase, select one with rationale, and keep all secrets out of the client.
10. Keep the visual design consistent with the existing dark purple/pink puppy aesthetic.

### Required completion report

At the end of a development pass, report:

- Files changed.
- Features added or fixed.
- Exact build command and result.
- APK path if generated.
- Devices/API levels tested.
- Automated tests run and their results.
- Manual test cases passed/failed/not run.
- Known remaining defects.
- Any setup or secrets required from the project owner.

Do not claim that a production-ready APK, cloud backend, multi-user accounts, or synchronization exists unless those features are implemented and verified.

---

## 12. Current known status summary

| Capability | Status |
|---|---|
| Puppy-themed mobile UI | Implemented in local web assets |
| Native Android WebView wrapper | Implemented in Java |
| Add/edit/delete tasks | Implemented in JavaScript |
| Due date/time | Implemented |
| Points | Implemented, aggregate accounting needs improvement |
| Completion clicker | Implemented with Web Audio |
| Daily/weekly recurrence | Basic completion-driven recurrence implemented |
| Local notification bridge | Implemented, requires device testing and reliability fixes |
| Notification lead-time setting | Not implemented; current alarm is at due time |
| Reboot reminder restoration | Not implemented |
| Reward shelf | Static sample cards only |
| Progress dashboard | Basic counts and aggregate points |
| JSON backup export/import | Implemented; import validation needs improvement |
| Local persistence | Implemented with WebView localStorage |
| Account registration | Not implemented |
| Organizer/participant roles | Not implemented |
| Invitation/pairing | Not implemented |
| Cloud backend | Not implemented |
| Live synchronization | Not implemented |
| APK build | Not yet verified |
| Automated tests | Not yet implemented |

**End of handoff.**
