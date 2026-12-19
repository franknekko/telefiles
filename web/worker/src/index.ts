// Telefiles Web worker: serves the app, takes anonymous statistics and error reports, shows them on /admin.
interface Env { DB: D1Database; ASSETS: Fetcher; ADMIN_EMAIL?: string; ADMIN_KEY?: string; DEV?: string }

const json = (o: unknown, status = 200) => new Response(JSON.stringify(o), { status, headers: { 'content-type': 'application/json', 'cache-control': 'no-store' } })
const clip = (s: unknown, n: number) => (typeof s === 'string' ? s.slice(0, n) : null)
const DAY = 86_400_000

export default {
  async fetch(req: Request, env: Env): Promise<Response> {
    const url = new URL(req.url)
    if (url.pathname === '/api/e' && req.method === 'POST') return ingest(req, env)
    if (url.pathname === '/admin/login' && req.method === 'POST') return login(req, env)
    if (url.pathname === '/admin/logout') return new Response(null, { status: 303, headers: { location: '/admin', 'set-cookie': 'tf_admin=; Path=/admin; Max-Age=0; HttpOnly; Secure; SameSite=Strict' } })
    if (url.pathname === '/admin' || url.pathname.startsWith('/admin/')) {
      if (!(await isAdmin(req, env))) return url.pathname === '/admin' ? page(LOGIN_HTML) : new Response('Kein Zugang', { status: 403 })
      if (url.pathname === '/admin/api/stats') return json(await stats(env))
      if (url.pathname === '/admin/api/log') return errorLog(env, Number(url.searchParams.get('days')) || 7)
      return page(ADMIN_HTML)
    }
    return env.ASSETS.fetch(req)
  },
}

const page = (html: string, status = 200) => new Response(html, { status, headers: { 'content-type': 'text/html; charset=utf-8', 'cache-control': 'no-store', 'x-frame-options': 'DENY' } })
// /admin: either Cloudflare Access (its e-mail header) or the admin key (secret ADMIN_KEY) – the cookie holds a
// signature derived from the key, never the key itself
async function sig(key: string) {
  const k = await crypto.subtle.importKey('raw', new TextEncoder().encode(key), { name: 'HMAC', hash: 'SHA-256' }, false, ['sign'])
  return [...new Uint8Array(await crypto.subtle.sign('HMAC', k, new TextEncoder().encode('telefiles-admin-v1')))].map((b) => b.toString(16).padStart(2, '0')).join('')
}
function same(a: string, b: string) { if (a.length !== b.length) return false; let d = 0; for (let i = 0; i < a.length; i++) d |= a.charCodeAt(i) ^ b.charCodeAt(i); return d === 0 }
async function isAdmin(req: Request, env: Env) {
  if (env.DEV) return true
  const who = req.headers.get('cf-access-authenticated-user-email') ?? ''
  if (env.ADMIN_EMAIL && who && who.toLowerCase() === env.ADMIN_EMAIL.toLowerCase()) return true
  const c = /(?:^|;\s*)tf_admin=([0-9a-f]{64})/.exec(req.headers.get('cookie') ?? '')
  return !!(env.ADMIN_KEY && c && same(c[1], await sig(env.ADMIN_KEY)))
}
async function login(req: Request, env: Env) {
  const key = String((await req.formData().catch(() => null))?.get('key') ?? '').trim()
  if (!env.ADMIN_KEY || key.length < 20 || !same(await sig(key), await sig(env.ADMIN_KEY))) {
    await new Promise((r) => setTimeout(r, 1500)) // slows guessing down
    return page(LOGIN_HTML.replace('<!--err-->', '<p class="err">Falscher Schlüssel.</p>'), 401)
  }
  return new Response(null, { status: 303, headers: { location: '/admin', 'set-cookie': `tf_admin=${await sig(env.ADMIN_KEY)}; Path=/admin; Max-Age=2592000; HttpOnly; Secure; SameSite=Strict` } })
}
const LOGIN_HTML = `<!doctype html><html lang="de"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1"><meta name="robots" content="noindex">
<title>Telefiles – Admin</title><style>:root{--bg:#fff;--fg:#181d27;--mut:#717680;--line:#d5d7da}@media(prefers-color-scheme:dark){:root{--bg:#0c0e12;--fg:#f7f7f7;--mut:#94979c;--line:#373a41}}
body{margin:0;min-height:100vh;display:grid;place-items:center;font:15px/1.5 system-ui,-apple-system,sans-serif;background:var(--bg);color:var(--fg)}form{width:min(360px,90vw);display:grid;gap:12px}
h1{font-size:20px;margin:0}input{font:inherit;padding:10px 12px;border:1px solid var(--line);border-radius:8px;background:transparent;color:inherit}button{font:inherit;font-weight:600;padding:10px;border:0;border-radius:8px;background:#2aabee;color:#fff;cursor:pointer}
.err{color:#d92d20;margin:0}p{margin:0;color:var(--mut);font-size:13px}</style></head><body><form method="post" action="/admin/login">
<h1>Telefiles – Admin</h1><label for="k">Admin-Schlüssel</label><input id="k" name="key" type="password" autocomplete="current-password" required autofocus><!--err--><button>Anmelden</button><p>Du bleibst auf diesem Gerät 30 Tage angemeldet.</p></form></body></html>`

type Batch = { uid?: string; dev?: string; v?: string; p?: string; active?: number; ev?: { k: string; m: string; d?: string; t?: number }[] }
async function ingest(req: Request, env: Env) {
  const body = await req.text()
  if (body.length > 64_000) return json({ ok: false }, 413)
  let b: Batch
  try { b = JSON.parse(body) } catch { return json({ ok: false }, 400) }
  const uid = clip(b.uid, 32), dev = clip(b.dev, 32), v = clip(b.v, 20), p = clip(b.p, 40)
  if (!uid || !/^[0-9a-f]{16,32}$/.test(uid)) return json({ ok: false }, 400)
  const now = Date.now()
  const active = Math.max(0, Math.min(600, Math.round(Number(b.active) || 0))) // at most 10 min per report
  const st: D1PreparedStatement[] = [
    env.DB.prepare(`INSERT INTO users (uid, first_seen, last_seen, active_sec, platform, version) VALUES (?1, ?2, ?2, ?3, ?4, ?5)
      ON CONFLICT(uid) DO UPDATE SET last_seen = ?2, active_sec = active_sec + ?3, platform = coalesce(?4, platform), version = coalesce(?5, version)`).bind(uid, now, active, p, v),
    env.DB.prepare(`INSERT INTO days (uid, day, active_sec) VALUES (?1, ?2, ?3) ON CONFLICT(uid, day) DO UPDATE SET active_sec = active_sec + ?3`).bind(uid, Math.floor(now / DAY), active),
  ]
  for (const e of (b.ev ?? []).slice(0, 20)) {
    const k = clip(e.k, 12), m = clip(e.m, 300)?.replace(/\+?\d[\d\s-]{7,}\d/g, '…') ?? null // never a phone number
    if (!k || !m || !['error', 'hang', 'flood', 'stream'].includes(k)) continue
    st.push(env.DB.prepare('INSERT INTO events (ts, uid, dev, kind, msg, detail, version, platform) VALUES (?, ?, ?, ?, ?, ?, ?, ?)')
      .bind(Math.min(now, Number(e.t) || now), uid, dev, k, m, clip(e.d, 2000), v, p))
  }
  await env.DB.batch(st)
  // keep 90 days of reports
  if (Math.random() < 0.01) await env.DB.prepare('DELETE FROM events WHERE ts < ?').bind(now - 90 * DAY).run()
  return json({ ok: true })
}

// the error log as a text file: a summary first, then every report with its details (newest first) – to hand on for fixing
async function errorLog(env: Env, days: number) {
  days = Math.min(90, Math.max(1, days))
  const since = Date.now() - days * 86400000
  const top = (await env.DB.prepare('SELECT kind, msg, count(*) AS n, count(DISTINCT uid) AS users, max(ts) AS last FROM events WHERE ts > ? GROUP BY kind, msg ORDER BY n DESC').bind(since).all<any>()).results
  const rows = (await env.DB.prepare('SELECT ts, uid, kind, msg, detail, version, platform FROM events WHERE ts > ? ORDER BY ts DESC LIMIT 5000').bind(since).all<any>()).results
  const iso = (t: number) => new Date(t).toISOString().replace('T', ' ').slice(0, 19) + ' UTC'
  const out = [
    `Telefiles – Fehlerprotokoll der letzten ${days} Tage`, `Erstellt: ${iso(Date.now())} · ${rows.length} Meldungen · ${top.length} verschiedene`, '',
    '== Zusammenfassung (häufigste zuerst) ==',
    ...top.map((r) => `${String(r.n).padStart(5)}×  ${r.users} Nutzer  [${r.kind}]  ${r.msg}  (zuletzt ${iso(r.last)})`), '',
    '== Alle Meldungen (neueste zuerst) ==',
    ...rows.flatMap((r) => [`${iso(r.ts)}  [${r.kind}]  ${r.platform ?? '?'} ${r.version ?? '?'}  Nutzer ${String(r.uid).slice(0, 6)}`, `  ${r.msg}`, ...(r.detail ? String(r.detail).split('\n').map((l) => '    ' + l) : []), '']),
  ]
  const name = `telefiles-fehler-${new Date().toISOString().slice(0, 10)}-${days}d.txt`
  return new Response(out.join('\n'), { headers: { 'content-type': 'text/plain; charset=utf-8', 'content-disposition': `attachment; filename="${name}"`, 'cache-control': 'no-store' } })
}

async function stats(env: Env) {
  const now = Date.now(), today = Math.floor(now / DAY)
  const one = async (sql: string, ...a: unknown[]) => (await env.DB.prepare(sql).bind(...a).first<Record<string, number>>()) ?? {}
  const all = async (sql: string, ...a: unknown[]) => (await env.DB.prepare(sql).bind(...a).all()).results
  const [users, dau, wau, mau, perDay, newPerDay, platforms, versions, top, recent, avg] = await Promise.all([
    one('SELECT count(*) AS n, sum(active_sec) AS sec FROM users'),
    one('SELECT count(*) AS n FROM days WHERE day = ?', today),
    one('SELECT count(DISTINCT uid) AS n FROM days WHERE day > ?', today - 7),
    one('SELECT count(DISTINCT uid) AS n FROM days WHERE day > ?', today - 30),
    all('SELECT day, count(*) AS users, sum(active_sec) AS sec FROM days WHERE day > ? GROUP BY day ORDER BY day', today - 30),
    all('SELECT cast(first_seen / 86400000 AS INTEGER) AS day, count(*) AS n FROM users WHERE first_seen > ? GROUP BY day ORDER BY day', now - 30 * DAY),
    all('SELECT coalesce(platform, "?") AS p, count(*) AS n FROM users GROUP BY p ORDER BY n DESC LIMIT 12'),
    all('SELECT coalesce(version, "?") AS v, count(*) AS n FROM users WHERE last_seen > ? GROUP BY v ORDER BY n DESC LIMIT 8', now - 7 * DAY),
    all('SELECT kind, msg, count(*) AS n, count(DISTINCT uid) AS users, max(ts) AS last FROM events WHERE ts > ? GROUP BY kind, msg ORDER BY n DESC LIMIT 40', now - 14 * DAY),
    all('SELECT ts, uid, kind, msg, detail, version, platform FROM events ORDER BY ts DESC LIMIT 150'),
    one('SELECT avg(active_sec) AS sec FROM days WHERE day > ? AND active_sec > 0', today - 30),
  ])
  return { now, users, dau, wau, mau, perDay, newPerDay, platforms, versions, top, recent, avgDaySec: avg.sec ?? 0 }
}

const ADMIN_HTML = `<!doctype html><html lang="de"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Telefiles – Admin</title><style>
:root{--bg:#fff;--fg:#181d27;--mut:#717680;--line:#e9eaeb;--card:#fafafa;--acc:#2aabee;--bad:#d92d20}
@media(prefers-color-scheme:dark){:root{--bg:#0c0e12;--fg:#f7f7f7;--mut:#94979c;--line:#22262f;--card:#13161b}}
body{margin:0;font:14px/1.5 system-ui,-apple-system,sans-serif;background:var(--bg);color:var(--fg)}main{max-width:1180px;margin:0 auto;padding:24px}
h1{font-size:22px;margin:0 0 4px}h2{font-size:15px;margin:28px 0 10px}.mut{color:var(--mut)}
.kpis{display:grid;grid-template-columns:repeat(auto-fit,minmax(150px,1fr));gap:12px;margin-top:16px}
.kpi{border:1px solid var(--line);border-radius:12px;padding:12px 14px;background:var(--card)}.kpi b{display:block;font-size:24px;font-variant-numeric:tabular-nums}
.bars{display:flex;align-items:flex-end;gap:3px;height:120px;border-bottom:1px solid var(--line)}.bars div{flex:1;background:var(--acc);border-radius:3px 3px 0 0;min-height:1px;opacity:.85}
.bars div:hover{opacity:1}table{width:100%;border-collapse:collapse;font-size:13px}td,th{text-align:left;padding:6px 8px;border-bottom:1px solid var(--line);vertical-align:top}
th{color:var(--mut);font-weight:600}td.n{text-align:right;font-variant-numeric:tabular-nums}.k{font-size:11px;font-weight:700;text-transform:uppercase;padding:1px 6px;border-radius:5px;background:var(--line)}
.k.error{background:#fee4e2;color:var(--bad)}details pre{white-space:pre-wrap;font-size:12px;margin:6px 0 0;color:var(--mut)}.two{display:grid;grid-template-columns:1fr 1fr;gap:24px}@media(max-width:800px){.two{grid-template-columns:1fr}}
</style></head><body><main><h1>Telefiles – Admin</h1><p class="mut"><span id="when">lädt …</span> · <a href="/admin/logout" style="color:inherit">Abmelden</a></p><div class="kpis" id="kpis"></div>
<div class="two"><section><h2>Aktive Nutzer pro Tag (30 Tage)</h2><div class="bars" id="dau"></div></section><section><h2>Nutzungszeit pro Tag (Minuten)</h2><div class="bars" id="time"></div></section></div>
<div class="two"><section><h2>Plattformen</h2><table id="plat"></table></section><section><h2>Versionen (7 Tage)</h2><table id="ver"></table></section></div>
<h2>Häufigste Fehler und Hänger (14 Tage)</h2><p class="mut">Fehlerprotokoll herunterladen: <a href="/admin/api/log?days=1" style="color:inherit">letzter Tag</a> · <a href="/admin/api/log?days=7" style="color:inherit">7 Tage</a> · <a href="/admin/api/log?days=30" style="color:inherit">30 Tage</a> – die Datei kannst du Claude schicken.</p><table id="top"></table><h2>Letzte Meldungen</h2><table id="recent"></table></main>
<script>
const esc=s=>String(s??'').replace(/[&<>"]/g,c=>({'&':'&amp;','<':'&lt;','>':'&gt;','"':'&quot;'}[c]));
const t=ms=>new Date(ms).toLocaleString('de-DE',{dateStyle:'short',timeStyle:'short'});const min=s=>Math.round((s||0)/60);
function bars(el,rows,val,label){const max=Math.max(1,...rows.map(val));el.innerHTML=rows.map(r=>'<div title="'+esc(label(r))+'" style="height:'+(val(r)/max*100)+'%"></div>').join('')}
fetch('/admin/api/stats').then(r=>r.json()).then(s=>{
document.getElementById('when').textContent='Stand '+t(s.now)+' · anonym: keine Telefonnummern, Namen, Dateien oder Nachrichten';
const k=[['Nutzer gesamt',s.users.n||0],['Heute aktiv',s.dau.n||0],['7 Tage aktiv',s.wau.n||0],['30 Tage aktiv',s.mau.n||0],['Ø Minuten pro Tag',min(s.avgDaySec)],['Stunden gesamt',Math.round((s.users.sec||0)/3600)]];
document.getElementById('kpis').innerHTML=k.map(([a,b])=>'<div class="kpi"><span class="mut">'+a+'</span><b>'+b+'</b></div>').join('');
const d=x=>new Date(x*86400000).toLocaleDateString('de-DE',{day:'numeric',month:'short'});
const today=Math.floor(s.now/86400000);const by=Object.fromEntries(s.perDay.map(r=>[r.day,r]));const days=[...Array(30)].map((_,i)=>by[today-29+i]??{day:today-29+i,users:0,sec:0});
bars(document.getElementById('dau'),days,r=>r.users,r=>d(r.day)+': '+r.users+' Nutzer');
bars(document.getElementById('time'),days,r=>r.sec,r=>d(r.day)+': '+min(r.sec)+' min');
document.getElementById('plat').innerHTML='<tr><th>Plattform</th><th>Nutzer</th></tr>'+s.platforms.map(r=>'<tr><td>'+esc(r.p)+'</td><td class="n">'+r.n+'</td></tr>').join('');
document.getElementById('ver').innerHTML='<tr><th>Version</th><th>Nutzer</th></tr>'+s.versions.map(r=>'<tr><td>'+esc(r.v)+'</td><td class="n">'+r.n+'</td></tr>').join('');
document.getElementById('top').innerHTML='<tr><th>Art</th><th>Meldung</th><th>Anzahl</th><th>Nutzer</th><th>Zuletzt</th></tr>'+s.top.map(r=>'<tr><td><span class="k '+esc(r.kind)+'">'+esc(r.kind)+'</span></td><td>'+esc(r.msg)+'</td><td class="n">'+r.n+'</td><td class="n">'+r.users+'</td><td>'+t(r.last)+'</td></tr>').join('')||'<tr><td>Keine</td></tr>';
document.getElementById('recent').innerHTML='<tr><th>Zeit</th><th>Art</th><th>Meldung</th><th>Nutzer</th><th>Gerät</th></tr>'+s.recent.map(r=>'<tr><td>'+t(r.ts)+'</td><td><span class="k '+esc(r.kind)+'">'+esc(r.kind)+'</span></td><td>'+esc(r.msg)+(r.detail?'<details><summary class="mut">Details</summary><pre>'+esc(r.detail)+'</pre></details>':'')+'</td><td class="mut">'+esc(String(r.uid).slice(0,6))+'</td><td class="mut">'+esc(r.platform)+' '+esc(r.version)+'</td></tr>').join('');
}).catch(e=>{document.getElementById('when').textContent='Fehler: '+e});
</script></body></html>`
