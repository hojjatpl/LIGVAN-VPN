<div dir="rtl">

**[فارسی](README.md)** | [English](README.en.md)

# 🛡️ LIGVAN VPN

### وی‌پی‌ان اندرویدی سریع و زیبا، ساخته‌شده برای شبکه‌های محدود

[![نسخه](https://img.shields.io/github/v/release/hojjatpl/LIGVAN-VPN?label=نسخه&color=0B7A6B)](https://github.com/hojjatpl/LIGVAN-VPN/releases/latest)
[![دانلود](https://img.shields.io/github/downloads/hojjatpl/LIGVAN-VPN/total?label=دانلود&color=0B7A6B)](https://github.com/hojjatpl/LIGVAN-VPN/releases/latest)
[![مجوز](https://img.shields.io/badge/مجوز-AGPL--3.0-0B7A6B)](LICENSE)
[![اندروید](https://img.shields.io/badge/Android-8.0%2B-0B7A6B)](https://github.com/hojjatpl/LIGVAN-VPN/releases/latest)

**ساخته‌شده توسط حجت و علیرضا** ❤️

LIGVAN یک اپلیکیشن VPN برای اندروید است که چند مسیر خروج متفاوت را در یک رابط کاربری ساده و زیبا کنار هم می‌گذارد؛ با یک دکمه وصل شوید و «متصل» فقط وقتی نمایش داده می‌شود که ترافیک واقعی از مسیر انتخابی عبور کرده باشد — نه یک ثانیه زودتر.

## ⬇️ دانلود مستقیم آخرین نسخه

| نسخه | مناسب برای | لینک مستقیم |
|---|---|---|
| **arm64-v8a** | بیشتر گوشی‌های امروزی (پیشنهادی) | [دانلود APK](https://github.com/hojjatpl/LIGVAN-VPN/releases/latest/download/LIGVAN-VPN-v1.00-arm64-v8a.apk) |
| **armeabi-v7a** | گوشی‌های قدیمی‌تر ۳۲بیتی | [دانلود APK](https://github.com/hojjatpl/LIGVAN-VPN/releases/latest/download/LIGVAN-VPN-v1.00-armeabi-v7a.apk) |
| **universal** | وقتی معماری گوشی را نمی‌دانید | [دانلود APK](https://github.com/hojjatpl/LIGVAN-VPN/releases/latest/download/LIGVAN-VPN-v1.00-universal.apk) |

همهٔ نسخه‌ها و چک‌سام‌ها در صفحهٔ [Releases](https://github.com/hojjatpl/LIGVAN-VPN/releases/latest) هستند. برای نصب، فایل APK را دانلود و روی گوشی باز کنید (اندروید ۸ به بالا).

## ✨ قابلیت‌ها

- **هستهٔ WARP (Aether)** — اتصال Cloudflare WARP با سه پروتکل **WireGuard**، **Gool** (وایرگارد در وایرگارد) و **MASQUE**؛ انتخاب خودکار و بازگشت خودکار (fallback) بین پروتکل‌ها، اتصال مجدد سریع با کش مسیر اثبات‌شده.
- **تغییر آی‌پی با Proton** — ساخت حساب مهمان پروتون با یک کلیک، داخل خود اپ؛ انتخاب کشور و اتصال زنجیره‌ای از داخل WARP یا مستقیم. حساب پولی پروتون هم پشتیبانی می‌شود.
- **Windscribe** — مسیر کاملاً جدا و مستقیم با ورود به حساب رایگان؛ AmneziaWG با پروفایل‌های ضدسانسور و پروکسی TCP.
- **Mozilla / Firefox VPN** — مسیر جدا و مستقیم با ورود رسمی موزیلا و نمایش حجم مصرفی واقعی حساب.
- **چند حساب** — تا ۱۰ حساب برای Windscribe و Mozilla با تعویض خودکار هنگام تمام‌شدن حجم.
- **مسیریابی هوشمند** — دور زدن سایت‌ها و اپ‌های ایرانی، دور زدن شبکهٔ محلی (LAN)، انتخاب اپ‌هایی که از VPN عبور کنند و سایت‌های سفارشی.
- **انتخاب مکان** — جست‌وجوی کشور، درخت کشور ← سرور با پینگ واقعی هر سرور، مرتب‌سازی بهترین‌ها اول.
- **صداقت در وضعیت** — «متصل» فقط بعد از تأیید ترافیک واقعی؛ پایش سلامت اتصال و بازیابی خودکار؛ سرعت متوسط و حجم مصرفی واقعی نشست.
- **رابط کاربری** — فارسی و انگلیسی (RTL/LTR)، تم روشن و تیره، فونت وزیرمتن، کرهٔ زمین زنده که روی کشور متصل زوم می‌کند، اعلان استاندارد با دکمهٔ قطع اتصال.

## 📱 نصب و استفاده

1. APK مناسب گوشی‌تان را از جدول بالا دانلود کنید.
2. فایل را باز و نصب کنید؛ اگر اندروید پرسید، اجازهٔ نصب از این منبع را بدهید.
3. اپ را باز کنید، اجازهٔ VPN را تأیید کنید و دکمهٔ اتصال را بزنید.
4. برای تغییر کشور یا مسیر خروج (Proton / Windscribe / Mozilla) از کارت مکان و تنظیمات استفاده کنید.

## 🔨 ساخت از سورس

پیش‌نیاز: JDK 17، Android SDK (platform 35 و build-tools 35.0.0)، Go و Android NDK (برای هستهٔ زنجیرهٔ armv7).

```sh
# دریافت هسته‌های نیتیو رسمی (Aether + hev) برای هر دو معماری
tools/fetch-cores.sh

# هستهٔ زنجیره (Go)
cd chain
GOOS=android GOARCH=arm64 CGO_ENABLED=0 go build -ldflags="-s -w" \
  -o ../app/jniLibs/arm64-v8a/libproton.so .
cd ..

# ساخت APK (universal پیش‌فرض است)
./gradlew :app:assembleRelease
./gradlew :app:assembleRelease -PligvanAbi=arm64-v8a
./gradlew :app:assembleRelease -PligvanAbi=armeabi-v7a
```

جزئیات بیشتر در [BUILDING-LIGVAN.md](BUILDING-LIGVAN.md). تست‌ها: `tests/jvm/run-tests.sh` و در `chain/` دستورهای `go vet ./...` و `go test ./...`.

## 🙏 اعتبارها و مجوزها

- **LIGVAN VPN** — ساخته‌شده توسط **حجت و علیرضا**؛ تحت مجوز [AGPL-3.0](LICENSE).
- هستهٔ WARP: [CluvexStudio/Aether](https://github.com/CluvexStudio/Aether) نسخهٔ 2.5.0 — AGPL-3.0، باینری رسمی بدون تغییر.
- پل TUN: [heiher/hev-socks5-tunnel](https://github.com/heiher/hev-socks5-tunnel) — MIT.
- روش حساب مهمان پروتون با الهام از مستندات [GeorgeXie2333/usque-app](https://github.com/GeorgeXie2333/usque-app) — MIT (کدی کپی نشده است).
- زنجیرهٔ WireGuard با [wireguard-go](https://git.zx2c4.com/wireguard-go) — MIT.
- متن کامل مجوز همهٔ وابستگی‌ها داخل اپ در `app/assets/licenses/` آمده است.

## ⚠️ توجه

این پروژه یک ابزار دسترسی آزاد به اینترنت است؛ استفاده از آن تابع قوانین محل زندگی شماست. هیچ سروری توسط سازندگان اداره نمی‌شود و حساب‌های Proton / Windscribe / Mozilla متعلق به خودتان است.

---

ساخته‌شده با ❤️ توسط **حجت و علیرضا**

</div>
