/* Dev only: a pretend AndroidBridge, so the page behaves as in the app (paired partners, relay connected). */
(function () {
  "use strict";
  const calls = [];
  window.__bridgeCalls = calls;
  function book() { try { return JSON.parse(localStorage.getItem("pup_state_v2") || "{}"); } catch (e) { return {}; } }
  function peers() {
    const b = book();
    const order = Array.isArray(b.order) ? b.order : (b.partner ? [b.partner.deviceId] : []);
    return order.map((id, i) => ({
      deviceId: id, name: (b.rels && b.rels[id] && b.rels[id].partner && b.rels[id].partner.name) || id,
      pairedAt: Date.now() - 86400000 * (i + 1), lastSync: Date.now() - 60000 * (i * 7 + 1),
      remote: { line: i % 4 === 3 ? "mailbox" : "online", lastRoute: "line" }
    }));
  }
  const log = (name) => function () { calls.push([name].concat(Array.from(arguments))); return undefined; };
  /**
   * A pretend walk (2.22.0): walkStart walks the route by itself. window.__walk = { path: [[x, y] m…] or null (the route),
   * speed m/s, noise m, compass: degrees added to the real direction, or null for a phone without one, acc: 0-3,
   * power: what walkPower answers (2.23.2) }.
   */
  function walkBridge() {
    const W = window.__walk = { path: null, speed: 4, noise: 2, compass: 0, acc: 3, hold: null };
    const M = 111195, LAT = 46.5, LNG = 8, ML = M * Math.cos(LAT * Math.PI / 180);
    let cfg = null, fixes = [], timer = 0, gone = 0, dir = 0;
    const at = (way, d) => {
      for (let i = 1; i < way.length; i++) {
        const [ax, ay] = way[i - 1], [bx, by] = way[i], l = Math.hypot(bx - ax, by - ay);
        if (d <= l || i === way.length - 1) { const f = Math.min(1, d / l); return [ax + f * (bx - ax), ay + f * (by - ay), (Math.atan2(bx - ax, by - ay) * 180 / Math.PI + 360) % 360]; }
        d -= l;
      }
    };
    const way = () => W.path || (cfg.route ? cfg.route.map((p) => [(p[1] / 1e5 - LNG) * ML, (p[0] / 1e5 - LAT) * M]) : [[0, 0], [0, 150], [80, 150], [80, 300]]);
    const step = () => {
      const [x, y, a] = at(way(), gone); dir = a;
      fixes.push({ lat: LAT + (y + (Math.random() - 0.5) * 2 * W.noise) / M, lng: LNG + (x + (Math.random() - 0.5) * 2 * W.noise) / ML, acc: 6, at: Date.now(), steps: Math.round(gone / 0.7) });
      gone += W.speed * 2;
    };
    return {
      stepStatus: () => "ok", keepScreenOn: log("keepScreenOn"), walkStop: () => { clearInterval(timer); if (cfg) cfg.running = false; }, walkClear: () => { cfg = null; fixes = []; },
      walkStart: (json) => { cfg = { ...JSON.parse(json), running: true, startedAt: Date.now() }; calls.push(["walkStart", json]); fixes = []; gone = W.from || 0; clearInterval(timer); step(); timer = setInterval(step, 2000); return "ok"; },
      walkState: () => JSON.stringify({ ...(cfg ? { ...cfg, route: undefined, count: fixes.length } : {}), gps: true, permission: true }),
      walkPower: () => JSON.stringify(W.power || { battery: "free", saver: false, saverGps: false }), openBatterySettings: log("openBatterySettings"), openPowerSaving: log("openPowerSaving"),
      walkFixes: (n) => JSON.stringify(fixes.slice(n)),
      heading: () => JSON.stringify(W.compass === null ? { none: true } : { deg: W.hold === null ? (dir + W.compass + 360) % 360 : W.hold, acc: W.acc }),
      openGpx: log("openGpx"),
      gpxAccess: () => W.files || "ask",
      askGpxAccess: () => setTimeout(() => { W.files = W.refuse ? "ask" : "ok"; window.PupApp.onNative("gpxAccess", { ok: !W.refuse }); }, 300),
      scanGpxFiles: () => setTimeout(() => window.PupApp.onNative("gpxFiles", { files: Array.from({ length: W.many === undefined ? 14 : W.many }, (_, i) => ({ id: `1-${i}`, name: i === 2 ? "a-very-long-file-name-exported-from-a-walking-app-2026-12-01T10-22-33.gpx" : `route-${i}.gpx`, title: i % 3 === 2 ? "" : ["River loop", "Hill <walk> & back"][i % 2], folder: ["Download", "Documents/Walks", ""][i % 3], size: 1000, at: Date.now() - i * 86400000 * 9 })) }), 600),
      readGpxFile: (id) => { const n = Number(id.split("-")[1]); if (n === 1) return "<gpx></gpx>"; let s = "<gpx><trk><trkseg>"; for (let a = 0; a <= 300; a += 6) { const r = 200 + 60 * Math.sin(a / 20 + n); s += `<trkpt lat="${LAT + r * Math.sin(a / 57.3) / M}" lon="${LNG + r * 1.4 * Math.cos(a / 57.3) / ML}"></trkpt>`; } return s + "</trkseg></trk></gpx>"; }, openDirections: log("openDirections")
    };
  }
  window.AndroidBridge = {
    isHeadless: () => false,
    getSyncStatus: () => JSON.stringify({
      paired: peers().length > 0, peers: peers(), addresses: ["192.168.1.5"], maxPeers: 8,
      remote: { on: true, relays: ["relay.example.net:48400"], lines: [{ relay: "relay.example.net:48400", connected: true }], exactAlarms: true }
    }),
    getInfo: () => JSON.stringify({ version: "dev", release: "14", notifications: "granted", exactAlarms: "granted" }),
    takeInbox: () => "[]",
    takeSharedText: () => "",
    clipInvite: () => "",
    mediaUrl: () => "",
    missingMedia: () => "[]",
    setLive: log("setLive"), setSnapshot: log("setSnapshot"), setReminders: log("setReminders"), setWidgets: log("setWidgets"),
    ...walkBridge(),
    syncNow: log("syncNow"), startSync: log("startSync"), requestNotifications: log("requestNotifications")
  };
})();
