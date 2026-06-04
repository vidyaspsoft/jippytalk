package com.jippytalk.SecureFileTransfer.Crypto;

/**
 * Single source of truth for crypto parameters used across the secure
 * file-transfer pipeline. Bumping any of these values is a wire-format
 * change — coordinate with the receiver and bump
 * {@code TransferMetadata.SCHEMA_VERSION} too.
 */
public final class CryptoConstants {

    /** Symmetric algorithm: AES in GCM mode with no padding. */
    public static final String AES_GCM_TRANSFORMATION = "AES/GCM/NoPadding";

    /** Cipher key family — used when constructing {@link javax.crypto.spec.SecretKeySpec}. */
    public static final String AES_KEY_ALGORITHM = "AES";

    /** AES key strength — 256-bit per SOW (§ Cryptography NFR). */
    public static final int AES_KEY_LENGTH_BITS = 256;
    public static final int AES_KEY_LENGTH_BYTES = AES_KEY_LENGTH_BITS / 8;

    /** GCM authentication tag length — 128 bits is the only secure choice. */
    public static final int GCM_TAG_LENGTH_BITS = 128;
    public static final int GCM_TAG_LENGTH_BYTES = GCM_TAG_LENGTH_BITS / 8;

    /** GCM nonce length — 96 bits is the only AES-GCM size we support. */
    public static final int IV_LENGTH_BYTES = 12;

    /**
     * Allowed chunk sizes (bytes). The SOW (§ Chunk Management) specifies
     * 4 / 8 / 16 MB; we expose those exact values so the metadata blob is
     * deterministic and small.
     */
    public static final int CHUNK_SIZE_4_MB  = 4  * 1024 * 1024;
    public static final int CHUNK_SIZE_8_MB  = 8  * 1024 * 1024;
    public static final int CHUNK_SIZE_16_MB = 16 * 1024 * 1024;

    /** Default chunk size if the caller doesn't specify one. */
    public static final int DEFAULT_CHUNK_SIZE = CHUNK_SIZE_8_MB;

    /** Hash algorithm for per-chunk + whole-file integrity checks. */
    public static final String HASH_ALGORITHM = "SHA-256";

    /** SHA-256 produces a 32-byte digest. */
    public static final int HASH_LENGTH_BYTES = 32;

    /** IV derivation method identifier — emitted in metadata. */
    public static final String IV_DERIVATION_XOR  = "xor";
    public static final String IV_DERIVATION_HMAC = "hmac-sha256";

    private CryptoConstants() { /* static-only */ }

    /**
     * @return true if {@code size} is one of the SOW-permitted chunk sizes.
     */
    public static boolean isAllowedChunkSize(int size) {
        return size == CHUNK_SIZE_4_MB
                || size == CHUNK_SIZE_8_MB
                || size == CHUNK_SIZE_16_MB;
    }
}
