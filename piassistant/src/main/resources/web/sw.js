// ── Service worker: offline shell for Sentient ──────
// Policy:
//   • navigations           → network-first, cached "/" as offline fallback
//   • same-origin static    → cache-first (assets are ?v= versioned)
//   • /api, /ws, /login     → never touched (network only)
//   • cross-origin          → never touched (fonts, Spotify SDK)
// Bump VERSION together with the ?v= query in index.html to ship updates.

const VERSION = '2';
const CACHE_NAME = 'sentient-static-v' + VERSION;

const PRECACHE = [
    '/',
    '/styles.css?v=' + VERSION,
    '/app.js?v=' + VERSION,
    '/setup-wizard.js?v=' + VERSION,
    '/toasts.js?v=' + VERSION,
    '/palette.js?v=' + VERSION,
    '/insights.js?v=' + VERSION,
    '/pwa.js?v=' + VERSION,
    '/vendor/marked.min.js',
    '/icon.svg',
    '/icon-192.png',
    '/icon-512.png',
    '/icon-maskable-512.png',
    '/apple-touch-icon.png',
    '/manifest.webmanifest',
];

self.addEventListener('install', (event) => {
    event.waitUntil(
        caches.open(CACHE_NAME)
            .then(cache => cache.addAll(PRECACHE))
            .then(() => self.skipWaiting())
    );
});

self.addEventListener('activate', (event) => {
    event.waitUntil(
        caches.keys()
            .then(keys => Promise.all(keys.filter(k => k !== CACHE_NAME).map(k => caches.delete(k))))
            .then(() => self.clients.claim())
    );
});

self.addEventListener('fetch', (event) => {
    const req = event.request;
    if (req.method !== 'GET') return;

    const url = new URL(req.url);
    if (url.origin !== self.location.origin) return;            // fonts/SDKs: network only
    if (url.pathname.startsWith('/api/') || url.pathname === '/ws'
        || url.pathname === '/login' || url.pathname.startsWith('/mesh-sync')
        || url.pathname.startsWith('/helper')) return;          // live data: never cache

    if (req.mode === 'navigate') {
        event.respondWith(
            fetch(req)
                .then(res => {
                    const copy = res.clone();
                    caches.open(CACHE_NAME).then(c => c.put('/', copy));
                    return res;
                })
                .catch(() => caches.match('/'))
        );
        return;
    }

    event.respondWith(
        caches.match(req).then(hit => hit || fetch(req).then(res => {
            if (res.ok) {
                const copy = res.clone();
                caches.open(CACHE_NAME).then(c => c.put(req, copy));
            }
            return res;
        }))
    );
});
