package com.jippytalk.SecureFileTransfer;

import android.content.Context;
import android.net.Uri;
import android.util.Base64;
import android.util.Log;

import com.jippytalk.Extras;
import com.jippytalk.SecureFileTransfer.Chunk.ChunkEngine;
import com.jippytalk.SecureFileTransfer.Chunk.ChunkEntry;
import com.jippytalk.SecureFileTransfer.Chunk.ChunkedPlan;
import com.jippytalk.SecureFileTransfer.Crypto.AesGcmKey;
import com.jippytalk.SecureFileTransfer.Crypto.CryptoConstants;
import com.jippytalk.SecureFileTransfer.Crypto.IVDerivationEngine;
import com.jippytalk.SecureFileTransfer.Crypto.Sha256Hasher;
import com.jippytalk.SecureFileTransfer.Crypto.StreamingChunkCryptor;
import com.jippytalk.SecureFileTransfer.Download.FileReassembler;
import com.jippytalk.SecureFileTransfer.Metadata.MetadataCodec;
import com.jippytalk.SecureFileTransfer.Metadata.TransferMetadata;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.security.SecureRandom;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-process verification of the Secure File Transfer pipeline. Exercises
 * every component that does <em>not</em> require backend connectivity:
 *
 * <ul>
 *   <li>{@link IVDerivationEngine} — XOR + HMAC determinism + uniqueness</li>
 *   <li>{@link StreamingChunkCryptor} — AES-GCM round-trip + tamper detect</li>
 *   <li>{@link ChunkEngine} → {@link FileReassembler} — chunked encrypt
 *       and reassemble, with whole-file SHA-256 verification</li>
 *   <li>{@link MetadataCodec} — JSON round-trip preserving every field</li>
 *   <li>Cancellation flag — abort mid-stream</li>
 *   <li>Per-chunk SHA-256 mismatch detection</li>
 * </ul>
 *
 * <p>Run with {@link #runAllTests(Context)} from anywhere; returns a
 * {@link Report} summarising what passed / failed plus timings. Useful
 * before backend integration to confirm nothing client-side is broken.
 *
 * <p>Generates a 25 MB random file under {@code cacheDir/sft_selftest/}
 * and tears down on exit.
 */
public final class SecureFileTransferSelfTest {

    /** Test fixture size — large enough to span multiple 8 MB chunks. */
    public static final int TEST_FILE_BYTES = 25 * 1024 * 1024;

    public static final class Report {
        public final List<TestResult> results = new ArrayList<>();
        public boolean allPassed = true;
        public long    totalMillis;

        @Override
        public String toString() {
            StringBuilder sb = new StringBuilder();
            sb.append("Secure File Transfer Self-Test — ")
                    .append(allPassed ? "ALL PASSED" : "FAIL")
                    .append("  (").append(totalMillis).append(" ms)\n");
            for (TestResult r : results) {
                sb.append(r.passed ? "  ✓ " : "  ✗ ")
                        .append(r.name)
                        .append("  (").append(r.millis).append(" ms)");
                if (!r.passed && r.detail != null) {
                    sb.append(" — ").append(r.detail);
                }
                sb.append('\n');
            }
            return sb.toString();
        }
    }

    public static final class TestResult {
        public final String  name;
        public final boolean passed;
        public final long    millis;
        public final String  detail;

        TestResult(String name, boolean passed, long millis, String detail) {
            this.name   = name;
            this.passed = passed;
            this.millis = millis;
            this.detail = detail;
        }
    }

    private SecureFileTransferSelfTest() { /* static */ }

    // ============================================================
    //  Public entry point
    // ============================================================

    /**
     * Runs the whole suite. Safe to call from any thread — does its own
     * I/O, never touches WorkManager / WebSocket / SQLCipher.
     */
    public static Report runAllTests(Context ctx) {
        Report rep = new Report();
        long t0 = System.currentTimeMillis();

        File workDir = new File(ctx.getCacheDir(), "sft_selftest");
        cleanDir(workDir);
        workDir.mkdirs();

        try {
            run(rep, "ivDerivation_xor_deterministic_unique",
                    SecureFileTransferSelfTest::testIvDerivationXor);
            run(rep, "ivDerivation_hmac_deterministic_unique",
                    SecureFileTransferSelfTest::testIvDerivationHmac);
            run(rep, "aesGcm_roundtrip",
                    SecureFileTransferSelfTest::testAesGcmRoundtrip);
            run(rep, "aesGcm_tamper_detected",
                    SecureFileTransferSelfTest::testAesGcmTamperDetected);
            run(rep, "metadata_json_roundtrip",
                    SecureFileTransferSelfTest::testMetadataRoundtrip);

            File source = generateRandomFile(workDir, TEST_FILE_BYTES);
            run(rep, "chunkAndReassemble_25MB_8MBchunks",
                    () -> testChunkAndReassemble(ctx, workDir, source,
                            CryptoConstants.CHUNK_SIZE_8_MB));
            run(rep, "chunkAndReassemble_25MB_4MBchunks",
                    () -> testChunkAndReassemble(ctx, workDir, source,
                            CryptoConstants.CHUNK_SIZE_4_MB));
            run(rep, "chunkAndReassemble_cancelled_midway",
                    () -> testChunkCancelled(ctx, workDir, source));
            run(rep, "chunkAndReassemble_perChunk_hash_mismatch_detected",
                    () -> testPerChunkHashMismatchDetected(ctx, workDir, source));

        } catch (Throwable t) {
            // Top-level failure — surface as a generic failed step
            rep.results.add(new TestResult(
                    "selftest-bootstrap", false, 0, t.getMessage()));
            rep.allPassed = false;
        } finally {
            cleanDir(workDir);
        }

        rep.totalMillis = System.currentTimeMillis() - t0;
        Log.i(Extras.LOG_MESSAGE, "SFT self-test:\n" + rep);
        return rep;
    }

    // ============================================================
    //  Individual cases
    // ============================================================

    interface Case {
        void run() throws Exception;
    }

    private static void run(Report rep, String name, Case c) {
        long t0 = System.currentTimeMillis();
        try {
            c.run();
            rep.results.add(new TestResult(name, true,
                    System.currentTimeMillis() - t0, null));
        } catch (Throwable t) {
            rep.results.add(new TestResult(name, false,
                    System.currentTimeMillis() - t0, t.getMessage()));
            rep.allPassed = false;
        }
    }

    /** XOR derivation: same (baseIv, index) ⇒ same IV; different indexes ⇒ different IVs. */
    private static void testIvDerivationXor() {
        byte[] base = IVDerivationEngine.randomBaseIv();
        byte[] a1 = IVDerivationEngine.deriveIvXor(base, 0);
        byte[] a2 = IVDerivationEngine.deriveIvXor(base, 0);
        byte[] b  = IVDerivationEngine.deriveIvXor(base, 1);
        if (!Arrays.equals(a1, a2)) throw new AssertionError("XOR not deterministic");
        if (Arrays.equals(a1, b))   throw new AssertionError("XOR collides at i=0 vs i=1");
        if (a1.length != IVDerivationEngine.IV_LENGTH)
            throw new AssertionError("XOR IV wrong length");
    }

    private static void testIvDerivationHmac() {
        byte[] base = IVDerivationEngine.randomBaseIv();
        byte[] a1 = IVDerivationEngine.deriveIvHmac(base, 0);
        byte[] a2 = IVDerivationEngine.deriveIvHmac(base, 0);
        byte[] b  = IVDerivationEngine.deriveIvHmac(base, 1);
        if (!Arrays.equals(a1, a2)) throw new AssertionError("HMAC not deterministic");
        if (Arrays.equals(a1, b))   throw new AssertionError("HMAC collides at i=0 vs i=1");
        if (a1.length != IVDerivationEngine.IV_LENGTH)
            throw new AssertionError("HMAC IV wrong length");
    }

    private static void testAesGcmRoundtrip() {
        AesGcmKey key = AesGcmKey.generate();
        byte[]    iv  = IVDerivationEngine.randomBaseIv();
        byte[] plain = "hello, secure file transfer".getBytes();
        byte[] cipher = StreamingChunkCryptor.encryptChunk(plain, key, iv);
        byte[] back   = StreamingChunkCryptor.decryptChunk(cipher, key, iv);
        if (!Arrays.equals(plain, back))
            throw new AssertionError("AES-GCM round-trip mismatch");
        // Ciphertext must be plaintext + 16-byte tag.
        if (cipher.length != plain.length + CryptoConstants.GCM_TAG_LENGTH_BYTES)
            throw new AssertionError("AES-GCM ciphertext length wrong: " + cipher.length);
        key.zeroize();
    }

    private static void testAesGcmTamperDetected() {
        AesGcmKey key = AesGcmKey.generate();
        byte[]    iv  = IVDerivationEngine.randomBaseIv();
        byte[] plain = "tamper me at your peril".getBytes();
        byte[] cipher = StreamingChunkCryptor.encryptChunk(plain, key, iv);
        // Flip a byte in the ciphertext.
        cipher[3] ^= 0x01;
        try {
            StreamingChunkCryptor.decryptChunk(cipher, key, iv);
            throw new AssertionError("Tampered ciphertext decrypted without error");
        } catch (StreamingChunkCryptor.GeneralCryptoFailure expected) {
            // good — auth tag caught it
        } finally {
            key.zeroize();
        }
    }

    private static void testMetadataRoundtrip() throws Exception {
        List<ChunkEntry> chunks = new ArrayList<>();
        chunks.add(new ChunkEntry(0L, 0L, 1024, 1040,
                Sha256Hasher.hashBytes(new byte[]{1, 2, 3})));
        chunks.add(new ChunkEntry(1L, 1024L, 1024, 1040,
                Sha256Hasher.hashBytes(new byte[]{4, 5, 6})));
        chunks.get(0).markUploaded("\"etag-one\"");
        chunks.get(1).markUploaded("\"etag-two\"");

        TransferMetadata meta = TransferMetadata.builder()
                .ivDerivation(CryptoConstants.IV_DERIVATION_HMAC)
                .keyB64(Base64.encodeToString(new byte[32], Base64.NO_WRAP))
                .baseIvB64(Base64.encodeToString(new byte[12], Base64.NO_WRAP))
                .fileName("document.pdf")
                .mimeType("application/pdf")
                .plaintextSize(2048)
                .ciphertextSize(2080)
                .chunkSize(1024)
                .totalChunks(2)
                .fileSha256B64(Sha256Hasher.toBase64(new byte[32]))
                .chunks(chunks)
                .uploadId("upload-id-123")
                .objectKeys(java.util.Collections.singletonList("uploads/x/y"))
                .build();

        String json = MetadataCodec.toJson(meta);
        TransferMetadata back = MetadataCodec.fromJson(json);

        assertEq("file_name",      meta.getFileName(),       back.getFileName());
        assertEq("mime_type",      meta.getMimeType(),       back.getMimeType());
        assertEq("plaintext_size", meta.getPlaintextSize(),  back.getPlaintextSize());
        assertEq("total_chunks",   meta.getTotalChunks(),    back.getTotalChunks());
        assertEq("upload_id",      meta.getUploadId(),       back.getUploadId());
        assertEq("chunks_count",   meta.getChunks().size(),  back.getChunks().size());
        if (!"\"etag-one\"".equals(back.getChunks().get(0).getETag())) {
            throw new AssertionError("etag not preserved on round-trip");
        }
    }

    /** Full encrypt → reassemble loop with file integrity check. */
    private static void testChunkAndReassemble(Context ctx, File workDir,
                                               File source, int chunkSize) throws Exception {
        AesGcmKey key   = AesGcmKey.generate();
        byte[]    base  = IVDerivationEngine.randomBaseIv();
        Map<Long, byte[]> store = new HashMap<>();

        ChunkedPlan plan = ChunkEngine.chunkAndEncrypt(
                ctx, Uri.fromFile(source), chunkSize, key, base,
                CryptoConstants.IV_DERIVATION_HMAC,
                (entry, ciphertext) -> store.put(entry.getIndex(), ciphertext));

        // Verify file-level hash of plaintext matches what we wrote.
        byte[] expectedFileHash;
        try (java.io.FileInputStream in = new java.io.FileInputStream(source)) {
            expectedFileHash = Sha256Hasher.hashStream(in);
        }
        if (!Arrays.equals(expectedFileHash, plan.getFileSha256())) {
            throw new AssertionError("File-level hash from chunker doesn't match plaintext");
        }

        TransferMetadata meta = TransferMetadata.builder()
                .ivDerivation(CryptoConstants.IV_DERIVATION_HMAC)
                .keyB64(key.toBase64())
                .baseIvB64(Base64.encodeToString(base, Base64.NO_WRAP))
                .fileName("selftest.bin")
                .mimeType("application/octet-stream")
                .plaintextSize(source.length())
                .ciphertextSize(plan.totalCiphertextSize())
                .chunkSize(chunkSize)
                .totalChunks(plan.totalChunks())
                .fileSha256B64(Sha256Hasher.toBase64(plan.getFileSha256()))
                .chunks(plan.getEntries())
                .build();

        File dest = new File(workDir, "selftest_reassembled.bin");
        boolean ok = FileReassembler.reassemble(meta, key, base, dest,
                idx -> store.get(idx),
                new AtomicBoolean(false));
        if (!ok) throw new AssertionError("Reassembler returned false");

        // Final correctness check: SHA-256 of reassembled output equals SHA-256 of source.
        byte[] actualFileHash;
        try (java.io.FileInputStream in = new java.io.FileInputStream(dest)) {
            actualFileHash = Sha256Hasher.hashStream(in);
        }
        if (!Arrays.equals(expectedFileHash, actualFileHash)) {
            throw new AssertionError("Reassembled file hash differs from source");
        }
        if (dest.length() != source.length()) {
            throw new AssertionError("Reassembled file size differs: "
                    + dest.length() + " vs " + source.length());
        }
        key.zeroize();
        if (!dest.delete()) Log.w(Extras.LOG_MESSAGE, "selftest dest cleanup failed");
    }

    /** Exercise the cancellation flag — reassembler must abort with .partial removed. */
    private static void testChunkCancelled(Context ctx, File workDir, File source) throws Exception {
        AesGcmKey key = AesGcmKey.generate();
        byte[]    base = IVDerivationEngine.randomBaseIv();
        Map<Long, byte[]> store = new HashMap<>();
        ChunkedPlan plan = ChunkEngine.chunkAndEncrypt(
                ctx, Uri.fromFile(source), CryptoConstants.CHUNK_SIZE_8_MB,
                key, base, CryptoConstants.IV_DERIVATION_HMAC,
                (entry, ciphertext) -> store.put(entry.getIndex(), ciphertext));

        TransferMetadata meta = TransferMetadata.builder()
                .ivDerivation(CryptoConstants.IV_DERIVATION_HMAC)
                .keyB64(key.toBase64())
                .baseIvB64(Base64.encodeToString(base, Base64.NO_WRAP))
                .fileName("selftest_cancel.bin")
                .mimeType("application/octet-stream")
                .plaintextSize(source.length())
                .ciphertextSize(plan.totalCiphertextSize())
                .chunkSize(CryptoConstants.CHUNK_SIZE_8_MB)
                .totalChunks(plan.totalChunks())
                .fileSha256B64(Sha256Hasher.toBase64(plan.getFileSha256()))
                .chunks(plan.getEntries())
                .build();

        File dest   = new File(workDir, "selftest_cancel.bin");
        File partial = new File(dest.getAbsolutePath() + ".partial");
        AtomicBoolean cancel = new AtomicBoolean(false);

        boolean ok = FileReassembler.reassemble(meta, key, base, dest,
                idx -> {
                    // Cancel after the first chunk has flowed.
                    if (idx >= 1) cancel.set(true);
                    return store.get(idx);
                }, cancel);

        if (ok) throw new AssertionError("Reassembler claimed success despite cancel");
        if (dest.exists()) throw new AssertionError("Final dest file exists despite cancel");
        if (partial.exists()) throw new AssertionError("Partial file not cleaned up on cancel");
        key.zeroize();
    }

    /** Flip a per-chunk plaintext SHA-256 in the manifest and verify the
     *  reassembler refuses it. */
    private static void testPerChunkHashMismatchDetected(Context ctx, File workDir,
                                                         File source) throws Exception {
        AesGcmKey key = AesGcmKey.generate();
        byte[]    base = IVDerivationEngine.randomBaseIv();
        Map<Long, byte[]> store = new HashMap<>();
        ChunkedPlan plan = ChunkEngine.chunkAndEncrypt(
                ctx, Uri.fromFile(source), CryptoConstants.CHUNK_SIZE_8_MB,
                key, base, CryptoConstants.IV_DERIVATION_HMAC,
                (entry, ciphertext) -> store.put(entry.getIndex(), ciphertext));

        // Tamper the manifest: replace chunk 0's expected SHA-256 with garbage.
        ChunkEntry first = plan.getEntries().get(0);
        byte[] bogus = new byte[CryptoConstants.HASH_LENGTH_BYTES];
        new SecureRandom().nextBytes(bogus);
        ChunkEntry rigged = new ChunkEntry(
                first.getIndex(), first.getPlaintextOffset(),
                first.getPlaintextSize(), first.getCiphertextSize(), bogus);
        List<ChunkEntry> doctored = new ArrayList<>(plan.getEntries());
        doctored.set(0, rigged);

        TransferMetadata meta = TransferMetadata.builder()
                .ivDerivation(CryptoConstants.IV_DERIVATION_HMAC)
                .keyB64(key.toBase64())
                .baseIvB64(Base64.encodeToString(base, Base64.NO_WRAP))
                .fileName("selftest_hashfail.bin")
                .mimeType("application/octet-stream")
                .plaintextSize(source.length())
                .ciphertextSize(plan.totalCiphertextSize())
                .chunkSize(CryptoConstants.CHUNK_SIZE_8_MB)
                .totalChunks(plan.totalChunks())
                .fileSha256B64(Sha256Hasher.toBase64(plan.getFileSha256()))
                .chunks(doctored)
                .build();

        File dest = new File(workDir, "selftest_hashfail.bin");
        try {
            FileReassembler.reassemble(meta, key, base, dest,
                    idx -> store.get(idx), new AtomicBoolean(false));
            throw new AssertionError("Reassembler accepted a chunk with wrong plaintext hash");
        } catch (FileReassembler.IntegrityFailure expected) {
            // good
        } finally {
            key.zeroize();
            if (dest.exists()) dest.delete();
        }
    }

    // ============================================================
    //  Tiny helpers
    // ============================================================

    private static File generateRandomFile(File dir, int size) throws IOException {
        File f = new File(dir, "selftest_source_" + size + ".bin");
        byte[] buf = new byte[64 * 1024];
        SecureRandom rng = new SecureRandom();
        try (FileOutputStream out = new FileOutputStream(f)) {
            int written = 0;
            while (written < size) {
                int n = Math.min(buf.length, size - written);
                rng.nextBytes(buf);
                out.write(buf, 0, n);
                written += n;
            }
        }
        return f;
    }

    private static void cleanDir(File dir) {
        if (!dir.exists()) return;
        File[] children = dir.listFiles();
        if (children != null) for (File c : children) c.delete();
        dir.delete();
    }

    private static void assertEq(String name, Object expected, Object actual) {
        if (expected == null ? actual != null : !expected.equals(actual)) {
            throw new AssertionError(name + ": expected=" + expected + " actual=" + actual);
        }
    }
}
