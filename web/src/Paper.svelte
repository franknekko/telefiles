<script lang="ts" module>
  /** The headline (the first paragraph if it is short, else its first sentence) and the paragraphs after it. */
  export function splitHead(text: string): { head: string; body: string[] } {
    // channels fill empty lines with invisible characters (ㅤ, braille blank, zero-width): those lines are empty too
    text = text.replace(/^[\s\u3164\u2800\u115f\u1160\u200b-\u200d\ufeff]+$/gmu, '')
    let paras = text.split(/\n\s*\n/).map((p) => p.trim()).filter(Boolean)
    if (paras.length === 1 && paras[0].includes('\n')) paras = paras[0].split('\n').map((p) => p.trim()).filter(Boolean)
    let head = paras[0] ?? ''
    let body = paras.slice(1)
    if (head.length > 200) {
      const m = head.match(/^(.{20,200}?[.!?…])\s+(.*)$/s)
      if (m) { body = [m[2], ...body]; head = m[1] } else { body = [head, ...body]; head = '' }
    }
    return { head, body }
  }
</script>

<script lang="ts">
  import { tr, loc } from './i18n'
  // A post read like a newspaper page: the first paragraph as the headline, the rest as the article, and the pictures and
  // videos placed in the text by their shape – wide ones across the full width, tall ones and square ones beside the text,
  // left and right in turn. With little text the media stand in a column on the right instead (no holes in the page).
  import { onDestroy } from 'svelte'
  import Icon from './Icon.svelte'
  import * as T from './tg'
  import { streamUrl, releaseStream } from './stream'
  import type { Message } from '@mtcute/web'

  let { text, media }: { text: string; media: Message[] } = $props()

  const dur = (s: number) => `${Math.floor(s / 60)}:${String(Math.round(s % 60)).padStart(2, '0')}`
  const ratio = (m: Message) => { const d = m.media as any; return d?.width && d?.height ? d.width / d.height : 1.5 }
  const shape = (m: Message): 'wide' | 'tall' | 'square' => { const r = ratio(m); return r >= 1.25 ? 'wide' : r <= 0.8 ? 'tall' : 'square' }

  const parts = $derived(splitHead(text))
  const bodyChars = $derived(parts.body.join('').length)
  // little text next to several pictures: a column of media beside the text
  const column = $derived(media.length > 1 && bodyChars < 500 * media.length)
  // where each picture goes: after paragraph n (spread evenly), on which side
  const placed = $derived.by(() => {
    const P = parts.body.length
    let side = 0
    return media.map((m, k) => {
      const s = shape(m)
      const at = Math.floor((k * P) / Math.max(1, media.length))
      // one picture or video alone stands beside the text on the right, whatever its shape (wide ones a bit wider)
      const cls = s === 'wide' && media.length > 1 ? 'wide' : (side++ % 2 === 0 ? 'right' : 'left') + ' ' + (s === 'wide' ? 'wideSide' : s)
      return { m, k, at, cls }
    })
  })

  // pictures: the preview at once, then the full picture; videos: the preview until played (then they stream)
  let thumbs = $state<Record<number, string>>({})
  let full = $state<Record<number, string>>({})
  let playing = $state(-1)
  let zoom = $state<string | null>(null)
  const made: string[] = []
  $effect(() => {
    let gone = false
    ;(async () => {
      for (const [k, m] of media.entries()) {
        const t = await T.thumbUrl(m); if (gone) return
        if (t) { made.push(t); thumbs = { ...thumbs, [k]: t } }
      }
      for (const [k, m] of media.entries()) {
        if (m.media?.type !== 'photo') continue
        try { const b = await T.download(m, () => {}); if (gone) return; const u = URL.createObjectURL(b); made.push(u); full = { ...full, [k]: u } } catch { /* the preview stays */ }
      }
    })()
    return () => { gone = true }
  })
  let vurl = $state<string | null>(null)
  function play(k: number) {
    if (vurl) releaseStream(vurl)
    vurl = streamUrl(media[k]); playing = vurl ? k : -1
  }
  onDestroy(() => { made.forEach((u) => URL.revokeObjectURL(u)); if (vurl) releaseStream(vurl) })
</script>

{#snippet fig(p: { m: Message; k: number; cls: string })}
  <figure class={p.cls} style:aspect-ratio={playing === p.k ? null : String(ratio(p.m))}>
    {#if p.m.media?.type === 'video'}
      {#if playing === p.k && vurl}
        <!-- svelte-ignore a11y_media_has_caption --><video src={vurl} controls autoplay playsinline></video>
      {:else}
        <button class="pic" onclick={() => play(p.k)} aria-label={tr('Video abspielen')}>
          {#if thumbs[p.k]}<img src={thumbs[p.k]} alt="" />{/if}
          <span class="playBtn"><Icon name="play" size={26} fill /></span>
          {#if (p.m.media as any)?.duration}<span class="dur">{dur((p.m.media as any).duration)}</span>{/if}
        </button>
      {/if}
    {:else}
      <button class="pic" onclick={() => (zoom = full[p.k] ?? thumbs[p.k] ?? null)} aria-label={tr('Bild groß zeigen')}>
        {#if full[p.k] ?? thumbs[p.k]}<img src={full[p.k] ?? thumbs[p.k]} alt="" class:blur={!full[p.k]} />{/if}
      </button>
    {/if}
  </figure>
{/snippet}

<article class="paper" class:column>
  {#if parts.head}<h1>{parts.head}</h1>{/if}
  {#if column}
    <div class="cols">
      <div class="copy">{#each parts.body as para}<p>{para}</p>{/each}</div>
      <div class="stack">{#each placed as p (p.k)}{@render fig({ ...p, cls: 'stacked' })}{/each}</div>
    </div>
  {:else}
    <div class="flow">
      {#each placed.filter((p) => p.at === 0) as p (p.k)}{@render fig(p)}{/each}
      {#each parts.body as para, i}
        <p>{para}</p>
        {#each placed.filter((p) => p.at === i + 1) as p (p.k)}{@render fig(p)}{/each}
      {/each}
      {#each placed.filter((p) => p.at > parts.body.length) as p (p.k)}{@render fig(p)}{/each}
    </div>
  {/if}
</article>
{#if zoom}<button class="zoom" onclick={() => (zoom = null)} aria-label={tr('Schließen')}><img src={zoom} alt="" /></button>{/if}

<style>
  .paper { max-width: 900px; margin: 0 auto; padding: 24px 24px calc(48px + env(safe-area-inset-bottom)); }
  h1 { font-size: clamp(24px, 3.2vw, 34px); line-height: 1.18; letter-spacing: -.01em; font-weight: 700; margin: 0 0 18px; text-wrap: balance; white-space: pre-line; }
  p { margin: 0 0 14px; font-size: 16px; line-height: 1.6; white-space: pre-line; color: var(--fg2); }
  .flow { display: flow-root; }
  figure { margin: 4px 0 16px; border-radius: 10px; overflow: hidden; background: var(--hover); position: relative; }
  figure.wide { width: 100%; clear: both; }
  figure.right { float: right; margin-left: 22px; }
  figure.left { float: left; margin-right: 22px; }
  figure.tall { width: min(34%, 300px); }
  figure.square { width: min(44%, 380px); }
  figure.wideSide { width: min(48%, 520px); }
  .pic { all: unset; cursor: zoom-in; display: block; width: 100%; height: 100%; position: relative; }
  figure:has(.playBtn) .pic { cursor: pointer; }
  .pic:focus-visible { outline: 2px solid var(--primary); outline-offset: -2px; }
  img { display: block; width: 100%; height: 100%; object-fit: cover; }
  img.blur { filter: blur(6px); transform: scale(1.04); }
  video { display: block; width: 100%; max-height: 80vh; background: #000; }
  .playBtn { position: absolute; inset: 0; margin: auto; width: 58px; height: 58px; border-radius: 50%; background: rgb(0 0 0 / .55); color: #fff; display: grid; place-items: center; }
  .dur { position: absolute; right: 8px; bottom: 8px; background: rgb(0 0 0 / .6); color: #fff; font-size: 12px; padding: 2px 7px; border-radius: 6px; }
  .cols { display: grid; grid-template-columns: minmax(0, 1fr) minmax(0, 40%); gap: 24px; align-items: start; }
  .stack { display: grid; gap: 12px; }
  figure.stacked { margin: 0; width: 100%; }
  .zoom { all: unset; position: fixed; inset: 0; z-index: 40; background: rgb(0 0 0 / .88); display: grid; place-items: center; cursor: zoom-out; }
  .zoom img { max-width: 96vw; max-height: 94vh; width: auto; height: auto; object-fit: contain; }
  /* the phone: one column, every picture across the width (tall ones not taller than the screen) */
  @media (max-width: 640px) {
    .paper { padding: 16px 16px calc(40px + env(safe-area-inset-bottom)); }
    figure.right, figure.left { float: none; margin: 4px auto 16px; width: 100%; }
    figure.tall { width: auto; height: min(75vh, 560px); }
    .cols { grid-template-columns: 1fr; }
  }
</style>
