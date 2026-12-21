package il.hakolmilemala.m7200caralert;

import android.content.ContentResolver;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.UriPermission;
import android.database.Cursor;
import android.net.Uri;
import android.provider.DocumentsContract;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.Arrays;
import java.util.Date;
import java.util.Locale;

/**
 * Registers this app in the Topway (TS10 / TS10S) sleep-kill whitelist.
 *
 * On these head units the vendor service ({@code com.tw.service}) force-stops
 * third-party apps when the ignition is turned off, except for packages listed
 * one-per-line in {@code /sdcard/.Tcfg/sleepKillPackage.cfg}. A force-stopped
 * app receives no BOOT_COMPLETED and its foreground service is dead, so no
 * in-app autostart logic can work until the package is on that list.
 *
 * Access uses the Storage Access Framework: the user picks the {@code .Tcfg}
 * folder once in the system picker and the app receives access to that folder
 * only. No broad storage permission is declared.
 *
 * Safety rules — this code touches a vendor-owned file, so it is deliberately
 * conservative:
 * <ul>
 *   <li>It runs only from an explicit button tap plus a confirmation dialog,
 *       never automatically.</li>
 *   <li>The picked folder must actually be named {@code .Tcfg}; anything else
 *       is refused and the access grant is released.</li>
 *   <li>It only ever <b>appends</b> one line (this app's package name) to the
 *       end of the file. Existing bytes are never rewritten, reordered or
 *       deleted.</li>
 *   <li>If the package is already listed, it writes nothing.</li>
 *   <li>Before appending, the exact original bytes are backed up into the
 *       app's private storage and verified. If the backup fails, nothing is
 *       written.</li>
 *   <li>Anything unexpected — a file over 64KB, non-text content, more than
 *       one file with the whitelist name — aborts before any write.</li>
 *   <li>After appending, the file is re-read and verified byte-for-byte:
 *       the original content must be an exact prefix and the only addition
 *       must be the expected suffix.</li>
 *   <li>If the file does not exist, it is created inside the picked folder
 *       and must end up named exactly {@code sleepKillPackage.cfg};
 *       otherwise the file we just created is removed and nothing else is
 *       touched.</li>
 * </ul>
 */
public final class SleepKillWhitelist {

    static final String FOLDER_NAME = ".Tcfg";
    static final String FILE_NAME = "sleepKillPackage.cfg";
    private static final long MAX_FILE_BYTES = 64L * 1024L;
    private static final String EXTERNAL_STORAGE_AUTHORITY =
            "com.android.externalstorage.documents";

    private static final String KEY_REGISTERED_TIME = "sleepkill_registered_time";
    private static final String KEY_BACKUP_NAME = "sleepkill_backup_name";
    private static final String KEY_TREE_URI = "sleepkill_tree_uri";

    private SleepKillWhitelist() {
    }

    /** Read-only snapshot of the whitelist file, for the UI and diagnostics. */
    public static final class Status {
        /** True when the user has granted access to the .Tcfg folder. */
        public boolean hasAccess;
        public boolean fileExists;
        public boolean registered;
        public long fileSize = -1L;
        public int lineCount = -1;
        /** Non-null when something unexpected was found; no write may happen. */
        public String problem;
    }

    public static final class Result {
        public boolean success;
        public boolean alreadyRegistered;
        public boolean createdFile;
        public String message;
        public String backupName;
    }

    private static final class WhitelistFile {
        Uri uri;
        byte[] content;
    }

    // ---------------------------------------------------------------------
    // Folder access (Storage Access Framework)
    // ---------------------------------------------------------------------

    /** Intent that opens the system folder picker, starting at .Tcfg if present. */
    public static Intent createFolderPickerIntent() {
        Intent intent = new Intent(Intent.ACTION_OPEN_DOCUMENT_TREE);
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION
                | Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION);
        try {
            Uri initial = DocumentsContract.buildDocumentUri(
                    EXTERNAL_STORAGE_AUTHORITY, "primary:" + FOLDER_NAME);
            intent.putExtra(DocumentsContract.EXTRA_INITIAL_URI, initial);
        } catch (RuntimeException ignored) {
            // Picker will simply open at its default location.
        }
        return intent;
    }

    /**
     * Validates and remembers a folder the user picked.
     *
     * @return null on success, or a Hebrew explanation of why it was refused.
     *         On refusal the access grant is released and nothing is stored.
     */
    public static String acceptPickedFolder(Context context, Uri treeUri) {
        if (treeUri == null) return "לא נבחרה תיקייה.";
        int flags = Intent.FLAG_GRANT_READ_URI_PERMISSION
                | Intent.FLAG_GRANT_WRITE_URI_PERMISSION;
        try {
            context.getContentResolver().takePersistableUriPermission(treeUri, flags);
        } catch (RuntimeException error) {
            return "אנדרואיד לא אפשר לשמור את הגישה לתיקייה שנבחרה.";
        }
        if (!isTcfgFolder(context, treeUri)) {
            releaseFolderAccess(context, treeUri);
            return "התיקייה שנבחרה אינה .Tcfg, ולכן לא נגענו בשום קובץ. "
                    + "נסה שוב ובחר את תיקיית .Tcfg שבזיכרון הפנימי.";
        }
        preferences(context).edit().putString(KEY_TREE_URI, treeUri.toString()).apply();
        return null;
    }

    public static boolean hasFolderAccess(Context context) {
        return persistedTreeUri(context) != null;
    }

    /** Releases the folder grant; the registration itself stays in the file. */
    public static void releaseFolderAccess(Context context) {
        Uri treeUri = storedTreeUri(context);
        if (treeUri != null) releaseFolderAccess(context, treeUri);
        preferences(context).edit().remove(KEY_TREE_URI).apply();
    }

    private static void releaseFolderAccess(Context context, Uri treeUri) {
        try {
            context.getContentResolver().releasePersistableUriPermission(treeUri,
                    Intent.FLAG_GRANT_READ_URI_PERMISSION
                            | Intent.FLAG_GRANT_WRITE_URI_PERMISSION);
        } catch (RuntimeException ignored) {
            // Grant may already be gone; nothing else to do.
        }
    }

    private static Uri storedTreeUri(Context context) {
        String value = preferences(context).getString(KEY_TREE_URI, null);
        return value == null || value.isEmpty() ? null : Uri.parse(value);
    }

    /** The stored folder URI, only if the grant is still alive and writable. */
    private static Uri persistedTreeUri(Context context) {
        Uri stored = storedTreeUri(context);
        if (stored == null) return null;
        for (UriPermission permission
                : context.getContentResolver().getPersistedUriPermissions()) {
            if (permission.getUri().equals(stored)
                    && permission.isReadPermission()
                    && permission.isWritePermission()) {
                return stored;
            }
        }
        return null;
    }

    private static boolean isTcfgFolder(Context context, Uri treeUri) {
        try {
            String documentId = DocumentsContract.getTreeDocumentId(treeUri);
            if (documentId != null
                    && (documentId.equals("primary:" + FOLDER_NAME)
                            || documentId.endsWith("/" + FOLDER_NAME)
                            || documentId.endsWith(":" + FOLDER_NAME))) {
                return true;
            }
            String displayName = queryDisplayName(context,
                    DocumentsContract.buildDocumentUriUsingTree(treeUri, documentId));
            return FOLDER_NAME.equals(displayName);
        } catch (RuntimeException error) {
            return false;
        }
    }

    // ---------------------------------------------------------------------
    // Inspection (read-only)
    // ---------------------------------------------------------------------

    public static Status inspect(Context context) {
        Status status = new Status();
        Uri treeUri = persistedTreeUri(context);
        status.hasAccess = treeUri != null;
        if (!status.hasAccess) return status;
        try {
            WhitelistFile file = findWhitelistFile(context, treeUri);
            if (file == null) return status;
            status.fileExists = true;
            status.fileSize = file.content.length;
            status.lineCount = countLines(file.content);
            status.registered = containsPackage(file.content, context.getPackageName());
        } catch (IOException | RuntimeException error) {
            status.problem = error.getMessage() != null
                    ? error.getMessage()
                    : "לא הצלחתי לקרוא את קובץ הרשימה, ולכן לא נכתב כלום.";
        }
        return status;
    }

    public static long lastRegisteredTime(Context context) {
        return preferences(context).getLong(KEY_REGISTERED_TIME, 0L);
    }

    public static String describeStatus(Context context) {
        Status status = inspect(context);
        if (status.problem != null) {
            return "רשימת ההפעלה של המולטימדיה: " + status.problem;
        }
        if (status.hasAccess) {
            if (status.registered) {
                return "רשימת ההפעלה של המולטימדיה: האפליקציה רשומה ✓";
            }
            if (!status.fileExists) {
                return "רשימת ההפעלה של המולטימדיה: הקובץ עדיין לא קיים.";
            }
            return "רשימת ההפעלה של המולטימדיה: האפליקציה עדיין לא רשומה.";
        }
        long registeredAt = lastRegisteredTime(context);
        if (registeredAt > 0L) {
            return "רשימת ההפעלה של המולטימדיה: נרשמה ב־"
                    + new SimpleDateFormat("dd/MM HH:mm", Locale.getDefault())
                            .format(new Date(registeredAt))
                    + " (אין כרגע גישה לתיקייה לבדיקה חוזרת, וזה תקין).";
        }
        return "רשימת ההפעלה של המולטימדיה: לא נבדקה (עדיין לא נבחרה תיקיית .Tcfg).";
    }

    // ---------------------------------------------------------------------
    // Registration (append-only)
    // ---------------------------------------------------------------------

    public static Result register(Context context) {
        Result result = new Result();
        String packageName = context.getPackageName();
        if (!packageName.matches("[A-Za-z0-9_.]+")) {
            result.message = "שם החבילה אינו תקין, ולכן לא נכתב כלום.";
            return result;
        }
        Uri treeUri = persistedTreeUri(context);
        if (treeUri == null) {
            result.message = "אין גישה לתיקיית .Tcfg, ולכן לא נכתב כלום.";
            return result;
        }

        try {
            WhitelistFile file = findWhitelistFile(context, treeUri);
            if (file == null) {
                return createNewWhitelistFile(context, treeUri, packageName, result);
            }

            byte[] original = file.content;
            if (containsPackage(original, packageName)) {
                recordRegistered(context, null);
                result.success = true;
                result.alreadyRegistered = true;
                result.message = "האפליקציה כבר רשומה ברשימה. לא שונה שום דבר.";
                return result;
            }

            // Backup first. No verified backup -> no write at all.
            String backupName = writeVerifiedBackup(context, original);
            if (backupName == null) {
                result.message = "לא הצלחתי לשמור גיבוי של הקובץ הקיים, ולכן לא נכתב כלום.";
                return result;
            }
            result.backupName = backupName;

            byte[] suffix = appendSuffix(original, packageName);
            ContentResolver resolver = context.getContentResolver();
            try (OutputStream out = resolver.openOutputStream(file.uri, "wa")) {
                if (out == null) throw new IOException("no output stream");
                out.write(suffix);
                out.flush();
            }

            byte[] updated = readAll(resolver, file.uri);
            if (!isExactAppend(original, suffix, updated)
                    || !containsPackage(updated, packageName)) {
                result.message = "הכתיבה בוצעה אבל הבדיקה שאחריה נכשלה. "
                        + "התוכן הקודם לא נמחק (הוספנו רק לסוף הקובץ), "
                        + "וגיבוי מדויק של הקובץ שלפני השינוי שמור באפליקציה ("
                        + backupName + ").";
                return result;
            }

            recordRegistered(context, backupName);
            result.success = true;
            result.message = "האפליקציה נוספה לסוף רשימת ההפעלה של המולטימדיה, "
                    + "בלי לשנות שום שורה קיימת. הבדיקה שאחרי הכתיבה עברה ✓";
            return result;
        } catch (IOException | RuntimeException error) {
            result.message = "הרישום נכשל באמצע. לא נמחק שום תוכן קיים מהקובץ.";
            return result;
        }
    }

    private static Result createNewWhitelistFile(Context context, Uri treeUri,
                                                  String packageName, Result result) {
        ContentResolver resolver = context.getContentResolver();
        Uri created = null;
        try {
            Uri parent = DocumentsContract.buildDocumentUriUsingTree(
                    treeUri, DocumentsContract.getTreeDocumentId(treeUri));
            // A mime type with no known extension keeps the provider from
            // appending ".txt" or similar to the file name.
            created = DocumentsContract.createDocument(
                    resolver, parent, "application/vnd.sleepkill-config", FILE_NAME);
            if (created == null) throw new IOException("createDocument returned null");

            if (!FILE_NAME.equals(queryDisplayName(context, created))) {
                Uri renamed = null;
                try {
                    renamed = DocumentsContract.renameDocument(resolver, created, FILE_NAME);
                } catch (RuntimeException ignored) {
                    // Handled by the exact-name check below.
                }
                if (renamed != null) created = renamed;
            }
            if (!FILE_NAME.equals(queryDisplayName(context, created))) {
                throw new IOException("created file has the wrong name");
            }

            byte[] content = (packageName + "\n").getBytes(StandardCharsets.UTF_8);
            try (OutputStream out = resolver.openOutputStream(created, "wt")) {
                if (out == null) throw new IOException("no output stream");
                out.write(content);
                out.flush();
            }
            byte[] written = readAll(resolver, created);
            if (!Arrays.equals(content, written)) {
                throw new IOException("verification failed");
            }
        } catch (IOException | RuntimeException error) {
            // We created this file a moment ago and it did not exist before,
            // so removing it restores the exact previous state.
            if (created != null) {
                try {
                    DocumentsContract.deleteDocument(resolver, created);
                } catch (Exception ignored) {
                    // Nothing more we can safely do.
                }
            }
            result.message = "יצירת קובץ הרשימה נכשלה, והקובץ החלקי שיצרנו נמחק. "
                    + "לא שונה שום דבר אחר.";
            return result;
        }
        recordRegistered(context, null);
        result.success = true;
        result.createdFile = true;
        result.message = "נוצר קובץ רשימת הפעלה חדש עם האפליקציה בלבד. "
                + "לא היה קובץ קודם, ולכן שום דבר לא נדרס. הבדיקה עברה ✓";
        return result;
    }

    // ---------------------------------------------------------------------
    // SAF file access
    // ---------------------------------------------------------------------

    /** Finds and reads the whitelist file, or null when it does not exist. */
    private static WhitelistFile findWhitelistFile(Context context, Uri treeUri)
            throws IOException {
        ContentResolver resolver = context.getContentResolver();
        Uri children = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, DocumentsContract.getTreeDocumentId(treeUri));
        String[] columns = {
                DocumentsContract.Document.COLUMN_DOCUMENT_ID,
                DocumentsContract.Document.COLUMN_DISPLAY_NAME,
                DocumentsContract.Document.COLUMN_MIME_TYPE,
                DocumentsContract.Document.COLUMN_SIZE
        };
        Uri foundUri = null;
        try (Cursor cursor = resolver.query(children, columns, null, null, null)) {
            if (cursor == null) throw new IOException("לא הצלחתי לקרוא את תיקיית .Tcfg.");
            while (cursor.moveToNext()) {
                String name = cursor.getString(1);
                if (!FILE_NAME.equals(name)) continue;
                if (foundUri != null) {
                    throw new IOException(
                            "יש יותר מקובץ אחד בשם sleepKillPackage.cfg, ולכן לא נוגעים בכלום.");
                }
                String mime = cursor.getString(2);
                if (DocumentsContract.Document.MIME_TYPE_DIR.equals(mime)) {
                    throw new IOException(
                            "sleepKillPackage.cfg הוא תיקייה, ולכן לא נוגעים בו.");
                }
                if (!cursor.isNull(3) && cursor.getLong(3) > MAX_FILE_BYTES) {
                    throw new IOException("קובץ הרשימה גדול מהצפוי, ולכן לא נוגעים בו.");
                }
                foundUri = DocumentsContract.buildDocumentUriUsingTree(
                        treeUri, cursor.getString(0));
            }
        }
        if (foundUri == null) return null;
        WhitelistFile file = new WhitelistFile();
        file.uri = foundUri;
        file.content = readAll(resolver, foundUri);
        if (file.content.length > MAX_FILE_BYTES) {
            throw new IOException("קובץ הרשימה גדול מהצפוי, ולכן לא נוגעים בו.");
        }
        validateText(file.content);
        return file;
    }

    private static byte[] readAll(ContentResolver resolver, Uri uri) throws IOException {
        try (InputStream in = resolver.openInputStream(uri)) {
            if (in == null) throw new IOException("no input stream");
            ByteArrayOutputStream buffer = new ByteArrayOutputStream();
            byte[] chunk = new byte[8192];
            int count;
            while ((count = in.read(chunk)) != -1) {
                buffer.write(chunk, 0, count);
                if (buffer.size() > MAX_FILE_BYTES + 8192) {
                    throw new IOException("קובץ הרשימה גדול מהצפוי, ולכן לא נוגעים בו.");
                }
            }
            return buffer.toByteArray();
        }
    }

    private static String queryDisplayName(Context context, Uri documentUri) {
        try (Cursor cursor = context.getContentResolver().query(documentUri,
                new String[]{DocumentsContract.Document.COLUMN_DISPLAY_NAME},
                null, null, null)) {
            if (cursor != null && cursor.moveToFirst()) return cursor.getString(0);
        } catch (RuntimeException ignored) {
            // Treated as "unknown name" by callers.
        }
        return null;
    }

    // ---------------------------------------------------------------------
    // Pure content logic (unit-testable, no Android dependencies)
    // ---------------------------------------------------------------------

    /** True if a line of the file is exactly the package name (trimmed). */
    static boolean containsPackage(byte[] content, String packageName) {
        String text = new String(content, StandardCharsets.UTF_8);
        for (String line : text.split("\r\n|\r|\n", -1)) {
            if (line.trim().equals(packageName)) return true;
        }
        return false;
    }

    /**
     * The exact bytes to append so the package becomes its own last line,
     * without touching any existing byte.
     */
    static byte[] appendSuffix(byte[] original, String packageName) {
        boolean needsNewline = original.length > 0
                && original[original.length - 1] != (byte) '\n';
        String suffix = (needsNewline ? "\n" : "") + packageName + "\n";
        return suffix.getBytes(StandardCharsets.UTF_8);
    }

    /** True if {@code updated} is exactly {@code original} plus {@code suffix}. */
    static boolean isExactAppend(byte[] original, byte[] suffix, byte[] updated) {
        if (updated.length != original.length + suffix.length) return false;
        for (int i = 0; i < original.length; i++) {
            if (updated[i] != original[i]) return false;
        }
        for (int i = 0; i < suffix.length; i++) {
            if (updated[original.length + i] != suffix[i]) return false;
        }
        return true;
    }

    static int countLines(byte[] content) {
        if (content.length == 0) return 0;
        String text = new String(content, StandardCharsets.UTF_8);
        int count = 0;
        for (String line : text.split("\r\n|\r|\n", -1)) {
            if (!line.trim().isEmpty()) count++;
        }
        return count;
    }

    /** Rejects binary or non-UTF-8 content so we never append to a mystery file. */
    static void validateText(byte[] content) throws IOException {
        for (byte b : content) {
            if (b == 0) throw new IOException("הקובץ אינו טקסט רגיל, ולכן לא נוגעים בו.");
        }
        try {
            StandardCharsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                    .decode(ByteBuffer.wrap(content));
        } catch (CharacterCodingException error) {
            throw new IOException("הקובץ אינו טקסט רגיל, ולכן לא נוגעים בו.", error);
        }
    }

    // ---------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------

    private static SharedPreferences preferences(Context context) {
        return context.getSharedPreferences(
                AutoLaunchController.PREFERENCES_NAME, Context.MODE_PRIVATE);
    }

    private static void recordRegistered(Context context, String backupName) {
        SharedPreferences.Editor editor = preferences(context).edit()
                .putLong(KEY_REGISTERED_TIME, System.currentTimeMillis());
        if (backupName != null) editor.putString(KEY_BACKUP_NAME, backupName);
        editor.apply();
    }

    /** Saves an exact copy in private storage and verifies it; null on failure. */
    private static String writeVerifiedBackup(Context context, byte[] original) {
        try {
            File dir = new File(context.getFilesDir(), "sleepkill-backups");
            if (!dir.isDirectory() && !dir.mkdirs()) return null;
            String stamp = new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US)
                    .format(new Date());
            String name = "sleepKillPackage-" + stamp + "-"
                    + sha256Hex(original).substring(0, 8) + ".cfg";
            File backup = new File(dir, name);
            if (!backup.exists()) {
                try (FileOutputStream out = new FileOutputStream(backup, false)) {
                    out.write(original);
                    out.flush();
                    out.getFD().sync();
                }
            }
            byte[] saved = Files.readAllBytes(backup.toPath());
            return Arrays.equals(original, saved) ? name : null;
        } catch (IOException | RuntimeException error) {
            return null;
        }
    }

    private static String sha256Hex(byte[] data) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder hex = new StringBuilder(digest.length * 2);
            for (byte b : digest) hex.append(String.format(Locale.US, "%02x", b));
            return hex.toString();
        } catch (Exception error) {
            return "00000000";
        }
    }
}
