<div align="center">

# 📁 Telefiles

**Your Telegram channels as folders – a file manager with unlimited storage.**

Photos, videos, music, PDFs and notes live in your own Telegram account.
Telefiles turns them into folders, subfolders and a search, just like on your computer – in the browser, on Android and on the Mac.

[**Open the web app**](https://telefiles.franknekko.workers.dev) · [**Get the Android app**](../../releases/latest) · [Features](#features) · [Build it yourself](#build-it-yourself) · 🇩🇪 [Deutsch](README.de.md)

<br>

<img src="docs/web.png" alt="Telefiles in the browser: the folder list on the left, a second folder in gallery view on the right" width="100%">

</div>

## Why Telefiles?

- **Unlimited storage.** Telegram stores your files for free with no limit – Telefiles brings order to them.
- **The same folders everywhere.** What you put away on your computer is on your phone right away – and the other way round.
- **Nothing in between.** You sign in directly with Telegram. Your files never pass through anyone else's server.
- **Feels like a file manager**, not like a chat: folders, drag & drop, columns, gallery, trash.

<div align="center">
<img src="docs/android.png" alt="Telefiles on the phone: folders, the channels feed and chats with the audio player" width="100%">
</div>

## Features

### 📂 Files and folders
- Each of your own Telegram channels is a **folder** – with **subfolders** as deep as you like
- **Drag & drop** everywhere: upload from your computer, move between folders, even into chats
- **Two folders side by side**; on the phone, two pages to switch between
- **List, compact and gallery** views, sortable columns (name, date, size, kind), filters by file type
- **Instant search** across all folders – finds files, posts and folder names in milliseconds
- Multi-select with ⌘/Ctrl and Shift; on the phone, by long-pressing
- **Pin** and **hide** folders
- **Trash**: deleted items stay for 30 days and can be restored

### ▶️ View and play
- **Videos stream instantly** – no waiting for the download, even with several gigabytes
- **Audio player** with waveform that keeps playing while you browse folders
- Posts read like a **newspaper page**: text on the left, picture or video on the right
- Quick look with the **space bar**, full screen with a double click
- **Look inside ZIP archives** and download single files from them

<div align="center">
<img src="docs/post.png" alt="A post in reading view: headline, text on the left, video on the right" width="100%">
</div>

### ✏️ Posts
- **Edit** posts – formatting is kept
- **Merge** several entries into one post, or **split** a post into single files again
- Notes and links as posts of their own

### 💬 Channels and chats
- All channels you follow as **one feed** – unread first
- **Chats** with messages, reactions and stickers – and a chat's files in the same folder view
- Archived chats kept separately in the menu
- Automatic **translation** of posts into your language (Android)

### 🤝 Share and work together
- **Share** folders with others
- **Who's here?** – see who is in a shared folder right now (Android)
- **Direct transfer** between your devices, like a torrent (Android, Mac)
- **Write together**: edit a text file live with others (Android, Mac)

### 📱 Android only
- **Available offline**: chosen folders stay on the phone for good
- **Sync folders**: a phone folder such as "Download" goes to Telegram automatically
- **Big files** over 2 GB: make videos smaller or split them into ZIP parts
- **From the web**: save links from YouTube, Instagram, TikTok and other sites as files – just the sound if you like, as a podcast
- **YouTube feed** without an account and without ads
- **ZIP optimizer**: repack big archives so you can look inside
- **Automatic updates** straight from GitHub

### 🔄 The same everywhere
Settings, pinned and hidden folders and the search index live in a private channel in your account – so they are the same on all your devices.

## Apps

| Folder | App | Built with | State |
| --- | --- | --- | --- |
| [`web/`](web) | Web app (any browser, phones too) | Svelte 5, Vite, [mtcute](https://github.com/mtcute/mtcute), Cloudflare Worker | active |
| [`android/`](android) | Android app | Kotlin, Jetpack Compose, [TDLib](https://github.com/tdlib/td) | active |
| [`mac/`](mac) | macOS app | SwiftUI, TDLib | paused |

The web and Android apps speak **English** and **German**: they follow your device language, and you can switch in the menu (web) or the settings (Android). The paused Mac app is German only.

## Download

- **Web:** just open <https://telefiles.franknekko.workers.dev>
- **Android:** get the newest APK from [**Releases**](../../releases/latest) and install it. After that, the app tells you about new versions itself.

## Privacy

- Signing in (phone number, code, password) goes **straight from your device to Telegram**.
- Files and messages travel **only between your device and Telegram**.
- The web app sends **anonymous usage statistics** and error reports – never files, folder names, messages, contacts, your number or your name. You can turn them off in the menu.

## Build it yourself

You need your own Telegram API ID and API hash from <https://my.telegram.org>.

- **Web:** put `VITE_API_ID=…` and `VITE_API_HASH=…` into `web/.env.local`, then in `web/`: `npm install && npm run dev`
- **Android:** JDK 17, then in `android/`: `./gradlew assembleRelease`. The app asks for the API ID and hash at the first start.
- **Mac:** TDLib from Homebrew (`brew install tdlib`), then in `mac/`: `./build.sh`

<sub>The pictures above are mockups with made-up sample data (source in [`docs/mockups`](docs/mockups)).</sub>
