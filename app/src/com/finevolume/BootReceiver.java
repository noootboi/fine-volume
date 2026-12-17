package com.finevolume;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Starts Fine Volume again after a restart or an update, if it was on. */
public class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        String a = intent.getAction();
        if (!Intent.ACTION_BOOT_COMPLETED.equals(a) && !Intent.ACTION_MY_PACKAGE_REPLACED.equals(a)) return;
        if (Prefs.enabled(context)) VolumeService.start(context);
    }
}
