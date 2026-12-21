package com.fasttech.downloader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Build;
import android.os.IBinder;
import android.os.PowerManager;
import android.os.SystemClock;

import org.json.JSONObject;

import java.text.NumberFormat;
import java.util.Locale;
import java.util.function.Consumer;

public final class DownloadService extends Service {
    private static final String CHANNEL = "fast_downloads";
    private static final int NOTIFICATION = 1;
    private static final long UPDATE_INTERVAL_MS = 1_000;
    private static final long MAX_WAKE_MS = 6 * 60 * 60 * 1_000L;
    private final Consumer<JSONObject> listener = this::refresh;
    private LocaleText localeText;
    private DownloadController downloads;
    private NotificationManager notifications;
    private PowerManager.WakeLock wakeLock;
    private PendingIntent openApp;
    private long lastUpdate;

    static boolean notificationsAllowed(Context context) {
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager == null || !manager.areNotificationsEnabled()) return false;
        NotificationChannel channel = manager.getNotificationChannel(CHANNEL);
        return channel == null || channel.getImportance() != NotificationManager.IMPORTANCE_NONE;
    }

    @Override public void onCreate() {
        super.onCreate();
        downloads = DownloadController.get(this);
        localeText = new LocaleText(this);
        notifications = getSystemService(NotificationManager.class);
        notifications.createNotificationChannel(new NotificationChannel(CHANNEL,
            localeText.text("notification.channel"), NotificationManager.IMPORTANCE_LOW));
        Intent show = new Intent(this, MainActivity.class)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP);
        openApp = PendingIntent.getActivity(this, 0, show, PendingIntent.FLAG_IMMUTABLE);
        PowerManager power = getSystemService(PowerManager.class);
        wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FAST:download");
        wakeLock.setReferenceCounted(false);
        downloads.observe(listener);
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        JSONObject status = downloads.notificationStatus();
        startForeground(NOTIFICATION, notification(status));
        refresh(status);
        return START_NOT_STICKY;
    }

    private void refresh(JSONObject event) {
        if (!downloads.hasJob() || !downloads.background()) {
            updateWakeLock(false);
            stopForeground(STOP_FOREGROUND_REMOVE);
            stopSelf();
            return;
        }
        if (!"download".equals(event.optString("type")) && !"backgroundPolicy".equals(event.optString("type"))
            && event.has("type")) return;
        JSONObject status = downloads.notificationStatus();
        updateWakeLock(status.optBoolean("active"));
        long now = SystemClock.elapsedRealtime();
        if ("download".equals(event.optString("phase")) && now - lastUpdate < UPDATE_INTERVAL_MS) return;
        notifications.notify(NOTIFICATION, notification(status));
        lastUpdate = now;
    }

    private void updateWakeLock(boolean active) {
        if (active && !wakeLock.isHeld()) wakeLock.acquire(MAX_WAKE_MS);
        if (!active && wakeLock.isHeld()) wakeLock.release();
    }

    private Notification notification(JSONObject status) {
        int percent = status.optInt("progress");
        boolean indeterminate = status.optBoolean("indeterminate");
        boolean transferring = "download".equals(status.optString("phase"));
        Locale locale = Locale.forLanguageTag(localeText.language());
        String title = transferring ? localeText.text("status.downloading")
            : status.has("count") ? localeText.text("notification.multiple", "count", status.optInt("count"))
            : localeText.message(status.optString("message", "Preparing download…"));
        String text = indeterminate ? localeText.text("notification.estimating")
            : localeText.text("notification.percent", "percent", NumberFormat.getPercentInstance(locale).format(percent / 100.0));
        double bytes = status.optDouble("downloadedBytes", 0);
        double total = status.optDouble("totalBytes", 0);
        if (total > 0) {
            String totalText = formatBytes(total, locale);
            if (status.optBoolean("sizeEstimated")) totalText = localeText.text("format.sizeEstimated", "size", totalText);
            text = localeText.text("format.progressSize", "downloaded", formatBytes(bytes, locale), "total", totalText);
        } else if (bytes > 0) text = localeText.text("format.progressSizeUnknown", "downloaded", formatBytes(bytes, locale));
        double speed = status.optDouble("bytesPerSecond", 0);
        if (speed > 0 && Double.isFinite(speed)) text += " · " + localeText.text("format.speed", "size", formatBytes(speed, locale));
        Notification.Builder builder = new Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(title)
            .setContentText(text)
            .setProgress(100, percent, indeterminate)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setVisibility(Notification.VISIBILITY_PRIVATE)
            .setOnlyAlertOnce(true)
            .setOngoing(true)
            .setContentIntent(openApp);
        if (Build.VERSION.SDK_INT >= 31) builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE);
        return builder.build();
    }

    private String formatBytes(double bytes, Locale locale) {
        String[] units = {"byte", "kilobyte", "megabyte", "gigabyte", "terabyte"};
        int unit = 0;
        while (bytes >= 1000 && unit < units.length - 1) {
            bytes /= 1000;
            unit++;
        }
        NumberFormat format = NumberFormat.getNumberInstance(locale);
        format.setMaximumFractionDigits(2);
        return localeText.text("format.size", "value", format.format(bytes), "unit", localeText.text("unit." + units[unit]));
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        downloads.unobserve(listener);
        updateWakeLock(false);
        super.onDestroy();
    }
}
