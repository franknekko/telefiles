// ZIP files in Telegram, read in place: the list of files and single files out of it, without downloading the whole archive.
// Works for one .zip and for the split archives the apps make ("zip -s": .z01, .z02 … .zip), also ZIP64.
import type { Message } from '@mtcute/web'
import { readRange, tg } from './tg'
import { tr, loc } from './i18n'

export type ZEntry = { name: string; size: number; csize: number; method: number; flags: number; at: number }

const nameOf = (m: Message) => ((m.media as any)?.fileName as string) ?? ''
export const isZipPart = (m: Message) => /\.(zip|z\d\d)$/i.test(nameOf(m))

/** The parts as one long file: .z01, .z02 … and the .zip last (it holds the table of contents). */
class Joined {
  parts: Message[]; starts: number[] = []; total = 0
  constructor(msgs: Message[]) {
    const n = (m: Message) => { const e = nameOf(m).match(/\.z(\d\d)$/i); return e ? Number(e[1]) : 1e9 }
    this.parts = msgs.filter(isZipPart).sort((a, b) => n(a) - n(b))
    for (const p of this.parts) { this.starts.push(this.total); this.total += (p.media as any).fileSize ?? 0 }
  }
  abs(disk: number, off: number) { return (this.starts[disk] ?? 0) + off }
  async read(off: number, len: number): Promise<Uint8Array> {
    const out = new Uint8Array(len)
    let done = 0
    for (let i = 0; i < this.parts.length && done < len; i++) {
      const s = this.starts[i], e = s + ((this.parts[i].media as any).fileSize ?? 0)
      const from = off + done
      if (from >= e) continue
      const n = Math.min(len - done, e - from)
      out.set(await readRange(this.parts[i], from - s, n), done)
      done += n
    }
    if (done < len) throw new Error(tr('ZIP unvollständig: ein Teil fehlt.'))
    return out
  }
}

const u16 = (b: Uint8Array, o: number) => b[o] | (b[o + 1] << 8)
const u32 = (b: Uint8Array, o: number) => (b[o] | (b[o + 1] << 8) | (b[o + 2] << 16)) + b[o + 3] * 0x1000000
const u64 = (b: Uint8Array, o: number) => u32(b, o) + u32(b, o + 4) * 0x100000000

/** One split archive (.z01 … .zip, the parts may sit in several posts), or each .zip on its own ("Teil 2 von 3.zip" are whole ZIPs). */
export async function openZip(msgs: Message[]) {
  const zips = msgs.filter(isZipPart)
  if (!zips.length) throw new Error(tr('Keine ZIP-Datei.'))
  if (zips.some((m) => /\.z\d\d$/i.test(nameOf(m)))) return openOne(await allParts(zips))
  const all = await Promise.all(zips.map((m) => openOne([m])))
  const entries = all.flatMap((a) => a.entries.map((e) => ({ ...e, src: a })))
  return { entries, extract: (e: ZEntry) => (e as any).src.extract(e) as Promise<Blob> }
}

// the apps post at most 10 parts per album: the others are in the posts next to it, found by name
async function allParts(have: Message[]): Promise<Message[]> {
  const base = nameOf(have[0]).replace(/\.(zip|z\d\d)$/i, '')
  const byName = new Map(have.map((m) => [nameOf(m), m]))
  try {
    for await (const m of tg.iterSearchMessages({ chatId: have[0].chat.id, query: base, limit: 200 })) {
      const n = nameOf(m)
      if (n.replace(/\.(zip|z\d\d)$/i, '') === base && isZipPart(m) && !byName.has(n)) byName.set(n, m)
    }
  } catch { /* then only what the post holds */ }
  return [...byName.values()]
}

async function openOne(msgs: Message[]) {
  const z = new Joined(msgs)
  const tailLen = Math.min(65_557, z.total)
  const tail = await z.read(z.total - tailLen, tailLen)
  let e = -1
  for (let i = tail.length - 22; i >= 0; i--) if (u32(tail, i) === 0x06054b50) { e = i; break }
  if (e < 0) throw new Error(tr('Kein Inhaltsverzeichnis gefunden – ist es wirklich eine ZIP-Datei?'))
  let disks = u16(tail, e + 4) + 1 // the .zip is the last one
  let count = u16(tail, e + 10), cdSize = u32(tail, e + 12), cdOff = u32(tail, e + 16), cdDisk = u16(tail, e + 6)
  if (count === 0xffff || cdSize === 0xffffffff || cdOff === 0xffffffff || cdDisk === 0xffff) {
    const l = e - 20 // ZIP64: the locator sits right before
    if (l < 0 || u32(tail, l) !== 0x07064b50) throw new Error(tr('ZIP64 ohne Verweis.'))
    disks = u32(tail, l + 16)
    const z64 = await z.read(z.abs(u32(tail, l + 4), u64(tail, l + 8)), 56)
    cdDisk = u32(z64, 20); count = u64(z64, 32); cdSize = u64(z64, 40); cdOff = u64(z64, 48)
  }
  if (disks > 1 && z.parts.length < disks) throw new Error(tr('Es fehlen ZIP-Teile: {0} von {1} gefunden.', z.parts.length, disks))
  const cd = await z.read(z.abs(cdDisk, cdOff), cdSize)
  const entries: ZEntry[] = []
  for (let p = 0, k = 0; k < count && p + 46 <= cd.length && u32(cd, p) === 0x02014b50; k++) {
    const nl = u16(cd, p + 28), xl = u16(cd, p + 30), cl = u16(cd, p + 32)
    let csize = u32(cd, p + 20), size = u32(cd, p + 24), off = u32(cd, p + 42), disk = u16(cd, p + 34)
    const name = new TextDecoder().decode(cd.subarray(p + 46, p + 46 + nl))
    // ZIP64 extra field: only the values that did not fit are there, in this order
    for (let x = p + 46 + nl; x + 4 <= p + 46 + nl + xl;) {
      const id = u16(cd, x), len = u16(cd, x + 2)
      if (id === 1) {
        let q = x + 4
        if (size === 0xffffffff) { size = u64(cd, q); q += 8 }
        if (csize === 0xffffffff) { csize = u64(cd, q); q += 8 }
        if (off === 0xffffffff) { off = u64(cd, q); q += 8 }
        if (disk === 0xffff) disk = u32(cd, q)
      }
      x += 4 + len
    }
    if (!name.endsWith('/')) entries.push({ name, size, csize, method: u16(cd, p + 10), flags: u16(cd, p + 8), at: z.abs(disk, off) })
    p += 46 + nl + xl + cl
  }
  return { entries, extract: (en: ZEntry) => extract(z, en) }
}

async function extract(z: Joined, en: ZEntry): Promise<Blob> {
  if (en.flags & 1) throw new Error(tr('Diese Datei im ZIP ist verschlüsselt.'))
  const h = await z.read(en.at, 30)
  if (u32(h, 0) !== 0x04034b50) throw new Error(tr('ZIP beschädigt.'))
  const data = await z.read(en.at + 30 + u16(h, 26) + u16(h, 28), en.csize)
  if (en.method === 0) return new Blob([data as BlobPart])
  if (en.method !== 8) throw new Error(tr('Diese Packart kann der Browser nicht entpacken.'))
  return new Response(new Blob([data as BlobPart]).stream().pipeThrough(new DecompressionStream('deflate-raw'))).blob()
}
