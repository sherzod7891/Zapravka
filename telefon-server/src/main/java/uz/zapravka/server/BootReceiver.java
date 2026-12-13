package uz.zapravka.server;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Telefon qayta yoqilganda yoki ilova yangilanganda serverni yana ishga tushiradi. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context ctx, Intent intent) {
        String a = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) return;
        if (!Holder.wanted(ctx)) return;
        try { ServerService.start(ctx); } catch (Exception e) { Holder.log("Avtomatik ishga tushmadi: " + e.getMessage()); }
    }
}
