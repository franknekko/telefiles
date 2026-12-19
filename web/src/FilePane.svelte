<script lang="ts">
  import { tr, loc } from './i18n'
  // The second page on the right in split view: one more folder to look into. Opening works as on the left;
  // dragging goes both ways (the moving itself is done by the left page, so the limits and checks are the same).
  import { untrack } from 'svelte'
  import * as T from './tg'
  import type { Folder, Item } from './tg'
  import Icon from './Icon.svelte'
  import { pill } from './pill'
  import PaperFolder from './PaperFolder.svelte'
  import FileIcon from './FileIcon.svelte'

  let { folders, rev, onopen, ondragitems, dragOver, dropTo, dropOn, leave, onfolder, onmenu }: {
    folders: Folder[]; rev: number; dropOn: number
    onmenu: (e: MouseEvent, it: Item) => void // the ⋯ menu of a file (the same as in the main list)
    onopen: (it: Item, list: Item[]) => void
    ondragitems: (items: Item[], folders: Folder[]) => void
    dragOver: (e: DragEvent, f: Folder) => void
    dropTo: (e: DragEvent, f: Folder) => void
    leave: () => void
    onfolder: (id: number) => void
  } = $props()

  let id = $state(Number(localStorage.getItem('tf.pane2') ?? 0))
  const here = $derived(folders.find((f) => f.id === id) ?? folders[0])
  const kids = (p: number | null) => folders.filter((f) => !f.saved && f.parent === p)
  const subs = $derived(!here ? [] : here.saved ? [...kids(here.id), ...kids(null)] : kids(here.id))
  const path = $derived.by(() => {
    const out: Folder[] = []
    let f: Folder | undefined = here
    while (f && out.length < 30) { out.unshift(f); if (f.saved) break; const p: number | null = f.parent; f = (p != null ? folders.find((x) => x.id === p) : undefined) ?? folders.find((x) => x.saved) }
    return out
  })
  let items = $state<Item[]>([])
  let last = 0, more = $state(true), busy = $state(false), token = 0

  // live, like the left page: changes in this folder show at once
  let live: any
  $effect(() => T.onChange((c) => {
    if (c.chat !== id && !(c.chat === here?.id)) return
    if (c.deleted) { const d = new Set(c.deleted); items = items.filter((x) => !x.ids.some((i) => d.has(i))); return }
    clearTimeout(live); live = setTimeout(() => untrack(reload), 600)
  }))
  function go(f: Folder) { id = f.id; localStorage.setItem('tf.pane2', String(f.id)) }
  const hereId = $derived(here?.id)
  $effect(() => { if (hereId != null) onfolder(hereId) })
  $effect(() => { const f = hereId; void rev; if (f != null) untrack(reload) }) // a new scan of the folders does not reload, a move does
  async function reload() { items = []; last = 0; more = true; busy = false; token++; await page() }
  async function page() {
    const f = here
    if (!f || busy || !more) return
    busy = true
    const t = token
    try {
      const r = await T.loadItems(f.id, last)
      if (t !== token) return
      items = [...items, ...r.items]; last = r.last; more = !r.done
    } catch { more = false } finally { busy = false }
  }
  function end(node: HTMLElement) {
    const io = new IntersectionObserver(([e]) => { if (e.isIntersecting) page() }, { rootMargin: '300px' })
    io.observe(node); return { destroy: () => io.disconnect() }
  }
  function drag(e: DragEvent, its: Item[], fs: Folder[]) {
    ondragitems(its, fs)
    e.dataTransfer!.effectAllowed = 'copyMove'
    e.dataTransfer!.setData('application/x-telefiles', String(its.length + fs.length))
  }
  const thumbs = new Map<string, Promise<string | null>>()
  function thumb(node: HTMLElement, it: Item) {
    const m = it.msgs.find((x) => x.media && (x.media.type === 'photo' || x.media.type === 'video' || (x.media as any).thumbnails?.length))
    if (!m) return
    const io = new IntersectionObserver(async ([e]) => {
      if (!e.isIntersecting) return
      io.disconnect()
      const k = `${it.chatId}-${m.id}`
      if (!thumbs.has(k)) thumbs.set(k, T.thumbUrl(m))
      const u = await thumbs.get(k)
      if (u) { node.style.backgroundImage = `url(${u})`; node.classList.add('has') }
    }, { rootMargin: '200px' })
    io.observe(node); return { destroy: () => io.disconnect() }
  }
  // columns like the left page: Name, Datum, Größe, Art – a click sorts (again: the other way round); on this device
  type Key = 'name' | 'date' | 'size' | 'kind'
  let sort = $state<{ key: Key; dir: 1 | -1 } | null>(JSON.parse(localStorage.getItem('tf.sort2') ?? 'null'))
  function sortBy(k: Key) {
    sort = sort?.key !== k ? { key: k, dir: k === 'date' || k === 'size' ? -1 : 1 } : sort.dir === (k === 'date' || k === 'size' ? -1 : 1) ? { key: k, dir: (-sort.dir) as 1 | -1 } : null
    localStorage.setItem('tf.sort2', JSON.stringify(sort))
  }
  const extOf = (n?: string) => (n && /\.([a-z0-9]{1,6})$/i.exec(n)?.[1]) || ''
  const kindOf = (it: Item) => it.kind === 'post' ? tr('Post') : (extOf(it.fileName) || extOf(it.title)).toUpperCase() || ({ photo: 'Foto', video: tr('Video'), audio: tr('Audio') } as Record<string, string>)[it.icon] || tr('Datei')
  const coll = new Intl.Collator(loc, { numeric: true, sensitivity: 'base' })
  const sorted = $derived.by(() => {
    const s = sort
    if (!s) return items
    const v = (it: Item): string | number => s.key === 'name' ? it.title : s.key === 'date' ? +it.date : s.key === 'size' ? (it.kind === 'post' ? -1 : it.size) : kindOf(it)
    return [...items].sort((a, b) => { const x = v(a), y = v(b); return s.dir * (typeof x === 'string' ? coll.compare(x, y as string) : x - (y as number)) })
  })
  const subsSorted = $derived(sort?.key === 'name' ? [...subs].sort((a, b) => sort!.dir * coll.compare(a.title, b.title)) : sort?.key === 'date' ? [...subs].sort((a, b) => sort!.dir * ((a.last ?? 0) - (b.last ?? 0))) : subs)
  // the same views as on the left: compact list, list with a second line, gallery with a size slider (on this device)
  type View = 'compact' | 'list' | 'gallery'
  let view = $state<View>((localStorage.getItem('tf.view2') as View) || 'compact')
  $effect(() => { localStorage.setItem('tf.view2', view) })
  let gal = $state(Number(localStorage.getItem('tf.gal2')) || 130)
  $effect(() => { localStorage.setItem('tf.gal2', String(gal)) })
  // column widths, draggable like on the left: the borders trade width between neighbours, Name keeps at least 120 px
  const COLS = { date: 96, size: 72, kind: 64 }
  let cols = $state<typeof COLS>({ ...COLS, ...JSON.parse(localStorage.getItem('tf.cols2') ?? '{}') })
  let paneW = $state(600)
  const colsFit = $derived.by(() => {
    const avail = paneW - 16 - 32 - 120 - 30 - 40
    const sum = cols.date + cols.size + cols.kind
    const f = avail > 0 && sum > avail ? avail / sum : 1
    return { date: Math.round(cols.date * f), size: Math.round(cols.size * f), kind: Math.round(cols.kind * f) }
  })
  function colDrag(e: PointerEvent, k: 'date' | 'size' | 'kind') {
    e.preventDefault(); e.stopPropagation(); getSelection()?.removeAllRanges()
    const h = e.currentTarget as HTMLElement, x0 = e.clientX, start = { ...colsFit }
    const name = h.closest('.th')!.querySelector('.n') as HTMLElement
    const room = name.getBoundingClientRect().width - 120, MIN = 44
    h.setPointerCapture(e.pointerId); document.body.classList.add('resizing')
    const move = (ev: PointerEvent) => {
      const dx = ev.clientX - x0
      if (k === 'date') { const d = Math.max(-room, Math.min(start.date - MIN, dx)); cols = { ...start, date: start.date - d } }
      else if (k === 'size') { const d = Math.max(MIN - start.date, Math.min(start.size - MIN, dx)); cols = { ...start, date: start.date + d, size: start.size - d } }
      else { const d = Math.max(MIN - start.size, Math.min(start.kind - MIN, dx)); cols = { ...start, size: start.size + d, kind: start.kind - d } }
    }
    const up = () => { h.removeEventListener('pointermove', move); document.body.classList.remove('resizing'); localStorage.setItem('tf.cols2', JSON.stringify(cols)) }
    h.addEventListener('pointermove', move); h.addEventListener('pointerup', up, { once: true }); h.addEventListener('pointercancel', up, { once: true })
  }
  function colsReset() { cols = { ...COLS }; localStorage.removeItem('tf.cols2') }
  const sub2 = (it: Item) => [date(it.date), it.kind === 'post' ? '' : T.fmtSize(it.size), kindOf(it)].filter(Boolean).join(' · ')
  const date = (d: Date) => {
    const now = new Date()
    if (d.toDateString() === now.toDateString()) return tr('Heute, ') + d.toLocaleTimeString(loc, { hour: '2-digit', minute: '2-digit' })
    return d.toLocaleDateString(loc, d.getFullYear() === now.getFullYear() ? { day: 'numeric', month: 'short' } : { day: 'numeric', month: 'short', year: 'numeric' })
  }
</script>

<div class="pane">
  <div class="bar">
  <nav class="crumbs" aria-label={tr('Pfad')}>
    {#each path as p, i (p.id)}
      {#if i}<Icon name="chevron" size={13} color="var(--muted2)" />{/if}
      <button class="crumb" class:cur={p.id === here?.id} class:dropOn={dropOn === p.id} onclick={() => go(p)} ondragover={(e) => dragOver(e, p)} ondragleave={leave} ondrop={(e) => dropTo(e, p)}>{p.title}</button>
    {/each}
  </nav>
  {#if view === 'gallery'}<label class="galSize" title={tr('Größe der Kacheln')}><input type="range" min="90" max="280" step="10" bind:value={gal} aria-label={tr('Größe der Kacheln')} /></label>{/if}
  <div class="views" role="radiogroup" aria-label={tr('Ansicht')} use:pill>
    {#each [['compact', 'rows', tr('Kompakte Liste')], ['list', 'list', tr('Liste')], ['gallery', 'grid', tr('Galerie')]] as [v, ic, label] (v)}
      <button role="radio" aria-checked={view === v} class:sel={view === v} onclick={() => (view = v as View)} aria-label={label} title={label}><Icon name={ic} size={15} /></button>
    {/each}
  </div>
  </div>
  <!-- svelte-ignore a11y_no_static_element_interactions (dropping on the empty area puts it into this folder) -->
  <div class="rows" class:list={view === 'list'} class:gallery={view === 'gallery'} bind:clientWidth={paneW} style:--gal="{gal}px" style:--wD="{colsFit.date}px" style:--wS="{colsFit.size}px" style:--wK="{colsFit.kind}px" ondragover={(e) => here && dragOver(e, here)} ondrop={(e) => here && dropTo(e, here)}>
    {#if view !== 'gallery' && (subs.length || items.length)}
      <div class="th">
        {#each [['name', tr('Name'), 'n'], ['date', tr('Datum'), 'd'], ['size', tr('Größe'), 's'], ['kind', tr('Art'), 'k']] as [k, label, cls] (k)}
          <button class={cls} class:on={sort?.key === k} onclick={() => sortBy(k as Key)} aria-label="Nach {label} sortieren" aria-pressed={sort?.key === k}>{label}{#if sort?.key === k}<span class="arrow">{sort.dir === 1 ? '▲' : '▼'}</span>{/if}{#if k !== 'name' && view === 'compact'}<span class="grip" role="presentation" title={tr('Ziehen: Spalte breiter oder schmaler (Doppelklick: zurücksetzen)')} onpointerdown={(e) => colDrag(e, k as 'date' | 'size' | 'kind')} onclick={(e) => e.stopPropagation()} ondblclick={(e) => { e.stopPropagation(); colsReset() }}></span>{/if}</button>
        {/each}
        <span class="dotsSlot"></span>
      </div>
    {/if}
    {#each subsSorted as f (f.id)}
      <div class="rw">
      <button class="r" data-fid={f.id} class:dropOn={dropOn === f.id} onclick={() => go(f)} draggable={!f.readOnly} ondragstart={(e) => drag(e, [], [f])}
        ondragover={(e) => dragOver(e, f)} ondragleave={leave} ondrop={(e) => dropTo(e, f)}>
        <span class="ic"><PaperFolder color={f.color} size={view === 'compact' ? 22 : view === 'list' ? 40 : Math.round(gal * 0.6)} last={f.last} seed={f.id} /></span><span class="n">{f.title}{#if view !== 'compact'}<small>{f.last ? date(new Date(f.last * 1000)) + ' · ' : ''}{tr('Ordner')}</small>{/if}</span><span class="d">{f.last ? date(new Date(f.last * 1000)) : ''}</span><span class="s">–</span><span class="k">{tr('Ordner')}</span>
      </button>
      <span class="dotsSlot"></span>
      </div>
    {/each}
    {#each sorted as it (it.key)}
      <div class="rw" oncontextmenu={(e) => { e.preventDefault(); onmenu(e, it) }} role="presentation">
      <button class="r" onclick={() => onopen(it, sorted)} draggable={!here?.readOnly} ondragstart={(e) => drag(e, [it], [])}>
        <span class="ic" use:thumb={it}><FileIcon name={it.fileName || it.title} kind={it.kind === 'post' ? 'post' : it.icon} size={view === 'compact' ? 22 : view === 'list' ? 40 : Math.round(gal * 0.5)} /></span><span class="n">{it.title}{#if view !== 'compact'}<small>{sub2(it)}</small>{/if}</span><span class="d">{date(it.date)}</span><span class="s">{it.kind === 'post' ? '–' : T.fmtSize(it.size)}</span><span class="k">{kindOf(it)}</span>
      </button>
      <button class="dots" onclick={(e) => onmenu(e, it)} aria-label={tr('Optionen für {0}', it.title)} title={tr('Optionen')}><Icon name="more" size={16} /></button>
      </div>
    {/each}
    {#if more}<div class="end" use:end>{#if busy}<div class="spinner small"></div>{/if}</div>{/if}
    {#if !busy && !more && !items.length && !subs.length}<p class="empty">{tr('Dieser Ordner ist leer.')}</p>{/if}
  </div>
</div>

<style>
  .pane { flex: 1; min-height: 0; display: flex; flex-direction: column; container-type: inline-size; }
  .bar { display: flex; align-items: center; gap: 8px; padding: 4px 12px 8px; }
  .crumbs { display: flex; align-items: center; gap: 2px; flex-wrap: wrap; flex: 1; min-width: 0; }
  .views { display: flex; gap: 2px; padding: 2px; background: var(--hover); border: 1px solid var(--line); border-radius: 8px; flex: none; }
  .views button { border: 0; background: none; box-shadow: none; width: 28px; height: 24px; min-height: 0; padding: 0; display: grid; place-items: center; border-radius: 6px; color: var(--muted); }
  .views button.sel { background: var(--card); color: var(--fg); box-shadow: 0 0 0 1px var(--line); }
  .galSize input { width: 90px; accent-color: var(--tint, #2e90fa); }
  .grip { position: absolute; left: -9px; top: -2px; bottom: -2px; width: 9px; cursor: col-resize; touch-action: none; }
  .grip::after { content: ''; position: absolute; left: 4px; top: 5px; bottom: 5px; width: 1px; background: var(--line); }
  .grip:hover::after, :global(body.resizing) .grip::after { width: 2px; left: 3.5px; background: var(--tint, #888); }
  .th button { position: relative; }
  .n small { display: block; font-size: 12px; color: var(--muted); overflow: hidden; text-overflow: ellipsis; }
  /* list: bigger icons and a second line, no columns */
  .list .r { min-height: 56px; gap: 12px; }
  .list .ic { width: 40px; height: 40px; border-radius: 6px; }
  .list .d, .list .s, .list .k, .list .th .d, .list .th .s, .list .th .k { display: none; }
  /* gallery: tiles */
  .gallery { display: grid !important; grid-template-columns: repeat(auto-fill, minmax(var(--gal), 1fr)); grid-auto-rows: max-content; gap: 10px; align-content: start; }
  .gallery .rw { position: relative; background: none !important; border: 1px solid var(--line); border-radius: 12px; overflow: hidden; }
  .gallery .rw:hover { background: var(--side) !important; }
  .gallery .r { flex-direction: column; align-items: stretch; gap: 6px; padding: 8px; }
  .gallery .ic { width: 100%; height: auto; aspect-ratio: 1; border-radius: 8px; background-color: var(--side); }
  .gallery .d, .gallery .s, .gallery .k, .gallery .dotsSlot { display: none; }
  .gallery .n { white-space: normal; }
  .gallery .dots { position: absolute; top: 6px; right: 6px; background: var(--card); box-shadow: var(--xs); }
  .gallery .end, .gallery .empty { grid-column: 1 / -1; }
  .crumb { border: 0; background: none; box-shadow: none; min-height: 28px; padding: 2px 6px; border-radius: 6px; color: var(--muted); font-size: 13px; }
  .crumb.cur { color: var(--fg); font-weight: 600; }
  .crumb:hover { background: var(--hover); }
  .rows { flex: 1; overflow: auto; padding: 0 8px 16px; display: flex; flex-direction: column; }
  .r { display: flex; align-items: center; gap: 10px; width: 100%; text-align: left; border: 0; background: none; box-shadow: none; min-height: 34px; padding: 4px 8px; border-radius: 8px; font-size: 13px; font-weight: 400; color: var(--fg); }
  .r:hover { background: var(--hover); }
  /* like Finder and the left page: no lines, every second row lightly shaded */
  .rw { display: flex; align-items: center; border-radius: 8px; }
  .rw:nth-child(even of .rw) { background: color-mix(in srgb, var(--fg) 3.5%, transparent); }
  .rw:hover { background: var(--hover); }
  .th { display: flex; align-items: center; gap: 10px; padding: 0 0 0 8px; height: 30px; border-bottom: 1px solid var(--line); margin-bottom: 4px; position: sticky; top: 0; background: var(--card); z-index: 1; flex: none; }
  .th button { border: 0; background: none; box-shadow: none; min-height: 24px; padding: 0; font-size: 12px; font-weight: 600; color: var(--muted); text-align: left; display: inline-flex; gap: 4px; align-items: center; border-radius: 4px; }
  .th button:hover, .th button.on { color: var(--fg); }
  .th .n { margin-left: 32px; } /* above the name, past the icon */
  .th .s { justify-content: flex-end; }
  .arrow { font-size: 9px; }
  .dotsSlot { flex: none; width: 30px; }
  .th .dotsSlot { width: 28px; } /* the rows have 8 px padding where the head has a 10 px gap */
  .k { width: var(--wK, 64px); flex: none; color: var(--muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  @container (max-width: 440px) { .k, .s { display: none !important; } }
  .rw .r:hover { background: none; }
  .rw .r { flex: 1; min-width: 0; width: auto; } /* leaves room for the ⋯ */
  .dots { flex: none; border: 0; background: none; box-shadow: none; width: 30px; height: 30px; min-height: 0; padding: 0; border-radius: 6px; display: grid; place-items: center; color: var(--muted); opacity: 0; }
  .rw:hover .dots, .dots:focus-visible { opacity: 1; }
  .dots:hover { background: var(--line); }
  @media (hover: none) { .dots { opacity: 1; } }
  .r.dropOn, .crumb.dropOn { background: color-mix(in srgb, #2e90fa 16%, transparent); box-shadow: inset 0 0 0 2px #2e90fa; }
  .ic { width: 22px; height: 22px; flex: none; display: grid; place-items: center; border-radius: 4px; background: center / cover no-repeat; }
  .ic:global(.has) > :global(*) { visibility: hidden; }
  .n { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .d { width: var(--wD, 96px); color: var(--muted); flex: none; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .s { width: var(--wS, 72px); text-align: right; color: var(--muted); flex: none; overflow: hidden; white-space: nowrap; }
  .end { min-height: 24px; display: grid; place-items: center; }
  .empty { text-align: center; color: var(--muted); }
</style>
