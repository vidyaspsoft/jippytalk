package com.jippytalk.SecureFileTransfer.Crypto;

import javax.crypto.Cipher;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;

/**
 * Encrypts / decrypts a single file chunk using AES-256-GCM with a
 * derived IV. Memory cost is O(chunk size) — the SOW explicitly forbids
 * loading whole files into RAM, so callers feed chunks one at a time.
 *
 * <p>Output format: ciphertext || GCM-tag (the 16-byte tag is appended by
 * the JCE Cipher implementation, not stored separately — receiver does the
 * same call shape and the tag is verified automatically).
 *
 * <p>This class is intentionally stateless. Each call constructs a fresh
 * {@link Cipher} so concurrent callers can't interfere with each other.
 */
public final class StreamingChunkCryptor {

    private StreamingChunkCryptor() { /* static utility */ }

    /**
     * Encrypts one chunk and returns ciphertext + authentication tag.
     *
     * @param plaintext   the raw chunk bytes
     * @param key         the per-file AES-256 key
     * @param derivedIv   the per-chunk 12-byte IV from
     *                    {@link IVDerivationEngine}
     * @return {@code ciphertext || tag} (length = plaintext.length +
     *         {@link CryptoConstants#GCM_TAG_LENGTH_BYTES})
     */
    public static byte[] encryptChunk(byte[] plaintext, AesGcmKey key, byte[] derivedIv) {
        try {
            Cipher cipher = Cipher.getInstance(CryptoConstants.AES_GCM_TRANSFORMATION);
            cipher.init(
                    Cipher.ENCRYPT_MODE,
                    new SecretKeySpec(key.getRaw(), CryptoConstants.AES_KEY_ALGORITHM),
                    new GCMParameterSpec(CryptoConstants.GCM_TAG_LENGTH_BITS, derivedIv));
            return cipher.doFinal(plaintext);
        } catch (GeneralCryptoFailure passthrough) {
            throw passthrough;
        } catch (Exception e) {
            throw new GeneralCryptoFailure("AES-GCM encrypt failed", e);
        }
    }

    /**
     * Decrypts one chunk. The GCM auth tag is verified inside
     * {@link Cipher#doFinal} — if the ciphertext was tampered with, this
     * throws {@link GeneralCryptoFailure} (wrapping
     * {@code AEADBadTagException}).
     *
     * @param ciphertext   {@code ciphertext || tag} — length must be at
     *                     least {@link CryptoConstants#GCM_TAG_LENGTH_BYTES}
     * @param key          per-file AES-256 key
     * @param derivedIv    same 12-byte IV the sender used for this chunk
     */
    public static byte[] decryptChunk(byte[] ciphertext, AesGcmKey key, byte[] derivedIv) {
        if (ciphertext == null
                || ciphertext.length < CryptoConstants.GCM_TAG_LENGTH_BYTES) {
            throw new GeneralCryptoFailure("ciphertext too short for AES-GCM");
        }
        try {
            Cipher cipher = Cipher.getInstance(CryptoConstants.AES_GCM_TRANSFORMATION);
            cipher.init(
                    Cipher.DECRYPT_MODE,
                    new SecretKeySpec(key.getRaw(), CryptoConstants.AES_KEY_ALGORITHM),
                    new GCMParameterSpec(CryptoConstants.GCM_TAG_LENGTH_BITS, derivedIv));
            return cipher.doFinal(ciphertext);
        } catch (Exception e) {
            // AEADBadTagException is a subtype — caller can inspect
            // getCause() if it needs to differentiate tampering vs config.
            throw new GeneralCryptoFailure("AES-GCM decrypt failed", e);
        }
    }

    /** Wrapped checked exception so callers don't have to declare 6 different ones. */
    public static final class GeneralCryptoFailure extends RuntimeException {
        public GeneralCryptoFailure(String message)              { super(message); }
        public GeneralCryptoFailure(String message, Throwable t) { super(message, t); }
    }
}
