package com.jippytalk.SecureFileTransfer.Chunk;

import java.util.Collections;
import java.util.List;

/**
 * Output of {@link ChunkEngine#chunkAndEncrypt}: per-chunk manifest plus
 * file-level integrity hash. Becomes the basis for the metadata JSON.
 */
public final class ChunkedPlan {

    private final List<ChunkEntry>  entries;
    private final byte[]            fileSha256;     // SHA-256 of plaintext bytes
    private final int               chunkSize;
    private final String            ivDerivation;

    public ChunkedPlan(List<ChunkEntry> entries, byte[] fileSha256,
                       int chunkSize, String ivDerivation) {
        this.entries        =   Collections.unmodifiableList(entries);
        this.fileSha256     =   fileSha256;
        this.chunkSize      =   chunkSize;
        this.ivDerivation   =   ivDerivation;
    }

    public List<ChunkEntry> getEntries()        { return entries; }
    public byte[]           getFileSha256()     { return fileSha256; }
    public int              getChunkSize()      { return chunkSize; }
    public String           getIvDerivation()   { return ivDerivation; }

    public int totalChunks() {
        return entries.size();
    }

    public long totalPlaintextSize() {
        long sum = 0;
        for (ChunkEntry e : entries) sum += e.getPlaintextSize();
        return sum;
    }

    public long totalCiphertextSize() {
        long sum = 0;
        for (ChunkEntry e : entries) sum += e.getCiphertextSize();
        return sum;
    }
}
