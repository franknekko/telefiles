import SwiftUI

struct ContentView: View {
    @ObservedObject var auth: AuthModel

    var body: some View {
        Group {
            switch auth.stage {
            case .needsCredentials: CredentialsView(auth: auth)
            case .starting:
                VStack(spacing: 12) {
                    ProgressView("Verbinde mit Telegram…")
                    if let e = auth.error {
                        Text(e).foregroundStyle(.red).multilineTextAlignment(.center)
                        Button("Zugangsdaten neu eingeben") { auth.resetCredentials() }
                    }
                }.padding()
            case .phone: SingleFieldView(auth: auth, title: "Anmelden", hint: "Telefonnummer mit Vorwahl, z. B. +491701234567",
                                         field: "Telefonnummer", secure: false, action: auth.submitPhone)
            case .code: SingleFieldView(auth: auth, title: "Code eingeben", hint: "Telegram hat dir einen Code in der Telegram-App geschickt.",
                                        field: "Code", secure: false, action: auth.submitCode)
            case .password: SingleFieldView(auth: auth, title: "Zwei-Faktor-Passwort", hint: "Dein Telegram-Cloud-Passwort.",
                                            field: "Passwort", secure: true, action: auth.submitPassword)
            case .unsupported(let msg): Text(msg).multilineTextAlignment(.center).padding()
            case .ready: MainView()
            }
        }
        .frame(minWidth: 520, minHeight: 380)
    }
}

struct CredentialsView: View {
    @ObservedObject var auth: AuthModel
    @State private var apiId = ""
    @State private var apiHash = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text("Telegram-Zugang einrichten").font(.title2.bold())
            Text("Hole dir auf my.telegram.org → „API development tools“ eine api_id und einen api_hash. Sie werden nur in deinem macOS-Schlüsselbund gespeichert.")
                .foregroundStyle(.secondary)
            Link("my.telegram.org öffnen", destination: URL(string: "https://my.telegram.org")!)
            TextField("api_id", text: $apiId).textFieldStyle(.roundedBorder)
            SecureField("api_hash", text: $apiHash).textFieldStyle(.roundedBorder)
            if let e = auth.error { Text(e).foregroundStyle(.red) }
            Button("Speichern und weiter") { auth.saveCredentials(apiId: apiId, apiHash: apiHash) }
                .keyboardShortcut(.defaultAction)
                .disabled(apiId.isEmpty || apiHash.isEmpty)
        }
        .padding(32).frame(maxWidth: 460)
    }
}

struct SingleFieldView: View {
    @ObservedObject var auth: AuthModel
    let title: String, hint: String, field: String, secure: Bool
    let action: (String) -> Void
    @State private var value = ""

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            Text(title).font(.title2.bold())
            Text(hint).foregroundStyle(.secondary)
            Group {
                if secure { SecureField(field, text: $value) } else { TextField(field, text: $value) }
            }
            .textFieldStyle(.roundedBorder)
            .onSubmit { if !value.isEmpty { action(value) } }
            if let e = auth.error { Text(e).foregroundStyle(.red) }
            HStack {
                Button("Weiter") { action(value) }
                    .keyboardShortcut(.defaultAction)
                    .disabled(value.isEmpty || auth.busy)
                if auth.busy { ProgressView().controlSize(.small) }
            }
        }
        .padding(32).frame(maxWidth: 460)
    }
}
