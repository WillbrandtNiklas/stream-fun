// TheoHak Status-Worker (Cloudflare Worker, Modul-Syntax).
// Zentrale Stelle fuer alle Stream-PCs:
//  - POST /register {name, secret}  -> legt (idempotent) einen Named Tunnel "hak-<name>" an,
//    konfiguriert ihn (Hostname <name>.<ZONE> -> http://localhost:<PORT>), legt den DNS-Eintrag an
//    und gibt {token, url} zurueck. Der PC startet cloudflared mit diesem Token.
//  - GET  /api/state?name=<name>    -> {name, state} (fuer den Watchdog; braucht INSTALL_SECRET
//    als Header x-install-secret oder Query secret). state ist "on" (Standard) oder "off".
//  - POST /api/auth {username,password} + Header x-install-secret
//                                    -> {ok, role} serverseitige Pruefung fuer die PC-Panels.
//  - Login/Session (Cookie theohak_session): POST /api/login, POST /api/logout, GET /api/me.
//  - GET  /api/list                 -> JSON aller Tunnel (hak-*) inkl. Online-Status + an/aus
//    (nur mit gueltiger Session).
//  - POST /api/state (Admin-Session) -> setzt an/aus eines PCs.
//  - Selbstregistrierung: POST /api/signup {username,password} -> legt ein Konto mit pending:true
//    an; Login/Panel-Auth sind gesperrt, bis ein Admin es freigibt.
//  - Benutzerverwaltung (Admin): GET/POST /api/users, POST /api/users/delete,
//    POST /api/users/approve {username[,role]} -> gibt ein wartendes Konto frei.
//  - POST /api/seed (INSTALL_SECRET) -> legt einen Benutzer an/ueberschreibt ihn (fuer das
//    erste Admin-Konto beim Deploy bzw. zum Zuruecksetzen).
//  - GET  /                         -> Status-Seite (Login-Maske, danach Live-Uebersicht +
//    Admin-Schalter + Benutzerverwaltung).
//
// Online-Status kommt direkt aus dem Tunnel-Status von Cloudflare (keine Heartbeats noetig).
// an/aus ist der im KV gespeicherte Soll-Zustand, den der Watchdog jedes PCs abfragt.
//
// Bindings/Secrets (per deploy-worker.ps1 gesetzt):
//  CF_API_TOKEN (secret)  - Token mit Account:Cloudflare Tunnel:Edit und Zone:DNS:Edit
//  INSTALL_SECRET (secret)- gemeinsames Geheimnis, das Installer/Watchdog mitschicken
//  CF_ACCOUNT_ID, ZONE_ID, ZONE_NAME, PORT (plain text)
//  DB (KV namespace)      - Benutzer (user:<name>), Sessions (session:<token>), Soll-Zustand (state:<name>)

const API = 'https://api.cloudflare.com/client/v4';
const TUNNEL_PREFIX = 'hak-';
const SESSION_TTL = 60 * 60 * 24 * 7; // 7 Tage
const PBKDF2_ITER = 100000;

function json(data, status = 200, extraHeaders) {
  const headers = { 'content-type': 'application/json; charset=utf-8', 'cache-control': 'no-store' };
  if (extraHeaders) Object.assign(headers, extraHeaders);
  return new Response(JSON.stringify(data), { status, headers });
}

function sanitizeName(raw) {
  // DNS-taugliches Label: Kleinbuchstaben, nur a-z0-9-, max 40 Zeichen.
  let n = String(raw || '').toLowerCase().trim();
  n = n.replace(/[^a-z0-9-]/g, '-').replace(/-+/g, '-').replace(/^-|-$/g, '');
  if (n.length > 40) n = n.slice(0, 40).replace(/-$/, '');
  return n;
}

function sanitizeUser(raw) {
  // Benutzername: Kleinbuchstaben, a-z0-9._-, max 32 Zeichen.
  let n = String(raw || '').toLowerCase().trim();
  n = n.replace(/[^a-z0-9._-]/g, '').slice(0, 32);
  return n;
}

// ---------- Cloudflare-API ----------
async function cf(env, method, path, body) {
  const res = await fetch(API + path, {
    method,
    headers: { authorization: 'Bearer ' + env.CF_API_TOKEN, 'content-type': 'application/json' },
    body: body ? JSON.stringify(body) : undefined,
  });
  let data;
  try { data = await res.json(); } catch { data = {}; }
  return { ok: res.ok && data && data.success !== false, status: res.status, data };
}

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
  // Soll-Zustand (an/aus) je PC aus dem KV dazu.
  for (const pc of out) {
    pc.state = (await env.DB.get('state:' + pc.name)) === 'off' ? 'off' : 'on';
  }
  out.sort((a, b) => (a.online === b.online ? a.name.localeCompare(b.name) : (a.online ? -1 : 1)));
  return out;
}

// ---------- Krypto / Passwoerter ----------
function toHex(buf) {
  return [...new Uint8Array(buf)].map((b) => b.toString(16).padStart(2, '0')).join('');
}
function fromHex(hex) {
  const a = new Uint8Array(hex.length / 2);
  for (let i = 0; i < a.length; i++) a[i] = parseInt(hex.substr(i * 2, 2), 16);
  return a;
}
function safeEq(a, b) {
  if (typeof a !== 'string' || typeof b !== 'string' || a.length !== b.length) return false;
  let r = 0;
  for (let i = 0; i < a.length; i++) r |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return r === 0;
}
async function pbkdf2(password, saltBytes, iterations, len) {
  const key = await crypto.subtle.importKey('raw', new TextEncoder().encode(password), 'PBKDF2', false, ['deriveBits']);
  const bits = await crypto.subtle.deriveBits(
    { name: 'PBKDF2', salt: saltBytes, iterations, hash: 'SHA-256' }, key, len * 8);
  return new Uint8Array(bits);
}
async function hashPassword(password) {
  const salt = crypto.getRandomValues(new Uint8Array(16));
  const dk = await pbkdf2(String(password), salt, PBKDF2_ITER, 32);
  return { salt: toHex(salt), hash: toHex(dk), iter: PBKDF2_ITER };
}
async function verifyPassword(password, rec) {
  if (!rec || !rec.salt || !rec.hash) return false;
  const dk = await pbkdf2(String(password), fromHex(rec.salt), rec.iter || PBKDF2_ITER, rec.hash.length / 2);
  return safeEq(toHex(dk), rec.hash);
}

// ---------- Benutzer / Sessions ----------
async function getUser(env, username) {
  const raw = await env.DB.get('user:' + username);
  if (!raw) return null;
  try { return JSON.parse(raw); } catch { return null; }
}
async function putUser(env, username, password, role, pending) {
  const h = await hashPassword(password);
  const rec = { username, role: role === 'admin' ? 'admin' : 'user', salt: h.salt, hash: h.hash, iter: h.iter, pending: !!pending };
  await env.DB.put('user:' + username, JSON.stringify(rec));
  return rec;
}
async function listUsers(env) {
  const out = [];
  let cursor;
  do {
    const r = await env.DB.list({ prefix: 'user:', cursor });
    for (const k of r.keys) {
      const u = await getUser(env, k.name.slice('user:'.length));
      if (u) out.push({ username: u.username, role: u.role, pending: !!u.pending });
    }
    cursor = r.list_complete ? null : r.cursor;
  } while (cursor);
  out.sort((a, b) => a.username.localeCompare(b.username));
  return out;
}
function randomToken() {
  return toHex(crypto.getRandomValues(new Uint8Array(32)));
}
async function createSession(env, user) {
  const token = randomToken();
  await env.DB.put('session:' + token, JSON.stringify({ username: user.username, role: user.role }),
    { expirationTtl: SESSION_TTL });
  return token;
}
function getCookie(request, name) {
  const h = request.headers.get('cookie') || '';
  for (const part of h.split(/;\s*/)) {
    const i = part.indexOf('=');
    if (i > 0 && part.slice(0, i) === name) return part.slice(i + 1);
  }
  return null;
}
async function getSession(request, env) {
  const token = getCookie(request, 'theohak_session');
  if (!token) return null;
  const raw = await env.DB.get('session:' + token);
  if (!raw) return null;
  try { const s = JSON.parse(raw); s.token = token; return s; } catch { return null; }
}
function sessionCookie(token) {
  return `theohak_session=${token}; HttpOnly; Secure; SameSite=Lax; Path=/; Max-Age=${SESSION_TTL}`;
}
function clearCookie() {
  return 'theohak_session=; HttpOnly; Secure; SameSite=Lax; Path=/; Max-Age=0';
}

// ---------- Auth-Handler ----------
function installSecretFromRequest(request, url) {
  return request.headers.get('x-install-secret') || url.searchParams.get('secret') || '';
}

async function handleLogin(request, env) {
  let b;
  try { b = await request.json(); } catch { return json({ error: 'bad json' }, 400); }
  const username = sanitizeUser(b.username);
  const rec = await getUser(env, username);
  if (!rec || !(await verifyPassword(b.password || '', rec))) {
    return json({ error: 'invalid' }, 401);
  }
  if (rec.pending) return json({ error: 'pending' }, 403);
  const token = await createSession(env, rec);
  return json({ ok: true, username: rec.username, role: rec.role }, 200, { 'set-cookie': sessionCookie(token) });
}

async function handleLogout(request, env) {
  const token = getCookie(request, 'theohak_session');
  if (token) await env.DB.delete('session:' + token);
  return json({ ok: true }, 200, { 'set-cookie': clearCookie() });
}

async function handleMe(request, env) {
  const s = await getSession(request, env);
  if (!s) return json({ error: 'unauthorized' }, 401);
  return json({ username: s.username, role: s.role });
}

// Serverseitige Pruefung fuer die PC-Panels (kein Cookie): braucht INSTALL_SECRET.
async function handleAuth(request, env, url) {
  if (!env.INSTALL_SECRET || !safeEq(installSecretFromRequest(request, url), env.INSTALL_SECRET)) {
    return json({ error: 'unauthorized' }, 403);
  }
  let b;
  try { b = await request.json(); } catch { return json({ error: 'bad json' }, 400); }
  const username = sanitizeUser(b.username);
  const rec = await getUser(env, username);
  if (!rec || !(await verifyPassword(b.password || '', rec))) return json({ ok: false }, 401);
  if (rec.pending) return json({ ok: false, pending: true }, 403);
  return json({ ok: true, username: rec.username, role: rec.role });
}

// Selbstregistrierung (oeffentlich, kein Secret): legt einen Benutzer mit pending:true an,
// der erst nach Admin-Freigabe anmelden kann.
async function handleSignup(request, env) {
  let b;
  try { b = await request.json(); } catch { return json({ error: 'bad json' }, 400); }
  const username = sanitizeUser(b.username);
  if (!username) return json({ error: 'bad username' }, 400);
  if (!b.password || String(b.password).length < 4) return json({ error: 'passwort zu kurz (min. 4)' }, 400);
  if (await getUser(env, username)) return json({ error: 'benutzername bereits vergeben' }, 409);
  await putUser(env, username, String(b.password), 'user', true);
  return json({ ok: true, pending: true });
}

// Admin gibt ein wartendes Konto frei.
async function handleUserApprove(request, env) {
  const s = await getSession(request, env);
  if (!s) return json({ error: 'unauthorized' }, 401);
  if (s.role !== 'admin') return json({ error: 'forbidden' }, 403);
  let b;
  try { b = await request.json(); } catch { return json({ error: 'bad json' }, 400); }
  const username = sanitizeUser(b.username);
  const u = await getUser(env, username);
  if (!u) return json({ error: 'unbekannt' }, 404);
  u.pending = false;
  if (b.role === 'admin' || b.role === 'user') u.role = b.role;
  await env.DB.put('user:' + username, JSON.stringify(u));
  return json({ ok: true, username: u.username, role: u.role });
}

async function handleSeed(request, env, url) {
  if (!env.INSTALL_SECRET || !safeEq(installSecretFromRequest(request, url), env.INSTALL_SECRET)) {
    return json({ error: 'unauthorized' }, 403);
  }
  let b;
  try { b = await request.json(); } catch { return json({ error: 'bad json' }, 400); }
  const username = sanitizeUser(b.username);
  if (!username || !b.password) return json({ error: 'username/password noetig' }, 400);
  const rec = await putUser(env, username, String(b.password), b.role === 'user' ? 'user' : 'admin');
  return json({ ok: true, username: rec.username, role: rec.role });
}

// ---------- State / Benutzer-Verwaltung ----------
async function handleGetState(request, env, url) {
  if (!env.INSTALL_SECRET || !safeEq(installSecretFromRequest(request, url), env.INSTALL_SECRET)) {
    return json({ error: 'unauthorized' }, 403);
  }
  const name = sanitizeName(url.searchParams.get('name'));
  if (!name) return json({ error: 'bad name' }, 400);
  const state = (await env.DB.get('state:' + name)) === 'off' ? 'off' : 'on';
  return json({ name, state });
}

async function handleSetState(request, env) {
  const s = await getSession(request, env);
  if (!s) return json({ error: 'unauthorized' }, 401);
  if (s.role !== 'admin') return json({ error: 'forbidden' }, 403);
  let b;
  try { b = await request.json(); } catch { return json({ error: 'bad json' }, 400); }
  const name = sanitizeName(b.name);
  const state = b.state === 'off' ? 'off' : (b.state === 'on' ? 'on' : null);
  if (!name || !state) return json({ error: 'bad request' }, 400);
  await env.DB.put('state:' + name, state);
  return json({ ok: true, name, state });
}

async function handleUsers(request, env) {
  const s = await getSession(request, env);
  if (!s) return json({ error: 'unauthorized' }, 401);
  if (s.role !== 'admin') return json({ error: 'forbidden' }, 403);
  if (request.method === 'GET') return json({ users: await listUsers(env) });
  // POST: Benutzer anlegen/aendern
  let b;
  try { b = await request.json(); } catch { return json({ error: 'bad json' }, 400); }
  const username = sanitizeUser(b.username);
  if (!username) return json({ error: 'bad username' }, 400);
  if (!b.password || String(b.password).length < 4) return json({ error: 'passwort zu kurz (min. 4)' }, 400);
  const rec = await putUser(env, username, String(b.password), b.role === 'user' ? 'user' : 'admin');
  return json({ ok: true, username: rec.username, role: rec.role });
}

async function handleUserDelete(request, env) {
  const s = await getSession(request, env);
  if (!s) return json({ error: 'unauthorized' }, 401);
  if (s.role !== 'admin') return json({ error: 'forbidden' }, 403);
  let b;
  try { b = await request.json(); } catch { return json({ error: 'bad json' }, 400); }
  const username = sanitizeUser(b.username);
  if (!username) return json({ error: 'bad username' }, 400);
  const target = await getUser(env, username);
  if (!target) return json({ ok: true }); // schon weg
  if (target.role === 'admin') {
    // letzten Admin nicht loeschen (sonst sperrt man sich aus)
    const admins = (await listUsers(env)).filter((u) => u.role === 'admin');
    if (admins.length <= 1) return json({ error: 'letzter Admin kann nicht geloescht werden' }, 400);
  }
  await env.DB.delete('user:' + username);
  return json({ ok: true });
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
  .pw { font-size:11px; font-weight:600; text-transform:uppercase; letter-spacing:.5px; padding:3px 9px; border-radius:999px; }
  .pw.an { color:#06110b; background:#ffcf5c; }
  .pw.aus { color:#ffb4b4; background:rgba(255,80,80,.14); }
  a.open { color:#7ab6ff; text-decoration:none; font-size:14px; word-break:break-all; }
  a.open:hover { text-decoration:underline; }
  .meta { color:#6b7688; font-size:12px; }
  .empty { text-align:center; color:#8b97ad; padding:60px 0; }
  footer { margin-top:30px; color:#55607a; font-size:12px; text-align:center; }
  .pulse { animation: pulse 2s infinite; }
  @keyframes pulse { 0%,100%{opacity:1} 50%{opacity:.55} }
  button { font: inherit; cursor:pointer; border:none; border-radius:9px; padding:8px 14px; font-weight:600;
           background:#2a3658; color:#e7ecf5; transition: background .15s, opacity .15s; }
  button:hover { background:#34426b; }
  button:disabled { opacity:.5; cursor:default; }
  button.pow { width:100%; }
  button.pow.toOff { background:rgba(255,80,80,.16); color:#ffb4b4; }
  button.pow.toOff:hover { background:rgba(255,80,80,.26); }
  button.pow.toOn { background:#38d27f; color:#06110b; }
  button.pow.toOn:hover { background:#53e091; }
  button.ghost { background:transparent; border:1px solid rgba(255,255,255,.14); }
  button.ghost:hover { background:rgba(255,255,255,.06); }
  input { font: inherit; background:rgba(255,255,255,.06); border:1px solid rgba(255,255,255,.12); color:#e7ecf5;
          border-radius:9px; padding:10px 12px; width:100%; }
  input:focus { outline:none; border-color:#7ab6ff; }
  .login { max-width:340px; margin:14vh auto 0; display:flex; flex-direction:column; gap:12px;
           background:rgba(255,255,255,.04); border:1px solid rgba(255,255,255,.08); border-radius:16px; padding:28px; }
  .login h1 { font-size:22px; text-align:center; }
  .err { color:#ffb4b4; font-size:13px; min-height:18px; text-align:center; }
  .switch { text-align:center; font-size:13px; color:#8b97ad; }
  .switch a { color:#7ab6ff; text-decoration:none; }
  .switch a:hover { text-decoration:underline; }
  .urole.pending { background:rgba(255,207,92,.16); color:#ffcf5c; }
  select { font: inherit; background:rgba(255,255,255,.06); border:1px solid rgba(255,255,255,.12); color:#e7ecf5;
           border-radius:9px; padding:10px 12px; }
  .panel { margin-top:34px; background:rgba(255,255,255,.03); border:1px solid rgba(255,255,255,.08);
           border-radius:14px; padding:18px 20px; }
  .panel h2 { font-size:16px; margin:0 0 14px; }
  .ulist { display:flex; flex-direction:column; gap:8px; margin-bottom:16px; }
  .urow { display:flex; align-items:center; gap:10px; font-size:14px; }
  .urole { font-size:11px; font-weight:600; text-transform:uppercase; letter-spacing:.5px; padding:2px 8px;
           border-radius:999px; background:rgba(255,255,255,.08); color:#c3ccdb; }
  .urole.admin { background:#ffcf5c; color:#06110b; }
  .uadd { display:grid; grid-template-columns: 1fr 1fr auto auto; gap:8px; align-items:center; }
  @media (max-width:560px){ .uadd { grid-template-columns: 1fr 1fr; } }
  .who { font-size:13px; color:#8b97ad; }
  .who b { color:#e7ecf5; }
</style>
</head>
<body>
<div class="wrap" id="root"><div class="empty">lade…</div></div>
<script>
let ME = null;

function esc(s){return String(s).replace(/[&<>"']/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;',"'":'&#39;'}[c]));}
function ago(iso){ if(!iso) return ''; const s=Math.max(0,(Date.now()-new Date(iso).getTime())/1000);
  if(s<90) return 'gerade eben'; if(s<3600) return Math.floor(s/60)+' Min'; if(s<86400) return Math.floor(s/3600)+' Std'; return Math.floor(s/86400)+' Tagen'; }

async function api(path, opts){ return fetch(path, Object.assign({cache:'no-store', headers:{'content-type':'application/json'}}, opts)); }

async function boot(){
  try {
    const r = await api('/api/me');
    if (r.ok) { ME = await r.json(); renderApp(); }
    else { ME = null; renderLogin(); }
  } catch(e){ renderLogin('Verbindungsfehler'); }
}

function renderLogin(err){
  document.getElementById('root').innerHTML =
    '<form class="login" id="lf">' +
      '<h1>TheoHak</h1>' +
      '<input id="u" placeholder="Benutzername" autocomplete="username" autofocus>' +
      '<input id="p" type="password" placeholder="Passwort" autocomplete="current-password">' +
      '<button type="submit">Anmelden</button>' +
      '<div class="err" id="le">' + (err?esc(err):'') + '</div>' +
      '<div class="switch">Noch kein Konto? <a href="#" id="toReg">Konto erstellen</a></div>' +
    '</form>';
  document.getElementById('toReg').addEventListener('click', (e) => { e.preventDefault(); renderRegister(); });
  document.getElementById('lf').addEventListener('submit', async (e) => {
    e.preventDefault();
    const le = document.getElementById('le'); le.textContent = '';
    const r = await api('/api/login', { method:'POST', body: JSON.stringify({
      username: document.getElementById('u').value, password: document.getElementById('p').value }) });
    if (r.ok) { ME = await r.json(); renderApp(); }
    else if (r.status === 403) { le.textContent = 'Konto wartet noch auf Freigabe durch einen Admin.'; }
    else { le.textContent = 'Benutzername oder Passwort falsch.'; }
  });
}

function renderRegister(){
  document.getElementById('root').innerHTML =
    '<form class="login" id="rf">' +
      '<h1>Konto erstellen</h1>' +
      '<input id="ru" placeholder="Benutzername" autocomplete="username" autofocus>' +
      '<input id="rp" type="password" placeholder="Passwort (min. 4 Zeichen)" autocomplete="new-password">' +
      '<button type="submit">Registrieren</button>' +
      '<div class="err" id="re"></div>' +
      '<div class="switch">Schon ein Konto? <a href="#" id="toLogin">Anmelden</a></div>' +
    '</form>';
  document.getElementById('toLogin').addEventListener('click', (e) => { e.preventDefault(); renderLogin(); });
  document.getElementById('rf').addEventListener('submit', async (e) => {
    e.preventDefault();
    const re = document.getElementById('re'); re.textContent = '';
    const r = await api('/api/signup', { method:'POST', body: JSON.stringify({
      username: document.getElementById('ru').value, password: document.getElementById('rp').value }) });
    if (r.ok) {
      document.getElementById('root').innerHTML =
        '<div class="login"><h1>Fast geschafft</h1>' +
        '<div class="sub" style="text-align:center;line-height:1.5">Dein Konto wurde erstellt und wartet auf die ' +
        'Freigabe durch einen Admin. Danach kannst du dich anmelden.</div>' +
        '<button id="back">Zurück zur Anmeldung</button></div>';
      document.getElementById('back').addEventListener('click', () => renderLogin());
    } else {
      const er = await r.json().catch(()=>({}));
      re.textContent = er.error || 'Registrierung fehlgeschlagen.';
    }
  });
}

function renderApp(){
  const admin = ME && ME.role === 'admin';
  document.getElementById('root').innerHTML =
    '<header>' +
      '<div><h1>Stream-PCs</h1><div class="sub">Live-Status aller Rechner</div></div>' +
      '<div style="text-align:right">' +
        '<div class="who">angemeldet als <b>' + esc(ME.username) + '</b>' + (admin?' · Admin':'') + '</div>' +
        '<button class="ghost" id="logout" style="margin-top:6px">Abmelden</button>' +
      '</div>' +
    '</header>' +
    '<div class="count" id="count">lade…</div>' +
    '<div id="list" class="grid"></div>' +
    '<div id="empty" class="empty" style="display:none">Noch keine PCs registriert.</div>' +
    (admin ? '<div class="panel" id="users"></div>' : '') +
    '<footer>aktualisiert sich automatisch · <span id="ts"></span></footer>';
  document.getElementById('logout').addEventListener('click', async () => {
    await api('/api/logout', { method:'POST' }); ME = null; renderLogin();
  });
  loadList();
  if (admin) loadUsers();
  clearInterval(window.__t); window.__t = setInterval(() => { loadList(); }, 10000);
}

async function loadList(){
  const admin = ME && ME.role === 'admin';
  try {
    const r = await api('/api/list');
    if (r.status === 401) { ME = null; clearInterval(window.__t); return renderLogin(); }
    const pcs = await r.json();
    const list = document.getElementById('list'); if (!list) return;
    const empty = document.getElementById('empty');
    const online = pcs.filter(p => p.online).length;
    document.getElementById('count').innerHTML = '<b>' + online + '</b> von ' + pcs.length + ' online';
    document.getElementById('ts').textContent = new Date().toLocaleTimeString('de-DE');
    if (!pcs.length) { list.innerHTML=''; empty.style.display='block'; return; }
    empty.style.display='none';
    list.innerHTML = pcs.map(p => {
      const on = p.online, aus = p.state === 'off';
      return '<div class="card">' +
        '<div class="row">' +
          '<span class="dot ' + (on?'on pulse':'off') + '"></span>' +
          '<span class="name">' + esc(p.name) + '</span>' +
          '<span class="badge ' + (on?'on':'off') + '">' + (on?'online':'offline') + '</span>' +
        '</div>' +
        '<div class="row">' +
          '<span class="pw ' + (aus?'aus':'an') + '">TheoHak ' + (aus?'aus':'an') + '</span>' +
        '</div>' +
        (on ? '<a class="open" href="' + p.url + '" target="_blank" rel="noopener">' + p.url.replace('https://','') + ' ↗</a>'
            : '<span class="meta">' + p.url.replace('https://','') + '</span>') +
        '<span class="meta">' + (on ? 'aktiv' : (p.conns_active_at ? 'zuletzt vor ' + ago(p.conns_active_at) : 'noch nie verbunden')) + '</span>' +
        (admin ? '<button class="pow ' + (aus?'toOn':'toOff') + '" data-n="' + esc(p.name) + '" data-s="' + (aus?'on':'off') + '">' +
                   (aus?'▶ Anschalten':'⏹ Ausschalten') + '</button>' : '') +
      '</div>';
    }).join('');
    if (admin) list.querySelectorAll('button.pow').forEach(btn => btn.addEventListener('click', async () => {
      btn.disabled = true;
      await api('/api/state', { method:'POST', body: JSON.stringify({ name: btn.dataset.n, state: btn.dataset.s }) });
      loadList();
    }));
  } catch(e) {
    const c = document.getElementById('count'); if (c) c.textContent = 'Fehler beim Laden';
  }
}

async function loadUsers(){
  const box = document.getElementById('users'); if (!box) return;
  let users = [];
  try { const r = await api('/api/users'); if (r.ok) users = (await r.json()).users || []; } catch(e){}
  const pending = users.filter(u => u.pending);
  const active = users.filter(u => !u.pending);
  box.innerHTML =
    (pending.length ?
      '<h2>Wartende Freigaben</h2>' +
      '<div class="ulist">' + pending.map(u =>
        '<div class="urow">' +
          '<span class="urole pending">wartet</span>' +
          '<span>' + esc(u.username) + '</span>' +
          '<button data-ok="' + esc(u.username) + '" style="margin-left:auto;padding:4px 10px">✓ Freigeben</button>' +
          '<button class="ghost" data-del="' + esc(u.username) + '" style="padding:4px 10px">Ablehnen</button>' +
        '</div>').join('') + '</div>'
      : '') +
    '<h2>Benutzer</h2>' +
    '<div class="ulist">' + active.map(u =>
      '<div class="urow">' +
        '<span class="urole ' + (u.role==='admin'?'admin':'') + '">' + esc(u.role) + '</span>' +
        '<span>' + esc(u.username) + '</span>' +
        '<button class="ghost" data-del="' + esc(u.username) + '" style="margin-left:auto;padding:4px 10px">Löschen</button>' +
      '</div>').join('') + '</div>' +
    '<form class="uadd" id="uf">' +
      '<input id="nu" placeholder="Benutzername" autocomplete="off">' +
      '<input id="np" type="password" placeholder="Passwort" autocomplete="new-password">' +
      '<select id="nr"><option value="user">user</option><option value="admin">admin</option></select>' +
      '<button type="submit">Anlegen</button>' +
    '</form>' +
    '<div class="err" id="ue"></div>';
  box.querySelectorAll('button[data-ok]').forEach(btn => btn.addEventListener('click', async () => {
    btn.disabled = true;
    const r = await api('/api/users/approve', { method:'POST', body: JSON.stringify({ username: btn.dataset.ok }) });
    if (!r.ok) { const e = await r.json().catch(()=>({})); document.getElementById('ue').textContent = e.error || 'Fehler'; }
    loadUsers();
  }));
  box.querySelectorAll('button[data-del]').forEach(btn => btn.addEventListener('click', async () => {
    if (!confirm('Benutzer "' + btn.dataset.del + '" löschen?')) return;
    const r = await api('/api/users/delete', { method:'POST', body: JSON.stringify({ username: btn.dataset.del }) });
    if (!r.ok) { const e = await r.json().catch(()=>({})); document.getElementById('ue').textContent = e.error || 'Fehler'; }
    loadUsers();
  }));
  document.getElementById('uf').addEventListener('submit', async (e) => {
    e.preventDefault();
    const ue = document.getElementById('ue'); ue.textContent = '';
    const r = await api('/api/users', { method:'POST', body: JSON.stringify({
      username: document.getElementById('nu').value, password: document.getElementById('np').value,
      role: document.getElementById('nr').value }) });
    if (r.ok) { loadUsers(); } else { const er = await r.json().catch(()=>({})); ue.textContent = er.error || 'Fehler'; }
  });
}

boot();
</script>
</body>
</html>`;

export default {
  async fetch(request, env) {
    const url = new URL(request.url);
    const p = url.pathname;
    const m = request.method;
    try {
      if (m === 'POST' && p === '/register') return await handleRegister(request, env);
      if (m === 'GET'  && p === '/api/state') return await handleGetState(request, env, url);
      if (m === 'POST' && p === '/api/state') return await handleSetState(request, env);
      if (m === 'POST' && p === '/api/auth') return await handleAuth(request, env, url);
      if (m === 'POST' && p === '/api/seed') return await handleSeed(request, env, url);
      if (m === 'POST' && p === '/api/signup') return await handleSignup(request, env);
      if (m === 'POST' && p === '/api/login') return await handleLogin(request, env);
      if (m === 'POST' && p === '/api/logout') return await handleLogout(request, env);
      if (m === 'GET'  && p === '/api/me') return await handleMe(request, env);
      if (m === 'GET'  && p === '/api/list') {
        const s = await getSession(request, env);
        if (!s) return json({ error: 'unauthorized' }, 401);
        return json(await listTunnels(env));
      }
      if ((m === 'GET' || m === 'POST') && p === '/api/users') return await handleUsers(request, env);
      if (m === 'POST' && p === '/api/users/delete') return await handleUserDelete(request, env);
      if (m === 'POST' && p === '/api/users/approve') return await handleUserApprove(request, env);
      if (p === '/' || p === '/index.html') {
        return new Response(PAGE, { headers: { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-store' } });
      }
      return new Response('not found', { status: 404 });
    } catch (e) {
      return json({ error: 'worker error', detail: String((e && e.message) || e) }, 500);
    }
  },
};
