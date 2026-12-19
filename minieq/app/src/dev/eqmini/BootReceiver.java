package dev.eqmini;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.util.Log;

public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context c, Intent i) {
        if (!Intent.ACTION_BOOT_COMPLETED.equals(i.getAction())) return;
        if (c.getSharedPreferences("eq", Context.MODE_PRIVATE).getBoolean("enabled", false)) {
            try {
                c.startForegroundService(new Intent(c, EqService.class));
            } catch (Exception e) {
                Log.w(EqService.TAG, "boot start failed", e);
            }
        }
    }
}