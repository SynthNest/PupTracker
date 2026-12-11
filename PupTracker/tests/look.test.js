// Look (2.17): every accent stays readable on every background, and a saved look is checked before use.
const test = require("node:test");
const assert = require("node:assert/strict");

global.window = {};
global.document = { body: null, querySelector: () => null };
const store = {};
global.localStorage = { getItem: (k) => (k in store ? store[k] : null), setItem: (k, v) => { store[k] = String(v); } };
require("../app/src/main/assets/js/look.js");
const L = window.PupLook;

test("2.17: accent text is readable (4.5:1) on every background, for every preset and any own colour", () => {
  const hexes = L.ACCENTS.map((a) => a.hex).concat([0, 40, 90, 150, 200, 260, 330].map((h) => L.fromHsl(h, 72, 78)));
  for (const b of L.BACKGROUNDS) for (const hex of hexes) {
    const a = L.accentSet(hex, b.bg);
    assert.ok(L.contrast(a.text, b.bg) >= 4.5, `${hex} on ${b.id}: ${L.contrast(a.text, b.bg).toFixed(2)}`);
    assert.ok(L.contrast(a.ink, a.accent) >= 4.5, `text on ${hex} buttons`);
  }
});

test("2.17: a saved look is checked; anything odd falls back to the original look", () => {
  store.pup_look = JSON.stringify({ bg: "neon", accent: "<script>", hue: 999, cards: "glass", round: "round", size: 115, celebrate: "hearts", motion: "off", icon: "x", partners: { "d-a": "#abcdef", "d-b": "red" } });
  const l = L.load("mint");
  assert.equal(l.bg, "midnight");
  assert.equal(l.accent, "mint", "the old accent choice is kept");
  assert.equal(l.hue, 300);
  assert.deepEqual([l.cards, l.round, l.size, l.celebrate, l.motion, l.icon], ["glass", "round", 115, "hearts", "off", "paw"]);
  assert.deepEqual(l.partners, { "d-a": "#abcdef" });
  store.pup_look = "not json";
  assert.equal(L.load("").bg, "midnight");
});
