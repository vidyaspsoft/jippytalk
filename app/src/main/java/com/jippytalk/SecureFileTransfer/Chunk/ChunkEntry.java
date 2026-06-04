package com.jippytalk.SecureFileTransfer.Chunk;

/**
 * One entry in the chunk manifest. Immutable record — a chunk is fully
 * described by its index, byte offset within the original file, on-the-wire
 * size (which equals plaintext size + GCM tag), and SHA-256 of the
 * <em>plaintext</em> chunk (so an attacker who only sees the ciphertext
 * cannot precompute matching hashes).
 */
public final class ChunkEntry {

    private final long      index;
    private final long      plaintextOffset;
    private final int       plaintextSize;
    private final int       ciphertextSize;
    private final byte[]    plaintextSha256;
    private String          eTag;   // populated after the part upload completes
    private boolean         uploaded;

    public ChunkEntry(long index, long plaintextOffset,
                      int plaintextSize, int ciphertextSize,
                      byte[] plaintextSha256) {
        this.index              =   index;
        this.plaintextOffset    =   plaintextOffset;
        this.plaintextSize      =   plaintextSize;
        this.ciphertextSize     =   ciphertextSize;
        this.plaintextSha256    =   plaintextSha256;
    }

    public long     getIndex()              { return index; }
    public long     getPlaintextOffset()    { return plaintextOffset; }
    public int      getPlaintextSize()      { return plaintextSize; }
    public int      getCiphertextSize()     { return ciphertextSize; }
    public byte[]   getPlaintextSha256()    { return plaintextSha256; }
    public String   getETag()               { return eTag; }
    public boolean  isUploaded()            { return uploaded; }

    public void markUploaded(String eTag) {
        this.eTag       =   eTag;
        this.uploaded   =   true;
    }
}
