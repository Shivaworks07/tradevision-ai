/*
 * TradeVision 360 service worker. It does three things and nothing else:
 *  1. Lets the app be installed on a phone or computer.
 *  2. Shows alerts the server pushes while the app is closed, and opens the right page on a tap.
 *  3. Shows a short "you're offline" page when a page can't load.
 * It caches nothing: prices and calls must always be fresh, and every file update reaches users
 * on their next visit as before.
 */
self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', (event) => event.waitUntil(self.clients.claim()));

const OFFLINE_PAGE = `<!doctype html><html lang="en"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1"><title>Offline — TradeVision 360</title>
<style>body{margin:0;min-height:100vh;display:flex;align-items:center;justify-content:center;background:#0F1525;color:#E2E8F0;
font:16px system-ui,-apple-system,Segoe UI,Roboto,sans-serif;text-align:center;padding:24px}
b{display:block;font-size:20px;margin-bottom:8px}a{color:#22D3EE}</style></head>
<body><div><b>You're offline</b>Prices and calls need the internet. <a href="">Try again</a></div></body></html>`;

self.addEventListener('fetch', (event) => {
  const req = event.request;
  // Only page loads; every other request (API, prices, files) goes to the network untouched.
  if (req.mode !== 'navigate' || req.method !== 'GET') return;
  event.respondWith(fetch(req).catch(() =>
    new Response(OFFLINE_PAGE, { status: 503, headers: { 'Content-Type': 'text/html; charset=utf-8' } })));
});

self.addEventListener('push', (event) => {
  let data = {};
  try { data = event.data ? event.data.json() : {}; } catch (e) { data = { body: event.data ? event.data.text() : '' }; }
  const title = data.title || 'TradeVision 360';
  const url = typeof data.url === 'string' && data.url.startsWith('/') && !data.url.startsWith('//') ? data.url : '/app';
  event.waitUntil(self.registration.showNotification(title, {
    body: data.body || '',
    icon: '/assets/icon-192.png',
    badge: '/assets/icon-192.png',
    tag: data.tag || undefined,
    renotify: !!data.tag,
    data: { url },
  }));
});

self.addEventListener('notificationclick', (event) => {
  event.notification.close();
  const url = (event.notification.data && event.notification.data.url) || '/app';
  event.waitUntil((async () => {
    const wins = await self.clients.matchAll({ type: 'window', includeUncontrolled: true });
    // Reuse an open TradeVision window: send it to the page and bring it forward.
    for (const w of wins) {
      if (new URL(w.url).origin === self.location.origin) {
        try { await w.focus(); } catch (e) {}
        try { return await w.navigate(url); } catch (e) { w.postMessage({ type: 'open', url }); return; }
      }
    }
    return self.clients.openWindow(url);
  })());
});
