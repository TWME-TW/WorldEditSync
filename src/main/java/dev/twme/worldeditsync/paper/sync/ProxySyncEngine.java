package dev.twme.worldeditsync.paper.sync;

import java.io.DataInputStream;
import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.PluginMessageListener;

import com.sk89q.worldedit.extent.clipboard.Clipboard;

import dev.twme.worldeditsync.common.Constants;
import dev.twme.worldeditsync.common.config.TransferConfig;
import dev.twme.worldeditsync.common.crypto.MessageCipher;
import dev.twme.worldeditsync.common.protocol.InboundMessageLimiter;
import dev.twme.worldeditsync.common.protocol.PluginMessageCodec;
import dev.twme.worldeditsync.common.protocol.ProtocolCodec;
import dev.twme.worldeditsync.common.protocol.ProtocolCodec.ParsedMessage;
import dev.twme.worldeditsync.common.protocol.ProtocolValidation;
import dev.twme.worldeditsync.common.protocol.TransferMemoryBudget;
import dev.twme.worldeditsync.paper.clipboard.ClipboardSerializer;
import dev.twme.worldeditsync.paper.sync.PlayerSync.Transfer;
import dev.twme.worldeditsync.paper.ui.ActionBarProgress;
import dev.twme.worldeditsync.paper.util.SchedulerUtil;

/**
 * Synchronizes clipboards with a BungeeCord or Velocity proxy through plugin messages.
 *
 * <p>Every connection starts with a handshake. Local clipboards are not uploaded before the proxy
 * has answered, because it may hold a newer one.</p>
 */
public final class ProxySyncEngine extends SyncEngine implements PluginMessageListener {

    private static final String DOWNLOAD_FAILURE = "download";

    private final PluginMessageCodec codec;
    private final InboundMessageLimiter inboundMessageLimiter = new InboundMessageLimiter();
    private final ConcurrentHashMap<UUID, Long> invalidMessageWarnings = new ConcurrentHashMap<>();
    private final ProxyUploads uploads;
    private final ProxyDownloads downloads;

    public ProxySyncEngine(JavaPlugin plugin, ClipboardSerializer serializer, String token,
                           TransferConfig config, ActionBarProgress actionBar) {
        super(plugin, serializer, config, actionBar);
        this.codec = PluginMessageCodec.forPaper(token);
        MessageCipher cipher = new MessageCipher(token);
        TransferMemoryBudget memory = new TransferMemoryBudget(config.getMemoryLimitBytes());
        this.uploads = new ProxyUploads(this, cipher, memory);
        this.downloads = new ProxyDownloads(this, cipher, memory);
    }

    @Override
    public boolean start() {
        if (!super.start()) {
            return false;
        }
        plugin.getServer().getMessenger().registerOutgoingPluginChannel(plugin, Constants.CHANNEL);
        plugin.getServer().getMessenger().registerIncomingPluginChannel(plugin, Constants.CHANNEL, this);
        startScanning(config.getWatcherIntervalTicks());
        logger.info("Proxy sync engine started on channel: " + Constants.CHANNEL);
        return true;
    }

    @Override
    public void shutdown() {
        super.shutdown();
        plugin.getServer().getMessenger().unregisterOutgoingPluginChannel(plugin, Constants.CHANNEL);
        plugin.getServer().getMessenger().unregisterIncomingPluginChannel(plugin, Constants.CHANNEL);
        invalidMessageWarnings.clear();
        inboundMessageLimiter.clear();
        logger.info("Proxy sync engine shut down.");
    }

    // ── Players ──

    @Override
    PlayerSync createPlayer(Player player) {
        return new PlayerSync(player, SyncState.PENDING_SYNC);
    }

    @Override
    void onTracked(PlayerSync sync) {
        startHandshake(sync);
    }

    @Override
    void onUntracked(PlayerSync sync) {
        inboundMessageLimiter.remove(sync.playerId());
        invalidMessageWarnings.remove(sync.playerId());
        Transfer transfer = sync.transfer();
        if (transfer != null && sync.state() != SyncState.PENDING_SYNC) {
            try {
                sendNow(sync, ProtocolCodec.encodeCancel(transfer.id(), "player_quit"));
            } catch (RuntimeException ignored) {
                // The connection may already be gone.
            }
        }
    }

    @Override
    void upload(PlayerSync sync, Clipboard clipboard, byte[] data, String hash) {
        uploads.start(sync, clipboard, data, hash);
    }

    // ── Handshake ──

    private record Handshake(String id) implements Transfer {
    }

    private void startHandshake(PlayerSync sync) {
        Handshake handshake = new Handshake(UUID.randomUUID().toString());
        if (sync.startTransfer(handshake)) {
            requestSync(sync, handshake, 1);
        }
    }

    private void requestSync(PlayerSync sync, Handshake handshake, int attempt) {
        runOnPlayerThread(sync, () -> {
            if (!isActive(sync) || !sync.isActiveTransfer(handshake)) {
                return;
            }
            sendNow(sync, ProtocolCodec.encodeSyncRequest(handshake.id()));
            if (attempt == Constants.INITIAL_SYNC_MAX_ATTEMPTS) {
                logger.warning("Proxy has not answered the clipboard sync request for " + sync.name()
                        + "; uploads stay paused to avoid overwriting remote data. Retrying every "
                        + Constants.INITIAL_SYNC_SLOW_RETRY_MS / 1_000L + " seconds.");
            }
            SchedulerUtil.runDelayedAsync(plugin, () -> requestSync(sync, handshake, attempt + 1),
                    attempt < Constants.INITIAL_SYNC_MAX_ATTEMPTS
                            ? Constants.INITIAL_SYNC_RETRY_MS : Constants.INITIAL_SYNC_SLOW_RETRY_MS);
        });
    }

    /**
     * Ends a failed download and asks the proxy again after a pause.
     *
     * @return false if the download was no longer active
     */
    boolean retryDownload(PlayerSync sync, Transfer failed, String reason) {
        if (!sync.endTransfer(failed, SyncState.PENDING_SYNC)) {
            return false;
        }
        long delayMs = sync.recordFailure(DOWNLOAD_FAILURE).delayMs();
        logger.warning("Clipboard download failed for " + sync.name() + " (" + reason
                + "); retrying in " + delayMs / 1_000L + " seconds.");
        SchedulerUtil.runDelayedAsync(plugin, () -> startHandshake(sync), delayMs);
        return true;
    }

    // ── Messages ──

    @Override
    public void onPluginMessageReceived(String channel, Player player, byte[] data) {
        if (!Constants.CHANNEL.equals(channel)) return;

        PlayerSync sync = track(player);
        if (sync == null || !inboundMessageLimiter.tryAcquire(
                player.getUniqueId(), data == null ? -1 : data.length)) {
            return;
        }
        ParsedMessage message = codec.decode(data);
        if (message == null) {
            inboundMessageLimiter.recordInvalidMessage(player.getUniqueId());
            warnInvalidMessage(sync, "unauthenticated or malformed message");
            return;
        }

        try (DataInputStream in = ProtocolCodec.payloadStream(message)) {
            String id = in.readUTF();
            if (!ProtocolValidation.isSessionId(id) || !handle(sync, message, id, in)) {
                warnInvalidMessage(sync, "malformed " + message.type());
            }
        } catch (IOException e) {
            warnInvalidMessage(sync, "truncated " + message.type());
        } catch (RuntimeException e) {
            logger.severe("Error handling message " + message.type() + " for " + sync.name()
                    + ": " + e.getMessage());
        }
    }

    /** @return false if the message is malformed */
    private boolean handle(PlayerSync sync, ParsedMessage message, String id, DataInputStream in)
            throws IOException {
        switch (message.type()) {
            case SYNC_HASH -> {
                String hash = in.readUTF();
                if (!ProtocolValidation.isSha256(hash) || !ProtocolValidation.exhausted(in)) {
                    return false;
                }
                Handshake handshake = sync.transfer(Handshake.class, id);
                if (handshake != null) {
                    downloads.request(sync, handshake);
                }
            }
            case SYNC_NO_DATA -> {
                Handshake handshake = sync.transfer(Handshake.class, id);
                if (handshake != null) {
                    sync.endTransfer(handshake, SyncState.IDLE);
                }
            }
            case UPLOAD_READY -> uploads.onReady(sync, id);
            case UPLOAD_ACK -> uploads.onAcknowledged(sync, id);
            case DOWNLOAD_BEGIN -> {
                return downloads.onBegin(sync, id, in);
            }
            case DOWNLOAD_CHUNK -> {
                return downloads.onChunk(sync, id, in);
            }
            case CANCEL -> {
                String reason = in.readUTF();
                if (!ProtocolValidation.isReason(reason)) {
                    return false;
                }
                uploads.onCancelled(sync, id, reason);
                downloads.onCancelled(sync, id, reason);
            }
            default -> {
                return false;
            }
        }
        return true;
    }

    private void warnInvalidMessage(PlayerSync sync, String problem) {
        long now = System.currentTimeMillis();
        Long previous = invalidMessageWarnings.put(sync.playerId(), now);
        if (previous == null || now - previous >= 5_000L) {
            logger.warning("Rejected " + problem + " for " + sync.name());
        }
    }

    // ── Sending ──

    /** Must be called on the player's thread. */
    void sendNow(PlayerSync sync, byte[] protocolMessage) {
        sync.player().sendPluginMessage(plugin, Constants.CHANNEL, codec.encode(protocolMessage));
    }

    void send(PlayerSync sync, byte[] protocolMessage) {
        runOnPlayerThread(sync, () -> {
            if (isActive(sync)) {
                sendNow(sync, protocolMessage);
            }
        });
    }
}
