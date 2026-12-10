// Weiterleitung für PintoTV im Browser: Anbieter-Server sprechen oft nur http und erlauben keinen
// Zugriff aus dem Browser. Diese Funktion holt die Daten und reicht sie durch (HLS-Listen werden umgeschrieben).
export const config = { runtime: 'edge', regions: ['fra1'] };

const UA = 'IPTVSmartersPlayer';
const CHUNK = 16 * 1024 * 1024; // Filme stückweise ausliefern, damit nichts mitten im Film abreißt
const ALLOWED = /(player_api\.php|xmltv\.php|get\.php|\/live\/|\/movie\/|\/series\/|\/timeshift\/|\/hls\/|\/play\/|\.m3u8?|\.ts|\.m4s|\.aac|\.mp4|\.mkv|\.avi|\.key|\.vtt|\.png|\.jpe?g|\.webp)/i;

const cors = {
  'Access-Control-Allow-Origin': '*',
  'Access-Control-Allow-Headers': 'range,content-type',
  'Access-Control-Expose-Headers': 'content-length,content-range,accept-ranges,x-final-url',
};

export default async function handler(req) {
  if (req.method === 'OPTIONS') return new Response(null, { status: 204, headers: cors });
  const me = new URL(req.url);
  const target = me.searchParams.get('u') || '';
  const ua = me.searchParams.get('ua') || UA;
  let t;
  try { t = new URL(target); } catch { return new Response('Ungültige Adresse', { status: 400, headers: cors }); }
  if (!/^https?:$/.test(t.protocol) || !ALLOWED.test(t.pathname + t.search)) return new Response('Nicht erlaubt', { status: 403, headers: cors });

  const h = { 'User-Agent': ua, Accept: '*/*' };
  let range = req.headers.get('range');
  const isMedia = /\.(mp4|mkv|avi)$/i.test(t.pathname) || /\/(movie|series)\//i.test(t.pathname);
  if (isMedia) {
    const m = /bytes=(\d+)-(\d*)/.exec(range || 'bytes=0-');
    if (m) {
      const a = +m[1];
      const b = m[2] ? Math.min(+m[2], a + CHUNK - 1) : a + CHUNK - 1;
      range = `bytes=${a}-${b}`;
    }
  }
  if (range) h.Range = range;

  let r;
  try {
    r = await fetch(t.href, { headers: h, redirect: 'follow' });
  } catch (e) {
    return new Response('Anbieter nicht erreichbar: ' + (e && e.message || e), { status: 502, headers: cors });
  }
  const finalUrl = r.url || t.href;
  const ct = r.headers.get('content-type') || '';
  const out = new Headers(cors);
  out.set('Cache-Control', 'no-store');
  out.set('x-final-url', finalUrl);

  const looksHls = /mpegurl/i.test(ct) || /\.m3u8$/i.test(new URL(finalUrl).pathname);
  if (looksHls && r.ok) {
    const txt = await r.text();
    if (txt.includes('#EXT-X-')) {
      const self = me.origin + me.pathname;
      const wrap = (u) => {
        const abs = new URL(u, finalUrl).href;
        return `${self}?u=${encodeURIComponent(abs)}${ua !== UA ? '&ua=' + encodeURIComponent(ua) : ''}`;
      };
      const body = txt.split(/\r?\n/).map((line) => {
        const l = line.trim();
        if (!l) return line;
        if (l.startsWith('#')) return line.replace(/URI="([^"]+)"/g, (_, u) => `URI="${wrap(u)}"`);
        return wrap(l);
      }).join('\n');
      out.set('Content-Type', 'application/vnd.apple.mpegurl');
      return new Response(body, { status: 200, headers: out });
    }
    out.set('Content-Type', ct || 'text/plain');
    return new Response(txt, { status: r.status, headers: out });
  }

  for (const k of ['content-type', 'content-length', 'content-range', 'accept-ranges', 'last-modified']) {
    const v = r.headers.get(k);
    if (v) out.set(k, v);
  }
  if (isMedia && !out.has('accept-ranges')) out.set('accept-ranges', 'bytes');
  return new Response(r.body, { status: r.status, headers: out });
}
