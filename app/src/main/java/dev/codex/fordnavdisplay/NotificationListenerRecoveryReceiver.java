package dev.codex.fordnavdisplay;

import android.app.AlarmManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.SystemClock;
import android.service.notification.NotificationListenerService;

/** Restores the notification listener even if Android kills it after an unbind request. */
public final class NotificationListenerRecoveryReceiver extends BroadcastReceiver {
    private static final int REQUEST_CODE = 7321;
    private static final long RETRY_INTERVAL_MS = 15_000;
    private static final String RECOVERY_PENDING = "notification_listener_recovery_pending";

    @Override public void onReceive(Context context, Intent intent) {
        SharedPreferences state = context.getSharedPreferences(NavNotificationListener.PREFS,
                Context.MODE_PRIVATE);
        if (!state.getBoolean(RECOVERY_PENDING, false)) return;
        try {
            NotificationListenerService.requestRebind(
                    new ComponentName(context, NavNotificationListener.class));
            DiagnosticLog.info(context, "notification_listener_rebind_requested",
                    "retrying after navigation refresh security exception");
            schedule(context, RETRY_INTERVAL_MS);
        } catch (RuntimeException error) {
            DiagnosticLog.error(context, "notification_listener_rebind_failed", error);
            if (NavNotificationListener.hasAccess(context)) {
                // A transient failure to request the rebind must not end the
                // recovery loop. onListenerConnected() clears this alarm.
                schedule(context, RETRY_INTERVAL_MS);
            } else {
                state.edit().putBoolean(RECOVERY_PENDING, false).apply();
            }
        }
    }

    static void schedule(Context context, long delayMs) {
        AlarmManager alarms = context.getSystemService(AlarmManager.class);
        if (alarms == null) return;
        PendingIntent pending = pendingIntent(context);
        alarms.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP,
                SystemClock.elapsedRealtime() + Math.max(1_000, delayMs), pending);
    }

    static void cancel(Context context) {
        AlarmManager alarms = context.getSystemService(AlarmManager.class);
        PendingIntent pending = pendingIntent(context);
        if (alarms != null) alarms.cancel(pending);
        pending.cancel();
        context.getSharedPreferences(NavNotificationListener.PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(RECOVERY_PENDING, false).apply();
    }

    static void markPending(Context context) {
        context.getSharedPreferences(NavNotificationListener.PREFS, Context.MODE_PRIVATE)
                .edit().putBoolean(RECOVERY_PENDING, true).apply();
    }

    private static PendingIntent pendingIntent(Context context) {
        Intent intent = new Intent(context, NotificationListenerRecoveryReceiver.class);
        return PendingIntent.getBroadcast(context, REQUEST_CODE, intent,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    }
}
