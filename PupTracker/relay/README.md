# Pup Tracker relay

A small program for a computer that stays on at one of your homes. When your phones can't reach each other directly
over the internet (common on mobile data), both phones connect to the relay at the same moment and it joins the two
connections. It only passes bytes along: everything the phones say is encrypted with their pairing key, which the
relay never has. There is no account, no cloud and nothing to sign up for.

You only need this if syncing while apart doesn't work without it. Wi-Fi sync and direct internet sync don't use it.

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

It starts in the background, keeps running after the window closes, and logs to `relay.log` here. `stop-relay.ps1`
stops it. Any computer with Java can also run it directly: `java src/com/puptracker/relay/PupRelay.java` (add
`--port 12345` for another port; Ctrl+C stops it).

Check it from a phone **on mobile data** (not your home Wi-Fi): open `http://[your IPv6 address]:48400/` (or
`http://your.public.ipv4:48400/`) in the phone's browser. "Pup Tracker relay is running" means phones can reach it.

## Telling the app
On one phone: Settings → **🌐 Stay in sync when apart** → **🖥️ Relay computer**, enter the address (for example
`[2001:db8::5]:48400`), tap **Save**, then **Check relay**. Then tap **Send my connection code** so the other phone learns
it too. When pairing from far away, the phone with the relay should make the invite: the other phone then meets it at
the relay without sending a reply.

## What the relay can and can't see
- It sees the phones' IP addresses, when they meet and how much they send. It never sees the pairing key or anything
  inside the sync. It can't change what the phones send without the change being caught.
- Each pair meets under a token made from its pairing key (an HMAC, which can't be turned back into the key). Someone
  who copied the token could at most take a phone's place at the relay for one meeting; the key check that follows
  fails, and nothing is synced.
- Limits keep strangers from tying it up: 45 seconds to wait for a partner, 2 minutes of silence or 30 minutes or
  512 MB per joined pair, 400 connections in all and 40 per address. It keeps nothing on disk except a short log line
  each time it joins two phones (no addresses).

## Limits
- The computer has to be on. If it's off, the phones fall back to the other ways (Wi-Fi, direct internet).
- If your home's address changes (it can, now and then), enter the new one and send your connection code again.
