// Leitet alle Anfragen an den Cloudflare Worker weiter, damit die
// fest eingetragene Adresse pintotv-setup.vercel.app in den Apps
// weiter funktioniert, ohne Vercel Blob zu verbrauchen.
const WORKER_URL = process.env.SETUP_WORKER_URL || 'https://pintotv-setup-api.jorge-ligen.workers.dev';

export default async function handler(req, res) {
  const qs = new URLSearchParams(req.query).toString();
  const r = await fetch(WORKER_URL + '/api/setup' + (qs ? '?' + qs : ''), {
    method: req.method,
    headers: { 'content-type': 'application/json' },
    body: req.method === 'POST' ? JSON.stringify(req.body || {}) : undefined,
  });
  const text = await r.text();
  res.setHeader('Cache-Control', 'no-store');
  res.setHeader('Access-Control-Allow-Origin', '*');
  res.setHeader('Access-Control-Allow-Headers', 'content-type');
  res.setHeader('Access-Control-Allow-Methods', 'GET,POST,DELETE,OPTIONS');
  res.setHeader('Content-Type', 'application/json');
  return res.status(r.status).send(text);
}
