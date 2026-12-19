// The audio player at the bottom (like the Mac's AudioDock): the list it came from is the queue, a finished piece goes on with the next one,
// long pieces (over 4 min) get ±15/30 s and a speed. Place, waveform and loudness come from the store the apps share.
import * as T from './tg'
import { streamUrl, releaseStream } from './stream'
import type { Item } from './tg'
import type { Message } from '@mtcute/web'
import { tr } from './i18n'

export const SPEEDS = [1, 1.25, 1.5, 1.75, 2, 0.75]
export const audio = $state({
  cur: null as Item | null, queue: [] as Item[], playing: false, pos: 0, dur: 0, peaks: null as number[] | null, loading: false,
  speed: Number(localStorage.getItem('tf.speed') ?? 1) || 1, err: '',
})
let el: HTMLAudioElement | null = null
let url: string | null = null
let key: string | undefined
let token = 0

export const audioMsg = (it: Item): Message | undefined =>
  it.msgs.find((m) => m.media && (m.media.type === 'audio' || m.media.type === 'voice' || (m.media.type === 'document' && /^audio\//.test((m.media as any).mimeType ?? ''))))
export const isLong = () => audio.dur > 240
const idx = () => audio.queue.findIndex((x) => x.key === audio.cur?.key)
export const hasPrev = () => idx() > 0
export const hasNext = () => idx() >= 0 && idx() < audio.queue.length - 1

function player() {
  if (el) return el
  el = new Audio()
  el.preload = 'auto'
  el.ontimeupdate = () => { audio.pos = el!.currentTime; if (key && Math.floor(audio.pos) % 15 === 0) save() }
  el.ondurationchange = () => { if (isFinite(el!.duration)) audio.dur = el!.duration }
  el.onplay = () => (audio.playing = true)
  el.onpause = () => { audio.playing = false; save() }
  el.onended = () => { save(true); if (hasNext()) start(audio.queue[idx() + 1]); else audio.playing = false }
  el.onerror = () => { audio.err = tr('Kann nicht abgespielt werden.'); audio.loading = false }
  el.onplaying = () => (audio.loading = false)
  el.onwaiting = () => (audio.loading = true)
  return el
}
function save(ended = false) { if (key && audio.dur > 0) T.saveListening(key, Math.round(audio.pos * 1000), Math.round(audio.dur * 1000), ended) }

/** Plays [it]; the other audio files of [list] become the queue (the ones finished already are left out, as in the apps). */
export async function play(it: Item, list: Item[]) {
  const all = list.filter((x) => audioMsg(x))
  const done = await Promise.all(all.map(async (x) => { const k = T.mediaKey(audioMsg(x)!); return k ? (await T.listening(k)).done > 0 : false }))
  audio.queue = all.filter((x, i) => x.key === it.key || !done[i])
  if (!audio.queue.some((x) => x.key === it.key)) audio.queue = [it]
  start(it)
}

async function start(it: Item) {
  const t = ++token
  save()
  const p = player()
  p.pause()
  if (url) releaseStream(url)
  const m = audioMsg(it)
  if (!m) return
  audio.cur = it; audio.pos = 0; audio.dur = (m.media as any).duration ?? 0; audio.peaks = null; audio.err = ''; audio.loading = true
  key = T.mediaKey(m)
  url = streamUrl(m)
  if (!url) { url = URL.createObjectURL(await T.download(m, () => {})); if (t !== token) return } // shortcut: without the service worker the whole file first
  p.src = url
  const st = key ? await T.listening(key) : null
  if (t !== token) return
  if (st) {
    audio.peaks = st.peaks
    // the same loudness for everything (about -14 LUFS, as on the phone): only quieter, never louder
    p.volume = st.loud != null ? Math.min(1, 10 ** ((-14 - st.loud) / 20)) : 1
    const mine = Number(localStorage.getItem('tf.pos.' + key) ?? 0)
    const pos = Math.max(st.pos, st.last ? 0 : mine)
    if (!st.done && pos > 5000) {
      const away = Date.now() - st.last
      p.currentTime = Math.max(5.001, (pos - (away > 86_400_000 ? 20_000 : away > 3_600_000 ? 10_000 : 3_000)) / 1000) // a little before, like the apps
    }
  }
  p.playbackRate = audio.dur > 240 ? audio.speed : 1
  p.play().catch(() => (audio.loading = false))
  media(it)
  if (!audio.peaks && key) T.makePeaks(m, key).then((pk) => { if (t === token && pk) audio.peaks = pk }).catch(() => {})
}

export function toggle() { const p = player(); p.paused ? p.play() : p.pause() }
export function seekFrac(f: number) { const p = player(); if (audio.dur) p.currentTime = f * audio.dur }
export function skip(s: number) { const p = player(); p.currentTime = Math.max(0, Math.min(audio.dur || 1e9, p.currentTime + s)) }
export function next() { if (hasNext()) start(audio.queue[idx() + 1]) }
export function prev() { if (audio.pos > 5) skip(-audio.pos); else if (hasPrev()) start(audio.queue[idx() - 1]) }
export function setSpeed(v: number) { audio.speed = v; localStorage.setItem('tf.speed', String(v)); if (isLong()) player().playbackRate = v }
export function close() {
  save(); if (key) T.saveListening(key, Math.round(audio.pos * 1000), Math.round(audio.dur * 1000), false, true)
  token++; el?.pause(); if (el) el.removeAttribute('src'); if (url) releaseStream(url); url = null
  audio.cur = null; audio.queue = []; audio.playing = false
}

// lock screen, headphones, media keys
function media(it: Item) {
  if (!('mediaSession' in navigator)) return
  navigator.mediaSession.metadata = new MediaMetadata({ title: it.title, artist: 'Telefiles', artwork: [{ src: '/icon-512.png', sizes: '512x512', type: 'image/png' }] })
  const s = navigator.mediaSession
  s.setActionHandler('play', () => player().play())
  s.setActionHandler('pause', () => player().pause())
  s.setActionHandler('seekbackward', () => skip(-15))
  s.setActionHandler('seekforward', () => skip(30))
  s.setActionHandler('previoustrack', () => (isLong() ? skip(-15) : prev()))
  s.setActionHandler('nexttrack', () => (isLong() ? skip(30) : next()))
  s.setActionHandler('seekto', (d) => { if (d.seekTime != null) player().currentTime = d.seekTime })
}
addEventListener('pagehide', () => { if (key && audio.cur) T.saveListening(key, Math.round(audio.pos * 1000), Math.round(audio.dur * 1000), false, true) })
