// PintoTV: nur damit sich die Seite als App installieren lässt – alles kommt immer frisch aus dem Netz
self.addEventListener('install', () => self.skipWaiting());
self.addEventListener('activate', (e) => e.waitUntil(self.clients.claim()));
self.addEventListener('fetch', () => {});
