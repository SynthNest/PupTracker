/* Plain ES5 on purpose: if the main scripts cannot run (very old, un-updated Android System WebView),
   show a helpful message instead of a blank screen. */
(function () {
  "use strict";
  window.addEventListener("load", function () {
    setTimeout(function () {
      if (window.PupApp) return;
      var box = document.createElement("div");
      box.setAttribute("role", "alert");
      box.style.cssText = "position:fixed;inset:0;display:flex;align-items:center;justify-content:center;padding:24px;background:#17111f;color:#f7efff;font:16px/1.5 sans-serif;text-align:center;z-index:99";
      box.innerHTML = "<div><p style='font-size:40px;margin:0'>🐾</p><h2>Pup Tracker needs an update</h2>" +
        "<p>Your phone's <b>Android System WebView</b> is too old to run this app. Update it (or Google Chrome) from the Play Store, then open Pup Tracker again. Your data is safe.</p></div>";
      document.body.appendChild(box);
    }, 1500);
  });
})();
