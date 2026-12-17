# Pup Tracker: how to work on this project

Read this first, then the newest sections of `CLAUDE_HANDOFF_AND_TEST_PLAN.md` (one numbered section per version,
the latest at the bottom). Private, machine-specific details (home addresses to keep out of the repo, live relay
process) are in `CLAUDE.local.md`, which is never committed.

## What it is
An Android app (WebView UI + native Java) for consensual D/s relationships (Dom/sub, owner/pup, switches): tasks,
routines, points and rewards, clicker training, check-ins (green/yellow/red), agreements, consequences, proof
hand-ins, letters, goals, home-screen widgets. One person can pair with up to 8 partners; each relationship is private
(a partner never sees another partner's data), points are per relationship, roles are per pairing (I lead / they
lead / we both lead).

**Consent first, always.** Red check-in pauses everything at once. Pause and unlink always work. Anything that costs
the receiver (consequences, deductions, automatic misses, self-click prices) needs an agreement both made in advance,
and the receiver can decline or withdraw. Keep features non-explicit. A sub must not be able to promote themselves
or get free points (e.g. the sound-test loophole closed in 2.5.11).

## The owner's standing rules (do not break)
- **No third parties.** No cloud, accounts, FCM, STUN/TURN, analytics or SDKs; the shipped APK has no third-party
  libraries. Phones talk directly (same Wi-Fi) or through the owner's own relay PC. Suggesting any outside service
  needs the owner's explicit decision.
- **Never break Wi-Fi sync.** Remote pairing and sync must stay very secure: never trust what a messenger carries
  alone; pairing from afar needs a human-checked number.
- **Everything on F:, nothing on C:.** Tools, SDKs, caches live on F: (`F:\Tools\env.ps1`). **Ask before downloading
  any tool.** After emulator/adb work, look at and remove these C: leftovers (only adb's auto-made files are there):
  `%USERPROFILE%\.android` (adbkey, adbkey.pub), `%USERPROFILE%\.emulator_console_auth_token`,
  `%LOCALAPPDATA%\Temp\hsperfdata_<user>`, `%USERPROFILE%\.gradle`.
- **The real relay** (port 48400) is PupRelay.exe since 2026-12-09 (where: `CLAUDE.local.md`). It updates itself from
  GitHub releases; never stop or restart it yourself unless the owner asks (they close it from its tray icon, or it
  restarts itself after an update). Test relays run on **48401** only. No relay
  auto-start, no firewall/router changes, never approve UAC prompts, never accept terms for the owner.
- **Never commit the home IP addresses or the private names** listed in `CLAUDE.local.md` (the public repo gets made-up
  names only); run both checks there before every commit.
- **Never commit signing secrets**: `keystore.properties`, `*.keystore`, `*.jks` are gitignored.
- Commit to `main` and push (`origin` = github.com/SynthNest/PupTracker, private). End commit messages with
  `Co-Authored-By: Claude Opus 5.5 <noreply@anthropic.com>`.
- Build what was asked; offer extra ideas, but implement them only on the owner's go-ahead. The owner enjoys feature
  ideas, tests on Samsung phones with real partners, and writes casually; answer in plain words.

## Where things are
- **Working copy: `F:\PupTracker`** (not a git repo; edit here, build here).
- **Git clone: `F:\Tools\tmp\repo`** (git root); the project is in its `PupTracker\` subfolder. CI:
  `.github/workflows/android.yml` at the clone root.
- `app/src/main/assets/js/core.js`: all business rules, pure and Node-tested (`tests/core.test.js`). New rules go
  here with a test.
- `app/src/main/assets/js/app.js`: UI and glue. `callNative(name, …)` calls the Java bridge (returns undefined if the
  method is missing). `PupApp.onNative(type, data)` receives events from Java. State is in localStorage.
- `app/src/main/assets/index.html`, `styles.css`: one page, dark purple/pink puppy look (keep it as the default,
  "Midnight"). Since 2.17 every colour is a CSS variable (`--bg`, `--panel`, `--accent-text`, `--gold-bg`…) set per
  background (`body[data-bg]`); new CSS must use the variables, not hex colours, or Soft light breaks.
- `app/src/main/java/com/puptracker/app/`:
  - `AppActivity` (named `MainActivity` before 2.17; `Bridge`, every method checks `trusted()`). The launcher entries are
    activity-aliases: `.MainActivity` (default paw, so old home-screen icons keep working), `.IconHeart`, `.IconBone`,
    `.IconCollar`, `.IconDiscreet` ("Checklist"); `Look.java` switches them and keeps the bar colours/text size.
    `am start -n com.puptracker.app/.MainActivity` only works while the paw icon is chosen; `.AppActivity` always does.
    `assets/js/look.js` (2.17): backgrounds, accents, card styles, animations; phone-only (`localStorage.pup_look`).
    `SyncHub` (one `LanSync`); `LocationShare` (2.11:
    answers location questions only for partners this person shares with; GPS only while someone looks).
  - `sync/`: `LanSync` (pairing, Wi-Fi sync, internet punch, relay lines, mailbox), `RelayLink`/`RelayLine`, `RelayAdmin` (owner remote control), `RelayKey` (private relays, 2.7), `RelayTransport` + `WsSocket` (relay as
    secure web traffic, 2.8), `UdpLink`,
    `RemotePair`, `RemoteLink`, `SyncCrypto`, `SyncProtocol`, `Mailbox`; 2.15: `NetMemory` (per-network ping
    interval and transport, prefs `pup_netmem`), `SlotPlan` (direct-slot intervals, back off for partners not met),
    2.18: `RelayLine` picks IPv4 or IPv6 per network (relay 'I' frame, prefs `pup_relay_also`, `RelayFamilyTest`),
    `LineDiary` (Settings → Connection diary counts, prefs `pup_diary`). 2.24.7: proof files also go as sealed `Mailbox.FILE` letters (slots 3..9 in turn) when handed in; queue in
    prefs `pup_sync` `filesOut`; older apps ack and drop them. Plan and verdicts: `CONNECTIVITY_PLAN.md`.
  - Walking routes (2.19): `WalkService` (foreground GPS service, fixes in `files/walk/`), `RouteGuide` (off-route
    buzz); route maths in core.js (`analyzeWalk`); plan `WALK_ROUTE_PLAN.md`; test walks with `F:\Tools\tmp\walkfeed.py`.
  - Steps and read-aloud (2.20): `StepCounter` (TYPE_STEP_COUNTER; walks add `steps` to each fix; step-goal sessions in
    prefs `pup_steps`; debug builds read a fake total from `files/test-steps`, since emulators have no step chip),
    `Speaker` (TextToSpeech; spoken walk directions, 🔊 buttons). Walk/steps rules: `walkSteps`, `saveStepCount` in core.js.
    2.24.1: a count pauses (`stepsShouldPause`, `stepsPausedSince` in core.js; `pauseSession(at)` keeps readings in the
    session's `hist` so a pause that arrived late is dated back) and goes on (`resumeSession`); the chip is only read
    while the app is open, so never trust a reading taken after a gap.
    `F:\Tools\tmp\stepwalk.py` feeds a walk with steps and a no-step stretch.
  - Walking view (2.22): `assets/js/walkview.js` draws (canvas only, no rules); core.js `routeLine`, `routeTurns`, `walkHeading`,
    `viewSpot` decide; `Heading` = compass (no permission, switches itself off 3 s after the page stops asking; debug builds
    read degrees from `files/test-heading`); `RouteGuide.Turns` speaks the bends from the service. Browser preview with a
    pretend walk: `tools/ui-preview` (`window.__walk`); emulator: `F:\Tools\tmp\walk3d.py`.
  - Pocket walks (2.23.2): `WalkService` holds a partial wake lock (`PupTracker:walk`) while it runs; `walkPower()` +
    core.js `walkPowerWarnings` decide what to warn about before a start (`pup_walk_power` = told once); `Speaker` takes
    may-duck audio focus for spoken directions only. Emulator: `cmd appops set <pkg> RUN_ANY_IN_BACKGROUND deny` = "Restricted".
  - GPX list (2.23): `GpxFiles` finds .gpx files (needs MANAGE_EXTERNAL_STORAGE, API < 30 READ_EXTERNAL_STORAGE); the page gets
    ids, never paths (`readGpxFile`). Keep it read-only and .gpx-only: that's what the person is told.
  - Welcome tour (2.23.1): `TOUR` in app.js, one entry per step (`tab`, `el` = what lights up). A new page or big feature
    gets a step there; keep the privacy texts true.
  - Chat pictures (2.25.0): `KeyboardWebView` (the page's WebView) takes GIFs/stickers from the keyboard (commitContent,
    only while `#chat-text` has focus: `chatTyping`); `takeChatPhoto`; files `im-` (GIF/PNG/WebP as they came) besides `ph-`/`au-`;
    rules `cleanFile`, `chatFileIds`, `settings.noMediaFrom` (a list: settings are copied to every relationship) in core.js.
  - Widgets (2.5.11): `ClickerWidget`, `TasksWidget`, `CheckinWidget`, `WidgetTapReceiver` (not exported),
    `WidgetRunner` (headless WebView when the app is closed), `Widgets`, `WidgetPickActivity`.
  - Updates (2.5.12–13): `Updater`, `UpdateResultReceiver`.
  - Reminders, live notifications: `ReminderScheduler`, `LiveService`, `LiveAlerts`, `MailCheckJob`; `LiveDismissReceiver`
    (2.24.4) puts the Live notification back when it's swiped away (Android 14+ allows that).
- `relay/`: `PupRelay.java` (plain Java, no libraries: joins pairs, always-on lines, sealed mailbox, `/open` invite
  page, `/pup-update/` files, signed self-updates from GitHub), `start-relay.ps1`, `stop-relay.ps1`, `setup/`
  (PupRelay.exe: `Launcher` starts the newest verified downloaded relay, `RelayApp` setup window + update checks,
  `RouterSetup` UPnP, `UpdateSigner.java` signs relay updates). Relay code is compiled into the app's JVM tests.
- `publish-update.ps1`: builds and publishes a release to `relay\updates` and as a GitHub release (2.13).
- Docs to keep current: `README.md` (features), `PHONE_TESTING.md` (manual checklist per version),
  `CLAUDE_HANDOFF_AND_TEST_PLAN.md` (a section per version: design, decisions, what was verified), `relay/README.md`.

## Build and test
Run Gradle from the **PowerShell tool** (sourcing env.ps1 from bash is blocked):
```powershell
. F:\Tools\env.ps1; Set-Location F:\PupTracker; .\gradlew.bat --console=plain lintDebug testDebugUnitTest assembleDebug assembleRelease
```
JS tests (bash; node isn't on bash's PATH, and `--test` needs the file glob):
```bash
/f/Tools/node-v22.12.0-win-x64/node.exe --test tests/*.test.js
```
Expect (2.25.0, relay 2.9.11): Node 189+ pass, JVM 212+ pass, lint 0 errors (about 24 warnings is normal). Count JVM results from
`app\build\test-results\testDebugUnitTest\*.xml`, lint from `app\build\reports\lint-results-debug.txt`.
`RemotePairTest`/`RelayLinkTest`/`UdpLinkTest` timing tests can flake while emulators load the PC; rerun with emulators
stopped before believing a failure. Never claim a test passed without running it.

## Releasing a version (updates reach phones through the relay and GitHub, relays through GitHub)
1. Bump `versionCode` and `versionName` in `app/build.gradle`, and `version` in `package.json`. If relay code
   (`relay/`) changed, bump `VERSION` in `PupRelay.java` too (relays only take a higher version).
2. Build and test (above). Update the docs.
3. `powershell -ExecutionPolicy Bypass -File publish-update.ps1 -Notes "What's new" -NoGitHub`: builds the signed
   release, checks the signer matches `relay\updates\signing-cert.txt` and the versionCode went up, writes the APK and
   `latest.json`, copies to `dist\PupTracker-<version>.apk`. The owner's relay serves it at once.
   Add `-UpdatesDir` with the real relay's `data\updates` folder (see `CLAUDE.local.md`), or it won't serve them.
   If you just built and tested, add `-NoBuild` (it reuses `app\build\outputs`); after a last-minute asset change,
   check the APK really has it (`jar xf dist\PupTracker-<v>.apk assets/index.html` into a temp folder and grep).
   From the PowerShell tool run the script as `cmd /c "powershell -ExecutionPolicy Bypass -File publish-update.ps1 … 2>&1"`.
4. Verify `latest.json` via `curl http://127.0.0.1:48400/pup-update/latest.json`, then copy every changed file to the
   clone (`diff -rq app/src /f/Tools/tmp/repo/PupTracker/app/src`, and the same for `tests`, `relay` and the docs,
   finds ones you forgot), `git add -A`, run the home-IP and private-name checks from `CLAUDE.local.md`, commit and push.
5. `powershell -ExecutionPolicy Bypass -File publish-update.ps1 -GitHubOnly -NoBuild -UpdatesDir <same folder> -Notes "What's new" [-RelayNotes "..."]`
   (`-GitHubOnly` takes the APK and `latest.json` from the updates folder: without the same `-UpdatesDir` it says
   "Nothing published … yet"):
   builds PupRelay (exe zip + update jar), signs `relay-latest.txt` with `F:\PupTracker-keys\relay-update.key`, and
   publishes GitHub release `v<version>` (draft → all files → latest). A relay-only fix (no new app): bump `VERSION` in
   PupRelay.java only, test, commit, then `publish-update.ps1 -RelayOnly -UpdatesDir <same folder> -RelayNotes "..."`
   (2.9.11): it swaps the relay files and `relay-latest.txt` on the already published app release. Phones check when opened, at most every 8 h (2.18.1); PupRelay.exe installs a newer
   relay within ~8 h or when a phone with the new app asks it. Check
   `curl -sL "https://github.com/SynthNest/PupTracker/releases/latest/download/latest.json?x=$RANDOM"` (GitHub may
   serve the previous release for a minute or two; retry before worrying). Send the APK with
   SendUserFile if the owner wants it. The repo is public now: never commit anything private.

Signing: every APK since 2.4.0 uses one key, now `F:\PupTracker-keys\pup-release.keystore` (named by the gitignored
`keystore.properties`; debug builds use it too). Losing it means no phone can ever update again. Release builds are
R8-minified and not debuggable; `proguard-rules.pro` keeps all `@JavascriptInterface` methods.

Updater safety (don't weaken): it installs only if size + SHA-256 match `latest.json`, the package is ours, the
versionCode is higher, and the signer equals the installed app's; `PackageInstaller` with `USER_ACTION_REQUIRED`, so
Android always asks. **Samsung Auto Blocker** blocks every non-store install, ours too: on Samsung, Install first asks
the person to switch it off, opens the Auto Blocker screen (found by name among Samsung settings activities; fallback
Security settings), continues on resume, then offers to reopen it to switch it back on. The app never changes it.
The owner confirmed this works on their Samsung (2.5.12 → 2.5.13).

GitHub source (2.13): the app also reads `releases/latest/download/latest.json` over HTTPS only when no relay had an update file to
give (2.16.1; the "Also look on GitHub" box and its pref were removed), with exactly the same checks. Relay self-updates need `relay-latest.txt` signed
with the relay update key (Ed25519; public half `PupRelay.UPDATE_KEY`). Losing that key means relays can't be updated
any more (a new key needs a new PupRelay download for everyone); never commit it. Test a relay update only on 48401 with
`-Dpuprelay.updateBase=http://127.0.0.1:PORT/` in a test copy's `app\PupRelay.cfg` (see handoff §64). Always test the
exe the way people start it too: double-click / no options (2.9.0 crashed only then).

## Emulator testing
- Start tools only from PowerShell after `. F:\Tools\env.ps1`. AVDs: `PupTest33` (emulator-5554, "Pup", phone A),
  `PupTest33b` (emulator-5556, B; its in-app name is in `CLAUDE.local.md`), `PupTest35`. A and B are paired (equal mode; A paused).
  `Start-Process F:\Android\Sdk\emulator\emulator.exe -ArgumentList "-avd PupTest33 -no-snapshot-save -no-boot-anim -no-audio"`.
  The emulator reaches the PC at `10.0.2.2`. When done: `adb emu kill`, `adb kill-server`, clean C:.
- Helpers in `F:\Tools` (bash):
  - `DEV=emulator-5554 PORT=9335 bash /f/Tools/js.sh '<js expr>'`: runs JS in the app's page (debug builds only;
    `j.sh A|B|C '<expr>'` picks the emulator).
  - `DEV=… bash /f/Tools/shot.sh name`: screenshot to `F:/Tools/tmp/name.png` (then Read it).
  - `DEV=… bash /f/Tools/ui.sh tap|find "text"` and `uitap.sh "text" [down|up]` (scrolls until on screen): tap by
    visible text via uiautomator. Off-screen WebView nodes report bounds `0 0`.
  - `adb run-as com.puptracker.app cat shared_prefs/<file>.xml` (debug builds). With `MSYS_NO_PATHCONV=1`, give adb
    Windows paths (`F:/…`), not `/f/…`.
- Test relay: `java relay\src\com\puptracker\relay\PupRelay.java --port 48401 --data F:\Tools\tmp\upd-test-mail --updates F:\Tools\tmp\upd-test`
  (started via `Invoke-CimMethod Win32_Process Create`); point the emulator's relay at `10.0.2.2:48401` in Settings
  → Stay in sync when apart → relay, and set it back afterwards (see `CLAUDE.local.md`). A private test relay: add
  `--key <file> --log <file> --no-update-check`; the phones' relay address is then `10.0.2.2:48401#<first line of the
  key file>`. In JS: set `#remote-relay`, click `#remote-relay-save`. Stop it afterwards (the java process whose
  command line has `--port 48401`).
- Which emulator is A and which B depends on start order (emulator-5554 isn't always A): check
  `JSON.parse(localStorage.pup_state_v2).deviceId` before trusting `j.sh A|B`.
- Two-phone checks (A = `PORT=9335`, B = `PORT=9336`): a change syncs through the relay in seconds; `#sync-now` forces
  it and `#sync-msg` says how it went. To test notifications with the app closed: Live on (`#live-toggle`), A unpaused
  (`#pause-toggle`), `adb shell input keyevent KEYCODE_HOME`; then `adb shell dumpsys notification --noredact | grep
  android.title=` (or `cmd statusbar expand-notifications` + shot.sh to see the shade). Afterwards put back: relay
  setting, A paused, Live off; wait ~15 s before `adb emu kill` so localStorage is written.
- Sync not arriving? `adb logcat -d | grep PupSync` ("incoming connection rejected" on the receiver, "connection
  closed" on the sender) and `#sync-msg` "Your partner sent data this version can't read" usually mean the two phones
  disagree about who is who: compare `deviceId` and `partner.deviceId` in `localStorage.pup_state_v2` on both.
  `C.validateSyncPayload` in Node on the sender's `files/live-snapshot-*.json` (pulled with `adb exec-out run-as … cat`)
  tells you whether the data itself is the problem.
- A true first start without wiping a paired test phone: `adb shell pm create-user t`, `am start-user <id>`,
  `pm install-existing --user <id> com.puptracker.app`, `am switch-user <id>`, `am start --user <id> -n
  com.puptracker.app/.AppActivity` (js.sh still works); `pm clear --user <id>` to start over; afterwards
  `am switch-user 0` and `pm remove-user <id>`.
- Injecting test data into localStorage: copy a real record and change it. A record missing fields (e.g. a task
  without `seriesId`) makes loading fail; the app then keeps the data aside and starts fresh with a **new device id**,
  which silently breaks the pairing (happened in 2.14 testing). Remove your test records afterwards.
- Pretend Samsung (debug builds): boolean `testSamsung`=true in shared prefs `pup_update`.
- Typing with `adb shell input text`: tap the field first (`input tap` at its position) so the keyboard opens. Typing
  into a field focused only by JS can close the open dialog and leave a grey veil until the app restarts (2.19.1).
- Clock tests: `adb root`, `settings put global auto_time 0`, `date @<epoch>`; restore `auto_time 1`, `adb unroot`.

## Gotchas learned the hard way
- After putting files back on an emulator (`run-as … tar xf`), run `adb shell sync` before `adb emu kill`: without it the
  files come back empty and the phone has a new device id (2.23.0 testing; the two had to be paired again).
- Don't `goAsync()` in `WidgetTapReceiver`: a receiver's broadcasts are serialized, so taps arrived seconds apart.
- An event that ends a background job must not report `busy: true` (the update buttons stuck greyed out once).
- minSdk is 23: lint fails on newer APIs (e.g. `List.sort`; use `Collections.sort`).
- Windows PowerShell 5.1: a native tool's stderr redirected inside a script with `ErrorActionPreference=Stop` is a
  fatal error (Java prints "Picked up JAVA_TOOL_OPTIONS" to stderr), so call such tools through `cmd /c "… 2>nul"`;
  `.ps1` files without a BOM are read as ANSI, so keep them ASCII. Use `-encoding UTF-8` with javac.
- Bash one-liners with apostrophes inside single-quoted scripts break; use the Edit tool for prose edits.
- The old relay answers unknown paths with its plain page (HTTP 200), so app code must validate responses.
- Release builds can't be inspected with `js.sh`/`run-as`; drive them through the UI.
- Relays may still run as a single source file (`java PupRelay.java`, start-relay.ps1), so relay code must stay inside PupRelay.java:
  `WsSocket` is a nested class there and a separate file in the app; `WebRelayTest` keeps the two identical.
- The app's JVM tests compile relay code against android.jar: JDK-only APIs (e.g.
  `SSLSocketFactory.createSocket(Socket, InputStream, boolean)`) must be called by reflection on the public class.
- Debug builds: a file `files/test-web-relay` (adb run-as … touch) makes relays be reached as web traffic first.

## Adding things: what has to move together
- **A new synced list** (like `tickets` in 2.14): LIMITS + default in `createState`; `validateData` (list check, count
  limit, record validation, `checkUnique`, clean); backup; `applyData`; `syncPayload`; `mergeShared` with a merge rule
  that says whose changes count; `applyMerge` keeps the local list when a partner sends none (old apps ignore unknown
  keys and never send it). Tests: an old partner's merge and a backup round-trip.
- **Points a pup's phone writes** (refunds etc.) must be allowed by `trustedFromPartner` (a known id pattern that
  matches a real charge), or the owner's phone drops them and the balances differ.
- **A new notification kind:** an alert id prefix in `alertsFor`/`moreAlertsFor` (core.js); a case in
  `LiveAlerts.privateText` + a `live_generic_*` string in `strings.xml` + `PrivateTextTest`; `ALERT_PLACES` in app.js
  (which screen a tap opens); the list in README.
- **Rules that protect points/consent** live in core.js with a test that tries the cheat (a pup forging, an old app's
  record arriving). Since 2.13.7: ticked-off tasks lock (`lockedDone`, `LOCK_SINCE`), done tasks can't be edited
  (`editLock`); "Keep for" settings (`activityCutoff`) only hide things on this phone and apply to all relationships.
- **Switches (2.24.0):** when both lead, every task, routine, goal and reward is for one of them (`assignee` / `for`), and
  the other leads it with the owner's rules. Use `C.doerOf`, `C.leadOf`, `C.canLead` (and `rewardFor`) for "who", never
  `roles().pup`/`owner` alone; anything new that an owner may do and a pup may not must check `canLead` per item.
- A feature both phones must understand (like "save for later" requests): say in the report that both need the new
  version, and what an older partner app does meanwhile.

## Working with the owner
- They test on Samsung phones with real partners and report back with screenshots; they say when something worked.
  Ask before extra features, but do propose them: they usually like good ones.
- During long work, drop a one-line "what I'm doing now" now and then.

## When finishing a piece of work
Report what changed, the build/test commands and results, the APK path, what was verified on emulators (API level)
and what wasn't, and anything the owner must do (install by hand, restart the relay, back up the key).
