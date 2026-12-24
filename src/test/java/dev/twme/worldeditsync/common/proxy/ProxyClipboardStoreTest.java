package dev.twme.worldeditsync.common.proxy;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.UUID;

import org.junit.Test;

import dev.twme.worldeditsync.common.model.ClipboardPayload;
import dev.twme.worldeditsync.common.protocol.TransferSession;

public class ProxyClipboardStoreTest {

    private final UUID first = UUID.randomUUID();
    private final UUID second = UUID.randomUUID();

    @Test
    public void evictsOldestClipboardInsteadOfExceedingMemoryBudget() {
        ProxyClipboardStore store = new ProxyClipboardStore(5L);
        store(store, first, 3);
        store.getClipboard(first).touch();

        store(store, second, 3);

        assertNull(store.getClipboard(first));
        assertNotNull(store.getClipboard(second));
        assertEquals(3L, store.getUsedMemoryBytes());
    }

    @Test
    public void keepsClipboardsWhenEvictingThemCouldNotMakeEnoughRoom() {
        ProxyClipboardStore store = new ProxyClipboardStore(5L);
        store(store, first, 1);
        assertTrue(store.addUploadSession("large", second, session("large", 4)));

        assertFalse(store.addUploadSession("extra", UUID.randomUUID(), session("extra", 2)));

        assertNotNull(store.getClipboard(first));
    }

    @Test
    public void reservesDeclaredUploadBytesBeforeAllocatingChunks() {
        ProxyClipboardStore store = new ProxyClipboardStore(4L);

        assertTrue(store.addUploadSession("full", first, session("full", 4)));
        assertEquals(4L, store.getReservedUploadBytes());
        assertFalse(store.addUploadSession("extra", second, session("extra", 1)));
        assertEquals(4L, store.getUsedMemoryBytes());
    }

    @Test
    public void completionMovesReservationWithoutDuplicatingAccounting() {
        ProxyClipboardStore store = new ProxyClipboardStore(4L);

        store(store, first, 4);

        assertEquals(0L, store.getReservedUploadBytes());
        assertEquals(4L, store.getStoredBytes());
        assertEquals(4L, store.getUsedMemoryBytes());
    }

    @Test
    public void cleanupReleasesExpiredCompletedSessions() {
        ProxyClipboardStore store = new ProxyClipboardStore(4L);
        TransferSession session = session("upload", 4);
        assertTrue(store.addUploadSession("upload", first, session));
        session.addChunk(0, new byte[4]);

        store.cleanupExpiredSessions(0L);

        assertFalse(store.hasActiveUpload(first));
        assertEquals(0L, store.getUsedMemoryBytes());
        assertThrows(IllegalStateException.class, session::assemble);
    }

    @Test
    public void keepsOnlyOneUploadPerPlayerAndRejectsTheStaleOne() {
        ProxyClipboardStore store = new ProxyClipboardStore();
        TransferSession stale = session("stale", 1);
        TransferSession current = session("current", 1);

        assertTrue(store.addUploadSession("stale", first, stale));
        assertTrue(store.addUploadSession("current", first, current));
        assertNull(store.getUploadSession("stale"));
        assertSame(current, store.getUploadSession("current"));
        assertFalse(store.addUploadSession("current", first, session("duplicate", 1)));

        assertFalse(store.completeUploadSession("stale", first, stale));
        assertNull(store.getClipboard(first));
        current.addChunk(0, new byte[] {2});
        assertTrue(store.completeUploadSession("current", first, current));
        assertArrayEquals(new byte[] {2}, store.getClipboard(first).getData());
        assertFalse(store.hasActiveUpload(first));
    }

    @Test
    public void settlingCommitsCompleteUploadsAndDiscardsTheRest() {
        ProxyClipboardStore store = new ProxyClipboardStore();
        assertFalse(store.settleUploadForOwner(first));

        assertTrue(store.addUploadSession("incomplete", first, session("incomplete", 1)));
        assertTrue(store.settleUploadForOwner(first));
        assertFalse(store.hasActiveUpload(first));
        assertNull(store.getClipboard(first));

        TransferSession complete = session("complete", 1);
        complete.addChunk(0, new byte[] {1});
        assertTrue(store.addUploadSession("complete", first, complete));
        assertFalse(store.settleUploadForOwner(first));
        assertArrayEquals(new byte[] {1}, store.getClipboard(first).getData());
    }

    @Test
    public void ownerCannotRemoveAnotherPlayersUpload() {
        ProxyClipboardStore store = new ProxyClipboardStore();
        TransferSession session = session("owned", 1);
        assertTrue(store.addUploadSession("owned", first, session));

        assertFalse(store.removeUploadSession("owned", second));

        assertSame(session, store.getUploadSession("owned"));
    }

    @Test
    public void onlyClipboardsOfOfflinePlayersExpire() {
        long twoHoursAgo = System.currentTimeMillis() - 7_200_000L;
        ClipboardPayload payload = new ClipboardPayload(new byte[1], "hash", twoHoursAgo);
        assertTrue(payload.isExpired(60L));
        payload.touch();
        assertFalse(payload.isExpired(60L));

        ProxyClipboardStore store = new ProxyClipboardStore(1024L, () -> twoHoursAgo);
        store(store, first, 1);
        store(store, second, 1);

        store.cleanupExpiredClipboards(60L, first::equals);

        assertNotNull(store.getClipboard(first));
        assertFalse("the period restarts while online", store.getClipboard(first).isExpired(60L));
        assertNull(store.getClipboard(second));
    }

    private static void store(ProxyClipboardStore store, UUID playerId, int bytes) {
        TransferSession session = session("store-" + playerId, bytes);
        assertTrue(store.addUploadSession(session.getSessionId(), playerId, session));
        session.addChunk(0, new byte[bytes]);
        assertTrue(store.completeUploadSession(session.getSessionId(), playerId, session));
    }

    private static TransferSession session(String id, int bytes) {
        return new TransferSession(id, 1, bytes, bytes, "hash");
    }
}
