package il.hakolmilemala.m7200caralert;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.provider.Settings;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

/**
 * Opens the app screen when the head unit powers on or wakes from sleep.
 *
 * Android 10 (API 29) blocks starting activities from the background unless the
 * app is exempt. The reliable exemption for a sideloaded app is the
 * SYSTEM_ALERT_WINDOW ("display over other apps") permission. Without it we
 * still try a direct start (it works on older units and on some OEM builds) and
 * fall back to a full-screen-intent notification, which the user can tap.
 */
public final class AutoLaunchController {

    public static final String PREFERENCES_NAME = "auto_launch_state";
    public static final String EXTRA_OPENED_FROM_BOOT = "opened_from_boot";
    public static final String EXTRA_OPENED_FROM_WAKE = "opened_from_wake";

    public static final String ACTION_QUICKBOOT_POWERON = "android.intent.action.QUICKBOOT_POWERON";
    public static final String ACTION_HTC_QUICKBOOT_POWERON = "com.htc.intent.action.QUICKBOOT_POWERON";

    private static final String KEY_LAUNCH_ON_BOOT = "launch_on_boot";
    private static final String KEY_LAUNCH_ON_WAKE = "launch_on_wake";
    private static final String KEY_BOOT_DELAY_SECONDS = "boot_launch_delay_seconds";

    private static final String KEY_BOOT_EVENT_COUNT = "boot_event_count";
    private static final String KEY_LAST_BOOT_TIME = "last_boot_time";
    private static final String KEY_LAST_BOOT_ACTION = "last_boot_action";
    private static final String KEY_LAST_LAUNCH_TIME = "last_launch_time";
    private static final String KEY_LAST_LAUNCH_REASON = "last_launch_reason";
    private static final String KEY_LAST_LAUNCH_RESULT = "last_launch_result";
    private static final String KEY_LAST_CONFIRMED_TIME = "last_confirmed_time";

    private static final String CHANNEL_BOOT = "m7200_boot_launch";
    private static final int NOTIFICATION_BOOT_ID = 7102;
    private static final long DEFAULT_BOOT_DELAY_SECONDS = 3L;
    private static final long MAX_BOOT_DELAY_SECONDS = 8L;
    private static final long MIN_SLEEP_BEFORE_WAKE_LAUNCH_MS = 60_000L;
    private static final long LAUNCH_ATTEMPT_COOLDOWN_MS = 8_000L;

    private static long lastLaunchAttemptAt;

    private AutoLaunchController() {}

    // ---------------------------------------------------------------------
    // Settings
    // ---------------------------------------------------------------------

    public static boolean isLaunchOnBootEnabled(Context context) {
        return preferences(context).getBoolean(KEY_LAUNCH_ON_BOOT, true);
    }

    public static void setLaunchOnBootEnabled(Context context, boolean enabled) {
        preferences(context).edit().putBoolean(KEY_LAUNCH_ON_BOOT, enabled).apply();
    }

    public static boolean isLaunchOnWakeEnabled(Context context) {
        return preferences(context).getBoolean(KEY_LAUNCH_ON_WAKE, true);
    }

    public static void setLaunchOnWakeEnabled(Context context, boolean enabled) {
        preferences(context).edit().putBoolean(KEY_LAUNCH_ON_WAKE, enabled).apply();
    }

    public static long getBootDelaySeconds(Context context) {
        long delay = preferences(context).getLong(KEY_BOOT_DELAY_SECONDS, DEFAULT_BOOT_DELAY_SECONDS);
        if (delay < 0L) return 0L;
        return Math.min(delay, MAX_BOOT_DELAY_SECONDS);
    }

    // ---------------------------------------------------------------------
    // Boot
    // ---------------------------------------------------------------------

    /**
     * Records the boot event and opens the app after a short delay, so the
     * system and the head unit finish waking up first.
     *
     * @param pendingResult result of {@link BroadcastReceiver#goAsync()}, finished
     *                      after the delayed launch so the process stays alive.
     */
    public static void scheduleBootLaunch(Context context, String action,
                                          boolean openScreen,
                                          BroadcastReceiver.PendingResult pendingResult) {
        recordBootEvent(context, action);

        if (!openScreen) {
            if (pendingResult != null) pendingResult.finish();
            return;
        }

        if (!isLaunchOnBootEnabled(context)) {
            recordLaunch(context, "boot", "disabled");
            if (pendingResult != null) pendingResult.finish();
            return;
        }

        long delayMs = getBootDelaySeconds(context) * 1000L;
        boolean scheduled = false;
        try {
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                try {
                    launchActivity(context, "boot");
                } finally {
                    if (pendingResult != null) pendingResult.finish();
                }
            }, delayMs);
            scheduled = true;
        } finally {
            if (!scheduled && pendingResult != null) pendingResult.finish();
        }
    }

    // ---------------------------------------------------------------------
    // Wake from sleep
    // ---------------------------------------------------------------------

    /**
     * Opens the app after the screen was off long enough to be a real sleep,
     * not a quick screen toggle.
     */
    public static void handleWake(Context context, long screenOffAtElapsed) {
        if (!isLaunchOnWakeEnabled(context)) return;
        if (MainActivity.isVisible) return;
        if (screenOffAtElapsed <= 0L) return;

        long asleepFor = SystemClock.elapsedRealtime() - screenOffAtElapsed;
        if (asleepFor < MIN_SLEEP_BEFORE_WAKE_LAUNCH_MS) return;

        launchActivity(context, "wake");
    }

    // ---------------------------------------------------------------------
    // Launch
    // ---------------------------------------------------------------------

    public static void launchActivity(Context context, String reason) {
        long now = System.currentTimeMillis();
        if (now - lastLaunchAttemptAt < LAUNCH_ATTEMPT_COOLDOWN_MS) return;
        lastLaunchAttemptAt = now;

        if (MainActivity.isVisible) {
            recordLaunch(context, reason, "already_visible");
            return;
        }

        Intent intent = new Intent(context, MainActivity.class);
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
                | Intent.FLAG_ACTIVITY_CLEAR_TOP
                | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        if ("boot".equals(reason)) {
            intent.putExtra(EXTRA_OPENED_FROM_BOOT, true);
        } else if ("wake".equals(reason)) {
            intent.putExtra(EXTRA_OPENED_FROM_WAKE, true);
        }

        boolean overlayGranted = canDrawOverlays(context);
        boolean started;
        try {
            context.startActivity(intent);
            started = true;
        } catch (RuntimeException error) {
            started = false;
        }

        if (overlayGranted && started) {
            recordLaunch(context, reason, "opened_overlay");
            return;
        }

        // Without the overlay exemption Android 10+ may silently drop the launch,
        // so a tappable notification is posted as backup. On Android 9 and older
        // the direct start works, and a notification would only flash briefly.
        boolean needsFallback = !started
                || (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && !overlayGranted);
        if (needsFallback) {
            postOpenNotification(context, reason);
        }
        recordLaunch(context, reason, started ? "attempted" : "notification");
    }

    public static void confirmActivityShown(Context context, String source) {
        long now = System.currentTimeMillis();
        clearOpenNotification(context);
        preferences(context).edit()
                .putLong(KEY_LAST_CONFIRMED_TIME, now)
                .putString("last_confirmed_source", source)
                .apply();
    }

    public static void clearOpenNotification(Context context) {
        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) manager.cancel(NOTIFICATION_BOOT_ID);
    }

    // ---------------------------------------------------------------------
    // Notifications
    // ---------------------------------------------------------------------

    private static void postOpenNotification(Context context, String reason) {
        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) return;

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            NotificationChannel channel = new NotificationChannel(
                    CHANNEL_BOOT,
                    "פתיחה אוטומטית עם הדלקת המכשיר",
                    NotificationManager.IMPORTANCE_HIGH
            );
            channel.setDescription("מאפשר לפתוח את האפליקציה מיד כשהמולטימדיה נדלקת");
            channel.setSound(null, null);
            channel.enableVibration(false);
            channel.setShowBadge(false);
            manager.createNotificationChannel(channel);
        }

        Intent open = new Intent(context, MainActivity.class);
        open.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_CLEAR_TOP);
        open.putExtra(EXTRA_OPENED_FROM_BOOT, "boot".equals(reason));
        open.putExtra(EXTRA_OPENED_FROM_WAKE, "wake".equals(reason));

        PendingIntent pending = PendingIntent.getActivity(
                context,
                3,
                open,
                PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE
        );

        Notification.Builder builder = Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                ? new Notification.Builder(context, CHANNEL_BOOT)
                : new Notification.Builder(context);

        builder.setSmallIcon(android.R.drawable.stat_sys_warning)
                .setContentTitle("ניטור הסוללה מוכן")
                .setContentText("הקש כדי לפתוח את האפליקציה")
                .setContentIntent(pending)
                .setAutoCancel(true)
                .setOnlyAlertOnce(true)
                .setCategory(Notification.CATEGORY_ALARM)
                .setPriority(Notification.PRIORITY_MAX)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setFullScreenIntent(pending, true);

        manager.notify(NOTIFICATION_BOOT_ID, builder.build());
    }

    // ---------------------------------------------------------------------
    // Permissions and settings screens
    // ---------------------------------------------------------------------

    public static boolean canDrawOverlays(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        return Settings.canDrawOverlays(context);
    }

    public static boolean canUseFullScreenIntent(Context context) {
        if (Build.VERSION.SDK_INT < 34) return true;
        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        return manager != null && manager.canUseFullScreenIntent();
    }

    public static boolean isIgnoringBatteryOptimizations(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return true;
        android.os.PowerManager power =
                (android.os.PowerManager) context.getSystemService(Context.POWER_SERVICE);
        return power != null && power.isIgnoringBatteryOptimizations(context.getPackageName());
    }

    public static void openOverlayPermissionSettings(Context context) {
        try {
            Intent intent = new Intent(
                    Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    Uri.parse("package:" + context.getPackageName())
            );
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (RuntimeException error) {
            Intent fallback = new Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION);
            fallback.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(fallback);
        }
    }

    public static void openFullScreenIntentSettings(Context context) {
        if (Build.VERSION.SDK_INT < 34) return;
        try {
            Intent intent = new Intent(
                    Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                    Uri.parse("package:" + context.getPackageName())
            );
            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
        } catch (RuntimeException ignored) {
        }
    }

    // ---------------------------------------------------------------------
    // Diagnostics
    // ---------------------------------------------------------------------

    private static void recordBootEvent(Context context, String action) {
        SharedPreferences prefs = preferences(context);
        prefs.edit()
                .putInt(KEY_BOOT_EVENT_COUNT, prefs.getInt(KEY_BOOT_EVENT_COUNT, 0) + 1)
                .putLong(KEY_LAST_BOOT_TIME, System.currentTimeMillis())
                .putString(KEY_LAST_BOOT_ACTION, action)
                .apply();
    }

    private static void recordLaunch(Context context, String reason, String result) {
        preferences(context).edit()
                .putLong(KEY_LAST_LAUNCH_TIME, System.currentTimeMillis())
                .putString(KEY_LAST_LAUNCH_REASON, reason)
                .putString(KEY_LAST_LAUNCH_RESULT, result)
                .apply();
    }

    public static String describeStatus(Context context) {
        SharedPreferences prefs = preferences(context);
        long bootTime = prefs.getLong(KEY_LAST_BOOT_TIME, 0L);
        long launchTime = prefs.getLong(KEY_LAST_LAUNCH_TIME, 0L);
        long confirmedTime = prefs.getLong(KEY_LAST_CONFIRMED_TIME, 0L);
        String result = prefs.getString(KEY_LAST_LAUNCH_RESULT, "");

        StringBuilder text = new StringBuilder();
        if (bootTime == 0L) {
            text.append("מאז ההתקנה לא נרשם אתחול של המכשיר.\n");
        } else {
            text.append("אתחול אחרון: ")
                    .append(formatTime(bootTime))
                    .append(" • ")
                    .append(actionLabel(prefs.getString(KEY_LAST_BOOT_ACTION, "")))
                    .append("\n");
        }

        if (launchTime > 0L) {
            text.append("ניסיון פתיחה: ")
                    .append(formatTime(launchTime))
                    .append(" • ")
                    .append(resultLabel(result))
                    .append("\n");
        }

        if (confirmedTime > 0L) {
            text.append("האפליקציה אושרה כפתוחה: ")
                    .append(formatTime(confirmedTime));
        } else if (launchTime > 0L) {
            text.append("לא נרשמה פתיחה בפועל מאז האתחול.");
        }

        return text.toString().trim();
    }

    public static String describeDiagnostics(Context context) {
        StringBuilder text = new StringBuilder();
        text.append("פתיחה בהדלקה: ")
                .append(isLaunchOnBootEnabled(context) ? "פעילה" : "כבויה")
                .append("\n");
        text.append("פתיחה ביציאה ממצב שינה: ")
                .append(isLaunchOnWakeEnabled(context) ? "פעילה" : "כבויה")
                .append("\n\n");
        text.append(describeStatus(context)).append("\n\n");
        text.append("הרשאת הצגה מעל אפליקציות: ")
                .append(canDrawOverlays(context)
                        ? "מאושרת"
                        : "חסרה — בלעדיה אנדרואיד 10+ חוסם פתיחה מרקע")
                .append("\n");
        text.append("התראת מסך מלא: ")
                .append(canUseFullScreenIntent(context) ? "זמינה" : "לא מאושרת בהגדרות")
                .append("\n");
        if (Build.VERSION.SDK_INT >= 33) {
            text.append("הרשאת התראות: ")
                    .append(context.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS)
                            == android.content.pm.PackageManager.PERMISSION_GRANTED
                            ? "מאושרת"
                            : "חסרה — התראת הגיבוי לא תוצג")
                    .append("\n");
        }
        text.append("אופטימיזציית סוללה: ")
                .append(isIgnoringBatteryOptimizations(context) ? "ללא הגבלה" : "פעילה (מומלץ לבטל)")
                .append("\n\n");
        text.append(SleepKillWhitelist.describeStatus(context)).append("\n\n");
        text.append("אם הפתיחה עדיין לא עובדת: אשר Autostart/Startup בהגדרות היצרן, "
                + "ופתח את האפליקציה פעם אחת אחרי כל התקנה.");
        return text.toString();
    }

    private static String actionLabel(String action) {
        if (Intent.ACTION_BOOT_COMPLETED.equals(action)) return "BOOT_COMPLETED";
        if (ACTION_QUICKBOOT_POWERON.equals(action) || ACTION_HTC_QUICKBOOT_POWERON.equals(action)) {
            return "QUICKBOOT (הדלקה מהירה)";
        }
        if (Intent.ACTION_MY_PACKAGE_REPLACED.equals(action)) return "עדכון אפליקציה";
        return action == null || action.isEmpty() ? "לא ידוע" : action;
    }

    private static String resultLabel(String result) {
        if ("opened_overlay".equals(result)) return "נפתחה אוטומטית";
        if ("attempted".equals(result)) return "נשלח ניסיון פתיחה";
        if ("notification".equals(result)) return "נשלחה התראה לפתיחה";
        if ("disabled".equals(result)) return "הפתיחה האוטומטית כבויה";
        if ("already_visible".equals(result)) return "האפליקציה כבר הייתה פתוחה";
        return "לא ידוע";
    }

    private static String formatTime(long timestamp) {
        return new SimpleDateFormat("dd/MM HH:mm:ss", Locale.getDefault())
                .format(new Date(timestamp));
    }

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(PREFERENCES_NAME, Context.MODE_PRIVATE);
    }
}
