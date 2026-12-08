package io.netbird.client;

import android.app.Activity;
import android.app.DownloadManager;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.database.Cursor;
import android.net.Uri;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import android.util.Log;
import android.widget.Toast;

import androidx.appcompat.app.AlertDialog;
import androidx.core.app.NotificationCompat;
import androidx.core.content.ContextCompat;
import androidx.core.content.FileProvider;

import org.json.JSONObject;

import java.io.File;
import java.io.FileInputStream;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.Locale;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import io.netbird.gomobile.android.Android;

public final class UpdateChecker {
    private static final String LOGTAG = "CloinkUpdateChecker";
    private static final String PREFS = "cloink_update";
    private static final String KEY_DOWNLOAD_ID = "download_id";
    private static final String KEY_VERSION = "version";
    private static final String KEY_SHA256 = "sha256";
    private static final String KEY_DOWNLOAD_PATH = "download_path";
    private static final String KEY_PENDING_INSTALL = "pending_install";
    private static final String KEY_PENDING_INSTALL_VERSION = "pending_install_version";
    private static final String KEY_INSTALL_PERMISSION_ASKED = "install_permission_asked";
    private static final String UPDATE_CHANNEL_ID = "cloink_update_install";
    private static final int UPDATE_NOTIFICATION_ID = 105;
    private static final AtomicBoolean CHECKED = new AtomicBoolean(false);
    private static final AtomicBoolean RECEIVER_REGISTERED = new AtomicBoolean(false);
    private static final AtomicBoolean DOWNLOADING = new AtomicBoolean(false);
    private static final AtomicBoolean VERIFYING = new AtomicBoolean(false);
    // Checks are serialized so the startup check and a manual check never call
    // the Go binding at the same time.
    private static final ExecutorService CHECK_EXECUTOR = Executors.newSingleThreadExecutor();
    // The completion broadcast can still be missed, so while a download is
    // recorded and the screen is in the foreground the status is re-read.
    private static final long STATUS_POLL_INTERVAL_MS = 2_000;
    // Created lazily so the class can be loaded by local unit tests, where the
    // Android stubs are not available at class-initialization time.
    private static Handler mainHandler;
    private static Runnable statusPoll;
    // MainActivity tells us whether it is resumed: starting the package
    // installer from the DownloadManager receiver while the app is in the
    // background is silently denied on Android 10+.
    private static volatile boolean foreground;

    // Last successful signed-release check, shared by the startup dialog, the
    // Settings hint and the About page. It is only replaced by a newer
    // successful check, so a failed manual check leaves the previous state
    // visible instead of blanking the screen.
    private static volatile Release cachedRelease;
    private static volatile State cachedState = State.unknown();

    private UpdateChecker() {
    }

    /** The signed release metadata needed to download and verify an APK. */
    public static final class Release {
        final String version;
        final String downloadUrl;
        final String sha256;

        Release(String version, String downloadUrl, String sha256) {
            this.version = version;
            this.downloadUrl = downloadUrl;
            this.sha256 = sha256 == null ? "" : sha256.toLowerCase(Locale.US);
        }
    }

    /**
     * What the last successful check says about this install.
     *
     * The comparison is pure so the update surfaces and their unit tests do
     * not need a running Android environment.
     */
    public static final class State {
        public static final int UNKNOWN = 0;
        public static final int UP_TO_DATE = 1;
        public static final int AVAILABLE = 2;

        public final int status;
        public final String latestVersion;
        /** True only when a check completed and found a newer release. */
        public final boolean updateAvailable;

        private State(int status, String latestVersion) {
            this.status = status;
            this.latestVersion = latestVersion;
            this.updateAvailable = status == AVAILABLE;
        }

        public static State unknown() {
            return new State(UNKNOWN, null);
        }

        static State evaluate(String latestVersion, String installedVersion, long installedVersionCode) {
            if (latestVersion == null || latestVersion.trim().isEmpty()) {
                return unknown();
            }
            return isNewer(latestVersion, installedVersion, installedVersionCode)
                    ? new State(AVAILABLE, latestVersion)
                    : new State(UP_TO_DATE, latestVersion);
        }
    }

    public interface CheckCallback {
        void onChecked(State state, Release release);
    }

    /** Notified on the main thread when a check updates the cached state. */
    public interface StateListener {
        void onUpdateStateChanged(State state);
    }

    private static final CopyOnWriteArrayList<StateListener> STATE_LISTENERS =
            new CopyOnWriteArrayList<>();

    public static void addStateListener(StateListener listener) {
        if (listener != null) {
            STATE_LISTENERS.addIfAbsent(listener);
        }
    }

    public static void removeStateListener(StateListener listener) {
        STATE_LISTENERS.remove(listener);
    }

    public static State state() {
        return cachedState;
    }

    static void check(MainActivity activity) {
        registerDownloadReceiver(activity.getApplicationContext());
        if (!CHECKED.compareAndSet(false, true)) {
            return;
        }
        checkInBackground(activity.getApplicationContext(), (state, release) -> {
            if (state.updateAvailable && release != null) {
                showPrompt(activity, release);
            }
        });
    }

    /**
     * Runs a fresh signed-release check for the About page. Unlike the startup
     * check this bypasses {@link #CHECKED}, so a manual check always reaches
     * the network and updates the shared cached state.
     */
    public static void checkManually(Activity activity, CheckCallback callback) {
        registerDownloadReceiver(activity.getApplicationContext());
        checkInBackground(activity.getApplicationContext(), callback);
    }

    private static void checkInBackground(Context context, CheckCallback callback) {
        CHECK_EXECUTOR.execute(() -> {
            State state = State.unknown();
            Release release = null;
            try {
                PackageInfo packageInfo = context.getPackageManager()
                        .getPackageInfo(context.getPackageName(), 0);
                cleanupInstalledUpdate(context, packageInfo.versionName);
                // The Go core verifies the Ed25519 signature before returning
                // metadata; the downloaded APK is checked against its sha256
                // below before the installer is opened.
                JSONObject json = new JSONObject(
                        Android.latestSignedRelease("android", "universal"));
                release = new Release(
                        json.getString("version"),
                        json.getString("downloadUrl"),
                        json.optString("sha256", ""));
                long installedVersionCode = Build.VERSION.SDK_INT >= Build.VERSION_CODES.P
                        ? packageInfo.getLongVersionCode() : packageInfo.versionCode;
                state = State.evaluate(release.version, packageInfo.versionName, installedVersionCode);
                cachedRelease = release;
                cachedState = state;
            } catch (Exception e) {
                Log.w(LOGTAG, "Signed update check failed", e);
            }
            State resultState = state;
            Release resultRelease = release;
            runOnMainThread(() -> {
                if (resultRelease != null) {
                    for (StateListener listener : STATE_LISTENERS) {
                        listener.onUpdateStateChanged(resultState);
                    }
                }
                callback.onChecked(resultState, resultRelease);
            });
        });
    }

    static void onResume(Activity activity) {
        foreground = true;
        registerDownloadReceiver(activity.getApplicationContext());
        Context context = activity.getApplicationContext();
        SharedPreferences prefs = prefs(context);

        String pendingPath = prefs.getString(KEY_PENDING_INSTALL, null);
        if (pendingPath != null) {
            File pending = new File(pendingPath);
            if (pending.isFile()) {
                // installApk launches the installer when permission is already
                // granted and otherwise opens the unknown-sources page once.
                installApk(context, pending);
            } else {
                clearPendingInstall(prefs);
            }
        }

        reconcilePendingDownload(context);
        startStatusPolling(context);
    }

    /** Stops the foreground status poll when the screen goes away. */
    static void onPause() {
        foreground = false;
        stopStatusPolling();
    }

    private static void showPrompt(Activity activity, Release release) {
        if (activity.isFinishing() || activity.isDestroyed()) {
            return;
        }
        new AlertDialog.Builder(activity)
                .setTitle(R.string.update_available_title)
                .setMessage(activity.getString(R.string.update_available_message, release.version))
                .setNegativeButton(R.string.update_later, null)
                .setPositiveButton(R.string.update_download,
                        (dialog, which) -> startDownload(activity, release))
                .show();
    }

    /**
     * Starts the download for the cached release, for surfaces other than the
     * startup dialog (the About page's 更新 button).
     */
    public static void startUpdate(Activity activity) {
        Release release = cachedRelease;
        if (release == null) {
            toast(activity, R.string.update_check_failed);
            return;
        }
        startDownload(activity.getApplicationContext(), release);
    }

    private static void startDownload(Context context, Release release) {
        // A verified APK may already be waiting for the installer, for example
        // when the download finished while the app was in the background. Use
        // it instead of downloading the same release again.
        SharedPreferences prefs = prefs(context);
        String pendingInstallPath = prefs.getString(KEY_PENDING_INSTALL, null);
        if (pendingInstallPath != null) {
            File pendingInstall = new File(pendingInstallPath);
            String pendingVersion = prefs.getString(KEY_PENDING_INSTALL_VERSION, "");
            if (pendingInstall.isFile()
                    && (pendingVersion.isEmpty() || pendingVersion.equals(release.version))) {
                installApk(context, pendingInstall, pendingVersion);
                return;
            }
            // Gone, or for another release: the attempt below replaces it.
            clearPendingInstall(prefs);
            cancelInstallNotification(context);
        }

        // The in-memory flag can be stale if a completion broadcast was missed:
        // check the recorded request first, so a finished download is verified
        // and installed instead of being reported as still running.
        PendingDownload pending = reconcilePendingDownload(context);
        if (pending == PendingDownload.HANDLED) {
            return;
        }
        if (pending == PendingDownload.RUNNING) {
            toast(context, R.string.update_download_in_progress);
            return;
        }
        if (!DOWNLOADING.compareAndSet(false, true)) {
            toast(context, R.string.update_download_in_progress);
            return;
        }
        try {
            String expectedSha = release.sha256;

            // DownloadManager owns its destination file. A failed or still
            // running request for the same path makes the next enqueue fail,
            // so drop the previous request and its partial file first. Each
            // attempt then writes to a unique name, so a stale request can
            // never block a retry.
            cancelDownload(context);
            deleteStaleUpdateFiles(context);

            File target = newUpdateFile(context, release.version);
            if (target == null) {
                DOWNLOADING.set(false);
                toast(context, R.string.update_download_failed);
                return;
            }

            DownloadManager manager = (DownloadManager) context.getSystemService(Context.DOWNLOAD_SERVICE);
            if (manager == null) {
                DOWNLOADING.set(false);
                toast(context, R.string.update_download_failed);
                return;
            }
            DownloadManager.Request request = new DownloadManager.Request(Uri.parse(release.downloadUrl));
            request.setTitle("Cloink " + release.version);
            request.setDescription(context.getString(R.string.update_downloading));
            request.setMimeType("application/vnd.android.package-archive");
            request.setNotificationVisibility(DownloadManager.Request.VISIBILITY_VISIBLE_NOTIFY_COMPLETED);
            request.setDestinationInExternalFilesDir(context, Environment.DIRECTORY_DOWNLOADS, target.getName());
            request.setAllowedOverMetered(true);
            request.setAllowedOverRoaming(false);

            long id = manager.enqueue(request);
            prefs(context).edit()
                    .putLong(KEY_DOWNLOAD_ID, id)
                    .putString(KEY_VERSION, release.version)
                    .putString(KEY_SHA256, expectedSha)
                    .putString(KEY_DOWNLOAD_PATH, target.getAbsolutePath())
                    .apply();
            toast(context, R.string.update_downloading);
        } catch (Exception e) {
            Log.e(LOGTAG, "Failed to start signed update download", e);
            DOWNLOADING.set(false);
            toast(context, R.string.update_download_failed);
        }
    }

    private enum PendingDownload {
        /** Nothing is recorded; a new attempt may start. */
        IDLE,
        /** The recorded request is still running; keep the in-flight flag. */
        RUNNING,
        /** A finished download is being verified and installed. */
        HANDLED
    }

    /**
     * Re-reads the recorded DownloadManager request instead of trusting the
     * in-memory in-flight flag. This is what recovers the app when the
     * completion broadcast was missed: a finished download is verified and
     * installed, a failed one is cleared, and only a genuinely running request
     * keeps the flag set.
     */
    private static PendingDownload reconcilePendingDownload(Context context) {
        SharedPreferences prefs = prefs(context);
        long id = prefs.getLong(KEY_DOWNLOAD_ID, -1);
        if (id <= 0) {
            DOWNLOADING.set(false);
            return PendingDownload.IDLE;
        }
        DownloadManager manager = (DownloadManager) context.getSystemService(Context.DOWNLOAD_SERVICE);
        if (manager == null) {
            clearDownload(context);
            DOWNLOADING.set(false);
            return PendingDownload.IDLE;
        }
        DownloadInfo info = downloadInfo(manager, id);
        if (info == null) {
            // The request is gone from DownloadManager (removed or pruned). A
            // complete file recorded alongside it may still be installable.
            String expectedSha = prefs.getString(KEY_SHA256, "");
            File target = recordedDownloadFile(context);
            if (target != null && target.isFile() && !expectedSha.isEmpty()) {
                DOWNLOADING.set(true);
                verifyAndInstall(context, target, expectedSha);
                return PendingDownload.HANDLED;
            }
            deleteRecordedFile(context);
            clearDownload(context);
            DOWNLOADING.set(false);
            return PendingDownload.IDLE;
        }
        if (info.status == DownloadManager.STATUS_SUCCESSFUL) {
            DOWNLOADING.set(true);
            verifyAndInstall(context, recordedDownloadFile(context),
                    prefs.getString(KEY_SHA256, ""));
            return PendingDownload.HANDLED;
        }
        if (info.status == DownloadManager.STATUS_FAILED) {
            failDownload(context, id, info);
            return PendingDownload.IDLE;
        }
        // PENDING, RUNNING or PAUSED: the request is real, keep blocking retries.
        DOWNLOADING.set(true);
        return PendingDownload.RUNNING;
    }

    private static void startStatusPolling(Context context) {
        stopStatusPolling();
        Context appContext = context.getApplicationContext();
        if (prefs(appContext).getLong(KEY_DOWNLOAD_ID, -1) <= 0 || VERIFYING.get()) {
            return;
        }
        statusPoll = new Runnable() {
            @Override
            public void run() {
                if (statusPoll != this) {
                    return;
                }
                PendingDownload pending = reconcilePendingDownload(appContext);
                if (pending == PendingDownload.RUNNING && statusPoll == this) {
                    mainHandler().postDelayed(this, STATUS_POLL_INTERVAL_MS);
                } else {
                    statusPoll = null;
                }
            }
        };
        mainHandler().postDelayed(statusPoll, STATUS_POLL_INTERVAL_MS);
    }

    private static void stopStatusPolling() {
        if (statusPoll != null) {
            mainHandler().removeCallbacks(statusPoll);
            statusPoll = null;
        }
    }

    private static Handler mainHandler() {
        if (mainHandler == null) {
            mainHandler = new Handler(Looper.getMainLooper());
        }
        return mainHandler;
    }

    private static void registerDownloadReceiver(Context context) {
        if (!RECEIVER_REGISTERED.compareAndSet(false, true)) {
            return;
        }
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override
            public void onReceive(Context receiverContext, Intent intent) {
                long id = intent.getLongExtra(DownloadManager.EXTRA_DOWNLOAD_ID, -1);
                // Only the id recorded in our own prefs can trigger work, so a
                // forged broadcast cannot make the app install anything.
                if (id <= 0 || id != prefs(receiverContext).getLong(KEY_DOWNLOAD_ID, -1)) {
                    return;
                }
                reconcilePendingDownload(receiverContext);
            }
        };
        // DownloadManager runs in another app/UID. On Android 14+ the platform
        // silently drops broadcasts from other apps to a RECEIVER_NOT_EXPORTED
        // runtime receiver, so the completion would never arrive. Exporting is
        // safe: the handler acts only on the id stored in our prefs.
        ContextCompat.registerReceiver(
                context,
                receiver,
                new IntentFilter(DownloadManager.ACTION_DOWNLOAD_COMPLETE),
                ContextCompat.RECEIVER_EXPORTED);
    }

    private static void verifyAndInstall(Context context, File target, String expectedSha) {
        // The completion receiver and onResume can both see the finished
        // download; only one of them may verify and open the installer.
        if (!VERIFYING.compareAndSet(false, true)) {
            return;
        }
        DOWNLOADING.set(true);
        if (target == null || !target.isFile()) {
            clearDownload(context);
            DOWNLOADING.set(false);
            VERIFYING.set(false);
            toast(context, R.string.update_download_failed);
            return;
        }
        if (expectedSha == null || expectedSha.isEmpty()) {
            clearDownload(context);
            DOWNLOADING.set(false);
            VERIFYING.set(false);
            toast(context, R.string.update_verify_failed);
            return;
        }
        Executors.newSingleThreadExecutor().execute(() -> {
            try {
                String actualSha = sha256(target);
                if (!expectedSha.equalsIgnoreCase(actualSha)) {
                    Log.w(LOGTAG, "Update checksum mismatch: expected " + expectedSha + " got " + actualSha);
                    deleteFile(target);
                    clearDownload(context);
                    runOnMainThread(() -> toast(context, R.string.update_verify_failed));
                    return;
                }
                String version = prefs(context).getString(KEY_VERSION, "");
                clearDownload(context);
                runOnMainThread(() -> installApk(context, target, version));
            } finally {
                VERIFYING.set(false);
                DOWNLOADING.set(false);
            }
        });
    }

    private static void failDownload(Context context, long id, DownloadInfo info) {
        Log.w(LOGTAG, "Update download " + id + " failed: status=" + info.status
                + " reason=" + info.reason + " localUri=" + info.localUri);
        deleteRecordedFile(context);
        clearDownload(context);
        DOWNLOADING.set(false);
        toast(context, failureMessage(info.reason));
    }

    private static int failureMessage(int reason) {
        switch (reason) {
            case DownloadManager.ERROR_CANNOT_RESUME:
            case DownloadManager.ERROR_HTTP_DATA_ERROR:
            case DownloadManager.ERROR_UNHANDLED_HTTP_CODE:
            case DownloadManager.ERROR_TOO_MANY_REDIRECTS:
                return R.string.update_download_network_failed;
            case DownloadManager.ERROR_FILE_ERROR:
            case DownloadManager.ERROR_FILE_ALREADY_EXISTS:
            case DownloadManager.ERROR_INSUFFICIENT_SPACE:
                return R.string.update_download_file_failed;
            default:
                return R.string.update_download_failed;
        }
    }

    private static void installApk(Context context, File file) {
        installApk(context, file, prefs(context).getString(KEY_PENDING_INSTALL_VERSION, ""));
    }

    private static void installApk(Context context, File file, String version) {
        if (!file.isFile()) {
            toast(context, R.string.update_download_failed);
            return;
        }
        if (!foreground) {
            // Android 10+ silently denies an activity start from a background
            // app. Keep the file recorded for the next onResume and ask the
            // user to bring the app back through a notification instead.
            keepPendingInstall(context, file, version);
            postInstallNotification(context, version);
            return;
        }

        if (!canInstallPackages(context)) {
            keepPendingInstall(context, file, version);
            if (!prefs(context).getBoolean(KEY_INSTALL_PERMISSION_ASKED, false)) {
                prefs(context).edit().putBoolean(KEY_INSTALL_PERMISSION_ASKED, true).apply();
                try {
                    Intent settings = new Intent(
                            Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                            Uri.parse("package:" + context.getPackageName()));
                    settings.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                    context.startActivity(settings);
                } catch (Exception e) {
                    Log.e(LOGTAG, "Failed to open unknown-sources settings", e);
                    postInstallNotification(context, version);
                }
            }
            toast(context, R.string.update_install_permission);
            return;
        }

        try {
            Uri uri = FileProvider.getUriForFile(
                    context,
                    context.getPackageName() + ".fileprovider",
                    file);
            Intent install = new Intent(Intent.ACTION_VIEW);
            install.setDataAndType(uri, "application/vnd.android.package-archive");
            install.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
            install.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(install);
            cancelInstallNotification(context);
            // Only forget the pending install once the installer is up.
            clearPendingInstall(prefs(context));
        } catch (Exception e) {
            Log.e(LOGTAG, "Failed to launch package installer", e);
            keepPendingInstall(context, file, version);
            postInstallNotification(context, version);
            toast(context, R.string.update_download_failed);
        }
    }

    private static void keepPendingInstall(Context context, File file, String version) {
        prefs(context).edit()
                .putString(KEY_PENDING_INSTALL, file.getAbsolutePath())
                .putString(KEY_PENDING_INSTALL_VERSION, version)
                .apply();
    }

    private static void clearPendingInstall(SharedPreferences prefs) {
        prefs.edit()
                .remove(KEY_PENDING_INSTALL)
                .remove(KEY_PENDING_INSTALL_VERSION)
                .remove(KEY_INSTALL_PERMISSION_ASKED)
                .apply();
    }

    private static void postInstallNotification(Context context, String version) {
        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager == null) {
            return;
        }
        NotificationChannel channel = new NotificationChannel(
                UPDATE_CHANNEL_ID,
                context.getString(R.string.update_install_notification_channel),
                NotificationManager.IMPORTANCE_HIGH);
        manager.createNotificationChannel(channel);

        Intent intent = new Intent();
        intent.setClassName(context.getPackageName(), "io.netbird.client.MainActivity");
        intent.setFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        PendingIntent pendingIntent = PendingIntent.getActivity(
                context, 0, intent,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);

        String text = version == null || version.isEmpty()
                ? context.getString(R.string.update_install_notification_text_generic)
                : context.getString(R.string.update_install_notification_text, version);
        Notification notification = new NotificationCompat.Builder(context, UPDATE_CHANNEL_ID)
                .setSmallIcon(R.drawable.ic_arrow_down_small)
                .setContentTitle(context.getString(R.string.update_install_notification_title))
                .setContentText(text)
                .setStyle(new NotificationCompat.BigTextStyle().bigText(text))
                .setPriority(NotificationCompat.PRIORITY_HIGH)
                .setCategory(NotificationCompat.CATEGORY_RECOMMENDATION)
                .setContentIntent(pendingIntent)
                .setAutoCancel(true)
                .build();
        try {
            manager.notify(UPDATE_NOTIFICATION_ID, notification);
        } catch (SecurityException e) {
            // POST_NOTIFICATIONS denied on Android 13+: the pending install is
            // still recorded and runs the next time the app is opened.
            Log.w(LOGTAG, "Cannot post update install notification", e);
        }
    }

    private static void cancelInstallNotification(Context context) {
        NotificationManager manager =
                (NotificationManager) context.getSystemService(Context.NOTIFICATION_SERVICE);
        if (manager != null) {
            manager.cancel(UPDATE_NOTIFICATION_ID);
        }
    }

    private static boolean canInstallPackages(Context context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return true;
        }
        return context.getPackageManager().canRequestPackageInstalls();
    }

    private static final class DownloadInfo {
        final int status;
        final int reason;
        final String localUri;

        DownloadInfo(int status, int reason, String localUri) {
            this.status = status;
            this.reason = reason;
            this.localUri = localUri;
        }
    }

    private static DownloadInfo downloadInfo(DownloadManager manager, long id) {
        try (Cursor cursor = manager.query(new DownloadManager.Query().setFilterById(id))) {
            if (cursor != null && cursor.moveToFirst()) {
                return new DownloadInfo(
                        cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_STATUS)),
                        cursor.getInt(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_REASON)),
                        cursor.getString(cursor.getColumnIndexOrThrow(DownloadManager.COLUMN_LOCAL_URI)));
            }
        } catch (Exception e) {
            Log.w(LOGTAG, "Unable to query update download", e);
        }
        return null;
    }

    /** Destination used by older builds, which overwrote one fixed file name. */
    private static File updateFile(Context context, String version) {
        File dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir == null) {
            return null;
        }
        return new File(dir, "cloink-" + safeVersion(version) + ".apk");
    }

    /** Unique destination per attempt, so no stale request owns this path. */
    private static File newUpdateFile(Context context, String version) {
        File dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir == null) {
            return null;
        }
        return new File(dir, "cloink-" + safeVersion(version) + "-" + System.currentTimeMillis() + ".apk");
    }

    private static String safeVersion(String version) {
        return version == null ? "" : version.replaceAll("[^0-9A-Za-z._-]", "_");
    }

    private static File recordedDownloadFile(Context context) {
        SharedPreferences prefs = prefs(context);
        String path = prefs.getString(KEY_DOWNLOAD_PATH, null);
        if (path != null) {
            return new File(path);
        }
        // Prefs written by older builds recorded only the version and used a
        // fixed file name.
        return updateFile(context, prefs.getString(KEY_VERSION, ""));
    }

    private static void cancelDownload(Context context) {
        SharedPreferences prefs = prefs(context);
        long id = prefs.getLong(KEY_DOWNLOAD_ID, -1);
        if (id > 0) {
            DownloadManager manager = (DownloadManager) context.getSystemService(Context.DOWNLOAD_SERVICE);
            if (manager != null) {
                try {
                    manager.remove(id);
                } catch (Exception e) {
                    Log.w(LOGTAG, "Unable to remove previous update download " + id, e);
                }
            }
        }
        deleteRecordedFile(context);
        clearDownload(context);
    }

    private static void deleteRecordedFile(Context context) {
        deleteFile(recordedDownloadFile(context));
    }

    private static void deleteFile(File file) {
        if (file != null && file.isFile() && !file.delete()) {
            Log.w(LOGTAG, "Unable to remove update file " + file);
        }
    }

    private static void deleteStaleUpdateFiles(Context context) {
        File dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir == null) {
            return;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        for (File file : files) {
            String name = file.getName();
            if (name.startsWith("cloink-") && name.endsWith(".apk")) {
                deleteFile(file);
            }
        }
    }

    private static void cleanupInstalledUpdate(Context context, String currentVersion) {
        SharedPreferences prefs = prefs(context);
        if (prefs.contains(KEY_DOWNLOAD_ID) || prefs.contains(KEY_PENDING_INSTALL)) {
            return;
        }
        File dir = context.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS);
        if (dir == null) {
            return;
        }
        File[] files = dir.listFiles();
        if (files == null) {
            return;
        }
        // Files are named for the release they contain, so after an update has
        // been installed the APK for the running version is the one the
        // installer just consumed. A pending rebuild of the same versionName
        // carries a fourth segment and does not match this prefix.
        String current = safeVersion(currentVersion);
        if (current.isEmpty()) {
            return;
        }
        String prefix = "cloink-" + current;
        for (File file : files) {
            String name = file.getName();
            if (name.endsWith(".apk")
                    && (name.equals(prefix + ".apk") || name.startsWith(prefix + "-"))) {
                deleteFile(file);
            }
        }
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static void clearDownload(Context context) {
        prefs(context).edit()
                .remove(KEY_DOWNLOAD_ID)
                .remove(KEY_VERSION)
                .remove(KEY_SHA256)
                .remove(KEY_DOWNLOAD_PATH)
                .apply();
    }

    private static void toast(Context context, int message) {
        runOnMainThread(() -> Toast.makeText(context, message, Toast.LENGTH_LONG).show());
    }

    private static void runOnMainThread(Runnable action) {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            action.run();
            return;
        }
        new Handler(Looper.getMainLooper()).post(action);
    }

    private static String sha256(File file) {
        try (InputStream input = new FileInputStream(file)) {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = input.read(buffer)) != -1) {
                digest.update(buffer, 0, read);
            }
            StringBuilder hex = new StringBuilder(digest.getDigestLength() * 2);
            for (byte value : digest.digest()) {
                hex.append(String.format("%02x", value));
            }
            return hex.toString();
        } catch (Exception e) {
            Log.w(LOGTAG, "Unable to hash update file", e);
            return "";
        }
    }

    static boolean isNewer(String available, String current) {
        return isNewer(available, current, 0);
    }

    static boolean isNewer(String available, String current, long currentVersionCode) {
        int[] availableParts = versionParts(available);
        int[] currentParts = versionParts(current);
        // Release metadata may carry a fourth build segment for a rebuild of the
        // same versionName. Compare it with the installed versionCode: a client
        // on the older build is prompted once, and the installed build then
        // matches the release instead of prompting in a loop.
        if (availableParts.length == 4 && currentParts.length == 3 &&
                availableParts[0] == currentParts[0] &&
                availableParts[1] == currentParts[1] &&
                availableParts[2] == currentParts[2]) {
            return availableParts[3] > currentVersionCode;
        }
        for (int i = 0; i < Math.max(availableParts.length, currentParts.length); i++) {
            int left = i < availableParts.length ? availableParts[i] : 0;
            int right = i < currentParts.length ? currentParts[i] : 0;
            if (left != right) {
                return left > right;
            }
        }
        return false;
    }

    private static int[] versionParts(String value) {
        String normalized = value == null ? "" : value.trim().replaceFirst("^[vV]", "");
        String core = normalized.split("[-+]", 2)[0];
        String[] parts = core.split("\\.");
        int[] parsed = new int[parts.length];
        for (int i = 0; i < parts.length; i++) {
            try {
                parsed[i] = Integer.parseInt(parts[i]);
            } catch (NumberFormatException ignored) {
                parsed[i] = 0;
            }
        }
        return parsed;
    }
}
