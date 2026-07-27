package dev.twme.worldeditsync.paper.sync;

import static org.junit.Assert.assertFalse;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.UUID;
import java.util.logging.Logger;

import org.bukkit.Server;
import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.bukkit.plugin.messaging.Messenger;
import org.junit.Test;

import dev.twme.worldeditsync.common.Constants;
import dev.twme.worldeditsync.common.config.TransferConfig;
import dev.twme.worldeditsync.common.crypto.MessageCipher;
import dev.twme.worldeditsync.common.protocol.PluginMessageCodec;
import dev.twme.worldeditsync.paper.clipboard.ClipboardManager;
import dev.twme.worldeditsync.paper.clipboard.ClipboardSerializer;
import dev.twme.worldeditsync.paper.ui.ActionBarProgress;

public class ProxySyncPermissionTest {

    @Test
    public void deniedPlayerDoesNotEnterInitialSync() {
        JavaPlugin plugin = mock(JavaPlugin.class);
        Server server = mock(Server.class);
        Messenger messenger = mock(Messenger.class);
        when(plugin.getServer()).thenReturn(server);
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        when(server.getMessenger()).thenReturn(messenger);

        ClipboardManager manager = new ClipboardManager();
        ProxySyncEngine engine = new ProxySyncEngine(
                plugin,
                manager,
                new ClipboardSerializer(),
                new MessageCipher("test-token"),
                PluginMessageCodec.forPaper("test-token"),
                new TransferConfig(),
                new ActionBarProgress(plugin, false));
        engine.start();

        Player player = mock(Player.class);
        UUID playerId = UUID.randomUUID();
        when(player.getUniqueId()).thenReturn(playerId);
        when(player.hasPermission(Constants.SYNC_PERMISSION)).thenReturn(false);

        engine.onPlayerJoinServer(player);

        assertFalse(manager.isTracked(playerId));
        engine.shutdown();
    }
}
