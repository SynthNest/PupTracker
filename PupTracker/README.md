# Pup Tracker — Android (v2.5.2)

A puppy-themed routine tracker for one person, two partners, or several. It is a native Android app that wraps a local
web UI in a locked-down `WebView`. Everything is stored on the phone. Paired phones sync directly
over the same Wi-Fi network, and optionally straight over the internet when apart. There is **no account, no cloud
server and no third-party service**.

## Features
- **Several partners (2.0):** a phone can pair with up to 8 partners. A sub can have several Doms, a Dom several subs,
  and two switches can both lead. Each pairing is its own **private relationship**:
  - A partner only ever receives what's between the two of you. Sam never sees Alex's tasks, notes, points or check-ins.
  - Your role is chosen **per pairing**: you lead, they lead, or you both lead. You can lead one partner and follow another.
  - **Points and rewards are per relationship:** each Dom has their own balance and reward shop for you.
  - Everything shows on the same pages, merged. With more than one partner, each item has a small label:
    "from Alex" (they lead), "for Sam" (you lead) or "with Kit" (you both lead).
  - **Switches follow the same rules (2.24.0).** When you both lead, each of you leads what you set for the other: a
    task, routine, goal or reward you add is for them, and what they add is for you. For each one it then works exactly
    as between owner and pup: only the one it's for does it, hands in proof and asks (🙋) to pause, change or take it
    off; the one who set it changes, pauses, removes, checks proof, ticks it off having seen it (then it's locked),
    marks goal stages and forgives. Tasks that open on a later day, missed tasks, yellow check-ins, rewards (asked for
    and approved), deductions and self-click prices work the same both ways. Tasks shows "Yours to do" and "<name>'s
    tasks", labelled "from" and "for". Things from before 2.24 are sorted out by themselves, the same way on both phones:
    for whoever has been doing it, else for the one who didn't set it; rewards from before stay for either of you. A
    "missed tasks" or "deductions" agreement made while you both led did nothing then, so it only counts once you've
    both agreed to it again. Both phones need 2.24; until the other one has it, their app still lets them do what it
    used to.
  - When you add a task, reward, routine, goal, note, letter or request, a **With** picker asks who it's for. It only
    lists partners where you're allowed to (a sub's phone offers tasks only for partners they lead). Check-ins and
    agreements can go to **Everyone**: each partner gets their own copy. **Red** always goes to everyone.
  - Settings lists your partners, each with Sync now and Unlink. **➕ Pair with someone else** adds one, with your role
    for that pairing. Unlinking one of several removes what you shared with them from this phone (they keep their copy);
    unlinking the last one goes back to "Just me", keeping everything, as before.
  - Name, look, pause and phone settings are yours and the same with everyone. Pausing pauses you with everyone.
- **Owner and pup roles:** when two paired phones choose different roles (Owner/Pet, Dom/sub, Handler/Pup…):
  - the **owner** sets up tasks and rewards, sees the pup's day, points and check-ins on the home screen, answers requests, gives agreed consequences, and can deduct points within an allowance the pup agreed to;
  - the **pup** earns the points, completes tasks and sends **requests** (a reward, permission, attention, or a task change). The pup can always pause, call red, decline a consequence, withdraw agreement, or unlink.
  - **Ask about a task (2.18.6):** 🙋 on any of the pup's open tasks (or Requests → A task or routine change → Which
    task?) asks to **pause it until a day** (up to 90 days), **change it**, or **take it off for good**. Approving does
    it on the owner's phone: a paused task moves to that day and can't be ticked before then (a repeating one's next copy
    falls on or after it); taking it off deletes it (points earned stay); "change" opens the task's editor. Older apps see the
    request as text.
  - **Routine steps (2.20.2)** can be asked to pause or taken off too. The change is made to the routine: a paused step
    isn't set out until the day it's back (the routine card says "⏸️ Shower is paused until …"), the rest of the routine
    and its streak go on; taking a step off removes it from the routine (not the only step: delete the routine instead).
  - **Pausing directly (2.20.2):** whoever sets the tasks has ⏸️ on every open task and routine step: pick the day it's
    back (up to 90 days). It works exactly like approving a pause request. On a routine, **Bring it back now** ends a
    step's pause early.
  - **For some hours and minutes (2.21.0):** a pause (asked for or done directly) can also be 5 minutes to 23 h 59 min:
    the deadline moves that much later, counted from the deadline, or from the answer if that's later. It can still be
    done sooner, and a repeating task's next copy keeps its usual time. Routine steps stay on their day (until 23:59).
  - **A whole routine (2.21.0):** ⏸️ (or 🙋 to ask) on the routine's card pauses all of it, for some hours today or until
    a day. The streak waits. **Bring it back now** ends it early; a step paused for longer keeps its own pause.
  - On your own, you can do everything. Paired phones with the same role keep equal controls.
  - **Roles are locked while paired:** once the phones are owner and pup, neither phone can switch roles. The role picker is greyed out, and a backup or "Reset to demo data" can't change a role either. To change roles, unlink and pair again (pairing always needs both phones and a code). Unlinking, or a phone that isn't paired, goes back to "Just me".
- **Clicker:**
  - The owner taps **🔔 Click** on the home screen to click the pup through the phone. Quick taps add up (×2, ×3…). A click can also go with a message and bonus points: ＋ in the chat → "Send a click with it".
  - The pup's phone plays the clicker, buzzes and shows who clicked. With Live notifications on, this works even while the app is closed or the phone is locked.
  - A click is just a click (2.8.1): it isn't listed with the kind notes or in Recent activity. A note sent with "click too", or with bonus points, is still a kind note.
  - The pup can **click themselves** for a price both agreed in Agreements ("Self-click price", 0–50 points per click). On your own, self-clicks are free.
  - Someone who is a pup in one relationship can't click themselves for free elsewhere (2.18.5): as equals ("we both
    lead") or on their own, "Click myself" is off and says to click themselves with their owner, at the agreed price.
  - When you both lead (2.24.0), self-clicks need an agreed price too, as for a pup.
  - Nobody can be clicked while they're paused.
  - Where clicks aren't free (the pup, or anyone with a self-click price), Settings → Sounds → **Test** plays the clicker
    only as a self-click at the agreed price, and the "task done" sound is the chime instead of the clicker (2.5.11).
- **Home-screen widgets (2.5.11):** touch and hold the home screen → Widgets → Pup Tracker.
  - **🐾 Pup clicker:** one tap clicks your pup, as fast as you like (quick taps go as one "×3" click). Tap the name
    under the paw to pick who; each clicker widget keeps its pick. Only people you may click are offered.
  - **Up next:** your next tasks and today's routine steps with due time and points. ✓ twice finishes one; 📷 opens
    the task's hand-in in the app; ⏳ is waiting to be checked. Settings → Home-screen widgets → **Show task names**
    off shows "Task" instead.
  - **Check-in:** green, yellow or red in one tap (red pauses everything, as in the app).
  - Taps go through the app's own rules (points, proof, pauses, agreements) even while it's closed: the app runs
    briefly without a screen, saves and syncs, then stops. Through a relay computer the click reaches your partner
    within seconds. The tap receiver isn't exported, so other apps can't click or check in for you.
- **App updates from your relay computer (2.5.12):** no store and no cloud. When the app is opened or comes back to the screen (at most every 8 hours since 2.18.1),
  it asks the relay whether there's a newer version and says so once; Settings → **App updates** can check and install
  any time. The app only installs an update that matches the size and SHA-256 the relay lists, is newer, and is
  signed with the same key as the installed app, and Android always asks before installing. To publish a version,
  bump `versionCode`/`versionName` in `app/build.gradle`, then run
  `powershell -ExecutionPolicy Bypass -File publish-update.ps1 -Notes "What's new"`: it builds the signed release,
  puts it in `relay\updates` and a copy in `dist\`. Releases are signed with the key named in `keystore.properties`
  (never committed). **Keep a backup of that key**: without it no phone can be updated again.
  - **From GitHub too (2.13):** every release is also published on the project's GitHub page
    (github.com/SynthNest/PupTracker/releases), and the app looks there as well as on its relays, so people who don't
    use the owner's relay still get updates. The same checks apply (size, SHA-256, newer, same signing key, Android
    asks); GitHub only sees that a phone asked. Since 2.16.1 the relay is asked first and GitHub only when no relay
    has an update to give (none set up, or not reachable); the "Also look on GitHub" box is gone.
    After an update the app asks once right away, which also tells its relays its new version (see PupRelay below).
  - **Samsung (2.5.13):** Auto Blocker stops every install that isn't from the Play Store or Galaxy Store, and no app
    can get around it. So on Samsung phones **Install** first asks the person to switch it off, opens that screen
    for them (Samsung asks for their fingerprint or PIN), carries on when they come back, and afterwards offers to
    open it again so they can switch it back on. The app never changes the setting itself.
- **Live notifications** (optional, in Settings): your partner's clicks, notes, requests, answers, consequences, deductions, new tasks, hand-ins and their answers, proposed agreements and yellow/red check-ins arrive as phone notifications, even with the app closed.
  - Each notification says who it's from ("🔔 Sam clicked you", "💬 Message from Sam"), even with the private wording; only what they wrote stays hidden unless you choose to show it. Tapping one opens the app on that partner, where it can be read: a message opens its chat, check-ins open Check-in, requests and tasks on Tasks, and so on.
  - The phone keeps listening for the partner on the local Wi-Fi, so Android shows a small permanent "Live notifications are on" notification and it uses a little battery. It says **Connected** while every partner can reach this phone (through the relay, or on the network without one) and **Out of sync** when not. Android 14 and later let you swipe it away; it comes straight back while Live is on (2.24.4). Turn Live off in Settings to remove it.
  - Works on the same Wi-Fi, and apart too when you use a [relay computer](#relay-computer-optional-24): the phone keeps one quiet connection to it, and the relay pings it every 8 to 25 minutes. The notification text follows your privacy setting, and quiet hours make them silent (except yellow and red).
  - **Connection fixes (2.5.15):** a router or mobile network can forget that connection without either end hearing it close. Before, the phone could take up to about 25 minutes to notice, and letters waited at the relay meanwhile. Now the phone checks just after each ping is due (about 1.5 minutes late at most) without waking any more often, starts over at once when a letter gets no answer (and sends it again), and reconnects straight away when it switches between Wi-Fi and mobile data.
- **Navigation:** a bar at the bottom with Tasks, Rewards, Check-in, Agreements, and More (Progress, Profile, Settings).
  - **Profile:** your name, picture, avatar, collar or ring, badge, accent theme, and your role.
  - **Settings:** pairing, taking a break, sounds, reminders, Live notifications and your data.
  - Leaving a page folds up everything you unfolded on it (sections, people's task groups and reward shelves, routines, "Show all" lists, "Not syncing?", the relay set-up, the connection diary), so it's tidy when you come back (2.24.4, 2.24.5). Groups and shelves start folded when there are two or more people; a single person's stays open. A pairing under way stays open.
- **Avatars:** pick a premade look (owner looks such as 👑 🦁 🐉 🗝️, or pup looks), a style (a collar for pups or a glowing ring for owners by default), a colour and a small badge. You can also **use your own photo**: it is picked with Android's photo picker (no storage permission), cropped to a small square on the phone, and shared only with your paired partner.
- **Separate points:** every point belongs to one person. In owner/pup mode only the pup earns and spends points.
- **Tasks:** create, edit and delete tasks with a due date and time, points and a note. Input is validated, and titles and notes are shown as plain text.
- **Repeats:** daily, weekdays, weekly on chosen days (every N weeks), or monthly. A repeat can have an end date. The next copy waits for its day (2.10.1): finishing today's daily task shows tomorrow's with 🔒 "Opens tomorrow", and a weekly one opens the day after the last one was due. Completing a task late skips the missed slots, and completing the same occurrence twice never creates two next occurrences. A repeating task's first date moves to its first chosen day when it's saved (2.10.2): a "Weekly · Fri" task saved for a Saturday starts the next Friday; "Weekdays" skips the weekend.
- **📍 Tracker: consensual location sharing (2.11)** (More → Tracker):
  - Needs a **Location sharing** agreement both agree to, and then each person switches on sharing *their own* location with that partner. Agreeing shares nothing by itself; switching it off always works at once, and is always okay. Withdrawing from the agreement (or changing its wording) switches everyone's sharing off until they switch it on again. Red check-ins and breaks don't stop it (so you can check on each other); unlinking does.
  - **📍 Find <name>** asks their phone where it is, about every 10 seconds while you look (a look ends after 15 minutes, or when you leave the Tracker). The first spot opens in **Google Maps** with a pin named after them; **Open in Google Maps** shows the newest. No API key or Google account is involved; Google Maps on the looking phone sees the spot.
  - The phone being looked for gets a notification each time someone starts looking ("📍 <name> is looking at your location"), shows **📍 GPS: Live** at the top of the app and on the Live notification ("Connected · 📍 GPS: Live"), and **📍 GPS on** while sharing with nobody looking. Its GPS runs only while someone looks, and stops about 45 seconds after.
  - Locations go straight between the phones on the same Wi-Fi, or through your relay as letters it never stores and can't read. Nothing is saved: no history, only the latest spot in memory, forgotten a few minutes after looking stops.
  - To answer while Pup Tracker is closed, the phone needs location set to **Allow all the time** (the app asks, with an explanation) and **Live notifications** on; otherwise it answers only while the app is open.
- **Fair play (2.10.2):** tomorrow's routine steps open on their own day; a missed task stays locked even if the phone's clock is set back (only a Done tapped on a notification or widget before the deadline counts); a sub can't restore a backup into a relationship their Dom leads (it would let an edited file add points); a reward the Dom approved can't be taken back by withdrawing on a phone that hadn't synced; the Dom's phone ignores points the sub's phone says it gave itself (anything but real streak bonuses and refunds), tasks it made up, and completions worth more than the task; and when a phone's clock is set by hand, both people see a ⏰ warning. Demo reset while paired adds no starter tasks.
- **Deadlines already over (2.13.3):** a repeating task whose first time has already passed starts at its next one
  ("first one Tomorrow 9:00 PM"). A one-off task given a time that's already over can still be done, but it isn't
  counted as late and is never missed under a "Missed tasks" agreement, nor is one whose deadline was moved into the past.
- **Points ledger:** points come from an append-only ledger, each entry belonging to one person, of completions, reopens, redemptions and adjustments. A double tap or two partners completing the same task can't award points twice.
- **Late means it's on the page (2.23.3):** a routine step only counts as late on its own day. One that was excused (a pause,
  a check-in, a request still waiting) leaves the count and the notification shade with the checklist when the day is over.
- **Wrong phone clocks can't undo a change (2.14.2):** every change is stamped later than the version it replaces,
  so the newest change wins on both phones even if one phone's clock is slow or was set ahead. This covers editing or
  removing tasks and rewards, your name/role/pause, and ticking a task again after undoing it. (Most other things
  already worked this way; points never depended on clocks.)
- **A message on any done task (2.18.3):** after ticking a task or routine step, "💬 Add a message" appears for a few
  seconds; the 💬 button on every done task does the same later. Each person can leave one message per task (change or
  remove it any time); it shows under the task on both phones with their name. Only its writer can change it.
- **Messages stay on the task (2.18.2):** the message written when handing in proof, and the one written when
  approving it, are shown under the task (and routine step) for good, with who wrote them; a hand-in waiting to be
  checked shows its message too.
- **Relay hardening (2.18.4, relay 2.9.7):** after a security exercise (about 30 attacks on a test relay, none got in):
  strangers can no longer lock the owner's remote control for everyone, a full relay drops silent strangers to let
  phones in, and a phone with an old relay key no longer locks out every phone on its internet address.
- **IPv4 or IPv6 (2.18.0, relay 2.9.6):** the relay tells phones both of its addresses (its public IPv4 and its
  lasting IPv6). On each network the phone learns separately how far apart the relay's pings may be over each one and
  uses the one that lets them be furthest apart (fewer radio wake-ups). A new network tries IPv6 first; where IPv4
  already manages the longest pings, IPv6 isn't tried; an address that can't be reached is skipped there for a while: 15 minutes after the first failure, then 1 hour,
  4 hours and at most 12 hours while it keeps failing; one success forgets it (2.24.2: a relay restarting or a phone
  that had only just joined Wi-Fi used to cost IPv6 for 12 hours).
  Settings → Connection diary says which one is in use and what the other one did on this network.
- **Welcome tour (2.17.1, every page since 2.23.1):** a new install starts with a tour of about three minutes. It opens
  each page and lights up the part it talks about, with a ring round the button that leads there: home, tasks, rewards,
  check-in, messages, agreements, progress, the Tracker (finding each other, My routes, following a route), profile and
  settings. Three steps explain why there's no company's server in between, and why Live notifications and a relay
  computer matter because of that. It ends with a checklist (pair, Live notifications, relay) that ticks off what's
  done and opens the rest. Skip any time; Settings → 🐾 Show the tour plays it again. Android's notification question waits until the tour is over.
- **Look (2.17.0):** Profile → ✨ Look, for this phone only: six backgrounds (Midnight, Deep ocean, Forest, Rose, Pure
  black, Soft light), eight accent colours or your own, card style (soft, glass, flat, outlined), corners, text size,
  celebrations (paws, hearts, stars, sparkles, none), animations on/off, a colour for each partner, and the app icon
  (paw, heart, bone, collar, or a discreet "Checklist"). Animations: buttons squish, sections slide in, dialogs rise,
  ticked tasks burst and slide away, points roll, the clicker ripples, streak flames flicker, a used reward unwraps.
  Android's "remove animations" setting turns them off too.
- **Start days and "can't be done before" (2.16.0):** a routine's form has **Starts**: pick a later day (say tomorrow,
  when today's was already done) and nothing shows or counts before it; the routine card says "🗓️ Starts tomorrow".
  A task's form has **🔒 Can't be done before a set time**: until then the task shows 🔒 "Opens tomorrow" (or "Opens
  at 6:00 PM") and can't be ticked off, handed in or done from a widget, on either phone; the owner can still edit it.
  On a repeating task only the first copy waits. The owner's phone also ignores a tick dated before that time coming
  from the pup's phone.
- **Less battery for staying in sync (2.15.0):** the phone remembers, for each network it has been on (home Wi-Fi,
  mobile data, ...), how far apart the relay may ping it there and which way reaches the relay, so moving between
  networks or Live notifications starting again no longer starts over with short pings for two hours. A relay that
  turned the phone away (private, wrong key, full) is asked again after 5 minutes, not every few seconds, and retries
  are spread out a little so phones don't all reconnect in the same second. A partner that relay letters don't reach
  and who hasn't been met for 6 hours costs a wake-up every 30 minutes instead of every 6 (every hour after 2 days);
  older apps still meet it. Relay 2.9.4 skips its ping when it just sent something anyway. **Settings → Stay in sync
  when apart → Connection diary** counts per day what syncing did (pings, connections, wake-ups, letters, data), only
  counts, kept for a week. The plan behind it: `CONNECTIVITY_PLAN.md`.
- **Locked when checked off (2.13.7):** a task (or routine step) ticked off by the owner, or approved after its proof was checked, is locked: nobody can untick it, on either phone, and an older app's "reopen" is ignored. The owner is asked first ("Once you mark it done it's locked"). A pup's own tick can still be undone (a slip of the finger). A repeating task's next copy opens as usual.
- **No changes once done (2.13.8):** a done task can't be edited (its Edit button goes away); a pup's own tick can be undone first, a locked one never. A repeating task's next copy can be changed once it opens. Routine edits never touch steps already done. **Completed** has "Completed tasks are listed on this phone for" (1 day to Always): it only hides older ones from the list; points and history stay.
- **Long lists scroll (2.13.8):** Completed, Missed, Recent check-ins, the people on Check-in, Messages, letters, requests, hand-ins, after-a-yellow, consequences, each agreement group, goals and Treats enjoyed show up to about two thirds of the screen, then scroll on their own with a thin bar.
- **Folding routines, scrolling tasks (2.14.1):** tap a routine's name (or its ▾) to fold it down to one line; it stays
  folded on this phone until opened again. A routine that's all done today folds on its own (✨ 2/2 today), unless you
  opened it today. Open tasks, each overseen person's tasks and the routines list also scroll on their own once long.
- **Rewards:** add, edit and delete your own rewards and redeem them with points. Redemption history appears under Progress.
- **Saved rewards (2.14):** a reward can be kept for later, like buying it in advance. When a pup asks for a reward
  they can tick "🎟️ Save it for later"; when you both lead, the same (2.24.0; before, Redeem asked "Use now" or "Save for later"). The points are
  spent when it's approved, and the reward waits as a ticket in **🎟️ Saved rewards** on Rewards until its holder taps
  **Use it now** (the partner is told, and it moves to Treats enjoyed). Only the holder can use it; the other person
  sees it ("Waiting for Rex to use it") but can't take it back. The holder can **Hand back** a ticket for a refund of
  its points. When approving, the owner can set a **use-by** date: the holder is reminded the day before, and an
  unused ticket then expires and its points come back. **🎁 Gift one** gives the partner a reward for free (from the
  reward list or your own words, with a note and an optional use-by). Tickets are per relationship. Both phones need
  2.14: an older owner app approves a "for later" request as a normal one.
- **Check-ins (traffic light):**
  - Green means all good, yellow means slow down, red means stop. Mood, needs (attention, reassurance, space, rest, structure, play, aftercare, to talk) and a short note are optional.
  - **Red is one tap from the home screen.** It pauses that person's reminders at once, with no questions asked, and shows the partner a banner after the next sync. Only that person can resume.
  - A check-in can be kept private, so it never leaves the phone. A 14-day colour strip shows how each of you has been, and an optional daily check-in reminder is available.
  - **Check-ins stay on this phone for** (under Recent check-ins, 2.13.7): 1 day to Always. Older ones leave the list and this phone; the last two weeks stay for the colour strip, and older yellow and red ones stay hidden so streaks keep skipping those days.
  - The Green / Yellow / Red buttons always sit on one line (on narrow phones "Red · stop" shows as "Red").
- **Messages (2.9, were kind notes):** Check-in → 💬 Messages lists a chat per partner (newest first, with unread
  counts, also on the Check-in tab). A chat opens full screen like a messenger: your messages on the right, theirs on
  the left, day dividers, and "✓ Seen" once they've read it.
  - Tap a message to react (❤️ 😂 😮 😢 👍 🔥 🥺 🐾, tap again to take it back), **Reply** (quotes it), **Unsend for
    everyone** (your own) or **Remove from this phone**. Bonus points a message gave are kept either way.
  - **＋** next to the message box: send a click with it (🔔, plays the clicker on their phone) and/or up to 50 bonus
    points, as kind notes could. Who may click or give points is unchanged.
  - **Group chats:** with two or more partners, **👥 New group**: a name and who's invited. Each person is asked and
    decides (Join / No thanks) and can leave any time; only after joining do the others see their name and messages.
    Your phone passes messages between them (no server), so it should be on with Live notifications for them to arrive
    quickly; it only passes on what each person wrote themselves. Only you can change or end the group. Clicks and
    points stay in one-to-one chats. Everyone in a group needs 2.9.
  - **Pack leaderboard (2.10):** in a group of people you lead, 🏆 → **Leaderboard on**. Each sub is asked and
    decides (Join / No thanks) and can leave any time. Those who join see each other ranked by points this week
    (🥇🥈🥉, ties go to more tasks), with tasks done this week, their streak and points to spend. Nobody sees the board
    unless they joined it, and they only see others who joined. It starts fresh every Monday. Someone on red or
    paused shows as "taking a break", without a place. The numbers come from the Dom's phone, so nobody can change
    their own. Everyone needs 2.10.
  - Each phone keeps messages for as long as its owner picks (**Messages stay on this phone for**: 1 day to Always).
  - **Pictures, GIFs and voice messages (2.25.0):** 📎 next to the message box: **📷 Camera**, **🖼️ Photo** (Android's
    photo picker; no storage permission) or **🎙️ Voice** (up to 3 minutes). GIFs and stickers come from the phone's own
    keyboard (Samsung Keyboard, Gboard…): its GIF or sticker button works while typing in a chat. The keyboard does the
    searching; the app only gets the finished file and talks to nobody new. Photos are made into a fresh JPEG (nothing
    else in the file, such as where it was taken, goes along); GIFs and stickers stay as they are, up to 6 MB.
    You see it before sending and can add words. Files travel like proof: sealed through your relay (they wait there
    for a closed phone) or fetched from the other phone. In groups the hub's phone passes them on.
  - **Your choice per partner:** 📎 → **Let <name> send me pictures and voice messages**. Off: their words still
    come, pictures and voice messages show as "not shown", aren't kept, and their app tells them you've turned these off.
  - Files follow **Messages stay on this phone for**, and go when a message is unsent or removed from this phone. They
    never go to the gallery. Both phones need 2.25: an older app shows only the words ("📷 Photo", "GIF"…).
- **Agreements:**
  - **Rules and protocols** count only when both partners agree to the current wording. Any change asks for fresh agreement, and either person can withdraw at any time.
  - **Hard limits**, **soft limits** and **aftercare needs** belong to the person who sets them. They apply straight away, only that person can change or remove them, and the partner can acknowledge them.
  - **Consequences** are agreed in advance like rules, optionally with a point cost (0–50).
  - **Point deductions** (owner/pup mode): the pup agrees in advance to the most one deduction may take (1–50). The owner can then deduct with a reason, at most 3 times a day, never while either person is paused or after a yellow or red check-in. Withdrawing the agreement stops it.
  - Each agreement can have a "review together" date.
- **Consequences (opt-in punishments):**
  - Only a consequence you both agreed to can be given, with an optional reason. The other person can **accept** or **decline**, even after accepting, and never needs a reason. Declining returns any points.
  - The giver can **let it go** at any time.
  - Nothing can be given while either of you is paused or right after a yellow or red check-in, and at most three can be open at once. Calling **red** sets aside every open consequence for you and returns the points.
  - Accepting never takes the balance below zero.
- **Role names:** choose what the two roles are called on your phone: Organizer/Participant, Handler/Pup, Dom/sub, Owner/Pet or Trainer/Pup. Both people keep equal controls whatever the labels.
- **Progress:** streaks, a weekly summary, badges and an activity history. Recent activity shows ten rows and scrolls for more; **Keep for** (6 hours, 12 hours, 1 day, 3 days, 1 week, 1 month, Always or Don't keep) sets how long this phone keeps it. Each person picks their own; it only changes what's kept on that phone.
- **Personalization:** puppy avatar, collar colour, four colour themes and three completion sounds (a recorded dog-training clicker, chime, pop).
- **Countdown reminders** (the default): 1 hour, 30 minutes and 10 minutes before a task is due, then when it's due. They update one notification per task. You can still pick a single reminder time instead. On the owner's phone, the pup's tasks get one reminder when they're due.
- **Missed tasks** (optional, agreed in Agreements → "Missed tasks", 0–50 points):
  - A task that isn't done a minute after it's due is marked **missed**: it's locked (it can't be ticked any more), the agreed points come off, and a repeating task moves on to its next time. A "missed" notification says so, even with the app closed.
  - Only tasks due after you both agreed count. Points never go below zero.
  - Never while the pup is paused, or within a day of their red check-in: those tasks are excused and stay open.
  - **After a yellow check-in** (2.10.3) yellow means "slow down and talk": the owner (as switches, the one who set the task) gets a 💛 card in Tasks for each of the pup's tasks due within a day of it, and after talking taps **Still due** or **Can wait**. Undecided tasks are excused, as before; an excused one stays on the card for a week with **Let it go** or **Count as missed** (the agreed points come off and it locks, unless it was done since). The pup sees 💛 "Still due", "Can wait" or "<owner> will decide after you talk" on the task, and a notification when the owner decides. A new yellow means a new talk: its tasks come back to decide. Red still excuses everything.
  - **Not while a request waits (2.21.0):** a task (or routine) with a request to pause, change or remove it, sent before the deadline and not answered yet, isn't missed. If the other phone had already counted it, that's taken back once the request arrives. A "no" (or "I'll change it") after the deadline leaves an hour to still do it; taking the request back, or asking after the deadline, changes nothing. A routine step that waited all day is excused when the day ends.
  - **Missed tasks are listed for 24 hours (2.21.0)**, with how long is left. Without a decision they leave the list by themselves; the points stay off.
  - The owner can **Forgive** a missed task: the points come back, and either it opens again so it can be done late, or (2.21.0) it counts as done and earns its points. Either of you can withdraw the agreement at any time. On your own, you can agree with yourself.
  - A tick made in time on one phone wins over a "missed" recorded on the other before they synced.
- **Proof for tasks** (optional, per task): when setting up a task, ask for up to 5 **photos** and/or a **voice recording**, e.g. photos of the tidied room, or saying daily affirmations.
  - The pup can't just tick such a task. They tap 📸 to **hand it in**: take photos with the camera (or choose them), record their voice (up to 3 minutes, with playback), add a message. **Hand in** only works once everything asked for is there.
  - The owner is notified (also with the app closed, with Live notifications on), sees a **📸 Handed in** card on Tasks, looks at the photos full size and plays the recording, then **Approves** (the task is done and the pup gets the points) or **Sends it back** with a message, and the pup hands it in again. The pup can also take back a hand-in before it's checked.
  - The owner can still tick a proof task directly (say they saw it done), after a confirmation.
  - Handed in by the deadline counts as on time: it's never counted as missed, however long the check takes.
  - On your own, handing in completes the task. As switches, the one who set it checks it (2.24.0).
  - Proof photos are taken live with the camera (2.10.1): there's no "choose a photo", so an old picture can't be handed in.
  - Photos never go to the gallery and the app never uploads anything: the files stay in the app's private storage on the pup's phone and are copied to the owner's phone directly over your Wi-Fi, encrypted. They're kept while waiting to be checked and deleted 30 days after being checked (2.24.3: for every partner; before, a phone with more than one partner deleted the photos sent to the others after 6 hours); backups contain only the record, not the files.
  - The microphone is only used while you're recording, and Android asks first. Leaving the app stops a recording.
  - **Sent with the hand-in (2.24.7):** when you use a relay, the photos and recording also go out right away as sealed
    letters (only your two phones can open them). The relay keeps them for up to 30 days until the checking phone
    collects them, so they're there even if the pup's phone is off by then. Without a relay line at that moment they
    wait on the pup's phone (up to a week) and go when one comes up. Fetching from the pup's phone stays as the
    fallback, and an older app on the checking side just fetches as before. A file that has arrived is never replaced.
- **Routines** (Tasks → Routines; set up by the owner, or by you on your own): a checklist for the morning or evening, on the days you choose, all due by one time.
  - Up to 10 steps, each with its own points, and each can ask for proof (photos and/or a recording) like any task.
  - Each day's steps are set out as tasks the day before, so reminders, proof and the "Missed tasks" agreement work as usual. The phone gives one countdown for the whole routine, not one per step.
  - A **streak** (🔥) counts the days in a row on which every step was done. Today doesn't break it while it's still going. Days the pup was paused or checked in yellow or red, and steps that were excused or forgiven, never break it.
  - **Streak bonus** (0–50 points): given at 7 days in a row, three times as much at 30, and ten times at 100. Paid once per streak, even with two phones.
  - A routine can be set to rest for a while (the streak waits), changed (today's untouched steps follow), or removed (points already earned stay).
  - **Made after its time (2.13.3):** a routine made (or changed) after that day's time starts the next time it's on, so
    nothing shows up late. Changing the time to one that's already over moves today's steps no earlier.
- **Phone in your pocket (2.23.2):** walks and recordings go on with the screen off and while music plays; the phone's
  processor is kept awake for them, and only for them. Before one starts, the app says when something on the phone would stop
  it: battery set to "Restricted", or power saving that switches GPS off with the screen (every time), and once that a phone
  may stop apps to save battery. **Open settings** goes to the right page. Spoken directions turn the music down while they talk.
- **Walking routes (2.19):** a task can be a walk along a set route, checked by GPS on the walker's phone.
  - Whoever sets tasks adds the route in the task form: **Record by walking it** (the phone follows the GPS, also with
    the screen off, and makes the route from it) or **Import GPX** (from any walking or hiking app; a GPX file can also
    be shared to Pup Tracker). They choose how close still counts (25–100 m) and whether the walk is checked first or
    counts by itself at 75, 85 or 95% walked.
  - The walker taps 🚶 on the task, sees the route drawn (start, finish, how far, about how long) and taps **Start
    walk**. Android shows a "using location" notice while it runs; nothing is recorded before or after.
  - **Walking view (2.22):** while walking, the path lies on the ground ahead of you, tilted like a car's navigation. It
    moves as you walk and turns as you turn (the phone's compass, corrected by the way you're really going). Pink is
    the path ahead, green what you've walked, a flag the finish. A sign counts down to the next bend ("Left in 50 m").
    Off the route it zooms out, your detour is red and a yellow line goes back; before you've reached the route, the
    sign points to its start. 🗺️ under the compass switches to the whole map (north up, an arrow for which way you
    face) and back. Recording a route shows your trail behind you the same way. No streets or buildings: map pictures
    would have to come from a map company. The screen stays on while the view is open.
  - Distances can be shown in feet and miles or metres and km (Tracker → My routes, or before a walk); at first the
    app follows the phone's region. Each phone has its own choice.
  - Also shown: "On the route ✓" or "Off the route: about 70 m", distance, time and %. The phone buzzes when you've really left
    the route (more than ~30 seconds and ~60 m away, so crossing a street doesn't count) and again when you're back,
    also with the screen off.
  - **Stop: I'm not safe** stops at once, saves the walk marked that way, and offers a check-in. Pausing (or a red
    check-in) stops a walk too. **Cancel** throws it away.
  - The result: distance, time, how much of the route, whether the finish was reached, every detour (how long, how
    far), and warnings for faster than walking (a bike or a car), a fake-location app, or long GPS gaps.
  - It's handed in like photo proof (with a message) and checked by the other person, or counts at once when the task
    says so and the walk was honest. The other phone checks that rule too, so an edited phone can't claim a walk.
  - **Privacy:** the other person sees the summary. The exact path only if the walker ticks "Let … see the path I walk"
    for that walk. Routes are drawn by the app itself as lines, with no map pictures, so nothing is fetched from
    anywhere. **Open in Google Maps** (asked first) hands the route's points to the maps app for walking directions;
    Google Maps may pick slightly different streets between them, and the app's own check is what counts.
  - Tracker → **🚶 Walks** lists the latest walks with their maps.
  - **My routes (2.19.1):** anyone can keep routes on their phone (Tracker → 🗺️ My routes): **🔴 Record** one by
    walking it or **📂 GPX** to import one, then name it. A pup sends one with **📤 Send** (or Requests → 🙋 Ask → "A
    walking route I made", with an optional message); the owner sees the route on the request and taps **🐾 Make a
    task** (the task form opens with the route and its name; adding the task answers the request) or **💾 Keep in My
    routes**. Whoever sets tasks can also make a task straight from a kept route, or pick one in the task
    form ("Use one of My routes…", 2.21.1). **GPX list (2.23):** both GPX buttons list every GPX file on the phone
    (and its SD card) inside the app, newest first. Tap one to open it: its map, length and time, and the button to use
    or keep it; tap again to fold it. Android needs its "All files access" switched on for that (the app asks first and
    opens the page; before Android 11 it's the storage question). The app only looks for names ending in .gpx, never
    changes a file and sends nothing. Without it, one file can still be picked by hand. A GPX file shared to Pup Tracker by
    someone who doesn't set tasks goes to My routes. Kept routes stay on that phone only (up to 50); a sent route
    travels with its request.
  - **Steps on walks (2.20.0):** the phone's own step counter (a low-power chip that counts with the screen off) counts
    steps during a walk. The result shows them, and a stretch of 250 m or more covered with far too few steps (a car, a
    bike, a fake location) is flagged "Moved without steps". A walk set to count by itself only does when its steps
    were counted and nothing moved without them; otherwise the other person checks it. Android asks once for
    "Physical activity"; saying no only means walks are always checked. Only the number leaves the phone.
  - **Spoken directions (2.20.0):** tick "🔊 Say directions out loud" before a walk (remembered) and the phone says
    "Off the route. It's about 90 metres to the south." and "Back on the route." besides buzzing, with its own voice.
    Since 2.22 also the bends ("In about 45 metres, turn left.", "Now turn left.") and "The finish is just ahead.", also
    with the screen off or the app closed.
- **Step goals (2.20.0):** a task can ask for a number of steps (Add task → 👣 Step goal, 100 to 100,000), either
  checked by the other person or counting by itself once reached. The one doing it taps 👣 → **Start counting**; the
  phone counts from then on, even with the app closed, and the task shows "👣 Counting: 1,234". **Save the count**
  hands it in (with a message, like proof). **Pausing pauses the count (2.24.1):** when the task is paused (for some
  hours or until a day, also by approving a request to pause it), or the person pauses or checks in red, counting stops
  at the steps made until the pause was made, even if the app was closed when it arrived; steps taken in the break don't
  count. The task shows "⏸️ Paused at 1,234"; **Go on counting** carries on from there (after a pause until a day, once
  that day comes), and the count can still be saved or stopped. The owner's phone only accepts a
  completion backed by a count that reaches the goal. A task is a walking route or a step goal, not both.
- **Read aloud (2.20.0):** 🔊 next to Add task reads today's open tasks as the list shows them (yours, then each
  person you oversee by name, 2.20.1); 🔊 on a routine reads its steps (and which are
  done); 🔊 on an opened sealed letter reads it. Tap again to stop. It uses the phone's own text-to-speech voice
  (Samsung's or Google's, as chosen in Android's settings); leaving the app stops it.
- **Training goals** (Progress → Training goals; set by the owner): something to work towards in stages, in order, each worth some points.
  - The owner marks the next stage done when the pup gets there (on your own, you; as switches, the one who set the goal). The points go to the pup (the one it's for). **Undo last** takes them off again.
  - Editing keeps the stages already done; the stages still to do can be renamed, reordered, added or removed.
  - A reached goal becomes a 🏆 trophy among the badges.
- **Sealed letters** (Check-in → Sealed letters): write your partner (or, unpaired, your future self) a letter that stays sealed until a date and time, or until a training goal is reached.
  - They see the envelope (and its optional title) straight away, and get a notification when it can be opened. The writer can change or remove it until it's opened, and sees when it was.
  - The letter is stored on both phones while sealed; the app simply doesn't show it before its time.
- **Agreement reviews** (Agreements → Regular reviews): every 1, 3 (the default) or 6 months, each of you is asked to look over the agreements you've agreed to. For each: **Keep it**, **Change** (which asks the other person to agree again, as always), **Withdraw** or **Remove**. Keeping doesn't need fresh agreement. Either of you can change how often; a notification says when a review is due.
- **Reminders:**
  - Remind at the due time or up to 1 day before, with optional quiet hours.
  - Notification text can be generic (the default) or show the task title.
  - **Private** (the default) says what happened and who, never what was written (2.13.5): "🐾 New task from Rex",
    "💬 Message from Rex", "✅ Rex approved your task", "↩️ Rex sent a task back", "🙋 Rex asked you for something",
    "⚖️ Rex gave you a consequence", "📜 Rex proposed an agreement", "💌 Rex sealed a letter for you", "🔴 Rex called
    red" and so on. Your own phone picks these words, so a partner's app can't put anything else on your lock screen.
    **Show the task name** adds the task, message or request itself.
  - **Also (2.13.6):** "✅ Rex finished a task" (to their owner, or a partner as equals; a routine once, "🌅 Rex finished
    Morning", when every step is done), "✅ Rex marked your task done", "✏️ Rex changed a task" (with the new time),
    "🗑️ Rex removed a task", "💖 Rex forgave a missed task", "🦴 Rex gave you points", "🎁 New reward from Rex",
    "🎁 Rex used a reward", "🔔 Rex clicked themselves", "🎯 New goal from Rex", "📜 Rex agreed to an agreement" /
    "withdrew from an agreement", "⏸️ Rex is taking a break" / "▶️ Rex is back". Tapping one opens the right screen.
  - **Saved rewards (2.14):** "🎟️ Rex saved a reward for later", "🎟️ Rex is using a saved reward", "↩️ Rex handed back
    a saved reward", "🎁 Rex gave you a reward"; and a reminder the day before a saved reward's use-by date.
  - Notifications have **Done** and **Snooze 15 min** buttons (a task that needs proof has only Snooze: it's handed in in the app).
  - Reminders are restored after a reboot or an app update.
  - Completing, editing or deleting a task cancels its old reminder.
- **Pairing two phones (optional, in Settings):**
  - Pair two phones with a single-use 12-character code that expires after 10 minutes.
  - Tasks, completions, rewards, check-ins (except private ones), kind notes, agreements, consequences, requests, history and the pause state sync between the phones, encrypted end to end.
  - Either person can pause their own participation or unlink at any time, without the other's permission.
- **Backup:** export and import a JSON backup through the Android file picker. Imports are validated in full and either applied completely or not at all, and older v1 backups are still accepted.
- **Privacy:** Android cloud backup is disabled, the WebView can't make network requests, and there is no analytics.

## Build
Requirements:
- JDK 17
- Android SDK Platform 35 and Build-Tools
- Node.js 21 or newer (22 recommended), only for the JavaScript unit tests

The Gradle wrapper (Gradle 8.9) is included.

```bash
# JavaScript logic tests (no dependencies)
npm test

# Lint, JVM unit tests, debug + release APKs
./gradlew lintDebug testDebugUnitTest assembleDebug assembleRelease

# Instrumentation tests (needs a running emulator or connected device)
./gradlew connectedDebugAndroidTest
```

Build outputs:
- Debug APK: `app/build/outputs/apk/debug/app-debug.apk`
- Release APK: `app/build/outputs/apk/release/app-release-unsigned.apk`. It is unsigned unless signing is configured as shown below.

GitHub Actions (`.github/workflows/android.yml` at the repository root) runs the JavaScript tests, lint, the JVM tests and both builds on every push and pull request. You can download the APKs from the run's **Artifacts** section. Instrumentation tests need an emulator, so run them locally.

You can also open this folder in Android Studio and use **Build → Build APK(s)**.

### Release signing (optional)
1. Create a keystore once:

   ```bash
   keytool -genkeypair -v -keystore puptracker.jks -alias pup -keyalg RSA -keysize 4096 -validity 10000
   ```

2. Create `keystore.properties` next to `settings.gradle`. It is git-ignored, so never commit it:

   ```properties
   storeFile=puptracker.jks
   storePassword=...
   keyAlias=pup
   keyPassword=...
   ```

3. Run `./gradlew assembleRelease` to produce a signed `app-release.apk`. Keep the keystore safe: updates must be signed with the same key.

## Pairing two phones
Tap **🤝 Pair with your partner** on the home screen (or open Settings). Pick **your role with them** (I lead / they
lead / we both lead), then:

**We're together** (2.2): both phones on the same Wi-Fi, or one phone's hotspot.
1. Both of you tap **📱 We're together**. Each phone looks for the other.
2. When your partner's name shows up, **one** of you taps **Pair with …**.
3. Both phones show the same 6-digit number. If it matches, both tap **The numbers match**. Done: no address and no
   code to type.
4. The app then offers **Stay in sync when you're apart**. Saying yes on both phones while you're together is the
   easiest way to set that up.

The phones sync by themselves whenever something changes while both apps are open, and find each other's address on
their own. **Sync now** is there if you want it; **Not syncing?** on the partner card has the address field for
networks that block discovery.

How it works: each phone announces a one-time invite on the local network (mDNS) and looks for the other's. Anyone on
that network could see the invite, so it only lets a phone start a pairing, just like a far-away invite sent through a
messenger: the phones agree on a new key with a fresh key exchange and both people confirm the number (see "Pairing
from far away" below). A stranger on the same Wi-Fi who tried would produce a different number, or their own name.
Nearby invites are never accepted from the internet and expire after 15 minutes.

**Pair with a code instead** (every version): one phone shows a code and its address, the other types both. Use this
with a partner whose app is older than 2.2.

### More partners
Already paired? Settings → **➕ Pair with someone else**. Pick **your role with them** (I lead / they lead / we both
lead), then pair the same way (together, apart, or with a code). The new partner picks the
matching role on their phone. Each partner has their own pairing key, so one partner's phone can never read what you
share with another. A phone paired with several partners works with partners on older versions too: they just see
your relationship with them.

**With several partners (2.6):** the home card shows one line per person (their role, points, what waits for you, a
🔔 click button), the people who need you first; red and yellow check-ins are on top. The row of people above the
sections lets you show **everyone** or **one person at a time**: tap a name and every section shows only your things
with them (what you add goes to them). Each person has their own colour, used on their tasks, notes, shelves and
check-ins. Tasks are split into **Yours to do** (from someone who leads you, or shared) and **Their tasks** (one
foldable group per person you oversee, with what to check and what's late). The bottom tabs show how many things wait
for you. Red check-ins and pauses are never hidden, whoever you're looking at. Settings shows one short card per
partner, and the relay status groups partners by connection.

Some networks block devices from talking to each other, such as guest Wi-Fi with client isolation. Use a home network for syncing.
A phone's hotspot works too: one phone shares its hotspot and the other joins it.

### Pairing from far away
For when you're not together. Both phones need version 1.11 or newer and the app open.

1. Phone A: Settings → **🌐 We're apart** → **Make an invite**, then send it by any messenger. It works once and
   expires after 15 minutes. Switching to the messenger is fine: until the partner joins (or the invite runs out),
   Pup Tracker keeps itself awake and shows a "Pairing with your partner" notification, even with the screen
   locked (2.5.4/2.5.5). Before that, Android froze the app a few seconds after you left it, or the locked phone's
   processor slept through the half-minute meetings, so the phones met at the relay but one never answered.
   **Details (what each try did)** under the pairing status lists the last few tries on each phone, for when it
   doesn't get anywhere.
   With a relay computer, phone A waits at the relay nearly all the time and phone B goes there the moment it joins,
   so the number usually shows within a few seconds (2.5.7). While you compare the number the phones keep the
   connection busy, so a long call doesn't make the relay or a mobile network drop it (both phones on 2.5.7).
   **Taking more than a minute?** Phone B also offers **Send a reply too** (2.5.6). Send it back the same way; on
   phone A tap its link (or copy it and open Pup Tracker). From then on both phones also try to reach each other
   directly at the same moments, not only through the relay: the way pairing from afar worked in 1.11, before
   relays. The reply is signed with the invite, so phone A uses it without asking.
2. Phone B: **tap the link** in the message (2.5.3). It opens Pup Tracker at **Join Sam's invite?**, with the role
   that matches Sam's already picked: tap **Join**. Other ways that end at the same screen: copy the whole message
   and open Pup Tracker (it notices the copied invite), or long-press the message → Share → Pup Tracker, or paste it
   under **Got an invite? Paste it here**. The app always asks before joining; nothing joins by itself.

   About the link: messengers only make web addresses tappable, so when phone A has a [relay computer](#relay-computer-optional-24)
   (IPv4 or a host name) the invite is `http://<relay>/open#puptracker://join?i=…`. Everything after `#` stays on
   the phone (browsers never send it), so the relay doesn't see the invite; its page only hands the link to the app.
   Without a relay the message says to copy it (a `puptracker://` link alone isn't tappable in most messengers).
   The relay needs updating to 2.5.3 for the link (an older one just shows its plain page).
3. Both phones show the same 6-digit number. Call or video-chat and read it to each other. Tap **The numbers match**
   only if it's exactly the same; otherwise tap **Different** and make a new invite, sent another way.
4. Once both of you confirm, the phones are paired with internet sync on.

If phone B can't reach phone A directly, B shows a **reply** to send back; A pastes it, and both phones then try to
reach each other every half minute. The same limits as internet sync apply (see below): at least one phone needs IPv6
or a forwarded port, or one of you needs a [relay computer](#relay-computer-optional-24).

With a relay computer, the phone that has it should make the invite (its address is under **🖥️ Relay computer** on
the **We're apart** screen). The joining phone then meets it at the relay within half a minute, with no reply to send.

Why the number: the invite travels through a messenger, which could read it. The phones agree on a new key with a fresh
key exchange (P-256 ECDH) that never travels, and the number is taken from that exchange. Someone who copied the
invite and sat between the phones would end up with different numbers on the two phones (a one-in-a-million chance
per try, and an invite allows three tries). The joining phone commits to its key before it sees the other one, so
nobody can steer the number. Nothing is saved until both people confirm, and a "Different" on either phone stops both.

## Syncing when you're apart
**Since 2.5.10** syncing apart is set up as a relay computer (below): a direct connection between two phones on
mobile data or different Wi-Fis rarely gets through, and a relay always does. Settings → **🌐 Stay in sync when
apart** says which relay computer this phone is connected to and whether each partner is on it, and **🖥️ Set up or
test a relay computer** walks through installing PupRelay, entering its address and **Check relay** (also with Wi-Fi
off, to test it from outside). Saving a relay turns syncing apart on; a relay learned from the partner does too, so
only one of you enters it. The old switch, connection codes, Test connection and public-address fields are gone from
Settings (a connection code shared to Pup Tracker from a messenger is still read). The direct ways below still run
alongside the relay. The rest of this section describes how it worked before.

Settings → **🌐 Stay in sync when apart** → **Sync over the internet too** (before 2.5.10). It's off until you turn it on, on both
phones; after pairing side by side the app offers it (together with Live notifications) in one step. Wi-Fi is always
tried first, so nothing changes at home. Connection codes, Test connection and the public address are under
**Trouble syncing while apart?**.

1. Turn it on on both phones and sync once on the same Wi-Fi. The phones swap their internet addresses.
2. When you're apart, a sync first tries the partner's address directly (IPv6, or a public address you set up with
   port forwarding). If that's blocked, both phones try to reach each other at the same moment, on the clock every
   half minute ("firewall punch"), two ways at once: over UDP (new in 2.3, experimental, the way calls and games get
   through firewalls) and over TCP. Whichever gets through carries the same encrypted sync. That gets through the usual
   home and mobile firewalls when both phones have IPv6, and through some home routers on IPv4 too.
3. If one of you changed networks and syncing stopped, tap **Send my connection code** and send it by any messenger.
   It's sealed with your pairing key, so only your partner's phone can read it. They paste it under **Connection code
   from your partner**.
4. **Test connection** says whether the partner can be reached and how.

What it can't do on its own: when neither phone has IPv6 (some older mobile networks put many customers behind one
shared IPv4 address), two phones can't reach each other without a third machine in the middle. The UDP punch can't
change that either: on those networks each phone doesn't even know its own outside address. Then use a **relay
computer** of your own (below), sync when you're back on the same Wi-Fi, or set up port forwarding on one router and
enter that address under **This phone's public address**.

**Staying in sync while apart:** a phone answers only while Pup Tracker is on screen, unless **Live notifications**
is on. So turn Live notifications on on both phones (the app offers it after pairing from far away, and the internet
sync panel warns while it's off). Then a phone that's in another app or locked wakes every 2 minutes (every 6 after
half an hour without anything new) for a few seconds to meet the other phone, so updates arrive within a few minutes.
On Android 12 and newer that needs **Alarms & reminders** allowed for Pup Tracker; the panel has a button for it.
A sync that can't get through keeps trying for 15 minutes.

If a phone moves to another network (home Wi-Fi to mobile data, for example), the other phone no longer knows where to
find it. A sync from the phone that moved usually fixes it; if not, the panel says so: send your connection code. In
the messenger you can long-press the message, tap **Share** and pick Pup Tracker instead of copying and pasting
(that works for invites and pairing replies too).

Security: a connection from the internet gets no answer at all until it proves it holds your pairing key (or, while an
invite is open, the invite's secret; five wrong tries cancel the invite). Over UDP it's the same: the phone only answers
packets signed with the pairing key, and every packet of the stream carries a signature from a key made fresh for that
meeting, so nothing can be slipped in or replayed. Each pairing meets on its own UDP port, worked out from its key. Connections are rate limited, and
everything is encrypted with that key as on Wi-Fi. Pairing over the internet always needs the number check above.
Unlinking deletes the key and the stored addresses (a relay address you entered stays, since it's yours).

**Fresh keys (2.8).** Between phones that both have 2.8, every connection (Wi-Fi, internet or relay) starts with a
fresh key exchange mixed with the pairing key, the way the Noise protocol (used by WireGuard and WhatsApp) does it.
The fresh keys are thrown away afterwards, so recorded traffic stays unreadable even if a phone and its pairing key
were stolen later, and nothing old can be played back to either phone. Phones on older versions keep syncing as before.

## Relay computer (optional, 2.4)
For when the phones can't reach each other any other way. One of you leaves a computer on at home running the Pup
Tracker relay (`relay/`, plain Java, no libraries: see [relay/README.md](relay/README.md) for setting it up, including
the router). It isn't a cloud service: it's your own computer, and it only passes along data that's encrypted with your
pairing key, which it never has.

On Windows the easiest way is **PupRelay.exe** (`dist/PupRelay-2.5.3-windows.zip`): unzip, double-click,
**Set it up for me**. It lets itself through the firewall, sets up the router's port forward automatically where the
router allows it (or shows the steps), starts with Windows, and shows the address to put in the app. Details in
[relay/README.md](relay/README.md#easiest-puprelayexe-windows).

- Settings → **🌐 Stay in sync when apart** → **🖥️ Relay computer**: enter its address (for example
  `[2001:db8::5]:48400`), **Save**, then **Check relay**. Then **Send my connection code**, so the other phone learns
  it too (it also learns it at the next sync). Up to 3 relays.
- In each meeting slot (every half minute while the app is open; every 2 or 6 minutes in the background with Live
  notifications), both phones also go to the relay, alongside the UDP and TCP punch. The most direct way that gets
  through wins (UDP, then the TCP punch, then the relay), so a relay only carries a sync when nothing else works.
  Route label: "the internet (through your relay computer)".
- Pairing from far away works through it too (see above).
- Only one of you has to enter it (2.5.1): when you pair, a phone without a relay computer saves its partner's
  automatically (any way of pairing: together, with a code, or from far away), and says "Saved Sam's relay computer
  for syncing apart". Couples who paired before get it at their next sync. A phone that has its own relay keeps it,
  and if you clear the field on purpose it stays clear.
- Test connection says when the relay couldn't be reached, or when it was reached but the partner's phone didn't come.

What the relay sees: the phones' IP addresses, when they meet and how much they send; not the key or anything inside the
sync, and it can't change what they send without that being caught. Each pair meets there under a token made from its
key (or the invite's secret), which can't be turned back into the key. Both phones then knock with the key exactly as
after a firewall punch, so a stranger who copied the token gets nowhere. The relay has limits so strangers can't tie
it up, and keeps no log of addresses.

## Always connected through the relay (2.5)
With a relay computer, the phones stay in touch the way messaging apps do with their servers, except the "server" is
your own computer and it can't read anything:

- While a phone is listening (the app open, or **Live notifications** on), it keeps one quiet connection open to the
  relay. The relay pings it every 8 minutes and it answers; nothing else is sent until there's something to sync, so it
  costs very little battery or data. Where the network keeps the connection, the pings move to every 12, 18, then 25
  minutes (2.5.9: fewer wake-ups for the phone's radio). Some mobile networks and Wi-Fis forget a quiet connection
  sooner, without telling either end; when a phone finds its connection was dropped that way, it asks for pings twice
  as often (down to every 2 minutes) and never again as long as the step that failed, until it moves to another
  network (2.5.8). Moving between Wi-Fi and mobile data reconnects within seconds.
- A change goes to the partner's phone as a sealed letter (encrypted with your pairing key, and compressed). If their
  phone is connected, it arrives within seconds, even while the app is closed and the phone is locked; their phone
  merges it in the background (notifications as usual) and answers with its own changes. If their phone is off or
  out of signal, the letter waits at the relay (only the newest one) and arrives as soon as the phone reconnects.
  The message says "Sent to Sam's phone ✓" or "Sent. Sam's phone gets it as soon as it's online."
  A phone that has once seen its partner's phone at the relay leaves letters there for it from then on (2.5.8; before,
  that waited until a letter had come from the partner, so a sync to a closed app could go nowhere). A letter the
  phone couldn't take at that moment (the app was still starting, say) is asked for again a minute later.
- Wi-Fi sync still comes first when you're together. Photos and recordings still go through a meeting, but a short
  letter now starts it on both phones at once, instead of waiting for the next slot on the clock.
- While letters reach every partner, the background meeting slots drop to one every 15 minutes (just to check the
  connection, for about 5 seconds), and the phone stops looking for its partner on the Wi-Fi a minute after the app
  closes or the network changes (2.5.9: looking keeps the Wi-Fi waking the phone for every broadcast on it). Without a
  relay, Live notifications keep looking on the Wi-Fi, as before.
- Settings → **Stay in sync when apart** shows "Always connected to … ✓" and, per partner, "Connected through the
  relay computer now ✓" or "Not connected right now: changes wait for …'s phone at the relay computer".
- Both phones need 2.5 and **Live notifications** on (and, on phones that are strict about batteries, Pup Tracker's
  battery use set to "Unrestricted"). The relay computer must run the 2.5 relay; an older one is reported as "the relay
  computer runs an older relay: update it to 2.5".
- **Background checks (2.5.9).** With Live notifications off, the phone still looks at the relay computer about every
  half hour while the app is closed (when Android lets it: less often while the phone sleeps deeply or if the app
  hasn't been opened for days). It takes the letters waiting there, shows notifications for them, answers, and
  disconnects again. No permanent notification, but nothing is instant. On by default; Settings → Live notifications →
  "Check in the background while Live notifications are off". Why not a push service instead: see
  `BACKGROUND_SYNC_INVESTIGATION.md` (every push service without Google needs its own permanent notification too).

Protections on the relay (2.5.2): only the two phones of a pair can leave letters in each other's inboxes (each
letter carries a pass made from the pairing key, checked before the relay reads the rest), so strangers who find the
relay can't fill its disk or memory. Connections are rate limited per address, a connection that doesn't say whose it
is within 30 seconds is closed, and its browser page just says "Relay is running." (nothing about the app). Phones on
2.5.0 or 2.5.1 need 2.5.2 to use a 2.5.2 relay's always-on connection (meetings still work meanwhile).

What's new for the relay: it learns which inboxes are connected (an inbox is a hash that only the two phones can work
out, never a name or a device id) and it keeps undelivered letters, still sealed, in `relay/mailbox/` (one per inbox
and kind, at most 30 days, 512 MB in all). It can't read, change or move them between inboxes without the phones
noticing. Each letter carries a counter, so an old letter is never taken twice.

### Remote control of your relay (2.6.1)
If you run the relay computer, Settings → Stay in sync when apart → Set up or test a relay computer → **Run this relay
yourself?** lets you check on it and restart it from your phone. Type the code from `admin-code.txt` (next to
`start-relay.ps1`) once. The code never crosses the network (challenge and answer, signed both ways), wrong guesses lock
remote control for the hour, and the only commands are "status" and "restart". See `relay/README.md`.

### Private relay (2.7)
Every relay now has a **relay key**. Make it private (tap **Make it private** under Run this relay yourself?, or tick
**Private** in PupRelay.exe) and only phones that know the key can use it at all: everyone else is turned away before
anything else happens. Nobody has to type the key: the owner's phone gets it from the relay (sealed with the
remote-control code), and partners' phones get it from each other, inside the encrypted sync or a sealed letter through
the relay. To let someone in by hand, share the address with the key (`203.0.113.7:48400#ABCD-EFGH-JKLM-NPQR`); it goes
into the relay address box like any address. Like the remote-control code, the key never crosses the network (each
connection answers a fresh challenge). App updates and invite links keep working for everyone, so an old phone can
always update. The relay shows how many phones use it with and without the key, so you know when it's safe to switch.

### Getting through strict networks (2.8)
Some networks (work, school, hotels, some mobile carriers) let only web browsing through. When the relay can't be
reached the plain way, the phone reaches it as secure web traffic instead: TLS and a WebSocket, on the relay's usual
port, and then on port 443 (the web's own port). Each phone remembers which way worked. This is only an envelope:
what's inside is sealed with your own keys exactly as before. For port 443 to work from outside, the relay's router has
to pass TCP 443 on to the relay computer (to port 443, or to 48400; optional; see relay/README.md). The relay needs 2.8
for this; since relay 2.9.11 PupRelay.exe answers on port 443 itself too, for routers that can't change the port.

### Several partners, several relays (2.12)
Partners don't have to share one relay. Each phone uses its own relay plus the ones its partners tell it about, so two
people on two different relays simply both connect to both (and keep syncing if either computer is off).
- **Every pair keeps one relay in common.** Both phones of a pair work out the same *meeting relay* from their pairing
  key and always keep a connection there, however many other relays they have. Before 2.12 a phone kept at most 3
  relay connections, first come first served, so in a group with 4 or more different relays two partners could end up
  on none in common (then they only synced every few minutes, letters couldn't wait, and the Tracker said "away").
  Now: every partner's meeting relay, then extras up to 5 connections in all.
- **Someone else's relay is theirs to share.** A relay taken from a partner (a phone without its own takes its
  partner's when they pair) is used with that partner only. It isn't passed on to your other partners, and it can't
  be used to invite someone new, unless the relay's owner switches on **Partners may use my relay with their other
  partners** (Settings → Stay in sync when apart; off by default; one step only, never further). Unlinking the partner
  removes their relay from your phone. Settings shows whose each relay is ("Wren's relay") and, with several
  partners and relays, which relay each partner meets you at.
- A relay never reads anything either way; what an owner shares is their computer's time, and the fact that it sees
  when phones connect.
- Phones updated from older versions work out which relays were borrowed: a private relay whose key came from a
  partner (not typed or received from the relay itself) counts as that partner's. An open relay can't be told apart and
  counts as your own (its owner lets anyone use it anyway).

### Setting up a relay from the phone (2.13.1)
Settings → Stay in sync when apart → **Set up or test a relay computer** walks a new person through it step by step:
**Send the link to my computer** (shares the GitHub download page through any app they like, e.g. email to themselves)
or **Copy link**, unzipping, the "Windows protected your PC" warning, **Set it up for me**, the router, then typing
the address PupRelay shows and checking it. (A phone can't install anything on a PC over USB: Windows doesn't allow
that for any device.)

### PupRelay keeps itself up to date (2.13)
PupRelay.exe checks the project's GitHub releases about three times a day, and also as soon as a phone shows up with a
newer app than it knows of. A newer relay is downloaded, checked, and started in place of the old one within seconds
(phones reconnect by themselves). It installs only a relay whose update file is signed with the Pup Tracker update key
(built into PupRelay; the private half never leaves the owner's PC), whose download matches that file's size and
SHA-256, and which is newer. A version that fails to start 3 times is set aside and the relay built into the exe runs.
Since 2.13.1 a phone tells its relays the moment the app has been updated, so relays follow within minutes.
"Keep the relay up to date by itself" in its window switches this off. A relay run as `java PupRelay.java` doesn't
update itself; it says in its log when a newer one is out.

## Sharing the app with someone new (2.13.2)
Settings → **Share Pup Tracker**: **Share the download link** sends a short message ("Pup Tracker for Android" + link +
how to install) through any app you pick; **Copy link** copies just the link. The link,
`https://github.com/SynthNest/PupTracker/releases/latest/download/PupTracker.apk`, never changes and always downloads
the newest version (every release carries the APK also as `PupTracker.apk`). On their phone: tap it, open the
download, allow installs from the browser once; on Samsung, Auto Blocker has to be off while installing. Nothing about
you is in the message. After that, their app updates itself like yours.

## Requirements and limitations
- Android 6.0 (API 23) or newer, with an up-to-date **Android System WebView** (Chrome 80 or newer recommended). If the WebView is too old, the app shows a message asking you to update it.
- Reminders arrive at the exact minute where Android allows it. On Android 14 and newer, that needs **Alarms & reminders** to be allowed for the app; Settings in the app shows a button for it. Without it, reminders can be a minute or two late.
- Sync happens on the same network (or over the internet with that setting on, see above), and only while both apps are open, unless the receiving phone has Live notifications on (over the internet: within a few minutes). With Live notifications, the phone in the background answers with the data it had when it was last open, and catches up when you open it.
- Live notifications can be delayed while a phone is in deep sleep. Some phones (Samsung especially) stop background apps unless the app's Battery setting is "Unrestricted".
- Due times follow the phone's local time. If the time zone changes, reminders move to the same local time automatically, even while the app is closed.
- Only English is available; the UI strings are not yet set up for translation.
- Both paired phones must run the same version. The sync format changed in 1.4, 1.6, 1.7, 1.8 and 1.9: a 1.9 phone refuses to sync with 1.8 or older and says so. 2.0 keeps the 1.9 format, so a 2.0 phone syncs with 1.9–1.12 phones.
- Up to 8 partners per phone. With several partners, a backup holds all of them; importing it puts each back with the same partner.
- Routine steps are set out a day ahead whenever either app runs. If neither app is opened for two days, the day in between has no steps: it doesn't count towards the streak, and doesn't break it either.
- Proof photos and recordings travel only when the phones can reach each other (same Wi-Fi, or internet sync) with the pup's app open (or Live notifications on), or (2.24.7) through the relay's mailbox when a relay is set up. If the pup's phone can't be reached, the owner sees what was handed in as soon as it can, and the check screen keeps trying.
- A missed task is recorded when the app runs (a minute after the deadline if it's open, otherwise the next time it opens), dated at the deadline. The "missed" notification comes on time either way.

See `PHONE_TESTING.md` for installing on real phones and a test checklist, and `CLAUDE_HANDOFF_AND_TEST_PLAN.md` for the architecture, data model, security model and test results.

The app is built around voluntary routines, positive reinforcement, clear boundaries, and easy ways to pause or renegotiate.
