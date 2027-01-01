package ir.hojjat.aethervpn;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.view.View;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Bilingual UI (Persian / English).
 *
 * The app's strings are written in Persian in the source; when English
 * is active, display sinks (Ui.text, toasts, setText wrappers,
 * notification) pass them through {@link #tr}, which translates via
 * the table below: exact match first, then longest-phrase replacement
 * for concatenated/dynamic strings, then Latin digits. Internal
 * state, preference values and logs stay untouched, so switching
 * language never affects the VPN logic.
 *
 * Preference "ui_language": "system" (default, follows the phone:
 * Persian system -> Persian, anything else -> English), "fa", "en".
 * Layout direction follows the language (RTL Persian, LTR English).
 */
final class I18n {
    private static boolean english;
    private static boolean initialized;

    private I18n() {}

    static void init(Context c) {
        english = resolveEnglish(c);
        initialized = true;
    }

    static boolean resolveEnglish(Context c) {
        try {
            SharedPreferences p = c.getSharedPreferences(
                    AetherVpnService.PREFS, Context.MODE_PRIVATE);
            String v = p.getString("ui_language", "system");
            if ("en".equals(v)) return true;
            if ("fa".equals(v)) return false;
        } catch (Throwable ignored) {}
        Locale loc;
        try {
            if (Build.VERSION.SDK_INT >= 24) {
                loc = c.getResources().getConfiguration().getLocales().get(0);
            } else {
                loc = c.getResources().getConfiguration().locale;
            }
        } catch (Throwable t) {
            loc = Locale.getDefault();
        }
        return loc == null || !"fa".equals(loc.getLanguage());
    }

    static boolean english() { return initialized && english; }

    static int dir() {
        return english() ? View.LAYOUT_DIRECTION_LTR : View.LAYOUT_DIRECTION_RTL;
    }

    static int textDir() {
        return english() ? View.TEXT_DIRECTION_LTR : View.TEXT_DIRECTION_RTL;
    }

    /** Translate for display; Persian mode returns the input untouched. */
    static String tr(String s) {
        if (s == null || !english()) return s;
        return trForce(s);
    }

    /** Translate regardless of the active language (e.g. search). */
    static String trForce(String s) {
        if (s == null || s.isEmpty()) return s;
        String clean = s.replace("\u2066", "").replace("\u2069", "");
        String hit = MAP.get(clean);
        if (hit != null) return finish(hit);
        String norm = normalize(clean);
        hit = NORM_MAP.get(norm);
        if (hit != null) return finish(hit);
        String out = norm;
        for (Map.Entry<String, String> e : PHRASES) {
            if (out.contains(e.getKey())) {
                out = out.replace(e.getKey(), e.getValue());
            }
        }
        out = out.replace('،', ',').replace('؛', ';').replace('؟', '?');
        return finish(out);
    }

    /** Latin digits + singular noun after 1 ("1 profile", not "1 profiles"). */
    private static String finish(String s) {
        String out = latinDigits(s);
        String[][] plurals = {
                {"1 profiles", "1 profile"}, {"1 servers", "1 server"},
                {"1 configs", "1 config"}, {"1 countries", "1 country"},
                {"1 accounts", "1 account"}, {"1 seconds", "1 second"},
                {"1 apps", "1 app"}, {"1 entries", "1 entry"},
                {"1 minutes", "1 minute"},
        };
        for (String[] pl : plurals) out = out.replace(pl[0], pl[1]);
        return out;
    }

    /** ZWNJ/Arabic-letter variants collapse so phrase matching is robust. */
    private static String normalize(String s) {
        return s.replace('\u200c', ' ')
                .replace('ي', 'ی').replace('ك', 'ک').replace('ة', 'ه');
    }

    static String latinDigits(String s) {
        if (s == null) return "";
        StringBuilder sb = new StringBuilder(s.length());
        for (int i = 0; i < s.length(); i++) {
            char ch = s.charAt(i);
            if (ch >= '۰' && ch <= '۹') sb.append((char) ('0' + (ch - '۰')));
            else if (ch >= '٠' && ch <= '٩') sb.append((char) ('0' + (ch - '٠')));
            else if (ch == '٫') sb.append('.');
            else sb.append(ch);
        }
        return sb.toString();
    }

    private static final Map<String, String> MAP = new HashMap<String, String>();
    private static final Map<String, String> NORM_MAP = new HashMap<String, String>();
    private static final List<Map.Entry<String, String>> PHRASES =
            new ArrayList<Map.Entry<String, String>>();

    private static void put(String fa, String en) { MAP.put(fa, en); }

    static {
        put(")؛ کشور از صفحه اصلی انتخاب می‌شود.", "); pick the country on the home screen.");
        put(" فقط مستقیم وصل می‌شود (بدون ", " connects directly only (without ");
        put("ورود لغو شد", "Sign-in cancelled");
        put(" بعد از به‌روزرسانی سرورها در تنظیمات اینجا می‌آیند", " will appear here after refreshing servers in Settings");
        put(" داد — دوباره وارد شو", " responded — sign in again");
        put("تایلند", "Thailand");
        put("غنا", "Ghana");
        put("فیلیپین", "Philippines");
        put("مالزی", "Malaysia");
        put("زنجیره خروج متوقف شد — لاگ را ببین (خط‌های [proton] یا [windscribe] یا [mozilla])", "Exit chain stopped — check the log ([proton], [windscribe] or [mozilla] lines)");
        put("سرویس VPN موزیلا پاسخ ", "Mozilla VPN service responded ");
        put("لیست سرورهای موزیلا پاسخ ", "Mozilla server list responded ");
        put("مرحله: ", "Stage: ");
        put("موزیلا دسترسی VPN نداد (scope) — دوباره تلاش کن", "Mozilla did not grant VPN access (scope) — try again");
        put("ورود موزیلا کامل نشد — موزیلا این مسیر را رد کرد (406)؛ دوباره وارد شو (", "Mozilla sign-in did not complete — Mozilla rejected this route (406); sign in again (");
        put("کانفیگ بیش از حد بزرگ است", "Config is too large");
        put("تعداد کانفیگ‌ها به سقف رسیده است", "Config count limit reached");
        put("حذف حساب مهمان پروتون", "Delete Proton guest account");
        put("حساب مهمان پروتون حذف شد", "Proton guest account deleted");
        put("حذف حساب مهمان پروتون نشد", "Couldn't delete the Proton guest account");
        put("ساخت حساب مهمان پروتون همین حالا در حال انجام است — صبر کن", "Proton guest account creation is already running — please wait");
        put("ساخت حساب مهمان پروتون در حال انجام است — صبر کن و دوباره بزن", "Proton guest account creation is running — wait and try again");
        put("ساخت حساب مهمان پروتون مهلتش تمام شد (", "Proton guest account creation timed out (");
        put(") — دوباره تلاش کن", ") — try again");
        put("Windscribe جواب نداد (مهلت تمام شد) — دوباره تلاش کن", "Windscribe did not respond (timed out) — try again");
        put("پازل را حل کن…", "Solve the puzzle…");
        put("در حال ورود…", "Signing in…");
        put("ورود به Windscribe", "Sign in to Windscribe");
        put("روش اتصال", "Connection method");
        put("حساب‌ها", "Accounts");
        put("اگر سرعت کم شد: اتصال بعدی یک اسکن کامل می‌زند و سریع‌ترین مسیر را پیدا و ذخیره می‌کند (ممکن است ۱ تا ۲ دقیقه طول بکشد).", "If speed drops: the next connection runs a full scan to find and save the fastest route (may take 1–2 minutes).");
        put("تونل بالا آمد ولی ترافیک رد نمی‌شود — Fragment را در تنظیمات پیشرفته امتحان کن", "Tunnel is up but no traffic passes — try Fragment in Advanced settings");
        put("کشورهای Windscribe بعد از به‌روزرسانی پروفایل در تنظیمات اینجا می‌آیند", "Windscribe countries will appear here after you refresh your profile in Settings");
        put("زنجیره خروج متوقف شد — لاگ را ببین (خط‌های [proton] یا [windscribe])", "Exit chain stopped — check the log ([proton] or [windscribe] lines)");
        put("نام کاربری (نه ایمیل) و پسورد حساب خودت؛ حساب رایگان هم قبول است. ", "Your account username (not email) and password; free accounts work too. ");
        put("قطعه را بکش توی جای خالی و رها کن. یک تلاش؛ خودکار تکرار نمی‌شود.", "Drag the piece into the empty slot and release. One attempt; it won't retry automatically.");
        put(" — لازم نیست دستی انتخاب کنی، تستش کن تا بهترینش خودش انتخاب شود", " — no need to pick manually; run the test and the best one is chosen for you");
        put("سریع‌تر؛ تماس و بازی هم می‌رود، ولی بعضی شبکه‌ها UDP را می‌بندند", "Faster; calls and games work too, but some networks block UDP");
        put("ثبت شد — دفعه بعد که وصل شوی اسکن سریع‌ترین مسیر انجام می‌شود", "Saved — the fastest-route scan will run on your next connection");
        put("حساب مهمان پروتون آماده است — کشور از صفحه اصلی انتخاب می‌شود", "Proton guest account is ready — pick the country on the home screen");
        put("ساخت حساب مهمان پروتون نشد — لاگ را ببین (خط‌های [proton])", "Couldn't create the Proton guest account — check the log ([proton] lines)");
        put("ساخت حساب مهمان پروتون نشد", "Couldn't create the Proton guest account");
        put("خطا در ساخت حساب پروتون", "Error creating the Proton account");
        put("آیپی خروجی عوض می‌شود؛ کشور از صفحه اصلی انتخاب می‌شود", "Changes your exit IP; pick the country on the home screen");
        put("اول وارپ، بعد پروتون از داخلش — روی این شبکه ثابت‌شده", "WARP first, then Proton through it — proven on this network");
        put("کانفیگ دستی ذخیره شده (حساب مهمان هنوز ساخته نشده)", "Manual config saved (guest account not created yet)");
        put("اجازه VPN داده نشده — یک بار از داخل اپ اجازه بده", "VPN permission not granted — allow it once from inside the app");
        put("کانفیگ کامل نیست — PrivateKey و Endpoint لازم است", "Config is incomplete — PrivateKey and Endpoint are required");
        put("با TCP وصل شو یا شبکه را عوض کن و دوباره تست کن", "Connect with TCP or switch networks and test again");
        put("به Windscribe وارد نشده‌ای — از تنظیمات وارد شو", "Not signed in to Windscribe — sign in from Settings");
        put("اول تغییر آیپی را روشن کن، بعد پروتون را بساز", "Turn on Change IP first, then create Proton");
        put("برای اینترنت ایران؛ اگر نشد با TCP وصل می‌شود", "For Iran's internet; falls back to TCP if it fails");
        put("نام کاربری Windscribe (اختیاری، فقط روی گوشی)", "Windscribe username (optional, stays on this phone)");
        put(" ترافیک رد نشد — پروتکل را از تنظیمات عوض کن", " passed no traffic — change the protocol in Settings");
        put("تأیید انسانی پروتون لازم است — پازل را حل کن", "Proton needs human verification — solve the puzzle");
        put("سروری پیدا نشد — شبکه را عوض کن و دوباره بزن", "No server found — switch networks and try again");
        put("نشست Windscribe خوانده نشد — دوباره وارد شو", "Couldn't read the Windscribe session — sign in again");
        put(" وصل نشد — اول با Gool وصل شو و دوباره بزن", " couldn't connect — connect with Gool first, then try again");
        put("%.1f از %.0f گیگ مصرف شده • %.1f گیگ مانده", "%.1f of %.0f GB used • %.1f GB left");
        put("تست Amnezia — انتخاب خودکار بهترین پروفایل", "Amnezia test — auto-pick the best profile");
        put("انتخاب خودکار پروفایل ضدسانسور", "Auto-pick anti-censorship profile");
        put("روشن: هنگام اتصال خودش پروفایل‌ها را تست می‌کند، بهترین را انتخاب می‌کند و وصل می‌شود — لازم نیست جدا تست کنی. خاموش: پروفایل دستی پایین استفاده می‌شود", "On: on connect it tests the profiles itself, picks the best and connects — no separate test needed. Off: the manual profile below is used");
        put("پروفایل ضدسانسور: خودکار — با یک ضربه اتصال، بهترین پروفایل خودش انتخاب می‌شود", "Anti-censorship profile: Auto — one connect tap picks the best profile itself");
        put("پروفایل ضدسانسور دستی: ", "Manual anti-censorship profile: ");
        put(" — انتخاب خودکار خاموش است", " — auto-pick is off");
        put("تست دوباره پروفایل‌ها (اختیاری)", "Re-test profiles (optional)");
        put(" — هنگام اتصال هم خودش بهترین را انتخاب می‌کند", " — it also picks the best itself on connect");
        put("در حال تست پروفایل‌های ضدسانسور…", "Testing anti-censorship profiles…");
        put("در حال تست پروفایل‌های ضدسانسور… ", "Testing anti-censorship profiles… ");
        put("بهترین پروفایل ضدسانسور انتخاب شد — در حال اتصال…", "Best anti-censorship profile picked — connecting…");
        put("AmneziaWG (خودکار)", "AmneziaWG (Auto)");
        put("حجم همه پروفایل‌های Windscribe تمام شده — ", "All Windscribe profiles are out of data — ");
        put("روش حساب مهمان پروتون با الهام از مستندات ", "The Proton guest-account method, inspired by the docs of ");
        put("حجم هنوز خوانده نشده — به‌روزرسانی را بزن", "Data not loaded yet — tap Refresh");
        put("در حال ورود… (یک تلاش، بدون تکرار خودکار)", "Signing in… (one attempt, no automatic retry)");
        put("اول حساب Windscribe اضافه کن، بعد تست کن", "Add a Windscribe account first, then test");
        put("هنوز وارد نشده‌ای و کانفیگی هم وارد نشده", "Not signed in yet, and no config imported");
        put("تغییرات تنظیمات در اتصال بعدی اعمال می‌شود", "Settings changes apply on the next connection");
        put("جواب نداد — پروفایل قبلی سر جایش ماند. ", "No response — the previous profile was kept. ");
        put("حجم پروفایل قبلی تمام شد — سوییچ شد به ", "Previous profile ran out of data — switched to ");
        put("کد کشور دو حرفی لازم است (مثل CA یا NL)", "A two-letter country code is required (e.g. CA or NL)");
        put(" آزاد نشد — اپ را ببند و دوباره باز کن", " was not released — close the app and reopen it");
        put(" وصل نشد — پروتکل را از تنظیمات عوض کن", " couldn't connect — change the protocol in Settings");
        put("ذخیره رمزنگاری‌شده و انتخاب Windscribe", "Save encrypted & select Windscribe");
        put("پیدا کردن سریع‌ترین مسیر در اتصال بعدی", "Find the fastest route on next connection");
        put(" بعد از ورود در تنظیمات اینجا می‌آیند", " will appear here after you sign in under Settings");
        put(" وصل می‌شود؛ کلید WireGuard روی گوشی ", " connects; the WireGuard key is ");
        put("اگر UDP نشد، خودکار با TCP وصل می‌شود", "If UDP fails, it automatically connects with TCP");
        put("این نسخه فقط برای پردازندهٔ arm64 است", "This build is for arm64 processors only");
        put("برای عیب‌یابی و فرستادن برای پشتیبانی", "For troubleshooting and sending to support");
        put("انتخاب مکان جدید، اتصال را از اول شروع می‌کند", "Picking a new location restarts the connection");
        put("در حال تغییر مکان…", "Changing location…");
        put("کلاسیک و سبک — روی این شبکه ثابت‌شده", "Classic & light — proven on this network");
        put(" — از این به بعد با همین وصل می‌شوی", " — this will be used from now on");
        put("هستهٔ Aether متوقف شد — لاگ را ببین", "Aether core stopped — check the log");
        put("اینترفیس VPN قبلی هنوز آزاد نشده (", "The previous VPN interface hasn't been released yet (");
        put("بهترین پروتکل خودکار انتخاب می‌شود", "The best protocol is chosen automatically");
        put("ساخته و رمزنگاری‌شده ذخیره می‌شود.", "generated on the phone and stored encrypted.");
        put("مسیر قبلی پروکسی؛ کندتر و بدون UDP", "The old proxy path; slower, no UDP");
        put(") — چند ثانیه صبر کن و دوباره بزن", ") — wait a few seconds and try again");
        put("در حال گرفتن لیست سرورهای پروتون…", "Fetching the Proton server list…");
        put("نسخه، هسته و کتابخانه‌های متن‌باز", "Version, core & open-source libraries");
        put("WireGuard تو در تو — خروجی خارجی", "Nested WireGuard — foreign exit");
        put("اتصال پایدار نشد — دوباره وصل شو", "Connection wasn't stable — reconnect");
        put("در حال پیدا کردن سریع‌ترین مسیر…", "Finding the fastest route…");
        put("نام کاربری Windscribe (نه ایمیل)", "Windscribe username (not email)");
        put("پازل درست نیامد — دوباره وارد شو", "Puzzle didn't load right — sign in again");
        put("یک حساب دیگر در تنظیمات اضافه کن", "Add another account in Settings");
        put(" را امتحان می‌کند و اگر نشد با ", " first, and if that fails, connects with ");
        put(" — روی بعضی شبکه‌ها وصل نمی‌شود", " — doesn't connect on some networks");
        put("لاگ و درباره", "Log & about");
        put("در حال ساخت حساب مهمان پروتون… ", "Creating Proton guest account… ");
        put("خودکار: WireGuard UDP، بعد TCP", "Auto: WireGuard UDP, then TCP");
        put("در حال ساخت حساب مهمان پروتون…", "Creating Proton guest account…");
        put("در حال پیدا کردن بهترین مسیر… ", "Finding the best route… ");
        put("کد کشور دو حرفی — مثل CA یا NL", "Two-letter country code — e.g. CA or NL");
        put(" فقط می‌تواند مستقیم وصل شود ", " can only connect directly ");
        put("(ممکن است پازل تأیید باز شود)", "(a verification puzzle may open)");
        put("بهترین سرور Windscribe خودکار", "Best Windscribe server, automatically");
        put("حذف همه کانفیگ‌های Windscribe", "Delete all Windscribe configs");
        put("در حال پیدا کردن بهترین مسیر…", "Finding the best route…");
        put("روشن — پروتون هنوز ساخته نشده", "On — Proton not created yet");
        put("پروتون وصل شد — بررسی ترافیک…", "Proton connected — checking traffic…");
        put(" پروفایل — مستقیم وصل می‌شود", " profiles — connects directly");
        put(" — پروفایل قبلی سر جایش ماند", " — the previous profile was kept");
        put("در حال اتصال به سرور پروتون…", "Connecting to a Proton server…");
        put("بدون وارپ، مستقیم به پروتون", "Straight to Proton, no WARP");
        put("در حال اتصال به Windscribe…", "Connecting to Windscribe…");
        put("فقط اگر حساب مهمان کار نکرد", "Only if the guest account didn't work");
        put("نام کاربری و پسورد لازم است", "Username and password are required");
        put("%.1f گیگ از %.0f گیگ مانده", "%.1f GB of %.0f GB left");
        put("اتصال قطع شد — لاگ را ببین", "Connection lost — check the log");
        put("بهترین پروفایل انتخاب شد: ", "Best profile selected: ");
        put("خروج Windscribe فعال است (", "Windscribe exit is active (");
        put("در حال تست همه پروفایل‌ها…", "Testing all profiles…");
        put("فقط اگر ورود حساب کار نکرد", "Only if account sign-in didn't work");
        put("هیچ پروفایلی روی این شبکه ", "No profile on this network ");
        put("کانفیگ Windscribe ذخیره شد", "Windscribe config saved");
        put("با زبان گوشی هماهنگ می‌شود", "Follows your phone's language");
        put("Windscribe جواب نداد (کد ", "Windscribe didn't respond (code ");
        put("Windscribe — جدا و مستقیم", "Windscribe — separate & direct");
        put("Mozilla — جدا و مستقیم", "Mozilla — separate & direct");
        put("حساب موزیلا", "Mozilla account");
        put("کشور موزیلا", "Mozilla country");
        put("ورود به موزیلا", "Sign in to Mozilla");
        put("خروج از حساب", "Sign out");
        put("هنوز به موزیلا وارد نشده‌ای", "Not signed in to Mozilla yet");
        put("به موزیلا وارد نشده‌ای — از تنظیمات وارد شو", "Not signed in to Mozilla — sign in from Settings");
        put("اول به موزیلا وارد شو", "Sign in to Mozilla first");
        put("از حساب موزیلا خارج شدی", "Signed out of Mozilla");
        put("وارد موزیلا شدی", "Signed in to Mozilla");
        put("وارد موزیلا شدی — مستقیم وصل می‌شود", "Signed in to Mozilla — connects directly");
        put("وارد شده — مستقیم وصل می‌شود", "Signed in — connects directly");
        put("بهترین سرور موزیلا خودکار", "Best Mozilla server, automatically");
        put("در حال اتصال به موزیلا…", "Connecting to Mozilla…");
        put("در حال گرفتن لیست سرورهای موزیلا…", "Fetching Mozilla's server list…");
        put("کشورها بعد از گرفتن لیست سرورها اینجا می‌آیند", "Countries appear here after fetching the server list");
        put("کشورهای موزیلا بعد از به‌روزرسانی سرورها در تنظیمات اینجا می‌آیند", "Mozilla countries appear here after updating servers in Settings");
        put("به‌روزرسانی سرورها", "Update servers");
        put("صفحه موزیلا روی این شبکه باز نشد — شبکه را عوض کن و دوباره تلاش کن", "Mozilla's page didn't load on this network — switch network and try again");
        put("صفحه ورود موزیلا درخواست را رد کرد — دوباره تلاش کن", "Mozilla sign-in page rejected the request — try again");
        put("حجم ۵۰ گیگ ماهانه موزیلا تمام شده", "Mozilla's 50 GB monthly data is used up");
        put("حساب‌های موزیلا", "Mozilla accounts");
        put("حجم این ماه تمام شده", "This month's data is used up");
        put("۵۰ گیگ ماهانه", "50 GB per month");
        put("حساب موزیلا حذف شد", "Mozilla account removed");
        put("حذف حساب ذخیره نشد — دوباره تلاش کن", "Removing the account didn't save — try again");
        put("حجم حساب قبلی موزیلا تمام شد — سوییچ شد به حساب بعدی", "Previous Mozilla account used up — switched to the next account");
        put("حجم ماهانه همه حساب‌های موزیلا تمام شده", "All Mozilla accounts' monthly data is used up");
        put("به سقف ۱۰ حساب رسیدی — برای افزودن، اول یکی را حذف کن", "You've reached 10 accounts — remove one to add another");
        put("حداکثر ۱۰ حساب Windscribe می‌شود اضافه کرد", "You can add at most 10 Windscribe accounts");
        put("حداکثر ۱۰ حساب موزیلا می‌شود اضافه کرد — اول یکی را حذف کن", "You can add at most 10 Mozilla accounts — remove one first");
        put("حساب — مستقیم وصل می‌شود", "accounts — connects directly");
        put(")؛ هر حساب ماهانه ۵۰ گیگ رایگان. تا ۱۰ حساب می‌شود اضافه کرد و اگر حجم یکی تمام شود، خودکار به بعدی سوییچ می‌شود. کشور از صفحه اصلی انتخاب می‌شود.", "); each account gets 50 GB free per month. Add up to 10 accounts; if one runs out, it switches to the next automatically. Pick the country on the home screen.");
        put("نشست موزیلا منقضی شده — دوباره وارد شو", "Mozilla session expired — sign in again");
        put("ورود موزیلا کامل نشد — دوباره تلاش کن", "Mozilla sign-in didn't complete — try again");
        put("ورود موزیلا کامل نشد — موزیلا این مسیر را رد کرد (406)؛ شبکه را عوض کن و دوباره تلاش کن", "Mozilla sign-in didn't complete — Mozilla refused this route (406); change network and try again");
        put("اول پروتون وصل می‌شود، بعد ورود موزیلا باز می‌شود…", "Connecting Proton first, then Mozilla sign-in opens…");
        put("پروتون وصل نشد — ورود موزیلا باز نشد؛ دوباره تلاش کن", "Proton didn't connect — Mozilla sign-in didn't open; try again");
        put("پروتون به‌موقع وصل نشد — ورود موزیلا باز نشد؛ دوباره تلاش کن", "Proton didn't connect in time — Mozilla sign-in didn't open; try again");
        put("موزیلا برای VPN توکنی نداد", "Mozilla issued no token for the VPN");
        put("موزیلا گذرنامه‌ای نفرستاد", "Mozilla sent no pass");
        put("لیست سرورهای موزیلا خوانده نشد", "Mozilla's server list couldn't be read");
        put("موزیلا سرور قابل‌استفاده‌ای منتشر نکرده", "Mozilla published no usable servers");
        put("لیست سرورهای موزیلا خالی است — یک بار بخش موزیلا در تنظیمات را باز کن", "Mozilla's server list is empty — open the Mozilla section in Settings once");
        put("هیچ سرور موزیلا مستقیم جواب نداد — لاگ پروب‌ها را ببین", "No Mozilla server answered directly — check the probe log");
        put("همه سرورهای موزیلا گذرنامه را رد کردند (407) — حجم حساب را ببین یا دوباره وارد شو", "Every Mozilla server refused the pass (407) — check your data or sign in again");
        put(" سرور موزیلا آماده است", " Mozilla servers ready");
        put(" فقط مستقیم و جدا وصل می‌شود (بدون ", " connects directly and separately only (without ");
        put(")؛ ماهانه ۵۰ گیگ رایگان.", "); 50 GB free per month.");
        put("موزیلا", "Mozilla");
        put("اسکن سرور و انتقال MASQUE", "Server scan & MASQUE transport");
        put("ایمپورت کانفیگ Windscribe", "Import Windscribe config");
        put("برای MASQUE؛ پیش‌فرض روشن", "For MASQUE; on by default");
        put("بهترین سرور پروتون خودکار", "Best Proton server, automatically");
        put("خروجی وارپ، بدون خروج دوم", "WARP exit, no second exit");
        put("خطا در ساخت حساب پروتون: ", "Error creating Proton account: ");
        put("در حال آماده‌سازی پروتون…", "Preparing Proton…");
        put("متن کامل مجوزها داخل اپ (", "The full license texts are bundled in the app (");
        put("کشوری با این نام پیدا نشد", "No country with that name");
        put("کمک به ردشدن از فیلتر SNI", "Helps bypass SNI filtering");
        put("تکه‌تکه‌کردن ClientHello", "Split the ClientHello");
        put("کد دومرحله‌ای (اگر داری)", "Two-factor code (if you have one)");
        put("برای اتصال روی دکمه بزن", "Tap to connect");
        put("در حال اتصال به پروتون…", "Connecting to Proton…");
        put("روشن — پروتون آماده است", "On — Proton is ready");
        put("پروفایل ضدسانسور فعلی: ", "Current anti-censorship profile: ");
        put("به Windscribe وارد شدی", "Signed in to Windscribe");
        put("ذخیره رمزنگاری‌شده نشد", "Encrypted save failed");
        put("پلن Pro — بدون سقف حجم", "Pro plan — unlimited data");
        put("پلن و کشورها به‌روز شد", "Plan & countries updated");
        put("در حال بازیابی اتصال…", "Restoring connection…");
        put("هنوز حسابی اضافه نشده", "No account added yet");
        put("پسورد (ذخیره نمی‌شود)", "Password (not stored)");
        put(") پیاده شده؛ زنجیره ", ") implemented; the chain ");
        put("HTTP/2 به‌جای HTTP/3", "HTTP/2 instead of HTTP/3");
        put("تغییر آیپی با پروتون", "Change IP with Proton");
        put("پسورد ذخیره نمی‌شود.", "Your password is not stored.");
        put("). حالت خودکار اول ", "). Auto mode tries ");
        put("اجازهٔ VPN داده نشد", "VPN permission denied");
        put("انتخاب دستی پروفایل", "Choose profile manually");
        put("انتخاب دستی", "Choose manually");
        put("بستن انتخاب", "Close selection");
        put("اسکن ضدسانسور", "Anti-censorship scan");
        put("در حال اسکن…", "Scanning…");
        put("اسکن شد ✓", "Scanned ✓");
        put("اول اتصال را قطع کن", "Disconnect first");
        put("01 — اتصال", "01 — Connection");
        put("02 — حساب‌ها", "02 — Accounts");
        put("03 — برنامه", "03 — App");
        put("04 — پشتیبانی", "04 — Support");
        put("لاگ تشخیصی", "Diagnostic log");
        put("مشاهده لاگ عیب‌یابی", "View diagnostic log");
        put(" کانفیگ Windscribe", " Windscribe configs");
        put("بهترین سرور خودکار", "Best server, automatically");
        put("خطا در شروع WARP: ", "Error starting WARP: ");
        put("در حال بررسی ورود…", "Checking sign-in…");
        put("ورود و افزودن حساب", "Sign in & add account");
        put("کانفیگ دستی پروتون", "Manual Proton config");
        put("خودکار (پیشنهادی)", "Auto (recommended)");
        put("درباره LIGVAN VPN", "About LIGVAN VPN");
        put("دسترسی VPN لغو شد", "VPN access revoked");
        put("ذخیره کانفیگ دستی", "Save manual config");
        put("گزینه‌های پیشرفته", "Advanced options");
        put(" سرور Windscribe", " Windscribe servers");
        put(" کانفیگ فرعی در ", " extra configs in ");
        put("برگشت به تنظیمات", "Back to Settings");
        put("ورود پروتون همین حالا در حال انجام است — صبر کن", "Proton sign-in is already running — please wait");
        put("ورود به حساب پروتون مهلتش تمام شد (", "Proton account sign-in timed out (");
        put("ورود به حساب پروتون نشد (", "Couldn't sign in to the Proton account (");
        put("خطا در ورود به حساب پروتون (", "Error signing in to the Proton account (");
        put("حساب پروتون اضافه نشده — از حساب‌های VPN وارد شو", "No Proton account added — sign in from VPN Accounts");
        put("حساب پروتون", "Proton account");
        put("حساب پولی", "Paid account");
        put("حساب رایگان", "Free account");
        put("حساب آماده است", "accounts ready");
        put("در حال استفاده", "in use");
        put("هنوز حسابی اضافه نشده", "No account added yet");
        put("نام کاربری یا ایمیل Proton", "Proton username or email");
        put("ورود دوباره", "Sign in again");
        put("استفاده از این حساب", "Use this account");
        put("حذف حساب پروتون", "Remove Proton account");
        put("حساب پروتون حذف شد", "Proton account removed");
        put("حذف حساب پروتون نشد", "Couldn't remove the Proton account");
        put("حساب پروتون اضافه شد", "Proton account added");
        put("نام کاربری و پسورد را وارد کن", "Enter username and password");
        put("در حال ورود به حساب پروتون…", "Signing in to Proton…");
        put("کد دومرحله‌ای را وارد کن و دوباره بزن", "Enter the two-factor code and try again");
        put("این حساب فقط کلید امنیتی دارد و فعلاً اینجا وارد نمی‌شود", "This account is security-key only and can't sign in here yet");
        put("حساب پروتون فعال است — کشور از صفحه اصلی انتخاب می‌شود", "Proton account is active — pick the country on the home screen");
        put("با حساب پولی ", "With a paid ");
        put(" سرورهای پولی حسابت باز می‌شود. حساب مهمان سر جایش می‌ماند و پسورد نه ارسال می‌شود نه ذخیره.", " account its paid servers unlock. The guest account stays untouched, and the password is neither sent nor stored.");
        put("حساب‌های VPN", "VPN Accounts");
        put("تنظیمات WARP", "WARP Settings");
        put("برگشت به تنظیمات WARP", "Back to WARP Settings");
        put("تغییر آیپی خاموش", "Change IP off");
        put("تغییر آیپی روشن", "Change IP on");
        put("تغییر آیپی روشن، پروتون ساخته نشده", "Change IP on, Proton not created yet");
        put("برگشت به حساب‌های VPN", "Back to VPN Accounts");
        put("Windscribe و Mozilla آماده‌اند", "Windscribe and Mozilla are ready");
        put("Windscribe آماده است", "Windscribe is ready");
        put("Mozilla آماده است", "Mozilla is ready");
        put("بستن انتخاب دستی", "Close manual selection");
        put("حسابی اضافه نشده", "No account added");
        put("روشن — Windscribe آماده است", "On — Windscribe is ready");
        put("Windscribe — حسابی اضافه نشده", "Windscribe — no account added");
        put("ساخت مجدد پروتون", "Re-create Proton");
        put(" کشور ذخیره شده", " countries saved");
        put(" — حجم تمام شده", " — data used up");
        put(") — لاگ را ببین", ") — check the log");
        put("Proton (مستقیم)", "Proton (direct)");
        put("امن، سریع، آزاد", "Secure, fast, free");
        put("بدون تغییر آیپی", "No IP change");
        put("تست انجام نشد: ", "Test didn't run: ");
        put("تلاش با MASQUE…", "Trying MASQUE…");
        put("تنظیمات پیشرفته", "Advanced settings");
        put("سرور Windscribe", "Windscribe server");
        put("مستقیم و جدا • ", "Direct & separate • ");
        put("پازل Windscribe", "Windscribe puzzle");
        put("پروتون ساخته شد", "Proton created");
        put("پل TUN شروع نشد", "TUN bridge didn't start");
        put("خودکار با سیستم", "Auto (system)");
        put("حالت اسکن سرور", "Server scan mode");
        put("دکمه اتصال VPN", "VPN connect button");
        // Home Phase 1 (HA-01/07/24/26/32/41/83/84) strings.
        put("اتصال VPN", "Connect VPN");
        put("قطع اتصال VPN", "Disconnect VPN");
        put("لغو اتصال VPN", "Cancel VPN connection");
        put("متصل است", "CONNECTED");
        put("اتصال برقرار نشد", "Connection failed");
        put("برای اتصال بزن", "TAP TO CONNECT");
        put("اتصال برقرار نشد. دوباره تلاش کن یا پروتکل را عوض کن", "Connection failed. Try again or change the protocol");
        put("برای تلاش دوباره روی دکمه بزن", "Tap the button to try again");
        put("مدت اتصال ", "Connected for ");
        put("مدت نشست", "SESSION TIME");
        put("رمزنگاری‌شده • امن • خصوصی", "SECURE TUNNEL \u00B7 ENCRYPTED");
        put("نشانی آی‌پی", "IP ADDRESS");
        put("اعلان‌ها", "Notifications");
        put("اعلان‌ها فعال است", "Notifications are on");
        put("نمایش سرعت در نوار وضعیت", "Show speed in status bar");
        put("سرعت دانلود و آپلود هنگام اتصال روی اعلان و نوار وضعیت نشان داده می‌شود", "Download and upload speed shown in the notification and status bar while connected");
        put("اجازهٔ اعلان داده نشده؛ اول اجازهٔ اعلان را بده تا سرعت نمایش داده شود", "Notification permission not granted; allow notifications first so speed can be shown");
        put("باز کردن برنامه", "Open app");
        put("مکان فعلی: ", "Current location: ");
        put("برای تغییر ضربه بزنید", "Tap to change");
        put("دانلود: بدون داده", "Download: no data");
        put("آپلود: بدون داده", "Upload: no data");
        // v2.49 bottom card: average speed + session volume.
        put("میانگین سرعت", "AVERAGE SPEED");
        put("حجم مصرفی", "DATA USED");
        put("میانگین سرعت: بدون داده", "Average speed: no data");
        put("حجم مصرفی: بدون داده", "Data used: no data");
        put("حجم مصرفی: ", "Data used: ");
        put("گیگابایت", "GB");
        put("بایت", "B");
        put("مگابایت بر ثانیه", "megabytes per second");
        put("کیلوبایت بر ثانیه", "kilobytes per second");
        put("بایت بر ثانیه", "bytes per second");
        put("تم روشن است", "Light theme");
        put("تم تاریک است", "Dark theme");
        put("پروفایل حذف شد", "Profile deleted");
        put("proton پروتون", "proton Proton");
        put("آفریقای جنوبی", "South Africa");
        put("بدون خروج دوم", "No second exit");
        put("تلاش با Gool…", "Trying Gool…");
        put("خودکار — اول ", "Auto — ");
        put("در حال اتصال…", "Connecting…");
        put("پروتون مستقیم", "Proton direct");
        put("همیشه انگلیسی", "Always English");
        put(") همراه است.", ") is included.");
        put("بدون سقف حجم", "Unlimited data");
        put("جستجوی کشور…", "Search countries…");
        put("در حال تست… ", "Testing… ");
        put("مستقیم و جدا", "Direct & separate");
        put("پروتکل اتصال", "Connection protocol");
        put("گیگ مصرف شده", "GB used");
        put("در حال اتصال", "connecting");
        put(" بعد پروتون", ", then Proton");
        put(" وصل می‌شم…", " — connecting…");
        put("[app] خطا: ", "[app] error: ");
        put("افزودن حساب", "Add account");
        put("انتخاب مکان", "Choose location");
        put("به‌روزرسانی", "Refresh");
        put("خطا در ورود", "Sign-in error");
        put("در حال تست…", "Testing…");
        put("ذخیره نشد: ", "Couldn't save: ");
        put("ساخت پروتون", "Create Proton");
        put("ساخت دوباره پروتون", "Re-create Proton");
        put("حذف پروتون", "Delete Proton");
        put("پروتون چجوری وصل شه", "How should Proton connect");
        put("اول WARP، بعد پروتون", "WARP first, then Proton");
        put("در حال آماده‌سازی مسیر اتصال…", "Preparing the connection route…");
        put("در حال ساخت نشست امن…", "Creating a secure session…");
        put("در حال ساخت حساب مهمان…", "Creating the guest account…");
        put("در انتظار تأیید پازل…", "Waiting for puzzle verification…");
        put("در حال گرفتن تنظیمات پروتون…", "Fetching Proton settings…");
        put("در حال گرفتن فهرست سرورها…", "Fetching the server list…");
        put("تلاش دوباره با مسیر مستقیم…", "Retrying with a direct route…");
        put("تلاش دوباره با نشست تازه…", "Retrying with a fresh session…");
        put("در حال ساخت پروتون…", "Creating Proton…");
        put("در حال حذف پروتون…", "Deleting Proton…");
        put("سرور پروتون", "Proton server");
        put("پورت داخلی ", "Local port ");
        put("همیشه فارسی", "Always Persian");
        put(" انتخاب شد", " selected");
        put("WARP برای ", "WARP for ");
        put("تغییر آیپی", "Change IP");
        put("تغییر مکان", "Change location");
        put("متصل شد • ", "Connected • ");
        put("پلن رایگان", "Free plan");
        put("پروفایل‌ها", "profiles");
        put("نام کاربری", "username");
        put(" — حساب: ", " — account: ");
        put(" • خودکار", " • Auto");
        put(") — مجوز ", ") — license ");
        put("اتصال نشد", "Couldn't connect");
        put("بلغارستان", "Bulgaria");
        put("تونل روی ", "Tunnel over ");
        put("ضدسانسور ", "Anti-censorship ");
        put("قطع اتصال", "Disconnect");
        put("لغو تأیید", "Cancel verification");
        put("پاسخ پازل", "Puzzle answer");
        put("پروتون • ", "Proton • ");
        put("کره جنوبی", "South Korea");
        put("گیگ مانده", "GB left");
        put("کانفیگ‌ها", "configs");
        put("متصل نیست", "not connected");
        put("صفحه اصلی", "home screen");
        put(" — مجوز ", " — license ");
        put("آرژانتین", "Argentina");
        put("استرالیا", "Australia");
        put("انگلستان", "United Kingdom");
        put("بستن فرم", "Close form");
        put("تم تاریک", "Dark theme");
        put("حذف کشور", "Remove country");
        put("ذخیره شد", "Saved");
        put("فقط WARP", "WARP only");
        put("مجارستان", "Hungary");
        put("نیوزیلند", "New Zealand");
        put("پاک‌کردن", "Clear");
        put("پروفایل ", "Profile ");
        put("پیشنهادی", "Recommended");
        put("کشورهای ", "Countries for ");
        put("ثانیه‌ها", "seconds");
        put("دقیقه‌ها", "minutes");
        put("کیلوبایت", "KB");
        put(" ثانیه)", "s)");
        put("اسرائیل", "Israel");
        put("اسلواکی", "Slovakia");
        put("اسلوونی", "Slovenia");
        put("اسپانیا", "Spain");
        put("اوکراین", "Ukraine");
        put("ایتالیا", "Italy");
        put("بعد از ", "After ");
        put("تم روشن", "Light theme");
        put("تنظیمات", "Settings");
        put("WARP آیپی را عوض نمی‌کند؛ ارائه‌دهنده‌ها کشور خروجی را عوض می‌کنند",
                "WARP keeps your IP; providers change the exit country");
        put("بستن انتخاب مکان", "Close location picker");
        put("ارائه‌دهنده", "Provider");
        put("رفتن به تنظیمات", "Go to Settings");
        put("دانمارک", "Denmark");
        put("سنگاپور", "Singapore");
        put("صربستان", "Serbia");
        put("قطع است", "OFFLINE");
        put("لیتوانی", "Lithuania");
        put("متصل شد", "Connected");
        put("متصل — ", "Connected — ");
        put("مکان‌ها", "Locations");
        put("کشور خروجی را انتخاب کن", "Choose your exit country");
        put("پاک کردن جستجو", "Clear search");
        put("هنگ‌کنگ", "Hong Kong");
        put("پلن Pro", "Pro plan");
        put("کپی لاگ", "Copy log");
        put("مرحله: باز کردن صفحه ورود", "Stage: opening sign-in page");
        put("مرحله: صفحه ورود باز شد", "Stage: sign-in page open");
        put("مرحله: ایمیل", "Stage: email");
        put("مرحله: رمز عبور", "Stage: password");
        put("مرحله: پاسخ مرورگر موزیلا", "Stage: Mozilla browser reply");
        put("مرحله: کد ورود رسید — گرفتن توکن", "Stage: code received — getting token");
        put("مرحله: تلاش با روش دوم ورود", "Stage: trying second sign-in method");
        put("مرحله: تلاش با ورود ساده موزیلا", "Stage: trying plain Mozilla sign-in");
        put("لاگ کپی شد", "Log copied");
        put("انگلیسی", "English");
        put("سرورهای", "servers");
        put("مگابایت", "MB");
        put("پروفایل", "profile");
        put("اینترنت", "internet");
        put("غیرفعال", "inactive");
        put(" ثانیه", "s");
        put("(بدون ", "(without ");
        put("آمریکا", "United States");
        put("استونی", "Estonia");
        put("امارات", "UAE");
        put("ایرلند", "Ireland");
        put("ایسلند", "Iceland");
        put("حذف شد", "Deleted");
        put("خودکار", "Auto");
        put("دانلود", "Download");
        put("رایگان", "Free");
        put("رومانی", "Romania");
        put("فرانسه", "France");
        put("فنلاند", "Finland");
        put("قطع شد", "Disconnected");
        put("لهستان", "Poland");
        put("متعادل", "Balanced");
        put("مستقیم", "Direct");
        put("نیجریه", "Nigeria");
        put("ساخته‌شده توسط حجت و علیرضا", "Made by Hojjat and Alireza");
        put("هسته: ", "Core: ");
        put("پرتغال", "Portugal");
        put("پروتون", "Proton");
        put("کانادا", "Canada");
        put("کرواسی", "Croatia");
        put("کلمبیا", "Colombia");
        put("کپی شد", "Copied");
        put("خروج محلی ذخیره نشد — دوباره تلاش کن", "Local sign-out could not be saved — try again");
        put("کپی شد — لاگ ممکن است آی‌پی خروجی داشته باشد، با احتیاط بفرست", "Copied — the log may contain exit IPs, share with care");
        put("سرورها", "servers");
        put("کشورها", "countries");
        put("حجم‌ها", "data");
        put("کانفیگ", "config");
        put("دوباره", "again");
        put("ناموفق", "failed");
        put("پروتکل", "protocol");
        put("انتخاب", "selection");
        put(" سرور", " servers");
        put("آلمان", "Germany");
        put("آماده", "Ready");
        put("آپلود", "Upload");
        put("اتریش", "Austria");
        put("اتصال", "Connection");
        put("ارسال", "Submit");
        put("ایران", "Iran");
        put("برزیل", "Brazil");
        put("بلژیک", "Belgium");
        put("ترکیه", "Turkey");
        put("خاموش", "Off");
        put("خطا: ", "Error: ");
        put("سوئیس", "Switzerland");
        put("لتونی", "Latvia");
        put("مکزیک", "Mexico");
        put("یونان", "Greece");
        put("فارسی", "Persian");
        put("دقیقه", "minute");
        put("پسورد", "password");
        put("لطفاً", "please");
        put("ذخیره", "save");
        put(" از ", " of ");
        put(" با ", " with ");
        put("اول ", "First ");
        put("خانه", "Home");
        put("سریع", "Fast");
        put("سوئد", "Sweden");
        put("شیلی", "Chile");
        put("فقط ", "Only ");
        put("متصل", "Connected");
        put("نروژ", "Norway");
        put("هلند", "Netherlands");
        put("ژاپن", "Japan");
        put("کامل", "Thorough");
        put("زبان", "Language");
        put("ساعت", "hour");
        put("حساب", "account");
        put("کشور", "country");
        put("سرور", "server");
        put("شبکه", "network");
        put("گوشی", "phone");
        put("بستن", "close");
        put("روشن", "On");
        put("فعال", "active");
        put("موفق", "successful");
        put("تستش", "test it");
        put("سرعت", "speed");
        put("مسیر", "route");
        put("مکان", "location");
        put("لیست", "list");
        put("ورود", "sign-in");
        put("با ", "With ");
        put("حذف", "Delete");
        put("خطا", "Error");
        put("لغو", "Cancel");
        put("تلاش مجدد", "Retry");
        put("مصر", "Egypt");
        put("همه", "All");
        put("هند", "India");
        put("پرو", "Peru");
        put("پل ", "Bridge ");
        put("گیگ", "GB");
        put("تست", "test");
        put("تست پینگ و سرعت", "Ping and speed test");
        put("تست پینگ", "Test ping");
        put("تست پینگ این ارائه‌دهنده", "Test this provider's ping");
        put("فقط پینگ — سرعت اندازه‌گیری نشد", "Ping only — speed not measured");
        put("IKEv2 پینگ ندارد — هندشیک AmneziaWG", "IKEv2 has no ping — AmneziaWG handshake");
        put("سرعت واقعی", "Real speed");
        put("تست سرعت جواب نداد — فقط پینگ", "Speed test got no steady data — ping only");
        put("WARP تست وسط کار متوقف شد — دوباره تلاش کن", "WARP test stopped mid-run — try again");
        put("اول WireGuard UDP، بعد AmneziaWG خودکار، TCP فقط آخرین راه", "WireGuard UDP first, then AmneziaWG auto-pick, TCP last resort only");
        put("خودکار: WireGuard UDP، بعد AmneziaWG، TCP آخرین راه", "Auto: WireGuard UDP, then AmneziaWG, TCP last");
        put("ارائه‌دهنده و کشور خروجی را انتخاب کن", "Pick a provider and exit country");
        put("پینگ واقعی اندازه‌گیری می‌شود؛ بدون جواب یعنی —", "Ping is really measured; no answer shows —");
        put("انتخاب WARP", "Select WARP");
        put("فعلی", "Current");
        put("بدون جواب", "No answer");
        put("تست نشده", "Not tested");
        put("انتخاب‌شده", "Selected");
        put("کشوری پیدا نشد", "No country found");
        put("نام یا کد کشور را جور دیگری بنویس", "Try another country name or code");
        // v2.21 country -> servers tree.
        put("جستجوی کشور یا سرور…", "Search countries or servers…");
        put("کشور یا سروری پیدا نشد", "No country or server found");
        put("نام کشور یا سرور را جور دیگری بنویس", "Try another country or server name");
        put("نمایش سرورهای این کشور", "Show this country's servers");
        put("بستن سرورهای این کشور", "Hide this country's servers");
        put("ارائه‌دهنده، کشور و سرور خروجی را انتخاب کن", "Pick a provider, country and exit server");
        put("بار ", "load ");
        put("٪", "%");
        put("آسیا و اقیانوسیه", "Asia-Pacific");
        put("آفریقا", "Africa");
        put("خاورمیانه", "Middle East");
        put("اروپا", "Europe");
        put(" کانفیگ", " configs");
        put("اول با این سرویس وصل شو، بعد تست کن", "Connect with this service first, then test");
        put("پینگ", "Ping");
        put("تست جواب نداد", "Test got no reply");
        put("جواب داد", "answered");
        put("سریع‌ترین", "fastest");
        put("سروری برای تست نیست — اول حساب را در تنظیمات کامل کن", "No server to test — finish the account in Settings first");
        put("تست مهلتش تمام شد — دوباره تلاش کن", "The test timed out — try again");
        put("حجم", "data");
        put("چک", "Czechia");
        put("زنجیره", "chain");
        put("مجوز", "license");
        put("پارامتر S3/S4 دارد که این هسته پشتیبانی نمی‌کند", "has S3/S4 parameters this core does not support");
        put("هدر بازه‌ای دارد که این هسته پشتیبانی نمی‌کند", "has ranged headers this core does not support");
        put("پارامتر منفی دارد", "has a negative parameter");
        put("بازه جانک معتبر ندارد", "has an invalid junk range");
        put("تزریق جانک نامعتبر دارد", "has an invalid junk injection");
        put("پاسخ پروفایل‌های ضدسانسور Windscribe خوانده نشد", "Couldn't read Windscribe anti-censorship profiles response");
        put("Windscribe پروفایل ضدسانسوری نداد", "Windscribe returned no anti-censorship profiles");
        put("نشست Windscribe نیست — اول از تنظیمات وارد شو", "No Windscribe session — sign in from Settings first");
        put("نشست Windscribe نیست — از تنظیمات وارد شو", "No Windscribe session — sign in from Settings");
        put("برای کشور ", "has no WireGuard server for country ");
        put("سرور WireGuard در پلن تو ندارد", "in your plan");
        put("سروری در پلن تو ندارد", "in your plan");
        put("سرور رایگان اروپایی پروتون الان در دسترس نیست — یک کشور را دستی انتخاب کن یا کمی بعد دوباره بزن", "No free European Proton server is available right now — pick a country manually or try again shortly");
        put("پروتون مستقیم روی این شبکه جواب نداد (UDP مستقیم بسته است) — مسیر «بعد از WARP» را انتخاب کن", "Proton direct didn't work on this network (direct UDP is blocked) — choose the “After WARP” route");
        put("پروتون وصل نشد — همه سرورهای کاندیدا ناموفق بودند: ", "Proton didn't connect — all candidate servers failed: ");
        put("به سرور Windscribe نرسیدیم (", "Couldn't reach the Windscribe server (");
        put(") — VPN دیگری روی گوشی فعال است؟ خاموشش کن و دوباره بزن", ") — is another VPN active on the phone? Turn it off and try again");
        put("نام کاربری یا پسورد Windscribe قبول نشد (نام کاربری لازم است، نه ایمیل)", "Windscribe username or password was rejected (username is required, not email)");
        put("Windscribe موقتاً محدودت کرده — چند دقیقه صبر کن؛ تلاش تکراری بدترش می‌کند", "Windscribe has temporarily rate-limited you — wait a few minutes; repeated attempts make it worse");
        put("پازل قبول نشد — دوباره وارد شو و پازل تازه را حل کن", "Puzzle was rejected — sign in again and solve the new puzzle");
        put("تلاش‌های ورود ناموفق زیاد شده — مدتی صبر کن و بعد دوباره بزن", "Too many failed sign-in attempts — wait a while, then try again");
        put("نشست ذخیره‌شده Windscribe دیگر معتبر نیست — دوباره وارد شو", "Saved Windscribe session is no longer valid — sign in again");
        put("این حساب تأیید دومرحله‌ای دارد — کد برنامه احراز هویت را وارد کن و دوباره وارد شو", "This account has two-factor authentication — enter the authenticator code and sign in again");
        put("کد دومرحله‌ای قبول نشد — کد تازه را وارد کن و دوباره وارد شو", "Two-factor code was rejected — enter a fresh code and sign in again");
        put("Windscribe این حساب را غیرفعال کرده است: ", "Windscribe has disabled this account: ");
        put("Windscribe رد کرد (", "Windscribe rejected it (");
        put(" (کد ", " (code ");
        put("Windscribe این حساب را غیرفعال کرده و همه سرورها ردش می‌کنند", "Windscribe has disabled this account and all servers reject it");
        put("اشتراک Pro این حساب تمام شده و سرورها ردش می‌کنند", "This account's Pro subscription has ended and servers reject it");
        put("حجم رایگان این ماه تمام شده و سرورها تا ریست ماهانه ردش می‌کنند", "This month's free data is used up and servers reject it until the monthly reset");
        put("مرحله دریافت توکن ورود: ", "Sign-in token step: ");
        put("Windscribe توکن ورود نداد", "Windscribe returned no sign-in token");
        put("مرحله ثبت ورود: ", "Sign-in registration step: ");
        put("Windscribe ورود را قبول کرد ولی نشست نداد", "Windscribe accepted the sign-in but returned no session");
        put("Windscribe درباره این حساب چیزی نگفت", "Windscribe said nothing about this account");
        put("Windscribe اعتبار پروکسی نداد", "Windscribe returned no proxy credentials");
        put("لیست سرور Windscribe پاسخ ", "Windscribe server list responded ");
        put("لیست سرور Windscribe خوانده نشد", "Couldn't read the Windscribe server list");
        put("لیست سرور Windscribe خالی بود", "Windscribe server list was empty");
        put("نشست Windscribe ذخیره‌ست و لازم نیست دوباره وارد شی؛ ولی API مستقیم جواب نداد و کش سرورها هنوز ساخته نشده — یک بار بخش Windscribe در تنظیمات را باز کن تا سرورها ذخیره شوند، بعد دوباره وصل شو (", "Your Windscribe session is saved and you don't need to sign in again; but the API didn't answer directly and the server cache isn't built yet — open the Windscribe section in Settings once so servers get saved, then connect again (");
        put("همه سرورهای Windscribe اعتبار را رد کردند (407) — پلن/حجم حساب را در تنظیمات ببین یا دوباره وارد شو", "All Windscribe servers rejected the credentials (407) — check the account plan/data in Settings or sign in again");
        put("هیچ سرور Windscribe مستقیم جواب نداد — لاگ پروب‌ها را ببین", "No Windscribe server answered directly — check the probe log");
        put("کلید WireGuard ذخیره‌شده خوانده نشد", "Couldn't read the saved WireGuard key");
        put("پاسخ ثبت کلید Windscribe خوانده نشد", "Couldn't read the Windscribe key registration response");
        put("بدون توضیح", "no explanation");
        put("Windscribe ثبت کلید WireGuard را رد کرد (", "Windscribe rejected the WireGuard key registration (");
        put("Windscribe در پاسخ ثبت کلید، کانفیگی نداد", "Windscribe returned no config in the key registration response");
        put("Windscribe کلید اشتراکی WireGuard معتبر نداد", "Windscribe returned no valid WireGuard preshared key");
        put("Windscribe بازه آدرس WireGuard نداد", "Windscribe returned no WireGuard address range");
        put("ثبت کلید WireGuard به Windscribe نرسید: ", "WireGuard key registration didn't reach Windscribe: ");
        put("کلید عمومی WireGuard معتبر نیست", "Invalid WireGuard public key");
        put("بازه آدرس IPv4 برای WireGuard پیدا نشد", "No IPv4 address range found for WireGuard");
        put("لیست سرور WireGuard خوانده نشد", "Couldn't read the WireGuard server list");
        put("در لیست سرور Windscribe سرور WireGuard پیدا نشد", "No WireGuard server found in the Windscribe server list");
        put("کلید WireGuard معتبر نیست", "Invalid WireGuard key");
        put("هیچ سرور WireGuard مستقیم جواب نداد (هندشیک UDP رد شد یا شبکه UDP را بسته)", "No WireGuard server answered directly (UDP handshake was rejected or the network blocks UDP)");
        put("WireGuard وصل شد ولی ترافیک رد نشد: ", "WireGuard connected but no traffic passed: ");
        put("UnblockWgParams پاسخ ", "UnblockWgParams responded ");
        put("پروفایل ضدسانسور ", "Anti-censorship profile ");
        put("پروب", "probe");
        put("هندشیک", "handshake");
        put(" داد", "");
        // Routing / split tunnel (v1.98)
        put("مسیریابی", "Routing");
        put("برگشت به مسیریابی", "Back to Routing");
        put("به‌جز این‌ها", "Except these");
        put("فقط این‌ها", "Only these");
        put("تقسیم ترافیک", "Split traffic");
        put("همه ترافیک از VPN رد می‌شود", "All traffic goes through the VPN");
        put("همه‌چیز از VPN رد می‌شود، به‌جز برنامه‌ها و سایت‌های انتخاب‌شده", "Everything goes through the VPN except the selected apps and sites");
        put("فقط برنامه‌ها و سایت‌های انتخاب‌شده از VPN رد می‌شوند؛ بقیه مستقیم می‌رود", "Only the selected apps and sites go through the VPN; the rest goes direct");
        put("همیشه روشن", "Always-on");
        put("در تنظیمات VPN اندروید، LIGVAN را باز کن و «همیشه روشن» را فعال کن تا اتصال خودش برگردد", "In Android's VPN settings, open LIGVAN and turn on “Always-on” so the connection comes back by itself");
        put("تنظیمات VPN باز نشد", "Couldn't open VPN settings");
        put("دسترسی به شبکه محلی", "Reach local network");
        put("مودم، پرینتر و دستگاه‌های شبکه خانه مستقیم در دسترس می‌مانند", "Your modem, printer and home-network devices stay reachable directly");
        put("سایت‌ها و برنامه‌های ایرانی", "Iranian sites & apps");
        put("سایت‌های ایرانی و برنامه‌های ایرانی شناخته‌شده جدا مسیریابی می‌شوند", "Iranian sites and known Iranian apps are routed separately");
        put("برنامه‌ها", "Apps");
        put("سایت‌ها و آدرس‌ها", "Sites & addresses");
        put("برنامه‌ای انتخاب نشده", "No apps selected");
        put(" برنامه انتخاب شده", " apps selected");
        put("سایتی وارد نشده", "No sites entered");
        put(" مورد وارد شده", " entries");
        put("با «به‌جز این‌ها» این برنامه‌ها بیرون VPN می‌مانند؛ با «فقط این‌ها» تنها همین‌ها داخل VPN هستند", "With “Except these” these apps stay outside the VPN; with “Only these” they are the only ones inside it");
        put("جستجوی برنامه…", "Search apps…");
        put("در حال بارگذاری برنامه‌ها…", "Loading apps…");
        put("در حال بارگذاری…", "Loading…");
        put("برنامه‌ای پیدا نشد", "No apps found");
        put("ایرانی", "Iranian");
        put("هر خط یک مورد: دامنه، آیپی یا بازه — مثل example.com یا 1.2.3.0/24", "One entry per line: a domain, IP or range — e.g. example.com or 1.2.3.0/24");
        put("ذخیره سایت‌ها", "Save sites");
        put("این مورد معتبر نیست: ", "This entry isn't valid: ");
        put("تعداد موردها خیلی زیاد است", "Too many entries");
        put("هیچ‌کدام از برنامه‌های انتخاب‌شده نصب نیستند — از تنظیمات مسیریابی دوباره انتخاب کن", "None of the selected apps are installed — pick again in Routing settings");
        put("هستهٔ مسیریابی متوقف شد — لاگ را ببین", "The routing core stopped — check the log");
        put("هستهٔ مسیریابی بالا نیامد — لاگ را ببین", "The routing core didn't come up — check the log");
        put("سرورهای پولی پروتون", "Proton paid servers");
        put("حساب مهمان می‌ماند", "Guest account stays");
        put("پسورد ذخیره نمی‌شود", "Password not stored");
        put("اتصال مستقیم و جدا", "Direct, separate connection");
        put("۵۰ گیگ/ماه", "50 GB/month");
        put("تا ۱۰ اکانت", "Up to 10 accounts");
        put("تعویض خودکار", "Auto-switch");
        put("فقط وب (۸۰/۴۴۳)", "Web only (80/443)");
        put("در حال اتصال IKEv2 به Windscribe…", "Connecting IKEv2 to Windscribe…");
        put("متصل — Windscribe (IKEv2)", "Connected — Windscribe (IKEv2)");
        put("اتصال IKEv2 قطع شد", "IKEv2 connection dropped");
        put("اول IKEv2، بعد AmneziaWG خودکار، TCP فقط آخرین راه", "IKEv2 first, then AmneziaWG auto, TCP only as last resort");
        put("IKEv2 داخلی اندروید روی UDP 500 و 4500؛ مسیریابی و پینگ سرور در این حالت نیست", "Built-in Android IKEv2 on UDP 500/4500; routing and server ping do not apply here");
        put("خودکار: IKEv2، بعد AmneziaWG، TCP آخرین راه", "Auto: IKEv2, then AmneziaWG, TCP last");
        put("IKEv2 داخلی اندروید ۱۱ به بالا می‌خواهد", "Built-in IKEv2 needs Android 11+");
        put("این گوشی تونل IPsec داخلی ندارد", "This phone has no built-in IPsec tunnel");
        put("پروفایل IKEv2 از Windscribe گرفته نشد", "Could not fetch the IKEv2 profile from Windscribe");
        put("پروفایل IKEv2 ناقص برگشت", "IKEv2 profile came back incomplete");
        put("VpnManager روی این گوشی نیست", "No VpnManager on this phone");
        put("اجازه IKEv2 را در پنجره سیستم تأیید کن و دوباره وصل شو", "Approve IKEv2 in the system dialog, then connect again");
        put("IKEv2 بالا نیامد (۳۵ ثانیه) — لاگ سیستم/سرور را ببین", "IKEv2 did not come up (35s) — check the system/server log");
        put("IKEv2 خطا: ", "IKEv2 error: ");
        put("IKEv2 لغو شد", "IKEv2 cancelled");
        put("IKEv2 احراز نشد (", "IKEv2 authentication failed (");
        put("IKEv2 احراز نشد — لاگ را بفرست",
                "IKEv2 authentication failed — send the log");
        put("برای IKEv2 گیت‌وی پیدا نشد", "No IKEv2 gateway found");
        put("لاگ را بفرست تا علت دقیق معلوم شود", "send the log so the exact cause is clear");
        put("پروفایل ضدسانسور: خودکار", "Anti-censorship profile: Auto");
        put("پروفایل ضدسانسور: ", "Anti-censorship profile: ");
        put("هر خط یک مورد: دامنه، آیپی یا بازه", "One entry per line: domain, IP or range");
        put("حساب رایگان هم قبول است؛ پسورد ذخیره نمی‌شود", "Free accounts work too; password is not stored");
        put("اجازهٔ اعلان داده نشده", "Notification permission not granted");
        put("روشن — ساخته نشده", "On — not created yet");
        put("استفاده‌شده", "Used");
        put("باقی‌مانده", "Remaining");
        put("از", "of");
        put("گیگ", "GB");
        put("ریست: ", "Resets: ");
        put("حجم نامشخص — برای به‌روزرسانی باز کن", "Quota unknown yet");
        for (Map.Entry<String, String> e : MAP.entrySet()) {
            NORM_MAP.put(normalize(e.getKey()), e.getValue());
        }
        PHRASES.addAll(NORM_MAP.entrySet());
        Collections.sort(PHRASES, new Comparator<Map.Entry<String, String>>() {
            @Override public int compare(Map.Entry<String, String> a,
                                         Map.Entry<String, String> b) {
                return b.getKey().length() - a.getKey().length();
            }
        });
    }
}
