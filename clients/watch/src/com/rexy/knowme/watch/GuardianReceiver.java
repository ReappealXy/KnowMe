package com.rexy.knowme.watch;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Receives periodic AlarmManager wakeups for GuardianService short sampling windows. */
public final class GuardianReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        GuardianService.onPeriodicAlarm(context);
    }
}
