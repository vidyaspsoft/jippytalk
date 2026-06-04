package com.jippytalk.SecureFileTransfer.Storage;

import android.content.Context;

import net.zetetic.database.sqlcipher.SQLiteDatabase;
import net.zetetic.database.sqlcipher.SQLiteOpenHelper;

/**
 * Encrypted SQLite database that survives app kills with the per-upload
 * state needed for resume:
 *
 * <ul>
 *   <li><b>uploads</b> — one row per outbound file. Holds the {@code
 *       message_id}, the picked URI's local sent-folder copy, the per-file
 *       AES key (still wrapped by the Android Keystore), the base IV, the
 *       multipart {@code upload_id}, total chunk count, and the current
 *       lifecycle status.</li>
 *   <li><b>upload_parts</b> — one row per chunk: chunk index, byte offset,
 *       size, plaintext SHA-256, and the S3 ETag once the part PUT
 *       succeeded. The receiver-equivalent {@code download_parts} reuses
 *       the same shape on the receive side.</li>
 *   <li><b>downloads</b> + <b>download_parts</b> — symmetric tables for
 *       inbound transfers.</li>
 * </ul>
 *
 * <p>This DB is intentionally separate from {@code MessagesDatabase} —
 * file-transfer state is large, fast-changing, and orthogonal to chat
 * persistence. Keeping it in its own file means we can drop / migrate
 * the schema independently without risking the chat history.
 */
public class TransferStateDatabase extends SQLiteOpenHelper {

    public static final String  DATABASE_NAME       =   "secure_transfer.db";
    public static final int     DATABASE_VERSION    =   1;

    // ---- uploads ----

    public static final String  TABLE_UPLOADS                       =   "uploads";
    public static final String  COL_UP_ID                           =   "_id";
    public static final String  COL_UP_MESSAGE_ID                   =   "message_id";
    public static final String  COL_UP_LOCAL_PATH                   =   "local_path";
    public static final String  COL_UP_FILE_NAME                    =   "file_name";
    public static final String  COL_UP_MIME                         =   "mime_type";
    public static final String  COL_UP_PLAINTEXT_SIZE               =   "plaintext_size";
    public static final String  COL_UP_CIPHERTEXT_SIZE              =   "ciphertext_size";
    public static final String  COL_UP_CHUNK_SIZE                   =   "chunk_size";
    public static final String  COL_UP_TOTAL_CHUNKS                 =   "total_chunks";
    public static final String  COL_UP_KEY_WRAPPED                  =   "key_wrapped"; // Keystore-wrapped AES key
    public static final String  COL_UP_BASE_IV                      =   "base_iv";     // raw 12 bytes
    public static final String  COL_UP_IV_DERIVATION                =   "iv_derivation";
    public static final String  COL_UP_FILE_SHA256                  =   "file_sha256";
    public static final String  COL_UP_S3_UPLOAD_ID                 =   "s3_upload_id";
    public static final String  COL_UP_BUCKET                       =   "bucket";
    public static final String  COL_UP_OBJECT_KEY                   =   "object_key";
    public static final String  COL_UP_STATUS                       =   "status";       // see TransferStatus
    public static final String  COL_UP_LAST_ERROR                   =   "last_error";
    public static final String  COL_UP_CREATED_AT                   =   "created_at";
    public static final String  COL_UP_UPDATED_AT                   =   "updated_at";

    private static final String CREATE_UPLOADS =
            "CREATE TABLE " + TABLE_UPLOADS + " ("
            + COL_UP_ID                 +   " INTEGER PRIMARY KEY AUTOINCREMENT, "
            + COL_UP_MESSAGE_ID         +   " TEXT NOT NULL UNIQUE, "
            + COL_UP_LOCAL_PATH         +   " TEXT NOT NULL, "
            + COL_UP_FILE_NAME          +   " TEXT NOT NULL, "
            + COL_UP_MIME               +   " TEXT, "
            + COL_UP_PLAINTEXT_SIZE     +   " INTEGER NOT NULL, "
            + COL_UP_CIPHERTEXT_SIZE    +   " INTEGER NOT NULL DEFAULT 0, "
            + COL_UP_CHUNK_SIZE         +   " INTEGER NOT NULL, "
            + COL_UP_TOTAL_CHUNKS       +   " INTEGER NOT NULL DEFAULT 0, "
            + COL_UP_KEY_WRAPPED        +   " BLOB NOT NULL, "
            + COL_UP_BASE_IV            +   " BLOB NOT NULL, "
            + COL_UP_IV_DERIVATION      +   " TEXT NOT NULL, "
            + COL_UP_FILE_SHA256        +   " BLOB, "
            + COL_UP_S3_UPLOAD_ID       +   " TEXT, "
            + COL_UP_BUCKET             +   " TEXT, "
            + COL_UP_OBJECT_KEY         +   " TEXT, "
            + COL_UP_STATUS             +   " INTEGER NOT NULL DEFAULT 0, "
            + COL_UP_LAST_ERROR         +   " TEXT, "
            + COL_UP_CREATED_AT         +   " INTEGER NOT NULL, "
            + COL_UP_UPDATED_AT         +   " INTEGER NOT NULL"
            + ");";

    // ---- upload_parts ----

    public static final String  TABLE_UPLOAD_PARTS              =   "upload_parts";
    public static final String  COL_PART_ID                     =   "_id";
    public static final String  COL_PART_UPLOAD_ID_FK           =   "upload_id_fk";
    public static final String  COL_PART_INDEX                  =   "chunk_index";
    public static final String  COL_PART_OFFSET                 =   "byte_offset";
    public static final String  COL_PART_PLAINTEXT_SIZE         =   "plaintext_size";
    public static final String  COL_PART_CIPHERTEXT_SIZE        =   "ciphertext_size";
    public static final String  COL_PART_PLAIN_SHA256           =   "plaintext_sha256";
    public static final String  COL_PART_PRESIGNED_URL          =   "presigned_url";
    public static final String  COL_PART_ETAG                   =   "etag";
    public static final String  COL_PART_UPLOADED               =   "uploaded";
    public static final String  COL_PART_LAST_ATTEMPT_AT        =   "last_attempt_at";

    private static final String CREATE_UPLOAD_PARTS =
            "CREATE TABLE " + TABLE_UPLOAD_PARTS + " ("
            + COL_PART_ID                 +   " INTEGER PRIMARY KEY AUTOINCREMENT, "
            + COL_PART_UPLOAD_ID_FK       +   " INTEGER NOT NULL, "
            + COL_PART_INDEX              +   " INTEGER NOT NULL, "
            + COL_PART_OFFSET             +   " INTEGER NOT NULL, "
            + COL_PART_PLAINTEXT_SIZE     +   " INTEGER NOT NULL, "
            + COL_PART_CIPHERTEXT_SIZE    +   " INTEGER NOT NULL, "
            + COL_PART_PLAIN_SHA256       +   " BLOB NOT NULL, "
            + COL_PART_PRESIGNED_URL      +   " TEXT, "
            + COL_PART_ETAG               +   " TEXT, "
            + COL_PART_UPLOADED           +   " INTEGER NOT NULL DEFAULT 0, "
            + COL_PART_LAST_ATTEMPT_AT    +   " INTEGER, "
            + "UNIQUE(" + COL_PART_UPLOAD_ID_FK + ", " + COL_PART_INDEX + "), "
            + "FOREIGN KEY(" + COL_PART_UPLOAD_ID_FK + ") REFERENCES "
                + TABLE_UPLOADS + "(" + COL_UP_ID + ") ON DELETE CASCADE"
            + ");";

    // ---- downloads ----

    public static final String  TABLE_DOWNLOADS                 =   "downloads";
    public static final String  COL_DL_ID                       =   "_id";
    public static final String  COL_DL_MESSAGE_ID               =   "message_id";
    public static final String  COL_DL_LOCAL_DEST               =   "local_dest";
    public static final String  COL_DL_FILE_NAME                =   "file_name";
    public static final String  COL_DL_MIME                     =   "mime_type";
    public static final String  COL_DL_PLAINTEXT_SIZE           =   "plaintext_size";
    public static final String  COL_DL_KEY_WRAPPED              =   "key_wrapped";
    public static final String  COL_DL_BASE_IV                  =   "base_iv";
    public static final String  COL_DL_IV_DERIVATION            =   "iv_derivation";
    public static final String  COL_DL_FILE_SHA256              =   "file_sha256";
    public static final String  COL_DL_TOTAL_CHUNKS             =   "total_chunks";
    public static final String  COL_DL_CHUNK_SIZE               =   "chunk_size";
    public static final String  COL_DL_STATUS                   =   "status";
    public static final String  COL_DL_LAST_ERROR               =   "last_error";
    public static final String  COL_DL_CREATED_AT               =   "created_at";
    public static final String  COL_DL_UPDATED_AT               =   "updated_at";

    private static final String CREATE_DOWNLOADS =
            "CREATE TABLE " + TABLE_DOWNLOADS + " ("
            + COL_DL_ID                 +   " INTEGER PRIMARY KEY AUTOINCREMENT, "
            + COL_DL_MESSAGE_ID         +   " TEXT NOT NULL UNIQUE, "
            + COL_DL_LOCAL_DEST         +   " TEXT NOT NULL, "
            + COL_DL_FILE_NAME          +   " TEXT NOT NULL, "
            + COL_DL_MIME               +   " TEXT, "
            + COL_DL_PLAINTEXT_SIZE     +   " INTEGER NOT NULL, "
            + COL_DL_KEY_WRAPPED        +   " BLOB NOT NULL, "
            + COL_DL_BASE_IV            +   " BLOB NOT NULL, "
            + COL_DL_IV_DERIVATION      +   " TEXT NOT NULL, "
            + COL_DL_FILE_SHA256        +   " BLOB NOT NULL, "
            + COL_DL_TOTAL_CHUNKS       +   " INTEGER NOT NULL, "
            + COL_DL_CHUNK_SIZE         +   " INTEGER NOT NULL, "
            + COL_DL_STATUS             +   " INTEGER NOT NULL DEFAULT 0, "
            + COL_DL_LAST_ERROR         +   " TEXT, "
            + COL_DL_CREATED_AT         +   " INTEGER NOT NULL, "
            + COL_DL_UPDATED_AT         +   " INTEGER NOT NULL"
            + ");";

    // ---- download_parts ----

    public static final String  TABLE_DOWNLOAD_PARTS                =   "download_parts";
    public static final String  COL_DPART_ID                        =   "_id";
    public static final String  COL_DPART_DOWNLOAD_ID_FK            =   "download_id_fk";
    public static final String  COL_DPART_INDEX                     =   "chunk_index";
    public static final String  COL_DPART_URL                       =   "url";
    public static final String  COL_DPART_PLAINTEXT_SIZE            =   "plaintext_size";
    public static final String  COL_DPART_CIPHERTEXT_SIZE           =   "ciphertext_size";
    public static final String  COL_DPART_PLAIN_SHA256              =   "plaintext_sha256";
    public static final String  COL_DPART_DOWNLOADED                =   "downloaded";
    public static final String  COL_DPART_DECRYPTED                 =   "decrypted";
    public static final String  COL_DPART_LAST_ATTEMPT_AT           =   "last_attempt_at";

    private static final String CREATE_DOWNLOAD_PARTS =
            "CREATE TABLE " + TABLE_DOWNLOAD_PARTS + " ("
            + COL_DPART_ID                 +   " INTEGER PRIMARY KEY AUTOINCREMENT, "
            + COL_DPART_DOWNLOAD_ID_FK     +   " INTEGER NOT NULL, "
            + COL_DPART_INDEX              +   " INTEGER NOT NULL, "
            + COL_DPART_URL                +   " TEXT, "
            + COL_DPART_PLAINTEXT_SIZE     +   " INTEGER NOT NULL, "
            + COL_DPART_CIPHERTEXT_SIZE    +   " INTEGER NOT NULL, "
            + COL_DPART_PLAIN_SHA256       +   " BLOB NOT NULL, "
            + COL_DPART_DOWNLOADED         +   " INTEGER NOT NULL DEFAULT 0, "
            + COL_DPART_DECRYPTED          +   " INTEGER NOT NULL DEFAULT 0, "
            + COL_DPART_LAST_ATTEMPT_AT    +   " INTEGER, "
            + "UNIQUE(" + COL_DPART_DOWNLOAD_ID_FK + ", " + COL_DPART_INDEX + "), "
            + "FOREIGN KEY(" + COL_DPART_DOWNLOAD_ID_FK + ") REFERENCES "
                + TABLE_DOWNLOADS + "(" + COL_DL_ID + ") ON DELETE CASCADE"
            + ");";

    public TransferStateDatabase(Context context, byte[] passphrase) {
        // The zetetic SQLCipher OpenHelper accepts the passphrase as a
        // raw byte[] — preferred over String because the key is never
        // interned in the JVM string pool. Same treatment as
        // MessagesDatabase / UsersDatabase.
        super(context, DATABASE_NAME, passphrase,
                null, DATABASE_VERSION, 0, null, null, false);
    }

    @Override
    public void onCreate(SQLiteDatabase db) {
        db.execSQL(CREATE_UPLOADS);
        db.execSQL(CREATE_UPLOAD_PARTS);
        db.execSQL(CREATE_DOWNLOADS);
        db.execSQL(CREATE_DOWNLOAD_PARTS);
        db.execSQL("CREATE INDEX idx_uploads_status ON "
                + TABLE_UPLOADS + "(" + COL_UP_STATUS + ");");
        db.execSQL("CREATE INDEX idx_downloads_status ON "
                + TABLE_DOWNLOADS + "(" + COL_DL_STATUS + ");");
    }

    @Override
    public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {
        // First version — nothing to migrate from. Future versions add
        // ALTER TABLE statements gated by the from→to range.
    }

    @Override
    public void onConfigure(SQLiteDatabase db) {
        super.onConfigure(db);
        db.setForeignKeyConstraintsEnabled(true);
    }
}
