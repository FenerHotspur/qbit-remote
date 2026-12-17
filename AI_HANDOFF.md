# AI_HANDOFF — qBit Remote

This file lets any developer or AI assistant (Claude, ChatGPT, Gemini, …) continue the project without earlier chat history. Keep it short and update it with every significant change.

## What it is
Native Android remote for qBittorrent's Web UI on the owner's PC over local Wi-Fi (~125 KB APK). See README.md.

## Entry points
- `app/src/main/java/dk/sefblood/qbremote/` — activities and `QbClient.kt` (Web UI API client)
- `build_and_install.bat` — Windows build + adb install; APK in `release/`
- `download/` — published APKs linked from README

## Dependencies
Kotlin, Android SDK only (no UI libraries). Password stored AES-256-GCM with an Android Keystore key. Optional TMDB key entered by the user.

## Build / test
`gradlew assembleDebug` or `build_and_install.bat`. Manual test against qBittorrent 5.x Web UI (port 8080). No automated tests.

## Known limitations
Local network only; search depends on qBittorrent search plugins enabled on the PC.

## Rules
- The owner (GitHub: FenerHotspur) makes product decisions. Ask before purchases, publishing, deleting or visibility changes.
- Never commit secrets (keystores, API keys, Plex tokens, `.env`, `local.properties`).
- Work on a branch and open a pull request; never force-push the default branch.
- Keep this project separate from the owner's other projects (RetroVision, Holte Station, KarıncaTube, AntTube One, Teddy Vera).
