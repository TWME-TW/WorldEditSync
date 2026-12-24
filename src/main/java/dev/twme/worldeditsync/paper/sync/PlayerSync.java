package dev.twme.worldeditsync.paper.sync;

import java.util.UUID;
import java.util.function.LongSupplier;

import org.bukkit.entity.Player;

import dev.twme.worldeditsync.common.Constants;

/**
 * Everything known about one player during one connection.
 *
 * <p>Rejoining creates a new instance, so asynchronous work that outlives a connection only ever
 * touches the closed instance and cannot affect the new one.</p>
 */
final class PlayerSync {

    private final Player player;
    private final UUID playerId;
    private final String name;
    private final LongSupplier clock;
    private final long joinedAt;

    private SyncState state;
    private boolean closed;
    private Transfer transfer;

    private String localHash;
    private String remoteHash;
    private Object scannedClipboard;
    private String scannedHash;
    private long scannedAt;
    private long remoteCheckedAt;

    private Failure failure;
    private Object ignoredRemote;
    private Object clipboardOlderThanIgnoredRemote;

    PlayerSync(Player player, SyncState initialState) {
        this(player, initialState, System::currentTimeMillis);
    }

    PlayerSync(Player player, SyncState initialState, LongSupplier clock) {
        this.player = player;
        this.playerId = player.getUniqueId();
        this.name = player.getName();
        this.state = initialState;
        this.clock = clock;
        this.joinedAt = clock.getAsLong();
    }

    Player player() {
        return player;
    }

    UUID playerId() {
        return playerId;
    }

    String name() {
        return name;
    }

    // ── State ──

    synchronized SyncState state() {
        return state;
    }

    synchronized boolean transition(SyncState expected, SyncState next) {
        if (state != expected) {
            return false;
        }
        state = next;
        return true;
    }

    synchronized boolean isClosed() {
        return closed;
    }

    /** Ends this connection and releases whatever its transfer still holds. */
    void close() {
        Transfer abandoned;
        synchronized (this) {
            closed = true;
            abandoned = transfer;
            transfer = null;
        }
        if (abandoned != null) {
            abandoned.cancel();
        }
    }

    // ── Proxy transfers ──

    /** @return false if this connection has ended or another transfer is active */
    synchronized boolean startTransfer(Transfer next) {
        if (closed || transfer != null) {
            return false;
        }
        transfer = next;
        return true;
    }

    /** Replaces the active transfer, or ends it when {@code next} is null. */
    synchronized boolean replaceTransfer(Transfer expected, Transfer next, SyncState nextState) {
        if (transfer != expected) {
            return false;
        }
        transfer = next;
        state = nextState;
        return true;
    }

    boolean endTransfer(Transfer expected, SyncState nextState) {
        return replaceTransfer(expected, null, nextState);
    }

    synchronized Transfer transfer() {
        return transfer;
    }

    /** Returns the active transfer only if both its kind and its ID match. */
    synchronized <T extends Transfer> T transfer(Class<T> kind, String id) {
        return kind.isInstance(transfer) && transfer.id().equals(id) ? kind.cast(transfer) : null;
    }

    synchronized boolean isActiveTransfer(Transfer candidate) {
        return transfer == candidate;
    }

    // ── Known clipboards ──

    synchronized String localHash() {
        return localHash;
    }

    synchronized String remoteHash() {
        return remoteHash;
    }

    /** Remembers the serialized form of a clipboard, whether or not it is uploaded afterwards. */
    synchronized void markScanned(Object clipboard, String hash) {
        scannedClipboard = clipboard;
        scannedHash = hash;
        scannedAt = clock.getAsLong();
    }

    synchronized void forgetScan() {
        scannedClipboard = null;
        scannedHash = null;
    }

    /** Makes the next check upload the clipboard even if this server has uploaded it before. */
    synchronized void forgetLocalHash() {
        localHash = null;
    }

    synchronized void markUploaded(String hash) {
        localHash = hash;
        remoteHash = hash;
        clearProblems();
    }

    /**
     * Records both the remote source and this server's locally representable form. These hashes
     * can differ when WorldEdit loads a clipboard from a newer game version.
     */
    synchronized void markDownloaded(Object clipboard, String remote, String local) {
        remoteHash = remote;
        localHash = local;
        markScanned(clipboard, local);
        clearProblems();
    }

    /** Returns true if this clipboard was confirmed recently enough to skip serializing it. */
    synchronized boolean isUnchanged(Object clipboard) {
        long age = clock.getAsLong() - scannedAt;
        return clipboard != null && clipboard == scannedClipboard && scannedHash.equals(localHash)
                && age >= 0L && age < Constants.UNCHANGED_CLIPBOARD_RECHECK_MS;
    }

    // ── Shared storage polling ──

    synchronized void markRemoteChecked() {
        remoteCheckedAt = clock.getAsLong();
    }

    /**
     * A previous server may still be finishing its upload shortly after a player joins. Later only
     * the player's own copies change the remote clipboard, so it is checked less often.
     */
    synchronized boolean isRemoteCheckDue() {
        long now = clock.getAsLong();
        return now - joinedAt < Constants.REMOTE_SETTLE_MS
                || now - remoteCheckedAt >= Constants.SETTLED_REMOTE_CHECK_MS;
    }

    // ── Failure handling ──

    /**
     * Suspends work on something that just failed. The pause doubles with every failure.
     *
     * @param subject the clipboard or remote version that failed
     */
    synchronized Failure recordFailure(Object subject) {
        int attempts = failure != null && failure.subject.equals(subject) ? failure.attempts + 1 : 1;
        long delayMs = Math.min(Constants.RETRY_BACKOFF_MAX_MS,
                Constants.RETRY_BACKOFF_MIN_MS << Math.min(attempts - 1, 10));
        failure = new Failure(subject, attempts, delayMs, clock.getAsLong() + delayMs);
        return failure;
    }

    synchronized boolean isBackingOff(Object subject) {
        return failure != null && failure.subject.equals(subject)
                && clock.getAsLong() < failure.retryAt;
    }

    /**
     * Stops downloading a remote version this server cannot read. The clipboard the player holds
     * now is older than that version and must not replace it; only a new copy may.
     */
    synchronized void ignoreRemote(Object remoteVersion, Object heldClipboard) {
        ignoredRemote = remoteVersion;
        clipboardOlderThanIgnoredRemote = heldClipboard;
    }

    synchronized boolean isIgnoredRemote(Object remoteVersion) {
        return remoteVersion.equals(ignoredRemote);
    }

    /** Returns true while this clipboard must not, or probably cannot, be uploaded. */
    synchronized boolean isUploadSuspended(Object clipboard) {
        return clipboard != null
                && (clipboard == clipboardOlderThanIgnoredRemote || isBackingOff(clipboard));
    }

    private void clearProblems() {
        failure = null;
        ignoredRemote = null;
        clipboardOlderThanIgnoredRemote = null;
    }

    record Failure(Object subject, int attempts, long delayMs, long retryAt) {
        /** Repeated failures are not worth another log line. */
        boolean isFirst() {
            return attempts == 1;
        }
    }

    /** A multi-step exchange with the proxy. At most one is active per player. */
    interface Transfer {

        String id();

        /** Releases resources because the player left. */
        default void cancel() {
        }
    }
}
