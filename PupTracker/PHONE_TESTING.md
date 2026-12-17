# Testing Pup Tracker on real phones

Everything below can be done without accounts, cloud services or Android Studio.

## 1. Get the app onto the phones (no keystore needed)

The **debug APK** is enough for testing. It is signed automatically with a local debug key.

1. On the PC, build it (or use the one already built):

   ```powershell
   . F:\Tools\env.ps1
   cd F:\PupTracker
   .\gradlew.bat assembleDebug
   ```

   The file is `F:\PupTracker\app\build\outputs\apk\debug\app-debug.apk`.

2. Copy `app-debug.apk` to each phone. A USB cable is easiest: plug in, choose **File transfer** on the phone, and drop the file into `Download`.
3. On the phone, open **Files → Downloads → app-debug.apk**. Android asks you to allow installs from the Files app once; allow it, then tap **Install**.
4. Open Pup Tracker and allow notifications when asked.
5. On Android 14 or newer, open **Settings** in the app. If it says reminders may be late, tap the button below that message and allow **Alarms & reminders** for Pup Tracker.

> To update later, install a newer `app-debug.apk` over the old one. Data is kept, as long as the new APK was built on this same PC (same debug key).

## 2. When you need a keystore (later, not for testing)

Only for a **release** build you want to keep long-term or share. A release APK has to be signed, and every future update must be signed with the same key. Steps are in `README.md` → "Release signing".

- Keep `puptracker.jks` and `keystore.properties` backed up somewhere safe and **never** commit them.
- Switching a phone from the debug build to the release build needs an uninstall first. **Export a backup** (Settings → **Export backup**) before uninstalling, then import it afterwards.

## 3. Pair the two phones

1. Put both phones on the same home Wi-Fi (not a guest network), or turn on one phone's hotspot and join it with the other.
2. Each person sets their own name in **Profile** first (that's the name the other phone shows).
3. On both phones: tap **🤝 Pair with your partner** on the home screen, pick **Your role with them** (the owner "I lead", the pup "they lead"), then tap **📱 We're together**.
4. When the other's name shows up, **one** of you taps **Pair with …**. Both phones show the same number: tap **The numbers match** on both.
5. Both should say "Paired with …", then ask **Stay in sync when you're apart?** Say yes on both if you want internet sync.
6. In **Profile → Your role**, the line under it should say "You're the owner…" or "You're the pet…". Pick what the roles are called (Owner/Pet, Dom/sub, …) on each phone.

If the phones don't find each other within a minute, use **Pair with a code instead**: phone A taps **Show a pairing code**, phone B opens **Enter a code from your partner** and types A's address and code.

## 4. Checklist

Tick each one; note anything odd (screenshot plus what you tapped).

**Basics**
- [ ] Add a task due in 3 minutes. The reminder arrives with **Done** and **Snooze**, also with the app closed.
- [ ] Tap **Done** on the notification. The task is completed and the points are added when you open the app.
- [ ] Restart the phone. A task due after the restart still reminds you.
- [ ] Quiet hours: a reminder inside quiet hours arrives when they end.
- [ ] Add a task due in 65 minutes. Reminders come 1 hour, 30 min and 10 min before and when it's due, updating the same notification.

**Missed tasks** (Agreements → Add → "Missed tasks", e.g. 2 points; the pup agrees)
- [ ] Add a task due in 3 minutes and leave it. A minute after the deadline, a "missed" notification arrives (no buttons), the task moves to **Missed**, it can't be ticked, and the points go down by 2.
- [ ] The owner's phone shows it as missed after a sync, and only the owner has **Forgive**. Forgiving gives the points back and the task can be done late.
- [ ] A repeating task that's missed gets its next time.
- [ ] After the pup checks in yellow (or while paused), a task that passes its deadline isn't missed; it stays open.
- [ ] Withdrawing the agreement stops it for new deadlines.

**Pairing and sync**
- [ ] A task added on one phone shows up on the other within a few seconds while both apps are open.
- [ ] Turn Wi-Fi off on one phone, complete the same task on both, then turn Wi-Fi back on and sync. The points are only counted once.

**Check-ins**
- [ ] **Red** on the home screen pauses that phone at once with no question. The other phone shows the red banner after syncing.
- [ ] Only the person who called red can resume.
- [ ] A private check-in never appears on the other phone.
- [ ] The daily check-in reminder (Settings) arrives at the chosen time.

**Notes and agreements**
- [ ] A kind note with bonus points arrives with a chime, and the balance goes up on both phones.
- [ ] A rule shows "Waiting for …" until the other person taps **Agree**.
- [ ] A hard limit can't be edited from the partner's phone.

**Owner and pup**
- [ ] The owner's home screen says "You're overseeing …" and shows the pup's points and latest check-in.
- [ ] The pup has no **Add task** or **Edit** buttons, and has an **Ask** button instead.
- [ ] Points the pup earns show on both phones; the owner has no points of their own.
- [ ] The pup asks for a reward. Points come off only when the owner approves.
- [ ] The pup asks permission and suggests a task. The owner can approve, decline, or **Add as task**.
- [ ] A deduction allowance works only after the pup agrees. The owner's **Deduct** needs a reason, stays within the limit, and the pup sees why.
- [ ] After the pup checks in yellow or red, **Deduct** and **Give** explain why they can't be used.
- [ ] After pairing as owner and pup, **Profile → Your role** is greyed out on both phones with 🔒 and the reason. Tapping another role does nothing.
- [ ] On the pup's phone, importing an old backup or **Reset to demo data** keeps the pup role.
- [ ] Unlinking puts the phone back to **Just me**, and the role picker works again.

**Clicker and Live notifications**
- [ ] The owner taps **🔔 Click** a few times quickly. The button counts up (×3), and a moment later the pup's phone plays the clicker, buzzes and says "Alex clicked you ×3".
- [ ] A note with "Send a click with it" ticked arrives as a click with the message.
- [ ] Without a self-click agreement, the pup's **Click myself** says to agree a price first. After both agree (Agreements → Self-click price), each self-click costs that much and is refused when the pup can't afford it.
- [ ] On the pup's phone, turn on **Settings → Live notifications**. A small "Live notifications are on" notification appears.
- [ ] Close the pup's app and lock the phone. The owner clicks and sends a note: both arrive as notifications, and the click plays the clicker sound.
- [ ] Open the pup's app: the notifications go away, and the click and note are there.
- [ ] Try it the other way too: the pup sends a request or checks in red while the owner's app is closed (with Live notifications on for the owner).
- [ ] If notifications stop after a while, tap **Let it run in the background**, then set Battery to **Unrestricted**. On Samsung, also check Battery → Background usage limits → Sleeping apps.
- [ ] Turning Live notifications off removes the permanent notification.

**Navigation**
- [ ] The bar at the bottom switches sections. **More** opens Progress, Profile and Settings, and shows which one you're in. The third button says **Check-in**.
- [ ] **Profile** has your name, picture, avatar and role. **Settings** starts with pairing and Take a break.
- [ ] Back closes the More menu first, then returns to Tasks.

**Avatars and photos**
- [ ] On the owner's phone, Profile lists owner looks first. Choosing the owner role swaps the starting 🐶 for 👑.
- [ ] Style, colour and badge change the avatar on the home screen. "Automatic" shows a ring for the owner and a collar for the pup.
- [ ] **Use a photo** opens Android's photo picker. The chosen photo shows on the home screen, rotated the right way up.
- [ ] After a sync, the partner's photo or avatar shows on the owner's overview and in Check-in → How we're doing.
- [ ] **Remove photo** goes back to the chosen avatar on both phones.

**Proof (photos and a voice recording)**
- [ ] On the owner's phone, add a task with "Proof to hand in": 2 photos and a voice recording.
- [ ] On the pup's phone the task has a 📸 button instead of a tick box. Its reminder has only Snooze, no Done.
- [ ] 📸 → **Take a photo** opens the camera; the photo appears in the hand-in. There's no **Choose a photo** (2.10.1: live photos only). Nothing new appears in the phone's gallery.
- [ ] **Record** asks for the microphone the first time, shows a timer, and **Stop** gives a recording you can play back. **Hand in** stays greyed out until everything asked for is there.
- [ ] After **Hand in**, the task shows "Waiting for …" and **Take back**. The owner's phone chimes and shows **📸 Handed in** at the top of Tasks.
- [ ] With the owner's app closed and Live notifications on, the owner gets a notification instead, and the photos are already there when they open it.
- [ ] **Check it** shows the photos (tap one for full size) and plays the recording. **Send back** with a message: the pup sees "Sent back: …" and can hand it in again.
- [ ] **Approve**: the task moves to Completed on both phones and the pup gets the points and a "approved" message.
- [ ] Close the pup's app, then open the check screen on the owner's phone for a hand-in whose photos it doesn't have yet: it says it can't reach the pup's phone, and the photos appear by themselves shortly after the pup opens the app again.
- [ ] With a "Missed tasks" agreement: hand in a minute before the deadline and approve later. Nothing is deducted.

**Routines, training goals, sealed letters and reviews (1.9)**
- [ ] Owner: Tasks → **＋ Routine** with 3 steps (one needs a photo), due a few minutes from now, every day, streak bonus 10.
- [ ] Pup: the routine card shows today's 3 steps; the plain task list doesn't. One countdown notification comes for the routine (no Done button), not one per step.
- [ ] Pup: tick the steps (hand in the photo for the photo step; the owner approves). The card says "All done today" and shows 🔥 1.
- [ ] Owner: change a step's name; the pup's card shows the new name after a sync. Untick **Active**; today's open steps go away.
- [ ] Owner: Progress → **＋ Goal** with 3 stages and points. Mark the first stage done: the pup gets the points and a notification. The pup can't mark stages. **Undo last** takes the points off.
- [ ] Reach the goal: it shows 🏆 among the badges on both phones.
- [ ] Either phone: Check-in → **✉️ Write one**, opening in 5 minutes. The other phone sees the envelope only, then gets a notification when it can be opened, and **Open it** shows the letter. The writer sees "opened".
- [ ] Write a letter that opens when a goal is reached, then reach the goal: it can be opened.
- [ ] Agreements → **Regular reviews**: pick "Every month" on one phone; the other shows the same after a sync.
- [ ] (Needs an agreement older than the review period.) The banner "Time to look over your agreements" appears; **Start the review**, then **Keep it** for each. The banner goes away, and the other person didn't have to agree again.

**Sync over the internet (1.10, beta)**
- [ ] With **Sync over the internet** off on both phones, Wi-Fi sync works exactly as before.
- [ ] Turn it on on both phones and sync on the same Wi-Fi. Each phone's panel says the partner's addresses are known.
- [ ] Take one phone off Wi-Fi (mobile data). Send a note from either phone. Note how long it takes to arrive (up to about a minute), or the message you get instead.
- [ ] Tap **Test connection** on each phone while apart, and note the result (which route, or the reason).
- [ ] Switch the travelling phone between Wi-Fi and mobile data. If syncing stops, **Send my connection code** from that phone, paste it on the other, and check syncing resumes.
- [ ] Paste your own code, or a random text: the app says it isn't your partner's code.
- [ ] Turn it off on one phone: the other can't reach it over the internet any more (Wi-Fi still works).
- [ ] Please send back: both mobile networks' names, and the "This phone" line from each panel (whether each has IPv6).

**Meeting over UDP (2.3, experimental)**
- [ ] Both phones on 2.3. One on home Wi-Fi, the other on mobile data, internet sync on for both. Tap **Test connection**: note the route it names. "both phones met over UDP" is the new way; "firewall punch" is the old TCP one.
- [ ] Send a note and a proof photo that way. Note how long each takes to arrive.
- [ ] Both phones on mobile data (different carriers if you can). **Test connection** again and note the route or the reason.
- [ ] One phone on 2.3 and the other still on 2.2: syncing apart still works (the 2.3 phone falls back to the old way).
- [ ] Please send back: each network's name, whether each phone has IPv6, and the route **Test connection** named each time.

**Relay computer (2.4)**
- [ ] The relay is running on the computer at home (`relay/start-relay.ps1`). On a phone **on mobile data**, open `http://[the computer's IPv6 address]:48400/` in the browser: it says "Relay is running.". If it doesn't load, the router is blocking it (add a port forward for the computer, TCP 48400) or the phone's network has no IPv6.
- [ ] Settings → **Stay in sync when apart** → **🖥️ Relay computer**: enter the address, **Save**. It checks the relay and says it answered (with the time it took).
- [ ] Pair from far away through it: the phone with the relay makes the invite, the other joins. "Meeting your partner's phone at their relay computer" shows, and within half a minute both phones show the same number.
- [ ] Both phones on mobile data. **Test connection**: note the route ("through your relay computer" is the relay). Send a note and a proof photo; note how long each takes.
- [ ] Turn the relay computer off (or stop the relay), then **Test connection**: the message says the relay couldn't be reached.
- [ ] Please send back: each network's name, whether the browser check worked, and the route **Test connection** named each time.

**Quick fixes (2.5.2)**
- [ ] Settings → Pair with someone else: tap the 🌐 or the words of **We're apart** once: it opens at once. Back, then the same for **We're together**.
- [ ] The relay's browser page says only "Relay is running." Both phones on 2.5.2 show "Always connected to … ✓".

**Relay saved when pairing (2.5.1)**
- [ ] Only phone A has the relay address. Pair the two phones (any way). Phone B says "Saved …'s relay computer for syncing apart", and Settings → **Stay in sync when apart** → **🖥️ Relay computer** on B shows the address.
- [ ] Same, the other way round: only the phone that joins has the relay. The other phone saves it.
- [ ] On B, clear the relay field and **Save**. Sync again: it stays empty (syncing still works through A's relay).

**Always connected (2.5)**
- [ ] The relay computer runs the 2.5 relay (`relay/stop-relay.ps1`, then `relay/start-relay.ps1`). Both phones have 2.5, **Live notifications** on, and battery use "Unrestricted".
- [ ] Settings → **Stay in sync when apart** on both: "Always connected to … ✓", and "Connected through the relay computer now ✓" for the partner.
- [ ] Both phones on mobile data (or different Wi-Fi). Phone A, app open: add a task. Phone B, app closed and locked: it arrives within seconds (open B to check, or watch for a notification where the change makes one). A says "Sent to …'s phone ✓".
- [ ] Turn phone B off (or airplane mode). On A add another task: A says "Sent. …'s phone gets it as soon as it's online." Turn B back on and leave the app closed: the task arrives within a minute of B getting signal.
- [ ] **Test connection** on A: "Reached … over the relay computer (always connected)".
- [ ] Hand in a proof photo on one phone: the other gets the photo within seconds (not at the next slot).
- [ ] Leave both phones locked for a few hours with Live on: note the battery use Android shows for Pup Tracker.
- [ ] Please send back: how long each change took, and the battery figure.

**Pairing from far away (1.11, beta)**
- [ ] Unlink both phones first (Settings → Unlink). Put them on different networks (one on mobile data).
- [ ] Phone A: **🌐 Pair from far away → Make an invite**, send it by a messenger. Phone B: paste the whole message, **Join**.
- [ ] Both phones show the same 6-digit number, with the other person's name. Tap **The numbers match** on both: both say "Paired" and internet sync is on.
- [ ] Note whether it connected directly or B had to send a **reply** back (and how long it took after A pasted the reply).
- [ ] Unlink and try again, tapping **Different** on one phone: both phones stop at once and nothing is saved. The invite can't be used again.
- [ ] Paste a random text or a cut-off invite: "That isn't a Pup Tracker invite". Wait 15 minutes with an invite open: it expires.
- [ ] Phone A in the background when B joins: A gets a "Finish pairing in Pup Tracker" notification; opening the app shows the number.
- [ ] Please send back: both networks' names, and which step stopped if it didn't connect.

**Staying in sync while apart (1.12)**
- [ ] Right after pairing from far away, each phone offers to turn on Live notifications. With it off, the internet sync panel shows a warning with a button.
- [ ] Android 12+: with Live on, if the panel asks for **Alarms & reminders**, allow it.
- [ ] Both phones apart, Live on for both. Lock phone B. From phone A, send a note. Note how long until B shows the notification (expected: within 2 minutes; within 6 if nothing happened for half an hour). Then the other way round.
- [ ] Leave both locked for an hour, then send a note: note the time it takes. Check battery use under Android's battery settings for Pup Tracker.
- [ ] Move phone B from Wi-Fi to mobile data. If syncing stops, B's panel says it's on a different network. Send the connection code from B; on A, long-press the message → Share → Pup Tracker. It says it got the code and syncs.

**Several partners (2.0)** (needs a third phone, or pair one phone with two others)
- [ ] Phone A, already paired with B: Settings → **➕ Pair with someone else**, pick your role with them, and pair with C. Settings now lists both partners, each with its own Sync now and Unlink.
- [ ] In Profile → Your role, a **With** picker chooses which partner the role is for. You can lead one partner and follow the other.
- [ ] Add a task on A: if A leads both partners, a **With** picker asks who it's for. It shows up only on that partner's phone, never on the other's.
- [ ] Each item on A has a small label ("from B", "for C"). On B and C nothing looks different.
- [ ] Rewards on A show a separate shop and balance per partner who leads A.
- [ ] Check in **Everyone** on A: both partners get it. A red check-in always goes to both.
- [ ] With Live notifications on A and the app closed, notes from B and C each arrive as "Something new from B/C", and each lands with the right partner when A is opened.
- [ ] Unlink C on A: the dialog says what's removed from this phone; B keeps working as before.

**Simpler pairing (2.2)**
- [ ] A brand-new phone shows **🤝 Pair with your partner** on the home screen; it opens the pairing card.
- [ ] **We're together** on both: each finds the other within about 10 seconds, by name.
- [ ] Both tap the other's name at the same moment: you still get one number on both phones (or a clear "try again").
- [ ] Tap **Different** on one phone: both say nothing was saved; neither is paired.
- [ ] After pairing, the partner card shows **Sync now** and **Unlink**; the address is under **Not syncing?**.
- [ ] Say yes to **Stay in sync when you're apart?** on both: internet sync and Live notifications are on.
- [ ] Pair with a phone on 2.1 using **Pair with a code instead**.

**Recent activity (2.1)**
- [ ] Progress → Recent activity shows ten rows; with more, the list scrolls inside the card.
- [ ] **Keep for → 1 day** on A: anything older disappears from A. B still shows it (B picks for B).
- [ ] **Don't keep** on A: the list says activity isn't kept. A pause from before still doesn't break a routine streak.

**Consequences**
- [ ] Add a consequence agreement with a point cost. **Give** only appears after both of you agree to it.
- [ ] Give it with a reason. The other phone gets a chime and a toast.
- [ ] **Accept** takes the points off and **Decline** gives them back, even after accepting.
- [ ] **Let it go** on the giver's phone closes it, and any points come back.
- [ ] After a yellow or red check-in, or while either person is paused, **Give** explains why it can't be used.
- [ ] Calling red sets aside every open consequence for that person.

**Accessibility (optional)**
- [ ] With TalkBack on, you can reach and read every button on the Check-in and Agreements tabs.

## 4a. Invite links (2.5.3)
Update the relay computer first (restart it, or run the new PupRelay.exe), so it has the link page.
- [ ] Phone A (with the relay saved): We're apart → Make an invite → send it by your usual messenger.
- [ ] Phone B: tap the link. The browser flashes, then Pup Tracker opens at "Join (name)'s invite?" with the matching
      role picked. Tap Join, compare the number, confirm on both.
- [ ] Without a relay: the message says to copy it. Copy it on phone B, open Pup Tracker: it asks "Join?" by itself.
- [ ] Opening a link from someone you don't know only shows the question: nothing joins until you tap Join.

## 4c. Pairing from afar while the inviting app is closed (2.5.4)
- [ ] Phone A on mobile data (Wi-Fi off): Make an invite, send it, and stay in the messenger (or lock the phone).
      A "Pairing with your partner" notification shows.
- [ ] Phone B taps the link → Join. Within half a minute both phones show the number (phone A also gets "Finish
      pairing in Pup Tracker"). Confirm on both. The "Pairing with your partner" notification goes away by itself.
- [ ] Cancel an invite (or let it run out): the notification goes away within about 15 seconds.
- [ ] If phone B says "Reached the meeting point, but your partner's phone didn't answer", phone A's app isn't
      running or is older than 2.5.5.
- [ ] 2.5.6: if nothing happens within a minute, phone B taps **Send a reply too** and sends it; phone A taps the
      link in it (or copies it and opens Pup Tracker). Phone A says "Got your partner's reply"; Details shows
      "Got their reply: trying their phone directly too", then hopefully "Met their phone (direct, …)".
- [ ] 2.5.5: the same with phone A **locked** (screen off) the whole time, and again with B on a different Wi-Fi or
      on mobile data too. Both phones: open **Details (what each try did)** under the pairing status; if it fails,
      note what each phone lists there.
- [ ] 2.5.7 (both phones on 2.5.7, phone A on mobile data, phone B on another Wi-Fi or mobile data): phone B taps
      Join right after the invite arrives. The number should show within about 5 seconds, without a reply.
- [ ] 2.5.7: leave the number showing for 2½ minutes before tapping **The numbers match** on both. It still pairs
      (before, the relay hung up after 2 minutes of quiet).
- [ ] 2.5.7: in the relay settings, saving only the relay computer's home address (like 10.0.0.x or 192.168.x.x)
      warns that it only works on that Wi-Fi; invite links use the "Address for the app" instead.

## 4d. Syncing apart (2.5.8)
Both phones on 2.5.8, paired, internet sync and **Live notifications** on, the relay computer set on both.
- [ ] Phone A on mobile data, phone B on another Wi-Fi (or mobile data). Settings → Stay in sync when apart shows
      "Always connected to … ✓" and "Connected through the relay computer now ✓" on both.
- [ ] Phone B: swipe Pup Tracker away **and** turn Live notifications off (or switch the phone off). Phone A makes a
      change (a check-in): it says "Sent. …'s phone gets it as soon as it's online." Phone B opens the app: the change
      is there within a few seconds.
- [ ] With Live notifications on and phone B locked for 30+ minutes: changes from A still show up on B (notification)
      within seconds. If they take many minutes, note it: that network drops quiet connections, and the next tries
      should get faster (2.5.8 asks for pings more often there).
- [ ] Phone A walks out of Wi-Fi range onto mobile data (or turns Wi-Fi off): within about 10 seconds the status says
      "Always connected to … ✓" again, and a change from A reaches B.

## 4e. Background checks and battery (2.5.9)
Both phones on 2.5.9, paired, internet sync on, the relay computer set on both.
- [ ] Phone B: Live notifications **off**. Settings → Live notifications shows "Check in the background while Live
      notifications are off" ticked, with "On. About every half hour…". Swipe Pup Tracker away on B.
- [ ] Phone A makes a change (a check-in, a note). Within about 30–45 minutes, B shows a notification without being
      opened (B unlocked or charging makes it faster). Opening B shows the change at once either way.
- [ ] Untick the background check on B, make another change on A: nothing on B until B is opened.
- [ ] Phone B: Live notifications **on**. Changes from A still arrive within seconds. After a day, Settings → Battery →
      Battery usage → Pup Tracker: note the percentage (compare with 2.5.8 if you noted it).

## 4f. Stay in sync when apart card, kind notes (2.5.10)
- [ ] Settings → Stay in sync when apart: no switch, no connection code or Test buttons. It says "Connected to
      <relay> ✓" and, per partner, "connected through the relay now ✓" (or that changes wait at the relay).
- [ ] Tap **🖥️ Set up or test a relay computer**: the steps show, with the address box. **Check relay** says
      "✓ … answered". Turn Wi-Fi off and tap it again: it should still answer (that's the away-from-home test).
- [ ] Check-in tab → Kind notes: every note has a ×, also those your partner sent. Remove one your partner sent: it's
      gone on your phone, still there on theirs, and doesn't come back after the next sync.
- [ ] Kind notes → **Keep for** 1 day: notes older than a day disappear from your phone only.

## 4g. Home-screen widgets, sound test (2.5.11)
- [ ] Touch and hold the home screen → Widgets → Pup Tracker: **Pup clicker**, **Up next** and **Check-in** are listed.
- [ ] Owner phone: add Pup clicker. It shows your pup's name. Close the app (swipe it away), tap the paw 3 times
      quickly: it buzzes and clicks each time, shows "🔔 ×3", then "Clicked <name> ×3". The pup gets one ×3 click.
- [ ] With two pups: tap the name, pick the other one; the next taps click them. The pick stays after a restart.
- [ ] Pup phone: Up next shows your tasks and today's routine steps. Tap ✓ once: "Sure? ✓"; again: the task goes,
      "✓ <task> +N pts". The owner sees it done. A proof task shows 📷: it opens the hand-in in the app.
- [ ] Check-in widget: tap 🟡: "Yellow sent", the partner sees it. 🔴 pauses you, as in the app.
- [ ] Settings → Home-screen widgets → Show task names off: Up next says "Task".
- [ ] Pup phone without a self-click price: Settings → Sounds → **Test** with Clicker says you need a price agreed,
      and plays nothing. With a price: it takes the points, like 🔔 Click myself. Finishing a task plays the chime.

## 4h. App updates from the relay (2.5.12)
- [ ] Install 2.5.12 over 2.5.11 by hand (once): it installs as an update and everything is still there.
- [ ] Restart the relay so it runs the new version (stop-relay.ps1, then start-relay.ps1), and publish a newer
      version with publish-update.ps1. Settings → App updates → **Check for updates**: "Version … is ready to
      install", with the notes.
- [ ] **Install**: the first time, Android opens "Install unknown apps". Allow it and go back: the app carries on by
      itself. Android asks "Do you want to update this app?": **Cancel** says it wasn't installed; **Install** again
      updates it, and the app says "Updated to …" when it opens.
- [ ] A day later (or on a phone that hasn't checked yet), opening the app shows "Update ready 🐾" once. **Later**
      doesn't bring it back for that version.
- [ ] Samsung with Auto Blocker on (2.5.13 and later): **Install** asks to switch it off first. **Open Auto Blocker**
      opens its screen (or Security and privacy, if this One UI hides it: tap Auto Blocker there). Switch it off,
      confirm with fingerprint or PIN, come back: the update carries on to Android's "update this app?". After the
      update the app says "Updated to …" and offers **Open Auto Blocker** to switch it back on. Note which screen
      opened (Auto Blocker itself, or Security and privacy).
- [ ] Samsung, Auto Blocker still on, "It's off already": Samsung blocks it, and the app says Auto Blocker stopped it.

## 4i. Staying connected apart (2.5.15)
Restart the relay first (stop-relay.ps1, then start-relay.ps1) so relay.log notes each phone's connection.
- [ ] Both phones on 2.5.15, Live notifications on, relay set. Partner's phone on **mobile data**, locked for 30+
      minutes. Send a check-in or note from your phone: the notification shows on theirs within a few seconds.
- [ ] Same, after their phone has been locked overnight. If one ever comes late, note the time: relay.log shows when
      that phone's line dropped and why ("silent …", "closed by the relay", "SocketException…").
- [ ] Partner's phone switches from Wi-Fi to mobile data (walk out of range) with the app closed: send something a
      minute later; it arrives.
- [ ] A phone at home on the same Wi-Fi as the relay computer, locked for an hour: things still arrive (home routers
      can forget a quiet connection; the phone now notices within about 1.5 minutes after a missed ping and asks for
      pings more often on that network).
- [ ] Settings → Battery → Pup Tracker after a normal day with Live on: note the percentage (compare with 2.5.13).

## 4j. Several partners (2.6.0)
With 3 or more partners (some you lead, some who lead you, one "we both lead"):
- [ ] Header pill says "N PARTNERS" and fits; tapping it opens Settings at Your partners.
- [ ] Home card: one line per person with their role and points; whoever checked in red/yellow or has things waiting
      is on top. 🔔 on a line clicks that person (repeat taps show ×2, ×3). No more "Click myself (…)" rows.
- [ ] Row of people under the home card: tap a name: the page says "Showing only X's things", every tab shows only
      that person, and a new task / reward / note goes to them. Tap again or "Show everyone" to go back. The choice is
      kept after closing the app.
- [ ] A partner calls red while you're looking at someone else: the red banner still shows at the top.
- [ ] Two partners check in (one yellow, then one red later or earlier): the banner shows the red one first and
      mentions the other; "Seen all" clears both.
- [ ] Tasks: "Yours to do" has only your tasks and shared ones; "Their tasks" has one folded group per person you lead
      with counts (open, done today, to check, late); "＋ Task for X" opens the form with X picked.
- [ ] Bottom tabs show a number when something waits for you (requests, proof to check, agreements, letters).
- [ ] Rewards: one folded shelf per person with their points. Check-in: red/yellow people first, "Show all" past 5.
- [ ] Agreements waiting for your OK say "Needs you" and are at the top.
- [ ] Settings: one short card per partner (role, last sync, relay state, Sync now, Unlink); "Not syncing?" opens
      the address box. The relay card says e.g. "A, B & C: connected through the relay now ✓" in one line.
- [ ] Live notification text with many partners stays short ("N partners").
- [ ] With only one partner, everything looks like 2.5.15 (no people row, no groups).

## 4k. Relay remote control (2.6.1)
The relay must have been started with the 2.6.1 start-relay.ps1 (it makes admin-code.txt next to it).
- [ ] Settings → Stay in sync when apart → Set up or test a relay computer → Run this relay yourself?: type a wrong
      code: "That code isn't right…", nothing saved. Type the code from admin-code.txt: "Code saved. ✓ Relay 2.6.1
      running for …".
- [ ] Check on it: version, running time, phone lines, letters waiting, app version it hands out.
- [ ] On mobile data (away from home Wi-Fi): Restart relay → confirm. "Restarting…"; within a minute Check on it says
      "running for 0 min", and a check-in from your partner still arrives afterwards.
- [ ] relay.log on the PC: "remote control: restart asked from 1.2.x.x", then the relay starting again. Addresses in
      the log are cut short.

## 4zz. Steps and reading aloud (2.20.0, both phones need it for step goals)
- [ ] Owner: Add task → 👣 Step goal → tick, 1,000 steps, "The count is checked first" → Add. (The walking route box
      hides while a step goal is ticked.)
- [ ] Pup: 👣 on the task → **Start counting** → Android asks for "Physical activity" → Allow → counting starts by
      itself. Walk around: the number goes up. Close the app completely, walk more, open it: the task shows
      "👣 Counting: …" with the steps made meanwhile.
- [ ] At 1,000: "🏁 Goal reached!" with paws → **Save and hand in** → message → Hand in. Owner: **Check** shows the
      steps and the goal → Approve → points on both phones, and the done task shows "👣 … steps".
- [ ] A step goal set to "By itself once the goal is reached": Hand in completes it at once.
- [ ] While counting, pause (or check in red): the count stops.
- [ ] Walk a route task: before the first walk the app asks about counting steps. The result shows the steps. Ride a
      bike or a bus for part of a route: "⚠️ Moved without steps at times", and a self-counting route task waits for
      the owner instead.
- [ ] Tick "🔊 Say directions out loud", walk ~70 m off the route: the phone says which way the route is, then "Back on
      the route." when you're back (with the screen off too).
- [ ] 🔊 next to Add task reads today's tasks; 🔊 on a routine reads its steps; 🔊 on an opened letter reads it. Tap
      again to stop; leaving the app stops it.
- [ ] (2.20.1) As the owner on your pup's page, 🔊 reads "Kai has 2 tasks left today" and their tasks; on "Everyone"
      it reads yours first, then each person you oversee.
- [ ] A partner still on 2.19.1 sees a step task as a plain task; ticking it there earns nothing on the owner's phone.

## 4zy. Routes a pup makes and sends (2.19.1, both phones need it)
- [ ] Pup: Tracker → 🗺️ My routes → **🔴 Record**, walk a short loop, **Stop and use it** → name it → it's listed
      with its map. **📂 GPX** with a file does the same (the name comes from the file if it has one).
- [ ] ✏️ Rename and 🗑️ Delete work. On the pup's phone there's no "Make a task".
- [ ] **📤 Send** → the request form opens with "A walking route I made" and the route → add a message → Send.
- [ ] Owner: the request shows the route's map, **🐾 Make a task** and **💾 Keep in My routes**. Make a task → the form
      has the route and the name → Add → the request is approved and the pup gets the walk task.
- [ ] An owner still on 2.19.0 sees the request as text ("🗺️ A walking route for a task: …") and can answer it, but
      gets no route with it.

## 4zx. Walking routes (2.19.0, both phones need it)
- [ ] Owner: Add task → 🗺️ Walking route → **Record by walking it** → Start recording. Walk a short loop outside (the
      notification says "Recording a route"), tap the notification → **Stop and use it**: the task form comes back with
      the route drawn and its length. Add the task.
- [ ] Or **Import GPX** with a file from a hiking app: the route shows "from a GPX file".
- [ ] Pup: 🚶 on the task → the route, start (green) and finish. **Start walk**: "On the route ✓". Lock the phone and
      walk ~70 m away from the route for a minute: the phone buzzes 3 times and the notification says "Off the route".
      Back on the route: one short buzz.
- [ ] **Finish** → the result (distance, time, %, detours) → **Hand it in** with a message. The owner's **Check** shows
      the walk (the path only if the pup ticked "Let … see the path I walk") → Approve → points on both phones.
- [ ] A task set to count by itself at 85%: walking all of it gives "That counts 🎉" and the points at once.
- [ ] **Stop: I'm not safe** → saved, marked 🛑, Check in offered. **🗺️ Google Maps** opens walking directions.
- [ ] Tracker → 🚶 Walks lists them. With an older app on the other phone, a route task shows as a normal proof task
      there, and ticking it from the old app doesn't earn points on the owner's phone.

## 4zzd. Who's connected in the relay window (2.20.6, relay 2.9.10)
- [ ] Once PupRelay shows Relay 2.9.10, open the owner's app (the phone with the remote-control code saved) or tap
      Check on it. In the PupRelay window click "▸ Who's connected": each partner's phone by the name the app shows,
      yours as "Name (you)", with how long it's connected. The count above matches the phones you expect.
- [ ] A partner switches Wi-Fi ↔ mobile data: their old connection shows a moment as "left over" (grey), then goes.

## 4zzc. Syncing on mobile data (2.20.4, relay 2.9.8)
- [ ] Partner on mobile data (not Wi-Fi), app open: make a change on either phone. It says "Sent to …'s phone ✓"
      (sometimes after up to ~20 s while a dropped connection is replaced), not "Couldn't reach your partner…".
- [ ] Leave both phones a while (10+ min, screens off), then make a change: same result.
- [ ] If "Couldn't reach…" does show, it should change by itself to "Sent…" within a minute or two once the relay
      line is back. The relay window shows Relay 2.9.9 once it updated (2.20.5).
- [ ] 2.20.5: partner on mobile data, phone left alone 10+ min, then you send a change: within about a minute their
      card says either "Connected through the relay ✓" (they got it) or "Not connected now: changes wait at the
      relay" (the relay noticed their connection was gone), never a false "connected" for long. When they open the
      app or change something, it arrives within seconds.

## 4zzt. Pictures, GIFs and voice in chats (2.25.0, both phones need it)
- [ ] In a chat, tap the message box: Samsung Keyboard's GIF/sticker button (and Gboard's) sends a GIF into the chat
      box; it shows before sending and plays on the other phone.
- [ ] 📎 → Camera, Photo (pick one from the gallery) and Voice (record, stop, listen, send) all arrive on the other phone,
      also with its app closed (then it's there when it opens).
- [ ] Other text boxes (task title, notes) don't offer GIFs from the keyboard.
- [ ] 📎 → untick "Let <name> send me pictures…": their next picture shows as "not shown"; on their phone the buttons
      are grey with a note. Tick it again: works again.
- [ ] Unsend a picture: gone on both phones. Group chat: a member's GIF reaches the others through the hub.

## 4zzs. Proof files wait at the relay (2.24.7, both phones need it)
- [ ] With the checking phone's app closed (Live off), hand in a task with a voice recording and a photo. Then close the
      handing-in phone's app too (or switch on flight mode). Open the checking phone: the hand-in plays and shows at once.
- [ ] Hand in with no internet on the handing-in phone, then turn it back on and open the app: the files go out then.
- [ ] Checking phone on an older app: the hand-in still arrives and the files load as before (fetched from the phone).

## 4zzr. Proof files after a Wi-Fi change (2.24.6, the checking phone needs it)
- [ ] A partner hands in a voice recording or photo while the two phones are on different Wi-Fi: open it on the checking
      phone. It plays, or says "Getting it…" / "Couldn't reach…" until their phone is reachable, never "doesn't have it
      any more" while their phone still has it.

## 4zzq. Everything folds (2.24.5)
- [ ] With partners in two groups ("Their tasks"): both groups start folded; unfold one, change tab and back: folded.
- [ ] Routines, done or not: unfold one, change tab and back: folded. Tap to open still works.
- [ ] Check-in "Show all" (more than 5 partners) and the people "Show all" at the top go back to the short list.

## 4zzp. Tidy pages, Live notification stays (2.24.4, each phone on its own)
- [ ] Unfold something (Done, a person's tasks with three partners, Recent check-ins, a reward shelf, Not syncing?, the
      connection diary), go to another tab and back: it's folded again. With one or two partners, their task groups
      open again as they start. A routine folded by hand stays folded.
- [ ] Live on, app closed: swipe the "Live notifications are on" notification away. It comes straight back (Samsung
      with Android 14 or later). Turn Live off in Settings: it goes and stays gone. Other notifications swipe away as before.

## 4zzo. Proof photos stay on the pup's phone with more partners (2.24.3, the pup's phone needs it)
- [ ] On a phone with two or more partners: hand in a photo task to one partner, then use the app with another partner
      open for more than 6 hours (close and open it a few times). The one who checks it opens it later: the photo
      arrives, and on the pup's phone it still shows when opened from Handed in.
- [ ] A photo that really is gone (e.g. checked over 30 days ago) says "<name>'s phone doesn't have it any more", not
      "Couldn't reach … same Wi-Fi". With the other phone's app closed it says "Getting it…" and the photo comes as soon
      as that app is opened.

## 4zzn. IPv6 to the relay comes back by itself (2.24.2)
- [ ] At home on Wi-Fi, Settings → Stay in sync when apart → Connection diary says "IPv6 on this network: couldn't
      connect lately". Restart the relay computer's PupRelay (or wait for an update) and check again about 20 minutes
      later: the line is "connected over IPv6" again (it used to take 12 hours), with longer pings than IPv4's.
- [ ] Moving between Wi-Fi and mobile data still syncs as before.

## 4zzm. Pausing a step goal pauses the count (2.24.1, the phone that counts needs it)
- [ ] The pup starts counting a step goal and walks a bit. The one who leads it pauses the task for an hour (or approves
      the pup's request to pause it): within seconds the pup's phone says "Step counting paused at …", the task shows
      ⏸️ Paused at …, and walking on doesn't add steps.
- [ ] The same with the pup's app closed (phone in a pocket): open it after walking some more; the count is the one from
      when the pause was made.
- [ ] 👣 → Go on counting: it carries on from the kept number. Paused until a day: Go on counting is grey until then.
- [ ] Pausing everything or checking in red pauses the count too (it used to throw it away); Save the count still works.

## 4zzl. Switches follow the owner-and-pup rules (2.24.0, both phones need it)
With a partner you both lead with:
- [ ] Tasks shows "Yours to do" (from them) and "<name>'s tasks" (what you set for them), labelled from / for.
- [ ] Add a task: the dialog says "Add a task for <name>". On their phone it has no Edit, ⏸️ or ×, only 🙋.
- [ ] They tick it: points go to them. You tick one of theirs: "Mark done for <name>?" and it's locked.
- [ ] A photo task: only they hand it in, you check it. A task with "Can't be done before": neither of you can tick it early.
- [ ] They 🙋 ask to pause it; you approve; it moves on their phone too.
- [ ] Rewards: one you add says "For <name>", has no Ask button for you; they tap Ask for it, you approve, their points go.
- [ ] Goals and routines: only the one who set them edits, pauses or marks stages; the points go to the other.
- [ ] Missed tasks agreement (agree it new, or "Agree again" on an old one): a missed task costs the one it was for; only
      the one who set it can forgive it. Deductions: either can deduct from the other, within the agreement.
- [ ] Click myself needs an agreed self-click price.
- [ ] Older tasks from before the update show for the right person on both phones (for whoever was doing them).

## 4zzk. No more "late" for something that isn't there (2.23.3, only the phone that shows it needs it)
- [ ] The number on Tasks and "⏰ 1 late" by a partner's name are gone when nothing late is listed on the Tasks page.
- [ ] A routine step left undone today still says late until the day is over; a late one-off task stays late until it's done.
- [ ] The morning after a routine day with an undone step: yesterday's routine reminder isn't in the notification shade.

## 4zzj. Walking with the phone in a pocket (2.23.2, only the walker's phone needs it)
- [ ] First recording or walk after the update: "Phone in your pocket?" once. Open settings opens Pup Tracker's page (Battery ->
      Unrestricted). With Unrestricted chosen it isn't asked.
- [ ] Power saving on: the app says so before starting.
- [ ] Music on, screen off, phone in a pocket for 20+ minutes: the route has no straight jumps, nothing was stopped.
- [ ] A walk with spoken directions on and music playing: the music gets softer for each direction and comes back after it
      (a podcast may pause instead).

## 4zzi. The tour shows every page (2.23.1)
- [ ] Settings → 🐾 Show the tour: the ring sits evenly round each button at the bottom, also Tasks (left) and More (right).
- [ ] Each step opens its page and lights up what it talks about; Next stays in the same place. Phone's Back = one step back.
- [ ] The last card ticks what's done; tapping Live notifications or the relay opens that part of Settings.

## 4zzh. GPX files listed in the app (2.23.0)
- [ ] Tracker → My routes → 📂 GPX: the app explains, Continue opens Android's "All files access" page for Pup Tracker;
      switch it on, go back: the list appears by itself. From then on the button opens the list at once.
- [ ] Files from Downloads, other folders and an SD card are there, newest first. Tapping opens and folds each route.
- [ ] **Keep in My routes** asks for the name; in a task (Import GPX) **Use this route** fills in the route and a title.
- [ ] Not switching it on: "Not switched on", with **Pick a file** as the way out.

## 4zzg. The walking view (2.22.0, only the walker's phone needs it)
- [ ] Start a walk outside: the path runs out ahead of you. Stand still and turn around: the view turns with you, right
      away and the right way round, with the phone flat and held up. Walk: the ground moves towards you.
- [ ] The sign counts down to a bend and says left/right as it really is. On a straight stretch the path points straight up
      the screen within half a minute, even if the compass was off at first (try near a car).
- [ ] 🗺️ shows the whole map, 🧭 goes back; it remembers which one. The arrow on the whole map turns with you.
- [ ] Walk well off the route: it zooms out, a red trail, a yellow line back, and the sign's arrow points to the route.
- [ ] Start a walk away from the route: the sign says "Start …" and points there.
- [ ] 🔊 on, phone in a pocket with the screen off: it says each bend before it and at it, and the finish.
- [ ] Record a route: your trail stretches out behind you.
- [ ] Tracker → My routes → "Show distances in": feet and miles / metres and km change everywhere on this phone.

## 4zzf. GPX files open in the right folder (2.21.1)
- [ ] Tracker → My routes → 📂 GPX: the file picker opens in Downloads the first time. Pick a GPX from another folder: next
      time, there and in the task form's **Import GPX**, it opens in that folder (Samsung's picker too).
- [ ] Task form → Walking route → "Use one of My routes…" (shown once a route is kept) fills in the route and a name.

## 4zze. Waiting requests, short pauses, whole routines, forgiving (2.21.0, both phones need it)
Needs an active "Missed tasks" agreement.
- [ ] Sub: 🙋 on a task due soon → Pause → Send. The owner doesn't answer. After the deadline the task is still open on
      both phones ("It isn't missed while this waits"), no points came off, no "missed" notification came.
- [ ] Owner: **Pause it** after the deadline → it moves as asked. Or **Decline** → the sub has an hour; then it's missed.
- [ ] Pause for "Some hours and minutes" (asked, and with the owner's ⏸️): the preview shows the new time; a daily
      task is back at its usual time tomorrow.
- [ ] Routine card: 🙋 (sub) / ⏸️ (owner) pauses the whole routine, for hours today or until a day. The card says "The
      whole routine is paused until …"; **Bring it back now** works; the streak is as it was.
- [ ] Owner: Forgive → **Open it again** (points back, can be done late) and **Count as done** (points back plus the
      task's points, listed under Completed, locked for the sub).
- [ ] A missed task shows "leaves this list in … h" and is gone a day later on both phones; the points stay off.

## 4zzb. Routine reminders after finishing (2.20.3)
- [ ] Settings → Reminders → "1 day before". Finish today's routine early: no "routine due in 1 day" notification comes
      at today's routine time. Tomorrow's routine still reminds on its own day. A routine on, say, Mondays only can
      still remind the day before.

## 4zza. Pausing tasks and routine steps (2.20.2, the owner's phone needs it)
- [ ] Pup: 🙋 on a routine step (e.g. Shower) → "Pause it for a while" is available (with a note that it changes the
      routine) → Back on a day → Send. The step shows "🙋 Asked to pause it until …".
- [ ] Owner: **Pause it** → "The routine goes on without this step…" → the step disappears from today on both phones,
      the routine card says "⏸️ Shower is paused until …", and finishing the other steps keeps the streak.
- [ ] Owner: **Bring it back now** → the step is back today. On the day it's due back it returns by itself.
- [ ] Owner: ⏸️ on a normal task → Back on (today is refused) → Pause → "Opens …" and it can't be ticked before then.
      ⏸️ on a routine step pauses that step the same way. The pup has no ⏸️ buttons.
- [ ] A routine step asked "Take it off for good" → approving removes it from the routine (the only step can't be).

## 4zw. Asking about a task (2.18.6, both phones need it)
- [ ] As the pup, 🙋 on a task → Pause it, Back on a day → Send: the task shows "🙋 Asked to pause it until …". On the
      owner's phone the request says "⏸️ Pause “…” until …" with **Pause it**; approving moves the task to that day
      ("Opens …") on both phones and it can't be ticked before.
- [ ] "Take it off for good" → owner taps **Take it off** → gone on both phones. "Change it" (needs a few words) →
      **Approve and edit** opens the task's editor. A routine step only offers "Change it".
- [ ] An owner still on 2.18.5 sees the request as text and can answer it (nothing changes on its own then).

## 4zv. A pup's self-click price follows them (2.18.5)
- [ ] On a phone that is the pup in one relationship (owner leads) and paired as equals with someone else: in the
      equals relationship "Click myself" is greyed out and says "As <owner>'s pup, you click yourself with <owner>…"
      (or "…wait until you and <owner> agree a price" without an agreement). With the owner it works at the agreed price.

## 4zu. Relay 2.9.7 (2.18.4)
- [ ] Within ~8 h (or when a phone with 2.18.4 connects) the relay window says relay 2.9.7; phones still sync and the
      remote control (Settings → Run this relay yourself?) still shows the status.

## 4zt. A message on any done task (2.18.3, both phones need it)
- [ ] Tick an ordinary task: the "Good job" toast has "💬 Add a message"; tapping it opens the message box. Save: the
      message shows under the done task ("💬 You: …") and on the partner's phone with your name.
- [ ] The partner taps 💬 on the same done task and adds theirs: both show on both phones. Change and Remove work.
- [ ] The same with a routine step.
- [ ] A partner still on 2.18.2 keeps syncing (they just don't see the messages).

## 4zs. Messages on tasks (2.18.2)
- [ ] Hand in a proof task with a message: the task shows "💬 You: “…”" while it waits; the partner sees it with your name.
- [ ] Approve it with a message: the completed task shows both lines ("💬 …" and "✅ …") on both phones, also for a
      routine step.

## 4zr. Update checks every 8 hours (2.18.1)
- [ ] After the next release: a phone that last checked more than 8 hours ago shows "Update ready" when the app is
      opened or brought back to the screen (no restart needed).

## 4zq. IPv4 or IPv6 (2.18.0, relay 2.9.6)
- [ ] Once the relay PC says "Relay 2.9.6": its log has "Phones are told this relay also answers on IPv4 and IPv6".
- [ ] On mobile data, Settings → Stay in sync when apart → Connection diary: "On mobile data. Relay: connected over
      IPv6 (or IPv4), pings every … min. IPv4/IPv6 on this network: …". Over a day or two the pings should climb;
      a screenshot after a night with Live on, plus Settings → Battery → Pup Tracker, shows whether it helped.
- [ ] Letters, pause and check-ins still arrive within seconds both ways, on Wi-Fi and on mobile data.
- [ ] A partner still on 2.17.x keeps syncing normally through the new relay.

## 4zp. Welcome tour (2.17.1)
- [ ] A new install (or a phone where the app was never opened): the tour starts by itself, Back/Next/Skip work, the
      spotlight sits on each tab, "Pair now" opens Settings at pairing. Only then Android asks about notifications.
- [ ] Settings → 🐾 Show the tour plays it again. An update from an older version doesn't start it.
- [ ] Profile → Look → Celebrations: picking one bursts in the middle of the screen (no "Try it" button any more).

## 4zo. Look and motion (2.17.0)
- [ ] Profile → ✨ Look: each background recolours every screen (try Soft light: status bar icons turn dark; Tasks,
      Rewards, Check-in, Agreements, Settings, a dialog and the chat all readable).
- [ ] Accent colours and "your own color" (slider); cards Glass/Flat/Outlined; corners; text size Larger.
- [ ] Tick a task: paws burst and it slides away, points roll up. Use a reward now: it unwraps in the middle.
- [ ] App icon → Heart: after a few seconds the home screen/app list shows the heart (put it on the home screen again
      if it vanished there). Discreet shows "Checklist". Back to Paw.
- [ ] Animations off (or Android's "Remove animations"): nothing moves, everything still works.

## 4zn. Start days and "can't be done before" (2.16.0)
Both phones need 2.16.0 (an older app doesn't know the lock and would let it be ticked; the owner's phone then
doesn't count that tick).
- [ ] Owner: add a task due tomorrow, tick **🔒 Can't be done before a set time** (it fills in tomorrow 12:00 AM). Both
      phones show 🔒 and "Opens tomorrow", no tick box; the widget's Done says "Not yet". The owner can still Edit it.
- [ ] Change the time to later today: "Opens at …". After that time it can be ticked as usual.
- [ ] Add a routine with **Starts** tomorrow: the card says "🗓️ Starts tomorrow", nothing to tick today; tomorrow its
      steps are there.
- [ ] An existing routine made today: Edit → Starts tomorrow → today's steps go away (unless already done).

## 4zm. Seen alerts and the Check-in count (2.15.2)
- [ ] When a partner checks in yellow or red, the Check-in tab gets a count and the banner shows. Tap **Seen**: the
      count drops at once (other things waiting there, like unread messages, still count). The dot by their name stays.

## 4zl. Relay window and a hand-made port forward (relay 2.9.5)
- [ ] After PupRelay.exe shows "Relay 2.9.5", and a phone on mobile data is connected: step 2 "Your router" says
      "✓ Phones reach the relay from the internet" in green instead of the orange "Couldn't find automatic setup".

## 4zk. Connection diary and battery (2.15.0)
- [ ] Settings → Stay in sync when apart → **📊 Connection diary**: a table with Today and the last days. Under it,
      "Relay: connected, pings every N min".
- [ ] Send a check-in from the partner: Letters received goes up by one, and Data received by a few KB (Refresh).
- [ ] With Live notifications on, leave the phone overnight. Next morning: "Times Pup Tracker woke the phone" should
      be small (a handful, not hundreds), and "pings every" should have climbed to 18 or 25 min. Send Claude a screenshot
      of the table, together with Settings → Battery → Pup Tracker.
- [ ] Turn Wi-Fi off and on again: a sync still arrives each time. The next day, the pings on home Wi-Fi start at what
      they reached before instead of 8 min.
- [ ] Start counting over → the table starts from zero.

## 4zj. Wrong phone clocks (2.14.2)
Only if you want to try it (it needs a clock set by hand, and the app shows its ⏰ warning meanwhile):
- [ ] Phone B: Settings → Date & time → automatic off, set the time 30 minutes back. Both phones: edit the same task
      one after the other (A first, then B). After syncing, both show B's version.
- [ ] Phone B, clock still back: pause, then unpause. Phone A shows each at once.
- [ ] Put automatic time back on.

## 4zi. Folding routines, scrolling task lists (2.14.1)
- [ ] Tap a routine's name or ▾: it folds to one line (name, time, progress, streak). Close and reopen the app: still folded.
- [ ] Tick the last step of a routine: it folds on its own and shows "✨ 5/5 today". Open it: it stays open today.
- [ ] Edit on a routine still opens the editor (doesn't fold it).
- [ ] With many open tasks (or Everyone with several people): your list, each person's list and the routines stop at
      about two thirds of the screen and scroll inside.

## 4zh. Saved rewards, gifts, use-by (2.14.0)
Both phones on 2.14.0.
- [ ] Owner/pup: the pup asks for a reward with "🎟️ Save it for later" ticked; the request shows "🎟️ for later".
- [ ] The owner approves: a use-by date can be picked (or left empty). The pup's points go down once, and the reward
      sits in 🎟️ Saved rewards on both phones; the owner's card says "Waiting for … to use it", with no buttons.
- [ ] Days later the pup taps **Use it now**: the owner gets "🎟️ … is using a saved reward"; the ticket moves to
      Treats enjoyed on both phones; points don't change again.
- [ ] The pup taps **Hand back** on another saved ticket: the points come back once, on both phones.
- [ ] A ticket with a use-by date: the pup gets a reminder at 10:00 the day before; after the date it disappears from
      Saved rewards and its points come back.
- [ ] **🎁 Gift one** (either person): pick a reward or type one, add a note. The partner gets "🎁 … gave you a
      reward"; it's in their Saved rewards with the note and costs nobody points.
- [ ] Both leading: Redeem asks "Use now" or "🎟️ Save for later"; saving tells the partner "🎟️ … saved a reward for later".
- [ ] Tapping any of these notifications opens Rewards at Saved rewards.

## 4zg. No edits once done, Completed "Keep for", scrolling lists (2.13.8)
- [ ] A one-time task that's done (by the pup or the owner) has no Edit button. The pup unticks their own: Edit is back.
- [ ] A daily task done today: its next copy shows "Opens tomorrow" and has no Edit until it opens.
- [ ] Tasks → Completed → "listed on this phone for" 1 day: older ones leave the list; points don't change.
- [ ] With several partners on Everyone: Completed, Recent check-ins, Messages and other long lists stop at about two
      thirds of the screen and scroll inside, with a thin bar; short lists look as before.

## 4zf. Locked tasks, check-ins "Keep for", one-line colours (2.13.7)
- [ ] Owner ticks off one of the pup's tasks: it asks first ("Once you mark it done it's locked"). Afterwards the box is
      grey with "🔒 Locked" on both phones; neither can untick it. Same for a routine step and a proof task the owner
      approved. The pup ticking their own task can still untick it.
- [ ] A repeating locked task: the next copy shows up and can be done as normal.
- [ ] Check-in → Recent check-ins → "Check-ins stay on this phone for": pick 1 day; older ones leave the list. The
      colour strip still shows the last two weeks.
- [ ] Home: Green / Yellow / Red sit on one line, also with the ✓ on one of them.

## 4ze. More notifications (2.13.6)
- [ ] App closed, Live notifications on. The pup finishes a task: the owner gets "✅ … finished a task". The owner
      ticks one off for the pup: the pup gets "✅ … marked your task done". A routine: one "🌅 … finished a routine"
      when every step is done, not one per step. A task with proof: only "✅ … approved your task".
- [ ] The owner changes or removes a task, adds a reward or goal, forgives a miss, sends points with a message: each
      has its own notification. The pup agrees to or withdraws from an agreement, takes a break and comes back: the
      owner hears each. Tapping a notification opens the right screen.

## 4zd. Clearer private notifications (2.13.5)
- [ ] Settings → Notification text: **Private**. With the app closed and Live notifications on, have your partner
      give you a task, approve and send back a hand-in, answer a request, send a message: each notification says what
      it is and who ("🐾 New task from …", "✅ … approved your task", "↩️ … sent a task back", "💬 Message from …"),
      not "Something new from …", and never the task name or message.
- [ ] With **Show the task name**, the same notifications show the title and the task or message.

## 4zc. Clicks with the app closed play the clicker (2.13.4)
- [ ] With Live notifications on and the app closed, have your partner click you: the notification plays the
      **clicker**, not the phone's normal notification sound (also on a phone that had Live notifications before 2.5.11).
- [ ] Android settings → Apps → Pup Tracker → Notifications: one "Clicks" category (the old one is gone).

## 4zb. Nothing is late before it could be done (2.13.3)
- [ ] In the evening, the owner adds a morning routine (due by a time already passed today): the card says it starts
      tomorrow, no step shows Late, no points come off (even with a Missed tasks agreement). Tomorrow it works as usual.
- [ ] Add a daily task with a time already over today: the toast says "first one Tomorrow …".
- [ ] A one-off task given a past time: listed as Earlier, can be done, never missed, no "late" badge.

## 4za. Sharing the app (2.13.2)
- [ ] Settings → **Share Pup Tracker**: **Share the download link** opens the share sheet with "Pup Tracker for
      Android: https://github.com/…/PupTracker.apk" and the install note; **Copy link** says "Link copied."
- [ ] Send it to a phone without the app (a friend's, or your own after uninstalling a spare): tapping it downloads
      PupTracker.apk; opening it installs 2.13.2 or newer (allow the browser once; Samsung: Auto Blocker off).

## 4z. Setting up a relay from the phone; relays follow app updates (2.13.1)
- [ ] Settings → Stay in sync when apart → **Set up or test a relay computer**: six numbered steps. **Send the link to
      my computer** opens the share sheet with the GitHub link; **Copy link** says "Link copied."
- [ ] Follow the steps on a Windows PC that never had PupRelay: the zip from the link, Extract All, PupRelay.exe opens
      (More info → Run anyway if asked), Set it up for me works, the address checks ✓ from the phone.
- [ ] Update the app (2.13.1 → the next one): within about 5 minutes, without opening the app, the relay log says
      "A phone has a newer app (…)" and, if a newer relay is out, "Restarting into relay …".

## 4y. Updates from GitHub, and PupRelay updating itself (2.13)
- [ ] **Check for updates** with the relay computer off (or on mobile data without a relay): it still finds the newest
      version (from GitHub). Since 2.16.1 there's no "Also look on GitHub" box; with the relay on, only the relay is asked.
- [ ] Install an update that came from GitHub: Android asks as usual; on Samsung, Auto Blocker steps as before.
- [ ] PupRelay.exe (2.9.1 or newer) on a Windows PC: the window shows "Relay 2.9.1 · Up to date (checked …)" a few minutes
      after it starts. When a newer relay is published, within 8 hours (or right after a phone with the new app opens
      it) the relay log says "Downloaded relay …" then "Restarting into relay …", and phones reconnect by themselves.
- [ ] Untick **Keep the relay up to date by itself**: the window says a newer relay is out but doesn't install it.

## 4x. Several relays, and whose relay it is (2.12)
- [ ] Two phones on two different relays (each typed its own): Settings → Stay in sync when apart on each shows
      "Connected to …" for both relays, and a click or a Tracker look arrives within seconds. Switch either relay
      computer off: it still works through the other.
- [ ] A phone with no relay pairs with you: it takes yours and says "<your name>'s relay computer: this phone uses it
      with <you>, and with others only if <you> allow it". It can't make an invite for someone new ("belongs to …").
- [ ] On the relay owner's phone, tick **Partners may use my relay with their other partners**: within a minute (both
      apps open) the other phone can make an invite. Untick it: it can't again.
- [ ] Unlink that partner: their relay disappears from the other phone's Settings.
- [ ] With 3+ partners on different relays: Settings shows "Meeting relays: A → …, B → …" and every partner shows
      "connected through the relay now".

## 4w. Tracker: location sharing (2.11)
- [ ] More → Tracker on both phones: "No location-sharing agreement yet" → **Make one** → Agreements opens with
      "Location sharing" filled in → Add. The other phone agrees.
- [ ] Phone B: tick **Share my location with A**. Android asks for location (allow), then the app offers "Allow all the
      time" (choose it). The top bar shows **📍 GPS on**; the Live notification says "Connected · 📍 GPS on".
- [ ] Phone A: **📍 Find B**. B gets "📍 A is looking at your location", B's top bar turns **📍 GPS: Live**. Within
      ~15 s Google Maps opens on A with a pin named B at B's spot. Back in Pup Tracker: "Spot just now · ±… m".
- [ ] Close Pup Tracker on B (Live notifications on), walk somewhere, and on A tap **Open in Google Maps**: the newer
      spot. Try it apart (B on mobile data): it should still work through the relay.
- [ ] A taps **Stop looking**: within a minute B's tags go back to "GPS on" and Android's location icon goes away.
- [ ] B unticks sharing while A looks: A shows "B isn't sharing their location with you".
- [ ] B withdraws from the agreement: B's switch is off and stays off after agreeing again.

## 4v. After a yellow check-in (2.10.3)
- [ ] With a missed-tasks agreement: the sub checks in yellow. The Dom's banner says to talk, then decide; Tasks shows
      "💛 After a yellow check-in" with the sub's tasks due in the next day. The sub's tasks show "💛 <Dom> will decide".
- [ ] Dom taps **Still due** on one and **Can wait** on another: the sub gets "💛 <Dom>: still due" / "this can wait",
      and the tags change. Let the "still due" one pass its deadline: it's missed (points off). The other is excused.
- [ ] A task nobody decided on passes its deadline: excused, and the Dom's card asks **Let it go** / **Count as missed**.
      Count it: points come off on both phones and it locks.
- [ ] The sub calls red instead: nothing to decide, everything is excused as before.

## 4u. First dates and fair play (2.10.2)
- [ ] New weekly task on Fri only, due a Saturday: the toast says it starts the next Friday, and the list shows Friday.
      Edit the old "Walk outside of work" and save: it moves to its Friday.
- [ ] Weekdays task due on a Sunday: it starts Monday.
- [ ] A routine: tomorrow's steps show 🔒 "Opens tomorrow" and can't be ticked today.
- [ ] Sub's phone: turn off automatic date and time. Both phones show the ⏰ clock warning after a sync; turn it back
      on and it goes away on both.
- [ ] Sub (owner leads them): Settings → Restore a backup → "Your owner keeps this safe", nothing changes.
- [ ] With a missed-tasks agreement: let a task be missed, set the sub's clock back an hour, try to tick it: "missed".

## 4t. Repeats wait for their day, live proof photos (2.10.1)
- [ ] Tick a daily task: the toast says "the next one opens tomorrow", and tomorrow's copy shows 🔒 "Opens tomorrow"
      with no checkbox. After midnight it can be ticked (the Up next widget shows it within about 30 minutes).
- [ ] A weekly task (say Saturdays): after ticking it, the next one opens on Sunday and can be done any day that week.
- [ ] Tick a daily task a few days late: today's copy can still be done today.
- [ ] Proof task → 📸: only **Take a photo**; it opens the camera.

## 4s. Pack leaderboard (2.10)
- [ ] Dom with two subs (Dom leads both): make a group, both join. 🏆 in the group → Leaderboard on. Each sub gets
      "🏆 <Dom> started a pack leaderboard" and a gold bar in the chat; tapping either opens the board.
- [ ] Sub 1 joins, sub 2 taps No thanks: sub 1 sees only themselves; sub 2 sees nothing; the Dom sees sub 1 and
      "Not on it: <sub 2>".
- [ ] Sub 2 joins. Do a task each (and a bonus): after syncing, both see the same order with 🥇/🥈, points this week,
      tasks, streak and points to spend.
- [ ] A sub calls red: they show "🌙 Taking a break" at the bottom, no place. Back to green: back in the ranking.
- [ ] Leave the leaderboard: you stop seeing it and the others stop seeing you. Dom switches it off: gone for all.
- [ ] A group with someone who leads too ("we both lead"): the Dom can't switch the leaderboard on.
- [ ] Monday: points and tasks this week start from 0; points to spend don't change.

## 4r. Messages: chats, reactions, groups (2.9)
- [ ] Check-in → 💬 Messages: one row per partner with the last message, time and an unread count; the Check-in tab
      badge counts unread messages too. After updating, old notes count as read.
- [ ] Open a chat: your messages on the right (pink), theirs on the left, day dividers ("Today", "Yesterday").
      Write and send: it arrives on your partner's phone within seconds when both are online.
- [ ] Your partner opens the chat: "✓ Seen" shows under your last message on your phone.
- [ ] Tap their message → ❤️: the heart shows under it on both phones. Tap the heart chip again: it goes away.
- [ ] Tap a message → Reply, write something: the answer shows the quoted message on both phones.
- [ ] Tap your own message → Unsend for everyone → Unsend: it's gone from both phones. Any points it gave stay.
- [ ] ＋ → "Send a click with it" and 3 bonus points: the clicker plays on their phone, the bubble shows 🔔 and +3 pts.
- [ ] App closed, Live notifications on: a message shows "💬 Message from <name>"; tapping it opens that chat.
- [ ] With 2+ partners: 👥 New group, pick two people. Each gets "invited you to a group chat"; one joins, one says
      No thanks. Messages between you and the one who joined arrive both ways; the other never sees them.
- [ ] A member writes while your app (the group's) is closed with Live on: the other members still get it soon.
- [ ] Member: ⋯ → Leave. Group's maker: ⋯ → change who's in, End the group (gone for everyone).

## 4q. Notifications say who, open where to read; clicks aren't notes (2.8.1)
- [ ] App closed, Live notifications on: the partner clicks you. The notification says "🔔 Name clicked you".
- [ ] The partner sends a kind note: "💌 Kind note from Name". Tapping it opens Check-in on that partner, at Notes.
- [ ] A yellow check-in, a request, a new task: each says who, and a tap opens where it can be read.
- [ ] The permanent notification says "Connected"; with Wi-Fi and data off it says "Out of sync", and "Connected"
      again soon after they're back.
- [ ] Check-in → Notes shows no "Click!" entries (old ones are gone too), and Recent activity has no clicks. A note
      sent with the click box ticked, or with points, still shows.

## 4p. Fresh keys and secure web connections to the relay (2.8)
- [ ] Both phones on 2.8, same Wi-Fi: sync a few times. Everything still syncs (each connection now opens a fresh key).
- [ ] One phone on 2.8, the partner still on 2.7.x: syncing still works both ways (the 2.8 phone falls back by itself).
- [ ] After restarting the relay (stop-relay.ps1, then start-relay.ps1): relay\mailbox\tls.p12 appears after the
      first web connection. "Check on it" mentions connections that came as secure web traffic once there are any.
- [ ] On a network that blocks unusual traffic (work or school Wi-Fi, a hotel): the relay line still connects.
      With a router forward of outside TCP 443 → the PC's 48400, also on networks that only allow web ports.

## 4o. Answered requests leave the list (2.7.3)
- [ ] Ask for something; your partner declines (or approves): it leaves the Requests list on both phones, you get
      "Declined: …" (or "✅ Approved: …"), and Progress → Recent activity still shows it.

## 4n. Partner's points when you both lead (2.7.2)
- [ ] With a partner set to "we both lead": send a note with bonus points. The message says "… · Name has N now";
      Progress shows "Name has N pts" under the boxes and Rewards says "Name has N", before their phone syncs.
- [ ] Everyone view with several partners: each row says "you: X · Name: Y pts" for both-lead partners only.

## 4m. No repeated messages (2.7.1)
- [ ] Remove a few kind notes / clicks (or set Keep for to 1 day), close the app, have your partner sync, open the app:
      no "clicked you" or "New note" message for the old ones. A new click from your partner still shows one, once.

## 4l. Private relay (2.7)
The relay must run 2.7 (start-relay.ps1 or PupRelay.exe 2.7.0); relay-key.txt is next to it (PupRelay.exe: data folder).
Both phones on 2.7.0, remote-control code saved on the owner's phone (4k).
- [ ] Run this relay yourself? → Check on it: a box under it says "🔓 Open…" and "Right now: N connections with the
      key, M without". After a minute or so, M should drop to 0 (both phones reconnect with the key).
- [ ] Make it private → the warning → Make it private: "🔒 It's private now." Within a few seconds both phones show
      "Connected to … ✓ 🔒" under Stay in sync when apart. A check-in from the partner still arrives.
- [ ] Partner's phone: Check relay says "answered (… ms), and this phone has its key 🔒".
- [ ] A phone with an older app (or a third test phone without the key): its relay line says the relay is private and
      it has no key; App updates still finds the update.
- [ ] Share address with key → the share sheet shows `address#ABCD-…`. On a phone without the key, paste that into
      the relay box → Save → Check relay: ✓ with the key.
- [ ] Open it to everyone → "🔓 It's open…" again.
- [ ] PupRelay.exe: the "Who may use it" section shows the same: Private ticked, the key, Copy address with key, the
      remote-control code (Show / Copy).

## 4b. PupRelay.exe (Windows relay with a setup window)
Try this on a Windows computer that isn't already running the relay (or stop it first: `stop-relay.ps1`).
- [ ] Unzip `PupRelay-2.9.1-windows.zip` (from the GitHub release) into Documents, double-click PupRelay.exe (More info → Run anyway if Windows asks).
- [ ] Click **Set it up for me**, then Yes on the Windows prompt. Firewall shows ✓ Allowed.
- [ ] Router: ✓ forwarded, or "Couldn't find automatic setup" → **Do it myself…** shows this computer's address and the
      router's page. If the router didn't say the public address, type it in the box and click **Use it**.
- [ ] **Copy** the address, put it in one phone (Settings → Relay computer → Save → Check relay) **on mobile data**: ✓.
- [ ] Close the window: the paw icon stays by the clock; clicking it opens the window. Opening the exe again does the same.
- [ ] Sign out and in to Windows: the icon comes back by itself (if "Start when I sign in" was ticked).
- [ ] **Remove setup…**: says what it removed; the firewall rule is gone (`Get-NetFirewallRule -DisplayName "Pup Tracker relay"` finds nothing).

## 5. Sending results back

Tell Claude which items failed and what you saw. If a sync fails, the message under **Settings → Sync now** helps. Screenshots are fine; nothing else needs to be collected.
