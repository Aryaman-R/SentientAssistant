// ── PWA glue: service-worker registration + install prompt ──
// Keep this file tiny — sw.js owns caching policy; APP_ASSET_VERSION below
// must match the ?v= used in index.html so the precache list lines up.

const APP_ASSET_VERSION = '2';

if ('serviceWorker' in navigator) {
    navigator.serviceWorker.register('/sw.js').then(reg => {
        // Surface "new version available" once the fresh worker is installed
        reg.addEventListener('updatefound', () => {
            const worker = reg.installing;
            if (!worker) return;
            worker.addEventListener('statechange', () => {
                if (worker.state === 'installed' && navigator.serviceWorker.controller) {
                    if (typeof toast === 'function') {
                        toast('A new version of Sentient is ready', {
                            type: 'success', timeout: 0,
                            action: { label: 'RELOAD', fn: () => location.reload() }
                        });
                    }
                }
            });
        });
    }).catch(() => { /* http:// LAN origins without localhost don't get SW — fine */ });
}

window.sentientInstallPrompt = null;
window.addEventListener('beforeinstallprompt', (e) => {
    e.preventDefault();
    window.sentientInstallPrompt = e;   // surfaced via the palette ("Install Sentient as an app")
});
