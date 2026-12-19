import Foundation

/// Voice messages: Telegram wants Opus in an OGG file. The Mac records Opus into a CAF file; this puts the same packets into OGG pages.
enum OpusOgg {
    /// Returns the OGG data and the length in seconds, or nil when the CAF is not Opus.
    static func fromCAF(_ url: URL) -> (data: Data, seconds: Int)? {
        guard let d = try? Data(contentsOf: url), d.count > 8, String(data: d.prefix(4), encoding: .ascii) == "caff" else { return nil }
        func be32(_ o: Int) -> Int { Int(d[o]) << 24 | Int(d[o + 1]) << 16 | Int(d[o + 2]) << 8 | Int(d[o + 3]) }
        func be64(_ o: Int) -> Int { be32(o) << 32 | be32(o + 4) }
        var pos = 8
        var framesPerPacket = 960, channels = 1
        var sizes: [Int] = [], priming = 0, validFrames = 0
        var dataStart = -1, dataLen = 0
        while pos + 12 <= d.count {
            let type = String(data: d.subdata(in: pos..<pos + 4), encoding: .ascii) ?? ""
            var len = be64(pos + 4); let body = pos + 12
            if len < 0 || body + len > d.count { len = d.count - body }
            switch type {
            case "desc":
                if String(data: d.subdata(in: body + 8..<body + 12), encoding: .ascii) != "opus" { return nil }
                framesPerPacket = be32(body + 20) > 0 ? be32(body + 20) : 960
                channels = max(1, be32(body + 24))
            case "pakt":
                let nPackets = be64(body); validFrames = be64(body + 8); priming = be32(body + 16)
                var o = body + 24
                // every packet size is a variable-length number (7 bits per byte, high bit = more follow)
                while sizes.count < nPackets && o < body + len {
                    var v = 0
                    while o < body + len { let b = Int(d[o]); o += 1; v = v << 7 | (b & 0x7f); if b & 0x80 == 0 { break } }
                    sizes.append(v)
                }
            case "data": dataStart = body + 4; dataLen = len - 4        // (4 bytes edit count first)
            default: break
            }
            pos = body + len
        }
        guard dataStart >= 0, !sizes.isEmpty else { return nil }

        var out = Data()
        let serial: UInt32 = 0x7e1e0001
        var seq: UInt32 = 0
        func page(_ packets: [Data], granule: UInt64, flags: UInt8) {
            // lacing: each packet as 255-segments ending in a smaller one
            var lacing: [UInt8] = []
            for p in packets { var n = p.count; while n >= 255 { lacing.append(255); n -= 255 }; lacing.append(UInt8(n)) }
            var h = Data("OggS".utf8)
            h.append(0); h.append(flags)
            var g = granule; for _ in 0..<8 { h.append(UInt8(g & 0xff)); g >>= 8 }
            var s = serial; for _ in 0..<4 { h.append(UInt8(s & 0xff)); s >>= 8 }
            var q = seq; for _ in 0..<4 { h.append(UInt8(q & 0xff)); q >>= 8 }
            h.append(contentsOf: [0, 0, 0, 0])                  // checksum, filled in below
            h.append(UInt8(lacing.count)); h.append(contentsOf: lacing)
            for p in packets { h.append(p) }
            let crc = crc32ogg(h)
            h.replaceSubrange(22..<26, with: [UInt8(crc & 0xff), UInt8(crc >> 8 & 0xff), UInt8(crc >> 16 & 0xff), UInt8(crc >> 24 & 0xff)])
            out.append(h); seq += 1
        }
        var head = Data("OpusHead".utf8)
        head.append(1); head.append(UInt8(channels))
        head.append(contentsOf: [UInt8(priming & 0xff), UInt8(priming >> 8 & 0xff)])
        head.append(contentsOf: [0x80, 0xBB, 0, 0])             // 48000 Hz input rate
        head.append(contentsOf: [0, 0, 0])                      // gain, mapping family
        var tags = Data("OpusTags".utf8)
        let vendor = Data("Telefiles".utf8)
        tags.append(contentsOf: [UInt8(vendor.count), 0, 0, 0]); tags.append(vendor); tags.append(contentsOf: [0, 0, 0, 0])
        page([head], granule: 0, flags: 0x02)
        page([tags], granule: 0, flags: 0)

        var packets: [Data] = []; var o = dataStart
        for sz in sizes { guard o + sz <= dataStart + dataLen + 4, o + sz <= d.count else { break }; packets.append(d.subdata(in: o..<o + sz)); o += sz }
        guard !packets.isEmpty else { return nil }
        // up to 50 packets (1 s) per page; the granule position counts samples at 48 kHz, including the start-up samples
        var i = 0; var gran: UInt64 = UInt64(priming)
        while i < packets.count {
            let chunk = Array(packets[i..<min(i + 50, packets.count)])
            gran += UInt64(chunk.count * framesPerPacket)
            let last = i + chunk.count >= packets.count
            page(chunk, granule: last ? UInt64(priming + (validFrames > 0 ? validFrames : packets.count * framesPerPacket)) : gran, flags: last ? 0x04 : 0)
            i += chunk.count
        }
        let secs = Int((Double(validFrames > 0 ? validFrames : packets.count * framesPerPacket) / 48000).rounded())
        return (out, secs)
    }

    private static let crcTable: [UInt32] = (0..<256).map { i -> UInt32 in
        var r = UInt32(i) << 24
        for _ in 0..<8 { r = (r & 0x80000000) != 0 ? (r << 1) ^ 0x04c11db7 : r << 1 }
        return r
    }
    private static func crc32ogg(_ data: Data) -> UInt32 {
        var c: UInt32 = 0
        for b in data { c = (c << 8) ^ crcTable[Int((c >> 24) ^ UInt32(b)) & 0xff] }
        return c
    }
}
