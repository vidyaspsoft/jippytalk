package com.jippytalk.SecureFileTransfer.Download;


import java.io.BufferedReader;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.atomic.AtomicBoolean;

import com.jippytalk.Common.ApiLogger;

/**
 * Receiver-side per-chunk downloader.
 *
 * <p>Each chunk is fetched via an HTTPS GET to a presigned URL the
 * receiver requested from the backend (or, in the simpler model, a URL
 * the sender stamped into the metadata). The downloader optionally
 * verifies the per-chunk plaintext SHA-256 from the manifest <em>after</em>
 * the chunk has been decrypted — that's the receiver's
 * {@link com.jippytalk.SecureFileTransfer.Download.FileReassembler} job;
 * this class only enforces ciphertext byte-count.
 *
 * <p>Memory profile: at most {@code chunk size} bytes plus a 64 KB read
 * buffer — same as the upload side.
 */
public class ChunkDownloadManager {

    private static final int CONNECT_TIMEOUT_MS = 15_000;
    private static final int READ_TIMEOUT_MS    = 60_000;
    private static final int READ_BUF_SIZE      = 64 * 1024;

    public ChunkDownloadManager() { /* stateless */ }

    /**
     * Fetches one chunk's ciphertext bytes.
     *
     * @param presignedUrl       HTTPS GET URL valid for this chunk
     * @param expectedCipherSize total bytes the chunk should contain;
     *                           short reads short-circuit to a failure
     * @param cancelFlag         polled at every read; null means uncancellable
     */
    public byte[] downloadCiphertextChunk(String presignedUrl,
                                          int expectedCipherSize,
                                          AtomicBoolean cancelFlag) throws IOException {
        if (cancelFlag != null && cancelFlag.get()) return null;

        long startTime = ApiLogger.logRequestMeta("GET", presignedUrl,
                "chunk download, expecting " + expectedCipherSize + " bytes", null);
        HttpURLConnection conn = (HttpURLConnection) new URL(presignedUrl).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);

        int code = conn.getResponseCode();
        ApiLogger.logResponseMeta("GET", presignedUrl, code, null, startTime);
        if (code < 200 || code >= 300) {
            String err = drain(conn.getErrorStream());
            conn.disconnect();
            throw new IOException("Chunk GET failed " + code + ": " + err);
        }

        ByteArrayOutputStream sink = new ByteArrayOutputStream(expectedCipherSize);
        try (InputStream in = conn.getInputStream()) {
            byte[] buf = new byte[READ_BUF_SIZE];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (cancelFlag != null && cancelFlag.get()) {
                    conn.disconnect();
                    return null;
                }
                sink.write(buf, 0, n);
            }
        }
        conn.disconnect();

        byte[] out = sink.toByteArray();
        if (expectedCipherSize > 0 && out.length != expectedCipherSize) {
            throw new IOException("Chunk size mismatch — expected "
                    + expectedCipherSize + ", got " + out.length);
        }
        return out;
    }

    /**
     * Fetches a single byte range from the assembled S3 object. The
     * sender uploaded the whole file as one multipart object, so the
     * receiver can do range requests rather than fetching per-chunk
     * URLs — saves one round-trip per chunk for the presign.
     *
     * @param presignedUrl  S3 GET URL (valid for the whole object)
     * @param startInclusive byte offset of the first byte of this chunk's
     *                      ciphertext (running sum of preceding
     *                      ciphertext sizes)
     * @param endInclusive  start + ciphertextSize - 1
     * @param expectedCipherSize length the chunk should be — short reads
     *                      raise an exception
     */
    public byte[] downloadCiphertextRange(String presignedUrl,
                                          long startInclusive,
                                          long endInclusive,
                                          int expectedCipherSize,
                                          AtomicBoolean cancelFlag) throws IOException {
        if (cancelFlag != null && cancelFlag.get()) return null;

        long startTime = ApiLogger.logRequestMeta("GET", presignedUrl,
                "range bytes=" + startInclusive + "-" + endInclusive, null);
        HttpURLConnection conn = (HttpURLConnection) new URL(presignedUrl).openConnection();
        conn.setRequestMethod("GET");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        conn.setRequestProperty("Range",
                "bytes=" + startInclusive + "-" + endInclusive);

        int code = conn.getResponseCode();
        ApiLogger.logResponseMeta("GET", presignedUrl, code, null, startTime);
        // S3 returns 206 Partial Content for ranged GETs; some CDNs
        // collapse to 200 with the full body — accept both.
        if (code != HttpURLConnection.HTTP_PARTIAL && (code < 200 || code >= 300)) {
            String err = drain(conn.getErrorStream());
            conn.disconnect();
            throw new IOException("Range GET failed " + code
                    + " for bytes=" + startInclusive + "-" + endInclusive
                    + ": " + err);
        }

        ByteArrayOutputStream sink = new ByteArrayOutputStream(expectedCipherSize);
        try (InputStream in = conn.getInputStream()) {
            byte[] buf = new byte[READ_BUF_SIZE];
            int n;
            while ((n = in.read(buf)) != -1) {
                if (cancelFlag != null && cancelFlag.get()) {
                    conn.disconnect();
                    return null;
                }
                sink.write(buf, 0, n);
            }
        }
        conn.disconnect();

        byte[] out = sink.toByteArray();
        if (expectedCipherSize > 0 && out.length != expectedCipherSize) {
            throw new IOException("Range GET size mismatch — expected "
                    + expectedCipherSize + ", got " + out.length);
        }
        return out;
    }

    private static String drain(InputStream src) throws IOException {
        if (src == null) return "";
        StringBuilder sb = new StringBuilder();
        try (BufferedReader r = new BufferedReader(new InputStreamReader(src, StandardCharsets.UTF_8))) {
            String line;
            while ((line = r.readLine()) != null) sb.append(line);
        }
        return sb.toString();
    }
}
