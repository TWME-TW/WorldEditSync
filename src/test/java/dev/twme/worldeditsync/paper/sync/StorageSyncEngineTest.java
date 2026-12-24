package dev.twme.worldeditsync.paper.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.when;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.bukkit.entity.Player;
import org.junit.After;
import org.junit.Test;

import dev.twme.worldeditsync.common.Constants;
import dev.twme.worldeditsync.common.config.TransferConfig;
import dev.twme.worldeditsync.common.storage.ClipboardStorage;
import dev.twme.worldeditsync.common.storage.StoredClipboard;
import dev.twme.worldeditsync.common.util.HashUtil;
import dev.twme.worldeditsync.paper.testing.FakeClipboards;
import dev.twme.worldeditsync.paper.testing.FakeServer;
import dev.twme.worldeditsync.paper.ui.ActionBarProgress;

public class StorageSyncEngineTest {

    private final FakeServer server = new FakeServer();
    private final FakeClipboards clipboards = new FakeClipboards();
    private final FakeStorage storage = new FakeStorage();
    private final StorageSyncEngine engine = new StorageSyncEngine(
            server.plugin, clipboards, storage,
            new TransferConfig(), 40, new ActionBarProgress(server.plugin, false));

    @After
    public void tearDown() {
        engine.shutdown();
        server.close();
    }

    @Test
    public void oneScanReachesEveryOnlinePlayer() throws Exception {
        List<Player> players = new ArrayList<>();
        for (int i = 0; i < 12; i++) {
            Player player = join("Player" + i);
            clipboards.copy(player, "clipboard-" + i);
            players.add(player);
        }
        storage.latencyMs = 5L;
        start();

        server.runTimers();

        assertEquals(players.size(), storage.inspected.size());
        for (int i = 0; i < players.size(); i++) {
            assertEquals("clipboard-" + i, storage.content(players.get(i)));
        }
    }

    @Test
    public void unreadableRemoteClipboardIsNotDownloadedOnEveryScan() throws Exception {
        Player player = join("Tester");
        storage.put(player, FakeClipboards.UNREADABLE);
        start();

        scan(5);

        assertEquals(1, storage.downloads.get());
    }

    @Test
    public void newCopyReplacesAnUnreadableRemoteClipboard() throws Exception {
        Player player = join("Tester");
        storage.put(player, FakeClipboards.UNREADABLE);
        start();
        scan(2);

        clipboards.copy(player, "fresh");
        scan(1);

        assertEquals("fresh", storage.content(player));
    }

    @Test
    public void clipboardOlderThanAnUnreadableRemoteNeverOverwritesIt() throws Exception {
        Player player = join("Tester");
        clipboards.copy(player, "left over from an earlier visit");
        storage.put(player, FakeClipboards.UNREADABLE);
        start();

        scan(3);

        assertEquals(FakeClipboards.UNREADABLE, storage.content(player));
    }

    @Test
    public void readableReplacementOfAnUnreadableRemoteIsDownloaded() throws Exception {
        Player player = join("Tester");
        storage.put(player, FakeClipboards.UNREADABLE);
        start();
        scan(2);

        storage.put(player, "readable");
        scan(1);

        assertEquals("readable", clipboards.heldContent(player));
    }

    @Test
    public void oversizedClipboardIsReportedOnceAndNotSerializedOnEveryScan() throws Exception {
        Player player = join("Tester");
        clipboards.copyOversized(player);
        start();

        scan(5);

        assertEquals(1, clipboards.serializations.get());
        assertEquals(server.warnings.toString(), 1, server.warnings.size());
    }

    @Test
    public void newerCopyFromAnotherServerIsDownloaded() throws Exception {
        Player player = join("Tester");
        clipboards.copy(player, "old");
        start();
        scan(1);
        assertEquals("old", storage.content(player));

        storage.put(player, "from another server");
        scan(1);

        assertEquals("from another server", clipboards.heldContent(player));
    }

    @Test
    public void deniedPlayerIsNeitherInspectedNorUploaded() throws Exception {
        Player player = join("Tester");
        when(player.hasPermission(Constants.SYNC_PERMISSION)).thenReturn(false);
        clipboards.copy(player, "private");
        start();

        scan(2);

        assertTrue(storage.inspected.isEmpty());
        assertNull(storage.content(player));
    }

    @Test
    public void failedUploadIsNotRepeatedOnEveryScan() throws Exception {
        Player player = join("Tester");
        clipboards.copy(player, "content");
        storage.uploadFailure = new IOException("disk full");
        start();

        scan(5);
        assertEquals(1, storage.uploads.get());

        storage.uploadFailure = null;
        clipboards.copy(player, "another copy");
        scan(1);
        assertEquals("another copy", storage.content(player));
    }

    private Player join(String name) {
        Player player = server.addPlayer(name);
        engine.onPlayerJoin(player);
        return player;
    }

    private void start() throws InterruptedException {
        engine.start();
        server.settle();
        assertTrue(storage.initialized);
    }

    private void scan(int times) throws InterruptedException {
        for (int i = 0; i < times; i++) {
            server.runTimers();
        }
    }

    private static final class FakeStorage implements ClipboardStorage {
        private final Map<String, byte[]> payloads = new ConcurrentHashMap<>();
        private final Map<String, StoredClipboard> metadata = new ConcurrentHashMap<>();
        private final Set<String> inspected = ConcurrentHashMap.newKeySet();
        private final AtomicInteger downloads = new AtomicInteger();
        private final AtomicInteger uploads = new AtomicInteger();
        private volatile IOException uploadFailure;
        private volatile boolean initialized;
        private volatile long latencyMs;

        private void put(Player player, String content) {
            byte[] data = FakeClipboards.bytes(content);
            store(player.getUniqueId().toString(), data, HashUtil.sha256Hex(data), 1L);
        }

        private String content(Player player) {
            byte[] data = payloads.get(player.getUniqueId().toString());
            return data == null ? null : new String(data, java.nio.charset.StandardCharsets.UTF_8);
        }

        @Override
        public boolean initialize() {
            initialized = true;
            return true;
        }

        @Override
        public StoredClipboard inspect(String playerId) throws Exception {
            Thread.sleep(latencyMs);
            inspected.add(playerId);
            return metadata.getOrDefault(playerId, StoredClipboard.missing());
        }

        @Override
        public void upload(String playerId, byte[] data, String hash, long updatedAt) throws IOException {
            uploads.incrementAndGet();
            if (uploadFailure != null) {
                throw uploadFailure;
            }
            store(playerId, data, hash, updatedAt);
        }

        private void store(String playerId, byte[] data, String hash, long updatedAt) {
            payloads.put(playerId, data);
            metadata.put(playerId, new StoredClipboard(true, hash, data.length, updatedAt));
        }

        @Override
        public byte[] download(String playerId, StoredClipboard expected) throws IOException {
            downloads.incrementAndGet();
            return payloads.get(playerId);
        }

        @Override
        public String description() {
            return "Fake";
        }
    }
}
