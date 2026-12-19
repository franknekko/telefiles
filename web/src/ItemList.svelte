<script lang="ts">
  import { tr, loc } from './i18n'
  // A list of files with everything the folder lists have: type filter, search, three views (compact, list, gallery),
  // sortable and resizable columns. Used for the files of a chat. Loading is done by the caller (more / busy / onmore).
  import * as T from './tg'
  import type { Item } from './tg'
  import Icon from './Icon.svelte'
  import { pill } from './pill'
  import FileIcon from './FileIcon.svelte'
  import { typeOf, CATS, type Cat } from './filetypes'

  let { items, more, busy, onmore, onopen, onmenu, ondrag, store, empty }: {
    items: Item[]; more: boolean; busy: boolean
    onmore: () => void // the next page (when the end of the list comes into view)
    onopen: (it: Item, list: Item[]) => void
    onmenu: (e: MouseEvent, it: Item) => void
    ondrag: (e: DragEvent, it: Item) => void
    store: string // where view, sort and column widths are kept on this device
    empty: string
  } = $props()

  const catOf = (it: Item) => typeOf(it.fileName || it.title, it.kind === 'post' ? 'post' : it.icon).cat
  const cats = $derived(CATS.filter(([c]) => c === 'all' || items.some((it) => catOf(it) === c)))
  let cat = $state<Cat | 'all'>('all')
  let q = $state('')

  type Key = 'name' | 'date' | 'size' | 'kind'
  const k = (s: string) => `tf.${store}.${s}`
  let sort = $state<{ key: Key; dir: 1 | -1 } | null>(JSON.parse(localStorage.getItem(k('sort')) ?? 'null'))
  function sortBy(key: Key) {
    const first = key === 'date' || key === 'size' ? -1 : 1
    sort = sort?.key !== key ? { key, dir: first } : sort.dir === first ? { key, dir: (-sort.dir) as 1 | -1 } : null
    localStorage.setItem(k('sort'), JSON.stringify(sort))
  }
  const extOf = (n?: string) => (n && /\.([a-z0-9]{1,6})$/i.exec(n)?.[1]) || ''
  const kindOf = (it: Item) => it.kind === 'post' ? tr('Post') : (extOf(it.fileName) || extOf(it.title)).toUpperCase() || ({ photo: 'Foto', video: tr('Video'), audio: tr('Audio') } as Record<string, string>)[it.icon] || tr('Datei')
  const coll = new Intl.Collator(loc, { numeric: true, sensitivity: 'base' })
  const shown = $derived.by(() => {
    const words = q.trim().toLowerCase().split(/\s+/).filter(Boolean)
    let list = items.filter((it) => (cat === 'all' || catOf(it) === cat) && words.every((w) => (it.title + ' ' + (it.fileName ?? '')).toLowerCase().includes(w)))
    const s = sort
    if (!s) return list
    const v = (it: Item): string | number => s.key === 'name' ? it.title : s.key === 'date' ? +it.date : s.key === 'size' ? (it.kind === 'post' ? -1 : it.size) : kindOf(it)
    return [...list].sort((a, b) => { const x = v(a), y = v(b); return s.dir * (typeof x === 'string' ? coll.compare(x, y as string) : x - (y as number)) })
  })

  type View = 'compact' | 'list' | 'gallery'
  let view = $state<View>((localStorage.getItem(k('view')) as View) || 'compact')
  $effect(() => { localStorage.setItem(k('view'), view) })
  let gal = $state(Number(localStorage.getItem(k('gal'))) || 130)
  $effect(() => { localStorage.setItem(k('gal'), String(gal)) })
  const COLS = { date: 96, size: 72, kind: 64 }
  let cols = $state<typeof COLS>({ ...COLS, ...JSON.parse(localStorage.getItem(k('cols')) ?? '{}') })
  let paneW = $state(600)
  const colsFit = $derived.by(() => {
    const avail = paneW - 16 - 32 - 120 - 30 - 40
    const sum = cols.date + cols.size + cols.kind
    const f = avail > 0 && sum > avail ? avail / sum : 1
    return { date: Math.round(cols.date * f), size: Math.round(cols.size * f), kind: Math.round(cols.kind * f) }
  })
  function colDrag(e: PointerEvent, c: 'date' | 'size' | 'kind') {
    e.preventDefault(); e.stopPropagation(); getSelection()?.removeAllRanges()
    const h = e.currentTarget as HTMLElement, x0 = e.clientX, start = { ...colsFit }
    const name = h.closest('.th')!.querySelector('.n') as HTMLElement
    const room = name.getBoundingClientRect().width - 120, MIN = 44
    h.setPointerCapture(e.pointerId); document.body.classList.add('resizing')
    const move = (ev: PointerEvent) => {
      const dx = ev.clientX - x0
      if (c === 'date') { const d = Math.max(-room, Math.min(start.date - MIN, dx)); cols = { ...start, date: start.date - d } }
      else if (c === 'size') { const d = Math.max(MIN - start.date, Math.min(start.size - MIN, dx)); cols = { ...start, date: start.date + d, size: start.size - d } }
      else { const d = Math.max(MIN - start.size, Math.min(start.kind - MIN, dx)); cols = { ...start, size: start.size + d, kind: start.kind - d } }
    }
    const up = () => { h.removeEventListener('pointermove', move); document.body.classList.remove('resizing'); localStorage.setItem(k('cols'), JSON.stringify(cols)) }
    h.addEventListener('pointermove', move); h.addEventListener('pointerup', up, { once: true }); h.addEventListener('pointercancel', up, { once: true })
  }
  function colsReset() { cols = { ...COLS }; localStorage.removeItem(k('cols')) }

  function end(node: HTMLElement) {
    const io = new IntersectionObserver(([e]) => { if (e.isIntersecting) onmore() }, { rootMargin: '300px' })
    io.observe(node); return { destroy: () => io.disconnect() }
  }
  const thumbs = new Map<string, Promise<string | null>>()
  function thumb(node: HTMLElement, it: Item) {
    const m = it.msgs.find((x) => x.media && (x.media.type === 'photo' || x.media.type === 'video' || (x.media as any).thumbnails?.length))
    if (!m) return
    const io = new IntersectionObserver(async ([e]) => {
      if (!e.isIntersecting) return
      io.disconnect()
      const key = `${it.chatId}-${m.id}`
      if (!thumbs.has(key)) thumbs.set(key, T.thumbUrl(m))
      const u = await thumbs.get(key)
      if (u) { node.style.backgroundImage = `url(${u})`; node.classList.add('has') }
    }, { rootMargin: '200px' })
    io.observe(node); return { destroy: () => io.disconnect() }
  }
  const date = (d: Date) => {
    const now = new Date()
    if (d.toDateString() === now.toDateString()) return tr('Heute, ') + d.toLocaleTimeString(loc, { hour: '2-digit', minute: '2-digit' })
    return d.toLocaleDateString(loc, d.getFullYear() === now.getFullYear() ? { day: 'numeric', month: 'short' } : { day: 'numeric', month: 'short', year: 'numeric' })
  }
  const sub2 = (it: Item) => [date(it.date), it.kind === 'post' ? '' : T.fmtSize(it.size), kindOf(it)].filter(Boolean).join(' · ')
</script>

<div class="il">
  <div class="bar">
    <label class="find"><Icon name="search" size={15} color="var(--muted2)" /><input type="search" placeholder={tr('In Dateien suchen')} aria-label={tr('In den Dateien suchen')} bind:value={q} /></label>
    {#if view === 'gallery'}<label class="galSize" title={tr('Größe der Kacheln')}><input type="range" min="90" max="280" step="10" bind:value={gal} aria-label={tr('Größe der Kacheln')} /></label>{/if}
    <div class="views" role="radiogroup" aria-label={tr('Ansicht')} use:pill>
      {#each [['compact', 'rows', tr('Kompakte Liste')], ['list', 'list', tr('Liste')], ['gallery', 'grid', tr('Galerie')]] as [v, ic, label] (v)}
        <button role="radio" aria-checked={view === v} class:sel={view === v} onclick={() => (view = v as View)} aria-label={label} title={label}><Icon name={ic} size={15} /></button>
      {/each}
    </div>
  </div>
  {#if cats.length > 2}
    <div class="cats" role="tablist" aria-label={tr('Dateityp')} use:pill>
      {#each cats as [c, label] (c)}<button role="tab" aria-selected={cat === c} class:sel={cat === c} onclick={() => (cat = c)}>{label}</button>{/each}
    </div>
  {/if}
  <div class="rows" class:list={view === 'list'} class:gallery={view === 'gallery'} bind:clientWidth={paneW} style:--gal="{gal}px" style:--wD="{colsFit.date}px" style:--wS="{colsFit.size}px" style:--wK="{colsFit.kind}px">
    {#if view !== 'gallery' && shown.length}
      <div class="th">
        {#each [['name', tr('Name'), 'n'], ['date', tr('Datum'), 'd'], ['size', tr('Größe'), 's'], ['kind', tr('Art'), 'k']] as [key, label, cls] (key)}
          <button class={cls} class:on={sort?.key === key} onclick={() => sortBy(key as Key)} aria-label={tr('Nach {0} sortieren', label)} aria-pressed={sort?.key === key}>{label}{#if sort?.key === key}<span class="arrow">{sort.dir === 1 ? '▲' : '▼'}</span>{/if}{#if key !== 'name' && view === 'compact'}<span class="grip" role="presentation" title={tr('Ziehen: Breite ändern (Doppelklick: zurücksetzen)')} onpointerdown={(e) => colDrag(e, key as 'date' | 'size' | 'kind')} onclick={(e) => e.stopPropagation()} ondblclick={(e) => { e.stopPropagation(); colsReset() }}></span>{/if}</button>
        {/each}
        <span class="dotsSlot"></span>
      </div>
    {/if}
    {#each shown as it (it.key)}
      <div class="rw" oncontextmenu={(e) => { e.preventDefault(); onmenu(e, it) }} role="presentation">
        <button class="r" onclick={() => onopen(it, shown)} draggable="true" ondragstart={(e) => ondrag(e, it)}>
          <span class="ic" use:thumb={it}><FileIcon name={it.fileName || it.title} kind={it.kind === 'post' ? 'post' : it.icon} size={view === 'compact' ? 22 : view === 'list' ? 40 : Math.round(gal * 0.5)} /></span><span class="n">{it.title}{#if view !== 'compact'}<small>{sub2(it)}</small>{/if}</span><span class="d">{date(it.date)}</span><span class="s">{it.kind === 'post' ? '–' : T.fmtSize(it.size)}</span><span class="k">{kindOf(it)}</span>
        </button>
        <button class="dots" onclick={(e) => onmenu(e, it)} aria-label={tr('Optionen für {0}', it.title)} title={tr('Optionen')}><Icon name="more" size={16} /></button>
      </div>
    {/each}
    {#if more}<div class="end" use:end>{#if busy}<div class="spinner small"></div>{/if}</div>{/if}
    {#if !busy && !more && !shown.length}<p class="empty">{items.length ? tr('Keine Treffer.') : empty}</p>{/if}
  </div>
</div>

<style>
  .il { flex: 1; min-height: 0; display: flex; flex-direction: column; container-type: inline-size; }
  .bar { display: flex; align-items: center; gap: 8px; padding: 0 12px 8px; }
  .find { flex: 1; min-width: 0; display: flex; align-items: center; gap: 8px; padding: 0 12px; border: 1px solid var(--line); border-radius: 999px; background: var(--card); }
  .find input { flex: 1; min-width: 0; border: 0; background: none; box-shadow: none; min-height: 32px; padding: 0; outline: none; font-size: 13px; }
  .views { display: flex; gap: 2px; padding: 2px; background: var(--hover); border: 1px solid var(--line); border-radius: 999px; flex: none; }
  .views button { border: 0; background: none; box-shadow: none; width: 30px; height: 26px; min-height: 0; padding: 0; display: grid; place-items: center; border-radius: 999px; color: var(--muted); }
  .views button.sel { color: var(--fg); }
  .galSize input { width: 90px; accent-color: var(--tint, #2e90fa); }
  .cats { display: flex; gap: 2px; padding: 3px; margin: 0 12px 8px; align-self: flex-start; max-width: calc(100% - 24px); overflow-x: auto; scrollbar-width: none; background: var(--hover); border: 1px solid var(--line); border-radius: 999px; flex: none; }
  .cats button { flex: none; border: 0; background: none; box-shadow: none; min-height: 28px; padding: 0 12px; font-size: 13px; font-weight: 600; color: var(--muted); border-radius: 999px; }
  .cats button.sel { color: var(--fg); }
  .grip { position: absolute; left: -9px; top: -2px; bottom: -2px; width: 9px; cursor: col-resize; touch-action: none; }
  .grip::after { content: ''; position: absolute; left: 4px; top: 5px; bottom: 5px; width: 1px; background: var(--line); }
  .grip:hover::after, :global(body.resizing) .grip::after { width: 2px; left: 3.5px; background: var(--tint, #888); }
  .th button { position: relative; }
  .n small { display: block; font-size: 12px; color: var(--muted); overflow: hidden; text-overflow: ellipsis; }
  .list .r { min-height: 56px; gap: 12px; }
  .list .ic { width: 40px; height: 40px; border-radius: 6px; }
  .list .d, .list .s, .list .k, .list .th .d, .list .th .s, .list .th .k { display: none; }
  .gallery { display: grid !important; grid-template-columns: repeat(auto-fill, minmax(var(--gal), 1fr)); grid-auto-rows: max-content; gap: 10px; align-content: start; }
  .gallery .rw { position: relative; background: none !important; border: 1px solid var(--line); border-radius: 12px; overflow: hidden; }
  .gallery .rw:hover { background: var(--side) !important; }
  .gallery .r { flex-direction: column; align-items: stretch; gap: 6px; padding: 8px; }
  .gallery .ic { width: 100%; height: auto; aspect-ratio: 1; border-radius: 8px; background-color: var(--side); }
  .gallery .d, .gallery .s, .gallery .k { display: none; }
  .gallery .n { white-space: normal; }
  .gallery .dots { position: absolute; top: 6px; right: 6px; background: var(--card); box-shadow: var(--xs); }
  .gallery .end, .gallery .empty { grid-column: 1 / -1; }
  .rows { flex: 1; overflow: auto; padding: 0 8px 16px; display: flex; flex-direction: column; }
  .r { display: flex; align-items: center; gap: 10px; width: 100%; text-align: left; border: 0; background: none; box-shadow: none; min-height: 34px; padding: 4px 8px; border-radius: 8px; font-size: 13px; font-weight: 400; color: var(--fg); }
  .rw { display: flex; align-items: center; border-radius: 8px; }
  .rw:nth-child(even of .rw) { background: color-mix(in srgb, var(--fg) 3.5%, transparent); }
  .rw:hover { background: var(--hover); }
  .th { display: flex; align-items: center; gap: 10px; padding: 0 0 0 8px; height: 30px; border-bottom: 1px solid var(--line); margin-bottom: 4px; position: sticky; top: 0; background: var(--card); z-index: 1; flex: none; }
  .th button { border: 0; background: none; box-shadow: none; min-height: 24px; padding: 0; font-size: 12px; font-weight: 600; color: var(--muted); text-align: left; display: inline-flex; gap: 4px; align-items: center; border-radius: 4px; }
  .th button:hover, .th button.on { color: var(--fg); }
  .th .n { margin-left: 32px; }
  .th .s { justify-content: flex-end; }
  .arrow { font-size: 9px; }
  .dotsSlot { flex: none; width: 28px; }
  .k { width: var(--wK, 64px); flex: none; color: var(--muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  @container (max-width: 440px) { .k, .s { display: none !important; } }
  .rw .r { flex: 1; min-width: 0; width: auto; }
  .dots { flex: none; border: 0; background: none; box-shadow: none; width: 30px; height: 30px; min-height: 0; padding: 0; border-radius: 6px; display: grid; place-items: center; color: var(--muted); opacity: 0; }
  .rw:hover .dots, .dots:focus-visible { opacity: 1; }
  .dots:hover { background: var(--line); }
  @media (hover: none) { .dots { opacity: 1; } }
  .ic { width: 22px; height: 22px; flex: none; display: grid; place-items: center; border-radius: 4px; background: center / cover no-repeat; }
  .ic:global(.has) > :global(*) { visibility: hidden; }
  .n { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .d { width: var(--wD, 96px); color: var(--muted); flex: none; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .s { width: var(--wS, 72px); text-align: right; color: var(--muted); flex: none; overflow: hidden; white-space: nowrap; }
  .end { min-height: 24px; display: grid; place-items: center; }
  .empty { text-align: center; color: var(--muted); }
</style>
