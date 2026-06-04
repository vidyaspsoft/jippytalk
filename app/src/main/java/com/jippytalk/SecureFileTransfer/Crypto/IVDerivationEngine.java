package com.jippytalk.SecureFileTransfer.Crypto;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.security.NoSuchAlgorithmException;
import java.security.SecureRandom;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * IVDerivationEngine — produces a deterministic 12-byte IV for chunk index
 * {@code i} from a single 12-byte base IV that's generated once per file.
 *
 * <p>The SOW (§ Encryption Architecture) requires per-chunk IVs that are:
 * <ul>
 *   <li><b>Deterministic</b> — sender and receiver derive the same value
 *       independently from the base IV in the metadata.</li>
 *   <li><b>Unique</b> — same (key, IV) must never encrypt different
 *       plaintexts under AES-GCM, otherwise GCM is catastrophically broken.</li>
 *   <li><b>Reproducible across language runtimes</b> — bytes are big-endian
 *       and the algorithms are standard.</li>
 * </ul>
 *
 * <p>Two schemes are supported, both spelled out in the SOW:
 * <ol>
 *   <li>{@link #deriveIvXor(byte[], long)} — fast: {@code IV = baseIV XOR
 *       big-endian(index)} padded into 12 bytes. Constant-time, no allocation
 *       beyond the result. Recommended unless an auditor explicitly asks for
 *       HMAC.</li>
 *   <li>{@link #deriveIvHmac(byte[], long)} — stronger: {@code IV =
 *       HMAC-SHA256(baseIV, big-endian(index))[0..11]}. Hides any structure
 *       in the index from a leaked IV. Slightly more expensive (one HMAC
 *       per chunk).</li>
 * </ol>
 *
 * <p>Both schemes guarantee the no-collision property as long as the chunk
 * index never repeats for a given base IV — i.e. as long as the base IV is
 * fresh for every file (which it must be, per {@link #randomBaseIv()}).
 */
public final class IVDerivationEngine {

    /** AES-GCM standard nonce length (12 bytes / 96 bits). */
    public static final int IV_LENGTH = 12;

    private static final String     HMAC_ALGORITHM      =   "HmacSHA256";

    private IVDerivationEngine() { /* static utility */ }

    // -------------------- Base IV generation ---------------------

    /**
     * Generates a fresh 12-byte base IV from a CSPRNG. Call this exactly
     * once per file, store the result in the metadata, and pass it to
     * {@link #deriveIvXor} / {@link #deriveIvHmac} for every chunk.
     */
    public static byte[] randomBaseIv() {
        byte[] iv = new byte[IV_LENGTH];
        new SecureRandom().nextBytes(iv);
        return iv;
    }

    // -------------------- XOR scheme ---------------------

    /**
     * Returns {@code baseIv XOR bigEndian(index)} as a fresh 12-byte array.
     * The base IV is left untouched.
     *
     * @param baseIv 12-byte file-wide base IV
     * @param index  chunk index, must be unique within this file (0, 1, 2, …)
     * @throws IllegalArgumentException if baseIv is not 12 bytes or
     *         index is negative
     */
    public static byte[] deriveIvXor(byte[] baseIv, long index) {
        validateInputs(baseIv, index);

        // Pack the index into 12 bytes, big-endian, right-aligned (top
        // 4 bytes = 0). 8 bytes is enough for the long; the leading
        // 4 bytes stay zero so the IV equals the base IV at index 0.
        byte[] indexBytes = new byte[IV_LENGTH];
        ByteBuffer.wrap(indexBytes, 4, 8)
                .order(ByteOrder.BIG_ENDIAN)
                .putLong(index);

        byte[] iv = new byte[IV_LENGTH];
        for (int i = 0; i < IV_LENGTH; i++) {
            iv[i] = (byte) (baseIv[i] ^ indexBytes[i]);
        }
        return iv;
    }

    // -------------------- HMAC scheme ---------------------

    /**
     * Returns the first 12 bytes of {@code HMAC-SHA256(baseIv, bigEndian(index))}.
     *
     * <p>Stronger than the XOR scheme because the relationship between the
     * derived IV and the index is hidden by the MAC — even if many derived
     * IVs leak, the base IV cannot be recovered.
     */
    public static byte[] deriveIvHmac(byte[] baseIv, long index) {
        validateInputs(baseIv, index);
        try {
            Mac mac = Mac.getInstance(HMAC_ALGORITHM);
            mac.init(new SecretKeySpec(baseIv, HMAC_ALGORITHM));

            byte[] indexBytes = ByteBuffer.allocate(8)
                    .order(ByteOrder.BIG_ENDIAN)
                    .putLong(index)
                    .array();

            byte[] full = mac.doFinal(indexBytes);
            byte[] iv = new byte[IV_LENGTH];
            System.arraycopy(full, 0, iv, 0, IV_LENGTH);
            return iv;
        } catch (NoSuchAlgorithmException | java.security.InvalidKeyException e) {
            // Both indicate a misconfigured JRE; rethrow as runtime so
            // callers don't have to declare it everywhere.
            throw new IllegalStateException("HMAC-SHA256 unavailable", e);
        }
    }

    // -------------------- Validation ---------------------

    private static void validateInputs(byte[] baseIv, long index) {
        if (baseIv == null || baseIv.length != IV_LENGTH) {
            throw new IllegalArgumentException(
                    "baseIv must be exactly " + IV_LENGTH + " bytes");
        }
        if (index < 0) {
            throw new IllegalArgumentException("index must be non-negative");
        }
    }
}
