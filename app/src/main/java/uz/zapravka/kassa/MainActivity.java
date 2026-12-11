package uz.zapravka.kassa;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.ContentValues;
import android.content.Intent;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.Color;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Environment;
import android.provider.MediaStore;
import android.webkit.JavascriptInterface;
import android.webkit.ValueCallback;
import android.webkit.WebChromeClient;
import android.webkit.WebResourceError;
import android.webkit.WebResourceRequest;
import android.webkit.WebSettings;
import android.webkit.WebView;
import android.webkit.WebViewClient;

import java.io.OutputStream;
import java.nio.charset.StandardCharsets;

/**
 * Zapravka kassasi: dasturni telefonda ilova sifatida ochadi.
 * Ikki rejim: server telefoniga ulanish (http://IP:8080) yoki faqat shu telefonda ishlash.
 */
public class MainActivity extends Activity {
    static final String START = "file:///android_asset/start.html";
    static final String LOCAL = "file:///android_asset/index.html";
    static final int PICK_FILE = 41;

    WebView web;
    SharedPreferences prefs;
    ValueCallback<Uri[]> pendingFile;
    volatile String current = "";

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        prefs = getSharedPreferences("zapravka", MODE_PRIVATE);
        getWindow().setStatusBarColor(Color.parseColor("#06222e"));

        web = new WebView(this);
        setContentView(web);

        WebSettings s = web.getSettings();
        s.setJavaScriptEnabled(true);
        s.setDomStorageEnabled(true);
        s.setDatabaseEnabled(true);
        s.setAllowFileAccess(false);

        web.addJavascriptInterface(new Bridge(), "ZappBridge");

        web.setWebViewClient(new WebViewClient() {
            @Override
            public void onPageStarted(WebView view, String url, Bitmap favicon) {
                current = url == null ? "" : url;
            }

            @Override
            public boolean shouldOverrideUrlLoading(WebView view, WebResourceRequest request) {
                return openOutside(request.getUrl());
            }

            @Override
            @SuppressWarnings("deprecation")
            public boolean shouldOverrideUrlLoading(WebView view, String url) {
                return openOutside(Uri.parse(url));
            }

            @Override
            public void onReceivedError(WebView view, WebResourceRequest request, WebResourceError error) {
                if (request.isForMainFrame() && !current.startsWith(START)) showStart(true);
            }
        });

        web.setWebChromeClient(new WebChromeClient() {
            @Override
            public boolean onShowFileChooser(WebView view, ValueCallback<Uri[]> callback, FileChooserParams params) {
                if (pendingFile != null) pendingFile.onReceiveValue(null);
                pendingFile = callback;
                Intent i = new Intent(Intent.ACTION_GET_CONTENT);
                i.addCategory(Intent.CATEGORY_OPENABLE);
                i.setType("*/*");
                try {
                    startActivityForResult(Intent.createChooser(i, "Zaxira faylini tanlang"), PICK_FILE);
                } catch (Exception e) {
                    pendingFile = null;
                    return false;
                }
                return true;
            }
        });

        if (state != null) {
            web.restoreState(state);
        } else {
            String mode = prefs.getString("mode", "");
            String server = prefs.getString("server", "");
            if (mode.equals("server") && !server.isEmpty()) web.loadUrl(server);
            else if (mode.equals("local")) web.loadUrl(LOCAL);
            else web.loadUrl(START);
        }
    }

    @Override
    protected void onSaveInstanceState(Bundle out) {
        super.onSaveInstanceState(out);
        web.saveState(out);
    }

    /** Server sahifasi va ilova ichidagi sahifalar shu oynada ochiladi, qolgan havolalar (Telegram va h.k.) tashqarida. */
    boolean openOutside(Uri u) {
        String scheme = u.getScheme() == null ? "" : u.getScheme();
        if (scheme.equals("file")) return false;
        String server = prefs.getString("server", "");
        if ((scheme.equals("http") || scheme.equals("https")) && !server.isEmpty() && prefs.getString("mode", "").equals("server")) {
            Uri sv = Uri.parse(server);
            String h1 = sv.getHost() == null ? "" : sv.getHost();
            String h2 = u.getHost() == null ? "" : u.getHost();
            if (h1.equalsIgnoreCase(h2) && sv.getPort() == u.getPort()) return false;
        }
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, u));
        } catch (Exception e) {
            // ochadigan ilova yo'q
        }
        return true;
    }

    void showStart(boolean failed) {
        web.loadUrl(START + (failed ? "?e=1" : ""));
    }

    static String normalize(String addr) {
        if (addr == null) return null;
        String a = addr.trim();
        if (a.isEmpty()) return null;
        if (!a.contains("://")) a = "http://" + a;
        Uri u = Uri.parse(a);
        String scheme = u.getScheme() == null ? "" : u.getScheme().toLowerCase();
        String host = u.getHost();
        if (host == null || host.isEmpty() || !(scheme.equals("http") || scheme.equals("https"))) return null;
        int port = u.getPort();
        if (port == -1 && scheme.equals("http")) port = 8080;
        return scheme + "://" + host + (port == -1 ? "" : ":" + port) + "/";
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        if (requestCode == PICK_FILE && pendingFile != null) {
            Uri[] result = null;
            if (resultCode == RESULT_OK && data != null && data.getData() != null) result = new Uri[]{data.getData()};
            pendingFile.onReceiveValue(result);
            pendingFile = null;
            return;
        }
        super.onActivityResult(requestCode, resultCode, data);
    }

    @Override
    @SuppressWarnings("deprecation")
    public void onBackPressed() {
        if (!current.startsWith(START) && web.canGoBack()) {
            web.goBack();
            return;
        }
        new AlertDialog.Builder(this)
                .setTitle("Zapravka kassasi")
                .setItems(new CharSequence[]{"Ulanishni o'zgartirish", "Ilovadan chiqish"}, (dialog, which) -> {
                    if (which == 0) showStart(false);
                    else finish();
                })
                .setNegativeButton("Bekor qilish", null)
                .show();
    }

    /** Sahifadagi JavaScript chaqiradigan usullar. Rejimni faqat ilovaning boshlang'ich sahifasi o'zgartira oladi. */
    class Bridge {
        @JavascriptInterface
        public void useServer(final String addr) {
            runOnUiThread(() -> {
                if (!current.startsWith(START)) return;
                String url = normalize(addr);
                if (url == null) return;
                prefs.edit().putString("mode", "server").putString("server", url).apply();
                web.clearHistory();
                web.loadUrl(url);
            });
        }

        @JavascriptInterface
        public void useLocal() {
            runOnUiThread(() -> {
                if (!current.startsWith(START)) return;
                prefs.edit().putString("mode", "local").apply();
                web.loadUrl(LOCAL);
            });
        }

        @JavascriptInterface
        public String server() {
            return prefs.getString("server", "");
        }

        @JavascriptInterface
        public String mode() {
            return prefs.getString("mode", "");
        }

        /** Zaxira faylini telefonning Yuklanmalar (Download) papkasiga yozadi; eski Androidda ulashish oynasini ochadi. */
        @JavascriptInterface
        public String share(final String name, final String text) {
            String safe = (name == null || name.isEmpty()) ? "zapravka.txt" : name.replaceAll("[^A-Za-z0-9._-]", "_");
            if (Build.VERSION.SDK_INT >= 29) {
                try {
                    ContentValues v = new ContentValues();
                    v.put(MediaStore.MediaColumns.DISPLAY_NAME, safe);
                    v.put(MediaStore.MediaColumns.MIME_TYPE, safe.endsWith(".json") ? "application/json" : "text/plain");
                    v.put(MediaStore.MediaColumns.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS);
                    Uri u = getContentResolver().insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v);
                    if (u != null) {
                        try (OutputStream o = getContentResolver().openOutputStream(u)) {
                            o.write(text.getBytes(StandardCharsets.UTF_8));
                        }
                        return "saved";
                    }
                } catch (Exception e) {
                    // pastdagi ulashish usuliga o'tamiz
                }
            }
            if (text == null || text.length() > 300000) return "error";
            runOnUiThread(() -> {
                Intent i = new Intent(Intent.ACTION_SEND);
                i.setType("text/plain");
                i.putExtra(Intent.EXTRA_SUBJECT, safe);
                i.putExtra(Intent.EXTRA_TEXT, text);
                try {
                    startActivity(Intent.createChooser(i, safe));
                } catch (Exception e) {
                    // ulashadigan ilova yo'q
                }
            });
            return "shared";
        }
    }
}
