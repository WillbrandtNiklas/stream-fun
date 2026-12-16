// TheoHak Status-Worker (Cloudflare Worker, Modul-Syntax).
// Zentrale Stelle fuer alle Stream-PCs:
//  - POST /register {name, secret}  -> legt (idempotent) einen Named Tunnel "hak-<name>" an,
//    konfiguriert ihn (Hostname <name>.<ZONE> -> http://localhost:<PORT>), legt den DNS-Eintrag an
//    und gibt {token, url} zurueck. Der PC startet cloudflared mit diesem Token.
//  - GET  /api/list                 -> JSON aller Tunnel (hak-*) inkl. Online-Status (aus Cloudflare).
//  - GET  /                         -> schoene Uebersichtsseite, pollt /api/list live.
//
// Online-Status kommt direkt aus dem Tunnel-Status von Cloudflare (keine Heartbeats noetig).
//
// Bindings/Secrets (per Deploy gesetzt):
//  CF_API_TOKEN (secret)  - Token mit Account:Cloudflare Tunnel:Edit und Zone:DNS:Edit
//  INSTALL_SECRET (secret)- gemeinsames Geheimnis, das die Installer mitschicken
//  CF_ACCOUNT_ID, ZONE_ID, ZONE_NAME, PORT (plain text)

const API = 'https://api.cloudflare.com/client/v4';

function json(data, status = 200) {
  return new Response(JSON.stringify(data), {
    status,
    headers: { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' },
  });
}

function sanitizeName(raw) {
  // DNS-taugliches Label: Kleinbuchstaben, nur a-z0-9-, max 40 Zeichen.
  let n = String(raw || '').toLowerCase().trim();
  n = n.replace(/[^a-z0-9-]/g, '-').replace(/-+/g, '-').replace(/^-|-$/g, '');
  if (n.length > 40) n = n.slice(0, 40).replace(/-$/, '');
  return n;
}

async function cf(env, method, path, body) {
  const res = await fetch(API + path, {
    method,
    headers: {
      authorization: 'Bearer ' + env.CF_API_TOKEN,
      'content-type': 'application/json',
    },
    body: body ? JSON.stringify(body) : undefined,
  });
  let data;
  try { data = await res.json(); } catch { data = {}; }
  return { ok: res.ok && data && data.success !== false, status: res.status, data };
}

const TUNNEL_PREFIX = 'hak-';

async function findTunnel(env, tunnelName) {
  const r = await cf(env, 'GET',
    `/accounts/${env.CF_ACCOUNT_ID}/cfd_tunnel?name=${encodeURIComponent(tunnelName)}&is_deleted=false&per_page=5`);
  if (r.ok && Array.isArray(r.data.result) && r.data.result.length) return r.data.result[0];
  return null;
}

async function getToken(env, tunnelId) {
  const r = await cf(env, 'GET', `/accounts/${env.CF_ACCOUNT_ID}/cfd_tunnel/${tunnelId}/token`);
  if (r.ok) return r.data.result;
  return null;
}

async function handleRegister(request, env) {
  let b;
  try { b = await request.json(); } catch { return json({ error: 'bad json' }, 400); }
  if (!env.INSTALL_SECRET || b.secret !== env.INSTALL_SECRET) return json({ error: 'unauthorized' }, 403);

  const name = sanitizeName(b.name);
  if (!name) return json({ error: 'bad name' }, 400);
  const tunnelName = TUNNEL_PREFIX + name;
  const host = `${name}.${env.ZONE_NAME}`;
  const url = `https://${host}`;

  // 1) Tunnel finden oder anlegen.
  let tunnel = await findTunnel(env, tunnelName);
  if (!tunnel) {
    const c = await cf(env, 'POST', `/accounts/${env.CF_ACCOUNT_ID}/cfd_tunnel`,
      { name: tunnelName, config_src: 'cloudflare' });
    if (!c.ok) return json({ error: 'create tunnel failed', detail: c.data.errors || c.status }, 502);
    tunnel = c.data.result;
  }
  const tunnelId = tunnel.id;

  // 2) Token holen.
  let token = tunnel.token || await getToken(env, tunnelId);
  if (!token) return json({ error: 'no token' }, 502);

  // 3) Ingress konfigurieren (Hostname -> lokaler Server).
  const cfg = await cf(env, 'PUT', `/accounts/${env.CF_ACCOUNT_ID}/cfd_tunnel/${tunnelId}/configurations`,
    { config: { ingress: [
      { hostname: host, service: `http://localhost:${env.PORT}` },
      { service: 'http_status:404' },
    ] } });
  if (!cfg.ok) return json({ error: 'configure failed', detail: cfg.data.errors || cfg.status }, 502);

  // 4) DNS-Eintrag (CNAME -> <id>.cfargotunnel.com, proxied). Vorhandenen aktualisieren.
  const content = `${tunnelId}.cfargotunnel.com`;
  const existing = await cf(env, 'GET',
    `/zones/${env.ZONE_ID}/dns_records?type=CNAME&name=${encodeURIComponent(host)}`);
  if (existing.ok && Array.isArray(existing.data.result) && existing.data.result.length) {
    const rec = existing.data.result[0];
    if (rec.content !== content) {
      await cf(env, 'PUT', `/zones/${env.ZONE_ID}/dns_records/${rec.id}`,
        { type: 'CNAME', name: host, content, proxied: true });
    }
  } else {
    const dns = await cf(env, 'POST', `/zones/${env.ZONE_ID}/dns_records`,
      { type: 'CNAME', name: host, content, proxied: true });
    if (!dns.ok) return json({ error: 'dns failed', detail: dns.data.errors || dns.status }, 502);
  }

  return json({ ok: true, name, url, token });
}

function isOnline(t) {
  if (t.status === 'healthy' || t.status === 'degraded') return true;
  if (Array.isArray(t.connections) && t.connections.length > 0) return true;
  return false;
}

async function listTunnels(env) {
  const r = await cf(env, 'GET',
    `/accounts/${env.CF_ACCOUNT_ID}/cfd_tunnel?is_deleted=false&per_page=100`);
  const out = [];
  if (r.ok && Array.isArray(r.data.result)) {
    for (const t of r.data.result) {
      if (!t.name || !t.name.startsWith(TUNNEL_PREFIX)) continue;
      const name = t.name.slice(TUNNEL_PREFIX.length);
      out.push({
        name,
        url: `https://${name}.${env.ZONE_NAME}`,
        online: isOnline(t),
        status: t.status || 'unknown',
        created_at: t.created_at || null,
        conns_active_at: t.conns_active_at || null,
      });
    }
  }
  out.sort((a, b) => (a.online === b.online ? a.name.localeCompare(b.name) : (a.online ? -1 : 1)));
  return out;
}

const PAGE = `<!DOCTYPE html>
<html lang="de">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1">
<title>Stream-PCs - Status</title>
<style>
  :root { color-scheme: dark; }
  * { box-sizing: border-box; }
  body { margin:0; font-family: ui-sans-serif, system-ui, -apple-system, "Segoe UI", Roboto, sans-serif;
         background: radial-gradient(1200px 600px at 50% -10%, #1b2440, #0b0e17 60%); color:#e7ecf5; min-height:100vh; }
  .wrap { max-width: 880px; margin: 0 auto; padding: 48px 20px 80px; }
  header { display:flex; align-items:center; justify-content:space-between; gap:16px; margin-bottom:28px; flex-wrap:wrap; }
  h1 { font-size: 26px; margin:0; letter-spacing:.3px; }
  .sub { color:#8b97ad; font-size:13px; margin-top:4px; }
  .count { font-size:13px; color:#8b97ad; }
  .count b { color:#38d27f; }
  .grid { display:grid; grid-template-columns: repeat(auto-fill, minmax(260px,1fr)); gap:14px; }
  .card { background: rgba(255,255,255,.04); border:1px solid rgba(255,255,255,.08); border-radius:14px;
          padding:16px 18px; display:flex; flex-direction:column; gap:10px; transition: border-color .2s, transform .1s; }
  .card:hover { border-color: rgba(255,255,255,.18); }
  .row { display:flex; align-items:center; gap:10px; }
  .dot { width:11px; height:11px; border-radius:50%; flex:none; }
  .on  { background:#38d27f; box-shadow:0 0 0 4px rgba(56,210,127,.18); }
  .off { background:#8b97ad; opacity:.5; }
  .name { font-weight:600; font-size:17px; }
  .badge { margin-left:auto; font-size:11px; font-weight:600; text-transform:uppercase; letter-spacing:.5px;
           padding:3px 9px; border-radius:999px; }
  .badge.on { color:#06110b; background:#38d27f; box-shadow:none; }
  .badge.off { color:#c3ccdb; background:rgba(255,255,255,.08); }
  a.open { color:#7ab6ff; text-decoration:none; font-size:14px; word-break:break-all; }
  a.open:hover { text-decoration:underline; }
  .meta { color:#6b7688; font-size:12px; }
  .empty { text-align:center; color:#8b97ad; padding:60px 0; }
  footer { margin-top:30px; color:#55607a; font-size:12px; text-align:center; }
  .pulse { animation: pulse 2s infinite; }
  @keyframes pulse { 0%,100%{opacity:1} 50%{opacity:.55} }
</style>
</head>
<body>
<div class="wrap">
  <header>
    <div>
      <h1>Stream-PCs</h1>
      <div class="sub">Live-Status aller Rechner</div>
    </div>
    <div class="count" id="count">lade…</div>
  </header>
  <div id="list" class="grid"></div>
  <div id="empty" class="empty" style="display:none">Noch keine PCs registriert.</div>
  <footer>aktualisiert sich automatisch · <span id="ts"></span></footer>
</div>
<script>
function ago(iso) {
  if (!iso) return '';
  const s = Math.max(0, (Date.now() - new Date(iso).getTime())/1000);
  if (s < 90) return 'gerade eben';
  if (s < 3600) return Math.floor(s/60) + ' Min';
  if (s < 86400) return Math.floor(s/3600) + ' Std';
  return Math.floor(s/86400) + ' Tagen';
}
async function load() {
  try {
    const r = await fetch('/api/list', {cache:'no-store'});
    const pcs = await r.json();
    const list = document.getElementById('list');
    const empty = document.getElementById('empty');
    const online = pcs.filter(p => p.online).length;
    document.getElementById('count').innerHTML = '<b>' + online + '</b> von ' + pcs.length + ' online';
    document.getElementById('ts').textContent = new Date().toLocaleTimeString('de-DE');
    if (!pcs.length) { list.innerHTML=''; empty.style.display='block'; return; }
    empty.style.display='none';
    list.innerHTML = pcs.map(p => {
      const on = p.online;
      return '<div class="card">' +
        '<div class="row">' +
          '<span class="dot ' + (on?'on pulse':'off') + '"></span>' +
          '<span class="name">' + escapeHtml(p.name) + '</span>' +
          '<span class="badge ' + (on?'on':'off') + '">' + (on?'online':'offline') + '</span>' +
        '</div>' +
        (on ? '<a class="open" href="' + p.url + '" target="_blank" rel="noopener">' + p.url.replace('https://','') + ' ↗</a>'
            : '<span class="meta">' + p.url.replace('https://','') + '</span>') +
        '<span class="meta">' + (on ? 'aktiv' : (p.conns_active_at ? 'zuletzt vor ' + ago(p.conns_active_at) : 'noch nie verbunden')) + '</span>' +
      '</div>';
    }).join('');
  } catch (e) {
    document.getElementById('count').textContent = 'Fehler beim Laden';
  }
}
function escapeHtml(s){return String(s).replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));}
load();
setInterval(load, 10000);
</script>
</body>
</html>`;

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    try {
      if (request.method === 'POST' && url.pathname === '/register') return await handleRegister(request, env);
      if (url.pathname === '/api/list') return json(await listTunnels(env));
      if (url.pathname === '/' || url.pathname === '/index.html') {
        return new Response(PAGE, { headers: { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-store' } });
      }
      return new Response('not found', { status: 404 });
    } catch (e) {
      return json({ error: 'worker error', detail: String(e && e.message || e) }, 500);
    }
  },
};
