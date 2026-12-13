package uz.zapravka.server;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.InputStream;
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
