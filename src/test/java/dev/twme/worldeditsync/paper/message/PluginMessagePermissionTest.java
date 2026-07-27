package dev.twme.worldeditsync.paper.message;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.util.UUID;
import java.util.logging.Logger;

import org.bukkit.entity.Player;
import org.bukkit.plugin.java.JavaPlugin;
import org.junit.Test;

import dev.twme.worldeditsync.common.Constants;
import dev.twme.worldeditsync.common.config.TransferConfig;
import dev.twme.worldeditsync.common.crypto.MessageCipher;
import dev.twme.worldeditsync.common.model.SyncState;
import dev.twme.worldeditsync.common.protocol.PluginMessageCodec;
import dev.twme.worldeditsync.common.protocol.TransferSession;
import dev.twme.worldeditsync.paper.clipboard.ClipboardManager;
import dev.twme.worldeditsync.paper.clipboard.ClipboardSerializer;
import dev.twme.worldeditsync.paper.sync.UploadSessionListener;
import dev.twme.worldeditsync.paper.ui.ActionBarProgress;

public class PluginMessagePermissionTest {

    @Test
    public void revokedPermissionDropsAnActiveDownloadBeforeParsingMessages() {
        JavaPlugin plugin = mock(JavaPlugin.class);
        when(plugin.getLogger()).thenReturn(mock(Logger.class));
        ClipboardManager manager = new ClipboardManager();
        UUID playerId = UUID.randomUUID();
        String sessionId = UUID.randomUUID().toString();
        manager.initPlayer(playerId, SyncState.DOWNLOADING);
        manager.setActiveSessionId(playerId, sessionId);
        manager.addDownloadSession(
                sessionId, new TransferSession(sessionId, 1, 4, 4, "a".repeat(64)));

        PluginMessageHandler handler = new PluginMessageHandler(
                plugin,
                manager,
                new ClipboardSerializer(),
                new MessageCipher("test-token"),
                PluginMessageCodec.forPaper("test-token"),
                new TransferConfig(),
                mock(UploadSessionListener.class),
                new ActionBarProgress(plugin, false));
        Player player = mock(Player.class);
        when(player.getUniqueId()).thenReturn(playerId);
        when(player.hasPermission(Constants.SYNC_PERMISSION)).thenReturn(false);

        handler.onPluginMessageReceived(Constants.CHANNEL, player, new byte[0]);

        assertFalse(manager.isTracked(playerId));
        assertNull(manager.getDownloadSession(sessionId));
    }
}
