// The page side of public/sw.js: answers the service worker's byte-range questions from Telegram.
import type { Message } from '@mtcute/web'
import { readRange, mimeOf } from './tg'
import { report } from './stats'

const streams = new Map<string, Message>()

export function registerStreaming() {
  if (!('serviceWorker' in navigator)) return
  navigator.serviceWorker.register('/sw.js').catch(() => {})
  navigator.serviceWorker.addEventListener('message', async (e) => {
    if (e.data?.t !== 'range') return
    const port = e.ports[0]
    const m = streams.get(e.data.id)
    if (!m) return port.postMessage({ error: 'gone' })
    const size = (m.media as any).fileSize ?? 0
    const want = e.data.end != null ? e.data.end - e.data.start + 1 : 2 << 20
    // the very first answer small (playback starts after one part), later ones up to 2 MB; 8 parts (4 MB) are read ahead
    const cap = e.data.start === 0 ? 512 * 1024 : 2 << 20
    try {
      const data = await readRange(m, e.data.start, Math.min(want, cap), e.data.dl ? 4 : 8)
      port.postMessage({ data: data.buffer, size, mime: mimeOf(m) }, [data.buffer])
    } catch (err: any) { console.warn('Telefiles stream', e.data.start, e.data.end, err); report('stream', String(err?.message ?? err), String(err?.stack ?? '')); port.postMessage({ error: err?.message ?? 'Fehler' }) }
  })
}

/** A URL the player can seek in, or null when the service worker is not in control (first visit: plain download then). */
export function streamUrl(m: Message): string | null {
  if (!navigator.serviceWorker?.controller) return null
  const id = crypto.randomUUID()
  streams.set(id, m)
  return '/stream/' + id
}
export function releaseStream(url: string) { streams.delete(url.slice(8)) }

/** A URL that downloads the whole file through the service worker (no copy in memory); null without one. */
export function downloadUrl(m: Message, name: string): string | null {
  const u = streamUrl(m)
  return u && `/dl/${u.slice(8)}?n=${encodeURIComponent(name)}`
}
