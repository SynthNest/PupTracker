# Connectivity, privacy and battery: plan (2026-12-10, after app 2.14.2)

**Status:** P1-P6 shipped in app 2.15.0 and relay 2.9.4 (details: `CLAUDE_HANDOFF_AND_TEST_PLAN.md` section 76). The
"Later" items wait for the owner's say-so.

This answers the owner's ideas list "PupTracker Private Connectivity Recommendations" (not in the repo). Each idea was
checked against the code as it is now (app 2.14.2, relay 2.9.3) and against the two earlier investigations
(`BACKGROUND_SYNC_INVESTIGATION.md`, `PUSH_ARCHITECTURE_INVESTIGATION.md`). The standing rules still hold: no third
parties, Wi-Fi sync must never break, and nothing the relay carries is trusted on its own.

## 1. Where things stand (what the ideas list assumed vs. what's there)

| Idea | Already there? |
|---|---|
| Relay never reads or merges data | **Yes.** Letters are sealed with AES-GCM from the pairing key; inboxes are hashes of claims only the pair can make (`Mailbox`). |
| Remember which relay transport worked | **Partly.** `RelayTransport` remembers plain / web / web-443 per relay, but forgets it on every network change (`moveLines` → `RelayTransport.reset()`) and on every app restart (memory only). |
| Several relays at once, standby relay | **Yes.** Up to 5 lines plus each partner's meeting relay (2.12); letters go to every line that reaches the partner. |
| Timeout vs. failed authentication told apart | **Yes** for the message (`unreachable`, `private`, `wrongkey`, `full`), **no** for the retry: a refused key is retried as fast as an unreachable relay (2 s, 5 s, 15 s ... 5 min), with no jitter. |
| Don't resend what the partner already has | **Yes.** A sync whose content hash matches the last one sent is skipped; a reply is skipped when nothing is new (`contentHash`, `sentHash`). Letters are deflated. |
| Minimal relay logs | **Yes.** Addresses are masked (`73.35.x.x`), inboxes shortened, the detailed log is off unless `--verbose`. |
| Relay rate limits | **Yes.** Line count per address, queue limits, mailbox caps. |
| Network-change recovery | **Yes**, but it throws away what was learned: every network change and every new line starts the relay pings at 8 minutes and climbs again (8, 12, 18, 25: about 9 extra pings and 3 reconnects each time). |
| Wake only when needed | **Mostly.** With letters reaching every partner, the phone's own alarm is a watchdog that a healthy line never fires (2.5.15). **But** if any partner isn't reachable by letter (no relay in common), the phone wakes for a direct-connection slot every 2-6 minutes, holding the phone awake up to ~15 s each time, for as long as that lasts, even if that partner hasn't been seen in weeks. |

## 2. Verdict on each idea

| # | Idea | Verdict | Why |
|---|---|---|---|
| 1 | Own STUN-style address discovery on PupRelay | **Later, owner's call** | It can't beat mobile CGNAT, and with a relay every sync already gets through. Direct connections would only save the home upload for photos. A "what address do you see me from" answer from the owner's own relay isn't a third party, but CLAUDE.md lists STUN by name, so it needs the owner's explicit yes. |
| 1b | ICE-style "test routes, pick the best" | **Not now** | Same reason: the relay path already works everywhere the relay is reachable. |
| 2 | UDP relay transport | **No** | Mobile networks and home routers forget quiet UDP mappings much sooner (often 30 s to 2 min) than TCP ones (15-30 min), so an always-on UDP line would need many more keepalives: **more** battery, not less. Letters are small and not time-critical, so TCP's head-of-line blocking costs nothing here. It would also need another port forwarded on the router. |
| 3A | Per-network discovery, Wi-Fi and mobile at once | **No** (the remembering part: **yes**, see P1) | Using mobile data while on Wi-Fi means asking Android to keep the mobile radio up, which costs battery the whole time. What's worth taking is remembering what works *per network*. |
| 3B | IPv6 reachability test | **Later** (diagnostics) | Useful for troubleshooting direct connections, not for sync itself. Inbound tests need the relay to connect back, see #1. |
| 3C | NAT64 / IPv6-only networks | **Nothing to build** | Android's built-in translator (464XLAT/CLAT) already lets an IPv6-only phone reach an IPv4 relay address, and the owner's relay also has a public IPv6 address. Worth one check on an IPv6-only carrier, no code. |
| 4 | Connection health profile | **Yes, the useful half** | Per-network memory of ping interval and transport (P1), refusals waiting longer with jitter (P3), and a small diary to measure (P6). Latency averages aren't needed: there's no choice they would change. |
| 4b | Standby relay | **Already there** | Several lines run at once. |
| 5 | Separate sync engine from transport | **Not as a project** | `LanSync` is large, but a rewrite risks Wi-Fi sync, which must never break. Pieces get pulled out when they're touched. |
| 5b | Delta sync | **Not now** | Syncs are already skipped when nothing changed and deflated. A change log needs both phones on the new format, and any bug in it makes phones quietly disagree. Revisit if the diary shows big letters (over ~100 KB). |
| 6 | Randomised connection ids, rotating keys | **Not now** | The relay is the owner's own PC; inbox ids are already unreadable hashes. Rotating them breaks kept letters across the change and needs both phones' clocks to agree. |
| 6b | Rotating session keys (forward secrecy) | **Later** (direct sessions only) | Letters must be readable whenever the partner next comes online, so they can't use one-time keys. Direct sessions could add a throwaway key exchange; small gain, because whoever has the pairing key has the phone and its data anyway. |
| 6c | Traffic padding | **Later, optional** | Hides letter sizes from the relay and the network. Costs bytes; the relay is the owner's own. |
| 6d | Batch low-priority syncs | **Already there** | Changes within 2 s go as one sync (`syncSoon`). |
| 7 | Relay-assisted direct connections | **Already there in the part that matters** | A short letter through the relay already starts a meeting on both phones at once (`meetNow`). Switching the whole sync to direct afterwards gains nothing measurable. |

## 3. What gets built, in order

All of P1-P5 are phone- or relay-only, change no frame, key, claim or letter, and work with older partners and older
relays. Nothing new talks to anything outside the phones and the owner's relay.

**P1. Remember per network what worked** (phone, battery)
- Keep, per network, the relay ping interval that held, the ceiling after a silent drop, and the transport way that
  worked, saved so they survive the app or Live restarting. A network is told apart without any new permission: its
  kind (Wi-Fi / mobile / other) plus a hash of what Android's `LinkProperties` give freely (DNS servers, IPv6 prefix,
  interface). No SSID (that needs location permission). At most 12 networks kept; the oldest is forgotten.
- After a network change or a new line, start at what was learned there instead of 8 minutes and plain.
- A silent drop still halves the interval and caps that network, exactly as now.
- Win: no ~2 h of shorter pings and 3 extra reconnects after every switch between home Wi-Fi and mobile, and none
  each time Live or the app starts.

**P2. An address change on the same network keeps what was learned** (phone, battery)
- Today a new IPv6 address on the same network (privacy addresses rotate) checks the lines *and* resets pings to 8.
  The check stays; the reset goes.

**P3. Refusals wait longer, all retries get jitter** (phone, battery)
- A relay that refused this phone's key (or is private, or full) won't change its mind in 2 seconds: wait the long
  step (5 min) at once. Settings changes still retry immediately (new lines).
- Add ±20% randomness to every retry wait, so phones don't all reconnect at the same second after the relay restarts.

**P4. Direct-connection slots back off for a partner who hasn't been met** (phone, battery)
- Only applies when a partner isn't reachable by letter (no relay in common). Today: a slot every 2-6 min forever.
- New: not met for 6 h → slots every 30 min; for 2 days → every 60 min. Something waiting to send keeps the 2-min
  slots for its first hour only.
- Slots are on clock marks (multiples of 2 / 6 / 30 / 60 min), so a slower phone's slots are always also slots for a
  faster one: an older partner app still meets it. Opening the app or a Wi-Fi meeting starts over at once.

**P5. The relay counts any traffic as a keepalive** (relay 2.9.4, battery)
- The relay skips its next ping when a frame passed in either direction since the last one (a letter, an ack).
  Phones need no change.

**P6. A small connection diary** (phone, measuring)
- Per day, for the last 7 days: relay pings heard, reconnects and why, silent drops, watchdog and slot wake-ups,
  letters in and out and their size. Shown under Settings → Stay in sync when apart → "Connection diary".
- Lets the owner see on the Samsung what actually wakes the phone, before and after, without a USB cable.

**Later, only on the owner's say-so:** #1 (own-relay address answer), #3B (IPv6 inbound check), #6b (throwaway keys
for direct sessions), #6c (padding), #5b (delta sync, if the diary shows big letters).

## 4. Testing

- JVM tests for the per-network memory (start at the learned step, a silent drop still halves and caps, 12-network
  limit), refusal backoff and jitter bounds, the P4 slot schedule (a 30/60-min slot is always also a 2/6-min slot), and
  the relay's skipped ping.
- Emulators through the real relay: lines come back after a simulated network change at the remembered interval;
  a sync still arrives through the relay and over Wi-Fi; the diary counts it.
- The owner's Samsung, one night before and one after (Settings → Battery → Pup Tracker), with the diary.

## 5. Rollback

Every item is local to one phone or the relay. Reinstalling the previous APK (same key) puts any phone back; the saved
per-network memory is ignored by older versions.

## 6. The experimental ideas list (2026-12-10, built in 2.18.0)

The owner's second list (EXPERIMENTAL_SYNC_IDEAS.md), checked against the code:

| Idea | Verdict |
|---|---|
| 1. Relay-driven keepalive | No. While a line is up, letters already go down it at once; when it's down, a mobile phone can only be reached through a connection it opened itself, so a waiting letter can't make the relay knock sooner. The relay already skips its ping after sending something (2.9.4). |
| 2. IPv4/IPv6 per network | **Built (2.18.0, relay 2.9.6).** The relay tells both its addresses; each kind learns its own pings per network; the longer-lasting one is used. See handoff §83. |
| 3. Diary-predicted wake-ups | No. The diary keeps daily counts, not times; learning when a partner is usually around would be a privacy step back; prediction can only delay a check. |
| 4. UDP side channel | No. Mobile networks forget quiet UDP within about 30–60 s, far sooner than TCP: keeping it alive costs more wake-ups than the line itself, and its death says little about the TCP line. |
| 5. Partner-assisted delivery | No. The partner's phone sits behind its own carrier NAT and is only reachable through the same relay; on the same Wi-Fi the phones already talk directly; letters wait on the relay. |
| 6. HTTP/2 or QUIC framing | Parked. The WebSocket/TLS way on 443 exists; QUIC is UDP (see 4). Only if the diary shows a carrier killing the current line quickly. |

## 7. The mobile-data guide (2026-12-16, relay 2.9.11)

The owner's third list (a "mobile data connectivity and battery" guide), checked against app 2.24.1:

| Idea | Verdict |
|---|---|
| Happy Eyeballs IPv6/IPv4 race | Already covered differently: the family that holds longest is learned per network (2.18); racing every connect costs a second connection each time. |
| Tailscale / ZeroTier | No: third party (accounts, their servers and relays), and an always-on VPN on each phone. Only worth it if the relay's home internet ever loses its public address. |
| Own WireGuard | No: an extra app per phone, and ~25 s keepalives on mobile versus the TCP line's learned 8–25 min. |
| Port 443 fallback | There since 2.8; **built (relay 2.9.11)**: the relay itself also answers on 443, for routers that only forward a port to the same port. |
| Screen/charging-aware keepalives | Not needed: pings are already learned per network and at most every 25 min. |
| NetworkCallback teardown | There since 2.5.8. |
| UDP ≤ 1200 bytes, capped punching | There (MSS 1100; slots back off, P4). |
| Resumable photo chunks | Not now: only if photos fail on mobile in practice. |
| 1-RTT resumption, gzip | Lines stay open (handshakes are rare); letters are deflated. |
| Idempotent ids, backoff with jitter | There (content hashes, P3). |
| WorkManager, Eco mode | WorkManager is a library (no third-party code); JobScheduler is used. Android's own battery saver already limits the app. |
| Symmetric-NAT detection | Needs an address answer (#1 above, owner's call). |
| Diagnostics | Connection diary (P6). |
