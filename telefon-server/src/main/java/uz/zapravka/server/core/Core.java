package uz.zapravka.server.core;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.NetworkInterface;
import java.net.URL;
import java.net.URLEncoder;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.Enumeration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Zapravka kassasi serverining Java nusxasi ("Telefon server" ilovasi uchun).
 * server/zapravka-server.js (2.1) bilan bir xil API, bir xil baza fayllari va bir xil sinxron protokoli:
 * Node serverlar va telefonlar bitta tizimda birga ishlaydi.
 */
public final class Core {
    public static final String VERSION = "2.4";
    static final int PROTO = 2;
    static final long SESSION_MS = 16L * 3600_000;
    static final long DAY = 24L * 3600_000;
    static final long INVITE_MS = 3 * DAY;
    static final int SYNC_LIMIT = 400;
    static final List<String> ROLES = list("admin", "director", "manager", "accountant", "operator");
    static final Pattern ID_RE = Pattern.compile("^[A-Za-z0-9_.~:@+-]{1,80}$");
    static final Pattern HEX64 = Pattern.compile("^[a-f0-9]{64}$");
    static final Pattern SRV_ID = Pattern.compile("^srv-[a-f0-9]{12}$");
    static final Pattern TG_TOKEN = Pattern.compile("^\\d+:[\\w-]{20,}$");
    static final Pattern TG_CHAT = Pattern.compile("^-?\\d+$");
    static final Pattern PIN = Pattern.compile("^\\d{4,8}$");
    /* login va parol: yangi xodimlar login va kamida 6 belgili parol bilan kiradi; eski xodimlarda login bo'lmasa ismi login o'rnida, PINi parol o'rnida ishlaydi */
    static final Pattern LOGIN = Pattern.compile("^[a-z0-9._]{3,32}$");
    static final String LOGIN_ERR = "Login 3-32 belgi bo'lsin: lotin harflari, raqam, nuqta yoki pastki chiziq";
    static final String PASS_ERR = "Parol kamida 6 belgi bo'lsin";
    static boolean passOk(Object p) { return p instanceof String && ((String) p).length() >= 6 && ((String) p).length() <= 64; }
    static String normLogin(Object x) { return S(x).trim().toLowerCase(Locale.ROOT); }
    static boolean loginOk(String x) { return LOGIN.matcher(x).matches(); }
    static String nameKey(Map<String, Object> u) { return S(u.get("name")).trim().toLowerCase(Locale.ROOT); }
    static boolean loginTaken(List<?> list, String login, String exceptId) {
        for (Object o : list) {
            Map<String, Object> u = M(o);
            if (u == null || S(u.get("id")).equals(exceptId)) continue;
            String l = normLogin(u.get("login"));
            if (l.equals(login) || (l.isEmpty() && nameKey(u).equals(login))) return true;
        }
        return false;
    }
    static List<Map<String, Object>> findByLogin(List<Map<String, Object>> list, String k) {
        List<Map<String, Object>> a = new ArrayList<>();
        if (k.isEmpty()) return a;
        for (Map<String, Object> u : list) if (normLogin(u.get("login")).equals(k)) a.add(u);
        if (!a.isEmpty()) return a;
        for (Map<String, Object> u : list) if (normLogin(u.get("login")).isEmpty() && nameKey(u).equals(k)) a.add(u);
        return a;
    }

    public interface Log { void line(String s); }

    /** Ilova sahifasi (index.html) qayerdan olinadi. */
    public interface AppSource {
        String html();
        String where();
    }

    public static final class Config {
        public File dir;
        public int port = 8080;
        public String host = "0.0.0.0";
        public boolean trustProxy, publicMode;
        public String name = "", url = "", device = "Server", testUrl = "";
        public AppSource app;
        public Log log = System.out::println;
        public Log err = System.err::println;
    }

    static final class Doc {
        long seq;
        Map<String, Object> data;
        Doc(long seq, Map<String, Object> data) { this.seq = seq; this.data = data; }
    }

    static final class Sess {
        String uid;
        long until;
        boolean off;
        Sess(String uid, long until, boolean off) { this.uid = uid; this.until = until; this.off = off; }
    }

    static final class Peer {
        String id, secret, name = "", url = "", cluster = "";
        boolean joined, synced, blocked;
        List<String> seeds = new ArrayList<>();
        Map<String, String> seedIds = new LinkedHashMap<>();
        Map<String, long[]> links = new LinkedHashMap<>();
    }

    static final class Link {
        String state = "", url = "", err = "";
        long lastOk, inAt;
    }

    final Config cfg;
    final File dbFile, sesFile, tgFile, bkDir, peerFile;
    final SecureRandom rng = new SecureRandom();
    final Log log, err;

    long seq;
    final Map<String, Doc> docs = new LinkedHashMap<>();
    final Map<String, Long> deleted = new LinkedHashMap<>(), sent = new LinkedHashMap<>(), delAt = new LinkedHashMap<>();
    final Map<String, String> owner = new LinkedHashMap<>();
    final Map<String, Map<String, Object>> servers = new LinkedHashMap<>(), invites = new LinkedHashMap<>();
    final Map<String, Sess> sessions = new LinkedHashMap<>();
    final Map<String, Object> tgc = new LinkedHashMap<>();
    List<Object> tgQueue = new ArrayList<>();
    final Peer peer = new Peer();
    String keyHash;
    boolean batch;
    String lastBackupDay = "";
    String setupCode = "";
    /** --join: token va kod bilan ulanish kutilmoqda */
    volatile boolean joining;

    final Map<String, long[]> fails = new HashMap<>();
    final Map<String, List<Long>> regs = new HashMap<>();
    final Map<String, Set<String>> sentIds = new HashMap<>();
    final Map<String, Link> linkInfo = new ConcurrentHashMap<>();
    final Set<String> busy = Collections.newSetFromMap(new ConcurrentHashMap<String, Boolean>());
    final Map<String, Long> nextAt = new ConcurrentHashMap<>();
    final ExecutorService syncPool = Executors.newFixedThreadPool(6);
    Http http;
    volatile boolean running;
    volatile boolean flushing;

    public Core(Config cfg) {
        this.cfg = cfg;
        this.log = cfg.log;
        this.err = cfg.err;
        cfg.dir.mkdirs();
        dbFile = new File(cfg.dir, "db.json");
        sesFile = new File(cfg.dir, "sessions.json");
        tgFile = new File(cfg.dir, "telegram.json");
        bkDir = new File(cfg.dir, "zaxira");
        peerFile = new File(cfg.dir, "server.json");
        bkDir.mkdirs();
        load();
    }

    /* ---------- yordamchilar ---------- */
    @SafeVarargs
    static <T> List<T> list(T... a) { List<T> l = new ArrayList<>(); Collections.addAll(l, a); return l; }

    static Map<String, Object> M(Object o) { return Json.obj(o); }

    static List<Object> L(Object o) { List<Object> l = Json.arr(o); return l == null ? new ArrayList<Object>() : l; }

    static String S(Object o) { return Json.s(o); }

    static long N(Object o) { return Json.lng(o); }

    static boolean match(Pattern p, Object s) { return s instanceof String && p.matcher((String) s).matches(); }

    static Map<String, Object> copy(Map<String, Object> m) { return m == null ? new LinkedHashMap<String, Object>() : new LinkedHashMap<>(m); }

    static String cut(String s, int n) { return s.length() > n ? s.substring(0, n) : s; }

    static long now() { return System.currentTimeMillis(); }

    static long bump(Object o) { return Math.max(now(), N(o) + 1); }

    static String hex(byte[] b) {
        char[] h = "0123456789abcdef".toCharArray();
        StringBuilder s = new StringBuilder(b.length * 2);
        for (byte x : b) s.append(h[(x >> 4) & 15]).append(h[x & 15]);
        return s.toString();
    }

    static byte[] unhex(String s) {
        if (s == null || s.length() % 2 != 0) return null;
        byte[] b = new byte[s.length() / 2];
        for (int i = 0; i < b.length; i++) {
            int hi = Character.digit(s.charAt(2 * i), 16), lo = Character.digit(s.charAt(2 * i + 1), 16);
            if (hi < 0 || lo < 0) return null;
            b[i] = (byte) ((hi << 4) | lo);
        }
        return b;
    }

    static String sha(String s) {
        try { return hex(MessageDigest.getInstance("SHA-256").digest(s.getBytes(StandardCharsets.UTF_8))); } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static String hmac(String key, String msg) {
        try {
            Mac m = Mac.getInstance("HmacSHA256");
            m.init(new SecretKeySpec(key.getBytes(StandardCharsets.UTF_8), "HmacSHA256"));
            return hex(m.doFinal(msg.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) { throw new IllegalStateException(e); }
    }

    static String pinHash(String pin, String salt) {
        String h = sha(salt + ":" + pin);
        for (int i = 0; i < 2000; i++) h = sha(salt + h);
        return h;
    }

    static boolean sameHex(Object a, Object b) {
        byte[] x = unhex(S(a)), y = unhex(S(b));
        return x != null && y != null && x.length > 0 && x.length == y.length && MessageDigest.isEqual(x, y);
    }

    String rnd(int n) { byte[] b = new byte[n]; rng.nextBytes(b); return hex(b); }

    static String join(List<String> l, String sep) {
        StringBuilder b = new StringBuilder();
        for (String s : l) { if (b.length() > 0) b.append(sep); b.append(s); }
        return b.toString();
    }

    /* ---------- fayllar ---------- */
    static String readFile(File f) throws IOException {
        try (InputStream in = new FileInputStream(f)) {
            ByteArrayOutputStream o = new ByteArrayOutputStream();
            byte[] buf = new byte[65536];
            int k;
            while ((k = in.read(buf)) > 0) o.write(buf, 0, k);
            return new String(o.toByteArray(), StandardCharsets.UTF_8);
        }
    }

    static Object readJson(File f) {
        try { return Json.parse(readFile(f)); } catch (Exception e) { return null; }
    }

    /**
     * Baza fayllari buzilmasligi uchun: yangi nusxa avval .tmp ga yoziladi va diskka to'liq tushiriladi,
     * oldingi to'g'ri nusxa .bak bo'lib qoladi, keyin fayl bir zumda almashtiriladi.
     */
    static void writeFile(File f, String text) {
        File tmp = new File(f.getPath() + ".tmp");
        try (FileOutputStream o = new FileOutputStream(tmp)) {
            o.write(text.getBytes(StandardCharsets.UTF_8));
            o.getFD().sync();
        } catch (IOException e) { throw new IllegalStateException("Faylga yozib bo'lmadi: " + f + " (" + e.getMessage() + ")"); }
        if (f.exists()) {
            File bak = new File(f.getPath() + ".bak");
            try (FileInputStream in = new FileInputStream(f); FileOutputStream o = new FileOutputStream(bak)) {
                byte[] b = new byte[65536];
                int k;
                while ((k = in.read(b)) > 0) o.write(b, 0, k);
                o.getFD().sync();
            } catch (IOException e) { /* zaxira nusxa olinmadi, asosiy yozuv davom etadi */ }
        }
        if (!tmp.renameTo(f)) {
            f.delete();
            if (!tmp.renameTo(f)) throw new IllegalStateException("Faylga yozib bo'lmadi: " + f);
        }
        File bak = new File(f.getPath() + ".bak");
        if (!bak.exists()) {
            // birinchi yozuvda ham zaxira nusxa bo'lsin
            try (FileOutputStream o = new FileOutputStream(bak)) { o.write(text.getBytes(StandardCharsets.UTF_8)); o.getFD().sync(); }
            catch (IOException e) { /* */ }
        }
    }

    interface Check { boolean ok(Map<String, Object> m); }

    /** Faylni o'qiydi; buzilgan bo'lsa .bak, .tmp va berilgan zaxiralardan tiklaydi, buzilgan faylni alohida saqlab qo'yadi. */
    Map<String, Object> readSafe(File f, Check valid, List<File> extra) {
        boolean exists = f.exists();
        Map<String, Object> main = exists ? M(readJson(f)) : null;
        if (main != null && valid.ok(main)) return main;
        List<File> alts = new ArrayList<>();
        alts.add(new File(f.getPath() + ".bak"));
        alts.add(new File(f.getPath() + ".tmp"));
        if (extra != null) alts.addAll(extra);
        for (File alt : alts) {
            if (!alt.exists()) continue;
            Map<String, Object> o = M(readJson(alt));
            if (o == null || !valid.ok(o)) continue;
            if (exists) {
                f.renameTo(new File(f.getPath() + ".buzilgan-" + now()));
                err.line("DIQQAT: " + f.getName() + " buzilgan edi, " + alt.getName() + " nusxasidan tiklandi.");
            }
            try { writeFile(f, Json.str(o)); } catch (Exception e) { /* keyingi yozuvda tiklanadi */ }
            return o;
        }
        if (exists) {
            f.renameTo(new File(f.getPath() + ".buzilgan-" + now()));
            err.line("DIQQAT: " + f.getName() + " buzilgan va tiklab bo'lmadi.");
        }
        return null;
    }

    List<File> lastDailyBackups() {
        List<String> n = new ArrayList<>();
        String[] names = bkDir.list();
        if (names != null) for (String x : names) if (x.matches("^db-\\d{4}-\\d\\d-\\d\\d\\.json$")) n.add(x);
        Collections.sort(n, Collections.reverseOrder());
        List<File> out = new ArrayList<>();
        for (int i = 0; i < n.size() && i < 7; i++) out.add(new File(bkDir, n.get(i)));
        return out;
    }

    private void load() {
        Map<String, Object> d = readSafe(dbFile, m -> M(m.get("docs")) != null, lastDailyBackups());
        if (d != null && M(d.get("docs")) != null) {
            seq = N(d.get("seq"));
            for (Map.Entry<String, Object> e : M(d.get("docs")).entrySet()) {
                Map<String, Object> x = M(e.getValue());
                if (x != null && M(x.get("data")) != null) docs.put(e.getKey(), new Doc(N(x.get("seq")), M(x.get("data"))));
            }
            longs(d.get("deleted"), deleted);
            longs(d.get("sent"), sent);
            longs(d.get("delAt"), delAt);
            Map<String, Object> ow = M(d.get("owner"));
            if (ow != null) for (Map.Entry<String, Object> e : ow.entrySet()) owner.put(e.getKey(), S(e.getValue()));
            maps(d.get("servers"), servers);
            maps(d.get("invites"), invites);
        }
        Map<String, Object> s = readSafe(sesFile, m -> true, null);
        if (s != null) for (Map.Entry<String, Object> e : s.entrySet()) {
            Map<String, Object> v = M(e.getValue());
            if (v != null) sessions.put(e.getKey(), new Sess(S(v.get("uid")), N(v.get("until")), Boolean.TRUE.equals(v.get("off"))));
        }
        Map<String, Object> t = readSafe(tgFile, m -> true, null);
        tgc.put("token", "");
        tgc.put("chat", "");
        tgc.put("chatName", "");
        tgc.put("auto", true);
        if (t != null) {
            for (String k : new String[]{"token", "chat", "chatName"}) tgc.put(k, S(t.get(k)));
            tgc.put("auto", !Boolean.FALSE.equals(t.get("auto")));
            tgc.put("updatedAt", N(t.get("updatedAt")));
            tgQueue = L(t.get("queue"));
        }
        Map<String, Object> p = readSafe(peerFile, m -> m.get("id") instanceof String && m.get("secret") instanceof String, null);
        if (p != null && match(SRV_ID, p.get("id")) && S(p.get("secret")).length() == 64) {
            peer.id = S(p.get("id"));
            peer.secret = S(p.get("secret"));
            peer.name = S(p.get("name"));
            peer.url = S(p.get("url"));
            peer.cluster = S(p.get("cluster"));
            peer.joined = Boolean.TRUE.equals(p.get("joined"));
            peer.synced = Boolean.TRUE.equals(p.get("synced"));
            peer.blocked = Boolean.TRUE.equals(p.get("blocked"));
            for (Object o : L(p.get("seeds"))) if (o instanceof String) peer.seeds.add((String) o);
            Map<String, Object> si = M(p.get("seedIds"));
            if (si != null) for (Map.Entry<String, Object> e : si.entrySet()) peer.seedIds.put(e.getKey(), S(e.getValue()));
            Map<String, Object> li = M(p.get("links"));
            if (li != null) for (Map.Entry<String, Object> e : li.entrySet()) {
                Map<String, Object> v = M(e.getValue());
                if (v != null) peer.links.put(e.getKey(), new long[]{N(v.get("in")), N(v.get("out"))});
            }
        } else {
            peer.id = "srv-" + rnd(6);
            peer.secret = rnd(32);
        }
        keyHash = sha(peer.secret);
    }

    static void longs(Object o, Map<String, Long> to) {
        Map<String, Object> m = M(o);
        if (m != null) for (Map.Entry<String, Object> e : m.entrySet()) to.put(e.getKey(), N(e.getValue()));
    }

    static void maps(Object o, Map<String, Map<String, Object>> to) {
        Map<String, Object> m = M(o);
        if (m != null) for (Map.Entry<String, Object> e : m.entrySet()) if (M(e.getValue()) != null) to.put(e.getKey(), M(e.getValue()));
    }

    static String dayStr(long t) { return new SimpleDateFormat("yyyy-MM-dd", Locale.ROOT).format(new java.util.Date(t)); }

    void dailyBackup() {
        String day = dayStr(now());
        if (day.equals(lastBackupDay)) return;
        lastBackupDay = day;
        try {
            File f = new File(bkDir, "db-" + day + ".json");
            if (!f.exists() && dbFile.exists()) writeFile(f, readFile(dbFile));
            List<String> old = new ArrayList<>();
            String[] names = bkDir.list();
            if (names != null) for (String n : names) if (n.matches("^db-\\d{4}-\\d\\d-\\d\\d\\.json$")) old.add(n);
            Collections.sort(old);
            while (old.size() > 60) new File(bkDir, old.remove(0)).delete();
        } catch (Exception e) { err.line("Kunlik zaxira olinmadi: " + e.getMessage()); }
    }

    synchronized void saveDb() {
        dailyBackup();
        Map<String, Object> d = new LinkedHashMap<>();
        d.put("seq", seq);
        Map<String, Object> dd = new LinkedHashMap<>();
        for (Map.Entry<String, Doc> e : docs.entrySet()) dd.put(e.getKey(), Json.map("seq", e.getValue().seq, "data", e.getValue().data));
        d.put("docs", dd);
        d.put("deleted", deleted);
        d.put("sent", sent);
        d.put("owner", owner);
        d.put("delAt", delAt);
        d.put("servers", servers);
        d.put("invites", invites);
        writeFile(dbFile, Json.str(d));
    }

    synchronized void saveSessions() {
        Map<String, Object> o = new LinkedHashMap<>();
        for (Map.Entry<String, Sess> e : sessions.entrySet()) {
            Sess v = e.getValue();
            Map<String, Object> m = Json.map("uid", v.uid, "until", v.until);
            if (v.off) m.put("off", true);
            o.put(e.getKey(), m);
        }
        writeFile(sesFile, Json.str(o));
    }

    synchronized void saveTg() {
        Map<String, Object> o = new LinkedHashMap<>(tgc);
        o.put("queue", tgQueue);
        writeFile(tgFile, Json.str(o));
    }

    synchronized void savePeer() {
        Map<String, Object> o = new LinkedHashMap<>();
        o.put("id", peer.id);
        o.put("secret", peer.secret);
        o.put("name", peer.name);
        o.put("url", peer.url);
        o.put("cluster", peer.cluster);
        o.put("joined", peer.joined);
        o.put("synced", peer.synced);
        o.put("blocked", peer.blocked);
        o.put("seeds", peer.seeds);
        o.put("seedIds", peer.seedIds);
        Map<String, Object> li = new LinkedHashMap<>();
        for (Map.Entry<String, long[]> e : peer.links.entrySet()) li.put(e.getKey(), Json.map("in", e.getValue()[0], "out", e.getValue()[1]));
        o.put("links", li);
        writeFile(peerFile, Json.str(o));
    }

    /* ---------- ma'lumotlar ---------- */
    Map<String, Object> doc(String id) { Doc d = docs.get(id); return d == null ? null : d.data; }

    Map<String, Object> settings() {
        Map<String, Object> s = doc("settings");
        return s != null ? s : Json.map("users", new ArrayList<Object>());
    }

    List<Map<String, Object>> usersAll() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Object o : L(settings().get("users"))) if (M(o) != null) out.add(M(o));
        return out;
    }

    static Map<String, Object> pub(Map<String, Object> u) {
        return Json.map("id", u.get("id"), "name", u.get("name"), "login", S(u.get("login")), "role", u.get("role"), "status", u.get("status"), "createdAt", u.get("createdAt"));
    }

    Map<String, Object> stripDoc(String id, Map<String, Object> d) {
        if (d != null && sent.containsKey(id) && !id.equals("settings")) {
            Map<String, Object> c = copy(d);
            c.put("tgSentAt", sent.get(id));
            return c;
        }
        if (!id.equals("settings") || d == null) return d;
        Map<String, Object> c = copy(d);
        List<Object> us = new ArrayList<>();
        for (Object o : L(d.get("users"))) if (M(o) != null) us.add(pub(M(o)));
        c.put("users", us);
        return c;
    }

    void putDoc(String id, Map<String, Object> data) {
        seq++;
        docs.put(id, new Doc(seq, data));
        deleted.remove(id);
        delAt.remove(id);
        if (!batch) saveDb();
    }

    void delDoc(String id, long at) {
        if (!docs.containsKey(id)) return;
        seq++;
        docs.remove(id);
        sent.remove(id);
        owner.remove(id);
        deleted.put(id, seq);
        delAt.put(id, at > 0 ? at : now());
        if (!batch) saveDb();
    }

    void setUsers(List<Object> users) {
        Map<String, Object> s = copy(settings());
        s.put("users", users);
        s.put("updatedAt", Math.max(now(), N(s.get("updatedAt")) + 1));
        putDoc("settings", s);
    }

    /* ---------- sessiyalar ---------- */
    String newSession(String uid) {
        String tok = rnd(24);
        sessions.put(sha(tok), new Sess(uid, now() + SESSION_MS, false));
        long t = now();
        sessions.entrySet().removeIf(e -> e.getValue().until < t);
        saveSessions();
        return tok;
    }

    static final Pattern BEARER = Pattern.compile("^Bearer ([a-f0-9]{48})$");

    /** [user, key] yoki null */
    Object[] auth(Http.Req q) {
        Matcher m = BEARER.matcher(q.header("authorization"));
        if (!m.matches()) return null;
        String key = sha(m.group(1));
        Sess s = sessions.get(key);
        if (s == null || s.off || s.until < now()) return null;
        for (Map<String, Object> u : usersAll()) if (s.uid.equals(u.get("id"))) return "active".equals(u.get("status")) ? new Object[]{u, key} : null;
        return null;
    }

    void dropSessionsOf(String uid) {
        boolean ch = false;
        for (Sess v : sessions.values()) if (v.uid.equals(uid) && !v.off) { v.off = true; ch = true; }
        if (ch) saveSessions();
    }

    /* PIN taxminlashdan himoya */
    long locked(String key) {
        long[] f = fails.get(key);
        return f != null && f[1] > now() ? (f[1] - now() + 999) / 1000 : 0;
    }

    void failed(String key, long cap) {
        long t = now();
        long[] f = fails.get(key);
        if (f == null || t - f[3] > DAY) f = new long[]{0, 0, 0, t};
        f[0]++;
        f[3] = t;
        if (f[0] >= 5) { f[0] = 0; f[1] = t + Math.min(60000L * (1L << Math.min(f[2], 20)), cap > 0 ? cap : DAY); f[2]++; }
        fails.put(key, f);
        if (fails.size() > 20000) fails.entrySet().removeIf(e -> t - e.getValue()[3] > DAY);
    }

    static String waitTxt(long sec) { return sec < 120 ? sec + " soniyadan" : sec < 7200 ? ((sec + 59) / 60) + " daqiqadan" : ((sec + 3599) / 3600) + " soatdan"; }

    String clientIp(Http.Req q) {
        if (cfg.trustProxy) {
            String[] xf = q.header("x-forwarded-for").split(",");
            for (int i = xf.length - 1; i >= 0; i--) if (!xf[i].trim().isEmpty()) return xf[i].trim();
        }
        return q.remote;
    }

    void ensureSetupCode() {
        if (!cfg.publicMode || !usersAll().isEmpty()) { setupCode = ""; return; }
        File f = new File(cfg.dir, "sozlash-kodi.txt");
        if (setupCode.isEmpty()) {
            try { setupCode = readFile(f).trim(); } catch (IOException e) { setupCode = ""; }
            if (!setupCode.matches("^\\d{8}$")) {
                setupCode = String.valueOf(10000000 + rng.nextInt(90000000));
                writeFile(f, setupCode + "\n");
            }
        }
    }

    /** Birinchi adminni yaratish uchun kod (telefon ekranida ko'rsatiladi); kerak bo'lmasa bo'sh. */
    public synchronized String setupCode() { ensureSetupCode(); return setupCode; }

    void setupDone() { setupCode = ""; new File(cfg.dir, "sozlash-kodi.txt").delete(); }

    String codeOk(Http.Req q, Object code) {
        if (!cfg.publicMode) return "";
        String ip = clientIp(q);
        long w = locked("setup:" + ip);
        if (w > 0) return "Ko'p marta xato kiritildi. " + waitTxt(w) + " keyin urinib ko'ring.";
        ensureSetupCode();
        byte[] a = S(code).trim().getBytes(StandardCharsets.UTF_8), b = setupCode.getBytes(StandardCharsets.UTF_8);
        if (a.length == b.length && MessageDigest.isEqual(a, b)) return "";
        failed("setup:" + ip, 0);
        return "Sozlash kodi noto'g'ri. U serverni birinchi ishga tushirganda ekranda chiqqan.";
    }

    /* ---------- yozish huquqlari ---------- */
    static final List<String> MANAGER_FIELDS = list("pumps", "tanks", "priceLog");
    static final List<String> OPERATOR_FIELDS = list("attendants");

    /** [List users] yoki [null, xato] */
    Object[] mergeUsers(Object incomingO, List<Map<String, Object>> stored, Map<String, Object> actor, Object removed) {
        List<Object> incoming = Json.arr(incomingO);
        if (incoming == null) return new Object[]{null, "Xodimlar ro'yxati noto'g'ri"};
        List<Object> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (Object o : incoming) {
            Map<String, Object> u = M(o);
            if (u == null || !match(ID_RE, u.get("id")) || seen.contains((String) u.get("id"))) continue;
            String id = (String) u.get("id");
            seen.add(id);
            Map<String, Object> old = null;
            for (Map<String, Object> x : stored) if (id.equals(x.get("id"))) { old = x; break; }
            String nm = S(u.get("name"));
            if (nm.isEmpty() && old != null) nm = S(old.get("name"));
            String name = cut(nm.trim(), 80);
            String role = ROLES.contains(u.get("role")) ? (String) u.get("role") : old != null ? S(old.get("role")) : "operator";
            String status = list("active", "pending", "blocked").contains(u.get("status")) ? (String) u.get("status") : old != null ? S(old.get("status")) : "active";
            Object salt = old != null ? old.get("salt") : null, hash = old != null ? old.get("hash") : null;
            if (match(HEX64, u.get("hash")) && u.get("salt") instanceof String && ((String) u.get("salt")).matches("^[a-f0-9]{8,64}$")) { salt = u.get("salt"); hash = u.get("hash"); }
            if (name.isEmpty() || S(salt).isEmpty() || S(hash).isEmpty()) continue;
            Object created = u.get("createdAt");
            if (N(created) == 0 && !(created instanceof String && !((String) created).isEmpty())) created = old != null && old.get("createdAt") != null ? old.get("createdAt") : (Object) now();
            String login = u.containsKey("login") ? normLogin(u.get("login")) : old != null ? normLogin(old.get("login")) : "";
            if (!login.isEmpty() && !loginOk(login)) login = old != null ? normLogin(old.get("login")) : "";
            Map<String, Object> nu = Json.map("id", id, "name", name, "role", role, "status", status, "salt", salt, "hash", hash, "createdAt", created);
            if (!login.isEmpty()) nu.put("login", login);
            out.add(nu);
        }
        Set<String> del = new HashSet<>();
        for (Object o : L(removed)) del.add(String.valueOf(o));
        for (Map<String, Object> u : stored) if (!seen.contains(S(u.get("id"))) && !del.contains(S(u.get("id")))) out.add(u);
        for (Object o : out) {
            String l = normLogin(M(o).get("login"));
            if (!l.isEmpty() && loginTaken(out, l, S(M(o).get("id")))) return new Object[]{null, "Bu login band: " + l};
        }
        boolean anyAdmin = false, meAdmin = false;
        for (Object o : out) {
            Map<String, Object> u = M(o);
            if ("admin".equals(u.get("role")) && "active".equals(u.get("status"))) {
                anyAdmin = true;
                if (S(u.get("id")).equals(actor.get("id"))) meAdmin = true;
            }
        }
        if (!anyAdmin) return new Object[]{null, "Kamida bitta faol tizim admini qolishi kerak"};
        if (!meAdmin) return new Object[]{null, "O'zingizni admin ro'yxatidan chiqarib bo'lmaydi"};
        return new Object[]{out, null};
    }

    /** null = yaxshi, aks holda [status, xato] */
    @SuppressWarnings("unchecked")
    Object[] writeSettings(Map<String, Object> actor, Map<String, Object> data) {
        Map<String, Object> cur = settings();
        String role = S(actor.get("role"));
        Map<String, Object> next;
        if (role.equals("admin")) {
            Object[] r = mergeUsers(data.get("users"), usersAll(), actor, data.get("_delUsers"));
            if (r[1] != null) return new Object[]{400, r[1]};
            next = copy(data);
            next.put("users", r[0]);
            next.remove("_delUsers");
            List<Object> after = (List<Object>) r[0];
            for (Map<String, Object> u : usersAll()) {
                Map<String, Object> n = null;
                for (Object o : after) if (S(M(o).get("id")).equals(u.get("id"))) { n = M(o); break; }
                if (!S(u.get("id")).equals(actor.get("id")) && (n == null || !"active".equals(n.get("status")) || !S(n.get("role")).equals(u.get("role")) || !S(n.get("hash")).equals(u.get("hash")))) dropSessionsOf(S(u.get("id")));
            }
        } else {
            List<String> allowed = role.equals("manager") ? MANAGER_FIELDS : role.equals("operator") ? OPERATOR_FIELDS : new ArrayList<String>();
            if (allowed.isEmpty()) return new Object[]{403, "Sozlamalarni o'zgartirishga ruxsat yo'q"};
            next = copy(cur);
            for (String f : allowed) if (data.containsKey(f)) next.put(f, data.get(f));
            next.put("users", new ArrayList<Object>(usersAll()));
        }
        next.put("updatedAt", data.get("updatedAt"));
        putDoc("settings", next);
        return null;
    }

    static boolean canWrite(Map<String, Object> actor, String id, Map<String, Object> data, Map<String, Object> stored) {
        String r = S(actor.get("role"));
        if (id.equals("settings")) return true;
        if (id.startsWith("k-")) return r.equals("admin") || r.equals("manager");
        if (r.equals("admin")) return true;
        if (!r.equals("operator")) return false;
        if (data == null) return false;
        return stored == null || !"closed".equals(stored.get("status"));
    }

    /* ---------- Telegram ---------- */
    boolean tgReady() { return match(TG_TOKEN, tgc.get("token")) && match(TG_CHAT, S(tgc.get("chat"))); }

    static List<String> chunks(String text) {
        List<String> out = new ArrayList<>();
        String cur = "";
        for (String line : text.split("\n", -1)) {
            if ((cur + "\n" + line).length() > 3900 && !cur.isEmpty()) { out.add(cur); cur = line; }
            else cur = cur.isEmpty() ? line : cur + "\n" + line;
        }
        if (!cur.isEmpty()) out.add(cur);
        return out;
    }

    Map<String, Object> tgCall(String method, Map<String, String> params) throws IOException {
        StringBuilder b = new StringBuilder();
        for (Map.Entry<String, String> e : params.entrySet()) {
            if (b.length() > 0) b.append('&');
            b.append(URLEncoder.encode(e.getKey(), "UTF-8")).append('=').append(URLEncoder.encode(e.getValue(), "UTF-8"));
        }
        String token;
        synchronized (this) { token = S(tgc.get("token")); }
        Http.Reply r = Http.post("https://api.telegram.org/bot" + token + "/" + method, "application/x-www-form-urlencoded", b.toString().getBytes(StandardCharsets.UTF_8), null, 15000);
        if (r.json.isEmpty()) return Json.map("ok", false, "description", "HTTP " + r.status);
        return r.json;
    }

    /** "ok", "offline" yoki "err:..." */
    String tgPost(String text) {
        try {
            String chat;
            synchronized (this) { chat = S(tgc.get("chat")); }
            for (String c : chunks(text)) {
                Map<String, String> p = new LinkedHashMap<>();
                p.put("chat_id", chat);
                p.put("text", c);
                Map<String, Object> j = tgCall("sendMessage", p);
                if (!Boolean.TRUE.equals(j.get("ok"))) return "err:" + (S(j.get("description")).isEmpty() ? "xato" : S(j.get("description")));
            }
            return "ok";
        } catch (IOException e) { return "offline"; }
    }

    void tgFlush() {
        synchronized (this) {
            if (flushing || !tgReady() || tgQueue.isEmpty()) return;
            flushing = true;
        }
        try {
            while (true) {
                Map<String, Object> q;
                synchronized (this) { if (tgQueue.isEmpty()) break; q = M(tgQueue.get(0)); }
                String r = q == null ? "ok" : tgPost(S(q.get("text")));
                if (r.equals("offline")) break;
                synchronized (this) {
                    if (!tgQueue.isEmpty()) tgQueue.remove(0);
                    saveTg();
                    if (r.equals("ok") && q != null && !S(q.get("shiftId")).isEmpty()) markSent(S(q.get("shiftId")));
                }
            }
        } finally { synchronized (this) { flushing = false; } }
    }

    void markSent(String shiftId) {
        Doc d = docs.get(shiftId);
        if (d == null || shiftId.equals("settings") || shiftId.startsWith("k-")) return;
        sent.put(shiftId, now());
        seq++;
        d.seq = seq;
        saveDb();
    }

    /* ---------- bir nechta server ---------- */
    static String normUrl(Object u) {
        String a = S(u).trim().replaceAll("/+$", "");
        if (a.isEmpty()) return "";
        if (!a.toLowerCase(Locale.ROOT).matches("^https?://.*")) {
            String host = a.split("[/:]")[0];
            a = (host.matches("^[\\d.]+$") || host.equals("localhost") ? "http://" : "https://") + a;
            if (a.matches("(?i)^http://[^/:]+$")) a += ":8080";
        }
        try {
            URL x = new URL(a);
            String p = x.getProtocol().toLowerCase(Locale.ROOT);
            if (!p.equals("http") && !p.equals("https") || x.getHost().isEmpty()) return "";
            int port = x.getPort();
            if (port == x.getDefaultPort()) port = -1;
            return p + "://" + x.getHost().toLowerCase(Locale.ROOT) + (port == -1 ? "" : ":" + port);
        } catch (Exception e) { return ""; }
    }

    static List<String> lanIps() {
        List<String> out = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> en = NetworkInterface.getNetworkInterfaces();
            while (en != null && en.hasMoreElements()) {
                NetworkInterface ni = en.nextElement();
                try { if (!ni.isUp() || ni.isLoopback()) continue; } catch (Exception e) { continue; }
                Enumeration<InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    InetAddress a = as.nextElement();
                    if (a instanceof Inet4Address && !a.isLoopbackAddress() && !a.isLinkLocalAddress()) out.add(a.getHostAddress());
                }
            }
        } catch (Exception e) { /* tarmoq yo'q */ }
        return out;
    }

    List<String> myUrls() {
        Set<String> out = new LinkedHashSet<>();
        if (!peer.url.isEmpty()) out.add(peer.url);
        if (cfg.host.equals("0.0.0.0") || cfg.host.equals("::")) for (String ip : lanIps()) out.add("http://" + ip + ":" + cfg.port);
        else if (!cfg.host.equals("127.0.0.1") && !cfg.host.equals("localhost")) out.add("http://" + cfg.host + ":" + cfg.port);
        if (!cfg.testUrl.isEmpty()) out.add(cfg.testUrl);
        List<String> l = new ArrayList<>(out);
        return l.size() > 6 ? new ArrayList<>(l.subList(0, 6)) : l;
    }

    synchronized Map<String, Object> selfEntry() {
        long t = now();
        Map<String, Object> e = servers.get(peer.id);
        List<String> urls = myUrls();
        if (e == null) {
            e = Json.map("id", peer.id, "name", peer.name, "device", cfg.device, "version", VERSION, "keyHash", keyHash, "urls", urls, "via", "",
                    "createdAt", t, "updatedAt", t, "status", "active", "stAt", t, "lastSeen", t);
            servers.put(peer.id, e);
        }
        if (!S(e.get("name")).equals(peer.name) || !S(e.get("device")).equals(cfg.device) || !S(e.get("version")).equals(VERSION) || !S(e.get("keyHash")).equals(keyHash) || !Json.str(e.get("urls")).equals(Json.str(urls))) {
            e.put("name", peer.name);
            e.put("device", cfg.device);
            e.put("version", VERSION);
            e.put("keyHash", keyHash);
            e.put("urls", urls);
            e.put("updatedAt", bump(e.get("updatedAt")));
        }
        e.put("lastSeen", t);
        return e;
    }

    public synchronized String joinWait() {
        if (peer.blocked) return "Bu server tizim admini tomonidan bloklangan.";
        if (joining) return "Bu server tizimga ulanmoqda.";
        if (peer.joined && !peer.synced) return "Bu server boshqa serverlardan ma'lumot olmoqda. Bir oz kuting.";
        return "";
    }

    static List<String> cleanUrls(Object a) {
        List<String> out = new ArrayList<>();
        for (Object o : L(a)) { String u = normUrl(o); if (!u.isEmpty() && out.size() < 6) out.add(u); }
        return out;
    }

    synchronized boolean mergeServers(Object listO) {
        boolean ch = false;
        for (Object o : L(listO)) {
            Map<String, Object> r = M(o);
            if (r == null || !match(SRV_ID, r.get("id")) || !match(HEX64, r.get("keyHash"))) continue;
            String id = (String) r.get("id");
            Map<String, Object> l = servers.get(id);
            Map<String, Object> self = Json.map("name", cut(S(r.get("name")), 60), "device", cut(S(r.get("device")), 80), "version", cut(S(r.get("version")), 10), "keyHash", r.get("keyHash"),
                    "urls", cleanUrls(r.get("urls")), "via", cut(S(r.get("via")), 20), "createdAt", N(r.get("createdAt")), "updatedAt", N(r.get("updatedAt")));
            String st = list("active", "blocked", "removed").contains(r.get("status")) ? (String) r.get("status") : "blocked";
            long stAt = N(r.get("stAt")), seen = N(r.get("lastSeen"));
            if (l == null) {
                Map<String, Object> n = Json.map("id", id);
                n.putAll(self);
                n.put("status", st);
                n.put("stAt", stAt);
                n.put("lastSeen", seen);
                servers.put(id, n);
                ch = true;
                continue;
            }
            if (!id.equals(peer.id) && N(self.get("updatedAt")) > N(l.get("updatedAt"))) { l.putAll(self); ch = true; }
            if (stAt > N(l.get("stAt"))) { l.put("status", st); l.put("stAt", stAt); ch = true; }
            if (seen > N(l.get("lastSeen"))) l.put("lastSeen", seen);
        }
        if (ch && servers.get(peer.id) != null) setBlocked(!"active".equals(servers.get(peer.id).get("status")));
        return ch;
    }

    synchronized boolean mergeInvites(Object listO) {
        boolean ch = false;
        for (Object o : L(listO)) {
            Map<String, Object> r = M(o);
            if (r == null || !S(r.get("id")).matches("^inv-[a-f0-9]{8}$") || !match(HEX64, r.get("tokHash")) || !match(HEX64, r.get("codeHash"))) continue;
            String st = list("open", "used", "cancelled").contains(r.get("status")) ? (String) r.get("status") : "cancelled";
            Map<String, Object> c = Json.map("id", r.get("id"), "name", cut(S(r.get("name")), 60), "tokHash", r.get("tokHash"), "codeHash", r.get("codeHash"), "status", st,
                    "exp", N(r.get("exp")), "usedBy", cut(S(r.get("usedBy")), 20), "by", cut(S(r.get("by")), 40), "createdAt", N(r.get("createdAt")), "updatedAt", N(r.get("updatedAt")));
            Map<String, Object> l = invites.get(S(r.get("id")));
            if (l == null) { invites.put(S(r.get("id")), c); ch = true; continue; }
            if (!"open".equals(l.get("status")) && st.equals("open")) continue;
            if (N(c.get("updatedAt")) > N(l.get("updatedAt")) || ("open".equals(l.get("status")) && !st.equals("open"))) { invites.put(S(r.get("id")), c); ch = true; }
        }
        final long old = now() - 30 * DAY;
        if (invites.values().removeIf(v -> N(v.get("exp")) < old)) ch = true;
        return ch;
    }

    synchronized Map<String, Object> sessionsOut() {
        long t = now();
        Map<String, Object> out = new LinkedHashMap<>();
        for (Map.Entry<String, Sess> e : sessions.entrySet()) {
            Sess v = e.getValue();
            if (v.until > t) out.put(e.getKey(), Json.map("uid", v.uid, "until", v.until, "off", v.off));
        }
        return out;
    }

    synchronized boolean mergeSessions(Object o) {
        Map<String, Object> m = M(o);
        if (m == null) return false;
        boolean ch = false;
        long t = now();
        for (Map.Entry<String, Object> e : m.entrySet()) {
            Map<String, Object> v = M(e.getValue());
            if (!HEX64.matcher(e.getKey()).matches() || v == null || !(v.get("uid") instanceof String) || !(Json.num(v.get("until")) > t)) continue;
            long until = Math.min(N(v.get("until")), t + SESSION_MS + 60000);
            boolean off = Boolean.TRUE.equals(v.get("off"));
            Sess l = sessions.get(e.getKey());
            if (l == null) { sessions.put(e.getKey(), new Sess((String) v.get("uid"), until, off)); ch = true; continue; }
            if (off && !l.off) { l.off = true; ch = true; }
            if (until > l.until) { l.until = until; ch = true; }
        }
        if (ch) saveSessions();
        return ch;
    }

    synchronized Map<String, Object> tgOut() {
        return Json.map("token", S(tgc.get("token")), "chat", S(tgc.get("chat")), "chatName", S(tgc.get("chatName")), "auto", !Boolean.FALSE.equals(tgc.get("auto")), "updatedAt", N(tgc.get("updatedAt")));
    }

    synchronized boolean mergeTg(Object o) {
        Map<String, Object> m = M(o);
        if (m == null || !(Json.num(m.get("updatedAt")) > N(tgc.get("updatedAt")))) return false;
        if (!S(m.get("token")).isEmpty() && !match(TG_TOKEN, S(m.get("token")))) return false;
        if (!S(m.get("chat")).isEmpty() && !match(TG_CHAT, S(m.get("chat")))) return false;
        tgc.put("token", S(m.get("token")));
        tgc.put("chat", S(m.get("chat")));
        tgc.put("chatName", cut(S(m.get("chatName")), 80));
        tgc.put("auto", !Boolean.FALSE.equals(m.get("auto")));
        tgc.put("updatedAt", N(m.get("updatedAt")));
        saveTg();
        return true;
    }

    synchronized Map<String, Object> metaOut() {
        selfEntry();
        return Json.map("servers", new ArrayList<Object>(servers.values()), "invites", new ArrayList<Object>(invites.values()), "sessions", sessionsOut(), "tg", tgOut());
    }

    synchronized void mergeMeta(Map<String, Object> j) {
        mergeServers(j.get("servers"));
        mergeInvites(j.get("invites"));
        mergeSessions(j.get("sessions"));
        mergeTg(j.get("tg"));
    }

    /** [docs, seq, more] */
    synchronized Object[] outChanges(long since) {
        List<Map<String, Object>> items = new ArrayList<>();
        for (Map.Entry<String, Doc> e : docs.entrySet()) {
            Doc d = e.getValue();
            if (d.seq > since) {
                Long s = sent.get(e.getKey());
                String ow = owner.get(e.getKey());
                items.add(Json.map("seq", d.seq, "id", e.getKey(), "data", d.data, "sent", s == null ? 0L : s, "owner", ow == null ? "" : ow));
            }
        }
        for (Map.Entry<String, Long> e : deleted.entrySet()) if (e.getValue() > since) {
            Long a = delAt.get(e.getKey());
            items.add(Json.map("seq", e.getValue(), "id", e.getKey(), "delAt", a == null ? 0L : a));
        }
        Collections.sort(items, (a, b) -> Long.compare(N(a.get("seq")), N(b.get("seq"))));
        boolean more = items.size() > SYNC_LIMIT;
        List<Map<String, Object>> part = more ? new ArrayList<>(items.subList(0, SYNC_LIMIT)) : items;
        return new Object[]{part, more ? N(part.get(part.size() - 1).get("seq")) : seq, more};
    }

    synchronized int applyChanges(Object docsO) {
        int n = 0;
        batch = true;
        try {
            for (Object o : L(docsO)) {
                Map<String, Object> r = M(o);
                if (r == null || !match(ID_RE, r.get("id"))) continue;
                String id = (String) r.get("id");
                Doc cur = docs.get(id);
                double curAt = cur != null ? Json.num(cur.data.get("updatedAt")) : -1;
                long da = delAt.containsKey(id) ? delAt.get(id) : 0;
                Map<String, Object> data = M(r.get("data"));
                if (data != null) {
                    double at = Json.num(data.get("updatedAt"));
                    if (at > curAt && at > da) {
                        if (id.equals("settings") && Json.arr(data.get("users")) == null) continue;
                        putDoc(id, data);
                        n++;
                    }
                    if (r.get("owner") instanceof String && !((String) r.get("owner")).isEmpty() && !owner.containsKey(id) && docs.containsKey(id)) owner.put(id, (String) r.get("owner"));
                    long sentAt = N(r.get("sent"));
                    Long ps = sent.get(id);
                    if (sentAt > (ps == null ? 0 : ps) && docs.containsKey(id) && !id.equals("settings")) {
                        sent.put(id, sentAt);
                        seq++;
                        docs.get(id).seq = seq;
                        n++;
                    }
                } else if (N(r.get("delAt")) > 0 && !id.equals("settings")) {
                    long at = N(r.get("delAt"));
                    if (cur != null && at >= curAt) { delDoc(id, at); n++; }
                    else if (cur == null && at > da) { seq++; deleted.put(id, seq); delAt.put(id, at); n++; }
                }
            }
        } finally { batch = false; }
        return n;
    }

    static final Pattern PEER_AUTH = Pattern.compile("^Peer (srv-[a-f0-9]{12}):([a-f0-9]{64})$");

    Map<String, Object> peerAuth(Http.Req q) {
        Matcher m = PEER_AUTH.matcher(q.header("authorization"));
        if (!m.matches()) return null;
        Map<String, Object> e = servers.get(m.group(1));
        if (e == null || !sameHex(sha(m.group(2)), e.get("keyHash"))) return null;
        return e;
    }

    static final String TOK_ABC = "ABCDEFGHJKLMNPQRSTUVWXYZ23456789";

    String newInviteToken() {
        byte[] b = new byte[16];
        rng.nextBytes(b);
        StringBuilder s = new StringBuilder("ZS-");
        for (int i = 0; i < 16; i++) {
            s.append(TOK_ABC.charAt((b[i] & 0xff) % 32));
            if (i % 4 == 3 && i < 15) s.append('-');
        }
        return s.toString();
    }

    static String normTok(Object t) { return S(t).toUpperCase(Locale.ROOT).replaceAll("[^A-Z0-9]", "").replaceFirst("^ZS", ""); }

    static String tokHashOf(Object t) { return sha("zs-token:" + normTok(t)); }

    static String codeHashOf(Object t, Object c) { return sha("zs-code:" + normTok(t) + ":" + S(c).replaceAll("\\D", "")); }

    static boolean okId(Object id) { return match(SRV_ID, id); }

    synchronized void setBlocked(boolean bl) {
        if (peer.blocked == bl) return;
        peer.blocked = bl;
        savePeer();
        log.line(bl ? "  DIQQAT: tizim admini bu serverni blokladi. Mijozlar qabul qilinmaydi." : "  Bu serverga yana ruxsat berildi.");
    }

    void peerApi(Http.Req q, Http.Res r, String p, String m) throws IOException {
        if (m.equals("POST") && p.equals("peer/hello")) {
            Map<String, Object> b = q.json(2000);
            synchronized (this) {
                if (peer.cluster.isEmpty() || joining) { r.json(503, Json.map("error", "Server hali tizimga ulanmagan")); return; }
                String nonce = S(b.get("nonce"));
                if (!nonce.matches("^[a-f0-9]{32,64}$")) { r.json(400, Json.map("error", "So'rov noto'g'ri")); return; }
                r.json(200, Json.map("id", peer.id, "name", peer.name, "proto", PROTO, "proof", hmac(peer.cluster, "hello:" + nonce + ":" + peer.id)));
            }
            return;
        }
        if (m.equals("POST") && p.equals("peer/adopt")) {
            if (!cfg.publicMode) { r.json(403, Json.map("error", "Faqat internet server shu tarzda qo'shiladi")); return; }
            Map<String, Object> b = q.json(20000);
            synchronized (this) {
                boolean others = false;
                for (Map<String, Object> x : servers.values()) if (!peer.id.equals(x.get("id")) && !"removed".equals(x.get("status"))) others = true;
                if (joining || peer.joined || !usersAll().isEmpty() || !docs.isEmpty() || others) { r.json(409, Json.map("error", "Bu server bo'sh emas: unda allaqachon ma'lumot yoki boshqa tizim bor")); return; }
                String ce = codeOk(q, b.get("code"));
                if (!ce.isEmpty()) { r.json(403, Json.map("error", ce)); return; }
                String id = S(b.get("id")), kh = S(b.get("keyHash")), cl = S(b.get("cluster"));
                if (!okId(id) || id.equals(peer.id) || !HEX64.matcher(kh).matches() || !HEX64.matcher(cl).matches()) { r.json(400, Json.map("error", "So'rov noto'g'ri")); return; }
                long t = now();
                peer.cluster = cl; peer.joined = true; peer.synced = false; peer.blocked = false;
                peer.seeds = new ArrayList<>(); peer.seedIds = new LinkedHashMap<>(); peer.links = new LinkedHashMap<>();
                savePeer();
                servers.clear();
                String nm = cut(S(b.get("name")).trim(), 60).trim();
                servers.put(id, Json.map("id", id, "name", nm.isEmpty() ? "Server" : nm, "device", cut(S(b.get("device")), 80), "version", cut(S(b.get("version")), 10),
                        "keyHash", kh, "urls", cleanUrls(b.get("urls")), "via", "", "createdAt", t, "updatedAt", t, "status", "active", "stAt", t, "lastSeen", t));
                selfEntry();
                saveDb();
                setupDone();
                log.line("  Bu server " + servers.get(id).get("name") + " tizimiga internet server sifatida qo'shildi. Ma'lumotlar kutilmoqda...");
                r.json(200, Json.map("status", "active", "id", peer.id, "name", peer.name, "keyHash", keyHash, "urls", myUrls(), "proto", PROTO));
            }
            return;
        }
        if (m.equals("POST") && p.equals("peer/join")) {
            synchronized (this) {
                if (peer.cluster.isEmpty() || joining || (peer.joined && !peer.synced)) { r.json(503, Json.map("error", "Bu server hali tayyor emas. Boshqa server manzilini kiriting")); return; }
                if (peer.blocked) { r.json(403, Json.map("error", "Bu server bloklangan. Boshqa server manzilini kiriting")); return; }
            }
            String ip = clientIp(q);
            synchronized (this) {
                long w = locked("join:" + ip);
                if (w > 0) { r.json(429, Json.map("error", "Ko'p marta xato kiritildi. " + waitTxt(w) + " keyin urinib ko'ring.")); return; }
            }
            Map<String, Object> b = q.json(20000);
            synchronized (this) {
                String id = S(b.get("id")), kh = S(b.get("keyHash"));
                if (!okId(id) || !HEX64.matcher(kh).matches()) { r.json(400, Json.map("error", "So'rov noto'g'ri")); return; }
                if (id.equals(peer.id) || servers.containsKey(id)) { r.json(409, Json.map("error", "Bu server allaqachon ro'yxatda bor")); return; }
                String th = tokHashOf(b.get("token"));
                Map<String, Object> inv = null;
                for (Map<String, Object> x : invites.values()) if (th.equals(x.get("tokHash"))) { inv = x; break; }
                if (inv == null || normTok(b.get("token")).length() != 16) { joinBad(r, ip, "Token noto'g'ri. Uni tizim admini Zapravka ilovasida (Sozlamalar > Serverlar) yaratadi.", true); return; }
                if ("used".equals(inv.get("status"))) { joinBad(r, ip, "Bu token allaqachon ishlatilgan. Admin yangi token yaratsin.", true); return; }
                if (!"open".equals(inv.get("status"))) { joinBad(r, ip, "Bu token bekor qilingan. Admin yangi token yaratsin.", true); return; }
                if (N(inv.get("exp")) < now()) { joinBad(r, ip, "Tokenning muddati o'tgan. Admin yangi token yaratsin.", true); return; }
                if (!sameHex(codeHashOf(b.get("token"), b.get("code")), inv.get("codeHash"))) {
                    long f = N(inv.get("fails")) + 1;
                    inv.put("fails", f);
                    if (f >= 5) {
                        inv.put("status", "cancelled");
                        inv.put("updatedAt", bump(inv.get("updatedAt")));
                        saveDb();
                        joinBad(r, ip, "Kod 5 marta xato kiritildi, token bekor qilindi. Admin yangi token yaratsin.", false);
                        return;
                    }
                    saveDb();
                    joinBad(r, ip, "Kod noto'g'ri.", false);
                    return;
                }
                long t = now();
                inv.put("status", "used");
                inv.put("usedBy", id);
                inv.put("updatedAt", bump(inv.get("updatedAt")));
                String nm = cut(S(b.get("name")).isEmpty() ? (S(inv.get("name")).isEmpty() ? "Server" : S(inv.get("name"))) : S(b.get("name")), 60).trim();
                servers.put(id, Json.map("id", id, "name", nm.isEmpty() ? "Server" : nm, "device", cut(S(b.get("device")), 80), "version", cut(S(b.get("version")), 10),
                        "keyHash", kh, "urls", cleanUrls(b.get("urls")), "via", peer.id, "createdAt", t, "updatedAt", t, "status", "active", "stAt", t, "lastSeen", t));
                saveDb();
                log.line("  Yangi server qo'shildi: " + servers.get(id).get("name") + " (" + S(servers.get(id).get("device")) + ")");
                r.json(200, Json.map("status", "active", "id", peer.id, "name", peer.name, "cluster", peer.cluster, "proto", PROTO));
            }
            return;
        }
        if (m.equals("POST") && p.equals("peer/sync")) {
            Map<String, Object> e;
            synchronized (this) {
                if (peer.cluster.isEmpty() || joining) { r.json(503, Json.map("error", "Server hali tizimga ulanmagan")); return; }
                e = peerAuth(q);
                if (e == null) { r.json(401, Json.map("error", "Server tokeni noto'g'ri")); return; }
                e.put("lastSeen", now());
                if (!"active".equals(e.get("status"))) { r.json(403, Json.map("status", "you-blocked", "error", "Server bloklangan")); return; }
                if (peer.blocked) { r.json(403, Json.map("status", "peer-blocked", "error", "Bu server bloklangan")); return; }
            }
            Map<String, Object> b = q.json(50_000_000L);
            synchronized (this) {
                int n = applyChanges(b.get("docs"));
                mergeMeta(b);
                saveDb();
                if (n > 0) log.line("  " + e.get("name") + " serveridan " + n + " ta o'zgarish olindi");
                if (peer.joined && !peer.synced && !Boolean.TRUE.equals(b.get("more"))) { peer.synced = true; savePeer(); log.line("  " + e.get("name") + " serveridan ma'lumotlar olindi. Server ishga tayyor."); }
                Link li = link(S(e.get("id")));
                li.inAt = now();
                Object[] out = outChanges(N(b.get("since")));
                Map<String, Object> res = Json.map("status", "active", "id", peer.id, "docs", out[0], "seq", out[1], "more", out[2]);
                res.putAll(metaOut());
                r.json(200, res);
            }
            return;
        }
        r.json(404, Json.map("error", "Topilmadi"));
    }

    void joinBad(Http.Res r, String ip, String msg, boolean ipFail) {
        if (ipFail) failed("join:" + ip, 3600_000L);
        r.json(403, Json.map("error", msg));
    }

    Link link(String k) {
        Link l = linkInfo.get(k);
        if (l == null) { l = new Link(); linkInfo.put(k, l); }
        return l;
    }

    Http.Reply call(String url, String p, Object body, boolean auth) throws IOException {
        Map<String, String> h = new LinkedHashMap<>();
        if (auth) h.put("authorization", "Peer " + peer.id + ":" + peer.secret);
        return Http.postJson(url + "/api/" + p, body, h, p.equals("peer/sync") ? 60000 : 8000);
    }

    String hello(String url) throws IOException {
        String nonce = rnd(16);
        Http.Reply r = call(url, "peer/hello", Json.map("nonce", nonce), false);
        if (r.status != 200 || !okId(r.json.get("id"))) throw new IOException(S(r.json.get("error")).isEmpty() ? "HTTP " + r.status : S(r.json.get("error")));
        String id = (String) r.json.get("id");
        String cl;
        synchronized (this) { cl = peer.cluster; }
        if (!sameHex(hmac(cl, "hello:" + nonce + ":" + id), r.json.get("proof"))) throw new IOException("bu manzilda boshqa tizimning serveri");
        return id;
    }

    static final class Target {
        String id, name;
        List<String> urls = new ArrayList<>();
    }

    synchronized List<Target> targets() {
        Map<String, Target> t = new LinkedHashMap<>();
        for (Map<String, Object> e : servers.values()) {
            String id = S(e.get("id"));
            if (id.equals(peer.id) || !"active".equals(e.get("status"))) continue;
            Target x = new Target();
            x.id = id;
            x.name = S(e.get("name"));
            for (Object u : L(e.get("urls"))) x.urls.add(S(u));
            t.put(id, x);
        }
        for (String s : peer.seeds) {
            String id = peer.seedIds.get(s);
            if (peer.id.equals(id)) continue;
            if (id != null && t.containsKey(id)) { if (!t.get(id).urls.contains(s)) t.get(id).urls.add(s); }
            else if (id == null || !servers.containsKey(id)) {
                Target x = new Target();
                x.id = "";
                x.name = s;
                x.urls.add(s);
                t.put("seed:" + s, x);
            }
        }
        List<Target> out = new ArrayList<>();
        for (Target x : t.values()) if (!x.urls.isEmpty()) out.add(x);
        return out;
    }

    static String errText(Exception e) {
        if (e instanceof java.net.SocketTimeoutException) return "javob kelmadi";
        if (e instanceof java.net.ConnectException) return "ECONNREFUSED";
        if (e instanceof java.net.UnknownHostException) return "manzil topilmadi";
        return e.getMessage() == null ? e.getClass().getSimpleName() : e.getMessage();
    }

    void syncWith(Target t) {
        String key = t.id.isEmpty() ? t.name : t.id;
        Link li = link(key);
        List<String> urls = new ArrayList<>(t.urls);
        if (urls.remove(li.url)) urls.add(0, li.url);
        String lastErr = "";
        for (String url : urls) {
            String id;
            try { id = hello(url); } catch (Exception e) { lastErr = errText(e); continue; }
            synchronized (this) {
                if (peer.seeds.contains(url) && !id.equals(peer.seedIds.get(url))) { peer.seedIds.put(url, id); savePeer(); }
            }
            if (id.equals(peer.id) || (!t.id.isEmpty() && !id.equals(t.id))) { lastErr = "bu manzilda boshqa server"; continue; }
            Link LI = link(id);
            try {
                for (int guard = 0; guard < 50; guard++) {
                    Object[] out;
                    Map<String, Object> body;
                    long[] L;
                    synchronized (this) {
                        L = peer.links.get(id);
                        if (L == null) { L = new long[]{0, 0}; peer.links.put(id, L); }
                        out = outChanges(L[1]);
                        body = Json.map("since", L[0], "docs", out[0], "more", out[2]);
                        body.putAll(metaOut());
                    }
                    Http.Reply r = call(url, "peer/sync", body, true);
                    if (r.status == 403 && "you-blocked".equals(r.json.get("status"))) { setBlocked(true); LI.state = "blocked"; return; }
                    if (r.status != 200) throw new IOException(S(r.json.get("error")).isEmpty() ? "HTTP " + r.status : S(r.json.get("error")));
                    int n;
                    synchronized (this) {
                        long before = seq;
                        n = applyChanges(r.json.get("docs"));
                        mergeMeta(r.json);
                        L[1] = N(out[1]);
                        if (L[1] == before) L[1] = seq;
                        L[0] = N(r.json.get("seq"));
                        saveDb();
                        if (!peer.synced) { peer.synced = true; log.line("  Boshqa serverdan ma'lumotlar olindi. Server ishga tayyor."); }
                        setBlocked(false);
                        savePeer();
                    }
                    if (n > 0) {
                        Map<String, Object> e = servers.get(id);
                        log.line("  " + (e != null ? S(e.get("name")) : id) + " serveridan " + n + " ta o'zgarish olindi");
                    }
                    LI.state = "ok";
                    LI.url = url;
                    LI.lastOk = now();
                    LI.err = "";
                    if (li != LI) { li.state = "ok"; li.url = url; li.lastOk = LI.lastOk; li.err = ""; }
                    if (!Boolean.TRUE.equals(r.json.get("more")) && !Boolean.TRUE.equals(out[2])) break;
                }
                return;
            } catch (Exception e) { lastErr = errText(e); }
        }
        li.state = "offline";
        li.err = lastErr;
        if (!t.id.isEmpty()) { Link x = link(t.id); x.state = "offline"; x.err = lastErr; }
    }

    void meshTick() {
        if (joining) return;
        synchronized (this) { if (peer.cluster.isEmpty()) return; }
        long t = now();
        for (final Target x : targets()) {
            final String k = x.id.isEmpty() ? x.name : x.id;
            Long na = nextAt.get(k);
            if (busy.contains(k) || (na != null && na > t)) continue;
            busy.add(k);
            syncPool.execute(() -> {
                try { syncWith(x); } catch (Exception e) { e.printStackTrace(); } finally {
                    busy.remove(k);
                    nextAt.put(k, now() + ("ok".equals(link(k).state) ? 4000 : 20000));
                }
            });
        }
    }

    /**
     * Token va kod bilan tizimga qo'shilish. Xato bo'lsa uning matnini qaytaradi, bo'lmasa null.
     * Server ishga tushmasdan oldin (yoki ishlab turgan paytda) chaqirish mumkin.
     */
    public String join(String addr, String token, String code) {
        String url = normUrl(addr);
        if (url.isEmpty()) return "Server manzili noto'g'ri: " + addr;
        synchronized (this) {
            if (peer.joined && !peer.cluster.isEmpty()) return "Bu server allaqachon tizimga ulangan.";
            if (!usersAll().isEmpty()) return "Bu serverda boshqa tizimning ma'lumotlari bor. Avval \"Serverni tizimdan chiqarish\" ni bosing.";
            joining = true;
            ensureName();
        }
        try {
            Map<String, Object> body = Json.map("id", peer.id, "keyHash", keyHash, "name", peer.name, "device", cfg.device, "version", VERSION, "urls", myUrls(),
                    "token", S(token).trim().toUpperCase(Locale.ROOT), "code", S(code).trim());
            Http.Reply r;
            try { r = call(url, "peer/join", body, false); } catch (Exception e) { return "Serverga ulanib bo'lmadi: " + url + " (" + errText(e) + "). Manzil va internetni tekshiring."; }
            if (r.status != 200 || !match(HEX64, r.json.get("cluster"))) return "Ulanib bo'lmadi: " + (S(r.json.get("error")).isEmpty() ? "HTTP " + r.status : S(r.json.get("error")));
            synchronized (this) {
                peer.cluster = (String) r.json.get("cluster");
                peer.joined = true;
                peer.synced = false;
                peer.blocked = false;
                peer.seeds = new ArrayList<>();
                peer.seeds.add(url);
                peer.seedIds = new LinkedHashMap<>();
                peer.seedIds.put(url, S(r.json.get("id")));
                peer.links = new LinkedHashMap<>();
                savePeer();
            }
            return null;
        } finally {
            synchronized (this) { joining = false; }
        }
    }

    /** Yangi tizimning birinchi serveri (tizim kaliti shu yerda yaratiladi). */
    public synchronized void makeFirst() {
        if (peer.cluster.isEmpty() && !peer.joined) { peer.cluster = rnd(32); savePeer(); }
    }

    /** Serverni tizimdan chiqarish: kalitlar va ulanishlar unutiladi (ma'lumotlar qoladi). */
    public synchronized void leave() {
        peer.seeds = new ArrayList<>();
        peer.seedIds = new LinkedHashMap<>();
        peer.links = new LinkedHashMap<>();
        peer.cluster = "";
        peer.joined = false;
        peer.synced = false;
        peer.blocked = false;
        savePeer();
    }

    /** Hamma narsani o'chirib yangidan boshlash (telefon serverni boshqa tizimga ulash uchun). */
    public synchronized void wipe() {
        docs.clear();
        deleted.clear();
        sent.clear();
        delAt.clear();
        owner.clear();
        servers.clear();
        invites.clear();
        sessions.clear();
        seq = 0;
        tgc.put("token", "");
        tgc.put("chat", "");
        tgc.put("chatName", "");
        tgc.put("updatedAt", 0L);
        tgQueue = new ArrayList<>();
        peer.id = "srv-" + rnd(6);
        peer.secret = rnd(32);
        keyHash = sha(peer.secret);
        leave();
        saveDb();
        saveSessions();
        saveTg();
    }

    synchronized void ensureName() {
        if (peer.name.isEmpty()) peer.name = cfg.name.isEmpty() ? "Telefon " + peer.id.substring(4, 8) : cut(cfg.name.trim(), 60);
        savePeer();
    }

    public synchronized boolean isConfigured() { return !peer.cluster.isEmpty(); }

    /** Bitta tizimdagi serverlarning umumiy belgisi (kalitning o'zi emas): kassa ilovasi o'z tizimining serverini shu bilan taniydi. */
    public synchronized String group() { return peer.cluster.isEmpty() ? "" : sha("group:" + peer.cluster).substring(0, 16); }

    public synchronized boolean isJoined() { return peer.joined; }

    public synchronized String serverId() { return peer.id; }

    public synchronized String name() { return peer.name; }

    public synchronized void setName(String n) {
        String v = cut(S(n).trim(), 60);
        if (!v.isEmpty()) { peer.name = v; savePeer(); }
    }

    public synchronized void setPublicUrl(String u) { peer.url = normUrl(u); savePeer(); }

    public synchronized String publicUrl() { return peer.url; }

    /** Holat haqida qisqa ma'lumot (ilova oynasi uchun): har bir boshqa server va unga ulanish. */
    public synchronized List<Map<String, Object>> peers() {
        List<Map<String, Object>> out = new ArrayList<>();
        for (Map<String, Object> e : servers.values()) {
            if (S(e.get("id")).equals(peer.id) || "removed".equals(e.get("status"))) continue;
            out.add(pubServer(e));
        }
        return out;
    }

    /** Bu serverning boshqalar ulanadigan manzillari. */
    public synchronized List<String> urls() { return myUrls(); }

    /** Bloklanganmi (tizim admini tomonidan). */
    public synchronized boolean isBlocked() { return peer.blocked; }

    /** Boshqa serverlardan ma'lumot olib bo'lindimi. */
    public synchronized boolean isSynced() { return peer.synced || !peer.joined; }

    public boolean isRunning() { return running; }

    public synchronized int docCount() { return docs.size(); }

    public synchronized int userCount() { return usersAll().size(); }

    /* admin uchun */
    Map<String, Object> pubServer(Map<String, Object> e) {
        String id = S(e.get("id"));
        Link li = linkInfo.get(id);
        String state = id.equals(peer.id) ? "self" : li == null ? "" : !li.state.isEmpty() ? li.state : (li.inAt > 0 && now() - li.inAt < 60000 ? "ok" : "");
        long lastOk = li == null ? 0 : Math.max(li.lastOk, li.inAt);
        return Json.map("id", id, "name", e.get("name"), "device", e.get("device"), "version", e.get("version"), "status", e.get("status"), "urls", L(e.get("urls")),
                "lastSeen", e.get("lastSeen"), "createdAt", e.get("createdAt"), "link", state, "lastOk", lastOk);
    }

    static Map<String, Object> pubInvite(Map<String, Object> x) {
        String st = N(x.get("exp")) < now() && "open".equals(x.get("status")) ? "expired" : S(x.get("status"));
        return Json.map("id", x.get("id"), "name", x.get("name"), "status", st, "exp", x.get("exp"), "createdAt", x.get("createdAt"));
    }

    synchronized List<Object> clientServers() {
        selfEntry();
        List<Object> out = new ArrayList<>();
        for (Map<String, Object> e : servers.values()) if ("active".equals(e.get("status")) && !L(e.get("urls")).isEmpty()) out.add(Json.map("id", e.get("id"), "name", e.get("name"), "urls", e.get("urls")));
        return out;
    }

    void serversApi(Http.Req q, Http.Res r, String p, String m, Map<String, Object> me) throws IOException {
        if (!"admin".equals(me.get("role"))) { r.json(403, Json.map("error", "Ruxsat yo'q")); return; }
        if (m.equals("GET") && p.equals("servers")) {
            synchronized (this) {
                selfEntry();
                List<Map<String, Object>> l = new ArrayList<>();
                for (Map<String, Object> e : servers.values()) if (!"removed".equals(e.get("status"))) l.add(pubServer(e));
                Collections.sort(l, (a, b) -> {
                    int x = (a.get("id").equals(peer.id) ? -1 : b.get("id").equals(peer.id) ? 1 : 0);
                    return x != 0 ? x : Long.compare(N(a.get("createdAt")), N(b.get("createdAt")));
                });
                List<Map<String, Object>> inv = new ArrayList<>();
                for (Map<String, Object> x : invites.values()) if ("open".equals(x.get("status"))) inv.add(pubInvite(x));
                Collections.sort(inv, (a, b) -> Long.compare(N(b.get("createdAt")), N(a.get("createdAt"))));
                r.json(200, Json.map("self", peer.id, "blocked", peer.blocked, "list", l, "invites", inv));
            }
            return;
        }
        if (m.equals("POST") && p.equals("servers/hub")) {
            Map<String, Object> b = q.json(5000);
            Map<String, Object> body;
            String url;
            synchronized (this) {
                if (peer.blocked || peer.cluster.isEmpty()) { r.json(409, Json.map("error", "Bu server hozir boshqa serverni qo'sha olmaydi")); return; }
                String raw = S(b.get("url")).trim();
                if (!raw.isEmpty() && !raw.matches("(?i)^https?://.*")) raw = (raw.split("[/:]")[0].matches(".*[A-Za-z].*") ? "https://" : "http://") + raw;
                url = normUrl(raw);
                if (url.isEmpty()) { r.json(400, Json.map("error", "Internet server manzilini to'g'ri yozing, masalan https://1-2-3-4.sslip.io")); return; }
                body = Json.map("code", S(b.get("code")).trim(), "cluster", peer.cluster, "id", peer.id, "keyHash", keyHash, "name", peer.name, "device", cfg.device, "version", VERSION, "urls", myUrls());
            }
            Http.Reply rr;
            try { rr = call(url, "peer/adopt", body, false); }
            catch (Exception e) { r.json(502, Json.map("error", "Internet serverga ulanib bo'lmadi: " + url + ". Manzilni va server yoqilganini tekshiring.")); return; }
            if (rr.status != 200) { r.json(rr.status >= 400 && rr.status < 500 ? rr.status : 502, Json.map("error", S(rr.json.get("error")).isEmpty() ? "Internet server xatosi " + rr.status : S(rr.json.get("error")))); return; }
            String hid = S(rr.json.get("id")), hk = S(rr.json.get("keyHash"));
            if (!okId(hid) || !HEX64.matcher(hk).matches() || hid.equals(peer.id)) { r.json(502, Json.map("error", "Internet server noto'g'ri javob berdi")); return; }
            synchronized (this) {
                long t = now();
                List<Object> urls = new ArrayList<>();
                urls.add(url);
                List<Object> hu = Json.arr(rr.json.get("urls"));
                if (hu != null) urls.addAll(hu);
                String nm = cut(S(rr.json.get("name")).trim(), 60).trim();
                servers.put(hid, Json.map("id", hid, "name", nm.isEmpty() ? "Internet server" : nm, "device", "Internet server", "version", "", "keyHash", hk,
                        "urls", cleanUrls(urls), "via", peer.id, "createdAt", t, "updatedAt", t, "status", "active", "stAt", t, "lastSeen", t));
                saveDb();
                log.line("  Admin " + S(me.get("name")) + " internet serverni qo'shdi: " + url);
                r.json(200, Json.map("server", pubServer(servers.get(hid))));
            }
            return;
        }
        if (m.equals("POST") && p.equals("servers/invite")) {
            Map<String, Object> b = q.json(10000);
            synchronized (this) {
                int open = 0;
                for (Map<String, Object> x : invites.values()) if ("open".equals(x.get("status")) && N(x.get("exp")) > now()) open++;
                if (open >= 10) { r.json(429, Json.map("error", "Ochiq tokenlar juda ko'p. Keraksizlarini bekor qiling")); return; }
                String token = newInviteToken();
                String code = String.format(Locale.ROOT, "%06d", rng.nextInt(1000000));
                long t = now();
                String id = "inv-" + rnd(4);
                String nm = cut(S(b.get("name")).trim(), 60);
                invites.put(id, Json.map("id", id, "name", nm, "tokHash", tokHashOf(token), "codeHash", codeHashOf(token, code), "status", "open", "exp", t + INVITE_MS,
                        "usedBy", "", "by", me.get("id"), "createdAt", t, "updatedAt", t));
                saveDb();
                log.line("  Admin " + me.get("name") + " yangi server uchun token yaratdi" + (nm.isEmpty() ? "" : ": " + nm));
                List<Object> urls = new ArrayList<>();
                for (Object o : clientServers()) urls.addAll(L(M(o).get("urls")));
                r.json(200, Json.map("id", id, "token", token, "code", code, "exp", t + INVITE_MS, "urls", urls));
            }
            return;
        }
        Matcher mi = Pattern.compile("^servers/invite/(inv-[a-f0-9]{8})$").matcher(p);
        if (m.equals("POST") && mi.matches()) {
            synchronized (this) {
                Map<String, Object> x = invites.get(mi.group(1));
                if (x == null) { r.json(404, Json.map("error", "Token topilmadi")); return; }
                if ("open".equals(x.get("status"))) { x.put("status", "cancelled"); x.put("updatedAt", bump(x.get("updatedAt"))); saveDb(); }
                r.json(200, Json.map("ok", true));
            }
            return;
        }
        Matcher mm = Pattern.compile("^servers/(srv-[a-f0-9]{12})$").matcher(p);
        if (m.equals("POST") && mm.matches()) {
            Map<String, Object> b = q.json(10000);
            synchronized (this) {
                Map<String, Object> e = servers.get(mm.group(1));
                if (e == null) { r.json(404, Json.map("error", "Server topilmadi")); return; }
                String a = S(b.get("action"));
                String st = a.equals("approve") || a.equals("unblock") ? "active" : a.equals("block") ? "blocked" : a.equals("remove") ? "removed" : null;
                if (st == null) { r.json(400, Json.map("error", "Amal noto'g'ri")); return; }
                if (S(e.get("id")).equals(peer.id)) { r.json(400, Json.map("error", "Siz ulangan serverning o'zini o'zgartirib bo'lmaydi")); return; }
                e.put("status", st);
                e.put("stAt", bump(e.get("stAt")));
                saveDb();
                log.line("  Admin " + me.get("name") + ": " + e.get("name") + " serveri -> " + st);
                r.json(200, Json.map("ok", true));
            }
            return;
        }
        r.json(404, Json.map("error", "Topilmadi"));
    }

    /* ---------- kim nimani ko'radi ---------- */
    static final List<String> SEES_ALL = list("admin", "director", "manager", "accountant");

    static double closedAt(Map<String, Object> d) {
        if (d == null || !"closed".equals(d.get("status"))) return Double.POSITIVE_INFINITY;
        double c = Json.num(d.get("closedAt"));
        if (c != 0) return c;
        String date = d.get("date") == null || S(d.get("date")).isEmpty() ? "1970-01-01" : S(d.get("date"));
        try {
            SimpleDateFormat f = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm", Locale.ROOT);
            f.setLenient(false);
            return f.parse(date + "T23:59").getTime();
        } catch (Exception e) { return 0; }
    }

    Set<String> visibleIds(Map<String, Object> u) {
        if (SEES_ALL.contains(u.get("role"))) return null;
        Set<String> ids = new HashSet<>();
        ids.add("settings");
        List<Object[]> shifts = new ArrayList<>();
        Map<String, Double> lastOlch = new HashMap<>();
        for (Map.Entry<String, Doc> e : docs.entrySet()) {
            String id = e.getKey();
            if (id.equals("settings")) continue;
            Map<String, Object> v = e.getValue().data;
            if (id.startsWith("k-")) {
                ids.add(id);
                String tank = S(v.get("tank"));
                if ("olchov".equals(v.get("type")) && !tank.isEmpty()) {
                    double at = Json.num(v.get("at"));
                    Double prev = lastOlch.get(tank);
                    if (at > (prev == null ? 0 : prev)) lastOlch.put(tank, at);
                }
                continue;
            }
            shifts.add(new Object[]{id, v});
        }
        double since = Double.POSITIVE_INFINITY;
        for (Double t : lastOlch.values()) since = Math.min(since, t);
        String myName = S(u.get("name")).trim().toLowerCase(Locale.ROOT);
        String lastId = null;
        double lastT = 0;
        for (Object[] sv : shifts) {
            String id = (String) sv[0];
            @SuppressWarnings("unchecked") Map<String, Object> v = (Map<String, Object>) sv[1];
            double t = closedAt(v);
            if (t == Double.POSITIVE_INFINITY) { ids.add(id); continue; }
            if (lastId == null || t > lastT) { lastId = id; lastT = t; }
            if (S(u.get("id")).equals(owner.get(id))) { ids.add(id); continue; }
            if (!myName.isEmpty() && S(v.get("attendant")).trim().toLowerCase(Locale.ROOT).equals(myName)) { ids.add(id); continue; }
            if (t > since) ids.add(id);
        }
        if (lastId != null) ids.add(lastId);
        return ids;
    }

    Map<String, Object> changes(double since, Map<String, Object> u, String key) {
        Set<String> vis = u != null ? visibleIds(u) : null;
        Set<String> prev = sentIds.get(key);
        boolean full = !(since > 0) || since > seq || (vis != null && prev == null);
        List<Object> out = new ArrayList<>();
        List<Object> del = new ArrayList<>();
        for (Map.Entry<String, Doc> e : docs.entrySet()) {
            String id = e.getKey();
            if (vis != null && !vis.contains(id)) continue;
            if (full || e.getValue().seq > since || (vis != null && !prev.contains(id))) out.add(Json.map("id", id, "data", stripDoc(id, e.getValue().data)));
        }
        if (!full) {
            for (Map.Entry<String, Long> e : deleted.entrySet()) if (e.getValue() > since) del.add(e.getKey());
            if (vis != null) for (String id : prev) if (!vis.contains(id) && docs.containsKey(id)) del.add(id);
        }
        if (vis != null) sentIds.put(key, vis);
        else sentIds.remove(key);
        if (sentIds.size() > 5000) sentIds.keySet().removeIf(k -> !sessions.containsKey(k));
        return Json.map("seq", seq, "full", full, "docs", out, "deleted", del);
    }

    /* ---------- ilova sahifasi ---------- */
    void page(Http.Res r) {
        String base = cfg.app == null ? null : cfg.app.html();
        r.header("cache-control", "no-store");
        r.header("x-frame-options", "DENY");
        r.header("x-content-type-options", "nosniff");
        r.header("referrer-policy", "no-referrer");
        if (base == null || base.isEmpty()) {
            r.send(503, "text/html; charset=utf-8", ("<!DOCTYPE html><meta charset=\"utf-8\"><meta name=\"viewport\" content=\"width=device-width,initial-scale=1\"><title>Zapravka kassasi</title>"
                    + "<body style=\"font:16px/1.5 system-ui,sans-serif;padding:24px;max-width:520px;margin:auto\"><h1>Ilova fayli topilmadi</h1>"
                    + "<p>Server ishlayapti, lekin ilova sahifasi (index.html) yo'q.</p></body>").getBytes(StandardCharsets.UTF_8));
            return;
        }
        String html = base.replaceFirst("</head>", "<link rel=\"manifest\" href=\"/manifest.webmanifest\"><meta name=\"theme-color\" content=\"#06222e\"><link rel=\"icon\" href=\"/icon-192.png\"><link rel=\"apple-touch-icon\" href=\"/icon-192.png\">\n</head>")
                .replaceFirst("<script>", java.util.regex.Matcher.quoteReplacement("<script>window.ZSRV=1;if('serviceWorker' in navigator&&window.isSecureContext)navigator.serviceWorker.register('/sw.js').catch(function(){});</script>\n<script>"));
        r.send(200, "text/html; charset=utf-8", html.getBytes(StandardCharsets.UTF_8));
    }

    public boolean appOk() {
        String h = cfg.app == null ? null : cfg.app.html();
        return h != null && !h.isEmpty();
    }

    /* ---------- HTTP ---------- */
    void handle(Http.Req q, Http.Res r) throws Exception {
        if (cfg.trustProxy && "https".equals(q.header("x-forwarded-proto"))) r.header("strict-transport-security", "max-age=31536000");
        String path = q.path;
        if (path.startsWith("/api/")) { api(q, r, path.substring(5)); return; }
        if (q.method.equals("GET") && (path.equals("/") || path.equals("/index.html"))) { page(r); return; }
        if (path.equals("/manifest.webmanifest")) { r.header("cache-control", "no-cache"); r.send(200, "application/manifest+json", Assets.MANIFEST.getBytes(StandardCharsets.UTF_8)); return; }
        if (path.equals("/sw.js")) { r.header("cache-control", "no-cache"); r.send(200, "text/javascript", Assets.SW.getBytes(StandardCharsets.UTF_8)); return; }
        if (path.equals("/icon-192.png") || path.equals("/icon-512.png")) {
            r.header("cache-control", "max-age=86400");
            r.send(200, "image/png", Assets.b64(path.contains("192") ? Assets.ICON_192 : Assets.ICON_512));
            return;
        }
        if (path.equals("/favicon.ico")) { r.send(204, null, null); return; }
        r.header("location", "/");
        r.send(302, null, null);
    }

    @SuppressWarnings("unchecked")
    void api(Http.Req q, Http.Res r, String p) throws Exception {
        String m = q.method;
        if (m.equals("GET") && p.equals("public")) {
            synchronized (this) {
                List<Map<String, Object>> list = usersAll();
                r.json(200, Json.map("hasUsers", !list.isEmpty(), "needCode", cfg.publicMode && list.isEmpty(), "station", S(settings().get("station")), "version", VERSION,
                        "app", appOk(), "joining", joinWait(), "server", Json.map("id", peer.id, "name", peer.name), "servers", clientServers()));
            }
            return;
        }
        if (m.equals("GET") && p.equals("health")) {
            synchronized (this) {
                r.json(200, Json.map("ok", joinWait().isEmpty(), "version", VERSION, "app", appOk(), "docs", docs.size(), "id", peer.id, "server", peer.name, "blocked", peer.blocked, "ready", joinWait().isEmpty(), "group", group()));
            }
            return;
        }
        if (p.startsWith("peer/")) { peerApi(q, r, p, m); return; }
        String jw = joinWait();
        if (!jw.isEmpty() && !p.equals("setup") && !p.equals("import")) { r.json(503, Json.map("error", jw)); return; }
        if ((p.equals("setup") || p.equals("import")) && !jw.isEmpty()) { r.json(409, Json.map("error", jw)); return; }
        if (m.equals("POST") && p.equals("setup")) {
            Map<String, Object> b = q.json(200000);
            synchronized (this) {
                if (!usersAll().isEmpty()) { r.json(409, Json.map("error", "Tizim allaqachon sozlangan")); return; }
                String ce = codeOk(q, b.get("code"));
                if (!ce.isEmpty()) { r.json(403, Json.map("error", ce)); return; }
                String name = cut(S(b.get("name")).trim(), 80);
                String login = normLogin(b.get("login"));
                boolean newWay = b.containsKey("password");
                Object pw = newWay ? b.get("password") : b.get("pin");
                if (name.isEmpty()) { r.json(400, Json.map("error", "Ismingizni yozing")); return; }
                if (newWay && !loginOk(login)) { r.json(400, Json.map("error", LOGIN_ERR)); return; }
                if (newWay ? !passOk(pw) : !match(PIN, pw)) { r.json(400, Json.map("error", newWay ? PASS_ERR : "Ism va 4-8 raqamli PIN kerak")); return; }
                String salt = rnd(16);
                Map<String, Object> u = Json.map("id", "u-" + rnd(6), "name", name, "role", "admin", "status", "active", "salt", salt, "hash", pinHash((String) pw, salt), "createdAt", now());
                if (newWay) u.put("login", login);
                Map<String, Object> base = M(b.get("settings")) != null ? M(b.get("settings")) : new LinkedHashMap<String, Object>();
                Map<String, Object> s = copy(base);
                s.putAll(settings());
                s.put("users", list((Object) u));
                s.put("updatedAt", now());
                putDoc("settings", s);
                setupDone();
                r.json(200, Json.map("token", newSession((String) u.get("id")), "user", pub(u)));
            }
            return;
        }
        if (m.equals("POST") && p.equals("import")) {
            Map<String, Object> b = q.json(30_000_000L);
            synchronized (this) {
                if (!usersAll().isEmpty()) { r.json(409, Json.map("error", "Tizimda xodimlar bor. Zaxirani admin sifatida Sozlamalardan tiklang")); return; }
                String ce = codeOk(q, b.get("code"));
                if (!ce.isEmpty()) { r.json(403, Json.map("error", ce)); return; }
                Map<String, Object> o = M(b.get("backup"));
                if (o == null || !"zapravka".equals(o.get("app")) || Json.arr(o.get("shifts")) == null) { r.json(400, Json.map("error", "Bu zapravka zaxirasi emas")); return; }
                Map<String, Object> os = M(o.get("settings"));
                List<Object> su = os != null ? L(os.get("users")) : new ArrayList<Object>();
                List<Object> good = new ArrayList<>();
                Set<String> seenLogin = new HashSet<>();
                boolean admin = false;
                for (Object x : su) {
                    Map<String, Object> u = M(x);
                    if (u == null || !ID_RE.matcher(S(u.get("id"))).matches() || !HEX64.matcher(S(u.get("hash"))).matches() || !S(u.get("salt")).matches("^[a-f0-9]{8,64}$") || !ROLES.contains(u.get("role"))) continue;
                    String st = list("active", "pending", "blocked").contains(u.get("status")) ? (String) u.get("status") : "active";
                    if ("admin".equals(u.get("role")) && "active".equals(u.get("status"))) admin = true;
                    Map<String, Object> gu = Json.map("id", u.get("id"), "name", cut(S(u.get("name")), 80), "role", u.get("role"), "status", st, "salt", u.get("salt"), "hash", u.get("hash"),
                            "createdAt", u.get("createdAt") != null && N(u.get("createdAt")) != 0 ? u.get("createdAt") : (Object) now());
                    String gl = normLogin(u.get("login"));
                    if (loginOk(gl) && seenLogin.add(gl)) gu.put("login", gl);
                    good.add(gu);
                }
                if (!admin) { r.json(400, Json.map("error", "Zaxirada faol tizim admini yo'q. Avval admin yarating, keyin zaxirani Sozlamalardan tiklang")); return; }
                int n = 0;
                batch = true;
                try {
                    for (Object x : L(o.get("shifts"))) {
                        Map<String, Object> s = M(x);
                        if (s != null && s.get("id") instanceof String && ID_RE.matcher((String) s.get("id")).matches() && !"settings".equals(s.get("id")) && !((String) s.get("id")).startsWith("k-")) {
                            owner.remove(s.get("id"));
                            putDoc((String) s.get("id"), s);
                            n++;
                        }
                    }
                    for (Object x : L(o.get("kirim"))) {
                        Map<String, Object> k = M(x);
                        if (k != null && k.get("id") instanceof String && ((String) k.get("id")).startsWith("k-") && ID_RE.matcher((String) k.get("id")).matches()) putDoc((String) k.get("id"), k);
                    }
                    Map<String, Object> s = copy(os);
                    s.put("users", good);
                    s.put("updatedAt", now());
                    putDoc("settings", s);
                } finally { batch = false; }
                saveDb();
                log.line("Zaxira yuklandi: " + n + " ta smena");
                setupDone();
                r.json(200, Json.map("ok", true, "shifts", n));
            }
            return;
        }
        if (m.equals("POST") && p.equals("register")) {
            Map<String, Object> b = q.json(10000);
            synchronized (this) {
                String name = cut(S(b.get("name")).trim(), 80);
                String login = normLogin(b.get("login"));
                boolean newWay = b.containsKey("password");
                Object pw = newWay ? b.get("password") : b.get("pin");
                if (usersAll().isEmpty()) { r.json(409, Json.map("error", "Avval tizim adminini yarating")); return; }
                if (name.isEmpty()) { r.json(400, Json.map("error", "Ismingizni yozing")); return; }
                if (newWay && !loginOk(login)) { r.json(400, Json.map("error", LOGIN_ERR)); return; }
                if (newWay ? !passOk(pw) : !match(PIN, pw)) { r.json(400, Json.map("error", newWay ? PASS_ERR : "Ism va 4-8 raqamli PIN kerak")); return; }
                if (!list("operator", "manager", "accountant", "director").contains(b.get("role"))) { r.json(400, Json.map("error", "Lavozim noto'g'ri")); return; }
                List<Map<String, Object>> l = usersAll();
                if (newWay && loginTaken(l, login, "")) { r.json(409, Json.map("error", "Bu login band, boshqasini tanlang")); return; }
                int pending = 0;
                for (Map<String, Object> u : l) {
                    if (!newWay && nameKey(u).equals(name.toLowerCase(Locale.ROOT))) { r.json(409, Json.map("error", "Bu ism bilan xodim bor")); return; }
                    if ("pending".equals(u.get("status"))) pending++;
                }
                if (pending >= 20) { r.json(429, Json.map("error", "Tasdiq kutayotganlar juda ko'p. Admin avval ularni ko'rib chiqsin")); return; }
                String ip = clientIp(q);
                long t = now();
                List<Long> rr = new ArrayList<>();
                List<Long> was = regs.get(ip);
                if (was != null) for (Long x : was) if (t - x < 3600_000L) rr.add(x);
                if (rr.size() >= 5) { r.json(429, Json.map("error", "Bu manzildan ko'p so'rov keldi. Bir soatdan keyin urinib ko'ring")); return; }
                rr.add(t);
                regs.put(ip, rr);
                String salt = rnd(16);
                List<Object> nl = new ArrayList<Object>(l);
                Map<String, Object> nu = Json.map("id", "u-" + rnd(6), "name", name, "role", b.get("role"), "status", "pending", "salt", salt, "hash", pinHash((String) pw, salt), "createdAt", t);
                if (newWay) nu.put("login", login);
                nl.add(nu);
                setUsers(nl);
                r.json(200, Json.map("ok", true));
            }
            return;
        }
        if (m.equals("POST") && p.equals("login")) {
            Map<String, Object> b = q.json(10000);
            synchronized (this) {
                boolean byId = !b.containsKey("login");
                String key = byId ? S(b.get("id")) : normLogin(b.get("login"));
                Object pw = b.containsKey("password") ? b.get("password") : b.get("pin");
                String ip = clientIp(q);
                long w = Math.max(locked("u:" + key), locked("ip:" + ip));
                if (w > 0) { r.json(429, Json.map("error", "Ko'p marta xato kiritildi. " + waitTxt(w) + " keyin urinib ko'ring.")); return; }
                List<Map<String, Object>> cands = new ArrayList<>();
                if (byId) { for (Map<String, Object> x : usersAll()) if (key.equals(x.get("id"))) cands.add(x); }
                else cands = findByLogin(usersAll(), key);
                Map<String, Object> u = null;
                if (pw instanceof String && !((String) pw).isEmpty()) for (Map<String, Object> x : cands) if (sameHex(pinHash((String) pw, S(x.get("salt"))), x.get("hash"))) { u = x; break; }
                if (u != null && "active".equals(u.get("status"))) {
                    fails.remove("u:" + key);
                    r.json(200, Json.map("token", newSession(S(u.get("id"))), "user", pub(u)));
                    return;
                }
                if (u != null) {
                    r.json(403, Json.map("error", "pending".equals(u.get("status")) ? "Tizim admini hali tasdiqlamagan. Tasdiqlangach kira olasiz." : "Hisobingiz bloklangan. Tizim adminiga murojaat qiling."));
                    return;
                }
                failed("u:" + key, 3600_000L);
                failed("ip:" + ip, 0);
                r.json(401, Json.map("error", byId ? "PIN noto'g'ri." : "Login yoki parol noto'g'ri."));
            }
            return;
        }

        Object[] a;
        synchronized (this) { a = auth(q); }
        if (a == null) { r.json(401, Json.map("error", "Qaytadan kiring")); return; }
        Map<String, Object> me = (Map<String, Object>) a[0];
        String key = (String) a[1];

        if (m.equals("POST") && p.equals("account")) {
            Map<String, Object> b = q.json(10000);
            synchronized (this) {
                String uid = S(me.get("id"));
                long w = locked("acc:" + uid);
                if (w > 0) { r.json(429, Json.map("error", "Ko'p marta xato kiritildi. " + waitTxt(w) + " keyin urinib ko'ring.")); return; }
                if (!(b.get("password") instanceof String) || !sameHex(pinHash((String) b.get("password"), S(me.get("salt"))), me.get("hash"))) {
                    failed("acc:" + uid, 3600_000L);
                    r.json(403, Json.map("error", "Hozirgi parol noto'g'ri"));
                    return;
                }
                fails.remove("acc:" + uid);
                List<Map<String, Object>> l = usersAll();
                Map<String, Object> nu = copy(me);
                if (b.containsKey("login")) {
                    String lg = normLogin(b.get("login"));
                    if (!loginOk(lg)) { r.json(400, Json.map("error", LOGIN_ERR)); return; }
                    if (loginTaken(l, lg, uid)) { r.json(409, Json.map("error", "Bu login band, boshqasini tanlang")); return; }
                    nu.put("login", lg);
                }
                if (b.containsKey("newPassword")) {
                    if (!passOk(b.get("newPassword"))) { r.json(400, Json.map("error", PASS_ERR)); return; }
                    String salt = rnd(16);
                    nu.put("salt", salt);
                    nu.put("hash", pinHash((String) b.get("newPassword"), salt));
                }
                List<Object> nl = new ArrayList<>();
                for (Map<String, Object> x : l) nl.add(uid.equals(x.get("id")) ? nu : x);
                setUsers(nl);
                String token = "";
                if (!S(nu.get("hash")).equals(S(me.get("hash")))) { dropSessionsOf(uid); sentIds.remove(key); token = newSession(uid); }
                r.json(200, Json.map("ok", true, "user", pub(nu), "token", token));
            }
            return;
        }
        if (m.equals("POST") && p.equals("logout")) {
            synchronized (this) {
                Sess s = sessions.get(key);
                if (s != null) s.off = true;
                sentIds.remove(key);
                saveSessions();
            }
            r.json(200, Json.map("ok", true));
            return;
        }
        if (m.equals("GET") && p.equals("changes")) {
            synchronized (this) {
                double since = Json.num(q.param("since"));
                Map<String, Object> res = changes(since, me, key);
                res.put("me", pub(me));
                res.put("servers", clientServers());
                r.json(200, res);
            }
            return;
        }
        if (p.startsWith("doc/") && p.indexOf('/', 4) < 0) {
            String id = Http.decode(p.substring(4));
            if (!ID_RE.matcher(id).matches()) { r.json(400, Json.map("error", "Yozuv nomi noto'g'ri")); return; }
            if (m.equals("PUT")) {
                Map<String, Object> b = q.json(2_000_000L);
                synchronized (this) {
                    Map<String, Object> stored = doc(id);
                    Map<String, Object> data = M(b.get("data"));
                    if (data == null) { r.json(400, Json.map("error", "Yozuv bo'sh")); return; }
                    if (!canWrite(me, id, data, stored)) { r.json(403, Json.map("error", "Ruxsat yo'q")); return; }
                    if (stored != null && Json.num(data.get("updatedAt")) < Json.num(stored.get("updatedAt"))) { r.json(409, Json.map("error", "Yangiroq yozuv bor", "doc", stripDoc(id, stored))); return; }
                    double ua = Json.num(data.get("updatedAt"));
                    data.put("updatedAt", ua != 0 ? (ua == Math.rint(ua) ? (Object) (long) ua : (Object) ua) : (Object) now());
                    if (id.equals("settings")) {
                        Object[] e = writeSettings(me, data);
                        if (e != null) { r.json((Integer) e[0], Json.map("error", e[1], "doc", stripDoc(id, settings()))); return; }
                        r.json(200, Json.map("ok", true, "seq", seq));
                        return;
                    }
                    if (data.containsKey("id") && !id.equals(data.get("id"))) { r.json(400, Json.map("error", "Yozuv nomi mos emas")); return; }
                    if (stored == null && !id.startsWith("k-")) owner.put(id, S(me.get("id")));
                    putDoc(id, data);
                    r.json(200, Json.map("ok", true, "seq", seq));
                }
                return;
            }
            if (m.equals("DELETE")) {
                synchronized (this) {
                    String role = S(me.get("role"));
                    if (id.equals("settings") || !(role.equals("admin") || (id.startsWith("k-") && role.equals("manager")))) { r.json(403, Json.map("error", "Ruxsat yo'q")); return; }
                    delDoc(id, 0);
                    r.json(200, Json.map("ok", true, "seq", seq));
                }
                return;
            }
        }
        if (m.equals("GET") && p.equals("backup")) {
            if (!"admin".equals(me.get("role"))) { r.json(403, Json.map("error", "Ruxsat yo'q")); return; }
            synchronized (this) {
                List<Object> shifts = new ArrayList<>(), kirim = new ArrayList<>();
                for (Map.Entry<String, Doc> e : docs.entrySet()) {
                    if (e.getKey().equals("settings")) continue;
                    (e.getKey().startsWith("k-") ? kirim : shifts).add(stripDoc(e.getKey(), e.getValue().data));
                }
                SimpleDateFormat iso = new SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.ROOT);
                iso.setTimeZone(java.util.TimeZone.getTimeZone("UTC"));
                r.json(200, Json.map("app", "zapravka", "v", 1, "at", iso.format(new java.util.Date()), "settings", settings(), "shifts", shifts, "kirim", kirim));
            }
            return;
        }
        if (p.equals("servers") || p.startsWith("servers/")) { serversApi(q, r, p, m, me); return; }
        if (m.equals("GET") && p.equals("info")) {
            List<Object> ips = new ArrayList<Object>(lanIps());
            r.json(200, Json.map("ips", ips, "port", cfg.port, "version", VERSION));
            return;
        }
        if (p.equals("tg") && m.equals("GET")) {
            synchronized (this) {
                r.json(200, Json.map("ready", tgReady(), "auto", !Boolean.FALSE.equals(tgc.get("auto")), "chatName", S(tgc.get("chatName")), "hasToken", !S(tgc.get("token")).isEmpty(),
                        "chat", "admin".equals(me.get("role")) ? S(tgc.get("chat")) : "", "queue", tgQueue.size()));
            }
            return;
        }
        if (p.equals("tg/send") && m.equals("POST")) {
            Map<String, Object> b = q.json(100000);
            String text = cut(S(b.get("text")), 40000);
            if (text.isEmpty()) { r.json(400, Json.map("error", "Matn bo'sh")); return; }
            boolean ready;
            synchronized (this) { ready = tgReady(); }
            if (!ready) { r.json(200, Json.map("res", "err:Telegram sozlanmagan")); return; }
            String shiftId = match(ID_RE, b.get("shiftId")) ? (String) b.get("shiftId") : "";
            String res = tgPost(text);
            synchronized (this) {
                if (res.equals("offline")) {
                    tgQueue.add(Json.map("text", text, "shiftId", shiftId, "at", now()));
                    saveTg();
                } else if (res.equals("ok") && !shiftId.isEmpty()) markSent(shiftId);
            }
            r.json(200, Json.map("res", res));
            return;
        }
        if (p.startsWith("tg/") && !"admin".equals(me.get("role"))) { r.json(403, Json.map("error", "Ruxsat yo'q")); return; }
        if (p.equals("tg/config") && m.equals("POST")) {
            Map<String, Object> b = q.json(10000);
            synchronized (this) {
                if (b.get("token") instanceof String && !((String) b.get("token")).trim().isEmpty()) {
                    String t = ((String) b.get("token")).trim();
                    if (!TG_TOKEN.matcher(t).matches()) { r.json(400, Json.map("error", "Token noto'g'ri ko'rinishda")); return; }
                    tgc.put("token", t);
                }
                if (b.get("chat") instanceof String) {
                    String c = ((String) b.get("chat")).trim();
                    if (!c.isEmpty() && !TG_CHAT.matcher(c).matches()) { r.json(400, Json.map("error", "Chat raqami noto'g'ri")); return; }
                    if (!c.equals(S(tgc.get("chat")))) tgc.put("chatName", "");
                    tgc.put("chat", c);
                }
                if (b.get("auto") instanceof Boolean) tgc.put("auto", b.get("auto"));
                if (Boolean.TRUE.equals(b.get("forget"))) { tgc.put("token", ""); tgc.put("chat", ""); tgc.put("chatName", ""); }
                tgc.put("updatedAt", bump(tgc.get("updatedAt")));
                saveTg();
                r.json(200, Json.map("ok", true, "ready", tgReady()));
            }
            return;
        }
        if (p.equals("tg/find") && m.equals("POST")) {
            synchronized (this) { if (!match(TG_TOKEN, tgc.get("token"))) { r.json(400, Json.map("error", "Avval bot tokenini saqlang")); return; } }
            try {
                Map<String, Object> j = tgCall("getUpdates", new LinkedHashMap<String, String>());
                if (!Boolean.TRUE.equals(j.get("ok"))) { r.json(200, Json.map("error", "Telegram tokenni qabul qilmadi: " + S(j.get("description")))); return; }
                Map<String, Object> c = null;
                for (Object o : L(j.get("result"))) {
                    Map<String, Object> u = M(o);
                    if (u == null) continue;
                    Map<String, Object> x = M(u.get("message"));
                    if (x == null) x = M(u.get("channel_post"));
                    if (x == null) x = M(u.get("edited_message"));
                    if (x == null) x = M(u.get("my_chat_member"));
                    if (x != null && M(x.get("chat")) != null) c = M(x.get("chat"));
                }
                if (c == null) { r.json(200, Json.map("error", "Chat topilmadi. Botingizga /start yozing (guruh bo'lsa, guruhga bitta xabar yozing) va qayta bosing.")); return; }
                synchronized (this) {
                    tgc.put("chat", S(c.get("id")));
                    String nm = S(c.get("title"));
                    if (nm.isEmpty()) nm = (S(c.get("first_name")) + " " + S(c.get("last_name"))).trim();
                    if (nm.isEmpty()) nm = S(c.get("username"));
                    tgc.put("chatName", cut(nm, 80));
                    tgc.put("updatedAt", bump(tgc.get("updatedAt")));
                    saveTg();
                    r.json(200, Json.map("chat", tgc.get("chat"), "chatName", tgc.get("chatName")));
                }
            } catch (IOException e) {
                r.json(200, Json.map("error", "Telegramga ulanib bo'lmadi. Server telefonida internetni tekshiring."));
            }
            return;
        }
        if (p.equals("tg/test") && m.equals("POST")) {
            boolean ready;
            synchronized (this) { ready = tgReady(); }
            if (!ready) { r.json(200, Json.map("res", "err:Token va chat raqamini kiriting")); return; }
            r.json(200, Json.map("res", tgPost("Zapravka kassasi: sinov xabari. Smena hisobotlari shu yerga keladi.")));
            return;
        }
        r.json(404, Json.map("error", "Topilmadi"));
    }

    /* ---------- ishga tushirish ---------- */
    public void start() throws IOException {
        ensureName();
        http = new Http(this::handle);
        http.start(cfg.host, cfg.port);
        running = true;
        synchronized (this) { selfEntry(); saveDb(); }
        Thread mesh = new Thread(() -> {
            while (running) {
                try { meshTick(); } catch (Exception e) { e.printStackTrace(); }
                try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
            }
        }, "mesh");
        mesh.setDaemon(true);
        mesh.start();
        Thread tg = new Thread(() -> {
            try { Thread.sleep(3000); } catch (InterruptedException e) { return; }
            while (running) {
                try { tgFlush(); } catch (Exception e) { e.printStackTrace(); }
                try { Thread.sleep(60000); } catch (InterruptedException e) { break; }
            }
        }, "telegram");
        tg.setDaemon(true);
        tg.start();
    }

    public void stop() {
        running = false;
        if (http != null) http.stop();
        syncPool.shutdownNow();
    }

    public int port() { return cfg.port; }
}
