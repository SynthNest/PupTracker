/*
 * Pup Tracker look and motion (2.17): the backgrounds, accent colours, card styles and other choices from Profile → Look,
 * and the small animations (paw bursts, numbers that roll, ripples, the reward that unwraps). Everything here is about
 * this phone's screen only: nothing is synced, and nothing here changes what the app records.
 */
(function () {
  "use strict";

  const KEY = "pup_look";
  const BACKGROUNDS = [
    { id: "midnight", name: "Midnight", bg: "#17111f", card: "#2b2036", ink: "#f7efff" },
    { id: "ocean", name: "Deep ocean", bg: "#0e1520", card: "#1b293b", ink: "#eef5ff" },
    { id: "forest", name: "Forest", bg: "#0f1712", card: "#1b2a20", ink: "#eefaf1" },
    { id: "rose", name: "Rose", bg: "#1c0f15", card: "#311a25", ink: "#fff0f5" },
    { id: "black", name: "Pure black", bg: "#000000", card: "#120e17", ink: "#f7efff" },
    { id: "light", name: "Soft light", bg: "#f7f1fa", card: "#ffffff", ink: "#2a1d33", light: true }
  ];
  const ACCENTS = [
    { id: "berry", name: "Berry pink", hex: "#e6a4ef" }, { id: "lilac", name: "Lilac", hex: "#c9b5ff" },
    { id: "mint", name: "Mint", hex: "#a9e8c2" }, { id: "honey", name: "Honey", hex: "#f3d18a" },
    { id: "coral", name: "Coral", hex: "#f6a58e" }, { id: "sky", name: "Sky", hex: "#9fd0f5" },
    { id: "rose", name: "Rose", hex: "#f5a3c0" }, { id: "aqua", name: "Aqua", hex: "#7fdcd0" }
  ];
  const CARDS = ["soft", "glass", "flat", "outline"];
  const ROUNDS = { sharp: 0.45, normal: 1, round: 1.45 };
  const SIZES = [90, 100, 115, 130];
  const CELEBRATIONS = { paws: ["🐾"], hearts: ["💖", "💕", "💗"], stars: ["⭐", "🌟", "✨"], sparkles: ["✨", "💫", "✨"], off: [] };
  const ICONS = ["paw", "heart", "bone", "collar", "discreet"];
  const DEFAULT = { bg: "midnight", accent: "berry", hue: 300, cards: "soft", round: "normal", size: 100, celebrate: "paws", motion: "on", icon: "paw", partners: {} };
  const HEX_RE = /^#[0-9a-f]{6}$/i;

  function read() {
    try { const v = JSON.parse(localStorage.getItem(KEY) || "null"); return v && typeof v === "object" ? v : null; } catch (e) { return null; }
  }
  /** The saved look, every value checked; theme: the old accent choice (profile.theme) for a phone that never chose one. */
  function load(theme) {
    const v = read() || {};
    const out = { ...DEFAULT, partners: {} };
    if (BACKGROUNDS.some((b) => b.id === v.bg)) out.bg = v.bg;
    if (v.accent === "custom" || ACCENTS.some((a) => a.id === v.accent)) out.accent = v.accent;
    else if (ACCENTS.some((a) => a.id === theme)) out.accent = theme;
    if (Number.isInteger(v.hue) && v.hue >= 0 && v.hue < 360) out.hue = v.hue;
    if (CARDS.includes(v.cards)) out.cards = v.cards;
    if (v.round in ROUNDS) out.round = v.round;
    if (SIZES.includes(v.size)) out.size = v.size;
    if (v.celebrate in CELEBRATIONS) out.celebrate = v.celebrate;
    if (v.motion === "on" || v.motion === "off") out.motion = v.motion;
    if (ICONS.includes(v.icon)) out.icon = v.icon;
    if (v.partners && typeof v.partners === "object") for (const [id, c] of Object.entries(v.partners)) if (typeof id === "string" && id.length < 80 && HEX_RE.test(c)) out.partners[id] = c.toLowerCase();
    return out;
  }
  function save(look) { try { localStorage.setItem(KEY, JSON.stringify(look)); } catch (e) { /* full */ } }

  // ---------------------------------------------------------------- colours

  function rgb(hex) { const n = parseInt(hex.slice(1), 16); return [(n >> 16) & 255, (n >> 8) & 255, n & 255]; }
  function hexOf(r, g, b) { return "#" + [r, g, b].map((x) => Math.max(0, Math.min(255, Math.round(x))).toString(16).padStart(2, "0")).join(""); }
  function toHsl(hex) {
    let [r, g, b] = rgb(hex).map((x) => x / 255);
    const max = Math.max(r, g, b), min = Math.min(r, g, b), l = (max + min) / 2;
    let h = 0, s = 0;
    if (max !== min) {
      const d = max - min;
      s = l > 0.5 ? d / (2 - max - min) : d / (max + min);
      h = max === r ? (g - b) / d + (g < b ? 6 : 0) : max === g ? (b - r) / d + 2 : (r - g) / d + 4;
      h *= 60;
    }
    return [h, s * 100, l * 100];
  }
  function fromHsl(h, s, l) {
    s /= 100; l /= 100;
    const k = (n) => (n + h / 30) % 12, a = s * Math.min(l, 1 - l);
    const f = (n) => l - a * Math.max(-1, Math.min(k(n) - 3, Math.min(9 - k(n), 1)));
    return hexOf(f(0) * 255, f(8) * 255, f(4) * 255);
  }
  function luminance(hex) {
    const c = rgb(hex).map((x) => { x /= 255; return x <= 0.03928 ? x / 12.92 : Math.pow((x + 0.055) / 1.055, 2.4); });
    return 0.2126 * c[0] + 0.7152 * c[1] + 0.0722 * c[2];
  }
  function contrast(a, b) { const x = luminance(a), y = luminance(b); return (Math.max(x, y) + 0.05) / (Math.min(x, y) + 0.05); }

  function accentHex(look) {
    if (look.accent === "custom") return fromHsl(look.hue, 72, 78);
    return (ACCENTS.find((a) => a.id === look.accent) || ACCENTS[0]).hex;
  }
  /** Everything an accent colour needs: a deeper second shade, text on it, and a version readable on the background. */
  function accentSet(hex, bg) {
    const [h, s, l] = toHsl(hex);
    const accent2 = fromHsl(h, Math.min(100, s * 0.9), Math.max(20, l - 13));
    const ink = contrast(hex, "#1a1020") >= 6 ? fromHsl(h, 40, 12) : "#ffffff";
    let text = hex, tl = l;
    // On a light background the accent becomes darker until it can be read (4.5:1); on a dark one, lighter.
    const light = luminance(bg) > 0.5;
    for (let i = 0; i < 40 && contrast(text, bg) < 4.5; i++) { tl += light ? -2 : 2; text = fromHsl(h, Math.min(100, s), Math.max(5, Math.min(95, tl))); }
    const [r, g, b] = rgb(hex);
    return { accent: hex, accent2, ink, text, wash: `rgba(${r},${g},${b},${light ? 0.18 : 0.14})` };
  }

  // ---------------------------------------------------------------- applying

  let current = { ...DEFAULT };
  function reducedMotion() {
    try { return window.matchMedia && window.matchMedia("(prefers-reduced-motion: reduce)").matches; } catch (e) { return false; }
  }
  function motionOn() { return current.motion !== "off" && !reducedMotion(); }

  /** Put a look on the screen (and tell Android the bar colours and text size). native: callNative, or nothing. */
  function apply(look, native) {
    current = look;
    const body = document.body, bg = BACKGROUNDS.find((b) => b.id === look.bg) || BACKGROUNDS[0];
    body.dataset.bg = bg.id;
    body.dataset.cards = look.cards;
    body.dataset.motion = look.motion;
    const a = accentSet(accentHex(look), bg.bg);
    const st = body.style;
    st.setProperty("--accent", a.accent); st.setProperty("--accent2", a.accent2); st.setProperty("--accent-ink", a.ink);
    st.setProperty("--accent-text", a.text); st.setProperty("--accent-wash", a.wash);
    st.setProperty("--round", String(ROUNDS[look.round] || 1));
    const meta = document.querySelector('meta[name="theme-color"]');
    if (meta) meta.setAttribute("content", bg.bg);
    if (native) native("setLook", JSON.stringify({ bg: bg.bg, light: !!bg.light, size: look.size }));
  }

  // ---------------------------------------------------------------- motion

  function layer() {
    let l = document.getElementById("fx-layer");
    if (!l) { l = document.createElement("div"); l.id = "fx-layer"; l.setAttribute("aria-hidden", "true"); document.body.appendChild(l); }
    return l;
  }
  /** A burst of little paws (or hearts, stars…) from a point on the screen. big: more of them, further. */
  function burst(x, y, big) {
    const set = CELEBRATIONS[current.celebrate] || [];
    if (!set.length || !motionOn()) return;
    const l = layer(), n = big ? 16 : 9;
    for (let i = 0; i < n; i++) {
      const s = document.createElement("span");
      s.className = "fx-bit";
      s.textContent = set[i % set.length];
      const ang = (Math.PI * 2 * i) / n + (Math.random() - 0.5) * 0.6, dist = (big ? 110 : 60) + Math.random() * (big ? 70 : 30);
      s.style.left = x + "px"; s.style.top = y + "px";
      s.style.setProperty("--dx", Math.cos(ang) * dist + "px");
      s.style.setProperty("--dy", Math.sin(ang) * dist - (big ? 30 : 16) + "px");
      s.style.setProperty("--rot", (Math.random() * 120 - 60) + "deg");
      s.style.fontSize = (big ? 18 : 14) + Math.random() * 8 + "px";
      s.style.animationDelay = Math.random() * 60 + "ms";
      l.appendChild(s);
      setTimeout(() => s.remove(), 1100);
    }
  }
  function burstFrom(el, big) {
    if (!el || !el.getBoundingClientRect) return;
    const r = el.getBoundingClientRect();
    burst(r.left + r.width / 2, r.top + r.height / 2, big);
  }
  /** A ring that spreads from where a button was pressed. */
  function ripple(el, x, y, big) {
    if (!el || !motionOn()) return;
    const r = el.getBoundingClientRect(), d = Math.max(r.width, r.height) * (big ? 2.6 : 2.2);
    const s = document.createElement("span");
    s.className = "fx-ripple" + (big ? " big" : "");
    s.style.width = s.style.height = d + "px";
    s.style.left = ((x === undefined ? r.width / 2 : x - r.left) - d / 2) + "px";
    s.style.top = ((y === undefined ? r.height / 2 : y - r.top) - d / 2) + "px";
    el.appendChild(s);
    setTimeout(() => s.remove(), 650);
  }

  const shown = new Map(); // element id → { text: what the app last put there, frame: what this last wrote, raf }
  /** A number that changed rolls up (or down) to its new value: the element keeps its text, only the number moves. */
  function roll(el) {
    if (!el || !el.id) return;
    const text = el.textContent, was = shown.get(el.id);
    if (was && was.raf && text === was.frame) return; // nobody changed it since the last frame: still rolling
    const m = /-?\d+/.exec(text);
    const rec = { text, frame: text, raf: 0 };
    shown.set(el.id, rec);
    if (was) cancelAnimationFrame(was.raf);
    if (!m || !was || was.text === text || !motionOn()) return;
    // From the number on screen now (mid-roll, or the last value), to the new one.
    const from = Number((/-?\d+/.exec(was.raf ? was.frame : was.text) || [])[0]), to = Number(m[0]);
    if (!Number.isFinite(from) || from === to || Math.abs(to - from) > 100000) return;
    const pre = text.slice(0, m.index), post = text.slice(m.index + m[0].length), t0 = performance.now(), dur = Math.min(900, 350 + Math.abs(to - from) * 12);
    el.classList.remove("fx-bump"); void el.offsetWidth; el.classList.add("fx-bump");
    const step = (t) => {
      const k = Math.max(0, Math.min(1, (t - t0) / dur)), e = 1 - Math.pow(1 - k, 3);
      rec.frame = k < 1 ? pre + Math.round(from + (to - from) * e) + post : text;
      el.textContent = rec.frame;
      rec.raf = k < 1 ? requestAnimationFrame(step) : 0;
    };
    rec.frame = pre + from + post; el.textContent = rec.frame;
    rec.raf = requestAnimationFrame(step);
  }

  /** The reward just used: it pops up in the middle, wobbles, and sparkles. A tap (or 1.8 s) closes it. */
  function unwrap(emoji, title) {
    if (!motionOn()) return;
    const o = document.createElement("div");
    o.className = "fx-unwrap";
    o.setAttribute("aria-hidden", "true");
    const e = document.createElement("div"); e.className = "fx-unwrap-emoji"; e.textContent = emoji || "🎁";
    const t = document.createElement("div"); t.className = "fx-unwrap-title"; t.textContent = title || "";
    o.appendChild(e); o.appendChild(t);
    document.body.appendChild(o);
    setTimeout(() => burstFrom(e, true), 260);
    const close = () => { o.classList.add("out"); setTimeout(() => o.remove(), 300); };
    o.addEventListener("click", close);
    setTimeout(close, 1800);
  }

  const TAB_ORDER = ["tasks", "rewards", "connect", "agreements", "history", "tracker", "profile", "settings"];
  /** A section slides in from the side of the tab that was tapped, and its cards rise in one after another. */
  function enterView(view, from, to) {
    if (!view || !motionOn() || from === to) return;
    const dir = TAB_ORDER.indexOf(to) >= TAB_ORDER.indexOf(from) ? "r" : "l";
    view.classList.remove("fx-enter-r", "fx-enter-l");
    void view.offsetWidth;
    view.classList.add("fx-enter-" + dir);
    setTimeout(() => view.classList.remove("fx-enter-" + dir), 650);
  }

  /** How long to wait before a ticked task moves away (it slides out first). */
  function leaveTime() { return motionOn() ? 360 : 0; }

  window.PupLook = {
    BACKGROUNDS, ACCENTS, CARDS, ROUNDS, SIZES, CELEBRATIONS, ICONS, DEFAULT,
    load, save, apply, accentHex, accentSet, contrast, fromHsl, motionOn, burst, burstFrom, ripple, roll, unwrap, enterView, leaveTime,
    get current() { return current; }
  };

  // Paint the saved look before the app draws anything, so the screen doesn't flash the default colours.
  try { if (document.body) apply(load("")); } catch (e) { /* the app applies it again */ }
})();
