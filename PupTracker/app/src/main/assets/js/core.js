/*
 * Pup Tracker core logic.
 *
 * Pure functions only: no DOM, no localStorage, no Android bridge. Everything here is
 * loaded by the WebView (as window.PupCore) and by the Node test suite (via require).
 *
 * Time model: task due times are "floating" local wall-clock strings (YYYY-MM-DDTHH:mm).
 * A routine set for 08:00 stays at 08:00 across daylight-saving changes and when the
 * device changes time zone. Recurrence is calculated on civil (calendar) dates, never by
 * adding milliseconds, so DST transitions cannot shift a routine by an hour.
 *
 * Points model: points are never stored as a single mutable counter. They are derived by
 * folding an append-only ledger of completion / reopen / redemption / adjustment entries.
 */
(function (root, factory) {
  const api = factory();
  if (typeof module === "object" && module.exports) module.exports = api;
  else root.PupCore = api;
})(typeof globalThis !== "undefined" ? globalThis : this, function () {
  "use strict";

  const SCHEMA_VERSION = 2;
  const BACKUP_FORMAT = "pup-tracker-backup-v2";
  const LEGACY_BACKUP_FORMAT = "pup-tracker-backup-v1";
  // v2 (app 1.4): points belong to a person and owner/pup roles apply, so 1.3 and older can't sync with it.
  // v4 (app 1.7): missed tasks add the ledger types "miss", "excuse" and "forgive", which 1.6 rejects.
  // v5 (app 1.8): tasks can need proof (photos, a voice recording), handed in as "submissions".
  // v6 (app 1.9): routines, training goals, sealed letters and agreement reviews.
  const SYNC_FORMAT = "pup-tracker-sync-v6";
  const OLD_SYNC_FORMATS = ["pup-tracker-sync-v1", "pup-tracker-sync-v2", "pup-tracker-sync-v3", "pup-tracker-sync-v4", "pup-tracker-sync-v5"];

  const LIMITS = Object.freeze({
    title: 70, note: 180, name: 32, pointsMax: 100,
    rewardTitle: 40, rewardDescription: 120, rewardCostMax: 1000,
    tasks: 5000, ledger: 50000, rewards: 200, activity: 500, reminders: 200,
    interval: 99, idLength: 64,
    checkinNote: 200, checkins: 1000, noteText: 200, notes: 500, praiseMax: 50,
    agreementTitle: 70, agreementDetails: 400, agreements: 200,
    penaltyMax: 50, consequenceReason: 200, consequences: 500, openConsequences: 3,
    requestText: 200, requests: 500, openRequests: 10, deductionsPerDay: 3, tickets: 300, ticketNote: 200, taskNote: 200, taskNotes: 600, routePoints: 400, walks: 200, walkTrack: 600, routeRequests: 30, routeName: 60, savedRoutes: 50,
    photo: 60000, clicks: 20, alerts: 40, alertText: 160,
    proofPhotosMax: 5, proofNote: 200, submissions: 1000,
    routineTitle: 40, routines: 30, routineSteps: 10,
    goalTitle: 70, goalDetails: 400, goals: 100, goalStages: 12,
    letterTitle: 60, letterBody: 1000, letters: 200, sealedLetters: 50,
    reactions: 1000, chatStates: 300, groups: 30, groupName: 40, groupMembers: 9, quote: 80
  });
  // Routine streak bonuses: [days in a row, how many times the routine's bonus].
  const STREAK_BONUS = [[7, 1], [30, 3], [100, 10]];
  // How often both people look over their agreements together (months; 0 = never).
  const REVIEW_MONTHS = [0, 1, 3, 6];
  const MONTH_MS = 30 * 86400000;
  // Ids of steps inside a routine and stages inside a goal.
  const PART_ID_RE = /^[a-z][0-9a-f]{6}$/;
  // Proof files are kept on the phones for this long after they were checked (then only the record stays).
  const PROOF_KEEP_MS = 30 * 86400000;
  const PROOF_STATUS = ["pending", "approved", "returned", "withdrawn"];
  const PHOTO_ID_RE = /^ph-[A-Za-z0-9_-]{8,40}$/;
  const AUDIO_ID_RE = /^au-[A-Za-z0-9_-]{8,40}$/;

  const REPEAT_FREQS = ["none", "daily", "weekdays", "weekly", "monthly"];
  const LEDGER_TYPES = ["complete", "reopen", "redeem", "adjust", "miss", "excuse", "forgive"];
  // Countdown reminders before a task is due (minutes), and how long after the deadline a task counts as missed.
  const COUNTDOWN = [60, 30, 10, 0];
  const MISS_GRACE_MS = 60000;
  const ROLES = ["solo", "organizer", "participant"];
  const SOUNDS = ["off", "clicker", "chime", "pop"];
  const PRIVACY = ["generic", "detailed"];
  const THEMES = ["berry", "lilac", "mint", "honey"];
  const COLLARS = ["pink", "purple", "mint", "gold", "blue", "red", "black", "silver"];
  // Premade avatars: pup looks, and looks for the owner (Dom, handler...). Anyone may pick from either set.
  const AVATARS = ["🐶", "🐕", "🐩", "🦮", "🐾", "🐺", "🦊", "🐱", "🐰", "🦝", "🐼"];
  const OWNER_AVATARS = ["👑", "🦁", "🐯", "🐆", "🦅", "🐉", "🦉", "🐻", "🗝️", "🎩", "🌙", "🔥", "💎", "⚜️"];
  const ALL_AVATARS = AVATARS.concat(OWNER_AVATARS);
  // How the avatar is dressed: a collar (pups), a ring (owners), or nothing. "auto" follows the role.
  const AVATAR_FRAMES = ["auto", "collar", "ring", "plain"];
  const AVATAR_BADGES = ["", "👑", "🗝️", "⭐", "💜", "🔒", "🐾", "🔥", "🌙", "🎀", "🦴"];
  // A small square photo, made on this phone (center crop, 160 px JPEG). Never a link to anything.
  const PHOTO_RE = /^data:image\/(jpeg|png|webp);base64,[A-Za-z0-9+/]+={0,2}$/;
  const LEAD_TIMES = [0, 5, 10, 15, 30, 60, 120, 1440];
  /** How long "Recent activity" is kept on this phone. */
  const HOUR = 3600000;
  const ACTIVITY_KEEP = {
    "6h": 6 * HOUR, "12h": 12 * HOUR, "1d": 24 * HOUR, "3d": 72 * HOUR, "1w": 168 * HOUR, "1m": 720 * HOUR,
    forever: Infinity, off: 0
  };
  // Traffic-light check-ins: green = all good, yellow = slow down / need something, red = stop.
  const CHECKIN_COLORS = ["green", "yellow", "red"];
  const NEEDS = ["attention", "reassurance", "space", "rest", "structure", "play", "aftercare", "talk"];
  const NOTE_EMOJI = ["💖", "🐾", "🦴", "⭐", "🌟", "🎀", "🏅", "🤗", "😊", "🌈"];
  const REACTIONS = ["❤️", "😂", "😮", "😢", "👍", "🔥", "🥺", "🐾"];
  // rule and consequence need both people's agreement; the others belong to the person who sets them.
  // "selfclick": what one self-click costs the pup (0–50 points), agreed by both.
  const AGREEMENT_KINDS = ["rule", "consequence", "deduction", "selfclick", "missed", "limit", "soft-limit", "aftercare", "location"];
  const SHARED_KINDS = ["rule", "consequence", "deduction", "selfclick", "missed", "location"];
  /** Kinds a phone before 2.11 doesn't know: sent apart (agreementsMore), so such a phone doesn't refuse the whole sync. */
  const NEWER_KINDS = ["location"];
  // What a pup can ask the owner for. The owner approves or declines each request.
  const REQUEST_KINDS = ["reward", "permission", "task", "attention"];
  // 2.18.6: a "task" request may be about one task: take it off for good, change it, or pause it until a date.
  const TASK_CHANGES = ["remove", "change", "pause"];
  const TASK_PAUSE_MAX_DAYS = 90;
  // A short pause (2.21.0): the deadline moves this many minutes later. A day or more is a pause until a day.
  const TASK_DELAY_MIN = 5, TASK_DELAY_MAX = 1439;
  const ASK_GRACE_MS = 3600000;         // time left to do a task whose request was answered after its deadline (2.21.0)
  const MISSED_SHOW_MS = 24 * 3600000;  // how long a missed task is listed, waiting to be forgiven (2.21.0)
  const REQUEST_STATUS = ["pending", "approved", "declined", "withdrawn"];
  // pending -> accepted -> done; the receiver may decline at any point; the giver may let it go.
  const CONSEQUENCE_STATUS = ["pending", "accepted", "declined", "done", "cancelled"];
  // Display names for the two roles. Only labels: both people keep equal rights in the app.
  const ROLE_NAMES = Object.freeze({
    organizer: ["Organizer", "Participant"], handler: ["Handler", "Pup"], dom: ["Dom", "sub"],
    owner: ["Owner", "Pet"], trainer: ["Trainer", "Pup"]
  });
  const ID_RE = /^[A-Za-z0-9_-]{1,64}$/;
  const LOCAL_RE = /^(\d{4})-(\d{2})-(\d{2})T(\d{2}):(\d{2})$/;
  const DATE_RE = /^(\d{4})-(\d{2})-(\d{2})$/;
  const HHMM_RE = /^([01]\d|2[0-3]):([0-5]\d)$/;

  // ---------------------------------------------------------------- helpers

  const pad = (n) => String(n).padStart(2, "0");
  const isObj = (v) => v !== null && typeof v === "object" && !Array.isArray(v);
  const clampInt = (v, lo, hi, dflt) => {
    const n = Math.round(Number(v));
    if (!Number.isFinite(n)) return dflt;
    return Math.min(hi, Math.max(lo, n));
  };
  // Strip control characters (keeps normal whitespace) and collapse surrounding space.
  const cleanText = (v, max) => String(v == null ? "" : v)
    .replace(/[\u0000-\u0008\u000B\u000C\u000E-\u001F\u007F]/g, "")
    .trim()
    .slice(0, max);

  function randomHex(bytes) {
    const buf = new Uint8Array(bytes);
    const c = typeof globalThis !== "undefined" ? globalThis.crypto : undefined;
    if (c && typeof c.getRandomValues === "function") c.getRandomValues(buf);
    else for (let i = 0; i < bytes; i++) buf[i] = Math.floor(Math.random() * 256);
    return Array.from(buf, (b) => b.toString(16).padStart(2, "0")).join("");
  }

  /** Collision-resistant id: prefix + time + 64 random bits. */
  function newId(prefix) {
    return `${prefix || "x"}-${Date.now().toString(36)}${randomHex(8)}`;
  }

  /**
   * The time to stamp on a change to a record last stamped `prev` (2.14.2): never earlier than what it replaces, so a
   * change always wins over the version it was made from, even when this phone's clock is slow, or the other phone's
   * was set ahead. (Sync keeps the newest stamp; both phones still end up the same.)
   */
  function nextStamp(prev, now) {
    const p = Number(prev);
    return Math.max(now, Number.isFinite(p) ? p + 1 : 0);
  }

  // ------------------------------------------------------------ date/time

  function daysInMonth(y, m) { return new Date(Date.UTC(y, m, 0)).getUTCDate(); }

  /** Parse "YYYY-MM-DDTHH:mm" into civil parts, or null if malformed/impossible. */
  function parseLocal(str) {
    if (typeof str !== "string") return null;
    const m = LOCAL_RE.exec(str);
    if (!m) return null;
    const y = +m[1], mo = +m[2], d = +m[3], h = +m[4], mi = +m[5];
    if (y < 1970 || y > 9999 || mo < 1 || mo > 12 || d < 1 || d > daysInMonth(y, mo) || h > 23 || mi > 59) return null;
    return { y, m: mo, d, h, mi };
  }

  function parseDateKey(str) {
    if (typeof str !== "string") return null;
    const m = DATE_RE.exec(str);
    if (!m) return null;
    const y = +m[1], mo = +m[2], d = +m[3];
    if (y < 1970 || y > 9999 || mo < 1 || mo > 12 || d < 1 || d > daysInMonth(y, mo)) return null;
    return { y, m: mo, d };
  }

  /** Local Date for a floating wall-clock string, or null. Times inside a DST gap roll forward. */
  function toDate(str) {
    const p = parseLocal(str);
    return p ? new Date(p.y, p.m - 1, p.d, p.h, p.mi, 0, 0) : null;
  }
  function toMillis(str) { const d = toDate(str); return d ? d.getTime() : NaN; }

  function formatLocal(date) {
    return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}T${pad(date.getHours())}:${pad(date.getMinutes())}`;
  }
  function civilToString(c, h, mi) { return `${c.y}-${pad(c.m)}-${pad(c.d)}T${pad(h)}:${pad(mi)}`; }
  function dateKey(date) { return `${date.getFullYear()}-${pad(date.getMonth() + 1)}-${pad(date.getDate())}`; }
  function civilKey(c) { return `${c.y}-${pad(c.m)}-${pad(c.d)}`; }

  /** Civil-date arithmetic in UTC so DST never interferes. */
  function addDays(c, n) {
    const t = new Date(Date.UTC(c.y, c.m - 1, c.d + n));
    return { y: t.getUTCFullYear(), m: t.getUTCMonth() + 1, d: t.getUTCDate() };
  }
  function weekday(c) { return new Date(Date.UTC(c.y, c.m - 1, c.d)).getUTCDay(); } // 0 = Sunday
  function dayNumber(c) { return Math.floor(Date.UTC(c.y, c.m - 1, c.d) / 86400000); }
  function addMonths(c, n, anchorDay) {
    const total = c.y * 12 + (c.m - 1) + n;
    const y = Math.floor(total / 12), m = (total % 12) + 1;
    return { y, m, d: Math.min(anchorDay, daysInMonth(y, m)) };
  }
  function cmpCivil(a, b) { return dayNumber(a) - dayNumber(b); }

  function parseHHMM(str) {
    const m = HHMM_RE.exec(String(str || ""));
    return m ? (+m[1]) * 60 + (+m[2]) : null;
  }

  // ------------------------------------------------------------ recurrence

  function defaultRepeat(freq, due) {
    const p = parseLocal(due);
    const start = p ? civilKey(p) : "";
    const rule = { freq: REPEAT_FREQS.includes(freq) ? freq : "none", interval: 1, days: [], until: "", start };
    if (rule.freq === "weekly" && p) rule.days = [weekday(p)];
    return rule;
  }

  /** The first date on or after `due` that a repeat rule lands on (same time of day). Daily and monthly: `due` itself. */
  function alignToRepeat(due, rule) {
    const p = parseLocal(due);
    if (!p || !rule) return due;
    const ok = rule.freq === "weekly" && rule.days && rule.days.length ? (c) => rule.days.includes(weekday(c))
      : rule.freq === "weekdays" ? (c) => weekday(c) !== 0 && weekday(c) !== 6 : null;
    if (!ok) return due;
    let c = { y: p.y, m: p.m, d: p.d };
    for (let i = 0; i < 7 && !ok(c); i++) c = addDays(c, 1);
    return civilToString(c, p.h, p.mi);
  }

  /** Accepts a legacy string ("daily") or a rule object; returns a clean rule or null. */
  function normalizeRepeat(input, due) {
    if (input == null || input === "") return defaultRepeat("none", due);
    if (typeof input === "string") return REPEAT_FREQS.includes(input) ? defaultRepeat(input, due) : null;
    if (!isObj(input) || !REPEAT_FREQS.includes(input.freq)) return null;
    const rule = defaultRepeat(input.freq, due);
    if (input.interval !== undefined) {
      const n = Number(input.interval);
      if (!Number.isInteger(n) || n < 1 || n > LIMITS.interval) return null;
      rule.interval = n;
    }
    if (input.days !== undefined) {
      if (!Array.isArray(input.days) || input.days.some((d) => !Number.isInteger(d) || d < 0 || d > 6)) return null;
      const days = Array.from(new Set(input.days)).sort((a, b) => a - b);
      if (rule.freq === "weekly" && days.length) rule.days = days;
    }
    if (input.until) {
      if (!parseDateKey(input.until)) return null;
      rule.until = input.until;
    }
    if (input.start) {
      if (!parseDateKey(input.start)) return null;
      rule.start = input.start;
    }
    if (rule.freq === "weekdays") rule.interval = 1;
    return rule;
  }

  /**
   * Next occurrence of a recurring task, as a floating local string, or null.
   * The result is strictly after the current due date AND after `afterMs` (normally "now"),
   * so completing a routine late skips the missed slots instead of piling them up.
   */
  function nextDue(task, afterMs) {
    const rule = task && task.repeat;
    const cur = task && parseLocal(task.due);
    if (!rule || rule.freq === "none" || !cur) return null;
    const until = rule.until ? parseDateKey(rule.until) : null;
    const start = parseDateKey(rule.start) || { y: cur.y, m: cur.m, d: cur.d };
    const interval = Math.max(1, rule.interval || 1);
    const anchorDay = start.d;
    const after = Number.isFinite(afterMs) ? afterMs : -Infinity;
    let c = { y: cur.y, m: cur.m, d: cur.d };

    for (let i = 1; i <= 5000; i++) {
      if (rule.freq === "daily") c = addDays(c, interval);
      else if (rule.freq === "weekdays") { do c = addDays(c, 1); while (weekday(c) === 0 || weekday(c) === 6); }
      else if (rule.freq === "monthly") c = addMonths({ y: cur.y, m: cur.m, d: 1 }, interval * i, anchorDay);
      else if (rule.freq === "weekly") {
        const days = rule.days && rule.days.length ? rule.days : [weekday(start)];
        const startWeek = dayNumber(addDays(start, -weekday(start)));
        do {
          c = addDays(c, 1);
          const week = Math.floor((dayNumber(c) - weekday(c) - startWeek) / 7);
          if (days.includes(weekday(c)) && week % interval === 0) break;
        } while (true);
      } else return null;

      if (until && cmpCivil(c, until) > 0) return null;
      const str = civilToString(c, cur.h, cur.mi);
      if (toMillis(str) > after) return str;
    }
    return null;
  }

  function repeatLabel(rule) {
    if (!rule || rule.freq === "none") return "";
    const n = rule.interval || 1;
    const names = ["Sun", "Mon", "Tue", "Wed", "Thu", "Fri", "Sat"];
    switch (rule.freq) {
      case "daily": return n === 1 ? "Daily" : `Every ${n} days`;
      case "weekdays": return "Weekdays";
      case "weekly": {
        const days = (rule.days || []).map((d) => names[d]).join(", ");
        return (n === 1 ? "Weekly" : `Every ${n} weeks`) + (days ? ` · ${days}` : "");
      }
      case "monthly": return n === 1 ? "Monthly" : `Every ${n} months`;
      default: return "";
    }
  }

  // ------------------------------------------------------------ state

  function defaultSettings() {
    return {
      sound: "clicker", volume: 0.5,
      notifications: true, leadMinutes: 15, countdown: true,
      quietEnabled: false, quietStart: "22:00", quietEnd: "07:00",
      notificationPrivacy: "generic",
      paused: false, pausedAt: 0,
      roleNames: "organizer", checkinReminder: false, checkinTime: "20:00",
      live: false, bgCheck: true, activityKeep: "forever", notesKeep: "forever", checkinsKeep: "forever", doneKeep: "forever", widgetNames: true, clockManual: false, shareLocation: false,
      noMediaFrom: [] // 2.25.0: partners who may not send me pictures, GIFs or voice messages (the same in every relationship)
    };
  }

  function defaultProfile() {
    return { name: "Pup", role: "solo", avatar: "🐶", collar: "pink", theme: "berry", frame: "auto", badge: "", photo: "" };
  }

  function validPhoto(p) { return typeof p === "string" && p.length <= LIMITS.photo && PHOTO_RE.test(p); }

  /** What to draw for a person: their photo or emoji, the collar or ring colour, and a small badge. */
  function avatarLook(p, role) {
    const x = p || {};
    const frame = AVATAR_FRAMES.includes(x.frame) && x.frame !== "auto" ? x.frame : (role || x.role) === "organizer" ? "ring" : "collar";
    return {
      emoji: ALL_AVATARS.includes(x.avatar) ? x.avatar : "🐶",
      photo: validPhoto(x.photo) ? x.photo : "",
      color: COLLARS.includes(x.collar) ? x.collar : "pink",
      frame,
      badge: AVATAR_BADGES.includes(x.badge) ? x.badge : ""
    };
  }

  function defaultRewards(now, by) {
    // Starter items use fixed ids so two freshly installed phones don't duplicate them when paired.
    const mk = (key, title, emoji, cost, description) => ({ id: "r-starter-" + key, title, emoji, cost, description, updatedAt: now, updatedBy: by, deleted: false });
    return [
      mk("playtime", "Bonus playtime", "🦴", 25, "Choose a favorite game or activity."),
      mk("playlist", "Pick the playlist", "🎀", 15, "Be the DJ for the evening."),
      mk("cozy", "Cozy-time choice", "🐾", 30, "Choose a relaxing shared activity.")
    ];
  }

  function demoTasks(now, by) {
    const today = dateKey(new Date(now));
    const mk = (key, title, time, points, note, freq) => {
      const due = `${today}T${time}`;
      return { id: "t-starter-" + key, title, due, points, note, repeat: defaultRepeat(freq, due), proof: null, seriesId: "s-starter-" + key, createdAt: now, updatedAt: now, updatedBy: by, deleted: false };
    };
    return [
      mk("morning", "Morning routine", "08:00", 10, "Start the day gently.", "daily"),
      mk("tidy", "Tidy your space", "17:30", 15, "A little progress is enough.", "none"),
      mk("evening", "Evening check-in", "20:00", 10, "Share how the day went.", "daily")
    ];
  }

  function createState(opts) {
    const o = opts || {};
    const now = o.now || Date.now();
    const deviceId = o.deviceId || newId("d");
    const profile = defaultProfile();
    return {
      schemaVersion: SCHEMA_VERSION,
      deviceId,
      profile,
      settings: defaultSettings(),
      tasks: o.empty ? [] : demoTasks(now, deviceId),
      ledger: [],
      rewards: defaultRewards(now, deviceId),
      activity: [],
      checkins: [],
      notes: [],
      hiddenNotes: [],
      reactions: [],
      chatStates: [],
      chats: [],
      agreements: [],
      consequences: [],
      requests: [],
      tickets: [],
      taskNotes: [],
      walks: [],
      submissions: [],
      routines: [],
      goals: [],
      letters: [],
      reviewPlan: defaultReviewPlan(),
      members: { [deviceId]: memberFromProfile(profile, defaultSettings(), now) },
      partner: null
    };
  }

  function memberFromProfile(profile, settings, now) {
    return {
      name: profile.name, role: profile.role, avatar: profile.avatar, paused: !!settings.paused, updatedAt: now,
      clockManual: settings.clockManual === true, // the phone's time is set by hand (2.10.2): partners are told
      collar: profile.collar || "pink", frame: profile.frame || "auto", badge: profile.badge || "", photo: profile.photo || ""
    };
  }

  function touchMember(state, now) {
    state.members = state.members || {};
    // Sharing my location needs the agreement too: when it ends (or its wording changes), my switch goes off, and it
    // only comes on again when I switch it on myself (2.11).
    if (state.settings.shareLocation && !locationAgreement(state, now)) state.settings.shareLocation = false;
    const prev = state.members[state.deviceId];
    state.members[state.deviceId] = { ...memberFromProfile(state.profile, state.settings, nextStamp(prev && prev.updatedAt, now)), locShare: state.settings.shareLocation === true,
      ...(!takesMediaFrom(state) ? { noMedia: true } : {}) };
  }

  // ------------------------------------------------------------ location sharing (2.11)
  /** The location-sharing agreement, if both have agreed to its current wording. */
  function locationAgreement(state, now) {
    if (!state.partner) return null;
    return (state.agreements || []).filter((a) => !a.deleted && a.kind === "location" && agreementStatus(state, a, now).active)
      .sort((x, y) => y.updatedAt - x.updatedAt)[0] || null;
  }
  /** Whether `who` shares their location in this relationship: the agreement, and their own switch. */
  function sharesLocation(state, who, now) {
    if (!locationAgreement(state, now)) return false;
    if (who === state.deviceId) return state.settings.shareLocation === true;
    return !!(state.members && state.members[who] && state.members[who].locShare);
  }
  /** Switch my own sharing on or off. On needs the agreement; off always works. */
  function setShareLocation(state, on, ctx) {
    if (on && !locationAgreement(state, ctx.now)) return { ok: false, reason: "First make a location-sharing agreement and both agree to it (Agreements)." };
    state.settings.shareLocation = !!on;
    touchMember(state, ctx.now);
    addActivity(state, { at: ctx.now, by: ctx.by, type: on ? "location-on" : "location-off", ref: "", text: "" });
    return { ok: true };
  }

  // ------------------------------------------------------------ pictures and voice in chats (2.25.0)

  /**
   * A message can carry one picture or voice message: file = { id, kind, ms? }. The file itself stays out of the
   * synced data: it goes phone to phone like proof (a sealed relay letter, or fetched). Each person decides per
   * partner whether that partner may send them pictures, GIFs and voice messages (settings.noMedia, shown to the
   * partner as members[me].noMedia). Off: their messages still come, with the words only, and the files aren't
   * fetched or kept.
   */
  const FILE_KINDS = Object.freeze({ photo: "📷 Photo", gif: "GIF", sticker: "Sticker", voice: "🎙️ Voice message" });
  const FILE_ID_RE = /^(ph|au|im)-[A-Za-z0-9_-]{8,40}$/;
  const MAX_VOICE_MS = 180000;

  function cleanFile(f) {
    if (!isObj(f) || typeof f.id !== "string" || !FILE_ID_RE.test(f.id) || !Object.prototype.hasOwnProperty.call(FILE_KINDS, f.kind)) return null;
    const pre = f.id.slice(0, 2);
    if (f.kind === "voice" ? pre !== "au" : f.kind === "photo" ? pre === "au" : pre !== "im") return null;
    const out = { id: f.id, kind: f.kind };
    if (f.kind === "voice" && f.ms !== undefined) {
      if (!Number.isInteger(f.ms) || f.ms < 0 || f.ms > MAX_VOICE_MS + 5000) return null;
      out.ms = f.ms;
    }
    return out;
  }

  /** The words shown for a file by itself (and all that an older app shows). */
  function fileLabel(f) { return (f && FILE_KINDS[f.kind]) || "📎 File"; }

  /** Whether this relationship's partner lets me send them pictures and voice messages. */
  function partnerTakesMedia(state) {
    const p = state.partner && state.members && state.members[state.partner.deviceId];
    return !(p && p.noMedia === true);
  }

  /** Whether I take pictures and voice messages from this relationship's partner (from: another id to ask about). */
  function takesMediaFrom(state, from) {
    const id = from || (state.partner && state.partner.deviceId);
    return !(id && ((state.settings && state.settings.noMediaFrom) || []).includes(id));
  }

  /**
   * My choice for one partner: may they send me pictures, GIFs and voice messages? Settings are the same in every
   * relationship on a phone, so the list changes in all of them; each tells its own partner only about them.
   */
  function setTakeMedia(states, partnerId, on, ctx) {
    for (const st of states) {
      const list = ((st.settings && st.settings.noMediaFrom) || []).filter((x) => x !== partnerId);
      if (!on) list.push(partnerId);
      st.settings.noMediaFrom = list;
      touchMember(st, ctx.now);
    }
    return { ok: true };
  }

  /**
   * Chat files this phone keeps: of messages still shown here (not unsent, not removed here, within "Keep for"),
   * the ones I sent, and the ones from partners I take them from. Everything else is let go (pruneMedia).
   */
  function chatFileIds(states, me, now) {
    const out = [];
    for (const st of states || []) {
      if (!st) continue;
      const from = activityCutoff({ activityKeep: st.settings && st.settings.notesKeep }, now);
      const hidden = new Set(st.hiddenNotes || []);
      const takes = takesMediaFrom(st);
      for (const n of st.notes || []) {
        if (!n.file || n.deleted || hidden.has(n.id) || n.at < from) continue;
        if (n.by === me || n.by === st.deviceId || takes) out.push(n.file.id);
      }
    }
    return out;
  }

  // ------------------------------------------------------------ roles (owner / pup)

  /**
   * The owner and pup two paired phones settled on, kept on each phone until they unlink. While it
   * stands, nobody's role can change: not from the role picker, a backup, a reset or the partner's data.
   */
  function roleLock(state) {
    const p = state.partner, l = p && p.lock;
    if (!isObj(l)) return null;
    const pair = [state.deviceId, p.deviceId];
    return l.owner !== l.pup && pair.includes(l.owner) && pair.includes(l.pup) ? l : null;
  }

  function roleOf(state, id) {
    const lock = roleLock(state);
    if (lock) return id === lock.owner ? "organizer" : id === lock.pup ? "participant" : "solo";
    if (id === state.deviceId) return state.profile.role;
    const m = state.members && state.members[id];
    if (m && ROLES.includes(m.role)) return m.role;
    return state.partner && state.partner.deviceId === id ? state.partner.role : "solo";
  }

  /**
   * "owner-pup" when paired and one phone chose the organizer role (owner, Dom, handler...) and the
   * other the participant role (pup, sub, pet...). "solo" when not paired: one person does everything.
   * "equal" when paired without that split: both people have the same controls.
   */
  function roles(state) {
    if (!state.partner) return { mode: "solo", owner: null, pup: state.deviceId };
    const me = state.deviceId, them = state.partner.deviceId;
    const a = roleOf(state, me), b = roleOf(state, them);
    if (a === "organizer" && b === "participant") return { mode: "owner-pup", owner: me, pup: them };
    if (a === "participant" && b === "organizer") return { mode: "owner-pup", owner: them, pup: me };
    return { mode: "equal", owner: null, pup: null };
  }

  /**
   * Lock the roles the first time the paired phones are owner and pup, and keep this phone's own role
   * in line with the lock (a restored backup or a reset can't make a pup the owner). Returns true when locked.
   */
  function settleRoles(state, now) {
    if (!state.partner) return false;
    if (!roleLock(state)) {
      const r = roles(state);
      if (r.mode !== "owner-pup") return false;
      state.partner.lock = { owner: r.owner, pup: r.pup, at: now };
    }
    const mine = roleOf(state, state.deviceId);
    if (state.profile.role !== mine) { state.profile.role = mine; touchMember(state, now); }
    return true;
  }

  /** Why this phone's role can't be changed right now, or "" when it can. */
  function roleChangeBlocked(state) {
    return roleLock(state) ? "Roles stay as they are while you're paired. To change them, unlink in Settings and pair again." : "";
  }

  /** Unlinking: the pairing and its role lock go, and this phone goes back to "Just me". */
  function forgetPartner(state, now) {
    state.partner = null;
    state.profile.role = "solo";
    touchMember(state, now);
  }

  /** Whose points an action earns or spends: always the pup in owner/pup mode, otherwise the person acting. */
  function earnerFor(state, by) { const r = roles(state); return r.mode === "owner-pup" ? r.pup : by; }
  /** Whose points this phone shows: the pup's on the owner's phone, otherwise your own. */
  function pointsPerson(state) { return earnerFor(state, state.deviceId); }
  /** In owner/pup mode only the owner sets up tasks and rewards. Alone or as equals, anyone can. */
  function canManage(state, by) { const r = roles(state); return r.mode !== "owner-pup" || r.owner === by; }
  const NOT_OWNER = [{ field: "_", message: "Only the owner can do this. Send a request instead." }];

  // ------------------------------------------------------------ switches: who leads what (2.24.0)
  //
  // When both lead ("equal"), each person leads what they set for the other. So every task, routine, goal and reward is
  // for one of them (`assignee` on a task, `for` on the rest), and the other one leads it, with exactly the rules of
  // owner and pup: the lead sets it, changes it, checks proof, forgives, pauses; the doer does it and can ask. Nobody
  // sets things for themselves, or a switch could give themselves points.

  /** From then on a switch's "missed tasks" and "deductions" agreements do something; before, they had no effect. */
  const SWITCH_SINCE = Date.UTC(2026, 11, 15);

  /** The other person, seen from `id` (null when this isn't one of the two). */
  function otherOf(state, id) {
    const ids = consentMembers(state);
    return ids.length === 2 && ids.includes(id) ? ids.find((x) => x !== id) : null;
  }
  /** Who a task, routine or goal is for. null: as switches, when nothing says who (then both may do it, as before). */
  function doerOf(state, x) {
    const r = roles(state);
    if (r.mode === "owner-pup") return r.pup;
    if (r.mode === "solo") return state.deviceId;
    if (!x) return null;
    const ids = consentMembers(state), who = x.assignee || x.for;
    if (ids.includes(who)) return who;
    const home = x.routineId ? (state.routines || []).find((y) => y.id === x.routineId) : null; // a step is its routine's
    if (home) return doerOf(state, home);
    return otherOf(state, ids.includes(x.createdBy) ? x.createdBy : x.updatedBy); // set by one, so for the other
  }
  /** Who leads it: the owner; as switches, the one it isn't for; on your own, you. */
  function leadOf(state, x) {
    const r = roles(state);
    return r.mode === "owner-pup" ? r.owner : r.mode === "solo" ? state.deviceId : otherOf(state, doerOf(state, x));
  }
  /** May `by` change, pause, remove or decide about this task, routine or goal? */
  function canLead(state, x, by) {
    if (roles(state).mode === "solo") return true;
    const lead = leadOf(state, x);
    return lead === null || lead === by;
  }
  /** Who may ask for a reward: "" for either (as switches, one from before 2.24). */
  function rewardFor(state, r) {
    const m = roles(state);
    if (m.mode !== "equal") return m.mode === "owner-pup" ? m.pup : state.deviceId;
    return r && consentMembers(state).includes(r.for) ? r.for : "";
  }
  function canEditReward(state, r, by) {
    return roles(state).mode === "equal" ? rewardFor(state, r) !== by : canManage(state, by);
  }
  /** What someone adds as a switch is for the other one. */
  function forOther(state, by) { const who = roles(state).mode === "equal" ? otherOf(state, by) : null; return who ? { for: who } : {}; }
  /** As switches: write down who a task is for before "updatedBy" changes (until then that may be what says it). */
  function keepDoer(state, task) {
    if (task.assignee || roles(state).mode !== "equal") return;
    const who = doerOf(state, task);
    if (who) task.assignee = who;
  }
  const NOT_LEAD = [{ field: "_", message: "This one was set for you. Ask to have it changed instead." }];
  function notLead(state) { return roles(state).mode === "equal" ? NOT_LEAD : NOT_OWNER; }

  /**
   * Settle who everything from before 2.24 is for, the same way on both phones: whoever did it last (a repeating task,
   * a routine, a goal's stages), else the one who didn't set it. Owner and pup: what a switch was to do, and is now
   * the owner's, becomes the pup's. No new timestamps: nothing really changed. Returns true when something was settled.
   */
  function settleDoers(state) {
    const r = roles(state);
    let changed = false;
    if (r.mode === "owner-pup") {
      const f = state.tasks.some((t) => t.assignee === r.owner) ? foldLedger(state.ledger) : null;
      if (f) for (const t of state.tasks) if (t.assignee === r.owner && !f.done.has(t.id) && !f.failed.has(t.id)) { t.assignee = r.pup; changed = true; }
      return changed;
    }
    if (r.mode !== "equal") return false;
    const ids = consentMembers(state), known = (id) => ids.includes(id);
    const routines = (state.routines || []).filter((x) => !known(x.for)), goals = (state.goals || []).filter((x) => !known(x.for));
    const tasks = state.tasks.filter((t) => !known(t.assignee));
    if (!tasks.length && !routines.length && !goals.length) return false;
    const last = new Map(), byId = new Map(state.tasks.map((t) => [t.id, t]));
    for (const e of sortLedger(state.ledger)) {
      const who = forOf(e);
      if (!known(who)) continue;
      const t = e.type === "complete" ? byId.get(e.taskId) : null;
      if (t) { last.set("t:" + t.id, who); last.set(t.routineId ? "r:" + t.routineId : "s:" + t.seriesId, who); }
      else if (String(e.id).startsWith("l-gs-")) for (const g of goals) if (e.id.startsWith(`l-gs-${g.id.slice(3)}-`)) last.set("g:" + g.id, who);
    }
    const settle = (x, key, who) => { if (who && x[key] !== who) { x[key] = who; changed = true; } };
    for (const x of routines) settle(x, "for", last.get("r:" + x.id) || doerOf(state, x));
    for (const x of goals) settle(x, "for", last.get("g:" + x.id) || doerOf(state, x));
    const home = new Map((state.routines || []).map((x) => [x.id, x.for]));
    for (const t of tasks) settle(t, "assignee", last.get("t:" + t.id) || (t.routineId ? home.get(t.routineId) : last.get("s:" + t.seriesId)) || doerOf(state, t));
    return changed;
  }

  // ------------------------------------------------------------ ledger

  function sortLedger(ledger) {
    return ledger.slice().sort((a, b) => (a.at - b.at) || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));
  }

  /**
   * Fold the ledger into derived totals. Duplicate completions of a task that is already
   * done (e.g. both partners ticked it while offline) are ignored, as are reopens of a task
   * that is not done, so merged ledgers can never award points twice.
   */
  /** The person whose points a ledger entry counts for. Entries from before 1.4 count for whoever made them. */
  function forOf(e) { return e.for || e.by; }

  /**
   * Done and locked (2.13.7): ticked off by someone other than the person it's for (the owner, or the partner who
   * checked the proof), from 2.13.7 on. Nobody can undo it; a repeating task's next copy opens as usual. Earlier
   * completions keep the old rule, so nothing in the past changes.
   */
  const LOCK_SINCE = Date.UTC(2026, 11, 10);
  function lockedDone(c) { return !!c && c.type === "complete" && c.by !== forOf(c) && c.at >= LOCK_SINCE; }

  function foldLedger(ledger, who) {
    const done = new Map();       // taskId -> complete entry currently in effect (for everyone)
    const failed = new Map();     // taskId -> miss entry in effect: the task is locked
    const handled = new Set();    // taskIds already judged after their deadline (missed, excused or forgiven)
    const sorted = sortLedger(ledger || []);
    // An excuse (paused, or a yellow/red check-in at the deadline) wins over a miss recorded on the other phone.
    const excused = new Set(sorted.filter((e) => e.type === "excuse").map((e) => e.taskId));
    const effective = [];         // complete entries for `who` that were not undone
    let earned = 0, spent = 0, adjusted = 0, redemptions = 0;
    // Points are per person: with `who`, only that person's entries are totalled.
    const mine = (e) => who === undefined || forOf(e) === who;
    for (const e of sorted) {
      if (e.type === "complete") {
        // A missed task is locked: a late tick (say from a phone that hadn't synced yet) earns nothing.
        if (done.has(e.taskId) || failed.has(e.taskId)) continue;
        done.set(e.taskId, e);
        if (mine(e)) { earned += e.points; effective.push(e); }
      } else if (e.type === "reopen") {
        const c = done.get(e.taskId);
        if (!c || lockedDone(c)) continue; // a locked one stays done (an older app may still send a reopen)
        done.delete(e.taskId);
        if (mine(c)) {
          earned -= c.points;
          const idx = effective.lastIndexOf(c); if (idx >= 0) effective.splice(idx, 1);
        }
      } else if (e.type === "redeem") {
        if (mine(e)) { spent += Math.abs(e.points); redemptions++; }
      } else if (e.type === "adjust") {
        if (mine(e)) adjusted += e.points;
      } else if (e.type === "miss") {
        handled.add(e.taskId);
        // Done in time (perhaps on the other phone), excused, or already missed: nothing happens.
        // A miss after a talk ("l-mx-", 2.10.3) counts even though a yellow excused it first.
        if (done.has(e.taskId) || failed.has(e.taskId) || (excused.has(e.taskId) && !String(e.id).startsWith("l-mx-"))) continue;
        failed.set(e.taskId, e);
        if (mine(e)) adjusted += e.points;
      } else if (e.type === "excuse") {
        handled.add(e.taskId);
      } else if (e.type === "forgive") {
        const f = failed.get(e.taskId);
        if (!f) continue;
        failed.delete(e.taskId);
        if (mine(f)) adjusted -= f.points;
      }
    }
    return { done, failed, handled, effective, earned: earned + adjusted, spent, balance: earned + adjusted - spent, redemptions };
  }

  function isDone(state, taskId, folded) {
    return (folded || foldLedger(state.ledger)).done.has(taskId);
  }

  /** Start of the period "Recent activity" is kept for (Infinity: keep nothing, -Infinity: keep it all). */
  function activityCutoff(settings, now) {
    const keep = ACTIVITY_KEEP[settings && settings.activityKeep];
    return keep === undefined || keep === Infinity ? -Infinity : keep === 0 ? Infinity : now - keep;
  }
  /** What "Recent activity" shows: entries newer than the cutoff, newest first. Plain clicks aren't kept (2.8.1). */
  function recentActivity(state, now) {
    const from = activityCutoff(state.settings, now);
    return (state.activity || []).filter((a) => a.at >= from && !(a.type === "clicked" && /^(×\d+)?$/.test(a.text || ""))).sort((a, b) => b.at - a.at);
  }
  /**
   * Forget activity older than the chosen period. Pause and resume marks stay (hidden), because
   * streaks use them to skip paused days. Only this phone's copy changes: partners keep theirs.
   * Returns how many entries were removed.
   */
  function pruneActivity(state, now) {
    const from = activityCutoff(state.settings, now);
    if (from === -Infinity || !Array.isArray(state.activity)) return 0;
    const before = state.activity.length;
    state.activity = state.activity.filter((a) => a.at >= from || a.type === "paused" || a.type === "resumed");
    return before - state.activity.length;
  }

  /**
   * Check-ins this phone lists under "Recent check-ins" (2.13.7): newer than its "Keep for" (settings.checkinsKeep),
   * not removed. Newest first.
   */
  function recentCheckins(state, now) {
    const from = activityCutoff({ activityKeep: state.settings && state.settings.checkinsKeep }, now);
    return (state.checkins || []).filter((c) => !c.deleted && c.at >= from).sort((a, b) => b.at - a.at);
  }
  /**
   * Forget check-ins older than this phone's "Keep for". The last two weeks stay for the coloured dots and the
   * "a yellow or red excuses a miss" rule, and older yellow and red ones stay (not listed) so streaks keep skipping
   * those days. Only this phone's copy changes. Returns how many were removed.
   */
  function pruneCheckins(state, now) {
    const from = activityCutoff({ activityKeep: state.settings && state.settings.checkinsKeep }, now);
    if (from === -Infinity || !Array.isArray(state.checkins)) return 0;
    const keepFrom = Math.min(from, now - 15 * 86400000), before = state.checkins.length;
    state.checkins = state.checkins.filter((c) => c.at >= keepFrom || c.color === "yellow" || c.color === "red");
    return before - state.checkins.length;
  }

  function addActivity(state, entry) {
    state.activity.push({ id: newId("a"), at: entry.at, by: entry.by, type: entry.type, ref: entry.ref || "", text: cleanText(entry.text, 140) });
    if (state.activity.length > LIMITS.activity) state.activity.splice(0, state.activity.length - LIMITS.activity);
  }

  // ------------------------------------------------------------ tasks

  /** Validate user input for a task. Returns { ok, value, errors }. */
  function validateTaskInput(input, opts) {
    const strict = !!(opts && opts.strict);
    const errors = [];
    const title = cleanText(input && input.title, LIMITS.title);
    if (!title) errors.push({ field: "title", message: "Give the task a name." });
    if (strict && String(input.title || "").length > LIMITS.title) errors.push({ field: "title", message: "Title is too long." });
    let due = input && input.due;
    if (!parseLocal(due)) errors.push({ field: "due", message: "Choose a valid date and time." });
    let points = Number(input && input.points);
    if (strict) {
      if (!Number.isInteger(points) || points < 0 || points > LIMITS.pointsMax) errors.push({ field: "points", message: `Points must be 0–${LIMITS.pointsMax}.` });
    } else points = clampInt(points, 0, LIMITS.pointsMax, 0);
    const note = cleanText(input && input.note, LIMITS.note);
    if (strict && String((input && input.note) || "").length > LIMITS.note) errors.push({ field: "note", message: "Note is too long." });
    const repeat = normalizeRepeat(input && input.repeat, due);
    if (!repeat) errors.push({ field: "repeat", message: "Repeat settings are not valid." });
    // The first date is one the task repeats on (2.10.2): weekly on Fridays starts on a Friday, weekdays not on a weekend.
    // Only for a task being created or edited (opts.align), never one loaded or synced: that would move it silently.
    if (opts && opts.align && repeat && parseLocal(due)) {
      const aligned = alignToRepeat(due, repeat);
      if (aligned !== due) { due = aligned; repeat.start = aligned.slice(0, 10); }
    }
    if (repeat && repeat.until && parseLocal(due) && repeat.until < due.slice(0, 10)) errors.push({ field: "until", message: "End date must be on or after the due date." });
    const rawProof = input && input.proof;
    const proof = normalizeProof(rawProof);
    if (strict && rawProof !== undefined && rawProof !== null && (!isObj(rawProof) || !Number.isInteger(rawProof.photos) || rawProof.photos < 0 || rawProof.photos > LIMITS.proofPhotosMax || typeof rawProof.voice !== "boolean")) {
      errors.push({ field: "proof", message: "Proof settings are not valid." });
    }
    // Can't be done before (2.16.0): a local date and time; empty or missing means any time.
    const rawNb = input && input.notBefore;
    const notBefore = typeof rawNb === "string" && rawNb ? rawNb : "";
    if (rawNb !== undefined && rawNb !== null && rawNb !== "" && (typeof rawNb !== "string" || !parseLocal(rawNb))) errors.push({ field: "notBefore", message: "Choose a valid date and time." });
    else if (!strict && notBefore && parseLocal(due) && toMillis(notBefore) > toMillis(due)) {
      errors.push({ field: "notBefore", message: "It has to open before it's due." });
    }
    // A walking route (2.19.0): the path to walk, checked by GPS while walking it.
    let route = null;
    const rawRoute = input && input.route;
    if (rawRoute !== undefined && rawRoute !== null) {
      route = normalizeRoute(rawRoute);
      if (!route) errors.push({ field: "route", message: "The route isn't valid. Record or import it again." });
    }
    // A step goal (2.20.0): counted by the phone's step counter while the one doing it counts.
    let steps = null;
    const rawSteps = input && input.steps;
    if (rawSteps !== undefined && rawSteps !== null) {
      steps = normalizeStepGoal(rawSteps);
      if (!steps) errors.push({ field: "steps", message: `Choose a step goal from ${STEPS.min.toLocaleString("en-US")} to ${STEPS.max.toLocaleString("en-US")}.` });
      else if (route) errors.push({ field: "steps", message: "A task is either a walking route or a step goal, not both." });
    }
    return { ok: errors.length === 0, errors, value: { title, due, points, note, repeat, proof, ...(notBefore ? { notBefore } : {}), ...(route ? { route } : {}), ...(steps ? { steps } : {}) } };
  }

  /** What a task needs handed in before it counts: { photos: how many, voice: a recording }, or null. */
  function normalizeProof(p) {
    if (!isObj(p)) return null;
    const photos = clampInt(p.photos, 0, LIMITS.proofPhotosMax, 0), voice = p.voice === true;
    return photos || voice ? { photos, voice } : null;
  }

  function findTask(state, id) { return state.tasks.find((t) => t.id === id && !t.deleted) || null; }

  /** When a task is due without a short pause (2.21.0: `dueFrom` keeps the deadline it had before). */
  function usualDue(t) { return t.dueFrom || t.due; }

  /** When a task's deadline was set: when it was made, or when its deadline was last moved (2.13.3). */
  function dueSetAt(t) { return Number.isFinite(t.dueSetAt) ? t.dueSetAt : Number.isFinite(t.createdAt) ? t.createdAt : 0; }

  /**
   * A task whose deadline had already passed when it was set (2.13.3): an owner picked a time that was over, or a
   * routine was made or changed after that day's time. It can still be done, but it isn't late and is never missed.
   * A routine step goes by its routine: steps set out late only because no phone was open stay missable.
   */
  function setOutLate(state, t) {
    const due = toMillis(t && t.due);
    if (!Number.isFinite(due)) return false;
    if (t.routineId) {
      const r = (state.routines || []).find((x) => x.id === t.routineId);
      return !!r && due <= (r.updatedAt || 0) && (t.createdAt || 0) >= due;
    }
    return dueSetAt(t) >= due;
  }

  /** A repeating task whose first deadline is already over starts at its next one instead (2.13.3). */
  function firstDueFrom(value, now) {
    if (!value.repeat || value.repeat.freq === "none" || !(toMillis(value.due) <= now)) return value.due;
    return nextDue({ due: value.due, repeat: value.repeat }, now) || value.due;
  }

  function addTask(state, input, ctx) {
    if (!canManage(state, ctx.by)) return { ok: false, errors: NOT_OWNER };
    const v = validateTaskInput(input, { align: true });
    if (!v.ok) return { ok: false, errors: v.errors };
    const r = roles(state);
    v.value.due = firstDueFrom(v.value, ctx.now);
    const task = { id: newId("t"), ...v.value, ...(r.mode === "owner-pup" ? { assignee: r.pup } : r.mode === "equal" ? { assignee: otherOf(state, ctx.by) } : {}), seriesId: newId("s"), dueSetAt: ctx.now, createdAt: ctx.now, updatedAt: ctx.now, updatedBy: ctx.by, deleted: false };
    state.tasks.push(task);
    addActivity(state, { at: ctx.now, by: ctx.by, type: "task-added", ref: task.id, text: task.title });
    return { ok: true, task };
  }

  /**
   * Edit a task. Editing never changes points already earned: completions keep the point
   * value recorded at the time they happened. Changing the due date simply replaces the
   * reminder (reminders are recomputed from scratch after every change).
   */
  function updateTask(state, id, input, ctx) {
    if (!canManage(state, ctx.by)) return { ok: false, errors: NOT_OWNER };
    const task = findTask(state, id);
    if (!task) return { ok: false, errors: [{ field: "id", message: "Task not found." }] };
    if (!canLead(state, task, ctx.by)) return { ok: false, errors: notLead(state) };
    const lock = editLock(state, task, ctx.now);
    if (lock) return { ok: false, reason: lock, errors: [{ field: "_", message: lock === "done" ? "This task is done, so it can't be changed." : "The next one hasn't opened yet. You can change it once it opens." }] };
    const v = validateTaskInput(input, { align: true });
    if (!v.ok) return { ok: false, errors: v.errors };
    const startChanged = task.due.slice(0, 10) !== v.value.due.slice(0, 10) || (task.repeat && task.repeat.freq) !== v.value.repeat.freq;
    if (!startChanged && task.repeat && task.repeat.start && !(input.repeat && input.repeat.start)) v.value.repeat.start = task.repeat.start;
    const moved = v.value.due !== task.due;
    if (moved) { v.value.due = firstDueFrom(v.value, ctx.now); delete task.dueFrom; }
    if (!v.value.notBefore) delete task.notBefore; // the lock was taken off
    if (input && input.route === null) delete task.route; // the route was taken off (2.19.0)
    if (input && input.steps === null) delete task.steps; // the step goal was taken off (2.20.0)
    keepDoer(state, task);
    Object.assign(task, v.value, { updatedAt: nextStamp(task.updatedAt, ctx.now), updatedBy: ctx.by }, moved ? { dueSetAt: ctx.now } : {});
    addActivity(state, { at: ctx.now, by: ctx.by, type: "task-edited", ref: task.id, text: task.title });
    return { ok: true, task };
  }

  /**
   * Why a task can't be edited right now (2.13.8), or "": "done" once it's done (a pup's own tick can be undone
   * first; a locked one never), "not-yet" for a repeating task's next copy until it opens. folded: optional.
   */
  function editLock(state, task, now, folded) {
    if (!task) return "";
    const f = folded || foldLedger(state.ledger);
    if (f.done.has(task.id)) return "done";
    return seriesOpensAt(state, task, f) > now ? "not-yet" : ""; // a "can't be done before" can still be edited (2.16.0)
  }

  /** Soft delete (a tombstone is needed for sync). Points already earned stay earned. */
  function deleteTask(state, id, ctx) {
    if (!canManage(state, ctx.by)) return { ok: false, errors: NOT_OWNER };
    const task = findTask(state, id);
    if (!task) return { ok: false };
    if (!canLead(state, task, ctx.by)) return { ok: false, errors: notLead(state) };
    keepDoer(state, task);
    task.deleted = true; task.updatedAt = nextStamp(task.updatedAt, ctx.now); task.updatedBy = ctx.by;
    addActivity(state, { at: ctx.now, by: ctx.by, type: "task-deleted", ref: task.id, text: task.title });
    return { ok: true, task };
  }

  function completeTask(state, id, ctx) {
    const task = findTask(state, id);
    if (!task) return { ok: false, reason: "missing" };
    const folded = foldLedger(state.ledger);
    if (folded.done.has(id)) return { ok: false, reason: "already-done" };
    // Locked once missed, unless a "Done" was tapped on a widget or notification before the deadline (ctx.tapped:
    // the tap's time). In the app it stays locked even if the phone's clock is set back (2.10.2).
    if (folded.failed.has(id) && (!ctx.tapped || ctx.now >= folded.failed.get(id).at)) return { ok: false, reason: "missed" };
    // The next copy of a repeating task waits for its day (2.10.1).
    const opens = opensAt(state, task, folded);
    if (opens && ctx.now < opens) return { ok: false, reason: "not-yet", opensAt: opens };
    // A task that needs proof is done when its proof is approved; only an owner can tick it straight away.
    if (needsProof(task) && !ctx.proofOk && !canSkipProof(state, ctx.by, task)) return { ok: false, reason: "proof" };
    const pend = pendingSubmission(state, id);
    if (pend && !ctx.proofOk) closeSubmission(pend, "approved", "", ctx);
    // The points go to the one the task is for, even when the one who leads ticks it on their behalf.
    // After an undo, the new tick goes after it in the ledger even if this phone's clock is behind the undo's (2.14.2).
    const lastUndo = state.ledger.reduce((m, e) => (e.type === "reopen" && e.taskId === id && e.at > m ? e.at : m), -Infinity);
    state.ledger.push({ id: newId("l"), type: "complete", taskId: id, title: task.title, points: task.points, at: lastUndo > -Infinity ? nextStamp(lastUndo, ctx.now) : ctx.now, by: ctx.by, for: doerOf(state, task) || ctx.earner || earnerFor(state, ctx.by), due: task.due });
    addActivity(state, { at: ctx.now, by: ctx.by, type: "task-completed", ref: id, text: task.title });
    const next = addNextOccurrence(state, task, ctx);
    return { ok: true, next, points: task.points };
  }

  /**
   * When a task can be done: the later of its "can't be done before" (2.16.0, set by whoever made it) and, for the
   * next copy of a repeating task, seriesOpensAt. 0 = any time. folded: foldLedger(ledger), optional.
   */
  function opensAt(state, task, folded) {
    if (!task) return 0;
    const nb = task.notBefore ? toMillis(task.notBefore) : 0;
    return Math.max(seriesOpensAt(state, task, folded), Number.isFinite(nb) ? nb : 0);
  }

  /**
   * When a repeating task's next copy can be done (2.10.1): from the day after the one before it was due (or done,
   * if later), and never later than the start of its own day. Finishing today's daily task doesn't let tomorrow's be
   * ticked straight away. 0 = any time (a one-off task, or the first of a series). folded: foldLedger(ledger), optional.
   */
  function seriesOpensAt(state, task, folded) {
    if (!task) return 0;
    const due = toMillis(task.due);
    if (!Number.isFinite(due)) return 0;
    // A routine step (tomorrow's are set out a day ahead, 2.10.2) opens on its own day.
    if (task.routineId) { const d = new Date(due); return new Date(d.getFullYear(), d.getMonth(), d.getDate()).getTime(); }
    if (!task.seriesId || !task.repeat || task.repeat.freq === "none") return 0;
    let prev = null;
    for (const t of state.tasks || []) {
      if (t.deleted || t.id === task.id || t.seriesId !== task.seriesId) continue;
      const d = toMillis(t.due);
      if (Number.isFinite(d) && d < due && (!prev || d > prev.d)) prev = { t, d };
    }
    if (!prev) return 0;
    const f = folded || foldLedger(state.ledger);
    const doneEntry = f.done.get(prev.t.id);
    const after = Math.max(prev.d, doneEntry ? doneEntry.at : 0);
    const a = new Date(after), own = new Date(due);
    return Math.min(new Date(a.getFullYear(), a.getMonth(), a.getDate() + 1).getTime(), new Date(own.getFullYear(), own.getMonth(), own.getDate()).getTime());
  }

  /** A routine's next occurrence after this one is done or missed (unless it already exists). */
  function addNextOccurrence(state, task, ctx) {
    const nd = nextDue({ ...task, due: usualDue(task) }, ctx.now); // a short pause (2.21.0) moved only this copy
    if (!nd || state.tasks.some((t) => !t.deleted && t.seriesId === task.seriesId && t.due === nd)) return null;
    keepDoer(state, task);
    const { yellow, yellowAt, notBefore, dueFrom, ...base } = task; // a decision after a yellow, and a "can't be done before", were about this copy only
    const next = { ...base, id: newId("t"), due: nd, repeat: { ...task.repeat, days: (task.repeat.days || []).slice() }, dueSetAt: ctx.now, createdAt: ctx.now, updatedAt: ctx.now, updatedBy: ctx.by, deleted: false };
    state.tasks.push(next);
    return next;
  }

  // ------------------------------------------------------------ missed tasks (agreed in advance)

  /**
   * As switches, agreements about missed tasks and deductions did nothing before 2.24.0. One made then only counts once
   * both have agreed to it again: nobody loses points by an update.
   */
  function switchReady(state, a) {
    if (roles(state).mode !== "equal" || !["missed", "deduction"].includes(a.kind)) return true;
    const c = a.consents || {};
    return consentMembers(state).every((id) => c[id] && c[id].yes && c[id].at >= SWITCH_SINCE);
  }

  /** The "missed tasks" agreement in effect, if both people agreed to it. Its points are taken per missed task. */
  function missedAgreement(state, now) {
    return (state.agreements || []).filter((a) => !a.deleted && a.kind === "missed" && agreementStatus(state, a, now).active && switchReady(state, a))
      .sort((x, y) => y.updatedAt - x.updatedAt)[0] || null;
  }

  /** When the agreement took effect: the moment the last person agreed to its current wording. */
  function agreedSince(state, a) {
    const c = a.consents || {};
    return Math.max(0, ...consentMembers(state).map((id) => (c[id] && c[id].v === a.updatedAt && c[id].yes ? c[id].at : 0)));
  }

  /** Whose points a missed task costs: whoever it's for (the pup; as switches since 2.24.0, the one who does it). */
  function missTarget(state, task) { return doerOf(state, task); }

  /**
   * A task due while its person is paused, or within a day of their red check-in, never counts as missed. Within a day
   * of a yellow one it doesn't either, unless the owner (or, as equals, the partner) said it's still due after that
   * yellow (2.10.3: yellow means "slow down and talk", the other person decides what still needs doing).
   */
  function missExcused(state, who, missAt, now, task) {
    const m = state.members && state.members[who];
    if (who === state.deviceId ? state.settings.paused : !!(m && m.paused)) return "paused";
    const near = nearCheckins(state, who, missAt, now);
    if (near.some((c) => c.color === "red")) return "called red";
    const decided = task && task.yellow === "due" ? (task.yellowAt || 0) : -1;
    return near.some((c) => c.at > decided) ? "checked in yellow" : "";
  }
  /** Someone's yellow and red check-ins from a day before a deadline up to now. */
  function nearCheckins(state, who, missAt, now) {
    return (state.checkins || []).filter((c) => !c.deleted && c.by === who && (c.color === "yellow" || c.color === "red") && c.at > missAt - 86400000 && c.at <= now);
  }

  // ------------------------------------------------------------ after a yellow check-in (2.10.3)
  const YELLOW_CHOICES = ["", "due", "wait"];
  /** Who decides about tasks after `who`'s yellow: the owner, or as equals the other partner. Never yourself. */
  function canDecideYellow(state, by, who) {
    const r = roles(state);
    if (r.mode === "owner-pup") return by === r.owner && who === r.pup;
    return r.mode === "equal" && !!state.partner && by !== who && [state.deviceId, state.partner.deviceId].includes(by);
  }
  /**
   * A task's state after its person's yellow check-in, for a tag: "due" (still due), "wait" (can wait), "pending" (the
   * other person hasn't decided yet; excused until they do), or "".
   */
  function yellowStatus(state, t, now) {
    if (!t || t.deleted || !state.partner || !missedAgreement(state, now)) return "";
    const who = missTarget(state, t), missAt = toMillis(t.due) + MISS_GRACE_MS;
    if (!who || !Number.isFinite(missAt)) return "";
    const near = nearCheckins(state, who, missAt, now);
    if (!near.length || near.some((c) => c.color === "red")) return "";
    if (t.yellow && !near.some((c) => c.at > (t.yellowAt || 0))) return t.yellow;
    const r = roles(state);
    return r.mode === "solo" ? "" : "pending";
  }

  /**
   * What waits for `me` to decide after a partner's yellow check-in (only with a missed-tasks agreement, since
   * otherwise a miss costs nothing): `decide`, their tasks due within a day of it that aren't done yet; `review`,
   * tasks a yellow already excused in the last week. Each: { task, checkin }.
   */
  function yellowBoard(state, me, now) {
    const out = { decide: [], review: [] };
    if (!state.partner || !missedAgreement(state, now)) return out;
    const folded = foldLedger(state.ledger);
    for (const t of state.tasks) {
      if (t.deleted || folded.done.has(t.id) || folded.failed.has(t.id)) continue;
      const who = missTarget(state, t);
      if (!who || !canDecideYellow(state, me, who)) continue;
      const missAt = toMillis(t.due) + MISS_GRACE_MS;
      if (!Number.isFinite(missAt)) continue;
      const exc = state.ledger.find((e) => e.id === "l-exc-" + t.id);
      if (exc && (now - exc.at > 7 * 86400000 || !/yellow/.test(exc.title || ""))) continue;
      if (!exc && (folded.handled.has(t.id) || missAt <= now)) continue;
      const near = nearCheckins(state, who, missAt, exc ? exc.at : now);
      if (near.some((c) => c.color === "red")) continue;
      // Waiting for a decision: a yellow newer than the last one decided about (a new yellow, a new talk).
      const fresh = near.filter((c) => !t.yellow || c.at > (t.yellowAt || 0));
      if (!fresh.length) continue;
      (exc ? out.review : out.decide).push({ task: t, checkin: fresh[fresh.length - 1] });
    }
    out.decide.sort((a, b) => toMillis(a.task.due) - toMillis(b.task.due));
    out.review.sort((a, b) => toMillis(a.task.due) - toMillis(b.task.due));
    return out;
  }
  /**
   * The decision after a yellow: still due (the yellow doesn't excuse it; if it already did, it now counts as missed,
   * with the agreed points, unless it was done since) or it can wait (excused, nothing more happens).
   */
  function decideYellow(state, taskId, due, ctx) {
    const t = state.tasks.find((x) => x.id === taskId && !x.deleted);
    if (!t) return { ok: false, reason: "That task is gone." };
    keepDoer(state, t);
    const who = missTarget(state, t);
    if (!who || !canDecideYellow(state, ctx.by, who)) return { ok: false, reason: roles(state).mode === "equal" ? "The one who set it decides this." : "Only their owner decides this." };
    t.yellow = due ? "due" : "wait"; t.yellowAt = ctx.now;
    t.updatedAt = Math.max(ctx.now, t.updatedAt + 1); t.updatedBy = ctx.by;
    let points = 0;
    const folded = foldLedger(state.ledger);
    const a = missedAgreement(state, ctx.now);
    if (due && a && state.ledger.some((e) => e.id === "l-exc-" + t.id) && !folded.done.has(t.id) && !folded.failed.has(t.id)
      && !state.ledger.some((e) => e.id === "l-mx-" + t.id)) {
      points = Math.min(a.points, Math.max(0, foldLedger(state.ledger, who).balance));
      state.ledger.push({ id: "l-mx-" + t.id, type: "miss", taskId: t.id, title: cleanText(`⏰ Missed (after talking): ${t.title}`, 140), points: points ? -points : 0, at: ctx.now, by: ctx.by, for: who, due: t.due });
    }
    addActivity(state, { at: ctx.now, by: ctx.by, type: due ? "task-still-due" : "task-can-wait", ref: t.id, text: t.title });
    return { ok: true, missed: points > 0 || state.ledger.some((e) => e.id === "l-mx-" + t.id), points };
  }

  // ------------------------------------------------------------ a request still waiting at the deadline (2.21.0)

  /** Is this request (to pause, change or take off) about this task, or about its routine or series? */
  function askCovers(state, q, t) {
    if (q.routineId) return t.routineId === q.routineId && (!q.minutes || usualDue(t).slice(0, 10) === dateKey(new Date(q.at)));
    if (!q.taskId) return false;
    if (q.taskId === t.id) return true;
    const about = !q.minutes && t.seriesId && state.tasks.find((x) => x.id === q.taskId); // a short pause is about one copy
    return !!about && about.seriesId === t.seriesId;
  }

  /**
   * What requests sent before a task's deadline mean for counting it as missed:
   * - wait: one isn't answered yet, so the task isn't missed (a routine step waits until its day is over);
   * - excuse: never missed: its pause was approved too late to move it, or its day ended before an answer;
   * - until: answered after the deadline with "no" (or "I'll change it"): there's an hour left to still do it.
   * A request sent after the deadline, or taken back, changes nothing.
   */
  function askHold(state, t, now) {
    const out = { wait: false, excuse: false, until: 0 }, due = toMillis(t.due);
    if (!Number.isFinite(due)) return out;
    const missAt = due + MISS_GRACE_MS, d = new Date(due), who = missTarget(state, t);
    const dayEnd = t.routineId ? new Date(d.getFullYear(), d.getMonth(), d.getDate() + 1).getTime() : Infinity;
    for (const q of state.requests || []) {
      if (q.deleted || !q.change || !(q.at <= missAt) || q.by !== who || !askCovers(state, q, t)) continue;
      if (q.status === "pending") { if (now >= dayEnd) out.excuse = true; else out.wait = true; }
      else if ((q.status === "approved" || q.status === "declined") && q.updatedBy === q.to && q.updatedAt >= missAt) {
        if (q.updatedAt >= dayEnd || (q.status === "approved" && q.change === "pause")) out.excuse = true;
        else out.until = Math.max(out.until, q.updatedAt + ASK_GRACE_MS);
      }
    }
    return out;
  }

  const ASK_EXCUSE = "Waiting for an answer: ";
  /** Excused only because a request was waiting (not by a pause or check-in, and not forgiven): a "no" can still count. */
  function excusedByAsk(state, taskId) {
    return state.ledger.some((e) => e.id === "l-exc-" + taskId && String(e.title || "").startsWith(ASK_EXCUSE))
      && !state.ledger.some((e) => e.taskId === taskId && (e.type === "forgive" || e.id === "l-mx-" + taskId));
  }

  /**
   * A miss the other phone recorded before it heard about a request sent in time is taken back (points too). Only for
   * a day after the deadline, so an old miss can't be undone with a request dated back.
   */
  function settleAsks(state, ctx) {
    for (const [taskId, miss] of foldLedger(state.ledger).failed) {
      if (miss.id !== "l-miss-" + taskId || ctx.now - miss.at > MISSED_SHOW_MS || state.ledger.some((e) => e.id === "l-exc-" + taskId)) continue;
      const t = state.tasks.find((x) => x.id === taskId && !x.deleted);
      if (!t) continue;
      const h = askHold(state, t, ctx.now);
      if (!h.wait && !h.excuse && !(h.until > ctx.now)) continue;
      state.ledger.push({ id: "l-exc-" + taskId, type: "excuse", taskId, title: cleanText(ASK_EXCUSE + t.title, 140), points: 0, at: miss.at, by: ctx.by, for: forOf(miss), due: t.due });
    }
  }

  /**
   * One minute after the deadline, an unfinished task is missed: it is locked, the agreed points come off
   * (never below zero), and a routine moves on to its next occurrence. Only with an active "missed"
   * agreement, only for tasks due after it was agreed, and never while the person is paused or after
   * their yellow/red check-in (then the task is excused and stays open). Either phone may record it; the
   * ledger ids are fixed per task, so both phones end up with the same result. Returns the missed entries.
   * Not while a request about it, sent before the deadline, waits for an answer (2.21.0, askHold).
   */
  function processMissed(state, ctx) {
    settleHandIns(state, ctx);
    settleAsks(state, ctx);
    const a = missedAgreement(state, ctx.now);
    if (!a) return [];
    const since = agreedSince(state, a);
    const out = [];
    const due = state.tasks.filter((t) => !t.deleted && Number.isFinite(toMillis(t.due)))
      .filter((t) => { const d = toMillis(t.due); return d >= since && d + MISS_GRACE_MS <= ctx.now; })
      .sort((x, y) => toMillis(x.due) - toMillis(y.due));
    for (const t of due) {
      const folded = foldLedger(state.ledger);
      const asked = folded.handled.has(t.id) && !folded.failed.has(t.id) && excusedByAsk(state, t.id);
      if (folded.done.has(t.id) || (folded.handled.has(t.id) && !asked) || handedInOnTime(state, t)) continue;
      if (setOutLate(state, t)) continue; // its deadline was over before it was set: it couldn't be met (2.13.3)
      const who = missTarget(state, t);
      if (!who) continue;
      const hold = askHold(state, t, ctx.now);
      if (hold.wait || hold.until > ctx.now || (asked && hold.excuse)) continue;
      const at = Math.max(toMillis(t.due) + MISS_GRACE_MS, hold.until);
      const why = hold.excuse ? "a request was waiting" : missExcused(state, who, at, ctx.now, t);
      if (why) {
        if (asked) continue;
        state.ledger.push({ id: "l-exc-" + t.id, type: "excuse", taskId: t.id, title: cleanText(`Excused (${why}): ${t.title}`, 140), points: 0, at, by: ctx.by, for: who, due: t.due });
        continue;
      }
      const cost = Math.min(a.points, Math.max(0, foldLedger(state.ledger, who).balance));
      // After an excuse only an "l-mx-" miss counts (see foldLedger).
      const e = { id: (asked ? "l-mx-" : "l-miss-") + t.id, type: "miss", taskId: t.id, title: cleanText(`⏰ Missed: ${t.title}`, 140), points: cost ? -cost : 0, at, by: ctx.by, for: who, due: t.due };
      state.ledger.push(e);
      addActivity(state, { at, by: who, type: "task-missed", ref: t.id, text: cost ? `${t.title} (−${cost} pts)` : t.title });
      addNextOccurrence(state, t, ctx);
      out.push(e);
    }
    return out;
  }

  /** Who may forgive a missed task: whoever leads it (the owner; as switches, the one it isn't for); on your own, you. */
  function canForgive(state, by, task) {
    const r = roles(state);
    return r.mode === "owner-pup" ? r.owner === by : r.mode === "solo" || (!!task && leadOf(state, task) === by);
  }

  /**
   * Undo a miss: the points come back and the task can be done again (late). It won't be missed again. With `asDone`
   * (2.21.0) it's ticked off at once instead and earns its points, as if it had been done.
   */
  function forgiveMiss(state, taskId, ctx, asDone) {
    const f = foldLedger(state.ledger).failed.get(taskId);
    const task = state.tasks.find((t) => t.id === taskId);
    if (!canForgive(state, ctx.by, task)) return { ok: false, reason: roles(state).mode === "equal" ? "Only the one who set it can forgive a missed task." : "Only the owner can forgive a missed task." };
    if (!f || !task) return { ok: false, reason: "That task isn't missed." };
    if (asDone && needsProof(task) && !canSkipProof(state, ctx.by, task)) return { ok: false, reason: "This one needs proof. Forgive it so it opens again, then hand it in." };
    const when = Math.max(ctx.now, f.at);
    state.ledger.push({ id: newId("l-fg"), type: "forgive", taskId, title: cleanText(`Forgiven: ${task.title}`, 140), points: f.points ? -f.points : 0, at: when, by: ctx.by, for: forOf(f) });
    addActivity(state, { at: ctx.now, by: ctx.by, type: "task-forgiven", ref: taskId, text: task.title });
    const done = asDone ? completeTask(state, taskId, { ...ctx, now: when + 1 }) : null;
    return { ok: true, points: -f.points, done: !!(done && done.ok), earned: done && done.ok ? done.points : 0 };
  }

  // ------------------------------------------------------------ proof: photos / a voice recording

  function needsProof(task) { return !!(task && ((task.proof && (task.proof.photos > 0 || task.proof.voice)) || task.route || task.steps)); }

  function proofLabel(p) {
    if (!p) return "";
    const parts = [];
    if (p.photos) parts.push(p.photos === 1 ? "a photo" : `${p.photos} photos`);
    if (p.voice) parts.push("a voice recording");
    return parts.join(" + ");
  }

  /** Who checks a hand-in: the owner in owner/pup mode, the other person as equals, nobody on your own. */
  function proofReviewer(state, sub) {
    const r = roles(state);
    if (r.mode === "owner-pup") return r.owner;
    if (r.mode === "equal") return consentMembers(state).find((id) => id !== sub.by) || null;
    return null;
  }

  function canReviewProof(state, sub, by) {
    const rv = proofReviewer(state, sub);
    return !!rv && rv === by && sub.by !== by;
  }

  /** The newest hand-in for a task (any status), or null. */
  function latestSubmission(state, taskId) {
    let best = null;
    for (const x of state.submissions || []) {
      if (x.deleted || x.taskId !== taskId) continue;
      if (!best || x.at > best.at || (x.at === best.at && x.id > best.id)) best = x;
    }
    return best;
  }

  function pendingSubmission(state, taskId) {
    const x = latestSubmission(state, taskId);
    return x && x.status === "pending" ? x : null;
  }

  /** Handed in by the deadline (and not taken back): such a task is never counted as missed, even if it's sent back. */
  function handedInOnTime(state, task) {
    const limit = toMillis(task.due) + MISS_GRACE_MS;
    return (state.submissions || []).some((x) => !x.deleted && x.taskId === task.id && x.status !== "withdrawn" && x.at <= limit);
  }

  /** Who hands in proof: the one the task is for. */
  function canHandIn(state, task, by) { return (doerOf(state, task) || by) === by; }

  /** Only the one who leads it (the owner; as switches, the one it isn't for) may tick a proof task without a hand-in. */
  function canSkipProof(state, by, task) {
    const r = roles(state);
    return r.mode === "owner-pup" ? r.owner === by : r.mode === "equal" && !!task && leadOf(state, task) === by;
  }

  function closeSubmission(sub, status, reply, ctx) {
    sub.status = status;
    sub.reply = cleanText(reply, LIMITS.proofNote);
    sub.reviewedAt = ctx.now; sub.reviewedBy = ctx.by;
    sub.updatedAt = Math.max(ctx.now, sub.updatedAt + 1); sub.updatedBy = ctx.by;
  }

  /**
   * Hand in proof for a task: photo ids and/or a recording id (the files stay on this phone and are fetched
   * by the partner's phone over the paired Wi-Fi link). It then waits for the owner (or, as equals, the
   * other person) to approve it. On your own, handing it in completes the task.
   */
  function submitProof(state, taskId, input, ctx) {
    const no = (message) => ({ ok: false, errors: [{ field: "_", message }] });
    const task = findTask(state, taskId);
    if (!task) return no("That task is gone.");
    if (!needsProof(task)) return no("This task doesn't need proof.");
    if (!canHandIn(state, task, ctx.by)) return no(roles(state).mode === "equal" ? "The one it's for hands in the proof." : "The pup hands in proof for their own tasks.");
    const folded = foldLedger(state.ledger);
    if (folded.done.has(taskId)) return no("This task is already done.");
    if (folded.failed.has(taskId)) return no("This task was missed, so it's locked.");
    const opens = opensAt(state, task, folded);
    if (opens && ctx.now < opens) return no("This one isn't open yet: it can be done from " + new Date(opens).toDateString() + ".");
    if (pendingSubmission(state, taskId)) return no("This is already waiting to be checked.");
    const i = input || {};
    const photos = Array.from(new Set((Array.isArray(i.photos) ? i.photos : []).filter((x) => typeof x === "string" && PHOTO_ID_RE.test(x))));
    if (photos.length > LIMITS.proofPhotosMax) return no(`Up to ${LIMITS.proofPhotosMax} photos.`);
    const audio = typeof i.audio === "string" && AUDIO_ID_RE.test(i.audio) ? i.audio : "";
    const short = (task.proof ? task.proof.photos : 0) - photos.length;
    if (short > 0) return no(short === 1 ? "Add one more photo." : `Add ${short} more photos.`);
    if (task.proof && task.proof.voice && !audio) return no("Record your voice message first.");
    // A route task (2.19.0) is handed in with the walk: one this person walked for this task, finished or stopped.
    let walk = null;
    if (task.route || task.steps) { // a step goal (2.20.0) is handed in with its count the same way
      walk = (state.walks || []).find((w) => w.id === i.walkId && !w.deleted && w.by === ctx.by && w.taskId === taskId);
      if (!walk) return no(task.steps ? "Count your steps first." : "Walk the route first.");
    }
    const sub = {
      id: newId("pf"), taskId, title: task.title, at: ctx.now, by: ctx.by, photos, audio, note: cleanText(i.note, LIMITS.proofNote),
      ...(walk ? { walkId: walk.id } : {}),
      status: "pending", reply: "", reviewedAt: 0, reviewedBy: "", updatedAt: ctx.now, updatedBy: ctx.by, deleted: false
    };
    state.submissions = trimNewest((state.submissions || []).concat([sub]), LIMITS.submissions);
    addActivity(state, { at: ctx.now, by: ctx.by, type: "proof-sent", ref: taskId, text: task.title });
    // Counts by itself (2.19.0): a route task set to count once enough of it was walked, honestly.
    if (!proofReviewer(state, sub) || (walk && walkCounts(task, walk))) {
      closeSubmission(sub, "approved", "", ctx);
      const c = completeTask(state, taskId, { ...ctx, proofOk: true });
      return { ok: true, submission: sub, completed: c.ok, points: c.points, next: c.next };
    }
    return { ok: true, submission: sub, completed: false };
  }

  // ------------------------------------------------------------ walking routes (2.19.0)
  //
  // A route is the path to walk: points as whole numbers of 1/100 000 degree ([lat, lng], about a metre), at most
  // LIMITS.routePoints, plus its length, how far off it still counts as on it ("corridor", metres) and, optionally, the
  // share walked at which the walk counts by itself ("auto", %; 0 = the one who set it checks). The walk is measured on
  // the walker's phone from its GPS fixes, all here so it can be tested: the same fixes always give the same result.

  const ROUTE_CORRIDORS = [25, 40, 60, 100];
  const WALK = {
    piece: 25,          // the route is split into pieces this long; each is ticked when passed close by
    badAccuracy: 50,    // fixes less accurate than this (m) are ignored
    offMs: 30000,       // off the route only counts after this long in a row…
    offExtra: 20,       // …and this far beyond the corridor (m) at its furthest
    endRadius: 30,      // within this of the end (m) is "at the finish"
    finishPct: 80,      // the finish counts once this much of the route was walked (a loop starts at its end)
    fastKmh: 15,        // faster than this over a minute isn't walking (running is fine; a bike or a car isn't)
    gapMs: 60000,       // no GPS for longer than this is a gap
    // Steps (2.20.0): moving this far in a straight line with fewer steps than one per maxStride metres isn't on foot.
    stepStretch: 250,
    maxStride: 3
  };
  /**
   * What to warn about before a walk or recording starts (2.23.2), worst first: [{ kind, sure }…]. power comes from the
   * phone (WalkService.power); told = the kinds already shown. What will stop it for sure is said every time; what only
   * might ("optimized" is the normal setting, and most phones keep GPS on while saving power) once.
   */
  function walkPowerWarnings(power, told) {
    if (!isObj(power)) return [];
    const seen = Array.isArray(told) ? told : [], out = [];
    if (power.battery === "restricted") out.push({ kind: "restricted", sure: true });
    if (power.saver === true) {
      if (power.saverGps === true) out.push({ kind: "saver-gps", sure: true });
      else if (!seen.includes("saver")) out.push({ kind: "saver", sure: false });
    }
    if (power.battery === "optimized" && !seen.includes("optimized")) out.push({ kind: "optimized", sure: false });
    return out;
  }

  /** Step goals (2.20.0): the range a task may ask for. */
  const STEPS = { min: 100, max: 100000 };

  function normalizeStepGoal(x) {
    if (!isObj(x) || !Number.isInteger(x.goal) || x.goal < STEPS.min || x.goal > STEPS.max) return null;
    return { goal: x.goal, auto: x.auto === true };
  }
  const E5 = 100000;
  const EARTH = 6371000;

  function toE5(lat, lng) { return [Math.round(lat * E5), Math.round(lng * E5)]; }

  /** Metres between two [latE5, lngE5] points (equirectangular: plenty for walks). */
  function geoDist(a, b) {
    const la = (a[0] + b[0]) / 2 / E5 * Math.PI / 180;
    const x = (b[1] - a[1]) / E5 * Math.PI / 180 * Math.cos(la), y = (b[0] - a[0]) / E5 * Math.PI / 180;
    return Math.sqrt(x * x + y * y) * EARTH;
  }

  /** A local flat map in metres around a reference point: [x east, y north]. */
  function projector(ref) {
    const c = Math.cos(ref[0] / E5 * Math.PI / 180), k = Math.PI / 180 / E5 * EARTH;
    return (p) => [(p[1] - ref[1]) * k * c, (p[0] - ref[0]) * k];
  }

  /** Distance from p to the segment a–b (all [x, y] metres), and where along it (0–1) the nearest point is. */
  function segDist(p, a, b) {
    const dx = b[0] - a[0], dy = b[1] - a[1], len2 = dx * dx + dy * dy;
    const t = len2 ? Math.max(0, Math.min(1, ((p[0] - a[0]) * dx + (p[1] - a[1]) * dy) / len2)) : 0;
    const x = a[0] + t * dx - p[0], y = a[1] + t * dy - p[1];
    return { d: Math.sqrt(x * x + y * y), t };
  }

  function pathLength(pts) { let m = 0; for (let i = 1; i < pts.length; i++) m += geoDist(pts[i - 1], pts[i]); return m; }

  /** Fewer points for the same shape (Douglas–Peucker, within tolM metres). */
  function simplifyPath(pts, tolM) {
    if (pts.length <= 2) return pts.slice();
    const proj = projector(pts[0]), xy = pts.map(proj), keep = new Uint8Array(pts.length);
    keep[0] = keep[pts.length - 1] = 1;
    const stack = [[0, pts.length - 1]];
    while (stack.length) {
      const [a, b] = stack.pop();
      let best = -1, far = tolM;
      for (let i = a + 1; i < b; i++) { const d = segDist(xy[i], xy[a], xy[b]).d; if (d > far) { far = d; best = i; } }
      if (best >= 0) { keep[best] = 1; stack.push([a, best], [best, b]); }
    }
    return pts.filter((_, i) => keep[i]);
  }

  /** Simplified until it fits in max points. */
  function fitPath(pts, max, tol) {
    let t = tol || 3, out = simplifyPath(pts, t);
    while (out.length > max && t < 500) { t *= 1.5; out = simplifyPath(pts, t); }
    return out.length > max ? out.filter((_, i) => i % Math.ceil(out.length / max) === 0).concat([out[out.length - 1]]) : out;
  }

  /** A route from raw [lat, lng] degrees (a recording, a GPX file), or { error }. */
  function makeRoute(latLngs, opts) {
    const o = opts || {};
    const pts = [];
    for (const p of latLngs || []) {
      if (!Array.isArray(p) || !Number.isFinite(p[0]) || !Number.isFinite(p[1]) || Math.abs(p[0]) > 90 || Math.abs(p[1]) > 180) continue;
      const q = toE5(p[0], p[1]);
      if (!pts.length || geoDist(pts[pts.length - 1], q) >= 1) pts.push(q);
    }
    if (pts.length < 2) return { error: "That route has no path to walk." };
    const fitted = fitPath(pts, LIMITS.routePoints, 8); // 8 m: smooths GPS wobble in a recording, keeps every real turn
    const len = Math.round(pathLength(fitted));
    if (len < 50) return { error: "That route is shorter than 50 m." };
    if (len > 100000) return { error: "That route is longer than 100 km." };
    return { route: normalizeRoute({ pts: fitted, len, corridor: o.corridor || 40, auto: o.auto || 0, src: o.src || "rec" }) };
  }

  /** A route as stored, checked and tidied; null if it isn't one. Its length is worked out again, never trusted. */
  function normalizeRoute(r) {
    if (!isObj(r) || !Array.isArray(r.pts) || r.pts.length < 2 || r.pts.length > LIMITS.routePoints) return null;
    const pts = [];
    for (const p of r.pts) {
      if (!Array.isArray(p) || p.length !== 2 || !Number.isInteger(p[0]) || !Number.isInteger(p[1]) || Math.abs(p[0]) > 90 * E5 || Math.abs(p[1]) > 180 * E5) return null;
      pts.push([p[0], p[1]]);
    }
    const corridor = ROUTE_CORRIDORS.includes(r.corridor) ? r.corridor : 40;
    const auto = Number.isInteger(r.auto) && r.auto >= 50 && r.auto <= 100 ? r.auto : 0;
    return { pts, len: Math.round(pathLength(pts)), corridor, auto, src: r.src === "gpx" ? "gpx" : "rec" };
  }

  /** The points of a GPX file (a track, else a route), as [lat, lng] degrees; [] if there are none. Nothing is fetched. */
  function parseGpx(text) {
    const src = String(text || "").slice(0, 10 * 1024 * 1024);
    const grab = (tag) => {
      const out = [], re = new RegExp(`<${tag}\\b([^>]*)>`, "gi");
      let m;
      while ((m = re.exec(src)) && out.length < 200000) {
        const lat = /\blat\s*=\s*["']([-+0-9.eE]+)["']/.exec(m[1]), lon = /\blon\s*=\s*["']([-+0-9.eE]+)["']/.exec(m[1]);
        if (lat && lon) out.push([Number(lat[1]), Number(lon[1])]);
      }
      return out;
    };
    const trk = grab("trkpt");
    return trk.length >= 2 ? trk : grab("rtept");
  }

  /**
   * The GPS fixes worth using: accurate enough, in time order, and not a lone jump. A fix far from where the fixes
   * just before and after it put the walker (further than anyone walks or runs in that time) is dropped: a phone's
   * first fix from somewhere else, or the GPS jumping across the street and back.
   */
  function cleanFixes(fixes) {
    const list = (fixes || []).filter((f) => f && Number.isFinite(f.lat) && Number.isFinite(f.lng) && Number.isFinite(f.at)
      && Math.abs(f.lat) <= 90 && Math.abs(f.lng) <= 180 && !(f.acc > WALK.badAccuracy)).sort((a, b) => a.at - b.at);
    const e5 = list.map((f) => toE5(f.lat, f.lng));
    const median = (xs) => { const s = xs.slice().sort((a, b) => a - b); return s[s.length >> 1]; };
    return list.filter((f, i) => {
      const near = [];
      for (let j = Math.max(0, i - 3); j <= Math.min(list.length - 1, i + 3); j++) if (j !== i && Math.abs(list[j].at - f.at) <= 60000) near.push(j);
      if (near.length < 2) return true;
      const mid = [median(near.map((j) => e5[j][0])), median(near.map((j) => e5[j][1]))];
      const span = Math.max(...near.map((j) => Math.abs(list[j].at - f.at))) / 1000;
      return geoDist(e5[i], mid) <= Math.max(60, 8 * span);
    });
  }

  /** How far a list of fixes went: along the path smoothed by about the GPS's own wobble, so jitter doesn't add metres. */
  function trackLength(fixes) {
    const good = cleanFixes(fixes);
    if (good.length < 2) return 0;
    const accs = good.map((f) => (Number.isFinite(f.acc) && f.acc > 0 ? f.acc : 20)).sort((a, b) => a - b), wobble = accs[accs.length >> 1];
    return Math.round(pathLength(simplifyPath(good.map((f) => toE5(f.lat, f.lng)), Math.max(5, Math.min(20, wobble * 1.5)))));
  }

  /**
   * Everything about a walk along a route, from its GPS fixes ({ lat, lng, acc metres, at ms, mock }), in order.
   * Pure: the live screen and the result use the same numbers. Returns the summary plus, for drawing, which route
   * pieces were walked and the walked track with its off-route stretches.
   */
  function analyzeWalk(route, fixes, opts) {
    const r = normalizeRoute(route);
    const out = { dist: 0, ms: 0, pct: 0, off: 0, offMs: 0, maxOff: 0, fast: false, mock: false, gapMs: 0, finished: false,
      pieces: [], ticked: [], track: [], offNow: false, toRoute: 0, bearing: 0, here: null, s: null, total: 0, lastAt: 0, firstAt: 0, steps: -1, nostep: false };
    if (!r) return out;
    const proj = projector(r.pts[0]), rxy = r.pts.map(proj);
    // The route's pieces: a point every WALK.piece metres along it.
    // How far along the route each of its corners is (metres).
    const cum = [0];
    for (let i = 1; i < rxy.length; i++) cum.push(cum[i - 1] + Math.hypot(rxy[i][0] - rxy[i - 1][0], rxy[i][1] - rxy[i - 1][1]));
    const total = cum[cum.length - 1];
    out.total = total;
    const pieces = [], pieceS = [];
    for (let at = 0; at < total; at += WALK.piece) pieceS.push(at);
    if (!pieceS.length || total - pieceS[pieceS.length - 1] > 1) pieceS.push(total);
    for (const at of pieceS) {
      let i = 1;
      while (i < cum.length - 1 && cum[i] < at) i++;
      const segLen = cum[i] - cum[i - 1], t = segLen ? (at - cum[i - 1]) / segLen : 0;
      pieces.push([rxy[i - 1][0] + t * (rxy[i][0] - rxy[i - 1][0]), rxy[i - 1][1] + t * (rxy[i][1] - rxy[i - 1][1])]);
    }
    /**
     * Where along the route a position is: of the stretches about as near as the nearest one (within 10 m), the one
     * that carries on forward from where the walker was (so going out and back, or round a loop, follows the route).
     */
    const along = (p, prevS) => {
      const near = [];
      let best = Infinity;
      for (let i = 1; i < rxy.length; i++) {
        const sd = segDist(p, rxy[i - 1], rxy[i]);
        near.push({ d: sd.d, s: cum[i - 1] + sd.t * (cum[i] - cum[i - 1]) });
        best = Math.min(best, sd.d);
      }
      const ok = near.filter((c) => c.d <= best + 10);
      if (prevS === null) return ok.reduce((m, c) => (c.s < m.s ? c : m)).s; // starting: the beginning of the route
      // Walkers go forward: the first such stretch from here on, else the one nearest to where they were.
      const ahead = ok.filter((c) => c.s >= prevS - 3);
      if (ahead.length) return ahead.reduce((m, c) => (c.s < m.s ? c : m)).s;
      return ok.reduce((m, c) => (Math.abs(c.s - prevS) < Math.abs(m.s - prevS) ? c : m)).s;
    };
    const ticked = new Uint8Array(pieces.length);
    let tickedCount = 0;
    const end = rxy[rxy.length - 1];
    const nearest = (p) => { let best = { d: Infinity, i: 0, t: 0 }; for (let i = 1; i < rxy.length; i++) { const s = segDist(p, rxy[i - 1], rxy[i]); if (s.d < best.d) best = { d: s.d, i, t: s.t }; } return best; };
    const good = [];
    let prev = null, offStart = 0, offMax = 0, prevS = null, prevSAt = 0;
    const keep = new Set(cleanFixes(fixes));
    const list = (fixes || []).filter((f) => f && Number.isFinite(f.lat) && Number.isFinite(f.lng) && Number.isFinite(f.at)).sort((a, b) => a.at - b.at);
    if (list.length) { out.firstAt = list[0].at; out.lastAt = list[list.length - 1].at; out.ms = out.lastAt - out.firstAt; }
    const closeOff = (until) => {
      if (offStart && until - offStart >= WALK.offMs && offMax >= r.corridor + WALK.offExtra) { out.off++; out.offMs += until - offStart; out.maxOff = Math.max(out.maxOff, Math.round(offMax)); }
      offStart = 0; offMax = 0;
    };
    for (const f of list) {
      if (f.mock) out.mock = true;
      if (prev && f.at - prev.at > WALK.gapMs) out.gapMs += f.at - prev.at;
      prev = f;
      const acc = Number.isFinite(f.acc) && f.acc > 0 ? f.acc : 20;
      if (acc > WALK.badAccuracy || !keep.has(f)) continue; // vague, or a lone jump
      const p = proj(toE5(f.lat, f.lng));
      good.push({ p, at: f.at, acc, steps: Number.isInteger(f.steps) && f.steps >= 0 ? f.steps : -1 });
      const n = nearest(p), slack = Math.min(acc, 30);
      const isOff = n.d > r.corridor + slack;
      if (isOff) { if (!offStart) offStart = f.at; offMax = Math.max(offMax, n.d); }
      else if (offStart) closeOff(f.at);
      out.track.push({ p, off: isOff });
      if (!isOff) {
        // The route walked: the pieces at this point along it, and those passed since the last position, if that was
        // on the route a little way back (not after a shortcut).
        const sNow = along(p, prevS);
        const joined = prevS !== null && Math.abs(sNow - prevS) <= 80 && f.at - prevSAt <= 20000;
        const from = joined ? Math.min(sNow, prevS) : sNow, to = joined ? Math.max(sNow, prevS) : sNow;
        for (let k = 0; k < pieces.length; k++) {
          if (!ticked[k] && pieceS[k] >= from - WALK.piece / 2 && pieceS[k] <= to + WALK.piece / 2) { ticked[k] = 1; tickedCount++; }
        }
        prevS = sNow; prevSAt = f.at; out.s = sNow; // out.s: how far along the route (2.22.0, the walking view)
      }
      // The finish: near the end once most of the route was walked (a loop starts at its end).
      if (!out.finished && tickedCount / pieces.length * 100 >= WALK.finishPct && Math.hypot(p[0] - end[0], p[1] - end[1]) <= WALK.endRadius + slack) out.finished = true;
      out.offNow = isOff; out.toRoute = Math.round(n.d);
      const a = rxy[n.i - 1], b = rxy[n.i], q = [a[0] + n.t * (b[0] - a[0]), a[1] + n.t * (b[1] - a[1])];
      out.bearing = Math.round((Math.atan2(q[0] - p[0], q[1] - p[1]) * 180 / Math.PI + 360) % 360);
      out.here = p;
    }
    if (offStart) {
      // Still off at the last fix: counts if it already lasted long enough.
      const last = list.length ? list[list.length - 1].at : offStart;
      closeOff(last);
      out.offNow = true;
    }
    // Too fast for walking: over any minute.
    for (let i = 0, j = 0, run = 0; j < good.length; j++) {
      if (j > 0) run += Math.hypot(good[j].p[0] - good[j - 1].p[0], good[j].p[1] - good[j - 1].p[1]);
      while (good[j].at - good[i].at > 60000) { run -= Math.hypot(good[i + 1].p[0] - good[i].p[0], good[i + 1].p[1] - good[i].p[1]); i++; }
      const span = good[j].at - good[i].at;
      if (span >= 45000 && run / (span / 1000) * 3.6 > WALK.fastKmh) out.fast = true;
    }
    Object.assign(out, walkSteps(good));
    out.dist = trackLength(fixes);
    out.pct = Math.round(tickedCount / pieces.length * 100);
    out.pieces = pieces; out.ticked = Array.from(ticked); out.rxy = rxy;
    return out;
  }

  /**
   * Steps on a walk (2.20.0), from fixes with the phone's step count since the walk began ({ p: [x, y] metres, steps }):
   * how many, and whether it moved WALK.stepStretch metres or more (in a straight line, so GPS wobble doesn't count)
   * with fewer steps than that takes on foot: a car, a bike, or a fake location. steps is -1 when the phone counted none.
   */
  function walkSteps(good) {
    const counted = good.filter((g) => g.steps >= 0);
    if (counted.length < 2) return { steps: counted.length ? counted[0].steps : -1, nostep: false };
    const steps = Math.max(0, counted[counted.length - 1].steps - counted[0].steps);
    let nostep = false;
    for (let j = 1, i = 0; j < counted.length && !nostep; j++) {
      // the latest start that is still at least a stretch away (the shortest window ending here)
      for (let k = j - 1; k >= i; k--) {
        const d = Math.hypot(counted[j].p[0] - counted[k].p[0], counted[j].p[1] - counted[k].p[1]);
        if (d >= WALK.stepStretch) {
          if (counted[j].steps - counted[k].steps < d / WALK.maxStride) nostep = true;
          break;
        }
      }
    }
    return { steps, nostep };
  }

  /** Words for a direction in degrees (0 = north). */
  function compass(deg) { return ["north", "north-east", "east", "south-east", "south", "south-west", "west", "north-west"][Math.round(((deg % 360) + 360) % 360 / 45) % 8]; }

  // --- the walking view (2.22.0): the route as a smooth line, its bends, which way the walker faces

  const wrapDeg = (d) => ((d % 360) + 540) % 360 - 180;

  /**
   * The route as a line with a point every `step` metres along it, corners rounded a little (like a path, not a
   * drawing): { step, total, xy: [[east, north]…] in metres around the route's first point }. s metres along the route is
   * point s / step, so it fits analyzeWalk's `s`.
   */
  function routeLine(route) {
    const r = normalizeRoute(route);
    if (!r) return null;
    const rxy = r.pts.map(projector(r.pts[0])), cum = [0];
    for (let i = 1; i < rxy.length; i++) cum.push(cum[i - 1] + Math.hypot(rxy[i][0] - rxy[i - 1][0], rxy[i][1] - rxy[i - 1][1]));
    const total = cum[cum.length - 1], step = 3, n = Math.max(1, Math.ceil(total / step));
    let k = 1;
    const raw = [];
    for (let j = 0; j <= n; j++) {
      const s = Math.min(total, j * step);
      while (k < cum.length - 1 && cum[k] < s) k++;
      const len = cum[k] - cum[k - 1], t = len ? (s - cum[k - 1]) / len : 0;
      raw.push([rxy[k - 1][0] + t * (rxy[k][0] - rxy[k - 1][0]), rxy[k - 1][1] + t * (rxy[k][1] - rxy[k - 1][1])]);
    }
    const xy = raw.map((_, j) => {
      const w = Math.min(2, j, n - j); // the mean of 6 m either side, less near the ends so start and finish stay put
      let x = 0, y = 0;
      for (let i = j - w; i <= j + w; i++) { x += raw[i][0]; y += raw[i][1]; }
      return [x / (2 * w + 1), y / (2 * w + 1)];
    });
    return { step, total, xy };
  }

  /** The point s metres along a routeLine. */
  function lineAt(line, s) {
    const f = Math.max(0, Math.min(line.xy.length - 1, s / line.step)), i = Math.min(line.xy.length - 2, Math.floor(f)), t = f - i;
    const a = line.xy[i], b = line.xy[i + 1];
    return [a[0] + t * (b[0] - a[0]), a[1] + t * (b[1] - a[1])];
  }

  /** The direction of the route around s (0 = north, degrees). */
  function lineBearing(line, from, to) {
    const a = lineAt(line, from), b = lineAt(line, to);
    return (Math.atan2(b[0] - a[0], b[1] - a[1]) * 180 / Math.PI + 360) % 360;
  }

  /**
   * The route's bends, in order: [{ s (metres along the route), deg (how far it turns, + = right) }…]. A bend changes the
   * direction for real: a wobble, or stepping round something and carrying on the same way, isn't one.
   */
  function routeTurns(line) {
    if (!line) return [];
    const T = line.total, out = [], W = 20;
    const local = (s) => wrapDeg(lineBearing(line, s, Math.min(T, s + W)) - lineBearing(line, Math.max(0, s - W), s));
    // Stretches that keep turning the same way: { from, to, sign, top: the strongest turn, at: where }.
    const bends = [];
    let cur = null;
    for (let s = 6; s <= T - 6; s += 3) {
      const d = local(s), sign = Math.sign(d), a = Math.abs(d);
      if (a < 12) { cur = null; continue; }
      // Two corners close together (round the end of a block): it eases off between them, then bends again.
      const again = cur && cur.sign === sign && cur.top >= 50 && cur.low < cur.top * 0.6 && a > cur.low + 15;
      if (!cur || cur.sign !== sign || again) { cur = { from: s, to: s, sign, top: 0, at: s, low: 0 }; bends.push(cur); }
      cur.to = s;
      if (a > cur.top) { cur.top = a; cur.at = s; cur.low = a; }
      cur.low = Math.min(cur.low, a);
    }
    // A long curve drawn with a few straight pieces is one bend; two real corners close together stay two.
    const joined = [];
    for (const b of bends) {
      const p = joined[joined.length - 1];
      if (p && p.sign === b.sign && b.from - p.to <= 18 && p.top < 50 && b.top < 50) { p.to = b.to; if (b.top > p.top) { p.top = b.top; p.at = b.at; } }
      else joined.push({ ...b });
    }
    for (const b of joined) {
      if (b.top < 20) continue;
      const before = lineBearing(line, Math.max(0, b.from - W), Math.max(3, b.from)), after = lineBearing(line, Math.min(T - 3, b.to), Math.min(T, b.to + W));
      let deg = wrapDeg(after - before);
      // Turning right round can come out with the other sign: the way it bends decides.
      if (Math.abs(deg) > 140 && Math.sign(deg) !== b.sign) deg = b.sign * (360 - Math.abs(deg));
      deg = Math.max(-180, Math.min(180, deg));
      if (Math.abs(deg) < 30 || Math.sign(deg) !== b.sign) continue;
      out.push({ s: Math.round(b.to - b.from > 45 ? b.from + W : b.at), deg: Math.round(deg) });
    }
    // Stepping round something (a short jog to the side and on the same way) isn't two bends.
    for (let i = 0; i + 1 < out.length; i++) {
      const p = out[i], q = out[i + 1];
      if (q.s - p.s <= 30 && Math.sign(p.deg) !== Math.sign(q.deg) && Math.abs(p.deg + q.deg) < 25 && Math.abs(p.deg) < 60) { out.splice(i, 2); i--; }
    }
    return out;
  }

  /** Words for a bend: "left", "slight right", "sharp left", "turn around". */
  function turnWords(deg) {
    const a = Math.abs(deg), side = deg < 0 ? "left" : "right";
    return a > 155 ? "turn around" : a > 115 ? `sharp ${side}` : a < 50 ? `slight ${side}` : side;
  }

  /** What comes next, s metres along the route: { dist, deg } for a bend, or { dist, finish: true }. */
  function nextTurn(turns, s, total) {
    const t = (turns || []).find((x) => x.s > s - 4);
    return t ? { dist: Math.max(0, t.s - s), deg: t.deg } : { dist: Math.max(0, total - s), finish: true };
  }

  /**
   * Where to show the walker. GPS is a few metres off and the route is a simplified line, so close to the route they're
   * drawn on it (up to 12 m over); the further off, the less, and off the route exactly where the GPS says.
   */
  function viewSpot(line, a, corridor) {
    if (!a || !a.here) return null;
    if (!line || a.s === null || a.s === undefined) return a.here;
    const q = lineAt(line, a.s), dx = q[0] - a.here[0], dy = q[1] - a.here[1], d = Math.hypot(dx, dy);
    if (d < 0.01) return q;
    const pull = Math.min(d, 12) * Math.max(0, Math.min(1, (corridor + 20 - d) / 20));
    return [a.here[0] + dx / d * pull, a.here[1] + dy / d * pull];
  }

  /**
   * Which way the walker has been moving lately (0 = north), from the fixes; null when standing still or unsure. apart:
   * metres between the two fixes compared; further apart is steadier (GPS wobbles), nearer is quicker.
   */
  function walkCourse(fixes, now, apart) {
    const need = apart || 16;
    const list = fixes || [];
    let last = null;
    for (let i = list.length - 1; i >= 0; i--) {
      const f = list[i];
      if (!f || !Number.isFinite(f.lat) || !Number.isFinite(f.lng) || f.acc > 30) continue;
      if (!last) { if (now - f.at > 8000) return null; last = f; continue; }
      if (last.at - f.at > 25000) return null;
      const a = toE5(f.lat, f.lng), b = toE5(last.lat, last.lng);
      if (geoDist(a, b) < Math.max(need, Math.min(need + 10, last.acc || 10))) continue;
      const p = projector(a)(b);
      return (Math.atan2(p[0], p[1]) * 180 / Math.PI + 360) % 360;
    }
    return null;
  }

  /**
   * Which way to turn the walking view, one small step at a time. The compass turns it at once; where the walker is
   * really going corrects a compass that's off (cars, metal, a magnetic case), slowly and only while they go straight.
   * mem: {} at first, then what this returned. i: { compass, course: degrees or null, dt: seconds }. Returns mem with `out`.
   */
  function walkHeading(mem, i) {
    const m = { bias: 0, steady: 0, ...mem }, dt = Math.max(0, Math.min(2, i.dt || 0));
    const ease = (tau) => 1 - Math.exp(-dt / tau);
    const has = Number.isFinite(i.compass), moving = Number.isFinite(i.course);
    let want = null, tau = 0.15;
    if (has) {
      if (!Number.isFinite(m.slow)) m.slow = i.compass;
      m.slow = (m.slow + wrapDeg(i.compass - m.slow) * ease(2) + 360) % 360;
      // Turning: the movement still shows the old direction, so nothing to learn from it for a while.
      m.steady = Math.abs(wrapDeg(i.compass - m.slow)) < 15 ? m.steady + dt : 0;
      if (moving && m.steady > 10) m.bias = wrapDeg(m.bias + wrapDeg(i.course - i.compass - m.bias) * ease(6));
      want = i.compass + m.bias;
    } else if (moving) { want = i.course; tau = 0.6; }
    if (want !== null) m.out = Number.isFinite(m.out) ? (m.out + wrapDeg(want - m.out) * ease(tau) + 360) % 360 : (want + 360) % 360;
    return m;
  }

  /** A distance for a sign: round numbers, in metres or (feet) feet and miles. */
  function signDist(m, feet) {
    if (feet) {
      const f = m * 3.28084;
      if (f < 1000) return `${Math.max(10, f < 200 ? Math.round(f / 10) * 10 : Math.round(f / 50) * 50)} ft`;
      const mi = m / 1609.344;
      return `${mi < 10 ? mi.toFixed(1) : Math.round(mi)} mi`;
    }
    if (m < 995) return `${Math.max(5, m < 100 ? Math.round(m / 5) * 5 : Math.round(m / 10) * 10)} m`;
    return `${(m / 1000).toFixed(1)} km`;
  }

  /**
   * Whether a walk is enough for its task to count by itself: the task's "auto" share, honestly walked, and nothing
   * else to hand in (photos or a recording are always looked at by the other person first).
   */
  function walkCounts(task, walk) {
    if (task && task.proof && (task.proof.photos > 0 || task.proof.voice)) return false;
    // A step goal (2.20.0): reached, counted by the phone, and the task set to count by itself.
    if (task && task.steps) return !!(task.steps.auto && walk && walk.kind === "steps" && walk.steps >= task.steps.goal && !walk.mock);
    const auto = task && task.route && task.route.auto;
    // 2.20.0: a walk from a phone that counts steps counts by itself only with its steps counted and nothing moved
    // without them. (A walk from an older app has no "steps" at all and is judged as before.)
    if (walk && walk.steps !== undefined && (walk.steps < 0 || walk.nostep)) return false;
    return !!(auto && walk && walk.kind !== "steps" && walk.finished && walk.pct >= auto && !walk.mock && !walk.fast);
  }

  /**
   * Save a walk for a route task on the walker's phone: the summary always, the path they walked only if they chose to
   * share it (opts.share). Returns { ok, walk }. Nothing is handed in yet: that's submitProof with the walk's id.
   */
  function saveWalk(state, taskId, fixes, opts, ctx) {
    const task = findTask(state, taskId);
    if (!task || !task.route) return { ok: false, errors: [{ field: "_", message: "That route task is gone." }] };
    if (!canHandIn(state, task, ctx.by)) return { ok: false, errors: [{ field: "_", message: "This walk is for someone else." }] };
    const o = opts || {};
    const a = analyzeWalk(task.route, fixes);
    const walk = {
      id: newId("wk"), taskId, title: task.title, by: ctx.by, at: a.firstAt || ctx.now, end: a.lastAt || ctx.now,
      dist: Math.min(a.dist, 1000000), ms: Math.min(a.ms, 86400000), pct: a.pct, off: Math.min(a.off, 1000), offMs: Math.min(a.offMs, 86400000),
      maxOff: Math.min(a.maxOff, 100000), fast: a.fast, mock: a.mock, gapMs: Math.min(a.gapMs, 86400000), finished: a.finished,
      stop: ["done", "unsafe", "cancel"].includes(o.stop) ? o.stop : "done", corridor: task.route.corridor,
      steps: Math.min(Math.max(a.steps, -1), STEPS.max * 10), nostep: a.nostep,
      updatedAt: ctx.now, updatedBy: ctx.by, deleted: false
    };
    if (o.share) {
      const raw = cleanFixes(fixes).map((f) => toE5(f.lat, f.lng));
      if (raw.length >= 2) walk.track = fitPath(raw, LIMITS.walkTrack, 3);
    }
    state.walks = trimNewest((state.walks || []).concat([walk]), LIMITS.walks);
    addActivity(state, { at: ctx.now, by: ctx.by, type: "walk", ref: taskId, text: `${task.title}: ${(walk.dist / 1000).toFixed(1)} km, ${walk.pct}%` });
    return { ok: true, walk };
  }

  /**
   * Save a step count for a step-goal task (2.20.0) on the counting phone, kept like a walk (kind "steps") so it syncs,
   * shows and is handed in the same way. count: { steps (since counting began), at, end (ms), mock }. Returns { ok, walk }.
   */
  /**
   * Whether counting steps for task t has to pause (2.24.1): it was paused for some hours after the count began or last
   * went on (`dueFrom` and a newer `dueSetAt`), or it can't be done now (paused until a day, "can't be done before").
   * s = this phone's counting session { startedAt, resumedAt, paused }.
   */
  function stepsShouldPause(state, t, s, now) {
    if (!t || t.deleted || !s || s.paused) return false;
    if (opensAt(state, t) > now) return true;
    return !!t.dueFrom && dueSetAt(t) > Math.max(s.startedAt || 0, s.resumedAt || 0);
  }
  /**
   * When the pause that stops a count was made (ms), so steps taken after it don't count even if it reached this phone
   * later: the person's own pause, else the task's last change of deadline; never before the count began or went on.
   */
  function stepsPausedSince(state, t, s, now) {
    const from = Math.max((s && s.startedAt) || 0, (s && s.resumedAt) || 0);
    const at = state.settings && state.settings.paused ? state.settings.pausedAt || now : t ? dueSetAt(t) : now;
    return Math.min(now, Math.max(from, Number.isFinite(at) ? at : now));
  }
  /** Why a paused count can't go on yet, or "" when it can. */
  function stepsGoOnError(state, t, now) {
    if (!t || t.deleted) return "That step task is gone.";
    if (state.settings && state.settings.paused) return "Everything is paused right now.";
    const open = opensAt(state, t);
    return open > now ? `It's paused until ${shortDate(dateKey(new Date(open)))}.` : "";
  }

  function saveStepCount(state, taskId, count, opts, ctx) {
    const task = findTask(state, taskId);
    if (!task || !task.steps) return { ok: false, errors: [{ field: "_", message: "That step task is gone." }] };
    if (!canHandIn(state, task, ctx.by)) return { ok: false, errors: [{ field: "_", message: "These steps are for someone else." }] };
    const c = count || {};
    if (!Number.isInteger(c.steps) || c.steps < 0) return { ok: false, errors: [{ field: "_", message: "The phone didn't count any steps." }] };
    const at = Number.isFinite(c.at) ? c.at : ctx.now, end = Number.isFinite(c.end) && c.end >= at ? c.end : ctx.now;
    const steps = Math.min(c.steps, STEPS.max * 10), goal = task.steps.goal;
    const o = opts || {};
    const walk = {
      id: newId("wk"), taskId, title: task.title, by: ctx.by, at, end, kind: "steps", goal,
      dist: 0, ms: Math.min(end - at, 86400000), pct: Math.min(100, Math.floor(steps / goal * 100)), off: 0, offMs: 0, maxOff: 0,
      fast: false, mock: c.mock === true, gapMs: 0, finished: steps >= goal,
      stop: ["done", "unsafe", "cancel"].includes(o.stop) ? o.stop : "done", corridor: 0, steps, nostep: false,
      updatedAt: ctx.now, updatedBy: ctx.by, deleted: false
    };
    state.walks = trimNewest((state.walks || []).concat([walk]), LIMITS.walks);
    addActivity(state, { at: ctx.now, by: ctx.by, type: "walk", ref: taskId, text: `${task.title}: ${steps} steps` });
    return { ok: true, walk };
  }

  function walkById(state, id) { return (state.walks || []).find((w) => w.id === id && !w.deleted) || null; }

  function validateWalkRecord(w, path, errors) {
    if (!isObj(w)) return fail(errors, path, "must be an object");
    validateMeta(w, path, errors, ["at", "end", "updatedAt"]);
    for (const k of ["taskId", "by"]) if (typeof w[k] !== "string" || !ID_RE.test(w[k])) fail(errors, `${path}.${k}`, "invalid");
    if (typeof w.title !== "string" || w.title.length > LIMITS.title) fail(errors, `${path}.title`, "invalid");
    for (const [k, max] of [["dist", 1000000], ["ms", 86400000], ["pct", 100], ["off", 1000], ["offMs", 86400000], ["maxOff", 100000], ["gapMs", 86400000], ["corridor", 100]]) {
      if (!Number.isInteger(w[k]) || w[k] < 0 || w[k] > max) fail(errors, `${path}.${k}`, "invalid");
    }
    for (const k of ["fast", "mock", "finished"]) if (typeof w[k] !== "boolean") fail(errors, `${path}.${k}`, "must be true/false");
    if (!["done", "unsafe", "cancel"].includes(w.stop)) fail(errors, `${path}.stop`, "unsupported value");
    // 2.20.0: steps (-1 = not counted), moved without steps, and step-goal counts.
    if (w.steps !== undefined && (!Number.isInteger(w.steps) || w.steps < -1 || w.steps > STEPS.max * 10)) fail(errors, `${path}.steps`, "invalid");
    if (w.nostep !== undefined && typeof w.nostep !== "boolean") fail(errors, `${path}.nostep`, "must be true/false");
    if (w.kind !== undefined && w.kind !== "steps") fail(errors, `${path}.kind`, "unsupported value");
    if (w.goal !== undefined && (!Number.isInteger(w.goal) || w.goal < STEPS.min || w.goal > STEPS.max)) fail(errors, `${path}.goal`, "invalid");
    if (w.kind === "steps" && (!Number.isInteger(w.steps) || w.steps < 0 || w.goal === undefined)) fail(errors, `${path}.steps`, "a step count needs its steps and goal");
    if (w.track !== undefined && (!Array.isArray(w.track) || w.track.length > LIMITS.walkTrack
      || !w.track.every((p) => Array.isArray(p) && p.length === 2 && Number.isInteger(p[0]) && Number.isInteger(p[1]) && Math.abs(p[0]) <= 90 * E5 && Math.abs(p[1]) <= 180 * E5))) fail(errors, `${path}.track`, "invalid");
  }

  function cleanWalk(w) {
    const out = { id: w.id, taskId: w.taskId, title: cleanText(w.title, LIMITS.title), by: w.by, at: w.at, end: w.end, dist: w.dist, ms: w.ms, pct: w.pct,
      off: w.off, offMs: w.offMs, maxOff: w.maxOff, fast: w.fast, mock: w.mock, gapMs: w.gapMs, finished: w.finished, stop: w.stop, corridor: w.corridor,
      updatedAt: w.updatedAt, updatedBy: String(w.updatedBy || w.by), deleted: w.deleted };
    if (Array.isArray(w.track)) out.track = w.track.map((p) => [p[0], p[1]]);
    if (w.steps !== undefined) out.steps = w.steps;
    if (w.nostep !== undefined) out.nostep = w.nostep;
    if (w.kind === "steps") { out.kind = "steps"; out.goal = w.goal; }
    return out;
  }

  /** The owner (or other person) approves a hand-in, which completes the task and gives the points, or sends it back. */
  function reviewProof(state, subId, approve, input, ctx) {
    const no = (message) => ({ ok: false, errors: [{ field: "_", message }] });
    const sub = (state.submissions || []).find((x) => x.id === subId && !x.deleted);
    if (!sub || sub.status !== "pending") return no("This has already been checked.");
    if (!canReviewProof(state, sub, ctx.by)) return no(roles(state).mode === "owner-pup" ? "Only the owner checks proof." : "The other person checks your proof.");
    let points = 0, next = null;
    if (approve) {
      const task = findTask(state, sub.taskId);
      if (!task) return no("That task was deleted.");
      settleHandIns(state, ctx);
      if (!foldLedger(state.ledger).done.has(task.id)) {
        // As equals the points go to whoever did the task, not the person checking it.
        const c = completeTask(state, task.id, { ...ctx, proofOk: true, earner: roles(state).mode === "owner-pup" ? undefined : sub.by });
        if (!c.ok) return no(c.reason === "missed" ? "This task was missed, so it's locked. Forgive it first." : "This task can't be completed right now.");
        points = c.points; next = c.next;
      }
    }
    closeSubmission(sub, approve ? "approved" : "returned", (input || {}).reply, ctx);
    addActivity(state, { at: ctx.now, by: ctx.by, type: approve ? "proof-approved" : "proof-returned", ref: sub.taskId, text: sub.title });
    return { ok: true, submission: sub, points, next };
  }

  /** Take back a hand-in that hasn't been checked yet (to redo it). */
  function withdrawProof(state, subId, ctx) {
    const sub = (state.submissions || []).find((x) => x.id === subId && !x.deleted);
    if (!sub || sub.by !== ctx.by || sub.status !== "pending") return { ok: false };
    closeSubmission(sub, "withdrawn", "", ctx);
    sub.reviewedAt = 0; sub.reviewedBy = "";
    return { ok: true, submission: sub };
  }

  /** Hand-ins waiting for this person to check, oldest first. */
  function proofToReview(state, by) {
    return (state.submissions || []).filter((x) => !x.deleted && x.status === "pending" && canReviewProof(state, x, by) && findTask(state, x.taskId))
      .sort((a, b) => a.at - b.at);
  }

  /** Photo and recording ids worth keeping: hand-ins still waiting, or checked within the last 30 days. */
  function proofKeepIds(state, now) {
    const out = [];
    for (const x of state.submissions || []) {
      if (x.deleted || (x.status !== "pending" && (x.reviewedAt || x.updatedAt) < now - PROOF_KEEP_MS)) continue;
      out.push(...x.photos); if (x.audio) out.push(x.audio);
    }
    return out;
  }

  /**
   * The same for every relationship on this phone. Proof files share one folder, so pruning with only the open
   * relationship's list deleted the photos sent to the other partners (2.24.3).
   */
  function proofKeepIdsAll(states, now) {
    const out = [];
    for (const st of states || []) if (st) out.push(...proofKeepIds(st, now));
    return out;
  }

  /** Ids of the files a set of hand-ins refers to. */
  function proofMediaIds(subs) {
    const out = [];
    for (const x of subs) { out.push(...x.photos); if (x.audio) out.push(x.audio); }
    return out;
  }

  /**
   * A miss recorded on one phone before it heard about an on-time hand-in from the other is cancelled with an
   * excuse (fixed id, so both phones agree): the points come back and the hand-in can be checked as normal.
   */
  function settleHandIns(state, ctx) {
    const folded = foldLedger(state.ledger);
    for (const [taskId, miss] of folded.failed) {
      const t = state.tasks.find((x) => x.id === taskId);
      if (!t || !handedInOnTime(state, t) || state.ledger.some((e) => e.id === "l-exc-" + taskId)) continue;
      state.ledger.push({ id: "l-exc-" + taskId, type: "excuse", taskId, title: cleanText(`Handed in on time: ${t.title}`, 140), points: 0, at: miss.at, by: ctx.by, for: forOf(miss), due: t.due });
    }
  }

  // ------------------------------------------------------------ routines (a daily checklist with a streak)

  function partId(prefix) { return prefix + randomHex(3); }

  /**
   * A routine: a checklist (up to 10 steps) on chosen weekdays, all due by one time. Each day the steps
   * become ordinary tasks (so reminders, proof and missed-task rules work as for any task), shown together.
   */
  function validateRoutineInput(input, opts) {
    const strict = !!(opts && opts.strict);
    const errors = [];
    const i = input || {};
    const title = cleanText(i.title, LIMITS.routineTitle);
    if (!title) errors.push({ field: "title", message: "Give the routine a name." });
    if (strict && (typeof i.title !== "string" || i.title.length > LIMITS.routineTitle)) errors.push({ field: "title", message: "Name is too long." });
    const emoji = cleanText(i.emoji || "🌅", 8) || "🌅";
    const rawDays = Array.isArray(i.days) ? i.days : [];
    const days = Array.from(new Set(rawDays.filter((d) => Number.isInteger(d) && d >= 0 && d <= 6))).sort((a, b) => a - b);
    if (!days.length || (strict && days.length !== rawDays.length)) errors.push({ field: "days", message: "Pick at least one day." });
    const by = String(i.by || "");
    if (parseHHMM(by) === null) errors.push({ field: "by", message: "Choose the time it's due by." });
    const rawBonus = i.bonus === undefined || i.bonus === null || i.bonus === "" ? 0 : Number(i.bonus);
    if (!Number.isInteger(rawBonus) || rawBonus < 0 || rawBonus > LIMITS.praiseMax) errors.push({ field: "bonus", message: `Streak bonus must be 0–${LIMITS.praiseMax}.` });
    const bonus = Number.isInteger(rawBonus) ? Math.min(LIMITS.praiseMax, Math.max(0, rawBonus)) : 0;
    const rawSteps = Array.isArray(i.steps) ? i.steps : [];
    if (!rawSteps.length) errors.push({ field: "steps", message: "Add at least one step." });
    if (rawSteps.length > LIMITS.routineSteps) errors.push({ field: "steps", message: `Up to ${LIMITS.routineSteps} steps.` });
    const steps = [], seen = new Set();
    rawSteps.slice(0, LIMITS.routineSteps).forEach((x, n) => {
      const st = isObj(x) ? x : {};
      const t = cleanText(st.title, LIMITS.title);
      if (!t) { errors.push({ field: "steps", message: `Step ${n + 1} needs a name.` }); return; }
      let id = typeof st.id === "string" && PART_ID_RE.test(st.id) ? st.id : "";
      if (strict && (!id || seen.has(id))) errors.push({ field: "steps", message: "Invalid step id." });
      while (!id || seen.has(id)) id = partId("i");
      seen.add(id);
      let points = Number(st.points);
      if (strict && (!Number.isInteger(points) || points < 0 || points > LIMITS.pointsMax)) errors.push({ field: "steps", message: `Points must be 0–${LIMITS.pointsMax}.` });
      points = clampInt(points, 0, LIMITS.pointsMax, 0);
      if (strict && st.proof !== undefined && st.proof !== null && (!isObj(st.proof) || !Number.isInteger(st.proof.photos) || st.proof.photos < 0 || st.proof.photos > LIMITS.proofPhotosMax || typeof st.proof.voice !== "boolean")) {
        errors.push({ field: "steps", message: "Proof settings are not valid." });
      }
      // Paused until a day (2.20.2): the step isn't set out before then; the routine and its streak go on without it.
      let pausedUntil = "";
      if (st.pausedUntil !== undefined && st.pausedUntil !== "") {
        if (typeof st.pausedUntil === "string" && parseDateKey(st.pausedUntil)) pausedUntil = st.pausedUntil;
        else if (strict) errors.push({ field: "steps", message: "Invalid pause date." });
      }
      steps.push({ id, title: t, points, proof: normalizeProof(st.proof), ...(pausedUntil ? { pausedUntil } : {}) });
    });
    if (strict && typeof i.active !== "boolean") errors.push({ field: "active", message: "must be true/false" });
    // The day it starts (2.16.0), only when given: a routine's start is kept on the record itself.
    if (!strict && i.start !== undefined && i.start !== null && i.start !== "" && !parseDateKey(String(i.start))) errors.push({ field: "start", message: "Choose a valid start date." });
    return { ok: errors.length === 0, errors, value: { title, emoji, days, by, bonus, steps, active: i.active !== false } };
  }

  function findRoutine(state, id) { return (state.routines || []).find((r) => r.id === id && !r.deleted) || null; }

  /** Add or change a routine (the owner, in owner/pup mode). Today's and tomorrow's steps follow straight away. */
  function saveRoutine(state, id, input, ctx) {
    if (!canManage(state, ctx.by)) return { ok: false, errors: NOT_OWNER };
    const v = validateRoutineInput(input);
    if (!v.ok) return { ok: false, errors: v.errors };
    state.routines = state.routines || [];
    let r = id ? findRoutine(state, id) : null;
    if (id && !r) return { ok: false, errors: [{ field: "title", message: "Routine not found." }] };
    if (r && !canLead(state, r, ctx.by)) return { ok: false, errors: notLead(state) };
    if (!r) {
      if (state.routines.filter((x) => !x.deleted).length >= LIMITS.routines) return { ok: false, errors: [{ field: "title", message: "Too many routines." }] };
      r = { id: newId("rt"), start: dateKey(new Date(ctx.now)), createdAt: ctx.now, createdBy: ctx.by, deleted: false, ...forOther(state, ctx.by) };
      state.routines.push(r);
    }
    // A step's pause (2.20.2) stays when the routine is edited, unless the edit says otherwise.
    const rawById = new Map(((input && input.steps) || []).filter(isObj).map((x) => [x.id, x]));
    const allPaused = routinePausedUntil(r, dateKey(new Date(ctx.now))); // a new step of a paused routine waits too (2.21.0)
    for (const st of v.value.steps) {
      const raw = rawById.get(st.id), old = (r.steps || []).find((o) => o.id === st.id);
      if ((!raw || !("pausedUntil" in raw)) && old && old.pausedUntil) st.pausedUntil = old.pausedUntil;
      else if (!old && allPaused && !st.pausedUntil) st.pausedUntil = allPaused;
    }
    Object.assign(r, v.value, { updatedAt: Math.max(ctx.now, (r.updatedAt || 0) + 1), updatedBy: ctx.by });
    const start = routineStartFrom(input && input.start, r.start, ctx.now);
    if (start) r.start = start;
    addActivity(state, { at: ctx.now, by: ctx.by, type: id ? "routine-edited" : "routine-added", ref: r.id, text: r.title });
    syncRoutineTasks(state, ctx);
    return { ok: true, routine: r };
  }

  /**
   * The start day asked for (2.16.0): never before today (days gone by can't be started any more) unless it's the
   * routine's own start, unchanged, and at most a year ahead. "" = keep what it has.
   */
  function routineStartFrom(asked, current, now) {
    const key = typeof asked === "string" && parseDateKey(asked) ? asked : "";
    if (!key || key === current) return "";
    const n = new Date(now), today = dateKey(n), max = dateKey(new Date(n.getFullYear() + 1, n.getMonth(), n.getDate()));
    if (current && current <= today && key <= today) return ""; // it has started: it stays as it is (and keeps its streak)
    if (key < today) return today; // it hadn't started yet: from today
    return key > max ? max : key;
  }

  function deleteRoutine(state, id, ctx) {
    if (!canManage(state, ctx.by)) return { ok: false, errors: NOT_OWNER };
    const r = findRoutine(state, id);
    if (!r) return { ok: false };
    if (!canLead(state, r, ctx.by)) return { ok: false, errors: notLead(state) };
    Object.assign(r, { deleted: true, updatedAt: Math.max(ctx.now, r.updatedAt + 1), updatedBy: ctx.by });
    addActivity(state, { at: ctx.now, by: ctx.by, type: "routine-deleted", ref: id, text: r.title });
    syncRoutineTasks(state, ctx);
    return { ok: true };
  }

  /** The day a whole routine is back (2.21.0): the earliest of its steps' pauses when every step is paused, else "". */
  function routinePausedUntil(r, todayKey) {
    const days = (r.steps || []).map((x) => x.pausedUntil || "");
    return days.length && days.every((d) => d > todayKey) ? days.sort()[0] : "";
  }

  /** Same id on both phones, so the step tasks they each make for a day merge into one. */
  function routineTaskId(r, key, step) { return `t-rt-${r.id.slice(3)}-${key.replace(/-/g, "")}-${step.id}`; }

  function routineScheduled(r, key) {
    const c = parseDateKey(key);
    return !!c && !r.deleted && r.active && key >= r.start && r.days.includes(weekday(c));
  }

  /**
   * Make sure today's and tomorrow's steps of every routine exist as tasks (and match the routine), and
   * remove steps that no longer belong (a step or day taken out, a routine paused or deleted), unless
   * something already happened to them (done, missed, handed in). Returns true when anything changed.
   */
  function syncRoutineTasks(state, ctx) {
    const routines = state.routines || [];
    if (!routines.length) return false;
    const folded = foldLedger(state.ledger);
    const r0 = roles(state);
    const t = new Date(ctx.now);
    const keys = [0, 1].map((n) => dateKey(new Date(t.getFullYear(), t.getMonth(), t.getDate() + n)));
    const byId = new Map(state.tasks.map((x) => [x.id, x]));
    const handedIn = new Set((state.submissions || []).filter((x) => !x.deleted).map((x) => x.taskId));
    const settled = (x) => folded.done.has(x.id) || handedIn.has(x.id)
      || (folded.handled.has(x.id) && (folded.failed.has(x.id) || !excusedByAsk(state, x.id)));
    let changed = false;
    for (const r of routines) {
      const want = new Map();
      for (const key of keys) if (routineScheduled(r, key)) for (const step of r.steps) {
        if (step.pausedUntil && key < step.pausedUntil) continue; // paused (2.20.2)
        want.set(routineTaskId(r, key, step), { key, step });
      }
      for (const [id, w] of want) {
        const due = `${w.key}T${r.by}`;
        const fields = { title: w.step.title, due, points: w.step.points, note: `${r.emoji} ${r.title}`, proof: w.step.proof ? { ...w.step.proof } : null };
        const ex = byId.get(id);
        // That day's time was already over when the routine was made or last changed (2.13.3): its steps start next
        // time, and steps set out for it then (by 2.13.2 and older) are taken away again, unless something happened.
        const passed = toMillis(due) <= (r.updatedAt || 0);
        if (passed && (!ex || ((ex.deleted || (ex.createdAt || 0) >= toMillis(ex.due)) && !settled(ex)))) { want.delete(id); continue; }
        if (passed && ex && !settled(ex) && toMillis(ex.due) > toMillis(due)) fields.due = ex.due; // never moved into the past
        if (ex && ex.dueFrom === due) fields.due = ex.due; // paused for some hours today (2.21.0)
        if (!ex) {
          const task = { id, ...fields, repeat: defaultRepeat("none", due), routineId: r.id, ...(r0.mode !== "solo" && doerOf(state, r) ? { assignee: doerOf(state, r) } : {}), seriesId: `s-${r.id}-${w.step.id}`, createdAt: ctx.now, updatedAt: ctx.now, updatedBy: ctx.by, deleted: false };
          state.tasks.push(task); byId.set(id, task); changed = true;
          continue;
        }
        if (settled(ex)) continue;
        // A step removed by hand (the owner skipped one day) stays removed, unless the routine changed since.
        if (ex.deleted && ex.updatedAt >= r.updatedAt) continue;
        const differs = ex.deleted || ex.title !== fields.title || ex.due !== fields.due || ex.points !== fields.points || ex.note !== fields.note || JSON.stringify(ex.proof) !== JSON.stringify(fields.proof);
        if (differs && fields.due !== ex.due) delete ex.dueFrom; // the routine's time was changed: that counts
        if (differs) { Object.assign(ex, fields, { deleted: false, updatedAt: Math.max(ctx.now, ex.updatedAt + 1), updatedBy: ctx.by }); changed = true; }
      }
      for (const x of state.tasks) {
        if (x.routineId !== r.id || x.deleted || want.has(x.id) || !keys.includes(String(x.due).slice(0, 10)) || settled(x)) continue;
        Object.assign(x, { deleted: true, updatedAt: Math.max(ctx.now, x.updatedAt + 1), updatedBy: ctx.by });
        changed = true;
      }
    }
    return changed;
  }

  /** Whose routine it is: the pup's, yours on your own, as switches the one it was set for. */
  function routinePerson(state, routine) { return doerOf(state, routine); }

  /** Local dates (YYYY-MM-DD) on which `who` was paused or checked in yellow or red: they never break a streak. */
  function daysOff(state, who, now) {
    const out = new Set();
    if (!who) return out;
    for (const c of state.checkins || []) if (!c.deleted && c.by === who && (c.color === "yellow" || c.color === "red")) out.add(dateKey(new Date(c.at)));
    const marks = (state.activity || []).filter((a) => a.by === who && (a.type === "paused" || a.type === "resumed")).sort((a, b) => a.at - b.at);
    const m = state.members && state.members[who];
    const pausedNow = who === state.deviceId ? state.settings.paused : !!(m && m.paused);
    let from = null;
    const span = (a, b) => {
      const d = new Date(a), end = dateKey(new Date(b));
      for (let i = 0; i < 400; i++) {
        const key = dateKey(new Date(d.getFullYear(), d.getMonth(), d.getDate() + i));
        out.add(key);
        if (key >= end) break;
      }
    };
    for (const a of marks) {
      if (a.type === "paused") { if (from === null) from = a.at; }
      else if (from !== null) { span(from, a.at); from = null; }
    }
    if (from !== null || pausedNow) span(from !== null ? from : (who === state.deviceId ? state.settings.pausedAt : now) || now, now);
    return out;
  }

  /**
   * A routine's streak: scheduled days in a row on which every step was done. Today doesn't break it
   * while it's still going; days off (paused, yellow or red) and excused or forgiven steps are skipped,
   * as are days on which no steps were set out. Returns { current, best, runStart, today, lastBy }.
   */
  function routineStreak(state, r, now) {
    const folded = foldLedger(state.ledger);
    const byDay = new Map();
    for (const t of state.tasks) {
      if (t.deleted || t.routineId !== r.id) continue;
      const k = String(t.due).slice(0, 10);
      if (!byDay.has(k)) byDay.set(k, []);
      byDay.get(k).push(t);
    }
    const off = daysOff(state, routinePerson(state, r), now);
    const todayKey = dateKey(new Date(now));
    const start = parseDateKey(r.start);
    let run = 0, best = 0, runStart = "", lastBy = "";
    let today = { total: 0, done: 0 };
    if (!start) return { current: 0, best: 0, runStart: "", today, lastBy: "" };
    for (let c = start, i = 0; i < 5000; c = addDays(c, 1), i++) {
      const key = civilKey(c);
      if (key > todayKey) break;
      if (!r.days.includes(weekday(c))) continue;
      const list = byDay.get(key) || [];
      const doneN = list.filter((t) => folded.done.has(t.id)).length;
      if (key === todayKey) today = { total: list.length, done: doneN };
      if (!list.length) continue;
      if (doneN === list.length) {
        if (!run) runStart = key;
        run++; best = Math.max(best, run);
        const last = list.map((t) => folded.done.get(t.id)).sort((a, b) => b.at - a.at)[0];
        lastBy = last ? forOf(last) : lastBy;
        continue;
      }
      if (key === todayKey) continue; // still going
      const excused = list.every((t) => folded.done.has(t.id) || (folded.handled.has(t.id) && !folded.failed.has(t.id)));
      if (excused || off.has(key)) continue;
      run = 0; runStart = "";
    }
    return { current: run, best, runStart, today, lastBy };
  }

  /**
   * Keep routine steps set out and give streak bonuses: the routine's bonus at 7 days in a row, three times
   * it at 30 and ten times at 100. Ledger ids are fixed per run, so a bonus is never paid twice (not even by
   * both phones). Returns the bonuses given now.
   */
  function processRoutines(state, ctx) {
    const changed = syncRoutineTasks(state, ctx);
    const out = [];
    for (const r of state.routines || []) {
      if (r.deleted || !r.bonus) continue;
      const s = routineStreak(state, r, ctx.now);
      if (!s.current || !s.runStart) continue;
      const who = routinePerson(state, r) || s.lastBy;
      if (!who) continue;
      for (const [days, times] of STREAK_BONUS) {
        if (s.current < days) continue;
        const id = `l-rb-${r.id.slice(3)}-${s.runStart.replace(/-/g, "")}-${days}`;
        if (state.ledger.some((e) => e.id === id)) continue;
        const points = r.bonus * times;
        state.ledger.push({ id, type: "adjust", points, at: ctx.now, by: ctx.by, for: who, title: cleanText(`🔥 ${days} days in a row: ${r.title}`, 140) });
        addActivity(state, { at: ctx.now, by: who, type: "streak-bonus", ref: r.id, text: `${r.title}: ${days} days (+${points} pts)` });
        out.push({ routine: r, days, points, for: who });
      }
    }
    return { changed: changed || out.length > 0, bonuses: out };
  }

  /** Each live routine with today's steps (as tasks) and its streak, for the checklist on the Tasks screen. */
  function routineBoard(state, now) {
    const todayKey = dateKey(new Date(now));
    const folded = foldLedger(state.ledger);
    return (state.routines || []).filter((r) => !r.deleted).map((r) => {
      const steps = state.tasks.filter((t) => !t.deleted && t.routineId === r.id && String(t.due).startsWith(todayKey))
        .sort((a, b) => r.steps.findIndex((s) => t2s(a) === s.id) - r.steps.findIndex((s) => t2s(b) === s.id));
      const today = routineScheduled(r, todayKey);
      // Set to start on a later day (2.16.0), or made or changed after today's time (2.13.3): the day it starts.
      const later = r.active && r.start > todayKey;
      let startsOn = "";
      if (later || (today && !steps.length && toMillis(`${todayKey}T${r.by}`) <= (r.updatedAt || 0))) {
        const n = new Date(now), upTo = later ? 380 : 7;
        for (let i = 1; i <= upTo && !startsOn; i++) { const k = dateKey(new Date(n.getFullYear(), n.getMonth(), n.getDate() + i)); if (routineScheduled(r, k)) startsOn = k; }
      }
      const pausedAll = routinePausedUntil(r, todayKey); // the whole routine (2.21.0); `paused` then holds steps paused longer
      const paused = r.steps.filter((x) => x.pausedUntil && x.pausedUntil > (pausedAll || todayKey));
      return { routine: r, today, later, startsOn, steps, paused, pausedAll, done: steps.filter((t) => folded.done.has(t.id)).length, streak: routineStreak(state, r, now), folded };
    }).sort((a, b) => a.routine.by.localeCompare(b.routine.by) || a.routine.createdAt - b.routine.createdAt);
  }
  /**
   * Is this routine step on today's checklist? A step of another day isn't shown anywhere unless it was missed, so it
   * must not count as late either (2.23.3: one excused by a yellow, a pause or a waiting request did, for good).
   */
  function stepOnBoard(state, t, now) {
    const key = dateKey(new Date(now)), r = (state.routines || []).find((x) => x.id === t.routineId);
    return !!r && String(t.due).startsWith(key) && routineScheduled(r, key);
  }
  /** The step id a routine task was made from (the last part of its id). */
  function t2s(t) { return String(t.id).slice(String(t.id).lastIndexOf("-") + 1); }

  /** Is this task done and locked (see lockedDone)? folded: foldLedger(ledger), optional. */
  function doneLocked(state, id, folded) { return lockedDone((folded || foldLedger(state.ledger)).done.get(id)); }
  /** Would `by` ticking this task off lock it (it's someone else's, 2.13.7)? */
  function tickLocks(state, task, by) { return !!task && (doerOf(state, task) || by) !== by; }

  /** Undo a completion. The next occurrence of a routine (if any) is kept. Not a locked one (2.13.7). */
  function reopenTask(state, id, ctx) {
    const folded = foldLedger(state.ledger);
    const c = folded.done.get(id);
    const task = state.tasks.find((t) => t.id === id);
    if (!c || !task) return { ok: false, reason: "not-done" };
    if (lockedDone(c)) return { ok: false, reason: "locked" };
    state.ledger.push({ id: newId("l"), type: "reopen", taskId: id, title: task.title, points: -c.points, at: nextStamp(c.at, ctx.now), by: ctx.by, for: forOf(c) });
    addActivity(state, { at: ctx.now, by: ctx.by, type: "task-reopened", ref: id, text: task.title });
    return { ok: true, points: c.points };
  }

  /** Open, done and missed tasks. Routine steps are shown in their routine's checklist instead (but a missed one is listed). */
  function visibleTasks(state, now) {
    const folded = foldLedger(state.ledger);
    const sortKey = (t) => (parseLocal(t.due) ? t.due : "9999");
    const live = state.tasks.filter((t) => !t.deleted);
    const open = live.filter((t) => !t.routineId && !folded.done.has(t.id) && !folded.failed.has(t.id)).sort((a, b) => sortKey(a).localeCompare(sortKey(b)));
    // With `now`: only ones done within this phone's "Keep for" (settings.doneKeep, 2.13.8). Nothing is deleted.
    const doneFrom = now === undefined ? -Infinity : activityCutoff({ activityKeep: state.settings && state.settings.doneKeep }, now);
    const done = live.filter((t) => !t.routineId && folded.done.has(t.id) && folded.done.get(t.id).at >= doneFrom)
      .sort((a, b) => folded.done.get(b.id).at - folded.done.get(a.id).at);
    // With `now`: a missed task is listed for a day, then it's gone from the list (2.21.0). Its points stay off.
    const missed = live.filter((t) => folded.failed.has(t.id) && (now === undefined || now - folded.failed.get(t.id).at < MISSED_SHOW_MS))
      .sort((a, b) => folded.failed.get(b.id).at - folded.failed.get(a.id).at);
    return { open, done, missed, folded };
  }

  // ------------------------------------------------------------ rewards

  function validateRewardInput(input, opts) {
    const strict = !!(opts && opts.strict);
    const errors = [];
    const title = cleanText(input && input.title, LIMITS.rewardTitle);
    if (!title) errors.push({ field: "title", message: "Give the reward a name." });
    let cost = Number(input && input.cost);
    if (!Number.isInteger(cost) || cost < 1 || cost > LIMITS.rewardCostMax) {
      if (strict || !Number.isFinite(cost)) errors.push({ field: "cost", message: `Cost must be 1–${LIMITS.rewardCostMax} points.` });
      else cost = clampInt(cost, 1, LIMITS.rewardCostMax, 10);
    }
    const emoji = cleanText((input && input.emoji) || "🎁", 8) || "🎁";
    const description = cleanText(input && input.description, LIMITS.rewardDescription);
    return { ok: errors.length === 0, errors, value: { title, cost, emoji, description } };
  }

  function saveReward(state, id, input, ctx) {
    if (!canManage(state, ctx.by)) return { ok: false, errors: NOT_OWNER };
    const v = validateRewardInput(input);
    if (!v.ok) return { ok: false, errors: v.errors };
    let reward = id ? state.rewards.find((r) => r.id === id && !r.deleted) : null;
    if (id && !reward) return { ok: false, errors: [{ field: "id", message: "Reward not found." }] };
    if (reward && !canEditReward(state, reward, ctx.by)) return { ok: false, errors: notLead(state) };
    if (!reward) {
      if (state.rewards.filter((r) => !r.deleted).length >= LIMITS.rewards) return { ok: false, errors: [{ field: "title", message: "Too many rewards." }] };
      reward = { id: newId("r"), deleted: false, ...forOther(state, ctx.by) };
      state.rewards.push(reward);
    }
    Object.assign(reward, v.value, { updatedAt: nextStamp(reward.updatedAt, ctx.now), updatedBy: ctx.by });
    addActivity(state, { at: ctx.now, by: ctx.by, type: id ? "reward-edited" : "reward-added", ref: reward.id, text: reward.title });
    return { ok: true, reward };
  }

  function deleteReward(state, id, ctx) {
    if (!canManage(state, ctx.by)) return { ok: false };
    const r = state.rewards.find((x) => x.id === id && !x.deleted);
    if (!r || !canEditReward(state, r, ctx.by)) return { ok: false };
    r.deleted = true; r.updatedAt = nextStamp(r.updatedAt, ctx.now); r.updatedBy = ctx.by;
    addActivity(state, { at: ctx.now, by: ctx.by, type: "reward-deleted", ref: id, text: r.title });
    return { ok: true };
  }

  function redeemReward(state, id, ctx, opts) {
    const r = state.rewards.find((x) => x.id === id && !x.deleted);
    if (!r) return { ok: false, reason: "missing" };
    // Paired, a reward is asked for and the other person approves (see sendRequest); as switches too since 2.24.0.
    if (roles(state).mode !== "solo") return { ok: false, reason: "request" };
    const { balance } = foldLedger(state.ledger, ctx.by);
    if (balance < r.cost) return { ok: false, reason: "insufficient", needed: r.cost - balance };
    // Save it for later (2.14): the points are spent now, and a ticket waits until it's used.
    if (opts && opts.later) {
      const t = makeTicket(state, { id: newId("tk"), reward: r, holder: ctx.by, giver: ctx.by, kind: "saved" }, ctx);
      return { ok: true, ticket: t };
    }
    state.ledger.push({ id: newId("l"), type: "redeem", rewardId: id, title: r.title, points: -r.cost, at: ctx.now, by: ctx.by, for: ctx.by });
    addActivity(state, { at: ctx.now, by: ctx.by, type: "reward-redeemed", ref: id, text: r.title });
    return { ok: true };
  }

  // ------------------------------------------------------------ messages on done tasks (2.18.3)
  // Once a task (or routine step) is done, each person in the relationship may leave one message on it: the one who
  // ticked it ("all done, it was hard!"), the owner who ticked it for their pup ("good pup"). A message is its writer's
  // alone: only they change or remove it, and a partner's phone can't write one in their name (mergeShared).
  // Messages handed in with proof and the approver's reply stay in submissions, as before.

  /** The messages on a task, oldest first. */
  function taskMessages(state, taskId) {
    return (state.taskNotes || []).filter((n) => n.taskId === taskId && !n.deleted && n.text).sort((a, b) => (a.at - b.at) || (a.id < b.id ? -1 : 1));
  }

  /** This person's message on a task, or null. */
  function myTaskMessage(state, taskId, by) {
    return (state.taskNotes || []).find((n) => n.taskId === taskId && n.by === by && !n.deleted && n.text) || null;
  }

  /** Write, change or (with empty text) remove this person's message on a done task. */
  function setTaskMessage(state, taskId, text, ctx) {
    const task = findTask(state, taskId);
    if (!task) return { ok: false, reason: "gone", errors: [{ field: "_", message: "That task is gone." }] };
    if (!foldLedger(state.ledger).done.has(taskId)) return { ok: false, reason: "not-done", errors: [{ field: "_", message: "Messages go on tasks that are done." }] };
    const clean = cleanText(text, LIMITS.taskNote);
    state.taskNotes = state.taskNotes || [];
    const old = state.taskNotes.find((n) => n.taskId === taskId && n.by === ctx.by);
    const stamp = old ? Math.max(ctx.now, old.updatedAt + 1) : ctx.now; // later than the version it replaces (2.14.2)
    if (!clean) {
      if (!old || old.deleted) return { ok: true, removed: false };
      Object.assign(old, { text: "", deleted: true, updatedAt: stamp, updatedBy: ctx.by });
      return { ok: true, removed: true };
    }
    if (old) Object.assign(old, { text: clean, deleted: false, updatedAt: stamp, updatedBy: ctx.by });
    else state.taskNotes = trimNewest(state.taskNotes.concat([{ id: newId("tn"), taskId, by: ctx.by, text: clean, at: ctx.now, updatedAt: ctx.now, updatedBy: ctx.by, deleted: false }]), LIMITS.taskNotes);
    return { ok: true };
  }

  // ------------------------------------------------------------ saved rewards (tickets, 2.14)
  //
  // A reward can be saved for later: its points are spent when it's approved (or redeemed as equals), and a ticket
  // waits with the person who got it until they use it. Gifts are tickets that cost nothing. Only the holder can use
  // or hand back a ticket; handing back a paid one returns its points (l-tkr-<id>, matching the charge l-tk-<id>).
  // A use-by date is optional; when it passes, the ticket expires and a paid one's points come back (nothing is lost).

  const TICKET_STATUS = ["saved", "used", "returned", "expired"];
  const TICKET_KINDS = ["saved", "gift"];
  const DAY_MS = 86400000;

  /** End of the chosen local day ("YYYY-MM-DD"), or 0 for none; invalid or past dates give an error. */
  function useByFrom(date, now) {
    if (!date) return { ok: true, at: 0 };
    const m = DATE_RE.exec(String(date));
    if (!m) return { ok: false, message: "Pick a date to use it by." };
    const at = new Date(Number(m[1]), Number(m[2]) - 1, Number(m[3]) + 1).getTime() - 1;
    if (!(at > now)) return { ok: false, message: "Pick a day that hasn't passed yet." };
    if (at - now > 400 * DAY_MS) return { ok: false, message: "Pick a day within a year." };
    return { ok: true, at };
  }

  function makeTicket(state, o, ctx) {
    const r = o.reward || {};
    const cost = o.kind === "gift" ? 0 : Math.max(0, r.cost || o.cost || 0);
    const t = {
      id: o.id, kind: o.kind, rewardId: r.id && ID_RE.test(r.id) ? r.id : "", title: cleanText(r.title || o.title, LIMITS.rewardTitle),
      emoji: cleanText(r.emoji || o.emoji || "🎁", 8) || "🎁", note: cleanText(o.note, LIMITS.ticketNote), cost,
      holder: o.holder, giver: o.giver, requestId: o.requestId || "", at: ctx.now, expiresAt: o.expiresAt || 0,
      status: "saved", usedAt: 0, updatedAt: ctx.now, updatedBy: o.holder, deleted: false
    };
    state.tickets = trimNewest((state.tickets || []).concat([t]), LIMITS.tickets);
    if (cost > 0) state.ledger.push({ id: "l-tk-" + t.id, type: "redeem", rewardId: t.rewardId || undefined, title: `🎟️ ${t.title}`, points: -cost, at: ctx.now, by: ctx.by, for: o.holder });
    addActivity(state, { at: ctx.now, by: ctx.by, type: o.kind === "gift" ? "ticket-gift" : "ticket-saved", ref: t.id, text: t.title });
    return t;
  }

  function findTicket(state, id) { return (state.tickets || []).find((t) => t.id === id && !t.deleted) || null; }

  /** Saved tickets (not used, handed back or expired), newest first. who: only that holder's. */
  function savedTickets(state, now, who) {
    return (state.tickets || []).filter((t) => !t.deleted && t.status === "saved" && !(t.expiresAt && now > t.expiresAt) && (!who || t.holder === who))
      .sort((a, b) => b.at - a.at);
  }

  /** Give the partner a reward ticket that costs them nothing (a surprise). Either person can, in any mode. */
  function giftTicket(state, input, ctx) {
    const i = input || {};
    const no = (field, message) => ({ ok: false, errors: [{ field, message }] });
    if (!state.partner) return no("_", "Pair with your partner first.");
    const rw = i.rewardId ? state.rewards.find((x) => x.id === i.rewardId && !x.deleted) : null;
    const title = cleanText(rw ? rw.title : i.title, LIMITS.rewardTitle);
    if (!title) return no("title", "Choose a reward or write one.");
    const by = useByFrom(i.useBy, ctx.now);
    if (!by.ok) return no("useBy", by.message);
    if (savedTickets(state, ctx.now).length >= LIMITS.tickets / 2) return no("_", "There are a lot of saved rewards already. Use some first.");
    const t = makeTicket(state, { id: newId("tk"), kind: "gift", reward: rw ? { id: rw.id, title: rw.title, emoji: rw.emoji } : { title, emoji: i.emoji }, note: i.note, holder: state.partner.deviceId, giver: ctx.by, expiresAt: by.at }, ctx);
    return { ok: true, ticket: t };
  }

  /** The holder uses a saved ticket now: it moves to "Treats enjoyed" and the other person is told. */
  function useTicket(state, id, ctx) {
    const t = findTicket(state, id);
    if (!t || t.holder !== ctx.by) return { ok: false, reason: "not-yours" };
    if (t.status !== "saved") return { ok: false, reason: t.status };
    if (t.expiresAt && ctx.now > t.expiresAt) return { ok: false, reason: "expired" };
    Object.assign(t, { status: "used", usedAt: ctx.now, updatedAt: Math.max(ctx.now, t.updatedAt + 1), updatedBy: t.holder });
    addActivity(state, { at: ctx.now, by: ctx.by, type: "ticket-used", ref: t.id, text: t.title });
    return { ok: true, ticket: t };
  }

  /** The holder hands a saved ticket back; a paid one's points come back. Nobody else can take it away. */
  function returnTicket(state, id, ctx) {
    const t = findTicket(state, id);
    if (!t || t.holder !== ctx.by) return { ok: false, reason: "not-yours" };
    if (t.status !== "saved") return { ok: false, reason: t.status };
    Object.assign(t, { status: "returned", updatedAt: Math.max(ctx.now, t.updatedAt + 1), updatedBy: t.holder });
    const points = refundTicket(state, t, ctx.now);
    addActivity(state, { at: ctx.now, by: ctx.by, type: "ticket-returned", ref: t.id, text: t.title });
    return { ok: true, points };
  }

  function refundTicket(state, t, at) {
    const charge = state.ledger.find((e) => e.id === "l-tk-" + t.id);
    if (!charge || state.ledger.some((e) => e.id === "l-tkr-" + t.id)) return 0;
    const pts = Math.abs(charge.points);
    state.ledger.push({ id: "l-tkr-" + t.id, type: "adjust", points: pts, at: Math.max(at, charge.at), by: t.holder, for: forOf(charge), title: cleanText(`↩️ ${t.title}`, 140) });
    return pts;
  }

  /**
   * Run on every save and sync: tickets past their use-by date expire (a paid one's points come back), and tickets
   * whose request was withdrawn on the other phone are returned. Both phones make the same entries (ids from the
   * ticket). Returns true if anything changed.
   */
  function settleTickets(state, now) {
    let changed = false;
    for (const t of state.tickets || []) {
      if (t.deleted) continue;
      const q = t.requestId ? (state.requests || []).find((x) => x.id === t.requestId) : null;
      if (t.status === "saved" && q && q.status === "withdrawn") {
        Object.assign(t, { status: "returned", updatedAt: Math.max(now, t.updatedAt + 1), updatedBy: t.holder }); changed = true;
      } else if (t.status === "saved" && t.expiresAt && now > t.expiresAt) {
        Object.assign(t, { status: "expired", updatedAt: Math.max(t.expiresAt, t.updatedAt + 1), updatedBy: t.holder }); changed = true;
      }
      if ((t.status === "returned" || t.status === "expired") && refundTicket(state, t, t.status === "expired" ? t.expiresAt : now)) changed = true;
    }
    return changed;
  }

  /** A reminder the day before a saved ticket's use-by date, on the holder's phone. */
  function ticketReminders(state, now, detailed) {
    const out = [];
    for (const t of savedTickets(state, now, state.deviceId)) {
      if (!t.expiresAt) continue;
      const at = t.expiresAt + 1 - DAY_MS - 14 * 3600000; // 10:00 the day before
      if (!(at > now)) continue;
      out.push({ id: "tk-" + t.id.slice(3), kind: "info", at, title: detailed ? `🎟️ ${t.title}` : "Pup Tracker",
        text: detailed ? `Use it by tomorrow${t.cost ? `, or its ${t.cost} points come back` : ""}.` : "A saved reward is due to be used by tomorrow 🎟️" });
    }
    return out;
  }

  // ------------------------------------------------------------ reminders

  function inQuiet(minutes, start, end) {
    if (start === end) return false;
    return start < end ? minutes >= start && minutes < end : minutes >= start || minutes < end;
  }

  /** Shift a timestamp out of quiet hours; returns { at, shifted } (null at = drop). */
  function applyQuietHours(atMs, dueMs, settings, now) {
    if (!settings.quietEnabled) return atMs;
    const qs = parseHHMM(settings.quietStart), qe = parseHHMM(settings.quietEnd);
    if (qs === null || qe === null) return atMs;
    const d = new Date(atMs);
    const mins = d.getHours() * 60 + d.getMinutes();
    if (!inQuiet(mins, qs, qe)) return atMs;
    // Option 1: wait until quiet hours end (if that is still before the deadline).
    const end = new Date(d.getFullYear(), d.getMonth(), d.getDate(), Math.floor(qe / 60), qe % 60);
    if (end.getTime() <= atMs) end.setDate(end.getDate() + 1);
    if (end.getTime() <= dueMs) return end.getTime();
    // Option 2: remind just before quiet hours start instead (the evening before).
    const start = new Date(d.getFullYear(), d.getMonth(), d.getDate(), Math.floor(qs / 60), qs % 60);
    if (start.getTime() > atMs) start.setDate(start.getDate() - 1);
    const early = start.getTime() - 60000;
    return early > now ? early : null;
  }

  /**
   * Decide which reminders should exist right now. The Android side replaces its whole
   * alarm set with this list, so edits, deletions, completions, imports and resets all
   * cancel stale alarms automatically.
   */
  function computeReminders(state, now) {
    const s = state.settings;
    if (!s.notifications || s.paused) return [];
    const lead = clampInt(s.leadMinutes, 0, 10080, 0);
    const { open, folded } = visibleTasks(state);
    const detailed = s.notificationPrivacy === "detailed";
    const r = roles(state);
    const missed = missedAgreement(state, now);
    const since = missed ? agreedSince(state, missed) : Infinity;
    const out = [];
    // One thing to be reminded of: a task, or a routine's steps for one day.
    const remind = (u) => {
      const dueMs = u.dueMs;
      if (!Number.isFinite(dueMs)) return;
      // The person doing the task gets the countdown; an owner gets a single reminder when the pup's task is due.
      const forOther = r.mode !== "solo" && !!u.who && u.who !== state.deviceId;
      const missedNote = (at) => {
        const pts = missed.points * (u.count || 1);
        out.push({
          id: `${u.id}_miss`, task: u.id, kind: "missed", at,
          title: detailed ? `⏰ Missed: ${u.title}` : "Pup Tracker",
          text: forOther ? `${memberNameOf(state, u.who)} missed ${u.count ? "routine steps" : "a task"}${pts ? ` (−${pts} pts)` : ""}.` : `${u.count ? "Routine steps were" : "A task was"} missed${pts ? `: −${pts} pts` : ""}. ${u.count ? "They're" : "It's"} locked now.`
        });
      };
      // A request about it sent in time (2.21.0): no "missed" while it waits; an hour's grace after a late "no".
      const hold = u.hold;
      if (dueMs + MISS_GRACE_MS <= now) {
        if (missed && u.who && dueMs >= since && hold.until > now && !hold.wait && !hold.excuse && !u.handedIn) missedNote(hold.until);
        return;
      }
      const offsets = forOther ? [0] : s.countdown ? COUNTDOWN.concat(lead > 60 ? [lead] : []) : [lead];
      const seen = new Set();
      for (const off of offsets) {
        let at = dueMs - off * 60000;
        if (!s.countdown && !forOther && at <= now) at = dueMs; // single lead time already passed: remind at the deadline
        if (at <= now) continue;
        at = applyQuietHours(at, dueMs, s, now);
        if (at === null || at <= now || seen.has(at)) continue;
        if (u.skipAt && u.skipAt(at)) continue;
        seen.add(at);
        const minutesBefore = Math.round((dueMs - at) / 60000);
        const who2 = forOther ? memberNameOf(state, u.who) : "";
        out.push({
          id: off === 0 || !s.countdown ? u.id : `${u.id}_${off}`, task: u.id,
          // A "Done" button can't hand in proof (or tick a whole routine), so such reminders don't get one.
          ...(u.proof ? { proof: true } : {}),
          at,
          title: detailed ? u.title : "Pup Tracker",
          text: detailed
            ? (minutesBefore > 0 ? `${u.what ? u.what + ", due" : "Due"} ${describeLead(minutesBefore)}` : forOther ? `Due now for ${memberNameOf(state, u.who)}` : u.what ? `${u.what}, due now` : "Due now")
            : `${forOther ? `${who2} has` : "You have"} ${u.generic || "a task"} due ${minutesBefore > 0 ? describeLead(minutesBefore) : "now"} 🐾`
        });
      }
      // With a missed-task agreement: say so a minute after the deadline (the app records it when it next runs).
      const ut = state.tasks.find((t) => t.id === u.id);
      if (missed && u.who && dueMs >= since && !(ut && setOutLate(state, ut)) && !missExcused(state, u.who, dueMs + MISS_GRACE_MS, now, ut) && !u.handedIn) {
        if (!hold.wait && !hold.excuse) missedNote(dueMs + MISS_GRACE_MS);
      }
    };
    for (const t of open) {
      // Handed in and waiting to be checked: no more nudges for it.
      if (pendingSubmission(state, t.id)) continue;
      remind({ id: t.id, dueMs: toMillis(t.due), proof: needsProof(t), who: missTarget(state, t), title: t.title, handedIn: handedInOnTime(state, t), hold: askHold(state, t, now) });
    }
    // Routine steps: one countdown per routine and day, not one per step.
    for (const rt of state.routines || []) {
      if (rt.deleted) continue;
      const days = new Map();
      for (const t of state.tasks) {
        if (t.deleted || t.routineId !== rt.id || folded.done.has(t.id) || folded.failed.has(t.id) || pendingSubmission(state, t.id)) continue;
        const k = routineNoticeId(t); // steps paused for some hours (2.21.0) have their own time
        if (!days.has(k)) days.set(k, []);
        days.get(k).push(t);
      }
      for (const [id, list] of days) {
        const left = list.length, key = String(list[0].due).slice(0, 10);
        const holds = list.map((t) => askHold(state, t, now)), free = holds.findIndex((h) => !h.wait && !h.excuse);
        const late = list.filter((t, i) => !handedInOnTime(state, t) && !holds[i].wait && !holds[i].excuse).length;
        remind({
          id, hold: holds[Math.max(0, free)], dueMs: toMillis(list[0].due), proof: true, who: missTarget(state, list[0]),
          // Never on another day the routine runs too (2.20.3): with a long lead ("1 day before"), tomorrow's reminder
          // came at today's deadline and read like a nudge for the routine just finished.
          skipAt: (ms) => { const k = dateKey(new Date(ms)); return k !== key && routineScheduled(rt, k); },
          title: `${rt.emoji} ${rt.title}`, what: `${left} step${left === 1 ? "" : "s"} left`, generic: "a routine", count: late, handedIn: !late
        });
      }
    }
    out.push(...letterReminders(state, now, detailed));
    out.push(...ticketReminders(state, now, detailed));
    const review = reviewReminder(state, now);
    if (review) out.push(review);
    out.sort((a, b) => a.at - b.at);
    const checkin = checkinReminder(state, now);
    return checkin ? [checkin, ...out.slice(0, LIMITS.reminders - 1)] : out.slice(0, LIMITS.reminders);
  }

  /** The reminder a routine step belongs to: its routine's of that day, or one with its own time after a short pause. */
  function routineNoticeId(t) {
    return `rt-${t.routineId.slice(3)}-${String(t.due).slice(0, 10).replace(/-/g, "")}${t.dueFrom ? "-" + t.due.slice(11, 16).replace(":", "") : ""}`;
  }

  /**
   * Notification ids that should stay on screen (and keep their snoozes): open tasks, a routine's day with steps
   * still to do (today's or a coming one, 2.23.3), letters to this person not opened yet, and the agreement review
   * while it's due.
   */
  function activeNoticeIds(state, now) {
    const { open, folded } = visibleTasks(state);
    const ids = open.map((t) => t.id);
    const groups = new Set(), today = dateKey(new Date(now));
    for (const t of state.tasks) {
      if (t.deleted || !t.routineId || folded.done.has(t.id) || folded.failed.has(t.id) || String(t.due).slice(0, 10) < today) continue;
      groups.add(routineNoticeId(t));
    }
    ids.push(...groups);
    for (const l of state.letters || []) if (!l.deleted && l.to === state.deviceId && !l.openedAt) ids.push("lt-" + l.id.slice(3));
    const due = nextReviewAt(state, state.deviceId);
    if (due) ids.push("review-" + dateKey(new Date(due)).replace(/-/g, ""));
    return ids;
  }

  function memberNameOf(state, id) {
    const m = state.members && state.members[id];
    return (m && m.name) || (state.partner && state.partner.deviceId === id ? state.partner.name : "Your partner");
  }

  /** Reminder id for the daily check-in of a given local date (no dashes, so it stays a valid id). */
  function checkinReminderId(key) { return "checkin-" + key.replace(/-/g, ""); }

  /** The next daily check-in reminder: today at the chosen time unless already checked in, else tomorrow. */
  function checkinReminder(state, now) {
    const s = state.settings;
    if (!s.checkinReminder || !s.notifications || s.paused) return null;
    const t = parseHHMM(s.checkinTime);
    if (t === null) return null;
    const d = new Date(now);
    let when = new Date(d.getFullYear(), d.getMonth(), d.getDate(), Math.floor(t / 60), t % 60);
    if (when.getTime() <= now || hasCheckinOn(state, state.deviceId, dateKey(d))) {
      when = new Date(d.getFullYear(), d.getMonth(), d.getDate() + 1, Math.floor(t / 60), t % 60);
    }
    return { id: checkinReminderId(dateKey(when)), at: when.getTime(), title: "Pup Tracker", text: "Time for a quick check-in 🐾" };
  }

  function describeLead(min) {
    if (min < 60) return `in ${min} min`;
    if (min < 1440) { const h = Math.round(min / 60); return `in ${h} hour${h === 1 ? "" : "s"}`; }
    const d = Math.round(min / 1440); return `in ${d} day${d === 1 ? "" : "s"}`;
  }

  // ------------------------------------------------------------ progress

  function dailyCounts(state, now, days, who) {
    const { effective } = foldLedger(state.ledger, who === undefined ? pointsPerson(state) : who);
    const out = [];
    const today = new Date(now);
    for (let i = days - 1; i >= 0; i--) {
      const d = new Date(today.getFullYear(), today.getMonth(), today.getDate() - i);
      out.push({ key: dateKey(d), date: d, count: 0, points: 0 });
    }
    const idx = new Map(out.map((o, i) => [o.key, i]));
    for (const e of effective) {
      const i = idx.get(dateKey(new Date(e.at)));
      if (i !== undefined) { out[i].count++; out[i].points += e.points; }
    }
    return out;
  }

  function streaks(state, now, who) {
    const { effective } = foldLedger(state.ledger, who === undefined ? pointsPerson(state) : who);
    const days = new Set(effective.map((e) => dateKey(new Date(e.at))));
    const sortedNums = Array.from(days).map((k) => dayNumber(parseDateKey(k))).sort((a, b) => a - b);
    let best = 0, run = 0, prev = null;
    for (const n of sortedNums) { run = prev !== null && n === prev + 1 ? run + 1 : 1; best = Math.max(best, run); prev = n; }
    const t = new Date(now);
    let c = { y: t.getFullYear(), m: t.getMonth() + 1, d: t.getDate() };
    if (!days.has(civilKey(c))) c = addDays(c, -1); // today not done yet does not break the streak
    let current = 0;
    while (days.has(civilKey(c))) { current++; c = addDays(c, -1); }
    return { current, best };
  }

  /** Totals for one person (default: whose points this phone shows). */
  function summary(state, now, who) {
    const person = who === undefined ? pointsPerson(state) : who;
    const folded = foldLedger(state.ledger, person);
    const last14 = dailyCounts(state, now, 14, person);
    const thisWeek = last14.slice(7), lastWeek = last14.slice(0, 7);
    const sum = (arr, k) => arr.reduce((a, b) => a + b[k], 0);
    const t = new Date(now);
    const monthPrefix = `${t.getFullYear()}-${pad(t.getMonth() + 1)}`;
    const monthEntries = folded.effective.filter((e) => dateKey(new Date(e.at)).startsWith(monthPrefix));
    // As switches, each person's own list (2.24.0).
    const theirs = (x) => (doerOf(state, x) || person) === person;
    const open = roles(state).mode === "equal" ? visibleTasks(state).open.filter(theirs) : visibleTasks(state).open;
    const todayKey = dateKey(t);
    const dueToday = state.tasks.filter((x) => !x.deleted && typeof x.due === "string" && x.due.startsWith(todayKey) && (roles(state).mode !== "equal" || theirs(x)));
    return {
      balance: folded.balance, earned: folded.earned, spent: folded.spent,
      completedTotal: folded.effective.length, open: open.length,
      today: { due: dueToday.length, done: dueToday.filter((x) => folded.done.has(x.id)).length },
      week: { days: thisWeek, count: sum(thisWeek, "count"), points: sum(thisWeek, "points") },
      lastWeek: { count: sum(lastWeek, "count"), points: sum(lastWeek, "points") },
      month: { count: monthEntries.length, points: monthEntries.reduce((a, e) => a + e.points, 0) },
      streak: streaks(state, now, person),
      redemptions: folded.redemptions
    };
  }

  // ------------------------------------------------------------ who does what, and what waits for you (2.6.0)

  /**
   * Which side of a relationship a task (or routine, goal) is on, seen from `me`: "mine" (I do it: I'm the pup, it was
   * set for me, or it's just me), "theirs" (they do it and I oversee it), or "shared" (nothing says who it's for).
   */
  function taskSide(state, task, me) {
    const who = roles(state).mode === "solo" ? me : doerOf(state, task);
    return who === null ? "shared" : who === me ? "mine" : "theirs";
  }

  /** Today's tasks on the given sides (all when `sides` is empty): how many are due and how many are done. */
  function todayCounts(state, now, me, sides) {
    const folded = foldLedger(state.ledger);
    const key = dateKey(new Date(now));
    const due = state.tasks.filter((t) => !t.deleted && typeof t.due === "string" && t.due.startsWith(key)
      && (!sides || !sides.length || sides.includes(taskSide(state, t, me))));
    return { due: due.length, done: due.filter((t) => folded.done.has(t.id)).length };
  }

  const ATTENTION_TAB = { alert: "connect", request: "tasks", proof: "tasks", consequence: "agreements", agreement: "agreements", review: "agreements", letter: "connect", late: "tasks", yellow: "tasks" };
  /**
   * What in one relationship waits for `me` to act, most urgent first: the partner's yellow or red check-in, requests
   * to answer, proof to check, a consequence to accept or decline, agreements to agree to or acknowledge, agreements
   * due a review, letters ready to open, then my own (or shared) tasks that are late. Each: { kind, id, at, tab }.
   */
  function attention(state, me, now) {
    const out = [], seen = new Set();
    const add = (kind, id, at, extra) => { if (seen.has(kind + id)) return; seen.add(kind + id); out.push({ kind, id, at, tab: ATTENTION_TAB[kind], ...(extra || {}) }); };
    const alert = partnerAlert(state, now);
    if (alert) add("alert", alert.id, alert.at, { color: alert.color });
    for (const q of state.requests || []) if (!q.deleted && q.to === me && q.status === "pending") add("request", q.id, q.at);
    for (const x of proofToReview(state, me)) add("proof", x.id, x.at);
    for (const q of state.consequences || []) if (!q.deleted && q.to === me && q.status === "pending") add("consequence", q.id, q.at);
    const asked = new Set();
    if (state.partner) {
      for (const a of state.agreements || []) {
        if (a.deleted) continue;
        const st = agreementStatus(state, a, now);
        const waits = SHARED_KINDS.includes(a.kind) ? st.waiting.includes(me) : a.createdBy !== me && !st.agreed.includes(me);
        if (waits) { asked.add(a.id); add("agreement", a.id, a.updatedAt); }
      }
    }
    for (const a of agreementsToReview(state, me, now)) if (!asked.has(a.id)) add("review", a.id, a.updatedAt);
    for (const l of state.letters || []) if (!l.deleted && l.to === me && l.by !== me && !l.openedAt && letterReady(state, l, now)) add("letter", l.id, l.at);
    const folded = foldLedger(state.ledger);
    const yb = yellowBoard(state, me, now);
    for (const x of yb.decide.concat(yb.review)) add("yellow", x.task.id, x.checkin.at);
    const late = state.tasks.filter((t) => !t.deleted && !folded.done.has(t.id) && !folded.failed.has(t.id)
      && taskSide(state, t, me) !== "theirs" && toMillis(t.due) < now && !pendingSubmission(state, t.id));
    for (const t of late) if (!setOutLate(state, t) && (!t.routineId || stepOnBoard(state, t, now))) add("late", t.id, toMillis(t.due));
    return out;
  }

  const BADGES = [
    { id: "first-paw", emoji: "🐾", name: "First paw", hint: "Complete your first task", test: (s) => s.completedTotal >= 1 },
    { id: "good-pup", emoji: "🦴", name: "Good pup", hint: "Complete 10 tasks", test: (s) => s.completedTotal >= 10 },
    { id: "best-in-show", emoji: "🏆", name: "Best in show", hint: "Complete 50 tasks", test: (s) => s.completedTotal >= 50 },
    { id: "three-day", emoji: "🌱", name: "Three-day trot", hint: "Complete something 3 days in a row", test: (s) => s.streak.best >= 3 },
    { id: "week-walk", emoji: "🌈", name: "Week-long walk", hint: "Complete something 7 days in a row", test: (s) => s.streak.best >= 7 },
    { id: "treat-jar", emoji: "🍪", name: "Treat jar", hint: "Earn 100 points", test: (s) => s.earned >= 100 },
    { id: "first-treat", emoji: "🎁", name: "Treat time", hint: "Redeem your first reward", test: (s) => s.redemptions >= 1 }
  ];

  function badges(state, now, who) {
    const s = summary(state, now, who);
    const trophies = (state.goals || []).filter((g) => !g.deleted && goalFinished(g))
      .map((g) => ({ id: "goal-" + g.id, emoji: g.emoji, name: g.title, hint: "Training goal reached", earned: true, goal: true }));
    return BADGES.map((b) => ({ id: b.id, emoji: b.emoji, name: b.name, hint: b.hint, earned: !!b.test(s) })).concat(trophies);
  }

  // ------------------------------------------------------------ check-ins (traffic light)

  /** Device ids whose agreement counts: this phone, plus the paired partner if any. */
  function consentMembers(state) {
    const ids = [state.deviceId];
    if (state.partner && state.partner.deviceId && state.partner.deviceId !== state.deviceId) ids.push(state.partner.deviceId);
    return ids;
  }

  function trimNewest(list, max) {
    const sorted = list.slice().sort((a, b) => (a.at - b.at) || (a.id < b.id ? -1 : a.id > b.id ? 1 : 0));
    return sorted.length > max ? sorted.slice(sorted.length - max) : sorted;
  }

  function validateCheckinInput(input, opts) {
    const strict = !!(opts && opts.strict);
    const errors = [];
    const i = input || {};
    if (!CHECKIN_COLORS.includes(i.color)) errors.push({ field: "color", message: "Choose green, yellow or red." });
    const mood = i.mood === undefined || i.mood === null || i.mood === "" ? 0 : Number(i.mood);
    if (!Number.isInteger(mood) || mood < 0 || mood > 5) errors.push({ field: "mood", message: "Mood must be 1–5." });
    if (i.needs !== undefined && !Array.isArray(i.needs)) errors.push({ field: "needs", message: "Needs must be a list." });
    const rawNeeds = Array.isArray(i.needs) ? i.needs : [];
    if (strict && (rawNeeds.length > NEEDS.length || rawNeeds.some((n) => !NEEDS.includes(n)))) errors.push({ field: "needs", message: "Unknown need." });
    const needs = NEEDS.filter((n) => rawNeeds.includes(n));
    if (strict && typeof i.note !== "string") errors.push({ field: "note", message: "Note must be text." });
    if (strict && typeof i.note === "string" && i.note.length > LIMITS.checkinNote) errors.push({ field: "note", message: "Note is too long." });
    const note = cleanText(i.note, LIMITS.checkinNote);
    if (strict && typeof i.private !== "boolean") errors.push({ field: "private", message: "must be true/false" });
    return { ok: errors.length === 0, errors, value: { color: i.color, mood: Number.isInteger(mood) ? mood : 0, needs, note, private: i.private === true } };
  }

  /**
   * Record how this person is doing. Red means stop: it pauses this person's participation
   * immediately (reminders stop, the partner sees it) and only they can resume.
   */
  function addCheckin(state, input, ctx) {
    const v = validateCheckinInput(input);
    if (!v.ok) return { ok: false, errors: v.errors };
    const c = { id: newId("c"), at: ctx.now, by: ctx.by, ...v.value, updatedAt: ctx.now, updatedBy: ctx.by, deleted: false };
    state.checkins.push(c);
    state.checkins = trimNewest(state.checkins, LIMITS.checkins);
    if (!c.private) addActivity(state, { at: ctx.now, by: ctx.by, type: "checkin", ref: c.id, text: c.color });
    let paused = false;
    if (c.color === "red" && !state.settings.paused) {
      state.settings.paused = true; state.settings.pausedAt = ctx.now; paused = true;
      touchMember(state, ctx.now);
      addActivity(state, { at: ctx.now, by: ctx.by, type: "paused", ref: c.id, text: "" });
    }
    // Red also sets aside every open consequence for this person, and returns any points.
    let setAside = 0;
    if (c.color === "red") {
      for (const q of state.consequences || []) {
        if (!q.deleted && q.to === ctx.by && (q.status === "pending" || q.status === "accepted")) { closeConsequence(state, q, "declined", ctx); setAside++; }
      }
    }
    return { ok: true, checkin: c, paused, setAside };
  }

  /** Only the author can remove a check-in. The tombstone keeps no note or needs. */
  function deleteCheckin(state, id, ctx) {
    const c = state.checkins.find((x) => x.id === id && !x.deleted);
    if (!c || c.by !== ctx.by) return { ok: false };
    Object.assign(c, { deleted: true, note: "", needs: [], mood: 0, updatedAt: Math.max(ctx.now, c.updatedAt + 1), updatedBy: ctx.by });
    return { ok: true };
  }

  function hasCheckinOn(state, by, key) {
    return (state.checkins || []).some((c) => !c.deleted && c.by === by && dateKey(new Date(c.at)) === key);
  }

  function latestCheckin(state, by) {
    let best = null;
    for (const c of state.checkins || []) if (!c.deleted && c.by === by && (!best || c.at > best.at || (c.at === best.at && c.id > best.id))) best = c;
    return best;
  }

  /** One entry per day for the last `days` days: the most serious colour that person reported that day. */
  function checkinHistory(state, by, now, days) {
    const rank = { green: 1, yellow: 2, red: 3 };
    const t = new Date(now);
    const out = [];
    for (let i = days - 1; i >= 0; i--) {
      const d = new Date(t.getFullYear(), t.getMonth(), t.getDate() - i);
      out.push({ key: dateKey(d), date: d, color: null, count: 0 });
    }
    const idx = new Map(out.map((o, i) => [o.key, i]));
    for (const c of state.checkins || []) {
      if (c.deleted || c.by !== by) continue;
      const i = idx.get(dateKey(new Date(c.at)));
      if (i === undefined) continue;
      out[i].count++;
      if (!out[i].color || rank[c.color] > rank[out[i].color]) out[i].color = c.color;
    }
    return out;
  }

  /** The partner's latest yellow/red check-in from the last 24 hours, if any. */
  function partnerAlert(state, now) {
    if (!state.partner) return null;
    const c = latestCheckin(state, state.partner.deviceId);
    return c && c.color !== "green" && now - c.at < 24 * 3600000 ? c : null;
  }

  // ------------------------------------------------------------ kind notes (praise)

  function sendNote(state, input, ctx) {
    const i = input || {};
    const errors = [];
    const file = i.file ? cleanFile(i.file) : null;
    if (i.file && !file) errors.push({ field: "_", message: "That file can't be sent." });
    if (file && !partnerTakesMedia(state) && !(typeof i.chat === "string" && i.chat)) errors.push({ field: "_", message: `${state.partner ? cleanText(state.partner.name, LIMITS.name) || "Your partner" : "Your partner"} has turned off pictures and voice messages from you.` });
    const typed = cleanText(i.text, LIMITS.noteText);
    // A file by itself still has words, for older apps (they show only the words) and the chat list.
    const text = typed || (file ? fileLabel(file) : "");
    const clicks = i.clicks === undefined || i.clicks === null || i.clicks === "" ? 0 : Number(i.clicks);
    if (!Number.isInteger(clicks) || clicks < 0 || clicks > LIMITS.clicks) errors.push({ field: "clicks", message: `Send 1–${LIMITS.clicks} clicks at a time.` });
    if (!text && !clicks) errors.push({ field: "text", message: "Write a few kind words." });
    if (clicks > 0) {
      const why = canClick(state);
      if (why) errors.push({ field: "_", message: why });
    }
    const points = i.points === undefined || i.points === null || i.points === "" ? 0 : Number(i.points);
    if (!Number.isInteger(points) || points < 0 || points > LIMITS.praiseMax) errors.push({ field: "points", message: `Bonus points must be 0–${LIMITS.praiseMax}.` });
    // A group chat (2.9) carries words only: clicks and points belong to one relationship.
    const chat = typeof i.chat === "string" && ID_RE.test(i.chat) ? i.chat : "";
    if (chat && (clicks || points)) errors.push({ field: "_", message: "Clicks and points go in a chat with one person." });
    if (chat && !text) errors.push({ field: "text", message: "Write a message." });
    const reply = cleanReply(i.reply);
    const r = roles(state);
    if (points > 0 && r.mode === "owner-pup" && r.owner !== ctx.by) errors.push({ field: "points", message: "Only the pup earns points, so only the owner can add bonus points." });
    if (errors.length) return { ok: false, errors };
    const note = {
      id: typeof i.id === "string" && ID_RE.test(i.id) ? i.id : newId("n"), at: ctx.now, by: ctx.by, to: chat ? "" : state.partner ? state.partner.deviceId : "",
      text, emoji: NOTE_EMOJI.includes(i.emoji) ? i.emoji : NOTE_EMOJI[0], points,
      ...(clicks > 0 ? { clicks } : {}),
      ...(chat ? { chat, name: cleanText(state.profile.name, LIMITS.name) } : {}),
      ...(reply ? { reply } : {}),
      ...(file ? { file, ...(typed ? {} : { fileOnly: true }) } : {}),
      updatedAt: ctx.now, updatedBy: ctx.by, deleted: false
    };
    state.notes.push(note);
    state.notes = trimNewest(state.notes, LIMITS.notes);
    // Bonus points use the existing "adjust" ledger type, so older app versions can still read the ledger.
    if (points > 0) state.ledger.push({ id: "l-" + note.id, type: "adjust", points, at: ctx.now, by: ctx.by, for: note.to || ctx.by, title: cleanText(`${note.emoji} ${text || "Click!"}`, 140) });
    // A plain click is just a click: it plays and notifies, and isn't recorded (2.8.1). Since messages (2.9), only
    // ones that give points go into Recent activity: a conversation isn't activity.
    if (points > 0) addActivity(state, { at: ctx.now, by: ctx.by, type: clicks ? "clicked" : "praise", ref: note.id, text: clicks ? (clicks > 1 ? `×${clicks}${text ? " " + text : ""}` : text) : text });
    return { ok: true, note };
  }

  /**
   * A click without words or points (2.8.1). It travels as a note, so the partner's phone plays the clicker and shows a
   * notification, but it isn't a kind note: not listed, not in Recent activity, and gone after a day (CLICK_KEEP_MS,
   * whatever "Keep for" says; long enough that a sync can't bring it back as a new click).
   */
  function isPlainClick(n) { return !!n && n.clicks > 0 && !n.text && !n.points; }
  const CLICK_KEEP_MS = 86400000;

  // ------------------------------------------------------------ clicker

  /**
   * Who may click whom. A click is a note with `clicks` (it plays the clicker on the partner's phone).
   * The owner clicks the pup; paired equals may click each other. Nobody gets clicked while paused.
   */
  function canClick(state) {
    if (!state.partner) return "Pair with your partner first.";
    const r = roles(state);
    if (r.mode === "owner-pup" && r.owner !== state.deviceId) return "Clicks go from the owner to the pup. You can click yourself instead.";
    const pm = state.members && state.members[state.partner.deviceId];
    if (pm && pm.paused) return `${pm.name || "Your partner"} is taking a break, so clicks are off until they resume.`;
    return "";
  }

  function selfClickAgreement(state, now) {
    return (state.agreements || []).filter((a) => !a.deleted && a.kind === "selfclick" && agreementStatus(state, a, now).active)
      .sort((x, y) => y.updatedAt - x.updatedAt)[0] || null;
  }

  /**
   * The relationships besides this one where this phone's person is the pup (2.18.5). Their owner's self-click rule
   * follows them: as equals ("we both lead") or on their own, self-clicks would otherwise be free, so a pup could pair
   * with someone as a switch just to click themselves for nothing.
   */
  function pupElsewhere(state, others) {
    const here = state.partner ? state.partner.deviceId : "";
    return (others || []).filter((o) => {
      if (!o || o === state || !o.partner || o.partner.deviceId === here || o.deviceId !== state.deviceId) return false;
      const r = roles(o);
      return r.mode === "owner-pup" && r.pup === o.deviceId;
    });
  }

  /**
   * A pup may click themselves for the price agreed with the owner (a "selfclick" agreement).
   * As switches it's the same for both (2.24.0). On your own it is free, unless this person is someone's pup in another
   * relationship (`others`: this phone's other relationships): then they click themselves there, at the price agreed
   * with that owner (2.18.5).
   */
  function canSelfClick(state, now, others) {
    const r = roles(state);
    if (r.mode === "owner-pup" && r.owner === state.deviceId) return { ok: false, cost: 0, reason: "Owners click their pup instead." };
    if (r.mode !== "owner-pup") {
      const held = pupElsewhere(state, others);
      if (held.length) {
        const priced = held.find((o) => selfClickAgreement(o, now));
        const o = priced || held[0], name = memberNameOf(o, o.partner.deviceId);
        return { ok: false, cost: 0, heldBy: o.partner.deviceId, reason: priced
          ? `As ${name}'s pup, you click yourself with ${name}, at the price you both agreed.`
          : `As ${name}'s pup, self-clicks wait until you and ${name} agree a price.` };
      }
    }
    const a = selfClickAgreement(state, now);
    if (!a && r.mode !== "solo") return { ok: false, cost: 0, reason: `Agree a self-click price with ${r.mode === "equal" ? memberNameOf(state, state.partner.deviceId) : "your owner"} in Agreements first.` };
    const cost = a ? a.points : 0;
    const bal = foldLedger(state.ledger, earnerFor(state, state.deviceId)).balance;
    if (cost > bal) return { ok: false, cost, reason: `A self-click costs ${cost} pts. You need ${cost - bal} more.` };
    return { ok: true, cost, agreement: a };
  }

  function selfClick(state, ctx, others) {
    const can = canSelfClick(state, ctx.now, others);
    if (!can.ok) return { ok: false, errors: [{ field: "_", message: can.reason }] };
    if (can.cost > 0) {
      const who = earnerFor(state, ctx.by);
      const e = { id: newId("l-sc"), type: "adjust", points: -can.cost, at: ctx.now, by: ctx.by, for: who, title: "🔔 Self-click" };
      state.ledger.push(e);
      addActivity(state, { at: ctx.now, by: ctx.by, type: "self-click", ref: e.id, text: `${can.cost} pts` });
    }
    return { ok: true, cost: can.cost };
  }

  // ------------------------------------------------------------ live alerts for the partner's phone

  /**
   * What this phone did for `toId` in the last day, as short notification texts. They travel with every
   * sync, so the partner's phone can show a notification even while its app is closed ("Live
   * notifications"). The receiver shows each id once; the alerts themselves are never stored.
   */
  /**
   * More things the partner hears about (2.13.6): tasks finished, ticked off for them, changed or removed; routines
   * finished; missed tasks forgiven; rewards added or used; self-clicks; goals; answers to agreements; breaks. The id's
   * last part says which wording the receiver shows (it picks the words itself, see LiveAlerts.privateText).
   */
  /** " · due Mar 1, 21:00" for a notification, or "". */
  function shortDue(due) {
    const c = parseLocal(due);
    if (!c) return "";
    return ` · due ${["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"][c.m - 1]} ${c.d}, ${due.slice(11, 16)}`;
  }

  function moreAlertsFor(state, toId, now, name, add) {
    const me = state.deviceId, r = roles(state);
    // Saved rewards (2.14): a ticket used, given, saved as equals, or handed back.
    for (const t of state.tickets || []) {
      if (t.deleted) continue;
      const what = `${t.emoji} ${t.title}`;
      if (t.holder === me && t.status === "used") add(`tku:${t.id}`, t.usedAt, "ticket-used", `🎟️ ${name} is using a saved reward`, what);
      if (t.holder === me && t.status === "returned") add(`tkr:${t.id}`, t.updatedAt, "ticket-returned", `↩️ ${name} handed back a saved reward`, what);
      if (t.giver === me && t.holder === toId && t.kind === "gift") add(`tkg:${t.id}`, t.at, "ticket-gift", `🎁 ${name} gave you a reward`, what + (t.note ? ` · ${t.note}` : ""));
      if (t.giver === me && t.holder === me && t.kind === "saved" && !t.requestId && r.mode === "equal") add(`tks:${t.id}`, t.at, "ticket-saved", `🎟️ ${name} saved a reward for later`, what);
    }
    const tasks = new Map((state.tasks || []).map((t) => [t.id, t]));
    const approved = new Set((state.submissions || []).filter((x) => !x.deleted && x.status === "approved").map((x) => x.taskId));
    // Do they hear about what I finish? The owner of a pup, or a partner as equals.
    const watches = r.mode === "owner-pup" ? r.pup === me && r.owner === toId : r.mode === "equal";
    const pts = (p) => (p ? ` (+${p} pts)` : "");
    for (const e of state.ledger || []) {
      if (e.by !== me) continue;
      if (e.type === "complete") {
        const t = tasks.get(e.taskId);
        if (!t || t.routineId || approved.has(e.taskId)) continue; // routines: once for all steps; proof: "approved your task"
        if (forOf(e) === toId) add(`dn:${e.id}:yours`, e.at, "done", `✅ ${name} marked your task done`, e.title + pts(e.points));
        else if (watches) add(`dn:${e.id}:mine`, e.at, "done", `✅ ${name} finished a task`, e.title + pts(e.points));
      }
      if (e.type === "forgive" && forOf(e) === toId) add(`fg:${e.id}`, e.at, "forgive", `💖 ${name} forgave a missed task`, String(e.title || "").replace(/^Forgiven:\s*/, "") + (e.points ? ` (+${Math.abs(e.points)} pts back)` : ""));
      if (e.type === "redeem" && forOf(e) === me && !String(e.id).startsWith("l-rq-") && !String(e.id).startsWith("l-tk-")) add(`ru:${e.id}`, e.at, "reward-used", `🎁 ${name} used a reward`, `${e.title} (${Math.abs(e.points)} pts)`);
      if (String(e.id).startsWith("l-sc") && (r.mode === "equal" || (r.mode === "owner-pup" && r.owner === toId))) add(`sc:${e.id}`, e.at, "self-click", `🔔 ${name} clicked themselves`, `${Math.abs(e.points)} pts`);
    }
    // A routine: once, when all of a day's steps are done (by me, for me).
    if (r.mode === "owner-pup" ? r.pup === me && r.owner === toId : r.mode === "equal") {
      const folded = foldLedger(state.ledger);
      for (const rt of state.routines || []) {
        if (rt.deleted || (r.mode === "equal" && (doerOf(state, rt) || me) !== me)) continue;
        const byDay = new Map();
        for (const t of state.tasks) if (!t.deleted && t.routineId === rt.id) { const k = String(t.due).slice(0, 10); if (!byDay.has(k)) byDay.set(k, []); byDay.get(k).push(t); }
        for (const [k, list] of byDay) {
          const done = list.map((t) => folded.done.get(t.id));
          if (!list.length || done.some((c) => !c)) continue;
          const last = done.sort((a, b) => b.at - a.at)[0];
          if (last.by !== me) continue;
          add(`rf:${rt.id}:${k.replace(/-/g, "")}`, last.at, "routine-done", `${rt.emoji} ${name} finished ${rt.title}`, `${list.length} step${list.length === 1 ? "" : "s"}${pts(done.reduce((s, c) => s + (c.points || 0), 0))}`);
        }
      }
    }
    // What I did, from my activity: tasks of theirs changed or removed, rewards and goals added, agreements answered, breaks.
    const leadsThem = (x) => !!x && (r.mode === "owner-pup" ? r.pup === toId && r.owner === me : r.mode === "equal" && (doerOf(state, x) || toId) === toId);
    const forThem = (t) => !!t && !t.routineId && leadsThem(t);
    for (const a of state.activity || []) {
      if (a.by !== me || !a.at) continue;
      const t = tasks.get(a.ref);
      if (a.type === "task-edited" && forThem(t) && !t.deleted) add(`te:${a.ref}:${a.at}`, a.at, "task-edit", `✏️ ${name} changed a task`, `${t.title}${shortDue(t.due)}`);
      if (a.type === "task-deleted" && forThem(t)) add(`tx:${a.ref}:${a.at}`, a.at, "task-removed", `🗑️ ${name} removed a task`, a.text);
      if (a.type === "reward-added" && (r.mode === "owner-pup" ? r.owner === me && r.pup === toId : r.mode === "equal")) add(`rn:${a.ref}`, a.at, "reward-new", `🎁 New reward from ${name}`, a.text);
      if (a.type === "goal-added" && leadsThem((state.goals || []).find((g) => g.id === a.ref))) add(`gn:${a.ref}`, a.at, "goal-new", `🎯 New goal from ${name}`, a.text);
      if (a.type === "agreement-agreed" || a.type === "agreement-acknowledged" || a.type === "agreement-withdrawn") {
        const yes = a.type !== "agreement-withdrawn";
        add(`aa:${a.ref}:${a.at}:${yes ? "yes" : "no"}`, a.at, "agreement-answer", yes ? `📜 ${name} agreed` : `📜 ${name} withdrew from an agreement`, a.text);
      }
      if ((a.type === "paused" && !a.ref) || a.type === "resumed") add(`pz:${a.at}:${a.type === "paused" ? "on" : "off"}`, a.at, "pause", a.type === "paused" ? `⏸️ ${name} is taking a break` : `▶️ ${name} is back from their break`, a.type === "paused" ? "Their reminders and tasks are on hold. Nothing is lost." : "");
    }
  }

  function alertsFor(state, toId, now) {
    if (!toId) return [];
    const me = state.deviceId, name = cleanText(state.profile.name, LIMITS.name) || "Your partner";
    const since = now - 86400000;
    const out = [];
    // extra (2.9): { name } who it's really from (a group message the hub passes on). Kind "relay" isn't shown: it
    // tells a group's hub that a member changed something there, so it passes it on now, even with its app closed.
    const add = (id, at, kind, title, text, extra) => { if (at >= since && at <= now + 60000) out.push({ id, at, kind, title: cleanText(title, 80), text: cleanText(text || "", LIMITS.alertText), ...(extra || {}) }); };
    for (const n of state.notes || []) {
      if (n.deleted || n.by !== me || n.to !== toId || n.chat) continue;
      if (n.clicks) add("n:" + n.id, n.at, "click", `🔔 ${name} clicked you${n.clicks > 1 ? ` ×${n.clicks}` : ""}`, n.text + (n.points ? ` (+${n.points} pts)` : ""));
      else if (n.points) add("n:" + n.id, n.at, "gift", `🦴 ${name} gave you ${n.points} pts`, n.text);
      else add("n:" + n.id, n.at, "note", `💬 ${name}`, n.text);
    }
    // Messages (2.9): group chats, reactions, invitations and joins.
    const groups = new Map((state.chats || []).filter((g) => !g.deleted).map((g) => [g.id, g]));
    const notesById = new Map((state.notes || []).map((n) => [n.id, n]));
    for (const g of groups.values()) {
      const theirs = memberStatus(state, toId, g.id);
      if (g.hub === me && theirs === "" ) add(`gi:${g.id}`, g.at, "note", `💬 ${name} invited you to a group chat`, g.name);
      // Pack board (2.10): asked to join a leaderboard the hub started.
      if (g.hub === me && theirs === "joined" && g.board && g.board.on && g.board.since && boardStatus(state, toId, g.id) === "") add(`gb:${g.id}:${g.board.since}`, g.board.since, "note", `🏆 ${name} started a pack leaderboard`, `${g.name}: join it to see how everyone's doing this week`);
      if (g.hub === toId) {
        const mine = stateRecord(state, me, g.id);
        if (mine && mine.status === "joined") add(`gj:${g.id}:${mine.joinedAt}`, mine.joinedAt, "note", `💬 ${name} joined ${g.name}`, "");
        let latest = 0;
        for (const list of [state.notes || [], state.reactions || [], state.chatStates || []]) for (const x of list) if (x.chat === g.id && x.by === me) latest = Math.max(latest, x.updatedAt || 0);
        if (latest) add(`rl:${g.id}:${latest}`, latest, "relay", "", "");
      }
      if (g.hub !== me && g.hub !== toId) continue;
      if (g.hub === me && theirs !== "joined") continue;
      for (const n of state.notes || []) {
        if (n.chat !== g.id || n.deleted || n.by === toId || (g.hub === toId && n.by !== me)) continue;
        const who = n.by === me ? name : (n.name || "Someone");
        add("n:" + n.id, n.at, "chat", `💬 ${who} in ${g.name}`, n.text, { name: who });
      }
    }
    for (const r of state.reactions || []) {
      const n = notesById.get(r.note);
      if (!r.emoji || !n || n.deleted || n.by !== toId || r.by === toId) continue;
      const g = r.chat ? groups.get(r.chat) : null;
      if (r.chat && (!g || (g.hub === toId ? r.by !== me : g.hub !== me))) continue;
      const who = r.by === me ? name : (r.name || "Someone");
      add(`rx:${r.id}:${REACTIONS.indexOf(r.emoji)}`, r.updatedAt, "reaction", `${who} reacted ${r.emoji}`, n.text, { name: who });
    }
    for (const q of state.requests || []) {
      if (q.deleted) continue;
      if (q.by === me && q.to === toId && q.status === "pending") add("rq:" + q.id, q.at, "request", `🙋 ${name} asks`, requestLabel(q));
      if (q.to === me && q.by === toId && q.updatedBy === me && (q.status === "approved" || q.status === "declined"))
        add(`ra:${q.id}:${q.status}`, q.updatedAt, "answer", q.status === "approved" ? `✅ ${name} approved` : `${name} declined`, requestLabel(q));
    }
    for (const q of state.consequences || []) {
      if (q.deleted) continue;
      if (q.by === me && q.to === toId && q.status === "pending") add("q:" + q.id, q.at, "consequence", `⚖️ ${name} gave you a consequence`, q.title);
      if (q.to === me && q.by === toId && q.updatedBy === me && ["accepted", "declined", "done"].includes(q.status))
        add(`qa:${q.id}:${q.status}`, q.updatedAt, "answer", `⚖️ ${name} ${q.status === "done" ? "finished" : q.status}`, q.title);
    }
    for (const e of state.ledger || []) {
      if (e.type === "miss" && e.by === me && now - e.at < 86400000) {
        const title = String(e.title || "").replace(/^⏰ Missed( \(after talking\))?:\s*/, "");
        const pts = e.points ? ` (−${Math.abs(e.points)} pts)` : "";
        if (forOf(e) === toId) add("x:" + e.id, e.at, "missed", "⏰ A task was missed", title + pts);
        else if (forOf(e) === me) add("x:" + e.id, e.at, "missed", `⏰ ${name} missed a task`, title + pts);
      }
      if (e.id.startsWith("l-d-") && e.by === me && forOf(e) === toId) add("d:" + e.id, e.at, "deduction", `➖ ${name} took ${Math.abs(e.points)} pts`, String(e.title || "").replace(/^➖\s*/, ""));
    }
    // After their yellow check-in: what I said about their tasks (2.10.3).
    for (const t of state.tasks) {
      if (t.deleted || !t.yellow || t.updatedBy !== me || now - (t.yellowAt || 0) > 86400000 || missTarget(state, t) !== toId) continue;
      add(`yd:${t.id}:${t.yellowAt}`, t.yellowAt, "note", t.yellow === "due" ? `💛 ${name}: still due` : `💛 ${name}: this can wait`, t.title);
    }
    for (const x of state.submissions || []) {
      if (x.deleted) continue;
      if (x.by === me && x.status === "pending" && proofReviewer(state, x) === toId) add("pf:" + x.id, x.at, "proof", `${x.walkId ? "🚶" : "📸"} ${name} handed in ${x.walkId ? "a walk" : "a task"}`, `${x.title} — tap to check it`);
      if (x.by === toId && x.reviewedBy === me && (x.status === "approved" || x.status === "returned")) {
        add(`pa:${x.id}:${x.status}`, x.reviewedAt, "proof-answer", x.status === "approved" ? `✅ ${name} approved your proof` : `↩️ ${name} sent a task back`, x.title + (x.reply ? `: ${x.reply}` : ""));
      }
    }
    for (const c of state.checkins || []) {
      if (c.deleted || c.private || c.by !== me || c.color === "green") continue;
      add("c:" + c.id, c.at, "checkin", c.color === "red" ? `🔴 ${name} called red` : `🟡 ${name} checked in yellow`, c.color === "red" ? "Please check in gently." : "");
    }
    for (const t of state.tasks || []) {
      if (t.deleted || t.routineId || t.assignee !== toId || t.updatedBy !== me) continue;
      if ((state.tasks || []).some((o) => o.seriesId === t.seriesId && o.createdAt < t.createdAt)) continue; // only a new task, not its next repeat
      add("t:" + t.id, t.createdAt, "task", `🐾 New task from ${name}`, t.title);
    }
    const r = roles(state);
    for (const rt of state.routines || []) {
      if (!rt.deleted && rt.createdBy === me && r.mode !== "solo" && doerOf(state, rt) === toId) add("rt:" + rt.id, rt.createdAt, "task", `${rt.emoji} New routine from ${name}`, rt.title);
    }
    for (const e of state.ledger || []) {
      if (e.id.startsWith("l-rb-") && e.by === me && forOf(e) === toId) add("rb:" + e.id, e.at, "note", "🔥 Streak bonus!", `${String(e.title || "").replace(/^🔥\s*/, "")} (+${e.points} pts)`);
    }
    for (const g of state.goals || []) {
      if (g.deleted || r.mode === "solo" || doerOf(state, g) !== toId) continue;
      for (const st of g.stages) {
        if (!st.doneAt || st.doneBy !== me) continue;
        const last = st === g.stages[g.stages.length - 1];
        add(`gs:${g.id}:${st.id}:${st.round}`, st.doneAt, "note", last && goalFinished(g) ? `🏆 Goal reached: ${g.title}` : `${g.emoji} ${name} marked a stage done`, `${st.title}${st.points ? ` (+${st.points} pts)` : ""}`);
      }
    }
    for (const l of state.letters || []) {
      if (l.deleted) continue;
      if (l.by === me && l.to === toId && !l.openedAt) add("lt:" + l.id, l.at, "note", `💌 ${name} sealed a letter for you`, l.title ? `“${l.title}”. It stays sealed until it's time.` : "It stays sealed until it's time.");
      if (l.to === me && l.by === toId && l.openedAt) add("lo:" + l.id, l.openedAt, "note", `💌 ${name} opened your letter`, l.title);
    }
    for (const a of state.agreements || []) {
      if (a.deleted || !SHARED_KINDS.includes(a.kind) || a.updatedBy !== me) continue;
      if (agreementStatus(state, a, now).waiting.includes(toId)) add(`ag:${a.id}:${a.updatedAt}`, a.updatedAt, "agreement", `📜 ${name} proposed an agreement`, a.title);
    }
    moreAlertsFor(state, toId, now, name, add);
    return out.sort((x, y) => y.at - x.at).slice(0, LIMITS.alerts);
  }

  /**
   * Kind notes on this phone (2.5.10): not removed here, and newer than its "Keep for" (settings.notesKeep, the same
   * choices as Recent activity). Newest first.
   */
  function visibleNotes(state, now) {
    const from = activityCutoff({ activityKeep: state.settings && state.settings.notesKeep }, now);
    const hidden = new Set(state.hiddenNotes || []);
    return (state.notes || []).filter((n) => !n.deleted && !hidden.has(n.id) && n.at >= from && !isPlainClick(n)).sort((a, b) => b.at - a.at);
  }

  /**
   * Remove a note from this phone only, whoever sent it (2.5.10). The partner keeps their copy, and it doesn't come
   * back here when they sync (its id is remembered). Bonus points it gave stay in the ledger.
   */
  function hideNote(state, id) {
    if (!(state.notes || []).some((n) => n.id === id)) return { ok: false };
    state.hiddenNotes = (state.hiddenNotes || []).filter((x) => x !== id).concat(id).slice(-LIMITS.notes * 2);
    state.notes = state.notes.filter((n) => n.id !== id);
    return { ok: true };
  }

  /**
   * Forget notes older than this phone's "Keep for", and those removed here (a partner's sync brings them back to the
   * list, and this takes them out again). Only this phone's copy changes. Returns how many were removed.
   */
  function pruneNotes(state, now) {
    if (!Array.isArray(state.notes)) return 0;
    const from = activityCutoff({ activityKeep: state.settings && state.settings.notesKeep }, now);
    const hidden = new Set(state.hiddenNotes || []);
    const before = state.notes.length;
    state.notes = state.notes.filter((n) => !hidden.has(n.id) && (isPlainClick(n) ? n.at >= now - CLICK_KEEP_MS : n.at >= from));
    pruneChats(state);
    return before - state.notes.length;
  }

  /** The ids of notes removed on this phone, as saved (anything else is dropped). */
  function cleanHiddenNotes(list) {
    return Array.isArray(list) ? list.filter((x) => typeof x === "string" && ID_RE.test(x)).slice(-LIMITS.notes * 2) : [];
  }

  /** Before 2.5.10: only the sender could remove a note, from both phones. Kept for older data and tests. */
  function deleteNote(state, id, ctx) {
    const n = state.notes.find((x) => x.id === id && !x.deleted);
    if (!n || n.by !== ctx.by) return { ok: false };
    Object.assign(n, { deleted: true, text: "", updatedAt: Math.max(ctx.now, n.updatedAt + 1), updatedBy: ctx.by });
    delete n.file; delete n.fileOnly; // an unsent picture or voice message goes from every phone
    return { ok: true };
  }

  // ------------------------------------------------------------ messages (2.9): chats, reactions, groups

  // Kind notes became a messenger. A message is still a note (older phones keep showing them as notes); new are
  // replies (`reply`), reactions (state.reactions), "seen" and group membership (state.chatStates), and group chats
  // (state.chats). A chat is "p:<partner>" (the two of you) or "g:<group id>".
  //
  // Group chats: partners are usually paired only with the person who made the group (the hub). The hub's phone
  // passes each member's messages, reactions and seen marks on to the others (relayGroups), and is the only one who
  // can change the group. Each member joins only by saying yes, and sees the names of people who joined, never of
  // people who were only invited. Everyone is the only authority for their own reactions and status.

  /** A short, stable hash of a string as 16 hex digits (record ids made from other ids). Not for security. */
  function shortHash(s) {
    let a = 0x811c9dc5, b = 0x01000193 ^ 0x5bd1e995;
    for (let i = 0; i < s.length; i++) {
      const c = s.charCodeAt(i);
      a = Math.imul(a ^ c, 0x01000193) >>> 0;
      b = Math.imul(b ^ c, 0x5bd1e995) >>> 0;
      b ^= b >>> 15;
    }
    return a.toString(16).padStart(8, "0") + (b >>> 0).toString(16).padStart(8, "0");
  }

  function cleanReply(r) {
    if (!isObj(r) || typeof r.id !== "string" || !ID_RE.test(r.id)) return null;
    return { id: r.id, name: cleanText(r.name, LIMITS.name), text: cleanText(r.text, LIMITS.quote) };
  }

  function parseChat(key) {
    const m = /^([pg]):([A-Za-z0-9_-]{1,64})$/.exec(String(key || ""));
    return m ? { kind: m[1] === "p" ? "pair" : "group", id: m[2] } : null;
  }
  function chatKeyOf(n, st) { return n.chat ? "g:" + n.chat : "p:" + (st.partner ? st.partner.deviceId : ""); }

  function groupIn(st, gid) { return (st.chats || []).find((g) => g.id === gid) || null; }
  function stateRecord(st, by, chat) { return (st.chatStates || []).find((x) => x.by === by && x.chat === chat) || null; }
  /** A member's answer to a group: "joined", "declined", "left", or "" (only invited). */
  function memberStatus(st, by, gid) { const r = stateRecord(st, by, gid); return r ? r.status : ""; }

  /** The relationships a chat lives in, and whether this phone is the group's hub. */
  function chatHome(states, key, me) {
    const c = parseChat(key);
    if (!c) return null;
    if (c.kind === "pair") {
      const st = states.find((x) => x.partner && x.partner.deviceId === c.id);
      return st ? { kind: "pair", id: c.id, key, states: [st], all: [st], hub: false, group: null } : null;
    }
    const all = states.filter((st) => groupIn(st, c.id));
    if (!all.length) return null;
    const live = all.filter((st) => !groupIn(st, c.id).deleted);
    const g = groupIn((live[0] || all[0]), c.id);
    const hub = g.hub === me;
    // The hub writes to members who joined; a member writes to the hub's relationship.
    const states2 = hub ? live.filter((st) => memberStatus(st, st.partner.deviceId, c.id) === "joined") : live;
    return { kind: "group", id: c.id, key, states: states2, all, live, hub, group: g };
  }

  /**
   * Everything shown in one chat: messages, reactions and status records, newest copy of each. In a group the hub
   * takes from each member's relationship only what that member wrote (plus its own), so nobody can pass off a
   * message as someone else's; a member trusts the hub.
   */
  function chatItems(states, key, me) {
    const home = chatHome(states, key, me);
    if (!home) return { notes: [], reactions: [], states: [] };
    const notes = new Map(), reactions = new Map(), recs = new Map();
    const take = (map, x) => { const old = map.get(x.id); map.set(x.id, old ? newer(old, x) : x); };
    for (const st of home.all) {
      const partner = st.partner ? st.partner.deviceId : "";
      const mine = (x) => home.kind !== "group" || !home.hub || x.by === partner || x.by === me;
      const inChat = (x) => (home.kind === "pair" ? !x.chat : x.chat === home.id);
      const hidden = new Set(st.hiddenNotes || []);
      for (const n of st.notes || []) if (inChat(n) && mine(n) && !hidden.has(n.id)) take(notes, n);
      for (const r of st.reactions || []) if ((home.kind === "pair" ? !r.chat : r.chat === home.id) && mine(r)) take(reactions, r);
      for (const r of st.chatStates || []) if (r.chat === (home.kind === "pair" ? "" : home.id) && mine(r)) take(recs, r);
    }
    return {
      notes: Array.from(notes.values()).sort((a, b) => (a.at - b.at) || (a.id < b.id ? -1 : 1)),
      reactions: Array.from(reactions.values()), // with taken-back ones (emoji ""), so they travel too
      states: Array.from(recs.values())
    };
  }

  /** Messages shown in a chat: not unsent, not removed here, not a plain click, newer than "Keep for". */
  function chatMessages(states, key, me, now) {
    const st0 = states[0];
    const from = activityCutoff({ activityKeep: st0 && st0.settings && st0.settings.notesKeep }, now);
    return chatItems(states, key, me).notes.filter((n) => !n.deleted && !isPlainClick(n) && n.at >= from);
  }

  function mySeen(states, key, me) {
    const home = chatHome(states, key, me);
    if (!home) return 0;
    const chat = home.kind === "pair" ? "" : home.id;
    let at = 0;
    for (const st of home.all) { const r = stateRecord(st, me, chat); if (r) at = Math.max(at, r.seenAt || 0); }
    return at;
  }

  /** Messages from others you haven't seen; since: count nothing older (this phone's update to 2.9, see app.js). */
  function unreadCount(states, key, me, now, since) {
    const seen = Math.max(mySeen(states, key, me), since || 0);
    return chatMessages(states, key, me, now).filter((n) => n.by !== me && n.at > seen).length;
  }

  /**
   * The chats on this phone: one per partner, then groups (including invitations). Each has { key, kind, name,
   * last, unread, status } where status is "hub", "joined" or "invited" for groups. Newest conversation first.
   */
  function chatList(states, me, now, since) {
    const out = [];
    for (const st of states) {
      if (!st.partner) continue;
      const key = "p:" + st.partner.deviceId;
      const msgs = chatMessages(states, key, me, now);
      const m = st.members && st.members[st.partner.deviceId];
      out.push({ key, kind: "pair", partner: st.partner.deviceId, name: (m && m.name) || st.partner.name || "Partner", last: msgs[msgs.length - 1] || null, unread: unreadCount(states, key, me, now, since) });
    }
    const seen = new Set();
    for (const st of states) for (const g of st.chats || []) {
      if (seen.has(g.id) || g.deleted) continue;
      seen.add(g.id);
      const key = "g:" + g.id, home = chatHome(states, key, me);
      if (!home || !home.live.length) continue;
      const status = home.hub ? "hub" : memberStatus(home.live[0], me, g.id);
      if (status === "declined" || status === "left") continue;
      const msgs = status === "" ? [] : chatMessages(states, key, me, now);
      out.push({ key, kind: "group", group: g.id, hub: g.hub, name: g.name, status: status === "" ? "invited" : status, last: msgs[msgs.length - 1] || null, unread: status === "" ? 1 : unreadCount(states, key, me, now, since) });
    }
    const when = (c) => (c.last ? c.last.at : 0);
    return out.sort((a, b) => (b.status === "invited") - (a.status === "invited") || when(b) - when(a));
  }

  /** Who is in a group, as this phone may show them: [{ id, name, status }] (the hub first). */
  function groupPeople(states, gid, me) {
    const home = chatHome(states, "g:" + gid, me);
    if (!home) return [];
    if (!home.hub) return home.group.members.map((m) => ({ id: m.id, name: m.id === me ? "You" : m.name, status: m.id === home.group.hub ? "hub" : "joined" }));
    const out = [{ id: me, name: "You", status: "hub" }];
    for (const st of home.live) {
      const p = st.partner.deviceId, m = st.members && st.members[p];
      out.push({ id: p, name: (m && m.name) || st.partner.name || "Partner", status: memberStatus(st, p, gid) || "invited" });
    }
    return out;
  }

  /** Send in a chat. input: { text, reply, points, clicks }. Returns { ok, note, changed: [states] } or { ok:false, errors }. */
  function sendChatMessage(states, key, input, ctx) {
    const home = chatHome(states, key, ctx.by);
    if (!home) return { ok: false, errors: [{ field: "_", message: "That chat isn't there any more." }] };
    if (home.kind === "pair") {
      const res = sendNote(home.states[0], input, ctx);
      return res.ok ? { ...res, changed: [home.states[0]] } : res;
    }
    if (!home.hub && memberStatus(home.live[0], ctx.by, home.id) !== "joined") return { ok: false, errors: [{ field: "_", message: "Join the group first." }] };
    if (!home.states.length) return { ok: false, errors: [{ field: "_", message: home.hub ? "Nobody has joined yet. Messages can go once someone says yes." : "This group has ended." }] };
    const id = newId("n");
    let note = null;
    for (const st of home.states) {
      const res = sendNote(st, { ...input, chat: home.id, id, points: 0, clicks: 0 }, ctx);
      if (!res.ok) return res;
      note = res.note;
    }
    return { ok: true, note, changed: home.states.slice() };
  }

  /** Your reaction to a message: one per person; the same emoji again (or "") takes it back. */
  function reactTo(states, key, noteId, emoji, ctx) {
    if (emoji && !REACTIONS.includes(emoji)) return { ok: false };
    const home = chatHome(states, key, ctx.by);
    if (!home || !chatItems(states, key, ctx.by).notes.some((n) => n.id === noteId && !n.deleted)) return { ok: false };
    const chat = home.kind === "pair" ? "" : home.id;
    const id = "x-" + shortHash(noteId + "|" + ctx.by);
    const old = chatItems(states, key, ctx.by).reactions.find((r) => r.id === id);
    const value = old && old.emoji === emoji ? "" : emoji;
    const targets = home.states;
    for (const st of targets) {
      st.reactions = st.reactions || [];
      const rec = st.reactions.find((r) => r.id === id);
      const upd = { id, note: noteId, chat, by: ctx.by, name: cleanText(st.profile.name, LIMITS.name), emoji: value, at: ctx.now, updatedAt: Math.max(ctx.now, rec ? rec.updatedAt + 1 : 0), updatedBy: ctx.by, deleted: false };
      if (rec) Object.assign(rec, upd); else st.reactions.push(upd);
      st.reactions = trimNewest(st.reactions, LIMITS.reactions);
    }
    return { ok: true, emoji: value, changed: targets.slice() };
  }

  /** Take back a message you sent, from everyone's chat (points it gave stay, as before). */
  function unsendMessage(states, key, noteId, ctx) {
    const changed = [];
    const home = chatHome(states, key, ctx.by);
    for (const st of home ? (home.kind === "group" ? home.live : home.states) : []) if (deleteNote(st, noteId, ctx).ok) changed.push(st);
    return { ok: changed.length > 0, changed };
  }

  /** Your own record in a chat (seen, joined…), written everywhere the chat lives. */
  function setMyChatState(states, key, patch, ctx) {
    const home = chatHome(states, key, ctx.by);
    if (!home) return [];
    const chat = home.kind === "pair" ? "" : home.id;
    const targets = home.kind === "pair" ? home.states : home.live;
    const id = "cs-" + shortHash(chat + "|" + ctx.by);
    for (const st of targets) {
      st.chatStates = st.chatStates || [];
      let rec = st.chatStates.find((r) => r.id === id);
      if (!rec) { rec = { id, by: ctx.by, chat, name: "", status: "", board: "", joinedAt: 0, seenAt: 0, at: ctx.now, updatedAt: 0, updatedBy: ctx.by, deleted: false }; st.chatStates.push(rec); }
      Object.assign(rec, patch, { name: cleanText(st.profile.name, LIMITS.name), updatedAt: Math.max(ctx.now, rec.updatedAt + 1), updatedBy: ctx.by });
      st.chatStates = trimNewest(st.chatStates, LIMITS.chatStates);
    }
    return targets.slice();
  }

  /** You've read a chat up to its newest message: tells the others ("Seen"). Only changes anything when there's more. */
  function markChatSeen(states, key, ctx) {
    const msgs = chatMessages(states, key, ctx.by, ctx.now);
    const last = msgs.length ? msgs[msgs.length - 1].at : 0;
    if (!last || mySeen(states, key, ctx.by) >= last) return [];
    return setMyChatState(states, key, { seenAt: last }, ctx);
  }

  /** "Seen" under your newest message: the names of those who've read up to it. */
  function seenBy(states, key, me, now) {
    const msgs = chatMessages(states, key, me, now);
    const last = msgs[msgs.length - 1];
    if (!last || last.by !== me) return [];
    return chatItems(states, key, me).states.filter((r) => r.by !== me && (r.seenAt || 0) >= last.at && r.status !== "left").map((r) => r.by);
  }

  function cleanGroupName(name) { return cleanText(name, LIMITS.groupName); }

  /**
   * Start a group chat with some of your partners (each must still say yes). Returns { ok, group, changed }.
   * Each relationship gets its own copy of the group: the hub, that person, and whoever has joined.
   */
  function createGroup(states, input, ctx) {
    const name = cleanGroupName(input && input.name);
    const ids = Array.from(new Set((input && input.members) || []));
    const errors = [];
    if (!name) errors.push({ field: "name", message: "Give the group a name." });
    const picked = states.filter((st) => st.partner && ids.includes(st.partner.deviceId));
    if (picked.length < 2) errors.push({ field: "members", message: "Pick at least two people." });
    if (picked.length > LIMITS.groupMembers - 1) errors.push({ field: "members", message: `At most ${LIMITS.groupMembers - 1} people.` });
    if (errors.length) return { ok: false, errors };
    const id = newId("g");
    for (const st of picked) {
      st.chats = st.chats || [];
      st.chats.push({ id, name, hub: ctx.by, members: [], at: ctx.now, updatedAt: ctx.now, updatedBy: ctx.by, deleted: false });
    }
    relayGroups(states, ctx.by, ctx.now); // fills in each copy's member list
    return { ok: true, group: groupIn(picked[0], id), changed: picked };
  }

  /** The hub renames a group or changes who's in it (removing someone ends it for them). */
  function editGroup(states, gid, input, ctx) {
    const home = chatHome(states, "g:" + gid, ctx.by);
    if (!home || !home.hub) return { ok: false, errors: [{ field: "_", message: "Only the person who started the group can change it." }] };
    const name = cleanGroupName(input && input.name) || home.group.name;
    const ids = new Set((input && input.members) || home.live.map((st) => st.partner.deviceId));
    if (ids.size < 1) return { ok: false, errors: [{ field: "members", message: "Keep at least one person, or end the group." }] };
    if (ids.size > LIMITS.groupMembers - 1) return { ok: false, errors: [{ field: "members", message: `At most ${LIMITS.groupMembers - 1} people.` }] };
    const changed = [];
    for (const st of states) {
      if (!st.partner) continue;
      const g = groupIn(st, gid), want = ids.has(st.partner.deviceId);
      if (want && !g) { st.chats = st.chats || []; st.chats.push({ id: gid, name, hub: ctx.by, members: [], at: ctx.now, updatedAt: ctx.now, updatedBy: ctx.by, deleted: false }); changed.push(st); }
      else if (g && (g.deleted === want || g.name !== name)) { Object.assign(g, { name, deleted: !want, updatedAt: Math.max(ctx.now, g.updatedAt + 1), updatedBy: ctx.by }); changed.push(st); }
    }
    relayGroups(states, ctx.by, ctx.now);
    return { ok: true, changed };
  }

  function endGroup(states, gid, ctx) {
    const home = chatHome(states, "g:" + gid, ctx.by);
    if (!home || !home.hub) return { ok: false, changed: [] };
    const changed = [];
    for (const st of home.all) { const g = groupIn(st, gid); if (!g.deleted) { Object.assign(g, { deleted: true, updatedAt: Math.max(ctx.now, g.updatedAt + 1), updatedBy: ctx.by }); changed.push(st); } }
    return { ok: true, changed };
  }

  /** A member says yes ("joined"), no ("declined") or leaves ("left"). */
  function answerGroup(states, gid, status, ctx) {
    if (!["joined", "declined", "left"].includes(status)) return { ok: false, changed: [] };
    const home = chatHome(states, "g:" + gid, ctx.by);
    if (!home || home.hub || !home.live.length) return { ok: false, changed: [] };
    const changed = setMyChatState(states, "g:" + gid, status === "joined" ? { status, joinedAt: ctx.now } : { status }, ctx);
    return { ok: true, changed };
  }

  /**
   * The hub's job: for each group this phone started, bring every member who joined up to date with what the others
   * wrote (messages since they joined, reactions, seen and joined/left marks), and keep each copy's member list
   * right. Returns the relationships that changed (to save and sync).
   */
  function relayGroups(states, me, now) {
    const changed = new Set();
    const ids = new Set();
    for (const st of states) for (const g of st.chats || []) if (g.hub === me) ids.add(g.id);
    for (const gid of ids) {
      const key = "g:" + gid, home = chatHome(states, key, me);
      if (!home) continue;
      const items = chatItems(states, key, me);
      const people = new Map();
      for (const st of home.live) {
        const p = st.partner.deviceId, m = st.members && st.members[p];
        people.set(p, { st, name: cleanText((m && m.name) || st.partner.name || "Partner", LIMITS.name), status: memberStatus(st, p, gid), joinedAt: (stateRecord(st, p, gid) || {}).joinedAt || 0 });
      }
      const nameOf = (id) => (people.has(id) ? people.get(id).name : id === me ? cleanText(states[0].profile.name, LIMITS.name) : "");
      const joined = Array.from(people.entries()).filter(([, x]) => x.status === "joined");
      const boardOn = home.live.some((st) => groupIn(st, gid).board && groupIn(st, gid).board.on);
      const rows = boardOn ? hubBoardRows(home, me, now) : [];
      const since = boardOn ? Math.max(...home.live.map((st) => (groupIn(st, gid).board || {}).since || 0)) : 0;
      for (const st of home.live) {
        const p = st.partner.deviceId, who = people.get(p);
        const g = groupIn(st, gid);
        const members = [{ id: me, name: nameOf(me) }, { id: p, name: who.name }]
          .concat(joined.filter(([id]) => id !== p).map(([id, x]) => ({ id, name: x.name })));
        if (JSON.stringify(members) !== JSON.stringify(g.members)) {
          Object.assign(g, { members, updatedAt: Math.max(now, g.updatedAt + 1), updatedBy: me });
          changed.add(st);
        }
        // The pack board (2.10): only someone who joined it sees it, and then only the others who joined it too.
        const inBoard = boardOn && who.status === "joined" && boardStatus(st, p, gid) === "in";
        const board = { on: boardOn, since, rows: inBoard ? rows : [] };
        if (JSON.stringify(board) !== JSON.stringify(g.board || { on: false, since: 0, rows: [] })) {
          Object.assign(g, { board, updatedAt: Math.max(now, g.updatedAt + 1), updatedBy: me });
          changed.add(st);
        }
        if (who.status !== "joined") continue;
        const put = (listName, x, extra) => {
          st[listName] = st[listName] || [];
          const have = st[listName].find((y) => y.id === x.id);
          if (have && have.updatedAt >= x.updatedAt) return;
          const copy = { ...x, ...extra };
          if (have) Object.assign(have, copy); else st[listName].push(copy);
          changed.add(st);
        };
        for (const n of items.notes) if (n.by !== p && n.at >= who.joinedAt) put("notes", n, { name: nameOf(n.by) || n.name || "" });
        const shown = new Set(st.notes.filter((n) => n.chat === gid).map((n) => n.id));
        for (const r of items.reactions) {
          if (r.by !== p && shown.has(r.note)) put("reactions", r, { name: nameOf(r.by) || r.name || "" });
        }
        for (const r of items.states) if (r.by !== p) put("chatStates", r, { name: nameOf(r.by) || r.name || "" });
      }
    }
    return Array.from(changed);
  }

  // ------------------------------------------------------------ pack board (2.10)
  // A group's hub who leads everyone in it can start a leaderboard. Each member decides to join it ("in") or not
  // ("out") and can change their mind; only those who joined see it, and only others who joined. The hub's phone
  // works the numbers out from what it already shares with each of them, so nobody can make up their own.

  const BOARD_ANSWERS = ["", "in", "out"];
  /** Midnight starting this week's Monday (local time). */
  function weekStart(now) { const t = new Date(now); return new Date(t.getFullYear(), t.getMonth(), t.getDate() - ((t.getDay() + 6) % 7)).getTime(); }
  function boardStatus(st, by, gid) { const r = stateRecord(st, by, gid); return (r && r.board) || ""; }
  /** The hub leads this person (owner and pup, the hub as owner). */
  function leadsIn(st, me) { const r = roles(st); return r.mode === "owner-pup" && r.owner === me; }

  /** One person's numbers this week, as a relationship's data has them. */
  function packStats(st, who, now) {
    const from = weekStart(now), folded = foldLedger(st.ledger, who);
    const done = folded.effective.filter((e) => e.at >= from);
    const bonus = (st.ledger || []).filter((e) => e.type === "adjust" && e.points > 0 && forOf(e) === who && e.at >= from);
    const points = done.concat(bonus).reduce((a, e) => a + e.points, 0);
    return { week: points, tasks: done.length, streak: streaks(st, now, who).current, balance: folded.balance };
  }

  /** The hub's rows: everyone who joined the group and the board and is led by the hub. */
  function hubBoardRows(home, me, now) {
    const rows = [];
    for (const st of home.live) {
      const p = st.partner.deviceId;
      if (memberStatus(st, p, home.id) !== "joined" || boardStatus(st, p, home.id) !== "in" || !leadsIn(st, me)) continue;
      const m = st.members && st.members[p];
      rows.push({ id: p, name: cleanText((m && m.name) || st.partner.name || "Partner", LIMITS.name), ...packStats(st, p, now), away: !!(m && m.paused) });
    }
    return rows;
  }

  /** Ranked for showing: by points this week, then tasks; someone taking a break comes last, unranked. */
  function rankBoard(rows) {
    const sorted = rows.slice().sort((a, b) => (a.away - b.away) || (b.week - a.week) || (b.tasks - a.tasks) || a.name.localeCompare(b.name));
    let rank = 0, prev = null;
    return sorted.map((r, i) => {
      if (r.away) return { ...r, rank: 0 };
      if (!prev || prev.week !== r.week || prev.tasks !== r.tasks) rank = i + 1;
      prev = r;
      return { ...r, rank };
    });
  }

  /**
   * A group's board as this phone may show it: { on, allowed (hub: may switch it on), mine ("", "in", "out"),
   * rows (ranked; [] unless you're the hub or joined it) }.
   */
  function packBoard(states, gid, me, now) {
    const home = chatHome(states, "g:" + gid, me);
    if (!home || !home.live.length) return null;
    const g = groupIn(home.live[0], gid), on = !!(g.board && g.board.on);
    if (home.hub) {
      const allowed = home.live.every((st) => leadsIn(st, me));
      return { on, allowed, mine: "", hub: true, rows: on ? rankBoard(hubBoardRows(home, me, now)) : [],
        answers: home.live.filter((st) => memberStatus(st, st.partner.deviceId, gid) === "joined").map((st) => ({ id: st.partner.deviceId, answer: boardStatus(st, st.partner.deviceId, gid) })) };
    }
    const mine = boardStatus(home.live[0], me, gid);
    return { on, allowed: false, mine, hub: false, rows: on && mine === "in" ? rankBoard(g.board.rows) : [] };
  }

  /** The hub switches the board on or off (on only where it leads everyone in the group). */
  function setPackBoard(states, gid, on, ctx) {
    const home = chatHome(states, "g:" + gid, ctx.by);
    if (!home || !home.hub) return { ok: false, errors: [{ field: "_", message: "Only the person who started the group can do this." }], changed: [] };
    if (on && !home.live.every((st) => leadsIn(st, ctx.by))) return { ok: false, errors: [{ field: "_", message: "A leaderboard is only for a group of people you lead." }], changed: [] };
    const changed = [];
    for (const st of home.live) {
      const g = groupIn(st, gid);
      if (!!(g.board && g.board.on) === !!on) continue;
      Object.assign(g, { board: { on: !!on, since: on ? ctx.now : 0, rows: [] }, updatedAt: Math.max(ctx.now, g.updatedAt + 1), updatedBy: ctx.by });
      changed.push(st);
    }
    for (const st of relayGroups(states, ctx.by, ctx.now)) if (!changed.includes(st)) changed.push(st);
    return { ok: true, changed };
  }

  /** A member joins the board ("in") or stays out / leaves it ("out"). */
  function answerPackBoard(states, gid, answer, ctx) {
    if (answer !== "in" && answer !== "out") return { ok: false, changed: [] };
    const home = chatHome(states, "g:" + gid, ctx.by);
    if (!home || home.hub || !home.live.length || memberStatus(home.live[0], ctx.by, gid) !== "joined") return { ok: false, changed: [] };
    return { ok: true, changed: setMyChatState(states, "g:" + gid, { board: answer }, ctx) };
  }

  // Validation of the new records (and the new note fields) ------------------------------

  function validateReactionRecord(r, path, errors) {
    if (!isObj(r)) return fail(errors, path, "must be an object");
    validateMeta(r, path, errors, ["at", "updatedAt"]);
    if (typeof r.note !== "string" || !ID_RE.test(r.note)) fail(errors, `${path}.note`, "invalid");
    if (typeof r.chat !== "string" || (r.chat && !ID_RE.test(r.chat))) fail(errors, `${path}.chat`, "invalid");
    if (typeof r.emoji !== "string" || (r.emoji && !REACTIONS.includes(r.emoji))) fail(errors, `${path}.emoji`, "unsupported value");
  }
  function cleanReaction(r) {
    return { id: r.id, note: r.note, chat: r.chat, by: r.by, name: cleanText(r.name, LIMITS.name), emoji: r.emoji, at: r.at, updatedAt: r.updatedAt, updatedBy: String(r.updatedBy || r.by), deleted: false };
  }
  function validateChatStateRecord(r, path, errors) {
    if (!isObj(r)) return fail(errors, path, "must be an object");
    validateMeta(r, path, errors, ["at", "updatedAt"]);
    if (typeof r.chat !== "string" || (r.chat && !ID_RE.test(r.chat))) fail(errors, `${path}.chat`, "invalid");
    if (!["", "joined", "declined", "left"].includes(r.status)) fail(errors, `${path}.status`, "unsupported value");
    if (r.board !== undefined && !BOARD_ANSWERS.includes(r.board)) fail(errors, `${path}.board`, "unsupported value");
    for (const k of ["joinedAt", "seenAt"]) if (!Number.isFinite(r[k]) || r[k] < 0) fail(errors, `${path}.${k}`, "invalid timestamp");
  }
  function cleanChatState(r) {
    return { id: r.id, by: r.by, chat: r.chat, name: cleanText(r.name, LIMITS.name), status: r.status, board: r.board || "", joinedAt: r.joinedAt, seenAt: r.seenAt, at: r.at, updatedAt: r.updatedAt, updatedBy: String(r.updatedBy || r.by), deleted: false };
  }
  function validateGroupRecord(g, path, errors) {
    if (!isObj(g)) return fail(errors, path, "must be an object");
    validateMeta(g, path, errors, ["at", "updatedAt"]);
    if (typeof g.hub !== "string" || !ID_RE.test(g.hub)) fail(errors, `${path}.hub`, "invalid");
    if (typeof g.name !== "string" || g.name.length > LIMITS.groupName || (!g.deleted && !cleanGroupName(g.name))) fail(errors, `${path}.name`, "invalid");
    if (!Array.isArray(g.members) || g.members.length > LIMITS.groupMembers) return fail(errors, `${path}.members`, "invalid");
    g.members.forEach((m, i) => { if (!isObj(m) || typeof m.id !== "string" || !ID_RE.test(m.id) || typeof m.name !== "string" || m.name.length > LIMITS.name) fail(errors, `${path}.members[${i}]`, "invalid"); });
    if (g.board === undefined) return;
    const b = g.board;
    if (!isObj(b) || typeof b.on !== "boolean" || !Number.isFinite(b.since) || b.since < 0 || !Array.isArray(b.rows) || b.rows.length > LIMITS.groupMembers) return fail(errors, `${path}.board`, "invalid");
    const num = (x) => Number.isInteger(x) && Math.abs(x) <= 10000000;
    b.rows.forEach((r, i) => {
      if (!isObj(r) || typeof r.id !== "string" || !ID_RE.test(r.id) || typeof r.name !== "string" || r.name.length > LIMITS.name || typeof r.away !== "boolean"
        || !["week", "tasks", "streak", "balance"].every((k) => num(r[k]))) fail(errors, `${path}.board.rows[${i}]`, "invalid");
    });
  }
  function cleanGroup(g) {
    return { id: g.id, name: cleanGroupName(g.name), hub: g.hub, members: g.members.map((m) => ({ id: m.id, name: cleanText(m.name, LIMITS.name) })),
      board: g.board ? { on: g.board.on, since: g.board.since, rows: g.board.rows.map((r) => ({ id: r.id, name: cleanText(r.name, LIMITS.name), week: r.week, tasks: r.tasks, streak: r.streak, balance: r.balance, away: r.away })) } : { on: false, since: 0, rows: [] }, at: g.at, updatedAt: g.updatedAt, updatedBy: String(g.updatedBy || g.hub), deleted: g.deleted };
  }

  /**
   * Merging the new records: everyone is the only authority for their own reactions and chat records, and only a
   * group's hub may change the group (a member's copy comes only from the hub).
   */
  function mergeChatData(local, remote) {
    const me = local.deviceId, partner = local.partner ? local.partner.deviceId : "";
    const own = (l, r) => (l.by === me ? l : newer(l, r));
    const theirReactions = (remote.reactions || []).filter((r) => r.by !== me || !(local.reactions || []).some((x) => x.id === r.id));
    const theirStates = (remote.chatStates || []).filter((r) => r.by !== me || !(local.chatStates || []).some((x) => x.id === r.id));
    const theirGroups = (remote.chats || []).filter((g) => g.hub === partner && g.hub !== me);
    return {
      reactions: trimNewest(mergeById(local.reactions || [], theirReactions, own), LIMITS.reactions),
      chatStates: trimNewest(mergeById(local.chatStates || [], theirStates, own), LIMITS.chatStates),
      chats: trimNewest(mergeById(local.chats || [], theirGroups, (l, r) => (l.hub === me ? l : newer(l, r))), LIMITS.groups)
    };
  }

  /** Forget reactions and records of messages that are gone, and the messages of groups that ended. */
  function pruneChats(state) {
    const ended = new Set((state.chats || []).filter((g) => g.deleted).map((g) => g.id));
    if (ended.size) state.notes = (state.notes || []).filter((n) => !n.chat || !ended.has(n.chat));
    const ids = new Set((state.notes || []).map((n) => n.id));
    state.reactions = (state.reactions || []).filter((r) => ids.has(r.note));
  }

  // ------------------------------------------------------------ agreements (rules, limits, aftercare)

  function validateAgreementInput(input, opts) {
    const strict = !!(opts && opts.strict);
    const errors = [];
    const i = input || {};
    if (!AGREEMENT_KINDS.includes(i.kind)) errors.push({ field: "kind", message: "Choose what kind of agreement this is." });
    const title = cleanText(i.title, LIMITS.agreementTitle);
    if (!title) errors.push({ field: "title", message: "Give it a short name." });
    if (strict && typeof i.title === "string" && i.title.length > LIMITS.agreementTitle) errors.push({ field: "title", message: "Too long." });
    if (strict && i.details !== undefined && (typeof i.details !== "string" || i.details.length > LIMITS.agreementDetails)) errors.push({ field: "details", message: "Too long." });
    const details = cleanText(i.details, LIMITS.agreementDetails);
    const reviewOn = i.reviewOn ? String(i.reviewOn) : "";
    if (reviewOn && !parseDateKey(reviewOn)) errors.push({ field: "reviewOn", message: "Choose a valid date." });
    // Points only apply to consequences: how many points accepting it costs (agreed in advance).
    const rawPoints = i.points === undefined || i.points === null || i.points === "" ? 0 : Number(i.points);
    if (!Number.isInteger(rawPoints) || rawPoints < 0 || rawPoints > LIMITS.penaltyMax) errors.push({ field: "points", message: `Points must be 0–${LIMITS.penaltyMax}.` });
    // For a deduction allowance, points is the most one deduction may take, so it must be at least 1.
    if (i.kind === "deduction" && Number.isInteger(rawPoints) && rawPoints < 1) errors.push({ field: "points", message: `Set the most one deduction can take (1–${LIMITS.penaltyMax}).` });
    const points = (i.kind === "consequence" || i.kind === "deduction" || i.kind === "selfclick" || i.kind === "missed") && Number.isInteger(rawPoints) ? Math.min(LIMITS.penaltyMax, Math.max(0, rawPoints)) : 0;
    return { ok: errors.length === 0, errors, value: { kind: i.kind, title, details, reviewOn, points } };
  }

  /** Limits and aftercare needs belong to the person who set them; rules are shared. */
  function canEditAgreement(a, by) { return SHARED_KINDS.includes(a.kind) || a.createdBy === by; }

  function setConsent(a, by, yes, now) {
    const prev = a.consents && a.consents[by];
    a.consents = { ...(a.consents || {}), [by]: { v: a.updatedAt, yes, at: Math.max(now, prev ? prev.at + 1 : 0) } };
  }

  /**
   * Add or change an agreement. Any change to the wording is a new version: earlier agreement
   * no longer counts, so a changed rule needs both people to agree again.
   */
  function saveAgreement(state, id, input, ctx) {
    const v = validateAgreementInput(input);
    if (!v.ok) return { ok: false, errors: v.errors };
    let a = id ? state.agreements.find((x) => x.id === id && !x.deleted) : null;
    if (id && !a) return { ok: false, errors: [{ field: "title", message: "Agreement not found." }] };
    if (a && !canEditAgreement(a, ctx.by)) return { ok: false, errors: [{ field: "title", message: "Only the person who set this can change it." }] };
    if (a && a.kind !== v.value.kind && a.createdBy !== ctx.by) return { ok: false, errors: [{ field: "kind", message: "Only the person who added this can change its kind." }] };
    if (a && ["kind", "title", "details", "reviewOn", "points"].every((k) => (a[k] || 0) === (v.value[k] || 0))) return { ok: true, agreement: a, unchanged: true };
    if (!a) {
      if (state.agreements.filter((x) => !x.deleted).length >= LIMITS.agreements) return { ok: false, errors: [{ field: "title", message: "Too many agreements." }] };
      a = { id: newId("g"), createdAt: ctx.now, createdBy: ctx.by, deleted: false, consents: {} };
      state.agreements.push(a);
    }
    Object.assign(a, v.value, { updatedAt: Math.max(ctx.now, (a.updatedAt || 0) + 1), updatedBy: ctx.by });
    setConsent(a, ctx.by, true, ctx.now);
    addActivity(state, { at: ctx.now, by: ctx.by, type: id ? "agreement-edited" : "agreement-added", ref: a.id, text: a.title });
    return { ok: true, agreement: a };
  }

  /** Agree to (or acknowledge) the current wording, or withdraw agreement. Anyone may withdraw at any time. */
  function respondAgreement(state, id, yes, ctx) {
    const a = state.agreements.find((x) => x.id === id && !x.deleted);
    if (!a) return { ok: false };
    setConsent(a, ctx.by, !!yes, ctx.now);
    const type = !yes ? "agreement-withdrawn" : SHARED_KINDS.includes(a.kind) ? "agreement-agreed" : "agreement-acknowledged";
    addActivity(state, { at: ctx.now, by: ctx.by, type, ref: a.id, text: a.title });
    return { ok: true };
  }

  function deleteAgreement(state, id, ctx) {
    const a = state.agreements.find((x) => x.id === id && !x.deleted);
    if (!a || !canEditAgreement(a, ctx.by)) return { ok: false };
    Object.assign(a, { deleted: true, updatedAt: Math.max(ctx.now, a.updatedAt + 1), updatedBy: ctx.by });
    addActivity(state, { at: ctx.now, by: ctx.by, type: "agreement-deleted", ref: a.id, text: a.title });
    return { ok: true };
  }

  /**
   * Where an agreement stands. A rule is active only when everyone currently paired has agreed
   * to its current wording. Limits and aftercare needs are in effect as soon as they are set;
   * for them, "agreed" means the partner has acknowledged them.
   */
  function agreementStatus(state, a, now) {
    const ids = consentMembers(state);
    const c = a.consents || {};
    const current = (id) => c[id] && c[id].v === a.updatedAt;
    const agreed = ids.filter((id) => current(id) && c[id].yes);
    const withdrawn = ids.filter((id) => current(id) && !c[id].yes);
    const waiting = ids.filter((id) => !current(id));
    return {
      active: SHARED_KINDS.includes(a.kind) ? agreed.length === ids.length : true,
      agreed, withdrawn, waiting,
      needsReview: !!a.reviewOn && a.reviewOn <= dateKey(new Date(now))
    };
  }

  function mergeConsents(x, y) {
    const out = { ...(x || {}) };
    for (const [id, c] of Object.entries(y || {})) {
      const o = out[id];
      if (!o || c.at > o.at || (c.at === o.at && (c.v > o.v || (c.v === o.v && o.yes && !c.yes)))) out[id] = c;
    }
    return out;
  }

  /** Wording is last-writer-wins; each person's agreement is kept separately (latest decision wins). */
  function mergeAgreement(a, b) {
    const w = newer(a, b);
    const reviews = mergeReviews(a.reviews, b.reviews);
    return { ...w, consents: mergeConsents(a.consents, b.consents), ...(Object.keys(reviews).length ? { reviews } : {}) };
  }

  // ------------------------------------------------------------ agreement reviews (every few months, together)

  function defaultReviewPlan() { return { months: 3, updatedAt: 0, updatedBy: "" }; }

  /** How often to look over the agreements together. Either person may change it. */
  function setReviewPlan(state, months, ctx) {
    const m = Number(months);
    if (!REVIEW_MONTHS.includes(m)) return { ok: false };
    const prev = state.reviewPlan || defaultReviewPlan();
    state.reviewPlan = { months: m, updatedAt: Math.max(ctx.now, prev.updatedAt + 1), updatedBy: ctx.by };
    return { ok: true };
  }

  /**
   * When `who` last looked at an agreement: agreeing to (or acknowledging) its current wording, or keeping it
   * in a review. Only agreements they currently agree to are reviewed: waiting or withdrawn ones need a
   * different answer first. Returns 0 when it isn't theirs to review.
   */
  function lastReviewed(state, a, who) {
    const c = a.consents && a.consents[who];
    if (a.deleted || !c || c.v !== a.updatedAt || !c.yes) return 0;
    return Math.max(c.at, (a.reviews && a.reviews[who]) || 0);
  }

  function reviewEvery(state) {
    const p = state.reviewPlan || defaultReviewPlan();
    return REVIEW_MONTHS.includes(p.months) ? p.months * MONTH_MS : 0;
  }

  /** Agreements `who` should look over again now (oldest first). Empty when reviews are off. */
  function agreementsToReview(state, who, now) {
    const every = reviewEvery(state);
    if (!every) return [];
    return (state.agreements || []).map((a) => ({ a, last: lastReviewed(state, a, who) }))
      .filter((x) => x.last && x.last + every <= now).sort((x, y) => x.last - y.last).map((x) => x.a);
  }

  /** When the next review falls due for `who` (ms), or 0. */
  function nextReviewAt(state, who) {
    const every = reviewEvery(state);
    if (!every) return 0;
    const lasts = (state.agreements || []).map((a) => lastReviewed(state, a, who)).filter(Boolean);
    return lasts.length ? Math.min(...lasts) + every : 0;
  }

  /** "Still happy with this": marks it reviewed by this person. The wording (and so everyone's agreement) stays. */
  function keepAgreement(state, id, ctx) {
    const a = (state.agreements || []).find((x) => x.id === id && !x.deleted);
    if (!a || !lastReviewed(state, a, ctx.by)) return { ok: false };
    a.reviews = { ...(a.reviews || {}), [ctx.by]: Math.max(ctx.now, ((a.reviews || {})[ctx.by] || 0) + 1) };
    addActivity(state, { at: ctx.now, by: ctx.by, type: "agreement-kept", ref: a.id, text: a.title });
    return { ok: true };
  }

  function reviewReminder(state, now) {
    if (!state.settings.notifications || state.settings.paused) return null;
    const at = nextReviewAt(state, state.deviceId);
    if (!at || at <= now) return null;
    return { id: "review-" + dateKey(new Date(at)).replace(/-/g, ""), kind: "info", at, title: "Pup Tracker", text: "📜 Time to look over your agreements together" };
  }

  function mergeReviews(x, y) {
    const out = { ...(x || {}) };
    for (const [id, at] of Object.entries(y || {})) if (!(out[id] >= at)) out[id] = at;
    return out;
  }

  // ------------------------------------------------------------ training goals (stages to work through)

  function validateGoalInput(input, opts) {
    const strict = !!(opts && opts.strict);
    const errors = [];
    const i = input || {};
    const title = cleanText(i.title, LIMITS.goalTitle);
    if (!title) errors.push({ field: "title", message: "Give the goal a name." });
    if (strict && (typeof i.title !== "string" || i.title.length > LIMITS.goalTitle)) errors.push({ field: "title", message: "Name is too long." });
    const emoji = cleanText(i.emoji || "🎯", 8) || "🎯";
    if (strict && i.details !== undefined && (typeof i.details !== "string" || i.details.length > LIMITS.goalDetails)) errors.push({ field: "details", message: "Too long." });
    const details = cleanText(i.details, LIMITS.goalDetails);
    const raw = Array.isArray(i.stages) ? i.stages : [];
    if (!raw.length) errors.push({ field: "stages", message: "Add at least one stage." });
    if (raw.length > LIMITS.goalStages) errors.push({ field: "stages", message: `Up to ${LIMITS.goalStages} stages.` });
    const stages = [], seen = new Set();
    raw.slice(0, LIMITS.goalStages).forEach((x, n) => {
      const st = isObj(x) ? x : {};
      const t = cleanText(st.title, LIMITS.title);
      if (!t) { errors.push({ field: "stages", message: `Stage ${n + 1} needs a name.` }); return; }
      let id = typeof st.id === "string" && PART_ID_RE.test(st.id) ? st.id : "";
      if (strict && (!id || seen.has(id))) errors.push({ field: "stages", message: "Invalid stage id." });
      while (!id || seen.has(id)) id = partId("s");
      seen.add(id);
      let points = Number(st.points);
      if (strict && (!Number.isInteger(points) || points < 0 || points > LIMITS.pointsMax)) errors.push({ field: "stages", message: `Points must be 0–${LIMITS.pointsMax}.` });
      points = clampInt(points, 0, LIMITS.pointsMax, 0);
      const doneAt = Number.isFinite(st.doneAt) && st.doneAt > 0 ? st.doneAt : 0;
      const doneBy = doneAt && typeof st.doneBy === "string" && ID_RE.test(st.doneBy) ? st.doneBy : "";
      const round = clampInt(st.round, 0, 1000, 0);
      if (strict && (st.doneAt !== 0 && !doneAt || (doneAt && !doneBy) || !Number.isInteger(st.round))) errors.push({ field: "stages", message: "Invalid stage." });
      stages.push({ id, title: t, points, doneAt, doneBy, round });
    });
    return { ok: errors.length === 0, errors, value: { title, emoji, details, stages } };
  }

  function findGoal(state, id) { return (state.goals || []).find((g) => g.id === id && !g.deleted) || null; }
  function goalFinished(g) { return !!g && g.stages.length > 0 && g.stages.every((s) => s.doneAt); }

  /** Who marks stages done: whoever leads the goal (the owner; as switches, the one it isn't for); on your own, you. */
  function canMarkGoal(state, by, g) { return canLead(state, g, by); }

  /**
   * Add or change a goal. Stages already done stay as they are (first, in order); the stages given are the
   * ones still to do, so editing can rename, reorder, add or remove only those.
   */
  function saveGoal(state, id, input, ctx) {
    if (!canManage(state, ctx.by)) return { ok: false, errors: NOT_OWNER };
    const i = input || {};
    let g = id ? findGoal(state, id) : null;
    if (id && !g) return { ok: false, errors: [{ field: "title", message: "Goal not found." }] };
    if (g && !canLead(state, g, ctx.by)) return { ok: false, errors: notLead(state) };
    const done = g ? g.stages.filter((s) => s.doneAt) : [];
    const doneIds = new Set(done.map((s) => s.id));
    const todo = (Array.isArray(i.stages) ? i.stages : []).filter((s) => !(isObj(s) && doneIds.has(s.id)))
      .map((s) => { const old = g && isObj(s) && g.stages.find((o) => o.id === s.id); return { ...(isObj(s) ? s : {}), round: old ? old.round : 0, doneAt: 0, doneBy: "" }; });
    const v = validateGoalInput({ ...i, stages: done.concat(todo) });
    if (!v.ok) return { ok: false, errors: v.errors };
    state.goals = state.goals || [];
    if (!g) {
      if (state.goals.filter((x) => !x.deleted).length >= LIMITS.goals) return { ok: false, errors: [{ field: "title", message: "Too many goals." }] };
      g = { id: newId("gl"), createdAt: ctx.now, createdBy: ctx.by, deleted: false, ...forOther(state, ctx.by) };
      state.goals.push(g);
    }
    Object.assign(g, v.value, { updatedAt: Math.max(ctx.now, (g.updatedAt || 0) + 1), updatedBy: ctx.by });
    addActivity(state, { at: ctx.now, by: ctx.by, type: id ? "goal-edited" : "goal-added", ref: g.id, text: g.title });
    return { ok: true, goal: g };
  }

  function deleteGoal(state, id, ctx) {
    if (!canManage(state, ctx.by)) return { ok: false };
    const g = findGoal(state, id);
    if (!g || !canLead(state, g, ctx.by)) return { ok: false };
    Object.assign(g, { deleted: true, updatedAt: Math.max(ctx.now, g.updatedAt + 1), updatedBy: ctx.by });
    addActivity(state, { at: ctx.now, by: ctx.by, type: "goal-deleted", ref: id, text: g.title });
    return { ok: true };
  }

  const stageKey = (g, s) => `${g.id.slice(3)}-${s.id}-${s.round}`;

  /** Mark the next stage done: its points go to the one the goal is for. */
  function markStage(state, goalId, ctx) {
    const g = findGoal(state, goalId);
    if (!g) return { ok: false, reason: "That goal is gone." };
    if (!canMarkGoal(state, ctx.by, g)) return { ok: false, reason: roles(state).mode === "equal" ? "The one who set the goal marks stages done." : "Your owner marks stages done." };
    const stage = g.stages.find((s) => !s.doneAt);
    if (!stage) return { ok: false, reason: "Every stage is done already." };
    stage.doneAt = ctx.now; stage.doneBy = ctx.by;
    g.updatedAt = Math.max(ctx.now, g.updatedAt + 1); g.updatedBy = ctx.by;
    const who = doerOf(state, g) || earnerFor(state, ctx.by);
    const id = "l-gs-" + stageKey(g, stage);
    if (stage.points && !state.ledger.some((e) => e.id === id)) {
      state.ledger.push({ id, type: "adjust", points: stage.points, at: ctx.now, by: ctx.by, for: who, title: cleanText(`${g.emoji} ${stage.title}`, 140) });
    }
    const finished = goalFinished(g);
    addActivity(state, { at: ctx.now, by: ctx.by, type: finished ? "goal-finished" : "goal-stage", ref: g.id, text: finished ? g.title : `${g.title}: ${stage.title}` });
    return { ok: true, stage, points: stage.points, finished, goal: g };
  }

  /** Undo the last stage marked done (its points come off again). */
  function undoStage(state, goalId, ctx) {
    const g = findGoal(state, goalId);
    if (!g || !canMarkGoal(state, ctx.by, g)) return { ok: false };
    const stage = g.stages.filter((s) => s.doneAt).pop();
    if (!stage) return { ok: false };
    const given = state.ledger.find((e) => e.id === "l-gs-" + stageKey(g, stage));
    if (given) state.ledger.push({ id: "l-gu-" + stageKey(g, stage), type: "adjust", points: -given.points, at: Math.max(ctx.now, given.at), by: ctx.by, for: forOf(given), title: cleanText(`Undone: ${stage.title}`, 140) });
    stage.doneAt = 0; stage.doneBy = ""; stage.round++;
    g.updatedAt = Math.max(ctx.now, g.updatedAt + 1); g.updatedBy = ctx.by;
    addActivity(state, { at: ctx.now, by: ctx.by, type: "goal-undone", ref: g.id, text: `${g.title}: ${stage.title}` });
    return { ok: true };
  }

  // ------------------------------------------------------------ sealed letters

  /** A letter that stays sealed until a date and time, or until a training goal is finished. */
  function validateLetterInput(input, opts) {
    const strict = !!(opts && opts.strict);
    const errors = [];
    const i = input || {};
    const title = cleanText(i.title, LIMITS.letterTitle);
    if (strict && (typeof i.title !== "string" || i.title.length > LIMITS.letterTitle)) errors.push({ field: "title", message: "Too long." });
    const body = cleanText(i.body, LIMITS.letterBody);
    if (strict ? typeof i.body !== "string" || i.body.length > LIMITS.letterBody : !body) errors.push({ field: "body", message: "Write your letter first." });
    if (!strict && String(i.body || "").length > LIMITS.letterBody) errors.push({ field: "body", message: `Up to ${LIMITS.letterBody} characters.` });
    const opensAt = i.opensAt ? String(i.opensAt) : "";
    const goalId = i.goalId ? String(i.goalId) : "";
    if (opensAt && !parseLocal(opensAt)) errors.push({ field: "opensAt", message: "Choose a valid date and time." });
    if (goalId && !ID_RE.test(goalId)) errors.push({ field: "goalId", message: "Choose a goal." });
    if (!opensAt && !goalId) errors.push({ field: "opensAt", message: "Choose when it can be opened." });
    if (opensAt && goalId) errors.push({ field: "opensAt", message: "Choose a date or a goal, not both." });
    return { ok: errors.length === 0, errors, value: { title, body, opensAt, goalId } };
  }

  function findLetter(state, id) { return (state.letters || []).find((l) => l.id === id && !l.deleted) || null; }

  /** Write (or, while still sealed, change) a letter for the partner, or for yourself when not paired. */
  function saveLetter(state, id, input, ctx) {
    const v = validateLetterInput(input);
    if (!v.ok) return { ok: false, errors: v.errors };
    if (v.value.goalId && !findGoal(state, v.value.goalId)) return { ok: false, errors: [{ field: "goalId", message: "Choose a goal." }] };
    state.letters = state.letters || [];
    let l = id ? findLetter(state, id) : null;
    if (id && (!l || l.by !== ctx.by)) return { ok: false, errors: [{ field: "body", message: "Only the writer can change a letter." }] };
    if (l && l.openedAt) return { ok: false, errors: [{ field: "body", message: "It's been opened, so it can't be changed." }] };
    if (!l) {
      if (state.letters.filter((x) => !x.deleted && x.by === ctx.by && !x.openedAt).length >= LIMITS.sealedLetters) return { ok: false, errors: [{ field: "body", message: "That's a lot of sealed letters. Let some be opened first." }] };
      l = { id: newId("lt"), at: ctx.now, by: ctx.by, to: state.partner ? state.partner.deviceId : ctx.by, openedAt: 0, deleted: false };
      state.letters.push(l);
    }
    Object.assign(l, v.value, { updatedAt: Math.max(ctx.now, (l.updatedAt || 0) + 1), updatedBy: ctx.by });
    state.letters = trimNewest(state.letters, LIMITS.letters);
    addActivity(state, { at: ctx.now, by: ctx.by, type: id ? "letter-edited" : "letter-sealed", ref: l.id, text: l.title });
    return { ok: true, letter: l };
  }

  /** Whether a letter may be opened now. A letter waiting for a goal opens if that goal was removed. */
  function letterReady(state, l, now) {
    if (l.opensAt) return toMillis(l.opensAt) <= now;
    const g = (state.goals || []).find((x) => x.id === l.goalId);
    return !g || g.deleted || goalFinished(g);
  }

  function openLetter(state, id, ctx) {
    const l = findLetter(state, id);
    if (!l || l.to !== ctx.by || l.openedAt) return { ok: false };
    if (!letterReady(state, l, ctx.now)) return { ok: false, reason: "Not yet: it's still sealed." };
    l.openedAt = ctx.now;
    l.updatedAt = Math.max(ctx.now, l.updatedAt + 1); l.updatedBy = ctx.by;
    addActivity(state, { at: ctx.now, by: ctx.by, type: "letter-opened", ref: l.id, text: l.title });
    return { ok: true, letter: l };
  }

  /** The writer can remove a letter any time; the reader once they've opened it. */
  function deleteLetter(state, id, ctx) {
    const l = findLetter(state, id);
    if (!l || !(l.by === ctx.by || (l.to === ctx.by && l.openedAt))) return { ok: false };
    Object.assign(l, { deleted: true, body: "", updatedAt: Math.max(ctx.now, l.updatedAt + 1), updatedBy: ctx.by });
    return { ok: true };
  }

  /** A reminder when a letter to this person can be opened. */
  function letterReminders(state, now, detailed) {
    const out = [];
    for (const l of state.letters || []) {
      if (l.deleted || l.to !== state.deviceId || l.openedAt || !l.opensAt) continue;
      const at = toMillis(l.opensAt);
      if (!(at > now)) continue;
      const from = l.by === state.deviceId ? "you" : memberNameOf(state, l.by);
      out.push({ id: "lt-" + l.id.slice(3), kind: "info", at, title: detailed ? "💌 A sealed letter" : "Pup Tracker", text: `A letter from ${from} can be opened now 💌` });
    }
    return out;
  }

  // ------------------------------------------------------------ consequences (agreed in advance)

  /**
   * Whether a consequence may be given right now. Only pre-agreed consequences can be given, never
   * while either person is paused, and never right after the receiver checked in yellow or red.
   */
  /** Nothing corrective happens while either person is paused or right after a yellow or red check-in. */
  function partnerReadiness(state, now) {
    if (!state.partner) return "Pair with your partner first.";
    if (state.settings.paused) return "You're paused right now.";
    const pm = state.members && state.members[state.partner.deviceId];
    if (pm && pm.paused) return "Your partner is paused. Check in with them instead.";
    if (partnerAlert(state, now)) return "Your partner checked in yellow or red recently. Check in with them instead.";
    return "";
  }

  function canGiveConsequence(state, now) {
    const r = roles(state);
    if (r.mode === "owner-pup" && r.owner !== state.deviceId) return { ok: false, reason: "Only the owner gives consequences." };
    const notReady = partnerReadiness(state, now);
    if (notReady) return { ok: false, reason: notReady };
    const to = state.partner.deviceId;
    const open = (state.consequences || []).filter((q) => !q.deleted && q.to === to && (q.status === "pending" || q.status === "accepted")).length;
    if (open >= LIMITS.openConsequences) return { ok: false, reason: `There are already ${open} open consequences. Let one finish first.` };
    return { ok: true };
  }

  function giveConsequence(state, agreementId, input, ctx) {
    const a = state.agreements.find((x) => x.id === agreementId && !x.deleted);
    if (!a || a.kind !== "consequence") return { ok: false, errors: [{ field: "_", message: "Choose a consequence you both agreed to." }] };
    if (!agreementStatus(state, a, ctx.now).active) return { ok: false, errors: [{ field: "_", message: "You both need to agree to this consequence first." }] };
    const can = canGiveConsequence(state, ctx.now);
    if (!can.ok) return { ok: false, errors: [{ field: "_", message: can.reason }] };
    const reason = cleanText((input || {}).reason, LIMITS.consequenceReason);
    const q = {
      id: newId("q"), at: ctx.now, by: ctx.by, to: state.partner.deviceId, agreementId: a.id,
      title: a.title, details: a.details, points: a.points || 0, reason, status: "pending",
      updatedAt: ctx.now, updatedBy: ctx.by, deleted: false
    };
    state.consequences.push(q);
    state.consequences = trimNewest(state.consequences, LIMITS.consequences);
    addActivity(state, { at: ctx.now, by: ctx.by, type: "consequence-given", ref: q.id, text: q.title });
    return { ok: true, consequence: q };
  }

  /** Close a consequence; if it had cost points, give them back. */
  function closeConsequence(state, q, status, ctx) {
    q.status = status; q.updatedAt = Math.max(ctx.now, q.updatedAt + 1); q.updatedBy = ctx.by;
    reconcileConsequencePoints(state);
    addActivity(state, { at: ctx.now, by: ctx.by, type: "consequence-" + status, ref: q.id, text: q.title });
  }

  /**
   * Accepting costs the agreed points (never more than the current balance). Points are returned
   * if the consequence is later declined or let go. Ledger ids are derived from the consequence
   * id, so both phones always end up with the same entries even after conflicting edits.
   */
  function reconcileConsequencePoints(state) {
    const ids = new Set(state.ledger.map((e) => e.id));
    for (const q of state.consequences || []) {
      const charge = state.ledger.find((e) => e.id === "l-q-" + q.id);
      if (charge && (q.status === "declined" || q.status === "cancelled") && !ids.has("l-qr-" + q.id) && charge.points < 0) {
        state.ledger.push({ id: "l-qr-" + q.id, type: "adjust", points: -charge.points, at: Math.max(q.updatedAt, charge.at), by: q.updatedBy, for: forOf(charge), title: cleanText(`↩️ ${q.title}`, 140) });
        ids.add("l-qr-" + q.id);
      }
    }
    // A reward request that was approved on one phone but withdrawn on the other gives the points back.
    for (const q of state.requests || []) {
      const charge = state.ledger.find((e) => e.id === "l-rq-" + q.id);
      if (charge && q.status !== "approved" && !ids.has("l-rqr-" + q.id)) {
        state.ledger.push({ id: "l-rqr-" + q.id, type: "adjust", points: Math.abs(charge.points), at: Math.max(q.updatedAt, charge.at), by: q.updatedBy, for: forOf(charge), title: cleanText(`↩️ ${q.title}`, 140) });
        ids.add("l-rqr-" + q.id);
      }
    }
  }

  /**
   * accept / decline / done are for the receiver; cancel ("let it go") is for the giver.
   * The receiver can decline at any time, even after accepting, and never needs a reason.
   */
  function respondConsequence(state, id, action, ctx) {
    const q = (state.consequences || []).find((x) => x.id === id && !x.deleted);
    if (!q) return { ok: false };
    const open = q.status === "pending" || q.status === "accepted";
    if (action === "cancel") {
      if (q.by !== ctx.by || !open) return { ok: false };
      closeConsequence(state, q, "cancelled", ctx);
      return { ok: true };
    }
    if (q.to !== ctx.by) return { ok: false };
    if (action === "decline" && open) { closeConsequence(state, q, "declined", ctx); return { ok: true }; }
    if (action === "done" && q.status === "accepted") { closeConsequence(state, q, "done", ctx); return { ok: true }; }
    if (action === "accept" && q.status === "pending") {
      q.status = "accepted"; q.updatedAt = Math.max(ctx.now, q.updatedAt + 1); q.updatedBy = ctx.by;
      const cost = Math.min(q.points, Math.max(0, foldLedger(state.ledger, q.to).balance));
      if (cost > 0 && !state.ledger.some((e) => e.id === "l-q-" + q.id)) {
        state.ledger.push({ id: "l-q-" + q.id, type: "adjust", points: -cost, at: ctx.now, by: ctx.by, for: q.to, title: cleanText(`⚖️ ${q.title}`, 140) });
      }
      addActivity(state, { at: ctx.now, by: ctx.by, type: "consequence-accepted", ref: q.id, text: q.title });
      return { ok: true, cost };
    }
    return { ok: false };
  }

  /** Only the giver can remove a closed consequence from the list. */
  function deleteConsequence(state, id, ctx) {
    const q = (state.consequences || []).find((x) => x.id === id && !x.deleted);
    if (!q || q.by !== ctx.by || q.status === "pending" || q.status === "accepted") return { ok: false };
    Object.assign(q, { deleted: true, reason: "", details: "", updatedAt: Math.max(ctx.now, q.updatedAt + 1), updatedBy: ctx.by });
    return { ok: true };
  }

  // ------------------------------------------------------------ direct deductions (pre-agreed by the pup)

  function canDeduct(state, now) {
    const r = roles(state);
    // As switches either may, from the other one, within what both agreed (2.24.0).
    if (r.mode === "solo" || (r.mode === "owner-pup" && r.owner !== state.deviceId)) return { ok: false, reason: "Only the owner can deduct points, once paired with the pup." };
    const from = state.partner.deviceId;
    const notReady = partnerReadiness(state, now);
    if (notReady) return { ok: false, reason: notReady };
    const recent = state.ledger.filter((e) => e.id.startsWith("l-d-") && forOf(e) === from && now - e.at < 86400000).length;
    if (recent >= LIMITS.deductionsPerDay) return { ok: false, reason: `There have already been ${recent} deductions in the last 24 hours.` };
    return { ok: true };
  }

  /**
   * Take points off the pup without asking, but only within an allowance the pup agreed to in advance
   * (an agreement of kind "deduction"; its points are the most one deduction may take). The pup can
   * withdraw that agreement at any time, and pauses and yellow/red check-ins block it.
   */
  function deductPoints(state, agreementId, input, ctx) {
    const a = state.agreements.find((x) => x.id === agreementId && !x.deleted);
    if (!a || a.kind !== "deduction") return { ok: false, errors: [{ field: "_", message: "Choose a deduction allowance you both agreed to." }] };
    if (!agreementStatus(state, a, ctx.now).active) return { ok: false, errors: [{ field: "_", message: roles(state).mode === "equal" ? "You both need to agree to this allowance first." : "Your pup needs to agree to this allowance first." }] };
    if (!switchReady(state, a)) return { ok: false, errors: [{ field: "_", message: "You both need to agree to this again first: it did nothing yet when you agreed to it." }] };
    const can = canDeduct(state, ctx.now);
    if (!can.ok) return { ok: false, errors: [{ field: "_", message: can.reason }] };
    const i = input || {};
    const pts = Number(i.points);
    if (!Number.isInteger(pts) || pts < 1 || pts > a.points) return { ok: false, errors: [{ field: "points", message: `Choose 1–${a.points} points.` }] };
    const reason = cleanText(i.reason, LIMITS.consequenceReason);
    if (!reason) return { ok: false, errors: [{ field: "reason", message: "Say briefly why." }] };
    const pup = state.partner.deviceId;
    const cost = Math.min(pts, Math.max(0, foldLedger(state.ledger, pup).balance));
    if (cost <= 0) return { ok: false, errors: [{ field: "points", message: `${roles(state).mode === "equal" ? memberNameOf(state, pup) : "Your pup"} has no points to take.` }] };
    const e = { id: newId("l-d"), type: "adjust", points: -cost, at: ctx.now, by: ctx.by, for: pup, title: cleanText(`➖ ${reason}`, 140) };
    state.ledger.push(e);
    addActivity(state, { at: ctx.now, by: ctx.by, type: "points-deducted", ref: e.id, text: `${cost} pts: ${reason}` });
    return { ok: true, cost, entry: e };
  }

  // ------------------------------------------------------------ requests (pup asks, owner answers)

  function requestLabel(q) {
    return q.kind === "reward" ? q.title : q.text || (q.kind === "attention" ? "Some attention" : q.kind);
  }

  /** "Dec 18" for a "YYYY-MM-DD" date (the words travel in the request's text, for older apps and notifications). */
  function shortDate(key) {
    const d = parseDateKey(key);
    return d ? `${["Jan", "Feb", "Mar", "Apr", "May", "Jun", "Jul", "Aug", "Sep", "Oct", "Nov", "Dec"][d.m - 1]} ${d.d}` : key;
  }

  /** What a route sent for a task says (2.19.1). Older apps show just this text (they don't keep the route). */
  function routeRequestText(name, len, why) {
    const dist = len >= 1000 ? `${(len / 1000).toFixed(1)} km` : `${Math.round(len)} m`;
    return cleanText(`🗺️ A walking route for a task: “${name}” (${dist})${why ? `: ${why}` : ""}`, LIMITS.requestText);
  }

  /** Routes kept on this phone ("My routes", 2.19.1), never synced: bad or repeated entries are dropped, newest first. */
  function cleanSavedRoutes(list) {
    if (!Array.isArray(list)) return [];
    const out = [], seen = new Set();
    for (const x of list) {
      if (!isObj(x) || typeof x.id !== "string" || !ID_RE.test(x.id) || seen.has(x.id)) continue;
      const route = normalizeRoute(x.route), name = cleanText(x.name, LIMITS.routeName);
      if (!route || !name) continue;
      seen.add(x.id);
      out.push({ id: x.id, name, route, at: Number.isFinite(x.at) ? x.at : 0 });
    }
    return out.sort((a, b) => b.at - a.at).slice(0, LIMITS.savedRoutes);
  }

  /**
   * Only the newest LIMITS.routeRequests requests keep their route (2.19.1), so routes sent over months don't make
   * every sync bigger. Both phones cut the same way; the request itself and its words stay.
   */
  function capRouteRequests(list) {
    const withRoute = list.filter((q) => q.route).sort((a, b) => b.at - a.at || (a.id < b.id ? -1 : 1));
    if (withRoute.length <= LIMITS.routeRequests) return list;
    const keep = new Set(withRoute.slice(0, LIMITS.routeRequests).map((q) => q.id));
    return list.map((q) => (q.route && !keep.has(q.id) ? (({ route, ...rest }) => rest)(q) : q));
  }

  /** "45 min", "2 h", "2 h 30 min". */
  function durationLabel(minutes) {
    const h = Math.floor(minutes / 60), m = minutes % 60;
    return h ? (m ? `${h} h ${m} min` : `${h} h`) : `${m} min`;
  }

  /** What a request about one task says (2.18.6): the change, the task and why. Older apps show just this text. */
  function taskChangeText(change, title, until, why, minutes) {
    const head = change === "remove" ? `🗑️ Take “${title}” off for good`
      : change === "pause" ? `⏸️ Pause “${title}” ${minutes ? `for ${durationLabel(minutes)}` : `until ${shortDate(until)}`}` : `✏️ Change “${title}”`;
    return cleanText(why ? `${head}: ${why}` : head, LIMITS.requestText);
  }

  /**
   * The copy of a task a request about it means now (2.18.6): the task itself while it's open, or the open copy of its
   * series once that one was done or missed. null when nothing of it is open.
   */
  function openCopyOf(state, taskId, folded) {
    const f = folded || foldLedger(state.ledger);
    const open = (t) => t && !t.deleted && !f.done.has(t.id) && !f.failed.has(t.id);
    const t = state.tasks.find((x) => x.id === taskId);
    if (open(t)) return t;
    if (!t || !t.seriesId) return null;
    return state.tasks.filter((x) => x.seriesId === t.seriesId && open(x)).sort((a, b) => (toMillis(a.due) || 0) - (toMillis(b.due) || 0))[0] || null;
  }

  /** The request about this task still waiting (2.18.6), or null. */
  function pendingTaskRequest(state, taskId) {
    const t = state.tasks.find((x) => x.id === taskId);
    const whole = t && t.routineId ? pendingRoutineRequest(state, t.routineId) : null; // about its whole routine (2.21.0)
    return whole || (state.requests || []).find((q) => !q.deleted && q.status === "pending" && q.taskId
      && (q.taskId === taskId || (t && t.seriesId && (state.tasks.find((x) => x.id === q.taskId) || {}).seriesId === t.seriesId))) || null;
  }

  /** The request to pause this whole routine still waiting (2.21.0), or null. */
  function pendingRoutineRequest(state, routineId) {
    return (state.requests || []).find((q) => !q.deleted && q.status === "pending" && q.routineId === routineId) || null;
  }

  function sendRequest(state, input, ctx) {
    const i = input || {};
    const no = (field, message) => ({ ok: false, errors: [{ field, message }] });
    if (!state.partner) return no("_", "Pair with your partner first.");
    const r = roles(state);
    if (r.mode === "owner-pup" && r.owner === ctx.by) return no("_", "Requests go from the pup to the owner.");
    if (!REQUEST_KINDS.includes(i.kind)) return no("kind", "Choose what you're asking for.");
    let text = cleanText(i.text, LIMITS.requestText);
    let rewardId = "", title = "", cost = 0, about = null;
    if (i.kind === "task" && i.routineId) { // pausing a whole routine (2.21.0)
      const rt = findRoutine(state, i.routineId);
      if (!rt) return no("routineId", "That routine is gone.");
      if ((doerOf(state, rt) || ctx.by) !== ctx.by) return no("routineId", "You set that one, so you can pause it yourself.");
      if (i.change !== "pause") return no("change", "Choose what should happen to it.");
      const why = i.minutes !== undefined ? delayRoutineError(state, rt, i.minutes, ctx.now) : pauseUntilError(null, i.until, ctx.now);
      if (why) return no("until", why);
      if (pendingRoutineRequest(state, rt.id)) return no("_", "There's already a request about this routine. Wait for the answer, or withdraw it first.");
      about = { routineId: rt.id, change: "pause", ...(i.minutes !== undefined ? { minutes: i.minutes } : { until: i.until }) };
      text = taskChangeText("pause", `${rt.title} (the whole routine)`, i.until, cleanText(i.text, LIMITS.requestText), i.minutes);
    } else if (i.kind === "task" && i.taskId) { // about one task (2.18.6)
      const folded = foldLedger(state.ledger);
      const t = openCopyOf(state, i.taskId, folded);
      if (!t) return no("taskId", "That task is already done or gone.");
      if ((doerOf(state, t) || ctx.by) !== ctx.by) return no("taskId", "You set that one, so you can change it yourself.");
      if (!TASK_CHANGES.includes(i.change)) return no("change", "Choose what should happen to it.");
      let until = "", minutes = 0;
      if (i.change === "pause" && i.minutes !== undefined) { // for some hours and minutes (2.21.0)
        const why = delayError(t, i.minutes, ctx.now);
        if (why) return no("until", why);
        minutes = i.minutes;
      } else if (i.change === "pause") { // a routine step can be paused too (2.20.2)
        const why = pauseUntilError(t, i.until, ctx.now);
        if (why) return no("until", why);
        until = i.until;
      }
      if (i.change === "change" && !text) return no("text", "Say what should change.");
      if (pendingTaskRequest(state, t.id)) return no("_", "There's already a request about this task. Wait for the answer, or withdraw it first.");
      about = { taskId: t.id, change: i.change, ...(until ? { until } : {}), ...(minutes ? { minutes } : {}) };
      text = taskChangeText(i.change, t.title, until, cleanText(i.text, LIMITS.requestText), minutes);
    }
    if (i.kind === "task" && !i.taskId && !i.routineId && i.route !== undefined) { // a walking route they made, for a task (2.19.1)
      const route = normalizeRoute(i.route);
      if (!route) return no("route", "That route isn't valid. Record or import it again.");
      title = cleanText(i.title, LIMITS.routeName);
      if (!title) return no("title", "Give the route a name.");
      about = { route };
      text = routeRequestText(title, route.len, cleanText(i.text, LIMITS.requestText));
    }
    if (i.kind === "reward") {
      const rw = state.rewards.find((x) => x.id === i.rewardId && !x.deleted);
      if (!rw) return no("rewardId", "Choose a reward.");
      if ((rewardFor(state, rw) || ctx.by) !== ctx.by) return no("rewardId", "That reward isn't for you.");
      const bal = foldLedger(state.ledger, earnerFor(state, ctx.by)).balance;
      if (bal < rw.cost) return no("rewardId", `You need ${rw.cost - bal} more points for that.`);
      rewardId = rw.id; title = rw.title; cost = rw.cost;
    } else if (i.kind !== "attention" && !text) return no("text", "Write what you're asking for.");
    const open = (state.requests || []).filter((q) => !q.deleted && q.by === ctx.by && q.status === "pending").length;
    if (open >= LIMITS.openRequests) return no("_", "You already have plenty of requests waiting. Give your partner a moment.");
    const q = {
      id: newId("rq"), at: ctx.now, by: ctx.by, to: state.partner.deviceId, kind: i.kind, text, rewardId, title, cost,
      ...(i.kind === "reward" && i.later ? { later: true } : {}),
      ...(about || {}),
      status: "pending", reply: "", updatedAt: ctx.now, updatedBy: ctx.by, deleted: false
    };
    state.requests.push(q);
    state.requests = trimNewest(state.requests, LIMITS.requests);
    addActivity(state, { at: ctx.now, by: ctx.by, type: "request-sent", ref: q.id, text: requestLabel(q) });
    return { ok: true, request: q };
  }

  /**
   * Approving a request about one task (2.18.6) does what it asked, on the approver's phone: "remove" deletes the task
   * (every open copy of a repeating one; points already earned stay), "pause" moves it to the day it comes back and
   * locks it until then (a repeating task's next copy falls on or after that day), "change" leaves the editing to the
   * approver. Returns "" or why it can't.
   */
  function applyTaskChange(state, q, ctx) {
    if (!canManage(state, ctx.by)) return "Only the one who sets the tasks can do that.";
    const about = q.routineId ? findRoutine(state, q.routineId) : openCopyOf(state, q.taskId) || state.tasks.find((x) => x.id === q.taskId);
    if (about && !canLead(state, about, ctx.by)) return "Only the one who set it can do that.";
    if (q.routineId) { // the whole routine (2.21.0)
      if (!findRoutine(state, q.routineId)) return "";
      if (q.minutes) {
        for (const x of openSteps(state, q.routineId, dateKey(new Date(q.at)))) delayDue(state, x, q.minutes, ctx, true);
        return "";
      }
      if (!(toMillis(`${q.until}T00:00`) > ctx.now)) return "";
      const res = pauseRoutine(state, q.routineId, q.until, ctx);
      return res.ok ? "" : res.errors[0].message;
    }
    if (q.change === "pause" && q.minutes) { // for some hours and minutes (2.21.0), from its deadline, or from now if later
      const x = openCopyOf(state, q.taskId);
      if (!x || x.id !== q.taskId) return "That task is already done or gone.";
      delayDue(state, x, q.minutes, ctx, true);
      return "";
    }
    // A routine step (2.20.2): the change is made to the routine, so every day's copy follows.
    const asked = state.tasks.find((x) => x.id === q.taskId);
    if (asked && asked.routineId) {
      const r = findRoutine(state, asked.routineId), stepId = t2s(asked);
      const step = r && r.steps.find((x) => x.id === stepId);
      if (!step) return "";
      if (q.change === "remove") {
        if (r.steps.length === 1) return `It's the only step of “${r.title}”. Delete the routine instead.`;
        r.steps = r.steps.filter((x) => x.id !== stepId);
        r.updatedAt = Math.max(ctx.now, r.updatedAt + 1); r.updatedBy = ctx.by;
        addActivity(state, { at: ctx.now, by: ctx.by, type: "routine-edited", ref: r.id, text: `${r.title}: ${step.title} taken off` });
        syncRoutineTasks(state, ctx);
        return "";
      }
      if (q.change === "pause") {
        if (!(toMillis(`${q.until}T00:00`) > ctx.now)) return ""; // the pause would already be over
        const res = pauseRoutineStep(state, r.id, stepId, q.until, ctx);
        return res.ok ? "" : res.errors[0].message;
      }
      return "";
    }
    const folded = foldLedger(state.ledger);
    const t = openCopyOf(state, q.taskId, folded);
    if (q.change === "remove") {
      if (!t) return "";
      const series = t.seriesId ? state.tasks.filter((x) => x.seriesId === t.seriesId && !x.deleted && !folded.done.has(x.id) && !folded.failed.has(x.id)) : [t];
      for (const x of series) deleteTask(state, x.id, ctx);
      return "";
    }
    if (q.change !== "pause") return "";
    if (!t) return "That task is already done or gone.";
    const from = toMillis(`${q.until}T00:00`);
    if (!Number.isFinite(from) || from <= ctx.now) return ""; // the pause would already be over
    moveTaskTo(state, t, q.until, ctx);
    return "";
  }

  /** Why a task can't be paused until `until` (a YYYY-MM-DD day it comes back), or "". */
  function pauseUntilError(t, until, now) {
    const today = dateKey(new Date(now)), last = dateKey(new Date(now + TASK_PAUSE_MAX_DAYS * 86400000));
    if (typeof until !== "string" || !parseDateKey(until)) return "Choose the day it should come back.";
    if (until <= today) return "Choose a day after today.";
    if (until > last) return `Pause it for at most ${TASK_PAUSE_MAX_DAYS} days.`;
    if (t && !t.routineId && t.repeat && t.repeat.until && until > t.repeat.until) return "That's after this task stops repeating. Take it off instead.";
    return "";
  }

  /**
   * Pause a task until a day (2.20.2), by whoever sets the tasks, without being asked: the same as approving a pause
   * request. A routine step pauses in its routine (pauseRoutineStep).
   */
  function pauseTask(state, taskId, until, ctx) {
    const no = (message) => ({ ok: false, errors: [{ field: "until", message }] });
    if (!canManage(state, ctx.by)) return { ok: false, errors: NOT_OWNER };
    const t = openCopyOf(state, taskId);
    if (!t) return no("That task is already done or gone.");
    if (!canLead(state, t, ctx.by)) return { ok: false, errors: notLead(state) };
    const why = pauseUntilError(t, until, ctx.now);
    if (why) return no(why);
    if (t.routineId) return pauseRoutineStep(state, t.routineId, t2s(t), until, ctx);
    moveTaskTo(state, t, until, ctx);
    return { ok: true, task: t };
  }

  /** Why a task can't be paused for `minutes` (2.21.0), or "". */
  function delayError(t, minutes, now) {
    if (!Number.isInteger(minutes) || minutes < TASK_DELAY_MIN) return `Choose at least ${TASK_DELAY_MIN} minutes.`;
    if (minutes > TASK_DELAY_MAX) return "For a day or more, choose a day instead.";
    if (t && t.routineId && delayedDue(t, minutes, now).slice(0, 10) !== String(t.due).slice(0, 10)) return "That goes past midnight. Choose less time, or a day it should come back.";
    return "";
  }
  function delayRoutineError(state, r, minutes, now) {
    const steps = openSteps(state, r.id, dateKey(new Date(now)));
    if (!steps.length) return delayError(null, minutes, now) || "Nothing of it is left to do today. Choose a day instead.";
    return steps.map((t) => delayError(t, minutes, now)).find(Boolean) || "";
  }
  /** The deadline after a short pause: `minutes` after the one it has, or after now if that's over. */
  function delayedDue(t, minutes, now) {
    return formatLocal(new Date(Math.max(toMillis(t.due), Math.ceil(now / 60000) * 60000) + minutes * 60000));
  }
  /** A routine's steps of one day that aren't done or missed. */
  function openSteps(state, routineId, day) {
    const f = foldLedger(state.ledger);
    return state.tasks.filter((t) => !t.deleted && t.routineId === routineId && String(t.due).startsWith(day) && !f.done.has(t.id) && !f.failed.has(t.id));
  }
  /**
   * Move a task's deadline `minutes` later (2.21.0). It can still be done sooner, and a repeating task's next copy
   * keeps its usual time (`dueFrom`). A routine step stays on its day: until 23:59 (`cap`, an approved request); once
   * that day is over nothing moves, and askHold excuses it.
   */
  function delayDue(state, t, minutes, ctx, cap) {
    let due = delayedDue(t, minutes, ctx.now);
    const day = String(t.due).slice(0, 10);
    if (t.routineId && due.slice(0, 10) !== day) {
      due = `${day}T23:59`;
      if (!cap || toMillis(due) <= ctx.now) return false;
    }
    keepDoer(state, t);
    t.dueFrom = usualDue(t);
    t.due = due;
    t.dueSetAt = ctx.now; t.updatedAt = nextStamp(t.updatedAt, ctx.now); t.updatedBy = ctx.by;
    addActivity(state, { at: ctx.now, by: ctx.by, type: "task-edited", ref: t.id, text: `${t.title}: paused for ${durationLabel(minutes)}` });
    return true;
  }
  /** Pause a task or routine step for some hours and minutes (2.21.0), by whoever sets the tasks, without being asked. */
  function delayTask(state, taskId, minutes, ctx) {
    const no = (message) => ({ ok: false, errors: [{ field: "until", message }] });
    if (!canManage(state, ctx.by)) return { ok: false, errors: NOT_OWNER };
    const t = openCopyOf(state, taskId);
    if (!t) return no("That task is already done or gone.");
    if (!canLead(state, t, ctx.by)) return { ok: false, errors: notLead(state) };
    const why = delayError(t, minutes, ctx.now);
    if (why) return no(why);
    delayDue(state, t, minutes, ctx);
    return { ok: true, task: t };
  }
  /** Pause what's left of a routine today for some hours and minutes (2.21.0). */
  function delayRoutine(state, routineId, minutes, ctx) {
    const no = (message) => ({ ok: false, errors: [{ field: "until", message }] });
    if (!canManage(state, ctx.by)) return { ok: false, errors: NOT_OWNER };
    const r = findRoutine(state, routineId);
    if (!r) return no("That routine is gone.");
    if (!canLead(state, r, ctx.by)) return { ok: false, errors: notLead(state) };
    const why = delayRoutineError(state, r, minutes, ctx.now);
    if (why) return no(why);
    const steps = openSteps(state, r.id, dateKey(new Date(ctx.now)));
    for (const t of steps) delayDue(state, t, minutes, ctx);
    return { ok: true, routine: r, due: steps[0].due };
  }

  /**
   * Pause a whole routine until a day (2.21.0): every step is paused (so a partner's app from 2.20.2 on follows it
   * too); a step already paused for longer keeps its own day. until "" brings back what the whole pause covers.
   */
  function pauseRoutine(state, routineId, until, ctx) {
    const no = (message) => ({ ok: false, errors: [{ field: "until", message }] });
    if (!canManage(state, ctx.by)) return { ok: false, errors: NOT_OWNER };
    const r = findRoutine(state, routineId);
    if (!r) return no("That routine is gone.");
    if (!canLead(state, r, ctx.by)) return { ok: false, errors: notLead(state) };
    const was = routinePausedUntil(r, dateKey(new Date(ctx.now)));
    if (until) {
      const why = pauseUntilError(null, until, ctx.now);
      if (why) return no(why);
      // Changing the day of a whole pause changes the steps that had that day; a step's own longer pause stays.
      for (const st of r.steps) if (!st.pausedUntil || st.pausedUntil === was || st.pausedUntil < until) st.pausedUntil = until;
    } else for (const st of r.steps) if (st.pausedUntil === was) delete st.pausedUntil;
    r.updatedAt = Math.max(ctx.now, r.updatedAt + 1); r.updatedBy = ctx.by;
    addActivity(state, { at: ctx.now, by: ctx.by, type: "routine-edited", ref: r.id, text: until ? `${r.title} paused until ${shortDate(until)}` : `${r.title} is back` });
    syncRoutineTasks(state, ctx);
    return { ok: true, routine: r };
  }

  /**
   * Pause one step of a routine until a day (2.20.2): it isn't set out before then (today's copy goes away unless
   * something happened to it), the rest of the routine and its streak go on. until "" brings it back now.
   */
  function pauseRoutineStep(state, routineId, stepId, until, ctx) {
    const no = (message) => ({ ok: false, errors: [{ field: "until", message }] });
    if (!canManage(state, ctx.by)) return { ok: false, errors: NOT_OWNER };
    const r = findRoutine(state, routineId);
    const step = r && r.steps.find((x) => x.id === stepId);
    if (!step) return no("That step is gone.");
    if (!canLead(state, r, ctx.by)) return { ok: false, errors: notLead(state) };
    if (until) {
      const why = pauseUntilError(null, until, ctx.now);
      if (why) return no(why);
      step.pausedUntil = until;
    } else delete step.pausedUntil;
    r.updatedAt = Math.max(ctx.now, r.updatedAt + 1); r.updatedBy = ctx.by;
    addActivity(state, { at: ctx.now, by: ctx.by, type: "routine-edited", ref: r.id, text: until ? `${r.title}: ${step.title} paused until ${shortDate(until)}` : `${r.title}: ${step.title} back` });
    syncRoutineTasks(state, ctx);
    return { ok: true, routine: r };
  }

  /** Move a task to the day it comes back and lock it until then (a repeating one's next copy on or after that day). */
  function moveTaskTo(state, t, until, ctx) {
    const from = toMillis(`${until}T00:00`);
    const usual = usualDue(t), time = (usual || "").slice(11, 16) || "09:00"; // not the time of a short pause before this
    let due = t.due;
    if (!(toMillis(t.due) >= from)) {
      due = t.repeat && t.repeat.freq !== "none" ? (nextDue({ ...t, due: usual }, from - 1) || `${until}T${time}`) : `${until}T${time}`;
    }
    const nb = `${until}T00:00`;
    // Its next copy may be there already (this one was counted as missed before the request arrived): one is enough.
    const f = foldLedger(state.ledger);
    if (t.seriesId) for (const x of state.tasks) {
      if (x === t || x.deleted || x.seriesId !== t.seriesId || f.done.has(x.id) || f.failed.has(x.id)) continue;
      if (!(toMillis(x.due) > toMillis(usual) && toMillis(x.due) <= toMillis(due))) continue;
      x.deleted = true; x.updatedAt = nextStamp(x.updatedAt, ctx.now); x.updatedBy = ctx.by;
    }
    keepDoer(state, t);
    if (due !== t.due) delete t.dueFrom;
    t.due = due;
    if (!t.notBefore || toMillis(t.notBefore) < from) t.notBefore = nb;
    t.dueSetAt = ctx.now; t.updatedAt = nextStamp(t.updatedAt, ctx.now); t.updatedBy = ctx.by;
    addActivity(state, { at: ctx.now, by: ctx.by, type: "task-edited", ref: t.id, text: `${t.title}: paused until ${shortDate(until)}` });
  }

  /** The person asked approves or declines. Approving a reward request spends the pup's points. */
  function answerRequest(state, id, approve, input, ctx) {
    const q = (state.requests || []).find((x) => x.id === id && !x.deleted);
    if (!q || q.to !== ctx.by || q.status !== "pending") return { ok: false, errors: [{ field: "_", message: "This request has already been answered." }] };
    if (approve && q.kind === "task" && (q.taskId || q.routineId) && TASK_CHANGES.includes(q.change)) {
      const why = applyTaskChange(state, q, ctx);
      if (why) return { ok: false, errors: [{ field: "_", message: why }] };
    }
    let ticket = null;
    if (approve && q.kind === "reward") {
      const earner = earnerFor(state, q.by);
      const bal = foldLedger(state.ledger, earner).balance;
      if (bal < q.cost) return { ok: false, errors: [{ field: "_", message: `Not enough points any more (${bal} of ${q.cost}).` }] };
      // Saved for later (2.14): a ticket waits with them; the approver may give it a use-by date.
      if (q.later) {
        const by = useByFrom((input || {}).useBy, ctx.now);
        if (!by.ok) return { ok: false, errors: [{ field: "useBy", message: by.message }] };
        const rw = state.rewards.find((x) => x.id === q.rewardId);
        if (!findTicket(state, "tk-" + q.id)) ticket = makeTicket(state, { id: "tk-" + q.id, kind: "saved", reward: { id: q.rewardId, title: q.title, emoji: rw && rw.emoji, cost: q.cost }, holder: earner, giver: ctx.by, requestId: q.id, expiresAt: by.at }, ctx);
      } else if (!state.ledger.some((e) => e.id === "l-rq-" + q.id)) {
        state.ledger.push({ id: "l-rq-" + q.id, type: "redeem", rewardId: q.rewardId, title: q.title, points: -q.cost, at: ctx.now, by: ctx.by, for: earner });
      }
    }
    q.status = approve ? "approved" : "declined";
    q.reply = cleanText((input || {}).reply, LIMITS.requestText);
    q.updatedAt = Math.max(ctx.now, q.updatedAt + 1); q.updatedBy = ctx.by;
    addActivity(state, { at: ctx.now, by: ctx.by, type: approve ? "request-approved" : "request-declined", ref: q.id, text: requestLabel(q) });
    return { ok: true, request: q, ticket };
  }

  function withdrawRequest(state, id, ctx) {
    const q = (state.requests || []).find((x) => x.id === id && !x.deleted);
    if (!q || q.by !== ctx.by || q.status !== "pending") return { ok: false };
    q.status = "withdrawn"; q.updatedAt = Math.max(ctx.now, q.updatedAt + 1); q.updatedBy = ctx.by;
    addActivity(state, { at: ctx.now, by: ctx.by, type: "request-withdrawn", ref: q.id, text: requestLabel(q) });
    reconcileConsequencePoints(state);
    return { ok: true };
  }

  /**
   * Ledger entries made before 1.4 have no owner. Bonus points from kind notes and consequence
   * charges are given to the person they were meant for; everything else counts for whoever made it.
   */
  function assignLedgerOwners(state) {
    const notes = new Map((state.notes || []).map((n) => ["l-" + n.id, n]));
    const qs = new Map((state.consequences || []).map((q) => [q.id, q]));
    for (const e of state.ledger) {
      if (e.for) continue;
      const n = notes.get(e.id);
      if (n && n.to) { e.for = n.to; continue; }
      const m = /^l-qr?-(.+)$/.exec(e.id);
      const q = m && qs.get(m[1]);
      if (q) e.for = q.to;
    }
  }

  // ------------------------------------------------------------ validation & migration

  function fail(errors, path, message) { errors.push(`${path}: ${message}`); }

  function validateTaskRecord(t, path, errors) {
    if (!isObj(t)) return fail(errors, path, "must be an object");
    if (typeof t.id !== "string" || !ID_RE.test(t.id)) fail(errors, `${path}.id`, "invalid id");
    const v = validateTaskInput(t, { strict: true });
    v.errors.forEach((e) => fail(errors, `${path}.${e.field}`, e.message));
    if (typeof t.seriesId !== "string" || !ID_RE.test(t.seriesId)) fail(errors, `${path}.seriesId`, "invalid id");
    for (const k of ["createdAt", "updatedAt"]) if (!Number.isFinite(t[k]) || t[k] < 0) fail(errors, `${path}.${k}`, "invalid timestamp");
    if (typeof t.updatedBy !== "string" || t.updatedBy.length > LIMITS.idLength) fail(errors, `${path}.updatedBy`, "invalid");
    if (typeof t.deleted !== "boolean") fail(errors, `${path}.deleted`, "must be true/false");
    if (t.assignee !== undefined && (typeof t.assignee !== "string" || (t.assignee && !ID_RE.test(t.assignee)))) fail(errors, `${path}.assignee`, "invalid");
    if (t.routineId !== undefined && (typeof t.routineId !== "string" || !ID_RE.test(t.routineId))) fail(errors, `${path}.routineId`, "invalid");
    if (t.yellow !== undefined && !YELLOW_CHOICES.includes(t.yellow)) fail(errors, `${path}.yellow`, "unsupported value");
    if (t.yellowAt !== undefined && (!Number.isFinite(t.yellowAt) || t.yellowAt < 0)) fail(errors, `${path}.yellowAt`, "invalid timestamp");
    if (t.dueSetAt !== undefined && (!Number.isFinite(t.dueSetAt) || t.dueSetAt < 0)) fail(errors, `${path}.dueSetAt`, "invalid timestamp");
    if (t.dueFrom !== undefined && (typeof t.dueFrom !== "string" || !parseLocal(t.dueFrom))) fail(errors, `${path}.dueFrom`, "invalid");
    return v.value;
  }

  function validateSubmissionRecord(x, path, errors) {
    if (!isObj(x)) return fail(errors, path, "must be an object");
    validateMeta(x, path, errors, ["at", "updatedAt", "reviewedAt"]);
    if (typeof x.taskId !== "string" || !ID_RE.test(x.taskId)) fail(errors, `${path}.taskId`, "invalid");
    if (typeof x.by !== "string" || !ID_RE.test(x.by)) fail(errors, `${path}.by`, "invalid");
    if (typeof x.reviewedBy !== "string" || (x.reviewedBy && !ID_RE.test(x.reviewedBy))) fail(errors, `${path}.reviewedBy`, "invalid");
    if (!PROOF_STATUS.includes(x.status)) fail(errors, `${path}.status`, "unsupported value");
    if (!Array.isArray(x.photos) || x.photos.length > LIMITS.proofPhotosMax || !x.photos.every((p) => typeof p === "string" && PHOTO_ID_RE.test(p))) fail(errors, `${path}.photos`, "invalid");
    if (typeof x.audio !== "string" || (x.audio && !AUDIO_ID_RE.test(x.audio))) fail(errors, `${path}.audio`, "invalid");
    if (x.walkId !== undefined && (typeof x.walkId !== "string" || !ID_RE.test(x.walkId))) fail(errors, `${path}.walkId`, "invalid");
    for (const [k, max] of [["title", LIMITS.title], ["note", LIMITS.proofNote], ["reply", LIMITS.proofNote]]) {
      if (typeof x[k] !== "string" || x[k].length > max) fail(errors, `${path}.${k}`, "invalid");
    }
  }

  function cleanSubmission(x) {
    return {
      id: x.id, taskId: x.taskId, title: cleanText(x.title, LIMITS.title), at: x.at, by: x.by, photos: x.photos.slice(), audio: x.audio,
      note: cleanText(x.note, LIMITS.proofNote), status: x.status, reply: cleanText(x.reply, LIMITS.proofNote),
      reviewedAt: x.reviewedAt, reviewedBy: x.reviewedBy, updatedAt: x.updatedAt, updatedBy: String(x.updatedBy || x.by), deleted: x.deleted,
      ...(x.walkId ? { walkId: x.walkId } : {})
    };
  }

  function cleanTask(t) {
    const v = validateTaskInput(t, { strict: true }).value;
    return { id: t.id, ...v, ...(t.assignee ? { assignee: t.assignee } : {}), ...(t.routineId ? { routineId: t.routineId } : {}), ...(t.yellow ? { yellow: t.yellow, yellowAt: t.yellowAt || 0 } : {}), ...(Number.isFinite(t.dueSetAt) ? { dueSetAt: t.dueSetAt } : {}), ...(t.dueFrom ? { dueFrom: t.dueFrom } : {}), seriesId: t.seriesId, createdAt: t.createdAt, updatedAt: t.updatedAt, updatedBy: t.updatedBy, deleted: t.deleted };
  }

  function validateLedgerEntry(e, path, errors) {
    if (!isObj(e)) return fail(errors, path, "must be an object");
    if (typeof e.id !== "string" || !ID_RE.test(e.id)) fail(errors, `${path}.id`, "invalid id");
    if (!LEDGER_TYPES.includes(e.type)) fail(errors, `${path}.type`, "unknown type");
    if (!Number.isInteger(e.points) || Math.abs(e.points) > 100000) fail(errors, `${path}.points`, "invalid");
    if (!Number.isFinite(e.at) || e.at < 0) fail(errors, `${path}.at`, "invalid timestamp");
    if (typeof e.by !== "string" || e.by.length > LIMITS.idLength) fail(errors, `${path}.by`, "invalid");
    if (["complete", "reopen", "miss", "excuse", "forgive"].includes(e.type) && (typeof e.taskId !== "string" || !ID_RE.test(e.taskId))) fail(errors, `${path}.taskId`, "invalid");
    if (e.type === "miss" && e.points > 0) fail(errors, `${path}.points`, "must not be positive");
    if (e.type === "forgive" && e.points < 0) fail(errors, `${path}.points`, "must not be negative");
    if (e.type === "excuse" && e.points !== 0) fail(errors, `${path}.points`, "must be 0");
    if (e.type === "complete" && e.points < 0) fail(errors, `${path}.points`, "must not be negative");
    if (e.type === "redeem" && e.points > 0) fail(errors, `${path}.points`, "must not be positive");
    if (e.title !== undefined && (typeof e.title !== "string" || e.title.length > 140)) fail(errors, `${path}.title`, "invalid");
    if (e.for !== undefined && (typeof e.for !== "string" || !ID_RE.test(e.for))) fail(errors, `${path}.for`, "invalid");
  }

  function cleanLedgerEntry(e) {
    const out = { id: e.id, type: e.type, points: e.points, at: e.at, by: e.by, title: cleanText(e.title, 140) };
    if (e.taskId) out.taskId = e.taskId;
    if (e.rewardId && ID_RE.test(e.rewardId)) out.rewardId = e.rewardId;
    if (e.due && parseLocal(e.due)) out.due = e.due;
    if (e.for) out.for = e.for;
    return out;
  }

  function validateReward(r, path, errors) {
    if (!isObj(r)) return fail(errors, path, "must be an object");
    if (typeof r.id !== "string" || !ID_RE.test(r.id)) fail(errors, `${path}.id`, "invalid id");
    validateRewardInput(r, { strict: true }).errors.forEach((e) => fail(errors, `${path}.${e.field}`, e.message));
    if (!Number.isFinite(r.updatedAt)) fail(errors, `${path}.updatedAt`, "invalid timestamp");
    if (typeof r.deleted !== "boolean") fail(errors, `${path}.deleted`, "must be true/false");
    validateFor(r, path, errors);
  }
  /** Who it's for, as switches (2.24.0; not there otherwise, or from an older app). */
  function validateFor(x, path, errors) { if (x.for !== undefined && (typeof x.for !== "string" || !ID_RE.test(x.for))) fail(errors, `${path}.for`, "invalid"); }

  function cleanReward(r) {
    return { id: r.id, ...validateRewardInput(r, { strict: true }).value, updatedAt: r.updatedAt, updatedBy: String(r.updatedBy || "").slice(0, LIMITS.idLength), deleted: r.deleted, ...(r.for ? { for: r.for } : {}) };
  }

  function validateMeta(x, path, errors, keys) {
    if (typeof x.id !== "string" || !ID_RE.test(x.id)) fail(errors, `${path}.id`, "invalid id");
    for (const k of keys) if (!Number.isFinite(x[k]) || x[k] < 0) fail(errors, `${path}.${k}`, "invalid timestamp");
    for (const k of ["by", "updatedBy", "createdBy"]) if (x[k] !== undefined && (typeof x[k] !== "string" || x[k].length > LIMITS.idLength)) fail(errors, `${path}.${k}`, "invalid");
    if (typeof x.deleted !== "boolean") fail(errors, `${path}.deleted`, "must be true/false");
  }

  function validateCheckinRecord(c, path, errors) {
    if (!isObj(c)) return fail(errors, path, "must be an object");
    validateMeta(c, path, errors, ["at", "updatedAt"]);
    if (typeof c.by !== "string") fail(errors, `${path}.by`, "invalid");
    validateCheckinInput(c, { strict: true }).errors.forEach((e) => fail(errors, `${path}.${e.field}`, e.message));
  }

  function cleanCheckin(c) {
    return { id: c.id, at: c.at, by: c.by, ...validateCheckinInput(c, { strict: true }).value, updatedAt: c.updatedAt, updatedBy: String(c.updatedBy || c.by), deleted: c.deleted };
  }

  function validateNoteRecord(n, path, errors) {
    if (!isObj(n)) return fail(errors, path, "must be an object");
    validateMeta(n, path, errors, ["at", "updatedAt"]);
    if (typeof n.by !== "string") fail(errors, `${path}.by`, "invalid");
    if (typeof n.to !== "string" || (n.to && !ID_RE.test(n.to))) fail(errors, `${path}.to`, "invalid");
    if (n.clicks !== undefined && (!Number.isInteger(n.clicks) || n.clicks < 0 || n.clicks > LIMITS.clicks)) fail(errors, `${path}.clicks`, "invalid");
    if (typeof n.text !== "string" || n.text.length > LIMITS.noteText || (!n.deleted && !n.clicks && !cleanText(n.text, LIMITS.noteText))) fail(errors, `${path}.text`, "invalid");
    if (!NOTE_EMOJI.includes(n.emoji)) fail(errors, `${path}.emoji`, "unsupported value");
    if (!Number.isInteger(n.points) || n.points < 0 || n.points > LIMITS.praiseMax) fail(errors, `${path}.points`, "invalid");
    // Messages (2.9): a group chat, the author's name (groups), and a reply.
    if (n.chat !== undefined && (typeof n.chat !== "string" || (n.chat && !ID_RE.test(n.chat)))) fail(errors, `${path}.chat`, "invalid");
    if (n.chat && (n.clicks || n.points)) fail(errors, `${path}.chat`, "no clicks or points in a group");
    if (n.name !== undefined && (typeof n.name !== "string" || n.name.length > LIMITS.name)) fail(errors, `${path}.name`, "invalid");
    if (n.reply !== undefined && !cleanReply(n.reply)) fail(errors, `${path}.reply`, "invalid");
    if (n.file !== undefined && !cleanFile(n.file)) fail(errors, `${path}.file`, "invalid");
    if (n.fileOnly !== undefined && typeof n.fileOnly !== "boolean") fail(errors, `${path}.fileOnly`, "invalid");
  }

  function cleanNote(n) {
    return { id: n.id, at: n.at, by: n.by, to: n.to, text: cleanText(n.text, LIMITS.noteText), emoji: n.emoji, points: n.points, ...(n.clicks ? { clicks: n.clicks } : {}),
      ...(n.chat ? { chat: n.chat } : {}), ...(n.name ? { name: cleanText(n.name, LIMITS.name) } : {}), ...(n.reply ? { reply: cleanReply(n.reply) } : {}),
      ...(n.file && !n.deleted ? { file: cleanFile(n.file), ...(n.fileOnly === true ? { fileOnly: true } : {}) } : {}),
      updatedAt: n.updatedAt, updatedBy: String(n.updatedBy || n.by), deleted: n.deleted };
  }

  function validateConsents(cs, path, errors) {
    if (!isObj(cs)) return fail(errors, path, "must be an object");
    const entries = Object.entries(cs);
    if (entries.length > 8) fail(errors, path, "too many entries");
    for (const [id, c] of entries) {
      if (!ID_RE.test(id) || !isObj(c) || !Number.isFinite(c.v) || !Number.isFinite(c.at) || typeof c.yes !== "boolean") fail(errors, `${path}.${id}`, "invalid");
    }
  }

  function validateAgreementRecord(a, path, errors) {
    if (!isObj(a)) return fail(errors, path, "must be an object");
    validateMeta(a, path, errors, ["createdAt", "updatedAt"]);
    if (typeof a.createdBy !== "string") fail(errors, `${path}.createdBy`, "invalid");
    validateAgreementInput(a, { strict: true }).errors.forEach((e) => fail(errors, `${path}.${e.field}`, e.message));
    validateConsents(a.consents, `${path}.consents`, errors);
    if (a.reviews !== undefined) {
      if (!isObj(a.reviews) || Object.keys(a.reviews).length > 8) fail(errors, `${path}.reviews`, "invalid");
      else for (const [id, at] of Object.entries(a.reviews)) if (!ID_RE.test(id) || !Number.isFinite(at) || at < 0) fail(errors, `${path}.reviews`, "invalid");
    }
  }

  function cleanAgreement(a) {
    const consents = {};
    for (const [id, c] of Object.entries(a.consents)) consents[id] = { v: c.v, yes: c.yes, at: c.at };
    const reviews = isObj(a.reviews) ? { ...a.reviews } : null;
    return { id: a.id, ...validateAgreementInput(a, { strict: true }).value, createdAt: a.createdAt, createdBy: a.createdBy, updatedAt: a.updatedAt, updatedBy: String(a.updatedBy || a.createdBy), deleted: a.deleted, consents, ...(reviews && Object.keys(reviews).length ? { reviews } : {}) };
  }

  function validateRoutineRecord(r, path, errors) {
    if (!isObj(r)) return fail(errors, path, "must be an object");
    validateMeta(r, path, errors, ["createdAt", "updatedAt"]);
    if (typeof r.createdBy !== "string") fail(errors, `${path}.createdBy`, "invalid");
    if (!parseDateKey(r.start)) fail(errors, `${path}.start`, "invalid date");
    validateFor(r, path, errors);
    validateRoutineInput(r, { strict: true }).errors.forEach((e) => fail(errors, `${path}.${e.field}`, e.message));
  }

  function cleanRoutine(r) {
    return { id: r.id, ...validateRoutineInput(r, { strict: true }).value, start: r.start, createdAt: r.createdAt, createdBy: r.createdBy, updatedAt: r.updatedAt, updatedBy: String(r.updatedBy || r.createdBy), deleted: r.deleted, ...(r.for ? { for: r.for } : {}) };
  }

  function validateGoalRecord(g, path, errors) {
    if (!isObj(g)) return fail(errors, path, "must be an object");
    validateMeta(g, path, errors, ["createdAt", "updatedAt"]);
    if (typeof g.createdBy !== "string") fail(errors, `${path}.createdBy`, "invalid");
    validateFor(g, path, errors);
    validateGoalInput(g, { strict: true }).errors.forEach((e) => fail(errors, `${path}.${e.field}`, e.message));
  }

  function cleanGoal(g) {
    return { id: g.id, ...validateGoalInput(g, { strict: true }).value, createdAt: g.createdAt, createdBy: g.createdBy, updatedAt: g.updatedAt, updatedBy: String(g.updatedBy || g.createdBy), deleted: g.deleted, ...(g.for ? { for: g.for } : {}) };
  }

  function validateLetterRecord(l, path, errors) {
    if (!isObj(l)) return fail(errors, path, "must be an object");
    validateMeta(l, path, errors, ["at", "updatedAt", "openedAt"]);
    for (const k of ["by", "to"]) if (typeof l[k] !== "string" || !ID_RE.test(l[k])) fail(errors, `${path}.${k}`, "invalid");
    validateLetterInput(l, { strict: true }).errors.forEach((e) => fail(errors, `${path}.${e.field}`, e.message));
  }

  function cleanLetter(l) {
    return { id: l.id, at: l.at, by: l.by, to: l.to, ...validateLetterInput(l, { strict: true }).value, openedAt: l.openedAt, updatedAt: l.updatedAt, updatedBy: String(l.updatedBy || l.by), deleted: l.deleted };
  }

  function cleanReviewPlan(p, errors, path) {
    if (p === undefined) return defaultReviewPlan();
    if (!isObj(p) || !REVIEW_MONTHS.includes(p.months) || !Number.isFinite(p.updatedAt) || p.updatedAt < 0 || typeof p.updatedBy !== "string" || p.updatedBy.length > LIMITS.idLength) {
      fail(errors, path, "invalid");
      return defaultReviewPlan();
    }
    return { months: p.months, updatedAt: p.updatedAt, updatedBy: p.updatedBy };
  }

  function validateConsequenceRecord(q, path, errors) {
    if (!isObj(q)) return fail(errors, path, "must be an object");
    validateMeta(q, path, errors, ["at", "updatedAt"]);
    for (const k of ["by", "to", "agreementId"]) if (typeof q[k] !== "string" || !ID_RE.test(q[k])) fail(errors, `${path}.${k}`, "invalid");
    if (typeof q.title !== "string" || q.title.length > LIMITS.agreementTitle) fail(errors, `${path}.title`, "invalid");
    if (typeof q.details !== "string" || q.details.length > LIMITS.agreementDetails) fail(errors, `${path}.details`, "invalid");
    if (typeof q.reason !== "string" || q.reason.length > LIMITS.consequenceReason) fail(errors, `${path}.reason`, "invalid");
    if (!Number.isInteger(q.points) || q.points < 0 || q.points > LIMITS.penaltyMax) fail(errors, `${path}.points`, "invalid");
    if (!CONSEQUENCE_STATUS.includes(q.status)) fail(errors, `${path}.status`, "unsupported value");
  }

  function cleanConsequence(q) {
    return {
      id: q.id, at: q.at, by: q.by, to: q.to, agreementId: q.agreementId,
      title: cleanText(q.title, LIMITS.agreementTitle), details: cleanText(q.details, LIMITS.agreementDetails),
      points: q.points, reason: cleanText(q.reason, LIMITS.consequenceReason), status: q.status,
      updatedAt: q.updatedAt, updatedBy: String(q.updatedBy || q.by), deleted: q.deleted
    };
  }

  function validateTaskNoteRecord(n, path, errors) {
    if (!isObj(n)) return fail(errors, path, "must be an object");
    validateMeta(n, path, errors, ["at", "updatedAt"]);
    for (const k of ["taskId", "by"]) if (typeof n[k] !== "string" || !ID_RE.test(n[k])) fail(errors, `${path}.${k}`, "invalid");
    if (typeof n.text !== "string" || n.text.length > LIMITS.taskNote) fail(errors, `${path}.text`, "invalid");
  }
  function cleanTaskNote(n) {
    return { id: n.id, taskId: n.taskId, by: n.by, text: cleanText(n.text, LIMITS.taskNote), at: n.at, updatedAt: n.updatedAt, updatedBy: String(n.updatedBy || n.by), deleted: n.deleted };
  }

  function validateTicketRecord(t, path, errors) {
    if (!isObj(t)) return fail(errors, path, "must be an object");
    validateMeta(t, path, errors, ["at", "updatedAt"]);
    for (const k of ["holder", "giver"]) if (typeof t[k] !== "string" || !ID_RE.test(t[k])) fail(errors, `${path}.${k}`, "invalid");
    if (!TICKET_KINDS.includes(t.kind)) fail(errors, `${path}.kind`, "unsupported value");
    if (!TICKET_STATUS.includes(t.status)) fail(errors, `${path}.status`, "unsupported value");
    for (const [k, max] of [["title", LIMITS.rewardTitle], ["note", LIMITS.ticketNote], ["emoji", 8]]) if (typeof t[k] !== "string" || t[k].length > max) fail(errors, `${path}.${k}`, "invalid");
    for (const k of ["rewardId", "requestId"]) if (typeof t[k] !== "string" || (t[k] && !ID_RE.test(t[k]))) fail(errors, `${path}.${k}`, "invalid");
    if (!Number.isInteger(t.cost) || t.cost < 0 || t.cost > LIMITS.rewardCostMax) fail(errors, `${path}.cost`, "invalid");
    for (const k of ["expiresAt", "usedAt"]) if (!Number.isFinite(t[k]) || t[k] < 0) fail(errors, `${path}.${k}`, "invalid");
  }
  function cleanTicket(t) {
    return { id: t.id, kind: t.kind, rewardId: t.rewardId, title: cleanText(t.title, LIMITS.rewardTitle), emoji: cleanText(t.emoji, 8) || "🎁",
      note: cleanText(t.note, LIMITS.ticketNote), cost: t.cost, holder: t.holder, giver: t.giver, requestId: t.requestId, at: t.at,
      expiresAt: t.expiresAt, status: t.status, usedAt: t.usedAt, updatedAt: t.updatedAt, updatedBy: String(t.updatedBy || t.holder), deleted: t.deleted };
  }

  function validateRequestRecord(q, path, errors) {
    if (!isObj(q)) return fail(errors, path, "must be an object");
    validateMeta(q, path, errors, ["at", "updatedAt"]);
    for (const k of ["by", "to"]) if (typeof q[k] !== "string" || !ID_RE.test(q[k])) fail(errors, `${path}.${k}`, "invalid");
    if (!REQUEST_KINDS.includes(q.kind)) fail(errors, `${path}.kind`, "unsupported value");
    if (!REQUEST_STATUS.includes(q.status)) fail(errors, `${path}.status`, "unsupported value");
    for (const [k, max] of [["text", LIMITS.requestText], ["reply", LIMITS.requestText], ["title", LIMITS.rewardTitle]]) {
      if (typeof q[k] !== "string" || q[k].length > max) fail(errors, `${path}.${k}`, "invalid");
    }
    if (typeof q.rewardId !== "string" || (q.rewardId && !ID_RE.test(q.rewardId))) fail(errors, `${path}.rewardId`, "invalid");
    if (!Number.isInteger(q.cost) || q.cost < 0 || q.cost > LIMITS.rewardCostMax) fail(errors, `${path}.cost`, "invalid");
    if (q.later !== undefined && typeof q.later !== "boolean") fail(errors, `${path}.later`, "invalid");
    if (q.taskId !== undefined && (typeof q.taskId !== "string" || !ID_RE.test(q.taskId))) fail(errors, `${path}.taskId`, "invalid");
    if (q.change !== undefined && !TASK_CHANGES.includes(q.change)) fail(errors, `${path}.change`, "unsupported value");
    if (q.until !== undefined && (typeof q.until !== "string" || !parseDateKey(q.until))) fail(errors, `${path}.until`, "invalid");
    if (q.routineId !== undefined && (typeof q.routineId !== "string" || !ID_RE.test(q.routineId))) fail(errors, `${path}.routineId`, "invalid");
    if (q.minutes !== undefined && (!Number.isInteger(q.minutes) || q.minutes < TASK_DELAY_MIN || q.minutes > TASK_DELAY_MAX)) fail(errors, `${path}.minutes`, "invalid");
    if (q.route !== undefined && (q.kind !== "task" || !normalizeRoute(q.route))) fail(errors, `${path}.route`, "invalid");
  }

  /** What a request about a task (2.18.6) or a whole routine (2.21.0) is about; these fields never change. */
  function requestAbout(q) {
    return { ...(q.routineId ? { routineId: q.routineId } : { taskId: q.taskId }), change: q.change, ...(q.until ? { until: q.until } : {}), ...(q.minutes ? { minutes: q.minutes } : {}) };
  }

  function cleanRequest(q) {
    return {
      id: q.id, at: q.at, by: q.by, to: q.to, kind: q.kind, text: cleanText(q.text, LIMITS.requestText),
      rewardId: q.rewardId, title: cleanText(q.title, LIMITS.rewardTitle), cost: q.cost, status: q.status,
      reply: cleanText(q.reply, LIMITS.requestText), updatedAt: q.updatedAt, updatedBy: String(q.updatedBy || q.by), deleted: q.deleted,
      ...(q.later ? { later: true } : {}),
      ...((q.taskId || q.routineId) && q.change ? requestAbout(q) : {}),
      ...(q.route ? { route: normalizeRoute(q.route) } : {})
    };
  }

  function cleanActivity(a) {
    if (!isObj(a) || typeof a.id !== "string" || !ID_RE.test(a.id) || !Number.isFinite(a.at)) return null;
    return { id: a.id, at: a.at, by: String(a.by || "").slice(0, LIMITS.idLength), type: cleanText(a.type, 32), ref: cleanText(a.ref, LIMITS.idLength), text: cleanText(a.text, 140) };
  }

  function cleanSettings(s, errors, path) {
    const d = defaultSettings();
    if (s === undefined) return d;
    if (!isObj(s)) { fail(errors, path, "must be an object"); return d; }
    const out = { ...d };
    const bool = (k) => { if (s[k] !== undefined) { if (typeof s[k] !== "boolean") fail(errors, `${path}.${k}`, "must be true/false"); else out[k] = s[k]; } };
    const pick = (k, list) => { if (s[k] !== undefined) { if (!list.includes(s[k])) fail(errors, `${path}.${k}`, "unsupported value"); else out[k] = s[k]; } };
    bool("notifications"); bool("quietEnabled"); bool("paused"); bool("checkinReminder"); bool("live"); bool("countdown"); bool("bgCheck"); bool("widgetNames"); bool("clockManual"); bool("shareLocation");
    if (s.noMediaFrom !== undefined) { if (!Array.isArray(s.noMediaFrom) || s.noMediaFrom.length > 16 || !s.noMediaFrom.every((x) => typeof x === "string" && ID_RE.test(x))) fail(errors, `${path}.noMediaFrom`, "invalid"); else out.noMediaFrom = Array.from(new Set(s.noMediaFrom)); }
    pick("sound", SOUNDS); pick("notificationPrivacy", PRIVACY); pick("roleNames", Object.keys(ROLE_NAMES));
    pick("activityKeep", Object.keys(ACTIVITY_KEEP));
    pick("notesKeep", Object.keys(ACTIVITY_KEEP));
    pick("checkinsKeep", Object.keys(ACTIVITY_KEEP));
    pick("doneKeep", Object.keys(ACTIVITY_KEEP));
    if (s.checkinTime !== undefined) { if (parseHHMM(s.checkinTime) === null) fail(errors, `${path}.checkinTime`, "must be HH:mm"); else out.checkinTime = s.checkinTime; }
    if (s.volume !== undefined) { if (typeof s.volume !== "number" || !(s.volume >= 0 && s.volume <= 1)) fail(errors, `${path}.volume`, "must be 0–1"); else out.volume = s.volume; }
    if (s.leadMinutes !== undefined) { if (!Number.isInteger(s.leadMinutes) || s.leadMinutes < 0 || s.leadMinutes > 10080) fail(errors, `${path}.leadMinutes`, "invalid"); else out.leadMinutes = s.leadMinutes; }
    for (const k of ["quietStart", "quietEnd"]) if (s[k] !== undefined) { if (parseHHMM(s[k]) === null) fail(errors, `${path}.${k}`, "must be HH:mm"); else out[k] = s[k]; }
    if (s.pausedAt !== undefined) { if (!Number.isFinite(s.pausedAt)) fail(errors, `${path}.pausedAt`, "invalid"); else out.pausedAt = s.pausedAt; }
    return out;
  }

  function cleanProfile(p, errors, path) {
    const d = defaultProfile();
    if (p === undefined) return d;
    if (!isObj(p)) { fail(errors, path, "must be an object"); return d; }
    const out = { ...d };
    if (p.name !== undefined) { if (typeof p.name !== "string" || p.name.length > LIMITS.name) fail(errors, `${path}.name`, "invalid"); else out.name = cleanText(p.name, LIMITS.name) || "Pup"; }
    const pick = (k, list) => { if (p[k] !== undefined) { if (!list.includes(p[k])) fail(errors, `${path}.${k}`, "unsupported value"); else out[k] = p[k]; } };
    pick("role", ROLES); pick("avatar", ALL_AVATARS); pick("collar", COLLARS); pick("theme", THEMES);
    pick("frame", AVATAR_FRAMES); pick("badge", AVATAR_BADGES);
    if (p.photo !== undefined && p.photo !== "") { if (!validPhoto(p.photo)) fail(errors, `${path}.photo`, "must be a small picture"); else out.photo = p.photo; }
    return out;
  }

  function checkUnique(list, path, errors) {
    const seen = new Set();
    list.forEach((x, i) => { if (x && typeof x.id === "string") { if (seen.has(x.id)) fail(errors, `${path}[${i}].id`, "duplicate id"); seen.add(x.id); } });
  }

  /**
   * Strictly validate the data portion of a v2 state/backup. Returns { ok, errors, data }.
   * Nothing is partially applied: callers only replace their state when ok is true.
   */
  function validateData(d) {
    const errors = [];
    if (!isObj(d)) return { ok: false, errors: ["data: must be an object"] };
    for (const k of ["tasks", "ledger", "rewards"]) if (!Array.isArray(d[k])) fail(errors, k, "must be a list");
    // activity, checkins, notes and agreements are optional so older backups and partners still work.
    for (const k of ["activity", "checkins", "notes", "agreements", "consequences", "requests", "submissions", "routines", "goals", "letters", "reactions", "chatStates", "chats", "tickets", "taskNotes", "walks"]) if (d[k] !== undefined && !Array.isArray(d[k])) fail(errors, k, "must be a list");
    if (errors.length) return { ok: false, errors };
    const checkins = d.checkins || [], notes = d.notes || [], agreements = d.agreements || [], consequences = d.consequences || [], requests = d.requests || [];
    const submissions = d.submissions || [];
    const routines = d.routines || [], goals = d.goals || [], letters = d.letters || [];
    if (submissions.length > LIMITS.submissions * 2) fail(errors, "submissions", "too many entries");
    if (routines.length > LIMITS.routines * 5) fail(errors, "routines", "too many entries");
    if (goals.length > LIMITS.goals * 5) fail(errors, "goals", "too many entries");
    if (letters.length > LIMITS.letters * 2) fail(errors, "letters", "too many entries");
    const tickets = d.tickets || [];
    if (tickets.length > LIMITS.tickets * 2) fail(errors, "tickets", "too many entries");
    const taskNotes = d.taskNotes || [];
    if (taskNotes.length > LIMITS.taskNotes * 2) fail(errors, "taskNotes", "too many entries");
    const walks = d.walks || [];
    if (walks.length > LIMITS.walks * 2) fail(errors, "walks", "too many entries");
    const reactions = d.reactions || [], chatStates = d.chatStates || [], chats = d.chats || [];
    if (reactions.length > LIMITS.reactions * 2) fail(errors, "reactions", "too many entries");
    if (chatStates.length > LIMITS.chatStates * 2) fail(errors, "chatStates", "too many entries");
    if (chats.length > LIMITS.groups * 2) fail(errors, "chats", "too many entries");
    if (checkins.length > LIMITS.checkins * 2) fail(errors, "checkins", "too many entries");
    if (notes.length > LIMITS.notes * 2) fail(errors, "notes", "too many entries");
    if (agreements.length > LIMITS.agreements * 5) fail(errors, "agreements", "too many entries");
    if (consequences.length > LIMITS.consequences * 2) fail(errors, "consequences", "too many entries");
    if (requests.length > LIMITS.requests * 2) fail(errors, "requests", "too many entries");
    if (errors.length) return { ok: false, errors };
    checkins.forEach((c, i) => validateCheckinRecord(c, `checkins[${i}]`, errors));
    notes.forEach((n, i) => validateNoteRecord(n, `notes[${i}]`, errors));
    agreements.forEach((a, i) => validateAgreementRecord(a, `agreements[${i}]`, errors));
    consequences.forEach((q, i) => validateConsequenceRecord(q, `consequences[${i}]`, errors));
    checkUnique(consequences, "consequences", errors);
    requests.forEach((q, i) => validateRequestRecord(q, `requests[${i}]`, errors));
    tickets.forEach((t, i) => validateTicketRecord(t, `tickets[${i}]`, errors));
    taskNotes.forEach((n, i) => validateTaskNoteRecord(n, `taskNotes[${i}]`, errors));
    walks.forEach((w, i) => validateWalkRecord(w, `walks[${i}]`, errors));
    checkUnique(requests, "requests", errors);
    submissions.forEach((x, i) => validateSubmissionRecord(x, `submissions[${i}]`, errors));
    checkUnique(submissions, "submissions", errors);
    routines.forEach((r, i) => validateRoutineRecord(r, `routines[${i}]`, errors));
    goals.forEach((g, i) => validateGoalRecord(g, `goals[${i}]`, errors));
    letters.forEach((l, i) => validateLetterRecord(l, `letters[${i}]`, errors));
    checkUnique(routines, "routines", errors); checkUnique(goals, "goals", errors); checkUnique(letters, "letters", errors); checkUnique(tickets, "tickets", errors); checkUnique(taskNotes, "taskNotes", errors); checkUnique(walks, "walks", errors);
    reactions.forEach((r, i) => validateReactionRecord(r, `reactions[${i}]`, errors));
    chatStates.forEach((r, i) => validateChatStateRecord(r, `chatStates[${i}]`, errors));
    chats.forEach((g, i) => validateGroupRecord(g, `chats[${i}]`, errors));
    checkUnique(reactions, "reactions", errors); checkUnique(chatStates, "chatStates", errors); checkUnique(chats, "chats", errors);
    const reviewPlan = cleanReviewPlan(d.reviewPlan, errors, "reviewPlan");
    checkUnique(checkins, "checkins", errors); checkUnique(notes, "notes", errors); checkUnique(agreements, "agreements", errors);
    if (d.tasks.length > LIMITS.tasks) fail(errors, "tasks", "too many tasks");
    if (d.ledger.length > LIMITS.ledger) fail(errors, "ledger", "too many entries");
    if (d.rewards.length > LIMITS.rewards * 5) fail(errors, "rewards", "too many rewards");
    d.tasks.forEach((t, i) => validateTaskRecord(t, `tasks[${i}]`, errors));
    d.ledger.forEach((e, i) => validateLedgerEntry(e, `ledger[${i}]`, errors));
    d.rewards.forEach((r, i) => validateReward(r, `rewards[${i}]`, errors));
    checkUnique(d.tasks, "tasks", errors); checkUnique(d.ledger, "ledger", errors); checkUnique(d.rewards, "rewards", errors);
    const settings = cleanSettings(d.settings, errors, "settings");
    const profile = cleanProfile(d.profile, errors, "profile");
    if (errors.length) return { ok: false, errors: errors.slice(0, 20) };
    return {
      ok: true, errors: [],
      data: {
        profile, settings,
        tasks: d.tasks.map(cleanTask),
        ledger: d.ledger.map(cleanLedgerEntry),
        rewards: d.rewards.map(cleanReward),
        activity: (d.activity || []).map(cleanActivity).filter(Boolean).slice(-LIMITS.activity),
        checkins: trimNewest(checkins.map(cleanCheckin), LIMITS.checkins),
        notes: trimNewest(notes.map(cleanNote), LIMITS.notes),
        agreements: agreements.map(cleanAgreement),
        consequences: trimNewest(consequences.map(cleanConsequence), LIMITS.consequences),
        requests: capRouteRequests(trimNewest(requests.map(cleanRequest), LIMITS.requests)),
        tickets: trimNewest(tickets.map(cleanTicket), LIMITS.tickets),
        taskNotes: trimNewest(taskNotes.map(cleanTaskNote), LIMITS.taskNotes),
        walks: trimNewest(walks.map(cleanWalk), LIMITS.walks),
        submissions: trimNewest(submissions.map(cleanSubmission), LIMITS.submissions),
        routines: routines.map(cleanRoutine),
        goals: goals.map(cleanGoal),
        letters: trimNewest(letters.map(cleanLetter), LIMITS.letters),
        reactions: trimNewest(reactions.map(cleanReaction), LIMITS.reactions),
        chatStates: trimNewest(chatStates.map(cleanChatState), LIMITS.chatStates),
        chats: trimNewest(chats.map(cleanGroup), LIMITS.groups),
        reviewPlan
      }
    };
  }

  /** Convert the v1 prototype data (pup_tasks / pup_settings / pup_points) into v2 data. */
  function migrateV1(v1, ctx) {
    const errors = [];
    if (!isObj(v1) || !Array.isArray(v1.tasks)) return { ok: false, errors: ["tasks: must be a list"] };
    if (v1.tasks.length > LIMITS.tasks) return { ok: false, errors: ["tasks: too many tasks"] };
    const now = ctx.now, by = ctx.by;
    const tasks = [], ledger = [];
    const seen = new Set();
    let completedPoints = 0;
    v1.tasks.forEach((t, i) => {
      if (!isObj(t)) return fail(errors, `tasks[${i}]`, "must be an object");
      const v = validateTaskInput({ title: t.title, due: t.due, points: t.points, note: t.note, repeat: t.repeat });
      if (!v.ok) return v.errors.forEach((e) => fail(errors, `tasks[${i}].${e.field}`, e.message));
      let id = `t-v1-${String(t.id).replace(/[^A-Za-z0-9_-]/g, "").slice(0, 40) || i}`;
      while (seen.has(id)) id += "x";
      seen.add(id);
      tasks.push({ id, ...v.value, seriesId: `s-v1-${id.slice(5)}`, createdAt: now, updatedAt: now, updatedBy: by, deleted: false });
      if (t.done === true) {
        ledger.push({ id: `l-v1-${id.slice(5)}`, type: "complete", taskId: id, title: v.value.title, points: v.value.points, at: now, by, due: v.value.due });
        completedPoints += v.value.points;
      }
    });
    if (errors.length) return { ok: false, errors: errors.slice(0, 20) };
    const earned = Number(v1.earned);
    if (Number.isFinite(earned) && earned >= 0 && Math.round(earned) !== completedPoints) {
      ledger.push({ id: "l-v1-carry", type: "adjust", points: Math.round(earned) - completedPoints, at: now, by, title: "Points carried over from version 1" });
    }
    const s = isObj(v1.settings) ? v1.settings : {};
    const settings = defaultSettings();
    if (typeof s.notifications === "boolean") settings.notifications = s.notifications;
    if (typeof s.clicker === "boolean") settings.sound = s.clicker ? "clicker" : "off";
    settings.leadMinutes = 0; // v1 reminded exactly at the due time
    const profile = defaultProfile();
    if (typeof s.name === "string" && cleanText(s.name, LIMITS.name)) profile.name = cleanText(s.name, LIMITS.name);
    return { ok: true, errors: [], data: { profile, settings, tasks, ledger, rewards: defaultRewards(now, by), activity: [] } };
  }

  /** Parse a backup file (v1 or v2). Returns { ok, errors, data }. */
  function parseBackup(text, ctx) {
    let obj;
    try { obj = typeof text === "string" ? JSON.parse(text) : text; }
    catch (e) { return { ok: false, errors: ["This file is not valid JSON."] }; }
    if (!isObj(obj)) return { ok: false, errors: ["This is not a Pup Tracker backup."] };
    if (obj.format === LEGACY_BACKUP_FORMAT) return migrateV1(obj, ctx);
    if (obj.format !== BACKUP_FORMAT) return { ok: false, errors: ["This is not a Pup Tracker backup."] };
    if (obj.schemaVersion !== SCHEMA_VERSION) return { ok: false, errors: [`Unsupported backup version ${obj.schemaVersion}.`] };
    return validateData(obj.data);
  }

  function serializeBackup(state, now) {
    return {
      format: BACKUP_FORMAT,
      schemaVersion: SCHEMA_VERSION,
      exportedAt: new Date(now).toISOString(),
      data: {
        profile: state.profile, settings: state.settings,
        tasks: state.tasks, ledger: state.ledger, rewards: state.rewards, activity: state.activity,
        checkins: state.checkins, notes: state.notes, agreements: state.agreements, consequences: state.consequences,
        requests: state.requests, submissions: state.submissions || [], tickets: state.tickets || [], taskNotes: state.taskNotes || [], walks: state.walks || [],
        routines: state.routines || [], goals: state.goals || [], letters: state.letters || [], reviewPlan: state.reviewPlan || defaultReviewPlan(),
        reactions: state.reactions || [], chatStates: state.chatStates || [], chats: state.chats || []
      }
    };
  }

  /** Replace this device's data with validated data, keeping device identity and pairing. */
  function applyData(state, data, now) {
    state.profile = data.profile; state.settings = data.settings;
    state.tasks = data.tasks; state.ledger = data.ledger; state.rewards = data.rewards; state.activity = data.activity;
    state.checkins = data.checkins || []; state.notes = data.notes || []; state.agreements = data.agreements || [];
    state.consequences = data.consequences || [];
    state.requests = data.requests || [];
    state.tickets = data.tickets || [];
    state.taskNotes = data.taskNotes || [];
    state.walks = data.walks || [];
    state.submissions = data.submissions || [];
    state.routines = data.routines || [];
    state.goals = data.goals || [];
    state.letters = data.letters || [];
    state.reactions = data.reactions || [];
    state.chatStates = data.chatStates || [];
    state.chats = data.chats || [];
    state.reviewPlan = data.reviewPlan || defaultReviewPlan();
    assignLedgerOwners(state);
    touchMember(state, now);
    settleRoles(state, now); // a restored backup can't change a locked role
    return state;
  }

  /** Load persisted state (v2 JSON) or migrate v1 keys. Never throws. */
  function loadState(raw, legacy, ctx) {
    const now = ctx.now;
    if (raw) {
      try {
        const obj = JSON.parse(raw);
        if (isObj(obj) && obj.schemaVersion === SCHEMA_VERSION && typeof obj.deviceId === "string" && ID_RE.test(obj.deviceId)) {
          const v = validateData(obj);
          if (v.ok) {
            const st = createState({ now, deviceId: obj.deviceId, empty: true });
            applyData(st, v.data, now);
            st.members = cleanMembers(obj.members, st.deviceId) || st.members;
            touchMember(st, now);
            st.partner = cleanPartner(obj.partner);
            st.hiddenNotes = cleanHiddenNotes(obj.hiddenNotes);
            settleRoles(st, now);
            return { state: st, source: "v2" };
          }
          return { state: null, source: "corrupt", errors: v.errors };
        }
      } catch (e) { /* fall through */ }
      return { state: null, source: "corrupt", errors: ["Saved data could not be read."] };
    }
    if (legacy && legacy.tasks) {
      const st = createState({ now, empty: true });
      const m = migrateV1(legacy, { now, by: st.deviceId });
      if (m.ok) { applyData(st, m.data, now); return { state: st, source: "v1" }; }
      return { state: null, source: "corrupt", errors: m.errors };
    }
    return { state: createState({ now }), source: "new" };
  }

  function cleanPartner(p) {
    if (!isObj(p) || typeof p.deviceId !== "string" || !ID_RE.test(p.deviceId)) return null;
    const out = { deviceId: p.deviceId, name: cleanText(p.name, LIMITS.name) || "Partner", role: ROLES.includes(p.role) ? p.role : "solo", pairedAt: Number.isFinite(p.pairedAt) ? p.pairedAt : 0 };
    if (Number.isFinite(p.rulesAt) && p.rulesAt > 0) out.rulesAt = p.rulesAt; // when their app was first seen to know the 2.24 switch rules
    const l = p.lock;
    if (isObj(l) && typeof l.owner === "string" && ID_RE.test(l.owner) && typeof l.pup === "string" && ID_RE.test(l.pup) && l.owner !== l.pup) {
      out.lock = { owner: l.owner, pup: l.pup, at: Number.isFinite(l.at) ? l.at : 0 };
    }
    return out;
  }

  function cleanMembers(m, selfId) {
    if (!isObj(m)) return null;
    const out = {};
    let n = 0;
    for (const [id, v] of Object.entries(m)) {
      if (!ID_RE.test(id) || !isObj(v) || ++n > 8) continue;
      out[id] = {
        name: cleanText(v.name, LIMITS.name) || "Pup",
        role: ROLES.includes(v.role) ? v.role : "solo",
        avatar: ALL_AVATARS.includes(v.avatar) ? v.avatar : "🐶",
        collar: COLLARS.includes(v.collar) ? v.collar : "pink",
        frame: AVATAR_FRAMES.includes(v.frame) ? v.frame : "auto",
        badge: AVATAR_BADGES.includes(v.badge) ? v.badge : "",
        photo: validPhoto(v.photo) ? v.photo : "",
        paused: v.paused === true,
        clockManual: v.clockManual === true,
        locShare: v.locShare === true,
        ...(v.noMedia === true ? { noMedia: true } : {}),
        updatedAt: Number.isFinite(v.updatedAt) ? v.updatedAt : 0
      };
    }
    return out;
  }

  function serializeState(state) { return JSON.stringify(state); }

  // ------------------------------------------------------------ the book: one private relationship per partner

  /*
   * A phone paired with several partners keeps a "book": one classic state per partner (rels), in pairing order,
   * plus the "Just me" state while there is no partner (solo). Each relationship syncs only with its own partner,
   * so nothing one partner shares ever reaches another. Name, look and phone settings are the same in every
   * relationship; the role is per relationship.
   */
  const BOOK_FORMAT = "pup-book-v1";
  const BOOK_BACKUP_FORMAT = "pup-tracker-book-backup-v1";
  const MAX_PARTNERS = 8;

  /** The partner a relationship is with ("" for "Just me"). */
  function relKey(state) { return state && state.partner ? state.partner.deviceId : ""; }

  function newBook(state) {
    const book = { format: BOOK_FORMAT, deviceId: state.deviceId, order: [], rels: {}, solo: null };
    if (state.partner) { book.rels[state.partner.deviceId] = state; book.order.push(state.partner.deviceId); }
    else book.solo = state;
    return book;
  }

  /** The relationships in pairing order, or just "Just me" when there is no partner. */
  function bookStates(book) {
    const list = book.order.map((id) => book.rels[id]).filter(Boolean);
    return list.length ? list : [book.solo];
  }

  function serializeBook(book) { return JSON.stringify(book); }

  /** Load a saved book, or a pre-2.0 single state (which becomes a book). Never throws. */
  function loadBook(raw, legacy, ctx) {
    let obj = null;
    if (raw) { try { obj = JSON.parse(raw); } catch (e) { obj = null; } }
    if (!isObj(obj) || obj.format !== BOOK_FORMAT) {
      const res = loadState(raw, legacy, ctx);
      return res.state ? { book: newBook(res.state), source: res.source } : { book: null, source: "corrupt", errors: res.errors };
    }
    if (typeof obj.deviceId !== "string" || !ID_RE.test(obj.deviceId)) return { book: null, source: "corrupt", errors: ["Saved data could not be read."] };
    const book = { format: BOOK_FORMAT, deviceId: obj.deviceId, order: [], rels: {}, solo: null };
    const errors = [];
    const order = Array.isArray(obj.order) ? obj.order : [];
    for (const id of order) {
      if (typeof id !== "string" || !ID_RE.test(id) || book.rels[id] || !isObj(obj.rels) || !isObj(obj.rels[id])) continue;
      const res = loadState(JSON.stringify(obj.rels[id]), null, ctx);
      const st = res.state;
      if (!st || st.deviceId !== book.deviceId || relKey(st) !== id) { errors.push(`The relationship with ${id} couldn't be read.`); continue; }
      book.rels[id] = st; book.order.push(id);
      if (book.order.length >= MAX_PARTNERS) break;
    }
    if (isObj(obj.solo)) {
      const res = loadState(JSON.stringify(obj.solo), null, ctx);
      if (res.state && res.state.deviceId === book.deviceId) { if (res.state.partner) forgetPartner(res.state, ctx.now); book.solo = res.state; }
    }
    if (!book.order.length && !book.solo) book.solo = createState({ now: ctx.now, deviceId: book.deviceId });
    if (book.order.length) book.solo = null;
    return { book, source: errors.length ? "partial" : "book", errors };
  }

  /**
   * A relationship for a newly paired partner. The first partner takes over "Just me" (what you had becomes shared
   * with them); later ones start empty, with your name, look and settings. Pairing again with someone keeps what
   * you had together. role: your role with them (organizer, participant, or solo for "we both lead").
   */
  function addRel(book, partnerId, role, now) {
    if (typeof partnerId !== "string" || !ID_RE.test(partnerId) || partnerId === book.deviceId) return null;
    if (book.rels[partnerId]) return book.rels[partnerId];
    if (book.order.length >= MAX_PARTNERS) return null;
    let st;
    if (book.solo && !book.order.length) {
      st = book.solo;
      book.solo = null;
    } else {
      const from = bookStates(book)[0];
      st = createState({ now, deviceId: book.deviceId, empty: true });
      if (from) { st.profile = { ...from.profile }; st.settings = { ...from.settings }; }
    }
    if (ROLES.includes(role) && !roleLock(st)) st.profile.role = role;
    touchMember(st, now);
    book.rels[partnerId] = st;
    book.order.push(partnerId);
    return st;
  }

  /**
   * Unlink one partner. With others left, what you shared with this one is removed from this phone (they keep their
   * copy). The last one becomes "Just me" again, keeping everything, as before multi-partner pairing.
   */
  function removeRel(book, partnerId, now) {
    const st = book.rels[partnerId];
    if (!st) return null;
    delete book.rels[partnerId];
    book.order = book.order.filter((id) => id !== partnerId);
    if (!book.order.length) { forgetPartner(st, now); book.solo = st; }
    return st;
  }

  /**
   * Copy your name, look and phone settings from one relationship to all the others (the role stays per
   * relationship). Returns the partners whose copy changed, so they hear about it at the next sync.
   */
  function shareProfile(book, from, now) {
    const changed = [];
    const key = (st) => JSON.stringify([{ ...st.profile, role: "" }, st.settings]);
    const want = key(from);
    for (const st of book.order.map((id) => book.rels[id]).concat(book.solo ? [book.solo] : [])) {
      if (!st || st === from || key(st) === want) continue;
      st.profile = { ...from.profile, role: st.profile.role };
      st.settings = { ...from.settings };
      touchMember(st, now);
      if (st.partner) changed.push(st.partner.deviceId);
    }
    return changed;
  }

  /** A backup of every relationship on this phone. */
  function serializeBookBackup(book, now) {
    const rels = {};
    for (const id of book.order) rels[id] = serializeBackup(book.rels[id], now);
    return { format: BOOK_BACKUP_FORMAT, exportedAt: new Date(now).toISOString(), order: book.order.slice(), rels, solo: book.solo ? serializeBackup(book.solo, now) : null };
  }

  // ------------------------------------------------------------ sync (local Wi-Fi, no server)

  const SWITCH_RULES = 1;

  /** The shared part of the state sent to a paired partner. Settings stay on each device. */
  function syncPayload(state, now) {
    touchMember(state, now);
    return {
      format: SYNC_FORMAT, schemaVersion: SCHEMA_VERSION, from: state.deviceId, sentAt: now,
      // Notification texts for the partner's phone while its app is closed (see alertsFor).
      alerts: alertsFor(state, state.partner ? state.partner.deviceId : "", now),
      data: {
        tasks: state.tasks, ledger: state.ledger, rewards: state.rewards, activity: state.activity, members: state.members,
        // Private check-ins never leave this phone.
        checkins: (state.checkins || []).filter((c) => !c.private), notes: state.notes || [],
        agreements: (state.agreements || []).filter((a) => !NEWER_KINDS.includes(a.kind)),
        agreementsMore: (state.agreements || []).filter((a) => NEWER_KINDS.includes(a.kind)),
        consequences: state.consequences || [], requests: state.requests || [], submissions: state.submissions || [],
        routines: state.routines || [], goals: state.goals || [], letters: state.letters || [], reviewPlan: state.reviewPlan || defaultReviewPlan(),
        reactions: state.reactions || [], chatStates: state.chatStates || [], chats: state.chats || [], tickets: state.tickets || [],
        taskNotes: state.taskNotes || [],
        walks: state.walks || [],
        rules: SWITCH_RULES // this app knows who leads what between switches (2.24.0)
      }
    };
  }

  /**
   * The pup's side, when this phone is the owner's (else null). Things dated before the pairing are the pup's own past.
   * As switches (2.24.0) the partner is the pup of what's for them (`both`), from when their app was first seen to know
   * these rules: an older app still lets them do more, and refusing that would only make the two phones differ.
   */
  function pupSide(local) {
    const r = roles(local);
    if (r.mode === "equal") return local.partner.rulesAt ? { pup: local.partner.deviceId, since: local.partner.rulesAt, both: true } : null;
    return r.mode === "owner-pup" && r.owner === local.deviceId ? { pup: r.pup, since: (local.partner && local.partner.pairedAt) || 0 } : null;
  }

  /**
   * Tasks from the pup's phone, on the owner's phone (2.10.2). The pup can't add or edit tasks; their phone only sets
   * out routine steps and the next copy of a repeat. So a pup's version of a task this phone has is ignored (its own
   * routine upkeep does the same), and a new one counts only as a routine step or a repeat's next copy, with the
   * points and proof of its routine step or series.
   */
  function trustedTasksFromPartner(local, remote) {
    const side = pupSide(local), list = remote.tasks || [];
    if (!side) return list;
    const mine = new Map(local.tasks.map((t) => [t.id, t]));
    const routines = new Map((local.routines || []).map((x) => [x.id, x]));
    const out = [];
    for (const t of list) {
      const known = mine.get(t.id);
      if (side.both) {
        if (t.updatedBy !== side.pup || t.updatedAt < side.since) { out.push(t); continue; }
        // What they lead is theirs to set and change; who it's for never changes.
        const who = doerOf(local, known || t);
        if (who !== side.pup) { out.push({ ...t, ...(who ? { assignee: who } : {}) }); continue; }
      } else if (t.updatedBy !== side.pup || (t.createdAt || 0) < side.since) { out.push(t); continue; }
      if (known) continue; // keep this phone's version
      if (t.routineId) {
        const rt = routines.get(t.routineId), step = rt && rt.steps.find((s) => s.id === t2s(t));
        if (step && doerOf(local, rt) === side.pup && t.id.startsWith(`t-rt-${rt.id.slice(3)}-`)) out.push({ ...t, points: Math.min(t.points, step.points), proof: step.proof ? { ...step.proof } : null });
        continue;
      }
      const sib = local.tasks.find((x) => x.seriesId === t.seriesId && !x.routineId && doerOf(local, x) === side.pup);
      if (sib) {
        const copy = { ...t, points: Math.min(t.points, sib.points), proof: sib.proof ? { ...sib.proof } : null, title: sib.title };
        if (sib.route) copy.route = normalizeRoute(sib.route); else delete copy.route; // 2.19.0: the route is the owner's
        if (sib.steps) copy.steps = normalizeStepGoal(sib.steps); else delete copy.steps; // 2.20.0: so is a step goal
        out.push(copy);
      }
    }
    return out;
  }

  /**
   * The owner's phone doesn't take points the pup's phone says it gave itself (2.10.2). An honest app never makes
   * these, so normal syncing is unchanged; it stops a tampered phone or file from adding points:
   * - a bonus ("adjust" with points) by the pup, unless it's one the app makes on the pup's phone: a routine streak
   *   bonus (for a routine that exists, at most its bonus at that length) or a refund of a charge that exists;
   * - a "forgive" by the pup (only the owner forgives a missed task);
   * - a completion of a task this phone doesn't have, and more points on a completion than the task is worth.
   * Entries dated before the pairing are the pup's own past and are taken as they are.
   */
  function trustedFromPartner(local, remote, tasks) {
    const side = pupSide(local), list = remote.ledger || [];
    if (!side) return list;
    const pup = side.pup, all = new Map(local.ledger.concat(list).map((e) => [e.id, e]));
    const routines = new Map((local.routines || []).concat(remote.routines || []).map((x) => [x.id.slice(3), x]));
    const taskById = new Map((tasks || local.tasks).map((t) => [t.id, t]));
    const walks = (local.walks || []).concat(remote.walks || []).filter((w) => w && !w.deleted && w.by === pup);
    const ok = (e) => {
      if (e.by !== pup || e.at < side.since) return true;
      if (side.both && forOf(e) !== pup) return true; // what they lead: they tick off, forgive and reward as an owner does
      if (e.type === "forgive") return false;
      // A completion is worth what the task is worth here, and only for a task this phone knows, ticked once it was
      // open (2.16.0: not before its "can't be done before").
      if (e.type === "complete") {
        const t = taskById.get(e.taskId);
        const nb = t && t.notBefore ? toMillis(t.notBefore) : 0;
        if (t && doerOf(local, t) !== pup) return false; // points for a task that isn't theirs
        // A route task (2.19.0) counts from the pup's own phone only with a walk that's enough by the task's rule.
        if (t && (t.route || t.steps) && !walks.some((w) => w.taskId === t.id && walkCounts(t, w))) return false;
        return !!t && !(Number.isFinite(nb) && e.at < nb);
      }
      if (e.type !== "adjust" || !(e.points > 0)) return true;
      let m = /^l-rb-(.+)-\d{8}-(\d+)$/.exec(e.id);
      if (m) {
        const times = (STREAK_BONUS.find(([d]) => String(d) === m[2]) || [])[1];
        return !!times && routines.has(m[1]) && doerOf(local, routines.get(m[1])) === pup && e.points <= LIMITS.praiseMax * times;
      }
      m = /^l-(qr|rqr|tkr)-(.+)$/.exec(e.id);
      if (m) {
        const charge = all.get({ qr: "l-q-", rqr: "l-rq-", tkr: "l-tk-" }[m[1]] + m[2]);
        return !!charge && Math.abs(charge.points) === e.points;
      }
      return false;
    };
    return list.filter(ok).map((e) => {
      // Even one dated before the pairing (a clock can be set back): never worth more than the task.
      const t = e.type === "complete" && e.by === pup && (!side.both || (e.at >= side.since && forOf(e) === pup)) ? taskById.get(e.taskId) : null;
      return t && e.points > t.points ? { ...e, points: Math.max(0, t.points) } : e;
    });
  }

  /**
   * A request answered on one phone and withdrawn on the other (offline): the answer stands (2.10.2), so a reward
   * can't be approved, enjoyed, and then withdrawn on a phone that hadn't synced to get its points back.
   */
  function mergeRequest(a, b) {
    const answered = (x) => x.status === "approved" || x.status === "declined";
    const w = a.status === "withdrawn" && answered(b) ? b : b.status === "withdrawn" && answered(a) ? a : newer(a, b);
    // Which task it's about never changes (2.18.6); an older app answering it drops those fields, so keep them.
    // (2.20.7 and older keep taskId but drop "minutes", so the fuller copy's fields are put back.)
    const about = [a, b].filter((x) => (x.taskId || x.routineId) && x.change).sort((x, y) => (y.minutes ? 1 : 0) - (x.minutes ? 1 : 0))[0] || null;
    const out = about ? { ...w, ...requestAbout(about) } : w;
    // A route sent with it never changes either (2.19.1); an older app's copy has none.
    const route = a.route || b.route;
    return route && !out.route ? { ...out, route } : out;
  }

  /** A ticket only changes in its holder's hands (2.14): a change made by anyone else never wins. Its facts never change. */
  function mergeTicket(a, b) {
    const ok = (x) => x.updatedBy === x.holder;
    const w = ok(a) !== ok(b) ? (ok(a) ? a : b) : newer(a, b);
    const first = a.at <= b.at ? a : b;
    return { ...w, kind: first.kind, holder: first.holder, giver: first.giver, cost: first.cost, title: first.title, emoji: first.emoji, rewardId: first.rewardId, requestId: first.requestId, at: first.at, expiresAt: first.expiresAt };
  }

  function newer(a, b) {
    if (!a) return b; if (!b) return a;
    if (a.updatedAt !== b.updatedAt) return a.updatedAt > b.updatedAt ? a : b;
    return String(a.updatedBy) >= String(b.updatedBy) ? a : b; // deterministic tie-break
  }

  /**
   * The newer of two copies, keeping who it's for (2.24.0: `assignee` or `for`): an older app's copy doesn't have it. Two
   * phones that settled the same untouched item differently end up with the same answer.
   */
  function newerFor(key) {
    return (a, b) => {
      const w = newer(a, b), o = w === a ? b : a;
      if (!o[key] || o[key] === w[key]) return w;
      if (!w[key]) return { ...w, [key]: o[key] };
      return a.updatedAt === b.updatedAt && a.updatedBy === b.updatedBy ? { ...w, [key]: w[key] < o[key] ? w[key] : o[key] } : w;
    };
  }

  function mergeById(a, b, pick) {
    const map = new Map();
    for (const x of a) map.set(x.id, x);
    for (const x of b) map.set(x.id, map.has(x.id) ? pick(map.get(x.id), x) : x);
    return Array.from(map.values());
  }

  /**
   * Merge a partner's shared data into ours. Deterministic and commutative, so both devices
   * converge on the same result: tasks/rewards are last-writer-wins per record (deletions are
   * tombstones), the ledger and activity log are append-only unions.
   */
  function mergeShared(local, remote) {
    const byCreation = (x, y) => ((x.createdAt || x.updatedAt || 0) - (y.createdAt || y.updatedAt || 0)) || (x.id < y.id ? -1 : x.id > y.id ? 1 : 0);
    const tasks = mergeById(local.tasks, trustedTasksFromPartner(local, remote), newerFor("assignee")).sort(byCreation);
    // If both partners completed the same routine occurrence offline, each created the same
    // "next" occurrence with a different id. Keep the lowest id and tombstone the rest.
    const bySlot = new Set();
    const live = tasks.map((t, i) => [t, i]).filter(([t]) => !t.deleted).sort(([x], [y]) => (x.id < y.id ? -1 : 1));
    for (const [t, i] of live) {
      const key = `${t.seriesId}|${t.due}`;
      if (bySlot.has(key)) tasks[i] = { ...t, deleted: true };
      else bySlot.add(key);
    }
    const rewards = mergeById(local.rewards, remote.rewards, newerFor("for")).sort(byCreation);
    const ledger = sortLedger(mergeById(local.ledger, trustedFromPartner(local, remote, tasks), (x) => x));
    const activity = mergeById(local.activity, remote.activity, (x) => x).sort((x, y) => (x.at - y.at) || (x.id < y.id ? -1 : 1)).slice(-LIMITS.activity);
    const members = { ...(local.members || {}) };
    for (const [id, m] of Object.entries(remote.members || {})) {
      if (!members[id] || (m.updatedAt || 0) > (members[id].updatedAt || 0)) members[id] = m;
    }
    const checkins = trimNewest(mergeById(local.checkins || [], remote.checkins || [], newer), LIMITS.checkins);
    const notes = trimNewest(mergeById(local.notes || [], remote.notes || [], newer), LIMITS.notes);
    const agreements = mergeById(local.agreements || [], remote.agreements || [], mergeAgreement).sort(byCreation);
    const consequences = trimNewest(mergeById(local.consequences || [], remote.consequences || [], newer), LIMITS.consequences);
    const requests = capRouteRequests(trimNewest(mergeById(local.requests || [], remote.requests || [], mergeRequest), LIMITS.requests));
    const submissions = trimNewest(mergeById(local.submissions || [], remote.submissions || [], newer), LIMITS.submissions);
    const routines = mergeById(local.routines || [], remote.routines || [], newerFor("for")).sort(byCreation);
    const goals = mergeById(local.goals || [], remote.goals || [], newerFor("for")).sort(byCreation);
    const letters = trimNewest(mergeById(local.letters || [], remote.letters || [], newer), LIMITS.letters);
    const tickets = trimNewest(mergeById(local.tickets || [], remote.tickets || [], mergeTicket), LIMITS.tickets);
    // Messages on tasks (2.18.3): each is its writer's alone. Only the partner's own come in (none written in our
    // name), and ours never change because of what arrives. An older partner sends none: ours stay.
    const me = local.deviceId, partner = local.partner ? local.partner.deviceId : "";
    const theirTaskNotes = (remote.taskNotes || []).filter((n) => partner && n.by === partner && n.by !== me);
    const taskNotes = trimNewest(mergeById(local.taskNotes || [], theirTaskNotes, (l, r) => (l.by === me ? l : r.by !== l.by ? l : newer(l, r))), LIMITS.taskNotes);
    // Walks (2.19.0): each is its walker's alone; only the partner's own come in, and ours never change from outside.
    const theirWalks = (remote.walks || []).filter((w) => partner && w.by === partner && w.by !== me);
    const walks = trimNewest(mergeById(local.walks || [], theirWalks, (l, r) => (l.by === me ? l : r.by !== l.by ? l : newer(l, r))), LIMITS.walks);
    const reviewPlan = newer(local.reviewPlan || defaultReviewPlan(), remote.reviewPlan || defaultReviewPlan());
    return { tasks, rewards, ledger, activity, members, checkins, notes, agreements, consequences, requests, submissions, routines, goals, letters, tickets, taskNotes, walks, reviewPlan, rules: remote.rules || 0, ...mergeChatData(local, remote) };
  }

  /** Validate a partner's sync payload before merging. */
  function validateSyncPayload(p) {
    if (isObj(p) && OLD_SYNC_FORMATS.includes(p.format)) return { ok: false, errors: ["Your partner's Pup Tracker is an older version. Update both phones to the same version."] };
    const fm = isObj(p) && typeof p.format === "string" && /^pup-tracker-sync-v(\d{1,4})$/.exec(p.format);
    if (fm && Number(fm[1]) > Number(SYNC_FORMAT.slice(SYNC_FORMAT.lastIndexOf("v") + 1))) return { ok: false, errors: ["Your partner's Pup Tracker is a newer version. Update this phone to the same version."] };
    if (!isObj(p) || p.format !== SYNC_FORMAT || p.schemaVersion !== SCHEMA_VERSION || typeof p.from !== "string" || !ID_RE.test(p.from)) {
      return { ok: false, errors: ["Not a Pup Tracker sync message."] };
    }
    // Agreements of kinds newer than 2.10 come apart (agreementsMore); kinds this version doesn't know are left out.
    const more = Array.isArray(p.data && p.data.agreementsMore) ? p.data.agreementsMore.filter((a) => isObj(a) && AGREEMENT_KINDS.includes(a.kind)) : [];
    const agreements = Array.isArray(p.data && p.data.agreements) ? p.data.agreements.concat(more) : p.data && p.data.agreements;
    const v = validateData({ ...p.data, agreements, agreementsMore: undefined, settings: undefined, profile: undefined });
    if (!v.ok) return v;
    return { ok: true, errors: [], from: p.from, data: { ...v.data, members: cleanMembers(p.data.members, p.from) || {}, rules: p.data.rules >= SWITCH_RULES ? SWITCH_RULES : 0 } };
  }

  function applyMerge(state, merged, now) {
    state.tasks = merged.tasks.map((t) => ({ ...t }));
    state.rewards = merged.rewards.map((r) => ({ ...r }));
    state.ledger = merged.ledger.map((e) => ({ ...e }));
    state.activity = merged.activity.map((a) => ({ ...a }));
    state.checkins = (merged.checkins || []).map((c) => ({ ...c, needs: c.needs.slice() }));
    state.notes = (merged.notes || []).map((n) => ({ ...n }));
    // This phone is the authority for its own person: their agreement decisions and the limits
    // and care needs they set can't be changed by data arriving from the partner.
    const mine = new Map((state.agreements || []).map((a) => [a.id, a]));
    state.agreements = (merged.agreements || []).map((a) => {
      const local = mine.get(a.id);
      let out = { ...a, consents: { ...a.consents } };
      if (local && !SHARED_KINDS.includes(local.kind) && local.createdBy === state.deviceId) out = { ...local, consents: { ...a.consents }, ...(a.reviews ? { reviews: { ...a.reviews } } : {}) };
      if (out.reviews) out.reviews = { ...out.reviews };
      if (local && local.consents && local.consents[state.deviceId]) out.consents[state.deviceId] = { ...local.consents[state.deviceId] };
      return out;
    });
    state.consequences = (merged.consequences || []).map((q) => ({ ...q }));
    state.requests = (merged.requests || []).map((q) => ({ ...q }));
    // An older partner doesn't send tickets: keep ours.
    if (merged.tickets) state.tickets = merged.tickets.map((t) => ({ ...t }));
    if (merged.taskNotes) state.taskNotes = merged.taskNotes.map((n) => ({ ...n }));
    if (merged.walks) state.walks = merged.walks.map((w) => ({ ...w }));
    state.submissions = (merged.submissions || []).map((x) => ({ ...x, photos: x.photos.slice() }));
    state.routines = (merged.routines || []).map((r) => ({ ...r, days: r.days.slice(), steps: r.steps.map((x) => ({ ...x, proof: x.proof ? { ...x.proof } : null })) }));
    state.goals = (merged.goals || []).map((g) => ({ ...g, stages: g.stages.map((x) => ({ ...x })) }));
    state.letters = (merged.letters || []).map((l) => ({ ...l }));
    state.reactions = (merged.reactions || []).map((r) => ({ ...r }));
    state.chatStates = (merged.chatStates || []).map((r) => ({ ...r }));
    state.chats = (merged.chats || []).map((g) => ({ ...g, members: g.members.map((m) => ({ ...m })) }));
    state.reviewPlan = { ...(merged.reviewPlan || defaultReviewPlan()) };
    assignLedgerOwners(state);
    // If one phone accepted while the other let it go, make sure the points come back.
    reconcileConsequencePoints(state);
    settleTickets(state, now);
    state.members = { ...merged.members };
    // Our own profile is authoritative for our own member record.
    touchMember(state, Math.max(now, (state.members[state.deviceId] && state.members[state.deviceId].updatedAt) || 0));
    settleRoles(state, now);
    settleDoers(state);
    if (merged.rules && state.partner && !state.partner.rulesAt) state.partner.rulesAt = now;
    // Notes removed here, or older than "Keep for", come back with every partner sync: take them out again right away,
    // so they're never mistaken for new ones (2.7.1: the "clicked you" message came back each time the app opened).
    pruneNotes(state, now);
    return state;
  }

  /** Apply actions queued by Android notification buttons while the app was closed. */
  function applyNativeActions(state, actions, ctx) {
    let applied = 0;
    for (const a of Array.isArray(actions) ? actions : []) {
      if (!isObj(a) || typeof a.taskId !== "string") continue;
      if (a.type === "complete") {
        const at = Number.isFinite(a.at) ? a.at : ctx.now;
        if (completeTask(state, a.taskId, { now: at, by: ctx.by }).ok) applied++;
      }
    }
    return applied;
  }

  return {
    SCHEMA_VERSION, BACKUP_FORMAT, LEGACY_BACKUP_FORMAT, SYNC_FORMAT, LIMITS,
    REPEAT_FREQS, ROLES, SOUNDS, PRIVACY, THEMES, COLLARS, AVATARS, OWNER_AVATARS, ALL_AVATARS, AVATAR_FRAMES, AVATAR_BADGES, LEAD_TIMES, ACTIVITY_KEEP, activityCutoff, recentActivity, pruneActivity, recentCheckins, pruneCheckins, doneLocked, tickLocks, editLock,
    savedTickets, giftTicket, useTicket, returnTicket, settleTickets, useByFrom, TICKET_STATUS,
    taskMessages, myTaskMessage, setTaskMessage,
    validPhoto, avatarLook,
    CHECKIN_COLORS, NEEDS, NOTE_EMOJI, AGREEMENT_KINDS, SHARED_KINDS, CONSEQUENCE_STATUS, ROLE_NAMES, REQUEST_KINDS, REQUEST_STATUS,
    roles, roleOf, roleLock, settleRoles, roleChangeBlocked, forgetPartner, earnerFor, pointsPerson, canManage, forOf,
    SWITCH_SINCE, otherOf, doerOf, leadOf, canLead, rewardFor, canEditReward, settleDoers, switchReady,
    PROOF_KEEP_MS, needsProof, normalizeProof, proofLabel, proofReviewer, canReviewProof, latestSubmission, pendingSubmission, handedInOnTime,
    canHandIn, canSkipProof, submitProof, reviewProof, withdrawProof, proofToReview, proofKeepIds, proofKeepIdsAll, proofMediaIds, settleHandIns,
    COUNTDOWN, MISS_GRACE_MS, missedAgreement, agreedSince, missTarget, processMissed, canForgive, forgiveMiss,
    canDeduct, deductPoints, canClick, canSelfClick, selfClick, selfClickAgreement, alertsFor, sendRequest, answerRequest, withdrawRequest, requestLabel, pendingTaskRequest, openCopyOf, TASK_CHANGES, pauseTask, pauseRoutineStep, TASK_PAUSE_MAX_DAYS,
    pauseRoutine, delayTask, delayRoutine, delayedDue, durationLabel, pendingRoutineRequest, askHold, MISSED_SHOW_MS, ASK_GRACE_MS,
    ROUTE_CORRIDORS, WALK, makeRoute, normalizeRoute, parseGpx, analyzeWalk, walkPowerWarnings, cleanFixes, trackLength, walkCounts, saveWalk, walkById, geoDist, projector, simplifyPath, fitPath, compass, toE5, cleanSavedRoutes, routeRequestText, STEPS, normalizeStepGoal, saveStepCount, walkSteps,
    routeLine, lineAt, lineBearing, routeTurns, turnWords, nextTurn, viewSpot, walkCourse, walkHeading, signDist, wrapDeg,
    newId, parseLocal, parseDateKey, toDate, toMillis, formatLocal, dateKey, parseHHMM, weekday,
    stepsShouldPause, stepsPausedSince, stepsGoOnError, defaultRepeat, normalizeRepeat, nextDue, repeatLabel, opensAt, seriesOpensAt, routineStartFrom, alignToRepeat, dueSetAt, setOutLate,
    createState, defaultSettings, defaultProfile, touchMember,
    foldLedger, isDone, visibleTasks,
    validateTaskInput, addTask, updateTask, deleteTask, completeTask, reopenTask,
    validateRewardInput, saveReward, deleteReward, redeemReward,
    computeReminders, activeNoticeIds, applyQuietHours, describeLead, checkinReminderId,
    validateCheckinInput, addCheckin, deleteCheckin, hasCheckinOn, latestCheckin, checkinHistory, partnerAlert,
    cleanFile, fileLabel, partnerTakesMedia, setTakeMedia, takesMediaFrom, chatFileIds, FILE_KINDS,
    sendNote, deleteNote, visibleNotes, hideNote, pruneNotes, isPlainClick,
    REACTIONS, parseChat, chatKeyOf, chatHome, chatItems, chatMessages, chatList, unreadCount, mySeen, seenBy, groupPeople,
    sendChatMessage, reactTo, unsendMessage, markChatSeen, createGroup, editGroup, endGroup, answerGroup, relayGroups,
    packBoard, setPackBoard, answerPackBoard, packStats, weekStart,
    canGiveConsequence, giveConsequence, respondConsequence, deleteConsequence,
    validateAgreementInput, saveAgreement, respondAgreement, deleteAgreement, agreementStatus, canEditAgreement, consentMembers,
    dailyCounts, streaks, summary, badges, taskSide, todayCounts, attention,
    validateData, migrateV1, parseBackup, serializeBackup, applyData, loadState, serializeState,
    nextStamp, BOOK_FORMAT, BOOK_BACKUP_FORMAT, MAX_PARTNERS, relKey, newBook, bookStates, serializeBook, loadBook, addRel, removeRel, shareProfile, serializeBookBackup,
    syncPayload, mergeShared, validateSyncPayload, applyMerge, applyNativeActions,
    yellowBoard, decideYellow, canDecideYellow, yellowStatus, locationAgreement, sharesLocation, setShareLocation, NEWER_KINDS,
    STREAK_BONUS, validateRoutineInput, saveRoutine, deleteRoutine, findRoutine, syncRoutineTasks, routineStreak, processRoutines, routineBoard, routinePerson, daysOff,
    REVIEW_MONTHS, defaultReviewPlan, setReviewPlan, lastReviewed, agreementsToReview, nextReviewAt, keepAgreement,
    validateGoalInput, saveGoal, deleteGoal, findGoal, goalFinished, canMarkGoal, markStage, undoStage,
    validateLetterInput, saveLetter, findLetter, letterReady, openLetter, deleteLetter
  };
});
