import Foundation

/// Pinned folders and files stay at the top of their folder, in your order (shared with the phone through the settings channel).
@MainActor
final class Pins: ObservableObject {
    static let shared = Pins()
    @Published private(set) var list: [String] = UserDefaults.standard.stringArray(forKey: "telefiles.pinned") ?? []
    private func save() { UserDefaults.standard.set(list, forKey: "telefiles.pinned"); Listening.shared.pinsChanged(list) }
    /// The pins as the phone (or another Mac) saved them – no new upload.
    func apply(_ l: [String]) { list = l; UserDefaults.standard.set(l, forKey: "telefiles.pinned") }
    func isPinned(_ id: String) -> Bool { list.contains(id) }
    /// Place among the pinned (0 = top); not pinned: after all of them.
    func index(_ id: String) -> Int { list.firstIndex(of: id) ?? Int.max }
    func set(_ ids: [String], _ on: Bool) {
        if on { list += ids.filter { !list.contains($0) } } else { list.removeAll { ids.contains($0) } }
        save()
    }
    /// One place up (-1) or down (+1) among the pinned.
    func move(_ id: String, _ d: Int) {
        guard let i = list.firstIndex(of: id) else { return }
        let j = i + d
        guard j >= 0, j < list.count else { return }
        list.swapAt(i, j); save()
    }
}

/// Files that belong together: the same name except for one number ("slide_1.png" … "slide_6.png"), sent within half an hour of each other.
enum FileRuns {
    private static let numbered = try! NSRegularExpression(pattern: "^(.*?)(\\d+)(\\D*)$")
    private static func parts(_ name: String) -> (String, Int, String)? {
        let ns = name as NSString
        guard let m = numbered.firstMatch(in: name, range: NSRange(location: 0, length: ns.length)) else { return nil }
        return (ns.substring(with: m.range(at: 1)), Int(ns.substring(with: m.range(at: 2))) ?? 0, ns.substring(with: m.range(at: 3)))
    }
    /// Turns runs of 3 or more neighbouring file rows into one row whose children are the files.
    static func group(_ rows: [Row]) -> [Row] {
        var out: [Row] = []
        var i = 0
        while i < rows.count {
            guard let it = rows[i].item, it.kind == .file, let p = parts(it.fileName ?? rows[i].name) else { out.append(rows[i]); i += 1; continue }
            var j = i + 1; var nums: Set<Int> = [p.1]
            while j < rows.count, let jt = rows[j].item, jt.kind == .file, let q = parts(jt.fileName ?? rows[j].name),
                  q.0.lowercased() == p.0.lowercased(), q.2.lowercased() == p.2.lowercased(), !nums.contains(q.1),
                  abs(rows[j].date.timeIntervalSince(rows[j - 1].date)) <= 1800 { nums.insert(q.1); j += 1 }
            if j - i >= 3 {
                let kids = Array(rows[i..<j])
                let base = p.0.trimmingCharacters(in: CharacterSet(charactersIn: "_-. ")).replacingOccurrences(of: "_", with: " ")
                let title = (base.isEmpty ? p.2.trimmingCharacters(in: CharacterSet(charactersIn: ".")).uppercased() : base) + " \(nums.min()!) bis \(nums.max()!)"
                let ext = (p.2 as NSString).pathExtension.uppercased()
                var g = Row(id: "g" + kids[0].id, name: title, date: kids.map(\.date).max() ?? kids[0].date, size: kids.reduce(0) { $0 + max(0, $1.size) },
                            kind: "\(kids.count) Dateien" + (ext.isEmpty ? "" : " · \(ext)"), source: "", icon: kids[0].icon, symbol: "square.stack", folder: nil, item: nil)
                g.children = kids
                g.listenRank = kids.map(\.listenRank).min() ?? 2
                out.append(g)
                i = j
            } else { out.append(rows[i]); i += 1 }
        }
        return out
    }
}
