# Erzeugt logos.json (Senderlogos aus iptv-org) für PintoTV: {"PT|benficatv": "https://...png", ...}
import json, re, urllib.request, sys
NOISE = re.compile(r'\b(uhd|fhd|hd|sd|4k|8k|hevc|h265|h264|raw|backup|bk|50fps|60fps|multi|alt|vip|live|event)\b')
def key(n):
    t = n.lower().replace('+', ' plus ')
    t = ''.join(ch for ch in t if not (0x1D00 <= ord(ch) <= 0x1DBF))
    t = NOISE.sub(' ', t)
    return ''.join(ch for ch in t if ch.isalnum())
src = sys.argv[1] if len(sys.argv) > 1 else None
C = json.load(open(f'{src}/channels.json')) if src else json.load(urllib.request.urlopen('https://iptv-org.github.io/api/channels.json'))
L = json.load(open(f'{src}/logos.json')) if src else json.load(urllib.request.urlopen('https://iptv-org.github.io/api/logos.json'))
best = {}
for l in L:
    if l.get('feed'): continue
    w, h = l.get('width') or 0, l.get('height') or 0
    score = (1 if l.get('in_use') else 0, 1 if (l.get('format') or '').upper() in ('PNG', 'SVG', 'WEBP') else 0, 1 if w >= h else 0, min(w, 600))
    if (l.get('format') or '').upper() == 'SVG': continue  # SVG kann die App nicht anzeigen
    cur = best.get(l['channel'])
    if cur is None or score > cur[0]: best[l['channel']] = (score, l['url'])
out = {}
glob = {}
for c in C:
    if c.get('is_nsfw') or c.get('closed'): continue
    u = best.get(c['id'])
    if not u: continue
    cc = {'GB': 'UK'}.get(c.get('country') or '', c.get('country') or '')
    for n in [c['name']] + (c.get('alt_names') or []):
        k = key(n)
        if len(k) < 2: continue
        out.setdefault(f'{cc}|{k}', u[1])
        glob.setdefault(k, set()).add(u[1])
for k, s in glob.items():
    if len(s) == 1: out.setdefault(f'*|{k}', next(iter(s)))
out = {k: v.replace('https://i.imgur.com/', '~') for k, v in out.items()}
json.dump(out, open('logos.json', 'w'), separators=(',', ':'), ensure_ascii=False)
print(len(out))
