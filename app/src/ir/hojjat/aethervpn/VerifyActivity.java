package ir.hojjat.aethervpn;

import android.app.Activity;
import android.os.Bundle;
import android.view.Gravity;
import android.webkit.JavascriptInterface;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;
import android.widget.Button;
import android.widget.LinearLayout;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileWriter;
import org.json.JSONObject;

/** Official Proton human-verification page. The user solves the puzzle;
 *  the success token is handed to the chain core via a private file and
 *  never logged. */
public class VerifyActivity extends Activity {
    private static final java.util.concurrent.atomic.AtomicBoolean
            ACTIVE = new java.util.concurrent.atomic.AtomicBoolean(false);
    private boolean done = false;
    private LoopbackProxy pageProxy;
    private WebView webView;
    private volatile String currentHost = "";
    private File stateDir;

    /** Guest (proton/) or account (proton-account/) HV files; the
     *  extra is accepted only inside the app private files dir. */
    private File resolveStateDir() {
        try {
            String extra = getIntent() == null ? null
                    : getIntent().getStringExtra("stateDir");
            if (extra != null && !extra.isEmpty()) {
                File dir = new File(extra).getCanonicalFile();
                File base = getFilesDir().getCanonicalFile();
                if (dir.getPath().startsWith(base.getPath() + File.separator)) {
                    return dir;
                }
            }
        } catch (Throwable ignored) {}
        return ProtonHelper.stateDir(this);
    }

    static boolean allowedVerifyUrl(String url) {
        try {
            java.net.URI u = new java.net.URI(url);
            String host = u.getHost() == null ? ""
                    : u.getHost().toLowerCase(java.util.Locale.US);
            return "https".equalsIgnoreCase(u.getScheme())
                    && (host.equals("verify.proton.me")
                    || host.endsWith(".proton.me")
                    || host.equals("proton.me"));
        } catch (Throwable t) {
            return false;
        }
    }

    @Override
    protected void onCreate(Bundle saved) {
        super.onCreate(saved);
        if (!ACTIVE.compareAndSet(false, true)) {
            finish();
            return;
        }
        Ui.initTheme(this);
        stateDir = resolveStateDir();
        String url = "";
        try {
            File f = new File(stateDir, "verify-url.txt");
            FileInputStream in = new FileInputStream(f);
            byte[] buf = new byte[(int) f.length()];
            in.read(buf);
            in.close();
            url = new String(buf, "UTF-8").trim();
        } catch (Throwable ignored) {}

        LinearLayout col = new LinearLayout(this);
        col.setOrientation(LinearLayout.VERTICAL);
        col.setLayoutDirection(I18n.dir());
        col.setBackgroundColor(Ui.BG);
        Ui.applyInsets(col);

        Button cancel = new Button(this);
        cancel.setText(I18n.tr("لغو تأیید"));
        cancel.setTextColor(Ui.TEXT);
        cancel.setAllCaps(false);
        cancel.setTypeface(Ui.font(this, true));
        cancel.setBackground(Ui.rounded(Ui.SURFACE, Ui.OUTLINE, 999, this));
        LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT);
        clp.gravity = Gravity.END;
        clp.topMargin = Ui.dp(this, 12);
        clp.setMarginEnd(Ui.dp(this, 12));
        cancel.setLayoutParams(clp);
        cancel.setOnClickListener(new android.view.View.OnClickListener() {
            @Override public void onClick(android.view.View v) { finishWith(null, null, true); }
        });
        col.addView(cancel);

        if (!allowedVerifyUrl(url)) {
            State.log("[app] verify url rejected (empty or non-Proton host)");
            finishWith(null, null, true);
            return;
        }
        WebView web = new WebView(this);
        webView = web;
        WebSettings ws = web.getSettings();
        ws.setJavaScriptEnabled(true);
        ws.setDomStorageEnabled(true);
        ws.setMixedContentMode(WebSettings.MIXED_CONTENT_NEVER_ALLOW);
        final String fontCss = vazirCss();
        web.setWebViewClient(new WebViewClient() {
            @Override public void onPageFinished(WebView view, String u) {
                if (!fontCss.isEmpty()) {
                    view.evaluateJavascript(
                        "(function(){var s=document.createElement('style');"
                        + "s.innerHTML=" + org.json.JSONObject.quote(fontCss) + ";"
                        + "document.head.appendChild(s);})()", null);
                }
            }
        });
        web.addJavascriptInterface(new Object() {
            @JavascriptInterface
            public void dispatch(String message) {
                if (!currentHost.equals("verify.proton.me")
                        && !currentHost.endsWith(".proton.me")) {
                    State.log("[app] verify bridge rejected origin host="
                            + currentHost);
                    return;
                }
                try {
                    JSONObject o = new JSONObject(message);
                    if ("HUMAN_VERIFICATION_SUCCESS".equals(o.optString("type"))) {
                        JSONObject payload = o.optJSONObject("payload");
                        if (payload != null) {
                            finishWith(payload.optString("token"),
                                    payload.optString("type", "captcha"), false);
                        }
                    }
                } catch (Throwable ignored) {}
            }
        }, "AndroidInterface");
        col.addView(web, new LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f));
        setContentView(col);
        // Same exit as the guest-setup API call (standalone WARP
        // SOCKS5) when ProtonHelper says so; direct otherwise.
        // Proton binds the HV token to the issuing IP.
        final int socksPort = getIntent().getIntExtra("socksPort", 0);
        final String loadUrl = url;
        if (socksPort > 0
                && androidx.webkit.WebViewFeature.isFeatureSupported(
                        androidx.webkit.WebViewFeature.PROXY_OVERRIDE)) {
            pageProxy = new LoopbackProxy(socksPort);
            int port = pageProxy.start();
            if (port > 0) {
                try {
                    androidx.webkit.ProxyConfig config =
                            new androidx.webkit.ProxyConfig.Builder()
                                    .addProxyRule("127.0.0.1:" + port)
                                    .build();
                    androidx.webkit.ProxyController.getInstance()
                            .setProxyOverride(config,
                                    new java.util.concurrent.Executor() {
                                        @Override public void execute(
                                                Runnable r) { r.run(); }
                                    },
                                    new Runnable() {
                                        @Override public void run() {
                                            if (!loadUrl.isEmpty()) {
                                                web.loadUrl(loadUrl);
                                            }
                                        }
                                    });
                    return;
                } catch (Throwable t) {
                    pageProxy.close();
                    pageProxy = null;
                }
            }
        }
        if (!url.isEmpty()) web.loadUrl(url);
    }

    /** @font-face with the embedded Vazirmatn, for the verify page. */
    private String vazirCss() {
        try {
            java.io.InputStream in = getAssets().open("fonts/Vazirmatn-Regular.ttf");
            java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
            byte[] buf = new byte[8192];
            int n;
            while ((n = in.read(buf)) > 0) out.write(buf, 0, n);
            in.close();
            String b64 = android.util.Base64.encodeToString(
                    out.toByteArray(), android.util.Base64.NO_WRAP);
            return "@font-face{font-family:Vazirmatn;src:url(data:font/ttf;base64,"
                    + b64 + ")}*{font-family:Vazirmatn,sans-serif!important}";
        } catch (Throwable t) {
            return "";
        }
    }

    private synchronized void finishWith(String token, String type, boolean cancelled) {
        if (done) return;
        done = true;
        try {
            JSONObject o = new JSONObject();
            if (cancelled) {
                o.put("cancelled", true);
            } else {
                o.put("token", token);
                o.put("type", type == null || type.isEmpty() ? "captcha" : type);
            }
            File f = new File(stateDir, "verify-result.json");
            f.createNewFile();
            f.setReadable(false, false); f.setReadable(true, true);
            f.setWritable(false, false); f.setWritable(true, true);
            FileWriter w = new FileWriter(f);
            w.write(o.toString());
            w.close();
        } catch (Throwable ignored) {}
        runOnUiThread(new Runnable() {
            @Override public void run() { finish(); }
        });
    }

    @Override
    protected void onDestroy() {
        ACTIVE.set(false);
        try { new File(stateDir,
                "verify-url.txt").delete(); } catch (Throwable ignored) {}
        if (webView != null) {
            try {
                webView.stopLoading();
                webView.removeJavascriptInterface("AndroidInterface");
                webView.loadUrl("about:blank");
                webView.destroy();
            } catch (Throwable ignored) {}
            webView = null;
        }
        try {
            android.webkit.CookieManager.getInstance().flush();
        } catch (Throwable ignored) {}
        if (pageProxy != null) {
            final LoopbackProxy proxy = pageProxy;
            pageProxy = null;
            try {
                androidx.webkit.ProxyController.getInstance()
                        .clearProxyOverride(
                                new java.util.concurrent.Executor() {
                                    @Override public void execute(
                                            Runnable r) { r.run(); }
                                },
                                new Runnable() {
                                    @Override public void run() {
                                        proxy.close();
                                    }
                                });
            } catch (Throwable t) {
                proxy.close();
            }
        }
        super.onDestroy();
    }

    @Override
    public void onBackPressed() {
        finishWith(null, null, true);
    }
}
