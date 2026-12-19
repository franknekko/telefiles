<script lang="ts">
  import { tr, loc } from './i18n'
  import { onDestroy, untrack } from 'svelte'
  import Icon from './Icon.svelte'
  import * as T from './tg'
  import { streamUrl, releaseStream } from './stream'
  import { openZip, isZipPart, type ZEntry } from './zip'
  import Paper, { splitHead } from './Paper.svelte'
  import type { Item } from './tg'

  let { item, onclose, onsave, quick = false, onstep }: { item: Item; onclose: () => void; onsave: (it: Item) => void; quick?: boolean; onstep?: (d: number) => void } = $props()
  const media = $derived(item.msgs.filter((m) => m.media && ['photo', 'video', 'audio', 'voice', 'document'].includes(m.media.type)))
  let idx = $state(0)
  let url = $state<string | null>(null)
  let type = $state('')
  let frac = $state(0)
  let err = $state('')
  let ctl: AbortController | null = null
  const LIMIT = 500_000_000 // shortcut: whole file in memory, no streaming; above this only "Herunterladen"

  // a ZIP (also one in several parts): its content list instead of a preview
  const isZip = $derived(media.length > 0 && media.every(isZipPart))
  let zip = $state<Awaited<ReturnType<typeof openZip>> | null>(null)
  let zq = $state('')
  let zbusy = $state('')
  $effect(() => { if (!isZip) return; zip = null; openZip(media).then((z) => (zip = z)).catch((e) => (err = e?.message ?? String(e))) })
  const zshown = $derived(zip ? zip.entries.filter((e) => !zq || e.name.toLowerCase().includes(zq.toLowerCase())).slice(0, 3000) : [])
  async function unzipOne(e: ZEntry) {
    if (!zip || zbusy) return
    zbusy = e.name
    try {
      const b = await zip.extract(e)
      const a = document.createElement('a')
      a.href = URL.createObjectURL(b); a.download = e.name.split('/').pop() || tr('Datei')
      a.click(); setTimeout(() => URL.revokeObjectURL(a.href), 60_000)
    } catch (x: any) { err = x?.message ?? String(x) }
    finally { zbusy = '' }
  }

  $effect(() => {
    const m = media[idx]
    untrack(() => { free(); ctl?.abort() }) // reading url here would restart the download when it arrives
    url = null; frac = 0; err = ''; type = ''; textBody = ''
    if (!m || isZip || paper) return
    const mime = T.mimeOf(m)
    if (/^(video|audio)\//.test(mime)) {
      const s = streamUrl(m)
      if (s) { type = mime; url = s; return } // plays at once, seeks anywhere, any size
    }
    const size = (m.media as any).fileSize ?? 0
    if (size > LIMIT) { err = tr('Zu groß für die Vorschau im Browser – bitte herunterladen.'); return }
    const c = (ctl = new AbortController())
    T.download(m, (f) => (frac = f), c.signal)
      .then((b) => { if (!c.signal.aborted) { type = b.type; url = URL.createObjectURL(b) } })
      .catch((e) => { if (!c.signal.aborted) err = e?.message ?? String(e) })
  })
  function free() { if (!url) return; url.startsWith('/stream/') ? releaseStream(url) : URL.revokeObjectURL(url) }
  onDestroy(() => { ctl?.abort(); free() })
  const text = $derived(item.kind === 'post' ? item.msgs.map((m) => m.text).filter(Boolean).join('\n\n') : '')
  const name = $derived(((media[idx]?.media as any)?.fileName as string) ?? '')
  const isText = $derived(/^text\//.test(type) || /\.(txt|md|json|csv|log)$/i.test(name))
  let textBody = $state('')
  $effect(() => { const u = url; if (u && isText && !u.startsWith('/stream/')) fetch(u).then((r) => r.text()).then((t) => { if (url === u) textBody = t.slice(0, 200_000) }) })
  // ---- video: the usual YouTube keys (as in the Mac's player window), and the place shared with the apps
  let video = $state<HTMLVideoElement>()
  let speedNote = $state('')
  const RATES = [0.25, 0.5, 0.75, 1, 1.25, 1.5, 1.75, 2]
  const vkey = $derived(media[idx] ? T.mediaKey(media[idx]) : undefined)
  // like Telegram: when the browser does not let a video start with sound by itself, it plays muted with a "Ton an" button
  // (otherwise it would stand still on its first picture); a failed piece of the stream is asked for again
  let mutedHint = $state(false)
  let retries = 0
  function start() {
    const v = video
    if (!v || !v.paused) return
    v.play().catch((e) => { if (e?.name === 'NotAllowedError' && v === video) { v.muted = true; mutedHint = true; v.play().catch(() => {}) } })
  }
  function unmute() { if (video) { video.muted = false; mutedHint = false; if (video.paused) video.play().catch(() => {}) } }
  function retry() {
    const v = video
    if (!v || !url || retries++ >= 3) return
    const t = v.currentTime
    v.load(); v.currentTime = t; start()
  }
  async function resume() {
    start()
    const v = video, k = vkey
    if (!v || !k) return
    const st = await T.listening(k)
    const mine = Number(localStorage.getItem('tf.pos.' + k) ?? 0)
    const pos = Math.max(st.pos, st.last ? 0 : mine)
    if (!st.done && pos > 5000 && v === video) { const away = Date.now() - st.last; v.currentTime = Math.max(5.001, (pos - (away > 86_400_000 ? 20_000 : away > 3_600_000 ? 10_000 : 3_000)) / 1000) }
  }
  function vsave(now = false) { const v = video; if (v && vkey && isFinite(v.duration) && v.duration > 60) T.saveListening(vkey, Math.round(v.currentTime * 1000), Math.round(v.duration * 1000), v.ended, now) }
  onDestroy(() => vsave(true))
  function videoKey(e: KeyboardEvent): boolean {
    const v = video
    if (!v || e.metaKey || e.ctrlKey || e.altKey) return false
    const seek = (d: number) => { v.currentTime = Math.max(0, Math.min((v.duration || 1e9) - 0.05, v.currentTime + d)) }
    const rate = (d: number) => { const i = Math.max(0, Math.min(RATES.length - 1, RATES.indexOf(v.playbackRate) + d)); v.playbackRate = RATES[i < 0 ? 3 : i]; speedNote = String(v.playbackRate).replace('.', ',') + '×'; setTimeout(() => (speedNote = ''), 900) }
    switch (e.key) {
      case ' ': case 'k': case 'K': v.paused ? v.play() : v.pause(); break
      case 'j': case 'J': seek(-10); break
      case 'l': case 'L': seek(10); break
      case 'ArrowLeft': seek(-5); break
      case 'ArrowRight': seek(5); break
      case 'f': case 'F': document.fullscreenElement ? document.exitFullscreen() : v.requestFullscreen?.(); break
      case 'm': case 'M': v.muted = !v.muted; break
      case '<': rate(-1); break
      case '>': rate(1); break
      case ',': if (v.paused) seek(-1 / 30); break
      case '.': if (v.paused) seek(1 / 30); break
      default:
        if (/^[0-9]$/.test(e.key) && isFinite(v.duration)) { v.currentTime = (v.duration * Number(e.key)) / 10; break }
        return false
    }
    e.preventDefault(); return true
  }
  // ---- a post with text: the page scrolls; the video then shrinks into a small player (at the top on the phone like Android,
  // in the corner on the computer) and plays on. Sideways swipe closes it, up = full screen; the same <video>, nothing restarts.
  const post = $derived(!!text)
  // a post with text and pictures/videos reads like a newspaper page (a video plays only when you click it)
  const paper = $derived(post && media.length > 0 && media.every((m) => m.media?.type === 'photo' || m.media?.type === 'video'))
  let stage = $state<HTMLElement>()
  let mini = $state(false)
  let shut = $state(false)
  // a post with a picture or video on a wide screen: the text on the left, the picture or video on the right
  let sw = $state(0)
  const side = $derived(post && media.length > 0 && !err && sw >= 760)
  let playing = $state(false)
  let dx = $state(0)
  const canPip = typeof document !== 'undefined' && 'pictureInPictureEnabled' in document && (document as any).pictureInPictureEnabled
  $effect(() => {
    const el = stage
    if (!el || !post || side) return // side by side the video stays in view, no small player
    const io = new IntersectionObserver(([e]) => { mini = e.intersectionRatio < 0.45; if (!mini) shut = false }, { threshold: [0, 0.45, 1] })
    io.observe(el)
    return () => io.disconnect()
  })
  $effect(() => { if (mini && shut) video?.pause() })
  function closeMini() { shut = true; video?.pause(); dx = 0 }
  function full() { video?.requestFullscreen?.() ?? (video as any)?.webkitEnterFullscreen?.() }
  function backUp() { stage?.scrollIntoView({ behavior: 'smooth', block: 'start' }) }
  let g: { x: number; y: number; id: number; moved: boolean } | null = null
  function gDown(e: PointerEvent) { if ((e.target as HTMLElement).closest('button')) return; g = { x: e.clientX, y: e.clientY, id: e.pointerId, moved: false }; (e.currentTarget as HTMLElement).setPointerCapture(e.pointerId) }
  function gMove(e: PointerEvent) {
    if (!g || e.pointerId !== g.id) return
    const x = e.clientX - g.x, y = e.clientY - g.y
    if (Math.abs(x) > 8 || Math.abs(y) > 8) g.moved = true
    if (Math.abs(x) > Math.abs(y)) dx = x
  }
  function gUp(e: PointerEvent) {
    if (!g || e.pointerId !== g.id) return
    const y = e.clientY - g.y, w = (e.currentTarget as HTMLElement).offsetWidth
    if (!g.moved) { video && (video.paused ? video.play() : video.pause()) }
    else if (Math.abs(dx) > w * 0.28) closeMini()
    else if (y < -56 && Math.abs(y) > Math.abs(dx)) full()
    dx = 0; g = null
  }
  function key(e: KeyboardEvent) {
    if ((e.target as HTMLElement)?.tagName === 'INPUT') return
    if (quick && !e.metaKey && !e.ctrlKey && !e.altKey) {
      // Quick Look: space closes, ↑↓ go to the other files, ←→ through an album first, then to the other files
      const album = media.length > 1
      if (e.key === ' ' || e.key === 'Escape') { e.preventDefault(); onclose(); return }
      if (e.key === 'ArrowUp' || e.key === 'ArrowDown') { e.preventDefault(); onstep?.(e.key === 'ArrowUp' ? -1 : 1); return }
      if (e.key === 'ArrowRight') { e.preventDefault(); album && idx < media.length - 1 ? idx++ : onstep?.(1); return }
      if (e.key === 'ArrowLeft') { e.preventDefault(); album && idx > 0 ? idx-- : onstep?.(-1); return }
    }
    if (type.startsWith('video/') && videoKey(e)) return
    if (e.key === 'Escape') onclose()
    if (e.key === 'ArrowRight' && idx < media.length - 1) idx++
    if (e.key === 'ArrowLeft' && idx > 0) idx--
  }
</script>

<svelte:window onkeydown={key} />

{#if quick}<div class="qlBg" role="presentation" onclick={onclose}></div>{/if}
<div class="viewer" class:quick role="dialog" aria-modal="true" aria-label={item.title}>
  <header>
    <button class="icon" onclick={onclose} aria-label={tr('Schließen')}><Icon name="close" /></button>
    <strong>{item.title}</strong>
    {#if media.length > 1 && !paper}<span class="count">{idx + 1} / {media.length}</span>{/if}
    {#if media.length}<button class="icon" onclick={() => onsave(item)} aria-label={tr('Herunterladen')} title={tr('Herunterladen')}><Icon name="download" /></button>{/if}
  </header>
  {#if paper}<div class="scroller post"><Paper {text} {media} /></div>
  {:else}
  <div class="scroller" class:post class:side bind:clientWidth={sw}>
  <div class="body" class:none={post && !media.length && !err} bind:this={stage}>
    {#if media.length > 1 && idx > 0}<button class="nav l" aria-label={tr('Vorheriges')} onclick={() => idx--}><Icon name="back" size={28} /></button>{/if}
    {#if err}<p class="msg">{err}</p>
    {:else if isZip}
      <div class="zip">
        {#if !zip}<div class="msg"><div class="spin"></div><span>{tr('Inhaltsverzeichnis wird gelesen …')}</span></div>
        {:else}
          <input type="search" placeholder={tr('{0} Dateien – suchen', zip.entries.length)} aria-label={tr('Im ZIP suchen')} bind:value={zq} />
          <div class="zlist">
            {#each zshown as e (e.name)}
              <button class="zrow" onclick={() => unzipOne(e)} disabled={!!zbusy} title={tr('Einzeln herunterladen')}>
                <span class="zn">{e.name}</span><span class="zs">{zbusy === e.name ? tr('lädt …') : T.fmtSize(e.size)}</span><Icon name="download" size={16} />
              </button>
            {/each}
          </div>
        {/if}
      </div>
    {:else if !media.length}<span></span>
    {:else if !url}<div class="msg"><progress max="1" value={frac}></progress><span>{Math.round(frac * 100)} %</span></div>
    {:else if type.startsWith('image/')}<img src={url} alt={item.title} />
    {:else if type.startsWith('video/')}
      {@const small = post && mini && !shut}
      <!-- svelte-ignore a11y_no_static_element_interactions (the gestures only add to the buttons of the small player) -->
      <div class="vwrap" class:mini={small} style:translate={small && dx ? `${dx}px 0` : null} style:opacity={small && dx ? String(Math.max(0.2, 1 - Math.abs(dx) / 400)) : null}
        onpointerdown={small ? gDown : undefined} onpointermove={small ? gMove : undefined} onpointerup={small ? gUp : undefined} onpointercancel={() => { g = null; dx = 0 }}>
        <!-- svelte-ignore a11y_media_has_caption --><video bind:this={video} src={url} controls={!small} autoplay playsinline onloadedmetadata={resume} oncanplay={start} onerror={retry} onplay={() => (playing = true)} onpause={() => { playing = false; vsave() }} onended={() => vsave(true)}></video>
        {#if small}
          <div class="mctl">
            <button onclick={() => (video?.paused ? video.play() : video?.pause())} aria-label={playing ? tr('Pause') : tr('Abspielen')} title={playing ? tr('Pause') : tr('Abspielen')}><Icon name={playing ? 'pause' : 'play'} size={16} fill /></button>
            <button onclick={backUp} aria-label={tr('Zurück nach oben')} title={tr('Zurück nach oben')}><Icon name="up" size={16} /></button>
            {#if canPip}<button onclick={() => (video as any)?.requestPictureInPicture?.()} aria-label={tr('Bild-in-Bild')} title={tr('Bild-in-Bild (auch außerhalb des Browsers)')}><Icon name="pip" size={16} /></button>{/if}
            <button onclick={full} aria-label={tr('Vollbild')} title={tr('Vollbild')}><Icon name="expand" size={16} /></button>
            <button onclick={closeMini} aria-label={tr('Video schließen')} title={tr('Video schließen')}><Icon name="close" size={16} /></button>
          </div>
        {/if}
      </div>
      {#if speedNote}<span class="speedNote">{speedNote}</span>{/if}
      {#if mutedHint}<button class="unmute" onclick={unmute}><Icon name="volume" size={18} />{tr('Ton einschalten')}</button>{/if}
    {:else if type.startsWith('audio/')}<audio src={url} controls autoplay></audio>
    {:else if type === 'application/pdf'}<iframe src={url} title={item.title}></iframe>
    {:else if isText}<pre>{textBody}</pre>
    {:else}<div class="msg"><Icon name={item.icon} size={48} /><p>{tr('Keine Vorschau für diese Datei.')}</p><button class="primary" onclick={() => onsave(item)}>{tr('Herunterladen')}</button></div>{/if}
    {#if media.length > 1 && idx < media.length - 1}<button class="nav r" aria-label={tr('Nächstes')} onclick={() => idx++}><Icon name="chevron" size={28} /></button>{/if}
  </div>
  {#if post && mini && !shut && type.startsWith('video/')}<div class="miniGap" aria-hidden="true"></div>{/if}
  {#if text}{@const sp = splitHead(text)}<div class="text">{#if post && sp.head}<h1 class="head">{sp.head}</h1>{sp.body.join('\n\n')}{:else}{text}{/if}</div>{/if}
  </div>
  {/if}
</div>

<style>
  .viewer { position: fixed; inset: 0; z-index: 30; background: var(--bg); display: flex; flex-direction: column; }
  /* Quick Look: a window over the list, not the whole screen */
  .qlBg { position: fixed; inset: 0; z-index: 29; background: rgb(0 0 0 / .18); }
  .viewer.quick { inset: auto; left: 50%; top: 50%; transform: translate(-50%, -50%); width: min(920px, 88vw); height: min(680px, 84vh); border: 1px solid var(--line); border-radius: 14px; overflow: hidden; box-shadow: 0 24px 64px rgb(0 0 0 / .28); animation: qlIn .14s ease-out; }
  @keyframes qlIn { from { opacity: 0; transform: translate(-50%, -50%) scale(.96); } }
  @media (prefers-reduced-motion: reduce) { .viewer.quick { animation: none; } }
  header { display: flex; align-items: center; gap: 8px; padding: 8px 12px; padding-top: max(8px, env(safe-area-inset-top)); border-bottom: 1px solid var(--line); }
  header strong { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .count { color: var(--muted); font-size: 13px; }
  .body { flex: 1; min-height: 0; position: relative; display: grid; grid-template: minmax(0, 1fr) / minmax(0, 1fr); place-items: center; padding: 8px; } /* a definite cell: tall videos and pictures shrink to fit instead of running off the screen */
  img, video { max-width: 100%; max-height: 100%; object-fit: contain; }
  iframe { width: 100%; height: 100%; border: 0; background: #fff; }
  pre { width: 100%; height: 100%; overflow: auto; margin: 0; padding: 12px; white-space: pre-wrap; font-size: 13px; }
  .msg { display: grid; justify-items: center; gap: 8px; color: var(--muted); }
  progress { width: 220px; accent-color: var(--primary); }
  .nav { position: absolute; top: 50%; transform: translateY(-50%); border-radius: 50%; width: 48px; height: 48px; padding: 0; display: grid; place-items: center; z-index: 1; }
  .nav.l { left: 12px; } .nav.r { right: 12px; }
  .unmute { position: absolute; left: 50%; bottom: 72px; transform: translateX(-50%); z-index: 2; display: flex; align-items: center; gap: 8px; border: 0; background: rgb(0 0 0 / .7); color: #fff; border-radius: 999px; padding: 8px 16px; font-weight: 600; box-shadow: none; }
  .speedNote { position: absolute; top: 24px; left: 50%; transform: translateX(-50%); background: rgb(0 0 0 / .7); color: #fff; padding: 6px 14px; border-radius: 999px; font-weight: 600; }
  .zip { width: min(900px, 100%); height: 100%; display: flex; flex-direction: column; gap: 8px; }
  .zlist { flex: 1; overflow: auto; }
  .zrow { width: 100%; display: flex; align-items: center; gap: 10px; border: 0; background: transparent; text-align: left; min-height: 40px; }
  .zn { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .zs { color: var(--muted); font-size: 13px; white-space: nowrap; }
  .spin { width: 24px; height: 24px; border: 3px solid var(--line); border-top-color: var(--primary); border-radius: 50%; animation: r .8s linear infinite; }
  @keyframes r { to { transform: rotate(360deg); } }
  .scroller { flex: 1; min-height: 0; display: flex; flex-direction: column; }
  .scroller.post { overflow: auto; display: block; }
  .scroller.post .body { height: min(70vh, 720px); }
  .scroller.post .body.none { display: none; } /* a post with only text: the text starts at the top */
  .scroller:not(.post) .body { flex: 1; }
  .scroller.post .text { max-height: none; overflow: visible; max-width: 760px; margin: 0 auto; font-size: 16px; line-height: 1.55; border-top: 0; padding: 20px 20px calc(40px + env(safe-area-inset-bottom)); }
  .vwrap { max-width: 100%; max-height: 100%; width: 100%; height: 100%; display: grid; place-items: center; }
  .vwrap video { width: 100%; height: 100%; object-fit: contain; display: block; background: #000; }
  .vwrap:not(.mini) { position: absolute; inset: 8px; }
  /* the small player: corner on the computer, at the top on the phone (as on Android) */
  .vwrap.mini { position: fixed; z-index: 31; right: 20px; bottom: 20px; width: min(380px, 40vw); height: auto; aspect-ratio: 16 / 9; background: #000; border-radius: 14px; overflow: hidden;
    box-shadow: 0 12px 40px rgb(0 0 0 / .35); touch-action: none; cursor: grab; animation: pop .18s ease-out; }
  .vwrap.mini video { object-fit: contain; pointer-events: none; }
  @media (max-width: 767px), (pointer: coarse) {
    .vwrap.mini { left: 10px; right: 10px; bottom: auto; top: calc(max(8px, env(safe-area-inset-top)) + 54px); width: auto; }
  }
  .miniGap { display: none; }
  @media (max-width: 767px), (pointer: coarse) { .miniGap { display: block; height: calc((100vw - 20px) * 9 / 16 + 8px); } }
  .mctl { position: absolute; top: 6px; right: 6px; display: flex; gap: 6px; opacity: 0; transition: opacity .15s; }
  .vwrap.mini:hover .mctl, .vwrap.mini:focus-within .mctl { opacity: 1; }
  @media (pointer: coarse) { .mctl { opacity: 1; } }
  .mctl button { width: 32px; height: 32px; min-height: 0; padding: 0; border: 0; border-radius: 50%; background: rgb(0 0 0 / .55); color: #fff; display: grid; place-items: center; box-shadow: none; }
  .mctl button:focus-visible { outline: 2px solid #fff; }
  @keyframes pop { from { opacity: 0; transform: scale(.92); } }
  @media (prefers-reduced-motion: reduce) { .vwrap.mini { animation: none; } }
  .head { font-size: clamp(24px, 3.2vw, 34px); line-height: 1.18; letter-spacing: -.01em; font-weight: 700; margin: 0 0 16px; text-wrap: balance; white-space: pre-line; color: var(--fg); }
  .scroller.post .text { color: var(--fg2); }
  /* side by side: text left (scrolls on its own), picture or video right, both the full height */
  .scroller.post.side { display: grid; grid-template-columns: minmax(300px, 1fr) minmax(0, 1.35fr); overflow: hidden; }
  .scroller.post.side .body { order: 2; height: auto; min-height: 0; background: var(--side, #f2f4f7); }
  .scroller.post.side .text { order: 1; overflow: auto; margin: 0; max-width: none; padding: 28px 28px calc(40px + env(safe-area-inset-bottom)); border-right: 1px solid var(--line); }
  .scroller.post.side .miniGap { display: none; }
  .text { max-height: 35%; overflow: auto; padding: 12px 16px calc(12px + env(safe-area-inset-bottom)); border-top: 1px solid var(--line); white-space: pre-wrap; }
</style>
