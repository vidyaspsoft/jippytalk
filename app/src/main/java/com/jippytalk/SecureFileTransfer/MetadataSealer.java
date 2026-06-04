package com.jippytalk.SecureFileTransfer;

/**
 * Pluggable strategy for end-to-end-encrypting the file-transfer metadata
 * blob before it goes onto the WebSocket.
 *
 * <p>The engine itself never knows which library does the actual sealing
 * — it just hands a JSON string to {@link #seal} and gets a pair of
 * (ciphertext, sealType) back. The integrating app picks an
 * implementation and wires it into the engine via
 * {@link SecureFileTransferEngine#setMetadataSealer(MetadataSealer)}.
 *
 * <h3>Why an interface</h3>
 *
 * <ul>
 *   <li><b>Client integration:</b> when the SFT module is dropped into
 *       the client's existing Android project, the client supplies a
 *       sealer backed by their own Signal Protocol stack — no need for
 *       us to share keys or build a parallel Signal infrastructure.</li>
 *   <li><b>Testability:</b> the {@link com.jippytalk.SecureFileTransfer.Sealer.PassthroughMetadataSealer}
 *       lets the pipeline run end-to-end without any backend or Signal
 *       key infrastructure (NOT secure — dev/CI only).</li>
 *   <li><b>Future-proofing:</b> swapping algorithms (PQ-only, fan-out
 *       to multiple recipients, sealed-sender) becomes a one-class
 *       implementation rather than touching the engine.</li>
 * </ul>
 *
 * <h3>Integrator's contract</h3>
 *
 * Implementations MUST:
 * <ol>
 *   <li>Encrypt {@code metadataJson} so that <em>only</em> the recipient
 *       device can decrypt it. The server, the network, and any S3
 *       intermediary must see opaque bytes.</li>
 *   <li>Be idempotent across retries — a second call with the same input
 *       must succeed (Signal's Double Ratchet handles this naturally).</li>
 *   <li>Run their callback exactly once. The engine waits for it on the
 *       upload worker thread.</li>
 *   <li>Be safe to call from a background thread.</li>
 * </ol>
 *
 * <p>Implementations SHOULD:
 * <ul>
 *   <li>Bootstrap a session lazily on first contact (e.g. fetch the
 *       recipient's Signal pre-key bundle if no session exists).</li>
 *   <li>Surface enough error context in {@code onFailed(String)} so the
 *       app's log makes the failure debuggable.</li>
 * </ul>
 *
 * <p><b>Wire format note:</b> the {@code sealType} integer is written to
 * the {@code signal_msg_type} field on the WebSocket envelope. For Signal
 * Protocol implementations use 2 (WHISPER) or 3 (PREKEY); for the
 * passthrough use 0. Custom implementations can use any value the
 * matching {@link #open} side knows how to interpret.
 */
public interface MetadataSealer {

    /** Identifier returned in {@link #SEAL_TYPE_PASSTHROUGH} mode. */
    int SEAL_TYPE_PASSTHROUGH   =   0;
    /** Signal Protocol session message (continued conversation). */
    int SEAL_TYPE_SIGNAL_WHISPER =  2;
    /** Signal Protocol pre-key message (first message in a new session). */
    int SEAL_TYPE_SIGNAL_PREKEY  =  3;

    /**
     * Encrypts {@code metadataJson} for {@code recipientId} and reports
     * the result via {@code callback}. Asynchronous because Signal session
     * bootstrap may need a key-bundle network round-trip.
     */
    void seal(String metadataJson, String recipientId, SealCallback callback);

    /**
     * Decrypts a sealed payload received from {@code senderId}. The
     * {@code sealType} matches whatever the sender's {@link #seal}
     * call returned.
     */
    void open(String sealedB64, int sealType, String senderId, OpenCallback callback);

    interface SealCallback {
        /** @param encodedB64 Base64 (NO_WRAP) of the sealed bytes
         *  @param sealType   value to put on the wire so the receiver picks
         *                    the right decrypt path */
        void onSealed(String encodedB64, int sealType);
        void onFailed(String error);
    }

    interface OpenCallback {
        void onOpened(String metadataJson);
        void onFailed(String error);
    }
}
