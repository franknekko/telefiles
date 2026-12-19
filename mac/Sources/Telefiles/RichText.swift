import AppKit
import SwiftUI

/// Conversion between Telegram's formatted text (text + entities, offsets in UTF-16 units) and NSAttributedString.
enum RichText {
    static let spoilerKey = NSAttributedString.Key("telefiles.spoiler")
    static let quoteKey = NSAttributedString.Key("telefiles.quote")

    static var baseFont: NSFont { .systemFont(ofSize: 14) }
    static var monoFont: NSFont { .monospacedSystemFont(ofSize: 13, weight: .regular) }
    static var codeBackground: NSColor { NSColor.tertiaryLabelColor.withAlphaComponent(0.25) }
    static var spoilerBackground: NSColor { NSColor.secondaryLabelColor.withAlphaComponent(0.35) }

    static var quoteStyle: NSParagraphStyle {
        let p = NSMutableParagraphStyle()
        p.firstLineHeadIndent = 14
        p.headIndent = 14
        return p
    }

    // MARK: Telegram -> attributed

    static func attributed(from formatted: JSON?) -> NSMutableAttributedString {
        let text = formatted?.s("text") ?? ""
        let out = NSMutableAttributedString(string: text, attributes: [.font: baseFont, .foregroundColor: NSColor.labelColor])
        let ns = text as NSString
        for e in formatted?.a("entities") ?? [] {
            let range = NSRange(location: Int(e.i("offset")), length: Int(e.i("length")))
            guard range.location >= 0, range.length > 0, NSMaxRange(range) <= ns.length, let type = e.d("type") else { continue }
            switch type.type {
            case "textEntityTypeBold": addTrait(.boldFontMask, to: out, range)
            case "textEntityTypeItalic": addTrait(.italicFontMask, to: out, range)
            case "textEntityTypeUnderline": out.addAttribute(.underlineStyle, value: NSUnderlineStyle.single.rawValue, range: range)
            case "textEntityTypeStrikethrough": out.addAttribute(.strikethroughStyle, value: NSUnderlineStyle.single.rawValue, range: range)
            case "textEntityTypeCode", "textEntityTypePre", "textEntityTypePreCode":
                out.addAttributes([.font: monoFont, .backgroundColor: codeBackground], range: range)
            case "textEntityTypeSpoiler":
                out.addAttributes([spoilerKey: true, .backgroundColor: spoilerBackground], range: range)
            case "textEntityTypeTextUrl":
                if let s = type.s("url"), let url = URL(string: s) {
                    out.addAttributes([.link: url, .foregroundColor: NSColor.linkColor], range: range)
                }
            case "textEntityTypeUrl":
                var s = ns.substring(with: range)
                if !s.contains("://") { s = "https://" + s }
                if let url = URL(string: s) { out.addAttributes([.link: url, .foregroundColor: NSColor.linkColor], range: range) }
            case "textEntityTypeBlockQuote", "textEntityTypeExpandableBlockQuote":
                out.addAttributes([quoteKey: true, .paragraphStyle: quoteStyle], range: range)
            default: break
            }
        }
        return out
    }

    private static func addTrait(_ mask: NSFontTraitMask, to s: NSMutableAttributedString, _ range: NSRange) {
        s.enumerateAttribute(.font, in: range) { v, r, _ in
            let f = (v as? NSFont) ?? baseFont
            s.addAttribute(.font, value: NSFontManager.shared.convert(f, toHaveTrait: mask), range: r)
        }
    }

    // MARK: attributed -> Telegram

    private struct Span { var type: String; var url: String?; var start: Int; var end: Int }

    static func formatted(from attr: NSAttributedString) -> JSON {
        var spans: [Span] = []
        attr.enumerateAttributes(in: NSRange(location: 0, length: attr.length)) { a, r, _ in
            let traits = (a[.font] as? NSFont)?.fontDescriptor.symbolicTraits ?? []
            func add(_ t: String, _ url: String? = nil) { spans.append(Span(type: t, url: url, start: r.location, end: NSMaxRange(r))) }
            if traits.contains(.monoSpace) { add("textEntityTypeCode") }
            else {
                if traits.contains(.bold) { add("textEntityTypeBold") }
                if traits.contains(.italic) { add("textEntityTypeItalic") }
            }
            if let u = a[.underlineStyle] as? Int, u != 0 { add("textEntityTypeUnderline") }
            if let u = a[.strikethroughStyle] as? Int, u != 0 { add("textEntityTypeStrikethrough") }
            if a[spoilerKey] != nil { add("textEntityTypeSpoiler") }
            if let l = a[.link] {
                let s = (l as? URL)?.absoluteString ?? (l as? String)
                if let s { add("textEntityTypeTextUrl", s) }
            }
            if a[quoteKey] != nil { add("textEntityTypeBlockQuote") }
        }
        // Join neighbouring runs of the same kind into one entity.
        spans.sort { ($0.type, $0.url ?? "", $0.start) < ($1.type, $1.url ?? "", $1.start) }
        var merged: [Span] = []
        for s in spans {
            if var last = merged.last, last.type == s.type, last.url == s.url, last.end >= s.start {
                last.end = max(last.end, s.end)
                merged[merged.count - 1] = last
            } else { merged.append(s) }
        }
        let entities: [JSON] = merged.sorted { $0.start < $1.start }.map { s in
            var type: JSON = ["@type": s.type]
            if let u = s.url { type["url"] = u }
            return ["@type": "textEntity", "offset": s.start, "length": s.end - s.start, "type": type]
        }
        return ["@type": "formattedText", "text": attr.string, "entities": entities]
    }

    // MARK: display

    /// Formatted text as a SwiftUI Text (read-only display).
    /// Paragraphs of a post for reading: a line break gives a small gap, an empty line a bigger one.
    static func paragraphs(from formatted: JSON?) -> [(text: Text, afterBlank: Bool)] {
        let ns = attributed(from: formatted)
        // links that were only typed into the text (no entity from Telegram) can be clicked as well
        if let det = try? NSDataDetector(types: NSTextCheckingResult.CheckingType.link.rawValue) {
            for m in det.matches(in: ns.string, range: NSRange(location: 0, length: ns.length)) {
                guard let url = m.url, ["http", "https"].contains(url.scheme?.lowercased() ?? ""), ns.attribute(.link, at: m.range.location, effectiveRange: nil) == nil else { continue }
                ns.addAttributes([.link: url, .foregroundColor: NSColor.linkColor], range: m.range)
            }
        }
        let str = ns.string as NSString
        var out: [(Text, Bool)] = []
        var blank = false
        var pos = 0
        while pos <= str.length {
            var lineEnd = str.range(of: "\n", range: NSRange(location: pos, length: str.length - pos)).location
            if lineEnd == NSNotFound { lineEnd = str.length }
            let range = NSRange(location: pos, length: lineEnd - pos)
            if range.length == 0 || str.substring(with: range).trimmingCharacters(in: .whitespaces).isEmpty { blank = true }
            else {
                let part = ns.attributedSubstring(from: range)
                let t = (try? AttributedString(part, including: \.appKit)).map { Text($0) } ?? Text(part.string)
                out.append((t, blank && !out.isEmpty)); blank = false
            }
            pos = lineEnd + 1
        }
        return out
    }

    /// Little extra space after a line break in the editor (an empty line stays clearly bigger).
    static let editorParagraphStyle: NSParagraphStyle = {
        let ps = NSMutableParagraphStyle(); ps.paragraphSpacing = 5; return ps
    }()
    static func withParagraphSpacing(_ a: NSAttributedString) -> NSAttributedString {
        let m = NSMutableAttributedString(attributedString: a)
        var pos = 0
        let str = m.string as NSString
        while pos < str.length {
            let r = str.paragraphRange(for: NSRange(location: pos, length: 0))
            if m.attribute(.paragraphStyle, at: r.location, effectiveRange: nil) == nil { m.addAttribute(.paragraphStyle, value: editorParagraphStyle, range: r) }
            pos = NSMaxRange(r)
        }
        return m
    }

    static func text(from formatted: JSON?) -> Text {
        let ns = attributed(from: formatted)
        if let a = try? AttributedString(ns, including: \.appKit) { return Text(a) }
        return Text(ns.string)
    }
}

// MARK: - Editor

/// Gives the toolbar access to the text view and applies Telegram-style formatting to the selection.
final class RichTextController: ObservableObject {
    weak var textView: NSTextView?
    @Published var characterCount = 0

    func formatted() -> JSON { RichText.formatted(from: textView?.attributedString() ?? NSAttributedString()) }

    /// The selected text (or everything when nothing is selected) as Telegram formatted text, plus its range.
    func aiSource() -> (JSON, NSRange)? {
        guard let tv = textView else { return nil }
        let all = NSRange(location: 0, length: tv.attributedString().length)
        let sel = tv.selectedRange().length > 0 ? tv.selectedRange() : all
        guard sel.length > 0 else { return nil }
        return (RichText.formatted(from: tv.attributedString().attributedSubstring(from: sel)), sel)
    }

    /// Replaces `range` with a formatted-text result from Telegram.
    func replace(_ range: NSRange, with formatted: JSON) {
        guard let tv = textView, let st = tv.textStorage, NSMaxRange(range) <= st.length,
              tv.shouldChangeText(in: range, replacementString: nil) else { return }
        st.replaceCharacters(in: range, with: RichText.attributed(from: formatted))
        tv.didChangeText()
    }

    func toggleBold() { toggleTrait(.boldFontMask, .bold) }
    func toggleItalic() { toggleTrait(.italicFontMask, .italic) }
    func toggleUnderline() { toggleAttribute(.underlineStyle, value: NSUnderlineStyle.single.rawValue) }
    func toggleStrikethrough() { toggleAttribute(.strikethroughStyle, value: NSUnderlineStyle.single.rawValue) }
    func toggleSpoiler() { toggleAttribute(RichText.spoilerKey, value: true, extra: [.backgroundColor: RichText.spoilerBackground]) }
    func toggleQuote() { toggleAttribute(RichText.quoteKey, value: true, extra: [.paragraphStyle: RichText.quoteStyle], paragraphs: true) }

    func toggleCode() {
        guard let tv = textView else { return }
        let sel = tv.selectedRange()
        let isMono: (NSFont?) -> Bool = { $0?.fontDescriptor.symbolicTraits.contains(.monoSpace) ?? false }
        if sel.length == 0 {
            var t = tv.typingAttributes
            if isMono(t[.font] as? NSFont) { t[.font] = RichText.baseFont; t[.backgroundColor] = nil }
            else { t[.font] = RichText.monoFont; t[.backgroundColor] = RichText.codeBackground }
            tv.typingAttributes = t
            return
        }
        let on = !isMono(tv.textStorage?.attribute(.font, at: sel.location, effectiveRange: nil) as? NSFont)
        guard tv.shouldChangeText(in: sel, replacementString: nil), let st = tv.textStorage else { return }
        if on { st.addAttributes([.font: RichText.monoFont, .backgroundColor: RichText.codeBackground], range: sel) }
        else { st.addAttribute(.font, value: RichText.baseFont, range: sel); st.removeAttribute(.backgroundColor, range: sel) }
        tv.didChangeText()
    }

    /// `url` nil or empty removes the link from the selection.
    func setLink(_ url: String?) {
        guard let tv = textView, tv.selectedRange().length > 0, let st = tv.textStorage else { return }
        let sel = tv.selectedRange()
        guard tv.shouldChangeText(in: sel, replacementString: nil) else { return }
        var s = (url ?? "").trimmingCharacters(in: .whitespaces)
        if !s.isEmpty && !s.contains("://") && !s.hasPrefix("tg:") { s = "https://" + s }
        if s.isEmpty || URL(string: s) == nil {
            st.removeAttribute(.link, range: sel)
            st.addAttribute(.foregroundColor, value: NSColor.labelColor, range: sel)
        } else {
            st.addAttributes([.link: URL(string: s)!, .foregroundColor: NSColor.linkColor], range: sel)
        }
        tv.didChangeText()
    }

    private func toggleTrait(_ mask: NSFontTraitMask, _ symbolic: NSFontDescriptor.SymbolicTraits) {
        guard let tv = textView else { return }
        let fm = NSFontManager.shared
        let sel = tv.selectedRange()
        if sel.length == 0 {
            var t = tv.typingAttributes
            let f = (t[.font] as? NSFont) ?? RichText.baseFont
            t[.font] = f.fontDescriptor.symbolicTraits.contains(symbolic) ? fm.convert(f, toNotHaveTrait: mask) : fm.convert(f, toHaveTrait: mask)
            tv.typingAttributes = t
            return
        }
        guard let st = tv.textStorage else { return }
        let first = st.attribute(.font, at: sel.location, effectiveRange: nil) as? NSFont ?? RichText.baseFont
        let remove = first.fontDescriptor.symbolicTraits.contains(symbolic)
        guard tv.shouldChangeText(in: sel, replacementString: nil) else { return }
        st.enumerateAttribute(.font, in: sel) { v, r, _ in
            let f = (v as? NSFont) ?? RichText.baseFont
            st.addAttribute(.font, value: remove ? fm.convert(f, toNotHaveTrait: mask) : fm.convert(f, toHaveTrait: mask), range: r)
        }
        tv.didChangeText()
    }

    private func toggleAttribute(_ key: NSAttributedString.Key, value: Any, extra: [NSAttributedString.Key: Any] = [:], paragraphs: Bool = false) {
        guard let tv = textView else { return }
        var sel = tv.selectedRange()
        if paragraphs { sel = (tv.string as NSString).paragraphRange(for: sel) }
        if sel.length == 0 {
            var t = tv.typingAttributes
            if t[key] != nil { t[key] = nil; for k in extra.keys { t[k] = nil } }
            else { t[key] = value; for (k, v) in extra { t[k] = v } }
            tv.typingAttributes = t
            return
        }
        guard let st = tv.textStorage else { return }
        let on = st.attribute(key, at: sel.location, effectiveRange: nil) == nil
        guard tv.shouldChangeText(in: sel, replacementString: nil) else { return }
        if on { st.addAttribute(key, value: value, range: sel); st.addAttributes(extra, range: sel) }
        else { st.removeAttribute(key, range: sel); for k in extra.keys { st.removeAttribute(k, range: sel) } }
        tv.didChangeText()
    }
}

struct RichTextEditor: NSViewRepresentable {
    let initial: NSAttributedString
    let controller: RichTextController

    func makeCoordinator() -> Coordinator { Coordinator(controller: controller) }

    func makeNSView(context: Context) -> NSScrollView {
        let scroll = NSTextView.scrollableTextView()
        let tv = scroll.documentView as! NSTextView
        tv.isRichText = true
        tv.allowsUndo = true
        tv.usesFontPanel = false
        tv.importsGraphics = false
        tv.isAutomaticLinkDetectionEnabled = false
        tv.isAutomaticQuoteSubstitutionEnabled = false
        tv.isAutomaticDashSubstitutionEnabled = false
        tv.textContainerInset = NSSize(width: 6, height: 8)
        tv.delegate = context.coordinator
        tv.textStorage?.setAttributedString(RichText.withParagraphSpacing(initial))
        tv.defaultParagraphStyle = RichText.editorParagraphStyle
        tv.typingAttributes = [.font: RichText.baseFont, .foregroundColor: NSColor.labelColor, .paragraphStyle: RichText.editorParagraphStyle]
        controller.textView = tv
        controller.characterCount = tv.string.unicodeScalars.count
        return scroll
    }

    func updateNSView(_ nsView: NSScrollView, context: Context) {}

    final class Coordinator: NSObject, NSTextViewDelegate {
        let controller: RichTextController
        init(controller: RichTextController) { self.controller = controller }

        func textDidChange(_ notification: Notification) {
            guard let tv = notification.object as? NSTextView else { return }
            controller.characterCount = tv.string.unicodeScalars.count
        }

        // Clicking a link while editing must not open the browser.
        func textView(_ textView: NSTextView, clickedOnLink link: Any, at charIndex: Int) -> Bool { true }
    }
}
