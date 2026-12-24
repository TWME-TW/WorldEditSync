package dev.twme.worldeditsync.paper.clipboard;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

import dev.twme.worldeditsync.common.model.SyncState;
import dev.twme.worldeditsync.common.Constants;
import dev.twme.worldeditsync.common.protocol.TransferSession;
import dev.twme.worldeditsync.common.protocol.TransferMemoryBudget;

/**
 * Manages per-player sync state, clipboard hash caches, and active transfer sessions.
 * All state transitions use AtomicReference.compareAndSet to avoid race conditions.
 */
public class ClipboardManager {

    private final ConcurrentHashMap<UUID, AtomicReference<SyncState>> playerStates = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Object> playerTokens = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, String> localHashes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, String> remoteHashes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, SerializedClipboard> serializedClipboards = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, Failure> failures = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, IgnoredRemote> ignoredRemotes = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, RemoteCheck> remoteChecks = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<UUID, String> activeSessionIds = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TransferSession> downloadSessions = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, TransferSession> processingDownloadSessions = new ConcurrentHashMap<>();
    private volatile TransferMemoryBudget transferMemoryBudget;
    private final LongSupplier clock;

    public ClipboardManager() {
        this(System::currentTimeMillis);
    }

    ClipboardManager(LongSupplier clock) {
        this.clock = clock;
    }

    public void setTransferMemoryBudget(TransferMemoryBudget transferMemoryBudget) {
        this.transferMemoryBudget = transferMemoryBudget;
    }

    public boolean tryReserveTransferMemory(long bytes) {
        TransferMemoryBudget budget = transferMemoryBudget;
        return budget == null || budget.tryReserve(bytes);
    }

    public void releaseTransferMemory(long bytes) {
        TransferMemoryBudget budget = transferMemoryBudget;
        if (budget != null) {
            budget.release(bytes);
        }
    }

    // ── State management ──

    public SyncState getState(UUID playerId) {
        AtomicReference<SyncState> ref = playerStates.get(playerId);
        return ref != null ? ref.get() : null;
    }

    /**
     * Initialises a player with PENDING_SYNC state (proxy mode).
     * The watcher will not upload until SYNC_HASH or SYNC_NO_DATA is received.
     */
    public void initPlayer(UUID playerId) {
        initPlayer(playerId, SyncState.PENDING_SYNC);
    }

    /**
     * Initialises a player with an explicit initial state.
     * S3 mode passes IDLE directly because it manages its own join-time check.
     */
    public void initPlayer(UUID playerId, SyncState initialState) {
        playerTokens.put(playerId, new Object());
        playerStates.put(playerId, new AtomicReference<>(initialState));
        serializedClipboards.remove(playerId);
        clearProblems(playerId);
        long now = clock.getAsLong();
        remoteChecks.put(playerId, new RemoteCheck(now, now));
    }

    /**
     * Atomically transition state. Returns true if successful.
     */
    public boolean compareAndSetState(UUID playerId, SyncState expected, SyncState newState) {
        AtomicReference<SyncState> ref = playerStates.get(playerId);
        if (ref == null) return false;
        return ref.compareAndSet(expected, newState);
    }

    /**
     * Force set state (for error recovery / cleanup).
     */
    public void forceSetState(UUID playerId, SyncState state) {
        AtomicReference<SyncState> ref = playerStates.get(playerId);
        if (ref != null) {
            ref.set(state);
        }
    }

    public boolean isTracked(UUID playerId) {
        return playerStates.containsKey(playerId);
    }

    /** Identifies one connection lifetime so old async work cannot affect a rejoin. */
    public Object getPlayerToken(UUID playerId) {
        return playerTokens.get(playerId);
    }

    public boolean isCurrentPlayerToken(UUID playerId, Object token) {
        return token != null && playerTokens.get(playerId) == token;
    }

    // ── Hash cache ──

    public String getLocalHash(UUID playerId) {
        return localHashes.get(playerId);
    }

    public void setLocalHash(UUID playerId, String hash) {
        localHashes.put(playerId, hash);
    }

    public String getRemoteHash(UUID playerId) {
        return remoteHashes.get(playerId);
    }

    public void setRemoteHash(UUID playerId, String hash) {
        remoteHashes.put(playerId, hash);
    }

    /** Records content that was accepted by the remote sync backend. */
    public void markUploadedClipboard(UUID playerId, String hash) {
        setLocalHash(playerId, hash);
        setRemoteHash(playerId, hash);
        clearProblems(playerId);
    }

    /**
     * Records both the remote source and this server's locally representable form.
     * These hashes can differ when WorldEdit loads a clipboard from a newer game version.
     */
    public void markDownloadedClipboard(UUID playerId, Object clipboard,
                                        String remoteHash, String localHash) {
        setRemoteHash(playerId, remoteHash);
        setLocalHash(playerId, localHash);
        markSerializedClipboard(playerId, clipboard, localHash);
        clearProblems(playerId);
    }

    public void forgetClipboard(UUID playerId) {
        localHashes.remove(playerId);
        remoteHashes.remove(playerId);
        serializedClipboards.remove(playerId);
    }

    // ── Failure handling ──

    /**
     * Suspends work on something that just failed. The pause doubles with every failure.
     *
     * @param subject the clipboard or remote version that failed
     * @return the recorded failure, whose first occurrence should be reported to the user
     */
    public Failure recordFailure(UUID playerId, Object subject) {
        return failures.compute(playerId, (ignored, previous) -> {
            int attempts = previous != null && previous.subject.equals(subject)
                    ? previous.attempts + 1 : 1;
            long delay = Math.min(Constants.RETRY_BACKOFF_MAX_MS,
                    Constants.RETRY_BACKOFF_MIN_MS << Math.min(attempts - 1, 10));
            return new Failure(subject, attempts, delay, clock.getAsLong() + delay);
        });
    }

    /** Records that the clipboard which was serialized last could not be uploaded. */
    public Failure recordUploadFailure(UUID playerId, String hash) {
        SerializedClipboard serialized = serializedClipboards.get(playerId);
        forgetClipboard(playerId);
        return recordFailure(playerId, serialized == null ? hash : serialized.clipboard);
    }

    public boolean isBackingOff(UUID playerId, Object subject) {
        Failure failure = failures.get(playerId);
        return failure != null && failure.subject.equals(subject)
                && clock.getAsLong() < failure.retryAt;
    }

    /**
     * Stops downloading a remote version this server cannot read. The clipboard the player holds
     * now is older than that version and must not replace it; only a new copy may.
     */
    public void ignoreRemote(UUID playerId, Object remoteVersion, Object heldClipboard) {
        ignoredRemotes.put(playerId, new IgnoredRemote(remoteVersion, heldClipboard));
    }

    public boolean isIgnoredRemote(UUID playerId, Object remoteVersion) {
        IgnoredRemote ignored = ignoredRemotes.get(playerId);
        return ignored != null && ignored.version.equals(remoteVersion);
    }

    /** Returns true while the player's current clipboard must not or cannot be uploaded. */
    public boolean isUploadSuspended(UUID playerId, Object clipboard) {
        IgnoredRemote ignored = ignoredRemotes.get(playerId);
        return ignored != null && ignored.heldClipboard == clipboard
                || isBackingOff(playerId, clipboard);
    }

    private void clearProblems(UUID playerId) {
        failures.remove(playerId);
        ignoredRemotes.remove(playerId);
    }

    // ── Shared storage polling ──

    public void markRemoteChecked(UUID playerId) {
        long now = clock.getAsLong();
        remoteChecks.computeIfPresent(playerId,
                (ignored, check) -> new RemoteCheck(check.joinedAt, now));
    }

    /** Returns false when neither side can be expected to have changed since the last check. */
    public boolean needsRemoteCheck(UUID playerId, Object clipboard) {
        RemoteCheck check = remoteChecks.get(playerId);
        long now = clock.getAsLong();
        return check == null
                || now - check.joinedAt < Constants.REMOTE_SETTLE_MS
                || now - check.checkedAt >= Constants.SETTLED_REMOTE_CHECK_MS
                || clipboard != null
                && !isSerializedClipboard(playerId, clipboard)
                && !isUploadSuspended(playerId, clipboard);
    }

    /** Returns true when this clipboard instance was confirmed recently enough to skip a scan. */
    public boolean isSerializedClipboard(UUID playerId, Object clipboard) {
        SerializedClipboard serialized = serializedClipboards.get(playerId);
        String localHash = localHashes.get(playerId);
        long now = clock.getAsLong();
        return clipboard != null && serialized != null && serialized.clipboard == clipboard
                && serialized.hash.equals(localHash)
                && now >= serialized.timestamp
                && now - serialized.timestamp < Constants.UNCHANGED_CLIPBOARD_RECHECK_MS;
    }

    public void markSerializedClipboard(UUID playerId, Object clipboard, String hash) {
        if (clipboard != null && hash != null) {
            serializedClipboards.put(playerId,
                    new SerializedClipboard(clipboard, hash, clock.getAsLong()));
        }
    }

    public void clearSerializedClipboard(UUID playerId, Object expectedClipboard) {
        if (expectedClipboard == null) {
            serializedClipboards.remove(playerId);
        } else {
            serializedClipboards.computeIfPresent(playerId,
                    (ignored, serialized) -> serialized.clipboard == expectedClipboard
                            ? null : serialized);
        }
    }

    // ── Session management ──

    public void setActiveSessionId(UUID playerId, String sessionId) {
        activeSessionIds.put(playerId, sessionId);
    }

    public String getActiveSessionId(UUID playerId) {
        return activeSessionIds.get(playerId);
    }

    public void clearActiveSession(UUID playerId) {
        activeSessionIds.remove(playerId);
    }

    public synchronized boolean addDownloadSession(String sessionId, TransferSession session) {
        TransferMemoryBudget budget = transferMemoryBudget;
        if (budget != null && !budget.tryReserve(session.getTotalBytes())) {
            return false;
        }
        TransferSession previous = downloadSessions.putIfAbsent(sessionId, session);
        if (previous != null) {
            releaseReservation(session);
            return false;
        }
        return true;
    }

    public TransferSession getDownloadSession(String sessionId) {
        return downloadSessions.get(sessionId);
    }

    /** Takes ownership out of the session map while async completion is in progress. */
    public synchronized boolean detachDownloadSession(
            String sessionId, TransferSession expectedSession) {
        if (!downloadSessions.remove(sessionId, expectedSession)) {
            return false;
        }
        TransferSession previous = processingDownloadSessions.putIfAbsent(
                sessionId, expectedSession);
        if (previous == null) {
            return true;
        }
        releaseReservation(expectedSession);
        expectedSession.release();
        return false;
    }

    public synchronized void releaseDetachedDownloadSession(TransferSession session) {
        if (processingDownloadSessions.remove(session.getSessionId(), session)) {
            releaseReservation(session);
            session.release();
        }
    }

    public synchronized void removeDownloadSession(String sessionId) {
        TransferSession removed = downloadSessions.remove(sessionId);
        if (removed == null) {
            removed = processingDownloadSessions.remove(sessionId);
        }
        if (removed != null) {
            releaseReservation(removed);
            removed.release();
        }
    }

    // ── Cleanup ──

    public void removePlayer(UUID playerId) {
        playerStates.remove(playerId);
        playerTokens.remove(playerId);
        localHashes.remove(playerId);
        remoteHashes.remove(playerId);
        serializedClipboards.remove(playerId);
        clearProblems(playerId);
        remoteChecks.remove(playerId);
        String sessionId = activeSessionIds.remove(playerId);
        if (sessionId != null) {
            removeDownloadSession(sessionId);
        }
    }

    public synchronized void cleanupExpiredSessions(long timeoutMs) {
        for (var entry : downloadSessions.entrySet()) {
            TransferSession session = entry.getValue();
            if (session.isExpired(timeoutMs)
                    && downloadSessions.remove(entry.getKey(), session)) {
                releaseReservation(session);
                session.release();
            }
        }
    }

    public synchronized void shutdown() {
        playerStates.clear();
        playerTokens.clear();
        localHashes.clear();
        remoteHashes.clear();
        serializedClipboards.clear();
        failures.clear();
        ignoredRemotes.clear();
        remoteChecks.clear();
        activeSessionIds.clear();
        downloadSessions.forEach((sessionId, session) -> {
            if (downloadSessions.remove(sessionId, session)) {
                releaseReservation(session);
                session.release();
            }
        });
        processingDownloadSessions.forEach((sessionId, session) -> {
            if (processingDownloadSessions.remove(sessionId, session)) {
                releaseReservation(session);
                session.release();
            }
        });
    }

    private record SerializedClipboard(Object clipboard, String hash, long timestamp) {
    }

    public record Failure(Object subject, int attempts, long delayMs, long retryAt) {
        public boolean isFirst() {
            return attempts == 1;
        }
    }

    private record IgnoredRemote(Object version, Object heldClipboard) {
    }

    private record RemoteCheck(long joinedAt, long checkedAt) {
    }

    private void releaseReservation(TransferSession session) {
        TransferMemoryBudget budget = transferMemoryBudget;
        if (budget != null) {
            releaseTransferMemory(session.getTotalBytes());
        }
    }
}
