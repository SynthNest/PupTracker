/*
 * Pup Tracker UI controller: DOM rendering, user input and the Android bridge.
 * All business rules live in core.js (window.PupCore) so they can be unit tested.
 */
(function () {
  "use strict";
  const C = window.PupCore;
  const $ = (s, root) => (root || document).querySelector(s);
  const $$ = (s, root) => Array.from((root || document).querySelectorAll(s));
  const STORAGE_KEY = "pup_state_v2";
  const native = window.AndroidBridge || null;
  const esc = (s) => String(s == null ? "" : s).replace(/[&<>"']/g, (c) => ({ "&": "&amp;", "<": "&lt;", ">": "&gt;", '"': "&quot;", "'": "&#39;" }[c]));

  // ------------------------------------------------------------ native bridge

  function callNative(name, ...args) {
    if (!native || typeof native[name] !== "function") return undefined;
    try { return native[name](...args); } catch (e) { console.warn("bridge", name, e); return undefined; }
  }
  // A tap on a home-screen widget with the app closed runs this page without a screen (see applyWidgetActions).
  const headless = callNative("isHeadless") === true;
  let widgetTimer = null;
  function nativeJson(name, ...args) {
    const r = callNative(name, ...args);
    if (typeof r !== "string") return null;
    try { return JSON.parse(r); } catch (e) { return null; }
  }

  // ------------------------------------------------------------ storage

  function storageGet(k) { try { return localStorage.getItem(k); } catch (e) { return null; } }
  function storageSet(k, v) { try { localStorage.setItem(k, v); return true; } catch (e) { return false; } }

  function readLegacy() {
    const raw = storageGet("pup_tasks");
    if (!raw) return null;
    try {
      return { tasks: JSON.parse(raw), settings: JSON.parse(storageGet("pup_settings") || "{}"), earned: Number(storageGet("pup_points") || 0) };
    } catch (e) { return { tasks: "corrupt" }; }
  }

  let book;   // every relationship on this phone, one per partner (see C.loadBook)
  let state;  // the relationship being worked on right now (see withRel)
  let startupNotice = "";
  let firstRun = false; // nothing was saved on this phone yet: the welcome tour starts by itself (2.17.1)
  (function load() {
    const raw = storageGet(STORAGE_KEY);
    const res = C.loadBook(raw, raw ? null : readLegacy(), { now: Date.now() });
    if (res.book) {
      book = res.book;
      if (res.source === "v1") startupNotice = "Your tasks were upgraded to the new format 🐾";
      if (res.source === "partial") { storageSet(`pup_state_corrupt_${Date.now()}`, raw); startupNotice = "Part of the saved data couldn't be read, so it was kept aside."; }
    } else {
      if (raw) storageSet(`pup_state_corrupt_${Date.now()}`, raw);
      book = C.newBook(C.createState({ now: Date.now() }));
      startupNotice = "Saved data couldn't be read, so a fresh start was made. The old data was kept aside.";
    }
    C.bookStates(book).forEach((st) => C.settleDoers(st)); // switches: who each thing from before 2.24 is for
    state = C.bookStates(book)[0];
    firstRun = !raw && res.source !== "v1";
  })();

  const ctx = () => ({ now: Date.now(), by: state.deviceId });

  // ------------------------------------------------------------ relationships (one per partner, each private)

  function allRels() { return C.bookStates(book); }
  function relOf(st) { return C.relKey(st); }
  function relById(id) { return id ? book.rels[id] || null : book.solo; }
  function paired() { return book.order.length > 0; }
  function many() { return book.order.length > 1; }
  /** Run fn with `state` set to one relationship, so every helper works on that one. */
  function withRel(st, fn) { const prev = state; if (st) state = st; try { return fn(st); } finally { state = prev; } }
  function eachRel(fn) { return allRels().map((st) => withRel(st, fn)); }
  /** The relationship (current one first) where pred(state) holds. */
  function relWhere(pred) { return pred(state) ? state : allRels().find((st) => pred(st)) || null; }
  function partnerNameOf(st) {
    if (!st || !st.partner) return "";
    const m = st.members && st.members[st.partner.deviceId];
    return (m && m.name) || st.partner.name || "Partner";
  }
  function andList(list) { return list.length < 2 ? (list[0] || "") : `${list.slice(0, -1).join(", ")} & ${list[list.length - 1]}`; }
  function partnerNames() { return andList(book.order.map((id) => partnerNameOf(book.rels[id]))); }
  /** Partners' names for running text: up to three names, else "your 5 partners" (2.6.0: long lists broke lines). */
  function namesShort() {
    const names = book.order.map((id) => partnerNameOf(book.rels[id]));
    const list = andList(names);
    return names.length <= 3 && list.length <= 40 ? list : `your ${names.length} partners`;
  }
  /** "Sam's" or "your partners'". */
  function namesPossessive() { const n = namesShort(); return n.startsWith("your ") ? n + "'" : n + "'s"; }

  // ------------------------------------------------------------ focus: everyone, or one person (2.6.0)
  // With several partners, a row of people sits above the sections. "Everyone" shows it all, sorted into what you do
  // and what you oversee; tapping a person shows only their space, laid out as if they were your only partner.
  // It only changes what this phone shows. Red alerts, pausing and the red button are never filtered.
  let focusId = storageGet("pup_focus") || "";
  let currentTab = "tasks"; // the section on screen (see selectTab)
  function focusRel() { const st = focusId && book.rels[focusId]; return st && many() ? st : null; }
  function setFocus(id) {
    focusId = id && book.rels[id] ? id : "";
    storageSet("pup_focus", focusId);
    if (focusRel()) state = focusRel();
    renderAll();
  }
  /** The relationships shown right now: the focused one, or all of them. */
  function shownRels() { const f = focusRel(); return f ? [f] : allRels(); }
  function eachShown(fn) { return shownRels().map((st) => withRel(st, fn)); }
  /** Several partners shown together. With one focused it looks like having one partner. */
  function multi() { return many() && !focusRel(); }

  // Each partner keeps one colour on this phone (by pairing order), so their things are easy to spot.
  const PERSON_COLORS = ["#e6a4ef", "#a9e8c2", "#f3d18a", "#8ab8f3", "#f08a9a", "#c9b5ff", "#7fdcd0", "#f4b183"];
  /** Inline colours for one person: their colour, a soft tint and a line (8-digit hex works in every WebView). */
  function pcStyle(id) { const c = personColor(id); return `--pc:${c};--pc-soft:${c}24;--pc-line:${c}73`; }
  function personColor(id) {
    if (typeof look !== "undefined" && look.partners[id]) return look.partners[id]; // chosen in Profile → Look (2.17)
    const i = book.order.indexOf(id); return PERSON_COLORS[(i < 0 ? 0 : i) % PERSON_COLORS.length];
  }
  /** Your relationship with them in a few words: "your pup", "your owner", "you both lead". */
  function roleTag(st) {
    return withRel(st, () => (iAmOwner() ? `your ${pupWord().toLowerCase()}` : iAmPup() ? `your ${ownerWord().toLowerCase()}` : "you both lead"));
  }
  /**
   * With several partners shown, who an item is with: "for Sam" (you lead), "from Alex" (they lead), "with Kit". As
   * switches (2.24.0) each task, routine or goal says which way it goes, also with one partner.
   */
  function relChip(item) {
    if (!state.partner) return "";
    const r = R(), side = item && r.mode === "equal" ? C.taskSide(state, item, state.deviceId) : "";
    if (!multi() && (!side || side === "shared")) return "";
    const word = r.mode === "owner-pup" ? (r.owner === state.deviceId ? "for" : "from") : side === "mine" ? "from" : side === "theirs" ? "for" : "with";
    return `<span class="rel-chip" style="${pcStyle(state.partner.deviceId)}">${word} ${esc(partnerNameOf(state))}</span> `;
  }
  /** Just the partner's colour dot, for cards that already name them. */
  function relDot() {
    if (!multi() || !state.partner) return "";
    return `<span class="rel-dot" style="${pcStyle(state.partner.deviceId)}" aria-hidden="true"></span>`;
  }
  /** Mark a rendered item with its relationship, so a tap on it acts there. */
  function tagRel(html) { return html.replace(/^(\s*<[a-zA-Z0-9]+)/, `$1 data-rel="${esc(relOf(state))}"`); }
  function relLabel(st) {
    return withRel(st, () => {
      const r = R(), n = partnerNameOf(st);
      if (r.mode !== "owner-pup") return n;
      return iAmOwner() ? `${n} (your ${pupWord().toLowerCase()})` : `${n} (your ${ownerWord().toLowerCase()})`;
    });
  }

  // A tap acts in the relationship of the item it's on (data-rel); a form in the one picked in it.
  const relPickHooks = {};
  function pickedRel(sel) { return sel.value === "*" ? allRels().find((st) => st.partner) || null : relById(sel.value); }
  ["click", "change", "input", "submit"].forEach((type) => document.addEventListener(type, (e) => {
    const t = e.target;
    if (!t || !t.closest) return;
    if (type === "change" && t.matches(".rel-pick select")) {
      const st = pickedRel(t);
      if (!st) return;
      state = st;
      const d = t.closest("dialog"); if (d) d.dataset.rel = relOf(st);
      const f = t.closest(".rel-pick").parentElement; if (f && relPickHooks[f.id]) relPickHooks[f.id]();
      return;
    }
    if (type === "submit" && t.querySelector) {
      const sel = t.querySelector(".rel-pick:not([hidden]) select");
      const st = sel && pickedRel(sel);
      if (st) { state = st; return; }
    }
    const host = t.closest("[data-rel]");
    const st = host && relById(host.dataset.rel);
    if (st) state = st;
  }, true));

  /**
   * With several partners, a "With" picker at the top of a form, listing the relationships where filter() holds.
   * opts.all: label of an "everyone" choice. Hidden when editing an item (it stays where it is) or with one choice.
   * opts.keep: an always-visible form: keep what was picked.
   */
  function relPicker(form, filter, opts) {
    const o = opts || {};
    let box = form.querySelector(".rel-pick");
    if (!box) {
      box = document.createElement("div");
      box.className = "rel-pick";
      box.innerHTML = `<label for="relpick-${form.id}">With</label><select id="relpick-${form.id}"></select>`;
      const head = Array.from(form.children).find((x) => /^H[1-4]$/.test(x.tagName) || x.classList.contains("dialog-head"));
      if (head) head.after(box); else form.prepend(box);
    }
    const list = allRels().filter((st) => st.partner && withRel(st, () => !filter || !!filter()));
    if (!o.editing && !o.keep && list.length && !list.includes(state)) state = list[0];
    const show = many() && !o.editing && list.length > 1;
    box.hidden = !show;
    if (show) {
      const sel = box.querySelector("select");
      const prev = sel.value;
      sel.innerHTML = (o.all ? `<option value="*">${esc(o.all)}</option>` : "") + list.map((st) => `<option value="${esc(relOf(st))}">${esc(relLabel(st))}</option>`).join("");
      const valid = (v) => (v === "*" && o.all) || list.some((st) => relOf(st) === v);
      sel.value = o.keep && prev && valid(prev) ? prev : o.all && o.allFirst ? "*" : list.includes(state) ? relOf(state) : relOf(list[0]);
    }
    return list;
  }
  /** The relationship a form is about right now (its picker, or the current one). */
  function formRel(form) {
    const sel = form.querySelector(".rel-pick:not([hidden]) select");
    return (sel && pickedRel(sel)) || state;
  }
  /** The relationships a submitted form is for: everyone picked, or just the current one. */
  function relTargets(form) {
    const sel = form.querySelector(".rel-pick:not([hidden]) select");
    return sel && sel.value === "*" ? allRels().filter((st) => st.partner) : [state];
  }
  function dialogRel(sel) { return relById($(sel).dataset.rel) || state; }

  function persist() {
    const now = Date.now();
    for (const st of allRels()) { C.pruneActivity(st, now); C.pruneNotes(st, now); C.pruneCheckins(st, now); C.settleTickets(st, now); C.settleDoers(st); } // forget what's older than "Keep for"
    // One relationship (or none) is saved as before 2.0, so older versions still read it.
    const text = book.order.length > 1 ? C.serializeBook(book) : C.serializeState(allRels()[0]);
    if (!storageSet(STORAGE_KEY, text)) toast("Couldn't save. Storage may be full.");
    pushWidgets();
  }

  /**
   * Names for the relay computer's "who's connected" list (2.20.6): this person's and their partners' names, as shown
   * in the app. The phone passes them on only to a relay it has the remote-control code for.
   */
  let relayNamesSent = "";
  function pushRelayNames() {
    if (!native) return;
    const peers = {};
    allRels().forEach((st) => { if (st.partner && st.partner.deviceId) peers[st.partner.deviceId] = partnerNameOf(st); });
    const j = JSON.stringify({ me: (state.profile && state.profile.name) || "", peers });
    if (j === relayNamesSent) return;
    relayNamesSent = j;
    callNative("setRelayNames", j);
  }

  const dirty = new Set(); // partners with changes to send
  const syncFailed = new Set(), retriedAt = new Map(); // partners whose last sync failed, and when it was tried again
  /** Persist, refresh reminders and (if paired) queue a background sync. */
  function save(opts) {
    const noSync = !!(opts && opts.noSync);
    C.shareProfile(book, state, Date.now()).forEach((id) => dirty.add(id)); // name, look, settings: the same everywhere
    if (state.partner && !noSync) dirty.add(state.partner.deviceId);
    // A group's hub keeps every copy current (a pack board's numbers change with every task, 2.10).
    if (!noSync) C.relayGroups(allRels(), state.deviceId, Date.now()).forEach((st) => dirty.add(relOf(st)));
    if (!noSync) queueChatFiles(); // pictures and voice messages to pass on (2.25.0)
    persist();
    pushReminders();
    pushSnapshot();
    tellLocationShares();
    pushRelayNames();
    if (dirty.size) queueAutoSync();
  }

  // ------------------------------------------------------------ location sharing: the Tracker (2.11)

  let sharesTold = null;
  /** Tell the Android side who this person shares their location with: it answers only them. */
  function tellLocationShares() {
    const now = Date.now();
    const ids = allRels().filter((st) => st.partner && C.sharesLocation(st, st.deviceId, now)).map((st) => st.partner.deviceId).sort();
    const s = JSON.stringify(ids);
    if (s === sharesTold) return;
    sharesTold = s;
    callNative("setLocationShares", s);
  }
  function locState() { return nativeJson("locationState") || { permission: "none", on: true, status: "", watching: [] }; }
  let gpsLive = false;
  /** "📍 GPS on" while sharing with anyone, "📍 GPS: Live" while someone is looking. */
  function renderGpsPill() {
    const now = Date.now();
    const on = allRels().some((st) => st.partner && C.sharesLocation(st, st.deviceId, now));
    $("#gps-pill").hidden = !on;
    $("#gps-pill").textContent = gpsLive ? "📍 GPS: Live" : "📍 GPS on";
    $("#gps-pill").classList.toggle("live", gpsLive);
    $("#gps-pill").setAttribute("aria-label", gpsLive ? "Someone is looking at your location now. Open the Tracker." : "You share your location. Open the Tracker.");
  }
  $("#gps-pill").addEventListener("click", () => selectTab("tracker", false, true));

  /** Looking for someone: peer → { since, asked, fix: {lat,lng,acc,gps,at}, note, opened }. Memory only, never saved. */
  const looks = new Map();
  let lookTimer = null;
  const LOOK_EVERY_MS = 10000, LOOK_FOR_MS = 15 * 60000;

  function startLooking(peer) {
    const st = book.rels[peer];
    if (!st || !C.sharesLocation(st, peer, Date.now())) return;
    looks.set(peer, { since: Date.now(), asked: 0, fix: null, note: `Asking ${partnerNameOf(st)}'s phone…`, opened: false });
    askNow(peer);
    scheduleLooks();
    renderTracker();
  }
  function stopLooking(peer) {
    if (peer) looks.delete(peer); else looks.clear();
    if (!looks.size) { clearTimeout(lookTimer); lookTimer = null; }
    if (currentTab === "tracker") renderTracker();
  }
  function askNow(peer) {
    const st = book.rels[peer], l = looks.get(peer);
    if (!st || !l) return;
    if (!C.sharesLocation(st, peer, Date.now())) { looks.delete(peer); return; }
    l.asked = Date.now();
    const ok = callNative("askLocation", peer, JSON.stringify({ ask: 1, name: st.profile.name || "Your partner" }));
    if (ok === undefined) l.note = "Finding someone only works in the app on a phone.";
  }
  function scheduleLooks() {
    clearTimeout(lookTimer);
    if (!looks.size || document.hidden) return;
    lookTimer = setTimeout(() => {
      for (const [peer, l] of looks) {
        if (Date.now() - l.since > LOOK_FOR_MS) { looks.delete(peer); continue; } // a look ends by itself
        askNow(peer);
      }
      if (currentTab === "tracker") renderTracker();
      scheduleLooks();
    }, LOOK_EVERY_MS);
  }
  document.addEventListener("visibilitychange", () => { if (!document.hidden && looks.size) { for (const p of looks.keys()) askNow(p); scheduleLooks(); } else clearTimeout(lookTimer); });

  /** A partner's phone answered (or couldn't be reached). */
  function onLocationAnswer(peer, json) {
    const l = looks.get(peer), st = book.rels[peer];
    if (!l || !st) return;
    let a = {};
    try { a = JSON.parse(json) || {}; } catch (e) { a = {}; }
    const name = partnerNameOf(st);
    const f = a.fix;
    if (f && Number.isFinite(f.lat) && Number.isFinite(f.lng) && Math.abs(f.lat) <= 90 && Math.abs(f.lng) <= 180) {
      const at = Date.now() - Math.max(0, Number(f.age) || 0) * 1000;
      if (!l.fix || at >= l.fix.at) l.fix = { lat: f.lat, lng: f.lng, acc: Number(f.acc) || -1, gps: !!f.gps, at };
    }
    l.note = a.off ? `${name} has switched sharing off.`
      : a.noperm ? `${name}'s phone won't let Pup Tracker read where it is right now (location permission). With the app closed, it needs "Allow all the time".`
      : a.gpsoff ? `Location is switched off on ${name}'s phone.`
      : a.away ? `Can't reach ${name}'s phone right now. It needs to be online, with Pup Tracker open or Live notifications on.`
      : a.wait && !l.fix ? `${name}'s phone is finding its GPS position…`
      : a.wait ? `Getting a fresher spot…` : "";
    if (a.off) looks.delete(peer);
    // The first spot opens in Google Maps by itself; after that, the button shows the newest.
    if (l.fix && !l.opened && currentTab === "tracker" && !document.hidden) { l.opened = true; openSpot(peer); }
    if (currentTab === "tracker") renderTracker();
  }
  function openSpot(peer) {
    const l = looks.get(peer), st = book.rels[peer];
    if (!l || !l.fix || !st) return;
    const ok = callNative("openMap", l.fix.lat, l.fix.lng, partnerNameOf(st));
    if (ok === false) toast("No maps app on this phone to show it in.");
  }
  function agoText(ms) {
    const s = Math.max(0, Math.round(ms / 1000));
    return s < 10 ? "just now" : s < 60 ? `${s} s ago` : s < 3600 ? `${Math.round(s / 60)} min ago` : "over an hour ago";
  }

  function renderTracker() {
    const box = $("#tracker-list");
    if (!box) return;
    renderMyRoutes();
    renderWalkHistory();
    const now = Date.now(), ls = locState();
    const watching = new Set(ls.watching || []);
    const rels = allRels().filter((st) => st.partner);
    if (!rels.length) { box.innerHTML = `<div class="empty">📍 Pair with someone first. Then you can agree to share where you are.</div>`; return; }
    const permNote = ls.permission === "none" ? "Pup Tracker doesn't have location permission yet: switching sharing on asks for it."
      : ls.permission === "foreground" && ls.askAlways ? `Your phone only answers while Pup Tracker is open. <button type="button" class="link-button" data-loc-always>Allow all the time</button> so it can answer when it's closed.`
      : "";
    box.innerHTML = rels.map((st) => withRel(st, () => {
      const peer = st.partner.deviceId, name = partnerNameOf(st);
      const agreed = !!C.locationAgreement(st, now);
      const mine = C.sharesLocation(st, st.deviceId, now), theirs = C.sharesLocation(st, peer, now);
      const pending = !agreed && (st.agreements || []).some((a) => !a.deleted && a.kind === "location");
      const l = looks.get(peer);
      let body;
      if (!agreed) {
        body = `<p class="muted">${pending ? `A location-sharing agreement with ${esc(name)} is waiting for one of you to agree (Agreements).` : `No location-sharing agreement with ${esc(name)} yet. Both of you have to agree first.`}</p>
          <div class="task-actions"><button type="button" class="task-action" data-loc-agree="${esc(peer)}">📜 ${pending ? "Open Agreements" : "Make one"}</button></div>`;
      } else {
        const fix = l && l.fix;
        const look = l ? `<div class="loc-look">
            <p>${fix ? `<strong>📍 Spot ${esc(agoText(now - fix.at))}</strong> · ${fix.acc > 0 ? `±${fix.acc} m` : "accuracy unknown"}${fix.gps ? "" : " · approximate"}` : ""}${l.note ? `${fix ? "<br>" : ""}<span class="muted tiny">${esc(l.note)}</span>` : ""}</p>
            <div class="task-actions">${fix ? `<button type="button" class="task-action accent" data-loc-map="${esc(peer)}">🗺️ Open in Google Maps</button>` : ""}<button type="button" class="task-action" data-loc-stop="${esc(peer)}">Stop looking</button></div>
          </div>` : "";
        body = `<label class="loc-switch"><input type="checkbox" data-loc-share="${esc(peer)}"${mine ? " checked" : ""}> <span>Share my location with ${esc(name)}</span></label>
          <p class="muted tiny">${mine ? `${esc(name)} can find you while they look, and you're told each time.` : "Off: your phone tells nobody where it is."}${watching.has(peer) ? ` <strong class="loc-now">👀 ${esc(name)} is looking now.</strong>` : ""}</p>
          ${mine && permNote ? `<p class="muted tiny">${permNote}</p>` : ""}
          ${theirs ? (l ? look : `<div class="task-actions"><button type="button" class="task-action accent" data-loc-find="${esc(peer)}">📍 Find ${esc(name)}</button></div>`)
            : `<p class="muted tiny">${esc(name)} isn't sharing their location with you.</p>`}`;
      }
      return tagRel(`<div class="panel card loc-card"><div class="card-head"><h3>${miniAvatar(peer)} ${esc(name)}</h3></div>${body}</div>`);
    })).join("");
  }

  $("#tracker-list").addEventListener("change", async (e) => {
    const box = e.target.closest("[data-loc-share]");
    if (!box) return;
    const st = book.rels[box.dataset.locShare];
    if (!st) return;
    if (!box.checked) {
      C.setShareLocation(st, false, { now: Date.now(), by: st.deviceId });
      save(); renderAll(); toast("Location sharing off");
      return;
    }
    box.checked = false;
    const ls = locState();
    if (ls.permission === "none") {
      if (!await ask("Allow location?", `So ${partnerNameOf(st)} can find you, Pup Tracker needs to read where your phone is. It only does that while someone you share with is looking, and tells you each time. Android asks next.`, "Continue")) return;
      locAfterPermission = st.partner.deviceId;
      callNative("requestLocationPermission", "while");
      return;
    }
    turnSharingOn(st);
  });
  let locAfterPermission = "", locWantAlways = false;
  async function turnSharingOn(st) {
    state = st;
    const r = C.setShareLocation(st, true, { now: Date.now(), by: st.deviceId });
    if (!r.ok) { toast(r.reason); return; }
    save(); renderAll();
    const ls = locState();
    if (!ls.on) toast("Location is switched off on this phone. Switch it on in Android settings so it can answer.");
    else toast(`Sharing with ${partnerNameOf(st)} 📍`);
    if (ls.permission === "foreground" && ls.askAlways && await ask("Answer with the app closed too?", `So ${partnerNameOf(st)} can find you while Pup Tracker is closed, choose "Allow all the time" on the next screen. You can skip this: then your phone only answers while the app is open.`, "Continue")) {
      locWantAlways = true;
      callNative("requestLocationPermission", "always");
    }
  }
  function onLocationPermission(state_) {
    const peer = locAfterPermission;
    locAfterPermission = "";
    if (locWantAlways) {
      locWantAlways = false;
      // Android may not ask again (asked before): its page for the app has it, under Permissions → Location.
      if (state_ === "foreground") { toast('Choose Permissions → Location → "Allow all the time"'); callNative("openAppSettings"); }
    }
    if (currentTab === "tracker") renderTracker();
    if (!peer) return;
    const st = book.rels[peer];
    if (state_ === "none") { toast("Without location permission your phone can't share where it is."); return; }
    if (st) turnSharingOn(st);
  }

  $("#tracker-list").addEventListener("click", (e) => {
    const b = e.target.closest("[data-loc-find],[data-loc-stop],[data-loc-map],[data-loc-agree],[data-loc-always]");
    if (!b) return;
    if (b.dataset.locFind) startLooking(b.dataset.locFind);
    else if (b.dataset.locStop) stopLooking(b.dataset.locStop);
    else if (b.dataset.locMap) openSpot(b.dataset.locMap);
    else if (b.dataset.locAgree) {
      const st = book.rels[b.dataset.locAgree];
      selectTab("agreements", false, true);
      if (st && !(st.agreements || []).some((a) => !a.deleted && a.kind === "location")) {
        openAgreementDialog(null);
        $("#agreement-kind").value = "location"; syncKindHint();
        if (!$("#agreement-title").value) $("#agreement-title").value = "Sharing where we are";
      }
    } else if (b.hasAttribute("data-loc-always")) {
      locWantAlways = true;
      callNative("requestLocationPermission", "always");
    }
  });

  // ------------------------------------------------------------ live notifications (see LiveService)

  /** Tell the Android side whether to keep listening while the app is closed, and how to word alerts. */
  function pushLive() {
    if (!native) return;
    const s = state.settings;
    callNative("setLive", JSON.stringify({
      on: !!(s.live && paired()), check: !!(s.bgCheck !== false && paired()), privacy: s.notificationPrivacy, sound: s.sound,
      quietEnabled: s.quietEnabled, quietStart: s.quietStart, quietEnd: s.quietEnd, partnerName: liveName()
    }));
    pushSnapshot();
  }
  /** The name in "Listening for …" (Android shows about 32 characters): the names, or "8 partners". */
  function liveName() { const list = partnerNames(); return list.length <= 32 ? list : `${book.order.length} partners`; }
  let snapshotTimer = null;
  /** While the app is closed, each partner's syncs are answered with this copy of what we share with them. */
  function pushSnapshot() {
    if (!native || !(state.settings.live || state.settings.bgCheck !== false) || !paired()) return;
    clearTimeout(snapshotTimer);
    snapshotTimer = setTimeout(() => {
      for (const st of allRels()) if (st.partner) callNative("setSnapshot", st.partner.deviceId, JSON.stringify(C.syncPayload(st, Date.now())));
    }, 1500);
  }
  /** What partners sent while the app was closed: merge it now, each into its own relationship. */
  function takeInbox() {
    const list = nativeJson("takeInbox");
    if (!Array.isArray(list)) return;
    for (const x of list) if (x && typeof x.payload === "string") mergeIncoming(x.payload, { away: true }, String(x.peer || ""));
  }

  function pushReminders() {
    if (!native) return;
    const now = Date.now();
    const today = C.dateKey(new Date(now));
    const reminders = [], ids = new Set(), active = new Set();
    let checkedIn = false;
    eachRel(() => {
      for (const r of C.computeReminders(state, now)) {
        if (!ids.has(r.id)) { ids.add(r.id); reminders.push(r); }
        // A shown or snoozed check-in reminder stays until today's check-in is done.
        if (r.id.startsWith("checkin-")) active.add(r.id);
      }
      C.activeNoticeIds(state, now).forEach((id) => active.add(id));
      if (C.hasCheckinOn(state, state.deviceId, today)) checkedIn = true;
    });
    if (!checkedIn) active.add(C.checkinReminderId(today));
    callNative("setReminders", JSON.stringify({ reminders, activeTaskIds: Array.from(active) }));
  }

  // ------------------------------------------------------------ formatting

  function fmtDue(due) {
    const d = C.toDate(due);
    if (!d) return "No valid due date";
    const now = new Date();
    const day = (x) => new Date(x.getFullYear(), x.getMonth(), x.getDate()).getTime();
    const diff = Math.round((day(d) - day(now)) / 86400000);
    const time = d.toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
    if (diff === 0) return `Today ${time}`;
    if (diff === 1) return `Tomorrow ${time}`;
    if (diff === -1) return `Yesterday ${time}`;
    return d.toLocaleString([], { weekday: "short", month: "short", day: "numeric", hour: "numeric", minute: "2-digit" });
  }
  function fmtWhen(ms) {
    const mins = Math.round((Date.now() - ms) / 60000);
    if (mins < 1) return "just now";
    if (mins < 60) return `${mins} min ago`;
    const h = Math.round(mins / 60);
    if (h < 24) return `${h} h ago`;
    return new Date(ms).toLocaleDateString([], { month: "short", day: "numeric" });
  }
  function memberName(id) {
    if (id === state.deviceId) return "You";
    const m = state.members[id];
    return (m && m.name) || (state.partner && state.partner.deviceId === id && state.partner.name) || "Partner";
  }
  function roleLabel(role) {
    const names = C.ROLE_NAMES[state.settings.roleNames] || C.ROLE_NAMES.organizer;
    return role === "organizer" ? names[0] : role === "participant" ? names[1] : state.partner ? "We both lead" : "Just me";
  }
  function personName(id) {
    if (id === state.deviceId) return state.profile.name || "You";
    return memberName(id);
  }
  // Owner/pup mode: see C.roles. The words come from the role names chosen on this phone.
  function R() { return C.roles(state); }
  function ownerWord() { return roleLabel("organizer"); }
  function pupWord() { return roleLabel("participant"); }
  function iAmOwner() { const r = R(); return r.mode === "owner-pup" && r.owner === state.deviceId; }
  function iAmPup() { const r = R(); return r.mode === "owner-pup" && r.pup === state.deviceId; }
  /**
   * The partner's own points when you both lead (2.7.2): each of you earns your own there, and this phone normally
   * shows only yours. Counted from this phone's copy, so points you sent show at once, before their phone syncs.
   * null in other set-ups (with a pup, this phone already shows the pup's points).
   */
  function theirPoints(now) {
    if (!state.partner || R().mode !== "equal") return null;
    return C.summary(state, now || Date.now(), state.partner.deviceId).balance;
  }
  function canManage() { return C.canManage(state, state.deviceId); }
  /** You both lead: what each of you sets is for the other (2.24.0). */
  function switches() { return !!state.partner && R().mode === "equal"; }
  /** May I change this task, routine or goal? As switches only what I set for them. */
  function leads(x) { return C.canLead(state, x, state.deviceId); }
  /** " for Kit" in a form's title when you both lead, so it's clear who it goes to. */
  function forWhom() { return switches() ? ` for ${partnerNameOf(state)}` : ""; }
  function defaultDue() {
    const d = new Date(Date.now() + 30 * 60000);
    d.setMinutes(d.getMinutes() < 30 ? 30 : 60, 0, 0);
    return C.formatLocal(d);
  }

  // ------------------------------------------------------------ toast & dialogs

  let toastTimer = 0;
  /** A short message at the bottom. action ({ label, run }): with a button, shown a little longer (2.18.3). */
  function toast(msg, action) {
    const el = $("#toast");
    el.textContent = msg;
    el.classList.toggle("act", !!action);
    if (action) {
      const b = document.createElement("button");
      b.type = "button"; b.className = "toast-act"; b.textContent = action.label;
      b.addEventListener("click", () => { el.classList.remove("show"); action.run(); });
      el.appendChild(b);
    }
    el.classList.add("show");
    clearTimeout(toastTimer); toastTimer = setTimeout(() => el.classList.remove("show"), action ? 6000 : 2400);
  }

  let lastFocus = null;
  function openDialog(d) { lastFocus = document.activeElement; d.showModal(); }
  document.addEventListener("close", (e) => {
    if (e.target.tagName === "DIALOG" && lastFocus && document.contains(lastFocus)) { try { lastFocus.focus(); } catch (err) { /* ignore */ } }
  }, true);
  document.addEventListener("click", (e) => { const c = e.target.closest("[data-close]"); if (c) c.closest("dialog").close(); });

  /** Accessible replacement for window.confirm / alert. Resolves true when confirmed. */
  // opts.extraLabel (2.14): a third button, which resolves "extra". opts.useBy: ask for an optional "use by" date;
  // OK then resolves { useBy: "YYYY-MM-DD" or "" }.
  function ask(title, message, okLabel, opts) {
    const d = $("#confirm-dialog");
    $("#confirm-title").textContent = title;
    $("#confirm-message").textContent = message;
    const ok = $("#confirm-ok"), cancel = $("#confirm-cancel"), extra = $("#confirm-extra");
    ok.textContent = okLabel || "OK";
    ok.className = opts && opts.danger ? "danger" : "primary";
    cancel.hidden = !!(opts && opts.alertOnly);
    cancel.textContent = (opts && opts.cancelLabel) || "Cancel";
    extra.hidden = !(opts && opts.extraLabel);
    extra.textContent = (opts && opts.extraLabel) || "";
    const useBy = !!(opts && opts.useBy);
    $("#confirm-useby-row").hidden = !useBy;
    $("#confirm-useby").value = ""; $("#err-confirm-useby").textContent = "";
    $("#confirm-useby").min = C.dateKey(new Date());
    return new Promise((resolve) => {
      const done = (v) => { ok.onclick = cancel.onclick = extra.onclick = null; d.removeEventListener("cancel", onCancel); d.close(); resolve(v); };
      const onCancel = (e) => { e.preventDefault(); done(false); };
      ok.onclick = () => {
        if (!useBy) return done(true);
        const v = $("#confirm-useby").value, chk = C.useByFrom(v, Date.now());
        if (!chk.ok) { $("#err-confirm-useby").textContent = chk.message; return; }
        done({ useBy: v });
      };
      extra.onclick = () => done("extra");
      cancel.onclick = () => done(false);
      d.addEventListener("cancel", onCancel);
      openDialog(d);
      (opts && opts.alertOnly ? ok : cancel).focus();
    });
  }

  // ------------------------------------------------------------ sounds (one shared AudioContext)

  let audio = null;
  // A real recorded dog-training clicker, bundled with the app. If it can't play, the synthesized click is used.
  let clickerEl = null;
  function playClickerFile(fallback) {
    try {
      if (!clickerEl) { clickerEl = new Audio("sounds/clicker.mp3"); clickerEl.preload = "auto"; }
      clickerEl.volume = Math.max(0, Math.min(1, state.settings.volume));
      clickerEl.currentTime = 0;
      const p = clickerEl.play();
      if (p && p.catch) p.catch(fallback);
      return true;
    } catch (e) { return false; }
  }
  /**
   * Where hearing the clicker isn't free (2.5.11): a pup (owner/pup), or anyone with a self-click price agreed. There the
   * clicker plays only when the partner clicks or as a paid self-click, never as a sound test or a "done" sound.
   */
  function paidClickRel() {
    const now = Date.now();
    return allRels().find((st) => {
      const r = C.roles(st);
      if (r.mode === "owner-pup") return r.owner !== st.deviceId;
      if (r.mode === "equal") return true; // switches agree a price too (2.24.0)
      const a = C.selfClickAgreement(st, now);
      return !!(a && a.points > 0);
    }) || null;
  }
  function playSound(kind) {
    // The "done" sound (no kind): the chime instead of the clicker where clicks aren't free, or ticking a task off and
    // on again would be a free click.
    const sound = kind || (state.settings.sound === "clicker" && paidClickRel() ? "chime" : state.settings.sound);
    if (sound === "off") return;
    try {
      audio = audio || new (window.AudioContext || window.webkitAudioContext)();
      if (audio.state === "suspended") audio.resume();
      const t0 = audio.currentTime, peak = Math.max(0.0001, 0.18 * state.settings.volume);
      const tone = (freq, start, len, type, toFreq) => {
        const osc = audio.createOscillator(), gain = audio.createGain();
        osc.type = type || "sine";
        osc.frequency.setValueAtTime(freq, t0 + start);
        if (toFreq) osc.frequency.exponentialRampToValueAtTime(toFreq, t0 + start + len);
        gain.gain.setValueAtTime(peak, t0 + start);
        gain.gain.exponentialRampToValueAtTime(0.0001, t0 + start + len);
        osc.connect(gain); gain.connect(audio.destination);
        osc.start(t0 + start); osc.stop(t0 + start + len + 0.02);
      };
      if (sound === "clicker") {
        if (playClickerFile(() => tone(1450, 0, 0.09))) return;
        tone(1450, 0, 0.09);
      } else if (sound === "chime") { tone(880, 0, 0.25); tone(1320, 0.11, 0.3); }
      else if (sound === "pop") tone(320, 0, 0.09, "sine", 900);
    } catch (e) { /* audio unavailable: stay silent */ }
  }

  // ------------------------------------------------------------ rendering

  /** Draw a person's avatar (photo or emoji, collar or ring, badge) into an .avatar element. */
  function paintAvatar(el, p, role) {
    const look = C.avatarLook(p, role);
    el.dataset.collar = look.color;
    el.dataset.frame = look.frame;
    el.innerHTML = avatarInner(look);
  }
  function avatarInner(look) {
    // look.photo has passed C.validPhoto: a base64 data: URL only, so it is safe in src.
    return (look.photo ? `<img class="avatar-photo" src="${look.photo}" alt="">` : `<span class="avatar-emoji">${esc(look.emoji)}</span>`)
      + (look.frame === "collar" ? `<i class="collar"></i>` : "")
      + (look.badge ? `<b class="avatar-badge">${esc(look.badge)}</b>` : "");
  }
  function miniAvatar(id) {
    const p = id === state.deviceId ? state.profile : (state.members[id] || {});
    const look = C.avatarLook(p, id === state.deviceId ? state.profile.role : C.roleOf(state, id));
    return `<span class="avatar mini" data-collar="${esc(look.color)}" data-frame="${esc(look.frame)}" aria-hidden="true">${avatarInner(look)}</span>`;
  }

  // Look (2.17): this phone's colours and choices, kept apart from the synced data (see look.js).
  const L = window.PupLook;
  let look = L.load(state.profile.theme);
  let lookShown = "";
  function applyLook() {
    const key = JSON.stringify(look);
    if (key !== lookShown) { L.apply(look, headless ? null : callNative); lookShown = key; }
    paintAvatar($("#hero-avatar"), state.profile, state.profile.role);
  }
  function lookChanged() { L.save(look); applyLook(); renderLook(); renderAll(); }

  function latestOwnCheckin() {
    let best = null;
    for (const st of allRels()) { const c = C.latestCheckin(st, st.deviceId); if (c && (!best || c.at > best.at)) best = c; }
    return best;
  }

  function renderHeader() {
    const now = Date.now();
    const sums = eachShown(() => C.summary(state, now));
    applyLook();
    $("#greeting").textContent = `Welcome, ${state.profile.name || "pup"}!`;
    // Several partners shown together: today's progress is yours (what you do, alone or shared). Each person you
    // oversee has their own line in the people list below.
    let done = 0, due = 0;
    if (multi()) {
      eachRel(() => { const c = C.todayCounts(state, now, state.deviceId, ["mine", "shared"]); done += c.done; due += c.due; });
    } else {
      done = sums.reduce((n, x) => n + x.today.done, 0); due = sums.reduce((n, x) => n + x.today.due, 0);
    }
    $("#done-count").textContent = done;
    $("#total-count").textContent = due;
    $("#due-word").textContent = multi() ? "for you today" : "due today";
    const pct = due ? Math.round((done / due) * 100) : 0;
    $("#progress-bar").style.width = pct + "%";
    $("#progress-track").setAttribute("aria-valuenow", String(pct));
    $("#progress-label").textContent = !due ? (multi() ? "Nothing of yours is due today." : "Nothing due today. Enjoy the day!")
      : done === due ? "Everything for today is done. Well done!"
      : `${due - done} left for today`;
    if (multi()) {
      // Points are kept per relationship: each person's line shows them.
      $("#balance-chip").hidden = true;
      const waiting = allRels().filter((st) => attentionOf(st).length).length;
      $("#hero-sub").textContent = waiting ? `${waiting === 1 ? "One person needs" : `${waiting} people need`} you. Tap someone to see just their things.`
        : "Nobody's waiting on you. Tap someone to see just their things.";
    } else {
      $("#balance-chip").hidden = false;
      const sum = sums[0], r = R();
      const pupName = r.mode === "owner-pup" ? personName(r.pup) : "";
      $("#balance-chip").textContent = iAmOwner() ? `${pupName}: ${sum.balance} pts` : `${sum.balance} pts`;
      $("#hero-sub").textContent = iAmOwner() ? `You're overseeing ${pupName}, your ${pupWord().toLowerCase()}.`
        : iAmPup() ? `Your ${ownerWord().toLowerCase()} ${personName(r.owner)} sets your tasks. Small steps count.`
        : state.profile.role === "organizer" && !state.partner ? `Pair with your ${pupWord().toLowerCase()} in Settings to start overseeing.`
        : "Small steps count. Celebrate what gets done.";
    }
    renderOverview();
    renderClicker();
    const with_ = allRels().filter(linked).map(partnerNameOf);
    $("#status-text").textContent = state.settings.paused ? "PAUSED" : with_.length > 1 ? `${with_.length} PARTNERS` : with_.length ? `PAIRED WITH ${with_[0].toUpperCase()}` : "ON THIS DEVICE";
    $("#status-pill").setAttribute("aria-label", (state.settings.paused ? "Paused. " : "") + (with_.length ? `Paired with ${andList(with_)}. Open your partners in Settings.` : "Not paired. Open Settings to pair."));
    $("#status-pill").classList.toggle("paused", !!state.settings.paused);
    $("#pause-banner").hidden = !state.settings.paused;
    renderPartnerAlert();
    const mine = latestOwnCheckin();
    $("#quick-checkin-label").textContent = mine
      ? `How are you right now? Last check-in: ${COLOR_LABEL[mine.color].toLowerCase()}, ${fmtWhen(mine.at)}.`
      : "How are you right now?";
    // Highlight the colour you last checked in with, so the current state is never ambiguous.
    $$("[data-quick]").forEach((b) => {
      const cur = !!mine && b.dataset.quick === mine.color;
      b.classList.toggle("current", cur);
      b.setAttribute("aria-pressed", cur ? "true" : "false");
    });
  }

  /** On the owner's phone: how each pup is doing and what is waiting, at a glance. */
  function renderOverview() {
    const box = $("#pup-overview");
    if (multi()) { renderPeople(box); return; }
    box.classList.remove("people");
    const parts = eachShown(() => {
      if (!iAmOwner()) return "";
      const pup = R().pup, m = state.members[pup] || {};
      const last = C.latestCheckin(state, pup);
      const waiting = (state.requests || []).filter((q) => !q.deleted && q.to === state.deviceId && q.status === "pending").length;
      const open = (state.consequences || []).filter((q) => !q.deleted && q.to === pup && (q.status === "pending" || q.status === "accepted")).length;
      return `<div class="overview-rel" data-rel="${esc(relOf(state))}"><div class="overview-row"><span class="overview-who">${miniAvatar(pup)} <strong>${esc(personName(pup))}</strong>${m.paused ? ` <span class="chip-soft">Taking a break</span>` : ""}</span>
      <span>${last ? `<span class="light-dot ${last.color}" aria-hidden="true"></span> ${esc(COLOR_LABEL[last.color])} <span class="muted tiny">${esc(fmtWhen(last.at))}</span>` : `<span class="muted">No check-in yet</span>`}</span></div>
      <div class="row wrap">${waiting ? `<button class="primary small" data-overview-requests>🙋 ${waiting} request${waiting > 1 ? "s" : ""} waiting</button>` : `<span class="muted tiny">No requests waiting.</span>`}${open ? ` <span class="chip-soft">${open} open consequence${open > 1 ? "s" : ""}</span>` : ""}</div></div>`;
    }).filter(Boolean);
    box.hidden = !parts.length;
    box.innerHTML = parts.join("");
  }

  // ------------------------------------------------------------ people: who needs you (2.6.0)

  /** What in this relationship waits for you (see C.attention). */
  function attentionOf(st) { return withRel(st, () => C.attention(state, state.deviceId, Date.now())); }
  const ATT_WORDS = {
    request: (n) => `🙋 ${n} request${n > 1 ? "s" : ""}`, proof: (n) => `📸 ${n} to check`, consequence: (n) => `⚖️ ${n > 1 ? `${n} consequences` : "a consequence"} to answer`,
    agreement: (n) => `📜 ${n} agreement${n > 1 ? "s" : ""} to look at`, review: () => "🗓️ review due", letter: (n) => `💌 ${n > 1 ? `${n} letters` : "a letter"} to open`,
    late: (n) => `⏰ ${n} late`, yellow: (n) => `💛 ${n} to decide`
  };
  /** "🙋 1 request · 📸 2 to check" (an alert is shown on its own). */
  function attentionText(list) {
    const counts = new Map();
    for (const x of list) if (x.kind !== "alert") counts.set(x.kind, (counts.get(x.kind) || 0) + 1);
    return Array.from(counts, ([k, n]) => ATT_WORDS[k](n)).join(" · ");
  }
  /** How urgently someone needs you: a red first, then yellow, then anything waiting, then everyone else. */
  function urgency(list) {
    const a = list.find((x) => x.kind === "alert");
    return a ? (a.color === "red" ? 0 : 1) : list.length ? 2 : 3;
  }

  let peopleAll = false;
  const PEOPLE_ROWS = 5;
  /** Several partners: one line each, the people who need you first. Tap a line to see just their things. */
  function renderPeople(box) {
    box.classList.add("people");
    const now = Date.now();
    const rows = allRels().map((st, i) => withRel(st, () => {
      const id = state.partner.deviceId, name = partnerNameOf(state), m = state.members[id] || {};
      const att = attentionOf(st), alert = att.find((x) => x.kind === "alert");
      const last = C.latestCheckin(state, id);
      const pts = C.summary(state, now).balance;
      const r = R();
      const mayClick = r.mode !== "owner-pup" || iAmOwner();
      const clickWhy = mayClick ? C.canClick(state) : "";
      const burst = clickRel === state ? clickBurst : 0;
      const sub = alert ? `<span class="light-dot ${alert.color}" aria-hidden="true"></span> <strong>${alert.color === "red" ? "Called red" : "Checked in yellow"}</strong> ${esc(fmtWhen(alert.at))}${attentionText(att) ? " · " + esc(attentionText(att)) : ""}`
        : m.paused ? "🌙 Taking a break"
        : att.length ? esc(attentionText(att))
        : last ? `<span class="light-dot ${last.color}" aria-hidden="true"></span> ${esc(COLOR_LABEL[last.color])} ${esc(fmtWhen(last.at))}` : `<span class="muted">No check-in yet</span>`;
      const html = `<div class="person-row${att.length ? " needs" : ""}${alert ? " alert-" + alert.color : ""}" data-rel="${esc(id)}" style="${pcStyle(id)}">
        <button type="button" class="person-open" data-focus="${esc(id)}" aria-label="Show only ${esc(name)}'s things">
          ${miniAvatar(id)}
          <span class="person-text"><span class="person-name"><strong>${esc(name)}</strong> <small>${esc(roleTag(st))} · <span class="person-pts">${iAmOwner() ? `${pts} pts` : theirPoints(now) === null ? `you: ${pts} pts` : `you: ${pts} · ${esc(name)}: ${theirPoints(now)} pts`}</span></small></span>
          <span class="person-sub">${sub}</span></span>
        </button>
        ${mayClick ? `<button type="button" class="person-click" data-click="send" aria-label="Click ${esc(name)}"${clickWhy ? ` aria-disabled="true"` : ""}>${burst ? `🔔 ×${burst}` : "🔔"}</button>` : ""}
      </div>`;
      return { rank: urgency(att), i, html };
    }));
    rows.sort((a, b) => a.rank - b.rank || a.i - b.i);
    const show = peopleAll ? rows : rows.slice(0, PEOPLE_ROWS);
    box.hidden = false;
    box.innerHTML = show.map((x) => x.html).join("")
      + (rows.length > PEOPLE_ROWS ? `<button type="button" class="link-button people-more" data-people-all>${peopleAll ? "Show fewer" : `Show all ${rows.length}`}</button>` : "");
  }
  $("#pup-overview").addEventListener("click", (e) => {
    if (e.target.closest("[data-people-all]")) { peopleAll = !peopleAll; renderHeader(); return; }
    if (e.target.closest('[data-click="send"]')) tapClick();
  });

  /** The row of people above the sections: Everyone, then each partner, with how many things wait for you. */
  function renderPeopleBar() {
    const bar = $("#people-bar");
    bar.hidden = !many() || currentTab === "settings" || currentTab === "profile"; // nothing there is per person
    if (bar.hidden) return;
    const f = focusRel();
    bar.innerHTML = `<button type="button" class="pchip${f ? "" : " on"}" data-focus=""${f ? "" : ` aria-current="true"`}>👥 Everyone</button>`
      + allRels().map((st) => withRel(st, () => {
        const id = st.partner.deviceId, att = attentionOf(st), alert = att.find((x) => x.kind === "alert");
        const on = f === st;
        return `<button type="button" class="pchip${on ? " on" : ""}" data-focus="${esc(id)}" style="${pcStyle(id)}"${on ? ` aria-current="true"` : ""} aria-label="${esc(partnerNameOf(st))}${att.length ? `, ${att.length} waiting for you` : ""}">
          ${miniAvatar(id)}<span class="pchip-name">${esc(partnerNameOf(st))}</span>${alert ? `<span class="light-dot ${alert.color}" aria-hidden="true"></span>` : att.length ? `<b class="pbadge" aria-hidden="true">${att.length}</b>` : ""}
        </button>`;
      })).join("");
    const on = bar.querySelector(".pchip.on");
    if (on && on.scrollIntoView && f) { const l = on.offsetLeft - bar.scrollLeft; if (l < 0 || l + on.offsetWidth > bar.clientWidth) bar.scrollLeft = on.offsetLeft - 12; }
  }
  document.addEventListener("click", (e) => {
    const b = e.target.closest("[data-focus]");
    if (!b) return;
    const id = b.dataset.focus;
    setFocus(focusId === id && id ? "" : id);
  });

  /** Small counts on the bottom tabs: what waits for you there, with everyone (never filtered). */
  function renderNavBadges() {
    const counts = {}, seen = seenAlerts();
    // A yellow or red you've marked seen no longer counts here (it stayed for a whole day before 2.15.2); the dot by
    // their name and their check-in card still show it.
    for (const st of allRels()) for (const x of attentionOf(st)) if (!(x.kind === "alert" && seen.has(x.id))) counts[x.tab] = (counts[x.tab] || 0) + 1;
    counts.connect = (counts.connect || 0) + totalUnread(); // unread messages (2.9)
    for (const tab of ["tasks", "rewards", "connect", "agreements"]) {
      const b = $(`#tab-${tab}`);
      let badge = b.querySelector(".tab-badge");
      const n = counts[tab] || 0;
      if (!n) { if (badge) badge.remove(); continue; }
      if (!badge) { badge = document.createElement("b"); badge.className = "tab-badge"; b.appendChild(badge); }
      badge.textContent = n > 9 ? "9+" : String(n);
      badge.setAttribute("aria-label", `${n} waiting`);
    }
  }

  // ------------------------------------------------------------ clicker

  function renderClicker() {
    const row = $("#clicker-row");
    // Several partners shown: each person's line has its own 🔔. Tap a person for self-clicks with them.
    const html = multi() ? "" : eachShown(clickerHtml).join("");
    row.hidden = !html;
    row.innerHTML = html;
  }

  function clickerHtml() {
    const r = R();
    const isPaired = !!state.partner;
    // Someone who picked the owner role sees their Click button even before pairing (greyed out, with the reason).
    const ownerAlone = !isPaired && C.roleOf(state, state.deviceId) === "organizer";
    const showSend = (isPaired || ownerAlone) && !(r.mode === "owner-pup" && !iAmOwner());
    const sendWhy = showSend ? (ownerAlone ? pairFirstForClicks() : C.canClick(state)) : "";
    const showSelf = !iAmOwner() && !ownerAlone;
    if (!showSend && !showSelf) return "";
    const self = C.canSelfClick(state, Date.now(), allRels());
    const one = !multi(), burst = clickRel === state ? clickBurst : 0;
    return `<div class="clicker-rel" data-rel="${esc(relOf(state))}">`
      + (showSend ? `<button class="primary clicker-btn"${one ? ` id="click-send"` : ""} data-click="send"${sendWhy ? ` aria-disabled="true"` : ""}>${burst ? `🔔 ×${burst}` : `🔔 Click ${isPaired ? esc(personName(state.partner.deviceId)) : `your ${esc(pupWord().toLowerCase())}`}`}</button>` : "")
      + (showSend && sendWhy ? `<p class="muted tiny">${esc(sendWhy)}</p>` : "")
      + (showSelf ? `<button class="secondary clicker-btn"${one ? ` id="click-self"` : ""} data-click="self"${self.ok ? "" : ` aria-disabled="true"`}>🔔 Click myself${one ? "" : ` (${esc(partnerNameOf(state))})`}${self.cost ? ` · ${self.cost} pts` : ""}</button>` : "")
      + (showSelf && !self.ok ? `<p class="muted tiny">${esc(self.reason)}</p>` : "")
      + `</div>`;
  }

  function pairFirstForClicks() {
    return `Pair with your ${C.roleOf(state, state.deviceId) === "organizer" ? pupWord().toLowerCase() : "partner"} in Settings first to send clicks.`;
  }

  let clickBurst = 0, clickTimer = null, clickRel = null;
  /** Quick taps add up (×2, ×3…) and go out together a moment after the last tap. */
  function tapClick() {
    const why = C.canClick(state);
    if (why) { toast(why); return; }
    if (clickBurst && clickRel !== state) { clearTimeout(clickTimer); sendClicks(); }
    clickRel = state;
    clickBurst = Math.min(C.LIMITS.clicks, clickBurst + 1);
    if (state.settings.sound !== "off") playSound("clicker");
    const b = $(`.hero [data-rel="${relOf(state)}"] [data-click="send"]`); if (b) b.textContent = `🔔 ×${clickBurst}`;
    const pressed = document.activeElement && document.activeElement.closest && document.activeElement.closest('[data-click="send"]');
    if (pressed || b) L.ripple(pressed || b, undefined, undefined, true);
    clearTimeout(clickTimer);
    clickTimer = setTimeout(sendClicks, 1200);
  }
  function sendClicks() {
    const n = clickBurst, st = clickRel;
    clickBurst = 0; clickRel = null;
    if (!n || !st) return;
    withRel(st, () => {
      const res = C.sendNote(state, { clicks: n, text: "", emoji: "🐾" }, ctx());
      if (!res.ok) { toast(res.errors[0].message); renderAll(); return; }
      persist(); pushReminders(); pushSnapshot(); renderAll();
      toast(`🔔 Clicked ${personName(state.partner.deviceId)}${n > 1 ? ` ×${n}` : ""}`);
      syncSoon([state.partner.deviceId]);
    });
  }
  function selfClick() {
    const res = C.selfClick(state, ctx(), allRels());
    if (!res.ok) { toast(res.errors[0].message); return; }
    playSound("clicker"); buzz(1);
    if (res.cost) { save(); renderAll(); }
    toast(res.cost ? `🔔 Click! (−${res.cost} pts)` : "🔔 Click!");
  }
  function buzz(n) { try { if (navigator.vibrate) navigator.vibrate(n > 1 ? [45, 90, 45] : 45); } catch (e) { /* no vibration */ } }
  function playClicks(n) {
    if (state.settings.sound === "off") return;
    for (let i = 0; i < Math.min(n, 10); i++) setTimeout(() => playSound("clicker"), i * 380);
  }
  $("#clicker-row").addEventListener("click", (e) => {
    if (e.target.closest('[data-click="send"]')) tapClick();
    else if (e.target.closest('[data-click="self"]')) selfClick();
  });

  /** Alerts already marked seen on this phone (ids; before 2.6.0 it was a single id). */
  function seenAlerts() {
    const raw = storageGet("pup_alert_seen") || "";
    try { const v = JSON.parse(raw); if (Array.isArray(v)) return new Set(v.map(String)); } catch (e) { /* a single id */ }
    return new Set(raw ? [raw] : []);
  }
  /**
   * Every partner's current yellow or red not yet marked seen, never filtered by who is shown: a red always comes
   * first (before 2.6.0 a newer yellow from someone else could hide it), then the newest.
   */
  function unseenAlerts() {
    const seen = seenAlerts(), list = [];
    eachRel((st) => { const a = C.partnerAlert(state, Date.now()); if (a && !seen.has(a.id)) list.push({ a, st }); });
    return list.sort((x, y) => (y.a.color === "red") - (x.a.color === "red") || y.a.at - x.a.at);
  }
  function renderPartnerAlert() {
    const list = unseenAlerts();
    $("#partner-alert").hidden = !list.length;
    if (!list.length) return;
    const { a: alert, st } = list[0];
    withRel(st, () => {
      const who = memberName(alert.by);
      $("#partner-alert-dot").className = "light-dot " + alert.color;
      const needs = alert.needs.length ? ` They'd like: ${alert.needs.map((n) => NEED_LABEL[n].toLowerCase()).join(", ")}.` : "";
      const note = alert.note ? ` “${alert.note}”` : "";
      const more = list.length > 1 ? ` Also: ${andList(list.slice(1).map((x) => `${withRel(x.st, () => memberName(x.a.by))} (${x.a.color})`))}.` : "";
      $("#partner-alert-text").textContent = (alert.color === "red"
        ? `${who} called red ${fmtWhen(alert.at)}. Please stop and check in with them gently.${needs}${note}`
        : `${who} checked in yellow ${fmtWhen(alert.at)}: time to slow down and talk.${needs}${note}${C.yellowBoard(state, state.deviceId, Date.now()).decide.length ? " Then say which tasks still need doing (Tasks)." : ""}`) + more;
      $("#partner-alert-seen").textContent = list.length > 1 ? "Seen all" : "Seen";
    });
  }

  /** "at 6:00 PM" (today), "tomorrow", "Sat at 9:00 AM" or "Dec 12" for when a task opens (a time unless midnight). */
  function opensLabel(ms) {
    const d = new Date(ms), now = new Date(), tm = new Date(now.getFullYear(), now.getMonth(), now.getDate() + 1);
    const at = d.getHours() || d.getMinutes() ? ` at ${d.toLocaleTimeString([], { hour: "numeric", minute: "2-digit" })}` : "";
    if (d.toDateString() === now.toDateString()) return at ? at.trim() : "today";
    if (d.toDateString() === tm.toDateString()) return "tomorrow" + at;
    if (ms - now.getTime() < 6 * 86400000) return d.toLocaleDateString([], { weekday: "short" }) + at;
    return d.toLocaleDateString([], { month: "short", day: "numeric" }) + at;
  }

  /** The running walk, if any (read at most once a second while drawing). */
  let liveWalkCache = { at: 0, v: {} };
  function liveWalk() {
    if (!native || headless) return {};
    if (Date.now() - liveWalkCache.at > 1000) liveWalkCache = { at: Date.now(), v: nativeJson("walkState") || {} };
    return liveWalkCache.v;
  }
  /** This person's latest walk for a route task that isn't handed in (or was sent back / taken back). */
  function unusedWalk(t) {
    const used = new Set((state.submissions || []).filter((x) => !x.deleted && x.walkId && (x.status === "pending" || x.status === "approved")).map((x) => x.walkId));
    return (state.walks || []).filter((w) => !w.deleted && w.by === state.deviceId && w.taskId === t.id && w.stop !== "cancel" && !used.has(w.id)).sort((a, b) => b.at - a.at)[0] || null;
  }

  function taskRow(t, done) {
    const label = C.repeatLabel(t.repeat);
    const dueMs = C.toMillis(t.due);
    const earlier = !done && Number.isFinite(dueMs) && dueMs < Date.now();
    const me = state.deviceId;
    // Ticked off or approved by the owner / the other person: locked for good (2.13.7).
    const locked = done && C.doneLocked(state, t.id);
    let lead = locked
      ? `<input class="task-check locked" type="checkbox" id="chk-${esc(t.id)}" data-id="${esc(t.id)}" checked disabled title="Done and locked" aria-label="Done and locked: ${esc(t.title)}">`
      : `<input class="task-check" type="checkbox" id="chk-${esc(t.id)}" data-id="${esc(t.id)}" ${done ? "checked" : ""} aria-label="${done ? "Mark not done" : "Mark complete"}: ${esc(t.title)}">`;
    let proofMeta = locked ? `<span class="chip-proof" title="Checked off or approved by the other person, so it can't be undone">🔒 Locked</span> ` : "", proofActions = "";
    // The messages written when it was handed in and when it was approved stay on the task (2.18.2), and the ones
    // left on it once it was done (2.18.3).
    let notes = [];
    // The next copy of a repeating task waits for its day (2.10.1).
    const opens = done ? 0 : C.opensAt(state, t);
    const notYet = opens > Date.now();
    if (done && C.needsProof(t)) {
      const sub = C.latestSubmission(state, t.id);
      if (sub && sub.status === "approved") notes = taskNotes(sub, true);
      if (sub && sub.status === "approved" && (sub.photos.length || sub.audio)) proofActions = `<button class="task-action" data-review="${esc(sub.id)}" aria-label="See what was handed in for ${esc(t.title)}">📸</button>`;
      if (t.route) proofActions += sub && sub.walkId && C.walkById(state, sub.walkId) ? `<button class="task-action" data-walk-saved="${esc(sub.walkId)}" aria-label="See the walk for ${esc(t.title)}" title="See the walk">🗺️</button>`
        : `<button class="task-action" data-walk-view="${esc(t.id)}" aria-label="See the route for ${esc(t.title)}" title="See the route">🗺️</button>`;
      const sw = t.steps && sub && sub.walkId ? C.walkById(state, sub.walkId) : null;
      if (sw) proofMeta += `<span class="chip-proof">👣 ${esc(num(sw.steps))} steps</span> `;
    }
    if (!done && C.needsProof(t)) {
      const sub = C.latestSubmission(state, t.id);
      const pending = sub && sub.status === "pending" ? sub : null;
      const mayHandIn = C.canHandIn(state, t, me) && !C.canSkipProof(state, me, t);
      const extra = C.proofLabel(t.proof) ? ` + ${esc(C.proofLabel(t.proof))}` : "";
      proofMeta = t.route ? `<span class="chip-proof">🗺️ ${esc(km(t.route.len))} walk${extra}</span> `
        : t.steps ? `<span class="chip-proof">👣 ${esc(num(t.steps.goal))} steps${extra}</span> `
        : `<span class="chip-proof">📸 ${esc(C.proofLabel(t.proof))}</span> `;
      if (pending) {
        notes = taskNotes(pending, false);
        const reviewer = C.proofReviewer(state, pending);
        proofMeta += `<span class="chip-wait">⏳ ${reviewer === me ? "Handed in: check it" : `Waiting for ${esc(memberName(reviewer))}`}</span> `;
        if (C.canReviewProof(state, pending, me)) proofActions = `<button class="task-action accent" data-review="${esc(pending.id)}" aria-label="Check the proof for ${esc(t.title)}">Check</button>`;
        else if (pending.by === me) proofActions = `<button class="task-action" data-withdraw="${esc(pending.id)}" aria-label="Take back what you handed in for ${esc(t.title)}">Take back</button>`;
        if (!C.canSkipProof(state, me, t)) lead = `<span class="task-lock" aria-hidden="true">⏳</span>`;
      } else {
        if (sub && sub.status === "returned") proofMeta += `<span class="chip-back">↩️ Sent back${sub.reply ? `: ${esc(sub.reply)}` : ""}</span> `;
        if (mayHandIn && t.route) {
          // A walking route (2.19.0): 🚶 starts (or reopens) the walk; a saved walk can be handed in.
          const lw = liveWalk(), walking = lw.running && lw.mode === "walk" && lw.taskId === t.id, kept = unusedWalk(t);
          lead = `<button class="task-proof-btn" data-walk="${esc(t.id)}" aria-label="${walking ? "Back to the walk" : "Start the walk"}: ${esc(t.title)}">🚶</button>`;
          if (walking) proofMeta += `<span class="chip-wait">🚶 Walking now</span> `;
          else if (kept && !headless) { proofMeta += `<span class="chip-wait">Walk saved: ${kept.pct}%</span> `; proofActions = `<button class="task-action accent" data-handin="${esc(t.id)}" aria-label="Hand in the walk for ${esc(t.title)}">Hand in</button>`; }
        } else if (mayHandIn && t.steps) {
          // A step goal (2.20.0): 👣 opens the counter; a saved count can be handed in.
          const ss = stepSession(), counting = ss.taskId === t.id, kept = unusedWalk(t);
          lead = `<button class="task-proof-btn" data-steps="${esc(t.id)}" aria-label="${counting ? "See the step count" : "Count steps"}: ${esc(t.title)}">👣</button>`;
          if (counting) proofMeta += `<span class="chip-wait">${ss.paused ? "⏸️ Paused at" : "👣 Counting:"} ${esc(num(ss.steps || 0))}</span> `;
          else if (kept && !headless) { proofMeta += `<span class="chip-wait">Counted: ${esc(num(kept.steps))}</span> `; proofActions = `<button class="task-action accent" data-handin="${esc(t.id)}" aria-label="Hand in the steps for ${esc(t.title)}">Hand in</button>`; }
        } else if (mayHandIn) lead = `<button class="task-proof-btn" data-handin="${esc(t.id)}" aria-label="Hand in proof: ${esc(t.title)}">📸</button>`;
      }
      if (t.route && !mayHandIn && !headless) proofActions += `<button class="task-action" data-walk-view="${esc(t.id)}" aria-label="See the route for ${esc(t.title)}" title="See the route">🗺️</button>`;
    }
    // After a yellow check-in (2.10.3): still due, can wait, or not decided yet.
    const ys = done ? "" : C.yellowStatus(state, t, Date.now());
    if (ys) {
      const decider = C.canDecideYellow(state, me, C.missTarget(state, t));
      const txt = ys === "due" ? "Still due" : ys === "wait" ? "Can wait" : decider ? "Decide above" : `${partnerNameOf(state)} will decide after you talk`;
      proofMeta = `<span class="chip-yellow">💛 ${esc(txt)}</span> ` + proofMeta;
    }
    if (notYet) {
      lead = `<span class="task-lock" aria-hidden="true">🔒</span>`;
      proofMeta = `<span class="chip-soft">Opens ${esc(opensLabel(opens))}</span> ` + proofMeta;
    }
    if (done) {
      for (const n of C.taskMessages(state, t.id)) notes.push(`<p class="task-note${n.by === me ? " mine" : ""}"><b>💬 ${esc(memberName(n.by))}:</b> “${esc(n.text)}”</p>`);
      const mine = C.myTaskMessage(state, t.id, me);
      if (!headless) proofActions = `<button class="task-action" data-tasknote="${esc(t.id)}" aria-label="${mine ? "Change your message on" : "Leave a message on"} ${esc(t.title)}" title="${mine ? "Change your message" : "Leave a message"}">💬</button>` + proofActions;
    }
    // Asking about this task (2.18.6): whoever doesn't set the tasks can ask to pause, change or take it off.
    const iLead = leads(t);
    if (!done && !iLead && state.partner && !headless) {
      const asked = C.pendingTaskRequest(state, t.id);
      if (asked) proofMeta += `<span class="chip-wait">🙋 ${asked.change === "remove" ? "Asked to take it off" : asked.change === "pause" ? `Asked to pause ${asked.routineId ? "the routine" : "it"} ${esc(pauseLength(asked))}` : "Asked to change it"}${earlier && C.askHold(state, t, Date.now()).wait ? ". It isn't missed while this waits" : ""}</span> `;
      else proofActions += `<button class="task-action" data-task-ask="${esc(t.id)}" aria-label="Ask about ${esc(t.title)}: pause, change or take it off" title="Ask to pause, change or take it off">🙋</button>`;
    }
    if (t.dueFrom && !done) proofMeta += `<span class="chip-soft">⏸️ Paused: due ${esc(fmtDue(t.due))}</span> `;
    const titleEl = lead.startsWith("<input") ? `<label class="task-title" for="chk-${esc(t.id)}">` : `<span class="task-title"${lead.includes("data-handin") ? ` data-handin="${esc(t.id)}"` : lead.includes("data-walk=") ? ` data-walk="${esc(t.id)}"` : lead.includes("data-steps=") ? ` data-steps="${esc(t.id)}"` : ""}>`;
    // A routine step: its time and routine are shown on the routine card, and it's changed through the routine.
    const step = !!t.routineId;
    const when = step ? (earlier ? `<span class="chip-soft">Late</span>` : "") : `${earlier ? `<span class="chip-soft">Earlier</span> ` : ""}${esc(fmtDue(t.due))}${t.note ? " · " + esc(t.note) : ""}`;
    const chip = step ? "" : relChip(t);
    return tagRel(`<article class="task ${done ? "done" : ""}${t.routineId ? " step" : ""}">
      ${lead}
      <div class="task-main">
        ${titleEl}${esc(t.title)}${label ? `<span class="task-repeat">${esc(label)}</span>` : ""}${titleEl.startsWith("<label") ? "</label>" : "</span>"}
        ${chip || proofMeta || when ? `<div class="task-meta">${chip}${proofMeta}${when}</div>` : ""}
        ${notes.length ? `<div class="task-notes">${notes.join("")}</div>` : ""}
      </div>
      <span class="points">+${t.points} pts</span>
      ${(iLead && !done && !headless) || (iLead && !step) || proofActions ? `<div class="task-actions">
        ${proofActions}
        ${iLead && !done && !headless ? `<button class="task-action" data-task-pause="${esc(t.id)}" aria-label="Pause ${esc(t.title)} for a while" title="Pause for a while">⏸️</button>` : ""}
        ${iLead && !step ? `${done || C.editLock(state, t, Date.now()) ? "" : `<button class="task-action" data-edit="${esc(t.id)}" aria-label="Edit ${esc(t.title)}">Edit</button>`}
        <button class="task-action delete" data-delete="${esc(t.id)}" aria-label="Delete ${esc(t.title)}">×</button>` : ""}
      </div>` : ""}
    </article>`);
  }

  /** How long a request asks to pause something: "until Fri, Mar 6" or "for 2 h 30 min". */
  function pauseLength(q) { return q.minutes ? `for ${C.durationLabel(q.minutes)}` : `until ${fmtUseBy(C.toMillis(q.until + "T12:00"))}`; }

  /** What was said with a hand-in (its message) and, once approved, the approver's message, as lines under a task. */
  function taskNotes(sub, withReply) {
    const lines = [];
    if (sub.note) lines.push(`<p class="task-note"><b>💬 ${esc(memberName(sub.by))}:</b> “${esc(sub.note)}”</p>`);
    if (withReply && sub.reply) lines.push(`<p class="task-note reply"><b>✅ ${esc(memberName(sub.reviewedBy))}:</b> “${esc(sub.reply)}”</p>`);
    return lines;
  }

  // ------------------------------------------------------------ walking routes (2.19.0)
  //
  // The one who sets tasks records a route by walking it (or imports a GPX file); the walker starts the walk on their
  // phone, which records GPS in WalkService (also with the screen off) and checks it against the route with
  // C.analyzeWalk. The route is drawn here as lines (no map pictures: those would come from an outside service).
  // "Open in Google Maps" hands the maps app walking directions through up to 9 points of the route.

  let routeDraft = null;          // the route in the task form: null = none
  let routeFormSnapshot = null;   // the task form while its route is being recorded
  let walkUi = null;              // the walk dialog: { phase, mode, taskId, share, fixes, timer, walk, ended }

  /** Feet and miles, or metres (2.22.0): this phone's choice, else what its region uses. Only how distances are shown. */
  function inFeet() {
    const u = localStorage.getItem("pup_units");
    return u === "feet" || (u !== "metric" && /[-_](US|LR|MM)\b/i.test(navigator.language || ""));
  }
  function unitRow() {
    return `<label class="unit-row">Show distances in <select data-units><option value="feet"${inFeet() ? " selected" : ""}>feet and miles</option><option value="metric"${inFeet() ? "" : " selected"}>metres and km</option></select></label>`;
  }
  function km(m) {
    if (inFeet()) { const f = m * 3.28084, mi = m / 1609.344; return f < 1000.5 ? `${Math.round(f)} ft` : `${mi.toFixed(mi >= 10 ? 1 : 2)} mi`; }
    return m >= 1000 ? `${(m / 1000).toFixed(m >= 10000 ? 1 : 2)} km` : `${Math.round(m)} m`;
  }
  function minutes(ms) { const m = Math.round(ms / 60000); return m < 60 ? `${m} min` : `${Math.floor(m / 60)} h ${String(m % 60).padStart(2, "0")} min`; }
  const ARROWS = ["↑", "↗", "→", "↘", "↓", "↙", "←", "↖"];
  function arrow(deg) { return ARROWS[Math.round(((deg % 360) + 360) % 360 / 45) % 8]; }

  /**
   * The route as a drawing: a soft band as wide as "close enough", the route line, the parts walked, the walked track
   * (green on the route, red off it), start and finish, where you are, a scale and north. opts: { a: analyzeWalk
   * result, track: [[latE5, lngE5]] (a shared walk), raw: [{lat, lng}] (a recording), small }.
   */
  function routeSvg(route, opts) {
    let o = opts || {};
    // A shared path: which parts were on the route (and which pieces were walked), worked out the same way.
    // The path is stored simplified (corners only), so points are filled in every few metres at a walking pace first.
    if (!o.a && route && o.track && o.track.length > 1) o = { ...o, a: C.analyzeWalk(route, densePath(o.track)) };
    const ref = route ? route.pts[0] : o.raw && o.raw.length ? C.toE5(o.raw[0].lat, o.raw[0].lng) : null;
    if (!ref) return `<div class="walk-map-empty">${o.raw ? "Waiting for GPS…" : ""}</div>`;
    const proj = C.projector(ref);
    const rxy = route ? route.pts.map(proj) : [];
    const track = o.a ? o.a.track.map((t) => ({ p: t.p, off: t.off }))
      : o.track ? o.track.map((p) => ({ p: proj(p), off: false }))
      : o.raw ? o.raw.map((f) => ({ p: proj(C.toE5(f.lat, f.lng)), off: false })) : [];
    const all = rxy.concat(track.map((t) => t.p)).concat(o.a && o.a.here ? [o.a.here] : []);
    if (!all.length) return `<div class="walk-map-empty">Waiting for GPS…</div>`;
    let minX = Infinity, minY = Infinity, maxX = -Infinity, maxY = -Infinity;
    for (const [x, y] of all) { minX = Math.min(minX, x); maxX = Math.max(maxX, x); minY = Math.min(minY, y); maxY = Math.max(maxY, y); }
    const corridor = route ? route.corridor : 0;
    let w = Math.max(maxX - minX, 80), h = Math.max(maxY - minY, 80);
    const pad = Math.max(w, h) * 0.08 + corridor;
    // A steady shape: at least as tall as 3/4 of the width, so a straight route isn't a sliver.
    if (h < w * 0.75) { const d = (w * 0.75 - h) / 2; minY -= d; maxY += d; h = w * 0.75; }
    // And a tall, narrow route gets its sides, so the N and the scale stand beside it.
    if (w < h * 1.15) { const d = (h * 1.15 - w) / 2; minX -= d; maxX += d; w = h * 1.15; }
    // Room below for the scale, so it never sits on the route.
    const foot = o.small ? 0 : Math.max(w, h) * 0.09;
    const vx = minX - pad, vw = w + pad * 2, vh = h + pad * 2 + foot, top = maxY + pad;
    const X = (p) => (p[0] - vx).toFixed(1), Y = (p) => (top - p[1]).toFixed(1);
    const pts = (list) => list.map((p) => `${X(p)},${Y(p)}`).join(" ");
    const k = Math.max(vw / 320, vh / 240); // about one screen pixel, for text and markers (a tall route is shown smaller)
    let svg = `<svg class="route-svg${o.small ? " small" : ""}" viewBox="0 0 ${vw.toFixed(1)} ${vh.toFixed(1)}" role="img" aria-label="${route ? `Route map, ${km(route.len)}` : "Recorded path"}">`;
    if (rxy.length) {
      svg += `<polyline class="rt-band" points="${pts(rxy)}" style="stroke-width:${corridor * 2}"/>`;
      svg += `<polyline class="rt-line" points="${pts(rxy)}"/>`;
      if (o.a && o.a.pieces) {
        let seg = [];
        const flush = () => { if (seg.length > 1) svg += `<polyline class="rt-done" points="${pts(seg)}"/>`; seg = []; };
        o.a.pieces.forEach((p, i) => { if (o.a.ticked[i]) seg.push(p); else flush(); });
        flush();
      }
    }
    if (track.length > 1) {
      let seg = [track[0].p], off = track[0].off;
      const flush = () => { if (seg.length > 1) svg += `<polyline class="${off ? "rt-off" : "rt-walk"}" points="${pts(seg)}"/>`; };
      for (let i = 1; i < track.length; i++) {
        seg.push(track[i].p);
        if (track[i].off !== off) { flush(); seg = [track[i].p]; off = track[i].off; }
      }
      flush();
    }
    if (rxy.length) {
      const s = rxy[0], e = rxy[rxy.length - 1], loop = Math.hypot(s[0] - e[0], s[1] - e[1]) < 15;
      if (!loop) svg += `<circle class="rt-end" cx="${X(e)}" cy="${Y(e)}" r="${(7 * k).toFixed(1)}"/><circle class="rt-end-in" cx="${X(e)}" cy="${Y(e)}" r="${(3 * k).toFixed(1)}"/>`;
      else svg += `<circle class="rt-loop" cx="${X(s)}" cy="${Y(s)}" r="${(11 * k).toFixed(1)}"/>`;
      svg += `<circle class="rt-start" cx="${X(s)}" cy="${Y(s)}" r="${(7 * k).toFixed(1)}"/>`;
    } else if (track.length) {
      const s = track[0].p;
      svg += `<circle class="rt-start" cx="${X(s)}" cy="${Y(s)}" r="${(7 * k).toFixed(1)}"/>`;
    }
    const here = o.live && o.a && o.a.here ? o.a.here : o.raw && track.length ? track[track.length - 1].p : null;
    if (here && !o.small) {
      svg += `<circle class="rt-here-ring" cx="${X(here)}" cy="${Y(here)}" r="${(14 * k).toFixed(1)}"/>`;
      // An arrow the way they face (turned by walkFlatTick), or a dot while that isn't known.
      svg += Number.isFinite(o.facing) ? `<g transform="translate(${X(here)} ${Y(here)}) scale(${k.toFixed(3)})"><path class="rt-arrow" transform="rotate(${Math.round(o.facing)})" d="M0 -11L8 8L0 4L-8 8Z"/></g>`
        : `<circle class="rt-here" cx="${X(here)}" cy="${Y(here)}" r="${(6.5 * k).toFixed(1)}"/>`;
    }
    if (!o.small) {
      // Scale: a round length about a quarter of the width.
      const nice = inFeet() ? [60.96, 152.4, 304.8, 402.336, 804.672, 1609.344, 3218.688, 8046.72, 16093.44].find((n) => n >= vw / 5) || 32186.88
        : [20, 50, 100, 200, 250, 500, 1000, 2000, 5000, 10000].find((n) => n >= vw / 5) || 20000;
      const sx = pad * 0.5, sy = vh - pad * 0.45;
      svg += `<line class="rt-scale" x1="${sx.toFixed(1)}" y1="${sy.toFixed(1)}" x2="${(sx + nice).toFixed(1)}" y2="${sy.toFixed(1)}"/>`;
      svg += `<text class="rt-text" x="${(sx + nice / 2).toFixed(1)}" y="${(sy - 5 * k).toFixed(1)}" style="font-size:${(11 * k).toFixed(1)}px">${km(nice)}</text>`;
      svg += `<text class="rt-text rt-north" x="${(vw - 14 * k).toFixed(1)}" y="${(20 * k).toFixed(1)}" style="font-size:${(13 * k).toFixed(1)}px">N↑</text>`;
    }
    return svg + `</svg>`;
  }

  /** A stored (simplified) path as fixes every 5 m or less, timed at a walking pace. */
  function densePath(track) {
    const out = [];
    let at = 0;
    for (let i = 0; i < track.length; i++) {
      if (i > 0) {
        const a = track[i - 1], b = track[i], d = C.geoDist(a, b), n = Math.max(1, Math.ceil(d / 5));
        for (let k = 1; k <= n; k++) {
          at += d / n / 1.4 * 1000;
          out.push({ lat: (a[0] + (b[0] - a[0]) * k / n) / 1e5, lng: (a[1] + (b[1] - a[1]) * k / n) / 1e5, acc: 10, at: Math.round(at) });
        }
      } else out.push({ lat: track[0][0] / 1e5, lng: track[0][1] / 1e5, acc: 10, at: 0 });
    }
    return out;
  }

  /** Walking directions for the maps app: start, finish and up to 9 points along the way, as coordinates. */
  function mapsLink(route) {
    const p = route.pts, ll = (q) => `${(q[0] / 1e5).toFixed(5)}%2C${(q[1] / 1e5).toFixed(5)}`;
    // Points evenly spread along the route's length.
    const cum = [0];
    for (let i = 1; i < p.length; i++) cum.push(cum[i - 1] + C.geoDist(p[i - 1], p[i]));
    const total = cum[cum.length - 1], via = [];
    const n = Math.min(9, Math.max(0, p.length - 2));
    for (let j = 1; j <= n; j++) {
      const at = total * j / (n + 1);
      let i = cum.findIndex((c) => c >= at);
      if (i <= 0) i = 1;
      const f = (at - cum[i - 1]) / Math.max(1e-9, cum[i] - cum[i - 1]);
      via.push([Math.round(p[i - 1][0] + f * (p[i][0] - p[i - 1][0])), Math.round(p[i - 1][1] + f * (p[i][1] - p[i - 1][1]))]);
    }
    return `https://www.google.com/maps/dir/?api=1&origin=${ll(p[0])}&destination=${ll(p[p.length - 1])}${via.length ? `&waypoints=${via.map(ll).join("%7C")}` : ""}&travelmode=walking`;
  }

  async function openInMaps(route) {
    if (!native) { toast("Opening the maps app needs the Pup Tracker app on Android."); return; }
    if (!await ask("Open in Google Maps?", "Google Maps gets the route's points to show walking directions (it may pick slightly different streets between them). The app's own check is what counts. Come back here when you're done.", "Open")) return;
    if (!callNative("openDirections", mapsLink(route))) toast("Couldn't open the maps app.");
  }

  /** A walk in words: distance, time, how much of the route, and anything to look at. */
  function num(n) { return Number(n || 0).toLocaleString("en-US"); }

  /** A step count for a step-goal task (2.20.0). */
  function stepFacts(w) {
    const facts = [`<span><b>${esc(num(w.steps))}</b> steps</span>`, `<span>goal <b>${esc(num(w.goal))}</b></span>`, `<span><b>${esc(minutes(w.ms))}</b></span>`];
    const notes = [w.finished ? `<span class="walk-ok">🏁 Goal reached</span>` : `<span class="walk-warn">Goal not reached (${w.pct}%)</span>`];
    if (w.mock) notes.push(`<span class="walk-bad">⚠️ Counted in a test mode</span>`);
    if (w.stop === "unsafe") notes.push(`<span class="walk-warn">🛑 Stopped: didn't feel safe</span>`);
    return `<div class="walk-facts">${facts.join("")}</div><div class="walk-notes">${notes.join("")}</div>`;
  }

  function walkFacts(w, route) {
    if (w.kind === "steps") return stepFacts(w);
    const facts = [`<span><b>${esc(km(w.dist))}</b> walked</span>`, `<span><b>${esc(minutes(w.ms))}</b></span>`, `<span><b>${w.pct}%</b> of the route</span>`];
    if (w.steps >= 0) facts.push(`<span><b>${esc(num(w.steps))}</b> steps</span>`);
    const notes = [];
    if (w.finished) notes.push(`<span class="walk-ok">🏁 Reached the finish</span>`);
    else notes.push(`<span class="walk-warn">Didn't reach the finish</span>`);
    notes.push(w.off ? `<span class="walk-warn">↪️ Off the route ${w.off}× (${esc(minutes(w.offMs))}, up to ${esc(km(w.maxOff))} away)</span>` : `<span class="walk-ok">✓ Stayed on the route</span>`);
    if (w.fast) notes.push(`<span class="walk-bad">⚠️ Faster than walking at times</span>`);
    if (w.mock) notes.push(`<span class="walk-bad">⚠️ A fake-location app was on</span>`);
    if (w.nostep) notes.push(`<span class="walk-bad">⚠️ Moved without steps at times (a car or bike?)</span>`);
    if (w.steps === -1) notes.push(`<span class="walk-warn">👣 Steps weren't counted</span>`);
    if (w.gapMs >= 120000) notes.push(`<span class="walk-warn">📡 No GPS for ${esc(minutes(w.gapMs))}</span>`);
    if (w.stop === "unsafe") notes.push(`<span class="walk-warn">🛑 Stopped: didn't feel safe</span>`);
    if (w.stop === "cancel") notes.push(`<span class="walk-warn">⏸️ Stopped by a pause</span>`);
    return `<div class="walk-facts">${facts.join("")}</div><div class="walk-notes">${notes.join("")}</div>`;
  }

  // --- the task form

  /** A task is a walking route or a step goal (2.20.0), not both: choosing one hides the other. */
  function syncStepsField() {
    const on = $("#steps-toggle").checked && !routeDraft;
    $("#steps-options").hidden = !on;
    $("#steps-field").hidden = !!routeDraft;
    $("#route-field").hidden = on;
  }
  $("#steps-toggle").addEventListener("change", () => { syncStepsField(); if ($("#steps-toggle").checked) $("#steps-goal").focus(); });

  function renderRouteField() {
    syncStepsField();
    const has = !!routeDraft;
    $("#route-preview").hidden = !has;
    $("#route-info").hidden = !has;
    $("#route-remove").hidden = !has;
    $("#route-options").hidden = !has;
    $("#route-hint").hidden = has;
    $("#route-record").hidden = !native;
    $("#route-gpx").hidden = !native;
    const mine = myRoutes(); // routes kept in Tracker → My routes can be used here too (2.21.1)
    $("#route-mine").hidden = !mine.length;
    $("#route-mine").innerHTML = `<option value="">🗺️ Use one of My routes…</option>` + mine.map((x) => `<option value="${esc(x.id)}">${esc(x.name)} (${esc(km(x.route.len))})</option>`).join("");
    $("#route-nonative").hidden = !!native || has;
    $("#route-record").textContent = has ? "🔴 Record again" : "🔴 Record by walking it";
    $("#err-route").textContent = "";
    if (!has) return;
    for (const [i, word] of [[0, " (strict)"], [1, ""], [2, ""], [3, " (relaxed)"]]) { const op = $("#route-corridor").options[i]; op.textContent = km(Number(op.value)) + word; }
    $("#route-corridor").value = String(routeDraft.corridor);
    $("#route-auto").value = String([75, 85, 95].includes(routeDraft.auto) ? routeDraft.auto : routeDraft.auto ? 85 : 0);
    $("#route-preview").innerHTML = routeSvg(routeDraft, {});
    $("#route-info").textContent = `${km(routeDraft.len)} · ${routeDraft.src === "gpx" ? "from a GPX file" : "recorded"} · about ${minutes(routeDraft.len / 1.3 * 1000)} at a walk`;
    routeAutoHint();
  }

  function routeAutoHint() {
    const auto = Number($("#route-auto").value) || 0, r = R();
    $("#route-auto-hint").textContent = r.mode === "solo" ? "It counts as soon as you finish the walk."
      : auto ? `It counts by itself once ${auto}% was walked and the finish reached, with no fake GPS and nothing faster than walking. Anything less, you check it.`
      : r.mode === "owner-pup" ? `${personName(r.pup)} hands the walk in and you approve it, as with photos.` : `${partnerNameOf(state)} hands the walk in and you approve it, as with photos.`;
  }
  $("#route-auto").addEventListener("change", routeAutoHint);
  $("#route-corridor").addEventListener("change", () => { if (routeDraft) { routeDraft.corridor = Number($("#route-corridor").value); $("#route-preview").innerHTML = routeSvg(routeDraft, {}); } });
  $("#route-remove").addEventListener("click", () => { routeDraft = null; renderRouteField(); });
  $("#route-mine").addEventListener("change", () => {
    const x = myRoute($("#route-mine").value);
    if (!x) return;
    routeDraft = JSON.parse(JSON.stringify(x.route));
    renderRouteField();
    if (!$("#task-title").value.trim()) $("#task-title").value = x.name;
    toast(`Using “${x.name}” 🗺️`);
  });
  let gpxTarget = "task";          // where an opened GPX file goes: the task form, or My routes (2.19.1)
  $("#route-gpx").addEventListener("click", () => openGpxList("task"));

  // --- the GPX files on this phone (2.23.0): listed in the app, each one opening to show its route

  let gpxList = null;              // the newest list from the phone, or null while it's being made
  /** The list, for a task's route ("task") or to keep one in My routes ("mine"). */
  async function openGpxList(target) {
    gpxTarget = target;
    if (callNative("gpxAccess") === "ok") { showGpxList(); return; }
    const a = await ask("Find the GPX files on your phone?",
      "Android only lets an app see files from other apps if you allow it. Android calls it \"All files access\", or asks about files on your device.\n\nTap Continue, switch it on for Pup Tracker, then come back.\n\nAndroid's page will say the app could read, change and delete all files, because it has no smaller switch for this. Pup Tracker only looks for files ending in .gpx, never changes them, and sends nothing unless you share a route yourself. You can switch it off again any time.",
      "Continue", { extraLabel: "Pick one file instead" });
    if (a === "extra") callNative("openGpx");
    else if (a) callNative("askGpxAccess");
  }
  /** Back from Android's question. */
  function gpxAccessAnswered(ok) {
    if (ok) { showGpxList(); return; }
    ask("Not switched on", "Without it Android hides the files from Pup Tracker, so they can't be listed. You can pick one file yourself instead.", "Pick a file", { cancelLabel: "Close" })
      .then((yes) => { if (yes) callNative("openGpx"); });
  }
  function showGpxList() {
    gpxList = null;
    renderGpxList();
    if (!$("#gpx-dialog").open) openDialog($("#gpx-dialog"));
    callNative("scanGpxFiles");
  }
  function renderGpxList() {
    const box = $("#gpx-list"), status = $("#gpx-status");
    if (!gpxList) { status.textContent = "Looking through your phone…"; box.innerHTML = ""; return; }
    const n = gpxList.length;
    status.textContent = !n ? "No GPX files found." : `${n === 1 ? "1 file" : `${num(n)} files`}, newest first. Tap one to see its route.`;
    box.innerHTML = n ? gpxList.map((f) => {
      const file = f.name.replace(/\.gpx$/i, ""), day = f.at ? new Date(f.at).toLocaleDateString(undefined, { day: "numeric", month: "short", year: "numeric" }) : "";
      const under = [f.title && f.title !== file ? f.name : "", f.folder || "Main folder", day].filter(Boolean);
      return `<details class="gpx-item" data-gpx="${esc(f.id)}"><summary><span><b>${esc(f.title || file)}</b><span class="muted tiny">${under.map(esc).join(" · ")}</span></span></summary><div class="gpx-body"></div></details>`;
    }).join("") : `<p class="muted tiny">Save or export a route as GPX from your walking app (to Downloads, for example), then open this again. Files a walking app keeps only for itself, or only online, can't be seen here.</p>`;
  }
  /** A file was opened in the list: read it once, and show its route with the button to use it. */
  function openGpxItem(item) {
    const body = item.querySelector(".gpx-body"), f = (gpxList || []).find((x) => x.id === item.dataset.gpx);
    if (!f || body.childElementCount) return;
    const text = callNative("readGpxFile", f.id) || "", pts = text ? C.parseGpx(text) : [];
    const r = !text ? { error: "That file couldn't be read (or it's larger than 10 MB)." } : pts.length < 2 ? { error: "There's no route in this file." }
      : C.makeRoute(pts, { src: "gpx", corridor: gpxTarget === "task" && routeDraft ? routeDraft.corridor : 40 });
    if (r.error) { body.innerHTML = `<p class="muted tiny">${esc(r.error)}</p>`; return; }
    f.route = r.route;
    body.innerHTML = `<div class="walk-map">${routeSvg(r.route, {})}</div>
      <div class="walk-facts"><span><b>${esc(km(r.route.len))}</b></span><span>about <b>${esc(minutes(r.route.len / 1.3 * 1000))}</b> at a walk</span></div>
      <button type="button" class="primary" data-gpx-use>${gpxTarget === "mine" ? "Keep in My routes" : "Use this route"}</button>`;
  }
  $("#gpx-list").addEventListener("toggle", (e) => { if (e.target.matches(".gpx-item") && e.target.open) openGpxItem(e.target); }, true);
  $("#gpx-list").addEventListener("click", (e) => {
    const b = e.target.closest("[data-gpx-use]");
    if (!b) return;
    const f = gpxList.find((x) => x.id === b.closest(".gpx-item").dataset.gpx), name = f.title || f.name.replace(/\.gpx$/i, "");
    $("#gpx-dialog").close();
    if (gpxTarget === "mine") { keepNewRoute(f.route, name.slice(0, 60)); return; }
    routeDraft = f.route;
    renderRouteField();
    if (!$("#task-title").value.trim()) $("#task-title").value = name;
    toast(`Using “${name}” 🗺️`);
  });

  $("#route-record").addEventListener("click", async () => {
    if (!await ask("Record a route?", "Walk the route once with the phone. Pup Tracker follows the GPS (also with the screen off) and makes the route from it. When you're back, tap Stop and use it.", "Start recording")) return;
    // Keep what's in the form; it comes back when the route is done.
    routeFormSnapshot = taskFormValues();
    try { localStorage.setItem("pup_route_form", JSON.stringify({ ...routeFormSnapshot, rel: relOf(state), at: Date.now() })); } catch (e) { /* only a convenience */ }
    // The form closes only once recording really runs (Android may ask for location first).
    startWalkNative({ mode: "record", title: routeFormSnapshot.title || "New route" }, () => { $("#task-dialog").close(); openWalkDialog({ phase: "record", mode: "record" }); });
  });

  function taskFormValues() {
    return { editing: editingTaskId, title: $("#task-title").value, due: $("#task-due").value, points: $("#task-points").value, note: $("#task-note").value,
      repeat: $("#task-repeat").value, photos: $("#task-proof-photos").value, voice: $("#task-proof-voice").checked };
  }

  /** Back to the task form after recording: what was typed, plus the new route. */
  function reopenTaskForm(route) {
    let snap = routeFormSnapshot;
    if (!snap) { try { snap = JSON.parse(localStorage.getItem("pup_route_form") || "null"); } catch (e) { snap = null; } }
    try { localStorage.removeItem("pup_route_form"); } catch (e) { /* ignore */ }
    routeFormSnapshot = null;
    if (snap && snap.rel && relById(snap.rel)) state = relById(snap.rel);
    const task = snap && snap.editing ? state.tasks.find((x) => x.id === snap.editing && !x.deleted) : null;
    if (!canManage()) { toast("Only the one who sets tasks can add a route."); return; }
    openTaskDialog(task, { route });
    if (snap && !task) {
      $("#task-title").value = snap.title || ""; if (snap.due) $("#task-due").value = snap.due;
      $("#task-points").value = snap.points || 10; $("#task-note").value = snap.note || "";
      $("#task-proof-photos").value = snap.photos || "0"; $("#task-proof-voice").checked = !!snap.voice;
    }
  }

  function routeFromGpx(text, done) {
    const pts = C.parseGpx(text);
    if (pts.length < 2) { ask("No route in that file", "That file has no track or route points. Export the route as GPX (a track) and try again.", "OK", { alertOnly: true }); return; }
    const r = C.makeRoute(pts, { src: "gpx", corridor: routeDraft ? routeDraft.corridor : 40 });
    if (r.error) { ask("Can't use that route", r.error, "OK", { alertOnly: true }); return; }
    done(r.route);
  }

  /** A GPX file shared with (or opened in) Pup Tracker: start a task with it. */
  function useSharedGpx(text) {
    const st = canManage() ? state : allRels().find((x) => withRel(x, canManage));
    if (!st) { routeFromGpx(text, (route) => keepNewRoute(route, gpxName(text))); return; } // kept, to send (2.19.1)
    state = st;
    routeFromGpx(text, (route) => { selectTab("tasks", false, true); openTaskDialog(null, { route }); toast("Route imported 🗺️ Fill in the task and add it."); });
  }

  // --- the walk dialog

  function relOfTask(taskId) { return relWhere((st) => st.tasks.some((x) => x.id === taskId && !x.deleted)); }

  const WALK_POWER = {
    restricted: ["Battery limits will stop this", "Pup Tracker's battery setting is “Restricted”, so Android stops it soon after you leave the app or switch the screen off. Tap Open settings, then Battery, and choose “Unrestricted”.", "openBatterySettings"],
    "saver-gps": ["Power saving stops the GPS", "Power saving is on, and on this phone it stops or slows the GPS while the screen is off. Switch it off for the walk, or keep the screen on.", "openPowerSaving"],
    saver: ["Power saving is on", "Some phones stop the GPS while the screen is off when power saving is on, and parts of the walk would be missing. It's best to switch it off for the walk.", "openPowerSaving"],
    optimized: ["Phone in your pocket?", "Pup Tracker keeps going with the screen off and while you listen to music. Some phones (Samsung especially) still stop apps to save battery. To be safe, tap Open settings, then Battery, and choose “Unrestricted”. You're only asked this once.", "openBatterySettings"]
  };
  const walkPowerTold = () => { try { const x = JSON.parse(localStorage.getItem("pup_walk_power") || "[]"); return Array.isArray(x) ? x : []; } catch (e) { return []; } };
  /** Before it starts (2.23.2): what on this phone could stop the GPS in a pocket. False: not now (they went to the settings). */
  async function walkPowerOk() {
    for (const w of C.walkPowerWarnings(nativeJson("walkPower"), walkPowerTold())) {
      const [title, text, open] = WALK_POWER[w.kind];
      const go = await ask(title, text, w.sure ? "Start anyway" : "Start", { extraLabel: "Open settings", cancelLabel: "Not now" });
      if (go && !w.sure) localStorage.setItem("pup_walk_power", JSON.stringify([...walkPowerTold(), w.kind]));
      if (go === "extra") { callNative(open); return false; }
      if (!go) return false;
    }
    return true;
  }

  async function startWalkNative(cfg, then) {
    // Location permission and GPS first (walkStart says so); then the battery, right before it really starts.
    const st = nativeJson("walkState") || {};
    if (st.permission && st.gps && !st.running) {
      if (!await walkPowerOk()) return;
      // A pause may have come in, or the walk been closed, while the question was open.
      if (cfg.mode === "walk" && (!walkUi || walkUi.taskId !== cfg.taskId || !$("#walk-dialog").open || dialogRel("#walk-dialog").settings.paused)) return;
    }
    const r = callNative("walkStart", JSON.stringify(cfg));
    if (r === "ok") { then(); return; }
    if (r === "permission") {
      ask("Allow location?", "A walk needs the phone's location while it runs. Android asks next; \"While using the app\" is enough. Then tap Start again.", "Continue").then((ok) => { if (ok) callNative("requestLocationPermission", "while"); });
    } else if (r === "gps-off") ask("Location is off", "Switch on Location in the phone's quick settings, then tap Start again.", "OK", { alertOnly: true });
    else if (r === "busy") { toast("A walk is already running."); checkWalkRunning(true); }
    else toast(native ? "The walk couldn't start." : "Walks need the Pup Tracker app on Android.");
  }

  function openWalk(taskId, phase) {
    const home = relOfTask(taskId);
    if (!home) return;
    state = home;
    const live = native ? nativeJson("walkState") || {} : {};
    if (live.running && live.mode === "walk" && live.taskId === taskId) { openWalkDialog({ phase: "live", mode: "walk", taskId, share: !!live.share }); return; }
    if (live.running) { toast("Another walk (or a recording) is running."); checkWalkRunning(true); return; }
    openWalkDialog({ phase: phase || "ready", mode: "walk", taskId, share: false });
  }

  function openWalkDialog(ui) {
    stopWalkTimer();
    walkUi = { fixes: [], ...ui };
    walkView.forget(); walkFacing = {}; // a new walk: forget where the last one was
    if (walkUi.phase === "live" || walkUi.phase === "record") { walkUi.fixes = nativeJson("walkFixes", 0) || []; walkUi.timer = setInterval(pollWalk, 2000); }
    else if ((walkUi.phase === "ended" || walkUi.phase === "record-ended") && !walkUi.fixes.length) walkUi.fixes = nativeJson("walkFixes", 0) || [];
    renderWalk();
    const d = $("#walk-dialog");
    d.dataset.rel = relOf(state);
    if (!d.open) openDialog(d);
  }

  function stopWalkTimer() { if (walkUi && walkUi.timer) { clearInterval(walkUi.timer); walkUi.timer = 0; } }

  function pollWalk() {
    if (!walkUi || !$("#walk-dialog").open) { stopWalkTimer(); return; }
    const more = nativeJson("walkFixes", walkUi.fixes.length) || [];
    if (more.length) walkUi.fixes = walkUi.fixes.concat(more);
    // A pause (a red check-in, or pausing in Settings) stops the walk: saved as it is.
    if (walkUi.phase === "live" && !walkUi.finishing && dialogRel("#walk-dialog").settings.paused) { finishWalk("cancel"); return; }
    const st = nativeJson("walkState") || {};
    if (!st.running && !walkUi.finishing) {
      // Ended without Finish: Android stopped it, location went away, or 4 hours passed.
      stopWalkTimer();
      walkUi.ended = st.stop || "ended";
      walkUi.phase = walkUi.mode === "record" ? "record-ended" : "ended";
    }
    withRel(dialogRel("#walk-dialog"), renderWalk);
  }

  $("#walk-close").addEventListener("click", () => { $("#walk-dialog").close(); });
  $("#walk-dialog").addEventListener("close", () => {
    const wasLive = walkUi && (walkUi.phase === "live" || walkUi.phase === "record");
    stopWalkTimer();
    hideWalkView();
    if (wasLive) toast("The walk goes on 🐾 Tap its notification (or 🚶 on the task) to come back.");
  });

  // --- the walking view (2.22.0): the path on the ground ahead, turning with the phone; or the whole map, north up

  let walkFacing = {}, compassLow = 0, compassHintAt = 0, flatTimer = 0, flatLast = 0, screenKept = false;
  const walkView = window.PupWalkView.create($("#walk-view"), faceStep);
  const wants3d = () => localStorage.getItem("pup_walk_view") !== "flat";

  /** One step of which way they face (called about 30 times a second): turns the sign's arrow too. Returns degrees. */
  function faceStep(dt) {
    const u = walkUi || {}, h = nativeJson("heading") || {};
    if (typeof h.deg === "number") u.compass = true;
    walkFacing = C.walkHeading(walkFacing, { compass: typeof h.deg === "number" ? h.deg : NaN, course: typeof u.course === "number" ? u.course : NaN, dt });
    // Nothing known yet: look along the route.
    const deg = Number.isFinite(walkFacing.out) ? walkFacing.out : u.alongDeg || 0;
    const sign = $("#walk-sign");
    if (sign.dataset.to) sign.firstElementChild.style.transform = `rotate(${Math.round(Number(sign.dataset.to) - (walkView.running ? deg : 0))}deg)`;
    // A compass that says it's unreliable for a while, with no walking to correct it: say what helps, now and then.
    if (typeof h.deg === "number") compassLow = (h.acc === 0 || h.acc === 1) && !Number.isFinite(u.course) ? compassLow + dt : 0;
    const t = Date.now(), hint = $("#walk-compass-hint");
    if (compassLow > 6 && t - compassHintAt > 180000) { compassHintAt = t; hint.hidden = false; }
    if (!hint.hidden && (compassLow === 0 || t - compassHintAt > 12000)) hint.hidden = true;
    return deg;
  }

  /** The whole map's arrow turns a few times a second. */
  function walkFlatTick() {
    const t = Date.now(), deg = faceStep(Math.min(0.5, (t - flatLast) / 1000)), arrowEl = $("#walk-map .rt-arrow");
    flatLast = t;
    if (arrowEl) arrowEl.setAttribute("transform", `rotate(${Math.round(deg)})`);
  }

  function keepScreen(on) { if (on !== screenKept) { screenKept = on; callNative("keepScreenOn", on); } }

  function hideWalkView() {
    walkView.stop(); keepScreen(false);
    clearInterval(flatTimer); flatTimer = 0;
    $("#walk-view").hidden = true; $("#walk-map").hidden = false;
    $("#walk-sign").hidden = true; $("#walk-view-toggle").hidden = true; $("#walk-compass-hint").hidden = true;
    $("#walk-map-wrap").classList.remove("view3d");
  }

  /**
   * The picture of a running walk (route and analyzeWalk's a) or recording (clean: its good fixes): the walking view or the
   * whole map, whichever they chose, and the sign for what comes next. Before the first GPS fix: the plain map.
   */
  function showWalkView(u, route, a, clean) {
    const spot = route ? a && a.here : clean.length > 0;
    if (!spot) { hideWalkView(); $("#walk-map").innerHTML = route ? routeSvg(route, {}) : routeSvg(null, { raw: [] }); return; }
    if (route && u.lineOf !== route) { u.lineOf = route; u.line = C.routeLine(route); u.turns = C.routeTurns(u.line); }
    u.course = C.walkCourse(u.fixes, Date.now(), u.compass ? 16 : 8);
    const toggle = $("#walk-view-toggle"), three = wants3d();
    let scene;
    if (route) {
      const s = a.s === null ? 0 : a.s, rad = a.bearing * Math.PI / 180;
      u.alongDeg = C.lineBearing(u.line, Math.min(s, u.line.total - 6), Math.min(u.line.total, s + 12));
      // Not at the route yet: the way to its start. Off it later: the way to its nearest point.
      const first = a.offNow && a.s === null, start = u.line.xy[0];
      const target = first ? start : [a.here[0] + Math.sin(rad) * a.toRoute, a.here[1] + Math.cos(rad) * a.toRoute];
      const far = Math.hypot(target[0] - a.here[0], target[1] - a.here[1]);
      scene = { line: u.line, s, off: a.offNow, far, target, spot: C.viewSpot(u.line, a, route.corridor), start, track: a.track };
      const to = Math.round((Math.atan2(target[0] - a.here[0], target[1] - a.here[1]) * 180 / Math.PI + 360) % 360);
      if (a.offNow) setSign(first ? "start" : "back", `${first ? "Start" : "Route"} ${C.signDist(far, inFeet())}`, to);
      else if (a.finished) setSign("finish", "🏁 You made it!");
      else {
        const n = C.nextTurn(u.turns, s, u.line.total);
        if (n.finish) setSign("finish", n.dist < 15 ? "🏁 Finish right here" : `🏁 Finish in ${C.signDist(n.dist, inFeet())}`);
        else { const w = C.turnWords(n.deg), W = w[0].toUpperCase() + w.slice(1); setSign("turn", n.dist < 12 ? `${W} now` : `${W} in ${C.signDist(n.dist, inFeet())}`, null, n.deg); }
      }
    } else {
      if (!u.ref) u.ref = C.toE5(clean[0].lat, clean[0].lng);
      const proj = C.projector(u.ref), pts = clean.map((f) => proj(C.toE5(f.lat, f.lng)));
      scene = { line: null, s: 0, off: false, spot: pts[pts.length - 1], start: pts[0], track: pts.map((p) => ({ p, off: false })) };
      $("#walk-sign").hidden = true;
    }
    toggle.hidden = false;
    toggle.textContent = three ? "🗺️" : "🧭";
    toggle.setAttribute("aria-label", three ? "Show the whole map" : "Show the walking view");
    $("#walk-map-wrap").classList.toggle("view3d", three);
    $("#walk-map").hidden = three; $("#walk-view").hidden = !three;
    if (three) {
      clearInterval(flatTimer); flatTimer = 0;
      $("#walk-view").setAttribute("aria-label", route ? `Walking view: ${$("#walk-sign").textContent}` : "Walking view: your trail so far");
      walkView.set(scene); walkView.start(); keepScreen(true);
    } else {
      walkView.stop(); keepScreen(false);
      const facing = Number.isFinite(walkFacing.out) ? walkFacing.out : NaN;
      $("#walk-map").innerHTML = route ? routeSvg(route, { a, live: true, facing }) : routeSvg(null, { raw: clean, facing });
      if (!flatTimer) { flatLast = Date.now(); flatTimer = setInterval(walkFlatTick, 150); }
    }
  }

  /** The sign: words, with a bend (turn: degrees) or an arrow towards something (to: degrees from north). */
  function setSign(kind, words, to, turn) {
    const el = $("#walk-sign"), key = `${kind}|${words}|${turn === undefined ? "" : turn}`;
    el.hidden = false;
    el.dataset.to = typeof to === "number" ? String(to) : "";
    if (el.dataset.key === key) return;
    el.dataset.key = key;
    el.classList.toggle("off", typeof to === "number");
    el.innerHTML = (typeof to === "number" ? window.PupWalkView.arrowSvg(0, false) : kind === "turn" ? window.PupWalkView.arrowSvg(turn, true) : "") + `<span>${esc(words)}</span>`;
  }

  $("#walk-view-toggle").addEventListener("click", () => {
    localStorage.setItem("pup_walk_view", wants3d() ? "flat" : "3d");
    withRel(dialogRel("#walk-dialog"), renderWalk);
  });
  document.addEventListener("change", (e) => {
    if (!e.target.matches("[data-units]")) return;
    localStorage.setItem("pup_units", e.target.value);
    renderAll();
    if ($("#walk-dialog").open) withRel(dialogRel("#walk-dialog"), renderWalk);
  });

  function renderWalk() {
    const u = walkUi;
    if (!u) return;
    if (u.phase !== "live" && u.phase !== "record") hideWalkView();
    const t = u.taskId ? state.tasks.find((x) => x.id === u.taskId) : null;
    const route = u.routeOverride || (t && t.route) || null;
    const recording = u.mode === "record";
    $("#walk-eyebrow").textContent = recording ? "RECORDING A ROUTE" : u.phase === "result" ? "YOUR WALK" : u.phase === "view" ? "THE ROUTE" : u.phase === "saved" ? "A WALK" : "WALK";
    $("#walk-title").textContent = recording ? "New route" : t ? t.title : u.walk ? u.walk.title : "Walk";
    const body = $("#walk-body"), stats = $("#walk-stats"), status = $("#walk-status");
    let a = null;
    if (route && u.fixes.length) a = C.analyzeWalk(route, u.fixes);
    status.className = "walk-status";
    if (u.phase === "ready" || u.phase === "view") {
      $("#walk-map").innerHTML = routeSvg(route, {});
      stats.innerHTML = route ? `<div class="walk-facts"><span><b>${esc(km(route.len))}</b></span><span>about <b>${esc(minutes(route.len / 1.3 * 1000))}</b></span><span>within <b>${esc(km(route.corridor))}</b></span></div>` : "";
      const loop = route && C.geoDist(route.pts[0], route.pts[route.pts.length - 1]) < 15;
      status.textContent = !route ? "" : loop ? "A loop: start and finish at the green dot." : "Start at the green dot. The ringed dot is the finish.";
      if (u.phase === "view") {
        body.innerHTML = `<div class="dialog-actions"><button type="button" class="secondary" id="walk-maps">🗺️ Open in Google Maps</button><span class="spacer"></span><button type="button" class="primary" data-close>Done</button></div>`;
        return;
      }
      const sees = C.roles(state).mode === "solo" ? "" : memberName(C.proofReviewer(state, { by: state.deviceId }));
      body.innerHTML = `${sees ? `<label class="check walk-share"><input type="checkbox" id="walk-share"${u.share ? " checked" : ""}> Let ${esc(sees)} see the path I walk</label>
          <p class="muted tiny">Off: ${esc(sees)} only sees how far, how long, how much of the route and any detours. The exact path stays on your phone.</p>` : ""}
        <label class="check walk-share"><input type="checkbox" id="walk-voice"${localStorage.getItem("pup_walk_voice") === "1" ? " checked" : ""}> 🔊 Say directions out loud (when to turn, and the way back if you leave the route)</label>
        ${unitRow()}
        ${native && callNative("stepStatus") === "ask" ? `<p class="muted tiny">👣 Steps aren't counted yet. <button type="button" class="link-button" id="walk-steps-allow">Allow step counting</button>${t && t.route && t.route.auto ? " A walk only counts by itself with its steps counted." : ""}</p>` : ""}
        <p class="muted tiny">While you walk, Android shows a "using location" notice. Your phone buzzes if you leave the route, and again when you're back${localStorage.getItem("pup_walk_voice") === "1" ? ", and says it out loud" : ""}. Your steps are counted too, so a stretch covered without steps (in a car, on a bike) shows. You can stop any time, including "I'm not safe".</p>
        <div class="dialog-actions"><button type="button" class="secondary" id="walk-maps">🗺️ Google Maps</button><span class="spacer"></span><button type="button" class="primary" id="walk-start">🚶 Start walk</button></div>`;
      return;
    }
    if (u.phase === "live") {
      showWalkView(u, route, a, []);
      const last = u.fixes[u.fixes.length - 1];
      const elapsed = a && a.firstAt ? Date.now() - a.firstAt : 0;
      stats.innerHTML = `<div class="walk-facts"><span><b>${esc(km(a ? a.dist : 0))}</b> walked</span><span><b>${esc(minutes(elapsed))}</b></span><span><b>${a ? a.pct : 0}%</b> of the route</span>${a && a.steps >= 0 ? `<span><b>${esc(num(a.steps))}</b> steps</span>` : ""}</div>
        <div class="walk-progress" role="progressbar" aria-valuemin="0" aria-valuemax="100" aria-valuenow="${a ? a.pct : 0}"><span style="width:${a ? a.pct : 0}%"></span></div>`;
      if (!last) status.textContent = "Waiting for GPS… Stand outside for a moment.";
      else if (last.acc > 50) status.textContent = `GPS is vague right now (±${Math.round(last.acc)} m). Keep going.`;
      else if (a && a.offNow) {
        status.textContent = a.s === null ? "Not at the route yet. Follow the arrow to the start." : `Off the route: about ${C.signDist(a.toRoute, inFeet())}. ${wants3d() ? "The yellow line goes back to it." : `It's to the ${C.compass(a.bearing)} ${arrow(a.bearing)}`}`;
        status.classList.add("off");
      }
      else if (a && a.finished) { status.textContent = "🏁 You reached the finish! Tap Finish."; status.classList.add("on"); }
      else { status.textContent = "On the route ✓"; status.classList.add("on"); }
      if (!body.querySelector("#walk-finish")) {
        body.innerHTML = `<div class="dialog-actions walk-live-actions"><button type="button" class="secondary" id="walk-maps">🗺️ Maps</button><span class="spacer"></span><button type="button" class="primary" id="walk-finish">🏁 Finish</button></div>
          <div class="button-row walk-stop-row"><button type="button" class="link-button" id="walk-unsafe">🛑 Stop: I'm not safe</button><button type="button" class="link-button" id="walk-cancel">Cancel the walk</button></div>`;
      }
      return;
    }
    if (u.phase === "record") {
      const clean = C.cleanFixes(u.fixes);
      showWalkView(u, null, null, clean);
      const elapsed = clean.length ? Date.now() - clean[0].at : 0;
      stats.innerHTML = `<div class="walk-facts"><span><b>${esc(km(C.trackLength(clean)))}</b> so far</span><span><b>${esc(minutes(elapsed))}</b></span></div>`;
      status.textContent = u.fixes.length ? "Recording… walk the route, then tap Stop and use it." : "Waiting for GPS… Stand outside for a moment.";
      if (!body.querySelector("#walk-rec-stop")) {
        body.innerHTML = `<div class="dialog-actions"><button type="button" class="secondary" id="walk-rec-cancel">Cancel</button><span class="spacer"></span><button type="button" class="primary" id="walk-rec-stop">⏹ Stop and use it</button></div>`;
      }
      return;
    }
    if (u.phase === "ended" || u.phase === "record-ended") {
      if (u.ended !== "time") localStorage.removeItem("pup_walk_power"); // the phone stopped it: say it about the battery again next time
      const why = u.ended === "time" ? "It ran for 4 hours, so it stopped." : "It was stopped by the phone (or location was switched off).";
      $("#walk-map").innerHTML = u.phase === "ended" ? routeSvg(route, { a: a || undefined }) : routeSvg(null, { raw: C.cleanFixes(u.fixes) });
      stats.innerHTML = "";
      status.textContent = `${u.phase === "ended" ? "The walk" : "The recording"} stopped. ${why}`;
      body.innerHTML = u.phase === "ended"
        ? `<div class="dialog-actions"><button type="button" class="secondary" id="walk-discard">Throw it away</button><span class="spacer"></span><button type="button" class="primary" id="walk-keep">Save what was walked</button></div>`
        : `<div class="dialog-actions"><button type="button" class="secondary" id="walk-discard">Throw it away</button><span class="spacer"></span><button type="button" class="primary" id="walk-rec-use">Use what was recorded</button></div>`;
      return;
    }
    if (u.phase === "result" || u.phase === "saved") {
      const w = u.walk;
      const shown = u.phase === "result" && u.fixes.length ? routeSvg(route, { a: C.analyzeWalk(route, u.fixes) }) : routeSvg(route, { track: w.track });
      $("#walk-map").innerHTML = shown;
      stats.innerHTML = walkFacts(w, route);
      status.textContent = u.phase === "saved" ? `${memberName(w.by)} · ${fmtWhen(w.at)}` : w.stop === "unsafe" ? "Glad you stopped. Your safety comes first." : w.stop === "cancel" ? "Everything is paused, so the walk stopped. It's saved as it was." : walkCountsNow(t, w) ? "That counts 🎉" : "Walk saved.";
      if (u.phase === "saved") { body.innerHTML = `<div class="dialog-actions"><span class="spacer"></span><button type="button" class="primary" data-close>Done</button></div>`; return; }
      const sub = t && C.pendingSubmission(state, t.id);
      const canGive = t && !sub && C.canHandIn(state, t, state.deviceId) && !C.foldLedger(state.ledger).done.has(t.id);
      body.innerHTML = `${w.stop === "unsafe" ? `<p class="muted">You can hand the walk in anyway, or check in so ${esc(partnerNameOf(state) || "they")} know${partnerNameOf(state) ? "s" : ""} how you are.</p>` : ""}
        <div class="dialog-actions">${w.stop === "unsafe" ? `<button type="button" class="secondary" id="walk-checkin">💬 Check in</button>` : `<button type="button" class="secondary" data-close>Later</button>`}<span class="spacer"></span>${canGive ? `<button type="button" class="primary" id="walk-handin">Hand it in${walkCountsNow(t, w) ? ` (+${t.points} pts)` : ""}</button>` : `<button type="button" class="primary" data-close>Done</button>`}</div>`;
    }
  }

  function walkCountsNow(t, w) { return !!(t && (C.walkCounts(t, w) || C.roles(state).mode === "solo")); }

  async function finishWalk(stop) {
    const u = walkUi;
    if (!u || u.finishing) return; // a second tap while it's finishing does nothing
    u.finishing = true;
    stopWalkTimer();
    callNative("walkStop");
    await new Promise((r) => setTimeout(r, 400));
    state = dialogRel("#walk-dialog");
    u.fixes = nativeJson("walkFixes", 0) || u.fixes;
    const share = !!u.share;
    const r = C.saveWalk(state, u.taskId, u.fixes, { share, stop }, ctx());
    if (!r.ok) { toast(r.errors[0].message); return; }
    callNative("walkClear");
    save(); renderAll();
    u.walk = r.walk; u.phase = "result";
    renderWalk();
    if (stop === "done" && r.walk.finished) L.burst(window.innerWidth / 2, window.innerHeight / 3, false);
  }

  async function useRecording() {
    const u = walkUi;
    if (!u || u.finishing) return; // a second tap while it's finishing does nothing
    u.finishing = true;
    stopWalkTimer();
    callNative("walkStop");
    await new Promise((r) => setTimeout(r, 400));
    const fixes = C.cleanFixes(nativeJson("walkFixes", 0) || u.fixes);
    const r = C.makeRoute(fixes.map((f) => [f.lat, f.lng]), { src: "rec" });
    const mine = u.target === "mine";
    if (r.error) {
      await ask("Can't make a route from that", `${r.error} Walk a bit further next time (at least 50 m), outside where the GPS works.`, "OK", { alertOnly: true });
      callNative("walkClear");
      $("#walk-dialog").close(); walkUi = null;
      if (!mine) reopenTaskForm(null);
      return;
    }
    callNative("walkClear");
    walkUi = null;
    $("#walk-dialog").close();
    if (mine) { keepNewRoute(r.route, ""); return; }
    reopenTaskForm(r.route);
    toast(`Route recorded: ${km(r.route.len)} 🗺️`);
  }

  $("#walk-dialog").addEventListener("change", (e) => {
    if (e.target.id === "walk-share" && walkUi) walkUi.share = e.target.checked;
    if (e.target.id === "walk-voice") localStorage.setItem("pup_walk_voice", e.target.checked ? "1" : "0");
  });
  $("#walk-dialog").addEventListener("click", async (e) => {
    const b = e.target.closest("button");
    if (!b || !walkUi) return;
    state = dialogRel("#walk-dialog");
    const t = walkUi.taskId ? state.tasks.find((x) => x.id === walkUi.taskId) : null;
    switch (b.id) {
      case "walk-maps": if (t && t.route) openInMaps(t.route); break;
      case "walk-steps-allow":
        stepsAfterAllow = null;
        callNative("requestStepPermission");
        break;
      case "walk-start":
        if (!t || !t.route) return;
        if (state.settings.paused) { toast("Everything is paused right now."); return; }
        // Steps (2.20.0): asked once, before the first walk; the walk goes on either way.
        if (native && callNative("stepStatus") === "ask" && !localStorage.getItem("pup_steps_asked")) {
          localStorage.setItem("pup_steps_asked", "1");
          if (await ask("Count your steps too?", "The phone's step counter counts steps during walks, so a walk done on foot can be told from one in a car. Android asks next (\"Physical activity\"). Nothing leaves your phone but the number.", "Continue", { cancelLabel: "Not now" })) {
            stepsAfterAllow = () => { if ($("#walk-dialog").open && walkUi && walkUi.phase === "ready") $("#walk-start").click(); };
            callNative("requestStepPermission");
            return;
          }
        }
        startWalkNative({ mode: "walk", taskId: t.id, title: t.title, route: t.route.pts, corridor: t.route.corridor, share: !!walkUi.share, voice: localStorage.getItem("pup_walk_voice") === "1",
          turns: C.routeTurns(C.routeLine(t.route)).map((x) => [x.s, x.deg]), feet: inFeet() }, () => {
          walkUi.phase = "live"; walkUi.fixes = []; walkUi.finishing = false;
          walkUi.timer = setInterval(pollWalk, 2000);
          renderWalk();
        });
        break;
      case "walk-finish": {
        const a = t && t.route && walkUi.fixes.length ? C.analyzeWalk(t.route, walkUi.fixes) : null;
        if (!(a && a.finished) && !await ask("Finish now?", `${a ? `${a.pct}% of the route so far, and the finish isn't reached yet.` : "No GPS yet."} The walk is saved as it is.`, "Finish")) return;
        finishWalk("done");
        break;
      }
      case "walk-unsafe":
        if (!await ask("Stop the walk?", "Stopping because you don't feel safe is always okay. The walk is saved as it is, marked that way, and you can check in.", "Stop now", { danger: true })) return;
        finishWalk("unsafe");
        break;
      case "walk-cancel":
        if (!await ask("Cancel the walk?", "It's thrown away: nothing is saved or sent.", "Cancel walk", { danger: true })) return;
        walkUi.finishing = true; stopWalkTimer(); callNative("walkStop"); setTimeout(() => callNative("walkClear"), 400);
        walkUi = null; $("#walk-dialog").close();
        break;
      case "walk-keep": finishWalk("done"); break;
      case "walk-discard":
        callNative("walkClear"); walkUi = null; $("#walk-dialog").close();
        break;
      case "walk-rec-stop": case "walk-rec-use": useRecording(); break;
      case "walk-rec-cancel":
        if (!await ask("Cancel the recording?", "What was recorded is thrown away.", "Cancel it", { danger: true })) return;
        walkUi.finishing = true; stopWalkTimer(); callNative("walkStop"); setTimeout(() => callNative("walkClear"), 400);
        { const mine = walkUi.target === "mine"; walkUi = null; $("#walk-dialog").close(); if (!mine) reopenTaskForm(null); }
        break;
      case "walk-handin": {
        const w = walkUi.walk;
        $("#walk-dialog").close();
        walkUi = null;
        openHandIn(t.id, w.id);
        break;
      }
      case "walk-checkin":
        $("#walk-dialog").close(); walkUi = null;
        selectTab("checkin", true, true);
        break;
    }
  });

  /** On start and when the app comes back: a walk or a recording that's running, or one that stopped unsaved. */
  function checkWalkRunning(show) {
    if (!native || headless) return;
    const st = nativeJson("walkState") || {};
    if (!st.mode) return;
    if ($("#walk-dialog").open && walkUi) return;
    if (st.mode === "record") {
      if (st.running) { if (show) openWalkDialog({ phase: "record", mode: "record", target: st.target || "" }); }
      else if (st.count > 0) openWalkDialog({ phase: "record-ended", mode: "record", ended: st.stop, target: st.target || "" });
      else callNative("walkClear");
      return;
    }
    const home = st.taskId && relOfTask(st.taskId);
    if (!home) { if (!st.running) callNative("walkClear"); return; }
    state = home;
    if (st.running) { if (show) openWalkDialog({ phase: "live", mode: "walk", taskId: st.taskId, share: !!st.share }); }
    else if (st.count > 0) openWalkDialog({ phase: "ended", mode: "walk", taskId: st.taskId, share: !!st.share, ended: st.stop, fixes: nativeJson("walkFixes", 0) || [] });
    else callNative("walkClear");
  }

  function openSavedWalk(walkId) {
    const home = relWhere((st) => (st.walks || []).some((w) => w.id === walkId && !w.deleted));
    if (!home) return;
    state = home;
    const w = C.walkById(state, walkId);
    if (w.kind === "steps") { openStepsSaved(w); return; }
    openWalkDialog({ phase: "saved", mode: "walk", taskId: w.taskId, walk: w });
  }

  // --- pausing a task or routine step directly (2.20.2): whoever sets the tasks

  /** "Until a day" or "some hours and minutes" (2.21.0), in the pause dialog (p = "pause") and the request one ("request"). */
  function pauseMinutes(p) {
    const n = (id) => { const v = $(id).value.trim(); return v === "" ? 0 : Number(v); };
    const h = n(`#${p}-hours`), m = n(`#${p}-minutes`);
    return Number.isInteger(h) && Number.isInteger(m) && h >= 0 && m >= 0 ? h * 60 + m : NaN;
  }
  /** Set the fields up; `t` (may be missing): the task, or a step of the routine, to show the new deadline of. */
  function resetPauseLength(p, t) {
    const day = (n) => C.dateKey(new Date(Date.now() + n * 86400000));
    $(`#${p}-until`).min = day(1); $(`#${p}-until`).max = day(C.TASK_PAUSE_MAX_DAYS); $(`#${p}-until`).value = day(3);
    $(`#${p}-hours`).value = "1"; $(`#${p}-minutes`).value = "0";
    $(`#${p}-how`).value = t && C.toMillis(t.due) - Date.now() < 86400000 ? "time" : "day";
    showPauseLength(p, t);
  }
  function showPauseLength(p, t) {
    const time = $(`#${p}-how`).value === "time", min = pauseMinutes(p);
    $(`#${p}-time-row`).hidden = !time; $(`#${p}-day-row`).hidden = time;
    const due = time && t && min >= 5 && min < 1440 ? C.delayedDue(t, min, Date.now()) : "";
    $(`#${p}-preview`).textContent = !due ? "" : t.routineId && due.slice(0, 10) !== t.due.slice(0, 10) ? "That goes past midnight. Choose less time, or a day it should come back."
      : `Due ${fmtDue(due)} instead of ${fmtDue(t.due)}. It can still be done sooner.`;
  }

  let pausing = null; // { taskId } or { routineId }
  function pausingTask() {
    if (!pausing) return null;
    const st = dialogRel("#pause-dialog");
    return pausing.taskId ? C.openCopyOf(st, pausing.taskId) : routineStepLeft(st, pausing.routineId);
  }
  /** A step of a routine still to do today, or null. */
  function routineStepLeft(st, routineId) {
    const b = C.routineBoard(st, Date.now()).find((x) => x.routine.id === routineId);
    return (b && b.steps.find((t) => !b.folded.done.has(t.id) && !b.folded.failed.has(t.id))) || null;
  }
  function openPause(taskId, routineId) {
    const home = relWhere((st) => (taskId ? st.tasks.some((x) => x.id === taskId && !x.deleted) : (st.routines || []).some((x) => x.id === routineId && !x.deleted)));
    if (!home) return;
    state = home;
    const t = taskId ? C.openCopyOf(state, taskId) : null, r = taskId ? null : state.routines.find((x) => x.id === routineId);
    if (taskId && !t) { toast("That task is already done or gone."); return; }
    pausing = t ? { taskId: t.id } : { routineId };
    $("#pause-title").textContent = t ? `Pause “${t.title}”` : `Pause all of “${r.title}”`;
    $("#pause-hint").textContent = r ? "The whole routine. For some hours: today's steps are due that much later. Until a day: no steps are set out before then. The streak waits."
      : t.routineId ? "For some hours: this step is due that much later today. Until a day: it isn't set out before then; the rest of the routine and its streak go on without it."
      : "For some hours: it's due that much later. Until a day: it moves there and can't be ticked off before then. Nothing is missed or costs anything meanwhile.";
    $("#err-pause").textContent = "";
    const d = $("#pause-dialog");
    d.dataset.rel = relOf(state);
    resetPauseLength("pause", t || routineStepLeft(state, routineId));
    openDialog(d);
  }
  for (const id of ["#pause-how", "#pause-hours", "#pause-minutes"]) $(id).addEventListener("input", () => showPauseLength("pause", pausingTask()));
  $("#pause-form").addEventListener("submit", (e) => {
    e.preventDefault();
    state = dialogRel("#pause-dialog");
    const until = $("#pause-until").value, min = pauseMinutes("pause"), time = $("#pause-how").value === "time";
    const res = pausing.routineId
      ? (time ? C.delayRoutine(state, pausing.routineId, min, ctx()) : until ? C.pauseRoutine(state, pausing.routineId, until, ctx()) : { ok: false, errors: [{ message: "Choose the day it should come back." }] })
      : time ? C.delayTask(state, pausing.taskId, min, ctx()) : C.pauseTask(state, pausing.taskId, until, ctx());
    if (!res.ok) { $("#err-pause").textContent = res.errors[0].message; return; }
    $("#pause-dialog").close();
    const peer = state.partner && state.partner.deviceId; save(); renderAll(); if (peer) syncSoon([peer]);
    toast(time ? `Paused: due ${fmtDue(res.due || res.task.due)} ⏸️` : `Paused until ${fmtUseBy(C.toMillis(until + "T12:00"))} ⏸️`);
  });
  document.addEventListener("click", async (e) => {
    const pb = e.target.closest("[data-task-pause]");
    if (pb) { openPause(pb.dataset.taskPause); return; }
    const pr = e.target.closest("[data-routine-pause]");
    if (pr) { openPause("", pr.dataset.routinePause); return; }
    const back = e.target.closest("[data-routine-resume]");
    if (back) {
      const st = relWhere((x) => (x.routines || []).some((y) => y.id === back.dataset.routineResume && !y.deleted));
      if (!st) return;
      state = st;
      const done = C.pauseRoutine(state, back.dataset.routineResume, "", ctx());
      if (!done.ok) { toast(done.errors[0].message); return; }
      const p = state.partner && state.partner.deviceId; save(); renderAll(); if (p) syncSoon([p]);
      toast("The routine is back ▶️");
      return;
    }
    const rb = e.target.closest("[data-step-resume]");
    if (!rb) return;
    const [rid, sid] = rb.dataset.stepResume.split(":");
    const home = relWhere((st) => (st.routines || []).some((x) => x.id === rid && !x.deleted));
    if (!home) return;
    state = home;
    const res = C.pauseRoutineStep(state, rid, sid, "", ctx());
    if (!res.ok) { toast(res.errors[0].message); return; }
    const peer = state.partner && state.partner.deviceId; save(); renderAll(); if (peer) syncSoon([peer]);
    toast("It's back ▶️");
  });

  // --- step goals (2.20.0): counted by the phone's own step counter

  let stepsCache = { at: 0, v: {} };
  /** The counting session on this phone ({ taskId, steps, startedAt, waiting, status }), read at most once a second. */
  function stepSession(fresh) {
    if (!native || headless) return {};
    if (fresh || Date.now() - stepsCache.at > 1000) stepsCache = { at: Date.now(), v: nativeJson("stepsState") || {} };
    return stepsCache.v;
  }
  let stepsUi = null, stepsAfterAllow = null;

  function openSteps(taskId) {
    const home = relOfTask(taskId);
    if (!home) return;
    state = home;
    stepsUi = { taskId, timer: setInterval(pollSteps, 2000) };
    $("#steps-body").dataset.mode = "";
    const d = $("#steps-dialog");
    d.dataset.rel = relOf(state);
    stepSession(true);
    renderSteps();
    if (!d.open) openDialog(d);
  }

  function openStepsSaved(w) {
    stepsUi = { taskId: w.taskId, saved: w };
    const d = $("#steps-dialog");
    d.dataset.rel = relOf(state);
    renderSteps();
    if (!d.open) openDialog(d);
  }

  function pollSteps() {
    if (!stepsUi || !$("#steps-dialog").open) { if (stepsUi && stepsUi.timer) clearInterval(stepsUi.timer); return; }
    stepSession(true);
    withRel(dialogRel("#steps-dialog"), renderSteps);
  }
  $("#steps-dialog").addEventListener("close", () => { if (stepsUi && stepsUi.timer) clearInterval(stepsUi.timer); stepsUi = null; renderTasks(); });

  function renderSteps() {
    const u = stepsUi;
    if (!u) return;
    const t = state.tasks.find((x) => x.id === u.taskId && !x.deleted);
    const count = $("#steps-count"), bar = $("#steps-bar"), status = $("#steps-status"), body = $("#steps-body");
    const setBar = (pct) => { bar.setAttribute("aria-valuenow", String(pct)); bar.firstElementChild.style.width = pct + "%"; };
    $("#steps-title").textContent = t ? t.title : u.saved ? u.saved.title : "Steps";
    if (u.saved || !t || !t.steps) body.dataset.mode = "";
    if (u.saved) {
      const w = u.saved;
      count.innerHTML = `${esc(num(w.steps))}<small>of ${esc(num(w.goal))} steps</small>`;
      setBar(w.pct);
      status.textContent = `${memberName(w.by)} · ${fmtWhen(w.at)}`;
      body.innerHTML = `${stepFacts(w)}<div class="dialog-actions"><span class="spacer"></span><button type="button" class="primary" data-close>Done</button></div>`;
      return;
    }
    if (!t || !t.steps) { status.textContent = "This step task is gone."; body.innerHTML = ""; return; }
    const goal = t.steps.goal, ss = stepSession(), mine = ss.taskId === t.id;
    status.classList.remove("on");
    if (mine) {
      const n = ss.steps || 0, pct = Math.min(100, Math.floor(n / goal * 100));
      count.innerHTML = `${esc(num(n))}<small>of ${esc(num(goal))} steps</small>`;
      setBar(pct);
      if (ss.paused) {
        // Paused (2.24.1): the task or the person was paused. The steps so far stay; new ones don't count until going on.
        const why = C.stepsGoOnError(state, t, Date.now());
        status.textContent = `⏸️ Counting is paused, and your ${num(n)} steps so far are kept. Steps you take meanwhile don't count. ${why ? why + " You can go on counting after that." : "Tap Go on counting when you're ready."}`;
        if (body.dataset.mode !== "paused") {
          body.dataset.mode = "paused";
          body.innerHTML = `<div class="dialog-actions"><button type="button" class="secondary" id="steps-cancel">Stop counting</button><span class="spacer"></span><button type="button" class="secondary" id="steps-save">✓ Save the count</button></div>
            <div class="dialog-actions"><span class="spacer"></span><button type="button" class="primary" id="steps-resume">▶️ Go on counting</button></div>`;
        }
        $("#steps-resume").disabled = !!why;
        $("#steps-save").textContent = n >= goal ? "🏁 Save and hand in" : "✓ Save the count";
        return;
      }
      if (n >= goal) {
        status.textContent = "🏁 Goal reached! Save it to hand it in.";
        status.classList.add("on");
        if (!u.cheered) { u.cheered = true; L.burstFrom(count, true); }
      } else status.textContent = ss.waiting ? "Waiting for the step counter… take a few steps." : "Counting. It goes on with the screen off or the app closed, so you can put the phone away.";
      if (body.dataset.mode !== "counting") {
        body.dataset.mode = "counting";
        body.innerHTML = `<div class="dialog-actions"><button type="button" class="secondary" id="steps-cancel">Stop counting</button><span class="spacer"></span><button type="button" class="primary" id="steps-save">✓ Save the count</button></div>
        <div class="button-row walk-stop-row"><button type="button" class="link-button" id="steps-read">🔊 Say the count</button></div>`;
      }
      $("#steps-save").textContent = n >= goal ? "🏁 Save and hand in" : "✓ Save the count";
      return;
    }
    body.dataset.mode = "";
    count.innerHTML = `${esc(num(goal))}<small>steps to go</small>`;
    setBar(0);
    const st = native ? ss.status || callNative("stepStatus") : "";
    if (!native) { status.textContent = "Counting steps needs the Pup Tracker app on Android."; body.innerHTML = ""; return; }
    if (st === "none") { status.textContent = "This phone has no step counter, so it can't count steps."; body.innerHTML = `<div class="dialog-actions"><span class="spacer"></span><button type="button" class="primary" data-close>OK</button></div>`; return; }
    const other = ss.taskId ? relWhere((x) => x.tasks.some((k) => k.id === ss.taskId && !k.deleted)) : null;
    const otherTitle = other ? (other.tasks.find((k) => k.id === ss.taskId) || {}).title : "";
    status.textContent = otherTitle ? `You're counting steps for “${otherTitle}” now. Starting here stops that count.` : "Tap Start, then go about your day. The phone counts your steps from now until you save the count.";
    body.innerHTML = `<p class="muted tiny">The phone's own step counter does the counting, with the screen off too, using almost no battery. ${C.walkCounts(t, { kind: "steps", steps: goal, goal, finished: true }) ? "Once you reach the goal, it counts by itself." : `${esc(memberName(C.proofReviewer(state, { by: state.deviceId })))} sees the count before it counts.`}</p>
      <div class="dialog-actions"><button type="button" class="secondary" data-close>Not now</button><span class="spacer"></span><button type="button" class="primary" id="steps-start">👣 Start counting</button></div>`;
  }

  async function saveStepsNow(t) {
    const ss = stepSession(true);
    if (ss.taskId !== t.id) return;
    const res = C.saveStepCount(state, t.id, { steps: ss.steps || 0, at: ss.startedAt || Date.now(), end: Date.now() }, {}, ctx());
    if (!res.ok) { toast(res.errors[0].message); return; }
    callNative("stepsClear");
    stepSession(true);
    save();
    $("#steps-dialog").close();
    openHandIn(t.id, res.walk.id);
  }

  $("#steps-dialog").addEventListener("click", async (e) => {
    const b = e.target.closest("button");
    if (!b || !stepsUi) return;
    state = dialogRel("#steps-dialog");
    const t = state.tasks.find((x) => x.id === stepsUi.taskId && !x.deleted);
    if (!t) return;
    switch (b.id) {
      case "steps-start": {
        if (state.settings.paused) { toast("Everything is paused right now."); return; }
        const r = callNative("stepsStart", t.id);
        if (r === "ask") {
          if (!await ask("Allow step counting?", "Android asks next (\"Physical activity\"). The app only reads the phone's step count; nothing leaves your phone but the number you hand in.", "Continue")) return;
          stepsAfterAllow = () => { if (stepsUi && $("#steps-dialog").open) $("#steps-start").click(); };
          callNative("requestStepPermission");
          return;
        }
        if (r !== "ok") { toast("This phone can't count steps."); return; }
        stepSession(true);
        toast("Counting your steps 👣");
        renderSteps(); renderTasks();
        break;
      }
      case "steps-save": {
        const ss = stepSession(true);
        if ((ss.steps || 0) < t.steps.goal && !await ask("Save the count now?", `${num(ss.steps || 0)} of ${num(t.steps.goal)} steps so far. Saving stops counting.`, "Save")) return;
        saveStepsNow(t);
        break;
      }
      case "steps-resume": {
        const why = C.stepsGoOnError(state, t, Date.now());
        if (why) { toast(why); return; }
        callNative("stepsResume");
        stepSession(true);
        toast("Counting again 👣");
        renderSteps(); renderTasks();
        break;
      }
      case "steps-cancel":
        if (!await ask("Stop counting?", "The steps counted so far are thrown away.", "Stop", { danger: true })) return;
        callNative("stepsClear");
        stepSession(true);
        renderSteps(); renderTasks();
        break;
      case "steps-read": {
        const ss = stepSession(true);
        speakText(`${num(ss.steps || 0)} steps of ${num(t.steps.goal)}.`, "steps");
        break;
      }
    }
  });

  // A pause pauses counting (2.24.1, the steps so far are kept): the person's (red check-in, pausing in Settings), or
  // the task's (paused for some hours or until a day, also by approving a request). A task that's gone ends it.
  function stopStepsIfPaused() {
    const ss = stepSession();
    if (!ss.taskId) return;
    const home = relWhere((x) => x.tasks.some((k) => k.id === ss.taskId && !k.deleted));
    if (!home) { callNative("stepsClear"); stepSession(true); return; }
    if (ss.paused) return;
    const t = home.tasks.find((k) => k.id === ss.taskId && !k.deleted);
    if (!home.settings.paused && !C.stepsShouldPause(home, t, ss, Date.now())) return;
    callNative("stepsPause", String(C.stepsPausedSince(home, t, ss, Date.now())));
    const now = stepSession(true);
    if (!now.paused) return;
    toast(`⏸️ Step counting paused at ${num(now.steps || 0)}. The steps so far are kept.`);
    renderTasks();
    if (stepsUi && $("#steps-dialog").open) withRel(dialogRel("#steps-dialog"), renderSteps);
  }

  // --- reading aloud (2.20.0), with the phone's own voice

  let speakingKey = null;
  function speakText(text, key) {
    if (!native) return;
    if (speakingKey === key) { callNative("stopSpeaking"); speakingKey = null; markSpeaking(); return; }
    speakingKey = key;
    callNative("speak", String(text || ""));
    markSpeaking();
  }
  function markSpeaking() { $$("[data-speak-key]").forEach((b) => b.classList.toggle("speaking", b.dataset.speakKey === speakingKey)); }

  /**
   * Today's open tasks as words, like the list shows them: yours (and shared ones) first, then each person you
   * oversee by name. Routine steps are read from their routine's 🔊.
   */
  function tasksToSay() {
    const end = new Date(); end.setHours(23, 59, 59, 999);
    const mine = [], theirs = [];
    let pupOnly = true;
    eachShown(() => {
      if (!iAmPup()) pupOnly = false;
      const lines = [], over = [];
      for (const t of C.visibleTasks(state, Date.now()).open) {
        if (t.routineId) continue;
        const due = C.toMillis(t.due);
        if (Number.isFinite(due) && due > end.getTime()) continue;
        const when = Number.isFinite(due) ? (due < Date.now() ? "earlier" : `by ${fmtTime(t.due.slice(11, 16))}`) : "";
        const line = `${t.title}${when ? `, ${when}` : ""}.${t.steps ? ` ${num(t.steps.goal)} steps.` : ""}${t.note ? ` ${t.note}` : ""}`;
        (C.taskSide(state, t, state.deviceId) === "theirs" ? over : lines).push(line);
      }
      mine.push(...lines);
      if (over.length) theirs.push({ name: partnerNameOf(state) || "They", lines: over });
    });
    const count = (n) => (n === 1 ? "one task" : `${n} tasks`);
    const out = [];
    if (mine.length) out.push(`You have ${count(mine.length)} today.`, ...mine);
    for (const p of theirs) out.push(`${p.name} has ${count(p.lines.length)} left today.`, ...p.lines);
    if (!out.length) return pupOnly ? "Nothing left to do today. Good pup!" : "Nothing left to do today.";
    return out.join("\n");
  }

  function routineToSay(st, routineId) {
    const b = C.routineBoard(st, Date.now()).find((x) => x.routine.id === routineId);
    if (!b) return "";
    const r = b.routine, lines = [`${r.title}. By ${fmtTime(r.by)}.`];
    if (!b.today || !b.steps.length) lines.push("Nothing today.");
    else {
      b.steps.forEach((t, i) => lines.push(`Step ${i + 1}: ${t.title}${b.folded.done.has(t.id) ? ", done" : ""}.`));
      if (b.done === b.steps.length) lines.push("All done today!");
    }
    return lines.join("\n");
  }

  document.addEventListener("click", (e) => {
    const sp = e.target.closest("[data-speak-routine],[data-speak-letter],#read-tasks");
    if (!sp) return;
    e.stopPropagation();
    if (sp.id === "read-tasks") { speakText(tasksToSay(), "tasks"); return; }
    if (sp.dataset.speakRoutine) {
      const [rel, id] = [sp.dataset.rel || "", sp.dataset.speakRoutine];
      const st = allRels().find((x) => relOf(x) === rel) || state;
      speakText(routineToSay(st, id), "r:" + id);
      return;
    }
    const lid = sp.dataset.speakLetter;
    const st = relWhere((x) => (x.letters || []).some((l) => l.id === lid));
    const l = st && st.letters.find((k) => k.id === lid);
    if (l) speakText(`${l.title ? l.title + ".\n" : ""}${l.body}`, "l:" + lid);
  }, true);

  // --- My routes (2.19.1): routes kept on this phone, to send to whoever sets tasks, or to make a task with

  const ROUTES_KEY = "pup_routes";
  function myRoutes() { try { return C.cleanSavedRoutes(JSON.parse(localStorage.getItem(ROUTES_KEY) || "[]")); } catch (e) { return []; } }
  function storeRoutes(list) {
    try { localStorage.setItem(ROUTES_KEY, JSON.stringify(list)); return true; } catch (e) { toast("Couldn't keep the route: the phone's storage is full."); return false; }
  }
  function myRoute(id) { return myRoutes().find((x) => x.id === id) || null; }
  /** The name in a GPX file, if it has one. */
  function gpxName(text) { const m = /<name>\s*(?:<!\[CDATA\[)?([^<\]]{1,60})/i.exec(String(text || "").slice(0, 65536).replace(/<author\b[\s\S]*?<\/author>/gi, "")); return m ? m[1].trim() : ""; }

  /** Asks for a route's name, showing the route: the name, or null when cancelled. */
  function askRouteName(route, name, title) {
    const d = $("#route-name-dialog");
    if (d.open) return Promise.resolve(null);
    $("#route-name-title").textContent = title || "Name the route";
    $("#route-name-map").innerHTML = routeSvg(route, {});
    $("#route-name-info").textContent = `${km(route.len)} · about ${minutes(route.len / 1.3 * 1000)} at a walk${route.src === "gpx" ? " · from a GPX file" : ""}`;
    $("#route-name").value = name || ""; $("#err-route-name").textContent = "";
    return new Promise((resolve) => {
      const form = $("#route-name-form");
      const finish = (v) => { form.onsubmit = null; d.removeEventListener("close", onClose); if (d.open) d.close(); resolve(v); };
      const onClose = () => finish(null);
      form.onsubmit = (e) => {
        e.preventDefault();
        const v = $("#route-name").value.trim();
        if (!v) { $("#err-route-name").textContent = "Give it a name."; $("#route-name").focus(); return; }
        finish(v.slice(0, 60));
      };
      d.addEventListener("close", onClose);
      openDialog(d);
      $("#route-name").focus();
    });
  }

  /** A new route (recorded or imported) into My routes, once it has a name. */
  async function keepNewRoute(route, guess) {
    const list = myRoutes();
    if (list.length >= C.LIMITS.savedRoutes) { await ask("My routes is full", `It keeps up to ${C.LIMITS.savedRoutes} routes. Delete one you don't need, then try again.`, "OK", { alertOnly: true }); return; }
    const name = await askRouteName(route, guess, "Keep this route");
    if (!name) { toast("Route not kept"); return; }
    list.unshift({ id: C.newId("mr"), name, route, at: Date.now() });
    if (!storeRoutes(list)) return;
    renderMyRoutes();
    const who = allRels().find((st) => withRel(st, canSendRequest));
    toast(who ? `Kept in My routes 🗺️ Tap 📤 Send to send it to ${withRel(who, () => personName(R().owner || state.partner.deviceId))}.` : "Kept in Tracker → My routes 🗺️");
  }

  function renderMyRoutes() {
    const box = $("#my-routes");
    if (!box) return;
    const list = myRoutes();
    if (!list.length && !(native && !headless)) { box.innerHTML = ""; return; }
    const canSend = allRels().some((st) => withRel(st, canSendRequest)), canTask = allRels().some((st) => withRel(st, canManage));
    const tools = native && !headless ? `<div class="row-actions"><button type="button" class="secondary small" data-my-route-record>🔴 Record</button><button type="button" class="secondary small" data-my-route-gpx>📂 GPX</button></div>` : "";
    box.innerHTML = `<div class="panel card walk-history my-routes"><div class="card-head"><h3>🗺️ My routes</h3>${tools}</div>
      ${list.length ? list.map((x) => `<div class="walk-row">
        <button type="button" class="walk-mini" data-my-route-edit="${esc(x.id)}" aria-label="See or rename ${esc(x.name)}">${routeSvg(x.route, { small: true })}</button>
        <span class="walk-row-text"><b>${esc(x.name)}</b><span class="muted tiny">${esc(km(x.route.len))} · about ${esc(minutes(x.route.len / 1.3 * 1000))} · ${esc(fmtWhen(x.at))}</span>
          <span class="task-actions">${canSend ? `<button type="button" class="task-action accent" data-my-route-send="${esc(x.id)}">📤 Send</button>` : ""}${canTask ? `<button type="button" class="task-action accent" data-my-route-task="${esc(x.id)}">🐾 Make a task</button>` : ""}<button type="button" class="task-action" data-my-route-edit="${esc(x.id)}">✏️ Rename</button><button type="button" class="task-action" data-my-route-delete="${esc(x.id)}" aria-label="Delete ${esc(x.name)}">🗑️</button></span></span>
      </div>`).join("") : `<p class="muted tiny">Record a route by walking it, or import a GPX file from a walking app. It's kept here on this phone${canSend ? ", and 📤 Send gives it to whoever sets your tasks, so they can make a walk task with it" : ""}.</p>`}${unitRow()}</div>`;
  }

  document.addEventListener("click", async (e) => {
    if (e.target.closest("[data-my-route-record]")) {
      if (!await ask("Record a route?", "Walk the route once with the phone. Pup Tracker follows the GPS (also with the screen off). When you're back, tap Stop and use it, and give the route a name.", "Start recording")) return;
      startWalkNative({ mode: "record", target: "mine", title: "New route" }, () => openWalkDialog({ phase: "record", mode: "record", target: "mine" }));
      return;
    }
    if (e.target.closest("[data-my-route-gpx]")) { openGpxList("mine"); return; }
    const ed = e.target.closest("[data-my-route-edit]");
    if (ed) {
      const x = myRoute(ed.dataset.myRouteEdit);
      if (!x) return;
      const name = await askRouteName(x.route, x.name, x.name);
      if (!name || name === x.name) return;
      const list = myRoutes(), y = list.find((r) => r.id === x.id);
      if (y) { y.name = name; storeRoutes(list); renderMyRoutes(); toast("Renamed ✏️"); }
      return;
    }
    const del = e.target.closest("[data-my-route-delete]");
    if (del) {
      const x = myRoute(del.dataset.myRouteDelete);
      if (!x || !await ask(`Delete “${x.name}”?`, "It's removed from this phone. Tasks and requests already made with it keep their route.", "Delete", { danger: true })) return;
      storeRoutes(myRoutes().filter((r) => r.id !== x.id)); renderMyRoutes(); toast("Deleted");
      return;
    }
    const sd = e.target.closest("[data-my-route-send]");
    if (sd) {
      const st = canSendRequest() ? state : allRels().find((r) => withRel(r, canSendRequest));
      if (!st) return;
      state = st;
      openRequestDialog("route", "", "", sd.dataset.myRouteSend);
      return;
    }
    const mk = e.target.closest("[data-my-route-task]");
    if (mk) {
      const x = myRoute(mk.dataset.myRouteTask);
      const st = canManage() ? state : allRels().find((r) => withRel(r, canManage));
      if (!x || !st) return;
      state = st;
      openTaskDialog(null, { route: JSON.parse(JSON.stringify(x.route)) });
      $("#task-title").value = x.name;
    }
  });

  /** The Tracker page's walks: the latest few in every relationship, with their maps. */
  function renderWalkHistory() {
    const box = $("#walk-history");
    if (!box) return;
    const list = [];
    for (const st of allRels()) for (const w of st.walks || []) if (!w.deleted) list.push({ w, st });
    list.sort((a, b) => b.w.at - a.w.at);
    const live = native && !headless ? nativeJson("walkState") || {} : {};
    const running = live.running ? `<div class="walk-running"><span class="rec-dot" aria-hidden="true"></span> ${live.mode === "record" ? "Recording a route" : `Walking: ${esc(live.title || "")}`} <button type="button" class="task-action accent" data-walk-back>Open</button></div>` : "";
    if (!list.length && !running) { box.innerHTML = ""; return; }
    box.innerHTML = `<div class="panel card walk-history"><div class="card-head"><h3>🚶 Walks</h3></div>${running}
      ${list.slice(0, 12).map(({ w, st }) => withRel(st, () => w.kind === "steps" ? `<button type="button" class="walk-row" data-walk-saved="${esc(w.id)}">
        <span class="walk-mini steps-mini" aria-hidden="true">👣</span>
        <span class="walk-row-text"><b>${esc(w.title)}</b><span class="muted tiny">${esc(memberName(w.by))} · ${esc(fmtWhen(w.at))}</span>
          <span class="tiny">${esc(num(w.steps))} of ${esc(num(w.goal))} steps${w.finished ? " · 🏁" : ""}</span></span>
      </button>` : `<button type="button" class="walk-row" data-walk-saved="${esc(w.id)}">
        <span class="walk-mini">${routeSvg((st.tasks.find((x) => x.id === w.taskId) || {}).route || null, { track: w.track, small: true })}</span>
        <span class="walk-row-text"><b>${esc(w.title)}</b><span class="muted tiny">${esc(memberName(w.by))} · ${esc(fmtWhen(w.at))}</span>
          <span class="tiny">${esc(km(w.dist))} · ${esc(minutes(w.ms))} · ${w.pct}%${w.finished ? " · 🏁" : ""}${w.off ? ` · ↪️ ${w.off}×` : ""}${w.fast || w.mock || w.nostep ? " · ⚠️" : ""}${w.stop === "unsafe" ? " · 🛑" : ""}</span></span>
      </button>`)).join("")}
      <p class="muted tiny">A walk's exact path is only here if the walker chose to share it.</p></div>`;
  }

  document.addEventListener("click", (e) => {
    const sb = e.target.closest("[data-steps]");
    if (sb) { openSteps(sb.dataset.steps); return; }
    const ws = e.target.closest("[data-walk]");
    if (ws) { openWalk(ws.dataset.walk); return; }
    const wv = e.target.closest("[data-walk-view]");
    if (wv) { openWalk(wv.dataset.walkView, "view"); return; }
    const wd = e.target.closest("[data-walk-saved]");
    if (wd) { openSavedWalk(wd.dataset.walkSaved); return; }
    if (e.target.closest("[data-walk-back]")) checkWalkRunning(true);
  });

  // ------------------------------------------------------------ a message on a done task (2.18.3)
  let noteTaskId = "";
  function openTaskNote(taskId) {
    const home = relWhere((st) => st.tasks.some((x) => x.id === taskId && !x.deleted));
    if (home) state = home;
    const t = state.tasks.find((x) => x.id === taskId && !x.deleted);
    if (!t) return;
    const mine = C.myTaskMessage(state, taskId, state.deviceId);
    noteTaskId = taskId;
    $("#tasknote-title").textContent = t.title;
    $("#tasknote-text").value = mine ? mine.text : "";
    $("#tasknote-remove").hidden = !mine;
    $("#err-tasknote").textContent = "";
    openDialog($("#tasknote-dialog"));
    setTimeout(() => $("#tasknote-text").focus(), 50);
  }
  function saveTaskNote(text) {
    const home = relWhere((st) => st.tasks.some((x) => x.id === noteTaskId && !x.deleted));
    if (home) state = home;
    const r = C.setTaskMessage(state, noteTaskId, text, ctx());
    if (!r.ok) { $("#err-tasknote").textContent = r.errors[0].message; return; }
    $("#tasknote-dialog").close();
    save(); renderAll();
    toast(r.removed ? "Message removed" : String(text).trim() ? "Message saved 💬" : "Nothing to save");
  }
  $("#tasknote-form").addEventListener("submit", (e) => { e.preventDefault(); saveTaskNote($("#tasknote-text").value); });
  $("#tasknote-remove").addEventListener("click", () => saveTaskNote(""));

  /** After a partner's yellow check-in: their tasks to decide about, and ones the yellow excused (2.10.3). */
  function renderYellowPanel() {
    const now = Date.now();
    const list = eachShown(() => {
      const b = C.yellowBoard(state, state.deviceId, now);
      const miss = (C.missedAgreement(state, now) || {}).points || 0;
      const card = (x, review) => {
        const t = x.task, who = memberName(x.checkin.by);
        const why = x.checkin.note ? `: “${esc(x.checkin.note)}”` : "";
        return { at: C.toMillis(t.due) || 0, html: tagRel(`<article class="agreement yellow-item">
          <div>${relDot()}<strong>${esc(t.title)}</strong> <span class="muted tiny">${review ? "was due" : "due"} ${esc(fmtDue(t.due))} · ${t.points} pts</span></div>
          <p class="agreement-details">${esc(who)} checked in yellow ${esc(fmtWhen(x.checkin.at))}${why}. ${review ? "It was excused. Should it still count?" : "Does it still need doing?"}</p>
          <div class="task-actions">${review
            ? `<button class="task-action" data-yellow-wait="${esc(t.id)}">💛 Let it go</button><button class="task-action accent" data-yellow-count="${esc(t.id)}">⏰ Count as missed${miss ? ` (−${miss})` : ""}</button>`
            : `<button class="task-action" data-yellow-wait="${esc(t.id)}">💛 Can wait</button><button class="task-action accent" data-yellow-due="${esc(t.id)}">✅ Still due</button>`}</div>
        </article>`) };
      };
      return b.decide.map((x) => card(x, false)).concat(b.review.map((x) => card(x, true)));
    }).flat().sort((a, b) => a.at - b.at);
    $("#yellow-panel").hidden = !list.length;
    if (!list.length) return;
    $("#yellow-panel-title").textContent = `💛 After a yellow check-in (${list.length})`;
    $("#yellow-list").innerHTML = list.map((x) => x.html).join("");
  }

  /** Hand-ins waiting for this person to check, as cards above the task list. */
  function renderProofPanel() {
    const list = eachShown(() => C.proofToReview(state, state.deviceId).map((x) => {
      const parts = x.walkId ? ["a walk"] : [];
      if (x.photos.length) parts.push(x.photos.length === 1 ? "1 photo" : `${x.photos.length} photos`);
      if (x.audio) parts.push("a recording");
      return { at: x.at, html: tagRel(`<article class="agreement proof pending">
        <div>${relDot()}<strong>${esc(x.title)}</strong></div>
        <p class="agreement-details">${esc(memberName(x.by))} handed in ${esc(parts.join(" and ") || "their proof")} ${esc(fmtWhen(x.at))}${x.note ? `: “${esc(x.note)}”` : ""}</p>
        <div class="task-actions"><button class="task-action accent" data-review="${esc(x.id)}">${x.walkId ? "🚶" : "📸"} Check it</button></div>
      </article>`) };
    })).flat();
    $("#proof-panel").hidden = !list.length;
    if (!list.length) return;
    $("#proof-panel-title").textContent = `📸 Handed in (${list.length})`;
    $("#proof-list").innerHTML = list.map((x) => x.html).join("");
  }

  function missedRow(t, folded) {
    const e = folded.failed.get(t.id);
    const pts = e && e.points ? `−${Math.abs(e.points)} pts` : "0 pts";
    const left = e ? Math.max(1, Math.ceil((e.at + C.MISSED_SHOW_MS - Date.now()) / 3600000)) : 0; // listed for a day (2.21.0)
    return tagRel(`<article class="task missed">
      <span class="task-lock" aria-hidden="true">⏰</span>
      <div class="task-main">
        <span class="task-title">${esc(t.title)}</span>
        <div class="task-meta">${t.routineId ? "" : relChip(t)}<span class="chip-soft">Missed</span> was ${esc(fmtDue(t.due))}${left ? ` · leaves this list in ${left} h` : ""}</div>
      </div>
      <span class="points minus">${pts}</span>
      ${C.canForgive(state, state.deviceId, t) ? `<div class="task-actions"><button class="task-action" data-forgive="${esc(t.id)}" aria-label="Forgive ${esc(t.title)}">Forgive</button></div>` : ""}
    </article>`);
  }

  /** Lists from every relationship, merged: by due time (open ones soonest first, the rest newest first). */
  function mergedTasks() {
    const lists = eachShown(() => {
      const v = C.visibleTasks(state, Date.now());
      const rel = relOf(state);
      const row = (t, html, at) => ({ at: at || C.toMillis(t.due) || 0, html, rel, side: C.taskSide(state, t, state.deviceId) });
      return {
        open: v.open.map((t) => row(t, taskRow(t, false))),
        done: v.done.map((t) => row(t, taskRow(t, true), v.folded.done.get(t.id).at)), // newest done first
        missed: v.missed.map((t) => row(t, missedRow(t, v.folded)))
      };
    });
    const pick = (key, desc) => (lists.length === 1 ? lists[0][key] : lists.flatMap((l) => l[key]).sort((a, b) => (desc ? b.at - a.at : a.at - b.at)));
    return { open: pick("open"), done: pick("done", true), missed: pick("missed", true) };
  }

  const openGroups = new Set(); // people whose task group is unfolded (several partners)
  const closedGroups = new Set();
  /** Several partners, or switches: the tasks of each person you oversee, one foldable group each. */
  function renderOversee(open) {
    const groups = shownRels().filter((st) => withRel(st, () => iAmOwner() || switches()));
    $("#oversee-section").hidden = !groups.length;
    if (!groups.length) return;
    const now = Date.now();
    $("#oversee-title").textContent = groups.length === 1 ? `${partnerNameOf(groups[0])}'s tasks` : "Their tasks";
    $("#oversee-list").innerHTML = groups.map((st) => withRel(st, () => {
      const id = st.partner.deviceId, name = esc(partnerNameOf(st));
      const rows = open.filter((x) => x.rel === id && x.side === "theirs");
      const check = C.proofToReview(state, state.deviceId).length;
      const late = rows.filter((x) => x.at && x.at < now).length;
      const today = C.todayCounts(state, now, state.deviceId, ["theirs"]);
      const next = rows.find((x) => x.at >= now);
      // Unfolded when you opened it; with one or two people, unless you folded it. What waits shows in the summary.
      const unfold = !closedGroups.has(id) && (openGroups.has(id) || groups.length === 1); // 2.24.5: two fold too
      const bits = [`${rows.length} open`];
      if (today.due) bits.push(`${today.done}/${today.due} today`);
      if (check) bits.push(`📸 ${check} to check`);
      if (late) bits.push(`${late} late`);
      if (next && !late) bits.push(`next ${fmtDue(C.formatLocal(new Date(next.at)))}`);
      return `<details class="person-group" data-rel="${esc(id)}" data-group="${esc(id)}" style="${pcStyle(id)}"${unfold ? " open" : ""}>
        <summary>${miniAvatar(id)}<span class="group-name"><strong>${name}</strong><small>${esc(bits.join(" · "))}</small></span></summary>
        <div class="task-list scroll-box">${rows.length ? rows.map((x) => x.html.replace(/<span class="rel-chip"[^>]*>[^<]*<\/span> /, "")).join("") : `<div class="empty small">No open tasks for ${name}.</div>`}</div>
        <button type="button" class="secondary small group-add" data-add-task-for="${esc(id)}">＋ Task for ${name}</button>
      </details>`;
    })).join("");
  }
  document.addEventListener("toggle", (e) => {
    const g = e.target && e.target.dataset && e.target.dataset.group;
    if (!g) return;
    if (e.target.open) { openGroups.add(g); closedGroups.delete(g); } else { openGroups.delete(g); closedGroups.add(g); }
  }, true);
  document.addEventListener("click", (e) => { if (e.target.closest("[data-add-task-for]")) openTaskDialog(null); });

  /** What a switch's missed-tasks agreement means, when there is one. */
  function missedFoot() {
    const ma = C.missedAgreement(state, Date.now());
    return ma ? ` Agreed: a task not done a minute after it's due is missed and locked${ma.points ? `, and costs ${ma.points} pts` : ""}; whoever set it can forgive it within 24 hours.` : "";
  }

  function renderTasks() {
    renderYellowPanel();
    renderProofPanel();
    renderRoutines();
    let { open, done, missed } = mergedTasks();
    $("#add-task-open").hidden = !shownRels().some((st) => withRel(st, canManage));
    $("#read-tasks").hidden = !native || headless;
    $("#read-tasks").dataset.speakKey = "tasks";
    $("#oversee-section").hidden = true;
    let emptyText = "";
    if (multi() || switches()) {
      // Yours first (what you do); what you oversee goes in each person's group. With one partner too, as switches.
      renderOversee(open);
      const leads = allRels().filter((st) => withRel(st, iAmOwner)).length; // a switch has things to do too
      open = open.filter((x) => x.side !== "theirs");
      $("#tasks-eyebrow").textContent = leads === allRels().length ? "NOTHING FOR YOU TO DO" : "FOR YOU";
      $("#tasks-title").textContent = "Yours to do";
      $("#tasks-foot").textContent = multi() ? "Each task shows who it's with: from someone who leads you, or for someone you oversee. When you both lead, what you add is for them, and what they add is for you. Tasks are agreements, not punishments: anyone can always pause, call red, or ask for a change."
        : `You both lead: what you add is for ${partnerNameOf(state)}, and what they add is for you. Tap 🙋 on one of yours to ask to pause it, change it or take it off. Either of you can always pause or call red.${missedFoot()}`;
      emptyText = leads === allRels().length ? "You lead everyone you're paired with, so your tasks are the ones you oversee, below." : "Nothing for you to do right now. Good pup!";
    } else {
      const r = R();
      $("#tasks-eyebrow").textContent = iAmOwner() ? `OVERSEEING ${personName(r.pup).toUpperCase()}` : iAmPup() ? `FROM ${personName(r.owner).toUpperCase()}` : "YOUR ROUTINE";
      $("#tasks-title").textContent = iAmOwner() ? `${personName(r.pup)}'s tasks` : iAmPup() ? "Your tasks" : "Open tasks";
      $("#tasks-foot").textContent = iAmPup() ? `Tasks come from your ${ownerWord().toLowerCase()}. Tap 🙋 on a task to ask to pause it, change it or take it off. You can always pause or call red.`
        : iAmOwner() ? `Tasks are agreements, not punishments. ${personName(r.pup)} can always pause, call red, or ask for a change.`
        : "Tasks are reminders and agreements, not punishments. Either person can pause, reschedule or remove an item at any time.";
      const ma = C.missedAgreement(state, Date.now());
      if (ma && (iAmPup() || iAmOwner() || R().mode === "solo")) {
        $("#tasks-foot").textContent = `Agreed: a task not done a minute after it's due is missed and locked${ma.points ? `, and costs ${ma.points} pts` : ""}. Never while paused, after a yellow or red check-in, or while a request about it waits. ${C.canForgive(state, state.deviceId) ? "You can forgive a missed task within 24 hours." : `Only your ${ownerWord().toLowerCase()} can forgive one, within 24 hours.`}`;
      }
    }
    const pupOnly = shownRels().every((st) => withRel(st, iAmPup));
    $("#task-list").innerHTML = open.length ? open.map((x) => x.html).join("")
      : `<div class="empty">🐾 ${esc(emptyText || (pupOnly ? "No open tasks right now. Good pup!" : "No open tasks. Add a small goal when you're ready."))}</div>`;
    $("#missed-section").hidden = !missed.length;
    $("#missed-total").textContent = `(${missed.length})`;
    $("#missed-list").innerHTML = missed.slice(0, 200).map((x) => x.html).join("");
    $("#done-total").textContent = `(${done.length})`;
    const doneKeep = state.settings.doneKeep || "forever";
    $("#done-keep").value = doneKeep;
    $("#done-list").innerHTML = done.slice(0, 300).map((x) => x.html).join("")
      || `<div class="empty small">${doneKeep === "forever" ? "Completed tasks show up here." : "Nothing completed in that time."}</div>`;
  }

  const REQ_ICON = { reward: "🎁", permission: "🙋", task: "📝", attention: "💞" };
  const REQ_STATUS = { pending: "⏳ Waiting", approved: "✅ Approved", declined: "Declined", withdrawn: "Withdrawn" };
  function canSendRequest() { return !!state.partner && !iAmOwner(); }
  function requestCard(q) {
    const me = state.deviceId, toMe = q.to === me;
    const buttons = [];
    if (toMe && q.status === "pending") {
      const yes = q.kind !== "task" ? "Approve" : q.route ? "🐾 Make a task" : !q.taskId && !q.routineId ? "Add as task" : q.change === "remove" ? "Take it off" : q.change === "pause" ? "Pause it" : "Approve and edit";
      buttons.push(`<button class="primary small" data-request="${esc(q.id)}" data-act="approve">${yes}</button>`);
      buttons.push(`<button class="task-action" data-request="${esc(q.id)}" data-act="decline">Decline</button>`);
    }
    if (toMe && q.route && native) buttons.push(`<button class="task-action" data-request="${esc(q.id)}" data-act="keep-route">💾 Keep in My routes</button>`);
    if (!toMe && q.status === "pending") buttons.push(`<button class="task-action" data-request="${esc(q.id)}" data-act="withdraw">Withdraw</button>`);
    const head = toMe ? `From ${esc(personName(q.by))}` : `To ${esc(personName(q.to))}`;
    return `<article class="agreement request ${q.status}">
      <h4>${q.taskId || q.routineId || q.route ? "" : `<span aria-hidden="true">${REQ_ICON[q.kind]}</span> `}${esc(C.requestLabel(q))}</h4>
      ${q.route ? `<div class="request-route-map">${routeSvg(q.route, { small: true })}</div>` : ""}
      ${q.kind === "reward" && q.text ? `<p class="agreement-details">${esc(q.text)}</p>` : ""}
      ${q.reply ? `<p class="agreement-details">Reply: “${esc(q.reply)}”</p>` : ""}
      <p class="task-meta">${relDot()}${head} · ${esc(fmtWhen(q.at))}${q.kind === "reward" ? ` · ${q.cost} pts` : ""}${q.later ? " · 🎟️ for later" : ""} · ${esc(REQ_STATUS[q.status])}</p>
      ${buttons.length ? `<div class="task-actions">${buttons.join("")}</div>` : ""}
    </article>`;
  }
  function renderRequests() {
    const panel = $("#request-panel");
    // Only requests still waiting (2.7.3): an answered one leaves the list on both phones as soon as it's answered (or
    // withdrawn). The asker is told the answer when it arrives, and Recent activity keeps a line about it.
    const rows = eachShown(() => (state.requests || [])
      .filter((q) => !q.deleted && q.status === "pending" && (q.to === state.deviceId || q.by === state.deviceId))
      .map((q) => ({ at: q.at, html: tagRel(requestCard(q)) })));
    panel.hidden = !paired();
    if (panel.hidden) return;
    $("#request-open").hidden = !shownRels().some((st) => withRel(st, canSendRequest));
    if (multi()) {
      $("#request-open").textContent = "🙋 Ask";
      $("#request-title").textContent = "Requests";
    } else {
      $("#request-open").textContent = iAmPup() ? `🙋 Ask ${personName(R().owner)}` : switches() ? `🙋 Ask ${partnerNameOf(state)}` : "🙋 Ask";
      $("#request-title").textContent = iAmOwner() ? `Requests from ${personName(R().pup)}` : "Requests";
    }
    const shown = rows.flat().sort((a, b) => a.at - b.at);
    const ownerOnly = shownRels().every((st) => withRel(st, iAmOwner));
    $("#request-list").innerHTML = shown.length ? shown.map((x) => x.html).join("")
      : `<p class="muted tiny">${ownerOnly ? "Nothing to answer right now." : "Ask for a reward, permission, attention or a change to your tasks."}</p>`;
  }

  /** As switches (2.24.0): a reward I set is for them. They ask for it, and I approve. */
  function rewardIsTheirs(r) { return switches() && C.rewardFor(state, r) === state.partner.deviceId; }
  function rewardCards(sum) {
    const rewards = state.rewards.filter((r) => !r.deleted).sort((a, b) => rewardIsTheirs(a) - rewardIsTheirs(b) || a.cost - b.cost);
    return rewards.length ? rewards.map((r) => {
      const short = r.cost - sum.balance;
      const theirs = rewardIsTheirs(r);
      const action = iAmOwner() || theirs ? ""
        : iAmPup() || switches() ? `<button class="${short > 0 ? "secondary" : "primary"} small" data-ask-reward="${esc(r.id)}" ${short > 0 ? "disabled" : ""} aria-label="Ask for ${esc(r.title)} (${r.cost} points)">${short > 0 ? `${short} to go` : "Ask for it"}</button>`
        : `<button class="${short > 0 ? "secondary" : "primary"} small" data-redeem="${esc(r.id)}" ${short > 0 ? "disabled" : ""} aria-label="Redeem ${esc(r.title)} for ${r.cost} points">${short > 0 ? `${short} to go` : "Redeem"}</button>`;
      return `<article class="reward-card">
        <div class="reward-top"><div class="reward-emoji" aria-hidden="true">${esc(r.emoji)}</div>${C.canEditReward(state, r, state.deviceId) ? `<button class="task-action" data-edit-reward="${esc(r.id)}" aria-label="Edit ${esc(r.title)}">Edit</button>` : ""}</div>
        <h3>${esc(r.title)}</h3>${switches() ? `<p class="reward-who">${theirs ? `For ${esc(partnerNameOf(state))}` : C.rewardFor(state, r) ? "For you" : "For either of you"}</p>` : ""}<p>${esc(r.description)}</p>
        <div class="reward-foot"><span class="tag">${r.cost} points</span>${action}</div>
      </article>`;
    }).join("") : `<div class="empty">No rewards yet.${canManage() ? " Add one you both agree on." : ""}</div>`;
  }

  function redeemedRows() {
    const person = C.pointsPerson(state);
    // Saved rewards (2.14) count when they're used (or show that they ran out), not when they were saved.
    const tickets = (state.tickets || []).filter((t) => !t.deleted && t.holder === person && (t.status === "used" || t.status === "expired")).map((t) => ({ at: t.status === "used" ? t.usedAt : t.expiresAt,
      html: `<li><span>${t.status === "used" ? "🎟️" : "⌛"} ${esc(t.title)}</span><span class="muted">${relChip()}${t.status === "used" ? `${t.kind === "gift" ? `gift from ${esc(memberName(t.giver))}` : `${t.cost} pts`} · used ${esc(fmtWhen(t.usedAt))}` : `ran out${t.cost ? `, ${t.cost} pts back` : ""} · ${esc(fmtWhen(t.expiresAt))}`}</span></li>` }));
    return state.ledger.filter((e) => e.type === "redeem" && C.forOf(e) === person && !String(e.id).startsWith("l-tk-")).map((e) => ({ at: e.at,
      html: `<li><span>🎁 ${esc(e.title)}</span><span class="muted">${relChip()}${-e.points} pts · ${e.for && e.for !== e.by ? "approved by " : ""}${esc(memberName(e.by))} · ${esc(fmtWhen(e.at))}</span></li>` })).concat(tickets);
  }

  /** Saved rewards (2.14): tickets waiting to be used, for everyone shown. Only the holder gets the buttons. */
  function fmtUseBy(ms) { return new Date(ms).toLocaleDateString([], { weekday: "short", month: "short", day: "numeric" }); }
  function renderTickets(now) {
    const me = () => state.deviceId;
    const cards = eachShown(() => C.savedTickets(state, now).map((t) => {
      const mine = t.holder === me();
      const from = t.kind === "gift" ? `🎁 Gift from ${t.giver === me() ? "you" : esc(memberName(t.giver))}`
        : t.requestId ? `Approved by ${t.giver === me() ? "you" : esc(memberName(t.giver))} · ${t.cost} pts` : `Saved · ${t.cost} pts`;
      const soon = t.expiresAt && t.expiresAt - now < 2 * 86400000;
      const useBy = t.expiresAt ? ` <span class="chip-useby${soon ? " soon" : ""}">Use by ${esc(fmtUseBy(t.expiresAt))}</span>` : "";
      const who = mine ? "" : `<strong>${esc(memberName(t.holder))}'s</strong> · `;
      return { at: t.at, html: tagRel(`<article class="ticket${t.kind === "gift" ? " gift" : ""}">
        <span class="ticket-emoji" aria-hidden="true">${esc(t.emoji)}</span>
        <div><h4>${esc(t.title)}</h4><div class="task-meta">${relChip()}${who}${from}${useBy}</div>${t.note ? `<p class="agreement-details">“${esc(t.note)}”</p>` : ""}</div>
        ${mine ? `<div class="task-actions"><button class="task-action" data-ticket-return="${esc(t.id)}">Hand back</button><button class="primary small" data-ticket-use="${esc(t.id)}">Use it now</button></div>`
          : `<p class="muted tiny" style="grid-column:1/-1;margin:0">Waiting for ${esc(memberName(t.holder))} to use it.</p>`}
      </article>`) };
    })).flat().sort((a, b) => b.at - a.at);
    $("#ticket-panel").hidden = !paired();
    $("#gift-open").hidden = !paired();
    $("#ticket-list").innerHTML = cards.map((x) => x.html).join("")
      || `<div class="empty small">Nothing saved yet. When you ask for a reward (or redeem one), you can save it for later, and it waits here until you use it.</div>`;
  }
  async function ticketAction(btn, use) {
    const st = btn.closest("[data-rel]") ? relById(btn.closest("[data-rel]").dataset.rel) || state : state;
    const id = use ? btn.dataset.ticketUse : btn.dataset.ticketReturn;
    const t = (st.tickets || []).find((x) => x.id === id && !x.deleted);
    if (!t) return;
    const other = withRel(st, () => (st.partner ? memberName(st.partner.deviceId) : "your partner"));
    if (use) {
      if (!await ask(`Use "${t.title}" now?`, `${other} will be told you're using it. It then moves to Treats enjoyed.`, "Use it now")) return;
      const r = withRel(st, () => C.useTicket(st, t.id, { now: Date.now(), by: st.deviceId }));
      if (!r.ok) { toast(r.reason === "expired" ? "That one ran out." : "That one can't be used any more."); renderAll(); return; }
      playSound("chime"); toast(`Enjoy! ${t.emoji}`);
    } else {
      if (!await ask(`Hand back "${t.title}"?`, t.cost ? `Your ${t.cost} points come back to you, and the reward is gone.` : "It's removed from your saved rewards.", "Hand back", { danger: true })) return;
      const r = withRel(st, () => C.returnTicket(st, t.id, { now: Date.now(), by: st.deviceId }));
      if (!r.ok) { renderAll(); return; }
      toast(r.points ? `Handed back: +${r.points} pts` : "Handed back");
    }
    dirty.add(relOf(st));
    save(); renderAll();
  }
  document.addEventListener("click", (e) => {
    const u = e.target.closest("[data-ticket-use]"), b = e.target.closest("[data-ticket-return]");
    if (u) ticketAction(u, true); else if (b) ticketAction(b, false);
  });

  // Gift a reward: free for them, from the shelf or written here.
  function fillGiftRewards() {
    const rewards = state.rewards.filter((r) => !r.deleted).sort((a, b) => a.cost - b.cost);
    $("#gift-reward").innerHTML = `<option value="">✍️ Write my own…</option>` + rewards.map((r) => `<option value="${esc(r.id)}">${esc(r.emoji)} ${esc(r.title)}</option>`).join("");
    syncGiftReward();
  }
  function syncGiftReward() { $("#gift-title-row").hidden = !!$("#gift-reward").value; }
  relPickHooks["gift-form"] = fillGiftRewards;
  $("#gift-reward").addEventListener("change", syncGiftReward);
  $("#gift-open").addEventListener("click", () => {
    relPicker($("#gift-form"), () => !!state.partner);
    fillGiftRewards();
    $("#gift-title").value = ""; $("#gift-note").value = ""; $("#gift-useby").value = ""; $("#err-gift").textContent = "";
    $("#gift-useby").min = C.dateKey(new Date());
    $("#gift-lead").textContent = `It goes to ${partnerNameOf(state)}'s Saved rewards, free, and they use it when they like.`;
    openDialog($("#gift-dialog"));
  });
  $("#gift-form").addEventListener("submit", (e) => {
    e.preventDefault();
    const res = C.giftTicket(state, { rewardId: $("#gift-reward").value, title: $("#gift-title").value, note: $("#gift-note").value, useBy: $("#gift-useby").value }, ctx());
    if (!res.ok) { $("#err-gift").textContent = res.errors[0].message; return; }
    $("#gift-dialog").close();
    dirty.add(relOf(state));
    save(); renderAll(); toast(`Given to ${partnerNameOf(state)} 🎁`);
  });

  const openShops = new Set(), closedShops = new Set();
  document.addEventListener("toggle", (e) => {
    const g = e.target && e.target.dataset && e.target.dataset.shop;
    if (!g) return;
    if (e.target.open) { openShops.add(g); closedShops.delete(g); } else { openShops.delete(g); closedShops.add(g); }
  }, true);
  /** Each relationship has its own points and its own reward shelf. */
  function renderRewards() {
    const now = Date.now();
    $("#add-reward-open").hidden = !shownRels().some((st) => withRel(st, canManage));
    if (multi()) {
      // One shelf per person, folded away when there are several (tap a person above to see only theirs).
      $("#balance-line").textContent = "Each relationship has its own points and its own rewards.";
      const shops = allRels().length;
      $("#reward-grid").innerHTML = eachRel(() => {
        const sum = C.summary(state, now), id = state.partner.deviceId, name = esc(partnerNameOf(state));
        const count = state.rewards.filter((r) => !r.deleted).length;
        const title = `<strong>${name}</strong>`;
        const tp = theirPoints(now);
        const pts = iAmOwner() ? `has <b>${sum.balance} pts</b>` : `you have <b>${sum.balance} pts</b>${tp === null ? "" : `, ${name} has ${tp}`}`;
        const unfold = !closedShops.has(id) && (openShops.has(id) || shops === 1);
        return `<details class="rel-shop person-group" data-rel="${esc(id)}" data-shop="${esc(id)}" style="${pcStyle(id)}"${unfold ? " open" : ""}>
          <summary>${miniAvatar(id)}<span class="group-name"><span>${title}</span><small>${pts} · ${count} reward${count === 1 ? "" : "s"} · ${esc(roleTag(state))}</small></span></summary>
          <div class="reward-grid">${rewardCards(sum)}</div></details>`;
      }).join("");
    } else {
      const sum = C.summary(state, now), r0 = R();
      $("#balance-line").innerHTML = iAmOwner() ? `${esc(personName(r0.pup))} has <strong id="reward-balance">${sum.balance}</strong> points. Rewards are spent when you approve a request.`
        : iAmPup() ? `You have <strong id="reward-balance">${sum.balance}</strong> points. Ask ${esc(personName(r0.owner))} for a reward when you're ready.`
        : `You have <strong id="reward-balance">${sum.balance}</strong> points to spend.${theirPoints(now) === null ? "" : ` ${esc(partnerNameOf(state))} has ${theirPoints(now)}. Ask for a reward and they approve it; what you add is for them.`}`;
      $("#reward-grid").innerHTML = rewardCards(sum);
    }
    renderTickets(now);
    const redeemed = eachShown(redeemedRows).flat().sort((a, b) => b.at - a.at).slice(0, 200);
    $("#redeem-history").innerHTML = redeemed.length ? redeemed.map((x) => x.html).join("") : `<li class="muted">Nothing redeemed yet.</li>`;
  }

  const ACTIVITY_VERBS = {
    "task-added": "added", "task-missed": "missed", "task-forgiven": "forgave the missed task", "task-still-due": "said this is still due:", "task-can-wait": "said this can wait:", "location-on": "started sharing their location", "location-off": "stopped sharing their location", "task-edited": "updated", "task-deleted": "removed", "task-completed": "completed",
    "task-reopened": "reopened", "reward-added": "added the reward", "reward-edited": "updated the reward",
    "reward-deleted": "removed the reward", "reward-redeemed": "enjoyed", "ticket-saved": "saved a reward for later:", "ticket-used": "used the saved reward", "ticket-returned": "handed back the saved reward", "ticket-gift": "gave a reward:", "paused": "paused participation",
    "resumed": "resumed participation", "clicked": "clicked", "self-click": "clicked themselves", "paired": "paired with", "unpaired": "unlinked from",
    "checkin": "checked in", "praise": "sent a kind note", "agreement-added": "added the agreement",
    "agreement-edited": "changed the agreement", "agreement-agreed": "agreed to", "agreement-withdrawn": "withdrew from",
    "agreement-acknowledged": "acknowledged", "agreement-deleted": "removed the agreement",
    "consequence-given": "gave the consequence", "consequence-accepted": "accepted the consequence",
    "consequence-declined": "declined the consequence", "consequence-done": "finished the consequence",
    "consequence-cancelled": "let go of the consequence",
    "request-sent": "asked for", "request-approved": "approved", "request-declined": "declined",
    "request-withdrawn": "withdrew the request", "points-deducted": "deducted",
    "proof-sent": "handed in", "proof-approved": "approved the proof for", "proof-returned": "sent back",
    "routine-added": "added the routine", "routine-edited": "changed the routine", "routine-deleted": "removed the routine", "streak-bonus": "earned a streak bonus",
    "goal-added": "set the goal", "goal-edited": "changed the goal", "goal-deleted": "removed the goal", "goal-stage": "marked a stage done:",
    "goal-finished": "🏆 reached the goal", "goal-undone": "undid a stage:",
    "letter-sealed": "sealed a letter", "letter-edited": "changed a sealed letter", "letter-opened": "opened a letter", "agreement-kept": "kept, after a review,"
  };

  function renderProgress() {
    const now = Date.now();
    const sums = eachShown(() => C.summary(state, now));
    const add = (f) => sums.reduce((n, x) => n + f(x), 0);
    $("#progress-title").textContent = multi() ? "Progress snapshot" : iAmOwner() ? `${personName(R().pup)}'s progress` : "Progress snapshot";
    $("#stat-done").textContent = add((x) => x.completedTotal);
    // Several partners: the points you can spend, all relationships together (each person's own are on their line).
    const mine = eachShown(() => (C.pointsPerson(state) === state.deviceId ? C.summary(state, now).balance : null)).filter((x) => x !== null);
    $("#stat-points-label").textContent = multi() ? "Your points (all)" : "Points to spend";
    $("#stat-points").textContent = multi() ? mine.reduce((a, b) => a + b, 0) : sums[0].balance;
    // When you both lead, each of you has your own points: show theirs too, so points you sent show here at once.
    const theirs = eachShown(() => { const p = theirPoints(now); return p === null ? null : `${partnerNameOf(state)} has ${p} pts`; }).filter(Boolean);
    $("#partner-points").hidden = !theirs.length;
    $("#partner-points").textContent = theirs.length ? `${theirs.join(" · ")}${multi() ? "" : " (you each have your own points)"}.` : "";
    $("#stat-open").textContent = add((x) => x.open);
    const streak = Math.max(...sums.map((x) => x.streak.current)), best = Math.max(...sums.map((x) => x.streak.best));
    $("#stat-streak").textContent = streak;
    $("#stat-best").textContent = best ? `Best: ${best}` : "";
    renderGoals();
    const days = sums[0].week.days.map((d, i) => ({ date: d.date, count: sums.reduce((n, x) => n + ((x.week.days[i] || {}).count || 0), 0) }));
    const max = Math.max(1, ...days.map((d) => d.count));
    $("#week-chart").innerHTML = days.map((d) => {
      const label = d.date.toLocaleDateString([], { weekday: "short" });
      return `<div class="bar-col" title="${d.count} on ${esc(label)}"><span class="bar-count">${d.count || ""}</span><div class="bar" style="height:${Math.round((d.count / max) * 100)}%"></div><span class="bar-label">${esc(label)}</span></div>`;
    }).join("");
    $("#week-chart").setAttribute("aria-label", "Tasks completed per day: " + days.map((d) => `${d.date.toLocaleDateString([], { weekday: "long" })} ${d.count}`).join(", "));
    $("#week-compare").textContent = `${add((x) => x.week.count)} completed and ${add((x) => x.week.points)} points in the last 7 days (the week before: ${add((x) => x.lastWeek.count)}).`;
    $("#month-summary").textContent = `This month so far: ${add((x) => x.month.count)} completed, ${add((x) => x.month.points)} points.`;
    // A badge counts when it was earned with anyone.
    const sets = eachShown(() => C.badges(state, now, C.pointsPerson(state)));
    const badges = sets[0].map((b, i) => ({ ...b, earned: sets.some((list) => list[i] && list[i].earned) }));
    $("#badge-grid").innerHTML = badges.map((b) =>
      `<div class="badge ${b.earned ? "earned" : ""}${b.goal ? " trophy" : ""}" aria-label="${esc(b.name)}: ${b.earned ? "earned" : "not yet"}. ${esc(b.hint)}"><span aria-hidden="true">${b.emoji}</span><strong>${esc(b.name)}</strong><small>${esc(b.hint)}</small></div>`).join("");
    renderActivity(now);
  }

  const ACTIVITY_ROWS = 10, ACTIVITY_MAX = 300;
  /** Everything kept, newest first, in a list that shows ten rows and scrolls for the rest. */
  function renderActivity(now) {
    const keep = state.settings.activityKeep || "forever";
    $("#activity-keep").value = keep;
    const acts = eachShown(() => C.recentActivity(state, now).slice(0, ACTIVITY_MAX).map((a) => ({ at: a.at,
      html: `<li><span>${relChip()}<strong>${esc(memberName(a.by))}</strong> ${esc(ACTIVITY_VERBS[a.type] || a.type)} ${a.text ? `“${esc(a.text)}”` : ""}</span><span class="muted">${esc(fmtWhen(a.at))}</span></li>` }))).flat();
    acts.sort((a, b) => b.at - a.at);
    const list = $("#activity-list");
    list.innerHTML = acts.length ? acts.slice(0, ACTIVITY_MAX).map((x) => x.html).join("")
      : `<li class="muted">${keep === "off" ? "Activity isn't kept on this phone." : "Activity shows up here."}</li>`;
    fitActivityList();
  }
  /** Cap the list at ten rows (rows can wrap, so measure them) and let it scroll. */
  function fitActivityList() {
    const list = $("#activity-list"), rows = list.children;
    list.style.maxHeight = "";
    list.classList.toggle("scrolls", rows.length > ACTIVITY_ROWS);
    if (rows.length <= ACTIVITY_ROWS || !list.offsetParent) return; // hidden: measured when shown
    const last = rows[ACTIVITY_ROWS - 1];
    list.style.maxHeight = `${last.offsetTop - list.offsetTop + last.offsetHeight + 2}px`;
    list.scrollTop = 0;
  }
  window.addEventListener("resize", () => { if (currentTab === "history") fitActivityList(); });
  $("#relay-share").addEventListener("change", (e) => {
    callNative("setRelaySharing", !!e.target.checked);
    toast(e.target.checked ? "Your partners may now use your relay with their other partners too." : "Your relay is only used between you and each of your partners now.");
    refreshSyncStatus();
  });
  $("#notes-keep").addEventListener("change", (e) => {
    if (!(e.target.value in C.ACTIVITY_KEEP)) return;
    // Every relationship on this phone keeps notes for the same time (it's a choice about this phone).
    for (const st of allRels()) st.settings.notesKeep = e.target.value;
    settingsChanged("Saved");
  });
  $("#done-keep").addEventListener("change", (e) => {
    if (!(e.target.value in C.ACTIVITY_KEEP)) return;
    // Only what the Completed list shows on this phone (points and history stay), for every relationship.
    for (const st of allRels()) st.settings.doneKeep = e.target.value;
    settingsChanged("Saved");
  });
  $("#checkins-keep").addEventListener("change", (e) => {
    if (!(e.target.value in C.ACTIVITY_KEEP)) return;
    // Like messages: a choice about this phone, for every relationship on it.
    for (const st of allRels()) st.settings.checkinsKeep = e.target.value;
    settingsChanged("Saved");
  });
  $("#activity-keep").addEventListener("change", (e) => {
    if (!(e.target.value in C.ACTIVITY_KEEP)) return;
    state.settings.activityKeep = e.target.value;
    settingsChanged(e.target.value === "off" ? "Activity won't be kept" : "Saved");
  });

  /** Partners whose phone clock is set by hand (2.10.2): times on what they tick could be made up. */
  function renderClockBanner() {
    const names = allRels().filter((st) => st.partner && (st.members[st.partner.deviceId] || {}).clockManual).map(partnerNameOf);
    const mine = state.settings.clockManual === true;
    $("#clock-banner").hidden = !names.length && !mine;
    $("#clock-banner-text").textContent = names.length
      ? `${andList(names)}'s phone clock is set by hand, so the times on what they tick may not be real. Ask them to turn on automatic time.`
      : "This phone's clock is set by hand. Your partners are told. Turn on automatic date and time in Android settings.";
  }
  /** Read whether this phone sets its time automatically, and share it with partners if that changed. */
  function checkClock() {
    const auto = callNative("clockIsAutomatic");
    if (auto === undefined) return; // an older Android side, or a browser
    const manual = auto === false || auto === "0" || auto === 0;
    let changed = false;
    for (const st of allRels()) if ((st.settings.clockManual === true) !== manual) { st.settings.clockManual = manual; changed = true; }
    if (changed) { save(); if (paired()) queueAutoSync(true); }
  }

  function renderAll() {
    if (focusId && !focusRel()) { focusId = ""; storageSet("pup_focus", ""); } // they were unlinked
    const f = focusRel();
    if (f) state = f; // what you add or change goes to the person shown
    renderClockBanner();
    renderPeopleBar();
    $("#focus-note").hidden = !f;
    if (f) { $("#focus-text").textContent = `Showing only ${partnerNameOf(f)}'s things.`; $("#focus-note").style.setProperty("--pc", personColor(f.partner.deviceId)); }
    renderHeader(); renderRequests(); renderTasks(); renderRewards(); renderConnect(); renderAgreements(); renderProgress(); renderTogether();
    tellLocationShares(); renderGpsPill(); if (currentTab === "tracker") renderTracker();
    renderNavBadges();
    if ($("#chat-dialog").open) renderChat(false);
    ["#done-count", "#balance-chip", "#reward-balance"].forEach((x) => L.roll($(x)));
    stopStepsIfPaused(); markSpeaking();
  }

  // ------------------------------------------------------------ tabs (WAI-ARIA tabs pattern)

  // Bottom bar: Tasks, Rewards, Check-in, Agreements, and More (Progress, Profile, Settings).
  const MORE_TABS = { history: ["📊", "Progress"], tracker: ["📍", "Tracker"], profile: ["🐾", "Profile"], settings: ["⚙️", "Settings"] };
  function selectTab(id, focus, scroll) {
    const was = currentTab;
    if (was !== id) foldAway(was);
    currentTab = id;
    $$("[data-tab]").forEach((t) => {
      const on = t.dataset.tab === id;
      t.classList.toggle("active", on);
      if (on) t.setAttribute("aria-current", "page"); else t.removeAttribute("aria-current");
    });
    const more = MORE_TABS[id];
    $("#tab-more").classList.toggle("active", !!more);
    $("#more-icon").textContent = more ? more[0] : "☰";
    $("#more-label").textContent = more ? more[1] : "More";
    closeMore();
    $$(".view").forEach((v) => { const on = v.id === id; v.classList.toggle("active", on); v.hidden = !on; });
    if (tourAt < 0) L.enterView($("#" + id), was, id); // no sliding in while the tour points at things
    if (focus) { const b = $(`[data-tab="${id}"]`); if (b && !b.closest("[hidden]")) b.focus(); else $("#tab-more").focus(); }
    // The sections sit below the home card: bring the chosen one into view (Tasks shows the home card too).
    if (scroll) { if (id === "tasks") window.scrollTo(0, 0); else $("#" + id).scrollIntoView({ block: "start" }); }
    renderPeopleBar();
    if (id === "settings") refreshSyncStatus();
    if (id === "connect") renderLetters();
    if (id === "agreements") renderReviewPlan();
    if (id === "history") fitActivityList();
    if (id === "tracker") renderTracker(); else stopLooking();
  }
  /**
   * Leaving a page folds up everything that was opened on it, so it's tidy when you come back (2.24.4; 2.24.5 also
   * groups and shelves of two people, routines with steps still to do, and "Show all" lists): every unfolded section,
   * "Not syncing?", the relay set-up and the connection diary. A single person's group stays open (it's all there is).
   * A pairing that's under way stays open.
   */
  function foldAway(viewId) {
    const v = document.getElementById(viewId);
    if (!v) return;
    const pairingBusy = !!(pairing || pairView || syncStatus.remoteInvite || syncStatus.remoteJoin || syncStatus.nearby || joinBusy);
    let tasks = false, shops = false, connect = false;
    v.querySelectorAll("details[open]").forEach((d) => {
      if (d.dataset.group) { tasks = true; return; } // drawn again below, as they start
      if (d.dataset.shop) { shops = true; return; }
      if (pairingBusy && d.matches("#add-partner, #join-box, #pair-trace")) return;
      d.open = false;
    });
    if (v.querySelector("[data-group]") && (openGroups.size || closedGroups.size)) tasks = true;
    if (v.querySelector("[data-shop]") && (openShops.size || closedShops.size)) shops = true;
    // Every routine folds, done or not: it opens again with a tap.
    const keys = new Set([...v.querySelectorAll("button[data-fold-routine]")].map((b) => b.dataset.foldRoutine));
    let routines = false;
    keys.forEach((k) => { if (routineFolds[k] !== "c") { routineFolds[k] = "c"; routines = true; } });
    if (routines) { storageSet("pup_routine_folds", JSON.stringify(routineFolds)); tasks = true; }
    if (tasks) { openGroups.clear(); closedGroups.clear(); renderTasks(); }
    if (shops) { openShops.clear(); closedShops.clear(); renderRewards(); }
    if (checkinAll && v.querySelector("#checkin-people")) { checkinAll = false; connect = true; }
    if (connect) renderConnect();
    if (peopleAll) { peopleAll = false; renderHeader(); } // the "Show all" of the people at the top
    v.querySelectorAll("[data-peer-help]").forEach((b) => {
      const box = b.closest("[data-rel]") && b.closest("[data-rel]").querySelector(".peer-help");
      if (box) box.hidden = true;
      b.setAttribute("aria-expanded", "false");
    });
    helpOpen.clear();
    [["#relay-guide", "#relay-guide-toggle"], ["#diary-box", "#diary-toggle"]].forEach(([box, btn]) => {
      const b = v.querySelector(box), t = v.querySelector(btn);
      if (b) b.hidden = true;
      if (t) t.setAttribute("aria-expanded", "false");
    });
  }
  function openMore() { $("#more-menu").hidden = false; $("#tab-more").setAttribute("aria-expanded", "true"); const f = $("#more-menu .more-item"); if (f) f.focus(); }
  function closeMore() { $("#more-menu").hidden = true; $("#tab-more").setAttribute("aria-expanded", "false"); }
  $("#bottom-nav").addEventListener("click", (e) => {
    if (e.target.closest("#tab-more")) { if ($("#more-menu").hidden) openMore(); else closeMore(); return; }
    const t = e.target.closest("[data-tab]"); if (t) selectTab(t.dataset.tab, false, true);
  });
  $("#more-menu").addEventListener("click", (e) => { const t = e.target.closest("[data-tab]"); if (t) selectTab(t.dataset.tab, false, true); });
  document.addEventListener("click", (e) => { if (!$("#more-menu").hidden && !e.target.closest("#more-menu, #tab-more, #tour")) closeMore(); });
  document.addEventListener("keydown", (e) => { if (e.key === "Escape" && !$("#more-menu").hidden) { closeMore(); $("#tab-more").focus(); } });
  // Hide the bar while typing, so the keyboard doesn't push it over the form.
  document.addEventListener("focusin", (e) => { if (e.target.matches("input:not([type=checkbox]):not([type=radio]):not([type=range]), textarea, select")) document.body.classList.add("typing"); });
  document.addEventListener("focusout", () => setTimeout(() => { const a = document.activeElement; if (!a || !a.matches("input, textarea, select")) document.body.classList.remove("typing"); }, 0));

  // ------------------------------------------------------------ tasks

  let editingTaskId = null;
  let taskFromRequestId = null; // set while the owner turns a pup's task suggestion into a task
  const WEEKDAYS = ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"];
  $("#weekday-picker").innerHTML = WEEKDAYS.map((d, i) => `<label class="chip-check"><input type="checkbox" value="${i}"><span>${d}</span></label>`).join("");

  function syncRepeatFields() {
    const freq = $("#task-repeat").value;
    $("#repeat-options").hidden = freq === "none";
    $("#weekday-field").hidden = freq !== "weekly";
    $("#task-interval").closest("div").hidden = freq === "weekdays";
    $("#interval-label").textContent = { daily: "Every N days", weekly: "Every N weeks", monthly: "Every N months" }[freq] || "Every";
    if (freq === "weekly" && !$$("#weekday-picker input:checked").length) {
      const d = C.parseLocal($("#task-due").value);
      if (d) $(`#weekday-picker input[value="${C.weekday(d)}"]`).checked = true;
    }
  }
  $("#task-repeat").addEventListener("change", syncRepeatFields);

  function clearErrors(form) { $$(".field-error", form).forEach((p) => { p.textContent = ""; }); $$("[aria-invalid]", form).forEach((x) => x.removeAttribute("aria-invalid")); }
  function showErrors(errors, map) {
    let first = null;
    for (const e of errors) {
      const [inputSel, errSel] = map[e.field] || map._;
      const p = $(errSel); if (p && !p.textContent) p.textContent = e.message;
      const input = $(inputSel); if (input) { input.setAttribute("aria-invalid", "true"); first = first || input; }
    }
    if (first) first.focus();
  }

  function openTaskDialog(task, opts) {
    editingTaskId = task ? task.id : null;
    const form = $("#task-form"); clearErrors(form);
    relPicker(form, canManage, { editing: !!task || !!(opts && opts.fixed) });
    $("#task-dialog-title").textContent = task ? "Edit task" : `Add a task${forWhom()}`;
    $("#save-task").textContent = task ? "Save changes" : "Add task";
    $("#task-title").value = task ? task.title : "";
    $("#task-due").value = task && C.parseLocal(task.due) ? task.due : defaultDue();
    $("#task-points").value = task ? task.points : 10;
    const rule = task ? task.repeat : C.defaultRepeat("none", "");
    $("#task-repeat").value = rule.freq;
    $("#task-interval").value = rule.interval || 1;
    $("#task-until").value = rule.until || "";
    $$("#weekday-picker input").forEach((cb) => { cb.checked = (rule.days || []).includes(Number(cb.value)); });
    $("#task-note").value = task ? task.note : "";
    $("#task-lock-toggle").checked = !!(task && task.notBefore);
    $("#task-not-before").value = task && task.notBefore ? task.notBefore : "";
    syncTaskLock();
    $("#task-proof-photos").value = String(task && task.proof ? task.proof.photos : 0);
    $("#task-proof-voice").checked = !!(task && task.proof && task.proof.voice);
    routeDraft = opts && opts.route !== undefined ? opts.route : task && task.route ? JSON.parse(JSON.stringify(task.route)) : null;
    $("#steps-toggle").checked = !!(task && task.steps) && !routeDraft;
    $("#steps-goal").value = String(task && task.steps ? task.steps.goal : 5000);
    $("#steps-auto").value = task && task.steps && task.steps.auto ? "1" : "0";
    renderRouteField();
    taskProofHint();
    syncRepeatFields();
    openDialog($("#task-dialog"));
    $("#task-title").focus();
  }

  function taskProofHint() {
    const r = R();
    $("#task-proof-hint").textContent = r.mode === "owner-pup" ? `${personName(r.pup)} hands these in from the app; the task counts (and earns its points) once you approve them. You can also send it back.`
      : r.mode === "equal" ? `${partnerNameOf(state)} hands these in from the app; the task counts (and earns its points) once you approve them. You can also send it back.`
      : "You'll add these when you finish the task. They stay on this phone.";
  }
  relPickHooks["task-form"] = () => { if (!editingTaskId) $("#task-dialog-title").textContent = `Add a task${forWhom()}`; taskProofHint(); if (routeDraft) routeAutoHint(); };

  $("#add-task-open").addEventListener("click", () => openTaskDialog(null));

  /** "Can't be done before" (2.16.0): shown when ticked; starts at the beginning of the due day when that's still ahead. */
  function syncTaskLock() {
    const on = $("#task-lock-toggle").checked;
    $("#task-lock-box").hidden = !on;
    if (on && !$("#task-not-before").value) {
      const due = $("#task-due").value, day = C.parseLocal(due) ? `${due.slice(0, 10)}T00:00` : "";
      if (day && C.toMillis(day) > Date.now()) $("#task-not-before").value = day;
    }
  }
  $("#task-lock-toggle").addEventListener("change", () => { syncTaskLock(); if ($("#task-lock-toggle").checked && !$("#task-not-before").value) $("#task-not-before").focus(); });

  $("#task-form").addEventListener("submit", (e) => {
    e.preventDefault();
    const form = e.currentTarget; clearErrors(form);
    const freq = $("#task-repeat").value;
    const repeat = freq === "none" ? "none" : {
      freq,
      interval: Math.max(1, Math.min(99, Math.round(Number($("#task-interval").value)) || 1)),
      days: freq === "weekly" ? $$("#weekday-picker input:checked").map((cb) => Number(cb.value)) : [],
      until: $("#task-until").value || ""
    };
    const proof = { photos: Number($("#task-proof-photos").value) || 0, voice: $("#task-proof-voice").checked };
    const notBefore = $("#task-lock-toggle").checked ? $("#task-not-before").value : "";
    if ($("#task-lock-toggle").checked && !notBefore) { $("#err-not-before").textContent = "Choose when it opens, or untick the lock."; $("#task-not-before").focus(); return; }
    const input = { title: $("#task-title").value, due: $("#task-due").value, points: $("#task-points").value, note: $("#task-note").value, repeat, proof, notBefore };
    // A walking route (2.19.0): kept, changed, or taken off (null) when editing.
    if (routeDraft) input.route = { ...routeDraft, corridor: Number($("#route-corridor").value) || 40, auto: Number($("#route-auto").value) || 0 };
    else if (editingTaskId) input.route = null;
    // A step goal (2.20.0)
    if ($("#steps-toggle").checked && !routeDraft) input.steps = { goal: Math.round(Number($("#steps-goal").value)), auto: $("#steps-auto").value === "1" };
    else if (editingTaskId) input.steps = null;
    const res = editingTaskId ? C.updateTask(state, editingTaskId, input, ctx()) : C.addTask(state, input, ctx());
    if (!res.ok) {
      showErrors(res.errors, { title: ["#task-title", "#err-title"], due: ["#task-due", "#err-due"], until: ["#task-until", "#err-until"], repeat: ["#task-repeat", "#err-until"], notBefore: ["#task-not-before", "#err-not-before"], route: ["#route-record", "#err-route"], steps: ["#steps-goal", "#err-steps"], _: ["#task-title", "#err-title"] });
      return;
    }
    if (!editingTaskId && taskFromRequestId) { C.answerRequest(state, taskFromRequestId, true, {}, ctx()); }
    const opensLater = res.task && res.task.notBefore && C.toMillis(res.task.notBefore) > Date.now() ? ` · 🔒 opens ${opensLabel(C.toMillis(res.task.notBefore))}` : "";
    const moved = (res.task && res.task.due !== input.due ? ` · first one ${fmtDue(res.task.due)}` : "") + opensLater;
    toast((editingTaskId ? "Task updated" : taskFromRequestId ? "Added from the request 🐾" : "New task added 🐾") + moved);
    editingTaskId = null; taskFromRequestId = null;
    $("#task-dialog").close();
    save(); renderAll();
  });

  document.addEventListener("click", async (e) => {
    const yd = e.target.closest("[data-yellow-due],[data-yellow-wait],[data-yellow-count]");
    if (yd) {
      const id = yd.dataset.yellowDue || yd.dataset.yellowWait || yd.dataset.yellowCount, due = !yd.dataset.yellowWait;
      const t = state.tasks.find((x) => x.id === id);
      if (!t) return;
      if (yd.dataset.yellowCount) {
        const pts = (C.missedAgreement(state, Date.now()) || {}).points || 0;
        if (!await ask(`Count "${t.title}" as missed?`, `${pts ? `Up to ${pts} points come off, as you both agreed, and` : "It"} it locks. Only if you've talked it through.`, "Count it")) return;
      }
      const r = C.decideYellow(state, id, due, ctx());
      if (!r.ok) { toast(r.reason); return; }
      save(); renderAll();
      toast(r.missed ? `Counted as missed${r.points ? `: −${r.points} pts` : ""}` : due ? "Still due. They'll see it on the task 💛" : "It can wait 💛");
      return;
    }
    const hi = e.target.closest("[data-handin]");
    if (hi) { openHandIn(hi.dataset.handin); return; }
    const tn = e.target.closest("[data-tasknote]");
    if (tn) { openTaskNote(tn.dataset.tasknote); return; }
    const rv = e.target.closest("[data-review]");
    if (rv) { openReview(rv.dataset.review); return; }
    const wd = e.target.closest("[data-withdraw]");
    if (wd) {
      if (!await ask("Take it back?", "What you handed in won't be checked. You can hand it in again.", "Take back")) return;
      if (C.withdrawProof(state, wd.dataset.withdraw, ctx()).ok) { save(); renderAll(); toast("Taken back. Hand it in again when you're ready."); }
      return;
    }
    const edit = e.target.closest("[data-edit]");
    if (edit) {
      const t = state.tasks.find((x) => x.id === edit.dataset.edit && !x.deleted);
      const lock = t && C.editLock(state, t, Date.now());
      if (lock) { toast(lock === "done" ? "🔒 This task is done, so it can't be changed." : "🔒 The next one hasn't opened yet. You can change it once it opens."); renderAll(); return; }
      if (t) openTaskDialog(t);
      return;
    }
    const fg = e.target.closest("[data-forgive]");
    if (fg) {
      const t = state.tasks.find((x) => x.id === fg.dataset.forgive);
      const f = C.foldLedger(state.ledger).failed.get(fg.dataset.forgive);
      if (!t || !f) return;
      const pts = Math.abs(f.points);
      // Two ways (2.21.0): it opens again, or it counts as done and earns its points.
      const how = await ask(`Forgive "${t.title}"?`, `${pts ? `The ${pts} points go back either way. ` : ""}“Open it again”: it can still be done, and won't count as missed again. “Count as done”: it's completed now${t.points ? ` and earns its ${t.points} points` : ""}.`, "Open it again", { extraLabel: "Count as done" });
      if (!how) return;
      const r = C.forgiveMiss(state, t.id, ctx(), how === "extra");
      if (r.ok) { save(); renderAll(); toast(r.done ? `Forgiven and done: +${r.points + r.earned} pts 💞` : `Forgiven${pts ? `: +${pts} pts back` : ""} 💞`); } else toast(r.reason);
      return;
    }
    const del = e.target.closest("[data-delete]");
    if (del) {
      const t = state.tasks.find((x) => x.id === del.dataset.delete && !x.deleted);
      if (!t) return;
      const ok = await ask("Remove this task?", `"${t.title}" will be removed. Points already earned for it are kept.`, "Remove", { danger: true });
      if (ok && C.deleteTask(state, t.id, ctx()).ok) { save(); renderAll(); toast("Task removed"); }
    }
  });

  document.addEventListener("change", async (e) => {
    if (!e.target.matches(".task-check")) return;
    const id = e.target.dataset.id;
    const t = state.tasks.find((x) => x.id === id && !x.deleted);
    if (e.target.checked && t && C.needsProof(t)) {
      // The owner can tick it, but what was handed in should be looked at first.
      const pend = C.pendingSubmission(state, id);
      if (pend && C.canReviewProof(state, pend, state.deviceId)) { e.target.checked = false; openReview(pend.id); return; }
      if (!await ask("Mark done without proof?", `This task asks for ${C.proofLabel(t.proof)}. Mark it done anyway (say you saw it yourself)?${C.tickLocks(state, t, state.deviceId) ? " Once it's done it's locked: nobody can undo it." : ""}`, "Mark done")) { e.target.checked = false; return; }
    }
    // Ticking off someone else's task locks it: it can't be undone (2.13.7).
    if (e.target.checked && t && C.tickLocks(state, t, state.deviceId) && !C.needsProof(t)
      && !await ask(`Mark done for ${memberName(C.doerOf(state, t))}?`, "Once you mark it done it's locked: nobody can undo it. The points go to them.", "Mark done")) { e.target.checked = false; return; }
    if (e.target.checked) {
      const r = C.completeTask(state, id, ctx());
      if (r.ok) {
        // 2.17: paws burst from the tick box and the task slides away before the list is drawn again.
        L.burstFrom(e.target, false);
        const row = e.target.closest(".task");
        if (row && L.leaveTime()) { row.classList.add("fx-leave"); save(); await new Promise((ok) => setTimeout(ok, L.leaveTime())); }
      }
      if (r.ok) {
        playSound();
        const opens = r.next ? C.opensAt(state, r.next) : 0;
        // 2.18.3: a message can go with it (it stays on the task).
        toast(r.next ? `Good job! +${r.points} pts · ${opens > Date.now() ? `the next one opens ${opensLabel(opens)}` : "next one is ready"} 🐾` : `Good job! +${r.points} pts 🐾`,
          { label: "💬 Add a message", run: () => openTaskNote(id) });
        if (t && t.routineId) setTimeout(checkRoutines, 1800);
      }
      else if (r.reason === "missed") toast("That task was missed, so it's locked.");
      else if (r.reason === "not-yet") toast(`🔒 Not yet: this one opens ${opensLabel(r.opensAt)}.`);
      else if (r.reason === "proof") { openHandIn(id); }
    } else {
      const r = C.reopenTask(state, id, ctx());
      if (r.ok) toast("Task reopened");
      else if (r.reason === "locked") { e.target.checked = true; toast("🔒 This one was checked off for you, so it stays done."); }
    }
    save(); renderAll();
  });

  // ------------------------------------------------------------ proof: hand in, check

  const MAX_REC_MS = 180000;
  let draft = null;          // { taskId, photos: [ids], audio: id, submitted }
  let recording = null;      // { started, timer } while the microphone is on
  let reviewingId = null;
  // gone: ids the partner's phone answered for but doesn't have (2.24.3), so the text doesn't blame the Wi-Fi.
  let mediaFetch = { busy: false, failedAt: 0, failed: false, gone: new Set() };

  function mediaUrl(id) { return String(callNative("mediaUrl", id) || ""); }

  function openHandIn(taskId, walkId) {
    const home = relWhere((st) => st.tasks.some((x) => x.id === taskId && !x.deleted));
    if (home) state = home;
    const t = state.tasks.find((x) => x.id === taskId && !x.deleted);
    if (!t || !C.needsProof(t)) return;
    // A route task is handed in with a walk: the one just walked, or the latest one not handed in yet. A step goal
    // (2.20.0) the same way, with its count.
    if (t.route || t.steps) {
      const w = walkId ? C.walkById(state, walkId) : unusedWalk(t);
      if (!w) { if (t.steps) openSteps(taskId); else openWalk(taskId); return; }
      walkId = w.id;
    }
    if (!C.canHandIn(state, t, state.deviceId)) { toast(`Only ${personName(C.doerOf(state, t))} hands this in.`); return; }
    if (C.pendingSubmission(state, taskId)) { toast("This is already waiting to be checked."); return; }
    const f = C.foldLedger(state.ledger);
    if (f.failed.has(taskId)) { toast("That task was missed, so it's locked."); return; }
    if (!draft || draft.taskId !== taskId) { discardDraft(); draft = { taskId, photos: [], audio: "", submitted: false }; }
    draft.walkId = walkId || "";
    $("#handin-title").textContent = t.title;
    // A walk that's enough by the task's rule (and nothing else to hand in) counts as soon as it's handed in.
    const byItself = !!((t.route || t.steps) && walkId && C.walkCounts(t, C.walkById(state, walkId)));
    $("#handin-needs").textContent = `To hand in: ${[t.route ? "your walk" : t.steps ? "your step count" : "", C.proofLabel(t.proof)].filter(Boolean).join(" + ")}.` + (R().mode === "solo" || byItself ? " Handing it in completes the task." : ` ${memberName(C.proofReviewer(state, { by: state.deviceId }))} checks it, then it counts.`);
    const last = C.latestSubmission(state, taskId);
    const back = last && last.status === "returned";
    $("#handin-returned").hidden = !back;
    if (back) $("#handin-returned").textContent = `↩️ Sent back by ${memberName(last.reviewedBy)}${last.reply ? `: “${last.reply}”` : "."}`;
    $("#handin-note").value = "";
    $("#err-handin").textContent = "";
    renderHandInNow();
    openDialog($("#handin-dialog"));
  }

  /** Native events (photo taken, recording done) redraw the hand-in for the relationship it was opened in. */
  function renderHandIn() { withRel(dialogRel("#handin-dialog"), renderHandInNow); }
  function renderHandInNow() {
    if (!draft) return;
    const t = state.tasks.find((x) => x.id === draft.taskId);
    if (!t) return;
    const need = t.proof || { photos: 0, voice: false };
    const w = draft.walkId ? C.walkById(state, draft.walkId) : null;
    $("#handin-walk-block").hidden = !t.route && !t.steps;
    $("#handin-walk-head").textContent = t.steps ? "Your steps" : "Your walk";
    $("#handin-walk").innerHTML = !w ? "" : t.steps ? stepFacts(w) : `<div class="walk-mini wide">${routeSvg(t.route, { track: w.track, small: true })}</div>${walkFacts(w, t.route)}`;
    $("#handin-nonative").hidden = !!native || (!need.photos && !need.voice);
    $("#handin-photo-block").hidden = !need.photos;
    $("#handin-photo-count").textContent = `${draft.photos.length} of ${need.photos}${need.photos < C.LIMITS.proofPhotosMax ? ` (up to ${C.LIMITS.proofPhotosMax})` : ""}`;
    $("#handin-photos").innerHTML = draft.photos.map((id, i) => `<div class="proof-thumb"><img src="${esc(mediaUrl(id))}" alt="Photo ${i + 1}"><button type="button" class="remove" data-drop-photo="${esc(id)}" aria-label="Remove photo ${i + 1}">×</button></div>`).join("");
    $("#handin-photo-buttons").hidden = !native || draft.photos.length >= C.LIMITS.proofPhotosMax;
    $("#handin-voice-block").hidden = !need.voice;
    const box = $("#handin-voice");
    if (recording) {
      const secs = Math.floor((Date.now() - recording.started) / 1000);
      box.innerHTML = `<div class="rec-live"><span class="rec-dot" aria-hidden="true"></span><span id="rec-time">Recording ${fmtSecs(secs)} / ${fmtSecs(MAX_REC_MS / 1000)}</span></div>
        <div class="button-row"><button type="button" class="primary" id="rec-stop">⏹ Stop</button><button type="button" class="secondary" id="rec-cancel">Cancel</button></div>`;
    } else if (draft.audio) {
      box.innerHTML = `<audio controls preload="metadata" src="${esc(mediaUrl(draft.audio))}" aria-label="Your recording"></audio>
        <div class="button-row"><button type="button" class="secondary" id="rec-start">🎙️ Record again</button></div>`;
    } else {
      box.innerHTML = native ? `<div class="button-row"><button type="button" class="secondary" id="rec-start">🎙️ Record</button></div><p class="muted tiny">Up to 3 minutes. Only kept on your phones.</p>` : "";
    }
    const ready = draft.photos.length >= need.photos && (!need.voice || !!draft.audio) && !recording && ((!t.route && !t.steps) || !!w);
    $("#handin-submit").disabled = !ready;
  }

  function fmtSecs(n) { return `${Math.floor(n / 60)}:${String(Math.floor(n % 60)).padStart(2, "0")}`; }

  /** Throw away photos/recordings made for a hand-in that wasn't sent. */
  function discardDraft() {
    if (draft && !draft.submitted) {
      const ids = draft.photos.concat(draft.audio ? [draft.audio] : []);
      if (ids.length) callNative("deleteMedia", JSON.stringify(ids));
    }
    draft = null;
  }

  function stopRecordingUi() {
    if (recording) clearInterval(recording.timer);
    recording = null;
  }

  $("#handin-camera").addEventListener("click", () => callNative("takeProofPhoto", "camera"));
  $("#handin-dialog").addEventListener("click", (e) => {
    const drop = e.target.closest("[data-drop-photo]");
    if (drop && draft) {
      draft.photos = draft.photos.filter((x) => x !== drop.dataset.dropPhoto);
      callNative("deleteMedia", JSON.stringify([drop.dataset.dropPhoto]));
      renderHandIn(); return;
    }
    if (e.target.closest("#rec-start")) { recTarget = "proof"; callNative("startRecording"); return; }
    if (e.target.closest("#rec-stop")) { callNative("stopRecording"); return; }
    if (e.target.closest("#rec-cancel")) { callNative("cancelRecording"); stopRecordingUi(); renderHandIn(); }
  });
  $("#handin-dialog").addEventListener("close", () => {
    if ($("#handin-dialog").open) return;
    if (recording) { callNative("cancelRecording"); stopRecordingUi(); }
    discardDraft();
  });
  $("#handin-form").addEventListener("submit", (e) => {
    e.preventDefault();
    if (!draft) return;
    const res = C.submitProof(state, draft.taskId, { photos: draft.photos, audio: draft.audio, note: $("#handin-note").value, walkId: draft.walkId || undefined }, ctx());
    if (!res.ok) { $("#err-handin").textContent = res.errors[0].message; return; }
    draft.submitted = true;
    // The photos and recording go to the partner who checks them now, through the relay (2.24.7): they wait there even
    // if this phone is off when they look. The usual fetch from this phone stays as the fallback.
    const files = C.proofMediaIds([res.submission]);
    if (files.length && state.partner && R().mode !== "solo" && !res.completed) callNative("sendProofFiles", state.partner.deviceId, JSON.stringify(files));
    $("#handin-dialog").close();
    save(); renderAll();
    if (res.completed) { playSound(); toast(`Good job! +${res.points} pts 🐾`); }
    else toast(`${res.submission.walkId ? "🚶" : "📸"} Handed in! ${memberName(C.proofReviewer(state, res.submission))} will check it.`);
  });

  function onProofPhoto(data) {
    if (!data.ok) { if (data.error) toast(String(data.error).slice(0, 120)); return; }
    const id = String(data.id || "");
    if (!draft || draft.photos.length >= C.LIMITS.proofPhotosMax) { callNative("deleteMedia", JSON.stringify([id])); return; }
    draft.photos.push(id);
    renderHandIn();
  }

  function onRecording(data) {
    if (recTarget === "chat") { onChatRecording(data); return; }
    if (data.state === "started") {
      if (!draft) { callNative("cancelRecording"); return; }
      stopRecordingUi();
      recording = { started: Date.now(), timer: setInterval(() => {
        const el = $("#rec-time");
        if (el && recording) el.textContent = `Recording ${fmtSecs((Date.now() - recording.started) / 1000)} / ${fmtSecs(MAX_REC_MS / 1000)}`;
      }, 500) };
      renderHandIn();
    } else if (data.state === "stopped") {
      stopRecordingUi(); renderHandIn();
    } else {
      stopRecordingUi(); renderHandIn();
      if (data.error) toast(String(data.error).slice(0, 140));
    }
  }

  function onProofAudio(data) {
    if (recTarget === "chat") { onChatAudio(data); return; }
    stopRecordingUi();
    if (!data.ok) { if (data.error) toast(String(data.error)); renderHandIn(); return; }
    const id = String(data.id || "");
    if (!draft) { callNative("deleteMedia", JSON.stringify([id])); return; }
    if (draft.audio) callNative("deleteMedia", JSON.stringify([draft.audio]));
    draft.audio = id;
    renderHandIn();
  }

  function openReview(subId) {
    const home = relWhere((st) => (st.submissions || []).some((x) => x.id === subId && !x.deleted));
    if (home) state = home;
    const x = (state.submissions || []).find((s) => s.id === subId && !s.deleted);
    if (!x) return;
    reviewingId = subId;
    $("#review-reply").value = "";
    renderReviewNow();
    openDialog($("#review-dialog"));
    fetchProofMedia(true, C.proofMediaIds([x]));
  }

  function renderReview() { withRel(dialogRel("#review-dialog"), renderReviewNow); }
  function renderReviewNow() {
    const x = (state.submissions || []).find((s) => s.id === reviewingId);
    if (!x) return;
    const t = state.tasks.find((k) => k.id === x.taskId);
    $("#review-title").textContent = x.title;
    $("#review-meta").textContent = `Handed in by ${memberName(x.by)} ${fmtWhen(x.at)}${t ? ` · +${t.points} pts when approved` : ""}`;
    $("#review-note").hidden = !x.note;
    $("#review-note").textContent = x.note ? `“${x.note}”` : "";
    const rw = x.walkId ? C.walkById(state, x.walkId) : null;
    $("#review-walk").innerHTML = x.walkId ? (rw && rw.kind === "steps" ? `<div class="walk-review">${stepFacts(rw)}</div>` : rw ? `<div class="walk-review"><div class="walk-mini wide">${routeSvg(t && t.route, { track: rw.track, small: !rw.track })}</div>${walkFacts(rw, t && t.route)}
      ${rw.track ? "" : `<p class="muted tiny">${esc(memberName(x.by))} shared the summary, not the exact path.</p>`}</div>` : `<p class="muted">${t && t.steps ? "👣 The step count" : "🚶 The walk"} hasn't arrived yet.</p>`) : "";
    const missing = [];
    $("#review-photos").innerHTML = x.photos.map((id, i) => {
      const url = mediaUrl(id);
      if (!url) { missing.push(id); return `<div class="proof-missing">Photo ${i + 1}<br>${mediaFetch.gone.has(id) ? "not kept any more" : "not here yet"}</div>`; }
      return `<button type="button" class="proof-thumb" data-view-photo="${esc(id)}" aria-label="View photo ${i + 1} full size"><img src="${esc(url)}" alt="Photo ${i + 1}"></button>`;
    }).join("");
    if (x.audio) {
      const url = mediaUrl(x.audio);
      if (!url) missing.push(x.audio);
      $("#review-audio").innerHTML = url ? `<audio controls preload="metadata" src="${esc(url)}" aria-label="Their recording"></audio>` : `<div class="proof-missing" style="aspect-ratio:auto;padding:14px">🎙️ Recording ${mediaFetch.gone.has(x.audio) ? "not kept any more" : "not here yet"}</div>`;
    } else $("#review-audio").innerHTML = "";
    const canAnswer = x.status === "pending" && C.canReviewProof(state, x, state.deviceId);
    $("#review-answer").hidden = !canAnswer;
    let status = "";
    if (missing.length) {
      const gone = missing.every((id) => mediaFetch.gone.has(id));
      if (x.by === state.deviceId) {
        // Their own hand-in: the file should be here; the partner may still have a copy.
        const who = partnerNameOf(state) || "your partner";
        status = gone ? `It isn't on this phone or ${who}'s any more.`
          : mediaFetch.failed ? `It isn't on this phone any more, and ${who}'s phone couldn't be reached to look for a copy. It'll try again.`
          : `It isn't on this phone any more. Asking ${who}'s phone for a copy…`;
      } else {
        const who = memberName(x.by);
        status = gone ? `${who}'s phone doesn't have it any more.`
          : mediaFetch.busy ? `Getting it from ${who}'s phone…`
          : mediaFetch.failed ? `Couldn't reach ${who}'s phone. Their app needs to be open (or Live notifications on). It'll try again.`
          : `Getting it from ${who}'s phone…`;
      }
    }
    if (!canAnswer) {
      const label = x.status === "approved" ? "✅ Approved" : x.status === "returned" ? "↩️ Sent back" : x.status === "withdrawn" ? "Taken back" : "";
      status = [label + (x.reply ? `: “${x.reply}”` : ""), status].filter(Boolean).join(" · ");
    }
    $("#review-status").textContent = status;
    $("#review-approve").textContent = t ? `✅ Approve (+${t.points} pts)` : "✅ Approve";
  }

  /** Get the photos/recordings of hand-ins waiting for this person from each partner's phone. */
  function fetchProofMedia(force, extra) {
    if (!native || !paired() || mediaFetch.busy) return;
    if (!force && mediaFetch.failed && Date.now() - mediaFetch.failedAt < 60000) return;
    let started = false, failed = false;
    for (const st of allRels()) {
      if (!st.partner) continue;
      const ids = withRel(st, () => C.proofMediaIds(C.proofToReview(state, state.deviceId))).concat(st === state ? extra || [] : []);
      if (!ids.length) continue;
      const missing = nativeJson("missingMedia", JSON.stringify(ids)) || [];
      if (!missing.length) continue;
      for (const id of missing) mediaFetch.gone.delete(id); // asking again: their phone may have it by now
      if (callNative("fetchMedia", st.partner.deviceId, JSON.stringify(missing))) started = true; else failed = true;
    }
    if (started) mediaFetch.busy = true;
    else if (failed) { mediaFetch.failed = true; mediaFetch.failedAt = Date.now(); }
    if (reviewingId) renderReview();
  }

  function reviewMediaIds() {
    return withRel(dialogRel("#review-dialog"), () => {
      const x = (state.submissions || []).find((s) => s.id === reviewingId);
      return x ? C.proofMediaIds([x]) : [];
    });
  }

  function onMediaReady(data) {
    mediaFetch.busy = false;
    if ($("#chat-dialog").open) setTimeout(() => { if ($("#chat-dialog").open) renderChat(false); }, 0);
    const missing = Array.isArray(data.missing) ? data.missing : [];
    // Their phone answered but has no such file: asking again won't help.
    if (data.ok) { for (const id of missing) mediaFetch.gone.add(id); for (const id of data.got || []) mediaFetch.gone.delete(id); }
    mediaFetch.failed = !data.ok || missing.length > 0;
    if (mediaFetch.failed) mediaFetch.failedAt = Date.now();
    if (reviewingId && $("#review-dialog").open) {
      renderReview();
      // Still looking at it: try again in a little while (the partner may just be opening the app).
      if (mediaFetch.failed && !(data.ok && missing.every((id) => mediaFetch.gone.has(id)))) setTimeout(() => { if (reviewingId && $("#review-dialog").open) withRel(dialogRel("#review-dialog"), () => fetchProofMedia(true, reviewMediaIds())); }, 15000);
    }
  }

  function answerProof(approve) {
    const x = (state.submissions || []).find((s) => s.id === reviewingId);
    if (!x) return;
    const res = C.reviewProof(state, x.id, approve, { reply: $("#review-reply").value }, ctx());
    if (!res.ok) { toast(res.errors[0].message); return; }
    $("#review-dialog").close();
    save(); renderAll();
    if (approve) { playSound(); toast(`✅ Approved: ${x.title}${res.points ? ` (+${res.points} pts for ${memberName(x.by)})` : ""}`); }
    else toast(`↩️ Sent back to ${memberName(x.by)}`);
  }

  $("#review-form").addEventListener("submit", (e) => { e.preventDefault(); answerProof(true); });
  $("#review-return").addEventListener("click", async () => {
    if (!$("#review-reply").value.trim() && !await ask("Send it back?", "They can hand it in again. A short message about what to change helps.", "Send back")) return;
    answerProof(false);
  });
  // "close" arrives a moment later: if the dialog was opened again meanwhile, keep what it shows.
  $("#review-dialog").addEventListener("close", () => { if (!$("#review-dialog").open) reviewingId = null; });
  $("#review-photos").addEventListener("click", (e) => {
    const b = e.target.closest("[data-view-photo]");
    if (!b) return;
    $("#photo-viewer-img").src = mediaUrl(b.dataset.viewPhoto);
    openDialog($("#photo-viewer"));
  });
  $("#photo-viewer").addEventListener("close", () => { $("#photo-viewer-img").removeAttribute("src"); });

  /**
   * Let go of proof files nothing needs any more (kept 30 days after they were checked). The files of every
   * relationship share one folder, so all of them count (2.24.3: only the open one did, and photos sent to the
   * other partners went after 6 h). Not after a load problem (the saved data is incomplete) or in the widget runner.
   */
  function pruneProofMedia() {
    if (!native || headless || startupNotice) return;
    const keep = C.proofKeepIdsAll(allRels().concat(book.solo ? [book.solo] : []), Date.now()).concat(draft ? draft.photos.concat(draft.audio ? [draft.audio] : []) : [])
      .concat(C.chatFileIds(allRels(), state.deviceId, Date.now()), chatFile ? [chatFile.id] : []);
    callNative("pruneMedia", JSON.stringify(keep));
  }

  // ------------------------------------------------------------ rewards

  const REWARD_EMOJI = ["🎁", "🦴", "🎀", "🐾", "🍦", "🍪", "🎬", "🎮", "🛁", "🌙", "🍕", "☕", "🌳", "🎵", "📚", "🧸"];
  $("#reward-emoji").innerHTML = REWARD_EMOJI.map((x) => `<option value="${x}">${x}</option>`).join("");
  let editingRewardId = null;

  function openRewardDialog(r) {
    editingRewardId = r ? r.id : null;
    clearErrors($("#reward-form"));
    relPicker($("#reward-form"), canManage, { editing: !!r });
    $("#reward-dialog-title").textContent = r ? "Edit reward" : `Add a reward${forWhom()}`;
    $("#save-reward").textContent = r ? "Save changes" : "Add reward";
    $("#reward-title").value = r ? r.title : "";
    $("#reward-emoji").value = r && REWARD_EMOJI.includes(r.emoji) ? r.emoji : "🎁";
    $("#reward-cost").value = r ? r.cost : 20;
    $("#reward-desc").value = r ? r.description : "";
    $("#reward-delete").hidden = !r;
    openDialog($("#reward-dialog"));
    $("#reward-title").focus();
  }
  relPickHooks["reward-form"] = () => { if (!editingRewardId) $("#reward-dialog-title").textContent = `Add a reward${forWhom()}`; };
  $("#add-reward-open").addEventListener("click", () => openRewardDialog(null));
  $("#reward-form").addEventListener("submit", (e) => {
    e.preventDefault(); clearErrors(e.currentTarget);
    const res = C.saveReward(state, editingRewardId, { title: $("#reward-title").value, emoji: $("#reward-emoji").value, cost: Number($("#reward-cost").value), description: $("#reward-desc").value }, ctx());
    if (!res.ok) return showErrors(res.errors, { title: ["#reward-title", "#err-reward-title"], cost: ["#reward-cost", "#err-reward-cost"], _: ["#reward-title", "#err-reward-title"] });
    toast(editingRewardId ? "Reward updated" : "Reward added 🎁");
    $("#reward-dialog").close(); save(); renderAll();
  });
  $("#reward-delete").addEventListener("click", async () => {
    const r = state.rewards.find((x) => x.id === editingRewardId);
    $("#reward-dialog").close();
    if (r && await ask("Remove this reward?", `"${r.title}" will be removed from the shelf. Past redemptions stay in the history.`, "Remove", { danger: true })) {
      C.deleteReward(state, r.id, ctx()); save(); renderAll(); toast("Reward removed");
    }
  });
  document.addEventListener("click", async (e) => {
    const ed = e.target.closest("[data-edit-reward]");
    if (ed) { const r = state.rewards.find((x) => x.id === ed.dataset.editReward && !x.deleted); if (r) openRewardDialog(r); return; }
    const rd = e.target.closest("[data-redeem]");
    if (!rd) return;
    const r = state.rewards.find((x) => x.id === rd.dataset.redeem && !x.deleted);
    if (!r) return;
    const how = await ask(`Redeem "${r.title}"?`, `This uses ${r.cost} of your points${many() ? ` with ${partnerNameOf(state)}` : ""}. Use it now, or save it for later and use it when you choose.`, "Use now", { extraLabel: "🎟️ Save for later" });
    if (!how) return;
    const later = how === "extra";
    const res = C.redeemReward(state, r.id, ctx(), { later });
    if (res.ok) {
      playSound("chime"); toast(later ? `Saved for later 🎟️ It's in Saved rewards.` : `Enjoy your treat! ${r.emoji}`); save(); renderAll();
      if (later) L.burstFrom($("#ticket-panel:not([hidden])") || rd, false); else L.unwrap(r.emoji, r.title);
    }
    else if (res.reason === "request") openRequestDialog("reward", r.id);
    else toast(res.reason === "insufficient" ? `${res.needed} more points to go` : "Reward not found");
  });

  // ------------------------------------------------------------ connect: check-ins and kind notes

  const COLOR_LABEL = { green: "Green", yellow: "Yellow", red: "Red" };
  const NEED_LABEL = { attention: "Attention", reassurance: "Reassurance", space: "Space", rest: "Rest", structure: "Structure", play: "Play", aftercare: "Aftercare", talk: "To talk" };
  const MOODS = [["0", "–", "No mood"], ["1", "😞", "Very low"], ["2", "😕", "Low"], ["3", "😐", "Okay"], ["4", "🙂", "Good"], ["5", "😄", "Great"]];
  $("#mood-picker").innerHTML = MOODS.map(([v, e, l]) => `<label class="avatar-option"><input type="radio" name="mood" value="${v}" aria-label="${l}"><span>${e}</span></label>`).join("");
  $("#needs-picker").innerHTML = C.NEEDS.map((n) => `<label class="chip-check"><input type="checkbox" value="${n}"><span>${NEED_LABEL[n]}</span></label>`).join("");

  function resetCheckinForm(color) {
    $$("#checkin-color input").forEach((r) => { r.checked = r.value === color; });
    $$("#mood-picker input").forEach((r) => { r.checked = r.value === "0"; });
    $$("#needs-picker input").forEach((c) => { c.checked = false; });
    $("#checkin-note").value = ""; $("#checkin-private").checked = false;
    $("#err-checkin-color").textContent = "";
  }
  resetCheckinForm(null);

  function checkinLine(c) {
    const mood = MOODS.find((m) => m[0] === String(c.mood));
    const bits = [];
    if (c.mood) bits.push(`<span title="${esc(mood[2])}">${mood[1]}</span>`);
    bits.push(...c.needs.map((n) => `<span class="chip-soft">${esc(NEED_LABEL[n])}</span>`));
    return `<span class="light-dot ${c.color}" aria-hidden="true"></span> <strong>${esc(COLOR_LABEL[c.color])}</strong> ${bits.join(" ")}${c.private ? ` <span class="chip-soft">Private</span>` : ""}${c.note ? `<span class="checkin-note">“${esc(c.note)}”</span>` : ""}`;
  }


  const COLOR_RANK = { green: 1, yellow: 2, red: 3 };
  function renderConnect() {
    const now = Date.now();
    relPicker($("#checkin-form"), null, { keep: true, all: "Everyone", allFirst: !focusRel() });
    const me = state.deviceId;
    const strip = (days) => days.map((d) => `<span class="day-dot ${d.color || "none"}" title="${esc(d.date.toLocaleDateString([], { month: "short", day: "numeric" }))}: ${d.color ? COLOR_LABEL[d.color] : "no check-in"}"></span>`).join("");
    const summary = (days) => days.map((d) => `${d.date.toLocaleDateString([], { weekday: "short" })} ${d.color || "none"}`).join(", ");
    const person = (id, last, days, rel) => `<article class="person"${rel !== undefined ? ` data-rel="${esc(rel)}" style="${pcStyle(id)}"` : ""}>
        <h4>${miniAvatar(id)}${esc(personName(id))}${id === me ? " (you)" : ""}</h4>
        <p class="person-last">${last ? `${checkinLine(last)} <span class="muted tiny">${esc(fmtWhen(last.at))}</span>` : `<span class="muted">No check-ins yet.</span>`}</p>
        <div class="day-strip" role="img" aria-label="Last 14 days: ${esc(summary(days))}">${strip(days)}</div>
      </article>`;
    // You: your check-ins go to everyone you picked, so each day shows the most serious one.
    const histories = eachRel(() => C.checkinHistory(state, me, now, 14));
    const myDays = histories[0].map((d, i) => {
      let color = null;
      for (const h of histories) { const c = h[i] && h[i].color; if (c && (!color || COLOR_RANK[c] > COLOR_RANK[color])) color = c; }
      return { date: d.date, color };
    });
    // Partners who checked in yellow or red come first.
    const theirs = eachShown(() => {
      if (!state.partner) return null;
      const id = state.partner.deviceId, last = C.latestCheckin(state, id), alert = C.partnerAlert(state, now);
      return { rank: alert ? (alert.color === "red" ? 0 : 1) : 2, at: last ? last.at : 0, html: person(id, last, C.checkinHistory(state, id, now, 14), relOf(state)) };
    }).filter(Boolean).sort((a, b) => a.rank - b.rank || b.at - a.at);
    // Many partners: the ones who need care and a few more, then "Show all".
    const cut = !checkinAll && theirs.length > 5 ? Math.max(4, theirs.filter((x) => x.rank < 2).length) : theirs.length;
    $("#checkin-people").innerHTML = [person(me, latestOwnCheckin(), myDays)].concat(theirs.slice(0, cut).map((x) => x.html)).join("")
      + (theirs.length > 5 ? `<button type="button" class="link-button people-more" data-checkin-all>${checkinAll ? "Show fewer" : `Show all ${theirs.length}`}</button>` : "");
    // Check-ins: yours sent to several partners are one entry (the copies share an id).
    const seen = new Map();
    $("#checkins-keep").value = state.settings.checkinsKeep || "forever";
    eachShown(() => C.recentCheckins(state, now).forEach((c) => {
      const key = c.by === me ? "me:" + c.id : relOf(state) + ":" + c.id;
      const e = seen.get(key) || { c, rels: [], st: state };
      e.rels.push(state);
      seen.set(key, e);
    }));
    const recent = Array.from(seen.values()).sort((a, b) => b.c.at - a.c.at).slice(0, 300);
    $("#checkin-list").innerHTML = recent.length ? recent.map(({ c, rels, st }) => withRel(st, () => {
      const to = multi() && c.by === me ? ` <span class="rel-chip">to ${esc(rels.length > 3 ? `${rels.length} people` : andList(rels.map(partnerNameOf)))}</span>` : "";
      return tagRel(`<li><span>${esc(personName(c.by))}: ${checkinLine(c)}${to}</span><span class="muted">${esc(fmtWhen(c.at))}${c.by === me ? ` <button class="task-action delete" data-delete-checkin="${esc(c.id)}" aria-label="Remove this check-in">×</button>` : ""}</span></li>`);
    })).join("")
      : `<li class="muted">${(state.settings.checkinsKeep || "forever") === "forever" ? "Check-ins show up here." : "No check-ins from that time."}</li>`;
    renderLetters();
    renderChats();
  }

  let checkinAll = false;
  $("#checkin-people").addEventListener("click", (e) => { if (e.target.closest("[data-checkin-all]")) { checkinAll = !checkinAll; renderConnect(); } });
  /** A check-in went to these relationships: save, and tell those partners right away. */
  function afterCheckin(res, rels) {
    const ids = rels.filter((st) => st.partner).map(relOf);
    ids.forEach((id) => dirty.add(id));
    save(); renderAll(); fillSettingsForm();
    if (ids.length && syncStatus.paired) startSync(true, ids);
    if (res.checkin.color === "red") toast((res.paused ? "Red: everything is paused for you." : "Red noted. You're already paused.") + (res.setAside ? " Open consequences are set aside." : "") + " Take the time you need 🌙");
    else toast(res.checkin.private ? "Check-in saved privately" : "Thanks for checking in 🐾");
  }

  document.addEventListener("click", (e) => {
    const q = e.target.closest("[data-quick]");
    if (!q) return;
    const color = q.dataset.quick;
    if (color === "red") {
      // A stop signal must never be more than one tap away: no dialog, no questions. It reaches every partner.
      const res = addCheckinTo(allRels(), { color: "red" });
      if (res.ok) afterCheckin(res, allRels());
      return;
    }
    resetCheckinForm(color);
    selectTab("connect");
    $("#checkin-form").scrollIntoView({ block: "start" });
    $("#checkin-note").focus();
  });

  /** The same check-in in each of these relationships (one id, so it shows once). */
  function addCheckinTo(rels, input) {
    let first = null;
    for (const st of rels) {
      const res = withRel(st, () => C.addCheckin(state, input, ctx()));
      if (!res.ok) return res;
      if (first) res.checkin.id = first.checkin.id; else first = res;
    }
    return first || { ok: false, errors: [{ message: "Nobody to check in with." }] };
  }

  $("#checkin-form").addEventListener("submit", (e) => {
    e.preventDefault();
    const color = ($("#checkin-color input:checked") || {}).value;
    const rels = relTargets(e.currentTarget);
    const res = addCheckinTo(rels, {
      color, mood: Number(($("#mood-picker input:checked") || { value: 0 }).value),
      needs: $$("#needs-picker input:checked").map((c) => c.value),
      note: $("#checkin-note").value, private: $("#checkin-private").checked
    });
    if (!res.ok) { $("#err-checkin-color").textContent = res.errors[0].message; $("#checkin-color input").focus(); return; }
    resetCheckinForm(null);
    afterCheckin(res, rels);
  });

  // ------------------------------------------------------------ messages (2.9)
  // Kind notes became a messenger: a list of chats on Check-in (one per partner, and group chats), each opening a
  // full-screen conversation with bubbles, reactions, replies, "Seen", unsend, and in one-to-one chats a click or
  // bonus points with a message. The rules are in core.js (sendChatMessage, reactTo, relayGroups…).

  let chatKey = "";       // the open chat ("p:<partner>" or "g:<group>")
  // Pictures and voice messages (2.25.0): the one waiting to be sent, a recording in progress, and which screen the
  // microphone records for (the recorder is shared with proof hand-ins).
  let chatFile = null;    // { id, kind, ms? }
  let chatRec = null;     // { started, timer }
  let recTarget = "proof";
  const mediaCache = new Map();  // id -> data: URL (re-reading a GIF on every redraw is slow)
  const chatAsked = new Map();   // "peer|id" -> when this phone last asked for a missing file
  let chatWants = new Map();     // peer -> [ids] found missing while drawing
  let replyTo = null;     // { id, name, text } while replying
  let msgFor = null;      // the message the options sheet is for
  function myId() { return state.deviceId; }
  // Notes from before this phone had messages (2.9) count as read, or an update would greet you with "9+ unread".
  function chatSince() {
    let t = Number(storageGet("pup_chat_since"));
    if (!t) { t = Date.now(); storageSet("pup_chat_since", String(t)); }
    return t;
  }
  function chats() { return C.chatList(allRels(), myId(), Date.now(), chatSince()); }
  function chatEntry(key) { return chats().find((c) => c.key === key) || null; }

  /** The chats shown: all, or with one person focused, theirs and the groups they're in. */
  function chatsShown() {
    const rels = allRels(), list = chats(), f = focusRel();
    if (!f) return list;
    return list.filter((c) => (c.kind === "pair" ? c.partner === f.partner.deviceId : C.chatHome(rels, c.key, myId()).all.includes(f)));
  }
  function totalUnread() { return chats().reduce((s, c) => s + c.unread, 0); }

  function shortTime(ms) {
    const d = new Date(ms), now = new Date();
    if (d.toDateString() === now.toDateString()) return d.toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
    const y = new Date(now); y.setDate(y.getDate() - 1);
    if (d.toDateString() === y.toDateString()) return "Yesterday";
    return d.toLocaleDateString([], { month: "short", day: "numeric" });
  }
  function dayLabel(ms) {
    const d = new Date(ms), now = new Date(), y = new Date(now); y.setDate(y.getDate() - 1);
    if (d.toDateString() === now.toDateString()) return "Today";
    if (d.toDateString() === y.toDateString()) return "Yesterday";
    return d.toLocaleDateString([], { weekday: "long", month: "short", day: "numeric" });
  }
  function chatFace(c) {
    if (c.kind === "group") return `<span class="group-face" aria-hidden="true">👥</span>`;
    const st = book.rels[c.partner];
    return st ? withRel(st, () => miniAvatar(c.partner)) : "";
  }
  function previewOf(c) {
    if (c.status === "invited") return "Invited you to a group chat";
    const n = c.last;
    if (!n) return c.status === "hub" && !C.chatHome(allRels(), c.key, myId()).states.length ? "Waiting for people to join" : "Say hello 👋";
    const who = n.by === myId() ? "You: " : c.kind === "group" ? `${n.name || "Someone"}: ` : "";
    return who + (n.text || "🔔 Click");
  }

  function renderChats() {
    $("#notes-keep").value = state.settings.notesKeep || "forever";
    $("#group-new").hidden = book.order.length < 2;
    const list = chatsShown();
    $("#chat-list").innerHTML = list.length ? list.map((c) => `<li><button type="button" class="chat-row-item${c.unread ? " unread" : ""}" data-chat="${esc(c.key)}"${c.kind === "pair" ? ` style="${pcStyle(c.partner)}"` : ""}>${chatFace(c)}<span class="chat-row-main"><strong>${esc(c.name)}</strong><span class="chat-preview">${esc(previewOf(c))}</span></span><span class="chat-row-side">${c.last ? esc(shortTime(c.last.at)) : ""}${c.unread ? `<span class="chat-count" aria-label="${c.unread} unread">${c.unread > 9 ? "9+" : c.unread}</span>` : ""}</span></button></li>`).join("")
      : `<li class="chat-empty">Pair with someone to start chatting.</li>`;
  }
  $("#chat-list").addEventListener("click", (e) => { const b = e.target.closest("[data-chat]"); if (b) openChat(b.dataset.chat); });

  function openChat(key) {
    if (!C.chatHome(allRels(), key, myId())) return;
    if (chatKey !== key) { replyTo = null; $("#chat-text").value = ""; fitChatText(); dropChatFile(); }
    chatKey = key;
    showExtras(false);
    $("#err-chat").textContent = "";
    if (!$("#chat-dialog").open) openDialog($("#chat-dialog"));
    renderChat(true);
  }
  $("#chat-dialog").addEventListener("close", () => {
    if ($("#chat-dialog").open) return;
    if (chatRec) callNative("cancelRecording");
    dropChatFile(); showAttach(false); callNative("chatTyping", false);
    chatKey = ""; replyTo = null; renderChats(); renderNavBadges();
  });

  /** A one-to-one chat's relationship (for clicks and points), or null in a group. */
  function chatRel() { const h = C.chatHome(allRels(), chatKey, myId()); return h && h.kind === "pair" ? h.states[0] : null; }

  function renderChat(toEnd) {
    const rels = allRels(), mine = myId(), now = Date.now();
    const home = C.chatHome(rels, chatKey, mine), entry = chatEntry(chatKey);
    if (!home || !entry) { if ($("#chat-dialog").open) $("#chat-dialog").close(); return; }
    const group = home.kind === "group", invited = entry.status === "invited";
    $("#chat-title").textContent = entry.name;
    $("#chat-face").innerHTML = chatFace(entry);
    const people = group ? C.groupPeople(rels, home.id, mine) : [];
    if (group) {
      const joined = people.filter((p) => p.status !== "invited");
      const waiting = people.filter((p) => p.status === "invited").length;
      $("#chat-sub").textContent = invited ? "Group chat" : andList(joined.map((p) => p.name)) + (waiting ? ` · ${waiting} invited` : "");
    } else $("#chat-sub").textContent = withRel(home.states[0], () => roleTag(state));
    $("#chat-more").hidden = !group || invited;
    // Pack board (2.10): the hub can always look (and switch it on); members once it's on.
    const board = group && !invited ? C.packBoard(rels, home.id, mine, now) : null;
    $("#chat-board").hidden = !board || !(board.hub || board.on);
    const hubName = group ? ((home.group.members.find((m) => m.id === home.group.hub) || {}).name || "Your partner") : "";
    $("#chat-board-ask").hidden = !(board && !board.hub && board.on && board.mine === "");
    $("#chat-board-ask").textContent = `🏆 ${hubName} started a leaderboard for this group. Tap to see it.`;
    if ($("#board-dialog").open) renderBoard();
    $("#chat-more").setAttribute("aria-label", home.hub ? "Change the group" : "Leave the group");
    $("#chat-invite").hidden = !invited;
    if (invited) {
      const hub = home.group.members.find((m) => m.id === home.group.hub);
      $("#chat-invite-text").textContent = `${hub ? hub.name : "Your partner"} invited you to “${entry.name}”. If you join, the others there see your name and your messages. You can leave any time.`;
    }
    $("#chat-form").hidden = invited;
    const plus = chatRel() ? withRel(chatRel(), () => !(iAmPup() && R().mode === "owner-pup")) : false;
    $("#chat-plus").hidden = !plus;
    if (!plus) showExtras(false);
    syncChatExtras();
    renderReplyBar();
    renderAttach();

    const log = $("#chat-log");
    const nearEnd = log.scrollHeight - log.scrollTop - log.clientHeight < 80;
    const msgs = invited ? [] : C.chatMessages(rels, chatKey, mine, now);
    const items = invited ? { reactions: [] } : C.chatItems(rels, chatKey, mine);
    const reacts = new Map();
    for (const r of items.reactions) if (r.emoji) { if (!reacts.has(r.note)) reacts.set(r.note, []); reacts.get(r.note).push(r); }
    const nameOf = (n) => (n.by === mine ? "You" : group ? n.name || "Someone" : memberNameIn(home.states[0] || home.all[0], n.by));
    let html = "", lastDay = "";
    msgs.forEach((n, i) => {
      const prev = msgs[i - 1], next = msgs[i + 1];
      const day = new Date(n.at).toDateString();
      if (day !== lastDay) { html += `<li class="chat-day">${esc(dayLabel(n.at))}</li>`; lastDay = day; }
      const same = (a, b) => a && b && a.by === b.by && Math.abs(b.at - a.at) < 5 * 60000 && new Date(a.at).toDateString() === new Date(b.at).toDateString();
      const cont = same(prev, n), endOfRun = !same(n, next), mineMsg = n.by === mine;
      const quote = n.reply ? `<span class="quote"><b>${esc(n.reply.name || "")}</b>${esc(n.reply.text)}</span>` : "";
      const extras = (n.clicks ? `<span>🔔${n.clicks > 1 ? ` ×${n.clicks}` : ""}</span>` : "") + (n.points ? `<span>+${n.points} pts</span>` : "");
      const rs = reacts.get(n.id) || [];
      const byEmoji = new Map();
      for (const r of rs) { if (!byEmoji.has(r.emoji)) byEmoji.set(r.emoji, []); byEmoji.get(r.emoji).push(r); }
      const chips = Array.from(byEmoji, ([emoji, list]) => {
        const meToo = list.some((r) => r.by === mine), names = list.map((r) => (r.by === mine ? "You" : r.name || memberNameIn(home.states[0] || home.all[0], r.by)));
        return `<button type="button" class="${meToo ? "me" : ""}" data-react="${esc(emoji)}" data-react-msg="${esc(n.id)}" aria-label="${esc(emoji)} from ${esc(andList(names))}" title="${esc(andList(names))}">${esc(emoji)}${list.length > 1 ? ` ${list.length}` : ""}</button>`;
      }).join("");
      const style = group && !mineMsg ? ` style="${pcStyle(n.by)}"` : "";
      const media = n.file ? `<div class="msg-media">${chatMediaHtml(n, home, mine)}</div>` : "";
      html += `<li class="msg ${mineMsg ? "mine" : "theirs"}${cont ? " cont" : ""}"${style}>`
        + (group && !mineMsg && !cont ? `<span class="msg-name">${esc(nameOf(n))}</span>` : "")
        + media
        + `<button type="button" class="bubble${n.file && n.fileOnly ? " file-label" : ""}" data-msg="${esc(n.id)}" aria-label="${esc(nameOf(n))}: ${esc(n.text || "Click")}. Tap for options">${quote}${esc(n.text || "🔔 Click!")}${extras ? `<span class="extras">${extras}</span>` : ""}</button>`
        + (chips ? `<span class="msg-reactions">${chips}</span>` : "")
        + (endOfRun ? `<span class="msg-time">${esc(new Date(n.at).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" }))}</span>` : "")
        + `</li>`;
    });
    const seen = invited ? [] : C.seenBy(rels, chatKey, mine, now);
    if (seen.length) html += `<li class="msg-seen">✓ Seen${group ? ` by ${esc(andList(seen.map((id) => (people.find((p) => p.id === id) || {}).name || "someone")))}` : ""}</li>`;
    if (!msgs.length && !invited) html += `<li class="chat-sys">${group && home.hub && !home.states.length ? "Waiting for people to join. You can write once someone says yes." : "No messages yet. Say hello 👋"}</li>`;
    // Keep pictures and voice messages that are already there (a redraw would stop one that's playing).
    const had = new Map();
    log.querySelectorAll("[data-media-key]").forEach((el) => had.set(el.dataset.mediaKey, el));
    log.innerHTML = html;
    log.querySelectorAll("[data-media-key]").forEach((el) => { const old = had.get(el.dataset.mediaKey); if (old && old.tagName === el.tagName) el.replaceWith(old); });
    askForChatFiles();
    if (toEnd || nearEnd) {
      log.scrollTop = log.scrollHeight;
      // A picture gets its height when it has loaded: stay at the end then too.
      log.querySelectorAll("img").forEach((im) => { if (!im.complete) im.addEventListener("load", () => { log.scrollTop = log.scrollHeight; }, { once: true }); });
    }
    if (!invited && document.visibilityState === "visible") {
      const changed = C.markChatSeen(rels, chatKey, ctx());
      if (changed.length) { changed.forEach((st) => dirty.add(relOf(st))); save({ noSync: true }); renderNavBadges(); renderChats(); }
    }
  }
  /** A name as one relationship knows it ("You" for this phone). */
  function memberNameIn(st, id) { return st ? withRel(st, () => memberName(id)) : "Partner"; }

  // ------------------------------------------------------------ pictures and voice in chats (2.25.0)

  function cachedMedia(id) {
    if (mediaCache.has(id)) return mediaCache.get(id);
    const url = mediaUrl(id);
    if (url) { mediaCache.set(id, url); if (mediaCache.size > 40) mediaCache.delete(mediaCache.keys().next().value); }
    return url;
  }

  /** The relationship a message came through (in a group, the hub's, or the member's on the hub's phone). */
  function noteRel(home, n) { return home.all.find((st) => (st.notes || []).some((x) => x.id === n.id)) || home.all[0]; }

  function chatMediaHtml(n, home, mine) {
    const st = noteRel(home, n), label = C.fileLabel(n.file);
    if (n.by !== mine && st && !C.takesMediaFrom(st)) return `<span class="msg-file-wait">${esc(label)}: not shown, you've turned these off for ${esc(partnerNameOf(st))}</span>`;
    const url = native ? cachedMedia(n.file.id) : "";
    if (!url) {
      const gone = mediaFetch.gone.has(n.file.id);
      if (n.by !== mine && st && st.partner && !gone) { const p = st.partner.deviceId; chatWants.set(p, (chatWants.get(p) || []).concat(n.file.id)); }
      const why = !native ? "open the app on your phone to see it" : n.by === mine || gone ? "not on this phone any more" : "getting it…";
      return `<span class="msg-file-wait" data-media-key="w:${esc(n.file.id)}">${esc(label)} · ${esc(why)}</span>`;
    }
    if (n.file.kind === "voice") return `<audio class="msg-voice" controls preload="metadata" src="${esc(url)}" data-media-key="${esc(n.file.id)}" aria-label="Voice message"></audio>`;
    return `<button type="button" class="msg-img" data-view-img="${esc(n.file.id)}" data-media-key="${esc(n.file.id)}" aria-label="${esc(label)}. Tap to see it bigger"><img src="${esc(url)}" alt=""></button>`;
  }

  /** Ask the phone each missing file came through for it (at most once a minute per file). */
  function askForChatFiles() {
    const wants = chatWants;
    chatWants = new Map();
    if (!native) return;
    const now = Date.now();
    for (const [peer, ids] of wants) {
      const fresh = Array.from(new Set(ids)).filter((id) => now - (chatAsked.get(peer + "|" + id) || 0) > 60000);
      if (!fresh.length) continue;
      fresh.forEach((id) => chatAsked.set(peer + "|" + id, now));
      callNative("fetchMedia", peer, JSON.stringify(fresh.slice(0, 30)));
    }
  }

  /**
   * Send the files of chat messages on to the partners who should have them: mine to everyone I wrote to, and as a
   * group's hub, members' files to the other members. Through the relay (kept there until their phone collects it),
   * once each; fetching stays as the fallback. Not to a partner who turned them off.
   */
  function queueChatFiles() { if (native && !headless) { clearTimeout(window.__pupChatFiles); window.__pupChatFiles = setTimeout(sendChatFiles, 800); } }
  function sendChatFiles() {
    let sent;
    try { sent = new Set(JSON.parse(storageGet("pup_chat_files_sent") || "[]")); } catch (e) { sent = new Set(); }
    const rels = allRels(), now = Date.now(), want = new Map(), hubOf = new Map();
    const iAmHub = (gid) => { if (!hubOf.has(gid)) { const h = C.chatHome(rels, "g:" + gid, myId()); hubOf.set(gid, !!(h && h.hub)); } return hubOf.get(gid); };
    for (const st of rels) {
      if (!st.partner || !C.partnerTakesMedia(st)) continue;
      const p = st.partner.deviceId;
      for (const n of st.notes || []) {
        if (!n.file || n.deleted || n.by === p || now - n.at > 7 * 86400000 || sent.has(p + "|" + n.file.id)) continue;
        if (n.by !== st.deviceId && !(n.chat && iAmHub(n.chat))) continue;
        if (!want.has(p)) want.set(p, []);
        want.get(p).push(n.file.id);
      }
    }
    let changed = false;
    for (const [p, ids] of want) {
      const missing = new Set(nativeJson("missingMedia", JSON.stringify(ids)) || []);
      const have = ids.filter((id) => !missing.has(id));
      if (have.length && callNative("sendProofFiles", p, JSON.stringify(have))) { have.forEach((id) => sent.add(p + "|" + id)); changed = true; }
    }
    if (changed) storageSet("pup_chat_files_sent", JSON.stringify(Array.from(sent).slice(-600)));
  }

  function showAttach(on) {
    $("#chat-attach").hidden = !on;
    $("#chat-clip").setAttribute("aria-expanded", on ? "true" : "false");
  }
  $("#chat-clip").addEventListener("click", () => { showAttach($("#chat-attach").hidden); renderAttach(); });

  function renderAttach() {
    const st = chatRel();
    const takes = st ? withRel(st, () => C.partnerTakesMedia(state)) : true;
    for (const b of ["#chat-camera", "#chat-gallery", "#chat-voice"]) $(b).disabled = !native || !takes || !!chatRec || recording !== null;
    $("#chat-attach-note").textContent = !native ? "Pictures and voice messages work in the app on a phone."
      : !takes ? `${partnerNameOf(st)} has turned off pictures and voice messages from you.`
      : "GIFs and stickers: use your keyboard's GIF or sticker button while typing.";
    $("#chat-take-box").hidden = !st;
    if (st) { $("#chat-take").checked = C.takesMediaFrom(st); $("#chat-take-text").textContent = `Let ${partnerNameOf(st)} send me pictures and voice messages`; }
    renderChatFile();
  }

  function renderChatFile() {
    const box = $("#chat-file");
    if (chatRec) {
      box.hidden = false;
      box.innerHTML = `<div class="rec-live"><span class="rec-dot" aria-hidden="true"></span><span id="chat-rec-time">Recording ${fmtSecs((Date.now() - chatRec.started) / 1000)} / ${fmtSecs(MAX_REC_MS / 1000)}</span></div>
        <button type="button" class="primary small" id="chat-rec-stop">⏹ Stop</button><button type="button" class="secondary small" id="chat-rec-cancel">Cancel</button>`;
      return;
    }
    if (!chatFile) { box.hidden = true; box.innerHTML = ""; return; }
    const url = cachedMedia(chatFile.id), label = C.fileLabel(chatFile);
    box.hidden = false;
    box.innerHTML = (chatFile.kind === "voice" ? `<audio controls preload="metadata" src="${esc(url)}" aria-label="Your voice message"></audio>`
      : `<img src="${esc(url)}" alt="${esc(label)}"><span class="grow muted tiny">${esc(label)}: add words if you like, then send.</span>`)
      + `<button type="button" class="icon-button" id="chat-file-drop" aria-label="Don't send it">✕</button>`;
  }

  /** Throw away a picture or recording that wasn't sent. */
  function dropChatFile() {
    if (chatFile) callNative("deleteMedia", JSON.stringify([chatFile.id]));
    chatFile = null;
    renderChatFile();
  }

  function setChatFile(f) {
    if (chatFile && chatFile.id !== f.id) callNative("deleteMedia", JSON.stringify([chatFile.id]));
    chatFile = f;
    showAttach(false);
    renderChatFile();
    $("#err-chat").textContent = "";
  }

  /** A picture is allowed in this chat now (else says why). */
  function chatTakesFiles() {
    if (!$("#chat-dialog").open || !chatKey) return "Pictures, GIFs and stickers can be sent in a chat.";
    const st = chatRel();
    if (st && !withRel(st, () => C.partnerTakesMedia(state))) return `${partnerNameOf(st)} has turned off pictures and voice messages from you.`;
    return "";
  }

  function onChatImage(data) {
    if (!data.ok) { if (data.error) toast(String(data.error).slice(0, 140)); return; }
    const id = String(data.id || "");
    const why = chatTakesFiles();
    if (why) { callNative("deleteMedia", JSON.stringify([id])); toast(why); return; }
    setChatFile({ id, kind: ["photo", "gif", "sticker"].includes(data.kind) ? data.kind : "photo" });
  }

  function onChatRecording(data) {
    if (data.state === "started") {
      if (!$("#chat-dialog").open) { callNative("cancelRecording"); return; }
      if (chatRec) clearInterval(chatRec.timer);
      chatRec = { started: Date.now(), timer: setInterval(() => {
        const el = $("#chat-rec-time");
        if (el && chatRec) el.textContent = `Recording ${fmtSecs((Date.now() - chatRec.started) / 1000)} / ${fmtSecs(MAX_REC_MS / 1000)}`;
      }, 500) };
    } else {
      if (chatRec) clearInterval(chatRec.timer);
      chatRec = null;
      if (data.error) toast(String(data.error).slice(0, 140));
    }
    if ($("#chat-dialog").open) renderAttach();
  }

  function onChatAudio(data) {
    recTarget = "proof";
    if (chatRec) clearInterval(chatRec.timer);
    chatRec = null;
    if (!data.ok) { if (data.error) toast(String(data.error)); if ($("#chat-dialog").open) renderAttach(); return; }
    const id = String(data.id || "");
    const why = chatTakesFiles();
    if (why) { callNative("deleteMedia", JSON.stringify([id])); toast(why); return; }
    setChatFile({ id, kind: "voice", ms: Math.max(0, Math.min(180000, Math.round(Number(data.ms) || 0))) });
    renderAttach();
  }

  $("#chat-camera").addEventListener("click", () => callNative("takeChatPhoto", "camera"));
  $("#chat-gallery").addEventListener("click", () => callNative("takeChatPhoto", "gallery"));
  $("#chat-voice").addEventListener("click", () => { if (chatRec || recording) return; recTarget = "chat"; callNative("startRecording"); });
  $("#chat-file").addEventListener("click", (e) => {
    if (e.target.closest("#chat-rec-stop")) callNative("stopRecording");
    else if (e.target.closest("#chat-rec-cancel")) callNative("cancelRecording");
    else if (e.target.closest("#chat-file-drop")) dropChatFile();
  });
  $("#chat-take").addEventListener("change", () => {
    const st = chatRel();
    if (!st) return;
    const on = $("#chat-take").checked;
    C.setTakeMedia(allRels(), st.partner.deviceId, on, ctx());
    chatChanged(allRels().filter((x) => x.partner));
    toast(on ? `${partnerNameOf(st)} can send you pictures and voice messages` : `Pictures and voice messages from ${partnerNameOf(st)} are off. Their words still come.`);
    renderChat(false);
  });
  // The keyboard may offer GIFs and stickers only while this box is being typed in.
  $("#chat-text").addEventListener("focus", () => callNative("chatTyping", true));
  $("#chat-text").addEventListener("blur", () => callNative("chatTyping", false));

  function showExtras(on) {
    $("#chat-extras").hidden = !on;
    $("#chat-plus").setAttribute("aria-expanded", on ? "true" : "false");
    if (!on) { $("#chat-click").checked = false; $("#chat-points").value = "0"; }
  }
  $("#chat-plus").addEventListener("click", () => { showExtras($("#chat-extras").hidden); syncChatExtras(); });
  /** Click and points, as the one-to-one relationship allows them (like the old note form). */
  function syncChatExtras() {
    const st = chatRel();
    if (!st) return;
    withRel(st, () => {
      $("#chat-points-box").hidden = iAmPup();
      const why = C.canClick(state);
      $("#chat-click-box").hidden = R().mode === "owner-pup" && !iAmOwner();
      $("#chat-click").disabled = !!why;
      if (why) $("#chat-click").checked = false;
      $("#chat-click-why").textContent = why || "";
      $("#chat-click-why").hidden = !why || $("#chat-click-box").hidden;
    });
  }

  function renderReplyBar() {
    $("#chat-reply").hidden = !replyTo;
    if (replyTo) $("#chat-reply-text").textContent = `↩️ ${replyTo.name}: ${replyTo.text}`;
  }
  $("#chat-reply-cancel").addEventListener("click", () => { replyTo = null; renderReplyBar(); $("#chat-text").focus(); });

  function fitChatText() { const t = $("#chat-text"); t.style.height = "auto"; t.style.height = Math.min(120, t.scrollHeight + 2) + "px"; }
  $("#chat-text").addEventListener("input", fitChatText);

  /** Something changed in these relationships: save, and send it right away (a conversation shouldn't wait). */
  function chatChanged(changed) {
    const ids = changed.map(relOf).filter(Boolean);
    ids.forEach((id) => dirty.add(id));
    save({ noSync: true });
    syncSoon(ids);
  }

  $("#chat-form").addEventListener("submit", (e) => {
    e.preventDefault();
    const st = chatRel(), extras = !!st && !$("#chat-extras").hidden;
    const withClick = extras && !$("#chat-click-box").hidden && !$("#chat-click").disabled && $("#chat-click").checked;
    const points = extras && !$("#chat-points-box").hidden ? $("#chat-points").value : 0;
    if (chatRec) { $("#err-chat").textContent = "Stop the recording first."; return; }
    const res = C.sendChatMessage(allRels(), chatKey, { text: $("#chat-text").value, reply: replyTo, points, clicks: withClick ? 1 : 0, file: chatFile || undefined }, ctx());
    if (!res.ok) { $("#err-chat").textContent = res.errors[0].message; return; }
    if (chatFile) { chatFile = null; renderChatFile(); queueChatFiles(); }
    $("#err-chat").textContent = "";
    $("#chat-text").value = ""; fitChatText(); replyTo = null; showExtras(false);
    if (withClick && state.settings.sound !== "off") playSound("clicker");
    if (res.note.points && st) {
      const total = withRel(st, () => C.summary(state, Date.now(), res.note.to).balance);
      toast(`+${res.note.points} pts sent · ${partnerNameOf(st)} has ${total} now`);
    }
    chatChanged(res.changed);
    renderChat(true);
  });

  // The options sheet: react, reply, unsend, remove from this phone.
  function openMsgOptions(id) {
    const n = C.chatMessages(allRels(), chatKey, myId(), Date.now()).find((x) => x.id === id);
    if (!n) return;
    msgFor = n;
    const mineMsg = n.by === myId();
    const my = C.chatItems(allRels(), chatKey, myId()).reactions.find((r) => r.note === id && r.by === myId() && r.emoji);
    $("#msg-quote").textContent = n.text || "🔔 Click!";
    $("#msg-reacts").innerHTML = C.REACTIONS.map((x) => `<button type="button" data-pick-react="${esc(x)}" class="${my && my.emoji === x ? "me" : ""}" aria-label="React ${esc(x)}" aria-pressed="${my && my.emoji === x ? "true" : "false"}">${esc(x)}</button>`).join("");
    $("#msg-unsend").hidden = !mineMsg;
    openDialog($("#msg-dialog"));
  }
  function react(noteId, emoji) {
    const res = C.reactTo(allRels(), chatKey, noteId, emoji, ctx());
    if (res.ok) { chatChanged(res.changed); renderChat(false); }
  }
  $("#chat-log").addEventListener("click", (e) => {
    const im = e.target.closest("[data-view-img]");
    if (im) { $("#photo-viewer-img").src = cachedMedia(im.dataset.viewImg); openDialog($("#photo-viewer")); return; }
    const chip = e.target.closest("[data-react]");
    if (chip) { react(chip.dataset.reactMsg, chip.dataset.react); return; }
    const b = e.target.closest("[data-msg]");
    if (b) openMsgOptions(b.dataset.msg);
  });
  $("#msg-reacts").addEventListener("click", (e) => {
    const b = e.target.closest("[data-pick-react]");
    if (!b || !msgFor) return;
    $("#msg-dialog").close();
    react(msgFor.id, b.dataset.pickReact);
  });
  $("#msg-reply").addEventListener("click", () => {
    if (!msgFor) return;
    const n = msgFor;
    replyTo = { id: n.id, name: n.by === myId() ? (state.profile.name || "You") : n.name || memberNameIn(chatRel(), n.by), text: (n.text || "🔔 Click!").slice(0, 80) };
    $("#msg-dialog").close();
    renderReplyBar();
    $("#chat-text").focus();
  });
  $("#msg-unsend").addEventListener("click", async () => {
    if (!msgFor) return;
    const id = msgFor.id;
    $("#msg-dialog").close();
    if (!await ask("Unsend this message?", "It's removed from everyone's chat at the next sync. Bonus points it gave are kept.", "Unsend", { danger: true })) return;
    const res = C.unsendMessage(allRels(), chatKey, id, ctx());
    if (res.ok) { chatChanged(res.changed); renderChat(false); }
  });
  $("#msg-hide").addEventListener("click", () => {
    if (!msgFor) return;
    const id = msgFor.id;
    $("#msg-dialog").close();
    let gone = false;
    for (const st of allRels()) if (C.hideNote(st, id).ok) gone = true;
    if (gone) { save({ noSync: true }); renderChat(false); renderChats(); toast("Removed from this phone"); }
  });

  // Invitations, leaving, and the hub's group settings.
  function answerInvite(status) {
    const home = C.chatHome(allRels(), chatKey, myId());
    if (!home || home.kind !== "group") return;
    const res = C.answerGroup(allRels(), home.id, status, ctx());
    if (!res.ok) return;
    chatChanged(res.changed);
    if (status === "joined") { toast("You joined 👋"); renderChat(true); }
    else { $("#chat-dialog").close(); toast(status === "left" ? "You left the group" : "Invitation declined"); }
  }
  $("#chat-join").addEventListener("click", () => answerInvite("joined"));
  $("#chat-decline").addEventListener("click", () => answerInvite("declined"));
  $("#chat-more").addEventListener("click", async () => {
    const home = C.chatHome(allRels(), chatKey, myId());
    if (!home || home.kind !== "group") return;
    if (home.hub) { openGroupDialog(home.id); return; }
    if (await ask("Leave this group?", "You stop getting its messages, and the others see that you left.", "Leave", { danger: true })) answerInvite("left");
  });

  // The pack board (2.10): who's doing best this week, for those who chose to join it.
  function renderBoard() {
    const home = C.chatHome(allRels(), chatKey, myId());
    const b = home && home.kind === "group" ? C.packBoard(allRels(), home.id, myId(), Date.now()) : null;
    if (!b) { $("#board-dialog").close(); return; }
    $("#board-group").textContent = home.group.name.toUpperCase();
    const monday = new Date(C.weekStart(Date.now()));
    $("#board-week").textContent = `This week, since ${monday.toLocaleDateString([], { weekday: "long", month: "short", day: "numeric" })}. Starts fresh every Monday.`;
    $("#board-switch-box").hidden = !b.hub;
    $("#board-switch").checked = b.on;
    $("#board-switch").disabled = b.hub && !b.allowed && !b.on;
    const people = C.groupPeople(allRels(), home.id, myId());
    const nameOf = (id) => (people.find((p) => p.id === id) || {}).name || "someone";
    let explain = "";
    if (b.hub && !b.allowed) explain = "A leaderboard is only for a group of people you lead.";
    else if (b.hub) explain = b.on ? "Each person decides whether to join it and can leave any time. Only those who join see it, and they only see the others who joined. The numbers come from your phone, so nobody can change their own."
      : "Turn it on to let the people in this group compare their points, tasks and streaks this week. Each of them decides whether to join.";
    else if (b.mine !== "in") explain = "Compare points, tasks and streaks this week with the others who join. They see your numbers too. Nobody sees anything unless they join, and you can leave any time.";
    $("#board-explain").textContent = explain;
    $("#board-explain").hidden = !explain;
    const medal = ["", "🥇", "🥈", "🥉"];
    $("#board-list").innerHTML = b.rows.map((r) => `<li class="board-row${r.id === myId() ? " me" : ""}${r.rank === 1 ? " first" : ""}${r.away ? " away" : ""}"${pcStyle2(r.id)}>`
      + `<span class="board-place${r.rank > 3 ? " num" : ""}" aria-label="${r.away ? "Taking a break" : `Place ${r.rank}`}">${r.away ? "🌙" : medal[r.rank] || r.rank}</span>`
      + `<span class="board-who"><strong>${esc(r.id === myId() ? "You" : r.name)}</strong><span>${r.away ? "Taking a break" : `✅ ${r.tasks} task${r.tasks === 1 ? "" : "s"} · 🔥 ${r.streak} day${r.streak === 1 ? "" : "s"} · 💰 ${r.balance} to spend`}</span></span>`
      + (r.away ? "" : `<span class="board-pts">${r.week}<small>pts this week</small></span>`) + `</li>`).join("");
    $("#board-list").hidden = !b.rows.length;
    let out = "";
    if (b.hub && b.on) {
      const waiting = b.answers.filter((x) => x.answer !== "in").map((x) => nameOf(x.id));
      if (!b.rows.length) out = "Nobody has joined yet.";
      if (waiting.length) out += `${out ? " " : ""}Not on it: ${andList(waiting)}.`;
    }
    $("#board-out").textContent = out;
    $("#board-out").hidden = !out;
    $("#board-answer").hidden = b.hub || !b.on || b.mine === "in";
    $("#board-no").hidden = b.mine === "out";
    $("#board-leave").hidden = b.hub || b.mine !== "in";
  }
  function pcStyle2(id) { const s = pcStyle(id); return s ? ` style="${s}"` : ""; }
  function openBoard() { renderBoard(); if (!$("#board-dialog").open) openDialog($("#board-dialog")); }
  $("#chat-board").addEventListener("click", openBoard);
  $("#chat-board-ask").addEventListener("click", openBoard);
  $("#board-switch").addEventListener("change", (e) => {
    const home = C.chatHome(allRels(), chatKey, myId());
    if (!home || home.kind !== "group") return;
    const res = C.setPackBoard(allRels(), home.id, e.target.checked, ctx());
    if (!res.ok) { e.target.checked = !e.target.checked; toast(res.errors[0].message); return; }
    chatChanged(res.changed);
    toast(e.target.checked ? "🏆 Leaderboard on. Everyone's asked to join." : "Leaderboard off");
    renderBoard(); renderChat(false);
  });
  function answerBoard(answer) {
    const home = C.chatHome(allRels(), chatKey, myId());
    if (!home || home.kind !== "group") return;
    const res = C.answerPackBoard(allRels(), home.id, answer, ctx());
    if (!res.ok) return;
    chatChanged(res.changed);
    toast(answer === "in" ? "🏆 You joined. Your place shows after the next sync." : "OK, you're not on the leaderboard");
    if (answer === "out") $("#board-dialog").close(); else renderBoard();
    renderChat(false);
  }
  $("#board-join").addEventListener("click", () => answerBoard("in"));
  $("#board-no").addEventListener("click", () => answerBoard("out"));
  $("#board-leave").addEventListener("click", async () => {
    if (await ask("Leave the leaderboard?", "The others stop seeing your numbers, and you stop seeing theirs. You can join again any time.", "Leave")) answerBoard("out");
  });

  let editingGroup = "";
  function openGroupDialog(gid) {
    editingGroup = gid || "";
    const rels = allRels(), home = gid ? C.chatHome(rels, "g:" + gid, myId()) : null;
    const inIt = new Set(home ? home.live.map((st) => st.partner.deviceId) : []);
    $("#group-title").textContent = gid ? "Change the group" : "New group";
    $("#group-name").value = home ? home.group.name : "";
    $("#group-people").innerHTML = book.order.map((id) => {
      const st = book.rels[id], status = gid && inIt.has(id) ? (C.groupPeople(rels, gid, myId()).find((p) => p.id === id) || {}).status : "";
      return `<label class="check"><input type="checkbox" value="${esc(id)}"${inIt.has(id) ? " checked" : ""}> ${esc(partnerNameOf(st))}${status ? ` <span class="chip-soft">${esc(status === "invited" ? "invited" : status)}</span>` : ""}</label>`;
    }).join("");
    $("#group-save").textContent = gid ? "Save" : "Send invites";
    $("#group-end").hidden = !gid;
    $("#err-group-name").textContent = ""; $("#err-group-members").textContent = "";
    openDialog($("#group-dialog"));
  }
  $("#group-new").addEventListener("click", () => openGroupDialog(""));
  $("#group-form").addEventListener("submit", (e) => {
    e.preventDefault();
    const members = $$("#group-people input:checked").map((x) => x.value);
    const res = editingGroup ? C.editGroup(allRels(), editingGroup, { name: $("#group-name").value, members }, ctx())
      : C.createGroup(allRels(), { name: $("#group-name").value, members }, ctx());
    $("#err-group-name").textContent = ""; $("#err-group-members").textContent = "";
    if (!res.ok) {
      for (const er of res.errors) $(er.field === "name" ? "#err-group-name" : "#err-group-members").textContent = er.message;
      return;
    }
    $("#group-dialog").close();
    chatChanged(res.changed);
    if (!editingGroup) { toast("Invites sent 💬"); openChat("g:" + res.group.id); } else { toast("Saved"); renderChat(false); }
    renderChats();
  });
  $("#group-end").addEventListener("click", async () => {
    if (!editingGroup) return;
    if (!await ask("End this group?", "It's removed for everyone at the next sync, with its messages.", "End it", { danger: true })) return;
    const res = C.endGroup(allRels(), editingGroup, ctx());
    $("#group-dialog").close();
    if (res.ok) { chatChanged(res.changed); if ($("#chat-dialog").open) $("#chat-dialog").close(); toast("Group ended"); renderChats(); }
  });

  /** As a group's hub: pass on what members wrote (after every merge, also with the app closed). */
  function relayGroupsNow() {
    const changed = C.relayGroups(allRels(), myId(), Date.now());
    queueChatFiles();
    if (!changed.length) return;
    changed.forEach((st) => dirty.add(relOf(st)));
    persist();
    syncSoon(changed.map(relOf));
  }

  document.addEventListener("click", async (e) => {
    const dc = e.target.closest("[data-delete-checkin]");
    if (dc) {
      if (!await ask("Remove this check-in?", "It's removed from both phones at the next sync.", "Remove", { danger: true })) return;
      let gone = false;
      for (const st of allRels()) if (withRel(st, () => C.deleteCheckin(state, dc.dataset.deleteCheckin, ctx()).ok)) { gone = true; if (st.partner) dirty.add(relOf(st)); }
      if (gone) { save(); renderAll(); }
      return;
    }
  });

  $("#partner-alert-seen").addEventListener("click", () => {
    const seen = Array.from(seenAlerts()).concat(unseenAlerts().map((x) => x.a.id));
    storageSet("pup_alert_seen", JSON.stringify(seen.slice(-40)));
    renderPartnerAlert();
    renderNavBadges();
  });

  // ------------------------------------------------------------ agreements

  const KIND_INFO = {
    rule: { title: "Rules and protocols", hint: "Counts only when both of you agree. Either of you can withdraw at any time." },
    missed: { title: "Missed tasks", hint: "A task that isn't done a minute after it's due is marked missed and locked, and this many points come off (0–50, never below zero). Only tasks due after you both agree count. Never while the pup is paused or near a red check-in. Near a yellow one, the owner decides after you talk whether a task is still due (until then it's excused). Not while a request to pause or change it, sent before the deadline, waits for an answer. Either of you can withdraw at any time, and the owner can forgive a missed task within 24 hours; after that it leaves the list." },
    selfclick: { title: "Self-click price", hint: "What one self-click costs the pup (0–50 points). The pup can then click themselves from the home screen. Both of you agree, and either can withdraw." },
    deduction: { title: "Point deductions", hint: "How many points the owner may take off at once, without asking, for a broken rule. Only works while the pup agrees, and never while either of you is paused or after a yellow or red check-in. At most 3 a day." },
    consequence: { title: "Agreed consequences", hint: "Something you both agree, in advance, can follow a broken rule. Only usable when both of you agree to it. The person receiving it can always decline." },
    limit: { title: "Hard limits", hint: "A firm no. It applies straight away, and only you can change or remove it." },
    "soft-limit": { title: "Soft limits", hint: "Only after talking it through first. Only you can change or remove it." },
    aftercare: { title: "Aftercare and care needs", hint: "What helps you feel safe and cared for. Only you can change or remove it." },
    location: { title: "Location sharing", hint: "Lets you find each other, only while one of you looks (More → Tracker). Agreeing shares nothing yet: each of you switches on sharing your own location, and can switch it off any time. Switching it off is always okay and never earns a consequence. Either of you can withdraw." }
  };
  // You both lead (2.24.0): the same rules, both ways.
  const SWITCH_HINT = {
    missed: "A task that isn't done a minute after it's due is marked missed and locked, and this many points come off whoever it was for (0–50, never below zero). It works both ways. Only tasks due after you both agree count. Never while that person is paused or near their red check-in. Near a yellow one, the one who set the task decides after you talk whether it's still due (until then it's excused). Not while a request to pause or change it, sent before the deadline, waits for an answer. Either of you can withdraw at any time, and whoever set a task can forgive it within 24 hours; after that it leaves the list.",
    selfclick: "What one self-click costs (0–50 points), for either of you. You can then click yourselves from the home screen. Both of you agree, and either can withdraw.",
    deduction: "How many points either of you may take off the other at once, without asking, for a broken rule. Only works while you both agree, and never while either of you is paused or after a yellow or red check-in. At most 3 a day."
  };
  let editingAgreementId = null;

  /** Whether this agreement waits for you to agree to it or acknowledge it. */
  function agreementNeedsMe(a, now) {
    if (!state.partner) return false;
    const st = C.agreementStatus(state, a, now), me = state.deviceId;
    return C.SHARED_KINDS.includes(a.kind) ? st.waiting.includes(me) : a.createdBy !== me && !st.agreed.includes(me);
  }
  function agreementCard(a, now) {
    const st = C.agreementStatus(state, a, now);
    const me = state.deviceId, partnerId = state.partner && state.partner.deviceId;
    const mine = a.createdBy === me;
    const who = (id) => (id === me ? "you" : memberName(id));
    let status;
    const shared = C.SHARED_KINDS.includes(a.kind);
    if (shared) {
      status = st.active && !C.switchReady(state, a) ? "⏳ This had no effect while you both lead. From version 2.24 it does, once you've both agreed again"
        : st.active ? (partnerId ? "✅ Agreed by both of you" : "✅ In effect")
        : st.withdrawn.length ? `⏸ On hold: ${st.withdrawn.map(who).join(" and ")} withdrew`
        : `⏳ Waiting for ${st.waiting.map(who).join(" and ")}`;
    } else {
      status = `Set by ${who(a.createdBy)}`;
      if (partnerId) {
        const other = mine ? partnerId : me;
        status += st.agreed.includes(other) ? ` · acknowledged by ${who(other)}` : ` · not acknowledged by ${who(other)} yet`;
      }
    }
    const buttons = [];
    const myCurrent = st.agreed.includes(me);
    const mayCorrect = partnerId && (R().mode !== "owner-pup" || iAmOwner());
    if (a.kind === "consequence" && st.active && mayCorrect) buttons.push(`<button class="secondary small" data-give-consequence="${esc(a.id)}">Give</button>`);
    // As switches, an old agreement that did nothing until 2.24.0 asks once more (see C.switchReady).
    const again = st.active && !C.switchReady(state, a), iAgreedAgain = again && a.consents[me].at >= C.SWITCH_SINCE;
    if (again && !iAgreedAgain) buttons.push(`<button class="primary small" data-agree="${esc(a.id)}" data-yes="1">Agree again</button>`);
    if (a.kind === "deduction" && st.active && !again && (iAmOwner() || switches())) buttons.push(`<button class="secondary small" data-deduct="${esc(a.id)}">Deduct</button>`);
    if (shared) {
      buttons.push(myCurrent ? `<button class="task-action" data-agree="${esc(a.id)}" data-yes="0">Withdraw</button>` : `<button class="primary small" data-agree="${esc(a.id)}" data-yes="1">Agree</button>`);
    } else if (!mine && !myCurrent) {
      buttons.push(`<button class="primary small" data-agree="${esc(a.id)}" data-yes="1">Acknowledge</button>`);
    }
    if (C.canEditAgreement(a, me)) buttons.push(`<button class="task-action" data-edit-agreement="${esc(a.id)}" aria-label="Edit ${esc(a.title)}">Edit</button>`);
    return `<article class="agreement ${st.active ? "" : "inactive"}${agreementNeedsMe(a, now) ? " needs-me" : ""}">
      <h4>${esc(a.title)}${agreementNeedsMe(a, now) ? ` <span class="chip-need">Needs you</span>` : ""}</h4>
      ${a.details ? `<p class="agreement-details">${esc(a.details)}</p>` : ""}
      ${a.kind === "consequence" && a.points ? `<p class="task-meta">Costs ${a.points} pts when accepted</p>` : ""}
      ${a.kind === "deduction" ? `<p class="task-meta">Up to ${a.points} pts per deduction</p>` : ""}
      ${a.kind === "selfclick" ? `<p class="task-meta">${a.points ? `${a.points} pts per self-click` : "Self-clicks are free"}</p>` : ""}
      ${a.kind === "missed" ? `<p class="task-meta">${a.points ? `−${a.points} pts per missed task` : "Missed tasks lock, no points taken"}</p>` : ""}
      <p class="task-meta">${relChip()}${esc(status)}${st.needsReview ? ` <span class="chip-soft">Time to review</span>` : a.reviewOn ? ` · review ${esc(C.parseDateKey(a.reviewOn) ? new Date(a.reviewOn + "T00:00").toLocaleDateString([], { month: "short", day: "numeric", year: "numeric" }) : a.reviewOn)}` : ""}</p>
      <div class="task-actions">${buttons.join("")}</div>
    </article>`;
  }

  const Q_STATUS = { pending: "⏳ Waiting for an answer", accepted: "Accepted", declined: "Declined, no problem", done: "✅ Done", cancelled: "Let go" };
  function consequenceCard(q) {
    const me = state.deviceId;
    const toMe = q.to === me;
    const head = toMe ? `From ${esc(personName(q.by))}` : `For ${esc(personName(q.to))}`;
    const buttons = [];
    if (toMe && q.status === "pending") buttons.push(`<button class="primary small" data-consequence="${esc(q.id)}" data-act="accept">Accept</button>`);
    if (toMe && q.status === "accepted") buttons.push(`<button class="primary small" data-consequence="${esc(q.id)}" data-act="done">Mark done</button>`);
    if (toMe && (q.status === "pending" || q.status === "accepted")) buttons.push(`<button class="task-action" data-consequence="${esc(q.id)}" data-act="decline">Decline</button>`);
    if (!toMe && (q.status === "pending" || q.status === "accepted")) buttons.push(`<button class="task-action" data-consequence="${esc(q.id)}" data-act="cancel">Let it go</button>`);
    if (!toMe && q.status !== "pending" && q.status !== "accepted") buttons.push(`<button class="task-action delete" data-consequence="${esc(q.id)}" data-act="remove" aria-label="Remove ${esc(q.title)} from the list">×</button>`);
    const talk = q.status === "declined" ? `<p class="muted tiny">A good moment to talk it over together, gently.</p>` : "";
    return `<article class="agreement consequence ${q.status}">
      <h4>⚖️ ${esc(q.title)}</h4>
      ${q.details ? `<p class="agreement-details">${esc(q.details)}</p>` : ""}
      ${q.reason ? `<p class="agreement-details">Why: “${esc(q.reason)}”</p>` : ""}
      <p class="task-meta">${relDot()}${head} · ${esc(fmtWhen(q.at))}${q.points ? ` · ${q.points} pts` : ""} · ${esc(Q_STATUS[q.status])}</p>
      ${talk}
      <div class="task-actions">${buttons.join("")}</div>
    </article>`;
  }

  function renderConsequences(now) {
    const rows = eachShown(() => {
      const list = (state.consequences || []).filter((q) => !q.deleted);
      const open = list.filter((q) => q.status === "pending" || q.status === "accepted");
      const recent = list.filter((q) => !open.includes(q) && now - q.updatedAt < 14 * 86400000);
      return { open: open.map((q) => ({ at: q.at, html: tagRel(consequenceCard(q)) })), recent: recent.map((q) => ({ at: q.updatedAt, html: tagRel(consequenceCard(q)) })) };
    });
    const shown = rows.flatMap((r) => r.open).sort((a, b) => b.at - a.at).concat(rows.flatMap((r) => r.recent).sort((a, b) => b.at - a.at).slice(0, 10));
    $("#consequence-panel").hidden = !shown.length;
    $("#consequence-list").innerHTML = shown.map((x) => x.html).join("");
  }

  function renderAgreements() {
    const now = Date.now();
    renderConsequences(now);
    renderReviewPlan();
    if ($("#areview-dialog").open) renderAreview();
    // What waits for your agreement comes first in each group.
    const live = eachShown(() => state.agreements.filter((a) => !a.deleted).map((a) => ({ kind: a.kind, needs: agreementNeedsMe(a, now), html: tagRel(agreementCard(a, now)) }))).flat()
      .sort((a, b) => b.needs - a.needs);
    $("#agreement-groups").innerHTML = live.length ? C.AGREEMENT_KINDS.map((k) => {
      const items = live.filter((a) => a.kind === k);
      return items.length ? `<div class="panel card"><h3>${esc(KIND_INFO[k].title)}</h3><div class="agreement-list scroll-box">${items.map((a) => a.html).join("")}</div></div>` : "";
    }).join("") : `<div class="empty">📜 Nothing written down yet. Some ideas: how you use green, yellow and red, a daily ritual you both enjoy, a hard limit, or what helps you feel cared for afterwards.</div>`;
  }

  function openAgreementDialog(a) {
    editingAgreementId = a ? a.id : null;
    clearErrors($("#agreement-form"));
    relPicker($("#agreement-form"), null, { editing: !!a, all: "Everyone (one copy with each)" });
    $("#agreement-dialog-title").textContent = a ? "Edit agreement" : "Add an agreement";
    $("#save-agreement").textContent = a ? "Save changes" : "Add";
    $("#agreement-kind").value = a ? a.kind : "rule";
    $("#agreement-kind").disabled = !!(a && a.createdBy !== state.deviceId);
    $("#agreement-title").value = a ? a.title : "";
    $("#agreement-details").value = a ? a.details : "";
    $("#agreement-review").value = a ? a.reviewOn : "";
    $("#agreement-points").value = a && a.points ? String(a.points) : "0";
    $("#agreement-delete").hidden = !a;
    syncKindHint();
    openDialog($("#agreement-dialog"));
    $("#agreement-title").focus();
  }
  function syncKindHint() {
    const k = $("#agreement-kind").value;
    let hint = (withRel(formRel($("#agreement-form")), switches) && SWITCH_HINT[k]) || KIND_INFO[k].hint;
    if (C.SHARED_KINDS.includes(k) && editingAgreementId) hint += " Saving a change asks your partner to agree again.";
    $("#agreement-kind-hint").textContent = hint;
    $("#agreement-points-row").hidden = k !== "consequence" && k !== "deduction" && k !== "selfclick" && k !== "missed";
    $("#agreement-points-label").textContent = k === "deduction" ? "Most points one deduction can take (1–50)" : k === "selfclick" ? "Points per self-click (0–50)" : k === "missed" ? "Points a missed task costs (0–50)" : "Points it costs when accepted (0–50)";
  }
  $("#agreement-kind").addEventListener("change", syncKindHint);
  relPickHooks["agreement-form"] = syncKindHint;
  $("#add-agreement-open").addEventListener("click", () => openAgreementDialog(null));

  $("#agreement-form").addEventListener("submit", (e) => {
    e.preventDefault(); clearErrors(e.currentTarget);
    const input = { kind: $("#agreement-kind").value, title: $("#agreement-title").value, details: $("#agreement-details").value, reviewOn: $("#agreement-review").value, points: $("#agreement-points").value };
    // "Everyone": one copy in each relationship, so each partner agrees (or acknowledges) on their own.
    let res = null;
    for (const st of relTargets(e.currentTarget)) {
      const r = withRel(st, () => C.saveAgreement(state, editingAgreementId, input, ctx()));
      if (!r.ok) { res = r; break; }
      if (!r.unchanged && st.partner) dirty.add(relOf(st));
      res = res || r;
    }
    if (!res.ok) return showErrors(res.errors, { title: ["#agreement-title", "#err-agreement-title"], reviewOn: ["#agreement-review", "#err-agreement-review"], points: ["#agreement-points", "#err-agreement-points"], kind: ["#agreement-kind", "#err-agreement-title"], _: ["#agreement-title", "#err-agreement-title"] });
    const isRule = C.SHARED_KINDS.includes(res.agreement.kind);
    toast(res.unchanged ? "No changes" : isRule && state.partner ? "Saved. Waiting for your partner to agree 📜" : "Saved 📜");
    $("#agreement-dialog").close(); editingAgreementId = null;
    if (!res.unchanged) { save(); renderAll(); }
  });
  $("#agreement-delete").addEventListener("click", async () => {
    const a = state.agreements.find((x) => x.id === editingAgreementId && !x.deleted);
    $("#agreement-dialog").close();
    if (a && await ask("Remove this agreement?", `"${a.title}" will be removed from both phones at the next sync.`, "Remove", { danger: true })) {
      if (C.deleteAgreement(state, a.id, ctx()).ok) { save(); renderAll(); toast("Agreement removed"); }
    }
  });
  document.addEventListener("click", async (e) => {
    const ed = e.target.closest("[data-edit-agreement]");
    if (ed) { const a = state.agreements.find((x) => x.id === ed.dataset.editAgreement && !x.deleted); if (a) openAgreementDialog(a); return; }
    const ag = e.target.closest("[data-agree]");
    if (!ag) return;
    const yes = ag.dataset.yes === "1";
    const a = state.agreements.find((x) => x.id === ag.dataset.agree && !x.deleted);
    if (!a) return;
    if (!yes && !await ask("Withdraw your agreement?", `"${a.title}" goes on hold until you agree again. You never need a reason.`, "Withdraw")) return;
    if (C.respondAgreement(state, a.id, yes, ctx()).ok) {
      save(); renderAll();
      toast(!yes ? "Withdrawn. It's on hold now." : C.SHARED_KINDS.includes(a.kind) ? "Agreed 📜" : "Acknowledged 💞");
    }
  });

  // ------------------------------------------------------------ consequences

  let givingAgreementId = null;
  document.addEventListener("click", async (e) => {
    const g = e.target.closest("[data-give-consequence]");
    if (g) {
      const a = state.agreements.find((x) => x.id === g.dataset.giveConsequence && !x.deleted);
      if (!a) return;
      const can = C.canGiveConsequence(state, Date.now());
      if (!can.ok) { await ask("Not right now", can.reason, "OK", { alertOnly: true }); return; }
      givingAgreementId = a.id;
      $("#consequence-summary").textContent = `${a.title}${a.points ? ` (${a.points} pts)` : ""} for ${memberName(state.partner.deviceId)}`;
      $("#consequence-reason").value = ""; $("#err-consequence").textContent = "";
      openDialog($("#consequence-dialog"));
      $("#consequence-reason").focus();
      return;
    }
    const b = e.target.closest("[data-consequence]");
    if (!b) return;
    const q = state.consequences.find((x) => x.id === b.dataset.consequence && !x.deleted);
    if (!q) return;
    const act = b.dataset.act;
    if (act === "remove") {
      if (await ask("Remove from the list?", `"${q.title}" is removed from both phones at the next sync.`, "Remove", { danger: true }) && C.deleteConsequence(state, q.id, ctx()).ok) { save(); renderAll(); }
      return;
    }
    if (act === "accept" && q.points && !await ask("Accept this consequence?", `Accepting costs up to ${q.points} points. You can still decline later and get them back.`, "Accept")) return;
    const res = C.respondConsequence(state, q.id, act, ctx());
    if (!res.ok) return;
    save(); renderAll();
    toast({ accept: res.cost ? `Accepted (−${res.cost} pts)` : "Accepted", decline: "Declined. That's always okay 💞", done: "Done. Well done 🐾", cancel: "Let go 💞" }[act]);
  });
  $("#consequence-form").addEventListener("submit", (e) => {
    e.preventDefault();
    const res = C.giveConsequence(state, givingAgreementId, { reason: $("#consequence-reason").value }, ctx());
    if (!res.ok) { $("#err-consequence").textContent = res.errors[0].message; return; }
    $("#consequence-dialog").close(); givingAgreementId = null;
    save(); renderAll(); toast("Given. Your partner can accept or decline ⚖️");
  });

  // ------------------------------------------------------------ requests

  function fillRequestRewards() {
    const rewards = state.rewards.filter((r) => !r.deleted && !rewardIsTheirs(r)).sort((a, b) => a.cost - b.cost);
    $("#request-reward").innerHTML = rewards.map((r) => `<option value="${esc(r.id)}">${esc(r.emoji)} ${esc(r.title)} (${r.cost} pts)</option>`).join("");
  }
  /** The open tasks a request can be about (2.18.6): mine to do, plus today's routine steps. */
  function requestableTasks() {
    const now = Date.now(), me = state.deviceId, list = [];
    const mineToDo = (t) => C.canHandIn(state, t, me);
    for (const t of C.visibleTasks(state, now).open) if (mineToDo(t) && !t.routineId) list.push({ id: t.id, label: t.title });
    for (const b of C.routineBoard(state, now)) {
      if (b.today) b.steps.forEach((t) => { if (!b.folded.done.has(t.id) && !b.folded.failed.has(t.id) && mineToDo(t)) list.push({ id: t.id, label: `${b.routine.title}: ${t.title}`, step: true }); });
    }
    return list;
  }
  /** The routines a request can ask to pause as a whole (2.21.0). */
  function askableRoutines() {
    return C.routineBoard(state, Date.now()).filter((b) => b.routine.active && C.taskSide(state, b.routine, state.deviceId) !== "theirs" && !C.pendingRoutineRequest(state, b.routine.id)).map((b) => b.routine);
  }
  /** What the request form's chosen task or routine is due, for the pause's preview. */
  function requestedTask() {
    const v = $("#request-task").value;
    return !v ? null : v.startsWith("r:") ? routineStepLeft(state, v.slice(2)) : C.openCopyOf(state, v);
  }
  function fillRequestTasks() {
    const list = requestableTasks();
    $("#request-task").innerHTML = `<option value="">Something new (a new task, or another change)</option>`
      + list.map((t) => `<option value="${esc(t.id)}"${t.step ? ` data-step="1"` : ""}>${esc(t.label)}</option>`).join("")
      + askableRoutines().map((r) => `<option value="r:${esc(r.id)}" data-routine="1">${esc(`${r.emoji} ${r.title}: the whole routine`)}</option>`).join("");
  }
  relPickHooks["request-form"] = () => { fillRequestRewards(); fillRequestTasks(); syncRequestKind(); };
  function fillRequestRoutes(routeId) {
    const list = myRoutes();
    $("#request-route").innerHTML = list.map((x) => `<option value="${esc(x.id)}">${esc(x.name)} (${esc(km(x.route.len))})</option>`).join("");
    $("#request-route").hidden = !list.length;
    $("#request-route-none").hidden = !!list.length;
    if (routeId && list.some((x) => x.id === routeId)) $("#request-route").value = routeId;
  }
  function showRequestRoute() {
    const x = $("#request-kind").value === "route" ? myRoute($("#request-route").value) : null;
    $("#request-route-map").innerHTML = x ? routeSvg(x.route, { small: true }) : "";
  }
  $("#request-route").addEventListener("change", showRequestRoute);

  function openRequestDialog(kind, rewardId, taskId, routeId) {
    relPicker($("#request-form"), canSendRequest, { editing: !!rewardId || !!taskId });
    fillRequestRewards(); fillRequestTasks(); fillRequestRoutes(routeId);
    $("#request-kind").value = kind || "permission";
    if (rewardId) $("#request-reward").value = rewardId;
    $("#request-task").value = taskId && $(`#request-task option[value="${CSS.escape(taskId)}"]`) ? taskId : "";
    $("#request-change").value = "pause";
    resetPauseLength("request", requestedTask());
    $("#request-text").value = ""; $("#err-request").textContent = ""; $("#request-later").checked = false;
    syncRequestKind();
    openDialog($("#request-dialog"));
    (taskId ? $("#request-change") : $("#request-text")).focus();
  }
  function syncRequestKind() {
    const k = $("#request-kind").value;
    $("#request-reward-row").hidden = k !== "reward";
    $("#request-task-row").hidden = k !== "task";
    $("#request-route-row").hidden = k !== "route";
    showRequestRoute();
    const opt = $("#request-task").selectedOptions[0];
    const about = k === "task" && !!$("#request-task").value, step = !!(opt && opt.dataset.step), whole = !!(opt && opt.dataset.routine);
    $("#request-change-row").hidden = !about;
    // A routine step can be paused or taken off as well (2.20.2): the change is made to its routine.
    // A whole routine can be paused (2.21.0); changing one is better said in words.
    if (whole) $("#request-change").value = "pause";
    for (const o of $("#request-change").options) o.disabled = whole && o.value !== "pause";
    const change = $("#request-change").value;
    $("#request-step-hint").hidden = !about || !step;
    $("#request-until-row").hidden = !about || change !== "pause";
    showPauseLength("request", requestedTask());
    $("#request-text-label").textContent = k === "route" ? "Anything to add? (optional)" : about ? (change === "change" ? "What should change?" : "Why? (optional)")
      : k === "reward" ? "Message (optional)" : k === "attention" ? "What would you like? (optional)" : k === "task" ? "Which task or change?" : "What would you like to do?";
    $("#request-text").placeholder = k === "route" ? "e.g. A loop by the river, about 30 minutes" : about ? (change === "change" ? "e.g. Can it be 15 minutes instead of 30?" : change === "pause" ? "e.g. I'm away this week" : "e.g. It doesn't fit my days any more")
      : k === "permission" ? "e.g. May I stay up until 11 tonight?" : k === "task" ? "e.g. Add a short walk every morning" : k === "attention" ? "e.g. Cuddles and a movie" : "";
  }
  $("#request-kind").addEventListener("change", syncRequestKind);
  $("#request-task").addEventListener("change", () => { resetPauseLength("request", requestedTask()); syncRequestKind(); });
  for (const id of ["#request-how", "#request-hours", "#request-minutes"]) $(id).addEventListener("input", () => showPauseLength("request", requestedTask()));
  $("#request-change").addEventListener("change", syncRequestKind);
  $("#request-open").addEventListener("click", () => openRequestDialog("permission"));
  $("#request-form").addEventListener("submit", (e) => {
    e.preventDefault();
    const kind = $("#request-kind").value, taskId = kind === "task" ? $("#request-task").value : "";
    let res;
    if (kind === "route") { // a route they made, for a task (2.19.1): travels as a "task" request with the route
      const x = myRoute($("#request-route").value);
      if (!x) { $("#err-request").textContent = "Choose a route, or make one in Tracker → My routes first."; return; }
      res = C.sendRequest(state, { kind: "task", route: x.route, title: x.name, text: $("#request-text").value }, ctx());
    } else res = C.sendRequest(state, { kind, rewardId: $("#request-reward").value, text: $("#request-text").value, later: $("#request-later").checked,
      ...(taskId ? { ...(taskId.startsWith("r:") ? { routineId: taskId.slice(2) } : { taskId }), change: $("#request-change").value,
        ...($("#request-change").value === "pause" && $("#request-how").value === "time" ? { minutes: pauseMinutes("request") } : { until: $("#request-until").value }) } : {}) }, ctx());
    if (!res.ok) { $("#err-request").textContent = res.errors[0].message; return; }
    $("#request-dialog").close();
    save(); renderAll(); toast(`Sent to ${memberName(res.request.to)} 🙋`);
  });
  document.addEventListener("click", async (e) => {
    if (e.target.closest("[data-overview-requests]")) { selectTab("tasks"); $("#request-panel").scrollIntoView({ block: "start" }); return; }
    const ar = e.target.closest("[data-ask-reward]");
    if (ar) { openRequestDialog("reward", ar.dataset.askReward); return; }
    const rq = e.target.closest("[data-routine-ask]");
    if (rq) { const st = relWhere((s) => (s.routines || []).some((r) => r.id === rq.dataset.routineAsk)); if (st) withRel(st, () => openRequestDialog("task", "", "r:" + rq.dataset.routineAsk)); return; }
    const at = e.target.closest("[data-task-ask]");
    if (at) { const st = relWhere((s) => s.tasks.some((t) => t.id === at.dataset.taskAsk)); if (st) withRel(st, () => openRequestDialog("task", "", at.dataset.taskAsk)); return; }
    const b = e.target.closest("[data-request]");
    if (!b) return;
    const q = state.requests.find((x) => x.id === b.dataset.request && !x.deleted);
    if (!q) return;
    const act = b.dataset.act;
    if (act === "withdraw") { if (C.withdrawRequest(state, q.id, ctx()).ok) { save(); renderAll(); toast("Withdrawn"); } return; }
    if (act === "keep-route" && q.route) { keepNewRoute(JSON.parse(JSON.stringify(q.route)), q.title || ""); return; }
    if (act === "approve" && q.kind === "task" && q.routineId) { // a whole routine (2.21.0)
      const rt = (state.routines || []).find((x) => x.id === q.routineId && !x.deleted);
      if (!await ask(`Pause all of “${rt ? rt.title : "this routine"}” ${pauseLength(q)}?`, q.minutes ? "What's left of it that day is due that much later, counted from its deadline, or from now if that's over." : "No steps are set out until then, and the streak waits. It comes back by itself that day.", "Pause it")) return;
      const res = C.answerRequest(state, q.id, true, {}, ctx());
      if (!res.ok) { await ask("Couldn't do that", res.errors[0].message, "OK", { alertOnly: true }); return; }
      save(); renderAll(); toast("Paused ⏸️"); syncSoon([q.by]);
      return;
    }
    if (act === "approve" && q.kind === "task" && q.taskId && C.TASK_CHANGES.includes(q.change)) {
      // About one task (2.18.6): approving does what it asks.
      const t = C.openCopyOf(state, q.taskId) || state.tasks.find((x) => x.id === q.taskId);
      const title = t ? t.title : "this task";
      const step = !!(t && t.routineId);
      if (q.change === "remove" && !await ask(`Take “${title}” off for good?`, step ? "It's taken out of its routine for both of you. Points already earned stay." : "It's removed for both of you. Points already earned stay.", "Take it off")) return;
      if (q.change === "pause" && !await ask(`Pause “${title}” ${pauseLength(q)}?`, q.minutes ? `It's due ${t ? fmtDue(C.delayedDue(t, q.minutes, Date.now())) : "that much later"} instead, and can still be done sooner.` : step ? "The routine goes on without this step until then, and its streak isn't affected. It comes back by itself that day." : "It comes back that day, and can't be ticked off before then.", "Pause it")) return;
      const res = C.answerRequest(state, q.id, true, {}, ctx());
      if (!res.ok) { await ask("Couldn't do that", res.errors[0].message, "OK", { alertOnly: true }); return; }
      save(); renderAll();
      if (q.change === "change") {
        const open = C.openCopyOf(state, q.taskId);
        if (open && !open.routineId && !C.editLock(state, open, Date.now())) { openTaskDialog(open); toast("Approved. Make the change ✏️"); }
        else toast(open && open.routineId ? "Approved. Change it in the routine ✏️" : "Approved 💞");
      } else toast(q.change === "remove" ? "Taken off 🗑️" : "Paused ⏸️");
      syncSoon([q.by]);
      return;
    }
    if (act === "approve" && q.kind === "task") {
      // Turn the suggestion into a real task: the owner checks the details first.
      openTaskDialog(null, { fixed: true, ...(q.route ? { route: JSON.parse(JSON.stringify(q.route)) } : {}) });
      taskFromRequestId = q.id;
      $("#task-title").value = q.route && q.title ? q.title : q.text.slice(0, 70);
      return;
    }
    let answer = {};
    if (act === "approve" && q.kind === "reward") {
      // Saved for later (2.14): the approver can give it a "use by" date.
      const ok = await ask(`Approve "${q.title}"?`, q.later
        ? `This spends ${q.cost} of ${memberName(q.by)}'s points now. It waits in their Saved rewards until they use it, and only they can use or hand it back.`
        : `This spends ${q.cost} of ${memberName(q.by)}'s points.`, "Approve", { useBy: !!q.later });
      if (!ok) return;
      if (ok.useBy) answer = { useBy: ok.useBy };
    }
    const res = C.answerRequest(state, q.id, act === "approve", answer, ctx());
    if (!res.ok) { await ask("Couldn't approve", res.errors[0].message, "OK", { alertOnly: true }); return; }
    save(); renderAll();
    toast(act === "approve" ? (q.kind === "reward" ? (q.later ? `Approved: saved for ${memberName(q.by)} 🎟️` : `Approved. Enjoy, ${memberName(q.by)} 🎁`) : "Approved 💞") : "Declined");
  });
  $("#task-dialog").addEventListener("close", () => { taskFromRequestId = null; });

  // ------------------------------------------------------------ deductions

  let deductingAgreementId = null;
  document.addEventListener("click", async (e) => {
    const d = e.target.closest("[data-deduct]");
    if (!d) return;
    const a = state.agreements.find((x) => x.id === d.dataset.deduct && !x.deleted);
    if (!a) return;
    const can = C.canDeduct(state, Date.now());
    if (!can.ok) { await ask("Not right now", can.reason, "OK", { alertOnly: true }); return; }
    deductingAgreementId = a.id;
    const pup = state.partner.deviceId;
    $("#deduct-summary").textContent = `${a.title}: up to ${a.points} pts. ${personName(pup)} has ${C.foldLedger(state.ledger, pup).balance} pts.`;
    $("#deduct-points").max = String(a.points); $("#deduct-points").value = "1";
    $("#deduct-reason").value = ""; $("#err-deduct").textContent = "";
    openDialog($("#deduct-dialog"));
    $("#deduct-reason").focus();
  });
  $("#deduct-form").addEventListener("submit", (e) => {
    e.preventDefault();
    const res = C.deductPoints(state, deductingAgreementId, { points: Number($("#deduct-points").value), reason: $("#deduct-reason").value }, ctx());
    if (!res.ok) { $("#err-deduct").textContent = res.errors[0].message; return; }
    $("#deduct-dialog").close(); deductingAgreementId = null;
    save(); renderAll(); toast(`Deducted ${res.cost} pts`);
  });

  // ------------------------------------------------------------ settings

  const avatarOptions = (list, label) => `<p class="picker-label">${esc(label)}</p><div class="avatar-picker">`
    + list.map((a) => `<label class="avatar-option"><input type="radio" name="avatar" value="${a}" aria-label="${esc(label)}: ${a}"><span>${a}</span></label>`).join("") + `</div>`;
  $("#badge-picker").innerHTML = C.AVATAR_BADGES.map((b) => `<label class="avatar-option"><input type="radio" name="badge" value="${b}" aria-label="${b ? "Badge " + b : "No badge"}"><span class="${b ? "" : "none"}">${b || "None"}</span></label>`).join("");

  /** The owner's looks come first on an owner's phone, the pup's on a pup's. Anyone may use either. */
  function renderAvatarPicker() {
    const owner = state.profile.role === "organizer";
    const o = avatarOptions(C.OWNER_AVATARS, `${ownerWord()} looks`), pp = avatarOptions(C.AVATARS, `${pupWord()} looks`);
    $("#avatar-picker").innerHTML = owner ? o + pp : pp + o;
  }

  function fillSettingsForm() {
    const p = state.profile, s = state.settings;
    $("#display-name").value = p.name;
    renderAvatarPicker(); renderLookForm(); renderLook();
    $("#sound-select").value = s.sound; $("#volume-range").value = Math.round(s.volume * 100);
    $("#widget-panel").hidden = !native;
    $("#widget-names-toggle").checked = s.widgetNames !== false;
    $("#notification-toggle").checked = s.notifications;
    $("#lead-select").value = s.countdown ? "countdown" : String(C.LEAD_TIMES.includes(s.leadMinutes) ? s.leadMinutes : 15);
    $("#quiet-toggle").checked = s.quietEnabled; $("#quiet-start").value = s.quietStart; $("#quiet-end").value = s.quietEnd;
    $("#quiet-times").hidden = !s.quietEnabled;
    $("#privacy-select").value = s.notificationPrivacy;
    $("#pause-toggle").checked = s.paused;
    renderRolePicker();
    $("#role-names").value = s.roleNames;
    $("#checkin-reminder-toggle").checked = s.checkinReminder;
    $("#checkin-time").value = s.checkinTime;
    $("#checkin-time-row").hidden = !s.checkinReminder;
    renderLive();
  }

  function renderLive() {
    const box = $("#live-panel");
    box.hidden = !native;
    if (!native) return;
    const s = state.settings, isPaired = paired();
    $("#live-toggle").checked = !!s.live;
    $("#live-toggle").disabled = !isPaired && !s.live;
    $("#live-status").textContent = !isPaired ? "Pair with your partner at the top of Settings first."
      : s.live ? `On. ${namesPossessive().replace(/^your/, "Your")} clicks and updates arrive as notifications ${remoteInfo() && remoteInfo().on ? `on the same Wi-Fi, and over the internet ${(remoteInfo().lines || []).some((l) => l.connected) ? "within seconds through your relay computer" : "within a few minutes"}` : "while you're on the same Wi-Fi"}.` : "Off. Clicks and updates arrive when you open the app.";
    $("#live-battery").hidden = !s.live;
    $("#live-battery-hint").hidden = !s.live;
    // Background checks (2.5.9): only matter with Live notifications off, and only reach anything through a relay.
    const relayOn = !!(remoteInfo() && remoteInfo().on && relayList().length);
    $("#check-box").hidden = !!s.live || !isPaired;
    $("#check-toggle").checked = s.bgCheck !== false;
    $("#check-status").textContent = s.bgCheck === false ? "Off. Changes wait at the relay computer until you open the app."
      : relayOn ? "On. About every half hour, when Android allows it (less often while the phone sleeps or the app goes unused for days), this phone picks up what waits for it at your relay computer and shows notifications for it. No permanent notification. For instant notifications, turn on Live notifications."
      : "Needs a relay computer (Settings → Stay in sync when apart).";
  }
  $("#widget-names-toggle").addEventListener("change", (e) => {
    state.settings.widgetNames = e.target.checked;
    settingsChanged(e.target.checked ? "Widgets show task names" : "Widgets hide task names");
  });
  $("#check-toggle").addEventListener("change", (e) => {
    state.settings.bgCheck = e.target.checked;
    settingsChanged(e.target.checked ? "Background checks on" : "Background checks off");
    renderLive();
  });
  $("#live-toggle").addEventListener("change", (e) => {
    state.settings.live = e.target.checked;
    if (e.target.checked) callNative("requestNotifications");
    settingsChanged(e.target.checked ? "Live notifications on" : "Live notifications off");
    renderLive();
  });
  $("#live-battery").addEventListener("click", () => callNative("openBatterySettings"));

  // ------------------------------------------------------------ welcome tour (2.17.1, every page since 2.23.1)

  // Each step opens a page (tab) and lights up a part of it (el, starting at from), plus the button at the bottom that leads there. The
  // words stay in the same place above the buttons. No el, or nothing to see there yet: a card in the middle (art).
  // only(): leave the step out when it makes no sense on this phone. Keep the texts true: they explain consent and privacy.
  const art = (...parts) => `<div class="tour-art" aria-hidden="true">${parts.map((p) => (Array.isArray(p) ? `<span class="tour-art-item">${p[0]}<small>${p[1]}</small></span>` : `<span class="tour-art-link">${p}</span>`)).join("")}</div>`;
  const WALK_ART = `<svg class="tour-walk" viewBox="0 0 240 104" aria-hidden="true"><path class="tw-ground" d="M0 34H240V104H0Z"/><path class="tw-ahead" d="M112 84L118 60L142 50L137 38H143L154 52L132 63L130 84Z"/><path class="tw-done" d="M104 104L112 84H130L134 104Z"/><circle class="tw-here" cx="121" cy="84" r="11"/><path class="tw-arrow" d="M121 76L127 90L121 87L115 90Z"/><text x="132" y="34" font-size="17">🏁</text><g class="tw-sign"><rect x="10" y="8" width="84" height="22" rx="11"/><text x="52" y="23" text-anchor="middle" font-size="11">↱ Right soon</text></g></svg>`;
  const TOUR = [
    { start: true, title: "Welcome to Pup Tracker 🐾", text: "A private place for you and your partners: tasks, rewards, check-ins, agreements and walks. This tour shows every page, and the two settings that matter most for staying in touch. It takes about three minutes." },
    { tab: "tasks", el: ".hero", name: "Home", title: "Your day at a glance", text: "What's due today, your points, the clicker, and a quick check-in: green, yellow or red. Red pauses everything at once." },
    { tab: "tasks", el: "#people-bar", name: "Home", only: () => many(), title: "One person at a time", text: "Tap someone here to see only what's between the two of you. Every relationship is private: no partner sees what you share with another." },
    { tab: "tasks", el: "#tasks", from: "#tasks > .section-head", name: "Tasks", title: "Tasks and routines", text: "Once or repeating, and some ask for a photo, a voice recording, a walk or a number of steps. Ticking one off earns points. Routines go step by step. 🙋 Ask is for requests, like a reward or a change to a task." },
    { tab: "rewards", el: "#rewards", name: "Rewards", title: "Spend your points", text: "Treats you agree on together. Use one now, save it for later, or gift one to each other." },
    { tab: "connect", el: "#checkin-form", name: "Check-in", title: "Say how you are", text: "Any time, with a few words if you like. Yellow means slow down and talk. Red stops everything, no questions asked, and only you can resume." },
    { tab: "connect", el: "#chats-panel", name: "Check-in", title: "Messages and letters", text: "Chat with each partner, or in a group, with pictures, GIFs and voice messages (📎) if you like. Below it are sealed letters, which open when you choose." },
    { tab: "agreements", el: "#agreements", name: "Agreements", title: "What you both said yes to", text: "Rules, limits, aftercare, and anything that could cost points. Nothing here counts until you both agree, and either of you can withdraw." },
    { more: true, el: "#more-menu", name: "More", title: "Four more pages", text: "Progress, Tracker, Profile and Settings are in this menu. Let's look at each." },
    { tab: "history", el: "#history", name: "Progress", title: "See how far you've come", text: "Streaks, badges, training goals and what happened lately." },
    { tab: "tracker", el: "#tracker-list", name: "Tracker", title: "Find each other", text: "Only after you both agree to share locations, and each of you switches on your own. Your phone tells you whenever someone looks, keeps no history, and you can switch it off any time." },
    { tab: "tracker", el: "#my-routes", name: "Tracker", title: "Your walking routes", text: "🔴 Record a route by walking it once, or tap 📂 GPX for a list of the route files on your phone. Routes stay on this phone until you use one: send it to whoever sets your tasks, or make a walk task with it." },
    { tab: "tracker", name: "Tracker", art: WALK_ART, title: "Following a route", text: "Open a walk task and tap Start walk. The path lies ahead of you and turns as you turn, with a sign before each bend. Wander off and the phone buzzes. Your partner sees how it went; the exact path only if you choose to share it. “I'm not safe” stops the walk at once." },
    { tab: "profile", el: "#profile", name: "Profile", title: "Make it yours", text: "Your name, picture and role with each partner. ✨ Look changes the colours, text size and even the app's icon." },
    { tab: "settings", name: "Staying in touch", art: art(["📱", "You"], "🔒", ["📱", "Partner"]), title: "No company in the middle", text: "Most apps send your messages and notifications through a company's servers. Pup Tracker doesn't: no account, no cloud, and nobody else who could read along. So your phones do that work themselves, and two settings make it run well. The next two steps show them." },
    { tab: "settings", el: "#live-panel", name: "Staying in touch", big: true, art: art(["📱", "Partner"], "🔔", ["📱", "You"]), title: "1. Live notifications", text: "Other apps get woken up by a company's server. This one has to listen for your partner itself. Switch this on, on both phones, and clicks, messages and a red check-in show up within seconds, even with the app closed. Off, they can wait until you open the app. It costs a little battery and one small permanent notification." },
    { tab: "settings", el: "#remote-card", name: "Staying in touch", big: true, art: art(["📱", "You"], "🔒", ["🖥️", "Your relay"], "🔒", ["📱", "Partner"]), title: "2. A relay computer", text: "On the same Wi-Fi your phones find each other. Apart, they need a place to meet. Instead of a company's server, that's a small free program on a Windows computer at one of your homes. It passes on sealed data it can't read, and keeps it until the other phone is there. Live notifications need it too when you're apart. One relay is enough for both of you." },
    { tab: "settings", el: "#settings .section-head", name: "Settings", title: "The rest of Settings", text: "Take a break, sounds, reminders, home-screen widgets and updates. Export a backup now and then: everything is only on your phones, so nobody else has a copy. 🐾 Show the tour plays this again." },
    { end: true, title: "Now set it up 🤝", text: "Three things make it work, best in this order. You can pause or unlink at any time." }
  ];
  let tourSteps = [], tourAt = -1, tourFrom = "tasks", tourTimers = [];
  function tourLayer() {
    let l = $("#tour");
    if (l) return l;
    l = document.createElement("div");
    l.id = "tour";
    // The dark veil has two holes in it: the part of the page, and the button that leads there.
    l.innerHTML = `<svg class="tour-veil" width="100%" height="100%" aria-hidden="true">
        <defs><mask id="tour-mask" maskUnits="userSpaceOnUse" x="0" y="0" width="100%" height="100%"><rect width="100%" height="100%" fill="#fff"/><rect class="tour-hole" data-hole="page" fill="#000"/><rect class="tour-hole" data-hole="tab" fill="#000"/></mask></defs>
        <rect class="tour-dark" width="100%" height="100%" mask="url(#tour-mask)"/>
        <rect class="tour-ring" data-hole="page"/><rect class="tour-ring" data-hole="tab"/>
      </svg>
      <div class="tour-bubble" role="dialog" aria-modal="true" aria-labelledby="tour-title" aria-describedby="tour-text">
        <div class="tour-words"><p class="eyebrow" id="tour-count"></p><div id="tour-art"></div><h3 id="tour-title"></h3><p id="tour-text"></p><div id="tour-todo" hidden></div></div>
        <div class="tour-track" aria-hidden="true"><i></i></div>
        <div class="tour-actions"><button type="button" class="link-button" id="tour-skip">Skip</button><span class="spacer"></span>
          <button type="button" class="secondary small" id="tour-back">Back</button><button type="button" class="primary small" id="tour-next">Next</button></div>
      </div>`;
    document.body.appendChild(l);
    l.addEventListener("click", (e) => {
      const go = e.target.closest("[data-tour-go]");
      if (go) tourGo(go.dataset.tourGo);
      else if (e.target.closest("#tour-skip")) endTour();
      else if (e.target.closest("#tour-back")) showTourStep(tourAt - 1);
      else if (e.target.closest("#tour-next")) { if (tourSteps[tourAt].end) endTour(); else showTourStep(tourAt + 1); }
    });
    window.addEventListener("resize", () => { if (tourAt >= 0) placeTour(true); });
    return l;
  }
  function startTour() {
    if (headless) return;
    closeMore();
    document.querySelectorAll("dialog[open]").forEach((d) => d.close());
    tourSteps = TOUR.filter((x) => !x.only || x.only());
    tourFrom = currentTab;
    tourLayer().hidden = false;
    document.body.classList.add("touring");
    showTourStep(0);
  }
  /** The tour is over. goTo: a place in Settings or Profile to open; otherwise back to where it was started. */
  function endTour(goTo) {
    tourAt = -1;
    tourTimers.forEach(clearTimeout);
    storageSet("pup_tour", "done");
    const l = $("#tour"); if (l) l.hidden = true;
    document.body.classList.remove("touring");
    closeMore();
    if (goTo) {
      selectTab(goTo.tab, false, true);
      if (goTo.el) $(goTo.el).scrollIntoView({ block: "start" });
    } else selectTab(tourFrom, false, true);
    setTimeout(askNotificationsOnce, 400);
  }
  function askNotificationsOnce() {
    if (native && !headless && state.settings.notifications && !storageGet("pup_asked_notifications")) {
      storageSet("pup_asked_notifications", "1");
      callNative("requestNotifications");
    }
  }
  /** What's left to set up, for the last card. Live notifications and the relay need a partner first. */
  function tourTodoHtml() {
    const isPaired = paired(), later = "After you've paired";
    const row = (id, icon, name, hint, done) => `<button type="button" class="tour-do${done ? " done" : ""}" data-tour-go="${id}"><span aria-hidden="true">${done ? "✓" : icon}</span><span><b>${name}</b><small>${done ? "Done" : hint}</small></span></button>`;
    return row("pair", "🤝", "Pair with your partner", "Side by side in seconds, or from afar with a number you both check", isPaired)
      + row("live", "🔔", "Live notifications", isPaired ? "Switch it on, on both phones" : later, isPaired && !!state.settings.live)
      + row("relay", "🖥️", "A relay computer", isPaired ? "About 5 minutes at a Windows computer" : later, isPaired && relayList().length > 0)
      + `<button type="button" class="link-button" data-tour-go="profile">🐾 Set up my profile</button>`;
  }
  function tourGo(where) {
    const shown = (sel) => !$(sel).hidden;
    if (where === "profile") endTour({ tab: "profile" });
    else if (where === "live" && shown("#live-panel")) endTour({ tab: "settings", el: "#live-panel" });
    else if (where === "relay" && shown("#remote-card")) endTour({ tab: "settings", el: "#remote-card" });
    else endTour({ tab: "settings", el: "#pair-card" });
  }
  function showTourStep(i) {
    if (i < 0 || i >= tourSteps.length) return;
    tourAt = i;
    const step = tourSteps[i], l = tourLayer();
    if (step.tab && currentTab !== step.tab) selectTab(step.tab, false, false);
    if (step.more) openMore(); else closeMore();
    const el = tourTarget(step);
    $("#tour-count").textContent = step.start ? "HELLO" : step.end ? "ALL SET" : `${step.name.toUpperCase()} · ${i} OF ${tourSteps.length - 2}`;
    $("#tour-title").textContent = step.title;
    $("#tour-text").textContent = step.text;
    $("#tour-art").innerHTML = step.art && (!el || step.big) ? step.art : "";
    $("#tour-todo").hidden = !step.end;
    $("#tour-todo").innerHTML = step.end ? tourTodoHtml() : "";
    $("#tour-back").hidden = i === 0;
    $("#tour-skip").hidden = !!step.end;
    $("#tour-next").textContent = step.start ? "Show me around" : step.end ? "Done" : "Next";
    l.querySelector(".tour-track i").style.width = `${Math.round(i / (tourSteps.length - 1) * 100)}%`;
    const b = l.querySelector(".tour-bubble");
    l.querySelector(".tour-words").scrollTop = 0;
    b.classList.remove("in"); void b.offsetWidth; b.classList.add("in");
    placeTour(true);
    // Pages can still grow or settle for a moment (pictures, a menu opening): measure again.
    tourTimers.forEach(clearTimeout);
    tourTimers = [80, 300, 700].map((ms) => setTimeout(() => { if (tourAt === i) placeTour(false); }, ms));
    $("#tour-next").focus({ preventScroll: true });
  }
  /** The part of the page a step is about, if it's on the screen at all. */
  function tourTarget(step) {
    const el = step && step.el ? $(step.el) : null;
    return el && !el.closest("[hidden]") && el.offsetHeight > 0 ? el : null;
  }
  /** Light up the step's part of the page and its button. The words sit above the bottom bar, or above the open menu. */
  function placeTour(scroll) {
    const step = tourSteps[tourAt], l = $("#tour");
    if (!step || !l) return;
    const b = l.querySelector(".tour-bubble"), vw = document.documentElement.clientWidth, vh = window.innerHeight;
    const navTop = Math.min(vh, $("#bottom-nav").getBoundingClientRect().top || vh);
    const el = tourTarget(step), middle = !step.name;
    b.classList.toggle("middle", middle);
    b.style.bottom = middle ? "" : `${Math.round(vh - (step.more && el ? el.offsetTop : navTop) + 14)}px`;
    const topOf = (n) => ((n === el && step.from && $(step.from)) || n).getBoundingClientRect().top;
    // With several partners their row stays at the top of the screen while the pages scroll under it.
    const bar = $("#people-bar"), barH = el && bar.offsetHeight && el !== bar && bar.compareDocumentPosition(el) & Node.DOCUMENT_POSITION_FOLLOWING ? bar.offsetHeight : 0;
    if (scroll) window.scrollTo(0, el && !step.more ? Math.max(0, window.scrollY + topOf(el) - barH - 14) : 0);
    const bubbleTop = b.offsetTop;
    // The same gap on every side; less of it when the part is close to the edge of the screen, so it stays centred.
    const hole = (name, node, pad, floor) => {
      let x = 0, y = 0, w = 0, h = 0, round = 0;
      if (node) {
        const r = node.getBoundingClientRect();
        const corner = parseFloat(getComputedStyle(node).borderTopLeftRadius) || 0; // a whole page has none: its title needs more room
        const gap = Math.max(0, Math.min(corner ? pad : pad + 5, r.left - 2, vw - 2 - r.right));
        x = r.left - gap; w = r.width + gap * 2; y = Math.max(name === "page" ? barH + 3 : 3, topOf(node) - gap);
        h = Math.max(0, Math.min(floor, r.bottom + gap) - y);
        round = Math.min((corner || 3) + gap, h / 2);
      }
      l.querySelectorAll(`[data-hole="${name}"]`).forEach((n) => {
        const fresh = h > 0 && !(Number(n.getAttribute("height")) > 0); // appears in place; only moves slide
        n.style.transition = fresh ? "none" : "";
        n.style.opacity = h > 0 ? "" : "0";
        if (h > 0) Object.entries({ x, y, width: w, height: h, rx: round }).forEach(([k, v]) => n.setAttribute(k, v.toFixed(1)));
        else { n.style.transition = "none"; n.setAttribute("width", "0"); n.setAttribute("height", "0"); }
        if (fresh) n.getBoundingClientRect();
      });
    };
    hole("page", el, 6, step.more ? vh : bubbleTop - 10);
    const tab = step.more ? $("#tab-more") : step.tab && step.name ? ($(`#bottom-nav [data-tab="${step.tab}"]`) || $("#tab-more")) : null;
    hole("tab", tab, 3, vh);
  }
  $("#tour-again").addEventListener("click", startTour);

  // ------------------------------------------------------------ Profile → Look (2.17)

  const SEG = {
    cards: [["soft", "Soft"], ["glass", "Glass"], ["flat", "Flat"], ["outline", "Outlined"]],
    round: [["sharp", "Sharper"], ["normal", "Normal"], ["round", "Rounder"]],
    size: [[90, "Small"], [100, "Normal"], [115, "Large"], [130, "Larger"]],
    celebrate: [["paws", "🐾 Paws"], ["hearts", "💖 Hearts"], ["stars", "⭐ Stars"], ["sparkles", "✨ Sparkles"], ["off", "None"]]
  };
  const ICON_INFO = { paw: ["🐾", "Paw"], heart: ["💗", "Heart"], bone: ["🦴", "Bone"], collar: ["⭕", "Collar"], discreet: ["☑️", "Discreet", "Named “Checklist”"] };
  function segHtml(name, list, value) {
    return list.map(([v, l]) => `<label><input type="radio" name="look-${name}" value="${esc(String(v))}"${String(v) === String(value) ? " checked" : ""}> ${esc(l)}</label>`).join("");
  }
  function renderLook() {
    if (!$("#look-panel")) return;
    $("#look-bg").innerHTML = L.BACKGROUNDS.map((b) => `<button type="button" class="look-tile${look.bg === b.id ? " on" : ""}" data-look-bg="${b.id}" aria-pressed="${look.bg === b.id}" style="background:${b.bg};color:${b.ink}">
        <span class="look-mini" style="background:${b.card}"><i style="background:${esc(L.accentHex(look))}"></i></span><span>${esc(b.name)}</span></button>`).join("");
    $("#look-accent").innerHTML = L.ACCENTS.map((a) => `<button type="button" class="look-swatch${look.accent === a.id ? " on" : ""}" data-look-accent="${a.id}" aria-pressed="${look.accent === a.id}" aria-label="${esc(a.name)}" style="background:${a.hex}"></button>`).join("")
      + `<button type="button" class="look-swatch custom${look.accent === "custom" ? " on" : ""}" data-look-accent="custom" aria-pressed="${look.accent === "custom"}" aria-label="Your own color" style="${look.accent === "custom" ? `background:${L.accentHex(look)}` : ""}">🎨</button>`;
    $("#look-hue-box").hidden = look.accent !== "custom";
    $("#look-hue").value = look.hue;
    for (const k of ["cards", "round", "size", "celebrate"]) $("#look-" + k).innerHTML = segHtml(k, SEG[k], look[k]);
    $("#look-size").closest("fieldset").hidden = !native;  // text size is Android's (WebView text zoom)
    $("#look-motion").checked = look.motion !== "off";
    const partners = book.order.filter((id) => id !== myId()).map((id) => [id, relById(id)]).filter(([, st]) => st && st.partner);
    $("#look-partners-box").hidden = !partners.length;
    $("#look-partners").innerHTML = partners.map(([id, st]) => `<div class="look-partner"><span class="look-pname">${esc(partnerNameOf(st))}</span><span class="look-swatches small">${PERSON_COLORS.map((c) => `<button type="button" class="look-swatch${personColor(id) === c ? " on" : ""}" data-look-partner="${esc(id)}" data-color="${c}" aria-label="${esc(partnerNameOf(st))}: this color" style="background:${c}"></button>`).join("")}</span></div>`).join("");
    $("#look-icon-box").hidden = !native || callNative("appIcon") === undefined;
    $("#look-icon").innerHTML = L.ICONS.map((i) => `<button type="button" class="look-tile icon${look.icon === i ? " on" : ""}" data-look-icon="${i}" aria-pressed="${look.icon === i}"><span class="look-icon-face ${i}">${ICON_INFO[i][0]}</span><span>${esc(ICON_INFO[i][1])}</span>${ICON_INFO[i][2] ? `<small>${esc(ICON_INFO[i][2])}</small>` : ""}</button>`).join("");
  }
  $("#look-panel").addEventListener("click", (e) => {
    const bg = e.target.closest("[data-look-bg]");
    if (bg) { look.bg = bg.dataset.lookBg; lookChanged(); return; }
    const ac = e.target.closest("[data-look-accent]");
    if (ac) { look.accent = ac.dataset.lookAccent; if (L.ACCENTS.some((a) => a.id === look.accent)) { state.profile.theme = ["berry", "lilac", "mint", "honey"].includes(look.accent) ? look.accent : state.profile.theme; } lookChanged(); return; }
    const pc = e.target.closest("[data-look-partner]");
    if (pc) { look.partners[pc.dataset.lookPartner] = pc.dataset.color; lookChanged(); return; }
    const ic = e.target.closest("[data-look-icon]");
    if (ic && ic.dataset.lookIcon !== look.icon) {
      const ok = callNative("setAppIcon", ic.dataset.lookIcon);
      if (ok === false) { toast("Couldn't change the icon on this phone."); return; }
      look.icon = ic.dataset.lookIcon; lookChanged();
      toast(look.icon === "discreet" ? "Icon changed: it's called “Checklist” now" : "Icon changed 🐾");
      return;
    }
    if (e.target.closest("#look-reset")) { look = { ...L.DEFAULT, icon: look.icon, partners: {} }; lookChanged(); toast("Back to the original look"); }
  });
  $("#look-panel").addEventListener("change", (e) => {
    const n = e.target.name || "";
    if (n.startsWith("look-")) {
      const k = n.slice(5);
      look[k] = k === "size" ? Number(e.target.value) : e.target.value;
      lookChanged();
      if (k === "celebrate") L.burst(window.innerWidth / 2, window.innerHeight / 2, true); // a preview, in the middle
      return;
    }
    if (e.target.id === "look-motion") { look.motion = e.target.checked ? "on" : "off"; lookChanged(); }
  });
  $("#look-hue").addEventListener("input", (e) => { look.hue = Math.max(0, Math.min(359, Number(e.target.value) || 0)); L.apply(look, null); lookShown = ""; });
  $("#look-hue").addEventListener("change", () => lookChanged());
  // A soft ring where a button is pressed.
  document.addEventListener("pointerdown", (e) => {
    const b = e.target.closest && e.target.closest(".primary,.secondary,.danger,.person-click,.clicker-btn,.chat-send");
    if (b && !b.disabled) L.ripple(b, e.clientX, e.clientY, b.matches(".clicker-btn,.person-click"));
  }, { passive: true });

  function renderLookForm() {
    const p = state.profile, look = C.avatarLook(p, p.role);
    paintAvatar($("#settings-avatar"), p, p.role);
    $$("#avatar-picker input").forEach((r) => { r.checked = r.value === p.avatar; });
    $$("#badge-picker input").forEach((r) => { r.checked = r.value === (p.badge || ""); });
    $("#frame-select").value = p.frame || "auto";
    $("#collar-select").value = p.collar;
    $("#collar-label").textContent = look.frame === "ring" ? "Ring color" : look.frame === "plain" ? "Color" : "Collar color";
    $("#frame-hint").textContent = `Automatic: a collar for ${pupWord().toLowerCase()}s, a ring for ${ownerWord().toLowerCase()}s.`;
    $("#photo-remove").hidden = !look.photo;
    $("#photo-pick").textContent = look.photo ? "📷 Change photo" : "📷 Use a photo";
    $("#avatar-hint").hidden = !look.photo;
  }

  /** Crop any picture to a centered square (a little above center for portraits) and shrink it to 160 px. */
  const PHOTO_SIZE = 160;
  function squarePhoto(src, w, h) {
    const side = Math.min(w, h);
    const sx = (w - side) / 2, sy = h > w ? (h - side) * 0.35 : (h - side) / 2;
    const canvas = document.createElement("canvas");
    canvas.width = canvas.height = PHOTO_SIZE;
    const g = canvas.getContext("2d");
    g.imageSmoothingQuality = "high";
    g.fillStyle = "#241a2d"; g.fillRect(0, 0, PHOTO_SIZE, PHOTO_SIZE); // transparent pictures get a dark background
    g.drawImage(src, sx, sy, side, side, 0, 0, PHOTO_SIZE, PHOTO_SIZE);
    for (const q of [0.85, 0.7, 0.55]) {
      const url = canvas.toDataURL("image/jpeg", q);
      if (C.validPhoto(url)) return url;
    }
    return null;
  }
  function setPhoto(url) {
    if (!C.validPhoto(url)) { toast("That picture couldn't be used. Try another one."); return; }
    state.profile.photo = url;
    settingsChanged("Photo saved"); renderLookForm();
  }
  async function photoFromFile(file) {
    if (!file || !/^image\//.test(file.type)) { toast("Please choose a picture."); return; }
    try {
      const bmp = await createImageBitmap(file);
      const url = squarePhoto(bmp, bmp.width, bmp.height);
      if (bmp.close) bmp.close();
      setPhoto(url);
    } catch (e) { toast("That picture couldn't be read. Try another one."); }
  }
  $("#photo-pick").addEventListener("click", () => {
    // The Android app picks and shrinks the photo natively (system photo picker, no storage permission).
    if (native && typeof native.pickPhoto === "function") callNative("pickPhoto");
    else $("#photo-input").click();
  });
  $("#photo-input").addEventListener("change", (e) => { const f = e.target.files && e.target.files[0]; e.target.value = ""; photoFromFile(f); });
  $("#photo-remove").addEventListener("click", async () => {
    if (!(await ask("Remove your photo?", "Your avatar goes back to the picture you chose below.", "Remove"))) return;
    state.profile.photo = ""; settingsChanged("Photo removed"); renderLookForm();
  });
  $("#frame-select").addEventListener("change", (e) => { if (C.AVATAR_FRAMES.includes(e.target.value)) { state.profile.frame = e.target.value; settingsChanged(); renderLookForm(); } });
  $("#badge-picker").addEventListener("change", (e) => { if (C.AVATAR_BADGES.includes(e.target.value)) { state.profile.badge = e.target.value; settingsChanged(); renderLookForm(); } });

  function settingsChanged(msg) {
    C.touchMember(state, Date.now());
    save(); renderAll(); pushLive();
    if (msg) toast(msg);
  }

  $("#display-name").addEventListener("change", (e) => { state.profile.name = e.target.value.trim().slice(0, 32) || "Pup"; e.target.value = state.profile.name; settingsChanged("Name saved"); });
  $("#avatar-picker").addEventListener("change", (e) => { if (C.ALL_AVATARS.includes(e.target.value)) { state.profile.avatar = e.target.value; settingsChanged(); renderLookForm(); } });
  $("#collar-select").addEventListener("change", (e) => { if (C.COLLARS.includes(e.target.value)) { state.profile.collar = e.target.value; settingsChanged(); renderLookForm(); } });
  /**
   * The relationship where this phone's person is the pup (owner/pup roles), if any. For them the clicker sound is a
   * reward their owner gives, so hearing it on demand is a self-click, at the agreed price (2.5.11).
   */
  /** Play a sound to try it out. Where the clicker isn't free (paidClickRel), only Test plays it, as a self-click at the agreed price. */
  function previewSound(kind, viaTest) {
    const rel = kind === "clicker" ? paidClickRel() : null;
    if (!rel) { playSound(kind); return; }
    if (viaTest) withRel(rel, selfClick);
  }
  $("#sound-select").addEventListener("change", (e) => { state.settings.sound = e.target.value; settingsChanged(); previewSound(state.settings.sound); });
  $("#volume-range").addEventListener("change", (e) => { state.settings.volume = Math.max(0, Math.min(1, Number(e.target.value) / 100)); settingsChanged(); previewSound(state.settings.sound); });
  $("#sound-test").addEventListener("click", () => previewSound(state.settings.sound === "off" ? "clicker" : state.settings.sound, true));
  $("#notification-toggle").addEventListener("change", (e) => {
    state.settings.notifications = e.target.checked;
    if (e.target.checked) callNative("requestNotifications");
    settingsChanged(e.target.checked ? "Reminders on" : "Reminders off");
    renderNotifStatus();
  });
  $("#lead-select").addEventListener("change", (e) => {
    const v = e.target.value;
    state.settings.countdown = v === "countdown";
    if (v !== "countdown") state.settings.leadMinutes = Number(v);
    settingsChanged("Reminder timing saved");
  });
  $("#quiet-toggle").addEventListener("change", (e) => { state.settings.quietEnabled = e.target.checked; $("#quiet-times").hidden = !e.target.checked; settingsChanged(); });
  for (const id of ["quiet-start", "quiet-end"]) {
    $("#" + id).addEventListener("change", (e) => {
      if (C.parseHHMM(e.target.value) === null) { e.target.value = state.settings[id === "quiet-start" ? "quietStart" : "quietEnd"]; return; }
      state.settings[id === "quiet-start" ? "quietStart" : "quietEnd"] = e.target.value; settingsChanged("Quiet hours saved");
    });
  }
  $("#privacy-select").addEventListener("change", (e) => { state.settings.notificationPrivacy = e.target.value; settingsChanged(); });
  $("#notif-settings").addEventListener("click", () => callNative("openNotificationSettings"));

  /** Pausing is about you: every partner sees it. */
  function setPaused(paused) {
    if (state.settings.paused === paused) return;
    const now = Date.now();
    for (const st of allRels()) {
      st.settings.paused = paused; st.settings.pausedAt = paused ? now : 0;
      C.touchMember(st, now);
      st.activity.push({ id: C.newId("a"), at: now, by: st.deviceId, type: paused ? "paused" : "resumed", ref: "", text: "" });
      if (st.partner) dirty.add(relOf(st));
    }
    save(); renderAll(); fillSettingsForm();
    toast(paused ? "Paused. Take the time you need 🌙" : "Welcome back 🐾");
  }
  $("#pause-toggle").addEventListener("change", (e) => setPaused(e.target.checked));
  $("#pause-resume").addEventListener("click", () => setPaused(false));

  $("#role-group").addEventListener("change", (e) => {
    state = roleRel(); // with several partners: your role with the one picked above
    const p = state.profile;
    const blocked = C.roleChangeBlocked(state);
    if (blocked) { fillSettingsForm(); toast(blocked); return; }
    p.role = e.target.value;
    // Swap the untouched starting avatar for one that fits the new role.
    if (p.role === "organizer" && p.avatar === "🐶") p.avatar = "👑";
    else if (p.role !== "organizer" && p.avatar === "👑") p.avatar = "🐶";
    settingsChanged("Role saved"); renderAvatarPicker(); renderLookForm();
  });
  $("#role-names").addEventListener("change", (e) => { if (C.ROLE_NAMES[e.target.value]) { state.settings.roleNames = e.target.value; settingsChanged("Role names saved"); renderAvatarPicker(); renderLookForm(); } });
  $("#checkin-reminder-toggle").addEventListener("change", (e) => {
    state.settings.checkinReminder = e.target.checked; $("#checkin-time-row").hidden = !e.target.checked;
    if (e.target.checked && state.settings.notifications) callNative("requestNotifications");
    settingsChanged(e.target.checked ? "Daily check-in reminder on" : "Daily check-in reminder off");
  });
  $("#checkin-time").addEventListener("change", (e) => {
    if (C.parseHHMM(e.target.value) === null) { e.target.value = state.settings.checkinTime; return; }
    state.settings.checkinTime = e.target.value; settingsChanged("Check-in time saved");
  });

  function renderNotifStatus() {
    const info = nativeJson("getInfo");
    const el = $("#notif-status"), btn = $("#notif-settings");
    if (!info) { el.textContent = "Reminders work in the Android app."; btn.hidden = true; return; }
    $("#app-version").textContent = `Pup Tracker ${info.version || ""} · Android ${info.release || ""}`;
    const allowed = info.notifications === "granted";
    el.textContent = !state.settings.notifications ? "Reminders are off."
      : allowed ? "Notifications are allowed for Pup Tracker."
      : "Notifications are blocked for Pup Tracker, so reminders won't appear. The app keeps working normally.";
    btn.hidden = allowed || !state.settings.notifications;
    const exactEl = $("#exact-status"), exactBtn = $("#exact-settings");
    if (info.exactAlarms === "denied") {
      exactEl.textContent = "Android may deliver reminders a few minutes late to save battery. For on-the-minute reminders, allow “Alarms & reminders” for Pup Tracker.";
      exactBtn.hidden = !state.settings.notifications;
    } else {
      exactEl.textContent = "Reminders are delivered at the exact minute.";
      exactBtn.hidden = true;
    }
  }
  $("#exact-settings").addEventListener("click", () => callNative("openExactAlarmSettings"));

  // ------------------------------------------------------------ backup

  function download(name, text) {
    const blob = new Blob([text], { type: "application/json" });
    const url = URL.createObjectURL(blob), a = document.createElement("a");
    a.href = url; a.download = name; document.body.appendChild(a); a.click(); a.remove();
    setTimeout(() => URL.revokeObjectURL(url), 1000);
  }

  $("#export-data").addEventListener("click", () => {
    const json = JSON.stringify(many() ? C.serializeBookBackup(book, Date.now()) : C.serializeBackup(allRels()[0], Date.now()), null, 2);
    const name = `pup-tracker-backup-${C.formatLocal(new Date()).slice(0, 10)}.json`;
    if (native) callNative("saveFile", name, json); else { download(name, json); toast("Backup exported"); }
  });
  $("#import-data").addEventListener("click", () => { if (native) callNative("openFile"); else $("#import-file").click(); });
  $("#import-file").addEventListener("change", async (e) => {
    const f = e.target.files && e.target.files[0];
    e.target.value = "";
    if (f) importText(await f.text());
  });

  /** A sub can't restore a backup into a relationship their owner leads (2.10.2): an edited file could add points. */
  function mayImportInto(st) { const r = C.roles(st); return !(st.partner && r.mode === "owner-pup" && r.pup === st.deviceId); }
  const OWNER_KEEPS = "What you share with your owner comes back from their phone when you sync, so a backup can't be restored into it.";
  async function importText(text) {
    let obj = null;
    try { obj = JSON.parse(text); } catch (e) { obj = null; }
    if (obj && obj.format === C.BOOK_BACKUP_FORMAT) { importBook(obj); return; }
    if (!mayImportInto(state)) { await ask("Your owner keeps this safe", OWNER_KEEPS, "OK", { alertOnly: true }); return; }
    const res = C.parseBackup(text, ctx());
    if (!res.ok) {
      await ask("Couldn't import that file", "Nothing was changed. " + res.errors.slice(0, 3).join(" · "), "OK", { alertOnly: true });
      return;
    }
    const open = res.data.tasks.filter((t) => !t.deleted).length;
    if (!await ask("Import this backup?", many() ? `It has ${open} tasks and will replace the tasks, points, rewards and settings you share with ${partnerNameOf(state)}.`
      : `It has ${open} tasks and will replace the tasks, points, rewards and settings on this phone.`, "Import", { danger: true })) return;
    C.applyData(state, res.data, Date.now());
    save(); renderAll(); fillSettingsForm(); renderNotifStatus();
    toast("Backup imported 🐾");
  }

  /** A backup of several relationships: each goes back into the relationship with the same partner. */
  async function importBook(obj) {
    const found = [];
    const order = Array.isArray(obj.order) ? obj.order : [];
    for (const id of order) {
      const st = book.rels[id], part = obj.rels && obj.rels[id];
      if (!st || !part || !mayImportInto(st)) continue; // a relationship you're the sub in comes back from your owner
      const res = C.parseBackup(JSON.stringify(part), ctx());
      if (res.ok) found.push({ st, data: res.data });
    }
    if (!found.length && !paired() && obj.solo) { const res = C.parseBackup(JSON.stringify(obj.solo), ctx()); if (res.ok) found.push({ st: book.solo, data: res.data }); }
    if (!found.length) {
      const blocked = order.some((id) => book.rels[id] && !mayImportInto(book.rels[id]));
      await ask(blocked ? "Your owner keeps this safe" : "Nothing to import", blocked ? OWNER_KEEPS : "That backup is from relationships this phone doesn't have. Pair with those partners first.", "OK", { alertOnly: true });
      return;
    }
    const names = andList(found.map((x) => partnerNameOf(x.st) || "you"));
    if (!await ask("Import this backup?", `It replaces what you share with ${names}.`, "Import", { danger: true })) return;
    for (const x of found) { C.applyData(x.st, x.data, Date.now()); if (x.st.partner) dirty.add(relOf(x.st)); }
    save(); renderAll(); fillSettingsForm(); renderNotifStatus();
    toast("Backup imported 🐾");
  }

  $("#reset-demo").addEventListener("click", async () => {
    const msg = paired() ? `All tasks, points and rewards on this phone go back to the demo set. Shared tasks will come back from ${many() ? "your partners" : "your partner"} on the next sync.` : "All tasks, points, rewards and settings on this phone go back to the demo set. This can't be undone unless you have a backup.";
    if (!await ask("Reset to demo data?", msg, "Reset", { danger: true })) return;
    const reset = (old) => {
      // Paired: no demo tasks (2.10.2), they'd sync to the partner as new tasks with points.
      const fresh = C.createState({ now: Date.now(), deviceId: old.deviceId, empty: !!old.partner });
      fresh.partner = old.partner; fresh.members = { ...old.members, ...fresh.members };
      if (old.partner && !C.roleLock(fresh)) fresh.profile.role = old.profile.role; // your role with each partner stays
      C.settleRoles(fresh, Date.now()); // a reset keeps the locked roles
      return fresh;
    };
    if (paired()) book.order.forEach((id) => { book.rels[id] = reset(book.rels[id]); });
    else book.solo = reset(book.solo);
    state = allRels()[0];
    save({ noSync: true }); renderAll(); fillSettingsForm();
    toast("Demo data restored");
  });

  // ------------------------------------------------------------ Together: local Wi-Fi pairing & sync

  let syncStatus = { paired: false, peers: [] };
  let pairing = null;      // { code, addresses, port, expiresAt } while showing a code
  let joinBusy = false;
  const syncBusy = new Set();   // partners being synced with right now
  const syncMsg = new Map();    // partner → how the last sync went

  function peerStatus(id) { return (syncStatus.peers || []).find((p) => p && p.deviceId === id) || null; }
  /** A relationship whose pairing Android still has, so it can sync. */
  function linked(st) { return !!(st && st.partner && peerStatus(st.partner.deviceId)); }
  function linkedIds() { return allRels().filter(linked).map(relOf); }

  /** The role you take in a new pairing: your role while unpaired, else the one picked for the new partner. */
  function pairRole() {
    const sel = $("#pair-role");
    const role = sel ? sel.value : storageGet("pup_pair_role");
    if (C.ROLES.includes(role)) return role;
    return paired() ? "solo" : state.profile.role;
  }

  /** A new (or renewed) pairing gets its own relationship, where you take `role`. */
  function addPartner(peer, role) {
    const id = peer && peer.deviceId;
    if (typeof id !== "string" || !/^[A-Za-z0-9_-]{1,64}$/.test(id)) return null;
    const now = Date.now();
    const st = C.addRel(book, id, role, now);
    if (!st) return null;
    const theirRole = C.ROLES.includes(peer.role) ? peer.role : "solo";
    st.partner = { deviceId: id, name: String(peer.name || "Partner").slice(0, 32), role: theirRole, pairedAt: now };
    // A record left from an earlier pairing mustn't decide the roles: use what the phone says now.
    if (st.members[id]) st.members[id] = { ...st.members[id], role: theirRole };
    C.settleRoles(st, now);
    st.activity.push({ id: C.newId("a"), at: now, by: st.deviceId, type: "paired", ref: "", text: st.partner.name });
    return st;
  }

  function refreshSyncStatus() {
    const s = nativeJson("getSyncStatus");
    syncStatus = s || { paired: false, peers: [] };
    if (!Array.isArray(syncStatus.peers)) syncStatus.peers = [];
    // Only a clear answer from Android changes who you're paired with; an empty one (say while the page is still
    // starting) must never unlink anyone or unlock their roles.
    if (s && Array.isArray(s.peers)) {
      let changed = false;
      // Paired while the page wasn't listening (say it reloaded mid-pairing): add them now.
      for (const p of s.peers) if (p && !book.rels[p.deviceId] && addPartner(p, pairRole())) { changed = true; joinRole = ""; }
      // The only partner's pairing is gone from Android: back to "Just me", keeping everything (as before 2.0).
      if (book.order.length === 1 && !peerStatus(book.order[0])) { C.removeRel(book, book.order[0], Date.now()); changed = true; }
      if (changed) { if (!allRels().includes(state)) state = allRels()[0]; persist(); fillSettingsForm(); pushLive(); }
    }
    if (syncStatus.pairing && !pairing) pairing = { code: syncStatus.code, addresses: syncStatus.addresses || [], port: syncStatus.port, expiresAt: syncStatus.expiresAt };
    if (!syncStatus.pairing) pairing = null;
    if (syncStatus.remoteVerify && !sasShowing) showSas(syncStatus.remoteVerify); // e.g. back from the messenger
    renderTogether(); renderRemote(); renderHeader();
  }

  function deviceInfo() {
    const role = pairRole();
    storageSet("pup_pair_role", role); // the pairing finishes later: remember the role picked for it
    return JSON.stringify({ deviceId: state.deviceId, name: state.profile.name, role });
  }

  /** Your role (with several partners: with the one picked in the card), greyed out while paired roles are locked. */
  function roleRel() { return many() ? formRel($("#role-card")) : state; }
  function renderRolePicker() {
    relPicker($("#role-card"), null, { keep: true });
    withRel(roleRel(), () => {
      const blocked = C.roleChangeBlocked(state);
      $$('#role-group input').forEach((r) => { r.checked = r.value === state.profile.role; r.disabled = !!blocked; });
      $("#role-group").classList.toggle("locked", !!blocked);
      $("#role-lock").hidden = !blocked;
      $("#role-lock").textContent = blocked ? `🔒 ${blocked}` : "";
      const rm = R();
      $("#role-mode").textContent = !state.partner ? (state.profile.role === "solo" ? "Just you: you set up and do everything." : "Not paired yet: you can do everything until you pair.")
        : rm.mode === "owner-pup" ? (iAmOwner() ? `You're the ${ownerWord().toLowerCase()}; ${personName(rm.pup)} is your ${pupWord().toLowerCase()}.` : `You're the ${pupWord().toLowerCase()}; ${personName(rm.owner)} is your ${ownerWord().toLowerCase()}.`)
        : `You and ${partnerNameOf(state)} both lead: what you set (tasks, routines, goals, rewards) is for ${partnerNameOf(state)}, and what they set is for you, with the same rules both ways. You each have your own points. To have one of you lead, choose ${ownerWord()} on one phone and ${pupWord()} on the other.`;
      $$("#role-group label").forEach((l) => { const input = $("input", l); if (input && l.lastChild && l.lastChild.nodeType === 3) l.lastChild.textContent = " " + roleLabel(input.value); });
    });
  }
  relPickHooks["role-card"] = renderRolePicker;

  function renderTogether() {
    // Keep what's typed in the pairing fields, and which boxes are open, when the card redraws.
    const kept = {}, open = {};
    ["invite-text", "invite-reply", "invite-endpoint", "far-relay", "pair-role", "join-host", "join-code"].forEach((id) => { const el = document.getElementById(id); if (el) kept[id] = el.value; });
    ["add-partner", "join-box", "nearby-help"].forEach((id) => { const el = document.getElementById(id); if (el) open[id] = el.open; });
    renderTogetherBody();
    Object.keys(kept).forEach((id) => { const el = document.getElementById(id); if (el) el.value = kept[id]; });
    Object.keys(open).forEach((id) => { const el = document.getElementById(id); if (el && open[id]) el.open = true; });
  }

  let pairView = ""; // "", "far" or "code": which way of pairing is open

  function renderTogetherBody() {
    renderRolePicker();
    const body = $("#pair-body");
    const resting = allRels().filter((st) => st.partner && (st.members[st.partner.deviceId] || {}).paused).map(partnerNameOf);
    $("#partner-pause").textContent = resting.length ? `${andList(resting)} ${resting.length > 1 ? "are" : "is"} taking a break right now. Their reminders are paused.` : "";
    $("#pair-card h3").textContent = many() ? "Your partners" : paired() ? "Your partner" : "Pair with your partner";
    $("#pair-cta").hidden = !native || paired();
    if (!native) {
      body.innerHTML = `<p class="muted">Pairing works in the Android app. In a browser you can move data between devices with Export and Import backup in Settings.</p>`;
      return;
    }
    const rels = allRels().filter((st) => st.partner);
    if (!rels.length) {
      body.innerHTML = pairFlowHtml(`<p class="muted">Share tasks, points, notes and check-ins with your partner's phone. Everything goes straight between your two phones: no account and no server.</p>`);
      return;
    }
    const busy = !!(pairing || pairView || syncStatus.remoteInvite || syncStatus.remoteJoin || syncStatus.nearby || joinBusy);
    const max = Number(syncStatus.maxPeers) || C.MAX_PARTNERS;
    body.innerHTML = rels.map((st) => partnerCard(st, rels.length === 1)).join("")
      + (rels.length >= max ? `<p class="muted tiny">You're paired with ${rels.length} partners, the most this app allows.</p>`
        : `<details class="join-box" id="add-partner"${busy ? " open" : ""}><summary>➕ Pair with someone else</summary>
          <p class="muted tiny">Each partner gets their own private space: they only see what you share with them, and each has their own points.</p>
          ${pairFlowHtml("")}
        </details>`);
  }

  /** "Your role with them", for a new pairing. */
  function roleLabels() {
    const names = C.ROLE_NAMES[state.settings.roleNames] || C.ROLE_NAMES.organizer;
    return { organizer: `${names[0]}: I lead`, participant: `${names[1]}: they lead`, solo: "We both lead (switches, or just sharing)" };
  }
  function roleOptionsHtml(want) {
    const labels = roleLabels();
    return ["organizer", "participant", "solo"].map((v) => `<option value="${v}"${v === want ? " selected" : ""}>${esc(labels[v])}</option>`).join("");
  }
  function pairRoleHtml() {
    const want = joinRole || (paired() ? (storageGet("pup_pair_role") || "participant") : state.profile.role);
    const opts = roleOptionsHtml(want);
    return `<label for="pair-role">Your role with them</label><select id="pair-role">${opts}</select>
      <p class="muted tiny">They pick the matching role on their phone. You can change it later in Profile.</p>`;
  }

  function partnerCard(st, one) {
    const id = st.partner.deviceId, ps = peerStatus(id), name = esc(partnerNameOf(st));
    const ids = (x) => (one ? ` id="${x}"` : "");
    if (!ps) {
      return `<article class="partner-card" data-rel="${esc(id)}"><p><strong>${name}</strong> <span class="muted tiny">· not linked any more</span></p>
        <p class="muted tiny">This phone no longer has the key for ${name}'s phone, so nothing is shared with them. Pair again to carry on, or remove what you shared from this phone.</p>
        <button class="danger-outline small" data-remove-rel>Remove</button></article>`;
    }
    const busy = syncBusy.has(id);
    const msg = syncMsg.get(id) || (ps.lastSync ? `Last synced ${fmtWhen(ps.lastSync)}.` : "Not synced yet.");
    const hostId = one ? "peer-host" : `peer-host-${id}`;
    const r = remoteInfo();
    const how = r && r.on ? "whenever both phones have the app open, on the same Wi-Fi or over the internet" : "whenever both phones have the app open on the same Wi-Fi";
    const line = r && r.on && ps.remote ? (ps.remote.line === "online" ? " Connected through the relay ✓" : ps.remote.line === "mailbox" ? " Not connected now: changes wait at the relay." : "") : "";
    const head = withRel(st, () => `${miniAvatar(id)}<div class="partner-name"><p><strong>${name}</strong> <span class="role-tag">${esc(roleTag(st))}</span></p>
          <p class="muted tiny"${ids("sync-msg")} role="status">${esc(msg)}${esc(line)}</p></div>`);
    return `<article class="partner-card" data-rel="${esc(id)}" style="${pcStyle(id)}">
        <div class="partner-head">${head}</div>
        <div class="row wrap"><button class="primary small" data-sync-now${ids("sync-now")} ${busy ? "disabled" : ""}>${busy ? "Syncing…" : "Sync now"}</button>
          <button class="danger-outline small" data-unpair${ids("unpair")}>Unlink</button>
          <button type="button" class="link-button peer-help-toggle" data-peer-help aria-expanded="${helpOpen.has(id)}">Not syncing?</button></div>
        <div class="peer-help"${helpOpen.has(id) ? "" : " hidden"}>
          <p class="muted tiny">Paired ${esc(new Date(st.partner.pairedAt || ps.pairedAt || Date.now()).toLocaleDateString())}.</p>
          <p class="muted tiny">Changes go across by themselves ${how}. The phones find each other automatically. If they don't, type ${name}'s address here: it's under "Not syncing?" on their phone.</p>
          <label for="${esc(hostId)}">${name}'s address on this Wi-Fi</label>
          <input id="${esc(hostId)}" class="peer-host" inputmode="decimal" autocomplete="off" placeholder="192.168.1.20" value="${esc(peerAddressText(ps))}">
          <p class="muted tiny">This phone's address: ${esc((syncStatus.addresses || []).join(", ") || "not on Wi-Fi")}</p>
        </div>
      </article>`;
  }

  const helpOpen = new Set(); // partner cards with "Not syncing?" open
  document.addEventListener("click", (e) => {
    const b = e.target.closest("[data-peer-help]");
    if (!b) return;
    const card = b.closest("[data-rel]"), id = card && card.dataset.rel, box = card && card.querySelector(".peer-help");
    if (!box) return;
    box.hidden = !box.hidden;
    b.setAttribute("aria-expanded", String(!box.hidden));
    if (box.hidden) helpOpen.delete(id); else helpOpen.add(id);
  });
  // ----------------------------------------------------------------- remote control of your own relay (2.6.1)
  function renderRelayAdmin() {
    const relay = callNative("relayAdminRelay");
    const known = typeof relay === "string" && relay !== "";
    $("#relay-admin").hidden = relay === undefined; // no bridge (a browser preview)
    $("#relay-admin-setup").hidden = known;
    $("#relay-admin-ready").hidden = !known;
    $("#relay-admin-intro").hidden = known;
    if (!known) relayLock = null;
    renderRelayLock();
  }
  function relayAdminSays(text) { $("#relay-admin-msg").textContent = text; }
  function relayStatusText(j) {
    let st;
    try { st = JSON.parse(j); } catch (e) { return "The relay answered."; }
    if (st.restarting) return "Restarting. Phones reconnect by themselves within a minute or so. Tap Check on it in a moment to see it's back.";
    const up = Number(st.upMs) || 0, h = Math.floor(up / 3600000), m = Math.floor(up / 60000) % 60;
    const ran = h >= 48 ? `${Math.floor(h / 24)} days` : h ? `${h} h ${m} min` : `${m} min`;
    return [`✓ Relay ${st.version || "?"} running for ${ran}.`,
      `${st.lines || 0} phone line${st.lines === 1 ? "" : "s"} open, ${st.kept || 0} letter${st.kept === 1 ? "" : "s"} waiting for phones that are away.`,
      st.update ? `It hands out app ${st.update}.` : "",
      st.canRestart ? "" : "It can't restart itself (started another way)."].filter(Boolean).join(" ");
  }
  // The relay's private setting and key (2.7), from the last answer: { private, key, plainNow, plainPlaces, … } or null.
  let relayLock = null;
  const plural = (n, one, many) => `${n} ${n === 1 ? one : many}`;
  function renderRelayLock() {
    const box = $("#relay-lock");
    const st = relayLock;
    box.hidden = !st || st.private === undefined; // relays before 2.7 have no key
    if (box.hidden) return;
    $("#relay-lock-state").textContent = st.private
      ? "🔒 Private: only phones with the relay's key may use it."
      : "🔓 Open: any Pup Tracker phone that knows the address may use it.";
    $("#relay-lock-seen").textContent = `Right now: ${plural(st.keyedNow || 0, "connection", "connections")} with the key, ${st.plainNow || 0} without. `
      + `In the last day: ${plural(st.keyedPlaces || 0, "network", "networks")} used it with the key, ${st.plainPlaces || 0} without.`
      + (st.web ? ` ${plural(st.web, "connection", "connections")} came as secure web traffic since it started (2.8).` : "");
    $("#relay-lock-toggle").textContent = st.private ? "🔓 Open it to everyone" : "🔒 Make it private";
    $("#relay-lock-copy").hidden = !st.keyCode;
  }
  function onRelayAdmin(d) {
    $("#relay-admin-save").disabled = $("#relay-admin-status").disabled = $("#relay-admin-restart").disabled = $("#relay-lock-toggle").disabled = false;
    if (!d.ok) { relayAdminSays(d.error || "That didn't work."); return; }
    if (d.command === "save") $("#relay-admin-code").value = "";
    renderRelayAdmin();
    let st = null;
    try { st = JSON.parse(d.status); } catch (e) { /* keep the old */ }
    if (st && !st.restarting) { relayLock = Object.assign(st, { relay: d.relay }); renderRelayLock(); }
    const lockNews = d.command === "private" ? "🔒 It's private now. " : d.command === "open" ? "🔓 It's open to every Pup Tracker phone again. " : "";
    relayAdminSays((d.command === "save" ? "Code saved. " : "") + lockNews + relayStatusText(d.status));
  }
  $("#relay-lock-toggle").addEventListener("click", async () => {
    const st = relayLock;
    if (!st) return;
    if (!st.private) {
      const left = (st.plainNow || 0) > 0 || (st.plainPlaces || 0) > 0;
      const msg = "Phones without the relay's key will be turned away. Your partners' phones learn the key from yours at the next sync (on Pup Tracker 2.7 or newer). "
        + (left ? "Some phones used it without the key lately: if one of them has an older Pup Tracker, it stops syncing through the relay until it updates (it still syncs on the same Wi-Fi, and app updates keep working). " : "")
        + "You can open it again any time.";
      if (!(await ask("Make the relay private?", msg, "Make it private"))) return;
    }
    $("#relay-lock-toggle").disabled = true;
    relayAdminSays(st.private ? "Opening the relay…" : "Making the relay private…");
    callNative("relayAdmin", st.private ? "open" : "private");
  });
  $("#relay-lock-copy").addEventListener("click", () => {
    const st = relayLock;
    if (!st || !st.keyCode) return;
    const k = st.keyCode.replace(/(.{4})(?=.)/g, "$1-");
    // Plain text for the share sheet (it has Copy too). Only for people the owner would let use the relay.
    callNative("shareText", `Pup Tracker relay (with its key): ${st.relay}#${k}
In Pup Tracker: Settings, Stay in sync when apart, relay address: paste it there.`);
  });
  $("#relay-admin-save").addEventListener("click", () => {
    const code = $("#relay-admin-code").value.trim();
    if (!code) { relayAdminSays("Type the code from admin-code.txt first."); return; }
    $("#relay-admin-save").disabled = true;
    relayAdminSays("Checking the code with the relay…");
    callNative("relayAdminSave", "", code);
  });
  $("#relay-admin-status").addEventListener("click", () => {
    $("#relay-admin-status").disabled = true;
    relayAdminSays("Asking the relay…");
    callNative("relayAdmin", "status");
  });
  $("#relay-admin-restart").addEventListener("click", async () => {
    if (!(await ask("Restart the relay?", "Everyone using it loses the connection for a few seconds; phones reconnect by themselves and letters waiting there are kept. Useful after updating the relay or if it seems stuck.", "Restart"))) return;
    $("#relay-admin-restart").disabled = true;
    relayAdminSays("Asking the relay to restart…");
    callNative("relayAdmin", "restart");
  });
  $("#relay-admin-forget").addEventListener("click", () => { callNative("relayAdminForget"); relayAdminSays("Code forgotten on this phone."); renderRelayAdmin(); });

  /** Pairing: one in progress, or the ways to start. */
  function pairFlowHtml(intro) {
    const nearby = nearbyHtml();
    if (nearby) return nearby;
    const remote = remotePairingHtml();
    if (remote) return remote;
    if (pairing) {
      const mins = Math.max(0, Math.ceil(((pairing.expiresAt || 0) - Date.now()) / 60000));
      return `<p>On your partner's phone, open <strong>Settings → Pair with a code → Enter a code</strong> and type:</p>
        <div class="pair-code" aria-label="Pairing code ${esc(pairing.code.split("").join(" "))}">${esc(pairing.code)}</div>
        <p>Address: <strong>${esc((pairing.addresses || []).map((a) => `${a}${pairing.port !== 47391 ? ":" + pairing.port : ""}`).join(" or ") || "connect to Wi-Fi first")}</strong></p>
        <p class="muted tiny">The code works once and expires in about ${mins} min. Keep this screen open.</p>
        <button class="secondary" id="pair-cancel">Cancel</button>`;
    }
    if (pairView === "far") return farHtml();
    if (pairView === "code") return codeHtml();
    const plainName = !state.profile.name || state.profile.name === "Pup";
    return `${intro}
      ${pairRoleHtml()}
      <div class="pair-ways">
        <button class="pair-way" id="nearby-start"><span aria-hidden="true">📱</span><strong>We're together</strong><small>Same Wi-Fi, or one phone's hotspot</small></button>
        <button class="pair-way" id="far-start"><span aria-hidden="true">🌐</span><strong>We're apart</strong><small>Send an invite by any messenger</small></button>
      </div>
      ${plainName ? `<p class="muted tiny">Your partner will see you as <strong>${esc(state.profile.name || "Pup")}</strong>. You can set your name in Profile first.</p>` : ""}
      <p class="muted tiny"><button type="button" class="link-button" id="code-start">Pair with a code instead</button> (for a partner on an older version of the app).</p>`;
  }

  /** "We're together": looking for each other, or connecting. */
  function nearbyHtml() {
    const nb = syncStatus.nearby;
    if (!nb) return "";
    if (nb.joining) {
      return `<p><strong>📱 Connecting to ${esc(nb.joining)}'s phone…</strong></p>
        <p class="muted tiny" role="status">${esc(remotePairMsg || "In a moment both phones show the same number.")}</p>
        <button class="secondary" id="nearby-cancel">Cancel</button>`;
    }
    const found = Array.isArray(nb.found) ? nb.found : [];
    return `<p><strong>📱 Looking for your partner's phone…</strong> <span class="spinner" aria-hidden="true"></span></p>
      <p class="muted">On their phone: <strong>Settings → We're together</strong>. When a name shows up below, <strong>one</strong> of you taps it.</p>
      <div class="nearby-list" role="status">${found.length
        ? found.map((f) => `<button class="primary nearby-pick" data-nearby="${esc(f.key)}">🤝 Pair with ${esc(f.name)}</button>`).join("")
        : `<p class="muted tiny">No one yet. Keep both phones on this screen.</p>`}</div>
      <p class="muted tiny">Then both phones show the same 6-digit number. If they match, tap <strong>The numbers match</strong> on both.</p>
      <details class="join-box" id="nearby-help"><summary>Not finding each other?</summary>
        <ul class="muted tiny remote-how">
          <li>Both phones need to be on the same Wi-Fi. Guest, hotel and work networks often keep phones apart: turn on one phone's hotspot and connect the other to it.</li>
          <li>Your partner's app needs to be version 2.2 or newer. Otherwise <button type="button" class="link-button" id="code-from-nearby">pair with a code</button>.</li>
        </ul>
      </details>
      <button class="secondary" id="nearby-cancel">Cancel</button>`;
  }

  function relayList() { const r = remoteInfo(); return (r && r.relays) || []; }

  /** "We're apart": make an invite, or paste one. */
  function farHtml() {
    return `<p><strong>🌐 Pairing from far away</strong></p>
      ${pairRoleHtml()}
      <ol class="pair-steps">
        <li>One of you taps <strong>Make an invite</strong> and sends it by any messenger.</li>
        <li>The other taps the link in it (with a relay computer), or copies the whole message and opens Pup Tracker: it asks "Join?" by itself. Pasting below works too.</li>
        <li>Call or video-chat: both phones show a number. If they match, tap <strong>The numbers match</strong> on both.</li>
      </ol>
      <button class="primary" id="invite-create">💌 Make an invite</button>
      <label for="invite-text">Got an invite? Paste it here</label>
      <div class="row"><input id="invite-text" autocomplete="off" autocapitalize="off" spellcheck="false" placeholder="PUPI1.…"><button class="primary small" id="invite-join">Join</button></div>
      <p class="field-error" id="far-error" role="alert"></p>
      <details class="join-box" ${relayList().length ? "open" : ""}><summary class="muted tiny">🖥️ Relay computer (optional)</summary>
        <p class="muted tiny">If you have a computer at home running the Pup Tracker relay, enter its address. It helps when the phones can't reach each other directly. The phone with the relay should make the invite.</p>
        <div class="row"><input id="far-relay" autocomplete="off" autocapitalize="off" spellcheck="false" placeholder="[2001:db8::5]:48400" value="${esc(relayList().join(", "))}"><button class="secondary small" id="far-relay-check">Check</button></div>
        <p class="muted tiny" id="far-relay-msg" role="status"></p>
      </details>
      <details class="join-box"><summary class="muted tiny">This phone's public address (advanced, optional)</summary>
        <p class="muted tiny">Only if you set up port forwarding on your router for this phone. Leave it empty otherwise.</p>
        <input id="invite-endpoint" autocomplete="off" autocapitalize="off" spellcheck="false" placeholder="home.example.net:47391">
      </details>
      <button class="secondary" id="pair-back">Back</button>`;
  }

  /** The older way on the same Wi-Fi: one phone shows a code and its address, the other types both. */
  function codeHtml() {
    return `<p><strong>🔢 Pair with a code</strong></p>
      <p class="muted tiny">Works with every version of the app. Both phones on the same Wi-Fi. One of you shows a code; the other types it in, with the address shown under it.</p>
      ${pairRoleHtml()}
      <div class="row wrap"><button class="primary" id="pair-host">Show a pairing code</button></div>
      <details class="join-box" id="join-box" ${joinBusy ? "open" : ""}><summary>Enter a code from your partner</summary>
        <label for="join-host">Partner's address</label><input id="join-host" inputmode="decimal" autocomplete="off" placeholder="192.168.1.20">
        <label for="join-code">Pairing code</label><input id="join-code" autocomplete="off" autocapitalize="characters" placeholder="XXXX-XXXX-XXXX" maxlength="14">
        <p class="field-error" id="join-error" role="alert"></p>
        <button class="primary" id="join-go" ${joinBusy ? "disabled" : ""}>${joinBusy ? "Pairing…" : "Pair"}</button>
      </details>
      <button class="secondary" id="pair-back">Back</button>`;
  }

  function peerAddressText(ps) {
    if (!ps || !ps.host) return "";
    const port = Number(ps.port) || 47391;
    return ps.host + (port !== 47391 ? ":" + port : "");
  }

  // Save a typed partner address as soon as the field changes, so a re-render can't lose it.
  document.addEventListener("change", (e) => {
    if (!e.target.matches || !e.target.matches(".peer-host")) return;
    const card = e.target.closest("[data-rel]"), ps = card && peerStatus(card.dataset.rel);
    const hp = splitHostPort(e.target.value);
    if (!ps || !hp) return;
    callNative("setPeerAddress", ps.deviceId, hp.host, hp.port);
    ps.host = hp.host; ps.port = hp.port;
  });

  function splitHostPort(v) {
    const m = /^\s*([0-9.]{7,15}|[0-9a-fA-F:]+%?\w*)(?::(\d{2,5}))?\s*$/.exec(v || "");
    if (!m) return null;
    return { host: m[1], port: m[2] ? Number(m[2]) : 47391 };
  }

  /** Unlink one partner (or remove one whose pairing is already gone). */
  async function unlink(st, gone) {
    if (!st || !st.partner) return;
    const id = st.partner.deviceId, name = partnerNameOf(st) || "your partner";
    const others = book.order.length > 1;
    const text = others
      ? `${gone ? "" : "Sharing stops right away. "}What you and ${name} shared (tasks, points, notes, history) is removed from this phone; ${name}'s phone keeps its own copy. Your other partners aren't affected.${gone ? "" : " You don't need anyone's permission."}`
      : "Sharing stops right away. Each phone keeps its own copy of tasks, points and history. You don't need anyone's permission, and you can pair again anytime.";
    if (!await ask(gone ? `Remove ${name}?` : `Unlink from ${name}?`, text, gone ? "Remove" : "Unlink", { danger: true })) return;
    callNative("unpair", id);
    const now = Date.now();
    if (!others) st.activity.push({ id: C.newId("a"), at: now, by: st.deviceId, type: "unpaired", ref: "", text: name });
    C.removeRel(book, id, now);
    dirty.delete(id); syncBusy.delete(id); syncMsg.delete(id);
    if (!allRels().includes(state)) state = allRels()[0];
    persist(); refreshSyncStatus(); pushLive(); renderLive(); fillSettingsForm(); renderAll();
    toast(others ? `${gone ? "Removed" : "Unlinked from"} ${name}.` : "Unlinked. You're back to \"Just me\".");
  }

  $("#pair-cta").addEventListener("click", () => { selectTab("settings", false, false); $("#pair-card").scrollIntoView({ block: "start" }); });
  $("#status-pill").addEventListener("click", () => { selectTab("settings", false, false); $("#pair-card").scrollIntoView({ block: "start" }); });

  function startNearby() {
    const r = nativeJson("startNearby", deviceInfo());
    if (!r || r.error) { toast(r && r.error ? r.error : "Couldn't start looking. Is Wi-Fi on?"); return; }
    remotePairMsg = ""; refreshSyncStatus();
  }

  document.addEventListener("click", async (e) => {
    // The button itself, even when the tap lands on the emoji or text inside it.
    const t = e.target, id = (t.closest && t.closest("button") || t).id;
    if (id === "nearby-start") {
      startNearby();
    } else if (id === "far-start" || id === "code-start" || id === "code-from-nearby") {
      if (id === "code-from-nearby") callNative("stopNearby");
      pairView = id === "far-start" ? "far" : "code"; refreshSyncStatus();
      if (id === "far-start") checkCopiedInvite();
    } else if (id === "pair-back") {
      pairView = ""; renderTogether();
    } else if (id === "nearby-cancel") {
      callNative("stopNearby"); remotePairMsg = ""; closeSas(); refreshSyncStatus();
    } else if (t.closest && t.closest("[data-nearby]")) {
      if (sasShowing) return; // the other person tapped first: the number is already on screen
      const key = t.closest("[data-nearby]").dataset.nearby;
      const err = callNative("joinNearby", key, deviceInfo());
      if (err) { toast(String(err)); refreshSyncStatus(); return; }
      remotePairMsg = ""; refreshSyncStatus();
    } else if (id === "pair-host") {
      const r = nativeJson("startPairing", deviceInfo());
      if (!r || r.error) { toast(r && r.error ? r.error : "Couldn't start pairing. Is Wi-Fi on?"); return; }
      pairing = r; renderTogether();
    } else if (id === "pair-cancel") {
      callNative("cancelPairing"); pairing = null; renderTogether();
    } else if (id === "join-go") {
      const hp = splitHostPort($("#join-host").value);
      const code = $("#join-code").value.toUpperCase().replace(/[^A-Z0-9]/g, "");
      if (!hp) { $("#join-error").textContent = "Enter the address shown on your partner's phone."; $("#join-host").focus(); return; }
      if (code.length !== 12) { $("#join-error").textContent = "The code has 12 letters and numbers."; $("#join-code").focus(); return; }
      joinBusy = true; renderTogether();
      callNative("joinPairing", hp.host, hp.port, code, deviceInfo());
    } else if (t.closest && t.closest("[data-sync-now]")) {
      const card = t.closest("[data-rel]"), ps = card && peerStatus(card.dataset.rel);
      if (!ps) return;
      const hp = splitHostPort((card.querySelector(".peer-host") || {}).value);
      if (hp) { callNative("setPeerAddress", ps.deviceId, hp.host, hp.port); ps.host = hp.host; ps.port = hp.port; }
      startSync(false, [ps.deviceId]);
    } else if (t.closest && (t.closest("[data-unpair]") || t.closest("[data-remove-rel]"))) {
      const card = t.closest("[data-rel]");
      unlink(card && relById(card.dataset.rel), !!t.closest("[data-remove-rel]"));
    }
  });


  // ------------------------------------------------------------ internet sync (optional: "Stay in sync when apart")

  const ROUTE_LABEL = { wifi: "Wi-Fi", ipv6: "the internet (IPv6, direct)", internet: "the internet (direct)", punch: "the internet (both phones met)", udp: "the internet (both phones met over UDP)", relay: "the internet (through your relay computer)", line: "the relay computer (always connected)" };
  const remoteTesting = new Set();

  function remoteInfo() { return (syncStatus && syncStatus.remote) || null; }

  function renderRemote() {
    const card = $("#remote-card");
    if (!card) return;
    const r = remoteInfo();
    const rels = allRels().filter(linked);
    const show = !!(native && rels.length && r);
    card.hidden = !show;
    if (!show) return;
    const relays = r.relays || [], lineList = r.lines || [];
    const lines = [], warn = [];
    const relayCount = new Set([...relays, ...lineList.map((l) => l.relay)]).size;
    // Internet sync goes through a relay now (2.5.10): there's no switch of its own any more. A saved relay turns it
    // on, clearing the relays turns it off; a phone left with it on and no relay (from before) gets a button to stop.
    if (!r.on) {
      if (relays.length) {
        lines.push(`Relay computer saved: ${esc(relays.join(", "))}, but this phone doesn't use it yet.`);
        warn.push(`<button class="primary small" id="remote-on">Sync through it</button>`);
      } else lines.push("No relay computer yet: your phones sync when they're on the same Wi-Fi.");
    } else {
      for (const l of lineList) {
        const whose = relayCount > 1 || (r.relayFrom || {})[l.relay] ? ` (${esc(relayLabel(l.relay, r, rels))})` : "";
        lines.push(l.connected ? `Connected to ${esc(l.relay)}${whose} ✓${(r.relayKeys || {})[l.relay] ? " 🔒" : ""}`
          : homeOnlyRelay(l.relay) ? `Can't reach ${esc(l.relay)} from here: that address only works on the relay computer's own Wi-Fi. Add the "Address for the app" that PupRelay shows.`
          : `Connecting to ${esc(l.relay)}…${LINE_PROBLEM[l.problem] ? ` (${LINE_PROBLEM[l.problem]})` : ""}`);
      }
      if (!lineList.length) {
        if (relays.length) lines.push(`Relay computer: ${esc(relays.join(", "))}.`);
        else {
          lines.push("No relay computer yet. Without one, syncing while apart rarely gets through.");
          warn.push(`<button class="secondary small" id="remote-off">Only sync on the same Wi-Fi</button>`);
        }
      }
      // Several partners: one line per connection state ("Sam, Kit & Rex: connected…"), not one per person.
      const groups = new Map();
      for (const st of rels) {
        const ps = peerStatus(st.partner.deviceId), pr = ps.remote || {};
        const key = pr.line === "online" ? "online" : pr.line === "mailbox" ? "mailbox" : lineList.some((l) => l.connected) ? "unseen" : "";
        if (rels.length > 1 && key) { if (!groups.has(key)) groups.set(key, []); groups.get(key).push(partnerNameOf(st)); continue; }
        const name = esc(partnerNameOf(st));
        let line = "";
        if (pr.line === "online") line = `${name}: connected through the relay now ✓ Changes reach each other in seconds, even with the app closed.`;
        else if (pr.line === "mailbox") line = `${name}: not connected right now. Changes wait for ${name}'s phone at the relay computer.`;
        else if (lineList.some((l) => l.connected)) line = `${name}: not seen at the relay yet. Their phone needs this version and the same relay (it learns it at your next sync).`;
        if (line && pr.lastRoute && ps.lastSync) line += ` Last synced over ${esc(ROUTE_LABEL[pr.lastRoute] || pr.lastRoute)}.`;
        if (line) lines.push(line);
      }
      const GROUP_LINE = {
        online: (n, many_) => `${n}: connected through the relay now ✓ Changes reach ${many_ ? "each of you" : "each other"} in seconds, even with the app closed.`,
        mailbox: (n) => `${n}: not connected right now. Changes wait for them at the relay computer.`,
        unseen: (n) => `${n}: not seen at the relay yet. Their phone needs this version and the same relay (it learns it at your next sync).`
      };
      for (const [key, names] of groups) lines.push(GROUP_LINE[key](esc(names.length > 4 ? `${names.slice(0, 3).join(", ")} & ${names.length - 3} more` : andList(names)), names.length > 1));
      // Borrowed relays (2.12): someone else's computer, used only with them unless they allow more.
      for (const relay of relays) {
        const from = (r.relayFrom || {})[relay];
        if (!from) continue;
        const st = rels.find((x) => x.partner.deviceId === from), n = esc(st ? partnerNameOf(st) : "a partner");
        lines.push(`${esc(relay)} is ${n}'s relay computer: this phone uses it with ${n}, and with others only if ${n} allows it.`);
      }
      // Which relay each partner meets this phone at, when there's more than one relay around (2.12).
      if (relayCount > 1 && rels.length > 1) {
        const via = rels.map((st) => { const v = ((peerStatus(st.partner.deviceId).remote || {}).via || [])[0]; return v ? `${esc(partnerNameOf(st))} → ${esc(relayLabel(v, r, rels))}` : ""; }).filter(Boolean);
        if (via.length) lines.push(`Meeting relays: ${via.join(" · ")}.`);
      }
      if (r.test) lines.push("Test mode: Wi-Fi is skipped.");
      const who = namesShort();
      if (!state.settings.live) warn.push(`<p class="remote-warn">⚠️ While Pup Tracker isn't on screen, ${esc(who)} can't reach this phone, so changes wait ${relays.length || lineList.length ? (state.settings.bgCheck !== false ? "at the relay computer until this phone's next background check (about every half hour) or until you open it" : "at the relay computer until you open it") : "until you both have it open"}. To stay in sync when you switch apps or lock the phone, turn on Live notifications.</p><button class="primary small" id="remote-live">Turn on Live notifications</button>`);
      else if (r.exactAlarms === false) warn.push(`<p class="remote-warn">⏰ Allow <strong>Alarms &amp; reminders</strong> for Pup Tracker, so a locked phone wakes up on time to check in with ${esc(who)}.</p><button class="secondary small" id="remote-alarms">Allow alarms</button>`);
    }
    $("#remote-status").innerHTML = lines.join("<br>");
    $("#remote-warn").innerHTML = warn.join("");
    // Only the person whose relay it is decides whether partners pass it on (2.12).
    const shareBox = $("#relay-share-box");
    if (shareBox) {
      shareBox.hidden = !(r.on && relays.some((x) => !(r.relayFrom || {})[x]));
      $("#relay-share").checked = !!r.relayShare;
    }
    const rl = $("#remote-relay");
    if (rl && document.activeElement !== rl) rl.value = relays.join(", ");
  }

  /** Whose relay this is, in words (2.12): "the relay you added", "Wren's relay", or its address. */
  function relayLabel(relay, r, rels) {
    const from = (r.relayFrom || {})[relay];
    if (from) { const st = rels.find((x) => x.partner.deviceId === from); return `${st ? partnerNameOf(st) : "a partner"}'s relay`; }
    if ((r.relays || []).includes(relay)) return "the relay you added";
    for (const st of rels) if ((((peerStatus(st.partner.deviceId).remote) || {}).peerRelays || []).includes(relay)) return `${partnerNameOf(st)}'s relay`;
    return relay;
  }

  /** Internet sync on (a relay was saved) or off. */
  function setRemote(on) {
    if (!!(remoteInfo() && remoteInfo().on) === on) return;
    callNative("setRemoteSync", on);
    $("#remote-error").textContent = "";
    refreshSyncStatus();
    if (on) { syncSoon(true); offerLive(); }
  }

  const LINE_PROBLEM = { unreachable: "no answer yet; trying again", "relay needs updating": "the relay computer runs an older relay: update it to 2.5", "relay is full": "the relay is busy", "not a Pup Tracker relay": "that address isn't a Pup Tracker relay", "no relay address": "couldn't look up the address", "private relay": "the relay is private and this phone doesn't have its key: type the address with its key (address#KEY), or sync once on the same Wi-Fi with a partner who has it", "wrong relay key": "the relay didn't take this phone's key (it may have a new one): type the address with its key (address#KEY)" };
  const RELAY_STATE = { ok: "last meeting worked ✓", alone: "reached it, but the other phone didn't come", unreachable: "couldn't reach it last time", private: "it's private and this phone has no key for it", wrongkey: "it didn't take this phone's key" };

  /** Save the relay field if it changed. Returns an error message, or "". */
  function saveRelays(value) {
    const r = remoteInfo();
    const now = ((r && r.relays) || []).join(", ");
    const v = String(value || "").trim();
    if (v === now) return "";
    const err = callNative("setRelays", v);
    if (err) return String(err);
    setRemote(!!v);
    refreshSyncStatus();
    const list = v.split(/[\s,]+/).filter(Boolean).map((x) => x.split("#")[0]);
    if (list.length && list.every(homeOnlyRelay)) toast("Saved. That address only works on the relay computer's own Wi-Fi: for away from home, add the \"Address for the app\" that PupRelay shows too.");
    return "";
  }

  function onRelayCheck(data) {
    const msg = data.ok ? `✓ ${data.relay} answered (${data.ms} ms)${data.keyed === "true" ? ", and this phone has its key 🔒" : ""}.` : String(data.error || "The relay didn't answer.");
    ["#remote-relay-msg", "#far-relay-msg"].forEach((sel) => { const el = $(sel); if (el) el.textContent = msg; });
  }

  function onRemoteTest(data) {
    const peer = String(data.peer || "");
    if (data.waiting) { remoteTesting.add(peer); renderRemote(); return; }
    remoteTesting.delete(peer);
    const name = partnerNameOf(book.rels[peer]) || "your partner";
    if (data.ok) { $("#remote-error").textContent = ""; toast(`Reached ${name} over ${ROUTE_LABEL[data.via] || "the internet"} 🌐`); }
    else $("#remote-error").textContent = data.error || `Couldn't reach ${name} over the internet.`;
    refreshSyncStatus();
  }

  /** A connection code pasted or shared in: { peer } of the partner it came from, or shows the error. */
  function useConnectionCode(text, showError) {
    const res = nativeJson("useRemoteCode", text);
    if (!res || res.error || !book.rels[res.peer]) { showError(res && res.error ? String(res.error) : "Couldn't read that code."); return null; }
    toast(`Got ${partnerNameOf(book.rels[res.peer])}'s connection code. Syncing…`);
    refreshSyncStatus(); syncSoon([res.peer]);
    return res.peer;
  }

  // Where people get PupRelay (2.13.1): the app's GitHub releases, newest first.
  const RELAY_DOWNLOAD = "https://github.com/SynthNest/PupTracker/releases/latest";
  // Sharing the app (2.13.2): every release also carries PupTracker.apk, so this one link always downloads the newest.
  const APP_DOWNLOAD = "https://github.com/SynthNest/PupTracker/releases/latest/download/PupTracker.apk";
  function shareAppText() {
    return `Pup Tracker for Android: ${APP_DOWNLOAD}
Tap the link to download it, then open the file to install. Android asks once to allow installs from your browser. On Samsung, Auto Blocker has to be off while installing (Settings › Security and privacy › Auto Blocker).`;
  }

  function copyRelayLink() {
    const ok = callNative("copyText", RELAY_DOWNLOAD) === true; // the web view's own clipboard isn't allowed here
    toast(ok ? "Link copied." : "Couldn't copy: long-press the link to copy it.");
  }

  // Connection diary (2.15.0): what staying in sync did each day, from the phone's own counts (LineDiary).
  const DIARY_ROWS = [
    ["pings", "Relay pings heard"],
    ["connects", "Connections to the relay"],
    ["silent", "Connections that died silently"],
    ["wakes", "Times Pup Tracker woke the phone"],
    ["slots", "Direct-connection tries"],
    ["checks", "Background checks"],
    ["in", "Letters received"],
    ["out", "Letters sent"],
    ["bytes_in", "Data received through the relay"],
    ["bytes_out", "Data sent through the relay"],
  ];
  function diarySize(n) {
    n = Number(n) || 0;
    return n >= 1048576 ? `${(n / 1048576).toFixed(1)} MB` : n >= 1024 ? `${Math.round(n / 1024)} KB` : `${n} B`;
  }
  function renderDiary() {
    const d = nativeJson("connectionDiary"), box = $("#diary-table"), lines = $("#diary-lines");
    if (!d || !Array.isArray(d.days)) { box.innerHTML = `<p class="muted tiny">Only the Android app keeps a diary.</p>`; lines.textContent = ""; return; }
    const today = d.days.find((x) => x.day === d.today) || {}, all = {};
    for (const x of d.days) for (const k of Object.keys(x)) if (k !== "day") all[k] = (all[k] || 0) + (Number(x[k]) || 0);
    const cell = (o, k) => (k.startsWith("bytes") ? diarySize(o[k]) : String(Number(o[k]) || 0));
    const span = d.days.length > 1 ? `Last ${d.days.length} days` : "All";
    box.innerHTML = `<table class="diary"><thead><tr><th></th><th scope="col">Today</th><th scope="col">${span}</th></tr></thead><tbody>${
      DIARY_ROWS.map(([k, label]) => `<tr><th scope="row">${esc(label)}</th><td>${esc(cell(today, k))}</td><td>${esc(cell(all, k))}</td></tr>`).join("")}</tbody></table>`;
    const ls = Array.isArray(d.lines) ? d.lines : [];
    // 2.18.0: which kind of address the line uses, and what this network taught about the other one.
    const kind = (f) => (Number(f) === 6 ? "IPv6" : "IPv4");
    const net = d.network === "mobile" ? "mobile data" : d.network === "wifi" ? "Wi-Fi" : "";
    const other = (l) => !l.other ? "" : `. ${kind(l.other)} on this network: ${l.otherDown ? "couldn't connect lately"
      : Number(l.otherPing) ? `pings every ${Number(l.otherPing)} min last time${Number(l.otherCeiling) < 25 ? ` (at most ${Number(l.otherCeiling)})` : ""}` : "nothing learned yet"}`;
    lines.textContent = !ls.length ? (d.listening ? "No relay connection right now." : "Nothing is listening right now (the app is closed and Live notifications are off).")
      : (net ? `On ${net}. ` : "") + ls.map((l, i) => `${ls.length > 1 ? `Relay ${i + 1}: ` : "Relay: "}${l.ok ? `connected${l.family ? ` over ${kind(l.family)}` : ""}` : "not connected"}, pings every ${Number(l.ping) || 0} min${Number(l.ceiling) < 25 ? ` (at most ${Number(l.ceiling)} on this network)` : ""}${other(l)}`).join(". ") + ".";
  }

  document.addEventListener("click", (e) => {
    // The button itself, even when the tap lands on the emoji or text inside it.
    const t = e.target, id = (t.closest && t.closest("button") || t).id;
    if (id === "diary-toggle") {
      const b = $("#diary-box"), open = b.hidden;
      b.hidden = !open;
      $("#diary-toggle").setAttribute("aria-expanded", String(open));
      if (open) renderDiary();
    } else if (id === "diary-refresh") {
      renderDiary();
    } else if (id === "diary-clear") {
      callNative("clearConnectionDiary");
      renderDiary();
      toast("Counting from now on.");
    } else if (id === "relay-guide-toggle") {
      const g = $("#relay-guide"), open = g.hidden;
      g.hidden = !open;
      $("#relay-guide-toggle").setAttribute("aria-expanded", String(open));
      if (open) {
        renderRelayAdmin();
        $("#remote-relay").focus();
        if (callNative("relayAdminRelay")) { relayAdminSays("Asking the relay…"); callNative("relayAdmin", "status"); } // shows whether it's private
      }
    } else if (id === "relay-dl-send") {
      callNative("shareText", `Pup Tracker relay for Windows: ${RELAY_DOWNLOAD}
Download PupRelay-…-windows.zip, right-click it → Extract All, open PupRelay.exe, then click "Set it up for me".`);
    } else if (id === "relay-dl-copy") {
      copyRelayLink();
    } else if (id === "share-app") {
      if (callNative("shareText", shareAppText()) === undefined && !native) toast(APP_DOWNLOAD);
    } else if (id === "share-app-copy") {
      toast(callNative("copyText", APP_DOWNLOAD) === true ? "Link copied." : "Couldn't copy: long-press the link to copy it.");
    } else if (id === "remote-on") {
      setRemote(true);
    } else if (id === "remote-off") {
      setRemote(false);
    } else if (id === "remote-relay-save") {
      const err = saveRelays($("#remote-relay").value);
      if (err) { $("#remote-relay-msg").textContent = err; return; }
      const has = !!$("#remote-relay").value.trim();
      $("#remote-relay-msg").textContent = has ? "Saved. Checking it…" : "Relay removed.";
      if (has) callNative("checkRelays");
      syncSoon(true);
    } else if (id === "remote-relay-check" || id === "far-relay-check") {
      const field = id === "far-relay-check" ? $("#far-relay") : $("#remote-relay");
      const msgEl = id === "far-relay-check" ? $("#far-relay-msg") : $("#remote-relay-msg");
      const err = saveRelays(field ? field.value : "");
      if (err) { msgEl.textContent = err; return; }
      msgEl.textContent = "Checking…";
      callNative("checkRelays");
    } else if (id === "remote-live") {
      turnOnLive();
    } else if (id === "remote-alarms") {
      callNative("openExactAlarmSettings");
    }
  });

  function turnOnLive() {
    if (state.settings.live) return;
    state.settings.live = true;
    callNative("requestNotifications");
    settingsChanged("Live notifications on");
    renderLive(); renderRemote();
  }

  /** Apart, a phone that isn't on screen only answers with Live notifications on: offer it once internet sync is on. */
  async function offerLive() {
    if (!native || state.settings.live || !paired()) return;
    const name = namesShort();
    if (await ask("Stay in sync while apart?", `Right now your phones only sync while both have Pup Tracker open. With Live notifications on, this phone keeps answering ${name} when you switch apps or lock it: it checks in every few minutes. Android shows a small permanent notification for it, and it uses a little more battery. ${many() ? "They need" : `${name} needs`} it on too.`, "Turn it on")) turnOnLive();
  }

  /** Just paired side by side: offer to keep syncing when apart (internet sync and Live notifications, in one go). */
  async function offerApart(name) {
    const r = remoteInfo();
    if (!native || !r || r.on) return;
    const yes = await ask("Stay in sync when you're apart?", `Right now you sync when both phones are on the same Wi-Fi. Turn this on, and ask ${name} to do the same, and your phones also sync over the internet, straight to each other (no server). Android shows a small notification while it listens, and it uses a little more battery. You can turn it off anytime in Settings.`, "Turn it on", { cancelLabel: "Not now" });
    if (!yes) return;
    callNative("setRemoteSync", true);
    turnOnLive();
    refreshSyncStatus(); syncSoon(true);
    toast(`Done. ${name} needs to turn it on too.`);
  }

  /** "Share → Pup Tracker" from a messenger: use a connection code, a pairing reply, or fill in an invite. */
  function takeShared() {
    const gpx = native ? callNative("takeSharedGpx") : "";
    if (typeof gpx === "string" && gpx) { useSharedGpx(gpx); return; }
    const text = native ? callNative("takeSharedText") : "";
    if (typeof text !== "string" || !text) return;
    if (/PUPC1\./.test(text)) {
      if (!paired()) { toast("Pair with your partner first."); return; }
      useConnectionCode(text, toast);
    } else if (/PUPR1\./.test(text) && syncStatus.remoteInvite) {
      if (useReply(text)) selectTab("settings", false, true);
    } else if (/PUPR1\./.test(text)) {
      toast("That's your partner's reply, but this phone has no invite waiting any more. Make a new one.");
    } else if (/PUPI1\./.test(text)) {
      offerJoin(text, /^puptracker:/.test(text) ? "link" : "shared");
    } else {
      toast("That isn't a Pup Tracker code.");
    }
  }

  // Apart, nothing arrives by itself unless one phone asks: with internet sync on, ask now and then while the app is open.
  setInterval(() => {
    const r = remoteInfo();
    if (!r || !r.on || document.hidden) return;
    const due = allRels().filter(linked).map((st) => peerStatus(st.partner.deviceId))
      .filter((ps) => !syncBusy.has(ps.deviceId) && Date.now() - (Number(ps.lastSync) || 0) > 90000).map((ps) => ps.deviceId);
    if (due.length) startSync(true, due);
  }, 30000);


  // ------------------------------------------------------------ remote pairing (invite + compare a number)

  let remotePairMsg = "";
  let sasShowing = false;
  const REMOTE_STAGE = {
    connecting: "Connecting to your partner's phone…",
    connected: "Connected. Getting the number ready…",
    meeting: "Got their reply. Both phones are trying to reach each other every half minute…",
    relay: "Meeting your partner's phone at their relay computer. This takes up to half a minute…",
    waiting: "The connection dropped. Still waiting for your partner…",
    retrying: "The connection dropped. Trying again every half minute…",
    noAnswer: "Reached the meeting point, but your partner's phone didn't answer. Ask them to open Pup Tracker (or update it). Still trying every half minute…",
  };

  function remotePairingHtml() {
    const inv = syncStatus.remoteInvite, join = syncStatus.remoteJoin;
    if (inv) {
      const mins = Math.max(0, Math.ceil(((inv.expiresAt || 0) - Date.now()) / 60000));
      return `<p><strong>🌐 Pairing from far away</strong></p>
        <p>Send this invite to your partner by any messenger. It works once and expires in about ${mins} min.</p>
        <button class="primary" id="invite-share">💌 Send the invite</button>
        <p class="muted tiny" role="status">${esc(remotePairMsg || (inv.hasReply ? REMOTE_STAGE.meeting : "Waiting for your partner to open it. You can switch to your messenger: Pup Tracker keeps waiting (you'll see its notification)."))}</p>
        <p class="muted tiny">When they join, both phones show the same 6-digit number. Compare it on a call or video chat before you confirm, so you know it's really them.</p>
        <label for="invite-reply">Reply from your partner (only if their phone asks them to send one)</label>
        <div class="row"><input id="invite-reply" autocomplete="off" autocapitalize="off" spellcheck="false" placeholder="PUPR1.…"><button class="secondary small" id="invite-reply-use">Use</button></div>
        <p class="field-error" id="invite-error" role="alert"></p>
        ${pairTraceHtml(inv.trace)}
        <button class="secondary" id="invite-cancel">Cancel</button>`;
    }
    if (join) {
      return `<p><strong>🌐 Joining your partner's invite</strong></p>
        <p class="muted tiny" role="status">${esc(remotePairMsg || REMOTE_STAGE.connecting)}</p>
        ${join.reply && join.relays ? `<p class="muted tiny">Taking more than a minute? Also send your partner this reply. With it their phone tries to reach yours directly too, not only through the relay computer.</p>
        <button class="secondary" id="join-reply-share">💌 Send a reply too</button>`
        : join.reply ? `<p>Your partner's phone couldn't be reached directly. Send them this reply. Then keep Pup Tracker open: the phones try to reach each other every half minute.</p>
        <button class="primary" id="join-reply-share">💌 Send the reply</button>` : ""}
        ${pairTraceHtml(join.trace)}
        <button class="secondary" id="join-remote-cancel">Cancel</button>`;
    }
    return "";
  }

  /** What the last few tries did (2.5.5), folded away: for when pairing from far away doesn't get anywhere. */
  let pairTraceOpen = false;
  function pairTraceHtml(lines) {
    if (!Array.isArray(lines) || !lines.length) return "";
    return `<details class="join-box" id="pair-trace" ${pairTraceOpen ? "open" : ""}><summary class="muted tiny">Details (what each try did)</summary>
        <ul class="muted tiny">${lines.map((l) => `<li>${esc(l)}</li>`).join("")}</ul></details>`;
  }
  document.addEventListener("toggle", (e) => { if (e.target && e.target.id === "pair-trace") pairTraceOpen = e.target.open; }, true);

  function showSas(v) {
    if (!v || !v.number) return;
    const d = $("#sas-dialog");
    const name = (v.peer && v.peer.name) || "your partner";
    $("#sas-title").textContent = `Is this really ${name}?`;
    $("#sas-lead").textContent = v.nearby ? `Look at ${name}'s phone: does it show the same number?` : `Call or video-chat ${name} and compare this number. Their phone shows one too.`;
    $("#sas-fine").innerHTML = v.nearby
      ? "Tap <strong>The numbers match</strong> only if both phones show exactly the same number. If they're different, another phone on this network tried to pair: tap <strong>Different</strong> and try again, or use a phone's hotspot. Nothing is saved until you both confirm."
      : "Tap <strong>The numbers match</strong> only if their phone shows exactly the same number. If it's different, someone else may have seen the invite: tap <strong>Different</strong>, then make a new invite and send it another way. Nothing is saved until you both confirm.";
    $("#sas-number").textContent = v.number;
    if (!d.open) openDialog(d);
    sasShowing = true;
    $("#sas-no").focus();
  }

  function answerSas(yes) {
    const d = $("#sas-dialog");
    if (d.open) d.close();
    if (!sasShowing) return;
    sasShowing = false;
    callNative("confirmRemotePair", !!yes);
    remotePairMsg = yes ? "Waiting for your partner to confirm too…" : "";
    renderTogether();
  }

  $("#sas-yes").addEventListener("click", () => answerSas(true));
  $("#sas-no").addEventListener("click", () => answerSas(false));
  $("#sas-dialog").addEventListener("cancel", (e) => { e.preventDefault(); answerSas(false); });

  function closeSas() {
    sasShowing = false;
    const d = $("#sas-dialog");
    if (d.open) d.close();
  }

  document.addEventListener("click", (e) => {
    const id = (e.target.closest && e.target.closest("button") || e.target).id;
    if ((id === "invite-create" || id === "invite-join") && $("#far-relay")) {
      const err = saveRelays($("#far-relay").value);
      if (err) { $("#far-error").textContent = err; return; }
    }
    if (id === "invite-create") {
      const r = nativeJson("createInvite", deviceInfo(), ($("#invite-endpoint") || {}).value || "");
      if (!r || r.error) { $("#far-error").textContent = (r && r.error) || "Couldn't make an invite."; return; }
      remotePairMsg = ""; refreshSyncStatus();
      shareInvite(r.invite);
    } else if (id === "invite-share") {
      if (syncStatus.remoteInvite) shareInvite(syncStatus.remoteInvite.invite);
    } else if (id === "invite-join") {
      const v = $("#invite-text").value.trim();
      if (!v) { $("#far-error").textContent = "Paste the whole message with your partner's invite."; $("#invite-text").focus(); return; }
      const err = callNative("joinInvite", v, deviceInfo());
      if (err) { $("#far-error").textContent = String(err); return; }
      remotePairMsg = REMOTE_STAGE.connecting; refreshSyncStatus();
    } else if (id === "invite-reply-use") {
      const err = callNative("useInviteReply", $("#invite-reply").value.trim());
      if (err) { $("#invite-error").textContent = String(err); return; }
      remotePairMsg = REMOTE_STAGE.meeting; refreshSyncStatus();
    } else if (id === "join-reply-share") {
      const j = syncStatus.remoteJoin;
      if (j && j.reply) {
        // Tappable through the inviting phone's relay, like the invite (its page only hands the link to the app).
        const relay = relayForLinks(j.relays || []) || relayForLinks();
        callNative("shareText", relay
          ? `Pup Tracker reply. Tap it on the phone that sent the invite: http://${relay}/open#puptracker://join?p=${j.reply}\nIf the link doesn't open the app, copy this message and open Pup Tracker.`
          : `Pup Tracker reply. On the phone that sent the invite, copy this whole message and open Pup Tracker: it uses it by itself.\n${j.reply}`);
      }
    } else if (id === "invite-cancel" || id === "join-remote-cancel") {
      callNative("cancelInvite"); remotePairMsg = ""; joinRole = ""; closeSas(); refreshSyncStatus();
    }
  });

  // ------------------------------------------------------------ invite links and copied invites (2.5.3)
  // The invite goes out as a link. Messengers only make web addresses tappable, so with a relay computer it's
  // http://relay/open#puptracker://join?…: the part after # never leaves the phone, and the relay's page just hands it to
  // the app. Without one, the person copies the message and the app finds the invite when it opens. Either way the app
  // asks first (one tap, with the matching role picked), then both people compare the number as always.

  let offeredInvite = "";
  let joinRole = "";
  const MATCH_ROLE = { organizer: "participant", participant: "organizer", solo: "solo" };

  /** The invite code, plus the inviter's name and role when it came with a link (puptracker://join?i=…&r=…&n=…). */
  function inviteHints(text) {
    const m = /PUPI1\.[A-Za-z0-9_-]+/.exec(text || "");
    if (!m) return null;
    const out = { code: m[0], name: "", role: "" };
    const q = /puptracker:\/\/join\?([^\s#]*)/.exec(text);
    if (q) for (const part of q[1].split("&")) {
      const eq = part.indexOf("=");
      if (eq < 0) continue;
      let v = "";
      try { v = decodeURIComponent(part.slice(eq + 1)); } catch (e) { continue; }
      const k = part.slice(0, eq);
      if (k === "r" && C.ROLES.includes(v)) out.role = v;
      if (k === "n") out.name = v.replace(/[\u0000-\u001f\u007f]/g, "").trim().slice(0, 32);
    }
    return out;
  }

  /** "Join Sam's invite?": one tap, with the role that matches theirs already picked. Never joins by itself. */
  function offerJoin(text, how) {
    const h = inviteHints(text);
    if (!h) return false;
    if (book.order.length >= C.MAX_PARTNERS) { toast(`You're paired with ${book.order.length} partners, the most this app allows.`); return true; }
    if (syncStatus.remoteJoin || syncStatus.remoteVerify) return true; // already joining
    const d = $("#join-dialog");
    offeredInvite = h.code;
    const who = h.name || "your partner";
    $("#join-title").textContent = h.name ? `Join ${h.name}'s invite?` : "Join your partner's invite?";
    $("#join-lead").textContent = (how === "copied" ? "You copied a Pup Tracker invite. " : "")
      + "Tap Join to pair. Then you both compare a 6-digit number, on a call or video chat, to be sure it's really them.";
    const want = h.role ? MATCH_ROLE[h.role] : (paired() ? (storageGet("pup_pair_role") || "participant") : state.profile.role);
    const chose = { organizer: "chose to lead", participant: "chose to follow your lead", solo: "chose “we both lead”" };
    const their = h.role ? `${who} ${chose[h.role]}, so the matching role is picked for you.` : "";
    $("#join-role-box").innerHTML = `<label for="join-role">Your role with ${esc(who)}</label><select id="join-role">${roleOptionsHtml(want)}</select>
      <p class="muted tiny">${esc(their.trim())} Roles stay as they are while you're paired.</p>`;
    $("#join-error").textContent = "";
    if (!d.open) openDialog(d);
    $("#join-yes").focus();
    return true;
  }

  $("#join-yes").addEventListener("click", () => {
    const role = ($("#join-role") || {}).value;
    if (!C.ROLES.includes(role) || !offeredInvite) return;
    if (syncStatus.nearby) callNative("stopNearby");
    joinRole = role;
    storageSet("pup_pair_role", role);
    const err = callNative("joinInvite", offeredInvite, JSON.stringify({ deviceId: state.deviceId, name: state.profile.name, role }));
    if (err) { $("#join-error").textContent = String(err); joinRole = ""; return; }
    offeredInvite = "";
    $("#join-dialog").close();
    pairView = "far"; remotePairMsg = REMOTE_STAGE.connecting;
    selectTab("settings", false, true);
    const add = $("#add-partner"); if (add) add.open = true;
    refreshSyncStatus();
  });
  $("#join-no").addEventListener("click", () => { offeredInvite = ""; $("#join-dialog").close(); });

  /** A Pup Tracker invite copied in the last few minutes, offered when the app comes up (only while pairing is likely). */
  function checkCopiedInvite() {
    if (!native || document.hidden) return;
    if ($("#join-dialog").open || $("#sas-dialog").open) return;
    if (syncStatus.remoteInvite) {
      // Waiting for a partner: a reply they sent back and you copied gets used right away (it's signed by the invite).
      if (syncStatus.remoteInvite.hasReply || syncStatus.remoteVerify) return;
      const t = callNative("clipInvite");
      if (typeof t === "string" && /PUPR1\./.test(t)) useReply(t);
      return;
    }
    if (syncStatus.remoteJoin || syncStatus.remoteInvite || syncStatus.remoteVerify || book.order.length >= C.MAX_PARTNERS) return;
    if (paired() && !$("#invite-text")) return; // paired already: only on the "We're apart" screen
    const t = callNative("clipInvite");
    if (typeof t === "string" && t) offerJoin(t, "copied");
  }

  /** Your partner's reply to your invite (pasted, shared, tapped or copied): both phones then also try directly. */
  function useReply(text) {
    const err = callNative("useInviteReply", text);
    if (err) { toast(String(err)); return false; }
    remotePairMsg = REMOTE_STAGE.meeting; refreshSyncStatus();
    toast("Got your partner's reply.");
    return true;
  }

  function inviteLink(code) {
    const enc = (v) => encodeURIComponent(v).replace(/[!'()*]/g, (c) => "%" + c.charCodeAt(0).toString(16).toUpperCase());
    return `puptracker://join?i=${code}&r=${enc(pairRole())}&n=${enc(state.profile.name || "")}`;
  }

  /** A relay the other phone's browser can open: an IPv4 address or a name (messengers don't link [IPv6] addresses). */
  function relayForLinks(list) { return (list || relayList()).find((r) => r && !r.startsWith("[") && !homeOnlyRelay(r)) || ""; }

  /**
   * A relay address that only works on the relay's own home network (10.x, 192.168.x, 172.16–31.x, …): no use in a
   * link for a partner who's somewhere else, and no use to this phone away from home (2.5.7).
   */
  function homeOnlyRelay(r) {
    const m = /^(\d+)\.(\d+)\.\d+\.\d+(:\d+)?$/.exec(String(r || ""));
    if (!m) return /^\[(f[cd]|fe[89ab])/i.test(String(r || ""));
    const a = +m[1], b = +m[2];
    return a === 10 || a === 127 || (a === 192 && b === 168) || (a === 172 && b >= 16 && b <= 31) || (a === 169 && b === 254) || (a === 100 && b >= 64 && b <= 127);
  }

  function shareInvite(code) {
    if (!code) return;
    const from = state.profile.name ? ` from ${state.profile.name}` : "";
    const app = inviteLink(code), relay = relayForLinks();
    // Plain text, no emoji: an emoji makes a text message (SMS) three times as long.
    callNative("shareText", relay
      ? `Pup Tracker invite${from}. Tap to join: http://${relay}/open#${app}\nWorks once, for 15 minutes. If the link doesn't open the app, copy this message and open Pup Tracker.`
      : `Pup Tracker invite${from}. Copy this whole message, then open Pup Tracker: it finds the invite by itself. Works once, for 15 minutes.\n${app}`);
  }

  let autoSyncTimer = 0;
  /** Send right away (clicks): no waiting for the usual pause after changes. ids: partners (default: those with changes; true: all). */
  function syncSoon(ids) {
    if (!native || !syncStatus.paired) return;
    (ids === true ? linkedIds() : ids || []).forEach((id) => dirty.add(id));
    clearTimeout(autoSyncTimer);
    startSync(true);
  }

  /** Sync a few seconds after the last change; all: with every partner, to catch up. */
  function queueAutoSync(all) {
    if (!native || !syncStatus.paired) return;
    if (all) linkedIds().forEach((id) => dirty.add(id));
    if (!dirty.size) return;
    clearTimeout(autoSyncTimer);
    autoSyncTimer = setTimeout(() => startSync(true), 2000); // a burst of changes still goes as one sync
  }

  /** Send what you share with each of these partners (default: those with changes) to their phone. */
  function startSync(quiet, ids) {
    for (const id of ids || Array.from(dirty)) {
      const st = book.rels[id];
      if (!st || !linked(st)) { dirty.delete(id); continue; }
      if (syncBusy.has(id)) { dirty.add(id); continue; } // goes once the running one is done
      dirty.delete(id);
      syncBusy.add(id);
      if (!quiet) syncMsg.set(id, "Syncing…");
      const ok = callNative("syncNow", id, JSON.stringify(C.syncPayload(st, Date.now())));
      if (ok === false) { syncBusy.delete(id); if (!quiet) syncMsg.set(id, `${partnerNameOf(st)}'s address is unknown. Enter it above.`); }
    }
    if (!quiet) renderTogether();
  }

  /**
   * Merge what a partner sent into your relationship with them (never anyone else's). Without a partner id
   * (older callers), only while unpaired or when it names a partner you have.
   */
  function mergeIncoming(payloadText, opts, peer) {
    let obj;
    try { obj = JSON.parse(payloadText); } catch (e) { return { ok: false, error: "bad-json" }; }
    const v = C.validateSyncPayload(obj);
    if (!v.ok) return { ok: false, error: v.errors[0] };
    let st;
    if (peer) {
      if (v.from !== peer) return { ok: false, error: "unknown-device" };
      if (!book.rels[peer]) refreshSyncStatus(); // paired while the page wasn't listening
      st = book.rels[peer];
    } else st = paired() ? book.rels[v.from] : book.solo;
    if (!st) return { ok: false, error: "unknown-device" };
    if (st.partner && v.from !== st.partner.deviceId) return { ok: false, error: "unknown-device" };
    withRel(st, () => mergeInto(v, opts));
    relayGroupsNow(); // a group's hub passes members' messages on (2.9)
    return { ok: true, st };
  }

  function mergeInto(v, opts) {
    const before = { alert: (C.partnerAlert(state, Date.now()) || {}).id, notes: new Set(state.notes.map((n) => n.id)), consequences: new Set(state.consequences.map((q) => q.id)),
      requests: new Map(state.requests.map((q) => [q.id, q.status])), ledger: new Set(state.ledger.map((x) => x.id)),
      subs: new Map((state.submissions || []).map((x) => [x.id, x.status])), letters: new Map((state.letters || []).map((l) => [l.id, l.openedAt])),
      goals: new Map((state.goals || []).map((g) => [g.id, g.stages.filter((x) => x.doneAt).length])), routines: new Set((state.routines || []).map((r) => r.id)),
      chats: new Set((state.chats || []).map((g) => g.id)) };
    C.applyMerge(state, C.mergeShared(state, v.data), Date.now());
    C.processRoutines(state, ctx()); // a new or changed routine: set out its steps here too
    announceIncoming(before, opts || {});
    fetchProofMedia(false);
    if (reviewingId && $("#review-dialog").open) renderReview();
    const pm = state.members[v.from];
    if (pm && state.partner && (pm.name !== state.partner.name || pm.role !== state.partner.role)) { state.partner.name = pm.name; state.partner.role = pm.role; }
    save({ noSync: true }); renderAll();
  }

  function announceIncoming(before, opts) {
    const alert = C.partnerAlert(state, Date.now());
    if (alert && alert.id !== before.alert) { playSound("chime"); toast(alert.color === "red" ? `${memberName(alert.by)} called red. Please check in gently.` : `${memberName(alert.by)} checked in yellow.`); return; }
    const clicked = state.notes.filter((n) => !n.deleted && n.clicks && n.to === state.deviceId && !before.notes.has(n.id));
    if (clicked.length) {
      const total = clicked.reduce((s, n) => s + n.clicks, 0), last = clicked[clicked.length - 1];
      // Clicks that arrived while the app was closed already made their sound as a notification.
      if (!opts.away && Date.now() - last.at < 120000) { playClicks(total); buzz(total); }
      toast(`🔔 ${memberName(last.by)} clicked you${total > 1 ? ` ×${total}` : ""}${last.text ? `: ${last.text}` : ""}${opts.away ? " while you were away" : ""}`);
      return;
    }
    const asked = state.requests.filter((q) => !q.deleted && q.to === state.deviceId && q.status === "pending" && !before.requests.has(q.id));
    if (asked.length) { playSound("chime"); toast(`🙋 ${memberName(asked[asked.length - 1].by)} asked: ${C.requestLabel(asked[asked.length - 1])}`); return; }
    const answered = state.requests.filter((q) => !q.deleted && q.by === state.deviceId && before.requests.get(q.id) === "pending" && (q.status === "approved" || q.status === "declined"));
    if (answered.length) { const q = answered[answered.length - 1]; playSound("chime"); toast(`${q.status === "approved" ? "✅ Approved" : "Declined"}: ${C.requestLabel(q)}`); return; }
    const handedIn = (state.submissions || []).filter((x) => !x.deleted && x.status === "pending" && !before.subs.has(x.id) && C.canReviewProof(state, x, state.deviceId));
    if (handedIn.length) { const x = handedIn[handedIn.length - 1]; playSound("chime"); buzz(1); toast(`📸 ${memberName(x.by)} handed in: ${x.title}`); return; }
    const checked = (state.submissions || []).filter((x) => !x.deleted && x.by === state.deviceId && before.subs.get(x.id) === "pending" && (x.status === "approved" || x.status === "returned"));
    if (checked.length) {
      const x = checked[checked.length - 1];
      playSound("chime");
      toast(x.status === "approved" ? `✅ ${memberName(x.reviewedBy)} approved: ${x.title}${x.reply ? ` · “${x.reply}”` : ""}` : `↩️ Sent back: ${x.title}${x.reply ? ` · “${x.reply}”` : ""}`);
      return;
    }
    const missedNow = state.ledger.filter((x) => x.type === "miss" && !before.ledger.has(x.id) && C.foldLedger(state.ledger).failed.get(x.taskId) === x);
    if (missedNow.length) { announceMissed(missedNow); return; }
    const taken = state.ledger.filter((x) => x.id.startsWith("l-d-") && x.for === state.deviceId && !before.ledger.has(x.id));
    if (taken.length) { const x = taken[taken.length - 1]; toast(`${x.title} (${x.points} pts)`); return; }
    const given = state.consequences.filter((q) => !q.deleted && q.to === state.deviceId && q.status === "pending" && !before.consequences.has(q.id));
    if (given.length) { playSound("chime"); toast(`⚖️ ${memberName(given[given.length - 1].by)} gave you a consequence. See Agreements.`); return; }
    const bonus = state.ledger.filter((x) => x.id.startsWith("l-rb-") && x.for === state.deviceId && !before.ledger.has(x.id));
    if (bonus.length) { const x = bonus[bonus.length - 1]; playSound("chime"); buzz(2); toast(`${x.title}! +${x.points} pts`); return; }
    const stage = (state.goals || []).filter((g) => !g.deleted && before.goals.has(g.id) && g.stages.filter((x) => x.doneAt).length > before.goals.get(g.id));
    if (stage.length) {
      const g = stage[stage.length - 1], s = g.stages.filter((x) => x.doneAt).pop();
      playSound("chime"); toast(C.goalFinished(g) ? `🏆 Goal reached: ${g.title}!` : `${g.emoji} Stage done: ${s.title}${s.points ? ` (+${s.points} pts)` : ""}`);
      if (C.goalFinished(g)) L.unwrap("🏆", g.title); else L.burst(window.innerWidth / 2, window.innerHeight / 2, false);
      return;
    }
    const sealed = (state.letters || []).filter((l) => !l.deleted && l.to === state.deviceId && l.by !== state.deviceId && !before.letters.has(l.id));
    if (sealed.length) { playSound("chime"); toast(`💌 ${memberName(sealed[sealed.length - 1].by)} sealed a letter for you. See Check-in.`); return; }
    const opened = (state.letters || []).filter((l) => !l.deleted && l.by === state.deviceId && l.openedAt && before.letters.has(l.id) && !before.letters.get(l.id));
    if (opened.length) { toast(`💌 ${memberName(opened[opened.length - 1].to)} opened your letter`); return; }
    const routine = (state.routines || []).filter((r) => !r.deleted && r.createdBy !== state.deviceId && !before.routines.has(r.id));
    if (routine.length) { playSound("chime"); toast(`${routine[routine.length - 1].emoji} New routine: ${routine[routine.length - 1].title}`); return; }
    const invited = (state.chats || []).filter((g) => !g.deleted && g.hub !== state.deviceId && !before.chats.has(g.id));
    if (invited.length) { playSound("chime"); toast(`💬 ${memberName(invited[0].hub)} invited you to a group chat: ${invited[0].name}. See Check-in.`); return; }
    // Messages (2.9): nothing to announce for the chat that's open on screen.
    const fresh = state.notes.filter((n) => !n.deleted && n.by !== state.deviceId && !before.notes.has(n.id) && !C.isPlainClick(n));
    if (fresh.length) {
      const n = fresh[fresh.length - 1], key = C.chatKeyOf(n, state);
      if ($("#chat-dialog").open && chatKey === key && document.visibilityState === "visible") return;
      const g = n.chat ? (state.chats || []).find((x) => x.id === n.chat) : null;
      playSound("chime");
      toast(`💬 ${n.chat ? n.name || "Someone" : memberName(n.by)}${g ? ` in ${g.name}` : ""}: ${n.text}${n.points ? ` (+${n.points} pts)` : ""}`);
    }
  }

  // ------------------------------------------------------------ routines: a daily checklist with a streak

  const ROUTINE_EMOJI = ["🌅", "🌙", "☀️", "🧹", "💪", "🧘", "🛁", "📚", "🐾", "⭐", "💧", "🦴"];
  const GOAL_EMOJI = ["🎯", "🦮", "🐾", "🏅", "🎓", "💪", "🧠", "⭐", "🦴", "🌱", "🎀", "🔔"];
  const STEP_PROOF = [["", "No proof"], ["p1", "📸 1 photo"], ["p2", "📸 2 photos"], ["p3", "📸 3 photos"], ["v", "🎙️ Recording"], ["p1v", "📸 + 🎙️"], ["p2v", "📸 2 + 🎙️"]];
  $("#routine-emoji").innerHTML = ROUTINE_EMOJI.map((x) => `<option value="${x}">${x}</option>`).join("");
  $("#goal-emoji").innerHTML = GOAL_EMOJI.map((x) => `<option value="${x}">${x}</option>`).join("");
  $("#routine-days").innerHTML = WEEKDAYS.map((d, i) => `<label class="chip-check"><input type="checkbox" value="${i}"><span>${d}</span></label>`).join("");
  let editingRoutineId = null, editingGoalId = null, editingLetterId = null;

  function daysLabel(days) {
    const k = days.join(",");
    if (k === "0,1,2,3,4,5,6") return "Every day";
    if (k === "1,2,3,4,5") return "Weekdays";
    if (k === "0,6") return "Weekends";
    return days.map((d) => WEEKDAYS[d]).join(", ");
  }
  function fmtTime(hhmm) {
    const m = C.parseHHMM(hhmm);
    return m === null ? hhmm : new Date(2000, 0, 1, Math.floor(m / 60), m % 60).toLocaleTimeString([], { hour: "numeric", minute: "2-digit" });
  }
  function proofCode(p) { return p ? `${p.photos ? "p" + p.photos : ""}${p.voice ? "v" : ""}` : ""; }
  function proofFromCode(code) {
    const m = /^(?:p(\d))?(v)?$/.exec(code || "");
    return m && (m[1] || m[2]) ? { photos: m[1] ? Number(m[1]) : 0, voice: !!m[2] } : null;
  }

  /** "tomorrow", or the weekday of a date a few days ahead (YYYY-MM-DD). */
  function startsLabel(key) {
    const d = C.parseDateKey(key), t = new Date();
    if (!d) return "next time";
    const day = new Date(d.y, d.m - 1, d.d);
    if (day.getTime() === new Date(t.getFullYear(), t.getMonth(), t.getDate() + 1).getTime()) return "tomorrow";
    if (day.getTime() - t.getTime() > 6 * 86400000) return "on " + day.toLocaleDateString(undefined, { weekday: "short", month: "short", day: "numeric" });
    return "on " + day.toLocaleDateString(undefined, { weekday: "long" });
  }

  // Folded routines (2.14.1), on this phone only: "c" = folded until opened again; "o:<day>" = opened on that day.
  // A routine that's all done today folds on its own, unless it was opened today.
  const routineFolds = (() => { try { const o = JSON.parse(storageGet("pup_routine_folds") || "{}"); return o && typeof o === "object" ? o : {}; } catch (e) { return {}; } })();
  function routineFolded(key, allDone) {
    const v = routineFolds[key];
    if (v === "c") return true;
    return !!allDone && v !== "o:" + C.dateKey(new Date());
  }
  function setRoutineFold(key, folded) {
    routineFolds[key] = folded ? "c" : "o:" + C.dateKey(new Date());
    const keys = Object.keys(routineFolds);
    if (keys.length > 200) keys.slice(0, keys.length - 200).forEach((k) => { delete routineFolds[k]; });
    storageSet("pup_routine_folds", JSON.stringify(routineFolds));
  }

  function routineCard(b) {
    const r = b.routine, st = b.streak;
    const next = C.STREAK_BONUS.find(([d]) => st.current < d);
    let body;
    const iLead = leads(r);
    const asked = iLead || !state.partner ? null : C.pendingRoutineRequest(state, r.id);
    if (!r.active) body = `<p class="muted tiny">Resting for now. The streak waits.</p>`;
    else if (b.pausedAll && !b.steps.length) body = "";
    else if (b.later) body = `<p class="muted tiny">🗓️ Starts ${esc(startsLabel(b.startsOn || r.start))}.</p>`;
    else if (!b.today) body = `<p class="muted tiny">Not today (${esc(daysLabel(r.days))}).</p>`;
    else if (!b.steps.length && b.startsOn) body = `<p class="muted tiny">Today's ${esc(fmtTime(r.by))} had already passed when this was set, so it starts ${esc(startsLabel(b.startsOn))}.</p>`;
    else if (!b.steps.length) body = `<p class="muted tiny">Today's steps show up here.</p>`;
    else body = `<div class="task-list">${b.steps.map((t) => (b.folded.failed.has(t.id) ? missedRow(t, b.folded) : taskRow(t, b.folded.done.has(t.id)))).join("")}</div>`;
    const allDone = b.today && b.steps.length && b.done === b.steps.length;
    const foldKey = relOf(state) + ":" + r.id, folded = routineFolded(foldKey, allDone);
    const bonus = r.bonus && next && r.active ? `${next[0] - st.current} more day${next[0] - st.current === 1 ? "" : "s"} for +${r.bonus * next[1]} pts` : "";
    return tagRel(`<article class="routine ${allDone ? "complete" : ""}${folded ? " folded" : ""}">
      <div class="routine-head" data-fold-routine="${esc(foldKey)}">
        <span class="routine-emoji" aria-hidden="true">${esc(r.emoji)}</span>
        <div class="routine-name"><strong>${esc(r.title)}</strong>
          <div class="task-meta">${relChip(r)}By ${esc(fmtTime(r.by))} · ${esc(daysLabel(r.days))}${b.today && b.steps.length ? ` · ${allDone ? "✨ " : ""}${b.done}/${b.steps.length} today` : ""}</div></div>
        <span class="routine-tools"><span class="streak-chip${st.current ? "" : " cold"}" title="Best: ${st.best} days" aria-label="${st.current} days in a row, best ${st.best}"><span class="flame" aria-hidden="true">🔥</span> ${st.current}</span>
        ${native && !headless ? `<button type="button" class="task-action speak-btn" data-speak-routine="${esc(r.id)}" data-rel="${esc(relOf(state))}" data-speak-key="r:${esc(r.id)}" aria-label="Read ${esc(r.title)} aloud" title="Read aloud">🔊</button>` : ""}
        ${headless || !r.active || b.pausedAll ? "" : iLead ? `<button type="button" class="task-action" data-routine-pause="${esc(r.id)}" aria-label="Pause all of ${esc(r.title)}" title="Pause the whole routine">⏸️</button>`
          : state.partner && !asked ? `<button type="button" class="task-action" data-routine-ask="${esc(r.id)}" aria-label="Ask to pause all of ${esc(r.title)}" title="Ask to pause the whole routine">🙋</button>` : ""}
        ${iLead ? `<button class="task-action" data-edit-routine="${esc(r.id)}" aria-label="Edit ${esc(r.title)}">Edit</button>` : ""}
        <button type="button" class="routine-fold" data-fold-routine="${esc(foldKey)}" aria-expanded="${folded ? "false" : "true"}" aria-label="${folded ? "Show" : "Hide"} the steps of ${esc(r.title)}"></button></span>
      </div>
      ${b.pausedAll ? `<p class="muted tiny routine-off">⏸️ The whole routine is paused until ${esc(fmtUseBy(C.toMillis(b.pausedAll + "T12:00")))}. The streak waits.${iLead ? ` <button type="button" class="link-button" data-routine-resume="${esc(r.id)}">Bring it back now</button>` : ""}</p>` : ""}
      ${asked ? `<p class="muted tiny"><span class="chip-wait">🙋 Asked to pause the whole routine ${esc(pauseLength(asked))}</span></p>` : ""}
      ${folded ? "" : body}
      ${folded || !b.paused.length ? "" : `<div class="routine-paused">${b.paused.map((x) => `<p class="muted tiny">⏸️ <b>${esc(x.title)}</b> is paused until ${esc(fmtUseBy(C.toMillis(x.pausedUntil + "T12:00")))}.${iLead ? ` <button type="button" class="link-button" data-step-resume="${esc(r.id)}:${esc(x.id)}">Bring it back now</button>` : ""}</p>`).join("")}</div>`}
      ${folded ? "" : allDone ? `<p class="routine-done">✨ All done today${st.current > 1 ? `: ${st.current} days in a row` : ""}!</p>` : ""}
      ${bonus && !folded ? `<p class="muted tiny">${esc(bonus)}</p>` : ""}
    </article>`);
  }

  function renderRoutines() {
    // Several partners: your own routines first, then shared ones, then the ones you oversee.
    const RANK = { mine: 0, shared: 1, theirs: 2 };
    const cards = eachShown(() => C.routineBoard(state, Date.now()).map((b) => ({ rank: RANK[C.taskSide(state, b.routine, state.deviceId)], html: routineCard(b) })))
      .flat().sort((a, b) => a.rank - b.rank).map((x) => x.html);
    const manage = shownRels().some((st) => withRel(st, canManage));
    const panel = $("#routine-panel");
    panel.hidden = !cards.length && !manage;
    $("#add-routine-open").hidden = !manage;
    if (panel.hidden) return;
    $("#routine-panel-title").textContent = !multi() && iAmOwner() ? `${personName(R().pup)}'s routines` : "Routines";
    $("#routine-list").innerHTML = cards.length ? cards.join("")
      : `<p class="muted tiny">A checklist for each morning or evening, with a streak and bonus points${iAmOwner() ? ` for ${esc(personName(R().pup))}` : ""}.</p>`;
  }

  function stepRow(s) {
    const n = $$("#routine-steps .step-row").length + 1;
    const code = proofCode(s && s.proof);
    const opts = STEP_PROOF.some(([v]) => v === code) ? STEP_PROOF : STEP_PROOF.concat([[code, C.proofLabel(s.proof)]]);
    const row = document.createElement("div");
    row.className = "step-row";
    if (s && s.id) row.dataset.stepId = s.id;
    row.innerHTML = `<input class="step-title" maxlength="70" placeholder="Step ${n}" aria-label="Step ${n}" autocomplete="off" value="${esc(s ? s.title : "")}">
      <input class="step-points" type="number" min="0" max="100" inputmode="numeric" aria-label="Points for step ${n}" value="${s ? s.points : 5}">
      <select class="step-proof" aria-label="Proof for step ${n}">${opts.map(([v, l]) => `<option value="${v}"${v === code ? " selected" : ""}>${esc(l)}</option>`).join("")}</select>
      <button type="button" class="task-action delete" data-remove-step aria-label="Remove step ${n}">×</button>`;
    $("#routine-steps").appendChild(row);
    $("#routine-add-step").hidden = $$("#routine-steps .step-row").length >= C.LIMITS.routineSteps;
    return row;
  }

  function openRoutineDialog(r) {
    editingRoutineId = r ? r.id : null;
    clearErrors($("#routine-form"));
    relPicker($("#routine-form"), canManage, { editing: !!r });
    $("#routine-dialog-title").textContent = r ? "Edit routine" : `Add a routine${forWhom()}`;
    $("#save-routine").textContent = r ? "Save changes" : "Add routine";
    $("#routine-title").value = r ? r.title : "";
    $("#routine-emoji").value = r && ROUTINE_EMOJI.includes(r.emoji) ? r.emoji : "🌅";
    const days = r ? r.days : [0, 1, 2, 3, 4, 5, 6];
    $$("#routine-days input").forEach((x) => { x.checked = days.includes(Number(x.value)); });
    $("#routine-by").value = r ? r.by : "09:00";
    // Starts (2.16.0): today for a new one; one that started already shows today (keeping it as it is).
    const today = C.dateKey(new Date());
    $("#routine-start").min = today;
    $("#routine-start").value = r && r.start > today ? r.start : today;
    $("#routine-steps").innerHTML = "";
    (r ? r.steps : [null, null]).forEach(stepRow);
    $("#routine-bonus").value = r ? r.bonus : 10;
    $("#routine-active").checked = r ? r.active : true;
    $("#routine-delete").hidden = !r;
    openDialog($("#routine-dialog"));
    $("#routine-title").focus();
  }
  relPickHooks["routine-form"] = () => { if (!editingRoutineId) $("#routine-dialog-title").textContent = `Add a routine${forWhom()}`; };
  $("#add-routine-open").addEventListener("click", () => openRoutineDialog(null));
  $("#routine-add-step").addEventListener("click", () => stepRow(null).querySelector(".step-title").focus());
  $("#routine-steps").addEventListener("click", (e) => {
    const b = e.target.closest("[data-remove-step]");
    if (!b) return;
    b.closest(".step-row").remove();
    $("#routine-add-step").hidden = false;
  });
  $("#routine-form").addEventListener("submit", (e) => {
    e.preventDefault(); clearErrors(e.currentTarget);
    const steps = $$("#routine-steps .step-row").map((row) => ({
      id: row.dataset.stepId, title: row.querySelector(".step-title").value,
      points: Number(row.querySelector(".step-points").value), proof: proofFromCode(row.querySelector(".step-proof").value)
    })).filter((s) => s.title.trim());
    const res = C.saveRoutine(state, editingRoutineId, {
      title: $("#routine-title").value, emoji: $("#routine-emoji").value, by: $("#routine-by").value,
      days: $$("#routine-days input:checked").map((x) => Number(x.value)), steps, bonus: $("#routine-bonus").value, active: $("#routine-active").checked,
      start: $("#routine-start").value || ""
    }, ctx());
    if (!res.ok) return showErrors(res.errors, { title: ["#routine-title", "#err-routine-title"], days: ["#routine-days input", "#err-routine-days"], by: ["#routine-by", "#err-routine-by"], start: ["#routine-start", "#err-routine-start"], steps: ["#routine-steps .step-title", "#err-routine-steps"], bonus: ["#routine-bonus", "#err-routine-bonus"], _: ["#routine-title", "#err-routine-title"] });
    const later = C.routineBoard(state, Date.now()).find((x) => x.routine.id === res.routine.id);
    const starts = later && later.later ? ` · starts ${startsLabel(later.startsOn || later.routine.start)}` : later && later.startsOn ? ` · today's time has passed, it starts ${startsLabel(later.startsOn)}` : "";
    toast((editingRoutineId ? "Routine updated" : `Routine added ${res.routine.emoji}`) + starts);
    $("#routine-dialog").close(); editingRoutineId = null;
    save(); renderAll();
  });
  $("#routine-delete").addEventListener("click", async () => {
    const r = C.findRoutine(state, editingRoutineId);
    $("#routine-dialog").close();
    if (r && await ask("Remove this routine?", `"${r.title}" and its steps still to come are removed. Points already earned are kept.`, "Remove", { danger: true })) {
      if (C.deleteRoutine(state, r.id, ctx()).ok) { save(); renderAll(); toast("Routine removed"); }
    }
  });

  /** Set out routine steps and pay streak bonuses that are due, with every partner. */
  function checkRoutines() {
    let changed = false, bonus = null;
    for (const st of allRels()) {
      const res = withRel(st, () => C.processRoutines(state, ctx()));
      if (!res.changed) continue;
      changed = true;
      if (st.partner) dirty.add(relOf(st));
      if (res.bonuses.length) bonus = res.bonuses[res.bonuses.length - 1];
    }
    if (!changed) return false;
    save(); renderAll();
    if (bonus) { playSound("chime"); buzz(2); toast(`🔥 ${bonus.days} days in a row: ${bonus.routine.title}! +${bonus.points} pts`); }
    return true;
  }

  // ------------------------------------------------------------ training goals

  function goalCard(g) {
    const done = g.stages.filter((s) => s.doneAt).length, total = g.stages.length;
    const finished = C.goalFinished(g);
    const next = g.stages.find((s) => !s.doneAt);
    const canMark = C.canMarkGoal(state, state.deviceId, g);
    const pct = Math.round((done / total) * 100);
    const stages = g.stages.map((s) => `<li class="${s.doneAt ? "done" : s === next ? "next" : ""}"><span aria-hidden="true">${s.doneAt ? "✅" : s === next ? "👉" : "◽"}</span> ${esc(s.title)}${s.points ? ` <span class="muted tiny">+${s.points}</span>` : ""}${s.doneAt ? ` <span class="muted tiny">${esc(fmtWhen(s.doneAt))}</span>` : ""}</li>`).join("");
    const buttons = [];
    if (next && canMark) buttons.push(`<button class="primary small" data-mark-stage="${esc(g.id)}">✓ ${esc(next.title)} done</button>`);
    if (done && canMark) buttons.push(`<button class="task-action" data-undo-stage="${esc(g.id)}">Undo last</button>`);
    if (leads(g)) buttons.push(`<button class="task-action" data-edit-goal="${esc(g.id)}" aria-label="Edit ${esc(g.title)}">Edit</button>`);
    return tagRel(`<article class="agreement goal ${finished ? "finished" : ""}">
      <h4><span aria-hidden="true">${esc(g.emoji)}</span> ${esc(g.title)}${finished ? ` <span class="chip-proof">🏆 Reached</span>` : ""}</h4>
      ${g.details ? `<p class="agreement-details">${esc(g.details)}</p>` : ""}
      <div class="goal-track" role="progressbar" aria-valuemin="0" aria-valuemax="${total}" aria-valuenow="${done}" aria-label="${done} of ${total} stages"><div style="width:${pct}%"></div></div>
      <p class="task-meta">${relChip(g)}${done} of ${total} stage${total === 1 ? "" : "s"}${!canMark && next ? ` · ${switches() ? esc(partnerNameOf(state)) : `your ${esc(ownerWord().toLowerCase())}`} marks stages done` : ""}</p>
      <ol class="goal-stages">${stages}</ol>
      ${buttons.length ? `<div class="task-actions">${buttons.join("")}</div>` : ""}
    </article>`);
  }

  function renderGoals() {
    const goals = eachShown(() => (state.goals || []).filter((g) => !g.deleted).map((g) => ({ g, html: goalCard(g) }))).flat()
      .sort((a, b) => (C.goalFinished(a.g) - C.goalFinished(b.g)) || a.g.createdAt - b.g.createdAt);
    const manage = shownRels().some((st) => withRel(st, canManage));
    $("#add-goal-open").hidden = !manage;
    $("#goal-list").innerHTML = goals.length ? goals.map((x) => x.html).join("")
      : `<p class="muted tiny">${manage ? "Something to work towards in stages, like a new ritual or skill. Each stage can earn points, and reaching the goal earns a trophy." : `Your ${esc(ownerWord().toLowerCase())} can set training goals here.`}</p>`;
  }

  function openGoalDialog(g) {
    editingGoalId = g ? g.id : null;
    clearErrors($("#goal-form"));
    relPicker($("#goal-form"), canManage, { editing: !!g });
    $("#goal-dialog-title").textContent = g ? "Edit goal" : `Add a goal${forWhom()}`;
    $("#save-goal").textContent = g ? "Save changes" : "Add goal";
    $("#goal-title").value = g ? g.title : "";
    $("#goal-emoji").value = g && GOAL_EMOJI.includes(g.emoji) ? g.emoji : "🎯";
    $("#goal-details").value = g ? g.details : "";
    const done = g ? g.stages.filter((s) => s.doneAt) : [];
    const todo = g ? g.stages.filter((s) => !s.doneAt) : [];
    $("#goal-done-stages").hidden = !done.length;
    $("#goal-done-stages").innerHTML = done.length ? `<p class="picker-label">Done already (these stay)</p><ul class="plain-list">${done.map((s) => `<li>✅ ${esc(s.title)}</li>`).join("")}</ul>` : "";
    $("#goal-stages-label").textContent = done.length ? "Stages still to do, one per line, in order" : "Stages, one per line, in order";
    $("#goal-stages").value = todo.map((s) => s.title).join("\n");
    $("#goal-points").value = todo.length ? todo[0].points : g && done.length ? done[0].points : 10;
    goalHint();
    $("#goal-delete").hidden = !g;
    openDialog($("#goal-dialog"));
    $("#goal-title").focus();
  }
  function goalHint() {
    $("#goal-hint").textContent = R().mode === "owner-pup" ? `You mark each stage done when ${personName(R().pup)} gets there; the points go to them.` : switches() ? `You mark each stage done when ${partnerNameOf(state)} gets there; the points go to them.` : "Mark each stage done when you get there.";
  }
  relPickHooks["goal-form"] = () => { if (!editingGoalId) $("#goal-dialog-title").textContent = `Add a goal${forWhom()}`; goalHint(); };
  $("#add-goal-open").addEventListener("click", () => openGoalDialog(null));
  $("#goal-form").addEventListener("submit", (e) => {
    e.preventDefault(); clearErrors(e.currentTarget);
    const g = editingGoalId ? C.findGoal(state, editingGoalId) : null;
    const todo = g ? g.stages.filter((s) => !s.doneAt) : [];
    const points = Number($("#goal-points").value);
    // Keep a stage's id (and so its history) when its line is unchanged.
    const stages = $("#goal-stages").value.split("\n").map((x) => x.trim()).filter(Boolean)
      .map((title) => { const old = todo.find((s) => s.title === title); return { ...(old ? { id: old.id } : {}), title, points }; });
    const res = C.saveGoal(state, editingGoalId, { title: $("#goal-title").value, emoji: $("#goal-emoji").value, details: $("#goal-details").value, stages }, ctx());
    if (!res.ok) return showErrors(res.errors, { title: ["#goal-title", "#err-goal-title"], stages: ["#goal-stages", "#err-goal-stages"], details: ["#goal-details", "#err-goal-title"], _: ["#goal-title", "#err-goal-title"] });
    toast(editingGoalId ? "Goal updated" : `Goal added ${res.goal.emoji}`);
    $("#goal-dialog").close(); editingGoalId = null;
    save(); renderAll();
  });
  $("#goal-delete").addEventListener("click", async () => {
    const g = C.findGoal(state, editingGoalId);
    $("#goal-dialog").close();
    if (g && await ask("Remove this goal?", `"${g.title}" is removed from both phones. Points already earned are kept. A letter waiting for it can then be opened.`, "Remove", { danger: true })) {
      if (C.deleteGoal(state, g.id, ctx()).ok) { save(); renderAll(); toast("Goal removed"); }
    }
  });

  // ------------------------------------------------------------ sealed letters

  function fmtOpens(l) {
    if (l.opensAt) {
      const d = C.toDate(l.opensAt);
      return d ? d.toLocaleString([], { weekday: "short", month: "short", day: "numeric", hour: "numeric", minute: "2-digit" }) : l.opensAt;
    }
    const g = (state.goals || []).find((x) => x.id === l.goalId);
    return g && !g.deleted ? `“${g.title}” is reached` : "now";
  }

  function letterCard(l, now) {
    const me = state.deviceId, forMe = l.to === me;
    const ready = C.letterReady(state, l, now);
    const env = l.title ? `“${esc(l.title)}”` : "A letter";
    const buttons = [];
    let body = "", meta;
    if (forMe) {
      const from = relChip() + (l.by === me ? "From you" : `From ${esc(personName(l.by))}`);
      if (l.openedAt) {
        body = `<p class="letter-body">${esc(l.body)}</p>`;
        meta = `${from} · opened ${esc(fmtWhen(l.openedAt))}`;
        if (native) buttons.push(`<button type="button" class="task-action speak-btn" data-speak-letter="${esc(l.id)}" data-speak-key="l:${esc(l.id)}" aria-label="Read this letter aloud" title="Read aloud">🔊</button>`);
        buttons.push(`<button class="task-action delete" data-delete-letter="${esc(l.id)}" aria-label="Remove this letter">×</button>`);
      } else if (ready) {
        meta = `${from} · ready to open`;
        buttons.push(`<button class="primary small" data-open-letter="${esc(l.id)}">Open it 💌</button>`);
      } else {
        meta = `${from} · sealed until ${esc(fmtOpens(l))}`;
      }
      if (l.by === me && !l.openedAt) buttons.push(`<button class="task-action" data-edit-letter="${esc(l.id)}">Edit</button>`);
    } else {
      meta = `${relChip()}To ${esc(personName(l.to))} · ${l.openedAt ? `opened ${esc(fmtWhen(l.openedAt))} 💞` : ready ? "ready, not opened yet" : `sealed until ${esc(fmtOpens(l))}`}`;
      body = `<details class="letter-own"><summary>What you wrote</summary><p class="letter-body">${esc(l.body)}</p></details>`;
      if (!l.openedAt) buttons.push(`<button class="task-action" data-edit-letter="${esc(l.id)}">Edit</button>`);
      buttons.push(`<button class="task-action delete" data-delete-letter="${esc(l.id)}" aria-label="Remove this letter">×</button>`);
    }
    const sealed = forMe && !l.openedAt;
    return tagRel(`<article class="agreement letter ${sealed ? (ready ? "ready" : "sealed") : "opened"}">
      <h4><span aria-hidden="true">${sealed ? (ready ? "💌" : "✉️") : "📨"}</span> ${env}</h4>
      ${body}
      <p class="task-meta">${meta}</p>
      ${buttons.length ? `<div class="task-actions">${buttons.join("")}</div>` : ""}
    </article>`);
  }

  function renderLetters() {
    const now = Date.now();
    const me = state.deviceId;
    // Ready to open first, then still sealed, then the rest (newest first).
    const list = eachShown(() => (state.letters || []).filter((l) => !l.deleted && (l.to === me || l.by === me))
      .map((l) => ({ l, rank: l.to === me && !l.openedAt ? (C.letterReady(state, l, now) ? 0 : 1) : 2, html: letterCard(l, now) }))).flat();
    list.sort((a, b) => a.rank - b.rank || b.l.at - a.l.at);
    $("#letter-intro").textContent = multi() ? "Write one of your partners something that stays sealed until a date, or until a training goal is reached."
      : state.partner ? `Write ${personName(state.partner.deviceId)} something that stays sealed until a date, or until a training goal is reached.` : "Write something to your future self that stays sealed until a date, or until a training goal is reached.";
    $("#letter-list").innerHTML = list.slice(0, 40).map((x) => x.html).join("");
  }

  function openLetterDialog(l) {
    editingLetterId = l ? l.id : null;
    clearErrors($("#letter-form"));
    relPicker($("#letter-form"), null, { editing: !!l });
    $("#letter-dialog-title").textContent = l ? "Change your letter" : "Write a letter";
    $("#letter-title").value = l ? l.title : "";
    $("#letter-body").value = l ? l.body : "";
    const goals = letterGoals();
    const byGoal = !!(l && l.goalId);
    $("#letter-when-goal").disabled = !goals.length && !byGoal;
    $("#letter-when-date").checked = !byGoal; $("#letter-when-goal").checked = byGoal;
    if (byGoal) $("#letter-goal").value = l.goalId;
    const week = new Date(Date.now() + 7 * 86400000); week.setHours(9, 0, 0, 0);
    $("#letter-opens").value = l && l.opensAt ? l.opensAt : C.formatLocal(week);
    syncLetterWhen();
    letterTo();
    $("#letter-delete").hidden = !l;
    openDialog($("#letter-dialog"));
    $("#letter-body").focus();
  }
  function letterGoals() {
    const goals = (state.goals || []).filter((g) => !g.deleted && !C.goalFinished(g));
    $("#letter-goal").innerHTML = goals.length ? goals.map((g) => `<option value="${esc(g.id)}">${esc(g.emoji)} ${esc(g.title)}</option>`).join("") : `<option value="">No goals in progress</option>`;
    return goals;
  }
  function letterTo() {
    $("#letter-to").textContent = state.partner ? `For ${personName(state.partner.deviceId)}. They'll see the envelope straight away, and the letter once it opens.` : "For you, later. Pair with your partner to write to them instead.";
  }
  relPickHooks["letter-form"] = () => { const n = letterGoals().length; $("#letter-when-goal").disabled = !n; if (!n) { $("#letter-when-date").checked = true; syncLetterWhen(); } letterTo(); };
  function syncLetterWhen() {
    const byGoal = $("#letter-when-goal").checked;
    $("#letter-opens").disabled = byGoal;
    $("#letter-goal").disabled = !byGoal;
  }
  $$('input[name="letter-when"]').forEach((x) => x.addEventListener("change", syncLetterWhen));
  $("#add-letter-open").addEventListener("click", () => openLetterDialog(null));
  $("#letter-form").addEventListener("submit", (e) => {
    e.preventDefault(); clearErrors(e.currentTarget);
    const byGoal = $("#letter-when-goal").checked;
    const opensAt = byGoal ? "" : $("#letter-opens").value;
    if (!byGoal && C.toMillis(opensAt) <= Date.now() && !editingLetterId) { $("#err-letter-opens").textContent = "Pick a time in the future."; $("#letter-opens").focus(); return; }
    const res = C.saveLetter(state, editingLetterId, { title: $("#letter-title").value, body: $("#letter-body").value, opensAt, goalId: byGoal ? $("#letter-goal").value : "" }, ctx());
    if (!res.ok) return showErrors(res.errors, { body: ["#letter-body", "#err-letter-body"], opensAt: ["#letter-opens", "#err-letter-opens"], goalId: ["#letter-goal", "#err-letter-opens"], _: ["#letter-body", "#err-letter-body"] });
    toast(editingLetterId ? "Letter changed ✉️" : "Sealed 💌");
    $("#letter-dialog").close(); editingLetterId = null;
    save(); renderAll();
  });
  $("#letter-delete").addEventListener("click", async () => {
    const l = C.findLetter(state, editingLetterId);
    $("#letter-dialog").close();
    if (l && await ask("Remove this letter?", "It's removed from both phones at the next sync, unread.", "Remove", { danger: true })) {
      if (C.deleteLetter(state, l.id, ctx()).ok) { save(); renderAll(); toast("Letter removed"); }
    }
  });

  // ------------------------------------------------------------ agreement reviews

  function renderReviewPlan() {
    const now = Date.now();
    const plan = allRels()[0].reviewPlan || C.defaultReviewPlan();
    $("#review-every").value = String(plan.months);
    const due = eachRel(() => C.agreementsToReview(state, state.deviceId, now)).flat();
    $("#areview-panel").hidden = !due.length;
    if (due.length) {
      $("#areview-text").textContent = `${due.length === 1 ? "One agreement" : `${due.length} agreements`} ${due.length === 1 ? "has" : "have"} stood for a while. Look over ${due.length === 1 ? "it" : "them"} together: keep, change, or let go.`;
    }
    const nexts = eachRel(() => C.nextReviewAt(state, state.deviceId)).filter(Boolean);
    const next = nexts.length ? Math.min(...nexts) : 0;
    $("#review-next").textContent = !plan.months ? "No regular reviews. You can still set a review date on a single agreement."
      : due.length ? "A review is due now (see above)."
      : next ? `Next review: ${new Date(next).toLocaleDateString([], { month: "long", day: "numeric", year: "numeric" })}. You'll get a reminder.`
      : "Each agreement is looked at again this long after you agreed to it.";
  }
  $("#review-every").addEventListener("change", (e) => {
    let ok = false;
    for (const st of allRels()) if (withRel(st, () => C.setReviewPlan(state, Number(e.target.value), ctx()).ok)) { ok = true; if (st.partner) dirty.add(relOf(st)); }
    if (ok) { save(); renderAll(); toast(many() ? "Saved with each of your partners 📜" : "Saved for both of you 📜"); }
  });

  function renderAreview() {
    const due = eachRel(() => C.agreementsToReview(state, state.deviceId, Date.now()).map((a) => ({ a, st: state }))).flat();
    if (!due.length) { if ($("#areview-dialog").open) { $("#areview-dialog").close(); toast("Review done. Thank you for talking it through 💜"); } return; }
    $("#areview-list").innerHTML = due.map(({ a, st }) => withRel(st, () => {
      const shared = C.SHARED_KINDS.includes(a.kind);
      const btns = [`<button class="primary small" data-keep-agreement="${esc(a.id)}">Keep it</button>`];
      if (C.canEditAgreement(a, state.deviceId)) btns.push(`<button class="task-action" data-edit-agreement="${esc(a.id)}">Change</button>`);
      if (shared) btns.push(`<button class="task-action" data-agree="${esc(a.id)}" data-yes="0">Withdraw</button>`);
      if (C.canEditAgreement(a, state.deviceId)) btns.push(`<button class="task-action delete" data-drop-agreement="${esc(a.id)}">Remove</button>`);
      return tagRel(`<article class="agreement"><p class="eyebrow">${esc(KIND_INFO[a.kind].title)}</p><h4>${esc(a.title)}</h4>${a.details ? `<p class="agreement-details">${relChip()}${esc(a.details)}</p>` : relChip() ? `<p class="agreement-details">${relChip()}</p>` : ""}<div class="task-actions">${btns.join("")}</div></article>`);
    })).join("");
  }
  $("#areview-start").addEventListener("click", () => { renderAreview(); openDialog($("#areview-dialog")); });

  document.addEventListener("click", async (e) => {
    const er = e.target.closest("[data-edit-routine]");
    if (er) { const r = C.findRoutine(state, er.dataset.editRoutine); if (r) openRoutineDialog(r); return; }
    const fr = e.target.closest("[data-fold-routine]");
    if (fr && !e.target.closest(".streak-chip, [data-routine-pause], [data-routine-ask]")) {
      const key = fr.dataset.foldRoutine, card = fr.closest(".routine");
      setRoutineFold(key, !card.classList.contains("folded"));
      renderRoutines();
      const again = $$("#routine-list .routine-fold").find((x) => x.dataset.foldRoutine === key);
      if (again && fr.classList.contains("routine-fold")) again.focus();
      return;
    }
    const ms = e.target.closest("[data-mark-stage]");
    if (ms) {
      const res = C.markStage(state, ms.dataset.markStage, ctx());
      if (!res.ok) { toast(res.reason); return; }
      playSound(res.finished ? "chime" : undefined);
      toast(res.finished ? `🏆 Goal reached: ${res.goal.title}!${res.points ? ` +${res.points} pts` : ""}` : `${res.goal.emoji} ${res.stage.title}: done!${res.points ? ` +${res.points} pts` : ""}`);
      save(); renderAll();
      return;
    }
    const us = e.target.closest("[data-undo-stage]");
    if (us) {
      const g = C.findGoal(state, us.dataset.undoStage);
      const last = g && g.stages.filter((s) => s.doneAt).pop();
      if (!last || !await ask(`Undo “${last.title}”?`, last.points ? `The ${last.points} points it gave come off again.` : "It goes back to not done.", "Undo")) return;
      if (C.undoStage(state, g.id, ctx()).ok) { save(); renderAll(); toast("Undone"); }
      return;
    }
    const eg = e.target.closest("[data-edit-goal]");
    if (eg) { const g = C.findGoal(state, eg.dataset.editGoal); if (g) openGoalDialog(g); return; }
    const ol = e.target.closest("[data-open-letter]");
    if (ol) {
      const res = C.openLetter(state, ol.dataset.openLetter, ctx());
      if (!res.ok) { toast(res.reason || "This letter can't be opened."); return; }
      playSound("chime"); buzz(1); save(); renderAll();
      return;
    }
    const el = e.target.closest("[data-edit-letter]");
    if (el) { const l = C.findLetter(state, el.dataset.editLetter); if (l) openLetterDialog(l); return; }
    const dl = e.target.closest("[data-delete-letter]");
    if (dl) {
      if (await ask("Remove this letter?", "It's removed from both phones at the next sync.", "Remove", { danger: true }) && C.deleteLetter(state, dl.dataset.deleteLetter, ctx()).ok) { save(); renderAll(); }
      return;
    }
    const ka = e.target.closest("[data-keep-agreement]");
    if (ka) { if (C.keepAgreement(state, ka.dataset.keepAgreement, ctx()).ok) { save(); renderAll(); renderAreview(); } return; }
    const da = e.target.closest("[data-drop-agreement]");
    if (da) {
      const a = state.agreements.find((x) => x.id === da.dataset.dropAgreement && !x.deleted);
      if (a && await ask("Remove this agreement?", `"${a.title}" will be removed from both phones at the next sync.`, "Remove", { danger: true }) && C.deleteAgreement(state, a.id, ctx()).ok) {
        save(); renderAll(); renderAreview(); toast("Agreement removed");
      }
    }
  });

  // ------------------------------------------------------------ back button & native events

  function handleBack() {
    if (tourAt > 0) { showTourStep(tourAt - 1); return true; }
    if (tourAt === 0) { endTour(); return true; }
    const open = $$("dialog[open]");
    if (open.length) { open[open.length - 1].close(); return true; }
    if (!$("#more-menu").hidden) { closeMore(); return true; }
    if (currentTab !== "tasks") { selectTab("tasks", false, true); return true; }
    return false;
  }

  /** Record tasks missed under a "missed tasks" agreement (a minute after their deadline), with every partner. */
  function checkMissed() {
    checkRoutines();
    let changed = false, last = null;
    const missed = [];
    for (const st of allRels()) withRel(st, () => {
      const n = state.ledger.length;
      const m = C.processMissed(state, ctx());
      if (!m.length && state.ledger.length === n) return; // (an on-time hand-in can cancel a miss)
      changed = true;
      if (st.partner) dirty.add(relOf(st));
      if (m.length) { missed.push(...m); last = st; }
    });
    if (!changed) return;
    save(); renderAll();
    if (missed.length) withRel(last, () => announceMissed(missed));
  }
  function announceMissed(list) {
    const pts = list.reduce((a, e) => a + Math.abs(e.points), 0);
    const x = list[list.length - 1];
    const who = x.for === state.deviceId ? "" : `${memberName(x.for)} `;
    const title = String(x.title || "").replace(/^⏰ Missed:\s*/, "");
    buzz(2);
    const verb = who ? `${who}missed` : "Missed";
    toast(list.length === 1 ? `⏰ ${verb}: ${title}${pts ? ` (−${pts} pts)` : ""}` : `⏰ ${verb} ${list.length} tasks${pts ? ` (−${pts} pts)` : ""}`);
  }

  function applyPendingActions() {
    const actions = nativeJson("takePendingActions");
    if (!actions || !actions.length) return;
    let n = 0;
    for (const st of allRels()) {
      const k = withRel(st, () => C.applyNativeActions(state, actions, ctx()));
      if (k) { n += k; if (st.partner) dirty.add(relOf(st)); }
    }
    if (n) { save(); renderAll(); toast(`Marked ${n} task${n === 1 ? "" : "s"} done from a notification 🐾`); }
  }

  // ------------------------------------------------------------ home-screen widgets (2.5.11, see Widgets.java)

  // A tap on a widget while the app is closed runs this page without a screen (WidgetRunner): it applies the tap
  // with the same rules as in the app, saves and syncs, then goes away again.
  /** What the widgets show: who you can click, your next tasks and today's routine steps. */
  function widgetData(now) {
    const s = state.settings, names = s.widgetNames !== false;
    const targets = allRels().filter((st) => st.partner && !C.canClick(st)).map((st) => ({ id: relOf(st), name: partnerNameOf(st) }));
    const tasks = [];
    for (const st of allRels()) withRel(st, () => {
      const me = state.deviceId;
      const add = (t, routine) => {
        // Only what this phone's person does: an owner's list is their pup's to do (as switches, what you set is theirs).
        if (C.taskSide(state, t, me) === "theirs") return;
        const proof = C.needsProof(t) && !C.canSkipProof(state, me, t);
        tasks.push({ id: t.id, title: names ? t.title : routine ? "Routine step" : "Task", routine: names ? routine : "", due: C.toMillis(t.due) || 0,
          points: t.points, proof: proof ? 1 : 0, waiting: proof && C.pendingSubmission(state, t.id) ? 1 : 0, who: many() ? partnerNameOf(state) : "", opens: C.opensAt(state, t) });
      };
      C.visibleTasks(state).open.forEach((t) => add(t, ""));
      for (const b of C.routineBoard(state, now)) {
        if (b.today) b.steps.forEach((t) => { if (!b.folded.done.has(t.id) && !b.folded.failed.has(t.id)) add(t, b.routine.title); });
      }
    });
    tasks.sort((a, b) => (a.due || 9e15) - (b.due || 9e15));
    return { v: 1, sound: s.sound, volume: s.volume, names, targets, tasks: tasks.slice(0, 8), more: Math.max(0, tasks.length - 8), at: now };
  }
  function pushWidgets() {
    if (!native) return;
    clearTimeout(widgetTimer);
    widgetTimer = setTimeout(() => callNative("setWidgetData", JSON.stringify(widgetData(Date.now()))), headless ? 50 : 600);
  }
  /** When a widget was tapped (a moment ago, never in the future). */
  function widgetAt(a) {
    const t = Number(a.at), now = Date.now();
    return Number.isFinite(t) && t <= now && t > now - 86400000 ? t : now;
  }
  /** Taps on the widgets since last time: clicks, finished tasks, check-ins. Each goes by the app's own rules. */
  function applyWidgetActions() {
    const list = nativeJson("takeWidgetActions");
    if (!Array.isArray(list) || !list.length) return;
    const clicks = new Map(), done = [], send = new Set();
    let checkin = "";
    for (const a of list.slice(0, 200)) {
      if (!a || typeof a !== "object") continue;
      if (a.type === "click" && typeof a.peer === "string") clicks.set(a.peer, (clicks.get(a.peer) || 0) + 1);
      else if (a.type === "complete" && typeof a.taskId === "string") done.push(a);
      else if (a.type === "checkin" && C.CHECKIN_COLORS.includes(a.color)) checkin = checkin === "red" ? "red" : a.color; // red always wins
    }
    const said = [];
    clicks.forEach((n, peer) => {
      const st = book.rels[peer];
      if (!st) { said.push("That partner isn't paired anymore."); return; }
      withRel(st, () => {
        const why = C.canClick(state);
        if (why) { said.push(why); return; }
        const k = Math.min(n, C.LIMITS.clicks);
        const res = C.sendNote(state, { clicks: k, text: "", emoji: "🐾" }, ctx());
        if (!res.ok) { said.push(res.errors[0].message); return; }
        send.add(peer);
        said.push(`🔔 Clicked ${partnerNameOf(state)}${k > 1 ? ` ×${k}` : ""}`);
      });
    });
    if (said.length) callNative("widgetResult", "click", said.join(" · "));
    const told = [];
    let routine = false;
    for (const a of done) {
      const st = allRels().find((x) => x.tasks.some((t) => t.id === a.taskId && !t.deleted));
      if (!st) { told.push("That task is gone."); continue; }
      withRel(st, () => {
        const t = state.tasks.find((x) => x.id === a.taskId && !x.deleted);
        const res = C.completeTask(state, a.taskId, { now: widgetAt(a), by: state.deviceId, tapped: true });
        if (res.ok) {
          told.push(`✓ ${state.settings.widgetNames !== false ? t.title : "Done"}${res.points ? ` +${res.points} pts` : ""}`);
          if (st.partner) send.add(relOf(st));
          if (t.routineId) routine = true;
        } else told.push(res.reason === "proof" ? "📷 That one needs proof: tap 📷 to hand it in." : res.reason === "missed" ? "That task was missed, so it's locked." : res.reason === "already-done" ? "Already done ✓" : res.reason === "not-yet" ? `🔒 Not yet: that one opens ${opensLabel(res.opensAt)}.` : "Couldn't finish that task.");
      });
    }
    if (told.length) callNative("widgetResult", "task", told.join(" · "));
    if (clicks.size || done.length) {
      send.forEach((id) => dirty.add(id));
      save(); renderAll();
      if (routine) checkRoutines();
      if (send.size && syncStatus.paired) startSync(true, Array.from(send));
    }
    if (checkin) {
      const rels = allRels();
      const res = addCheckinTo(rels, { color: checkin });
      if (res.ok) afterCheckin(res, rels);
      callNative("widgetResult", "checkin", !res.ok ? res.errors[0].message
        : checkin === "red" ? "🔴 Red sent. Everything is paused for you. Take the time you need 🌙"
        : checkin === "yellow" ? "🟡 Yellow sent: time to slow down." : "🟢 Green sent. Thanks for checking in 🐾");
    }
  }
  /** "Hand in" tapped on a task widget: open that task's hand-in. */
  function takeOpenRequest() {
    const id = callNative("takeOpenRequest");
    if (typeof id === "string" && id) setTimeout(() => openHandIn(id), 350);
    const t = callNative("takeOpenTarget");
    if (typeof t === "string" && t) { try { openFromNotification(JSON.parse(t)); } catch (e) { /* ignore */ } }
  }

  /**
   * A partner notification was tapped (2.8.1): show that partner, on the page where it can be read. The alert id says
   * what it was about (see C.alertsFor): kind notes and check-ins are on Check-in, requests and tasks on Tasks, and so on.
   */
  const ALERT_PLACES = {
    c: ["connect", "#checkin-list"], lt: ["connect", "#letter-list"], lo: ["connect", "#letter-list"],
    rq: ["tasks", "#request-list"], ra: ["tasks", "#request-list"], t: ["tasks"], rt: ["tasks"], pf: ["tasks"], pa: ["tasks"],
    q: ["agreements", "#consequence-list"], qa: ["agreements", "#consequence-list"], ag: ["agreements"],
    x: ["history"], d: ["history"], rb: ["history"], gs: ["history", "#goal-list"],
    // 2.13.6
    dn: ["history"], rf: ["tasks", "#routine-list"], fg: ["history"], ru: ["history"], sc: ["history"], te: ["tasks"], tx: ["tasks"],
    rn: ["rewards", "#reward-grid"], tku: ["rewards", "#ticket-panel"], tkr: ["rewards", "#ticket-panel"], tkg: ["rewards", "#ticket-panel"], tks: ["rewards", "#ticket-panel"], gn: ["history", "#goal-list"], aa: ["agreements"], pz: ["connect"]
  };
  function openFromNotification(t) {
    if (!t || typeof t !== "object") return;
    if (typeof t.peer === "string" && book.rels[t.peer] && many()) setFocus(t.peer);
    const alert = typeof t.alert === "string" ? t.alert : "";
    const kind = alert.split(":")[0], ref = alert.slice(kind.length + 1).split(":")[0];
    // Messages (2.9): open the chat. A plain click has nothing to read: just open the app (on that partner).
    if (kind === "gb") { selectTab("connect", false, true); setTimeout(() => { openChat("g:" + ref); setTimeout(openBoard, 200); }, 300); return; }
    if (["n", "rx", "gi", "gj"].includes(kind)) {
      let key = kind === "gi" || kind === "gj" ? "g:" + ref : "";
      for (const st of key ? [] : allRels()) {
        const r = kind === "rx" ? (st.reactions || []).find((x) => x.id === ref) : null;
        const n = (st.notes || []).find((x) => x.id === (r ? r.note : ref));
        if (!n) continue;
        if (C.isPlainClick(n)) return;
        key = C.chatKeyOf(n, st);
        break;
      }
      if (key) { selectTab("connect", false, true); setTimeout(() => openChat(key), 300); }
      return;
    }
    const place = ALERT_PLACES[kind];
    if (!place) return;
    selectTab(place[0], false, true);
    setTimeout(() => {
      const el = place[1] && $(place[1]);
      if (el) { const d = el.closest("details"); if (d) d.open = true; el.scrollIntoView({ block: "start", behavior: "smooth" }); }
      if (kind === "pf" && state.submissions && state.submissions.some((x) => x.id === ref && x.status === "pending")) openReview(ref);
    }, 350);
  }

  // ------------------------------------------------------------ app updates (2.5.12)
  // The relay computer hands out new versions. The phone checks when the app is opened or comes back to the screen,
  // at most every 8 hours (2.18.1; once a day before, so a version out in the evening often waited until the next
  // evening), says so once per version, and Settings can check and install any time. Android asks before installing.
  const UPDATE_EVERY = 8 * 3600 * 1000;
  const UPDATE_ERRORS = {
    norelay: "There's no relay computer set up and GitHub is switched off, so there's nowhere to get updates from.",
    unreachable: "Couldn't reach the relay computer or GitHub. Try again later.",
    nothing: "You already have the newest version.",
    corrupt: "The download didn't come through right, so it wasn't installed. Try again.",
    notours: "That download isn't a real Pup Tracker update (it isn't signed like this app), so it wasn't installed.",
    older: "That download isn't newer than what you have, so it wasn't installed.",
    install: "Android couldn't install the update. Try again.",
    declined: "The update wasn't installed. You can install it from here any time.",
    permission: "Allow Pup Tracker to install updates, then come back. It carries on by itself.",
    space: "There isn't enough room on the phone for the update.",
  };
  // Samsung (2.5.13): Auto Blocker stops every update that isn't from the Play Store or Galaxy Store, and no app may get
  // around it. So the app opens Auto Blocker for the person to switch off (Samsung asks for their fingerprint or PIN),
  // carries on when they come back, and offers to open it again afterwards so they can switch it back on.
  const AUTO_BLOCKER_ON = "Samsung's Auto Blocker stopped the update. Switch it off for a moment (Settings › Security and privacy › Auto Blocker), then tap Install again.";
  let updateMsg = "", updateManual = false, updateAfterPermission = false, updateAfterAutoBlocker = false;
  /** Install the update: on a Samsung phone, Auto Blocker comes first. */
  async function startInstall() {
    const info = updateState();
    if (!info || !info.newer) return;
    if (info.samsung) {
      const open = await ask("Switch off Auto Blocker for a moment",
        "Samsung's Auto Blocker stops every app update that isn't from the Play Store or Galaxy Store, this one too. Tap Open Auto Blocker, switch it off and confirm with your fingerprint or PIN, then come back here: the update carries on by itself. Afterwards Pup Tracker offers to open it again so you can switch it back on.",
        "Open Auto Blocker", { cancelLabel: "It's off already" });
      if (open) {
        const where = callNative("updateOpenAutoBlocker");
        if (where === "autoblocker" || where === "security") {
          storageSet("pup_ab_off", "1");
          updateAfterAutoBlocker = true;
          updateMsg = where === "autoblocker" ? "Switch Auto Blocker off, then come back here. The update carries on by itself."
            : "Tap Auto Blocker, switch it off, then come back here. The update carries on by itself.";
          renderUpdates();
          return;
        }
        toast("Couldn't open Settings. Open Settings › Security and privacy › Auto Blocker, switch it off, then tap Install again.");
        return;
      }
    }
    updateManual = true; updateMsg = "Getting ready…"; renderUpdates(); callNative("updateInstall");
  }
  /** Auto Blocker was switched off for an update: offer to open it again to switch it back on. */
  async function remindAutoBlocker(message) {
    if (storageGet("pup_ab_off") !== "1" || $("#confirm-dialog").open) return;
    storageSet("pup_ab_off", "");
    if (await ask("Switch Auto Blocker back on? 🛡️", message,
      "Open Auto Blocker", { cancelLabel: "Not now" })) callNative("updateOpenAutoBlocker");
  }
  function updateState() {
    const s = callNative("updateStatus");
    try { return s ? JSON.parse(s) : null; } catch (e) { return null; }
  }
  function renderUpdates(info) {
    if (!native || headless) return;
    info = info || updateState();
    if (!info || info.current === undefined) return;
    $("#update-panel").hidden = false;
    const l = info.newer ? info.latest : null;
    if (!info.busy && /^Downloading/.test(updateMsg)) updateMsg = "";
    const when = info.checkedAt ? new Date(info.checkedAt).toLocaleString([], { weekday: "short", hour: "numeric", minute: "2-digit" }) : "";
    $("#update-version").textContent = `This phone has version ${info.currentName}.`;
    $("#update-status").textContent = updateMsg || (l ? `Version ${l.versionName} is ready to install.`
      : when ? `That's the newest one (checked ${when}).` : "");
    $("#update-notes").textContent = l && l.notes ? l.notes : "";
    $("#update-notes").hidden = !(l && l.notes);
    const inst = $("#update-install");
    inst.hidden = !l;
    if (l) inst.textContent = `Install ${l.versionName}`;
    inst.disabled = $("#update-check").disabled = !!info.busy;
  }
  /** About once a day, on opening the app: ask the relay. */
  function autoCheckUpdates() {
    if (!native || headless) return;
    const info = updateState();
    if (!info || info.current === undefined) return;
    // Right after an update too (2.13): asking tells the relays this phone's version, so they look for a relay update.
    const fresh = storageGet("pup_ran_version") !== String(info.current);
    storageSet("pup_ran_version", String(info.current));
    if (fresh || Date.now() - (info.checkedAt || 0) > UPDATE_EVERY) { updateManual = false; callNative("updateCheck"); } else announceUpdate(info);
  }
  /** Say once per version that there's an update. */
  async function announceUpdate(info) {
    if (!info.newer || !info.latest || $("#confirm-dialog").open) return;
    const v = String(info.latest.versionCode);
    if (storageGet("pup_update_told") === v) return;
    storageSet("pup_update_told", v);
    const n = String(info.latest.notes || "").trim();
    const notes = n ? ` What's new: ${n}${/[.!?]$/.test(n) ? "" : "."}` : "";
    if (await ask("Update ready 🐾", `Version ${info.latest.versionName} of Pup Tracker is ready.${notes} Install it now? Android asks you to confirm. You can also do it later in Settings.`, "Install", { cancelLabel: "Later" })) startInstall();
  }
  function onUpdate(data) {
    const manual = updateManual;
    switch (data.stage) {
      case "checked":
        updateMsg = "";
        if (manual && !data.newer) toast("You have the newest version 🐾");
        if (manual && data.newer) storageSet("pup_update_told", String(data.latest.versionCode));
        else announceUpdate(data);
        break;
      case "progress": updateMsg = `Downloading… ${data.percent || 0}%`; break;
      case "installing": updateMsg = "Android asks you to confirm the update."; break;
      case "permission": updateMsg = UPDATE_ERRORS.permission; updateAfterPermission = true; break;
      case "failed":
        updateMsg = data.samsung && data.message === "install" ? AUTO_BLOCKER_ON
          : data.samsung && data.message === "declined" ? `${UPDATE_ERRORS.declined} If Samsung said "Unknown app blocked", switch Auto Blocker off first.`
          : (UPDATE_ERRORS[data.message] || UPDATE_ERRORS.install);
        if (manual || !["unreachable", "norelay"].includes(data.message)) { if (data.message !== "declined") toast(updateMsg); } else updateMsg = "";
        // Not installed after all: Auto Blocker may still be off (unless it's what stopped the install).
        if (data.message !== "install" && data.message !== "permission") {
          setTimeout(() => remindAutoBlocker("The update wasn't installed. If you switched Auto Blocker off for it, switch it back on to keep your phone protected."), 1500);
        }
        break;
      default: break;
    }
    if (data.stage !== "progress") updateManual = data.stage === "installing" || data.stage === "permission" ? manual : false;
    renderUpdates(data);
  }
  /** Back from Android's settings or its install screen. */
  function resumeUpdates() {
    const info = updateState();
    if (updateAfterAutoBlocker && info && info.newer) {
      // Back from Auto Blocker: carry on. If it's still on, Samsung stops the install and the page says so.
      updateAfterAutoBlocker = false; updateManual = true; updateMsg = "Getting ready…"; callNative("updateInstall");
    } else if (updateAfterPermission && info && info.canInstall && info.newer) { updateAfterPermission = false; updateManual = true; updateMsg = ""; callNative("updateInstall"); }
    renderUpdates(info);
  }
  /** The first start after an update says so. */
  function sayIfUpdated() {
    if (!native || headless) return;
    const info = updateState();
    if (!info || !info.currentName) return;
    const before = storageGet("pup_version");
    storageSet("pup_version", info.currentName);
    if (before && before !== info.currentName) {
      setTimeout(() => toast(`Updated to ${info.currentName} 🐾`), 900);
      setTimeout(() => remindAutoBlocker(`Updated to ${info.currentName} 🐾 Auto Blocker is still off: switch it back on to keep your phone protected.`), 1800);
    }
  }

  function onNative(type, data) {
    data = data || {};
    switch (type) {
      case "update":
        onUpdate(data);
        break;
      case "widget":
        applyWidgetActions();
        break;
      case "inbox": // a partner's sync arrived while this page was in the background (2.9: a group to pass on)
        takeInbox();
        break;
      case "focus":
        checkCopiedInvite();
        break;
      case "location":
        onLocationAnswer(String(data.peer || ""), String(data.json || "{}"));
        break;
      case "locationWatched":
        gpsLive = data.status === "live";
        renderGpsPill();
        if (currentTab === "tracker") renderTracker();
        break;
      case "locationPermission":
        onLocationPermission(String(data.state || "none"));
        break;
      case "stepPermission": {
        const then = stepsAfterAllow;
        stepsAfterAllow = null;
        if (data.status === "ok") { if (then) then(); else toast("Steps are counted on walks now 👣"); }
        else toast("Steps aren't counted. You can allow \"Physical activity\" in Android's app settings.");
        if ($("#walk-dialog").open) withRel(dialogRel("#walk-dialog"), () => { if (walkUi && walkUi.phase === "ready") { $("#walk-body").innerHTML = ""; renderWalk(); } });
        if ($("#steps-dialog").open) withRel(dialogRel("#steps-dialog"), renderSteps);
        break;
      }
      case "speech":
        if (data.state === "done" || data.state === "error") { speakingKey = null; markSpeaking(); }
        if (data.state === "error") toast("This phone has no voice for reading aloud. You can add one in Android's text-to-speech settings.");
        break;
      case "resume":
        checkClock();
        gpsLive = locState().status === "live";
        takeInbox(); setTimeout(takeShared, 300); setTimeout(() => checkWalkRunning(true), 500);
        applyPendingActions(); applyWidgetActions(); takeOpenRequest(); checkMissed(); pushReminders(); pushRelayNames(); renderNotifStatus(); refreshSyncStatus(); renderAll(); queueAutoSync(true); fetchProofMedia(false);
        resumeUpdates(); setTimeout(autoCheckUpdates, 3000);
        break;
      case "notificationPermission":
        renderNotifStatus(); pushReminders();
        if (!data.granted && state.settings.notifications) toast("Reminders are blocked. You can allow them later in Settings.");
        break;
      case "fileSaved":
        toast(data.ok ? "Backup saved" : "Backup not saved");
        break;
      case "photoPicked":
        if (data.ok) setPhoto(String(data.dataUrl || ""));
        else if (data.error) toast(String(data.error).slice(0, 120));
        break;
      case "proofPhoto":
        onProofPhoto(data);
        break;
      case "recording":
        onRecording(data);
        break;
      case "proofAudio":
        onProofAudio(data);
        break;
      case "mediaReady":
        onMediaReady(data);
        break;
      case "mediaArrived": // a photo or recording came by letter (2.24.7)
        mediaFetch.gone.delete(String(data.id || ""));
        if (reviewingId && $("#review-dialog").open) renderReview();
        if ($("#chat-dialog").open) renderChat(false);
        queueChatFiles(); // as a group's hub: pass it on
        break;
      case "chatImage": // a picture for a chat message: camera, photo picker or the keyboard (2.25.0)
        onChatImage(data);
        break;
      case "gpxAccess":
        gpxAccessAnswered(!!data.ok);
        break;
      case "gpxFiles":
        gpxList = (Array.isArray(data.files) ? data.files : []).filter((f) => f && typeof f.id === "string" && typeof f.name === "string");
        renderGpxList();
        break;
      case "gpxOpened":
        if (data.ok && gpxTarget === "mine") routeFromGpx(String(data.content || ""), (route) => keepNewRoute(route, gpxName(String(data.content || ""))));
        else if (data.ok) routeFromGpx(String(data.content || ""), (route) => { routeDraft = route; renderRouteField(); toast(`Route imported: ${km(route.len)} 🗺️`); });
        else if (data.error) ask("Couldn't open that file", data.error, "OK", { alertOnly: true });
        break;
      case "gpxShared": {
        const g = callNative("takeSharedGpx");
        if (typeof g === "string" && g) useSharedGpx(g);
        break;
      }
      case "fileOpened":
        if (data.ok) importText(String(data.content || ""));
        else if (data.error) ask("Couldn't open that file", data.error, "OK", { alertOnly: true });
        break;
      case "pairResult": {
        const wasRemote = !!(syncStatus.remoteInvite || syncStatus.remoteJoin || syncStatus.nearby || sasShowing || data.nearby);
        joinBusy = false; pairing = null; remotePairMsg = ""; closeSas();
        const st = data.ok ? addPartner(data.peer || {}, pairRole()) : null;
        if (st) {
          state = st; pairView = "";
          persist(); refreshSyncStatus(); pushLive(); renderLive(); fillSettingsForm(); renderAll();
          const add = $("#add-partner"); if (add) add.open = false;
          const name = partnerNameOf(st);
          toast(data.remote ? `Paired with ${name} 🤝 Internet sync is on.` : `Paired with ${name} 🤝`);
          if (data.remote) setTimeout(offerLive, 1500);
          else setTimeout(() => offerApart(name), 1500); // together right now: the best moment to set up syncing apart
          if (data.initiator) startSync(false, [relOf(st)]);
        } else {
          refreshSyncStatus();
          const el = $("#join-error");
          const msg = (!data.ok && data.error) || "Pairing didn't work. Check the address and code and try again.";
          if (wasRemote) ask("Pairing didn't finish", msg, "OK", { alertOnly: true });
          else if (el) el.textContent = msg; else toast(msg);
        }
        break;
      }
      case "syncResult": {
        const peer = String(data.peer || "");
        syncBusy.delete(peer);
        let msg;
        if (data.ok && data.payload) {
          const r = mergeIncoming(String(data.payload), null, peer);
          msg = r.ok ? "Synced just now." : "Your partner sent data this version can't read.";
        } else if (data.ok && data.via === "relay") {
          const st = book.rels[peer], name = st ? partnerNameOf(st) : "your partner";
          msg = data.same ? "In sync ✓" : String(data.queued) === "1" ? `Sent. ${name}'s phone gets it as soon as it's online.` : `Sent to ${name}'s phone ✓`;
        } else if (data.ok) msg = "Synced just now."; // over the internet, our data went across in the partner's sync
        else msg = data.error || "Couldn't reach your partner. Are both phones on the same Wi-Fi with the app open?";
        if (peer) syncMsg.set(peer, msg);
        if (peer) { if (data.ok) syncFailed.delete(peer); else syncFailed.add(peer); }
        refreshSyncStatus();
        if (dirty.size) queueAutoSync(); // changes made while this one ran
        break;
      }
      case "syncWaiting":
        if (data.peer) syncMsg.set(String(data.peer), "Not on the same Wi-Fi: trying over the internet. This can take up to a minute…");
        refreshSyncStatus();
        break;
      case "remoteTest":
        onRemoteTest(data);
        break;
      case "relayCheck":
        onRelayCheck(data);
        break;
      case "relayAdmin":
        onRelayAdmin(data);
        break;
      case "lineChanged": {
        refreshSyncStatus();
        // The relay connection is back (or the partner just came on it): try again for partners whose last sync
        // failed, instead of leaving "Couldn't reach…" up while the way through is open again (2.20.4).
        const back = String(data.ok) === "true" ? Array.from(syncFailed) : String(data.online) === "1" && syncFailed.has(String(data.peer)) ? [String(data.peer)] : [];
        const now = Date.now(), again = back.filter((id) => now - (retriedAt.get(id) || 0) > 60000 && !syncBusy.has(id));
        again.forEach((id) => retriedAt.set(id, now));
        if (again.length) setTimeout(() => syncSoon(again), 1500);
        break;
      }
      case "relaysAdopted":
        // The partner's relay computer, saved on this phone too (one less thing to set up).
        refreshSyncStatus(); renderRemote();
        // A moment later, so a "Paired with …" message doesn't hide it.
        setTimeout(() => {
          const got = String(data.relays || "").split(/[\s,]+/).filter(Boolean);
          toast(got.length && got.every(homeOnlyRelay)
            ? `Saved ${data.name ? `${data.name}'s` : "your partner's"} relay computer, but its address only works on its own Wi-Fi. For syncing apart, add the "Address for the app" that PupRelay shows.`
            : `Saved ${data.name ? `${data.name}'s` : "your partner's"} relay computer for syncing apart 🖥️`);
        }, 2600);
        break;
      case "remotePairState":
        remotePairMsg = data.stage === "needReply" ? "" : (REMOTE_STAGE[data.stage] || "");
        refreshSyncStatus();
        break;
      case "nearbyFound":
      case "pairTrace":
        refreshSyncStatus();
        break;
      case "remotePairVerify":
        showSas(data);
        break;
      case "networkChanged":
        // A new network (say Wi-Fi to mobile data): sync soon, which also tells partners where this phone is now.
        refreshSyncStatus(); queueAutoSync(true);
        break;
      case "peerFound":
        // A partner just appeared on the network: catch up with anything that changed while apart.
        refreshSyncStatus();
        if (data.peer && book.rels[data.peer]) { dirty.add(String(data.peer)); queueAutoSync(); } else queueAutoSync(true);
        break;
      case "remindersChanged":
        renderNotifStatus();
        break;
      default:
        break;
    }
  }

  /** Called by the Android sync host when a partner sends their data. Returns what we share with them, merged. */
  function handleSyncRequest(payloadText, peer) {
    const r = mergeIncoming(payloadText, null, peer ? String(peer) : "");
    if (!r.ok) return JSON.stringify({ error: r.error });
    const id = relOf(r.st);
    if (id) { syncMsg.set(id, "Synced just now."); dirty.delete(id); } // the reply carries our changes
    refreshSyncStatus();
    return JSON.stringify(C.syncPayload(r.st, Date.now()));
  }

  window.PupApp = { onNative, handleBack, handleSyncRequest, openHandIn, openReview };

  // ------------------------------------------------------------ start

  fillSettingsForm();
  renderNotifStatus();
  refreshSyncStatus();
  takeInbox();
  setTimeout(takeShared, 500);
  setTimeout(() => checkWalkRunning(true), 700); // a walk that runs (or stopped unsaved) while the app was closed
  pushLive();
  applyPendingActions();
  applyWidgetActions();
  takeOpenRequest();
  checkMissed();
  checkClock();
  gpsLive = locState().status === "live";
  renderAll();
  save({ noSync: true });
  pruneProofMedia();
  fetchProofMedia(false);
  // A new install sees the tour first; Android's "allow notifications?" comes when it ends (2.17.1).
  const touring = firstRun && !headless && !storageGet("pup_tour");
  if (!touring) askNotificationsOnce();
  if (startupNotice) setTimeout(() => toast(startupNotice), 400);
  if (touring) setTimeout(startTour, 700);
  sayIfUpdated();
  renderUpdates();
  setTimeout(autoCheckUpdates, 4000);
  $("#update-check").addEventListener("click", () => { updateManual = true; updateMsg = "Checking…"; renderUpdates(); callNative("updateCheck"); });
  $("#update-install").addEventListener("click", startInstall);
  // Things that change with the clock alone: today's counts, letters becoming ready to open, a review falling due.
  setInterval(() => {
    renderHeader(); renderLetters(); renderReviewPlan();
    if (!$("#missed-section").hidden && !$("dialog[open]")) renderTasks(); // a missed task leaves the list after a day
  }, 60000);
  setInterval(checkMissed, 15000);
})();
