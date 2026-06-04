package com.jippytalk.SecureFileTransfer.Upload;

import android.util.Log;

import com.jippytalk.API;
import com.jippytalk.Common.ApiLogger;
import com.jippytalk.Extras;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.io.BufferedReader;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.OutputStream;
import java.io.OutputStreamWriter;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Talks to the backend's S3-multipart endpoints. Pure HTTP — no S3 SDK,
 * no AWS credentials on the device. The four operations match the SOW
 * (§ Backend & Cloud Infrastructure → S3 Multipart):
 *
 * <ol>
 *   <li>{@link #initiate(InitiateRequest, String)} — POST /multipart/initiate</li>
 *   <li>{@link #uploadPart(String, byte[], AtomicBoolean)} — PUT to a presigned URL</li>
 *   <li>{@link #complete(CompleteRequest, String)} — POST /multipart/complete</li>
 *   <li>{@link #abort(String, String, String)} — POST /multipart/abort</li>
 * </ol>
 *
 * <p>All methods are blocking and run on the caller's thread. The upload
 * worker schedules them on a WorkManager-backed background executor.
 */
public class MultipartUploadClient {

    private static final int CONNECT_TIMEOUT_MS = 10_000;   // 10 s
    private static final int READ_TIMEOUT_MS    = 60_000;   // 60 s
    private static final int CHUNK_BUF_SIZE     = 64 * 1024;

    public MultipartUploadClient() { /* stateless */ }

    // ============================================================
    //  1. Initiate
    // ============================================================

    /**
     * Asks the backend to create an S3 multipart upload and pre-sign one
     * URL per part. The number of parts is known in advance because
     * chunking is fully deterministic — see
     * {@link com.jippytalk.SecureFileTransfer.Chunk.ChunkEngine}.
     */
    public MultipartUploadResponse initiate(InitiateRequest req, String jwtToken)
            throws IOException, JSONException {

        JSONObject body = new JSONObject();
        body.put("file_size",    req.ciphertextSize);
        body.put("part_count",   req.partCount);
        body.put("part_size",    req.partSize);
        body.put("content_type", req.contentType == null ? "application/octet-stream" : req.contentType);

        String responseBody = httpJson("POST", API.SFT_MULTIPART_INITIATE, body.toString(), jwtToken);
        JSONObject root = new JSONObject(responseBody);

        JSONArray  partsJson = root.getJSONArray("parts");
        List<MultipartUploadResponse.PartUrl> parts = new ArrayList<>(partsJson.length());
        for (int i = 0; i < partsJson.length(); i++) {
            JSONObject p = partsJson.getJSONObject(i);
            parts.add(new MultipartUploadResponse.PartUrl(
                    p.getInt("part_number"),
                    p.getString("presigned_url")));
        }

        return new MultipartUploadResponse(
                root.getString("upload_id"),
                root.optString("bucket", ""),
                root.getString("object_key"),
                parts,
                root.optLong("expires_in_seconds", 3600));
    }

    // ============================================================
    //  2. Upload one part to its presigned URL
    // ============================================================

    /**
     * Streams a single ciphertext part to its presigned PUT URL.
     *
     * @param presignedUrl URL from {@link MultipartUploadResponse.PartUrl}
     * @param ciphertext   the encrypted chunk bytes
     * @param cancelFlag   checked between writes; aborts immediately if set
     * @return the {@code ETag} returned by S3 (without quotes), or null
     *         on cancel
     */
    public String uploadPart(String presignedUrl, byte[] ciphertext,
                             AtomicBoolean cancelFlag) throws IOException {
        if (cancelFlag != null && cancelFlag.get()) return null;

        long startTime = ApiLogger.logRequestMeta("PUT", presignedUrl,
                ciphertext.length + " bytes (S3 part upload)", null);
        HttpURLConnection conn = (HttpURLConnection) new URL(presignedUrl).openConnection();
        conn.setRequestMethod("PUT");
        conn.setDoOutput(true);
        conn.setFixedLengthStreamingMode(ciphertext.length);
        conn.setRequestProperty("Content-Type", "application/octet-stream");
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);

        try (OutputStream out = conn.getOutputStream();
             ByteArrayInputStream src = new ByteArrayInputStream(ciphertext)) {

            byte[] buf = new byte[CHUNK_BUF_SIZE];
            int n;
            while ((n = src.read(buf)) != -1) {
                if (cancelFlag != null && cancelFlag.get()) {
                    conn.disconnect();
                    return null;
                }
                out.write(buf, 0, n);
            }
            out.flush();
        }

        int code = conn.getResponseCode();
        ApiLogger.logResponseMeta("PUT", presignedUrl, code, null, startTime);
        if (code < 200 || code >= 300) {
            String err = drain(conn.getErrorStream());
            conn.disconnect();
            throw new IOException("S3 part PUT failed " + code + ": " + err);
        }
        // S3 wraps the ETag in double quotes; the /complete call wants it as-is.
        String etag = conn.getHeaderField("ETag");
        conn.disconnect();
        if (etag == null) {
            throw new IOException("S3 part PUT 200 but missing ETag header");
        }
        return etag;
    }

    // ============================================================
    //  3. Complete
    // ============================================================

    /**
     * Sends the full ETag list back so the backend can call S3's
     * {@code CompleteMultipartUpload} and stitch the parts into one object.
     */
    public void complete(CompleteRequest req, String jwtToken)
            throws IOException, JSONException {

        JSONArray parts = new JSONArray();
        for (CompletedPart p : req.parts) {
            JSONObject po = new JSONObject();
            po.put("part_number", p.partNumber);
            po.put("etag",        p.eTag);
            parts.put(po);
        }

        JSONObject body = new JSONObject();
        body.put("upload_id",   req.uploadId);
        body.put("object_key",  req.objectKey);
        body.put("bucket",      req.bucket);
        body.put("parts",       parts);

        httpJson("POST", API.SFT_MULTIPART_COMPLETE, body.toString(), jwtToken);
    }

    // ============================================================
    //  4. Abort (called on cancel / unrecoverable failure)
    // ============================================================

    public void abort(String uploadId, String objectKey, String jwtToken) {
        try {
            JSONObject body = new JSONObject();
            body.put("upload_id",   uploadId);
            body.put("object_key",  objectKey);
            httpJson("POST", API.SFT_MULTIPART_ABORT, body.toString(), jwtToken);
        } catch (Exception e) {
            // Best-effort. S3 lifecycle policy will eventually clean up
            // any orphaned multipart uploads.
            Log.e(Extras.LOG_MESSAGE, "Multipart abort failed (non-fatal): " + e.getMessage());
        }
    }

    // ============================================================
    //  Receiver-side: request a presigned GET for the whole object
    // ============================================================

    /**
     * Asks the backend for a presigned GET URL for an existing object,
     * so the receiver can do ranged downloads of each chunk.
     */
    public DownloadUrlResponse requestDownloadUrl(String objectKey,
                                                  String bucket,
                                                  String jwtToken)
            throws IOException, JSONException {

        JSONObject body = new JSONObject();
        body.put("object_key",   objectKey);
        body.put("bucket",       bucket == null ? "" : bucket);

        String responseBody = httpJson("POST", API.SFT_MULTIPART_DOWNLOAD,
                body.toString(), jwtToken);
        JSONObject root = new JSONObject(responseBody);

        return new DownloadUrlResponse(
                root.getString("presigned_url"),
                root.optLong("expires_in_seconds", 3600));
    }

    public static final class DownloadUrlResponse {
        public final String presignedUrl;
        public final long   expiresInSeconds;

        public DownloadUrlResponse(String presignedUrl, long expiresInSeconds) {
            this.presignedUrl       =   presignedUrl;
            this.expiresInSeconds   =   expiresInSeconds;
        }
    }

    // ============================================================
    //  Bonus: list already-uploaded parts (for resume after app kill)
    // ============================================================

    /**
     * Returns ETags for parts S3 has already received, so the worker can
     * skip re-uploading them after an app restart.
     */
    public List<CompletedPart> listAlreadyUploadedParts(String uploadId, String jwtToken)
            throws IOException, JSONException {

        String url = API.SFT_MULTIPART_PARTS + uploadId + "/parts";
        String responseBody = httpJson("GET", url, null, jwtToken);
        JSONObject root  = new JSONObject(responseBody);
        JSONArray  parts = root.optJSONArray("parts");
        List<CompletedPart> out = new ArrayList<>();
        if (parts != null) {
            for (int i = 0; i < parts.length(); i++) {
                JSONObject p = parts.getJSONObject(i);
                out.add(new CompletedPart(p.getInt("part_number"), p.getString("etag")));
            }
        }
        return out;
    }

    // ============================================================
    //  HTTP helper
    // ============================================================

    private String httpJson(String method, String url, String body, String jwtToken)
            throws IOException {
        long startTime = ApiLogger.logRequest(method, url, body, jwtToken);
        HttpURLConnection conn = (HttpURLConnection) new URL(url).openConnection();
        conn.setRequestMethod(method);
        conn.setConnectTimeout(CONNECT_TIMEOUT_MS);
        conn.setReadTimeout(READ_TIMEOUT_MS);
        if (jwtToken != null && !jwtToken.isEmpty()) {
            conn.setRequestProperty("Authorization", "Bearer " + jwtToken);
        }
        conn.setRequestProperty("Accept", "application/json");

        if (body != null) {
            conn.setRequestProperty("Content-Type", "application/json");
            conn.setDoOutput(true);
            try (OutputStreamWriter w = new OutputStreamWriter(conn.getOutputStream(),
                    StandardCharsets.UTF_8)) {
                w.write(body);
                w.flush();
            }
        }

        int code = conn.getResponseCode();
        InputStream src = (code >= 200 && code < 300)
                ? conn.getInputStream() : conn.getErrorStream();
        String responseBody = drain(src);
        conn.disconnect();
        ApiLogger.logResponse(method, url, code, responseBody, startTime);

        if (code < 200 || code >= 300) {
            throw new IOException(method + " " + url + " → " + code + ": " + responseBody);
        }
        return responseBody;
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

    // ============================================================
    //  Request / response value objects
    // ============================================================

    public static final class InitiateRequest {
        public final long   ciphertextSize;
        public final int    partCount;
        public final int    partSize;
        public final String contentType;

        public InitiateRequest(long ciphertextSize, int partCount,
                               int partSize, String contentType) {
            this.ciphertextSize = ciphertextSize;
            this.partCount      = partCount;
            this.partSize       = partSize;
            this.contentType    = contentType;
        }
    }

    public static final class CompleteRequest {
        public final String              uploadId;
        public final String              objectKey;
        public final String              bucket;
        public final List<CompletedPart> parts;

        public CompleteRequest(String uploadId, String objectKey,
                               String bucket, List<CompletedPart> parts) {
            this.uploadId   = uploadId;
            this.objectKey  = objectKey;
            this.bucket     = bucket;
            this.parts      = parts;
        }
    }

    public static final class CompletedPart {
        public final int    partNumber;
        public final String eTag;

        public CompletedPart(int partNumber, String eTag) {
            this.partNumber = partNumber;
            this.eTag       = eTag;
        }
    }
}
