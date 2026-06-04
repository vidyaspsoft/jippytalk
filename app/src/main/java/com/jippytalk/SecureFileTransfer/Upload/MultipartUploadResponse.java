package com.jippytalk.SecureFileTransfer.Upload;

import java.util.Collections;
import java.util.List;

/**
 * Response object from {@code POST /api/files/multipart/initiate}.
 *
 * <pre>
 * {
 *   "upload_id":  "S3-multipart-id",
 *   "bucket":     "...",
 *   "object_key": "uploads/&lt;userId&gt;/&lt;random&gt;",
 *   "parts": [
 *     {"part_number": 1, "presigned_url": "https://..."},
 *     {"part_number": 2, "presigned_url": "https://..."},
 *     ...
 *   ],
 *   "expires_in_seconds": 3600
 * }
 * </pre>
 */
public final class MultipartUploadResponse {

    public final String         uploadId;
    public final String         bucket;
    public final String         objectKey;
    public final List<PartUrl>  parts;
    public final long           expiresInSeconds;

    public MultipartUploadResponse(String uploadId, String bucket,
                                   String objectKey, List<PartUrl> parts,
                                   long expiresInSeconds) {
        this.uploadId           =   uploadId;
        this.bucket             =   bucket;
        this.objectKey          =   objectKey;
        this.parts              =   Collections.unmodifiableList(parts);
        this.expiresInSeconds   =   expiresInSeconds;
    }

    public static final class PartUrl {
        public final int    partNumber;     // 1-indexed (S3 convention)
        public final String presignedUrl;

        public PartUrl(int partNumber, String presignedUrl) {
            this.partNumber     =   partNumber;
            this.presignedUrl   =   presignedUrl;
        }
    }
}
