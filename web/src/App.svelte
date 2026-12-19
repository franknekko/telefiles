<script lang="ts">
  import { tr, loc, lang, LANGS, setLang } from './i18n'
  import Feed from './Feed.svelte'
  import ChatPane from './ChatPane.svelte'
  import Tour, { type Step as TourStep } from './Tour.svelte'
  import { renderSVG } from 'uqr'
  import * as S from './stats'
  import FilePane from './FilePane.svelte'
  import { downloadUrl } from './stream'
  import { onMount } from 'svelte'
  import Icon from './Icon.svelte'
  import { pill } from './pill'
  import Viewer from './Viewer.svelte'
  import PaperFolder from './PaperFolder.svelte'
  import FileIcon from './FileIcon.svelte'
  import AudioDock from './AudioDock.svelte'
  import * as A from './audio.svelte'
  import { typeOf, CATS, extOf, type Cat } from './filetypes'
  import * as T from './tg'
  import * as C from './chat'
  import type { Folder, Item } from './tg'
  if (import.meta.env.DEV) (window as any).T = T // for debugging in the browser console

  const thumbs = new Map<string, Promise<string | null>>() // blob URLs of the folder on screen

  // ---------- login ----------
  let phase = $state<'start' | 'login' | 'main'>('start')
  let ask = $state<{ what: 'phone' | 'code' | 'password'; retry: boolean; done: (v: string) => void } | null>(null)
  let answer = $state('')
  let loginError = $state('')
  // QR login (Telegram app → Einstellungen → Geräte → Gerät verbinden): first on the computer, the number first on the phone
  let qrSvg = $state('')
  let qrScanned = $state(false)
  let qrOn = $state(false)
  let toPhone: (() => void) | null = null
  let wantQr = matchMedia('(pointer: fine)').matches
  function qrUi(): T.QrUi | null {
    if (!wantQr) return null
    phase = 'login'; qrOn = true; qrSvg = ''; qrScanned = false
    return {
      show: (url, scanned) => { qrScanned = scanned; if (url) qrSvg = renderSVG(url, { pixelSize: 6, blackColor: '#181d27', whiteColor: '#ffffff' }) },
      switchToPhone: new Promise<void>((r) => (toPhone = r)),
    }
  }
  function usePhone() { wantQr = false; qrOn = false; toPhone?.() }
  function useQr() { location.hash = 'qr'; location.reload() }

  onMount(async () => {
    folders = T.cachedFolders()
    try {
      if (location.hash === '#qr') { wantQr = true; history.replaceState(null, '', location.pathname) }
      await T.login((what, retry) => new Promise((done) => { phase = 'login'; qrOn = false; answer = ''; ask = { what, retry, done } }), qrUi)
      ask = null; phase = 'main'
      T.watchUpdates()
      S.startStats(T.savedId)
      // the folder of last time at once (from the list of the last scan); nothing is written before the new scan knows the hidden folders
      if (location.hash === '#feed' || location.hash === '#chats') { const h = location.hash; history.replaceState(null, '', location.pathname); openFolder(0); history.replaceState(null, '', h); if (h === '#feed') feedOpen = true; else chatsOpen = true }
      else openFolder(Number(location.hash.slice(1)) || 0)
      await refreshFolders()
    } catch (e: any) { phase = 'login'; loginError = e?.message ?? String(e) }
  })
  function submit(e: Event) { e.preventDefault(); if (ask && answer.trim()) { const a = ask; ask = null; a.done(answer.trim()) } }
  async function logout() {
    if (!confirm(tr('Abmelden? Telefiles Web vergisst dann dieses Gerät.'))) return
    await T.tg.logOut(); localStorage.clear(); location.reload()
  }

  // ---------- folders ----------
  let folders = $state<Folder[]>([])
  let scanning = $state(false)
  let scanned = $state(false) // the hidden folders are known: only then anything is written
  const writable = (id: number) => scanned && folders.some((f) => f.id === id && !f.readOnly)
  const ro = (id: number) => !!folders.find((f) => f.id === id)?.readOnly
  let current = $state<Folder | null>(null)
  // the folders opened in the sidebar stay open after reloading the page
  let open = $state(new Set<number>(JSON.parse(localStorage.getItem('tf.open') ?? '[]')))
  $effect(() => { localStorage.setItem('tf.open', JSON.stringify([...open])) })
  // "Ordner ein-/ausblenden" (like the Mac app): every folder with a tick; changes are written at once, the list is read anew on closing
  let visOpen = $state(false), visRows = $state<typeof T.folderRows>([]), visQ = $state(''), visBusy = $state(false), visChanged = false
  function openVis() { appOpen = false; visRows = T.folderRows.map((r) => ({ ...r })); visQ = ''; visChanged = false; visOpen = true }
  async function setVis(rows: typeof visRows, hide: boolean) {
    const ids = rows.filter((r) => r.hidden !== hide).map((r) => r.id)
    if (!ids.length) return
    visBusy = true
    try { await T.setFoldersHidden(ids, hide); for (const r of visRows) if (ids.includes(r.id)) r.hidden = hide; visChanged = true }
    catch (e: any) { error = (hide ? tr('Ausblenden: ') : tr('Einblenden: ')) + (e?.message ?? e) }
    finally { visBusy = false }
  }
  function closeVis() { visOpen = false; if (visChanged) refreshFolders() }
  const visShown = $derived(visRows.filter((r) => !visQ.trim() || r.path.toLowerCase().includes(visQ.trim().toLowerCase())))
  let appOpen = $state(false) // the app's menu (Papierkorb, Rundgang, Abmelden …) next to the tabs
  let feedOpen = $state(location.hash === '#feed')
  // Chats: your Telegram chats as in Telegram itself (also on the phone, where there is no second page)
  let chatsOpen = $state(location.hash === '#chats')
  function openChats() { chatsOpen = true; feedOpen = false; hits = null; query = ''; clearPick(); if (location.hash !== '#chats') history.pushState(null, '', '#chats') }
  function openFeed() { chatsOpen = false; feedOpen = true; hits = null; query = ''; clearPick(); if (location.hash !== '#feed') history.pushState(null, '', '#feed') }
  // install as an app: Chrome/Edge (computer, Android) offer it through an event; iPhone/iPad only through Safari's share menu
  const standalone = matchMedia('(display-mode: standalone)').matches || (navigator as any).standalone === true
  const ios = /iPhone|iPad|iPod/.test(navigator.userAgent) || (navigator.platform === 'MacIntel' && navigator.maxTouchPoints > 1)
  let installEvent = $state<any>(null)
  let installHint = $state(false)
  addEventListener('beforeinstallprompt', (e) => { e.preventDefault(); installEvent = e })
  addEventListener('appinstalled', () => (installEvent = null))
  async function install() {
    if (installEvent) { installEvent.prompt(); await installEvent.userChoice; installEvent = null }
    else installHint = true
  }
  const kids = (id: number | null) => folders.filter((f) => !f.saved && f.parent === id)
  const path = $derived.by(() => {
    const out: Folder[] = []
    for (let f = current; f; f = f.parent != null ? folders.find((x) => x.id === f!.parent) ?? null : null) out.unshift(f)
    if (current && !out[0]?.saved && folders[0]?.saved) out.unshift(folders[0])
    return out
  })
  async function refreshFolders() {
    scanning = true
    const scanT = Date.now()
    try { folders = await T.scanFolders(); T.warmIndex(); if (Date.now() - scanT > 30_000) S.report('hang', tr('Ordner einlesen dauerte {0} s', Math.round((Date.now() - scanT) / 1000)), tr('{0} Ordner', folders.length)); trashedList = T.trashed; scanned = true; bytes = T.folderBytes(); T.measureFolders(folders.filter((f) => !f.saved).map((f) => f.id), (id, b) => (bytes = { ...bytes, [id]: b })); T.pins().then((p) => (pinned = p)).catch(() => {}); T.views().then((v) => (views = v)).catch(() => {}); if (folders[0]?.saved) { open.add(folders[0].id); open = new Set(open) } if (!current || !folders.some((f) => f.id === current!.id)) openFolder(0) }
    catch (e: any) { error = tr('Ordner laden: ') + (e?.message ?? e) + tr(' – neuer Versuch in 30 s.'); setTimeout(refreshFolders, 30_000) }
    finally { scanning = false }
  }

  // ---------- files ----------
  let items = $state<Item[]>([])
  let last = $state(0)
  let loading = $state(false)
  let more = $state(true)
  let error = $state('')
  let query = $state('')
  let hits = $state<Item[] | null>(null)
  let viewing = $state<Item | null>(null)
  let token = 0

  // ---------- Papierkorb ----------
  const trashFolder = $derived<Folder | null>(scanned && T.trashFolderId() ? { id: T.trashFolderId(), title: tr('Papierkorb'), parent: null, color: '#9ca3af', pos: 1e9 } : null)
  const inTrash = $derived(!!current && current.id === trashFolder?.id)

  // live: a change in the open folder (from anywhere) shows at once; deleted things go away
  let liveTimer: any
  T.onChange((c) => {
    if (!current || c.chat !== current.id) return
    if (c.deleted) { const d = new Set(c.deleted); items = items.filter((x) => !x.ids.some((i) => d.has(i))); if (hits) hits = hits.filter((x) => x.chatId !== c.chat || !x.ids.some((i) => d.has(i))); return }
    clearTimeout(liveTimer); liveTimer = setTimeout(softRefresh, 600)
  })
  let paneFolder = $state(0)
  $effect(() => { if (phase === 'main') T.watchFolder([current?.id ?? 0, (splitOn && split === 'files') || (phone && side && mSplit === 'files') ? paneFolder : 0]) })
  async function softRefresh() {
    const f = current, t = token
    if (!f) return
    try {
      const r = await T.loadItems(f.id, 0)
      if (t !== token || current !== f) return
      const keep = r.done ? [] : items.filter((x) => Math.max(...x.ids) < r.last)
      items = [...r.items, ...keep]
    } catch { /* next change tries again */ }
  }
  async function openFolder(id: number) {
    if (tourOpen) tv.opened = true
    const f = folders.find((x) => x.id === id) ?? (id && id === trashFolder?.id ? trashFolder : null) ?? folders[0] ?? null
    if (!f) return
    scope = f.saved || f.id === trashFolder?.id ? null : f
    current = f; feedOpen = false; chatsOpen = false; hits = null; query = ''; selecting = false; chosen = new Set(); cat = 'all'
    if (location.hash !== '#' + f.id) history[location.hash ? 'pushState' : 'replaceState'](null, '', '#' + f.id) // the back button goes to the folder before
    for (let p = f.parent; p != null; p = folders.find((x) => x.id === p)?.parent ?? null) open.add(p)
    items = []; last = 0; more = true; token++; loading = false // a page of the old folder still on its way is dropped
    for (const p of thumbs.values()) p.then((u) => u && URL.revokeObjectURL(u))
    thumbs.clear()
    await loadMore()
  }
  async function loadMore() {
    if (!current || loading || !more) return
    const t = ++token, id = current.id
    loading = true
    try {
      const r = await T.loadItems(id, last)
      if (t !== token) return
      // shortcut: an album split across two pages shows as two posts
      const byKey = new Map(items.map((x) => [x.key, x]))
      items = [...items, ...r.items.filter((x) => !byKey.has(x.key))]; last = r.last; more = !r.done
    } catch (e: any) { error = e?.message ?? String(e) }
    finally { if (t === token) loading = false }
  }
  let searchTimer: any
  let searching = $state(false)
  // searching in the open folder (with its subfolders) until the × of the chip is pressed: then everywhere
  let scope = $state<Folder | null>(null)
  function unscope() { scope = null; onSearch(); searchBox?.focus() }
  let searchBox = $state<HTMLInputElement>()
  let scopeW = $state(0)
  function onSearch() {
    clearTimeout(searchTimer)
    if (!query.trim()) { hits = null; searching = false; return }
    // at once: what matches in the folder on screen (any part of a name); then Telegram's search everywhere
    const q0 = query.trim().toLowerCase()
    const here0 = items.filter((it) => (it.title + ' ' + it.fileName).toLowerCase().includes(q0))
    // and at once what the apps' index knows (like on the Mac and Android: no waiting for Telegram)
    const where0 = scope ? folders.filter((f) => below(scope!.id).includes(f.id)) : folders
    const quick = T.searchQuick(query.trim(), where0)
    const k0 = new Set(quick.map((x) => x.key))
    hits = [...quick, ...here0.filter((x) => !k0.has(x.key))]
    searching = true
    searchTimer = setTimeout(async () => {
      const q = query.trim()
      let local = hits ?? []
      const merge = (r: Item[]) => { if (q !== query.trim()) return; const k = new Set(r.map((x) => x.key)); hits = [...r, ...local.filter((x) => !k.has(x.key))] }
      const sc = scope
      const where = sc ? folders.filter((f) => below(sc.id).includes(f.id)) : folders
      // the apps' index first (instant, also parts of words), Telegram's search adds what is newer
      const fromIdx: Item[] = []
      let fromTg: Item[] = []
      const merge2 = (r?: Item[]) => { if (r) fromTg = r; const k = new Set(fromIdx.map((y) => y.key)); merge([...fromIdx, ...fromTg.filter((x) => !k.has(x.key))]) }
      // the index hits get their real messages (to open, play, download); the quick ones stay on screen meanwhile
      T.hydrate(T.searchQuick(q, where)).then((r) => { fromIdx.push(...r); local = local.filter((x) => x.msgs.length); merge2() }).catch(() => {})
      try { merge2(await T.searchAll(q, where, merge2, !!sc)) } finally { if (q === query.trim()) searching = false }
    }, 150)
  }
  let cat = $state<Cat | 'all'>('all')
  const catOf = (it: Item) => typeOf(it.fileName || it.title, it.kind === 'post' ? 'post' : it.icon).cat
  const all = $derived(hits ?? items)
  const cats = $derived(CATS.filter(([c]) => c === 'all' || all.some((it) => catOf(it) === c)))
  // pinned first, in your order (shared with the apps)
  let pinned = $state<string[]>([])
  const pinIdx = (k: string) => { const i = pinned.indexOf(k); return i < 0 ? 1e9 : i }
  const byPin = <X,>(list: X[], key: (x: X) => string) => list.map((x, i) => [x, pinIdx(key(x)), i] as const).sort((a, b) => a[1] - b[1] || a[2] - b[2]).map((e) => e[0])
  // sorting by a click on a column title (again: the other way round); none = as Telegram gives them, newest first
  type SortKey = 'name' | 'date' | 'size' | 'kind'
  let sort = $state<{ key: SortKey; dir: 1 | -1 } | null>(JSON.parse(localStorage.getItem('tf.sort') ?? 'null'))
  function sortBy(key: SortKey) {
    sort = sort?.key === key ? (sort.dir === (key === 'name' || key === 'kind' ? 1 : -1) ? { key, dir: sort.dir === 1 ? -1 : 1 } : null) : { key, dir: key === 'name' || key === 'kind' ? 1 : -1 }
    localStorage.setItem('tf.sort', JSON.stringify(sort))
  }
  const coll = new Intl.Collator(loc, { numeric: true, sensitivity: 'base' })
  function sorted<X>(list: X[], name: (x: X) => string, date: (x: X) => number, size: (x: X) => number, kind: (x: X) => string): X[] {
    if (!sort) return list
    const { key, dir } = sort
    const f = key === 'name' ? (a: X, b: X) => coll.compare(name(a), name(b)) : key === 'kind' ? (a: X, b: X) => coll.compare(kind(a), kind(b)) || coll.compare(name(a), name(b))
      : key === 'size' ? (a: X, b: X) => size(a) - size(b) : (a: X, b: X) => date(a) - date(b)
    return [...list].sort((a, b) => f(a, b) * dir)
  }
  let bytes = $state<Record<string, number>>(T.folderBytes())
  const totalBytes = (id: number): number | undefined => { const own = bytes[id]; if (own == null) return undefined; return below(id).reduce((a, k) => a + (bytes[k] ?? 0), 0) }
  const shown = $derived(byPin(sorted(cat === 'all' ? all : all.filter((it) => catOf(it) === cat), (it) => it.title, (it) => +it.date, (it) => (it.kind === 'post' ? -1 : it.size), (it) => kindOf(it)), T.pinKeyItem))
  // in "Meine Dateien" also the folders that are in no link post (as on the Mac)
  // searching also finds folders by name (every word, any part), in the folder searched in or everywhere
  const folderHits = $derived.by(() => {
    const ws = T.fold(query.trim()).split(/\s+/).filter(Boolean)
    if (!hits || !ws.length) return []
    const where = scope ? new Set(below(scope.id)) : null
    return folders.filter((f) => !f.saved && f.id !== trashFolder?.id && (!where || (where.has(f.id) && f.id !== scope!.id)) && ws.every((w) => T.fold(f.title).includes(w)))
  })
  const subfolders = $derived(byPin(sorted(hits ? (cat === 'all' ? folderHits : []) : !current || cat !== 'all' ? [] : current.saved ? [...kids(current.id), ...kids(null)] : kids(current.id), (f) => f.title, (f) => f.last ?? 0, (f) => totalBytes(f.id) ?? -1, () => ''), (f) => T.pinKeyFolder(f.id)))

  // ---------- actions ----------
  const fileNameOf = (it: Item) => it.kind === 'file' && it.title.includes('.') ? it.title : it.fileName
  async function save(it: Item) {
    const m = it.msgs.find((x) => x.media)
    if (!m) return
    // through the service worker: the browser's own download, any size, nothing held in memory
    const u = downloadUrl(m, fileNameOf(it))
    if (u) { const a = document.createElement('a'); a.href = u; a.download = fileNameOf(it); a.click(); return }
    const job = { name: it.title, f: 0 }
    jobs = [...jobs, job]
    try {
      // shortcut: the whole file is held in memory before saving (fine up to ~2 GB on a PC, less on phones); a service worker stream would lift that
      const b = await T.download(m, (f) => { job.f = f; jobs = [...jobs] })
      const a = document.createElement('a')
      a.href = URL.createObjectURL(b); a.download = fileNameOf(it)
      a.click(); setTimeout(() => URL.revokeObjectURL(a.href), 60_000)
    } catch (e: any) { error = tr('Download: ') + (e?.message ?? e) }
    finally { jobs = jobs.filter((j) => j !== job) }
  }
  async function rename(it: Item) {
    if (!writable(it.chatId)) return
    const n = prompt(tr('Neuer Name'), it.title)?.trim()
    if (!n || n === it.title) return
    try { await T.rename(it, n); it.title = n; items = [...items]; paneRev++ } catch (e: any) { error = tr('Umbenennen: ') + (e?.message ?? e) }
  }
  // posts: edit the text in place, put several into one, take one apart again (like the apps)
  let editing = $state<{ it: Item; text: string; max: number } | null>(null)
  function editPostUI(it: Item) { editing = { it, text: T.postTextOf(it), max: it.msgs.some((m) => m.media && m.media.type !== 'webpage') ? 1024 : 4096 } }
  async function saveEdit() {
    const e = editing
    if (!e) return
    if (e.text.trim() === T.postTextOf(e.it).trim()) { editing = null; return }
    if (!e.text.trim()) { error = tr('Der Text darf nicht leer sein – zum Löschen: „In den Papierkorb“.'); return }
    busy = tr('Speichere …')
    try { await T.editPost(e.it, e.text.trim()); editing = null; paneRev++ } catch (err: any) { error = tr('Bearbeiten: ') + (/MESSAGE_NOT_MODIFIED/.test(err?.message) ? tr('nichts geändert.') : /TOO_LONG/.test(err?.message) ? tr('Der Text ist zu lang.') : err?.message ?? err) }
    finally { busy = '' }
  }
  async function mergeUI(list: Item[]) {
    if (list.length < 2 || !list.every((it) => writable(it.chatId))) return
    if (!confirm(tr('{0} Einträge zu einem Post zusammenfügen? Danach gibt es nur noch den neuen Post mit allen Dateien und Texten.', list.length))) return
    busy = tr('Füge zusammen …')
    try { await T.mergeItems(list); items = items.filter((x) => !list.includes(x)); clearPick(); paneRev++ } catch (e: any) { error = tr('Zusammenfügen: ') + (e?.message ?? e) }
    finally { busy = '' }
  }
  async function splitUI(it: Item) {
    if (!writable(it.chatId) || !T.canSplit(it)) return
    if (!confirm(tr('„{0}“ in einzelne Einträge aufteilen? Jede Datei wird ein eigener Eintrag, der Text ein eigener Post.', it.title))) return
    busy = tr('Teile auf …')
    try { await T.splitItem(it); items = items.filter((x) => x.key !== it.key); clearPick(); paneRev++ } catch (e: any) { error = tr('Aufteilen: ') + (e?.message ?? e) }
    finally { busy = '' }
  }
  async function del(it: Item) {
    if (!writable(it.chatId)) return
    if (!confirm(tr('„{0}“ in den Papierkorb legen? Er bleibt dort 30 Tage.', it.title))) return
    try { await T.remove(it); items = items.filter((x) => x.key !== it.key); if (hits) hits = hits.filter((x) => x !== it); paneRev++ }
    catch (e: any) { error = e?.message ?? String(e) }
  }

  // ---------- several at once, moving, new folders ----------
  let selecting = $state(false)
  let chosen = $state(new Set<string>()) // item keys, and "f<id>" for folders
  function toggle(k: string) { chosen.has(k) ? chosen.delete(k) : chosen.add(k); chosen = new Set(chosen) }
  const chosenItems = $derived(shown.filter((i) => chosen.has(i.key)))
  const chosenFolders = $derived(subfolders.filter((f) => chosen.has('f' + f.id)))
  let busy = $state('')
  async function each<T>(list: T[], label: string, fn: (x: T) => Promise<void>) {
    let n = 0
    for (const x of list) { busy = `${label} ${++n} / ${list.length} …`; try { await fn(x) } catch (e: any) { error = e?.message ?? String(e) } }
    busy = ''; selecting = false; chosen = new Set()
  }

  let moving = $state<{ items: Item[]; folders: Folder[]; copy?: boolean } | null>(null)
  // every folder as a target, as a tree; not the moved folders themselves or anything below them
  const targets = $derived.by(() => {
    if (!moving) return []
    const skip = new Set(moving.folders.map((f) => f.id))
    const out: { f: Folder; depth: number }[] = []
    const walk = (list: Folder[], depth: number) => { for (const f of list) { if (skip.has(f.id) || f.readOnly) continue; out.push({ f, depth }); walk(kids(f.id), depth + 1) } }
    if (folders[0]?.saved) walk([folders[0]], 0)
    walk(kids(null), 0)
    return out
  })
  async function moveTo(t: Folder) {
    const m = moving; moving = null
    if (m) await transferTo(t, m, !!m.copy)
  }
  async function renameFolder(f: Folder) {
    if (!writable(f.id) || f.saved) return
    const n = prompt(tr('Neuer Name des Ordners'), f.title)?.trim()
    if (!n || n === f.title) return
    busy = tr('Benenne um …')
    try { await T.renameFolder(f.id, n); f.title = n; folders = [...folders] }
    catch (e: any) { error = tr('Umbenennen: ') + (e?.message ?? e) }
    finally { busy = '' }
  }
  // ---------- folder options and pins (shared with the apps through "Telefiles Einstellungen") ----------
  let menu = $state<{ x: number; y: number; up?: boolean; folder?: Folder; item?: Item; many?: boolean } | null>(null)
  function openMenu(e: MouseEvent, t: { folder?: Folder; item?: Item }) {
    const r = (e.currentTarget as HTMLElement).getBoundingClientRect()
    menu = { x: Math.min(r.right, innerWidth - 8), y: r.bottom + 4 > innerHeight - 380 ? Math.max(8, r.top - 4) : r.bottom + 4, up: r.bottom + 4 > innerHeight - 380, ...t }
  }
  // right click, like Finder: on a picked row it acts on all picked ones
  function ctxMenu(e: MouseEvent, k: string) {
    e.preventDefault()
    if (!chosen.has(k)) { chosen = new Set([k]); anchor = lead = k }
    const up = e.clientY > innerHeight - 420
    const base = { x: Math.min(e.clientX + 236, innerWidth - 8), y: up ? e.clientY : e.clientY, up }
    if (chosen.size > 1) menu = { ...base, many: true }
    else if (k.startsWith('f')) menu = { ...base, folder: subfolders.find((f) => 'f' + f.id === k) }
    else menu = { ...base, item: shown.find((i) => i.key === k) }
  }
  let info = $state<Item | null>(null)
  const dur = (sec: number) => sec >= 3600 ? `${Math.floor(sec / 3600)}:${String(Math.floor(sec / 60) % 60).padStart(2, '0')}:${String(sec % 60).padStart(2, '0')}` : `${Math.floor(sec / 60)}:${String(sec % 60).padStart(2, '0')}`
  async function togglePin(k: string) {
    const next = pinned.includes(k) ? pinned.filter((x) => x !== k) : [...pinned, k]
    pinned = next; menu = null
    try { await T.setPins(next) } catch (e: any) { error = tr('Anheften: ') + (e?.message ?? e) }
  }
  async function setColor(f: Folder, i: number) {
    menu = null
    const old = f.color
    f.color = i < 0 ? T.paletteColor(Math.abs(f.id) % 7) : T.paletteColor(i); folders = [...folders]
    try { await T.setFolderColor(f.id, i) } catch (e: any) { f.color = old; folders = [...folders]; error = tr('Farbe: ') + (e?.message ?? e) }
  }
  const below = (id: number): number[] => [id, ...kids(id).flatMap((k) => below(k.id))]
  function dropFolder(f: Folder) {
    const gone = new Set(below(f.id))
    folders = folders.filter((x) => !gone.has(x.id))
    if (current && gone.has(current.id)) openFolder(f.parent ?? 0)
  }
  async function hideFolder(f: Folder) {
    menu = null
    if (!writable(f.id) || !confirm(tr('„{0}“ ausblenden? Er verschwindet mit allen Unterordnern auf allen Geräten aus Telefiles. Wieder einblenden kannst du ihn in der Mac- oder Android-App.', f.title))) return
    try { await T.hideFolder(f.id); dropFolder(f) } catch (e: any) { error = tr('Ausblenden: ') + (e?.message ?? e) }
  }
  async function trashFolderUI(f: Folder) {
    menu = null
    const n = below(f.id).length - 1
    if (!writable(f.id) || !confirm(tr('Ordner „{0}“{1} in den Papierkorb legen? Er bleibt dort 30 Tage und lässt sich wiederherstellen.', f.title, n ? tr(' mit {0} Unterordnern', n) : ''))) return
    try { await T.trashFolder(f.id); dropFolder(f); trashedList = [...trashedList, { ...f, trashed: Math.floor(Date.now() / 1000) }] } catch (e: any) { error = tr('Papierkorb: ') + (e?.message ?? e) }
  }
  let trashedList = $state<Folder[]>([])
  async function restoreFolderUI(f: Folder) {
    busy = tr('Stelle wieder her …')
    try { await T.restoreFolder(f.id); trashedList = trashedList.filter((x) => x.id !== f.id); await refreshFolders() } catch (e: any) { error = tr('Wiederherstellen: ') + (e?.message ?? e) }
    finally { busy = '' }
  }
  async function deleteFolderUI(f: Folder) {
    if (!f.owner) { error = tr('„{0}“ gehört dir nicht. Nur der Besitzer kann einen Kanal löschen.', f.title); return }
    if (T.budget('delete') < 1) { error = tr('Heute wurden schon {0} Kanäle gelöscht. Telegram bremst bei etwa 50 am Tag; Telefiles hört vorher auf, damit dein Konto nicht gesperrt wird. Bitte morgen weiter.', T.DAY_LIMIT); return }
    if (!confirm(tr('Ordner „{0}“ endgültig löschen? Der Telegram-Kanal mit allen Dateien und Posts darin wird für immer gelöscht, auch auf deinem Handy. Das lässt sich nicht rückgängig machen.', f.title))) return
    busy = tr('Lösche …')
    try { await T.deleteFolderForever(f.id); trashedList = trashedList.filter((x) => x.id !== f.id) } catch (e: any) { error = tr('Löschen: ') + (e?.message ?? e) }
    finally { busy = '' }
  }
  const daysLeft = (t?: number) => Math.max(0, Math.ceil(((t ?? 0) + 30 * 86400 - Date.now() / 1000) / 86400))

  // ---- the plus menu (like Android): upload files, a whole folder, a file from the web; create a folder or a note
  let plusOpen = $state(false)
  let dirPicker = $state<HTMLInputElement>()
  $effect(() => {
    if (!plusOpen) return
    const off = (e: Event) => { if (e instanceof KeyboardEvent ? e.key === 'Escape' : !(e.target as Element)?.closest?.('.plusWrap')) plusOpen = false }
    addEventListener('pointerdown', off); addEventListener('keydown', off)
    return () => { removeEventListener('pointerdown', off); removeEventListener('keydown', off) }
  })
  async function uploadDir(list: FileList | null) {
    if (!list?.length || !current || !writable(current.id)) return
    const files = Array.from(list).filter((f) => !/(^|\/)\.[^/]*$/.test(f.webkitRelativePath)) // no hidden files (.DS_Store …)
    const dirs = [...new Set(files.flatMap((f) => { const p = f.webkitRelativePath.split('/').slice(0, -1); return p.map((_, i) => p.slice(0, i + 1).join('/')) }))].sort((a, b) => a.split('/').length - b.split('/').length)
    const left = T.budget('create')
    if (dirs.length > left) { error = limitNote(dirs.length, left, dirs.length === 1 ? tr('neuer Kanal') : tr('neue Kanäle')); return }
    if (!confirm(tr('„{0}“ hochladen: {1} Dateien in {2} {3} (jeder Ordner ist ein Telegram-Kanal).{4} Weiter?', dirs[0], files.length, dirs.length, dirs.length === 1 ? tr('Ordner') : tr('Ordnern'), dirs.length > 1 ? tr(' Zwischen zwei neuen Ordnern wartet Telefiles {0} s – lass die Seite so lange offen.', T.SPACING_S) : ''))) return
    const made = new Map<string, Folder>()
    const base = current
    try {
      for (const d of dirs) {
        const parent = made.get(d.split('/').slice(0, -1).join('/')) ?? base
        const title = d.split('/').pop()!
        busy = tr('Lege „{0}“ an …', title)
        const id = await T.createFolder(title, parent.id, (sec) => (busy = tr('Warte {0} s vor dem nächsten neuen Ordner (Telegram-Schutz) …', sec)))
        const nf: Folder = { id, title, parent: parent.id, color: T.defaultColor(id), pos: 1e6 }
        folders = [...folders, nf]; made.set(d, nf)
      }
      busy = ''
      for (const d of dirs) await uploadFiles(files.filter((f) => f.webkitRelativePath.split('/').slice(0, -1).join('/') === d), made.get(d))
    } catch (e: any) { error = tr('Ordner hochladen: ') + (e?.message ?? e) }
    finally { busy = '' }
  }
  async function fromWeb() {
    if (!current) return
    const clip = await navigator.clipboard?.readText?.().catch(() => '') ?? ''
    const url = prompt(tr('Link zur Datei (direkter Link, z. B. …/datei.pdf). YouTube & Co. lädt nur die Android-App.'), /^https?:\/\//.test(clip) ? clip : '')?.trim()
    if (!url) return
    if (!/^https?:\/\//.test(url)) { error = 'Das ist kein Link (er muss mit http:// oder https:// beginnen).'; return }
    const to = current
    const job = { name: url.split('/').pop() || url, f: 0, up: true }
    jobs = [...jobs, job]
    try {
      if (!(await T.importUrl(to.id, url, (f) => { job.f = f; jobs = [...jobs] }))) {
        if (confirm(tr('Die Datei ließ sich nicht holen (die Seite erlaubt das nicht, oder es ist keine Datei). Stattdessen den Link als Notiz speichern?'))) await T.postText(to.id, url)
      }
    } catch (e: any) { error = tr('Aus dem Web: ') + (e?.message ?? e) }
    finally { jobs = jobs.filter((j) => j !== job) }
  }
  async function newNote() {
    if (!current || !writable(current.id)) return
    const t = prompt('Notiz (wird als Post in diesem Ordner gespeichert)')?.trim()
    if (!t) return
    try { await T.postText(current.id, t) } catch (e: any) { error = tr('Notiz: ') + (e?.message ?? e) }
  }
  async function newFolder() {
    if (!current || !writable(current.id)) return
    const n = prompt(tr('Name des neuen Ordners'))?.trim()
    if (!n) return
    busy = tr('Lege Ordner an …')
    try {
      const id = await T.createFolder(n, current.id)
      folders = [...folders, { id, title: n, parent: current.id, color: T.defaultColor(id), pos: 1e6 }]
    } catch (e: any) { error = tr('Neuer Ordner: ') + (/FLOOD|CHANNELS_TOO_MUCH/.test(e?.message) ? tr('Telegram erlaubt gerade keine neuen Kanäle. Bitte später noch einmal.') : e?.message ?? e) }
    finally { busy = '' }
  }
  async function trashChosen() {
    const list = chosenItems
    if (!list.length || !confirm(tr('{0} Einträge in den Papierkorb legen? Sie bleiben dort 30 Tage.', list.length))) return
    await each(list, tr('Papierkorb'), async (it) => { if (writable(it.chatId)) { await T.remove(it); items = items.filter((x) => x.key !== it.key) } })
  }
  async function restoreItems(list: Item[]) {
    if (!list.length) return
    busy = tr('Stelle wieder her …')
    try { const note = await T.restore(list); items = items.filter((x) => !list.includes(x)); if (note) error = note }
    catch (e: any) { error = tr('Wiederherstellen: ') + (e?.message ?? e) }
    finally { busy = ''; selecting = false; chosen = new Set() }
  }
  async function deleteForever(list: Item[]) {
    if (!list.length || !confirm(tr('{0} endgültig löschen? Das kann nicht rückgängig gemacht werden.', list.length === 1 ? `„${list[0].title}“` : tr('{0} Einträge', list.length)))) return
    try { await T.deleteForever(list); items = items.filter((x) => !list.includes(x)) } catch (e: any) { error = e?.message ?? String(e) }
    selecting = false; chosen = new Set()
  }

  // ---------- like Finder / Explorer on a computer: click selects, double click opens, ⌘/Strg and Shift, keys, drag & drop ----------
  // phones (narrow): laid out like the Android app – tabs at the bottom, search behind a magnifier, sort/filter/view in one row, + at the bottom right
  const phoneQ = matchMedia('(max-width: 767px)')
  let phone = $state(phoneQ.matches)
  phoneQ.addEventListener('change', () => (phone = phoneQ.matches))
  let mSearch = $state(false)
  // "Archivierte Chats" in the app menu: opens the Chats with the archive (on phones on the right page, like the other chats)
  let archiveAt = $state(0)
  function openArchive() { appOpen = false; archiveAt = Date.now(); if (phone) { mSplit = 'chats'; side = true } else openChats() }
  function openMSearch() { mSearch = true; setTimeout(() => searchBox?.focus()) }
  function closeMSearch() { mSearch = false; if (query) { query = ''; onSearch() } }
  const sortNames: Record<SortKey, string> = { name: tr('Name'), date: tr('Datum'), size: tr('Größe'), kind: tr('Art') }
  function setSort(s: typeof sort) { sort = s; localStorage.setItem('tf.sort', JSON.stringify(s)) }
  const deskQ = matchMedia('(hover: hover) and (pointer: fine)')
  let desk = $state(deskQ.matches)
  deskQ.addEventListener('change', () => (desk = deskQ.matches))
  // split view on the computer: a second page on the right (another folder, or the Kanäle), like two tabs side by side
  type Split = 'files' | 'feed' | 'chats'
  const roomQ = matchMedia('(min-width: 1100px)')
  let room = $state(roomQ.matches)
  roomQ.addEventListener('change', (e) => (room = e.matches))
  let split = $state<Split | null>((localStorage.getItem('tf.split') as Split) || null)
  function setSplit(v: Split | null) { split = v; v ? localStorage.setItem('tf.split', v) : localStorage.removeItem('tf.split') }
  const splitOn = $derived(!!split && desk && room)
  // the two bubbles at the bottom (like the Android app): left your files, right a second page – another folder, Chats or Kanäle
  let side = $state(false), mSplit = $state<Split>('files')
  const p2 = $derived(phone && side ? mSplit : split)
  const p2Folder = $derived(folders.find((f) => f.id === paneFolder) ?? folders.find((f) => f.saved))
  function dockLeft() {
    if (side) { side = false; return }
    if (feedOpen || chatsOpen) openFolder(current?.id ?? 0)
    else openFolder(0) // a second tap: back to the start
  }
  function dockRight(v: Split) { mSplit = v; side = true }
  // dragging with the finger (phones have no drag and drop): hold a file, then move – it follows the finger; resting on a bubble
  // opens that page; let go on a folder (or anywhere in the folder of the other page) – same page moves it, the other page copies it
  let tdrag = $state<{ x: number; y: number; n: number } | null>(null)
  function touchDrag(x0: number, y0: number) {
    const l = { items: chosenItems, folders: chosenFolders }
    if (!l.items.length && !l.folders.length) return
    const fromSide = side
    tdrag = { x: x0, y: y0, n: l.items.length + l.folders.length }
    let rest: ReturnType<typeof setTimeout> | undefined, restOn: Element | null = null
    const at = (x: number, y: number) => document.elementFromPoint(x, y)
    const folderAt = (el: Element | null): Folder | undefined => {
      const fid = el?.closest('[data-fid]')?.getAttribute('data-fid')
      if (fid) return folders.find((f) => f.id === Number(fid))
      if (el?.closest('.pane2') && p2 === 'files') return p2Folder
      if (el?.closest('main .list') && !feedOpen && !chatsOpen && !hits) return current ?? undefined
    }
    const move = (e: TouchEvent) => {
      e.preventDefault() // no scrolling while dragging
      const t = e.touches[0]; tdrag = { ...tdrag!, x: t.clientX, y: t.clientY }
      const el = at(t.clientX, t.clientY)
      const f = folderAt(el)
      dropOn = f && el?.closest('[data-fid]') && canDropL(f) ? f.id : 0
      const chip = el?.closest('[data-dock]') ?? null
      if (chip !== restOn) { clearTimeout(rest); restOn = chip; if (chip) rest = setTimeout(() => (chip as HTMLElement).click(), 450) }
    }
    const canDropL = (t: Folder) => writable(t.id) && !l.folders.some((f) => f.id === t.id || below(f.id).includes(t.id))
    const end = (e: TouchEvent) => {
      document.removeEventListener('touchmove', move); document.removeEventListener('touchend', end); document.removeEventListener('touchcancel', end)
      clearTimeout(rest); dropOn = 0
      const t = e.changedTouches[0], el = e.type === 'touchend' && t ? at(t.clientX, t.clientY) : null
      tdrag = null
      if (!el || el.closest('[data-dock]')) return
      const chat = el.closest('[data-chat]')
      if (chat) { dragList = l; chatDrop.drop({ preventDefault() {}, stopPropagation() {}, dataTransfer: { types: ['application/x-telefiles'] } } as any, Number(chat.getAttribute('data-chat')), chat.getAttribute('data-title') ?? tr('Chat')); return }
      const f = folderAt(el)
      if (f && canDropL(f)) transferTo(f, l, side !== fromSide)
    }
    document.addEventListener('touchmove', move, { passive: false }); document.addEventListener('touchend', end); document.addEventListener('touchcancel', end)
  }
  // how wide the left page is in split view (share of both pages); on this device only, like a window size
  let splitAt = $state(Math.min(0.8, Math.max(0.2, Number(localStorage.getItem('tf.splitAt')) || 0.5)))
  function splitDrag(e: PointerEvent) {
    const h = e.currentTarget as HTMLElement, m = document.querySelector('main')!.getBoundingClientRect(), r = h.nextElementSibling!.getBoundingClientRect()
    e.preventDefault(); getSelection()?.removeAllRanges() // dragging the divider must not select text
    h.setPointerCapture(e.pointerId); document.body.classList.add('resizing')
    const move = (ev: PointerEvent) => { splitAt = Math.min(0.8, Math.max(0.2, (ev.clientX - m.left) / (r.right - m.left))) }
    const up = () => { h.removeEventListener('pointermove', move); document.body.classList.remove('resizing'); localStorage.setItem('tf.splitAt', String(splitAt)) }
    h.addEventListener('pointermove', move); h.addEventListener('pointerup', up, { once: true }); h.addEventListener('pointercancel', up, { once: true })
  }
  function splitKey(e: KeyboardEvent) {
    const d = e.key === 'ArrowLeft' ? -0.05 : e.key === 'ArrowRight' ? 0.05 : 0
    if (d) { e.preventDefault(); splitAt = Math.min(0.8, Math.max(0.2, splitAt + d)); localStorage.setItem('tf.splitAt', String(splitAt)) }
  }
  let paneRev = $state(0)
  const wideQ = matchMedia('(min-width: 768px)')
  let wide = $state(wideQ.matches)
  wideQ.addEventListener('change', () => (wide = wideQ.matches))
  // the view, kept per folder on this device (like the Android app): compact list, list, gallery; none chosen = what suits the device
  type View = 'compact' | 'list' | 'gallery'
  let views = $state<Record<string, string>>(T.localViews())
  let mainW = $state(1000)
  const narrow = $derived(mainW < 640) // e.g. the left half in split view: fewer columns, buttons without words
  // phones: no compact rows (too small to tap) – a folder saved as compact shows as the list there
  const small = $derived(!desk || !wide)
  const view = $derived.by<View>(() => { const v = ((views[String(current?.id ?? 0)] as View) ?? (desk && wide && !narrow ? 'compact' : 'list')); return v === 'compact' && small ? 'list' : v })
  // how many tiles stand side by side in the gallery right now
  function galCols() {
    const rows = [...document.querySelectorAll<HTMLElement>('main .list.gallery > .row')]
    if (!rows.length) return 1
    const top = rows[0].offsetTop
    return Math.max(1, rows.filter((r) => r.offsetTop === top).length)
  }
  // the size of the tiles in the gallery (a slider, like Finder's); on this device
  let gal = $state(Number(localStorage.getItem('tf.gal')) || 150)
  $effect(() => { localStorage.setItem('tf.gal', String(gal)) })
  function setView(v: View) { if (!current) return; views = { ...views, [String(current.id)]: v }; T.setView(current.id, v) }
  const icSize = $derived(view === 'compact' ? 22 : view === 'gallery' ? 64 : 40)
  const mac = /Mac|iPhone|iPad/.test(navigator.platform)
  const order = $derived([...subfolders.map((f) => 'f' + f.id), ...shown.map((i) => i.key)])
  let anchor = '', lead = ''
  const selbarOn = $derived(selecting) // only in the select mode (on phones: hold a file); otherwise right click, keys and drag
  // phones and tablets: holding a file or folder for a moment starts the select mode with it chosen (like Telegram or Files)
  let held = false // the click that follows the hold must not open the file
  function hold(node: HTMLElement, k: string) {
    let key = k, t: ReturnType<typeof setTimeout> | undefined, x = 0, y = 0
    const stop = () => { clearTimeout(t); t = undefined }
    const down = (e: PointerEvent) => {
      if (e.pointerType === 'mouse') return
      x = e.clientX; y = e.clientY; stop(); held = false
      t = setTimeout(() => { t = undefined; held = true; selecting = true; chosen = new Set([...chosen, key]); anchor = lead = key; navigator.vibrate?.(15) }, 450)
    }
    const move = (e: PointerEvent) => {
      if (t && Math.hypot(e.clientX - x, e.clientY - y) > 10) stop() // scrolling, not holding
      else if (held && !tdrag && phone && Math.hypot(e.clientX - x, e.clientY - y) > 12) touchDrag(e.clientX, e.clientY)
    }
    const noScroll = (e: TouchEvent) => { if (held && phone) e.preventDefault() } // after the long press the finger drags, the list stays
    const click = (e: MouseEvent) => { if (held) { held = false; e.preventDefault(); e.stopImmediatePropagation() } }
    const menu = (e: Event) => { if (held || t) e.preventDefault() } // no browser menu on the long press
    node.addEventListener('pointerdown', down); node.addEventListener('pointermove', move)
    node.addEventListener('pointerup', stop); node.addEventListener('pointercancel', stop)
    node.addEventListener('click', click, true); node.addEventListener('contextmenu', menu); node.addEventListener('touchmove', noScroll, { passive: false })
    return {
      update(k2: string) { key = k2 },
      destroy() { stop(); node.removeEventListener('pointerdown', down); node.removeEventListener('pointermove', move); node.removeEventListener('touchmove', noScroll); node.removeEventListener('pointerup', stop); node.removeEventListener('pointercancel', stop); node.removeEventListener('click', click, true); node.removeEventListener('contextmenu', menu) },
    }
  }
  function pick(e: MouseEvent | KeyboardEvent, k: string) {
    const add = mac ? e.metaKey : e.ctrlKey
    if (e.shiftKey && anchor && order.includes(anchor)) {
      const [a, b] = [order.indexOf(anchor), order.indexOf(k)].sort((x, y) => x - y)
      chosen = new Set([...(add ? chosen : []), ...order.slice(a, b + 1)])
    } else if (add) { toggle(k); anchor = k }
    else { chosen = new Set([k]); anchor = k }
    lead = k
  }
  function rowClick(e: MouseEvent, k: string, open: () => void) {
    if (selecting) { toggle(k); if (!chosen.size && !desk) selecting = false; return } // the last one unticked on a phone: out of the select mode
    if (!desk) return open()
    pick(e, k)
  }
  const openKey = (k: string) => {
    if (k.startsWith('f')) openFolder(Number(k.slice(1)))
    else { const it = shown.find((i) => i.key === k); if (it) open1(it) }
  }
  function clearPick() { chosen = new Set(); anchor = lead = ''; selecting = false }
  function scrollToKey(k: string) { document.querySelector(`[data-k="${CSS.escape(k)}"]`)?.scrollIntoView({ block: 'nearest' }) }

  // copy, cut, paste: inside Telefiles (files are forwarded, folders can only be moved)
  let clip = $state<{ cut: boolean; items: Item[]; folders: Folder[] } | null>(null)
  function toClip(cut: boolean) {
    if (!chosen.size) return
    clip = { cut, items: chosenItems, folders: chosenFolders }
    flash = tr('{0} {1} – mit {2}V in einem Ordner einfügen', chosen.size, cut ? tr('ausgeschnitten') : tr('kopiert'), mac ? '⌘' : tr('Strg+'))
  }
  let flash = $state('')
  $effect(() => { if (flash) { const t = setTimeout(() => (flash = ''), 3500); return () => clearTimeout(t) } })
  async function transferTo(t: Folder, list: { items: Item[]; folders: Folder[] }, copy: boolean) {
    if (!writable(t.id)) { error = ro(t.id) ? tr('Dieser Ordner ist mit dir nur zum Lesen geteilt.') : tr('Einen Moment – die Ordner werden noch geladen.'); return }
    if (copy && list.folders.length && !(await copyFolders(list.folders, t))) return
    const its = list.items.filter((it) => it.chatId !== t.id || copy)
    await each(its, copy ? 'Kopiere' : 'Verschiebe', async (it) => {
      if (copy) await T.copyItem(it, t.id)
      else if (writable(it.chatId)) { await T.moveItem(it, t.id); items = items.filter((x) => x.key !== it.key) }
    })
    if (!copy) await each(list.folders, tr('Verschiebe Ordner'), async (f) => {
      if (!writable(f.id) || f.parent === t.id || f.id === t.id || below(f.id).includes(t.id)) return
      await T.moveFolder(f.id, f.parent, t.id)
      f.parent = t.id; folders = [...folders]
    })
    if (current?.id === t.id && its.length) openFolder(t.id)
    paneRev++
  }
  // a copied folder is a new channel (with its subfolders as new channels too) and everything in it forwarded
  const limitNote = (n: number, left: number, what: string) =>
    tr('Das wären {0} {1}. Telegram sperrt Konten, die zu viele Kanäle auf einmal anlegen. Telefiles legt deshalb (wie die Android-App) höchstens {2} am Tag an, mit {3} s Pause dazwischen – heute gehen noch {4}. Es wurde nichts kopiert. Bitte kopiere weniger Ordner auf einmal und mach den Rest langsam, z. B. morgen.', n, what, T.DAY_LIMIT, T.SPACING_S, left)
  async function copyFolders(list: Folder[], t: Folder): Promise<boolean> {
    if (list.some((f) => below(f.id).includes(t.id))) { error = tr('Ein Ordner lässt sich nicht in sich selbst kopieren.'); return false }
    const n = list.reduce((a, f) => a + below(f.id).length, 0)
    const left = T.budget('create')
    if (n > left) { error = limitNote(n, left, n === 1 ? tr('neuer Kanal') : tr('neue Kanäle')); return false }
    if (n > T.joinRoom()) { error = tr('Das wären {0} neue Kanäle, du kannst aber nur noch {1} beitreten, bevor du an Telegrams Grenze (500, mit Premium 1000 Kanäle und Gruppen) kommst. Telefiles hält 10 % Abstand. Bitte erst alte Kanäle löschen oder verlassen.', n, T.joinRoom()); return false }
    if (!confirm(tr('{0} angelegt (jeder Ordner ist ein Telegram-Kanal) und alle Dateien und Posts hineinkopiert.{1} Weiter?', n === 1 ? tr('Ein neuer Ordner wird') : tr('{0} neue Ordner werden', n), n > 1 ? tr(' Zwischen zwei neuen Ordnern wartet Telefiles {0} s (ca. {1} min) – lass die Seite so lange offen.', T.SPACING_S, Math.ceil(((n - 1) * T.SPACING_S) / 60)) : ''))) return false
    const one = async (f: Folder, into: Folder, title: string) => {
      busy = tr('Lege „{0}“ an …', title)
      const id = await T.createFolder(title, into.id, (sec) => (busy = tr('Warte {0} s vor dem nächsten neuen Ordner (Telegram-Schutz) …', sec)))
      const nf: Folder = { id, title, parent: into.id, color: f.color, pos: 1e6 }
      folders = [...folders, nf]
      const idx = T.PALETTE_NAMES.findIndex((_, i) => T.paletteColor(i) === f.color)
      if (idx >= 0 && f.color !== T.defaultColor(id)) await T.setFolderColor(id, idx).catch(() => {})
      await T.copyContents(f.id, id, (k) => (busy = tr('Kopiere „{0}“: {1} Einträge …', title, k)))
      for (const k of kids(f.id).filter((x) => x.id !== id)) await one(k, nf, k.title)
    }
    try { for (const f of list) await one(f, t, f.parent === t.id ? f.title + ' Kopie' : f.title) }
    catch (e: any) { error = tr('Kopieren: ') + (/FLOOD|CHANNELS_TOO_MUCH/.test(e?.message) ? tr('Telegram bremst gerade. Bitte später den Rest kopieren – was schon kopiert ist, bleibt.') : e?.message ?? e) }
    finally { busy = '' }
    return true
  }
  async function paste(e: ClipboardEvent) {
    if (phase !== 'main' || typing(e)) return
    const files = e.clipboardData?.files
    if (files?.length) { e.preventDefault(); return uploadFiles(files) }
    if (!clip || !current || hits || inTrash) return
    e.preventDefault()
    const c = clip
    if (c.cut) clip = null
    await transferTo(current, c, !c.cut)
  }
  const typing = (e: Event) => { const t = e.target as HTMLElement; return t?.tagName === 'INPUT' || t?.tagName === 'TEXTAREA' || t?.isContentEditable }
  async function trashPicked() {
    if (inTrash) return deleteForever(chosenItems)
    const fs = chosenFolders.filter((f) => writable(f.id))
    if (!fs.length) return trashChosen()
    if (fs.length === 1 && !chosenItems.length) return trashFolderUI(fs[0])
    const sub = fs.reduce((a, f) => a + below(f.id).length - 1, 0)
    const its = chosenItems.filter((it) => writable(it.chatId))
    if (!confirm(tr('{0} Ordner{1}{2} in den Papierkorb legen? Sie bleiben dort 30 Tage und lassen sich wiederherstellen.', fs.length, sub ? tr(' (mit {0} Unterordnern)', sub) : '', its.length ? tr(' und {0} Dateien', its.length) : ''))) return
    busy = tr('Papierkorb …')
    try {
      await T.trashFolder(fs.map((f) => f.id)) // one change in the shared settings: no Telegram limit involved
      const now = Math.floor(Date.now() / 1000)
      trashedList = [...trashedList, ...fs.map((f) => ({ ...f, trashed: now }))]
      for (const f of fs) dropFolder(f)
    } catch (e: any) { error = tr('Papierkorb: ') + (e?.message ?? e) }
    finally { busy = '' }
    await each(its, tr('Papierkorb'), async (it) => { await T.remove(it); items = items.filter((x) => x.key !== it.key) })
  }
  function keys(e: KeyboardEvent) {
    if (e.key === 'Escape' && (menu || info || installHint)) { menu = null; info = null; installHint = false; return }
    if (phase !== 'main' || typing(e) || menu || moving || viewing || installHint) return
    const mod = mac ? e.metaKey : e.ctrlKey
    const k = e.key
    const one = chosen.size === 1 ? [...chosen][0] : ''
    if (mod && k.toLowerCase() === 'a') { chosen = new Set(order); anchor = order[0] ?? ''; lead = order.at(-1) ?? '' }
    else if (mod && k.toLowerCase() === 'c') toClip(false)
    else if (mod && k.toLowerCase() === 'x') toClip(true)
    else if (mod && e.shiftKey && k.toLowerCase() === 'n') newFolder()
    else if (mod && k.toLowerCase() === 'o' && one) openKey(one)
    else if (mod && k === 'ArrowDown' && one) openKey(one)
    else if ((mod && k === 'ArrowUp') || (!mac && k === 'Backspace') || (e.altKey && k === 'ArrowLeft')) { const p = path.at(-2); if (p) openFolder(p.id) }
    else if (k === 'Delete' || (mod && k === 'Backspace')) { if (chosen.size) trashPicked() }
    else if (k === 'Enter' && one) { if (mac) { if (one.startsWith('f')) { const f = subfolders.find((x) => 'f' + x.id === one); if (f) renameFolder(f) } else { const it = chosenItems[0]; if (it?.kind === 'file') rename(it) } } else openKey(one) }
    else if (k === 'F2' && one) { if (one.startsWith('f')) { const f = subfolders.find((x) => 'f' + x.id === one); if (f) renameFolder(f) } else if (chosenItems[0]?.kind === 'file') rename(chosenItems[0]) }
    else if (k === ' ' && one && !one.startsWith('f')) { const it = shown.find((i) => i.key === one); if (it) { quick = true; viewing = it } } // like Quick Look
    else if (k === 'Escape') { if (chosen.size || selecting) clearPick(); else return }
    else if (k === 'ArrowDown' || k === 'ArrowUp' || k === 'Home' || k === 'End' || (view === 'gallery' && (k === 'ArrowLeft' || k === 'ArrowRight'))) {
      if (!order.length) return
      const i = order.indexOf(lead)
      // in the gallery: left/right one tile, up/down one row (as many tiles as stand side by side)
      const step = k === 'ArrowLeft' ? -1 : k === 'ArrowRight' ? 1 : (k === 'ArrowDown' ? 1 : -1) * (view === 'gallery' ? galCols() : 1)
      const n = k === 'Home' ? 0 : k === 'End' ? order.length - 1 : i < 0 ? 0 : Math.max(0, Math.min(order.length - 1, i + step))
      if (e.shiftKey && anchor) { const [a, b] = [order.indexOf(anchor), n].sort((x, y) => x - y); chosen = new Set(order.slice(a, b + 1)) }
      else { chosen = new Set([order[n]]); anchor = order[n] }
      lead = order[n]; scrollToKey(lead)
    }
    else return
    e.preventDefault()
  }

  // drag rows onto a folder (list, sidebar, path): move; with ⌥/Strg held: copy. Files from the computer onto a folder: upload there.
  let dragList: { items: Item[]; folders: Folder[]; chat?: boolean } | null = null // chat: from a chat – always copied, never moved
  let dropOn = $state(0)
  function dragStart(e: DragEvent, k: string) {
    if (!chosen.has(k)) { chosen = new Set([k]); anchor = lead = k }
    dragList = { items: chosenItems, folders: chosenFolders }
    // one file can also be dropped onto the desktop or into a Finder/Explorer window (Chrome and Edge)
    const it = chosen.size === 1 ? chosenItems[0] : undefined
    const m = it?.msgs.find((x) => x.media)
    const u = it && m && downloadUrl(m, fileNameOf(it))
    if (u) e.dataTransfer!.setData('DownloadURL', `${T.mimeOf(m!)}:${fileNameOf(it!).replace(/:/g, '_')}:${location.origin}${u}`)
    e.dataTransfer!.effectAllowed = 'copyMove'
    e.dataTransfer!.setData('application/x-telefiles', String(chosen.size))
    const n = chosen.size
    if (n > 1) { const g = document.createElement('div'); g.className = 'dragBadge'; g.textContent = tr('{0} Objekte', n); document.body.append(g); e.dataTransfer!.setDragImage(g, 10, 10); setTimeout(() => g.remove()) }
  }
  // a folder of the sidebar dragged onto another one (the selection of the list is left as it is)
  function treeDragStart(e: DragEvent, f: Folder) {
    dragList = { items: [], folders: [f] }
    e.dataTransfer!.effectAllowed = 'copyMove'
    e.dataTransfer!.setData('application/x-telefiles', '1')
  }
  // like Finder/Explorer between two windows: dragging moves, with ⌘ (Mac) or Strg (Windows) held it copies (⌥ also copies)
  const copyKey = (e: DragEvent) => e.altKey || (mac ? e.metaKey : e.ctrlKey)
  function canDrop(t: Folder) { return writable(t.id) && !(dragList?.folders.some((f) => f.id === t.id || below(f.id).includes(t.id))) }
  function dragOver(e: DragEvent, t: Folder) {
    const ours = e.dataTransfer?.types.includes('application/x-telefiles')
    if (!ours && !e.dataTransfer?.types.includes('Files')) return
    if (ours ? !canDrop(t) : !writable(t.id)) return
    e.preventDefault(); e.stopPropagation()
    e.dataTransfer!.dropEffect = ours && (copyKey(e) || dragList?.chat) ? 'copy' : ours ? 'move' : 'copy'
    dropOn = t.id; dragging = false
  }
  async function dropTo(e: DragEvent, t: Folder) {
    e.preventDefault(); e.stopPropagation(); dropOn = 0
    if (e.dataTransfer?.types.includes('application/x-telefiles')) {
      const l = dragList; dragList = null
      if (l && canDrop(t)) await transferTo(t, l, copyKey(e) || !!l.chat)
    } else uploadFiles(e.dataTransfer?.files ?? null, t)
  }

  // dragging onto a chat (the open conversation or a chat in the list) sends it there – after asking, since someone else gets it
  type DropIn = { over: (e: DragEvent) => boolean; drop: (e: DragEvent, chatId: number, title: string) => void }
  const chatDrop: DropIn = {
    over(e) {
      const t = e.dataTransfer?.types
      if (!t || !(t.includes('application/x-telefiles') ? dragList?.items.length : t.includes('Files'))) return false
      e.preventDefault(); e.dataTransfer!.dropEffect = 'copy'; return true
    },
    async drop(e, chatId, title) {
      e.preventDefault(); e.stopPropagation()
      if (e.dataTransfer?.types.includes('application/x-telefiles')) {
        const l = dragList; dragList = null
        const its = (l?.items ?? []).filter((it) => it.chatId !== chatId)
        if (l?.folders.length && !its.length) { error = tr('Ordner lassen sich nicht in einen Chat ziehen – nur Dateien, Posts und Nachrichten.'); return }
        if (!its.length || !confirm(tr('{0} an „{1}“ senden?', its.length === 1 ? `„${its[0].title}“` : tr('{0} Objekte', its.length), title))) return
        for (const it of its) {
          try { await T.sendToChat(it, chatId, !!l?.chat) } catch (err: any) { error = tr('„{0}“ an „{1}“: ', it.title, title) + (err?.message ?? err); break }
        }
      } else {
        const files = [...(e.dataTransfer?.files ?? [])]
        if (!files.length || !confirm(tr('{0} an „{1}“ senden?', files.length === 1 ? `„${files[0].name}“` : tr('{0} Dateien', files.length), title))) return
        for (const f of files) {
          const job = { name: f.name, f: 0, up: true }
          jobs = [...jobs, job]
          try { await C.sendFile(chatId, f, '', undefined, (p) => { job.f = p; jobs = [...jobs] }) }
          catch (err: any) { error = tr('„{0}“ an „{1}“: ', f.name, title) + (err?.message ?? err); break }
          finally { jobs = jobs.filter((j) => j !== job) }
        }
      }
    },
  }

  // ---------- uploads ----------
  let jobs = $state<{ name: string; f: number; up?: boolean }[]>([])
  let dragging = $state(false)
  let picker = $state<HTMLInputElement>()
  async function uploadFiles(files: FileList | File[] | null, target?: Folder) {
    if (!files?.length || !current) return
    const to = target ?? current
    if (!writable(to.id)) { error = ro(to.id) ? tr('Dieser Ordner ist mit dir nur zum Lesen geteilt.') : tr('Einen Moment – die Ordner werden noch geladen.'); return }
    for (const file of Array.from(files)) {
      if (file.size > 2_000_000_000) { error = tr('„{0}“ ist größer als 2 GB – das geht nur mit der Mac- oder Android-App (ZIP-Teile).', file.name); continue }
      const job = { name: file.name, f: 0, up: true }
      jobs = [...jobs, job]
      try { await T.upload(to.id, file, (f) => { job.f = f; jobs = [...jobs] }) }
      catch (e: any) { error = `„${file.name}“: ` + (e?.message ?? e) }
      finally { jobs = jobs.filter((j) => j !== job) }
    }
    if (current?.id === to.id) openFolder(to.id)
  }

  // thumbnails only when the row is on screen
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
    io.observe(node)
    return { destroy: () => io.disconnect() }
  }
  function endOfList(node: HTMLElement) {
    const io = new IntersectionObserver(([e]) => { if (e.isIntersecting) loadMore() }, { rootMargin: '600px' })
    io.observe(node)
    return { destroy: () => io.disconnect() }
  }
  // like the Android app: date · length (or picture size) · size · type
  const mediaOf = (it: Item) => it.msgs.find((m) => m.media)?.media as any
  const lenOf = (it: Item) => { const m = mediaOf(it); return m?.duration > 0 ? dur(Math.round(m.duration)) : m?.type === 'photo' && m.width ? `${m.width} × ${m.height}` : '' }
  // the columns of the list view can be made wider or narrower; the borders trade width between neighbours,
  // so the columns together never get wider than the page (Name takes what is left, at least MIN_NAME)
  const COLS = { date: 120, size: 84, kind: 110 }
  let cols = $state<typeof COLS>({ ...COLS, ...JSON.parse(localStorage.getItem('tf.cols') ?? '{}') })
  function colDrag(e: PointerEvent, k: 'date' | 'size' | 'kind') {
    e.preventDefault(); e.stopPropagation(); getSelection()?.removeAllRanges()
    const h = e.currentTarget as HTMLElement, x0 = e.clientX, start = { ...colsFit }
    const head = h.closest('.thead') as HTMLElement, name = head.querySelector('.th1') as HTMLElement
    const room = name.getBoundingClientRect().width - 34 - 140 // what Name can still give away (its icon space and at least 140 px stay)
    const MIN = 48
    h.setPointerCapture(e.pointerId); document.body.classList.add('resizing')
    const move = (ev: PointerEvent) => {
      const dx = ev.clientX - x0
      if (k === 'date') { const d = Math.max(-room, Math.min(start.date - MIN, dx)); cols = { ...start, date: start.date - d } } // Name | Datum
      else if (k === 'size') { const d = Math.max(MIN - start.date, Math.min(start.size - MIN, dx)); cols = { ...start, date: start.date + d, size: start.size - d } } // Datum | Größe
      else { const d = Math.max(MIN - start.size, Math.min(start.kind - MIN, dx)); cols = { ...start, size: start.size + d, kind: start.kind - d } } // Größe | Art
    }
    const up = () => { h.removeEventListener('pointermove', move); document.body.classList.remove('resizing'); localStorage.setItem('tf.cols', JSON.stringify(cols)) }
    h.addEventListener('pointermove', move); h.addEventListener('pointerup', up, { once: true }); h.addEventListener('pointercancel', up, { once: true })
  }
  // a page made narrower later (window, split view): the columns shrink with it, Name keeps its 140 px
  const colsFit = $derived.by(() => {
    const avail = mainW - 2 * 24 - 34 - 140 - 64 - 85 // page minus padding, icon, Name, buttons and gaps
    const sum = cols.date + cols.size + cols.kind
    const f = avail > 0 && sum > avail ? avail / sum : 1
    return { date: Math.round(cols.date * f), size: Math.round(cols.size * f), kind: Math.round(cols.kind * f) }
  })
  function colsReset() { cols = { ...COLS }; localStorage.removeItem('tf.cols') }
  const kindOf = (it: Item) => it.kind === 'post' ? tr('Post') : (extOf(it.fileName) || extOf(it.title)).toUpperCase() || ({ photo: 'Foto', video: tr('Video'), audio: tr('Audio') } as any)[it.icon] || tr('Datei')
  const sub2 = (it: Item) => it.kind === 'post' ? `${shortDate(it.date)} · ${it.sub}` : [shortDate(it.date), lenOf(it), T.fmtSize(it.size), kindOf(it)].filter(Boolean).join(' · ')
  function shortDate(d: Date) {
    const now = new Date()
    if (d.toDateString() === now.toDateString()) return tr('Heute, ') + d.toLocaleTimeString(loc, { hour: '2-digit', minute: '2-digit' })
    return d.toLocaleDateString(loc, d.getFullYear() === now.getFullYear() ? { day: 'numeric', month: 'short' } : { day: 'numeric', month: 'short', year: 'numeric' })
  }
  // audio plays in the player at the bottom (the folder is the queue), everything else opens full screen
  // the tour on the first start (on this device), while the folders are read for the first time
  let statsOffNow = $state(S.statsOff())
  let tourOpen = $state(false)
  $effect(() => { if (phase === 'main' && !localStorage.getItem('tf.tour')) tourOpen = true })
  function endTour() { tourOpen = false; localStorage.setItem('tf.tour', '1') }
  // what the user did during the current step (reset when a step starts): the tour moves on once the task is done
  let tv = $state({ opened: false, qstep: false })
  function tourStep() { tv = { opened: false, qstep: false }; plusOpen = false }
  function startTour() { appOpen = false; tourOpen = true }
  const K = mac ? '⌘' : tr('Strg')
  const tourSteps = $derived<TourStep[]>([
    { title: tr('Willkommen bei Telefiles'), text: tr('Jeder Ordner hier ist ein Telegram-Kanal – deine Dateien bleiben bei Telegram, auf allen Geräten gleich. In ein paar kurzen Schritten probierst du die wichtigsten Dinge selbst aus. Nichts davon verändert deine Dateien.') },
    { target: '.ltabs', title: tr('Dateien, Kanäle, Chats'), text: tr('Oben wechselst du zwischen deinen Ordnern („Dateien“), deinen Kanälen als Feed und deinen Telegram-Chats.') },
    { target: '.list', title: tr('Einen Ordner öffnen'), text: tr('Hier stehen deine Ordner und Dateien. Über den Pfad oben kommst du wieder zurück. Dateien und Ordner lassen sich auf einen Ordner oder den Pfad ziehen.'), task: tr('Öffne einen Ordner'), done: () => tv.opened },
    { target: '.upBtn', title: tr('Neu: hochladen, anlegen, aus dem Web'), text: tr('Hier lädst du Dateien oder ganze Ordner hoch, legst Ordner und Notizen an – und holst mit „Aus dem Web“ eine Datei per Link direkt in den Ordner, ohne Umweg über deinen Computer.'), task: tr('Öffne das Menü „Neu“'), done: () => plusOpen, wait: () => !scanned },
    ...(desk ? [
      { target: '.list', title: tr('Schnell reinschauen'), text: tr('Wie Quick Look am Mac: Datei anklicken, Leertaste drücken – eine kleine Vorschau öffnet sich. Mit den Pfeiltasten gehst du zur nächsten Datei, Leertaste oder Esc schließt sie.'), task: tr('Datei anklicken, Leertaste, dann ↓ drücken'), done: () => tv.qstep },
      { target: '.search', title: tr('Suchen – überall oder nur hier'), text: tr('Die Suche findet Dateien und Posts in allen Ordnern, auch Wortteile. Bist du in einem Ordner, steht vorne „in …“: dann wird nur dort gesucht. Mit × oder Rücktaste suchst du wieder überall.'), task: tr('Suche nach irgendetwas'), done: () => query.trim().length >= 2 },
      { title: tr('Ziehen verschiebt, mit {0} wird kopiert', K), text: tr('Wie im {0}: Dateien und Ordner auf einen Ordner, auf den Pfad oben oder auf die andere Seite ziehen verschiebt sie. Hältst du beim Loslassen {1} gedrückt, wird kopiert. Probier es hier aus:', mac ? 'Finder' : 'Explorer', K), practice: 'drag' as const, task: tr('Beides einmal ausprobieren') },
      ...(room ? [{ target: '.upBtn, .splitBtn, .pane2', title: tr('Zwei Seiten nebeneinander'), text: tr('Unter „+ Neu“ → „Neuer Tab“ öffnest du eine zweite Seite: einen anderen Ordner oder deine Kanäle – wie zwei Tabs. Zwischen beiden Seiten kannst du ziehen.'), task: tr('Öffne die zweite Seite'), done: () => splitOn }] : []),
    ] : []),
    { target: '.feedNode', title: tr('Kanäle als Feed'), text: tr('Alle Kanäle, denen du folgst, als ein Feed – Neues zuerst. Kanäle, die dich nicht interessieren, blendest du dort aus; das gilt dann auch in der Android-App.'), task: tr('Öffne „Kanäle“ oben'), done: () => feedOpen },
    { target: '.tourBtn', title: tr('Das war’s!'), text: tr('Den Rundgang, den Papierkorb und „Abmelden“ findest du jederzeit im Menü oben rechts (☰).') },
  ])
  const demo = [{ t: tr('Fotos'), c: '#2aabee', s: tr('Beispiel · 2 Unterordner') }, { t: tr('Projekte'), c: '#f4a259', s: tr('Beispiel · 5 Unterordner') }, { t: tr('Rechnungen'), c: '#8bc48a', s: tr('Beispiel') }]
  // Quick Look (space): a smaller preview; the arrow keys go to the next or previous file, like in Finder
  let quick = $state(false)
  function quickStep(d: number) {
    const keys = order.filter((k) => !k.startsWith('f'))
    const i = keys.indexOf(viewing?.key ?? '')
    const k = keys[i + d]
    const it = k && shown.find((x) => x.key === k)
    if (!it) return
    viewing = it; chosen = new Set([k]); anchor = lead = k; scrollToKey(k); tv.qstep = true
  }
  function open1(it: Item) { if (!it.msgs.length) return; if (it.kind === 'file' && A.audioMsg(it)) A.play(it, shown); else viewing = it }
  const fmtDate = shortDate
  const folderTitle = (id: number) => folders.find((f) => f.id === id)?.title ?? ''
</script>

<svelte:window
  onkeydown={keys}
  onpaste={paste}
  ondragend={() => { dropOn = 0; dragList = null }}
  onpopstate={() => { if (phase !== 'main') return; if (location.hash === '#feed') { chatsOpen = false; feedOpen = true; return } if (location.hash === '#chats') { feedOpen = false; chatsOpen = true; return } const id = Number(location.hash.slice(1)); if (id && (id !== current?.id || feedOpen || chatsOpen)) openFolder(id) }}
  ondragover={(e) => { if (phase === 'main' && e.dataTransfer?.types.includes('Files')) { e.preventDefault(); dragging = true } }}
  ondragleave={(e) => { if (!e.relatedTarget) dragging = false }}
  ondrop={(e) => { e.preventDefault(); dragging = false; if (!e.dataTransfer?.types.includes('application/x-telefiles')) uploadFiles(e.dataTransfer?.files ?? null) }}
/>


{#if phase === 'start'}
  <div class="center"><div class="spinner" aria-label={tr('Lädt')}></div></div>
{:else if phase === 'login'}
  <div class="center">
    <form class="login" onsubmit={submit}>
      <img src="/icon-192.png" alt="" width="72" height="72" />
      <h1>Telefiles</h1>
      {#if qrOn && !ask}
        <div class="qr" aria-label={tr('QR-Code zum Anmelden')}>{#if qrSvg && !qrScanned}{@html qrSvg}{:else}<div class="spinner"></div>{/if}</div>
        {#if qrScanned}<p class="hint">{tr('Gescannt – Anmeldung läuft …')}</p>
        {:else}<ol class="steps"><li>{tr('Öffne Telegram auf deinem Handy')}</li><li>{tr('Einstellungen → Geräte →')} <b>{tr('Gerät verbinden')}</b></li><li>{tr('Scanne diesen Code')}</li></ol>{/if}
        <button type="button" class="link" onclick={usePhone}>{tr('Stattdessen mit Telefonnummer anmelden')}</button>
      {:else if ask}
        <label for="ans">{ask.what === 'phone' ? tr('Telefonnummer (mit +49 …)') : ask.what === 'code' ? tr('Code aus Telegram') : tr('Telegram-Passwort (Zwei-Schritt)')}</label>
        <!-- svelte-ignore a11y_autofocus -->
        <input id="ans" autofocus bind:value={answer} type={ask.what === 'password' ? 'password' : ask.what === 'phone' ? 'tel' : 'text'}
          autocomplete={ask.what === 'password' ? 'current-password' : ask.what === 'phone' ? 'tel' : 'one-time-code'} inputmode={ask.what === 'code' ? 'numeric' : undefined} />
        {#if ask.retry}<p class="err">{tr('Das war nicht richtig. Bitte noch einmal.')}</p>{/if}
        {#if ask.what === 'code'}<p class="hint">{tr('Telegram hat dir den Code in die Telegram-App geschickt.')}</p>{/if}
        <button class="primary" type="submit" disabled={!answer.trim()}>{tr('Weiter')}</button>
        {#if ask.what === 'phone'}<button type="button" class="link" onclick={useQr}>{tr('Mit QR-Code anmelden')}</button>{/if}
      {:else if loginError}
        <p class="err">{loginError}</p><button type="button" onclick={() => location.reload()}>{tr('Noch einmal')}</button>
      {:else}<div class="spinner"></div>{/if}
      <p class="hint">{tr('Anmeldung, Dateien und Nachrichten gehen direkt vom Browser zu Telegram – Telefiles speichert davon nichts auf einem Server.')}{#if S.statsAvailable} {tr('Nur eine anonyme Nutzungsstatistik mit Fehlerberichten (abschaltbar).')}{/if}</p>
    </form>
  </div>
{:else}
  <div class="app" class:split={splitOn} style="--tint: {current?.color ?? '#bdc2c7'}; --l: {splitAt}fr; --r: {1 - splitAt}fr">

    <main bind:clientWidth={mainW} class:narrow class:mOff={phone && side}>
      {@render lhead()}<!-- once for all three views, so the tab highlight can glide -->
      {#if chatsOpen}
      <header><h1>{tr('Chats')}</h1></header>
      <div class="chatsMain"><ChatPane keep="main" archiveAt={phone ? 0 : archiveAt} dropin={chatDrop} onmenu={(e, it) => openMenu(e, { item: it })} wide={mainW > 720} onopen={(it, list) => (it.kind === 'file' && A.audioMsg(it) ? A.play(it, list) : (viewing = it))} ondragitems={(its) => (dragList = { items: its, folders: [], chat: true })} oncopy={(it) => (moving = { items: [it], folders: [], copy: true })} /></div>
      {:else if feedOpen}
      <header><h1>{tr('Kanäle')}</h1></header>
      <Feed onopen={(it, list) => (it.kind === 'file' && A.audioMsg(it) ? A.play(it, list) : (viewing = it))} onsave={save} oncopy={(it) => (moving = { items: [it], folders: [], copy: true })} onmenu={(e, it) => openMenu(e, { item: it })} ondragitems={(its) => (dragList = { items: its, folders: [], chat: true })} />
      {:else}
      <div class="topbar">
        <div class="crumbs">
          {#if !hits}{#each path.slice(0, -1) as p, i (p.id)}{#if i}<Icon name="chevron" size={14} color="var(--muted2)" />{/if}<button class="crumb" class:dropOn={dropOn === p.id} onclick={() => openFolder(p.id)} ondragover={(e) => dragOver(e, p)} ondragleave={() => dropOn === p.id && (dropOn = 0)} ondrop={(e) => dropTo(e, p)}>{p.title}</button>{/each}{/if}
        </div>
      </div>
      <header>
        <h1>{hits ? (scope ? tr('In {0}: „{1}“', scope.title, query) : tr('Suche: „{0}“', query)) : current?.title ?? 'Telefiles'}</h1>{#if searching}<span class="spinner small" aria-label={tr('Suche läuft')}></span>{/if}
        {#if current?.readOnly}<span class="badge">{tr('Nur lesen')}</span>{/if}
        {#if current && !current.saved && !inTrash && !hits && folders.some((f) => f.id === current!.id)}<button class="icon titleMore" onclick={(e) => openMenu(e, { folder: folders.find((f) => f.id === current!.id) })} aria-label={tr('Ordner-Optionen')} title={tr('Ordner-Optionen')}><Icon name="more" size={18} /></button>{/if}
        {#if phone && !mSearch && !query}<button class="icon mSearchBtn" onclick={openMSearch} aria-label={tr('Suchen')}><Icon name="search" size={20} /></button>{/if}
        <div class="actions" class:mHide={phone && !mSearch && !query}>
          <div class="search" style:--scopeW="{scope ? scopeW : 0}px">
            <Icon name="search" size={18} color="var(--muted2)" />
             {#if scope}<span class="scope" bind:offsetWidth={scopeW} title={tr('Es wird nur in „{0}“ und seinen Unterordnern gesucht', scope.title)}>in {scope.title}<button onclick={unscope} aria-label={tr('Überall suchen statt nur in {0}', scope.title)} title={tr('Überall suchen')}><Icon name="close" size={12} /></button></span>{/if}
            <input bind:this={searchBox} type="search" placeholder={scope ? tr('Hier suchen') : tr('Überall suchen')} aria-label={scope ? tr('In „{0}“ suchen', scope.title) : tr('Überall suchen')} bind:value={query} oninput={onSearch}
              onkeydown={(e) => { if (e.key === 'Backspace' && scope && !query) unscope(); if (e.key === 'Escape' && phone) closeMSearch() }} />
            {#if phone}<button class="icon mClose" onclick={closeMSearch} aria-label={tr('Suche schließen')}><Icon name="close" size={18} /></button>{/if}
          </div>
          {#if !inTrash && !current?.readOnly && !(phone && selecting)}
            <div class="plusWrap">
              <button class="primary btn upBtn" onclick={() => (plusOpen = !plusOpen)} disabled={!current || !scanned} aria-expanded={plusOpen} aria-haspopup="menu" title={tr('Hochladen oder erstellen')}><Icon name="plus" size={18} /><span>{tr('Neu')}</span></button>
              {#if plusOpen}
                <div class="plusMenu" role="menu">
                  {#if desk && room && !splitOn}
                    <button role="menuitem" onclick={() => { plusOpen = false; setSplit('files') }}><Icon name="splitAdd" size={18} />{tr('Neuer Tab')}<span class="pmNote">{tr('rechts daneben')}</span></button>
                  {/if}
                  <p class="pmHead">{tr('Hochladen')}</p>
                  <button role="menuitem" onclick={() => { plusOpen = false; picker?.click() }}><Icon name="upload" size={18} />{tr('Dateien')}</button>
                  <button role="menuitem" onclick={() => { plusOpen = false; dirPicker?.click() }}><Icon name="folder" size={18} />{tr('Ordner')}</button>
                  <button role="menuitem" onclick={() => { plusOpen = false; fromWeb() }}><Icon name="globe" size={18} />{tr('Aus dem Web (Link)')}</button>
                  <p class="pmHead">Erstellen</p>
                  <button role="menuitem" onclick={() => { plusOpen = false; newFolder() }} disabled={!!hits}><Icon name="folderPlus" size={18} />{tr('Ordner')}</button>
                  <button role="menuitem" onclick={() => { plusOpen = false; newNote() }}><Icon name="text" size={18} />{tr('Notiz')}</button>
                </div>
              {/if}
            </div>
          {/if}
        </div>
        <input bind:this={picker} type="file" multiple hidden onchange={(e) => { uploadFiles(e.currentTarget.files); e.currentTarget.value = '' }} />
        <input bind:this={dirPicker} type="file" webkitdirectory hidden onchange={(e) => { uploadDir(e.currentTarget.files); e.currentTarget.value = '' }} />
      </header>
      <div class="toolrow">
        {#if cats.length > 2}
          <div class="tabs cats" role="tablist" aria-label={tr('Dateityp')} use:pill>
            {#each cats as [c, label] (c)}<button role="tab" aria-selected={cat === c} class:sel={cat === c} onclick={() => (cat = c)}>{label}</button>{/each}
          </div>
        {/if}
        {#if phone}
          <div class="mSort">
            <label class="mPick"><span>{sortNames[sort?.key ?? 'date']}</span>
              <select aria-label={tr('Sortieren nach')} value={sort?.key ?? 'date'} onchange={(e) => { const k = e.currentTarget.value as SortKey; setSort({ key: k, dir: k === 'name' || k === 'kind' ? 1 : -1 }) }}>
                {#each Object.entries(sortNames) as [k, label] (k)}<option value={k}>{label}</option>{/each}
              </select></label>
            <button class="icon dirBtn" class:down={(sort?.dir ?? -1) < 0} onclick={() => setSort({ key: sort?.key ?? 'date', dir: (sort?.dir ?? -1) < 0 ? 1 : -1 })} aria-label={(sort?.dir ?? -1) < 0 ? tr('Absteigend – umkehren') : tr('Aufsteigend – umkehren')}><Icon name="up" size={16} /></button>
          </div>
          {#if cats.length > 2}
            <label class="mPick mFilter" class:on={cat !== 'all'}><Icon name="filter" size={18} />{#if cat !== 'all'}<span>{cats.find(([c]) => c === cat)?.[1]}</span>{/if}
              <select aria-label={tr('Nach Dateityp filtern')} bind:value={cat}>{#each cats as [c, label] (c)}<option value={c}>{c === 'all' ? tr('Alle Typen') : label}</option>{/each}</select></label>
          {/if}
        {/if}
        {#if view === 'gallery' && desk}
          <label class="galSize" title={tr('Größe der Kacheln')}><Icon name="grid" size={13} color="var(--muted)" /><input type="range" min="100" max="320" step="10" bind:value={gal} aria-label={tr('Größe der Kacheln')} /><Icon name="grid" size={17} color="var(--muted)" /></label>
        {/if}
        <div class="tabs views" role="radiogroup" aria-label={tr('Ansicht')} use:pill>
          {#each [['compact', 'rows', tr('Kompakte Liste')], ['list', 'list', tr('Liste')], ['gallery', 'grid', tr('Galerie')]].filter(([v]) => v !== 'compact' || !small) as [v, ic, label] (v)}
            <button role="radio" aria-checked={view === v} class:sel={view === v} onclick={() => setView(v as View)} aria-label={label} title={tr('{0} (für diesen Ordner)', label)}><Icon name={ic} size={16} /></button>
          {/each}
        </div>
      </div>

      {#if error}<div class="banner" role="alert"><span>{error}</span><button class="icon" aria-label={tr('Schließen')} onclick={() => (error = '')}><Icon name="close" size={16} /></button></div>{/if}

      <!-- svelte-ignore a11y_click_events_have_key_events, a11y_no_noninteractive_element_interactions -->
      <div class="list" class:compact={view === 'compact'} class:gallery={view === 'gallery'} style:--gal="{gal}px" style:--wDate="{colsFit.date}px" style:--wSize="{colsFit.size}px" style:--wKind="{colsFit.kind}px" role="list"
        ondragover={(e) => current && !hits && dragOver(e, current)} ondragleave={(e) => { if (!(e.currentTarget as HTMLElement).contains(e.relatedTarget as Node)) dropOn = 0 }} ondrop={(e) => current && !hits && dropTo(e, current)} onclick={(e) => { if (desk && !selecting && !(e.target as HTMLElement).closest('.row')) { chosen = new Set(); anchor = lead = '' } }}>
        {#if subfolders.length || shown.length || (inTrash && trashedList.length)}<div class="thead">{#each [['name', tr('Name'), 'th1'], ['date', tr('Datum'), 'date'], ['size', tr('Größe'), 'size'], ['kind', tr('Art'), 'kind']] as [k, label, cls] (k)}<button class="thBtn {cls}" class:on={sort?.key === k} onclick={() => sortBy(k as SortKey)} aria-label="Nach {label} sortieren" aria-pressed={sort?.key === k}>{label}{#if sort?.key === k}<span class="arrow">{sort.dir === 1 ? '▲' : '▼'}</span>{/if}{#if k !== 'name' && view === 'compact'}<span class="grip" role="presentation" title={tr('Ziehen: Spalte breiter oder schmaler (Doppelklick: zurücksetzen)')} onpointerdown={(e) => colDrag(e, k as 'date' | 'size' | 'kind')} onclick={(e) => e.stopPropagation()} ondblclick={(e) => { e.stopPropagation(); colsReset() }}></span>{/if}</button>{/each}<span class="thAct"></span></div>{/if}
        {#if inTrash && !hits && cat === 'all'}
          {#each trashedList as f (f.id)}
            <div class="row" role="listitem">
              <div class="main static">
                <span class="ic folder"><PaperFolder color={f.color} size={40} last={f.last} seed={f.id} /></span>
                <span class="txt"><span class="name">{f.title}</span><span class="sub">{tr('Ordner · noch {0} Tage im Papierkorb', daysLeft(f.trashed))}</span></span>
              </div>
              <button class="icon vis" onclick={() => restoreFolderUI(f)} aria-label="{f.title} wiederherstellen" title={tr('Wiederherstellen')}><Icon name="restore" size={18} /></button>
              {#if f.owner}<button class="icon vis danger" onclick={() => deleteFolderUI(f)} aria-label="{f.title} endgültig löschen" title={tr('Endgültig löschen')}><Icon name="trash" size={18} /></button>{/if}
            </div>
          {/each}
        {/if}
        {#if tourOpen && !scanned && !subfolders.length}
          {#each demo as d, i (d.t)}
            <div class="row demo" role="listitem"><div class="main static"><span class="ic folder"><PaperFolder color={d.c} size={view === 'gallery' ? Math.round(gal * 0.64) : icSize} seed={i} /></span><span class="txt"><span class="name">{d.t}</span><span class="sub">{d.s}</span></span></div></div>
          {/each}
        {/if}
        {#each subfolders as f (f.id)}
          <div class="row" role="listitem" data-k={'f' + f.id} class:picked={chosen.has('f' + f.id)} class:dropOn={dropOn === f.id} class:cutting={clip?.cut && clip.folders.includes(f)}
            draggable={desk && !f.readOnly && !inTrash} ondragstart={(e) => dragStart(e, 'f' + f.id)}
            ondragover={(e) => dragOver(e, f)} ondragleave={(e) => { if (!(e.currentTarget as HTMLElement).contains(e.relatedTarget as Node)) dropOn = 0 }} ondrop={(e) => dropTo(e, f)}>
            {#if selecting}<input type="checkbox" class="pick" aria-label="{f.title} auswählen" checked={chosen.has('f' + f.id)} onchange={() => toggle('f' + f.id)} />{/if}
            <button class="main" data-fid={f.id} use:hold={'f' + f.id} onclick={(e) => rowClick(e, 'f' + f.id, () => openFolder(f.id))} ondblclick={() => desk && !selecting && openFolder(f.id)} oncontextmenu={(e) => desk && !selecting && ctxMenu(e, 'f' + f.id)}>
              <span class="ic folder"><PaperFolder color={f.color} size={view === 'gallery' ? Math.round(gal * 0.64) : icSize} last={f.last} seed={f.id} /></span>
              <span class="txt"><span class="name">{#if pinned.includes(T.pinKeyFolder(f.id))}<span class="pinMark" title={tr('Angeheftet')}><Icon name="pin" size={13} /></span>{/if}{f.title}</span><span class="sub">{[f.readOnly ? tr('Geteilt · nur lesen') : tr('Ordner'), kids(f.id).length ? (kids(f.id).length === 1 ? tr('1 Unterordner') : tr('{0} Unterordner', kids(f.id).length)) : '', totalBytes(f.id) != null ? (totalBytes(f.id) ? T.fmtSize(totalBytes(f.id)!) : tr('Leer')) : ''].filter(Boolean).join(' · ')}</span></span>
              <span class="meta date">{f.last ? fmtDate(new Date(f.last * 1000)) : ''}</span>
              <span class="meta size">{totalBytes(f.id) != null ? (totalBytes(f.id) ? T.fmtSize(totalBytes(f.id)!) : tr('Leer')) : '…'}</span><span class="meta kind">{tr('Ordner')}</span>
            </button>
            {#if !selecting}<span class="icon slot" aria-hidden="true"></span><button class="icon" onclick={(e) => openMenu(e, { folder: f })} aria-label={tr('Optionen für {0}', f.title)} title={tr('Optionen')} disabled={!scanned}><Icon name="more" size={18} /></button>{/if}
          </div>
        {/each}
        {#each shown as it (it.key)}
          <div class="row" role="listitem" data-k={it.key} class:picked={chosen.has(it.key)} class:cutting={clip?.cut && clip.items.includes(it)}
            draggable={desk && !ro(it.chatId)} ondragstart={(e) => dragStart(e, it.key)}>
            {#if selecting}<input type="checkbox" class="pick" aria-label="{it.title} auswählen" checked={chosen.has(it.key)} onchange={() => toggle(it.key)} />{/if}
            <button class="main" use:hold={it.key} onclick={(e) => rowClick(e, it.key, () => open1(it))} ondblclick={() => desk && !selecting && open1(it)} oncontextmenu={(e) => desk && !selecting && ctxMenu(e, it.key)}>
              <span class="ic" use:thumb={it}><FileIcon name={it.fileName || it.title} kind={it.kind === 'post' ? 'post' : it.icon} size={icSize} /></span>
              <span class="txt"><span class="name">{#if pinned.includes(T.pinKeyItem(it))}<span class="pinMark" title={tr('Angeheftet')}><Icon name="pin" size={13} /></span>{/if}{it.title}</span><span class="sub">{sub2(it)}{#if hits} · {folderTitle(it.chatId)}{/if}</span></span>
              <span class="meta date">{fmtDate(it.date)}</span>
              <span class="meta size">{it.kind === 'post' ? '–' : T.fmtSize(it.size)}</span><span class="meta kind">{lenOf(it).includes(':') ? `${kindOf(it)} · ${lenOf(it)}` : kindOf(it)}</span>
            </button>
            {#if !selecting}
              {#if it.msgs.some((m) => m.media)}<button class="icon" onclick={() => save(it)} aria-label={tr('Herunterladen')} title={tr('Herunterladen')}><Icon name="download" size={18} /></button>{:else}<span class="icon slot" aria-hidden="true"></span>{/if}
              {#if inTrash}
                <button class="icon" onclick={() => restoreItems([it])} aria-label={tr('Wiederherstellen')} title={tr('Wiederherstellen')}><Icon name="restore" size={18} /></button>
                <button class="icon danger" onclick={() => deleteForever([it])} aria-label={tr('Endgültig löschen')} title={tr('Endgültig löschen')}><Icon name="trash" size={18} /></button>
              {:else}
                <button class="icon" onclick={(e) => openMenu(e, { item: it })} aria-label={tr('Optionen für {0}', it.title)} title={tr('Optionen')}><Icon name="more" size={18} /></button>
              {/if}
            {/if}
          </div>
        {/each}
        {#if !hits && more}<div class="end" use:endOfList>{#if loading}<div class="spinner small"></div>{/if}</div>{/if}
        {#if !loading && !shown.length && !subfolders.length && !(inTrash && trashedList.length)}
          <p class="empty">{hits ? (searching ? tr('Suche …') : tr('Nichts gefunden.')) : cat !== 'all' ? tr('Hier gibt es (noch) nichts von dieser Art.') : tr('Dieser Ordner ist leer. Zieh Dateien hierher oder tippe auf „Hochladen“.')}</p>
        {/if}
      </div>
      {/if}
    </main>
    {#if splitOn || (phone && side)}
      <!-- svelte-ignore a11y_no_noninteractive_tabindex, a11y_no_noninteractive_element_interactions (a focusable separator is a widget: arrow keys move it) -->
      <div class="splitter" role="separator" aria-orientation="vertical" aria-label={tr('Breite der beiden Seiten')} aria-valuenow={Math.round(splitAt * 100)} aria-valuemin={20} aria-valuemax={80} tabindex="0" title={tr('Ziehen, um die Breite zu ändern (Doppelklick: halbe-halbe)')}
        onpointerdown={splitDrag} onkeydown={splitKey} ondblclick={() => { splitAt = 0.5; localStorage.removeItem('tf.splitAt') }}></div>
      <section class="pane2" aria-label={tr('Zweite Seite')}>
        <div class="p2head">
          <div class="tabs" role="radiogroup" aria-label={tr('Was rechts zu sehen ist')} use:pill>
            <button role="radio" aria-checked={split === 'files'} class:sel={split === 'files'} onclick={() => setSplit('files')}>{tr('Dateien')}</button>
            <button role="radio" aria-checked={split === 'feed'} class:sel={split === 'feed'} onclick={() => setSplit('feed')}>{tr('Kanäle')}</button>
            <button role="radio" aria-checked={split === 'chats'} class:sel={split === 'chats'} onclick={() => setSplit('chats')}>{tr('Chats')}</button>
          </div>
          <button class="icon" onclick={() => setSplit(null)} aria-label={tr('Zweite Seite schließen')} title={tr('Zweite Seite schließen')}><Icon name="close" size={18} /></button>
        </div>
        {#if p2 === 'feed'}
          <Feed onopen={(it, list) => (it.kind === 'file' && A.audioMsg(it) ? A.play(it, list) : (viewing = it))} onsave={save} oncopy={(it) => (moving = { items: [it], folders: [], copy: true })} onmenu={(e, it) => openMenu(e, { item: it })} ondragitems={(its) => (dragList = { items: its, folders: [], chat: true })} />
        {:else if p2 === 'chats'}
          <ChatPane keep="side" archiveAt={phone ? archiveAt : 0} dropin={chatDrop} onmenu={(e, it) => openMenu(e, { item: it })} onopen={(it, list) => (it.kind === 'file' && A.audioMsg(it) ? A.play(it, list) : (viewing = it))} ondragitems={(its) => (dragList = { items: its, folders: [], chat: true })} oncopy={(it) => (moving = { items: [it], folders: [], copy: true })} />
        {:else}
          <FilePane {folders} rev={paneRev} {dropOn} onmenu={(e, it) => openMenu(e, { item: it })} onopen={(it, list) => (it.kind === 'file' && A.audioMsg(it) ? A.play(it, list) : (viewing = it))}
            ondragitems={(its, fs) => (dragList = { items: its, folders: fs })} {dragOver} {dropTo} leave={() => (dropOn = 0)} onfolder={(id) => (paneFolder = id)} />
        {/if}
      </section>
    {/if}
    {#if phone}
      {@const leftName = feedOpen ? tr('Kanäle') : chatsOpen ? tr('Chats') : current?.title ?? tr('Meine Dateien')}
      <nav class="dock" class:r={side} aria-label={tr('Seiten')}>
        <div class="bub left">
          <button class="chip named" class:on={!side} data-dock="left" onclick={dockLeft} aria-current={!side ? 'page' : undefined}><Icon name={chatsOpen ? 'chat' : feedOpen ? 'feed' : 'folder'} size={20} /><span>{leftName}</span></button>
        </div>
        <div class="bub right">
          <button class="chip" class:on={side && mSplit === 'files'} class:named={side && mSplit === 'files'} data-dock="files" onclick={() => dockRight('files')} aria-label={tr('Zweiter Ordner')}><Icon name="folder" size={20} />{#if side && mSplit === 'files'}<span>{p2Folder?.title ?? tr('Meine Dateien')}</span>{/if}</button>
          <button class="chip" class:on={side && mSplit === 'chats'} class:named={side && mSplit === 'chats'} data-dock="chats" onclick={() => dockRight('chats')} aria-label={tr('Chats')}><Icon name="chat" size={20} />{#if side && mSplit === 'chats'}<span>{tr('Chats')}</span>{/if}</button>
          <button class="chip" class:on={side && mSplit === 'feed'} class:named={side && mSplit === 'feed'} data-dock="feed" onclick={() => dockRight('feed')} aria-label={tr('Kanäle')}><Icon name="feed" size={20} />{#if side && mSplit === 'feed'}<span>{tr('Kanäle')}</span>{/if}</button>
        </div>
      </nav>
      {#if tdrag}<div class="tghost" style="left: {tdrag.x}px; top: {tdrag.y}px"><Icon name="copy" size={16} />{tdrag.n === 1 ? tr('1 Objekt') : tr('{0} Objekte', tdrag.n)}</div>{/if}
    {/if}
  </div>

  <!-- the head of the left page: what it shows (like the tabs of the right page), "Neuer Tab", and the app's menu -->
  {#snippet lhead()}
    <div class="lhead">
      <div class="ltabs" role="tablist" aria-label={tr('Was links zu sehen ist')} use:pill>
        <button role="tab" class="filesTab" aria-selected={!feedOpen && !chatsOpen} class:sel={!feedOpen && !chatsOpen} onclick={() => openFolder(current?.id ?? 0)}><span class="tIc"><Icon name="folder" size={22} /></span><span>{tr('Dateien')}</span></button>
        <button role="tab" class="feedNode" aria-selected={feedOpen} class:sel={feedOpen} onclick={openFeed}><span class="tIc"><Icon name="feed" size={22} /></span><span>{tr('Kanäle')}</span></button>
        <button role="tab" class="chatsNode" aria-selected={chatsOpen} class:sel={chatsOpen} onclick={openChats}><span class="tIc"><Icon name="chat" size={22} /></span><span>{tr('Chats')}</span></button>
      </div>
      {#if feedOpen || chatsOpen || inTrash || current?.readOnly}{@render splitBtn()}{/if}<!-- otherwise "Neuer Tab" is the first entry of "+ Neu" -->
      <div class="appWrap">
        <button class="icon appBtn tourBtn" onclick={() => (appOpen = !appOpen)} aria-label={tr('Menü')} title={tr('Papierkorb, Rundgang, Abmelden …')} aria-expanded={appOpen} aria-haspopup="menu"><span class:spin={scanning}><Icon name="menu" size={18} /></span></button>
        {#if appOpen}
          <button class="appScrim" aria-label={tr('Menü schließen')} onclick={() => (appOpen = false)}></button>
          <div class="appMenu" role="menu">
            <p class="amHead"><img src="/icon-192.png" alt="" width="20" height="20" />Telefiles</p>
            {#if trashFolder}<button role="menuitem" onclick={() => { appOpen = false; openFolder(trashFolder!.id) }}><Icon name="trash" size={18} />{tr('Papierkorb')}</button>{/if}
            <button role="menuitem" onclick={() => { appOpen = false; refreshFolders() }} disabled={scanning}><Icon name="refresh" size={18} />{tr('Ordner neu laden')}</button>
            <button role="menuitem" onclick={openArchive}><Icon name="archive" size={18} />{tr('Archivierte Chats')}</button>
            <button role="menuitem" onclick={openVis} disabled={!scanned}><Icon name="eyeOff" size={18} />{tr('Ordner ein-/ausblenden')}{#if T.folderRows.some((r) => r.hidden)}<span class="amCount">{T.folderRows.filter((r) => r.hidden).length}</span>{/if}</button>
            {#if !standalone && (installEvent || ios)}<button role="menuitem" onclick={() => { appOpen = false; install() }}><Icon name="download" size={18} />{tr('Als App installieren')}</button>{/if}
            <button role="menuitem" class="quiet" onclick={() => { appOpen = false; startTour() }}><Icon name="help" size={18} />{tr('Rundgang')}</button>
            <div class="langOpt" role="group" aria-label={tr('Sprache')}><Icon name="globe" size={18} /><span>{tr('Sprache')}</span>{#each LANGS as l}<button class:on={l.id === lang} aria-pressed={l.id === lang} onclick={() => { if (l.id !== lang) setLang(l.id) }}>{l.name}</button>{/each}</div>
            {#if S.statsAvailable}
              <label class="statsOpt" title={tr('Hilft, Fehler zu finden. Gesendet werden nur eine anonyme Kennung, die Nutzungsdauer, Gerät/Browser und Fehlermeldungen – nie Telefonnummer, Name, Dateien, Ordnernamen oder Nachrichten.')}>
                <input type="checkbox" checked={!statsOffNow} onchange={(e) => { S.setStatsOff(!e.currentTarget.checked); statsOffNow = S.statsOff() }} />{tr('Anonyme Statistik und Fehlerberichte')}</label>
            {/if}
            <div class="sep"></div>
            <button role="menuitem" onclick={() => { appOpen = false; logout() }}><Icon name="logout" size={18} />{tr('Abmelden')}</button>
          </div>
        {/if}
      </div>
    </div>
  {/snippet}

  {#snippet splitBtn()}
    {#if desk && room && !splitOn}<button class="splitBtn" onclick={() => setSplit('files')} title={tr('Öffnet rechts einen zweiten Tab: einen anderen Ordner, deine Kanäle oder Chats – nebeneinander')}><Icon name="splitAdd" size={18} /><span>{tr('Neuer Tab')}</span></button>{/if}
  {/snippet}

  {#if jobs.length}
    <div class="jobs" aria-live="polite">
      {#each jobs as j}<div class="job"><Icon name={j.up ? 'upload' : 'download'} size={16} /><span class="jn">{j.name}</span><span>{Math.round(j.f * 100)} %</span><progress max="1" value={j.f}></progress></div>{/each}
    </div>
  {/if}
  {#if flash}<div class="flash" role="status">{flash}</div>{/if}
  {#if selbarOn && !(phone && side)}
    <div class="selbar" role="toolbar" aria-label={tr('Auswahl')}>
      <span>{chosen.size} ausgewählt</span>
      {#if inTrash}
        <button onclick={() => restoreItems(chosenItems)} disabled={!chosenItems.length}><Icon name="restore" size={18} /> {tr('Wiederherstellen')}</button>
        <button class="dangerBtn" onclick={() => deleteForever(chosenItems)} disabled={!chosenItems.length}><Icon name="trash" size={18} /> {tr('Endgültig')}</button>
      {:else}
        <button onclick={() => (moving = { items: chosenItems, folders: chosenFolders })} disabled={!chosen.size || !scanned}><Icon name="move" size={18} /> {tr('Verschieben')}</button>
        {#if chosenFolders.length === 1 && chosen.size === 1}<button onclick={() => { renameFolder(chosenFolders[0]); selecting = false; chosen = new Set() }}><Icon name="edit" size={18} /> {tr('Umbenennen')}</button>{/if}
        {#if chosenItems.length === 1 && chosen.size === 1 && chosenItems[0].kind === 'file'}<button onclick={() => { rename(chosenItems[0]); selecting = false; chosen = new Set() }}><Icon name="edit" size={18} /> {tr('Umbenennen')}</button>{/if}
        {#if chosenItems.length >= 2 && !chosenFolders.length && chosenItems.every((it) => it.chatId === chosenItems[0].chatId && writable(it.chatId))}<button onclick={() => mergeUI(chosenItems)}><Icon name="merge" size={18} /> {tr('Zusammenfügen')}</button>{/if}
        {#if chosenItems.length === 1 && chosen.size === 1 && writable(chosenItems[0].chatId) && chosenItems[0].kind === 'post'}<button onclick={() => editPostUI(chosenItems[0])}><Icon name="edit" size={18} /> {tr('Bearbeiten')}</button>{/if}
        {#if chosenItems.length === 1 && chosen.size === 1 && writable(chosenItems[0].chatId) && T.canSplit(chosenItems[0])}<button onclick={() => splitUI(chosenItems[0])}><Icon name="split" size={18} /> {tr('Aufteilen')}</button>{/if}
        <button onclick={trashPicked} disabled={!chosen.size}><Icon name="trash" size={18} /> {tr('Papierkorb')}</button>
      {/if}
      <button class="icon" onclick={clearPick} aria-label={tr('Auswahl beenden')}><Icon name="close" size={18} /></button>
    </div>
  {/if}
  {#if busy}<div class="busy" role="status"><div class="spinner small"></div>{busy}</div>{/if}
  {#if moving}
    <div class="modalBg" role="presentation" onclick={(e) => { if (e.target === e.currentTarget) moving = null }}>
      <div class="modal" role="dialog" aria-modal="true" aria-labelledby="mvTitle">
        <header><strong id="mvTitle">{moving.copy ? tr('Kopieren nach …') : tr('Verschieben nach …')}</strong><button class="icon" onclick={() => (moving = null)} aria-label={tr('Abbrechen')}><Icon name="close" /></button></header>
        <div class="targets">
          {#each targets as t (t.f.id)}
            <button class="target" style="padding-left: {12 + t.depth * 18}px" onclick={() => moveTo(t.f)}
              disabled={moving.folders.length === 0 && moving.items.every((i) => i.chatId === t.f.id)}>
              <PaperFolder color={t.f.color} size={24} last={t.f.last} seed={t.f.id} /><span>{t.f.title}</span></button>
          {/each}
        </div>
      </div>
    </div>
  {/if}
  {#if editing}
    <div class="modalBg" role="presentation" onclick={(e) => { if (e.target === e.currentTarget) editing = null }} onkeydown={(e) => e.key === 'Escape' && (editing = null)}>
      <div class="modal editModal" role="dialog" aria-modal="true" aria-labelledby="edTitle">
        <header><strong id="edTitle">{tr('Post bearbeiten')}</strong><button class="icon" onclick={() => (editing = null)} aria-label={tr('Abbrechen')}><Icon name="close" /></button></header>
        <!-- svelte-ignore a11y_autofocus -->
        <textarea class="edText" bind:value={editing.text} autofocus aria-label={tr('Text des Posts')} onkeydown={(e) => { if (e.key === 'Enter' && (e.metaKey || e.ctrlKey)) saveEdit() }}></textarea>
        <footer class="visFoot edFoot">
          <span class="edCount" class:over={editing.text.trim().length > editing.max}>{editing.text.trim().length} / {editing.max}</span>
          <button class="btn" onclick={() => (editing = null)}>{tr('Abbrechen')}</button>
          <button class="primary btn" onclick={saveEdit} disabled={!!busy || editing.text.trim().length > editing.max}>{tr('Speichern')}</button>
        </footer>
      </div>
    </div>
  {/if}
  {#if visOpen}
    <div class="modalBg" role="presentation" onclick={(e) => { if (e.target === e.currentTarget) closeVis() }} onkeydown={(e) => e.key === 'Escape' && closeVis()}>
      <div class="modal visModal" role="dialog" aria-modal="true" aria-labelledby="visTitle">
        <header><strong id="visTitle">{tr('Ordner ein-/ausblenden')}</strong><button class="icon" onclick={closeVis} aria-label={tr('Fertig')}><Icon name="close" /></button></header>
        <p class="visNote">{tr('Ohne Haken ist ein Ordner mit allem darin ausgeblendet – auf allen Geräten. Der Kanal in Telegram bleibt unverändert, und Telefiles legt in ausgeblendeten Ordnern nichts ab.')}</p>
        <div class="visBar">
          <input type="search" placeholder={tr('Suchen')} aria-label={tr('Ordner suchen')} bind:value={visQ} />
          <button class="btn" onclick={() => setVis(visShown, false)} disabled={visBusy}>{tr('Alle anzeigen')}</button>
          <button class="btn" onclick={() => confirm(tr('{0} Ordner ausblenden?', visShown.filter((r) => !r.hidden).length)) && setVis(visShown, true)} disabled={visBusy}>{tr('Alle ausblenden')}</button>
        </div>
        <div class="targets visList">
          {#each visShown as r (r.id)}
            <label class="visRow" class:off={r.hidden || r.under} title={r.under && !r.hidden ? tr('Ein Ordner darüber ist ausgeblendet') : r.path}>
              <input type="checkbox" checked={!r.hidden} disabled={visBusy} onchange={(e) => setVis([r], !e.currentTarget.checked)} />
              <span>{r.path}</span>{#if r.under && !r.hidden}<small>{tr('darüber ausgeblendet')}</small>{/if}
            </label>
          {:else}<p class="visNote">{tr('Keine Treffer.')}</p>{/each}
        </div>
        <footer class="visFoot"><button class="primary btn" onclick={closeVis}>{tr('Fertig')}</button></footer>
      </div>
    </div>
  {/if}
  {#if dragging}<div class="drop"><Icon name="upload" size={40} /><p>{tr('In „{0}“ hochladen', current?.title)}</p></div>{/if}
  {#if menu}
    {@const f = menu?.folder}{@const it = menu?.item}
    <div class="menuBg" role="presentation" onclick={() => (menu = null)} onkeydown={(e) => e.key === 'Escape' && (menu = null)}></div>
    <div class="menu" role="menu" tabindex="-1" style="right: {innerWidth - menu.x}px; {(menu as any).up ? `bottom: ${innerHeight - menu.y}px` : `top: ${menu.y}px`}"
      onkeydown={(e) => e.key === 'Escape' && (menu = null)}>
      {#if menu.many}
        {@const keys = [...chosen].map((k) => k.startsWith('f') ? T.pinKeyFolder(Number(k.slice(1))) : T.pinKeyItem(shown.find((i) => i.key === k)!)).filter(Boolean)}
        <p class="mlabel">{chosen.size} ausgewählt</p>
        <button role="menuitem" onclick={() => { const all = keys.every((k) => pinned.includes(k)); const next = all ? pinned.filter((k) => !keys.includes(k)) : [...pinned, ...keys.filter((k) => !pinned.includes(k))]; pinned = next; menu = null; T.setPins(next).catch((e) => (error = tr('Anheften: ') + e.message)) }}><Icon name="pin" size={18} />{keys.every((k) => pinned.includes(k)) ? tr('Nicht mehr anpinnen') : tr('Oben anpinnen')}</button>
        {#if chosenItems.some((i) => i.msgs.some((m) => m.media))}<button role="menuitem" onclick={() => { chosenItems.forEach((i) => save(i)); menu = null }}><Icon name="download" size={18} />{tr('Herunterladen')}</button>{/if}
        {#if !inTrash}
          <div class="sep"></div>
          <button role="menuitem" onclick={() => { moving = { items: chosenItems, folders: chosenFolders }; menu = null }} disabled={!scanned}><Icon name="move" size={18} />{tr('Verschieben …')}</button>
          <button role="menuitem" onclick={() => { moving = { items: chosenItems, folders: chosenFolders, copy: true }; menu = null }} disabled={!scanned}><Icon name="copy" size={18} />{tr('Kopieren nach …')}</button>
          <button role="menuitem" onclick={() => { toClip(false); menu = null }}><Icon name="copy" size={18} />{tr('Kopieren')}<span class="kbd">{mac ? '⌘C' : tr('Strg+C')}</span></button>
          <div class="sep"></div>
        {/if}
        <button role="menuitem" class="dangerBtn" onclick={() => { trashPicked(); menu = null }}><Icon name="trash" size={18} />{inTrash ? tr('Endgültig löschen') : tr('In den Papierkorb')}</button>
      {:else if f}
        {#if desk}<button role="menuitem" onclick={() => { openFolder(f.id); menu = null }}><Icon name="folder" size={18} />{tr('Öffnen')}</button>{/if}
        <button role="menuitem" onclick={() => togglePin(T.pinKeyFolder(f.id))}><Icon name="pin" size={18} />{pinned.includes(T.pinKeyFolder(f.id)) ? tr('Nicht mehr anheften') : tr('Anheften')}</button>
        {#if !f.readOnly}
          <button role="menuitem" onclick={() => { renameFolder(f); menu = null }}><Icon name="edit" size={18} />{tr('Umbenennen')}</button>
          <button role="menuitem" onclick={() => { moving = { items: [], folders: [f] }; menu = null }}><Icon name="move" size={18} />{tr('Verschieben …')}</button>
          <button role="menuitem" onclick={() => { moving = { items: [], folders: [f], copy: true }; menu = null }}><Icon name="copy" size={18} />{tr('Kopieren nach …')}</button>
          <div class="sep"></div>
          <p class="mlabel">Farbe</p>
          <div class="swatches">
            {#each T.PALETTE_NAMES as n, i}<button class="sw" style="background: {T.paletteColor(i)}" class:on={f.color === T.paletteColor(i)} onclick={() => setColor(f, i)} aria-label={tr(n)} title={tr(n)}></button>{/each}
            <button class="sw reset" onclick={() => setColor(f, -1)} aria-label={tr('Farbe zurücksetzen')} title={tr('Zurücksetzen')}><Icon name="close" size={12} /></button>
          </div>
          <div class="sep"></div>
          <button role="menuitem" onclick={() => hideFolder(f)}><Icon name="eyeOff" size={18} />Ausblenden</button>
          <button role="menuitem" class="dangerBtn" onclick={() => trashFolderUI(f)}><Icon name="trash" size={18} />{tr('In den Papierkorb')}</button>
        {/if}
      {:else if it}
        {#if desk}<button role="menuitem" onclick={() => { open1(it); menu = null }}><Icon name="play" size={18} />{tr('Öffnen')}</button>{/if}
        {#if it.msgs.some((m) => m.media)}<button role="menuitem" onclick={() => { save(it); menu = null }}><Icon name="download" size={18} />{tr('Herunterladen')}</button>{/if}
        <button role="menuitem" onclick={() => { info = it; menu = null }}><Icon name="info" size={18} />{tr('Informationen')}</button>
        <div class="sep"></div>
        {#if folders.some((f) => f.id === it.chatId)}<button role="menuitem" onclick={() => togglePin(T.pinKeyItem(it))}><Icon name="pin" size={18} />{pinned.includes(T.pinKeyItem(it)) ? tr('Nicht mehr anheften') : tr('Anheften')}</button>{/if}
        {#if !folders.some((f) => f.id === it.chatId)}<button role="menuitem" onclick={() => { moving = { items: [it], folders: [], copy: true }; menu = null }} disabled={!scanned}><Icon name="copy" size={18} />{tr('In einen Ordner kopieren …')}</button>{/if}
        {#if writable(it.chatId)}
          {#if it.kind === 'file'}<button role="menuitem" onclick={() => { rename(it); menu = null }}><Icon name="edit" size={18} />{tr('Umbenennen')}</button>{/if}
          {#if it.kind === 'post'}<button role="menuitem" onclick={() => { editPostUI(it); menu = null }}><Icon name="edit" size={18} />{tr('Bearbeiten')}</button>{/if}
          {#if T.canSplit(it)}<button role="menuitem" onclick={() => { splitUI(it); menu = null }}><Icon name="split" size={18} />{tr('In einzelne Einträge aufteilen')}</button>{/if}
          <button role="menuitem" onclick={() => { moving = { items: [it], folders: [] }; menu = null }} disabled={!scanned}><Icon name="move" size={18} />{tr('Verschieben …')}</button>
          <button role="menuitem" onclick={() => { moving = { items: [it], folders: [], copy: true }; menu = null }} disabled={!scanned}><Icon name="copy" size={18} />{tr('Kopieren nach …')}</button>
          <div class="sep"></div>
          <button role="menuitem" class="dangerBtn" onclick={() => { del(it); menu = null }}><Icon name="trash" size={18} />{tr('In den Papierkorb')}</button>
        {/if}
      {/if}
    </div>
  {/if}
  {#if info}
    {@const m = mediaOf(info)}
    <div class="menuBg" role="presentation" onclick={() => (info = null)}></div>
    <div class="hint infoBox" role="dialog" aria-label={tr('Informationen')}>
      <strong>{info.title}</strong>
      <dl>
        <dt>{tr('Art')}</dt><dd>{kindOf(info)}{info.mime ? ` (${info.mime})` : ''}</dd>
        {#if info.size}<dt>{tr('Größe')}</dt><dd>{T.fmtSize(info.size)} ({info.size.toLocaleString(loc)} Byte)</dd>{/if}
        {#if lenOf(info)}<dt>{lenOf(info).includes(':') ? tr('Länge') : tr('Bildgröße')}</dt><dd>{lenOf(info)}</dd>{/if}
        <dt>{tr('Datum')}</dt><dd>{info.date.toLocaleString(loc, { dateStyle: 'full', timeStyle: 'short' })}</dd>
        <dt>{tr('Ordner')}</dt><dd>{folderTitle(info.chatId) || current?.title}</dd>
        {#if info.fileName && info.fileName !== info.title}<dt>Dateiname</dt><dd>{info.fileName}</dd>{/if}
        {#if info.kind === 'post'}<dt>Inhalt</dt><dd>{info.msgs.length} {info.msgs.length === 1 ? tr('Nachricht') : 'Nachrichten'}</dd>{/if}
        {#if m?.performer || m?.title}<dt>Titel</dt><dd>{[m.performer, m.title].filter(Boolean).join(' – ')}</dd>{/if}
      </dl>
      <button class="btn" onclick={() => (info = null)}>{tr('Schließen')}</button>
    </div>
  {/if}
  {#if installHint}
    <div class="menuBg" role="presentation" onclick={() => (installHint = false)}></div>
    <div class="hint" role="dialog" aria-label={tr('Als App installieren')}>
      <strong>{tr('Telefiles auf den Home-Bildschirm')}</strong>
      <ol>
        <li>{@html tr('In <b>Safari</b> unten (iPad: oben) auf <b>Teilen</b> tippen – das Quadrat mit dem Pfeil.')}</li>
        <li>{@html tr('<b>Zum Home-Bildschirm</b> wählen (evtl. etwas nach unten scrollen).')}</li>
        <li>{@html tr('Rechts oben <b>Hinzufügen</b>.')}</li>
      </ol>
      <button class="btn" onclick={() => (installHint = false)}>Verstanden</button>
    </div>
  {/if}
  <AudioDock />
  {#if tourOpen && phase === 'main'}<Tour steps={tourSteps} loading={!scanned} paused={!!viewing} {mac} onstep={tourStep} onclose={endTour} />{/if}
  {#if viewing}{#key viewing.key}<Viewer item={viewing} quick={quick && desk} onstep={quickStep} onclose={() => { viewing = null; quick = false }} onsave={save} />{/key}{/if}
{/if}

<style>
  .center { min-height: 100%; display: grid; place-items: center; padding: 24px; }
  .login { width: min(360px, 100%); display: grid; gap: 12px; text-align: center; }
  .login h1 { margin: 0 0 8px; font-size: 26px; }
  .login img { justify-self: center; border-radius: 16px; }
  .login .qr { justify-self: center; width: 216px; height: 216px; padding: 10px; background: #fff; border-radius: 14px; border: 1px solid var(--line); display: grid; place-items: center; }
  .login .qr :global(svg) { width: 100%; height: 100%; display: block; }
  .login .steps { text-align: left; margin: 0 auto; padding-left: 20px; color: var(--fg2); font-size: 14px; line-height: 1.7; }
  .login .link { border: 0; background: none; box-shadow: none; color: var(--primary); font-weight: 600; justify-self: center; }
  .login label { text-align: left; font-weight: 600; }
  .login button { min-height: 44px; }
  .hint { color: var(--muted); font-size: 13px; margin: 0; }
  .err { color: var(--danger); margin: 0; }
  .spinner { width: 28px; height: 28px; border: 3px solid var(--line); border-top-color: var(--primary); border-radius: 50%; animation: rot .8s linear infinite; justify-self: center; }
  .spinner.small { width: 20px; height: 20px; }
  .spin { display: inline-grid; animation: rot .8s linear infinite; }
  @keyframes rot { to { transform: rotate(360deg); } }

  /* the panel on the left takes a light tint of the open folder's colour */
  .app { --side: color-mix(in srgb, var(--tint) 4%, var(--side0)); --sel: color-mix(in srgb, var(--tint) 12%, var(--side0)); --hover: color-mix(in srgb, var(--tint) 7%, var(--side0));
    display: grid; grid-template-columns: minmax(0, 1fr); height: 100%; background: var(--side); transition: background-color .35s ease; }
  main { --hover: color-mix(in srgb, var(--tint) 3%, var(--card)); --sel: color-mix(in srgb, var(--tint) 7%, var(--card)); }
  .sideHead { display: flex; align-items: center; gap: 8px; padding: 4px 4px 16px 8px; }
  .secLabel { margin: 8px 12px 6px; font-size: 12px; font-weight: 600; color: var(--muted2); text-transform: uppercase; letter-spacing: .04em; }
  .node { display: flex; align-items: center; gap: 0; }
  .twisty { width: 22px; min-width: 22px; min-height: 28px; padding: 0; display: inline-grid; place-items: center; transition: transform .15s; color: var(--muted2); }
  .twisty.openTw { transform: rotate(90deg); }
  .nodeBtn { flex: 1; display: flex; align-items: center; gap: 10px; border: 0; background: transparent; text-align: left; min-height: 38px; padding: 4px 10px 4px 6px; overflow: hidden; border-radius: 8px; color: var(--fg2); font-weight: 500; }
  .nodeBtn span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .nodeBtn:hover { background: var(--hover); }
  .trashNode { margin-top: 12px; padding-top: 12px; border-top: 1px solid var(--line); }

  main { display: flex; flex-direction: column; min-width: 0; height: calc(100% - 16px); margin: 8px; background: var(--card); border: 1px solid var(--line); border-radius: 16px; overflow: hidden; }
  .topbar { display: flex; align-items: center; gap: 4px; padding: 16px 32px 0; min-height: 36px; }
  .crumbs { display: flex; align-items: center; gap: 2px; flex: 1; min-width: 0; overflow-x: auto; white-space: nowrap; scrollbar-width: none; }
  .crumb { border: 0; background: transparent; padding: 2px 6px; min-height: 28px; color: var(--muted); font-size: 14px; font-weight: 500; border-radius: 6px; }
  header { display: flex; align-items: center; gap: 12px; padding: 4px 32px 16px; flex-wrap: wrap; }
  h1 { margin: 0; font-size: 24px; line-height: 32px; font-weight: 650; letter-spacing: -.02em; flex: 1; min-width: 160px; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .badge { font-size: 12px; font-weight: 600; padding: 2px 8px; border-radius: 999px; background: var(--hover); color: var(--muted); border: 1px solid var(--line); }
  .actions { display: flex; align-items: center; gap: 8px; }
  .search { position: relative; width: 280px; display: flex; align-items: center; }
  .search > :global(svg) { position: absolute; left: 12px; pointer-events: none; }
  .search input { padding-left: 38px; min-height: 40px; border-radius: 999px; }
  .search:has(.scope) input { padding-left: calc(42px + var(--scopeW, 0px)); }
  .scope { position: absolute; left: 36px; z-index: 1; display: inline-flex; align-items: center; gap: 2px; max-width: 45%; padding: 2px 2px 2px 8px; border-radius: 999px;
    background: color-mix(in srgb, var(--tint) 22%, var(--card)); color: var(--fg); font-size: 12px; font-weight: 600; white-space: nowrap; overflow: hidden; text-overflow: ellipsis; }
  .scope button { width: 22px; height: 22px; min-height: 0; padding: 0; border: 0; border-radius: 50%; background: transparent; box-shadow: none; display: grid; place-items: center; color: var(--muted); flex: none; }
  .scope button:hover { background: rgb(0 0 0 / .08); color: var(--fg); }
  .upBtn { border-radius: 999px !important; padding-left: 12px; padding-right: 16px; }
  .btn { white-space: nowrap; display: inline-flex; align-items: center; gap: 8px; min-height: 40px; padding: 8px 14px; font-weight: 600; font-size: 14px; }
  .icon.sq { border: 1px solid var(--line); border-radius: 8px; min-height: 40px; min-width: 40px; box-shadow: var(--xs); }
  .toolrow { display: flex; align-items: flex-start; gap: 12px; margin: 0 32px 16px; }
  .toolrow .tabs { margin: 0; max-width: 100%; }
  .tabs.views { margin-left: auto; flex: none; }
  .tabs.views button { padding: 4px 8px; display: inline-grid; place-items: center; }
  /* gallery: tiles, the picture (or a big icon) on top */
  .galSize { display: inline-flex; align-items: center; gap: 6px; margin-left: auto; min-height: 36px; }
  .galSize input { width: 110px; accent-color: var(--tint, #2e90fa); }
  .galSize + .views { margin-left: 8px; }
  .gallery { display: grid; grid-template-columns: repeat(auto-fill, minmax(var(--gal, 150px), 1fr)); grid-auto-rows: max-content; gap: 12px; align-content: start; }
  .gallery .thead { display: none; }
  .gallery .end, .gallery .empty { grid-column: 1 / -1; }
  .gallery .row { position: relative; border: 1px solid var(--line); border-radius: 12px; padding: 0; overflow: hidden; }
  .gallery .row:hover { background: var(--side); }
  .gallery .row .main { flex-direction: column; align-items: stretch; gap: 8px; padding: 8px 8px 10px; min-height: 0; }
  .gallery .ic { width: 100%; height: auto; aspect-ratio: 1; border-radius: 8px; background-color: var(--side); }
  .gallery .ic.folder { background: transparent; }
  .gallery .meta { display: none; }
  .gallery .name { font-size: 13px; }
  .gallery .sub { font-size: 12px; }
  .gallery .pick { position: absolute; top: 10px; left: 10px; z-index: 1; }
  .gallery .row > .icon { position: absolute; top: 6px; right: 6px; width: 30px; height: 30px; min-height: 0; background: var(--card); border-radius: 8px; box-shadow: var(--xs); }
  .gallery .row > .icon + .icon { right: 40px; }
  .tabs { display: flex; gap: 2px; margin: 0 32px 16px; padding: 4px; background: var(--hover); border: 1px solid var(--line); border-radius: 10px; width: max-content; max-width: calc(100% - 64px); overflow-x: auto; scrollbar-width: none; }
  .tabs button { border: 0; background: transparent; min-height: 32px; padding: 4px 12px; font-size: 14px; font-weight: 600; color: var(--muted); border-radius: 7px; white-space: nowrap; }
  .tabs button.sel { background: var(--card); color: var(--fg); box-shadow: 0 0 0 1px var(--line), var(--xs); }
  .banner { display: flex; align-items: center; gap: 8px; margin: 0 32px 12px; padding: 8px 12px; border-radius: 10px; background: color-mix(in srgb, var(--danger) 10%, transparent); color: var(--danger); font-size: 14px; }
  .banner span { flex: 1; }

  .list { flex: 1; overflow: auto; padding: 0 32px calc(80px + env(safe-area-inset-bottom)); }
  .thead { display: flex; align-items: center; gap: 12px; height: 44px; padding: 0 16px; background: var(--card); border: 0; border-bottom: 1px solid var(--line); margin-bottom: 4px; font-size: 12px; font-weight: 600; color: var(--muted); position: sticky; top: 0; z-index: 1; }
  .th1 { flex: 1; padding-left: 52px; }
  .thead .date { width: 88px; }
  .thead .thBtn { border: 0; background: none; box-shadow: none; padding-block: 0; padding-right: 0; margin: 0; text-align: left; cursor: pointer; display: inline-flex; align-items: center; gap: 4px; font: inherit; color: inherit; min-height: 28px; border-radius: 6px; }
  .thBtn:hover, .thBtn.on { color: var(--fg); }
  .thBtn:focus-visible { outline: 2px solid #2e90fa; outline-offset: 2px; }
  .thead .thBtn.size { justify-content: flex-end; }
  .thead .thBtn:not(.th1) { padding-left: 0; }
  .arrow { font-size: 9px; }
  .thAct { width: 120px; }
  .nodeBtn, .row .main, .crumb, .tabs button, .target { box-shadow: none; }
  /* like Finder: no lines between the files, every second row lightly shaded */
  .row { display: flex; align-items: center; gap: 2px; border-radius: 8px; padding-right: 8px; transition: background .12s; }
  .list:not(.gallery) :where(.row:nth-child(even of .row)) { background: color-mix(in srgb, var(--fg) 3.5%, transparent); }
  .list:not(.gallery) :where(.row:hover) { background: color-mix(in srgb, var(--tint) 9%, var(--card)); }
  .row .main { flex: 1; min-width: 0; display: flex; align-items: center; gap: 12px; border: 0; background: transparent; text-align: left; padding: 12px 8px 12px 16px; min-height: 72px; border-radius: 0; }
  .row .main:hover { background: transparent; }
  .row .main { -webkit-touch-callout: none; -webkit-user-select: none; user-select: none; } /* holding a file selects it, no text or link menu */
  .row .icon { color: var(--muted2); opacity: 0; transition: opacity .12s; }
  .row:hover .icon, .row .icon:focus-visible, .row.picked .icon { opacity: 1; }
  .row .icon:hover { color: var(--fg); }
  .ic { width: 40px; height: 40px; border-radius: 8px; display: grid; place-items: center; background: center/cover no-repeat; flex: none; }
  :global(.ic.has) { box-shadow: inset 0 0 0 1px rgb(0 0 0 / .08); }
  :global(.ic.has svg) { display: none; }
  .txt { flex: 1; min-width: 0; display: grid; grid-template-columns: minmax(0, 1fr); }
  .name { font-size: 14px; font-weight: 500; color: var(--fg); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .sub { font-size: 14px; color: var(--muted); overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .meta { color: var(--muted); font-size: 14px; white-space: nowrap; width: 88px; }
  .end { height: 48px; display: grid; place-items: center; }
  .empty { color: var(--muted); text-align: center; padding: 64px 16px; }

  .jobs { position: fixed; left: 16px; bottom: calc(16px + env(safe-area-inset-bottom)); width: min(340px, calc(100% - 32px)); background: var(--card); border: 1px solid var(--line); border-radius: 12px; padding: 10px 14px; display: grid; gap: 6px; z-index: 5; box-shadow: var(--lg); }
  .job { display: grid; grid-template-columns: auto 1fr auto; gap: 4px 8px; align-items: center; font-size: 13px; }
  .job progress { grid-column: 1 / -1; width: 100%; height: 4px; accent-color: var(--fg); }
  .jn { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .drop { position: fixed; inset: 0; background: color-mix(in srgb, var(--card) 70%, transparent); backdrop-filter: blur(2px); border: 2px dashed var(--muted2); display: grid; place-content: center; justify-items: center; font-size: 18px; font-weight: 600; pointer-events: none; z-index: 10; }
  .scrim { display: none; }
  .list .row.picked, .list .row.picked:hover { background: color-mix(in srgb, var(--accent, #2e90fa) 22%, var(--card)); box-shadow: inset 0 0 0 1px color-mix(in srgb, var(--accent, #2e90fa) 45%, transparent); } /* clearly visible in every folder colour, like Finder's blue */
  .row.dropOn, .nodeBtn.dropOn, .crumb.dropOn { background: color-mix(in srgb, var(--accent, #2e90fa) 16%, transparent); outline: 2px solid var(--accent, #2e90fa); outline-offset: -2px; }
  .row.cutting { opacity: .5; }
  .row[draggable='true'] .main { cursor: default; }
  .flash { position: fixed; left: 50%; transform: translateX(-50%); bottom: calc(84px + env(safe-area-inset-bottom)); background: var(--fg); color: var(--card); padding: 8px 14px; border-radius: 10px; font-size: 14px; z-index: 7; box-shadow: var(--lg); }
  :global(.dragBadge) { position: fixed; top: -100px; left: 0; background: #2e90fa; color: #fff; font: 600 13px system-ui; padding: 4px 10px; border-radius: 999px; }
  .pick { width: 18px; height: 18px; margin: 0 0 0 16px; accent-color: var(--fg); flex: none; }
  .row .pick + .main { padding-left: 12px; }
  .icon.on { background: var(--sel); }
  .icon.danger, .dangerBtn { color: var(--danger); }
  .selbar { position: fixed; left: 50%; transform: translateX(-50%); bottom: calc(16px + env(safe-area-inset-bottom)); display: flex; align-items: center; gap: 8px; padding: 8px 8px 8px 16px; background: var(--card); border: 1px solid var(--line); border-radius: 12px; z-index: 6; max-width: calc(100% - 16px); box-shadow: var(--lg); font-size: 14px; font-weight: 500; }
  .selbar button { display: inline-flex; align-items: center; gap: 6px; white-space: nowrap; font-weight: 600; font-size: 14px; }
  .selbar span { white-space: nowrap; }
  .busy { position: fixed; top: 12px; left: 50%; transform: translateX(-50%); display: flex; gap: 8px; align-items: center; padding: 8px 14px; background: var(--card); border: 1px solid var(--line); border-radius: 10px; z-index: 40; box-shadow: var(--lg); font-size: 14px; }
  .modalBg { position: fixed; inset: 0; background: rgb(10 13 18 / .5); backdrop-filter: blur(4px); display: grid; place-items: center; z-index: 35; padding: 16px; }
  .modal { width: min(440px, 100%); max-height: min(640px, 90vh); background: var(--card); border-radius: 16px; display: flex; flex-direction: column; overflow: hidden; box-shadow: var(--lg); }
  .modal header { border-bottom: 1px solid var(--line); justify-content: space-between; padding: 16px 20px; }
  .targets { overflow: auto; padding: 8px; }
  .visModal { width: min(560px, 100%); }
  .editModal { width: min(640px, 100%); }
  .edText { margin: 16px 20px 0; min-height: 260px; resize: vertical; font: inherit; font-size: 15px; line-height: 1.5; padding: 12px 14px; border-radius: 12px; }
  .edFoot { gap: 8px; align-items: center; }
  .edCount { margin-right: auto; font-size: 12px; color: var(--muted); }
  .edCount.over { color: var(--danger); font-weight: 600; }
  .visNote { margin: 12px 20px 0; font-size: 13px; color: var(--muted); }
  .visBar { display: flex; gap: 8px; padding: 12px 20px 4px; }
  .visBar input { flex: 1; min-width: 0; border-radius: 999px; min-height: 36px; }
  .visBar .btn { min-height: 36px; padding: 6px 12px; font-size: 13px; border-radius: 999px; }
  .visList { flex: 1; min-height: 200px; }
  .visRow { display: flex; align-items: center; gap: 10px; padding: 8px 12px; border-radius: 8px; font-size: 14px; cursor: pointer; }
  .visRow:nth-child(even) { background: color-mix(in srgb, var(--fg) 3.5%, transparent); }
  .visRow span { flex: 1; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
  .visRow.off span { color: var(--muted); }
  .visRow small { color: var(--muted2); font-size: 12px; white-space: nowrap; }
  .visFoot { display: flex; justify-content: flex-end; padding: 12px 20px; border-top: 1px solid var(--line); }
  .appMenu .amCount { margin-left: auto; font-size: 12px; color: var(--muted); }
  .target { width: 100%; display: flex; align-items: center; gap: 10px; border: 0; background: transparent; text-align: left; min-height: 44px; font-weight: 500; }
  .target span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }

  .pinMark { color: var(--muted2); display: inline-grid; vertical-align: -2px; margin-right: 5px; }
  .titleMore { margin-left: -8px; }
  h1 { flex: 0 1 auto; }
  header .actions { margin-left: auto; }
  .main.static { cursor: default; }
  .row .icon.vis { opacity: 1; }
  .hint { position: fixed; z-index: 31; left: 50%; bottom: calc(24px + env(safe-area-inset-bottom)); transform: translateX(-50%); width: min(360px, calc(100% - 24px)); background: var(--card); border: 1px solid var(--line); border-radius: 14px; padding: 18px; box-shadow: var(--lg); display: grid; gap: 8px; font-size: 15px; }
  .hint ol { margin: 0; padding-left: 20px; display: grid; gap: 6px; color: var(--fg2); }
  .menuBg { position: fixed; inset: 0; z-index: 30; }
  .menu { position: fixed; z-index: 31; min-width: 232px; background: var(--card); border: 1px solid var(--line); border-radius: 10px; padding: 4px; box-shadow: var(--lg); display: grid; }
  .menu > button { display: flex; align-items: center; gap: 10px; border: 0; background: transparent; box-shadow: none; text-align: left; min-height: 38px; padding: 6px 10px; font-size: 14px; font-weight: 500; border-radius: 6px; color: var(--fg2); }
  .menu > button :global(svg) { color: var(--muted2); }
  .menu > button:hover { background: var(--hover); }
  .menu .dangerBtn, .menu .dangerBtn :global(svg) { color: var(--danger); }
  .sep { height: 1px; background: var(--line); margin: 4px 0; }
  .mlabel { margin: 4px 10px 2px; font-size: 12px; font-weight: 600; color: var(--muted2); }
  .swatches { display: flex; flex-wrap: wrap; gap: 6px; padding: 6px 10px 8px; max-width: 232px; }
  .sw { width: 24px; height: 24px; min-height: 0; border-radius: 50%; padding: 0; border: 2px solid transparent; box-shadow: inset 0 0 0 1px rgb(0 0 0 / .08); }
  .sw.on { border-color: var(--fg); }
  .sw.reset { display: grid; place-items: center; background: var(--hover); color: var(--muted); }

  @media (hover: hover) and (pointer: fine) and (min-width: 768px) {
    .sideHead { gap: 2px; padding-right: 0; }
    .nodeBtn { min-height: 28px; font-size: 13px; gap: 8px; padding: 2px 8px 2px 4px; border-radius: 6px; }
    .twisty { width: 20px; height: 20px; min-height: 0; }
    .secLabel { font-size: 11px; }
  }
  .app.split { grid-template-columns: minmax(0, var(--l)) 12px minmax(0, var(--r)); }
  .lhead { display: flex; align-items: center; gap: 8px; padding: 12px 24px 0; }
  .ltabs { display: flex; gap: 2px; padding: 3px; background: var(--hover); border: 1px solid var(--line); border-radius: 10px; }
  .ltabs button { border: 0; background: transparent; box-shadow: none; min-height: 30px; padding: 2px 14px; font-size: 13px; font-weight: 600; color: var(--muted); border-radius: 7px; }
  .ltabs button.sel { background: var(--card); color: var(--fg); box-shadow: 0 0 0 1px var(--line); }
  .lhead .splitBtn { margin-left: auto; }
  .appWrap { position: relative; margin-left: auto; }
  .lhead .splitBtn + .appWrap { margin-left: 0; }
  .appScrim { all: unset; position: fixed; inset: 0; z-index: 40; }
  .appMenu { position: absolute; right: 0; top: calc(100% + 6px); z-index: 41; width: 260px; background: var(--card); border: 1px solid var(--line); border-radius: 12px; box-shadow: 0 12px 32px rgb(0 0 0 / .18); padding: 6px; display: flex; flex-direction: column; }
  .appMenu [role=menuitem] { all: unset; cursor: pointer; display: flex; align-items: center; gap: 10px; padding: 8px 10px; border-radius: 8px; font-size: 14px; color: var(--fg); }
  .appMenu [role=menuitem]:hover { background: var(--hover); }
  .appMenu [role=menuitem][disabled] { opacity: .5; cursor: default; }
  .appMenu .quiet { color: var(--muted2); }
  .appMenu .amHead { display: flex; align-items: center; gap: 8px; margin: 4px 10px 6px; font-weight: 650; font-size: 14px; }
  .appMenu .amHead img { border-radius: 5px; }
  .appMenu .statsOpt { margin: 4px 10px; font-size: 12px; }
  .appMenu .sep { height: 1px; background: var(--line); margin: 4px 0; }
  .appMenu .langOpt { display: flex; align-items: center; gap: 10px; padding: 6px 10px; font-size: 14px; color: var(--muted2); }
  .appMenu .langOpt span { flex: 1; }
  .appMenu .langOpt button { all: unset; cursor: pointer; font-size: 12px; padding: 3px 8px; border-radius: 6px; color: var(--muted); }
  .appMenu .langOpt button:hover { background: var(--hover); }
  .appMenu .langOpt button.on { background: var(--hover); color: var(--fg); font-weight: 600; }
  .app.split main { margin-right: 0; }
  .splitter { position: relative; align-self: stretch; width: 12px; cursor: col-resize; z-index: 6; touch-action: none; }
  .splitter::after { content: ''; position: absolute; left: 4px; top: 50%; width: 4px; height: 40px; margin-top: -20px; border-radius: 2px; background: var(--line); transition: background .15s; }
  .splitter:hover::after, .splitter:focus-visible::after, :global(body.resizing) .splitter::after { background: var(--tint, #888); height: 64px; margin-top: -32px; }
  :global(body.resizing) { cursor: col-resize; user-select: none; }
  :global(body.resizing video) { pointer-events: none; }
  .pane2 { position: relative; display: flex; flex-direction: column; min-width: 0; height: calc(100% - 16px); margin: 8px 8px 8px 0; background: var(--card); border: 1px solid var(--line); border-radius: 16px; overflow: hidden; }
  .chatsMain { flex: 1; min-height: 0; display: flex; margin: 0 -1px -1px; border-top: 1px solid var(--line); overflow: hidden; }
  .p2head { display: flex; align-items: center; justify-content: space-between; gap: 8px; padding: 12px 12px 8px; }
  .p2head .tabs { display: flex; gap: 2px; padding: 3px; background: var(--hover); border: 1px solid var(--line); border-radius: 10px; }
  .p2head .tabs button { border: 0; background: transparent; box-shadow: none; min-height: 28px; padding: 2px 12px; font-size: 13px; font-weight: 600; color: var(--muted); border-radius: 7px; }
  .p2head .tabs button.sel { background: var(--card); color: var(--fg); box-shadow: 0 0 0 1px var(--line); }
  .pane2 :global(.feed) { padding: 0 16px 24px; }
  .splitBtn { margin-left: auto; display: inline-flex; align-items: center; gap: 6px; min-height: 32px; padding: 0 12px 0 10px; font-size: 13px; font-weight: 600; color: var(--fg2, var(--fg)); }
  .row.demo { opacity: .75; pointer-events: none; }
  .statsOpt { margin-top: auto; padding: 12px 8px 0; display: flex; gap: 8px; align-items: center; font-size: 12px; color: var(--muted); cursor: pointer; }
  .plusWrap { position: relative; }
  .plusMenu { position: absolute; right: 0; top: calc(100% + 6px); z-index: 20; min-width: 230px; background: var(--card); border: 1px solid var(--line); border-radius: 14px; box-shadow: 0 12px 32px rgb(0 0 0 / .14); padding: 6px; display: grid; }
  .plusMenu .pmNote { margin-left: auto; padding-left: 12px; font-size: 12px; color: var(--muted); }
  .plusMenu .pmHead { margin: 6px 10px 2px; font-size: 11px; font-weight: 700; color: var(--muted); text-transform: uppercase; letter-spacing: .04em; }
  .plusMenu button { display: flex; align-items: center; gap: 10px; border: 0; background: none; box-shadow: none; text-align: left; min-height: 38px; padding: 6px 10px; border-radius: 8px; font-weight: 500; }
  .plusMenu button:hover:not(:disabled) { background: var(--hover); }
  main.narrow .compact .meta.size, main.narrow .compact .thead .size, main.narrow .compact .meta.kind, main.narrow .compact .thead .kind { display: none; }
  main.narrow .compact .thAct { width: 64px; }
  main.narrow .actions .btn > span { display: none; }
  main.narrow .search { min-width: 0; flex: 1; width: auto; }
  main.narrow header { flex-wrap: wrap; }
  main.narrow .actions { width: 100%; }
  .kbd { margin-left: auto; color: var(--muted2); font-size: 12px; }
  .hint.infoBox { bottom: auto; top: 50%; transform: translate(-50%, -50%); width: min(420px, calc(100% - 24px)); }
  .infoBox dl { display: grid; grid-template-columns: auto 1fr; gap: 6px 14px; margin: 4px 0; font-size: 14px; }
  .infoBox dt { color: var(--muted); }
  .infoBox dd { margin: 0; overflow-wrap: anywhere; }
  .infoBox strong { overflow-wrap: anywhere; }
  .meta.size, .meta.kind, .thead .size, .thead .kind { display: none; }
  /* a computer with a mouse: dense rows and columns like Finder */
  .compact .thead { height: 32px; padding: 0 8px; }
  .compact .th1 { padding-left: 34px; }
  .compact .row { padding-right: 4px; }
  .compact .row .main { min-height: 34px; padding: 4px 8px; gap: 10px; }
  .compact .ic { width: 22px; height: 22px; border-radius: 4px; }
  .compact .sub { display: none; }
  .compact .name { font-size: 13px; font-weight: 400; }
  .compact .meta { font-size: 12.5px; }
  .compact .meta.date, .compact .thead .date { width: var(--wDate); flex: none; overflow: hidden; text-overflow: ellipsis; }
  .compact .meta.size, .compact .thead .size { display: block; width: var(--wSize); flex: none; overflow: hidden; text-overflow: ellipsis; text-align: right; padding-right: 16px; }
  .compact .meta.kind, .compact .thead .kind { display: block; width: var(--wKind); flex: none; overflow: hidden; text-overflow: ellipsis; }
  .compact .thead .thBtn { position: relative; overflow: visible; }
  .compact .thead .thBtn.size { display: flex; }
  .grip { position: absolute; left: -10px; top: -2px; bottom: -2px; width: 9px; cursor: col-resize; touch-action: none; }
  .grip::after { content: ''; position: absolute; left: 4px; top: 6px; bottom: 6px; width: 1px; background: var(--line); }
  .grip:hover::after, :global(body.resizing) .grip::after { width: 2px; left: 3.5px; background: var(--tint, #888); }
  .compact .row .icon { width: 28px; height: 28px; min-height: 0; }
  .compact .thAct { width: 64px; }
  .row .icon.slot { visibility: hidden; flex: none; min-width: 36px; }
  .compact .pinMark { vertical-align: -1px; }

  .tIc, .mSearchBtn, .mClose { display: none; }
  @media (max-width: 767px) {
    .app { grid-template-columns: 1fr; background: var(--card); }
    main { margin: 0; height: 100%; border: 0; border-radius: 0; position: relative; padding-bottom: calc(64px + env(safe-area-inset-bottom)); }
    /* two bubbles at the bottom, like the Android app */
    .ltabs { display: none; }
    .lhead { position: absolute; top: max(8px, env(safe-area-inset-top)); right: 8px; z-index: 6; padding: 0; }
    main.mOff { display: none; }
    .pane2 { margin: 0; height: 100%; border: 0; border-radius: 0; padding-bottom: calc(64px + env(safe-area-inset-bottom)); }
    .p2head { display: none; }
    .dock { position: fixed; left: 0; right: 0; bottom: 0; z-index: 14; display: flex; gap: 10px; padding: 6px 12px calc(8px + env(safe-area-inset-bottom)); background: linear-gradient(transparent, var(--card) 30%); }
    .bub { display: flex; align-items: center; gap: 2px; height: 52px; padding: 4px; border-radius: 26px; background: var(--card); border: 1px solid var(--line); box-shadow: 0 4px 16px rgb(0 0 0 / .1); min-width: 0; }
    .bub { transition: flex-grow .35s cubic-bezier(.34, 1.3, .64, 1); }
    .bub.left { flex: 1 1 0; }
    .bub.right { flex: 0 0 auto; justify-content: space-between; }
    .dock.r .bub.left { flex: 0 1 auto; max-width: 42%; }
    .dock.r .bub.right { flex: 1 1 0; }
    .chip { display: flex; align-items: center; justify-content: center; gap: 8px; height: 100%; min-height: 0; min-width: 44px; padding: 0 10px; border: 0; border-radius: 22px; background: transparent; box-shadow: none; color: var(--fg); font-weight: 600; font-size: 14px; transition: background .2s, color .2s; min-width: 0; }
    .chip.named { flex: 1 1 auto; justify-content: flex-start; padding: 0 14px; }
    .chip span { overflow: hidden; text-overflow: ellipsis; white-space: nowrap; min-width: 0; }
    .chip.on { background: color-mix(in srgb, var(--accent, #2e90fa) 14%, transparent); color: var(--accent, #2e90fa); }
    .chip.dropOn, .chip:active { background: color-mix(in srgb, var(--accent, #2e90fa) 22%, transparent); }
    .tghost { position: fixed; z-index: 60; transform: translate(-50%, -130%); pointer-events: none; display: flex; align-items: center; gap: 6px; padding: 8px 14px; border-radius: 999px; background: var(--primary); color: var(--on-primary); font-weight: 600; font-size: 14px; box-shadow: 0 8px 24px rgb(0 0 0 / .3); }
    .topbar { padding: max(8px, env(safe-area-inset-top)) 100px 0 16px; min-height: 48px; }
    .mSearchBtn { display: grid; position: absolute; top: max(8px, env(safe-area-inset-top)); right: 50px; z-index: 6; }
    .mSearchBtn, .lhead .appBtn { width: 40px; height: 40px; min-height: 0; padding: 0; place-items: center; }
    .lhead + header { padding-top: calc(max(8px, env(safe-area-inset-top)) + 6px); padding-right: 56px; }
    .actions.mHide { display: contents; }
    .actions.mHide .search { display: none; }
    .mClose { display: grid; position: absolute; right: 2px; width: 36px; height: 36px; min-height: 0; }
    .search input { padding-right: 40px; }
    /* + at the bottom right, above the tabs */
    .plusWrap { position: fixed; right: 16px; bottom: calc(76px + env(safe-area-inset-bottom)); z-index: 13; }
    .upBtn { width: 56px; height: 56px; padding: 0 !important; justify-content: center; box-shadow: 0 6px 20px rgb(0 0 0 / .25); }
    .plusMenu { top: auto; bottom: calc(100% + 8px); }
    .selbar { bottom: calc(76px + env(safe-area-inset-bottom)); }
    /* sort, filter and view in one row */
    .toolrow .cats { display: none; }
    .toolrow { align-items: center; }
    .toolrow .views { margin-left: auto; }
    .mSort { display: flex; align-items: center; gap: 4px; }
    .mPick { position: relative; display: inline-flex; align-items: center; gap: 6px; min-height: 36px; padding: 0 12px; border-radius: 999px; font-weight: 600; font-size: 14px; background: var(--hover); color: var(--fg); }
    .mPick select { position: absolute; inset: 0; opacity: 0; width: 100%; min-height: 0; cursor: pointer; }
    .mFilter { color: var(--muted); padding: 0 10px; }
    .mFilter.on { color: var(--accent, #2e90fa); background: color-mix(in srgb, var(--accent, #2e90fa) 12%, transparent); }
    .dirBtn { width: 32px; height: 32px; min-height: 0; border-radius: 50%; background: var(--hover); }
    .dirBtn :global(svg) { transition: transform .2s; }
    .dirBtn.down :global(svg) { transform: rotate(180deg); }
    .scrim { display: block; position: fixed; inset: 0; z-index: 15; background: rgb(10 13 18 / .5); border: 0; border-radius: 0; }
    header { padding: 0 16px 12px; gap: 8px; }
    h1 { font-size: 22px; flex: 0 1 auto; min-width: 0; overflow: hidden; text-overflow: ellipsis; white-space: nowrap; }
    .actions { width: 100%; }
    .search { flex: 1; width: auto; }
    .btn span { display: none; }
    .btn { padding: 8px 10px; }
    .tabs { margin: 0 16px 12px; max-width: calc(100% - 32px); }
    .toolrow { margin: 0 16px 12px; gap: 8px; }
    .gallery { grid-template-columns: repeat(auto-fill, minmax(140px, 1fr)); gap: 8px; }
    .banner { margin: 0 16px 12px; }
    .list { padding: 0 0 calc(80px + env(safe-area-inset-bottom)); }
    .thead { display: none; }
    .date { display: none; }
    .row { padding-right: 4px; border-left: 0; border-right: 0; border-radius: 14px !important; margin: 0 8px; }
    .row .icon { opacity: 1; }
    .selbar { left: 8px; right: 8px; transform: none; flex-wrap: wrap; }
  }
</style>
