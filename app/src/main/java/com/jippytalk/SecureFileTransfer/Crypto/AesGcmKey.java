package com.jippytalk.SecureFileTransfer.Crypto;

import android.util.Base64;

import java.security.SecureRandom;
import java.util.Arrays;

/**
 * Holder for the per-file AES-256 key.
 *
 * <p>Lives <em>only in RAM</em> from creation up to the moment the metadata
 * has been Signal-encrypted and handed off to the receiver. Call
 * {@link #zeroize()} after use to scrub the key bytes — the SOW
 * (§ Encryption Engine) explicitly requires zeroization.
 *
 * <p>Not thread-safe; the field is mutated in place by {@link #zeroize()}.
 */
public final class AesGcmKey {

    private final byte[] keyBytes;

    private AesGcmKey(byte[] keyBytes) {
        if (keyBytes == null || keyBytes.length != CryptoConstants.AES_KEY_LENGTH_BYTES) {
            throw new IllegalArgumentException(
                    "AES-256 key must be " + CryptoConstants.AES_KEY_LENGTH_BYTES + " bytes");
        }
        this.keyBytes = keyBytes;
    }

    /** Generates a fresh AES-256 key from a CSPRNG. */
    public static AesGcmKey generate() {
        byte[] k = new byte[CryptoConstants.AES_KEY_LENGTH_BYTES];
        new SecureRandom().nextBytes(k);
        return new AesGcmKey(k);
    }

    /** Wraps an existing 32-byte key (e.g. recovered from decrypted metadata). */
    public static AesGcmKey wrap(byte[] keyBytes) {
        // Defensive copy so external callers can't mutate the live key.
        return new AesGcmKey(Arrays.copyOf(keyBytes, keyBytes.length));
    }

    /** Decodes a Base64 (NO_WRAP) representation. */
    public static AesGcmKey fromBase64(String base64) {
        return wrap(Base64.decode(base64, Base64.NO_WRAP));
    }

    /**
     * Returns the raw key bytes for use with {@code SecretKeySpec}.
     *
     * <p><b>Do not</b> retain or copy this array; treat it as a read-only
     * loan that becomes invalid once {@link #zeroize()} runs.
     */
    public byte[] getRaw() {
        return keyBytes;
    }

    /** Base64 (NO_WRAP) representation — safe to put into the metadata JSON. */
    public String toBase64() {
        return Base64.encodeToString(keyBytes, Base64.NO_WRAP);
    }

    /**
     * Overwrites the in-memory key bytes with zeros. After calling this,
     * any further encrypt/decrypt with this key will produce garbage.
     */
    public void zeroize() {
        Arrays.fill(keyBytes, (byte) 0);
    }
}
