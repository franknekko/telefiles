// Telegram side of Telefiles Web: the same folder model as the Mac and Android apps (channels you own = folders,
// link posts = nesting, "Telefiles Einstellungen" = hidden folders, "Papierkorb" = deleted files).
import { TelegramClient, SearchFilters, InputMedia, networkMiddlewares, Message as Msg, PeersIndex } from '@mtcute/web'
import type { Message, Chat } from '@mtcute/web'
import { report } from './stats'
import { tr, loc } from './i18n'

export const tg = new TelegramClient({
  apiId: Number(import.meta.env.VITE_API_ID),
  apiHash: import.meta.env.VITE_API_HASH,
  storage: 'telefiles',
  // Telegram slows bursts down: wait (up to 2 min) instead of failing
  network: { middlewares: networkMiddlewares.basic({ floodWaiter: { maxWait: 120_000 } }) },
})

const SETTINGS = 'Telefiles Einstellungen'
const TRASH = 'Papierkorb'
const SETTINGS_MARKER = 'TELEFILES-SETTINGS v1'
const UPDATES = 'telefiles_updates'

export type Folder = { id: number; title: string; parent: number | null; saved?: boolean; color: string; pos: number; readOnly?: boolean; last?: number; owner?: boolean; trashed?: number }

// the folder colors of the Mac app (Blau, Lila, Grün, Rot, Gelb, Grau, Türkis, Orange, Rosa, Braun)
const PALETTE = ['#8ab5f7', '#c48afa', '#82c994', '#f28c82', '#fcd663', '#bdc2c7', '#78d9ed', '#fca65c', '#f58fb0', '#a1877a']
export type Item = {
  key: string; chatId: number; ids: number[]; msgs: Message[]
  title: string; sub: string; date: Date; kind: 'file' | 'post'
  icon: 'doc' | 'photo' | 'video' | 'audio' | 'text' | 'zip' | 'pdf'
  size: number; mime: string; fileName: string
}

// ---------- login ----------

type Ask = (what: 'phone' | 'code' | 'password', retry: boolean) => Promise<string>
/** The QR login: shows the link as a QR code; resolves 'phone' when the user would rather type the number. */
export type QrUi = { show: (url: string, scanned: boolean) => void; switchToPhone: Promise<void> }
export async function login(ask: Ask, qr: () => QrUi | null) {
  const bad = { code: false, password: false }
  const get = async (w: 'code' | 'password') => { const v = await ask(w, bad[w]); bad[w] = false; return v }
  // not signed in yet: with the QR code (scanned in the Telegram app on the phone), else with the phone number
  let signedIn = await tg.getMe().then(() => true, () => false)
  while (!signedIn) {
    const ui = qr()
    if (!ui) break
    const stop = new AbortController()
    ui.switchToPhone.then(() => stop.abort())
    try {
      await tg.signInQr({
        onUrlUpdated: (url) => ui.show(url, false),
        onQrScanned: () => ui.show('', true),
        password: () => get('password'),
        invalidPasswordCallback: () => { bad.password = true },
        abortSignal: stop.signal,
      })
      signedIn = true
    } catch (e) { if (!stop.signal.aborted) throw e; break }
  }
  const me = await tg.start({
    phone: () => ask('phone', false),
    code: () => get('code'),
    password: () => get('password'),
    invalidCodeCallback: (t) => { bad[t] = true },
  })
  savedId = me.id
  return me
}

// ---------- folders ----------

export let savedId = 0
let trashId = 0
let settingsId = 0

function linksOf(m: Message): string[] {
  const out: string[] = []
  for (const e of m.entities) {
    if (e.params.kind === 'text_link') out.push(e.params.url)
    else if (e.kind === 'url') out.push(m.text.substr(e.offset, e.length)) // entity offsets are UTF-16, like JS strings
  }
  return out
}

// invite links of your own channels, learnt from Telegram: resolving those needs no (rate-limited) server check, like on the Mac
const inviteIndex = new Map<string, number>(JSON.parse(localStorage.getItem('tf.invites') ?? '[]'))
async function learnInvites(chats: Map<number, Chat>) {
  const self = { _: 'inputUserSelf' } as const
  const known = new Set(inviteIndex.values())
  const fresh = Date.now() - Number(localStorage.getItem('tf.invitesAt') ?? 0) < 86_400_000
  const ids = [...chats.keys()].filter((id) => !fresh || !known.has(id)) // once a day all, otherwise only new channels
  for (let i = 0; i < ids.length; i += 6) {
    await Promise.all(ids.slice(i, i + 6).map(async (id) => {
      try {
        const r = await tg.call({ _: 'messages.getExportedChatInvites', peer: await tg.resolvePeer(id), adminId: self, limit: 100 })
        for (const inv of r.invites) if (inv._ === 'chatInviteExported') { const h = inv.link.match(/(?:\/\+|joinchat\/)([^/?#\s]+)/)?.[1]; if (h) inviteIndex.set(h, id) }
      } catch { /* not allowed to see the links of this channel */ }
    }))
  }
  localStorage.setItem('tf.invites', JSON.stringify([...inviteIndex]))
  if (!fresh) localStorage.setItem('tf.invitesAt', String(Date.now()))
}

const linkCache = new Map<string, number>(JSON.parse(localStorage.getItem('tf.links') ?? '[]'))
async function resolve(raw: string, chats: Map<number, Chat>): Promise<number | null> {
  if (linkCache.has(raw)) return linkCache.get(raw)!
  const h = raw.match(/(?:\/\+|joinchat\/)([^/?#\s]+)/)?.[1]
  if (h && inviteIndex.has(h)) return inviteIndex.get(h)!
  let l = raw.trim().replace(/^https?:\/\//i, '').replace(/^(telegram\.me|telegram\.dog)\//i, 't.me/')
  if (!/^t\.me\//i.test(l)) return null
  const parts = l.slice(5).split(/[/?#]/).filter(Boolean)
  let id: number | null = null
  try {
    if (parts[0] === 'c' && parts[1]) id = Number('-100' + parts[1])
    else if (parts[0]?.startsWith('+') || parts[0] === 'joinchat') {
      const hash = parts[0] === 'joinchat' ? parts[1] : parts[0].slice(1)
      const r = await tg.call({ _: 'messages.checkChatInvite', hash })
      if (r._ === 'chatInviteAlready' || r._ === 'chatInvitePeek') id = Number('-100' + r.chat.id)
    } else if (parts[0]) id = (await tg.getChat(parts[0])).id
  } catch { return null } // not remembered: may work next time
  if (id == null || !chats.has(id)) return null // only channels you have; not remembered, you may join later
  linkCache.set(raw, id)
  localStorage.setItem('tf.links', JSON.stringify([...linkCache]))
  return id
}

/** Every channel you own or administer, nested by the links in its link post; hidden ones left out. */
export async function scanFolders(): Promise<Folder[]> {
  const me = await tg.getMe()
  savedId = me.id
  premium = me.isPremium
  joined = 0
  const chats = new Map<number, Chat>()
  const others: Chat[] = [] // channels you only read: shared Telefiles folders among them
  const lastOf = new Map<number, number>() // newest post per folder (seconds): old folders look old, as on Android
  const read: FeedSrc[] = [] // the channels you only read, for the feed: it then needs no second walk through all chats
  let readDone = () => {}
  readersWait = new Promise<void>((r) => (readDone = r))
  const all: ChatSrc[] = [] // every chat, for "Chats" – no second walk through the chat list
  try {
  for await (const d of tg.iterDialogs({ archived: 'keep' })) {
    const c = d.peer
    all.push(chatSrc(d))
    if (d.lastMessage) lastOf.set(c.id, Math.floor(d.lastMessage.date.getTime() / 1000))
    if (c.type === 'chat' && c.chatType !== 'group') joined++
    if (c.type !== 'chat' || c.chatType !== 'channel') continue
    if (!(c.isCreator || c.isAdmin)) { others.push(c); read.push({ id: c.id, title: c.title, unread: d.unreadCount, lastRead: d.lastRead, username: c.username ?? null }); continue }
    if (c.title === SETTINGS) { settingsId ||= c.id; continue }
    if (c.username === UPDATES) continue // the public channel the Android app gets its updates from: not a folder
    if (c.title === TRASH) { if (!trashId || c.id > trashId) trashId = c.id; continue } // the oldest one (highest marked id) is the main one
    chats.set(c.id, c)
    titles.set(c.id, c.title)
  }
  saveReaders(read)
  dialogs = { at: Date.now(), list: all }
  } finally { readDone(); readersWait = null }
  await learnInvites(chats)
  const parent = new Map<number, number>()
  const pos = new Map<number, number>()
  const order = [savedId, ...chats.keys()]
  // link posts, a few folders at a time (Telegram slows down bursts)
  for (let i = 0; i < order.length; i += 6) {
    await Promise.all(order.slice(i, i + 6).map(async (id) => {
      let best: number[] = [], bestMsg = 0
      let r
      try { r = await tg.searchMessages({ chatId: id === savedId ? 'me' : id, filter: SearchFilters.Url, limit: 100 }) } catch { return }
      for (const m of r) {
        if (m.media || !m.text) continue
        if (id === savedId && !m.text.split('\n').map((s) => s.trim()).filter(Boolean).every((s) => s.startsWith('📁'))) continue
        const kids: number[] = []
        let missed = 0
        for (const l of linksOf(m)) { const k = await resolve(l, chats); if (k == null) missed++; else if (k !== id && !kids.includes(k)) kids.push(k) }
        if (kids.length > best.length) { best = kids; bestMsg = m.id; if (missed) incomplete.add(id); else incomplete.delete(id) }
      }
      if (bestMsg) { linkPosts.add(`${id}:${bestMsg}`); hierMsg.set(id, bestMsg) } // only the one post that holds the subfolders; other posts with links stay files
      kidsOf.set(id, best)
      best.forEach((k, i) => { if (!parent.has(k)) { parent.set(k, id); pos.set(k, i) } }) // the order of the link post, as in the apps
    }))
  }
  // no cycles: a folder whose chain of parents comes back to itself goes to the top
  for (const id of chats.keys()) {
    const seen = new Set([id]); let p = parent.get(id)
    while (p != null && p !== savedId) { if (seen.has(p)) { parent.delete(id); break } seen.add(p); p = parent.get(p) }
  }
  const { hidden, colors, state } = await readSettings()
  const color = (id: number) => PALETTE[colors.get(id) ?? Math.abs(id) % 7] ?? PALETTE[0]
  defaultColor = (id) => PALETTE[colors.get(id) ?? Math.abs(id) % 7] ?? PALETTE[0]
  const isHidden = (id: number): boolean => { for (let c: number | undefined = id, n = 0; c != null && n < 50; c = parent.get(c), n++) if (hidden.has(c)) return true; return false }
  const out: Folder[] = [{ id: savedId, title: tr('Meine Dateien'), parent: null, saved: true, color: '#2aabee', pos: -1, last: lastOf.get(savedId) }]
  // hidden by you (1) somewhere above: never shown, never written to
  const userHidden = (id: number): boolean => { for (let c: number | undefined = id, n = 0; c != null && n < 50; c = parent.get(c), n++) if (state.get(c) === 1) return true; return false }
  trashed = []
  hiddenChats = new Set()
  for (const [id, c] of chats) {
    const title = c.title.replace(/\s*\[TD\]/g, '').trim() || tr('Ordner')
    if (isHidden(id)) {
      hiddenChats.add(id)
      // in the Papierkorb (only the folder itself, its subfolders go with it): shown there, with "Wiederherstellen"
      const st = state.get(id) ?? 0
      if (st > 1 && !userHidden(id)) trashed.push({ id, title, parent: parent.get(id) ?? null, color: color(id), pos: 0, last: lastOf.get(id), owner: c.isCreator, trashed: st })
      continue
    }
    const p = parent.get(id)
    out.push({ id, title, parent: p ?? null, color: color(id), pos: pos.get(id) ?? 1e6, last: lastOf.get(id), owner: c.isCreator })
  }
  // every own folder with its path, for "Ordner ein-/ausblenden" (only names: nothing is read from or written into a hidden folder)
  const pathOf = (id: number) => { const p: string[] = []; for (let c: number | undefined = id, n = 0; c != null && c !== savedId && n < 50; c = parent.get(c), n++) p.unshift((chats.get(c)?.title ?? '').replace(/\s*\[TD\]/g, '').trim() || tr('Ordner')); return p.join(' › ') }
  const binned = (id: number): boolean => { for (let c: number | undefined = id, n = 0; c != null && n < 50; c = parent.get(c), n++) if ((state.get(c) ?? 0) > 1) return true; return false }
  folderRows = [...chats.keys()].filter((id) => !binned(id)).map((id) => ({ id, path: pathOf(id), hidden: state.get(id) === 1, under: !hidden.has(id) && isHidden(id) }))
    .sort((a, b) => a.path.localeCompare(b.path, loc, { sensitivity: 'base', numeric: true }))
  hiddenKnown = true; hiddenReady()
  for (const c of await sharedFolders(others)) {
    if (hidden.has(c.id)) continue
    out.push({ id: c.id, title: c.title, parent: null, color: color(c.id), pos: 2e6, readOnly: true, last: lastOf.get(c.id) })
  }
  out.sort((a, b) => (a.saved ? -1 : b.saved ? 1 : a.pos - b.pos || a.title.localeCompare(b.title, loc, { sensitivity: 'base' })))
  localStorage.setItem('tf.folders', JSON.stringify(out))
  return out
}
/** Folders someone shared with you: channels with the Telefiles marker in the description (like the Mac app; read only). */
async function sharedFolders(list: Chat[]): Promise<Chat[]> {
  const known: Record<string, boolean> = JSON.parse(localStorage.getItem('tf.shared') ?? '{}') // descriptions hardly change: asked once per channel
  const ask = list.filter((c) => !(String(c.id) in known))
  for (let i = 0; i < ask.length; i += 6) {
    await Promise.all(ask.slice(i, i + 6).map(async (c) => {
      try {
        const p = (await tg.resolvePeer(c.id)) as any
        const full = await tg.call({ _: 'channels.getFullChannel', channel: { _: 'inputChannel', channelId: p.channelId, accessHash: p.accessHash } })
        known[c.id] = ((full.fullChat as any).about ?? '').includes(MARKER)
      } catch { /* asked again next time */ }
    }))
  }
  localStorage.setItem('tf.shared', JSON.stringify(known))
  return list.filter((c) => known[c.id])
}

/** New name for a folder: the channel's title and its line in the parent's link post. */
export async function renameFolder(id: number, name: string) {
  const p = [...kidsOf].find(([, k]) => k.includes(id))?.[0]
  if (p != null) checkComplete(p)
  const old = titles.get(id) ?? ''
  const full = name + (/\[TD\]/.test(old) ? ' [TD]' : '') // keeps the apps' offline mark
  await tg.setChatTitle(id, full)
  titles.set(id, full)
  if (p != null && hierMsg.has(p)) await rewriteLinkPost(p)
}

export const cachedFolders = (): Folder[] => (JSON.parse(localStorage.getItem('tf.folders') ?? '[]') as Folder[]).map((f) => (f.saved ? { ...f, title: tr('Meine Dateien') } : f)) // the cache may be from the other language

/** Hidden or deleted folders and folder colors, from the settings message the apps keep in "Telefiles Einstellungen". */
let settingsMsg = 0
async function readSettings(): Promise<{ hidden: Set<number>; colors: Map<number, number>; state: Map<number, number> }> {
  const out = new Set<number>(), colors = new Map<number, number>(), state = new Map<number, number>()
  const f = await settingsEntries()
  for (const [k, v] of Object.entries(f)) {
    if (v[0] !== 0) out.add(Number(k)) // 1 hidden, > 1 in the Papierkorb
    state.set(Number(k), v[0])
    if (v[1] >= 0 && v[1] < PALETTE.length) colors.set(Number(k), v[1])
  }
  return { hidden: out, colors, state }
}
async function settingsEntries(): Promise<Record<string, number[]>> {
  settingsMsg = 0
  if (!settingsId) return {}
  // the search finds it at once, however far back it lies behind ZIP indexes
  const found = (await tg.searchMessages({ chatId: settingsId, query: 'TELEFILES-SETTINGS', limit: 20 })).filter((m) => m.text.startsWith(SETTINGS_MARKER))
  found.sort((a, b) => b.id - a.id)
  if (!found.length) {
    // the search can miss: then the history, as far back as the Mac app looks
    let n = 0
    for await (const m of tg.iterHistory(settingsId, { limit: 6000 })) { if (m.text.startsWith(SETTINGS_MARKER)) { found.push(m); break } if (++n >= 6000) break }
  }
  for (const m of found.slice(0, 1)) {
    try { const f = JSON.parse(m.text.split('\n').slice(1).join('\n')).f as Record<string, number[]>; settingsMsg = m.id; return f } catch { /* not a settings message after all */ }
  }
  return {}
}
/** Changes one folder's entry in the shared settings (like the apps: [0 shown / 1 hidden / time put in the Papierkorb, colour or -1, when]). */
async function setFolderSetting(id: number | number[], change: { state?: number; color?: number }) {
  if (!settingsId) throw new Error(tr('Es gibt noch keinen Kanal „Telefiles Einstellungen“. Öffne einmal die Mac- oder Android-App.'))
  const f = await settingsEntries() // the newest first, so nothing another device wrote gets lost
  for (const one of Array.isArray(id) ? id : [id]) {
    const old = f[String(one)] ?? [0, -1, 0]
    f[String(one)] = [change.state ?? old[0], change.color ?? old[1], Math.floor(Date.now() / 1000)]
  }
  const sorted = Object.fromEntries(Object.keys(f).sort().map((k) => [k, f[k]]))
  const text = SETTINGS_MARKER + '\n' + JSON.stringify({ f: sorted })
  if (text.length > 4000) throw new Error(tr('Die Einstellungen sind zu groß für die Synchronisierung.'))
  if (settingsMsg) await tg.editMessage({ chatId: settingsId, message: settingsMsg, text, disableWebPreview: true })
  else await tg.sendText(settingsId, text, { disableWebPreview: true })
}
export let trashed: Folder[] = []
/** All own folders (not in the Papierkorb) with their path; hidden = hidden itself, under = shown itself but inside a hidden one. */
export let folderRows: { id: number; path: string; hidden: boolean; under: boolean }[] = []
/** Hide or show folders, shared with the apps (one write for many). */
export const setFoldersHidden = (ids: number[], hide: boolean) => setFolderSetting(ids, { state: hide ? 1 : 0 })
export const setFolderColor = (id: number, idx: number) => setFolderSetting(id, { color: idx })
export const hideFolder = (id: number) => setFolderSetting(id, { state: 1 })
export const trashFolder = (id: number | number[]) => setFolderSetting(id, { state: Math.floor(Date.now() / 1000) })
export const restoreFolder = (id: number) => setFolderSetting(id, { state: 0 })
/** The channel and everything in it, for good (only your own; the apps do the same after 30 days in the Papierkorb). */
export async function deleteFolderForever(id: number) {
  if (budget('delete') < 1) throw new Error(tr('Heute wurden schon {0} Kanäle gelöscht. Telegram bremst, wenn man zu viele auf einmal löscht – bitte morgen weiter, damit dein Konto nicht gesperrt wird.', DAY_LIMIT))
  await tg.deleteChannel(id)
  spend('delete'); joined--
  const p = [...kidsOf].find(([, k]) => k.includes(id))?.[0]
  if (p != null) { kidsOf.set(p, kidsOf.get(p)!.filter((k) => k !== id)); if (hierMsg.has(p)) await rewriteLinkPost(p).catch(() => {}) }
  await setFolderSetting(id, { state: 0 }).catch(() => {})
}
export const paletteColor = (i: number) => PALETTE[i]
export const PALETTE_NAMES = ['Blau', 'Lila', 'Grün', 'Rot', 'Gelb', 'Grau', 'Türkis', 'Orange', 'Rosa', 'Braun'] // German keys, shown through tr()

// ---------- files ----------

const linkPosts = new Set<string>()
const hierMsg = new Map<number, number>() // folder -> its link post
const kidsOf = new Map<number, number[]>() // folder -> subfolders in link-post order, hidden ones too (they must stay in the post)
const titles = new Map<number, string>()
const incomplete = new Set<number>() // link posts with links that could not be read: never rewritten, a subfolder would get lost
export const trashFolderId = () => trashId
export let defaultColor = (id: number) => PALETTE[Math.abs(id) % 7]

function kindOf(m: Message): Pick<Item, 'icon' | 'size' | 'mime' | 'fileName'> | null {
  const md = m.media
  if (!md) return null
  switch (md.type) {
    case 'photo': return { icon: 'photo', size: md.fileSize ?? 0, mime: 'image/jpeg', fileName: 'Foto.jpg' }
    case 'video': return { icon: 'video', size: md.fileSize ?? 0, mime: md.mimeType, fileName: md.fileName ?? 'Video.mp4' }
    case 'audio': case 'voice': return { icon: 'audio', size: md.fileSize ?? 0, mime: md.mimeType, fileName: (md.type === 'audio' && md.fileName) || 'Audio.ogg' }
    case 'document': {
      const n = md.fileName ?? tr('Datei')
      const t = md.mimeType
      const icon = /\.zip(\.\d+)?$|\.z\d\d$/i.test(n) ? 'zip' : /\.pdf$/i.test(n) ? 'pdf' : t.startsWith('image/') ? 'photo' : t.startsWith('video/') ? 'video' : t.startsWith('audio/') ? 'audio' : 'doc'
      return { icon, size: md.fileSize ?? 0, mime: md.mimeType, fileName: n }
    }
    default: return null
  }
}

export function makeItem(chatId: number, msgs: Message[]): Item {
  msgs.sort((a, b) => a.id - b.id)
  const m = msgs[0]
  const k = kindOf(m)
  const text = msgs.map((x) => x.text).filter(Boolean).join('\n\n')
  // a short one-line caption on a single file is its name (that is how the apps rename files)
  const capName = msgs.length === 1 && !m.forward && k && text && !text.includes('\n') && text.length <= 200 ? text : null
  const post = !k || msgs.length > 1 || (!!text && !capName)
  const title = post ? (text.split('\n').find(Boolean)?.slice(0, 80) || tr('Post')) : capName ?? k!.fileName
  const size = msgs.reduce((s, x) => s + (kindOf(x)?.size ?? 0), 0)
  return {
    key: `${chatId}-${m.id}`, chatId, ids: msgs.map((x) => x.id), msgs, title, date: m.date,
    kind: post ? 'post' : 'file', icon: k?.icon ?? 'text', size, mime: k?.mime ?? '', fileName: k?.fileName ?? '',
    sub: post ? (msgs.length > 1 ? tr('{0} Medien', msgs.length) : tr('Post')) : fmtSize(size),
  }
}

const peer = (id: number) => (id === savedId ? 'me' : id)

/** One page of a folder, newest first. `before` = the id of the oldest message already shown. */
export async function loadItems(chatId: number, before = 0): Promise<{ items: Item[]; last: number; done: boolean }> {
  const msgs = await tg.getHistory(peer(chatId), { limit: 100, offset: before ? { id: before, date: 0 } : undefined })
  const groups = new Map<string, Message[]>()
  for (const m of msgs) {
    if (m.isService || linkPosts.has(`${chatId}:${m.id}`)) continue
    if (!m.media && m.text.startsWith('TELEFILES')) continue // the apps' own hidden messages
    if (!m.media && m.text && m.text.split('\n').filter((s) => s.trim()).every((s) => s.trim().startsWith('📁'))) continue
    const g = m.groupedIdUnique ?? `m${m.id}`
    groups.set(g, [...(groups.get(g) ?? []), m])
  }
  return { items: [...groups.values()].map((g) => makeItem(chatId, g)), last: msgs.length ? msgs[msgs.length - 1].id : 0, done: msgs.length < 100 }
}

/** Downloads one message's media into memory; `progress` gets 0…1. */
export async function download(m: Message, progress?: (f: number) => void, signal?: AbortSignal): Promise<Blob> {
  const md = m.media as any
  const total = md?.fileSize ?? 0
  const parts: Uint8Array[] = []
  let got = 0
  for await (const c of tg.downloadAsIterable(md, { abortSignal: signal })) {
    parts.push(c); got += c.length
    if (total) progress?.(got / total)
  }
  return new Blob(parts as BlobPart[], { type: kindOf(m)?.mime || 'application/octet-stream' })
}

export async function thumbUrl(m: Message): Promise<string | null> {
  const md = m.media as any
  const t = md?.thumbnails?.find((x: any) => x.width >= 200) ?? md?.thumbnails?.at(-1)
  if (!t) return null
  try { return URL.createObjectURL(new Blob([await tg.downloadAsBuffer(t) as BlobPart], { type: 'image/jpeg' })) } catch { return null }
}

export async function upload(chatId: number, file: File, progress: (f: number) => void) {
  await tg.sendMedia(peer(chatId), InputMedia.document(file, { fileName: file.name, fileMime: file.type || undefined }), {
    progressCallback: (u, t) => progress(t ? u / t : 0),
  })
}

/** Renaming = the file's caption (the apps show a one-line caption as the name). */
export async function rename(it: Item, name: string) {
  await tg.editMessage({ chatId: peer(it.chatId), message: it.ids[0], text: name })
}

// ---------- posts: edit, merge, split (like the apps) ----------
type Txt = { text: string; entities?: any[] }
const textOfMsgs = (it: Item): Txt | null => { const m = it.msgs.find((x) => x.text.trim()); return m ? { text: m.text, entities: [...(m.textWithEntities.entities ?? [])] } : null }
/** The text of a post (or the caption of its first file), for editing. */
export const postTextOf = (it: Item) => textOfMsgs(it)?.text ?? ''
/** Which media can go into one post together: Telegram mixes photos with videos, files only with files, audio only with audio. */
const albumKind = (m: Message) => { const t = m.media?.type; return t === 'photo' || t === 'video' ? 'visual' : t === 'audio' ? 'audio' : t === 'document' ? 'doc' : null }
const mediaMsgs = (it: Item) => it.msgs.filter((m) => m.media && m.media.type !== 'webpage')
export const canSplit = (it: Item) => { const n = mediaMsgs(it).length; return n >= 2 || (n === 1 && it.kind === 'post' && !!postTextOf(it).trim()) }
/** Keeps bold, links … of the old text where the same words are still there (moved along when text was added before them). */
function keepEntities(old: Txt, text: string) {
  const out: any[] = []
  for (const e of old.entities ?? []) {
    const sub = old.text.slice(e.offset, e.offset + e.length)
    if (!sub) continue
    if (text.slice(e.offset, e.offset + e.length) === sub) { out.push(e); continue }
    const at = text.indexOf(sub)
    if (at >= 0) out.push({ ...e, offset: at })
  }
  return out
}
/** Changes the text of a post (or the caption of a file post) in place: the post keeps its place and its files. */
export async function editPost(it: Item, text: string) {
  const m = it.msgs.find((x) => x.text.trim()) ?? mediaMsgs(it)[0] ?? it.msgs[0]
  const old: Txt = { text: m.text, entities: [...(m.textWithEntities.entities ?? [])] }
  const preview = m.media?.type === 'webpage'
  await tg.editMessage({ chatId: peer(it.chatId), message: m.id, text: { text, entities: keepEntities(old, text) }, ...(preview || m.media ? {} : { disableWebPreview: true }) })
}
/** Several entries of one folder become one post with all files and texts; the single ones are deleted only once it is there. */
export async function mergeItems(list: Item[]) {
  const chat = list[0]?.chatId
  if (list.length < 2 || list.some((i) => i.chatId !== chat)) throw new Error(tr('Zusammenfügen geht nur mit mindestens zwei Einträgen aus demselben Ordner.'))
  const sorted = [...list].sort((a, b) => +a.date - +b.date)
  const all = sorted.flatMap(mediaMsgs)
  if (all.some((m) => !albumKind(m))) throw new Error(tr('Sprachnachrichten, Sticker und Ähnliches lassen sich nicht in einen Post fügen.'))
  if (new Set(all.map(albumKind)).size > 1) throw new Error(tr('Telegram erlaubt in einem Post nur Fotos und Videos zusammen – oder nur Dateien, oder nur Audios. Diese Auswahl mischt beides.'))
  if (all.length > 10) throw new Error(tr('Ein Post fasst höchstens 10 Dateien – ausgewählt sind {0}.', all.length))
  // like the apps: the texts of posts (a file's caption is its name and stays out)
  const texts = sorted.filter((it) => it.kind === 'post' || it.msgs.length > 1).map(textOfMsgs).filter((t): t is Txt => !!t)
  let text: Txt | undefined
  for (const t of texts) {
    if (!text) { text = { text: t.text, entities: [...(t.entities ?? [])] }; continue }
    const off = text.text.length + 2
    text = { text: text.text + '\n\n' + t.text, entities: [...text.entities!, ...(t.entities ?? []).map((e: any) => ({ ...e, offset: e.offset + off }))] }
  }
  const p = peer(chat)
  if (!all.length) { if (!text) throw new Error(tr('Es gibt nichts zusammenzufügen.')); await tg.sendText(p, text, { disableWebPreview: true }) }
  else {
    const parts = all.map((m, i) => ({ type: 'auto' as const, file: (m.media as any).inputMedia, caption: i === 0 ? text : undefined }))
    try { if (parts.length === 1) await tg.sendMedia(p, parts[0]); else await tg.sendMediaGroup(p, parts) }
    catch (e: any) { if (/CAPTION_TOO_LONG/.test(e?.message ?? '')) throw new Error(tr('Der Text ist zu lang für einen Post mit Dateien (Telegram erlaubt 1024 Zeichen).')); throw e }
  }
  await tg.deleteMessagesById(p, sorted.flatMap((it) => it.ids))
}
/** A post becomes single entries again: every file on its own, the text as a post; the old post goes once they are there. */
export async function splitItem(it: Item) {
  if (!canSplit(it)) throw new Error(tr('Dieser Eintrag lässt sich nicht aufteilen.'))
  const p = peer(it.chatId)
  for (const m of mediaMsgs(it)) await tg.sendMedia(p, { type: 'auto', file: (m.media as any).inputMedia })
  const t = textOfMsgs(it)
  if (t && t.text.trim()) await tg.sendText(p, t, { disableWebPreview: true })
  await tg.deleteMessagesById(p, it.ids)
}

/** Like the apps: a copy goes into the Papierkorb (kept 30 days), then the original goes. */
export async function remove(it: Item) {
  if (!trashId) throw new Error(tr('Es gibt noch keinen Papierkorb. Lösche einmal etwas in der Mac- oder Android-App, dann geht es auch hier.'))
  const ids = await transfer(it, trashId)
  await updateTrashMap((m) => { for (const i of ids) m[String(i)] = String(it.chatId) }).catch(() => {}) // only restoring needs it
}

/** Everywhere at once: Telegram's global search (one request per 100 hits, fast), only what lies in your visible folders;
 *  "Meine Dateien" asked on its own. [onHits] gets the results as they come. */
export async function searchAll(q: string, folders: Folder[], onHits?: (items: Item[]) => void, only = false): Promise<Item[]> {
  const ids = new Set(folders.map((f) => f.id))
  const out: Item[] = []
  const seen = new Set<string>()
  const add = (chatId: number, m: Message) => {
    if (!ids.has(chatId) || m.isService || linkPosts.has(`${chatId}:${m.id}`)) return
    if (!m.media && (!m.text || m.text.startsWith('TELEFILES'))) return
    const it = makeItem(chatId, [m])
    if (seen.has(it.key)) return
    seen.add(it.key); out.push(it)
  }
  const done = () => { out.sort((a, b) => +b.date - +a.date); onHits?.([...out]) }
  // only these folders (a folder and its subfolders): each one asked itself, which finds more than the search everywhere
  if (only) {
    const list = [...ids]
    for (let i = 0; i < list.length; i += 6) {
      await Promise.all(list.slice(i, i + 6).map((id) => tg.searchMessages({ chatId: peer(id), query: q, limit: 100 }).then((r) => { for (const m of r) add(id, m) }).catch(() => {})))
      done()
    }
    return out
  }
  const saved = tg.searchMessages({ chatId: 'me', query: q, limit: 50 }).then((r) => { for (const m of r) add(savedId, m); done() }).catch(() => {})
  try {
    let n = 0
    for await (const m of tg.iterSearchGlobal({ query: q, limit: 800, onlyChannels: true })) {
      add(m.chat.id, m)
      if (++n % 100 === 0) done()
    }
  } catch { /* what came so far */ }
  await saved
  done()
  return out
}

export function fmtSize(n: number) {
  if (!n) return ''
  const u = ['B', 'KB', 'MB', 'GB']; let i = 0
  while (n >= 1000 && i < 3) { n /= 1000; i++ }
  return `${n.toLocaleString(loc, { maximumFractionDigits: i > 1 ? 1 : 0 })} ${u[i]}`
}

// ---------- folders: create, move (the link posts, written like the Mac app does) ----------

const MARKER = '[telefiles-folder]'
const linkOf = new Map<number, string>()

/** The channel's primary invite link (opens it directly; does not count against the limit of extra links). */
async function folderLink(id: number): Promise<string | null> {
  if (linkOf.has(id)) return linkOf.get(id)!
  const peer = await tg.resolvePeer(id)
  let link: string | null = null
  try {
    const full = await tg.call({ _: 'channels.getFullChannel', channel: { _: 'inputChannel', channelId: (peer as any).channelId, accessHash: (peer as any).accessHash } })
    const inv = (full.fullChat as any).exportedInvite
    if (inv?._ === 'chatInviteExported') link = inv.link
  } catch { /* fall through */ }
  if (!link) {
    const r = await tg.call({ _: 'messages.getExportedChatInvites', peer, adminId: { _: 'inputUserSelf' }, limit: 20 })
    link = (r.invites.find((x) => x._ === 'chatInviteExported') as any)?.link ?? null
  }
  if (!link) {
    const r = await tg.call({ _: 'messages.exportChatInvite', peer, legacyRevokePermanent: true })
    if (r._ === 'chatInviteExported') link = r.link
  }
  if (link) linkOf.set(id, link)
  return link
}

/** Writes the "📁 Name" post listing the subfolders of [folder] (kept pinned at the top). */
// shortcut: a link to a channel you left also counts as unreadable; such a folder stays locked until its post is fixed in the Mac app
function checkComplete(...ids: (number | null)[]) {
  if (ids.some((i) => i != null && incomplete.has(i))) throw new Error(tr('Die Unterordner dieses Ordners sind nicht vollständig geladen. Bitte „Ordner neu laden“ und noch einmal versuchen.'))
}
async function rewriteLinkPost(folder: number) {
  checkComplete(folder)
  const kids = kidsOf.get(folder) ?? []
  let text = ''
  const entities: any[] = []
  for (const k of kids) {
    const link = await folderLink(k)
    if (!link) continue
    if (text) text += '\n\n'
    const label = '📁 ' + ((titles.get(k) ?? '').replace(/\s*\[TD\]/g, '').trim() || 'Ordner')
    entities.push({ _: 'messageEntityTextUrl', offset: text.length, length: label.length, url: link })
    text += label
  }
  if (!text) text = '📁 Keine Unterordner'
  const p = peer(folder)
  const mid = hierMsg.get(folder)
  const body = { text, entities } as any
  if (mid) {
    try { await tg.editMessage({ chatId: p, message: mid, text: body, disableWebPreview: true }); return }
    catch (e: any) { if (/NOT_MODIFIED/.test(e?.message)) return }
  }
  if (!kids.length) return
  const m = await tg.sendText(p, body, { disableWebPreview: true })
  hierMsg.set(folder, m.id); linkPosts.add(`${folder}:${m.id}`)
  if (mid) await tg.deleteMessagesById(p, [mid]).catch(() => {})
  await tg.pinMessage({ chatId: p, message: m.id, notify: false }).catch(() => {})
}

// ---------- Telegram's limits on channels, with a safety margin ----------
// Telegram limits accounts that make many channels in a short time, and membership is capped at 500 channels and groups
// (1000 with Premium). Like the Android app: at most 8 new channels a day, 90 s apart; membership kept 10 % under the cap.
export let joined = 0
let premium = false
export const DAY_LIMIT = 8
export const SPACING_S = 90
const stamps = (kind: 'create' | 'delete') => (JSON.parse(localStorage.getItem('tf.lim.' + kind) ?? '[]') as number[]).filter((t) => Date.now() - t < 86_400_000)
function spend(kind: 'create' | 'delete') { const l = stamps(kind); l.push(Date.now()); localStorage.setItem('tf.lim.' + kind, JSON.stringify(l)) }
/** How many more channels may be made (or deleted) today from this browser. */
export const budget = (kind: 'create' | 'delete') => Math.max(0, DAY_LIMIT - stamps(kind).length)
/** How many more channels you may join before nearing Telegram's membership limit. */
export const joinRoom = () => Math.max(0, Math.floor((premium ? 1000 : 500) * 0.9) - joined)

/** A new folder = a new channel (archived, like the apps do), listed in the link post of [parent]. */
export async function createFolder(name: string, parent: number, onWait?: (sec: number) => void): Promise<number> {
  checkComplete(parent) // before the channel exists: no half-made folder
  if (budget('create') < 1) throw new Error(tr('Heute wurden schon {0} Ordner angelegt. Telegram sperrt Konten, die zu viele Kanäle auf einmal anlegen – bitte morgen weiter.', DAY_LIMIT))
  if (joinRoom() < 1) throw new Error(tr('Du bist schon in fast so vielen Kanälen und Gruppen, wie Telegram erlaubt. Lösche oder verlasse erst ein paar.'))
  const wait = (stamps('create').at(-1) ?? 0) + SPACING_S * 1000 - Date.now()
  if (wait > 0) { onWait?.(Math.ceil(wait / 1000)); await new Promise((r) => setTimeout(r, wait)) }
  const c = await tg.createChannel({ title: name, description: MARKER })
  spend('create'); joined++
  await tg.archiveChats(c.id).catch(() => {})
  titles.set(c.id, name)
  kidsOf.set(parent, [...(kidsOf.get(parent) ?? []), c.id])
  await rewriteLinkPost(parent)
  return c.id
}

/** Moves a folder under another one (or into "Meine Dateien"): both link posts change. */
export async function moveFolder(id: number, from: number | null, to: number) {
  checkComplete(from, to)
  if (from != null) kidsOf.set(from, (kidsOf.get(from) ?? []).filter((k) => k !== id))
  kidsOf.set(to, [...(kidsOf.get(to) ?? []).filter((k) => k !== id), id])
  if (from != null) await rewriteLinkPost(from) // a folder in no link post was only at the top
  await rewriteLinkPost(to)
}

// ---------- files: move, Papierkorb ----------

/** Copies the messages into [to] and removes them from where they were. Returns the new message ids. */
async function transfer(it: Item, to: number): Promise<number[]> {
  const forwarded = !!it.msgs[0]?.forward
  const r = await tg.forwardMessagesById({ fromChatId: peer(it.chatId), messages: it.ids, toChatId: peer(to), noAuthor: !forwarded })
  const ids = r.filter(Boolean).map((m) => m!.id)
  if (ids.length < it.ids.length) throw new Error(tr('Telegram hat nur {0} von {1} kopiert – das Original bleibt.', ids.length, it.ids.length))
  await tg.deleteMessagesById(peer(it.chatId), it.ids)
  return ids
}
export async function moveItem(it: Item, to: number) { await transfer(it, to) }
/** Every file and post of folder [from] copied into folder [to], oldest first, albums kept together (link posts and Telefiles' own notes not). */
export async function copyContents(from: number, to: number, step: (n: number) => void) {
  let batch: Message[] = []
  let n = 0
  const flush = async () => {
    if (!batch.length) return
    // runs of the same kind: forwarded posts keep their origin, your own files are copied as yours
    for (let i = 0; i < batch.length;) {
      const fw = !!batch[i].forward
      let j = i
      while (j < batch.length && !!batch[j].forward === fw) j++
      await tg.forwardMessagesById({ fromChatId: peer(from), messages: batch.slice(i, j).map((m) => m.id), toChatId: peer(to), noAuthor: !fw })
      i = j
    }
    n += batch.length; step(n); batch = []
  }
  for await (const m of tg.iterHistory(peer(from), { reverse: true })) {
    if (m.isService || linkPosts.has(`${from}:${m.id}`) || m.text.startsWith('TELEFILES')) continue
    const last = batch.at(-1)
    if (batch.length >= 90 && !(last?.groupedId && m.groupedId && last.groupedId.toString() === m.groupedId.toString())) await flush()
    batch.push(m)
  }
  await flush()
}

/** Sends [it] into a chat: from a chat or the feed as a normal forward (who wrote it stays visible), from own folders without the folder's name. */
export async function sendToChat(it: Item, to: number, keepAuthor: boolean) {
  const r = await tg.forwardMessagesById({ fromChatId: peer(it.chatId), messages: it.ids, toChatId: peer(to), noAuthor: !keepAuthor && !it.msgs[0]?.forward })
  if (r.filter(Boolean).length < it.ids.length) throw new Error(tr('Telegram hat nicht alles gesendet.'))
}

/** A copy in [to]; the original stays. */
export async function copyItem(it: Item, to: number) {
  const forwarded = !!it.msgs[0]?.forward
  const r = await tg.forwardMessagesById({ fromChatId: peer(it.chatId), messages: it.ids, toChatId: peer(to), noAuthor: !forwarded })
  if (r.filter(Boolean).length < it.ids.length) throw new Error(tr('Telegram hat nicht alles kopiert.'))
}

// where each Papierkorb entry came from: the same "TELEFILES-TRASHMAP v1" file the apps keep in the settings channel
const TRASHMAP = 'TELEFILES-TRASHMAP v1'
async function trashMap(): Promise<{ map: Record<string, string>; msgs: Message[] }> {
  if (!settingsId) return { map: {}, msgs: [] }
  const msgs = (await tg.searchMessages({ chatId: settingsId, query: 'TELEFILES-TRASHMAP', limit: 20 })).filter((m) => m.text.startsWith(TRASHMAP) && m.media?.type === 'document')
  msgs.sort((a, b) => b.id - a.id)
  if (!msgs.length) return { map: {}, msgs }
  try { return { map: JSON.parse(new TextDecoder().decode(await tg.downloadAsBuffer(msgs[0].media as any))).m ?? {}, msgs } } catch { return { map: {}, msgs } }
}
async function updateTrashMap(change: (m: Record<string, string>) => void) {
  if (!settingsId) return
  const { map, msgs } = await trashMap()
  change(map)
  const file = new File([JSON.stringify({ m: map })], 'trash-map.json', { type: 'application/json' })
  await tg.sendMedia(settingsId, InputMedia.document(file, { caption: TRASHMAP }))
  if (msgs.length) await tg.deleteMessagesById(settingsId, msgs.map((m) => m.id))
}

export async function restore(items: Item[]): Promise<string> {
  const { map } = await trashMap()
  let unknown = 0
  const done: number[] = []
  for (const it of items) {
    let to = Number(it.ids.map((i) => map[String(i)]).find(Boolean) ?? 0)
    if (!to || !titles.has(to)) { to = savedId; unknown++ }
    await transfer(it, to)
    done.push(...it.ids)
  }
  await updateTrashMap((m) => { for (const i of done) delete m[String(i)] }).catch(() => {})
  return unknown ? tr('{0} Eintrag/Einträge: Ursprungsordner unbekannt, in „Meine Dateien“ wiederhergestellt.', unknown) : ''
}

/** Really deleted (only from the Papierkorb). */
export async function deleteForever(items: Item[]) {
  await tg.deleteMessagesById(trashId, items.flatMap((i) => i.ids))
}

export const mimeOf = (m: Message) => kindOf(m)?.mime || 'application/octet-stream'

/** [max] bytes from [start] (for streaming). Telegram wants pieces at 512 KB steps. */
// Byte ranges of a file, as the official Telegram apps stream: in 512 KB parts that are kept (the player asks for the
// same bytes again and again – the start, the index at the end, after a seek), a part that is on its way is not asked
// for twice, and the next parts are fetched ahead while the player still plays the ones it has.
const PART = 512 * 1024
const partCache = new Map<string, Uint8Array>() // in use order: the oldest go first
let cacheBytes = 0
const CACHE_MAX = 160 << 20
const coming = new Map<string, Promise<Uint8Array>>()
const fileKey = (m: Message) => (m.media as any).uniqueFileId ?? `${m.chat.id}:${m.id}`
function keep(k: string, b: Uint8Array) {
  partCache.set(k, b); cacheBytes += b.length
  for (const [old, v] of partCache) { if (cacheBytes <= CACHE_MAX) break; partCache.delete(old); cacheBytes -= v.length }
}
function took(k: string) { const b = partCache.get(k); if (b) { partCache.delete(k); partCache.set(k, b) } return b }
// one request per part, at most 3 at a time; what the player waits for goes before what is read ahead
type Job = { m: Message; i: number; k: string; prio: number; res: (b: Uint8Array) => void; rej: (e: any) => void }
const queue: Job[] = []
let running = 0
function pump() {
  while (running < 3 && queue.length) {
    queue.sort((a, b) => a.prio - b.prio)
    const j = queue.shift()!
    running++
    ;(async () => {
      try {
        const b = await onePart(j.m, j.i * PART)
        keep(j.k, b); j.res(b)
      } catch (e) { j.rej(e) }
      finally { coming.delete(j.k); running--; pump() }
    })()
  }
}
/** One part, as one upload.getFile – like Telegram Web does (mtcute's own download cannot stop after a part). */
async function onePart(m: Message, offset: number): Promise<Uint8Array> {
  const md = m.media as any
  let loc = md?.location
  if (typeof loc === 'function') loc = loc()
  let dcId: number | undefined = md?.dcId
  if (loc && !ArrayBuffer.isView(loc)) {
    for (let n = 0; n < 8; n++) {
      try {
        const r: any = await tg.call({ _: 'upload.getFile', location: loc, offset, limit: PART } as any, { dcId, kind: 'download' } as any)
        if (r?._ === 'upload.file') return r.bytes
        break // a CDN file: mtcute's way below
      } catch (e: any) {
        const t = String(e?.text ?? e?.message ?? '')
        const mig = /FILE_MIGRATE_(\d+)/.exec(t)
        if (mig) { dcId = Number(mig[1]); continue }
        // Telegram asks to slow down for a few seconds: wait and ask again (the player waits meanwhile instead of stopping)
        const fw = /FLOOD_(?:PREMIUM_)?WAIT_(\d+)/.exec(t)
        if (fw && Number(fw[1]) <= 60) { report('flood', 'Telegram bremst das Laden einer Datei', `upload.getFile FLOOD_WAIT_${fw[1]}`); await new Promise((r) => setTimeout(r, Number(fw[1]) * 1000 + 200)); continue }
        throw e
      }
    }
  }
  const got: Uint8Array[] = []
  const ctl = new AbortController()
  try {
    for await (const c of tg.downloadAsIterable(md, { offset, partSize: 512, abortSignal: ctl.signal, stallTimeout: 20_000 })) { got.push(c); if (got.reduce((n, x) => n + x.length, 0) >= PART) break }
  } finally { ctl.abort() }
  const all = concat(got)
  return all.length > PART ? all.slice(0, PART) : all
}
function concat(xs: Uint8Array[]) { const o = new Uint8Array(xs.reduce((n, x) => n + x.length, 0)); let p = 0; for (const x of xs) { o.set(x, p); p += x.length } return o }
/** Parts [from, to] of the file: kept ones at once, one on its way is not asked for twice. */
function parts(m: Message, from: number, to: number, prio = 0): Promise<Uint8Array>[] {
  const size = (m.media as any).fileSize ?? Infinity
  to = Math.min(to, Math.max(0, Math.ceil(size / PART) - 1))
  const f = fileKey(m)
  const out: Promise<Uint8Array>[] = []
  for (let i = from; i <= to; i++) {
    const k = `${f}:${i}`
    const have = took(k)
    if (have) { out.push(Promise.resolve(have)); continue }
    const on = coming.get(k)
    if (on) { if (prio === 0) { const j = queue.find((x) => x.k === k); if (j) j.prio = 0 } out.push(on); continue } // now someone waits for it
    const p = new Promise<Uint8Array>((res, rej) => queue.push({ m, i, k, prio: prio + i / 1e6, res, rej }))
    p.catch(() => {})
    coming.set(k, p); out.push(p)
  }
  pump()
  return out
}
export async function readRange(m: Message, start: number, max: number, ahead = 0): Promise<Uint8Array> {
  const a = Math.floor(start / PART), b = Math.floor((start + max - 1) / PART)
  const got = await Promise.all(parts(m, a, b, 0))
  if (ahead) parts(m, b + 1, b + ahead, 1) // read ahead, nobody waits for it
  const all = new Uint8Array(got.reduce((n, x) => n + x.length, 0))
  let o = 0
  for (const x of got) { all.set(x, o); o += x.length }
  return all.slice(start - a * PART, Math.min(all.length, start - a * PART + max))
}

// ---------- listening: the store the apps share ("TELEFILES-WAVES v1", gzipped JSON in the settings channel) ----------
// per file (Telegram unique id): w waveform (base64, 900 bytes), l loudness (LUFS), p position ms, d length ms, t last listened ms, f finished ms, u day

const WAVES = 'TELEFILES-WAVES v1'
type Waves = Record<string, any> & { w?: Record<string, string>; l?: Record<string, number>; p?: Record<string, number>; d?: Record<string, number>; t?: Record<string, number>; f?: Record<string, number>; u?: Record<string, number> }
let wavesDoc: Waves | null = null
let wavesMsgs: Message[] = []
const gz = async (b: Uint8Array, how: 'gzip-in' | 'gzip-out') =>
  new Uint8Array(await new Response(new Blob([b as BlobPart]).stream().pipeThrough(how === 'gzip-in' ? new DecompressionStream('gzip') : new CompressionStream('gzip'))).arrayBuffer())

async function loadWaves(fresh = false): Promise<Waves> {
  if (wavesDoc && !fresh) return wavesDoc
  if (!settingsId) return (wavesDoc ??= {})
  const msgs = (await tg.searchMessages({ chatId: settingsId, query: 'TELEFILES-WAVES', limit: 20 })).filter((m) => m.text.startsWith(WAVES) && m.media?.type === 'document')
  msgs.sort((a, b) => b.id - a.id)
  if (!msgs.length) { let n = 0; for await (const m of tg.iterHistory(settingsId, { limit: 1500 })) { if (m.text.startsWith(WAVES) && m.media?.type === 'document') msgs.push(m); if (++n >= 1500) break } }
  wavesMsgs = msgs
  if (!msgs.length) return (wavesDoc ??= {})
  try { wavesDoc = JSON.parse(new TextDecoder().decode(await gz(await tg.downloadAsBuffer(msgs[0].media as any), 'gzip-in'))) } catch { wavesDoc ??= {} }
  return wavesDoc!
}
export const mediaKey = (m: Message) => { try { return (m.media as any)?.uniqueFileId as string | undefined } catch { return undefined } }

export async function listening(key: string) {
  const w = await loadWaves()
  const b64 = w.w?.[key]
  let peaks: number[] | null = null
  if (b64) { const s = atob(b64); peaks = Array.from(s, (c) => c.charCodeAt(0) / 255) }
  else { const mine = localStorage.getItem('tf.peaks.' + key); if (mine) peaks = JSON.parse(mine) }
  return { peaks, loud: w.l?.[key] as number | undefined, pos: w.p?.[key] ?? 0, last: w.t?.[key] ?? 0, done: w.f?.[key] ?? 0, len: w.d?.[key] ?? 0 }
}

const pending = new Map<string, { ms: number; len: number; ended: boolean }>()
let pushTimer: any
/** Where you are in a file; written to the shared store a minute later (or at once with [now]), so the phone goes on from there. */
export function saveListening(key: string, ms: number, len: number, ended = false, now = false) {
  pending.set(key, { ms, len, ended })
  localStorage.setItem('tf.pos.' + key, String(ms))
  clearTimeout(pushTimer)
  pushTimer = setTimeout(() => pushWaves().catch(() => {}), now ? 0 : 60_000)
}
let pinsChange: string[] | null = null
/** Pinned folders ("f<chat>") and files ("<chat>-<message>", message ids as TDLib counts them), shared with the apps. */
export async function pins(): Promise<string[]> { return pinsChange ?? (await loadWaves()).pins?.list ?? [] }
export const pinKeyFolder = (id: number) => 'f' + id
export const pinKeyItem = (it: Item) => `${it.chatId}-${it.ids[0] * 1048576}`
export async function setPins(list: string[]) { pinsChange = list; await pushWaves() }

// the view of each folder (list, compact, gallery), shared with the phone: {"<chat id>": [view, ms]}, the newer one per folder wins
type ViewEntry = [string, number]
let viewsDirty = false
let viewsTimer: any
const myViews = (): Record<string, ViewEntry> => JSON.parse(localStorage.getItem('tf.views2') ?? '{}')
const plain = (v: Record<string, ViewEntry>) => Object.fromEntries(Object.entries(v).map(([k, e]) => [k, e[0]]))
/** What is known on this device right away. */
export const localViews = () => plain(myViews())
/** Merged with what the other devices saved. */
export async function views(): Promise<Record<string, string>> {
  const mine = myViews()
  const theirs = ((await loadWaves()).views ?? {}) as Record<string, ViewEntry>
  for (const [k, v] of Object.entries(theirs)) if (!mine[k] || v[1] > mine[k][1]) mine[k] = v
  localStorage.setItem('tf.views2', JSON.stringify(mine))
  // something only this device knows (or an app that does not keep views wrote the document): share it again
  if (wavesMsgs.length && Object.entries(mine).some(([k, v]) => !theirs[k] || theirs[k][1] < v[1])) pushViewsSoon(60_000)
  return plain(mine)
}
export function setView(id: number, v: string) {
  const mine = myViews(); mine[String(id)] = [v, Date.now()]
  localStorage.setItem('tf.views2', JSON.stringify(mine))
  pushViewsSoon(10_000)
}
function pushViewsSoon(ms: number) { viewsDirty = true; clearTimeout(viewsTimer); viewsTimer = setTimeout(() => pushWaves().catch(() => {}), ms) }
async function pushWaves() {
  if ((!pending.size && !pinsChange && !viewsDirty && !hiddenDirty) || !settingsId) return
  const doc = await loadWaves(true) // the newest first, so nothing the phone wrote gets lost
  // never a new, almost empty document when the apps' one was not found: the phone would take it as the newest
  if (!wavesMsgs.length) throw new Error(tr('Die gemeinsamen Hör-Daten der Apps wurden nicht gefunden – nichts gespeichert.'))
  if (pinsChange) { doc.pins = { at: Date.now(), list: pinsChange }; pinsChange = null }
  if (hiddenDirty) { const h = myHidden(); if (!doc.feedHidden || doc.feedHidden.at < h.at) doc.feedHidden = h; hiddenDirty = false }
  if (viewsDirty) {
    const v = (doc.views ??= {}) as Record<string, ViewEntry>
    for (const [k, e] of Object.entries(myViews())) if (!v[k] || v[k][1] < e[1]) v[k] = e
    viewsDirty = false
  }
  const now = Date.now()
  for (const [k, v] of pending) {
    const m = (n: string) => ((doc as any)[n] ??= {}) as Record<string, number>
    if (v.len > 0) m('d')[k] = v.len
    const len = v.len || m('d')[k] || 0
    if (v.ended || (len > 0 && v.ms > len - Math.min(60_000, len / 10))) { m('f')[k] ??= now; delete m('p')[k] }
    else if (v.ms > 3000) { m('p')[k] = v.ms; delete m('f')[k] }
    m('t')[k] = now; m('u')[k] = Math.floor(now / 86_400_000)
  }
  pending.clear()
  const body = await gz(new TextEncoder().encode(JSON.stringify(doc)), 'gzip-out')
  const old = wavesMsgs.map((m) => m.id)
  await tg.sendMedia(settingsId, InputMedia.document(new File([body as BlobPart], 'telefiles-waves.json.gz', { type: 'application/gzip' }), { fileName: 'telefiles-waves.json.gz' }), { caption: `${WAVES} t=${Math.floor(now / 1000)}` } as any)
  if (old.length) await tg.deleteMessagesById(settingsId, old).catch(() => {})
  wavesDoc = null
}

/** A waveform made here (only when the apps have none): the file decoded at a low rate, 900 points. Kept on this device. */
export async function makePeaks(m: Message, key: string): Promise<number[] | null> {
  const size = (m.media as any)?.fileSize ?? 0
  if (size > 150_000_000) return null // shortcut: bigger files would cost too much memory and data for a picture
  const buf = await (await download(m, () => {})).arrayBuffer()
  const dur = (m.media as any)?.duration || 600
  const rate = 3000
  const ctx = new OfflineAudioContext(1, Math.max(1, Math.ceil(dur * rate)), rate)
  const a = await ctx.decodeAudioData(buf)
  const ch = a.getChannelData(0), n = 900, step = Math.max(1, Math.floor(ch.length / n))
  const raw: number[] = []
  for (let i = 0; i < n; i++) { let mx = 0; for (let j = i * step, e = Math.min(ch.length, j + step); j < e; j++) mx = Math.max(mx, Math.abs(ch[j])); raw.push(mx) }
  const top = Math.max(...raw) || 1
  const peaks = raw.map((v) => Math.round((v / top) * 100) / 100)
  localStorage.setItem('tf.peaks.' + key, JSON.stringify(peaks))
  return peaks
}

// ---------- Kanäle: the channels you follow (not your folders) as one feed, newest first – like the apps ----------
export type FeedSrc = { id: number; title: string; unread: number; lastRead: number; username: string | null }
export type FeedPost = Item & { channel: string; username: string | null }
// channels put away from the feed, shared with the apps as {at, list} (the newer list wins; the first time both are kept)
type HidList = { at: number; list: number[] }
const myHidden = (): HidList => {
  const v = localStorage.getItem('tf.feedHidden2')
  if (v) return JSON.parse(v)
  return { at: 0, list: JSON.parse(localStorage.getItem('tf.feedHidden') ?? '[]') } // from before it was shared
}
const feedHidden = () => myHidden().list
function storeHidden(h: HidList) { localStorage.setItem('tf.feedHidden2', JSON.stringify(h)) }
async function syncHidden() {
  const mine = myHidden()
  const theirs = (await loadWaves()).feedHidden as HidList | undefined
  if (mine.at === 0) {
    const list = [...new Set([...(theirs?.list ?? []), ...mine.list])]
    const grew = list.length > (theirs?.list.length ?? 0)
    storeHidden({ at: grew ? Date.now() : Math.max(theirs?.at ?? 0, 1), list })
    if (grew) { hiddenDirty = true; pushWaves().catch(() => {}) }
  } else if (theirs && theirs.at > mine.at) storeHidden(theirs)
  else if (!theirs || theirs.at < mine.at) { hiddenDirty = true; pushWaves().catch(() => {}) }
}
let hiddenDirty = false
function setHidden(list: number[]) { storeHidden({ at: Date.now(), list }); hiddenDirty = true; pushWaves().catch(() => {}) }
export function hideFeedChannel(id: number) { setHidden([...new Set([...feedHidden(), id])]) }
export function unhideFeedChannels() { setHidden([]) }
export const feedHiddenCount = () => feedHidden().length
export type ChatSrc = {
  id: number; title: string; kind: 'user' | 'group' | 'bot' | 'channel'; date: number; unread: number
  archived: boolean; pinned: boolean; muted: boolean; contact: boolean; mine: boolean; text: string; out: boolean
}
const trim = (t: string) => t.replace(/\s+/g, ' ').slice(0, 90)
const photos = new Map<number, any>() // the small profile photo of each chat
const avatars = new Map<number, Promise<string | null>>()
/** A chat's profile photo (small), as a blob URL; null if it has none. */
export function avatar(id: number): Promise<string | null> {
  const ph = photos.get(id)
  if (!ph) return Promise.resolve(null)
  if (!avatars.has(id)) avatars.set(id, tg.downloadAsBuffer(ph.small).then((b) => URL.createObjectURL(new Blob([b as BlobPart], { type: 'image/jpeg' })), () => null))
  return avatars.get(id)!
}
function chatSrc(d: any): ChatSrc {
  const c: any = d.peer, m: Message | null = d.lastMessage
  if (c.photo && c.id !== savedId) photos.set(c.id, c.photo)
  const kind = c.type === 'user' ? (c.isBot ? 'bot' : 'user') : c.chatType === 'channel' ? 'channel' : 'group'
  const title = c.id === savedId ? tr('Gespeicherte Nachrichten') : c.type === 'user' ? [c.firstName, c.lastName].filter(Boolean).join(' ') || c.username || tr('Gelöschtes Konto') : c.title
  const media: Record<string, string> = { photo: tr('🖼 Foto'), video: tr('🎬 Video'), voice: tr('🎤 Sprachnachricht'), audio: tr('🎵 Audio'), document: tr('📎 Datei'), sticker: 'Sticker', poll: tr('📊 Umfrage'), location: tr('📍 Standort'), contact: tr('👤 Kontakt') }
  const text = !m ? '' : m.isService ? tr('Hinweis') : trim(m.text || (m.media ? media[m.media.type] ?? '' : ''))
  return { id: c.id, title, kind, date: m ? m.date.getTime() : 0, unread: d.unreadCount, archived: d.isArchived, pinned: d.isPinned, muted: !!d.isMuted,
    contact: !!c.isContact, mine: !!(c.isCreator || c.isAdmin), text, out: !!m?.isOutgoing }
}
// Telefiles folders hidden in the app never show up in "Chats" either; until the scan knows them, your own channels stay out
let hiddenChats = new Set<number>()
let hiddenKnown = false
let hiddenReady = () => {}
const hiddenWait = new Promise<void>((r) => (hiddenReady = r))
let dialogs: { at: number; list: ChatSrc[] } | null = null
/** All your chats as in Telegram (people, groups, bots, channels; archived ones marked), newest first, pinned on top. */
export async function chatList(fresh = false): Promise<ChatSrc[]> {
  await Promise.race([hiddenWait, new Promise((r) => setTimeout(r, 8000))])
  if (fresh || !dialogs || Date.now() - dialogs.at > 300_000) {
    const all: ChatSrc[] = []
    for await (const d of tg.iterDialogs({ archived: 'keep' })) all.push(chatSrc(d))
    dialogs = { at: Date.now(), list: all }
  }
  return dialogs.list.filter((c) => c.kind !== 'channel' || (hiddenKnown ? !hiddenChats.has(c.id) : !c.mine))
}
/** Telegram's own chat folders ("Gruppen", "Kanäle", …) as you made them in the apps; the same on every device. */
export type ChatFolder = { id: number; title: string; emoji: string; has: (c: ChatSrc) => boolean; pinned: number[] }
const markedId = (p: any): number => p?._ === 'inputPeerUser' ? Number(p.userId) : p?._ === 'inputPeerChat' ? -Number(p.chatId) : p?._ === 'inputPeerChannel' ? -1000000000000 - Number(p.channelId) : p?._ === 'inputPeerSelf' ? savedId : 0
export async function chatFolders(): Promise<ChatFolder[]> {
  const r: any = await tg.getFolders()
  const out: ChatFolder[] = []
  for (const f of r.filters ?? r) {
    if (f._ !== 'dialogFilter' && f._ !== 'dialogFilterChatlist') continue
    const inc = new Set<number>([...(f.includePeers ?? []), ...(f.pinnedPeers ?? [])].map(markedId))
    const exc = new Set<number>((f.excludePeers ?? []).map(markedId))
    const title = typeof f.title === 'string' ? f.title : f.title?.text ?? tr('Ordner')
    out.push({
      id: f.id, title, emoji: f.emoticon ?? '', pinned: (f.pinnedPeers ?? []).map(markedId),
      has: (c) => {
        if (exc.has(c.id)) return false
        if (inc.has(c.id)) return true
        if (f._ === 'dialogFilterChatlist') return false
        if (f.excludeArchived && c.archived) return false
        if (f.excludeMuted && c.muted) return false
        if (f.excludeRead && !c.unread) return false
        return (c.kind === 'user' && c.id !== savedId && ((f.contacts && c.contact) || (f.nonContacts && !c.contact))) || (c.kind === 'group' && !!f.groups) || (c.kind === 'channel' && !!f.broadcasts) || (c.kind === 'bot' && !!f.bots)
      },
    })
  }
  return out
}
/** The files, photos and videos of a chat (its text messages are left out); reads on until it has a few or the chat ends. */
export async function chatFiles(chatId: number, before = 0) {
  let last = before, done = false
  const items: Item[] = []
  for (let k = 0; k < 5 && !done && items.length < 30; k++) {
    const r = await loadItems(chatId, last)
    items.push(...r.items.filter((it) => it.kind === 'file')); last = r.last; done = r.done
  }
  return { items, last, done }
}

/** Every channel you only read (your own folders, shared Telefiles folders and channels you put away are left out), with what is unread. */
// The channels you only read: the folder scan walks through all your chats anyway and keeps them here (and on this device).
// The feed then only asks Telegram for their unread counts – one small request instead of the whole chat list again, which
// Telegram slows down with "flood waits" when it is asked for too often (the official apps keep the list too).
let readers: { at: number; list: FeedSrc[] } | null = null
let readersWait: Promise<void> | null = null
export async function feedSources(): Promise<FeedSrc[]> {
  const shared: Record<string, boolean> = JSON.parse(localStorage.getItem('tf.shared') ?? '{}')
  await Promise.all([syncHidden().catch(() => {}), readersWait])
  const hid = new Set(feedHidden())
  const keep = (c: { id: number; title: string }) => !shared[String(c.id)] && !hid.has(c.id) && c.title !== SETTINGS && c.title !== TRASH
  if (!readers) { try { readers = JSON.parse(localStorage.getItem('tf.readers') ?? 'null') } catch { /* none */ } }
  const r = readers
  if (r && Date.now() - r.at < 15_000) return r.list.filter(keep) // the folder scan has just read it
  if (r?.list.length) {
    try {
      const fresh = new Map<number, FeedSrc>()
      for (let i = 0; i < r.list.length; i += 100) {
        const ds = await tg.getPeerDialogs(r.list.slice(i, i + 100).map((x) => x.id))
        for (const d of ds) if (d) { const c: any = d.peer; fresh.set(c.id, { id: c.id, title: c.title, unread: d.unreadCount, lastRead: d.lastRead, username: c.username ?? null }) }
      }
      const list = r.list.filter((x) => fresh.has(x.id)).map((x) => fresh.get(x.id)!) // a channel you left is gone
      saveReaders(list)
      return list.filter(keep)
    } catch { /* the whole list below */ }
  }
  const out: FeedSrc[] = []
  for await (const d of tg.iterDialogs({ archived: 'keep' })) {
    const c = d.peer
    if (c.type !== 'chat' || c.chatType !== 'channel' || c.isCreator || c.isAdmin) continue
    out.push({ id: c.id, title: c.title, unread: d.unreadCount, lastRead: d.lastRead, username: c.username ?? null })
  }
  saveReaders(out)
  return out.filter(keep)
}
function saveReaders(list: FeedSrc[]) { readers = { at: Date.now(), list }; localStorage.setItem('tf.readers', JSON.stringify({ at: 0, list })) } // stored as old: next time the counts are asked again
/** The posts: only the unread ones (default; the list ends where the read ones begin), or the newest of all channels.
 *  With Telegram Premium like the official apps: Telegram's own feed (feed.getFeed, since 12/2026) – all channels merged on
 *  the server, 100 posts per request. Without it (or if Telegram refuses) one request per channel, 8 at a time. */
export async function feedPosts(srcs: FeedSrc[], unreadOnly: boolean): Promise<FeedPost[]> {
  feedCursor = null
  if (feedApi !== false) {
    try { return await viaFeed(srcs, unreadOnly) }
    catch (e: any) { feedApi = false; console.info('Telegram-Feed nicht verfügbar, lade Kanal für Kanal:', e?.message ?? e) }
  }
  return perChannel(unreadOnly ? srcs.filter((s) => s.unread > 0) : srcs, unreadOnly)
}
let feedApi: boolean | null = null // null: not tried yet; false: not available (no Premium)
let feedCursor: { srcs: FeedSrc[]; at: any } | null = null
export const feedHasMore = () => !!feedCursor
/** The next 100 posts of Telegram's feed ("Alle"), older than the ones shown. */
export async function feedMore(): Promise<FeedPost[]> {
  const c = feedCursor
  if (!c) return []
  const r = await feedPage(c.at)
  feedCursor = r.msgs.length && r.min ? { srcs: c.srcs, at: r.min } : null
  return toPosts(r.msgs, c.srcs, false)
}
async function feedPage(offset?: any) {
  const res: any = await tg.call({ _: 'feed.getFeed', filterId: 0, addOffset: 0, limit: 100, hash: 0n as any, ...(offset ? { offsetPosition: offset } : {}) } as any)
  if (res._ !== 'feed.feedMessages') return { msgs: [] as Message[], min: null }
  const peers = PeersIndex.from(res)
  const msgs = (res.messages as any[]).filter((m) => m._ === 'message').map((m) => new Msg(m, peers) as Message)
  return { msgs, min: res.minPosition ?? null }
}
function toPosts(msgs: Message[], srcs: FeedSrc[], unreadOnly: boolean): FeedPost[] {
  const by = new Map(srcs.map((x) => [x.id, x]))
  const groups = new Map<string, Message[]>()
  for (const m of msgs) {
    const src = by.get(m.chat.id) // own folders, the settings, shared folders and hidden channels are not in srcs
    if (!src || m.isService || (unreadOnly && m.id <= src.lastRead)) continue
    const g = `${src.id}:${m.groupedIdUnique ?? 'm' + m.id}`
    groups.set(g, [...(groups.get(g) ?? []), m])
  }
  return [...groups.values()].map((g) => { const src = by.get(g[0].chat.id)!; return { ...makeItem(src.id, g.sort((a, b) => a.id - b.id)), channel: src.title, username: src.username } })
}
async function viaFeed(srcs: FeedSrc[], unreadOnly: boolean): Promise<FeedPost[]> {
  const want = srcs.reduce((a, x) => a + x.unread, 0)
  if (unreadOnly && !want) { await feedPage(); feedApi = true; return [] } // nothing new – still learn whether the feed works
  const msgs: Message[] = []
  let at: any, found = 0
  for (let k = 0; k < (unreadOnly ? 10 : 1); k++) {
    const r = await feedPage(at)
    feedApi = true
    msgs.push(...r.msgs); at = r.min
    if (!r.msgs.length || !r.min) { at = null; break }
    if (unreadOnly) { found = toPosts(msgs, srcs, true).reduce((a, p) => a + p.ids.length, 0); if (found >= want || r.msgs.every((m) => { const x = srcs.find((y) => y.id === m.chat.id); return !x || m.id <= x.lastRead })) break }
  }
  let out = toPosts(msgs, srcs, unreadOnly)
  if (unreadOnly) { // a channel Telegram leaves out of its feed: the old way, just for it
    const have = new Set(out.map((p) => p.chatId))
    const missing = srcs.filter((x) => x.unread > 0 && !have.has(x.id))
    if (missing.length) out = [...out, ...(await perChannel(missing, true))]
  } else if (at) feedCursor = { srcs, at }
  return out.sort((a, b) => +b.date - +a.date)
}
async function perChannel(list: FeedSrc[], unreadOnly: boolean): Promise<FeedPost[]> {
  const out: FeedPost[] = []
  let next = 0
  const worker = async () => {
    while (next < list.length) {
      const s = list[next++]
      try {
        const msgs = await tg.getHistory(s.id, { limit: unreadOnly ? Math.min(100, s.unread + 10) : 12 })
        out.push(...toPosts(msgs, [s], unreadOnly))
      } catch { /* a channel that cannot be read right now */ }
    }
  }
  await Promise.all(Array.from({ length: 8 }, worker)) // 8 at a time, each starts as soon as one is done
  return out.sort((a, b) => +b.date - +a.date)
}
/** Read up to this post, here and in Telegram. */
export const markFeedRead = (chatId: number, maxId: number) => tg.readHistory(chatId, { maxId }).catch(() => {})

// ---------- folder sizes: like the apps, every folder's files added up (once, then every 6 hours, in the background) ----------
export const folderBytes = (): Record<string, number> => JSON.parse(localStorage.getItem('tf.bytes') ?? '{}')
let measuring = false
/** Counts the folders one after another; `onEach` gets every new number. Kept on this device. */
export async function measureFolders(ids: number[], onEach: (id: number, bytes: number) => void, force = false) {
  if (measuring) return
  const fresh = !force && Date.now() - Number(localStorage.getItem('tf.bytesAt') ?? 0) < 6 * 3600_000
  if (fresh) { const known = folderBytes(); ids = ids.filter((id) => known[id] == null); if (!ids.length) return } // only folders never counted
  measuring = true
  try {
    for (const id of ids) {
      let sum = 0, n = 0
      // shortcut: at most 6000 messages per folder (as on the phone), bigger folders are counted that far
      for await (const m of tg.iterHistory(peer(id), { limit: 6000, chunkSize: 100 })) { sum += kindOf(m)?.size ?? 0; if (++n >= 6000) break }
      const all = folderBytes(); all[id] = sum; localStorage.setItem('tf.bytes', JSON.stringify(all))
      onEach(id, sum)
    }
    if (!fresh) localStorage.setItem('tf.bytesAt', String(Date.now()))
  } catch { /* counted again next time */ } finally { measuring = false }
}

// ---------- the search index of the apps: "TELEFILES-INDEX v1" in the settings channel (raw deflate JSON, written by Android/Mac about hourly) ----------
// e: [chat, msg (TDLib id = server id × 1048576), title, text, date, file 0/1, album]. Read only here: the web never writes it.
type IdxEntry = { chat: number; msg: number; title: string; date: number; hay: string; words: string[]; file: boolean }
let idx: IdxEntry[] | null = null
let idxLoading: Promise<IdxEntry[]> | null = null
export const fold = (s: string) => s.toLowerCase().normalize('NFD').replace(/\p{M}/gu, '').replace(/ß/g, 'ss')
const splitWords = (s: string) => s.split(/[^\p{L}\p{N}]+/u).filter(Boolean)
function buildIdx(o: any): IdxEntry[] {
  return (o?.e ?? []).filter((r: any[]) => r.length >= 6).map((r: any[]) => {
    const hay = fold(`${r[2]} ${r[3]}`)
    return { chat: Number(r[0]), msg: Number(r[1]), title: String(r[2]), date: Number(r[4]), hay, words: splitWords(hay), file: Number(r[5]) === 1 }
  })
}
/** The index: at once from this device's copy, then the newest one from the channel. */
export function searchIndex(): Promise<IdxEntry[]> {
  if (idx) return Promise.resolve(idx)
  return (idxLoading ??= (async () => {
    const mine = localStorage.getItem('tf.idx')
    if (mine) try { idx = buildIdx(JSON.parse(mine)) } catch { /* fetched anew */ }
    const fresh = (async () => {
      if (!settingsId) return
      let found = (await tg.searchMessages({ chatId: settingsId, query: 'TELEFILES-INDEX', limit: 10 }).catch(() => [] as Message[])).filter((m) => m.text.startsWith('TELEFILES-INDEX') && m.media?.type === 'document')
      if (!found.length) { let n = 0; for await (const m of tg.iterHistory(settingsId, { limit: 1500 })) { if (m.text.startsWith('TELEFILES-INDEX') && m.media?.type === 'document') { found = [m]; break } if (++n >= 1500) break } }
      const newest = found.sort((a, b) => b.id - a.id)[0]
      if (!newest || localStorage.getItem('tf.idxAt') === newest.text) return
      const buf = await tg.downloadAsBuffer(newest.media as any)
      const txt = await new Response(new Blob([buf as BlobPart]).stream().pipeThrough(new DecompressionStream('deflate-raw'))).text()
      const o = JSON.parse(txt)
      idx = buildIdx(o)
      try { localStorage.setItem('tf.idx', JSON.stringify({ e: o.e })); localStorage.setItem('tf.idxAt', newest.text) } catch { /* too big for this device's storage: kept in memory */ }
    })().catch(() => {})
    if (!idx) await fresh
    if (!idx) idxLoading = null // nothing yet (e.g. the folders were still being read): try again next time
    return idx ?? []
  })())
}
/** Fetch the index early, so the first search is instant too. */
export function warmIndex() { void searchIndex() }

// messages found by the index, kept for this visit: the same search again needs no request
const idxMsgs = new Map<string, Message>()
/** At once, from the index alone (no request): every word must be found, like in the apps. Opening needs [hydrate]. */
export function searchQuick(q: string, folders: Folder[], limit = 150): Item[] {
  if (!idx) return []
  const tokens = splitWords(fold(q))
  if (!tokens.length) return []
  const ids = new Set(folders.map((f) => f.id))
  const scored: [IdxEntry, number][] = []
  for (const e of idx) {
    if (!ids.has(e.chat)) continue
    const title = fold(e.title)
    let score = 0, ok = true
    for (const t of tokens) {
      if (title.startsWith(t)) score += 6
      else if (e.words.some((w) => w.startsWith(t))) score += 4
      else if (e.hay.includes(t)) score += 2
      else { ok = false; break }
    }
    if (ok) scored.push([e, score + e.date / 1e11])
  }
  scored.sort((a, b) => b[1] - a[1])
  return scored.slice(0, limit).map(([e]) => {
    const id = Math.round(e.msg / 1048576), key = `${e.chat}-${id}`
    const m = idxMsgs.get(key)
    if (m) return makeItem(e.chat, [m])
    return { key, chatId: e.chat, ids: [id], msgs: [], title: e.title, date: new Date(e.date * 1000), kind: e.file ? 'file' : 'post', icon: 'text', size: 0, mime: '', fileName: e.file ? e.title : '', sub: '' } as Item
  })
}
/** The real messages behind index hits (one request per folder, only the ones not fetched yet). */
export async function hydrate(items: Item[]): Promise<Item[]> {
  const byChat = new Map<number, number[]>()
  for (const it of items) if (!it.msgs.length) byChat.set(it.chatId, [...(byChat.get(it.chatId) ?? []), it.ids[0]])
  await Promise.all([...byChat].map(async ([chat, ids]) => {
    try { for (const m of await tg.getMessages(peer(chat), ids)) if (m && !m.isService) idxMsgs.set(`${chat}-${m.id}`, m) } catch { /* deleted or not reachable */ }
  }))
  return items.flatMap((it) => { if (it.msgs.length) return [it]; const m = idxMsgs.get(it.key); return m ? [makeItem(it.chatId, [m])] : [] })
}
// ---------- live: whatever changes in a folder (here, in the apps, in Telegram itself) is told to the open views ----------
export type Change = { chat: number; deleted?: number[] }
const listeners = new Set<(c: Change) => void>()
export function onChange(f: (c: Change) => void) { listeners.add(f); return () => { listeners.delete(f) } }
let wired = false
export function watchUpdates() {
  if (wired) return
  wired = true
  const emit = (c: Change) => listeners.forEach((f) => { try { f(c) } catch { /* one view's problem stays there */ } })
  tg.onNewMessage.add((m) => emit({ chat: m.chat.id }))
  tg.onEditMessage.add((m) => emit({ chat: m.chat.id }))
  // a deletion only says the channel (raw id) – or nothing for a private chat, where only "Meine Dateien" matters here
  tg.onDeleteMessage.add((u) => emit({ chat: u.channelId ? -1000000000000 - u.channelId : savedId, deleted: u.messageIds }))
}
/** Like the apps' openChat: Telegram then surely sends every change of this channel (closed again when another one opens). */
const opened = new Set<number>()
export async function watchFolder(ids: number[]) {
  const want = new Set(ids.filter((id) => id < -1000000000000))
  for (const id of [...opened]) if (!want.has(id)) { opened.delete(id); tg.closeChat(id).catch(() => {}) }
  for (const id of want) if (!opened.has(id)) { opened.add(id); tg.openChat(id).catch(() => opened.delete(id)) }
}

/** A note (a text post) in a folder. */
export async function postText(chatId: number, text: string) { await tg.sendText(peer(chatId), text, { disableWebPreview: false }) }
/** A file from the web: the browser fetches it if the site allows that, else Telegram's servers fetch it; else false. */
export async function importUrl(chatId: number, url: string, progress: (f: number) => void): Promise<boolean> {
  const name = decodeURIComponent(new URL(url).pathname.split('/').pop() || 'download')
  try {
    const r = await fetch(url, { mode: 'cors' })
    if (r.ok) {
      const b = await r.blob()
      if (!/^text\/html/.test(b.type)) { await upload(chatId, new File([b], name, { type: b.type }), progress); return true }
    }
  } catch { /* the site does not let a page read it: Telegram tries */ }
  try { await tg.sendMedia(peer(chatId), InputMedia.document(url, { fileName: name })); return true } catch { return false }
}

// for checking in the browser while developing (not in the built app)
if (import.meta.env.DEV) (globalThis as any).__tfIdx = () => ({ n: idx?.length ?? -1, loading: !!idxLoading, settings: settingsId, q: (s: string) => idx?.filter((e) => e.hay.includes(fold(s))).map((e) => e.title) })
