/*
 * The walking view (2.22.0): the route drawn as a path on the ground that runs out ahead of the walker, like the tilted
 * view of a car's navigation. It moves as they walk and turns as they turn. Drawing only: what it shows (where they are,
 * which way they face, the route, its bends) comes from core.js; nothing is fetched, so there are no map pictures.
 */
(function () {
  "use strict";

  const PITCH = 0.43, SIN = Math.sin(PITCH), COS = Math.cos(PITCH), NEAR = 4;
  const RAD = Math.PI / 180;
  // How far up and back the eye is (m): close while on the route, further off it or with only a trail to see.
  const CAMERAS = { route: [17, 19], record: [44, 68], off: [17, 27] };

  /** The colours of the chosen look, as canvas can use them. */
  function palette() {
    const s = getComputedStyle(document.body), v = (n, d) => (s.getPropertyValue(n) || "").trim() || d, light = document.body.dataset.bg === "light";
    return { glow: v("--glow", "#34213f"), ground: v("--sunk", "#1c1424"), far: v("--soft", "#3a2a48"), sky: v("--panel2", "#30213d"), horizon: v("--soft-hi", "#4a2f55"),
      grid: v("--field-line", "#86709a"), path: v("--accent", "#e6a4ef"), arrow: v("--accent2", "#c987df"), ink: v("--accent-ink", "#28172f"), done: light ? v("--green-line", "#8cc9a3") : v("--mint", "#a9e8c2"),
      off: v("--walk-off", "#ff8290"), gold: v("--gold", "#f3d18a"), bg: v("--bg", "#17111f"), panel: v("--panel", "#251b30"), text: v("--ink", "#f7efff"), muted: v("--muted", "#c4b4d1"), light };
  }

  /** The same colour, see-through (alpha: two hex digits). */
  const clear = (colour, alpha) => (/^#[0-9a-f]{6}$/i.test(colour) ? colour + alpha : "rgba(255,255,255,0)");

  /**
   * One walking view on a canvas. scene (set with `set`): { line: C.routeLine or null, s: metres along it, spot: [x, y] m,
   * track: [{ p, off }], off: whether they're off the route, target: [x, y] the way back, start: [x, y], far: m to the route }.
   * heading(dt): asked each frame for the direction in degrees.
   */
  function create(canvas, heading) {
    const g = canvas.getContext("2d");
    let scene = null, colours = palette(), timer = 0, running = false, last = 0, drawn = "";
    let pos = null, deg = NaN, eye = CAMERAS.route.slice(), nearRuns = null, nearAt = null, trail = null;

    function set(next) {
      const fresh = !scene || scene.line !== next.line;
      scene = next;
      colours = palette();
      trail = cleanTrail(scene);
      if (fresh || !pos) { nearRuns = null; }
      // A jump (the first fix, or GPS coming back far away) isn't walked through.
      if (!pos || Math.hypot(scene.spot[0] - pos[0], scene.spot[1] - pos[1]) > 80) pos = scene.spot.slice();
      if (fresh) eye = wanted().slice();
      drawn = "";
    }

    function wanted() {
      if (!scene.line) return CAMERAS.record;
      if (!scene.off) return CAMERAS.route;
      const k = Math.max(1.8, Math.min(6, (scene.far || 30) / 13)); // far enough back to see the route to the side
      return [CAMERAS.off[0] * k, CAMERAS.off[1] * k];
    }

    /** The walked path without the little zigzags of standing still, as runs of on / off the route. */
    function cleanTrail(sc) {
      const runs = [];
      let run = null, prev = null;
      for (const t of sc.track || []) {
        if (prev && Math.hypot(t.p[0] - prev[0], t.p[1] - prev[1]) < 4) continue;
        if (!run || run.off !== t.off) { run = { off: t.off, pts: prev ? [prev] : [] }; runs.push(run); }
        run.pts.push(t.p); prev = t.p;
      }
      for (const r of runs) r.pts = r.pts.map((p, i, a) => (i === 0 || i === a.length - 1 ? p : [(a[i - 1][0] + 2 * p[0] + a[i + 1][0]) / 4, (a[i - 1][1] + 2 * p[1] + a[i + 1][1]) / 4]));
      return runs;
    }

    function frame(now) {
      if (!running) return;
      timer = requestAnimationFrame(frame);
      if (now - last < 30) return; // about 30 a second is smooth enough and easier on the battery
      const dt = last ? Math.min(0.5, (now - last) / 1000) : 0.03;
      last = now;
      const h = heading(dt);
      if (Number.isFinite(h)) deg = h;
      if (!scene || !pos) return;
      const f = 1 - Math.exp(-dt / 0.9), z = 1 - Math.exp(-dt / 0.6), w = wanted();
      pos[0] += (scene.spot[0] - pos[0]) * f; pos[1] += (scene.spot[1] - pos[1]) * f;
      eye[0] += (w[0] - eye[0]) * z; eye[1] += (w[1] - eye[1]) * z;
      draw();
    }

    function draw() {
      const W = canvas.clientWidth, H = canvas.clientHeight;
      if (!W || !H) return;
      const dpr = Math.min(2, window.devicePixelRatio || 1), d = Number.isFinite(deg) ? deg : 0;
      // Nothing moved by as much as anyone could see: leave the picture as it is.
      const key = `${W}x${H} ${dpr} ${d.toFixed(1)} ${pos[0].toFixed(1)} ${pos[1].toFixed(1)} ${eye[0].toFixed(1)}`;
      if (key === drawn) return;
      drawn = key;
      if (canvas.width !== Math.round(W * dpr) || canvas.height !== Math.round(H * dpr)) { canvas.width = Math.round(W * dpr); canvas.height = Math.round(H * dpr); }
      g.setTransform(dpr, 0, 0, dpr, 0, 0);
      paint(W, H, d);
    }

    function paint(W, H, d) {
      const c = colours, sh = Math.sin(d * RAD), ch = Math.cos(d * RAD), up = eye[0], back = eye[1];
      const F = H * 0.86, cx = W / 2, cy = H * 0.534, hor = cy - F * SIN / COS;
      const depth0 = back * COS + up * SIN;                                  // from the eye to the walker
      const size = Math.pow(depth0 / (CAMERAS.route[1] * COS + CAMERAS.route[0] * SIN), 0.55); // things don't shrink as fast as they go
      const rel = (p) => { const x = p[0] - pos[0], y = p[1] - pos[1]; return [x * ch - y * sh, x * sh + y * ch]; };
      const cam = (r, f, z) => [r, (f + back) * COS + (up - (z || 0)) * SIN, (f + back) * SIN - (up - (z || 0)) * COS];
      const scr = (v) => [cx + F * v[0] / v[1], cy - F * v[2] / v[1]];
      const ground = (p) => { const q = rel(p); return cam(q[0], q[1]); };
      const reach = 260 * Math.max(1, depth0 / 60);

      g.globalAlpha = 1;
      let grad = g.createLinearGradient(0, 0, 0, hor);
      grad.addColorStop(0, c.sky); grad.addColorStop(1, c.horizon);
      g.fillStyle = grad; g.fillRect(0, 0, W, hor + 1);
      g.fillStyle = c.ground; g.fillRect(0, hor, W, H - hor);

      // The ground: a grid that stays where it is while they move, so moving and turning can be seen.
      const gap = depth0 > 130 ? 48 : depth0 > 55 ? 24 : 12, n = Math.ceil(reach / gap), gx = Math.round(pos[0] / gap), gy = Math.round(pos[1] / gap);
      const line = (a, b) => {
        let A = ground(a), B = ground(b);
        if (A[1] < NEAR && B[1] < NEAR) return;
        const cut = (u, v) => { const t = (NEAR - u[1]) / (v[1] - u[1]); return u.map((x, i) => x + (v[i] - x) * t); };
        if (A[1] < NEAR) A = cut(A, B); else if (B[1] < NEAR) B = cut(B, A);
        const s = scr(A), e = scr(B);
        g.moveTo(s[0], s[1]); g.lineTo(e[0], e[1]);
      };
      g.strokeStyle = c.grid; g.lineWidth = 1; g.globalAlpha = c.light ? 0.55 : 0.5;
      g.beginPath();
      for (let i = -n; i <= n; i++) {
        line([(gx + i) * gap, (gy - n) * gap], [(gx + i) * gap, (gy + n) * gap]);
        line([(gx - n) * gap, (gy + i) * gap], [(gx + n) * gap, (gy + i) * gap]);
      }
      g.stroke();
      g.globalAlpha = 1;
      // It fades into the distance.
      const mist = hor + (H - hor) * 0.34;
      grad = g.createLinearGradient(0, hor, 0, mist);
      grad.addColorStop(0, c.far); grad.addColorStop(0.28, clear(c.far, "cc")); grad.addColorStop(1, clear(c.far, "00"));
      g.fillStyle = grad; g.fillRect(0, hor, W, mist - hor);

      /** A ribbon lying on the ground along pts. */
      const ribbon = (pts, width, colour, alpha) => {
        const hw = width * size / 2;
        let left = [], right = [];
        const flush = () => {
          if (left.length > 1) {
            g.beginPath();
            left.forEach((p, i) => (i ? g.lineTo(p[0], p[1]) : g.moveTo(p[0], p[1])));
            for (let i = right.length - 1; i >= 0; i--) g.lineTo(right[i][0], right[i][1]);
            g.closePath(); g.fill();
          }
          left = []; right = [];
        };
        g.fillStyle = colour; g.globalAlpha = alpha;
        for (let i = 0; i < pts.length; i++) {
          const a = pts[Math.max(0, i - 1)], b = pts[Math.min(pts.length - 1, i + 1)], l = Math.hypot(b[0] - a[0], b[1] - a[1]) || 1;
          const nx = -(b[1] - a[1]) / l * hw, ny = (b[0] - a[0]) / l * hw;
          const L = ground([pts[i][0] + nx, pts[i][1] + ny]), R = ground([pts[i][0] - nx, pts[i][1] - ny]);
          if (L[1] < NEAR || R[1] < NEAR) { flush(); continue; }
          const p = scr(L), q = scr(R);
          // Never thinner than a hair, so the far end of the path can still be seen.
          if (Math.hypot(p[0] - q[0], p[1] - q[1]) < 1.4) { p[1] -= 0.7; q[1] += 0.7; }
          left.push(p); right.push(q);
        }
        flush();
        g.globalAlpha = 1;
      };

      if (scene.line) {
        const ln = scene.line, cut = Math.max(0, Math.min(ln.xy.length - 1, along(ln)));
        const ahead = Math.min(ln.xy.length - 1, cut + Math.ceil(220 / ln.step));
        for (const [a, b] of runsNear(ln, reach)) ribbon(ln.xy.slice(a, b + 1), 7.6, c.bg, 0.55);
        // What's far along the route first, then what was walked, then the next stretch on top of both (routes cross).
        for (const [a, b] of runsNear(ln, reach)) if (b > ahead) ribbon(ln.xy.slice(Math.max(a, ahead), b + 1), 5.2, c.path, scene.off ? 0.6 : 0.75);
        for (const [a, b] of runsNear(ln, reach)) if (a < cut) ribbon(ln.xy.slice(a, Math.min(b, cut) + 1), 4.8, c.done, scene.off ? 0.7 : 1);
        if (ahead > cut) ribbon(ln.xy.slice(cut, ahead + 1), 5.2, c.path, scene.off ? 0.75 : 1);
        chevrons(ln, cut, ahead);
      }
      for (const r of trail || []) if (!scene.line || r.off) ribbon(r === trail[trail.length - 1] ? r.pts.concat([pos.slice()]) : r.pts, scene.line ? 3.4 : 5, r.off ? c.off : c.done, 1);
      if (scene.start) disc(scene.start, 3.6, c.done);
      if (scene.line) flag(scene.line.xy[scene.line.xy.length - 1]);
      if (scene.off && scene.target) {
        const t = scene.target, len = Math.hypot(t[0] - pos[0], t[1] - pos[1]), dash = 3 * size;
        for (let m = 6 * size; m + dash < len && m < 600; m += dash * 2) {
          const at = (k) => [pos[0] + (t[0] - pos[0]) * k / len, pos[1] + (t[1] - pos[1]) * k / len];
          ribbon([at(m), at(m + dash)], 1.7, c.gold, 1);
        }
      }
      walker();
      compass();

      /** Little arrows on the path ahead, showing which way it goes. */
      function chevrons(ln, from, to) {
        const every = Math.round(12 * Math.max(1, size) / ln.step);
        g.fillStyle = c.ink;
        for (let i = Math.ceil((from + 3) / every) * every; i < to - 1; i += every) {
          const p = ln.xy[i], q = ln.xy[i + 1], l = Math.hypot(q[0] - p[0], q[1] - p[1]) || 1, fx = (q[0] - p[0]) / l, fy = (q[1] - p[1]) / l;
          const v = [[-1.7, -1.2], [0, 0.8], [1.7, -1.2], [1.7, -0.1], [0, 1.9], [-1.7, -0.1]].map(([r, f]) => ground([p[0] + (r * fy + f * fx) * size, p[1] + (-r * fx + f * fy) * size]));
          if (v[0][1] < NEAR || v[0][1] > depth0 + 170 * size) continue;
          g.globalAlpha = 0.75 * Math.max(0.15, 1 - (v[0][1] - depth0) / (170 * size));
          shape(v.map(scr));
        }
        g.globalAlpha = 1;
      }

      function shape(pts) { g.beginPath(); pts.forEach((p, i) => (i ? g.lineTo(p[0], p[1]) : g.moveTo(p[0], p[1]))); g.closePath(); g.fill(); }

      function disc(p, r, colour) {
        const v = ground(p);
        if (v[1] < NEAR) return;
        const s = scr(v), k = F * r * size / v[1];
        g.beginPath(); g.ellipse(s[0], s[1], k, k * 0.55, 0, 0, Math.PI * 2);
        g.fillStyle = colour; g.fill(); g.strokeStyle = c.bg; g.lineWidth = 2; g.stroke();
      }

      function flag(p) {
        const q = rel(p), b0 = cam(q[0], q[1]);
        if (b0[1] < NEAR) return;
        const b = scr(b0), t = scr(cam(q[0], q[1], 11 * size)), tall = Math.max(16, b[1] - t[1]), top = b[1] - tall, u = tall * 0.11;
        g.strokeStyle = c.text; g.lineWidth = Math.max(1.5, tall * 0.05);
        g.beginPath(); g.moveTo(b[0], b[1]); g.lineTo(b[0], top); g.stroke();
        for (let i = 0; i < 5; i++) for (let j = 0; j < 4; j++) { g.fillStyle = (i + j) % 2 ? "#17111f" : "#ffffff"; g.fillRect(b[0] + i * u, top + j * u, u + 0.4, u + 0.4); }
      }

      /** The walker: an arrow hovering over the ground, always pointing up the screen. */
      function walker() {
        const at = scr(cam(0, 0)), k = F / depth0 * size;
        g.save(); g.translate(at[0], at[1]); g.scale(1, 0.62);
        const glow = g.createRadialGradient(0, 0, 2, 0, 0, k * 6);
        glow.addColorStop(0, c.path); glow.addColorStop(1, clear(c.path, "00"));
        g.globalAlpha = 0.45; g.fillStyle = glow; g.beginPath(); g.arc(0, 0, k * 6, 0, Math.PI * 2); g.fill();
        g.restore();
        g.globalAlpha = 1;
        const arrow = (z) => [[0, 4.3], [3, -2.8], [0, -1.2], [-3, -2.8]].map(([r, f]) => scr(cam(r * size, f * size, z * size)));
        g.lineJoin = "round";
        g.globalAlpha = 0.5; g.fillStyle = "#000"; shape(arrow(0));
        g.globalAlpha = 1; g.fillStyle = c.ink; shape(arrow(0.8));
        g.fillStyle = c.arrow; g.strokeStyle = "#ffffff"; g.lineWidth = 5; shape(arrow(1.6)); g.stroke(); g.fill();
      }

      function compass() {
        g.save(); g.translate(W - 32, 34);
        g.globalAlpha = 0.93; g.fillStyle = c.panel; g.strokeStyle = c.grid; g.lineWidth = 1;
        g.beginPath(); g.arc(0, 0, 21, 0, Math.PI * 2); g.fill(); g.stroke();
        g.globalAlpha = 1; g.rotate(-d * RAD);
        g.fillStyle = c.off; shape([[0, -10], [4, 1], [-4, 1]]);
        g.fillStyle = c.muted; shape([[0, 12], [4, 1], [-4, 1]]);
        g.fillStyle = c.text; g.font = "800 9px system-ui, sans-serif"; g.textAlign = "center"; g.fillText("N", 0, -12);
        g.restore();
      }
    }

    /** The line's point next to the walker: where green ends and the path ahead begins. */
    function along(ln) {
      const mid = Math.round((scene.s || 0) / ln.step);
      if (scene.off) return mid;
      let best = mid, d = Infinity;
      for (let i = Math.max(0, mid - 14); i <= Math.min(ln.xy.length - 1, mid + 4); i++) {
        const e = Math.hypot(ln.xy[i][0] - pos[0], ln.xy[i][1] - pos[1]);
        if (e < d) { d = e; best = i; }
      }
      return best;
    }

    /** The parts of a long route near enough to see: [[first, last]…], worked out again every 25 m. */
    function runsNear(ln, reach) {
      if (nearRuns && nearAt && nearAt[2] >= reach && Math.hypot(nearAt[0] - pos[0], nearAt[1] - pos[1]) < 25) return nearRuns;
      const far = reach * 1.2 + 30, out = [];
      let a = -1;
      for (let i = 0; i < ln.xy.length; i++) {
        const inside = Math.abs(ln.xy[i][0] - pos[0]) < far && Math.abs(ln.xy[i][1] - pos[1]) < far;
        if (inside && a < 0) a = i;
        if (!inside && a >= 0) { out.push([a, i]); a = -1; }
      }
      if (a >= 0) out.push([a, ln.xy.length - 1]);
      nearRuns = out; nearAt = [pos[0], pos[1], reach * 1.1];
      return out;
    }

    return {
      set,
      start() { if (running) return; running = true; last = 0; drawn = ""; timer = requestAnimationFrame(frame); },
      stop() { running = false; cancelAnimationFrame(timer); },
      forget() { scene = null; pos = null; deg = NaN; nearRuns = null; },
      get heading() { return deg; },
      get running() { return running; }
    };
  }

  /** A little arrow for a sign: a bend (bend = true: up, then out at deg) or a direction (deg from straight ahead). */
  function arrowSvg(deg, bend) {
    const r = deg * RAD, head = (x, y, a) => {
      const p = (da, l) => `${(x - Math.sin(a + da) * l).toFixed(1)} ${(y + Math.cos(a + da) * l).toFixed(1)}`;
      return `M${p(0.65, 6)}L${x.toFixed(1)} ${y.toFixed(1)}L${p(-0.65, 6)}`;
    };
    let d;
    if (!bend) { const x = 12 + Math.sin(r) * 9, y = 12 - Math.cos(r) * 9; d = `M${(12 - Math.sin(r) * 9).toFixed(1)} ${(12 + Math.cos(r) * 9).toFixed(1)}L${x.toFixed(1)} ${y.toFixed(1)}` + head(x, y, r); }
    else if (Math.abs(deg) > 155) { const s = deg < 0 ? -1 : 1, x = 12 + 5 * s; d = `M${12 - 5 * s} 21V9a5 5 0 0 ${deg < 0 ? 0 : 1} ${10 * s} 0V17` + head(x, 17, Math.PI); }
    else { const bx = deg < 0 ? 15 : 9, sharp = Math.abs(deg) > 100, by = sharp ? 8 : 12, x = bx + Math.sin(r) * 9, y = by - Math.cos(r) * 9; d = `M${bx} 22V${by}L${x.toFixed(1)} ${y.toFixed(1)}` + head(x, y, r); }
    return `<svg viewBox="0 0 24 24" aria-hidden="true"><path d="${d}" fill="none" stroke="currentColor" stroke-width="2.6" stroke-linecap="round" stroke-linejoin="round"/></svg>`;
  }

  window.PupWalkView = { create, arrowSvg };
})();
