# Pup Tracker relay

A small program for a computer that stays on at one of your homes. When your phones can't reach each other directly
over the internet (common on mobile data), both phones connect to the relay at the same moment and it joins the two
connections. It only passes bytes along: everything the phones say is encrypted with their pairing key, which the
relay never has. There is no account, no cloud and nothing to sign up for.

Since 2.5 the phones also keep a quiet connection open to it while they're listening, and changes go through it as
sealed letters: delivered within seconds when the other phone is connected, and kept (still sealed) until it is when
it's not. That's what keeps two phones in sync while apart with the app closed.

Wi-Fi sync doesn't use it.

## Easiest: PupRelay.exe (Windows)
For anyone who'd rather not touch PowerShell or router settings. Download `PupRelay-<version>-windows.zip` (from the GitHub releases page), unzip it
somewhere it can stay, and double-click **PupRelay.exe** (it has its own Java inside: nothing else to install). If
Windows says "Windows protected your PC", click **More info → Run anyway** (it isn't signed with a paid certificate).
Then click **Set it up for me**. It:

1. **Lets it through the Windows firewall**: one Windows "allow changes?" prompt. The rule is only for PupRelay.exe
   and only TCP 48400 (any older, broader rules for the same program are replaced).
2. **Sets up the router**: asks it to forward TCP 48400 to this computer, and to open the port for this computer's
   IPv6 address where the router can (UPnP, which most home routers speak; it only talks to the router on the home
   network, and never takes over a port that already goes to another device). It also asks the router for the home's
   public IPv4 address, so no outside "what's my IP" site is used. If the router's automatic setup is switched off
   (common on internet-provider gateways), **Do it myself…** shows the steps with this computer's addresses filled
   in, and there's a box for the public address from the router's page.
3. **Keeps it running** (both optional, ticked by default): starts at sign-in to Windows, and keeps the computer from
   going to sleep by itself while the relay runs (the screen can still turn off).
4. **Shows the address for the app**, with **Copy** and **Check** buttons.

After that it lives as a paw icon by the clock (hover: running or not; click: the window). Opening it again just
brings the window up. While it runs it renews the router forward every 20 minutes and tells you if the home's
address changes. **Remove setup…** undoes all of it (startup, router forward, firewall rule) before you delete the
folder. Its mailbox, settings and log (`relay.log`, at most about 2 MB) are in the `data` folder next to the exe.

Building the zip (needs a JDK 17+, which has `jlink` and `jpackage`; nothing is downloaded):
`powershell -ExecutionPolicy Bypass -File setup/build-exe.ps1`. It lands in `dist\`. The code is
`setup/src/.../RelayApp.java` (the window) and `src/.../RouterSetup.java` (the router part, tested against a pretend
router in `RouterSetupTest`). Options: `--background` (no window), `--port N`, `--data DIR`, `--bind ADDRESS`.

The rest of this page is the do-it-yourself way (any computer with Java).

## What it needs
- A computer that stays on and awake (Windows, macOS or Linux), with **Java 11 or newer**.
- A way for the phones to reach it from the internet, on TCP port **48400**:
  - **IPv6** (most home internet and mobile networks have it): the computer's IPv6 address works from anywhere with
    IPv6, as long as the router lets incoming connections to that port through. Many routers block them until you add
    a port forward or firewall rule for the computer (some router apps call it "port forwarding" for both IPv4 and IPv6).
  - **IPv4**: forward TCP port 48400 on the router to the computer, and use the home's public IPv4 address (or a host
    name you have for it).
- The computer's own firewall must allow Java to accept connections (Windows asks the first time).

## Running it
Windows (PowerShell), from this folder:

```
powershell -ExecutionPolicy Bypass -File start-relay.ps1
```

It starts in the background, keeps running after the window closes, and logs to `relay.log` here (past 5 MB the
log becomes `relay.log.1`, so it never grows without end; if Java itself can't start, `relay-start.log` says why).
`stop-relay.ps1` stops it. Any computer with Java can also run it directly: `java src/com/puptracker/relay/PupRelay.java` (add
`--port 12345` for another port and `--data some-folder` for where letters wait; Ctrl+C stops it). After updating the
app to a new version, restart the relay too (stop, then start), so it runs the matching code.

**Connection details in the log (2.5.15).** `start-relay.ps1` runs the relay with `--verbose`, so `relay.log` also
notes each phone's always-on line: when it opened and from which address, which inboxes it claimed (first 8 hex digits
only), each letter (handed over now, or kept), and when and why a line was dropped ("phone closed it", "closed by the
relay", "silent 600 s", "SocketException: Connection reset", ...). Addresses are cut short (2.6.1): `73.35.x.x`, or the
first three parts of an IPv6 address, enough to tell Wi-Fi from mobile data but not to point at anyone's home. That's what shows whether a phone was really
connected when a partner's letter came. `start-relay.ps1 -Quiet` leaves the details out (plain `java ... PupRelay.java`
does too, unless given `--verbose`). Nothing secret is logged: inboxes are random-looking hashes, letters stay sealed.

Check it from a phone **on mobile data** (not your home Wi-Fi): open `http://[your IPv6 address]:48400/` (or
`http://your.public.ipv4:48400/`) in the phone's browser. "Relay is running." means phones can reach it (the page deliberately doesn't say what it's for).

## Remote control from your phone (2.6.1)
Whoever runs the relay can check on it and restart it from the app, for example after updating the relay's code or if
it seems stuck, without being at the computer.

1. Start the relay with `start-relay.ps1` (2.6.1 or newer). The first start makes **`admin-code.txt`** next to it with a
   16-character remote-control code. Keep it to yourself (don't send it in a chat); anyone with it can restart the relay
   (though not read anything, since letters stay sealed).
2. In the app: Settings → Stay in sync when apart → Set up or test a relay computer → **Run this relay yourself?** Type
   the code and tap Save. The app checks it with the relay and keeps only a key made from it, locked with the phone's
   Keystore.
3. **Check on it** shows the relay's version, how long it has been running, how many phones are connected, how many
   letters wait, and which app version it hands out. **Restart relay** restarts it: `start-relay.ps1` runs again (it
   waits for the old relay to stop, then starts the relay with whatever code is in this folder now). Phones lose the
   connection for a few seconds and reconnect by themselves; waiting letters are kept.

Security: the code never crosses the network. The relay sends a fresh random challenge, the phone answers with an HMAC
of it made with the code, and the relay signs its answer the same way, so nobody in between can send commands, replay
an old one or fake the answer. After 5 wrong codes from one address (or IPv6 /64) in an hour, the relay stops taking
remote control from there until the hour is over (relay 2.9.7: no longer for everyone after 20 in all, which let strangers
lock the owner out), so guessing gets nowhere (the code has 80 bits). The only commands are "status"
and "restart"; the restart runs `start-relay.ps1` from this folder and nothing the phone sends. To change the code,
delete `admin-code.txt` and restart the relay; phones with the old code then need the new one. A relay started without
`--admin` (plain `java ... PupRelay.java`) has remote control off. PupRelay.exe has it on since 2.7: its window shows
the code (Show / Copy), and a restart from the phone restarts the relay inside the same window.

## Private relay: the relay key (2.7)
Every relay has a **relay key**, a 16-character code in **`relay-key.txt`** next to `start-relay.ps1` (PupRelay.exe:
in its `data` folder and in its window under "Who may use it"). The first start makes it. Below the key the file says
`private: no` or `private: yes`.

- **Open** (the default, as before 2.7): any Pup Tracker phone that knows the address may use the relay. Letters were
  always sealed end to end, so even then nobody can read anything; open only means strangers could use your relay as a
  meeting point.
- **Private**: only phones that prove they know the key get in. Everyone else is turned away right after connecting,
  before anything else happens. Turn it on from your phone (Run this relay yourself? → **Make it private**), in
  PupRelay.exe (tick **Private**), or by writing `private: yes` in the file and restarting the relay. Turning it on
  disconnects phones that are connected without the key; the ones that know it come straight back.

How phones get the key, without anyone typing it: the owner's phone gets it with every remote-control answer (sealed:
XOR with an HMAC of that answer's fresh challenge made with the remote-control key, so it's never readable on the
wire). Each phone then tells its partners the keys of its relays, inside the encrypted address exchange of a sync and,
for partners who only ever meet through the relay, in a sealed "where I am" letter when both are online. Invites carry
the key of the inviting phone's relay, so a new partner can reach a private relay to pair. To let a phone in by hand,
type the address with the key in the app's relay box: `203.0.113.7:48400#ABCD-EFGH-JKLM-NPQR` (PupRelay.exe: **Copy
address with key**; the app: **Share address with key**). Only give it to people you'd let use your relay.

On the wire: the phone sends `PUPKEY01`, the relay answers with a random 16-byte challenge, the phone answers with an
HMAC of it made with the key (SHA-256 of "PUPRELAYKEY1" and the code), and the relay says yes or no. Then the usual
protocol follows on the same connection. 200 wrong answers from one address (or IPv6 /64) in an hour stop it taking
answers from there until the hour is over (20 before relay 2.9.7: one phone with an old key could lock out everyone on
its internet address) (80-bit key: guessing gets nowhere anyway). The plain page, invite links
(`/open`), app updates (`/pup-update/`) and remote control stay open to everyone, so an old phone can always update and
the owner can always switch private off again.

Before switching on: phones on Pup Tracker older than 2.7 can't prove a key, so they stop syncing through a private
relay until they update (same-Wi-Fi sync and app updates keep working). "Check on it" in the app and PupRelay.exe's
window show how many connections use the key right now and how many networks used it with and without the key in the
last day.

To change the key: delete `relay-key.txt` and restart the relay. Phones then need the new one: the owner's phone gets
it at the next "Check on it", partners from the owner's phone; others need the new address#KEY.

## Invite links (2.5.3)
`http://<relay>/open#puptracker://join?i=…` makes a pairing invite tappable in any messenger. The relay serves a tiny
page at `/open` that hands the part after `#` to the app; browsers never send that part, so the relay never sees the
invite. The page follows only a `…://join?…` link made of plain characters (never a web, `intent:` or script address),
allows only its own script (CSP hash), and, like the main page, doesn't say which app it's for.

## Telling the app
On one phone: Settings → **🌐 Stay in sync when apart** → **🖥️ Relay computer**, enter the address (for example
`[2001:db8::5]:48400`), tap **Save**, then **Check relay**. Then tap **Send my connection code** so the other phone learns
it too. When pairing from far away, the phone with the relay should make the invite: the other phone then meets it at
the relay without sending a reply.

## App updates (2.5.12)
The relay can also hand out new versions of the app, so phones update without a store or a cloud. Phones ask about
once a day when the app is opened, and from Settings → App updates any time. The files sit in the `updates` folder
next to the relay (`--updates DIR`; PupRelay.exe uses `data\updates`), put there by `publish-update.ps1` in the app's
folder (`-UpdatesDir` for another folder). Only `latest.json` and `PupTracker-*.apk` are handed out
(`GET /pup-update/...`), nothing else in that folder. Nothing from the relay has to be trusted: the app checks the
size, SHA-256, version and signing key before it lets Android ask the person. Restart the relay after updating it.
Since 2.13 phones also look on GitHub, so a relay doesn't have to hand out updates at all.

## Updates for the relay itself (2.13, relay 2.9.0)
Releases are published on GitHub (github.com/SynthNest/PupTracker/releases) by `publish-update.ps1`. Each holds the
app (`PupTracker-<v>.apk`, `latest.json`), the relay (`PupRelay-<v>-windows.zip` for new installs, `PupRelay-<v>.jar`
for updates) and `relay-latest.txt` with its signature `relay-latest.txt.sig`.

**PupRelay.exe** asks GitHub for `relay-latest.txt` 3 minutes after it starts, then about every 8 hours, and also when a
phone asking for app updates says (header `X-Pup-App`) it has a newer app than the newest one the relay knows of (at
most every 5 minutes; 30 before 2.9.2). Since app 2.13.1 a phone pings its relays the moment it has been updated
(Android's "app updated" signal), so relays follow an app release within minutes. It installs a newer relay only if:
- `relay-latest.txt` is signed (Ed25519) with the Pup Tracker update key, whose public half is `PupRelay.UPDATE_KEY`.
  The private half is `F:\PupTracker-keys\relay-update.key` on the owner's PC (never committed; back it up). Someone
  who got into the GitHub account still couldn't put code on relay computers.
- its download addresses are the owner's GitHub release downloads, over HTTPS;
- the jar matches the file's size and SHA-256, and its version is higher than the running one.

The jar goes into `data\app\` with its signed file. Then PupRelay starts itself again (`--after PID`: the new one waits
for the old one to close) and its starter (`Launcher`) runs the newest jar there, checking the signature and SHA-256
again every start. The program folder is never changed. A version that never gets its relay listening in 3 starts is
marked `bad-<v>` and the relay built into the exe runs instead (`data\app\launcher.log` says what happened). The window
shows the version and the last check; **Keep the relay up to date by itself** (on by default) switches installing off.
An update that needs a newer starter (`minLauncher`) isn't installed; the window then says to download the new zip.
During setup (before **Set it up for me** finished) an update is downloaded but only used at the next start.

A relay run as `java PupRelay.java` (like `start-relay.ps1`) doesn't update itself: it checks about every 8 hours and
says in its log when a newer relay is out (`--no-update-check` turns that off).

Since relay 2.9.6 the relay tells each phone's line where else it answers (its public IPv4 and lasting IPv6), so phones
can use whichever lasts longer on their network. PupRelay.exe finds both by itself (the window's addresses). A relay run
as `java PupRelay.java` tells nothing unless given `--also-at 203.0.113.5:48400,[2001:db8::5]:48400` (literal
addresses with the port that reaches the relay from outside).

Signing tool: `java relay\setup\UpdateSigner.java keygen|public|sign KEYFILE [FILE]` (keygen refuses to replace a key).

## Secure web connections (2.8)
Networks that let only web browsing through (work, school, hotels, some mobile carriers) drop the relay's plain
connections. So the relay also takes connections dressed as secure web traffic, **on the same port**: TLS, then a
WebSocket at `/pup-ws`. It tells them apart by their first bytes; plain connections work exactly as before. The first
time, the relay makes its own TLS certificate and keeps it as `tls.p12` in its data folder (`mailbox\` for
start-relay.ps1, `data\` for PupRelay.exe), so it stays the same across restarts. Phones don't check it against an
authority: TLS is only the envelope here. Everything inside is sealed with the phones' own keys as before, and a
private relay still checks its key inside. Someone between a phone and the relay sees what a plain connection shows,
never more. App updates can be fetched over TLS too (`GET /pup-update/...` inside TLS).

A phone tries the plain way first. If the relay never answers that way, the next try goes as web traffic on the same
port, then on **port 443**. Each phone remembers what worked and starts over on a new network.

**Optional: port 443.** Some networks block every port except the web's. For phones on those, add a second port
forward on the router: outside **TCP 443** → this computer, either to **TCP 443** or to **TCP 48400** (same computer,
same relay; nothing else changes). Many home routers (and their phone apps) only forward a port to the same port, so
since relay 2.9.11 PupRelay.exe also answers on port 443 itself, unless another program on this computer already has
it (the relay log says which). Its setup window then asks to let 443 through the Windows firewall too ("Allow", then
Yes on the Windows prompt). The script relay does the same with `--also-port 443`. Only do this if nothing else in
your home already uses port 443 from outside. Without it, the web way still helps on networks that filter what
traffic looks like rather than which port it uses.

"Check on it" in the app (Run this relay yourself?) also says how many connections came as secure web traffic since the relay started.

## Several relays and sharing yours (2.12)
Partners can each run their own relay; their phones connect to both (each pair keeps one "meeting relay" in common).
A partner's phone that took your relay's address from yours uses it only with you. It passes it on to its other
partners (and their partners' phones would connect here) only if you switch on **Partners may use my relay with their
other partners** in the app (Settings → Stay in sync when apart). Nothing changes on the relay itself for this; to
really keep everyone else out, make the relay private (above) and only give the key to people you choose.

## What the relay can and can't see
- It sees the phones' IP addresses, when they meet and how much they send (plain connections aren't TLS-wrapped, so
  whoever carries the traffic, like an ISP, sees that much too: who talks to the relay, when and how much, never what;
  web connections (2.8) hide even which program it is). It never sees the pairing key or anything
  inside the sync. It can't change what the phones send without the change being caught.
- Each pair meets under a token made from its pairing key (an HMAC, which can't be turned back into the key). Someone
  who copied the token could at most take a phone's place at the relay for one meeting; the key check that follows
  fails, and nothing is synced.
- Who's connected (relay 2.9.10): the PupRelay window has a **Who's connected** list (click it under the status line):
  one row per phone, with how long it's been connected and its address cut short. The relay itself only knows inbox ids;
  the names come from the owner's phone, the one with the remote-control code saved (app 2.20.6+). It tells the relay
  which inboxes are its person's and their partners', with the names its app shows, signed with the code, so nobody
  else can name anyone. They're kept in `names.txt` in the data folder (inbox id and name only; delete it to forget
  them). A phone not paired with the owner's phone shows as "A phone without a name". The count in the status line no
  longer includes connections a phone left behind when it connected again (they show in the list as "left over").
- Letters (2.5): it sees which inboxes are connected and when letters come and go. An inbox is a hash only the two
  phones can work out, not a name or device id. A phone opens its inbox with a "claim" (an HMAC of its id with the
  pairing key); someone who saw only the inbox can't open it. Undelivered letters wait in `mailbox/` here, still sealed
  (AES-GCM with a key made from the pairing key, bound to their inbox), only the newest of each kind per inbox, at most
  30 days. Someone who can watch the connection could at worst make a letter not arrive, which they could do anyway by
  blocking it; they can't read, change or replay one.
- Only the two phones of a pair can leave letters for each other: each letter carries a pass made from their pairing
  key, and the relay checks it (against a hash the receiving phone registered) before reading the rest. A wrong pass
  closes the connection. The registered inboxes are kept in `mailbox/inboxes.txt` (hashes only), so letters can still
  wait for a phone after the relay restarts.
- Since relay 2.9.4 a phone's line gets no ping right after the relay sent it something anyway (a letter, an answer):
  any traffic keeps the connection fresh in the routers on the way, and each ping wakes a sleeping phone's radio.
- Since relay 2.9.5 the setup window remembers (for a week, in its settings) that a phone's line came in from an
  internet IPv4 address, and then shows the router step as done even when the port was forwarded by hand. Only that
  time is kept, not the address.
- Limits keep strangers from tying it up. Since 2.6.1 "per address" means per IPv4 address or per IPv6 /64 network (a
  home or a phone gets a whole /64 of addresses, so counting single IPv6 addresses let one person get around every
  limit): 45 seconds to wait for a partner, 2 minutes of silence or 30 minutes or
  512 MB per joined pair, 400 connections in all and 40 per address, 300 always-on connections, 60 letters a minute
  per connection, 9 MB per letter, 512 MB of waiting letters in all and 64 MB from any one address, 60 new connections
a minute and 10 always-on connections per address, 64 new inboxes an hour per address, 96 MB of letters being read at
once, and 30 seconds for a new connection to say whose it is. Besides the
  letters it keeps on disk only `relay.log` (at most about 10 MB with `relay.log.1`; addresses cut short) and
  `admin-code.txt`.

## Keeping the computer safe
- Start it from a **normal** PowerShell window, not "Run as administrator". It doesn't need administrator rights, and
  a program that takes connections from the internet is safer without them. (A relay started as administrator can also
  only be stopped from an administrator window.)
- The relay is plain Java with no libraries, reads everything with fixed size limits, and never runs or saves anything
  it receives except sealed letters (which it can't open).
- Connections are limited: 400 in all, 40 and 60 new a minute per address (or IPv6 /64). Since relay 2.9.7 a full relay
  makes room by dropping its oldest connection that hasn't yet shown it's a phone (no key proven, no line or meet-up),
  so strangers holding silent connections from many addresses can't keep phones out.
- Always-on lines: at most 10 per address. Since relay 2.9.8 a line whose phone has connected again on a newer line
  (mobile networks often drop a quiet connection without a word, and the relay only notices at its read timeout)
  doesn't count and is closed when that phone connects again, so a phone on mobile data is never turned away as "full"
  by its own dead connections.
- Since relay 2.9.9, a line that was handed a kept letter and then says nothing (every phone confirms a kept letter
  within seconds) for 45 s, plus time for a big letter on a slow connection, is closed: its connection was dropped
  by the network. The sender's phone then hears the partner isn't on the relay, and the letter waits for that phone.
- What's on disk: letters are sealed by the phones; `inboxes.txt` has only random ids and hashes; the log cuts
  addresses short. `relay-key.txt` and `admin-code.txt` are plain text (the relay has to read them by itself when it
  starts); with them someone could use the relay, see its counts and restart it, never read a letter. Whoever can sign
  in to the computer can read them, so keep other Windows accounts out of the data folder if there are any.
- Windows asks to let Java through the firewall the first time. That rule lets **every** Java program on the computer
  accept connections, on any port. Better: allow only the relay's port. In PowerShell **as administrator**:

  ```
  Get-NetFirewallRule -DisplayName "OpenJDK Platform binary" | Remove-NetFirewallRule
  New-NetFirewallRule -DisplayName "Pup Tracker relay" -Direction Inbound -Action Allow -Protocol TCP -LocalPort 48400 -Program "F:\Tools\jdk-17.0.21.1+2\bin\java.exe"
  ```

  (Use the path of your own java.exe; the router's port forward should also be only TCP 48400.)
- After updating the app, restart the relay (stop-relay.ps1, then start-relay.ps1, or Restart relay in the app) so it
  runs the matching code.

## Limits
- The computer has to be on. If it's off, the phones fall back to the other ways (Wi-Fi, direct internet).
- If your home's address changes (it can, now and then), enter the new one and send your connection code again.
