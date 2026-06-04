package com.jippytalk.SecureFileTransfer.Storage;

/**
 * Lifecycle states for both uploads and downloads. Stored as an integer
 * column so SQL ordering / indexing is cheap.
 */
public final class TransferStatus {

    public static final int CREATED              = 0;   // row inserted, nothing started
    public static final int LOCAL_COPYING        = 1;   // copying picked URI into sent/
    public static final int ENCRYPTING           = 2;   // chunked encryption in progress
    public static final int PRESIGNING           = 3;   // backend round-trip for upload URLs
    public static final int UPLOADING            = 4;   // PUTting parts to S3
    public static final int FINALIZING           = 5;   // /complete call to backend
    public static final int SEALING_METADATA     = 6;   // Signal-encrypting metadata
    public static final int SENT                 = 7;   // metadata pushed via WS
    public static final int FAILED               = 100; // unrecoverable; show retry icon
    public static final int CANCELLED            = 101; // user cancelled
    public static final int ABORTED              = 102; // backend aborted multipart upload

    public static final int DL_CREATED           = 0;
    public static final int DL_DOWNLOADING       = 1;
    public static final int DL_DECRYPTING        = 2;
    public static final int DL_REASSEMBLING      = 3;
    public static final int DL_VERIFYING         = 4;
    public static final int DL_COMPLETE          = 5;
    public static final int DL_FAILED            = 100;
    public static final int DL_CANCELLED         = 101;

    private TransferStatus() {}
}
