/*
 * Dev only: fill localStorage with a book of pretend partners before app.js loads (see serve.js).
 * ?partners=N (0-8, default 8); ?fresh=1 throws away what's there and builds it again.
 */
(function () {
  "use strict";
  const C = window.PupCore;
  const q = new URLSearchParams(location.search);
  const want = Math.max(0, Math.min(8, Number(q.get("partners") || 8)));
  const KEY = "pup_state_v2";
  if (localStorage.getItem(KEY) && q.get("fresh") !== "1" && localStorage.getItem("pup_dev_partners") === String(want)) return;
  localStorage.clear();
  localStorage.setItem("pup_dev_partners", String(want));

  const now = Date.now(), H = 3600000, M = 60000;
  const me = "d-me-nebula01";
  const PEOPLE = [
    // name, my role with them (organizer: I lead, participant: they lead, solo: both lead), their look
    ["Owner", "participant", { avatar: "👑", collar: "gold" }],
    ["Lavender", "solo", { avatar: "🦊", collar: "purple" }],
    ["Nox", "organizer", { avatar: "🐺", collar: "black", badge: "💜" }],
    ["Kit", "organizer", { avatar: "🐱", collar: "mint" }],
    ["Sir Reginald Longname-Smythe", "participant", { avatar: "🎩", collar: "blue" }],
    ["Bean", "solo", { avatar: "🐰", collar: "pink" }],
    ["Mochi", "organizer", { avatar: "🐶", collar: "red" }],
    ["Rex", "organizer", { avatar: "🦮", collar: "silver" }]
  ].slice(0, want);
  const MATCH = { organizer: "participant", participant: "organizer", solo: "solo" };

  const solo = C.createState({ now, deviceId: me });
  solo.profile.name = "Nebula";
  solo.profile.avatar = "🐶";
  C.touchMember(solo, now);
  const book = C.newBook(solo);
  const log = (what, res) => { if (res && res.ok === false) console.warn("seed:", what, JSON.stringify(res.errors || res.reason)); return res; };
  const local = (ms) => C.formatLocal(new Date(ms));

  PEOPLE.forEach(([name, myRole, look], i) => {
    const pid = `d-p${i}-${name.replace(/[^A-Za-z]/g, "").slice(0, 10).toLowerCase()}xx`;
    const st = C.addRel(book, pid, myRole, now - (i + 1) * 86400000);
    const theirRole = MATCH[myRole];
    st.partner = { deviceId: pid, name, role: theirRole, pairedAt: now - (i + 1) * 86400000 };
    st.members[pid] = { name, role: theirRole, avatar: look.avatar, collar: look.collar, frame: "auto", badge: look.badge || "", photo: "", paused: false, updatedAt: now };
    C.settleRoles(st, now);
    const r = C.roles(st);
    const lead = r.mode === "owner-pup" ? r.owner : null;
    const by = (id, at) => ({ now: at || now, by: id });
    const pupId = r.mode === "owner-pup" ? r.pup : me;
    const managerId = lead || (i % 2 ? pid : me);

    // Tasks: a few open, one with proof, one done.
    st.tasks = [];
    const titles = ["Morning stretch", "Tidy the desk", "Drink water", "Evening journal", "Read 20 pages", "Walk outside"];
    for (let k = 0; k < 3 + (i % 3); k++) {
      log("task", C.addTask(st, { title: `${titles[(k + i) % titles.length]}`, due: local(now + (k * 3 - 2) * H + i * 7 * M), points: 5 + k * 5, note: "", repeat: k === 0 ? { freq: "daily", interval: 1, days: [], until: "" } : "none", proof: k === 1 ? { photos: 1, voice: false } : null }, by(managerId, now - 5 * H)));
    }
    const open = st.tasks.filter((t) => !t.deleted);
    if (open[2]) log("complete", C.completeTask(st, open[2].id, by(pupId, now - H)));
    // Proof handed in, waiting to be checked.
    if (open[1] && r.mode !== "solo") log("proof", C.submitProof(st, open[1].id, { photos: ["ph-abcdefgh" + i], note: "Done!" }, by(pupId, now - 30 * M)));

    // Requests from the pup to the one who leads.
    // Core functions word things from this phone's side: what the partner "sends" is turned round to come to me.
    const toMe = (res) => { const x = res && (res.request || res.note || res.letter || res.consequence); if (x && x.by === pid) x.to = me; return res; };
    if (r.mode === "owner-pup") toMe(log("request", C.sendRequest(st, { kind: "permission", text: `May I stay up late tonight? (${name})` }, by(r.pup, now - (20 + i) * M))));
    // An agreement the other side still has to agree to.
    log("agreement", C.saveAgreement(st, null, { kind: "rule", title: `Check in every evening with ${name}`, details: "", reviewOn: "", points: 0 }, by(i % 2 ? me : pid, now - 2 * H)));
    if (i === 0) {
      const a = log("consequence-agreement", C.saveAgreement(st, null, { kind: "consequence", title: "Write 50 lines", details: "", reviewOn: "", points: 5 }, by(pid, now - 3 * H)));
      if (a && a.ok) { C.respondAgreement(st, a.agreement.id, true, by(me, now - 3 * H)); st.consequences.push({ id: C.newId("q"), at: now - H, by: pid, to: me, agreementId: a.agreement.id, title: a.agreement.title, details: "", points: 5, reason: "Forgot to check in", status: "pending", updatedAt: now - H, updatedBy: pid, deleted: false }); }
    }
    // Check-ins: some yellow, one red.
    const color = i === 2 ? "yellow" : i === 6 ? "red" : "green";
    log("checkin", C.addCheckin(st, { color, mood: 3, needs: color === "green" ? [] : ["reassurance"], note: color === "green" ? "" : "Rough day", private: false }, by(pid, now - (i + 1) * 40 * M)));
    log("mycheckin", C.addCheckin(st, { color: "green", mood: 4, needs: [], note: "", private: false }, by(me, now - 8 * M)));
    // A missed-tasks agreement with the one who checked in yellow (2.10.3: the yellow panel shows).
    if (i === 2) {
      const g = log("missed-agreement", C.saveAgreement(st, null, { kind: "missed", title: "Missed tasks", details: "", reviewOn: "", points: 5 }, by(me, now - 6 * H)));
      if (g && g.ok) { C.respondAgreement(st, g.agreement.id, true, by(pid, now - 6 * H)); C.processMissed(st, by(me, now)); }
    }
    // Notes and clicks.
    if (r.mode !== "owner-pup" || r.owner === pid) st.notes.push({ id: C.newId("n"), at: now - (i + 2) * 11 * M, by: pid, to: me, text: "", emoji: "🐾", points: 0, clicks: 2, updatedAt: now, updatedBy: pid, deleted: false });
    toMe(log("note", C.sendNote(st, { text: `Thinking of you — ${name}`, emoji: "💜" }, by(pid, now - (i + 1) * 23 * M))));
    // A letter ready to open.
    if (i % 3 === 0) {
      const l = toMe(log("letter", C.saveLetter(st, null, { title: "For later", body: "Proud of you.", opensAt: local(now + H), goalId: "" }, by(pid, now - 26 * H))));
      if (l && l.ok) l.letter.opensAt = local(now - H);
    }
    // A goal.
    if (r.mode === "owner-pup") log("goal", C.saveGoal(st, null, { title: `Learn the rituals (${name})`, emoji: "🎯", details: "", stages: [{ title: "First", points: 10 }, { title: "Second", points: 10 }] }, by(r.owner, now - 30 * H)));
    // Some points to spend.
    st.ledger.push({ id: C.newId("l"), type: "adjust", points: 20 + i * 15, at: now - 50 * H, by: lead || me, for: pupId, title: "Starting points" });
  });

  localStorage.setItem(KEY, book.order.length > 1 ? C.serializeBook(book) : C.serializeState(C.bookStates(book)[0]));
  console.log("seed: built", book.order.length, "pretend partners");
})();
