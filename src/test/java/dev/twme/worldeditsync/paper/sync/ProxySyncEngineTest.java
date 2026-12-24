package dev.twme.worldeditsync.paper.sync;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.when;

import java.io.ByteArrayOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Deque;
import java.util.UUID;
import java.util.concurrent.ConcurrentLinkedDeque;

import org.bukkit.entity.Player;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import dev.twme.worldeditsync.common.Constants;
import dev.twme.worldeditsync.common.config.TransferConfig;
import dev.twme.worldeditsync.common.crypto.MessageCipher;
import dev.twme.worldeditsync.common.protocol.MessageType;
import dev.twme.worldeditsync.common.protocol.PluginMessageCodec;
import dev.twme.worldeditsync.common.protocol.ProtocolCodec;
import dev.twme.worldeditsync.common.protocol.ProtocolCodec.ParsedMessage;
import dev.twme.worldeditsync.common.util.HashUtil;
import dev.twme.worldeditsync.paper.testing.FakeClipboards;
import dev.twme.worldeditsync.paper.testing.FakeServer;
import dev.twme.worldeditsync.paper.ui.ActionBarProgress;

public class ProxySyncEngineTest {

    private static final String TOKEN = "test-token";

    private final FakeServer server = new FakeServer();
    private final FakeClipboards clipboards = new FakeClipboards();
    private final TransferConfig config = new TransferConfig();
    private final MessageCipher cipher = new MessageCipher(TOKEN);
    private final PluginMessageCodec proxyCodec = PluginMessageCodec.forProxy(TOKEN);
    private final ProxySyncEngine engine = new ProxySyncEngine(
            server.plugin, clipboards, TOKEN, config, new ActionBarProgress(server.plugin, false));

    private final Deque<ParsedMessage> toProxy = new ConcurrentLinkedDeque<>();
    private Player player;
    private byte[] storedPayload;
    private String storedHash;
    private int downloadRequests;
    private int uploads;
    private int syncRequests;
    private int chunksLeft;
    private boolean rejectUploads;
    private final ByteArrayOutputStream received = new ByteArrayOutputStream();

    @Before
    public void setUp() {
        player = server.addPlayer("Tester");
        doAnswer(call -> {
            toProxy.add(proxyCodec.decode(call.getArgument(2)));
            return null;
        }).when(player).sendPluginMessage(any(), anyString(), any(byte[].class));
        engine.start();
    }

    @After
    public void tearDown() {
        engine.shutdown();
        server.close();
    }

    @Test
    public void unreadableRemoteClipboardDoesNotRestartTheDownloadForever() throws Exception {
        store(FakeClipboards.bytes(FakeClipboards.UNREADABLE));

        engine.onPlayerJoin(player);
        runProxy(200);

        assertEquals(1, downloadRequests);
        assertNull(clipboards.heldContent(player));
    }

    @Test
    public void downloadIsRetriedAfterRunningOutOfMemory() throws Exception {
        store(FakeClipboards.bytes("remote"));
        clipboards.outOfMemory = true;
        engine.onPlayerJoin(player);
        runProxy(20);
        assertNull(clipboards.heldContent(player));

        server.runTimeouts();
        runProxy(20);

        assertEquals(2, downloadRequests);
        assertEquals("remote", clipboards.heldContent(player));
    }

    @Test
    public void newCopyIsUploadedAfterAnUnreadableRemoteClipboard() throws Exception {
        clipboards.copy(player, "left over from an earlier visit");
        store(FakeClipboards.bytes(FakeClipboards.UNREADABLE));
        engine.onPlayerJoin(player);
        runProxy(200);

        server.runTimers();
        runProxy(20);
        assertEquals("a stale clipboard must not replace the remote one", 0, uploads);

        clipboards.copy(player, "fresh");
        server.runTimers();
        runProxy(20);
        assertEquals(1, uploads);
    }

    @Test
    public void chunksQueuedDuringAServerStallAreNotDropped() throws Exception {
        // 300 chunks is what the proxy sends at its normal pace while the backend stalls for 2 s.
        config.setChunkSize(Constants.MIN_CHUNK_SIZE);
        byte[] content = new byte[300 * Constants.MIN_CHUNK_SIZE - MessageCipher.ENCRYPTION_OVERHEAD_BYTES];
        Arrays.fill(content, (byte) 'x');
        store(content);

        engine.onPlayerJoin(player);
        runProxy(50);

        assertEquals(content.length, clipboards.heldContent(player).length());
    }

    @Test
    public void oversizedClipboardIsReportedOnceAndNotSerializedOnEveryScan() throws Exception {
        engine.onPlayerJoin(player);
        runProxy(5);
        clipboards.copyOversized(player);

        for (int i = 0; i < 5; i++) {
            server.runTimers();
        }

        assertEquals(1, clipboards.serializations.get());
        assertEquals(server.warnings.toString(), 1, server.warnings.size());
    }

    @Test
    public void uploadIsSentInChunksAndMarkedAsSynchronized() throws Exception {
        config.setChunkSize(Constants.MIN_CHUNK_SIZE);
        engine.onPlayerJoin(player);
        runProxy(5);
        clipboards.copy(player, "y".repeat(20 * Constants.MIN_CHUNK_SIZE));

        server.runTimers();
        runProxy(20);

        assertEquals(1, uploads);
        assertArrayEquals(FakeClipboards.bytes("y".repeat(20 * Constants.MIN_CHUNK_SIZE)),
                cipher.decrypt(received.toByteArray()));

        server.runTimers();
        runProxy(5);
        assertEquals("an unchanged clipboard is not uploaded again", 1, uploads);
    }

    @Test
    public void rejectedUploadIsNotRepeatedOnEveryScan() throws Exception {
        rejectUploads = true;
        engine.onPlayerJoin(player);
        runProxy(5);
        clipboards.copy(player, "content");

        for (int i = 0; i < 5; i++) {
            server.runTimers();
            runProxy(5);
        }

        assertEquals(1, uploads);
    }

    @Test
    public void deniedPlayerNeverContactsTheProxy() throws Exception {
        when(player.hasPermission(Constants.SYNC_PERMISSION)).thenReturn(false);
        clipboards.copy(player, "private");

        engine.onPlayerJoin(player);
        server.runTimers();
        runProxy(5);

        assertEquals(0, syncRequests);
        assertEquals(0, uploads);
    }

    @Test
    public void revokedPermissionStopsARunningDownload() throws Exception {
        store(FakeClipboards.bytes("remote"));
        engine.onPlayerJoin(player);
        server.tick();
        String requestId = readId(toProxy.poll());
        send(ProtocolCodec.encodeSyncHash(requestId, storedHash));
        String downloadId = readId(toProxy.poll());

        when(player.hasPermission(Constants.SYNC_PERMISSION)).thenReturn(false);
        sendDownload(downloadId);
        server.settle();

        assertNull(clipboards.heldContent(player));
        assertEquals(MessageType.CANCEL, toProxy.poll().type());
    }

    @Test
    public void clipboardIsNotUploadedBeforeTheProxyHasAnswered() throws Exception {
        engine.onPlayerJoin(player);
        clipboards.copy(player, "content");

        server.runTimers();

        assertTrue(toProxy.stream().allMatch(message -> message.type() == MessageType.SYNC_REQUEST));
        runProxy(5);
        server.runTimers();
        runProxy(5);
        assertEquals(1, uploads);
    }

    private void store(byte[] content) {
        storedPayload = cipher.encrypt(content);
        storedHash = HashUtil.sha256Hex(content);
    }

    /** Plays the proxy side of the protocol, delivering each download as one burst. */
    private void runProxy(int ticks) throws Exception {
        for (int i = 0; i < ticks; i++) {
            server.tick();
            Thread.sleep(1L);
            Deque<ParsedMessage> received = new ArrayDeque<>();
            for (ParsedMessage message; (message = toProxy.poll()) != null; ) {
                received.add(message);
            }
            for (ParsedMessage message : received) {
                answer(message);
            }
        }
        server.settle();
    }

    private void answer(ParsedMessage message) throws Exception {
        try (DataInputStream input = ProtocolCodec.payloadStream(message)) {
            String id = input.readUTF();
            if (message.type() == MessageType.SYNC_REQUEST) {
                syncRequests++;
                send(storedPayload == null
                        ? ProtocolCodec.encodeSyncNoData(id)
                        : ProtocolCodec.encodeSyncHash(id, storedHash));
            } else if (message.type() == MessageType.UPLOAD_BEGIN) {
                uploads++;
                input.readInt();
                chunksLeft = input.readInt();
                received.reset();
                send(rejectUploads
                        ? ProtocolCodec.encodeCancel(id, "invalid_upload")
                        : ProtocolCodec.encodeUploadReady(id));
            } else if (message.type() == MessageType.UPLOAD_CHUNK) {
                input.readInt();
                received.write(input.readNBytes(input.readInt()));
                if (--chunksLeft == 0) {
                    send(ProtocolCodec.encodeUploadAck(id));
                }
            } else if (message.type() == MessageType.DOWNLOAD_REQUEST) {
                downloadRequests++;
                sendDownload(id);
            }
        }
    }

    private static String readId(ParsedMessage message) throws IOException {
        return ProtocolCodec.payloadStream(message).readUTF();
    }

    private void sendDownload(String requestId) {
        int chunkSize = config.getChunkSize();
        int chunks = (storedPayload.length + chunkSize - 1) / chunkSize;
        String sessionId = UUID.randomUUID().toString();
        send(ProtocolCodec.encodeDownloadBegin(
                requestId, sessionId, storedPayload.length, chunks, storedHash));
        for (int i = 0; i < chunks; i++) {
            send(ProtocolCodec.encodeDownloadChunk(sessionId, i, Arrays.copyOfRange(
                    storedPayload, i * chunkSize,
                    Math.min(storedPayload.length, (i + 1) * chunkSize))));
        }
    }

    private void send(byte[] protocolMessage) {
        engine.onPluginMessageReceived(
                Constants.CHANNEL, player, proxyCodec.encode(protocolMessage));
    }
}
