package app.telefiles;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.zip.CRC32;
import java.util.zip.Inflater;
import java.util.zip.InflaterInputStream;

/**
 * Split ZIP archives (name.z01, name.z02, ..., name.zip) as written by "zip -s": reader and writer.
 * Pure Java on purpose (no Android classes), so it can be tested on a computer.
 * The parts are one stream cut into pieces; an entry's position is (disk number, offset inside that disk).
 */
public final class SplitZip implements Closeable {
    public static final class Entry {
        public String name; public long csize, usize, off, crc; public int disk, method, flags;
        public boolean isDirectory() { return name.endsWith("/"); }
    }

    private final RandomAccessFile[] f;
    private final long[] start;
    private final long total;

    /** [parts] in archive order: .z01, .z02, ..., and the .zip last. */
    public SplitZip(List<File> parts) throws IOException {
        f = new RandomAccessFile[parts.size()]; start = new long[parts.size()];
        long s = 0;
        for (int i = 0; i < f.length; i++) { f[i] = new RandomAccessFile(parts.get(i), "r"); start[i] = s; s += f[i].length(); }
        total = s;
    }

    @Override public void close() throws IOException { for (RandomAccessFile r : f) r.close(); }

    /** Reads n bytes at an absolute position of the joined stream. */
    void readAt(long abs, byte[] b, int o, int n) throws IOException {
        while (n > 0) {
            int d = diskOf(abs);
            long inDisk = abs - start[d];
            int chunk = (int) Math.min(n, f[d].length() - inDisk);
            if (chunk <= 0) throw new EOFException();
            f[d].seek(inDisk); f[d].readFully(b, o, chunk);
            abs += chunk; o += chunk; n -= chunk;
        }
    }
    private int diskOf(long abs) {
        int lo = 0, hi = f.length - 1;
        while (lo < hi) { int mid = (lo + hi + 1) >>> 1; if (start[mid] <= abs) lo = mid; else hi = mid - 1; }
        return lo;
    }
    private static ByteBuffer le(byte[] b) { return ByteBuffer.wrap(b).order(ByteOrder.LITTLE_ENDIAN); }
    private static int u16(ByteBuffer b, int p) { return b.getShort(p) & 0xFFFF; }
    private static long u32(ByteBuffer b, int p) { return b.getInt(p) & 0xFFFFFFFFL; }

    public List<Entry> entries() throws IOException {
        int tail = (int) Math.min(total, 70000);
        byte[] t = new byte[tail]; readAt(total - tail, t, 0, tail);
        ByteBuffer tb = le(t);
        int e = -1;
        for (int i = tail - 22; i >= 0; i--) if (tb.getInt(i) == 0x06054b50) { e = i; break; }
        if (e < 0) throw new IOException("kein ZIP-Ende gefunden");
        long cdDisk = u16(tb, e + 6), nEntries = u16(tb, e + 10), cdSize = u32(tb, e + 12), cdOff = u32(tb, e + 16);
        if (e >= 20 && tb.getInt(e - 20) == 0x07064b50) {
            long zDisk = u32(tb, e - 20 + 4), zOff = tb.getLong(e - 20 + 8);
            byte[] z = new byte[56]; readAt(start[(int) zDisk] + zOff, z, 0, 56);
            ByteBuffer zb = le(z);
            if (zb.getInt(0) == 0x06064b50) { cdDisk = u32(zb, 20); nEntries = zb.getLong(32); cdSize = zb.getLong(40); cdOff = zb.getLong(48); }
        }
        byte[] cd = new byte[(int) cdSize]; readAt(start[(int) cdDisk] + cdOff, cd, 0, cd.length);
        ByteBuffer cb = le(cd);
        List<Entry> out = new ArrayList<>();
        int p = 0;
        for (long i = 0; i < nEntries && p + 46 <= cd.length; i++) {
            if (cb.getInt(p) != 0x02014b50) break;
            Entry en = new Entry();
            en.flags = u16(cb, p + 8); en.method = u16(cb, p + 10); en.crc = u32(cb, p + 16);
            en.csize = u32(cb, p + 20); en.usize = u32(cb, p + 24);
            int nl = u16(cb, p + 28), xl = u16(cb, p + 30), cl = u16(cb, p + 32);
            en.disk = u16(cb, p + 34); en.off = u32(cb, p + 42);
            en.name = new String(cd, p + 46, nl, StandardCharsets.UTF_8);
            int x = p + 46 + nl, xe = x + xl;
            while (x + 4 <= xe) {
                int tag = u16(cb, x), sz = u16(cb, x + 2), q = x + 4;
                if (tag == 1) {
                    if (en.usize == 0xFFFFFFFFL && q + 8 <= x + 4 + sz) { en.usize = cb.getLong(q); q += 8; }
                    if (en.csize == 0xFFFFFFFFL && q + 8 <= x + 4 + sz) { en.csize = cb.getLong(q); q += 8; }
                    if (en.off == 0xFFFFFFFFL && q + 8 <= x + 4 + sz) { en.off = cb.getLong(q); q += 8; }
                    if (en.disk == 0xFFFF && q + 4 <= x + 4 + sz) { en.disk = cb.getInt(q); }
                }
                x += 4 + sz;
            }
            out.add(en);
            p += 46 + nl + xl + cl;
        }
        return out;
    }

    /** The uncompressed bytes of one entry. */
    public InputStream open(Entry e) throws IOException {
        if ((e.flags & 1) != 0) throw new IOException("verschlüsselte ZIP wird nicht unterstützt");
        long abs = start[e.disk] + e.off;
        byte[] h = new byte[30]; readAt(abs, h, 0, 30);
        ByteBuffer hb = le(h);
        if (hb.getInt(0) != 0x04034b50) throw new IOException("Eintrag nicht gefunden: " + e.name);
        long data = abs + 30 + u16(hb, 26) + u16(hb, 28);
        final long end = data + e.csize;
        InputStream raw = new InputStream() {
            long pos = data;
            @Override public int read() throws IOException { byte[] one = new byte[1]; return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF; }
            @Override public int read(byte[] b, int o, int n) throws IOException {
                if (pos >= end) return -1;
                int c = (int) Math.min(n, end - pos);
                readAt(pos, b, o, c); pos += c; return c;
            }
        };
        if (e.method == 0) return new BufferedInputStream(raw, 1 << 16);
        if (e.method == 8) return new InflaterInputStream(new BufferedInputStream(raw, 1 << 16), new Inflater(true), 1 << 16);
        throw new IOException("Kompressionsart " + e.method + " wird nicht unterstützt");
    }

    // ===================================================== writer =====================================================

    public interface Progress { void bytes(long done); }

    /**
     * Writes one file as a split ZIP (stored, no compression: big files are media anyway) with parts of at most [partSize] bytes:
     * name.z01, name.z02, ..., name.zip. [entryName] is the path inside the archive. Returns the parts in archive order.
     */
    public static List<File> writeSingle(File src, String entryName, File dir, String base, long partSize, Progress progress) throws IOException {
        long size = src.length();
        CRC32 crc = new CRC32();
        try (InputStream in = new BufferedInputStream(new FileInputStream(src), 1 << 16)) {
            byte[] b = new byte[1 << 16]; int n; long done = 0;
            while ((n = in.read(b)) > 0) { crc.update(b, 0, n); done += n; if (progress != null) progress.bytes(done / 2); }
        }
        byte[] name = entryName.getBytes(StandardCharsets.UTF_8);
        Out out = new Out(dir, base, partSize);
        out.write(le4(0x08074b50), 0, 4);                                   // spanning marker
        int disk0 = out.disk; long off0 = out.inPart;
        // local header with ZIP64 sizes
        ByteBuffer lh = ByteBuffer.allocate(30 + name.length + 20).order(ByteOrder.LITTLE_ENDIAN);
        lh.putInt(0x04034b50).putShort((short) 45).putShort((short) 0x0800).putShort((short) 0).putShort((short) 0).putShort((short) 0x21)
          .putInt((int) crc.getValue()).putInt(-1).putInt(-1).putShort((short) name.length).putShort((short) 20).put(name)
          .putShort((short) 1).putShort((short) 16).putLong(size).putLong(size);
        out.header(lh.array());
        disk0 = out.disk; off0 = out.inPart - lh.array().length;
        try (InputStream in = new BufferedInputStream(new FileInputStream(src), 1 << 16)) {
            byte[] b = new byte[1 << 16]; int n; long done = 0;
            while ((n = in.read(b)) > 0) { out.write(b, 0, n); done += n; if (progress != null) progress.bytes(size / 2 + done / 2); }
        }
        // central directory + ZIP64 end records + end record: all in the last part
        ByteBuffer cd = ByteBuffer.allocate(46 + name.length + 20).order(ByteOrder.LITTLE_ENDIAN);
        cd.putInt(0x02014b50).putShort((short) 45).putShort((short) 45).putShort((short) 0x0800).putShort((short) 0).putShort((short) 0).putShort((short) 0x21)
          .putInt((int) crc.getValue()).putInt(-1).putInt(-1).putShort((short) name.length).putShort((short) 20).putShort((short) 0)
          .putShort((short) disk0).putShort((short) 0).putInt(0).putInt((int) off0).put(name)
          .putShort((short) 1).putShort((short) 16).putLong(size).putLong(size);
        int tailLen = cd.capacity() + 56 + 20 + 22;
        out.reserve(tailLen);
        int cdDisk = out.disk; long cdOff = out.inPart;
        out.write(cd.array(), 0, cd.capacity());
        long z64Off = out.inPart; int z64Disk = out.disk;
        ByteBuffer z = ByteBuffer.allocate(56).order(ByteOrder.LITTLE_ENDIAN);
        z.putInt(0x06064b50).putLong(44).putShort((short) 45).putShort((short) 45).putInt(cdDisk).putInt(cdDisk).putLong(1).putLong(1).putLong(cd.capacity()).putLong(cdOff);
        out.write(z.array(), 0, 56);
        ByteBuffer loc = ByteBuffer.allocate(20).order(ByteOrder.LITTLE_ENDIAN);
        loc.putInt(0x07064b50).putInt(z64Disk).putLong(z64Off).putInt(out.disk + 1);
        out.write(loc.array(), 0, 20);
        ByteBuffer eo = ByteBuffer.allocate(22).order(ByteOrder.LITTLE_ENDIAN);
        eo.putInt(0x06054b50).putShort((short) out.disk).putShort((short) cdDisk).putShort((short) 1).putShort((short) 1).putInt(cd.capacity()).putInt((int) cdOff).putShort((short) 0);
        out.write(eo.array(), 0, 22);
        return out.finish();
    }

    private static byte[] le4(int v) { return ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(v).array(); }

    private static final class Out {
        final File dir; final String base; final long part; final List<File> files = new ArrayList<>();
        OutputStream cur; int disk = -1; long inPart;
        Out(File dir, String base, long part) throws IOException { this.dir = dir; this.base = base; this.part = part; roll(); }
        void roll() throws IOException {
            if (cur != null) cur.close();
            disk++; inPart = 0;
            File f = new File(dir, base + String.format(Locale.ROOT, ".z%02d", disk + 1));
            files.add(f); cur = new BufferedOutputStream(new FileOutputStream(f), 1 << 16);
        }
        void write(byte[] b, int o, int n) throws IOException {
            while (n > 0) {
                if (inPart >= part) roll();
                int c = (int) Math.min(n, part - inPart);
                cur.write(b, o, c); inPart += c; o += c; n -= c;
            }
        }
        /** A header is never cut in two: start a new part when it does not fit. */
        void header(byte[] h) throws IOException { reserve(h.length); write(h, 0, h.length); }
        void reserve(int n) throws IOException { if (inPart + n > part && inPart > 0) roll(); }
        List<File> finish() throws IOException {
            cur.close();
            File last = files.get(files.size() - 1);
            File zip = new File(dir, base + ".zip");
            if (!last.renameTo(zip)) throw new IOException("Umbenennen nicht möglich");
            files.set(files.size() - 1, zip);
            return files;
        }
    }
}
