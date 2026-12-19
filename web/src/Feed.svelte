<script lang="ts">
  import { tr, loc } from './i18n'
  // Kanäle: the channels you follow as one feed, newest post first (like the Android and Mac apps). What you see is marked read.
  import * as T from './tg'
  import Icon from './Icon.svelte'
  import { pill } from './pill'
  import FileIcon from './FileIcon.svelte'
  import { onMount } from 'svelte'

  let { onopen, onsave, oncopy, onmenu, ondragitems }: { onopen: (it: T.FeedPost, list: T.FeedPost[]) => void; onsave: (it: T.Item) => void; oncopy: (it: T.Item) => void
    onmenu: (e: MouseEvent, it: T.Item) => void; ondragitems: (items: T.Item[]) => void } = $props()
  // a post dragged onto a folder (any page, the other half too) is copied there; the channel keeps it
  function dragPost(e: DragEvent, it: T.FeedPost) {
    if ((e.target as HTMLElement).closest?.('a')) return
    ondragitems([it])
    e.dataTransfer!.effectAllowed = 'copy'
    e.dataTransfer!.setData('application/x-telefiles', '1')
    e.dataTransfer!.setData('text/plain', it.title)
  }

  let srcs = $state<T.FeedSrc[]>([])
  let posts = $state<T.FeedPost[]>([])
  let unreadOnly = $state(localStorage.getItem('tf.feedAll') !== '1') // "Neu" or "Alle", also after reloading
  $effect(() => { localStorage.setItem('tf.feedAll', unreadOnly ? '0' : '1') })
  let loading = $state(true)
  let err = $state('')
  let hiddenN = $state(T.feedHiddenCount())
  // counted from the posts shown: Telegram also counts service messages ("video chat started"), which the feed leaves out
  const unreadTotal = $derived(unreadOnly ? posts.length : 0)
  const unreadChans = $derived(new Set(posts.map((p) => p.chatId)).size)

  async function load() {
    loading = true; err = ''
    try { srcs = await T.feedSources(); posts = await T.feedPosts(srcs, unreadOnly); hasMore = T.feedHasMore() }
    catch (e: any) { err = e?.message ?? String(e) }
    finally { loading = false }
  }
  onMount(load)
  // "Alle" with Telegram's feed: older posts while scrolling
  let hasMore = $state(false), moreBusy = false
  async function more() {
    if (moreBusy || !hasMore) return
    moreBusy = true
    try { const have = new Set(posts.map((p) => p.key)); posts = [...posts, ...(await T.feedMore()).filter((p) => !have.has(p.key))]; hasMore = T.feedHasMore() }
    catch { hasMore = false } finally { moreBusy = false }
  }
  function end(node: HTMLElement) {
    const io = new IntersectionObserver(([e]) => { if (e.isIntersecting) more() }, { rootMargin: '600px' })
    io.observe(node); return { destroy: () => io.disconnect() }
  }

  // read: a post that stayed on screen for a moment
  const readUpTo = new Map<number, number>()
  function seen(node: HTMLElement, it: T.FeedPost) {
    let t: any
    const io = new IntersectionObserver(([e]) => {
      clearTimeout(t)
      if (e.isIntersecting) t = setTimeout(() => {
        io.disconnect()
        const max = Math.max(...it.ids)
        if ((readUpTo.get(it.chatId) ?? 0) >= max) return
        readUpTo.set(it.chatId, max)
        const s = srcs.find((x) => x.id === it.chatId)
        if (s && max > s.lastRead) { s.unread = Math.max(0, s.unread - it.ids.length); s.lastRead = max; srcs = [...srcs] }
        T.markFeedRead(it.chatId, max)
      }, 1200)
    }, { threshold: 0.6 })
    io.observe(node)
    return { destroy: () => { clearTimeout(t); io.disconnect() } }
  }
  async function allRead() {
    for (const s of srcs.filter((x) => x.unread > 0)) {
      const newest = posts.filter((p) => p.chatId === s.id).flatMap((p) => p.ids)
      T.markFeedRead(s.id, newest.length ? Math.max(...newest) : 0)
      s.unread = 0
    }
    srcs = [...srcs]
  }
  function hide(it: T.FeedPost) {
    if (!confirm(tr('„{0}“ nicht mehr im Feed zeigen? Der Kanal bleibt in Telegram; zurückholen kannst du ihn unten im Feed.', it.channel))) return
    T.hideFeedChannel(it.chatId); hiddenN++
    posts = posts.filter((p) => p.chatId !== it.chatId); srcs = srcs.filter((s) => s.id !== it.chatId)
  }

  const thumbs = new Map<string, Promise<string | null>>()
  function thumb(node: HTMLElement, m: T.Item['msgs'][number]) {
    const io = new IntersectionObserver(async ([e]) => {
      if (!e.isIntersecting) return
      io.disconnect()
      const k = `${m.chat.id}-${m.id}`
      if (!thumbs.has(k)) thumbs.set(k, T.thumbUrl(m))
      const u = await thumbs.get(k)
      if (u) node.style.backgroundImage = `url(${u})`
    }, { rootMargin: '400px' })
    io.observe(node)
    return { destroy: () => io.disconnect() }
  }
  const visual = (m: T.Item['msgs'][number]) => m.media?.type === 'photo' || m.media?.type === 'video' || (m.media as any)?.type === 'animation'
  const when = (d: Date) => {
    const now = new Date()
    const time = d.toLocaleTimeString(loc, { hour: '2-digit', minute: '2-digit' })
    if (d.toDateString() === now.toDateString()) return time
    return d.toLocaleDateString(loc, { day: 'numeric', month: 'short', ...(d.getFullYear() !== now.getFullYear() ? { year: 'numeric' } : {}) }) + ', ' + time
  }
  const hue = (id: number) => (Math.abs(id) * 47) % 360
  let open = $state(new Set<string>())
</script>

<div class="feed">
  <div class="fhead">
    <p class="count">{loading ? tr('Lädt …') : unreadOnly ? (unreadTotal ? (unreadChans === 1 ? tr('{0} neue Posts in 1 Kanal', unreadTotal) : tr('{0} neue Posts in {1} Kanälen', unreadTotal, unreadChans)) : tr('Alles gelesen')) : tr('Die neuesten Posts aus {0} Kanälen', srcs.length)}</p>
    <div class="tabs" role="radiogroup" aria-label={tr('Welche Posts')} use:pill>
      <button role="radio" aria-checked={unreadOnly} class:sel={unreadOnly} onclick={() => { unreadOnly = true; load() }}>{tr('Neue')}</button>
      <button role="radio" aria-checked={!unreadOnly} class:sel={!unreadOnly} onclick={() => { unreadOnly = false; load() }}>{tr('Alle')}</button>
    </div>
    <button class="btn" onclick={load} disabled={loading}><Icon name="refresh" size={16} />{tr('Neu laden')}</button>
    {#if unreadOnly && unreadTotal}<button class="btn" onclick={allRead}>{tr('Alle als gelesen')}</button>{/if}
  </div>
  {#if err}<p class="err">{err}</p>{/if}
  {#if loading}<div class="spinner"></div>{/if}
  {#each posts as it (it.key)}
    {@const vis = it.msgs.filter((m) => m.media && visual(m))}
    {@const files = it.msgs.filter((m) => m.media && !visual(m) && m.media.type !== 'webpage')}
    {@const text = it.msgs.map((m) => m.text).filter(Boolean).join('\n\n')}
    <article class="post" use:seen={it} draggable="true" ondragstart={(e) => dragPost(e, it)} oncontextmenu={(e) => { e.preventDefault(); onmenu(e, it) }}
      ondblclick={(e) => { if ((e.target as HTMLElement).closest('button, a, video, audio')) return; getSelection()?.removeAllRanges(); onopen(it, posts) }}>
      <header>
        <span class="av" style="background: hsl({hue(it.chatId)} 55% 62%)">{it.channel.trim().charAt(0).toUpperCase()}</span>
        <span class="who"><strong>{it.channel}</strong><span>{when(it.date)}</span></span>
        {#if it.username}<a class="icon" href="https://t.me/{it.username}/{it.ids[0]}" target="_blank" rel="noopener" title={tr('In Telegram öffnen')} aria-label={tr('In Telegram öffnen')}><Icon name="share" size={16} /></a>{/if}
        <button class="icon" onclick={() => oncopy(it)} title={tr('In einen Ordner kopieren')} aria-label={tr('In einen Ordner kopieren')}><Icon name="copy" size={16} /></button>
        {#if it.msgs.some((m) => m.media && m.media.type !== 'webpage')}<button class="icon" onclick={() => onsave(it)} title={tr('Herunterladen')} aria-label={tr('Herunterladen')}><Icon name="download" size={16} /></button>{/if}
        <button class="icon" onclick={() => hide(it)} title={tr('Kanal im Feed ausblenden')} aria-label={tr('Kanal im Feed ausblenden')}><Icon name="eyeOff" size={16} /></button>
        <button class="icon" onclick={(e) => onmenu(e, it)} title={tr('Optionen')} aria-label={tr('Optionen für diesen Post')}><Icon name="more" size={16} /></button>
      </header>
      {#if text}
        <p class="text" class:clamp={!open.has(it.key) && text.length > 700}>{text}</p>
        {#if !open.has(it.key) && text.length > 700}<button class="more" onclick={() => { open.add(it.key); open = new Set(open) }}>{tr('Mehr anzeigen')}</button>{/if}
      {/if}
      {#if vis.length}
        <div class="media n{Math.min(vis.length, 4)}">
          {#each vis.slice(0, 4) as m, i (m.id)}
            <button class="pic" use:thumb={m} onclick={() => onopen(it, posts)} aria-label={tr('Öffnen')}>
              {#if m.media?.type === 'video'}<span class="play"><Icon name="play" size={22} fill color="#fff" /></span>{/if}
              {#if i === 3 && vis.length > 4}<span class="plus">+{vis.length - 4}</span>{/if}
            </button>
          {/each}
        </div>
      {/if}
      {#each files as m (m.id)}
        {@const md = m.media as any}
        <button class="file" onclick={() => onopen(it, posts)}>
          <FileIcon name={md.fileName ?? (md.type === 'audio' ? 'audio.mp3' : md.type === 'voice' ? 'voice.ogg' : 'datei')} kind={md.type === 'audio' || md.type === 'voice' ? 'audio' : 'doc'} size={36} />
          <span class="fn"><strong>{md.title ? [md.performer, md.title].filter(Boolean).join(' – ') : md.fileName ?? (md.type === 'voice' ? 'Sprachnachricht' : tr('Datei'))}</strong><span>{T.fmtSize(md.fileSize ?? 0)}{md.duration ? ` · ${Math.floor(md.duration / 60)}:${String(Math.round(md.duration % 60)).padStart(2, '0')}` : ''}</span></span>
        </button>
      {/each}
    </article>
  {/each}
  {#if !loading && hasMore && !unreadOnly}<div class="spinner" use:end></div>{/if}
  {#if !loading && !posts.length && !err}
    <p class="empty">{unreadOnly ? tr('Keine neuen Posts. Unter „Alle“ siehst du die letzten Posts deiner Kanäle.') : tr('Du folgst noch keinen Kanälen.')}</p>
  {/if}
  {#if hiddenN}<p class="hidden">{hiddenN === 1 ? tr('1 Kanal ist im Feed ausgeblendet.') : tr('{0} Kanäle sind im Feed ausgeblendet.', hiddenN)} <button class="link" onclick={() => { T.unhideFeedChannels(); hiddenN = 0; load() }}>{tr('Wieder zeigen')}</button></p>{/if}
</div>

<style>
  .feed { flex: 1; overflow: auto; padding: 0 32px calc(80px + env(safe-area-inset-bottom)); display: grid; gap: 14px; align-content: start; background: var(--well); } /* posts as cards on a slightly darker ground */
  .fhead { display: flex; align-items: center; gap: 8px; flex-wrap: wrap; position: sticky; top: 0; background: var(--well); padding: 8px 0; z-index: 1; }
  .count { margin: 0 auto 0 0; color: var(--muted); font-size: 14px; }
  .tabs { display: flex; gap: 2px; padding: 3px; background: var(--hover); border: 1px solid var(--line); border-radius: 10px; }
  .tabs button { border: 0; background: transparent; box-shadow: none; min-height: 28px; padding: 2px 12px; font-size: 13px; font-weight: 600; color: var(--muted); border-radius: 7px; }
  .tabs button.sel { background: var(--card); color: var(--fg); box-shadow: 0 0 0 1px var(--line); }
  .post[draggable='true'] { cursor: grab; }
  .post { width: min(680px, 100%); justify-self: center; border: 1px solid var(--line); border-radius: 14px; padding: 14px 16px; display: grid; gap: 10px; background: var(--card); box-shadow: 0 1px 2px rgb(16 24 40 / .04); }
  .post header { display: flex; align-items: center; gap: 10px; }
  .av { width: 36px; height: 36px; border-radius: 50%; display: grid; place-items: center; color: #fff; font-weight: 700; flex: none; }
  .who { flex: 1; min-width: 0; display: grid; }
  .who strong { font-size: 14px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .who span { font-size: 12px; color: var(--muted); }
  .post .icon { width: 30px; height: 30px; min-height: 0; color: var(--muted2); display: inline-grid; place-items: center; border-radius: 8px; }
  .text { margin: 0; white-space: pre-wrap; overflow-wrap: anywhere; font-size: 15px; line-height: 1.5; color: var(--fg); }
  .text.clamp { display: -webkit-box; -webkit-line-clamp: 12; line-clamp: 12; -webkit-box-orient: vertical; overflow: hidden; }
  .more, .link { justify-self: start; border: 0; background: none; box-shadow: none; color: #2e90fa; padding: 0; min-height: 0; font-weight: 600; }
  .media { display: grid; gap: 4px; border-radius: 10px; overflow: hidden; }
  .media.n2, .media.n4 { grid-template-columns: 1fr 1fr; }
  .media.n3 { grid-template-columns: 2fr 1fr; grid-template-rows: 1fr 1fr; }
  .media.n3 .pic:first-child { grid-row: span 2; }
  .pic { position: relative; border: 0; padding: 0; min-height: 0; aspect-ratio: 4 / 3; background: var(--side) center / cover no-repeat; border-radius: 0; box-shadow: none; }
  .media.n1 .pic { aspect-ratio: 16 / 10; }
  .play { position: absolute; inset: 0; margin: auto; width: 48px; height: 48px; border-radius: 50%; background: rgb(0 0 0 / .5); display: grid; place-items: center; }
  .plus { position: absolute; inset: 0; background: rgb(0 0 0 / .45); color: #fff; font-size: 22px; font-weight: 700; display: grid; place-items: center; }
  .file { display: flex; align-items: center; gap: 10px; text-align: left; border: 1px solid var(--line); border-radius: 10px; padding: 8px 10px; background: transparent; box-shadow: none; min-height: 0; }
  .fn { display: grid; min-width: 0; }
  .fn strong { font-size: 14px; font-weight: 500; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .fn span { font-size: 12px; color: var(--muted); }
  .empty, .hidden { text-align: center; color: var(--muted); }
  .err { color: var(--danger); }
  .spinner { justify-self: center; }
  @media (max-width: 767px) { .feed { padding: 0 12px calc(80px + env(safe-area-inset-bottom)); } .post { padding: 12px; } }
</style>
