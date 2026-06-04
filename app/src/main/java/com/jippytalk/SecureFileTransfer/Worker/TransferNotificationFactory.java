package com.jippytalk.SecureFileTransfer.Worker;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.content.Context;
import android.os.Build;

import androidx.core.app.NotificationCompat;
import androidx.work.ForegroundInfo;

import com.jippytalk.R;

/**
 * Builds the {@link ForegroundInfo} the upload + download workers expose
 * via {@code setForegroundAsync()} so WorkManager can promote the worker
 * to a Foreground Service. The SOW (§ Background Restrictions, § NFR
 * Reliability) requires uploads and downloads to keep running through
 * Doze and app-background, which on Android 12+ only happens with a
 * persistent notification.
 */
public final class TransferNotificationFactory {

    public static final String CHANNEL_ID   = "sft_transfers";
    public static final String CHANNEL_NAME = "Secure file transfers";

    public static final int    NOTIF_ID_UPLOAD_BASE   = 9000;
    public static final int    NOTIF_ID_DOWNLOAD_BASE = 9100;

    private TransferNotificationFactory() { /* static */ }

    public static ForegroundInfo buildUploadForegroundInfo(Context ctx,
                                                           String messageId,
                                                           int progressPercent) {
        ensureChannel(ctx);
        Notification n = baseBuilder(ctx, "Encrypting and uploading", messageId, progressPercent).build();
        return new ForegroundInfo(notifIdFor(NOTIF_ID_UPLOAD_BASE, messageId), n,
                requiredServiceType());
    }

    public static ForegroundInfo buildDownloadForegroundInfo(Context ctx,
                                                             String messageId,
                                                             int progressPercent) {
        ensureChannel(ctx);
        Notification n = baseBuilder(ctx, "Downloading and decrypting", messageId, progressPercent).build();
        return new ForegroundInfo(notifIdFor(NOTIF_ID_DOWNLOAD_BASE, messageId), n,
                requiredServiceType());
    }

    // -------------------- helpers ---------------------

    private static NotificationCompat.Builder baseBuilder(Context ctx,
                                                          String title,
                                                          String messageId,
                                                          int progress) {
        return new NotificationCompat.Builder(ctx, CHANNEL_ID)
                .setContentTitle(title)
                .setContentText("ID " + shortId(messageId))
                .setSmallIcon(R.drawable.ic_launcher_foreground)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setProgress(100, Math.max(0, Math.min(100, progress)),
                             progress < 0)
                .setPriority(NotificationCompat.PRIORITY_LOW);
    }

    private static String shortId(String messageId) {
        return messageId == null || messageId.length() < 8
                ? String.valueOf(messageId)
                : messageId.substring(0, 8);
    }

    private static int notifIdFor(int base, String messageId) {
        // Mix the messageId hash so concurrent transfers don't share an
        // id (otherwise the second one would replace the first's notif).
        return base + Math.abs(messageId.hashCode() % 1000);
    }

    private static int requiredServiceType() {
        // Android 14+ wants foregroundServiceType declared; we use
        // dataSync for SFT (no UI / location / mic involvement). The
        // permission FOREGROUND_SERVICE_DATA_SYNC is already in the
        // manifest.
        if (Build.VERSION.SDK_INT >= 34 /* Build.VERSION_CODES.UPSIDE_DOWN_CAKE */) {
            return android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC;
        }
        return 0;
    }

    private static void ensureChannel(Context ctx) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return;
        NotificationManager nm = ctx.getSystemService(NotificationManager.class);
        if (nm == null) return;
        NotificationChannel existing = nm.getNotificationChannel(CHANNEL_ID);
        if (existing != null) return;
        NotificationChannel c = new NotificationChannel(
                CHANNEL_ID, CHANNEL_NAME, NotificationManager.IMPORTANCE_LOW);
        c.setDescription("Ongoing encrypted file transfers");
        c.setShowBadge(false);
        nm.createNotificationChannel(c);
    }
}
