import AppKit
import SwiftUI

/// The profile picture of a folder in Telegram: the same paper folder as in Telefiles, in the folder's colour.
/// Set only where you may change the channel's info and where there is no picture of your own yet
/// (a picture set by hand is never replaced); hidden folders are left alone.
@MainActor
enum FolderPhoto {
    private static var running = false
    private static let key = "telefiles.folderPhotoDone"

    /// The folder as a square picture (640 px) on a light paper background, as PNG data.
    static func render(_ color: NSColor) -> Data? {
        let s = 640
        guard let rep = NSBitmapImageRep(bitmapDataPlanes: nil, pixelsWide: s, pixelsHigh: s, bitsPerSample: 8, samplesPerPixel: 4, hasAlpha: true, isPlanar: false, colorSpaceName: .deviceRGB, bytesPerRow: 0, bitsPerPixel: 0),
              let ctx = NSGraphicsContext(bitmapImageRep: rep) else { return nil }
        NSGraphicsContext.saveGraphicsState(); NSGraphicsContext.current = ctx
        defer { NSGraphicsContext.restoreGraphicsState() }
        let W = CGFloat(s), H = CGFloat(s)
        NSColor(red: 247 / 255, green: 244 / 255, blue: 236 / 255, alpha: 1).setFill(); NSRect(x: 0, y: 0, width: W, height: H).fill()
        // y runs downwards in the design: flip, and let the folder fill the middle of the picture
        let t = NSAffineTransform(); t.translateX(by: W * 0.1, yBy: H * 0.9); t.scaleX(by: 0.8, yBy: -0.8); t.concat()
        let c = color.usingColorSpace(.deviceRGB) ?? color
        func mix(_ a: NSColor, _ b: NSColor, _ f: CGFloat) -> NSColor { a.blended(withFraction: f, of: b) ?? a }
        let dark = mix(c, .black, 0.28), light = mix(c, .white, 0.22)
        let l = W * 0.06, r = W * 0.94, top = H * 0.2, bot = H * 0.82, fTop = top + H * 0.2, rr = W * 0.09
        let back = NSBezierPath()
        back.move(to: NSPoint(x: l, y: top + H * 0.08)); back.line(to: NSPoint(x: l, y: top + H * 0.02))
        back.curve(to: NSPoint(x: l + W * 0.07, y: top - H * 0.04), controlPoint1: NSPoint(x: l, y: top - H * 0.04), controlPoint2: NSPoint(x: l, y: top - H * 0.04))
        back.line(to: NSPoint(x: W * 0.4, y: top - H * 0.04)); back.line(to: NSPoint(x: W * 0.48, y: top + H * 0.06)); back.line(to: NSPoint(x: r - W * 0.07, y: top + H * 0.06))
        back.curve(to: NSPoint(x: r, y: top + H * 0.13), controlPoint1: NSPoint(x: r, y: top + H * 0.06), controlPoint2: NSPoint(x: r, y: top + H * 0.06))
        back.line(to: NSPoint(x: r, y: bot - rr))
        back.curve(to: NSPoint(x: r - rr, y: bot), controlPoint1: NSPoint(x: r, y: bot), controlPoint2: NSPoint(x: r, y: bot))
        back.line(to: NSPoint(x: l + rr, y: bot))
        back.curve(to: NSPoint(x: l, y: bot - rr), controlPoint1: NSPoint(x: l, y: bot), controlPoint2: NSPoint(x: l, y: bot))
        back.close()
        // soft shadow, then the back, then the front plate
        NSGraphicsContext.saveGraphicsState()
        let sh = NSShadow(); sh.shadowColor = NSColor(white: 0, alpha: 0.3); sh.shadowBlurRadius = W * 0.05; sh.shadowOffset = NSSize(width: 0, height: -H * 0.05); sh.set()
        dark.setFill(); back.fill()
        NSGraphicsContext.restoreGraphicsState()
        NSGradient(starting: mix(dark, .white, 0.05), ending: dark)?.draw(in: back, angle: -90)
        let plate = NSBezierPath(roundedRect: NSRect(x: l, y: fTop, width: r - l, height: bot - fTop), xRadius: rr, yRadius: rr)
        NSGradient(starting: light, ending: c)?.draw(in: plate, angle: -90)
        NSColor(white: 1, alpha: 0.35).setFill()
        NSBezierPath(roundedRect: NSRect(x: l + W * 0.03, y: fTop + H * 0.012, width: r - l - W * 0.06, height: H * 0.012), xRadius: H * 0.01, yRadius: H * 0.01).fill()
        return rep.representation(using: .png, properties: [:])
    }

    private static func canChangeInfo(_ g: JSON) -> Bool {
        guard let st = g.d("status") else { return false }
        return st.type == "chatMemberStatusCreator" || (st.type == "chatMemberStatusAdministrator" && st.d("rights")?["can_change_info"] as? Bool == true)
    }

    /// All folders (or just [only]): sets the picture where it is missing, or where Telefiles set it before and the colour has changed since.
    static func sync(only: Int64? = nil) {
        let lib = Library.shared
        guard !running, UserDefaults.standard.object(forKey: "telefiles.folderPhotos") as? Bool ?? true else { return }
        running = true
        Task {
            defer { running = false }
            var done = (UserDefaults.standard.dictionary(forKey: key) as? [String: String]) ?? [:]
            for f in lib.folders {
                if let only, f.id != only { continue }
                if f.isSaved || lib.trashChatId() == f.id || lib.isHidden(f.id) { continue }
                guard let chat = lib.chats[f.id], let sg = chat.d("type")?.i("supergroup_id"), sg != 0 else { continue }
                let col = NSColor(lib.folderColor(f.id)).usingColorSpace(.deviceRGB) ?? .gray
                let sig = String(format: "v1:%.3f,%.3f,%.3f", col.redComponent, col.greenComponent, col.blueComponent)
                let mine = done[String(f.id)] ?? ""
                if mine == sig { continue }
                if chat.d("photo") != nil && mine.isEmpty { continue }          // a picture of your own stays
                let g = await lib.client.call(["@type": "getSupergroup", "supergroup_id": sg])
                guard g.type != "error", canChangeInfo(g), let png = render(col) else { continue }
                let url = FileManager.default.temporaryDirectory.appendingPathComponent("folder-photo-\(f.id).png")
                guard (try? png.write(to: url)) != nil else { continue }
                let r = await lib.client.call(["@type": "setChatPhoto", "chat_id": f.id,
                    "photo": ["@type": "inputChatPhotoStatic", "photo": ["@type": "inputFileLocal", "path": url.path] as JSON] as JSON])
                try? FileManager.default.removeItem(at: url)
                if r.type == "error" {
                    AppLog.write("Ordner-Bild: „\(f.title)“ nicht gesetzt: \(r.s("message") ?? "")")
                    if (r.s("message") ?? "").contains("Too Many Requests") { return }          // Telegram says: stop for a while – the next start goes on
                }
                else { done[String(f.id)] = sig; UserDefaults.standard.set(done, forKey: key); AppLog.write("Ordner-Bild: „\(f.title)“ gesetzt") }
                try? await Task.sleep(nanoseconds: 30_000_000_000)        // Telegram limits how fast pictures may be changed: one every 30 s, in the background
            }
        }
    }
}
