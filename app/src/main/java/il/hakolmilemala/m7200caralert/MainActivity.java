package il.hakolmilemala.m7200caralert;

import android.Manifest;
import android.app.Activity;
import android.app.AlertDialog;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Build;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.provider.Settings;
import android.text.InputType;
import android.view.View;
import android.widget.Button;
import android.widget.EditText;
import android.widget.Switch;
import android.widget.TextView;
import android.widget.Toast;

import androidx.core.content.FileProvider;

import java.io.File;


import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.Locale;

public final class MainActivity extends Activity {
    private static final String GITHUB_URL =
            "https://github.com/HAKOL-MILEMALA/TPLink-Battery-Alert";
    private static final int REQUEST_POST_NOTIFICATIONS = 4702;
    private static final int REQUEST_PICK_TCFG_FOLDER = 4704;
    private static final String UPDATE_PREFS = "app_updates";
    private static final String KEY_PENDING_INSTALL = "pending_install_path";

    /** Used by {@link AutoLaunchController} to avoid re-opening a visible app. */
    public static volatile boolean isVisible;

    private EditText passwordInput;
    private TextView batteryPercentText;
    private TextView batteryUpdatedText;
    private TextView statusText;
    private TextView appVersionText;
    private TextView updateStatusText;
    private Button checkUpdatesButton;
    private Button downloadUpdateButton;
    private TextView autoLaunchStatusText;
    private Switch launchOnBootSwitch;
    private Switch launchOnWakeSwitch;
    private TextView overlayPermissionText;
    private Button overlayPermissionButton;
    private TextView sleepKillStatusText;
    private Button sleepKillButton;

    private boolean pendingMonitoringStartAfterPermission;
    private boolean updateCheckInProgress;
    private boolean updateDownloadInProgress;
    private boolean syncingAutoLaunchSwitches;
    private UpdateChecker.UpdateInfo availableUpdate;

    private final Handler handler = new Handler(Looper.getMainLooper());
    private final Runnable refreshStatus = new Runnable() {
        @Override
        public void run() {
            updateStatus();
            handler.postDelayed(this, 1200L);
        }
    };

    @Override
    protected void onCreate(Bundle savedInstanceState) {
        super.onCreate(savedInstanceState);
        setContentView(R.layout.activity_main);

        passwordInput = findViewById(R.id.passwordInput);
        batteryPercentText = findViewById(R.id.batteryPercentText);
        batteryUpdatedText = findViewById(R.id.batteryUpdatedText);
        statusText = findViewById(R.id.statusText);
        appVersionText = findViewById(R.id.appVersionText);
        updateStatusText = findViewById(R.id.updateStatusText);
        checkUpdatesButton = findViewById(R.id.checkUpdatesButton);
        downloadUpdateButton = findViewById(R.id.downloadUpdateButton);
        autoLaunchStatusText = findViewById(R.id.autoLaunchStatusText);
        launchOnBootSwitch = findViewById(R.id.launchOnBootSwitch);
        launchOnWakeSwitch = findViewById(R.id.launchOnWakeSwitch);
        overlayPermissionText = findViewById(R.id.overlayPermissionText);
        overlayPermissionButton = findViewById(R.id.overlayPermissionButton);
        sleepKillStatusText = findViewById(R.id.sleepKillStatusText);
        sleepKillButton = findViewById(R.id.sleepKillButton);

        Button startButton = findViewById(R.id.startButton);
        Button stopButton = findViewById(R.id.stopButton);
        Button githubButton = findViewById(R.id.githubButton);
        Button howToButton = findViewById(R.id.howToButton);
        Button backgroundSettingsButton = findViewById(R.id.backgroundSettingsButton);
        Button bootDiagnosticsButton = findViewById(R.id.bootDiagnosticsButton);

        passwordInput.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        appVersionText.setText("גרסה מותקנת: " + BuildConfig.VERSION_NAME);

        startButton.setOnClickListener(v -> startMonitoring());
        stopButton.setOnClickListener(v -> stopMonitoring());
        githubButton.setOnClickListener(v -> openGithub());
        howToButton.setOnClickListener(v -> showSetupGuide());
        backgroundSettingsButton.setOnClickListener(v -> openBackgroundPermissionSettings());
        checkUpdatesButton.setOnClickListener(v -> checkForUpdates(true));
        downloadUpdateButton.setOnClickListener(v -> downloadAndInstallUpdate());
        overlayPermissionButton.setOnClickListener(v -> openOverlayPermissionSettings());
        bootDiagnosticsButton.setOnClickListener(v -> showBootDiagnostics());
        sleepKillButton.setOnClickListener(v -> onSleepKillButtonClicked());

        launchOnBootSwitch.setOnCheckedChangeListener((button, checked) -> {
            if (syncingAutoLaunchSwitches) return;
            AutoLaunchController.setLaunchOnBootEnabled(this, checked);
            refreshAutoLaunchUi();
            Toast.makeText(this, checked
                    ? "האפליקציה תנסה להיפתח כשהמכשיר נדלק."
                    : "הפתיחה האוטומטית בהדלקה כבויה.", Toast.LENGTH_SHORT).show();
        });
        launchOnWakeSwitch.setOnCheckedChangeListener((button, checked) -> {
            if (syncingAutoLaunchSwitches) return;
            AutoLaunchController.setLaunchOnWakeEnabled(this, checked);
            refreshAutoLaunchUi();
            Toast.makeText(this, checked
                    ? "האפליקציה תנסה להיפתח אחרי שינה ממושכת, כשהניטור פעיל."
                    : "הפתיחה האוטומטית ביציאה משינה כבויה.", Toast.LENGTH_SHORT).show();
        });

        if (SecurePasswordStore.hasPassword(this)) {
            passwordInput.setHint("הסיסמה כבר שמורה. אפשר להשאיר ריק.");
        }

        downloadUpdateButton.setVisibility(View.GONE);
        updateStatusText.setText("אפשר לבדוק עדכונים בכל רגע. בנוסף מתבצעת בדיקה אוטומטית ברקע אחת לשבוע.");
        refreshAutoLaunchUi();
        handleAutoLaunchIntent(getIntent());
        AutoLaunchController.clearOpenNotification(this);
        updateStatus();
        UpdateCheckScheduler.schedule(this);

        if (getIntent() != null && getIntent().getBooleanExtra("check_updates_now", false)) {
            checkForUpdates(true);
        } else {
            maybeCheckUpdatesAutomatically();
        }

        if (!getSharedPreferences("onboarding", MODE_PRIVATE)
                .getBoolean("setup_guide_seen", false)) {
            handler.postDelayed(() -> {
                if (!isFinishing()) showSetupGuide();
            }, 450L);
        }
    }

    @Override
    protected void onResume() {
        super.onResume();
        isVisible = true;
        resumePendingInstallIfAllowed();
        handler.removeCallbacks(refreshStatus);
        handler.post(refreshStatus);
        refreshAutoLaunchUi();

        SharedPreferences monitorState = getSharedPreferences("monitor_state", MODE_PRIVATE);
        if (monitorState.getBoolean("monitor_enabled", false)) {
            monitorState.edit()
                    .putBoolean("connection_checking", true)
                    .putString("connection_status", "בודק חיבור לנתב…")
                    .apply();
            startMonitorService(M7200MonitorService.ACTION_CHECK_NOW);
        }
    }

    @Override
    protected void onPause() {
        isVisible = false;
        handler.removeCallbacks(refreshStatus);
        super.onPause();
    }

    @Override
    protected void onNewIntent(Intent intent) {
        super.onNewIntent(intent);
        setIntent(intent);
        handleAutoLaunchIntent(intent);
    }

    @Override
    protected void onDestroy() {
        handler.removeCallbacks(refreshStatus);
        super.onDestroy();
    }

    @Override
    protected void onActivityResult(int requestCode, int resultCode, Intent data) {
        super.onActivityResult(requestCode, resultCode, data);
        if (requestCode != REQUEST_PICK_TCFG_FOLDER) return;
        if (resultCode != RESULT_OK || data == null || data.getData() == null) {
            Toast.makeText(this, "לא נבחרה תיקייה. לא שונה שום דבר.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        String problem = SleepKillWhitelist.acceptPickedFolder(this, data.getData());
        if (problem != null) {
            new AlertDialog.Builder(this)
                    .setTitle("התיקייה לא התקבלה")
                    .setMessage(problem)
                    .setPositiveButton("הבנתי", null)
                    .show();
            refreshSleepKillUi();
            return;
        }
        confirmSleepKillRegistration();
    }

    @Override
    public void onRequestPermissionsResult(int requestCode, String[] permissions, int[] grantResults) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults);
        if (requestCode != REQUEST_POST_NOTIFICATIONS) return;

        boolean granted = grantResults.length > 0 &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED;
        boolean shouldStart = pendingMonitoringStartAfterPermission;
        pendingMonitoringStartAfterPermission = false;

        if (granted && shouldStart) {
            startMonitoring();
            return;
        }

        if (!granted) {
            new AlertDialog.Builder(this)
                    .setTitle("נדרשת הרשאת התראות")
                    .setMessage("כדי לקבל התראת סוללה בזמן, צריך לאפשר לאפליקציה להציג התראות.")
                    .setPositiveButton("פתיחת הגדרות", (dialog, which) -> openNotificationSettings())
                    .setNegativeButton("לא עכשיו", null)
                    .show();
        }
    }

    private void startMonitoring() {
        if (Build.VERSION.SDK_INT >= 33 &&
                checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            pendingMonitoringStartAfterPermission = true;
            requestPermissions(
                    new String[]{Manifest.permission.POST_NOTIFICATIONS},
                    REQUEST_POST_NOTIFICATIONS
            );
            return;
        }

        String typedPassword = passwordInput.getText().toString();
        try {
            if (!typedPassword.isEmpty()) {
                SecurePasswordStore.save(this, typedPassword);
                passwordInput.setText("");
                passwordInput.setHint("הסיסמה שמורה. ניתן לעדכן אותה כאן.");
            } else if (!SecurePasswordStore.hasPassword(this)) {
                Toast.makeText(this, "צריך להזין את סיסמת הניהול של הנתב.", Toast.LENGTH_LONG).show();
                passwordInput.requestFocus();
                return;
            }
        } catch (Exception error) {
            Toast.makeText(this, "לא הצלחתי לשמור את הסיסמה בצורה מאובטחת.", Toast.LENGTH_LONG).show();
            return;
        }

        getSharedPreferences("monitor_state", MODE_PRIVATE).edit()
                .putBoolean("monitor_enabled", true)
                .putBoolean("initial_check_pending", true)
                .putBoolean("initial_check_completed", false)
                .putBoolean("connection_ok", false)
                .putBoolean("connection_checking", true)
                .putString("connection_status", "בודק חיבור לנתב…")
                .apply();

        startMonitorService(M7200MonitorService.ACTION_RELOAD);
        Toast.makeText(this, "בודק את החיבור לנתב…", Toast.LENGTH_SHORT).show();
        updateStatus();
    }

    private void stopMonitoring() {
        getSharedPreferences("monitor_state", MODE_PRIVATE).edit()
                .putBoolean("monitor_enabled", false)
                .putBoolean("initial_check_pending", false)
                .putBoolean("connection_checking", false)
                .putString("connection_status", "הניטור הופסק.")
                .apply();

        Intent service = new Intent(this, M7200MonitorService.class);
        service.setAction(M7200MonitorService.ACTION_STOP);
        try {
            startService(service);
        } catch (Exception ignored) {
            stopService(new Intent(this, M7200MonitorService.class));
        }

        Toast.makeText(this, "הניטור הופסק.", Toast.LENGTH_SHORT).show();
        updateStatus();
    }

    private void startMonitorService(String action) {
        Intent service = new Intent(this, M7200MonitorService.class);
        service.setAction(action);
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                startForegroundService(service);
            } else {
                startService(service);
            }
        } catch (Exception error) {
            String message = "Android לא אפשר להפעיל את הניטור ברקע. פתח את האפליקציה ונסה שוב.";
            getSharedPreferences("monitor_state", MODE_PRIVATE).edit()
                    .putBoolean("connection_ok", false)
                    .putBoolean("connection_checking", false)
                    .putString("connection_status", message)
                    .putLong("connection_checked_time", System.currentTimeMillis())
                    .apply();
            Toast.makeText(this, message, Toast.LENGTH_LONG).show();
        }
    }

    private void updateStatus() {
        SharedPreferences state = getSharedPreferences("monitor_state", MODE_PRIVATE);
        boolean enabled = state.getBoolean("monitor_enabled", false);
        int lastPercent = state.getInt("last_battery_percent", -1);
        long lastRead = state.getLong("last_battery_time", 0L);
        boolean charging = state.getBoolean("last_battery_charging", false);

        boolean checking = state.getBoolean("connection_checking", false);
        if (lastPercent >= 0 && lastPercent <= 100 && lastRead > 0L) {
            batteryPercentText.setText(lastPercent + "%");
            batteryPercentText.setTextColor(lastPercent <= 10
                    ? 0xFFC0392B : 0xFF176B45);
            String freshness = checking
                    ? "בודק עדכון… • הקריאה הקודמת: " + formatReadTime(lastRead)
                    : state.getBoolean("connection_ok", false)
                        ? formatBatteryTimestamp(lastRead)
                        : formatReadTime(lastRead);
            batteryUpdatedText.setText(freshness +
                    (charging ? " • בטעינה" : " • לא בטעינה"));
        } else {
            batteryPercentText.setText("--");
            batteryPercentText.setTextColor(0xFF18324A);
            batteryUpdatedText.setText(checking
                    ? "בודק את קריאת הסוללה הראשונה…"
                    : "עדיין לא התקבלה קריאת סוללה.");
        }

        String connection = state.getString("connection_status", "עדיין לא בוצעה בדיקת חיבור.");
        boolean connectionChecked = state.getLong("connection_checked_time", 0L) > 0L;
        boolean connectionOk = state.getBoolean("connection_ok", false);

        String prefix = enabled ? "הניטור פעיל" : "הניטור כבוי";
        statusText.setText(prefix + "\n" + connection);
        statusText.setTextColor(checking ? 0xFF526579
                : !connectionChecked ? 0xFF526579
                : connectionOk ? 0xFF176B45 : 0xFFC0392B);

        if (state.getBoolean("initial_check_pending", false) &&
                state.getBoolean("initial_check_completed", false)) {
            boolean success = state.getBoolean("initial_check_success", false);
            String result = state.getString("connection_status", "");
            state.edit().putBoolean("initial_check_pending", false).apply();

            if (success) {
                int percent = state.getInt("last_battery_percent", -1);
                Toast.makeText(this, percent >= 0
                        ? "החיבור הצליח. הסוללה: " + percent + "%."
                        : "החיבור לנתב הצליח.", Toast.LENGTH_LONG).show();
            } else {
                Toast.makeText(this, "החיבור נכשל: " + result, Toast.LENGTH_LONG).show();
            }

            if (enabled) {
                boolean askedForAutoLaunch = maybeAskForAutoLaunchPermission();
                if (!askedForAutoLaunch) maybeAskForBackgroundPermission();
            }
        }
    }

    private String formatBatteryTimestamp(long timestamp) {
        long age = Math.max(0L, System.currentTimeMillis() - timestamp);
        if (age < 90_000L) return "עודכן עכשיו";
        return formatReadTime(timestamp);
    }

    private String formatReadTime(long timestamp) {
        String formatted = new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())
                .format(new Date(timestamp));
        return "עודכן לאחרונה: " + formatted;
    }

    private void maybeAskForBackgroundPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return;

        SharedPreferences setup = getSharedPreferences("app_setup", MODE_PRIVATE);
        if (setup.getBoolean("background_permission_prompted", false)) return;

        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (power != null && power.isIgnoringBatteryOptimizations(getPackageName())) {
            setup.edit().putBoolean("background_permission_prompted", true).apply();
            return;
        }

        setup.edit().putBoolean("background_permission_prompted", true).apply();
        new AlertDialog.Builder(this)
                .setTitle("לאפשר ניטור גם כשהמסך כבוי?")
                .setMessage("כדי שהניטור ימשיך לעבוד בזמן שהמולטימדיה ישנה, מומלץ לאפשר לאפליקציה לפעול ללא אופטימיזציית סוללה. בחלק מהמולטימדיות צריך לאשר בנוסף Autostart בהגדרות היצרן.")
                .setPositiveButton("אפשר פעילות ברקע", (dialog, which) -> openBackgroundPermissionSettings())
                .setNegativeButton("אחר כך", null)
                .show();
    }

    private void openBackgroundPermissionSettings() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) {
            Toast.makeText(this, "ההגדרה הזו אינה זמינה בגרסת Android הנוכחית.", Toast.LENGTH_SHORT).show();
            return;
        }

        PowerManager power = (PowerManager) getSystemService(POWER_SERVICE);
        if (power != null && power.isIgnoringBatteryOptimizations(getPackageName())) {
            Toast.makeText(this, "הפעילות ברקע כבר אינה מוגבלת.", Toast.LENGTH_SHORT).show();
            return;
        }

        try {
            Intent request = new Intent(
                    Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    Uri.parse("package:" + getPackageName())
            );
            startActivity(request);
        } catch (Exception requestError) {
            try {
                startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
            } catch (Exception settingsError) {
                try {
                    Intent details = new Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                            Uri.parse("package:" + getPackageName()));
                    startActivity(details);
                } catch (Exception ignored) {
                    Toast.makeText(this, "לא הצלחתי לפתוח את הגדרות הפעילות ברקע.", Toast.LENGTH_LONG).show();
                }
            }
        }
    }

    private void openNotificationSettings() {
        try {
            Intent settings = new Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS);
            settings.putExtra(Settings.EXTRA_APP_PACKAGE, getPackageName());
            startActivity(settings);
        } catch (Exception error) {
            Toast.makeText(this, "לא הצלחתי לפתוח את הגדרות ההתראות.", Toast.LENGTH_LONG).show();
        }
    }

    private void openGithub() {
        try {
            startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(GITHUB_URL)));
        } catch (Exception error) {
            Toast.makeText(this, "לא הצלחתי לפתוח את GitHub.", Toast.LENGTH_SHORT).show();
        }
    }

    private void handleAutoLaunchIntent(Intent intent) {
        if (intent == null) return;
        if (intent.getBooleanExtra(AutoLaunchController.EXTRA_OPENED_FROM_BOOT, false)) {
            AutoLaunchController.confirmActivityShown(this, "boot");
            intent.removeExtra(AutoLaunchController.EXTRA_OPENED_FROM_BOOT);
        } else if (intent.getBooleanExtra(AutoLaunchController.EXTRA_OPENED_FROM_WAKE, false)) {
            AutoLaunchController.confirmActivityShown(this, "wake");
            intent.removeExtra(AutoLaunchController.EXTRA_OPENED_FROM_WAKE);
        }
    }

    private void refreshAutoLaunchUi() {
        if (autoLaunchStatusText == null) return;

        syncingAutoLaunchSwitches = true;
        launchOnBootSwitch.setChecked(AutoLaunchController.isLaunchOnBootEnabled(this));
        launchOnWakeSwitch.setChecked(AutoLaunchController.isLaunchOnWakeEnabled(this));
        syncingAutoLaunchSwitches = false;

        autoLaunchStatusText.setText(AutoLaunchController.describeStatus(this));

        boolean overlayGranted = AutoLaunchController.canDrawOverlays(this);
        overlayPermissionText.setText(overlayGranted
                ? "הרשאת ״הצגה מעל אפליקציות״ מאושרת. אנדרואיד יאפשר לאפליקציה להיפתח לבד."
                : "חסרה הרשאת ״הצגה מעל אפליקציות״. באנדרואיד 10+ בלעדיה המערכת חוסמת פתיחה אוטומטית מהרקע.");
        overlayPermissionText.setTextColor(overlayGranted ? 0xFF176B45 : 0xFFC0392B);
        overlayPermissionButton.setText(overlayGranted ? "ההרשאה מאושרת" : "אשר הצגה מעל אפליקציות");
        overlayPermissionButton.setEnabled(!overlayGranted);

        refreshSleepKillUi();
    }

    private void refreshSleepKillUi() {
        if (sleepKillStatusText == null) return;
        SleepKillWhitelist.Status status = SleepKillWhitelist.inspect(this);
        if (status.problem != null) {
            sleepKillStatusText.setText("רשימת ההפעלה של המולטימדיה: " + status.problem);
            sleepKillStatusText.setTextColor(0xFFC0392B);
            sleepKillButton.setEnabled(false);
            sleepKillButton.setText("הרישום מושבת מטעמי בטיחות");
            return;
        }
        sleepKillButton.setEnabled(true);
        if (status.hasAccess && status.registered) {
            sleepKillStatusText.setText(
                    "האפליקציה רשומה ברשימת ההפעלה של המולטימדיה ✓ "
                            + "הגישה היא רק לתיקיית .Tcfg.");
            sleepKillStatusText.setTextColor(0xFF176B45);
            sleepKillButton.setText("כבר רשומה ✓ (לחיצה לא תשנה כלום)");
        } else if (!status.hasAccess && SleepKillWhitelist.lastRegisteredTime(this) > 0L) {
            sleepKillStatusText.setText(
                    "האפליקציה נרשמה ברשימת ההפעלה של המולטימדיה ✓ "
                            + "(הגישה לתיקייה בוטלה, וזה תקין — הרישום נשאר בקובץ).");
            sleepKillStatusText.setTextColor(0xFF176B45);
            sleepKillButton.setText("הוסף לרשימת ההפעלה של המולטימדיה");
        } else {
            sleepKillStatusText.setText(
                    "במולטימדיות TS10/TS10S המערכת סוגרת בכוח אפליקציות בכיבוי סוויץ', "
                            + "חוץ מאלה שרשומות בקובץ sleepKillPackage.cfg. "
                            + "הכפתור מוסיף את האפליקציה לסוף הרשימה בלבד, בלי לגעת בשום שורה קיימת.");
            sleepKillStatusText.setTextColor(0xFF526579);
            sleepKillButton.setText("הוסף לרשימת ההפעלה של המולטימדיה");
        }
    }

    private void onSleepKillButtonClicked() {
        SleepKillWhitelist.Status status = SleepKillWhitelist.inspect(this);
        if (status.problem != null) {
            new AlertDialog.Builder(this)
                    .setTitle("לא נוגעים בקובץ")
                    .setMessage(status.problem + "\n\nלא בוצע שום שינוי.")
                    .setPositiveButton("הבנתי", null)
                    .show();
            return;
        }
        if (status.hasAccess && status.registered) {
            Toast.makeText(this, "האפליקציה כבר רשומה. לא שונה שום דבר.",
                    Toast.LENGTH_LONG).show();
            return;
        }
        if (!status.hasAccess) {
            Toast.makeText(this,
                    "בחר את תיקיית .Tcfg ואשר גישה אליה בלבד.",
                    Toast.LENGTH_LONG).show();
            try {
                startActivityForResult(
                        SleepKillWhitelist.createFolderPickerIntent(),
                        REQUEST_PICK_TCFG_FOLDER);
            } catch (Exception error) {
                new AlertDialog.Builder(this)
                        .setTitle("לא הצלחתי לפתוח בחירת תיקייה")
                        .setMessage("במולטימדיה הזו לא נפתח מסך בחירת התיקיות של אנדרואיד. "
                                + "לא שונה שום דבר.")
                        .setPositiveButton("הבנתי", null)
                        .show();
            }
            return;
        }
        confirmSleepKillRegistration();
    }

    private void confirmSleepKillRegistration() {
        SleepKillWhitelist.Status status = SleepKillWhitelist.inspect(this);
        if (status.problem != null) {
            new AlertDialog.Builder(this)
                    .setTitle("לא נוגעים בקובץ")
                    .setMessage(status.problem + "\n\nלא בוצע שום שינוי.")
                    .setPositiveButton("הבנתי", null)
                    .show();
            return;
        }
        if (status.registered) {
            Toast.makeText(this, "האפליקציה כבר רשומה. לא שונה שום דבר.",
                    Toast.LENGTH_LONG).show();
            refreshSleepKillUi();
            return;
        }
        String details = status.fileExists
                ? "הקובץ קיים (" + status.fileSize + " בתים, "
                        + status.lineCount + " שורות). "
                        + "לפני הכתיבה יישמר גיבוי מדויק שלו בתוך האפליקציה, "
                        + "ואז תתווסף שורה אחת בלבד לסוף הקובץ:\n"
                        + getPackageName()
                        + "\n\nשום שורה קיימת לא תשונה, לא תימחק ולא תזוז. "
                        + "אחרי הכתיבה הקובץ ייקרא שוב וייבדק בת־בת."
                : "הקובץ עדיין לא קיים, ולכן ייווצר קובץ חדש עם שורה אחת בלבד:\n"
                        + getPackageName()
                        + "\n\nשום קובץ קיים לא יידרס.";
        new AlertDialog.Builder(this)
                .setTitle("להוסיף לרשימת ההפעלה?")
                .setMessage(details)
                .setPositiveButton("כן, הוסף שורה אחת", (dialog, which) ->
                        runSleepKillRegistration())
                .setNegativeButton("ביטול", null)
                .show();
    }

    private void runSleepKillRegistration() {
        sleepKillButton.setEnabled(false);
        new Thread(() -> {
            SleepKillWhitelist.Result result = SleepKillWhitelist.register(this);
            runOnUiThread(() -> {
                if (isFinishing()) return;
                refreshSleepKillUi();
                AlertDialog.Builder builder = new AlertDialog.Builder(this)
                        .setTitle(result.success ? "הרישום הושלם ✓" : "הרישום לא בוצע")
                        .setMessage(result.message
                                + (result.success
                                        ? "\n\nעכשיו כבה סוויץ', חכה כמה דקות, והדלק — "
                                                + "האפליקציה אמורה להיפתח לבד."
                                        : ""))
                        .setPositiveButton("סגור", null);
                if (result.success && SleepKillWhitelist.hasFolderAccess(this)) {
                    builder.setNeutralButton("בטל גישה לתיקייה", (dialog, which) -> {
                        SleepKillWhitelist.releaseFolderAccess(this);
                        refreshSleepKillUi();
                        Toast.makeText(this,
                                "הגישה לתיקייה בוטלה. הרישום נשאר בקובץ.",
                                Toast.LENGTH_LONG).show();
                    });
                }
                builder.show();
            });
        }, "sleepkill-register").start();
    }

    private void openOverlayPermissionSettings() {
        try {
            AutoLaunchController.openOverlayPermissionSettings(this);
            Toast.makeText(this,
                    "אשר את ״הצגה מעל אפליקציות״ וחזור לאפליקציה.",
                    Toast.LENGTH_LONG).show();
        } catch (Exception error) {
            Toast.makeText(this,
                    "לא הצלחתי לפתוח את מסך ההרשאה. פתח הגדרות → אפליקציות → גישה מיוחדת.",
                    Toast.LENGTH_LONG).show();
        }
    }

    private void showBootDiagnostics() {
        AlertDialog.Builder builder = new AlertDialog.Builder(this)
                .setTitle("בדיקת אתחול")
                .setMessage(AutoLaunchController.describeDiagnostics(this))
                .setPositiveButton("סגור", null);

        if (!AutoLaunchController.canDrawOverlays(this)) {
            builder.setNeutralButton("אשר הרשאה", (dialog, which) -> openOverlayPermissionSettings());
        } else if (Build.VERSION.SDK_INT >= 34 && !AutoLaunchController.canUseFullScreenIntent(this)) {
            builder.setNeutralButton("אשר התראת מסך מלא",
                    (dialog, which) -> AutoLaunchController.openFullScreenIntentSettings(this));
        }

        builder.show();
    }

    private boolean maybeAskForAutoLaunchPermission() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return false;
        if (AutoLaunchController.canDrawOverlays(this)) return false;

        SharedPreferences setup = getSharedPreferences("app_setup", MODE_PRIVATE);
        if (setup.getBoolean("auto_launch_permission_prompted", false)) return false;
        setup.edit().putBoolean("auto_launch_permission_prompted", true).apply();

        new AlertDialog.Builder(this)
                .setTitle("לפתוח את האפליקציה לבד כשהמכשיר נדלק?")
                .setMessage("אנדרואיד 10 ואילך חוסם פתיחת אפליקציה מהרקע. "
                        + "כדי שהאפליקציה תיפתח לבד בהדלקה וביציאה ממצב שינה, אשר לה "
                        + "״הצגה מעל אפליקציות אחרות״. ההרשאה מקומית בלבד ואינה משנה דבר בנתב.")
                .setPositiveButton("אשר הרשאה", (dialog, which) -> openOverlayPermissionSettings())
                .setNegativeButton("אחר כך", null)
                .setOnDismissListener(dialog -> maybeAskForBackgroundPermission())
                .show();
        return true;
    }

    private void showSetupGuide() {
        String guide =
                "1. התחבר לרשת ה-Wi-Fi של הנתב הנייד.\n\n" +
                "2. הזן את סיסמת הניהול של הנתב — לא את סיסמת ה-Wi-Fi (אלא אם הן זהות).\n\n" +
                "3. לחץ על ״שמור והפעל ניטור״. האפליקציה תבדוק מיד אם הצליחה להתחבר ולקרוא את אחוז הסוללה.\n\n" +
                "4. אשר את הרשאת ההתראות ואת הבקשה לאפשר פעילות ברקע ללא הגבלות סוללה.\n\n" +
                "5. אשר ״הצגה מעל אפליקציות אחרות״ — זה מה שמאפשר לאפליקציה להיפתח לבד בהדלקת המכשיר ובחזרה משינה.\n\n" +
                "6. בחלק מהמולטימדיות צריך לאפשר גם Autostart / הפעלה אוטומטית בהגדרות היצרן. אין באנדרואיד מסך אחיד להגדרה הזו.\n\n" +
                "בכל כניסה לאפליקציה תתבצע קריאה חדשה. הניטור מנסה להתחדש אחרי אתחול ואחרי שהמסך מתעורר משינה.";
        new AlertDialog.Builder(this)
                .setTitle("איך מתחילים?")
                .setMessage(guide)
                .setPositiveButton("הבנתי", (dialog, which) ->
                        getSharedPreferences("onboarding", MODE_PRIVATE).edit()
                                .putBoolean("setup_guide_seen", true).apply())
                .show();
    }

    private void maybeCheckUpdatesAutomatically() {
        SharedPreferences prefs = getSharedPreferences(
                UpdateCheckScheduler.PREFERENCES_NAME, MODE_PRIVATE);
        long lastCheck = prefs.getLong(UpdateCheckScheduler.KEY_LAST_SUCCESSFUL_CHECK, 0L);
        if (System.currentTimeMillis() - lastCheck >= UpdateCheckScheduler.CHECK_INTERVAL_MILLIS) {
            checkForUpdates(false);
        }
    }

    private void checkForUpdates(boolean manual) {
        if (updateCheckInProgress) return;

        updateCheckInProgress = true;
        checkUpdatesButton.setEnabled(false);
        downloadUpdateButton.setVisibility(View.GONE);
        availableUpdate = null;
        updateStatusText.setText("בודק אם קיימת גרסה חדשה…");

        new Thread(() -> {
            try {
                UpdateChecker.UpdateInfo found = UpdateChecker.checkForUpdate();
                UpdateCheckScheduler.recordSuccessfulCheck(getApplicationContext());

                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    availableUpdate = found;
                    if (found == null) {
                        downloadUpdateButton.setVisibility(View.GONE);
                        updateStatusText.setText(manual
                                ? "האפליקציה מעודכנת ✅ (גרסה " + BuildConfig.VERSION_NAME + ")."
                                : "לא נמצאה גרסה חדשה. האפליקציה מעודכנת.");
                    } else {
                        downloadUpdateButton.setVisibility(View.VISIBLE);
                        downloadUpdateButton.setEnabled(true);
                        updateStatusText.setText(
                                "נמצאה גרסה חדשה: " + found.version +
                                "\nמותקנת כרגע: " + BuildConfig.VERSION_NAME +
                                "\nלחץ על הכפתור להורדה והתקנה בלחיצה אחת."
                        );
                    }
                    updateCheckInProgress = false;
                    checkUpdatesButton.setEnabled(true);
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    updateStatusText.setText("לא הצלחתי לבדוק עדכונים. בדוק את חיבור האינטרנט ונסה שוב.");
                    updateCheckInProgress = false;
                    checkUpdatesButton.setEnabled(true);
                    if (manual) {
                        Toast.makeText(this, "בדיקת העדכונים נכשלה.", Toast.LENGTH_LONG).show();
                    }
                });
            }
        }, "battery-alert-update-check").start();
    }

    private void downloadAndInstallUpdate() {
        if (availableUpdate == null || updateDownloadInProgress) return;
        if (!UpdateChecker.isTrustedDownloadUrl(availableUpdate.downloadUrl)) {
            updateStatusText.setText("קישור ההורדה אינו תקין. בדוק שוב אם יש עדכון.");
            return;
        }

        updateDownloadInProgress = true;
        downloadUpdateButton.setEnabled(false);
        checkUpdatesButton.setEnabled(false);
        updateStatusText.setText("מוריד את גרסה " + availableUpdate.version + "…");

        UpdateChecker.UpdateInfo update = availableUpdate;
        new Thread(() -> {
            try {
                File apk = UpdateChecker.downloadApk(this, update);
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    updateDownloadInProgress = false;
                    downloadUpdateButton.setEnabled(true);
                    checkUpdatesButton.setEnabled(true);
                    updateStatusText.setText(
                            "ההורדה הושלמה ונבדקה. פותח את מתקין Android…");
                    requestInstallOrOpenInstaller(apk);
                });
            } catch (Exception error) {
                runOnUiThread(() -> {
                    if (isFinishing()) return;
                    updateDownloadInProgress = false;
                    downloadUpdateButton.setEnabled(true);
                    checkUpdatesButton.setEnabled(true);
                    updateStatusText.setText("הורדת העדכון נכשלה. אפשר לנסות שוב.");
                    Toast.makeText(this, error.getMessage() == null
                            ? "שגיאה בהורדת העדכון."
                            : error.getMessage(), Toast.LENGTH_LONG).show();
                });
            }
        }, "battery-alert-update-download").start();
    }

    private void requestInstallOrOpenInstaller(File apk) {
        if (apk == null || !apk.isFile()) {
            updateStatusText.setText("קובץ העדכון לא נמצא. נסה להוריד שוב.");
            return;
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O
                && !getPackageManager().canRequestPackageInstalls()) {
            getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE).edit()
                    .putString(KEY_PENDING_INSTALL, apk.getAbsolutePath()).apply();

            new AlertDialog.Builder(this)
                    .setTitle("נדרשת הרשאת התקנה חד־פעמית")
                    .setMessage("כדי להתקין את העדכון, אשר לאפליקציה להתקין קובץ APK. "
                            + "במסך שייפתח הפעל את ״אפשר ממקור זה״ וחזור לכאן — "
                            + "ההתקנה תמשיך לבד.")
                    .setPositiveButton("פתיחת הגדרות", (dialog, which) -> {
                        try {
                            startActivity(new Intent(
                                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                                    Uri.parse("package:" + getPackageName())));
                        } catch (Exception error) {
                            updateStatusText.setText("לא הצלחתי לפתוח את הגדרות ההתקנה.");
                        }
                    })
                    .setNegativeButton("לא עכשיו", (dialog, which) ->
                            updateStatusText.setText(
                                    "העדכון הורד ונשמר. אפשר לאשר התקנה ולחזור לכאן."))
                    .show();
            return;
        }

        launchInstaller(apk);
    }

    private void resumePendingInstallIfAllowed() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O
                || !getPackageManager().canRequestPackageInstalls()) return;

        SharedPreferences prefs = getSharedPreferences(UPDATE_PREFS, MODE_PRIVATE);
        String path = prefs.getString(KEY_PENDING_INSTALL, null);
        if (path == null || path.isEmpty()) return;

        prefs.edit().remove(KEY_PENDING_INSTALL).apply();
        File apk = new File(path);
        if (apk.isFile()) launchInstaller(apk);
    }

    private void launchInstaller(File apk) {
        try {
            Uri apkUri = FileProvider.getUriForFile(
                    this, getPackageName() + ".fileprovider", apk);
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(apkUri, "application/vnd.android.package-archive");
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            install.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            startActivity(install);
        } catch (Exception error) {
            updateStatusText.setText(
                    "Android לא הצליח לפתוח את מתקין החבילות. אפשר לנסות שוב.");
            Toast.makeText(this, "לא הצלחתי לפתוח את מתקין Android.",
                    Toast.LENGTH_LONG).show();
        }
    }
}
