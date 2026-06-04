package com.jippytalk.SecureFileTransfer.Crypto;

import android.util.Base64;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;

/**
 * Thin wrappers around {@link MessageDigest} for the two hash use cases
 * required by the SOW (§ Functional Requirements — Chunk Hashing Module
 * + SHA-256 Engine):
 *
 * <ul>
 *   <li>{@link #hashBytes(byte[])} — per-chunk integrity hash, embedded
 *       in the chunk manifest so the receiver detects per-chunk
 *       tampering even before AES-GCM auth.</li>
 *   <li>{@link #createIncremental()} — running file-level hash; sender
 *       feeds each plaintext chunk into it during streaming, then the
 *       final digest goes into the metadata's {@code sha256} field.</li>
 * </ul>
 *
 * <p>Returned digests are always 32 bytes ({@link
 * CryptoConstants#HASH_LENGTH_BYTES}).
 */
public final class Sha256Hasher {

    private Sha256Hasher() { /* static utility */ }

    /** Hashes a byte array in one shot. */
    public static byte[] hashBytes(byte[] data) {
        return digest().digest(data);
    }

    /** Hashes an entire stream — convenience for tests / file integrity. */
    public static byte[] hashStream(InputStream in) throws IOException {
        MessageDigest md = digest();
        byte[] buf = new byte[8192];
        int n;
        while ((n = in.read(buf)) != -1) {
            md.update(buf, 0, n);
        }
        return md.digest();
    }

    /**
     * Returns a fresh {@link MessageDigest} the caller can feed plaintext
     * chunks into via {@link MessageDigest#update(byte[], int, int)}, then
     * call {@link MessageDigest#digest()} once the file is fully read.
     */
    public static MessageDigest createIncremental() {
        return digest();
    }

    /** Base64 (NO_WRAP) representation — what we store in the metadata JSON. */
    public static String toBase64(byte[] hash) {
        return Base64.encodeToString(hash, Base64.NO_WRAP);
    }

    /** Inverse of {@link #toBase64}. */
    public static byte[] fromBase64(String base64) {
        return Base64.decode(base64, Base64.NO_WRAP);
    }

    private static MessageDigest digest() {
        try {
            return MessageDigest.getInstance(CryptoConstants.HASH_ALGORITHM);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(
                    CryptoConstants.HASH_ALGORITHM + " unavailable", e);
        }
    }
}
