// Unit tests for app/src/main/assets/js/core.js — run with `npm test` (Node 18+, no dependencies).
// Time zone is pinned so DST cases are deterministic.
process.env.TZ = "America/New_York";

const test = require("node:test");
const assert = require("node:assert/strict");
const C = require("../app/src/main/assets/js/core.js");

const DEV = "d-test";
const at = (s) => C.toMillis(s);
const ctx = (now) => ({ now: typeof now === "string" ? at(now) : now, by: DEV });

function emptyState(now = at("2026-03-01T09:00")) {
  return C.createState({ now, deviceId: DEV, empty: true });
}
function addT(state, fields, now = "2026-03-01T09:00") {
  const r = C.addTask(state, { title: "Walk", due: "2026-03-02T08:00", points: 10, note: "", repeat: "none", ...fields }, ctx(now));
  assert.ok(r.ok, JSON.stringify(r.errors));
  return r.task;
}

test("time zone is pinned for DST tests", () => {
  // 2026-03-08 is the US spring-forward date: offset changes from -300 to -240.
  assert.equal(new Date(2026, 2, 7, 12).getTimezoneOffset(), 300);
  assert.equal(new Date(2026, 2, 9, 12).getTimezoneOffset(), 240);
});

// ------------------------------------------------------------------ dates

test("parseLocal rejects malformed and impossible dates", () => {
  assert.deepEqual(C.parseLocal("2026-12-04T08:05"), { y: 2026, m: 12, d: 4, h: 8, mi: 5 });
  for (const bad of ["", null, undefined, 5, "2026-02-30T08:00", "2026-13-01T08:00", "2026-1-01T08:00", "2026-01-01T24:00", "2026-01-01 08:00", "2026-01-01T08:00:00", "abc"]) {
    assert.equal(C.parseLocal(bad), null, String(bad));
  }
  assert.ok(C.parseLocal("2028-02-29T00:00"), "leap day is valid");
  assert.equal(C.parseLocal("2027-02-29T00:00"), null, "not a leap year");
});

// ------------------------------------------------------------------ task CRUD & validation

test("validateTaskInput trims, clamps and rejects", () => {
  const ok = C.validateTaskInput({ title: "  Laundry  ", due: "2026-03-02T08:00", points: 250, note: "x", repeat: "daily" });
  assert.ok(ok.ok);
  assert.equal(ok.value.title, "Laundry");
  assert.equal(ok.value.points, 100, "points clamped to max");
  assert.equal(C.validateTaskInput({ title: "a", due: "2026-03-02T08:00", points: -5 }).value.points, 0);
  const blank = C.validateTaskInput({ title: "   ", due: "2026-03-02T08:00", points: 1 });
  assert.equal(blank.ok, false);
  assert.equal(blank.errors[0].field, "title");
  assert.equal(C.validateTaskInput({ title: "x", due: "not a date", points: 1 }).ok, false);
  assert.equal(C.validateTaskInput({ title: "x".repeat(200), due: "2026-03-02T08:00" }).value.title.length, 70);
  assert.equal(C.validateTaskInput({ title: "a\u0000b", due: "2026-03-02T08:00" }).value.title, "ab", "control chars stripped");
});

test("HTML-like text is stored verbatim (escaping happens at render time)", () => {
  const s = emptyState();
  const t = addT(s, { title: "<img src=x onerror=alert(1)>", note: "<b>hi</b>" });
  assert.equal(t.title, "<img src=x onerror=alert(1)>");
});

test("add, edit and delete tasks", () => {
  const s = emptyState();
  const t = addT(s, {});
  assert.match(t.id, /^t-/);
  const u = C.updateTask(s, t.id, { title: "Walk the dog", due: "2026-03-03T09:30", points: 5, repeat: "none" }, ctx("2026-03-01T10:00"));
  assert.ok(u.ok);
  assert.equal(s.tasks[0].title, "Walk the dog");
  assert.equal(s.tasks[0].due, "2026-03-03T09:30");
  assert.ok(C.deleteTask(s, t.id, ctx("2026-03-01T11:00")).ok);
  assert.equal(s.tasks[0].deleted, true, "deletion is a tombstone");
  assert.equal(C.visibleTasks(s).open.length, 0);
  assert.equal(C.deleteTask(s, t.id, ctx("2026-03-01T11:00")).ok, false, "cannot delete twice");
});

test("ids do not collide even when created in the same millisecond", () => {
  const ids = new Set();
  for (let i = 0; i < 5000; i++) ids.add(C.newId("t"));
  assert.equal(ids.size, 5000);
});

test("tasks sort chronologically; invalid dates sort last without crashing", () => {
  const s = emptyState();
  addT(s, { title: "B", due: "2026-03-05T08:00" });
  addT(s, { title: "A", due: "2026-03-04T08:00" });
  s.tasks.push({ ...s.tasks[0], id: "t-bad", title: "Broken", due: "garbage" });
  assert.deepEqual(C.visibleTasks(s).open.map((t) => t.title), ["A", "B", "Broken"]);
  assert.doesNotThrow(() => C.computeReminders(s, at("2026-03-01T09:00")));
});

// ------------------------------------------------------------------ points ledger

test("completing awards points once; reopening removes them once", () => {
  const s = emptyState();
  const t = addT(s, { points: 10 });
  assert.ok(C.completeTask(s, t.id, ctx("2026-03-01T10:00")).ok);
  assert.equal(C.completeTask(s, t.id, ctx("2026-03-01T10:00")).reason, "already-done", "double completion is refused");
  assert.equal(C.foldLedger(s.ledger).balance, 10);
  assert.ok(C.reopenTask(s, t.id, ctx("2026-03-01T10:01")).ok);
  assert.equal(C.reopenTask(s, t.id, ctx("2026-03-01T10:01")).ok, false, "double reopen is refused");
  assert.equal(C.foldLedger(s.ledger).balance, 0);
});

test("rapid toggling keeps a consistent balance", () => {
  const s = emptyState();
  const t = addT(s, { points: 7 });
  let now = at("2026-03-01T10:00");
  for (let i = 0; i < 25; i++) {
    C.completeTask(s, t.id, ctx(now)); C.completeTask(s, t.id, ctx(now));
    C.reopenTask(s, t.id, ctx(now)); now += 1;
  }
  C.completeTask(s, t.id, ctx(now));
  assert.equal(C.foldLedger(s.ledger).balance, 7);
  assert.equal(C.isDone(s, t.id), true);
});

test("editing points after completion does not rewrite history", () => {
  const s = emptyState();
  const t = addT(s, { points: 10 });
  C.completeTask(s, t.id, ctx("2026-03-01T10:00"));
  C.updateTask(s, t.id, { title: "Walk", due: t.due, points: 50, repeat: "none" }, ctx("2026-03-01T10:05"));
  assert.equal(C.foldLedger(s.ledger).balance, 10);
  C.reopenTask(s, t.id, ctx("2026-03-01T10:06"));
  assert.equal(C.foldLedger(s.ledger).balance, 0, "reopen removes what was actually awarded");
});

test("deleting a completed task keeps earned points", () => {
  const s = emptyState();
  const t = addT(s, { points: 15 });
  C.completeTask(s, t.id, ctx("2026-03-01T10:00"));
  C.deleteTask(s, t.id, ctx("2026-03-01T11:00"));
  assert.equal(C.foldLedger(s.ledger).balance, 15);
});

test("rewards: create, redeem with enough points, refuse when short", () => {
  const s = emptyState();
  const r = C.saveReward(s, null, { title: "Movie night", emoji: "🎬", cost: 20, description: "" }, ctx("2026-03-01T09:00"));
  assert.ok(r.ok);
  const t = addT(s, { points: 15 });
  C.completeTask(s, t.id, ctx("2026-03-01T10:00"));
  const short = C.redeemReward(s, r.reward.id, ctx("2026-03-01T10:01"));
  assert.equal(short.reason, "insufficient");
  assert.equal(short.needed, 5);
  const t2 = addT(s, { points: 10 });
  C.completeTask(s, t2.id, ctx("2026-03-01T10:02"));
  assert.ok(C.redeemReward(s, r.reward.id, ctx("2026-03-01T10:03")).ok);
  const f = C.foldLedger(s.ledger);
  assert.equal(f.balance, 5);
  assert.equal(f.spent, 20);
  assert.equal(f.earned, 25);
  assert.equal(C.validateRewardInput({ title: "x", cost: 0 }, { strict: true }).ok, false);
});

// ------------------------------------------------------------------ recurrence

test("daily task: next occurrence is one day later and incomplete", () => {
  const s = emptyState();
  const t = addT(s, { repeat: "daily", due: "2026-03-02T08:00" });
  const r = C.completeTask(s, t.id, ctx("2026-03-02T07:30"));
  assert.equal(r.next.due, "2026-03-03T08:00");
  assert.equal(C.isDone(s, r.next.id), false);
  assert.equal(C.isDone(s, t.id), true, "completed occurrence remains as history");
  assert.equal(s.tasks.filter((x) => !x.deleted).length, 2);
});

test("weekly task: next occurrence is seven days later", () => {
  const s = emptyState();
  const t = addT(s, { repeat: "weekly", due: "2026-03-02T08:00" });
  assert.equal(C.completeTask(s, t.id, ctx("2026-03-02T09:00")).next.due, "2026-03-09T08:00");
});

test("completing late skips missed slots instead of piling them up", () => {
  const s = emptyState();
  const t = addT(s, { repeat: "daily", due: "2026-03-02T08:00" });
  const r = C.completeTask(s, t.id, ctx("2026-03-05T10:00"));
  assert.equal(r.next.due, "2026-03-06T08:00");
});

test("reopen then complete again never creates a duplicate next occurrence", () => {
  const s = emptyState();
  const t = addT(s, { repeat: "daily", due: "2026-03-02T08:00" });
  C.completeTask(s, t.id, ctx("2026-03-02T07:00"));
  C.reopenTask(s, t.id, ctx("2026-03-02T07:01"));
  const again = C.completeTask(s, t.id, ctx("2026-03-02T07:02"));
  assert.equal(again.next, null);
  assert.equal(s.tasks.filter((x) => x.due === "2026-03-03T08:00").length, 1);
});

test("month end, leap year and year end", () => {
  const mk = (due, repeat) => ({ due, repeat: C.normalizeRepeat(repeat, due) });
  assert.equal(C.nextDue(mk("2026-01-31T08:00", "daily"), 0), "2026-02-01T08:00");
  assert.equal(C.nextDue(mk("2026-12-31T23:30", "daily"), 0), "2027-01-01T23:30");
  assert.equal(C.nextDue(mk("2026-12-28T08:00", "weekly"), 0), "2027-01-04T08:00");
  // Monthly on the 31st clamps to short months and returns to the 31st afterwards.
  const m = mk("2028-01-31T08:00", "monthly");
  const feb = C.nextDue(m, 0);
  assert.equal(feb, "2028-02-29T08:00");
  assert.equal(C.nextDue({ ...m, due: feb }, 0), "2028-03-31T08:00");
});

test("DST spring-forward and fall-back keep the wall-clock time", () => {
  const spring = { due: "2026-03-07T08:00", repeat: C.normalizeRepeat("daily", "2026-03-07T08:00") };
  const n1 = C.nextDue(spring, 0);
  assert.equal(n1, "2026-03-08T08:00");
  assert.equal(C.toDate(n1).getHours(), 8);
  assert.equal(C.toMillis(n1) - C.toMillis(spring.due), 23 * 3600000, "23-hour day");
  const fall = { due: "2026-10-31T21:00", repeat: C.normalizeRepeat("daily", "2026-10-31T21:00") };
  assert.equal(C.nextDue(fall, 0), "2026-11-01T21:00");
  // A routine set inside the DST gap keeps its original wall time on later days.
  const gap = { due: "2026-03-08T02:30", repeat: C.normalizeRepeat("daily", "2026-03-08T02:30") };
  assert.equal(C.nextDue(gap, 0), "2026-03-09T02:30");
});

test("weekdays, custom intervals, selected weekdays and end dates", () => {
  const fri = "2026-03-06T08:00"; // Friday
  assert.equal(C.nextDue({ due: fri, repeat: C.normalizeRepeat("weekdays", fri) }, 0), "2026-03-09T08:00");
  const every3 = C.normalizeRepeat({ freq: "daily", interval: 3 }, fri);
  assert.equal(C.nextDue({ due: fri, repeat: every3 }, 0), "2026-03-09T08:00");
  const monWed = C.normalizeRepeat({ freq: "weekly", days: [1, 3] }, "2026-03-02T08:00"); // Monday
  assert.equal(C.nextDue({ due: "2026-03-02T08:00", repeat: monWed }, 0), "2026-03-04T08:00");
  assert.equal(C.nextDue({ due: "2026-03-04T08:00", repeat: monWed }, 0), "2026-03-09T08:00");
  const biweekly = C.normalizeRepeat({ freq: "weekly", interval: 2 }, "2026-03-02T08:00");
  assert.equal(C.nextDue({ due: "2026-03-02T08:00", repeat: biweekly }, 0), "2026-03-16T08:00");
  const ending = C.normalizeRepeat({ freq: "daily", until: "2026-03-03" }, "2026-03-02T08:00");
  assert.equal(C.nextDue({ due: "2026-03-02T08:00", repeat: ending }, 0), "2026-03-03T08:00");
  assert.equal(C.nextDue({ due: "2026-03-03T08:00", repeat: ending }, 0), null, "series ends");
  assert.equal(C.normalizeRepeat({ freq: "daily", interval: 0 }, fri), null);
  assert.equal(C.normalizeRepeat({ freq: "hourly" }, fri), null);
  assert.equal(C.repeatLabel(monWed), "Weekly · Mon, Wed");
});

// ------------------------------------------------------------------ reminders

test("reminders honour lead time, completion, deletion and pause", () => {
  const s = emptyState();
  s.settings.leadMinutes = 30; s.settings.countdown = false;
  const a = addT(s, { title: "A", due: "2026-03-02T08:00" });
  const b = addT(s, { title: "B", due: "2026-03-02T09:00" });
  const now = at("2026-03-01T12:00");
  let r = C.computeReminders(s, now);
  assert.deepEqual(r.map((x) => x.id), [a.id, b.id]);
  assert.equal(r[0].at, at("2026-03-02T07:30"));
  C.completeTask(s, a.id, ctx(now));
  C.deleteTask(s, b.id, ctx(now));
  assert.equal(C.computeReminders(s, now).length, 0);
  addT(s, { title: "C", due: "2026-03-02T10:00" });
  s.settings.paused = true;
  assert.equal(C.computeReminders(s, now).length, 0, "paused participants get no reminders");
  s.settings.paused = false; s.settings.notifications = false;
  assert.equal(C.computeReminders(s, now).length, 0);
});

test("edited due time produces exactly one reminder at the new time", () => {
  const s = emptyState();
  s.settings.leadMinutes = 0; s.settings.countdown = false;
  const t = addT(s, { due: "2026-03-02T08:00" });
  C.updateTask(s, t.id, { title: "Walk", due: "2026-03-02T18:00", points: 10, repeat: "none" }, ctx("2026-03-01T10:00"));
  const r = C.computeReminders(s, at("2026-03-01T10:00"));
  assert.equal(r.length, 1);
  assert.equal(r[0].at, at("2026-03-02T18:00"));
});

test("lead time already passed falls back to the deadline; past tasks get nothing", () => {
  const s = emptyState();
  s.settings.leadMinutes = 60; s.settings.countdown = false;
  addT(s, { due: "2026-03-01T09:30" });
  addT(s, { due: "2026-03-01T08:00" });
  const r = C.computeReminders(s, at("2026-03-01T09:00"));
  assert.equal(r.length, 1);
  assert.equal(r[0].at, at("2026-03-01T09:30"));
});

test("quiet hours delay or move reminders, never fire inside them", () => {
  const quiet = { quietEnabled: true, quietStart: "22:00", quietEnd: "07:00", countdown: false };
  const now = at("2026-03-01T12:00");
  // Due during quiet hours, before they end: remind just before quiet hours start.
  const s = emptyState();
  Object.assign(s.settings, quiet, { leadMinutes: 0 });
  addT(s, { title: "Late", due: "2026-03-02T23:00" });
  assert.equal(C.computeReminders(s, now)[0].at, at("2026-03-02T21:59"));
  // 06:00 reminder for a 09:00 task falls in quiet hours: wait until they end.
  const s2 = emptyState();
  Object.assign(s2.settings, quiet, { leadMinutes: 180 });
  addT(s2, { title: "Morning", due: "2026-03-03T09:00" });
  assert.equal(C.computeReminders(s2, now)[0].at, at("2026-03-03T07:00"));
  // Quiet hours that do not cross midnight.
  const s3 = emptyState();
  Object.assign(s3.settings, { quietEnabled: true, quietStart: "13:00", quietEnd: "15:00", leadMinutes: 0, countdown: false });
  addT(s3, { due: "2026-03-02T16:00" });
  addT(s3, { due: "2026-03-02T14:00" });
  const r3 = C.computeReminders(s3, now).map((x) => x.at);
  assert.deepEqual(r3, [at("2026-03-02T12:59"), at("2026-03-02T16:00")]);
});

test("notification privacy: generic by default, detailed on request", () => {
  const s = emptyState();
  addT(s, { title: "Secret thing", due: "2026-03-02T08:00" });
  const now = at("2026-03-01T12:00");
  assert.ok(!JSON.stringify(C.computeReminders(s, now)).includes("Secret"));
  s.settings.notificationPrivacy = "detailed";
  assert.equal(C.computeReminders(s, now)[0].title, "Secret thing");
});

// ------------------------------------------------------------------ backup & migration

test("backup round-trip preserves tasks, points and settings", () => {
  const s = emptyState();
  const t = addT(s, { points: 12, repeat: { freq: "weekly", days: [1, 4] } });
  C.completeTask(s, t.id, ctx("2026-03-01T10:00"));
  s.settings.sound = "chime"; s.profile.name = "Biscuit";
  const text = JSON.stringify(C.serializeBackup(s, at("2026-03-01T11:00")));
  const parsed = C.parseBackup(text, ctx("2026-03-02T00:00"));
  assert.ok(parsed.ok, parsed.errors.join("; "));
  const s2 = C.applyData(emptyState(), parsed.data, at("2026-03-02T00:00"));
  assert.equal(C.foldLedger(s2.ledger).balance, 12);
  assert.equal(s2.settings.sound, "chime");
  assert.equal(s2.profile.name, "Biscuit");
  assert.deepEqual(s2.tasks, s.tasks);
  const again = C.serializeBackup(s2, at("2026-03-01T11:00"));
  assert.deepEqual(again.data.tasks, JSON.parse(text).data.tasks, "re-export is semantically identical");
});

test("malformed or invalid backups are rejected without partial changes", () => {
  const c = ctx("2026-03-01T09:00");
  assert.equal(C.parseBackup("{not json", c).ok, false);
  assert.equal(C.parseBackup(JSON.stringify({ format: "other" }), c).ok, false);
  const s = emptyState();
  const t = addT(s, {});
  const good = C.serializeBackup(s, 0);
  const mutate = (fn) => { const b = JSON.parse(JSON.stringify(good)); fn(b.data); return C.parseBackup(JSON.stringify(b), c); };
  assert.equal(mutate((d) => { d.tasks[0].due = "2026-02-31T08:00"; }).ok, false, "impossible date");
  assert.equal(mutate((d) => { d.tasks[0].points = 9999; }).ok, false, "points out of range");
  assert.equal(mutate((d) => { d.tasks[0].title = "x".repeat(500); }).ok, false, "title too long");
  assert.equal(mutate((d) => { d.tasks.push({ ...d.tasks[0] }); }).ok, false, "duplicate id");
  assert.equal(mutate((d) => { d.tasks[0].id = "../../evil"; }).ok, false, "bad id");
  assert.equal(mutate((d) => { d.settings.sound = "air-horn"; }).ok, false, "bad setting");
  assert.equal(mutate((d) => { d.ledger.push({ id: "l-1", type: "complete", taskId: t.id, points: -50, at: 1, by: "x" }); }).ok, false, "negative completion");
  assert.equal(mutate((d) => { d.tasks = "nope"; }).ok, false);
  const bad = mutate((d) => { d.tasks[0].repeat = { freq: "daily", interval: 1000 }; });
  assert.equal(bad.ok, false);
  assert.ok(bad.errors[0].includes("tasks[0]"), "errors point at the offending record");
});

test("v1 backups migrate, keeping the old point total", () => {
  const v1 = {
    format: "pup-tracker-backup-v1",
    tasks: [
      { id: 1733333333333, title: "Morning routine", due: "2026-12-04T08:00", points: 10, note: "", repeat: "daily", done: true },
      { id: 2, title: "Tidy", due: "2026-12-04T17:30", points: 15, note: "", repeat: "none", done: false }
    ],
    settings: { name: "Biscuit", clicker: false, notifications: true },
    earned: 35
  };
  const r = C.parseBackup(JSON.stringify(v1), ctx("2026-12-04T09:00"));
  assert.ok(r.ok, r.errors.join("; "));
  assert.equal(r.data.tasks.length, 2);
  assert.equal(r.data.tasks[0].repeat.freq, "daily");
  assert.equal(r.data.settings.sound, "off");
  assert.equal(r.data.profile.name, "Biscuit");
  assert.equal(C.foldLedger(r.data.ledger).balance, 35);
  assert.equal(C.parseBackup(JSON.stringify({ ...v1, tasks: [{ title: "", due: "x" }] }), ctx(0)).ok, false);
});

test("loadState: new install, v1 localStorage migration and corrupt data", () => {
  const c = ctx("2026-12-04T09:00");
  const fresh = C.loadState(null, null, c);
  assert.equal(fresh.source, "new");
  assert.equal(fresh.state.tasks.length, 3, "demo tasks");
  const v1 = C.loadState(null, { tasks: [{ id: 1, title: "Old", due: "2026-12-04T08:00", points: 5, done: false, repeat: "none" }], settings: {}, earned: 0 }, c);
  assert.equal(v1.source, "v1");
  assert.equal(v1.state.tasks[0].title, "Old");
  const saved = C.serializeState(v1.state);
  const reloaded = C.loadState(saved, null, c);
  assert.equal(reloaded.source, "v2");
  assert.equal(reloaded.state.deviceId, v1.state.deviceId);
  assert.equal(C.loadState("{broken", null, c).source, "corrupt");
});

// ------------------------------------------------------------------ progress & badges

test("summary, streaks and badges are derived from the ledger", () => {
  const s = emptyState();
  for (let d = 1; d <= 3; d++) {
    const t = addT(s, { due: `2026-03-0${d}T08:00`, points: 40 });
    C.completeTask(s, t.id, ctx(`2026-03-0${d}T09:00`));
  }
  const now = at("2026-03-03T20:00");
  const sum = C.summary(s, now);
  assert.equal(sum.completedTotal, 3);
  assert.equal(sum.streak.current, 3);
  assert.equal(sum.week.count, 3);
  assert.equal(sum.balance, 120);
  const earned = C.badges(s, now).filter((b) => b.earned).map((b) => b.id);
  assert.deepEqual(earned.sort(), ["first-paw", "three-day", "treat-jar"].sort());
  // Missing a day does not reset today's streak until the day is over.
  assert.equal(C.streaks(s, at("2026-03-04T10:00")).current, 3);
  assert.equal(C.streaks(s, at("2026-03-05T10:00")).current, 0);
  assert.equal(C.streaks(s, at("2026-03-05T10:00")).best, 3);
});

// ------------------------------------------------------------------ sync merge

function pair() {
  const a = C.createState({ now: at("2026-03-01T09:00"), deviceId: "d-a", empty: true });
  const b = C.createState({ now: at("2026-03-01T09:00"), deviceId: "d-b", empty: true });
  return { a, b };
}
function syncBoth(a, b, now) {
  const pa = C.validateSyncPayload(JSON.parse(JSON.stringify(C.syncPayload(a, now))));
  const pb = C.validateSyncPayload(JSON.parse(JSON.stringify(C.syncPayload(b, now))));
  assert.ok(pa.ok && pb.ok, JSON.stringify((pa.errors || []).concat(pb.errors || []).slice(0, 3)));
  C.applyMerge(a, C.mergeShared(a, pb.data), now);
  C.applyMerge(b, C.mergeShared(b, pa.data), now);
}

test("pairing two fresh installs does not duplicate the starter tasks and rewards", () => {
  const a = C.createState({ now: at("2026-03-01T09:00"), deviceId: "d-a" });
  const b = C.createState({ now: at("2026-03-03T18:00"), deviceId: "d-b" });
  C.completeTask(b, b.tasks.find(t => t.title === "Tidy your space").id, { now: at("2026-03-03T18:05"), by: "d-b" });
  syncBoth(a, b, at("2026-03-03T18:10"));
  for (const s of [a, b]) {
    const titles = s.tasks.filter(t => !t.deleted).map(t => t.title);
    assert.equal(new Set(titles).size, titles.length, "no duplicate starter tasks");
    assert.equal(s.rewards.filter(r => !r.deleted).length, 3, "no duplicate starter rewards");
    assert.equal(C.foldLedger(s.ledger).balance, 15);
  }
  assert.deepEqual(a.tasks, b.tasks);
});

test("sync merge converges and is last-writer-wins per task", () => {
  const { a, b } = pair();
  const t = C.addTask(a, { title: "Shared", due: "2026-03-02T08:00", points: 10 }, { now: at("2026-03-01T10:00"), by: "d-a" }).task;
  syncBoth(a, b, at("2026-03-01T10:01"));
  assert.equal(b.tasks.length, 1);
  C.updateTask(a, t.id, { title: "From A", due: t.due, points: 10 }, { now: at("2026-03-01T11:00"), by: "d-a" });
  C.updateTask(b, t.id, { title: "From B", due: t.due, points: 10 }, { now: at("2026-03-01T11:05"), by: "d-b" });
  syncBoth(a, b, at("2026-03-01T11:10"));
  assert.equal(a.tasks[0].title, "From B");
  assert.deepEqual(a.tasks, b.tasks);
  C.deleteTask(a, t.id, { now: at("2026-03-01T12:00"), by: "d-a" });
  syncBoth(a, b, at("2026-03-01T12:01"));
  assert.equal(b.tasks[0].deleted, true, "deletion propagates");
});

test("both partners completing the same routine offline awards points once and one next occurrence", () => {
  const { a, b } = pair();
  const t = C.addTask(a, { title: "Walk", due: "2026-03-02T08:00", points: 10, repeat: "daily" }, { now: at("2026-03-01T10:00"), by: "d-a" }).task;
  syncBoth(a, b, at("2026-03-01T10:01"));
  C.completeTask(a, t.id, { now: at("2026-03-02T07:00"), by: "d-a" });
  C.completeTask(b, t.id, { now: at("2026-03-02T07:05"), by: "d-b" });
  syncBoth(a, b, at("2026-03-02T07:10"));
  assert.equal(C.foldLedger(a.ledger).balance, 10);
  assert.equal(C.foldLedger(b.ledger).balance, 10);
  const nextA = a.tasks.filter((x) => !x.deleted && x.due === "2026-03-03T08:00");
  const nextB = b.tasks.filter((x) => !x.deleted && x.due === "2026-03-03T08:00");
  assert.equal(nextA.length, 1);
  assert.equal(nextA[0].id, nextB[0].id, "both devices keep the same occurrence");
  syncBoth(a, b, at("2026-03-02T07:20"));
  assert.deepEqual(a.tasks, b.tasks, "idempotent");
});

test("pause state is shared through member records", () => {
  const { a, b } = pair();
  a.settings.paused = true;
  syncBoth(a, b, at("2026-03-01T10:00"));
  assert.equal(b.members["d-a"].paused, true);
  assert.equal(b.settings.paused, false, "pausing never changes the partner's own settings");
});

test("invalid sync payloads are refused", () => {
  assert.equal(C.validateSyncPayload({ format: "x" }).ok, false);
  const { a } = pair();
  const p = JSON.parse(JSON.stringify(C.syncPayload(a, 1)));
  p.data.tasks = [{ id: "t-1", title: "" }];
  assert.equal(C.validateSyncPayload(p).ok, false);
});

test("notification 'Done' actions queued while closed are applied once", () => {
  const s = emptyState();
  const t = addT(s, { points: 10 });
  const actions = [{ type: "complete", taskId: t.id, at: at("2026-03-02T08:01") }, { type: "complete", taskId: t.id, at: at("2026-03-02T08:02") }, { type: "complete", taskId: "t-missing" }, "junk"];
  assert.equal(C.applyNativeActions(s, actions, ctx("2026-03-02T09:00")), 1);
  assert.equal(C.foldLedger(s.ledger).balance, 10);
});

// ------------------------------------------------------------------ check-ins, kind notes, agreements

function linked() {
  const { a, b } = pair();
  a.partner = { deviceId: "d-b", name: "B", role: "participant", pairedAt: 1 };
  b.partner = { deviceId: "d-a", name: "A", role: "organizer", pairedAt: 1 };
  return { a, b };
}
const as = (who, when) => ({ now: at(when), by: who });

test("check-ins validate input; red pauses only the person who called it", () => {
  const { a, b } = linked();
  assert.equal(C.addCheckin(a, { color: "blue" }, as("d-a", "2026-03-01T10:00")).ok, false);
  assert.equal(C.addCheckin(a, { color: "green", mood: 9 }, as("d-a", "2026-03-01T10:00")).ok, false);
  const g = C.addCheckin(a, { color: "green", mood: 4, needs: ["play", "bogus", "attention", "play"], note: "  good day " }, as("d-a", "2026-03-01T10:00"));
  assert.ok(g.ok);
  assert.deepEqual(g.checkin.needs, ["attention", "play"], "unknown needs dropped, order fixed");
  assert.equal(g.checkin.note, "good day");
  assert.equal(g.paused, false);
  const r = C.addCheckin(b, { color: "red", note: "need to stop" }, as("d-b", "2026-03-01T11:00"));
  assert.ok(r.ok && r.paused);
  assert.equal(b.settings.paused, true);
  assert.equal(b.members["d-b"].paused, true);
  assert.deepEqual(C.computeReminders(b, at("2026-03-01T11:01")), [], "no reminders after red");
  syncBoth(a, b, at("2026-03-01T11:05"));
  assert.equal(a.settings.paused, false, "red never pauses the partner");
  assert.equal(a.members["d-b"].paused, true, "partner sees the pause");
  const alert = C.partnerAlert(a, at("2026-03-01T12:00"));
  assert.equal(alert && alert.color, "red");
  assert.equal(C.partnerAlert(a, at("2026-03-02T12:00")), null, "alerts fade after 24 hours");
  assert.equal(C.partnerAlert(b, at("2026-03-01T12:00")), null, "a green check-in is not an alert");
});

test("private check-ins stay on the phone; only the author can delete one", () => {
  const { a, b } = linked();
  const p = C.addCheckin(a, { color: "yellow", note: "just for me", private: true }, as("d-a", "2026-03-01T10:00")).checkin;
  const s = C.addCheckin(a, { color: "green" }, as("d-a", "2026-03-01T10:05")).checkin;
  assert.ok(!a.activity.some((x) => x.ref === p.id), "private check-ins are not in the shared activity log");
  syncBoth(a, b, at("2026-03-01T10:10"));
  assert.deepEqual(b.checkins.map((c) => c.id), [s.id]);
  assert.deepEqual(a.checkins.map((c) => c.id), [p.id, s.id], "merge keeps the local private one");
  assert.equal(C.deleteCheckin(b, s.id, as("d-b", "2026-03-01T10:20")).ok, false);
  assert.ok(C.deleteCheckin(a, s.id, as("d-a", "2026-03-01T10:20")).ok);
  syncBoth(a, b, at("2026-03-01T10:30"));
  assert.equal(b.checkins[0].deleted, true);
  assert.equal(C.latestCheckin(b, "d-a"), null);
});

test("check-in history keeps the most serious colour per day", () => {
  const s = emptyState();
  C.addCheckin(s, { color: "green" }, ctx("2026-03-01T09:00"));
  C.addCheckin(s, { color: "yellow" }, ctx("2026-03-01T12:00"));
  C.addCheckin(s, { color: "green" }, ctx("2026-03-03T09:00"));
  const h = C.checkinHistory(s, DEV, at("2026-03-03T20:00"), 3);
  assert.deepEqual(h.map((d) => d.color), ["yellow", null, "green"]);
  assert.equal(C.latestCheckin(s, DEV).color, "green");
});

test("daily check-in reminder: today until done, then tomorrow; never while paused", () => {
  const s = emptyState();
  s.settings.checkinReminder = true; s.settings.checkinTime = "20:00";
  let r = C.computeReminders(s, at("2026-03-01T09:00"));
  assert.equal(r.length, 1);
  assert.equal(r[0].id, "checkin-20260301");
  assert.equal(r[0].at, at("2026-03-01T20:00"));
  assert.match(r[0].id, /^[A-Za-z0-9_-]{1,64}$/);
  C.addCheckin(s, { color: "green" }, ctx("2026-03-01T10:00"));
  r = C.computeReminders(s, at("2026-03-01T10:01"));
  assert.equal(r[0].id, "checkin-20260302");
  assert.equal(r[0].at, at("2026-03-02T20:00"));
  r = C.computeReminders(s, at("2026-03-07T21:00"));
  assert.equal(r[0].at, at("2026-03-08T20:00"), "DST day keeps 20:00 local");
  s.settings.paused = true;
  assert.deepEqual(C.computeReminders(s, at("2026-03-01T10:01")), []);
});

test("kind notes can add bonus points through the existing ledger types", () => {
  const { a, b } = linked();
  assert.equal(C.sendNote(a, { text: "   " }, as("d-a", "2026-03-01T10:00")).ok, false);
  assert.equal(C.sendNote(a, { text: "Great job", points: 51 }, as("d-a", "2026-03-01T10:00")).ok, false);
  const n = C.sendNote(a, { text: "You did so well today", points: 15, emoji: "🌟" }, as("d-a", "2026-03-01T10:00")).note;
  assert.equal(n.to, "d-b");
  assert.equal(C.foldLedger(a.ledger).balance, 15);
  assert.ok(a.ledger.every((e) => ["complete", "reopen", "redeem", "adjust"].includes(e.type)), "older app versions can read the ledger");
  C.sendNote(b, { text: "Thank you", emoji: "not-an-emoji" }, as("d-b", "2026-03-01T10:05"));
  syncBoth(a, b, at("2026-03-01T10:10"));
  assert.equal(b.notes.length, 2);
  assert.equal(b.notes[1].emoji, "💖", "unknown emoji falls back");
  assert.equal(C.foldLedger(b.ledger).balance, 15);
  assert.equal(C.deleteNote(b, n.id, as("d-b", "2026-03-01T11:00")).ok, false, "only the sender can delete");
  assert.ok(C.deleteNote(a, n.id, as("d-a", "2026-03-01T11:00")).ok);
  syncBoth(a, b, at("2026-03-01T11:05"));
  assert.equal(b.notes.find((x) => x.id === n.id).deleted, true);
  assert.equal(C.foldLedger(b.ledger).balance, 15, "points already given are kept");
});

test("a rule is active only when both partners agree to its current wording", () => {
  const { a, b } = linked();
  assert.equal(C.saveAgreement(a, null, { kind: "rule", title: "" }, as("d-a", "2026-03-01T10:00")).ok, false);
  assert.equal(C.saveAgreement(a, null, { kind: "nope", title: "x" }, as("d-a", "2026-03-01T10:00")).ok, false);
  const g = C.saveAgreement(a, null, { kind: "rule", title: "Ask before plans change", details: "", reviewOn: "2026-04-01" }, as("d-a", "2026-03-01T10:00")).agreement;
  let st = C.agreementStatus(a, g, at("2026-03-01T10:00"));
  assert.equal(st.active, false);
  assert.deepEqual(st.agreed, ["d-a"]); assert.deepEqual(st.waiting, ["d-b"]);
  syncBoth(a, b, at("2026-03-01T10:05"));
  assert.ok(C.respondAgreement(b, g.id, true, as("d-b", "2026-03-01T10:10")).ok);
  syncBoth(a, b, at("2026-03-01T10:15"));
  for (const s of [a, b]) assert.equal(C.agreementStatus(s, s.agreements[0], at("2026-03-01T10:15")).active, true);
  // B changes the wording: A's earlier agreement no longer counts.
  C.saveAgreement(b, g.id, { kind: "rule", title: "Ask before plans change, kindly", reviewOn: "2026-04-01" }, as("d-b", "2026-03-02T09:00"));
  syncBoth(a, b, at("2026-03-02T09:05"));
  st = C.agreementStatus(a, a.agreements[0], at("2026-03-02T09:05"));
  assert.equal(st.active, false); assert.deepEqual(st.waiting, ["d-a"]);
  C.respondAgreement(a, g.id, true, as("d-a", "2026-03-02T09:10"));
  assert.equal(C.agreementStatus(a, a.agreements[0], at("2026-03-02T09:10")).active, true);
  // Either person can withdraw at any time.
  C.respondAgreement(b, g.id, false, as("d-b", "2026-03-02T10:00"));
  syncBoth(a, b, at("2026-03-02T10:05"));
  st = C.agreementStatus(a, a.agreements[0], at("2026-03-02T10:05"));
  assert.equal(st.active, false); assert.deepEqual(st.withdrawn, ["d-b"]);
  assert.equal(C.agreementStatus(a, a.agreements[0], at("2026-04-01T00:00")).needsReview, true);
  assert.equal(C.agreementStatus(a, a.agreements[0], at("2026-03-31T23:59")).needsReview, false);
  assert.deepEqual(a.agreements, b.agreements, "both phones converge");
});

test("saving an unchanged agreement keeps existing consent", () => {
  const { a } = linked();
  const g = C.saveAgreement(a, null, { kind: "rule", title: "Same" }, as("d-a", "2026-03-01T10:00")).agreement;
  a.agreements[0].consents["d-b"] = { v: g.updatedAt, yes: true, at: at("2026-03-01T10:01") };
  const r = C.saveAgreement(a, g.id, { kind: "rule", title: "Same" }, as("d-a", "2026-03-01T11:00"));
  assert.ok(r.ok && r.unchanged);
  assert.equal(C.agreementStatus(a, a.agreements[0], at("2026-03-01T11:00")).active, true);
});

test("solo: a rule you add is active straight away", () => {
  const s = emptyState();
  const g = C.saveAgreement(s, null, { kind: "rule", title: "Water with every meal" }, ctx("2026-03-01T10:00")).agreement;
  assert.equal(C.agreementStatus(s, g, at("2026-03-01T10:00")).active, true);
});

test("limits and aftercare belong to the person who set them", () => {
  const { a, b } = linked();
  const lim = C.saveAgreement(b, null, { kind: "limit", title: "No public teasing" }, as("d-b", "2026-03-01T10:00")).agreement;
  assert.equal(C.agreementStatus(b, lim, at("2026-03-01T10:00")).active, true, "in effect immediately");
  syncBoth(a, b, at("2026-03-01T10:05"));
  const theirs = a.agreements[0];
  assert.equal(C.saveAgreement(a, theirs.id, { kind: "limit", title: "Changed" }, as("d-a", "2026-03-01T10:10")).ok, false);
  assert.equal(C.deleteAgreement(a, theirs.id, as("d-a", "2026-03-01T10:10")).ok, false);
  assert.ok(C.respondAgreement(a, theirs.id, true, as("d-a", "2026-03-01T10:10")).ok, "partner can acknowledge");
  syncBoth(a, b, at("2026-03-01T10:15"));
  assert.deepEqual(C.agreementStatus(b, b.agreements[0], at("2026-03-01T10:15")).agreed.sort(), ["d-a", "d-b"]);
  // Even if the partner's data says otherwise, this phone keeps its own limit and its own decisions.
  const forged = JSON.parse(JSON.stringify(C.syncPayload(a, at("2026-03-01T11:00"))));
  forged.data.agreements[0].title = "Forged"; forged.data.agreements[0].updatedAt = at("2026-03-01T11:00");
  forged.data.agreements[0].consents["d-b"] = { v: 1, yes: false, at: at("2026-03-01T11:00") };
  const v = C.validateSyncPayload(forged);
  assert.ok(v.ok);
  C.applyMerge(b, C.mergeShared(b, v.data), at("2026-03-01T11:01"));
  assert.equal(b.agreements[0].title, "No public teasing");
  assert.equal(b.agreements[0].consents["d-b"].yes, true);
  assert.ok(C.deleteAgreement(b, lim.id, as("d-b", "2026-03-01T12:00")).ok);
});

test("agreement merge is commutative", () => {
  const { a, b } = linked();
  const g = C.saveAgreement(a, null, { kind: "rule", title: "R" }, as("d-a", "2026-03-01T10:00")).agreement;
  syncBoth(a, b, at("2026-03-01T10:01"));
  C.respondAgreement(b, g.id, true, as("d-b", "2026-03-01T10:02"));
  C.saveAgreement(a, g.id, { kind: "rule", title: "R2" }, as("d-a", "2026-03-01T10:02"));
  const pa = C.validateSyncPayload(JSON.parse(JSON.stringify(C.syncPayload(a, 1)))).data;
  const pb = C.validateSyncPayload(JSON.parse(JSON.stringify(C.syncPayload(b, 1)))).data;
  assert.deepEqual(C.mergeShared(pa, pb).agreements, C.mergeShared(pb, pa).agreements);
});

test("new collections survive backup round trip and are optional for older data", () => {
  const { a } = linked();
  C.addCheckin(a, { color: "yellow", needs: ["rest"], private: true }, as("d-a", "2026-03-01T10:00"));
  C.sendNote(a, { text: "Proud of you", points: 5 }, as("d-a", "2026-03-01T10:01"));
  C.saveAgreement(a, null, { kind: "aftercare", title: "Blanket and tea", details: "Quiet time after" }, as("d-a", "2026-03-01T10:02"));
  a.settings.roleNames = "dom"; a.settings.checkinReminder = true; a.settings.checkinTime = "21:30";
  const back = C.parseBackup(JSON.stringify(C.serializeBackup(a, 1)), as("d-x", "2026-03-02T00:00"));
  assert.ok(back.ok, back.errors.join());
  assert.equal(back.data.checkins.length, 1); assert.equal(back.data.checkins[0].private, true);
  assert.equal(back.data.notes[0].text, "Proud of you");
  assert.equal(back.data.agreements[0].title, "Blanket and tea");
  assert.equal(back.data.settings.roleNames, "dom");
  assert.equal(back.data.settings.checkinTime, "21:30");
  // A backup or partner from the previous version has none of the new lists.
  const old = JSON.parse(JSON.stringify(C.serializeBackup(a, 1)));
  delete old.data.checkins; delete old.data.notes; delete old.data.agreements;
  const o = C.parseBackup(JSON.stringify(old), as("d-x", "2026-03-02T00:00"));
  assert.ok(o.ok);
  assert.deepEqual([o.data.checkins, o.data.notes, o.data.agreements], [[], [], []]);
  const oldPayload = JSON.parse(JSON.stringify(C.syncPayload(a, 1)));
  oldPayload.from = "d-b";
  delete oldPayload.data.checkins; delete oldPayload.data.notes; delete oldPayload.data.agreements;
  const v = C.validateSyncPayload(oldPayload);
  assert.ok(v.ok);
  C.applyMerge(a, C.mergeShared(a, v.data), 2);
  assert.equal(a.checkins.length, 1); assert.equal(a.notes.length, 1); assert.equal(a.agreements.length, 1);
  // Invalid new records are rejected as a whole.
  const bad = JSON.parse(JSON.stringify(C.serializeBackup(a, 1)));
  bad.data.checkins[0].color = "purple";
  assert.equal(C.parseBackup(JSON.stringify(bad), as("d-x", 1)).ok, false);
  const bad2 = JSON.parse(JSON.stringify(C.serializeBackup(a, 1)));
  bad2.data.agreements[0].consents = { "d-a": { v: "x", yes: true, at: 1 } };
  assert.equal(C.parseBackup(JSON.stringify(bad2), as("d-x", 1)).ok, false);
  const bad3 = JSON.parse(JSON.stringify(C.serializeBackup(a, 1)));
  bad3.data.settings.roleNames = "boss";
  assert.equal(C.parseBackup(JSON.stringify(bad3), as("d-x", 1)).ok, false);
});

// ------------------------------------------------------------ consequences

function agreedConsequence(a, b, points, when) {
  const g = C.saveAgreement(a, null, { kind: "consequence", title: "Early night", details: "Phone off at 21:30", points }, as("d-a", when)).agreement;
  syncBoth(a, b, at(when) + 60000);
  C.respondAgreement(b, g.id, true, { now: at(when) + 120000, by: "d-b" });
  syncBoth(a, b, at(when) + 180000);
  return g;
}

test("consequences: only pre-agreed ones, never solo, points validated", () => {
  const solo = C.createState({ now: at("2026-03-01T09:00"), deviceId: "d-s", empty: true });
  const sg = C.saveAgreement(solo, null, { kind: "consequence", title: "Lines" }, as("d-s", "2026-03-01T10:00")).agreement;
  assert.equal(C.giveConsequence(solo, sg.id, {}, as("d-s", "2026-03-01T10:01")).ok, false, "needs a partner");
  const { a, b } = linked();
  assert.equal(C.saveAgreement(a, null, { kind: "consequence", title: "x", points: 51 }, as("d-a", "2026-03-01T10:00")).ok, false);
  assert.equal(C.saveAgreement(a, null, { kind: "rule", title: "r", points: 10 }, as("d-a", "2026-03-01T10:00")).agreement.points, 0, "points only on consequences");
  const g = C.saveAgreement(a, null, { kind: "consequence", title: "Early night", points: 10 }, as("d-a", "2026-03-01T10:00")).agreement;
  assert.equal(C.giveConsequence(a, g.id, {}, as("d-a", "2026-03-01T10:01")).ok, false, "B has not agreed yet");
  const rule = a.agreements.find((x) => x.kind === "rule");
  assert.equal(C.giveConsequence(a, rule.id, {}, as("d-a", "2026-03-01T10:01")).ok, false, "a rule is not a consequence");
  syncBoth(a, b, at("2026-03-01T10:02"));
  assert.ok(C.canEditAgreement(b.agreements.find((x) => x.id === g.id), "d-b"), "consequences are shared like rules");
  C.respondAgreement(b, g.id, true, as("d-b", "2026-03-01T10:03"));
  syncBoth(a, b, at("2026-03-01T10:04"));
  assert.ok(C.giveConsequence(a, g.id, { reason: "  stayed up late  " }, as("d-a", "2026-03-01T10:05")).ok);
  // Changing the points is a new version that needs fresh agreement.
  C.saveAgreement(a, g.id, { kind: "consequence", title: "Early night", points: 20 }, as("d-a", "2026-03-01T11:00"));
  assert.equal(C.giveConsequence(a, g.id, {}, as("d-a", "2026-03-01T11:01")).ok, false);
});

test("consequences: receiver accepts, declines or finishes; giver can let it go; points come back", () => {
  const { a, b } = linked();
  C.sendNote(a, { text: "Good pup", points: 6 }, as("d-a", "2026-03-01T09:30"));
  const g = agreedConsequence(a, b, 10, "2026-03-01T10:00");
  const q = C.giveConsequence(a, g.id, { reason: "  stayed up late  " }, as("d-a", "2026-03-01T11:00")).consequence;
  assert.equal(q.status, "pending"); assert.equal(q.reason, "stayed up late"); assert.equal(q.to, "d-b"); assert.equal(q.points, 10);
  syncBoth(a, b, at("2026-03-01T11:01"));
  assert.equal(C.respondConsequence(b, q.id, "cancel", as("d-b", "2026-03-01T11:02")).ok, false, "only the giver can let it go");
  assert.equal(C.respondConsequence(a, q.id, "accept", as("d-a", "2026-03-01T11:02")).ok, false, "only the receiver can accept");
  assert.equal(C.respondConsequence(b, q.id, "done", as("d-b", "2026-03-01T11:02")).ok, false, "must accept first");
  const acc = C.respondConsequence(b, q.id, "accept", as("d-b", "2026-03-01T11:03"));
  assert.ok(acc.ok); assert.equal(acc.cost, 6, "never costs more than the balance");
  assert.equal(C.foldLedger(b.ledger).balance, 0);
  // Declining after accepting is always allowed and returns the points.
  assert.ok(C.respondConsequence(b, q.id, "decline", as("d-b", "2026-03-01T12:00")).ok);
  assert.equal(C.foldLedger(b.ledger).balance, 6);
  syncBoth(a, b, at("2026-03-01T12:01"));
  assert.equal(C.foldLedger(a.ledger).balance, 6);
  assert.equal(C.respondConsequence(b, q.id, "accept", as("d-b", "2026-03-01T12:02")).ok, false, "closed");
  // A second one is accepted and done: the points stay spent.
  const q2 = C.giveConsequence(a, g.id, {}, as("d-a", "2026-03-01T13:00")).consequence;
  syncBoth(a, b, at("2026-03-01T13:01"));
  C.respondConsequence(b, q2.id, "accept", as("d-b", "2026-03-01T13:02"));
  assert.ok(C.respondConsequence(b, q2.id, "done", as("d-b", "2026-03-01T14:00")).ok);
  syncBoth(a, b, at("2026-03-01T14:01"));
  assert.equal(C.foldLedger(a.ledger).balance, 0);
  assert.equal(C.respondConsequence(a, q2.id, "cancel", as("d-a", "2026-03-01T14:02")).ok, false, "done is final");
  // Only the giver can remove a closed one from the list.
  assert.equal(C.deleteConsequence(b, q2.id, as("d-b", "2026-03-01T14:03")).ok, false);
  assert.ok(C.deleteConsequence(a, q2.id, as("d-a", "2026-03-01T14:03")).ok);
  const q3 = C.giveConsequence(a, g.id, {}, as("d-a", "2026-03-01T15:00")).consequence;
  assert.equal(C.deleteConsequence(a, q3.id, as("d-a", "2026-03-01T15:01")).ok, false, "open ones can't be removed, only let go");
  assert.ok(C.respondConsequence(a, q3.id, "cancel", as("d-a", "2026-03-01T15:02")).ok);
  syncBoth(a, b, at("2026-03-01T15:03"));
  assert.deepEqual(a.consequences, b.consequences);
});

test("consequences can't be given while the receiver is paused, yellow or red, or already has three open", () => {
  const { a, b } = linked();
  C.sendNote(a, { text: "Good pup", points: 50 }, as("d-a", "2026-03-01T09:30"));
  const g = agreedConsequence(a, b, 5, "2026-03-01T10:00");
  C.addCheckin(b, { color: "yellow" }, as("d-b", "2026-03-01T11:00"));
  syncBoth(a, b, at("2026-03-01T11:01"));
  assert.equal(C.canGiveConsequence(a, at("2026-03-01T11:02")).ok, false);
  assert.equal(C.giveConsequence(a, g.id, {}, as("d-a", "2026-03-01T11:02")).ok, false);
  C.addCheckin(b, { color: "green" }, as("d-b", "2026-03-01T12:00"));
  syncBoth(a, b, at("2026-03-01T12:01"));
  const ids = [1, 2, 3].map((i) => C.giveConsequence(a, g.id, {}, as("d-a", `2026-03-01T12:0${i + 1}`)).consequence.id);
  assert.equal(C.giveConsequence(a, g.id, {}, as("d-a", "2026-03-01T12:05")).ok, false, "at most three open");
  syncBoth(a, b, at("2026-03-01T12:06"));
  C.respondConsequence(b, ids[0], "accept", as("d-b", "2026-03-01T12:07"));
  assert.equal(C.foldLedger(b.ledger).balance, 45);
  // Red sets aside everything open for that person and gives the points back.
  const r = C.addCheckin(b, { color: "red" }, as("d-b", "2026-03-01T12:08"));
  assert.equal(r.setAside, 3);
  assert.ok(b.consequences.every((q) => q.status === "declined"));
  assert.equal(C.foldLedger(b.ledger).balance, 50);
  syncBoth(a, b, at("2026-03-01T12:09"));
  assert.equal(C.canGiveConsequence(a, at("2026-03-02T13:00")).ok, false, "still paused after red");
  b.settings.paused = false; C.touchMember(b, at("2026-03-02T13:00"));
  C.addCheckin(b, { color: "green" }, as("d-b", "2026-03-02T13:00"));
  syncBoth(a, b, at("2026-03-02T13:01"));
  assert.ok(C.canGiveConsequence(a, at("2026-03-02T13:02")).ok);
  a.settings.paused = true;
  assert.equal(C.canGiveConsequence(a, at("2026-03-02T13:02")).ok, false, "not while the giver is paused either");
});

test("conflicting offline answers converge and never lose points", () => {
  const { a, b } = linked();
  C.sendNote(a, { text: "Good pup", points: 20 }, as("d-a", "2026-03-01T09:30"));
  const g = agreedConsequence(a, b, 10, "2026-03-01T10:00");
  const q = C.giveConsequence(a, g.id, {}, as("d-a", "2026-03-01T11:00")).consequence;
  syncBoth(a, b, at("2026-03-01T11:01"));
  // Offline: B accepts, then A lets it go a minute later.
  C.respondConsequence(b, q.id, "accept", as("d-b", "2026-03-01T11:02"));
  C.respondConsequence(a, q.id, "cancel", as("d-a", "2026-03-01T11:03"));
  syncBoth(a, b, at("2026-03-01T11:04"));
  syncBoth(a, b, at("2026-03-01T11:05"));
  for (const s of [a, b]) {
    assert.equal(s.consequences[0].status, "cancelled");
    assert.equal(C.foldLedger(s.ledger).balance, 20);
  }
  assert.deepEqual(a.ledger, b.ledger);
});

test("consequences survive backup and are validated", () => {
  const { a, b } = linked();
  const g = agreedConsequence(a, b, 0, "2026-03-01T10:00");
  C.giveConsequence(a, g.id, { reason: "kindly" }, as("d-a", "2026-03-01T11:00"));
  const back = C.parseBackup(JSON.stringify(C.serializeBackup(a, 1)), as("d-x", 1));
  assert.ok(back.ok, back.errors.join());
  assert.equal(back.data.consequences[0].reason, "kindly");
  const bad = JSON.parse(JSON.stringify(C.serializeBackup(a, 1)));
  bad.data.consequences[0].status = "forever";
  assert.equal(C.parseBackup(JSON.stringify(bad), as("d-x", 1)).ok, false);
  const bad2 = JSON.parse(JSON.stringify(C.serializeBackup(a, 1)));
  bad2.data.consequences[0].points = 500;
  assert.equal(C.parseBackup(JSON.stringify(bad2), as("d-x", 1)).ok, false);
});

// ------------------------------------------------------------ owner / pup roles, separate points, requests, deductions

function ownerPup() {
  const { a, b } = linked();
  a.profile.role = "organizer"; C.touchMember(a, at("2026-03-01T09:01"));
  b.profile.role = "participant"; C.touchMember(b, at("2026-03-01T09:01"));
  syncBoth(a, b, at("2026-03-01T09:02"));
  return { owner: a, pup: b };
}
const O = (when) => as("d-a", when), P = (when) => as("d-b", when);
const task = (title) => ({ title, due: "2026-03-01T20:00", points: 10, repeat: { freq: "none" } });

test("roles: owner/pup mode needs one organizer and one participant; alone or equal otherwise", () => {
  const solo = C.createState({ now: 1, deviceId: "d-s", empty: true });
  assert.deepEqual(C.roles(solo), { mode: "solo", owner: null, pup: "d-s" });
  const { a, b } = linked();
  assert.equal(C.roles(a).mode, "equal");
  const { owner, pup } = ownerPup();
  assert.deepEqual(C.roles(owner), { mode: "owner-pup", owner: "d-a", pup: "d-b" });
  assert.deepEqual(C.roles(pup), { mode: "owner-pup", owner: "d-a", pup: "d-b" });
  assert.equal(C.pointsPerson(owner), "d-b", "the owner's phone shows the pup's points");
  assert.equal(C.pointsPerson(pup), "d-b");
  // A solo pup (participant role, not paired) still does everything.
  solo.profile.role = "participant";
  assert.ok(C.addTask(solo, task("Walk"), as("d-s", "2026-03-01T10:00")).ok);
});

test("owner/pup roles lock once paired: no role picker, backup, reset or partner data can make the pup the owner", () => {
  const { owner, pup } = ownerPup();
  for (const s of [owner, pup]) assert.deepEqual({ owner: C.roleLock(s).owner, pup: C.roleLock(s).pup }, { owner: "d-a", pup: "d-b" });
  assert.match(C.roleChangeBlocked(pup), /unlink/);
  assert.match(C.roleChangeBlocked(owner), /unlink/);
  // The pup's phone claims the owner role anyway (an edited app, or a backup made before pairing).
  pup.profile.role = "organizer"; C.touchMember(pup, at("2026-03-01T09:04"));
  syncBoth(owner, pup, at("2026-03-01T09:05"));
  for (const s of [owner, pup]) assert.deepEqual(C.roles(s), { mode: "owner-pup", owner: "d-a", pup: "d-b" });
  assert.equal(pup.profile.role, "participant", "the pup's phone puts its own role back");
  assert.equal(C.addTask(pup, task("Nap"), P("2026-03-01T10:00")).ok, false);
  // Even the owner's phone doesn't take the pup's word for it when the lock has been removed there.
  owner.members["d-b"] = { ...owner.members["d-b"], role: "organizer", updatedAt: at("2026-03-01T09:06") };
  assert.equal(C.roles(owner).owner, "d-a");
  // A restored backup or saved state can't bring a different role back while paired.
  const data = { ...JSON.parse(JSON.stringify(pup)) };
  data.profile.role = "organizer";
  C.applyData(pup, C.validateData(data).data, at("2026-03-01T09:07"));
  assert.equal(pup.profile.role, "participant");
  const reloaded = C.loadState(JSON.stringify({ ...JSON.parse(C.serializeState(pup)), profile: { ...pup.profile, role: "organizer" } }), null, { now: at("2026-03-01T09:08") }).state;
  assert.equal(reloaded.profile.role, "participant");
  assert.equal(C.roleLock(reloaded).pup, "d-b");
  // Unlinking ends the lock and puts the phone back to "Just me".
  C.forgetPartner(pup, at("2026-03-01T09:09"));
  assert.equal(pup.partner, null);
  assert.equal(pup.profile.role, "solo");
  assert.equal(pup.members["d-b"].role, "solo");
  assert.equal(C.roleChangeBlocked(pup), "");
  assert.equal(C.roles(pup).mode, "solo");
});

test("equals can still pick roles after pairing; the lock forms when one is owner and the other pup", () => {
  const { a, b } = linked();
  syncBoth(a, b, at("2026-03-01T09:01"));
  assert.equal(C.roleLock(a), null);
  assert.equal(C.roleChangeBlocked(a), "");
  a.profile.role = "organizer"; C.touchMember(a, at("2026-03-01T09:02"));
  syncBoth(a, b, at("2026-03-01T09:03"));
  assert.equal(C.roleLock(b), null, "one owner and one 'Just me' are equals, not locked");
  b.profile.role = "participant"; C.touchMember(b, at("2026-03-01T09:04"));
  syncBoth(a, b, at("2026-03-01T09:05"));
  assert.equal(C.roleLock(a).owner, "d-a");
  assert.equal(C.roleLock(b).pup, "d-b");
});

test("only the owner manages tasks and rewards; the pup earns the points, even when the owner ticks", () => {
  const { owner, pup } = ownerPup();
  assert.equal(C.addTask(pup, task("Nap"), P("2026-03-01T10:00")).ok, false);
  const t = C.addTask(owner, task("Fetch"), O("2026-03-01T10:00")).task;
  assert.equal(t.assignee, "d-b");
  const t2 = C.addTask(owner, task("Sit"), O("2026-03-01T10:01")).task;
  assert.equal(C.saveReward(pup, null, { title: "Treat", cost: 5 }, P("2026-03-01T10:02")).ok, false);
  syncBoth(owner, pup, at("2026-03-01T10:03"));
  assert.equal(C.updateTask(pup, t.id, task("Fetch later"), P("2026-03-01T10:04")).ok, false);
  assert.equal(C.deleteTask(pup, t.id, P("2026-03-01T10:04")).ok, false);
  assert.ok(C.completeTask(pup, t.id, P("2026-03-01T10:05")).ok);
  assert.ok(C.completeTask(owner, t2.id, O("2026-03-01T10:05")).ok, "the owner can tick a task on the pup's behalf");
  syncBoth(owner, pup, at("2026-03-01T10:06"));
  for (const s of [owner, pup]) {
    assert.equal(C.foldLedger(s.ledger, "d-b").balance, 20);
    assert.equal(C.foldLedger(s.ledger, "d-a").balance, 0, "the owner earns nothing");
    assert.equal(C.summary(s, at("2026-03-01T10:06")).balance, 20);
  }
  assert.equal(C.redeemReward(pup, "r-starter-playlist", P("2026-03-01T10:07")).reason, "request", "the pup asks instead of redeeming");
});

test("points are separate per person when paired as equals", () => {
  const { a, b } = linked();
  const t = C.addTask(b, task("A's task"), as("d-b", "2026-03-01T10:00")).task; // what B sets is for A (2.24.0)
  syncBoth(a, b, at("2026-03-01T10:01"));
  C.completeTask(a, t.id, as("d-a", "2026-03-01T10:01"));
  C.sendNote(a, { text: "Nice", points: 5 }, as("d-a", "2026-03-01T10:02"));
  syncBoth(a, b, at("2026-03-01T10:03"));
  assert.equal(C.summary(a, at("2026-03-01T10:03")).balance, 10, "A sees A's points");
  assert.equal(C.summary(b, at("2026-03-01T10:03")).balance, 5, "B sees only the bonus B was given");
});

test("bonus points and consequences flow from owner to pup only", () => {
  const { owner, pup } = ownerPup();
  assert.equal(C.sendNote(pup, { text: "Thank you", points: 5 }, P("2026-03-01T10:00")).ok, false);
  assert.ok(C.sendNote(pup, { text: "Thank you" }, P("2026-03-01T10:00")).ok, "a note without points is fine");
  assert.ok(C.sendNote(owner, { text: "Good pup", points: 30 }, O("2026-03-01T10:01")).ok);
  const g = agreedConsequence(owner, pup, 5, "2026-03-01T11:00");
  assert.equal(C.canGiveConsequence(pup, at("2026-03-01T12:00")).ok, false);
  assert.equal(C.giveConsequence(pup, g.id, {}, P("2026-03-01T12:00")).ok, false);
  const q = C.giveConsequence(owner, g.id, {}, O("2026-03-01T12:00")).consequence;
  syncBoth(owner, pup, at("2026-03-01T12:01"));
  C.respondConsequence(pup, q.id, "accept", P("2026-03-01T12:02"));
  assert.equal(C.foldLedger(pup.ledger, "d-b").balance, 25);
});

test("requests: the pup asks, the owner approves or declines; rewards spend the pup's points", () => {
  const { owner, pup } = ownerPup();
  assert.equal(C.sendRequest(owner, { kind: "permission", text: "x" }, O("2026-03-01T10:00")).ok, false, "owners don't send requests");
  assert.equal(C.sendRequest(pup, { kind: "permission", text: "  " }, P("2026-03-01T10:00")).ok, false);
  assert.equal(C.sendRequest(pup, { kind: "reward", rewardId: "r-starter-playlist" }, P("2026-03-01T10:00")).ok, false, "not enough points");
  C.sendNote(owner, { text: "Good pup", points: 20 }, O("2026-03-01T10:01"));
  syncBoth(owner, pup, at("2026-03-01T10:02"));
  const rq = C.sendRequest(pup, { kind: "reward", rewardId: "r-starter-playlist" }, P("2026-03-01T10:03")).request;
  assert.equal(rq.title, "Pick the playlist"); assert.equal(rq.cost, 15); assert.equal(rq.to, "d-a");
  const perm = C.sendRequest(pup, { kind: "permission", text: "May I stay up late?" }, P("2026-03-01T10:04")).request;
  const att = C.sendRequest(pup, { kind: "attention" }, P("2026-03-01T10:05")).request;
  assert.equal(C.requestLabel(att), "Some attention");
  const sug = C.sendRequest(pup, { kind: "task", text: "Morning stretch" }, P("2026-03-01T10:06")).request;
  syncBoth(owner, pup, at("2026-03-01T10:07"));
  assert.equal(C.answerRequest(pup, rq.id, true, {}, P("2026-03-01T10:08")).ok, false, "the pup can't approve their own request");
  assert.ok(C.answerRequest(owner, rq.id, true, { reply: "Enjoy" }, O("2026-03-01T10:08")).ok);
  assert.equal(C.answerRequest(owner, rq.id, true, {}, O("2026-03-01T10:09")).ok, false, "answered once");
  assert.ok(C.answerRequest(owner, perm.id, false, { reply: "Not tonight" }, O("2026-03-01T10:09")).ok);
  assert.ok(C.withdrawRequest(pup, sug.id, P("2026-03-01T10:09")).ok);
  syncBoth(owner, pup, at("2026-03-01T10:10"));
  for (const s of [owner, pup]) assert.equal(C.foldLedger(s.ledger, "d-b").balance, 5);
  const byId = new Map(pup.requests.map((q) => [q.id, q]));
  assert.equal(byId.get(rq.id).status, "approved"); assert.equal(byId.get(rq.id).reply, "Enjoy");
  assert.equal(byId.get(perm.id).status, "declined");
  assert.equal(byId.get(att.id).status, "pending");
  assert.equal(byId.get(sug.id).status, "withdrawn");
  assert.equal(pup.ledger.find((e) => e.type === "redeem").for, "d-b");
});

test("a reward approved on one phone but withdrawn on the other: the approval stands (2.10.2)", () => {
  const { owner, pup } = ownerPup();
  C.sendNote(owner, { text: "Good pup", points: 20 }, O("2026-03-01T10:01"));
  syncBoth(owner, pup, at("2026-03-01T10:02"));
  const rq = C.sendRequest(pup, { kind: "reward", rewardId: "r-starter-playlist" }, P("2026-03-01T10:03")).request;
  syncBoth(owner, pup, at("2026-03-01T10:04"));
  C.answerRequest(owner, rq.id, true, {}, O("2026-03-01T10:05"));
  C.withdrawRequest(pup, rq.id, P("2026-03-01T10:06"));
  syncBoth(owner, pup, at("2026-03-01T10:07"));
  syncBoth(owner, pup, at("2026-03-01T10:08"));
  // 2.10.2: the owner's answer stands (a withdrawal on a phone that hadn't synced can't take the reward back for free).
  const cost = owner.rewards.find((r) => r.id === "r-starter-playlist").cost;
  for (const s of [owner, pup]) {
    assert.equal(s.requests[0].status, "approved");
    assert.equal(C.foldLedger(s.ledger, "d-b").balance, 20 - cost);
  }
  assert.deepEqual(owner.ledger, pup.ledger);
});

test("direct deductions only within an allowance the pup agreed to, never while paused or yellow/red", () => {
  const { owner, pup } = ownerPup();
  C.sendNote(owner, { text: "Good pup", points: 30 }, O("2026-03-01T10:00"));
  assert.equal(C.saveAgreement(owner, null, { kind: "deduction", title: "Deductions", points: 0 }, O("2026-03-01T10:01")).ok, false, "needs a maximum");
  const g = C.saveAgreement(owner, null, { kind: "deduction", title: "Up to 5 per slip", points: 5 }, O("2026-03-01T10:01")).agreement;
  assert.equal(C.deductPoints(owner, g.id, { points: 2, reason: "late" }, O("2026-03-01T10:02")).ok, false, "pup hasn't agreed");
  syncBoth(owner, pup, at("2026-03-01T10:03"));
  C.respondAgreement(pup, g.id, true, P("2026-03-01T10:04"));
  syncBoth(owner, pup, at("2026-03-01T10:05"));
  assert.equal(C.canDeduct(pup, at("2026-03-01T10:06")).ok, false, "the pup can't deduct");
  assert.equal(C.deductPoints(owner, g.id, { points: 6, reason: "late" }, O("2026-03-01T10:06")).ok, false, "over the allowance");
  assert.equal(C.deductPoints(owner, g.id, { points: 2, reason: "  " }, O("2026-03-01T10:06")).ok, false, "reason needed");
  const d = C.deductPoints(owner, g.id, { points: 4, reason: "Late to bed" }, O("2026-03-01T10:06"));
  assert.ok(d.ok); assert.equal(d.cost, 4);
  assert.equal(C.foldLedger(owner.ledger, "d-b").balance, 26);
  C.deductPoints(owner, g.id, { points: 1, reason: "b" }, O("2026-03-01T10:07"));
  C.deductPoints(owner, g.id, { points: 1, reason: "c" }, O("2026-03-01T10:08"));
  assert.equal(C.deductPoints(owner, g.id, { points: 1, reason: "d" }, O("2026-03-01T10:09")).ok, false, "at most three a day");
  assert.ok(C.canDeduct(owner, at("2026-03-02T10:07")).ok, "a day later it's allowed again");
  syncBoth(owner, pup, at("2026-03-01T10:10"));
  assert.equal(C.foldLedger(pup.ledger, "d-b").balance, 24);
  // Yellow blocks it; withdrawing the allowance stops it.
  C.addCheckin(pup, { color: "yellow" }, P("2026-03-02T11:00"));
  syncBoth(owner, pup, at("2026-03-02T11:01"));
  assert.equal(C.deductPoints(owner, g.id, { points: 1, reason: "x" }, O("2026-03-02T11:02")).ok, false);
  C.addCheckin(pup, { color: "green" }, P("2026-03-02T12:00"));
  C.respondAgreement(pup, g.id, false, P("2026-03-02T12:01"));
  syncBoth(owner, pup, at("2026-03-02T12:02"));
  assert.equal(C.deductPoints(owner, g.id, { points: 1, reason: "x" }, O("2026-03-02T12:03")).ok, false, "withdrawn");
  // Never below zero.
  C.respondAgreement(pup, g.id, true, P("2026-03-02T12:04"));
  syncBoth(owner, pup, at("2026-03-02T12:05"));
  pup.ledger.push({ id: "l-spend", type: "adjust", points: -23, at: at("2026-03-02T12:06"), by: "d-b", for: "d-b", title: "x" });
  syncBoth(owner, pup, at("2026-03-02T12:07"));
  assert.equal(C.deductPoints(owner, g.id, { points: 5, reason: "x" }, O("2026-03-02T12:08")).cost, 1);
  assert.equal(C.deductPoints(owner, g.id, { points: 5, reason: "y" }, O("2026-03-02T12:09")).ok, false, "nothing left to take");
});

test("older partners are refused clearly, and older ledgers keep bonus points with the recipient", () => {
  const { a } = linked();
  const old = JSON.parse(JSON.stringify(C.syncPayload(a, 1)));
  old.format = "pup-tracker-sync-v1"; old.from = "d-b";
  assert.match(C.validateSyncPayload(old).errors[0], /older version/);
  const st = C.createState({ now: 1, deviceId: "d-a", empty: true });
  const backup = C.serializeBackup(st, 1);
  backup.data.notes = [{ id: "n-1", at: 5, by: "d-a", to: "d-b", text: "hi", emoji: "💖", points: 7, updatedAt: 5, updatedBy: "d-a", deleted: false }];
  backup.data.ledger = [{ id: "l-n-1", type: "adjust", points: 7, at: 5, by: "d-a", title: "💖 hi" }];
  const p = C.parseBackup(JSON.stringify(backup), as("d-a", 10));
  assert.ok(p.ok, p.errors.join());
  C.applyData(st, p.data, 10);
  assert.equal(st.ledger[0].for, "d-b");
  assert.equal(C.foldLedger(st.ledger, "d-a").balance, 0);
});

// ------------------------------------------------------------ avatars: owner looks, styles, photos

const PHOTO = "data:image/jpeg;base64," + "A".repeat(400) + "==";

test("avatars: owners get their own looks, a ring by default, a badge, and an optional photo", () => {
  assert.ok(C.OWNER_AVATARS.includes("👑") && !C.AVATARS.includes("👑"));
  const pupLook = C.avatarLook({ avatar: "🐺", collar: "mint" }, "participant");
  assert.deepEqual(pupLook, { emoji: "🐺", photo: "", color: "mint", frame: "collar", badge: "" });
  const ownerLook = C.avatarLook({ avatar: "🦁", collar: "black", badge: "🗝️", frame: "auto" }, "organizer");
  assert.equal(ownerLook.frame, "ring");
  assert.equal(ownerLook.badge, "🗝️");
  assert.equal(C.avatarLook({ frame: "plain" }, "organizer").frame, "plain", "a chosen style beats the role default");
  assert.equal(C.avatarLook({ avatar: "<b>", badge: "x", collar: "neon" }).emoji, "🐶", "unknown values fall back");
  assert.equal(C.avatarLook({ photo: PHOTO }).photo, PHOTO);
});

test("photos must be small base64 image data, nothing else", () => {
  assert.ok(C.validPhoto(PHOTO));
  for (const bad of ["", null, 5, "https://example.com/a.jpg", "javascript:alert(1)", "data:image/svg+xml;base64,PHN2Zz4=",
    "data:image/jpeg;base64,AA\" onerror=\"x", "data:image/jpeg;base64," + "A".repeat(C.LIMITS.photo)]) {
    assert.equal(C.validPhoto(bad), false, String(bad).slice(0, 40));
  }
});

test("the owner's look and photo survive backup and reach the partner; bad photos are dropped", () => {
  const { owner, pup } = ownerPup();
  Object.assign(owner.profile, { avatar: "👑", collar: "silver", frame: "ring", badge: "🔒", photo: PHOTO });
  C.touchMember(owner, at("2026-03-01T10:00"));
  syncBoth(owner, pup, at("2026-03-01T10:01"));
  const seen = pup.members["d-a"];
  assert.equal(seen.avatar, "👑"); assert.equal(seen.photo, PHOTO); assert.equal(seen.badge, "🔒"); assert.equal(seen.collar, "silver");
  assert.equal(C.avatarLook(seen, C.roleOf(pup, "d-a")).frame, "ring");

  const back = C.parseBackup(JSON.stringify(C.serializeBackup(owner, 1)), as("d-a", 1));
  assert.ok(back.ok, back.errors.join());
  assert.equal(back.data.profile.photo, PHOTO);
  assert.equal(back.data.profile.avatar, "👑");
  const bad = JSON.parse(JSON.stringify(C.serializeBackup(owner, 1)));
  bad.data.profile.photo = "https://example.com/me.jpg";
  assert.equal(C.parseBackup(JSON.stringify(bad), as("d-a", 1)).ok, false);

  const p = JSON.parse(JSON.stringify(C.syncPayload(owner, at("2026-03-01T10:02"))));
  p.data.members["d-a"].photo = "javascript:alert(1)";
  p.data.members["d-a"].avatar = "<img>";
  const v = C.validateSyncPayload(p);
  assert.ok(v.ok);
  assert.equal(v.data.members["d-a"].photo, "");
  assert.equal(v.data.members["d-a"].avatar, "🐶");
});

// ------------------------------------------------------------ clicker, self-click price, live alerts

test("clicks: the owner clicks the pup, with or without a note; never the other way, never while paused", () => {
  const { owner, pup } = ownerPup();
  assert.equal(C.sendNote(owner, { clicks: 0, text: "" }, O("2026-03-01T10:00")).ok, false, "an empty note needs a click");
  assert.equal(C.sendNote(owner, { clicks: 21 }, O("2026-03-01T10:00")).ok, false, "at most 20 at once");
  const c = C.sendNote(owner, { clicks: 3, emoji: "🐾" }, O("2026-03-01T10:00"));
  assert.ok(c.ok, JSON.stringify(c.errors));
  assert.equal(c.note.clicks, 3); assert.equal(c.note.text, ""); assert.equal(c.note.to, "d-b");
  assert.ok(C.sendNote(owner, { clicks: 1, text: "Good pup", points: 5 }, O("2026-03-01T10:01")).ok);
  const no = C.sendNote(pup, { clicks: 1 }, P("2026-03-01T10:02"));
  assert.equal(no.ok, false); assert.match(no.errors[0].message, /owner to the pup/);
  syncBoth(owner, pup, at("2026-03-01T10:03"));
  const got = pup.notes.filter((n) => n.clicks);
  assert.deepEqual(got.map((n) => n.clicks).sort(), [1, 3]);
  assert.equal(C.foldLedger(pup.ledger, "d-b").balance, 5);
  // A paused pup isn't clicked.
  pup.settings.paused = true; C.touchMember(pup, at("2026-03-01T10:04"));
  syncBoth(owner, pup, at("2026-03-01T10:05"));
  assert.match(C.sendNote(owner, { clicks: 1 }, O("2026-03-01T10:06")).errors[0].message, /taking a break/);
  assert.ok(C.sendNote(owner, { text: "Rest well" }, O("2026-03-01T10:06")).ok, "plain notes still work");
  // Backups keep clicks; a broken click count is refused.
  const back = JSON.parse(JSON.stringify(C.serializeBackup(owner, 1)));
  assert.ok(C.parseBackup(JSON.stringify(back), O("2026-03-01T10:07")).ok);
  back.data.notes.find((n) => n.clicks).clicks = 99;
  assert.equal(C.parseBackup(JSON.stringify(back), O("2026-03-01T10:07")).ok, false);
});

test("self-clicks cost the agreed price; the owner sets nothing alone; solo self-clicks are free", () => {
  const { owner, pup } = ownerPup();
  assert.match(C.canSelfClick(pup, at("2026-03-01T10:00")).reason, /Agree a self-click price/);
  assert.equal(C.canSelfClick(owner, at("2026-03-01T10:00")).ok, false);
  C.sendNote(owner, { text: "Treat", points: 12 }, O("2026-03-01T10:00"));
  const g = C.saveAgreement(owner, null, { kind: "selfclick", title: "Self-clicks", points: 5 }, O("2026-03-01T10:01")).agreement;
  syncBoth(owner, pup, at("2026-03-01T10:02"));
  assert.equal(C.canSelfClick(pup, at("2026-03-01T10:03")).ok, false, "not agreed by the pup yet");
  C.respondAgreement(pup, g.id, true, P("2026-03-01T10:03"));
  syncBoth(owner, pup, at("2026-03-01T10:04"));
  assert.equal(C.canSelfClick(pup, at("2026-03-01T10:05")).cost, 5);
  assert.ok(C.selfClick(pup, P("2026-03-01T10:05")).ok);
  assert.ok(C.selfClick(pup, P("2026-03-01T10:06")).ok);
  assert.equal(C.foldLedger(pup.ledger, "d-b").balance, 2);
  assert.match(C.selfClick(pup, P("2026-03-01T10:07")).errors[0].message, /need 3 more/);
  syncBoth(owner, pup, at("2026-03-01T10:08"));
  assert.equal(C.foldLedger(owner.ledger, "d-b").balance, 2, "the owner sees the spend");
  // Withdrawing the agreement stops it.
  C.respondAgreement(pup, g.id, false, P("2026-03-01T10:09"));
  assert.equal(C.canSelfClick(pup, at("2026-03-01T10:10")).ok, false);
  // On your own it's free and nothing is charged.
  const solo = C.createState({ now: at("2026-03-01T09:00"), deviceId: "d-s", empty: true });
  const r = C.selfClick(solo, as("d-s", "2026-03-01T10:00"));
  assert.ok(r.ok); assert.equal(r.cost, 0); assert.equal(solo.ledger.length, 0);
});

test("a pup's self-click price follows them: no free self-clicks as a switch with someone else (2.18.5)", () => {
  const { owner, pup } = ownerPup(); // the pup is d-b, the owner d-a
  owner.profile.name = "Alex"; C.touchMember(owner, at("2026-03-01T09:03"));
  syncBoth(owner, pup, at("2026-03-01T09:04"));
  // The same person (d-b) paired as equals with a friend (d-c): both lead there.
  const sw = C.createState({ now: at("2026-03-01T09:00"), deviceId: "d-b", empty: true });
  const friend = C.createState({ now: at("2026-03-01T09:00"), deviceId: "d-c", empty: true });
  sw.partner = { deviceId: "d-c", name: "C", role: "participant", pairedAt: 1 };
  friend.partner = { deviceId: "d-b", name: "B", role: "participant", pairedAt: 1 };
  assert.equal(C.roles(sw).mode, "equal");
  const mine = [pup, sw];
  // Without the other relationship they'd agree a price here, like a pup (2.24.0; it was free before)…
  for (const others of [undefined, [sw]]) assert.match(C.canSelfClick(sw, at("2026-03-01T10:00"), others).reason, /^Agree a self-click price with/);
  // …but they're Alex's pup and no price is agreed yet: no self-clicks anywhere.
  let c = C.canSelfClick(sw, at("2026-03-01T10:00"), mine);
  assert.equal(c.ok, false); assert.match(c.reason, /Alex's pup.*agree a price/);
  assert.equal(C.selfClick(sw, as("d-b", "2026-03-01T10:00"), mine).ok, false);
  // Even an equal relationship's own cheaper price doesn't open a back door.
  const cheap = C.saveAgreement(sw, null, { kind: "selfclick", title: "Self-clicks", points: 1 }, as("d-b", "2026-03-01T10:01")).agreement;
  syncBoth(sw, friend, at("2026-03-01T10:02"));
  C.respondAgreement(friend, cheap.id, true, as("d-c", "2026-03-01T10:02"));
  syncBoth(sw, friend, at("2026-03-01T10:03"));
  C.sendNote(friend, { text: "Here", points: 20 }, as("d-c", "2026-03-01T10:03"));
  syncBoth(sw, friend, at("2026-03-01T10:04"));
  assert.equal(C.canSelfClick(sw, at("2026-03-01T10:05")).cost, 1, "on its own the switch price would apply");
  assert.equal(C.canSelfClick(sw, at("2026-03-01T10:05"), mine).ok, false);
  // Once Alex and the pup agree a price, the pup clicks themselves with Alex, paying there.
  C.sendNote(owner, { text: "Treat", points: 10 }, O("2026-03-01T10:06"));
  const g = C.saveAgreement(owner, null, { kind: "selfclick", title: "Self-clicks", points: 4 }, O("2026-03-01T10:06")).agreement;
  syncBoth(owner, pup, at("2026-03-01T10:07"));
  C.respondAgreement(pup, g.id, true, P("2026-03-01T10:07"));
  syncBoth(owner, pup, at("2026-03-01T10:08"));
  c = C.canSelfClick(sw, at("2026-03-01T10:09"), mine);
  assert.equal(c.ok, false); assert.equal(c.heldBy, "d-a"); assert.match(c.reason, /click yourself with Alex/);
  assert.equal(C.canSelfClick(pup, at("2026-03-01T10:09"), mine).cost, 4, "in the owner's relationship: the agreed price");
  assert.ok(C.selfClick(pup, P("2026-03-01T10:09"), mine).ok);
  assert.equal(C.foldLedger(pup.ledger, "d-b").balance, 6);
  assert.equal(sw.ledger.filter((e) => String(e.id).startsWith("l-sc")).length, 0, "nothing charged or given in the switch relationship");
  // Being an owner elsewhere doesn't limit anyone: only being a pup does.
  const lead = C.createState({ now: at("2026-03-01T09:00"), deviceId: "d-b", empty: true });
  lead.partner = { deviceId: "d-e", name: "E", role: "participant", pairedAt: 1 };
  lead.profile.role = "organizer";
  lead.members = { "d-e": { name: "E", role: "participant", updatedAt: 1 } };
  assert.deepEqual(C.roles(lead), { mode: "owner-pup", owner: "d-b", pup: "d-e" });
  assert.equal(C.canSelfClick(sw, at("2026-03-01T10:10"), [sw, lead]).ok, true);
  // On their own (no partner here) the owner's rule follows them too.
  const solo = C.createState({ now: at("2026-03-01T09:00"), deviceId: "d-b", empty: true });
  assert.equal(C.canSelfClick(solo, at("2026-03-01T10:10"), [solo, pup]).ok, false);
});

test("live alerts: what this phone did for the partner in the last day, once each", () => {
  const { owner, pup } = ownerPup();
  owner.profile.name = "Alex";
  C.sendNote(owner, { clicks: 2, text: "Good" }, O("2026-03-01T10:00"));
  C.sendNote(owner, { text: "Proud of you", emoji: "💖", points: 3 }, O("2026-03-01T10:01"));
  const t = C.addTask(owner, task("Fetch"), O("2026-03-01T10:02"));
  assert.ok(t.ok);
  C.saveAgreement(owner, null, { kind: "selfclick", title: "Self-clicks", points: 2 }, O("2026-03-01T10:03"));
  C.addCheckin(owner, { color: "green" }, O("2026-03-01T10:04"));
  C.addCheckin(owner, { color: "yellow", private: true }, O("2026-03-01T10:05"));
  const alerts = C.alertsFor(owner, "d-b", at("2026-03-01T10:10"));
  const kinds = alerts.map((x) => x.kind).sort();
  assert.deepEqual(kinds, ["agreement", "click", "gift", "task"]);
  const click = alerts.find((x) => x.kind === "click");
  assert.equal(click.title, "🔔 Alex clicked you ×2"); assert.equal(click.text, "Good");
  const gift = alerts.find((x) => x.kind === "gift");
  assert.equal(gift.title, "🦴 Alex gave you 3 pts"); assert.equal(gift.text, "Proud of you");
  assert.equal(new Set(alerts.map((x) => x.id)).size, alerts.length, "ids are unique");
  // They travel with the sync payload, and expire after a day.
  assert.equal(C.syncPayload(owner, at("2026-03-01T10:10")).alerts.length, alerts.length);
  assert.equal(C.alertsFor(owner, "d-b", at("2026-03-02T10:11")).length, 0);
  // The pup's side: a request, then red.
  syncBoth(owner, pup, at("2026-03-01T10:11"));
  C.sendRequest(pup, { kind: "permission", text: "Stay up?" }, P("2026-03-01T10:12"));
  C.addCheckin(pup, { color: "red" }, P("2026-03-01T10:13"));
  const fromPup = C.alertsFor(pup, "d-a", at("2026-03-01T10:14")).map((x) => x.title);
  assert.ok(fromPup.some((x) => /asks/.test(x)) && fromPup.some((x) => /called red/.test(x)), fromPup.join());
  // A completed repeating task's next occurrence isn't announced as new.
  syncBoth(owner, pup, at("2026-03-01T10:15"));
  const rep = C.addTask(owner, { ...task("Walk"), repeat: { freq: "daily" } }, O("2026-03-01T10:16")).task;
  syncBoth(owner, pup, at("2026-03-01T10:17"));
  C.completeTask(owner, rep.id, O("2026-03-01T20:30"));
  const walks = C.alertsFor(owner, "d-b", at("2026-03-01T20:31")).filter((x) => x.kind === "task" && x.text === "Walk");
  assert.equal(walks.length, 1);
});

test("sync format v6: older and newer partners get a clear message", () => {
  const { a } = linked();
  const p = JSON.parse(JSON.stringify(C.syncPayload(a, 1)));
  p.from = "d-b";
  assert.ok(C.validateSyncPayload(p).ok);
  assert.match(C.validateSyncPayload({ ...p, format: "pup-tracker-sync-v5" }).errors[0], /older version/);
  assert.match(C.validateSyncPayload({ ...p, format: "pup-tracker-sync-v7" }).errors[0], /newer version/);
});

// ------------------------------------------------------------ countdown reminders and missed tasks (v1.7)

test("countdown: reminders 1 hour, 30 and 10 minutes before and when due, sharing one notification", () => {
  const s = emptyState();
  const t = addT(s, { title: "Walk", due: "2026-03-02T08:00" });
  const r = C.computeReminders(s, at("2026-03-01T12:00"));
  assert.deepEqual(r.map((x) => x.at), ["07:00", "07:30", "07:50", "08:00"].map((h) => at("2026-03-02T" + h)));
  assert.deepEqual(r.map((x) => x.id), [t.id + "_60", t.id + "_30", t.id + "_10", t.id]);
  assert.ok(r.every((x) => x.task === t.id), "all point at the task (one notification, Done works)");
  assert.equal(r[0].text, "You have a task due in 1 hour 🐾");
  assert.deepEqual(C.computeReminders(s, at("2026-03-02T07:40")).map((x) => x.at), [at("2026-03-02T07:50"), at("2026-03-02T08:00")], "passed steps are skipped");
  s.settings.leadMinutes = 1440;
  assert.equal(C.computeReminders(s, at("2026-03-01T07:00")).length, 5, "a lead time over an hour is added to the countdown");
  assert.equal(C.computeReminders(s, at("2026-03-01T07:00")).filter((x) => x.kind === "missed").length, 0, "no missed notice without the agreement");
});

function missedSetup() {
  const { owner, pup } = ownerPup();
  C.sendNote(owner, { text: "Treat", points: 12 }, O("2026-03-01T10:00"));
  const g = C.saveAgreement(owner, null, { kind: "missed", title: "Missed tasks", points: 5 }, O("2026-03-01T10:01")).agreement;
  syncBoth(owner, pup, at("2026-03-01T10:02"));
  assert.equal(C.missedAgreement(pup, at("2026-03-01T10:02")), null, "not before the pup agrees");
  C.respondAgreement(pup, g.id, true, P("2026-03-01T10:03"));
  syncBoth(owner, pup, at("2026-03-01T10:04"));
  return { owner, pup, g };
}

test("missed tasks: a minute after the deadline the task locks and the agreed points come off", () => {
  const { owner, pup } = missedSetup();
  const old = C.addTask(owner, { ...task("Before the agreement"), due: "2026-03-01T09:00" }, O("2026-03-01T10:05")).task;
  const t = C.addTask(owner, task("Fetch"), O("2026-03-01T10:05")).task;
  syncBoth(owner, pup, at("2026-03-01T10:06"));
  // The pup's phone schedules the countdown and the missed notice; the owner's phone, one reminder and the notice.
  const pr = C.computeReminders(pup, at("2026-03-01T18:00"));
  assert.deepEqual(pr.filter((x) => x.task === t.id).map((x) => x.id), [t.id + "_60", t.id + "_30", t.id + "_10", t.id, t.id + "_miss"]);
  assert.equal(pr.find((x) => x.id === t.id + "_miss").at, at("2026-03-01T20:01"));
  const or = C.computeReminders(owner, at("2026-03-01T18:00")).filter((x) => x.task === t.id);
  assert.deepEqual(or.map((x) => x.id), [t.id, t.id + "_miss"]);
  assert.match(or[1].text, /missed a task \(−5 pts\)/);
  assert.deepEqual(C.processMissed(pup, P("2026-03-01T20:00:30")), [], "a minute's grace");
  const missed = C.processMissed(pup, P("2026-03-01T20:01"));
  assert.equal(missed.length, 1, "only the task due after the agreement");
  assert.equal(missed[0].id, "l-miss-" + t.id);
  assert.equal(C.foldLedger(pup.ledger, "d-b").balance, 7);
  assert.equal(C.completeTask(pup, t.id, P("2026-03-01T20:02")).reason, "missed", "locked");
  assert.deepEqual(C.visibleTasks(pup).missed.map((x) => x.id), [t.id]);
  assert.ok(C.visibleTasks(pup).open.some((x) => x.id === old.id), "tasks due before the agreement stay open");
  // The owner's phone sees the same, and doesn't record it a second time.
  syncBoth(owner, pup, at("2026-03-01T20:03"));
  assert.deepEqual(C.processMissed(owner, O("2026-03-01T20:04")), []);
  assert.equal(C.foldLedger(owner.ledger, "d-b").balance, 7);
  const alert = C.alertsFor(pup, "d-a", at("2026-03-01T20:05")).find((x) => x.kind === "missed");
  assert.equal(alert.title, "⏰ Wren missed a task".replace("Wren", pup.profile.name));
  // Only the owner forgives: the points come back, the task opens again and is never missed twice.
  assert.equal(C.forgiveMiss(pup, t.id, P("2026-03-01T20:06")).ok, false);
  assert.ok(C.forgiveMiss(owner, t.id, O("2026-03-01T20:06")).ok);
  syncBoth(owner, pup, at("2026-03-01T20:07"));
  assert.equal(C.foldLedger(pup.ledger, "d-b").balance, 12);
  assert.deepEqual(C.processMissed(pup, P("2026-03-01T20:08")), []);
  assert.ok(C.completeTask(pup, t.id, P("2026-03-01T20:09")).ok, "done late after being forgiven");
  assert.equal(C.foldLedger(pup.ledger, "d-b").balance, 22);
  // Backups with missed entries are valid.
  assert.ok(C.validateData(JSON.parse(C.serializeState(pup))).ok);
});

test("missed tasks: done in time on the other phone wins; routines move on; never below zero", () => {
  const { owner, pup } = missedSetup();
  const t = C.addTask(owner, task("Sit"), O("2026-03-01T10:05")).task;
  const r = C.addTask(owner, { ...task("Water bowl"), points: 3, repeat: { freq: "daily" } }, O("2026-03-01T10:05")).task;
  syncBoth(owner, pup, at("2026-03-01T10:06"));
  C.completeTask(pup, t.id, P("2026-03-01T19:59"));       // not synced yet...
  const onOwner = C.processMissed(owner, O("2026-03-01T20:05")); // ...so the owner's phone thinks both were missed
  assert.equal(onOwner.length, 2);
  assert.ok(owner.tasks.some((x) => !x.deleted && x.seriesId === r.seriesId && x.due === "2026-03-02T20:00"), "the routine's next one is ready");
  syncBoth(owner, pup, at("2026-03-01T20:06"));
  for (const s of [owner, pup]) {
    const f = C.foldLedger(s.ledger, "d-b");
    assert.ok(f.done.has(t.id) && !f.failed.has(t.id), "completed before the deadline: not missed");
    assert.ok(f.failed.has(r.id));
    assert.equal(f.balance, 12 + 10 - 5);
  }
  // Points never go below zero, but the task still counts as missed.
  const { owner: o2, pup: p2 } = ownerPup();
  const g2 = C.saveAgreement(o2, null, { kind: "missed", title: "Missed", points: 5 }, O("2026-03-01T10:01")).agreement;
  syncBoth(o2, p2, at("2026-03-01T10:02")); C.respondAgreement(p2, g2.id, true, P("2026-03-01T10:03")); syncBoth(o2, p2, at("2026-03-01T10:04"));
  const t2 = C.addTask(o2, task("Down"), O("2026-03-01T10:05")).task;
  syncBoth(o2, p2, at("2026-03-01T10:06"));
  const m = C.processMissed(p2, P("2026-03-01T20:01"));
  assert.equal(m[0].points, 0);
  assert.equal(C.foldLedger(p2.ledger, "d-b").balance, 0);
  assert.ok(C.foldLedger(p2.ledger).failed.has(t2.id));
});

test("missed tasks: excused while paused or after a yellow/red check-in; withdrawing stops it; equals are never charged", () => {
  const { owner, pup, g } = missedSetup();
  const t = C.addTask(owner, task("Heel"), O("2026-03-01T10:05")).task;
  syncBoth(owner, pup, at("2026-03-01T10:06"));
  C.addCheckin(pup, { color: "yellow" }, P("2026-03-01T15:00"));
  syncBoth(owner, pup, at("2026-03-01T15:01"));
  assert.ok(!C.computeReminders(pup, at("2026-03-01T16:00")).some((x) => x.kind === "missed"), "no missed notice after yellow");
  assert.deepEqual(C.processMissed(owner, O("2026-03-01T20:05")), []);
  syncBoth(owner, pup, at("2026-03-01T20:06"));
  assert.deepEqual(C.processMissed(pup, P("2026-03-02T20:05")), [], "excused once means excused");
  assert.ok(C.completeTask(pup, t.id, P("2026-03-02T20:06")).ok, "still open, can be done late");
  // Paused.
  const t2 = C.addTask(owner, { ...task("Stay"), due: "2026-03-03T20:00" }, O("2026-03-02T21:00")).task;
  pup.settings.paused = true; C.touchMember(pup, at("2026-03-03T09:00"));
  syncBoth(owner, pup, at("2026-03-03T09:01"));
  assert.deepEqual(C.processMissed(owner, O("2026-03-03T20:05")), []);
  assert.ok(C.foldLedger(owner.ledger).handled.has(t2.id));
  // Withdrawn: nothing is missed any more.
  pup.settings.paused = false; C.touchMember(pup, at("2026-03-04T09:00"));
  C.respondAgreement(pup, g.id, false, P("2026-03-04T09:00"));
  const t3 = C.addTask(owner, { ...task("Come"), due: "2026-03-04T20:00" }, O("2026-03-04T09:01")).task;
  syncBoth(owner, pup, at("2026-03-04T09:02"));
  assert.deepEqual(C.processMissed(owner, O("2026-03-04T20:05")), []);
  assert.ok(!C.foldLedger(owner.ledger).handled.has(t3.id));
  // Equals have no single person to charge.
  const { a, b } = linked();
  const ga = C.saveAgreement(a, null, { kind: "missed", title: "Missed", points: 5 }, as("d-a", "2026-03-01T10:01")).agreement;
  syncBoth(a, b, at("2026-03-01T10:02")); C.respondAgreement(b, ga.id, true, as("d-b", "2026-03-01T10:03")); syncBoth(a, b, at("2026-03-01T10:04"));
  C.addTask(a, task("Shared"), as("d-a", "2026-03-01T10:05"));
  assert.deepEqual(C.processMissed(a, as("d-a", "2026-03-01T20:05")), []);
  // On your own you can agree with yourself.
  const solo = emptyState();
  C.saveAgreement(solo, null, { kind: "missed", title: "Keep me honest", points: 2 }, ctx("2026-03-01T09:01"));
  addT(solo, { title: "Stretch", due: "2026-03-01T12:00", points: 4 }, "2026-03-01T09:02");
  assert.equal(C.processMissed(solo, ctx("2026-03-01T12:01")).length, 1);
});

// ------------------------------------------------------------ proof: photos and voice recordings (v1.8)

const PH = (n) => "ph-photo" + String(n).padStart(6, "0");
const AU = "au-voice000001";

test("proof: the pup hands in photos and a recording; the owner approves and the points arrive", () => {
  const { owner, pup } = ownerPup();
  const t = C.addTask(owner, { ...task("Tidy the room"), proof: { photos: 2, voice: true } }, O("2026-03-01T10:00")).task;
  assert.deepEqual(t.proof, { photos: 2, voice: true });
  assert.equal(C.proofLabel(t.proof), "2 photos + a voice recording");
  syncBoth(owner, pup, at("2026-03-01T10:01"));
  // The pup can't just tick it, and the reminders have no "Done" button.
  assert.equal(C.completeTask(pup, t.id, P("2026-03-01T11:00")).reason, "proof");
  assert.ok(C.computeReminders(pup, at("2026-03-01T12:00")).filter((x) => x.task === t.id).every((x) => x.proof));
  // Everything asked for has to be there.
  assert.match(C.submitProof(pup, t.id, { photos: [PH(1)] }, P("2026-03-01T11:00")).errors[0].message, /one more photo/);
  assert.match(C.submitProof(pup, t.id, { photos: [PH(1), PH(2)] }, P("2026-03-01T11:00")).errors[0].message, /voice/);
  assert.equal(C.submitProof(owner, t.id, { photos: [PH(1), PH(2)], audio: AU }, O("2026-03-01T11:00")).ok, false, "the owner doesn't hand in");
  const r = C.submitProof(pup, t.id, { photos: [PH(1), PH(2), "../etc"], audio: AU, note: "All done!" }, P("2026-03-01T11:00"));
  assert.ok(r.ok);
  assert.equal(r.completed, false);
  assert.deepEqual(r.submission.photos, [PH(1), PH(2)], "only proper file ids");
  assert.equal(C.submitProof(pup, t.id, { photos: [PH(3), PH(4)], audio: AU }, P("2026-03-01T11:01")).ok, false, "one at a time");
  // Handed in: no more nudges, and the owner is told.
  assert.equal(C.computeReminders(pup, at("2026-03-01T11:02")).filter((x) => x.task === t.id).length, 0);
  const alert = C.alertsFor(pup, "d-a", at("2026-03-01T11:02")).find((x) => x.kind === "proof");
  assert.match(alert.title, /handed in a task/);
  syncBoth(owner, pup, at("2026-03-01T11:03"));
  const waiting = C.proofToReview(owner, "d-a");
  assert.equal(waiting.length, 1);
  assert.deepEqual(C.proofMediaIds(waiting), [PH(1), PH(2), AU]);
  assert.equal(C.proofToReview(pup, "d-b").length, 0, "the pup can't approve their own");
  assert.equal(C.reviewProof(pup, waiting[0].id, true, {}, P("2026-03-01T11:04")).ok, false);
  const ok = C.reviewProof(owner, waiting[0].id, true, { reply: "Good pup" }, O("2026-03-01T11:05"));
  assert.ok(ok.ok);
  assert.equal(ok.points, 10);
  syncBoth(owner, pup, at("2026-03-01T11:06"));
  assert.equal(C.foldLedger(pup.ledger, "d-b").balance, 10);
  assert.ok(C.isDone(pup, t.id));
  assert.equal(C.latestSubmission(pup, t.id).status, "approved");
  const back = C.alertsFor(owner, "d-b", at("2026-03-01T11:07")).find((x) => x.kind === "proof-answer");
  assert.match(back.title, /approved your proof/);
  assert.match(back.text, /Good pup/);
  // Files are kept while recent, then let go.
  assert.ok(C.proofKeepIds(pup, at("2026-03-02T00:00")).includes(AU));
  assert.equal(C.proofKeepIds(pup, at("2026-04-15T00:00")).length, 0);
  // With more partners, one folder holds every relationship's files: keep them all, not only the open one's (2.24.3).
  const other = C.createState({ now: at("2026-03-01T09:00"), deviceId: "d-b", empty: true });
  const all = C.proofKeepIdsAll([other, pup, null], at("2026-03-02T00:00"));
  assert.ok(all.includes(PH(1)) && all.includes(AU), "the photos sent to another partner stay");
  assert.deepEqual(C.proofKeepIdsAll([other], at("2026-03-02T00:00")), []);
  assert.ok(C.validateData(JSON.parse(C.serializeState(pup))).ok);
});

test("proof: sent back with a reason, handed in again; withdrawing; the owner may tick it directly", () => {
  const { owner, pup } = ownerPup();
  const t = C.addTask(owner, { ...task("Affirmations"), proof: { photos: 0, voice: true } }, O("2026-03-01T10:00")).task;
  syncBoth(owner, pup, at("2026-03-01T10:01"));
  const s1 = C.submitProof(pup, t.id, { audio: AU }, P("2026-03-01T10:02")).submission;
  syncBoth(owner, pup, at("2026-03-01T10:03"));
  assert.ok(C.reviewProof(owner, s1.id, false, { reply: "Say all three, slowly" }, O("2026-03-01T10:04")).ok);
  syncBoth(owner, pup, at("2026-03-01T10:05"));
  assert.equal(C.latestSubmission(pup, t.id).status, "returned");
  assert.equal(C.latestSubmission(pup, t.id).reply, "Say all three, slowly");
  assert.ok(!C.isDone(pup, t.id));
  assert.match(C.alertsFor(owner, "d-b", at("2026-03-01T10:06")).find((x) => x.kind === "proof-answer").title, /sent a task back/);
  const s2 = C.submitProof(pup, t.id, { audio: "au-voice000002" }, P("2026-03-01T10:07")).submission;
  assert.ok(C.withdrawProof(pup, s2.id, P("2026-03-01T10:08")).ok);
  assert.equal(C.withdrawProof(owner, s2.id, O("2026-03-01T10:08")).ok, false);
  const s3 = C.submitProof(pup, t.id, { audio: "au-voice000003" }, P("2026-03-01T10:09")).submission;
  syncBoth(owner, pup, at("2026-03-01T10:10"));
  // The owner saw it in person: ticking it approves what was handed in.
  assert.ok(C.completeTask(owner, t.id, O("2026-03-01T10:11")).ok);
  assert.equal(owner.submissions.find((x) => x.id === s3.id).status, "approved");
  syncBoth(owner, pup, at("2026-03-01T10:12"));
  assert.equal(C.foldLedger(pup.ledger, "d-b").balance, 10);
  assert.equal(C.reviewProof(owner, s3.id, true, {}, O("2026-03-01T10:13")).ok, false, "already checked");
});

test("proof: on your own, handing in completes the task; as equals the other person checks", () => {
  const solo = emptyState();
  const t = addT(solo, { title: "Clean desk", due: "2026-03-01T20:00", points: 5, proof: { photos: 1, voice: false } });
  assert.equal(C.completeTask(solo, t.id, ctx("2026-03-01T10:00")).reason, "proof");
  const r = C.submitProof(solo, t.id, { photos: [PH(1)] }, ctx("2026-03-01T10:00"));
  assert.ok(r.ok && r.completed);
  assert.equal(C.foldLedger(solo.ledger).balance, 5);

  const { a, b } = linked();
  const e = C.addTask(a, { ...task("Water plants"), proof: { photos: 1, voice: false } }, as("d-a", "2026-03-01T10:00")).task;
  syncBoth(a, b, at("2026-03-01T10:01"));
  const sub = C.submitProof(b, e.id, { photos: [PH(1)] }, as("d-b", "2026-03-01T10:02")).submission;
  assert.equal(C.reviewProof(b, sub.id, true, {}, as("d-b", "2026-03-01T10:03")).ok, false, "not your own");
  syncBoth(a, b, at("2026-03-01T10:04"));
  assert.ok(C.reviewProof(a, sub.id, true, {}, as("d-a", "2026-03-01T10:05")).ok);
  syncBoth(a, b, at("2026-03-01T10:06"));
  assert.equal(C.foldLedger(b.ledger, "d-b").balance, 10, "the points are for whoever did it");
});

test("proof: handed in by the deadline is never missed, even if the other phone recorded a miss first", () => {
  const { owner, pup } = missedSetup();
  const t = C.addTask(owner, { ...task("Make the bed"), proof: { photos: 1, voice: false } }, O("2026-03-01T10:05")).task;
  syncBoth(owner, pup, at("2026-03-01T10:06"));
  C.submitProof(pup, t.id, { photos: [PH(1)] }, P("2026-03-01T19:59"));
  assert.equal(C.computeReminders(pup, at("2026-03-01T19:59")).filter((x) => x.task === t.id).length, 0, "no missed notice either");
  // The owner's phone hasn't heard yet and records the miss.
  assert.equal(C.processMissed(owner, O("2026-03-01T20:02")).length, 1);
  assert.deepEqual(C.processMissed(pup, P("2026-03-01T20:02")), []);
  syncBoth(owner, pup, at("2026-03-01T20:05"));
  C.processMissed(owner, O("2026-03-01T20:06"));
  C.processMissed(pup, P("2026-03-01T20:06"));
  syncBoth(owner, pup, at("2026-03-01T20:07"));
  for (const s of [owner, pup]) {
    assert.ok(!C.foldLedger(s.ledger).failed.has(t.id), "the miss is cancelled");
    assert.equal(C.foldLedger(s.ledger, "d-b").balance, 12, "no points lost");
  }
  const sub = C.proofToReview(owner, "d-a")[0];
  assert.ok(C.reviewProof(owner, sub.id, true, {}, O("2026-03-01T21:00")).ok, "checked late, still fine");
  assert.equal(C.foldLedger(owner.ledger, "d-b").balance, 22);
  // A task with nothing handed in is still missed as before.
  const u = C.addTask(owner, { ...task("Fold laundry"), due: "2026-03-02T09:00", proof: { photos: 1, voice: false } }, O("2026-03-01T21:01")).task;
  syncBoth(owner, pup, at("2026-03-01T21:02"));
  assert.equal(C.processMissed(pup, P("2026-03-02T09:01")).length, 1);
  assert.equal(C.submitProof(pup, u.id, { photos: [PH(9)] }, P("2026-03-02T09:02")).ok, false, "locked after a miss");
});

test("proof: settings and hand-ins are validated", () => {
  const s = emptyState();
  assert.equal(C.validateTaskInput({ title: "x", due: "2026-03-01T10:00", proof: { photos: 9, voice: "yes" } }).value.proof.photos, 5, "clamped from the form");
  assert.equal(C.validateTaskInput({ title: "x", due: "2026-03-01T10:00", proof: { photos: 0, voice: false } }).value.proof, null);
  const t = addT(s, { title: "x", due: "2026-03-01T20:00", proof: { photos: 1, voice: false } });
  const data = JSON.parse(C.serializeState(s));
  data.tasks.find((x) => x.id === t.id).proof = { photos: 7, voice: false };
  assert.equal(C.validateData(data).ok, false);
  const d2 = JSON.parse(C.serializeState(s));
  d2.submissions = [{ id: "pf-1", taskId: t.id, title: "x", at: 1, by: DEV, photos: ["../../secret"], audio: "", note: "", status: "pending", reply: "", reviewedAt: 0, reviewedBy: "", updatedAt: 1, updatedBy: DEV, deleted: false }];
  assert.equal(C.validateData(d2).ok, false);
  d2.submissions[0].photos = [PH(1)];
  assert.ok(C.validateData(d2).ok);
});

// ------------------------------------------------------------ routines, training goals, sealed letters, reviews (v1.9)

const ROUTINE = (extra) => ({ title: "Morning", emoji: "🌅", days: [0, 1, 2, 3, 4, 5, 6], by: "09:00", bonus: 10, steps: [{ title: "Make the bed", points: 5 }, { title: "Water", points: 2, proof: { photos: 1, voice: false } }], ...extra });
const stepsOn = (s, key) => s.tasks.filter((t) => !t.deleted && t.routineId && t.due.startsWith(key));

test("routines: the owner sets one up; each day's steps become tasks on both phones, with the same ids", () => {
  const { owner, pup } = ownerPup();
  assert.equal(C.saveRoutine(pup, null, ROUTINE(), P("2026-03-01T07:00")).ok, false, "only the owner");
  assert.equal(C.saveRoutine(owner, null, ROUTINE({ steps: [] }), O("2026-03-01T07:00")).ok, false);
  assert.equal(C.saveRoutine(owner, null, ROUTINE({ days: [] }), O("2026-03-01T07:00")).ok, false);
  const r = C.saveRoutine(owner, null, ROUTINE(), O("2026-03-01T07:00")).routine;
  assert.equal(stepsOn(owner, "2026-03-01").length, 2, "today");
  assert.equal(stepsOn(owner, "2026-03-02").length, 2, "and tomorrow, so reminders are set");
  const water = stepsOn(owner, "2026-03-01").find((t) => t.title === "Water");
  assert.deepEqual(water.proof, { photos: 1, voice: false });
  assert.equal(water.assignee, "d-b");
  syncBoth(owner, pup, at("2026-03-01T07:01"));
  assert.equal(C.processRoutines(pup, P("2026-03-01T07:02")).changed, false, "the pup's phone makes the same steps, not new ones");
  assert.equal(C.visibleTasks(pup).open.length, 0, "steps aren't listed with the other tasks");
  const board = C.routineBoard(pup, at("2026-03-01T07:03"));
  assert.equal(board.length, 1);
  assert.deepEqual(board[0].steps.map((t) => t.title), ["Make the bed", "Water"]);
  assert.ok(C.completeTask(pup, board[0].steps[0].id, P("2026-03-01T07:05")).ok);
  assert.equal(C.completeTask(pup, board[0].steps[1].id, P("2026-03-01T07:05")).reason, "proof", "a step can need proof");
  // One countdown for the whole routine, without a Done button.
  const rem = C.computeReminders(pup, at("2026-03-01T07:06")).filter((x) => x.task && x.task.startsWith("rt-"));
  assert.ok(rem.length >= 2 && rem.every((x) => x.proof === true));
  assert.equal(new Set(rem.map((x) => x.task)).size, 2, "today's and tomorrow's");
  // Editing: a step removed goes from today's list unless something happened to it.
  C.saveRoutine(owner, r.id, { ...ROUTINE(), steps: [{ id: r.steps[0].id, title: "Make the bed", points: 5 }] }, O("2026-03-01T07:10"));
  syncBoth(owner, pup, at("2026-03-01T07:11"));
  C.processRoutines(pup, P("2026-03-01T07:12"));
  assert.deepEqual(stepsOn(pup, "2026-03-01").map((t) => t.title), ["Make the bed"]);
  assert.equal(C.foldLedger(pup.ledger, "d-b").balance, 5, "points already earned stay");
  C.deleteRoutine(owner, r.id, O("2026-03-01T07:20"));
  assert.equal(stepsOn(owner, "2026-03-02").length, 0, "deleting removes the steps still to come");
  assert.equal(stepsOn(owner, "2026-03-01").length, 1, "but keeps the one already done");
});

test("routines: a streak counts full days; days off don't break it; the bonus comes once at 7 days", () => {
  const s = emptyState(at("2026-03-01T06:00"));
  const r = C.saveRoutine(s, null, ROUTINE({ steps: [{ title: "Stretch", points: 1 }] }), ctx("2026-03-01T06:00")).routine;
  const doDay = (d) => {
    const when = `2026-03-${String(d).padStart(2, "0")}T08:00`;
    C.processRoutines(s, ctx(when));
    const step = stepsOn(s, when.slice(0, 10))[0];
    assert.ok(C.completeTask(s, step.id, ctx(when)).ok);
    return C.processRoutines(s, ctx(when));
  };
  for (let d = 1; d <= 3; d++) doDay(d);
  assert.equal(C.routineStreak(s, r, at("2026-03-04T07:00")).current, 3, "today not done yet doesn't break it");
  C.processRoutines(s, ctx("2026-03-04T07:00"));
  // March 4: not done, but a yellow check-in that day makes it a day off.
  C.addCheckin(s, { color: "yellow" }, ctx("2026-03-04T12:00"));
  for (let d = 5; d <= 8; d++) {
    const res = doDay(d);
    if (d < 8) assert.equal(res.bonuses.length, 0);
    else assert.deepEqual(res.bonuses.map((b) => [b.days, b.points]), [[7, 10]]);
  }
  assert.equal(C.routineStreak(s, r, at("2026-03-08T09:00")).current, 7);
  assert.equal(C.processRoutines(s, ctx("2026-03-08T10:00")).bonuses.length, 0, "paid once");
  assert.equal(C.foldLedger(s.ledger).balance, 7 + 10);
  // March 9 missed without a reason: the streak starts again.
  C.processRoutines(s, ctx("2026-03-09T08:00"));
  doDay(10);
  assert.equal(C.routineStreak(s, r, at("2026-03-10T09:00")).current, 1);
  assert.equal(C.routineStreak(s, r, at("2026-03-10T09:00")).best, 7);
});

test("routines: validated in backups and sync", () => {
  const s = emptyState();
  C.saveRoutine(s, null, ROUTINE(), ctx("2026-03-01T07:00"));
  const back = C.parseBackup(JSON.stringify(C.serializeBackup(s, 1)), ctx(1));
  assert.ok(back.ok, back.errors && back.errors.join("; "));
  assert.equal(back.data.routines.length, 1);
  assert.ok(back.data.tasks.some((t) => t.routineId));
  const bad = JSON.parse(JSON.stringify(C.serializeBackup(s, 1)));
  bad.data.routines[0].steps[0].id = "<script>";
  assert.equal(C.parseBackup(JSON.stringify(bad), ctx(1)).ok, false);
});

test("goals: stages in order, points to the pup, only the owner marks them; undo; editing keeps done stages", () => {
  const { owner, pup } = ownerPup();
  assert.equal(C.saveGoal(pup, null, { title: "Heel", stages: [{ title: "x" }] }, P("2026-03-01T10:00")).ok, false);
  assert.equal(C.saveGoal(owner, null, { title: "Heel", stages: [] }, O("2026-03-01T10:00")).ok, false);
  const g = C.saveGoal(owner, null, { title: "Heel", emoji: "🦮", stages: [{ title: "Indoors", points: 5 }, { title: "Outside", points: 10 }] }, O("2026-03-01T10:00")).goal;
  syncBoth(owner, pup, at("2026-03-01T10:01"));
  assert.equal(C.markStage(pup, g.id, P("2026-03-01T10:02")).ok, false, "the pup can't mark their own stage");
  const m = C.markStage(owner, g.id, O("2026-03-01T10:03"));
  assert.ok(m.ok); assert.equal(m.stage.title, "Indoors"); assert.equal(m.finished, false);
  assert.equal(C.foldLedger(owner.ledger, "d-b").balance, 5);
  // Editing: the done stage stays; the rest can change.
  C.saveGoal(owner, g.id, { title: "Heel well", stages: [{ title: "Outside, on a lead", points: 10 }, { title: "Off lead", points: 20 }] }, O("2026-03-01T10:04"));
  assert.deepEqual(C.findGoal(owner, g.id).stages.map((s) => [s.title, !!s.doneAt]), [["Indoors", true], ["Outside, on a lead", false], ["Off lead", false]]);
  C.undoStage(owner, g.id, O("2026-03-01T10:05"));
  assert.equal(C.foldLedger(owner.ledger, "d-b").balance, 0, "undo takes the points off");
  for (let i = 0; i < 3; i++) C.markStage(owner, g.id, O(`2026-03-01T10:1${i}`));
  assert.equal(C.foldLedger(owner.ledger, "d-b").balance, 35, "marking again after an undo pays again, once");
  assert.ok(C.goalFinished(C.findGoal(owner, g.id)));
  syncBoth(owner, pup, at("2026-03-01T10:20"));
  assert.ok(C.badges(pup, at("2026-03-01T10:21")).some((b) => b.goal && b.name === "Heel well" && b.earned), "a trophy");
  assert.ok(C.alertsFor(owner, "d-b", at("2026-03-01T10:21")).some((a) => /Goal reached/.test(a.title)));
  const back = C.parseBackup(JSON.stringify(C.serializeBackup(pup, 1)), ctx(1));
  assert.ok(back.ok, back.errors && back.errors.join("; "));
  assert.deepEqual(back.data.goals, pup.goals);
});

test("sealed letters: closed until the date (or a goal), opened only by the reader; the writer can change it until then", () => {
  const { owner, pup } = ownerPup();
  assert.equal(C.saveLetter(owner, null, { body: "", opensAt: "2026-03-05T09:00" }, O("2026-03-01T10:00")).ok, false);
  assert.equal(C.saveLetter(owner, null, { body: "Hi" }, O("2026-03-01T10:00")).ok, false, "needs a time or a goal");
  const l = C.saveLetter(owner, null, { title: "For later", body: "Proud of you.", opensAt: "2026-03-05T09:00" }, O("2026-03-01T10:00")).letter;
  assert.equal(l.to, "d-b");
  syncBoth(owner, pup, at("2026-03-01T10:01"));
  assert.ok(C.alertsFor(owner, "d-b", at("2026-03-01T10:02")).some((a) => /sealed a letter/.test(a.title)));
  const rem = C.computeReminders(pup, at("2026-03-01T10:02")).find((x) => x.id.startsWith("lt-"));
  assert.equal(rem.at, at("2026-03-05T09:00")); assert.equal(rem.kind, "info");
  assert.equal(C.openLetter(pup, l.id, P("2026-03-04T09:00")).ok, false, "still sealed");
  assert.equal(C.saveLetter(pup, l.id, { body: "x", opensAt: "2026-03-02T09:00" }, P("2026-03-04T09:00")).ok, false, "only the writer edits");
  assert.ok(C.saveLetter(owner, l.id, { title: "For later", body: "So proud of you.", opensAt: "2026-03-05T09:00" }, O("2026-03-04T09:00")).ok);
  syncBoth(owner, pup, at("2026-03-04T09:01"));
  assert.equal(C.openLetter(owner, l.id, O("2026-03-05T09:00")).ok, false, "the writer doesn't open it");
  assert.ok(C.openLetter(pup, l.id, P("2026-03-05T09:00")).ok);
  assert.equal(C.findLetter(pup, l.id).body, "So proud of you.");
  syncBoth(owner, pup, at("2026-03-05T09:01"));
  assert.equal(C.saveLetter(owner, l.id, { body: "late", opensAt: "2026-03-05T09:00" }, O("2026-03-05T09:02")).ok, false, "opened letters stay as they were");
  assert.ok(C.alertsFor(pup, "d-a", at("2026-03-05T09:02")).some((a) => /opened your letter/.test(a.title)));
  // Waiting for a goal.
  const g = C.saveGoal(owner, null, { title: "Sit", stages: [{ title: "Sit", points: 1 }] }, O("2026-03-05T10:00")).goal;
  const l2 = C.saveLetter(owner, null, { body: "You did it!", goalId: g.id }, O("2026-03-05T10:00")).letter;
  syncBoth(owner, pup, at("2026-03-05T10:01"));
  assert.equal(C.letterReady(pup, l2, at("2026-03-06T10:00")), false);
  C.markStage(owner, g.id, O("2026-03-06T10:00"));
  syncBoth(owner, pup, at("2026-03-06T10:01"));
  assert.ok(C.openLetter(pup, l2.id, P("2026-03-06T10:02")).ok);
  assert.ok(C.deleteLetter(pup, l2.id, P("2026-03-06T10:03")).ok, "the reader can remove it once opened");
  const back = C.parseBackup(JSON.stringify(C.serializeBackup(owner, 1)), ctx(1));
  assert.ok(back.ok, back.errors && back.errors.join("; "));
});

test("agreement reviews: due every few months; keeping one doesn't need anyone to agree again", () => {
  const { a, b } = linked();
  const g = C.saveAgreement(a, null, { kind: "rule", title: "Bedtime" }, as("d-a", "2026-03-01T10:00")).agreement;
  syncBoth(a, b, at("2026-03-01T10:01"));
  C.respondAgreement(b, g.id, true, as("d-b", "2026-03-01T10:02"));
  syncBoth(a, b, at("2026-03-01T10:03"));
  assert.equal(C.agreementsToReview(a, "d-a", at("2026-04-01T10:00")).length, 0);
  assert.equal(C.nextReviewAt(a, "d-a"), at("2026-03-01T10:00") + 90 * 86400000, "three months by default");
  assert.ok(C.computeReminders(a, at("2026-04-01T10:00")).some((x) => x.id.startsWith("review-") && x.kind === "info"));
  const later = at("2026-06-01T10:00");
  assert.equal(C.agreementsToReview(a, "d-a", later).length, 1);
  assert.ok(C.keepAgreement(a, g.id, as("d-a", "2026-06-01T10:00")).ok);
  assert.equal(C.agreementsToReview(a, "d-a", later).length, 0);
  assert.equal(C.agreementStatus(a, a.agreements[0], later).active, true, "still agreed by both");
  syncBoth(a, b, at("2026-06-01T10:01"));
  assert.equal(b.agreements[0].reviews["d-a"], at("2026-06-01T10:00"), "reviews travel to the partner");
  assert.equal(C.agreementsToReview(b, "d-b", later).length, 1, "each person reviews for themselves");
  C.setReviewPlan(b, 0, as("d-b", "2026-06-01T10:02"));
  syncBoth(a, b, at("2026-06-01T10:03"));
  assert.equal(a.reviewPlan.months, 0, "either person can change how often");
  assert.equal(C.agreementsToReview(b, "d-b", later).length, 0);
  assert.equal(C.setReviewPlan(a, 2, as("d-a", "2026-06-01T10:04")).ok, false);
  const back = C.parseBackup(JSON.stringify(C.serializeBackup(a, 1)), ctx(1));
  assert.ok(back.ok, back.errors && back.errors.join("; "));
  assert.deepEqual(back.data.agreements[0].reviews, a.agreements[0].reviews);
});

// ------------------------------------------------------------ several partners (the book)

test("an old single-partner save becomes a book, and a book round-trips", () => {
  const now = at("2026-12-05T10:00");
  const st = C.createState({ now, deviceId: "d-me" });
  st.partner = { deviceId: "d-alex", name: "Alex", role: "organizer", pairedAt: 1 };
  const res = C.loadBook(C.serializeState(st), null, { now });
  assert.equal(res.source, "v2");
  assert.deepEqual(res.book.order, ["d-alex"]);
  assert.equal(res.book.solo, null);
  const again = C.loadBook(C.serializeBook(res.book), null, { now });
  assert.equal(again.source, "book");
  assert.equal(C.bookStates(again.book)[0].tasks.length, st.tasks.length);
  // No partner: "Just me".
  const solo = C.loadBook(C.serializeState(C.createState({ now, deviceId: "d-me" })), null, { now });
  assert.deepEqual(solo.book.order, []);
  assert.ok(solo.book.solo);
  assert.equal(C.bookStates(solo.book)[0], solo.book.solo);
});

test("the first partner takes over Just me; later ones start empty with your profile and their own role", () => {
  const now = at("2026-12-05T10:00");
  const me = C.createState({ now, deviceId: "d-me" });
  me.profile.name = "Rex";
  const book = C.newBook(me);
  const alex = C.addRel(book, "d-alex", "participant", now);
  assert.equal(alex, me);
  assert.equal(alex.profile.role, "participant");
  assert.equal(book.solo, null);
  const sam = C.addRel(book, "d-sam", "organizer", now);
  assert.notEqual(sam, alex);
  assert.equal(sam.tasks.length, 0);
  assert.equal(sam.profile.name, "Rex");
  assert.equal(sam.profile.role, "organizer");
  assert.equal(alex.profile.role, "participant"); // roles stay per relationship
  assert.deepEqual(book.order, ["d-alex", "d-sam"]);
  assert.equal(C.addRel(book, "d-alex", "solo", now), alex); // pairing again keeps what you had
  assert.equal(C.addRel(book, "d-me", "solo", now), null);   // never yourself
  for (let i = 0; i < 10; i++) C.addRel(book, "d-p" + i, "solo", now);
  assert.equal(book.order.length, C.MAX_PARTNERS);
});

test("each relationship syncs only its own data", () => {
  const now = at("2026-12-05T10:00");
  const book = C.newBook(C.createState({ now, deviceId: "d-me" }));
  const alex = C.addRel(book, "d-alex", "participant", now);
  const sam = C.addRel(book, "d-sam", "organizer", now);
  alex.partner = { deviceId: "d-alex", name: "Alex", role: "organizer", pairedAt: 1 };
  sam.partner = { deviceId: "d-sam", name: "Sam", role: "participant", pairedAt: 1 };
  assert.ok(C.addTask(sam, { title: "Only for Sam", due: "2026-12-05T18:00", points: 5 }, { now, by: "d-me" }).ok);
  const toAlex = JSON.stringify(C.syncPayload(alex, now));
  assert.ok(!toAlex.includes("Only for Sam"));
  assert.ok(JSON.stringify(C.syncPayload(sam, now)).includes("Only for Sam"));
});

test("name and settings are shared across relationships, the role is not", () => {
  const now = at("2026-12-05T10:00");
  const book = C.newBook(C.createState({ now, deviceId: "d-me" }));
  const alex = C.addRel(book, "d-alex", "participant", now);
  const sam = C.addRel(book, "d-sam", "organizer", now);
  sam.partner = { deviceId: "d-sam", name: "Sam", role: "participant", pairedAt: 1 };
  alex.partner = { deviceId: "d-alex", name: "Alex", role: "organizer", pairedAt: 1 };
  alex.profile.name = "Biscuit"; alex.settings.paused = true;
  const changed = C.shareProfile(book, alex, now + 1);
  assert.deepEqual(changed, ["d-sam"]);
  assert.equal(sam.profile.name, "Biscuit");
  assert.equal(sam.settings.paused, true);
  assert.equal(sam.profile.role, "organizer");
  assert.equal(sam.members["d-me"].name, "Biscuit");
  assert.deepEqual(C.shareProfile(book, alex, now + 2), []); // nothing new: nobody to tell
});

test("unlinking one of several removes that relationship; the last one becomes Just me", () => {
  const now = at("2026-12-05T10:00");
  const book = C.newBook(C.createState({ now, deviceId: "d-me" }));
  const alex = C.addRel(book, "d-alex", "participant", now);
  C.addRel(book, "d-sam", "participant", now);
  alex.partner = { deviceId: "d-alex", name: "Alex", role: "organizer", pairedAt: 1 };
  C.removeRel(book, "d-sam", now);
  assert.deepEqual(book.order, ["d-alex"]);
  assert.equal(book.rels["d-sam"], undefined);
  assert.equal(book.solo, null);
  C.removeRel(book, "d-alex", now);
  assert.equal(book.solo, alex);
  assert.equal(alex.partner, null);
  assert.equal(alex.profile.role, "solo");
  assert.ok(alex.tasks.length > 0); // kept, as before
});

test("a saved book with a damaged relationship keeps the others", () => {
  const now = at("2026-12-05T10:00");
  const book = C.newBook(C.createState({ now, deviceId: "d-me" }));
  const alex = C.addRel(book, "d-alex", "solo", now);
  alex.partner = { deviceId: "d-alex", name: "Alex", role: "solo", pairedAt: 1 };
  const sam = C.addRel(book, "d-sam", "solo", now);
  sam.partner = { deviceId: "d-sam", name: "Sam", role: "solo", pairedAt: 1 };
  const obj = JSON.parse(C.serializeBook(book));
  obj.rels["d-sam"].partner.deviceId = "d-someone-else"; // doesn't match its slot
  const res = C.loadBook(JSON.stringify(obj), null, { now });
  assert.equal(res.source, "partial");
  assert.deepEqual(res.book.order, ["d-alex"]);
});

test("recent activity is kept for the chosen time; pause marks stay for streaks", () => {
  const now = at("2026-12-06T12:00");
  const st = C.createState({ now, deviceId: "d-me", empty: true });
  const H = 3600000;
  st.activity = [
    { id: "a1", at: now - 30 * 24 * H, by: "d-me", type: "paused", ref: "", text: "" },
    { id: "a2", at: now - 29 * 24 * H, by: "d-me", type: "resumed", ref: "", text: "" },
    { id: "a3", at: now - 2 * 24 * H, by: "d-me", type: "task-added", ref: "", text: "Old" },
    { id: "a4", at: now - 3 * H, by: "d-me", type: "task-added", ref: "", text: "New" }
  ];
  assert.equal(st.settings.activityKeep, "forever");
  assert.equal(C.pruneActivity(st, now), 0);
  assert.deepEqual(C.recentActivity(st, now).map((a) => a.id), ["a4", "a3", "a2", "a1"]);
  st.settings.activityKeep = "1d";
  assert.deepEqual(C.recentActivity(st, now).map((a) => a.id), ["a4"]);
  assert.equal(C.pruneActivity(st, now), 1); // a3 goes; the pause marks stay, hidden
  assert.deepEqual(st.activity.map((a) => a.id), ["a1", "a2", "a4"]);
  st.settings.activityKeep = "off";
  assert.deepEqual(C.recentActivity(st, now), []);
  C.pruneActivity(st, now);
  assert.deepEqual(st.activity.map((a) => a.id), ["a1", "a2"]);
  for (const k of Object.keys(C.ACTIVITY_KEEP)) {
    const v = C.validateData({ profile: st.profile, tasks: [], ledger: [], rewards: [], activity: [], settings: { ...st.settings, activityKeep: k } });
    assert.ok(v.ok, k);
  }
  assert.ok(!C.validateData({ profile: st.profile, tasks: [], ledger: [], rewards: [], activity: [], settings: { ...st.settings, activityKeep: "2y" } }).ok);
});

test("a partner's older activity merged back in is hidden again by the keep time", () => {
  const now = at("2026-12-06T12:00");
  const a = C.createState({ now, deviceId: "d-a", empty: true });
  const b = C.createState({ now, deviceId: "d-b", empty: true });
  a.partner = { deviceId: "d-b", name: "B", role: "participant", pairedAt: 1 };
  b.partner = { deviceId: "d-a", name: "A", role: "organizer", pairedAt: 1 };
  b.activity.push({ id: "old", at: now - 10 * 24 * 3600000, by: "d-b", type: "task-added", ref: "", text: "Old" });
  a.settings.activityKeep = "1w";
  const v = C.validateSyncPayload(JSON.parse(JSON.stringify(C.syncPayload(b, now))));
  assert.ok(v.ok);
  C.applyMerge(a, C.mergeShared(a, v.data), now);
  assert.equal(C.recentActivity(a, now).length, 0);
  C.pruneActivity(a, now);
  assert.equal(a.activity.length, 0);
  assert.equal(b.activity.length, 1); // the partner keeps theirs
});

test("each phone removes kind notes on its own, whoever sent them, and they don't come back (2.5.10)", () => {
  const { a, b } = linked();
  const n1 = C.sendNote(a, { text: "Good pup", points: 5 }, as("d-a", "2026-03-01T10:00")).note;
  const n2 = C.sendNote(b, { text: "Thank you" }, as("d-b", "2026-03-01T10:05")).note;
  syncBoth(a, b, at("2026-03-01T10:10"));
  const now = at("2026-03-01T10:20");
  assert.deepEqual(C.visibleNotes(b, now).map((n) => n.id), [n2.id, n1.id]);
  // B removes the note A sent: gone on B only.
  assert.ok(C.hideNote(b, n1.id).ok);
  assert.deepEqual(C.visibleNotes(b, now).map((n) => n.id), [n2.id]);
  syncBoth(a, b, at("2026-03-01T10:30"));
  assert.ok(C.visibleNotes(a, now).some((n) => n.id === n1.id), "A keeps the note it sent");
  assert.ok(!C.visibleNotes(b, now).some((n) => n.id === n1.id), "and it doesn't come back to B");
  C.pruneNotes(b, now);
  assert.ok(!b.notes.some((n) => n.id === n1.id));
  assert.equal(C.foldLedger(b.ledger).balance, 5, "bonus points stay");
  // A removes the note B sent it: B keeps its own copy.
  assert.ok(C.hideNote(a, n2.id).ok);
  syncBoth(a, b, at("2026-03-01T10:40"));
  assert.ok(C.visibleNotes(b, now).some((n) => n.id === n2.id), "B keeps the note A removed");
  // The removal is remembered across a restart.
  const back = C.loadState(C.serializeState(b), null, { now }).state;
  assert.deepEqual(back.hiddenNotes, [n1.id]);
  assert.equal(C.hideNote(b, "nope").ok, false);
});

test("notes removed here or past Keep for don't come back with a sync, even for a moment (2.7.1)", () => {
  const { a, b } = linked();
  const removed = C.sendNote(a, { text: "Clicks", clicks: 3 }, as("d-a", "2026-03-01T10:00")).note;
  const old = C.sendNote(a, { text: "Old" }, as("d-a", "2026-03-01T11:00")).note;
  syncBoth(a, b, at("2026-03-01T11:10"));
  assert.ok(C.hideNote(b, removed.id).ok);
  b.settings.notesKeep = "1d";
  const later = at("2026-03-03T09:00");
  const fresh = C.sendNote(a, { text: "New" }, as("d-a", "2026-03-03T08:55")).note;
  // What the app does when a partner's sync arrives: merge, then look for notes it hadn't got.
  const before = new Set(b.notes.map((n) => n.id));
  const v = C.validateSyncPayload(C.syncPayload(a, later));
  assert.ok(v.ok);
  C.applyMerge(b, C.mergeShared(b, v.data), later);
  const arrived = b.notes.filter((n) => !before.has(n.id)).map((n) => n.id);
  assert.deepEqual(arrived, [fresh.id], "only the really new note counts as new");
  assert.ok(!b.notes.some((n) => n.id === removed.id || n.id === old.id));
  assert.equal(a.notes.length, 3, "the partner keeps theirs");
});

test("kind notes are kept for the chosen time on this phone (2.5.10)", () => {
  const { a, b } = linked();
  const old = C.sendNote(a, { text: "Last week" }, as("d-a", "2026-03-01T10:00")).note;
  const fresh = C.sendNote(a, { text: "Today" }, as("d-a", "2026-03-08T09:00")).note;
  syncBoth(a, b, at("2026-03-08T09:30"));
  const now = at("2026-03-08T10:00");
  assert.equal(b.settings.notesKeep, "forever");
  assert.equal(C.visibleNotes(b, now).length, 2);
  b.settings.notesKeep = "1d";
  assert.deepEqual(C.visibleNotes(b, now).map((n) => n.id), [fresh.id]);
  assert.equal(C.pruneNotes(b, now), 1);
  syncBoth(a, b, at("2026-03-08T10:05"));
  assert.equal(C.visibleNotes(a, now).length, 2, "the partner keeps theirs");
  assert.deepEqual(C.visibleNotes(b, now).map((n) => n.id), [fresh.id], "merged back in, still hidden");
  assert.ok(old);
  // Saved settings survive a restart (and the background-check switch from 2.5.9 does too).
  b.settings.bgCheck = false;
  const back = C.loadState(C.serializeState(b), null, { now }).state;
  assert.equal(back.settings.notesKeep, "1d");
  assert.equal(back.settings.bgCheck, false);
  assert.ok(!C.validateData({ profile: b.profile, tasks: [], ledger: [], rewards: [], activity: [], settings: { ...b.settings, notesKeep: "2y" } }).ok);
});

test("2.5.11: the widgets' task-name switch is kept, on unless turned off", () => {
  const now = at("2026-03-08T10:00");
  const s = C.createState({ now });
  assert.equal(s.settings.widgetNames, true);
  s.settings.widgetNames = false;
  const back = C.loadState(C.serializeState(s), null, { now }).state;
  assert.equal(back.settings.widgetNames, false);
  assert.ok(!C.validateData({ profile: s.profile, tasks: [], ledger: [], rewards: [], activity: [], settings: { ...s.settings, widgetNames: "yes" } }).ok);
});

// ------------------------------------------------------------ several partners: whose task, what waits for you (2.6.0)

test("taskSide: a pup's tasks are theirs on the owner's phone and mine on the pup's; switches each have their own; alone it's mine", () => {
  const { owner, pup } = ownerPup();
  const t = C.addTask(owner, task("Walk"), O("2026-03-01T10:00")).task;
  syncBoth(owner, pup, at("2026-03-01T10:01"));
  assert.equal(C.taskSide(owner, t, "d-a"), "theirs");
  assert.equal(C.taskSide(pup, pup.tasks.find((x) => x.id === t.id), "d-b"), "mine");
  const { a } = linked();
  const e = C.addTask(a, task("Dishes"), as("d-a", "2026-03-01T10:00")).task;
  assert.equal(C.taskSide(a, e, "d-a"), "theirs", "A set it, so B does it");
  assert.equal(C.taskSide(a, e, "d-b"), "mine");
  const solo = C.createState({ now: 1, deviceId: "d-s", empty: true });
  assert.equal(C.taskSide(solo, addT(solo, {}), "d-s"), "mine");
});

test("todayCounts counts only the sides asked for", () => {
  const { owner, pup } = ownerPup();
  const t = C.addTask(owner, task("Walk"), O("2026-03-01T10:00")).task;
  syncBoth(owner, pup, at("2026-03-01T10:01"));
  const now = at("2026-03-01T12:00");
  assert.deepEqual(C.todayCounts(owner, now, "d-a", ["mine", "shared"]), { due: 0, done: 0 });
  assert.deepEqual(C.todayCounts(owner, now, "d-a", ["theirs"]), { due: 1, done: 0 });
  C.completeTask(pup, t.id, P("2026-03-01T11:00"));
  assert.deepEqual(C.todayCounts(pup, now, "d-b", ["mine"]), { due: 1, done: 1 });
  assert.deepEqual(C.todayCounts(pup, now, "d-b"), { due: 1, done: 1 });
});

test("attention lists what waits for this person: requests, proof, consequences, agreements, letters, late tasks, alerts", () => {
  const { owner, pup } = ownerPup();
  // The pup asks for something, hands in proof and checks in yellow; the owner sets a rule and seals a letter.
  const proofTask = C.addTask(owner, { ...task("Photo"), proof: { photos: 1, voice: false } }, O("2026-03-01T10:00")).task;
  const lateTask = C.addTask(owner, { ...task("Late one"), due: "2026-03-01T10:30" }, O("2026-03-01T10:00")).task;
  syncBoth(owner, pup, at("2026-03-01T10:01"));
  assert.ok(C.sendRequest(pup, { kind: "permission", text: "May I?" }, P("2026-03-01T10:05")).ok);
  assert.ok(C.submitProof(pup, proofTask.id, { photos: ["ph-abcdefgh1"] }, P("2026-03-01T10:06")).ok);
  assert.ok(C.addCheckin(pup, { color: "yellow" }, P("2026-03-01T10:07")).ok);
  assert.ok(C.saveAgreement(owner, null, { kind: "rule", title: "Bed by 11" }, O("2026-03-01T10:08")).ok);
  const l = C.saveLetter(owner, null, { body: "Proud of you", opensAt: "2026-03-01T10:20" }, O("2026-03-01T10:09"));
  assert.ok(l.ok);
  syncBoth(owner, pup, at("2026-03-01T10:10"));
  const now = at("2026-03-01T11:00");
  const kinds = (list) => list.map((x) => x.kind);
  const forOwner = C.attention(owner, "d-a", now);
  assert.deepEqual(kinds(forOwner), ["alert", "request", "proof"], "the owner answers, checks, and sees the yellow first");
  assert.equal(forOwner[0].color, "yellow");
  assert.equal(forOwner[0].tab, "connect");
  assert.ok(!forOwner.some((x) => x.kind === "late"), "the pup's late task isn't the owner's to do");
  const forPup = C.attention(pup, "d-b", now);
  assert.deepEqual(kinds(forPup), ["agreement", "letter", "late"], "the pup agrees, opens the letter, and does the late task");
  assert.equal(forPup.find((x) => x.kind === "late").id, lateTask.id);
  // Answered things drop off; the proof task isn't "late" while it waits to be checked.
  C.respondAgreement(pup, forPup[0].id, true, P("2026-03-01T11:01"));
  C.openLetter(pup, l.letter.id, P("2026-03-01T11:02"));
  assert.deepEqual(kinds(C.attention(pup, "d-b", at("2026-03-01T11:03"))), ["late"]);
  // A consequence given to the pup waits for them.
  const a = C.saveAgreement(owner, null, { kind: "consequence", title: "Lines", points: 0 }, O("2026-03-01T11:04")).agreement;
  syncBoth(owner, pup, at("2026-03-01T11:05"));
  C.respondAgreement(pup, a.id, true, P("2026-03-01T11:06"));
  C.addCheckin(pup, { color: "green" }, P("2026-03-01T11:06")); // never after a yellow
  syncBoth(owner, pup, at("2026-03-01T11:07"));
  assert.ok(C.giveConsequence(owner, a.id, {}, O("2026-03-01T11:08")).ok);
  syncBoth(owner, pup, at("2026-03-01T11:09"));
  assert.ok(kinds(C.attention(pup, "d-b", at("2026-03-01T11:10"))).includes("consequence"));
});

test("a plain click isn't a kind note: it notifies, isn't listed or recorded, and is gone after a day (2.8.1)", () => {
  const { a, b } = linked();
  const click = C.sendNote(a, { clicks: 2, text: "", emoji: "🐾" }, as("d-a", "2026-03-01T10:00")).note;
  const worded = C.sendNote(a, { clicks: 1, text: "Good pup", points: 3 }, as("d-a", "2026-03-01T10:01")).note;
  assert.ok(C.isPlainClick(click) && !C.isPlainClick(worded));
  assert.ok(!a.activity.some((x) => x.ref === click.id), "a plain click isn't in Recent activity");
  assert.ok(a.activity.some((x) => x.ref === worded.id), "a click with words is");
  // An older phone still records plain clicks: they're not shown.
  a.activity.push({ id: "a-old", at: at("2026-03-01T10:02"), by: "d-a", type: "clicked", ref: "x", text: "×3" });
  assert.ok(!C.recentActivity(a, at("2026-03-01T10:03")).some((x) => x.type === "clicked" && x.ref !== worded.id));
  // The partner's phone still gets it as an alert (the click sound and notification), but not in its notes.
  const alerts = C.alertsFor(a, "d-b", at("2026-03-01T10:05"));
  assert.ok(alerts.some((x) => x.id === "n:" + click.id && x.kind === "click"));
  syncBoth(a, b, at("2026-03-01T10:10"));
  assert.ok(b.notes.some((n) => n.id === click.id), "it travels to the partner");
  assert.deepEqual(C.visibleNotes(b, at("2026-03-01T10:11")).map((n) => n.id), [worded.id]);
  // Kept a day even when notes aren't kept, so a sync can't bring it back as new; then gone.
  b.settings.notesKeep = "off";
  C.pruneNotes(b, at("2026-03-01T12:00"));
  assert.ok(b.notes.some((n) => n.id === click.id));
  assert.ok(!b.notes.some((n) => n.id === worded.id), "kind notes follow Keep for");
  b.settings.notesKeep = "forever";
  C.pruneNotes(b, at("2026-03-02T10:30"));
  assert.ok(!b.notes.some((n) => n.id === click.id), "gone after a day");
  syncBoth(a, b, at("2026-03-02T10:40"));
  assert.ok(!b.notes.some((n) => n.id === click.id), "and a sync doesn't bring it back");
});

// ------------------------------------------------------------ messages (2.9)

test("messages: replies, reactions, unsend, seen and unread between two people (2.9)", () => {
  const { a, b } = linked();
  a.profile.name = "Ash"; b.profile.name = "Bee";
  const key = "p:d-b", keyB = "p:d-a";
  const m1 = C.sendChatMessage([a], key, { text: "Hi pup" }, as("d-a", "2026-03-01T10:00"));
  assert.ok(m1.ok && m1.changed[0] === a);
  syncBoth(a, b, at("2026-03-01T10:01"));
  const now = at("2026-03-01T10:02");
  assert.equal(C.unreadCount([b], keyB, "d-b", now), 1);
  const reply = C.sendChatMessage([b], keyB, { text: "Hello!", reply: { id: m1.note.id, name: "Ash", text: "Hi pup" } }, as("d-b", "2026-03-01T10:03"));
  assert.deepEqual(reply.note.reply, { id: m1.note.id, name: "Ash", text: "Hi pup" });
  assert.ok(!b.activity.some((x) => x.ref === reply.note.id), "a conversation isn't Recent activity");
  assert.equal(C.markChatSeen([b], keyB, as("d-b", "2026-03-01T10:03")).length, 1);
  assert.equal(C.unreadCount([b], keyB, "d-b", now), 0);
  assert.equal(C.markChatSeen([b], keyB, as("d-b", "2026-03-01T10:04")).length, 0, "nothing new: nothing to tell");
  assert.ok(C.reactTo([b], keyB, m1.note.id, "❤️", as("d-b", "2026-03-01T10:04")).ok);
  assert.equal(C.reactTo([b], keyB, m1.note.id, "🦄", as("d-b", "2026-03-01T10:04")).ok, false, "only the offered reactions");
  syncBoth(a, b, at("2026-03-01T10:05"));
  const items = C.chatItems([a], key, "d-a");
  assert.deepEqual(items.reactions.filter((r) => r.emoji).map((r) => [r.by, r.emoji]), [["d-b", "❤️"]]);
  assert.equal(C.chatMessages([a], key, "d-a", now).find((n) => n.id === reply.note.id).reply.text, "Hi pup");
  assert.deepEqual(C.seenBy([a], key, "d-a", at("2026-03-01T10:05")), [], "the newest message is theirs");
  C.sendChatMessage([a], key, { text: "Good" }, as("d-a", "2026-03-01T10:06"));
  syncBoth(a, b, at("2026-03-01T10:07"));
  assert.deepEqual(C.seenBy([a], key, "d-a", at("2026-03-01T10:07")), []);
  C.markChatSeen([b], keyB, as("d-b", "2026-03-01T10:08"));
  syncBoth(a, b, at("2026-03-01T10:09"));
  assert.deepEqual(C.seenBy([a], key, "d-a", at("2026-03-01T10:09")), ["d-b"]);
  // The same reaction again takes it back, and that travels too.
  assert.equal(C.reactTo([b], keyB, m1.note.id, "❤️", as("d-b", "2026-03-01T10:10")).emoji, "");
  syncBoth(a, b, at("2026-03-01T10:11"));
  assert.equal(C.chatItems([a], key, "d-a").reactions.filter((r) => r.emoji).length, 0);
  // A partner can't take back your message or change your reaction.
  assert.equal(C.unsendMessage([b], keyB, m1.note.id, as("d-b", "2026-03-01T10:12")).ok, false);
  b.reactions.push({ id: "x-fake", note: reply.note.id, chat: "", by: "d-a", name: "Ash", emoji: "😢", at: 1, updatedAt: at("2026-03-01T10:12"), updatedBy: "d-a", deleted: false });
  C.reactTo([a], key, reply.note.id, "👍", as("d-a", "2026-03-01T10:12"));
  const fakeId = a.reactions.find((r) => r.by === "d-a").id;
  b.reactions.find((r) => r.id === fakeId) ? Object.assign(b.reactions.find((r) => r.id === fakeId), { emoji: "😢", updatedAt: at("2026-03-01T11:00") }) : b.reactions.push({ ...a.reactions.find((r) => r.by === "d-a"), emoji: "😢", updatedAt: at("2026-03-01T11:00") });
  syncBoth(a, b, at("2026-03-01T10:13"));
  assert.equal(a.reactions.find((r) => r.id === fakeId).emoji, "👍", "your own reaction is yours alone");
  // Unsend: gone from both chats.
  assert.ok(C.unsendMessage([a], key, m1.note.id, as("d-a", "2026-03-01T10:14")).ok);
  syncBoth(a, b, at("2026-03-01T10:15"));
  assert.ok(!C.chatMessages([b], keyB, "d-b", at("2026-03-01T10:15")).some((n) => n.id === m1.note.id));
  // A reply survives a round trip through validation and a backup.
  const back = C.loadState(C.serializeState(b), null, { now: at("2026-03-01T10:16") }).state;
  assert.ok(back.notes.find((n) => n.id === reply.note.id).reply);
  assert.equal(back.chatStates.length, b.chatStates.length);
});

test("messages: a phone on an older version still gets plain notes, and loses nothing of ours (2.9)", () => {
  const { a, b } = linked();
  const m = C.sendChatMessage([a], "p:d-b", { text: "Hi", reply: { id: "n-x", name: "B", text: "Yo" } }, as("d-a", "2026-03-01T10:00")).note;
  C.reactTo([a], "p:d-b", m.id, "🔥", as("d-a", "2026-03-01T10:01"));
  // An older phone keeps only what it knows and sends that back.
  const old = JSON.parse(JSON.stringify(C.syncPayload(b, at("2026-03-01T10:02"))));
  old.data.notes = JSON.parse(JSON.stringify(a.notes)).map(({ reply, ...n }) => n);
  delete old.data.reactions; delete old.data.chatStates; delete old.data.chats;
  const v = C.validateSyncPayload(old);
  assert.ok(v.ok);
  C.applyMerge(a, C.mergeShared(a, v.data), at("2026-03-01T10:03"));
  assert.ok(a.notes.find((n) => n.id === m.id).reply, "our reply is kept");
  assert.equal(a.reactions.length, 1);
  // Group messages may not carry clicks or points.
  const bad = C.validateSyncPayload({ ...old, data: { ...old.data, notes: [{ ...m, chat: "g-x", points: 5 }] } });
  assert.equal(bad.ok, false);
});

test("messages: pictures, GIFs and voice messages, the per-partner switch, and what's kept (2.25.0)", () => {
  const { a, b } = linked();
  a.profile.name = "Ash"; b.profile.name = "Bee";
  const key = "p:d-b", keyB = "p:d-a";
  // A GIF by itself: its label is the text (an older app shows that), and the page knows it's file-only.
  const gif = C.sendChatMessage([a], key, { text: "", file: { id: "im-Gif12345678", kind: "gif" } }, as("d-a", "2026-03-01T10:00"));
  assert.ok(gif.ok);
  assert.deepEqual(gif.note.file, { id: "im-Gif12345678", kind: "gif" });
  assert.equal(gif.note.text, "GIF"); assert.equal(gif.note.fileOnly, true);
  const voice = C.sendChatMessage([a], key, { text: "listen", file: { id: "au-Voice1234567", kind: "voice", ms: 4200 } }, as("d-a", "2026-03-01T10:01")).note;
  assert.equal(voice.text, "listen"); assert.equal(voice.fileOnly, undefined); assert.equal(voice.file.ms, 4200);
  // Kinds must match the file: a "photo" can't be a recording, a voice message can't be a picture.
  for (const f of [{ id: "au-Voice1234567", kind: "photo" }, { id: "im-Gif12345678", kind: "voice" }, { id: "ph-Photo123456", kind: "gif" }, { id: "../etc/passwd", kind: "photo" }, { id: "au-Voice1234567", kind: "voice", ms: 999999 }]) {
    assert.equal(C.sendChatMessage([a], key, { text: "x", file: f }, as("d-a", "2026-03-01T10:02")).ok, false, JSON.stringify(f));
  }
  syncBoth(a, b, at("2026-03-01T10:03"));
  const got = C.chatMessages([b], keyB, "d-b", at("2026-03-01T10:03"));
  assert.deepEqual(got.map((n) => n.file && n.file.id), ["im-Gif12345678", "au-Voice1234567"]);
  assert.deepEqual(C.chatFileIds([b], "d-b", at("2026-03-01T10:03")).sort(), ["au-Voice1234567", "im-Gif12345678"]);
  // Bee turns pictures and voice from Ash off: Ash's phone learns it and can't send more; Bee lets the files go.
  C.setTakeMedia([b], "d-a", false, as("d-b", "2026-03-01T10:04"));
  assert.deepEqual(C.chatFileIds([b], "d-b", at("2026-03-01T10:04")), [], "not kept on Bee's phone");
  syncBoth(a, b, at("2026-03-01T10:05"));
  assert.equal(C.partnerTakesMedia(a), false);
  const no = C.sendChatMessage([a], key, { text: "", file: { id: "ph-Photo123456", kind: "photo" } }, as("d-a", "2026-03-01T10:06"));
  assert.equal(no.ok, false);
  assert.match(no.errors[0].message, /turned off pictures/);
  assert.ok(C.sendChatMessage([a], key, { text: "words still go" }, as("d-a", "2026-03-01T10:06")).ok);
  assert.deepEqual(C.chatFileIds([a], "d-a", at("2026-03-01T10:06")).sort(), ["au-Voice1234567", "im-Gif12345678"], "the sender keeps its own");
  C.setTakeMedia([b], "d-a", true, as("d-b", "2026-03-01T10:07"));
  syncBoth(a, b, at("2026-03-01T10:08"));
  assert.equal(C.partnerTakesMedia(a), true);
  // Turning it off for someone else changes nothing for Ash, and Ash isn't told about that other partner.
  C.setTakeMedia([b], "d-zz", false, as("d-b", "2026-03-01T10:08"));
  assert.equal(b.members["d-b"].noMedia, undefined);
  assert.ok(!JSON.stringify(C.syncPayload(b, at("2026-03-01T10:08"))).includes("d-zz"), "the list itself never travels");
  C.setTakeMedia([b], "d-zz", true, as("d-b", "2026-03-01T10:08"));
  // Unsend: the file goes from the record on every phone.
  assert.ok(C.unsendMessage([a], key, gif.note.id, as("d-a", "2026-03-01T10:09")).ok);
  syncBoth(a, b, at("2026-03-01T10:10"));
  assert.ok(!b.notes.find((n) => n.id === gif.note.id).file);
  assert.deepEqual(C.chatFileIds([b], "d-b", at("2026-03-01T10:10")), ["au-Voice1234567"]);
  // Removed here, or older than "Keep for": let go.
  C.hideNote(b, voice.id, as("d-b", "2026-03-01T10:11"));
  assert.deepEqual(C.chatFileIds([b], "d-b", at("2026-03-01T10:11")), []);
  assert.deepEqual(C.chatFileIds([a], "d-a", at("2026-03-01T10:11")), ["au-Voice1234567"]);
  a.settings.notesKeep = "1w";
  assert.deepEqual(C.chatFileIds([a], "d-a", at("2026-03-20T10:00")), [], "older than Keep for");
  // A backup round trip keeps the file record; a forged one doesn't validate.
  const back = C.loadState(C.serializeState(a), null, { now: at("2026-03-01T10:12") }).state;
  assert.deepEqual(back.notes.find((n) => n.id === voice.id).file, { id: "au-Voice1234567", kind: "voice", ms: 4200 });
  const p = JSON.parse(JSON.stringify(C.syncPayload(a, at("2026-03-01T10:13"))));
  p.data.notes.push({ ...voice, id: "n-bad", file: { id: "im-x", kind: "gif" } });
  assert.equal(C.validateSyncPayload(p).ok, false);
  // An older phone drops the file and sends its copy back: ours keeps the file.
  const old = JSON.parse(JSON.stringify(C.syncPayload(b, at("2026-03-01T10:14"))));
  old.data.notes = old.data.notes.map(({ file, fileOnly, ...n }) => n);
  const v = C.validateSyncPayload(old);
  assert.ok(v.ok);
  C.applyMerge(a, C.mergeShared(a, v.data), at("2026-03-01T10:15"));
  assert.ok(a.notes.find((n) => n.id === voice.id).file, "our file record is kept");
});

test("group chats: a picture is passed on by the hub like any message (2.25.0)", () => {
  const { hb, hc, b, c, hub } = groupOf();
  const t = (s) => at("2026-03-01T" + s);
  const g = C.createGroup(hub, { name: "Pack", members: ["d-b", "d-c"] }, as("d-h", "2026-03-01T10:00")).group;
  const key = "g:" + g.id;
  syncBoth(hb, b, t("10:01")); syncBoth(hc, c, t("10:01"));
  C.answerGroup([b], g.id, "joined", as("d-b", "2026-03-01T10:02")); C.answerGroup([c], g.id, "joined", as("d-c", "2026-03-01T10:02"));
  syncBoth(hb, b, t("10:03")); syncBoth(hc, c, t("10:03")); C.relayGroups(hub, "d-h", t("10:03")); syncBoth(hb, b, t("10:04")); syncBoth(hc, c, t("10:04"));
  // Even if Bee turned pictures off for the hub, a group message isn't refused by the sender's phone.
  const m = C.sendChatMessage([b], key, { text: "", file: { id: "im-Sticker12345", kind: "sticker" } }, as("d-b", "2026-03-01T10:05"));
  assert.ok(m.ok);
  assert.equal(m.note.text, "Sticker");
  syncBoth(hb, b, t("10:06")); C.relayGroups(hub, "d-h", t("10:06")); syncBoth(hc, c, t("10:07"));
  const atCat = C.chatMessages([c], key, "d-c", t("10:07")).find((n) => n.id === m.note.id);
  assert.deepEqual(atCat.file, { id: "im-Sticker12345", kind: "sticker" });
  assert.ok(C.chatFileIds(hub, "d-h", t("10:07")).includes("im-Sticker12345"), "the hub keeps it to pass on");
  assert.ok(C.chatFileIds([c], "d-c", t("10:07")).includes("im-Sticker12345"));
  C.setTakeMedia([c], "d-h", false, as("d-c", "2026-03-01T10:08"));
  assert.ok(!C.chatFileIds([c], "d-c", t("10:07")).includes("im-Sticker12345"), "Cat turned them off for the hub");
});

function groupOf() {
  const mk = (me, name, partner, pname, role) => {
    const s = C.createState({ now: at("2026-03-01T09:00"), deviceId: me, empty: true });
    s.profile.name = name; s.profile.role = role;
    s.partner = { deviceId: partner, name: pname, role: role === "organizer" ? "participant" : "organizer", pairedAt: 1 };
    return s;
  };
  const hb = mk("d-h", "Hub", "d-b", "Bee", "organizer"), hc = mk("d-h", "Hub", "d-c", "Cat", "organizer");
  const b = mk("d-b", "Bee", "d-h", "Hub", "participant"), c = mk("d-c", "Cat", "d-h", "Hub", "participant");
  return { hb, hc, b, c, hub: [hb, hc] };
}

test("group chats: invite, join, the hub passes messages on, and only names of people who joined show (2.9)", () => {
  const { hb, hc, b, c, hub } = groupOf();
  const t = (s) => at("2026-03-01T" + s);
  assert.equal(C.createGroup(hub, { name: "Pack", members: ["d-b"] }, as("d-h", "2026-03-01T10:00")).ok, false, "two people at least");
  const g = C.createGroup(hub, { name: " Pack ", members: ["d-b", "d-c"] }, as("d-h", "2026-03-01T10:00"));
  assert.ok(g.ok);
  const key = "g:" + g.group.id;
  assert.ok(!C.sendChatMessage(hub, key, { text: "hi" }, as("d-h", "2026-03-01T10:00")).ok, "nobody has joined yet");
  syncBoth(hb, b, t("10:01")); syncBoth(hc, c, t("10:01"));
  const bList = C.chatList([b], "d-b", t("10:02"));
  assert.deepEqual(bList.filter((x) => x.kind === "group").map((x) => [x.name, x.status]), [["Pack", "invited"]]);
  assert.ok(!JSON.stringify(b.chats).includes("d-c") && !JSON.stringify(b.chats).includes("Cat"), "Bee doesn't learn who else was invited");
  assert.ok(C.alertsFor(hb, "d-b", t("10:02")).some((x) => x.id === "gi:" + g.group.id));
  assert.ok(!C.sendChatMessage([b], key, { text: "hi" }, as("d-b", "2026-03-01T10:03")).ok, "join first");
  assert.ok(C.answerGroup([b], g.group.id, "joined", as("d-b", "2026-03-01T10:03")).ok);
  assert.ok(C.answerGroup([c], g.group.id, "joined", as("d-c", "2026-03-01T10:03")).ok);
  assert.ok(C.alertsFor(b, "d-h", t("10:03")).some((x) => x.kind === "relay"), "the hub is woken to pass it on");
  syncBoth(hb, b, t("10:04")); syncBoth(hc, c, t("10:04"));
  assert.equal(C.relayGroups(hub, "d-h", t("10:04")).length, 2);
  syncBoth(hb, b, t("10:05")); syncBoth(hc, c, t("10:05"));
  assert.deepEqual(b.chats[0].members.map((m) => m.name).sort(), ["Bee", "Cat", "Hub"], "after joining, names of those who joined");
  assert.deepEqual(C.groupPeople(hub, g.group.id, "d-h").map((p) => p.status), ["hub", "joined", "joined"]);
  // Bee writes; the hub passes it to Cat, with Bee's name.
  const m = C.sendChatMessage([b], key, { text: "Hello pack" }, as("d-b", "2026-03-01T10:06")).note;
  syncBoth(hb, b, t("10:07"));
  assert.ok(C.relayGroups(hub, "d-h", t("10:07")).includes(hc));
  const alerts = C.alertsFor(hc, "d-c", t("10:07"));
  assert.ok(alerts.some((x) => x.id === "n:" + m.id && x.title === "💬 Bee in Pack" && x.name === "Bee"));
  syncBoth(hc, c, t("10:08"));
  const seenByCat = C.chatMessages([c], key, "d-c", t("10:08"));
  assert.deepEqual(seenByCat.map((n) => [n.name, n.text]), [["Bee", "Hello pack"]]);
  // Cat reacts and replies; Bee gets both through the hub.
  C.reactTo([c], key, m.id, "😂", as("d-c", "2026-03-01T10:09"));
  C.sendChatMessage([c], key, { text: "Hi Bee", reply: { id: m.id, name: "Bee", text: "Hello pack" } }, as("d-c", "2026-03-01T10:09"));
  C.markChatSeen([c], key, as("d-c", "2026-03-01T10:09"));
  syncBoth(hc, c, t("10:10")); C.relayGroups(hub, "d-h", t("10:10")); syncBoth(hb, b, t("10:10"));
  assert.deepEqual(C.chatMessages([b], key, "d-b", t("10:10")).map((n) => n.text), ["Hello pack", "Hi Bee"]);
  assert.deepEqual(C.chatItems([b], key, "d-b").reactions.map((r) => [r.name, r.emoji]), [["Cat", "😂"]]);
  // The hub writes to everyone who joined at once.
  const hm = C.sendChatMessage(hub, key, { text: "Welcome" }, as("d-h", "2026-03-01T10:11"));
  assert.equal(hm.changed.length, 2);
  syncBoth(hb, b, t("10:12")); syncBoth(hc, c, t("10:12"));
  assert.equal(C.chatMessages([c], key, "d-c", t("10:12")).slice(-1)[0].text, "Welcome");
  assert.deepEqual(C.seenBy(hub, key, "d-h", t("10:12")), []);
  // Nobody can pass a message off as someone else's: the hub only takes what each member wrote themselves.
  b.notes.push({ ...m, id: "n-forged", by: "d-c", name: "Cat", text: "I quit", at: t("10:13"), updatedAt: t("10:13"), updatedBy: "d-c" });
  syncBoth(hb, b, t("10:14")); C.relayGroups(hub, "d-h", t("10:14")); syncBoth(hc, c, t("10:14"));
  assert.ok(!C.chatMessages(hub, key, "d-h", t("10:14")).some((n) => n.id === "n-forged"));
  assert.ok(!c.notes.some((n) => n.id === "n-forged"));
  // Only the hub changes the group; a member's copy can't.
  b.chats[0].name = "Mine now"; b.chats[0].updatedAt = t("11:00");
  syncBoth(hb, b, t("10:15"));
  assert.equal(hb.chats[0].name, "Pack");
  // And a member never accepts a group from someone who isn't its hub.
  const fake = { ...hb.chats[0], id: "g-fake", hub: "d-c" };
  const p = JSON.parse(JSON.stringify(C.syncPayload(hb, t("10:16")))); p.data.chats.push(fake);
  const v = C.validateSyncPayload(p); C.applyMerge(b, C.mergeShared(b, v.data), t("10:16"));
  assert.ok(!b.chats.some((x) => x.id === "g-fake"));
});

test("group chats: leaving, removing someone and ending the group (2.9)", () => {
  const { hb, hc, b, c, hub } = groupOf();
  const t = (s) => at("2026-03-01T" + s);
  const gid = C.createGroup(hub, { name: "Pack", members: ["d-b", "d-c"] }, as("d-h", "2026-03-01T10:00")).group.id, key = "g:" + gid;
  syncBoth(hb, b, t("10:01")); syncBoth(hc, c, t("10:01"));
  C.answerGroup([b], gid, "joined", as("d-b", "2026-03-01T10:02")); C.answerGroup([c], gid, "joined", as("d-c", "2026-03-01T10:02"));
  syncBoth(hb, b, t("10:03")); syncBoth(hc, c, t("10:03")); C.relayGroups(hub, "d-h", t("10:03")); syncBoth(hb, b, t("10:04")); syncBoth(hc, c, t("10:04"));
  // Cat leaves: Bee's list drops Cat, and Cat gets nothing new.
  C.answerGroup([c], gid, "left", as("d-c", "2026-03-01T10:05"));
  syncBoth(hc, c, t("10:06")); C.relayGroups(hub, "d-h", t("10:06")); syncBoth(hb, b, t("10:06"));
  assert.ok(!b.chats[0].members.some((m) => m.id === "d-c"));
  assert.equal(C.chatList([c], "d-c", t("10:06")).filter((x) => x.kind === "group").length, 0);
  C.sendChatMessage([b], key, { text: "Still here" }, as("d-b", "2026-03-01T10:07"));
  syncBoth(hb, b, t("10:08")); C.relayGroups(hub, "d-h", t("10:08")); syncBoth(hc, c, t("10:08"));
  assert.ok(!c.notes.some((n) => n.text === "Still here"));
  // The hub removes Bee: the group ends for Bee and its messages go.
  assert.ok(C.editGroup(hub, gid, { members: ["d-c"] }, as("d-h", "2026-03-01T10:09")).ok);
  syncBoth(hb, b, t("10:10"));
  assert.ok(b.chats[0].deleted);
  C.pruneNotes(b, t("10:10"));
  assert.ok(!b.notes.some((n) => n.chat === gid));
  assert.equal(C.chatList([b], "d-b", t("10:10")).filter((x) => x.kind === "group").length, 0);
  // Ending it: gone everywhere.
  assert.ok(C.endGroup(hub, gid, as("d-h", "2026-03-01T10:11")).ok);
  assert.equal(C.endGroup([b], gid, as("d-b", "2026-03-01T10:11")).ok, false, "only the hub ends a group");
  assert.equal(C.chatList(hub, "d-h", t("10:12")).filter((x) => x.kind === "group").length, 0);
});

test("pack board: the hub starts it, each member opts in, numbers come only from the hub (2.10)", () => {
  const { hb, hc, b, c, hub } = groupOf();
  const t = (s) => at("2026-03-01T" + s); // a Sunday
  const sync = (s) => { syncBoth(hb, b, t(s)); syncBoth(hc, c, t(s)); C.relayGroups(hub, "d-h", t(s)); syncBoth(hb, b, t(s)); syncBoth(hc, c, t(s)); };
  const g = C.createGroup(hub, { name: "Pack", members: ["d-b", "d-c"] }, as("d-h", "2026-03-01T10:00")).group;
  sync("10:01");
  C.answerGroup([b], g.id, "joined", as("d-b", "2026-03-01T10:02"));
  C.answerGroup([c], g.id, "joined", as("d-c", "2026-03-01T10:02"));
  sync("10:03");
  assert.equal(C.packBoard(hub, g.id, "d-h", t("10:03")).allowed, true, "the hub leads both");
  assert.ok(!C.setPackBoard([b], g.id, true, as("d-b", "2026-03-01T10:04")).ok, "only the hub");
  assert.ok(C.setPackBoard(hub, g.id, true, as("d-h", "2026-03-01T10:04")).ok);
  assert.ok(C.alertsFor(hb, "d-b", t("10:04")).some((x) => x.id.startsWith("gb:" + g.id + ":")), "members are asked");
  sync("10:05");
  assert.deepEqual(C.packBoard([b], g.id, "d-b", t("10:05")), { on: true, allowed: false, mine: "", hub: false, rows: [] }, "nothing shown before joining it");
  // Points: Bee 5 (a bonus), Cat a 10-point task and a 3-point bonus.
  C.sendNote(hb, { text: "Good", points: 5 }, as("d-h", "2026-03-01T10:06"));
  const task = C.addTask(hc, { title: "Walk", due: "2026-03-01T18:00", points: 10, note: "", repeat: "none" }, as("d-h", "2026-03-01T10:06")).task;
  assert.ok(C.completeTask(hc, task.id, as("d-c", "2026-03-01T10:07")).ok);
  C.sendNote(hc, { text: "Nice", points: 3 }, as("d-h", "2026-03-01T10:07"));
  C.answerPackBoard([b], g.id, "in", as("d-b", "2026-03-01T10:08"));
  C.answerPackBoard([c], g.id, "out", as("d-c", "2026-03-01T10:08"));
  sync("10:09");
  assert.deepEqual(C.packBoard([b], g.id, "d-b", t("10:09")).rows.map((r) => [r.name, r.week, r.rank]), [["Bee", 5, 1]], "Cat said no: not on Bee's board");
  assert.deepEqual(C.packBoard([c], g.id, "d-c", t("10:09")).rows, [], "and Cat sees nothing");
  assert.ok(!JSON.stringify(c.chats).includes('"week"'), "no numbers reach someone who stayed out");
  C.answerPackBoard([c], g.id, "in", as("d-c", "2026-03-01T10:10"));
  sync("10:11");
  const rows = C.packBoard([b], g.id, "d-b", t("10:11")).rows;
  assert.deepEqual(rows.map((r) => [r.name, r.week, r.tasks, r.rank]), [["Cat", 13, 1, 1], ["Bee", 5, 0, 2]]);
  assert.equal(rows[0].balance, 13);
  // Bee can't make up numbers: the hub ignores a member's copy of the group.
  b.chats[0].board.rows[0].week = 999; b.chats[0].updatedAt += 10;
  sync("10:12");
  assert.equal(C.packBoard(hub, g.id, "d-h", t("10:12")).rows.find((r) => r.id === "d-b").week, 5);
  // Someone on a break (red / paused) shows last, without a place.
  hc.members = hc.members || {}; hc.members["d-c"] = { ...(hc.members["d-c"] || {}), name: "Cat", paused: true };
  assert.deepEqual(C.packBoard(hub, g.id, "d-h", t("10:13")).rows.map((r) => [r.name, r.rank, r.away]), [["Bee", 1, false], ["Cat", 0, true]]);
  hc.members["d-c"].paused = false;
  // A fresh start each Monday.
  assert.equal(C.packStats(hc, "d-c", at("2026-03-02T09:00")).week, 0);
  assert.equal(C.packStats(hc, "d-c", at("2026-03-02T09:00")).balance, 13, "the balance stays");
  // Leaving the board takes it away again; switching it off clears it for everyone.
  C.answerPackBoard([b], g.id, "out", as("d-b", "2026-03-01T10:14"));
  sync("10:15");
  assert.deepEqual(C.packBoard([b], g.id, "d-b", t("10:15")).rows, []);
  assert.deepEqual(C.packBoard([c], g.id, "d-c", t("10:15")).rows.map((r) => r.name), ["Cat"]);
  C.setPackBoard(hub, g.id, false, as("d-h", "2026-03-01T10:16"));
  sync("10:17");
  assert.equal(C.packBoard([c], g.id, "d-c", t("10:17")).on, false);
  assert.deepEqual(c.chats[0].board.rows, []);
});

test("pack board: only for a group of people the hub leads (2.10)", () => {
  const { hb, hc, b, c, hub } = groupOf();
  hc.partner.role = "organizer"; // Cat leads too ("we both lead")
  const g = C.createGroup(hub, { name: "Pack", members: ["d-b", "d-c"] }, as("d-h", "2026-03-01T10:00")).group;
  assert.equal(C.packBoard(hub, g.id, "d-h", at("2026-03-01T10:01")).allowed, false);
  assert.ok(!C.setPackBoard(hub, g.id, true, as("d-h", "2026-03-01T10:01")).ok);
  void hb; void b; void c;
});

test("a repeating task's next copy waits for its day (2.10.1)", () => {
  const s = C.createState({ now: at("2026-03-02T08:00"), deviceId: DEV, empty: true });
  const t = C.addTask(s, { title: "Water", due: "2026-03-02T18:00", points: 10, note: "", repeat: { freq: "daily" } }, ctx("2026-03-02T08:00")).task;
  assert.equal(C.opensAt(s, t), 0, "the first one is open");
  const r = C.completeTask(s, t.id, ctx("2026-03-02T09:00"));
  assert.ok(r.ok && r.next);
  assert.equal(r.next.due, "2026-03-03T18:00");
  assert.equal(C.opensAt(s, r.next), at("2026-03-03T00:00"));
  const early = C.completeTask(s, r.next.id, ctx("2026-03-02T21:00"));
  assert.equal(early.reason, "not-yet", "tomorrow's can't be done tonight");
  assert.equal(early.opensAt, at("2026-03-03T00:00"));
  assert.ok(C.completeTask(s, r.next.id, ctx("2026-03-03T07:00")).ok, "it can in the morning");
  // Weekly on Saturdays: open from the Sunday after the last one.
  const w = C.addTask(s, { title: "Walk", due: "2026-03-07T18:00", points: 10, note: "", repeat: { freq: "weekly", days: [6] } }, ctx("2026-03-02T08:00")).task;
  const wn = C.completeTask(s, w.id, ctx("2026-03-04T10:00")).next;
  assert.equal(wn.due, "2026-03-14T18:00");
  assert.equal(C.opensAt(s, wn), at("2026-03-08T00:00"));
  assert.equal(C.completeTask(s, wn.id, ctx("2026-03-07T20:00")).reason, "not-yet");
  assert.ok(C.completeTask(s, wn.id, ctx("2026-03-10T10:00")).ok, "any day of its week");
  // Done late: today's next copy is open at once (never after the start of its own day).
  const d = C.addTask(s, { title: "Stretch", due: "2026-03-01T08:00", points: 5, note: "", repeat: { freq: "daily" } }, ctx("2026-03-01T07:00")).task;
  const dn = C.completeTask(s, d.id, ctx("2026-03-03T07:00")).next;
  assert.equal(dn.due, "2026-03-03T08:00");
  assert.ok(C.completeTask(s, dn.id, ctx("2026-03-03T07:30")).ok);
});

test("a repeating task's first date is a day it repeats on (2.10.2)", () => {
  const s = C.createState({ now: at("2026-03-02T08:00"), deviceId: DEV, empty: true });
  // 2026-03-07 is a Saturday; weekly on Fridays starts on Friday the 13th.
  const w = C.addTask(s, { title: "Walk", due: "2026-03-07T18:00", points: 10, note: "", repeat: { freq: "weekly", days: [5] } }, ctx("2026-03-02T08:00")).task;
  assert.equal(w.due, "2026-03-13T18:00");
  assert.equal(w.repeat.start, "2026-03-13");
  assert.equal(C.nextDue(w, at("2026-03-13T19:00")), "2026-03-20T18:00");
  const wd = C.addTask(s, { title: "Desk", due: "2026-03-08T09:00", points: 5, note: "", repeat: { freq: "weekdays" } }, ctx("2026-03-02T08:00")).task;
  assert.equal(wd.due, "2026-03-09T09:00", "Sunday moves to Monday");
  const ok = C.addTask(s, { title: "Same", due: "2026-03-06T09:00", points: 5, note: "", repeat: { freq: "weekly", days: [1, 5] } }, ctx("2026-03-02T08:00")).task;
  assert.equal(ok.due, "2026-03-06T09:00", "already on a chosen day");
  assert.equal(C.addTask(s, { title: "Daily", due: "2026-03-07T09:00", points: 5, note: "", repeat: { freq: "daily" } }, ctx("2026-03-02T08:00")).task.due, "2026-03-07T09:00");
  // Editing moves it too; loading or syncing never does.
  assert.equal(C.updateTask(s, ok.id, { title: "Same", due: "2026-03-07T09:00", points: 5, note: "", repeat: { freq: "weekly", days: [1, 5] } }, ctx("2026-03-02T08:10")).task.due, "2026-03-09T09:00");
  const raw = { ...w, due: "2026-03-07T18:00" };
  const st = C.createState({ now: at("2026-03-02T08:00"), deviceId: DEV, empty: true }); st.tasks.push(raw);
  assert.equal(C.validateData(JSON.parse(C.serializeState(st))).data.tasks[0].due, "2026-03-07T18:00");
});

test("cheating: a missed task stays locked when the clock is set back; only a real tap's time counts (2.10.2)", () => {
  const { owner, pup } = missedSetup();
  const t = C.addTask(owner, task("Walk"), O("2026-03-01T10:05")).task;
  syncBoth(owner, pup, at("2026-03-01T10:06"));
  C.processMissed(owner, O("2026-03-01T20:02"));
  syncBoth(owner, pup, at("2026-03-01T20:03"));
  assert.equal(C.completeTask(pup, t.id, P("2026-03-01T19:30")).reason, "missed", "clock set back: still locked");
  assert.ok(C.completeTask(pup, t.id, { ...P("2026-03-01T19:59"), tapped: true }).ok, "a Done tapped before the deadline still counts");
});

test("cheating: routine steps open on their own day (2.10.2)", () => {
  const { owner, pup } = ownerPup();
  C.saveRoutine(owner, null, ROUTINE(), O("2026-03-01T07:00"));
  C.syncRoutineTasks(owner, O("2026-03-01T07:00"));
  syncBoth(owner, pup, at("2026-03-01T07:01"));
  const tomorrow = stepsOn(pup, "2026-03-02").find((s) => !C.needsProof(s));
  assert.ok(tomorrow, "tomorrow's steps are set out");
  assert.equal(C.completeTask(pup, tomorrow.id, P("2026-03-01T08:00")).reason, "not-yet");
  assert.ok(C.completeTask(pup, tomorrow.id, P("2026-03-02T08:00")).ok);
});

test("cheating: an approved reward request can't be withdrawn on an offline phone for a refund (2.10.2)", () => {
  const { owner, pup } = ownerPup();
  C.sendNote(owner, { text: "Earned", points: 50 }, O("2026-03-01T09:00"));
  syncBoth(owner, pup, at("2026-03-01T09:01"));
  const rw = owner.rewards.find((r) => !r.deleted && r.cost <= 50);
  const q = C.sendRequest(pup, { kind: "reward", rewardId: rw.id }, P("2026-03-01T09:02")).request;
  syncBoth(owner, pup, at("2026-03-01T09:03"));
  assert.ok(C.answerRequest(owner, q.id, true, {}, O("2026-03-01T09:04")).ok);
  assert.ok(C.withdrawRequest(pup, q.id, P("2026-03-01T09:10")).ok, "the pup's phone hadn't synced yet");
  syncBoth(owner, pup, at("2026-03-01T09:11"));
  for (const s of [owner, pup]) {
    assert.equal(s.requests.find((x) => x.id === q.id).status, "approved");
    assert.equal(C.summary(s, at("2026-03-01T09:12")).balance, 50 - rw.cost);
  }
});

test("cheating: the owner's phone ignores points a pup's phone gave itself; honest bonuses still count (2.10.2)", () => {
  const { owner, pup } = ownerPup();
  C.saveRoutine(owner, null, ROUTINE(), O("2026-03-01T07:00"));
  syncBoth(owner, pup, at("2026-03-01T07:01"));
  const r = owner.routines[0];
  // Forged: a plain bonus, a forgive, a refund of nothing, a huge streak bonus. Honest: a streak bonus.
  pup.ledger.push({ id: "l-fake1", type: "adjust", points: 500, at: at("2026-03-01T08:00"), by: "d-b", for: "d-b", title: "free" });
  pup.ledger.push({ id: "l-fg-fake", type: "forgive", taskId: "t-x", points: 100, at: at("2026-03-01T08:00"), by: "d-b", for: "d-b", title: "Forgiven" });
  pup.ledger.push({ id: "l-qr-nothing", type: "adjust", points: 80, at: at("2026-03-01T08:00"), by: "d-b", for: "d-b", title: "↩️" });
  pup.ledger.push({ id: `l-rb-${r.id.slice(3)}-20260301-7`, type: "adjust", points: 9999, at: at("2026-03-01T08:00"), by: "d-b", for: "d-b", title: "🔥" });
  pup.ledger.push({ id: `l-rb-${r.id.slice(3)}-20260222-7`, type: "adjust", points: 10, at: at("2026-03-01T08:00"), by: "d-b", for: "d-b", title: "🔥 7 days" });
  syncBoth(owner, pup, at("2026-03-01T08:01"));
  assert.equal(C.summary(owner, at("2026-03-01T08:02")).balance, 10, "only the real streak bonus");
  // The pup's clock setting reaches the owner.
  pup.settings.clockManual = true;
  syncBoth(owner, pup, at("2026-03-09T08:03")); // after the test pair's own last update
  assert.equal(owner.members["d-b"].clockManual, true);
});

test("cheating: the owner's phone ignores made-up tasks and inflated completions; honest copies sync (2.10.2)", () => {
  const { owner, pup } = ownerPup();
  owner.partner.pairedAt = at("2026-03-01T09:00"); pup.partner.pairedAt = at("2026-03-01T09:00");
  const t = C.addTask(owner, { ...task("Walk"), points: 10, repeat: { freq: "daily", interval: 1 } }, O("2026-03-01T09:05")).task;
  C.saveRoutine(owner, null, ROUTINE({ by: "11:00" }), O("2026-03-01T09:05")); // (made after 09:00, a 09:00 routine would start tomorrow)
  C.syncRoutineTasks(owner, O("2026-03-01T09:05"));
  syncBoth(owner, pup, at("2026-03-01T09:06"));
  // Honest: the pup ticks the task (its next copy is made on the pup's phone) and a routine step.
  const done = C.completeTask(pup, t.id, P("2026-03-01T10:00"));
  assert.ok(done.ok && done.next);
  const step = stepsOn(pup, "2026-03-01").find((s) => !C.needsProof(s));
  assert.ok(C.completeTask(pup, step.id, P("2026-03-01T08:30")).ok);
  // Forged: a task out of nowhere, a completion of it, a raised task, an inflated completion.
  pup.tasks.push({ ...t, id: "t-fake", seriesId: "s-fake", points: 100, updatedBy: "d-b", createdAt: at("2026-03-01T10:01"), updatedAt: at("2026-03-01T10:01") });
  pup.ledger.push({ id: "l-fake-c", type: "complete", taskId: "t-fake", title: "x", points: 100, at: at("2026-03-01T10:02"), by: "d-b", for: "d-b" });
  const nx = pup.tasks.find((x) => x.id === done.next.id);
  Object.assign(nx, { points: 100, proof: null });
  const raised = pup.tasks.find((x) => x.id === t.id); Object.assign(raised, { points: 90, updatedAt: at("2026-03-01T10:03"), updatedBy: "d-b" });
  pup.ledger.find((e) => e.type === "complete" && e.taskId === step.id).points = 99;
  syncBoth(owner, pup, at("2026-03-01T10:05"));
  assert.ok(!owner.tasks.some((x) => x.id === "t-fake"), "no made-up task");
  assert.equal(owner.tasks.find((x) => x.id === done.next.id).points, 10, "the next copy is worth what the series is");
  assert.equal(owner.tasks.find((x) => x.id === t.id).points, 10, "the pup can't raise a task");
  assert.equal(C.foldLedger(owner.ledger, "d-b").balance, 10 + 5, "the walk and the step, at their real points");
});

test("after a yellow check-in the owner decides: still due, can wait, or count an excused one as missed (2.10.3)", () => {
  const { owner, pup } = missedSetup(); // the pup has 12 pts; a miss costs 5
  const A = C.addTask(owner, { ...task("Walk"), due: "2026-03-01T20:00" }, O("2026-03-01T10:05")).task;
  const B = C.addTask(owner, { ...task("Tidy"), due: "2026-03-01T21:00" }, O("2026-03-01T10:05")).task;
  const D = C.addTask(owner, { ...task("Read"), due: "2026-03-01T16:00" }, O("2026-03-01T10:05")).task;
  syncBoth(owner, pup, at("2026-03-01T10:06"));
  assert.ok(C.addCheckin(pup, { color: "yellow", mood: 3 }, P("2026-03-01T15:00")).ok);
  syncBoth(owner, pup, at("2026-03-01T15:01"));
  const board = C.yellowBoard(owner, "d-a", at("2026-03-01T15:02"));
  assert.deepEqual(board.decide.map((x) => x.task.title), ["Read", "Walk", "Tidy"]);
  assert.ok(C.attention(owner, "d-a", at("2026-03-01T15:02")).some((x) => x.kind === "yellow"));
  assert.equal(C.yellowBoard(pup, "d-b", at("2026-03-01T15:02")).decide.length, 0, "the pup doesn't decide for themselves");
  assert.equal(C.decideYellow(pup, A.id, false, P("2026-03-01T15:03")).ok, false);
  assert.ok(C.decideYellow(owner, A.id, true, O("2026-03-01T15:30")).ok);
  assert.ok(C.decideYellow(owner, B.id, false, O("2026-03-01T15:30")).ok);
  syncBoth(owner, pup, at("2026-03-01T15:31"));
  // "Read" wasn't decided in time: the yellow excuses it, and it waits for review.
  C.processMissed(pup, P("2026-03-01T21:02"));
  syncBoth(owner, pup, at("2026-03-01T21:03"));
  const f = C.foldLedger(owner.ledger);
  assert.ok(f.failed.has(A.id), "still due: missed");
  assert.ok(!f.failed.has(B.id) && !f.failed.has(D.id), "can wait / not decided: excused");
  const rev = C.yellowBoard(owner, "d-a", at("2026-03-01T21:04"));
  assert.deepEqual(rev.decide.map((x) => x.task.title), []);
  assert.deepEqual(rev.review.map((x) => x.task.title), ["Read"]);
  const r = C.decideYellow(owner, D.id, true, O("2026-03-01T21:05"));
  assert.ok(r.ok && r.missed);
  syncBoth(owner, pup, at("2026-03-01T21:06"));
  for (const s of [owner, pup]) assert.equal(C.foldLedger(s.ledger, "d-b").balance, 2, "12 − 5 − 5 on both phones");
  assert.equal(C.completeTask(pup, D.id, P("2026-03-01T21:10")).reason, "missed", "locked once counted");
  assert.equal(C.yellowBoard(owner, "d-a", at("2026-03-01T21:07")).review.length, 0);
  // A red always excuses, and isn't for the owner to decide.
  const E = C.addTask(owner, { ...task("Run"), due: "2026-03-02T12:00" }, O("2026-03-02T08:00")).task;
  syncBoth(owner, pup, at("2026-03-02T08:01"));
  C.addCheckin(pup, { color: "red", mood: 1 }, P("2026-03-02T09:00"));
  syncBoth(owner, pup, at("2026-03-02T09:01"));
  assert.ok(!C.yellowBoard(owner, "d-a", at("2026-03-02T09:02")).decide.some((x) => x.task.id === E.id));
});

test("location sharing: both agree, then each switches on their own; withdrawing turns it off (2.11)", () => {
  const { owner, pup } = ownerPup();
  assert.equal(C.setShareLocation(pup, true, P("2026-03-01T10:00")).ok, false, "not without the agreement");
  const g = C.saveAgreement(owner, null, { kind: "location", title: "Share where we are" }, O("2026-03-01T10:00")).agreement;
  assert.ok(g, "the owner proposes it");
  syncBoth(owner, pup, at("2026-03-01T10:01"));
  assert.equal(C.locationAgreement(pup, at("2026-03-01T10:01")), null, "not until both agree");
  C.respondAgreement(pup, g.id, true, P("2026-03-01T10:02"));
  C.respondAgreement(owner, g.id, true, O("2026-03-01T10:02"));
  syncBoth(owner, pup, at("2026-03-01T10:03"));
  assert.ok(C.locationAgreement(owner, at("2026-03-01T10:03")));
  // Agreeing doesn't share anything: each person switches it on.
  assert.equal(C.sharesLocation(owner, "d-b", at("2026-03-01T10:03")), false);
  assert.ok(C.setShareLocation(pup, true, P("2026-03-01T10:04")).ok);
  syncBoth(owner, pup, at("2026-03-01T10:05"));
  assert.equal(C.sharesLocation(owner, "d-b", at("2026-03-01T10:05")), true, "the owner sees the pup shares");
  assert.equal(C.sharesLocation(pup, "d-a", at("2026-03-01T10:05")), false, "the owner didn't switch theirs on");
  // The pup withdraws from the agreement: their sharing goes off and stays off.
  C.respondAgreement(pup, g.id, false, P("2026-03-01T11:00"));
  syncBoth(owner, pup, at("2026-03-01T11:01"));
  assert.equal(pup.settings.shareLocation, false);
  assert.equal(C.sharesLocation(owner, "d-b", at("2026-03-01T11:01")), false);
  C.respondAgreement(pup, g.id, true, P("2026-03-01T12:00"));
  syncBoth(owner, pup, at("2026-03-01T12:01"));
  assert.equal(C.sharesLocation(owner, "d-b", at("2026-03-01T12:01")), false, "agreeing again doesn't switch it back on");
});

test("location agreements travel apart, so a 2.10 phone still syncs; unknown future kinds are skipped (2.11)", () => {
  const { owner } = ownerPup();
  C.saveAgreement(owner, null, { kind: "location", title: "Share where we are" }, O("2026-03-01T10:00"));
  C.saveAgreement(owner, null, { kind: "rule", title: "Be kind" }, O("2026-03-01T10:00"));
  const p = JSON.parse(JSON.stringify(C.syncPayload(owner, at("2026-03-01T10:01"))));
  assert.deepEqual(p.data.agreements.map((a) => a.kind), ["rule"], "what a 2.10 phone reads has only kinds it knows");
  assert.deepEqual(p.data.agreementsMore.map((a) => a.kind), ["location"]);
  const v = C.validateSyncPayload(p);
  assert.ok(v.ok);
  assert.deepEqual(v.data.agreements.map((a) => a.kind).sort(), ["location", "rule"]);
  p.data.agreementsMore.push({ ...p.data.agreementsMore[0], id: "g-future", kind: "teleport" });
  assert.ok(C.validateSyncPayload(p).ok, "a kind from a later version doesn't break the sync");
});

// ------------------------------------------------------------ deadlines already over when set (2.13.3)

test("routines: made after today's time, it starts tomorrow and nothing is late or missed", () => {
  const { owner, pup } = missedSetup();
  const r = C.saveRoutine(owner, null, ROUTINE({ by: "10:30" }), O("2026-03-01T21:50")).routine;
  assert.equal(stepsOn(owner, "2026-03-01").length, 0, "no steps for today: its 10:30 was over");
  assert.equal(stepsOn(owner, "2026-03-02").length, 2, "tomorrow's are set out");
  syncBoth(owner, pup, at("2026-03-01T21:51"));
  C.processRoutines(pup, P("2026-03-01T21:52"));
  assert.equal(stepsOn(pup, "2026-03-01").length, 0, "the pup's phone agrees");
  assert.deepEqual(C.processMissed(pup, P("2026-03-01T21:53")), []);
  assert.equal(C.foldLedger(pup.ledger, "d-b").balance, 12, "no points taken");
  const b = C.routineBoard(pup, at("2026-03-01T21:53"))[0];
  assert.equal(b.startsOn, "2026-03-02");
  assert.equal(b.streak.current, 0);
  // Tomorrow it works as usual: unfinished steps are missed after 10:30.
  C.processRoutines(pup, P("2026-03-02T10:00"));
  assert.equal(C.routineBoard(pup, at("2026-03-02T10:00"))[0].startsOn, "");
  assert.equal(C.processMissed(pup, P("2026-03-02T10:32")).length, 2, "tomorrow's count");
  assert.ok(r);
});

test("routines: steps an older version set out after the deadline are taken away; on-time steps stay when edited later", () => {
  const { owner, pup } = missedSetup();
  const r = C.saveRoutine(owner, null, ROUTINE({ by: "10:30" }), O("2026-03-01T21:50")).routine;
  // What 2.13.2 did: today's steps, made at 21:50 although due at 10:30.
  for (const step of r.steps) owner.tasks.push({ id: `t-rt-${r.id.slice(3)}-20260301-${step.id}`, title: step.title, due: "2026-03-01T10:30", points: step.points, note: "", proof: null,
    repeat: C.defaultRepeat("none", "2026-03-01T10:30"), routineId: r.id, assignee: "d-b", seriesId: `s-${r.id}-${step.id}`, createdAt: at("2026-03-01T21:50"), updatedAt: at("2026-03-01T21:50"), updatedBy: "d-a", deleted: false });
  assert.deepEqual(C.processMissed(owner, O("2026-03-01T21:51")), [], "never missed");
  assert.equal(C.attention(owner, "d-b", at("2026-03-01T21:51")).filter((x) => x.kind === "late").length, 0, "not late");
  C.processRoutines(owner, O("2026-03-01T21:52"));
  assert.equal(stepsOn(owner, "2026-03-01").length, 0, "taken away");

  // A routine made in the morning: renaming it after 10:30 keeps today's steps (late, and missable as before).
  const { owner: o2, pup: p2 } = missedSetup();
  const r2 = C.saveRoutine(o2, null, ROUTINE({ by: "10:30" }), O("2026-03-01T10:05")).routine;
  C.saveRoutine(o2, r2.id, { ...ROUTINE({ by: "10:30" }), steps: r2.steps, title: "Mornings" }, O("2026-03-01T11:00"));
  assert.equal(stepsOn(o2, "2026-03-01").length, 2, "still there");
  assert.equal(C.processMissed(o2, O("2026-03-01T11:01")).length, 2, "and missed as before");
  // Moving the time earlier, to one already over, doesn't make today's steps late: they keep their time.
  const { owner: o3 } = missedSetup();
  const r3 = C.saveRoutine(o3, null, ROUTINE({ by: "12:00" }), O("2026-03-01T10:05")).routine;
  C.saveRoutine(o3, r3.id, { ...ROUTINE({ by: "10:00" }), steps: r3.steps }, O("2026-03-01T11:00"));
  assert.equal(stepsOn(o3, "2026-03-01").length, 2);
  assert.ok(stepsOn(o3, "2026-03-01").every((t) => t.due === "2026-03-01T12:00"), "today's stay at 12:00");
  assert.ok(stepsOn(o3, "2026-03-02").every((t) => t.due === "2026-03-02T10:00"), "tomorrow's take the new time");
  assert.ok(p2);
});

test("tasks: a deadline already over when it was set is never missed; a repeating task starts at its next one", () => {
  const { owner, pup } = missedSetup();
  const past = C.addTask(owner, { ...task("Already over"), due: "2026-03-01T10:00" }, O("2026-03-01T21:00")).task;
  assert.equal(past.due, "2026-03-01T10:00", "a one-off keeps the time it was given");
  assert.ok(C.setOutLate(owner, past));
  const daily = C.addTask(owner, { ...task("Daily"), due: "2026-03-01T10:30", repeat: { freq: "daily", interval: 1 } }, O("2026-03-01T21:50")).task;
  assert.equal(daily.due, "2026-03-02T10:30", "the first one is tomorrow");
  const fine = C.addTask(owner, task("On time"), O("2026-03-01T19:00")).task;
  syncBoth(owner, pup, at("2026-03-01T21:51"));
  const missed = C.processMissed(pup, P("2026-03-01T21:52"));
  assert.deepEqual(missed.map((e) => e.taskId), [fine.id], "only the one that could have been done in time");
  assert.equal(pup.tasks.find((t) => t.id === past.id).dueSetAt, at("2026-03-01T21:00"), "the time it was set syncs");
  // Moving a deadline into the past is the same as setting it there.
  const later = C.addTask(owner, { ...task("Moved"), due: "2026-03-02T20:00" }, O("2026-03-02T08:00")).task;
  C.updateTask(owner, later.id, { ...task("Moved"), due: "2026-03-02T07:00" }, O("2026-03-02T09:00"));
  assert.ok(C.setOutLate(owner, owner.tasks.find((t) => t.id === later.id)));
  assert.deepEqual(C.processMissed(owner, O("2026-03-02T09:02")).filter((e) => e.taskId === later.id), []);
  // Renaming an overdue task doesn't excuse it.
  const due = C.addTask(owner, { ...task("Due at noon"), due: "2026-03-02T12:00" }, O("2026-03-02T08:00")).task;
  C.updateTask(owner, due.id, { ...task("Due at noon!"), due: "2026-03-02T12:00" }, O("2026-03-02T11:59"));
  assert.equal(C.processMissed(owner, O("2026-03-02T12:01")).filter((e) => e.taskId === due.id).length, 1);
});

// ------------------------------------------------------------ more notifications (2.13.6)

test("notifications: finished, ticked off, routine done, forgiven, changed, removed, rewards, goals, agreements, breaks", () => {
  const { owner, pup } = missedSetup();
  const ids = (s, to, when) => C.alertsFor(s, to, at(when)).map((x) => x.id.split(":")[0] + (x.id.match(/:(mine|yours|yes|no|on|off)$/) || [""])[0]);
  const walk = C.addTask(owner, task("Walk"), O("2026-03-01T10:10")).task;
  const sit = C.addTask(owner, task("Sit"), O("2026-03-01T10:10")).task;
  const photo = C.addTask(owner, { ...task("Photo"), proof: { photos: 1, voice: false } }, O("2026-03-01T10:10")).task;
  syncBoth(owner, pup, at("2026-03-01T10:11"));
  // The pup finishes one; the owner ticks another off for them.
  assert.ok(C.completeTask(pup, walk.id, P("2026-03-01T10:12")).ok);
  assert.ok(C.completeTask(owner, sit.id, O("2026-03-01T10:12")).ok);
  assert.ok(ids(pup, "d-a", "2026-03-01T10:13").includes("dn:mine"), "the owner hears the pup finished a task");
  assert.ok(ids(owner, "d-b", "2026-03-01T10:13").includes("dn:yours"), "the pup hears the owner ticked theirs off");
  const fin = C.alertsFor(pup, "d-a", at("2026-03-01T10:13")).find((x) => x.id.startsWith("dn:"));
  assert.equal(fin.kind, "done"); assert.match(fin.title, /finished a task/); assert.match(fin.text, /Walk \(\+10 pts\)/);
  // Proof approved: "approved your task" only, not also "marked your task done".
  C.submitProof(pup, photo.id, { photos: ["ph-photo000001"], audio: "", note: "" }, P("2026-03-01T10:14"));
  syncBoth(owner, pup, at("2026-03-01T10:15"));
  const sub = owner.submissions.find((x) => x.taskId === photo.id);
  assert.ok(C.reviewProof(owner, sub.id, true, "", O("2026-03-01T10:16")).ok);
  const fromOwner = C.alertsFor(owner, "d-b", at("2026-03-01T10:17"));
  assert.equal(fromOwner.filter((x) => x.id.startsWith("dn:")).length, 1, "only the ticked-off one");
  assert.ok(fromOwner.some((x) => x.id.startsWith("pa:")));
  // A routine: one alert once every step of the day is done.
  const rt = C.saveRoutine(owner, null, ROUTINE({ by: "20:00", steps: [{ title: "Bed", points: 2 }, { title: "Water", points: 3 }] }), O("2026-03-01T10:20")).routine;
  syncBoth(owner, pup, at("2026-03-01T10:21"));
  const steps = stepsOn(pup, "2026-03-01");
  C.completeTask(pup, steps[0].id, P("2026-03-01T10:22"));
  assert.ok(!ids(pup, "d-a", "2026-03-01T10:23").includes("rf"), "not after one step");
  assert.ok(!ids(pup, "d-a", "2026-03-01T10:23").some((x) => x === "dn:mine" && false));
  C.completeTask(pup, steps[1].id, P("2026-03-01T10:24"));
  const rf = C.alertsFor(pup, "d-a", at("2026-03-01T10:25")).filter((x) => x.id.startsWith("rf:"));
  assert.equal(rf.length, 1); assert.match(rf[0].title, /finished Morning/); assert.match(rf[0].text, /2 steps \(\+5 pts\)/);
  assert.equal(C.alertsFor(pup, "d-a", at("2026-03-01T10:25")).filter((x) => x.id.startsWith("dn:")).length, 1, "steps aren't announced one by one");
  assert.ok(rt);
  // Changed, removed, a reward, a goal.
  const later = C.addTask(owner, task("Fetch"), O("2026-03-01T10:30")).task;
  const kept = C.addTask(owner, task("Brush"), O("2026-03-01T10:30")).task;
  C.updateTask(owner, kept.id, { ...task("Brush the coat"), due: "2026-03-01T21:00" }, O("2026-03-01T10:31"));
  C.updateTask(owner, later.id, { ...task("Fetch the ball"), due: "2026-03-01T21:00" }, O("2026-03-01T10:31"));
  C.deleteTask(owner, later.id, O("2026-03-01T10:32"));
  const changed = C.alertsFor(owner, "d-b", at("2026-03-01T10:34")).filter((x) => x.id.startsWith("te:"));
  assert.equal(changed.length, 1, "a removed task isn't also announced as changed");
  assert.equal(changed[0].text, "Brush the coat · due Mar 1, 21:00");
  C.saveReward(owner, null, { title: "Movie night", emoji: "🎬", cost: 20, description: "" }, O("2026-03-01T10:33"));
  const fromO = ids(owner, "d-b", "2026-03-01T10:34");
  for (const k of ["te", "tx", "rn"]) assert.ok(fromO.includes(k), k);
  // Agreements answered and a break.
  const g = C.saveAgreement(owner, null, { kind: "rule", title: "Bedtime 11", points: 0 }, O("2026-03-01T10:40")).agreement;
  syncBoth(owner, pup, at("2026-03-01T10:41"));
  C.respondAgreement(pup, g.id, true, P("2026-03-01T10:42"));
  pup.activity.push({ id: "a-p1", at: at("2026-03-01T10:43"), by: "d-b", type: "paused", ref: "", text: "" });
  const fromP = ids(pup, "d-a", "2026-03-01T10:44");
  assert.ok(fromP.includes("aa:yes") && fromP.includes("pz:on"), fromP.join(","));
  // A missed task forgiven.
  const miss = C.addTask(owner, { ...task("Late one"), due: "2026-03-01T11:00" }, O("2026-03-01T10:50")).task;
  syncBoth(owner, pup, at("2026-03-01T10:51"));
  pup.activity = pup.activity.filter((a) => a.type !== "paused");
  C.processMissed(owner, O("2026-03-01T11:02"));
  assert.ok(C.forgiveMiss(owner, miss.id, O("2026-03-01T11:05")).ok);
  assert.ok(ids(owner, "d-b", "2026-03-01T11:06").includes("fg"));
  // As equals, the pup's phone tells nothing to a partner who isn't their owner; nothing is ever sent to yourself.
  assert.equal(C.alertsFor(owner, "d-a", at("2026-03-01T11:06")).filter((x) => /^(dn|te|tx|rn)$/.test(x.id.split(":")[0])).length, 0);
});

// ------------------------------------------------------------ 2.13.7: locked when checked off, check-ins "Keep for"

test("a task checked off by the owner or approved after proof is locked; the pup's own tick can still be undone", () => {
  const { owner, pup } = ownerPup();
  const W = "2027-01-05T", t1 = { title: "Dishes", due: W + "20:00", points: 10, repeat: { freq: "none" } };
  const a = C.addTask(owner, t1, O(W + "09:00")).task;
  const b = C.addTask(owner, { ...t1, title: "Laundry" }, O(W + "09:00")).task;
  const p = C.addTask(owner, { ...t1, title: "Photo", proof: { photos: 1, voice: false } }, O(W + "09:00")).task;
  syncBoth(owner, pup, at(W + "09:01"));
  assert.equal(C.tickLocks(owner, a, "d-a"), true, "the owner ticking the pup's task locks it");
  assert.equal(C.tickLocks(pup, a, "d-b"), false);
  // The owner ticks one off: nobody can undo it, on either phone.
  assert.ok(C.completeTask(owner, a.id, O(W + "10:00")).ok);
  assert.equal(C.doneLocked(owner, a.id), true);
  assert.equal(C.reopenTask(owner, a.id, O(W + "10:01")).reason, "locked");
  syncBoth(owner, pup, at(W + "10:02"));
  assert.equal(C.reopenTask(pup, a.id, P(W + "10:03")).reason, "locked");
  // An older app sending a reopen anyway changes nothing.
  pup.ledger.push({ id: "l-old-reopen", type: "reopen", taskId: a.id, title: "Dishes", points: -10, at: at(W + "10:04"), by: "d-b", for: "d-b" });
  syncBoth(owner, pup, at(W + "10:05"));
  for (const s of [owner, pup]) { assert.ok(C.isDone(s, a.id)); assert.equal(C.foldLedger(s.ledger, "d-b").balance, 10); }
  // Proof approved by the owner: locked too.
  C.submitProof(pup, p.id, { photos: [PH(9)] }, P(W + "11:00"));
  syncBoth(owner, pup, at(W + "11:01"));
  assert.ok(C.reviewProof(owner, C.pendingSubmission(owner, p.id).id, true, {}, O(W + "11:02")).ok);
  assert.equal(C.doneLocked(owner, p.id), true);
  assert.equal(C.reopenTask(owner, p.id, O(W + "11:03")).reason, "locked");
  // The pup's own tick (a slip of the finger) can still be undone.
  assert.ok(C.completeTask(pup, b.id, P(W + "12:00")).ok);
  assert.equal(C.doneLocked(pup, b.id), false);
  assert.ok(C.reopenTask(pup, b.id, P(W + "12:01")).ok);
  // Completions from before 2.13.7 keep the old rule.
  const old = C.addTask(owner, { ...t1, title: "Old", due: "2026-12-01T20:00" }, as("d-a", "2026-12-01T09:00")).task;
  C.completeTask(owner, old.id, as("d-a", "2026-12-01T10:00"));
  assert.ok(C.reopenTask(owner, old.id, O(W + "13:00")).ok);
});

test("check-ins: 'Keep for' lists only recent ones and forgets older ones on this phone, keeping what streaks need", () => {
  const s = emptyState(at("2027-01-01T09:00"));
  const now = at("2027-02-01T12:00");
  const add = (when, color) => C.addCheckin(s, { color }, { now: at(when), by: DEV });
  add("2027-01-02T10:00", "green"); add("2027-01-03T10:00", "red"); add("2027-01-25T10:00", "green"); add("2027-02-01T09:00", "yellow");
  assert.equal(C.recentCheckins(s, now).length, 4, "Always by default");
  s.settings.checkinsKeep = "1d";
  assert.deepEqual(C.recentCheckins(s, now).map((c) => c.color), ["yellow"]);
  assert.equal(C.pruneCheckins(s, now), 1, "the old green one is forgotten");
  assert.deepEqual(s.checkins.map((c) => c.color).sort(), ["green", "red", "yellow"], "the last 2 weeks and old red stay");
  const back = C.loadState(C.serializeState(s), null, ctx(now));
  assert.equal(back.source, "v2");
  assert.equal(back.state.settings.checkinsKeep, "1d", "the choice is saved");
});

// ------------------------------------------------------------ 2.13.8: no edits once done or before the next one opens

test("a done task can't be edited; a repeating task's next copy only once it opens", () => {
  const { owner, pup } = ownerPup();
  const W = "2027-01-05T";
  const one = C.addTask(owner, { title: "Dishes", due: W + "20:00", points: 10, repeat: { freq: "none" } }, O(W + "09:00")).task;
  const daily = C.addTask(owner, { title: "Walk", due: W + "18:00", points: 5, repeat: { freq: "daily" } }, O(W + "09:00")).task;
  syncBoth(owner, pup, at(W + "09:01"));
  assert.equal(C.editLock(owner, one, at(W + "10:00")), "");
  assert.ok(C.updateTask(owner, one.id, { title: "Dishes + pans", due: W + "20:00", points: 10, repeat: { freq: "none" } }, O(W + "10:00")).ok);
  // Done (here by the owner, so it's locked too): no more changes.
  C.completeTask(owner, one.id, O(W + "11:00"));
  const r = C.updateTask(owner, one.id, { title: "Changed", due: W + "20:00", points: 50, repeat: { freq: "none" } }, O(W + "11:01"));
  assert.equal(r.ok, false); assert.equal(r.reason, "done");
  assert.equal(owner.tasks.find((t) => t.id === one.id).title, "Dishes + pans");
  // The pup's own tick: undo it first, then it can be changed again.
  syncBoth(owner, pup, at(W + "11:02"));
  C.completeTask(pup, daily.id, P(W + "12:00"));
  syncBoth(owner, pup, at(W + "12:01"));
  assert.equal(C.editLock(owner, daily, at(W + "12:02")), "done");
  const next = owner.tasks.find((t) => t.seriesId === daily.seriesId && t.id !== daily.id && !t.deleted);
  assert.ok(next, "the next copy is there");
  assert.equal(C.editLock(owner, next, at(W + "12:02")), "not-yet");
  assert.equal(C.updateTask(owner, next.id, { title: "Long walk", due: next.due, points: 5, repeat: { freq: "daily" } }, O(W + "12:03")).reason, "not-yet");
  assert.equal(C.editLock(owner, next, at("2027-01-06T00:01")), "", "it opens the next day");
  assert.ok(C.updateTask(owner, next.id, { title: "Long walk", due: next.due, points: 5, repeat: { freq: "daily" } }, O("2027-01-06T00:01")).ok);
  assert.ok(C.reopenTask(owner, daily.id, O(W + "12:04")).ok, "the pup's own tick isn't locked");
  assert.equal(C.editLock(owner, daily, at(W + "12:05")), "");
});

test("Completed lists only what was done within this phone's 'Keep for'; nothing is deleted", () => {
  const s = emptyState(at("2027-01-01T09:00"));
  const a = addT(s, { title: "Old one", due: "2027-01-02T20:00" }, "2027-01-01T09:00");
  const b = addT(s, { title: "New one", due: "2027-01-10T20:00" }, "2027-01-01T09:00");
  C.completeTask(s, a.id, ctx("2027-01-02T10:00"));
  C.completeTask(s, b.id, ctx("2027-01-10T10:00"));
  const now = at("2027-01-10T12:00");
  assert.deepEqual(C.visibleTasks(s, now).done.map((t) => t.title), ["New one", "Old one"]);
  s.settings.doneKeep = "1d";
  assert.deepEqual(C.visibleTasks(s, now).done.map((t) => t.title), ["New one"]);
  assert.equal(C.visibleTasks(s).done.length, 2, "without a time, everything (rules use this)");
  assert.equal(C.foldLedger(s.ledger).balance, a.points + b.points, "points stay");
  assert.equal(C.loadState(C.serializeState(s), null, ctx(now)).state.settings.doneKeep, "1d");
});

// ------------------------------------------------------------ 2.14: saved rewards (tickets)

function pupWithPoints(points) {
  const { owner, pup } = ownerPup();
  const W = "2027-02-01T";
  const r = C.saveReward(owner, null, { title: "Pick the next concert", emoji: "🎸", cost: 30, description: "" }, O(W + "09:00")).reward;
  const t = C.addTask(owner, { title: "Big job", due: W + "20:00", points, repeat: { freq: "none" } }, O(W + "09:00")).task;
  syncBoth(owner, pup, at(W + "09:01"));
  C.completeTask(pup, t.id, P(W + "10:00"));
  syncBoth(owner, pup, at(W + "10:01"));
  return { owner, pup, r, W };
}
const bal = (s) => C.foldLedger(s.ledger, "d-b").balance;

test("saved rewards: asked for later, approved with a use-by date, used by the pup when they choose", () => {
  const { owner, pup, r, W } = pupWithPoints(50);
  const q = C.sendRequest(pup, { kind: "reward", rewardId: r.id, later: true }, P(W + "11:00")).request;
  assert.equal(q.later, true);
  syncBoth(owner, pup, at(W + "11:01"));
  assert.equal(C.answerRequest(owner, q.id, true, { useBy: "2027-01-01" }, O(W + "11:02")).ok, false, "a past date is refused");
  const a = C.answerRequest(owner, q.id, true, { useBy: "2027-02-28" }, O(W + "11:02"));
  assert.ok(a.ok && a.ticket);
  syncBoth(owner, pup, at(W + "11:03"));
  for (const s of [owner, pup]) { assert.equal(bal(s), 20, "points spent when approved"); assert.equal(C.savedTickets(s, at(W + "12:00")).length, 1); }
  const tk = C.savedTickets(pup, at(W + "12:00"))[0];
  assert.equal(tk.holder, "d-b"); assert.equal(tk.emoji, "🎸");
  // Only the holder can use it or hand it back; the owner can't take it away, even through sync.
  assert.equal(C.useTicket(owner, tk.id, O(W + "12:00")).ok, false);
  assert.equal(C.returnTicket(owner, tk.id, O(W + "12:00")).ok, false);
  const forged = owner.tickets.find((t) => t.id === tk.id);
  Object.assign(forged, { status: "used", usedAt: at(W + "12:01"), updatedAt: at(W + "12:01"), updatedBy: "d-a" });
  syncBoth(owner, pup, at(W + "12:02"));
  for (const s of [owner, pup]) assert.equal(s.tickets.find((t) => t.id === tk.id).status, "saved", "a change by someone else never wins");
  // A reminder the day before it runs out, on the pup's phone only.
  pup.settings.notifications = true; owner.settings.notifications = true;
  assert.ok(C.computeReminders(pup, at(W + "12:00")).some((x) => x.id === "tk-" + tk.id.slice(3)));
  assert.ok(!C.computeReminders(owner, at(W + "12:00")).some((x) => x.id === "tk-" + tk.id.slice(3)));
  // The pup uses it weeks later; the owner hears about it.
  assert.ok(C.useTicket(pup, tk.id, P("2027-02-20T19:00")).ok);
  assert.equal(C.useTicket(pup, tk.id, P("2027-02-20T19:01")).ok, false, "once");
  const al = C.alertsFor(pup, "d-a", at("2027-02-20T19:05")).find((x) => x.id === "tku:" + tk.id);
  assert.ok(al); assert.equal(al.kind, "ticket-used"); assert.match(al.text, /Pick the next concert/);
  syncBoth(owner, pup, at("2027-02-20T19:06"));
  assert.equal(owner.tickets.find((t) => t.id === tk.id).status, "used");
  assert.equal(bal(owner), 20, "no points change on use");
  assert.equal(C.alertsFor(pup, "d-a", at("2027-02-20T19:05")).filter((x) => x.kind === "reward-used").length, 0, "saving isn't 'used a reward'");
});

test("saved rewards: handing back returns the points (the owner's phone accepts it); running out does too", () => {
  const { owner, pup, r, W } = pupWithPoints(70);
  const q1 = C.sendRequest(pup, { kind: "reward", rewardId: r.id, later: true }, P(W + "11:00")).request;
  const q2 = C.sendRequest(pup, { kind: "reward", rewardId: r.id, later: true }, P(W + "11:00")).request;
  syncBoth(owner, pup, at(W + "11:01"));
  C.answerRequest(owner, q1.id, true, {}, O(W + "11:02"));
  C.answerRequest(owner, q2.id, true, { useBy: "2027-02-03" }, O(W + "11:02"));
  syncBoth(owner, pup, at(W + "11:03"));
  assert.equal(bal(pup), 10);
  const [t1] = [pup.tickets.find((t) => t.requestId === q1.id)];
  const back = C.returnTicket(pup, t1.id, P(W + "12:00"));
  assert.ok(back.ok); assert.equal(back.points, 30);
  syncBoth(owner, pup, at(W + "12:01"));
  for (const s of [owner, pup]) assert.equal(bal(s), 40, "the refund counts on both phones");
  // A made-up refund for more than was paid is refused by the owner's phone.
  pup.ledger.push({ id: "l-tkr-tk-fake", type: "adjust", points: 99, at: at(W + "12:02"), by: "d-b", for: "d-b", title: "↩️ fake" });
  syncBoth(owner, pup, at(W + "12:03"));
  assert.equal(bal(owner), 40, "the owner's phone doesn't count it");
  pup.ledger = pup.ledger.filter((e) => e.id !== "l-tkr-tk-fake");
  // The second one isn't used by Feb 3: it runs out and the points come back (on whichever phone notices first).
  const later = at("2027-02-04T08:00");
  assert.equal(C.savedTickets(owner, later).length, 0);
  C.settleTickets(owner, later);
  C.settleTickets(pup, later);
  syncBoth(owner, pup, later + 60000);
  for (const s of [owner, pup]) {
    assert.equal(bal(s), 70, "all points back");
    assert.equal(s.tickets.find((t) => t.requestId === q2.id).status, "expired");
    assert.equal(s.ledger.filter((e) => e.id.startsWith("l-tkr-")).length, 2, "one refund each, never twice");
  }
});

test("saved rewards: gifts cost nothing; as switches a reward can be saved; older partners lose nothing", () => {
  const { owner, pup, r, W } = pupWithPoints(10);
  assert.equal(C.giftTicket(owner, { title: "" }, O(W + "12:00")).ok, false);
  const g = C.giftTicket(owner, { rewardId: r.id, note: "You earned it", useBy: "" }, O(W + "12:00"));
  assert.ok(g.ok); assert.equal(g.ticket.cost, 0); assert.equal(g.ticket.holder, "d-b");
  const al = C.alertsFor(owner, "d-b", at(W + "12:05")).find((x) => x.id === "tkg:" + g.ticket.id);
  assert.equal(al.kind, "ticket-gift"); assert.match(al.text, /You earned it/);
  syncBoth(owner, pup, at(W + "12:06"));
  assert.equal(bal(pup), 10, "a gift costs nothing");
  assert.ok(C.returnTicket(pup, g.ticket.id, P(W + "13:00")).ok);
  assert.equal(bal(pup), 10, "and gives nothing back");
  // As switches: asked for and approved, and it can wait as a ticket.
  const { a, b } = linked();
  const rw = C.saveReward(b, null, { title: "Breakfast in bed", emoji: "🥞", cost: 5, description: "" }, as("d-b", W + "09:00")).reward;
  const t = C.addTask(b, { title: "Job", due: W + "20:00", points: 10, repeat: { freq: "none" } }, as("d-b", W + "09:00")).task;
  syncBoth(a, b, at(W + "09:01"));
  C.completeTask(a, t.id, as("d-a", W + "10:00"));
  assert.equal(C.redeemReward(a, rw.id, as("d-a", W + "11:00"), { later: true }).reason, "request", "no helping yourself (2.24.0)");
  const ask = C.sendRequest(a, { kind: "reward", rewardId: rw.id, later: true }, as("d-a", W + "11:00")).request;
  syncBoth(a, b, at(W + "11:01"));
  assert.ok(C.answerRequest(b, ask.id, true, {}, as("d-b", W + "11:02")).ticket);
  syncBoth(a, b, at(W + "11:03"));
  assert.equal(C.foldLedger(a.ledger, "d-a").balance, 5);
  // A partner on an older version sends no tickets: ours stay.
  const old = C.syncPayload(b, at(W + "11:06")); delete old.data.tickets;
  const v = C.validateSyncPayload(JSON.parse(JSON.stringify(old)));
  C.applyMerge(a, C.mergeShared(a, v.data), at(W + "11:07"));
  assert.equal(C.savedTickets(a, at(W + "11:08")).length, 1);
  // Saved in a backup and loaded again.
  assert.equal(C.loadState(C.serializeState(a), null, ctx(at(W + "11:09"))).state.tickets.length, 1);
});

// ------------------------------------------------------------------ clock-proof changes (2.14.2)

test("2.14.2: a change always wins over the version it replaced, even with a slow or fast clock", () => {
  assert.equal(C.nextStamp(100, 50), 101, "slow clock: just after what it replaces");
  assert.equal(C.nextStamp(100, 500), 500, "normal: the phone's own time");
  assert.equal(C.nextStamp(undefined, 7), 7);

  // Switches. A's clock is an hour ahead when editing their task for B, then put right (before 2.24, B could edit it too).
  const { a, b } = linked();
  const t = C.addTask(a, task("Walk"), as("d-a", "2026-03-01T10:00")).task;
  syncBoth(a, b, at("2026-03-01T10:01"));
  assert.ok(C.updateTask(a, t.id, { ...task("Walk (A, clock ahead)") }, as("d-a", "2026-03-01T11:05")).ok);
  syncBoth(a, b, at("2026-03-01T10:06"));
  assert.ok(C.updateTask(a, t.id, { ...task("Walk (later)") }, as("d-a", "2026-03-01T10:07")).ok);
  syncBoth(a, b, at("2026-03-01T10:08"));
  for (const s of [a, b]) assert.equal(s.tasks.find((x) => x.id === t.id).title, "Walk (later)", "the later edit wins on both phones");

  // Deleting with a slow clock still deletes on both phones.
  assert.ok(C.deleteTask(a, t.id, as("d-a", "2026-03-01T09:00")).ok);
  syncBoth(a, b, at("2026-03-01T10:09"));
  for (const s of [a, b]) assert.equal(s.tasks.find((x) => x.id === t.id).deleted, true);

  // Rewards: an edit and a removal made with a slow clock.
  const r = C.saveReward(a, null, { title: "Movie night", emoji: "🎬", cost: 20, description: "" }, as("d-a", "2026-03-01T11:10")).reward;
  delete r.for; // one from before 2.24: either may change it
  syncBoth(a, b, at("2026-03-01T10:10"));
  assert.ok(C.saveReward(b, r.id, { title: "Movie night out", emoji: "🎬", cost: 25, description: "" }, as("d-b", "2026-03-01T10:11")).ok);
  syncBoth(a, b, at("2026-03-01T10:12"));
  for (const s of [a, b]) assert.equal(s.rewards.find((x) => x.id === r.id).cost, 25);
  assert.ok(C.deleteReward(b, r.id, as("d-b", "2026-03-01T10:13")).ok);
  syncBoth(a, b, at("2026-03-01T10:14"));
  for (const s of [a, b]) assert.equal(s.rewards.find((x) => x.id === r.id).deleted, true);
});

test("2.14.2: pausing still reaches the partner after this phone's clock went back", () => {
  const { a, b } = linked();
  // B's clock was set a day ahead when it last synced, then put right: A holds B's profile stamped in the "future".
  const oneWay = (from, to, fromNow, toNow) => {
    const p = C.validateSyncPayload(JSON.parse(JSON.stringify(C.syncPayload(from, fromNow))));
    assert.ok(p.ok);
    C.applyMerge(to, C.mergeShared(to, p.data), toNow);
  };
  oneWay(b, a, at("2026-03-02T10:00"), at("2026-03-01T10:00"));
  assert.equal(a.members["d-b"].updatedAt, at("2026-03-02T10:00"));
  b.settings.paused = true; C.touchMember(b, at("2026-03-01T10:05"));
  syncBoth(a, b, at("2026-03-01T10:06"));
  assert.equal(a.members["d-b"].paused, true, "the partner sees the pause at once");
  b.settings.paused = false; C.touchMember(b, at("2026-03-01T10:07"));
  syncBoth(a, b, at("2026-03-01T10:08"));
  assert.equal(a.members["d-b"].paused, false);
});

test("2.14.2: tick, undo, tick again with a slow clock leaves the task done once", () => {
  const s = emptyState();
  const t = addT(s, {});
  assert.ok(C.completeTask(s, t.id, ctx("2026-03-01T10:00")).ok);
  assert.ok(C.reopenTask(s, t.id, ctx("2026-03-01T10:00")).ok, "undone in the same millisecond");
  assert.ok(C.completeTask(s, t.id, ctx("2026-03-01T09:30")).ok, "ticked again with the clock half an hour behind");
  const f = C.foldLedger(s.ledger);
  assert.ok(f.done.has(t.id), "done after the second tick");
  assert.equal(f.balance, 10, "points counted once");
  const [c1, r1, c2] = s.ledger.filter((e) => e.taskId === t.id);
  assert.ok(c1.at < r1.at && r1.at < c2.at, "ledger order follows what happened");
});

// ------------------------------------------------------------ 2.16.0: start days and "can't be done before"

test("2.16.0: a task locked until a set time can't be ticked before it, on either phone, and the owner can still edit it", () => {
  const { owner, pup } = ownerPup();
  assert.equal(C.addTask(owner, { ...task("Too soon"), due: "2026-03-02T20:00", notBefore: "2026-03-03T00:00" }, O("2026-03-01T10:00")).errors[0].field, "notBefore", "it has to open before it's due");
  assert.equal(C.addTask(owner, { ...task("Bad"), notBefore: "tomorrow" }, O("2026-03-01T10:00")).errors[0].field, "notBefore");
  const t = C.addTask(owner, { ...task("Tomorrow only"), due: "2026-03-02T20:00", notBefore: "2026-03-02T00:00" }, O("2026-03-01T10:00")).task;
  assert.equal(t.notBefore, "2026-03-02T00:00");
  assert.equal(C.addTask(owner, task("Any time"), O("2026-03-01T10:00")).task.notBefore, undefined, "nothing stored when not set");
  syncBoth(owner, pup, at("2026-03-01T10:01"));
  const there = pup.tasks.find((x) => x.id === t.id);
  assert.equal(there.notBefore, "2026-03-02T00:00", "it travels with the task");
  const early = C.completeTask(pup, t.id, P("2026-03-01T12:00"));
  assert.equal(early.reason, "not-yet");
  assert.equal(early.opensAt, at("2026-03-02T00:00"));
  assert.equal(C.completeTask(owner, t.id, O("2026-03-01T12:00")).reason, "not-yet", "not by the owner either");
  assert.equal(C.editLock(owner, t, at("2026-03-01T12:00")), "", "the owner can still change it");

  // An edited (or old) app ticks it anyway: the owner's phone doesn't take a tick dated before it opened.
  pup.ledger.push({ id: "l-forged", type: "complete", taskId: t.id, title: t.title, points: 10, at: at("2026-03-01T12:00"), by: "d-b", for: "d-b", due: t.due });
  syncBoth(owner, pup, at("2026-03-01T12:01"));
  assert.ok(!owner.ledger.some((e) => e.id === "l-forged"));
  pup.ledger = pup.ledger.filter((e) => e.id !== "l-forged");

  assert.ok(C.completeTask(pup, t.id, P("2026-03-02T08:00")).ok, "open from its time");
  syncBoth(owner, pup, at("2026-03-02T08:01"));
  assert.equal(C.foldLedger(owner.ledger, "d-b").balance, 10);

  // Taking the lock off.
  const u = C.addTask(owner, { ...task("Later"), due: "2026-03-05T20:00", notBefore: "2026-03-05T00:00" }, O("2026-03-02T09:00")).task;
  assert.ok(C.updateTask(owner, u.id, { ...task("Later"), due: "2026-03-05T20:00", notBefore: "" }, O("2026-03-02T09:01")).ok);
  assert.equal(owner.tasks.find((x) => x.id === u.id).notBefore, undefined);
  assert.ok(C.completeTask(owner, u.id, O("2026-03-02T09:02")).ok);
});

test("2.16.0: on a repeating task only the first copy waits for its set time; backups keep it", () => {
  const s = emptyState();
  const t = addT(s, { due: "2026-03-03T08:00", repeat: { freq: "daily", interval: 1 }, notBefore: "2026-03-03T00:00" });
  assert.equal(C.completeTask(s, t.id, ctx("2026-03-02T09:00")).reason, "not-yet");
  const r = C.completeTask(s, t.id, ctx("2026-03-03T07:00"));
  assert.ok(r.ok);
  assert.equal(r.next.notBefore, undefined, "the next one opens on its own day as before");
  assert.equal(C.opensAt(s, r.next), at("2026-03-04T00:00"));
  const back = C.validateData(JSON.parse(JSON.stringify(s)));
  assert.ok(back.ok, JSON.stringify(back.errors));
  assert.equal(back.data.tasks.find((x) => x.id === t.id).notBefore, "2026-03-03T00:00");
});

test("2.16.0: a routine can start on a later day (say tomorrow, when today's is already done)", () => {
  const { owner, pup } = ownerPup();
  assert.equal(C.saveRoutine(owner, null, ROUTINE({ start: "March 2" }), O("2026-03-01T07:00")).errors[0].field, "start");
  const r = C.saveRoutine(owner, null, ROUTINE({ start: "2026-03-02" }), O("2026-03-01T07:00")).routine;
  assert.equal(r.start, "2026-03-02");
  assert.equal(stepsOn(owner, "2026-03-01").length, 0, "nothing today");
  assert.equal(stepsOn(owner, "2026-03-02").length, 2, "tomorrow's are set out");
  const b = C.routineBoard(owner, at("2026-03-01T07:01"))[0];
  assert.equal(b.later, true);
  assert.equal(b.startsOn, "2026-03-02");
  syncBoth(owner, pup, at("2026-03-01T07:02"));
  C.processRoutines(pup, P("2026-03-01T07:03"));
  assert.equal(stepsOn(pup, "2026-03-01").length, 0, "the pup's phone agrees");
  assert.equal(C.routineBoard(pup, at("2026-03-02T07:00"))[0].later, false, "and on the day it's on");

  // Made today, then moved to tomorrow: today's steps go (nothing happened to them), tomorrow's stay.
  const m = C.saveRoutine(owner, null, ROUTINE({ title: "Water" }), O("2026-03-01T07:10")).routine;
  assert.equal(stepsOn(owner, "2026-03-01").filter((t) => t.routineId === m.id).length, 2);
  C.saveRoutine(owner, m.id, ROUTINE({ title: "Water", start: "2026-03-02" }), O("2026-03-01T07:11"));
  assert.equal(stepsOn(owner, "2026-03-01").filter((t) => t.routineId === m.id).length, 0);
  assert.equal(stepsOn(owner, "2026-03-02").filter((t) => t.routineId === m.id).length, 2);

  // One that has started keeps its start (and streak) when edited with today's date, as the form sends it.
  C.saveRoutine(owner, m.id, ROUTINE({ title: "Water", start: "2026-03-05" }), O("2026-03-05T07:00"));
  assert.equal(C.findRoutine(owner, m.id).start, "2026-03-02");
  // A past day for one that hasn't started yet means today.
  const n = C.saveRoutine(owner, null, ROUTINE({ title: "Later", start: "2026-03-20" }), O("2026-03-05T07:00")).routine;
  C.saveRoutine(owner, n.id, ROUTINE({ title: "Later", start: "2026-03-01" }), O("2026-03-05T07:01"));
  assert.equal(C.findRoutine(owner, n.id).start, "2026-03-05");
  assert.equal(C.routineStartFrom("2030-01-01", "2026-03-05", at("2026-03-05T07:00")), "2027-03-05", "at most a year ahead");
});

// ------------------------------------------------------------------ messages on done tasks (2.18.3)

test("task messages: one per person on a done task, changed or removed only by its writer", () => {
  const { owner, pup } = ownerPup();
  const t = C.addTask(owner, task("Water the plants"), O("2026-03-01T09:10")).task;
  syncBoth(owner, pup, at("2026-03-01T09:11"));
  assert.equal(C.setTaskMessage(pup, t.id, "Not yet", P("2026-03-01T09:12")).reason, "not-done", "only on a done task");
  assert.ok(C.completeTask(pup, t.id, P("2026-03-01T09:20")).ok);
  assert.ok(C.setTaskMessage(pup, t.id, "  All of them, even the cactus  ", P("2026-03-01T09:21")).ok);
  assert.ok(C.setTaskMessage(pup, t.id, "All of them, even the cactus 🌵", P("2026-03-01T09:22")).ok, "a second write changes it");
  assert.equal(pup.taskNotes.length, 1, "one per person per task");
  syncBoth(owner, pup, at("2026-03-01T09:23"));
  assert.ok(C.setTaskMessage(owner, t.id, "Good pup!", O("2026-03-01T09:30")).ok);
  syncBoth(owner, pup, at("2026-03-01T09:31"));
  for (const s of [owner, pup]) assert.deepEqual(C.taskMessages(s, t.id).map((n) => [n.by, n.text]), [["d-b", "All of them, even the cactus 🌵"], ["d-a", "Good pup!"]]);
  assert.equal(C.myTaskMessage(owner, t.id, "d-a").text, "Good pup!");

  // The owner's phone can't change the pup's message, nor write one in the pup's name.
  const mine = owner.taskNotes.find((n) => n.by === "d-b");
  mine.text = "I was lazy"; mine.updatedAt = at("2026-03-01T10:00"); mine.updatedBy = "d-a";
  owner.taskNotes.push({ id: "tn-forged1", taskId: t.id, by: "d-b", text: "Please punish me", at: at("2026-03-01T10:00"), updatedAt: at("2026-03-01T10:00"), updatedBy: "d-a", deleted: false });
  syncBoth(owner, pup, at("2026-03-01T10:01"));
  assert.deepEqual(C.taskMessages(pup, t.id).map((n) => n.text), ["All of them, even the cactus 🌵", "Good pup!"]);

  // Removing: an empty message takes it away on both phones.
  assert.ok(C.setTaskMessage(owner, t.id, "", O("2026-03-01T10:05")).removed);
  syncBoth(owner, pup, at("2026-03-01T10:06"));
  assert.deepEqual(C.taskMessages(pup, t.id).map((n) => n.by), ["d-b"]);
});

test("task messages: an older partner sends none (ours stay), they survive a backup, and bad ones are refused", () => {
  const { owner, pup } = ownerPup();
  const t = C.addTask(owner, task("Stretch"), O("2026-03-01T09:10")).task;
  C.completeTask(owner, t.id, O("2026-03-01T09:20"));
  C.setTaskMessage(owner, t.id, "Watched you do it, good job", O("2026-03-01T09:21"));
  syncBoth(owner, pup, at("2026-03-01T09:22"));
  const old = C.syncPayload(pup, at("2026-03-01T09:23")); delete old.data.taskNotes;
  const v = C.validateSyncPayload(JSON.parse(JSON.stringify(old)));
  assert.ok(v.ok);
  C.applyMerge(owner, C.mergeShared(owner, v.data), at("2026-03-01T09:24"));
  assert.equal(C.taskMessages(owner, t.id).length, 1);
  assert.equal(C.taskMessages(C.loadState(C.serializeState(pup), null, ctx(at("2026-03-01T09:25"))).state, t.id)[0].text, "Watched you do it, good job");
  const bad = C.syncPayload(owner, at("2026-03-01T09:26"));
  bad.data.taskNotes = [{ ...bad.data.taskNotes[0], text: "x".repeat(500) }];
  assert.equal(C.validateSyncPayload(JSON.parse(JSON.stringify(bad))).ok, false, "too long");
});

test("requests about one task (2.18.6): pause until a day, take off for good, or change; only approving does it", () => {
  const { owner, pup } = ownerPup();
  owner.profile.name = "Alex"; C.touchMember(owner, at("2026-03-01T09:03"));
  const water = C.addTask(owner, { title: "Drink water", due: "2026-03-01T20:00", points: 5, repeat: { freq: "daily" } }, O("2026-03-01T09:05")).task;
  const walk = C.addTask(owner, task("Walk"), O("2026-03-01T09:05")).task;
  syncBoth(owner, pup, at("2026-03-01T09:06"));
  const ask = (input, when) => C.sendRequest(pup, { kind: "task", ...input }, P(when || "2026-03-01T10:00"));
  // What can and can't be asked.
  assert.match(ask({ taskId: water.id }).errors[0].message, /what should happen/);
  assert.match(ask({ taskId: water.id, change: "pause", until: "2026-03-01" }).errors[0].message, /after today/);
  assert.match(ask({ taskId: water.id, change: "pause", until: "2026-07-01" }).errors[0].message, /at most 90 days/);
  assert.match(ask({ taskId: water.id, change: "pause", until: "nope" }).errors[0].message, /day it should come back/);
  assert.match(ask({ taskId: walk.id, change: "change", text: "" }).errors[0].message, /what should change/);
  assert.match(ask({ taskId: "t-nothing-here", change: "remove" }).errors[0].message, /done or gone/);
  assert.equal(C.sendRequest(owner, { kind: "task", taskId: water.id, change: "remove" }, O("2026-03-01T10:00")).ok, false, "requests go from the pup");
  // Pause the daily task until the 4th: the request says it in words too (older apps show only the text).
  const p = ask({ taskId: water.id, change: "pause", until: "2026-03-04", text: "Away at my sister's" });
  assert.ok(p.ok, JSON.stringify(p.errors));
  assert.equal(p.request.text, "⏸️ Pause “Drink water” until Mar 4: Away at my sister's");
  assert.deepEqual([p.request.taskId, p.request.change, p.request.until], [water.id, "pause", "2026-03-04"]);
  assert.match(ask({ taskId: water.id, change: "remove" }).errors[0].message, /already a request about this task/);
  // The pup's phone can't make it happen: only the owner's answer does.
  assert.equal(C.answerRequest(pup, p.request.id, true, {}, P("2026-03-01T10:01")).ok, false);
  syncBoth(owner, pup, at("2026-03-01T10:02"));
  const forged = JSON.parse(JSON.stringify(pup));
  forged.requests.find((q) => q.id === p.request.id).status = "approved";
  forged.requests.find((q) => q.id === p.request.id).updatedAt = at("2026-03-01T10:03");
  const before = JSON.stringify(owner.tasks);
  syncBoth(owner, forged, at("2026-03-01T10:03"));
  assert.equal(JSON.stringify(owner.tasks), before, "a forged approval changes no task");
  owner.requests.find((q) => q.id === p.request.id).status = "pending"; // back to the real state for the rest
  const okP = C.answerRequest(owner, p.request.id, true, { reply: "Have fun" }, O("2026-03-01T10:05"));
  assert.ok(okP.ok, JSON.stringify(okP.errors));
  const moved = owner.tasks.find((t) => t.id === water.id);
  assert.equal(moved.due, "2026-03-04T20:00"); assert.equal(moved.notBefore, "2026-03-04T00:00");
  syncBoth(owner, pup, at("2026-03-01T10:06"));
  assert.equal(pup.tasks.find((t) => t.id === water.id).due, "2026-03-04T20:00", "the pup's phone gets the pause");
  assert.equal(C.completeTask(pup, water.id, P("2026-03-02T12:00")).reason, "not-yet", "can't be done during the pause");
  assert.equal(C.completeTask(pup, water.id, P("2026-03-04T12:00")).ok, true, "back on the day");
  // Take the walk off for good: approving deletes it; declining would have left it.
  const r = ask({ taskId: walk.id, change: "remove", text: "My knee" }, "2026-03-01T10:10");
  assert.ok(r.ok); assert.equal(r.request.text, "🗑️ Take “Walk” off for good: My knee");
  syncBoth(owner, pup, at("2026-03-01T10:11"));
  assert.ok(C.answerRequest(owner, r.request.id, true, {}, O("2026-03-01T10:12")).ok);
  syncBoth(owner, pup, at("2026-03-01T10:13"));
  assert.equal(pup.tasks.find((t) => t.id === walk.id).deleted, true);
  // A change is the owner's to make: approving leaves the task as it is (the app opens the editor).
  const tidy = C.addTask(owner, task("Tidy"), O("2026-03-01T10:14")).task;
  syncBoth(owner, pup, at("2026-03-01T10:15"));
  const c = ask({ taskId: tidy.id, change: "change", text: "Can it be 15 minutes?" }, "2026-03-01T10:16");
  assert.equal(c.request.text, "✏️ Change “Tidy”: Can it be 15 minutes?");
  syncBoth(owner, pup, at("2026-03-01T10:17"));
  assert.ok(C.answerRequest(owner, c.request.id, true, {}, O("2026-03-01T10:18")).ok);
  assert.equal(owner.tasks.find((t) => t.id === tidy.id).deleted, false);
  // Routine steps can ask to pause or be taken off too (2.20.2; see the step-pause test).
  C.saveRoutine(owner, null, ROUTINE(), O("2026-03-01T07:00"));
  syncBoth(owner, pup, at("2026-03-01T10:20"));
  const step = pup.tasks.find((t) => t.routineId && !t.deleted);
  assert.ok(step, "the routine made its steps"); assert.ok(ask({ taskId: step.id, change: "pause", until: "2026-03-03" }, "2026-03-01T10:21").ok);
});

test("requests about one task survive an older owner app, a backup, and refuse bad fields", () => {
  const { owner, pup } = ownerPup();
  const t = C.addTask(owner, task("Stretch"), O("2026-03-01T09:05")).task;
  syncBoth(owner, pup, at("2026-03-01T09:06"));
  const q = C.sendRequest(pup, { kind: "task", taskId: t.id, change: "pause", until: "2026-03-05" }, P("2026-03-01T10:00")).request;
  // An older owner app keeps only the fields it knows, and answers.
  const old = JSON.parse(JSON.stringify(C.syncPayload(pup, at("2026-03-01T10:01"))));
  const oq = old.data.requests.find((x) => x.id === q.id);
  delete oq.taskId; delete oq.change; delete oq.until;
  Object.assign(oq, { status: "approved", updatedAt: at("2026-03-01T10:05"), updatedBy: "d-a" });
  const v = C.validateSyncPayload(old);
  assert.ok(v.ok);
  C.applyMerge(pup, C.mergeShared(pup, v.data), at("2026-03-01T10:06"));
  const mine = pup.requests.find((x) => x.id === q.id);
  assert.equal(mine.status, "approved"); assert.equal(mine.taskId, t.id); assert.equal(mine.until, "2026-03-05");
  // Backups keep them; bad ones are refused.
  const back = JSON.parse(JSON.stringify(C.serializeBackup(pup, 1)));
  assert.ok(C.parseBackup(JSON.stringify(back), P("2026-03-01T10:07")).ok);
  assert.equal(back.data.requests.find((x) => x.id === q.id).change, "pause");
  back.data.requests.find((x) => x.id === q.id).change = "explode";
  assert.equal(C.parseBackup(JSON.stringify(back), P("2026-03-01T10:07")).ok, false);
});

// ------------------------------------------------------------------ walking routes (2.19.0)
// Made-up places (a field in the Alps), nowhere near anyone's home.
const W0 = [46.5, 8.0];
const mPerLat = 111195, mPerLng = 111195 * Math.cos(46.5 * Math.PI / 180);
const off = (dx, dy) => [W0[0] + dy / mPerLat, W0[1] + dx / mPerLng]; // metres east / north of W0 → [lat, lng]
let seed = 1;
const rnd = () => { seed = (seed * 16807) % 2147483647; return (seed - 1) / 2147483646; };
/** Fixes walking along a list of [x, y] metre waypoints at `speed` m/s, one every `every` s, with GPS noise. */
function walkFixes(way, o) {
  const opt = { speed: 1.4, every: 3, noise: 4, acc: 8, start: at("2026-03-01T10:00"), ...(o || {}) };
  seed = opt.seed || 7;
  const fixes = [];
  let t = opt.start, walked = 0;
  for (let i = 1; i < way.length; i++) {
    const [ax, ay] = way[i - 1], [bx, by] = way[i], len = Math.hypot(bx - ax, by - ay), steps = Math.max(1, Math.round(len / (opt.speed * opt.every)));
    for (let k = i === 1 ? 0 : 1; k <= steps; k++) {
      const f = k / steps, x = ax + f * (bx - ax) + (rnd() - 0.5) * 2 * opt.noise, y = ay + f * (by - ay) + (rnd() - 0.5) * 2 * opt.noise;
      const [lat, lng] = off(x, y);
      walked += k === 0 ? 0 : len / steps;
      fixes.push({ lat, lng, acc: opt.acc, at: t, mock: !!opt.mock, ...(opt.stride ? { steps: Math.floor(walked / opt.stride) } : {}) });
      t += opt.every * 1000;
    }
  }
  return fixes;
}
const L_WAY = [[0, 0], [600, 0], [600, 400]]; // 600 m east, then 400 m north: 1 km
const L_ROUTE = () => C.makeRoute(L_WAY.map(([x, y]) => off(x, y)), { corridor: 40 }).route;

test("routes: made from points, simplified, length worked out again, bad ones refused", () => {
  const r = L_ROUTE();
  assert.ok(r, "a route");
  assert.equal(r.pts.length, 3);
  assert.ok(Math.abs(r.len - 1000) < 10, `length ${r.len}`);
  assert.equal(r.corridor, 40); assert.equal(r.auto, 0); assert.equal(r.src, "rec");
  // A straight line of 500 points becomes 2; a wiggly circle of 2000 fits in 400.
  const line = Array.from({ length: 500 }, (_, i) => off(i * 2, 0));
  assert.equal(C.makeRoute(line).route.pts.length, 2);
  const circle = Array.from({ length: 2000 }, (_, i) => off(300 * Math.cos(i / 2000 * 2 * Math.PI), 300 * Math.sin(i / 2000 * 2 * Math.PI)));
  const c = C.makeRoute(circle).route;
  assert.ok(c.pts.length >= 10 && c.pts.length <= C.LIMITS.routePoints, `${c.pts.length} points`);
  assert.ok(Math.abs(c.len - 2 * Math.PI * 300) < 30, `circle length ${c.len}`);
  const zigzag = Array.from({ length: 3000 }, (_, i) => off(i * 3, 100 * Math.sin(i / 30))); // a winding path too detailed for 400 points
  const z = C.makeRoute(zigzag).route;
  assert.ok(z.pts.length <= C.LIMITS.routePoints && z.pts.length >= 50, `${z.pts.length} points`);
  assert.ok(Math.abs(z.len - C.makeRoute(zigzag.slice(0, 3000)).route.len) < 1 && z.len > 9000, `winding length ${z.len}`);
  assert.match(C.makeRoute([off(0, 0), off(30, 0)]).error, /shorter than 50/);
  assert.match(C.makeRoute([off(0, 0)]).error, /no path/);
  assert.match(C.makeRoute([[0, 0], [1.5, 0]]).error, /longer than 100 km/);
  assert.match(C.makeRoute([[95, 0], [96, 1]]).error, /no path/, "impossible coordinates are dropped");
  // normalizeRoute: a forged length is replaced; bad points refuse the whole route; corridor and auto are kept in range.
  assert.equal(C.normalizeRoute({ ...r, len: 5 }).len, r.len);
  assert.equal(C.normalizeRoute({ ...r, pts: [[1.5, 2], [3, 4]] }), null);
  assert.equal(C.normalizeRoute({ ...r, pts: [r.pts[0]] }), null);
  assert.equal(C.normalizeRoute({ ...r, pts: [[91 * 100000, 0], [0, 0]] }), null);
  assert.equal(C.normalizeRoute({ ...r, corridor: 33 }).corridor, 40);
  assert.equal(C.normalizeRoute({ ...r, auto: 40 }).auto, 0);
  assert.equal(C.normalizeRoute({ ...r, auto: 85 }).auto, 85);
  assert.equal(C.normalizeRoute({ ...r, src: "evil" }).src, "rec");
});

test("routes: GPX files are read on the phone (tracks, else route points), junk gives nothing", () => {
  const gpx = `<?xml version="1.0"?><gpx version="1.1" creator="x"><trk><name>Walk</name><trkseg>
    <trkpt lat="46.5" lon="8.0"><ele>500</ele></trkpt><trkpt lon='8.01' lat='46.5'/><trkpt lat="46.505" lon="8.01"></trkpt>
  </trkseg></trk></gpx>`;
  assert.deepEqual(C.parseGpx(gpx), [[46.5, 8.0], [46.5, 8.01], [46.505, 8.01]]);
  assert.deepEqual(C.parseGpx(`<gpx><rte><rtept lat="1" lon="2"/><rtept lat="1.001" lon="2"/></rte></gpx>`), [[1, 2], [1.001, 2]]);
  assert.deepEqual(C.parseGpx("not a gpx at all"), []);
  assert.deepEqual(C.parseGpx(`<trkpt lat="x" lon="y"/>`), []);
  const route = C.makeRoute(C.parseGpx(gpx), { src: "gpx" }).route;
  assert.equal(route.src, "gpx"); assert.ok(route.len > 1200 && route.len < 1400, `${route.len}`);
});

test("walks: the honest walk, a shortcut, small wobbles, a real detour, a GPS jump", () => {
  const r = L_ROUTE();
  // Walked as set, with GPS noise: nearly all of it, finished, never off, about 1 km.
  const good = C.analyzeWalk(r, walkFixes(L_WAY));
  assert.ok(good.pct >= 95, `pct ${good.pct}`); assert.equal(good.finished, true); assert.equal(good.off, 0);
  assert.ok(Math.abs(good.dist - 1000) < 120, `dist ${good.dist}`); assert.equal(good.fast, false); assert.equal(good.mock, false);
  assert.ok(Math.abs(good.ms - 1000 / 1.4 * 1000) < 30000, `ms ${good.ms}`);
  assert.deepEqual(C.analyzeWalk(r, walkFixes(L_WAY)), good, "the same fixes give the same answer");
  // A shortcut across the corner: off the route for a long stretch, much of it not walked, so no finish.
  const cut = C.analyzeWalk(r, walkFixes([[0, 0], [200, 0], [600, 400]]));
  assert.ok(cut.off >= 1, "the shortcut counts as off the route"); assert.ok(cut.pct < 70, `pct ${cut.pct}`);
  assert.equal(cut.finished, false); assert.ok(cut.maxOff > 100, `maxOff ${cut.maxOff}`);
  // Crossing the street and back (25 m out): inside the corridor, nothing counts.
  const wobble = C.analyzeWalk(r, walkFixes([[0, 0], [300, 0], [310, 25], [330, 25], [340, 0], [600, 0], [600, 400]]));
  assert.equal(wobble.off, 0); assert.equal(wobble.finished, true);
  // A real detour: 120 m off for about two minutes, then back.
  const detour = C.analyzeWalk(r, walkFixes([[0, 0], [300, 0], [300, -120], [380, -120], [380, 0], [600, 0], [600, 400]]));
  assert.equal(detour.off, 1); assert.ok(detour.offMs >= 60000 && detour.offMs <= 240000, `offMs ${detour.offMs}`);
  assert.ok(detour.maxOff >= 100 && detour.maxOff <= 140, `maxOff ${detour.maxOff}`); assert.equal(detour.finished, true);
  // A GPS jump: one wild fix 200 m away is not a detour.
  const fx = walkFixes(L_WAY);
  const j = Math.floor(fx.length / 3);
  const [jl, jg] = off(200, 200);
  fx[j] = { ...fx[j], lat: jl, lng: jg };
  const jumped = C.analyzeWalk(r, fx);
  assert.equal(jumped.off, 0);
  assert.equal(jumped.fast, false, "a GPS jump isn't speeding");
  assert.ok(Math.abs(jumped.dist - good.dist) < 30, `dist ${jumped.dist} vs ${good.dist}`);
  // The phone's first fix from somewhere else entirely (another continent), then the real walk.
  const stale = [{ lat: 37.42, lng: -122.08, acc: 10, at: fx[0].at - 4000 }].concat(walkFixes(L_WAY));
  const fromStale = C.analyzeWalk(r, stale);
  assert.equal(fromStale.fast, false); assert.ok(Math.abs(fromStale.dist - good.dist) < 30, `dist ${fromStale.dist}`);
  assert.equal(C.cleanFixes(stale).length, stale.length - 1);
  const rec = C.makeRoute(C.cleanFixes(stale).map((f) => [f.lat, f.lng])).route;
  assert.ok(Math.abs(rec.len - 1000) < 60, `recorded route ${rec.len}`);
  // A real sprint isn't a jump: nothing dropped.
  assert.equal(C.cleanFixes(walkFixes(L_WAY, { speed: 6, every: 2 })).length, walkFixes(L_WAY, { speed: 6, every: 2 }).length);
  // Bad fixes (accuracy worse than 50 m) are ignored, however far away.
  const vague = walkFixes(L_WAY);
  for (let k = 10; k < 60; k++) { const [a, b] = off(900, 900); vague[k] = { ...vague[k], lat: a, lng: b, acc: 120 }; }
  const v = C.analyzeWalk(r, vague);
  assert.equal(v.off, 0); assert.equal(v.finished, true);
});

test("walks: speed, fake GPS, gaps, loops and the live 'which way back'", () => {
  const r = L_ROUTE();
  assert.equal(C.analyzeWalk(r, walkFixes(L_WAY, { speed: 3 })).fast, false, "running is fine");
  assert.equal(C.analyzeWalk(r, walkFixes(L_WAY, { speed: 9, every: 2 })).fast, true, "a bike isn't walking");
  assert.equal(C.analyzeWalk(r, walkFixes(L_WAY, { speed: 15, every: 1 })).fast, true, "nor is a car");
  assert.equal(C.analyzeWalk(r, walkFixes(L_WAY, { mock: true })).mock, true);
  // A gap: three minutes without GPS.
  const g = walkFixes(L_WAY);
  const later = g.map((f, i) => (i > 100 ? { ...f, at: f.at + 180000 } : f));
  assert.ok(C.analyzeWalk(r, later).gapMs >= 180000);
  // A loop starts at its end: being there at the start isn't finishing.
  const loopWay = [[0, 0], [300, 0], [300, 300], [0, 300], [0, 0]];
  const loop = C.makeRoute(loopWay.map(([x, y]) => off(x, y))).route;
  const back = C.analyzeWalk(loop, walkFixes([[0, 0], [100, 0], [0, 0]]));
  assert.equal(back.finished, false); assert.ok(back.pct < 25, `pct ${back.pct}`);
  const round = C.analyzeWalk(loop, walkFixes(loopWay));
  assert.equal(round.finished, true); assert.ok(round.pct >= 95);
  // Live: off to the south of the first leg, the way back is north.
  const now = C.analyzeWalk(r, walkFixes([[0, 0], [200, 0], [200, -150]]));
  assert.equal(now.offNow, true); assert.ok(now.toRoute > 120, `toRoute ${now.toRoute}`);
  assert.equal(C.compass(now.bearing), "north");
  assert.equal(C.compass(90), "east"); assert.equal(C.compass(359), "north"); assert.equal(C.compass(225), "south-west");
  // Progress follows the route: 100 m into 1 km is about 10%, not more.
  const part = C.analyzeWalk(r, walkFixes([[0, 0], [100, 0]]));
  assert.ok(part.pct >= 8 && part.pct <= 16, `pct ${part.pct}`);
  // Out and back along the same street: both ways count, in order.
  const obWay = [[0, 0], [400, 0], [0, 0]];
  const ob = C.makeRoute(obWay.map(([x, y]) => off(x, y))).route;
  const half = C.analyzeWalk(ob, walkFixes([[0, 0], [400, 0]]));
  assert.ok(half.pct >= 45 && half.pct <= 58, `out only: ${half.pct}`); assert.equal(half.finished, false);
  const both = C.analyzeWalk(ob, walkFixes(obWay));
  assert.ok(both.pct >= 95, `out and back: ${both.pct}`); assert.equal(both.finished, true);
  // A detour that skips 200 m of the route: that part isn't walked.
  const skip = C.analyzeWalk(r, walkFixes([[0, 0], [200, 0], [200, -120], [400, -120], [400, 0], [600, 0], [600, 400]]));
  assert.equal(skip.off, 1); assert.ok(skip.pct >= 70 && skip.pct <= 88, `skipped: ${skip.pct}`);
  // Nothing to go on.
  assert.equal(C.analyzeWalk(r, []).pct, 0);
  assert.equal(C.analyzeWalk(null, walkFixes(L_WAY)).pct, 0);
});

function routeTask(owner, extra) {
  return C.addTask(owner, { title: "Evening walk", due: "2026-03-01T20:00", points: 20, repeat: { freq: "none" }, route: L_ROUTE(), ...(extra || {}) }, O("2026-03-01T09:05"));
}

test("route tasks: walked, handed in with the walk, checked by the owner; the path only if shared", () => {
  const { owner, pup } = ownerPup();
  const t = routeTask(owner).task;
  assert.ok(t.route && C.needsProof(t));
  syncBoth(owner, pup, at("2026-03-01T09:06"));
  assert.deepEqual(pup.tasks.find((x) => x.id === t.id).route, t.route, "the route reaches the pup");
  assert.equal(C.completeTask(pup, t.id, P("2026-03-01T10:00")).reason, "proof", "no ticking it off without walking");
  assert.match(C.submitProof(pup, t.id, {}, P("2026-03-01T10:00")).errors[0].message, /Walk the route first/);
  assert.equal(C.saveWalk(owner, t.id, walkFixes(L_WAY), {}, O("2026-03-01T10:30")).ok, false, "the walk is the pup's");
  const w = C.saveWalk(pup, t.id, walkFixes(L_WAY), { share: false }, P("2026-03-01T10:30")).walk;
  assert.ok(w.pct >= 95 && w.finished && !w.track, "summary only");
  const sub = C.submitProof(pup, t.id, { walkId: w.id, note: "Lovely evening" }, P("2026-03-01T10:31"));
  assert.ok(sub.ok, JSON.stringify(sub.errors)); assert.equal(sub.completed, false, "the owner checks it"); assert.equal(sub.submission.walkId, w.id);
  syncBoth(owner, pup, at("2026-03-01T10:32"));
  const seen = C.walkById(owner, w.id);
  assert.ok(seen); assert.equal(seen.pct, w.pct); assert.equal(seen.track, undefined, "the path stays private");
  const ok = C.reviewProof(owner, sub.submission.id, true, { reply: "Proud of you" }, O("2026-03-01T10:40"));
  assert.ok(ok.ok); assert.equal(ok.points, 20);
  syncBoth(owner, pup, at("2026-03-01T10:41"));
  assert.equal(C.foldLedger(pup.ledger, "d-b").balance, 20);
  assert.equal(C.foldLedger(owner.ledger, "d-b").balance, 20);
  // Shared: the path goes along, simplified.
  const t2 = routeTask(owner, { title: "Morning walk" }).task;
  syncBoth(owner, pup, at("2026-03-01T10:42"));
  const w2 = C.saveWalk(pup, t2.id, walkFixes(L_WAY), { share: true }, P("2026-03-01T11:00")).walk;
  assert.ok(Array.isArray(w2.track) && w2.track.length >= 2 && w2.track.length <= C.LIMITS.walkTrack);
  syncBoth(owner, pup, at("2026-03-01T11:01"));
  assert.ok(C.walkById(owner, w2.id).track.length >= 2);
});

test("route tasks that count by themselves: only an honest, finished walk; the owner's phone checks", () => {
  const { owner, pup } = ownerPup();
  const t = routeTask(owner, { route: { ...L_ROUTE(), auto: 85 } }).task;
  assert.equal(t.route.auto, 85);
  syncBoth(owner, pup, at("2026-03-01T09:06"));
  // A fake-GPS walk doesn't count by itself: it waits for the owner.
  const fake = C.saveWalk(pup, t.id, walkFixes(L_WAY, { mock: true }), {}, P("2026-03-01T10:30")).walk;
  const s1 = C.submitProof(pup, t.id, { walkId: fake.id }, P("2026-03-01T10:31"));
  assert.equal(s1.completed, false);
  C.withdrawProof(pup, s1.submission.id, P("2026-03-01T10:32"));
  // Half the route doesn't count by itself either.
  const half = C.saveWalk(pup, t.id, walkFixes([[0, 0], [600, 0]]), {}, P("2026-03-01T10:40")).walk;
  assert.ok(half.pct < 85);
  const s2 = C.submitProof(pup, t.id, { walkId: half.id }, P("2026-03-01T10:41"));
  assert.equal(s2.completed, false);
  C.withdrawProof(pup, s2.submission.id, P("2026-03-01T10:42"));
  // The whole route, honestly: done at once, on both phones.
  const real = C.saveWalk(pup, t.id, walkFixes(L_WAY, { stride: 0.75 }), {}, P("2026-03-01T11:00")).walk; // steps counted (2.20.0)
  const s3 = C.submitProof(pup, t.id, { walkId: real.id }, P("2026-03-01T11:01"));
  assert.equal(s3.completed, true); assert.equal(s3.points, 20);
  syncBoth(owner, pup, at("2026-03-01T11:02"));
  assert.equal(C.foldLedger(owner.ledger, "d-b").balance, 20, "the owner's phone takes it: the walk backs it");
  // A tampered pup phone ticking a route task with no walk that counts: the owner's phone drops it.
  const t2 = routeTask(owner, { title: "Second walk", route: { ...L_ROUTE(), auto: 85 } }).task;
  syncBoth(owner, pup, at("2026-03-01T11:03"));
  pup.ledger.push({ id: "l-forged1", type: "complete", taskId: t2.id, title: "Second walk", points: 20, at: at("2026-03-01T11:04"), by: "d-b", for: "d-b", due: t2.due });
  syncBoth(owner, pup, at("2026-03-01T11:05"));
  assert.equal(C.foldLedger(owner.ledger, "d-b").balance, 20, "no walk, no points");
  // With photos to hand in as well, the walk never counts by itself: the owner looks at the photos first.
  const t5 = routeTask(owner, { title: "Walk and photo", route: { ...L_ROUTE(), auto: 85 }, proof: { photos: 1, voice: false } }).task;
  syncBoth(owner, pup, at("2026-03-01T11:20"));
  const w5 = C.saveWalk(pup, t5.id, walkFixes(L_WAY), {}, P("2026-03-01T11:21")).walk;
  assert.equal(C.walkCounts(t5, w5), false);
  assert.match(C.submitProof(pup, t5.id, { walkId: w5.id }, P("2026-03-01T11:22")).errors[0].message, /photo/);
  pup.ledger.push({ id: "l-forged3", type: "complete", taskId: t5.id, title: t5.title, points: 20, at: at("2026-03-01T11:23"), by: "d-b", for: "d-b", due: t5.due });
  syncBoth(owner, pup, at("2026-03-01T11:24"));
  assert.equal(C.foldLedger(owner.ledger, "d-b").balance, 20, "a counting walk without the photo earns nothing");
  // And on a task that needs checking, a pup's own tick never counts, walk or not.
  const t3 = routeTask(owner, { title: "Checked walk" }).task;
  syncBoth(owner, pup, at("2026-03-01T11:06"));
  C.saveWalk(pup, t3.id, walkFixes(L_WAY), {}, P("2026-03-01T11:07"));
  pup.ledger.push({ id: "l-forged2", type: "complete", taskId: t3.id, title: "Checked walk", points: 20, at: at("2026-03-01T11:08"), by: "d-b", for: "d-b", due: t3.due });
  syncBoth(owner, pup, at("2026-03-01T11:09"));
  assert.equal(C.foldLedger(owner.ledger, "d-b").balance, 20);
});

test("walks sync safely: each is its walker's; forged or broken ones are refused; old partners and backups", () => {
  const { owner, pup } = ownerPup();
  const t = routeTask(owner, { repeat: { freq: "daily" } }).task;
  syncBoth(owner, pup, at("2026-03-01T09:06"));
  const w = C.saveWalk(pup, t.id, walkFixes(L_WAY), {}, P("2026-03-01T10:30")).walk;
  syncBoth(owner, pup, at("2026-03-01T10:31"));
  // The owner's phone can't change the pup's walk, nor make one in the pup's name.
  const ow = owner.walks.find((x) => x.id === w.id);
  ow.pct = 3; ow.updatedAt = at("2026-03-01T10:40");
  owner.walks.push({ ...w, id: "wk-forged", pct: 1, updatedAt: at("2026-03-01T10:40") });
  syncBoth(owner, pup, at("2026-03-01T10:41"));
  assert.equal(pup.walks.find((x) => x.id === w.id).pct, w.pct);
  assert.equal(pup.walks.some((x) => x.id === "wk-forged"), false);
  // Broken records make the whole payload unreadable (as for every list).
  const bad = (mut) => { const p = JSON.parse(JSON.stringify(C.syncPayload(pup, at("2026-03-01T10:42")))); mut(p.data.walks[0]); return C.validateSyncPayload(p).ok; };
  assert.equal(bad((x) => { x.pct = 150; }), false);
  assert.equal(bad((x) => { x.track = [[1.5, 2], [3, 4]]; }), false);
  assert.equal(bad((x) => { x.stop = "teleported"; }), false);
  assert.equal(bad(() => {}), true);
  const badRoute = JSON.parse(JSON.stringify(C.syncPayload(owner, at("2026-03-01T10:42"))));
  badRoute.data.tasks.find((x) => x.id === t.id).route.pts = [[1.5, 2], [3, 4]];
  assert.equal(C.validateSyncPayload(badRoute).ok, false);
  // An older partner sends no walks: ours stay.
  const old = JSON.parse(JSON.stringify(C.syncPayload(owner, at("2026-03-01T10:43"))));
  delete old.data.walks;
  C.applyMerge(pup, C.mergeShared(pup, C.validateSyncPayload(old).data), at("2026-03-01T10:43"));
  assert.equal(pup.walks.length, 1);
  // A backup keeps walks and routes.
  const back = C.parseBackup(JSON.stringify(C.serializeBackup(pup, 1)), P("2026-03-01T10:44"));
  assert.ok(back.ok); assert.equal(back.data.walks.length, 1); assert.deepEqual(back.data.tasks.find((x) => x.id === t.id).route, t.route);
  // The next copy of a repeating route task keeps the route, also when the pup's phone makes it.
  const s = C.submitProof(pup, t.id, { walkId: w.id }, P("2026-03-01T10:45"));
  syncBoth(owner, pup, at("2026-03-01T10:46"));
  assert.ok(C.reviewProof(owner, s.submission.id, true, {}, O("2026-03-01T10:47")).ok);
  syncBoth(owner, pup, at("2026-03-01T10:48"));
  const next = pup.tasks.find((x) => x.seriesId === t.seriesId && x.id !== t.id && !x.deleted);
  assert.ok(next && next.route && next.route.len === t.route.len);
  // Editing without saying anything about the route keeps it; the owner can take it off.
  const t4 = routeTask(owner, { title: "Kept" }).task;
  assert.ok(C.updateTask(owner, t4.id, { title: "Kept still", due: t4.due, points: 5, repeat: t4.repeat }, O("2026-03-01T10:51")).ok);
  assert.ok(owner.tasks.find((x) => x.id === t4.id).route);
  assert.ok(C.updateTask(owner, t4.id, { title: "No route", due: t4.due, points: 5, repeat: t4.repeat, route: null }, O("2026-03-01T10:52")).ok);
  assert.equal(owner.tasks.find((x) => x.id === t4.id).route, undefined);
  syncBoth(owner, pup, at("2026-03-01T10:53"));
  assert.equal(pup.tasks.find((x) => x.id === t4.id).route, undefined);
});

test("routes sent for a task (2.19.1): the pup sends one they made, the owner gets it whole and makes the task", () => {
  const { owner, pup } = ownerPup();
  const send = (input, when) => C.sendRequest(pup, { kind: "task", ...input }, P(when || "2026-03-01T10:00"));
  assert.match(send({ route: L_ROUTE() }).errors[0].message, /name/);
  assert.match(send({ route: { pts: [[1, 2]] }, title: "Bad" }).errors[0].message, /isn't valid/);
  const r = send({ route: L_ROUTE(), title: "Park loop", text: "Nice and flat" });
  assert.ok(r.ok, JSON.stringify(r.errors));
  assert.equal(r.request.title, "Park loop");
  assert.match(r.request.text, /^🗺️ A walking route for a task: “Park loop” \(1\.0 km\): Nice and flat$/);
  assert.equal(r.request.route.len, L_ROUTE().len);
  syncBoth(owner, pup, at("2026-03-01T10:01"));
  const got = owner.requests.find((q) => q.id === r.request.id);
  assert.deepEqual(got.route, r.request.route, "the route reaches the owner whole");
  // The owner makes a task with it, then approves; nothing happens by itself.
  const tasksBefore = owner.tasks.length;
  const t = C.addTask(owner, { ...task("Park loop"), route: got.route }, O("2026-03-01T10:05"));
  assert.ok(t.ok && t.task.route);
  assert.ok(C.answerRequest(owner, got.id, true, { reply: "Made it a task" }, O("2026-03-01T10:06")).ok);
  assert.equal(owner.tasks.length, tasksBefore + 1);
  syncBoth(owner, pup, at("2026-03-01T10:07"));
  assert.equal(pup.requests.find((q) => q.id === r.request.id).status, "approved");
  assert.ok(pup.tasks.some((x) => x.id === t.task.id && x.route));
});

test("routes sent for a task survive an older owner app and backups; bad ones are refused; only the newest keep the route", () => {
  const { owner, pup } = ownerPup();
  const q = C.sendRequest(pup, { kind: "task", route: L_ROUTE(), title: "River" }, P("2026-03-01T10:00")).request;
  // An older owner app drops the route and answers: the pup's phone keeps it.
  const old = JSON.parse(JSON.stringify(C.syncPayload(pup, at("2026-03-01T10:01"))));
  const oq = old.data.requests.find((x) => x.id === q.id);
  delete oq.route;
  Object.assign(oq, { status: "declined", updatedAt: at("2026-03-01T10:05"), updatedBy: "d-a" });
  const v = C.validateSyncPayload(old);
  assert.ok(v.ok);
  C.applyMerge(pup, C.mergeShared(pup, v.data), at("2026-03-01T10:06"));
  const mine = pup.requests.find((x) => x.id === q.id);
  assert.equal(mine.status, "declined"); assert.equal(mine.route.len, q.route.len);
  // Backups keep it; a broken route or one on another kind of request is refused.
  const back = JSON.parse(JSON.stringify(C.serializeBackup(pup, 1)));
  assert.ok(C.parseBackup(JSON.stringify(back), P("2026-03-01T10:07")).ok);
  assert.ok(back.data.requests.find((x) => x.id === q.id).route);
  const broken = JSON.parse(JSON.stringify(back));
  broken.data.requests.find((x) => x.id === q.id).route = { pts: "nope" };
  assert.equal(C.parseBackup(JSON.stringify(broken), P("2026-03-01T10:07")).ok, false);
  const wrongKind = JSON.parse(JSON.stringify(back));
  Object.assign(wrongKind.data.requests.find((x) => x.id === q.id), { kind: "permission" });
  assert.equal(C.parseBackup(JSON.stringify(wrongKind), P("2026-03-01T10:07")).ok, false);
  // Many routes over time: only the newest 30 keep theirs, on both phones alike; the requests stay.
  for (let i = 0; i < 34; i++) {
    const r = C.sendRequest(pup, { kind: "task", route: L_ROUTE(), title: `Route ${i}` }, P(`2026-03-01T11:${String(i).padStart(2, "0")}`));
    assert.ok(r.ok, JSON.stringify(r.errors));
    C.withdrawRequest(pup, r.request.id, P(`2026-03-01T11:${String(i).padStart(2, "0")}`));
  }
  syncBoth(owner, pup, at("2026-03-02T09:00"));
  for (const st of [owner, pup]) {
    const routes = st.requests.filter((x) => x.route);
    assert.equal(routes.length, 30);
    assert.equal(st.requests.filter((x) => x.title && /^Route \d+$/.test(x.title)).length, 34);
    assert.ok(!routes.some((x) => x.id === q.id), "the oldest lost its route");
  }
});

test("My routes (2.19.1): kept on the phone; broken, nameless or repeated entries are dropped, newest first", () => {
  const r = L_ROUTE();
  const list = C.cleanSavedRoutes([
    { id: "mr-a", name: "Old one", route: r, at: 1 },
    { id: "mr-b", name: "  New one  ", route: r, at: 5 },
    { id: "mr-b", name: "Repeat", route: r, at: 9 },
    { id: "mr-c", name: "", route: r, at: 3 },
    { id: "mr-d", name: "Broken", route: { pts: [] }, at: 4 },
    { id: "../x", name: "Bad id", route: r, at: 6 },
    "junk"
  ]);
  assert.deepEqual(list.map((x) => x.name), ["New one", "Old one"]);
  assert.equal(list[0].route.len, r.len);
  assert.deepEqual(C.cleanSavedRoutes("nope"), []);
  const many = Array.from({ length: 60 }, (_, i) => ({ id: `mr-${i}`, name: `R${i}`, route: r, at: i }));
  const kept = C.cleanSavedRoutes(many);
  assert.equal(kept.length, 50); assert.equal(kept[0].name, "R59");
});


// ------------------------------------------------------------------ steps (2.20.0)
test("walks with steps: on foot counts; a stretch moved without steps (car, bike, fake GPS) doesn't", () => {
  const r = L_ROUTE();
  const foot = C.analyzeWalk(r, walkFixes(L_WAY, { stride: 0.75 }));
  assert.ok(foot.steps >= 1250 && foot.steps <= 1400, `steps ${foot.steps}`); assert.equal(foot.nostep, false);
  // Standing still with GPS wobble adds no straight-line distance, so it never looks like moving without steps.
  const still = C.analyzeWalk(r, walkFixes([[0, 0], [0, 0]], { stride: 0.75, every: 3, noise: 8 }).concat());
  assert.equal(still.nostep, false);
  // Driven (one step per 20 m), or GPS faked while sitting: flagged.
  assert.equal(C.analyzeWalk(r, walkFixes(L_WAY, { stride: 20, speed: 1.4 })).nostep, true);
  // A walk with a 400 m stretch in a car in the middle: flagged even though the rest was walked.
  const mixed = walkFixes([[0, 0], [100, 0]], { stride: 0.75 });
  const base = mixed[mixed.length - 1].steps, t0 = mixed[mixed.length - 1].at;
  const car = walkFixes([[100, 0], [500, 0]], { start: t0 + 3000, stride: 1e9, speed: 1.4 }).map((f) => ({ ...f, steps: base + 3 }));
  assert.equal(C.analyzeWalk(r, mixed.concat(car)).nostep, true);
  // Running (long strides, ~1.6 m) is still on foot.
  assert.equal(C.analyzeWalk(r, walkFixes(L_WAY, { stride: 1.6, speed: 3.5 })).nostep, false);
  // No step counter: -1, nothing flagged.
  const none = C.analyzeWalk(r, walkFixes(L_WAY));
  assert.equal(none.steps, -1); assert.equal(none.nostep, false);
});

test("walks with steps: count by themselves only with steps counted and none missing; older walks as before", () => {
  const { owner, pup } = ownerPup();
  const t = routeTask(owner, { route: { ...L_ROUTE(), auto: 85 } }).task;
  syncBoth(owner, pup, at("2026-03-01T09:06"));
  const save = (o, when) => C.saveWalk(pup, t.id, walkFixes(L_WAY, o), {}, P(when));
  const good = save({ stride: 0.75 }, "2026-03-01T10:30").walk;
  assert.ok(good.steps > 1000 && good.nostep === false);
  assert.equal(C.walkCounts(t, good), true);
  const car = save({ stride: 20 }, "2026-03-01T10:40").walk;
  assert.equal(car.nostep, true); assert.equal(C.walkCounts(t, car), false, "moved without steps: the owner checks it");
  const blind = save({}, "2026-03-01T10:50").walk;
  assert.equal(blind.steps, -1); assert.equal(C.walkCounts(t, blind), false, "no steps counted: the owner checks it");
  // A walk from 2.19 (no steps field at all) is judged as before.
  const old = { ...good }; delete old.steps; delete old.nostep;
  assert.equal(C.walkCounts(t, old), true);
  // Handing in the car walk goes to the owner; it syncs with its flag.
  const sub = C.submitProof(pup, t.id, { walkId: car.id }, P("2026-03-01T10:41"));
  assert.ok(sub.ok); assert.equal(sub.completed, false);
  syncBoth(owner, pup, at("2026-03-01T10:42"));
  assert.equal(C.walkById(owner, car.id).nostep, true);
  // A forged walk record (steps edited up, nostep cleared) on the pup's phone can't make the owner count a completion it
  // doesn't believe: the owner's phone only trusts a completion backed by a walk that counts by the task's rule.
  const forged = C.validateSyncPayload(JSON.parse(JSON.stringify(C.syncPayload(pup, at("2026-03-01T10:43")))));
  assert.ok(forged.ok);
  const bad = JSON.parse(JSON.stringify(C.syncPayload(pup, at("2026-03-01T10:43"))));
  bad.data.walks.find((w) => w.id === car.id).steps = -5;
  assert.equal(C.validateSyncPayload(bad).ok, false, "impossible step counts are refused");
});

test("step-goal tasks: counted on the pup's phone, handed in or counting by themselves; the owner's phone checks", () => {
  const { owner, pup } = ownerPup();
  assert.match(C.addTask(owner, { ...task("Steps"), steps: { goal: 50 } }, O("2026-03-01T09:05")).errors[0].message, /step goal/);
  assert.match(C.addTask(owner, { ...task("Both"), route: L_ROUTE(), steps: { goal: 5000 } }, O("2026-03-01T09:05")).errors[0].message, /not both/);
  const checked = C.addTask(owner, { ...task("8k steps"), steps: { goal: 8000 } }, O("2026-03-01T09:05")).task;
  const auto = C.addTask(owner, { ...task("3k steps"), steps: { goal: 3000, auto: true } }, O("2026-03-01T09:05")).task;
  assert.ok(C.needsProof(checked) && checked.steps.goal === 8000 && checked.steps.auto === false);
  syncBoth(owner, pup, at("2026-03-01T09:06"));
  assert.equal(C.completeTask(pup, auto.id, P("2026-03-01T10:00")).reason, "proof", "no ticking it off");
  assert.match(C.submitProof(pup, auto.id, {}, P("2026-03-01T10:00")).errors[0].message, /Count your steps first/);
  assert.equal(C.saveStepCount(owner, auto.id, { steps: 4000 }, {}, O("2026-03-01T12:00")).ok, false, "the count is the pup's");
  assert.equal(C.saveStepCount(pup, auto.id, { steps: -1 }, {}, P("2026-03-01T12:00")).ok, false);
  // Not enough yet: saved, not counting.
  const short = C.saveStepCount(pup, auto.id, { steps: 2500, at: at("2026-03-01T09:00"), end: at("2026-03-01T12:00") }, {}, P("2026-03-01T12:00")).walk;
  assert.equal(short.finished, false); assert.equal(short.pct, 83); assert.equal(C.walkCounts(auto, short), false);
  // Reached: counts by itself, points on both phones.
  const done = C.saveStepCount(pup, auto.id, { steps: 3120, at: at("2026-03-01T09:00"), end: at("2026-03-01T13:00") }, {}, P("2026-03-01T13:00")).walk;
  assert.ok(done.finished && done.kind === "steps" && done.goal === 3000);
  const sub = C.submitProof(pup, auto.id, { walkId: done.id, note: "Long walk at lunch" }, P("2026-03-01T13:01"));
  assert.ok(sub.ok && sub.completed);
  syncBoth(owner, pup, at("2026-03-01T13:02"));
  const pts = (st) => C.foldLedger(st.ledger, "d-b").balance;
  assert.equal(pts(owner), pts(pup)); assert.ok(pts(owner) >= 10);
  assert.ok(owner.ledger.some((e) => e.type === "complete" && e.taskId === auto.id));
  // The checked one: handed in, the owner approves.
  const c8 = C.saveStepCount(pup, checked.id, { steps: 8200 }, {}, P("2026-03-01T18:00")).walk;
  assert.equal(C.walkCounts(checked, c8), false, "set to be checked");
  const s8 = C.submitProof(pup, checked.id, { walkId: c8.id }, P("2026-03-01T18:01"));
  assert.equal(s8.completed, false);
  syncBoth(owner, pup, at("2026-03-01T18:02"));
  assert.ok(C.reviewProof(owner, s8.submission.id, true, {}, O("2026-03-01T18:05")).ok);
  // A forged completion of a step task with no count behind it is dropped by the owner's phone.
  const { owner: o2, pup: p2 } = ownerPup();
  const t2 = C.addTask(o2, { ...task("5k"), steps: { goal: 5000, auto: true } }, O("2026-03-01T09:05")).task;
  syncBoth(o2, p2, at("2026-03-01T09:06"));
  p2.ledger.push({ id: "l-forged", type: "complete", taskId: t2.id, title: "5k", points: 10, at: at("2026-03-01T10:00"), by: "d-b", for: "d-b" });
  syncBoth(o2, p2, at("2026-03-01T10:01"));
  assert.ok(!o2.ledger.some((e) => e.id === "l-forged"), "no count, no points");
  // Step goals travel with backups and repeating copies; taking the goal off works.
  const back = JSON.parse(JSON.stringify(C.serializeBackup(owner, 1)));
  assert.ok(C.parseBackup(JSON.stringify(back), O("2026-03-02T09:00")).ok);
  assert.ok(back.data.walks.some((w) => w.kind === "steps"));
  const rep = C.addTask(owner, { ...task("Daily 5k"), repeat: { freq: "daily" }, steps: { goal: 5000 } }, O("2026-03-02T09:00")).task;
  assert.equal(C.updateTask(owner, rep.id, { ...task("Daily 5k"), repeat: { freq: "daily" }, steps: null }, O("2026-03-02T09:01")).task.steps, undefined);
});


// ------------------------------------------------------------------ pausing (2.20.2)
test("pausing a routine step: asked by the pup or done by the owner; the routine and its streak go on without it", () => {
  const { owner, pup } = ownerPup();
  const r = C.saveRoutine(owner, null, ROUTINE(), O("2026-03-01T07:00")).routine;
  syncBoth(owner, pup, at("2026-03-01T07:01"));
  const water = pup.tasks.find((t) => t.routineId && !t.deleted && t.title === "Water" && t.due.startsWith("2026-03-01"));
  // The pup asks to pause "Water" until the 4th; nothing changes until the owner approves.
  const q = C.sendRequest(pup, { kind: "task", taskId: water.id, change: "pause", until: "2026-03-04", text: "Sore hand" }, P("2026-03-01T07:10"));
  assert.ok(q.ok); assert.match(q.request.text, /Pause “Water” until/);
  assert.equal(C.sendRequest(pup, { kind: "task", taskId: water.id, change: "pause", until: "2026-03-05" }, P("2026-03-01T07:11")).ok, false, "one at a time");
  assert.ok(C.pendingTaskRequest(pup, water.id));
  syncBoth(owner, pup, at("2026-03-01T07:12"));
  assert.equal(C.answerRequest(pup, q.request.id, true, {}, P("2026-03-01T07:13")).ok, false, "the pup can't approve it");
  assert.ok(C.answerRequest(owner, q.request.id, true, {}, O("2026-03-01T07:14")).ok);
  syncBoth(owner, pup, at("2026-03-01T07:15"));
  for (const s of [owner, pup]) {
    assert.equal(s.routines[0].steps.find((x) => x.title === "Water").pausedUntil, "2026-03-04");
    assert.deepEqual(stepsOn(s, "2026-03-01").map((t) => t.title), ["Make the bed"], "today's Water went away");
    const b = C.routineBoard(s, at("2026-03-01T08:00"))[0];
    assert.deepEqual(b.paused.map((x) => x.title), ["Water"]);
  }
  // Doing the rest keeps the streak; Water comes back on the 4th by itself.
  C.completeTask(pup, stepsOn(pup, "2026-03-01")[0].id, P("2026-03-01T08:00"));
  syncBoth(owner, pup, at("2026-03-01T08:01"));
  assert.equal(C.routineBoard(owner, at("2026-03-01T08:02"))[0].streak.current, 1);
  C.syncRoutineTasks(owner, O("2026-03-03T07:00"));
  assert.deepEqual(stepsOn(owner, "2026-03-04").map((t) => t.title).sort(), ["Make the bed", "Water"]);
  assert.deepEqual(stepsOn(owner, "2026-03-03").map((t) => t.title), ["Make the bed"]);
  // Editing the routine keeps the pause; the owner can bring it back early or pause directly.
  const edited = C.saveRoutine(owner, r.id, { ...ROUTINE({ title: "Morning!" }), steps: owner.routines[0].steps.map((x) => ({ id: x.id, title: x.title, points: x.points, proof: x.proof })) }, O("2026-03-03T07:05"));
  assert.equal(edited.routine.steps.find((x) => x.title === "Water").pausedUntil, "2026-03-04");
  assert.ok(C.pauseRoutineStep(owner, r.id, edited.routine.steps[1].id, "", O("2026-03-03T07:06")).ok);
  assert.deepEqual(stepsOn(owner, "2026-03-03").map((t) => t.title).sort(), ["Make the bed", "Water"], "back today");
  assert.equal(C.pauseRoutineStep(pup, r.id, edited.routine.steps[1].id, "2026-03-10", P("2026-03-03T07:07")).ok, false, "only the owner");
  const bed = stepsOn(owner, "2026-03-03").find((t) => t.title === "Make the bed");
  assert.match(C.pauseTask(owner, bed.id, "2026-03-03", O("2026-03-03T07:08")).errors[0].message, /after today/);
  assert.match(C.pauseTask(owner, bed.id, "2026-09-01", O("2026-03-03T07:08")).errors[0].message, /at most 90/);
  assert.ok(C.pauseTask(owner, bed.id, "2026-03-06", O("2026-03-03T07:09")).ok);
  assert.equal(owner.routines[0].steps.find((x) => x.title === "Make the bed").pausedUntil, "2026-03-06");
  // Taking a step off for good, by request: gone from the routine; the only step can't be.
  syncBoth(owner, pup, at("2026-03-03T07:10"));
  const w2 = stepsOn(pup, "2026-03-03").find((t) => t.title === "Water");
  const off = C.sendRequest(pup, { kind: "task", taskId: w2.id, change: "remove" }, P("2026-03-03T07:11")).request;
  syncBoth(owner, pup, at("2026-03-03T07:12"));
  assert.ok(C.answerRequest(owner, off.id, true, {}, O("2026-03-03T07:13")).ok);
  assert.deepEqual(owner.routines[0].steps.map((x) => x.title), ["Make the bed"]);
  syncBoth(owner, pup, at("2026-03-03T07:14"));
  const bedNow = pup.tasks.find((t) => t.routineId && !t.deleted && t.title === "Make the bed");
  const lastOff = bedNow ? C.sendRequest(pup, { kind: "task", taskId: bedNow.id, change: "remove" }, P("2026-03-03T07:15")) : null;
  if (lastOff && lastOff.ok) { syncBoth(owner, pup, at("2026-03-03T07:16")); assert.match(C.answerRequest(owner, lastOff.request.id, true, {}, O("2026-03-03T07:17")).errors[0].message, /only step/); }
  // Pauses survive a backup and a sync with an older app's routine (which keeps the step without the date).
  const back = C.parseBackup(JSON.stringify(C.serializeBackup(owner, 1)), O("2026-03-03T08:00"));
  assert.ok(back.ok);
  const bad = JSON.parse(JSON.stringify(C.syncPayload(owner, at("2026-03-03T08:00"))));
  bad.data.routines[0].steps[0].pausedUntil = "soon";
  assert.equal(C.validateSyncPayload(bad).ok, false, "a broken pause date is refused");
});

test("the one who sets tasks pauses a task directly, the same as approving a pause request", () => {
  const { owner, pup } = ownerPup();
  const t = C.addTask(owner, { ...task("Run"), repeat: { freq: "daily" } }, O("2026-03-01T09:05")).task;
  syncBoth(owner, pup, at("2026-03-01T09:06"));
  assert.equal(C.pauseTask(pup, t.id, "2026-03-05", P("2026-03-01T09:07")).ok, false, "a pup can't pause their own tasks");
  const res = C.pauseTask(owner, t.id, "2026-03-05", O("2026-03-01T09:08"));
  assert.ok(res.ok);
  assert.equal(res.task.due.slice(0, 10), "2026-03-05"); assert.equal(res.task.notBefore, "2026-03-05T00:00");
  syncBoth(owner, pup, at("2026-03-01T09:09"));
  assert.equal(C.completeTask(pup, t.id, P("2026-03-02T10:00")).ok, false, "locked until then");
});

test("routine reminders never come on another day the routine runs (a long lead read like a nudge for today's) (2.20.3)", () => {
  const { owner, pup } = ownerPup();
  const plain = [{ title: "Meds", points: 5 }, { title: "Teeth", points: 5 }];
  C.saveRoutine(owner, null, ROUTINE({ by: "10:30", steps: plain }), O("2026-03-01T06:05"));
  syncBoth(owner, pup, at("2026-03-01T06:06"));
  C.syncRoutineTasks(pup, P("2026-03-01T06:07"));
  Object.assign(pup.settings, { notifications: true, countdown: false, leadMinutes: 1440 });
  for (const t of stepsOn(pup, "2026-03-01")) assert.ok(C.completeTask(pup, t.id, P("2026-03-01T08:00")).ok);
  const rt = (st, from, to) => C.computeReminders(st, at(from)).filter((r) => r.id.startsWith("rt-") && r.at < at(to));
  assert.deepEqual(rt(pup, "2026-03-01T08:05", "2026-03-02T00:00"), [], "nothing today for tomorrow's daily routine");
  // Tomorrow's own reminders still come (at the deadline, the lead being too long).
  C.syncRoutineTasks(pup, P("2026-03-02T06:00"));
  assert.ok(rt(pup, "2026-03-02T06:01", "2026-03-03T00:00").some((r) => r.at === at("2026-03-02T10:30")));
  // Countdown mode with a long lead still saved: the same.
  Object.assign(pup.settings, { countdown: true });
  assert.deepEqual(rt(pup, "2026-03-01T08:05", "2026-03-02T00:00"), []);
  // A routine on Mondays and Wednesdays: "1 day before" on Tuesday is still fine.
  const { owner: o2, pup: p2 } = ownerPup();
  C.saveRoutine(o2, null, ROUTINE({ by: "10:30", days: [1, 3], steps: plain }), O("2026-03-01T06:05"));
  syncBoth(o2, p2, at("2026-03-03T06:00"));
  C.syncRoutineTasks(p2, P("2026-03-03T06:01"));
  Object.assign(p2.settings, { notifications: true, countdown: false, leadMinutes: 1440 });
  assert.ok(rt(p2, "2026-03-03T06:02", "2026-03-04T00:00").some((r) => r.at === at("2026-03-03T10:30")), "Tuesday reminder for Wednesday");
});

// ------------------------------------------------------------------ waiting requests, short pauses, forgiving as done (2.21.0)
const balance = (s) => C.foldLedger(s.ledger, "d-b").balance;
const dueOf = (s, id) => s.tasks.find((t) => t.id === id).due;
/** An owner and pup with a missed agreement (−5, 12 points) and a task due 20:00 on 1 March. */
function waitingSetup(extra) {
  const { owner, pup } = missedSetup();
  const t = C.addTask(owner, { ...task("Fetch"), ...extra }, O("2026-03-01T10:05")).task;
  syncBoth(owner, pup, at("2026-03-01T10:06"));
  return { owner, pup, t };
}
const askP = (pup, input, when) => C.sendRequest(pup, { kind: "task", change: "pause", ...input }, P(when));

test("a request sent before the deadline and not answered: the task isn't missed, on either phone", () => {
  const { owner, pup, t } = waitingSetup();
  const q = askP(pup, { taskId: t.id, until: "2026-03-04" }, "2026-03-01T19:50").request;
  syncBoth(owner, pup, at("2026-03-01T19:51"));
  for (const s of [owner, pup]) assert.ok(!C.computeReminders(s, at("2026-03-01T19:55")).some((x) => x.kind === "missed" && x.task === t.id), "no missed notice is set");
  assert.deepEqual(C.processMissed(pup, P("2026-03-01T20:05")), []);
  assert.deepEqual(C.processMissed(owner, O("2026-03-02T08:00")), [], "still waiting the next morning");
  assert.equal(balance(owner), 12);
  // Approved long after the deadline: it moves as asked, nothing was lost, and the new deadline counts as usual.
  assert.ok(C.answerRequest(owner, q.id, true, {}, O("2026-03-02T08:05")).ok);
  syncBoth(owner, pup, at("2026-03-02T08:06"));
  assert.equal(dueOf(pup, t.id), "2026-03-04T20:00");
  assert.deepEqual(C.processMissed(pup, P("2026-03-02T12:00")), []);
  assert.equal(C.processMissed(pup, P("2026-03-04T20:01")).length, 1);
});

test("a request answered 'no' after the deadline leaves an hour to do it; withdrawing or asking late doesn't help", () => {
  const { owner, pup, t } = waitingSetup();
  const q = askP(pup, { taskId: t.id, minutes: 60 }, "2026-03-01T19:50").request;
  syncBoth(owner, pup, at("2026-03-01T19:51"));
  C.answerRequest(owner, q.id, false, {}, O("2026-03-01T21:00"));
  syncBoth(owner, pup, at("2026-03-01T21:01"));
  assert.equal(C.computeReminders(pup, at("2026-03-01T21:02")).find((x) => x.kind === "missed").at, at("2026-03-01T22:00"), "the missed notice moves along");
  assert.deepEqual(C.processMissed(pup, P("2026-03-01T21:59")), []);
  assert.equal(askP(pup, { taskId: t.id, minutes: 60 }, "2026-03-01T21:30").ok, true); // asking again after the deadline...
  const m = C.processMissed(pup, P("2026-03-01T22:00"));
  assert.equal(m.length, 1, "...changes nothing"); assert.equal(m[0].at, at("2026-03-01T22:00")); assert.equal(balance(pup), 7);
  // Withdrawn after the deadline: missed at once.
  const b = waitingSetup();
  const q2 = askP(b.pup, { taskId: b.t.id, minutes: 60 }, "2026-03-01T19:50").request;
  C.withdrawRequest(b.pup, q2.id, P("2026-03-01T20:30"));
  assert.equal(C.processMissed(b.pup, P("2026-03-01T20:31")).length, 1);
  // A "no" before the deadline changes nothing about it.
  const c = waitingSetup();
  const q3 = askP(c.pup, { taskId: c.t.id, minutes: 60 }, "2026-03-01T19:00").request;
  syncBoth(c.owner, c.pup, at("2026-03-01T19:01"));
  C.answerRequest(c.owner, q3.id, false, {}, O("2026-03-01T19:30"));
  assert.equal(C.processMissed(c.owner, O("2026-03-01T20:01")).length, 1);
});

test("the owner's phone counted it as missed before the request arrived: taken back, then settled by the answer", () => {
  for (const daily of [false, true]) {
    const { owner, pup, t } = waitingSetup(daily ? { repeat: { freq: "daily" } } : {});
    const q = askP(pup, { taskId: t.id, until: "2026-03-04" }, "2026-03-01T19:50").request; // offline
    assert.equal(C.processMissed(owner, O("2026-03-01T20:05")).length, 1);
    assert.equal(balance(owner), 7);
    syncBoth(owner, pup, at("2026-03-01T20:10"));
    for (const [s, c] of [[owner, O], [pup, P]]) {
      C.processMissed(s, c("2026-03-01T20:11"));
      assert.equal(balance(s), 12, "the points are back");
      assert.ok(C.visibleTasks(s).open.some((x) => x.id === t.id), "and it's open again");
    }
    syncBoth(owner, pup, at("2026-03-01T20:12"));
    const no = structuredClone(owner); // two ways on from here
    C.answerRequest(no, q.id, false, {}, O("2026-03-01T20:30"));
    assert.deepEqual(C.processMissed(no, O("2026-03-01T21:29")), []);
    assert.equal(C.processMissed(no, O("2026-03-01T21:30"))[0].id, "l-mx-" + t.id);
    assert.equal(balance(no), 7, "declined and not done: missed once");
    assert.deepEqual(C.processMissed(no, O("2026-03-01T21:31")).filter((e) => e.taskId === t.id), []);
    assert.ok(C.forgiveMiss(no, t.id, O("2026-03-01T21:40")).ok);
    assert.deepEqual(C.processMissed(no, O("2026-03-01T21:41")).filter((e) => e.taskId === t.id), [], "forgiven stays forgiven");
    C.answerRequest(owner, q.id, true, {}, O("2026-03-01T20:30"));
    assert.equal(dueOf(owner, t.id), "2026-03-04T20:00");
    assert.equal(C.visibleTasks(owner).open.filter((x) => x.seriesId === t.seriesId).length, 1, "only one copy, also when the next one was made already");
    assert.equal(C.processMissed(owner, O("2026-03-04T20:01")).filter((e) => e.taskId === t.id).length, 1, "the new deadline counts");
  }
});

test("a request dated back can't undo an old miss, and only the person's own requests count", () => {
  const { owner, pup, t } = waitingSetup();
  C.processMissed(owner, O("2026-03-01T20:05"));
  syncBoth(owner, pup, at("2026-03-01T20:06"));
  const forged = { id: "rq-fake", at: at("2026-03-01T19:00"), by: "d-b", to: "d-a", kind: "task", text: "x", rewardId: "", title: "", cost: 0, taskId: t.id, change: "pause", until: "2026-03-09", status: "pending", reply: "", updatedAt: at("2026-03-01T19:00"), updatedBy: "d-b", deleted: false };
  pup.requests.push(forged);
  syncBoth(owner, pup, at("2026-03-03T10:00"));
  C.processMissed(owner, O("2026-03-03T10:01"));
  assert.equal(balance(owner), 7, "over a day later it stays missed");
  // A forged answer (by the pup) doesn't excuse either.
  const b = waitingSetup();
  b.owner.requests.push({ ...forged, taskId: b.t.id, status: "approved", updatedAt: at("2026-03-01T20:00:30") + 60000 });
  assert.equal(C.processMissed(b.owner, O("2026-03-01T20:05")).length, 1);
});

test("routine steps: held until their day is over, then excused; the streak doesn't break", () => {
  const { owner, pup } = missedSetup();
  const r = C.saveRoutine(owner, null, ROUTINE({ by: "20:00" }), O("2026-03-01T10:05")).routine;
  syncBoth(owner, pup, at("2026-03-01T10:06"));
  const [bed, water] = stepsOn(pup, "2026-03-01");
  const q = askP(pup, { taskId: bed.id, until: "2026-03-05" }, "2026-03-01T19:00").request;
  syncBoth(owner, pup, at("2026-03-01T19:01"));
  const rem = C.computeReminders(pup, at("2026-03-01T19:30")).find((x) => x.kind === "missed" && x.id.includes("20260301"));
  assert.match(rem.text, /−5 pts/, "only the other step counts in the notice");
  assert.deepEqual(C.processMissed(owner, O("2026-03-01T20:01")).map((e) => e.taskId), [water.id], "the other step is missed as agreed");
  assert.deepEqual(C.processMissed(owner, O("2026-03-01T23:59")), []);
  assert.deepEqual(C.processMissed(owner, O("2026-03-02T00:01")), []);
  assert.ok(owner.ledger.some((e) => e.id === "l-exc-" + bed.id), "its day is over: excused");
  C.answerRequest(owner, q.id, false, {}, O("2026-03-02T09:00"));
  assert.deepEqual(C.processMissed(owner, O("2026-03-02T11:00")), [], "a 'no' the next day doesn't cost yesterday's step");
  assert.equal(C.processMissed(owner, O("2026-03-02T20:01")).length, 2, "today's count again");
  assert.ok(r);
});

test("pausing for hours and minutes: the deadline moves, the next copy keeps its time", () => {
  const { owner, pup, t } = waitingSetup({ repeat: { freq: "daily" } });
  assert.match(askP(pup, { taskId: t.id, minutes: 4 }, "2026-03-01T19:00").errors[0].message, /at least 5 minutes/);
  assert.match(askP(pup, { taskId: t.id, minutes: 1440 }, "2026-03-01T19:00").errors[0].message, /choose a day/);
  assert.match(askP(pup, { taskId: t.id, minutes: "90" }, "2026-03-01T19:00").errors[0].message, /at least/);
  const q = askP(pup, { taskId: t.id, minutes: 150, text: "Dinner ran late" }, "2026-03-01T19:00").request;
  assert.equal(q.text, "⏸️ Pause “Fetch” for 2 h 30 min: Dinner ran late");
  syncBoth(owner, pup, at("2026-03-01T19:01"));
  assert.ok(C.answerRequest(owner, q.id, true, {}, O("2026-03-01T19:30")).ok);
  syncBoth(owner, pup, at("2026-03-01T19:31"));
  assert.equal(dueOf(pup, t.id), "2026-03-01T22:30");
  assert.ok(!C.computeReminders(pup, at("2026-03-01T19:32")).some((x) => x.task === t.id && x.at < at("2026-03-01T21:30")));
  assert.deepEqual(C.processMissed(pup, P("2026-03-01T20:01")), []);
  const done = structuredClone(pup);
  const res = C.completeTask(done, t.id, P("2026-03-01T20:05")); // sooner is fine
  assert.ok(res.ok); assert.equal(res.next.due, "2026-03-02T20:00"); assert.equal(res.next.dueFrom, undefined);
  assert.equal(C.processMissed(pup, P("2026-03-01T22:31")).length, 1, "the new deadline counts");
  assert.ok(pup.tasks.some((x) => !x.deleted && x.seriesId === t.seriesId && x.due === "2026-03-02T20:00"));
  // Approved after the deadline: counted from the answer. Twice, and past midnight, still keeps the usual time.
  const b = waitingSetup({ repeat: { freq: "daily" } });
  const q2 = askP(b.pup, { taskId: b.t.id, minutes: 120 }, "2026-03-01T19:50").request;
  syncBoth(b.owner, b.pup, at("2026-03-01T19:51"));
  assert.ok(C.answerRequest(b.owner, q2.id, true, {}, O("2026-03-01T21:15")).ok);
  assert.equal(dueOf(b.owner, b.t.id), "2026-03-01T23:15");
  assert.ok(C.delayTask(b.owner, b.t.id, 60, O("2026-03-01T21:16")).ok);
  assert.equal(dueOf(b.owner, b.t.id), "2026-03-02T00:15");
  assert.equal(C.completeTask(b.owner, b.t.id, O("2026-03-02T00:10")).next.due, "2026-03-02T20:00");
  assert.equal(C.delayTask(b.pup, b.t.id, 60, P("2026-03-01T21:17")).ok, false, "a pup can't do it alone");
  // Saved, synced and backed up with its usual time; a bad one is refused.
  const back = JSON.parse(JSON.stringify(C.serializeBackup(b.owner, 1)));
  assert.equal(C.parseBackup(JSON.stringify(back), O("2026-03-02T01:00")).data.tasks.find((x) => x.id === b.t.id).dueFrom, "2026-03-01T20:00");
  back.data.tasks.find((x) => x.id === b.t.id).dueFrom = "soon";
  assert.equal(C.parseBackup(JSON.stringify(back), O("2026-03-02T01:00")).ok, false);
});

test("an older app in between drops 'minutes' and 'routineId': the request keeps them", () => {
  const { owner, pup, t } = waitingSetup();
  const q = askP(pup, { taskId: t.id, minutes: 30 }, "2026-03-01T19:00").request;
  const old = JSON.parse(JSON.stringify(C.syncPayload(pup, at("2026-03-01T19:01"))));
  const oq = old.data.requests.find((x) => x.id === q.id);
  delete oq.minutes; Object.assign(oq, { status: "declined", updatedAt: at("2026-03-01T19:05"), updatedBy: "d-a" });
  const v = C.validateSyncPayload(old); assert.ok(v.ok);
  C.applyMerge(pup, C.mergeShared(pup, v.data), at("2026-03-01T19:06"));
  const mine = pup.requests.find((x) => x.id === q.id);
  assert.equal(mine.status, "declined"); assert.equal(mine.minutes, 30);
  const bad = JSON.parse(JSON.stringify(C.syncPayload(pup, at("2026-03-01T19:07"))));
  bad.data.requests.find((x) => x.id === q.id).minutes = 1e9;
  assert.equal(C.validateSyncPayload(bad).ok, false);
  assert.ok(owner);
});

test("pausing a whole routine: until a day, or for some hours today; asked by the pup or done by the owner", () => {
  const { owner, pup } = missedSetup();
  const r = C.saveRoutine(owner, null, ROUTINE({ by: "20:00" }), O("2026-03-01T10:05")).routine;
  syncBoth(owner, pup, at("2026-03-01T10:06"));
  const bed = r.steps[0];
  C.pauseRoutineStep(owner, r.id, bed.id, "2026-03-10", O("2026-03-01T10:07")); // one step is paused longer
  assert.equal(C.pauseRoutine(pup, r.id, "2026-03-05", P("2026-03-01T10:08")).ok, false, "only whoever sets the tasks");
  syncBoth(owner, pup, at("2026-03-01T10:09"));
  const q = C.sendRequest(pup, { kind: "task", routineId: r.id, change: "pause", until: "2026-03-05", text: "Travelling" }, P("2026-03-01T11:00"));
  assert.ok(q.ok, JSON.stringify(q.errors));
  assert.equal(q.request.text, "⏸️ Pause “Morning (the whole routine)” until Mar 5: Travelling");
  assert.match(C.sendRequest(pup, { kind: "task", routineId: r.id, change: "pause", minutes: 30 }, P("2026-03-01T11:01")).errors[0].message, /already a request/);
  const water = stepsOn(pup, "2026-03-01")[0];
  assert.equal(C.pendingTaskRequest(pup, water.id).id, q.request.id, "its steps show it too");
  syncBoth(owner, pup, at("2026-03-01T11:02"));
  assert.equal(owner.requests.find((x) => x.id === q.request.id).routineId, r.id);
  assert.deepEqual(C.processMissed(owner, O("2026-03-01T20:05")), [], "not missed while the request waits");
  assert.ok(C.answerRequest(owner, q.request.id, true, {}, O("2026-03-01T20:10")).ok);
  syncBoth(owner, pup, at("2026-03-01T20:11"));
  for (const s of [owner, pup]) {
    const b = C.routineBoard(s, at("2026-03-01T20:12"))[0];
    assert.equal(b.pausedAll, "2026-03-05"); assert.equal(b.steps.length, 0);
    assert.deepEqual(b.paused.map((x) => x.title), ["Make the bed"], "the one paused longer is listed on its own");
    assert.equal(stepsOn(s, "2026-03-02").length, 0);
  }
  // A step added meanwhile waits too; bringing the routine back leaves the longer pause.
  C.saveRoutine(owner, r.id, { ...ROUTINE({ by: "20:00" }), steps: owner.routines[0].steps.concat([{ title: "Stretch", points: 1 }]) }, O("2026-03-02T09:00"));
  assert.equal(C.routineBoard(owner, at("2026-03-02T09:01"))[0].pausedAll, "2026-03-05");
  assert.ok(C.pauseRoutine(owner, r.id, "2026-03-07", O("2026-03-02T09:02")).ok, "another day");
  assert.equal(C.routineBoard(owner, at("2026-03-02T09:03"))[0].pausedAll, "2026-03-07");
  assert.ok(C.pauseRoutine(owner, r.id, "", O("2026-03-02T09:04")).ok);
  assert.deepEqual(stepsOn(owner, "2026-03-02").map((t) => t.title).sort(), ["Stretch", "Water"]);
  // For some hours: today's steps move together, stay on their day, and tomorrow is as usual.
  syncBoth(owner, pup, at("2026-03-02T09:05"));
  assert.match(C.delayRoutine(owner, r.id, 300, O("2026-03-02T09:06")).errors[0].message, /past midnight/);
  assert.ok(C.delayRoutine(owner, r.id, 90, O("2026-03-02T09:07")).ok);
  syncBoth(owner, pup, at("2026-03-02T09:08"));
  for (const [s, c] of [[owner, O], [pup, P]]) {
    C.syncRoutineTasks(s, c("2026-03-02T09:09"));
    assert.deepEqual(stepsOn(s, "2026-03-02").map((t) => t.due), ["2026-03-02T21:30", "2026-03-02T21:30"], "upkeep leaves it");
    assert.ok(stepsOn(s, "2026-03-03").every((t) => t.due === "2026-03-03T20:00"));
  }
  const ids = C.computeReminders(pup, at("2026-03-02T09:10")).filter((x) => x.task && x.task.startsWith("rt-") && x.at < at("2026-03-03T00:00"));
  assert.ok(ids.length && ids.every((x) => C.activeNoticeIds(pup, at("2026-03-02T09:10")).includes(x.task)));
  assert.equal(ids.find((x) => x.kind === "missed").at, at("2026-03-02T21:31"));
  assert.equal(C.processMissed(pup, P("2026-03-02T21:31")).length, 2);
  // Changing the routine's own time wins over the short pause.
  const c = missedSetup();
  const r2 = C.saveRoutine(c.owner, null, ROUTINE({ by: "20:00" }), O("2026-03-01T10:05")).routine;
  C.delayRoutine(c.owner, r2.id, 60, O("2026-03-01T10:06"));
  C.saveRoutine(c.owner, r2.id, { ...ROUTINE({ by: "22:30" }), steps: c.owner.routines[0].steps }, O("2026-03-01T10:07"));
  assert.ok(stepsOn(c.owner, "2026-03-01").every((t) => t.due === "2026-03-01T22:30" && !t.dueFrom));
});

test("a short pause approved late: a routine stays on its day, and one approved the next day is excused", () => {
  const { owner, pup } = missedSetup();
  const r = C.saveRoutine(owner, null, ROUTINE({ by: "20:00" }), O("2026-03-01T10:05")).routine;
  syncBoth(owner, pup, at("2026-03-01T10:06"));
  const q = C.sendRequest(pup, { kind: "task", routineId: r.id, change: "pause", minutes: 120 }, P("2026-03-01T19:00")).request;
  syncBoth(owner, pup, at("2026-03-01T19:01"));
  const nextDay = structuredClone(owner);
  assert.ok(C.answerRequest(owner, q.id, true, {}, O("2026-03-01T22:30")).ok);
  assert.ok(stepsOn(owner, "2026-03-01").every((t) => t.due === "2026-03-01T23:59"));
  assert.ok(C.answerRequest(nextDay, q.id, true, {}, O("2026-03-02T08:00")).ok);
  assert.deepEqual(C.processMissed(nextDay, O("2026-03-02T09:30")), []);
  assert.equal(balance(nextDay), 12);
  assert.ok(stepsOn(nextDay, "2026-03-02").every((t) => t.due === "2026-03-02T20:00"), "today is as usual");
});

test("forgiving a missed task as done: points back, its own points too, locked; only the one who may forgive", () => {
  const { owner, pup, t } = waitingSetup({ repeat: { freq: "daily" } });
  C.processMissed(pup, P("2026-03-01T20:01"));
  syncBoth(owner, pup, at("2026-03-01T20:02"));
  assert.equal(balance(owner), 7);
  assert.equal(C.forgiveMiss(pup, t.id, P("2026-03-01T20:03"), true).ok, false, "not the pup");
  const res = C.forgiveMiss(owner, t.id, O("2026-03-01T20:04"), true);
  assert.ok(res.ok && res.done); assert.equal(res.points, 5); assert.equal(res.earned, 10);
  syncBoth(owner, pup, at("2026-03-01T20:05"));
  for (const s of [owner, pup]) {
    assert.equal(balance(s), 22);
    assert.ok(C.isDone(s, t.id));
    assert.equal(C.visibleTasks(s).missed.length, 0);
    assert.equal(s.tasks.filter((x) => !x.deleted && x.seriesId === t.seriesId).length, 2, "one next copy");
  }
  assert.equal(C.forgiveMiss(owner, t.id, O("2026-03-01T20:06"), true).ok, false, "not twice");
  // A forged one by the pup's phone is refused by the owner's.
  const b = waitingSetup();
  C.processMissed(b.owner, O("2026-03-01T20:01"));
  syncBoth(b.owner, b.pup, at("2026-03-01T20:02"));
  b.pup.ledger.push({ id: "l-fg-x", type: "forgive", taskId: b.t.id, title: "Forgiven", points: 5, at: at("2026-03-01T20:03"), by: "d-b", for: "d-b" },
    { id: "l-x", type: "complete", taskId: b.t.id, title: "Fetch", points: 10, at: at("2026-03-01T20:04"), by: "d-b", for: "d-b", due: b.t.due });
  syncBoth(b.owner, b.pup, at("2026-03-01T20:05"));
  assert.equal(balance(b.owner), 7);
});

test("forgiving a routine step as done keeps the streak", () => {
  const { owner, pup } = missedSetup();
  const r = C.saveRoutine(owner, null, ROUTINE({ by: "20:00" }), O("2026-03-01T10:05")).routine;
  syncBoth(owner, pup, at("2026-03-01T10:06"));
  const [bed, water] = stepsOn(owner, "2026-03-01");
  C.completeTask(owner, bed.id, O("2026-03-01T19:00"));
  C.processMissed(owner, O("2026-03-01T20:01"));
  assert.ok(C.forgiveMiss(owner, water.id, O("2026-03-01T20:10"), true).ok, "an owner may skip the proof");
  assert.equal(C.routineStreak(owner, r, at("2026-03-01T20:11")).current, 1);
});

test("a missed task leaves the list after 24 hours; its points stay off", () => {
  const { pup, t } = waitingSetup();
  C.processMissed(pup, P("2026-03-01T20:01"));
  assert.deepEqual(C.visibleTasks(pup, at("2026-03-02T20:00")).missed.map((x) => x.id), [t.id]);
  const v = C.visibleTasks(pup, at("2026-03-02T20:01"));
  assert.equal(v.missed.length, 0); assert.ok(!v.open.some((x) => x.id === t.id), "and it doesn't turn up as open");
  assert.equal(balance(pup), 7);
});

// ------------------------------------------------------------ the walking view (2.22.0)
const L_LINE = (way) => C.routeLine(C.makeRoute(way.map(([x, y]) => off(x, y))).route);
const turned = (way) => C.routeTurns(L_LINE(way)).map((t) => C.turnWords(t.deg));

test("walking view: a route becomes a smooth line that keeps its length, start and finish", () => {
  const line = L_LINE(L_WAY);
  assert.ok(Math.abs(line.total - 1000) < 10);
  assert.ok(Math.hypot(...line.xy[0]) < 1.5);
  const e = line.xy[line.xy.length - 1];
  assert.ok(Math.hypot(e[0] - 600, e[1] - 400) < 3, `${e}`);
  const c = C.lineAt(line, 600); // the corner is rounded, but not away
  assert.ok(Math.hypot(c[0] - 600, c[1]) < 5, `${c}`);
  assert.ok(Math.abs(C.wrapDeg(C.lineBearing(line, 100, 130) - 90)) < 2, "east");
  assert.ok(Math.abs(C.wrapDeg(C.lineBearing(line, 800, 830))) < 2, "north");
  assert.equal(C.routeLine(null), null);
  assert.deepEqual(C.routeTurns(null), []);
});

test("walking view: bends are found once each, the right way round, and wobbles aren't bends", () => {
  const t = C.routeTurns(L_LINE(L_WAY));
  assert.equal(t.length, 1);
  assert.ok(Math.abs(t[0].s - 600) < 16 && Math.abs(t[0].deg + 90) < 8, JSON.stringify(t)); // east, then north = left
  assert.deepEqual(turned([[0, 0], [0, 200], [200, 200]]), ["right"]);
  assert.deepEqual(turned([[0, 0], [0, 200], [200, 200], [200, 400], [0, 400]]), ["right", "left", "left"]);
  assert.deepEqual(turned([[0, 0], [0, 200], [100, 300]]), ["slight right"]);
  assert.deepEqual(turned([[0, 0], [0, 200], [-120, 80]]), ["sharp left"]);
  assert.deepEqual(turned([[0, 0], [0, 200], [2, 0]]), ["turn around"]);
  assert.deepEqual(turned([[0, 0], [0, 400]]), []);
  assert.deepEqual(turned([[0, 0], [0, 100], [12, 120], [12, 300]]), [], "round a parked car and on");
  assert.deepEqual(turned([[0, 0], [0, 200], [40, 200], [40, 0]]), ["right", "right"], "round the end of a block");
  // A long gentle quarter circle (60 m radius): told from where it begins, always the same way.
  const arc = [[0, 0], [0, 100]];
  for (let a = 10; a <= 90; a += 10) arc.push([60 - 60 * Math.cos(a * Math.PI / 180), 100 + 60 * Math.sin(a * Math.PI / 180)]);
  arc.push([260, 160]);
  const g = C.routeTurns(L_LINE(arc));
  assert.ok(g.length >= 1 && g.length <= 2 && g.every((x) => x.deg > 0) && g[0].s > 90 && g[0].s < 130, JSON.stringify(g));
  // A recorded route with GPS wobble still has just its two corners.
  const rec = C.makeRoute(walkFixes([[0, 0], [300, 0], [300, 300], [600, 300]]).map((f) => [f.lat, f.lng])).route;
  assert.deepEqual(C.routeTurns(C.routeLine(rec)).map((x) => C.turnWords(x.deg)), ["left", "right"]);
});

test("walking view: the next sign counts down, then the next bend, then the finish", () => {
  const turns = [{ s: 100, deg: -90 }, { s: 300, deg: 45 }];
  assert.deepEqual(C.nextTurn(turns, 40, 500), { dist: 60, deg: -90 });
  assert.deepEqual(C.nextTurn(turns, 102, 500), { dist: 0, deg: -90 });
  assert.deepEqual(C.nextTurn(turns, 110, 500), { dist: 190, deg: 45 });
  assert.deepEqual(C.nextTurn(turns, 350, 500), { dist: 150, finish: true });
  assert.deepEqual(C.nextTurn([], 520, 500), { dist: 0, finish: true });
  assert.equal(C.signDist(52, false), "50 m"); assert.equal(C.signDist(2, false), "5 m"); assert.equal(C.signDist(997, false), "1.0 km"); assert.equal(C.signDist(1234, false), "1.2 km");
  assert.equal(C.signDist(50, true), "160 ft"); assert.equal(C.signDist(100, true), "350 ft"); assert.equal(C.signDist(1609, true), "1.0 mi"); assert.equal(C.signDist(320, true), "0.2 mi");
});

test("walking view: drawn on the path when close, where the GPS says when off it", () => {
  const route = L_ROUTE(), line = C.routeLine(route);
  const at = (x, y) => { const f = walkFixes([[0, 0], [x, 0]]), [lat, lng] = off(x, y); f.push({ lat, lng, acc: 5, at: f[f.length - 1].at + 3000 }); return C.analyzeWalk(route, f.slice(-3)); };
  const near = C.viewSpot(line, at(200, 8), 40);
  assert.ok(Math.abs(near[1]) < 1.5, `on the line: ${near}`);
  const aside = C.viewSpot(line, at(200, 30), 40);
  assert.ok(aside[1] > 16 && aside[1] < 21, `partly: ${aside}`);
  const a = at(200, 0);
  assert.deepEqual(C.viewSpot(line, { ...a, here: [200, 90] }, 40), [200, 90], "off the route: the real spot");
  assert.ok(a.s > 190 && a.s < 210 && Math.abs(a.total - line.total) < 1);
  assert.equal(C.viewSpot(line, { here: null }, 40), null);
  assert.deepEqual(C.viewSpot(null, { here: [1, 2], s: null }, 0), [1, 2], "a recording has no route");
});

test("walking view: which way they walk comes from real movement only", () => {
  const f = walkFixes([[0, 0], [60, 0]], { noise: 0 }), end = f[f.length - 1].at;
  assert.ok(Math.abs(C.walkCourse(f, end + 500) - 90) < 3);
  assert.ok(Math.abs(C.walkCourse(f, end + 500, 8) - 90) < 3, "a phone without a compass asks for a quicker answer");
  assert.equal(C.walkCourse(f, end + 20000), null, "old fixes say nothing");
  const still = Array.from({ length: 10 }, (_, i) => ({ ...f[0], lat: f[0].lat + (i % 2) * 2e-5, at: i * 2000 }));
  assert.equal(C.walkCourse(still, 18500), null, "standing still");
  assert.equal(C.walkCourse([], 0), null);
  assert.equal(C.walkCourse(f.map((x) => ({ ...x, acc: 60 })), end), null, "too vague");
});

test("walking view: turns with the compass at once, and walking straight corrects a compass that's off", () => {
  const run = (m, secs, compass, course) => { for (let t = 0; t < secs; t += 0.05) m = C.walkHeading(m, { compass, course, dt: 0.05 }); return m; };
  const near = (a, b, by) => assert.ok(Math.abs(C.wrapDeg(a - b)) <= by, `${a} should be about ${b}`);
  let m = run({}, 1, 350, null);
  near(m.out, 350, 1);
  m = run(m, 1, 20, null);      // standing, turning the phone across north: follows within a second, the short way
  near(m.out, 20, 2);
  // Walking east with a compass that says 130: within half a minute of going straight the view is right.
  m = run({}, 30, 130, 90);
  near(m.out, 90, 4);
  // Then turning left on the spot by 90: the view turns by 90 at once, though the last steps still point east.
  m = run(m, 1.5, 40, 90);
  near(m.out, 0, 8);
  m = run(m, 5, 40, null);
  near(m.out, 0, 8);
  // No compass in this phone: the way they walk, and it stays when they stop.
  m = run({}, 4, NaN, 200);
  near(m.out, 200, 2);
  m = run(m, 5, null, null);
  near(m.out, 200, 2);
  assert.equal(C.walkHeading({}, { compass: null, course: null, dt: 0.05 }).out, undefined);
});

test("2.23.2: before a walk, what would stop it is always said, what might only once", () => {
  const kinds = (p, told) => C.walkPowerWarnings(p, told).map((w) => w.kind);
  assert.deepEqual(kinds({ battery: "free", saver: false, saverGps: false }, []), []);
  assert.deepEqual(kinds({ battery: "optimized", saver: false }, []), ["optimized"]);
  assert.deepEqual(kinds({ battery: "optimized", saver: false }, ["optimized"]), [], "the normal setting is only mentioned once");
  assert.deepEqual(kinds({ battery: "restricted", saver: false }, ["restricted", "optimized"]), ["restricted"], "this stops it: every time");
  assert.deepEqual(kinds({ battery: "free", saver: true, saverGps: true }, ["saver", "saver-gps"]), ["saver-gps"], "so does this");
  assert.deepEqual(kinds({ battery: "free", saver: true, saverGps: false }, []), ["saver"]);
  assert.deepEqual(kinds({ battery: "free", saver: true, saverGps: false }, ["saver"]), []);
  assert.deepEqual(kinds({ battery: "restricted", saver: true, saverGps: true }, []), ["restricted", "saver-gps"], "the worst first");
  for (const odd of [null, undefined, "x", [], {}]) assert.deepEqual(kinds(odd, null), [], "an app part that can't say: no question");
  assert.deepEqual(C.walkPowerWarnings({ battery: "restricted" }, "junk"), [{ kind: "restricted", sure: true }]);
});

test("2.23.3: a routine step of a day that's over never counts as late when nothing on the Tasks page shows it", () => {
  const late = (st, me, time) => C.attention(st, me, at(time)).filter((x) => x.kind === "late").map((x) => x.id);
  const notice = (st, time) => C.activeNoticeIds(st, at(time)).filter((id) => /^rt-.*20260301/.test(id)).length;
  const start = () => {
    const { owner, pup } = missedSetup();
    const r = C.saveRoutine(owner, null, ROUTINE({ by: "20:00", steps: [{ title: "Make the bed", points: 5 }] }), O("2026-03-01T10:05")).routine;
    syncBoth(owner, pup, at("2026-03-01T10:06"));
    return { owner, pup, r, bed: stepsOn(pup, "2026-03-01")[0] };
  };
  // As it happened: asked to pause it in time, answered the next day, so the step was excused and its day was over.
  const a = start();
  const q = askP(a.pup, { taskId: a.bed.id, until: "2026-03-02" }, "2026-03-01T19:59").request;
  syncBoth(a.owner, a.pup, at("2026-03-01T20:00"));
  assert.deepEqual(late(a.pup, "d-b", "2026-03-01T21:00"), [a.bed.id], "still on today's checklist: late");
  assert.equal(notice(a.pup, "2026-03-01T21:00"), 1);
  assert.ok(C.answerRequest(a.owner, q.id, true, {}, O("2026-03-02T08:45")).ok);
  syncBoth(a.owner, a.pup, at("2026-03-02T08:46"));
  C.processMissed(a.pup, P("2026-03-02T08:47"));
  assert.ok(a.pup.tasks.some((t) => t.id === a.bed.id && !t.deleted) && !C.foldLedger(a.pup.ledger).failed.has(a.bed.id), "excused, not missed");
  assert.deepEqual(late(a.pup, "d-b", "2026-03-02T09:00"), []);
  assert.equal(notice(a.pup, "2026-03-02T09:00"), 0, "its reminder may go too");
  // Excused by a yellow (then green again).
  const b = start();
  C.addCheckin(b.pup, { color: "yellow" }, P("2026-03-01T19:00"));
  C.addCheckin(b.pup, { color: "green" }, P("2026-03-01T20:30"));
  C.processMissed(b.pup, P("2026-03-01T20:31"));
  assert.ok(b.pup.ledger.some((e) => e.id === "l-exc-" + b.bed.id));
  assert.deepEqual(late(b.pup, "d-b", "2026-03-02T09:00"), []);
  // Today's own step does count once it's late, and its reminder stays from the day before.
  const today = C.activeNoticeIds(b.pup, at("2026-03-02T09:00"));
  C.syncRoutineTasks(b.pup, P("2026-03-02T09:00"));
  const next = stepsOn(b.pup, "2026-03-02")[0];
  assert.deepEqual(late(b.pup, "d-b", "2026-03-02T20:05"), [next.id]);
  assert.ok(C.activeNoticeIds(b.pup, at("2026-03-01T22:00")).some((id) => id.includes("20260302")) && today.some((id) => id.includes("20260302")));
  // No missed-tasks agreement: nothing ever marks it missed, and it still doesn't haunt the count.
  const s = emptyState(at("2026-03-01T05:00"));
  C.saveRoutine(s, null, ROUTINE(), ctx("2026-03-01T06:00"));
  assert.equal(late(s, s.deviceId, "2026-03-01T10:00").length, 2);
  assert.equal(late(s, s.deviceId, "2026-03-02T08:00").length, 0);
  // A one-off task stays on the list, so it stays late.
  const one = addT(s, { title: "Fetch", due: "2026-03-01T20:00" }, "2026-03-01T06:01");
  assert.deepEqual(late(s, s.deviceId, "2026-03-03T08:00"), [one.id]);
});

// ------------------------------------------------------------------ switches follow the owner-and-pup rules (2.24.0)

/** Two switches whose phones both know the 2.24 rules. W: a day after SWITCH_SINCE. */
function switches() {
  const { a, b } = linked();
  syncBoth(a, b, at("2027-03-01T09:00"));
  return { a, b, A: (t) => as("d-a", "2027-03-01T" + t), B: (t) => as("d-b", "2027-03-01T" + t), now: (t) => at("2027-03-01T" + t) };
}
const T27 = (title, due = "2027-03-01T20:00", more) => ({ title, due, points: 10, note: "", repeat: "none", ...more });
const in_ = (s, id) => s.tasks.find((x) => x.id === id);

test("2.24.0: as switches a task is for the other one; they do it, whoever set it leads it", () => {
  const { a, b, A, B, now } = switches();
  const t = C.addTask(a, T27("Dishes"), A("10:00")).task;
  assert.equal(t.assignee, "d-b");
  syncBoth(a, b, now("10:01"));
  // Only A changes it.
  assert.equal(C.updateTask(b, t.id, T27("Nothing"), B("10:02")).ok, false);
  assert.equal(C.deleteTask(b, t.id, B("10:02")).ok, false);
  assert.equal(C.pauseTask(b, t.id, "2027-03-03", B("10:02")).ok, false);
  assert.equal(C.delayTask(b, t.id, 60, B("10:02")).ok, false);
  assert.ok(C.updateTask(a, t.id, T27("Dishes and pans"), A("10:02")).ok);
  // B can ask, A can't ask about what they set.
  assert.equal(C.sendRequest(a, { kind: "task", taskId: t.id, change: "remove" }, A("10:03")).ok, false);
  const q = C.sendRequest(b, { kind: "task", taskId: t.id, change: "pause", minutes: 60 }, B("10:03"));
  assert.ok(q.ok);
  syncBoth(a, b, now("10:04"));
  assert.ok(C.answerRequest(a, q.request.id, true, {}, A("10:05")).ok);
  syncBoth(a, b, now("10:06"));
  assert.equal(in_(b, t.id).due, "2027-03-01T21:00");
  // B's own tick earns B's points and can be undone; A's tick for B earns B's points and locks.
  assert.equal(C.tickLocks(b, in_(b, t.id), "d-b"), false);
  assert.equal(C.tickLocks(a, in_(a, t.id), "d-a"), true);
  assert.ok(C.completeTask(b, t.id, B("11:00")).ok);
  assert.ok(C.reopenTask(b, t.id, B("11:01")).ok);
  syncBoth(a, b, now("11:02"));
  assert.ok(C.completeTask(a, t.id, A("11:03")).ok);
  syncBoth(a, b, now("11:04"));
  assert.equal(C.reopenTask(b, t.id, B("11:05")).reason, "locked");
  for (const s of [a, b]) { assert.equal(C.foldLedger(s.ledger, "d-b").balance, 10); assert.equal(C.foldLedger(s.ledger, "d-a").balance, 0); }
  // Each sees their own to-do and their own counts.
  const u = C.addTask(b, T27("Walk"), B("12:00")).task;
  syncBoth(a, b, now("12:01"));
  assert.equal(u.assignee, "d-a");
  assert.equal(C.summary(a, now("12:02")).open, 1); assert.equal(C.summary(b, now("12:02")).open, 0);
  assert.deepEqual([C.taskSide(a, in_(a, u.id), "d-a"), C.taskSide(b, u, "d-b")], ["mine", "theirs"]);
  assert.ok(C.alertsFor(b, "d-a", now("12:02")).some((x) => x.id === "t:" + u.id), "A hears about the new task");
  assert.equal(C.attention(b, "d-b", now("22:00")).filter((x) => x.kind === "late").length, 0, "what A is late with isn't late for B");
  assert.equal(C.attention(a, "d-a", now("22:00")).filter((x) => x.kind === "late").length, 1);
});

test("2.24.0: as switches a task set for a later day opens then, for both", () => {
  const { a, b, A, B, now } = switches();
  const t = C.addTask(a, T27("Later", "2027-03-04T20:00", { notBefore: "2027-03-04T08:00" }), A("10:00")).task;
  const d = C.addTask(a, T27("Daily", "2027-03-01T20:00", { repeat: { freq: "daily", interval: 1 } }), A("10:00")).task;
  syncBoth(a, b, now("10:01"));
  assert.equal(C.completeTask(b, t.id, B("10:02")).reason, "not-yet");
  assert.equal(C.completeTask(a, t.id, A("10:02")).reason, "not-yet");
  assert.equal(C.updateTask(b, t.id, T27("Later", "2027-03-01T20:00"), B("10:03")).ok, false, "B can't take the lock off");
  const next = C.completeTask(b, d.id, B("10:04")).next;
  assert.equal(next.assignee, "d-b");
  assert.equal(C.completeTask(b, next.id, B("10:05")).reason, "not-yet", "tomorrow's opens tomorrow");
  syncBoth(a, b, now("10:06"));
  assert.ok(in_(a, next.id));
});

test("2.24.0: as switches the one who set it checks proof, or ticks it having seen it", () => {
  const { a, b, A, B, now } = switches();
  const t = C.addTask(a, T27("Photo", "2027-03-01T20:00", { proof: { photos: 1, voice: false } }), A("10:00")).task;
  const u = C.addTask(a, T27("Photo 2", "2027-03-01T20:00", { proof: { photos: 1, voice: false } }), A("10:00")).task;
  syncBoth(a, b, now("10:01"));
  assert.equal(C.completeTask(b, t.id, B("10:02")).reason, "proof");
  assert.equal(C.submitProof(a, t.id, { photos: ["p-" + "a".repeat(32)] }, A("10:02")).ok, false, "A can't hand in B's");
  const pid = C.newId("ph").replace(/^ph-?/, "");
  assert.equal(C.canHandIn(b, in_(b, t.id), "d-b"), true); assert.equal(C.canHandIn(a, t, "d-a"), false);
  assert.equal(C.canSkipProof(a, "d-a", t), true); assert.equal(C.canSkipProof(b, "d-b", in_(b, t.id)), false);
  assert.ok(C.completeTask(a, u.id, A("10:03")).ok, "A saw it done");
  syncBoth(a, b, now("10:04"));
  assert.equal(C.foldLedger(b.ledger, "d-b").balance, 10);
  assert.ok(pid);
});

test("2.24.0: as switches missed tasks cost the one who missed them, and the other one forgives", () => {
  const { a, b, A, B, now } = switches();
  const g = C.saveAgreement(a, null, { kind: "missed", title: "Missed", points: 5 }, A("09:10")).agreement;
  syncBoth(a, b, now("09:11"));
  C.respondAgreement(b, g.id, true, B("09:12"));
  C.sendNote(a, { text: "Hi", points: 20 }, A("09:13")); C.sendNote(b, { text: "Hi", points: 20 }, B("09:13"));
  const t = C.addTask(a, T27("For B", "2027-03-01T10:00"), A("09:14")).task;
  const u = C.addTask(b, T27("For A", "2027-03-01T10:00"), B("09:14")).task;
  syncBoth(a, b, now("09:15"));
  assert.equal(C.processMissed(a, A("10:02")).length, 2);
  C.processMissed(b, B("10:02"));
  syncBoth(a, b, now("10:03"));
  for (const s of [a, b]) for (const id of ["d-a", "d-b"]) assert.equal(C.foldLedger(s.ledger, id).balance, 15, "once each");
  assert.equal(C.completeTask(b, t.id, B("10:04")).reason, "missed");
  assert.equal(C.forgiveMiss(b, t.id, B("10:05")).ok, false, "not your own");
  assert.equal(C.forgiveMiss(a, u.id, A("10:05")).ok, false);
  assert.ok(C.forgiveMiss(a, t.id, A("10:05"), true).done);
  assert.ok(C.forgiveMiss(b, u.id, B("10:05")).ok);
  syncBoth(a, b, now("10:06"));
  for (const s of [a, b]) { assert.equal(C.foldLedger(s.ledger, "d-b").balance, 30); assert.equal(C.foldLedger(s.ledger, "d-a").balance, 20); }
  // A yellow from the one doing it excuses it until the other decides.
  const y = C.addTask(a, T27("Yellow", "2027-03-01T12:00"), A("10:10")).task;
  C.addCheckin(b, { color: "yellow" }, B("11:00"));
  syncBoth(a, b, now("11:01"));
  assert.equal(C.processMissed(a, A("12:02")).length, 0);
  assert.equal(C.decideYellow(b, y.id, true, B("12:03")).ok, false);
  assert.equal(C.decideYellow(a, y.id, true, A("12:03")).points, 5);
});

test("2.24.0: a switch's missed-tasks or deduction agreement from before only counts once both agree again", () => {
  const { a, b } = linked();
  const g = C.saveAgreement(a, null, { kind: "missed", title: "Missed", points: 5 }, as("d-a", "2026-12-01T09:00")).agreement;
  const d = C.saveAgreement(a, null, { kind: "deduction", title: "Rude", points: 5 }, as("d-a", "2026-12-01T09:00")).agreement;
  syncBoth(a, b, at("2026-12-01T09:01"));
  for (const x of [g, d]) C.respondAgreement(b, x.id, true, as("d-b", "2026-12-01T09:02"));
  C.sendNote(a, { text: "Hi", points: 20 }, as("d-a", "2026-12-01T09:03"));
  C.addTask(a, T27("Old", "2026-12-02T10:00"), as("d-a", "2026-12-01T09:04"));
  syncBoth(a, b, at("2026-12-01T09:05"));
  const later = (id) => as(id, "2026-12-20T10:00");
  assert.equal(C.agreementStatus(a, a.agreements[0], later("d-a").now).active, true);
  assert.equal(C.processMissed(a, later("d-a")).length, 0);
  assert.match(C.deductPoints(a, d.id, { points: 2, reason: "x" }, later("d-a")).errors[0].message, /agree to this again/);
  for (const x of [g, d]) { C.respondAgreement(a, x.id, true, later("d-a")); C.respondAgreement(b, x.id, true, later("d-b")); }
  syncBoth(a, b, later("d-a").now);
  assert.equal(C.processMissed(a, later("d-a")).length, 0, "and nothing due before that is missed");
  assert.equal(C.deductPoints(a, d.id, { points: 2, reason: "x" }, later("d-a")).cost, 2);
  assert.equal(C.foldLedger(a.ledger, "d-b").balance, 18, "from the other one, never your own");
  assert.equal(C.deductPoints(b, d.id, { points: 2, reason: "x" }, later("d-b")).ok, false, "A has no points");
});

test("2.24.0: as switches rewards, goals and routines are for the other one too", () => {
  const { a, b, A, B, now } = switches();
  const r = C.saveReward(a, null, { title: "Massage", cost: 10 }, A("09:00")).reward;
  const old = C.saveReward(a, null, { title: "Old one", cost: 10 }, A("09:00")).reward; delete old.for;
  const g = C.saveGoal(a, null, { title: "Ritual", stages: [{ title: "One", points: 10 }, { title: "Two", points: 5 }] }, A("09:00")).goal;
  const rt = C.saveRoutine(a, null, { title: "Evening", by: "21:00", days: [0, 1, 2, 3, 4, 5, 6], steps: [{ title: "Teeth", points: 5 }], bonus: 5, active: true }, A("09:00")).routine;
  syncBoth(a, b, now("09:01"));
  assert.deepEqual([r.for, g.for, rt.for], ["d-b", "d-b", "d-b"]);
  assert.ok(C.saveReward(b, old.id, { title: "Old one", cost: 10 }, B("09:02")).ok, "one from before: either");
  assert.equal(C.saveReward(b, r.id, { title: "Massage", cost: 1 }, B("09:02")).ok, false);
  assert.equal(C.deleteReward(b, r.id, B("09:02")).ok, false);
  // Goals: A marks stages done, B gets the points.
  assert.equal(C.markStage(b, g.id, B("09:03")).ok, false);
  assert.equal(C.saveGoal(b, g.id, { title: "Easy", stages: [] }, B("09:03")).ok, false);
  assert.ok(C.markStage(a, g.id, A("09:03")).ok);
  syncBoth(a, b, now("09:04"));
  assert.equal(C.foldLedger(b.ledger, "d-b").balance, 10);
  // Rewards: B asks, A approves; A can't ask for B's.
  C.sendNote(b, { text: "x", points: 20 }, B("09:05"));
  syncBoth(a, b, now("09:05"));
  assert.equal(C.sendRequest(a, { kind: "reward", rewardId: r.id }, A("09:06")).ok, false);
  const q = C.sendRequest(b, { kind: "reward", rewardId: r.id }, B("09:06")).request;
  syncBoth(a, b, now("09:07"));
  assert.ok(C.answerRequest(a, q.id, true, {}, A("09:08")).ok);
  assert.equal(C.foldLedger(a.ledger, "d-b").balance, 0);
  // The routine is B's: its steps, its streak bonus, and only A changes it.
  assert.equal(C.saveRoutine(b, rt.id, { ...rt, title: "None" }, B("09:09")).ok, false);
  assert.equal(C.deleteRoutine(b, rt.id, B("09:09")).ok, false);
  assert.equal(C.pauseRoutine(b, rt.id, "2027-03-03", B("09:09")).ok, false);
  const step = b.tasks.find((x) => x.routineId === rt.id && !x.deleted);
  assert.equal(step.assignee, "d-b");
  assert.ok(C.sendRequest(b, { kind: "task", routineId: rt.id, change: "pause", until: "2027-03-03" }, B("09:10")).ok);
  assert.equal(C.sendRequest(a, { kind: "task", routineId: rt.id, change: "pause", until: "2027-03-03" }, A("09:10")).ok, false);
});

test("2.24.0: who older shared things are for is settled the same way on both phones, and stays", () => {
  const { a, b } = linked();
  // As 2.23 left them: no one named.
  const bare = (s, x) => { delete x.assignee; delete x.for; return x; };
  const W = "2026-12-10T";
  const t1 = bare(a, C.addTask(a, T27("A set it", W + "20:00"), as("d-a", W + "09:00")).task);
  const t2 = bare(a, C.addTask(a, T27("A does it daily", W + "20:00", { repeat: { freq: "daily", interval: 1 } }), as("d-a", W + "09:00")).task);
  a.ledger.push({ id: "l-old1", type: "complete", taskId: t2.id, title: "x", points: 10, at: at(W + "10:00"), by: "d-a", for: "d-a", due: t2.due });
  const rt = bare(a, C.saveRoutine(a, null, { title: "Evening", by: "21:00", days: [0, 1, 2, 3, 4, 5, 6], steps: [{ title: "Teeth", points: 5 }], bonus: 5, active: true }, as("d-a", W + "09:00")).routine);
  a.tasks.forEach((t) => bare(a, t));
  const g = bare(a, C.saveGoal(a, null, { title: "Ritual", stages: [{ title: "One", points: 10 }] }, as("d-a", W + "09:00")).goal);
  const copy = JSON.parse(JSON.stringify(C.syncPayload(a, at(W + "11:00"))));
  const v = C.validateSyncPayload(copy);
  C.applyMerge(b, C.mergeShared(b, v.data), at(W + "11:00"));
  assert.ok(C.settleDoers(a)); assert.equal(C.settleDoers(a), false, "once is enough");
  for (const s of [a, b]) {
    assert.equal(in_(s, t1.id).assignee, "d-b", "not for the one who set it");
    assert.equal(in_(s, t2.id).assignee, "d-a", "whoever has been doing it goes on doing it");
    assert.equal(s.routines[0].for, "d-b"); assert.equal(s.goals[0].for, "d-b");
    assert.ok(s.tasks.filter((t) => t.routineId === rt.id).every((t) => t.assignee === "d-b"));
    assert.equal(in_(s, t1.id).updatedAt, t1.updatedAt, "nothing counts as changed");
  }
  assert.ok(g);
  // An older app's copy has nobody named: what we settled stays, also when that copy is newer.
  const p = JSON.parse(JSON.stringify(C.syncPayload(b, at(W + "12:00"))));
  delete p.data.rules;
  for (const k of ["routines", "goals", "rewards"]) p.data[k].forEach((x) => { delete x.for; x.updatedAt += 5; });
  p.data.tasks.forEach((x) => { delete x.assignee; x.updatedAt += 5; x.updatedBy = "d-b"; });
  C.applyMerge(a, C.mergeShared(a, C.validateSyncPayload(p).data), at(W + "12:01"));
  assert.equal(in_(a, t1.id).assignee, "d-b"); assert.equal(in_(a, t2.id).assignee, "d-a");
  assert.equal(a.routines[0].for, "d-b"); assert.equal(a.goals[0].for, "d-b");
  // Saved and loaded again.
  const back = C.loadState(C.serializeState(a), null, as("d-a", W + "12:02")).state;
  assert.equal(back.routines[0].for, "d-b"); assert.equal(back.goals[0].for, "d-b"); assert.equal(in_(back, t1.id).assignee, "d-b");
});

test("2.24.0: a switch's phone can't give itself points or change what was set for it", () => {
  const { a, b, A, B, now } = switches();
  assert.ok(a.partner.rulesAt && b.partner.rulesAt, "both apps know the rules");
  const t = C.addTask(a, T27("Hard one"), A("10:00")).task;
  const mineB = C.addTask(b, T27("For A"), B("10:00")).task;
  syncBoth(a, b, now("10:01"));
  // B's tampered phone: an easier task, more points, a made-up task, a bonus, a forgiveness, a goal stage, A's task ticked for B.
  Object.assign(in_(b, t.id), { title: "Easy one", points: 100, due: "2027-03-09T20:00", updatedAt: now("10:05"), updatedBy: "d-b" });
  b.tasks.push({ ...t, id: "t-fake", seriesId: "s-fake", title: "Fake", points: 100, assignee: "d-b", createdAt: now("10:05"), updatedAt: now("10:05"), updatedBy: "d-b" });
  const L = (id, type, more) => b.ledger.push({ id, type, title: "x", at: now("10:06"), by: "d-b", for: "d-b", ...more });
  L("l-f1", "complete", { taskId: t.id, points: 100 });
  L("l-f2", "complete", { taskId: "t-fake", points: 100 });
  L("l-f3", "adjust", { points: 50 });
  L("l-f4", "forgive", { taskId: t.id, points: 50 });
  L("l-f5", "complete", { taskId: mineB.id, points: 10 });
  L("l-gs-zz-1-0", "adjust", { points: 50 });
  const p = C.validateSyncPayload(JSON.parse(JSON.stringify(C.syncPayload(b, now("10:07")))));
  assert.ok(p.ok, JSON.stringify(p.errors));
  C.applyMerge(a, C.mergeShared(a, p.data), now("10:07"));
  assert.equal(in_(a, t.id).title, "Hard one"); assert.equal(in_(a, t.id).points, 10);
  assert.equal(in_(a, "t-fake"), undefined);
  assert.equal(C.foldLedger(a.ledger, "d-b").balance, 10, "only the real task, for what it's worth");
  // Nor can they make what they set for A their own…
  const q = C.validateSyncPayload(JSON.parse(JSON.stringify(C.syncPayload(b, now("10:08")))));
  q.data.tasks.find((x) => x.id === mineB.id).assignee = "d-b";
  q.data.tasks.find((x) => x.id === mineB.id).updatedAt = now("10:08");
  C.applyMerge(a, C.mergeShared(a, q.data), now("10:08"));
  assert.equal(in_(a, mineB.id).assignee, "d-a");
  // …but what they lead is theirs: an edit, a tick, a bonus for A all arrive.
  const { a: a2, b: b2 } = switches();
  const w = C.addTask(b2, T27("For A"), B("10:00")).task;
  syncBoth(a2, b2, now("10:01"));
  assert.ok(C.updateTask(b2, w.id, T27("For A, longer"), B("10:02")).ok);
  assert.ok(C.completeTask(b2, w.id, B("10:03")).ok);
  C.sendNote(b2, { text: "Good", points: 5 }, B("10:04"));
  syncBoth(a2, b2, now("10:05"));
  assert.equal(in_(a2, w.id).title, "For A, longer");
  assert.equal(C.foldLedger(a2.ledger, "d-a").balance, 15);
});

test("2.24.0: a partner on an older app keeps working: their changes are taken as before", () => {
  const { a, b } = linked();
  const t = C.addTask(a, T27("Dishes"), as("d-a", "2027-03-01T10:00")).task;
  const send = (from, to, when) => {
    const p = JSON.parse(JSON.stringify(C.syncPayload(from, at(when)))); delete p.data.rules;
    C.applyMerge(to, C.mergeShared(to, C.validateSyncPayload(p).data), at(when));
  };
  send(a, b, "2027-03-01T10:01");
  Object.assign(in_(b, t.id), { title: "Dishes (B)", updatedAt: at("2027-03-01T10:02"), updatedBy: "d-b" });
  b.ledger.push({ id: "l-o1", type: "complete", taskId: t.id, title: "Dishes", points: 10, at: at("2027-03-01T10:03"), by: "d-b", for: "d-b" });
  send(b, a, "2027-03-01T10:04");
  assert.equal(a.partner.rulesAt, undefined);
  assert.equal(in_(a, t.id).title, "Dishes (B)");
  assert.equal(C.foldLedger(a.ledger, "d-b").balance, 10);
});

test("2.24.0: switches who become owner and pup: what was still to do is the pup's", () => {
  const { a, b, A, B, now } = switches();
  const t = C.addTask(b, T27("Was A's"), B("10:00")).task;
  syncBoth(a, b, now("10:01"));
  for (const [s, me] of [[a, "organizer"], [b, "participant"]]) { s.profile.role = me; C.touchMember(s, now("10:02")); }
  syncBoth(a, b, now("10:03"));
  assert.equal(C.roles(a).owner, "d-a");
  for (const s of [a, b]) { assert.equal(in_(s, t.id).assignee, "d-b"); assert.equal(C.taskSide(s, in_(s, t.id), "d-b"), "mine"); }
  assert.ok(C.completeTask(b, t.id, B("10:04")).ok);
  assert.equal(C.foldLedger(b.ledger, "d-b").balance, 10);
  assert.ok(A);
});

test("2.24.1: pausing a step task pauses the count on the pup's phone, keeping the steps so far", () => {
  const { owner, pup } = ownerPup();
  const t = C.addTask(owner, { ...task("3k steps"), steps: { goal: 3000 } }, O("2026-03-01T09:00")).task;
  const before = C.addTask(owner, { ...task("Paused first"), steps: { goal: 3000 } }, O("2026-03-01T09:00")).task;
  assert.ok(C.delayTask(owner, before.id, 60, O("2026-03-01T09:30")).ok);
  syncBoth(owner, pup, at("2026-03-01T09:31"));
  const session = { taskId: t.id, startedAt: at("2026-03-01T10:00") };
  const now = (s) => at(s);
  assert.equal(C.stepsShouldPause(pup, pup.tasks.find((x) => x.id === t.id), session, now("2026-03-01T10:20")), false, "counting");
  assert.equal(C.stepsShouldPause(pup, pup.tasks.find((x) => x.id === before.id), { ...session, taskId: before.id }, now("2026-03-01T10:20")), false, "a pause before counting began doesn't stop it");
  // An edit that moves the deadline isn't a pause.
  C.updateTask(owner, t.id, { ...task("3k steps"), due: "2026-03-01T21:00", steps: { goal: 3000 } }, O("2026-03-01T10:10"));
  syncBoth(owner, pup, at("2026-03-01T10:11"));
  assert.equal(C.stepsShouldPause(pup, pup.tasks.find((x) => x.id === t.id), session, now("2026-03-01T10:20")), false);
  // Paused for two hours (the owner, or approving the pup's request): counting pauses; it may go on at once.
  assert.ok(C.delayTask(owner, t.id, 120, O("2026-03-01T10:30")).ok);
  syncBoth(owner, pup, at("2026-03-01T10:31"));
  assert.equal(C.stepsShouldPause(pup, pup.tasks.find((x) => x.id === t.id), session, now("2026-03-01T10:31")), true);
  assert.equal(C.stepsShouldPause(pup, pup.tasks.find((x) => x.id === t.id), { ...session, paused: true }, now("2026-03-01T10:31")), false, "already paused");
  assert.equal(C.stepsGoOnError(pup, pup.tasks.find((x) => x.id === t.id), now("2026-03-01T10:40")), "", "a short pause can be ended early");
  const goneOn = { ...session, resumedAt: at("2026-03-01T10:45") };
  assert.equal(C.stepsShouldPause(pup, pup.tasks.find((x) => x.id === t.id), goneOn, now("2026-03-01T10:46")), false, "going on isn't undone by the same pause");
  // Paused until a day: paused, and it can't go on before then.
  assert.ok(C.pauseTask(owner, t.id, "2026-03-03", O("2026-03-01T11:00")).ok);
  syncBoth(owner, pup, at("2026-03-01T11:01"));
  assert.equal(C.stepsShouldPause(pup, pup.tasks.find((x) => x.id === t.id), goneOn, now("2026-03-01T11:01")), true);
  assert.match(C.stepsGoOnError(pup, pup.tasks.find((x) => x.id === t.id), now("2026-03-02T15:00")), /paused until Mar 3/);
  assert.equal(C.stepsGoOnError(pup, pup.tasks.find((x) => x.id === t.id), now("2026-03-03T08:00")), "");
  // The pup's own pause (or red) keeps it from going on too.
  pup.settings.paused = true;
  assert.match(C.stepsGoOnError(pup, pup.tasks.find((x) => x.id === t.id), now("2026-03-03T08:00")), /paused/);
});

test("2.24.1: a step count's pause is dated to when it was made, not when it arrived", () => {
  const { owner, pup } = ownerPup();
  const t = C.addTask(owner, { ...task("3k steps"), steps: { goal: 3000 } }, O("2026-03-01T09:00")).task;
  syncBoth(owner, pup, at("2026-03-01T09:01"));
  const s = { taskId: t.id, startedAt: at("2026-03-01T10:00") };
  assert.ok(C.delayTask(owner, t.id, 60, O("2026-03-01T10:30")).ok);
  syncBoth(owner, pup, at("2026-03-01T11:15")); // reached the pup's phone 45 minutes later
  const mine = pup.tasks.find((x) => x.id === t.id);
  assert.equal(C.stepsPausedSince(pup, mine, s, at("2026-03-01T11:15")), at("2026-03-01T10:30"));
  assert.equal(C.stepsPausedSince(pup, mine, { ...s, resumedAt: at("2026-03-01T10:40") }, at("2026-03-01T11:15")), at("2026-03-01T10:40"), "never before it went on");
  pup.settings.paused = true; pup.settings.pausedAt = at("2026-03-01T10:50");
  assert.equal(C.stepsPausedSince(pup, mine, s, at("2026-03-01T11:15")), at("2026-03-01T10:50"), "the person's own pause");
});
