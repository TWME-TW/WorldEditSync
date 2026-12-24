package dev.twme.worldeditsync.bungeecord;

import java.io.IOException;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.logging.Level;

import dev.twme.worldeditsync.common.Constants;
import dev.twme.worldeditsync.common.proxy.ProxyConfig;
import dev.twme.worldeditsync.common.proxy.ProxyMessageHandler;
import dev.twme.worldeditsync.common.proxy.ProxyPlatform;
import net.md_5.bungee.api.connection.ProxiedPlayer;
import net.md_5.bungee.api.connection.Server;
import net.md_5.bungee.api.event.PlayerDisconnectEvent;
import net.md_5.bungee.api.event.PluginMessageEvent;
import net.md_5.bungee.api.plugin.Listener;
import net.md_5.bungee.api.plugin.Plugin;
import net.md_5.bungee.event.EventHandler;

public class WorldEditSyncBungee extends Plugin implements Listener, ProxyPlatform<ProxiedPlayer, Server> {

    private ProxyMessageHandler<ProxiedPlayer, Server> messageHandler;

    @Override
    public void onEnable() {
        // Always consume the private channel, even when configuration is invalid.
        // This keeps proxy misconfiguration from turning it into a client relay.
        getProxy().registerChannel(Constants.CHANNEL);
        getProxy().getPluginManager().registerListener(this, this);

        ProxyConfig config;
        try {
            config = ProxyConfig.load(getDataFolder().toPath());
        } catch (IOException e) {
            getLogger().log(Level.SEVERE,
                    "Failed to load the configuration. WorldEditSync proxy support will not start.", e);
            return;
        }
        if (config.getToken().isBlank()) {
            getLogger().severe("A non-empty token is required for secure plugin messaging. "
                    + "WorldEditSync proxy support will not start.");
            return;
        }

        messageHandler = new ProxyMessageHandler<>(this, config);
        getProxy().getScheduler().schedule(this, messageHandler::cleanup, 2, 2, TimeUnit.MINUTES);
        getLogger().info("WorldEditSync BungeeCord proxy enabled.");
    }

    @Override
    public void onDisable() {
        getProxy().unregisterChannel(Constants.CHANNEL);
        getProxy().getScheduler().cancel(this);
        if (messageHandler != null) {
            messageHandler.shutdown();
        }
        getLogger().info("WorldEditSync BungeeCord proxy disabled.");
    }

    @EventHandler
    public void onPluginMessage(PluginMessageEvent event) {
        if (!Constants.CHANNEL.equals(event.getTag())) return;
        // Consume this private backend channel in both directions. In particular,
        // never forward a modified client's message to Paper.
        event.setCancelled(true);

        if (messageHandler == null) return;
        if (!(event.getSender() instanceof Server backend)) return;
        if (!(event.getReceiver() instanceof ProxiedPlayer player)) return;
        if (player.getServer() != backend) return;

        messageHandler.handleMessage(player, event.getData());
    }

    @EventHandler
    public void onPlayerDisconnect(PlayerDisconnectEvent event) {
        if (messageHandler != null) {
            messageHandler.removePlayer(event.getPlayer().getUniqueId());
        }
    }

    @Override
    public UUID playerId(ProxiedPlayer player) {
        return player.getUniqueId();
    }

    @Override
    public String playerName(ProxiedPlayer player) {
        return player.getName();
    }

    @Override
    public boolean isConnected(ProxiedPlayer player) {
        return player.isConnected();
    }

    @Override
    public boolean isOnline(UUID playerId) {
        return getProxy().getPlayer(playerId) != null;
    }

    @Override
    public Server currentServer(ProxiedPlayer player) {
        return player.getServer();
    }

    @Override
    public void sendPluginMessage(Server backend, byte[] message) {
        backend.sendData(Constants.CHANNEL, message);
    }

    @Override
    public void schedule(Runnable task, long delayMs) {
        getProxy().getScheduler().schedule(this, task, delayMs, TimeUnit.MILLISECONDS);
    }

    @Override
    public void debug(String message) {
        getLogger().fine(message);
    }

    @Override
    public void warn(String message) {
        getLogger().warning(message);
    }

    @Override
    public void error(String message) {
        getLogger().severe(message);
    }
}
