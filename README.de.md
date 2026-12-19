<div align="center">

# 📁 Telefiles

**Deine Telegram-Kanäle als Ordner – ein Dateimanager mit unbegrenztem Speicher.**

Fotos, Videos, Musik, PDFs und Notizen liegen in deinem eigenen Telegram-Konto.
Telefiles macht daraus Ordner, Unterordner und eine Suche, wie du sie von deinem Computer kennst – im Browser, auf Android und auf dem Mac.

🇬🇧 [English](README.md) · [**Web-App öffnen**](https://telefiles.franknekko.workers.dev) · [**Android-App laden**](../../releases/latest) · [Funktionen](#funktionen) · [Selbst bauen](#selbst-bauen)

<br>

<img src="docs/web.de.png" alt="Telefiles im Browser: links die Ordnerliste, rechts ein zweiter Ordner in der Galerie-Ansicht" width="100%">

</div>

## Warum Telefiles?

- **Unbegrenzter Speicher.** Telegram speichert deine Dateien kostenlos und ohne Limit – Telefiles gibt ihnen Ordnung.
- **Überall dieselben Ordner.** Was du am Computer ablegst, ist sofort auf dem Handy da – und umgekehrt.
- **Nichts dazwischen.** Du meldest dich direkt bei Telegram an. Deine Dateien gehen nie über einen fremden Server.
- **Fühlt sich an wie ein Dateimanager**, nicht wie ein Chat: Ordner, Drag & Drop, Spalten, Galerie, Papierkorb.

<div align="center">
<img src="docs/android.de.png" alt="Telefiles auf dem Handy: Ordner, Kanäle-Feed und Chats mit Audio-Player" width="100%">
</div>

## Funktionen

### 📂 Dateien und Ordner
- Jeder eigene Telegram-Kanal ist ein **Ordner** – mit beliebig tiefen **Unterordnern**
- **Drag & Drop** überall: Dateien vom Computer hochladen, zwischen Ordnern verschieben, sogar in Chats
- **Zwei Ordner nebeneinander**, auf dem Handy als zwei Seiten zum Hin- und Herwechseln
- Ansichten **Liste, kompakt und Galerie**, sortierbare Spalten (Name, Datum, Größe, Art), Filter nach Dateityp
- **Sofortsuche** über alle Ordner – findet Dateien, Posts und Ordnernamen in Millisekunden
- Mehrfachauswahl mit ⌘/Strg und Shift, auf dem Handy durch langes Drücken
- Ordner **anheften** und **ausblenden**
- **Papierkorb**: Gelöschtes bleibt 30 Tage und lässt sich wiederherstellen

### ▶️ Ansehen und Abspielen
- **Videos streamen sofort** – kein Warten auf den Download, auch bei mehreren Gigabyte
- **Audio-Player** mit Wellenform, der weiterspielt, während du durch Ordner gehst
- Posts lesen sich wie eine **Zeitungsseite**: Text links, Bild oder Video rechts
- Vorschau mit der **Leertaste**, Vollbild per Doppelklick
- In **ZIP-Archive hineinschauen** und einzelne Dateien daraus laden

<div align="center">
<img src="docs/post.de.png" alt="Ein Post in der Leseansicht: Überschrift, Text links, Video rechts" width="100%">
</div>

### ✏️ Posts
- Posts **bearbeiten** – Formatierung bleibt erhalten
- Mehrere Einträge zu **einem Post zusammenfügen** oder einen Post wieder **in einzelne Dateien aufteilen**
- Notizen und Links als eigene Posts

### 💬 Kanäle und Chats
- Alle Kanäle, denen du folgst, als **ein Feed** – zuerst das Ungelesene
- **Chats** mit Nachrichten, Reaktionen und Stickern – und den Dateien eines Chats in derselben Ordneransicht
- Archivierte Chats getrennt im Menü
- Automatische **Übersetzung** von Posts in deine Sprache (Android)

### 🤝 Teilen und zusammenarbeiten
- Ordner mit anderen **teilen**
- **Wer ist da?** – sieh, wer gerade im geteilten Ordner ist (Android)
- **Direktübertragung** zwischen deinen Geräten, wie ein Torrent (Android, Mac)
- **Gemeinsam schreiben**: eine Textdatei live mit anderen bearbeiten (Android, Mac)

### 📱 Nur auf Android
- **Offline verfügbar**: ausgewählte Ordner bleiben fest auf dem Handy
- **Ordner synchronisieren**: ein Handy-Ordner wie „Download“ landet automatisch in Telegram
- **Große Dateien** über 2 GB: Videos verkleinern oder in ZIP-Teile aufteilen
- **Aus dem Web**: Links von YouTube, Instagram, TikTok und anderen Seiten als Datei speichern – auf Wunsch nur der Ton, wie ein Podcast
- **YouTube-Feed** ohne Konto und ohne Werbung
- **ZIP-Optimierer**: große Archive neu packen, damit man hineinschauen kann
- **Automatische Updates** direkt von GitHub

### 🔄 Überall gleich
Einstellungen, angeheftete und ausgeblendete Ordner und der Suchindex liegen in einem privaten Kanal in deinem Konto – so sind sie auf allen deinen Geräten gleich.

## Apps

| Ordner | App | Technik | Stand |
| --- | --- | --- | --- |
| [`web/`](web) | Web-App (läuft in jedem Browser, auch auf dem Handy) | Svelte 5, Vite, [mtcute](https://github.com/mtcute/mtcute), Cloudflare Worker | aktiv |
| [`android/`](android) | Android-App | Kotlin, Jetpack Compose, [TDLib](https://github.com/tdlib/td) | aktiv |
| [`mac/`](mac) | macOS-App | SwiftUI, TDLib | pausiert |

Web- und Android-App sprechen **Deutsch** und **Englisch**: Sie folgen der Sprache des Geräts, umstellen kannst du im Menü (Web) oder in den Einstellungen (Android). Die pausierte Mac-App ist nur auf Deutsch.

## Download

- **Web:** einfach öffnen – <https://telefiles.franknekko.workers.dev>
- **Android:** die neueste APK unter [**Releases**](../../releases/latest) laden und installieren. Danach meldet die App neue Versionen selbst.

## Datenschutz

- Die Anmeldung (Telefonnummer, Code, Passwort) geht **direkt vom Gerät zu Telegram**.
- Dateien und Nachrichten laufen **nur zwischen deinem Gerät und Telegram**.
- Die Web-App sendet eine **anonyme Nutzungsstatistik** und Fehlermeldungen – nie Dateien, Ordnernamen, Nachrichten, Kontakte, Nummer oder Name. Sie lässt sich im Menü ausschalten.

## Selbst bauen

Du brauchst eine eigene Telegram API-ID und einen API-Hash von <https://my.telegram.org>.

- **Web:** `VITE_API_ID=…` und `VITE_API_HASH=…` in `web/.env.local` eintragen, dann in `web/`: `npm install && npm run dev`
- **Android:** JDK 17, dann in `android/`: `./gradlew assembleRelease`. Die App fragt beim ersten Start nach API-ID und Hash.
- **Mac:** TDLib über Homebrew (`brew install tdlib`), dann in `mac/`: `./build.sh`

<sub>Die Bilder oben sind Mockups mit erfundenen Beispieldaten.</sub>
