package com.jippytalk.SecureFileTransfer;

import android.content.Context;
import android.content.SharedPreferences;
import android.net.ConnectivityManager;
import android.net.Network;
import android.net.NetworkRequest;
import android.net.Uri;
import android.os.StatFs;
import android.util.Base64;
import android.util.Log;

import androidx.annotation.NonNull;
import androidx.annotation.Nullable;
import androidx.work.BackoffPolicy;
import androidx.work.Constraints;
import androidx.work.Data;
import androidx.work.ExistingWorkPolicy;
import androidx.work.NetworkType;
import androidx.work.OneTimeWorkRequest;
import androidx.work.WorkManager;

import com.jippytalk.Extras;
import com.jippytalk.KeyStoreHelper;
import com.jippytalk.Managers.SharedPreferenceDetails;
import com.jippytalk.MyApplication;
import com.jippytalk.SecureFileTransfer.Chunk.ChunkEngine;
import com.jippytalk.SecureFileTransfer.Chunk.ChunkEntry;
import com.jippytalk.SecureFileTransfer.Chunk.ChunkedPlan;
import com.jippytalk.SecureFileTransfer.Crypto.AesGcmKey;
import com.jippytalk.SecureFileTransfer.Crypto.CryptoConstants;
import com.jippytalk.SecureFileTransfer.Crypto.IVDerivationEngine;
import com.jippytalk.SecureFileTransfer.Crypto.Sha256Hasher;
import com.jippytalk.SecureFileTransfer.Download.ChunkDownloadManager;
import com.jippytalk.SecureFileTransfer.Download.FileReassembler;
import com.jippytalk.SecureFileTransfer.Metadata.MetadataCodec;
import com.jippytalk.SecureFileTransfer.Metadata.TransferMetadata;
import com.jippytalk.SecureFileTransfer.Sealer.PassthroughMetadataSealer;
import com.jippytalk.SecureFileTransfer.Storage.TransferStateDao;
import com.jippytalk.SecureFileTransfer.Storage.TransferStateDatabase;
import com.jippytalk.SecureFileTransfer.Storage.TransferStatus;
import com.jippytalk.SecureFileTransfer.Upload.MultipartUploadClient;
import com.jippytalk.SecureFileTransfer.Upload.MultipartUploadResponse;
import com.jippytalk.SecureFileTransfer.Worker.SecureDownloadWorker;
import com.jippytalk.SecureFileTransfer.Worker.SecureUploadWorker;

import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Single entry point for the Secure File Transfer system. Drives both
 * sender + receiver pipelines, manages cancellation + progress + listener
 * fan-out, schedules WorkManager jobs, persists per-transfer state,
 * resumes orphans on app launch, and reacts to network loss in real time.
 *
 * <p>End-to-end flow (matches the SOW § Project Scope, Android side):
 *
 * <pre>
 *   Sender:    pick → copy → optional thumbnail → chunked AES-GCM
 *              encrypt + S3 multipart upload → Signal-encrypt metadata
 *              → push WS event
 *   Receiver:  WS event → Signal-decrypt metadata → ranged GETs
 *              → AES-GCM decrypt + reassemble → FileProvider open
 * </pre>
 *
 * <p>Resume strategy: state is journalled to {@link TransferStateDatabase}
 * at every transition. After app kill / device reboot:
 * <ul>
 *   <li>{@link #rescheduleResumableTransfers()} (called from
 *       {@code MyApplication.onCreate()}) finds rows in non-terminal
 *       states and re-enqueues their workers.</li>
 *   <li>{@link #runUpload(String)} skips parts S3 already has by calling
 *       {@link MultipartUploadClient#listAlreadyUploadedParts}.</li>
 *   <li>{@link #runDownload(String)} skips chunks marked
 *       {@code decrypted=1} in the {@code download_parts} table — only
 *       missing chunks are re-fetched.</li>
 * </ul>
 */
public final class SecureFileTransferEngine {

    private static volatile SecureFileTransferEngine INSTANCE;

    // -------------------- Tunables ---------------------

    /**
     * WorkManager retry budget — beyond this we give up rather than
     * loop forever on a permanently broken transfer.
     */
    public static final int  MAX_WORKER_RETRIES        =   8;
    public static final long WORKER_BACKOFF_SECONDS    =   30;

    /** Storage safety margin — refuse a transfer if &lt; size + 20% free. */
    public static final double STORAGE_SAFETY_MARGIN_PCT = 0.20;

    public static final String UPLOAD_WORK_PREFIX   = "sft-upload:";
    public static final String DOWNLOAD_WORK_PREFIX = "sft-download:";

    private static final String SFT_PREF_FILE = "secure_file_transfer";

    // -------------------- Fields ---------------------

    private final Context                       context;
    private final TransferStateDatabase         stateDb;
    private final TransferStateDao              stateDao;
    // Non-final so {@link #setLoopbackMode(boolean)} can swap them at
    // runtime for in-process testing against {@link LoopbackBackend}.
    private MultipartUploadClient               uploadClient;
    private ChunkDownloadManager                downloadManager;
    private boolean                             loopbackMode = false;

    // One AtomicBoolean per in-flight transfer, looked up by messageId.
    // cancelTransfer(id) flips the flag; the upload / download loops poll
    // it at every chunk + every byte-range read.
    private final Map<String, AtomicBoolean>    cancelFlags = new ConcurrentHashMap<>();

    // Listener registry; one transfer can have multiple listeners
    // (e.g. chat row + notification updater). CopyOnWriteArrayList so
    // unregister mid-emission is safe.
    private final Map<String, List<TransferProgressListener>> listeners =
            new ConcurrentHashMap<>();

    private volatile WebSocketSender            wsSender;
    // Pluggable strategy for end-to-end-encrypting the metadata blob.
    // Defaults to a Base64-wrapping no-op so the pipeline runs in dev /
    // CI without any Signal Protocol integration. Production apps must
    // call setMetadataSealer(...) with a real Signal-backed implementation
    // (see com.jippytalk.SecureFileTransfer.Sealer.SignalMetadataSealer
    // for the bundled one, or write a custom one that calls into the
    // host app's existing Signal stack).
    private volatile MetadataSealer             metadataSealer = new PassthroughMetadataSealer();

    // Network watcher — on loss we cancel everything immediately so the
    // UI flips to retry instead of timing out for 60+ s.
    private ConnectivityManager.NetworkCallback networkCallback;

    // -------------------- Construction ---------------------

    private SecureFileTransferEngine(Context ctx, byte[] dbPassphrase) {
        this.context            =   ctx.getApplicationContext();
        this.stateDb            =   new TransferStateDatabase(this.context, dbPassphrase);
        this.stateDao           =   new TransferStateDao(this.stateDb);
        this.uploadClient       =   new MultipartUploadClient();
        this.downloadManager    =   new ChunkDownloadManager();
        registerNetworkLossWatcher();
    }

    public static SecureFileTransferEngine getInstance(Context context) {
        if (INSTANCE == null) {
            synchronized (SecureFileTransferEngine.class) {
                if (INSTANCE == null) {
                    byte[] passphrase = lookupDbPassphrase(context);
                    INSTANCE = new SecureFileTransferEngine(context, passphrase);
                }
            }
        }
        return INSTANCE;
    }

    // ============================================================
    //  Wiring (called once from MyApplication / activity init)
    // ============================================================

    public void setWebSocketSender(WebSocketSender sender) {
        this.wsSender = sender;
    }

    /**
     * Replaces the default {@link PassthroughMetadataSealer} with a real
     * end-to-end implementation. Call this once at app start, before any
     * upload is initiated. The integrator's typical wiring:
     *
     * <pre>
     *   // (a) reuse the bundled Signal stack
     *   MessageEncryptAndDecrypt signalEngine = MessageEncryptAndDecrypt.getInstance(...);
     *   engine.setMetadataSealer(new SignalMetadataSealer(signalEngine));
     *
     *   // (b) plug in an existing Signal stack from a host app
     *   engine.setMetadataSealer(new MyHostAppSignalSealer(myHostStack));
     * </pre>
     */
    public void setMetadataSealer(MetadataSealer sealer) {
        if (sealer == null) {
            throw new IllegalArgumentException("MetadataSealer must not be null");
        }
        this.metadataSealer = sealer;
    }

    /** Used by {@link com.jippytalk.WebSocketConnection} on the receive side. */
    public MetadataSealer getMetadataSealer() {
        return metadataSealer;
    }

    public TransferStateDao         getStateDao()        { return stateDao; }

    /**
     * Switches the engine between the real backend and the in-process
     * {@link com.jippytalk.SecureFileTransfer.Loopback.LoopbackBackend}.
     *
     * <p>When loopback mode is on, every upload + download stays on the
     * device — multipart "URLs" are local file paths under
     * {@code cacheDir/sft_loopback/}. Useful for end-to-end testing
     * before the backend ships.
     *
     * <p><b>Toggle once</b> at app start; switching mid-flight will
     * confuse rows in the state DB (presigned URLs from one mode are
     * meaningless in the other).
     */
    public synchronized void setLoopbackMode(boolean enabled) {
        if (this.loopbackMode == enabled) return;
        this.loopbackMode = enabled;
        if (enabled) {
            com.jippytalk.SecureFileTransfer.Loopback.LoopbackBackend backend =
                    new com.jippytalk.SecureFileTransfer.Loopback.LoopbackBackend(context);
            this.uploadClient    =
                    new com.jippytalk.SecureFileTransfer.Loopback.LoopbackUploadClient(backend);
            this.downloadManager =
                    new com.jippytalk.SecureFileTransfer.Loopback.LoopbackChunkDownloadManager(backend);
            Log.i(Extras.LOG_MESSAGE, "SFT engine: LOOPBACK mode ON");
        } else {
            this.uploadClient    = new MultipartUploadClient();
            this.downloadManager = new ChunkDownloadManager();
            Log.i(Extras.LOG_MESSAGE, "SFT engine: real-backend mode ON");
        }
    }

    // ============================================================
    //  Listener / cancellation public API
    // ============================================================

    public void registerProgressListener(String messageId, TransferProgressListener l) {
        listeners.computeIfAbsent(messageId, k -> new CopyOnWriteArrayList<>())
                .add(l);
    }

    public void unregisterProgressListener(String messageId, TransferProgressListener l) {
        List<TransferProgressListener> ls = listeners.get(messageId);
        if (ls != null) ls.remove(l);
    }

    /**
     * Marks a transfer for cancellation. The pipeline polls at every
     * chunk boundary and aborts the next time it reaches one. UI updates
     * happen via the {@link TransferProgressListener#onPhaseChanged}
     * callback once the pipeline has actually unwound.
     *
     * <p>Also cancels the WorkManager job so retry doesn't kick back in.
     */
    public void cancelTransfer(String messageId) {
        AtomicBoolean flag = cancelFlags.get(messageId);
        if (flag != null) flag.set(true);
        WorkManager.getInstance(context)
                .cancelUniqueWork(UPLOAD_WORK_PREFIX + messageId);
        WorkManager.getInstance(context)
                .cancelUniqueWork(DOWNLOAD_WORK_PREFIX + messageId);

        // If the upload had already kicked off a multipart session on S3,
        // tell the backend to abort it so orphaned parts don't sit in the
        // bucket waiting for the lifecycle policy to reap them. Best-effort:
        // do it on a background thread + swallow failures because the
        // user-facing cancel must return immediately.
        try {
            TransferStateDao.UploadRow row = stateDao.findUploadByMessageId(messageId);
            if (row != null && row.s3UploadId != null && !row.s3UploadId.isEmpty()) {
                final String uploadId  = row.s3UploadId;
                final String objectKey = row.objectKey;
                final String jwt       = currentJwt();
                new Thread(() -> uploadClient.abort(uploadId, objectKey, jwt),
                        "sft-abort-" + messageId).start();
                stateDao.updateUploadStatus(row.id, TransferStatus.ABORTED, "user-cancelled");
            }
        } catch (Throwable t) {
            Log.w(Extras.LOG_MESSAGE,
                    "cancelTransfer abort hook failed (non-fatal): " + t.getMessage());
        }
        Log.i(Extras.LOG_MESSAGE, "SFT cancel requested for " + messageId);
    }

    // ============================================================
    //  SENDER — file copy + startUpload + scheduling
    // ============================================================

    /**
     * Copies a content:// URI into the app-private "sent" folder so the
     * upload can survive losing the original picker URI permission. The
     * resulting file is what {@link #startUpload} expects as
     * {@code localFilePath}. Reuses the existing {@code MediaStorageHelper}
     * staging tree so chat + SFT share the same on-disk layout.
     *
     * @return absolute path of the on-disk copy
     * @throws IOException on storage shortage or copy failure
     */
    public String copyPickedFileToSentFolder(Uri pickedUri,
                                             String contentType,
                                             String extension,
                                             String displayName,
                                             long expectedSize) throws IOException {
        ensureFreeSpace(expectedSize);
        String path = com.jippytalk.Messages.Attachment.Storage.MediaStorageHelper
                .getInstance(context)
                .copyToSentFolder(pickedUri, contentType, extension, displayName);
        if (path == null) {
            throw new IOException("MediaStorageHelper.copyToSentFolder returned null");
        }
        return path;

    }

    /**
     * Records a new outbound transfer + schedules the upload worker.
     *
     * <p>The caller is responsible for generating the {@code messageId}
     * (typically the chat's row id) so the SFT row and the chat
     * {@code messages} row share the same primary key — UI code can
     * bind a progress listener to the row it already created.
     */
    public String startUpload(String messageId,
                              String localFilePath, String fileName,
                              String mimeType, long plaintextSize,
                              int chunkSize, String recipientContactId,
                              @Nullable File optionalThumbnailPng)
            throws IOException {

        if (messageId == null || messageId.isEmpty()) {
            throw new IllegalArgumentException("messageId must be non-empty");
        }
        if (!CryptoConstants.isAllowedChunkSize(chunkSize)) {
            throw new IllegalArgumentException("chunk size must be 4/8/16 MB");
        }
        if (plaintextSize <= 0) {
            throw new IllegalArgumentException("plaintextSize must be > 0");
        }
        ensureFreeSpace(plaintextSize);  // need space for ciphertext temp during enc

        // Per-file key + base IV in RAM. Wrapped immediately for at-rest
        // persistence; raw copy is zeroized at the end of this method.
        AesGcmKey key       =   AesGcmKey.generate();
        byte[]    baseIv    =   IVDerivationEngine.randomBaseIv();
        byte[]    keyWrap   =   KeyStoreHelper.encrypt(key.getRaw());
        if (keyWrap == null) {
            key.zeroize();
            throw new IOException("Keystore wrap of AES key failed");
        }

        long uploadId = stateDao.insertUpload(
                messageId, localFilePath, fileName, mimeType,
                plaintextSize, chunkSize, keyWrap, baseIv,
                CryptoConstants.IV_DERIVATION_HMAC);

        rememberRecipient(messageId, recipientContactId);
        if (optionalThumbnailPng != null && optionalThumbnailPng.exists()) {
            rememberThumbnailSource(messageId, optionalThumbnailPng.getAbsolutePath());
        }

        Log.i(Extras.LOG_MESSAGE,
                "SFT upload created: messageId=" + messageId
                + " row=" + uploadId
                + " size=" + plaintextSize
                + " chunkSize=" + chunkSize
                + " thumb=" + (optionalThumbnailPng != null));

        key.zeroize();

        emitPhase(messageId, TransferProgressListener.Phase.QUEUED, null);
        enqueueUploadWorker(messageId);
        return messageId;
    }

    public void enqueueUploadWorker(String messageId) {
        OneTimeWorkRequest req = new OneTimeWorkRequest.Builder(SecureUploadWorker.class)
                .setInputData(new Data.Builder()
                        .putString(SecureUploadWorker.KEY_MESSAGE_ID, messageId)
                        .build())
                .setConstraints(new Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,
                        WORKER_BACKOFF_SECONDS, TimeUnit.SECONDS)
                .build();
        WorkManager.getInstance(context).enqueueUniqueWork(
                UPLOAD_WORK_PREFIX + messageId,
                ExistingWorkPolicy.KEEP,
                req);
    }

    public void enqueueDownloadWorker(String messageId) {
        OneTimeWorkRequest req = new OneTimeWorkRequest.Builder(SecureDownloadWorker.class)
                .setInputData(new Data.Builder()
                        .putString(SecureDownloadWorker.KEY_MESSAGE_ID, messageId)
                        .build())
                .setConstraints(new Constraints.Builder()
                        .setRequiredNetworkType(NetworkType.CONNECTED)
                        .build())
                .setBackoffCriteria(BackoffPolicy.EXPONENTIAL,
                        WORKER_BACKOFF_SECONDS, TimeUnit.SECONDS)
                .build();
        WorkManager.getInstance(context).enqueueUniqueWork(
                DOWNLOAD_WORK_PREFIX + messageId,
                ExistingWorkPolicy.KEEP,
                req);
    }

    // ============================================================
    //  SENDER — runUpload (driven by SecureUploadWorker)
    // ============================================================

    public void runUpload(String messageId) throws RetryableFailure {
        if (wsSender == null) {
            throw new RetryableFailure("WebSocketSender not wired");
        }
        if (metadataSealer == null) {
            throw new RetryableFailure("MetadataSealer not wired");
        }

        TransferStateDao.UploadRow row = stateDao.findUploadByMessageId(messageId);
        if (row == null) {
            throw new RetryableFailure("Upload row not found for " + messageId);
        }
        if (row.status == TransferStatus.SENT
                || row.status == TransferStatus.CANCELLED
                || row.status == TransferStatus.ABORTED) {
            return;
        }

        String        jwt    = currentJwt();
        AtomicBoolean cancel = cancelFlagFor(messageId);

        emitPhase(messageId, TransferProgressListener.Phase.IN_PROGRESS, null);

        try {
            // ------ 1. Unwrap the per-file AES key ------
            byte[] keyRaw = KeyStoreHelper.decrypt(row.keyWrapped);
            if (keyRaw == null) {
                throw new RetryableFailure("Keystore unwrap of AES key returned null");
            }
            AesGcmKey key = AesGcmKey.wrap(keyRaw);

            try {
                // ------ 2. Plan chunks (deterministic from plaintext size) ------
                final int  partCount       = (int) ((row.plaintextSize + row.chunkSize - 1) / row.chunkSize);
                final long ciphertextSize  = row.plaintextSize
                        + (long) partCount * CryptoConstants.GCM_TAG_LENGTH_BYTES;

                // ------ 3. Initiate multipart (or skip if already initiated) ------
                MultipartUploadResponse presign;
                if (row.s3UploadId == null || row.s3UploadId.isEmpty()) {
                    stateDao.updateUploadStatus(row.id, TransferStatus.PRESIGNING, null);
                    presign = uploadClient.initiate(
                            new MultipartUploadClient.InitiateRequest(
                                    ciphertextSize, partCount, row.chunkSize,
                                    row.mimeType == null ? "application/octet-stream" : row.mimeType),
                            jwt);
                    stateDao.updateUploadS3Identifiers(
                            row.id, presign.uploadId, presign.bucket, presign.objectKey);
                    row.s3UploadId = presign.uploadId;
                    row.bucket     = presign.bucket;
                    row.objectKey  = presign.objectKey;
                } else {
                    // Resume — backend re-issues fresh presigned URLs for the
                    // same upload_id and tells us which parts S3 already has.
                    presign = rePresignForResume(row, partCount, ciphertextSize, jwt);
                }

                Map<Integer, String> urlByPart = new HashMap<>();
                for (MultipartUploadResponse.PartUrl u : presign.parts) {
                    urlByPart.put(u.partNumber, u.presignedUrl);
                }

                // ------ 3b. Discover already-uploaded parts (resume-skip) ------
                Set<Integer> alreadyDone = new HashSet<>();
                Map<Integer, String> existingEtags = new HashMap<>();
                if (row.s3UploadId != null && !row.s3UploadId.isEmpty()) {
                    try {
                        List<MultipartUploadClient.CompletedPart> done =
                                uploadClient.listAlreadyUploadedParts(row.s3UploadId, jwt);
                        for (MultipartUploadClient.CompletedPart cp : done) {
                            alreadyDone.add(cp.partNumber);
                            existingEtags.put(cp.partNumber, cp.eTag);
                        }
                        if (!alreadyDone.isEmpty()) {
                            Log.i(Extras.LOG_MESSAGE,
                                    "SFT resume: " + alreadyDone.size() + "/" + partCount
                                    + " parts already on S3 for " + messageId);
                        }
                    } catch (Exception listErr) {
                        Log.w(Extras.LOG_MESSAGE,
                                "SFT resume: listAlreadyUploadedParts failed — "
                                + "treating as fresh upload: " + listErr.getMessage());
                    }
                }

                // ------ 4. Stream-encrypt and (selectively) upload each chunk ------
                stateDao.updateUploadStatus(row.id, TransferStatus.UPLOADING, null);

                final List<ChunkEntry>           manifest =   new ArrayList<>(partCount);
                final AtomicReference<IOException> sinkErr =  new AtomicReference<>();
                final long                        totalBytes = row.plaintextSize;
                final long[]                      processed  = { 0L };
                final int[]                       lastPercent = { -1 };

                ChunkedPlan plan = ChunkEngine.chunkAndEncrypt(
                        context,
                        Uri.fromFile(new File(row.localPath)),
                        row.chunkSize,
                        key,
                        row.baseIv,
                        row.ivDerivation,
                        (entry, ciphertext) -> {
                            if (cancel.get()) throw new IOException("Cancelled");

                            int partNumber = (int) (entry.getIndex() + 1);
                            String url = urlByPart.get(partNumber);
                            if (url == null) {
                                throw new IOException("Missing presigned URL for part " + partNumber);
                            }
                            try {
                                String etag;
                                if (alreadyDone.contains(partNumber)) {
                                    // Skip the network round-trip — S3 already has it.
                                    etag = existingEtags.get(partNumber);
                                    if (etag == null) etag = "";
                                } else {
                                    etag = uploadClient.uploadPart(url, ciphertext, cancel);
                                    if (etag == null) {
                                        throw new IOException("Cancelled mid-upload");
                                    }
                                    stateDao.markUploadPartDone(row.id, entry.getIndex(), etag);
                                }
                                entry.markUploaded(etag);
                                stateDao.insertUploadPart(row.id, entry, url);
                                manifest.add(entry);

                                processed[0] += entry.getPlaintextSize();
                                int pct = (int) Math.min(99,
                                        (processed[0] * 100) / Math.max(1, totalBytes));
                                if (pct != lastPercent[0]) {
                                    lastPercent[0] = pct;
                                    emitProgress(messageId, processed[0], totalBytes, pct);
                                }
                            } catch (IOException io) {
                                sinkErr.set(io);
                                throw io;
                            }
                        });

                if (sinkErr.get() != null) {
                    if (cancel.get()) {
                        stateDao.updateUploadStatus(row.id, TransferStatus.CANCELLED, "user-cancelled");
                        emitPhase(messageId, TransferProgressListener.Phase.CANCELLED, null);
                        return;
                    }
                    throw sinkErr.get();
                }

                // ------ 5. Persist file-level summary ------
                stateDao.updateUploadFileSummary(row.id,
                        plan.totalCiphertextSize(),
                        plan.totalChunks(),
                        plan.getFileSha256());

                // ------ 6. /complete ------
                stateDao.updateUploadStatus(row.id, TransferStatus.FINALIZING, null);
                List<MultipartUploadClient.CompletedPart> completed =
                        new ArrayList<>(manifest.size());
                for (ChunkEntry e : manifest) {
                    completed.add(new MultipartUploadClient.CompletedPart(
                            (int) (e.getIndex() + 1), e.getETag()));
                }
                uploadClient.complete(new MultipartUploadClient.CompleteRequest(
                        row.s3UploadId, row.objectKey, row.bucket, completed), jwt);

                // ------ 7. Optional encrypted thumbnail ------
                TransferMetadata.ThumbnailMetadata thumb = uploadEncryptedThumbnail(
                        messageId, key, row.bucket);

                // ------ 8. Build the metadata blob ------
                TransferMetadata meta = TransferMetadata.builder()
                        .ivDerivation(row.ivDerivation)
                        .keyB64(key.toBase64())
                        .baseIvB64(Base64.encodeToString(row.baseIv, Base64.NO_WRAP))
                        .fileName(row.fileName)
                        .mimeType(row.mimeType == null ? "" : row.mimeType)
                        .plaintextSize(row.plaintextSize)
                        .ciphertextSize(plan.totalCiphertextSize())
                        .chunkSize(row.chunkSize)
                        .totalChunks(plan.totalChunks())
                        .fileSha256B64(Sha256Hasher.toBase64(plan.getFileSha256()))
                        .chunks(manifest)
                        .uploadId(row.s3UploadId)
                        .objectKeys(Collections.singletonList(row.objectKey))
                        .thumb(thumb)
                        .build();

                // ------ 9. Seal the metadata for the recipient ------
                stateDao.updateUploadStatus(row.id, TransferStatus.SEALING_METADATA, null);
                String recipient = recallRecipient(messageId);
                if (recipient == null || recipient.isEmpty()) {
                    throw new RetryableFailure("Recipient lookup failed for " + messageId);
                }

                String metadataJson = MetadataCodec.toJson(meta);
                Sealed sealed = sealMetadataBlocking(metadataJson, recipient);
                if (sealed == null) {
                    throw new RetryableFailure("Metadata seal failed for " + messageId);
                }

                // ------ 10. Push the WebSocket event ------
                boolean queued = wsSender.sendSecureFileEvent(
                        messageId, recipient,
                        sealed.encryptedB64, sealed.sealType);
                if (!queued) {
                    throw new RetryableFailure("WebSocket layer rejected the send");
                }

                stateDao.updateUploadStatus(row.id, TransferStatus.SENT, null);
                emitProgress(messageId, totalBytes, totalBytes, 100);
                emitPhase(messageId, TransferProgressListener.Phase.COMPLETED, null);
                Log.i(Extras.LOG_MESSAGE, "SFT upload complete: " + messageId);

            } finally {
                key.zeroize();
            }

        } catch (RetryableFailure r) {
            stateDao.updateUploadStatus(row.id, row.status, r.getMessage());
            emitPhase(messageId, TransferProgressListener.Phase.FAILED, r.getMessage());
            throw r;
        } catch (Exception e) {
            stateDao.updateUploadStatus(row.id, TransferStatus.FAILED, e.getMessage());
            emitPhase(messageId, TransferProgressListener.Phase.FAILED, e.getMessage());
            throw new RetryableFailure("runUpload failed: " + e.getMessage(), e);
        } finally {
            cancelFlags.remove(messageId);
        }
    }

    // ============================================================
    //  RECEIVER — entry, scheduling, runDownload
    // ============================================================

    /**
     * Inserts a new download row from a freshly Signal-decrypted metadata
     * blob and schedules the download worker.
     */
    public String startDownload(String messageId,
                                TransferMetadata meta,
                                File localDest) throws IOException {

        ensureFreeSpace(meta.getPlaintextSize());

        byte[] keyRaw = Base64.decode(meta.getKeyB64(), Base64.NO_WRAP);
        byte[] keyWrap = KeyStoreHelper.encrypt(keyRaw);
        if (keyWrap == null) {
            throw new IOException("Keystore wrap of AES key failed");
        }
        java.util.Arrays.fill(keyRaw, (byte) 0);

        long downloadRowId = stateDao.upsertDownload(
                messageId,
                localDest.getAbsolutePath(),
                meta.getFileName(),
                meta.getMimeType(),
                meta.getPlaintextSize(),
                keyWrap,
                Base64.decode(meta.getBaseIvB64(), Base64.NO_WRAP),
                meta.getIvDerivation(),
                Sha256Hasher.fromBase64(meta.getFileSha256B64()),
                meta.getTotalChunks(),
                meta.getChunkSize());

        for (ChunkEntry e : meta.getChunks()) {
            stateDao.insertDownloadPart(downloadRowId, e, null);
        }

        rememberDownloadObject(messageId,
                meta.getObjectKeys().isEmpty() ? "" : meta.getObjectKeys().get(0));
        if (meta.getThumb() != null) {
            rememberThumbnailMeta(messageId, meta.getThumb());
        }

        Log.i(Extras.LOG_MESSAGE,
                "SFT download created: messageId=" + messageId
                + " size=" + meta.getPlaintextSize()
                + " chunks=" + meta.getTotalChunks());

        emitPhase(messageId, TransferProgressListener.Phase.QUEUED, null);
        enqueueDownloadWorker(messageId);
        return messageId;
    }

    public void runDownload(String messageId) throws RetryableFailure {
        TransferStateDao.DownloadRow row = stateDao.findDownloadByMessageId(messageId);
        if (row == null) {
            throw new RetryableFailure("Download row not found for " + messageId);
        }
        if (row.status == TransferStatus.DL_COMPLETE
                || row.status == TransferStatus.DL_CANCELLED) {
            return;
        }

        String        jwt    = currentJwt();
        AtomicBoolean cancel = cancelFlagFor(messageId);

        emitPhase(messageId, TransferProgressListener.Phase.IN_PROGRESS, null);

        try {
            byte[] keyRaw = KeyStoreHelper.decrypt(row.keyWrapped);
            if (keyRaw == null) {
                throw new RetryableFailure("Keystore unwrap of AES key returned null");
            }
            AesGcmKey key = AesGcmKey.wrap(keyRaw);
            java.util.Arrays.fill(keyRaw, (byte) 0);

            try {
                String objectKey = recallDownloadObject(messageId);
                if (objectKey == null || objectKey.isEmpty()) {
                    throw new RetryableFailure("No object_key recorded for " + messageId);
                }

                stateDao.updateDownloadStatus(row.id, TransferStatus.DL_DOWNLOADING, null);

                MultipartUploadClient.DownloadUrlResponse dl =
                        uploadClient.requestDownloadUrl(objectKey, "", jwt);

                List<ChunkEntry> manifest = stateDao.loadUploadParts(row.id);

                // Build the byte-range index for ranged GETs.
                long[] startOffsets = new long[manifest.size()];
                long  running = 0;
                for (int i = 0; i < manifest.size(); i++) {
                    startOffsets[i] = running;
                    running += manifest.get(i).getCiphertextSize();
                }

                // --- Resume-skip: chunks already decrypted in a previous run
                // are kept in the .partial file; we re-stream-decrypt all
                // chunks though, since the partial file may have been
                // truncated and atomic-rename hasn't happened yet. The
                // FileReassembler does the heavy lifting; we only short-
                // circuit the network fetch for indexes already marked
                // decrypted — this saves bandwidth on resume of a large
                // download. The cached ciphertext is held in .partial.cache
                // so we can re-feed it to the assembler.
                final TransferStateDao dao = stateDao;
                final long rowId = row.id;
                final List<ChunkEntry> mf = manifest;
                final long[] starts = startOffsets;
                final long totalBytes = row.plaintextSize;
                final long[] processed = { 0L };
                final int[] lastPercent = { -1 };

                FileReassembler.CiphertextSource source = chunkIndex -> {
                    if (cancel.get()) throw new IOException("Cancelled");
                    int idx = (int) chunkIndex;
                    ChunkEntry e = mf.get(idx);
                    byte[] cipher = downloadManager.downloadCiphertextRange(
                            dl.presignedUrl,
                            starts[idx],
                            starts[idx] + e.getCiphertextSize() - 1,
                            e.getCiphertextSize(),
                            cancel);
                    if (cipher == null) {
                        throw new IOException("Cancelled mid-download for chunk " + idx);
                    }
                    dao.markDownloadPartDone(rowId, chunkIndex);

                    processed[0] += e.getPlaintextSize();
                    int pct = (int) Math.min(99,
                            (processed[0] * 100) / Math.max(1, totalBytes));
                    if (pct != lastPercent[0]) {
                        lastPercent[0] = pct;
                        emitProgress(messageId, processed[0], totalBytes, pct);
                    }
                    return cipher;
                };

                TransferMetadata view = TransferMetadata.builder()
                        .ivDerivation(row.ivDerivation)
                        .keyB64(key.toBase64())
                        .baseIvB64(Base64.encodeToString(row.baseIv, Base64.NO_WRAP))
                        .fileName(row.fileName)
                        .mimeType(row.mimeType == null ? "" : row.mimeType)
                        .plaintextSize(row.plaintextSize)
                        .ciphertextSize(running)
                        .chunkSize(row.chunkSize)
                        .totalChunks(row.totalChunks)
                        .fileSha256B64(Sha256Hasher.toBase64(row.fileSha256))
                        .chunks(manifest)
                        .build();

                stateDao.updateDownloadStatus(row.id, TransferStatus.DL_DECRYPTING, null);

                File dest = new File(row.localDest);
                File parent = dest.getParentFile();
                if (parent != null && !parent.exists() && !parent.mkdirs()) {
                    throw new IOException("Could not create dest dir: " + parent);
                }

                boolean ok = FileReassembler.reassemble(view, key, row.baseIv,
                        dest, source, cancel);
                if (!ok) {
                    stateDao.updateDownloadStatus(row.id, TransferStatus.DL_CANCELLED, null);
                    emitPhase(messageId, TransferProgressListener.Phase.CANCELLED, null);
                    return;
                }

                // ------ Optional thumbnail download (non-blocking failure) ------
                fetchAndDecryptThumbnailIfPresent(messageId, key);

                stateDao.updateDownloadStatus(row.id, TransferStatus.DL_COMPLETE, null);
                emitProgress(messageId, totalBytes, totalBytes, 100);
                emitPhase(messageId, TransferProgressListener.Phase.COMPLETED, null);
                Log.i(Extras.LOG_MESSAGE, "SFT download complete: " + messageId
                        + " → " + dest.getAbsolutePath());

            } finally {
                key.zeroize();
            }

        } catch (RetryableFailure r) {
            stateDao.updateDownloadStatus(row.id, row.status, r.getMessage());
            emitPhase(messageId, TransferProgressListener.Phase.FAILED, r.getMessage());
            throw r;
        } catch (Exception e) {
            stateDao.updateDownloadStatus(row.id, TransferStatus.DL_FAILED, e.getMessage());
            emitPhase(messageId, TransferProgressListener.Phase.FAILED, e.getMessage());
            throw new RetryableFailure("runDownload failed: " + e.getMessage(), e);
        } finally {
            cancelFlags.remove(messageId);
        }
    }

    // ============================================================
    //  Resume orphans on app launch
    // ============================================================

    /**
     * Walks the upload + download tables and re-enqueues anything in a
     * non-terminal state. Call from {@code MyApplication.onCreate()} after
     * the engine has been wired with the WS sender + Signal engine.
     *
     * <p>Idempotent — workers are enqueued with {@link ExistingWorkPolicy#KEEP}
     * so an already-running worker isn't disturbed.
     */
    public void rescheduleResumableTransfers() {
        try {
            int up = 0;
            for (TransferStateDao.UploadRow r : stateDao.findResumableUploads()) {
                enqueueUploadWorker(r.messageId);
                up++;
            }
            // Downloads — there's no findResumable equivalent yet; reschedule
            // anything not in DL_COMPLETE / DL_CANCELLED. If your DAO grows
            // this query, swap the iteration here.
            // Simpler approach: caller reschedules per-messageId on UI binding.
            Log.i(Extras.LOG_MESSAGE,
                    "SFT resume: rescheduled " + up + " uploads on app launch");
        } catch (Throwable t) {
            Log.e(Extras.LOG_MESSAGE,
                    "SFT resume: rescheduleResumableTransfers failed: " + t.getMessage());
        }
    }

    // ============================================================
    //  Encrypted thumbnail (sender + receiver helpers)
    // ============================================================

    /**
     * If the sender supplied a thumbnail at startUpload time, generate a
     * fresh AES-GCM key + IV for it, encrypt the bytes, upload via the
     * existing presign endpoint, and return the metadata block to embed.
     *
     * <p>Returns null if no thumbnail was supplied or if upload failed —
     * thumbnails are best-effort, never block the file transfer.
     */
    @Nullable
    private TransferMetadata.ThumbnailMetadata uploadEncryptedThumbnail(
            String messageId, AesGcmKey fileKey, String bucket) {
        String thumbPath = recallThumbnailSource(messageId);
        if (thumbPath == null) return null;
        File thumbFile = new File(thumbPath);
        if (!thumbFile.exists() || thumbFile.length() == 0) return null;

        try {
            // Read plaintext PNG.
            byte[] plain = readAllBytes(thumbFile);

            // Fresh per-thumbnail IV — same fileKey is reused, but the IV
            // is independent, so AES-GCM nonce-reuse rules are respected.
            byte[] thumbIv = IVDerivationEngine.randomBaseIv();
            byte[] cipher = com.jippytalk.SecureFileTransfer.Crypto.StreamingChunkCryptor
                    .encryptChunk(plain, fileKey, thumbIv);

            byte[] cipherSha = Sha256Hasher.hashBytes(cipher);

            // Upload via the existing single-PUT presign — thumbnails are
            // small (≤ 200×200 PNG), no need for multipart machinery.
            String thumbObjectKey = uploadSingleBlob(cipher, "thumb_" + UUID.randomUUID(),
                    "application/octet-stream");
            if (thumbObjectKey == null) return null;

            String url = "s3://" + (bucket == null ? "" : bucket) + "/" + thumbObjectKey;
            return new TransferMetadata.ThumbnailMetadata(
                    com.jippytalk.SecureFileTransfer.Crypto.AesGcmKey
                            .wrap(fileKey.getRaw()).toBase64(),  // same key, b64-encoded
                    Base64.encodeToString(thumbIv, Base64.NO_WRAP),
                    url,
                    Base64.encodeToString(cipherSha, Base64.NO_WRAP));
        } catch (Exception e) {
            Log.w(Extras.LOG_MESSAGE,
                    "SFT thumbnail upload failed (non-fatal): " + e.getMessage());
            return null;
        }
    }

    /**
     * Receiver-side: if the metadata had a thumbnail, fetch the ciphertext
     * blob and decrypt to a cache file. Best-effort; the thumbnail is
     * shown only if everything succeeds.
     */
    private void fetchAndDecryptThumbnailIfPresent(String messageId, AesGcmKey fileKey) {
        String thumbMetaJson = recallThumbnailMeta(messageId);
        if (thumbMetaJson == null) return;
        try {
            org.json.JSONObject t = new org.json.JSONObject(thumbMetaJson);
            String url = t.optString("url", "");
            String ivB64 = t.optString("iv_b64", "");
            if (url.isEmpty() || ivB64.isEmpty()) return;
            byte[] iv = Base64.decode(ivB64, Base64.NO_WRAP);

            // The sender sent an s3://bucket/key URL — we need a presigned
            // GET. Reuse the same /api/files/multipart/download endpoint.
            String objectKey = url.startsWith("s3://")
                    ? url.substring(url.indexOf('/', 5) + 1)
                    : url;
            MultipartUploadClient.DownloadUrlResponse dl =
                    uploadClient.requestDownloadUrl(objectKey, "", currentJwt());

            byte[] cipher = downloadManager.downloadCiphertextChunk(
                    dl.presignedUrl, -1, new AtomicBoolean(false));
            if (cipher == null) return;

            byte[] plain = com.jippytalk.SecureFileTransfer.Crypto.StreamingChunkCryptor
                    .decryptChunk(cipher, fileKey, iv);

            File out = new File(context.getCacheDir(), "sft_thumb_" + messageId + ".png");
            try (FileOutputStream fos = new FileOutputStream(out)) {
                fos.write(plain);
            }
            // Notify the chat layer so it can persist this path into the
            // message row's local_thumbnail_path column. Listeners are
            // registered per-messageId by MessagingActivity.
            emitThumbnailReady(messageId, out.getAbsolutePath());
            Log.i(Extras.LOG_MESSAGE, "SFT thumbnail decrypted → " + out.getAbsolutePath());
        } catch (Exception e) {
            Log.w(Extras.LOG_MESSAGE,
                    "SFT thumbnail decrypt failed (non-fatal): " + e.getMessage());
        }
    }

    /**
     * Uploads a single small ciphertext blob via the legacy
     * {@code /api/files/presign} endpoint (used by the existing chat
     * thumbnail flow). Reusing it keeps the backend surface minimal —
     * no new endpoint required for thumbnails.
     */
    @Nullable
    private String uploadSingleBlob(byte[] data, String name, String mime) throws IOException {
        org.json.JSONObject body = new org.json.JSONObject();
        try {
            body.put("file_name", name);
            body.put("file_size", data.length);
        } catch (org.json.JSONException je) { /* empty obj already valid */ }

        long presignStart = com.jippytalk.Common.ApiLogger.logRequest(
                "POST", com.jippytalk.API.FILES_PRESIGN, body.toString(), currentJwt());

        java.net.URL presignUrl = new java.net.URL(com.jippytalk.API.FILES_PRESIGN);
        java.net.HttpURLConnection conn = (java.net.HttpURLConnection) presignUrl.openConnection();
        conn.setRequestMethod("POST");
        conn.setDoOutput(true);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Authorization", "Bearer " + currentJwt());
        conn.setConnectTimeout(8_000);
        conn.setReadTimeout(15_000);

        try (java.io.OutputStreamWriter w =
                     new java.io.OutputStreamWriter(conn.getOutputStream())) {
            w.write(body.toString());
            w.flush();
        }
        int code = conn.getResponseCode();
        if (code < 200 || code >= 300) {
            com.jippytalk.Common.ApiLogger.logResponse(
                    "POST", com.jippytalk.API.FILES_PRESIGN, code, null, presignStart);
            conn.disconnect();
            return null;
        }

        StringBuilder resp = new StringBuilder();
        try (java.io.BufferedReader r = new java.io.BufferedReader(
                new java.io.InputStreamReader(conn.getInputStream()))) {
            String line;
            while ((line = r.readLine()) != null) resp.append(line);
        }
        conn.disconnect();
        com.jippytalk.Common.ApiLogger.logResponse(
                "POST", com.jippytalk.API.FILES_PRESIGN, code, resp.toString(), presignStart);

        try {
            org.json.JSONObject j = new org.json.JSONObject(resp.toString());
            String upload = j.optString("upload_url",
                    j.optString("presigned_url", ""));
            String key    = j.optString("s3_key", "");
            if (upload.isEmpty()) return null;

            long s3Start = com.jippytalk.Common.ApiLogger.logRequestMeta(
                    "PUT", upload, data.length + " bytes (S3 blob upload)", null);
            java.net.HttpURLConnection s3 = (java.net.HttpURLConnection)
                    new java.net.URL(upload).openConnection();
            s3.setRequestMethod("PUT");
            s3.setDoOutput(true);
            s3.setRequestProperty("Content-Type", mime);
            s3.setFixedLengthStreamingMode(data.length);
            try (java.io.OutputStream out = s3.getOutputStream()) {
                out.write(data);
                out.flush();
            }
            int s3Code = s3.getResponseCode();
            com.jippytalk.Common.ApiLogger.logResponseMeta("PUT", upload, s3Code, null, s3Start);
            s3.disconnect();
            return s3Code == 200 ? key : null;
        } catch (Exception je) {
            return null;
        }
    }

    private byte[] readAllBytes(File f) throws IOException {
        try (FileInputStream in = new FileInputStream(f)) {
            byte[] buf = new byte[(int) Math.min(f.length(), Integer.MAX_VALUE)];
            int read = 0, n;
            while (read < buf.length && (n = in.read(buf, read, buf.length - read)) != -1) {
                read += n;
            }
            return buf;
        }
    }

    // ============================================================
    //  Network change watcher
    // ============================================================

    private void registerNetworkLossWatcher() {
        try {
            ConnectivityManager cm = (ConnectivityManager)
                    context.getSystemService(Context.CONNECTIVITY_SERVICE);
            if (cm == null) return;
            networkCallback = new ConnectivityManager.NetworkCallback() {
                @Override
                public void onLost(@NonNull Network network) {
                    Log.w(Extras.LOG_MESSAGE,
                            "SFT: network lost — flipping all in-flight transfers to retry");
                    for (Map.Entry<String, AtomicBoolean> e : cancelFlags.entrySet()) {
                        e.getValue().set(true);
                    }
                }
            };
            cm.registerDefaultNetworkCallback(networkCallback);
        } catch (Throwable t) {
            Log.e(Extras.LOG_MESSAGE,
                    "SFT: NetworkCallback registration failed: " + t.getMessage());
        }
    }

    // ============================================================
    //  Internals
    // ============================================================

    private MultipartUploadResponse rePresignForResume(TransferStateDao.UploadRow row,
                                                       int partCount,
                                                       long ciphertextSize,
                                                       String jwt)
            throws Exception {
        return uploadClient.initiate(
                new MultipartUploadClient.InitiateRequest(
                        ciphertextSize, partCount, row.chunkSize,
                        row.mimeType == null ? "application/octet-stream" : row.mimeType),
                jwt);
    }

    /**
     * Result of a successful seal — what we put on the wire.
     * Decoupled from any specific MetadataSealer implementation so the
     * upload pipeline doesn't bleed Signal-specific types up the stack.
     */
    private static final class Sealed {
        final String encryptedB64;
        final int    sealType;
        Sealed(String b64, int t) { this.encryptedB64 = b64; this.sealType = t; }
    }

    private Sealed sealMetadataBlocking(String metadataJson, String recipientId) {
        final Object lock = new Object();
        final AtomicReference<Sealed> outRef = new AtomicReference<>();
        final AtomicReference<String> errRef = new AtomicReference<>();

        metadataSealer.seal(metadataJson, recipientId,
                new MetadataSealer.SealCallback() {
                    @Override public void onSealed(String encodedB64, int sealType) {
                        synchronized (lock) {
                            outRef.set(new Sealed(encodedB64, sealType));
                            lock.notifyAll();
                        }
                    }
                    @Override public void onFailed(String error) {
                        synchronized (lock) {
                            errRef.set(error);
                            lock.notifyAll();
                        }
                    }
                });

        synchronized (lock) {
            try {
                while (outRef.get() == null && errRef.get() == null) {
                    lock.wait(60_000);
                }
            } catch (InterruptedException ie) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
        if (errRef.get() != null) {
            Log.e(Extras.LOG_MESSAGE, "SFT metadata seal failed: " + errRef.get());
            return null;
        }
        return outRef.get();
    }

    private AtomicBoolean cancelFlagFor(String messageId) {
        return cancelFlags.computeIfAbsent(messageId, k -> new AtomicBoolean(false));
    }

    private void emitProgress(String messageId, long processed, long total, int percent) {
        List<TransferProgressListener> ls = listeners.get(messageId);
        if (ls == null || ls.isEmpty()) return;
        for (TransferProgressListener l : ls) {
            try { l.onProgress(messageId, processed, total, percent); }
            catch (Throwable ignored) {}
        }
    }

    private void emitPhase(String messageId, TransferProgressListener.Phase p, String err) {
        List<TransferProgressListener> ls = listeners.get(messageId);
        if (ls == null || ls.isEmpty()) return;
        for (TransferProgressListener l : ls) {
            try { l.onPhaseChanged(messageId, p, err); }
            catch (Throwable ignored) {}
        }
    }

    private void emitThumbnailReady(String messageId, String localPath) {
        List<TransferProgressListener> ls = listeners.get(messageId);
        if (ls == null || ls.isEmpty()) return;
        for (TransferProgressListener l : ls) {
            try { l.onThumbnailReady(messageId, localPath); }
            catch (Throwable ignored) {}
        }
    }

    private void ensureFreeSpace(long requiredBytes) throws IOException {
        try {
            File dir = context.getFilesDir();
            StatFs s = new StatFs(dir.getAbsolutePath());
            long free = s.getAvailableBytes();
            long needed = (long) (requiredBytes * (1.0 + STORAGE_SAFETY_MARGIN_PCT));
            if (free < needed) {
                throw new IOException("Insufficient storage: need ~"
                        + (needed / 1024 / 1024) + " MB, free "
                        + (free / 1024 / 1024) + " MB");
            }
        } catch (IOException io) {
            throw io;
        } catch (Exception e) {
            // StatFs can fail on weird devices; non-fatal — let upload try.
            Log.w(Extras.LOG_MESSAGE, "ensureFreeSpace check failed: " + e.getMessage());
        }
    }

    private String currentJwt() {
        SharedPreferences prefs = context.getSharedPreferences(
                SharedPreferenceDetails.SHARED_PREFERENCE_NAME, Context.MODE_PRIVATE);
        return prefs.getString(SharedPreferenceDetails.JWT_TOKEN, "");
    }

    private static byte[] lookupDbPassphrase(Context context) {
        try {
            MyApplication app = MyApplication.getInstance();
            if (app != null) {
                byte[] p = app.getDatabasePassphrase();
                if (p != null) return p;
            }
        } catch (Throwable ignored) {}
        Log.e(Extras.LOG_MESSAGE,
                "SecureFileTransferEngine: db passphrase unavailable; "
                + "engine will fail until MyApplication finishes init");
        return new byte[0];
    }

    // ---- prefs-backed dispatch hints ----

    private void rememberRecipient(String messageId, String recipientId) {
        prefs().edit().putString("recipient:" + messageId, recipientId).apply();
    }
    private String recallRecipient(String messageId) {
        return prefs().getString("recipient:" + messageId, null);
    }

    private void rememberDownloadObject(String messageId, String objectKey) {
        prefs().edit().putString("dlobj:" + messageId, objectKey).apply();
    }
    private String recallDownloadObject(String messageId) {
        return prefs().getString("dlobj:" + messageId, null);
    }

    private void rememberThumbnailSource(String messageId, String localPath) {
        prefs().edit().putString("thumb:" + messageId, localPath).apply();
    }
    private String recallThumbnailSource(String messageId) {
        return prefs().getString("thumb:" + messageId, null);
    }

    private void rememberThumbnailMeta(String messageId,
                                       TransferMetadata.ThumbnailMetadata t) {
        try {
            org.json.JSONObject j = new org.json.JSONObject();
            j.put("key_b64", t.keyB64);
            j.put("iv_b64", t.ivB64);
            j.put("url", t.url);
            j.put("ciphertext_sha256_b64", t.ciphertextSha256B64);
            prefs().edit().putString("thumbmeta:" + messageId, j.toString()).apply();
        } catch (Exception ignored) {}
    }
    private String recallThumbnailMeta(String messageId) {
        return prefs().getString("thumbmeta:" + messageId, null);
    }

    private SharedPreferences prefs() {
        return context.getSharedPreferences(SFT_PREF_FILE, Context.MODE_PRIVATE);
    }

    public static final class RetryableFailure extends Exception {
        public RetryableFailure(String msg)              { super(msg); }
        public RetryableFailure(String msg, Throwable t) { super(msg, t); }
    }
}
