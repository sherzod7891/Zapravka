package uz.zapravka.server;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.net.nsd.NsdManager;
import android.net.nsd.NsdServiceInfo;
import android.net.wifi.WifiManager;
import android.os.Build;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

import java.net.BindException;
import java.util.List;
import java.util.Map;

import uz.zapravka.server.core.Core;

/**
 * Serverni fonda ushlab turadi: ekran o'chsa ham, ilova yopilsa ham ishlayveradi.
 * Telefon qayta yoqilsa BootReceiver uni yana ishga tushiradi.
 */
public class ServerService extends Service {
    static final String CHANNEL = "server";
    static final int NOTE_ID = 1;
    static volatile boolean running;
    static volatile String error = "";

    private PowerManager.WakeLock wake;
    private WifiManager.WifiLock wifi;
    private final Handler ui = new Handler(Looper.getMainLooper());
    private Core core;

    static void start(Context ctx) {
        Intent i = new Intent(ctx, ServerService.class);
        if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(i);
        else ctx.startService(i);
    }

    static void stop(Context ctx) { ctx.stopService(new Intent(ctx, ServerService.class)); }

    @Override
    public void onCreate() {
        super.onCreate();
        Holder.init(this);
        if (Build.VERSION.SDK_INT >= 26) {
            NotificationChannel ch = new NotificationChannel(CHANNEL, "Server holati", NotificationManager.IMPORTANCE_LOW);
            ch.setShowBadge(false);
            ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).createNotificationChannel(ch);
        }
    }

    @Override
    public int onStartCommand(Intent intent, int flags, int startId) {
        Notification n = note("Server ishga tushmoqda...");
        try {
            if (Build.VERSION.SDK_INT >= 34) startForeground(NOTE_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
            else startForeground(NOTE_ID, n);
        } catch (Exception e) {
            // Android fonda xizmat ochishga ruxsat bermadi (masalan, telefon o'zi qayta ishga tushirganda)
            error = "Android serverni fonda yoqishga ruxsat bermadi. \"Telefon server\" ilovasini oching, server o'zi yoqiladi.";
            Holder.log(error + " (" + e.getClass().getSimpleName() + ")");
            stopSelf();
            return START_NOT_STICKY;
        }
        if (core == null) {
            core = Holder.core(this);
            if (!core.isConfigured()) { error = "Server hali tizimga ulanmagan."; stopSelf(); return START_NOT_STICKY; }
            new Thread(() -> {
                try {
                    // xizmat tez qayta yoqilsa, eski server portni bir zum ushlab turishi mumkin
                    for (int i = 0; ; i++) {
                        try { core.start(); break; }
                        catch (BindException be) { if (i >= 5) throw be; Thread.sleep(1000); }
                    }
                    running = true;
                    error = "";
                    bad = 0;
                    Holder.log("Server ishga tushdi: port " + Holder.PORT);
                    ui.post(this::announce);
                } catch (BindException e) {
                    error = Holder.PORT + "-port band. Shu telefonda boshqa server (masalan Termux) ishlamayotganini tekshiring.";
                    Holder.log(error);
                    ui.post(this::stopSelf);
                } catch (Exception e) {
                    error = "Server ishga tushmadi: " + e.getMessage();
                    Holder.log(error);
                    ui.post(this::stopSelf);
                }
            }, "server-start").start();
            lock();
            ui.postDelayed(tick, 2000);
        }
        return START_STICKY;
    }

    private int bad;
    static final String NSD_TYPE = "_zapravka._tcp.";
    private NsdManager.RegistrationListener nsdReg;

    /**
     * Wi-Fi tarmog'ida "men Zapravka serveriman" deb e'lon qiladi.
     * Shunda kassa telefonlari manzil yozmasdan, telefonning manzili o'zgarsa ham, serverni o'zi topadi.
     */
    private void announce() {
        if (nsdReg != null || core == null) return;
        try {
            NsdServiceInfo si = new NsdServiceInfo();
            String nm = core.name();
            si.setServiceName(("Zapravka " + (nm == null ? "" : nm)).trim());
            si.setServiceType(NSD_TYPE);
            si.setPort(Holder.PORT);
            si.setAttribute("g", core.group());
            si.setAttribute("id", core.serverId());
            nsdReg = new NsdManager.RegistrationListener() {
                @Override public void onRegistrationFailed(NsdServiceInfo i, int e) { Holder.log("Tarmoqda e'lon qilib bo'lmadi (" + e + ")"); }
                @Override public void onUnregistrationFailed(NsdServiceInfo i, int e) { }
                @Override public void onServiceRegistered(NsdServiceInfo i) { Holder.log("Tarmoqda e'lon qilindi: kassalar serverni o'zi topadi"); }
                @Override public void onServiceUnregistered(NsdServiceInfo i) { }
            };
            ((NsdManager) getSystemService(NSD_SERVICE)).registerService(si, NsdManager.PROTOCOL_DNS_SD, nsdReg);
        } catch (Exception e) {
            nsdReg = null;
            Holder.log("Tarmoqda e'lon qilib bo'lmadi: " + e.getMessage());
        }
    }

    private void unannounce() {
        if (nsdReg == null) return;
        try { ((NsdManager) getSystemService(NSD_SERVICE)).unregisterService(nsdReg); } catch (Exception e) { /* */ }
        nsdReg = null;
    }

    private final Runnable tick = new Runnable() {
        @Override
        public void run() {
            if (core == null) return;
            final Core c = core;
            new Thread(() -> {
                boolean ok = !running || Holder.checkHealth();
                ui.post(() -> {
                    if (core != c) return;
                    if (ok) bad = 0;
                    else if (++bad >= 3) { bad = 0; restartCore(c); }
                    ((NotificationManager) getSystemService(NOTIFICATION_SERVICE)).notify(NOTE_ID, note(ok ? summary(c) : "Server javob bermayapti, qayta yoqilmoqda..."));
                });
            }, "health").start();
            ui.postDelayed(this, 15000);
        }
    };

    /** Server ichida ish to'xtab qolsa (3 marta ketma-ket javob bermasa), uni shu xizmat ichida qayta yoqadi. */
    private void restartCore(final Core c) {
        Holder.log("Server 45 soniya javob bermadi, qayta yoqilmoqda");
        running = false;
        new Thread(() -> {
            try { c.stop(); } catch (Exception e) { /* */ }
            for (int i = 0; i < 6; i++) {
                try { Thread.sleep(1000); c.start(); running = true; error = ""; Holder.log("Server qayta yoqildi"); return; }
                catch (Exception e) { error = "Server qayta yoqilmadi: " + e.getMessage(); }
            }
            Holder.log(error);
        }, "server-restart").start();
    }

    static String summary(Core c) {
        if (c.isBlocked()) return "Tizim admini bu serverni blokladi";
        if (!c.isSynced()) return "Boshqa serverlardan ma'lumot olinmoqda...";
        int ok = 0, all = 0;
        for (Map<String, Object> p : c.peers()) {
            if (!"active".equals(p.get("status"))) continue;
            all++;
            if ("ok".equals(p.get("link"))) ok++;
        }
        List<String> u = c.urls();
        String addr = u.isEmpty() ? "Wi-Fi ga ulaning" : u.get(0);
        return all == 0 ? "Ishlayapti: " + addr : "Ishlayapti: " + addr + " · " + ok + "/" + all + " server bilan aloqa";
    }

    private Notification note(String text) {
        PendingIntent open = PendingIntent.getActivity(this, 0, new Intent(this, MainActivity.class), PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
        Notification.Builder b = Build.VERSION.SDK_INT >= 26 ? new Notification.Builder(this, CHANNEL) : new Notification.Builder(this);
        return b.setSmallIcon(android.R.drawable.stat_sys_upload_done)
                .setContentTitle("Telefon server")
                .setContentText(text)
                .setOngoing(true)
                .setContentIntent(open)
                .build();
    }

    @SuppressWarnings("deprecation")
    private void lock() {
        try {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "zapravka:server");
            wake.setReferenceCounted(false);
            wake.acquire();
        } catch (Exception e) { Holder.log("Uyg'oq ushlab turib bo'lmadi: " + e.getMessage()); }
        try {
            WifiManager wm = (WifiManager) getApplicationContext().getSystemService(WIFI_SERVICE);
            wifi = wm.createWifiLock(WifiManager.WIFI_MODE_FULL_HIGH_PERF, "zapravka:server");
            wifi.setReferenceCounted(false);
            wifi.acquire();
        } catch (Exception e) { /* Wi-Fi yo'q */ }
    }

    @Override
    public void onDestroy() {
        ui.removeCallbacksAndMessages(null);
        unannounce();
        running = false;
        if (core != null) {
            final Core c = core;
            core = null;
            new Thread(c::stop, "server-stop").start();
            Holder.reset();
            Holder.log("Server to'xtatildi");
        }
        try { if (wake != null && wake.isHeld()) wake.release(); } catch (Exception e) { /* */ }
        try { if (wifi != null && wifi.isHeld()) wifi.release(); } catch (Exception e) { /* */ }
        super.onDestroy();
    }

    @Override
    public IBinder onBind(Intent intent) { return null; }
}
