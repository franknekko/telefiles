// Anonymous statistics and error reports for the admin page (only in the build for Cloudflare: VITE_STATS=1).
// Sent: a hash of the Telegram user id (never the id, number or name), a random id of this browser, how long the app is
// in use, the platform and app version, and error messages / hangs. Never files, folder names, messages or contacts.
// Anyone can switch it off (Telefiles menu); it is then off on this device.
const ON = import.meta.env.VITE_STATS === '1'
const VERSION = (import.meta.env.VITE_VERSION as string | undefined) ?? 'dev'
let uid = ''
let active = 0
let lastInput = Date.now()
let queue: { k: string; m: string; d?: string; t: number }[] = []
const seen = new Map<string, number>()

export const statsOff = () => localStorage.getItem('tf.noStats') === '1'
export function setStatsOff(off: boolean) { off ? localStorage.setItem('tf.noStats', '1') : localStorage.removeItem('tf.noStats') }
export const statsAvailable = ON

function dev() {
  let d = localStorage.getItem('tf.dev')
  if (!d) { d = crypto.randomUUID().replace(/-/g, '').slice(0, 24); localStorage.setItem('tf.dev', d) }
  return d
}
function platform() {
  const ua = navigator.userAgent
  const os = /iPhone|iPad/.test(ua) ? 'iOS' : /Android/.test(ua) ? 'Android' : /Mac/.test(ua) ? 'macOS' : /Windows/.test(ua) ? 'Windows' : /Linux/.test(ua) ? 'Linux' : 'Andere'
  const br = /Edg\//.test(ua) ? 'Edge' : /Firefox\//.test(ua) ? 'Firefox' : /Chrome\//.test(ua) ? 'Chrome' : /Safari\//.test(ua) ? 'Safari' : 'Browser'
  const app = matchMedia('(display-mode: standalone)').matches ? ' App' : ''
  return `${os} ${br}${app}`
}

/** An error or a hang, at most once a minute per message. */
export function report(k: 'error' | 'hang' | 'flood' | 'stream', m: string, d?: string) {
  if (!ON || statsOff()) return
  m = m.replace(/\+?\d[\d\s-]{7,}\d/g, '…').slice(0, 300) // never a phone number, even inside a message
  const key = k + m
  if (Date.now() - (seen.get(key) ?? 0) < 60_000) return
  seen.set(key, Date.now())
  queue.push({ k, m, d: d?.slice(0, 2000), t: Date.now() })
  if (queue.length > 30) queue = queue.slice(-30)
}

function flush(beacon = false) {
  if (!ON || statsOff() || !uid) return
  const body = JSON.stringify({ uid, dev: dev(), v: VERSION, p: platform(), active: Math.round(active), ev: queue })
  if (!active && !queue.length) return
  active = 0; queue = []
  if (beacon && navigator.sendBeacon) navigator.sendBeacon('/api/e', new Blob([body], { type: 'application/json' }))
  else fetch('/api/e', { method: 'POST', body, headers: { 'content-type': 'application/json' }, keepalive: true }).catch(() => {})
}

/** After the login: from now on the time in use is counted (only while the page is visible and someone uses it). */
export async function startStats(userId: number) {
  if (!ON || uid) return
  const h = new Uint8Array(await crypto.subtle.digest('SHA-256', new TextEncoder().encode('telefiles:' + userId)))
  uid = [...h.slice(0, 12)].map((b) => b.toString(16).padStart(2, '0')).join('')
  for (const e of ['pointerdown', 'keydown', 'wheel', 'touchstart']) addEventListener(e, () => (lastInput = Date.now()), { passive: true, capture: true })
  setInterval(() => {
    const playing = [...document.querySelectorAll('video, audio')].some((m) => !(m as HTMLMediaElement).paused)
    if (document.visibilityState === 'visible' && (Date.now() - lastInput < 120_000 || playing)) active += 5
  }, 5000)
  setInterval(() => flush(), 60_000)
  addEventListener('visibilitychange', () => { if (document.visibilityState === 'hidden') flush(true) })
  addEventListener('error', (e) => report('error', String(e.message || e.error), String(e.error?.stack ?? `${e.filename}:${e.lineno}`)))
  addEventListener('unhandledrejection', (e) => report('error', String(e.reason?.message ?? e.reason), String(e.reason?.stack ?? '')))
  // the page freezing for more than 2 s
  try { new PerformanceObserver((l) => { for (const x of l.getEntries()) if (x.duration > 2000) report('hang', `Seite hing ${Math.round(x.duration / 100) / 10} s`, location.hash.replace(/\d+/g, '#')) }).observe({ type: 'longtask', buffered: true }) } catch { /* not in this browser */ }
  flush()
}
