package com.jippytalk.SecureFileTransfer.Sealer;

import android.util.Base64;
import android.util.Log;

import com.jippytalk.Extras;
import com.jippytalk.SecureFileTransfer.MetadataSealer;

/**
 * Development / integration sealer that performs <b>no encryption at all</b>
 * — it Base64-wraps the metadata JSON so the SFT pipeline runs end-to-end
 * without any Signal Protocol or backend key infrastructure.
 *
 * <p><b>This is NOT secure.</b> Anyone observing the WebSocket traffic
 * (the chat backend, a network attacker, a packet capture) can read the
 * full metadata blob — which includes the per-message AES key. That key
 * lets them decrypt every chunk on S3. Use this only for:
 *
 * <ul>
 *   <li>Local end-to-end testing while the client's Signal stack hasn't
 *       been integrated yet.</li>
 *   <li>CI / instrumentation tests that need the sealer to succeed
 *       deterministically.</li>
 *   <li>Demos on a local network where the threat model is "make it
 *       work, prove the pipeline".</li>
 * </ul>
 *
 * <p>Switch to a real {@link MetadataSealer} (e.g. the client's
 * Signal-Protocol-backed implementation) before any production use.
 * The engine's {@link com.jippytalk.SecureFileTransfer.SecureFileTransferEngine#setMetadataSealer}
 * is the single integration point.
 */
public final class PassthroughMetadataSealer implements MetadataSealer {

    private static final String LOG_TAG = "SFT-passthrough";
    private static boolean firstUseWarningEmitted = false;

    public PassthroughMetadataSealer() {
        if (!firstUseWarningEmitted) {
            firstUseWarningEmitted = true;
            Log.w(Extras.LOG_MESSAGE,
                    LOG_TAG + ": *** INSECURE PASSTHROUGH SEALER ACTIVE ***");
            Log.w(Extras.LOG_MESSAGE,
                    LOG_TAG + ": metadata is Base64-wrapped, not encrypted.");
            Log.w(Extras.LOG_MESSAGE,
                    LOG_TAG + ": replace with a real MetadataSealer before production.");
        }
    }

    @Override
    public void seal(String metadataJson, String recipientId, SealCallback cb) {
        try {
            if (metadataJson == null) {
                cb.onFailed("metadataJson is null");
                return;
            }
            String encoded = Base64.encodeToString(
                    metadataJson.getBytes("UTF-8"), Base64.NO_WRAP);
            cb.onSealed(encoded, SEAL_TYPE_PASSTHROUGH);
        } catch (Exception e) {
            cb.onFailed("passthrough seal failed: " + e.getMessage());
        }
    }

    @Override
    public void open(String sealedB64, int sealType,
                     String senderId, OpenCallback cb) {
        try {
            if (sealedB64 == null) {
                cb.onFailed("sealedB64 is null");
                return;
            }
            byte[] bytes = Base64.decode(sealedB64, Base64.NO_WRAP);
            String json = new String(bytes, "UTF-8");
            cb.onOpened(json);
        } catch (Exception e) {
            cb.onFailed("passthrough open failed: " + e.getMessage());
        }
    }
}
