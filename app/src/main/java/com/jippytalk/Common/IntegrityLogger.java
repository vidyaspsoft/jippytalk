package com.jippytalk.Common;

import android.util.Log;

import com.jippytalk.Extras;

/**
 * IntegrityLogger — human-readable, step-by-step logging for the end-to-end
 * file-integrity (SHA-256) feature, designed to be shown to the client live.
 *
 * Everything is logged under ONE tag ({@code JippyTalkIntegrity}) so a single
 * logcat filter tells the whole story in order:
 *
 * <pre>
 *   adb logcat -s JippyTalkIntegrity
 * </pre>
 *
 * Sender prints STEP 1/2 → 2/2, receiver prints STEP 1/4 → 4/4, ending in a
 * clear ✅ MATCH / ❌ MISMATCH verdict.
 */
public final class IntegrityLogger {

    private static final String T = Extras.LOG_INTEGRITY;

    private IntegrityLogger() {}

    // ----------------------------- Sender -----------------------------

    /** STEP 1/2 — sender hashes the ORIGINAL file before it is encrypted. */
    public static void senderHashed(String fileName, long plaintextBytes, String sha256) {
        Log.e(T, "╔══════════ FILE INTEGRITY · SENDER · STEP 1/2 ══════════╗");
        Log.e(T, "  Hash the ORIGINAL file BEFORE encryption (SHA-256)");
        Log.e(T, "  File     : " + fileName);
        Log.e(T, "  Size     : " + plaintextBytes + " bytes (plaintext)");
        Log.e(T, "  SHA-256  : " + sha256);
        Log.e(T, "╚════════════════════════════════════════════════════════╝");
    }

    /** STEP 2/2 — sender ships that SHA-256 to the receiver inside the message. */
    public static void senderShipped(String receiverId, String sha256) {
        Log.e(T, "╔══════════ FILE INTEGRITY · SENDER · STEP 2/2 ══════════╗");
        Log.e(T, "  Encrypted file uploaded to S3 → now send its SHA-256");
        Log.e(T, "  To       : " + receiverId);
        Log.e(T, "  SHA-256  : " + sha256);
        Log.e(T, "╚════════════════════════════════════════════════════════╝");
    }

    // ---------------------------- Receiver ----------------------------

    /** STEP 1/4 — receiver gets the expected SHA-256 alongside the message. */
    public static void receiverReceived(String messageId, String fileName, String expectedSha256) {
        Log.e(T, "╔═════════ FILE INTEGRITY · RECEIVER · STEP 1/4 ═════════╗");
        Log.e(T, "  Received the expected SHA-256 with the message");
        Log.e(T, "  MessageId: " + messageId);
        Log.e(T, "  File     : " + fileName);
        Log.e(T, "  Expected : " + expectedSha256);
        Log.e(T, "╚════════════════════════════════════════════════════════╝");
    }

    /** STEP 2/4 — encrypted bytes pulled from S3. */
    public static void receiverDownloaded(String messageId, long cipherBytes) {
        Log.e(T, "╔═════════ FILE INTEGRITY · RECEIVER · STEP 2/4 ═════════╗");
        Log.e(T, "  Downloaded the ENCRYPTED file from S3");
        Log.e(T, "  MessageId : " + messageId);
        Log.e(T, "  Ciphertext: " + cipherBytes + " bytes");
        Log.e(T, "╚════════════════════════════════════════════════════════╝");
    }

    /** STEP 3/4 — file decrypted back to plaintext. */
    public static void receiverDecrypted(String messageId, long plaintextBytes) {
        Log.e(T, "╔═════════ FILE INTEGRITY · RECEIVER · STEP 3/4 ═════════╗");
        Log.e(T, "  Decrypted the file (AES-256-GCM)");
        Log.e(T, "  MessageId: " + messageId);
        Log.e(T, "  Plaintext: " + plaintextBytes + " bytes");
        Log.e(T, "╚════════════════════════════════════════════════════════╝");
    }

    /** STEP 4/4 — verdict when the recomputed hash equals the expected one. */
    public static void verifyMatch(String messageId, String expected, String actual) {
        Log.e(T, "╔═════════ FILE INTEGRITY · RECEIVER · STEP 4/4 ═════════╗");
        Log.e(T, "  Recompute SHA-256 of the decrypted file & compare");
        Log.e(T, "  Expected : " + expected);
        Log.e(T, "  Actual   : " + actual);
        Log.e(T, "  RESULT   : ✅ MATCH — file is authentic & untampered");
        Log.e(T, "╚════════════════════════════════════════════════════════╝");
    }

    /** STEP 4/4 — verdict when the hashes differ (corruption / tampering). */
    public static void verifyMismatch(String messageId, String expected, String actual) {
        Log.e(T, "╔═════════ FILE INTEGRITY · RECEIVER · STEP 4/4 ═════════╗");
        Log.e(T, "  Recompute SHA-256 of the decrypted file & compare");
        Log.e(T, "  Expected : " + expected);
        Log.e(T, "  Actual   : " + actual);
        Log.e(T, "  RESULT   : ❌ MISMATCH — file corrupted/tampered → REJECTED");
        Log.e(T, "╚════════════════════════════════════════════════════════╝");
    }

    /** Logged when no expected hash is present (legacy / in-flight message). */
    public static void skipped(String messageId, String reason) {
        Log.e(T, "╔═════════ FILE INTEGRITY · RECEIVER · SKIPPED ══════════╗");
        Log.e(T, "  MessageId: " + messageId);
        Log.e(T, "  Reason   : " + reason);
        Log.e(T, "╚════════════════════════════════════════════════════════╝");
    }
}
