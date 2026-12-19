// Telefiles Web: plays videos and music while they load. The page fetches each requested byte range from Telegram.
// It also keeps the app itself (not your files) so it starts without network and instantly.
const SHELL = 'tf-shell-v3'
self.addEventListener('install', () => self.skipWaiting())
self.addEventListener('activate', (e) => e.waitUntil((async () => {
  for (const k of await caches.keys()) if (k !== SHELL) await caches.delete(k)
  await self.clients.claim()
})()))
self.addEventListener('fetch', (e) => {
  const url = new URL(e.request.url)
  if (url.origin !== location.origin || e.request.method !== 'GET') return
  // built files have their hash in the name: they never change
  if (url.pathname.startsWith('/assets/')) {
    e.respondWith(caches.open(SHELL).then(async (c) => (await c.match(e.request)) ?? fetch(e.request).then((r) => { if (r.ok) c.put(e.request, r.clone()); return r })))
    return
  }
  // the page itself: the newest from the network, the kept one when offline
  if (e.request.mode === 'navigate') {
    e.respondWith(fetch(e.request).then((r) => { if (r.ok) { const copy = r.clone(); caches.open(SHELL).then((c) => c.put('/', copy)) } return r }).catch(async () => (await caches.match('/')) ?? Response.error()))
    return
  }
  if (url.pathname.startsWith('/dl/')) { e.respondWith(whole(url.pathname.slice(4), url.searchParams.get('n') || 'Datei')); return }
  if (!url.pathname.startsWith('/stream/')) return
  e.respondWith((async () => {
    const client = (e.clientId && (await self.clients.get(e.clientId))) || (await self.clients.matchAll({ type: 'window' }))[0]
    if (!client) return new Response('', { status: 503 })
    const m = /bytes=(\d+)-(\d*)/.exec(e.request.headers.get('range') || '')
    const start = m ? Number(m[1]) : 0
    const end = m && m[2] ? Number(m[2]) : null
    const ch = new MessageChannel()
    const answer = new Promise((res) => { ch.port1.onmessage = (ev) => res(ev.data) })
    client.postMessage({ t: 'range', id: url.pathname.slice(8), start, end }, [ch.port2])
    const r = await answer
    if (r.error) return new Response(r.error, { status: 500 })
    if (start >= r.size) return new Response('', { status: 416, headers: { 'Content-Range': `bytes */${r.size}` } })
    return new Response(r.data, { status: 206, headers: {
      'Content-Type': r.mime, 'Content-Length': String(r.data.byteLength), 'Accept-Ranges': 'bytes',
      'Content-Range': `bytes ${start}-${start + r.data.byteLength - 1}/${r.size}`,
    } })
  })())
})

// a whole file as one download, fetched piece by piece from the page that knows it (any open Telefiles tab may)
function ask(client, id, start) {
  const ch = new MessageChannel()
  const answer = new Promise((res) => { ch.port1.onmessage = (ev) => res(ev.data) })
  client.postMessage({ t: 'range', id, start, end: start + (2 << 20) - 1, dl: 1 }, [ch.port2])
  return answer
}
async function whole(id, name) {
  let client = null, first = null
  for (const c of await self.clients.matchAll({ type: 'window' })) {
    const r = await ask(c, id, 0)
    if (!r.error) { client = c; first = r; break }
  }
  if (!first) return new Response('Diese Datei ist nicht mehr bereit. Bitte in Telefiles noch einmal ziehen oder herunterladen.', { status: 410 })
  const size = first.size
  let pos = first.data.byteLength
  const body = new ReadableStream({
    start(c) { c.enqueue(new Uint8Array(first.data)); if (pos >= size) c.close() },
    async pull(c) {
      const r = await ask(client, id, pos)
      if (r.error || !r.data.byteLength) return c.error(new Error(r.error || 'leer'))
      c.enqueue(new Uint8Array(r.data)); pos += r.data.byteLength
      if (pos >= size) c.close()
    },
  })
  return new Response(body, { headers: {
    'Content-Type': first.mime || 'application/octet-stream', 'Content-Length': String(size),
    'Content-Disposition': `attachment; filename*=UTF-8''${encodeURIComponent(name)}`,
  } })
}
