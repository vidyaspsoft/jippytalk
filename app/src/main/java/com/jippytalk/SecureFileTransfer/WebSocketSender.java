package com.jippytalk.SecureFileTransfer;

/**
 * Abstraction the engine uses to deliver Signal-sealed metadata to the
 * receiver over the WebSocket. Defining it as an interface keeps the
 * file-transfer module decoupled from
 * {@link com.jippytalk.WebSocketConnection} — useful for unit tests and
 * for future transports (e.g. push-based fallback).
 *
 * <p>The host activity / application class supplies an implementation
 * via {@link SecureFileTransferEngine#setWebSocketSender(WebSocketSender)}
 * that calls {@code WebSocketConnection.sendSecureFileEvent(...)} (or
 * whichever method the chat layer ends up exposing).
 */
public interface WebSocketSender {

    /**
     * Pushes the encrypted file-transfer metadata to the receiver.
     *
     * <p>Wire envelope expected on the server:
     * <pre>
     * {
     *   "type":     "secure_file",
     *   "payload":  {
     *     "client_message_id": "...",
     *     "receiver_id":       "&lt;contact UUID&gt;",
     *     "sealed_metadata":   "&lt;Base64 Signal CiphertextMessage&gt;",
     *     "signal_msg_type":   2 | 3
     *   }
     * }
     * </pre>
     *
     * @param clientMessageId  unique id the app generated for this transfer
     *                         (matches the row in {@code TransferStateDatabase})
     * @param receiverId       recipient's user UUID
     * @param sealedMetadataB64 Signal-encrypted metadata blob, Base64 (NO_WRAP)
     * @param signalMessageType 2 (WHISPER) or 3 (PREKEY); the receiver
     *                         needs this to call the right decrypt path
     * @return true if the message was either sent or queued for the next
     *         reconnect; false if the WebSocket layer is unrecoverable
     */
    boolean sendSecureFileEvent(String clientMessageId,
                                String receiverId,
                                String sealedMetadataB64,
                                int signalMessageType);
}
