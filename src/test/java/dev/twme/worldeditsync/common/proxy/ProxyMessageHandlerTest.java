package dev.twme.worldeditsync.common.proxy;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Random;
import java.util.UUID;

import org.junit.Test;

import dev.twme.worldeditsync.common.config.TransferConfig;
import dev.twme.worldeditsync.common.protocol.MessageType;
import dev.twme.worldeditsync.common.protocol.PluginMessageCodec;
import dev.twme.worldeditsync.common.protocol.ProtocolCodec;
import dev.twme.worldeditsync.common.protocol.ProtocolCodec.ParsedMessage;
import dev.twme.worldeditsync.common.protocol.TransferSession;

public class ProxyMessageHandlerTest {

    private static final int CHUNK_SIZE = 1024;
    private static final String HASH = "a".repeat(64);

    private final UUID player = UUID.randomUUID();
    private final FakePlatform platform = new FakePlatform();
    private final PluginMessageCodec paperCodec = PluginMessageCodec.forPaper("test-token");
    private final ProxyClipboardStore store = new ProxyClipboardStore();
    private final ProxyMessageHandler<UUID, String> handler =
            new ProxyMessageHandler<>(platform, config(), store);

    @Test
    public void storesAnUploadAndServesItOnTheNextServer() throws Exception {
        byte[] data = randomBytes(2 * CHUNK_SIZE + 10);
        String sessionId = beginUpload(data);
        assertEquals(MessageType.UPLOAD_READY, platform.lastMessage().type());
        sendChunk(sessionId, data, 2);
        sendChunk(sessionId, data, 0);
        assertNull(store.getClipboard(player));
        sendChunk(sessionId, data, 1);
        assertEquals(MessageType.UPLOAD_ACK, platform.lastMessage().type());
        assertArrayEquals(data, store.getClipboard(player).getData());

        platform.server = "second";
        platform.sent.clear();
        String requestId = UUID.randomUUID().toString();
        send(ProtocolCodec.encodeSyncRequest(requestId));
        try (DataInputStream answer = ProtocolCodec.payloadStream(platform.lastMessage())) {
            assertEquals(requestId, answer.readUTF());
            assertEquals(HASH, answer.readUTF());
        }

        platform.sent.clear();
        send(ProtocolCodec.encodeDownloadRequest(requestId));
        platform.runScheduled();
        assertArrayEquals(data, platform.downloadedBytes());
        assertTrue(platform.sent.stream().allMatch(sent -> sent.server.equals("second")));
    }

    @Test
    public void downloadStopsWhenThePlayerChangesServers() throws Exception {
        store(randomBytes(20 * CHUNK_SIZE));
        send(ProtocolCodec.encodeDownloadRequest(UUID.randomUUID().toString()));
        platform.scheduled.poll().run();
        int sent = platform.sent.size();

        platform.server = "second";
        platform.runScheduled();

        assertEquals(sent, platform.sent.size());
    }

    @Test
    public void newServerDiscardsAnUploadThePlayerLeftUnfinished() throws Exception {
        beginUpload(randomBytes(2 * CHUNK_SIZE));

        platform.server = "second";
        send(ProtocolCodec.encodeSyncRequest(UUID.randomUUID().toString()));

        assertEquals(MessageType.SYNC_NO_DATA, platform.lastMessage().type());
        assertFalse(store.hasActiveUpload(player));
    }

    @Test
    public void malformedChunkCancelsTheUpload() throws Exception {
        String sessionId = beginUpload(randomBytes(2 * CHUNK_SIZE));

        send(ProtocolCodec.encodeUploadChunk(sessionId, 0, new byte[3]));

        assertEquals(MessageType.CANCEL, platform.lastMessage().type());
        assertNull(store.getUploadSession(sessionId));
    }

    @Test
    public void clipboardOutlivesTheExpiryPeriodWhileItsPlayerIsOnline() throws Exception {
        ProxyClipboardStore oldStore = new ProxyClipboardStore(
                1024L, () -> System.currentTimeMillis() - 7_200_000L);
        ProxyMessageHandler<UUID, String> oldHandler =
                new ProxyMessageHandler<>(platform, config(), oldStore);
        store(oldStore, new byte[] {1});

        oldHandler.cleanup();
        assertNotNull(oldStore.getClipboard(player));

        platform.online = false;
        oldHandler.removePlayer(player);
        oldHandler.cleanup();
        assertNotNull("expiry starts when the player leaves", oldStore.getClipboard(player));
    }

    @Test
    public void unauthenticatedMessagesAreIgnored() {
        handler.handleMessage(player, PluginMessageCodec.forPaper("wrong-token")
                .encode(ProtocolCodec.encodeSyncRequest(UUID.randomUUID().toString())));

        assertTrue(platform.sent.isEmpty());
    }

    private static ProxyConfig config() {
        TransferConfig transfer = new TransferConfig();
        transfer.setChunkSize(CHUNK_SIZE);
        return new ProxyConfig("test-token", transfer);
    }

    private void store(byte[] data) {
        store(store, data);
    }

    private void store(ProxyClipboardStore target, byte[] data) {
        TransferSession session = new TransferSession("stored", 1, data.length, data.length, HASH);
        assertTrue(target.addUploadSession("stored", player, session));
        session.addChunk(0, data);
        assertTrue(target.completeUploadSession("stored", player, session));
    }

    private String beginUpload(byte[] data) {
        String sessionId = UUID.randomUUID().toString();
        send(ProtocolCodec.encodeUploadBegin(sessionId, data.length,
                TransferSession.chunkCount(data.length, CHUNK_SIZE), HASH));
        return sessionId;
    }

    private void sendChunk(String sessionId, byte[] data, int index) {
        send(ProtocolCodec.encodeUploadChunk(sessionId, index, java.util.Arrays.copyOfRange(
                data, index * CHUNK_SIZE, Math.min(data.length, (index + 1) * CHUNK_SIZE))));
    }

    private void send(byte[] protocolMessage) {
        handler.handleMessage(player, paperCodec.encode(protocolMessage));
    }

    private static byte[] randomBytes(int length) {
        byte[] bytes = new byte[length];
        new Random(1L).nextBytes(bytes);
        return bytes;
    }

    private record Sent(String server, ParsedMessage message) {
    }

    private final class FakePlatform implements ProxyPlatform<UUID, String> {
        private final List<Sent> sent = new ArrayList<>();
        private final Deque<Runnable> scheduled = new ArrayDeque<>();
        private String server = "first";
        private boolean online = true;

        private ParsedMessage lastMessage() {
            return sent.get(sent.size() - 1).message;
        }

        private void runScheduled() {
            for (Runnable task; (task = scheduled.poll()) != null; ) {
                task.run();
            }
        }

        private byte[] downloadedBytes() throws IOException {
            ByteArrayOutputStream bytes = new ByteArrayOutputStream();
            for (Sent entry : sent) {
                if (entry.message.type() == MessageType.DOWNLOAD_CHUNK) {
                    DataInputStream chunk = ProtocolCodec.payloadStream(entry.message);
                    chunk.readUTF();
                    chunk.readInt();
                    bytes.write(chunk.readNBytes(chunk.readInt()));
                }
            }
            return bytes.toByteArray();
        }

        @Override
        public UUID playerId(UUID id) {
            return id;
        }

        @Override
        public String playerName(UUID id) {
            return "Tester";
        }

        @Override
        public boolean isConnected(UUID id) {
            return online;
        }

        @Override
        public boolean isOnline(UUID id) {
            return online;
        }

        @Override
        public String currentServer(UUID id) {
            return server;
        }

        @Override
        public void sendPluginMessage(String target, byte[] message) {
            sent.add(new Sent(target, paperCodec.decode(message)));
        }

        @Override
        public void schedule(Runnable task, long delayMs) {
            scheduled.add(task);
        }

        @Override
        public void debug(String message) {
        }

        @Override
        public void warn(String message) {
        }

        @Override
        public void error(String message) {
            throw new AssertionError(message);
        }
    }
}
