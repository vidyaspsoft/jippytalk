package com.jippytalk.SecureFileTransfer.Loopback;

import com.jippytalk.SecureFileTransfer.Download.ChunkDownloadManager;

import java.io.IOException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * In-process counterpart to {@link ChunkDownloadManager}. Reads bytes
 * back out of {@link LoopbackBackend} instead of issuing HTTP requests.
 */
public final class LoopbackChunkDownloadManager extends ChunkDownloadManager {

    private final LoopbackBackend backend;

    public LoopbackChunkDownloadManager(LoopbackBackend backend) {
        this.backend = backend;
    }

    @Override
    public byte[] downloadCiphertextRange(String presignedUrl,
                                          long startInclusive,
                                          long endInclusive,
                                          int expectedCipherSize,
                                          AtomicBoolean cancelFlag) throws IOException {
        if (cancelFlag != null && cancelFlag.get()) return null;
        String[] p = LoopbackUploadClient.parseLoopbackUrl(presignedUrl);
        // p[0] = "object", p[1] = objectKey
        if (!"object".equals(p[0])) {
            throw new IOException("Loopback range read: not an object URL: " + presignedUrl);
        }
        byte[] data = backend.readRange(p[1], startInclusive, endInclusive);
        if (expectedCipherSize > 0 && data.length != expectedCipherSize) {
            throw new IOException("Loopback range size mismatch: expected "
                    + expectedCipherSize + ", got " + data.length);
        }
        return data;
    }

    @Override
    public byte[] downloadCiphertextChunk(String presignedUrl,
                                          int expectedCipherSize,
                                          AtomicBoolean cancelFlag) throws IOException {
        if (cancelFlag != null && cancelFlag.get()) return null;
        String[] p = LoopbackUploadClient.parseLoopbackUrl(presignedUrl);
        if (!"object".equals(p[0])) {
            throw new IOException("Loopback chunk read: not an object URL: " + presignedUrl);
        }
        byte[] data = backend.readAll(p[1]);
        if (expectedCipherSize > 0 && data.length != expectedCipherSize) {
            throw new IOException("Loopback chunk size mismatch: expected "
                    + expectedCipherSize + ", got " + data.length);
        }
        return data;
    }
}
