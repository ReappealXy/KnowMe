package com.rexy.knowme.watchtest;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;

/** Receives AlarmManager wakeups for bounded periodic heart-rate & battery testing. */
public final class CycleReceiver extends BroadcastReceiver {
    @Override public void onReceive(Context context, Intent intent) {
        int round = intent != null ? intent.getIntExtra(CycleProbe.EXTRA_ROUND, 1) : 1;
        long scheduled = intent != null ? intent.getLongExtra(CycleProbe.EXTRA_SCHEDULED, 0L) : 0L;
        CycleProbe.onAlarmFired(context, round, scheduled);
    }
}
