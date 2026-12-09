/*
 * Dev only (never shipped): serves the app's page in a desktop browser with a pretend Android bridge and a book of
 * pretend partners, to look at the UI with many pairings. Not part of the APK.
 *   node tools/ui-preview/serve.js [port]      then open http://localhost:5178/?partners=8
 * ?partners=N (0-8) picks how many pretend partners; ?fresh=1 builds them again.
 */
"use strict";
const http = require("http");
const fs = require("fs");
const path = require("path");

const port = Number(process.argv[2]) || 5178;
const assets = path.resolve(__dirname, "../../app/src/main/assets");
const dev = __dirname;
const TYPES = { ".html": "text/html; charset=utf-8", ".js": "text/javascript; charset=utf-8", ".css": "text/css; charset=utf-8", ".png": "image/png", ".mp3": "audio/mpeg", ".svg": "image/svg+xml", ".json": "application/json" };

function send(res, file) {
  fs.readFile(file, (err, data) => {
    if (err) { res.writeHead(404); res.end("not found"); return; }
    res.writeHead(200, { "Content-Type": TYPES[path.extname(file)] || "application/octet-stream", "Cache-Control": "no-store" });
    res.end(data);
  });
}

http.createServer((req, res) => {
  const url = new URL(req.url, "http://x");
  let p = decodeURIComponent(url.pathname);
  if (p === "/" || p === "/index.html") {
    let html = fs.readFileSync(path.join(assets, "index.html"), "utf8");
    html = html.replace('<script src="js/boot-check.js"></script>', '<script src="__dev/mock-bridge.js"></script>\n  <script src="js/boot-check.js"></script>')
      .replace('<script src="js/app.js"></script>', '<script src="__dev/seed.js"></script>\n  <script src="js/app.js"></script>');
    res.writeHead(200, { "Content-Type": TYPES[".html"], "Cache-Control": "no-store" });
    res.end(html);
    return;
  }
  const root = p.startsWith("/__dev/") ? dev : assets;
  const rel = p.startsWith("/__dev/") ? p.slice(7) : p.slice(1);
  const file = path.resolve(root, rel);
  if (!file.startsWith(root)) { res.writeHead(403); res.end(); return; }
  send(res, file);
}).listen(port, "127.0.0.1", () => console.log(`UI preview on http://localhost:${port}/?partners=8`));
