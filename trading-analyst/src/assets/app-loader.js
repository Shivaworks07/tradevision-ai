// Keeps the #app-loader splash screen up until the first page is on screen. The app says so with
// 'app-ready', and with 'app-failed' when that page could not be loaded (AppComponent). It used to
// go after a fixed two seconds, which left a slow connection looking at an empty dark page.
// Kept as an external file (served from this same origin, under /assets) rather than inline in
// index.html because the backend's CSP intentionally has no 'unsafe-inline' on script-src (see
// SecurityConfig's own comment) -- an inline <script> here would be silently blocked by the
// browser, leaving the full-screen loader permanently covering the app underneath it.
(function () {
  var l = document.getElementById('app-loader');
  if (!l) return;
  function offerRetry() { l.classList.add('slow'); }
  // Also covers an app that never starts, which can't say anything itself.
  var slow = setTimeout(offerRetry, 10000);
  document.addEventListener('app-failed', offerRetry);
  document.addEventListener('app-ready', function () {
    clearTimeout(slow);
    l.classList.add('fade-out');
    setTimeout(function () { l.style.display = 'none'; }, 600);
  }, { once: true });
  document.getElementById('app-loader-retry').addEventListener('click', function () { location.reload(); });
})();
