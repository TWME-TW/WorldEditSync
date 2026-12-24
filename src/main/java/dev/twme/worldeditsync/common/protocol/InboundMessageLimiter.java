package dev.twme.worldeditsync.common.protocol;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.LongSupplier;

import dev.twme.worldeditsync.common.Constants;

/**
 * Bounds the work caused by unauthenticated messages before they are decrypted or parsed.
 *
 * <p>Authenticated messages are deliberately not rate-limited: only holders of the shared token
 * can create them, their memory use is bounded by the transfer budget, and a server that catches
 * up after a lag spike legitimately receives several seconds of chunks at once.</p>
 */
public final class InboundMessageLimiter {

    private static final long WINDOW_MS = 1_000L;

    private final ConcurrentHashMap<UUID, Long> blockedPlayers = new ConcurrentHashMap<>();
    private final Window invalidMessages = new Window();
    private final LongSupplier clock;
    private volatile long globallyBlockedUntil;

    public InboundMessageLimiter() {
        this(System::currentTimeMillis);
    }

    InboundMessageLimiter(LongSupplier clock) {
        this.clock = clock;
    }

    public boolean tryAcquire(UUID playerId, int bytes) {
        if (playerId == null || bytes < 0 || bytes > Constants.MAX_PLUGIN_MESSAGE_SIZE) {
            return false;
        }
        long now = clock.getAsLong();
        if (now < globallyBlockedUntil) {
            return false;
        }
        Long blockedUntil = blockedPlayers.get(playerId);
        if (blockedUntil != null) {
            if (now < blockedUntil) {
                return false;
            }
            blockedPlayers.remove(playerId, blockedUntil);
        }
        return true;
    }

    /**
     * Applies a cheap per-player circuit breaker after authentication or decoding fails.
     * A global breaker bounds aggregate work from many attacking connections.
     */
    public void recordInvalidMessage(UUID playerId) {
        if (playerId == null) {
            return;
        }
        long now = clock.getAsLong();
        blockedPlayers.put(playerId, saturatingAdd(
                now, Constants.INVALID_MESSAGE_PLAYER_COOLDOWN_MS));
        if (!invalidMessages.tryAcquire(now)) {
            globallyBlockedUntil = saturatingAdd(
                    now, Constants.INVALID_MESSAGE_GLOBAL_COOLDOWN_MS);
        }
    }

    public void remove(UUID playerId) {
        blockedPlayers.remove(playerId);
    }

    public void clear() {
        blockedPlayers.clear();
        invalidMessages.reset();
        globallyBlockedUntil = 0L;
    }

    private long saturatingAdd(long value, long increment) {
        return value > Long.MAX_VALUE - increment ? Long.MAX_VALUE : value + increment;
    }

    private static final class Window {
        private long startedAt = Long.MIN_VALUE;
        private int messages;

        private synchronized boolean tryAcquire(long now) {
            if (startedAt == Long.MIN_VALUE || now < startedAt || now - startedAt >= WINDOW_MS) {
                startedAt = now;
                messages = 0;
            }
            return ++messages <= Constants.MAX_INVALID_MESSAGES_PER_SECOND;
        }

        private synchronized void reset() {
            startedAt = Long.MIN_VALUE;
            messages = 0;
        }
    }
}
