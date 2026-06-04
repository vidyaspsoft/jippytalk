package com.jippytalk.SecureFileTransfer.Worker;

import android.content.Context;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.work.Data;
import androidx.work.Worker;
import androidx.work.WorkerParameters;

import com.jippytalk.Extras;
import com.jippytalk.SecureFileTransfer.SecureFileTransferEngine;

/**
 * WorkManager-backed upload worker. Survives app kill, runs as a
 * Foreground Service via {@code setForegroundAsync()}, and caps retries
 * at {@link SecureFileTransferEngine#MAX_WORKER_RETRIES} so a permanently
 * broken transfer doesn't loop forever.
 */
public final class SecureUploadWorker extends Worker {

    public static final String KEY_MESSAGE_ID = "message_id";

    public SecureUploadWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        String messageId = getInputData().getString(KEY_MESSAGE_ID);
        if (messageId == null || messageId.isEmpty()) {
            Log.e(Extras.LOG_MESSAGE, "SecureUploadWorker: missing message_id");
            return Result.failure();
        }

        // Promote to foreground so Doze + battery optimisation don't kill
        // long uploads. Initial progress = 0; the engine doesn't push
        // progress directly into the notification (would require
        // setForegroundAsync per-update), but the chat UI listener does.
        try {
            setForegroundAsync(TransferNotificationFactory
                    .buildUploadForegroundInfo(getApplicationContext(), messageId, 0))
                    .get();
        } catch (Throwable t) {
            // Non-fatal — older devices / restricted backgrounds may
            // refuse FGS promotion; the worker still runs as a regular
            // background job and may be killed on Doze.
            Log.w(Extras.LOG_MESSAGE,
                    "SecureUploadWorker: setForegroundAsync failed: " + t.getMessage());
        }

        // Cap retries — after MAX_WORKER_RETRIES, give up so the user
        // sees a "tap to retry" rather than the worker spinning forever.
        if (getRunAttemptCount() >= SecureFileTransferEngine.MAX_WORKER_RETRIES) {
            Log.e(Extras.LOG_MESSAGE,
                    "SecureUploadWorker: retry budget exhausted for " + messageId);
            return Result.failure();
        }

        try {
            SecureFileTransferEngine engine =
                    SecureFileTransferEngine.getInstance(getApplicationContext());
            engine.runUpload(messageId);
            return Result.success(new Data.Builder()
                    .putString(KEY_MESSAGE_ID, messageId)
                    .build());

        } catch (SecureFileTransferEngine.RetryableFailure r) {
            Log.e(Extras.LOG_MESSAGE,
                    "SecureUploadWorker retryable failure for " + messageId
                            + " (attempt " + (getRunAttemptCount() + 1) + "/"
                            + SecureFileTransferEngine.MAX_WORKER_RETRIES + "): "
                            + r.getMessage());
            return Result.retry();

        } catch (Exception e) {
            Log.e(Extras.LOG_MESSAGE,
                    "SecureUploadWorker terminal failure for " + messageId + ": " + e.getMessage());
            return Result.failure();
        }
    }
}
