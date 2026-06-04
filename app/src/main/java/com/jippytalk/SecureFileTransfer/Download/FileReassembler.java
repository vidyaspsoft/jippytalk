package com.jippytalk.SecureFileTransfer.Download;

import android.util.Log;

import com.jippytalk.Extras;
import com.jippytalk.SecureFileTransfer.Chunk.ChunkEntry;
import com.jippytalk.SecureFileTransfer.Crypto.AesGcmKey;
import com.jippytalk.SecureFileTransfer.Crypto.CryptoConstants;
import com.jippytalk.SecureFileTransfer.Crypto.IVDerivationEngine;
import com.jippytalk.SecureFileTransfer.Crypto.Sha256Hasher;
import com.jippytalk.SecureFileTransfer.Crypto.StreamingChunkCryptor;
import com.jippytalk.SecureFileTransfer.Metadata.TransferMetadata;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Decrypts and stitches chunks back into the original file. The chunks
 * arrive in order from {@link ChunkDownloadManager}; this class:
 *
 * <ol>
 *   <li>Derives the same per-chunk IV the sender used (XOR or HMAC).</li>
 *   <li>Runs AES-GCM decrypt — auth tag verification gives us tamper
 *       detection per chunk.</li>
 *   <li>Verifies the plaintext SHA-256 against the manifest entry.</li>
 *   <li>Updates a running file-level SHA-256 and compares against
 *       {@code metadata.file_sha256_b64} at the end.</li>
 *   <li>Streams plaintext into the destination file as we go — never
 *       holds more than one chunk's worth of plaintext in memory.</li>
 * </ol>
 *
 * <p>The output is written to a {@code .partial} file, then atomically
 * renamed to the final name only if every check passes — half-decrypted
 * artefacts never get exposed to the secure viewer.
 */
public final class FileReassembler {

    /** Pluggable so the upload worker can supply ciphertext from any source. */
    public interface CiphertextSource {
        /**
         * @param chunkIndex 0-indexed
         * @return ciphertext bytes for this chunk (length must match the
         *         metadata's {@code ciphertext_size})
         */
        byte[] fetch(long chunkIndex) throws IOException;
    }

    private FileReassembler() { /* static utility */ }

    /**
     * Decrypts the whole file.
     *
     * @param meta        decrypted metadata
     * @param key         per-file AES-256 key (recovered from
     *                    {@code meta.key_b64})
     * @param baseIv      12-byte file-wide base IV (recovered from
     *                    {@code meta.base_iv_b64})
     * @param destFile    final on-disk location for the plaintext file
     * @param source      delivers ciphertext for each chunk index
     * @param cancelFlag  set to true to abort partway; the .partial file
     *                    is deleted in that case
     * @return true on success, false on cancellation
     * @throws IOException on I/O failure
     * @throws StreamingChunkCryptor.GeneralCryptoFailure on tampering
     *         (auth tag mismatch) or malformed ciphertext
     * @throws IntegrityFailure on per-chunk or whole-file hash mismatch
     */
    public static boolean reassemble(TransferMetadata meta,
                                     AesGcmKey key,
                                     byte[] baseIv,
                                     File destFile,
                                     CiphertextSource source,
                                     AtomicBoolean cancelFlag) throws IOException {

        File partial = new File(destFile.getAbsolutePath() + ".partial");
        if (partial.exists() && !partial.delete()) {
            Log.e(Extras.LOG_MESSAGE, "Could not remove stale partial file: " + partial);
        }

        MessageDigest fileHash = Sha256Hasher.createIncremental();

        try (FileOutputStream out = new FileOutputStream(partial)) {
            for (ChunkEntry entry : meta.getChunks()) {
                if (cancelFlag != null && cancelFlag.get()) {
                    safeDelete(partial);
                    return false;
                }

                byte[] ciphertext = source.fetch(entry.getIndex());
                if (ciphertext == null
                        || ciphertext.length != entry.getCiphertextSize()) {
                    throw new IOException("Chunk " + entry.getIndex()
                            + " ciphertext size mismatch (expected "
                            + entry.getCiphertextSize()
                            + ", got " + (ciphertext == null ? -1 : ciphertext.length) + ")");
                }

                byte[] derivedIv = derive(baseIv, entry.getIndex(), meta.getIvDerivation());
                byte[] plaintext = StreamingChunkCryptor.decryptChunk(ciphertext, key, derivedIv);

                // Per-chunk plaintext hash — second integrity layer beyond GCM auth.
                byte[] computed = Sha256Hasher.hashBytes(plaintext);
                if (!Arrays.equals(computed, entry.getPlaintextSha256())) {
                    throw new IntegrityFailure(
                            "Chunk " + entry.getIndex() + " plaintext SHA-256 mismatch");
                }

                fileHash.update(plaintext);
                out.write(plaintext);
            }
            out.flush();
        }

        // Final whole-file hash check.
        byte[] expectedFileHash = Sha256Hasher.fromBase64(meta.getFileSha256B64());
        byte[] computedFileHash = fileHash.digest();
        if (!Arrays.equals(expectedFileHash, computedFileHash)) {
            safeDelete(partial);
            throw new IntegrityFailure("Whole-file SHA-256 mismatch");
        }

        // Atomic rename to the final destination.
        if (destFile.exists() && !destFile.delete()) {
            Log.e(Extras.LOG_MESSAGE, "Could not remove existing dest file: " + destFile);
        }
        if (!partial.renameTo(destFile)) {
            throw new IOException("Failed to rename " + partial + " → " + destFile);
        }
        return true;
    }

    // -------------------- helpers ---------------------

    private static byte[] derive(byte[] baseIv, long index, String scheme) {
        switch (scheme) {
            case CryptoConstants.IV_DERIVATION_XOR:
                return IVDerivationEngine.deriveIvXor(baseIv, index);
            case CryptoConstants.IV_DERIVATION_HMAC:
                return IVDerivationEngine.deriveIvHmac(baseIv, index);
            default:
                throw new IllegalArgumentException(
                        "Unknown IV derivation scheme: " + scheme);
        }
    }

    private static void safeDelete(File f) {
        try { if (f.exists()) f.delete(); } catch (Exception ignored) {}
    }

    /** Thrown when a per-chunk or whole-file plaintext hash check fails. */
    public static final class IntegrityFailure extends IOException {
        public IntegrityFailure(String msg) { super(msg); }
    }
}
