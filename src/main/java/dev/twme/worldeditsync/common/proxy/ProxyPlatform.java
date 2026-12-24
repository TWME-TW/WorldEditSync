package dev.twme.worldeditsync.common.proxy;

import java.util.UUID;

/**
 * The operations that differ between BungeeCord and Velocity.
 *
 * @param <P> the platform's player type
 * @param <S> the platform's backend connection type
 */
public interface ProxyPlatform<P, S> {

    UUID playerId(P player);

    String playerName(P player);

    boolean isConnected(P player);

    boolean isOnline(UUID playerId);

    /** The backend the player is currently connected to, or null while there is none. */
    S currentServer(P player);

    void sendPluginMessage(S server, byte[] message);

    void schedule(Runnable task, long delayMs);

    void debug(String message);

    void warn(String message);

    void error(String message);
}
