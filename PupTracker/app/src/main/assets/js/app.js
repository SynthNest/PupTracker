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

  let state;
  let startupNotice = "";
  (function load() {
    const raw = storageGet(STORAGE_KEY);
    const res = C.loadState(raw, raw ? null : readLegacy(), { now: Date.now() });
    if (res.state) {
      state = res.state;
      if (res.source === "v1") startupNotice = "Your tasks were upgraded to the new format 🐾";
    } else {
      if (raw) storageSet(`pup_state_corrupt_${Date.now()}`, raw);
      state = C.createState({ now: Date.now() });
      startupNotice = "Saved data couldn't be read, so a fresh start was made. The old data was kept aside.";
    }
  })();

  const ctx = () => ({ now: Date.now(), by: state.deviceId });

  function persist() {
    if (!storageSet(STORAGE_KEY, C.serializeState(state))) toast("Couldn't save. Storage may be full.");
  }

  /** Persist, refresh reminders and (if paired) queue a background sync. */
  function save(opts) {
    persist();
    pushReminders();
    pushSnapshot();
    if (!(opts && opts.noSync)) queueAutoSync();
  }

  // ------------------------------------------------------------ live notifications (see LiveService)

  /** Tell the Android side whether to keep listening while the app is closed, and how to word alerts. */
  function pushLive() {
    if (!native) return;
    const s = state.settings;
    callNative("setLive", JSON.stringify({
      on: !!(s.live && state.partner), privacy: s.notificationPrivacy, sound: s.sound,
      quietEnabled: s.quietEnabled, quietStart: s.quietStart, quietEnd: s.quietEnd, partnerName: state.partner ? state.partner.name : ""
    }));
    pushSnapshot();
  }
  let snapshotTimer = null;
  /** While the app is closed, the partner's syncs are answered with this copy of our shared data. */
  function pushSnapshot() {
    if (!native || !state.settings.live || !state.partner) return;
    clearTimeout(snapshotTimer);
    snapshotTimer = setTimeout(() => callNative("setSnapshot", JSON.stringify(C.syncPayload(state, Date.now()))), 1500);
  }
  /** What the partner sent while the app was closed: merge it now. */
  function takeInbox() {
    const text = callNative("takeInbox");
    if (typeof text === "string" && text) mergeIncoming(text, { away: true });
  }

  function pushReminders() {
    if (!native) return;
    const now = Date.now();
    const reminders = C.computeReminders(state, now);
    const activeTaskIds = C.visibleTasks(state).open.map((t) => t.id);
    // A shown or snoozed check-in reminder stays until today's check-in is done.
    const today = C.dateKey(new Date(now));
    if (!C.hasCheckinOn(state, state.deviceId, today)) activeTaskIds.push(C.checkinReminderId(today));
    reminders.forEach((r) => { if (r.id.startsWith("checkin-")) activeTaskIds.push(r.id); });
    callNative("setReminders", JSON.stringify({ reminders, activeTaskIds }));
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
    return role === "organizer" ? names[0] : role === "participant" ? names[1] : "Just me";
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
  function canManage() { return C.canManage(state, state.deviceId); }
  function defaultDue() {
    const d = new Date(Date.now() + 30 * 60000);
    d.setMinutes(d.getMinutes() < 30 ? 30 : 60, 0, 0);
    return C.formatLocal(d);
  }

  // ------------------------------------------------------------ toast & dialogs

  let toastTimer = 0;
  function toast(msg) {
    const el = $("#toast");
    el.textContent = msg; el.classList.add("show");
    clearTimeout(toastTimer); toastTimer = setTimeout(() => el.classList.remove("show"), 2400);
  }

  let lastFocus = null;
  function openDialog(d) { lastFocus = document.activeElement; d.showModal(); }
  document.addEventListener("close", (e) => {
    if (e.target.tagName === "DIALOG" && lastFocus && document.contains(lastFocus)) { try { lastFocus.focus(); } catch (err) { /* ignore */ } }
  }, true);
  document.addEventListener("click", (e) => { const c = e.target.closest("[data-close]"); if (c) c.closest("dialog").close(); });

  /** Accessible replacement for window.confirm / alert. Resolves true when confirmed. */
  function ask(title, message, okLabel, opts) {
    const d = $("#confirm-dialog");
    $("#confirm-title").textContent = title;
    $("#confirm-message").textContent = message;
    const ok = $("#confirm-ok"), cancel = $("#confirm-cancel");
    ok.textContent = okLabel || "OK";
    ok.className = opts && opts.danger ? "danger" : "primary";
    cancel.hidden = !!(opts && opts.alertOnly);
    return new Promise((resolve) => {
      const done = (v) => { ok.onclick = cancel.onclick = null; d.removeEventListener("cancel", onCancel); d.close(); resolve(v); };
      const onCancel = (e) => { e.preventDefault(); done(false); };
      ok.onclick = () => done(true);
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
  function playSound(kind) {
    const sound = kind || state.settings.sound;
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

  function applyLook() {
    document.body.dataset.theme = state.profile.theme;
    paintAvatar($("#hero-avatar"), state.profile, state.profile.role);
  }

  function renderHeader(sum) {
    applyLook();
    $("#greeting").textContent = `Welcome, ${state.profile.name || "pup"}!`;
    $("#done-count").textContent = sum.today.done;
    $("#total-count").textContent = sum.today.due;
    const pct = sum.today.due ? Math.round((sum.today.done / sum.today.due) * 100) : 0;
    $("#progress-bar").style.width = pct + "%";
    $("#progress-track").setAttribute("aria-valuenow", String(pct));
    $("#progress-label").textContent = !sum.today.due ? "Nothing due today. Enjoy the day!"
      : sum.today.done === sum.today.due ? "Everything for today is done. Well done!"
      : `${sum.today.due - sum.today.done} left for today`;
    const r = R();
    const pupName = r.mode === "owner-pup" ? personName(r.pup) : "";
    $("#balance-chip").textContent = iAmOwner() ? `${pupName}: ${sum.balance} pts` : `${sum.balance} pts`;
    $("#hero-sub").textContent = iAmOwner() ? `You're overseeing ${pupName}, your ${pupWord().toLowerCase()}.`
      : iAmPup() ? `Your ${ownerWord().toLowerCase()} ${personName(r.owner)} sets your tasks. Small steps count.`
      : state.profile.role === "organizer" && !state.partner ? `Pair with your ${pupWord().toLowerCase()} in Settings to start overseeing.`
      : "Small steps count. Celebrate what gets done.";
    renderOverview(r);
    renderClicker(r);
    const paired = !!(state.partner && syncStatus.paired);
    $("#status-text").textContent = state.settings.paused ? "PAUSED" : paired ? `PAIRED WITH ${state.partner.name.toUpperCase()}` : "ON THIS DEVICE";
    $("#status-pill").classList.toggle("paused", !!state.settings.paused);
    $("#pause-banner").hidden = !state.settings.paused;
    renderPartnerAlert();
    const mine = C.latestCheckin(state, state.deviceId);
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

  /** On the owner's phone: how the pup is doing and what is waiting, at a glance. */
  function renderOverview(r) {
    const box = $("#pup-overview");
    if (!iAmOwner()) { box.hidden = true; return; }
    const pup = r.pup, m = state.members[pup] || {};
    const last = C.latestCheckin(state, pup);
    const waiting = (state.requests || []).filter((q) => !q.deleted && q.to === state.deviceId && q.status === "pending").length;
    const open = (state.consequences || []).filter((q) => !q.deleted && q.to === pup && (q.status === "pending" || q.status === "accepted")).length;
    box.hidden = false;
    box.innerHTML = `<div class="overview-row"><span class="overview-who">${miniAvatar(pup)} <strong>${esc(personName(pup))}</strong>${m.paused ? ` <span class="chip-soft">Taking a break</span>` : ""}</span>
      <span>${last ? `<span class="light-dot ${last.color}" aria-hidden="true"></span> ${esc(COLOR_LABEL[last.color])} <span class="muted tiny">${esc(fmtWhen(last.at))}</span>` : `<span class="muted">No check-in yet</span>`}</span></div>
      <div class="row wrap">${waiting ? `<button class="primary small" id="overview-requests">🙋 ${waiting} request${waiting > 1 ? "s" : ""} waiting</button>` : `<span class="muted tiny">No requests waiting.</span>`}${open ? ` <span class="chip-soft">${open} open consequence${open > 1 ? "s" : ""}</span>` : ""}</div>`;
  }

  // ------------------------------------------------------------ clicker

  function renderClicker(r) {
    const row = $("#clicker-row");
    const paired = !!state.partner;
    // Someone who picked the owner role sees their Click button even before pairing (greyed out, with the reason).
    const ownerAlone = !paired && C.roleOf(state, state.deviceId) === "organizer";
    const showSend = (paired || ownerAlone) && !(r.mode === "owner-pup" && !iAmOwner());
    const sendWhy = showSend ? (ownerAlone ? pairFirstForClicks() : C.canClick(state)) : "";
    const showSelf = !iAmOwner() && !ownerAlone;
    if (!showSend && !showSelf) { row.hidden = true; return; }
    const self = C.canSelfClick(state, Date.now());
    row.hidden = false;
    row.innerHTML = (showSend ? `<button class="primary clicker-btn" id="click-send"${sendWhy ? ` aria-disabled="true"` : ""}>${clickBurst ? `🔔 ×${clickBurst}` : `🔔 Click ${paired ? esc(personName(state.partner.deviceId)) : `your ${esc(pupWord().toLowerCase())}`}`}</button>` : "")
      + (showSend && sendWhy ? `<p class="muted tiny">${esc(sendWhy)}</p>` : "")
      + (showSelf ? `<button class="secondary clicker-btn" id="click-self"${self.ok ? "" : ` aria-disabled="true"`}>🔔 Click myself${self.cost ? ` · ${self.cost} pts` : ""}</button>` : "")
      + (showSelf && !self.ok ? `<p class="muted tiny">${esc(self.reason)}</p>` : "");
  }

  function pairFirstForClicks() {
    return `Pair with your ${C.roleOf(state, state.deviceId) === "organizer" ? pupWord().toLowerCase() : "partner"} in Settings first to send clicks.`;
  }

  let clickBurst = 0, clickTimer = null;
  /** Quick taps add up (×2, ×3…) and go out together a moment after the last tap. */
  function tapClick() {
    const why = C.canClick(state);
    if (why) { toast(why); return; }
    clickBurst = Math.min(C.LIMITS.clicks, clickBurst + 1);
    if (state.settings.sound !== "off") playSound("clicker");
    const b = $("#click-send"); if (b) b.textContent = `🔔 ×${clickBurst}`;
    clearTimeout(clickTimer);
    clickTimer = setTimeout(sendClicks, 1200);
  }
  function sendClicks() {
    const n = clickBurst; clickBurst = 0;
    if (!n) return;
    const res = C.sendNote(state, { clicks: n, text: "", emoji: "🐾" }, ctx());
    if (!res.ok) { toast(res.errors[0].message); renderAll(); return; }
    persist(); pushReminders(); pushSnapshot(); renderAll();
    toast(`🔔 Clicked ${personName(state.partner.deviceId)}${n > 1 ? ` ×${n}` : ""}`);
    syncSoon();
  }
  function selfClick() {
    const res = C.selfClick(state, ctx());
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
    if (e.target.closest("#click-send")) tapClick();
    else if (e.target.closest("#click-self")) selfClick();
  });

  function renderPartnerAlert() {
    const alert = C.partnerAlert(state, Date.now());
    const show = !!alert && storageGet("pup_alert_seen") !== alert.id;
    $("#partner-alert").hidden = !show;
    if (!show) return;
    const who = memberName(alert.by);
    $("#partner-alert-dot").className = "light-dot " + alert.color;
    const needs = alert.needs.length ? ` They'd like: ${alert.needs.map((n) => NEED_LABEL[n].toLowerCase()).join(", ")}.` : "";
    const note = alert.note ? ` “${alert.note}”` : "";
    $("#partner-alert-text").textContent = alert.color === "red"
      ? `${who} called red ${fmtWhen(alert.at)}. Please stop and check in with them gently.${needs}${note}`
      : `${who} checked in yellow ${fmtWhen(alert.at)}: time to slow down and check in.${needs}${note}`;
  }

  function taskRow(t, done) {
    const label = C.repeatLabel(t.repeat);
    const dueMs = C.toMillis(t.due);
    const earlier = !done && Number.isFinite(dueMs) && dueMs < Date.now();
    const me = state.deviceId;
    let lead = `<input class="task-check" type="checkbox" id="chk-${esc(t.id)}" data-id="${esc(t.id)}" ${done ? "checked" : ""} aria-label="${done ? "Mark not done" : "Mark complete"}: ${esc(t.title)}">`;
    let proofMeta = "", proofActions = "";
    if (done && C.needsProof(t)) {
      const sub = C.latestSubmission(state, t.id);
      if (sub && sub.status === "approved" && (sub.photos.length || sub.audio)) proofActions = `<button class="task-action" data-review="${esc(sub.id)}" aria-label="See what was handed in for ${esc(t.title)}">📸</button>`;
    }
    if (!done && C.needsProof(t)) {
      const sub = C.latestSubmission(state, t.id);
      const pending = sub && sub.status === "pending" ? sub : null;
      const mayHandIn = C.canHandIn(state, t, me) && !C.canSkipProof(state, me);
      proofMeta = `<span class="chip-proof">📸 ${esc(C.proofLabel(t.proof))}</span> `;
      if (pending) {
        const reviewer = C.proofReviewer(state, pending);
        proofMeta += `<span class="chip-wait">⏳ ${reviewer === me ? "Handed in: check it" : `Waiting for ${esc(memberName(reviewer))}`}</span> `;
        if (C.canReviewProof(state, pending, me)) proofActions = `<button class="task-action accent" data-review="${esc(pending.id)}" aria-label="Check the proof for ${esc(t.title)}">Check</button>`;
        else if (pending.by === me) proofActions = `<button class="task-action" data-withdraw="${esc(pending.id)}" aria-label="Take back what you handed in for ${esc(t.title)}">Take back</button>`;
        if (!C.canSkipProof(state, me)) lead = `<span class="task-lock" aria-hidden="true">⏳</span>`;
      } else {
        if (sub && sub.status === "returned") proofMeta += `<span class="chip-back">↩️ Sent back${sub.reply ? `: ${esc(sub.reply)}` : ""}</span> `;
        if (mayHandIn) lead = `<button class="task-proof-btn" data-handin="${esc(t.id)}" aria-label="Hand in proof: ${esc(t.title)}">📸</button>`;
      }
    }
    const titleEl = lead.startsWith("<input") ? `<label class="task-title" for="chk-${esc(t.id)}">` : `<span class="task-title"${lead.includes("data-handin") ? ` data-handin="${esc(t.id)}"` : ""}>`;
    return `<article class="task ${done ? "done" : ""}">
      ${lead}
      <div class="task-main">
        ${titleEl}${esc(t.title)}${label ? `<span class="task-repeat">${esc(label)}</span>` : ""}${titleEl.startsWith("<label") ? "</label>" : "</span>"}
        <div class="task-meta">${proofMeta}${earlier ? `<span class="chip-soft">Earlier</span> ` : ""}${esc(fmtDue(t.due))}${t.note ? " · " + esc(t.note) : ""}</div>
      </div>
      <span class="points">+${t.points} pts</span>
      ${canManage() || proofActions ? `<div class="task-actions">
        ${proofActions}
        ${canManage() ? `<button class="task-action" data-edit="${esc(t.id)}" aria-label="Edit ${esc(t.title)}">Edit</button>
        <button class="task-action delete" data-delete="${esc(t.id)}" aria-label="Delete ${esc(t.title)}">×</button>` : ""}
      </div>` : ""}
    </article>`;
  }

  /** Hand-ins waiting for this person to check, as cards above the task list. */
  function renderProofPanel() {
    const list = C.proofToReview(state, state.deviceId);
    $("#proof-panel").hidden = !list.length;
    if (!list.length) return;
    $("#proof-panel-title").textContent = `📸 Handed in (${list.length})`;
    $("#proof-list").innerHTML = list.map((x) => {
      const parts = [];
      if (x.photos.length) parts.push(x.photos.length === 1 ? "1 photo" : `${x.photos.length} photos`);
      if (x.audio) parts.push("a recording");
      return `<article class="agreement proof pending">
        <div><strong>${esc(x.title)}</strong></div>
        <p class="agreement-details">${esc(memberName(x.by))} handed in ${esc(parts.join(" and ") || "their proof")} ${esc(fmtWhen(x.at))}${x.note ? `: “${esc(x.note)}”` : ""}</p>
        <div class="task-actions"><button class="task-action accent" data-review="${esc(x.id)}">📸 Check it</button></div>
      </article>`;
    }).join("");
  }

  function missedRow(t, folded) {
    const e = folded.failed.get(t.id);
    const pts = e && e.points ? `−${Math.abs(e.points)} pts` : "0 pts";
    return `<article class="task missed">
      <span class="task-lock" aria-hidden="true">⏰</span>
      <div class="task-main">
        <span class="task-title">${esc(t.title)}</span>
        <div class="task-meta"><span class="chip-soft">Missed</span> was ${esc(fmtDue(t.due))}</div>
      </div>
      <span class="points minus">${pts}</span>
      ${C.canForgive(state, state.deviceId) ? `<div class="task-actions"><button class="task-action" data-forgive="${esc(t.id)}" aria-label="Forgive ${esc(t.title)}">Forgive</button></div>` : ""}
    </article>`;
  }

  function renderTasks() {
    renderProofPanel();
    const { open, done, missed, folded } = C.visibleTasks(state);
    const r = R();
    $("#add-task-open").hidden = !canManage();
    $("#tasks-eyebrow").textContent = iAmOwner() ? `OVERSEEING ${personName(r.pup).toUpperCase()}` : iAmPup() ? `FROM ${personName(r.owner).toUpperCase()}` : "YOUR ROUTINE";
    $("#tasks-title").textContent = iAmOwner() ? `${personName(r.pup)}'s tasks` : iAmPup() ? "Your tasks" : "Open tasks";
    $("#tasks-foot").textContent = iAmPup() ? `Tasks come from your ${ownerWord().toLowerCase()}. Ask for changes with a request. You can always pause or call red.`
      : iAmOwner() ? `Tasks are agreements, not punishments. ${personName(r.pup)} can always pause, call red, or ask for a change.`
      : "Tasks are reminders and agreements, not punishments. Either person can pause, reschedule or remove an item at any time.";
    $("#task-list").innerHTML = open.length ? open.map((t) => taskRow(t, false)).join("")
      : `<div class="empty">🐾 ${iAmPup() ? "No open tasks right now. Good pup!" : "No open tasks. Add a small goal when you're ready."}</div>`;
    $("#missed-section").hidden = !missed.length;
    $("#missed-total").textContent = `(${missed.length})`;
    $("#missed-list").innerHTML = missed.slice(0, 30).map((t) => missedRow(t, folded)).join("");
    const ma = C.missedAgreement(state, Date.now());
    if (ma && (iAmPup() || iAmOwner() || R().mode === "solo")) {
      $("#tasks-foot").textContent = `Agreed: a task not done a minute after it's due is missed and locked${ma.points ? `, and costs ${ma.points} pts` : ""}. Never while paused or after a yellow or red check-in. ${C.canForgive(state, state.deviceId) ? "You can forgive a missed task." : `Only your ${ownerWord().toLowerCase()} can forgive one.`}`;
    }
    $("#done-total").textContent = `(${done.length})`;
    $("#done-list").innerHTML = done.slice(0, 30).map((t) => taskRow(t, true)).join("") || `<div class="empty small">Completed tasks show up here.</div>`;
  }

  const REQ_ICON = { reward: "🎁", permission: "🙋", task: "📝", attention: "💞" };
  const REQ_STATUS = { pending: "⏳ Waiting", approved: "✅ Approved", declined: "Declined", withdrawn: "Withdrawn" };
  function canSendRequest() { return !!state.partner && !iAmOwner(); }
  function requestCard(q) {
    const me = state.deviceId, toMe = q.to === me;
    const buttons = [];
    if (toMe && q.status === "pending") {
      buttons.push(`<button class="primary small" data-request="${esc(q.id)}" data-act="approve">${q.kind === "task" ? "Add as task" : "Approve"}</button>`);
      buttons.push(`<button class="task-action" data-request="${esc(q.id)}" data-act="decline">Decline</button>`);
    }
    if (!toMe && q.status === "pending") buttons.push(`<button class="task-action" data-request="${esc(q.id)}" data-act="withdraw">Withdraw</button>`);
    const head = toMe ? `From ${esc(personName(q.by))}` : `To ${esc(personName(q.to))}`;
    return `<article class="agreement request ${q.status}">
      <h4><span aria-hidden="true">${REQ_ICON[q.kind]}</span> ${esc(C.requestLabel(q))}</h4>
      ${q.kind === "reward" && q.text ? `<p class="agreement-details">${esc(q.text)}</p>` : ""}
      ${q.reply ? `<p class="agreement-details">Reply: “${esc(q.reply)}”</p>` : ""}
      <p class="task-meta">${head} · ${esc(fmtWhen(q.at))}${q.kind === "reward" ? ` · ${q.cost} pts` : ""} · ${esc(REQ_STATUS[q.status])}</p>
      ${buttons.length ? `<div class="task-actions">${buttons.join("")}</div>` : ""}
    </article>`;
  }
  function renderRequests() {
    const panel = $("#request-panel");
    const now = Date.now();
    const list = (state.requests || []).filter((q) => !q.deleted && (q.to === state.deviceId || q.by === state.deviceId));
    const open = list.filter((q) => q.status === "pending").sort((a, b) => a.at - b.at);
    const recent = list.filter((q) => q.status !== "pending" && now - q.updatedAt < 7 * 86400000).sort((a, b) => b.updatedAt - a.updatedAt).slice(0, 6);
    panel.hidden = !state.partner;
    if (panel.hidden) return;
    $("#request-open").hidden = !canSendRequest();
    $("#request-open").textContent = iAmPup() ? `🙋 Ask ${personName(R().owner)}` : "🙋 Ask";
    $("#request-title").textContent = iAmOwner() ? `Requests from ${personName(R().pup)}` : "Requests";
    const shown = open.concat(recent);
    $("#request-list").innerHTML = shown.length ? shown.map(requestCard).join("")
      : `<p class="muted tiny">${iAmOwner() ? "Nothing to answer right now." : "Ask for a reward, permission, attention or a change to your tasks."}</p>`;
  }

  function renderRewards(sum) {
    const r0 = R();
    $("#add-reward-open").hidden = !canManage();
    $("#balance-line").innerHTML = iAmOwner() ? `${esc(personName(r0.pup))} has <strong id="reward-balance">${sum.balance}</strong> points. Rewards are spent when you approve a request.`
      : iAmPup() ? `You have <strong id="reward-balance">${sum.balance}</strong> points. Ask ${esc(personName(r0.owner))} for a reward when you're ready.`
      : `You have <strong id="reward-balance">${sum.balance}</strong> points to spend.`;
    const rewards = state.rewards.filter((r) => !r.deleted).sort((a, b) => a.cost - b.cost);
    $("#reward-grid").innerHTML = rewards.length ? rewards.map((r) => {
      const short = r.cost - sum.balance;
      const action = iAmOwner() ? ""
        : iAmPup() ? `<button class="${short > 0 ? "secondary" : "primary"} small" data-ask-reward="${esc(r.id)}" ${short > 0 ? "disabled" : ""} aria-label="Ask for ${esc(r.title)} (${r.cost} points)">${short > 0 ? `${short} to go` : "Ask for it"}</button>`
        : `<button class="${short > 0 ? "secondary" : "primary"} small" data-redeem="${esc(r.id)}" ${short > 0 ? "disabled" : ""} aria-label="Redeem ${esc(r.title)} for ${r.cost} points">${short > 0 ? `${short} to go` : "Redeem"}</button>`;
      return `<article class="reward-card">
        <div class="reward-top"><div class="reward-emoji" aria-hidden="true">${esc(r.emoji)}</div>${canManage() ? `<button class="task-action" data-edit-reward="${esc(r.id)}" aria-label="Edit ${esc(r.title)}">Edit</button>` : ""}</div>
        <h3>${esc(r.title)}</h3><p>${esc(r.description)}</p>
        <div class="reward-foot"><span class="tag">${r.cost} points</span>${action}</div>
      </article>`;
    }).join("") : `<div class="empty">No rewards yet.${canManage() ? " Add one you both agree on." : ""}</div>`;
    const person = C.pointsPerson(state);
    const redeemed = state.ledger.filter((e) => e.type === "redeem" && C.forOf(e) === person).sort((a, b) => b.at - a.at).slice(0, 20);
    $("#redeem-history").innerHTML = redeemed.length
      ? redeemed.map((e) => `<li><span>🎁 ${esc(e.title)}</span><span class="muted">${-e.points} pts · ${e.for && e.for !== e.by ? "approved by " : ""}${esc(memberName(e.by))} · ${esc(fmtWhen(e.at))}</span></li>`).join("")
      : `<li class="muted">Nothing redeemed yet.</li>`;
  }

  const ACTIVITY_VERBS = {
    "task-added": "added", "task-missed": "missed", "task-forgiven": "forgave the missed task", "task-edited": "updated", "task-deleted": "removed", "task-completed": "completed",
    "task-reopened": "reopened", "reward-added": "added the reward", "reward-edited": "updated the reward",
    "reward-deleted": "removed the reward", "reward-redeemed": "enjoyed", "paused": "paused participation",
    "resumed": "resumed participation", "clicked": "clicked", "self-click": "clicked themselves", "paired": "paired with", "unpaired": "unlinked from",
    "checkin": "checked in", "praise": "sent a kind note", "agreement-added": "added the agreement",
    "agreement-edited": "changed the agreement", "agreement-agreed": "agreed to", "agreement-withdrawn": "withdrew from",
    "agreement-acknowledged": "acknowledged", "agreement-deleted": "removed the agreement",
    "consequence-given": "gave the consequence", "consequence-accepted": "accepted the consequence",
    "consequence-declined": "declined the consequence", "consequence-done": "finished the consequence",
    "consequence-cancelled": "let go of the consequence",
    "request-sent": "asked for", "request-approved": "approved", "request-declined": "declined",
    "request-withdrawn": "withdrew the request", "points-deducted": "deducted",
    "proof-sent": "handed in", "proof-approved": "approved the proof for", "proof-returned": "sent back"
  };

  function renderProgress(sum) {
    $("#progress-title").textContent = iAmOwner() ? `${personName(R().pup)}'s progress` : "Progress snapshot";
    $("#stat-done").textContent = sum.completedTotal;
    $("#stat-points").textContent = sum.balance;
    $("#stat-open").textContent = sum.open;
    $("#stat-streak").textContent = sum.streak.current;
    $("#stat-best").textContent = sum.streak.best ? `Best: ${sum.streak.best}` : "";
    const max = Math.max(1, ...sum.week.days.map((d) => d.count));
    $("#week-chart").innerHTML = sum.week.days.map((d) => {
      const label = d.date.toLocaleDateString([], { weekday: "short" });
      return `<div class="bar-col" title="${d.count} on ${esc(label)}"><span class="bar-count">${d.count || ""}</span><div class="bar" style="height:${Math.round((d.count / max) * 100)}%"></div><span class="bar-label">${esc(label)}</span></div>`;
    }).join("");
    $("#week-chart").setAttribute("aria-label", "Tasks completed per day: " + sum.week.days.map((d) => `${d.date.toLocaleDateString([], { weekday: "long" })} ${d.count}`).join(", "));
    $("#week-compare").textContent = `${sum.week.count} completed and ${sum.week.points} points in the last 7 days (the week before: ${sum.lastWeek.count}).`;
    $("#month-summary").textContent = `This month so far: ${sum.month.count} completed, ${sum.month.points} points.`;
    $("#badge-grid").innerHTML = C.badges(state, Date.now(), C.pointsPerson(state)).map((b) =>
      `<div class="badge ${b.earned ? "earned" : ""}" aria-label="${esc(b.name)}: ${b.earned ? "earned" : "not yet"}. ${esc(b.hint)}"><span aria-hidden="true">${b.emoji}</span><strong>${esc(b.name)}</strong><small>${esc(b.hint)}</small></div>`).join("");
    const acts = state.activity.slice(-30).reverse();
    $("#activity-list").innerHTML = acts.length ? acts.map((a) =>
      `<li><span><strong>${esc(memberName(a.by))}</strong> ${esc(ACTIVITY_VERBS[a.type] || a.type)} ${a.text ? `“${esc(a.text)}”` : ""}</span><span class="muted">${esc(fmtWhen(a.at))}</span></li>`).join("")
      : `<li class="muted">Activity shows up here.</li>`;
  }

  function renderAll() {
    const sum = C.summary(state, Date.now());
    renderHeader(sum); renderRequests(); renderTasks(); renderRewards(sum); renderConnect(); renderAgreements(); renderProgress(sum); renderTogether();
  }

  // ------------------------------------------------------------ tabs (WAI-ARIA tabs pattern)

  // Bottom bar: Tasks, Rewards, Check-in, Agreements, and More (Progress, Profile, Settings).
  const MORE_TABS = { history: ["📊", "Progress"], profile: ["🐾", "Profile"], settings: ["⚙️", "Settings"] };
  let currentTab = "tasks";
  function selectTab(id, focus, scroll) {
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
    if (focus) { const b = $(`[data-tab="${id}"]`); if (b && !b.closest("[hidden]")) b.focus(); else $("#tab-more").focus(); }
    // The sections sit below the home card: bring the chosen one into view (Tasks shows the home card too).
    if (scroll) { if (id === "tasks") window.scrollTo(0, 0); else $("#" + id).scrollIntoView({ block: "start" }); }
    if (id === "settings") refreshSyncStatus();
  }
  function openMore() { $("#more-menu").hidden = false; $("#tab-more").setAttribute("aria-expanded", "true"); const f = $("#more-menu .more-item"); if (f) f.focus(); }
  function closeMore() { $("#more-menu").hidden = true; $("#tab-more").setAttribute("aria-expanded", "false"); }
  $("#bottom-nav").addEventListener("click", (e) => {
    if (e.target.closest("#tab-more")) { if ($("#more-menu").hidden) openMore(); else closeMore(); return; }
    const t = e.target.closest("[data-tab]"); if (t) selectTab(t.dataset.tab, false, true);
  });
  $("#more-menu").addEventListener("click", (e) => { const t = e.target.closest("[data-tab]"); if (t) selectTab(t.dataset.tab, false, true); });
  document.addEventListener("click", (e) => { if (!$("#more-menu").hidden && !e.target.closest("#more-menu, #tab-more")) closeMore(); });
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

  function openTaskDialog(task) {
    editingTaskId = task ? task.id : null;
    const form = $("#task-form"); clearErrors(form);
    $("#task-dialog-title").textContent = task ? "Edit task" : "Add a task";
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
    $("#task-proof-photos").value = String(task && task.proof ? task.proof.photos : 0);
    $("#task-proof-voice").checked = !!(task && task.proof && task.proof.voice);
    const r = R();
    $("#task-proof-hint").textContent = r.mode === "owner-pup" ? `${personName(r.pup)} hands these in from the app; the task counts (and earns its points) once you approve them. You can also send it back.`
      : r.mode === "equal" ? "Whoever does it hands these in, and the other person checks them before it counts."
      : "You'll add these when you finish the task. They stay on this phone.";
    syncRepeatFields();
    openDialog($("#task-dialog"));
    $("#task-title").focus();
  }

  $("#add-task-open").addEventListener("click", () => openTaskDialog(null));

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
    const input = { title: $("#task-title").value, due: $("#task-due").value, points: $("#task-points").value, note: $("#task-note").value, repeat, proof };
    const res = editingTaskId ? C.updateTask(state, editingTaskId, input, ctx()) : C.addTask(state, input, ctx());
    if (!res.ok) {
      showErrors(res.errors, { title: ["#task-title", "#err-title"], due: ["#task-due", "#err-due"], until: ["#task-until", "#err-until"], repeat: ["#task-repeat", "#err-until"], _: ["#task-title", "#err-title"] });
      return;
    }
    if (!editingTaskId && taskFromRequestId) { C.answerRequest(state, taskFromRequestId, true, {}, ctx()); }
    toast(editingTaskId ? "Task updated" : taskFromRequestId ? "Added from the request 🐾" : "New task added 🐾");
    editingTaskId = null; taskFromRequestId = null;
    $("#task-dialog").close();
    save(); renderAll();
  });

  document.addEventListener("click", async (e) => {
    const hi = e.target.closest("[data-handin]");
    if (hi) { openHandIn(hi.dataset.handin); return; }
    const rv = e.target.closest("[data-review]");
    if (rv) { openReview(rv.dataset.review); return; }
    const wd = e.target.closest("[data-withdraw]");
    if (wd) {
      if (!await ask("Take it back?", "What you handed in won't be checked. You can hand it in again.", "Take back")) return;
      if (C.withdrawProof(state, wd.dataset.withdraw, ctx()).ok) { save(); renderAll(); toast("Taken back. Hand it in again when you're ready."); }
      return;
    }
    const edit = e.target.closest("[data-edit]");
    if (edit) { const t = state.tasks.find((x) => x.id === edit.dataset.edit && !x.deleted); if (t) openTaskDialog(t); return; }
    const fg = e.target.closest("[data-forgive]");
    if (fg) {
      const t = state.tasks.find((x) => x.id === fg.dataset.forgive);
      const f = C.foldLedger(state.ledger).failed.get(fg.dataset.forgive);
      if (!t || !f) return;
      const pts = Math.abs(f.points);
      if (!await ask(`Forgive "${t.title}"?`, `${pts ? `The ${pts} points go back and ` : ""}the task opens again so it can still be done. It won't count as missed again.`, "Forgive")) return;
      const r = C.forgiveMiss(state, t.id, ctx());
      if (r.ok) { save(); renderAll(); toast(`Forgiven${pts ? `: +${pts} pts back` : ""} 💞`); } else toast(r.reason);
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
      if (!await ask("Mark done without proof?", `This task asks for ${C.proofLabel(t.proof)}. Mark it done anyway (say you saw it yourself)?`, "Mark done")) { e.target.checked = false; return; }
    }
    if (e.target.checked) {
      const r = C.completeTask(state, id, ctx());
      if (r.ok) { playSound(); toast(r.next ? `Good job! +${r.points} pts · next one is ready 🐾` : `Good job! +${r.points} pts 🐾`); }
      else if (r.reason === "missed") toast("That task was missed, so it's locked.");
      else if (r.reason === "proof") { openHandIn(id); }
    } else {
      const r = C.reopenTask(state, id, ctx());
      if (r.ok) toast("Task reopened");
    }
    save(); renderAll();
  });

  // ------------------------------------------------------------ proof: hand in, check

  const MAX_REC_MS = 180000;
  let draft = null;          // { taskId, photos: [ids], audio: id, submitted }
  let recording = null;      // { started, timer } while the microphone is on
  let reviewingId = null;
  let mediaFetch = { busy: false, failedAt: 0, failed: false };

  function mediaUrl(id) { return String(callNative("mediaUrl", id) || ""); }

  function openHandIn(taskId) {
    const t = state.tasks.find((x) => x.id === taskId && !x.deleted);
    if (!t || !C.needsProof(t)) return;
    if (!C.canHandIn(state, t, state.deviceId)) { toast(`Only ${personName(t.assignee || R().pup)} hands this in.`); return; }
    if (C.pendingSubmission(state, taskId)) { toast("This is already waiting to be checked."); return; }
    const f = C.foldLedger(state.ledger);
    if (f.failed.has(taskId)) { toast("That task was missed, so it's locked."); return; }
    if (!draft || draft.taskId !== taskId) { discardDraft(); draft = { taskId, photos: [], audio: "", submitted: false }; }
    $("#handin-title").textContent = t.title;
    $("#handin-needs").textContent = `To hand in: ${C.proofLabel(t.proof)}.` + (R().mode === "solo" ? " Handing it in completes the task." : ` ${memberName(C.proofReviewer(state, { by: state.deviceId }))} checks it, then it counts.`);
    const last = C.latestSubmission(state, taskId);
    const back = last && last.status === "returned";
    $("#handin-returned").hidden = !back;
    if (back) $("#handin-returned").textContent = `↩️ Sent back by ${memberName(last.reviewedBy)}${last.reply ? `: “${last.reply}”` : "."}`;
    $("#handin-note").value = "";
    $("#err-handin").textContent = "";
    renderHandIn();
    openDialog($("#handin-dialog"));
  }

  function renderHandIn() {
    if (!draft) return;
    const t = state.tasks.find((x) => x.id === draft.taskId);
    if (!t) return;
    const need = t.proof || { photos: 0, voice: false };
    $("#handin-nonative").hidden = !!native;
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
    const ready = draft.photos.length >= need.photos && (!need.voice || !!draft.audio) && !recording;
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
  $("#handin-gallery").addEventListener("click", () => callNative("takeProofPhoto", "gallery"));
  $("#handin-dialog").addEventListener("click", (e) => {
    const drop = e.target.closest("[data-drop-photo]");
    if (drop && draft) {
      draft.photos = draft.photos.filter((x) => x !== drop.dataset.dropPhoto);
      callNative("deleteMedia", JSON.stringify([drop.dataset.dropPhoto]));
      renderHandIn(); return;
    }
    if (e.target.closest("#rec-start")) { callNative("startRecording"); return; }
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
    const res = C.submitProof(state, draft.taskId, { photos: draft.photos, audio: draft.audio, note: $("#handin-note").value }, ctx());
    if (!res.ok) { $("#err-handin").textContent = res.errors[0].message; return; }
    draft.submitted = true;
    $("#handin-dialog").close();
    save(); renderAll();
    if (res.completed) { playSound(); toast(`Good job! +${res.points} pts 🐾`); }
    else toast(`📸 Handed in! ${memberName(C.proofReviewer(state, res.submission))} will check it.`);
  });

  function onProofPhoto(data) {
    if (!data.ok) { if (data.error) toast(String(data.error).slice(0, 120)); return; }
    const id = String(data.id || "");
    if (!draft || draft.photos.length >= C.LIMITS.proofPhotosMax) { callNative("deleteMedia", JSON.stringify([id])); return; }
    draft.photos.push(id);
    renderHandIn();
  }

  function onRecording(data) {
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
    stopRecordingUi();
    if (!data.ok) { if (data.error) toast(String(data.error)); renderHandIn(); return; }
    const id = String(data.id || "");
    if (!draft) { callNative("deleteMedia", JSON.stringify([id])); return; }
    if (draft.audio) callNative("deleteMedia", JSON.stringify([draft.audio]));
    draft.audio = id;
    renderHandIn();
  }

  function openReview(subId) {
    const x = (state.submissions || []).find((s) => s.id === subId && !s.deleted);
    if (!x) return;
    reviewingId = subId;
    $("#review-reply").value = "";
    renderReview();
    openDialog($("#review-dialog"));
    fetchProofMedia(true, C.proofMediaIds([x]));
  }

  function renderReview() {
    const x = (state.submissions || []).find((s) => s.id === reviewingId);
    if (!x) return;
    const t = state.tasks.find((k) => k.id === x.taskId);
    $("#review-title").textContent = x.title;
    $("#review-meta").textContent = `Handed in by ${memberName(x.by)} ${fmtWhen(x.at)}${t ? ` · +${t.points} pts when approved` : ""}`;
    $("#review-note").hidden = !x.note;
    $("#review-note").textContent = x.note ? `“${x.note}”` : "";
    const missing = [];
    $("#review-photos").innerHTML = x.photos.map((id, i) => {
      const url = mediaUrl(id);
      if (!url) { missing.push(id); return `<div class="proof-missing">Photo ${i + 1}<br>not here yet</div>`; }
      return `<button type="button" class="proof-thumb" data-view-photo="${esc(id)}" aria-label="View photo ${i + 1} full size"><img src="${esc(url)}" alt="Photo ${i + 1}"></button>`;
    }).join("");
    if (x.audio) {
      const url = mediaUrl(x.audio);
      if (!url) missing.push(x.audio);
      $("#review-audio").innerHTML = url ? `<audio controls preload="metadata" src="${esc(url)}" aria-label="Their recording"></audio>` : `<div class="proof-missing" style="aspect-ratio:auto;padding:14px">🎙️ Recording not here yet</div>`;
    } else $("#review-audio").innerHTML = "";
    const canAnswer = x.status === "pending" && C.canReviewProof(state, x, state.deviceId);
    $("#review-answer").hidden = !canAnswer;
    let status = "";
    if (missing.length) {
      status = mediaFetch.busy ? `Getting it from ${memberName(x.by)}'s phone…`
        : mediaFetch.failed ? `Couldn't reach ${memberName(x.by)}'s phone. Both phones need to be on the same Wi-Fi with the app open (or Live notifications on). It'll try again.`
        : `Getting it from ${memberName(x.by)}'s phone…`;
    }
    if (!canAnswer) {
      const label = x.status === "approved" ? "✅ Approved" : x.status === "returned" ? "↩️ Sent back" : x.status === "withdrawn" ? "Taken back" : "";
      status = [label + (x.reply ? `: “${x.reply}”` : ""), status].filter(Boolean).join(" · ");
    }
    $("#review-status").textContent = status;
    $("#review-approve").textContent = t ? `✅ Approve (+${t.points} pts)` : "✅ Approve";
  }

  /** Get the photos/recordings of hand-ins waiting for this person from the partner's phone. */
  function fetchProofMedia(force, extra) {
    if (!native || !state.partner || mediaFetch.busy) return;
    if (!force && mediaFetch.failed && Date.now() - mediaFetch.failedAt < 60000) return;
    const ids = C.proofMediaIds(C.proofToReview(state, state.deviceId)).concat(extra || []);
    if (!ids.length) return;
    const missing = nativeJson("missingMedia", JSON.stringify(ids)) || [];
    if (!missing.length) return;
    if (callNative("fetchMedia", JSON.stringify(missing))) mediaFetch.busy = true;
    else { mediaFetch.failed = true; mediaFetch.failedAt = Date.now(); }
    if (reviewingId) renderReview();
  }

  function reviewMediaIds() {
    const x = (state.submissions || []).find((s) => s.id === reviewingId);
    return x ? C.proofMediaIds([x]) : [];
  }

  function onMediaReady(data) {
    mediaFetch.busy = false;
    mediaFetch.failed = !data.ok || (Array.isArray(data.missing) && data.missing.length > 0);
    if (mediaFetch.failed) mediaFetch.failedAt = Date.now();
    if (reviewingId && $("#review-dialog").open) {
      renderReview();
      // Still looking at it: try again in a little while (the partner may just be opening the app).
      if (mediaFetch.failed) setTimeout(() => { if (reviewingId && $("#review-dialog").open) fetchProofMedia(true, reviewMediaIds()); }, 15000);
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

  /** Let go of proof files nothing needs any more (kept 30 days after they were checked). */
  function pruneProofMedia() {
    if (!native) return;
    const keep = C.proofKeepIds(state, Date.now()).concat(draft ? draft.photos.concat(draft.audio ? [draft.audio] : []) : []);
    callNative("pruneMedia", JSON.stringify(keep));
  }

  // ------------------------------------------------------------ rewards

  const REWARD_EMOJI = ["🎁", "🦴", "🎀", "🐾", "🍦", "🍪", "🎬", "🎮", "🛁", "🌙", "🍕", "☕", "🌳", "🎵", "📚", "🧸"];
  $("#reward-emoji").innerHTML = REWARD_EMOJI.map((x) => `<option value="${x}">${x}</option>`).join("");
  let editingRewardId = null;

  function openRewardDialog(r) {
    editingRewardId = r ? r.id : null;
    clearErrors($("#reward-form"));
    $("#reward-dialog-title").textContent = r ? "Edit reward" : "Add a reward";
    $("#save-reward").textContent = r ? "Save changes" : "Add reward";
    $("#reward-title").value = r ? r.title : "";
    $("#reward-emoji").value = r && REWARD_EMOJI.includes(r.emoji) ? r.emoji : "🎁";
    $("#reward-cost").value = r ? r.cost : 20;
    $("#reward-desc").value = r ? r.description : "";
    $("#reward-delete").hidden = !r;
    openDialog($("#reward-dialog"));
    $("#reward-title").focus();
  }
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
    if (!await ask(`Redeem "${r.title}"?`, `This uses ${r.cost} of your points.`, "Redeem")) return;
    const res = C.redeemReward(state, r.id, ctx());
    if (res.ok) { playSound("chime"); toast(`Enjoy your treat! ${r.emoji}`); save(); renderAll(); }
    else toast(res.reason === "insufficient" ? `${res.needed} more points to go` : "Reward not found");
  });

  // ------------------------------------------------------------ connect: check-ins and kind notes

  const COLOR_LABEL = { green: "Green", yellow: "Yellow", red: "Red" };
  const NEED_LABEL = { attention: "Attention", reassurance: "Reassurance", space: "Space", rest: "Rest", structure: "Structure", play: "Play", aftercare: "Aftercare", talk: "To talk" };
  const MOODS = [["0", "–", "No mood"], ["1", "😞", "Very low"], ["2", "😕", "Low"], ["3", "😐", "Okay"], ["4", "🙂", "Good"], ["5", "😄", "Great"]];
  $("#mood-picker").innerHTML = MOODS.map(([v, e, l]) => `<label class="avatar-option"><input type="radio" name="mood" value="${v}" aria-label="${l}"><span>${e}</span></label>`).join("");
  $("#needs-picker").innerHTML = C.NEEDS.map((n) => `<label class="chip-check"><input type="checkbox" value="${n}"><span>${NEED_LABEL[n]}</span></label>`).join("");
  $("#note-emoji").innerHTML = C.NOTE_EMOJI.map((x) => `<option value="${x}">${x}</option>`).join("");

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

  function renderConnect() {
    const now = Date.now();
    $("#note-points-box").hidden = iAmPup();
    // Shown to everyone who may click (greyed out with the reason until they can); pups in owner/pup mode can't.
    const clickWhy = state.partner ? C.canClick(state) : pairFirstForClicks();
    $("#note-click-box").hidden = R().mode === "owner-pup" && !iAmOwner();
    $("#note-click").disabled = !!clickWhy;
    if (clickWhy) $("#note-click").checked = false;
    $("#note-click-why").textContent = clickWhy || "";
    $("#note-click-why").hidden = !clickWhy;
    const people = [state.deviceId].concat(state.partner ? [state.partner.deviceId] : []);
    $("#checkin-people").innerHTML = people.map((id) => {
      const last = C.latestCheckin(state, id);
      const days = C.checkinHistory(state, id, now, 14);
      const strip = days.map((d) => `<span class="day-dot ${d.color || "none"}" title="${esc(d.date.toLocaleDateString([], { month: "short", day: "numeric" }))}: ${d.color ? COLOR_LABEL[d.color] : "no check-in"}"></span>`).join("");
      const summary = days.map((d) => `${d.date.toLocaleDateString([], { weekday: "short" })} ${d.color || "none"}`).join(", ");
      return `<article class="person">
        <h4>${miniAvatar(id)}${esc(personName(id))}${id === state.deviceId ? " (you)" : ""}</h4>
        <p class="person-last">${last ? `${checkinLine(last)} <span class="muted tiny">${esc(fmtWhen(last.at))}</span>` : `<span class="muted">No check-ins yet.</span>`}</p>
        <div class="day-strip" role="img" aria-label="Last 14 days: ${esc(summary)}">${strip}</div>
      </article>`;
    }).join("");
    const recent = state.checkins.filter((c) => !c.deleted).sort((a, b) => b.at - a.at).slice(0, 20);
    $("#checkin-list").innerHTML = recent.length ? recent.map((c) => `<li><span>${esc(personName(c.by))}: ${checkinLine(c)}</span><span class="muted">${esc(fmtWhen(c.at))}${c.by === state.deviceId ? ` <button class="task-action delete" data-delete-checkin="${esc(c.id)}" aria-label="Remove this check-in">×</button>` : ""}</span></li>`).join("")
      : `<li class="muted">Check-ins show up here.</li>`;
    const notes = state.notes.filter((n) => !n.deleted).sort((a, b) => b.at - a.at).slice(0, 30);
    $("#note-list").innerHTML = notes.length ? notes.map((n) => `<li><span>${n.clicks ? `<span class="click-chip">🔔${n.clicks > 1 ? ` ×${n.clicks}` : ""}</span>` : `<span aria-hidden="true">${esc(n.emoji)}</span>`} ${n.clicks && !n.text ? "Click!" : esc(n.text)}<br><small class="muted">From ${esc(personName(n.by))}${n.points ? ` · +${n.points} pts` : ""}</small></span><span class="muted">${esc(fmtWhen(n.at))}${n.by === state.deviceId ? ` <button class="task-action delete" data-delete-note="${esc(n.id)}" aria-label="Remove this note">×</button>` : ""}</span></li>`).join("")
      : `<li class="muted">No notes yet. A little praise goes a long way.</li>`;
  }

  function afterCheckin(res) {
    save(); renderAll(); fillSettingsForm();
    if (state.partner && syncStatus.paired) startSync(true);
    if (res.checkin.color === "red") toast((res.paused ? "Red: everything is paused for you." : "Red noted. You're already paused.") + (res.setAside ? " Open consequences are set aside." : "") + " Take the time you need 🌙");
    else toast(res.checkin.private ? "Check-in saved privately" : "Thanks for checking in 🐾");
  }

  document.addEventListener("click", (e) => {
    const q = e.target.closest("[data-quick]");
    if (!q) return;
    const color = q.dataset.quick;
    if (color === "red") {
      // A stop signal must never be more than one tap away: no dialog, no questions.
      const res = C.addCheckin(state, { color: "red" }, ctx());
      if (res.ok) afterCheckin(res);
      return;
    }
    resetCheckinForm(color);
    selectTab("connect");
    $("#checkin-form").scrollIntoView({ block: "start" });
    $("#checkin-note").focus();
  });

  $("#checkin-form").addEventListener("submit", (e) => {
    e.preventDefault();
    const color = ($("#checkin-color input:checked") || {}).value;
    const res = C.addCheckin(state, {
      color, mood: Number(($("#mood-picker input:checked") || { value: 0 }).value),
      needs: $$("#needs-picker input:checked").map((c) => c.value),
      note: $("#checkin-note").value, private: $("#checkin-private").checked
    }, ctx());
    if (!res.ok) { $("#err-checkin-color").textContent = res.errors[0].message; $("#checkin-color input").focus(); return; }
    resetCheckinForm(null);
    afterCheckin(res);
  });

  $("#note-form").addEventListener("submit", (e) => {
    e.preventDefault(); clearErrors(e.currentTarget);
    const withClick = !$("#note-click-box").hidden && !$("#note-click").disabled && $("#note-click").checked;
    const res = C.sendNote(state, { text: $("#note-text").value, emoji: $("#note-emoji").value, points: $("#note-points").value, clicks: withClick ? 1 : 0 }, ctx());
    if (!res.ok) return showErrors(res.errors, { text: ["#note-text", "#err-note-text"], points: ["#note-points", "#err-note-points"], _: ["#note-text", "#err-note-text"] });
    $("#note-text").value = ""; $("#note-points").value = "0"; $("#note-click").checked = false;
    if (withClick) { if (state.settings.sound !== "off") playSound("clicker"); syncSoon(); }
    playSound("chime"); toast(res.note.points ? `Note sent with +${res.note.points} pts ${res.note.emoji}` : `Note sent ${res.note.emoji}`);
    save(); renderAll();
  });

  document.addEventListener("click", async (e) => {
    const dc = e.target.closest("[data-delete-checkin]");
    if (dc) {
      if (await ask("Remove this check-in?", "It's removed from both phones at the next sync.", "Remove", { danger: true }) && C.deleteCheckin(state, dc.dataset.deleteCheckin, ctx()).ok) { save(); renderAll(); }
      return;
    }
    const dn = e.target.closest("[data-delete-note]");
    if (dn) {
      if (await ask("Remove this note?", "It's removed from both phones at the next sync. Any bonus points it gave are kept.", "Remove", { danger: true }) && C.deleteNote(state, dn.dataset.deleteNote, ctx()).ok) { save(); renderAll(); }
    }
  });

  $("#partner-alert-seen").addEventListener("click", () => {
    const alert = C.partnerAlert(state, Date.now());
    if (alert) storageSet("pup_alert_seen", alert.id);
    renderPartnerAlert();
  });

  // ------------------------------------------------------------ agreements

  const KIND_INFO = {
    rule: { title: "Rules and protocols", hint: "Counts only when both of you agree. Either of you can withdraw at any time." },
    missed: { title: "Missed tasks", hint: "A task that isn't done a minute after it's due is marked missed and locked, and this many points come off (0–50, never below zero). Only tasks due after you both agree count. Never while the pup is paused or after a yellow or red check-in. Either of you can withdraw at any time, and the owner can forgive a missed task." },
    selfclick: { title: "Self-click price", hint: "What one self-click costs the pup (0–50 points). The pup can then click themselves from the home screen. Both of you agree, and either can withdraw." },
    deduction: { title: "Point deductions", hint: "How many points the owner may take off at once, without asking, for a broken rule. Only works while the pup agrees, and never while either of you is paused or after a yellow or red check-in. At most 3 a day." },
    consequence: { title: "Agreed consequences", hint: "Something you both agree, in advance, can follow a broken rule. Only usable when both of you agree to it. The person receiving it can always decline." },
    limit: { title: "Hard limits", hint: "A firm no. It applies straight away, and only you can change or remove it." },
    "soft-limit": { title: "Soft limits", hint: "Only after talking it through first. Only you can change or remove it." },
    aftercare: { title: "Aftercare and care needs", hint: "What helps you feel safe and cared for. Only you can change or remove it." }
  };
  let editingAgreementId = null;

  function agreementCard(a, now) {
    const st = C.agreementStatus(state, a, now);
    const me = state.deviceId, partnerId = state.partner && state.partner.deviceId;
    const mine = a.createdBy === me;
    const who = (id) => (id === me ? "you" : memberName(id));
    let status;
    const shared = C.SHARED_KINDS.includes(a.kind);
    if (shared) {
      status = st.active ? (partnerId ? "✅ Agreed by both of you" : "✅ In effect")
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
    if (a.kind === "deduction" && st.active && iAmOwner()) buttons.push(`<button class="secondary small" data-deduct="${esc(a.id)}">Deduct</button>`);
    if (shared) {
      buttons.push(myCurrent ? `<button class="task-action" data-agree="${esc(a.id)}" data-yes="0">Withdraw</button>` : `<button class="primary small" data-agree="${esc(a.id)}" data-yes="1">Agree</button>`);
    } else if (!mine && !myCurrent) {
      buttons.push(`<button class="primary small" data-agree="${esc(a.id)}" data-yes="1">Acknowledge</button>`);
    }
    if (C.canEditAgreement(a, me)) buttons.push(`<button class="task-action" data-edit-agreement="${esc(a.id)}" aria-label="Edit ${esc(a.title)}">Edit</button>`);
    return `<article class="agreement ${st.active ? "" : "inactive"}">
      <h4>${esc(a.title)}</h4>
      ${a.details ? `<p class="agreement-details">${esc(a.details)}</p>` : ""}
      ${a.kind === "consequence" && a.points ? `<p class="task-meta">Costs ${a.points} pts when accepted</p>` : ""}
      ${a.kind === "deduction" ? `<p class="task-meta">Up to ${a.points} pts per deduction</p>` : ""}
      ${a.kind === "selfclick" ? `<p class="task-meta">${a.points ? `${a.points} pts per self-click` : "Self-clicks are free"}</p>` : ""}
      ${a.kind === "missed" ? `<p class="task-meta">${a.points ? `−${a.points} pts per missed task` : "Missed tasks lock, no points taken"}</p>` : ""}
      <p class="task-meta">${esc(status)}${st.needsReview ? ` <span class="chip-soft">Time to review</span>` : a.reviewOn ? ` · review ${esc(C.parseDateKey(a.reviewOn) ? new Date(a.reviewOn + "T00:00").toLocaleDateString([], { month: "short", day: "numeric", year: "numeric" }) : a.reviewOn)}` : ""}</p>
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
      <p class="task-meta">${head} · ${esc(fmtWhen(q.at))}${q.points ? ` · ${q.points} pts` : ""} · ${esc(Q_STATUS[q.status])}</p>
      ${talk}
      <div class="task-actions">${buttons.join("")}</div>
    </article>`;
  }

  function renderConsequences(now) {
    const list = (state.consequences || []).filter((q) => !q.deleted);
    const open = list.filter((q) => q.status === "pending" || q.status === "accepted");
    const recent = list.filter((q) => !open.includes(q) && now - q.updatedAt < 14 * 86400000);
    const shown = open.sort((a, b) => b.at - a.at).concat(recent.sort((a, b) => b.updatedAt - a.updatedAt).slice(0, 10));
    $("#consequence-panel").hidden = !shown.length;
    $("#consequence-list").innerHTML = shown.map(consequenceCard).join("");
  }

  function renderAgreements() {
    const now = Date.now();
    renderConsequences(now);
    const live = state.agreements.filter((a) => !a.deleted);
    $("#agreement-groups").innerHTML = live.length ? C.AGREEMENT_KINDS.map((k) => {
      const items = live.filter((a) => a.kind === k);
      return items.length ? `<div class="panel card"><h3>${esc(KIND_INFO[k].title)}</h3><div class="agreement-list">${items.map((a) => agreementCard(a, now)).join("")}</div></div>` : "";
    }).join("") : `<div class="empty">📜 Nothing written down yet. Some ideas: how you use green, yellow and red, a daily ritual you both enjoy, a hard limit, or what helps you feel cared for afterwards.</div>`;
  }

  function openAgreementDialog(a) {
    editingAgreementId = a ? a.id : null;
    clearErrors($("#agreement-form"));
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
    let hint = KIND_INFO[k].hint;
    if (C.SHARED_KINDS.includes(k) && editingAgreementId) hint += " Saving a change asks your partner to agree again.";
    $("#agreement-kind-hint").textContent = hint;
    $("#agreement-points-row").hidden = k !== "consequence" && k !== "deduction" && k !== "selfclick" && k !== "missed";
    $("#agreement-points-label").textContent = k === "deduction" ? "Most points one deduction can take (1–50)" : k === "selfclick" ? "Points per self-click (0–50)" : k === "missed" ? "Points a missed task costs (0–50)" : "Points it costs when accepted (0–50)";
  }
  $("#agreement-kind").addEventListener("change", syncKindHint);
  $("#add-agreement-open").addEventListener("click", () => openAgreementDialog(null));

  $("#agreement-form").addEventListener("submit", (e) => {
    e.preventDefault(); clearErrors(e.currentTarget);
    const res = C.saveAgreement(state, editingAgreementId, { kind: $("#agreement-kind").value, title: $("#agreement-title").value, details: $("#agreement-details").value, reviewOn: $("#agreement-review").value, points: $("#agreement-points").value }, ctx());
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

  function openRequestDialog(kind, rewardId) {
    const rewards = state.rewards.filter((r) => !r.deleted).sort((a, b) => a.cost - b.cost);
    $("#request-reward").innerHTML = rewards.map((r) => `<option value="${esc(r.id)}">${esc(r.emoji)} ${esc(r.title)} (${r.cost} pts)</option>`).join("");
    $("#request-kind").value = kind || "permission";
    if (rewardId) $("#request-reward").value = rewardId;
    $("#request-text").value = ""; $("#err-request").textContent = "";
    syncRequestKind();
    openDialog($("#request-dialog"));
    $("#request-text").focus();
  }
  function syncRequestKind() {
    const k = $("#request-kind").value;
    $("#request-reward-row").hidden = k !== "reward";
    $("#request-text-label").textContent = k === "reward" ? "Message (optional)" : k === "attention" ? "What would you like? (optional)" : k === "task" ? "Which task or change?" : "What would you like to do?";
    $("#request-text").placeholder = k === "permission" ? "e.g. May I stay up until 11 tonight?" : k === "task" ? "e.g. Add a short walk every morning" : k === "attention" ? "e.g. Cuddles and a movie" : "";
  }
  $("#request-kind").addEventListener("change", syncRequestKind);
  $("#request-open").addEventListener("click", () => openRequestDialog("permission"));
  $("#request-form").addEventListener("submit", (e) => {
    e.preventDefault();
    const res = C.sendRequest(state, { kind: $("#request-kind").value, rewardId: $("#request-reward").value, text: $("#request-text").value }, ctx());
    if (!res.ok) { $("#err-request").textContent = res.errors[0].message; return; }
    $("#request-dialog").close();
    save(); renderAll(); toast(`Sent to ${memberName(res.request.to)} 🙋`);
  });
  document.addEventListener("click", async (e) => {
    if (e.target.closest("#overview-requests")) { selectTab("tasks"); $("#request-panel").scrollIntoView({ block: "start" }); return; }
    const ar = e.target.closest("[data-ask-reward]");
    if (ar) { openRequestDialog("reward", ar.dataset.askReward); return; }
    const b = e.target.closest("[data-request]");
    if (!b) return;
    const q = state.requests.find((x) => x.id === b.dataset.request && !x.deleted);
    if (!q) return;
    const act = b.dataset.act;
    if (act === "withdraw") { if (C.withdrawRequest(state, q.id, ctx()).ok) { save(); renderAll(); toast("Withdrawn"); } return; }
    if (act === "approve" && q.kind === "task") {
      // Turn the suggestion into a real task: the owner checks the details first.
      openTaskDialog(null);
      taskFromRequestId = q.id;
      $("#task-title").value = q.text.slice(0, 70);
      return;
    }
    if (act === "approve" && q.kind === "reward" && !await ask(`Approve "${q.title}"?`, `This spends ${q.cost} of ${memberName(q.by)}'s points.`, "Approve")) return;
    const res = C.answerRequest(state, q.id, act === "approve", {}, ctx());
    if (!res.ok) { await ask("Couldn't approve", res.errors[0].message, "OK", { alertOnly: true }); return; }
    save(); renderAll();
    toast(act === "approve" ? (q.kind === "reward" ? `Approved. Enjoy, ${memberName(q.by)} 🎁` : "Approved 💞") : "Declined");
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
    const pup = R().pup;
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
    renderAvatarPicker(); renderLookForm();
    $("#theme-select").value = p.theme;
    $("#sound-select").value = s.sound; $("#volume-range").value = Math.round(s.volume * 100);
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
    const s = state.settings, paired = !!state.partner;
    $("#live-toggle").checked = !!s.live;
    $("#live-toggle").disabled = !paired && !s.live;
    $("#live-status").textContent = !paired ? "Pair with your partner at the top of Settings first."
      : s.live ? `On. ${state.partner.name}'s clicks and updates arrive as notifications while you're on the same Wi-Fi.` : "Off. Clicks and updates arrive when you open the app.";
    $("#live-battery").hidden = !s.live;
    $("#live-battery-hint").hidden = !s.live;
  }
  $("#live-toggle").addEventListener("change", (e) => {
    state.settings.live = e.target.checked;
    if (e.target.checked) callNative("requestNotifications");
    settingsChanged(e.target.checked ? "Live notifications on" : "Live notifications off");
    renderLive();
  });
  $("#live-battery").addEventListener("click", () => callNative("openBatterySettings"));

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
  $("#theme-select").addEventListener("change", (e) => { state.profile.theme = e.target.value; settingsChanged(); });
  $("#sound-select").addEventListener("change", (e) => { state.settings.sound = e.target.value; settingsChanged(); playSound(); });
  $("#volume-range").addEventListener("change", (e) => { state.settings.volume = Math.max(0, Math.min(1, Number(e.target.value) / 100)); settingsChanged(); playSound(); });
  $("#sound-test").addEventListener("click", () => playSound(state.settings.sound === "off" ? "clicker" : state.settings.sound));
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

  function setPaused(paused) {
    if (state.settings.paused === paused) return;
    state.settings.paused = paused; state.settings.pausedAt = paused ? Date.now() : 0;
    C.touchMember(state, Date.now());
    state.activity.push({ id: C.newId("a"), at: Date.now(), by: state.deviceId, type: paused ? "paused" : "resumed", ref: "", text: "" });
    save(); renderAll(); fillSettingsForm();
    toast(paused ? "Paused. Take the time you need 🌙" : "Welcome back 🐾");
  }
  $("#pause-toggle").addEventListener("change", (e) => setPaused(e.target.checked));
  $("#pause-resume").addEventListener("click", () => setPaused(false));

  $("#role-group").addEventListener("change", (e) => {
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
    const json = JSON.stringify(C.serializeBackup(state, Date.now()), null, 2);
    const name = `pup-tracker-backup-${C.formatLocal(new Date()).slice(0, 10)}.json`;
    if (native) callNative("saveFile", name, json); else { download(name, json); toast("Backup exported"); }
  });
  $("#import-data").addEventListener("click", () => { if (native) callNative("openFile"); else $("#import-file").click(); });
  $("#import-file").addEventListener("change", async (e) => {
    const f = e.target.files && e.target.files[0];
    e.target.value = "";
    if (f) importText(await f.text());
  });

  async function importText(text) {
    const res = C.parseBackup(text, ctx());
    if (!res.ok) {
      await ask("Couldn't import that file", "Nothing was changed. " + res.errors.slice(0, 3).join(" · "), "OK", { alertOnly: true });
      return;
    }
    const open = res.data.tasks.filter((t) => !t.deleted).length;
    if (!await ask("Import this backup?", `It has ${open} tasks and will replace the tasks, points, rewards and settings on this phone.`, "Import", { danger: true })) return;
    C.applyData(state, res.data, Date.now());
    save(); renderAll(); fillSettingsForm(); renderNotifStatus();
    toast("Backup imported 🐾");
  }

  $("#reset-demo").addEventListener("click", async () => {
    const msg = state.partner ? "All tasks, points and rewards on this phone go back to the demo set. Shared tasks will come back from your partner on the next sync." : "All tasks, points, rewards and settings on this phone go back to the demo set. This can't be undone unless you have a backup.";
    if (!await ask("Reset to demo data?", msg, "Reset", { danger: true })) return;
    const fresh = C.createState({ now: Date.now(), deviceId: state.deviceId });
    fresh.partner = state.partner; fresh.members = { ...state.members, ...fresh.members };
    C.settleRoles(fresh, Date.now()); // a reset keeps the locked roles
    state = fresh;
    save({ noSync: true }); renderAll(); fillSettingsForm();
    toast("Demo data restored");
  });

  // ------------------------------------------------------------ Together: local Wi-Fi pairing & sync

  let syncStatus = { paired: false };
  let pairing = null;      // { code, addresses, port, expiresAt } while showing a code
  let joinBusy = false, syncBusy = false, lastSyncMsg = "";

  function refreshSyncStatus() {
    const s = nativeJson("getSyncStatus");
    syncStatus = s || { paired: false };
    // Only a clear "not paired" from Android drops the partner; an empty answer (say while the page is still
    // starting) must never unlink anyone or unlock their roles.
    if (s && s.paired === false && state.partner) { C.forgetPartner(state, Date.now()); persist(); fillSettingsForm(); }
    if (syncStatus.pairing && !pairing) pairing = { code: syncStatus.code, addresses: syncStatus.addresses || [], port: syncStatus.port, expiresAt: syncStatus.expiresAt };
    if (!syncStatus.pairing) pairing = null;
    renderTogether(); renderHeader(C.summary(state, Date.now()));
  }

  function deviceInfo() { return JSON.stringify({ deviceId: state.deviceId, name: state.profile.name, role: state.profile.role }); }

  /** The role picker, greyed out with the reason while paired roles are locked. */
  function renderRolePicker() {
    const blocked = C.roleChangeBlocked(state);
    $$('#role-group input').forEach((r) => { r.checked = r.value === state.profile.role; r.disabled = !!blocked; });
    $("#role-group").classList.toggle("locked", !!blocked);
    $("#role-lock").hidden = !blocked;
    $("#role-lock").textContent = blocked ? `🔒 ${blocked}` : "";
  }

  function renderTogether() {
    renderRolePicker();
    const body = $("#pair-body");
    const partnerMember = state.partner && state.members[state.partner.deviceId];
    $("#partner-pause").textContent = partnerMember && partnerMember.paused ? `${partnerMember.name} is taking a break right now. Their reminders are paused.` : "";
    const rm = R();
    $("#role-mode").textContent = !state.partner ? (state.profile.role === "solo" ? "Just you: you set up and do everything." : "Not paired yet: you can do everything until you pair.")
      : rm.mode === "owner-pup" ? (iAmOwner() ? `You're the ${ownerWord().toLowerCase()}; ${personName(rm.pup)} is your ${pupWord().toLowerCase()}.` : `You're the ${pupWord().toLowerCase()}; ${personName(rm.owner)} is your ${ownerWord().toLowerCase()}.`)
      : `You and ${state.partner.name} haven't chosen different roles, so you both have the same controls and your own points. Choose ${ownerWord()} on one phone and ${pupWord()} on the other.`;
    $$("#role-group label").forEach((l) => { const input = $("input", l); if (input && l.lastChild && l.lastChild.nodeType === 3) l.lastChild.textContent = " " + roleLabel(input.value); });
    if (!native) {
      body.innerHTML = `<p class="muted">Pairing works in the Android app. In a browser you can move data between devices with Export and Import backup in Settings.</p>`;
      return;
    }
    if (syncStatus.paired && state.partner) {
      const p = state.partner;
      body.innerHTML = `<p>Paired with <strong>${esc(p.name)}</strong>${p.role !== "solo" ? ` (${esc(roleLabel(p.role))})` : ""} since ${esc(new Date(p.pairedAt || Date.now()).toLocaleDateString())}.</p>
        <p class="muted tiny" id="sync-msg" role="status">${esc(lastSyncMsg || (syncStatus.lastSync ? `Last synced ${fmtWhen(syncStatus.lastSync)}.` : "Not synced yet."))}</p>
        <label for="peer-host">Partner's address on this Wi-Fi</label>
        <div class="row"><input id="peer-host" inputmode="decimal" autocomplete="off" placeholder="192.168.1.20" value="${esc(peerAddressText())}"><button class="primary small" id="sync-now" ${syncBusy ? "disabled" : ""}>${syncBusy ? "Syncing…" : "Sync now"}</button></div>
        <p class="muted tiny">Both phones need the app open on the same Wi-Fi. The address is found automatically when possible. This phone's address: ${esc((syncStatus.addresses || []).join(", ") || "not on Wi-Fi")}</p>
        <button class="danger-outline" id="unpair">Unlink from ${esc(p.name)}</button>`;
      return;
    }
    if (pairing) {
      const mins = Math.max(0, Math.ceil(((pairing.expiresAt || 0) - Date.now()) / 60000));
      body.innerHTML = `<p>On your partner's phone, open <strong>Settings → Enter a code</strong> and type:</p>
        <div class="pair-code" aria-label="Pairing code ${esc(pairing.code.split("").join(" "))}">${esc(pairing.code)}</div>
        <p>Address: <strong>${esc((pairing.addresses || []).map((a) => `${a}${pairing.port !== 47391 ? ":" + pairing.port : ""}`).join(" or ") || "connect to Wi-Fi first")}</strong></p>
        <p class="muted tiny">The code works once and expires in about ${mins} min. Keep this screen open.</p>
        <button class="secondary" id="pair-cancel">Cancel</button>`;
      return;
    }
    body.innerHTML = `<p class="muted">Pair with one partner's phone to share tasks, completions and rewards. You both need the app open and the same Wi-Fi. Pairing creates a private key on the two phones; nothing goes to the internet.</p>
      <div class="row wrap"><button class="primary" id="pair-host">Show a pairing code</button></div>
      <details class="join-box" ${joinBusy ? "open" : ""}><summary>Enter a code from your partner</summary>
        <label for="join-host">Partner's address</label><input id="join-host" inputmode="decimal" autocomplete="off" placeholder="192.168.1.20">
        <label for="join-code">Pairing code</label><input id="join-code" autocomplete="off" autocapitalize="characters" placeholder="XXXX-XXXX-XXXX" maxlength="14">
        <p class="field-error" id="join-error" role="alert"></p>
        <button class="primary" id="join-go" ${joinBusy ? "disabled" : ""}>${joinBusy ? "Pairing…" : "Pair"}</button>
      </details>`;
  }

  function peerAddressText() {
    if (!syncStatus.peerHost) return "";
    const port = Number(syncStatus.peerPort) || 47391;
    return syncStatus.peerHost + (port !== 47391 ? ":" + port : "");
  }

  // Save a typed partner address as soon as the field changes, so a re-render can't lose it.
  document.addEventListener("change", (e) => {
    if (e.target.id !== "peer-host") return;
    const hp = splitHostPort(e.target.value);
    if (!hp) return;
    callNative("setPeerAddress", hp.host, hp.port);
    syncStatus.peerHost = hp.host; syncStatus.peerPort = hp.port;
  });

  function splitHostPort(v) {
    const m = /^\s*([0-9.]{7,15}|[0-9a-fA-F:]+%?\w*)(?::(\d{2,5}))?\s*$/.exec(v || "");
    if (!m) return null;
    return { host: m[1], port: m[2] ? Number(m[2]) : 47391 };
  }

  document.addEventListener("click", async (e) => {
    const id = e.target.id;
    if (id === "pair-host") {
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
    } else if (id === "sync-now") {
      const hp = splitHostPort($("#peer-host").value);
      if (hp) { callNative("setPeerAddress", hp.host, hp.port); syncStatus.peerHost = hp.host; syncStatus.peerPort = hp.port; }
      startSync(false);
    } else if (id === "unpair") {
      const name = state.partner ? state.partner.name : "your partner";
      if (!await ask(`Unlink from ${name}?`, "Sharing stops right away. Each phone keeps its own copy of tasks, points and history. You don't need anyone's permission, and you can pair again anytime.", "Unlink", { danger: true })) return;
      callNative("unpair");
      state.activity.push({ id: C.newId("a"), at: Date.now(), by: state.deviceId, type: "unpaired", ref: "", text: name });
      C.forgetPartner(state, Date.now()); persist(); refreshSyncStatus(); pushLive(); renderLive(); fillSettingsForm(); renderAll(); toast("Unlinked. You're back to \"Just me\".");
    }
  });

  let autoSyncTimer = 0;
  /** Send right away (clicks): no waiting for the usual pause after changes. */
  function syncSoon() {
    if (!native || !state.partner || !syncStatus.paired) return;
    if (syncBusy) queueAutoSync(); else { clearTimeout(autoSyncTimer); startSync(true); }
  }

  function queueAutoSync() {
    if (!native || !state.partner || !syncStatus.paired) return;
    clearTimeout(autoSyncTimer);
    autoSyncTimer = setTimeout(() => startSync(true), 4000);
  }

  function startSync(quiet) {
    if (syncBusy || !state.partner) return;
    syncBusy = true; lastSyncMsg = quiet ? lastSyncMsg : "Syncing…";
    if (!quiet) renderTogether();
    const ok = callNative("syncNow", JSON.stringify(C.syncPayload(state, Date.now())));
    if (ok === false) { syncBusy = false; if (!quiet) { lastSyncMsg = "Partner's address is unknown. Enter it above."; renderTogether(); } }
  }

  function mergeIncoming(payloadText, opts) {
    let obj;
    try { obj = JSON.parse(payloadText); } catch (e) { return { ok: false, error: "bad-json" }; }
    const v = C.validateSyncPayload(obj);
    if (!v.ok) return { ok: false, error: v.errors[0] };
    if (state.partner && v.from !== state.partner.deviceId) return { ok: false, error: "unknown-device" };
    const before = { alert: (C.partnerAlert(state, Date.now()) || {}).id, notes: new Set(state.notes.map((n) => n.id)), consequences: new Set(state.consequences.map((q) => q.id)),
      requests: new Map(state.requests.map((q) => [q.id, q.status])), ledger: new Set(state.ledger.map((x) => x.id)),
      subs: new Map((state.submissions || []).map((x) => [x.id, x.status])) };
    C.applyMerge(state, C.mergeShared(state, v.data), Date.now());
    announceIncoming(before, opts || {});
    fetchProofMedia(false);
    if (reviewingId && $("#review-dialog").open) renderReview();
    const pm = state.members[v.from];
    if (pm && state.partner && (pm.name !== state.partner.name || pm.role !== state.partner.role)) { state.partner.name = pm.name; state.partner.role = pm.role; }
    save({ noSync: true }); renderAll();
    return { ok: true };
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
    const fresh = state.notes.filter((n) => !n.deleted && n.by !== state.deviceId && !before.notes.has(n.id));
    if (fresh.length) { playSound("chime"); toast(`${fresh[fresh.length - 1].emoji} New note from ${memberName(fresh[fresh.length - 1].by)}`); }
  }

  // ------------------------------------------------------------ back button & native events

  function handleBack() {
    const open = $$("dialog[open]");
    if (open.length) { open[open.length - 1].close(); return true; }
    if (!$("#more-menu").hidden) { closeMore(); return true; }
    if (currentTab !== "tasks") { selectTab("tasks", false, true); return true; }
    return false;
  }

  /** Record tasks missed under a "missed tasks" agreement (a minute after their deadline). */
  function checkMissed() {
    const n = state.ledger.length;
    const missed = C.processMissed(state, ctx());
    if (!missed.length) { if (state.ledger.length !== n) { save(); renderAll(); } return; } // an on-time hand-in cancelled a miss
    save(); renderAll();
    announceMissed(missed);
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
    if (actions && actions.length) {
      const n = C.applyNativeActions(state, actions, ctx());
      if (n) { save(); renderAll(); toast(`Marked ${n} task${n === 1 ? "" : "s"} done from a notification 🐾`); }
    }
  }

  function onNative(type, data) {
    data = data || {};
    switch (type) {
      case "resume":
        takeInbox();
        applyPendingActions(); checkMissed(); pushReminders(); renderNotifStatus(); refreshSyncStatus(); renderAll(); queueAutoSync(); fetchProofMedia(false);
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
      case "fileOpened":
        if (data.ok) importText(String(data.content || ""));
        else if (data.error) ask("Couldn't open that file", data.error, "OK", { alertOnly: true });
        break;
      case "pairResult": {
        joinBusy = false; pairing = null;
        const peer = data.peer || {};
        if (data.ok && typeof peer.deviceId === "string" && /^[A-Za-z0-9_-]{1,64}$/.test(peer.deviceId)) {
          state.partner = { deviceId: peer.deviceId, name: String(peer.name || "Partner").slice(0, 32), role: C.ROLES.includes(peer.role) ? peer.role : "solo", pairedAt: Date.now() };
          // A record left from an earlier pairing mustn't decide the roles: use what the phone says now.
          if (state.members[peer.deviceId]) state.members[peer.deviceId] = { ...state.members[peer.deviceId], role: state.partner.role };
          C.settleRoles(state, Date.now());
          state.activity.push({ id: C.newId("a"), at: Date.now(), by: state.deviceId, type: "paired", ref: "", text: state.partner.name });
          persist(); refreshSyncStatus(); pushLive(); renderLive(); toast(`Paired with ${state.partner.name} 🤝`);
          if (data.initiator) startSync(false);
        } else {
          refreshSyncStatus();
          const el = $("#join-error");
          const msg = data.error || "Pairing didn't work. Check the address and code and try again.";
          if (el) el.textContent = msg; else toast(msg);
        }
        break;
      }
      case "syncResult":
        syncBusy = false;
        if (data.ok && data.payload) {
          const r = mergeIncoming(String(data.payload));
          lastSyncMsg = r.ok ? `Synced just now.` : "Your partner sent data this version can't read.";
        } else lastSyncMsg = data.error || "Couldn't reach your partner. Are both phones on the same Wi-Fi with the app open?";
        refreshSyncStatus();
        break;
      case "peerFound":
        // The partner just appeared on the network: catch up with anything that changed while apart.
        refreshSyncStatus(); queueAutoSync();
        break;
      case "remindersChanged":
        renderNotifStatus();
        break;
      default:
        break;
    }
  }

  /** Called by the Android sync host when the paired partner sends their data. Returns the merged payload. */
  function handleSyncRequest(payloadText) {
    const r = mergeIncoming(payloadText);
    if (!r.ok) return JSON.stringify({ error: r.error });
    lastSyncMsg = "Synced just now."; refreshSyncStatus();
    return JSON.stringify(C.syncPayload(state, Date.now()));
  }

  window.PupApp = { onNative, handleBack, handleSyncRequest, openHandIn, openReview };

  // ------------------------------------------------------------ start

  fillSettingsForm();
  renderNotifStatus();
  refreshSyncStatus();
  takeInbox();
  pushLive();
  applyPendingActions();
  checkMissed();
  renderAll();
  save({ noSync: true });
  pruneProofMedia();
  fetchProofMedia(false);
  if (native && state.settings.notifications && !storageGet("pup_asked_notifications")) {
    storageSet("pup_asked_notifications", "1");
    callNative("requestNotifications");
  }
  if (startupNotice) setTimeout(() => toast(startupNotice), 400);
  setInterval(() => { renderHeader(C.summary(state, Date.now())); }, 60000);
  setInterval(checkMissed, 15000);
})();
