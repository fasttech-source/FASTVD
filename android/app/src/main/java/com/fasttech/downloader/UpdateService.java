package com.fasttech.downloader;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.Context;
import android.content.Intent;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.PowerManager;

public final class UpdateService extends Service {
    private static final String CHANNEL = "fast_updates";
    private static final int NOTIFICATION = 2;
    // Main-thread state shared by app and engine updates.
    private static int transfers;
    private static UpdateService running;
    private PowerManager.WakeLock wakeLock;

    static void begin(Context context) {
        if (++transfers != 1) return;
        try {
            context.startForegroundService(new Intent(context, UpdateService.class));
        } catch (RuntimeException error) {
            DownloadController.get(context).diagnosticFailure("Could not keep the update running in background", error);
        }
    }

    static void end() {
        new Handler(Looper.getMainLooper()).post(() -> {
            if (--transfers == 0 && running != null) running.stopSelf();
        });
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        running = this;
        LocaleText locale = new LocaleText(this);
        NotificationManager manager = getSystemService(NotificationManager.class);
        manager.createNotificationChannel(new NotificationChannel(CHANNEL,
            locale.text("update.title"), NotificationManager.IMPORTANCE_LOW));
        PendingIntent open = PendingIntent.getActivity(this, NOTIFICATION,
            new Intent(this, MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP | Intent.FLAG_ACTIVITY_SINGLE_TOP),
            PendingIntent.FLAG_IMMUTABLE);
        startForeground(NOTIFICATION, new Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(locale.text("status.downloading"))
            .setProgress(0, 0, true)
            .setOngoing(true)
            .setContentIntent(open)
            .build());
        if (transfers == 0) stopSelf(startId);
        else if (wakeLock == null) {
            PowerManager power = getSystemService(PowerManager.class);
            wakeLock = power.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "FAST:update");
            wakeLock.acquire(2 * 60 * 60 * 1000L);
        }
        return START_NOT_STICKY;
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    @Override public void onDestroy() {
        if (running == this) running = null;
        if (wakeLock != null && wakeLock.isHeld()) wakeLock.release();
        super.onDestroy();
    }
}
