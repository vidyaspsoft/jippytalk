package com.jippytalk.SecureFileTransfer.Loopback;

import com.jippytalk.SecureFileTransfer.Upload.MultipartUploadClient;
import com.jippytalk.SecureFileTransfer.Upload.MultipartUploadResponse;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Drop-in replacement for {@link MultipartUploadClient} that talks to a
 * {@link LoopbackBackend} living on local disk. Same public surface as
 * the real client, so the engine doesn't care which is wired in.
 *
 * <p>Useful for end-to-end testing of the SFT pipeline before the
 * backend ships.
 */
public final class LoopbackUploadClient extends MultipartUploadClient {

    private final LoopbackBackend backend;

    public LoopbackUploadClient(LoopbackBackend backend) {
        this.backend = backend;
    }

    @Override
    public MultipartUploadResponse initiate(InitiateRequest req, String jwtToken)
            throws IOException {
        String uploadId  = "loopback-" + UUID.randomUUID();
        String objectKey = "uploads/loopback/" + UUID.randomUUID();
        backend.startUpload(uploadId);

        List<MultipartUploadResponse.PartUrl> parts = new ArrayList<>(req.partCount);
        for (int i = 1; i <= req.partCount; i++) {
            String url = LoopbackBackend.SCHEME + uploadId + "/" + i;
            parts.add(new MultipartUploadResponse.PartUrl(i, url));
        }

        return new MultipartUploadResponse(
                uploadId, "loopback-bucket", objectKey, parts, 3600);
    }

    @Override
    public String uploadPart(String presignedUrl, byte[] ciphertext,
                             AtomicBoolean cancelFlag) throws IOException {
        if (cancelFlag != null && cancelFlag.get()) return null;

        // URL format: loopback://<uploadId>/<partNumber>
        String[] parsed = parseLoopbackUrl(presignedUrl);
        String uploadId   = parsed[0];
        int    partNumber = Integer.parseInt(parsed[1]);

        return backend.writePart(uploadId, partNumber, ciphertext);
    }

    @Override
    public void complete(CompleteRequest req, String jwtToken) throws IOException {
        int[]    nums  = new int[req.parts.size()];
        String[] etags = new String[req.parts.size()];
        for (int i = 0; i < req.parts.size(); i++) {
            nums[i]  = req.parts.get(i).partNumber;
            etags[i] = req.parts.get(i).eTag;
        }
        backend.complete(req.uploadId, req.objectKey, nums, etags);
    }

    @Override
    public void abort(String uploadId, String objectKey, String jwtToken) {
        backend.abort(uploadId, objectKey);
    }

    @Override
    public List<CompletedPart> listAlreadyUploadedParts(String uploadId, String jwtToken)
            throws IOException {
        // Walk the parts dir, harvest filenames "part-N.bin" → CompletedPart.
        java.io.File dir = new java.io.File(backend.getRootDir(),
                "uploads/" + uploadId.replace('/', '_'));
        List<CompletedPart> out = new ArrayList<>();
        if (!dir.isDirectory()) return out;
        java.io.File[] kids = dir.listFiles();
        if (kids == null) return out;
        for (java.io.File k : kids) {
            String name = k.getName();
            if (!name.startsWith("part-") || !name.endsWith(".bin")) continue;
            try {
                int num = Integer.parseInt(
                        name.substring("part-".length(), name.length() - ".bin".length()));
                // Re-derive ETag from the stored bytes.
                byte[] data = readAll(k);
                String etag = sha256Hex(data);
                out.add(new CompletedPart(num, "\"" + etag + "\""));
            } catch (NumberFormatException ignored) {}
        }
        return out;
    }

    @Override
    public DownloadUrlResponse requestDownloadUrl(String objectKey, String bucket,
                                                  String jwtToken) throws IOException {
        if (!backend.objectExists(objectKey)) {
            // Could also be a loopback-blob (thumbnail).
            java.io.File blob = backend.getBlobFile(objectKey);
            if (!blob.exists()) {
                throw new IOException("Loopback object missing: " + objectKey);
            }
        }
        return new DownloadUrlResponse(
                LoopbackBackend.SCHEME + "object/" + objectKey, 3600);
    }

    // -------------------- helpers ---------------------

    /** Returns {@code [uploadIdOrObjectKey, partNumberOrEmpty]}. */
    static String[] parseLoopbackUrl(String url) throws IOException {
        if (url == null || !url.startsWith(LoopbackBackend.SCHEME)) {
            throw new IOException("Not a loopback URL: " + url);
        }
        String tail = url.substring(LoopbackBackend.SCHEME.length());
        // tail may be "<uploadId>/<partNumber>" or "object/<objectKey>"
        if (tail.startsWith("object/")) {
            return new String[]{ "object", tail.substring("object/".length()) };
        }
        int slash = tail.lastIndexOf('/');
        if (slash < 0) throw new IOException("Malformed loopback URL: " + url);
        return new String[]{ tail.substring(0, slash), tail.substring(slash + 1) };
    }

    private static byte[] readAll(java.io.File f) throws IOException {
        byte[] buf = new byte[(int) f.length()];
        try (java.io.FileInputStream in = new java.io.FileInputStream(f)) {
            int read = 0, n;
            while (read < buf.length && (n = in.read(buf, read, buf.length - read)) != -1) {
                read += n;
            }
        }
        return buf;
    }

    private static String sha256Hex(byte[] data) {
        try {
            byte[] h = java.security.MessageDigest.getInstance("SHA-256").digest(data);
            StringBuilder sb = new StringBuilder(h.length * 2);
            for (byte b : h) sb.append(String.format("%02x", b));
            return sb.toString();
        } catch (Exception e) {
            return "unknown";
        }
    }
}
