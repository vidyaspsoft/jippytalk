package com.jippytalk.SecureFileTransfer.Storage;

import android.content.ContentValues;
import android.database.Cursor;

import com.jippytalk.SecureFileTransfer.Chunk.ChunkEntry;

import net.zetetic.database.sqlcipher.SQLiteDatabase;

import java.util.ArrayList;
import java.util.List;

/**
 * Thin DAO over {@link TransferStateDatabase}. Pure CRUD — business logic
 * lives in the upload / download workers, this layer just persists state.
 */
public final class TransferStateDao {

    private final TransferStateDatabase helper;

    public TransferStateDao(TransferStateDatabase helper) {
        this.helper = helper;
    }

    // -------------------- Uploads ---------------------

    /**
     * Inserts a new upload row in CREATED state. Returns the new row's
     * primary key, which becomes the parent FK for {@code upload_parts}.
     */
    public long insertUpload(String messageId,
                             String localPath,
                             String fileName,
                             String mimeType,
                             long plaintextSize,
                             int chunkSize,
                             byte[] keyWrapped,
                             byte[] baseIv,
                             String ivDerivation) {
        long now = System.currentTimeMillis();
        ContentValues v = new ContentValues();
        v.put(TransferStateDatabase.COL_UP_MESSAGE_ID,      messageId);
        v.put(TransferStateDatabase.COL_UP_LOCAL_PATH,      localPath);
        v.put(TransferStateDatabase.COL_UP_FILE_NAME,       fileName);
        v.put(TransferStateDatabase.COL_UP_MIME,            mimeType);
        v.put(TransferStateDatabase.COL_UP_PLAINTEXT_SIZE,  plaintextSize);
        v.put(TransferStateDatabase.COL_UP_CHUNK_SIZE,      chunkSize);
        v.put(TransferStateDatabase.COL_UP_KEY_WRAPPED,     keyWrapped);
        v.put(TransferStateDatabase.COL_UP_BASE_IV,         baseIv);
        v.put(TransferStateDatabase.COL_UP_IV_DERIVATION,   ivDerivation);
        v.put(TransferStateDatabase.COL_UP_STATUS,          TransferStatus.CREATED);
        v.put(TransferStateDatabase.COL_UP_CREATED_AT,      now);
        v.put(TransferStateDatabase.COL_UP_UPDATED_AT,      now);
        return helper.getWritableDatabase()
                .insertOrThrow(TransferStateDatabase.TABLE_UPLOADS, null, v);
    }

    public void updateUploadStatus(long uploadId, int status, String error) {
        ContentValues v = new ContentValues();
        v.put(TransferStateDatabase.COL_UP_STATUS,      status);
        v.put(TransferStateDatabase.COL_UP_LAST_ERROR,  error);
        v.put(TransferStateDatabase.COL_UP_UPDATED_AT,  System.currentTimeMillis());
        helper.getWritableDatabase().update(
                TransferStateDatabase.TABLE_UPLOADS,
                v,
                TransferStateDatabase.COL_UP_ID + " = ?",
                new String[]{ String.valueOf(uploadId) });
    }

    public void updateUploadS3Identifiers(long uploadId,
                                          String s3UploadId,
                                          String bucket,
                                          String objectKey) {
        ContentValues v = new ContentValues();
        v.put(TransferStateDatabase.COL_UP_S3_UPLOAD_ID,  s3UploadId);
        v.put(TransferStateDatabase.COL_UP_BUCKET,        bucket);
        v.put(TransferStateDatabase.COL_UP_OBJECT_KEY,    objectKey);
        v.put(TransferStateDatabase.COL_UP_UPDATED_AT,    System.currentTimeMillis());
        helper.getWritableDatabase().update(
                TransferStateDatabase.TABLE_UPLOADS,
                v,
                TransferStateDatabase.COL_UP_ID + " = ?",
                new String[]{ String.valueOf(uploadId) });
    }

    public void updateUploadFileSummary(long uploadId,
                                        long ciphertextSize,
                                        int totalChunks,
                                        byte[] fileSha256) {
        ContentValues v = new ContentValues();
        v.put(TransferStateDatabase.COL_UP_CIPHERTEXT_SIZE,  ciphertextSize);
        v.put(TransferStateDatabase.COL_UP_TOTAL_CHUNKS,     totalChunks);
        v.put(TransferStateDatabase.COL_UP_FILE_SHA256,      fileSha256);
        v.put(TransferStateDatabase.COL_UP_UPDATED_AT,       System.currentTimeMillis());
        helper.getWritableDatabase().update(
                TransferStateDatabase.TABLE_UPLOADS,
                v,
                TransferStateDatabase.COL_UP_ID + " = ?",
                new String[]{ String.valueOf(uploadId) });
    }

    /**
     * Returns rows that need to be resumed on app launch — anything not
     * in a terminal state (SENT, FAILED, CANCELLED, ABORTED).
     */
    public List<UploadRow> findResumableUploads() {
        Cursor c = helper.getReadableDatabase().query(
                TransferStateDatabase.TABLE_UPLOADS,
                null,
                TransferStateDatabase.COL_UP_STATUS + " < ?",
                new String[]{ String.valueOf(TransferStatus.SENT) },
                null, null,
                TransferStateDatabase.COL_UP_CREATED_AT + " ASC");
        return readUploadRows(c);
    }

    public UploadRow findUploadByMessageId(String messageId) {
        Cursor c = helper.getReadableDatabase().query(
                TransferStateDatabase.TABLE_UPLOADS,
                null,
                TransferStateDatabase.COL_UP_MESSAGE_ID + " = ?",
                new String[]{ messageId },
                null, null, null);
        List<UploadRow> rows = readUploadRows(c);
        return rows.isEmpty() ? null : rows.get(0);
    }

    private List<UploadRow> readUploadRows(Cursor c) {
        List<UploadRow> out = new ArrayList<>();
        try {
            while (c.moveToNext()) {
                UploadRow r = new UploadRow();
                r.id                =   c.getLong(c.getColumnIndexOrThrow(TransferStateDatabase.COL_UP_ID));
                r.messageId         =   c.getString(c.getColumnIndexOrThrow(TransferStateDatabase.COL_UP_MESSAGE_ID));
                r.localPath         =   c.getString(c.getColumnIndexOrThrow(TransferStateDatabase.COL_UP_LOCAL_PATH));
                r.fileName          =   c.getString(c.getColumnIndexOrThrow(TransferStateDatabase.COL_UP_FILE_NAME));
                r.mimeType          =   c.getString(c.getColumnIndexOrThrow(TransferStateDatabase.COL_UP_MIME));
                r.plaintextSize     =   c.getLong(c.getColumnIndexOrThrow(TransferStateDatabase.COL_UP_PLAINTEXT_SIZE));
                r.ciphertextSize    =   c.getLong(c.getColumnIndexOrThrow(TransferStateDatabase.COL_UP_CIPHERTEXT_SIZE));
                r.chunkSize         =   c.getInt(c.getColumnIndexOrThrow(TransferStateDatabase.COL_UP_CHUNK_SIZE));
                r.totalChunks       =   c.getInt(c.getColumnIndexOrThrow(TransferStateDatabase.COL_UP_TOTAL_CHUNKS));
                r.keyWrapped        =   c.getBlob(c.getColumnIndexOrThrow(TransferStateDatabase.COL_UP_KEY_WRAPPED));
                r.baseIv            =   c.getBlob(c.getColumnIndexOrThrow(TransferStateDatabase.COL_UP_BASE_IV));
                r.ivDerivation      =   c.getString(c.getColumnIndexOrThrow(TransferStateDatabase.COL_UP_IV_DERIVATION));
                r.fileSha256        =   c.getBlob(c.getColumnIndexOrThrow(TransferStateDatabase.COL_UP_FILE_SHA256));
                r.s3UploadId        =   c.getString(c.getColumnIndexOrThrow(TransferStateDatabase.COL_UP_S3_UPLOAD_ID));
                r.bucket            =   c.getString(c.getColumnIndexOrThrow(TransferStateDatabase.COL_UP_BUCKET));
                r.objectKey         =   c.getString(c.getColumnIndexOrThrow(TransferStateDatabase.COL_UP_OBJECT_KEY));
                r.status            =   c.getInt(c.getColumnIndexOrThrow(TransferStateDatabase.COL_UP_STATUS));
                r.lastError         =   c.getString(c.getColumnIndexOrThrow(TransferStateDatabase.COL_UP_LAST_ERROR));
                out.add(r);
            }
        } finally {
            c.close();
        }
        return out;
    }

    // -------------------- Upload parts ---------------------

    public void insertUploadPart(long uploadId, ChunkEntry e, String presignedUrl) {
        ContentValues v = new ContentValues();
        v.put(TransferStateDatabase.COL_PART_UPLOAD_ID_FK,    uploadId);
        v.put(TransferStateDatabase.COL_PART_INDEX,           e.getIndex());
        v.put(TransferStateDatabase.COL_PART_OFFSET,          e.getPlaintextOffset());
        v.put(TransferStateDatabase.COL_PART_PLAINTEXT_SIZE,  e.getPlaintextSize());
        v.put(TransferStateDatabase.COL_PART_CIPHERTEXT_SIZE, e.getCiphertextSize());
        v.put(TransferStateDatabase.COL_PART_PLAIN_SHA256,    e.getPlaintextSha256());
        v.put(TransferStateDatabase.COL_PART_PRESIGNED_URL,   presignedUrl);
        v.put(TransferStateDatabase.COL_PART_UPLOADED,        e.isUploaded() ? 1 : 0);
        v.put(TransferStateDatabase.COL_PART_ETAG,            e.getETag());
        helper.getWritableDatabase().insertWithOnConflict(
                TransferStateDatabase.TABLE_UPLOAD_PARTS,
                null, v, SQLiteDatabase.CONFLICT_REPLACE);
    }

    public void markUploadPartDone(long uploadId, long chunkIndex, String etag) {
        ContentValues v = new ContentValues();
        v.put(TransferStateDatabase.COL_PART_UPLOADED,         1);
        v.put(TransferStateDatabase.COL_PART_ETAG,             etag);
        v.put(TransferStateDatabase.COL_PART_LAST_ATTEMPT_AT,  System.currentTimeMillis());
        helper.getWritableDatabase().update(
                TransferStateDatabase.TABLE_UPLOAD_PARTS,
                v,
                TransferStateDatabase.COL_PART_UPLOAD_ID_FK + " = ? AND "
                        + TransferStateDatabase.COL_PART_INDEX + " = ?",
                new String[]{ String.valueOf(uploadId), String.valueOf(chunkIndex) });
    }

    public List<ChunkEntry> loadUploadParts(long uploadId) {
        List<ChunkEntry> out = new ArrayList<>();
        Cursor c = helper.getReadableDatabase().query(
                TransferStateDatabase.TABLE_UPLOAD_PARTS,
                null,
                TransferStateDatabase.COL_PART_UPLOAD_ID_FK + " = ?",
                new String[]{ String.valueOf(uploadId) },
                null, null,
                TransferStateDatabase.COL_PART_INDEX + " ASC");
        try {
            while (c.moveToNext()) {
                ChunkEntry e = new ChunkEntry(
                        c.getLong(c.getColumnIndexOrThrow(TransferStateDatabase.COL_PART_INDEX)),
                        c.getLong(c.getColumnIndexOrThrow(TransferStateDatabase.COL_PART_OFFSET)),
                        c.getInt(c.getColumnIndexOrThrow(TransferStateDatabase.COL_PART_PLAINTEXT_SIZE)),
                        c.getInt(c.getColumnIndexOrThrow(TransferStateDatabase.COL_PART_CIPHERTEXT_SIZE)),
                        c.getBlob(c.getColumnIndexOrThrow(TransferStateDatabase.COL_PART_PLAIN_SHA256)));
                int uploaded = c.getInt(c.getColumnIndexOrThrow(TransferStateDatabase.COL_PART_UPLOADED));
                if (uploaded == 1) {
                    e.markUploaded(c.getString(c.getColumnIndexOrThrow(TransferStateDatabase.COL_PART_ETAG)));
                }
                out.add(e);
            }
        } finally {
            c.close();
        }
        return out;
    }

    // -------------------- Downloads ---------------------

    /** Inserts (or replaces) the download row created when an inbound
     *  {@code secure_file} event has been Signal-decrypted. */
    public long upsertDownload(String messageId,
                               String localDest,
                               String fileName,
                               String mimeType,
                               long plaintextSize,
                               byte[] keyWrapped,
                               byte[] baseIv,
                               String ivDerivation,
                               byte[] fileSha256,
                               int totalChunks,
                               int chunkSize) {
        long now = System.currentTimeMillis();
        ContentValues v = new ContentValues();
        v.put(TransferStateDatabase.COL_DL_MESSAGE_ID,      messageId);
        v.put(TransferStateDatabase.COL_DL_LOCAL_DEST,      localDest);
        v.put(TransferStateDatabase.COL_DL_FILE_NAME,       fileName);
        v.put(TransferStateDatabase.COL_DL_MIME,            mimeType);
        v.put(TransferStateDatabase.COL_DL_PLAINTEXT_SIZE,  plaintextSize);
        v.put(TransferStateDatabase.COL_DL_KEY_WRAPPED,     keyWrapped);
        v.put(TransferStateDatabase.COL_DL_BASE_IV,         baseIv);
        v.put(TransferStateDatabase.COL_DL_IV_DERIVATION,   ivDerivation);
        v.put(TransferStateDatabase.COL_DL_FILE_SHA256,     fileSha256);
        v.put(TransferStateDatabase.COL_DL_TOTAL_CHUNKS,    totalChunks);
        v.put(TransferStateDatabase.COL_DL_CHUNK_SIZE,      chunkSize);
        v.put(TransferStateDatabase.COL_DL_STATUS,          TransferStatus.DL_CREATED);
        v.put(TransferStateDatabase.COL_DL_CREATED_AT,      now);
        v.put(TransferStateDatabase.COL_DL_UPDATED_AT,      now);
        return helper.getWritableDatabase().insertWithOnConflict(
                TransferStateDatabase.TABLE_DOWNLOADS, null, v,
                SQLiteDatabase.CONFLICT_REPLACE);
    }

    public void updateDownloadStatus(long downloadId, int status, String error) {
        ContentValues v = new ContentValues();
        v.put(TransferStateDatabase.COL_DL_STATUS,      status);
        v.put(TransferStateDatabase.COL_DL_LAST_ERROR,  error);
        v.put(TransferStateDatabase.COL_DL_UPDATED_AT,  System.currentTimeMillis());
        helper.getWritableDatabase().update(
                TransferStateDatabase.TABLE_DOWNLOADS,
                v,
                TransferStateDatabase.COL_DL_ID + " = ?",
                new String[]{ String.valueOf(downloadId) });
    }

    public DownloadRow findDownloadByMessageId(String messageId) {
        Cursor c = helper.getReadableDatabase().query(
                TransferStateDatabase.TABLE_DOWNLOADS,
                null,
                TransferStateDatabase.COL_DL_MESSAGE_ID + " = ?",
                new String[]{ messageId },
                null, null, null);
        try {
            if (!c.moveToNext()) return null;
            DownloadRow r = new DownloadRow();
            r.id            =   c.getLong(c.getColumnIndexOrThrow(TransferStateDatabase.COL_DL_ID));
            r.messageId     =   c.getString(c.getColumnIndexOrThrow(TransferStateDatabase.COL_DL_MESSAGE_ID));
            r.localDest     =   c.getString(c.getColumnIndexOrThrow(TransferStateDatabase.COL_DL_LOCAL_DEST));
            r.fileName      =   c.getString(c.getColumnIndexOrThrow(TransferStateDatabase.COL_DL_FILE_NAME));
            r.mimeType      =   c.getString(c.getColumnIndexOrThrow(TransferStateDatabase.COL_DL_MIME));
            r.plaintextSize =   c.getLong(c.getColumnIndexOrThrow(TransferStateDatabase.COL_DL_PLAINTEXT_SIZE));
            r.keyWrapped    =   c.getBlob(c.getColumnIndexOrThrow(TransferStateDatabase.COL_DL_KEY_WRAPPED));
            r.baseIv        =   c.getBlob(c.getColumnIndexOrThrow(TransferStateDatabase.COL_DL_BASE_IV));
            r.ivDerivation  =   c.getString(c.getColumnIndexOrThrow(TransferStateDatabase.COL_DL_IV_DERIVATION));
            r.fileSha256    =   c.getBlob(c.getColumnIndexOrThrow(TransferStateDatabase.COL_DL_FILE_SHA256));
            r.totalChunks   =   c.getInt(c.getColumnIndexOrThrow(TransferStateDatabase.COL_DL_TOTAL_CHUNKS));
            r.chunkSize     =   c.getInt(c.getColumnIndexOrThrow(TransferStateDatabase.COL_DL_CHUNK_SIZE));
            r.status        =   c.getInt(c.getColumnIndexOrThrow(TransferStateDatabase.COL_DL_STATUS));
            r.lastError     =   c.getString(c.getColumnIndexOrThrow(TransferStateDatabase.COL_DL_LAST_ERROR));
            return r;
        } finally {
            c.close();
        }
    }

    public void insertDownloadPart(long downloadId, ChunkEntry e, String url) {
        ContentValues v = new ContentValues();
        v.put(TransferStateDatabase.COL_DPART_DOWNLOAD_ID_FK, downloadId);
        v.put(TransferStateDatabase.COL_DPART_INDEX,          e.getIndex());
        v.put(TransferStateDatabase.COL_DPART_URL,            url);
        v.put(TransferStateDatabase.COL_DPART_PLAINTEXT_SIZE, e.getPlaintextSize());
        v.put(TransferStateDatabase.COL_DPART_CIPHERTEXT_SIZE,e.getCiphertextSize());
        v.put(TransferStateDatabase.COL_DPART_PLAIN_SHA256,   e.getPlaintextSha256());
        helper.getWritableDatabase().insertWithOnConflict(
                TransferStateDatabase.TABLE_DOWNLOAD_PARTS, null, v,
                SQLiteDatabase.CONFLICT_REPLACE);
    }

    public void markDownloadPartDone(long downloadId, long chunkIndex) {
        ContentValues v = new ContentValues();
        v.put(TransferStateDatabase.COL_DPART_DOWNLOADED,        1);
        v.put(TransferStateDatabase.COL_DPART_DECRYPTED,         1);
        v.put(TransferStateDatabase.COL_DPART_LAST_ATTEMPT_AT,   System.currentTimeMillis());
        helper.getWritableDatabase().update(
                TransferStateDatabase.TABLE_DOWNLOAD_PARTS,
                v,
                TransferStateDatabase.COL_DPART_DOWNLOAD_ID_FK + " = ? AND "
                        + TransferStateDatabase.COL_DPART_INDEX + " = ?",
                new String[]{ String.valueOf(downloadId), String.valueOf(chunkIndex) });
    }

    // -------------------- Row holder ---------------------

    public static final class DownloadRow {
        public long     id;
        public String   messageId;
        public String   localDest;
        public String   fileName;
        public String   mimeType;
        public long     plaintextSize;
        public byte[]   keyWrapped;
        public byte[]   baseIv;
        public String   ivDerivation;
        public byte[]   fileSha256;
        public int      totalChunks;
        public int      chunkSize;
        public int      status;
        public String   lastError;
    }

    public static final class UploadRow {
        public long     id;
        public String   messageId;
        public String   localPath;
        public String   fileName;
        public String   mimeType;
        public long     plaintextSize;
        public long     ciphertextSize;
        public int      chunkSize;
        public int      totalChunks;
        public byte[]   keyWrapped;
        public byte[]   baseIv;
        public String   ivDerivation;
        public byte[]   fileSha256;
        public String   s3UploadId;
        public String   bucket;
        public String   objectKey;
        public int      status;
        public String   lastError;
    }
}
