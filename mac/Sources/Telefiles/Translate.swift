import SwiftUI
import NaturalLanguage

/// Automatic translation like in Telegram (the same as on the phone): posts in the languages you chose ("aus") are shown in your
/// language ("in"); everything else stays as it is. The language of a post is recognised on this Mac, the translation comes from
/// Telegram and is kept here.
@MainActor
final class Translate: ObservableObject {
    static let shared = Translate()
    static let languages: [(String, String)] = [("ru", "Russisch"), ("uk", "Ukrainisch"), ("en", "Englisch"), ("de", "Deutsch"), ("pl", "Polnisch")]
    private static let fromNames = ["ru": "dem Russischen", "uk": "dem Ukrainischen", "en": "dem Englischen", "de": "dem Deutschen", "pl": "dem Polnischen"]
    static func name(_ c: String) -> String { languages.first { $0.0 == c }?.1 ?? c }
    static func fromName(_ c: String) -> String { fromNames[c] ?? c }

    @Published var from: Set<String> = {
        if let a = UserDefaults.standard.array(forKey: "telefiles.translateFrom") as? [String] { return Set(a) }
        return (UserDefaults.standard.string(forKey: "telefiles.translateRuTo") ?? "").isEmpty ? [] : ["ru"]
    }() { didSet { UserDefaults.standard.set(Array(from), forKey: "telefiles.translateFrom") } }
    @Published var target: String = UserDefaults.standard.string(forKey: "telefiles.translateTo") ?? {
        let old = UserDefaults.standard.string(forKey: "telefiles.translateRuTo") ?? ""; return old.isEmpty ? "uk" : old }() {
        didSet { UserDefaults.standard.set(target, forKey: "telefiles.translateTo"); from.remove(target) }
    }
    var on: Bool { !from.isEmpty }
    var summary: String { on ? from.sorted().map { Self.name($0) }.joined(separator: ", ") + " → " + Self.name(target) : "aus" }
    private var cache: [String: String] = (UserDefaults.standard.dictionary(forKey: "telefiles.translations") as? [String: String]) ?? [:]

    /// The language of a text among the ones offered, or nil when it is not clear.
    nonisolated static func detect(_ t: String) -> String? {
        guard t.count >= 12 else { return nil }
        let r = NLLanguageRecognizer()
        r.languageConstraints = [.russian, .ukrainian, .english, .german, .polish]
        r.processString(t)
        let hyp = r.languageHypotheses(withMaximum: 5)
        guard let (lang, p) = hyp.max(by: { $0.value < $1.value }) else { return nil }
        if p > 0.6 { return lang.rawValue }
        // Russian and Ukrainian look alike (and emoji, names and links disturb the guess): then the letters decide
        let ru = hyp[.russian] ?? 0, uk = hyp[.ukrainian] ?? 0
        if ru + uk > 0.6 {
            let ukLetters = t.filter { "іїєґІЇЄҐ".contains($0) }.count, ruLetters = t.filter { "ыэъёЫЭЪЁ".contains($0) }.count
            if ukLetters != ruLetters { return ukLetters > ruLetters ? "uk" : "ru" }
            return ru >= uk ? "ru" : "uk"
        }
        return nil
    }
    private func textMessage(_ item: Item) -> JSON? {
        item.messages.first { m in let c = m.d("content"); return !((c?.d("text")?.s("text") ?? c?.d("caption")?.s("text")) ?? "").trimmingCharacters(in: .whitespaces).isEmpty }
    }
    func cached(_ item: Item) -> String? {
        guard on, let l = Self.detect(item.text), from.contains(l), l != target, let m = textMessage(item) else { return nil }
        return cache["\(target)|\(item.chatId):\(m.i("id"))"]
    }
    /// The post in your language when it is in one of the chosen languages; otherwise nil.
    func of(_ item: Item, text: String) async -> String? {
        let to = target
        guard on, let lang = Self.detect(text), from.contains(lang), lang != to, let m = textMessage(item) else { return nil }
        let k = "\(to)|\(item.chatId):\(m.i("id"))"
        if let c = cache[k] { return c }
        let lib = Library.shared
        var r = await lib.client.call(["@type": "translateMessageText", "chat_id": item.chatId, "message_id": m.i("id"), "to_language_code": to])
        if r.type == "error" { r = await lib.client.call(["@type": "translateText", "text": ["@type": "formattedText", "text": text, "entities": [Any]()] as JSON, "to_language_code": to]) }
        guard r.type == "formattedText", let out = r.s("text"), !out.isEmpty else {
            AppLog.write("Übersetzen \(lang) → \(to) fehlgeschlagen: \(r.s("message") ?? r.type)")
            return nil
        }
        cache[k] = out
        if cache.count > 3000 { cache = Dictionary(uniqueKeysWithValues: cache.prefix(2000).map { ($0.key, $0.value) }) }
        UserDefaults.standard.set(cache, forKey: "telefiles.translations")
        return out
    }
}

/// The choice in the settings: which languages are translated, and into which one.
struct TranslatePicker: View {
    @ObservedObject var tr = Translate.shared
    var body: some View {
        LabeledContent("Übersetzen aus") {
            VStack(alignment: .leading, spacing: 4) {
                ForEach(Translate.languages.filter { $0.0 != tr.target }, id: \.0) { l in
                    Toggle(l.1, isOn: Binding(get: { tr.from.contains(l.0) }, set: { if $0 { tr.from.insert(l.0) } else { tr.from.remove(l.0) } }))
                }
            }
        }
        Picker("Übersetzen in", selection: $tr.target) { ForEach(Translate.languages, id: \.0) { Text($0.1).tag($0.0) } }
    }
}

/// The same choice as a menu (in Kanäle).
struct TranslateMenu: View {
    @ObservedObject var tr = Translate.shared
    var body: some View {
        Menu("Übersetzen: " + tr.summary) {
            Section("Übersetzen aus") {
                ForEach(Translate.languages.filter { $0.0 != tr.target }, id: \.0) { l in
                    Toggle(l.1, isOn: Binding(get: { tr.from.contains(l.0) }, set: { if $0 { tr.from.insert(l.0) } else { tr.from.remove(l.0) } }))
                }
            }
            Section("Übersetzen in") {
                Picker("Übersetzen in", selection: $tr.target) { ForEach(Translate.languages, id: \.0) { Text($0.1).tag($0.0) } }.pickerStyle(.inline).labelsHidden()
            }
        }
    }
}
