package dev.twme.worldeditsync.paper.sync;

import java.util.UUID;
import java.util.concurrent.atomic.AtomicLong;

import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import com.sk89q.worldedit.extent.clipboard.Clipboard;

import dev.twme.worldeditsync.common.config.TransferConfig;
import dev.twme.worldeditsync.common.protocol.ProtocolValidation;
import dev.twme.worldeditsync.common.storage.ClipboardStorage;
import dev.twme.worldeditsync.common.storage.StoredClipboard;
import dev.twme.worldeditsync.paper.clipboard.ClipboardSerializer;
import dev.twme.worldeditsync.paper.clipboard.ClipboardSerializer.DecodedClipboard;
import dev.twme.worldeditsync.paper.clipboard.UnreadableClipboardException;
import dev.twme.worldeditsync.paper.ui.ActionBarProgress;
import dev.twme.worldeditsync.paper.ui.ActionBarProgress.Operation;
import dev.twme.worldeditsync.paper.ui.ActionBarProgress.ProgressHandle;
import dev.twme.worldeditsync.paper.util.SchedulerUtil;

/** Synchronizes clipboards through shared storage without network I/O on server threads. */
public final class StorageSyncEngine extends SyncEngine {

    private static final long INITIALIZATION_RETRY_MS = 30_000L;
    private static final long ERROR_LOG_INTERVAL_MS = 10_000L;

    private final ClipboardStorage storage;
    private final int checkIntervalTicks;
    private final AtomicLong lastErrorLog = new AtomicLong();
    private final Object lifecycleLock = new Object();
    private boolean ready;
    private Object initializationTask;

    public StorageSyncEngine(JavaPlugin plugin, ClipboardSerializer serializer,
                             ClipboardStorage storage, TransferConfig config,
                             int checkIntervalTicks, ActionBarProgress actionBar) {
        super(plugin, serializer, config, actionBar);
        this.storage = storage;
        this.checkIntervalTicks = Math.max(1, checkIntervalTicks);
        storage.setUpdateListener(this::onStorageUpdate);
    }

    // ── Lifecycle ──

    @Override
    public boolean start() {
        if (!super.start()) {
            return false;
        }
        logger.info(storage.description() + " sync engine is initializing asynchronously.");
        synchronized (lifecycleLock) {
            initializationTask = SchedulerUtil.runAsync(plugin, this::initialize);
        }
        return true;
    }

    private void initialize() {
        boolean initialized = false;
        try {
            initialized = storage.initialize();
        } catch (Exception e) {
            logFailure(storage.description() + " initialization failed", e);
        }
        synchronized (lifecycleLock) {
            if (isRunning()) {
                if (initialized) {
                    ready = true;
                    startScanning(checkIntervalTicks);
                    logger.info(storage.description() + " sync engine started (check interval: "
                            + checkIntervalTicks + " ticks)");
                } else {
                    initializationTask = SchedulerUtil.runDelayedAsync(
                            plugin, this::initialize, INITIALIZATION_RETRY_MS);
                    logger.warning(storage.description() + " initialization will retry in 30 seconds.");
                }
                return;
            }
        }
        if (initialized) {
            closeStorage();
        }
    }

    @Override
    public void shutdown() {
        synchronized (lifecycleLock) {
            super.shutdown();
            SchedulerUtil.cancelTask(initializationTask);
            initializationTask = null;
            ready = false;
        }
        closeStorage();
        logger.info(storage.description() + " sync engine shut down.");
    }

    private void closeStorage() {
        try {
            storage.close();
        } catch (Exception e) {
            logger.warning("Failed to close " + storage.description() + " storage: " + e.getMessage());
        }
    }

    private void onStorageUpdate(String playerId) {
        synchronized (lifecycleLock) {
            if (!ready) {
                return;
            }
        }
        UUID id = UUID.fromString(playerId);
        SchedulerUtil.runOnGlobalThread(plugin, () -> {
            Player player = plugin.getServer().getPlayer(id);
            if (player != null) {
                requestCheck(player, true);
            }
        });
    }

    // ── Synchronization ──

    @Override
    PlayerSync createPlayer(Player player) {
        return new PlayerSync(player, SyncState.IDLE);
    }

    @Override
    boolean needsCheck(PlayerSync sync, Clipboard clipboard) {
        return sync.isRemoteCheckDue() || super.needsCheck(sync, clipboard);
    }

    @Override
    boolean mayUpload(PlayerSync sync, Clipboard clipboard) throws Exception {
        StoredClipboard remote = storage.inspect(sync.playerId().toString());
        sync.markRemoteChecked();
        if (remote.exists() && !ProtocolValidation.isSha256(remote.hash())) {
            throw new SecurityException(storage.description() + " clipboard hash metadata is invalid");
        }

        boolean known = remote.exists() && remote.hash().equalsIgnoreCase(sync.remoteHash());
        if (remote.exists() && !known && !sync.isIgnoredRemote(remote)) {
            if (!sync.isBackingOff(remote)) {
                download(sync, clipboard, remote);
            }
            return false;
        }
        if (clipboard == null || sync.isUploadSuspended(clipboard)) {
            return false;
        }
        if (!known) {
            // Nothing readable is stored, so upload even what was uploaded before.
            sync.forgetLocalHash();
        }
        return !sync.isUnchanged(clipboard);
    }

    @Override
    void upload(PlayerSync sync, Clipboard clipboard, byte[] data, String hash) {
        ProgressHandle progress = actionBar.begin(sync.player(), Operation.UPLOAD);
        if (!workers.submitFirst(() -> store(sync, clipboard, data, hash, progress))) {
            progress.fail();
            sync.transition(SyncState.UPLOADING, SyncState.IDLE);
        }
    }

    private void store(PlayerSync sync, Clipboard clipboard, byte[] data, String hash,
                       ProgressHandle progress) {
        try {
            // Still worth storing if the player has just left: the next server will pick it up.
            if (!isRunning()) {
                progress.cancel();
                return;
            }
            storage.upload(sync.playerId().toString(), data, hash, System.currentTimeMillis());
            sync.markUploaded(hash);
            progress.complete();
            logger.fine("Uploaded clipboard to " + storage.description() + " for " + sync.name());
        } catch (Exception e) {
            progress.fail();
            sync.recordFailure(clipboard);
            logFailure(storage.description() + " upload failed for " + sync.name(), e);
        } finally {
            sync.transition(SyncState.UPLOADING, SyncState.IDLE);
        }
    }

    private void download(PlayerSync sync, Clipboard held, StoredClipboard remote) throws Exception {
        if (!sync.transition(SyncState.CHECKING, SyncState.DOWNLOADING)) {
            return;
        }
        ProgressHandle progress = actionBar.begin(sync.player(), Operation.DOWNLOAD);
        boolean applying = false;
        try {
            byte[] data = storage.download(sync.playerId().toString(), remote);
            DecodedClipboard decoded = serializer.decode(data, remote.hash(),
                    config.getMaxClipboardSize(), config.getMaxClipboardBlocks());
            applying = runOnPlayerThread(sync, () -> apply(sync, held, decoded, remote, progress));
            if (!applying) {
                progress.cancel();
            }
        } catch (UnreadableClipboardException | SecurityException e) {
            // Wrong token, unsupported schematic, or limits that differ between servers.
            progress.fail();
            sync.ignoreRemote(remote, held);
            warnUnreadable(sync, e);
        } catch (Exception e) {
            progress.fail();
            sync.recordFailure(remote);
            throw e;
        } finally {
            if (!applying) {
                sync.transition(SyncState.DOWNLOADING, SyncState.IDLE);
            }
        }
    }

    private void apply(PlayerSync sync, Clipboard held, DecodedClipboard decoded,
                       StoredClipboard remote, ProgressHandle progress) {
        try {
            if (!isActive(sync) || serializer.getPlayerClipboard(sync.player()) != held) {
                progress.cancel();
                return;
            }
            serializer.setPlayerClipboard(sync.player(), decoded.clipboard());
            sync.markDownloaded(decoded.clipboard(), remote.hash(), decoded.localHash());
            progress.complete();
            logger.info("Clipboard synced from " + storage.description() + " for " + sync.name());
        } catch (RuntimeException e) {
            progress.fail();
            sync.recordFailure(remote);
            logger.severe("Failed to apply " + storage.description() + " clipboard for "
                    + sync.name() + ": " + e.getMessage());
        } finally {
            sync.transition(SyncState.DOWNLOADING, SyncState.IDLE);
        }
    }

    @Override
    void onCheckFailed(PlayerSync sync, Exception exception) {
        logFailure(storage.description() + " sync failed for " + sync.name(), exception);
    }

    /** Backend outages affect every player at once, so their log lines are throttled together. */
    private void logFailure(String context, Exception exception) {
        long now = System.currentTimeMillis();
        long previous = lastErrorLog.get();
        if (now - previous >= ERROR_LOG_INTERVAL_MS && lastErrorLog.compareAndSet(previous, now)) {
            logger.warning(context + ": " + exception.getMessage());
        }
    }
}
