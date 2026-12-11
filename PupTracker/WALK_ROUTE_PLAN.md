# Walk routes: plan (2026-12-11), built in 2.19.0

**Idea (from the owner):** whoever sets the tasks can give a **walking route** as a task. The one doing it sees the
route (and can open it in Google Maps for turn-by-turn), walks it, and the app knows whether they stayed on the path.

**Status:** built in 2.19.0 with the recommended answers to the questions at the bottom (the owner left the choices to
Claude): routes come from recording one by walking it, or from a GPX file (A and B below); C (reading a shared Google
Maps link) was **not** built, because it needs a Google lookup and the owner's standing rule is no outside services
without their explicit yes. "Open in Google Maps" only hands the route's points to the maps app on the walker's phone.
The walker's phone keeps the exact path unless they tick "Let … see the path I walk"; no live alerts to the other
phone; each task says whether a walk counts by itself (75/85/95%) or is checked first. Details and test results:
`CLAUDE_HANDOFF_AND_TEST_PLAN.md` §90. Changes from the plan while building: progress is measured *along* the route
(not "near a point"), lone GPS jumps are dropped before anything is measured, and a walk that also asks for photos or a
recording never counts by itself.

## 1. The hard part: where the route comes from

A share from Google Maps doesn't contain the path. Sharing directions from the Google Maps app gives a short link
(`maps.app.goo.gl/…`). Behind it are only the start, the end, and any stops you added, often as place names rather
than coordinates. The streets Google picks in between aren't in the link. Getting them would need Google's Directions
service (an account, an API key, a third party), which the standing rules rule out. Even opening the short link means
the app asking Google's servers, which is an outside service: the owner's call.

So a Google Maps share could only ever give **checkpoints** (start, stops, finish), not a path to stay on.

Three ways to make a route, best first:

| Way | Path or checkpoints | Outside service? | Notes |
|---|---|---|---|
| **A. Record it by walking it** (the one setting the task walks the route once with "Record a route") | Full path | None | Most exact. Needs the setter to walk it once; they could also record it with the other person, on a walk together. |
| **B. Import a GPX file** (share a `.gpx` from any route-planning app or website to Pup Tracker) | Full path | None in the app (the planner is the owner's own choice) | Lets you plan at home. Parsed on the phone, nothing sent anywhere. |
| **C. A Google Maps link** | Checkpoints only | Long links: none (coordinates are read from the link). Short `maps.app.goo.gl` links: one lookup at Google to expand them. **Needs the owner's yes.** | Weaker check: "passed each stop in order", not "stayed on the path". |

**Recommendation: A first, B next. C only if the owner agrees to the one Google lookup, and then as checkpoints.**

## 2. Showing the route to the walker

- **In the app:** a simple drawing of the path (a line with start 🟢, finish 🏁 and turns), distance, and during the
  walk a "you are here" dot plus how far off the path you are and which way it is. No map tiles: tiles come from map
  servers (Google, OpenStreetMap…), which would be a third party. So it's a line on a plain background, not a street
  map.
- **"Open in Google Maps"** for turn-by-turn: the app builds a Google Maps directions link (`travelmode=walking`, start,
  finish and up to 9 stops picked along the path) and hands it to the phone's Maps app. No API key is needed, and the
  app itself sends nothing: the Maps app does, as it always does when that person uses it. Google's own docs allow up
  to 9 stops (3 in mobile browsers), and Google may route slightly differently between stops. **The app's own check
  (not Google's line) is what counts**, and the in-app view shows the real path.

## 3. Knowing whether they stayed on the path

On the walker's phone, only while a walk is running:

- **Start:** the walker taps "Start walk" (never automatic, never remote). Android shows the usual "Pup Tracker is
  using your location" notification for the whole walk; this needs a new location-type foreground service (the app
  already has the location permissions from 2.11).
- **Checking:** a GPS fix every few seconds, compared with the path:
  - **On the path** means within the corridor (default 40 m, settable 25–100 m), plus the fix's own accuracy (GPS
    wanders in cities).
  - **Off the path** only counts after more than ~30 s and ~60 m in a row, so a crossing or a GPS jump isn't a
    deviation.
  - **Progress** means the share of the path walked (it's split into 25 m pieces, each ticked when passed nearby, in
    order).
  - **Finish** means within ~30 m of the end, with at least e.g. 85% of the pieces ticked.
- **Honesty checks** (shown, not punished): average and top speed (running is fine, a bike or a car isn't walking),
  Android's "mock location" flag (a fake-GPS app), gaps with no GPS.
- **Result:** distance, time, % of the path walked, number and length of times off it, the speed checks.
- **Stop any time:** "Stop: I'm not safe / can't go on" ends it at once without a miss. Red and pause stop it too.
  Being off the path is information for the two of you, **never an automatic penalty**; anything that costs points
  needs an agreement both made, as now.

Battery: GPS only during the walk; about what a fitness app uses. Nothing in the background otherwise.

## 4. What the other person sees (privacy)

Location is the most sensitive thing the app would handle, so it's opt-in and limited:

- **Default: the summary only** (walked 2.4 km in 32 min, 96% of the route, off it twice for 2 min, finished).
- **The exact track** (where they actually walked) only if the walker agreed in advance to an agreement "My walks: you
  may see the path I walked". They can withdraw it, like any agreement.
- **Live while walking:** off by default; possible later as "tell them when I'm off the route / when I finish", again
  only with an agreement.
- The track is kept on the two phones only (sealed like everything else when it goes through the relay) and follows
  "Keep for".

## 5. How it fits what's already there

- A route task is a normal task with a **route** attached, like proof: `route: { points (simplified, at most ~400),
  lengthM, corridorM, from: "recorded" | "gpx" | "link" }`. It repeats like any task. Older apps would see a normal
  task (they ignore the extra field) and show it without the route; both phones need the new version for the walk.
- **The walk is its proof:** finishing hands in the walk summary (and the track, if agreed) like a photo hand-in. The
  one who set it approves or sends it back, using the existing proof flow. Optionally "counts by itself when ≥ X%
  walked" (the owner's choice per task).
- New synced list `walks` (summary + optional track), validated and limited like the others; trust rules so only the
  walker's phone can write their walks.
- **Honest limit:** the result is measured on the walker's phone. A determined cheat could use a second phone or a
  modified app. The mock-location flag and speed checks catch the easy tricks, not everything.

## 6. Steps (each one shippable)

1. **Rules + tests (core.js):** route format and validation, path simplification, the on-path/progress/finish maths
   (pure, Node-tested with made-up walks: perfect, shortcut, detour, GPS jump, car speed), the `walks` list with merge
   and trust rules.
2. **Record a route** (way A) on the setter's phone, and the route task form: "🗺️ A walking route" in Add task.
3. **The walk** on the walker's phone: location foreground service, live screen, stop button, hand-in.
4. **Open in Google Maps** + the in-app route drawing.
5. **GPX import** (way B): Pup Tracker shows up in Android's share menu for `.gpx` files.
6. *(Only with the owner's yes)* Google Maps links (way C) as checkpoint routes.

Testing: Node for all the maths; emulators can play a GPS track (`adb emu geo fix` / a GPX in the emulator's location
panel), so a whole walk, detours included, can be tested on the two test phones; then a real walk on the owner's
Samsung.

## 7. Questions for the owner

1. **Where routes come from:** record by walking (A) and GPX (B) to start? Is Google Maps links (C, one lookup at
   Google for short links, checkpoints only) wanted at all?
2. **What the setter sees:** summary only by default, the exact track only with the walker's agreement. OK?
3. **Live alerts** (off the route / finished) during the walk: now, later, or never?
4. **Done by itself or checked:** should a walk count by itself above a set % (e.g. 85%), or always go to the setter to
   approve like a photo?
