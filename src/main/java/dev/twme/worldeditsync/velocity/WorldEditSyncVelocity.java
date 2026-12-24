package dev.twme.worldeditsync.velocity;

import java.io.IOException;
import java.nio.file.Path;
import java.time.Duration;
import java.util.UUID;

import org.slf4j.Logger;

import com.google.inject.Inject;
import com.velocitypowered.api.event.Subscribe;
import com.velocitypowered.api.event.connection.DisconnectEvent;
import com.velocitypowered.api.event.connection.PluginMessageEvent;
import com.velocitypowered.api.event.proxy.ProxyInitializeEvent;
import com.velocitypowered.api.event.proxy.ProxyShutdownEvent;
import com.velocitypowered.api.plugin.annotation.DataDirectory;
import com.velocitypowered.api.proxy.Player;
import com.velocitypowered.api.proxy.ProxyServer;
import com.velocitypowered.api.proxy.ServerConnection;
import com.velocitypowered.api.proxy.messages.ChannelIdentifier;
import com.velocitypowered.api.proxy.messages.MinecraftChannelIdentifier;

import dev.twme.worldeditsync.common.Constants;
import dev.twme.worldeditsync.common.proxy.ProxyConfig;
import dev.twme.worldeditsync.common.proxy.ProxyMessageHandler;
import dev.twme.worldeditsync.common.proxy.ProxyPlatform;

/** Velocity entry point, declared in {@code velocity-plugin.json}. */
public class WorldEditSyncVelocity implements ProxyPlatform<Player, ServerConnection> {

    private static final ChannelIdentifier CHANNEL = MinecraftChannelIdentifier.from(Constants.CHANNEL);

    private final ProxyServer server;
    private final Logger logger;
    private final Path dataDirectory;

    private ProxyMessageHandler<Player, ServerConnection> messageHandler;

    @Inject
    public WorldEditSyncVelocity(ProxyServer server, Logger logger, @DataDirectory Path dataDirectory) {
        this.server = server;
        this.logger = logger;
        this.dataDirectory = dataDirectory;
    }

    @Subscribe
    public void onProxyInitialize(ProxyInitializeEvent event) {
        // Always consume the private channel, even when configuration is invalid.
        // This keeps proxy misconfiguration from turning it into a client relay.
        server.getChannelRegistrar().register(CHANNEL);

        ProxyConfig config;
        try {
            config = ProxyConfig.load(dataDirectory);
        } catch (IOException e) {
            logger.error("Failed to load the configuration. WorldEditSync proxy support will not start.", e);
            return;
        }
        if (config.getToken().isBlank()) {
            logger.error("A non-empty token is required for secure plugin messaging. "
                    + "WorldEditSync proxy support will not start.");
            return;
        }

        messageHandler = new ProxyMessageHandler<>(this, config);
        server.getScheduler().buildTask(this, messageHandler::cleanup)
                .repeat(Duration.ofMinutes(2)).schedule();
        logger.info("WorldEditSync Velocity proxy enabled.");
    }

    @Subscribe
    public void onProxyShutdown(ProxyShutdownEvent event) {
        server.getChannelRegistrar().unregister(CHANNEL);
        if (messageHandler != null) {
            messageHandler.shutdown();
        }
        logger.info("WorldEditSync Velocity proxy disabled.");
    }

    @Subscribe
    public void onPluginMessage(PluginMessageEvent event) {
        if (!CHANNEL.equals(event.getIdentifier())) return;
        // Consume this private backend channel before checking direction so a
        // modified client's message can never be forwarded to Paper.
        event.setResult(PluginMessageEvent.ForwardResult.handled());

        if (messageHandler == null) return;
        if (!(event.getSource() instanceof ServerConnection backend)) return;

        Player player = backend.getPlayer();
        if (currentServer(player) != backend) return;
        messageHandler.handleMessage(player, event.getData());
    }

    @Subscribe
    public void onPlayerDisconnect(DisconnectEvent event) {
        if (messageHandler != null) {
            messageHandler.removePlayer(event.getPlayer().getUniqueId());
        }
    }

    @Override
    public UUID playerId(Player player) {
        return player.getUniqueId();
    }

    @Override
    public String playerName(Player player) {
        return player.getUsername();
    }

    @Override
    public boolean isConnected(Player player) {
        return player.isActive();
    }

    @Override
    public boolean isOnline(UUID playerId) {
        return server.getPlayer(playerId).isPresent();
    }

    @Override
    public ServerConnection currentServer(Player player) {
        return player.getCurrentServer().orElse(null);
    }

    @Override
    public void sendPluginMessage(ServerConnection backend, byte[] message) {
        backend.sendPluginMessage(CHANNEL, message);
    }

    @Override
    public void schedule(Runnable task, long delayMs) {
        server.getScheduler().buildTask(this, task).delay(Duration.ofMillis(delayMs)).schedule();
    }

    @Override
    public void debug(String message) {
        logger.debug(message);
    }

    @Override
    public void warn(String message) {
        logger.warn(message);
    }

    @Override
    public void error(String message) {
        logger.error(message);
    }
}
