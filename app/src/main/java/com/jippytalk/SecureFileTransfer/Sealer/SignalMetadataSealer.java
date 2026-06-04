package com.jippytalk.SecureFileTransfer.Sealer;

import android.util.Base64;
import android.util.Log;

import com.jippytalk.Encryption.MessageEncryptAndDecrypt;
import com.jippytalk.Extras;
import com.jippytalk.SecureFileTransfer.MetadataSealer;

/**
 * {@link MetadataSealer} backed by this app's existing Signal Protocol
 * stack ({@link MessageEncryptAndDecrypt} + libsignal-android).
 *
 * <p>This is the "secure" implementation — every metadata blob is
 * encrypted via {@code SessionCipher.encrypt(...)} so only the recipient
 * device can open it. X3DH on first contact, Double Ratchet thereafter,
 * Kyber post-quantum pre-keys for future-secrecy.
 *
 * <p>Requires the integrating app to have a working Signal key pipeline:
 * <ul>
 *   <li>{@code POST /api/keys/upload} — keys uploaded to backend on first
 *       run.</li>
 *   <li>{@code GET /api/keys/bundle/{userId}} — recipient's pre-key
 *       bundle fetched on first contact.</li>
 *   <li>{@code GET /api/keys/count} — periodic top-up.</li>
 * </ul>
 *
 * <p>If the client's existing app already has its own Signal stack, write
 * a custom {@link MetadataSealer} that calls into it instead — there is
 * no requirement to use this specific class. It exists so apps that
 * want to reuse JippyTalk's bundled Signal infrastructure don't have to
 * reimplement the wrapper.
 */
public final class SignalMetadataSealer implements MetadataSealer {

    /**
     * Signal device id convention. Single-device deployments hard-code
     * {@code 1}; if your app supports multi-device sessions, supply the
     * real device id when constructing the sealer.
     */
    public static final int DEFAULT_DEVICE_ID = 1;

    private final MessageEncryptAndDecrypt  signalEngine;
    private final int                       deviceId;

    public SignalMetadataSealer(MessageEncryptAndDecrypt signalEngine) {
        this(signalEngine, DEFAULT_DEVICE_ID);
    }

    public SignalMetadataSealer(MessageEncryptAndDecrypt signalEngine, int deviceId) {
        if (signalEngine == null) {
            throw new IllegalArgumentException("signalEngine is required");
        }
        this.signalEngine   =   signalEngine;
        this.deviceId       =   deviceId;
    }

    @Override
    public void seal(String metadataJson, String recipientId, SealCallback cb) {
        if (metadataJson == null || metadataJson.isEmpty()) {
            cb.onFailed("metadataJson is empty");
            return;
        }
        if (recipientId == null || recipientId.isEmpty()) {
            cb.onFailed("recipientId is empty");
            return;
        }

        signalEngine.encryptMessage(recipientId, deviceId, metadataJson,
                new MessageEncryptAndDecrypt.MessageEncryptionCallBacks() {
                    @Override
                    public void onMessageEncryptSuccessful(String encryptedMessage,
                                                           int signalMessageType) {
                        cb.onSealed(encryptedMessage, signalMessageType);
                    }
                    @Override
                    public void onMessageEncryptionFail(int exceptionStatus) {
                        Log.e(Extras.LOG_MESSAGE,
                                "SignalMetadataSealer.seal failed status=" + exceptionStatus);
                        cb.onFailed("Signal seal failed (status=" + exceptionStatus + ")");
                    }
                });
    }

    @Override
    public void open(String sealedB64, int sealType,
                     String senderId, OpenCallback cb) {
        if (sealedB64 == null || sealedB64.isEmpty()) {
            cb.onFailed("sealedB64 is empty");
            return;
        }
        if (senderId == null || senderId.isEmpty()) {
            cb.onFailed("senderId is empty");
            return;
        }

        byte[] cipher;
        try {
            cipher = Base64.decode(sealedB64, Base64.NO_WRAP);
        } catch (IllegalArgumentException badB64) {
            cb.onFailed("Invalid Base64 in sealed metadata");
            return;
        }

        signalEngine.decryptMessage(senderId, deviceId, cipher,
                sealType, false, 3,
                new MessageEncryptAndDecrypt.MessageDecryptionCallBack() {
                    @Override
                    public void onMessageDecryptSuccessful(String decrypted,
                                                           boolean keysChanged) {
                        cb.onOpened(decrypted);
                    }
                    @Override
                    public void onDecryptionFail(int exceptionStatus) {
                        Log.e(Extras.LOG_MESSAGE,
                                "SignalMetadataSealer.open failed status=" + exceptionStatus);
                        cb.onFailed("Signal open failed (status=" + exceptionStatus + ")");
                    }
                });
    }
}
