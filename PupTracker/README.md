# Pup Tracker Android project — v1.1

A native Android shell around a local-first puppy-themed routine tracker.

## Included
- Native Android WebView app with local assets
- Create, edit and delete tasks
- Due date/time, notes and points
- Daily and weekly recurring tasks (completion creates the next occurrence)
- Optional clicker tone on completion
- Android local due-time notifications (permission requested on Android 13+)
- Reward shelf and progress dashboard
- Export/import JSON backups
- Local browser storage

## Build an APK
This environment does not have the Android SDK, Gradle, or Android build tools installed, so I cannot compile or sign an APK here. The complete Android Studio project is provided.

1. Install Android Studio.
2. Open this folder (`PupTrackerAndroid`) as an existing project.
3. Allow Gradle sync and install Android SDK Platform 35 if prompted.
4. Select **Build → Build Bundle(s) / APK(s) → Build APK(s)**.
5. Android Studio will show the generated APK path, normally `app/build/outputs/apk/debug/app-debug.apk`.

For distribution, create a signed release build in Android Studio.

## Current limitations
- Local-first: tasks and settings live on this device.
- No account registration, invitation linking, cloud sync, remote push, or role-based shared access yet.
- Local notifications are scheduled by the app while it is running/being used. Reliable restoration after device reboot and exact-alarm scheduling are not yet implemented.
- Recurrence is daily or weekly; monthly/custom recurrence is not yet implemented.

## Next major phase
A shared service should be added for owner/participant accounts, invite codes, access controls, secure synchronization, and shared activity history. This requires choosing and configuring a backend (for example Firebase or Supabase) and setting up its credentials.

The app is designed around voluntary routines, positive reinforcement, clear boundaries, and easy pause/renegotiation controls.
