# qBit Remote

A small, fast Android remote for **qBittorrent** on your own PC, over your home Wi-Fi.
Native Kotlin with no UI libraries. The APK is about 125 KB.

**[⬇ Download qBitRemote-1.1.1.apk](https://github.com/FenerHotspur/qbit-remote/raw/main/download/qBitRemote-1.1.1.apk)**: open it on the phone and allow "install unknown apps" if Android asks.

## Features
- **Automatic pairing**: scans the phone's Wi-Fi subnet for the qBittorrent Web UI, remembers the PC and reconnects on launch and when the network changes.
- **Secure login**: uses the normal qBittorrent Web UI login. The password is stored AES-256-GCM encrypted with an Android Keystore key. Authentication is never bypassed.
- **Search tab**: searches through the qBittorrent search plugins *you* enable on the PC. Filter by 1080p, sort by seeders, quality or size, and add a result with one tap. Optional TMDB posters (your own free API key).
- **Downloads / Completed**: progress, speed, ETA and status. Pause, resume, force start and recheck. Delete the torrent only, or the torrent and its files (asks first).
- **Magnet & .torrent**: tap a magnet link anywhere, share one to the app, or pick a .torrent file. Duplicates are detected.
- **Settings**: download folder, search plugins (enable, install, update), TMDB key, connection.

Works with qBittorrent 4.x and 5.x (tested on 5.3.0).

## PC setup (one time)
1. qBittorrent → Tools → Options → **Web UI** → enable, port 8080, set a username and password.
2. Allow qBittorrent through Windows Firewall on **Private** networks.
3. For the Search tab: install Python and enable search plugins (View → Search Engine).

Never port-forward the Web UI to the internet. This app is for your home network only.

## Build (Windows)
Double-click `build_and_install.bat`. It uses the Android SDK/JDK bundled with Unity (or Android Studio), writes the APK to `release\qBitRemote.apk`, and installs it if a device is connected over adb.
