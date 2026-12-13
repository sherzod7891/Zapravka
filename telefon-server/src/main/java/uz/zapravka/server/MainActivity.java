package uz.zapravka.server;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.graphics.Color;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import uz.zapravka.server.core.Core;

/**
 * Telefon server oynasi.
 * Ulanmagan bo'lsa: tizim admini bergan server manzili, token va kod so'raladi.
 * Ulangan bo'lsa: server holati, manzillari, boshqa serverlar bilan aloqa va jurnal ko'rsatiladi.
 */
public class MainActivity extends Activity {
    static final int BG = Color.parseColor("#06222e"), CARD = Color.parseColor("#0d3445"), ACCENT = Color.parseColor("#f5b301"),
            TEXT = Color.WHITE, MUTED = Color.parseColor("#9fb6c1"), OK = Color.parseColor("#4cd08a"), BAD = Color.parseColor("#ff6b6b");

    private final Handler ui = new Handler(Looper.getMainLooper());
    private LinearLayout root;
    private boolean busy;
    private String joinMsg = "";
    private boolean configuredShown;
    private TextView status, addrs, peers, counts, log, setupInfo;
    private LinearLayout setupCard;
    private Button runBtn, batteryBtn;

    @Override
    protected void onCreate(Bundle b) {
        super.onCreate(b);
        getWindow().setStatusBarColor(BG);
        ScrollView sv = new ScrollView(this);
        sv.setBackgroundColor(BG);
        sv.setFillViewport(true);
        root = new LinearLayout(this);
        root.setOrientation(LinearLayout.VERTICAL);
        int p = dp(18);
        root.setPadding(p, p, p, p);
        sv.addView(root);
        setContentView(sv);
        Holder.init(this);
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission("android.permission.POST_NOTIFICATIONS") != 0)
            requestPermissions(new String[]{"android.permission.POST_NOTIFICATIONS"}, 1);
        build();
        autoStart(getIntent());
    }

    @Override
    protected void onNewIntent(Intent i) {
        super.onNewIntent(i);
        setIntent(i);
        autoStart(i);
    }

    /**
     * Kassa ilovasi shu telefondagi server javob bermayotganini ko'rib, bu oynani ochdi.
     * Server sozlangan bo'lsa, uni yoqamiz va javob bera boshlagach kassaga qaytamiz.
     * Yoqilmasa, oyna ochiq qoladi va xatoni ko'rsatadi.
     */
    private void autoStart(Intent i) {
        if (i == null || !"uz.zapravka.server.START".equals(i.getAction())) return;
        setIntent(new Intent(this, MainActivity.class));
        final Core c = Holder.core(this);
        if (!c.isConfigured() || c.isBlocked()) return;
        Holder.setWanted(this, true);
        ServerService.error = "";
        Holder.log("Kassa ilovasi so'radi: server yoqilmoqda");
        try { ServerService.start(this); }
        catch (Exception e) { ServerService.error = "Server yoqilmadi: " + e.getMessage(); Holder.log(ServerService.error); return; }
        new Thread(() -> {
            for (int k = 0; k < 20; k++) {
                try { Thread.sleep(500); } catch (InterruptedException e) { return; }
                if (!ServerService.error.isEmpty()) return;
                if (ServerService.running && Holder.checkHealth()) { ui.post(this::finish); return; }
            }
        }, "autostart").start();
    }

    @Override
    protected void onResume() {
        super.onResume();
        ui.post(refresh);
    }

    @Override
    protected void onPause() {
        super.onPause();
        ui.removeCallbacks(refresh);
    }

    private final Runnable refresh = new Runnable() {
        @Override
        public void run() {
            Core c = Holder.core(MainActivity.this);
            if (c.isConfigured() != configuredShown) build();
            if (configuredShown) update(c);
            if (ServerService.running && System.currentTimeMillis() - Holder.healthAt > 5000) new Thread(Holder::checkHealth, "health").start();
            ui.postDelayed(this, 2000);
        }
    };

    /* ---------- oynalar ---------- */
    private void build() {
        root.removeAllViews();
        Core c = Holder.core(this);
        configuredShown = c.isConfigured();
        TextView h = text("Telefon server", 26, TEXT);
        h.setTypeface(Typeface.DEFAULT_BOLD);
        root.addView(h);
        root.addView(text("Zapravka kassasi uchun server", 15, MUTED));
        space(14);
        if (configuredShown) buildStatus(c);
        else buildJoin();
    }

    private void buildJoin() {
        LinearLayout card = card();
        card.addView(text("Bu telefonni serverga aylantirish", 18, TEXT));
        space(card, 6);
        card.addView(text("Tizim admini Zapravka ilovasida Sozlamalar > Serverlar > \"Yangi server qo'shish\" ni bosadi va server manzili, token va kodni beradi. Ularni shu yerga kiriting.", 14, MUTED));
        space(card, 12);
        final EditText url = field(card, "Ishlab turgan server manzili", "masalan https://zapravka.uz yoki 192.168.1.5:8080", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_URI);
        final EditText tok = field(card, "Token", "ZS-XXXX-XXXX-XXXX-XXXX", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS | InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS);
        final EditText code = field(card, "Kod", "6 raqam", InputType.TYPE_CLASS_NUMBER | InputType.TYPE_NUMBER_VARIATION_PASSWORD);
        final EditText name = field(card, "Bu serverning nomi", "masalan Kassa yonidagi telefon", InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_FLAG_CAP_SENTENCES);
        name.setText(Build.MODEL);
        space(card, 8);
        final TextView msg = text(joinMsg, 14, BAD);
        final Button go = button("Tizimga ulash", true);
        card.addView(go);
        space(card, 8);
        card.addView(msg);
        go.setOnClickListener(v -> {
            if (busy) return;
            final String u = url.getText().toString().trim(), t = tok.getText().toString().trim(), k = code.getText().toString().trim(), n = name.getText().toString().trim();
            if (u.isEmpty() || t.isEmpty() || k.isEmpty()) { msg.setTextColor(BAD); msg.setText("Manzil, token va kodni kiriting."); return; }
            busy = true;
            go.setEnabled(false);
            msg.setTextColor(MUTED);
            msg.setText("Ulanmoqda...");
            new Thread(() -> {
                Core c = Holder.core(this);
                if (!n.isEmpty()) c.setName(n);
                final String e = c.join(u, t, k);
                ui.post(() -> {
                    busy = false;
                    go.setEnabled(true);
                    if (e != null) { msg.setTextColor(BAD); msg.setText(e); return; }
                    joinMsg = "";
                    Holder.setWanted(this, true);
                    ServerService.start(this);
                    build();
                });
            }, "join").start();
        });
        root.addView(card);
        space(12);
        root.addView(text("Token bir marta ishlaydi va 3 kun amal qiladi. Kod 5 marta xato kiritilsa, token bekor bo'ladi.", 13, MUTED));
        space(16);

        // Hali hech qanday server yo'q bo'lsa: shu telefon tizimning birinchi serveri bo'ladi
        LinearLayout first = card();
        first.addView(text("Hali server yo'qmi?", 18, TEXT));
        space(first, 6);
        first.addView(text("Bu telefonni tizimning birinchi serveri qiling. Keyin kassa ilovasini unga ulab, tizim adminini yaratasiz. Boshqa telefonlar va Oracle keyin token va kod bilan qo'shiladi.", 14, MUTED));
        space(first, 12);
        final Button mk = button("Birinchi server qilish", false);
        mk.setOnClickListener(v -> {
            if (busy) return;
            new AlertDialog.Builder(this)
                    .setTitle("Birinchi server qilinsinmi?")
                    .setMessage("Bu telefonda yangi, bo'sh tizim ochiladi. Agar sizda boshqa ishlab turgan server bo'lsa, buning o'rniga yuqoridagi token va kod bilan ulang.")
                    .setNegativeButton("Yo'q", null)
                    .setPositiveButton("Ha, birinchi server", (d, w) -> {
                        busy = true;
                        final String n = name.getText().toString().trim();
                        new Thread(() -> {
                            Core c = Holder.core(this);
                            if (!n.isEmpty()) c.setName(n);
                            c.makeFirst();
                            Holder.log("Bu telefon tizimning birinchi serveri bo'ldi");
                            ui.post(() -> {
                                busy = false;
                                Holder.setWanted(this, true);
                                ServerService.start(this);
                                build();
                            });
                        }, "first").start();
                    })
                    .show();
        });
        first.addView(mk);
        root.addView(first);
    }

    private void buildStatus(Core c) {
        LinearLayout card = card();
        status = text("", 20, TEXT);
        status.setTypeface(Typeface.DEFAULT_BOLD);
        card.addView(status);
        space(card, 4);
        counts = text("", 14, MUTED);
        card.addView(counts);
        space(card, 12);
        runBtn = button("", true);
        runBtn.setOnClickListener(v -> {
            if (ServerService.running || Holder.wanted(this)) {
                Holder.setWanted(this, false);
                ServerService.stop(this);
            } else {
                Holder.setWanted(this, true);
                ServerService.error = "";
                ServerService.start(this);
            }
            ui.postDelayed(refresh, 600);
        });
        card.addView(runBtn);
        root.addView(card);
        space(12);

        // Birinchi kirish: hali xodim yo'q bo'lsa, admin yaratish uchun sozlash kodi
        setupCard = card();
        setupCard.addView(text("Tizim adminini yaratish", 16, TEXT));
        space(setupCard, 6);
        setupInfo = text("", 15, TEXT);
        setupCard.addView(setupInfo);
        root.addView(setupCard);
        space(12);

        LinearLayout a = card();
        a.addView(text("Kassa telefonlari shu manzilga ulanadi", 16, TEXT));
        space(a, 6);
        addrs = text("", 16, ACCENT);
        addrs.setTypeface(Typeface.MONOSPACE);
        a.addView(addrs);
        root.addView(a);
        space(12);

        LinearLayout pc = card();
        pc.addView(text("Boshqa serverlar", 16, TEXT));
        space(pc, 6);
        peers = text("", 14, MUTED);
        pc.addView(peers);
        root.addView(pc);
        space(12);

        LinearLayout tips = card();
        tips.addView(text("Uzluksiz ishlashi uchun", 16, TEXT));
        space(tips, 6);
        tips.addView(text("Telefon zaryadkada va Wi-Fi da tursin. Bitta server o'chsa yoki internetdan uzilsa, qolgan serverlar ishlayveradi va u qaytganda hammasi o'zi tenglashadi.", 14, MUTED));
        space(tips, 10);
        batteryBtn = button("Batareya tejashdan chiqarish", false);
        batteryBtn.setOnClickListener(v -> askBattery());
        tips.addView(batteryBtn);
        if (isXiaomi()) {
            space(tips, 8);
            Button auto = button("Avtomatik ishga tushishga ruxsat berish", false);
            auto.setOnClickListener(v -> openAutostart());
            tips.addView(auto);
            space(tips, 4);
            tips.addView(text("Xiaomi, Redmi va POCO telefonlari fondagi ilovalarni o'zi yopib qo'yadi. Ochilgan ro'yxatda \"Telefon server\" ni yoqing.", 13, MUTED));
        }
        root.addView(tips);
        space(12);

        LinearLayout lg = card();
        lg.addView(text("Jurnal", 16, TEXT));
        space(lg, 6);
        log = text("", 12, MUTED);
        log.setTypeface(Typeface.MONOSPACE);
        lg.addView(log);
        root.addView(lg);
        space(16);

        Button leave = button("Serverni tizimdan chiqarish", false);
        leave.setTextColor(BAD);
        leave.setOnClickListener(v -> new AlertDialog.Builder(this)
                .setTitle("Tizimdan chiqarilsinmi?")
                .setMessage("Bu telefondagi server ma'lumotlari o'chiriladi. Ma'lumotlar boshqa serverlarda saqlanib qoladi. Qayta ulash uchun admindan yangi token va kod kerak bo'ladi.")
                .setNegativeButton("Yo'q", null)
                .setPositiveButton("Ha, chiqarish", (d, w) -> leaveSystem())
                .show());
        root.addView(leave);
        update(c);
        // birinchi marta: batareya tejash serverni o'chirib qo'ymasligi uchun darhol so'raymiz
        android.content.SharedPreferences sp = getSharedPreferences("ui", MODE_PRIVATE);
        if (Build.VERSION.SDK_INT >= 23 && !sp.getBoolean("askedBattery", false)
                && !((PowerManager) getSystemService(POWER_SERVICE)).isIgnoringBatteryOptimizations(getPackageName())) {
            sp.edit().putBoolean("askedBattery", true).apply();
            ui.postDelayed(this::askBattery, 800);
        }
    }

    /** Android'ning "batareya tejashdan chiqarish" oynasini to'g'ridan-to'g'ri ochadi. */
    private void askBattery() {
        if (Build.VERSION.SDK_INT < 23) return;
        try {
            Intent i = new Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS);
            i.setData(android.net.Uri.parse("package:" + getPackageName()));
            startActivity(i);
        } catch (Exception e) {
            try { startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)); }
            catch (Exception e2) { startActivity(new Intent(Settings.ACTION_SETTINGS)); }
        }
    }

    private static boolean isXiaomi() {
        String m = (Build.MANUFACTURER + " " + Build.BRAND).toLowerCase(Locale.ROOT);
        return m.contains("xiaomi") || m.contains("redmi") || m.contains("poco");
    }

    private void openAutostart() {
        try {
            Intent i = new Intent();
            i.setComponent(new android.content.ComponentName("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"));
            startActivity(i);
        } catch (Exception e) {
            try {
                Intent i = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
                i.setData(android.net.Uri.parse("package:" + getPackageName()));
                startActivity(i);
            } catch (Exception e2) { startActivity(new Intent(Settings.ACTION_SETTINGS)); }
        }
    }

    private void leaveSystem() {
        Holder.setWanted(this, false);
        ServerService.stop(this);
        busy = true;
        ui.postDelayed(() -> new Thread(() -> {
            Holder.core(this).wipe();
            Holder.log("Server tizimdan chiqarildi");
            ui.post(() -> { busy = false; build(); });
        }).start(), 1500);
    }

    private void update(Core c) {
        if (status == null) return;
        boolean run = ServerService.running;
        String err = ServerService.error;
        if (c.isBlocked()) { status.setText("Tizim admini bu serverni blokladi"); status.setTextColor(BAD); }
        else if (run && !c.isSynced()) { status.setText("Boshqa serverlardan ma'lumot olinmoqda..."); status.setTextColor(ACCENT); }
        else if (run && !Holder.healthy && Holder.healthAt > 0) { status.setText("Server yoqilgan, lekin javob bermayapti. Bir oz kuting, o'zi qayta yoqiladi."); status.setTextColor(BAD); }
        else if (run) { status.setText("Server ishlayapti"); status.setTextColor(OK); }
        else if (!err.isEmpty()) { status.setText(err); status.setTextColor(BAD); }
        else if (Holder.wanted(this)) { status.setText("Ishga tushmoqda..."); status.setTextColor(ACCENT); }
        else { status.setText("Server to'xtatilgan"); status.setTextColor(MUTED); }
        runBtn.setText(run || Holder.wanted(this) ? "Serverni to'xtatish" : "Serverni ishga tushirish");
        counts.setText("Nomi: " + c.name() + "\nYozuvlar: " + c.docCount() + ", xodimlar: " + c.userCount());
        List<String> u = c.urls();
        StringBuilder a = new StringBuilder();
        for (String x : u) {
            if (x.startsWith("http://127.")) continue;
            a.append(x.replaceFirst("^http://", "")).append('\n');
        }
        addrs.setText(a.length() == 0 ? "Wi-Fi yoki hotspotga ulaning" : a.toString().trim());
        StringBuilder p = new StringBuilder();
        SimpleDateFormat t = new SimpleDateFormat("HH:mm", Locale.ROOT);
        for (Map<String, Object> e : c.peers()) {
            String st = String.valueOf(e.get("status")), link = String.valueOf(e.get("link"));
            long last = e.get("lastOk") instanceof Number ? ((Number) e.get("lastOk")).longValue() : 0;
            String state = "blocked".equals(st) ? "bloklangan" : "ok".equals(link) ? "aloqa bor" : "offline".equals(link) ? "aloqa yo'q" + (last > 0 ? " (oxirgi: " + t.format(new Date(last)) + ")" : "") : "kutilmoqda";
            p.append("• ").append(e.get("name")).append(" — ").append(state).append('\n');
        }
        peers.setText(p.length() == 0 ? "Hali yo'q" : p.toString().trim());
        String sc = c.isJoined() ? "" : c.setupCode();
        setupCard.setVisibility(sc.isEmpty() ? View.GONE : View.VISIBLE);
        if (!sc.isEmpty()) setupInfo.setText("1. Kassa ilovasida \"Orqaga\" > \"Ulanishni o'zgartirish\" ni tanlang va pastdagi manzilni yozing. Kassa ilovasi shu telefonning o'zida bo'lsa: 127.0.0.1:8080\n"
                + "2. Tizim adminini yarating va shu sozlash kodini kiriting:\n\n      " + sc + "\n\n"
                + "Eski ma'lumotlarni olib o'tish uchun: avval kassa ilovasida Sozlamalar > \"Zaxirani faylga saqlash\", keyin admin yaratish oynasida shu faylni tanlang.");
        log.setText(Holder.logText());
        boolean ignoring = true;
        if (Build.VERSION.SDK_INT >= 23) {
            PowerManager pm = (PowerManager) getSystemService(POWER_SERVICE);
            ignoring = pm.isIgnoringBatteryOptimizations(getPackageName());
        }
        batteryBtn.setVisibility(ignoring ? View.GONE : View.VISIBLE);
    }

    /* ---------- kichik yordamchilar ---------- */
    private int dp(int v) { return (int) TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v, getResources().getDisplayMetrics()); }

    private TextView text(String s, int sp, int color) {
        TextView t = new TextView(this);
        t.setText(s);
        t.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp);
        t.setTextColor(color);
        t.setLineSpacing(0, 1.15f);
        return t;
    }

    private void space(int h) { space(root, h); }

    private void space(LinearLayout l, int h) {
        View v = new View(this);
        l.addView(v, new LinearLayout.LayoutParams(1, dp(h)));
    }

    private LinearLayout card() {
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        int p = dp(16);
        l.setPadding(p, p, p, p);
        GradientDrawable g = new GradientDrawable();
        g.setColor(CARD);
        g.setCornerRadius(dp(14));
        l.setBackground(g);
        return l;
    }

    private EditText field(LinearLayout parent, String label, String hint, int type) {
        parent.addView(text(label, 13, MUTED));
        EditText e = new EditText(this);
        e.setHint(hint);
        e.setHintTextColor(Color.parseColor("#5d7a88"));
        e.setTextColor(TEXT);
        e.setSingleLine(true);
        e.setInputType(type);
        e.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
        parent.addView(e);
        space(parent, 8);
        return e;
    }

    private Button button(String s, boolean primary) {
        Button b = new Button(this);
        b.setText(s);
        b.setAllCaps(false);
        b.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        b.setTextColor(primary ? BG : TEXT);
        b.setGravity(Gravity.CENTER);
        GradientDrawable g = new GradientDrawable();
        g.setColor(primary ? ACCENT : Color.TRANSPARENT);
        if (!primary) g.setStroke(dp(1), MUTED);
        g.setCornerRadius(dp(10));
        b.setBackground(g);
        b.setMinHeight(dp(48));
        return b;
    }
}
