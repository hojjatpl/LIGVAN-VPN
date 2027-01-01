[فارسی](README.md) | **[English](README.en.md)**

# 🛡️ LIGVAN VPN

### A fast, beautiful Android VPN built for restricted networks

[![Release](https://img.shields.io/github/v/release/hojjatpl/LIGVAN-VPN?label=release&color=0B7A6B)](https://github.com/hojjatpl/LIGVAN-VPN/releases/latest)
[![Downloads](https://img.shields.io/github/downloads/hojjatpl/LIGVAN-VPN/total?label=downloads&color=0B7A6B)](https://github.com/hojjatpl/LIGVAN-VPN/releases/latest)
[![License](https://img.shields.io/badge/license-AGPL--3.0-0B7A6B)](LICENSE)
[![Android](https://img.shields.io/badge/Android-8.0%2B-0B7A6B)](https://github.com/hojjatpl/LIGVAN-VPN/releases/latest)

**Made by Hojjat and Alireza** ❤️

LIGVAN is an Android VPN app that brings several different exit paths together in one simple, beautiful interface. Connect with one tap — and "Connected" is shown only after real traffic has actually passed through the chosen exit, never a second earlier.

## ⬇️ Direct download (latest release)

| Build | Best for | Direct link |
|---|---|---|
| **arm64-v8a** | Most modern phones (recommended) | [Download APK](https://github.com/hojjatpl/LIGVAN-VPN/releases/latest/download/LIGVAN-VPN-v1.00-arm64-v8a.apk) |
| **armeabi-v7a** | Older 32-bit phones | [Download APK](https://github.com/hojjatpl/LIGVAN-VPN/releases/latest/download/LIGVAN-VPN-v1.00-armeabi-v7a.apk) |
| **universal** | When you don't know your phone's architecture | [Download APK](https://github.com/hojjatpl/LIGVAN-VPN/releases/latest/download/LIGVAN-VPN-v1.00-universal.apk) |

All releases and checksums are on the [Releases](https://github.com/hojjatpl/LIGVAN-VPN/releases/latest) page. To install, download the APK and open it on your phone (Android 8.0+).

## ✨ Features

- **WARP core (Aether)** — Cloudflare WARP over **WireGuard**, **Gool** (WireGuard-in-WireGuard) and **MASQUE**, with automatic protocol selection and fallback, plus fast reconnects from a proven-path cache.
- **Change IP with Proton** — one-tap in-app Proton guest account creation, country selection, chained through WARP or direct. Paid Proton accounts are supported too.
- **Windscribe** — a fully separate direct path with free-account sign-in; AmneziaWG anti-censorship profiles and a TCP proxy transport.
- **Mozilla / Firefox VPN** — a separate direct path with official Mozilla sign-in and real account usage display.
- **Multiple accounts** — up to 10 Windscribe and Mozilla accounts with automatic switching when quota runs out.
- **Smart routing** — bypass Iranian sites and apps, LAN bypass, per-app selection and custom sites.
- **Location picker** — country search, country → server tree with real per-server ping, best first.
- **Honest status** — "Connected" only after verified real traffic; health monitoring with automatic recovery; real session average speed and data usage.
- **Interface** — Persian and English (RTL/LTR), light and dark themes, Vazirmatn font, a live globe that zooms to the connected country, and a standard notification with a Disconnect button.

## 📱 Install and use

1. Download the APK that matches your phone from the table above.
2. Open and install it; allow installation from this source if Android asks.
3. Open the app, approve the VPN permission, and tap connect.
4. Use the location card and Settings to change country or exit path (Proton / Windscribe / Mozilla).

## 🔨 Build from source

Requirements: JDK 17, Android SDK (platform 35, build-tools 35.0.0), Go, and the Android NDK (for the armv7 chain core).

```sh
# Fetch the official native cores (Aether + hev) for both architectures
tools/fetch-cores.sh

# Chain core (Go)
cd chain
GOOS=android GOARCH=arm64 CGO_ENABLED=0 go build -ldflags="-s -w" \
  -o ../app/jniLibs/arm64-v8a/libproton.so .
cd ..

# Build the APK (universal by default)
./gradlew :app:assembleRelease
./gradlew :app:assembleRelease -PligvanAbi=arm64-v8a
./gradlew :app:assembleRelease -PligvanAbi=armeabi-v7a
```

More detail in [BUILDING-LIGVAN.md](BUILDING-LIGVAN.md). Tests: `tests/jvm/run-tests.sh`, plus `go vet ./...` and `go test ./...` in `chain/`.

## 🙏 Credits and licenses

- **LIGVAN VPN** — made by **Hojjat and Alireza**; licensed under [AGPL-3.0](LICENSE).
- WARP core: [CluvexStudio/Aether](https://github.com/CluvexStudio/Aether) v2.5.0 — AGPL-3.0, official binary, unmodified.
- TUN bridge: [heiher/hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) — MIT.
- Proton guest-account method inspired by the [GeorgeXie2333/usque-app](https://github.com/GeorgeXie2333/usque-app) docs — MIT (no code copied).
- WireGuard chain via [wireguard-go](https://git.zx2c4.com/wireguard-go) — MIT.
- Full license texts for all dependencies are bundled in the app under `app/assets/licenses/`.

## ⚠️ Note

This project is a free-internet access tool; using it is subject to the laws where you live. The makers operate no servers, and your Proton / Windscribe / Mozilla accounts remain your own.

---

Made with ❤️ by **Hojjat and Alireza**
