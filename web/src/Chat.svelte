<script lang="ts">
  import { tr, loc } from './i18n'
  // One chat like in Telegram: bubbles on the chat's own wallpaper, replies, reactions, editing, files – live.
  import { onMount, tick, untrack } from 'svelte'
  import type { Message } from '@mtcute/web'
  import * as T from './tg'
  import * as C from './chat'
  import Icon from './Icon.svelte'
  import FileIcon from './FileIcon.svelte'

  let { chatId, onopen, oncopy, onback, ondragitems, onmenu, dropin }: {
    chatId: number
    dropin?: { over: (e: DragEvent) => boolean; drop: (e: DragEvent) => void } // files, posts and messages from elsewhere in the app
    onmenu?: (e: MouseEvent, it: T.Item) => void // the file menu of the app (Herunterladen, Informationen, …)
    onopen: (it: T.Item, list: T.Item[]) => void
    oncopy: (it: T.Item) => void
    onback?: () => void
    ondragitems?: (items: T.Item[]) => void // a message dragged onto a folder is copied there (never moved out of the chat)
  } = $props()

  let msgs = $state<Message[]>([])
  let head = $state({ title: '', sub: '', canWrite: true, isUser: false })
  let loading = $state(true), older = $state(true), busyOld = false
  let err = $state('')
  let box = $state<HTMLDivElement>()
  let darkQ = matchMedia('(prefers-color-scheme: dark)')
  let dark = $state(darkQ.matches)
  let lk = $state<C.Look | null>(null)

  // ---------- loading and live ----------
  async function load() {
    loading = true; err = ''; msgs = []; older = true; lk = null
    const id = chatId
    C.info(id).then((h) => { if (id === chatId) head = h }).catch(() => {})
    C.look(id, dark).then((l) => { if (id === chatId) lk = l }).catch(() => {})
    try {
      const m = await C.history(id)
      if (id !== chatId) return
      msgs = m; older = m.length >= 50
      await tick(); toBottom()
      readUpTo()
    } catch (e: any) { err = e?.message ?? String(e) } finally { loading = false }
  }
  $effect(() => { void chatId; untrack(load) })
  $effect(() => {
    const id = chatId
    return C.live(id, {
      add: (m) => { if (!msgs.some((x) => x.id === m.id)) { const end = atBottom(); msgs = [...msgs, m]; if (end || m.isOutgoing) tick().then(toBottom); readUpTo() } },
      edit: (m) => { msgs = msgs.map((x) => (x.id === m.id ? m : x)) },
      del: (ids) => { const d = new Set(ids); msgs = msgs.filter((x) => !d.has(x.id)) },
    })
  })
  onMount(() => { const f = (e: MediaQueryListEvent) => { dark = e.matches; C.look(chatId, dark).then((l) => (lk = l)) }; darkQ.addEventListener('change', f); return () => darkQ.removeEventListener('change', f) })
  async function loadOlder() {
    if (busyOld || !older || !msgs.length) return
    busyOld = true
    const id = chatId, before = msgs[0].id, h = box!.scrollHeight
    try {
      const m = await C.history(id, before)
      if (id !== chatId) return
      msgs = [...m.filter((x) => !msgs.some((y) => y.id === x.id)), ...msgs]; older = m.length >= 50
      await tick(); box!.scrollTop += box!.scrollHeight - h // stay where you were
    } finally { busyOld = false }
  }
  const atBottom = () => !box || box.scrollHeight - box.scrollTop - box.clientHeight < 80
  function toBottom() { if (box) box.scrollTop = box.scrollHeight }
  let downBtn = $state(false)
  function onScroll() { if (box!.scrollTop < 300) loadOlder(); downBtn = !atBottom(); if (!downBtn) readUpTo() }
  let readAt = 0
  function readUpTo() { const last = msgs.at(-1)?.id ?? 0; if (last > readAt && document.visibilityState === 'visible') { readAt = last; C.markRead(chatId, last) } }

  // ---------- what is shown ----------
  type Row = { day?: string; m?: Message; album?: Message[]; first: boolean; last: boolean }
  const rows = $derived.by(() => {
    const out: Row[] = []
    let day = ''
    for (let i = 0; i < msgs.length; i++) {
      const m = msgs[i]
      const d = m.date.toDateString()
      if (d !== day) { day = d; out.push({ day: dayLabel(m.date), first: false, last: false }) }
      const g = m.groupedIdUnique
      if (g) { // an album: its photos as one bubble
        const prev = out.at(-1)
        if (prev?.album && prev.album[0].groupedIdUnique === g) { prev.album.push(m); continue }
        out.push({ m, album: [m], first: true, last: true }); continue
      }
      out.push({ m, first: true, last: true })
    }
    for (let i = 0; i < out.length; i++) { // bubbles of one sender in a row hang together
      const a = out[i - 1]?.m, b = out[i].m, c = out[i + 1]?.m
      if (!b) continue
      out[i].first = !a || a.isService || sender(a) !== sender(b) || +b.date - +a.date > 300_000
      out[i].last = !c || c.isService || sender(c) !== sender(b) || +c.date - +b.date > 300_000
    }
    return out
  })
  const sender = (m: Message) => (m.isOutgoing ? 'me' : String((m.sender as any)?.id ?? ''))
  function dayLabel(d: Date) {
    const now = new Date(), y = new Date(now); y.setDate(now.getDate() - 1)
    if (d.toDateString() === now.toDateString()) return tr('Heute')
    if (d.toDateString() === y.toDateString()) return tr('Gestern')
    return d.toLocaleDateString(loc, { weekday: 'long', day: 'numeric', month: 'long', ...(d.getFullYear() !== now.getFullYear() ? { year: 'numeric' } : {}) })
  }
  const time = (d: Date) => d.toLocaleTimeString(loc, { hour: '2-digit', minute: '2-digit' })
  const hue = (id: number) => (Math.abs(id) * 47) % 360
  const nameOf = (m: Message) => (m.sender as any)?.displayName ?? ''
  const showNames = $derived(!head.isUser)
  const visual = (m: Message) => m.media?.type === 'photo' || m.media?.type === 'video' || (m.media as any)?.type === 'animation'
  const replyOf = (m: Message) => { const id = (m.raw as any).replyTo?.replyToMsgId; return id ? msgs.find((x) => x.id === id) ?? null : null }
  const hasReply = (m: Message) => !!(m.raw as any).replyTo?.replyToMsgId
  const reactions = (m: Message) => (((m.raw as any).reactions?.results ?? []) as any[]).filter((r) => r.reaction?._ === 'reactionEmoji').map((r) => ({ e: r.reaction.emoticon as string, n: r.count as number, mine: r.chosenOrder != null }))
  function item(m: Message, all?: Message[]) { return T.makeItem(chatId, all ?? [m]) }
  function open(m: Message, all?: Message[]) {
    const list = msgs.filter((x) => x.media && (visual(x) || x.media.type === 'audio' || x.media.type === 'voice' || x.media.type === 'document')).map((x) => item(x))
    onopen(item(m, all), list)
  }
  function dragMsg(e: DragEvent, al: Message[]) {
    if (!ondragitems || (e.target as HTMLElement).closest?.('a')) return
    const it = item(al[0], al)
    ondragitems([it])
    e.dataTransfer!.effectAllowed = 'copy'
    e.dataTransfer!.setData('application/x-telefiles', '1')
    e.dataTransfer!.setData('text/plain', it.title)
  }
  function jump(id: number) { const el = box?.querySelector(`[data-id="${id}"]`); if (el) { el.scrollIntoView({ block: 'center', behavior: 'smooth' }); el.classList.add('flash'); setTimeout(() => el.classList.remove('flash'), 1200) } }

  const thumbs = new Map<string, Promise<string | null>>()
  function pic(node: HTMLElement, m: Message) {
    const io = new IntersectionObserver(async ([e]) => {
      if (!e.isIntersecting) return
      io.disconnect()
      const k = `${chatId}-${m.id}`
      if (!thumbs.has(k)) thumbs.set(k, (async () => {
        if (m.media?.type === 'photo' && (m.media.fileSize ?? 0) < 2_500_000) { try { return URL.createObjectURL(await T.download(m)) } catch { /* the small one */ } }
        return T.thumbUrl(m)
      })())
      const u = await thumbs.get(k)
      if (u) node.style.backgroundImage = `url(${u})`
    }, { rootMargin: '600px' })
    io.observe(node); return { destroy: () => io.disconnect() }
  }
  const ratio = (m: Message) => { const md: any = m.media; const w = md?.width ?? md?.thumbnails?.at?.(-1)?.width ?? 4, h = md?.height ?? md?.thumbnails?.at?.(-1)?.height ?? 3; return Math.max(0.5, Math.min(2, w / h)) }

  // ---------- writing ----------
  let text = $state('')
  let reply = $state<Message | null>(null)
  let editing = $state<Message | null>(null)
  let sending = $state(0) // upload progress, 0 = none
  let input = $state<HTMLTextAreaElement>()
  let filePick = $state<HTMLInputElement>()
  async function send() {
    const t = text.trim()
    if (!t) return
    try {
      if (editing) { await C.editText(chatId, editing.id, t); editing = null }
      else { const r = reply?.id; reply = null; text = ''; await C.sendText(chatId, t, r); return }
      text = ''
    } catch (e: any) { err = e?.message ?? String(e); text = t }
  }
  function keydown(e: KeyboardEvent) {
    if (e.key === 'Enter' && !e.shiftKey && !e.isComposing) { e.preventDefault(); send() }
    else if (e.key === 'Escape') { reply = null; if (editing) { editing = null; text = '' } }
    else if (e.key === 'ArrowUp' && !text) { const mine = [...msgs].reverse().find((m) => m.isOutgoing && !m.media && m.text); if (mine) { e.preventDefault(); startEdit(mine) } }
  }
  async function sendFiles(files: FileList | File[] | null) {
    if (!files?.length) return
    const cap = text.trim(); text = ''
    const r = reply?.id; reply = null
    for (const [i, f] of Array.from(files).entries()) {
      try { sending = 0.01; await C.sendFile(chatId, f, i === 0 ? cap : '', r, (p) => (sending = Math.max(0.01, p))) }
      catch (e: any) { err = `„${f.name}“: ` + (e?.message ?? e) }
    }
    sending = 0
  }
  function paste(e: ClipboardEvent) { const f = [...(e.clipboardData?.files ?? [])]; if (f.length) { e.preventDefault(); sendFiles(f) } }
  let dropping = $state(false)
  function startEdit(m: Message) { editing = m; reply = null; text = m.text; tick().then(() => input?.focus()) }
  function startReply(m: Message) { reply = m; editing = null; tick().then(() => input?.focus()) }
  $effect(() => { if (input) { void text; input.style.height = 'auto'; input.style.height = Math.min(input.scrollHeight, 180) + 'px' } })

  // ---------- the menu of a message ----------
  let menu = $state<{ m: Message; x: number; y: number } | null>(null)
  const QUICK = ['👍', '❤️', '😂', '😮', '😢', '🙏', '🔥', '👏']
  function ctx(e: MouseEvent, m: Message) { if (m.isService) return; e.preventDefault(); menu = { m, x: Math.min(e.clientX, innerWidth - 240), y: Math.min(e.clientY, innerHeight - 330) } }
  async function doReact(m: Message, emoji: string) {
    menu = null
    const mine = reactions(m).find((r) => r.mine)?.e
    try { await C.react(chatId, m.id, mine === emoji ? null : emoji) } catch (e: any) { err = e?.message ?? String(e) }
  }
  async function del(m: Message) {
    menu = null
    const all = m.isOutgoing || !head.isUser ? confirm(tr('Für alle löschen? (Abbrechen = nur für mich)')) : false
    if (!all && !confirm(tr('Nachricht nur für dich löschen?'))) return
    try { await C.remove(chatId, [m.id], all); msgs = msgs.filter((x) => x.id !== m.id) } catch (e: any) { err = e?.message ?? String(e) }
  }
  function copyText(m: Message) { menu = null; navigator.clipboard?.writeText(m.text).catch(() => {}) }

  // ---------- the chat's look ----------
  let lookOpen = $state(false)
  let themes = $state<any[]>([])
  let walls = $state<{ w: any; l: Partial<C.Look> }[]>([])
  async function openLook() {
    lookOpen = !lookOpen
    if (!lookOpen) return
    themes = await C.chatThemes()
    const ws = await C.savedWalls()
    walls = await Promise.all(ws.map(async (w) => ({ w, l: await C.wallPreview(w, dark) })))
  }
  const COLORS: [number[], string][] = [
    [[0xdbddbb, 0x6ba587, 0xd5d88d, 0x88b884], 'Wiese'], [[0x7fa381, 0xfff5c5, 0x336f55, 0xfbe37d], 'Wald'],
    [[0xb7dfff, 0x6c9cdb, 0xaacdf5, 0x88b0e8], 'Himmel'], [[0xffc3b2, 0xe2c0ff, 0xffe7b2, 0xf8b9e3], 'Pfirsich'],
    [[0x24232f, 0x4a3e6b, 0x2d2b3f, 0x5b4a7d], 'Nacht'], [[0xd0e1f0, 0xd0e1f0], 'Grau'],
  ]
  async function apply(f: () => Promise<unknown>) {
    try { await f() } catch (e: any) { if (!/NOT_MODIFIED/.test(e?.message ?? '')) { err = msg(e); return } } // already so: nothing to do
    try { lk = await C.look(chatId, dark) } catch (e: any) { err = msg(e) }
  }
  const msg = (e: any) => (e?.message?.includes('PREMIUM') ? tr('Das geht bei Telegram nur mit Premium.') : e?.message ?? String(e))
  const hexs = (c: number[]) => c.map((x) => '#' + x.toString(16).padStart(6, '0'))
</script>

<div class="chat" style:--accent={lk?.accent ?? null} style:--out={lk?.out ?? null}>
  <header class="top">
    {#if onback}<button class="icon back" onclick={onback} aria-label={tr('Zurück zu den Chats')}><Icon name="chevron" size={18} /></button>{/if}
    <span class="av" style="--h:{hue(chatId)}">{(head.title || ' ').trim().charAt(0).toUpperCase()}</span>
    <span class="who"><strong>{head.title}</strong><small>{head.sub}</small></span>
    <button class="icon" class:on={lookOpen} onclick={openLook} title={tr('Design und Hintergrund')} aria-label={tr('Design und Hintergrund')}><Icon name="palette" size={18} /></button>
  </header>

  {#if lookOpen}
    <div class="look" role="dialog" aria-label={tr('Design und Hintergrund')}>
      <p class="lh">Design <small>{tr('– für euch beide, wie in Telegram')}</small></p>
      <div class="themes">
        <button class:sel={!lk?.emoticon} onclick={() => lk?.emoticon && apply(() => C.setTheme(chatId, null))} title={tr('Kein Design')}>✕</button>
        {#each themes as t (t.emoticon)}
          {@const s = t.settings?.find((x: any) => (x.baseTheme._ === 'baseThemeNight' || x.baseTheme._ === 'baseThemeTinted') === dark) ?? t.settings?.[0]}
          {@const sc = s?.wallpaper?.settings}
          <button class:sel={lk?.emoticon === t.emoticon} onclick={() => lk?.emoticon !== t.emoticon && apply(() => C.setTheme(chatId, t.emoticon))} style:background={sc ? C.gradient([sc.backgroundColor, sc.secondBackgroundColor, sc.thirdBackgroundColor, sc.fourthBackgroundColor].filter((x) => x != null).map((x: number) => '#' + (x >>> 0 & 0xffffff).toString(16).padStart(6, '0'))) : null}>{t.emoticon}</button>
        {/each}
      </div>
      <p class="lh">Hintergrund <small>{tr('– nur für dich')}</small></p>
      <div class="walls">
        {#each COLORS as [c, name] (name)}<button title={name} aria-label={name} style:background={C.gradient(hexs(c))} onclick={() => apply(() => C.setWallColors(chatId, c))}></button>{/each}
        {#each walls as { w, l } (String(w.id))}
          <button class="pat" title={tr('Muster')} aria-label={tr('Muster')} style:background={l.bg} onclick={() => apply(() => C.setWallSaved(chatId, w))}>{#if l.pattern}<span style:mask-image="url({l.pattern})" style:-webkit-mask-image="url({l.pattern})"></span>{/if}</button>
        {/each}
      </div>
      {#if lk?.custom}<button class="reset" onclick={() => apply(() => C.resetWall(chatId))}>{tr('Eigenen Hintergrund entfernen')}</button>{/if}
    </div>
  {/if}

  <!-- svelte-ignore a11y_no_static_element_interactions (dropping files sends them) -->
  <div class="wall" class:dark={lk && lk.intensity < 0} style:background={lk?.image ? null : lk?.intensity && lk.intensity < 0 ? '#000' : lk?.bg || null}
    ondragover={(e) => { if (!head.canWrite) return; if (e.dataTransfer?.types.includes('application/x-telefiles')) { if (dropin?.over(e)) dropping = true } else if (e.dataTransfer?.types.includes('Files')) { e.preventDefault(); dropping = true } }}
    ondragleave={(e) => { if (!(e.currentTarget as HTMLElement).contains(e.relatedTarget as Node)) dropping = false }}
    ondrop={(e) => { dropping = false; if (e.dataTransfer?.types.includes('application/x-telefiles')) { if (dropin && head.canWrite) dropin.drop(e) } else if (e.dataTransfer?.files.length) { e.preventDefault(); sendFiles(e.dataTransfer.files) } }}>
    {#if lk?.image}<div class="img" class:blur={lk.blur} style:background-image="url({lk.image})"></div>{/if}
    {#if lk?.pattern}
      <div class="pat" style:opacity={Math.abs(lk.intensity)} style:background={lk.intensity < 0 ? lk.bg : '#000'} style:mask-image="url({lk.pattern})" style:-webkit-mask-image="url({lk.pattern})"></div>
    {/if}
    <div class="scroll" bind:this={box} onscroll={onScroll}>
      {#if loading}<div class="spinner"></div>{/if}
      {#if older && !loading && msgs.length}<div class="more"><div class="spinner small"></div></div>{/if}
      {#each rows as r, i (r.day ? 'd' + i : r.m!.id)}
        {#if r.day}<div class="day"><span>{r.day}</span></div>
        {:else if r.m!.isService}<div class="svc"><span>{C.serviceText(r.m!)}</span></div>
        {:else}
          {@const m = r.m!}
          {@const al = r.album ?? [m]}
          {@const vis = al.filter((x) => x.media && visual(x))}
          {@const md = m.media as any}
          {@const rp = hasReply(m) ? replyOf(m) : null}
          {@const cap = al.map((x) => x.text).filter(Boolean).length ? al.find((x) => x.text)! : null}
          <div class="line" class:out={m.isOutgoing} class:first={r.first} class:last={r.last} data-id={m.id}>
            {#if showNames && !m.isOutgoing}<span class="sav" style="--h:{hue((m.sender as any)?.id ?? 0)}">{#if r.last}{nameOf(m).charAt(0).toUpperCase()}{/if}</span>{/if}
            <!-- svelte-ignore a11y_no_static_element_interactions -->
            <div class="bubble" class:media={vis.length && !cap && !rp && !m.forward} oncontextmenu={(e) => ctx(e, m)}
              draggable={!!ondragitems} ondragstart={(e) => dragMsg(e, al)} ondblclick={() => head.canWrite && startReply(m)}>
              {#if showNames && !m.isOutgoing && r.first}<span class="name" style="--h:{hue((m.sender as any)?.id ?? 0)}">{nameOf(m)}</span>{/if}
              {#if m.forward}<span class="fwd">{tr('Weitergeleitet von')} <b>{(m.forward as any).sender?.displayName ?? (m.forward as any).sender?.name ?? tr('unbekannt')}</b></span>{/if}
              {#if hasReply(m)}<button class="rep" onclick={() => rp && jump(rp.id)}><b>{rp ? (rp.isOutgoing ? 'Du' : nameOf(rp)) : 'Antwort'}</b><span>{rp ? rp.text || (rp.media ? 'Medien' : '') : tr('ältere Nachricht')}</span></button>{/if}
              {#if vis.length}
                <div class="album n{Math.min(vis.length, 4)}">
                  {#each vis.slice(0, 4) as x, k (x.id)}
                    <button class="ph" use:pic={x} style:aspect-ratio={vis.length === 1 ? ratio(x) : null} onclick={() => open(x)} aria-label={tr('Öffnen')}>
                      {#if x.media?.type === 'video'}<span class="play"><Icon name="play" size={22} fill color="#fff" /></span>{/if}
                      {#if k === 3 && vis.length > 4}<span class="plus">+{vis.length - 4}</span>{/if}
                    </button>
                  {/each}
                </div>
              {/if}
              {#each al.filter((x) => x.media && !visual(x) && x.media.type !== 'webpage' && x.media.type !== 'sticker') as x (x.id)}
                {@const d = x.media as any}
                <button class="file" onclick={() => open(x)}>
                  <FileIcon name={d.fileName ?? (d.type === 'voice' ? 'voice.ogg' : d.type === 'audio' ? 'audio.mp3' : 'datei')} kind={d.type === 'audio' || d.type === 'voice' ? 'audio' : 'doc'} size={34} />
                  <span class="fn"><strong>{d.type === 'voice' ? 'Sprachnachricht' : d.title ? [d.performer, d.title].filter(Boolean).join(' – ') : d.fileName ?? tr('Datei')}</strong><small>{T.fmtSize(d.fileSize ?? 0)}{d.duration ? ` · ${Math.floor(d.duration / 60)}:${String(Math.round(d.duration % 60)).padStart(2, '0')}` : ''}</small></span>
                </button>
              {/each}
              {#if md?.type === 'sticker'}<span class="sticker" use:pic={m}>{md.emoji ?? ''}</span>{/if}
              {#if cap}<div class="text">{@html C.html(cap)}</div>{/if}
              {#if md?.type === 'webpage' && (md.preview ?? md.webpage)}
                {@const w = (md.preview ?? md.webpage) as any}
                <a class="web" href={w.url} target="_blank" rel="noopener"><small>{w.siteName ?? ''}</small>{#if w.title}<b>{w.title}</b>{/if}{#if w.description}<span>{w.description.slice(0, 200)}</span>{/if}</a>
              {/if}
              <span class="meta">{#if m.editDate}bearbeitet · {/if}{time(m.date)}{#if m.isOutgoing} <Icon name="check" size={12} />{/if}</span>
              {#if reactions(m).length}
                <span class="reacts">{#each reactions(m) as re (re.e)}<button class:mine={re.mine} onclick={() => doReact(m, re.e)}>{re.e} {re.n}</button>{/each}</span>
              {/if}
            </div>
          </div>
        {/if}
      {/each}
      {#if !loading && !msgs.length && !err}<div class="svc"><span>{tr('Noch keine Nachrichten')}</span></div>{/if}
    </div>
    {#if downBtn}<button class="down" onclick={toBottom} aria-label={tr('Nach unten')}><Icon name="chevron" size={18} /></button>{/if}
    {#if dropping}<div class="drop">{tr('Loslassen zum Senden')}</div>{/if}
  </div>

  {#if err}<p class="err" role="alert">{err} <button class="link" onclick={() => (err = '')}>OK</button></p>{/if}
  {#if head.canWrite}
    <div class="compose">
      {#if reply || editing}
        {@const x = (reply ?? editing)!}
        <div class="ctxbar"><Icon name={editing ? 'edit' : 'reply'} size={16} /><span><b>{editing ? tr('Bearbeiten') : x.isOutgoing ? tr('Antwort an dich') : tr('Antwort an {0}', nameOf(x))}</b><small>{x.text || 'Medien'}</small></span><button class="icon" onclick={() => { reply = null; if (editing) { editing = null; text = '' } }} aria-label={tr('Abbrechen')}><Icon name="close" size={16} /></button></div>
      {/if}
      {#if sending}<progress max="1" value={sending}></progress>{/if}
      <div class="row">
        <button class="icon" onclick={() => filePick?.click()} title={tr('Datei senden')} aria-label={tr('Datei senden')} disabled={!!editing}><Icon name="attach" size={20} /></button>
        <input type="file" multiple hidden bind:this={filePick} onchange={(e) => { sendFiles((e.target as HTMLInputElement).files); (e.target as HTMLInputElement).value = '' }} />
        <textarea bind:this={input} bind:value={text} rows="1" placeholder={tr('Nachricht')} aria-label={tr('Nachricht')} onkeydown={keydown} onpaste={paste}></textarea>
        <button class="send" onclick={send} disabled={!text.trim()} aria-label={editing ? tr('Speichern') : tr('Senden')}><Icon name={editing ? 'check' : 'send'} size={18} /></button>
      </div>
    </div>
  {/if}

  {#if menu}
    {@const m = menu.m}
    <button class="scrim" onclick={() => (menu = null)} aria-label={tr('Menü schließen')}></button>
    <div class="menu" role="menu" style:left="{menu.x}px" style:top="{menu.y}px">
      <div class="quick">{#each QUICK as q}<button onclick={() => doReact(m, q)} aria-label="Reaktion {q}">{q}</button>{/each}</div>
      {#if head.canWrite}<button role="menuitem" onclick={() => { menu = null; startReply(m) }}><Icon name="reply" size={16} />{tr('Antworten')}</button>{/if}
      {#if m.text}<button role="menuitem" onclick={() => copyText(m)}><Icon name="copy" size={16} />{tr('Text kopieren')}</button>{/if}
      {#if m.isOutgoing && m.text && !m.forward}<button role="menuitem" onclick={() => { menu = null; startEdit(m) }}><Icon name="edit" size={16} />{tr('Bearbeiten')}</button>{/if}
      {#if m.media}<button role="menuitem" onclick={() => { menu = null; oncopy(item(m)) }}><Icon name="folder" size={16} />{tr('In einen Ordner kopieren')}</button>{/if}
      {#if m.media && onmenu}<button role="menuitem" onclick={(e) => { const it = item(m); menu = null; onmenu!(e, it) }}><Icon name="more" size={16} />{tr('Weitere Optionen …')}</button>{/if}
      <button role="menuitem" class="danger" onclick={() => del(m)}><Icon name="trash" size={16} />{tr('Löschen')}</button>
    </div>
  {/if}
</div>

<style>
  .chat { flex: 1; min-height: 0; display: flex; flex-direction: column; position: relative; --accent: #2aabee; --out: color-mix(in srgb, #2aabee 22%, var(--card)); }
  .top { display: flex; align-items: center; gap: 10px; padding: 8px 12px; border-bottom: 1px solid var(--line); background: var(--card); }
  .back { transform: scaleX(-1); }
  .av { width: 34px; height: 34px; flex: none; border-radius: 50%; display: grid; place-items: center; font-size: 14px; font-weight: 700; color: #fff; background: hsl(var(--h) 55% 52%); }
  .who { flex: 1; min-width: 0; display: flex; flex-direction: column; line-height: 1.25; }
  .who strong { font-size: 14px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .who small { font-size: 12px; color: var(--muted); }
  .icon.on { background: var(--hover); }

  .wall { flex: 1; min-height: 0; position: relative; background: color-mix(in srgb, var(--accent) 8%, var(--well)); overflow: hidden; }
  .wall > .img, .wall > .pat { position: absolute; inset: 0; pointer-events: none; }
  .img { background: center / cover no-repeat; }
  .img.blur { filter: blur(12px); transform: scale(1.06); }
  .wall > .pat { mask-size: 420px auto; -webkit-mask-size: 420px auto; mask-repeat: repeat; -webkit-mask-repeat: repeat; }
  .scroll { position: absolute; inset: 0; overflow: auto; padding: 8px 12px 12px; display: flex; flex-direction: column; gap: 2px; }
  .day, .svc { align-self: center; margin: 8px 0; }
  .day span, .svc span { display: inline-block; padding: 3px 10px; border-radius: 12px; background: rgb(0 0 0 / .28); color: #fff; font-size: 12px; font-weight: 600; backdrop-filter: blur(6px); }
  .more { display: grid; place-items: center; min-height: 28px; }
  .line { display: flex; align-items: flex-end; gap: 6px; max-width: min(560px, 86%); }
  .line.first { margin-top: 6px; }
  .line.out { align-self: flex-end; flex-direction: row-reverse; }
  .line:global(.flash) .bubble { outline: 3px solid var(--accent); }
  .sav { width: 30px; height: 30px; flex: none; border-radius: 50%; display: grid; place-items: center; color: #fff; font-size: 12px; font-weight: 700; }
  .line.last .sav { background: hsl(var(--h) 55% 52%); }
  .bubble[draggable='true'] { cursor: grab; }
  .bubble { position: relative; min-width: 64px; padding: 6px 10px 6px; border-radius: 16px; background: var(--card); color: var(--fg); box-shadow: 0 1px 1px rgb(0 0 0 / .12); font-size: 14px; line-height: 1.4; overflow-wrap: anywhere; display: flex; flex-direction: column; gap: 4px; }
  .line:not(.out).last .bubble { border-bottom-left-radius: 4px; }
  .line.out .bubble { background: var(--out); }
  .line.out.last .bubble { border-bottom-right-radius: 4px; }
  .bubble.media { padding: 3px; }
  .name { font-size: 13px; font-weight: 700; color: hsl(var(--h) 55% 45%); }
  .fwd { font-size: 12px; color: var(--accent); }
  .rep { all: unset; cursor: pointer; display: flex; flex-direction: column; padding: 3px 8px; border-left: 3px solid var(--accent); border-radius: 4px; background: color-mix(in srgb, var(--accent) 10%, transparent); font-size: 12px; max-width: 100%; }
  .rep b { color: var(--accent); }
  .rep span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; color: var(--fg2); }
  .text { white-space: pre-wrap; }
  .text :global(a) { color: var(--accent); }
  .text :global(code), .text :global(pre) { font-family: ui-monospace, monospace; font-size: 13px; background: rgb(0 0 0 / .06); border-radius: 4px; padding: 0 3px; }
  .text :global(pre) { padding: 6px 8px; overflow: auto; white-space: pre; }
  .text :global(blockquote) { margin: 0; padding-left: 8px; border-left: 3px solid var(--accent); }
  .text :global(.spoiler) { background: var(--fg2); color: transparent; border-radius: 3px; cursor: pointer; }
  .text :global(.spoiler:focus) { background: none; color: inherit; }
  .album { display: grid; gap: 2px; border-radius: 12px; overflow: hidden; width: min(360px, 70vw); }
  .album.n2, .album.n4 { grid-template-columns: 1fr 1fr; }
  .album.n3 { grid-template-columns: 2fr 1fr; grid-template-rows: 1fr 1fr; }
  .album.n3 .ph:first-child { grid-row: 1 / 3; }
  .ph { all: unset; cursor: pointer; position: relative; min-height: 110px; background: center / cover no-repeat color-mix(in srgb, var(--fg) 8%, transparent); display: grid; place-items: center; }
  .album.n1 .ph { max-height: 420px; }
  .play { width: 44px; height: 44px; border-radius: 50%; background: rgb(0 0 0 / .45); display: grid; place-items: center; }
  .plus { position: absolute; inset: 0; display: grid; place-items: center; background: rgb(0 0 0 / .45); color: #fff; font-size: 22px; font-weight: 700; }
  .file { all: unset; cursor: pointer; display: flex; align-items: center; gap: 10px; min-width: 200px; }
  .fn { display: flex; flex-direction: column; min-width: 0; }
  .fn strong { font-size: 13px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .fn small { color: var(--muted); font-size: 12px; }
  .sticker { width: 160px; height: 160px; background: center / contain no-repeat; display: grid; place-items: center; font-size: 48px; }
  .web { display: flex; flex-direction: column; gap: 2px; padding: 4px 8px; border-left: 3px solid var(--accent); border-radius: 4px; background: color-mix(in srgb, var(--accent) 8%, transparent); color: inherit; text-decoration: none; font-size: 13px; }
  .web small { color: var(--accent); font-weight: 600; }
  .meta { align-self: flex-end; font-size: 11px; color: var(--muted); display: inline-flex; gap: 3px; align-items: center; margin-top: -2px; }
  .bubble.media .meta { position: absolute; right: 8px; bottom: 8px; padding: 1px 6px; border-radius: 8px; background: rgb(0 0 0 / .4); color: #fff; }
  .reacts { display: flex; flex-wrap: wrap; gap: 4px; }
  .reacts button { min-height: 24px; padding: 0 8px; border-radius: 12px; border: 0; box-shadow: none; background: color-mix(in srgb, var(--accent) 14%, transparent); font-size: 12px; font-weight: 600; color: var(--fg); }
  .reacts button.mine { background: var(--accent); color: #fff; }
  .down { position: absolute; right: 16px; bottom: 16px; width: 40px; height: 40px; border-radius: 50%; padding: 0; transform: rotate(90deg); box-shadow: var(--md, 0 4px 12px rgb(0 0 0 / .2)); }
  .drop { position: absolute; inset: 12px; border: 3px dashed var(--accent); border-radius: 16px; display: grid; place-items: center; background: color-mix(in srgb, var(--accent) 14%, transparent); font-weight: 700; color: var(--fg); pointer-events: none; }

  .compose { border-top: 1px solid var(--line); background: var(--card); padding: 8px 10px; display: flex; flex-direction: column; gap: 6px; }
  .compose progress { width: 100%; height: 4px; }
  .ctxbar { display: flex; align-items: center; gap: 8px; padding: 2px 4px; color: var(--accent); }
  .ctxbar span { flex: 1; min-width: 0; display: flex; flex-direction: column; font-size: 12px; }
  .ctxbar small { color: var(--muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .row { display: flex; align-items: flex-end; gap: 6px; }
  textarea { flex: 1; resize: none; border: 1px solid var(--line); border-radius: 18px; padding: 9px 14px; font: inherit; font-size: 14px; line-height: 1.35; background: var(--bg, var(--card)); color: inherit; max-height: 180px; outline: none; }
  textarea:focus { border-color: var(--accent); }
  .send { width: 40px; height: 40px; border-radius: 50%; padding: 0; border: 0; background: var(--accent); color: #fff; display: grid; place-items: center; }
  .send:disabled { opacity: .45; }
  .err { margin: 0; padding: 6px 12px; background: #fef3f2; color: #b42318; font-size: 13px; }

  .scrim { all: unset; position: fixed; inset: 0; z-index: 30; }
  .menu { position: fixed; z-index: 31; width: 230px; background: var(--card); border: 1px solid var(--line); border-radius: 12px; box-shadow: 0 12px 32px rgb(0 0 0 / .22); padding: 6px; display: flex; flex-direction: column; }
  .menu .quick { display: grid; grid-template-columns: repeat(8, 1fr); padding-bottom: 6px; margin-bottom: 4px; border-bottom: 1px solid var(--line); }
  .menu .quick button { all: unset; cursor: pointer; text-align: center; font-size: 18px; padding: 3px 0; border-radius: 6px; }
  .menu .quick button:hover { background: var(--hover); transform: scale(1.15); }
  .menu [role=menuitem] { all: unset; cursor: pointer; display: flex; gap: 10px; align-items: center; padding: 8px 10px; border-radius: 8px; font-size: 14px; }
  .menu [role=menuitem]:hover { background: var(--hover); }
  .menu .danger { color: #d92d20; }

  .look { position: absolute; right: 10px; top: 54px; z-index: 20; width: min(340px, calc(100% - 20px)); max-height: calc(100% - 70px); overflow: auto; background: var(--card); border: 1px solid var(--line); border-radius: 14px; box-shadow: 0 12px 32px rgb(0 0 0 / .22); padding: 12px; }
  .lh { margin: 4px 0 8px; font-weight: 700; font-size: 13px; }
  .lh small { font-weight: 400; color: var(--muted); }
  .themes, .walls { display: grid; grid-template-columns: repeat(auto-fill, minmax(48px, 1fr)); gap: 6px; margin-bottom: 8px; }
  .themes button, .walls button { aspect-ratio: 3 / 4; min-height: 0; padding: 0; border-radius: 10px; border: 2px solid transparent; box-shadow: inset 0 0 0 1px var(--line); font-size: 20px; position: relative; overflow: hidden; background: var(--hover); }
  .themes button.sel { border-color: var(--accent); }
  .walls .pat span { position: absolute; inset: 0; background: #000; opacity: .35; mask-size: 120px auto; -webkit-mask-size: 120px auto; }
  .reset { width: 100%; }
</style>
