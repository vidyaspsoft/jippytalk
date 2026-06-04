package com.jippytalk.SecureFileTransfer;

/**
 * UI-facing progress + lifecycle callback for one transfer (upload or
 * download). Implementations are typically wired up by the activity that
 * shows the chat row, then unregistered in {@code onDestroy()}.
 *
 * <p>All callbacks are delivered on the thread the engine happens to be
 * running on — UI implementations must hop to the main thread before
 * touching views (e.g. {@code activity.runOnUiThread(...)}).
 */
public interface TransferProgressListener {

    /**
     * Coarse lifecycle states surfaced to the UI. The internal
     * {@link com.jippytalk.SecureFileTransfer.Storage.TransferStatus}
     * codes are richer, but for binding to a progress pill those three
     * shapes are enough.
     */
    enum Phase {
        QUEUED,         // row inserted, worker scheduled but not running
        IN_PROGRESS,    // bytes are flowing
        COMPLETED,      // success, file sent / available locally
        FAILED,         // unrecoverable; show retry icon
        CANCELLED       // user-cancelled
    }

    /**
     * @param messageId         transfer id (matches the row)
     * @param bytesProcessed    plaintext bytes encrypted / decrypted so far
     * @param totalBytes        plaintext file size; -1 if unknown
     * @param percent           0..100, throttled to changes ≥ 1%
     */
    default void onProgress(String messageId,
                            long bytesProcessed,
                            long totalBytes,
                            int percent) {}

    /**
     * Phase transition. Use this to flip retry icon / spinner / open
     * affordance in the UI.
     */
    default void onPhaseChanged(String messageId, Phase phase, String errorMessage) {}

    /**
     * Fired by the receiver pipeline once the encrypted thumbnail bytes
     * have been downloaded + decrypted to a local cache file. The chat
     * layer typically writes this path into the message row's
     * {@code local_thumbnail_path} column so the chat list can render
     * the preview via Glide.
     *
     * <p>Best-effort — not every message has a thumbnail, so callers
     * cannot assume this fires for every transfer.
     */
    default void onThumbnailReady(String messageId, String localThumbnailPath) {}
}

