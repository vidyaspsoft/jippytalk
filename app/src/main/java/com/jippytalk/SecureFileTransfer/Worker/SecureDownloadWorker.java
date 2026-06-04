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
 * Mirror of {@link SecureUploadWorker} for the receiver side.
 */
public final class SecureDownloadWorker extends Worker {

    public static final String KEY_MESSAGE_ID = "message_id";

    public SecureDownloadWorker(@NonNull Context context, @NonNull WorkerParameters params) {
        super(context, params);
    }

    @NonNull
    @Override
    public Result doWork() {
        String messageId = getInputData().getString(KEY_MESSAGE_ID);
        if (messageId == null || messageId.isEmpty()) {
            Log.e(Extras.LOG_MESSAGE, "SecureDownloadWorker: missing message_id");
            return Result.failure();
        }

        try {
            setForegroundAsync(TransferNotificationFactory
                    .buildDownloadForegroundInfo(getApplicationContext(), messageId, 0))
                    .get();
        } catch (Throwable t) {
            Log.w(Extras.LOG_MESSAGE,
                    "SecureDownloadWorker: setForegroundAsync failed: " + t.getMessage());
        }

        if (getRunAttemptCount() >= SecureFileTransferEngine.MAX_WORKER_RETRIES) {
            Log.e(Extras.LOG_MESSAGE,
                    "SecureDownloadWorker: retry budget exhausted for " + messageId);
            return Result.failure();
        }

        try {
            SecureFileTransferEngine engine =
                    SecureFileTransferEngine.getInstance(getApplicationContext());
            engine.runDownload(messageId);
            return Result.success(new Data.Builder()
                    .putString(KEY_MESSAGE_ID, messageId)
                    .build());

        } catch (SecureFileTransferEngine.RetryableFailure r) {
            Log.e(Extras.LOG_MESSAGE,
                    "SecureDownloadWorker retryable failure for " + messageId
                            + " (attempt " + (getRunAttemptCount() + 1) + "/"
                            + SecureFileTransferEngine.MAX_WORKER_RETRIES + "): "
                            + r.getMessage());
            return Result.retry();

        } catch (Exception e) {
            Log.e(Extras.LOG_MESSAGE,
                    "SecureDownloadWorker terminal failure for " + messageId + ": " + e.getMessage());
            return Result.failure();
        }
    }
}
