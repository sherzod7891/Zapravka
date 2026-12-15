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

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.FileInputStream;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

import org.json.JSONArray;
import org.json.JSONObject;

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
    /** boshqa serverga o'tganda sahifa olib o'tadigan narsalar (kirish kaliti, yuborilmagan yozuvlar) */
    volatile String stash = "";
    volatile boolean switching;
    volatile boolean finding;
    long localKickAt;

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
                if (!request.isForMainFrame() || current.startsWith(START)) return;
                // server shu telefonda bo'lsa: avval "Telefon server" ilovasini ochib, serverni yoqtiramiz
                if (kickLocal(current)) return;
                // server ochilmadi: tarmoqdan shu tizimning boshqa serverini qidiramiz
                if (!switchServer(null, () -> showStart(true))) showStart(true);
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
            else if (mode.equals("local")) { web.loadUrl(LOCAL); if (!prefs.getBoolean("stayLocal", false)) autoMove(0); }
            else startFind(); // birinchi ochilish: serverni o'zi qidirib, topsa o'zi ulanadi
        }
    }

    /** Serverni o'zi qidiradi. Topsa ulanadi, topilmasa tanlash oynasini "topilmadi" xabari bilan ko'rsatadi. */
    void startFind() {
        if (finding) return;
        finding = true;
        web.loadUrl(START + "?find=1");
        final List<String> known = servers();
        String sv = normalize(prefs.getString("server", ""));
        if (sv != null && !known.contains(sv)) known.add(0, sv);
        final String group = prefs.getString("group", "");
        new Thread(() -> {
            Finder.Hit h = Finder.find(this, known, null, group, t -> runOnUiThread(() -> {
                if (current.startsWith(START)) web.evaluateJavascript("window.zFind&&zFind(" + JSONObject.quote(t) + ")", null);
            }));
            runOnUiThread(() -> {
                finding = false;
                if (!current.startsWith(START)) return; // foydalanuvchi bu orada o'zi tanlab bo'ldi
                if (h == null) { web.loadUrl(START + "?e=2"); return; }
                prefs.edit().putString("mode", "server").putString("server", h.url).putString("group", h.group).apply();
                web.clearHistory();
                web.loadUrl(h.url);
                android.widget.Toast.makeText(this, "Serverga ulandi: " + Uri.parse(h.url).getHost(), android.widget.Toast.LENGTH_SHORT).show();
            });
        }, "find").start();
    }

    /** Shu telefonda saqlangan ma'lumot: serverga o'tganda sahifa uni bir marta olib, serverga yuklaydi. */
    File moveFile() { return new File(getFilesDir(), "kochirish.json"); }

    /**
     * "Faqat shu telefonda" rejimidagi kassa asosiy server ishlayotganini ko'rsa, o'zi serverga o'tadi.
     * Telefondagi ma'lumot (smenalar, kirimlar, xodimlar) faylga olinadi, server sahifasi uni serverga yuklaydi.
     */
    void autoMove(final int tries) {
        new Thread(() -> {
            JSONObject h = Finder.health(Finder.MAIN_SERVER, 8000);
            if (h == null || !h.optBoolean("app", false)) return;
            runOnUiThread(() -> {
                if (!current.startsWith(LOCAL) || !prefs.getString("mode", "").equals("local")) return;
                web.evaluateJavascript("(function(){try{return (Object.keys(st.shifts).length||Object.keys(st.kirim).length||(st.settings.users||[]).length)?backup():'-'}catch(e){return ''}})()", v -> {
                    String data = "";
                    try { data = new JSONArray("[" + v + "]").optString(0, ""); } catch (Exception e) { data = ""; }
                    if (data.isEmpty()) { if (tries < 5) web.postDelayed(() -> autoMove(tries + 1), 2000); return; }
                    if (!data.equals("-")) {
                        try (FileOutputStream o = new FileOutputStream(moveFile())) { o.write(data.getBytes(StandardCharsets.UTF_8)); }
                        catch (Exception e) { return; } // yozib bo'lmasa, ma'lumot yo'qolmasin deb o'tmaymiz
                    }
                    prefs.edit().putString("mode", "server").putString("server", Finder.MAIN_SERVER).putString("group", h.optString("group", "")).apply();
                    web.clearHistory();
                    web.loadUrl(Finder.MAIN_SERVER);
                    android.widget.Toast.makeText(this, "Serverga ulandi: " + Uri.parse(Finder.MAIN_SERVER).getHost(), android.widget.Toast.LENGTH_SHORT).show();
                });
            });
        }, "move").start();
    }

    /** Server shu telefonda (127.0.0.1) bo'lsa va javob bermasa, "Telefon server" ilovasini ochib serverni yoqtiradi. */
    boolean kickLocal(String url) {
        Uri u = Uri.parse(url == null ? "" : url);
        String h = u.getHost() == null ? "" : u.getHost();
        if (!(h.startsWith("127.") || h.equals("localhost"))) return false;
        if (System.currentTimeMillis() - localKickAt < 60000) return false;
        localKickAt = System.currentTimeMillis();
        try {
            Intent i = new Intent("uz.zapravka.server.START");
            i.setPackage("uz.zapravka.server");
            i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(i);
        } catch (Exception e) {
            return false;
        }
        final String target = url;
        web.postDelayed(() -> web.loadUrl(target), 6000);
        return true;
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

    /** Tizimdagi boshqa serverlar (oxirgi ulangan server bergan ro'yxat). */
    List<String> servers() {
        List<String> out = new ArrayList<>();
        for (String x : prefs.getString("servers", "").split("\n")) {
            String u = normalize(x);
            if (u != null && !out.contains(u)) out.add(u);
        }
        return out;
    }

    /** Javob beradigan boshqa serverni topib, o'shanga o'tadi. Qidiruv boshlansa true. */
    boolean switchServer(final String carry, final Runnable none) {
        if (switching || !prefs.getString("mode", "").equals("server")) return false;
        final String now = normalize(prefs.getString("server", ""));
        final List<String> cand = servers();
        cand.remove(now);
        final String group = prefs.getString("group", "");
        switching = true;
        new Thread(() -> {
            // avval ro'yxatdagi serverlar, keyin Wi-Fi tarmog'idan shu tizimning serveri (telefon manzili o'zgargan bo'lsa ham)
            Finder.Hit h = Finder.find(this, cand, now, group, null);
            final String f = h == null ? null : h.url;
            runOnUiThread(() -> {
                switching = false;
                if (f == null) { if (none != null) none.run(); return; }
                stash = carry == null ? "" : carry;
                prefs.edit().putString("server", f).putString("group", h.group).apply();
                web.clearHistory();
                web.loadUrl(f);
                android.widget.Toast.makeText(this, "Server javob bermadi. " + Uri.parse(f).getHost() + " serveriga o'tildi", android.widget.Toast.LENGTH_LONG).show();
            });
        }, "failover").start();
        return true;
    }

    static boolean healthy(String base) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base + "api/health").openConnection();
            c.setConnectTimeout(4000);
            c.setReadTimeout(4000);
            c.setUseCaches(false);
            if (c.getResponseCode() != 200) return false;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                byte[] b = new byte[4096];
                int k;
                while ((k = in.read(b)) > 0 && o.size() < 65536) o.write(b, 0, k);
                return new JSONObject(new String(o.toByteArray(), StandardCharsets.UTF_8)).optBoolean("ok", false);
            }
        } catch (Exception e) {
            return false;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Sahifa hozir ulangan serverdanmi (faqat o'sha server ro'yxat bera oladi). */
    boolean onServerPage() {
        String sv = normalize(prefs.getString("server", ""));
        String cur = normalize(current);
        return sv != null && sv.equals(cur);
    }

    /** Qo'lda yozilgan serverning tizim belgisini eslab qoladi: keyin manzil o'zgarsa ham o'sha tizimning serveri topiladi. */
    void rememberGroup(final String url) {
        new Thread(() -> {
            JSONObject j = Finder.health(url, 5000);
            String g = j == null ? "" : j.optString("group", "");
            if (!g.isEmpty()) runOnUiThread(() -> { if (url.equals(prefs.getString("server", ""))) prefs.edit().putString("group", g).apply(); });
        }, "group").start();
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
                prefs.edit().putString("mode", "server").putString("server", url).remove("group").apply();
                web.clearHistory();
                web.loadUrl(url);
                rememberGroup(url);
            });
        }

        @JavascriptInterface
        public void useLocal() {
            runOnUiThread(() -> {
                if (!current.startsWith(START)) return;
                prefs.edit().putString("mode", "local").putBoolean("stayLocal", true).apply();
                web.loadUrl(LOCAL);
            });
        }

        /** Server bergan boshqa serverlar ro'yxatini eslab qoladi. */
        @JavascriptInterface
        public void setServers(final String json) {
            runOnUiThread(() -> {
                if (!onServerPage()) return;
                try {
                    JSONArray a = new JSONArray(json);
                    StringBuilder b = new StringBuilder();
                    for (int i = 0; i < a.length() && i < 30; i++) {
                        String u = normalize(a.optString(i));
                        if (u != null) b.append(u).append('\n');
                    }
                    prefs.edit().putString("servers", b.toString()).apply();
                } catch (Exception e) {
                    // ro'yxat noto'g'ri
                }
            });
        }

        /** Server javob bermayapti: boshqasini topib o'tadi va sahifa bergan narsalarni yangi sahifaga uzatadi. */
        @JavascriptInterface
        public String failover(final String carry) {
            final String c = carry == null || carry.length() > 5_000_000 ? "" : carry;
            final boolean[] started = {false};
            final Object lock = new Object();
            runOnUiThread(() -> {
                boolean s = onServerPage() && switchServer(c, null);
                synchronized (lock) { started[0] = s; lock.notifyAll(); }
            });
            synchronized (lock) { try { lock.wait(1500); } catch (InterruptedException e) { /* */ } }
            return started[0] ? "ok" : "none";
        }

        /** Telefonda qolgan, serverga hali yuklanmagan ma'lumot (bo'lmasa bo'sh). Faqat ulangan server sahifasiga beriladi. */
        @JavascriptInterface
        public String pendingMove() {
            if (!onServerPage()) return "";
            File f = moveFile();
            if (!f.exists() || f.length() > 30_000_000L) return "";
            try (FileInputStream in = new FileInputStream(f)) {
                ByteArrayOutputStream b = new ByteArrayOutputStream();
                byte[] buf = new byte[65536];
                int n;
                while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
                return new String(b.toByteArray(), StandardCharsets.UTF_8);
            } catch (Exception e) { return ""; }
        }

        /** Ma'lumot serverga yuklangach, telefondagi nusxa olib tashlanadi. */
        @JavascriptInterface
        public void movedDone() {
            if (!onServerPage()) return;
            File f = moveFile();
            if (f.exists()) {
                File keep = new File(getFilesDir(), "kochirilgan.json"); // ehtiyot nusxa
                keep.delete();
                f.renameTo(keep);
            }
        }

        /** Yangi server sahifasi oldingi serverdan olib o'tilgan narsalarni bir marta oladi. */
        @JavascriptInterface
        public String takeStash() {
            if (!onServerPage()) return "";
            String s = stash;
            stash = "";
            return s;
        }

        /** Boshlang'ich sahifadagi "Qayta qidirish" tugmasi. */
        @JavascriptInterface
        public void findServer() {
            runOnUiThread(() -> { if (current.startsWith(START)) startFind(); });
        }

        /** "Ulanishni o'zgartirish" oynasini ochadi (server javob bermaganda sahifadagi tugma uchun). */
        @JavascriptInterface
        public void changeConnection() {
            runOnUiThread(() -> { if (onServerPage()) showStart(false); });
        }

        /**
         * Shu telefondagi "Telefon server" ilovasini ochib, serverni yoqtiradi (u o'zi yana kassaga qaytaradi).
         * Faqat server shu telefonda (127.0.0.1) bo'lsa ishlaydi. Natija: ok, missing yoki no.
         */
        @JavascriptInterface
        public String startLocalServer() {
            final String[] res = {"no"};
            final Object lock = new Object();
            runOnUiThread(() -> {
                String r = "no";
                try {
                    Uri u = Uri.parse(current);
                    String h = u.getHost() == null ? "" : u.getHost();
                    if (onServerPage() && (h.startsWith("127.") || h.equals("localhost"))) {
                        Intent i = new Intent("uz.zapravka.server.START");
                        i.setPackage("uz.zapravka.server");
                        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        startActivity(i);
                        r = "ok";
                    }
                } catch (android.content.ActivityNotFoundException e) {
                    r = "missing";
                } catch (Exception e) {
                    r = "no";
                }
                synchronized (lock) { res[0] = r; lock.notifyAll(); }
            });
            synchronized (lock) { try { lock.wait(1500); } catch (InterruptedException e) { /* */ } }
            return res[0];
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
