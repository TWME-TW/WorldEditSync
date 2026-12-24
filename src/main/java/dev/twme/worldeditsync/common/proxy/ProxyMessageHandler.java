package dev.twme.worldeditsync.common.proxy;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import dev.twme.worldeditsync.common.config.TransferConfig;
import dev.twme.worldeditsync.common.crypto.MessageCipher;
import dev.twme.worldeditsync.common.model.ClipboardPayload;
import dev.twme.worldeditsync.common.protocol.InboundMessageLimiter;
import dev.twme.worldeditsync.common.protocol.PluginMessageCodec;
import dev.twme.worldeditsync.common.protocol.ProtocolCodec;
import dev.twme.worldeditsync.common.protocol.ProtocolCodec.ParsedMessage;
import dev.twme.worldeditsync.common.protocol.ProtocolValidation;
import dev.twme.worldeditsync.common.protocol.TransferSession;

/**
 * Handles plugin messages from backend servers and stores clipboards on the proxy.
 *
 * @param <P> the platform's player type
 * @param <S> the platform's backend connection type
 */
public final class ProxyMessageHandler<P, S> {

    private final ProxyPlatform<P, S> platform;
    private final ProxyClipboardStore store;
    private final TransferConfig config;
    private final int chunkSize;
    private final PluginMessageCodec pluginMessageCodec;
    private final InboundMessageLimiter inboundMessageLimiter = new InboundMessageLimiter();
    private final ConcurrentHashMap<UUID, Long> invalidMessageWarnings = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, String> activeDownloads = new ConcurrentHashMap<>();

    public ProxyMessageHandler(ProxyPlatform<P, S> platform, ProxyConfig config) {
        this(platform, config,
                new ProxyClipboardStore(config.getTransfer().getMemoryLimitBytes()));
    }

    ProxyMessageHandler(ProxyPlatform<P, S> platform, ProxyConfig config,
                        ProxyClipboardStore store) {
        this.platform = platform;
        this.store = store;
        this.config = config.getTransfer();
        this.chunkSize = this.config.getChunkSize();
        this.pluginMessageCodec = PluginMessageCodec.forProxy(config.getToken());
    }

    public void handleMessage(P player, byte[] data) {
        int messageLength = data == null ? -1 : data.length;
        if (!inboundMessageLimiter.tryAcquire(platform.playerId(player), messageLength)) {
            warnInvalidMessage(player, "Rate-limited protocol messages from ");
            return;
        }
        ParsedMessage msg = pluginMessageCodec.decode(data);
        if (msg == null) {
            inboundMessageLimiter.recordInvalidMessage(platform.playerId(player));
            warnInvalidMessage(player, "Invalid protocol message from ");
            return;
        }

        try {
            switch (msg.type()) {
                case SYNC_REQUEST -> handleSyncRequest(player, msg);
                case UPLOAD_BEGIN -> handleUploadBegin(player, msg);
                case UPLOAD_CHUNK -> handleUploadChunk(player, msg);
                case DOWNLOAD_REQUEST -> handleDownloadRequest(player, msg);
                case DOWNLOAD_ACK -> handleDownloadAck(player, msg);
                case CANCEL -> handleCancel(player, msg);
                default -> platform.warn("Unexpected message type from Paper: " + msg.type());
            }
        } catch (Exception e) {
            platform.error("Error handling message " + msg.type() + " from "
                    + platform.playerName(player) + ": " + e.getMessage());
        }
    }

    private void handleUploadBegin(P player, ParsedMessage msg) throws IOException {
        DataInputStream in = ProtocolCodec.payloadStream(msg);
        String sessionId = in.readUTF();
        int totalBytes = in.readInt();
        int totalChunks = in.readInt();
        String hash = in.readUTF();

        long maxPayloadSize = (long) config.getMaxClipboardSize() + MessageCipher.ENCRYPTION_OVERHEAD_BYTES;
        if (!ProtocolValidation.isSessionId(sessionId)
                || !ProtocolValidation.isSha256(hash)
                || !ProtocolValidation.exhausted(in)
                || totalBytes > maxPayloadSize
                || !TransferSession.isValidLayout(totalBytes, totalChunks, chunkSize)) {
            platform.warn("Upload rejected from " + platform.playerName(player)
                    + ": invalid transfer layout (" + totalBytes + " bytes, " + totalChunks + " chunks)");
            if (ProtocolValidation.isSessionId(sessionId)) {
                sendToPlayer(player, ProtocolCodec.encodeCancel(sessionId, "invalid_upload"));
            }
            return;
        }

        TransferSession session = new TransferSession(
                sessionId, totalChunks, totalBytes, chunkSize, hash);
        if (!store.addUploadSession(sessionId, platform.playerId(player), session)) {
            sendToPlayer(player, ProtocolCodec.encodeCancel(sessionId, "duplicate_session"));
            return;
        }

        sendToPlayer(player, ProtocolCodec.encodeUploadReady(sessionId));
        platform.debug("Upload begin from " + platform.playerName(player) + ": " + totalBytes + " bytes, " + totalChunks + " chunks");
    }

    private void handleUploadChunk(P player, ParsedMessage msg) throws IOException {
        DataInputStream in = ProtocolCodec.payloadStream(msg);
        String sessionId = in.readUTF();
        int chunkIndex = in.readInt();
        int chunkLength = in.readInt();
        if (!ProtocolValidation.isSessionId(sessionId)
                || chunkIndex < 0
                || chunkLength <= 0
                || chunkLength > chunkSize) {
            if (ProtocolValidation.isSessionId(sessionId)) {
                rejectUpload(player, sessionId, "invalid_chunk_length");
            }
            return;
        }
        byte[] chunkData = in.readNBytes(chunkLength);
        if (chunkData.length != chunkLength || !ProtocolValidation.exhausted(in)) {
            rejectUpload(player, sessionId, "truncated_chunk");
            return;
        }

        TransferSession session = store.getUploadSession(sessionId);
        if (session == null) {
            platform.debug("Chunk for unknown upload session: " + sessionId);
            return;
        }
        if (!platform.playerId(player).equals(store.getSessionOwner(sessionId))) {
            platform.warn("Chunk owner mismatch for upload session: " + sessionId);
            return;
        }
        try {
            session.addChunk(chunkIndex, chunkData);
        } catch (IllegalArgumentException | IllegalStateException e) {
            rejectUpload(player, sessionId, e.getMessage());
            return;
        }

        if (session.tryClaimCompletion()) {
            completeUpload(player, session, sessionId);
        }
    }

    private void completeUpload(P player, TransferSession session, String sessionId) {
        if (!store.completeUploadSession(sessionId, platform.playerId(player), session)) {
            platform.debug("Ignoring stale completed upload for " + platform.playerName(player)
                    + " (session: " + sessionId + ")");
            return;
        }
        sendToPlayer(player, ProtocolCodec.encodeUploadAck(sessionId));
        platform.debug("Upload complete for " + platform.playerName(player)
                + ", hash: " + session.getExpectedHash());
    }

    private void rejectUpload(P player, String sessionId, String reason) {
        store.removeUploadSession(sessionId, platform.playerId(player));
        sendToPlayer(player, ProtocolCodec.encodeCancel(sessionId, reason));
        platform.warn("Upload session rejected from " + platform.playerName(player)
                + " (session: " + sessionId + "): " + reason);
    }

    private void handleSyncRequest(P player, ParsedMessage msg) throws IOException {
        DataInputStream in = ProtocolCodec.payloadStream(msg);
        String requestId = in.readUTF();
        if (!ProtocolValidation.isSessionId(requestId) || !ProtocolValidation.exhausted(in)) {
            platform.warn("Malformed sync request from " + platform.playerName(player));
            return;
        }

        // The player has left the server that was uploading, so its upload can only be
        // committed as it is or dropped. Repeated requests simply get the same answer again.
        if (store.settleUploadForOwner(platform.playerId(player))) {
            platform.warn("Discarded an incomplete upload before answering initial sync for "
                    + platform.playerName(player));
        }
        ClipboardPayload payload = store.getClipboard(platform.playerId(player));
        if (payload != null) {
            sendToPlayer(player, ProtocolCodec.encodeSyncHash(requestId, payload.getHash()));
        } else {
            sendToPlayer(player, ProtocolCodec.encodeSyncNoData(requestId));
        }
    }

    private void handleDownloadRequest(P player, ParsedMessage msg) throws IOException {
        DataInputStream in = ProtocolCodec.payloadStream(msg);
        String requestId = in.readUTF();
        if (!ProtocolValidation.isSessionId(requestId) || !ProtocolValidation.exhausted(in)) {
            platform.warn("Malformed download request from " + platform.playerName(player));
            return;
        }
        UUID playerId = platform.playerId(player);
        ClipboardPayload payload = store.getClipboard(playerId);

        if (payload == null) {
            sendToPlayer(player, ProtocolCodec.encodeCancel(requestId, "clipboard_not_found"));
            return;
        }

        sendClipboardToPlayer(player, requestId, payload);
    }

    private void sendClipboardToPlayer(P player, String requestId, ClipboardPayload payload) {
        S destination = platform.currentServer(player);
        if (destination == null) {
            return;
        }
        byte[] data = payload.getData();
        int totalChunks = TransferSession.chunkCount(data.length, chunkSize);
        String sessionId = UUID.randomUUID().toString();
        activeDownloads.put(platform.playerId(player), sessionId);

        byte[] beginMsg = ProtocolCodec.encodeDownloadBegin(
                requestId, sessionId, data.length, totalChunks, payload.getHash());
        sendToServer(destination, beginMsg);
        scheduleDownloadPump(player, destination, data, sessionId, totalChunks, 0);
    }

    private void scheduleDownloadPump(P player, S destination, byte[] data,
                                      String sessionId, int totalChunks, int nextChunk) {
        platform.schedule(() -> {
            if (!platform.isConnected(player)
                    || !sessionId.equals(activeDownloads.get(platform.playerId(player)))
                    || !destination.equals(platform.currentServer(player))) {
                return;
            }

            int chunkIndex = nextChunk;
            int limit = Math.min(totalChunks, chunkIndex + config.getChunksPerPump());
            while (chunkIndex < limit) {
                int offset = chunkIndex * chunkSize;
                int length = Math.min(chunkSize, data.length - offset);
                byte[] chunk = new byte[length];
                System.arraycopy(data, offset, chunk, 0, length);
                sendToServer(destination,
                        ProtocolCodec.encodeDownloadChunk(sessionId, chunkIndex, chunk));
                chunkIndex++;
            }
            if (chunkIndex < totalChunks) {
                scheduleDownloadPump(player, destination, data, sessionId, totalChunks, chunkIndex);
            }
        }, pumpIntervalMs());
    }

    private long pumpIntervalMs() {
        return Math.max(50L, Math.max(1L, config.getChunkSendDelayMs()) * config.getChunksPerPump());
    }

    private void handleDownloadAck(P player, ParsedMessage msg) throws IOException {
        DataInputStream in = ProtocolCodec.payloadStream(msg);
        String sessionId = in.readUTF();
        if (!ProtocolValidation.isSessionId(sessionId) || !ProtocolValidation.exhausted(in)) {
            platform.warn("Malformed download acknowledgement from " + platform.playerName(player));
            return;
        }
        activeDownloads.remove(platform.playerId(player), sessionId);
        platform.debug("Download acknowledged by " + platform.playerName(player) + " session: " + sessionId);
    }

    private void handleCancel(P player, ParsedMessage msg) throws IOException {
        DataInputStream in = ProtocolCodec.payloadStream(msg);
        String sessionId = in.readUTF();
        String reason = in.readUTF();
        if (!ProtocolValidation.isSessionId(sessionId)
                || !ProtocolValidation.isReason(reason)
                || !ProtocolValidation.exhausted(in)) {
            platform.warn("Malformed cancellation from " + platform.playerName(player));
            return;
        }

        store.removeUploadSession(sessionId, platform.playerId(player));
        activeDownloads.remove(platform.playerId(player), sessionId);
        platform.debug("Transfer cancelled by " + platform.playerName(player) + ": " + reason);
    }

    private void sendToPlayer(P player, byte[] protocolMessage) {
        S server = platform.isConnected(player) ? platform.currentServer(player) : null;
        if (server != null) {
            sendToServer(server, protocolMessage);
        }
    }

    private void sendToServer(S server, byte[] protocolMessage) {
        platform.sendPluginMessage(server, pluginMessageCodec.encode(protocolMessage));
    }

    /** Drops expired data. Clipboards only start to expire once their player has left. */
    public void cleanup() {
        store.cleanupExpiredSessions(config.getSessionTimeoutMs());
        store.cleanupExpiredClipboards(config.getClipboardTtlMinutes(), platform::isOnline);
    }

    public void removePlayer(UUID playerId) {
        inboundMessageLimiter.remove(playerId);
        invalidMessageWarnings.remove(playerId);
        activeDownloads.remove(playerId);
        store.settleUploadForOwner(playerId);
        store.touchClipboard(playerId);
    }

    public void shutdown() {
        activeDownloads.clear();
        invalidMessageWarnings.clear();
        inboundMessageLimiter.clear();
        store.shutdown();
    }

    private void warnInvalidMessage(P player, String prefix) {
        long now = System.currentTimeMillis();
        Long previous = invalidMessageWarnings.put(platform.playerId(player), now);
        if (previous == null || now - previous >= 5_000L) {
            platform.warn(prefix + platform.playerName(player));
        }
    }
}
