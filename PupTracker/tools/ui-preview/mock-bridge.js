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
    syncNow: log("syncNow"), startSync: log("startSync"), requestNotifications: log("requestNotifications")
  };
})();
