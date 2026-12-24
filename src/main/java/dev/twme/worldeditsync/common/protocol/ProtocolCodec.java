package dev.twme.worldeditsync.common.protocol;

import dev.twme.worldeditsync.common.Constants;

import java.io.*;

/**
 * Codec for encoding/decoding all protocol messages.
 *
 * Wire format: [1 byte: protocol version] [1 byte: MessageType] [N bytes: payload]
 */
public final class ProtocolCodec {

    private ProtocolCodec() {
    }

    // ── Encoding ────────────────────────────────────────────────

    public static byte[] encodeUploadBegin(String sessionId, int totalBytes, int totalChunks, String hash) {
        return encode(MessageType.UPLOAD_BEGIN, out -> {
            out.writeUTF(sessionId);
            out.writeInt(totalBytes);
            out.writeInt(totalChunks);
            out.writeUTF(hash);
        });
    }

    public static byte[] encodeUploadChunk(String sessionId, int chunkIndex, byte[] data) {
        return encodeChunk(MessageType.UPLOAD_CHUNK, sessionId, chunkIndex, data);
    }

    public static byte[] encodeUploadAck(String sessionId) {
        return encodeId(MessageType.UPLOAD_ACK, sessionId);
    }

    public static byte[] encodeUploadReady(String sessionId) {
        return encodeId(MessageType.UPLOAD_READY, sessionId);
    }

    public static byte[] encodeSyncRequest(String requestId) {
        return encodeId(MessageType.SYNC_REQUEST, requestId);
    }

    public static byte[] encodeSyncHash(String requestId, String hash) {
        return encode(MessageType.SYNC_HASH, out -> {
            out.writeUTF(requestId);
            out.writeUTF(hash);
        });
    }

    public static byte[] encodeSyncNoData(String requestId) {
        return encodeId(MessageType.SYNC_NO_DATA, requestId);
    }

    public static byte[] encodeDownloadRequest(String requestId) {
        return encodeId(MessageType.DOWNLOAD_REQUEST, requestId);
    }

    public static byte[] encodeDownloadBegin(String requestId, String sessionId,
                                             int totalBytes, int totalChunks, String hash) {
        return encode(MessageType.DOWNLOAD_BEGIN, out -> {
            out.writeUTF(requestId);
            out.writeUTF(sessionId);
            out.writeInt(totalBytes);
            out.writeInt(totalChunks);
            out.writeUTF(hash);
        });
    }

    public static byte[] encodeDownloadChunk(String sessionId, int chunkIndex, byte[] data) {
        return encodeChunk(MessageType.DOWNLOAD_CHUNK, sessionId, chunkIndex, data);
    }

    public static byte[] encodeDownloadAck(String sessionId) {
        return encodeId(MessageType.DOWNLOAD_ACK, sessionId);
    }

    public static byte[] encodeCancel(String sessionId, String reason) {
        String text = reason == null ? "unspecified" : reason;
        return encode(MessageType.CANCEL, out -> {
            out.writeUTF(sessionId);
            out.writeUTF(text.length() <= Constants.MAX_CANCEL_REASON_LENGTH
                    ? text : text.substring(0, Constants.MAX_CANCEL_REASON_LENGTH));
        });
    }

    private static byte[] encodeId(MessageType type, String id) {
        return encode(type, out -> out.writeUTF(id));
    }

    private static byte[] encodeChunk(MessageType type, String sessionId, int chunkIndex, byte[] data) {
        return encode(type, out -> {
            out.writeUTF(sessionId);
            out.writeInt(chunkIndex);
            out.writeInt(data.length);
            out.write(data);
        });
    }

    private static byte[] encode(MessageType type, PayloadWriter payload) {
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (DataOutputStream out = new DataOutputStream(bytes)) {
            out.writeByte(Constants.PROTOCOL_VERSION);
            out.writeByte(type.getId());
            payload.write(out);
        } catch (IOException e) {
            throw new UncheckedIOException("Failed to encode " + type, e);
        }
        return bytes.toByteArray();
    }

    @FunctionalInterface
    private interface PayloadWriter {
        void write(DataOutputStream out) throws IOException;
    }

    // ── Decoding ────────────────────────────────────────────────

    /**
     * Decode a raw message into a ParsedMessage.
     * Returns null if the message is invalid or uses an incompatible protocol version.
     */
    public static ParsedMessage decode(byte[] raw) {
        if (raw == null || raw.length < 2 || raw.length > Constants.MAX_PLUGIN_MESSAGE_SIZE) {
            return null;
        }
        try (DataInputStream in = new DataInputStream(new ByteArrayInputStream(raw))) {
            byte version = in.readByte();
            if (version != Constants.PROTOCOL_VERSION) {
                return null;
            }
            byte typeId = in.readByte();
            MessageType type = MessageType.fromId(typeId);
            if (type == null) {
                return null;
            }

            // Read remaining bytes as payload
            byte[] payload = in.readAllBytes();
            return new ParsedMessage(type, payload);
        } catch (IOException e) {
            return null;
        }
    }

    /**
     * Helper to read fields from a ParsedMessage payload.
     */
    public static DataInputStream payloadStream(ParsedMessage msg) {
        return new DataInputStream(new ByteArrayInputStream(msg.payload()));
    }

    // ── Parsed message record ───────────────────────────────────

    public record ParsedMessage(MessageType type, byte[] payload) {
    }
}
