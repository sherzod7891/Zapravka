package uz.zapravka.kassa;

import android.content.Context;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;

import java.io.ByteArrayOutputStream;
import java.io.InputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.HttpURLConnection;
import java.net.NetworkInterface;
import java.net.Socket;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

import org.json.JSONObject;

/**
 * Zapravka serverini o'zi qidiradi, foydalanuvchi manzil yozishi shart emas.
 * Tartib: eslab qolingan serverlar, shu telefondagi "Telefon server", Wi-Fi tarmog'idagi e'lon (NSD),
 * hotspot bergan telefon, oxirida tarmoqdagi barcha manzillarning 8080-porti.
 * Avval shu tizimda ishlagan bo'lsa, faqat o'sha tizimning serveri (group belgisi bir xil) olinadi.
 * Fon oqimida chaqiring.
 */
final class Finder {
    static final int PORT = 8080;
    static final String NSD_TYPE = "_zapravka._tcp.";

    /** Topilgan server: manzil va uning tizim belgisi. */
    static final class Hit {
        final String url, group;
        Hit(String url, String group) { this.url = url; this.group = group; }
    }

    interface Progress { void step(String text); }

    private Finder() { }

    /** Tizimning asosiy internet serveri: kassa birinchi ochilganda shunga o'zi ulanadi. */
    static final String MAIN_SERVER = "https://id597.vps.doliyev.uz/";

    static Hit find(Context ctx, List<String> known, String exclude, String group, Progress pr) {
        Set<String> tried = new LinkedHashSet<>();
        if (exclude != null) tried.add(exclude);
        say(pr, "Eslab qolingan serverlar tekshirilmoqda…");
        Hit h = firstOk(known, tried, group, 3000);
        if (h != null) return h;

        say(pr, "Asosiy internet server tekshirilmoqda…");
        h = firstOk(Collections.singletonList(MAIN_SERVER), tried, group, 6000);
        if (h != null) return h;

        say(pr, "Shu telefondagi server tekshirilmoqda…");
        List<String> one = new ArrayList<>();
        one.add("http://127.0.0.1:" + PORT + "/");
        String gw = gateway(ctx);
        if (gw != null) one.add("http://" + gw + ":" + PORT + "/");
        h = firstOk(one, tried, group, 2500);
        if (h != null) return h;

        say(pr, "Wi-Fi tarmog'ida server qidirilmoqda…");
        h = firstOk(nsd(ctx, group, 6000), tried, group, 2500);
        if (h != null) return h;

        say(pr, "Tarmoqdagi barcha telefonlar tekshirilmoqda…");
        return firstOk(scan(), tried, group, 2500);
    }

    private static void say(Progress pr, String t) { if (pr != null) try { pr.step(t); } catch (Exception e) { /* */ } }

    private static Hit firstOk(List<String> urls, Set<String> tried, String group, int timeout) {
        for (String u : urls) {
            if (u == null || !tried.add(u)) continue;
            JSONObject j = health(u, timeout);
            if (j == null || !j.optBoolean("ok", false) || j.optBoolean("blocked", false)) continue;
            String g = j.optString("group", "");
            if (group != null && !group.isEmpty() && !group.equals(g)) continue;
            return new Hit(u, g);
        }
        return null;
    }

    /** Serverning /api/health javobi yoki null. */
    static JSONObject health(String base, int timeout) {
        HttpURLConnection c = null;
        try {
            c = (HttpURLConnection) new URL(base + "api/health").openConnection();
            c.setConnectTimeout(timeout);
            c.setReadTimeout(timeout);
            c.setUseCaches(false);
            c.setInstanceFollowRedirects(false);
            if (c.getResponseCode() != 200) return null;
            try (InputStream in = c.getInputStream()) {
                ByteArrayOutputStream o = new ByteArrayOutputStream();
                byte[] b = new byte[4096];
                int k;
                while ((k = in.read(b)) > 0 && o.size() < 65536) o.write(b, 0, k);
                JSONObject j = new JSONObject(new String(o.toByteArray(), StandardCharsets.UTF_8));
                return j.has("version") ? j : null;
            }
        } catch (Exception e) {
            return null;
        } finally {
            if (c != null) c.disconnect();
        }
    }

    /** Hotspot bergan telefon (Wi-Fi tarmog'ining darvozasi). */
    @SuppressWarnings("deprecation")
    private static String gateway(Context ctx) {
        try {
            WifiManager wm = (WifiManager) ctx.getApplicationContext().getSystemService(Context.WIFI_SERVICE);
            int g = wm.getDhcpInfo().gateway;
            if (g == 0) return null;
            return (g & 0xff) + "." + ((g >> 8) & 0xff) + "." + ((g >> 16) & 0xff) + "." + ((g >> 24) & 0xff);
        } catch (Exception e) {
            return null;
        }
    }

    /** Wi-Fi tarmog'ida "Telefon server" e'lon qilgan serverlarni yig'adi. O'z tizimidagisi birinchi turadi. */
    private static List<String> nsd(Context ctx, final String group, long waitMs) {
        final List<String> mine = Collections.synchronizedList(new ArrayList<>());
        final List<String> other = Collections.synchronizedList(new ArrayList<>());
        final NsdManager nm;
        try { nm = (NsdManager) ctx.getApplicationContext().getSystemService(Context.NSD_SERVICE); }
        catch (Exception e) { return new ArrayList<>(); }
        if (nm == null) return new ArrayList<>();
        final List<NsdServiceInfo> found = Collections.synchronizedList(new ArrayList<>());
        NsdManager.DiscoveryListener dl = new NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String t, int e) { }
            @Override public void onStopDiscoveryFailed(String t, int e) { }
            @Override public void onDiscoveryStarted(String t) { }
            @Override public void onDiscoveryStopped(String t) { }
            @Override public void onServiceFound(NsdServiceInfo si) { found.add(si); }
            @Override public void onServiceLost(NsdServiceInfo si) { }
        };
        try { nm.discoverServices(NSD_TYPE, NsdManager.PROTOCOL_DNS_SD, dl); }
        catch (Exception e) { return new ArrayList<>(); }
        long end = System.currentTimeMillis() + waitMs;
        int next = 0;
        try {
            while (System.currentTimeMillis() < end) {
                NsdServiceInfo si = null;
                synchronized (found) { if (next < found.size()) si = found.get(next++); }
                if (si == null) { Thread.sleep(200); continue; }
                // bir vaqtda faqat bitta manzil aniqlanadi (eski Android shuni talab qiladi)
                final AtomicReference<NsdServiceInfo> got = new AtomicReference<>();
                final Object lock = new Object();
                try {
                    nm.resolveService(si, new NsdManager.ResolveListener() {
                        @Override public void onResolveFailed(NsdServiceInfo i, int e) { synchronized (lock) { lock.notifyAll(); } }
                        @Override public void onServiceResolved(NsdServiceInfo i) { got.set(i); synchronized (lock) { lock.notifyAll(); } }
                    });
                    synchronized (lock) { if (got.get() == null) lock.wait(3000); }
                } catch (Exception e) { continue; }
                NsdServiceInfo r = got.get();
                if (r == null || r.getHost() == null) continue;
                InetAddress a = r.getHost();
                String host = a instanceof Inet4Address ? a.getHostAddress() : "[" + a.getHostAddress().replaceAll("%.*$", "") + "]";
                String u = "http://" + host + ":" + (r.getPort() > 0 ? r.getPort() : PORT) + "/";
                String g = "";
                try {
                    byte[] gb = r.getAttributes().get("g");
                    if (gb != null) g = new String(gb, StandardCharsets.UTF_8);
                } catch (Exception e) { /* */ }
                if (group != null && !group.isEmpty() && group.equals(g)) mine.add(u); else other.add(u);
                if (!mine.isEmpty()) break;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } finally {
            try { nm.stopServiceDiscovery(dl); } catch (Exception e) { /* */ }
        }
        List<String> out = new ArrayList<>(mine);
        out.addAll(other);
        return out;
    }

    /** Telefon ulangan tarmoq(lar)dagi har bir manzilning 8080-portini tez tekshiradi. */
    private static List<String> scan() {
        List<String> prefixes = new ArrayList<>();
        try {
            Enumeration<NetworkInterface> it = NetworkInterface.getNetworkInterfaces();
            while (it != null && it.hasMoreElements()) {
                NetworkInterface ni = it.nextElement();
                if (!ni.isUp() || ni.isLoopback()) continue;
                Enumeration<InetAddress> as = ni.getInetAddresses();
                while (as.hasMoreElements()) {
                    InetAddress a = as.nextElement();
                    if (!(a instanceof Inet4Address) || !a.isSiteLocalAddress()) continue;
                    String ip = a.getHostAddress();
                    String pre = ip.substring(0, ip.lastIndexOf('.') + 1);
                    if (!prefixes.contains(pre)) prefixes.add(pre);
                }
            }
        } catch (Exception e) { /* */ }
        final List<String> open = Collections.synchronizedList(new ArrayList<>());
        if (prefixes.isEmpty()) return open;
        ExecutorService ex = Executors.newFixedThreadPool(48);
        for (int p = 0; p < prefixes.size() && p < 3; p++) {
            final String pre = prefixes.get(p);
            for (int i = 1; i < 255; i++) {
                final String ip = pre + i;
                ex.execute(() -> {
                    try (Socket s = new Socket()) {
                        s.connect(new InetSocketAddress(ip, PORT), 400);
                        open.add("http://" + ip + ":" + PORT + "/");
                    } catch (Exception e) { /* yopiq */ }
                });
            }
        }
        ex.shutdown();
        try { ex.awaitTermination(15, TimeUnit.SECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        ex.shutdownNow();
        synchronized (open) { return new ArrayList<>(open); }
    }
}
