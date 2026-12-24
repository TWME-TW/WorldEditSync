package dev.twme.worldeditsync.paper.sync;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.logging.Logger;

import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;

import com.sk89q.worldedit.extent.clipboard.Clipboard;

import dev.twme.worldeditsync.common.Constants;
import dev.twme.worldeditsync.common.config.TransferConfig;
import dev.twme.worldeditsync.common.util.HashUtil;
import dev.twme.worldeditsync.paper.clipboard.ClipboardSerializer;
import dev.twme.worldeditsync.paper.ui.ActionBarProgress;
import dev.twme.worldeditsync.paper.ui.ActionBarProgress.Operation;
import dev.twme.worldeditsync.paper.util.BoundedWorkers;
import dev.twme.worldeditsync.paper.util.SchedulerUtil;

/**
 * Detects clipboard changes and hands them to a sync mode.
 *
 * <p>A check starts on the player's thread, waits one tick to make sure the clipboard is not being
 * replaced, and continues on a worker, where the clipboard is serialized. The result returns to the
 * player's thread and is only uploaded if the player still holds the same clipboard.</p>
 */
public abstract class SyncEngine {

    /** Bounds how many clipboards are held in serialized form at the same time. */
    private static final int WORKERS = 2;

    protected final JavaPlugin plugin;
    protected final ClipboardSerializer serializer;
    protected final TransferConfig config;
    protected final ActionBarProgress actionBar;
    protected final Logger logger;
    protected final BoundedWorkers workers;

    private final Map<UUID, PlayerSync> players = new ConcurrentHashMap<>();
    private final AtomicBoolean running = new AtomicBoolean();
    private final AtomicBoolean scanPending = new AtomicBoolean();
    private volatile Object scanTask;

    protected SyncEngine(JavaPlugin plugin, ClipboardSerializer serializer,
                         TransferConfig config, ActionBarProgress actionBar) {
        this.plugin = plugin;
        this.serializer = serializer;
        this.config = config;
        this.actionBar = actionBar;
        this.logger = plugin.getLogger();
        this.workers = new BoundedWorkers(plugin, WORKERS);
    }

    // ── Sync mode hooks ──

    abstract PlayerSync createPlayer(Player player);

    /** Called on the player's thread after a player was added. */
    void onTracked(PlayerSync sync) {
    }

    /** Called on the player's thread before a player's state is closed. */
    void onUntracked(PlayerSync sync) {
    }

    /** Cheap test on the player's thread that decides whether a check is worth a worker. */
    boolean needsCheck(PlayerSync sync, Clipboard clipboard) {
        return clipboard != null && !sync.isUnchanged(clipboard) && !sync.isUploadSuspended(clipboard);
    }

    /**
     * Decides on a worker whether the clipboard may be uploaded if it turns out to have changed.
     * Implementations may start a download instead by leaving the {@code CHECKING} state.
     */
    boolean mayUpload(PlayerSync sync, Clipboard clipboard) throws Exception {
        return true;
    }

    /** Called on the player's thread in {@code UPLOADING} state, which the upload has to end. */
    abstract void upload(PlayerSync sync, Clipboard clipboard, byte[] data, String hash);

    // ── Lifecycle ──

    /** @return false if the engine was already running */
    public boolean start() {
        return running.compareAndSet(false, true);
    }

    public void shutdown() {
        running.set(false);
        SchedulerUtil.cancelTask(scanTask);
        scanTask = null;
        workers.clear();
        players.values().forEach(PlayerSync::close);
        players.clear();
    }

    final boolean isRunning() {
        return running.get();
    }

    final void startScanning(int periodTicks) {
        scanTask = SchedulerUtil.runAtFixedRateAsync(
                plugin, this::scan, config.getWatcherInitialDelayTicks(), periodTicks);
    }

    // ── Players ──

    public final void onPlayerJoin(Player player) {
        untrack(player);
        track(player);
    }

    public final void onPlayerQuit(Player player) {
        untrack(player);
    }

    final PlayerSync tracked(Player player) {
        return players.get(player.getUniqueId());
    }

    /** Returns the player's state, or null if the player may not synchronize. Player's thread only. */
    final PlayerSync track(Player player) {
        if (!running.get() || !player.isOnline()) {
            return null;
        }
        PlayerSync existing = tracked(player);
        if (!player.hasPermission(Constants.SYNC_PERMISSION)) {
            untrack(player);
            return null;
        }
        if (existing != null) {
            return existing;
        }
        PlayerSync created = createPlayer(player);
        players.put(player.getUniqueId(), created);
        onTracked(created);
        return created;
    }

    private void untrack(Player player) {
        PlayerSync removed = players.remove(player.getUniqueId());
        if (removed != null) {
            onUntracked(removed);
            removed.close();
            actionBar.removePlayer(removed.playerId());
        }
    }

    final boolean isActive(PlayerSync sync) {
        return running.get() && !sync.isClosed() && sync.player().isOnline();
    }

    // ── Change detection ──

    private void scan() {
        if (!running.get() || !scanPending.compareAndSet(false, true)) {
            return;
        }
        boolean scheduled = false;
        try {
            scheduled = SchedulerUtil.runOnGlobalThread(plugin, () -> {
                scanPending.set(false);
                plugin.getServer().getOnlinePlayers().forEach(player -> requestCheck(player, false));
            }) != null;
        } finally {
            if (!scheduled) {
                scanPending.set(false);
            }
        }
    }

    /** @param forced true if something is known to have changed */
    final void requestCheck(Player player, boolean forced) {
        SchedulerUtil.runOnEntityThread(plugin, player, () -> beginCheck(player, forced));
    }

    private void beginCheck(Player player, boolean forced) {
        PlayerSync sync = track(player);
        if (sync == null || !sync.transition(SyncState.IDLE, SyncState.CHECKING)) {
            return;
        }
        Clipboard clipboard = serializer.getPlayerClipboard(player);
        if (!forced && !needsCheck(sync, clipboard)
                || SchedulerUtil.runDelayedOnEntityThread(plugin, player, () -> {
                    if (!isStillChecking(sync, clipboard)
                            || !workers.submit(() -> check(sync, clipboard))) {
                        endCheck(sync);
                    }
                }, 1L) == null) {
            endCheck(sync);
        }
    }

    private void check(PlayerSync sync, Clipboard clipboard) {
        boolean continued = false;
        try {
            if (!isActive(sync) || !mayUpload(sync, clipboard)) {
                return;
            }
            continued = serialize(sync, clipboard);
        } catch (Exception e) {
            onCheckFailed(sync, e);
        } finally {
            if (!continued) {
                endCheck(sync);
            }
        }
    }

    void onCheckFailed(PlayerSync sync, Exception exception) {
        logger.warning("Clipboard check failed for " + sync.name() + ": " + exception.getMessage());
    }

    /** @return true if the check continues on the player's thread */
    private boolean serialize(PlayerSync sync, Clipboard clipboard) {
        byte[] data;
        try {
            data = serializer.serialize(
                    clipboard, config.getMaxClipboardSize(), config.getMaxClipboardBlocks());
        } catch (Exception e) {
            return runOnPlayerThread(sync, () -> onSerializationFailed(sync, clipboard, e));
        }
        String hash = HashUtil.sha256Hex(data);
        sync.markScanned(clipboard, hash);
        if (hash.equalsIgnoreCase(sync.localHash())) {
            return false;
        }
        return runOnPlayerThread(sync, () -> {
            if (!isStillChecking(sync, clipboard)) {
                sync.forgetScan();
                endCheck(sync);
            } else if (sync.transition(SyncState.CHECKING, SyncState.UPLOADING)) {
                upload(sync, clipboard, data, hash);
            }
        });
    }

    private void onSerializationFailed(PlayerSync sync, Clipboard clipboard, Exception exception) {
        // A clipboard that was replaced while it was read is expected to fail.
        if (isStillChecking(sync, clipboard) && sync.recordFailure(clipboard).isFirst()) {
            logger.warning("Clipboard of " + sync.name() + " cannot be synchronized: "
                    + exception.getMessage());
            actionBar.begin(sync.player(), Operation.UPLOAD).fail();
        }
        endCheck(sync);
    }

    private boolean isStillChecking(PlayerSync sync, Clipboard clipboard) {
        return isActive(sync) && sync.state() == SyncState.CHECKING
                && serializer.getPlayerClipboard(sync.player()) == clipboard;
    }

    private static void endCheck(PlayerSync sync) {
        sync.transition(SyncState.CHECKING, SyncState.IDLE);
    }

    final boolean runOnPlayerThread(PlayerSync sync, Runnable task) {
        return SchedulerUtil.runOnEntityThread(plugin, sync.player(), task) != null;
    }

    final void warnUnreadable(PlayerSync sync, Exception reason) {
        logger.warning("The clipboard stored for " + sync.name() + " cannot be read on this server ("
                + reason.getMessage() + "). It is skipped until the player copies something new.");
    }
}
