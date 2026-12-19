// Chats like in Telegram: history, sending, replies, edits, reactions – and each chat's own look (theme and wallpaper).
// The look lives on Telegram's servers (messages.setChatTheme / setChatWallPaper), so it is the same in the official apps.
import { InputMedia, Document } from '@mtcute/web'
import type { Message, Chat, User } from '@mtcute/web'
import { tg, savedId } from './tg'
import { tr, loc } from './i18n'

const peer = (id: number) => (id === savedId ? 'me' : id)

// ---------- messages ----------
export async function history(chatId: number, before = 0, limit = 50): Promise<Message[]> {
  const msgs = await tg.getHistory(peer(chatId), { limit, offset: before ? { id: before, date: 0 } : undefined })
  return msgs.reverse() // oldest first, like a chat reads
}
export async function sendText(chatId: number, text: string, replyTo?: number) {
  return tg.sendText(peer(chatId), text, replyTo ? { replyTo } : {})
}
export async function editText(chatId: number, id: number, text: string) {
  return tg.editMessage({ chatId: peer(chatId), message: id, text })
}
export async function remove(chatId: number, ids: number[], forAll: boolean) {
  await tg.deleteMessagesById(peer(chatId), ids, { revoke: forAll })
}
export async function sendFile(chatId: number, file: File, caption: string, replyTo: number | undefined, progress: (f: number) => void) {
  const media = file.type.startsWith('image/') && !file.type.includes('gif') && file.size < 10_000_000
    ? InputMedia.photo(file, { caption })
    : file.type.startsWith('video/') ? InputMedia.video(file, { caption, fileName: file.name, fileMime: file.type, supportsStreaming: true })
    : InputMedia.document(file, { caption, fileName: file.name, fileMime: file.type || undefined })
  return tg.sendMedia(peer(chatId), media, { ...(replyTo ? { replyTo } : {}), progressCallback: (u, t) => progress(t ? u / t : 0) })
}
export const react = (chatId: number, id: number, emoji: string | null) => tg.sendReaction({ chatId: peer(chatId), message: id, emoji })
export const markRead = (chatId: number, maxId: number) => tg.readHistory(peer(chatId), { maxId }).catch(() => {})
export const forwardTo = (from: number, ids: number[], to: number) => tg.forwardMessagesById({ fromChatId: peer(from), messages: ids, toChatId: peer(to) })

/** New, changed and deleted messages of one chat while it is open. */
export function live(chatId: number, on: { add: (m: Message) => void; edit: (m: Message) => void; del: (ids: number[]) => void }) {
  const raw = chatId < -1000000000000 ? -1000000000000 - chatId : 0 // channels and supergroups say their id when deleting
  const a = (m: Message) => { if (m.chat.id === chatId) on.add(m) }
  const e = (m: Message) => { if (m.chat.id === chatId) on.edit(m) }
  const d = (u: { channelId: number | null; messageIds: number[] }) => { if (raw ? u.channelId === raw : !u.channelId) on.del(u.messageIds) }
  tg.onNewMessage.add(a); tg.onEditMessage.add(e); tg.onDeleteMessage.add(d as any)
  if (raw) tg.openChat(chatId).catch(() => {})
  return () => { tg.onNewMessage.remove(a); tg.onEditMessage.remove(e); tg.onDeleteMessage.remove(d as any); if (raw) tg.closeChat(chatId).catch(() => {}) }
}

/** Who and where: name, "online" / "zuletzt …" or the member count. */
export async function info(chatId: number): Promise<{ title: string; sub: string; canWrite: boolean; isUser: boolean }> {
  if (chatId > 0 || chatId === savedId) { // a person or a bot (getChat is only for groups and channels)
    const [u] = (await tg.getUsers(peer(chatId))) as User[]
    const st = u.isBot ? 'Bot' : u.status === 'online' ? 'online' : u.lastOnline ? tr('zuletzt {0}', when(u.lastOnline)) : u.status === 'recently' ? tr('kürzlich online') : u.status === 'within_week' ? tr('diese Woche online') : u.status === 'within_month' ? tr('diesen Monat online') : tr('vor langer Zeit online')
    return { title: u.displayName, sub: st, canWrite: true, isUser: true }
  }
  const ch = (await tg.getChat(peer(chatId))) as Chat
  const n = ch.membersCount
  const broadcast = ch.chatType === 'channel'
  return { title: ch.displayName, sub: n ? `${n.toLocaleString(loc)} ${broadcast ? tr('Abonnenten') : tr('Mitglieder')}` : broadcast ? tr('Kanal') : tr('Gruppe'), canWrite: !broadcast || ch.isAdmin || ch.isCreator, isUser: false }
}
function when(d: Date) {
  const now = new Date()
  const t = d.toLocaleTimeString(loc, { hour: '2-digit', minute: '2-digit' })
  if (d.toDateString() === now.toDateString()) return tr('um {0}', t)
  const y = new Date(now); y.setDate(now.getDate() - 1)
  if (d.toDateString() === y.toDateString()) return tr('gestern um {0}', t)
  return tr('am {0}', d.toLocaleDateString(loc, { day: 'numeric', month: 'short' }))
}

// ---------- the look of a chat ----------
export type Look = {
  bg: string                 // CSS background (colour or gradient), or '' for the app's default
  pattern: string | null     // blob URL of the SVG pattern (Telegram's tgv), drawn over bg
  intensity: number          // the pattern's strength 0…1; < 0: dark mode (pattern lets the colours shine through black)
  image: string | null       // a photo wallpaper (blob URL)
  blur: boolean
  accent: string | null      // the theme's accent (links, names)
  out: string | null         // background of your own messages (CSS)
  emoticon: string | null    // the chosen chat theme
  custom: boolean            // a wallpaper of its own (not from the theme)
}
const hex = (n?: number) => (n == null ? null : '#' + (n >>> 0 & 0xffffff).toString(16).padStart(6, '0'))
export function gradient(colors: (string | null)[], rotation = 0): string {
  const c = colors.filter(Boolean) as string[]
  if (!c.length) return ''
  if (c.length === 1) return c[0]
  if (c.length === 2) return `linear-gradient(${180 + rotation}deg, ${c[0]}, ${c[1]})`
  // 3–4 colours: Telegram's "freeform" gradient, approximated by soft spots in the corners
  const at = ['20% 15%', '85% 25%', '75% 90%', '15% 80%']
  return c.map((x, i) => `radial-gradient(circle at ${at[i]}, ${x} 0%, transparent 65%)`).join(', ') + `, ${c[0]}`
}

let themesP: Promise<any[]> | null = null
/** Telegram's chat themes (the emojis 🏠 🐥 ⛄ …), each with a light and a dark version. */
export function chatThemes(): Promise<any[]> {
  themesP ??= tg.call({ _: 'account.getChatThemes', hash: 0n as any } as any).then((r: any) => (r._ === 'account.themes' ? r.themes.filter((t: any) => t.emoticon) : []), () => { themesP = null; return [] })
  return themesP
}
const docs = new Map<string, Promise<string | null>>()
function docUrl(raw: any, gz: boolean): Promise<string | null> {
  const k = String(raw.id)
  if (!docs.has(k)) docs.set(k, (async () => {
    try {
      const buf = await tg.downloadAsBuffer(new Document(raw) as any)
      if (!gz) return URL.createObjectURL(new Blob([buf as BlobPart], { type: raw.mimeType || 'image/jpeg' }))
      const svg = await new Response(new Blob([buf as BlobPart]).stream().pipeThrough(new DecompressionStream('gzip'))).text()
      return URL.createObjectURL(new Blob([svg], { type: 'image/svg+xml' }))
    } catch { return null }
  })())
  return docs.get(k)!
}
async function wallLook(w: any, dark: boolean): Promise<Partial<Look>> {
  const s = w?.settings ?? {}
  const colors = [hex(s.backgroundColor), hex(s.secondBackgroundColor), hex(s.thirdBackgroundColor), hex(s.fourthBackgroundColor)]
  const out: Partial<Look> = { bg: gradient(colors, s.rotation ?? 0), blur: !!s.blur, pattern: null, image: null, intensity: (s.intensity ?? 50) / 100 }
  if (w?._ === 'wallPaper' && w.document?._ === 'document') {
    if (w.pattern) { out.pattern = await docUrl(w.document, true); if (dark && out.intensity! > 0) out.intensity = -out.intensity! }
    else out.image = await docUrl(w.document, false)
  }
  return out
}
/** The look of a chat as the official apps show it: its theme (light or dark like the app) and its own wallpaper. */
export async function look(chatId: number, dark: boolean): Promise<Look> {
  const empty: Look = { bg: '', pattern: null, intensity: 0, image: null, blur: false, accent: null, out: null, emoticon: null, custom: false }
  if (chatId === savedId) return empty
  const full = await fullOf(chatId)
  const emoticon: string | null = full?.theme?.emoticon ?? full?.themeEmoticon ?? null
  let l: Look = { ...empty, emoticon }
  if (emoticon) {
    const t = (await chatThemes()).find((x) => x.emoticon === emoticon)
    const set = t?.settings?.find((s: any) => (s.baseTheme._ === 'baseThemeNight' || s.baseTheme._ === 'baseThemeTinted') === dark) ?? t?.settings?.[0]
    if (set) {
      l.accent = hex(set.accentColor)
      l.out = set.messageColors?.length ? gradient(set.messageColors.map(hex), 0) : hex(set.outboxAccentColor ?? set.accentColor)
      if (set.wallpaper) l = { ...l, ...(await wallLook(set.wallpaper, dark)) }
    }
  }
  if (full?.wallpaper) l = { ...l, ...(await wallLook(full.wallpaper, dark)), custom: true }
  return l
}
async function fullOf(chatId: number): Promise<any> {
  const p: any = await tg.resolvePeer(peer(chatId))
  if (p._ === 'inputPeerUser' || p._ === 'inputPeerSelf') return (await tg.call({ _: 'users.getFullUser', id: p._ === 'inputPeerSelf' ? { _: 'inputUserSelf' } : { _: 'inputUser', userId: p.userId, accessHash: p.accessHash } } as any) as any).fullUser
  if (p._ === 'inputPeerChannel') return (await tg.call({ _: 'channels.getFullChannel', channel: { _: 'inputChannel', channelId: p.channelId, accessHash: p.accessHash } } as any) as any).fullChat
  if (p._ === 'inputPeerChat') return (await tg.call({ _: 'messages.getFullChat', chatId: p.chatId } as any) as any).fullChat
  return null
}
/** Sets the chat's theme for both of you (like the apps); null = no theme. */
export async function setTheme(chatId: number, emoticon: string | null) {
  await tg.call({ _: 'messages.setChatTheme', peer: await tg.resolvePeer(peer(chatId)), theme: emoticon ? { _: 'inputChatTheme', emoticon } : { _: 'inputChatThemeEmpty' } } as any)
}
/** A colour or gradient wallpaper just for this chat (only you see it; like "Hintergrund festlegen" → "Nur für mich"). */
export async function setWallColors(chatId: number, colors: number[], rotation = 0) {
  const [a, b, c, d] = colors
  await tg.call({
    _: 'messages.setChatWallPaper', peer: await tg.resolvePeer(peer(chatId)),
    wallpaper: { _: 'inputWallPaperNoFile', id: 0n },
    settings: { _: 'wallPaperSettings', backgroundColor: a, secondBackgroundColor: b, thirdBackgroundColor: c, fourthBackgroundColor: d, rotation },
  } as any)
}
/** One of your Telegram wallpapers (Einstellungen → Chat-Hintergrund) for this chat, with its pattern and colours. */
export async function setWallSaved(chatId: number, w: any) {
  await tg.call({ _: 'messages.setChatWallPaper', peer: await tg.resolvePeer(peer(chatId)), wallpaper: { _: 'inputWallPaper', id: w.id, accessHash: w.accessHash }, settings: { ...(w.settings ?? {}), _: 'wallPaperSettings' } } as any)
}
/** Back to the theme's wallpaper. */
export async function resetWall(chatId: number) {
  await tg.call({ _: 'messages.setChatWallPaper', peer: await tg.resolvePeer(peer(chatId)), revert: true } as any)
}
let wallsP: Promise<any[]> | null = null
/** The wallpapers you have in Telegram (the patterns with colours), for choosing. */
export function savedWalls(): Promise<any[]> {
  wallsP ??= tg.call({ _: 'account.getWallPapers', hash: 0n as any } as any).then((r: any) => (r.wallpapers ?? []).filter((w: any) => w._ === 'wallPaper' && w.pattern && w.settings?.backgroundColor != null).slice(0, 24), () => { wallsP = null; return [] })
  return wallsP
}
export async function wallPreview(w: any, dark: boolean): Promise<Partial<Look>> { return wallLook(w, dark) }

// ---------- text with its formatting ----------
const esc = (s: string) => s.replace(/[&<>"]/g, (c) => ({ '&': '&amp;', '<': '&lt;', '>': '&gt;', '"': '&quot;' })[c]!)
/** The message text as safe HTML: bold, italic, code, links, mentions, spoilers – as Telegram formats it. */
export function html(m: Message): string {
  const text = m.text ?? ''
  const ents = ((m.raw as any).entities ?? []) as any[]
  if (!text) return ''
  const opens = new Map<number, string[]>(), closes = new Map<number, string[]>()
  const put = (map: Map<number, string[]>, i: number, s: string, front = false) => { const a = map.get(i) ?? []; front ? a.unshift(s) : a.push(s); map.set(i, a) }
  for (const e of ents) {
    let o = '', c = ''
    switch (e._) {
      case 'messageEntityBold': o = '<b>'; c = '</b>'; break
      case 'messageEntityItalic': o = '<i>'; c = '</i>'; break
      case 'messageEntityUnderline': o = '<u>'; c = '</u>'; break
      case 'messageEntityStrike': o = '<s>'; c = '</s>'; break
      case 'messageEntityCode': o = '<code>'; c = '</code>'; break
      case 'messageEntityPre': o = '<pre>'; c = '</pre>'; break
      case 'messageEntitySpoiler': o = '<span class="spoiler" tabindex="0">'; c = '</span>'; break
      case 'messageEntityBlockquote': o = '<blockquote>'; c = '</blockquote>'; break
      case 'messageEntityTextUrl': if (/^(https?|tg|mailto):/i.test(e.url)) { o = `<a href="${esc(e.url)}" target="_blank" rel="noopener">`; c = '</a>' } break
      case 'messageEntityUrl': { const u = text.slice(e.offset, e.offset + e.length); o = `<a href="${esc(/^https?:/i.test(u) ? u : 'https://' + u)}" target="_blank" rel="noopener">`; c = '</a>'; break }
      case 'messageEntityMention': { const u = text.slice(e.offset + 1, e.offset + e.length); o = `<a href="https://t.me/${esc(u)}" target="_blank" rel="noopener">`; c = '</a>'; break }
      case 'messageEntityEmail': { const u = text.slice(e.offset, e.offset + e.length); o = `<a href="mailto:${esc(u)}">`; c = '</a>'; break }
    }
    if (!o) continue
    put(opens, e.offset, o); put(closes, e.offset + e.length, c, true)
  }
  let out = ''
  for (let i = 0; i <= text.length; i++) {
    for (const c of closes.get(i) ?? []) out += c
    for (const o of opens.get(i) ?? []) out += o
    if (i < text.length) out += esc(text[i])
  }
  return out
}

/** What a service message says ("X ist beigetreten", "Videochat gestartet" …), short. */
export function serviceText(m: Message): string {
  const a: any = (m.raw as any).action ?? {}
  const who = (m.sender as any)?.displayName ?? ''
  switch (a._) {
    case 'messageActionChatAddUser': return `${who} hat jemanden hinzugefügt`
    case 'messageActionChatJoinedByLink': case 'messageActionChatJoinedByRequest': return tr('{0} ist beigetreten', who)
    case 'messageActionChatDeleteUser': return tr('{0} hat die Gruppe verlassen', who)
    case 'messageActionChatEditTitle': return tr('{0} hat den Namen in „{1}“ geändert', who, a.title)
    case 'messageActionChatEditPhoto': return tr('{0} hat das Bild geändert', who)
    case 'messageActionPinMessage': return tr('{0} hat eine Nachricht angeheftet', who)
    case 'messageActionGroupCall': return a.duration ? tr('Videochat beendet') : tr('Videochat gestartet')
    case 'messageActionPhoneCall': return a.video ? 'Videoanruf' : 'Anruf'
    case 'messageActionSetChatTheme': return tr('{0} hat das Design geändert', who)
    case 'messageActionSetChatWallPaper': return tr('{0} hat den Hintergrund geändert', who)
    case 'messageActionChatCreate': case 'messageActionChannelCreate': return tr('Chat erstellt')
    case 'messageActionContactSignUp': return tr('{0} ist jetzt bei Telegram', who)
    default: return 'Ereignis'
  }
}
