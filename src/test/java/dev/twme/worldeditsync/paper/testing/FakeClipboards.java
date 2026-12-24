package dev.twme.worldeditsync.paper.testing;

import static org.mockito.Mockito.mock;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.bukkit.entity.Player;

import com.sk89q.worldedit.extent.clipboard.Clipboard;

import dev.twme.worldeditsync.paper.clipboard.ClipboardSerializer;

/** In-memory player clipboards whose serialized form is a plain string. */
public final class FakeClipboards extends ClipboardSerializer {

    public static final String UNREADABLE = "unreadable";

    public final AtomicInteger serializations = new AtomicInteger();
    public final AtomicInteger deserializations = new AtomicInteger();

    /** Makes the next deserialization run out of memory. */
    public volatile boolean outOfMemory;

    private final Map<UUID, Clipboard> held = new ConcurrentHashMap<>();
    private final Map<Clipboard, String> contents = new ConcurrentHashMap<>();
    private final Map<Clipboard, String> failures = new ConcurrentHashMap<>();

    public Clipboard copy(Player player, String content) {
        Clipboard clipboard = mock(Clipboard.class);
        contents.put(clipboard, content);
        held.put(player.getUniqueId(), clipboard);
        return clipboard;
    }

    public Clipboard copyOversized(Player player) {
        Clipboard clipboard = copy(player, "oversized");
        failures.put(clipboard, "Clipboard exceeds configured block limit: 27000000");
        return clipboard;
    }

    public String heldContent(Player player) {
        Clipboard clipboard = held.get(player.getUniqueId());
        return clipboard == null ? null : contents.get(clipboard);
    }

    public static byte[] bytes(String content) {
        return content.getBytes(StandardCharsets.UTF_8);
    }

    @Override
    public Clipboard getPlayerClipboard(Player player) {
        return held.get(player.getUniqueId());
    }

    @Override
    public void setPlayerClipboard(Player player, Clipboard clipboard) {
        held.put(player.getUniqueId(), clipboard);
    }

    @Override
    public byte[] serialize(Clipboard clipboard, int maxBytes, long maxBlocks) throws IOException {
        serializations.incrementAndGet();
        String failure = failures.get(clipboard);
        if (failure != null) {
            throw new IOException(failure);
        }
        return bytes(contents.get(clipboard));
    }

    @Override
    public Clipboard deserialize(byte[] data, int maxBytes, long maxBlocks) throws IOException {
        deserializations.incrementAndGet();
        if (outOfMemory) {
            outOfMemory = false;
            throw new OutOfMemoryError("Java heap space");
        }
        String content = new String(data, StandardCharsets.UTF_8);
        if (content.startsWith(UNREADABLE)) {
            throw new IOException("Unsupported schematic");
        }
        Clipboard clipboard = mock(Clipboard.class);
        contents.put(clipboard, content);
        return clipboard;
    }
}
