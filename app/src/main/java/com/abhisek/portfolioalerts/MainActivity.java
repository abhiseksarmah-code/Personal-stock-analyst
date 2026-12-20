package com.abhisek.portfolioalerts;

import android.app.Activity;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import org.json.JSONObject;

public class MainActivity extends Activity {
    private WebView web;
    private boolean firstResume = true;
    private String startMarket = "";
    private boolean pendingInstall = false;
    private ValueCallback<Uri[]> fileCallback;
    private static final int PICK_FILE = 42;
    /** True while the app is on screen, so an update prompt can open straight away. */
    static volatile boolean visible = false;

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        web = new WebView(this);
        applyTheme(Updater.prefs(this).getString("theme", "dark"));
        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        web.addJavascriptInterface(new Bridge(), "Android");
        web.setWebViewClient(new WebViewClient());
        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (fileCallback != null) fileCallback.onReceiveValue(null);
                fileCallback = callback;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("image/*");
                try {
                    startActivityForResult(Intent.createChooser(i, "Choose the QR code image"), PICK_FILE);
                } catch (Exception e) {
                    fileCallback = null;
                    return false;
                }
                return true;
            }
        });
        setContentView(web);
        String m = getIntent() != null ? getIntent().getStringExtra("market") : null;
        if (m != null) startMarket = m;
        web.loadUrl("file:///android_asset/index.html");

        Engine.ensureChannel(this);
        Engine.schedule(this);
        if (Build.VERSION.SDK_INT >= 33
                && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        }
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode == PICK_FILE && fileCallback != null) {
            Uri u = (resultCode == RESULT_OK && data != null) ? data.getData() : null;
            fileCallback.onReceiveValue(u != null ? new Uri[]{u} : null);
            fileCallback = null;
        }
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        String m = intent.getStringExtra("market");
        if (m != null && web != null) web.evaluateJavascript("window.openMarket && window.openMarket('" + ("us".equals(m) || "crypto".equals(m) ? m : "india") + "')", null);
    }

    @Override
    protected void onPause() {
        super.onPause();
        visible = false;
    }

    @Override
    protected void onResume() {
        super.onResume();
        visible = true;
        if (pendingInstall && canInstall()) {
            pendingInstall = false;
            startInstall();
        }
        if (firstResume) {
            firstResume = false;
            return;
        }
        if (web != null) web.evaluateJavascript("window.refresh && window.refresh()", null);
    }

    /** Paints the window, status bar and page background to match the app theme (no white flash in dark mode). */
    void applyTheme(String theme) {
        boolean dark = !"light".equals(theme);
        int bg = dark ? 0xFF151513 : 0xFFF7F6F2;
        if (web != null) web.setBackgroundColor(bg);
        getWindow().setStatusBarColor(bg);
        getWindow().setNavigationBarColor(bg);
        if (Build.VERSION.SDK_INT >= 23) {
            int flags = getWindow().getDecorView().getSystemUiVisibility();
            flags = dark ? flags & ~android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
                    : flags | android.view.View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR;
            if (Build.VERSION.SDK_INT >= 26) {
                flags = dark ? flags & ~android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
                        : flags | android.view.View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR;
            }
            getWindow().getDecorView().setSystemUiVisibility(flags);
        }
    }

    boolean canInstall() {
        return Build.VERSION.SDK_INT < 26 || getPackageManager().canRequestPackageInstalls();
    }

    void startInstall() {
        new Thread(() -> {
            Context app = getApplicationContext();
            int latest = Updater.prefs(app).getInt("updLatest", 0);
            if (latest > Updater.currentVersion(app)) Updater.install(app, latest);
            pushUpdateInfo();
        }).start();
    }

    void pushUpdateInfo() {
        final String js = "window.onUpdate && window.onUpdate(" + JSONObject.quote(Updater.info(getApplicationContext()).toString()) + ")";
        runOnUiThread(() -> web.evaluateJavascript(js, null));
    }

    class Bridge {
        @JavascriptInterface
        public String updateInfo() {
            return Updater.info(getApplicationContext()).toString();
        }

        @JavascriptInterface
        public void installUpdate() {
            runOnUiThread(() -> {
                if (!canInstall()) {
                    pendingInstall = true;
                    try {
                        startActivity(new Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                Uri.parse("package:" + getPackageName())));
                        return;
                    } catch (Exception ignored) {
                        pendingInstall = false; // no settings screen: try the install anyway
                    }
                }
                startInstall();
            });
        }

        @JavascriptInterface
        public String state() {
            return Engine.combinedState(getApplicationContext()).toString();
        }

        @JavascriptInterface
        public void setTheme(String theme) {
            Updater.prefs(getApplicationContext()).edit().putString("theme", theme).apply();
            runOnUiThread(() -> applyTheme(theme));
        }

        /** Offline investments (JSON list of {name, amount}), kept only on this phone. */
        @JavascriptInterface
        public void saveOffline(String json) {
            Updater.prefs(getApplicationContext()).edit().putString("offline", json == null ? "[]" : json).apply();
        }

        @JavascriptInterface
        public String offline() {
            return Updater.prefs(getApplicationContext()).getString("offline", "");
        }

        /** Text on the clipboard, for the one-tap offline setup. */
        @JavascriptInterface
        public String clipboardText() {
            final String[] out = {""};
            final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            runOnUiThread(() -> {
                try {
                    android.content.ClipboardManager cm = (android.content.ClipboardManager) getSystemService(Context.CLIPBOARD_SERVICE);
                    if (cm != null && cm.hasPrimaryClip() && cm.getPrimaryClip().getItemCount() > 0) {
                        CharSequence t = cm.getPrimaryClip().getItemAt(0).coerceToText(MainActivity.this);
                        out[0] = t == null ? "" : t.toString();
                    }
                } catch (Exception ignored) {
                    // nothing to paste
                }
                done.countDown();
            });
            try {
                done.await(2, java.util.concurrent.TimeUnit.SECONDS);
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            return out[0];
        }

        /** The SOS QR image (a data URL), kept in the app's private storage on the phone. */
        @JavascriptInterface
        public void saveSosQr(String dataUrl) {
            Updater.prefs(getApplicationContext()).edit().putString("sosQr", dataUrl == null ? "" : dataUrl).apply();
        }

        @JavascriptInterface
        public String sosQr() {
            return Updater.prefs(getApplicationContext()).getString("sosQr", "");
        }

        @JavascriptInterface
        public String session(String market) {
            return Engine.session(market).toString();
        }

        @JavascriptInterface
        public boolean isOpen(String market) {
            return Engine.tradingNow(market);
        }

        @JavascriptInterface
        public String startMarket() {
            return startMarket;
        }

        @JavascriptInterface
        public void refresh() {
            new Thread(() -> {
                String s;
                try {
                    s = Engine.runAll(getApplicationContext(), true, false).toString();
                } catch (Exception e) {
                    s = "{\"error\":" + JSONObject.quote(String.valueOf(e.getMessage())) + "}";
                }
                final String js = "window.onState(" + JSONObject.quote(s) + ")";
                runOnUiThread(() -> web.evaluateJavascript(js, null));
                Updater.check(getApplicationContext(), Updater.FOREGROUND_GAP);
                pushUpdateInfo();
            }).start();
        }

        @JavascriptInterface
        public void open(String url) {
            try {
                startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
            } catch (Exception ignored) {
                // No app can open the link.
            }
        }
    }
}
