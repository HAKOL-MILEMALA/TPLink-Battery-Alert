package il.hakolmilemala.m7200caralert;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.os.Build;

/**
 * Receives boot / fast-boot broadcasts, opens the app screen (see
 * {@link AutoLaunchController}) and restarts the monitoring service when it is
 * enabled.
 */
public final class BootReceiver extends BroadcastReceiver {
    @Override
    public void onReceive(Context context, Intent intent) {
        if (intent == null) return;

        String action = intent.getAction();
        boolean normalBoot = Intent.ACTION_BOOT_COMPLETED.equals(action);
        boolean fastBoot = AutoLaunchController.ACTION_QUICKBOOT_POWERON.equals(action)
                || AutoLaunchController.ACTION_HTC_QUICKBOOT_POWERON.equals(action);
        boolean packageReplaced = Intent.ACTION_MY_PACKAGE_REPLACED.equals(action);

        if (!normalBoot && !fastBoot && !packageReplaced) return;

        UpdateCheckScheduler.schedule(context);

        // Keep the process alive while the delayed launch runs (max ~8s).
        PendingResult pendingResult = goAsync();
        try {
            // After an in-place update we only restart monitoring; opening the
            // screen then would interrupt whatever the user is doing.
            AutoLaunchController.scheduleBootLaunch(
                    context, action, normalBoot || fastBoot, pendingResult);
        } catch (RuntimeException error) {
            pendingResult.finish();
        }

        boolean enabled = context.getSharedPreferences("monitor_state", Context.MODE_PRIVATE)
                .getBoolean("monitor_enabled", false);
        if (!enabled) return;

        // QUICKBOOT_POWERON is not an allowed foreground-service start reason on
        // Android 12+ unless the app holds SYSTEM_ALERT_WINDOW. The activity
        // launch above starts the service when it opens.
        boolean canStartService = Build.VERSION.SDK_INT < Build.VERSION_CODES.S
                || normalBoot
                || packageReplaced
                || AutoLaunchController.canDrawOverlays(context);
        if (!canStartService) return;

        Intent service = new Intent(context, M7200MonitorService.class);
        service.setAction(M7200MonitorService.ACTION_RELOAD);

        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(service);
            } else {
                context.startService(service);
            }
        } catch (RuntimeException error) {
            SharedPreferences monitorState =
                    context.getSharedPreferences("monitor_state", Context.MODE_PRIVATE);
            monitorState.edit()
                    .putBoolean("connection_ok", false)
                    .putBoolean("connection_checking", false)
                    .putString("connection_status",
                            "Android לא אפשר להפעיל מחדש את הניטור. פתח את האפליקציה כדי לחדש אותו.")
                    .putLong("connection_checked_time", System.currentTimeMillis())
                    .apply();
        }
    }
}
