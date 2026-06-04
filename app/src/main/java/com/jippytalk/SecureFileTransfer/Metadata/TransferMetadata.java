package com.jippytalk.SecureFileTransfer.Metadata;

import com.jippytalk.SecureFileTransfer.Chunk.ChunkEntry;

import java.util.Collections;
import java.util.List;

/**
 * The encrypted-file metadata blob. This is exactly the JSON described
 * in the SOW (§ Metadata Builder + Table F1) — the receiver Signal-decrypts
 * it and uses it to download + decrypt the file:
 *
 * <pre>
 * {
 *   "version":          1,
 *   "iv_derivation":    "xor" | "hmac-sha256",
 *   "key_b64":          "...",        // AES-256 key (Base64)
 *   "base_iv_b64":      "...",        // 12-byte base IV (Base64)
 *   "file_name":        "...",        // original display name
 *   "mime_type":        "...",
 *   "plaintext_size":   123456789,
 *   "ciphertext_size":  123469589,
 *   "chunk_size":       8388608,
 *   "total_chunks":     16,
 *   "file_sha256_b64":  "...",        // SHA-256 of the plaintext file
 *   "chunks": [
 *     { "index": 0, "offset": 0, "plaintext_size": 8388608,
 *       "ciphertext_size": 8388624, "sha256_b64": "...", "etag": "..." },
 *     ...
 *   ],
 *   "upload_id":        "s3-multipart-upload-id",
 *   "object_keys":      ["bucket/key/0", "bucket/key/1", ...],   // OR a single object_key for monolithic
 *   "thumb": {                                                    // optional
 *       "key_b64": "...", "iv_b64": "...", "url": "...",
 *       "ciphertext_sha256_b64": "..."
 *   },
 *   "expiry_epoch_ms":  1735689600000   // optional, server-enforced
 * }
 * </pre>
 *
 * <p>Wire format is JSON to keep it {@link com.jippytalk.Encryption.MessageEncryptAndDecrypt}
 * -friendly: {@link MetadataCodec} serialises this object to a single JSON
 * string which then becomes the plaintext input to Signal Protocol.
 */
public final class TransferMetadata {

    /**
     * Bump this when the wire format changes. Older receivers ignore unknown
     * fields and use their own version's defaults — see the SOW's
     * "backward compatibility via version field" requirement.
     */
    public static final int CURRENT_SCHEMA_VERSION = 1;

    private final int                   schemaVersion;
    private final String                ivDerivation;
    private final String                keyB64;
    private final String                baseIvB64;
    private final String                fileName;
    private final String                mimeType;
    private final long                  plaintextSize;
    private final long                  ciphertextSize;
    private final int                   chunkSize;
    private final int                   totalChunks;
    private final String                fileSha256B64;
    private final List<ChunkEntry>      chunks;
    private final String                uploadId;
    private final List<String>          objectKeys;
    private final ThumbnailMetadata     thumb;          // nullable
    private final Long                  expiryEpochMs;  // nullable

    private TransferMetadata(Builder b) {
        this.schemaVersion      =   b.schemaVersion;
        this.ivDerivation       =   b.ivDerivation;
        this.keyB64             =   b.keyB64;
        this.baseIvB64          =   b.baseIvB64;
        this.fileName           =   b.fileName;
        this.mimeType           =   b.mimeType;
        this.plaintextSize      =   b.plaintextSize;
        this.ciphertextSize     =   b.ciphertextSize;
        this.chunkSize          =   b.chunkSize;
        this.totalChunks        =   b.totalChunks;
        this.fileSha256B64      =   b.fileSha256B64;
        this.chunks             =   Collections.unmodifiableList(b.chunks);
        this.uploadId           =   b.uploadId;
        this.objectKeys         =   Collections.unmodifiableList(b.objectKeys);
        this.thumb              =   b.thumb;
        this.expiryEpochMs      =   b.expiryEpochMs;
    }

    // ---- Accessors ----

    public int                   getSchemaVersion()  { return schemaVersion; }
    public String                getIvDerivation()   { return ivDerivation; }
    public String                getKeyB64()         { return keyB64; }
    public String                getBaseIvB64()      { return baseIvB64; }
    public String                getFileName()       { return fileName; }
    public String                getMimeType()       { return mimeType; }
    public long                  getPlaintextSize()  { return plaintextSize; }
    public long                  getCiphertextSize() { return ciphertextSize; }
    public int                   getChunkSize()      { return chunkSize; }
    public int                   getTotalChunks()    { return totalChunks; }
    public String                getFileSha256B64()  { return fileSha256B64; }
    public List<ChunkEntry>      getChunks()         { return chunks; }
    public String                getUploadId()       { return uploadId; }
    public List<String>          getObjectKeys()     { return objectKeys; }
    public ThumbnailMetadata     getThumb()          { return thumb; }
    public Long                  getExpiryEpochMs()  { return expiryEpochMs; }

    // ---- Builder ----

    public static Builder builder() {
        return new Builder();
    }

    public static final class Builder {
        private int                 schemaVersion   =   CURRENT_SCHEMA_VERSION;
        private String              ivDerivation;
        private String              keyB64;
        private String              baseIvB64;
        private String              fileName;
        private String              mimeType;
        private long                plaintextSize;
        private long                ciphertextSize;
        private int                 chunkSize;
        private int                 totalChunks;
        private String              fileSha256B64;
        private List<ChunkEntry>    chunks;
        private String              uploadId;
        private List<String>        objectKeys;
        private ThumbnailMetadata   thumb;
        private Long                expiryEpochMs;

        public Builder schemaVersion(int v)              { this.schemaVersion = v; return this; }
        public Builder ivDerivation(String s)            { this.ivDerivation = s; return this; }
        public Builder keyB64(String s)                  { this.keyB64 = s; return this; }
        public Builder baseIvB64(String s)               { this.baseIvB64 = s; return this; }
        public Builder fileName(String s)                { this.fileName = s; return this; }
        public Builder mimeType(String s)                { this.mimeType = s; return this; }
        public Builder plaintextSize(long n)             { this.plaintextSize = n; return this; }
        public Builder ciphertextSize(long n)            { this.ciphertextSize = n; return this; }
        public Builder chunkSize(int n)                  { this.chunkSize = n; return this; }
        public Builder totalChunks(int n)                { this.totalChunks = n; return this; }
        public Builder fileSha256B64(String s)           { this.fileSha256B64 = s; return this; }
        public Builder chunks(List<ChunkEntry> c)        { this.chunks = c; return this; }
        public Builder uploadId(String s)                { this.uploadId = s; return this; }
        public Builder objectKeys(List<String> k)        { this.objectKeys = k; return this; }
        public Builder thumb(ThumbnailMetadata t)        { this.thumb = t; return this; }
        public Builder expiryEpochMs(Long ms)            { this.expiryEpochMs = ms; return this; }

        public TransferMetadata build() {
            if (chunks == null)     chunks     = Collections.emptyList();
            if (objectKeys == null) objectKeys = Collections.emptyList();
            return new TransferMetadata(this);
        }
    }

    // ---- Optional thumbnail block ----

    public static final class ThumbnailMetadata {
        public final String keyB64;
        public final String ivB64;
        public final String url;
        public final String ciphertextSha256B64;

        public ThumbnailMetadata(String keyB64, String ivB64,
                                 String url, String ciphertextSha256B64) {
            this.keyB64                 =   keyB64;
            this.ivB64                  =   ivB64;
            this.url                    =   url;
            this.ciphertextSha256B64    =   ciphertextSha256B64;
        }
    }
}
