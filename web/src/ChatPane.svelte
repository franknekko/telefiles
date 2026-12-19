<script lang="ts">
  import { tr, loc } from './i18n'
  // "Chats" in the split view: your Telegram chats (people, groups, bots) and the files, photos and videos in them.
  // Dragging one onto a folder always copies it (forwards it): nothing in a chat is ever deleted or moved away.
  import { untrack } from 'svelte'
  import * as T from './tg'
  import type { Item, ChatSrc } from './tg'
  import Icon from './Icon.svelte'
  import { pill } from './pill'
  import FileIcon from './FileIcon.svelte'
  import Chat from './Chat.svelte'
  import ItemList from './ItemList.svelte'

  // wide: list and chat side by side (the main "Chats" page on a computer); else one after the other
  // keep: under which name the open chat is remembered, so it is open again after reloading the page
  let { onopen, ondragitems, oncopy, onmenu, wide = false, keep = '', dropin, archiveAt = 0 }: { archiveAt?: number;  dropin?: { over: (e: DragEvent) => boolean; drop: (e: DragEvent, chatId: number, title: string) => void }; onopen: (it: Item, list: Item[]) => void; ondragitems: (items: Item[]) => void; oncopy: (it: Item) => void; onmenu: (e: MouseEvent, it: Item) => void; wide?: boolean; keep?: string } = $props()
  const saved = JSON.parse(localStorage.getItem('tf.chat.' + untrack(() => keep)) ?? 'null') as { id: number; title: string; kind: ChatSrc['kind']; mode: 'chat' | 'files'; archive: boolean } | null
  let mode = $state<'chat' | 'files'>(saved?.mode ?? 'chat')

  let chats = $state<ChatSrc[] | null>(null)
  let failed = $state('')
  let filter = $state('')
  let open = $state<ChatSrc | null>(saved?.id ? ({ id: saved.id, title: saved.title, kind: saved.kind, date: 0, unread: 0 } as ChatSrc) : null)
  let items = $state<Item[]>([])
  let last = 0, more = $state(true), busy = $state(false), token = 0

  // like Telegram: your own chat folders as tabs ("Alle" plus what you made in the apps), archived chats behind "Archiv"
  let folders = $state<T.ChatFolder[]>([])
  let tab = $state(Number(localStorage.getItem('tf.chatTab')) || 0) // 0 = Alle
  let archive = $state(saved?.archive ?? false)
  // the archived chats are opened from the app menu (not a row in the list): a click there sets archiveAt to its time
  $effect(() => { if (archiveAt && Date.now() - archiveAt < 3000) untrack(() => { archive = true; open = null; filter = "" }) })
  $effect(() => { if (keep) localStorage.setItem('tf.chat.' + keep, JSON.stringify(open ? { id: open.id, title: open.title, kind: open.kind, mode, archive } : { archive })) })
  $effect(() => { if (open && mode === 'files' && !items.length) untrack(page) }) // the files of a chat that was open before reloading
  T.chatList().then((c) => (chats = c), (e) => (failed = e?.message ?? String(e)))
  T.chatFolders().then((f) => { folders = f; if (tab && !f.some((x) => x.id === tab)) tab = 0 }).catch(() => {})
  function setTab(id: number) { tab = id; archive = false; localStorage.setItem('tf.chatTab', String(id)) }
  const folder = $derived(folders.find((f) => f.id === tab))
  const inTab = (c: ChatSrc, f = folder) => (f ? f.has(c) : !c.archived)
  const order = (list: ChatSrc[], f = folder) => {
    const pin = (c: ChatSrc) => (f ? (f.pinned.indexOf(c.id) + 1 || 1e9) : c.pinned ? 0 : 1e9)
    return [...list].sort((a, b) => pin(a) - pin(b) || b.date - a.date)
  }
  const q = $derived(filter.trim().toLowerCase())
  const shown = $derived(order((chats ?? []).filter((c) => (q ? c.title.toLowerCase().includes(q) : archive ? c.archived : inTab(c)))))
  const archived = $derived((chats ?? []).filter((c) => c.archived))
  const unreadIn = (f?: T.ChatFolder) => (chats ?? []).filter((c) => c.unread && !c.muted && inTab(c, f)).length
  const isPinned = (c: ChatSrc) => (archive || q ? false : folder ? folder.pinned.includes(c.id) : c.pinned)

  // live: a new message moves its chat up and counts as unread, as in Telegram
  $effect(() => {
    const a = (m: any) => {
      if (!chats) return
      const c = chats.find((x) => x.id === m.chat.id)
      if (!c) return
      c.date = m.date.getTime(); c.text = (m.text || (m.media ? 'Medien' : '')).replace(/\s+/g, ' ').slice(0, 90); c.out = m.isOutgoing
      if (!m.isOutgoing && open?.id !== c.id) c.unread++
      chats = [...chats]
    }
    T.tg.onNewMessage.add(a)
    return () => T.tg.onNewMessage.remove(a)
  })
  function face(node: HTMLElement, id: number) {
    const io = new IntersectionObserver(async ([e]) => {
      if (!e.isIntersecting) return
      io.disconnect()
      const u = await T.avatar(id)
      if (u) { node.style.backgroundImage = `url(${u})`; node.classList.add('pic') }
    }, { rootMargin: '300px' })
    io.observe(node); return { destroy: () => io.disconnect() }
  }
  const when = (ms: number) => {
    const d = new Date(ms), now = new Date()
    if (d.toDateString() === now.toDateString()) return d.toLocaleTimeString(loc, { hour: '2-digit', minute: '2-digit' })
    if (now.getTime() - ms < 6 * 864e5) return d.toLocaleDateString(loc, { weekday: 'short' })
    return date(d)
  }

  let dropOn = $state(0) // the chat in the list something is dragged over
  function pick(c: ChatSrc) { open = c; mode = 'chat'; c.unread = 0; chats = [...(chats ?? [])]; items = []; last = 0; more = true; busy = false; token++ }
  async function page() {
    const c = open
    if (!c || busy || !more) return
    busy = true
    const t = token
    try {
      const r = await T.chatFiles(c.id, last)
      if (t !== token) return
      items = [...items, ...r.items]; last = r.last; more = !r.done
    } catch { more = false } finally { if (t === token) busy = false }
  }
  function drag(e: DragEvent, it: Item) {
    ondragitems([it])
    e.dataTransfer!.effectAllowed = 'copy'
    e.dataTransfer!.setData('application/x-telefiles', '1')
  }
  const hue = (id: number) => (Math.abs(id) * 47) % 360
  const initials = (t: string) => t.split(/\s+/).filter(Boolean).slice(0, 2).map((w) => [...w][0]).join('').toUpperCase() || '?'
  const date = (d: Date) => d.toLocaleDateString(loc, { day: 'numeric', month: 'short', ...(d.getFullYear() !== new Date().getFullYear() ? { year: 'numeric' } : {}) })
</script>

<div class="pane" class:wide>
  {#if !open || wide}
    <div class="list">
      <div class="find"><Icon name="search" size={16} color="var(--muted)" /><input bind:value={filter} placeholder={tr('Suchen')} aria-label={tr('Chat suchen')} /></div>
      {#if folders.length && !archive}
        <div class="tabs" role="tablist" aria-label={tr('Chat-Ordner')} use:pill>
          <button role="tab" aria-selected={tab === 0} class:sel={tab === 0} onclick={() => setTab(0)}>{tr('Alle')}{#if unreadIn()}<i>{unreadIn()}</i>{/if}</button>
          {#each folders as f (f.id)}
            <button role="tab" aria-selected={tab === f.id} class:sel={tab === f.id} onclick={() => setTab(f.id)}>{f.emoji ? f.emoji + ' ' : ''}{f.title}{#if unreadIn(f)}<i>{unreadIn(f)}</i>{/if}</button>
          {/each}
        </div>
      {/if}
      {#if archive}<div class="arhead"><button class="back" onclick={() => (archive = false)} aria-label={tr('Zurück')}><Icon name="chevron" size={16} /></button><strong>Archiv</strong></div>{/if}
      <div class="rows">
        {#if failed}<p class="empty">{tr('Die Chats ließen sich nicht laden: {0}', failed)}</p>
        {:else if !chats}<div class="end"><div class="spinner small"></div></div>
        {:else}
          {#each shown as c (c.id)}
            <button class="r chat" class:cur={open?.id === c.id} class:dropOn={dropOn === c.id} onclick={() => pick(c)} data-chat={dropin && (c.kind !== 'channel' || c.mine) ? c.id : undefined} data-title={c.title}
              ondragover={(e) => { if (dropin && (c.kind !== 'channel' || c.mine) && dropin.over(e)) dropOn = c.id }} ondragleave={() => dropOn === c.id && (dropOn = 0)}
              ondrop={(e) => { dropOn = 0; if (dropin && (c.kind !== 'channel' || c.mine)) dropin.drop(e, c.id, c.title) }}>
              <span class="av" use:face={c.id} style="--h:{hue(c.id)}">{#if c.id === T.savedId}<Icon name="bookmark" size={16} color="#fff" />{:else}{initials(c.title)}{/if}</span>
              <span class="mid">
                <span class="top"><b>{#if c.kind === 'channel'}<Icon name="feed" size={12} color="var(--muted)" /> {:else if c.kind === 'group'}<Icon name="users" size={12} color="var(--muted)" /> {/if}{c.title}</b>{#if c.muted}<Icon name="mute" size={12} color="var(--muted2)" />{/if}<span class="d">{c.date ? when(c.date) : ''}</span></span>
                <span class="bot"><span class="txt">{#if c.out}<em>{tr('Du:')}&nbsp;</em>{/if}{c.text}</span>{#if c.unread}<span class="badge" class:mute={c.muted}>{c.unread > 999 ? '999+' : c.unread}</span>{:else if isPinned(c)}<Icon name="pin" size={13} color="var(--muted2)" />{/if}</span>
              </span>
            </button>
          {/each}
          {#if !shown.length}<p class="empty">{tr('Kein Chat gefunden.')}</p>{/if}
        {/if}
      </div>
    </div>
  {/if}
  {#if open}
    <div class="conv">
      <div class="modes" role="radiogroup" aria-label={tr('Ansicht')} use:pill>
        <button role="radio" aria-checked={mode === 'chat'} class:sel={mode === 'chat'} onclick={() => (mode = 'chat')}>{tr('Chat')}</button>
        <button role="radio" aria-checked={mode === 'files'} class:sel={mode === 'files'} onclick={() => { mode = 'files'; if (!items.length) untrack(page) }}>{tr('Dateien')}</button>
      </div>
      {#if mode === 'chat'}
        {#key open.id}<Chat chatId={open.id} dropin={dropin && { over: dropin.over, drop: (e) => dropin.drop(e, open!.id, open!.title) }} {onopen} {oncopy} {onmenu} ondragitems={(its) => ondragitems(its)} onback={wide ? undefined : () => (open = null)} />{/key}
      {:else}
        <div class="head">
          {#if !wide}<button class="back" onclick={() => (open = null)} aria-label={tr('Zurück zu den Chats')}><Icon name="chevron" size={16} /></button>{/if}
          <span class="av" style="--h:{hue(open.id)}">{initials(open.title)}</span>
          <span class="t">{open.title}</span>
        </div>
        <p class="hint">{tr('Dateien aus diesem Chat – auf einen Ordner ziehen kopiert sie dorthin.')}</p>
        {#key open.id}<ItemList {items} {more} {busy} onmore={page} {onopen} {onmenu} ondrag={drag} store="chatFiles" empty={tr('In diesem Chat gibt es keine Dateien.')} />{/key}
      {/if}
    </div>
  {:else if wide}
    <div class="conv none"><p>{tr('Wähle links einen Chat.')}</p></div>
  {/if}
</div>

<style>
  .pane { flex: 1; min-height: 0; display: flex; flex-direction: column; }
  .pane.wide { flex-direction: row; }
  .list { flex: 1; min-height: 0; display: flex; flex-direction: column; }
  .wide .list { flex: none; width: 340px; border-right: 1px solid var(--line); padding-top: 10px; }
  .conv { flex: 1; min-width: 0; min-height: 0; display: flex; flex-direction: column; position: relative; }
  .conv.none { display: grid; place-items: center; color: var(--muted); background: var(--well); }
  .conv :global(.top), .conv .head { padding-right: 150px; }
  .modes { position: absolute; z-index: 5; top: 10px; right: 12px; display: flex; gap: 2px; padding: 2px; background: var(--hover); border: 1px solid var(--line); border-radius: 9px; }
  .modes button { border: 0; background: transparent; box-shadow: none; min-height: 26px; padding: 0 10px; font-size: 12px; font-weight: 600; color: var(--muted); border-radius: 7px; }
  .modes button.sel { background: var(--card); color: var(--fg); box-shadow: 0 0 0 1px var(--line); }
  .r.cur { background: var(--sel, var(--hover)); }
  .r.dropOn { background: color-mix(in srgb, #2e90fa 16%, transparent); box-shadow: inset 0 0 0 2px #2e90fa; }
  .head { display: flex; align-items: center; gap: 8px; padding: 4px 12px 4px; }
  .back { border: 0; background: none; box-shadow: none; min-height: 32px; min-width: 32px; padding: 0; border-radius: 8px; transform: scaleX(-1); }
  .back:hover { background: var(--hover); }
  .t { font-weight: 600; font-size: 14px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .hint { margin: 0; padding: 0 16px 8px; font-size: 12px; color: var(--muted); }
  .find { display: flex; align-items: center; gap: 8px; margin: 0 12px 8px; padding: 0 14px; border: 1px solid var(--line); border-radius: 999px; background: var(--card); }
  .find input { flex: 1; border: 0; background: none; outline: none; min-height: 34px; font: inherit; font-size: 13px; color: inherit; }
  .rows { flex: 1; overflow: auto; padding: 0 8px 16px; display: flex; flex-direction: column; }
  .r { display: flex; align-items: center; gap: 10px; width: 100%; text-align: left; border: 0; background: none; box-shadow: none; min-height: 34px; padding: 4px 8px; border-radius: 8px; font-size: 13px; font-weight: 400; color: var(--fg); }
  .r.chat { min-height: 58px; gap: 10px; padding: 6px 8px; }
  .r.chat .av { width: 44px; height: 44px; font-size: 15px; background-size: cover; background-position: center; }
  .av:global(.pic) { color: transparent; }
  .mid { flex: 1; min-width: 0; display: flex; flex-direction: column; gap: 2px; }
  .mid .top, .mid .bot { display: flex; align-items: center; gap: 4px; min-width: 0; }
  .mid b { flex: 0 1 auto; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; font-weight: 600; font-size: 14px; }
  .mid .d { margin-left: auto; width: auto; padding-left: 6px; font-size: 12px; }
  .txt { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--muted); font-size: 13px; }
  .txt em { font-style: normal; color: var(--fg2, var(--fg)); }
  .badge.mute { background: #9aa4ae; }
  .tabs { display: flex; gap: 2px; overflow-x: auto; scrollbar-width: none; margin: 0 10px 6px; padding: 3px; width: max-content; max-width: calc(100% - 20px); background: var(--hover); border: 1px solid var(--line); flex: none; }
  .tabs button { flex: none; border: 0; min-height: 28px; padding: 0 12px; font-size: 13px; font-weight: 600; color: var(--muted); display: inline-flex; align-items: center; gap: 6px; white-space: nowrap; }
  .tabs button.sel { color: var(--fg); }
  .tabs i { font-style: normal; font-size: 11px; min-width: 18px; line-height: 18px; padding: 0 5px; border-radius: 9px; background: #9aa4ae; color: #fff; }
  .tabs button.sel i { background: #2aabee; }
  .arhead { display: flex; align-items: center; gap: 6px; padding: 0 12px 6px; }
  .r:hover { background: var(--hover); }
  .av { width: 30px; height: 30px; flex: none; border-radius: 50%; display: grid; place-items: center; font-size: 12px; font-weight: 700; color: #fff; background: hsl(var(--h) 55% 52%); }
  .head .av { width: 26px; height: 26px; font-size: 11px; }
  .badge { flex: none; min-width: 20px; padding: 0 6px; border-radius: 10px; background: #2aabee; color: #fff; font-size: 11px; font-weight: 700; line-height: 20px; text-align: center; }
  .d { width: 72px; color: var(--muted); flex: none; text-align: right; }
  .end { min-height: 24px; display: grid; place-items: center; }
  .empty { text-align: center; color: var(--muted); padding: 0 12px; }
</style>
