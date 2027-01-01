# Phase 0 JVM tests

Pure-JVM regression guards for ROADMAP-FIXES Phase 0 step 2. No Android
runtime, no network, no Gradle; `tests/` is outside the app sourceSet,
so nothing here reaches the APK. No product code is changed by these
tests — `I18n.java` and `State.java` are compiled in place from
`app/src`, and `exitMode()`/`setExitMode()` are extracted verbatim from
the real `AetherVpnService.java`, compiled against a
`SharedPreferences` stub, and executed (extraction failure = test
failure, never a skip).

## Run

```sh
tests/jvm/run-tests.sh                # default: green iff no regression
tests/jvm/run-tests.sh --strict-i18n  # raw coverage check (see finding)
```

JDK resolution: `$JAVA_HOME`, then `toolchain/jdk`, then `PATH`.
JUnit is not used: `toolchain/m2` holds only junit-bom POMs (no jars),
and the junit jar inside `toolchain/gradle-8.9/lib` is a Gradle-internal
artifact — so this is a plain main-based harness (`Check` + `Phase0Tests`,
exit 1 on any failure).

## Coverage

- **I18n** — every Persian string literal in `app/src/**.java|kt`
  (excluding `I18n.java`; error/exception strings included, they surface
  in toasts/status) must resolve via `I18n.trForce` to text with no
  Persian-script characters left. Plus: table integrity (every key
  resolves, no Persian values), digits/plural/Arabic-variant handling,
  `ui_language` resolution (en/fa/system/garbage × locale), RTL/LTR dirs.
- **State** — transitions and timestamps, and the paid-for guard:
  CONNECTED→CONNECTING is blocked (status, message, `connectedSince`,
  and listener notification all untouched) except through the explicit
  `setRecovering()` path; guard re-arms after recovery. Log ring cap,
  restore-with-live-VPN-transport, persist-on-connect/disconnect.
- **exit_mode** — stored valid mode always wins over the legacy
  `proton_enabled`/`exit_provider` pair; missing/invalid mode migrates
  from the legacy pair; `setExitMode` keeps legacy fields in sync;
  all 16 ordered mode transitions round-trip. A few checks are labeled
  CHARACTERIZATION (current behavior, not spec): the setter does not
  validate its argument, and a legacy `exit_provider=mozilla` collapses
  to `proton` if `exit_mode` itself is lost.

## Finding (v1.85 baseline, not fixed here — Phase 0 changes no product code)

12 unique Persian literals do **not** fully resolve in English today
(381 unique scanned, 607 occurrences). They are recorded exactly in
`I18nTests.KNOWN_UNRESOLVED`: the default run fails on any *new*
unresolved literal and on a baseline entry going stale (fixed or
removed), while `--strict-i18n` shows the raw red result.

| Literal | Where |
|---|---|
| ` بعد از به‌روزرسانی سرورها در تنظیمات اینجا می‌آیند` | LocationsScreen.java:452 |
| ` داد — دوباره وارد شو` | MozillaHelper.java:1003 |
| `تایلند` / `غنا` / `فیلیپین` / `مالزی` (Thailand/Ghana/Philippines/Malaysia) | MainActivity.java:82, LocationsScreen.java:675, SettingsScreen.java:152 |
| `زنجیره خروج متوقف شد — لاگ را ببین (خط‌های [proton] یا [windscribe] یا [mozilla])` | AetherVpnService.java:736 (table has pre-Mozilla variant) |
| `سرویس VPN موزیلا پاسخ ` | MozillaHelper.java:1002 |
| `لیست سرورهای موزیلا پاسخ ` | MozillaHelper.java:1014 |
| `مرحله: ` | SettingsScreen.java:3192 |
| `موزیلا دسترسی VPN نداد (scope) — دوباره تلاش کن` | MozillaHelper.java:264 |
| `ورود موزیلا کامل نشد — موزیلا این مسیر را رد کرد (406)؛ دوباره وارد شو (` | MozillaHelper.java:289 |

Fixing these belongs to the phase that owns I18n completeness; when
fixed, delete the baseline entries in the same change (the stale-baseline
check enforces this).
