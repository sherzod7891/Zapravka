package uz.zapravka.server;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.InputStream;
import java.io.PrintWriter;
import java.io.StringWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

import uz.zapravka.server.core.Core;

/** Bitta server yadrosi butun ilova uchun (oyna ham, fon xizmati ham shuni ishlatadi). */
final class Holder {
    static final int PORT = 8080;
    private static Core core;
    private static final List<String> LOG = new ArrayList<>();
    private static File logFile;
    /** Server haqiqatan javob beryaptimi (127.0.0.1 orqali tekshiriladi). */
    static volatile boolean healthy;
    static volatile long healthAt;

    /** Jurnalni faylga yozishni yoqadi va kutilmagan xatolarni jurnalga tushiradi (ilova yopilib qolsa ham sababi qoladi). */
    static synchronized void init(Context ctx) {
        if (logFile != null) return;
        logFile = new File(ctx.getApplicationContext().getFilesDir(), "jurnal.txt");
        try {
            if (logFile.length() > 64 * 1024) {
                String all = new String(readAll(logFile), StandardCharsets.UTF_8);
                String[] ls = all.split("\n");
                StringBuilder b = new StringBuilder();
                for (int i = Math.max(0, ls.length - 200); i < ls.length; i++) b.append(ls[i]).append('\n');
                try (FileOutputStream o = new FileOutputStream(logFile)) { o.write(b.toString().getBytes(StandardCharsets.UTF_8)); }
            }
            String[] ls = new String(readAll(logFile), StandardCharsets.UTF_8).split("\n");
            synchronized (LOG) { for (int i = Math.max(0, ls.length - 60); i < ls.length; i++) if (!ls[i].isEmpty()) LOG.add(ls[i]); }
        } catch (Exception e) { /* jurnal yo'q */ }
        final Thread.UncaughtExceptionHandler prev = Thread.getDefaultUncaughtExceptionHandler();
        Thread.setDefaultUncaughtExceptionHandler((t, e) -> {
            StringWriter w = new StringWriter();
            e.printStackTrace(new PrintWriter(w));
            String st = w.toString();
            log("Kutilmagan xato (" + t.getName() + "): " + (st.length() > 1500 ? st.substring(0, 1500) : st));
            if (prev != null) prev.uncaughtException(t, e);
        });
    }

    private static byte[] readAll(File f) throws Exception {
        try (InputStream in = new java.io.FileInputStream(f)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] b = new byte[8192];
            int k;
            while ((k = in.read(b)) > 0) o.write(b, 0, k);
            return o.toByteArray();
        }
    }

    /** 127.0.0.1 orqali serverning o'ziga so'rov yuboradi. Fon oqimida chaqiring. */
    static boolean checkHealth() {
        boolean ok = false;
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL("http://127.0.0.1:" + PORT + "/api/health").openConnection();
            c.setConnectTimeout(3000);
            c.setReadTimeout(4000);
            c.setUseCaches(false);
            ok = c.getResponseCode() == 200;
        } catch (Exception e) {
            ok = false;
        } finally {
            if (c != null) c.disconnect();
        }
        healthy = ok;
        healthAt = System.currentTimeMillis();
        return ok;
    }

    static synchronized Core core(Context ctx) {
        if (core == null) {
            final Context app = ctx.getApplicationContext();
            Core.Config c = new Core.Config();
            c.dir = new File(app.getFilesDir(), "server");
            c.port = PORT;
            c.host = "0.0.0.0";
            c.publicMode = true; // birinchi admin faqat telefon ekranidagi sozlash kodi bilan yaratiladi
            c.device = "Telefon (" + Build.MANUFACTURER + " " + Build.MODEL + ", Android " + Build.VERSION.RELEASE + ")";
            c.log = Holder::log;
            c.err = s -> log("Xato: " + s);
            c.app = new Core.AppSource() {
                String cached;

                public String html() {
                    if (cached != null) return cached;
                    try (InputStream in = app.getAssets().open("index.html")) {
                        ByteArrayOutputStream o = new ByteArrayOutputStream();
                        byte[] b = new byte[65536];
                        int k;
                        while ((k = in.read(b)) > 0) o.write(b, 0, k);
                        cached = new String(o.toByteArray(), StandardCharsets.UTF_8);
                    } catch (Exception e) { cached = null; }
                    return cached;
                }

                public String where() { return "ilova ichida"; }
            };
            core = new Core(c);
        }
        return core;
    }

    /** Xizmat to'xtaganda: keyingi safar yangi yadro yaratiladi (fayllardan qayta o'qiladi). */
    static synchronized void reset() { core = null; }

    static void log(String s) {
        String line = new SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(new Date()) + "  " + s.trim();
        synchronized (LOG) {
            LOG.add(line);
            while (LOG.size() > 60) LOG.remove(0);
            if (logFile != null) {
                try (FileOutputStream o = new FileOutputStream(logFile, true)) { o.write((line.replace('\n', ' ') + "\n").getBytes(StandardCharsets.UTF_8)); }
                catch (Exception e) { /* yozib bo'lmadi */ }
            }
        }
    }

    static String logText() {
        synchronized (LOG) {
            StringBuilder b = new StringBuilder();
            for (int i = LOG.size() - 1; i >= 0; i--) b.append(LOG.get(i)).append('\n');
            return b.toString();
        }
    }

    static SharedPreferences prefs(Context ctx) { return ctx.getApplicationContext().getSharedPreferences("server", Context.MODE_PRIVATE); }

    /** Foydalanuvchi serverni yoqib qo'yganmi (telefon qayta yoqilganda ham ishga tushadi). */
    static boolean wanted(Context ctx) { return prefs(ctx).getBoolean("run", false); }

    static void setWanted(Context ctx, boolean v) { prefs(ctx).edit().putBoolean("run", v).apply(); }
}
