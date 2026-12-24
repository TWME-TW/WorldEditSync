package dev.twme.worldeditsync.paper.sync;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;
import static org.mockito.Mockito.mock;

import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import org.bukkit.entity.Player;
import org.junit.Test;

import dev.twme.worldeditsync.common.Constants;
import dev.twme.worldeditsync.paper.sync.PlayerSync.Transfer;

public class PlayerSyncTest {

    private static final String REMOTE = "a".repeat(64);
    private static final String LOCAL = "b".repeat(64);

    private final AtomicLong clock = new AtomicLong(10_000L);
    private final PlayerSync sync = new PlayerSync(mock(Player.class), SyncState.IDLE, clock::get);
    private final Object clipboard = new Object();

    @Test
    public void uploadedClipboardIsSkippedUntilThePeriodicRecheck() {
        sync.markScanned(clipboard, LOCAL);
        assertFalse("not uploaded yet", sync.isUnchanged(clipboard));

        sync.markUploaded(LOCAL);
        assertTrue(sync.isUnchanged(clipboard));
        assertFalse(sync.isUnchanged(new Object()));

        clock.addAndGet(Constants.UNCHANGED_CLIPBOARD_RECHECK_MS);
        assertFalse(sync.isUnchanged(clipboard));
    }

    @Test
    public void downloadedClipboardKeepsRemoteAndLocalHashesSeparate() {
        sync.markDownloaded(clipboard, REMOTE, LOCAL);

        assertEquals(REMOTE, sync.remoteHash());
        assertEquals(LOCAL, sync.localHash());
        assertTrue(sync.isUnchanged(clipboard));
    }

    @Test
    public void failuresBackOffExponentiallyPerSubject() {
        assertTrue(sync.recordFailure(clipboard).isFirst());
        assertTrue(sync.isBackingOff(clipboard));
        assertTrue(sync.isUploadSuspended(clipboard));
        assertFalse(sync.isUploadSuspended(new Object()));

        clock.addAndGet(Constants.RETRY_BACKOFF_MIN_MS);
        assertFalse(sync.isBackingOff(clipboard));

        PlayerSync.Failure second = sync.recordFailure(clipboard);
        assertFalse(second.isFirst());
        assertEquals(2L * Constants.RETRY_BACKOFF_MIN_MS, second.delayMs());
        for (int i = 0; i < 100; i++) {
            assertTrue(sync.recordFailure(clipboard).delayMs() <= Constants.RETRY_BACKOFF_MAX_MS);
        }
        assertTrue(sync.recordFailure(new Object()).isFirst());
    }

    @Test
    public void unreadableRemoteProtectsItselfFromOlderClipboardsOnly() {
        sync.ignoreRemote("version", clipboard);

        assertTrue(sync.isIgnoredRemote("version"));
        assertFalse(sync.isIgnoredRemote("newer version"));
        assertTrue(sync.isUploadSuspended(clipboard));
        assertFalse(sync.isUploadSuspended(new Object()));

        sync.markUploaded(LOCAL);
        assertFalse(sync.isIgnoredRemote("version"));
        assertFalse(sync.isUploadSuspended(clipboard));
    }

    @Test
    public void remoteIsCheckedLessOftenOnceThePlayerHasSettled() {
        sync.markRemoteChecked();
        assertTrue(sync.isRemoteCheckDue());

        clock.addAndGet(Constants.REMOTE_SETTLE_MS);
        sync.markRemoteChecked();
        assertFalse(sync.isRemoteCheckDue());

        clock.addAndGet(Constants.SETTLED_REMOTE_CHECK_MS);
        assertTrue(sync.isRemoteCheckDue());
    }

    @Test
    public void onlyTheCurrentTransferCanBeReplaced() {
        Transfer first = () -> "first";
        Transfer second = () -> "second";
        assertTrue(sync.startTransfer(first));
        assertFalse(sync.startTransfer(second));
        assertFalse(sync.endTransfer(second, SyncState.IDLE));

        assertTrue(sync.replaceTransfer(first, second, SyncState.DOWNLOADING));
        assertFalse(sync.endTransfer(first, SyncState.IDLE));
        assertSame(second, sync.transfer(Transfer.class, "second"));
        assertNull(sync.transfer(Transfer.class, "first"));

        assertTrue(sync.endTransfer(second, SyncState.IDLE));
        assertEquals(SyncState.IDLE, sync.state());
    }

    @Test
    public void closingReleasesTheTransferOnceAndRejectsNewOnes() {
        AtomicInteger cancellations = new AtomicInteger();
        Transfer transfer = new Transfer() {
            @Override
            public String id() {
                return "transfer";
            }

            @Override
            public void cancel() {
                cancellations.incrementAndGet();
            }
        };
        assertTrue(sync.startTransfer(transfer));

        sync.close();
        sync.close();

        assertEquals(1, cancellations.get());
        assertFalse(sync.endTransfer(transfer, SyncState.IDLE));
        assertFalse(sync.startTransfer(transfer));
    }
}
