package com.jippytalk.SecureFileTransfer.Metadata;

import android.util.Base64;

import com.jippytalk.SecureFileTransfer.Chunk.ChunkEntry;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.List;

/**
 * JSON ↔ {@link TransferMetadata} (de)serialiser.
 *
 * <p>Output is the canonical JSON representation that gets handed to
 * Signal Protocol for E2EE encryption. Forward-compat: unknown JSON
 * fields are silently ignored on read; {@link TransferMetadata#getSchemaVersion()}
 * tells the receiver which fields it can safely rely on.
 */
public final class MetadataCodec {

    private MetadataCodec() { /* static utility */ }

    // -------------------- Serialise (sender) ---------------------

    public static String toJson(TransferMetadata m) throws JSONException {
        JSONObject root = new JSONObject();

        root.put("version",          m.getSchemaVersion());
        root.put("iv_derivation",    m.getIvDerivation());
        root.put("key_b64",          m.getKeyB64());
        root.put("base_iv_b64",      m.getBaseIvB64());
        root.put("file_name",        m.getFileName());
        root.put("mime_type",        m.getMimeType() == null ? "" : m.getMimeType());
        root.put("plaintext_size",   m.getPlaintextSize());
        root.put("ciphertext_size",  m.getCiphertextSize());
        root.put("chunk_size",       m.getChunkSize());
        root.put("total_chunks",     m.getTotalChunks());
        root.put("file_sha256_b64",  m.getFileSha256B64());
        root.put("upload_id",        m.getUploadId() == null ? "" : m.getUploadId());

        JSONArray keys = new JSONArray();
        for (String k : m.getObjectKeys()) keys.put(k);
        root.put("object_keys", keys);

        JSONArray chunks = new JSONArray();
        for (ChunkEntry e : m.getChunks()) {
            JSONObject c = new JSONObject();
            c.put("index",            e.getIndex());
            c.put("offset",           e.getPlaintextOffset());
            c.put("plaintext_size",   e.getPlaintextSize());
            c.put("ciphertext_size",  e.getCiphertextSize());
            c.put("sha256_b64",
                    Base64.encodeToString(e.getPlaintextSha256(), Base64.NO_WRAP));
            if (e.getETag() != null) {
                c.put("etag", e.getETag());
            }
            chunks.put(c);
        }
        root.put("chunks", chunks);

        if (m.getThumb() != null) {
            TransferMetadata.ThumbnailMetadata t = m.getThumb();
            JSONObject tj = new JSONObject();
            tj.put("key_b64",                  t.keyB64);
            tj.put("iv_b64",                   t.ivB64);
            tj.put("url",                      t.url);
            tj.put("ciphertext_sha256_b64",    t.ciphertextSha256B64);
            root.put("thumb", tj);
        }
        if (m.getExpiryEpochMs() != null) {
            root.put("expiry_epoch_ms", m.getExpiryEpochMs());
        }

        return root.toString();
    }

    // -------------------- Deserialise (receiver) ---------------------

    public static TransferMetadata fromJson(String json) throws JSONException {
        JSONObject root = new JSONObject(json);

        int version = root.optInt("version", TransferMetadata.CURRENT_SCHEMA_VERSION);

        // Parse chunks array → ChunkEntry list.
        List<ChunkEntry> chunkList = new ArrayList<>();
        JSONArray chunks = root.optJSONArray("chunks");
        if (chunks != null) {
            for (int i = 0; i < chunks.length(); i++) {
                JSONObject c = chunks.getJSONObject(i);
                byte[] hash = Base64.decode(c.getString("sha256_b64"), Base64.NO_WRAP);
                ChunkEntry e = new ChunkEntry(
                        c.getLong("index"),
                        c.getLong("offset"),
                        c.getInt("plaintext_size"),
                        c.getInt("ciphertext_size"),
                        hash);
                if (c.has("etag")) {
                    e.markUploaded(c.getString("etag"));
                }
                chunkList.add(e);
            }
        }

        // Object keys array.
        List<String> keys = new ArrayList<>();
        JSONArray ka = root.optJSONArray("object_keys");
        if (ka != null) {
            for (int i = 0; i < ka.length(); i++) keys.add(ka.getString(i));
        }

        // Optional thumbnail block.
        TransferMetadata.ThumbnailMetadata thumb = null;
        if (root.has("thumb")) {
            JSONObject tj = root.getJSONObject("thumb");
            thumb = new TransferMetadata.ThumbnailMetadata(
                    tj.optString("key_b64", ""),
                    tj.optString("iv_b64", ""),
                    tj.optString("url", ""),
                    tj.optString("ciphertext_sha256_b64", ""));
        }

        Long expiry = null;
        if (root.has("expiry_epoch_ms")) {
            expiry = root.getLong("expiry_epoch_ms");
        }

        return TransferMetadata.builder()
                .schemaVersion(version)
                .ivDerivation(root.getString("iv_derivation"))
                .keyB64(root.getString("key_b64"))
                .baseIvB64(root.getString("base_iv_b64"))
                .fileName(root.getString("file_name"))
                .mimeType(root.optString("mime_type", ""))
                .plaintextSize(root.getLong("plaintext_size"))
                .ciphertextSize(root.getLong("ciphertext_size"))
                .chunkSize(root.getInt("chunk_size"))
                .totalChunks(root.getInt("total_chunks"))
                .fileSha256B64(root.getString("file_sha256_b64"))
                .chunks(chunkList)
                .uploadId(root.optString("upload_id", ""))
                .objectKeys(keys)
                .thumb(thumb)
                .expiryEpochMs(expiry)
                .build();
    }
}
