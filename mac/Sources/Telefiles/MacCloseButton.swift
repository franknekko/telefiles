import SwiftUI

/// The red close dot like a Mac window's (top left); Esc does the same.
struct MacCloseButton: View {
    var escapeToo = true
    let action: () -> Void
    @State private var hover = false

    var body: some View {
        let b = Button(action: action) {
            ZStack {
                Circle().fill(Color(red: 1.0, green: 0.37, blue: 0.34))
                Circle().strokeBorder(Color.black.opacity(0.18), lineWidth: 0.5)
                Image(systemName: "xmark").font(.system(size: 6.5, weight: .heavy)).foregroundStyle(Color.black.opacity(hover ? 0.65 : 0.4))
            }
            .frame(width: 13, height: 13)
            .contentShape(Circle())
        }
        .buttonStyle(.plain)
        .focusEffectDisabled()
        .onHover { hover = $0 }
        .help("Schließen")
        if escapeToo { b.keyboardShortcut(.cancelAction) } else { b }
    }
}
