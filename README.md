# Telefiles

Telefiles turns your Telegram channels into folders – a file manager on top of Telegram. Your files stay in your own Telegram account; Telefiles only shows and organizes them.

| Folder | App | State |
| --- | --- | --- |
| [`web/`](web) | Web app (Vite, Svelte 5, [mtcute](https://github.com/mtcute/mtcute)) with a small Cloudflare Worker | active |
| [`android/`](android) | Android app (Kotlin, Jetpack Compose, TDLib) | active |
| [`mac/`](mac) | macOS app (SwiftUI, TDLib) | paused |

## Download

The Android app is on the [Releases](../../releases) page and in the Telegram channel [@telefiles_updates](https://t.me/telefiles_updates). Once installed, it checks that channel and offers new versions itself.

## Build it yourself

You need your own Telegram API ID and hash from <https://my.telegram.org>.

- **Web:** put `VITE_API_ID=…` and `VITE_API_HASH=…` into `web/.env.local`, then `npm install && npm run dev` in `web/`.
- **Android:** JDK 17, then `./gradlew assembleRelease` in `android/`. The app asks for the API ID and hash at the first start.
- **Mac:** `./build.sh` in `mac/` (needs TDLib from Homebrew: `brew install tdlib`).
