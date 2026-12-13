package uz.zapravka.server.core;

import java.io.File;
import java.io.IOException;
import java.net.BindException;

/**
 * Kompyuterda sinash uchun: java -cp ... uz.zapravka.server.core.Main [port] [--join URL --token T --code K] [--name N] [--url U] [--leave]
 * Node serveri (zapravka-server.js) bilan bir xil buyruqlar va bir xil xabarlar.
 */
public final class Main {
    public static void main(String[] a) throws Exception {
        String join = null, token = null, code = null, name = null, url = null;
        boolean leave = false;
        Integer port = null;
        for (int i = 0; i < a.length; i++) {
            String x = a[i];
            if (x.equals("--join")) join = i + 1 < a.length ? a[++i] : "";
            else if (x.equals("--name")) name = i + 1 < a.length ? a[++i] : "";
            else if (x.equals("--token")) token = i + 1 < a.length ? a[++i] : "";
            else if (x.equals("--code")) code = i + 1 < a.length ? a[++i] : "";
            else if (x.equals("--url")) url = i + 1 < a.length ? a[++i] : "";
            else if (x.equals("--leave")) leave = true;
            else if (x.matches("^\\d+$")) port = Integer.parseInt(x);
        }
        final Core.Config c = new Core.Config();
        String env;
        c.port = port != null ? port : (env = System.getenv("PORT")) != null && env.matches("\\d+") ? Integer.parseInt(env) : 8080;
        c.host = (env = System.getenv("HOST")) != null && !env.isEmpty() ? env : "0.0.0.0";
        c.trustProxy = "1".equals(System.getenv("TRUST_PROXY"));
        c.publicMode = "1".equals(System.getenv("ZAPRAVKA_PUBLIC"));
        c.dir = new File((env = System.getenv("ZAPRAVKA_DATA")) != null && !env.isEmpty() ? env : new File(System.getProperty("user.home"), "zapravka-data").getPath());
        c.testUrl = (env = System.getenv("ZAPRAVKA_TEST_URL")) != null ? env : "";
        c.device = "Kompyuter (Java)";
        final String appPath = System.getenv("ZAPRAVKA_APP");
        c.app = new Core.AppSource() {
            public String html() {
                File[] fs = {appPath == null ? null : new File(appPath), new File("index.html"), new File("../app/src/main/assets/index.html")};
                for (File f : fs) if (f != null && f.isFile()) try { return Core.readFile(f); } catch (IOException e) { /* keyingisi */ }
                return null;
            }
            public String where() { return appPath == null ? "index.html" : appPath; }
        };
        Core core = new Core(c);
        if (name != null && !name.trim().isEmpty()) core.setName(name);
        if ((env = System.getenv("ZAPRAVKA_NAME")) != null && !env.trim().isEmpty()) core.setName(env);
        if (url != null || System.getenv("ZAPRAVKA_URL") != null) core.setPublicUrl(url != null ? url : System.getenv("ZAPRAVKA_URL"));
        if (leave) core.leave();
        boolean doJoin = false;
        if (join != null) {
            String u = Core.normUrl(join);
            if (u.isEmpty()) { System.err.println("Server manzili noto'g'ri: " + join); System.exit(1); }
            if (token == null || token.isEmpty() || code == null || code.isEmpty()) {
                System.err.println("Ulanish uchun tizim admini bergan token va kod kerak:\n  --join " + u + " --token ZS-XXXX-XXXX-XXXX-XXXX --code 123456");
                System.exit(1);
            }
            if (core.isConfigured() && core.isJoined()) System.out.println("  Bu server allaqachon tizimga ulangan. --join e'tiborga olinmadi.");
            else if (core.userCount() > 0) { System.err.println("Bu serverda boshqa tizimning ma'lumotlari bor. Yangi papka bilan ishga tushiring (ZAPRAVKA_DATA)."); System.exit(1); }
            else { doJoin = true; join = u; core.joining = true; }
        }
        if (doJoin) {
            core.joining = false;
            System.out.println("  " + join + " serveriga ulanmoqda...");
            String e = core.join(join, token, code);
            if (e != null) { System.err.println("  " + e); System.exit(1); }
        } else core.makeFirst();
        try { core.start(); } catch (BindException e) {
            System.err.println(c.port + "-port band. Server allaqachon ishlayapti yoki boshqa port bering.");
            System.exit(1);
        }
        System.out.println("");
        System.out.println("  Zapravka kassasi serveri ishlayapti (v" + Core.VERSION + ", Java)");
        System.out.println("  Ma'lumotlar: " + c.dir);
        System.out.println(core.appOk() ? "  Ilova sahifasi: " + c.app.where() : "  DIQQAT: ilova fayli (index.html) topilmadi.");
        if (c.publicMode && !core.isJoined()) {
            String sc = core.setupCode();
            if (!sc.isEmpty()) System.out.println("  SOZLASH KODI: " + sc);
        }
        System.out.println("  Server nomi: " + core.name() + " (" + c.device + ")");
        if (doJoin) {
            System.out.println("  Tizimga qo'shildi. Ma'lumotlar olinmoqda...");
        } else if (!core.isJoined() && core.peers().isEmpty()) {
            System.out.println("  Bu tizimning birinchi serveri. Yangi server qo'shish uchun admin ilovada Sozlamalar > Serverlar > \"Yangi server qo'shish\" ni bosib token va kod oladi.");
        }
        System.out.println("");
        System.out.flush();
        Thread.currentThread().join();
    }
}
