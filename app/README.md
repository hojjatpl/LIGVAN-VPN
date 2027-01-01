# LIGVAN VPN

بیلد فعلی فقط با Gradle است؛ مالک نسخه `app/build.gradle.kts` است.
امضا با همان cert همیشگی (fe6b7334…d193) و keystore بیرون درخت است؛
مسیر و پسورد از env می‌آیند (`LIGVAN_KS_PATH` و `LIGVAN_KS_PASS`) و
هرگز در ریپو/زیپ سورس نیستند.

```sh
# هسته زنجیره (Go, arm64, بدون CGO)
cd chain && GOOS=android GOARCH=arm64 CGO_ENABLED=0 \
  go build -ldflags="-s -w" -o ../app/jniLibs/arm64-v8a/libproton.so .
cd ..
LIGVAN_KS_PATH=/path/to/debug.keystore LIGVAN_KS_PASS=... \
  ./gradlew :app:assembleRelease
tools/prezip-check.sh LIGVAN-VPN-v<version>-arm64.apk
tools/make-source-zip.sh   # زیپ سورس allowlist، بدون keystore/libproton.so
```

- فقط arm64-v8a، minSdk 26، targetSdk 35. `extractNativeLibs` لازم است
  چون هسته‌ها به‌صورت پروسه اجرا می‌شوند (هزینهٔ حجم پذیرفته شده).
- باینری‌های نیتیو (SHA-256 هنگام فاز ۷):
  - `libaether.so` ‏116ba398d5fd83fd95732293a233ba5a5c25753620f1678ccbd096501cef72a1 — CluvexStudio/Aether (AGPL-3.0)
  - `libhev-socks5-tunnel.so` ‏1131f5b80dc3e85e90f8868077b70abfe1b9b7de6a10d3dc5c21392c48b6a703 — heiher/hev-socks5-tunnel (MIT)
  - `libproton.so` از سورس `chain/` ساخته می‌شود و در زیپ سورس نیست.
- تست‌ها: `tests/jvm/run-tests.sh` و در `chain/`: `go vet ./...` و
  `go test ./...`.

---

## پیوست تاریخی (اسناد قدیمی زیر، برای مرجع؛ دستور بیلدشان معتبر نیست)

> ⚠️ **بیلد قدیمی قرنطینه شد (فاز ۰ / H-13، 2026-12-25):** دستور `./build.sh`
> پایین دیگر معتبر نیست؛ اسکریپت به `../docs/legacy/build.sh.quarantined-legacy`
> منتقل شد و درخت فعلی را نمی‌تواند بسازد. بیلد فقط با Gradle است و مالک
> نسخه `build.gradle.kts` است. بازنویسی کامل این سند در فاز ۷الف انجام می‌شود.

# HOJJAT VPN

اپ VPN اندروید روی هستهٔ **Aether** (WARP) با سه پروتکل: **MASQUE**، **WireGuard** و **Gool**
(WireGuard داخل MASQUE از راه NAT64).

- اسپلش → صفحهٔ اصلی کاملاً تمیز با فقط یک دکمهٔ اتصال → تنظیمات (پروتکل، اسکن، HTTP/2،
  Fragment، NAT64، لاگ، درباره) در صفحهٔ جدا.
- فقط arm64-v8a، اندروید ۸ به بالا (minSdk 26)، بدون روت.
- معماری: `VpnService` (TUN) → `hev-socks5-tunnel` → SOCKS5 محلی هستهٔ Aether
  (`libaether.so` به‌صورت پروسهٔ جدا اجرا می‌شود). خود اپ از VPN مستثناست تا هسته لوپ نزند.

## ساخت

```sh
./build.sh            # خروجی: ../HOJJAT-VPN-v1-arm64.apk
```

ساخت دستی و بدون Gradle است (javac → d8 → aapt2 → zipalign → apksigner) و به تول‌چین
`../toolchain` (JDK 17 + پلتفرم ۳۵ + build-tools 35) نیاز دارد؛ یا `JAVA_HOME` و
`ANDROID_SDK` خودتان را بدهید. امضا با کلید دیباگ است.

## مجوزها و اعتبار

- هستهٔ Aether 2.5.0 از [CluvexStudio/Aether](https://github.com/CluvexStudio/Aether) — AGPL-3.0.
  باینری رسمی اندروید arm64 بدون تغییر داخل اپ است؛ متن مجوز و اطلاعیه‌های شخص ثالث در
  `assets/licenses/` همراه APK است. سورس این اپ و هسته در مخزن‌های بالا در دسترس است.
- پل TUN از [heiher/hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) — MIT.

---

Android VPN app on the **Aether** WARP core: MASQUE / WireGuard / Gool. Splash → one-button
main screen → settings screen. arm64-v8a only, minSdk 26, targetSdk 35, no root.
Build with `./build.sh` (manual javac/d8/aapt2 pipeline, debug-signed).
Aether core © CluvexStudio, AGPL-3.0 (license texts bundled in `assets/licenses/`);
hev-socks5-tunnel © heiher, MIT.
