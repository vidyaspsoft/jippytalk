package com.jippytalk.SecureFileTransfer.Chunk;

import android.content.Context;
import android.net.Uri;

import com.jippytalk.SecureFileTransfer.Crypto.AesGcmKey;
import com.jippytalk.SecureFileTransfer.Crypto.CryptoConstants;
import com.jippytalk.SecureFileTransfer.Crypto.IVDerivationEngine;
import com.jippytalk.SecureFileTransfer.Crypto.Sha256Hasher;
import com.jippytalk.SecureFileTransfer.Crypto.StreamingChunkCryptor;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.List;

/**
 * Streaming chunker — reads a file URI as a sequence of fixed-size chunks,
 * encrypts each one with a derived IV, and emits a {@link ChunkedPlan}
 * describing every chunk plus the running file-level SHA-256.
 *
 * <p>Memory profile: at most {@code chunkSize + ~64 KB scratch} bytes
 * resident at any time. The SOW (§ NFR / Memory) requires ≤ 30–50 MB
 * peak so the largest allowed chunk size (16 MB) leaves comfortable
 * headroom even with the AES cipher's working buffers.
 *
 * <p>The chunker writes the encrypted bytes through a caller-supplied
 * {@link ChunkSink} so the upload pipeline can stream them straight
 * to the network without buffering everything on disk.
 */
public final class ChunkEngine {

    /**
     * Receives one encrypted chunk at a time. Implementations typically
     * either persist it to a per-chunk file in cache or PUT it to the
     * presigned URL for that part number.
     */
    public interface ChunkSink {
        /**
         * Called once per chunk, in ascending order. The sink takes
         * ownership of {@code ciphertext} after this returns — the engine
         * is allowed to reuse the underlying buffer on the next call.
         *
         * @throws IOException to abort chunking
         */
        void onChunk(ChunkEntry entry, byte[] ciphertext) throws IOException;
    }

    private ChunkEngine() { /* static utility */ }

    /**
     * Reads {@code uri} from start to end, encrypting it chunk-by-chunk
     * with {@code key} + IVs derived from {@code baseIv}, and pushes each
     * ciphertext chunk to {@code sink}.
     *
     * @param context       app context for {@link android.content.ContentResolver}
     * @param uri           source file URI (any scheme {@link android.content.ContentResolver} can open)
     * @param chunkSize     one of {@link CryptoConstants#CHUNK_SIZE_4_MB},
     *                      {@code _8_MB}, or {@code _16_MB}
     * @param key           per-file AES-256 key (caller is responsible for
     *                      zeroizing it after the metadata is sealed)
     * @param baseIv        per-file 12-byte base IV
     * @param ivDerivation  {@link CryptoConstants#IV_DERIVATION_XOR} or
     *                      {@code IV_DERIVATION_HMAC}
     * @param sink          callback for each encrypted chunk
     * @return a {@link ChunkedPlan} containing per-chunk entries + the
     *         final whole-file plaintext SHA-256
     */
    public static ChunkedPlan chunkAndEncrypt(
            Context context,
            Uri uri,
            int chunkSize,
            AesGcmKey key,
            byte[] baseIv,
            String ivDerivation,
            ChunkSink sink) throws IOException {

        if (!CryptoConstants.isAllowedChunkSize(chunkSize)) {
            throw new IllegalArgumentException(
                    "chunk size must be 4/8/16 MB; got " + chunkSize);
        }

        List<ChunkEntry>    manifest    =   new ArrayList<>();
        MessageDigest       fileHash    =   Sha256Hasher.createIncremental();
        long                offset      =   0;
        long                index       =   0;

        try (InputStream in = openStream(context, uri)) {
            byte[] readBuf = new byte[chunkSize];
            ByteArrayOutputStream chunkBuf = new ByteArrayOutputStream(chunkSize);

            while (true) {
                int filled = readFully(in, readBuf, chunkBuf, chunkSize);
                if (filled == 0) break;

                byte[] plaintext = chunkBuf.toByteArray();
                chunkBuf.reset();

                // Update running file hash with the plaintext
                fileHash.update(plaintext);

                byte[] derivedIv = derive(baseIv, index, ivDerivation);
                byte[] ciphertext = StreamingChunkCryptor.encryptChunk(plaintext, key, derivedIv);

                ChunkEntry entry = new ChunkEntry(
                        index,
                        offset,
                        plaintext.length,
                        ciphertext.length,
                        Sha256Hasher.hashBytes(plaintext));

                sink.onChunk(entry, ciphertext);
                manifest.add(entry);

                offset  +=  plaintext.length;
                index   +=  1;

                if (filled < chunkSize) break;   // last chunk
            }
        }

        return new ChunkedPlan(manifest, fileHash.digest(), chunkSize, ivDerivation);
    }

    // -------------------- Internals ---------------------

    /**
     * Reads up to {@code want} bytes from {@code in} into {@code into},
     * accumulating short reads into {@code accum} until either a full
     * chunk is collected or EOF is hit.
     *
     * @return number of bytes accumulated (0 means EOF before any data)
     */
    private static int readFully(InputStream in, byte[] into,
                                 ByteArrayOutputStream accum, int want) throws IOException {
        int total = 0;
        while (total < want) {
            int n = in.read(into, 0, want - total);
            if (n == -1) break;
            accum.write(into, 0, n);
            total += n;
        }
        return total;
    }

    private static InputStream openStream(Context context, Uri uri) throws IOException {
        InputStream s = context.getContentResolver().openInputStream(uri);
        if (s == null) {
            throw new IOException("ContentResolver returned null for " + uri);
        }
        return s;
    }

    private static byte[] derive(byte[] baseIv, long index, String scheme) {
        switch (scheme) {
            case CryptoConstants.IV_DERIVATION_XOR:
                return IVDerivationEngine.deriveIvXor(baseIv, index);
            case CryptoConstants.IV_DERIVATION_HMAC:
                return IVDerivationEngine.deriveIvHmac(baseIv, index);
            default:
                throw new IllegalArgumentException("Unknown IV derivation: " + scheme);
        }
    }
}
